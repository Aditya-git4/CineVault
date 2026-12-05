package com.example.data.playback

import com.example.data.model.EpisodeItem
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ProviderId
import com.example.data.model.SeasonGroup
import com.example.data.model.ServerConfig
import com.example.data.model.StreamRoutingMode
import com.example.data.model.SubtitleTrack
import com.example.data.provider.arr
import com.example.data.provider.obj
import com.example.data.provider.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/**
 * Dedicated MovieBox playback resolution service, strictly separated from metadata discovery.
 *
 * Supports:
 * 1. CineVault Cloud Playback API (`/api/playback/availability`, `/api/playback/sources`, `/api/playback/episodes`, `/api/playback/progress`)
 *    when `workerBaseUrl` is configured.
 * 2. Direct self-hosted `solo12345689/moviebox-internal-api` FastAPI endpoints:
 *    - `/search` (for unambiguous subject ID lookup)
 *    - `/detail-v2/{id}` & `/detail/{id}` + `/episodes/{id}` (seasons, episodes, resource & language variants)
 *    - `/play-info-v2/{id}`, `/play-info/{id}`, `/stream/{id}`, `/play/{id}` (play-info & multi-quality streams)
 *    - `/subtitles/{id}`, `/subtitles/stream/{streamId}`, `/subtitles/external/{id}`
 *
 * Uses `kotlinx.serialization.json` exclusively so all parsing and resolution is 100% pure-JVM testable.
 * Never invents fake URLs and never attempts to bypass DRM or authentication controls.
 */
class MovieBoxPlaybackProvider(
    private val okHttpClient: OkHttpClient
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class ResourceMetadata(
        val seasons: List<SeasonGroup> = emptyList(),
        val languages: List<PlaybackLanguageOption> = emptyList(),
        val hasPlayableResource: Boolean? = null
    )

    data class StreamResolutionOutcome(
        val state: PlaybackAvailabilityState,
        val bundle: PlaybackBundle? = null,
        val message: String = "",
        val detailHint: String = ""
    )

    // --- 1. MovieBox Subject Search (for External ID Mapping) ---

    suspend fun searchMovieBoxCandidates(
        config: ServerConfig,
        query: String,
        mediaType: MediaType? = null
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "MovieBox server URL is not configured." }
            val trimmed = query.trim()
            if (trimmed.isBlank()) return@runCatching emptyList()
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val base = config.normalizedBaseUrl
            val searchPath = config.endpoints.searchPath

            var lastResp: RawHttpResponse? = null
            for (param in listOf("q", "keyword", "query")) {
                val resp = executeGet("$base$searchPath?$param=$encoded", config.authToken)
                lastResp = resp
                if (resp.code in 200..299) {
                    val items = parseSearchCandidates(resp.body, base)
                    return@runCatching if (mediaType != null) {
                        items.filter { candidate ->
                            candidate.mediaType == mediaType ||
                                mediaType == MediaType.ANIME ||
                                candidate.mediaType == MediaType.ANIME
                        }
                    } else {
                        items
                    }
                }
                if (resp.code != 400 && resp.code != 422) break
            }
            throw PlaybackHttpException(
                code = lastResp?.code ?: 0,
                message = "MovieBox search failed (HTTP ${lastResp?.code ?: 0})"
            )
        }
    }

    // --- 2. Resource, Language & Episode Detection ---

    suspend fun fetchResourceMetadata(
        config: ServerConfig,
        movieboxSubjectId: String
    ): Result<ResourceMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            val safeMbId = MovieBoxSubjectMatcher.extractRawMovieBoxId(movieboxSubjectId)
                ?: throw IllegalArgumentException("Invalid MovieBox subject ID: $movieboxSubjectId")
            require(config.isConfigured) { "MovieBox server URL is not configured." }

            val base = config.normalizedBaseUrl
            val encodedId = URLEncoder.encode(safeMbId, "UTF-8")

            // Prefer /detail-v2 when available (per moviebox-internal-api), falling back to configured /detail
            val detailResp = executePathOrQuery(base, "/detail-v2", encodedId, config.authToken)
                .takeIf { it.code in 200..299 }
                ?: executePathOrQuery(base, config.endpoints.detailPath, encodedId, config.authToken)

            var seasons = emptyList<SeasonGroup>()
            var languages = emptyList<PlaybackLanguageOption>()
            var hasResource: Boolean? = null

            if (detailResp.code in 200..299) {
                val parsed = parseResourceMetadata(detailResp.body, base, safeMbId)
                seasons = parsed.seasons
                languages = parsed.languages
                hasResource = parsed.hasPlayableResource
            } else if (detailResp.code == 401 || detailResp.code == 403) {
                throw PlaybackHttpException(detailResp.code, "MovieBox authentication required.")
            }

            if (seasons.isEmpty()) {
                val epResp = runCatching {
                    executePathOrQuery(base, config.endpoints.episodesPath, encodedId, config.authToken)
                }.getOrNull()
                if (epResp != null && epResp.code in 200..299) {
                    val parsedEps = parseSeasonsFromJson(epResp.body, base)
                    if (parsedEps.isNotEmpty()) seasons = parsedEps
                }
            }

            ResourceMetadata(
                seasons = seasons,
                languages = languages,
                hasPlayableResource = hasResource
            )
        }
    }

    // --- 3. Play-Info & Stream Resolution (MovieBox FastAPI) ---

    suspend fun resolveMovieBoxStreams(
        config: ServerConfig,
        canonicalMediaId: String,
        movieboxSubjectId: String,
        seasonNumber: Int = 0,
        episodeNumber: Int = 0,
        languageSubjectId: String? = null
    ): StreamResolutionOutcome = withContext(Dispatchers.IO) {
        val targetMbId = MovieBoxSubjectMatcher.extractRawMovieBoxId(
            languageSubjectId?.takeIf { it.isNotBlank() } ?: movieboxSubjectId
        ) ?: return@withContext StreamResolutionOutcome(
            state = PlaybackAvailabilityState.NO_MOVIEBOX_MATCH,
            message = "This title does not have a valid MovieBox subject ID.",
            detailHint = "TMDB and AniList IDs cannot be sent directly to MovieBox playback endpoints."
        )

        if (!config.isConfigured) {
            return@withContext StreamResolutionOutcome(
                state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                message = "Playback backend is not configured yet.",
                detailHint = "Add your MovieBox FastAPI server URL or Cloud Run Playback API URL in the Server tab."
            )
        }

        val base = config.normalizedBaseUrl
        val encodedId = URLEncoder.encode(targetMbId, "UTF-8")
        val querySuffix = buildEpisodeQuery(seasonNumber, episodeNumber)

        try {
            // Try documented MovieBox play-info routes in priority order (internal-api + Moviebox-API2/faisaljs)
            val candidatePaths = listOf(
                "/play-info-v2",
                "/play-info",
                config.endpoints.streamPath,
                "/api/stream",
                "/play"
            ).distinct()

            var winningResp: RawHttpResponse? = null
            var winningPath = ""
            var lastErrorCode = 0

            for (path in candidatePaths) {
                val resp = fetchStreamCandidate(base, path, encodedId, querySuffix, config.authToken)
                if (resp.code in 200..299 && resp.body.isNotBlank()) {
                    winningResp = resp
                    winningPath = path
                    break
                }
                lastErrorCode = resp.code
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext StreamResolutionOutcome(
                        state = PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                        message = "MovieBox server requires an authorized account session.",
                        detailHint = "Sign in on your MovieBox backend or update your Bearer token in the Server tab."
                    )
                }
            }

            if (winningResp == null) {
                return@withContext when (lastErrorCode) {
                    404 -> StreamResolutionOutcome(
                        state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                        message = "No playable stream was returned by MovieBox for this title.",
                        detailHint = "MovieBox did not return an active stream for subject $targetMbId."
                    )
                    in 500..599 -> StreamResolutionOutcome(
                        state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                        message = "MovieBox server returned HTTP $lastErrorCode.",
                        detailHint = "Verify your MovieBox FastAPI backend and upstream session are healthy."
                    )
                    else -> StreamResolutionOutcome(
                        state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                        message = "No stream endpoint responded with playable media (HTTP $lastErrorCode)."
                    )
                }
            }

            val parsedBundle = parsePlayInfoBundle(
                rawJson = winningResp.body,
                canonicalMediaId = canonicalMediaId,
                movieboxSubjectId = targetMbId,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                baseUrl = base,
                resolvedVia = "MovieBox $winningPath"
            )

            // Fetch subtitle endpoints in parallel (per moviebox-internal-api: /subtitles/{id}, /subtitles/stream/{streamId}, /subtitles/external/{id})
            val extraSubtitles = fetchSubtitles(
                base = base,
                encodedId = encodedId,
                streamId = parsedBundle.sources.firstOrNull()?.streamId.orEmpty(),
                querySuffix = querySuffix,
                config = config
            )
            val finalBundle = parsedBundle.copy(
                subtitles = (parsedBundle.subtitles + extraSubtitles).distinctBy { it.url }
            )

            return@withContext classifyBundleOutcome(finalBundle)
        } catch (e: Exception) {
            classifyNetworkException(e)
        }
    }

    // --- 4. CineVault Cloud Playback API Client (/api/playback/*) ---

    suspend fun fetchCloudHealth(
        workerBaseUrl: String,
        authToken: String = ""
    ): BackendHealthReport = withContext(Dispatchers.IO) {
        val base = workerBaseUrl.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            return@withContext BackendHealthReport(
                reachable = false,
                summary = "Invalid backend URL",
                errorDetail = "Enter a valid http:// or https:// CineVault Cloud Playback API URL."
            )
        }
        val started = System.currentTimeMillis()
        try {
            val resp = executeGetWithRetry("$base/api/playback/health", authToken)
            val latency = System.currentTimeMillis() - started
            if (resp.code == 401 || resp.code == 403) {
                return@withContext BackendHealthReport(
                    reachable = true,
                    backendStatus = "auth_required",
                    latencyMs = latency,
                    summary = "Backend reachable, but authentication is required (HTTP ${resp.code}).",
                    errorDetail = "Provide a valid auth token or allow public read-only health checks."
                )
            }
            if (resp.code in 200..299) {
                return@withContext parseBackendHealthJson(resp.body, latency)
            }
            // Fallback to /health for coordinator / legacy deployments
            val legacyResp = executeGetWithRetry("$base/health", authToken)
            val legacyLatency = System.currentTimeMillis() - started
            if (legacyResp.code in 200..299) {
                return@withContext parseLegacyHealthJson(legacyResp.body, legacyLatency)
            }
            val code = resp.code
            val detail = when (code) {
                502, 503, 504 -> "Reverse proxy / Cloudflare Tunnel responded HTTP $code — the CineVault backend container may be restarting or stopped."
                404 -> "Server reached, but neither /api/playback/health nor /health responded (HTTP 404). Verify this is your CineVault Node.js backend URL."
                else -> "Verify your CineVault backend is running and exposes /api/playback/health."
            }
            BackendHealthReport(
                reachable = false,
                latencyMs = latency,
                summary = "Playback backend returned HTTP $code",
                errorDetail = detail
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - started
            val detail = when (e) {
                is UnknownHostException -> "Host could not be resolved. Check your domain or Cloudflare Quick Tunnel URL."
                is ConnectException -> "Connection refused. Ensure Docker containers and reverse proxy/tunnel are running."
                is SocketTimeoutException -> "Connection timed out after ${latency}ms. Check EC2 security groups or tunnel status."
                is SSLException -> "HTTPS/TLS handshake failed. Verify certificate or Cloudflare Tunnel hostname."
                else -> e.localizedMessage ?: "Connection timed out or host unreachable."
            }
            BackendHealthReport(
                reachable = false,
                latencyMs = latency,
                summary = "Could not reach CineVault Cloud Playback API",
                errorDetail = detail
            )
        }
    }

    private suspend fun executeGetWithRetry(url: String, authToken: String, maxAttempts: Int = 2): RawHttpResponse {
        var lastException: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                val resp = executeGet(url, authToken)
                if (resp.code !in setOf(502, 503, 504) || attempt == maxAttempts) {
                    return resp
                }
            } catch (e: IOException) {
                lastException = e
                if (attempt == maxAttempts) throw e
            }
            kotlinx.coroutines.delay(350L)
        }
        throw lastException ?: IOException("Health probe failed for $url")
    }

    suspend fun fetchCloudAvailability(
        workerBaseUrl: String,
        canonicalMediaId: String,
        title: String,
        originalTitle: String,
        releaseYear: String,
        releaseDate: String,
        mediaType: MediaType,
        movieboxIdHint: String = "",
        externalIds: ExternalIdSet = ExternalIdSet(),
        status: String = "",
        alternateTitles: List<String> = emptyList(),
        firebaseIdToken: String? = null
    ): Result<PlaybackAvailabilityResult> = withContext(Dispatchers.IO) {
        runCatching {
            val base = workerBaseUrl.trim().trimEnd('/')
            val encodedMediaId = URLEncoder.encode(canonicalMediaId, "UTF-8")
            val effectiveMbId = movieboxIdHint.ifBlank { externalIds.movieboxId }
            val params = buildList {
                if (title.isNotBlank()) add("title=${URLEncoder.encode(title, "UTF-8")}")
                if (originalTitle.isNotBlank()) add("originalTitle=${URLEncoder.encode(originalTitle, "UTF-8")}")
                if (releaseYear.isNotBlank()) add("releaseYear=${URLEncoder.encode(releaseYear, "UTF-8")}")
                if (releaseDate.isNotBlank()) add("releaseDate=${URLEncoder.encode(releaseDate, "UTF-8")}")
                if (status.isNotBlank()) add("status=${URLEncoder.encode(status, "UTF-8")}")
                add("mediaType=${URLEncoder.encode(mediaType.wireValue, "UTF-8")}")
                if (effectiveMbId.isNotBlank()) add("movieboxId=${URLEncoder.encode(effectiveMbId, "UTF-8")}")
                if (externalIds.tmdbId.isNotBlank()) add("tmdbId=${URLEncoder.encode(externalIds.tmdbId, "UTF-8")}")
                if (externalIds.imdbId.isNotBlank()) add("imdbId=${URLEncoder.encode(externalIds.imdbId, "UTF-8")}")
                if (externalIds.anilistId.isNotBlank()) add("anilistId=${URLEncoder.encode(externalIds.anilistId, "UTF-8")}")
                if (externalIds.malId.isNotBlank()) add("malId=${URLEncoder.encode(externalIds.malId, "UTF-8")}")
                if (externalIds.mxplayerId.isNotBlank()) add("mxplayerId=${URLEncoder.encode(externalIds.mxplayerId, "UTF-8")}")
                if (externalIds.hianimeId.isNotBlank()) add("hianimeId=${URLEncoder.encode(externalIds.hianimeId, "UTF-8")}")
                if (alternateTitles.isNotEmpty()) {
                    alternateTitles.filter { it.isNotBlank() }.distinct().forEach { alt ->
                        add("alternateTitles=${URLEncoder.encode(alt, "UTF-8")}")
                    }
                }
            }.joinToString("&")
            val resp = executeGet("$base/api/playback/availability/$encodedMediaId?$params", firebaseIdToken.orEmpty())
            if (resp.code == 401 || resp.code == 403) {
                return@runCatching PlaybackAvailabilityResult(
                    state = PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                    canonicalMediaId = canonicalMediaId,
                    message = "Playback backend requires authentication."
                )
            }
            if (resp.code !in 200..299) {
                throw PlaybackHttpException(resp.code, "Cloud playback availability returned HTTP ${resp.code}")
            }
            parseCloudAvailabilityJson(resp.body, canonicalMediaId, base)
        }
    }

    suspend fun fetchCloudSources(
        workerBaseUrl: String,
        canonicalMediaId: String,
        movieboxSubjectId: String = "",
        mediaType: MediaType = MediaType.MOVIE,
        seasonNumber: Int = 0,
        episodeNumber: Int = 0,
        languageId: String = "",
        audioPreference: String = "sub",
        title: String = "",
        originalTitle: String = "",
        releaseYear: String = "",
        externalIds: ExternalIdSet = ExternalIdSet(),
        alternateTitles: List<String> = emptyList(),
        firebaseIdToken: String? = null
    ): StreamResolutionOutcome = withContext(Dispatchers.IO) {
        try {
            val base = workerBaseUrl.trim().trimEnd('/')
            val encodedMediaId = URLEncoder.encode(canonicalMediaId, "UTF-8")
            val effectiveMbId = movieboxSubjectId.ifBlank { externalIds.movieboxId }
            val params = buildList {
                add("mediaType=${URLEncoder.encode(mediaType.wireValue, "UTF-8")}")
                if (seasonNumber > 0) add("season=$seasonNumber")
                if (episodeNumber > 0) add("episode=$episodeNumber")
                if (effectiveMbId.isNotBlank()) add("movieboxId=${URLEncoder.encode(effectiveMbId, "UTF-8")}")
                if (languageId.isNotBlank()) add("lang=${URLEncoder.encode(languageId, "UTF-8")}")
                if (audioPreference.isNotBlank()) add("audio=${URLEncoder.encode(audioPreference, "UTF-8")}")
                if (title.isNotBlank()) add("title=${URLEncoder.encode(title, "UTF-8")}")
                if (originalTitle.isNotBlank()) add("originalTitle=${URLEncoder.encode(originalTitle, "UTF-8")}")
                if (releaseYear.isNotBlank()) add("releaseYear=${URLEncoder.encode(releaseYear, "UTF-8")}")
                if (externalIds.tmdbId.isNotBlank()) add("tmdbId=${URLEncoder.encode(externalIds.tmdbId, "UTF-8")}")
                if (externalIds.imdbId.isNotBlank()) add("imdbId=${URLEncoder.encode(externalIds.imdbId, "UTF-8")}")
                if (externalIds.anilistId.isNotBlank()) add("anilistId=${URLEncoder.encode(externalIds.anilistId, "UTF-8")}")
                if (externalIds.malId.isNotBlank()) add("malId=${URLEncoder.encode(externalIds.malId, "UTF-8")}")
                if (externalIds.mxplayerId.isNotBlank()) add("mxplayerId=${URLEncoder.encode(externalIds.mxplayerId, "UTF-8")}")
                if (externalIds.hianimeId.isNotBlank()) add("hianimeId=${URLEncoder.encode(externalIds.hianimeId, "UTF-8")}")
                if (alternateTitles.isNotEmpty()) {
                    alternateTitles.filter { it.isNotBlank() }.distinct().forEach { alt ->
                        add("alternateTitles=${URLEncoder.encode(alt, "UTF-8")}")
                    }
                }
            }.joinToString("&")
            val url = if (params.isNotBlank()) {
                "$base/api/playback/sources/$encodedMediaId?$params"
            } else {
                "$base/api/playback/sources/$encodedMediaId"
            }
            val resp = executeGet(url, firebaseIdToken.orEmpty())
            val root = parseJsonObject(resp.body)
            val statusStr = root?.let { firstString(it, "status", "state") }.orEmpty()
            val mappedState = parseAvailabilityState(statusStr)

            val serverMessage = root?.str("message").orEmpty().ifBlank { root?.str("error").orEmpty() }

            if (resp.code == 401 || resp.code == 403) {
                return@withContext StreamResolutionOutcome(
                    state = mappedState ?: PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                    message = serverMessage.ifBlank { "Sign in or entitlement required by the playback service." }
                )
            }
            if (resp.code == 429) {
                val retryAfterSec = root?.str("retryAfterSec")?.toIntOrNull()?.takeIf { it > 0 }
                val retryHint = if (retryAfterSec != null) {
                    "Too many playback requests. Please wait $retryAfterSec seconds and retry."
                } else {
                    "Too many playback requests. Please wait a moment and retry."
                }
                return@withContext StreamResolutionOutcome(
                    state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                    message = serverMessage.ifBlank { retryHint },
                    detailHint = retryHint
                )
            }
            if (resp.code !in 200..299) {
                val fallbackState = mappedState ?: when (resp.code) {
                    404 -> PlaybackAvailabilityState.NO_STREAM_FOUND
                    else -> PlaybackAvailabilityState.PROVIDER_UNAVAILABLE
                }
                return@withContext StreamResolutionOutcome(
                    state = fallbackState,
                    message = serverMessage.ifBlank { "Playback API returned HTTP ${resp.code}." }
                )
            }
            val bundle = parsePlayInfoBundle(
                rawJson = resp.body,
                canonicalMediaId = canonicalMediaId,
                movieboxSubjectId = effectiveMbId,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                baseUrl = base,
                resolvedVia = root?.str("provider").orEmpty().ifBlank { "Cloud Playback API" }
            )
            classifyBundleOutcome(bundle)
        } catch (e: Exception) {
            classifyNetworkException(e)
        }
    }

    suspend fun fetchCloudEpisodes(
        workerBaseUrl: String,
        canonicalMediaId: String,
        movieboxSubjectId: String = "",
        firebaseIdToken: String? = null
    ): Result<List<SeasonGroup>> = withContext(Dispatchers.IO) {
        runCatching {
            val base = workerBaseUrl.trim().trimEnd('/')
            val encodedMediaId = URLEncoder.encode(canonicalMediaId, "UTF-8")
            val query = if (movieboxSubjectId.isNotBlank()) {
                "?movieboxId=${URLEncoder.encode(movieboxSubjectId, "UTF-8")}"
            } else ""
            val resp = executeGet("$base/api/playback/episodes/$encodedMediaId$query", firebaseIdToken.orEmpty())
            if (resp.code !in 200..299) {
                throw PlaybackHttpException(resp.code, "Episodes request failed (HTTP ${resp.code})")
            }
            parseSeasonsFromJson(resp.body, base)
        }
    }

    suspend fun syncProgressToCloudApi(
        workerBaseUrl: String,
        firebaseIdToken: String,
        canonicalMediaId: String,
        title: String,
        posterUrl: String,
        backdropUrl: String,
        mediaType: MediaType,
        seasonNumber: Int,
        episodeNumber: Int,
        episodeTitle: String,
        positionMs: Long,
        durationMs: Long
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val base = workerBaseUrl.trim().trimEnd('/')
            val payload = JsonObject(
                mapOf(
                    "mediaId" to JsonPrimitive(canonicalMediaId),
                    "title" to JsonPrimitive(title),
                    "posterUrl" to JsonPrimitive(posterUrl),
                    "backdropUrl" to JsonPrimitive(backdropUrl),
                    "mediaType" to JsonPrimitive(mediaType.wireValue),
                    "seasonNumber" to JsonPrimitive(seasonNumber),
                    "episodeNumber" to JsonPrimitive(episodeNumber),
                    "episodeTitle" to JsonPrimitive(episodeTitle),
                    "positionMs" to JsonPrimitive(positionMs),
                    "durationMs" to JsonPrimitive(durationMs)
                )
            ).toString()
            val req = Request.Builder()
                .url("$base/api/playback/progress")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $firebaseIdToken")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) {
                    throw PlaybackHttpException(resp.code, "Progress sync returned HTTP ${resp.code}")
                }
            }
        }
    }

    // --- Routing Mode Wrapping (Direct / Proxy / Compat) ---

    fun applyRoutingMode(
        source: PlaybackSource,
        config: ServerConfig,
        overrideMode: StreamRoutingMode? = null
    ): String {
        val mode = overrideMode ?: config.routingMode
        val base = config.normalizedBaseUrl.ifBlank { config.normalizedWorkerBaseUrl }
        val rawUrl = resolveAbsoluteUrl(source.url, base)
        if (mode == StreamRoutingMode.DIRECT || !config.isConfigured) return rawUrl
        if (rawUrl.contains(config.endpoints.proxyMediaPath) ||
            rawUrl.contains(config.endpoints.playCompatPath) ||
            rawUrl.contains("/api/playback/relay")
        ) {
            return rawUrl
        }
        val encoded = URLEncoder.encode(rawUrl, "UTF-8")
        val targetPath = when (mode) {
            StreamRoutingMode.PROXY_MEDIA -> config.endpoints.proxyMediaPath
            StreamRoutingMode.PLAY_COMPAT -> config.endpoints.playCompatPath
            StreamRoutingMode.DIRECT -> return rawUrl
        }
        return "${config.normalizedBaseUrl}$targetPath?url=$encoded"
    }

    // --- Internal HTTP & Parsing Helpers ---

    private suspend fun fetchSubtitles(
        base: String,
        encodedId: String,
        streamId: String,
        querySuffix: String,
        config: ServerConfig
    ): List<SubtitleTrack> = coroutineScope {
        val primarySub = async {
            runCatching {
                val r = fetchStreamCandidate(base, config.endpoints.subtitlesPath, encodedId, querySuffix, config.authToken)
                if (r.code in 200..299) parseSubtitleTracks(r.body, base) else emptyList()
            }.getOrDefault(emptyList())
        }
        val streamSub = async {
            if (streamId.isBlank()) emptyList()
            else runCatching {
                val encStream = URLEncoder.encode(streamId, "UTF-8")
                val r = executeGet("$base/subtitles/stream/$encStream", config.authToken)
                if (r.code in 200..299) parseSubtitleTracks(r.body, base) else emptyList()
            }.getOrDefault(emptyList())
        }
        val externalSub = async {
            runCatching {
                val r = fetchStreamCandidate(base, "/subtitles/external", encodedId, querySuffix, config.authToken)
                if (r.code in 200..299) parseSubtitleTracks(r.body, base) else emptyList()
            }.getOrDefault(emptyList())
        }
        val api2Sub = async {
            runCatching {
                val suffix = if (querySuffix.isNotBlank()) "?$querySuffix" else ""
                val r = executeGet("$base/api/stream/$encodedId/captions$suffix", config.authToken)
                if (r.code in 200..299) parseSubtitleTracks(r.body, base) else emptyList()
            }.getOrDefault(emptyList())
        }
        (primarySub.await() + streamSub.await() + externalSub.await() + api2Sub.await()).distinctBy { it.url }
    }

    private fun classifyBundleOutcome(bundle: PlaybackBundle): StreamResolutionOutcome {
        if (bundle.sources.isEmpty()) {
            return StreamResolutionOutcome(
                state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                bundle = bundle,
                message = "No playable stream URLs were returned for this title.",
                detailHint = "The provider matched the title, but no active stream links are currently available."
            )
        }
        if (bundle.sources.all { it.isDrmProtected }) {
            return StreamResolutionOutcome(
                state = PlaybackAvailabilityState.DRM_PROTECTED,
                bundle = bundle,
                message = "This stream is DRM-protected and cannot be played directly.",
                detailHint = "CineVault respects provider access controls and does not bypass DRM."
            )
        }
        if (bundle.playableSources.isEmpty()) {
            val foundFormats = bundle.sources.map { it.format.label }.distinct().joinToString(", ")
            return StreamResolutionOutcome(
                state = PlaybackAvailabilityState.UNSUPPORTED_FORMAT,
                bundle = bundle,
                message = "Returned stream format ($foundFormats) is not supported by Media3.",
                detailHint = "Switch to Compat Mode (/play-compat) in Server settings if your backend supports FFmpeg transcoding."
            )
        }
        return StreamResolutionOutcome(
            state = PlaybackAvailabilityState.AVAILABLE,
            bundle = bundle,
            message = "Playable via ${bundle.resolvedVia}"
        )
    }

    private fun classifyNetworkException(e: Exception): StreamResolutionOutcome = when (e) {
        is PlaybackHttpException -> when (e.code) {
            401, 403 -> StreamResolutionOutcome(
                state = PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                message = e.message ?: "Provider authentication required."
            )
            404 -> StreamResolutionOutcome(
                state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                message = e.message ?: "No stream found."
            )
            else -> StreamResolutionOutcome(
                state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                message = e.message ?: "Playback server error (HTTP ${e.code})."
            )
        }
        is UnknownHostException, is ConnectException, is SocketTimeoutException, is SSLException, is IOException ->
            StreamResolutionOutcome(
                state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                message = "Could not reach the playback server.",
                detailHint = e.localizedMessage ?: "Check your network connection and playback backend status."
            )
        else -> StreamResolutionOutcome(
            state = PlaybackAvailabilityState.PLAYBACK_FAILED,
            message = e.localizedMessage ?: "Unexpected error while resolving playback."
        )
    }

    private fun buildEpisodeQuery(season: Int, episode: Int): String = buildString {
        if (season > 0) append("season=$season&se=$season")
        if (episode > 0) {
            if (isNotEmpty()) append("&")
            append("episode=$episode&ep=$episode")
        }
    }

    private fun fetchStreamCandidate(
        base: String,
        path: String,
        encodedId: String,
        querySuffix: String,
        token: String
    ): RawHttpResponse {
        val pathUrl = buildString {
            append("$base$path/$encodedId")
            if (querySuffix.isNotBlank()) append("?$querySuffix")
        }
        val resp = executeGet(pathUrl, token)
        if (resp.code in 200..299) return resp
        if (resp.code == 404 || resp.code == 422) {
            val queryUrl = buildString {
                append("$base$path?subject_id=$encodedId")
                if (querySuffix.isNotBlank()) append("&$querySuffix")
            }
            return executeGet(queryUrl, token)
        }
        return resp
    }

    private fun executePathOrQuery(
        base: String,
        path: String,
        encodedId: String,
        token: String
    ): RawHttpResponse {
        val pathResp = executeGet("$base$path/$encodedId", token)
        if (pathResp.code in 200..299) return pathResp
        if (pathResp.code == 404 || pathResp.code == 422) {
            val queryResp = executeGet("$base$path?subject_id=$encodedId", token)
            if (queryResp.code in 200..299) return queryResp
            return executeGet("$base$path?id=$encodedId", token)
        }
        return pathResp
    }

    private data class RawHttpResponse(val code: Int, val body: String)

    private fun executeGet(url: String, authToken: String): RawHttpResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
        if (authToken.isNotBlank()) {
            val value = if (authToken.startsWith("Bearer ", ignoreCase = true)) authToken else "Bearer $authToken"
            builder.header("Authorization", value)
        }
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            return RawHttpResponse(resp.code, resp.body?.string().orEmpty())
        }
    }

    // --- Pure kotlinx.serialization.json Parsers ---

    internal fun parseSearchCandidates(rawJson: String, baseUrl: String): List<MediaItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                val container = root.obj("data") ?: root
                firstArray(container, "items", "results", "subjects", "subjectList", "list", "data")
            }
            else -> null
        } ?: return emptyList()

        return array.mapNotNull { elem ->
            val obj = (elem as? JsonObject) ?: return@mapNotNull null
            parseMediaItem(obj, baseUrl)
        }.distinctBy { it.subjectId }
    }

    internal fun parseResourceMetadata(rawJson: String, baseUrl: String, subjectId: String): ResourceMetadata {
        val root = parseJsonObject(rawJson) ?: return ResourceMetadata()
        val container = root.obj("data") ?: root
        val subjectObj = container.obj("subject") ?: container
        val resourceObj = container.obj("resource") ?: subjectObj.obj("resource") ?: container

        val seasons = parseSeasonsFromObject(container, baseUrl)
            .ifEmpty { parseSeasonsFromObject(subjectObj, baseUrl) }

        val languages = parseLanguagesFromObject(container, subjectObj, resourceObj, subjectId)
        val hasResourceFlag = when {
            subjectObj.containsKey("hasResource") -> subjectObj.bool("hasResource")
            container.containsKey("hasResource") -> container.bool("hasResource")
            resourceObj.containsKey("hasResource") -> resourceObj.bool("hasResource")
            seasons.isNotEmpty() || languages.isNotEmpty() -> true
            else -> null
        }

        return ResourceMetadata(
            seasons = seasons,
            languages = languages,
            hasPlayableResource = hasResourceFlag
        )
    }

    internal fun parsePlayInfoBundle(
        rawJson: String,
        canonicalMediaId: String,
        movieboxSubjectId: String,
        seasonNumber: Int,
        episodeNumber: Int,
        baseUrl: String,
        resolvedVia: String
    ): PlaybackBundle {
        val root = parseJsonObject(rawJson) ?: return PlaybackBundle(canonicalMediaId, movieboxSubjectId, seasonNumber, episodeNumber)
        val container = root.obj("data") ?: root
        val globalHeaders = parseHeadersMap(container.obj("headers") ?: root.obj("headers"))
        val cookieStr = firstString(container, "cookie", "cookies")
            .ifBlank { firstString(root, "cookie", "cookies") }
        val mergedGlobalHeaders = buildMap {
            putAll(globalHeaders)
            if (cookieStr.isNotBlank() && !containsKey("Cookie")) put("Cookie", cookieStr)
        }

        val resolvedMbId = firstString(container, "movieboxSubjectId", "subjectId", "subject_id")
            .ifBlank { movieboxSubjectId }
        val bundleProvider = firstString(container, "provider").ifBlank { resolvedVia }

        val sources = mutableListOf<PlaybackSource>()
        val nestedSubtitles = mutableListOf<SubtitleTrack>()
        val streamsArr = firstArray(container, "sources", "streams", "downloads", "urls", "qualities", "list")
        if (streamsArr != null) {
            streamsArr.forEachIndexed { idx, elem ->
                val obj = elem as? JsonObject ?: return@forEachIndexed
                val url = firstString(obj, "uri", "url", "playUrl", "streamUrl", "src", "link")
                if (url.isBlank()) return@forEachIndexed
                val absUrl = resolveAbsoluteUrl(url, baseUrl)
                val height = obj.int("heightPx", 0).takeIf { it > 0 }
                    ?: obj.int("height", 0).takeIf { it > 0 }
                    ?: extractHeightFromLabel(firstString(obj, "resolutions", "resolution", "quality", "label", "definition"))
                val rawQuality = firstString(obj, "resolutions", "resolution", "quality", "label", "definition")
                    .ifBlank { if (height > 0) "${height}p" else "Source ${idx + 1}" }
                val formatHint = firstString(obj, "format", "type", "container")
                val mimeHint = firstString(obj, "mimeType", "mime_type", "contentType")
                val codec = firstString(obj, "codec", "codecName", "videoCodec")
                val lang = firstString(obj, "audioLanguage", "language", "lang", "dub")
                val audioKindRaw = firstString(obj, "audioKind", "audio_kind")
                val audioLanguageCodes = obj.arr("audioLanguages")
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { code -> code.isNotBlank() } }
                    .orEmpty()
                val size = firstString(obj, "sizeLabel", "size", "sizeText")
                val streamId = firstString(obj, "streamId", "id", "stream_id")
                val srcProvider = firstString(obj, "provider").ifBlank { bundleProvider }
                val verified = (obj["verified"] as? JsonPrimitive)
                    ?.contentOrNull
                    ?.toBooleanStrictOrNull()
                val drmProtected = obj.bool("drm", false) ||
                    obj.bool("isDrmProtected", false) ||
                    obj.bool("drmProtected", false) ||
                    obj.obj("drm") != null ||
                    firstString(obj, "drmType", "encryption").equals("widevine", ignoreCase = true) ||
                    firstString(obj, "drmType", "encryption").equals("playready", ignoreCase = true)

                val introObj = obj.obj("introSkip")
                val introStartMs = introObj?.let {
                    it.int("startMs", 0).takeIf { v -> v > 0 }?.toLong()
                        ?: (it.int("startSec", 0).toLong() * 1000L)
                } ?: 0L
                val introEndMs = introObj?.let {
                    it.int("endMs", 0).takeIf { v -> v > 0 }?.toLong()
                        ?: (it.int("endSec", 0).toLong() * 1000L)
                } ?: 0L

                obj.arr("subtitles")?.let { subArr ->
                    nestedSubtitles.addAll(parseSubtitleArray(subArr, baseUrl))
                }

                val itemHeaders = mergedGlobalHeaders + parseHeadersMap(obj.obj("headers"))
                sources.add(
                    PlaybackSource(
                        url = absUrl,
                        qualityLabel = normalizeQualityLabel(rawQuality),
                        heightPx = height,
                        format = StreamFormat.detect(absUrl, formatHint, mimeHint),
                        codec = codec,
                        language = lang,
                        audioKind = normalizeAudioKind(audioKindRaw.ifBlank { lang }),
                        audioLanguages = audioLanguageCodes,
                        sizeLabel = size,
                        headers = itemHeaders,
                        streamId = streamId,
                        verified = verified,
                        isDrmProtected = drmProtected,
                        providerName = srcProvider,
                        introSkipStartMs = introStartMs,
                        introSkipEndMs = introEndMs
                    )
                )
            }
        }

        // Single direct URL fallback
        val directUrl = firstString(container, "uri", "url", "playUrl", "streamUrl", "hls", "dash", "mp4")
        if (directUrl.isNotBlank()) {
            val absDirect = resolveAbsoluteUrl(directUrl, baseUrl)
            if (sources.none { it.url == absDirect }) {
                val rawQ = firstString(container, "quality", "resolution").ifBlank { "Auto" }
                val directLang = firstString(container, "audioLanguage", "language", "lang")
                val directAudioKind = firstString(container, "audioKind", "audio_kind")
                val directAudioCodes = container.arr("audioLanguages")
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { code -> code.isNotBlank() } }
                    .orEmpty()
                sources.add(
                    PlaybackSource(
                        url = absDirect,
                        qualityLabel = normalizeQualityLabel(rawQ),
                        heightPx = extractHeightFromLabel(rawQ),
                        format = StreamFormat.detect(absDirect, firstString(container, "format", "type")),
                        codec = firstString(container, "codec"),
                        language = directLang,
                        audioKind = normalizeAudioKind(directAudioKind.ifBlank { directLang }),
                        audioLanguages = directAudioCodes,
                        headers = mergedGlobalHeaders,
                        isDrmProtected = container.bool("drm", false) || container.bool("isDrmProtected", false),
                        providerName = bundleProvider
                    )
                )
            }
        }

        val subtitles = (parseSubtitleTracksFromObject(container, baseUrl) + nestedSubtitles).distinctBy { it.url }
        val languages = parseLanguagesFromObject(container, container, container, resolvedMbId)
        // Keep bridge-verified sources ahead of unverified ones, then preserve
        // the previous quality ordering inside each group.
        val sortedSources = sources.distinctBy { it.url }
            .sortedWith(
                compareByDescending<PlaybackSource> { it.verified == true }
                    .thenByDescending { if (it.heightPx > 0) it.heightPx else qualityRank(it.qualityLabel) }
            )

        return PlaybackBundle(
            canonicalMediaId = canonicalMediaId,
            movieboxSubjectId = resolvedMbId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            sources = sortedSources,
            subtitles = subtitles,
            languages = languages,
            activeLanguageId = languages.firstOrNull()?.id.orEmpty(),
            resolvedVia = resolvedVia,
            providerName = sortedSources.firstOrNull()?.providerName?.ifBlank { bundleProvider } ?: bundleProvider,
            requestedAudioAvailable = container.bool("requestedAudioAvailable", true)
        )
    }

    internal fun parseSubtitleTracks(rawJson: String, baseUrl: String): List<SubtitleTrack> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        return when (elem) {
            is JsonArray -> parseSubtitleArray(elem, baseUrl)
            is JsonObject -> parseSubtitleTracksFromObject(elem.obj("data") ?: elem, baseUrl)
            else -> emptyList()
        }
    }

    private fun parseSubtitleTracksFromObject(container: JsonObject, baseUrl: String): List<SubtitleTrack> {
        val arr = firstArray(container, "subtitles", "captions", "tracks") ?: return emptyList()
        return parseSubtitleArray(arr, baseUrl)
    }

    private fun parseSubtitleArray(arr: JsonArray, baseUrl: String): List<SubtitleTrack> {
        val tracks = mutableListOf<SubtitleTrack>()
        arr.forEachIndexed { idx, elem ->
            val obj = elem as? JsonObject ?: return@forEachIndexed
            val url = firstString(obj, "url", "src", "file", "link", "subtitleUrl")
            if (url.isBlank()) return@forEachIndexed
            val lang = firstString(obj, "lan", "lang", "language", "code").ifBlank { "und" }
            val label = firstString(obj, "lanName", "label", "name", "languageName", "title")
                .ifBlank { lang.uppercase(Locale.US) }
            val absUrl = resolveAbsoluteUrl(url, baseUrl)
            val mimeType = when {
                absUrl.contains(".vtt", ignoreCase = true) -> "text/vtt"
                absUrl.contains(".ass", ignoreCase = true) || absUrl.contains(".ssa", ignoreCase = true) -> "text/x-ssa"
                else -> "application/x-subrip"
            }
            tracks.add(
                SubtitleTrack(
                    id = firstString(obj, "id").ifBlank { "sub_$idx" },
                    language = lang,
                    label = label,
                    url = absUrl,
                    mimeType = mimeType
                )
            )
        }
        return tracks.distinctBy { it.url }
    }

    internal fun parseBackendHealthJson(rawJson: String, latencyMs: Long): BackendHealthReport {
        val root = parseJsonObject(rawJson) ?: return BackendHealthReport(
            reachable = true,
            latencyMs = latencyMs,
            summary = "Backend responded with non-JSON payload."
        )
        val metaMap = buildMap<String, Boolean> {
            root.obj("metadataProviders")?.forEach { (k, v) ->
                val b = (v as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true
                put(k, b)
            }
        }
        val providersList = root.arr("providers")?.mapNotNull { elem ->
            val pObj = elem as? JsonObject ?: return@mapNotNull null
            val mediaTypes = pObj.arr("supportedMediaTypes")
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            val healthyPrim = pObj["healthy"] as? JsonPrimitive
            val healthyVal = healthyPrim?.contentOrNull?.let {
                when (it.lowercase(Locale.US)) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }
            ProviderHealthItem(
                id = pObj.str("id"),
                name = pObj.str("name").ifBlank { pObj.str("id") },
                supportedMediaTypes = mediaTypes,
                configured = pObj.bool("configured", false),
                enabled = pObj.bool("enabled", false),
                healthy = healthyVal,
                latencyMs = pObj.int("latencyMs", -1).takeIf { it >= 0 }?.toLong(),
                message = pObj.str("message"),
                lastCheckedAt = pObj.str("lastCheckedAt"),
                lastHealthyAt = pObj.str("lastHealthyAt")
            )
        }.orEmpty()

        val healthyCount = providersList.count { it.healthy == true }
        val enabledCount = providersList.count { it.enabled }
        val overall = root.str("status").ifBlank { if (healthyCount > 0) "healthy" else "unconfigured" }
        val firebaseReady = root.bool("firebaseReady", false)

        return BackendHealthReport(
            reachable = true,
            backendStatus = root.str("backendStatus").ifBlank { "ok" },
            overallStatus = overall,
            firebaseReady = firebaseReady,
            latencyMs = latencyMs,
            checkedAt = root.str("checkedAt"),
            metadataProviders = metaMap,
            playbackProviders = providersList,
            summary = when {
                healthyCount > 0 -> "Connected • $healthyCount/$enabledCount playback provider(s) healthy (${latencyMs}ms)"
                enabledCount > 0 -> "Backend connected (${latencyMs}ms), but $enabledCount configured playback provider(s) failed health check."
                else -> "Backend connected (${latencyMs}ms) • Firebase ${if (firebaseReady) "ready" else "offline"} • 0/${providersList.size} playback providers configured"
            },
            errorDetail = when {
                healthyCount > 0 -> ""
                enabledCount > 0 -> "Inspect upstream playback provider status cards below."
                else -> "Backend coordinator is healthy, but no upstream playback provider (MovieBox, MX Player, AniFlow, or TUI) is configured on the server yet."
            }
        )
    }

    private fun parseLegacyHealthJson(rawJson: String, latencyMs: Long): BackendHealthReport {
        val root = parseJsonObject(rawJson)
        val metaObj = root?.obj("metadataProviders") ?: root?.obj("providers")
        val metaMap = buildMap<String, Boolean> {
            metaObj?.forEach { (k, v) ->
                if (k == "TMDB" || k == "ANILIST" || k == "JIKAN" || k == "STREAMX") {
                    put(k, (v as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true) == true)
                }
            }
        }
        val firebaseReady = root?.bool("firebaseReady", false) == true
        val firebaseMode = root?.obj("firebase")?.str("mode").orEmpty()
        return BackendHealthReport(
            reachable = true,
            backendStatus = root?.str("status").orEmpty().ifBlank { "ok" },
            overallStatus = if (firebaseReady) "healthy" else "degraded",
            firebaseReady = firebaseReady,
            latencyMs = latencyMs,
            metadataProviders = metaMap,
            summary = buildString {
                append("Backend /health reachable (${latencyMs}ms)")
                if (firebaseMode.isNotBlank()) append(" • Firebase: $firebaseMode")
            }
        )
    }

    internal fun parseCloudAvailabilityJson(
        rawJson: String,
        canonicalMediaId: String,
        baseUrl: String
    ): PlaybackAvailabilityResult {
        val root = parseJsonObject(rawJson) ?: return PlaybackAvailabilityResult(
            state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
            canonicalMediaId = canonicalMediaId,
            message = "Invalid availability payload from playback server."
        )
        val rawState = firstString(root, "status", "state")
        val state = parseAvailabilityState(rawState) ?: PlaybackAvailabilityState.NO_STREAM_FOUND
        val qualities = root.arr("availableQualities")
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { q -> q.isNotBlank() } }
            .orEmpty()
        val audioLangs = root.arr("audioLanguages")
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        val subtitleLangs = root.arr("subtitleLanguages")
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        val languages = root.arr("availableLanguages")?.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val label = firstString(obj, "label", "name", "language")
            if (label.isBlank()) return@mapIndexedNotNull null
            PlaybackLanguageOption(
                id = firstString(obj, "id").ifBlank { "lang_$idx" },
                label = label,
                languageCode = firstString(obj, "languageCode", "code", "lan"),
                subjectId = firstString(obj, "subjectId", "subject_id"),
                isDub = obj.bool("isDub", false)
            )
        }.orEmpty()
        val seasons = parseSeasonsFromObject(root, baseUrl)
        val providerName = root.str("provider")
        val bundle = if (state == PlaybackAvailabilityState.AVAILABLE &&
            (root.arr("sources")?.isNotEmpty() == true || root.arr("streams")?.isNotEmpty() == true)
        ) {
            parsePlayInfoBundle(
                rawJson = rawJson,
                canonicalMediaId = canonicalMediaId,
                movieboxSubjectId = root.str("movieboxSubjectId"),
                seasonNumber = 0,
                episodeNumber = 0,
                baseUrl = baseUrl,
                resolvedVia = providerName.ifBlank { "Cloud Playback API" }
            )
        } else null

        return PlaybackAvailabilityResult(
            state = state,
            canonicalMediaId = canonicalMediaId,
            movieboxSubjectId = root.str("movieboxSubjectId"),
            providerName = providerName.ifBlank { bundle?.providerName.orEmpty() },
            releaseDateLabel = root.str("releaseDateLabel"),
            bestQualityLabel = root.str("bestQualityLabel")
                .ifBlank { qualities.firstOrNull().orEmpty() }
                .ifBlank { bundle?.bestQualityLabel.orEmpty() },
            availableQualities = qualities.ifEmpty { bundle?.playableSources?.map { it.qualityLabel }?.distinct().orEmpty() },
            availableLanguages = languages,
            audioLanguages = audioLangs.ifEmpty {
                bundle?.playableSources
                    ?.flatMap { src -> src.audioLanguages.ifEmpty { listOf(src.language) } }
                    ?.filter { it.isNotBlank() }
                    ?.distinct()
                    .orEmpty()
            },
            subtitleLanguages = subtitleLangs.ifEmpty { bundle?.subtitles?.map { it.label }?.distinct().orEmpty() },
            matchedTitle = root.str("matchedTitle"),
            message = root.str("message"),
            detailHint = root.str("detailHint"),
            bundle = bundle,
            seasons = seasons
        )
    }

    private fun parseLanguagesFromObject(
        container: JsonObject,
        subjectObj: JsonObject,
        resourceObj: JsonObject,
        defaultSubjectId: String
    ): List<PlaybackLanguageOption> {
        val result = mutableListOf<PlaybackLanguageOption>()
        // Check for new languages array format from AniWorld sidecar
        val langArr = firstArray(container, "languages", "availableLanguages", "dubs", "audioLanguages", "resources")
            ?: firstArray(subjectObj, "languages", "availableLanguages", "dubs", "audioLanguages", "resources")
            ?: firstArray(resourceObj, "languages", "availableLanguages", "dubs", "audioLanguages")

        langArr?.forEachIndexed { idx, elem ->
            when (elem) {
                is JsonPrimitive -> {
                    val text = elem.contentOrNull?.trim().orEmpty()
                    if (text.isNotBlank()) {
                        result.add(PlaybackLanguageOption(id = "lang_$idx", label = text, languageCode = text.take(2).lowercase(Locale.US), subjectId = defaultSubjectId))
                    }
                }
                is JsonObject -> {
                    val label = firstString(elem, "label", "lanName", "name", "language", "title")
                    if (label.isNotBlank()) {
                        val id = firstString(elem, "id").ifBlank { "lang_$idx" }
                        val subId = firstString(elem, "subjectId", "subject_id", "id").ifBlank { defaultSubjectId }
                        val code = firstString(elem, "languageCode", "lan", "lanCode", "code").ifBlank { label.take(2).lowercase(Locale.US) }
                        val isDub = elem.bool("isDub", false)
                        result.add(
                            PlaybackLanguageOption(
                                id = id,
                                label = label,
                                languageCode = code,
                                subjectId = subId,
                                isDub = isDub
                            )
                        )
                    }
                }
                else -> Unit
            }
        }
        return result.distinctBy { "${it.label.lowercase(Locale.US)}_${it.subjectId}" }
    }

    internal fun parseSeasonsFromJson(rawJson: String, baseUrl: String): List<SeasonGroup> {
        val elem = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        return when (elem) {
            is JsonObject -> parseSeasonsFromObject(elem.obj("data") ?: elem, baseUrl)
            is JsonArray -> parseEpisodesArrayIntoSeasons(elem, baseUrl)
            else -> emptyList()
        }
    }

    private fun parseSeasonsFromObject(obj: JsonObject, baseUrl: String): List<SeasonGroup> {
        val resourceObj = obj.obj("resource") ?: obj
        val seasonsArr = firstArray(resourceObj, "seasons", "seasonList")
        if (seasonsArr != null && seasonsArr.isNotEmpty()) {
            val groups = mutableListOf<SeasonGroup>()
            seasonsArr.forEachIndexed { idx, elem ->
                val sObj = elem as? JsonObject ?: return@forEachIndexed
                val seasonNum = firstInt(sObj, "se", "season", "seasonNumber", fallback = idx + 1).coerceAtLeast(1)
                val label = firstString(sObj, "title", "name", "label").ifBlank { "Season $seasonNum" }
                val epArr = firstArray(sObj, "episodes", "episodeList", "items")
                val episodes = if (epArr != null && epArr.isNotEmpty()) {
                    parseEpisodesList(epArr, seasonNum, baseUrl)
                } else {
                    val maxEp = firstInt(sObj, "maxEp", "episodeCount", "totalEpisodes", fallback = 0)
                    if (maxEp > 0) {
                        (1..maxEp).map { epNum ->
                            EpisodeItem(seasonNumber = seasonNum, episodeNumber = epNum, title = "Episode $epNum")
                        }
                    } else emptyList()
                }
                if (episodes.isNotEmpty()) {
                    groups.add(SeasonGroup(seasonNum, label, episodes))
                }
            }
            if (groups.isNotEmpty()) return groups.sortedBy { it.seasonNumber }
        }
        val flatEps = firstArray(resourceObj, "episodes", "episodeList")
        if (flatEps != null && flatEps.isNotEmpty()) {
            return parseEpisodesArrayIntoSeasons(flatEps, baseUrl)
        }
        return emptyList()
    }

    private fun parseEpisodesArrayIntoSeasons(arr: JsonArray, baseUrl: String): List<SeasonGroup> {
        val eps = parseEpisodesList(arr, defaultSeason = 1, baseUrl = baseUrl)
        return eps.groupBy { it.seasonNumber }
            .toSortedMap()
            .map { (se, list) ->
                SeasonGroup(seasonNumber = se, label = "Season $se", episodes = list.sortedBy { it.episodeNumber })
            }
    }

    private fun parseEpisodesList(arr: JsonArray, defaultSeason: Int, baseUrl: String): List<EpisodeItem> {
        val result = mutableListOf<EpisodeItem>()
        arr.forEachIndexed { idx, elem ->
            val obj = elem as? JsonObject ?: return@forEachIndexed
            val se = firstInt(obj, "season", "se", "seasonNumber", fallback = defaultSeason).coerceAtLeast(1)
            val ep = firstInt(obj, "episode", "ep", "episodeNumber", fallback = idx + 1).coerceAtLeast(1)
            val title = firstString(obj, "title", "name", "episodeTitle").ifBlank { "Episode $ep" }
            val overview = firstString(obj, "overview", "description", "synopsis")
            val thumb = resolveAbsoluteUrl(firstString(obj, "thumbnail", "thumbnailUrl", "cover", "stillUrl", "image"), baseUrl)
            val durRaw = firstInt(obj, "duration", "durationMinutes", "runtime", fallback = 0)
            val durMin = if (durRaw > 300) durRaw / 60 else durRaw
            result.add(
                EpisodeItem(
                    seasonNumber = se,
                    episodeNumber = ep,
                    title = title,
                    overview = overview,
                    thumbnailUrl = thumb,
                    durationMinutes = durMin,
                    airDate = firstString(obj, "airDate", "releaseDate"),
                    episodeId = firstString(obj, "id", "episodeId")
                )
            )
        }
        return result
    }

    private fun parseMediaItem(obj: JsonObject, baseUrl: String): MediaItem? {
        val nested = obj.obj("subject") ?: obj
        val id = firstString(nested, "subjectId", "subject_id", "id", "mediaId")
        val title = firstString(nested, "title", "name", "subjectTitle")
        if (id.isBlank() || title.isBlank()) return null

        val coverObj = nested.obj("cover")
        val posterRaw = firstString(nested, "poster", "posterUrl", "coverUrl", "image", "img")
            .ifBlank { coverObj?.let { firstString(it, "url", "src") }.orEmpty() }
        val backdropRaw = firstString(nested, "backdrop", "backdropUrl", "bannerUrl", "stillUrl")
            .ifBlank { posterRaw }

        val typeInt = nested.int("subjectType", -1)
        val typeRaw = firstString(nested, "mediaType", "media_type", "type", "category")
        val mediaType = when {
            typeInt == 2 -> MediaType.SERIES
            typeInt == 1 -> MediaType.MOVIE
            else -> MediaType.fromRaw(typeRaw)
        }

        val releaseDate = firstString(nested, "releaseDate", "release_date")
        val yearRaw = firstString(nested, "year", "releaseYear").ifBlank { releaseDate }
        val year = Regex("(19|20)\\d{2}").find(yearRaw)?.value ?: yearRaw.take(4)

        val rating = nested.dbl("imdbRatingValue", 0.0)
            .takeIf { it > 0.0 }
            ?: nested.dbl("rating", 0.0).takeIf { it > 0.0 }
            ?: nested.dbl("score", 0.0)

        return MediaItem(
            subjectId = id,
            title = title,
            originalTitle = firstString(nested, "originalTitle", "original_title"),
            posterUrl = resolveAbsoluteUrl(posterRaw, baseUrl),
            backdropUrl = resolveAbsoluteUrl(backdropRaw, baseUrl),
            mediaType = mediaType,
            releaseYear = year,
            releaseDate = releaseDate,
            rating = rating.coerceIn(0.0, 10.0),
            primaryProvider = ProviderId.MOVIEBOX,
            externalIds = com.example.data.model.ExternalIdSet(movieboxId = id)
        )
    }

    private fun parseJsonObject(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun parseHeadersMap(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        for ((k, v) in obj) {
            val text = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (text.isNotBlank()) map[k] = text
        }
        return map
    }

    private fun firstArray(obj: JsonObject, vararg keys: String): JsonArray? {
        for (k in keys) {
            val arr = obj.arr(k)
            if (arr != null && arr.isNotEmpty()) return arr
        }
        return null
    }

    private fun firstString(obj: JsonObject, vararg keys: String): String {
        for (k in keys) {
            val raw = obj.str(k)
            if (raw.isNotBlank() && !raw.equals("null", ignoreCase = true)) return raw
        }
        return ""
    }

    private fun firstInt(obj: JsonObject, vararg keys: String, fallback: Int): Int {
        for (k in keys) {
            val elem: JsonElement = obj[k] ?: continue
            val parsed = runCatching { elem.jsonPrimitive.contentOrNull?.toIntOrNull() }.getOrNull()
            if (parsed != null) return parsed
        }
        return fallback
    }

    private fun parseAvailabilityState(raw: String): PlaybackAvailabilityState? =
        PlaybackAvailabilityState.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

    private fun resolveAbsoluteUrl(raw: String, baseUrl: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") && baseUrl.isNotBlank() -> "${baseUrl.trimEnd('/')}$trimmed"
            baseUrl.isNotBlank() -> "${baseUrl.trimEnd('/')}/$trimmed"
            else -> trimmed
        }
    }

    private fun normalizeQualityLabel(raw: String): String {
        val clean = raw.trim()
        return when {
            clean.contains("2160") || clean.equals("4K", ignoreCase = true) -> "4K"
            clean.contains("1080") -> "1080p"
            clean.contains("720") -> "720p"
            clean.contains("480") -> "480p"
            clean.contains("360") -> "360p"
            else -> clean.ifBlank { "Auto" }
        }
    }

    /**
     * Backend sources already send `audioKind`; older/other provider payloads
     * only carry a label such as "English Dub" or "Dual Audio (Dub + Sub)".
     * Normalising here lets the player pick and label audio reliably.
     */
    private fun normalizeAudioKind(raw: String): String {
        val text = raw.trim().lowercase(Locale.US)
        return when {
            text.isBlank() -> ""
            text.contains("dual") || Regex("\\bmulti\\b").containsMatchIn(text) -> "multi"
            text.contains("dub") -> "dub"
            text.contains("sub") -> "sub"
            else -> ""
        }
    }

    private fun extractHeightFromLabel(raw: String): Int = when {
        raw.contains("2160") || raw.contains("4K", ignoreCase = true) -> 2160
        raw.contains("1080") -> 1080
        raw.contains("720") -> 720
        raw.contains("480") -> 480
        raw.contains("360") -> 360
        else -> Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun qualityRank(label: String): Int = when {
        label.contains("4K", ignoreCase = true) || label.contains("2160") -> 2160
        label.contains("1080") -> 1080
        label.contains("720") -> 720
        label.contains("480") -> 480
        label.contains("360") -> 360
        else -> 500
    }
}

class PlaybackHttpException(val code: Int, message: String) : IOException(message)

private fun JsonObject.bool(key: String, default: Boolean = false): Boolean {
    val raw = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase(Locale.US) ?: return default
    return when (raw) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> default
    }
}

private fun JsonObject.int(key: String, default: Int = 0): Int {
    val raw = (this[key] as? JsonPrimitive)?.contentOrNull?.trim() ?: return default
    return raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt() ?: default
}

private fun JsonObject.dbl(key: String, default: Double = 0.0): Double {
    val raw = (this[key] as? JsonPrimitive)?.contentOrNull?.trim() ?: return default
    return raw.toDoubleOrNull() ?: default
}
