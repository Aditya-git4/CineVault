/**
 * Authorized Jellyfin Personal Media Server Provider Adapter.
 *
 * Connects ONLY to the user's own Jellyfin server configured via server-side environment variables:
 *   JELLYFIN_BASE_URL=https://jellyfin.yourdomain.com
 *   JELLYFIN_API_KEY=<user-generated-api-key>
 *   JELLYFIN_USER_ID=<optional-jellyfin-user-id>
 *
 * Architecture:
 * - Delivers direct HTTP/HLS/MP4 streams from the user's Jellyfin server straight to Android Media3
 *   (no EC2 server-side video transcoding!).
 * - Matches Movies, TV Episodes, and Anime by ProviderIds (Tmdb / Imdb) or exact title + year.
 * - Extracts available external subtitle tracks (VTT/SRT) and sends Jellyfin auth via headers.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource,
  normalizeSubtitle
} from '../types.mjs';
import { extractYear, normalizeTitle } from '../mediaIdMatcher.mjs';

export class JellyfinProvider {
  constructor({
    baseUrl = '',
    apiKey = '',
    userId = '',
    enabled = true,
    timeoutMs = 8000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'jellyfin';
    this.displayName = 'Jellyfin (Personal Server)';
    this.providerCode = 'JELLYFIN';
    this.isOptional = true;
    this.isAuthorizedPersonal = true;
    this.supportedMediaTypes = ['MOVIE', 'SERIES', 'ANIME'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.apiKey = String(apiKey || '').trim();
    this.userId = String(userId || '').trim();
    this.enabled = Boolean(enabled) && this.baseUrl.length > 0 && this.apiKey.length > 0;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
    this.resolvedUserId = this.userId;
  }

  get isConfigured() {
    return this.baseUrl.length > 0 && this.apiKey.length > 0;
  }

  authHeaders() {
    return {
      Accept: 'application/json',
      'X-Emby-Token': this.apiKey,
      Authorization: `MediaBrowser Client="CineVault", Device="Android", DeviceId="cinevault-backend", Version="1.1.0", Token="${this.apiKey}"`
    };
  }

  async getJson(path) {
    const resp = await fetchWithTimeout(
      this.fetchImpl,
      `${this.baseUrl}${path}`,
      { method: 'GET', headers: this.authHeaders() },
      this.timeoutMs
    );
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data };
  }

  async ensureUserId() {
    if (this.resolvedUserId) return this.resolvedUserId;
    const resp = await this.getJson('/Users');
    if (resp.ok && Array.isArray(resp.data) && resp.data.length > 0) {
      this.resolvedUserId = String(resp.data[0].Id || '');
    }
    return this.resolvedUserId;
  }

  async checkHealth() {
    if (!this.isConfigured) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        message: 'JELLYFIN_BASE_URL / JELLYFIN_API_KEY not set (optional personal media server)'
      };
    }
    const started = Date.now();
    try {
      const resp = await this.getJson('/System/Info');
      const latencyMs = Date.now() - started;
      if (resp.status === 401 || resp.status === 403) {
        return {
          healthy: false,
          configured: true,
          enabled: true,
          latencyMs,
          authRequired: true,
          message: 'Jellyfin rejected JELLYFIN_API_KEY'
        };
      }
      if (resp.ok && resp.data) {
        return {
          healthy: true,
          configured: true,
          enabled: true,
          latencyMs,
          endpoint: '/System/Info',
          serverName: String(resp.data.ServerName || 'Jellyfin'),
          version: String(resp.data.Version || ''),
          message: `Jellyfin connected (${resp.data.ServerName || 'Personal Server'})`
        };
      }
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs,
        message: `Jellyfin returned HTTP ${resp.status}`
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError' ? 'Jellyfin health check timed out' : (err?.message || 'Jellyfin unreachable')
      };
    }
  }

  async listLibraryItems(limit = 50) {
    if (!this.enabled) return [];
    const uid = await this.ensureUserId();
    if (!uid) return [];
    const resp = await this.getJson(
      `/Users/${encodeURIComponent(uid)}/Items?Recursive=true&IncludeItemTypes=Movie,Episode,Video&Fields=Overview,ProviderIds,MediaSources,RunTimeTicks&SortBy=DateCreated&SortOrder=Descending&Limit=${Math.max(1, Math.min(100, limit))}`
    );
    if (!resp.ok || !Array.isArray(resp.data?.Items)) return [];
    return resp.data.Items.map((item) => ({
      id: `jellyfin_${item.Id}`,
      sourceKind: 'JELLYFIN',
      jellyfinItemId: String(item.Id),
      title: item.SeriesName ? `${item.SeriesName} — S${item.ParentIndexNumber || 1}E${item.IndexNumber || 1} ${item.Name || ''}`.trim() : String(item.Name || 'Untitled'),
      mediaType: item.Type === 'Episode' ? 'SERIES' : 'MOVIE',
      seasonNumber: Number(item.ParentIndexNumber || 0),
      episodeNumber: Number(item.IndexNumber || 0),
      releaseYear: item.ProductionYear ? String(item.ProductionYear) : '',
      overview: String(item.Overview || '').trim(),
      posterUrl: `${this.baseUrl}/Items/${encodeURIComponent(item.Id)}/Images/Primary?maxWidth=400`,
      durationMinutes: item.RunTimeTicks ? Math.round(Number(item.RunTimeTicks) / 600_000_000) : 0,
      format: 'DIRECT'
    }));
  }

  async matchMedia(target, knownIds = {}) {
    if (!this.enabled) return null;
    const uid = await this.ensureUserId();
    if (!uid) return null;

    const isSeries = target.mediaType === 'SERIES' || target.mediaType === 'ANIME';
    const itemTypes = isSeries ? 'Series' : 'Movie';
    const searchTerm = String(target.title || target.originalTitle || '').trim();
    if (!searchTerm) return null;

    const resp = await this.getJson(
      `/Users/${encodeURIComponent(uid)}/Items?Recursive=true&IncludeItemTypes=${itemTypes}&SearchTerm=${encodeURIComponent(searchTerm)}&Fields=ProviderIds,ProductionYear&Limit=10`
    );
    if (!resp.ok || !Array.isArray(resp.data?.Items)) return null;

    const items = resp.data.Items;
    // 1. Exact TMDB or IMDb ProviderId match
    for (const item of items) {
      const pids = item.ProviderIds || {};
      if (knownIds.tmdbId && String(pids.Tmdb || '') === String(knownIds.tmdbId)) {
        return { externalId: String(item.Id), title: String(item.Name || target.title), reason: 'JELLYFIN_TMDB_ID' };
      }
      if (knownIds.imdbId && String(pids.Imdb || '').toLowerCase() === String(knownIds.imdbId).toLowerCase()) {
        return { externalId: String(item.Id), title: String(item.Name || target.title), reason: 'JELLYFIN_IMDB_ID' };
      }
    }

    // 2. Unambiguous exact title + year match
    const normTarget = normalizeTitle(searchTerm);
    const targetYear = extractYear(target.releaseYear || target.releaseDate);
    for (const item of items) {
      const normCand = normalizeTitle(item.Name || '');
      const candYear = Number(item.ProductionYear || 0);
      if (normCand === normTarget && (!targetYear || !candYear || Math.abs(targetYear - candYear) <= 1)) {
        return { externalId: String(item.Id), title: String(item.Name || target.title), reason: 'JELLYFIN_EXACT_TITLE_YEAR' };
      }
    }

    return null;
  }

  async resolveItemDirectStream(jellyfinItemId) {
    const cleanId = String(jellyfinItemId || '').replace(/^jellyfin_/, '').trim();
    if (!/^[A-Za-z0-9_-]{4,64}$/.test(cleanId)) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [],
        subtitles: [],
        message: 'Invalid Jellyfin item ID.'
      };
    }

    const uid = await this.ensureUserId();
    const infoResp = await this.getJson(`/Items/${encodeURIComponent(cleanId)}/PlaybackInfo${uid ? `?UserId=${encodeURIComponent(uid)}` : ''}`);
    if (infoResp.status === 401 || infoResp.status === 403) {
      return {
        status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
        sources: [],
        subtitles: [],
        message: 'Jellyfin rejected the configured API key.'
      };
    }

    const mediaSources = Array.isArray(infoResp.data?.MediaSources) ? infoResp.data.MediaSources : [];
    const primaryMediaSource = mediaSources[0];
    const mediaSourceId = String(primaryMediaSource?.Id || cleanId);
    const container = String(primaryMediaSource?.Container || 'mp4').toLowerCase().split(',')[0];

    const subtitles = [];
    const streams = Array.isArray(primaryMediaSource?.MediaStreams) ? primaryMediaSource.MediaStreams : [];
    streams.forEach((stream, idx) => {
      if (stream.Type === 'Subtitle' && stream.IsTextSubtitleStream) {
        const subUrl = `${this.baseUrl}/Videos/${encodeURIComponent(cleanId)}/${encodeURIComponent(mediaSourceId)}/Subtitles/${stream.Index}/0/Stream.vtt`;
        const norm = normalizeSubtitle({
          id: `jf_sub_${stream.Index}`,
          language: stream.Language || 'en',
          label: stream.DisplayTitle || stream.Language || `Subtitle ${idx + 1}`,
          url: subUrl,
          mimeType: 'text/vtt'
        }, idx);
        if (norm) subtitles.push(norm);
      }
    });

    const videoStream = streams.find((s) => s.Type === 'Video');
    const heightPx = Number(videoStream?.Height || 1080);
    const qualityLabel = heightPx >= 2160 ? '4K' : heightPx >= 1080 ? '1080p' : heightPx >= 720 ? '720p' : '480p';
    const audioStream = streams.find((s) => s.Type === 'Audio');
    const audioLanguage = String(audioStream?.DisplayTitle || audioStream?.Language || 'Original');

    // Direct stream URLs (no EC2 transcoding; Jellyfin serves direct static or HLS straight to Android Media3)
    const directUrl = `${this.baseUrl}/Videos/${encodeURIComponent(cleanId)}/stream.${container}?Static=true&MediaSourceId=${encodeURIComponent(mediaSourceId)}`;
    const hlsUrl = `${this.baseUrl}/Videos/${encodeURIComponent(cleanId)}/master.m3u8?MediaSourceId=${encodeURIComponent(mediaSourceId)}`;

    const playbackHeaders = { 'X-Emby-Token': this.apiKey };
    const sources = [
      normalizeSource({
        provider: this.displayName,
        sourceProviderId: 'jellyfin:direct',
        uri: directUrl,
        quality: qualityLabel,
        heightPx,
        format: container === 'webm' ? 'WEBM' : container === 'mkv' ? 'MKV' : 'MP4',
        audioLanguage,
        headers: playbackHeaders,
        subtitles,
        streamId: mediaSourceId
      }),
      normalizeSource({
        provider: this.displayName,
        sourceProviderId: 'jellyfin:hls',
        uri: hlsUrl,
        quality: 'Auto (HLS)',
        heightPx,
        format: 'HLS',
        audioLanguage,
        headers: playbackHeaders,
        subtitles,
        streamId: `${mediaSourceId}_hls`
      })
    ].filter((s) => s && s.supported);

    if (sources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [],
        subtitles: [],
        message: 'No Media3-compatible stream returned by Jellyfin.'
      };
    }

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      state: PLAYBACK_STATUS.AVAILABLE,
      provider: this.displayName,
      externalId: cleanId,
      sources,
      streams: sources,
      subtitles,
      message: null
    };
  }

  async resolveSources({ externalId, season = 0, episode = 0 }) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        message: 'Jellyfin personal server is not configured.'
      };
    }

    let targetItemId = String(externalId || '').trim();
    if (season > 0 && episode > 0) {
      const uid = await this.ensureUserId();
      const epResp = await this.getJson(
        `/Shows/${encodeURIComponent(targetItemId)}/Episodes?UserId=${encodeURIComponent(uid)}&Season=${season}`
      );
      const matchedEp = Array.isArray(epResp.data?.Items)
        ? epResp.data.Items.find((e) => Number(e.IndexNumber) === Number(episode))
        : null;
      if (!matchedEp?.Id) {
        return {
          status: PLAYBACK_STATUS.NO_STREAM_FOUND,
          sources: [],
          subtitles: [],
          message: `S${season}E${episode} was not found on your Jellyfin server.`
        };
      }
      targetItemId = String(matchedEp.Id);
    }

    return this.resolveItemDirectStream(targetItemId);
  }
}
