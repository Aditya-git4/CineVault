package com.example.data.model

enum class MediaType(val wireValue: String, val label: String) {
    MOVIE("MOVIE", "Movie"),
    SERIES("SERIES", "Series"),
    ANIME("ANIME", "Anime");

    companion object {
        fun fromRaw(raw: String?): MediaType {
            val normalized = raw?.trim()?.uppercase().orEmpty()
            return when {
                normalized in setOf("ANIME", "MANGA_ANIME", "OVA", "ONA") -> ANIME
                normalized in setOf("SERIES", "TV", "TV_SERIES", "SHOW", "EPISODE", "DRAMA", "2") -> SERIES
                else -> MOVIE
            }
        }
    }
}

enum class ProviderId(val wireValue: String, val displayName: String) {
    TMDB("TMDB", "TMDB"),
    ANILIST("ANILIST", "AniList"),
    MOVIEBOX("MOVIEBOX", "MovieBox");

    companion object {
        fun fromRaw(raw: String?): ProviderId =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: MOVIEBOX
    }
}

enum class CatalogueCategory(
    val wireValue: String,
    val label: String,
    val defaultMediaType: MediaType? = null,
    val languageCode: String = ""
) {
    ALL("ALL", "All", null, ""),
    MOVIES("MOVIES", "Movies", MediaType.MOVIE, ""),
    TV_SERIES("TV_SERIES", "TV Series", MediaType.SERIES, ""),
    ANIME("ANIME", "Anime", MediaType.ANIME, "ja"),
    KDRAMA("KDRAMA", "K-Drama", MediaType.SERIES, "ko"),
    JDRAMA("JDRAMA", "J-Drama", MediaType.SERIES, "ja"),
    CDRAMA("CDRAMA", "C-Drama", MediaType.SERIES, "zh"),
    BOLLYWOOD("BOLLYWOOD", "Bollywood", MediaType.MOVIE, "hi"),
    DOCUMENTARY("DOCUMENTARY", "Documentaries", MediaType.MOVIE, ""),
    ANIMATION("ANIMATION", "Animation", MediaType.MOVIE, ""),
    INTERNATIONAL("INTERNATIONAL", "International", null, "");

    companion object {
        fun fromRaw(raw: String?): CatalogueCategory =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

data class DiscoverFilter(
    val category: CatalogueCategory = CatalogueCategory.ALL,
    val mediaType: MediaType? = null,
    val genre: String = "",
    val releaseYear: Int? = null,
    val language: String = "",
    val sortBy: String = "POPULARITY"
)

data class SourceRatings(
    val tmdb: Double = 0.0,
    val anilist: Double = 0.0,
    val moviebox: Double = 0.0
) {
    fun bestAverage(): Double {
        val values = listOf(tmdb, anilist, moviebox).filter { it > 0.0 }
        return if (values.isEmpty()) 0.0 else (values.sum() / values.size).coerceIn(0.0, 10.0)
    }
}

data class ExternalIdSet(
    val imdbId: String = "",
    val tmdbId: String = "",
    val anilistId: String = "",
    val malId: String = "",
    val movieboxId: String = "",
    val mxplayerId: String = "",
    val hianimeId: String = ""
)

data class CreditItem(
    val name: String,
    val role: String = "CAST", // CAST, CREW, CHARACTER, STAFF, STUDIO
    val characterOrJob: String = "",
    val profileUrl: String = "",
    val provider: ProviderId = ProviderId.TMDB
)

data class MediaImageItem(
    val imageType: String = "POSTER", // POSTER, BACKDROP, LOGO
    val url: String,
    val provider: ProviderId = ProviderId.TMDB,
    val aspectRatio: Double = 0.67
)

data class ProviderCapability(
    val provider: ProviderId,
    val configured: Boolean,
    val supportsMovies: Boolean,
    val supportsSeries: Boolean,
    val supportsAnime: Boolean,
    val supportsStreaming: Boolean,
    val statusDetail: String
)

enum class StreamRoutingMode(val key: String, val label: String, val subtitle: String) {
    DIRECT("DIRECT", "Direct Stream", "Play resolved CDN URLs directly with hardware decoding"),
    PROXY_MEDIA("PROXY_MEDIA", "Proxy Media (/proxy-media)", "Route CDN streams through your FastAPI server to bypass blocks"),
    PLAY_COMPAT("PLAY_COMPAT", "Compat Transcode (/play-compat)", "Server-side FFmpeg H.264 compatibility stream for tricky codecs");

    companion object {
        fun fromKey(raw: String?): StreamRoutingMode =
            entries.firstOrNull { it.key == raw } ?: DIRECT
    }
}

data class EndpointPaths(
    val homePath: String = "/home",
    val searchPath: String = "/search",
    val detailPath: String = "/detail",
    val episodesPath: String = "/episodes",
    val streamPath: String = "/stream",
    val subtitlesPath: String = "/subtitles",
    val proxyMediaPath: String = "/proxy-media",
    val playCompatPath: String = "/play-compat"
)

data class ServerConfig(
    val baseUrl: String = "",
    val authToken: String = "",
    val workerBaseUrl: String = "",
    val secondaryWorkerBaseUrl: String = "",
    val routingMode: StreamRoutingMode = StreamRoutingMode.DIRECT,
    val preferredQuality: String = "AUTO",
    val preferredSpeed: Float = 1.0f,
    val preferredSubtitleLang: String = "English",
    val preferredAudio: String = "sub", // "sub" or "dub" (anime)
    val preferredAudioLanguage: String = "auto", // "auto", "hi", "en", "dual" (movies/series)
    val endpoints: EndpointPaths = EndpointPaths(),
    val recentSearches: List<String> = emptyList()
) {
    val isConfigured: Boolean
        get() = baseUrl.trim().let { it.startsWith("http://") || it.startsWith("https://") }

    val normalizedBaseUrl: String
        get() = baseUrl.trim().trimEnd('/')

    val isWorkerConfigured: Boolean
        get() = workerBaseUrl.trim().let { it.startsWith("http://") || it.startsWith("https://") }

    val normalizedWorkerBaseUrl: String
        get() = workerBaseUrl.trim().trimEnd('/')

    val isSecondaryWorkerConfigured: Boolean
        get() = secondaryWorkerBaseUrl.trim().let { it.startsWith("http://") || it.startsWith("https://") }

    val normalizedSecondaryWorkerBaseUrl: String
        get() = secondaryWorkerBaseUrl.trim().trimEnd('/')

    /** Ordered list of configured Cloud Playback API backends: Primary (AWS EC2) first, optional Secondary failover second. */
    val workerCandidateUrls: List<String>
        get() = buildList {
            if (isWorkerConfigured) add(normalizedWorkerBaseUrl)
            if (isSecondaryWorkerConfigured && normalizedSecondaryWorkerBaseUrl != normalizedWorkerBaseUrl) {
                add(normalizedSecondaryWorkerBaseUrl)
            }
        }

    val hasAnyCloudBackend: Boolean
        get() = workerCandidateUrls.isNotEmpty()
}

data class MediaItem(
    val subjectId: String,
    val title: String,
    val posterUrl: String = "",
    val backdropUrl: String = "",
    val mediaType: MediaType = MediaType.MOVIE,
    val releaseYear: String = "",
    val rating: Double = 0.0,
    val genres: List<String> = emptyList(),
    val description: String = "",
    val qualityBadge: String = "",
    val originalTitle: String = "",
    val releaseDate: String = "",
    val originalLanguage: String = "",
    val country: String = "",
    val runtimeMinutes: Int = 0,
    val status: String = "",
    val studios: List<String> = emptyList(),
    val alternateTitles: List<String> = emptyList(),
    val popularity: Double = 0.0,
    val category: CatalogueCategory = CatalogueCategory.ALL,
    val primaryProvider: ProviderId = ProviderId.MOVIEBOX,
    val externalIds: ExternalIdSet = ExternalIdSet(),
    val sourceRatings: SourceRatings = SourceRatings(),
    val inCloudCatalogue: Boolean = false
)

data class MediaShelf(
    val id: String,
    val title: String,
    val items: List<MediaItem>,
    val subtitle: String = "",
    val sourceBadge: String = ""
)

data class HomeFeed(
    val hero: MediaItem?,
    val shelves: List<MediaShelf>
)

data class PagedMediaResult(
    val items: List<MediaItem>,
    val page: Int,
    val hasNextPage: Boolean,
    val totalPages: Int = page,
    val sourceLabel: String = "",
    val duplicatesSuppressed: Int = 0
)

data class EpisodeItem(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val title: String,
    val overview: String = "",
    val thumbnailUrl: String = "",
    val durationMinutes: Int = 0,
    val airDate: String = "",
    val episodeId: String = ""
)

data class SeasonGroup(
    val seasonNumber: Int,
    val label: String,
    val episodes: List<EpisodeItem>,
    val overview: String = "",
    val posterUrl: String = "",
    val airDate: String = ""
)

data class MediaDetail(
    val item: MediaItem,
    val durationLabel: String = "",
    val country: String = "",
    val cast: List<String> = emptyList(),
    val credits: List<CreditItem> = emptyList(),
    val images: List<MediaImageItem> = emptyList(),
    val seasons: List<SeasonGroup> = emptyList(),
    val related: List<MediaItem> = emptyList(),
    val relatedSeasons: List<MediaItem> = emptyList(),
    val studios: List<String> = emptyList(),
    val status: String = "",
    val originalTitle: String = "",
    val originalLanguage: String = "",
    val sourceRatings: SourceRatings = SourceRatings(),
    val externalIds: ExternalIdSet = ExternalIdSet(),
    val completenessScore: Int = 0,
    val trailerUrl: String = "",
    val trailerTitle: String = "",
    val audioAvailabilityHint: String = ""
)

data class PersonalMediaItem(
    val id: String,
    val sourceKind: String = "USER_URL", // USER_URL or JELLYFIN
    val title: String,
    val mediaType: MediaType = MediaType.MOVIE,
    val streamUrl: String = "",
    val subtitleUrl: String = "",
    val subtitleLabel: String = "",
    val posterUrl: String = "",
    val format: String = "AUTO",
    val notes: String = "",
    val headers: Map<String, String> = emptyMap()
) {
    fun toMediaItem(): MediaItem = MediaItem(
        subjectId = id,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = posterUrl,
        mediaType = mediaType,
        qualityBadge = if (sourceKind == "JELLYFIN") "Jellyfin" else format
    )
}

data class PersonalMediaLibrary(
    val items: List<PersonalMediaItem> = emptyList(),
    val jellyfinConfigured: Boolean = false
)

data class StreamSource(
    val url: String,
    val qualityLabel: String,
    val format: String = "",
    val headers: Map<String, String> = emptyMap(),
    val sizeLabel: String = ""
)

data class SubtitleTrack(
    val id: String,
    val language: String,
    val label: String,
    val url: String,
    val mimeType: String
)

data class StreamBundle(
    val subjectId: String,
    val sources: List<StreamSource>,
    val subtitles: List<SubtitleTrack>
)

data class ServerDiagnostics(
    val isChecking: Boolean = false,
    val reachable: Boolean? = null,
    val statusCode: Int? = null,
    val latencyMs: Long? = null,
    val serverTitle: String = "",
    val detectedRoutes: List<String> = emptyList(),
    val summary: String = "",
    val hint: String = ""
)
