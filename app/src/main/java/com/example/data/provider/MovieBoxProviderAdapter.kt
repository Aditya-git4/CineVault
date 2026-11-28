package com.example.data.provider

import com.example.data.model.CatalogueCategory
import com.example.data.model.CreditItem
import com.example.data.model.DiscoverFilter
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.PagedMediaResult
import com.example.data.model.ProviderCapability
import com.example.data.model.ProviderId
import com.example.data.model.ServerConfig
import com.example.data.model.SourceRatings
import com.example.data.remote.MovieBoxApiClient

class MovieBoxProviderAdapter(
    private val apiClient: MovieBoxApiClient,
    private val serverConfigProvider: () -> ServerConfig
) : MetadataProvider {

    override val id: ProviderId = ProviderId.MOVIEBOX

    override val capability: ProviderCapability
        get() {
            val cfg = serverConfigProvider()
            return ProviderCapability(
                provider = ProviderId.MOVIEBOX,
                configured = cfg.isConfigured,
                supportsMovies = true,
                supportsSeries = true,
                supportsAnime = true,
                supportsStreaming = true,
                statusDetail = if (cfg.isConfigured) {
                    "Self-hosted FastAPI at ${cfg.normalizedBaseUrl.removePrefix("https://").removePrefix("http://")}"
                } else {
                    "Configure self-hosted moviebox-internal-api URL in Server tab for streaming & MovieBox feeds"
                }
            )
        }

    override suspend fun discover(
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> {
        val cfg = serverConfigProvider()
        if (!cfg.isConfigured) {
            return Result.failure(
                ProviderNotConfiguredException(
                    ProviderId.MOVIEBOX,
                    "MovieBox FastAPI server URL is not configured."
                )
            )
        }
        // MovieBox /home is single-page; return empty on subsequent pages so resumable loops terminate cleanly
        if (page > 1) {
            return Result.success(PagedMediaResult(emptyList(), page, hasNextPage = false, totalPages = 1, sourceLabel = "MovieBox"))
        }
        return apiClient.fetchHomeFeed(cfg).map { feed ->
            val allItems = buildList {
                feed.hero?.let { add(it) }
                feed.shelves.forEach { shelf -> addAll(shelf.items) }
            }.distinctBy { it.subjectId }
                .map { decorateMovieBoxItem(it, filter.category) }
                .filter { item ->
                    filter.mediaType == null || item.mediaType == filter.mediaType
                }

            PagedMediaResult(
                items = allItems,
                page = 1,
                hasNextPage = false,
                totalPages = 1,
                sourceLabel = "MovieBox"
            )
        }
    }

    override suspend fun search(
        query: String,
        filter: DiscoverFilter,
        page: Int
    ): Result<PagedMediaResult> {
        val cfg = serverConfigProvider()
        if (!cfg.isConfigured) {
            return Result.failure(
                ProviderNotConfiguredException(
                    ProviderId.MOVIEBOX,
                    "MovieBox FastAPI server URL is not configured."
                )
            )
        }
        if (page > 1) {
            return Result.success(PagedMediaResult(emptyList(), page, hasNextPage = false, totalPages = 1, sourceLabel = "MovieBox"))
        }
        return apiClient.searchMedia(cfg, query, filter.mediaType).map { items ->
            PagedMediaResult(
                items = items.map { decorateMovieBoxItem(it, filter.category) },
                page = 1,
                hasNextPage = false,
                totalPages = 1,
                sourceLabel = "MovieBox"
            )
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        mediaTypeHint: MediaType?
    ): Result<MediaDetail> {
        val cfg = serverConfigProvider()
        if (!cfg.isConfigured) {
            return Result.failure(
                ProviderNotConfiguredException(
                    ProviderId.MOVIEBOX,
                    "MovieBox FastAPI server URL is not configured."
                )
            )
        }
        val rawSubjectId = externalId.removePrefix("moviebox_movie_")
            .removePrefix("moviebox_series_")
            .removePrefix("moviebox_anime_")
        return apiClient.fetchMediaDetail(cfg, rawSubjectId).map { detail ->
            val decorated = decorateMovieBoxItem(detail.item, CatalogueCategory.ALL)
            detail.copy(
                item = decorated,
                credits = detail.cast.map { CreditItem(it, "CAST", "", "", ProviderId.MOVIEBOX) },
                sourceRatings = SourceRatings(moviebox = decorated.rating),
                externalIds = ExternalIdSet(movieboxId = rawSubjectId)
            )
        }
    }

    private fun decorateMovieBoxItem(item: MediaItem, categoryHint: CatalogueCategory): MediaItem {
        val cat = when {
            categoryHint != CatalogueCategory.ALL -> categoryHint
            item.mediaType == MediaType.SERIES -> CatalogueCategory.TV_SERIES
            item.mediaType == MediaType.ANIME -> CatalogueCategory.ANIME
            else -> CatalogueCategory.MOVIES
        }
        return item.copy(
            primaryProvider = ProviderId.MOVIEBOX,
            category = cat,
            externalIds = item.externalIds.copy(movieboxId = item.subjectId),
            sourceRatings = item.sourceRatings.copy(moviebox = item.rating)
        )
    }
}
