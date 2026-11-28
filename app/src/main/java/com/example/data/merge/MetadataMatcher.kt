package com.example.data.merge

import com.example.data.model.CatalogueCategory
import com.example.data.model.CatalogueMediaRecord
import com.example.data.model.ExternalIdSet
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ProviderId
import com.example.data.model.SourceRatings
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

sealed interface MatchDecision {
    data class ExactMatch(
        val existingRecord: CatalogueMediaRecord,
        val reason: String
    ) : MatchDecision

    data class FuzzyDuplicateCandidate(
        val existingRecord: CatalogueMediaRecord,
        val similarityScore: Double
    ) : MatchDecision

    data object NewCanonicalRecord : MatchDecision
}

object MetadataMatcher {

    const val FUZZY_CANDIDATE_THRESHOLD = 0.82
    private val NON_ALNUM = Regex("[^a-z0-9\\s]")
    private val MULTI_SPACE = Regex("\\s+")
    private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val YEAR_REGEX = Regex("(19|20)\\d{2}")

    fun normalizeTitle(raw: String): String {
        val decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD)
        val stripped = DIACRITICS.replace(decomposed, "")
        val lower = stripped.lowercase(Locale.US)
        val alnum = NON_ALNUM.replace(lower, " ")
        return MULTI_SPACE.replace(alnum, " ").trim()
    }

    fun extractYear(raw: String): Int {
        val match = YEAR_REGEX.find(raw)?.value ?: return 0
        return match.toIntOrNull()?.takeIf { it in 1888..2100 } ?: 0
    }

    fun buildSearchTokens(
        title: String,
        originalTitle: String = "",
        alternateTitles: List<String> = emptyList(),
        genres: List<String> = emptyList(),
        year: Int = 0
    ): List<String> {
        val tokens = linkedSetOf<String>()
        val allText = buildList {
            add(title)
            if (originalTitle.isNotBlank()) add(originalTitle)
            addAll(alternateTitles)
            addAll(genres)
        }
        for (entry in allText) {
            val norm = normalizeTitle(entry)
            if (norm.isBlank()) continue
            if (norm.length <= 40) tokens.add(norm)
            norm.split(" ").forEach { word ->
                if (word.length >= 2) {
                    tokens.add(word)
                    // Add 3-char and 4-char prefixes for fast prefix Firestore queries
                    if (word.length >= 4) tokens.add(word.take(3))
                    if (word.length >= 5) tokens.add(word.take(4))
                }
            }
        }
        if (year > 0) tokens.add(year.toString())
        return tokens.take(40)
    }

    /**
     * 4-tier matching priority:
     * 1. Exact provider external ID match (tmdbId, anilistId, movieboxId).
     * 2. Shared cross-provider ID match (imdbId).
     * 3. Exact normalized title + release year (±0) + compatible mediaType.
     * 4. Fuzzy similarity >= 0.82 (with year within ±1 or missing) -> FuzzyDuplicateCandidate (NO auto-merge).
     */
    fun findBestMatch(
        incoming: MediaItem,
        existingCandidates: List<CatalogueMediaRecord>
    ): MatchDecision {
        val incomingImdb = incoming.externalIds.imdbId.trim()
        val incomingTmdb = incoming.externalIds.tmdbId.trim()
        val incomingAnilist = incoming.externalIds.anilistId.trim()
        val incomingMoviebox = incoming.externalIds.movieboxId.trim()

        // Tier 1: Direct provider ID match
        for (record in existingCandidates) {
            if (incomingTmdb.isNotBlank() && record.tmdbId == incomingTmdb &&
                compatibleMediaType(incoming.mediaType, MediaType.fromRaw(record.mediaType))
            ) {
                return MatchDecision.ExactMatch(record, "TMDB_ID")
            }
            if (incomingAnilist.isNotBlank() && record.anilistId == incomingAnilist) {
                return MatchDecision.ExactMatch(record, "ANILIST_ID")
            }
            if (incomingMoviebox.isNotBlank() && record.movieboxId == incomingMoviebox) {
                return MatchDecision.ExactMatch(record, "MOVIEBOX_ID")
            }
        }

        // Tier 2: Shared IMDb ID match
        if (incomingImdb.isNotBlank()) {
            val imdbMatch = existingCandidates.firstOrNull {
                it.imdbId.equals(incomingImdb, ignoreCase = true)
            }
            if (imdbMatch != null) {
                return MatchDecision.ExactMatch(imdbMatch, "IMDB_ID")
            }
        }

        val incomingNorm = normalizeTitle(incoming.title)
        val incomingYear = extractYear(incoming.releaseYear.ifBlank { incoming.releaseDate })
        if (incomingNorm.isBlank()) return MatchDecision.NewCanonicalRecord

        // Tier 3: Exact normalized title + exact release year + compatible mediaType
        if (incomingYear > 0) {
            val exactTitleYear = existingCandidates.firstOrNull { record ->
                compatibleMediaType(incoming.mediaType, MediaType.fromRaw(record.mediaType)) &&
                    record.releaseYear == incomingYear &&
                    allNormalizedTitles(record).contains(incomingNorm)
            }
            if (exactTitleYear != null) {
                return MatchDecision.ExactMatch(exactTitleYear, "NORMALIZED_TITLE_YEAR")
            }
        }

        // Tier 4: Fuzzy similarity detection -> flag without auto-merging
        var bestRecord: CatalogueMediaRecord? = null
        var bestScore = 0.0
        for (record in existingCandidates) {
            if (!compatibleMediaType(incoming.mediaType, MediaType.fromRaw(record.mediaType))) continue
            if (incomingYear > 0 && record.releaseYear > 0 && abs(incomingYear - record.releaseYear) > 1) {
                continue
            }
            val candidateScore = allNormalizedTitles(record)
                .maxOfOrNull { similarity(incomingNorm, it) }
                ?: 0.0
            if (candidateScore > bestScore) {
                bestScore = candidateScore
                bestRecord = record
            }
        }

        if (bestRecord != null && bestScore >= FUZZY_CANDIDATE_THRESHOLD) {
            return MatchDecision.FuzzyDuplicateCandidate(bestRecord, bestScore)
        }

        return MatchDecision.NewCanonicalRecord
    }

    /**
     * Non-destructive merge respecting provider priority:
     * - Anime: AniList primary, TMDB secondary, MovieBox tertiary.
     * - Movies & TV/Dramas: TMDB primary, AniList secondary, MovieBox tertiary.
     * Never overwrites populated fields with blank/zero values.
     */
    fun mergeRecords(
        existing: CatalogueMediaRecord?,
        incoming: MediaItem
    ): CatalogueMediaRecord {
        val resolvedType = resolveMediaType(existing, incoming)
        val incomingPriority = providerPriority(incoming.primaryProvider, resolvedType)
        val existingPriority = if (existing != null) {
            providerPriority(ProviderId.fromRaw(existing.primaryProvider), resolvedType)
        } else {
            Int.MIN_VALUE
        }
        val preferIncoming = existing == null || incomingPriority >= existingPriority

        val mergedTitle = pickString(existing?.title.orEmpty(), incoming.title, preferIncoming)
            .ifBlank { "Untitled" }
            .take(240)
        val mergedOriginalTitle = pickString(existing?.originalTitle.orEmpty(), incoming.originalTitle, preferIncoming)
            .take(240)
        val mergedNorm = normalizeTitle(mergedTitle).ifBlank { "untitled" }.take(240)

        val altTitles = linkedSetOf<String>()
        existing?.alternateTitles?.forEach { if (it.isNotBlank()) altTitles.add(it.trim()) }
        incoming.alternateTitles.forEach { if (it.isNotBlank()) altTitles.add(it.trim()) }
        if (existing != null && existing.title.isNotBlank() && !existing.title.equals(mergedTitle, ignoreCase = true)) {
            altTitles.add(existing.title.trim())
        }
        if (incoming.title.isNotBlank() && !incoming.title.equals(mergedTitle, ignoreCase = true)) {
            altTitles.add(incoming.title.trim())
        }

        val mergedOverview = pickLongerOrPreferred(existing?.overview.orEmpty(), incoming.description, preferIncoming)
            .take(4000)
        val incomingYear = extractYear(incoming.releaseYear.ifBlank { incoming.releaseDate })
        val mergedYear = pickInt(existing?.releaseYear ?: 0, incomingYear, preferIncoming).coerceIn(0, 2100)
        val mergedReleaseDate = pickString(existing?.releaseDate.orEmpty(), incoming.releaseDate, preferIncoming).take(32)
        val mergedLang = pickString(existing?.originalLanguage.orEmpty(), incoming.originalLanguage, preferIncoming).take(16)
        val mergedCountry = pickString(existing?.country.orEmpty(), incoming.country, preferIncoming).take(80)
        val mergedRuntime = pickInt(existing?.runtimeMinutes ?: 0, incoming.runtimeMinutes, preferIncoming).coerceIn(0, 10_000)
        val mergedStatus = pickString(existing?.status.orEmpty(), incoming.status, preferIncoming).take(60)

        val mergedGenres = ((existing?.genres.orEmpty()) + incoming.genres)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase(Locale.US) }
            .take(12)
        val mergedStudios = ((existing?.studios.orEmpty()) + incoming.studios)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase(Locale.US) }
            .take(12)

        val mergedPoster = pickString(existing?.posterUrl.orEmpty(), incoming.posterUrl, preferIncoming).take(1000)
        val mergedBackdrop = pickString(existing?.backdropUrl.orEmpty(), incoming.backdropUrl, preferIncoming).take(1000)

        val tmdbRating = pickDouble(
            existing?.tmdbRating ?: 0.0,
            if (incoming.sourceRatings.tmdb > 0.0) incoming.sourceRatings.tmdb
            else if (incoming.primaryProvider == ProviderId.TMDB) incoming.rating else 0.0
        ).coerceIn(0.0, 10.0)

        val anilistRating = pickDouble(
            existing?.anilistRating ?: 0.0,
            if (incoming.sourceRatings.anilist > 0.0) incoming.sourceRatings.anilist
            else if (incoming.primaryProvider == ProviderId.ANILIST) incoming.rating else 0.0
        ).coerceIn(0.0, 10.0)

        val movieboxRating = pickDouble(
            existing?.movieboxRating ?: 0.0,
            if (incoming.sourceRatings.moviebox > 0.0) incoming.sourceRatings.moviebox
            else if (incoming.primaryProvider == ProviderId.MOVIEBOX) incoming.rating else 0.0
        ).coerceIn(0.0, 10.0)

        val averageRating = SourceRatings(tmdbRating, anilistRating, movieboxRating).bestAverage()
        val popularity = max(existing?.popularity ?: 0.0, incoming.popularity).coerceAtLeast(0.0)

        val imdbId = pickNonBlank(existing?.imdbId.orEmpty(), incoming.externalIds.imdbId).take(32)
        val tmdbId = pickNonBlank(existing?.tmdbId.orEmpty(), incoming.externalIds.tmdbId).take(32)
        val anilistId = pickNonBlank(existing?.anilistId.orEmpty(), incoming.externalIds.anilistId).take(32)
        val movieboxId = pickNonBlank(existing?.movieboxId.orEmpty(), incoming.externalIds.movieboxId).take(128)

        val category = inferCategory(
            explicit = incoming.category,
            existingCategory = existing?.category,
            mediaType = resolvedType,
            language = mergedLang,
            genres = mergedGenres
        )

        val primaryProvider = if (preferIncoming) incoming.primaryProvider.wireValue
        else existing?.primaryProvider ?: incoming.primaryProvider.wireValue

        val docId = existing?.id?.ifBlank { null }
            ?: FirestoreIdUtils.canonicalMediaId(
                provider = incoming.primaryProvider,
                mediaType = resolvedType,
                externalId = incoming.externalIds.tmdbId.ifBlank {
                    incoming.externalIds.anilistId.ifBlank {
                        incoming.externalIds.movieboxId.ifBlank { incoming.subjectId }
                    }
                }
            )

        val searchTokens = buildSearchTokens(
            title = mergedTitle,
            originalTitle = mergedOriginalTitle,
            alternateTitles = altTitles.toList(),
            genres = mergedGenres,
            year = mergedYear
        )

        val draft = CatalogueMediaRecord(
            id = docId,
            title = mergedTitle,
            originalTitle = mergedOriginalTitle,
            normalizedTitle = mergedNorm,
            alternateTitles = altTitles.take(15),
            searchTokens = searchTokens,
            overview = mergedOverview,
            mediaType = resolvedType.wireValue,
            category = category.wireValue,
            releaseDate = mergedReleaseDate,
            releaseYear = mergedYear,
            originalLanguage = mergedLang,
            country = mergedCountry,
            runtimeMinutes = mergedRuntime,
            status = mergedStatus,
            genres = mergedGenres,
            studios = mergedStudios,
            posterUrl = mergedPoster,
            backdropUrl = mergedBackdrop,
            popularity = popularity,
            averageRating = averageRating,
            tmdbRating = tmdbRating,
            anilistRating = anilistRating,
            movieboxRating = movieboxRating,
            imdbId = imdbId,
            tmdbId = tmdbId,
            anilistId = anilistId,
            movieboxId = movieboxId,
            primaryProvider = primaryProvider,
            completenessScore = 0,
            createdAt = existing?.createdAt,
            updatedAt = existing?.updatedAt,
            lastSyncedAt = existing?.lastSyncedAt
        )
        return draft.copy(completenessScore = computeCompleteness(draft))
    }

    /**
     * Deduplicate a mixed list of MediaItems returned by multiple live providers
     * + Cloud Catalogue for unified search/discovery UI without dropping metadata.
     */
    fun deduplicateLiveItems(items: List<MediaItem>): Pair<List<MediaItem>, Int> {
        val merged = mutableListOf<MediaItem>()
        var suppressed = 0

        for (item in items) {
            val normTitle = normalizeTitle(item.title)
            val year = extractYear(item.releaseYear.ifBlank { item.releaseDate })

            val matchIdx = merged.indexOfFirst { existing ->
                val sameExternalId =
                    (item.externalIds.imdbId.isNotBlank() && item.externalIds.imdbId == existing.externalIds.imdbId) ||
                        (item.externalIds.tmdbId.isNotBlank() && item.externalIds.tmdbId == existing.externalIds.tmdbId &&
                            compatibleMediaType(item.mediaType, existing.mediaType)) ||
                        (item.externalIds.anilistId.isNotBlank() && item.externalIds.anilistId == existing.externalIds.anilistId) ||
                        (item.externalIds.movieboxId.isNotBlank() && item.externalIds.movieboxId == existing.externalIds.movieboxId)

                if (sameExternalId) return@indexOfFirst true

                if (!compatibleMediaType(item.mediaType, existing.mediaType)) return@indexOfFirst false
                val existingNorm = normalizeTitle(existing.title)
                val existingYear = extractYear(existing.releaseYear.ifBlank { existing.releaseDate })
                val yearCompatible = year == 0 || existingYear == 0 || abs(year - existingYear) <= 1
                yearCompatible && (normTitle == existingNorm || similarity(normTitle, existingNorm) >= 0.92)
            }

            if (matchIdx >= 0) {
                suppressed++
                val existing = merged[matchIdx]
                merged[matchIdx] = combineLiveMediaItems(existing, item)
            } else {
                merged.add(item)
            }
        }
        return merged to suppressed
    }

    fun computeCompleteness(record: CatalogueMediaRecord): Int {
        var score = 0
        if (record.title.isNotBlank()) score += 12
        if (record.overview.length >= 20) score += 14
        if (record.posterUrl.isNotBlank()) score += 14
        if (record.backdropUrl.isNotBlank()) score += 10
        if (record.releaseYear > 0) score += 8
        if (record.genres.isNotEmpty()) score += 10
        if (record.averageRating > 0.0) score += 8
        if (record.originalLanguage.isNotBlank()) score += 6
        if (record.runtimeMinutes > 0) score += 6
        if (record.studios.isNotEmpty() || record.country.isNotBlank()) score += 6
        if (record.imdbId.isNotBlank() || record.tmdbId.isNotBlank() || record.anilistId.isNotBlank()) score += 6
        return score.coerceIn(0, 100)
    }

    fun similarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val dice = diceCoefficient(a, b)
        val lev = normalizedLevenshtein(a, b)
        return (dice * 0.55 + lev * 0.45).coerceIn(0.0, 1.0)
    }

    private fun diceCoefficient(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val bigramsA = a.windowed(2).groupingBy { it }.eachCount()
        val bigramsB = b.windowed(2).groupingBy { it }.eachCount()
        var overlap = 0
        for ((k, countA) in bigramsA) {
            val countB = bigramsB[k] ?: 0
            overlap += min(countA, countB)
        }
        val total = (a.length - 1) + (b.length - 1)
        return if (total == 0) 0.0 else (2.0 * overlap) / total.toDouble()
    }

    private fun normalizedLevenshtein(a: String, b: String): Double {
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen.toDouble())
    }

    private fun combineLiveMediaItems(primary: MediaItem, secondary: MediaItem): MediaItem {
        val keepPrimary = primary.inCloudCatalogue ||
            providerPriority(primary.primaryProvider, primary.mediaType) >=
            providerPriority(secondary.primaryProvider, secondary.mediaType)
        val base = if (keepPrimary) primary else secondary
        val other = if (keepPrimary) secondary else primary
        return base.copy(
            posterUrl = base.posterUrl.ifBlank { other.posterUrl },
            backdropUrl = base.backdropUrl.ifBlank { other.backdropUrl },
            releaseYear = base.releaseYear.ifBlank { other.releaseYear },
            description = if (base.description.length >= other.description.length) base.description else other.description,
            genres = (base.genres + other.genres).distinctBy { it.lowercase(Locale.US) }.take(6),
            rating = if (base.rating > 0.0) base.rating else other.rating,
            externalIds = ExternalIdSet(
                imdbId = base.externalIds.imdbId.ifBlank { other.externalIds.imdbId },
                tmdbId = base.externalIds.tmdbId.ifBlank { other.externalIds.tmdbId },
                anilistId = base.externalIds.anilistId.ifBlank { other.externalIds.anilistId },
                movieboxId = base.externalIds.movieboxId.ifBlank { other.externalIds.movieboxId }
            ),
            sourceRatings = SourceRatings(
                tmdb = if (base.sourceRatings.tmdb > 0.0) base.sourceRatings.tmdb else other.sourceRatings.tmdb,
                anilist = if (base.sourceRatings.anilist > 0.0) base.sourceRatings.anilist else other.sourceRatings.anilist,
                moviebox = if (base.sourceRatings.moviebox > 0.0) base.sourceRatings.moviebox else other.sourceRatings.moviebox
            ),
            inCloudCatalogue = base.inCloudCatalogue || other.inCloudCatalogue
        )
    }

    private fun compatibleMediaType(a: MediaType, b: MediaType): Boolean {
        if (a == b) return true
        // Anime can appear as SERIES or MOVIE in TMDB/MovieBox
        return a == MediaType.ANIME || b == MediaType.ANIME
    }

    private fun resolveMediaType(existing: CatalogueMediaRecord?, incoming: MediaItem): MediaType {
        if (incoming.mediaType == MediaType.ANIME || existing?.mediaType == MediaType.ANIME.wireValue) {
            return MediaType.ANIME
        }
        return if (existing != null) MediaType.fromRaw(existing.mediaType) else incoming.mediaType
    }

    private fun providerPriority(provider: ProviderId, mediaType: MediaType): Int = when (mediaType) {
        MediaType.ANIME -> when (provider) {
            ProviderId.ANILIST -> 30
            ProviderId.TMDB -> 20
            ProviderId.MOVIEBOX -> 10
        }
        MediaType.MOVIE, MediaType.SERIES -> when (provider) {
            ProviderId.TMDB -> 30
            ProviderId.ANILIST -> 15
            ProviderId.MOVIEBOX -> 10
        }
    }

    private fun inferCategory(
        explicit: CatalogueCategory,
        existingCategory: String?,
        mediaType: MediaType,
        language: String,
        genres: List<String>
    ): CatalogueCategory {
        if (explicit != CatalogueCategory.ALL) return explicit
        if (!existingCategory.isNullOrBlank() && existingCategory != CatalogueCategory.ALL.wireValue) {
            return CatalogueCategory.fromRaw(existingCategory)
        }
        val lang = language.lowercase(Locale.US)
        val genreSet = genres.map { it.lowercase(Locale.US) }.toSet()
        return when {
            mediaType == MediaType.ANIME -> CatalogueCategory.ANIME
            "documentary" in genreSet -> CatalogueCategory.DOCUMENTARY
            "animation" in genreSet -> CatalogueCategory.ANIMATION
            mediaType == MediaType.SERIES && lang == "ko" -> CatalogueCategory.KDRAMA
            mediaType == MediaType.SERIES && lang == "ja" -> CatalogueCategory.JDRAMA
            mediaType == MediaType.SERIES && lang in setOf("zh", "cn", "zh-cn", "zh-tw") -> CatalogueCategory.CDRAMA
            lang in setOf("hi", "ta", "te", "ml", "kn", "bn", "mr", "pa") -> CatalogueCategory.BOLLYWOOD
            mediaType == MediaType.SERIES -> CatalogueCategory.TV_SERIES
            lang.isNotBlank() && lang != "en" -> CatalogueCategory.INTERNATIONAL
            else -> CatalogueCategory.MOVIES
        }
    }

    private fun allNormalizedTitles(record: CatalogueMediaRecord): Set<String> = buildSet {
        if (record.normalizedTitle.isNotBlank()) add(record.normalizedTitle)
        if (record.title.isNotBlank()) add(normalizeTitle(record.title))
        if (record.originalTitle.isNotBlank()) add(normalizeTitle(record.originalTitle))
        record.alternateTitles.forEach { alt ->
            val n = normalizeTitle(alt)
            if (n.isNotBlank()) add(n)
        }
    }

    private fun pickString(existing: String, incoming: String, preferIncoming: Boolean): String = when {
        existing.isBlank() -> incoming.trim()
        incoming.isBlank() -> existing.trim()
        preferIncoming -> incoming.trim()
        else -> existing.trim()
    }

    private fun pickLongerOrPreferred(existing: String, incoming: String, preferIncoming: Boolean): String = when {
        existing.isBlank() -> incoming.trim()
        incoming.isBlank() -> existing.trim()
        incoming.length > existing.length + 40 -> incoming.trim()
        existing.length > incoming.length + 40 -> existing.trim()
        preferIncoming -> incoming.trim()
        else -> existing.trim()
    }

    private fun pickInt(existing: Int, incoming: Int, preferIncoming: Boolean): Int = when {
        existing <= 0 -> incoming
        incoming <= 0 -> existing
        preferIncoming -> incoming
        else -> existing
    }

    private fun pickDouble(existing: Double, incoming: Double): Double =
        if (incoming > 0.0) incoming else existing

    private fun pickNonBlank(existing: String, incoming: String): String =
        existing.trim().ifBlank { incoming.trim() }
}
