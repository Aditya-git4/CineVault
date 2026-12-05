package com.example.data.provider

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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class AniListProviderAdapter(
    private val okHttpClient: OkHttpClient,
    private val endpointUrl: String = ANILIST_GRAPHQL_URL,
    private val rateLimiter: ProviderRateLimiter = ProviderRateLimiter(minIntervalMs = 700L)
) : MetadataProvider {

    override val id: ProviderId = ProviderId.ANILIST

    override val capability: ProviderCapability = ProviderCapability(
        provider = ProviderId.ANILIST,
        configured = true,
        supportsMovies = false,
        supportsSeries = false,
        supportsAnime = true,
        supportsStreaming = false,
        statusDetail = "Public GraphQL API (No API key required)"
    )

    override suspend fun discover(
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val upperSort = filter.sortBy.uppercase()
            val sort = when (upperSort) {
                "TRENDING" -> "TRENDING_DESC"
                "RATING", "SCORE", "TOP_RATED" -> "SCORE_DESC"
                else -> "POPULARITY_DESC"
            }
            val variables = buildJsonObject {
                put("page", page.coerceAtLeast(1))
                put("perPage", 20)
                put("sort", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(sort)) })
                if (filter.genre.isNotBlank()) put("genre", filter.genre.trim())
                if (upperSort == "SEASONAL") {
                    val cal = java.util.Calendar.getInstance()
                    val month = cal.get(java.util.Calendar.MONTH)
                    val curSeason = when (month) {
                        in 0..2 -> "WINTER"
                        in 3..5 -> "SPRING"
                        in 6..8 -> "SUMMER"
                        else -> "FALL"
                    }
                    put("season", curSeason)
                    put("seasonYear", filter.releaseYear ?: cal.get(java.util.Calendar.YEAR))
                } else if (upperSort == "UPCOMING") {
                    put("status", "NOT_YET_RELEASED")
                    if (filter.releaseYear != null && filter.releaseYear in 1950..2100) {
                        put("seasonYear", filter.releaseYear)
                    }
                } else if (filter.releaseYear != null && filter.releaseYear in 1950..2100) {
                    put("seasonYear", filter.releaseYear)
                }
            }
            val bodyJson = executeGraphQl(DISCOVER_QUERY, variables)
            parsePageResponse(bodyJson, page)
        }
    }

    override suspend fun search(
        query: String,
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = query.trim()
            require(trimmed.isNotBlank()) { "Search query cannot be empty." }
            val variables = buildJsonObject {
                put("search", trimmed)
                put("page", page.coerceAtLeast(1))
                put("perPage", 20)
                if (filter.genre.isNotBlank()) put("genre", filter.genre.trim())
                if (filter.releaseYear != null && filter.releaseYear in 1950..2100) {
                    put("seasonYear", filter.releaseYear)
                }
            }
            val bodyJson = executeGraphQl(SEARCH_QUERY, variables)
            parsePageResponse(bodyJson, page)
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        mediaTypeHint: MediaType?
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val numericId = externalId.removePrefix("anilist_anime_")
                .removePrefix("anilist:")
                .trim()
                .toIntOrNull()
                ?: throw IllegalArgumentException("Invalid AniList numeric ID: $externalId")
            val variables = buildJsonObject { put("id", numericId) }
            val bodyJson = executeGraphQl(DETAIL_QUERY, variables)
            parseDetailResponse(bodyJson)
        }
    }

    private suspend fun executeGraphQl(query: String, variables: JsonObject): String {
        return RetryExecutor.withRetry(maxAttempts = 3) {
            rateLimiter.acquire()
            val payload = buildJsonObject {
                put("query", query)
                put("variables", variables)
            }
            val request = Request.Builder()
                .url(endpointUrl)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 429) {
                    val retryAfterSec = resp.header("Retry-After")?.toLongOrNull() ?: 2L
                    throw ProviderRateLimitException(
                        provider = ProviderId.ANILIST,
                        retryAfterMs = retryAfterSec * 1000L,
                        message = "AniList rate limit reached (HTTP 429)."
                    )
                }
                if (resp.code !in 200..299) {
                    throw IOException("AniList GraphQL request failed (HTTP ${resp.code}).")
                }
                raw
            }
        }
    }

    internal fun parsePageResponse(rawJson: String, requestedPage: Int): PagedMediaResult {
        val root = parseJsonObject(rawJson)
        val errors = root.arr("errors")
        if (errors != null && errors.isNotEmpty()) {
            val msg = errors.objAt(0)?.str("message").orEmpty().ifBlank { "AniList GraphQL error" }
            throw IOException(msg)
        }
        val pageObj = root.obj("data")?.obj("Page")
            ?: return PagedMediaResult(emptyList(), requestedPage, false, requestedPage, "AniList")
        val pageInfo = pageObj.obj("pageInfo")
        val hasNext = pageInfo?.boolVal("hasNextPage", false) ?: false
        val lastPage = pageInfo?.intVal("lastPage", requestedPage)?.coerceAtLeast(requestedPage) ?: requestedPage
        val mediaArr = pageObj.arr("media") ?: JsonArray(emptyList())

        val items = mutableListOf<MediaItem>()
        for (i in mediaArr.indices) {
            val obj = mediaArr.objAt(i) ?: continue
            parseMediaSummary(obj)?.let { items.add(it) }
        }
        return PagedMediaResult(
            items = items,
            page = requestedPage,
            hasNextPage = hasNext,
            totalPages = lastPage,
            sourceLabel = "AniList"
        )
    }

    internal fun parseDetailResponse(rawJson: String): MediaDetail {
        val root = parseJsonObject(rawJson)
        val mediaObj = root.obj("data")?.obj("Media")
            ?: throw IOException("AniList detail response missing Media node.")
        val summary = parseMediaSummary(mediaObj)
            ?: throw IOException("Unable to parse AniList media summary.")

        val credits = mutableListOf<CreditItem>()
        val castNames = mutableListOf<String>()
        var hasEnglishDub = false

        val charEdges = mediaObj.obj("characters")?.arr("edges")
        if (charEdges != null) {
            for (i in charEdges.indices) {
                val edge = charEdges.objAt(i) ?: continue
                val node = edge.obj("node") ?: continue
                val charName = node.obj("name")?.str("full").orEmpty().trim()
                if (charName.isBlank()) continue
                val roleLabel = edge.str("role", "CHARACTER")
                val vaArr = edge.arr("voiceActors")
                val dubArr = edge.arr("dubActors")
                if (dubArr != null && dubArr.isNotEmpty()) hasEnglishDub = true
                val vaName = vaArr?.objAt(0)?.obj("name")?.str("full").orEmpty().trim()
                val subRole = if (vaName.isNotBlank()) "VA: $vaName ($roleLabel)" else roleLabel
                val img = node.obj("image")?.str("medium").orEmpty()
                credits.add(
                    CreditItem(
                        name = charName,
                        role = "CHARACTER",
                        characterOrJob = subRole,
                        profileUrl = img,
                        provider = ProviderId.ANILIST
                    )
                )
                castNames.add(if (vaName.isNotBlank()) "$charName ($vaName)" else charName)
            }
        }

        val staffEdges = mediaObj.obj("staff")?.arr("edges")
        if (staffEdges != null) {
            for (i in staffEdges.indices) {
                val edge = staffEdges.objAt(i) ?: continue
                val node = edge.obj("node") ?: continue
                val name = node.obj("name")?.str("full").orEmpty().trim()
                if (name.isBlank()) continue
                val job = edge.str("role", "Staff").trim()
                val img = node.obj("image")?.str("medium").orEmpty()
                credits.add(
                    CreditItem(
                        name = name,
                        role = "STAFF",
                        characterOrJob = job,
                        profileUrl = img,
                        provider = ProviderId.ANILIST
                    )
                )
            }
        }

        // AniList returns `episodes: null` for currently airing shows. Derive
        // the aired count from nextAiringEpisode so a new season still exposes
        // its episodes instead of an empty list.
        val declaredEpisodes = mediaObj.intVal("episodes", 0)
        val nextAiringEpisode = mediaObj.obj("nextAiringEpisode")?.intVal("episode", 0) ?: 0
        val airedEpisodes = if (nextAiringEpisode > 1) nextAiringEpisode - 1 else 0
        val totalEpisodes = if (declaredEpisodes > 0) declaredEpisodes else airedEpisodes
        val durationMin = mediaObj.intVal("duration", 0)
        val seasons = if (totalEpisodes > 0 && mediaObj.str("format") != "MOVIE") {
            val cap = totalEpisodes.coerceAtMost(100)
            val epList = (1..cap).map { epNum ->
                EpisodeItem(
                    seasonNumber = 1,
                    episodeNumber = epNum,
                    title = "Episode $epNum",
                    durationMinutes = durationMin,
                    thumbnailUrl = summary.backdropUrl.ifBlank { summary.posterUrl }
                )
            }
            listOf(
                SeasonGroup(
                    seasonNumber = 1,
                    label = when {
                        declaredEpisodes > 100 -> "Episodes (1–100 of $declaredEpisodes)"
                        declaredEpisodes > 0 -> "Episodes ($totalEpisodes)"
                        else -> "Episodes ($totalEpisodes aired)"
                    },
                    episodes = epList,
                    posterUrl = summary.posterUrl
                )
            )
        } else {
            emptyList()
        }

        val relatedSeasons = mutableListOf<MediaItem>()
        val relEdges = mediaObj.obj("relations")?.arr("edges")
        if (relEdges != null) {
            val allowedRelTypes = setOf("PREQUEL", "SEQUEL", "SIDE_STORY", "PARENT", "ALTERNATIVE", "SUMMARY")
            for (i in relEdges.indices) {
                val edge = relEdges.objAt(i) ?: continue
                val relType = edge.str("relationType").uppercase()
                if (relType !in allowedRelTypes) continue
                val node = edge.obj("node") ?: continue
                parseMediaSummary(node)?.let { parsed ->
                    relatedSeasons.add(parsed.copy(qualityBadge = relType.replace("_", " ")))
                }
            }
        }

        val related = mutableListOf<MediaItem>()
        val recNodes = mediaObj.obj("recommendations")?.arr("nodes")
        if (recNodes != null) {
            for (i in recNodes.indices) {
                val rec = recNodes.objAt(i)?.obj("mediaRecommendation") ?: continue
                parseMediaSummary(rec)?.let { related.add(it) }
            }
        }

        val trailerObj = mediaObj.obj("trailer")
        val trailerSite = trailerObj?.str("site").orEmpty().lowercase()
        val trailerId = trailerObj?.str("id").orEmpty().trim()
        val trailerUrl = if (trailerSite == "youtube" && trailerId.matches(Regex("^[A-Za-z0-9_-]{6,24}$"))) {
            "https://www.youtube.com/watch?v=$trailerId"
        } else ""
        val trailerTitle = if (trailerUrl.isNotBlank()) "Official Trailer" else ""

        val images = buildList {
            if (summary.posterUrl.isNotBlank()) {
                add(MediaImageItem("POSTER", summary.posterUrl, ProviderId.ANILIST, 0.67))
            }
            if (summary.backdropUrl.isNotBlank() && summary.backdropUrl != summary.posterUrl) {
                add(MediaImageItem("BACKDROP", summary.backdropUrl, ProviderId.ANILIST, 1.78))
            }
        }

        val durationLabel = when {
            durationMin > 0 && totalEpisodes > 1 -> "$totalEpisodes eps • ${durationMin}m"
            durationMin > 0 -> "${durationMin}m"
            totalEpisodes > 0 -> "$totalEpisodes eps"
            else -> ""
        }

        return MediaDetail(
            item = summary,
            durationLabel = durationLabel,
            country = summary.country.ifBlank { "Japan" },
            cast = castNames.take(12),
            credits = credits.take(24),
            images = images,
            seasons = seasons,
            related = related.distinctBy { it.subjectId }.take(12),
            relatedSeasons = relatedSeasons.distinctBy { it.subjectId }.take(12),
            studios = summary.studios,
            status = summary.status,
            originalTitle = summary.originalTitle,
            originalLanguage = summary.originalLanguage,
            sourceRatings = summary.sourceRatings,
            externalIds = summary.externalIds,
            trailerUrl = trailerUrl,
            trailerTitle = trailerTitle,
            audioAvailabilityHint = if (hasEnglishDub) {
                "Sub & English Dub metadata available"
            } else {
                "Japanese (Sub) metadata available"
            }
        )
    }

    private fun parseMediaSummary(obj: JsonObject): MediaItem? {
        val rawId = obj.intVal("id", 0)
        if (rawId <= 0) return null
        val idStr = rawId.toString()

        val titleObj = obj.obj("title")
        val english = titleObj?.str("english").orEmpty().trim()
        val romaji = titleObj?.str("romaji").orEmpty().trim()
        val native = titleObj?.str("native").orEmpty().trim()
        val displayTitle = english.ifBlank { romaji }.ifBlank { native }
        if (displayTitle.isBlank()) return null

        val alts = listOf(english, romaji, native)
            .filter { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) }
            .distinct()

        val coverObj = obj.obj("coverImage")
        val poster = coverObj?.str("extraLarge").orEmpty()
            .ifBlank { coverObj?.str("large").orEmpty() }
        val banner = obj.str("bannerImage").ifBlank { poster }

        val startObj = obj.obj("startDate")
        val year = obj.intVal("seasonYear", 0).takeIf { it > 0 }
            ?: startObj?.intVal("year", 0)?.takeIf { it > 0 }
            ?: 0
        val month = startObj?.intVal("month", 0) ?: 0
        val day = startObj?.intVal("day", 0) ?: 0
        val releaseDate = if (year > 0 && month > 0 && day > 0) {
            "%04d-%02d-%02d".format(year, month, day)
        } else if (year > 0) {
            year.toString()
        } else ""

        val avgScore = obj.intVal("averageScore", 0)
        val ratingTen = if (avgScore > 0) (avgScore / 10.0).coerceIn(0.0, 10.0) else 0.0
        val popularity = obj.doubleVal("popularity", 0.0).coerceAtLeast(0.0)

        val genres = mutableListOf<String>()
        val genresArr = obj.arr("genres")
        if (genresArr != null) {
            for (i in genresArr.indices) {
                val g = genresArr.strAt(i).trim()
                if (g.isNotBlank()) genres.add(g)
            }
        }

        val studios = mutableListOf<String>()
        val studiosArr = obj.obj("studios")?.arr("nodes")
        if (studiosArr != null) {
            for (i in studiosArr.indices) {
                val name = studiosArr.objAt(i)?.str("name").orEmpty().trim()
                if (name.isNotBlank()) studios.add(name)
            }
        }

        val cleanDesc = cleanHtml(obj.str("description"))
        val format = obj.str("format").uppercase()
        // Strictly exclude non-anime formats (MUSIC PVs, MANGA, NOVEL, ONE_SHOT, game promos)
        if (format.isNotBlank() && format !in ALLOWED_ANIME_FORMATS) {
            return null
        }
        val status = obj.str("status")
        val countryCode = obj.str("countryOfOrigin", "JP")
        val runtime = obj.intVal("duration", 0).coerceAtLeast(0)
        val malId = obj.intVal("idMal", 0).takeIf { it > 0 }?.toString().orEmpty()

        return MediaItem(
            subjectId = "anilist_anime_$idStr",
            title = displayTitle,
            posterUrl = poster,
            backdropUrl = banner,
            mediaType = MediaType.ANIME,
            releaseYear = if (year > 0) year.toString() else "",
            rating = ratingTen,
            genres = genres.take(8),
            description = cleanDesc,
            qualityBadge = format,
            originalTitle = native.ifBlank { romaji },
            releaseDate = releaseDate,
            originalLanguage = when (countryCode.uppercase()) {
                "KR" -> "ko"
                "CN" -> "zh"
                else -> "ja"
            },
            country = when (countryCode.uppercase()) {
                "JP" -> "Japan"
                "KR" -> "South Korea"
                "CN" -> "China"
                else -> countryCode
            },
            runtimeMinutes = runtime,
            status = status,
            studios = studios.distinct().take(6),
            alternateTitles = alts,
            popularity = popularity,
            category = CatalogueCategory.ANIME,
            primaryProvider = ProviderId.ANILIST,
            externalIds = ExternalIdSet(anilistId = idStr, malId = malId),
            sourceRatings = SourceRatings(anilist = ratingTen)
        )
    }

    private fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    companion object {
        const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ALLOWED_ANIME_FORMATS = setOf("TV", "TV_SHORT", "MOVIE", "SPECIAL", "OVA", "ONA")

        private const val SUMMARY_FIELDS = """
            id
            idMal
            title { romaji english native }
            format
            status
            description(asHtml: false)
            startDate { year month day }
            seasonYear
            episodes
            nextAiringEpisode { episode airingAt }
            duration
            countryOfOrigin
            genres
            averageScore
            popularity
            coverImage { extraLarge large }
            bannerImage
            trailer { id site }
            studios(isMain: true) { nodes { name } }
        """

        private const val DISCOVER_QUERY = """
            query (${'$'}page: Int, ${'$'}perPage: Int, ${'$'}sort: [MediaSort], ${'$'}genre: String, ${'$'}seasonYear: Int, ${'$'}season: MediaSeason, ${'$'}status: MediaStatus) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { currentPage lastPage hasNextPage }
                media(type: ANIME, format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA], isAdult: false, sort: ${'$'}sort, genre: ${'$'}genre, seasonYear: ${'$'}seasonYear, season: ${'$'}season, status: ${'$'}status) {
                  $SUMMARY_FIELDS
                }
              }
            }
        """

        private const val SEARCH_QUERY = """
            query (${'$'}search: String, ${'$'}page: Int, ${'$'}perPage: Int, ${'$'}genre: String, ${'$'}seasonYear: Int) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { currentPage lastPage hasNextPage }
                media(type: ANIME, format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA], isAdult: false, search: ${'$'}search, sort: [SEARCH_MATCH, POPULARITY_DESC], genre: ${'$'}genre, seasonYear: ${'$'}seasonYear) {
                  $SUMMARY_FIELDS
                }
              }
            }
        """

        private const val DETAIL_QUERY = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: ANIME) {
                $SUMMARY_FIELDS
                characters(sort: [ROLE, RELEVANCE], perPage: 12) {
                  edges {
                    role
                    node { name { full } image { medium } }
                    voiceActors(language: JAPANESE, sort: RELEVANCE) { name { full } }
                    dubActors: voiceActors(language: ENGLISH, sort: RELEVANCE) { name { full } }
                  }
                }
                staff(sort: RELEVANCE, perPage: 8) {
                  edges {
                    role
                    node { name { full } image { medium } }
                  }
                }
                relations {
                  edges {
                    relationType
                    node {
                      $SUMMARY_FIELDS
                    }
                  }
                }
                recommendations(sort: RATING_DESC, perPage: 10) {
                  nodes {
                    mediaRecommendation {
                      $SUMMARY_FIELDS
                    }
                  }
                }
              }
            }
        """
    }
}
