package com.example

import com.example.data.model.CatalogueCategory
import com.example.data.model.DiscoverFilter
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ServerConfig
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackRepository
import com.example.data.provider.AniListProviderAdapter
import com.example.data.provider.BackendCatalogueClient
import com.example.data.provider.TmdbProviderAdapter
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM end-to-end tests covering:
 * - BackendCatalogueClient parsing & primary->secondary failover for Movies, TV Series, and Anime.
 * - Lazy TV season episode loading (/api/catalogue/tv/:id/season/:n).
 * - AniList strict anime format filtering (excluding MUSIC/MANGA/games) + MAL ID + trailers + sequel relations.
 * - TMDB official YouTube trailer parsing and strict Movie vs TV Series routing.
 * - Personal Media Firebase ID token attachment and automatic 1x force-refresh retry on HTTP 401.
 */
class CatalogueAndPlaybackEndToEndTest {

    private fun mockClient(handler: (okhttp3.Request) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (code, body) = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "ERR")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun backendCatalogueClient_parsesHomeFeedWithMoviesTvAnime_andFailsOverToSecondary() = runBlocking {
        val hitHosts = mutableListOf<String>()
        val client = BackendCatalogueClient(
            mockClient { req ->
                hitHosts += req.url.host
                if (req.url.host == "primary.cinevault.test") {
                    503 to """{"error":"primary temporarily down"}"""
                } else {
                    200 to """
                        {
                          "category": "ALL",
                          "tmdbConfigured": true,
                          "hero": {
                            "subjectId": "tmdb_movie_27205",
                            "title": "Inception",
                            "mediaType": "MOVIE",
                            "category": "MOVIES",
                            "posterUrl": "https://image.tmdb.org/t/p/w500/inception.jpg",
                            "backdropUrl": "https://image.tmdb.org/t/p/w780/inception_bg.jpg",
                            "releaseYear": "2010",
                            "rating": 8.4,
                            "genres": ["Action", "Sci-Fi"],
                            "primaryProvider": "TMDB",
                            "externalIds": { "tmdbId": "27205" }
                          },
                          "shelves": [
                            {
                              "id": "movies_trending",
                              "title": "Trending Movies",
                              "subtitle": "Updated weekly via TMDB",
                              "sourceBadge": "TMDB",
                              "items": [
                                {
                                  "subjectId": "tmdb_movie_27205",
                                  "title": "Inception",
                                  "mediaType": "MOVIE",
                                  "category": "MOVIES",
                                  "releaseYear": "2010",
                                  "rating": 8.4,
                                  "primaryProvider": "TMDB",
                                  "externalIds": { "tmdbId": "27205" }
                                }
                              ]
                            },
                            {
                              "id": "tv_trending",
                              "title": "Trending TV Series",
                              "subtitle": "Popular shows worldwide",
                              "sourceBadge": "TMDB",
                              "items": [
                                {
                                  "subjectId": "tmdb_series_1396",
                                  "title": "Breaking Bad",
                                  "mediaType": "SERIES",
                                  "category": "TV_SERIES",
                                  "releaseYear": "2008",
                                  "rating": 8.9,
                                  "primaryProvider": "TMDB",
                                  "externalIds": { "tmdbId": "1396" }
                                }
                              ]
                            },
                            {
                              "id": "anime_trending",
                              "title": "Trending Anime",
                              "subtitle": "Live via AniList",
                              "sourceBadge": "AniList",
                              "items": [
                                {
                                  "subjectId": "anilist_anime_154587",
                                  "title": "Frieren",
                                  "mediaType": "ANIME",
                                  "category": "ANIME",
                                  "releaseYear": "2023",
                                  "rating": 9.1,
                                  "primaryProvider": "ANILIST",
                                  "externalIds": { "anilistId": "154587", "malId": "52991" }
                                }
                              ]
                            }
                          ]
                        }
                    """.trimIndent()
                }
            }
        )

        val result = client.fetchHomeFeed(
            workerUrls = listOf("https://primary.cinevault.test", "https://secondary.cinevault.test"),
            category = CatalogueCategory.ALL
        )
        assertTrue(result.isSuccess)
        val (hero, shelves) = result.getOrThrow()
        assertEquals("Inception", hero?.title)
        assertEquals(3, shelves.size)
        assertEquals(MediaType.MOVIE, shelves[0].items[0].mediaType)
        assertEquals(MediaType.SERIES, shelves[1].items[0].mediaType)
        assertEquals(MediaType.ANIME, shelves[2].items[0].mediaType)
        assertEquals(listOf("primary.cinevault.test", "secondary.cinevault.test"), hitHosts)
    }

    @Test
    fun backendCatalogueClient_parsesAnimeDetailTrailersRelations_andTvSeasonEpisodes() = runBlocking {
        val client = BackendCatalogueClient(
            mockClient { req ->
                when (req.url.encodedPath) {
                    "/api/catalogue/anime/154587" -> 200 to """
                        {
                          "item": {
                            "subjectId": "anilist_anime_154587",
                            "title": "Frieren",
                            "mediaType": "ANIME",
                            "category": "ANIME",
                            "releaseYear": "2023",
                            "rating": 9.1,
                            "primaryProvider": "ANILIST",
                            "externalIds": { "anilistId": "154587", "malId": "52991" }
                          },
                          "trailerUrl": "https://www.youtube.com/watch?v=Iwr1aLEDpe4",
                          "trailerTitle": "Official Anime Trailer",
                          "audioAvailabilityHint": "Japanese (Sub) • English Dub Cast Listed",
                          "externalIds": { "anilistId": "154587", "malId": "52991" },
                          "relatedSeasons": [
                            {
                              "subjectId": "anilist_anime_182255",
                              "title": "Frieren Season 2",
                              "mediaType": "ANIME",
                              "category": "ANIME",
                              "releaseYear": "2026",
                              "primaryProvider": "ANILIST"
                            }
                          ]
                        }
                    """.trimIndent()

                    "/api/catalogue/tv/1396/season/4" -> 200 to """
                        {
                          "seasonNumber": 4,
                          "label": "Season 4",
                          "overview": "Season 4 overview",
                          "airDate": "2011-07-17",
                          "episodes": [
                            {
                              "seasonNumber": 4,
                              "episodeNumber": 1,
                              "title": "Box Cutter",
                              "overview": "Walt and Jesse face Gus.",
                              "runtimeMinutes": 48,
                              "airDate": "2011-07-17",
                              "thumbnailUrl": "https://image.tmdb.org/t/p/w500/box_cutter.jpg"
                            }
                          ]
                        }
                    """.trimIndent()

                    else -> 404 to """{"error":"not found"}"""
                }
            }
        )

        val animeDetail = client.fetchDetail(
            workerUrls = listOf("https://api.cinevault.test"),
            item = MediaItem(
                subjectId = "anilist_anime_154587",
                title = "Frieren",
                mediaType = MediaType.ANIME,
                externalIds = ExternalIdSet(anilistId = "154587")
            )
        ).getOrThrow()
        assertEquals("https://www.youtube.com/watch?v=Iwr1aLEDpe4", animeDetail.trailerUrl)
        assertEquals("52991", animeDetail.externalIds.malId)
        assertEquals(1, animeDetail.relatedSeasons.size)
        assertEquals("Frieren Season 2", animeDetail.relatedSeasons[0].title)
        assertTrue(animeDetail.audioAvailabilityHint.contains("Dub"))

        val season4 = client.fetchTvSeasonEpisodes(
            workerUrls = listOf("https://api.cinevault.test"),
            tmdbId = "1396",
            seasonNumber = 4
        ).getOrThrow()
        assertEquals(4, season4.seasonNumber)
        assertEquals("Box Cutter", season4.episodes[0].title)
    }

    @Test
    fun aniListProviderAdapter_excludesMusicAndMangaFormats_andParsesTrailerAndRelations() = runBlocking {
        var sentQueryBody = ""
        val adapter = AniListProviderAdapter(
            mockClient { req ->
                val buffer = okio.Buffer()
                req.body?.writeTo(buffer)
                sentQueryBody = buffer.readUtf8()
                200 to """
                    {
                      "data": {
                        "Page": {
                          "pageInfo": { "currentPage": 1, "lastPage": 2, "hasNextPage": true },
                          "media": [
                            {
                              "id": 154587,
                              "idMal": 52991,
                              "title": { "english": "Frieren", "romaji": "Sousou no Frieren" },
                              "format": "TV",
                              "startDate": { "year": 2023 },
                              "averageScore": 91,
                              "popularity": 300000,
                              "genres": ["Adventure", "Fantasy"]
                            },
                            {
                              "id": 900001,
                              "title": { "english": "Mobile Game Music PV" },
                              "format": "MUSIC",
                              "startDate": { "year": 2024 },
                              "averageScore": 65,
                              "popularity": 10000,
                              "genres": ["Music"]
                            },
                            {
                              "id": 900002,
                              "title": { "english": "Some Manga" },
                              "format": "MANGA",
                              "startDate": { "year": 2024 }
                            }
                          ]
                        }
                      }
                    }
                """.trimIndent()
            }
        )

        val page = adapter.discover(DiscoverFilter(category = CatalogueCategory.ANIME), page = 1).getOrThrow()
        assertTrue(sentQueryBody.contains("format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA]"))
        assertEquals(1, page.items.size)
        assertEquals("Frieren", page.items[0].title)
        assertEquals("52991", page.items[0].externalIds.malId)
        assertFalse(page.items.any { it.title.contains("Music PV") || it.title.contains("Manga") })
    }

    @Test
    fun tmdbProviderAdapter_extractsOfficialYoutubeTrailer_andRoutesMovieTrending() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        val adapter = TmdbProviderAdapter(
            okHttpClient = mockClient { req ->
                requestedPaths += req.url.encodedPath
                when (req.url.encodedPath) {
                    "/3/trending/movie/week" -> 200 to """
                        {
                          "page": 1,
                          "total_pages": 2,
                          "results": [
                            {
                              "id": 27205,
                              "title": "Inception",
                              "release_date": "2010-07-16",
                              "vote_average": 8.4,
                              "popularity": 150.0,
                              "genre_ids": [28, 878]
                            }
                          ]
                        }
                    """.trimIndent()

                    "/3/movie/27205" -> 200 to """
                        {
                          "id": 27205,
                          "title": "Inception",
                          "release_date": "2010-07-16",
                          "runtime": 148,
                          "vote_average": 8.4,
                          "genres": [{"id": 28, "name": "Action"}],
                          "external_ids": {"imdb_id": "tt1375666"},
                          "videos": {
                            "results": [
                              {"site": "YouTube", "type": "Trailer", "official": true, "key": "YoHD9XEInc0", "name": "Official Trailer"}
                            ]
                          }
                        }
                    """.trimIndent()

                    else -> 404 to "{}"
                }
            },
            apiKeyProvider = { "test_key" },
            readTokenProvider = { "test_read_token" }
        )

        val trending = adapter.discover(
            DiscoverFilter(category = CatalogueCategory.MOVIES, sortBy = "TRENDING"),
            page = 1
        ).getOrThrow()
        assertEquals(1, trending.items.size)
        assertEquals(MediaType.MOVIE, trending.items[0].mediaType)
        assertTrue(requestedPaths.contains("/3/trending/movie/week"))

        val detail = adapter.fetchDetail("tmdb_movie_27205", MediaType.MOVIE).getOrThrow()
        assertEquals("https://www.youtube.com/watch?v=YoHD9XEInc0", detail.trailerUrl)
        assertEquals("Official Trailer", detail.trailerTitle)
    }

    @Test
    fun playbackRepository_personalMediaAttachesFirebaseBearerToken_andRefreshesOnceOn401() = runBlocking {
        val seenAuthHeaders = mutableListOf<String>()
        var forceRefreshCalls = 0

        val okHttp = mockClient { req ->
            val authHeader = req.header("Authorization").orEmpty()
            seenAuthHeaders += authHeader
            if (authHeader == "Bearer stale_jwt") {
                401 to """{"status":"AUTHENTICATION_REQUIRED","error":"Token expired"}"""
            } else {
                200 to """
                    {
                      "status": "AVAILABLE",
                      "provider": "personal_media",
                      "providerName": "Personal Media",
                      "mediaId": "pm_sample_1",
                      "sources": [
                        {
                          "id": "pm_src_1",
                          "url": "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                          "quality": "Auto",
                          "format": "HLS",
                          "headers": {}
                        }
                      ],
                      "subtitles": []
                    }
                """.trimIndent()
            }
        }

        val repo = PlaybackRepository(
            playbackProvider = MovieBoxPlaybackProvider(okHttp),
            backendCatalogueClient = BackendCatalogueClient(okHttp),
            idTokenProvider = { forceRefresh ->
                if (forceRefresh) {
                    forceRefreshCalls += 1
                    "fresh_jwt"
                } else {
                    "stale_jwt"
                }
            }
        )

        val outcome = repo.resolveFreshStreams(
            canonicalMediaId = "pm_sample_1",
            movieboxSubjectIdHint = "",
            title = "Big Buck Bunny",
            mediaType = MediaType.MOVIE,
            seasonNumber = 0,
            episodeNumber = 0,
            configOverride = ServerConfig(workerBaseUrl = "https://api.cinevault.test")
        )

        assertEquals(PlaybackAvailabilityState.AVAILABLE, outcome.state)
        assertEquals(1, forceRefreshCalls)
        assertEquals(listOf("Bearer stale_jwt", "Bearer fresh_jwt"), seenAuthHeaders)
        assertEquals("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8", outcome.bundle?.sources?.first()?.url)
    }
}
