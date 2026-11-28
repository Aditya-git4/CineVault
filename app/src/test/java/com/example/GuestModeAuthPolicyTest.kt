package com.example

import com.example.data.model.FavoriteEntry
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.UserReviewEntry
import com.example.data.model.WatchProgressEntry
import com.example.data.model.WatchlistEntry
import com.example.ui.viewmodel.AdminViewModel
import com.example.ui.viewmodel.CineVaultViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestModeAuthPolicyTest {

    @Test
    fun guestAndNonOwnerAccountsNeverReceiveAdminAccess() {
        assertFalse(AdminViewModel.isOwnerAccount(null))
        assertFalse(AdminViewModel.isOwnerAccount(""))
        assertFalse(AdminViewModel.isOwnerAccount("   "))
        assertFalse(AdminViewModel.isOwnerAccount("guest@cinevault.local"))
        assertFalse(AdminViewModel.isOwnerAccount("random.user@gmail.com"))
        assertFalse(AdminViewModel.isOwnerAccount("jaiswaladitya880@gmail.com.evil.com"))
    }

    @Test
    fun authorizedOwnerEmailReceivesAdminAccess() {
        assertTrue(AdminViewModel.isOwnerAccount("jaiswaladitya880@gmail.com"))
        assertTrue(AdminViewModel.isOwnerAccount("  JAISWALADITYA880@GMAIL.COM  "))
    }

    @Test
    fun recommendationsEmptyWhenUserHasNoPersonalSignals() {
        val candidates = listOf(
            sampleItem("anime_1", "Frieren", MediaType.ANIME, listOf("Fantasy", "Adventure"), 9.2),
            sampleItem("movie_1", "Dune: Part Two", MediaType.MOVIE, listOf("Sci-Fi", "Action"), 8.8)
        )

        val result = CineVaultViewModel.computePersonalizedRecommendations(
            watchlist = emptyList(),
            favorites = emptyList(),
            reviews = emptyList(),
            watchProgress = emptyList(),
            candidates = candidates
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun recommendationsExcludeSavedItemsAndRankMatchingTasteFirst() {
        val lovedAnime = sampleItem("anime_liked", "Attack on Titan", MediaType.ANIME, listOf("Action", "Dark Fantasy"), 9.0)
        val matchingAnime = sampleItem("anime_match", "Vinland Saga", MediaType.ANIME, listOf("Action", "Adventure"), 8.8)
        val unrelatedDoc = sampleItem("doc_1", "Deep Ocean", MediaType.MOVIE, listOf("Documentary"), 8.5)
        val alreadyWatchlisted = sampleItem("anime_saved", "Jujutsu Kaisen", MediaType.ANIME, listOf("Action"), 8.7)
        val alreadyWatched = sampleItem("movie_watched", "Interstellar", MediaType.MOVIE, listOf("Sci-Fi"), 8.9)

        val result = CineVaultViewModel.computePersonalizedRecommendations(
            watchlist = listOf(
                WatchlistEntry(id = "anime_saved", subjectId = "anime_saved", title = "Jujutsu Kaisen", mediaType = "ANIME")
            ),
            favorites = listOf(
                FavoriteEntry(id = "anime_liked", mediaId = "anime_liked", title = "Attack on Titan", mediaType = "ANIME")
            ),
            reviews = listOf(
                UserReviewEntry(id = "anime_liked", mediaId = "anime_liked", title = "Attack on Titan", mediaType = "ANIME", personalRating = 9.5)
            ),
            watchProgress = listOf(
                WatchProgressEntry(id = "movie_watched", subjectId = "movie_watched", title = "Interstellar", mediaType = "MOVIE", positionMs = 120_000L)
            ),
            candidates = listOf(unrelatedDoc, lovedAnime, alreadyWatchlisted, alreadyWatched, matchingAnime),
            cachedItemsById = mapOf(lovedAnime.subjectId to lovedAnime)
        )

        val ids = result.map { it.subjectId }
        assertFalse("Liked item should not be recommended again", "anime_liked" in ids)
        assertFalse("Watchlisted item should not be recommended again", "anime_saved" in ids)
        assertFalse("Watched item should not be recommended again", "movie_watched" in ids)
        assertEquals(listOf("anime_match", "doc_1"), ids)
    }

    private fun sampleItem(
        id: String,
        title: String,
        type: MediaType,
        genres: List<String>,
        rating: Double
    ): MediaItem = MediaItem(
        subjectId = id,
        title = title,
        mediaType = type,
        genres = genres,
        rating = rating
    )
}
