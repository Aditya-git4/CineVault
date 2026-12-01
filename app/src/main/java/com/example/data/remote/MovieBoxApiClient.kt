package com.example.data.remote

import com.example.data.model.EpisodeItem
import com.example.data.model.HomeFeed
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaShelf
import com.example.data.model.MediaType
import com.example.data.model.SeasonGroup
import com.example.data.model.ServerConfig
import com.example.data.model.ServerDiagnostics
import com.example.data.model.StreamBundle
import com.example.data.model.StreamRoutingMode
import com.example.data.model.StreamSource
import com.example.data.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class MovieBoxApiClient(
    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {

    suspend fun testConnection(config: ServerConfig): ServerDiagnostics = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            return@withContext ServerDiagnostics(
                reachable = false,
                summary = "Enter a valid http:// or https:// server URL first.",
                hint = "Example: https://api.yourdomain.com or https://your-tunnel.trycloudflare.com"
            )
        }

        val base = config.normalizedBaseUrl
        val start = System.currentTimeMillis()
        try {
            // 1. Probe CineVault Node.js Cloud Playback API (/api/playback/health) first
            val playbackHealthResp = executeRawGet("$base/api/playback/health", config.authToken)
            val playbackLatency = System.currentTimeMillis() - start
            if (playbackHealthResp.code in 200..299 && looksLikeCineVaultNodeBackend(playbackHealthResp.body)) {
                return@withContext parseCineVaultNodeDiagnostics(
                    body = playbackHealthResp.body,
                    statusCode = playbackHealthResp.code,
                    latencyMs = playbackLatency,
                    probedRoute = "/api/playback/health"
                )
            }

            // 2. Probe CineVault Node.js /health endpoint
            val nodeHealthResp = executeRawGet("$base/health", config.authToken)
            val nodeLatency = System.currentTimeMillis() - start
            if (nodeHealthResp.code in 200..299 && looksLikeCineVaultNodeBackend(nodeHealthResp.body)) {
                return@withContext parseCineVaultNodeDiagnostics(
                    body = nodeHealthResp.body,
                    statusCode = nodeHealthResp.code,
                    latencyMs = nodeLatency,
                    probedRoute = "/health"
                )
            }

            // 3. Probe FastAPI /openapi.json for direct MovieBox FastAPI deployments
            val openApiResp = executeRawGet("$base/openapi.json", config.authToken)
            val latency = System.currentTimeMillis() - start

            if (openApiResp.code in 200..299) {
                val root = runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(openApiResp.body) as? kotlinx.serialization.json.JsonObject
                }.getOrNull()
                val infoObj = root?.get("info") as? kotlinx.serialization.json.JsonObject
                val title = (infoObj?.get("title") as? kotlinx.serialization.json.JsonPrimitive)?.content
                    ?.takeIf { it.isNotBlank() } ?: "FastAPI MovieBox Backend"
                val pathsObj = root?.get("paths") as? kotlinx.serialization.json.JsonObject
                val routes = pathsObj?.keys?.toList().orEmpty()
                return@withContext ServerDiagnostics(
                    reachable = true,
                    statusCode = openApiResp.code,
                    latencyMs = latency,
                    serverTitle = title,
                    detectedRoutes = routes.sorted().take(16),
                    summary = "Connected to $title (${routes.size} routes detected)",
                    hint = "Server is reachable and ready for streaming."
                )
            }

            // 4. Fallback: Probe configured /home path directly (legacy FastAPI)
            val homeStart = System.currentTimeMillis()
            val homeResp = executeRawGet("$base${config.endpoints.homePath}", config.authToken)
            val homeLatency = System.currentTimeMillis() - homeStart

            if (homeResp.code in 200..299) {
                return@withContext ServerDiagnostics(
                    reachable = true,
                    statusCode = homeResp.code,
                    latencyMs = homeLatency,
                    serverTitle = "MovieBox API Server",
                    detectedRoutes = listOf(config.endpoints.homePath),
                    summary = "Connected via ${config.endpoints.homePath}",
                    hint = "OpenAPI docs disabled or proxied, but home feed responded cleanly."
                )
            }

            // 5. Fallback: Probe /docs
            val docsResp = executeRawGet("$base/docs", config.authToken)
            if (docsResp.code in 200..299) {
                return@withContext ServerDiagnostics(
                    reachable = true,
                    statusCode = docsResp.code,
                    latencyMs = System.currentTimeMillis() - start,
                    serverTitle = "FastAPI Server (/docs)",
                    detectedRoutes = listOf("/docs"),
                    summary = "FastAPI server is online, but ${config.endpoints.homePath} returned HTTP ${homeResp.code}.",
                    hint = "Expand Endpoint Overrides below if your fork uses a different home route."
                )
            }

            val effectiveCode = when {
                playbackHealthResp.code in listOf(401, 403, 502, 503, 504) -> playbackHealthResp.code
                nodeHealthResp.code in listOf(401, 403, 502, 503, 504) -> nodeHealthResp.code
                else -> homeResp.code
            }
            val hint = when (effectiveCode) {
                401, 403 -> "Server rejected request (HTTP $effectiveCode). Add your Bearer/Auth token or check backend auth settings."
                404 -> "Server reached, but neither /api/playback/health, /health, nor ${config.endpoints.homePath} responded. Verify your URL."
                502, 503, 504 -> "Reverse proxy/Cloudflare Tunnel is up, but the backend container appears stopped or restarting (HTTP $effectiveCode)."
                else -> "Server responded with HTTP $effectiveCode. Inspect backend container logs."
            }
            ServerDiagnostics(
                reachable = false,
                statusCode = effectiveCode,
                latencyMs = homeLatency,
                summary = "Server returned HTTP $effectiveCode",
                hint = hint
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            val hint = when (e) {
                is UnknownHostException -> "Host could not be resolved. Verify your domain spelling, Quick Tunnel URL, or network connection."
                is ConnectException -> "Connection refused. Ensure the backend container is running and your tunnel/proxy is active."
                is SocketTimeoutException -> "Timed out after ${latency}ms. Check firewall rules, tunnel status, or container startup."
                is SSLException -> "TLS/HTTPS handshake failed. Verify your SSL certificate or Cloudflare Tunnel hostname."
                else -> e.localizedMessage ?: "Network request failed."
            }
            ServerDiagnostics(
                reachable = false,
                latencyMs = latency,
                summary = "Unable to reach server",
                hint = hint
            )
        }
    }

    private fun looksLikeCineVaultNodeBackend(body: String): Boolean {
        val root = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return false
        val service = (root["service"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val backendStatus = (root["backendStatus"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        val playbackApi = (root["playbackApi"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        return service.contains("cinevault", ignoreCase = true) ||
            backendStatus.equals("ok", ignoreCase = true) ||
            playbackApi.equals("true", ignoreCase = true) ||
            root.containsKey("providers")
    }

    private fun parseCineVaultNodeDiagnostics(
        body: String,
        statusCode: Int,
        latencyMs: Long,
        probedRoute: String
    ): ServerDiagnostics {
        val root = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
        }.getOrNull()
        val firebaseReady = (root?.get("firebaseReady") as? kotlinx.serialization.json.JsonPrimitive)
            ?.content?.equals("true", ignoreCase = true) == true
        val providersArr = root?.get("providers") as? kotlinx.serialization.json.JsonArray
        val providerCount = providersArr?.size ?: 0
        val healthyCount = providersArr?.count { elem ->
            val obj = elem as? kotlinx.serialization.json.JsonObject
            (obj?.get("healthy") as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.equals("true", ignoreCase = true) == true
        } ?: 0
        val routes = buildList {
            add(probedRoute)
            add("Firebase: ${if (firebaseReady) "Connected" else "Offline"}")
            if (providerCount > 0) add("Playback Providers: $healthyCount/$providerCount healthy")
        }
        val summary = if (providerCount > 0) {
            "Connected to CineVault Backend ($healthyCount/$providerCount playback providers healthy)"
        } else {
            "Connected to CineVault Cloud Backend (HTTP $statusCode)"
        }
        val hint = if (providerCount > 0 && healthyCount == 0) {
            "Backend coordinator is healthy. Configure an upstream playback provider on the server to enable streaming, and save this URL under Primary Cloud Playback API URL."
        } else {
            "CineVault Node.js coordinator is reachable and healthy."
        }
        return ServerDiagnostics(
            reachable = true,
            statusCode = statusCode,
            latencyMs = latencyMs,
            serverTitle = "CineVault Cloud Playback API",
            detectedRoutes = routes,
            summary = summary,
            hint = hint
        )
    }

    suspend fun fetchHomeFeed(config: ServerConfig): Result<HomeFeed> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Server URL is not configured." }
            val url = "${config.normalizedBaseUrl}${config.endpoints.homePath}"
            val response = executeRawGet(url, config.authToken)
            if (response.code !in 200..299) {
                throw IOException("Home feed request failed (HTTP ${response.code})")
            }
            parseHomeFeed(response.body, config.normalizedBaseUrl)
        }
    }

    suspend fun searchMedia(
        config: ServerConfig,
        query: String,
        typeFilter: MediaType? = null
    ): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Server URL is not configured." }
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val base = config.normalizedBaseUrl
            val searchPath = config.endpoints.searchPath

            // Try common FastAPI query parameter names cleanly (q -> keyword -> query)
            val paramNames = listOf("q", "keyword", "query")
            var lastResponse: RawHttpResponse? = null
            for (param in paramNames) {
                val url = "$base$searchPath?$param=$encoded"
                val resp = executeRawGet(url, config.authToken)
                lastResponse = resp
                if (resp.code in 200..299) {
                    val items = parseMediaItemList(resp.body, base)
                    return@runCatching if (typeFilter != null) {
                        items.filter { it.mediaType == typeFilter }
                    } else {
                        items
                    }
                }
                if (resp.code != 422 && resp.code != 400) break
            }
            throw IOException("Search failed (HTTP ${lastResponse?.code ?: 0})")
        }
    }

    suspend fun fetchMediaDetail(
        config: ServerConfig,
        subjectId: String,
        fallbackItem: MediaItem? = null
    ): Result<MediaDetail> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Server URL is not configured." }
            val base = config.normalizedBaseUrl
            val encodedId = URLEncoder.encode(subjectId, "UTF-8")

            val detailResp = executeWithPathOrQueryFallback(
                base = base,
                path = config.endpoints.detailPath,
                subjectId = encodedId,
                token = config.authToken
            )
            if (detailResp.code !in 200..299) {
                throw IOException("Detail request failed (HTTP ${detailResp.code})")
            }
            var detail = parseMediaDetail(detailResp.body, subjectId, base, fallbackItem)

            // If seasons are empty and item looks like a series, fetch /episodes endpoint
            if (detail.seasons.isEmpty() && detail.item.mediaType == MediaType.SERIES) {
                val epResp = runCatching {
                    executeWithPathOrQueryFallback(
                        base = base,
                        path = config.endpoints.episodesPath,
                        subjectId = encodedId,
                        token = config.authToken
                    )
                }.getOrNull()
                if (epResp != null && epResp.code in 200..299) {
                    val parsedSeasons = parseSeasons(epResp.body, base)
                    if (parsedSeasons.isNotEmpty()) {
                        detail = detail.copy(seasons = parsedSeasons)
                    }
                }
            }
            detail
        }
    }

    suspend fun resolveStreamBundle(
        config: ServerConfig,
        subjectId: String,
        season: Int,
        episode: Int
    ): Result<StreamBundle> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isConfigured) { "Server URL is not configured." }
            val base = config.normalizedBaseUrl
            val encodedId = URLEncoder.encode(subjectId, "UTF-8")
            val querySuffix = buildString {
                if (season > 0) append("season=$season")
                if (episode > 0) {
                    if (isNotEmpty()) append("&")
                    append("episode=$episode")
                }
            }

            coroutineScope {
                val streamDeferred = async {
                    val primary = fetchStreamCandidate(base, config.endpoints.streamPath, encodedId, querySuffix, config.authToken)
                    if (primary.code in 200..299) primary
                    else if (config.endpoints.streamPath != "/play") {
                        fetchStreamCandidate(base, "/play", encodedId, querySuffix, config.authToken)
                    } else primary
                }
                val subtitlesDeferred = async {
                    runCatching {
                        fetchStreamCandidate(base, config.endpoints.subtitlesPath, encodedId, querySuffix, config.authToken)
                    }.getOrNull()
                }

                val streamResp = streamDeferred.await()
                if (streamResp.code !in 200..299) {
                    throw IOException("Stream resolution failed (HTTP ${streamResp.code})")
                }
                val parsed = parseStreamBundle(
                    rawJson = streamResp.body,
                    subjectId = subjectId,
                    baseUrl = base
                )
                val subResp = subtitlesDeferred.await()
                val extraSubs = if (subResp != null && subResp.code in 200..299) {
                    parseSubtitleTracks(subResp.body, base)
                } else {
                    emptyList()
                }
                val mergedSubs = (parsed.subtitles + extraSubs).distinctBy { it.url }
                if (parsed.sources.isEmpty()) {
                    throw IOException("No playable stream URLs were returned by your FastAPI server.")
                }
                parsed.copy(subtitles = mergedSubs)
            }
        }
    }

    fun applyRoutingMode(
        source: StreamSource,
        config: ServerConfig,
        overrideMode: StreamRoutingMode? = null
    ): String {
        val mode = overrideMode ?: config.routingMode
        val rawUrl = resolveAbsoluteUrl(source.url, config.normalizedBaseUrl)
        if (mode == StreamRoutingMode.DIRECT) return rawUrl
        // Avoid double-wrapping URLs already routed through proxy-media or play-compat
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
        val resp = executeRawGet(pathUrl, token)
        if (resp.code in 200..299) return resp
        if (resp.code == 404 || resp.code == 422) {
            val queryUrl = buildString {
                append("$base$path?subject_id=$encodedId")
                if (querySuffix.isNotBlank()) append("&$querySuffix")
            }
            return executeRawGet(queryUrl, token)
        }
        return resp
    }

    private fun executeWithPathOrQueryFallback(
        base: String,
        path: String,
        subjectId: String,
        token: String
    ): RawHttpResponse {
        val pathResp = executeRawGet("$base$path/$subjectId", token)
        if (pathResp.code in 200..299) return pathResp
        if (pathResp.code == 404 || pathResp.code == 422) {
            val queryResp = executeRawGet("$base$path?subject_id=$subjectId", token)
            if (queryResp.code in 200..299) return queryResp
            return executeRawGet("$base$path?id=$subjectId", token)
        }
        return pathResp
    }

    private data class RawHttpResponse(val code: Int, val body: String)

    private fun executeRawGet(url: String, authToken: String): RawHttpResponse {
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

    // --- Resilient Multi-Shape FastAPI JSON Parsers ---

    private fun parseHomeFeed(rawJson: String, baseUrl: String): HomeFeed {
        val parsed = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull()
        val shelves = mutableListOf<MediaShelf>()
        var heroItem: MediaItem? = null

        when (parsed) {
            is JSONArray -> {
                val items = extractItemsFromArray(parsed, baseUrl)
                if (items.isNotEmpty()) {
                    heroItem = items.first()
                    shelves.add(MediaShelf("featured", "Featured Now", items))
                }
            }
            is JSONObject -> {
                val container = parsed.optJSONObject("data") ?: parsed

                // Look for explicit hero/banner array
                val bannerArray = firstArray(container, "banners", "banner", "hero", "featured")
                if (bannerArray != null) {
                    val banners = extractItemsFromArray(bannerArray, baseUrl)
                    if (banners.isNotEmpty()) {
                        heroItem = banners.first()
                    }
                } else {
                    container.optJSONObject("hero")?.let { heroItem = parseMediaItemObject(it, baseUrl) }
                }

                // Look for structured shelves/sections
                val sectionArrays = firstArray(
                    container,
                    "operatingList", "sections", "shelves", "categories", "rails", "lists"
                )
                if (sectionArrays != null) {
                    for (i in 0 until sectionArrays.length()) {
                        val sec = sectionArrays.optJSONObject(i) ?: continue
                        val secTitle = firstString(sec, "title", "name", "label", "category")
                            .ifBlank { "Curated #${i + 1}" }
                        val itemArr = firstArray(
                            sec,
                            "subjects", "subjectList", "items", "list", "movies", "series", "banner"
                        )
                        if (itemArr != null) {
                            val items = extractItemsFromArray(itemArr, baseUrl)
                            if (items.isNotEmpty()) {
                                if (heroItem == null) heroItem = items.first()
                                shelves.add(MediaShelf("shelf_$i", secTitle, items))
                            }
                        }
                    }
                }

                // Also inspect named category arrays directly on container (e.g., trending, movies, series)
                val namedShelves = listOf(
                    "trending" to "Trending Now",
                    "popular" to "Popular Picks",
                    "movies" to "Movies",
                    "series" to "TV Series",
                    "tv_series" to "TV Series",
                    "recent" to "Recently Added",
                    "top_rated" to "Top Rated",
                    "items" to "Discover",
                    "results" to "Discover"
                )
                for ((key, label) in namedShelves) {
                    val arr = container.optJSONArray(key)
                    if (arr != null) {
                        val items = extractItemsFromArray(arr, baseUrl)
                        if (items.isNotEmpty() && shelves.none { it.title.equals(label, ignoreCase = true) }) {
                            if (heroItem == null) heroItem = items.first()
                            shelves.add(MediaShelf(key, label, items))
                        }
                    }
                }
            }
        }

        if (heroItem == null) {
            heroItem = shelves.firstOrNull()?.items?.firstOrNull()
        }
        return HomeFeed(hero = heroItem, shelves = shelves)
    }

    private fun parseMediaItemList(rawJson: String, baseUrl: String): List<MediaItem> {
        val parsed = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull() ?: return emptyList()
        return when (parsed) {
            is JSONArray -> extractItemsFromArray(parsed, baseUrl)
            is JSONObject -> {
                val container = parsed.optJSONObject("data") ?: parsed
                val arr = firstArray(container, "items", "results", "subjects", "subjectList", "list", "data")
                if (arr != null) extractItemsFromArray(arr, baseUrl) else emptyList()
            }
            else -> emptyList()
        }
    }

    private fun parseMediaDetail(
        rawJson: String,
        requestedId: String,
        baseUrl: String,
        fallbackItem: MediaItem?
    ): MediaDetail {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: JSONObject()
        val container = root.optJSONObject("data") ?: root
        val subjectObj = container.optJSONObject("subject") ?: container

        val parsedItem = parseMediaItemObject(subjectObj, baseUrl)
        val mergedItem = MediaItem(
            subjectId = parsedItem?.subjectId?.ifBlank { requestedId } ?: requestedId,
            title = parsedItem?.title?.ifBlank { fallbackItem?.title.orEmpty() }
                ?: fallbackItem?.title.orEmpty().ifBlank { "Untitled" },
            posterUrl = parsedItem?.posterUrl?.ifBlank { fallbackItem?.posterUrl.orEmpty() }
                ?: fallbackItem?.posterUrl.orEmpty(),
            backdropUrl = parsedItem?.backdropUrl?.ifBlank { fallbackItem?.backdropUrl.orEmpty() }
                ?: fallbackItem?.backdropUrl.orEmpty(),
            mediaType = parsedItem?.mediaType ?: fallbackItem?.mediaType ?: MediaType.MOVIE,
            releaseYear = parsedItem?.releaseYear?.ifBlank { fallbackItem?.releaseYear.orEmpty() }
                ?: fallbackItem?.releaseYear.orEmpty(),
            rating = if ((parsedItem?.rating ?: 0.0) > 0.0) parsedItem!!.rating else (fallbackItem?.rating ?: 0.0),
            genres = parsedItem?.genres?.ifEmpty { fallbackItem?.genres.orEmpty() }
                ?: fallbackItem?.genres.orEmpty(),
            description = parsedItem?.description?.ifBlank { fallbackItem?.description.orEmpty() }
                ?: fallbackItem?.description.orEmpty(),
            qualityBadge = parsedItem?.qualityBadge?.ifBlank { fallbackItem?.qualityBadge.orEmpty() }
                ?: fallbackItem?.qualityBadge.orEmpty()
        )

        val durationSec = subjectObj.optInt("duration", 0)
        val durationLabel = when {
            durationSec > 3600 -> "${durationSec / 3600}h ${(durationSec % 3600) / 60}m"
            durationSec > 60 -> "${durationSec / 60}m"
            else -> firstString(subjectObj, "durationText", "runtime")
        }
        val country = firstString(subjectObj, "countryName", "country", "region")

        val castList = mutableListOf<String>()
        val starsArr = firstArray(container, "stars", "cast", "actors")
            ?: firstArray(subjectObj, "stars", "cast", "actors")
        if (starsArr != null) {
            for (i in 0 until starsArr.length()) {
                val entry = starsArr.opt(i)
                when (entry) {
                    is String -> if (entry.isNotBlank()) castList.add(entry)
                    is JSONObject -> {
                        val name = firstString(entry, "name", "actorName", "title")
                        if (name.isNotBlank()) castList.add(name)
                    }
                }
            }
        }

        val seasons = parseSeasonsFromObject(container, baseUrl)
            .ifEmpty { parseSeasonsFromObject(subjectObj, baseUrl) }
        val finalItem = if (seasons.isNotEmpty() && mergedItem.mediaType == MediaType.MOVIE) {
            mergedItem.copy(mediaType = MediaType.SERIES)
        } else {
            mergedItem
        }

        val relatedArr = firstArray(container, "related", "recommendations", "similar", "forYou")
        val related = if (relatedArr != null) extractItemsFromArray(relatedArr, baseUrl) else emptyList()

        return MediaDetail(
            item = finalItem,
            durationLabel = durationLabel,
            country = country,
            cast = castList.distinct().take(12),
            seasons = seasons,
            related = related.take(12)
        )
    }

    private fun parseSeasons(rawJson: String, baseUrl: String): List<SeasonGroup> {
        val parsed = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull() ?: return emptyList()
        return when (parsed) {
            is JSONObject -> parseSeasonsFromObject(parsed.optJSONObject("data") ?: parsed, baseUrl)
            is JSONArray -> parseEpisodesArrayIntoSeasons(parsed, baseUrl)
            else -> emptyList()
        }
    }

    private fun parseSeasonsFromObject(obj: JSONObject, baseUrl: String): List<SeasonGroup> {
        val resourceObj = obj.optJSONObject("resource") ?: obj
        val seasonsArr = firstArray(resourceObj, "seasons", "seasonList")
        if (seasonsArr != null && seasonsArr.length() > 0) {
            val groups = mutableListOf<SeasonGroup>()
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                val seasonNum = sObj.optInt("se", sObj.optInt("season", sObj.optInt("seasonNumber", i + 1)))
                    .coerceAtLeast(1)
                val label = firstString(sObj, "title", "name").ifBlank { "Season $seasonNum" }
                val epArr = firstArray(sObj, "episodes", "episodeList", "items")
                val episodes = if (epArr != null && epArr.length() > 0) {
                    parseEpisodesList(epArr, seasonNum, baseUrl)
                } else {
                    val maxEp = sObj.optInt("maxEp", sObj.optInt("episodeCount", sObj.optInt("totalEpisodes", 0)))
                    if (maxEp > 0) {
                        (1..maxEp).map { epNum ->
                            EpisodeItem(
                                seasonNumber = seasonNum,
                                episodeNumber = epNum,
                                title = "Episode $epNum"
                            )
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
        if (flatEps != null && flatEps.length() > 0) {
            return parseEpisodesArrayIntoSeasons(flatEps, baseUrl)
        }
        return emptyList()
    }

    private fun parseEpisodesArrayIntoSeasons(arr: JSONArray, baseUrl: String): List<SeasonGroup> {
        val eps = parseEpisodesList(arr, defaultSeason = 1, baseUrl = baseUrl)
        return eps.groupBy { it.seasonNumber }
            .toSortedMap()
            .map { (se, list) ->
                SeasonGroup(
                    seasonNumber = se,
                    label = "Season $se",
                    episodes = list.sortedBy { it.episodeNumber }
                )
            }
    }

    private fun parseEpisodesList(arr: JSONArray, defaultSeason: Int, baseUrl: String): List<EpisodeItem> {
        val result = mutableListOf<EpisodeItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val se = obj.optInt("season", obj.optInt("se", obj.optInt("seasonNumber", defaultSeason)))
                .coerceAtLeast(1)
            val ep = obj.optInt("episode", obj.optInt("ep", obj.optInt("episodeNumber", i + 1)))
                .coerceAtLeast(1)
            val title = firstString(obj, "title", "name", "episodeTitle")
                .ifBlank { "Episode $ep" }
            val overview = firstString(obj, "overview", "description", "synopsis")
            val thumb = resolveAbsoluteUrl(
                firstString(obj, "thumbnail", "cover", "stillUrl", "image", "img"),
                baseUrl
            )
            val durRaw = obj.optInt("duration", obj.optInt("runtime", 0))
            val durMin = if (durRaw > 300) durRaw / 60 else durRaw
            result.add(
                EpisodeItem(
                    seasonNumber = se,
                    episodeNumber = ep,
                    title = title,
                    overview = overview,
                    thumbnailUrl = thumb,
                    durationMinutes = durMin,
                    episodeId = firstString(obj, "id", "episodeId")
                )
            )
        }
        return result
    }

    private fun parseStreamBundle(rawJson: String, subjectId: String, baseUrl: String): StreamBundle {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: JSONObject()
        val container = root.optJSONObject("data") ?: root
        val sources = mutableListOf<StreamSource>()

        val globalHeaders = parseHeadersMap(container.optJSONObject("headers") ?: root.optJSONObject("headers"))

        val streamsArr = firstArray(container, "streams", "sources", "downloads", "urls", "qualities", "list")
        if (streamsArr != null) {
            for (i in 0 until streamsArr.length()) {
                val obj = streamsArr.optJSONObject(i) ?: continue
                val url = firstString(obj, "url", "playUrl", "streamUrl", "src", "link")
                if (url.isBlank()) continue
                val quality = firstString(obj, "resolutions", "resolution", "quality", "label", "definition")
                    .ifBlank {
                        val height = obj.optInt("height", 0)
                        if (height > 0) "${height}p" else "Source ${i + 1}"
                    }
                val format = firstString(obj, "format", "codec", "type")
                val sizeLabel = firstString(obj, "size", "sizeText")
                val itemHeaders = globalHeaders + parseHeadersMap(obj.optJSONObject("headers"))
                sources.add(
                    StreamSource(
                        url = resolveAbsoluteUrl(url, baseUrl),
                        qualityLabel = normalizeQualityLabel(quality),
                        format = format,
                        headers = itemHeaders,
                        sizeLabel = sizeLabel
                    )
                )
            }
        }

        // Single direct URL field fallback
        val directUrl = firstString(container, "url", "playUrl", "streamUrl", "hls", "dash", "mp4")
        if (directUrl.isNotBlank() && sources.none { it.url == resolveAbsoluteUrl(directUrl, baseUrl) }) {
            sources.add(
                StreamSource(
                    url = resolveAbsoluteUrl(directUrl, baseUrl),
                    qualityLabel = firstString(container, "quality", "resolution").ifBlank { "Auto" },
                    format = firstString(container, "format", "type"),
                    headers = globalHeaders
                )
            )
        }

        val subs = parseSubtitleTracks(rawJson, baseUrl)
        val sortedSources = sources.distinctBy { it.url }.sortedByDescending { qualityRank(it.qualityLabel) }
        return StreamBundle(
            subjectId = subjectId,
            sources = sortedSources,
            subtitles = subs
        )
    }

    private fun parseSubtitleTracks(rawJson: String, baseUrl: String): List<SubtitleTrack> {
        val parsed = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull() ?: return emptyList()
        val arr = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> {
                val container = parsed.optJSONObject("data") ?: parsed
                firstArray(container, "subtitles", "captions", "tracks", "items", "list")
            }
            else -> null
        } ?: return emptyList()

        val tracks = mutableListOf<SubtitleTrack>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = firstString(obj, "url", "src", "file", "link", "subtitleUrl")
            if (url.isBlank()) continue
            val lang = firstString(obj, "lan", "lang", "language", "code").ifBlank { "und" }
            val label = firstString(obj, "lanName", "label", "name", "languageName", "title")
                .ifBlank { lang.uppercase() }
            val absUrl = resolveAbsoluteUrl(url, baseUrl)
            val mimeType = when {
                absUrl.contains(".vtt", ignoreCase = true) -> "text/vtt"
                absUrl.contains(".ass", ignoreCase = true) || absUrl.contains(".ssa", ignoreCase = true) -> "text/x-ssa"
                else -> "application/x-subrip"
            }
            tracks.add(
                SubtitleTrack(
                    id = firstString(obj, "id").ifBlank { "sub_$i" },
                    language = lang,
                    label = label,
                    url = absUrl,
                    mimeType = mimeType
                )
            )
        }
        return tracks.distinctBy { it.url }
    }

    private fun extractItemsFromArray(arr: JSONArray, baseUrl: String): List<MediaItem> {
        val list = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parseMediaItemObject(obj, baseUrl)?.let { list.add(it) }
        }
        return list.distinctBy { it.subjectId }
    }

    private fun parseMediaItemObject(obj: JSONObject, baseUrl: String): MediaItem? {
        val nested = obj.optJSONObject("subject") ?: obj
        val id = firstString(nested, "subjectId", "subject_id", "id", "mediaId")
        val title = firstString(nested, "title", "name", "subjectTitle")
        if (id.isBlank() || title.isBlank()) return null

        val coverObj = nested.optJSONObject("cover")
        val posterRaw = firstString(nested, "poster", "posterUrl", "coverUrl", "image", "img")
            .ifBlank { coverObj?.let { firstString(it, "url", "src") }.orEmpty() }
        val backdropObj = nested.optJSONObject("stills") ?: nested.optJSONObject("backdrop")
        val backdropRaw = firstString(nested, "backdrop", "backdropUrl", "bannerUrl", "stillUrl")
            .ifBlank { backdropObj?.let { firstString(it, "url", "src") }.orEmpty() }
            .ifBlank { posterRaw }

        val typeRaw = firstString(nested, "mediaType", "media_type", "type", "subjectType", "category")
        val typeInt = nested.optInt("subjectType", -1)
        val mediaType = when {
            typeInt == 2 -> MediaType.SERIES
            typeInt == 1 -> MediaType.MOVIE
            else -> MediaType.fromRaw(typeRaw)
        }

        val yearRaw = firstString(nested, "releaseDate", "release_date", "year", "releaseYear")
        val year = Regex("(19|20)\\d{2}").find(yearRaw)?.value ?: yearRaw.take(4)

        val rating = nested.optDouble("imdbRatingValue", Double.NaN).takeIf { !it.isNaN() }
            ?: nested.optDouble("rating", Double.NaN).takeIf { !it.isNaN() }
            ?: nested.optDouble("score", Double.NaN).takeIf { !it.isNaN() }
            ?: firstString(nested, "imdbRatingValue", "rating", "score").toDoubleOrNull()
            ?: 0.0

        val genres = mutableListOf<String>()
        val genreRaw = nested.opt("genre") ?: nested.opt("genres")
        when (genreRaw) {
            is String -> genres.addAll(genreRaw.split(",", "/").map { it.trim() }.filter { it.isNotBlank() })
            is JSONArray -> {
                for (g in 0 until genreRaw.length()) {
                    val v = genreRaw.optString(g).trim()
                    if (v.isNotBlank()) genres.add(v)
                }
            }
        }

        val description = firstString(nested, "description", "overview", "synopsis", "intro", "plot")
        val quality = firstString(nested, "quality", "resolution", "badge")

        return MediaItem(
            subjectId = id,
            title = title,
            posterUrl = resolveAbsoluteUrl(posterRaw, baseUrl),
            backdropUrl = resolveAbsoluteUrl(backdropRaw, baseUrl),
            mediaType = mediaType,
            releaseYear = year,
            rating = rating.coerceIn(0.0, 10.0),
            genres = genres.take(5),
            description = description,
            qualityBadge = quality
        )
    }

    private fun parseHeadersMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (v.isNotBlank()) map[k] = v
        }
        return map
    }

    private fun firstArray(obj: JSONObject, vararg keys: String): JSONArray? {
        for (k in keys) {
            val arr = obj.optJSONArray(k)
            if (arr != null && arr.length() > 0) return arr
        }
        return null
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!obj.isNull(k)) {
                val raw = obj.optString(k, "").trim()
                if (raw.isNotBlank() && raw != "null") return raw
            }
        }
        return ""
    }

    private fun resolveAbsoluteUrl(raw: String, baseUrl: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "${baseUrl.trimEnd('/')}$trimmed"
            else -> "${baseUrl.trimEnd('/')}/$trimmed"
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

    private fun qualityRank(label: String): Int = when {
        label.contains("4K", ignoreCase = true) || label.contains("2160") -> 2160
        label.contains("1080") -> 1080
        label.contains("720") -> 720
        label.contains("480") -> 480
        label.contains("360") -> 360
        else -> 500
    }
}
