/**
 * Playback source verifier.
 *
 * Torrent providers (Torrentio, Nyaa, AnimeTosho) only know that an indexer
 * advertised a release. They do not know whether the swarm still has peers or
 * whether the selected file can deliver bytes. Historically the app opened the
 * first ranked magnet and buffered until the player gave up, which is exactly
 * what produced the "Venom / Panchayat never starts" reports.
 *
 * This verifier asks the torrent bridge to fetch metadata and read a small
 * window of the selected file. Verified sources are returned first so playback
 * starts on something that is actually live. Sources whose swarm returned
 * metadata but were too slow to deliver bytes come next (they are alive, just
 * slow to ramp up); sources with no peers are dropped when a live alternative
 * exists. If every probe failed we keep the original list so a transient
 * bridge outage never blocks all playback.
 */

import { fetchWithTimeout } from './types.mjs';

const MIN_TOKEN_LEN = 16;

function isTorrentSource(source) {
  const providerId = String(source?.sourceProviderId || '').toLowerCase();
  if (providerId.includes('torrent')) return true;
  return /\/api\/torrent\/(?:stream|probe)\b/i.test(String(source?.uri || ''));
}

/**
 * Coarse throughput buckets. A probe that only reports "bytes arrived" would
 * rank a 30 KB/s swarm beside a 2 MB/s one; that is how a movie starts fine and
 * then starves an hour later. Buckets keep the provider's audio/quality order
 * inside each tier while pushing clearly sub-bitrate swarms down.
 */
/**
 * A bridge that is merely overloaded did not judge the source at all. Treat
 * that as unknown instead of dead, otherwise concurrent resolves would hide
 * perfectly playable sources for the whole failure TTL.
 */
function isTransientProbeFailure(reason) {
  return /capacity|busy|too many|retry shortly|temporar/i.test(String(reason || ''));
}

function speedBucket(source) {
  const bps = Number(source?.probeSpeedBps || 0);
  if (!(bps > 0)) return 1; // unknown (old bridge) — neutral
  if (bps >= 1_000_000) return 0;
  if (bps >= 400_000) return 1;
  if (bps >= 150_000) return 2;
  return 3;
}

function cacheKeyFor(source, season, episode) {
  return [
    String(source?.streamId || ''),
    String(source?.uri || ''),
    Number(season) || 0,
    Number(episode) || 0
  ].join('|');
}

export class SourceVerifier {
  constructor({
    bridgeBaseUrl = '',
    bridgeToken = '',
    timeoutMs = 20_000,
    // Total budget for one resolve. The verifier probes the whole result set in
    // parallel, so this is a safety cap rather than the expected wait: dead
    // magnets fail at ~5s and slow ones at the bridge's 12s metadata timeout.
    deadlineMs = 20_000,
    cacheTtlMs = 10 * 60 * 1000,
    failureTtlMs = 2 * 60 * 1000,
    concurrency = 8,
    minVerified = 3,
    maxProbe = 12,
    fetchImpl = fetch
  } = {}) {
    this.bridgeBaseUrl = String(bridgeBaseUrl || '').trim().replace(/\/+$/, '');
    this.bridgeToken = String(bridgeToken || '').trim();
    this.timeoutMs = Math.max(3_000, Number(timeoutMs) || 20_000);
    this.deadlineMs = Math.max(1_000, Number(deadlineMs) || 20_000);
    this.cacheTtlMs = Math.max(0, Number(cacheTtlMs) || 0);
    this.failureTtlMs = Math.max(0, Number(failureTtlMs) || 0);
    this.concurrency = Math.max(1, Math.min(8, Number(concurrency) || 8));
    this.minVerified = Math.max(1, Number(minVerified) || 3);
    this.maxProbe = Math.max(1, Number(maxProbe) || 12);
    this.fetchImpl = fetchImpl;
    this.cache = new Map();
  }

  get configured() {
    return Boolean(this.bridgeBaseUrl) && this.bridgeToken.length >= MIN_TOKEN_LEN;
  }

  /** Build a probe URL from a provider source, preserving season/episode/fileIdx. */
  buildProbeUrl(source) {
    let sourceUrl;
    try {
      sourceUrl = new URL(String(source?.uri || ''));
    } catch {
      return '';
    }
    const magnet = sourceUrl.searchParams.get('magnet');
    if (!magnet) return '';
    const probeUrl = new URL(`${this.bridgeBaseUrl}/api/torrent/probe`);
    probeUrl.searchParams.set('magnet', magnet);
    for (const key of ['season', 'episode', 'fileIdx']) {
      const value = sourceUrl.searchParams.get(key);
      if (value !== null && value !== '') probeUrl.searchParams.set(key, value);
    }
    return probeUrl.toString();
  }

  cached(key) {
    const entry = this.cache.get(key);
    if (!entry) return null;
    const ttl = entry.result.ok ? this.cacheTtlMs : this.failureTtlMs;
    if (ttl <= 0 || Date.now() - entry.savedAt >= ttl) {
      this.cache.delete(key);
      return null;
    }
    return entry.result;
  }

  remember(key, result) {
    if (!this.cacheTtlMs && !this.failureTtlMs) return;
    this.cache.set(key, { result, savedAt: Date.now() });
    if (this.cache.size > 500) {
      const oldest = [...this.cache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
      if (oldest) this.cache.delete(oldest[0]);
    }
  }

  async probe(source, { season = 0, episode = 0, timeoutMs = this.timeoutMs } = {}) {
    const key = cacheKeyFor(source, season, episode);
    const cached = this.cached(key);
    if (cached) return cached;

    const probeUrl = this.buildProbeUrl(source);
    if (!probeUrl) {
      const result = { ok: false, reason: 'source has no magnet' };
      this.remember(key, result);
      return result;
    }

    const startedAt = Date.now();
    try {
      const response = await fetchWithTimeout(
        this.fetchImpl,
        probeUrl,
        {
          method: 'GET',
          headers: {
            Accept: 'application/json',
            'X-Internal-Token': this.bridgeToken
          }
        },
        timeoutMs
      );
      if (!response.ok) {
        const result = {
          ok: false,
          reason: `bridge probe HTTP ${response.status}`,
          latencyMs: Date.now() - startedAt
        };
        this.remember(key, result);
        return result;
      }
      const payload = await response.json();
      const result = {
        ok: payload?.ok === true,
        alive: payload?.alive === true,
        reason: String(payload?.reason || ''),
        peers: Number(payload?.peers || 0),
        // Bytes/second measured over a short sample. Older bridges omit this;
        // treat that as unknown rather than "slow".
        speedBps: Number(payload?.speedBps || 0),
        latencyMs: Number(payload?.latencyMs || (Date.now() - startedAt))
      };
      this.remember(key, result);
      return result;
    } catch (err) {
      const result = {
        ok: false,
        reason: err?.name === 'AbortError' ? 'bridge probe timed out' : (err?.message || 'bridge probe failed'),
        latencyMs: Date.now() - startedAt
      };
      this.remember(key, result);
      return result;
    }
  }

  /**
   * Return `sources` with verified entries first and failed entries removed
   * when at least one source verified. Relative order inside each group is
   * preserved so provider audio/quality ranking still wins among equals.
   */
  async verify(sources = [], { season = 0, episode = 0 } = {}) {
    if (!this.configured || !Array.isArray(sources) || sources.length === 0) return sources;

    const targets = sources.filter(isTorrentSource).slice(0, this.maxProbe);
    if (targets.length === 0) return sources;

    const results = new Map();
    let verifiedCount = 0;
    const startedAt = Date.now();

    for (let index = 0; index < targets.length; index += this.concurrency) {
      const remaining = this.deadlineMs - (Date.now() - startedAt);
      // Leave a little room for the response to serialise; probing with less
      // than a second left cannot produce a trustworthy verdict anyway.
      if (remaining < 1_000) break;
      const batch = targets.slice(index, index + this.concurrency);
      const probeTimeout = Math.min(this.timeoutMs, Math.max(1_000, remaining));
      const settled = await Promise.allSettled(
        batch.map((source) => this.probe(source, { season, episode, timeoutMs: probeTimeout }))
      );
      settled.forEach((entry, offset) => {
        const source = batch[offset];
        const result = entry.status === 'fulfilled'
          ? entry.value
          : { ok: false, reason: entry.reason?.message || 'probe failed' };
        results.set(source, result);
        if (result.ok) verifiedCount += 1;
      });
      if (verifiedCount >= this.minVerified) break;
    }

    const verified = [];
    const alive = [];
    const unknown = [];
    const failed = [];
    for (const source of sources) {
      const result = results.get(source);
      if (result?.ok) {
        verified.push({
          ...source,
          verified: true,
          probeSpeedBps: Math.max(0, Number(result.speedBps || 0))
        });
      } else if (result?.alive) {
        alive.push({ ...source, verified: null, alive: true });
      } else if (result && isTransientProbeFailure(result.reason)) {
        unknown.push({ ...source, verified: null });
      } else if (result) {
        failed.push({ ...source, verified: false });
      } else {
        unknown.push({ ...source, verified: null });
      }
    }

    // A verified source that only trickles is not equal to one that can feed
    // the whole movie. Array#sort is stable, so audio/quality order survives
    // inside each throughput tier.
    verified.sort((a, b) => speedBucket(a) - speedBucket(b));

    // Never turn a bridge outage into "no sources": if nothing verified, keep
    // the provider's original list and let the app's watchdog advance.
    if (verified.length === 0 && alive.length === 0) return sources;
    // Prefer streams that delivered bytes, then swarms that at least returned
    // metadata, then sources the deadline did not reach. Hard failures are
    // dropped so the player never starts on a magnet with no peers.
    if (verified.length > 0) return [...verified, ...alive, ...unknown];
    return [...alive, ...unknown];
  }
}

export { isTorrentSource };
