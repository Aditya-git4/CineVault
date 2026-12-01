package com.example.data.playback

import android.util.Log
import com.example.data.model.ExternalIdSet
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.PersonalMediaItem
import com.example.data.model.PersonalMediaLibrary
import com.example.data.model.ServerConfig
import com.example.data.model.StreamRoutingMode
import com.example.data.provider.BackendCatalogueClient
import com.example.data.repository.ServerConfigRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates external ID mapping (TMDB/AniList -> MovieBox subject ID),
 * real playback availability checks, fresh on-demand stream URL resolution,
 * personal media stream management, and optional Cloud Playback API / Firestore stable mapping caching.
 *
 * INVARIANTS:
 * - Never sends a TMDB or AniList ID directly to a MovieBox playback endpoint.
 * - Never treats metadata presence as proof of playability.
 * - Never stores expiring stream URLs in Firestore (only stable provider IDs).
 */
class PlaybackRepository(
    val playbackProvider: MovieBoxPlaybackProvider,
    private val serverConfigRepository: ServerConfigRepository? = null,
    private val db: FirebaseFirestore? = null,
    private val ownerEmail: String = "jaiswaladitya880@gmail.com",
    private val idTokenProvider: (suspend (forceRefresh: Boolean) -> String?)? = null,
    private val backendCatalogueClient: BackendCatalogueClient? = null
) {
    private val confirmedMappings = ConcurrentHashMap<String, MovieBoxMappingMatch>()

    fun getCachedMovieBoxId(canonicalMediaId: String): String? =
        confirmedMappings[canonicalMediaId]?.movieboxSubjectId

    suspend fun checkBackendHealth(
        workerBaseUrl: String,
        authToken: String = ""
    ): BackendHealthReport = playbackProvider.fetchCloudHealth(workerBaseUrl, authToken)

    suspend fun checkBackendHealthWithFailover(
        primaryWorkerUrl: String,
        secondaryWorkerUrl: String = "",
        authToken: String = ""
    ): BackendHealthReport {
        val candidates = buildList {
            val p = primaryWorkerUrl.trim().trimEnd('/')
            val s = secondaryWorkerUrl.trim().trimEnd('/')
            if (p.startsWith("http://") || p.startsWith("https://")) add(p)
            if ((s.startsWith("http://") || s.startsWith("https://")) && s != p) add(s)
        }
        if (candidates.isEmpty()) {
            return BackendHealthReport(
                reachable = false,
                summary = "No Cloud Playback backend configured"
            )
        }
        var lastReport: BackendHealthReport? = null
        candidates.forEachIndexed { idx, url ->
            val report = playbackProvider.fetchCloudHealth(url, authToken)
            if (report.reachable) {
                return if (idx == 0) {
                    report
                } else {
                    report.copy(summary = "Failover secondary backend active: ${report.summary}")
                }
            }
            lastReport = report
        }
        return lastReport ?: BackendHealthReport(reachable = false, summary = "All configured backends are unreachable")
    }

    /**
     * Evaluates true playback availability for a MediaDetail:
     * 1. Checks release date / upcoming status -> NOT_RELEASED immediately.
     * 2. Checks whether a Cloud Playback API (`workerBaseUrl`) OR MovieBox FastAPI server (`baseUrl`) is configured.
     * 3. Resolves & validates MovieBox subject ID (via existing mapping, Firestore lookup, or unambiguous MovieBox search).
     * 4. Probes real playback sources for movies (or season 1 ep 1 for series/anime) so WATCH NOW only activates when a stream exists.
     */
    suspend fun checkAvailability(
        detail: MediaDetail,
        configOverride: ServerConfig? = null
    ): PlaybackAvailabilityResult {
        val item = detail.item
        val canonicalId = item.subjectId
        val releaseDate = item.releaseDate
        val releaseYear = item.releaseYear
        val status = detail.status.ifBlank { item.status }

        // 1. Upcoming / Unreleased check
        if (MovieBoxSubjectMatcher.isUnreleased(releaseDate, releaseYear, status)) {
            val label = MovieBoxSubjectMatcher.formatReleaseDateLabel(releaseDate, releaseYear)
            return PlaybackAvailabilityResult(
                state = PlaybackAvailabilityState.NOT_RELEASED,
                canonicalMediaId = canonicalId,
                releaseDateLabel = label,
                message = "Coming Soon — Releases $label",
                detailHint = "This title has not been released yet."
            )
        }

        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()

        // 2. If Cloud Playback API (workerBaseUrl) is configured, prefer it so user does not need a PC running locally
        val mergedIds = mergeExternalIds(detail)
        if (config.hasAnyCloudBackend) {
            val idToken = getOptionalFirebaseIdToken()
            var lastReachableUnavailable: PlaybackAvailabilityResult? = null
            var lastErrorMsg = ""

            for (backendUrl in config.workerCandidateUrls) {
                val cloudOutcome = playbackProvider.fetchCloudAvailability(
                    workerBaseUrl = backendUrl,
                    canonicalMediaId = canonicalId,
                    title = item.title,
                    originalTitle = detail.originalTitle.ifBlank { item.originalTitle },
                    releaseYear = releaseYear,
                    releaseDate = releaseDate,
                    mediaType = item.mediaType,
                    movieboxIdHint = resolveKnownMovieBoxId(detail).orEmpty(),
                    externalIds = mergedIds,
                    status = status,
                    alternateTitles = item.alternateTitles,
                    firebaseIdToken = idToken
                )
                val cloudResult = cloudOutcome.getOrNull()

                if (cloudResult != null) {
                    if (cloudResult.movieboxSubjectId.isNotBlank()) {
                        confirmedMappings[canonicalId] = MovieBoxMappingMatch(
                            movieboxSubjectId = cloudResult.movieboxSubjectId,
                            matchedTitle = cloudResult.matchedTitle.ifBlank { item.title },
                            matchReason = "CLOUD_PLAYBACK_API",
                            availableLanguages = cloudResult.availableLanguages
                        )
                    }
                    if (cloudResult.state != PlaybackAvailabilityState.PROVIDER_UNAVAILABLE) {
                        return cloudResult
                    }
                    lastReachableUnavailable = cloudResult.copy(
                        message = cloudResult.message.ifBlank {
                            "CineVault backend is connected, but no upstream playback provider is configured."
                        },
                        detailHint = cloudResult.detailHint.ifBlank {
                            "Backend reachable, but upstream providers (MOVIEBOX_BASE_URL, MXPLAYER_BASE_URL, ANIFLOW_BASE_URL, or optional TUI_PROVIDER_BASE_URL) are not configured."
                        }
                    )
                } else {
                    lastErrorMsg = cloudOutcome.exceptionOrNull()?.localizedMessage.orEmpty()
                }
            }

            if (lastReachableUnavailable != null && !config.isConfigured) {
                return lastReachableUnavailable
            }
            if (lastReachableUnavailable == null && !config.isConfigured) {
                return PlaybackAvailabilityResult(
                    state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                    canonicalMediaId = canonicalId,
                    message = "CineVault Cloud Playback backend is unreachable.",
                    detailHint = lastErrorMsg.ifBlank {
                        "Could not connect to ${config.workerCandidateUrls.joinToString(" or ")}. Firebase catalogue remains available; verify your AWS EC2 or secondary backend is reachable over HTTPS."
                    }
                )
            }
        }

        // 3. Direct MovieBox FastAPI server check
        if (!config.isConfigured) {
            return PlaybackAvailabilityResult(
                state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                canonicalMediaId = canonicalId,
                message = "No playback server connected yet.",
                detailHint = "Configure your Cloud Playback API URL or MovieBox FastAPI URL in the Server tab to enable Watch Now."
            )
        }

        // 4. Resolve stable MovieBox subject ID (NEVER send TMDB/AniList IDs)
        val mapping = resolveMovieBoxMapping(detail, config)
            ?: return PlaybackAvailabilityResult(
                state = PlaybackAvailabilityState.NO_MOVIEBOX_MATCH,
                canonicalMediaId = canonicalId,
                message = "Not currently matched in MovieBox catalogue.",
                detailHint = "Searched MovieBox by title, original title, release year, and type without an unambiguous match."
            )

        // 5. Inspect MovieBox resources, languages & seasons
        val resourceMeta = playbackProvider.fetchResourceMetadata(config, mapping.movieboxSubjectId).getOrNull()
        val firstSeason = resourceMeta?.seasons?.firstOrNull() ?: detail.seasons.firstOrNull()
        val firstEpisode = firstSeason?.episodes?.firstOrNull()
        val isEpisodic = item.mediaType == MediaType.SERIES ||
            (item.mediaType == MediaType.ANIME && (resourceMeta?.seasons?.isNotEmpty() == true || detail.seasons.isNotEmpty()))
        val probeSeason = if (isEpisodic) (firstSeason?.seasonNumber ?: 1) else 0
        val probeEpisode = if (isEpisodic) (firstEpisode?.episodeNumber ?: 1) else 0

        // 6. Probe actual play-info availability so we never show a broken Watch Now button
        val streamOutcome = playbackProvider.resolveMovieBoxStreams(
            config = config,
            canonicalMediaId = canonicalId,
            movieboxSubjectId = mapping.movieboxSubjectId,
            seasonNumber = probeSeason,
            episodeNumber = probeEpisode
        )

        val mergedLanguages = (resourceMeta?.languages.orEmpty() + streamOutcome.bundle?.languages.orEmpty())
            .distinctBy { "${it.label.lowercase()}_${it.subjectId}" }

        return if (streamOutcome.state == PlaybackAvailabilityState.AVAILABLE && streamOutcome.bundle != null) {
            val qualities = streamOutcome.bundle.playableSources.map { it.qualityLabel }.distinct()
            PlaybackAvailabilityResult(
                state = PlaybackAvailabilityState.AVAILABLE,
                canonicalMediaId = canonicalId,
                movieboxSubjectId = mapping.movieboxSubjectId,
                providerName = "MovieBox",
                bestQualityLabel = streamOutcome.bundle.bestQualityLabel,
                availableQualities = qualities,
                availableLanguages = mergedLanguages,
                audioLanguages = streamOutcome.bundle.playableSources.mapNotNull { it.language.takeIf(String::isNotBlank) }.distinct(),
                subtitleLanguages = streamOutcome.bundle.subtitles.map { it.label }.distinct(),
                matchedTitle = mapping.matchedTitle,
                message = "Ready to watch on MovieBox",
                bundle = streamOutcome.bundle.copy(languages = mergedLanguages, providerName = "MovieBox"),
                seasons = resourceMeta?.seasons.orEmpty()
            )
        } else {
            PlaybackAvailabilityResult(
                state = streamOutcome.state,
                canonicalMediaId = canonicalId,
                movieboxSubjectId = mapping.movieboxSubjectId,
                availableLanguages = mergedLanguages,
                matchedTitle = mapping.matchedTitle,
                message = streamOutcome.message.ifBlank { "Currently unavailable on MovieBox." },
                detailHint = streamOutcome.detailHint,
                seasons = resourceMeta?.seasons.orEmpty()
            )
        }
    }

    /**
     * Resolves fresh stream URLs on demand for playback (never read from a stale Firestore stream cache).
     */
    suspend fun resolveFreshStreams(
        canonicalMediaId: String,
        movieboxSubjectIdHint: String,
        seasonNumber: Int,
        episodeNumber: Int,
        languageSubjectId: String? = null,
        mediaType: MediaType = MediaType.MOVIE,
        audioPreference: String = "sub",
        title: String = "",
        originalTitle: String = "",
        releaseYear: String = "",
        externalIds: ExternalIdSet = ExternalIdSet(),
        alternateTitles: List<String> = emptyList(),
        configOverride: ServerConfig? = null
    ): MovieBoxPlaybackProvider.StreamResolutionOutcome {
        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()

        // Personal Media (user-owned MP4/HLS/DASH streams or authorized Jellyfin library items)
        if (canonicalMediaId.startsWith("pm_") || canonicalMediaId.startsWith("jellyfin_")) {
            return resolvePersonalMediaSources(canonicalMediaId, config)
        }

        val cachedMbId = movieboxSubjectIdHint.ifBlank { confirmedMappings[canonicalMediaId]?.movieboxSubjectId.orEmpty() }

        if (config.hasAnyCloudBackend) {
            var idToken = getOptionalFirebaseIdToken(forceRefresh = false)
            var attemptedTokenRefresh = false
            var lastCloudOutcome: MovieBoxPlaybackProvider.StreamResolutionOutcome? = null
            for (backendUrl in config.workerCandidateUrls) {
                var cloudOutcome = playbackProvider.fetchCloudSources(
                    workerBaseUrl = backendUrl,
                    canonicalMediaId = canonicalMediaId,
                    movieboxSubjectId = MovieBoxSubjectMatcher.extractRawMovieBoxId(cachedMbId).orEmpty(),
                    mediaType = mediaType,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    languageId = languageSubjectId.orEmpty(),
                    audioPreference = audioPreference,
                    title = title,
                    originalTitle = originalTitle,
                    releaseYear = releaseYear,
                    externalIds = externalIds,
                    alternateTitles = alternateTitles,
                    firebaseIdToken = idToken
                )
                // If an authenticated user's cached Firebase ID token was rejected (e.g. expired),
                // force-refresh once through Firebase Authentication and retry the request.
                if (cloudOutcome.state == PlaybackAvailabilityState.AUTHENTICATION_REQUIRED && !attemptedTokenRefresh) {
                    attemptedTokenRefresh = true
                    val refreshedToken = getOptionalFirebaseIdToken(forceRefresh = true)
                    if (!refreshedToken.isNullOrBlank() && refreshedToken != idToken) {
                        idToken = refreshedToken
                        cloudOutcome = playbackProvider.fetchCloudSources(
                            workerBaseUrl = backendUrl,
                            canonicalMediaId = canonicalMediaId,
                            movieboxSubjectId = MovieBoxSubjectMatcher.extractRawMovieBoxId(cachedMbId).orEmpty(),
                            mediaType = mediaType,
                            seasonNumber = seasonNumber,
                            episodeNumber = episodeNumber,
                            languageId = languageSubjectId.orEmpty(),
                            audioPreference = audioPreference,
                            title = title,
                            originalTitle = originalTitle,
                            releaseYear = releaseYear,
                            externalIds = externalIds,
                            alternateTitles = alternateTitles,
                            firebaseIdToken = refreshedToken
                        )
                    }
                }
                if (cloudOutcome.state != PlaybackAvailabilityState.PROVIDER_UNAVAILABLE) {
                    return cloudOutcome
                }
                lastCloudOutcome = cloudOutcome
            }
            if (lastCloudOutcome != null && !config.isConfigured) {
                return lastCloudOutcome
            }
        }

        val safeMbId = MovieBoxSubjectMatcher.extractRawMovieBoxId(cachedMbId)
            ?: return MovieBoxPlaybackProvider.StreamResolutionOutcome(
                state = PlaybackAvailabilityState.NO_MOVIEBOX_MATCH,
                message = "No valid MovieBox subject ID is linked to this title.",
                detailHint = "Open the title details screen to resolve availability through MovieBox."
            )

        return playbackProvider.resolveMovieBoxStreams(
            config = config,
            canonicalMediaId = canonicalMediaId,
            movieboxSubjectId = safeMbId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            languageSubjectId = languageSubjectId
        )
    }

    fun applyRoutingMode(
        source: PlaybackSource,
        config: ServerConfig,
        overrideMode: StreamRoutingMode? = null
    ): String = playbackProvider.applyRoutingMode(source, config, overrideMode)

    // --- Authenticated Personal Media (User-Owned Streams & Authorized Jellyfin) ---

    suspend fun resolvePersonalMediaSources(
        itemId: String,
        configOverride: ServerConfig? = null
    ): MovieBoxPlaybackProvider.StreamResolutionOutcome {
        val client = backendCatalogueClient ?: return MovieBoxPlaybackProvider.StreamResolutionOutcome(
            state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
            message = "Personal media client is not initialized."
        )
        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()
        val workerUrls = config.workerCandidateUrls
        var token = getOptionalFirebaseIdToken(forceRefresh = false)
        var outcome = client.resolvePersonalMediaSources(workerUrls, token, itemId)
        if (outcome.state == PlaybackAvailabilityState.AUTHENTICATION_REQUIRED) {
            val refreshed = getOptionalFirebaseIdToken(forceRefresh = true)
            if (!refreshed.isNullOrBlank() && refreshed != token) {
                token = refreshed
                outcome = client.resolvePersonalMediaSources(workerUrls, token, itemId)
            }
        }
        return outcome
    }

    suspend fun listPersonalMedia(configOverride: ServerConfig? = null): Result<PersonalMediaLibrary> {
        val client = backendCatalogueClient
            ?: return Result.failure(IllegalStateException("Personal media client unavailable."))
        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()
        val workerUrls = config.workerCandidateUrls
        if (workerUrls.isEmpty()) {
            return Result.failure(IllegalStateException("Configure your Cloud Playback API URL in the Server tab first."))
        }
        return executeWithTokenRefresh { token ->
            client.listPersonalMedia(workerUrls, token)
        }
    }

    suspend fun addPersonalMedia(
        title: String,
        mediaType: MediaType,
        streamUrl: String,
        subtitleUrl: String = "",
        posterUrl: String = "",
        notes: String = "",
        configOverride: ServerConfig? = null
    ): Result<PersonalMediaItem> {
        val client = backendCatalogueClient
            ?: return Result.failure(IllegalStateException("Personal media client unavailable."))
        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()
        val workerUrls = config.workerCandidateUrls
        if (workerUrls.isEmpty()) {
            return Result.failure(IllegalStateException("Configure your Cloud Playback API URL in the Server tab first."))
        }
        return executeWithTokenRefresh { token ->
            client.addPersonalMedia(
                workerUrls = workerUrls,
                firebaseIdToken = token,
                title = title,
                mediaType = mediaType,
                streamUrl = streamUrl,
                subtitleUrl = subtitleUrl,
                posterUrl = posterUrl,
                notes = notes
            )
        }
    }

    suspend fun deletePersonalMedia(
        itemId: String,
        configOverride: ServerConfig? = null
    ): Result<Unit> {
        val client = backendCatalogueClient
            ?: return Result.failure(IllegalStateException("Personal media client unavailable."))
        val config = configOverride ?: serverConfigRepository?.configFlow?.first() ?: ServerConfig()
        val workerUrls = config.workerCandidateUrls
        if (workerUrls.isEmpty()) {
            return Result.failure(IllegalStateException("Configure your Cloud Playback API URL in the Server tab first."))
        }
        return executeWithTokenRefresh { token ->
            client.deletePersonalMedia(workerUrls, token, itemId)
        }
    }

    private suspend fun <T> executeWithTokenRefresh(block: suspend (token: String) -> Result<T>): Result<T> {
        val firstToken = getOptionalFirebaseIdToken(forceRefresh = false).orEmpty()
        if (firstToken.isBlank()) {
            return Result.failure(IllegalStateException("Sign in with Google to use Personal Media."))
        }
        val firstRes = block(firstToken)
        if (firstRes.isFailure && firstRes.exceptionOrNull() is BackendCatalogueClient.BackendAuthException) {
            val refreshed = getOptionalFirebaseIdToken(forceRefresh = true).orEmpty()
            if (refreshed.isNotBlank() && refreshed != firstToken) {
                return block(refreshed)
            }
        }
        return firstRes
    }

    // --- External ID Mapping Resolution & Persistence ---

    internal suspend fun resolveMovieBoxMapping(
        detail: MediaDetail,
        config: ServerConfig
    ): MovieBoxMappingMatch? {
        val canonicalId = detail.item.subjectId

        // 1. Check existing detail external IDs or in-memory cache
        val existingMbId = resolveKnownMovieBoxId(detail)
        if (existingMbId != null) {
            return confirmedMappings[canonicalId] ?: MovieBoxMappingMatch(
                movieboxSubjectId = existingMbId,
                matchedTitle = detail.item.title,
                matchReason = "EXISTING_EXTERNAL_ID"
            )
        }

        // 2. Check Firestore /media/{canonicalId} for a previously saved stable movieboxId
        val storedMbId = readStoredMovieBoxIdFromFirestore(canonicalId)
        if (storedMbId != null) {
            val match = MovieBoxMappingMatch(
                movieboxSubjectId = storedMbId,
                matchedTitle = detail.item.title,
                matchReason = "FIRESTORE_CATALOGUE_MAPPING"
            )
            confirmedMappings[canonicalId] = match
            return match
        }

        // 3. Search MovieBox by title (and fallback to originalTitle) and require unambiguous match
        val queries = buildList {
            if (detail.item.title.isNotBlank()) add(detail.item.title)
            val orig = detail.originalTitle.ifBlank { detail.item.originalTitle }
            if (orig.isNotBlank() && !orig.equals(detail.item.title, ignoreCase = true)) {
                add(orig)
            }
        }

        for (query in queries) {
            val candidates = playbackProvider
                .searchMovieBoxCandidates(config, query, detail.item.mediaType)
                .getOrDefault(emptyList())
            val matched = MovieBoxSubjectMatcher.selectUnambiguousMatch(
                target = detail.item,
                originalTitle = detail.originalTitle,
                candidates = candidates
            )
            if (matched != null) {
                confirmedMappings[canonicalId] = matched
                persistStableMappingIfPermitted(detail.item, matched)
                return matched
            }
        }

        return null
    }

    private fun mergeExternalIds(detail: MediaDetail): ExternalIdSet {
        val a = detail.externalIds
        val b = detail.item.externalIds
        return ExternalIdSet(
            imdbId = a.imdbId.ifBlank { b.imdbId },
            tmdbId = a.tmdbId.ifBlank { b.tmdbId },
            anilistId = a.anilistId.ifBlank { b.anilistId },
            malId = a.malId.ifBlank { b.malId },
            movieboxId = a.movieboxId.ifBlank { b.movieboxId },
            mxplayerId = a.mxplayerId.ifBlank { b.mxplayerId },
            hianimeId = a.hianimeId.ifBlank { b.hianimeId }
        )
    }

    private fun resolveKnownMovieBoxId(detail: MediaDetail): String? {
        confirmedMappings[detail.item.subjectId]?.movieboxSubjectId?.let { return it }
        MovieBoxSubjectMatcher.extractRawMovieBoxId(detail.externalIds.movieboxId)?.let { return it }
        MovieBoxSubjectMatcher.extractRawMovieBoxId(detail.item.externalIds.movieboxId)?.let { return it }
        if (detail.item.primaryProvider == com.example.data.model.ProviderId.MOVIEBOX) {
            MovieBoxSubjectMatcher.extractRawMovieBoxId(detail.item.subjectId)?.let { return it }
        }
        return null
    }

    private suspend fun readStoredMovieBoxIdFromFirestore(canonicalMediaId: String): String? {
        val firestore = db ?: return null
        return try {
            val safeId = FirestoreIdUtils.sanitizeId(canonicalMediaId, "med")
            val snap = firestore.collection("media").document(safeId).get().await()
            if (!snap.exists()) return null
            MovieBoxSubjectMatcher.extractRawMovieBoxId(snap.getString("movieboxId"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Persists ONLY the stable MovieBox subject ID (never expiring stream URLs!) to Firestore
     * when the current user is the verified catalogue owner (respecting strict Firestore security rules).
     */
    private suspend fun persistStableMappingIfPermitted(
        item: MediaItem,
        match: MovieBoxMappingMatch
    ) {
        val firestore = db ?: return
        val user = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return
        if (!user.email.equals(ownerEmail, ignoreCase = true)) return

        try {
            val safeMediaId = FirestoreIdUtils.sanitizeId(item.subjectId, "med")
            val mediaRef = firestore.collection("media").document(safeMediaId)
            val snap = mediaRef.get().await()
            if (snap.exists()) {
                mediaRef.update(
                    mapOf(
                        "movieboxId" to match.movieboxSubjectId.take(128),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            val lookupKey = FirestoreIdUtils.externalLookupKey("MOVIEBOX", item.mediaType, match.movieboxSubjectId)
            firestore.collection("external_ids").document(lookupKey).set(
                mapOf(
                    "mediaId" to safeMediaId,
                    "provider" to "MOVIEBOX",
                    "externalId" to match.movieboxSubjectId.take(128),
                    "mediaType" to item.mediaType.wireValue,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Non-fatal: could not persist stable MovieBox mapping to Firestore", e)
        }
    }

    private suspend fun getOptionalFirebaseIdToken(forceRefresh: Boolean = false): String? {
        idTokenProvider?.let { provider ->
            return runCatching { provider(forceRefresh) }.getOrNull()
        }
        return runCatching {
            Firebase.auth.currentUser?.getIdToken(forceRefresh)?.await()?.token
        }.getOrNull()
    }

    private companion object {
        const val TAG = "PlaybackRepo"
    }
}
