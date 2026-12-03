/**
 * Signed playback relay for IP-bound providers (AniWorld hosters).
 *
 * Why this exists
 * ---------------
 * VOE / Filemoon / Doodstream sign their stream tokens against the client IP
 * that extracted them — our Dutch VPN egress. A phone on any other IP gets 403.
 * The backend therefore re-exposes those URLs through itself:
 *
 *     phone -> Cloudflare tunnel -> backend -> sidecar (VPN netns) -> CDN
 *
 * URLs are HMAC-signed with an expiry so the relay route never needs Firebase
 * auth (ExoPlayer cannot send an Authorization header for segmented playback).
 * HLS manifests are rewritten recursively: every variant playlist, AES key and
 * media segment URI is re-signed, so the whole tree stays inside the relay.
 *
 * Security notes
 * - Signatures are the only access control; the TTL bounds replay.
 * - Only URLs returned by a provider are wrapped (never caller-supplied ones),
 *   and the sidecar independently blocks private/loopback targets (SSRF).
 */

import crypto from 'node:crypto';
import { Readable } from 'node:stream';

const HLS_CONTENT_TYPE = /(?:application\/(?:vnd\.apple\.mpegurl|x-mpegurl)|audio\/(?:mpegurl|x-mpegurl))/i;
const FORWARD_HEADERS = [
  'content-type',
  'content-length',
  'content-range',
  'accept-ranges',
  'cache-control',
  'etag',
  'last-modified'
];

const RELAY_PATH = '/api/playback/relay';
const ROUTE_FRAGMENT = '#cinevault-route=';

function splitRoute(target = '') {
  const value = String(target);
  const index = value.indexOf(ROUTE_FRAGMENT);
  if (index < 0) return { route: 'aniworld', target: value };
  return {
    route: value.slice(index + ROUTE_FRAGMENT.length) || 'aniworld',
    target: value.slice(0, index)
  };
}

/** True when the target should be parsed and rewritten as an HLS playlist. */
export function isHlsTarget(target, contentType = '') {
  if (HLS_CONTENT_TYPE.test(String(contentType || ''))) return true;
  try {
    return new URL(target).pathname.toLowerCase().endsWith('.m3u8');
  } catch {
    return false;
  }
}

function isHttpUrl(value) {
  return /^https?:\/\//i.test(String(value || ''));
}

/**
 * Resolve, then rewrite, a client-relative HLS URI via `sign`.
 * Relative URIs are resolved against the playlist's own (final) URL.
 */
function rewriteUri(uri, baseUrl, sign) {
  const raw = String(uri || '').trim();
  if (!raw || /^(data|skd|blob):/i.test(raw)) return uri;
  let absolute;
  try {
    absolute = new URL(raw, baseUrl).toString();
  } catch {
    return uri;
  }
  if (!isHttpUrl(absolute)) return uri;
  return sign(absolute);
}

/**
 * Rewrite every URI in an HLS playlist (variant playlists, segments, keys,
 * init maps, renditions) so no raw CDN URL reaches the player.
 *
 * @param {string} text         playlist body
 * @param {string} playlistUrl  absolute URL the playlist was fetched from
 * @param {(url: string) => string} sign
 * @returns {string}
 */
export function rewriteHlsPlaylist(text, playlistUrl, sign) {
  const lines = String(text || '').split(/\r?\n/);
  const rewritten = lines.map((line) => {
    const trimmed = line.trim();
    if (!trimmed) return line;
    if (trimmed.startsWith('#')) {
      // Attribute-list tags carry URIs in URI="..." (keys, maps, renditions).
      if (!/\bURI="/.test(trimmed)) return line;
      return line.replace(/URI="([^"]*)"/g, (_match, uri) => `URI="${rewriteUri(uri, playlistUrl, sign)}"`);
    }
    return rewriteUri(trimmed, playlistUrl, sign);
  });
  return rewritten.join('\n');
}

/** Public origin the phone used, honouring Cloudflare / reverse-proxy headers. */
export function requestOrigin(req, publicBaseUrl = '') {
  const forwardedProto = String(req?.headers?.['x-forwarded-proto'] || '').split(',')[0].trim();
  const forwardedHost = String(req?.headers?.['x-forwarded-host'] || '').split(',')[0].trim();
  const host = forwardedHost || String(req?.headers?.host || '').split(',')[0].trim();
  // Docker service names / loopback are never reachable from a phone, so fall
  // back to the configured public URL when the proxy did not preserve Host.
  const internal = !host || /^(localhost|127\.0\.0\.1|\[::1\]|cinevault-[a-z0-9-]+)(?::\d+)?$/i.test(host);
  if (internal && publicBaseUrl) return String(publicBaseUrl).replace(/\/+$/, '');
  const proto = forwardedProto || (internal ? 'http' : 'https');
  return `${proto}://${host}`;
}

export class PlaybackRelay {
  constructor({
    secret = '',
    sidecarBaseUrl = '',
    internalToken = '',
    resolverBaseUrl = '',
    resolverToken = '',
    torrentBaseUrl = '',
    torrentToken = '',
    publicBaseUrl = '',
    ttlSec = 21600,
    fetchImpl = fetch
  } = {}) {
    this.secret = String(secret || '');
    this.sidecarBaseUrl = String(sidecarBaseUrl || '').trim().replace(/\/+$/, '');
    this.internalToken = String(internalToken || '');
    this.resolverBaseUrl = String(resolverBaseUrl || '').trim().replace(/\/+$/, '');
    this.resolverToken = String(resolverToken || '');
    this.torrentBaseUrl = String(torrentBaseUrl || '').trim().replace(/\/+$/, '');
    this.torrentToken = String(torrentToken || '');
    this.publicBaseUrl = String(publicBaseUrl || '').trim().replace(/\/+$/, '');
    this.ttlSec = Math.max(60, Number(ttlSec) || 21600);
    this.fetchImpl = fetchImpl;
  }

  get enabled() {
    const aniworldReady = Boolean(this.sidecarBaseUrl && this.internalToken);
    const torrentReady = Boolean(this.torrentBaseUrl && this.torrentToken);
    const resolverReady = Boolean(this.resolverBaseUrl && this.resolverToken);
    return Boolean(this.secret && (aniworldReady || torrentReady || resolverReady));
  }

  signPath(target, route = 'aniworld') {
    const exp = Math.floor(Date.now() / 1000) + this.ttlSec;
    // The route travels as a fragment: it is covered by the signature but
    // never sent to the upstream server, so no raw URL leaks to the player.
    const signedTarget = route && route !== 'aniworld'
      ? `${target}${ROUTE_FRAGMENT}${route}`
      : target;
    const payload = `${exp}.${signedTarget}`;
    const sig = crypto.createHmac('sha256', this.secret).update(payload).digest('base64url');
    const encoded = Buffer.from(signedTarget, 'utf8').toString('base64url');
    return `${RELAY_PATH}?e=${exp}&s=${sig}&u=${encoded}`;
  }

  signUrl(target, origin, route = 'aniworld') {
    return `${origin}${this.signPath(target, route)}`;
  }

  resolveOrigin(req) {
    return requestOrigin(req, this.publicBaseUrl);
  }

  /** @returns {string|null} the verified upstream URL, or null. */
  verify(encodedTarget, exp, sig) {
    if (!this.enabled || !encodedTarget || !exp || !sig) return null;
    const expiresAt = Number(exp);
    if (!Number.isFinite(expiresAt) || expiresAt < Math.floor(Date.now() / 1000)) return null;
    let target;
    try {
      target = Buffer.from(String(encodedTarget), 'base64url').toString('utf8');
    } catch {
      return null;
    }
    if (!isHttpUrl(target)) return null;
    const expected = crypto.createHmac('sha256', this.secret).update(`${expiresAt}.${target}`).digest('base64url');
    const a = Buffer.from(String(sig));
    const b = Buffer.from(expected);
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return null;
    return target;
  }

  /**
   * Wrap provider sources that cannot be fetched by the phone in signed relay
   * URLs: AniWorld hosters (IP-bound), AnimeTosho DDL hosts (anti-bot gated)
   * and AnimeTosho torrents (internal bridge). Everything else is returned
   * untouched so MovieBox / TUI / Jellyfin keep their direct CDN links.
   */
  wrapOutcome(outcome, origin) {
    if (!this.enabled || !outcome || typeof outcome !== 'object') return outcome;
    const wrap = (source) => {
      if (!source || !isHttpUrl(source.uri)) return source;
      const id = String(source.sourceProviderId || '');
      // AniWorld hosters are IP-bound to the VPN egress. AnimeTosho DDL hosts
      // are anti-bot gated and also benefit from the resolver's VPN egress,
      // while torrent sources point at an internal service. All must be
      // re-exposed through this relay.
      let route = '';
      if (/^aniworld/i.test(id)) route = 'aniworld';
      else if (/^animetosho:/i.test(id) && /torrent/i.test(id)) route = 'torrent';
      else if (/^animetosho:/i.test(id)) route = 'animetosho';
      else if (/^nyaa:/i.test(id) && /torrent/i.test(id)) route = 'torrent';
      else if (/^torrentio:/i.test(id) && /torrent/i.test(id)) route = 'torrent';
      else if (/^animepahe:/i.test(id) || /^kickassanime:/i.test(id)) route = 'web';
      if (!route) return source;
      // Keep resolver-supplied request headers (Referer/Cookie) for DDL hosts
      // so the player forwards them to the relay, which passes them upstream.
      const headers = (route === 'animetosho' || route === 'web') ? (source.headers || {}) : {};
      return { ...source, uri: this.signUrl(source.uri, origin, route), headers, relayed: true };
    };

    const sources = Array.isArray(outcome.sources) ? outcome.sources.map(wrap) : outcome.sources;
    const streams = Array.isArray(outcome.streams) ? outcome.streams.map(wrap) : outcome.streams;
    return { ...outcome, sources, streams };
  }

  async proxy(req, res, signedTarget, corsHeaders = {}) {
    const origin = this.resolveOrigin(req);
    const { route, target } = splitRoute(signedTarget);

    const isTorrentBridge = route === 'torrent'
      || (Boolean(this.torrentBaseUrl) && target.startsWith(`${this.torrentBaseUrl}/`));

    let token = this.internalToken;
    let upstreamUrl = '';

    if (isTorrentBridge) {
      if (!this.torrentBaseUrl) {
        res.writeHead(503, { 'Content-Type': 'application/json', ...corsHeaders });
        return res.end(JSON.stringify({ error: 'Torrent relay upstream is not configured.' }));
      }
      token = this.torrentToken;
      upstreamUrl = target;
    } else if (route === 'animetosho') {
      if (!this.resolverBaseUrl || !this.resolverToken) {
        res.writeHead(503, { 'Content-Type': 'application/json', ...corsHeaders });
        return res.end(JSON.stringify({ error: 'AnimeTosho relay upstream is not configured.' }));
      }
      token = this.resolverToken;
      const params = new URLSearchParams({ url: target });
      const referer = String(req.headers?.referer || '').trim();
      const cookie = String(req.headers?.cookie || '').trim();
      if (referer) params.set('referer', referer);
      if (cookie) params.set('cookie', cookie);
      upstreamUrl = `${this.resolverBaseUrl}/api/animetosho/fetch?${params.toString()}`;
    } else if (route === 'web') {
      if (!this.resolverBaseUrl || !this.resolverToken) {
        res.writeHead(503, { 'Content-Type': 'application/json', ...corsHeaders });
        return res.end(JSON.stringify({ error: 'Web relay upstream is not configured.' }));
      }
      token = this.resolverToken;
      const params = new URLSearchParams({ url: target });
      for (const name of ['referer', 'origin', 'cookie']) {
        const value = String(req.headers?.[name] || '').trim();
        if (value) params.set(name, value);
      }
      upstreamUrl = `${this.resolverBaseUrl}/api/web/fetch?${params.toString()}`;
    } else {
      if (!this.sidecarBaseUrl) {
        res.writeHead(503, { 'Content-Type': 'application/json', ...corsHeaders });
        return res.end(JSON.stringify({ error: 'Relay upstream is not configured.' }));
      }
      upstreamUrl = `${this.sidecarBaseUrl}/api/aniworld/fetch?url=${encodeURIComponent(target)}`;
    }

    const headers = { 'X-Internal-Token': token };
    if (req.headers?.range) headers.Range = String(req.headers.range);

    let upstream;
    try {
      upstream = await this.fetchImpl(
        upstreamUrl,
        { method: 'GET', headers, redirect: 'follow' }
      );
    } catch (err) {
      res.writeHead(502, { 'Content-Type': 'application/json', ...corsHeaders });
      return res.end(JSON.stringify({ error: 'Relay upstream fetch failed', detail: err?.message || '' }));
    }

    const contentType = upstream.headers.get('content-type') || '';

    if (req.method === 'HEAD') {
      res.writeHead(upstream.status, {
        'Content-Type': contentType || 'application/octet-stream',
        ...corsHeaders
      });
      try { await upstream.body?.cancel?.(); } catch { /* ignore */ }
      return res.end();
    }

    if (isHlsTarget(target, contentType)) {
      const finalUrl = upstream.headers.get('x-upstream-url') || target;
      const text = await upstream.text();
      const rewritten = rewriteHlsPlaylist(text, finalUrl, (url) => this.signUrl(url, origin, route));
      res.writeHead(upstream.status, {
        'Content-Type': 'application/vnd.apple.mpegurl',
        'Cache-Control': 'no-store',
        ...corsHeaders
      });
      return res.end(rewritten);
    }

    const out = {};
    for (const name of FORWARD_HEADERS) {
      const value = upstream.headers.get(name);
      if (value) out[name] = value;
    }
    if (!out['content-type']) out['content-type'] = 'application/octet-stream';
    res.writeHead(upstream.status, { ...out, ...corsHeaders });

    if (!upstream.body) return res.end();
    Readable.fromWeb(upstream.body)
      .on('error', () => res.destroy())
      .pipe(res);
  }
}
