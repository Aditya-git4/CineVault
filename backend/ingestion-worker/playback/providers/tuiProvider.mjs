/**
 * Optional Headless Rust MovieBox-TUI Provider Adapter (`tui`).
 *
 * Strictly opt-in:
 * - TUI_PROVIDER_ENABLED=false by default.
 * - TUI_PROVIDER_BASE_URL= (internal Docker network URL, e.g. http://cinevault-tui-provider:8090)
 * - TUI_PROVIDER_INTERNAL_TOKEN= (shared secret sent in X-Internal-Token)
 *
 * Designed to complement — NEVER replace — existing MovieBox, MX Player, AniFlow,
 * and HiAnime providers. Preserves sub-provider IDs (`tui:fourkhdhub`, `tui:dramachi`,
 * `tui:addons`, `tui:moviebox`) and supports `excludeMovieBox` deduplication.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  normalizeSource,
  normalizeSubtitle
} from '../types.mjs';

export const MIN_INTERNAL_TOKEN_LEN = 16;

export class TuiProvider {
  constructor({
    baseUrl = '',
    internalToken = '',
    enabled = false,
    timeoutMs = 8000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'tui';
    this.displayName = 'MovieBox-TUI (Rust)';
    this.providerCode = 'TUI';
    this.isOptional = true;
    this.supportedMediaTypes = ['MOVIE', 'SERIES', 'ANIME'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.internalToken = String(internalToken || '').trim();
    this.requestedEnabled = Boolean(enabled);
    // Security invariant: never activate or send requests without a strong internal token
    this.hasValidToken = this.internalToken.length >= MIN_INTERNAL_TOKEN_LEN;
    this.enabled = this.requestedEnabled && this.baseUrl.length > 0 && this.hasValidToken;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0 && this.hasValidToken;
  }

  headers() {
    const h = { Accept: 'application/json' };
    if (this.internalToken) {
      h['X-Internal-Token'] = this.internalToken;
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
    try {
      data = text ? JSON.parse(text) : null;
    } catch {
      data = null;
    }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  async checkHealth() {
    if (!this.requestedEnabled) {
      return {
        healthy: false,
        configured: this.isConfigured,
        enabled: false,
        message: this.baseUrl
          ? 'Disabled via TUI_PROVIDER_ENABLED=false'
          : 'TUI_PROVIDER_BASE_URL not set (optional Rust provider disabled)'
      };
    }
    if (!this.baseUrl) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        message: 'TUI_PROVIDER_BASE_URL is required (e.g. http://cinevault-tui-provider:8090)'
      };
    }
    if (!this.hasValidToken) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        authRequired: true,
        message: this.internalToken.length === 0
          ? 'TUI_PROVIDER_INTERNAL_TOKEN is required when TUI_PROVIDER_ENABLED=true'
          : `TUI_PROVIDER_INTERNAL_TOKEN must be at least ${MIN_INTERNAL_TOKEN_LEN} characters`
      };
    }

    const started = Date.now();
    try {
      const resp = await this.getJson('/api/tui/health');
      const latencyMs = Date.now() - started;

      if (resp.status === 401 || resp.status === 403) {
        return {
          healthy: false,
          configured: true,
          enabled: true,
          latencyMs,
          authRequired: true,
          message: 'Rust provider rejected internal authentication token'
        };
      }

      if (resp.ok && resp.data) {
        const subProviders = Array.isArray(resp.data.providers) ? resp.data.providers : [];
        const healthySubCount = Number(resp.data.healthyProviderCount ?? 0);
        const configuredSubCount = Number(resp.data.configuredProviderCount ?? 0);
        const isServiceHealthy = resp.data.status === 'healthy';

        return {
          healthy: isServiceHealthy,
          serviceReachable: true,
          configured: true,
          enabled: true,
          latencyMs,
          endpoint: '/api/tui/health',
          subProviders,
          message: isServiceHealthy
            ? `Rust provider healthy (${healthySubCount}/${configuredSubCount} sub-providers active)`
            : configuredSubCount === 0
              ? 'Rust provider reachable, but no upstream sub-providers are configured'
              : `Rust provider reachable, but 0/${configuredSubCount} sub-providers are healthy`
        };
      }

      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs,
        message: `Rust provider returned HTTP ${resp.status}`
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError'
          ? 'Rust provider health check timed out'
          : (err?.message || 'Rust provider unreachable')
      };
    }
  }

  async search(query, page = 1, providerFilter = '') {
    if (!this.enabled) return [];
    const params = new URLSearchParams({ q: String(query || '').trim(), page: String(page) });
    if (providerFilter) params.set('provider', providerFilter);
    const resp = await this.getJson(`/api/tui/search?${params.toString()}`);
    if (!resp.ok || !Array.isArray(resp.data?.items)) return [];
    return resp.data.items;
  }

  async details(id, providerFilter = '') {
    if (!this.enabled) return null;
    const params = new URLSearchParams({ id: String(id || '').trim() });
    if (providerFilter) params.set('provider', providerFilter);
    const resp = await this.getJson(`/api/tui/details?${params.toString()}`);
    if (!resp.ok || !resp.data) return null;
    return resp.data;
  }

  async matchMedia(target, knownIds = {}) {
    if (!this.enabled) return null;
    const title = String(target?.title || target?.originalTitle || '').trim();
    const imdbId = String(knownIds?.imdbId || target?.imdbId || '').trim();
    if (!title && !imdbId) return null;

    // Defer exact sub-provider matching to the headless Rust coordinator via composite token
    const externalId = JSON.stringify({
      mediaId: target?.mediaId || '',
      title,
      year: String(target?.releaseYear || '').trim(),
      mediaType: String(target?.mediaType || 'MOVIE').toUpperCase(),
      imdbId
    });
    return {
      externalId: `tui:${externalId}`,
      title: title || imdbId,
      reason: 'TUI_COORDINATOR_QUERY'
    };
  }

  async resolveSources({
    externalId,
    season = 0,
    episode = 0,
    excludeMovieBox = false
  }) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        message: 'Optional Rust provider is disabled.'
      };
    }

    let meta = {};
    if (String(externalId || '').startsWith('tui:')) {
      try {
        meta = JSON.parse(String(externalId).slice(4));
      } catch {
        meta = {};
      }
    }

    const params = new URLSearchParams();
    if (meta.mediaId) params.set('mediaId', meta.mediaId);
    if (meta.title) params.set('title', meta.title);
    if (meta.year) params.set('year', meta.year);
    if (meta.mediaType) params.set('mediaType', meta.mediaType);
    if (meta.imdbId) params.set('imdbId', meta.imdbId);
    if (season > 0) params.set('season', String(season));
    if (episode > 0) params.set('episode', String(episode));
    if (excludeMovieBox) params.set('excludeMovieBox', 'true');

    const resp = await this.getJson(`/api/tui/sources?${params.toString()}`);
    if (resp.status === 401 || resp.status === 403) {
      const isDrm = resp.data?.status === PLAYBACK_STATUS.DRM_PROTECTED;
      return {
        status: isDrm ? PLAYBACK_STATUS.DRM_PROTECTED : PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
        sources: [],
        subtitles: [],
        message: resp.data?.message || resp.data?.error || 'Rust provider rejected request.'
      };
    }

    const payload = resp.data || {};
    if (payload.status === PLAYBACK_STATUS.DRM_PROTECTED) {
      return {
        status: PLAYBACK_STATUS.DRM_PROTECTED,
        sources: [],
        subtitles: [],
        message: payload.message || 'DRM-protected content rejected by Rust provider.'
      };
    }

    const rawSources = Array.isArray(payload.sources) ? payload.sources : [];
    const normalizedSources = rawSources
      .map((s) =>
        normalizeSource({
          ...s,
          provider: s.provider || this.displayName,
          sourceProviderId: s.sourceProviderId || 'tui'
        })
      )
      .filter((s) => Boolean(s) && s.supported && !s.isDrmProtected);

    const normalizedSubtitles = (Array.isArray(payload.subtitles) ? payload.subtitles : [])
      .map((sub, idx) => normalizeSubtitle(sub, idx))
      .filter(Boolean);

    if (normalizedSources.length > 0) {
      return {
        status: PLAYBACK_STATUS.AVAILABLE,
        sources: normalizedSources,
        subtitles: normalizedSubtitles,
        message: payload.message || null
      };
    }

    return {
      status: payload.status || (resp.status === 503
        ? PLAYBACK_STATUS.PROVIDER_UNAVAILABLE
        : PLAYBACK_STATUS.NO_STREAM_FOUND),
      sources: [],
      subtitles: normalizedSubtitles,
      message: payload.message || 'No direct streams returned by Rust provider.'
    };
  }
}
