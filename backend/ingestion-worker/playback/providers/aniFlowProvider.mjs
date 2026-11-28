/**
 * AniFlow Anime Provider Adapter (adapted from realmichaelstetson/AniFlow-API routes).
 *
 * Uses AniList or MyAnimeList (MAL) IDs directly:
 * - /m3u8/ani/{anilistId}/{episode}/{audio}?server={serverEngine}
 * - /m3u8/mal/{malId}/{episode}/{audio}?server={serverEngine}
 *
 * Verifies that the returned HLS playlist actually responds with HTTP 200 and an `#EXTM3U` manifest
 * before reporting AVAILABLE to Android Media3.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource
} from '../types.mjs';

export class AniFlowProvider {
  constructor({
    baseUrl = '',
    enabled = true,
    defaultServer = 'flow',
    timeoutMs = 8000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'aniflow';
    this.displayName = 'AniFlow';
    this.providerCode = 'ANIFLOW';
    this.supportedMediaTypes = ['ANIME'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.enabled = Boolean(enabled) && this.baseUrl.length > 0;
    this.defaultServer = defaultServer;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0;
  }

  async checkHealth() {
    if (!this.isConfigured) {
      return { healthy: false, configured: false, enabled: false, message: 'ANIFLOW_BASE_URL not set' };
    }
    if (!this.enabled) {
      return { healthy: false, configured: true, enabled: false, message: 'Disabled via configuration' };
    }
    const started = Date.now();
    for (const path of ['/health', '/']) {
      try {
        const resp = await fetchWithTimeout(this.fetchImpl, `${this.baseUrl}${path}`, { method: 'GET' }, this.timeoutMs);
        if (resp.status >= 200 && resp.status < 400) {
          return {
            healthy: true,
            configured: true,
            enabled: true,
            latencyMs: Date.now() - started,
            endpoint: path,
            message: 'AniFlow service reachable'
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
      message: 'AniFlow service unreachable'
    };
  }

  /**
   * Matches strictly by AniList ID or MAL ID (never guessing arbitrary IDs).
   */
  async matchMedia(target, knownIds) {
    if (knownIds?.anilistId) {
      return { externalId: `ani:${knownIds.anilistId}`, title: target.title, reason: 'EXACT_ANILIST_ID' };
    }
    if (knownIds?.malId) {
      return { externalId: `mal:${knownIds.malId}`, title: target.title, reason: 'EXACT_MAL_ID' };
    }
    return null;
  }

  async resolveSources({ externalId, episode = 1, audioPreference = 'sub' }) {
    const epNum = Math.max(1, Number(episode || 1));
    const [scheme, idVal] = String(externalId || '').split(':');
    if (!idVal || (scheme !== 'ani' && scheme !== 'mal')) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [],
        subtitles: [],
        message: 'AniFlow requires a valid AniList or MAL ID.'
      };
    }

    const audioChoices = audioPreference === 'dub' ? ['dub', 'sub'] : ['sub', 'dub'];
    const verifiedSources = [];

    for (const audio of audioChoices) {
      const m3u8Url = `${this.baseUrl}/m3u8/${scheme}/${encodeURIComponent(idVal)}/${epNum}/${audio}?server=${encodeURIComponent(this.defaultServer)}`;
      try {
        const resp = await fetchWithTimeout(
          this.fetchImpl,
          m3u8Url,
          { method: 'GET', headers: { Accept: 'application/vnd.apple.mpegurl, application/x-mpegURL, text/plain' } },
          this.timeoutMs
        );
        if (resp.status === 401 || resp.status === 403) {
          return {
            status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
            sources: [],
            subtitles: [],
            message: 'AniFlow endpoint requires authorization.'
          };
        }
        if (!resp.ok) continue;
        const manifestText = await resp.text();
        // Verify genuine HLS playlist before reporting playable
        if (manifestText.trim().startsWith('#EXTM3U')) {
          const source = normalizeSource({
            provider: this.displayName,
            uri: m3u8Url,
            format: 'HLS',
            mimeType: 'application/x-mpegURL',
            quality: 'Auto',
            audioLanguage: audio === 'dub' ? 'English (Dub)' : 'Japanese (Sub)'
          });
          if (source) verifiedSources.push(source);
        }
      } catch {
        // try alternate audio track
      }
    }

    if (verifiedSources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'AniFlow did not return a valid HLS (#EXTM3U) manifest for this episode.'
      };
    }

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      externalId,
      sources: verifiedSources,
      subtitles: [],
      message: null
    };
  }
}
