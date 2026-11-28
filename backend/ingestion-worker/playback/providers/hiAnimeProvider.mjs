/**
 * HiAnime Optional Fallback Provider Adapter (adapted from n1yshi/HiAnime-API).
 *
 * Per requirements:
 * - Kept OPTIONAL and DISABLED by default (`HIANIME_ENABLED=true` required).
 * - Independent timeout, health check, response parser, and error isolation.
 * - Extracts HLS master playlist, required CDN Referer header, and VTT subtitle tracks.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource,
  normalizeSubtitle
} from '../types.mjs';
import { sanitizeProviderId, selectUnambiguousMatch } from '../mediaIdMatcher.mjs';

export class HiAnimeProvider {
  constructor({
    baseUrl = '',
    enabled = false, // Disabled by default until explicitly enabled & tested
    timeoutMs = 8000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'hianime';
    this.displayName = 'HiAnime';
    this.providerCode = 'HIANIME';
    this.supportedMediaTypes = ['ANIME'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.enabled = Boolean(enabled) && this.baseUrl.length > 0;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0;
  }

  async getJson(path) {
    const resp = await fetchWithTimeout(
      this.fetchImpl,
      `${this.baseUrl}${path}`,
      { method: 'GET', headers: { Accept: 'application/json' } },
      this.timeoutMs
    );
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  async checkHealth() {
    if (!this.isConfigured) {
      return { healthy: false, configured: false, enabled: false, message: 'HIANIME_BASE_URL not set (optional fallback)' };
    }
    if (!this.enabled) {
      return { healthy: false, configured: true, enabled: false, message: 'Optional fallback disabled by default (set HIANIME_ENABLED=true)' };
    }
    const started = Date.now();
    for (const path of ['/health', '/api/v1/hianime/home', '/']) {
      try {
        const resp = await this.getJson(path);
        if (resp.status >= 200 && resp.status < 400) {
          return {
            healthy: true,
            configured: true,
            enabled: true,
            latencyMs: Date.now() - started,
            endpoint: path,
            message: 'HiAnime API reachable'
          };
        }
      } catch {
        // try next
      }
    }
    return {
      healthy: false,
      configured: true,
      enabled: true,
      latencyMs: Date.now() - started,
      message: 'HiAnime API unreachable'
    };
  }

  async matchMedia(target, knownIds) {
    const directId = sanitizeProviderId('HIANIME', knownIds?.hianimeId);
    if (directId) {
      return { externalId: directId, title: target.title, reason: 'KNOWN_EXTERNAL_ID' };
    }
    const queries = [target.title, target.originalTitle].filter((q, idx, arr) => Boolean(q) && arr.indexOf(q) === idx);
    for (const q of queries) {
      const candidates = await this.search(q);
      const match = selectUnambiguousMatch('HIANIME', target, candidates);
      if (match) return match;
    }
    return null;
  }

  async search(query) {
    const encoded = encodeURIComponent(query);
    for (const path of [`/api/v1/hianime/search?q=${encoded}`, `/search?q=${encoded}`]) {
      try {
        const resp = await this.getJson(path);
        if (!resp.ok || !resp.data) continue;
        const root = resp.data.data || resp.data;
        const list = root.animes || root.results || root.items || [];
        return (Array.isArray(list) ? list : []).map((a) => ({
          externalId: String(a.id || ''),
          title: String(a.name || a.title || ''),
          originalTitle: String(a.jname || a.originalTitle || ''),
          releaseYear: String(a.releaseYear || ''),
          mediaType: 'ANIME'
        }));
      } catch {
        // try next
      }
    }
    return [];
  }

  async getEpisodes(externalId) {
    const safeId = sanitizeProviderId('HIANIME', externalId);
    if (!safeId) return [];
    for (const path of [`/api/v1/hianime/anime/${encodeURIComponent(safeId)}/episodes`, `/episodes/${encodeURIComponent(safeId)}`]) {
      try {
        const resp = await this.getJson(path);
        if (!resp.ok || !resp.data) continue;
        const root = resp.data.data || resp.data;
        const eps = root.episodes || [];
        if (Array.isArray(eps) && eps.length > 0) {
          return [{
            seasonNumber: 1,
            label: 'Season 1',
            episodes: eps.map((ep, idx) => ({
              seasonNumber: 1,
              episodeNumber: Number(ep.number || ep.episodeNumber || idx + 1),
              title: String(ep.title || `Episode ${idx + 1}`),
              episodeId: String(ep.episodeId || ep.id || '')
            }))
          }];
        }
      } catch {
        // try next
      }
    }
    return [];
  }

  async resolveSources({ externalId, episode = 1, audioPreference = 'sub' }) {
    const safeId = sanitizeProviderId('HIANIME', externalId);
    if (!safeId) {
      return { status: PLAYBACK_STATUS.NO_PROVIDER_MATCH, sources: [], subtitles: [], message: 'Invalid HiAnime ID' };
    }

    // Resolve the specific episodeId from episode listing
    const seasons = await this.getEpisodes(safeId);
    const epObj = seasons[0]?.episodes?.find((e) => e.episodeNumber === Number(episode || 1))
      || seasons[0]?.episodes?.[0];
    const episodeId = epObj?.episodeId;
    if (!episodeId) {
      return { status: PLAYBACK_STATUS.NO_STREAM_FOUND, sources: [], subtitles: [], message: 'HiAnime episode ID not found.' };
    }

    const category = audioPreference === 'dub' ? 'dub' : 'sub';
    const resp = await this.getJson(
      `/api/v1/hianime/episode/sources?id=${encodeURIComponent(episodeId)}&category=${category}`
    );
    if (!resp.ok || !resp.data) {
      return { status: PLAYBACK_STATUS.NO_STREAM_FOUND, sources: [], subtitles: [], message: 'HiAnime episode sources unavailable.' };
    }

    const root = resp.data.data || resp.data;
    const rawTracks = root.tracks || root.subtitles || [];
    const subtitles = (Array.isArray(rawTracks) ? rawTracks : [])
      .filter((t) => !t.kind || t.kind === 'captions' || t.kind === 'subtitles')
      .map((t, idx) => normalizeSubtitle({ url: t.file || t.url, label: t.label || t.lang, language: t.lang || t.label }, idx))
      .filter(Boolean);

    const intro = root.intro && Number(root.intro.end) > Number(root.intro.start)
      ? {
          startSec: Number(root.intro.start),
          endSec: Number(root.intro.end),
          startMs: Math.round(Number(root.intro.start) * 1000),
          endMs: Math.round(Number(root.intro.end) * 1000)
        }
      : null;

    const rawSources = root.sources || [];
    const sources = (Array.isArray(rawSources) ? rawSources : [])
      .map((s) => normalizeSource({
        provider: this.displayName,
        uri: s.url || s.file,
        format: s.type === 'hls' ? 'HLS' : (s.format || ''),
        quality: s.quality || 'Auto',
        audioLanguage: category === 'dub' ? 'English (Dub)' : 'Japanese (Sub)',
        headers: root.headers || {},
        subtitles,
        introSkip: intro
      }))
      .filter((s) => s && s.supported);

    if (sources.length === 0) {
      return { status: PLAYBACK_STATUS.NO_STREAM_FOUND, sources: [], subtitles: [], message: 'HiAnime returned zero playable streams.' };
    }

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      externalId: safeId,
      sources,
      subtitles,
      message: null
    };
  }
}
