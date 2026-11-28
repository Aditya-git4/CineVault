package com.example

import com.example.data.model.MediaType
import com.example.data.model.ServerConfig
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackRepository
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRepositoryAuthTest {

    @Test
    fun resolveFreshStreams_forceRefreshesFirebaseTokenOn401AndSucceeds() = runTest {
        val seenAuthHeaders = mutableListOf<String?>()
        val refreshFlags = mutableListOf<Boolean>()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val auth = req.header("Authorization")
                seenAuthHeaders += auth

                val (code, body) = when (auth) {
                    "Bearer fresh_firebase_token" -> 200 to """
                        {
                          "status": "AVAILABLE",
                          "provider": "MovieBox",
                          "sources": [
                            {
                              "id": "src_1080",
                              "uri": "https://cdn.example/video_1080.m3u8",
                              "quality": "1080p",
                              "format": "HLS",
                              "supported": true,
                              "isDrmProtected": false
                            }
                          ],
                          "subtitles": []
                        }
                    """.trimIndent()
                    else -> 401 to """
                        {
                          "status": "AUTHENTICATION_REQUIRED",
                          "error": "Expired Firebase ID token."
                        }
                    """.trimIndent()
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Unauthorized")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val repo = PlaybackRepository(
            playbackProvider = MovieBoxPlaybackProvider(client),
            idTokenProvider = { forceRefresh ->
                refreshFlags += forceRefresh
                if (forceRefresh) "fresh_firebase_token" else "stale_firebase_token"
            }
        )

        val outcome = repo.resolveFreshStreams(
            canonicalMediaId = "tmdb_movie_27205",
            movieboxSubjectIdHint = "",
            seasonNumber = 0,
            episodeNumber = 0,
            mediaType = MediaType.MOVIE,
            title = "Inception",
            releaseYear = "2010",
            configOverride = ServerConfig(workerBaseUrl = "https://example.trycloudflare.com")
        )

        assertEquals(listOf(false, true), refreshFlags)
        assertEquals(
            listOf("Bearer stale_firebase_token", "Bearer fresh_firebase_token"),
            seenAuthHeaders
        )
        assertEquals(PlaybackAvailabilityState.AVAILABLE, outcome.state)
        assertNotNull(outcome.bundle)
        assertTrue(outcome.bundle!!.playableSources.isNotEmpty())
    }

    @Test
    fun resolveFreshStreams_returnsAuthRequiredForGuestWithoutToken() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("""{"status":"AUTHENTICATION_REQUIRED","error":"Valid Firebase ID token is required."}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val repo = PlaybackRepository(
            playbackProvider = MovieBoxPlaybackProvider(client),
            idTokenProvider = { null }
        )

        val outcome = repo.resolveFreshStreams(
            canonicalMediaId = "tmdb_movie_27205",
            movieboxSubjectIdHint = "",
            seasonNumber = 0,
            episodeNumber = 0,
            mediaType = MediaType.MOVIE,
            configOverride = ServerConfig(workerBaseUrl = "https://example.trycloudflare.com")
        )

        assertEquals(PlaybackAvailabilityState.AUTHENTICATION_REQUIRED, outcome.state)
        assertTrue(outcome.message.contains("Firebase ID token"))
    }
}
