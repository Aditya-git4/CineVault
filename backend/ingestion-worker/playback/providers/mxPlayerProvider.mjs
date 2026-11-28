/**
 * MX Player Provider Adapter (inspired by solo12345689/mxplayer-api architecture).
 *
 * Strictly enforces legitimate access & DRM policies:
 * - Rejects DRM-protected streams (`drmProtect`, Widevine/PlayReady, encrypted thirdParty streams).
 * - Rejects auth-gated / paywalled / ineligible content without attempting circumvention.
 * - Supports movies and TV series with HLS and DASH streams when legitimately accessible.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource,
  normalizeSubtitle
} from '../types.mjs';
import { sanitizeProviderId, selectUnambiguousMatch } from '../mediaIdMatcher.mjs';

export class MXPlayerProvider {
  constructor({
    baseUrl = '',
    enabled = true,
    timeoutMs = 8000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'mxplayer';
    this.displayName = 'MX Player';
    this.providerCode = 'MXPLAYER';
    this.supportedMediaTypes = ['MOVIE', 'SERIES'];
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
      return { healthy: false, configured: false, enabled: false, message: 'MXPLAYER_BASE_URL not set' };
    }
    if (!this.enabled) {
      return { healthy: false, configured: true, enabled: false, message: 'Disabled via configuration' };
    }
    const started = Date.now();
    for (const path of ['/health', '/']) {
      try {
        const resp = await this.getJson(path);
        if (resp.status >= 200 && resp.status < 400) {
          return {
            healthy: true,
            configured: true,
            enabled: true,
            latencyMs: Date.now() - started,
            endpoint: path,
            message: 'MX Player API reachable'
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
      message: 'MX Player API unreachable'
    };
  }

  async matchMedia(target, knownIds) {
    const directId = sanitizeProviderId('MXPLAYER', knownIds?.mxplayerId);
    if (directId) {
      return { externalId: directId, title: target.title, reason: 'KNOWN_EXTERNAL_ID' };
    }
    const queries = [target.title, target.originalTitle].filter((q, idx, arr) => Boolean(q) && arr.indexOf(q) === idx);
    for (const q of queries) {
      const candidates = await this.search(q);
      const match = selectUnambiguousMatch('MXPLAYER', target, candidates);
      if (match) return match;
    }
    return null;
  }

  async search(query) {
    const encoded = encodeURIComponent(query);
    for (const path of [`/search?q=${encoded}`, `/v1/web/search/resultv2?query=${encoded}`]) {
      try {
        const resp = await this.getJson(path);
        if (!resp.ok || !resp.data) continue;
        const list = Array.isArray(resp.data)
          ? resp.data
          : resp.data.items || resp.data.results || resp.data.sections?.flatMap((s) => s.items || []) || [];
        return (Array.isArray(list) ? list : []).map((item) => ({
          externalId: String(item.id || item.contentId || ''),
          title: String(item.title || item.name || ''),
          releaseYear: String(item.releaseYear || item.releaseDate || ''),
          mediaType: /tvshow|series|episode|web/i.test(String(item.type || item.mediaType || '')) ? 'SERIES' : 'MOVIE'
        }));
      } catch {
        // try next
      }
    }
    return [];
  }

  async getEpisodes(externalId) {
    const safeId = sanitizeProviderId('MXPLAYER', externalId);
    if (!safeId) return [];
    try {
      const resp = await this.getJson(`/episodes/${encodeURIComponent(safeId)}`);
      if (!resp.ok || !resp.data) return [];
      const seasons = resp.data.seasons || [];
      return Array.isArray(seasons) ? seasons : [];
    } catch {
      return [];
    }
  }

  async resolveSources({ externalId, season = 0, episode = 0 }) {
    const safeId = sanitizeProviderId('MXPLAYER', externalId);
    if (!safeId) {
      return { status: PLAYBACK_STATUS.NO_PROVIDER_MATCH, sources: [], subtitles: [], message: 'Invalid MX Player ID' };
    }

    const query = season > 0 && episode > 0 ? `?season=${season}&episode=${episode}` : '';
    let payload = null;
    for (const path of [`/stream/${encodeURIComponent(safeId)}${query}`, `/detail/${encodeURIComponent(safeId)}${query}`, `/v1/web/detail/video?id=${encodeURIComponent(safeId)}`]) {
      try {
        const resp = await this.getJson(path);
        if (resp.status === 401 || resp.status === 403) {
          return {
            status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
            sources: [],
            subtitles: [],
            message: 'MX Player content requires sign-in or subscription.'
          };
        }
        if (resp.ok && resp.data) {
          payload = resp.data.data || resp.data;
          break;
        }
      } catch {
        // try next
      }
    }

    if (!payload) {
      return { status: PLAYBACK_STATUS.NO_STREAM_FOUND, sources: [], subtitles: [], message: 'MX Player detail/stream unavailable.' };
    }

    const streamObj = payload.stream || payload;

    // Strict DRM & Entitlement Rejection — never circumvent protections
    const isDrm = Boolean(
      payload.drmProtect ||
      payload.isDrm ||
      streamObj.drmProtect ||
      streamObj.isDrm ||
      streamObj.widevine ||
      streamObj.thirdParty?.drmProtect ||
      (streamObj.provider && /drm|widevine|playready/i.test(String(streamObj.provider)))
    );
    if (isDrm) {
      return {
        status: PLAYBACK_STATUS.DRM_PROTECTED,
        sources: [],
        subtitles: [],
        message: 'MX Player title is DRM-protected and cannot be streamed here.'
      };
    }

    if (payload.requiresAuth === true || payload.isPremium === true || payload.entitlementRequired === true) {
      return {
        status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
        sources: [],
        subtitles: [],
        message: 'MX Player title requires account entitlement.'
      };
    }

    const candidates = [];
    const hls = streamObj.hls || {};
    const dash = streamObj.dash || {};
    const audioLang = Array.isArray(payload.languages) ? String(payload.languages[0] || 'Hindi') : String(payload.language || 'Original');

    for (const [tier, quality] of [['high', '1080p'], ['main', '720p'], ['base', '480p']]) {
      if (hls[tier]) {
        candidates.push({ uri: hls[tier], format: 'HLS', quality, audioLanguage: audioLang });
      }
      if (dash[tier]) {
        candidates.push({ uri: dash[tier], format: 'DASH', quality, audioLanguage: audioLang });
      }
    }

    if (Array.isArray(payload.streams)) {
      for (const s of payload.streams) {
        if (s.drmProtect || s.isDrm) continue;
        candidates.push({
          uri: s.url || s.uri,
          format: s.format || '',
          quality: s.quality || 'Auto',
          audioLanguage: s.audioLanguage || audioLang,
          headers: s.headers || {}
        });
      }
    }

    const subtitles = (Array.isArray(payload.subtitles) ? payload.subtitles : [])
      .map(normalizeSubtitle)
      .filter(Boolean);

    const sources = candidates
      .map((c) => normalizeSource({ ...c, provider: this.displayName, subtitles }))
      .filter((s) => s && s.supported);

    if (sources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'No clear (non-DRM) HLS/DASH stream returned by MX Player.'
      };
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
