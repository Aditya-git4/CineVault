package com.example

import com.example.data.model.CatalogueCategory
import com.example.data.model.DiscoverFilter
import com.example.data.model.MediaType
import com.example.data.model.ServerConfig
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackRepository
import com.example.data.provider.TmdbProviderAdapter
import com.example.data.remote.MovieBoxApiClient
import com.example.data.remote.OperationType
import com.example.data.remote.formatFirestoreUserMessage
import com.example.data.remote.handleFirestoreError
import com.example.ui.navigation.AdminRoute
import com.example.ui.navigation.DetailRoute
import com.example.ui.navigation.HomeRoute
import com.example.ui.navigation.LibraryRoute
import com.example.ui.navigation.PlayerRoute
import com.example.ui.navigation.SearchRoute
import com.example.ui.navigation.ServerRoute
import com.google.firebase.firestore.FirebaseFirestoreException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class FunctionalIntegrityAuditTest {

    @Test
    fun nodeBackendConnection_probesPlaybackHealthAndDoesNotFailWithHome404() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        // Simulate real CineVault Node.js coordinator: /home and /openapi.json return 404,
        // while /health and /api/playback/health return HTTP 200 JSON.
        server.createContext("/home") { ex ->
            val body = """{"error":"Not found"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/openapi.json") { ex ->
            val body = """{"error":"Not found"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(404, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/playback/health") { ex ->
            val body = """
                {
                  "backendStatus": "ok",
                  "status": "unconfigured",
                  "firebaseReady": true,
                  "upstreamConfigured": false,
                  "checkedAt": "2026-11-29T07:00:00.000Z",
                  "metadataProviders": { "TMDB": true, "ANILIST": true, "JIKAN": true, "STREAMX": false },
                  "providers": [
                    { "id": "moviebox", "name": "MovieBox", "configured": false, "enabled": false, "healthy": false, "message": "MOVIEBOX_BASE_URL not set" },
                    { "id": "tui", "name": "MovieBox-TUI", "configured": false, "enabled": false, "healthy": false, "message": "TUI_PROVIDER_ENABLED is false" }
                  ]
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        server.start()
        try {
            val apiClient = MovieBoxApiClient(OkHttpClient())
            val diagnostics = apiClient.testConnection(ServerConfig(baseUrl = baseUrl))

            assertEquals(true, diagnostics.reachable)
            assertEquals(200, diagnostics.statusCode)
            assertFalse(
                "Must never report /home 404 for CineVault Node.js backend",
                diagnostics.summary.contains("404") || diagnostics.hint.contains("/home")
            )
            assertTrue(diagnostics.detectedRoutes.contains("/api/playback/health"))
            assertTrue(diagnostics.detectedRoutes.any { it.contains("Firebase: Connected") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cloudHealthCheck_retriesTransient503AndFallsBackToHealthEndpoint() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val playbackHealthAttempts = AtomicInteger(0)

        server.createContext("/api/playback/health") { ex ->
            val attempt = playbackHealthAttempts.incrementAndGet()
            val (code, body) = if (attempt == 1) {
                503 to """{"error":"Starting up"}"""
            } else {
                404 to """{"error":"Legacy coordinator"}"""
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/health") { ex ->
            val bytes = """
                {
                  "status": "ok",
                  "service": "cinevault-backend",
                  "firebaseReady": true,
                  "firebase": { "mode": "connected" },
                  "metadataProviders": { "TMDB": true, "ANILIST": true, "JIKAN": true }
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.start()
        try {
            val provider = MovieBoxPlaybackProvider(OkHttpClient())
            val invalid = provider.fetchCloudHealth("not-a-valid-url")
            assertFalse(invalid.reachable)
            assertTrue(invalid.summary.contains("Invalid", ignoreCase = true))

            val report = provider.fetchCloudHealth(baseUrl)
            assertTrue("Should retry 503 and fall back to /health", report.reachable)
            assertEquals(2, playbackHealthAttempts.get())
            assertTrue(report.firebaseReady)
            assertEquals(true, report.metadataProviders["TMDB"])
            assertTrue(report.summary.contains("connected", ignoreCase = true))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun playbackSources_handles503AuthUnavailableAnd429RateLimitWithoutCrashing() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/api/playback/sources/tmdb_movie_503") { ex ->
            val bytes = """{"status":"PROVIDER_UNAVAILABLE","error":"Firebase authentication service is unavailable."}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(503, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/playback/sources/tmdb_movie_429") { ex ->
            val bytes = """{"error":"Rate limit exceeded.","retryAfterSec":30}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Retry-After", "30")
            ex.sendResponseHeaders(429, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.start()
        try {
            val repo = PlaybackRepository(
                playbackProvider = MovieBoxPlaybackProvider(OkHttpClient()),
                idTokenProvider = { "valid_token" }
            )
            val cfg = ServerConfig(workerBaseUrl = baseUrl)

            val out503 = repo.resolveFreshStreams(
                canonicalMediaId = "tmdb_movie_503",
                movieboxSubjectIdHint = "",
                seasonNumber = 0,
                episodeNumber = 0,
                mediaType = MediaType.MOVIE,
                configOverride = cfg
            )
            assertEquals(PlaybackAvailabilityState.PROVIDER_UNAVAILABLE, out503.state)
            assertTrue(out503.message.contains("unavailable", ignoreCase = true))

            val out429 = repo.resolveFreshStreams(
                canonicalMediaId = "tmdb_movie_429",
                movieboxSubjectIdHint = "",
                seasonNumber = 0,
                episodeNumber = 0,
                mediaType = MediaType.MOVIE,
                configOverride = cfg
            )
            assertEquals(PlaybackAvailabilityState.PROVIDER_UNAVAILABLE, out429.state)
            assertTrue(out429.detailHint.contains("30 seconds"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun tmdbAdapter_handlesValidHttp401Http500AndMalformedJsonGracefully() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val mode = AtomicInteger(0)

        server.createContext("/discover/movie") { ex ->
            val (code, body) = when (mode.get()) {
                0 -> 200 to """
                    {
                      "page": 1,
                      "total_pages": 2,
                      "results": [
                        {
                          "id": 27205,
                          "title": "Inception",
                          "release_date": "2010-07-16",
                          "original_language": "en",
                          "vote_average": 8.4,
                          "popularity": 120.5,
                          "poster_path": "/inception.jpg"
                        }
                      ]
                    }
                """.trimIndent()
                1 -> 401 to """{"status_code":7,"status_message":"Invalid API key"}"""
                2 -> 500 to """{"status_message":"Internal server error"}"""
                else -> 200 to "{ malformed json <<<"
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.start()
        try {
            val adapter = TmdbProviderAdapter(
                okHttpClient = OkHttpClient(),
                apiKeyProvider = { "test_api_key" },
                readTokenProvider = { "" },
                baseUrl = baseUrl
            )
            val filter = DiscoverFilter(category = CatalogueCategory.MOVIES)

            // 1. Valid 200 response
            mode.set(0)
            val valid = adapter.discover(filter, page = 1)
            assertTrue(valid.isSuccess)
            assertEquals(1, valid.getOrThrow().items.size)
            assertEquals("Inception", valid.getOrThrow().items.first().title)

            // 2. HTTP 401 invalid credentials
            mode.set(1)
            val unauthorized = adapter.discover(filter, page = 1)
            assertTrue(unauthorized.isFailure)
            assertTrue(unauthorized.exceptionOrNull()?.message.orEmpty().contains("401"))

            // 3. HTTP 500 server error
            mode.set(2)
            val serverErr = adapter.discover(filter, page = 1)
            assertTrue(serverErr.isFailure)
            assertTrue(serverErr.exceptionOrNull()?.message.orEmpty().contains("500"))

            // 4. Malformed JSON response handled cleanly via Result.failure
            mode.set(3)
            val malformed = adapter.discover(filter, page = 1)
            assertTrue(malformed.isFailure)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun firestoreErrorHandler_handlesGenericErrorsCleanlyWithoutFirebaseInitialization() {
        val genericError = IllegalStateException("Network connection reset while reading watchlist")
        assertEquals(
            "Network connection reset while reading watchlist",
            formatFirestoreUserMessage(genericError)
        )
        assertEquals(
            "Fallback sync error",
            formatFirestoreUserMessage(RuntimeException(), fallback = "Fallback sync error")
        )

        // handleFirestoreError must not crash even when FirebaseApp is not initialized on JVM
        val loggedJson = handleFirestoreError(genericError, OperationType.GET, "users/u1/watchlist")
        assertTrue(loggedJson.contains("users/u1/watchlist"))
        assertTrue(loggedJson.contains("Network connection reset"))
    }

    @Test
    fun navigationRoutes_serializeAndDeserializeAllDestinationsCleanly() {
        val json = Json { ignoreUnknownKeys = true }

        val detail = DetailRoute(subjectId = "tmdb_movie_27205")
        assertEquals(detail, json.decodeFromString<DetailRoute>(json.encodeToString(detail)))

        val player = PlayerRoute(
            canonicalMediaId = "tmdb_movie_27205",
            movieboxSubjectId = "",
            title = "Inception",
            posterUrl = "https://image.tmdb.org/t/p/w500/p.jpg",
            backdropUrl = "https://image.tmdb.org/t/p/w780/b.jpg",
            mediaType = MediaType.MOVIE.wireValue,
            seasonNumber = 0,
            episodeNumber = 0,
            episodeTitle = "",
            totalEpisodesInSeason = 0,
            resumePositionMs = 45_000L
        )
        assertEquals(player, json.decodeFromString<PlayerRoute>(json.encodeToString(player)))

        // Top-level object routes serialize cleanly without empty/null crashes
        assertEquals(HomeRoute, json.decodeFromString<HomeRoute>(json.encodeToString(HomeRoute)))
        assertEquals(SearchRoute, json.decodeFromString<SearchRoute>(json.encodeToString(SearchRoute)))
        assertEquals(LibraryRoute, json.decodeFromString<LibraryRoute>(json.encodeToString(LibraryRoute)))
        assertEquals(ServerRoute, json.decodeFromString<ServerRoute>(json.encodeToString(ServerRoute)))
        assertEquals(AdminRoute, json.decodeFromString<AdminRoute>(json.encodeToString(AdminRoute)))
    }
}
