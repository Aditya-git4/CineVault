/**
 * AnimeTosho playback provider adapter (`animetosho`).
 *
 * AnimeTosho is a release *index*, not a streaming site. It exposes, per
 * release: torrent/magnet/NZB plus free DDL mirrors (AkiraBox, BuzzHeavier,
 * GoFile, MultiUp). This adapter:
 *
 *   1. Discovers releases through the RSS feed (no HTML scraping, no JSON API).
 *   2. Ranks them by title/season/episode and, critically, by DUB vs SUB.
 *   3. Asks the `animetosho-resolver` sidecar (headless browser) to turn a DDL
 *      mirror page into a direct, range-capable HTTP URL for ExoPlayer.
 *   4. Falls back to a magnet through the optional `torrent-bridge` sidecar
 *      when no DDL mirror resolves.
 *
 * Design constraints mirror the other adapters:
 * - Never fabricates streams: only URLs returned by a real host extraction.
 * - Fault isolated: every failure becomes a provider status, never a throw.
 * - Optional: disabled unless explicitly enabled and configured.
 */

import crypto from 'node:crypto';

import { PLAYBACK_STATUS, fetchWithTimeout, normalizeSource } from '../types.mjs';
import { fetchSearchFeed, DEFAULT_FEED_BASE_URL } from '../animetosho/rssClient.mjs';
import { parseReleaseTitle, rankReleases } from '../animetosho/releaseMatcher.mjs';

export const MIN_INTERNAL_TOKEN_LEN = 16;

const DDL_PREFERENCE = ['gofile', 'buzzheavier', 'akirabox', 'multiup'];

function hashKey(value = '') {
  return crypto.createHash('sha1').update(String(value)).digest('hex').slice(0, 24);
}

function encodeMagnet(magnet = '') {
  return Buffer.from(String(magnet), 'utf8').toString('base64url');
}

function encodeQuery(query = {}) {
  return Buffer.from(JSON.stringify(query), 'utf8').toString('base64url');
}

function decodeQuery(value = '') {
  try {
    const parsed = JSON.parse(Buffer.from(String(value), 'base64url').toString('utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

function dedupeStrings(values = []) {
  const seen = new Set();
  const out = [];
  for (const value of values) {
    const clean = String(value || '').trim();
    if (!clean || seen.has(clean)) continue;
    seen.add(clean);
    out.push(clean);
  }
  return out;
}

// Torrents accept batches, so pick the best-ranked release that has a magnet,
// preferring the requested audio kind when one exists.
function pickTorrentCandidate(ranked = [], requestedAudio = 'sub') {
  const withMagnet = (ranked || []).filter((candidate) => candidate.release?.magnet);
  if (withMagnet.length === 0) return null;
  const preferred = withMagnet.find((candidate) => {
    const kind = candidate.release?.parsed?.audioKind;
    return kind === requestedAudio || kind === 'multi';
  });
  return preferred || withMagnet[0];
}

/** Best magnet-backed release for an audio kind (multi-audio covers both). */
function pickTorrentCandidateForKind(ranked = [], kind = '') {
  const covers = kind === 'dub' ? ['dub', 'multi'] : kind === 'sub' ? ['sub', 'multi'] : [kind];
  return (ranked || []).find((candidate) => (
    candidate.release?.magnet && covers.includes(candidate.release?.parsed?.audioKind)
  )) || null;
}

export class AnimeToshoProvider {
  constructor({
    feedBaseUrl = DEFAULT_FEED_BASE_URL,
    resolverBaseUrl = '',
    resolverToken = '',
    torrentBridgeBaseUrl = '',
    torrentBridgeToken = '',
    enabled = false,
    timeoutMs = 45000,
    feedTimeoutMs = 12000,
    maxCandidates = 3,
    ddlRaceMs = 12000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'animetosho';
    this.displayName = 'AnimeTosho';
    this.providerCode = 'ANIMETOSHO';
    this.isOptional = true;
    // AnimeTosho is an anime release index. Restricting it to ANIME keeps
    // movie/series availability checks from paying its RSS + browser latency.
    this.supportedMediaTypes = ['ANIME'];
    this.supportedAudio = ['sub', 'dub'];

    this.feedBaseUrl = String(feedBaseUrl || DEFAULT_FEED_BASE_URL).trim().replace(/\/+$/, '');
    this.resolverBaseUrl = String(resolverBaseUrl || '').trim().replace(/\/+$/, '');
    this.resolverToken = String(resolverToken || '').trim();
    this.torrentBridgeBaseUrl = String(torrentBridgeBaseUrl || '').trim().replace(/\/+$/, '');
    this.torrentBridgeToken = String(torrentBridgeToken || '').trim();

    this.requestedEnabled = Boolean(enabled);
    this.hasResolverToken = this.resolverToken.length >= MIN_INTERNAL_TOKEN_LEN;
    this.hasTorrentToken = this.torrentBridgeToken.length >= MIN_INTERNAL_TOKEN_LEN;
    this.enabled = this.requestedEnabled
      && this.feedBaseUrl.length > 0
      && this.resolverBaseUrl.length > 0
      && this.hasResolverToken;

    this.timeoutMs = Math.max(5000, Number(timeoutMs) || 20000);
    this.feedTimeoutMs = Math.max(2000, Number(feedTimeoutMs) || 12000);
    this.maxCandidates = Math.max(1, Math.min(6, Number(maxCandidates) || 3));
    // How long a DDL mirror may take before the (much faster to start) torrent
    // fallback wins. DDL is still used when it resolves inside this window.
    this.ddlRaceMs = Math.max(2000, Math.min(Number(ddlRaceMs) || 12000, this.timeoutMs));
    this.fetchImpl = fetchImpl;

    // matchMedia -> resolveSources hand-off. The engine passes only a stable
    // externalId between calls, so keep the (non-persistable) query in memory.
    this.queries = new Map();
    this.queryTtlMs = 10 * 60 * 1000;
    this.maxQueries = 500;

    // RSS results are shared by every episode of a series; caching them keeps
    // episode switching fast without caching short-lived stream URLs.
    this.feedCache = new Map();
    this.feedCacheTtlMs = 5 * 60 * 1000;
    this.maxFeedCacheEntries = 200;
  }

  get isConfigured() {
    return this.feedBaseUrl.length > 0
      && this.resolverBaseUrl.length > 0
      && this.hasResolverToken;
  }

  get torrentEnabled() {
    return this.torrentBridgeBaseUrl.length > 0 && this.hasTorrentToken;
  }

  headers() {
    return {
      Accept: 'application/json',
      'Content-Type': 'application/json',
      'X-Internal-Token': this.resolverToken
    };
  }

  rememberQuery(query) {
    const key = hashKey(`${query.title}|${query.originalTitle}|${query.releaseYear}|${query.mediaType}`);
    this.queries.set(key, { ...query, savedAt: Date.now() });
    if (this.queries.size > this.maxQueries) {
      const oldest = [...this.queries.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
      if (oldest) this.queries.delete(oldest[0]);
    }
    return key;
  }

  getQuery(key) {
    const entry = this.queries.get(key);
    if (!entry) return null;
    if (Date.now() - entry.savedAt > this.queryTtlMs) {
      this.queries.delete(key);
      return null;
    }
    return entry;
  }

  async getJson(url, timeoutMs = this.timeoutMs) {
    const resp = await fetchWithTimeout(this.fetchImpl, url, {
      method: 'GET',
      // Authenticate every resolver call, including the health probe. Without
      // the token the sidecar returns 401 and the provider is marked unhealthy,
      // which makes the engine skip it during playback (isOptional).
      headers: this.headers()
    }, timeoutMs);
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  async checkHealth() {
    if (!this.requestedEnabled) {
      return {
        healthy: false,
        configured: this.isConfigured,
        enabled: false,
        message: 'Disabled via ANIMETOSHO_PROVIDER_ENABLED=false'
      };
    }
    if (!this.resolverBaseUrl) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        message: 'ANIMETOSHO_RESOLVER_BASE_URL is required (e.g. http://cinevault-animetosho-resolver:8097)'
      };
    }
    if (!this.hasResolverToken) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        authRequired: true,
        message: `ANIMETOSHO_RESOLVER_INTERNAL_TOKEN must be at least ${MIN_INTERNAL_TOKEN_LEN} characters`
      };
    }

    const started = Date.now();
    try {
      const resp = await this.getJson(`${this.resolverBaseUrl}/api/animetosho/health`, 8000);
      const latencyMs = Date.now() - started;
      if (resp.status === 401 || resp.status === 403) {
        return {
          healthy: false,
          configured: true,
          enabled: true,
          latencyMs,
          authRequired: true,
          message: 'AnimeTosho resolver rejected the internal token'
        };
      }
      const healthy = Boolean(resp.ok && resp.data?.status === 'healthy');
      return {
        healthy,
        serviceReachable: resp.ok,
        configured: true,
        enabled: true,
        latencyMs,
        endpoint: '/api/animetosho/health',
        browser: Boolean(resp.data?.browser),
        torrentFallback: this.torrentEnabled,
        message: healthy
          ? 'AnimeTosho resolver healthy'
          : (resp.data?.error || `AnimeTosho resolver returned HTTP ${resp.status}`)
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError'
          ? 'AnimeTosho resolver health check timed out'
          : (err?.message || 'AnimeTosho resolver unreachable')
      };
    }
  }

  async matchMedia(target = {}, _knownIds = {}) {
    if (!this.enabled) return null;
    const title = String(target.title || '').trim();
    const originalTitle = String(target.originalTitle || '').trim();
    if (!title && !originalTitle) return null;

    const query = {
      title: title || originalTitle,
      originalTitle,
      releaseYear: String(target.releaseYear || '').trim(),
      mediaType: String(target.mediaType || 'ANIME').toUpperCase(),
      alternateTitles: Array.isArray(target.alternateTitles) ? target.alternateTitles.slice(0, 8) : []
    };
    this.rememberQuery(query);

    return {
      externalId: `animetosho:${encodeQuery(query)}`,
      title: title || originalTitle,
      releaseYear: String(target.releaseYear || '').trim(),
      mediaType: String(target.mediaType || 'ANIME').toUpperCase(),
      reason: 'SEARCH_QUERY'
    };
  }

  async fetchCandidates(query) {
    const titles = dedupeStrings([
      query.title,
      query.originalTitle,
      ...(query.alternateTitles || [])
    ]).slice(0, 4);

    const collected = [];
    const seen = new Set();
    const merge = (items) => {
      for (const item of items) {
        const dedupeKey = item.guid || item.link || item.title;
        if (seen.has(dedupeKey)) continue;
        seen.add(dedupeKey);
        collected.push({ ...item, parsed: parseReleaseTitle(item.title) });
      }
    };

    // Fetch the primary title and its alternates concurrently. Sequentially
    // waiting on each slow query (up to feedTimeoutMs apiece) was the main
    // cause of multi-tens-of-seconds availability checks.
    const fetches = [];
    for (const title of titles) {
      const cacheKey = title.toLowerCase();
      const cached = this.feedCache.get(cacheKey);
      if (cached && Date.now() - cached.savedAt < this.feedCacheTtlMs) {
        merge(cached.items);
        continue;
      }
      fetches.push(
        fetchSearchFeed({
          query: title,
          feedBaseUrl: this.feedBaseUrl,
          timeoutMs: this.feedTimeoutMs,
          fetchImpl: this.fetchImpl
        })
          .then((items) => {
            this.feedCache.set(cacheKey, { items, savedAt: Date.now() });
            if (this.feedCache.size > this.maxFeedCacheEntries) {
              const oldest = [...this.feedCache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
              if (oldest) this.feedCache.delete(oldest[0]);
            }
            merge(items);
          })
          .catch(() => {})
      );
    }
    if (fetches.length > 0) await Promise.allSettled(fetches);
    return collected;
  }

  async resolveHost(host, url, { signal } = {}) {
    const started = Date.now();
    try {
      const resp = await fetchWithTimeout(this.fetchImpl, `${this.resolverBaseUrl}/api/animetosho/resolve`, {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify({ host, url }),
        signal
      }, this.timeoutMs);
      const text = await resp.text();
      let data = null;
      try { data = text ? JSON.parse(text) : null; } catch { data = null; }
      if (!resp.ok || !data?.directUrl || data?.mirror) {
        return { ok: false, host, message: data?.error || `resolver HTTP ${resp.status}`, latencyMs: Date.now() - started };
      }
      return {
        ok: true,
        host,
        directUrl: String(data.directUrl),
        headers: data.headers && typeof data.headers === 'object' ? data.headers : {},
        mimeType: String(data.mimeType || ''),
        sizeBytes: Number(data.sizeBytes || 0) || 0,
        latencyMs: Date.now() - started
      };
    } catch (err) {
      return {
        ok: false,
        host,
        message: err?.name === 'AbortError' ? 'resolver timed out' : (err?.message || 'resolver failed'),
        latencyMs: Date.now() - started
      };
    }
  }

  async resolveReleaseDdl(release, { signal } = {}) {
    const hosts = DDL_PREFERENCE.filter((host) => release.ddl?.[host]);
    if (hosts.length === 0) return null;
    if (hosts.length === 1) {
      const only = await this.resolveHost(hosts[0], release.ddl[hosts[0]].url, { signal });
      return only?.ok ? only : null;
    }

    // Race mirrors: the sidecar serialises browser work, so waiting for every
    // host sequentially would blow the backend request budget. The first
    // successful resolution wins; the others are ignored when they finish.
    return new Promise((resolve) => {
      let pending = hosts.length;
      let settled = false;
      for (const host of hosts) {
        this.resolveHost(host, release.ddl[host].url, { signal })
          .then((result) => {
            if (result.ok && !settled) {
              settled = true;
              resolve(result);
              return;
            }
            pending -= 1;
            if (pending === 0 && !settled) resolve(null);
          })
          .catch(() => {
            pending -= 1;
            if (pending === 0 && !settled) resolve(null);
          });
      }
    });
  }

  buildTorrentSource(release, { season = 0, episode = 0 } = {}) {
    if (!this.torrentEnabled) return null;
    const magnet = release.magnet || '';
    if (!magnet) return null;
    const encoded = encodeMagnet(magnet);
    const params = new URLSearchParams({ magnet: encoded });
    if (Number(episode) > 0) params.set('episode', String(Number(episode)));
    if (Number(season) > 0) params.set('season', String(Number(season)));
    const uri = `${this.torrentBridgeBaseUrl}/api/torrent/stream?${params.toString()}`;
    return normalizeSource({
      provider: this.displayName,
      sourceProviderId: 'animetosho:torrent',
      uri,
      quality: release.parsed?.quality || 'Auto',
      audioLanguage: release.parsed?.audioLabel || 'Original',
      audioKind: release.parsed?.audioKind || 'original',
      codec: release.parsed?.codec || '',
      sizeLabel: release.sizeLabel || '',
      headers: { 'X-Internal-Token': this.torrentBridgeToken },
      streamId: `animetosho:torrent:${hashKey(magnet)}`
    });
  }

  async resolveSources({ externalId = '', season = 1, episode = 1, audioPreference = 'sub' } = {}) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'AnimeTosho provider is disabled.'
      };
    }

    const key = String(externalId).startsWith('animetosho:')
      ? String(externalId).slice('animetosho:'.length)
      : '';
    // The query travels inside externalId so playback survives a backend
    // restart; the in-memory map remains a fallback for legacy IDs.
    const query = decodeQuery(key) || (key ? this.getQuery(key) : null);
    if (!query) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'AnimeTosho query context expired; re-run the availability check.'
      };
    }

    let candidates = [];
    try {
      candidates = await this.fetchCandidates(query);
    } catch (err) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: err?.message || 'AnimeTosho feed request failed.'
      };
    }

    const request = {
      title: query.title,
      titles: dedupeStrings([
        query.title,
        query.originalTitle,
        ...(query.alternateTitles || [])
      ]),
      season: Number(season) || 0,
      episode: Number(episode) || 0,
      audioPreference
    };
    // Rank broadly for language discovery, but only resolve the best few.
    const languageRanked = rankReleases(candidates, request, { limit: 50 });
    // Scan more than we resolve: the best-scored releases are often batches
    // without a DDL mirror, while a slightly lower single episode has one.
    const ranked = rankReleases(candidates, request, { limit: Math.max(this.maxCandidates * 4, 10) });

    if (ranked.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'No AnimeTosho release matched this title/episode.'
      };
    }

    const requested = String(audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';

    const resolveStartedAt = Date.now();
    const resolveBudgetMs = Math.max(15000, Math.min(this.timeoutMs, 40000));
    const ddlRaceMs = Math.max(2000, Math.min(this.ddlRaceMs, resolveBudgetMs));

    // The torrent bridge needs only a magnet, so fallbacks can be prepared up
    // front and start streaming in a few seconds. Build one for the requested
    // audio kind and one for the other kind that exists in the catalogue, so
    // the player can advertise and switch to it without another search.
    const torrentCandidates = [];
    const addTorrentCandidate = (candidate) => {
      if (!candidate || torrentCandidates.includes(candidate)) return;
      torrentCandidates.push(candidate);
    };
    if (this.torrentEnabled) {
      addTorrentCandidate(pickTorrentCandidate(ranked, requested));
      const alternateKind = requested === 'dub' ? 'sub' : 'dub';
      addTorrentCandidate(pickTorrentCandidateForKind(languageRanked, alternateKind));
    }
    const torrentSources = [];
    const torrentSourceKeys = new Set();
    for (const candidate of torrentCandidates) {
      const source = this.buildTorrentSource(candidate.release, {
        season: Number(season) || 0,
        episode: Number(episode) || 0
      });
      if (!source || !source.supported || source.isDrmProtected) continue;
      const key = source.streamId || source.uri;
      if (torrentSourceKeys.has(key)) continue;
      torrentSourceKeys.add(key);
      torrentSources.push(source);
    }
    const usableTorrentSource = torrentSources[0] || null;

    // Resolve DDL mirrors in parallel with a short race window. DDL starts
    // fastest once resolved, but a stuck mirror must never stall playback, so
    // the torrent fallback wins when DDL exceeds the window.
    const attempts = [];
    const ddlController = new AbortController();
    const ddlPromise = this.collectDdlSources(ranked, {
      signal: ddlController.signal,
      deadline: resolveStartedAt + resolveBudgetMs,
      attempts
    });
    let raceTimer = null;
    const raceResult = await Promise.race([
      ddlPromise.then((result) => ({ result })),
      new Promise((resolve) => {
        raceTimer = setTimeout(() => resolve({ timedOut: true }), ddlRaceMs);
      })
    ]);
    if (raceTimer) clearTimeout(raceTimer);

    let ddlSources = [];
    if (raceResult.result) {
      ddlSources = raceResult.result;
    } else if (!usableTorrentSource) {
      // Nothing to fall back to, so let the slow DDL attempt finish.
      ddlSources = await ddlPromise;
    } else {
      // Torrent won the race; cancel the browser work so the resolver is free.
      ddlController.abort();
      ddlPromise.catch(() => {});
    }

    const languageOptionsFor = (sources = []) => {
      const kinds = new Set();
      for (const source of sources) {
        const kind = String(source?.audioKind || '').toLowerCase();
        if (kind === 'multi') {
          kinds.add('dub');
          kinds.add('sub');
        } else if (kind === 'dub' || kind === 'sub') {
          kinds.add(kind);
        }
      }
      const options = [];
      if (kinds.has('dub')) options.push({ id: 'dub', label: 'English Dub', languageCode: 'en', isDub: true });
      if (kinds.has('sub')) options.push({ id: 'sub', label: 'Japanese (Sub)', languageCode: 'ja', isDub: false });
      return options;
    };
    const withTorrentFallbacks = (base = []) => {
      const sources = [...base];
      const keys = new Set(sources.map((source) => source.streamId || source.uri));
      for (const torrent of torrentSources) {
        const key = torrent.streamId || torrent.uri;
        if (keys.has(key)) continue;
        keys.add(key);
        sources.push(torrent);
      }
      return sources;
    };
    const finalize = (sources, message) => {
      const languages = languageOptionsFor(sources);
      const activeLanguageId = languages.find((language) => language.id === requested)?.id
        || languages[0]?.id
        || '';
      return {
        status: PLAYBACK_STATUS.AVAILABLE,
        sources,
        subtitles: [],
        languages,
        activeLanguageId,
        message
      };
    };

    if (ddlSources.length > 0) {
      // Keep the torrent(s) as secondary sources so a later DDL failure can
      // still fall back without another availability request, and so the
      // other audio kind stays playable.
      return finalize(
        withTorrentFallbacks(ddlSources),
        `AnimeTosho via ${ddlSources[0].sourceProviderId.replace('animetosho:', '')}`
      );
    }

    // Torrent fallback: used when DDL is unavailable or too slow.
    if (torrentSources.length > 0) {
      return finalize(torrentSources, 'AnimeTosho via torrent fallback');
    }

    return {
      status: PLAYBACK_STATUS.NO_STREAM_FOUND,
      sources: [],
      subtitles: [],
      languages: [],
      activeLanguageId: '',
      message: ranked[0]?.release?.ddlHosts?.length
        ? `AnimeTosho found DDL mirrors but none resolved (${attempts.slice(0, 2).join(', ') || 'timeout'}).`
        : 'AnimeTosho found releases but no DDL mirror or torrent fallback is available.'
    };
  }

  // Resolve DDL mirrors for the best-ranked releases, stopping at the overall
  // budget or when the caller aborts after the torrent fallback wins the race.
  async collectDdlSources(ranked, { signal, deadline, attempts } = {}) {
    const sources = [];
    for (const candidate of ranked) {
      if (sources.length >= this.maxCandidates) break;
      if (signal?.aborted) break;
      if (deadline && Date.now() > deadline) break;
      const release = candidate.release;
      if (!release.ddlHosts || release.ddlHosts.length === 0) continue;
      // A batch DDL link usually points at a multi-file folder. Picking "the
      // largest file" there can serve the wrong episode, so batches are only
      // used through the torrent bridge, which matches the episode by filename.
      if (release.parsed?.isBatch) continue;
      const resolved = await this.resolveReleaseDdl(release, { signal });
      if (!resolved?.ok || !resolved.directUrl) {
        attempts.push(`${release.parsed?.quality || '?'}:${(release.ddlHosts || []).join('/')}`);
        continue;
      }
      const source = normalizeSource({
        provider: this.displayName,
        sourceProviderId: `animetosho:${resolved.host}`,
        uri: resolved.directUrl,
        quality: release.parsed?.quality || 'Auto',
        audioLanguage: release.parsed?.audioLabel || 'Original',
        audioKind: release.parsed?.audioKind || 'original',
        codec: release.parsed?.codec || '',
        sizeLabel: release.sizeLabel || '',
        headers: resolved.headers || {},
        streamId: `animetosho:${resolved.host}:${hashKey(resolved.directUrl)}`
      });
      if (source && source.supported && !source.isDrmProtected) {
        sources.push(source);
      }
    }
    return sources;
  }
}
