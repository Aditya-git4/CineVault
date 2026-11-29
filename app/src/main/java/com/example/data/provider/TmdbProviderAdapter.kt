package com.example.data.provider

import com.example.BuildConfig
import com.example.data.model.CatalogueCategory
import com.example.data.model.CreditItem
import com.example.data.model.DiscoverFilter
import com.example.data.model.EpisodeItem
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaDetail
import com.example.data.model.MediaImageItem
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.PagedMediaResult
import com.example.data.model.ProviderCapability
import com.example.data.model.ProviderId
import com.example.data.model.SeasonGroup
import com.example.data.model.SourceRatings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

class TmdbProviderAdapter(
    private val okHttpClient: OkHttpClient,
    private val apiKeyProvider: () -> String = { BuildConfig.TMDB_API_KEY },
    private val readTokenProvider: () -> String = { BuildConfig.TMDB_READ_TOKEN },
    private val baseUrl: String = TMDB_BASE_URL,
    private val rateLimiter: ProviderRateLimiter = ProviderRateLimiter(minIntervalMs = 260L)
) : MetadataProvider {

    override val id: ProviderId = ProviderId.TMDB

    private sealed interface TmdbAuth {
        data class Bearer(val token: String) : TmdbAuth
        data class ApiKey(val key: String) : TmdbAuth
    }

    private fun isPlaceholder(value: String): Boolean {
        val clean = value.trim()
        return clean.isBlank() ||
            clean.equals("YOUR_TMDB_API_KEY", ignoreCase = true) ||
            clean.equals("YOUR_TMDB_READ_TOKEN", ignoreCase = true)
    }

    private fun looksLikeJwt(value: String): Boolean =
        value.startsWith("eyJ") && value.count { it == '.' } >= 2

    private fun resolvedAuth(): TmdbAuth? {
        val token = readTokenProvider().trim()
        if (!isPlaceholder(token)) {
            return TmdbAuth.Bearer(token.removePrefix("Bearer ").trim())
        }
        val key = apiKeyProvider().trim()
        if (!isPlaceholder(key)) {
            return if (looksLikeJwt(key)) {
                TmdbAuth.Bearer(key)
            } else {
                TmdbAuth.ApiKey(key)
            }
        }
        return null
    }

    override val capability: ProviderCapability
        get() {
            val auth = resolvedAuth()
            val ready = auth != null
            return ProviderCapability(
                provider = ProviderId.TMDB,
                configured = ready,
                supportsMovies = true,
                supportsSeries = true,
                supportsAnime = true,
                supportsStreaming = false,
                statusDetail = when (auth) {
                    is TmdbAuth.Bearer -> "Connected via TMDB Read Access Token (Bearer)"
                    is TmdbAuth.ApiKey -> "Connected via TMDB v3 API Key"
                    null -> "Add TMDB_READ_TOKEN (or TMDB_API_KEY) in the AI Studio Secrets panel to enable Hollywood, Bollywood, K/J/C-Dramas & TV metadata"
                }
            )
        }

    override suspend fun discover(
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val auth = requireConfiguredAuth()
            val safePage = page.coerceAtLeast(1)
            val (endpoint, mediaType, extraParams) = buildDiscoverRequestSpec(filter)
            val urlBuilder = "$baseUrl$endpoint".toHttpUrl().newBuilder()
                .addQueryParameter("language", "en-US")
                .addQueryParameter("include_adult", "false")
                .addQueryParameter("page", safePage.toString())

            if (auth is TmdbAuth.ApiKey) {
                urlBuilder.addQueryParameter("api_key", auth.key)
            }
            extraParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            val body = executeGet(urlBuilder.build().toString(), auth)
            parsePagedListResponse(body, safePage, mediaType, filter.category)
        }
    }

    override suspend fun search(
        query: String,
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val auth = requireConfiguredAuth()
            val trimmed = query.trim()
            require(trimmed.isNotBlank()) { "Search query cannot be empty." }
            val safePage = page.coerceAtLeast(1)
            val endpoint = when (filter.mediaType) {
                MediaType.MOVIE -> "/search/movie"
                MediaType.SERIES -> "/search/tv"
                else -> "/search/multi"
            }
            val urlBuilder = "$baseUrl$endpoint".toHttpUrl().newBuilder()
                .addQueryParameter("language", "en-US")
                .addQueryParameter("include_adult", "false")
                .addQueryParameter("query", trimmed)
                .addQueryParameter("page", safePage.toString())

            if (auth is TmdbAuth.ApiKey) {
                urlBuilder.addQueryParameter("api_key", auth.key)
            }
            if (filter.releaseYear != null && filter.releaseYear in 1888..2100) {
                if (filter.mediaType == MediaType.MOVIE) {
                    urlBuilder.addQueryParameter("primary_release_year", filter.releaseYear.toString())
                } else if (filter.mediaType == MediaType.SERIES) {
                    urlBuilder.addQueryParameter("first_air_date_year", filter.releaseYear.toString())
                }
            }

            val body = executeGet(urlBuilder.build().toString(), auth)
            parsePagedListResponse(body, safePage, filter.mediaType, filter.category)
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        mediaTypeHint: MediaType?
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val auth = requireConfiguredAuth()
            val (parsedType, numericId) = parseExternalId(externalId, mediaTypeHint)
            val isTv = parsedType == MediaType.SERIES || parsedType == MediaType.ANIME
            val pathSegment = if (isTv) "tv" else "movie"

            val urlBuilder = "$baseUrl/$pathSegment/$numericId".toHttpUrl().newBuilder()
                .addQueryParameter("language", "en-US")
                .addQueryParameter("append_to_response", "credits,videos,images,external_ids,recommendations")
                .addQueryParameter("include_image_language", "en,null")
            if (auth is TmdbAuth.ApiKey) {
                urlBuilder.addQueryParameter("api_key", auth.key)
            }

            val detailJson = executeGet(urlBuilder.build().toString(), auth)
            var detail = parseDetailResponse(detailJson, isTv)

            if (isTv && detail.seasons.isNotEmpty()) {
                val enrichedSeasons = detail.seasons.mapIndexed { idx, season ->
                    if (idx < 3 && season.seasonNumber > 0) {
                        val seasonBody = runCatching {
                            val sUrlBuilder = "$baseUrl/tv/$numericId/season/${season.seasonNumber}".toHttpUrl()
                                .newBuilder()
                                .addQueryParameter("language", "en-US")
                            if (auth is TmdbAuth.ApiKey) {
                                sUrlBuilder.addQueryParameter("api_key", auth.key)
                            }
                            executeGet(sUrlBuilder.build().toString(), auth)
                        }.getOrNull()
                        if (seasonBody != null) {
                            val eps = parseSeasonEpisodes(seasonBody, season.seasonNumber)
                            if (eps.isNotEmpty()) season.copy(episodes = eps) else season
                        } else season
                    } else season
                }
                detail = detail.copy(seasons = enrichedSeasons)
            }
            detail
        }
    }

    suspend fun fetchSeasonEpisodes(
        tmdbId: String,
        seasonNumber: Int
    ): Result<SeasonGroup> = withContext(Dispatchers.IO) {
        runCatching {
            val auth = requireConfiguredAuth()
            val cleanId = tmdbId.removePrefix("tmdb_series_").removePrefix("tmdb_anime_").trim()
            require(cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) { "Invalid TMDB TV ID: $tmdbId" }
            val safeSeason = seasonNumber.coerceIn(1, 999)
            val sUrlBuilder = "$baseUrl/tv/$cleanId/season/$safeSeason".toHttpUrl().newBuilder()
                .addQueryParameter("language", "en-US")
            if (auth is TmdbAuth.ApiKey) {
                sUrlBuilder.addQueryParameter("api_key", auth.key)
            }
            val body = executeGet(sUrlBuilder.build().toString(), auth)
            val root = parseJsonObject(body)
            SeasonGroup(
                seasonNumber = safeSeason,
                label = root.str("name").ifBlank { "Season $safeSeason" },
                overview = root.str("overview"),
                posterUrl = tmdbImageUrl(root.str("poster_path"), "w342"),
                airDate = root.str("air_date"),
                episodes = parseSeasonEpisodes(body, safeSeason)
            )
        }
    }

    private fun requireConfiguredAuth(): TmdbAuth {
        return resolvedAuth() ?: throw ProviderNotConfiguredException(
            provider = ProviderId.TMDB,
            message = "TMDB_READ_TOKEN (or TMDB_API_KEY) is not configured. Add it in the AI Studio Secrets panel."
        )
    }

    private suspend fun executeGet(url: String, auth: TmdbAuth): String {
        return RetryExecutor.withRetry(maxAttempts = 3) {
            rateLimiter.acquire()
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
            if (auth is TmdbAuth.Bearer) {
                reqBuilder.header("Authorization", "Bearer ${auth.token}")
            }
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.code == 429) {
                    val retrySec = resp.header("Retry-After")?.toLongOrNull() ?: 2L
                    throw ProviderRateLimitException(
                        provider = ProviderId.TMDB,
                        retryAfterMs = retrySec * 1000L,
                        message = "TMDB rate limit reached (HTTP 429)."
                    )
                }
                if (resp.code == 401) {
                    throw IOException("TMDB rejected the configured credentials (HTTP 401).")
                }
                if (resp.code !in 200..299) {
                    throw IOException("TMDB request failed (HTTP ${resp.code}).")
                }
                body
            }
        }
    }

    private fun buildDiscoverRequestSpec(
        filter: DiscoverFilter
    ): Triple<String, MediaType?, Map<String, String>> {
        val params = mutableMapOf<String, String>()
        val upperSort = filter.sortBy.uppercase()
        val sortParam = when (upperSort) {
            "RATING", "SCORE", "TOP_RATED" -> "vote_average.desc"
            "NEWEST" -> "primary_release_date.desc"
            else -> "popularity.desc"
        }

        val noNarrowFilters = filter.genre.isBlank() && filter.releaseYear == null && filter.language.isBlank()
        if (noNarrowFilters) {
            if (filter.category == CatalogueCategory.ALL && upperSort == "TRENDING") {
                return Triple("/trending/all/week", null, emptyMap())
            }
            if (filter.category == CatalogueCategory.MOVIES || filter.mediaType == MediaType.MOVIE) {
                when (upperSort) {
                    "TRENDING" -> return Triple("/trending/movie/week", MediaType.MOVIE, emptyMap())
                    "NOW_PLAYING" -> return Triple("/movie/now_playing", MediaType.MOVIE, emptyMap())
                    "TOP_RATED" -> return Triple("/movie/top_rated", MediaType.MOVIE, emptyMap())
                    "UPCOMING" -> return Triple("/movie/upcoming", MediaType.MOVIE, emptyMap())
                }
            }
            if (filter.category == CatalogueCategory.TV_SERIES || filter.mediaType == MediaType.SERIES) {
                when (upperSort) {
                    "TRENDING" -> return Triple("/trending/tv/week", MediaType.SERIES, emptyMap())
                    "AIRING_TODAY" -> return Triple("/tv/airing_today", MediaType.SERIES, emptyMap())
                    "ON_THE_AIR" -> return Triple("/tv/on_the_air", MediaType.SERIES, emptyMap())
                    "TOP_RATED" -> return Triple("/tv/top_rated", MediaType.SERIES, emptyMap())
                }
            }
        }

        val mediaType = when (filter.category) {
            CatalogueCategory.TV_SERIES,
            CatalogueCategory.KDRAMA,
            CatalogueCategory.JDRAMA,
            CatalogueCategory.CDRAMA -> MediaType.SERIES
            CatalogueCategory.ANIME -> MediaType.ANIME
            CatalogueCategory.MOVIES,
            CatalogueCategory.BOLLYWOOD,
            CatalogueCategory.DOCUMENTARY,
            CatalogueCategory.ANIMATION -> MediaType.MOVIE
            CatalogueCategory.ALL,
            CatalogueCategory.INTERNATIONAL -> filter.mediaType ?: MediaType.MOVIE
        }

        val endpoint = if (mediaType == MediaType.SERIES || mediaType == MediaType.ANIME) {
            "/discover/tv"
        } else {
            "/discover/movie"
        }
        params["sort_by"] = if (endpoint == "/discover/tv" && sortParam == "primary_release_date.desc") {
            "first_air_date.desc"
        } else {
            sortParam
        }

        when (filter.category) {
            CatalogueCategory.BOLLYWOOD -> params["with_original_language"] = "hi"
            CatalogueCategory.KDRAMA -> {
                params["with_original_language"] = "ko"
                params["with_origin_country"] = "KR"
            }
            CatalogueCategory.JDRAMA -> {
                params["with_original_language"] = "ja"
                params["with_origin_country"] = "JP"
                params["without_genres"] = "16"
            }
            CatalogueCategory.CDRAMA -> {
                params["with_original_language"] = "zh"
                params["with_origin_country"] = "CN"
            }
            CatalogueCategory.DOCUMENTARY -> params["with_genres"] = "99"
            CatalogueCategory.ANIMATION -> params["with_genres"] = "16"
            CatalogueCategory.ANIME -> {
                params["with_genres"] = "16"
                params["with_original_language"] = "ja"
            }
            CatalogueCategory.INTERNATIONAL -> params["with_original_language"] = filter.language.ifBlank { "es" }
            else -> Unit
        }

        if (filter.language.isNotBlank()) {
            params["with_original_language"] = filter.language.trim().lowercase()
        }
        if (filter.genre.isNotBlank()) {
            genreNameToTmdbId(filter.genre, isTv = endpoint == "/discover/tv")?.let { gid ->
                val existing = params["with_genres"]
                params["with_genres"] = if (existing.isNullOrBlank()) gid else "$existing,$gid"
            }
        }
        if (filter.releaseYear != null && filter.releaseYear in 1888..2100) {
            if (endpoint == "/discover/tv") {
                params["first_air_date_year"] = filter.releaseYear.toString()
            } else {
                params["primary_release_year"] = filter.releaseYear.toString()
            }
        }
        return Triple(endpoint, mediaType, params)
    }

    internal fun parsePagedListResponse(
        rawJson: String,
        requestedPage: Int,
        defaultMediaType: MediaType?,
        categoryHint: CatalogueCategory
    ): PagedMediaResult {
        val root = parseJsonObject(rawJson)
        val totalPages = root.intVal("total_pages", requestedPage).coerceAtLeast(requestedPage)
        val results = root.arr("results") ?: JsonArray(emptyList())
        val items = mutableListOf<MediaItem>()

        for (i in results.indices) {
            val obj = results.objAt(i) ?: continue
            val rawMediaType = obj.str("media_type")
            if (rawMediaType == "person") continue
            parseSummaryObject(obj, defaultMediaType, categoryHint)?.let { items.add(it) }
        }
        return PagedMediaResult(
            items = items,
            page = requestedPage,
            hasNextPage = requestedPage < totalPages,
            totalPages = totalPages,
            sourceLabel = "TMDB"
        )
    }

    internal fun parseDetailResponse(rawJson: String, isTv: Boolean): MediaDetail {
        val obj = parseJsonObject(rawJson)
        val defaultType = if (isTv) MediaType.SERIES else MediaType.MOVIE
        val baseItem = parseSummaryObject(obj, defaultType, CatalogueCategory.ALL)
            ?: throw IOException("Unable to parse TMDB detail payload.")

        val extObj = obj.obj("external_ids")
        val imdbId = obj.str("imdb_id").ifBlank { extObj?.str("imdb_id").orEmpty() }

        val runtime = if (isTv) {
            val arr = obj.arr("episode_run_time")
            if (arr != null && arr.isNotEmpty()) arr.intAt(0, 0) else 0
        } else {
            obj.intVal("runtime", 0)
        }.coerceAtLeast(0)

        val countries = mutableListOf<String>()
        obj.arr("production_countries")?.let { arr ->
            for (i in arr.indices) {
                val c = arr.objAt(i)?.str("name").orEmpty().trim()
                if (c.isNotBlank()) countries.add(c)
            }
        }
        val studios = mutableListOf<String>()
        (obj.arr("production_companies") ?: obj.arr("networks"))?.let { arr ->
            for (i in arr.indices) {
                val n = arr.objAt(i)?.str("name").orEmpty().trim()
                if (n.isNotBlank()) studios.add(n)
            }
        }

        val genres = mutableListOf<String>()
        obj.arr("genres")?.let { arr ->
            for (i in arr.indices) {
                val name = arr.objAt(i)?.str("name").orEmpty().trim()
                if (name.isNotBlank()) genres.add(name)
            }
        }

        val credits = mutableListOf<CreditItem>()
        val castNames = mutableListOf<String>()
        val creditsObj = obj.obj("credits")
        creditsObj?.arr("cast")?.let { castArr ->
            for (i in 0 until castArr.size.coerceAtMost(16)) {
                val c = castArr.objAt(i) ?: continue
                val name = c.str("name").trim()
                if (name.isBlank()) continue
                val character = c.str("character").trim()
                val profile = tmdbImageUrl(c.str("profile_path"), "w185")
                credits.add(CreditItem(name, "CAST", character, profile, ProviderId.TMDB))
                castNames.add(name)
            }
        }
        creditsObj?.arr("crew")?.let { crewArr ->
            for (i in crewArr.indices) {
                val c = crewArr.objAt(i) ?: continue
                val job = c.str("job").trim()
                if (job !in setOf("Director", "Writer", "Screenplay", "Creator", "Executive Producer")) continue
                val name = c.str("name").trim()
                if (name.isBlank()) continue
                val profile = tmdbImageUrl(c.str("profile_path"), "w185")
                credits.add(CreditItem(name, "CREW", job, profile, ProviderId.TMDB))
                if (credits.size >= 24) break
            }
        }

        val images = mutableListOf<MediaImageItem>()
        val imagesObj = obj.obj("images")
        imagesObj?.arr("backdrops")?.let { arr ->
            for (i in 0 until arr.size.coerceAtMost(6)) {
                val path = arr.objAt(i)?.str("file_path").orEmpty()
                if (path.isNotBlank()) {
                    images.add(MediaImageItem("BACKDROP", tmdbImageUrl(path, "w780"), ProviderId.TMDB, 1.78))
                }
            }
        }
        imagesObj?.arr("posters")?.let { arr ->
            for (i in 0 until arr.size.coerceAtMost(6)) {
                val path = arr.objAt(i)?.str("file_path").orEmpty()
                if (path.isNotBlank()) {
                    images.add(MediaImageItem("POSTER", tmdbImageUrl(path, "w500"), ProviderId.TMDB, 0.67))
                }
            }
        }

        val seasons = mutableListOf<SeasonGroup>()
        if (isTv) {
            obj.arr("seasons")?.let { seasonsArr ->
                for (i in seasonsArr.indices) {
                    val s = seasonsArr.objAt(i) ?: continue
                    val seNum = s.intVal("season_number", 0)
                    if (seNum <= 0) continue
                    val epCount = s.intVal("episode_count", 0)
                    val title = s.str("name").ifBlank { "Season $seNum" }
                    val overview = s.str("overview")
                    val poster = tmdbImageUrl(s.str("poster_path"), "w342")
                    val airDate = s.str("air_date")
                    val placeholderEps = (1..epCount.coerceAtMost(50)).map { ep ->
                        EpisodeItem(seasonNumber = seNum, episodeNumber = ep, title = "Episode $ep")
                    }
                    seasons.add(
                        SeasonGroup(
                            seasonNumber = seNum,
                            label = title,
                            episodes = placeholderEps,
                            overview = overview,
                            posterUrl = poster,
                            airDate = airDate
                        )
                    )
                }
            }
        }

        val related = mutableListOf<MediaItem>()
        obj.obj("recommendations")?.arr("results")?.let { recArr ->
            for (i in 0 until recArr.size.coerceAtMost(12)) {
                val rec = recArr.objAt(i) ?: continue
                parseSummaryObject(rec, defaultType, CatalogueCategory.ALL)?.let { related.add(it) }
            }
        }

        val updatedIds = baseItem.externalIds.copy(imdbId = imdbId)
        val status = obj.str("status")
        val updatedItem = baseItem.copy(
            genres = genres.ifEmpty { baseItem.genres }.take(8),
            runtimeMinutes = runtime,
            country = countries.firstOrNull().orEmpty(),
            studios = studios.distinct().take(6),
            status = status,
            externalIds = updatedIds
        )
        val durationLabel = when {
            runtime >= 60 -> "${runtime / 60}h ${runtime % 60}m"
            runtime > 0 -> "${runtime}m"
            else -> ""
        }

        val (trailerUrl, trailerTitle) = extractYouTubeTrailer(obj.obj("videos")?.arr("results"))

        return MediaDetail(
            item = updatedItem,
            durationLabel = durationLabel,
            country = updatedItem.country,
            cast = castNames.distinct().take(12),
            credits = credits,
            images = images,
            seasons = seasons,
            related = related,
            studios = updatedItem.studios,
            status = status,
            originalTitle = updatedItem.originalTitle,
            originalLanguage = updatedItem.originalLanguage,
            sourceRatings = updatedItem.sourceRatings,
            externalIds = updatedIds,
            trailerUrl = trailerUrl,
            trailerTitle = trailerTitle
        )
    }

    private fun extractYouTubeTrailer(videosArr: JsonArray?): Pair<String, String> {
        if (videosArr == null || videosArr.isEmpty()) return "" to ""
        var bestKey = ""
        var bestName = ""
        var bestScore = -1
        for (i in videosArr.indices) {
            val v = videosArr.objAt(i) ?: continue
            if (!v.str("site").equals("YouTube", ignoreCase = true)) continue
            val key = v.str("key").trim()
            if (!key.matches(Regex("^[A-Za-z0-9_-]{6,24}$"))) continue
            val type = v.str("type")
            val official = v.boolVal("official", false)
            val score = (if (type.equals("Trailer", ignoreCase = true)) 10 else if (type.equals("Teaser", ignoreCase = true)) 5 else 1) +
                (if (official) 5 else 0)
            if (score > bestScore) {
                bestScore = score
                bestKey = key
                bestName = v.str("name").ifBlank { "Official Trailer" }
            }
        }
        return if (bestKey.isNotBlank()) "https://www.youtube.com/watch?v=$bestKey" to bestName else "" to ""
    }

    internal fun parseSeasonEpisodes(rawJson: String, seasonNumber: Int): List<EpisodeItem> {
        val root = parseJsonObject(rawJson)
        val epsArr = root.arr("episodes") ?: return emptyList()
        val list = mutableListOf<EpisodeItem>()
        for (i in epsArr.indices) {
            val e = epsArr.objAt(i) ?: continue
            val epNum = e.intVal("episode_number", i + 1)
            val title = e.str("name").ifBlank { "Episode $epNum" }
            list.add(
                EpisodeItem(
                    seasonNumber = seasonNumber,
                    episodeNumber = epNum,
                    title = title,
                    overview = e.str("overview"),
                    thumbnailUrl = tmdbImageUrl(e.str("still_path"), "w300"),
                    durationMinutes = e.intVal("runtime", 0).coerceAtLeast(0),
                    airDate = e.str("air_date"),
                    episodeId = e.intVal("id", 0).takeIf { it > 0 }?.toString().orEmpty()
                )
            )
        }
        return list
    }

    private fun parseSummaryObject(
        obj: JsonObject,
        defaultMediaType: MediaType?,
        categoryHint: CatalogueCategory
    ): MediaItem? {
        val rawId = obj.intVal("id", 0)
        if (rawId <= 0) return null
        val idStr = rawId.toString()

        val rawType = obj.str("media_type")
        val hasTvFields = obj.containsKey("name") || obj.containsKey("first_air_date")
        val isTv = when {
            rawType == "tv" -> true
            rawType == "movie" -> false
            defaultMediaType == MediaType.SERIES || defaultMediaType == MediaType.ANIME -> true
            defaultMediaType == MediaType.MOVIE -> false
            else -> hasTvFields
        }

        val title = if (isTv) {
            obj.str("name").ifBlank { obj.str("title") }
        } else {
            obj.str("title").ifBlank { obj.str("name") }
        }.trim()
        if (title.isBlank()) return null

        val originalTitle = if (isTv) {
            obj.str("original_name")
        } else {
            obj.str("original_title")
        }.trim()

        val releaseDate = if (isTv) {
            obj.str("first_air_date")
        } else {
            obj.str("release_date")
        }
        val year = releaseDate.take(4).takeIf { it.all { ch -> ch.isDigit() } && it.length == 4 }.orEmpty()

        val poster = tmdbImageUrl(obj.str("poster_path"), "w500")
        val backdrop = tmdbImageUrl(obj.str("backdrop_path"), "w780").ifBlank { poster }
        val rating = obj.doubleVal("vote_average", 0.0).coerceIn(0.0, 10.0)
        val popularity = obj.doubleVal("popularity", 0.0).coerceAtLeast(0.0)
        val lang = obj.str("original_language")
        val overview = obj.str("overview")

        val genres = mutableListOf<String>()
        obj.arr("genre_ids")?.let { genreIds ->
            for (i in genreIds.indices) {
                tmdbGenreIdToName(genreIds.intAt(i))?.let { genres.add(it) }
            }
        }

        val isAnime = (lang == "ja" && ("Animation" in genres || categoryHint == CatalogueCategory.ANIME))
        val resolvedType = when {
            isAnime -> MediaType.ANIME
            isTv -> MediaType.SERIES
            else -> MediaType.MOVIE
        }
        val resolvedCategory = when {
            categoryHint != CatalogueCategory.ALL -> categoryHint
            isAnime -> CatalogueCategory.ANIME
            "Documentary" in genres -> CatalogueCategory.DOCUMENTARY
            "Animation" in genres -> CatalogueCategory.ANIMATION
            isTv && lang == "ko" -> CatalogueCategory.KDRAMA
            isTv && lang == "ja" -> CatalogueCategory.JDRAMA
            isTv && lang == "zh" -> CatalogueCategory.CDRAMA
            lang in setOf("hi", "ta", "te", "ml", "kn") -> CatalogueCategory.BOLLYWOOD
            isTv -> CatalogueCategory.TV_SERIES
            lang.isNotBlank() && lang != "en" -> CatalogueCategory.INTERNATIONAL
            else -> CatalogueCategory.MOVIES
        }

        val prefix = if (isTv) "tmdb_series" else "tmdb_movie"
        return MediaItem(
            subjectId = "${prefix}_$idStr",
            title = title,
            posterUrl = poster,
            backdropUrl = backdrop,
            mediaType = resolvedType,
            releaseYear = year,
            rating = rating,
            genres = genres.distinct().take(6),
            description = overview,
            originalTitle = originalTitle,
            releaseDate = releaseDate,
            originalLanguage = lang,
            popularity = popularity,
            category = resolvedCategory,
            primaryProvider = ProviderId.TMDB,
            externalIds = ExternalIdSet(tmdbId = idStr),
            sourceRatings = SourceRatings(tmdb = rating)
        )
    }

    private fun parseExternalId(externalId: String, hint: MediaType?): Pair<MediaType, String> {
        val clean = externalId.trim()
        return when {
            clean.startsWith("tmdb_series_") -> MediaType.SERIES to clean.removePrefix("tmdb_series_")
            clean.startsWith("tmdb_anime_") -> MediaType.ANIME to clean.removePrefix("tmdb_anime_")
            clean.startsWith("tmdb_movie_") -> MediaType.MOVIE to clean.removePrefix("tmdb_movie_")
            else -> (hint ?: MediaType.MOVIE) to clean
        }
    }

    private fun tmdbImageUrl(path: String, size: String): String {
        val clean = path.trim()
        if (clean.isBlank() || clean == "null") return ""
        return if (clean.startsWith("http")) clean else "https://image.tmdb.org/t/p/$size$clean"
    }

    private fun tmdbGenreIdToName(id: Int): String? = TMDB_GENRE_MAP[id]

    private fun genreNameToTmdbId(name: String, isTv: Boolean): String? {
        val target = name.trim().lowercase()
        if (isTv && target == "action") return "10759"
        if (isTv && target == "sci-fi") return "10765"
        return TMDB_GENRE_MAP.entries.firstOrNull { it.value.equals(target, ignoreCase = true) }?.key?.toString()
    }

    companion object {
        const val TMDB_BASE_URL = "https://api.themoviedb.org/3"

        private val TMDB_GENRE_MAP = mapOf(
            28 to "Action",
            12 to "Adventure",
            16 to "Animation",
            35 to "Comedy",
            80 to "Crime",
            99 to "Documentary",
            18 to "Drama",
            10751 to "Family",
            14 to "Fantasy",
            36 to "History",
            27 to "Horror",
            10402 to "Music",
            9648 to "Mystery",
            10749 to "Romance",
            878 to "Sci-Fi",
            10770 to "TV Movie",
            53 to "Thriller",
            10752 to "War",
            37 to "Western",
            10759 to "Action & Adventure",
            10765 to "Sci-Fi & Fantasy",
            10768 to "War & Politics"
        )
    }
}
