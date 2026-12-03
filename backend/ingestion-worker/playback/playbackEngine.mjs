/**
 * StreamAvailabilityService & PlaybackSourceResolver.
 *
 * Orchestrates all independent playback provider adapters behind ONE unified backend engine:
 * - Unreleased / upcoming detection (`NOT_RELEASED`).
 * - Universal cross-provider ID resolution via MediaIdMatcher (+ Jikan MAL bridge for anime).
 * - Fault-isolated multi-provider probing (a failed provider NEVER breaks healthy providers).
 * - Strict normalization, DRM rejection, and zero fabricated streams.
 */

import { PLAYBACK_STATUS } from './types.mjs';
import { isUnreleased } from './mediaIdMatcher.mjs';

/**
 * When the user wants a dub, consult dub-capable providers first so their
 * sources are merged (and therefore ranked) ahead of sub-only providers.
 * Array.prototype.sort is stable in Node, so provider order is otherwise kept.
 */
function orderProvidersForAudio(providers, audioPreference) {
  if (String(audioPreference || '').toLowerCase() !== 'dub') return providers;
  return [...providers].sort((a, b) => {
    const aDub = Array.isArray(a.supportedAudio) && a.supportedAudio.includes('dub') ? 1 : 0;
    const bDub = Array.isArray(b.supportedAudio) && b.supportedAudio.includes('dub') ? 1 : 0;
    return bDub - aDub;
  });
}

/**
 * Stable-rank merged sources so the requested audio kind comes first.
 * `multi` (dual-audio) satisfies either preference; `original` is a fallback.
 */
export function rankSourcesByAudio(sources = [], audioPreference = 'sub') {
  const want = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
  const rank = (source) => {
    const kind = String(source?.audioKind || '').toLowerCase();
    if (kind === want) return 0;
    if (kind === 'multi') return 1;
    if (kind === 'original') return 2;
    return 3;
  };
  return [...sources].sort((a, b) => rank(a) - rank(b));
}

function audioPreferenceSatisfied(sources = [], audioPreference = 'sub') {
  const want = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
  return sources.some((source) => {
    const kind = String(source?.audioKind || '').toLowerCase();
    return kind === want || kind === 'multi';
  });
}

/**
 * Strict variant used only to decide whether an optional provider can be
 * skipped. A dual-audio (`multi`) file carries an English track but most
 * players start it on the Japanese track, so it must not stop us from looking
 * for a real `dub` release. Playback reporting keeps the lenient view above
 * (a multi file does contain dub audio).
 */
function audioPreferenceStrictlySatisfied(sources = [], audioPreference = 'sub') {
  const want = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
  return sources.some((source) => {
    const kind = String(source?.audioKind || '').toLowerCase();
    if (want === 'dub') return kind === 'dub';
    // A dual-audio file starts on its Japanese track, so it is a valid sub
    // source and does not warrant another provider probe for sub.
    return kind === 'sub' || kind === 'multi';
  });
}

function buildResultCacheKey({
  mediaId,
  mediaType,
  season,
  episode,
  audioPreference,
  languageId,
  title,
  originalTitle,
  releaseYear,
  hints
}) {
  return JSON.stringify([
    String(mediaId || ''),
    String(mediaType || 'MOVIE').toUpperCase(),
    Number(season) || 0,
    Number(episode) || 0,
    String(audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub',
    String(languageId || ''),
    String(title || ''),
    String(originalTitle || ''),
    String(releaseYear || ''),
    hints && typeof hints === 'object' ? hints : {}
  ]);
}

export class PlaybackEngine {
  constructor({
    providers = [],
    idMatcher,
    healthMonitor,
    metadataEnrichment = null,
    resultCacheTtlMs = 60_000
  }) {
    this.providers = providers;
    this.idMatcher = idMatcher;
    this.healthMonitor = healthMonitor;
    this.metadataEnrichment = metadataEnrichment;
    // Repeat opens (detail sheet -> player) otherwise re-run every provider.
    // Only successful resolutions are cached; failures are never sticky so a
    // newly indexed release is visible on the very next attempt.
    this.resultCacheTtlMs = Math.max(0, Number(resultCacheTtlMs) || 0);
    this.resultCache = new Map();
    this.maxResultCacheEntries = 200;
  }

  isProviderEligible(provider, mediaType) {
    const type = String(mediaType || 'MOVIE').toUpperCase();
    if (!provider.enabled || !provider.isConfigured) return false;
    if (!provider.supportedMediaTypes.includes(type)) return false;
    // Optional providers (e.g. Rust TUI provider) are skipped automatically if the health monitor
    // recently marked them unhealthy so they never add latency or disrupt healthy providers.
    if (provider.isOptional && this.healthMonitor) {
      const cached = this.healthMonitor.lastChecks?.get(provider.id);
      if (cached && cached.healthy === false) {
        const checkedMs = cached.lastCheckedAt ? Date.parse(cached.lastCheckedAt) : 0;
        if (checkedMs > 0 && Date.now() - checkedMs < 60_000) {
          return false;
        }
      }
    }
    return true;
  }

  getEnabledProvidersForType(mediaType) {
    return this.providers.filter((p) => this.isProviderEligible(p, mediaType));
  }

  /**
   * Skip optional providers once playback is already possible.
   *
   * `fillAudioOnly` providers (AnimePahe) only run when no direct source
   * satisfies the requested audio yet, so they can add a dub or replace a
   * torrent with DDL. `fallbackOnly` providers (Nyaa) run only when nothing
   * played at all. Existing providers set neither flag and keep their exact
   * previous probing behaviour.
   *
   * The check is deliberately strict for the requested audio kind: a
   * dual-audio file satisfies "sub" but not "dub", because ExoPlayer starts it
   * on the Japanese track. That is what lets Nyaa supply a real English dub
   * when AnimeTosho only has a multi-audio release.
   */
  shouldSkipProvider(provider, sources, audioPreference) {
    if (!Array.isArray(sources) || sources.length === 0) return false;
    if (!audioPreferenceStrictlySatisfied(sources, audioPreference)) return false;
    if (provider.fallbackOnly) return true;
    if (provider.fillAudioOnly) {
      return sources.some((source) => !/torrent/i.test(String(source.sourceProviderId || '')));
    }
    return false;
  }

  skipStatus(provider, audioPreference) {
    const want = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
    return {
      provider: provider.id,
      name: provider.displayName,
      status: 'SKIPPED',
      skipped: true,
      sourceCount: 0,
      message: provider.fallbackOnly
        ? `${provider.displayName} skipped: existing sources already provide ${want}.`
        : `${provider.displayName} skipped: an existing non-torrent source already provides ${want}.`
    };
  }

  mergeDeduplicatedSources({
    targetList,
    seenUris,
    incomingSources = [],
    providerCode = '',
    primaryMovieBoxSucceeded = false
  }) {
    let added = 0;
    for (const src of incomingSources) {
      if (!src || !src.uri) continue;
      const srcId = String(src.sourceProviderId || '').toLowerCase();
      // Do not duplicate MovieBox results from optional TUI provider when primary MovieBox succeeded
      if (primaryMovieBoxSucceeded && providerCode === 'TUI' && srcId === 'tui:moviebox') {
        continue;
      }
      const normUri = String(src.uri).trim();
      if (seenUris.has(normUri)) continue;
      seenUris.add(normUri);
      targetList.push(src);
      added += 1;
    }
    return added;
  }

  async checkAvailability({
    mediaId,
    title = '',
    originalTitle = '',
    releaseYear = '',
    releaseDate = '',
    status = '',
    mediaType = 'MOVIE',
    audioPreference = 'sub',
    hints = {}
  }) {
    const normType = String(mediaType || 'MOVIE').toUpperCase();

    // 1. Unreleased check short-circuits immediately
    if (isUnreleased({ releaseDate, releaseYear, status })) {
      const dateLabel = releaseDate || releaseYear || 'TBA';
      return {
        mediaId,
        canonicalMediaId: mediaId,
        status: PLAYBACK_STATUS.NOT_RELEASED,
        state: PLAYBACK_STATUS.NOT_RELEASED,
        releaseDateLabel: dateLabel,
        sources: [],
        subtitles: [],
        providerStatuses: [],
        message: `Coming Soon — Releases ${dateLabel}`,
        detailHint: 'This title has not been released yet.'
      };
    }

    const activeProviders = orderProvidersForAudio(this.getEnabledProvidersForType(normType), audioPreference);
    if (activeProviders.length === 0) {
      return {
        mediaId,
        canonicalMediaId: mediaId,
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        state: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        providerStatuses: [],
        message: 'No playback provider is currently configured for this media type.',
        detailHint: 'Configure MOVIEBOX_BASE_URL, MXPLAYER_BASE_URL, ANIFLOW_BASE_URL, or optional TUI_PROVIDER_BASE_URL on your CineVault backend.'
      };
    }

    // 2. Load known cross-provider IDs + optional Jikan MAL ID bridge for anime
    const knownIds = await this.idMatcher.getKnownExternalIds(mediaId, hints);
    if (normType === 'ANIME' && !knownIds.malId && this.metadataEnrichment && title) {
      const bridgedMal = await this.metadataEnrichment.resolveMalIdViaJikan({ title, releaseYear });
      if (bridgedMal) {
        knownIds.malId = bridgedMal;
        await this.idMatcher.saveConfirmedMapping(mediaId, normType, 'MAL', bridgedMal);
      }
    }

    const target = {
      mediaId,
      title,
      originalTitle,
      releaseYear,
      releaseDate,
      mediaType: normType,
      alternateTitles: hints.alternateTitles || [],
      ...knownIds
    };

    const probeSeason = normType === 'SERIES' || normType === 'ANIME' ? 1 : 0;
    const probeEpisode = normType === 'SERIES' || normType === 'ANIME' ? 1 : 0;

    // 3. Probe each enabled provider independently (fault-isolated)
    const providerStatuses = [];
    const aggregatedSources = [];
    const aggregatedSubtitles = [];
    // Optional providers read this live view to decide whether they are needed.
    const collectedSources = aggregatedSources;
    const seenUris = new Set();
    let winningProvider = null;
    let winningMovieBoxId = knownIds.movieboxId || '';
    let primaryMovieBoxSucceeded = false;

    for (const provider of activeProviders) {
      try {
        if (this.shouldSkipProvider(provider, collectedSources, audioPreference)) {
          providerStatuses.push(this.skipStatus(provider, audioPreference));
          continue;
        }
        const match = await provider.matchMedia(target, knownIds);
        if (!match) {
          providerStatuses.push({
            provider: provider.id,
            name: provider.displayName,
            status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
            message: `No unambiguous match on ${provider.displayName}.`
          });
          continue;
        }

        // Persist confirmed stable external ID (never stream URLs)
        if (
          match.reason !== 'KNOWN_EXTERNAL_ID' &&
          match.reason !== 'TUI_COORDINATOR_QUERY' &&
          !String(match.externalId).includes(':')
        ) {
          await this.idMatcher.saveConfirmedMapping(mediaId, normType, provider.providerCode, match.externalId);
        }
        if (provider.providerCode === 'MOVIEBOX') {
          winningMovieBoxId = match.externalId;
        }

        const resolved = await provider.resolveSources({
          externalId: match.externalId,
          season: probeSeason,
          episode: probeEpisode,
          audioPreference,
          excludeMovieBox: provider.providerCode === 'TUI' && primaryMovieBoxSucceeded
        });

        const addedCount = resolved.status === PLAYBACK_STATUS.AVAILABLE
          ? this.mergeDeduplicatedSources({
              targetList: aggregatedSources,
              seenUris,
              incomingSources: resolved.sources,
              providerCode: provider.providerCode,
              primaryMovieBoxSucceeded
            })
          : 0;

        if (provider.providerCode === 'MOVIEBOX' && addedCount > 0) {
          primaryMovieBoxSucceeded = true;
        }

        providerStatuses.push({
          provider: provider.id,
          name: provider.displayName,
          status: resolved.status,
          externalId: match.reason === 'TUI_COORDINATOR_QUERY' ? null : match.externalId,
          sourceCount: addedCount,
          message: resolved.message || null,
          languages: resolved.languages || [],
          activeLanguageId: resolved.activeLanguageId || ''
        });

        if (addedCount > 0) {
          if (!winningProvider) winningProvider = aggregatedSources[0]?.provider || provider.displayName;
          for (const sub of resolved.subtitles || []) {
            if (!aggregatedSubtitles.some((s) => s.url === sub.url)) {
              aggregatedSubtitles.push(sub);
            }
          }
        }
      } catch (err) {
        providerStatuses.push({
          provider: provider.id,
          name: provider.displayName,
          status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
          message: err?.message || `${provider.displayName} request failed`
        });
      }
    }

    if (aggregatedSources.length > 0) {
      const rankedSources = rankSourcesByAudio(aggregatedSources, audioPreference);
      const requestedAudio = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
      const qualities = Array.from(new Set(rankedSources.map((s) => s.quality)));
      const audioLanguages = Array.from(new Set(rankedSources.map((s) => s.audioLanguage).filter(Boolean)));
      const subtitleLanguages = Array.from(new Set(aggregatedSubtitles.map((s) => s.label).filter(Boolean)));
      // Collect languages from all providers that returned them
      const allLanguages = providerStatuses
        .flatMap(ps => ps.languages || [])
        .filter((l, i, arr) => arr.findIndex(x => x.id === l.id) === i);
      const activeLanguageId = providerStatuses.find(ps => ps.languages?.length > 0)?.activeLanguageId || '';
      return {
        mediaId,
        canonicalMediaId: mediaId,
        status: PLAYBACK_STATUS.AVAILABLE,
        state: PLAYBACK_STATUS.AVAILABLE,
        provider: winningProvider,
        movieboxSubjectId: winningMovieBoxId,
        bestQualityLabel: qualities[0] || 'Auto',
        availableQualities: qualities,
        audioLanguages,
        subtitleLanguages,
        languages: allLanguages,
        availableLanguages: allLanguages,
        activeLanguageId,
        requestedAudio,
        requestedAudioAvailable: audioPreferenceSatisfied(rankedSources, audioPreference),
        sources: rankedSources,
        streams: rankedSources, // compatibility alias
        subtitles: aggregatedSubtitles,
        providerStatuses,
        message: `Ready to watch via ${winningProvider}`
      };
    }

    // Determine most accurate non-available status across all probed providers
    const finalStatus = this.pickAggregateFailureStatus(providerStatuses);
    const firstMsg = this.aggregateFailureMessage(
      providerStatuses,
      finalStatus,
      'No playable stream is currently available for this title.'
    );

    return {
      mediaId,
      canonicalMediaId: mediaId,
      status: finalStatus,
      state: finalStatus,
      movieboxSubjectId: winningMovieBoxId,
      sources: [],
      subtitles: [],
      languages: [],
      availableLanguages: [],
      providerStatuses,
      message: firstMsg,
      detailHint: providerStatuses.map((p) => `${p.name}: ${p.status}`).join(' • ')
    };
  }

  async resolveSources({
    mediaId,
    mediaType = 'MOVIE',
    season = 0,
    episode = 0,
    audioPreference = 'sub',
    languageId = '',
    title = '',
    originalTitle = '',
    releaseYear = '',
    hints = {}
  }) {
    const cacheKey = this.resultCacheTtlMs > 0
      ? buildResultCacheKey({
          mediaId,
          mediaType,
          season,
          episode,
          audioPreference,
          languageId,
          title,
          originalTitle,
          releaseYear,
          hints
        })
      : '';
    if (cacheKey) {
      const cached = this.resultCache.get(cacheKey);
      if (cached && Date.now() - cached.savedAt < this.resultCacheTtlMs) {
        return {
          ...cached.value,
          sources: [...cached.value.sources],
          streams: [...(cached.value.streams || cached.value.sources)],
          cacheHit: true
        };
      }
    }

    const normType = String(mediaType || 'MOVIE').toUpperCase();
    const activeProviders = orderProvidersForAudio(this.getEnabledProvidersForType(normType), audioPreference);
    if (activeProviders.length === 0) {
      return {
        mediaId,
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        state: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [],
        subtitles: [],
        message: 'No enabled playback providers configured.'
      };
    }

    const knownIds = await this.idMatcher.getKnownExternalIds(mediaId, hints);
    const target = { mediaId, title, originalTitle, releaseYear, mediaType: normType, alternateTitles: hints.alternateTitles || [], ...knownIds };

    const allSources = [];
    const allSubtitles = [];
    // Optional providers read this live view to decide whether they are needed.
    const collectedSources = allSources;
    const seenUris = new Set();
    const providerStatuses = [];
    let primaryProvider = '';
    let primaryMovieBoxSucceeded = false;

    for (const provider of activeProviders) {
      try {
        if (this.shouldSkipProvider(provider, collectedSources, audioPreference)) {
          providerStatuses.push(this.skipStatus(provider, audioPreference));
          continue;
        }
        const match = await provider.matchMedia(target, knownIds);
        if (!match) {
          providerStatuses.push({ provider: provider.id, name: provider.displayName, status: PLAYBACK_STATUS.NO_PROVIDER_MATCH });
          continue;
        }
        const resolved = await provider.resolveSources({
          externalId: match.externalId,
          season,
          episode,
          audioPreference,
          languageId,
          excludeMovieBox: provider.providerCode === 'TUI' && primaryMovieBoxSucceeded
        });
        const addedCount = resolved.status === PLAYBACK_STATUS.AVAILABLE
          ? this.mergeDeduplicatedSources({
              targetList: allSources,
              seenUris,
              incomingSources: resolved.sources,
              providerCode: provider.providerCode,
              primaryMovieBoxSucceeded
            })
          : 0;
        if (provider.providerCode === 'MOVIEBOX' && addedCount > 0) {
          primaryMovieBoxSucceeded = true;
        }
        providerStatuses.push({
          provider: provider.id,
          name: provider.displayName,
          status: resolved.status,
          sourceCount: addedCount,
          message: resolved.message || null,
          languages: resolved.languages || [],
          activeLanguageId: resolved.activeLanguageId || ''
        });
        if (addedCount > 0) {
          if (!primaryProvider) primaryProvider = allSources[0]?.provider || provider.displayName;
          for (const sub of resolved.subtitles || []) {
            if (!allSubtitles.some((s) => s.url === sub.url)) allSubtitles.push(sub);
          }
        }
      } catch (err) {
        providerStatuses.push({
          provider: provider.id,
          name: provider.displayName,
          status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
          message: err?.message || 'Provider error'
        });
      }
    }

    if (allSources.length > 0) {
      const rankedSources = rankSourcesByAudio(allSources, audioPreference);
      const requestedAudio = String(audioPreference || '').toLowerCase() === 'dub' ? 'dub' : 'sub';
      // Collect languages from all providers that returned them
      const allLanguages = providerStatuses
        .flatMap(ps => ps.languages || [])
        .filter((l, i, arr) => arr.findIndex(x => x.id === l.id) === i);
      const activeLanguageId = providerStatuses.find(ps => ps.languages?.length > 0)?.activeLanguageId || '';
      const result = {
        mediaId,
        status: PLAYBACK_STATUS.AVAILABLE,
        state: PLAYBACK_STATUS.AVAILABLE,
        provider: primaryProvider,
        movieboxSubjectId: knownIds.movieboxId || '',
        requestedAudio,
        requestedAudioAvailable: audioPreferenceSatisfied(rankedSources, audioPreference),
        sources: rankedSources,
        streams: rankedSources,
        subtitles: allSubtitles,
        languages: allLanguages,
        availableLanguages: allLanguages,
        activeLanguageId,
        providerStatuses,
        message: null
      };
      this.rememberResult(cacheKey, result);
      return result;
    }

    const finalStatus = this.pickAggregateFailureStatus(providerStatuses);
    return {
      mediaId,
      status: finalStatus,
      state: finalStatus,
      sources: [],
      subtitles: [],
      languages: [],
      availableLanguages: [],
      activeLanguageId: '',
      providerStatuses,
      message: this.aggregateFailureMessage(
        providerStatuses,
        finalStatus,
        'No stream available.'
      )
    };
  }

  async getSeriesSeasonsAndEpisodes({ mediaId, mediaType = 'SERIES', hints = {} }) {
    const knownIds = await this.idMatcher.getKnownExternalIds(mediaId, hints);
    const activeProviders = this.getEnabledProvidersForType(mediaType);
    for (const provider of activeProviders) {
      if (typeof provider.getEpisodes !== 'function') continue;
      // Provider codes map to camelCase hint fields (MOVIEBOX -> movieboxId,
      // ANIWORLD -> aniworldId, ...) so new providers need no edit here.
      const hintKey = `${String(provider.providerCode || '').toLowerCase()}Id`;
      const extId = knownIds[hintKey] || '';
      if (!extId) continue;
      try {
        const seasons = await provider.getEpisodes(extId);
        if (seasons.length > 0) {
          return { mediaId, provider: provider.displayName, seasons };
        }
      } catch {
        // try next provider
      }
    }
    return { mediaId, provider: null, seasons: [] };
  }

  rememberResult(cacheKey, result) {
    if (!cacheKey || !result || result.status !== PLAYBACK_STATUS.AVAILABLE) return;
    this.resultCache.set(cacheKey, { value: result, savedAt: Date.now() });
    if (this.resultCache.size > this.maxResultCacheEntries) {
      const oldest = [...this.resultCache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
      if (oldest) this.resultCache.delete(oldest[0]);
    }
  }

  pickAggregateFailureStatus(providerStatuses) {
    const statuses = new Set(providerStatuses.map((p) => p.status));
    if (statuses.has(PLAYBACK_STATUS.DRM_PROTECTED)) return PLAYBACK_STATUS.DRM_PROTECTED;
    if (statuses.has(PLAYBACK_STATUS.AUTHENTICATION_REQUIRED)) return PLAYBACK_STATUS.AUTHENTICATION_REQUIRED;
    if (statuses.has(PLAYBACK_STATUS.UNSUPPORTED_FORMAT)) return PLAYBACK_STATUS.UNSUPPORTED_FORMAT;
    if (statuses.has(PLAYBACK_STATUS.NO_STREAM_FOUND)) return PLAYBACK_STATUS.NO_STREAM_FOUND;
    if (statuses.has(PLAYBACK_STATUS.NO_PROVIDER_MATCH)) return PLAYBACK_STATUS.NO_PROVIDER_MATCH;
    return PLAYBACK_STATUS.PROVIDER_UNAVAILABLE;
  }

  /**
   * Surface every provider that failed with the aggregate status instead of
   * only the first one, so "AnimeTosho found nothing" is never shown when Nyaa
   * also had a (different) reason for failing.
   */
  aggregateFailureMessage(providerStatuses = [], finalStatus = '', fallback = 'No stream available.') {
    const withMessage = providerStatuses.filter((p) => p && p.message);
    const matching = withMessage.filter((p) => p.status === finalStatus);
    const pool = matching.length > 0 ? matching : withMessage;
    const parts = [];
    for (const entry of pool) {
      const text = `${entry.name || entry.provider || 'Provider'}: ${entry.message}`;
      if (!parts.includes(text)) parts.push(text);
    }
    return parts.length > 0 ? parts.join(' | ') : fallback;
  }
}
