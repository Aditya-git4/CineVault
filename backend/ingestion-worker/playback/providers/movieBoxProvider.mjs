/**
 * MovieBox Unified Provider Adapter.
 *
 * Supports BOTH:
 * - Primary backend: solo12345689/moviebox-internal-api
 *   (/search, /detail-v2/{id}, /detail/{id}, /episodes/{id}, /play-info-v2/{id}, /play-info/{id}, /stream/{id}, /subtitles/{id})
 * - Compatible alternative backend: MRM3UK/Moviebox-API2 & faisaljs/Moviebox-API
 *   (/health, /api/stream/{id}, /api/stream/{id}/captions)
 *
 * One single deduplicated MovieBox adapter — never runs two duplicate adapters against MovieBox.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource,
  normalizeSubtitle
} from '../types.mjs';
import { sanitizeProviderId, selectUnambiguousMatch } from '../mediaIdMatcher.mjs';

// MovieBox injects an anti-piracy "upgrade" clip in place of real media. The
// upstream's own recovery endpoint currently returns an empty list, so these
// URLs must never be presented as a playable movie.
const ANTI_PIRACY_PATTERNS = [
  /notice\.mp4/i,
  /macdn\.aoneroom\.com\/other\//i,
  /80da52722ee7de7a4303290af6783424/i,
  /1c7de0bd3393702d9191801f15f88f8d/i,
  /9a0461bc39da389663bf3dbb17091d3f/i,
  /b164fbfb4347792950bdfbfb563d39d9/i
];

export function isAntiPiracyPlaceholder(uri) {
  const value = String(uri || '');
  return ANTI_PIRACY_PATTERNS.some((pattern) => pattern.test(value));
}

export class MovieBoxProvider {
  constructor({
    baseUrl = '',
    authToken = '',
    enabled = true,
    timeoutMs = 9000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'moviebox';
    this.displayName = 'MovieBox';
    this.providerCode = 'MOVIEBOX';
    this.supportedMediaTypes = ['MOVIE', 'SERIES', 'ANIME'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.authToken = String(authToken || '').trim();
    this.enabled = Boolean(enabled) && this.baseUrl.length > 0;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0;
  }

  headers() {
    const h = { Accept: 'application/json' };
    if (this.authToken) {
      h.Authorization = this.authToken.toLowerCase().startsWith('bearer ')
        ? this.authToken
        : `Bearer ${this.authToken}`;
    }
    return h;
  }

  async getJson(path) {
    const resp = await fetchWithTimeout(
      this.fetchImpl,
      `${this.baseUrl}${path}`,
      { method: 'GET', headers: this.headers() },
      this.timeoutMs
    );
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  async checkHealth() {
    if (!this.isConfigured) {
      return { healthy: false, configured: false, enabled: false, message: 'MOVIEBOX_BASE_URL not set' };
    }
    if (!this.enabled) {
      return { healthy: false, configured: true, enabled: false, message: 'Disabled via configuration' };
    }
    const started = Date.now();
    for (const path of ['/health', '/openapi.json', '/']) {
      try {
        const resp = await this.getJson(path);
        if (resp.status >= 200 && resp.status < 400) {
          return {
            healthy: true,
            configured: true,
            enabled: true,
            latencyMs: Date.now() - started,
            endpoint: path,
            message: 'MovieBox backend reachable'
          };
        }
        if (resp.status === 401 || resp.status === 403) {
          return {
            healthy: false,
            configured: true,
            enabled: true,
            latencyMs: Date.now() - started,
            authRequired: true,
            message: 'MovieBox backend requires valid auth token'
          };
        }
      } catch {
        // try next probe
      }
    }
    return {
      healthy: false,
      configured: true,
      enabled: true,
      latencyMs: Date.now() - started,
      message: 'MovieBox backend unreachable'
    };
  }

  async matchMedia(target, knownIds) {
    const directId = sanitizeProviderId('MOVIEBOX', knownIds?.movieboxId);
    if (directId) {
      return { externalId: directId, title: target.title, reason: 'KNOWN_EXTERNAL_ID' };
    }
    const queries = [target.title, target.originalTitle].filter((q, idx, arr) => Boolean(q) && arr.indexOf(q) === idx);
    for (const q of queries) {
      const candidates = await this.search(q);
      const match = selectUnambiguousMatch('MOVIEBOX', target, candidates);
      if (match) return match;
    }
    return null;
  }

  async search(query) {
    const encoded = encodeURIComponent(query);
    for (const param of ['q', 'keyword', 'query']) {
      const resp = await this.getJson(`/search?${param}=${encoded}`);
      if (resp.ok && resp.data) {
        const list = Array.isArray(resp.data)
          ? resp.data
          : resp.data.items || resp.data.results || resp.data.data?.items || resp.data.data?.list || [];
        return (Array.isArray(list) ? list : []).map((item) => ({
          externalId: String(item.subjectId || item.id || item.subject_id || ''),
          title: String(item.title || item.name || ''),
          originalTitle: String(item.originalTitle || item.original_title || ''),
          releaseYear: String(item.releaseYear || item.year || ''),
          releaseDate: String(item.releaseDate || item.release_date || ''),
          mediaType: item.subjectType === 2 || /series|tv|show|drama/i.test(String(item.mediaType || item.type || ''))
            ? 'SERIES'
            : 'MOVIE'
        }));
      }
      if (resp.status !== 400 && resp.status !== 422) break;
    }
    return [];
  }

  async getEpisodes(externalId) {
    const safeId = sanitizeProviderId('MOVIEBOX', externalId);
    if (!safeId) return [];
    for (const path of [`/detail-v2/${encodeURIComponent(safeId)}`, `/episodes/${encodeURIComponent(safeId)}`, `/detail/${encodeURIComponent(safeId)}`]) {
      try {
        const resp = await this.getJson(path);
        if (!resp.ok || !resp.data) continue;
        const root = resp.data.data || resp.data;
        const rawSeasons = root.seasons || root.resource?.seasons || root.subject?.seasons || [];
        if (Array.isArray(rawSeasons) && rawSeasons.length > 0) {
          return rawSeasons.map((s, idx) => ({
            seasonNumber: Number(s.seasonNumber || s.se || s.season || idx + 1),
            label: String(s.label || s.title || `Season ${Number(s.seasonNumber || s.se || idx + 1)}`),
            episodes: Array.isArray(s.episodes)
              ? s.episodes.map((ep, epIdx) => ({
                  seasonNumber: Number(ep.seasonNumber || s.seasonNumber || s.se || idx + 1),
                  episodeNumber: Number(ep.episodeNumber || ep.ep || ep.episode || epIdx + 1),
                  title: String(ep.title || ep.name || `Episode ${epIdx + 1}`),
                  overview: String(ep.overview || ep.description || ''),
                  durationMinutes: Number(ep.durationMinutes || ep.runtime || 0),
                  thumbnailUrl: String(ep.thumbnailUrl || ep.stillUrl || ''),
                  episodeId: String(ep.episodeId || ep.id || '')
                }))
              : []
          }));
        }
      } catch {
        // try next endpoint
      }
    }
    return [];
  }

  async resolveSources({ externalId, season = 0, episode = 0, languageId = '' }) {
    const targetId = sanitizeProviderId('MOVIEBOX', languageId) || sanitizeProviderId('MOVIEBOX', externalId);
    if (!targetId) {
      return { status: PLAYBACK_STATUS.NO_PROVIDER_MATCH, sources: [], subtitles: [], message: 'Invalid MovieBox subject ID' };
    }

    const qParts = [];
    if (season > 0) qParts.push(`se=${season}`, `season=${season}`);
    if (episode > 0) qParts.push(`ep=${episode}`, `episode=${episode}`);
    const query = qParts.length > 0 ? `?${qParts.join('&')}` : '';

    // Supports both moviebox-internal-api AND Moviebox-API2 / faisaljs routes
    const endpoints = [
      `/play-info-v2/${encodeURIComponent(targetId)}${query}`,
      `/play-info/${encodeURIComponent(targetId)}${query}`,
      `/stream/${encodeURIComponent(targetId)}${query}`,
      `/api/stream/${encodeURIComponent(targetId)}${query}`
    ];

    let winning = null;
    for (const ep of endpoints) {
      try {
        const resp = await this.getJson(ep);
        if (resp.status === 401 || resp.status === 403) {
          return {
            status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
            sources: [],
            subtitles: [],
            message: 'MovieBox backend requires authentication.'
          };
        }
        if (resp.ok && resp.data) {
          winning = resp.data;
          break;
        }
      } catch {
        // try next endpoint
      }
    }

    if (!winning) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'No active stream found on MovieBox.'
      };
    }

    const root = winning.data || winning;

    // moviebox-internal-api `/stream/{id}` returns a FLAT descriptor:
    //   { url, cookie, duration, subtitles, isHls, streamId, referer, headers }
    // while `/play-info*` variants wrap a list:
    //   { streams | sources | list | downloads: [...] }.
    // Normalize both shapes so a single flat object is treated as one stream.
    const flatUrl = root.url || root.playUrl || root.streamUrl || root.src;
    const rawStreams = Array.isArray(root.streams)
      ? root.streams
      : Array.isArray(root.sources)
        ? root.sources
        : Array.isArray(root.list)
          ? root.list
          : Array.isArray(root.downloads)
            ? root.downloads
            : flatUrl
              ? [root]
              : [];

    if (root.limited === true && rawStreams.length === 0) {
      return {
        status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
        sources: [],
        subtitles: [],
        message: 'This title is restricted or limited on MovieBox.'
      };
    }

    // MovieBox CDNs gate media behind `signCookie`. The upstream exposes it both as
    // a top-level `cookie` and inside `headers.Cookie`; forward it when only the
    // top-level field is present (other compatible backends may omit `headers`).
    const sharedHeaders = { ...(root.headers || {}) };
    const cookieValue = String(root.cookie || root.signCookie || '').trim();
    if (cookieValue && !Object.keys(sharedHeaders).some((k) => k.toLowerCase() === 'cookie')) {
      sharedHeaders.Cookie = cookieValue;
    }

    const normalized = rawStreams
      .map((s) => normalizeSource({
        provider: this.displayName,
        uri: s.url || s.playUrl || s.streamUrl || s.src || s.uri,
        quality: s.quality || s.resolution || s.resolutions || s.label || 'Auto',
        heightPx: s.height || 0,
        format: s.format || s.type || '',
        mimeType: s.mimeType || s.mime_type || '',
        codec: s.codec || s.videoCodec || '',
        sizeLabel: s.sizeLabel || s.size || '',
        audioLanguage: s.language || s.audioLanguage || 'Original',
        headers: { ...sharedHeaders, ...(s.headers || {}) },
        streamId: s.id || s.streamId || '',
        isDrmProtected: Boolean(s.drm || s.isDrmProtected || s.drmProtected)
      }))
      .filter(Boolean);

    const playable = normalized.filter((s) => s.supported && !isAntiPiracyPlaceholder(s.uri));
    if (playable.length === 0 && normalized.some((s) => isAntiPiracyPlaceholder(s.uri))) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'MovieBox returned its anti-piracy placeholder clip instead of the title; this upstream currently exposes no real movie stream.'
      };
    }
    if (normalized.length > 0 && playable.length === 0) {
      const anyDrm = normalized.some((s) => s.isDrmProtected);
      return {
        status: anyDrm ? PLAYBACK_STATUS.DRM_PROTECTED : PLAYBACK_STATUS.UNSUPPORTED_FORMAT,
        sources: [],
        subtitles: [],
        message: anyDrm ? 'MovieBox stream is DRM protected.' : 'Returned stream format is not supported by Media3.'
      };
    }

    if (playable.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'MovieBox returned zero playable stream URLs.'
      };
    }

    // Collect embedded + endpoint subtitles (/subtitles/{id} or /api/stream/{id}/captions)
    let rawSubs = Array.isArray(root.subtitles || root.captions) ? (root.subtitles || root.captions) : [];
    for (const subEp of [`/subtitles/${encodeURIComponent(targetId)}${query}`, `/api/stream/${encodeURIComponent(targetId)}/captions${query}`]) {
      try {
        const subResp = await this.getJson(subEp);
        if (subResp.ok && subResp.data) {
          const extra = Array.isArray(subResp.data)
            ? subResp.data
            : subResp.data.subtitles || subResp.data.captions || subResp.data.data?.captions || [];
          if (Array.isArray(extra)) {
            rawSubs = [...rawSubs, ...extra];
            break;
          }
        }
      } catch {
        // non-fatal
      }
    }

    const subtitles = [];
    const seenSubUrls = new Set();
    rawSubs.forEach((sub, idx) => {
      const norm = normalizeSubtitle(sub, idx);
      if (norm && !seenSubUrls.has(norm.url)) {
        seenSubUrls.add(norm.url);
        subtitles.push(norm);
      }
    });

    // Attach subtitles to each normalized source as well
    const enrichedSources = playable
      .sort((a, b) => b.heightPx - a.heightPx)
      .map((s) => ({ ...s, subtitles }));

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      externalId: targetId,
      sources: enrichedSources,
      subtitles,
      message: null
    };
  }
}
