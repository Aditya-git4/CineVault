package com.example.data.provider

import com.example.data.model.CatalogueCategory
import com.example.data.model.CreditItem
import com.example.data.model.DiscoverFilter
import com.example.data.model.EpisodeItem
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaDetail
import com.example.data.model.MediaImageItem
import com.example.data.model.MediaItem
import com.example.data.model.MediaShelf
import com.example.data.model.MediaType
import com.example.data.model.PagedMediaResult
import com.example.data.model.PersonalMediaItem
import com.example.data.model.PersonalMediaLibrary
import com.example.data.model.ProviderId
import com.example.data.model.SeasonGroup
import com.example.data.model.SourceRatings
import com.example.data.model.SubtitleTrack
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackBundle
import com.example.data.playback.PlaybackSource
import com.example.data.playback.StreamFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Pure-JVM-testable client for CineVault's AWS EC2 Cloud Backend Catalogue & Personal Media APIs.
 *
 * Why this exists:
 * - TMDB API credentials stay strictly server-side on EC2 (never baked into release APKs).
 * - Movies, TV Series, K/J/C-Drama, Bollywood, Documentaries, and Anime all load reliably
 *   on physical phones through `/api/catalogue/...` with automatic primary -> secondary failover.
 * - Authenticated user-owned MP4/HLS/DASH streams and optional Jellyfin personal library items
 *   are managed strictly via `/api/personal-media/...` with Firebase Bearer token verification.
 */
class BackendCatalogueClient(
    private val okHttpClient: OkHttpClient
) {
    private data class RawResponse(val code: Int, val body: String)

    // --- Public Unified Catalogue API ---

    suspend fun fetchHomeFeed(
        workerUrls: List<String>,
        category: CatalogueCategory
    ): Result<Pair<MediaItem?, List<MediaShelf>>> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            val resp = executeGetWithFailover(
                workerUrls = workerUrls,
                path = "/api/catalogue/home",
                queryParams = mapOf("category" to category.wireValue)
            )
            parseHomeFeedResponse(resp.body)
        }
    }

    suspend fun search(
        workerUrls: List<String>,
        query: String,
        filter: DiscoverFilter,
        page: Int = 1
    ): Result<PagedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            val params = buildMap {
                if (query.isNotBlank()) put("q", query.trim())
                filter.mediaType?.let { put("type", it.wireValue) }
                if (filter.category != CatalogueCategory.ALL) put("category", filter.category.wireValue)
                if (filter.genre.isNotBlank()) put("genre", filter.genre.trim())
                filter.releaseYear?.let { put("year", it.toString()) }
                if (filter.language.isNotBlank()) put("language", filter.language.trim())
                put("page", page.coerceAtLeast(1).toString())
            }
            val resp = executeGetWithFailover(
                workerUrls = workerUrls,
                path = "/api/catalogue/search",
                queryParams = params
            )
            parsePagedResponse(resp.body, page)
        }
    }

    suspend fun fetchDetail(
        workerUrls: List<String>,
        item: MediaItem
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            val id = item.subjectId.trim()
            val path = when {
                id.startsWith("anilist_") || item.externalIds.anilistId.isNotBlank() -> {
                    val aniId = item.externalIds.anilistId.ifBlank { id.removePrefix("anilist_anime_") }
                    "/api/catalogue/anime/$aniId"
                }
                id.startsWith("tmdb_series_") ||
                    id.startsWith("tmdb_anime_") ||
                    (item.externalIds.tmdbId.isNotBlank() && item.mediaType == MediaType.SERIES) -> {
                    val tmdbId = item.externalIds.tmdbId.ifBlank {
                        id.removePrefix("tmdb_series_").removePrefix("tmdb_anime_")
                    }
                    "/api/catalogue/tv/$tmdbId"
                }
                id.startsWith("tmdb_movie_") || item.externalIds.tmdbId.isNotBlank() -> {
                    val tmdbId = item.externalIds.tmdbId.ifBlank { id.removePrefix("tmdb_movie_") }
                    "/api/catalogue/movies/$tmdbId"
                }
                else -> throw IllegalArgumentException("Unsupported backend detail ID: $id")
            }
            val resp = executeGetWithFailover(workerUrls, path)
            parseDetailResponse(resp.body)
        }
    }

    suspend fun fetchTvSeasonEpisodes(
        workerUrls: List<String>,
        tmdbId: String,
        seasonNumber: Int
    ): Result<SeasonGroup> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            val cleanId = tmdbId.removePrefix("tmdb_series_").removePrefix("tmdb_anime_").trim()
            require(cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) { "Invalid TMDB TV ID: $tmdbId" }
            val safeSeason = seasonNumber.coerceIn(1, 999)
            val resp = executeGetWithFailover(workerUrls, "/api/catalogue/tv/$cleanId/season/$safeSeason")
            parseSeasonGroup(parseJsonObject(resp.body))
        }
    }

    // --- Authenticated Personal Media API ---

    suspend fun listPersonalMedia(
        workerUrls: List<String>,
        firebaseIdToken: String
    ): Result<PersonalMediaLibrary> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            require(firebaseIdToken.isNotBlank()) { "Sign in with Google to access Personal Media." }
            val resp = executeGetWithFailover(
                workerUrls = workerUrls,
                path = "/api/personal-media/items",
                bearerToken = firebaseIdToken
            )
            parsePersonalMediaLibrary(resp.body)
        }
    }

    suspend fun addPersonalMedia(
        workerUrls: List<String>,
        firebaseIdToken: String,
        title: String,
        mediaType: MediaType,
        streamUrl: String,
        subtitleUrl: String = "",
        posterUrl: String = "",
        notes: String = ""
    ): Result<PersonalMediaItem> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            require(firebaseIdToken.isNotBlank()) { "Sign in with Google to add Personal Media." }
            val payload = buildJsonObject {
                put("title", title.trim())
                put("mediaType", mediaType.wireValue)
                put("streamUrl", streamUrl.trim())
                if (subtitleUrl.isNotBlank()) put("subtitleUrl", subtitleUrl.trim())
                if (posterUrl.isNotBlank()) put("posterUrl", posterUrl.trim())
                if (notes.isNotBlank()) put("notes", notes.trim())
            }.toString()

            val resp = executeMutateWithFailover(
                workerUrls = workerUrls,
                method = "POST",
                path = "/api/personal-media/items",
                bearerToken = firebaseIdToken,
                jsonBody = payload
            )
            val root = parseJsonObject(resp.body)
            val itemObj = root.obj("item")
                ?: throw IOException(root.str("error").ifBlank { "Backend did not return created personal media item." })
            parsePersonalMediaItem(itemObj)
        }
    }

    suspend fun deletePersonalMedia(
        workerUrls: List<String>,
        firebaseIdToken: String,
        itemId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(workerUrls.isNotEmpty()) { "No Cloud Backend URL configured." }
            require(firebaseIdToken.isNotBlank()) { "Sign in with Google to delete Personal Media." }
            executeMutateWithFailover(
                workerUrls = workerUrls,
                method = "DELETE",
                path = "/api/personal-media/items/${itemId.trim()}",
                bearerToken = firebaseIdToken,
                jsonBody = null
            )
            Unit
        }
    }

    suspend fun resolvePersonalMediaSources(
        workerUrls: List<String>,
        firebaseIdToken: String?,
        itemId: String
    ): MovieBoxPlaybackProvider.StreamResolutionOutcome = withContext(Dispatchers.IO) {
        if (workerUrls.isEmpty()) {
            return@withContext MovieBoxPlaybackProvider.StreamResolutionOutcome(
                state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                message = "No Cloud Backend configured.",
                detailHint = "Set your Cloud Playback API URL in the Server tab."
            )
        }
        if (firebaseIdToken.isNullOrBlank()) {
            return@withContext MovieBoxPlaybackProvider.StreamResolutionOutcome(
                state = PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                message = "Sign in with Google to stream Personal Media.",
                detailHint = "Personal media endpoints require a verified Firebase ID token."
            )
        }

        var lastError = ""
        for (base in workerUrls) {
            try {
                val url = "${base.trimEnd('/')}/api/personal-media/sources/${itemId.trim()}"
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $firebaseIdToken")
                    .get()
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 401 || resp.code == 403) {
                        return@withContext MovieBoxPlaybackProvider.StreamResolutionOutcome(
                            state = PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                            message = "Authentication required for Personal Media.",
                            detailHint = "Your Firebase session token was rejected (HTTP ${resp.code})."
                        )
                    }
                    if (resp.code in 200..299 && raw.isNotBlank()) {
                        return@withContext parsePersonalSourceOutcome(raw, itemId)
                    }
                    val parsedErr = runCatching { parseJsonObject(raw).str("message").ifBlank { parseJsonObject(raw).str("error") } }
                        .getOrDefault("")
                    if (resp.code == 404) {
                        return@withContext MovieBoxPlaybackProvider.StreamResolutionOutcome(
                            state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                            message = parsedErr.ifBlank { "Personal media item not found." }
                        )
                    }
                    lastError = parsedErr.ifBlank { "Backend returned HTTP ${resp.code}" }
                }
            } catch (e: Exception) {
                lastError = e.localizedMessage ?: "Network error"
            }
        }
        MovieBoxPlaybackProvider.StreamResolutionOutcome(
            state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
            message = "Could not load Personal Media stream.",
            detailHint = lastError
        )
    }

    // --- HTTP Execution with Failover ---

    private fun executeGetWithFailover(
        workerUrls: List<String>,
        path: String,
        queryParams: Map<String, String> = emptyMap(),
        bearerToken: String? = null
    ): RawResponse {
        var lastError: Throwable? = null
        for (base in workerUrls) {
            try {
                val urlBuilder = "${base.trimEnd('/')}$path".toHttpUrl().newBuilder()
                queryParams.forEach { (k, v) ->
                    if (v.isNotBlank()) urlBuilder.addQueryParameter(k, v)
                }
                val reqBuilder = Request.Builder()
                    .url(urlBuilder.build())
                    .header("Accept", "application/json")
                    .get()
                if (!bearerToken.isNullOrBlank()) {
                    reqBuilder.header("Authorization", "Bearer $bearerToken")
                }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code in 200..299) {
                        return RawResponse(resp.code, body)
                    }
                    val errMsg = runCatching { parseJsonObject(body).str("error") }.getOrDefault("")
                    if (resp.code == 401 || resp.code == 403) {
                        throw BackendAuthException(resp.code, errMsg.ifBlank { "Authentication required (HTTP ${resp.code})." })
                    }
                    if (resp.code in 400..499) {
                        throw IOException(errMsg.ifBlank { "Backend request failed (HTTP ${resp.code})." })
                    }
                    lastError = IOException(errMsg.ifBlank { "Backend returned HTTP ${resp.code}." })
                }
            } catch (authEx: BackendAuthException) {
                throw authEx
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("All configured Cloud Backends failed for $path")
    }

    private fun executeMutateWithFailover(
        workerUrls: List<String>,
        method: String,
        path: String,
        bearerToken: String,
        jsonBody: String?
    ): RawResponse {
        var lastError: Throwable? = null
        for (base in workerUrls) {
            try {
                val url = "${base.trimEnd('/')}$path"
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $bearerToken")
                if (method == "POST") {
                    reqBuilder.post((jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
                } else if (method == "DELETE") {
                    reqBuilder.delete()
                }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code in 200..299) {
                        return RawResponse(resp.code, body)
                    }
                    val errMsg = runCatching { parseJsonObject(body).str("error") }.getOrDefault("")
                    if (resp.code == 401 || resp.code == 403) {
                        throw BackendAuthException(resp.code, errMsg.ifBlank { "Authentication required (HTTP ${resp.code})." })
                    }
                    if (resp.code in 400..499) {
                        throw IOException(errMsg.ifBlank { "Request rejected (HTTP ${resp.code})." })
                    }
                    lastError = IOException(errMsg.ifBlank { "Backend returned HTTP ${resp.code}." })
                }
            } catch (authEx: BackendAuthException) {
                throw authEx
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("All configured Cloud Backends failed for $method $path")
    }

    // --- Pure-JVM Parsers ---

    internal fun parseHomeFeedResponse(rawJson: String): Pair<MediaItem?, List<MediaShelf>> {
        val root = parseJsonObject(rawJson)
        val shelvesArr = root.arr("shelves") ?: JsonArray(emptyList())
        val shelves = buildList {
            for (i in shelvesArr.indices) {
                val s = shelvesArr.objAt(i) ?: continue
                val itemsArr = s.arr("items") ?: continue
                val items = buildList {
                    for (j in itemsArr.indices) {
                        itemsArr.objAt(j)?.let { parseMediaItem(it) }?.let { add(it) }
                    }
                }
                if (items.isNotEmpty()) {
                    add(
                        MediaShelf(
                            id = s.str("id").ifBlank { "shelf_$i" },
                            title = s.str("title").ifBlank { "Discover" },
                            subtitle = s.str("subtitle"),
                            sourceBadge = s.str("sourceBadge"),
                            items = items
                        )
                    )
                }
            }
        }
        val hero = root.obj("hero")?.let { parseMediaItem(it) }
            ?: shelves.firstOrNull()?.items?.firstOrNull()
        return hero to shelves
    }

    internal fun parsePagedResponse(rawJson: String, fallbackPage: Int): PagedMediaResult {
        val root = parseJsonObject(rawJson)
        val itemsArr = root.arr("items") ?: JsonArray(emptyList())
        val items = buildList {
            for (i in itemsArr.indices) {
                itemsArr.objAt(i)?.let { parseMediaItem(it) }?.let { add(it) }
            }
        }
        return PagedMediaResult(
            items = items,
            page = root.intVal("page", fallbackPage),
            hasNextPage = root.boolVal("hasNextPage", false),
            totalPages = root.intVal("totalPages", fallbackPage).coerceAtLeast(fallbackPage),
            sourceLabel = root.str("sourceLabel"),
            duplicatesSuppressed = root.intVal("duplicatesSuppressed", 0)
        )
    }

    internal fun parseDetailResponse(rawJson: String): MediaDetail {
        val root = parseJsonObject(rawJson)
        val itemObj = root.obj("item") ?: throw IOException("Backend detail response missing item object.")
        val item = parseMediaItem(itemObj) ?: throw IOException("Invalid item payload in detail response.")

        val cast = root.arr("cast")?.let { arr ->
            (0 until arr.size).mapNotNull { arr.strAt(it).takeIf(String::isNotBlank) }
        }.orEmpty()

        val credits = root.arr("credits")?.let { arr ->
            (0 until arr.size).mapNotNull { idx ->
                val c = arr.objAt(idx) ?: return@mapNotNull null
                val name = c.str("name").trim()
                if (name.isBlank()) return@mapNotNull null
                CreditItem(
                    name = name,
                    role = c.str("role", "CAST"),
                    characterOrJob = c.str("characterOrJob"),
                    profileUrl = c.str("profileUrl"),
                    provider = ProviderId.fromRaw(c.str("provider", "TMDB"))
                )
            }
        }.orEmpty()

        val images = root.arr("images")?.let { arr ->
            (0 until arr.size).mapNotNull { idx ->
                val img = arr.objAt(idx) ?: return@mapNotNull null
                val url = img.str("url").trim()
                if (url.isBlank()) return@mapNotNull null
                MediaImageItem(
                    imageType = img.str("imageType", "POSTER"),
                    url = url,
                    provider = ProviderId.fromRaw(img.str("provider", "TMDB")),
                    aspectRatio = img.doubleVal("aspectRatio", 0.67)
                )
            }
        }.orEmpty()

        val seasons = root.arr("seasons")?.let { arr ->
            (0 until arr.size).mapNotNull { idx -> arr.objAt(idx)?.let { parseSeasonGroup(it) } }
        }.orEmpty()

        val related = root.arr("related")?.let { arr ->
            (0 until arr.size).mapNotNull { idx -> arr.objAt(idx)?.let { parseMediaItem(it) } }
        }.orEmpty()

        val relatedSeasons = root.arr("relatedSeasons")?.let { arr ->
            (0 until arr.size).mapNotNull { idx -> arr.objAt(idx)?.let { parseMediaItem(it) } }
        }.orEmpty()

        val studios = root.arr("studios")?.let { arr ->
            (0 until arr.size).mapNotNull { arr.strAt(it).takeIf(String::isNotBlank) }
        }.orEmpty().ifEmpty { item.studios }

        val ratingsObj = root.obj("sourceRatings")
        val sourceRatings = if (ratingsObj != null) {
            SourceRatings(
                tmdb = ratingsObj.doubleVal("tmdb", item.sourceRatings.tmdb),
                anilist = ratingsObj.doubleVal("anilist", item.sourceRatings.anilist),
                moviebox = ratingsObj.doubleVal("moviebox", item.sourceRatings.moviebox)
            )
        } else {
            item.sourceRatings
        }

        val extObj = root.obj("externalIds")
        val externalIds = if (extObj != null) {
            parseExternalIds(extObj)
        } else {
            item.externalIds
        }

        return MediaDetail(
            item = item.copy(externalIds = externalIds, sourceRatings = sourceRatings),
            durationLabel = root.str("durationLabel"),
            country = root.str("country").ifBlank { item.country },
            cast = cast,
            credits = credits,
            images = images,
            seasons = seasons,
            related = related,
            relatedSeasons = relatedSeasons,
            studios = studios,
            status = root.str("status").ifBlank { item.status },
            originalTitle = root.str("originalTitle").ifBlank { item.originalTitle },
            originalLanguage = root.str("originalLanguage").ifBlank { item.originalLanguage },
            sourceRatings = sourceRatings,
            externalIds = externalIds,
            trailerUrl = root.str("trailerUrl"),
            trailerTitle = root.str("trailerTitle"),
            audioAvailabilityHint = root.str("audioAvailabilityHint")
        )
    }

    internal fun parseSeasonGroup(obj: JsonObject): SeasonGroup {
        val seNum = obj.intVal("seasonNumber", 1)
        val epsArr = obj.arr("episodes") ?: JsonArray(emptyList())
        val episodes = buildList {
            for (i in epsArr.indices) {
                val e = epsArr.objAt(i) ?: continue
                add(
                    EpisodeItem(
                        seasonNumber = e.intVal("seasonNumber", seNum),
                        episodeNumber = e.intVal("episodeNumber", i + 1),
                        title = e.str("title").ifBlank { "Episode ${i + 1}" },
                        overview = e.str("overview"),
                        thumbnailUrl = e.str("thumbnailUrl"),
                        durationMinutes = e.intVal("durationMinutes", 0).coerceAtLeast(0),
                        airDate = e.str("airDate"),
                        episodeId = e.str("episodeId")
                    )
                )
            }
        }
        return SeasonGroup(
            seasonNumber = seNum,
            label = obj.str("label").ifBlank { "Season $seNum" },
            episodes = episodes,
            overview = obj.str("overview"),
            posterUrl = obj.str("posterUrl"),
            airDate = obj.str("airDate")
        )
    }

    internal fun parsePersonalMediaLibrary(rawJson: String): PersonalMediaLibrary {
        val root = parseJsonObject(rawJson)
        val itemsArr = root.arr("items") ?: JsonArray(emptyList())
        val items = buildList {
            for (i in itemsArr.indices) {
                itemsArr.objAt(i)?.let { add(parsePersonalMediaItem(it)) }
            }
        }
        return PersonalMediaLibrary(
            items = items,
            jellyfinConfigured = root.boolVal("jellyfinConfigured", false)
        )
    }

    internal fun parsePersonalSourceOutcome(
        rawJson: String,
        itemId: String
    ): MovieBoxPlaybackProvider.StreamResolutionOutcome {
        val root = parseJsonObject(rawJson)
        val statusStr = root.str("status").uppercase()
        if (statusStr != "AVAILABLE") {
            return MovieBoxPlaybackProvider.StreamResolutionOutcome(
                state = PlaybackAvailabilityState.NO_STREAM_FOUND,
                message = root.str("message").ifBlank { "Personal media stream is unavailable." }
            )
        }
        val sourcesArr = root.arr("sources") ?: root.arr("streams") ?: JsonArray(emptyList())
        val subtitlesArr = root.arr("subtitles") ?: JsonArray(emptyList())

        val subtitles = buildList {
            for (i in subtitlesArr.indices) {
                val sub = subtitlesArr.objAt(i) ?: continue
                val url = sub.str("url").trim()
                if (url.isBlank()) continue
                add(
                    SubtitleTrack(
                        id = sub.str("id").ifBlank { "sub_$i" },
                        language = sub.str("language", "en"),
                        label = sub.str("label", "Subtitles"),
                        url = url,
                        mimeType = sub.str("mimeType", "text/vtt")
                    )
                )
            }
        }

        val sources = buildList {
            for (i in sourcesArr.indices) {
                val src = sourcesArr.objAt(i) ?: continue
                val uri = src.str("uri").ifBlank { src.str("url") }.trim()
                if (uri.isBlank()) continue
                val headersObj = src.obj("headers")
                val headers = buildMap {
                    headersObj?.forEach { (k, _) ->
                        val v = headersObj.str(k)
                        if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                    }
                }
                val fmt = StreamFormat.detect(uri, src.str("format"), src.str("mimeType"))
                add(
                    PlaybackSource(
                        url = uri,
                        qualityLabel = src.str("quality").ifBlank { "Direct" },
                        heightPx = src.intVal("heightPx", 0),
                        format = fmt,
                        language = src.str("audioLanguage", "Original"),
                        headers = headers,
                        streamId = src.str("streamId", itemId),
                        providerName = src.str("provider", root.str("provider", "Personal Media"))
                    )
                )
            }
        }

        val playable = sources.filter { it.isPlayableByMedia3 }
        if (playable.isEmpty()) {
            return MovieBoxPlaybackProvider.StreamResolutionOutcome(
                state = PlaybackAvailabilityState.UNSUPPORTED_FORMAT,
                message = "No Media3-compatible stream found for this personal media item."
            )
        }
        return MovieBoxPlaybackProvider.StreamResolutionOutcome(
            state = PlaybackAvailabilityState.AVAILABLE,
            bundle = PlaybackBundle(
                canonicalMediaId = itemId,
                movieboxSubjectId = "",
                sources = playable,
                subtitles = subtitles,
                resolvedVia = root.str("provider", "Personal Media"),
                providerName = root.str("provider", "Personal Media")
            )
        )
    }

    private fun parsePersonalMediaItem(obj: JsonObject): PersonalMediaItem {
        val headersObj = obj.obj("headers")
        val headers = buildMap {
            headersObj?.forEach { (k, _) ->
                val v = headersObj.str(k)
                if (k.isNotBlank() && v.isNotBlank()) put(k, v)
            }
        }
        return PersonalMediaItem(
            id = obj.str("id"),
            sourceKind = obj.str("sourceKind", "USER_URL"),
            title = obj.str("title", "Untitled"),
            mediaType = MediaType.fromRaw(obj.str("mediaType", "MOVIE")),
            streamUrl = obj.str("streamUrl"),
            subtitleUrl = obj.str("subtitleUrl"),
            subtitleLabel = obj.str("subtitleLabel"),
            posterUrl = obj.str("posterUrl"),
            format = obj.str("format", "AUTO"),
            notes = obj.str("notes"),
            headers = headers
        )
    }

    private fun parseMediaItem(obj: JsonObject): MediaItem? {
        val subjectId = obj.str("subjectId").trim()
        val title = obj.str("title").trim()
        if (subjectId.isBlank() || title.isBlank()) return null

        val genres = obj.arr("genres")?.let { arr ->
            (0 until arr.size).mapNotNull { arr.strAt(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val studios = obj.arr("studios")?.let { arr ->
            (0 until arr.size).mapNotNull { arr.strAt(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val alts = obj.arr("alternateTitles")?.let { arr ->
            (0 until arr.size).mapNotNull { arr.strAt(it).takeIf(String::isNotBlank) }
        }.orEmpty()

        val ratingsObj = obj.obj("sourceRatings")
        val sourceRatings = if (ratingsObj != null) {
            SourceRatings(
                tmdb = ratingsObj.doubleVal("tmdb", 0.0),
                anilist = ratingsObj.doubleVal("anilist", 0.0),
                moviebox = ratingsObj.doubleVal("moviebox", 0.0)
            )
        } else {
            SourceRatings()
        }
        val externalIds = obj.obj("externalIds")?.let { parseExternalIds(it) } ?: ExternalIdSet()

        return MediaItem(
            subjectId = subjectId,
            title = title,
            posterUrl = obj.str("posterUrl"),
            backdropUrl = obj.str("backdropUrl"),
            mediaType = MediaType.fromRaw(obj.str("mediaType", "MOVIE")),
            releaseYear = obj.str("releaseYear"),
            rating = obj.doubleVal("rating", 0.0).coerceIn(0.0, 10.0),
            genres = genres,
            description = obj.str("description"),
            qualityBadge = obj.str("qualityBadge"),
            originalTitle = obj.str("originalTitle"),
            releaseDate = obj.str("releaseDate"),
            originalLanguage = obj.str("originalLanguage"),
            country = obj.str("country"),
            runtimeMinutes = obj.intVal("runtimeMinutes", 0).coerceAtLeast(0),
            status = obj.str("status"),
            studios = studios,
            alternateTitles = alts,
            popularity = obj.doubleVal("popularity", 0.0).coerceAtLeast(0.0),
            category = CatalogueCategory.fromRaw(obj.str("category", "ALL")),
            primaryProvider = ProviderId.fromRaw(obj.str("primaryProvider", "TMDB")),
            externalIds = externalIds,
            sourceRatings = sourceRatings
        )
    }

    private fun parseExternalIds(obj: JsonObject): ExternalIdSet = ExternalIdSet(
        imdbId = obj.str("imdbId"),
        tmdbId = obj.str("tmdbId"),
        anilistId = obj.str("anilistId"),
        malId = obj.str("malId"),
        movieboxId = obj.str("movieboxId"),
        mxplayerId = obj.str("mxplayerId"),
        hianimeId = obj.str("hianimeId")
    )

    class BackendAuthException(val httpCode: Int, message: String) : IOException(message)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
