package com.example

import com.example.data.model.CatalogueCategory
import com.example.data.model.DiscoverFilter
import com.example.data.model.MediaType
import com.example.data.model.ProviderId
import com.example.data.model.ServerConfig
import com.example.data.provider.AniListProviderAdapter
import com.example.data.provider.MovieBoxProviderAdapter
import com.example.data.provider.ProviderNotConfiguredException
import com.example.data.provider.ProviderRateLimitException
import com.example.data.provider.RetryExecutor
import com.example.data.provider.TmdbProviderAdapter
import com.example.data.remote.MovieBoxApiClient
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAdapterTest {

    private val client = OkHttpClient()

    @Test
    fun aniListParser_handlesPageAndDetailWithCharactersAndHtmlCleaning() {
        val adapter = AniListProviderAdapter(client)
        val pageJson = """
            {
              "data": {
                "Page": {
                  "pageInfo": { "currentPage": 1, "lastPage": 12, "hasNextPage": true },
                  "media": [
                    {
                      "id": 16498,
                      "title": { "english": "Attack on Titan", "romaji": "Shingeki no Kyojin", "native": "進撃の巨人" },
                      "format": "TV",
                      "status": "FINISHED",
                      "description": "Humanity lives inside <i>walled cities</i>.<br>Titans attack.",
                      "startDate": { "year": 2013, "month": 4, "day": 7 },
                      "seasonYear": 2013,
                      "episodes": 25,
                      "duration": 24,
                      "countryOfOrigin": "JP",
                      "genres": ["Action", "Drama"],
                      "averageScore": 85,
                      "popularity": 720000,
                      "coverImage": { "extraLarge": "https://img/aot.jpg" },
                      "bannerImage": "https://img/aot_banner.jpg",
                      "studios": { "nodes": [{ "name": "Wit Studio" }] }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val page = adapter.parsePageResponse(pageJson, 1)
        assertEquals(1, page.items.size)
        assertTrue(page.hasNextPage)
        assertEquals("Attack on Titan", page.items[0].title)
        assertEquals(MediaType.ANIME, page.items[0].mediaType)
        assertEquals(8.5, page.items[0].rating, 0.01)
        assertFalse(page.items[0].description.contains("<i>"))
        assertEquals("16498", page.items[0].externalIds.anilistId)

        val detailJson = """
            {
              "data": {
                "Media": {
                  "id": 16498,
                  "title": { "english": "Attack on Titan", "romaji": "Shingeki no Kyojin", "native": "進撃の巨人" },
                  "format": "TV",
                  "status": "FINISHED",
                  "description": "Story of Eren.",
                  "seasonYear": 2013,
                  "episodes": 25,
                  "duration": 24,
                  "countryOfOrigin": "JP",
                  "genres": ["Action"],
                  "averageScore": 85,
                  "popularity": 720000,
                  "coverImage": { "extraLarge": "https://img/aot.jpg" },
                  "studios": { "nodes": [{ "name": "Wit Studio" }] },
                  "characters": {
                    "edges": [
                      {
                        "role": "MAIN",
                        "node": { "name": { "full": "Eren Yeager" }, "image": { "medium": "https://img/eren.jpg" } },
                        "voiceActors": [{ "name": { "full": "Yuki Kaji" } }]
                      }
                    ]
                  },
                  "staff": {
                    "edges": [
                      { "role": "Director", "node": { "name": { "full": "Tetsuro Araki" }, "image": { "medium": "" } } }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val detail = adapter.parseDetailResponse(detailJson)
        assertEquals(2, detail.credits.size)
        assertEquals("Eren Yeager", detail.credits[0].name)
        assertTrue(detail.credits[0].characterOrJob.contains("Yuki Kaji"))
        assertEquals(1, detail.seasons.size)
        assertEquals(25, detail.seasons[0].episodes.size)
    }

    @Test
    fun tmdbParser_handlesRegionalDramaAndUnconfiguredGracefulFailure() = runTest {
        val unconfiguredTmdb = TmdbProviderAdapter(
            okHttpClient = client,
            apiKeyProvider = { "YOUR_TMDB_API_KEY" },
            readTokenProvider = { "YOUR_TMDB_READ_TOKEN" }
        )
        assertFalse(unconfiguredTmdb.isConfigured())
        val failed = unconfiguredTmdb.discover(DiscoverFilter(category = CatalogueCategory.MOVIES), 1)
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull() is ProviderNotConfiguredException)

        val bearerConfigured = TmdbProviderAdapter(
            okHttpClient = client,
            apiKeyProvider = { "" },
            readTokenProvider = { "eyJtestHeader.eyJtestPayload.testSignature" }
        )
        assertTrue(bearerConfigured.isConfigured())
        assertTrue(bearerConfigured.capability.statusDetail.contains("Bearer"))

        val tmdbJson = """
            {
              "page": 1,
              "total_pages": 4,
              "results": [
                {
                  "id": 93405,
                  "name": "Squid Game",
                  "original_name": "오징어 게임",
                  "overview": "Hundreds of cash-strapped players accept a strange invitation.",
                  "first_air_date": "2021-09-17",
                  "original_language": "ko",
                  "genre_ids": [18, 9648],
                  "vote_average": 7.8,
                  "popularity": 450.2,
                  "poster_path": "/sg.jpg",
                  "backdrop_path": "/sg_bg.jpg"
                }
              ]
            }
        """.trimIndent()

        val parsed = unconfiguredTmdb.parsePagedListResponse(tmdbJson, 1, MediaType.SERIES, CatalogueCategory.KDRAMA)
        assertEquals(1, parsed.items.size)
        assertTrue(parsed.hasNextPage)
        assertEquals("Squid Game", parsed.items[0].title)
        assertEquals(CatalogueCategory.KDRAMA, parsed.items[0].category)
        assertEquals("ko", parsed.items[0].originalLanguage)
        assertEquals("93405", parsed.items[0].externalIds.tmdbId)
        assertEquals("https://image.tmdb.org/t/p/w500/sg.jpg", parsed.items[0].posterUrl)
    }

    @Test
    fun movieBoxAdapter_failsCleanlyWhenUnconfiguredAndRetryExecutorRecovers() = runTest {
        val mb = MovieBoxProviderAdapter(MovieBoxApiClient()) { ServerConfig(baseUrl = "") }
        assertFalse(mb.isConfigured())
        val res = mb.discover(DiscoverFilter(), 1)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is ProviderNotConfiguredException)

        var attempts = 0
        val value = RetryExecutor.withRetry(maxAttempts = 3, initialDelayMs = 5L) {
            attempts++
            if (attempts < 3) {
                throw ProviderRateLimitException(ProviderId.ANILIST, retryAfterMs = 5L, message = "429")
            }
            "recovered"
        }
        assertEquals("recovered", value)
        assertEquals(3, attempts)
    }
}
