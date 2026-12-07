package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ServerConfig
import com.example.data.model.StreamRoutingMode
import com.example.data.model.SubtitleTrack
import com.example.data.playback.EpisodeNavItem
import com.example.data.playback.MovieBoxSubjectMatcher
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackBundle
import com.example.data.playback.PlaybackLanguageOption
import com.example.data.playback.PlaybackRepository
import com.example.data.playback.PlaybackSource
import com.example.data.playback.StreamFormat
import com.example.data.repository.LibraryRepository
import com.example.data.repository.ServerConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class PlayerUiState(
    val isLoading: Boolean = true,
    val availabilityState: PlaybackAvailabilityState = PlaybackAvailabilityState.CHECKING,
    val error: String? = null,
    val errorDetailHint: String = "",
    val canonicalMediaId: String = "",
    val movieboxSubjectId: String = "",
    val title: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val mediaType: MediaType = MediaType.MOVIE,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val episodeTitle: String = "",
    val totalEpisodesInSeason: Int = 0,
    val seasonEpisodes: List<EpisodeNavItem> = emptyList(),
    val resumePositionMs: Long = 0L,
    val bundle: PlaybackBundle? = null,
    val activeSourceIndex: Int = 0,
    val activePlaybackUrl: String = "",
    val activeMimeType: String? = null,
    val activeHeaders: Map<String, String> = emptyMap(),
    val selectedSubtitleId: String? = null,
    val activeLanguageSubjectId: String = "",
    val playbackSpeed: Float = 1.0f,
    val routingMode: StreamRoutingMode = StreamRoutingMode.DIRECT,
    val authToken: String = "",
    val isAuthenticated: Boolean = false,
    val activeProviderLabel: String = "",
    val isDiagnosticSample: Boolean = false,
    val streamReloadCounter: Int = 0,
    val audioPreference: String = "sub", // "sub" or "dub"
    /** Transient banner text for source failover / audio fallback. */
    val playbackNotice: String? = null
) {
    val playableSources: List<PlaybackSource>
        get() = bundle?.playableSources.orEmpty()

    val activeSource: PlaybackSource?
        get() = playableSources.getOrNull(activeSourceIndex)

    val availableLanguages: List<PlaybackLanguageOption>
        get() = bundle?.languages.orEmpty()

    val isEpisodic: Boolean
        get() = seasonNumber > 0 || episodeNumber > 0 || mediaType == MediaType.SERIES

    val hasNextEpisode: Boolean
        get() {
            if (!isEpisodic || episodeNumber <= 0) return false
            if (seasonEpisodes.isNotEmpty()) {
                val idx = seasonEpisodes.indexOfFirst {
                    it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber
                }
                return idx >= 0 && idx < seasonEpisodes.lastIndex
            }
            return totalEpisodesInSeason > episodeNumber
        }

    val hasPreviousEpisode: Boolean
        get() {
            if (!isEpisodic || episodeNumber <= 1) return false
            if (seasonEpisodes.isNotEmpty()) {
                val idx = seasonEpisodes.indexOfFirst {
                    it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber
                }
                return idx > 0
            }
            return episodeNumber > 1
        }
}

private val MOVIE_AUDIO_LANGUAGES = setOf(
    "hi", "en", "ta", "te", "ml", "kn", "bn", "mr", "pa", "gu", "ur",
    "ja", "ko", "zh", "es", "fr", "de", "ru", "ar", "pt", "it"
)

class PlayerViewModel(
    private val currentUserId: String?,
    private val libraryRepository: LibraryRepository,
    private val serverConfigRepository: ServerConfigRepository,
    private val playbackRepository: PlaybackRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        PlayerUiState(isAuthenticated = !currentUserId.isNullOrBlank())
    )
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var cachedConfig: ServerConfig = ServerConfig()
    private var cachedExternalIds: ExternalIdSet = ExternalIdSet()
    private var cachedOriginalTitle: String = ""
    private var cachedReleaseYear: String = ""
    private var cachedAlternateTitles: List<String> = emptyList()
    private var lastSavedPositionMs: Long = -1L
    private var loadJob: Job? = null
    // Source indices already attempted for the current episode. Used by the
    // automatic watchdog/error failover so a dead source is not retried.
    private val triedSourceIndices = mutableSetOf<Int>()

    // In-memory bundle cache keyed by (mediaId, season, episode, audio) for ~3-5 min
    private data class BundleCacheKey(
        val mediaId: String,
        val season: Int,
        val episode: Int,
        val audio: String
    )
    private data class BundleCacheEntry(
        val bundle: PlaybackBundle,
        val cachedAt: Long
    )
    private val bundleCache = mutableMapOf<BundleCacheKey, BundleCacheEntry>()
    private val bundleCacheTtlMs = 180_000L // 3 minutes

    // Next-episode prefetch: track last prefetched key to avoid duplicate fetches
    private var lastPrefetchedKey: BundleCacheKey? = null

    fun loadStream(
        canonicalMediaId: String,
        movieboxSubjectId: String,
        title: String,
        posterUrl: String,
        backdropUrl: String,
        mediaType: MediaType,
        seasonNumber: Int,
        episodeNumber: Int,
        episodeTitle: String,
        totalEpisodesInSeason: Int,
        resumePositionMs: Long,
        seasonEpisodes: List<EpisodeNavItem> = emptyList(),
        languageSubjectId: String? = null,
        audioPreference: String? = null,
        externalIds: ExternalIdSet = ExternalIdSet(),
        originalTitle: String = "",
        releaseYear: String = "",
        alternateTitles: List<String> = emptyList()
    ) {
        loadJob?.cancel()
        triedSourceIndices.clear()
        // `languageId` is a MovieBox/Anime language-edition subject ID. Movies
        // and series select audio through `audioPreference`, so never forward a
        // 2-letter language code as a provider subject ID.
        val animeLanguageSubjectId = if (mediaType == MediaType.ANIME) languageSubjectId else null
        if (externalIds != ExternalIdSet()) cachedExternalIds = externalIds
        if (originalTitle.isNotBlank()) cachedOriginalTitle = originalTitle
        if (releaseYear.isNotBlank()) cachedReleaseYear = releaseYear
        if (alternateTitles.isNotEmpty()) cachedAlternateTitles = alternateTitles

        loadJob = viewModelScope.launch {
            val cfg = serverConfigRepository.configFlow.first()
            cachedConfig = cfg
            lastSavedPositionMs = -1L

            // Use audioPreference from parameter, falling back to the persisted
            // preference for this media type: anime uses sub/dub, movies and
            // series use an audio language (Hindi/English/Auto).
            val persistedAudioPref = if (mediaType == MediaType.ANIME) {
                cfg.preferredAudio
            } else {
                cfg.preferredAudioLanguage
            }
            val effectiveAudioPref = audioPreference ?: persistedAudioPref
            // Persist an explicit choice so a fresh player instance (Continue
            // Watching, next app launch) keeps it instead of reverting.
            if (audioPreference != null && !audioPreference.equals(persistedAudioPref, ignoreCase = true)) {
                if (mediaType == MediaType.ANIME) {
                    serverConfigRepository.updatePlaybackPreferences(preferredAudio = audioPreference)
                } else {
                    serverConfigRepository.updatePlaybackPreferences(preferredAudioLanguage = audioPreference)
                }
            }

            // Explicit authorized diagnostic HLS sample mode (only triggered from Server screen diagnostic button)
            if (canonicalMediaId == DIAGNOSTIC_SAMPLE_MEDIA_ID) {
                val sampleSource = PlaybackSource(
                    url = DIAGNOSTIC_SAMPLE_HLS_URL,
                    qualityLabel = "Adaptive HLS",
                    heightPx = 1080,
                    format = StreamFormat.HLS,
                    language = "English",
                    providerName = "Diagnostic Sample (Mux CC-BY)"
                )
                val sampleBundle = PlaybackBundle(
                    canonicalMediaId = DIAGNOSTIC_SAMPLE_MEDIA_ID,
                    movieboxSubjectId = "",
                    sources = listOf(sampleSource),
                    resolvedVia = "Authorized Diagnostic Sample",
                    providerName = "Diagnostic Sample"
                )
                _uiState.value = PlayerUiState(
                    isLoading = false,
                    availabilityState = PlaybackAvailabilityState.AVAILABLE,
                    canonicalMediaId = DIAGNOSTIC_SAMPLE_MEDIA_ID,
                    title = title.ifBlank { "Media3 HLS Diagnostic Test (Big Buck Bunny)" },
                    mediaType = MediaType.MOVIE,
                    bundle = sampleBundle,
                    activeSourceIndex = 0,
                    activePlaybackUrl = sampleSource.url,
                    activeMimeType = StreamFormat.HLS.mimeType,
                    activeHeaders = emptyMap(),
                    playbackSpeed = cfg.preferredSpeed,
                    routingMode = StreamRoutingMode.DIRECT,
                    isAuthenticated = !currentUserId.isNullOrBlank(),
                    activeProviderLabel = "Diagnostic Sample",
                    isDiagnosticSample = true,
                    streamReloadCounter = _uiState.value.streamReloadCounter + 1,
                    audioPreference = effectiveAudioPref
                )
                return@launch
            }

            val effectiveEpisodes = seasonEpisodes.ifEmpty {
                _uiState.value.seasonEpisodes.takeIf {
                    _uiState.value.canonicalMediaId == canonicalMediaId &&
                        _uiState.value.seasonNumber == seasonNumber
                }.orEmpty()
            }

            val initialMbId = MovieBoxSubjectMatcher.extractRawMovieBoxId(movieboxSubjectId)
                ?: playbackRepository.getCachedMovieBoxId(canonicalMediaId)
                ?: ""

            _uiState.value = PlayerUiState(
                isLoading = true,
                availabilityState = PlaybackAvailabilityState.CHECKING,
                error = null,
                errorDetailHint = "",
                canonicalMediaId = canonicalMediaId,
                movieboxSubjectId = initialMbId,
                title = title,
                posterUrl = posterUrl,
                backdropUrl = backdropUrl,
                mediaType = mediaType,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                episodeTitle = episodeTitle,
                totalEpisodesInSeason = totalEpisodesInSeason.coerceAtLeast(effectiveEpisodes.size),
                seasonEpisodes = effectiveEpisodes,
                resumePositionMs = resumePositionMs,
                activeLanguageSubjectId = animeLanguageSubjectId.orEmpty(),
                playbackSpeed = cfg.preferredSpeed,
                routingMode = cfg.routingMode,
                authToken = cfg.authToken,
                isAuthenticated = !currentUserId.isNullOrBlank(),
                streamReloadCounter = _uiState.value.streamReloadCounter + 1,
                audioPreference = effectiveAudioPref
            )

            try {
                // If we came from Continue Watching / Library without a cached MovieBox ID, resolve mapping first
                var resolvedMbId = initialMbId
                if (resolvedMbId.isBlank() && !cfg.isWorkerConfigured) {
                    val tempDetail = MediaDetail(
                        item = MediaItem(
                            subjectId = canonicalMediaId,
                            title = title,
                            posterUrl = posterUrl,
                            backdropUrl = backdropUrl,
                            mediaType = mediaType
                        )
                    )
                    val avail = playbackRepository.checkAvailability(tempDetail, cfg)
                    if (avail.state != PlaybackAvailabilityState.AVAILABLE) {
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            availabilityState = avail.state,
                            error = avail.message.ifBlank { avail.state.label },
                            errorDetailHint = avail.detailHint
                        )
                        return@launch
                    }
                    resolvedMbId = avail.movieboxSubjectId
                }

                // Check in-memory bundle cache before doing a fresh resolution
                val cacheKey = BundleCacheKey(
                    mediaId = canonicalMediaId,
                    season = seasonNumber.coerceAtLeast(0),
                    episode = episodeNumber.coerceAtLeast(0),
                    audio = effectiveAudioPref
                )
                val cachedEntry = bundleCache[cacheKey]
                if (cachedEntry != null && (System.currentTimeMillis() - cachedEntry.cachedAt) < bundleCacheTtlMs) {
                    // Use cached bundle for immediate playback
                    val bundle = cachedEntry.bundle
                    val playable = bundle.playableSources.orEmpty()
                    if (playable.isNotEmpty()) {
                        val preferredIdx = pickPreferredSourceIndex(playable, cfg.preferredQuality, effectiveAudioPref)
                        val selectedSource = playable[preferredIdx]
                        val playbackUrl = playbackRepository.applyRoutingMode(selectedSource, cfg, cfg.routingMode)
                        val defaultSub = pickDefaultSubtitle(bundle.subtitles, cfg.preferredSubtitleLang)
                        val providerLabel = selectedSource.providerName.ifBlank { bundle.providerName.ifBlank { bundle.resolvedVia } }

                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            availabilityState = PlaybackAvailabilityState.AVAILABLE,
                            error = null,
                            errorDetailHint = "",
                            movieboxSubjectId = bundle.movieboxSubjectId.ifBlank { resolvedMbId },
                            bundle = bundle,
                            activeSourceIndex = preferredIdx,
                            activePlaybackUrl = playbackUrl,
                            activeMimeType = if (cfg.routingMode == StreamRoutingMode.DIRECT) selectedSource.format.mimeType else null,
                            activeHeaders = buildHeaders(selectedSource, cfg),
                            selectedSubtitleId = defaultSub?.id,
                            activeLanguageSubjectId = animeLanguageSubjectId ?: bundle.activeLanguageId,
                            activeProviderLabel = providerLabel,
                            audioPreference = effectiveAudioPref,
                            playbackNotice = audioFallbackNotice(bundle, selectedSource, _uiState.value.playbackNotice)
                        )
                    }
                }

                // Always resolve FRESH stream URLs on demand (never read stale URLs from Firestore)
                val outcome = playbackRepository.resolveFreshStreams(
                    canonicalMediaId = canonicalMediaId,
                    movieboxSubjectIdHint = resolvedMbId,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    languageSubjectId = animeLanguageSubjectId,
                    audioPreference = effectiveAudioPref,
                    mediaType = mediaType,
                    title = title,
                    originalTitle = cachedOriginalTitle,
                    releaseYear = cachedReleaseYear,
                    externalIds = cachedExternalIds,
                    alternateTitles = cachedAlternateTitles,
                    configOverride = cfg
                )

                val bundle = outcome.bundle
                val playable = bundle?.playableSources.orEmpty()
                if (outcome.state == PlaybackAvailabilityState.AVAILABLE && bundle != null && playable.isNotEmpty()) {
                    // A cached bundle may already be preparing a source. If the
                    // fresh resolve still contains that same stream, keep it
                    // instead of restarting playback on a different release.
                    val existingState = _uiState.value
                    val existingStreamId = existingState.activeSource?.streamId.orEmpty()
                    val preservedIndex = if (
                        existingState.activePlaybackUrl.isNotBlank() && existingStreamId.isNotBlank()
                    ) {
                        playable.indexOfFirst { it.streamId == existingStreamId }.takeIf { it >= 0 }
                    } else {
                        null
                    }
                    val preferredIdx = preservedIndex
                        ?: pickPreferredSourceIndex(playable, cfg.preferredQuality, effectiveAudioPref)
                    val selectedSource = playable[preferredIdx]
                    val playbackUrl = playbackRepository.applyRoutingMode(selectedSource, cfg, cfg.routingMode)
                    val defaultSub = pickDefaultSubtitle(bundle.subtitles, cfg.preferredSubtitleLang)
                    val providerLabel = selectedSource.providerName.ifBlank { bundle.providerName.ifBlank { bundle.resolvedVia } }
                    // Same release as the one that is already preparing/playing:
                    // keep its URL so the fresh resolve cannot restart playback
                    // mid-startup. A genuinely stale URL still recovers through
                    // the normal retry/refresh path.
                    val keepCurrentPlayback = preservedIndex != null

                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        availabilityState = PlaybackAvailabilityState.AVAILABLE,
                        error = null,
                        errorDetailHint = "",
                        movieboxSubjectId = bundle.movieboxSubjectId.ifBlank { resolvedMbId },
                        bundle = bundle,
                        activeSourceIndex = preferredIdx,
                        activePlaybackUrl = if (keepCurrentPlayback) {
                            existingState.activePlaybackUrl
                        } else {
                            playbackUrl
                        },
                        activeMimeType = if (keepCurrentPlayback) {
                            existingState.activeMimeType
                        } else if (cfg.routingMode == StreamRoutingMode.DIRECT) {
                            selectedSource.format.mimeType
                        } else {
                            null
                        },
                        activeHeaders = if (keepCurrentPlayback) {
                            existingState.activeHeaders
                        } else {
                            buildHeaders(selectedSource, cfg)
                        },
                        selectedSubtitleId = defaultSub?.id,
                        activeLanguageSubjectId = animeLanguageSubjectId ?: bundle.activeLanguageId,
                        activeProviderLabel = providerLabel,
                        audioPreference = effectiveAudioPref,
                        playbackNotice = audioFallbackNotice(bundle, selectedSource, _uiState.value.playbackNotice)
                    )

                    // Store in in-memory bundle cache for seamless episode handoffs
                    bundleCache[cacheKey] = BundleCacheEntry(
                        bundle = bundle,
                        cachedAt = System.currentTimeMillis()
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        availabilityState = outcome.state,
                        error = outcome.message.ifBlank { outcome.state.label },
                        errorDetailHint = outcome.detailHint
                    )
                }

                // Next-episode prefetch once we are playing (approx. 90s in)
                maybePrefetchNextEpisode()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    availabilityState = PlaybackAvailabilityState.PLAYBACK_FAILED,
                    error = e.localizedMessage ?: "Failed to resolve playback stream.",
                    errorDetailHint = "Check your playback server connection and try again."
                )
            }
        }
    }

    fun refreshExpiredStream(currentPositionMs: Long) {
        val state = _uiState.value
        if (state.canonicalMediaId.isBlank()) return
        loadStream(
            canonicalMediaId = state.canonicalMediaId,
            movieboxSubjectId = state.movieboxSubjectId,
            title = state.title,
            posterUrl = state.posterUrl,
            backdropUrl = state.backdropUrl,
            mediaType = state.mediaType,
            seasonNumber = state.seasonNumber,
            episodeNumber = state.episodeNumber,
            episodeTitle = state.episodeTitle,
            totalEpisodesInSeason = state.totalEpisodesInSeason,
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            seasonEpisodes = state.seasonEpisodes,
            languageSubjectId = state.activeLanguageSubjectId.ifBlank { null },
            audioPreference = state.audioPreference
        )
    }

    /**
     * Advance to the next untried source for the current episode.
     *
     * Called by the player watchdog when the first frame never arrives and by
     * the error handler / Retry button. Returns false when every source has
     * already been attempted, so the caller can show the normal error card.
     */
    fun tryNextSource(currentPositionMs: Long, reason: String? = null): Boolean {
        val state = _uiState.value
        val sources = state.playableSources
        if (sources.size <= 1) return false

        triedSourceIndices.add(state.activeSourceIndex)
        var nextIndex = -1
        for (offset in 1 until sources.size) {
            val candidate = (state.activeSourceIndex + offset) % sources.size
            if (candidate !in triedSourceIndices) {
                nextIndex = candidate
                break
            }
        }
        if (nextIndex < 0) return false

        triedSourceIndices.add(nextIndex)
        val source = sources[nextIndex]
        val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, state.routingMode)
        _uiState.value = state.copy(
            activeSourceIndex = nextIndex,
            activePlaybackUrl = playbackUrl,
            activeMimeType = if (state.routingMode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
            activeHeaders = buildHeaders(source, cachedConfig),
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            activeProviderLabel = source.providerName.ifBlank { state.activeProviderLabel },
            error = null,
            errorDetailHint = "",
            streamReloadCounter = state.streamReloadCounter + 1,
            playbackNotice = reason?.let { "Switched source: $it" } ?: "Switched to another source"
        )
        return true
    }

    /**
     * Re-prepare the active source without consuming another one.
     *
     * A cold bridge session or a transient tunnel 5xx often succeeds on the
     * second attempt; retrying the same release gives it that chance before the
     * player moves on to a different swarm.
     */
    fun retryActiveSource(currentPositionMs: Long, reason: String? = null): Boolean {
        val state = _uiState.value
        val source = state.activeSource ?: return false
        val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, state.routingMode)
        _uiState.value = state.copy(
            activePlaybackUrl = playbackUrl,
            activeMimeType = if (state.routingMode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
            activeHeaders = buildHeaders(source, cachedConfig),
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            error = null,
            errorDetailHint = "",
            streamReloadCounter = state.streamReloadCounter + 1,
            playbackNotice = reason?.let { "Retrying source: $it" } ?: "Retrying current source"
        )
        return true
    }

    fun clearPlaybackNotice() {
        if (_uiState.value.playbackNotice != null) {
            _uiState.value = _uiState.value.copy(playbackNotice = null)
        }
    }

    private fun audioFallbackNotice(
        bundle: PlaybackBundle,
        source: PlaybackSource,
        existing: String?
    ): String? {
        if (bundle.requestedAudioAvailable) return existing
        val label = source.audioDisplayLabel.ifBlank { source.language }
        return if (label.isBlank()) {
            "Requested audio isn't available for this title — playing another audio track."
        } else {
            "Requested audio isn't available for this title — playing $label."
        }
    }

    fun selectQuality(index: Int, currentPositionMs: Long) {
        val state = _uiState.value
        val source = state.playableSources.getOrNull(index) ?: return
        // A manual choice starts a fresh failover sequence from that source.
        triedSourceIndices.clear()
        triedSourceIndices.add(index)
        val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, state.routingMode)
        _uiState.value = state.copy(
            activeSourceIndex = index,
            activePlaybackUrl = playbackUrl,
            activeMimeType = if (state.routingMode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
            activeHeaders = buildHeaders(source, cachedConfig),
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            error = null,
            playbackNotice = null
        )
        viewModelScope.launch {
            serverConfigRepository.updatePlaybackPreferences(preferredQuality = source.qualityLabel)
        }
    }

    fun selectLanguageVariant(option: PlaybackLanguageOption, currentPositionMs: Long) {
        val state = _uiState.value
        val targetLangId = option.subjectId.ifBlank { option.id }
        if (targetLangId.isBlank()) return
        // Anime uses dub/sub; movies and series use an actual audio language
        // so the backend can rank Hindi/English/dual releases correctly.
        val audioPref = when {
            option.isDub -> "dub"
            state.mediaType == MediaType.ANIME -> "sub"
            option.languageCode.isNotBlank() -> option.languageCode.lowercase()
            option.id == "multi" -> "dual"
            MOVIE_AUDIO_LANGUAGES.contains(option.id.lowercase()) -> option.id.lowercase()
            else -> "auto"
        }

        // The bundle already contains a playable source for this audio kind
        // (Nyaa/AnimeTosho return one source per kind). Switch locally instead
        // of paying for another network resolve. MovieBox language editions
        // carry a subjectId and must still be resolved server-side.
        val localIndex = if (option.subjectId.isBlank()) {
            findLocalSourceIndexForAudio(state.playableSources, audioPref, cachedConfig.preferredQuality)
        } else {
            null
        }
        if (localIndex != null) {
            val source = state.playableSources[localIndex]
            triedSourceIndices.clear()
            triedSourceIndices.add(localIndex)
            val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, state.routingMode)
            _uiState.value = state.copy(
                activeSourceIndex = localIndex,
                activePlaybackUrl = playbackUrl,
                activeMimeType = if (state.routingMode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
                activeHeaders = buildHeaders(source, cachedConfig),
                resumePositionMs = currentPositionMs.coerceAtLeast(0L),
                activeLanguageSubjectId = targetLangId,
                activeProviderLabel = source.providerName.ifBlank { state.activeProviderLabel },
                audioPreference = audioPref,
                error = null
            )
            viewModelScope.launch {
                persistAudioPreference(state.mediaType, audioPref)
            }
            return
        }

        loadStream(
            canonicalMediaId = state.canonicalMediaId,
            movieboxSubjectId = state.movieboxSubjectId,
            title = state.title,
            posterUrl = state.posterUrl,
            backdropUrl = state.backdropUrl,
            mediaType = state.mediaType,
            seasonNumber = state.seasonNumber,
            episodeNumber = state.episodeNumber,
            episodeTitle = state.episodeTitle,
            totalEpisodesInSeason = state.totalEpisodesInSeason,
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            seasonEpisodes = state.seasonEpisodes,
            languageSubjectId = if (state.mediaType == MediaType.ANIME) targetLangId else null,
            audioPreference = audioPref
        )
        // Persist the audio preference
        viewModelScope.launch {
            persistAudioPreference(state.mediaType, audioPref)
        }
    }

    private suspend fun persistAudioPreference(mediaType: MediaType, preference: String) {
        if (mediaType == MediaType.ANIME) {
            serverConfigRepository.updatePlaybackPreferences(preferredAudio = preference)
        } else {
            serverConfigRepository.updatePlaybackPreferences(preferredAudioLanguage = preference)
        }
    }

    /**
     * Index of an already-resolved source carrying the requested audio,
     * preferring an exact match over a dual-audio fallback. Handles both anime
     * (`sub`/`dub`) and movie/series language preferences (`hi`, `en`, ...).
     */
    private fun findLocalSourceIndexForAudio(
        sources: List<PlaybackSource>,
        audioPreference: String,
        preferredQuality: String
    ): Int? {
        if (sources.isEmpty()) return null
        val want = audioPreference.trim().lowercase()
        val pool: List<Int> = when {
            MOVIE_AUDIO_LANGUAGES.contains(want) -> {
                val exact = sources.indices.filter { idx ->
                    sources[idx].audioLanguages.any { it.equals(want, ignoreCase = true) }
                }
                val multi = sources.indices.filter { idx ->
                    idx !in exact && (sources[idx].normalizedAudioKind == "multi" ||
                        sources[idx].audioLanguages.size > 1)
                }
                if (exact.isNotEmpty()) exact else multi
            }
            want == "dual" || want == "multi" ->
                sources.indices.filter { sources[it].normalizedAudioKind == "multi" }
            else -> {
                val wantDub = want == "dub"
                val wantKind = if (wantDub) "dub" else "sub"
                val matching = sources.indices.filter { idx ->
                    val kind = sources[idx].normalizedAudioKind
                    if (wantDub) kind == "dub" || kind == "multi" else kind == "sub" || kind == "multi"
                }
                matching.filter { sources[it].normalizedAudioKind == wantKind }.ifEmpty { matching }
            }
        }
        if (pool.isEmpty()) return null

        if (preferredQuality.equals("AUTO", ignoreCase = true)) return pool.first()
        val exactQuality = pool.firstOrNull {
            sources[it].qualityLabel.equals(preferredQuality, ignoreCase = true)
        }
        if (exactQuality != null) return exactQuality
        val targetHeight = preferredQuality.filter { it.isDigit() }.toIntOrNull()
        if (targetHeight != null) {
            return pool.minByOrNull { idx -> kotlin.math.abs(sources[idx].heightPx - targetHeight) }
        }
        return pool.first()
    }

    fun selectRoutingMode(mode: StreamRoutingMode, currentPositionMs: Long) {
        val state = _uiState.value
        val source = state.activeSource ?: return
        val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, mode)
        _uiState.value = state.copy(
            routingMode = mode,
            activePlaybackUrl = playbackUrl,
            activeMimeType = if (mode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            error = null
        )
        viewModelScope.launch {
            serverConfigRepository.updatePlaybackPreferences(routingMode = mode)
        }
    }

    fun selectSubtitle(track: SubtitleTrack?) {
        _uiState.value = _uiState.value.copy(selectedSubtitleId = track?.id)
        if (track != null) {
            viewModelScope.launch {
                serverConfigRepository.updatePlaybackPreferences(preferredSubtitleLang = track.label)
            }
        }
    }

    fun selectPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        _uiState.value = _uiState.value.copy(playbackSpeed = clamped)
        viewModelScope.launch {
            serverConfigRepository.updatePlaybackPreferences(preferredSpeed = clamped)
        }
    }

    fun playNextEpisode() {
        val state = _uiState.value
        if (!state.hasNextEpisode) return
        val nextItem = if (state.seasonEpisodes.isNotEmpty()) {
            val idx = state.seasonEpisodes.indexOfFirst {
                it.seasonNumber == state.seasonNumber && it.episodeNumber == state.episodeNumber
            }
            state.seasonEpisodes.getOrNull(idx + 1)
        } else {
            EpisodeNavItem(state.seasonNumber, state.episodeNumber + 1, "Episode ${state.episodeNumber + 1}")
        } ?: return

        playEpisode(nextItem.seasonNumber, nextItem.episodeNumber, nextItem.title)
    }

    private fun maybePrefetchNextEpisode() {
        val state = _uiState.value
        if (!state.isEpisodic) return
        val nextEpNum = state.episodeNumber + 1
        if (!state.hasNextEpisode) return
        val nextKey = BundleCacheKey(
            mediaId = state.canonicalMediaId,
            season = state.seasonNumber,
            episode = nextEpNum,
            audio = state.audioPreference
        )
        if (lastPrefetchedKey == nextKey && bundleCache.containsKey(nextKey)) return
        if (bundleCache.containsKey(nextKey)) return

        val nextItem = if (state.seasonEpisodes.isNotEmpty()) {
            val idx = state.seasonEpisodes.indexOfFirst {
                it.seasonNumber == state.seasonNumber && it.episodeNumber == state.episodeNumber
            }
            state.seasonEpisodes.getOrNull(idx + 1)
        } else {
            EpisodeNavItem(state.seasonNumber, nextEpNum, "Episode $nextEpNum")
        } ?: return

        viewModelScope.launch {
            try {
                val cfg = serverConfigRepository.configFlow.first()
                playbackRepository.resolveFreshStreams(
                    canonicalMediaId = state.canonicalMediaId,
                    movieboxSubjectIdHint = state.movieboxSubjectId,
                    seasonNumber = state.seasonNumber,
                    episodeNumber = nextEpNum,
                    languageSubjectId = if (state.mediaType == MediaType.ANIME) {
                        state.activeLanguageSubjectId.takeIf { it.isNotBlank() }
                    } else {
                        null
                    },
                    audioPreference = state.audioPreference,
                    mediaType = state.mediaType,
                    title = state.title,
                    originalTitle = cachedOriginalTitle,
                    releaseYear = cachedReleaseYear,
                    externalIds = cachedExternalIds,
                    alternateTitles = cachedAlternateTitles,
                    configOverride = cfg
                ).let { outcome ->
                    val bundle = outcome.bundle
                    if (outcome.state == PlaybackAvailabilityState.AVAILABLE && bundle != null && bundle.playableSources.isNotEmpty()) {
                        bundleCache[nextKey] = BundleCacheEntry(
                            bundle = bundle,
                            cachedAt = System.currentTimeMillis()
                        )
                        lastPrefetchedKey = nextKey
                    }
                }
            } catch (_: Exception) {
                // Prefetch is best-effort; ignore failures
            }
        }
    }

    fun playPreviousEpisode() {
        val state = _uiState.value
        if (!state.hasPreviousEpisode) return
        val prevItem = if (state.seasonEpisodes.isNotEmpty()) {
            val idx = state.seasonEpisodes.indexOfFirst {
                it.seasonNumber == state.seasonNumber && it.episodeNumber == state.episodeNumber
            }
            state.seasonEpisodes.getOrNull(idx - 1)
        } else {
            EpisodeNavItem(state.seasonNumber, state.episodeNumber - 1, "Episode ${state.episodeNumber - 1}")
        } ?: return

        playEpisode(prevItem.seasonNumber, prevItem.episodeNumber, prevItem.title)
    }

    fun playEpisode(seasonNumber: Int, episodeNumber: Int, episodeTitle: String) {
        val state = _uiState.value
        loadStream(
            canonicalMediaId = state.canonicalMediaId,
            movieboxSubjectId = state.movieboxSubjectId,
            title = state.title,
            posterUrl = state.posterUrl,
            backdropUrl = state.backdropUrl,
            mediaType = state.mediaType,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle.ifBlank { "Episode $episodeNumber" },
            totalEpisodesInSeason = state.totalEpisodesInSeason,
            resumePositionMs = 0L,
            seasonEpisodes = state.seasonEpisodes,
            languageSubjectId = state.activeLanguageSubjectId.ifBlank { null },
            audioPreference = state.audioPreference
        )
    }

    fun saveProgressCheckpoint(positionMs: Long, durationMs: Long, force: Boolean = false) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: return
        val state = _uiState.value
        if (state.isDiagnosticSample || state.canonicalMediaId == DIAGNOSTIC_SAMPLE_MEDIA_ID) return
        if (state.canonicalMediaId.isBlank() || durationMs <= 0L) return
        if (!force && kotlin.math.abs(positionMs - lastSavedPositionMs) < 5_000L) return
        lastSavedPositionMs = positionMs
        viewModelScope.launch {
            libraryRepository.saveWatchProgress(
                userId = uid,
                subjectId = state.canonicalMediaId,
                title = state.title,
                posterUrl = state.posterUrl,
                backdropUrl = state.backdropUrl,
                mediaType = state.mediaType,
                seasonNumber = state.seasonNumber,
                episodeNumber = state.episodeNumber,
                episodeTitle = state.episodeTitle,
                positionMs = positionMs,
                durationMs = durationMs
            )
        }
    }

    private fun pickPreferredSourceIndex(
        sources: List<PlaybackSource>,
        preferredQuality: String,
        audioPreference: String = "sub"
    ): Int {
        if (sources.isEmpty()) return 0

        // The backend ranks audio-aware, but the app also re-ranks by quality.
        // Keep the requested audio inside that quality choice so a dub or
        // Hindi preference never silently selects an English-only source.
        val want = audioPreference.trim().lowercase()
        val candidateIndices = when {
            MOVIE_AUDIO_LANGUAGES.contains(want) -> {
                val exact = sources.indices.filter { idx ->
                    sources[idx].audioLanguages.any { it.equals(want, ignoreCase = true) }
                }
                val multi = sources.indices.filter { idx ->
                    idx !in exact && (sources[idx].normalizedAudioKind == "multi" ||
                        sources[idx].audioLanguages.size > 1)
                }
                exact.ifEmpty { multi }.ifEmpty { sources.indices.toList() }
            }
            want == "dual" || want == "multi" ->
                sources.indices.filter { sources[it].normalizedAudioKind == "multi" }
                    .ifEmpty { sources.indices.toList() }
            else -> {
                val wantDub = want == "dub"
                val matched = sources.indices.filter { idx ->
                    val kind = sources[idx].normalizedAudioKind
                    if (kind.isNotBlank()) {
                        if (wantDub) kind == "dub" || kind == "multi" else kind != "dub"
                    } else {
                        val language = sources[idx].language.lowercase()
                        val isMulti = language.contains("dual") || language.contains("multi")
                        if (wantDub) {
                            language.contains("dub") || isMulti
                        } else {
                            language.contains("sub") || isMulti || !language.contains("dub")
                        }
                    }
                }
                matched.ifEmpty { sources.indices.toList() }
            }
        }

        // A bridge-verified source is more valuable than an exact quality
        // match on an unverified one; quality still decides among verified.
        val playablePool = candidateIndices.filter { sources[it].verified == true }
            .ifEmpty { candidateIndices }

        if (preferredQuality.equals("AUTO", ignoreCase = true)) return playablePool.first()

        val exactIdx = playablePool.firstOrNull {
            sources[it].qualityLabel.equals(preferredQuality, ignoreCase = true)
        }
        if (exactIdx != null) return exactIdx

        val targetHeight = preferredQuality.filter { it.isDigit() }.toIntOrNull()
        if (targetHeight != null) {
            val closestIdx = playablePool.minByOrNull { idx ->
                kotlin.math.abs(sources[idx].heightPx - targetHeight)
            }
            if (closestIdx != null) return closestIdx
        }
        return playablePool.first()
    }

    private fun pickDefaultSubtitle(tracks: List<SubtitleTrack>, preferredLang: String): SubtitleTrack? {
        if (tracks.isEmpty()) return null
        val pref = preferredLang.trim()
        if (pref.equals("Off", ignoreCase = true)) return null
        return tracks.firstOrNull {
            it.label.contains(pref, ignoreCase = true) || it.language.equals(pref, ignoreCase = true)
        } ?: tracks.firstOrNull {
            it.language.equals("en", ignoreCase = true) || it.label.contains("English", ignoreCase = true)
        }
    }

    private fun buildHeaders(source: PlaybackSource, cfg: ServerConfig): Map<String, String> {
        val merged = source.headers.toMutableMap()
        if (cfg.authToken.isNotBlank() && !merged.containsKey("Authorization") && cfg.routingMode != StreamRoutingMode.DIRECT) {
            val tokenVal = if (cfg.authToken.startsWith("Bearer ", ignoreCase = true)) {
                cfg.authToken
            } else {
                "Bearer ${cfg.authToken}"
            }
            merged["Authorization"] = tokenVal
        }
        return merged
    }

    companion object {
        const val DIAGNOSTIC_SAMPLE_MEDIA_ID = "diagnostic_sample_hls"
        const val DIAGNOSTIC_SAMPLE_HLS_URL = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
    }
}
