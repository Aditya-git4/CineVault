/**
 * Optional AniWorld Provider Adapter (`aniworld`).
 *
 * Bridges the Python `aniworld` sidecar (see backend/aniworld-provider) into
 * CineVault's playback provider contract. Strictly opt-in:
 *
 *   ANIWORLD_PROVIDER_ENABLED=true
 *   ANIWORLD_PROVIDER_BASE_URL=http://cinevault-aniworld-provider:8095
 *   ANIWORLD_PROVIDER_INTERNAL_TOKEN=<>=16 chars>
 *
 * Design constraints mirrored from the other adapters:
 * - Never fabricates streams: only URLs returned by a real hoster extraction.
 * - Fault isolated: every failure becomes a provider status, never a throw.
 * - Optional: the engine skips it while the health monitor marks it unhealthy,
 *   so a broken sidecar cannot slow down MovieBox / MX Player / TUI.
 * - External IDs are stable slugs (`aniworld_<slug>`, `sto_<slug>`), never
 *   expiring stream URLs, so they are safe to persist in Firestore.
 */

import { PLAYBACK_STATUS, fetchWithTimeout, normalizeSource, normalizeSubtitle } from '../types.mjs';
import { sanitizeProviderId, selectUnambiguousMatch } from '../mediaIdMatcher.mjs';

export const MIN_INTERNAL_TOKEN_LEN = 16;

export class AniWorldProvider {
  constructor({
    baseUrl = '',
    internalToken = '',
    enabled = false,
    timeoutMs = 25000,
    fetchImpl = fetch
  } = {}) {
    this.id = 'aniworld';
    this.displayName = 'AniWorld';
    this.providerCode = 'ANIWORLD';
    this.isOptional = true;
    this.supportedMediaTypes = ['ANIME', 'SERIES'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.internalToken = String(internalToken || '').trim();
    this.requestedEnabled = Boolean(enabled);
    this.hasValidToken = this.internalToken.length >= MIN_INTERNAL_TOKEN_LEN;
    this.enabled = this.requestedEnabled && this.baseUrl.length > 0 && this.hasValidToken;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0 && this.hasValidToken;
  }

  headers() {
    return {
      Accept: 'application/json',
      'X-Internal-Token': this.internalToken
    };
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
        message: 'Disabled via ANIWORLD_PROVIDER_ENABLED=false'
      };
    }
    if (!this.baseUrl) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        message: 'ANIWORLD_PROVIDER_BASE_URL is required (e.g. http://cinevault-aniworld-provider:8095)'
      };
    }
    if (!this.hasValidToken) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        authRequired: true,
        message: `ANIWORLD_PROVIDER_INTERNAL_TOKEN must be at least ${MIN_INTERNAL_TOKEN_LEN} characters`
      };
    }

    const started = Date.now();
    try {
      const resp = await this.getJson('/api/aniworld/health');
      const latencyMs = Date.now() - started;
      if (resp.status === 401 || resp.status === 403) {
        return {
          healthy: false,
          configured: true,
          enabled: true,
          latencyMs,
          authRequired: true,
          message: 'AniWorld sidecar rejected the internal token'
        };
      }
      const isHealthy = Boolean(resp.ok && resp.data?.status === 'healthy');
      return {
        healthy: isHealthy,
        serviceReachable: resp.ok,
        configured: true,
        enabled: true,
        latencyMs,
        endpoint: '/api/aniworld/health',
        sites: Array.isArray(resp.data?.sites) ? resp.data.sites : [],
        message: isHealthy
          ? 'AniWorld sidecar healthy'
          : (resp.data?.error || `AniWorld sidecar returned HTTP ${resp.status}`)
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError'
          ? 'AniWorld health check timed out'
          : (err?.message || 'AniWorld sidecar unreachable')
      };
    }
  }

  async search(query, mediaType = 'ANIME', limit = 15) {
    if (!this.enabled) return [];
    const clean = String(query || '').trim();
    if (!clean) return [];
    const params = new URLSearchParams({ q: clean, mediaType, limit: String(limit) });
    const resp = await this.getJson(`/api/aniworld/search?${params.toString()}`);
    if (!resp.ok || !Array.isArray(resp.data?.items)) return [];
    return resp.data.items;
  }

  async matchMedia(target, knownIds = {}) {
    if (!this.enabled) return null;

    const directId = sanitizeProviderId('ANIWORLD', knownIds?.aniworldId);
    if (directId) {
      return { externalId: directId, title: target.title, reason: 'KNOWN_EXTERNAL_ID' };
    }

    const mediaType = String(target?.mediaType || 'ANIME').toUpperCase();
    const queries = [target.title, target.originalTitle, ...(target.alternateTitles || [])]
      .map((q) => String(q || '').trim())
      .filter((q, idx, arr) => Boolean(q) && arr.indexOf(q) === idx);

    for (const query of queries) {
      const candidates = await this.search(query, mediaType);
      const match = selectUnambiguousMatch('ANIWORLD', target, candidates);
      if (match) return match;
    }
    return null;
  }

  async getEpisodes(externalId) {
    const safeId = sanitizeProviderId('ANIWORLD', externalId);
    if (!safeId) return [];
    const resp = await this.getJson(`/api/aniworld/episodes?id=${encodeURIComponent(safeId)}`);
    if (!resp.ok || !Array.isArray(resp.data?.seasons)) return [];
    return resp.data.seasons;
  }

  async resolveSources({ externalId, season = 1, episode = 1, audioPreference = 'sub', languageId = '' }) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'AniWorld provider is disabled.'
      };
    }

    const safeId = sanitizeProviderId('ANIWORLD', externalId);
    if (!safeId) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'Invalid AniWorld external id.'
      };
    }

    const params = new URLSearchParams({
      id: safeId,
      season: String(Math.max(1, Number(season) || 1)),
      episode: String(Math.max(1, Number(episode) || 1)),
      audio: audioPreference === 'dub' ? 'dub' : 'sub'
    });
    if (languageId) {
      params.set('language', languageId);
    }

    const resp = await this.getJson(`/api/aniworld/sources?${params.toString()}`);

    if (resp.status === 401 || resp.status === 403) {
      return {
        status: PLAYBACK_STATUS.AUTHENTICATION_REQUIRED,
        sources: [],
        subtitles: [],
        languages: [],
        activeLanguageId: '',
        message: 'AniWorld sidecar rejected the internal token.'
      };
    }

    const payload = resp.data || {};
    const rawSources = Array.isArray(payload.sources) ? payload.sources : [];

    const sources = rawSources
      .map((source) =>
        normalizeSource({
          ...source,
          provider: source.provider || this.displayName,
          sourceProviderId: source.sourceProviderId || 'aniworld'
        })
      )
      .filter((source) => Boolean(source) && source.supported && !source.isDrmProtected);

    const subtitles = (Array.isArray(payload.subtitles) ? payload.subtitles : [])
      .map((subtitle, index) => normalizeSubtitle(subtitle, index))
      .filter(Boolean);

    // Extract language options from sidecar response
    const languages = Array.isArray(payload.availableLanguages) ? payload.availableLanguages : [];
    const activeLanguageId = languages.length > 0
      ? languages.find(l => l.label === payload.language)?.id || languages[0].id
      : '';

    if (sources.length > 0) {
      return {
        status: PLAYBACK_STATUS.AVAILABLE,
        sources,
        subtitles,
        languages,
        activeLanguageId,
        message: payload.hoster ? `AniWorld via ${payload.hoster}` : null
      };
    }

    return {
      status: payload.status || (resp.status === 503
        ? PLAYBACK_STATUS.PROVIDER_UNAVAILABLE
        : PLAYBACK_STATUS.NO_STREAM_FOUND),
      sources: [],
      subtitles,
      languages,
      activeLanguageId,
      message: payload.message || 'AniWorld returned no playable stream.'
    };
  }
}
