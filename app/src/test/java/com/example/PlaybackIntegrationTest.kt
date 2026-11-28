package com.example

import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ProviderId
import com.example.data.model.ServerConfig
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.MovieBoxSubjectMatcher
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackRepository
import com.example.data.playback.StreamFormat
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class PlaybackIntegrationTest {

    @Test
    fun movieBoxIdValidator_rejectsTmdbAndAniListIds() {
        assertFalse(MovieBoxSubjectMatcher.isValidMovieBoxSubjectId("tmdb_movie_550"))
        assertFalse(MovieBoxSubjectMatcher.isValidMovieBoxSubjectId("anilist_anime_21"))
        assertFalse(MovieBoxSubjectMatcher.isValidMovieBoxSubjectId("imdb_tt0137523"))
        assertNull(MovieBoxSubjectMatcher.extractRawMovieBoxId("tmdb_series_1396"))
        assertEquals("987654321", MovieBoxSubjectMatcher.extractRawMovieBoxId("moviebox_movie_987654321"))
        assertEquals("mb-sub-42", MovieBoxSubjectMatcher.extractRawMovieBoxId("mb-sub-42"))
    }

    @Test
    fun unreleasedDetector_identifiesFutureDatesAndStatuses() {
        assertTrue(MovieBoxSubjectMatcher.isUnreleased("2099-07-15", "2099", "Released", todayIsoDate = "2026-11-28"))
        assertTrue(MovieBoxSubjectMatcher.isUnreleased("", "", "UPCOMING", todayIsoDate = "2026-11-28"))
        assertTrue(MovieBoxSubjectMatcher.isUnreleased("", "2028", "", todayIsoDate = "2026-11-28"))
        assertFalse(MovieBoxSubjectMatcher.isUnreleased("2010-07-16", "2010", "Released", todayIsoDate = "2026-11-28"))
    }

    @Test
    fun subjectMatcher_selectsExactMatchAndRejectsWrongYearOrType() {
        val target = MediaItem(
            subjectId = "tmdb_movie_27205",
            title = "Inception",
            releaseYear = "2010",
            mediaType = MediaType.MOVIE,
            primaryProvider = ProviderId.TMDB
        )
        val candidates = listOf(
            MediaItem(subjectId = "mb_series_1", title = "Inception", releaseYear = "2010", mediaType = MediaType.SERIES),
            MediaItem(subjectId = "mb_wrong_yr", title = "Inception", releaseYear = "2022", mediaType = MediaType.MOVIE),
            MediaItem(subjectId = "mb_real_27205", title = "Inception", releaseYear = "2010", mediaType = MediaType.MOVIE)
        )
        val matched = MovieBoxSubjectMatcher.selectUnambiguousMatch(target, candidates = candidates)
        assertNotNull(matched)
        assertEquals("mb_real_27205", matched!!.movieboxSubjectId)
    }

    @Test
    fun streamFormatDetection_classifiesSupportedAndUnsupportedFormats() {
        assertEquals(StreamFormat.HLS, StreamFormat.detect("https://cdn.example.com/hls/master.m3u8?token=abc"))
        assertEquals(StreamFormat.DASH, StreamFormat.detect("https://cdn.example.com/dash/manifest.mpd"))
        assertEquals(StreamFormat.MP4, StreamFormat.detect("https://cdn.example.com/video/movie_1080p.mp4"))
        assertEquals(StreamFormat.UNSUPPORTED, StreamFormat.detect("magnet:?xt=urn:btih:123456"))
        assertFalse(StreamFormat.UNSUPPORTED.supportedByMedia3)
        assertTrue(StreamFormat.HLS.supportedByMedia3)
    }

    @Test
    fun endToEndPlaybackResolution_againstLocalMockMovieBoxServer() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/search") { ex ->
            val body = """
                {
                  "items": [
                    {
                      "subjectId": "mb_88421",
                      "title": "Interstellar",
                      "releaseDate": "2014-11-07",
                      "subjectType": 1
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/detail-v2/mb_88421") { ex ->
            val body = """
                {
                  "subject": {
                    "subjectId": "mb_88421",
                    "title": "Interstellar",
                    "hasResource": true
                  },
                  "languages": [
                    { "id": "en", "label": "English (Original)", "subjectId": "mb_88421", "isDub": false },
                    { "id": "hi", "label": "Hindi Dub", "subjectId": "mb_88421_hi", "isDub": true }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/play-info-v2/mb_88421") { ex ->
            val body = """
                {
                  "streams": [
                    {
                      "id": "st_1080",
                      "url": "https://cdn.example.com/interstellar/1080p.m3u8",
                      "quality": "1080p",
                      "format": "HLS",
                      "headers": { "Referer": "https://moviebox.example/" }
                    },
                    {
                      "id": "st_720",
                      "url": "https://cdn.example.com/interstellar/720p.mp4",
                      "quality": "720p",
                      "format": "MP4"
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/subtitles/mb_88421") { ex ->
            val body = """
                {
                  "captions": [
                    {
                      "id": "sub_en",
                      "lan": "en",
                      "lanName": "English",
                      "url": "https://cdn.example.com/subs/interstellar_en.vtt"
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.start()
        try {
            val provider = MovieBoxPlaybackProvider(OkHttpClient())
            val repo = PlaybackRepository(playbackProvider = provider)
            val cfg = ServerConfig(baseUrl = baseUrl)

            val tmdbDetail = MediaDetail(
                item = MediaItem(
                    subjectId = "tmdb_movie_157336",
                    title = "Interstellar",
                    releaseDate = "2014-11-05",
                    releaseYear = "2014",
                    mediaType = MediaType.MOVIE,
                    primaryProvider = ProviderId.TMDB
                ),
                status = "Released"
            )

            // 1. Check availability resolves TMDB -> MovieBox subject ID & probes real streams
            val availability = repo.checkAvailability(tmdbDetail, cfg)
            assertEquals(PlaybackAvailabilityState.AVAILABLE, availability.state)
            assertEquals("mb_88421", availability.movieboxSubjectId)
            assertTrue(availability.isPlayable)
            assertEquals("1080p", availability.bestQualityLabel)
            assertEquals(2, availability.availableLanguages.size)

            // 2. Fresh stream resolution returns both qualities + English VTT subtitle
            val fresh = repo.resolveFreshStreams(
                canonicalMediaId = "tmdb_movie_157336",
                movieboxSubjectIdHint = availability.movieboxSubjectId,
                seasonNumber = 0,
                episodeNumber = 0,
                configOverride = cfg
            )
            assertEquals(PlaybackAvailabilityState.AVAILABLE, fresh.state)
            assertNotNull(fresh.bundle)
            assertEquals(2, fresh.bundle!!.playableSources.size)
            assertEquals(StreamFormat.HLS, fresh.bundle!!.playableSources.first().format)
            assertEquals(1, fresh.bundle!!.subtitles.size)
            assertEquals("English", fresh.bundle!!.subtitles.first().label)

            // 3. Unreleased title short-circuits to NOT_RELEASED without calling MovieBox
            val unreleased = MediaDetail(
                item = MediaItem(
                    subjectId = "tmdb_movie_999999",
                    title = "Future Blockbuster",
                    releaseDate = "2099-12-25",
                    releaseYear = "2099",
                    mediaType = MediaType.MOVIE
                ),
                status = "In Production"
            )
            val futureResult = repo.checkAvailability(unreleased, cfg)
            assertEquals(PlaybackAvailabilityState.NOT_RELEASED, futureResult.state)
            assertFalse(futureResult.isPlayable)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unifiedCloudPlaybackApi_healthMultiProviderAndDrmRejection() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val workerUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/api/playback/health") { ex ->
            val body = """
                {
                  "backendStatus": "ok",
                  "status": "healthy",
                  "firebaseReady": true,
                  "checkedAt": "2026-11-28T10:00:00.000Z",
                  "metadataProviders": { "TMDB": true, "ANILIST": true, "JIKAN": true, "STREAMX": false },
                  "providers": [
                    { "id": "moviebox", "name": "MovieBox", "supportedMediaTypes": ["MOVIE", "SERIES", "ANIME"], "configured": true, "enabled": true, "healthy": true, "latencyMs": 42, "message": "OK" },
                    { "id": "aniflow", "name": "AniFlow", "supportedMediaTypes": ["ANIME"], "configured": true, "enabled": true, "healthy": true, "latencyMs": 55, "message": "OK" },
                    { "id": "hianime", "name": "HiAnime", "supportedMediaTypes": ["ANIME"], "configured": false, "enabled": false, "healthy": false, "message": "Disabled by default" }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/api/playback/availability/anilist_anime_154587") { ex ->
            val body = """
                {
                  "mediaId": "anilist_anime_154587",
                  "status": "AVAILABLE",
                  "provider": "AniFlow",
                  "bestQualityLabel": "1080p",
                  "availableQualities": ["1080p", "720p"],
                  "audioLanguages": ["Japanese (Sub)"],
                  "subtitleLanguages": ["English"],
                  "sources": [
                    {
                      "provider": "AniFlow",
                      "uri": "https://hls.aniflow.example/frieren/ep1.m3u8",
                      "format": "HLS",
                      "quality": "1080p",
                      "audioLanguage": "Japanese (Sub)",
                      "headers": { "Referer": "https://aniflow.example/" },
                      "introSkip": { "startSec": 85, "endSec": 175, "startMs": 85000, "endMs": 175000 }
                    }
                  ],
                  "subtitles": [
                    { "id": "sub_en", "language": "en", "label": "English", "url": "https://hls.aniflow.example/en.vtt", "mimeType": "text/vtt" }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/api/playback/availability/mx_drm_title") { ex ->
            val body = """
                {
                  "mediaId": "mx_drm_title",
                  "status": "DRM_PROTECTED",
                  "sources": [],
                  "message": "This title uses Widevine DRM and cannot be streamed directly."
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.start()
        try {
            val provider = MovieBoxPlaybackProvider(OkHttpClient())
            val repo = PlaybackRepository(playbackProvider = provider)
            val cfg = ServerConfig(workerBaseUrl = workerUrl)

            // 1. Verify /api/playback/health parsing
            val health = repo.checkBackendHealth(workerUrl)
            assertTrue(health.reachable)
            assertEquals("healthy", health.overallStatus)
            assertEquals(true, health.metadataProviders["TMDB"])
            assertEquals(3, health.playbackProviders.size)
            assertEquals(false, health.playbackProviders.first { it.id == "hianime" }.enabled)

            // 2. Verify non-MovieBox provider (AniFlow) availability + introSkip + isPlayable without movieboxId
            val animeDetail = MediaDetail(
                item = MediaItem(
                    subjectId = "anilist_anime_154587",
                    title = "Frieren: Beyond Journey's End",
                    releaseYear = "2023",
                    mediaType = MediaType.ANIME,
                    primaryProvider = ProviderId.ANILIST,
                    externalIds = com.example.data.model.ExternalIdSet(anilistId = "154587", malId = "52991")
                )
            )
            val avail = repo.checkAvailability(animeDetail, cfg)
            assertEquals(PlaybackAvailabilityState.AVAILABLE, avail.state)
            assertTrue(avail.isPlayable)
            assertEquals("AniFlow", avail.providerName)
            assertEquals(listOf("Japanese (Sub)"), avail.audioLanguages)
            assertEquals(listOf("English"), avail.subtitleLanguages)
            assertNotNull(avail.bundle)
            val src = avail.bundle!!.playableSources.first()
            assertTrue(src.hasIntroSkip)
            assertEquals(85_000L, src.introSkipStartMs)
            assertEquals(175_000L, src.introSkipEndMs)

            // 3. Verify DRM_PROTECTED is respected and never marked playable
            val drmDetail = MediaDetail(
                item = MediaItem(
                    subjectId = "mx_drm_title",
                    title = "DRM Protected Title",
                    releaseYear = "2024",
                    mediaType = MediaType.MOVIE
                )
            )
            val drmAvail = repo.checkAvailability(drmDetail, cfg)
            assertEquals(PlaybackAvailabilityState.DRM_PROTECTED, drmAvail.state)
            assertFalse(drmAvail.isPlayable)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cloudPlaybackBackend_distinguishesMissingUpstreamFromUnreachableBackend() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val workerUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/api/playback/health") { ex ->
            val body = """
                {
                  "backendStatus": "ok",
                  "status": "unconfigured",
                  "firebaseReady": false,
                  "upstreamConfigured": false,
                  "checkedAt": "2026-11-28T18:00:00.000Z",
                  "metadataProviders": { "TMDB": false, "ANILIST": true, "JIKAN": true, "STREAMX": false },
                  "providers": [
                    { "id": "moviebox", "name": "MovieBox", "supportedMediaTypes": ["MOVIE", "SERIES", "ANIME"], "configured": false, "enabled": false, "healthy": false, "message": "MOVIEBOX_BASE_URL not set" },
                    { "id": "mxplayer", "name": "MX Player", "supportedMediaTypes": ["MOVIE", "SERIES"], "configured": false, "enabled": false, "healthy": false, "message": "MXPLAYER_BASE_URL not set" },
                    { "id": "aniflow", "name": "AniFlow", "supportedMediaTypes": ["ANIME"], "configured": false, "enabled": false, "healthy": false, "message": "ANIFLOW_BASE_URL not set" },
                    { "id": "hianime", "name": "HiAnime", "supportedMediaTypes": ["ANIME"], "configured": false, "enabled": false, "healthy": false, "message": "HIANIME_BASE_URL not set (optional fallback)" }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.createContext("/api/playback/availability/tmdb_movie_550") { ex ->
            val body = """
                {
                  "mediaId": "tmdb_movie_550",
                  "status": "PROVIDER_UNAVAILABLE",
                  "sources": [],
                  "message": "No upstream playback providers are configured on the CineVault backend."
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.start()
        val provider = MovieBoxPlaybackProvider(OkHttpClient())
        val repo = PlaybackRepository(playbackProvider = provider)
        val detail = MediaDetail(
            item = MediaItem(
                subjectId = "tmdb_movie_550",
                title = "Fight Club",
                releaseDate = "1999-10-15",
                releaseYear = "1999",
                mediaType = MediaType.MOVIE,
                primaryProvider = ProviderId.TMDB
            ),
            status = "Released"
        )

        try {
            // 1. Health check shows backend reachable even when all 4 upstream providers are unconfigured
            val health = repo.checkBackendHealth(workerUrl)
            assertTrue(health.reachable)
            assertEquals("unconfigured", health.overallStatus)
            assertEquals(4, health.playbackProviders.size)
            assertTrue(health.playbackProviders.all { it.configured != true && it.healthy != true })
            assertEquals("MOVIEBOX_BASE_URL not set", health.playbackProviders.first { it.id == "moviebox" }.message)

            // 2. Availability check preserves backend's missing-upstream message instead of saying backend is unreachable
            val connectedMissingUpstream = repo.checkAvailability(detail, ServerConfig(workerBaseUrl = workerUrl))
            assertEquals(PlaybackAvailabilityState.PROVIDER_UNAVAILABLE, connectedMissingUpstream.state)
            assertFalse(connectedMissingUpstream.isPlayable)
            assertTrue(connectedMissingUpstream.message.contains("No upstream playback providers", ignoreCase = true))
            assertFalse(connectedMissingUpstream.message.contains("unreachable", ignoreCase = true))
        } finally {
            server.stop(0)
        }

        // 3. After server stops (closed port), backend is clearly reported as unreachable
        val deadHealth = repo.checkBackendHealth(workerUrl)
        assertFalse(deadHealth.reachable)
        val unreachable = repo.checkAvailability(detail, ServerConfig(workerBaseUrl = workerUrl))
        assertEquals(PlaybackAvailabilityState.PROVIDER_UNAVAILABLE, unreachable.state)
        assertTrue(unreachable.message.contains("unreachable", ignoreCase = true))
    }

    @Test
    fun primaryBackendFailure_automaticallyFailsOverToSecondaryBackend() = runBlocking {
        // Reserve a closed port to simulate an unreachable primary AWS EC2 backend
        val deadServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val deadPrimaryUrl = "http://127.0.0.1:${deadServer.address.port}"
        deadServer.stop(0)

        // Start healthy secondary backup backend
        val backupServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val backupUrl = "http://127.0.0.1:${backupServer.address.port}"

        backupServer.createContext("/api/playback/health") { ex ->
            val body = """
                {
                  "backendStatus": "ok",
                  "status": "healthy",
                  "firebaseReady": true,
                  "checkedAt": "2026-11-28T19:00:00.000Z",
                  "providers": [
                    { "id": "moviebox", "name": "MovieBox", "supportedMediaTypes": ["MOVIE", "SERIES"], "configured": true, "enabled": true, "healthy": true, "message": "OK" }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        backupServer.createContext("/api/playback/availability/tmdb_movie_27205") { ex ->
            val body = """
                {
                  "mediaId": "tmdb_movie_27205",
                  "status": "AVAILABLE",
                  "provider": "MovieBox",
                  "bestQualityLabel": "1080p",
                  "sources": [
                    {
                      "provider": "MovieBox",
                      "uri": "https://cdn.backup.example/inception_1080p.m3u8",
                      "format": "HLS",
                      "quality": "1080p"
                    }
                  ],
                  "subtitles": []
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        backupServer.start()
        try {
            val repo = PlaybackRepository(playbackProvider = MovieBoxPlaybackProvider(OkHttpClient()))

            // 1. Health check fails over seamlessly to secondary backend
            val health = repo.checkBackendHealthWithFailover(
                primaryWorkerUrl = deadPrimaryUrl,
                secondaryWorkerUrl = backupUrl
            )
            assertTrue(health.reachable)
            assertTrue(health.summary.contains("Failover secondary backend", ignoreCase = true))

            // 2. Availability fails over seamlessly when primary is unreachable
            val cfg = ServerConfig(
                workerBaseUrl = deadPrimaryUrl,
                secondaryWorkerBaseUrl = backupUrl
            )
            val detail = MediaDetail(
                item = MediaItem(
                    subjectId = "tmdb_movie_27205",
                    title = "Inception",
                    releaseDate = "2010-07-16",
                    releaseYear = "2010",
                    mediaType = MediaType.MOVIE,
                    primaryProvider = ProviderId.TMDB
                ),
                status = "Released"
            )
            val avail = repo.checkAvailability(detail, cfg)
            assertEquals(PlaybackAvailabilityState.AVAILABLE, avail.state)
            assertTrue(avail.isPlayable)
            assertEquals("MovieBox", avail.providerName)
        } finally {
            backupServer.stop(0)
        }
    }
}


