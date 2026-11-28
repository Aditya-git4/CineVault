package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties

@Keep
@IgnoreExtraProperties
data class WatchlistEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val subjectId: String = "",
    val title: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val releaseYear: String = "",
    val rating: Double = 0.0,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
) {
    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = subjectId,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        mediaType = MediaType.fromRaw(mediaType),
        releaseYear = releaseYear,
        rating = rating
    )
}

@Keep
@IgnoreExtraProperties
data class WatchProgressEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val subjectId: String = "",
    val title: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val episodeTitle: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val completed: Boolean = false,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
) {
    val progressFraction: Float
        get() = if (durationMs > 0L) {
            (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val remainingMinutes: Int
        get() = if (durationMs > positionMs) {
            ((durationMs - positionMs) / 60_000L).toInt().coerceAtLeast(1)
        } else {
            0
        }

    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = subjectId,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        mediaType = MediaType.fromRaw(mediaType)
    )
}

@Keep
@IgnoreExtraProperties
data class FavoriteEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val mediaId: String = "",
    val title: String = "",
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val releaseYear: String = "",
    val rating: Double = 0.0,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
) {
    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = mediaId,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        mediaType = MediaType.fromRaw(mediaType),
        releaseYear = releaseYear,
        rating = rating
    )
}

@Keep
@IgnoreExtraProperties
data class UserReviewEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val mediaId: String = "",
    val title: String = "",
    val posterUrl: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val personalRating: Double = 0.0,
    val note: String = "",
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
) {
    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = mediaId,
        title = title,
        posterUrl = posterUrl,
        mediaType = MediaType.fromRaw(mediaType),
        rating = personalRating
    )
}

@Keep
@IgnoreExtraProperties
data class CatalogueMediaRecord(
    @DocumentId val id: String = "",
    val title: String = "",
    val originalTitle: String = "",
    val normalizedTitle: String = "",
    val alternateTitles: List<String> = emptyList(),
    val searchTokens: List<String> = emptyList(),
    val overview: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val category: String = CatalogueCategory.MOVIES.wireValue,
    val releaseDate: String = "",
    val releaseYear: Int = 0,
    val originalLanguage: String = "",
    val country: String = "",
    val runtimeMinutes: Int = 0,
    val status: String = "",
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val popularity: Double = 0.0,
    val averageRating: Double = 0.0,
    val tmdbRating: Double = 0.0,
    val anilistRating: Double = 0.0,
    val movieboxRating: Double = 0.0,
    val imdbId: String = "",
    val tmdbId: String = "",
    val anilistId: String = "",
    val movieboxId: String = "",
    val primaryProvider: String = ProviderId.TMDB.wireValue,
    val completenessScore: Int = 0,
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null,
    val lastSyncedAt: Timestamp? = null
) {
    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = id,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        mediaType = MediaType.fromRaw(mediaType),
        releaseYear = if (releaseYear > 0) releaseYear.toString() else "",
        rating = averageRating,
        genres = genres,
        description = overview,
        originalTitle = originalTitle,
        releaseDate = releaseDate,
        originalLanguage = originalLanguage,
        country = country,
        runtimeMinutes = runtimeMinutes,
        status = status,
        studios = studios,
        alternateTitles = alternateTitles,
        popularity = popularity,
        category = CatalogueCategory.fromRaw(category),
        primaryProvider = ProviderId.fromRaw(primaryProvider),
        externalIds = ExternalIdSet(
            imdbId = imdbId,
            tmdbId = tmdbId,
            anilistId = anilistId,
            movieboxId = movieboxId
        ),
        sourceRatings = SourceRatings(
            tmdb = tmdbRating,
            anilist = anilistRating,
            moviebox = movieboxRating
        ),
        inCloudCatalogue = true
    )
}

@Keep
@IgnoreExtraProperties
data class MediaCreditDoc(
    @DocumentId val id: String = "",
    val name: String = "",
    val role: String = "CAST",
    val characterOrJob: String = "",
    val profileUrl: String = "",
    val provider: String = ProviderId.TMDB.wireValue,
    val orderIndex: Int = 0,
    val updatedAt: Timestamp? = null
) {
    fun toCreditItem(): CreditItem = CreditItem(
        name = name,
        role = role,
        characterOrJob = characterOrJob,
        profileUrl = profileUrl,
        provider = ProviderId.fromRaw(provider)
    )
}

@Keep
@IgnoreExtraProperties
data class MediaSeasonDoc(
    @DocumentId val id: String = "",
    val seasonNumber: Int = 1,
    val title: String = "",
    val overview: String = "",
    val posterUrl: String = "",
    val episodeCount: Int = 0,
    val airDate: String = "",
    val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class MediaEpisodeDoc(
    @DocumentId val id: String = "",
    val seasonNumber: Int = 1,
    val episodeNumber: Int = 1,
    val title: String = "",
    val overview: String = "",
    val thumbnailUrl: String = "",
    val runtimeMinutes: Int = 0,
    val airDate: String = "",
    val updatedAt: Timestamp? = null
) {
    fun toEpisodeItem(): EpisodeItem = EpisodeItem(
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        title = title,
        overview = overview,
        thumbnailUrl = thumbnailUrl,
        durationMinutes = runtimeMinutes,
        airDate = airDate,
        episodeId = id
    )
}

@Keep
@IgnoreExtraProperties
data class MediaImageDoc(
    @DocumentId val id: String = "",
    val imageType: String = "POSTER",
    val url: String = "",
    val provider: String = ProviderId.TMDB.wireValue,
    val aspectRatio: Double = 0.67,
    val updatedAt: Timestamp? = null
) {
    fun toMediaImageItem(): MediaImageItem = MediaImageItem(
        imageType = imageType,
        url = url,
        provider = ProviderId.fromRaw(provider),
        aspectRatio = aspectRatio
    )
}

@Keep
@IgnoreExtraProperties
data class ExternalIdDoc(
    @DocumentId val id: String = "",
    val mediaId: String = "",
    val provider: String = ProviderId.TMDB.wireValue,
    val externalId: String = "",
    val mediaType: String = MediaType.MOVIE.wireValue,
    val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class IngestionJobDoc(
    @DocumentId val id: String = "",
    val provider: String = ProviderId.ANILIST.wireValue,
    val category: String = CatalogueCategory.ANIME.wireValue,
    val status: String = "QUEUED",
    val currentPage: Int = 0,
    val maxPages: Int = 1,
    val processedCount: Int = 0,
    val insertedCount: Int = 0,
    val updatedCount: Int = 0,
    val duplicateCandidateCount: Int = 0,
    val errorCount: Int = 0,
    val lastError: String = "",
    val triggeredByUid: String = "",
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class IngestionLogDoc(
    @DocumentId val id: String = "",
    val level: String = "INFO",
    val message: String = "",
    val page: Int = 0,
    val createdAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class IngestionStateDoc(
    @DocumentId val id: String = "",
    val provider: String = ProviderId.ANILIST.wireValue,
    val category: String = CatalogueCategory.ANIME.wireValue,
    val lastCompletedPage: Int = 0,
    val totalSynced: Int = 0,
    val lastStatus: String = "IDLE",
    val lastError: String = "",
    val lastSyncedAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class DuplicateCandidateDoc(
    @DocumentId val id: String = "",
    val existingMediaId: String = "",
    val existingTitle: String = "",
    val incomingProvider: String = ProviderId.TMDB.wireValue,
    val incomingExternalId: String = "",
    val incomingTitle: String = "",
    val incomingYear: Int = 0,
    val mediaType: String = MediaType.MOVIE.wireValue,
    val similarityScore: Double = 0.0,
    val status: String = "PENDING",
    val createdAt: Timestamp? = null,
    val updatedAt: Timestamp? = null
)

data class CatalogueStats(
    val totalTitles: Int = 0,
    val moviesCount: Int = 0,
    val seriesCount: Int = 0,
    val animeCount: Int = 0,
    val dramaCount: Int = 0,
    val averageCompleteness: Int = 0,
    val pendingDuplicates: Int = 0
)

object FirestoreIdUtils {
    private val INVALID_CHARS = Regex("[^a-zA-Z0-9_\\-]")

    fun sanitizeId(raw: String, fallbackPrefix: String = "item"): String {
        val cleaned = raw.trim().replace(INVALID_CHARS, "_").take(120)
        return cleaned.ifBlank { "${fallbackPrefix}_${raw.hashCode().toUInt()}" }
    }

    fun progressDocumentId(subjectId: String, mediaType: MediaType, season: Int, episode: Int): String {
        val base = sanitizeId(subjectId, "media")
        return if ((mediaType == MediaType.SERIES || mediaType == MediaType.ANIME) && season > 0 && episode > 0) {
            "${base.take(100)}_s${season}_e${episode}"
        } else {
            base
        }
    }

    fun externalLookupKey(provider: String, mediaType: MediaType, externalId: String): String {
        val raw = "${provider.lowercase()}_${mediaType.wireValue.lowercase()}_${externalId.trim()}"
        return sanitizeId(raw, "ext")
    }

    fun canonicalMediaId(provider: ProviderId, mediaType: MediaType, externalId: String): String {
        val raw = "${provider.wireValue.lowercase()}_${mediaType.wireValue.lowercase()}_${externalId.trim()}"
        return sanitizeId(raw, "med")
    }

    fun stateDocId(provider: ProviderId, category: CatalogueCategory): String =
        sanitizeId("${provider.wireValue.lowercase()}_${category.wireValue.lowercase()}", "state")
}
