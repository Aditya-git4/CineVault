package com.example

import com.example.data.merge.MatchDecision
import com.example.data.merge.MetadataMatcher
import com.example.data.model.CatalogueCategory
import com.example.data.model.CatalogueMediaRecord
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ProviderId
import com.example.data.model.SourceRatings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataMatcherTest {

    @Test
    fun normalizeTitle_stripsDiacriticsAndPunctuation() {
        assertEquals("amelie the movie", MetadataMatcher.normalizeTitle("  Amélie: The Movie! "))
        assertEquals("attack on titan final", MetadataMatcher.normalizeTitle("Attack on Titan — Final"))
        assertEquals(2024, MetadataMatcher.extractYear("2024-03-01"))
        assertEquals(0, MetadataMatcher.extractYear("TBD"))
    }

    @Test
    fun findBestMatch_enforcesFourTierPriorityAndDoesNotAutoMergeFuzzy() {
        val existing = listOf(
            CatalogueMediaRecord(
                id = "tmdb_movie_693134",
                title = "Dune: Part Two",
                normalizedTitle = "dune part two",
                alternateTitles = listOf("Dune 2"),
                mediaType = MediaType.MOVIE.wireValue,
                releaseYear = 2024,
                tmdbId = "693134",
                imdbId = "tt15239678"
            )
        )

        // Tier 1: Exact TMDB ID
        val t1 = MetadataMatcher.findBestMatch(
            MediaItem(
                subjectId = "tmdb_movie_693134",
                title = "Dune 2",
                mediaType = MediaType.MOVIE,
                releaseYear = "2024",
                externalIds = ExternalIdSet(tmdbId = "693134")
            ),
            existing
        )
        assertTrue(t1 is MatchDecision.ExactMatch && t1.reason == "TMDB_ID")

        // Tier 2: Shared IMDb ID
        val t2 = MetadataMatcher.findBestMatch(
            MediaItem(
                subjectId = "mb_99",
                title = "Dune Part 2",
                mediaType = MediaType.MOVIE,
                releaseYear = "2024",
                externalIds = ExternalIdSet(imdbId = "tt15239678", movieboxId = "mb_99")
            ),
            existing
        )
        assertTrue(t2 is MatchDecision.ExactMatch && t2.reason == "IMDB_ID")

        // Tier 3: Exact normalized title + release year
        val t3 = MetadataMatcher.findBestMatch(
            MediaItem(
                subjectId = "mb_100",
                title = "Dune — Part Two!",
                mediaType = MediaType.MOVIE,
                releaseYear = "2024"
            ),
            existing
        )
        assertTrue(t3 is MatchDecision.ExactMatch && t3.reason == "NORMALIZED_TITLE_YEAR")

        // Tier 4: Fuzzy similarity >= 0.82 -> FuzzyDuplicateCandidate (NO auto-merge)
        val t4 = MetadataMatcher.findBestMatch(
            MediaItem(
                subjectId = "mb_101",
                title = "Dune Part Twoo",
                mediaType = MediaType.MOVIE,
                releaseYear = "2024"
            ),
            existing
        )
        assertTrue(t4 is MatchDecision.FuzzyDuplicateCandidate)
        assertTrue((t4 as MatchDecision.FuzzyDuplicateCandidate).similarityScore >= MetadataMatcher.FUZZY_CANDIDATE_THRESHOLD)

        // Distinct title -> NewCanonicalRecord
        val t5 = MetadataMatcher.findBestMatch(
            MediaItem(subjectId = "ani_1", title = "Spirited Away", mediaType = MediaType.ANIME, releaseYear = "2001"),
            existing
        )
        assertTrue(t5 is MatchDecision.NewCanonicalRecord)
    }

    @Test
    fun mergeRecords_respectsAnimeProviderPriorityAndPreservesNonEmptyFields() {
        val aniListItem = MediaItem(
            subjectId = "anilist_anime_154587",
            title = "Frieren: Beyond Journey's End",
            description = "An elf mage reflects on human mortality after defeating the Demon King.",
            mediaType = MediaType.ANIME,
            category = CatalogueCategory.ANIME,
            releaseYear = "2023",
            originalLanguage = "ja",
            country = "Japan",
            runtimeMinutes = 24,
            genres = listOf("Adventure", "Fantasy"),
            studios = listOf("Madhouse"),
            posterUrl = "https://s4.anilist.co/poster.jpg",
            backdropUrl = "https://s4.anilist.co/banner.jpg",
            rating = 9.1,
            primaryProvider = ProviderId.ANILIST,
            externalIds = ExternalIdSet(anilistId = "154587"),
            sourceRatings = SourceRatings(anilist = 9.1)
        )
        val created = MetadataMatcher.mergeRecords(null, aniListItem)

        val tmdbSecondary = MediaItem(
            subjectId = "tmdb_series_209867",
            title = "Sousou no Frieren",
            description = "",
            mediaType = MediaType.ANIME,
            category = CatalogueCategory.ANIME,
            releaseYear = "2023",
            genres = listOf("Drama"),
            rating = 8.9,
            primaryProvider = ProviderId.TMDB,
            externalIds = ExternalIdSet(tmdbId = "209867", imdbId = "tt22248376"),
            sourceRatings = SourceRatings(tmdb = 8.9)
        )
        val merged = MetadataMatcher.mergeRecords(created, tmdbSecondary)

        assertEquals("Frieren: Beyond Journey's End", merged.title)
        assertEquals(ProviderId.ANILIST.wireValue, merged.primaryProvider)
        assertEquals("154587", merged.anilistId)
        assertEquals("209867", merged.tmdbId)
        assertEquals("tt22248376", merged.imdbId)
        assertTrue(merged.overview.contains("elf mage"))
        assertTrue(merged.genres.containsAll(listOf("Adventure", "Fantasy", "Drama")))
        assertEquals(9.0, merged.averageRating, 0.01)
        assertTrue(merged.completenessScore >= 90)
    }

    @Test
    fun deduplicateLiveItems_mergesDuplicateAcrossProviders() {
        val tmdbItem = MediaItem(
            subjectId = "tmdb_movie_1",
            title = "Interstellar",
            releaseYear = "2014",
            mediaType = MediaType.MOVIE,
            posterUrl = "https://image.tmdb.org/interstellar.jpg",
            rating = 8.4,
            primaryProvider = ProviderId.TMDB,
            externalIds = ExternalIdSet(tmdbId = "157336", imdbId = "tt0816692"),
            sourceRatings = SourceRatings(tmdb = 8.4)
        )
        val movieBoxDup = MediaItem(
            subjectId = "mb_interstellar",
            title = "Interstellar",
            releaseYear = "2014",
            mediaType = MediaType.MOVIE,
            rating = 8.6,
            primaryProvider = ProviderId.MOVIEBOX,
            externalIds = ExternalIdSet(movieboxId = "mb_interstellar"),
            sourceRatings = SourceRatings(moviebox = 8.6)
        )

        val (deduped, suppressed) = MetadataMatcher.deduplicateLiveItems(listOf(tmdbItem, movieBoxDup))
        assertEquals(1, deduped.size)
        assertEquals(1, suppressed)
        assertEquals("157336", deduped[0].externalIds.tmdbId)
        assertEquals("mb_interstellar", deduped[0].externalIds.movieboxId)
    }
}
