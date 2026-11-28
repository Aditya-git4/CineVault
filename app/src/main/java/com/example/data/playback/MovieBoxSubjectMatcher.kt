package com.example.data.playback

import com.example.data.merge.MetadataMatcher
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Pure, deterministic helper for:
 * 1. Validating MovieBox subject IDs (ensuring TMDB/AniList IDs are NEVER sent to MovieBox playback endpoints).
 * 2. Detecting unreleased / upcoming titles accurately.
 * 3. Resolving unambiguous title + original title + release year + media type matches against MovieBox search results.
 */
object MovieBoxSubjectMatcher {

    private val NON_MOVIEBOX_PREFIXES = listOf("tmdb_", "anilist_", "imdb_", "mal_", "kitsu_")
    private val UNRELEASED_STATUSES = setOf(
        "NOT_YET_RELEASED",
        "UPCOMING",
        "PLANNED",
        "IN PRODUCTION",
        "POST PRODUCTION",
        "RUMORED",
        "PRE-PRODUCTION",
        "ANNOUNCED"
    )
    private val ISO_DATE_REGEX = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")

    /**
     * Returns true ONLY if [id] looks like a genuine MovieBox subject ID rather than
     * a TMDB, AniList, IMDb, or canonical catalogue ID.
     */
    fun isValidMovieBoxSubjectId(id: String?): Boolean {
        val clean = id?.trim().orEmpty()
        if (clean.isBlank() || clean.length > 128) return false
        if (clean.contains("/") || clean.contains("?") || clean.contains(" ")) return false
        val lower = clean.lowercase(Locale.US)
        if (NON_MOVIEBOX_PREFIXES.any { lower.startsWith(it) }) return false
        return true
    }

    /**
     * Sanitizes a MovieBox subject ID (stripping internal "moviebox_<type>_" wrapper if present)
     * and validates it is not a TMDB/AniList ID.
     */
    fun extractRawMovieBoxId(rawId: String?): String? {
        val clean = rawId?.trim().orEmpty()
        if (clean.isBlank()) return null
        val stripped = clean
            .removePrefix("moviebox_movie_")
            .removePrefix("moviebox_series_")
            .removePrefix("moviebox_anime_")
            .trim()
        return stripped.takeIf { isValidMovieBoxSubjectId(it) }
    }

    /**
     * Determines whether a title is unreleased / upcoming based on its release date, release year, or status.
     */
    fun isUnreleased(
        releaseDate: String,
        releaseYear: String,
        status: String,
        todayIsoDate: String = currentUtcIsoDate()
    ): Boolean {
        val cleanStatus = status.trim().uppercase(Locale.US)
        if (cleanStatus in UNRELEASED_STATUSES) return true

        val cleanDate = releaseDate.trim().take(10)
        if (ISO_DATE_REGEX.matches(cleanDate)) {
            return cleanDate > todayIsoDate
        }

        val todayYear = todayIsoDate.take(4).toIntOrNull() ?: return false
        val parsedYear = MetadataMatcher.extractYear(releaseYear.ifBlank { releaseDate })
        return parsedYear > todayYear
    }

    fun formatReleaseDateLabel(releaseDate: String, releaseYear: String): String {
        val cleanDate = releaseDate.trim().take(10)
        if (ISO_DATE_REGEX.matches(cleanDate)) return cleanDate
        val year = MetadataMatcher.extractYear(releaseYear.ifBlank { releaseDate })
        return if (year > 0) year.toString() else "TBA"
    }

    /**
     * Matches a canonical CineVault MediaItem (typically TMDB or AniList) against MovieBox search results.
     *
     * Rules to prevent wrong-movie playback:
     * - MediaType must be compatible (Movie != Series; Anime can match Anime/Series/Movie when title+year align).
     * - If both target and candidate have release years and differ by more than 1 year -> rejected.
     * - Compares against title, originalTitle, and alternateTitles using normalized exact & Dice+Levenshtein similarity.
     * - Ambiguous ties (top 2 distinct IDs within 0.06 score without an exact title+year winner) -> returns null.
     */
    fun selectUnambiguousMatch(
        target: MediaItem,
        originalTitle: String = target.originalTitle,
        candidates: List<MediaItem>
    ): MovieBoxMappingMatch? {
        if (candidates.isEmpty()) return null

        val targetTitles = buildSet {
            add(MetadataMatcher.normalizeTitle(target.title))
            if (originalTitle.isNotBlank()) add(MetadataMatcher.normalizeTitle(originalTitle))
            if (target.originalTitle.isNotBlank()) add(MetadataMatcher.normalizeTitle(target.originalTitle))
            target.alternateTitles.forEach { add(MetadataMatcher.normalizeTitle(it)) }
        }.filter { it.isNotBlank() }.toSet()

        if (targetTitles.isEmpty()) return null
        val targetYear = MetadataMatcher.extractYear(target.releaseYear.ifBlank { target.releaseDate })

        data class ScoredCandidate(
            val candidate: MediaItem,
            val rawId: String,
            val score: Double,
            val exactTitle: Boolean,
            val exactYear: Boolean,
            val reason: String
        )

        val scored = mutableListOf<ScoredCandidate>()

        for (candidate in candidates) {
            val rawId = extractRawMovieBoxId(candidate.externalIds.movieboxId.ifBlank { candidate.subjectId })
                ?: continue
            if (!isTypeCompatible(target.mediaType, candidate.mediaType)) continue

            val candTitles = buildSet {
                add(MetadataMatcher.normalizeTitle(candidate.title))
                if (candidate.originalTitle.isNotBlank()) add(MetadataMatcher.normalizeTitle(candidate.originalTitle))
                candidate.alternateTitles.forEach { add(MetadataMatcher.normalizeTitle(it)) }
            }.filter { it.isNotBlank() }.toSet()
            if (candTitles.isEmpty()) continue

            val candYear = MetadataMatcher.extractYear(candidate.releaseYear.ifBlank { candidate.releaseDate })
            if (targetYear > 0 && candYear > 0 && abs(targetYear - candYear) > 1) {
                continue
            }

            var bestSim = 0.0
            var exactTitle = false
            for (t in targetTitles) {
                for (c in candTitles) {
                    if (t == c) {
                        exactTitle = true
                        bestSim = 1.0
                    } else {
                        val sim = MetadataMatcher.similarity(t, c)
                        if (sim > bestSim) bestSim = sim
                    }
                }
            }

            val exactYear = targetYear > 0 && candYear == targetYear
            val nearYear = targetYear > 0 && candYear > 0 && abs(targetYear - candYear) == 1
            val typeExact = target.mediaType == candidate.mediaType

            // Strict threshold to avoid false matches
            val minRequiredSim = when {
                exactYear -> 0.86
                nearYear -> 0.92
                else -> 0.96
            }
            if (bestSim < minRequiredSim) continue

            val bonus = (if (exactYear) 0.08 else if (nearYear) 0.02 else 0.0) +
                (if (typeExact) 0.03 else 0.0)
            val totalScore = (bestSim + bonus).coerceAtMost(1.11)
            val reason = when {
                exactTitle && exactYear -> "EXACT_TITLE_AND_YEAR"
                exactTitle && nearYear -> "EXACT_TITLE_NEAR_YEAR"
                exactTitle -> "EXACT_TITLE"
                exactYear -> "HIGH_SIMILARITY_EXACT_YEAR"
                else -> "HIGH_SIMILARITY"
            }

            scored.add(
                ScoredCandidate(
                    candidate = candidate,
                    rawId = rawId,
                    score = totalScore,
                    exactTitle = exactTitle,
                    exactYear = exactYear,
                    reason = reason
                )
            )
        }

        if (scored.isEmpty()) return null
        val sorted = scored.distinctBy { it.rawId }.sortedByDescending { it.score }
        val top = sorted.first()

        // Ambiguity guard: if a second distinct candidate is almost tied and top is not a uniquely exact title+year match, refuse to guess.
        if (sorted.size >= 2) {
            val second = sorted[1]
            val topIsUniqueExact = top.exactTitle && top.exactYear && !(second.exactTitle && second.exactYear)
            if (!topIsUniqueExact && (top.score - second.score) < 0.06) {
                return null
            }
        }

        val matchedYear = MetadataMatcher.extractYear(
            top.candidate.releaseYear.ifBlank { top.candidate.releaseDate }
        )
        return MovieBoxMappingMatch(
            movieboxSubjectId = top.rawId,
            matchedTitle = top.candidate.title,
            releaseYear = matchedYear,
            confidence = top.score.coerceAtMost(1.0),
            matchReason = top.reason
        )
    }

    private fun isTypeCompatible(target: MediaType, candidate: MediaType): Boolean = when {
        target == candidate -> true
        target == MediaType.ANIME || candidate == MediaType.ANIME -> true
        else -> false
    }

    private fun currentUtcIsoDate(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
