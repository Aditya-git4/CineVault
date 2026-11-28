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
    val streamReloadCounter: Int = 0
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
    private var lastSavedPositionMs: Long = -1L
    private var loadJob: Job? = null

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
        externalIds: ExternalIdSet = ExternalIdSet(),
        originalTitle: String = "",
        releaseYear: String = ""
    ) {
        loadJob?.cancel()
        if (externalIds != ExternalIdSet()) cachedExternalIds = externalIds
        if (originalTitle.isNotBlank()) cachedOriginalTitle = originalTitle
        if (releaseYear.isNotBlank()) cachedReleaseYear = releaseYear

        loadJob = viewModelScope.launch {
            val cfg = serverConfigRepository.configFlow.first()
            cachedConfig = cfg
            lastSavedPositionMs = -1L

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
                    streamReloadCounter = _uiState.value.streamReloadCounter + 1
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
                activeLanguageSubjectId = languageSubjectId.orEmpty(),
                playbackSpeed = cfg.preferredSpeed,
                routingMode = cfg.routingMode,
                authToken = cfg.authToken,
                isAuthenticated = !currentUserId.isNullOrBlank(),
                streamReloadCounter = _uiState.value.streamReloadCounter + 1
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

                // Always resolve FRESH stream URLs on demand (never read stale URLs from Firestore)
                val outcome = playbackRepository.resolveFreshStreams(
                    canonicalMediaId = canonicalMediaId,
                    movieboxSubjectIdHint = resolvedMbId,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    languageSubjectId = languageSubjectId,
                    mediaType = mediaType,
                    title = title,
                    originalTitle = cachedOriginalTitle,
                    releaseYear = cachedReleaseYear,
                    externalIds = cachedExternalIds,
                    configOverride = cfg
                )

                val bundle = outcome.bundle
                val playable = bundle?.playableSources.orEmpty()
                if (outcome.state == PlaybackAvailabilityState.AVAILABLE && bundle != null && playable.isNotEmpty()) {
                    val preferredIdx = pickPreferredSourceIndex(playable, cfg.preferredQuality)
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
                        activeLanguageSubjectId = languageSubjectId ?: bundle.activeLanguageId,
                        activeProviderLabel = providerLabel
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        availabilityState = outcome.state,
                        error = outcome.message.ifBlank { outcome.state.label },
                        errorDetailHint = outcome.detailHint
                    )
                }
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
            languageSubjectId = state.activeLanguageSubjectId.ifBlank { null }
        )
    }

    fun selectQuality(index: Int, currentPositionMs: Long) {
        val state = _uiState.value
        val source = state.playableSources.getOrNull(index) ?: return
        val playbackUrl = playbackRepository.applyRoutingMode(source, cachedConfig, state.routingMode)
        _uiState.value = state.copy(
            activeSourceIndex = index,
            activePlaybackUrl = playbackUrl,
            activeMimeType = if (state.routingMode == StreamRoutingMode.DIRECT) source.format.mimeType else null,
            activeHeaders = buildHeaders(source, cachedConfig),
            resumePositionMs = currentPositionMs.coerceAtLeast(0L),
            error = null
        )
        viewModelScope.launch {
            serverConfigRepository.updatePlaybackPreferences(preferredQuality = source.qualityLabel)
        }
    }

    fun selectLanguageVariant(option: PlaybackLanguageOption, currentPositionMs: Long) {
        val state = _uiState.value
        val targetLangId = option.subjectId.ifBlank { option.id }
        if (targetLangId.isBlank()) return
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
            languageSubjectId = targetLangId
        )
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
            languageSubjectId = state.activeLanguageSubjectId.ifBlank { null }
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

    private fun pickPreferredSourceIndex(sources: List<PlaybackSource>, preferredQuality: String): Int {
        if (sources.isEmpty()) return 0
        if (preferredQuality.equals("AUTO", ignoreCase = true)) return 0
        val exactIdx = sources.indexOfFirst {
            it.qualityLabel.equals(preferredQuality, ignoreCase = true)
        }
        if (exactIdx >= 0) return exactIdx
        val targetHeight = preferredQuality.filter { it.isDigit() }.toIntOrNull()
        if (targetHeight != null) {
            val closestIdx = sources.indices.minByOrNull { idx ->
                kotlin.math.abs(sources[idx].heightPx - targetHeight)
            }
            if (closestIdx != null) return closestIdx
        }
        return 0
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
