package com.example.data.repository

import android.util.Log
import com.example.data.merge.MatchDecision
import com.example.data.merge.MetadataMatcher
import com.example.data.model.CatalogueCategory
import com.example.data.model.CatalogueMediaRecord
import com.example.data.model.CatalogueStats
import com.example.data.model.CreditItem
import com.example.data.model.DiscoverFilter
import com.example.data.model.DuplicateCandidateDoc
import com.example.data.model.ExternalIdDoc
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.IngestionJobDoc
import com.example.data.model.IngestionLogDoc
import com.example.data.model.IngestionStateDoc
import com.example.data.model.MediaCreditDoc
import com.example.data.model.MediaDetail
import com.example.data.model.MediaEpisodeDoc
import com.example.data.model.MediaImageDoc
import com.example.data.model.MediaImageItem
import com.example.data.model.MediaItem
import com.example.data.model.MediaSeasonDoc
import com.example.data.model.MediaShelf
import com.example.data.model.MediaType
import com.example.data.model.PagedMediaResult
import com.example.data.model.ProviderCapability
import com.example.data.model.ProviderId
import com.example.data.model.SeasonGroup
import com.example.data.model.ServerConfig
import com.example.data.provider.AniListProviderAdapter
import com.example.data.provider.BackendCatalogueClient
import com.example.data.provider.MetadataProvider
import com.example.data.provider.MovieBoxProviderAdapter
import com.example.data.provider.TmdbProviderAdapter
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.Locale

data class UpsertOutcome(
    val mediaId: String,
    val inserted: Boolean,
    val updated: Boolean,
    val duplicateFlagged: Boolean
)

class CatalogueRepository(
    private val db: FirebaseFirestore,
    val aniListProvider: AniListProviderAdapter,
    val tmdbProvider: TmdbProviderAdapter,
    val movieBoxProvider: MovieBoxProviderAdapter,
    val backendCatalogueClient: BackendCatalogueClient? = null,
    private val serverConfigProvider: () -> ServerConfig = { ServerConfig() }
) {
    fun providerFor(id: ProviderId): MetadataProvider = when (id) {
        ProviderId.ANILIST -> aniListProvider
        ProviderId.TMDB -> tmdbProvider
        ProviderId.MOVIEBOX -> movieBoxProvider
    }

    private fun activeWorkerUrls(): List<String> =
        if (backendCatalogueClient != null) serverConfigProvider().workerCandidateUrls else emptyList()

    fun getProviderCapabilities(configOverride: ServerConfig? = null): List<ProviderCapability> {
        val tmdbCap = tmdbProvider.capability
        val workerUrls = if (backendCatalogueClient != null) {
            (configOverride ?: serverConfigProvider()).workerCandidateUrls
        } else emptyList()
        val effectiveTmdbCap = if (!tmdbCap.configured && workerUrls.isNotEmpty()) {
            tmdbCap.copy(
                configured = true,
                statusDetail = "Active via Cloud Backend (TMDB credentials secured server-side)"
            )
        } else {
            tmdbCap
        }
        return listOf(
            aniListProvider.capability,
            effectiveTmdbCap,
            movieBoxProvider.capability
        )
    }

    // --- Cloud Catalogue Read Operations ---

    fun observeCloudCatalogue(limitCount: Long = 120): Flow<List<CatalogueMediaRecord>> =
        db.collection("media")
            .orderBy("popularity", Query.Direction.DESCENDING)
            .limit(limitCount)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(
                    CatalogueMediaRecord::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                )
            }
            .catch { error ->
                unwrapAndLog(error, OperationType.LIST, "media")
                emit(emptyList())
            }

    suspend fun queryCloudCatalogue(
        filter: DiscoverFilter,
        queryText: String = "",
        limitCount: Long = 60
    ): List<MediaItem> {
        return try {
            val baseRef = db.collection("media")
            val normQuery = MetadataMatcher.normalizeTitle(queryText)
            val firstToken = normQuery.split(" ").firstOrNull { it.length >= 2 }

            val query = when {
                !firstToken.isNullOrBlank() -> baseRef.whereArrayContains("searchTokens", firstToken).limit(limitCount)
                filter.category != CatalogueCategory.ALL ->
                    baseRef.whereEqualTo("category", filter.category.wireValue).limit(limitCount)
                filter.mediaType != null ->
                    baseRef.whereEqualTo("mediaType", filter.mediaType.wireValue).limit(limitCount)
                else -> baseRef.orderBy("popularity", Query.Direction.DESCENDING).limit(limitCount)
            }

            val docs = query.get().await().toObjects(
                CatalogueMediaRecord::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            docs.filter { rec -> matchesClientFilter(rec, filter, normQuery) }
                .sortedByDescending { it.popularity }
                .map { it.toMediaItem() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "media")
            emptyList()
        }
    }

    /**
     * Multi-provider + Cloud Catalogue unified discovery shelves for the Home screen.
     * Never invents mock data: prefers the connected CineVault Cloud Backend `/api/catalogue/home`
     * (so TMDB Movies & TV Series work on physical phones without baking API keys into APKs),
     * combining with Firestore `/media` and falling back cleanly to direct AniList/TMDB adapters.
     */
    suspend fun loadDiscoveryShelves(
        selectedCategory: CatalogueCategory,
        configOverride: ServerConfig? = null
    ): Pair<MediaItem?, List<MediaShelf>> =
        coroutineScope {
            val workerUrls = if (backendCatalogueClient != null) {
                (configOverride ?: serverConfigProvider()).workerCandidateUrls
            } else emptyList()

            val cloudDeferred = async {
                queryCloudCatalogue(DiscoverFilter(category = selectedCategory), limitCount = 40)
            }
            val movieBoxDeferred = async {
                if (movieBoxProvider.isConfigured() &&
                    (selectedCategory == CatalogueCategory.ALL ||
                        selectedCategory == CatalogueCategory.MOVIES ||
                        selectedCategory == CatalogueCategory.TV_SERIES)
                ) {
                    movieBoxProvider.discover(DiscoverFilter(category = selectedCategory), page = 1)
                        .getOrNull()?.items.orEmpty()
                } else emptyList()
            }

            if (workerUrls.isNotEmpty() && backendCatalogueClient != null) {
                val backendResult = backendCatalogueClient.fetchHomeFeed(workerUrls, selectedCategory).getOrNull()
                if (backendResult != null && backendResult.second.isNotEmpty()) {
                    val cloudItems = cloudDeferred.await()
                    val mbItems = movieBoxDeferred.await()
                    val shelves = mutableListOf<MediaShelf>()
                    if (cloudItems.isNotEmpty()) {
                        val shelfTitle = if (selectedCategory == CatalogueCategory.ALL) {
                            "Your Cloud Catalogue"
                        } else {
                            "In Your Vault — ${selectedCategory.label}"
                        }
                        shelves.add(
                            MediaShelf(
                                id = "cloud_${selectedCategory.wireValue.lowercase()}",
                                title = shelfTitle,
                                subtitle = "${cloudItems.size} synced title(s) in Firestore",
                                sourceBadge = "Firestore",
                                items = cloudItems
                            )
                        )
                    }
                    shelves.addAll(backendResult.second)
                    if (mbItems.isNotEmpty()) {
                        shelves.add(
                            MediaShelf(
                                id = "moviebox_feed",
                                title = "Streamable on MovieBox",
                                subtitle = "Connected FastAPI server",
                                sourceBadge = "MovieBox",
                                items = mbItems
                            )
                        )
                    }
                    val hero = backendResult.first
                        ?: shelves.firstOrNull()?.items?.firstOrNull { it.backdropUrl.isNotBlank() }
                        ?: shelves.firstOrNull()?.items?.firstOrNull()
                    return@coroutineScope hero to shelves
                }
            }

            val anilistTrendingDeferred = async {
                if (selectedCategory == CatalogueCategory.ALL ||
                    selectedCategory == CatalogueCategory.ANIME ||
                    selectedCategory == CatalogueCategory.ANIMATION
                ) {
                    aniListProvider.discover(
                        DiscoverFilter(category = CatalogueCategory.ANIME, sortBy = "TRENDING"),
                        page = 1
                    ).getOrNull()?.items.orEmpty()
                } else emptyList()
            }
            val anilistTopDeferred = async {
                if (selectedCategory == CatalogueCategory.ANIME) {
                    aniListProvider.discover(
                        DiscoverFilter(category = CatalogueCategory.ANIME, sortBy = "SCORE"),
                        page = 1
                    ).getOrNull()?.items.orEmpty()
                } else emptyList()
            }
            val tmdbPrimaryDeferred = async {
                if (tmdbProvider.isConfigured()) {
                    tmdbProvider.discover(
                        DiscoverFilter(
                            category = selectedCategory,
                            sortBy = if (selectedCategory == CatalogueCategory.ALL) "TRENDING" else "POPULARITY"
                        ),
                        page = 1
                    ).getOrNull()?.items.orEmpty()
                } else emptyList()
            }
            val tmdbSecondaryDeferred = async {
                if (tmdbProvider.isConfigured() && selectedCategory == CatalogueCategory.ALL) {
                    listOf(
                        CatalogueCategory.BOLLYWOOD to "Bollywood & Indian Cinema",
                        CatalogueCategory.KDRAMA to "Korean Dramas",
                        CatalogueCategory.TV_SERIES to "Popular TV Series",
                        CatalogueCategory.DOCUMENTARY to "Documentaries"
                    ).map { (cat, title) ->
                        async {
                            val items = tmdbProvider.discover(DiscoverFilter(category = cat), page = 1)
                                .getOrNull()?.items.orEmpty()
                            Triple(cat.wireValue.lowercase(), title, items)
                        }
                    }.map { it.await() }
                } else emptyList()
            }
            val cloudItems = cloudDeferred.await()
            val aniTrending = anilistTrendingDeferred.await()
            val aniTop = anilistTopDeferred.await()
            val tmdbPrimary = tmdbPrimaryDeferred.await()
            val tmdbExtra = tmdbSecondaryDeferred.await()
            val mbItems = movieBoxDeferred.await()

            val shelves = mutableListOf<MediaShelf>()

            if (cloudItems.isNotEmpty()) {
                val shelfTitle = if (selectedCategory == CatalogueCategory.ALL) {
                    "Your Cloud Catalogue"
                } else {
                    "In Your Vault — ${selectedCategory.label}"
                }
                shelves.add(
                    MediaShelf(
                        id = "cloud_${selectedCategory.wireValue.lowercase()}",
                        title = shelfTitle,
                        subtitle = "${cloudItems.size} synced title(s) in Firestore",
                        sourceBadge = "Firestore",
                        items = cloudItems
                    )
                )
            }

            if (tmdbPrimary.isNotEmpty()) {
                val label = if (selectedCategory == CatalogueCategory.ALL) {
                    "Trending Worldwide"
                } else {
                    "Popular ${selectedCategory.label}"
                }
                shelves.add(
                    MediaShelf(
                        id = "tmdb_${selectedCategory.wireValue.lowercase()}",
                        title = label,
                        subtitle = "Live via TMDB",
                        sourceBadge = "TMDB",
                        items = tmdbPrimary
                    )
                )
            }

            if (aniTrending.isNotEmpty()) {
                shelves.add(
                    MediaShelf(
                        id = "anilist_trending",
                        title = "Trending Anime",
                        subtitle = "Live via AniList GraphQL",
                        sourceBadge = "AniList",
                        items = aniTrending
                    )
                )
            }

            if (aniTop.isNotEmpty()) {
                shelves.add(
                    MediaShelf(
                        id = "anilist_top_rated",
                        title = "Top Rated Anime",
                        subtitle = "Highest scored on AniList",
                        sourceBadge = "AniList",
                        items = aniTop
                    )
                )
            }

            tmdbExtra.forEach { (key, title, items) ->
                if (items.isNotEmpty()) {
                    shelves.add(
                        MediaShelf(
                            id = "tmdb_extra_$key",
                            title = title,
                            subtitle = "Live via TMDB",
                            sourceBadge = "TMDB",
                            items = items
                        )
                    )
                }
            }

            if (mbItems.isNotEmpty()) {
                shelves.add(
                    MediaShelf(
                        id = "moviebox_feed",
                        title = "Streamable on MovieBox",
                        subtitle = "Connected FastAPI server",
                        sourceBadge = "MovieBox",
                        items = mbItems
                    )
                )
            }

            val hero = tmdbPrimary.firstOrNull { it.backdropUrl.isNotBlank() }
                ?: cloudItems.firstOrNull { it.backdropUrl.isNotBlank() }
                ?: aniTrending.firstOrNull { it.backdropUrl.isNotBlank() }
                ?: mbItems.firstOrNull()
                ?: shelves.firstOrNull()?.items?.firstOrNull()

            hero to shelves
        }

    /**
     * Filter-only browse mode (empty query text) across Cloud Backend, Firestore, and direct providers.
     * Strictly preserves Movie vs TV Series vs Anime separation (never substitutes Anime when Movie/TV was requested).
     */
    suspend fun browseByFilter(
        filter: DiscoverFilter,
        page: Int = 1,
        configOverride: ServerConfig? = null
    ): PagedMediaResult = coroutineScope {
        val workerUrls = if (backendCatalogueClient != null) {
            (configOverride ?: serverConfigProvider()).workerCandidateUrls
        } else emptyList()

        val cloudDeferred = async {
            if (page == 1) queryCloudCatalogue(filter, limitCount = 40) else emptyList()
        }

        if (workerUrls.isNotEmpty() && backendCatalogueClient != null) {
            val backendPaged = backendCatalogueClient.search(workerUrls, "", filter, page).getOrNull()
            if (backendPaged != null) {
                val cloud = cloudDeferred.await()
                val combined = (cloud + backendPaged.items).filter { matchesMediaItemFilter(it, filter) }
                val (deduped, suppressed) = MetadataMatcher.deduplicateLiveItems(combined)
                val sources = listOfNotNull(
                    if (cloud.isNotEmpty()) "Catalogue" else null,
                    backendPaged.sourceLabel.takeIf { it.isNotBlank() }
                ).joinToString(" • ")
                return@coroutineScope PagedMediaResult(
                    items = deduped,
                    page = page,
                    hasNextPage = backendPaged.hasNextPage,
                    totalPages = backendPaged.totalPages,
                    sourceLabel = sources,
                    duplicatesSuppressed = suppressed + backendPaged.duplicatesSuppressed
                )
            }
        }

        val cloud = cloudDeferred.await()
        val wantsAnime = filter.category == CatalogueCategory.ANIME || filter.mediaType == MediaType.ANIME
        val wantsMoviesOrSeries = filter.mediaType == MediaType.MOVIE ||
            filter.mediaType == MediaType.SERIES ||
            filter.category in setOf(
                CatalogueCategory.MOVIES,
                CatalogueCategory.TV_SERIES,
                CatalogueCategory.BOLLYWOOD,
                CatalogueCategory.KDRAMA,
                CatalogueCategory.JDRAMA,
                CatalogueCategory.CDRAMA,
                CatalogueCategory.DOCUMENTARY,
                CatalogueCategory.INTERNATIONAL
            )

        val live = when {
            wantsAnime -> aniListProvider.discover(filter, page).getOrNull()
            tmdbProvider.isConfigured() -> tmdbProvider.discover(filter, page).getOrNull()
            !wantsMoviesOrSeries -> aniListProvider.discover(filter, page).getOrNull()
            else -> null
        }
        val combined = (cloud + live?.items.orEmpty()).filter { matchesMediaItemFilter(it, filter) }
        val (deduped, suppressed) = MetadataMatcher.deduplicateLiveItems(combined)
        PagedMediaResult(
            items = deduped,
            page = page,
            hasNextPage = live?.hasNextPage == true,
            totalPages = live?.totalPages ?: 1,
            sourceLabel = listOfNotNull(
                if (cloud.isNotEmpty()) "Catalogue" else null,
                live?.sourceLabel?.takeIf { it.isNotBlank() }
            ).joinToString(" • "),
            duplicatesSuppressed = suppressed
        )
    }

    /**
     * Unified multi-provider + Cloud Catalogue search with category, genre, year, language filters,
     * duplicate suppression, and pagination.
     */
    suspend fun unifiedSearch(
        query: String,
        filter: DiscoverFilter,
        page: Int = 1,
        configOverride: ServerConfig? = null
    ): PagedMediaResult = coroutineScope {
        val workerUrls = if (backendCatalogueClient != null) {
            (configOverride ?: serverConfigProvider()).workerCandidateUrls
        } else emptyList()

        val cloudDeferred = async {
            if (page == 1) queryCloudCatalogue(filter, queryText = query, limitCount = 30) else emptyList()
        }
        val movieBoxDeferred = async {
            if (page == 1 && movieBoxProvider.isConfigured()) {
                movieBoxProvider.search(query, filter, page).getOrNull()
            } else null
        }

        if (workerUrls.isNotEmpty() && backendCatalogueClient != null) {
            val backendRes = backendCatalogueClient.search(workerUrls, query, filter, page).getOrNull()
            if (backendRes != null) {
                val cloudItems = cloudDeferred.await()
                val mbRes = movieBoxDeferred.await()
                val combined = buildList {
                    addAll(cloudItems)
                    addAll(backendRes.items)
                    mbRes?.items?.let { addAll(it) }
                }.filter { item -> matchesMediaItemFilter(item, filter) }
                val (deduped, suppressed) = MetadataMatcher.deduplicateLiveItems(combined)
                val sorted = deduped.sortedWith(
                    compareByDescending<MediaItem> { it.inCloudCatalogue }
                        .thenByDescending { it.popularity }
                        .thenByDescending { it.rating }
                )
                val sources = buildList {
                    if (cloudItems.isNotEmpty()) add("Catalogue")
                    if (backendRes.sourceLabel.isNotBlank()) add(backendRes.sourceLabel)
                    if (mbRes != null) add("MovieBox")
                }.joinToString(" • ")
                return@coroutineScope PagedMediaResult(
                    items = sorted,
                    page = page,
                    hasNextPage = backendRes.hasNextPage,
                    totalPages = backendRes.totalPages,
                    sourceLabel = sources,
                    duplicatesSuppressed = suppressed + backendRes.duplicatesSuppressed
                )
            }
        }

        val anilistDeferred = async {
            val allowAnime = (filter.mediaType == null || filter.mediaType == MediaType.ANIME) &&
                (filter.category == CatalogueCategory.ALL ||
                    filter.category == CatalogueCategory.ANIME ||
                    filter.category == CatalogueCategory.ANIMATION)
            if (allowAnime) {
                aniListProvider.search(query, filter, page).getOrNull()
            } else null
        }
        val tmdbDeferred = async {
            if (tmdbProvider.isConfigured() && filter.category != CatalogueCategory.ANIME && filter.mediaType != MediaType.ANIME) {
                tmdbProvider.search(query, filter, page).getOrNull()
            } else null
        }

        val cloudItems = cloudDeferred.await()
        val aniRes = anilistDeferred.await()
        val tmdbRes = tmdbDeferred.await()
        val mbRes = movieBoxDeferred.await()

        val combined = buildList {
            addAll(cloudItems)
            tmdbRes?.items?.let { addAll(it) }
            aniRes?.items?.let { addAll(it) }
            mbRes?.items?.let { addAll(it) }
        }.filter { item -> matchesMediaItemFilter(item, filter) }

        val (deduped, suppressed) = MetadataMatcher.deduplicateLiveItems(combined)
        val sorted = deduped.sortedWith(
            compareByDescending<MediaItem> { it.inCloudCatalogue }
                .thenByDescending { it.popularity }
                .thenByDescending { it.rating }
        )
        val hasNext = (aniRes?.hasNextPage == true) || (tmdbRes?.hasNextPage == true)
        val sources = buildList {
            if (cloudItems.isNotEmpty()) add("Catalogue")
            if (tmdbRes != null) add("TMDB")
            if (aniRes != null) add("AniList")
            if (mbRes != null) add("MovieBox")
        }.joinToString(" • ")

        PagedMediaResult(
            items = sorted,
            page = page,
            hasNextPage = hasNext,
            totalPages = maxOf(aniRes?.totalPages ?: 1, tmdbRes?.totalPages ?: 1),
            sourceLabel = sources,
            duplicatesSuppressed = suppressed
        )
    }

    /**
     * Resolves rich MediaDetail from Cloud Catalogue first, then live provider enrichment
     * (AniList, TMDB, or MovieBox) so every item opens cleanly regardless of origin.
     */
    suspend fun loadRichDetail(
        subjectId: String,
        cachedHint: MediaItem? = null
    ): Result<MediaDetail> {
        // 1. Check centralized Firestore /media/{id} + subcollections
        val cloudDetail = runCatching { fetchCloudDetail(subjectId) }.getOrNull()
        if (cloudDetail != null) {
            // If cloud record lacks credits/seasons, attempt live enrichment from primary provider.
            // Episodic titles must also enrich when only the season list is
            // missing (a cloud record can have credits but no episodes, which
            // made currently-airing anime look empty).
            val isEpisodic = cloudDetail.item.mediaType == MediaType.SERIES ||
                cloudDetail.item.mediaType == MediaType.ANIME
            val needsEnrich = (cloudDetail.credits.isEmpty() && cloudDetail.seasons.isEmpty()) ||
                (isEpisodic && cloudDetail.seasons.isEmpty())
            if (!needsEnrich) return Result.success(cloudDetail)
            val liveEnriched = fetchLiveDetailForItem(cloudDetail.item).getOrNull()
            if (liveEnriched != null) {
                return Result.success(
                    cloudDetail.copy(
                        credits = cloudDetail.credits.ifEmpty { liveEnriched.credits },
                        cast = cloudDetail.cast.ifEmpty { liveEnriched.cast },
                        seasons = cloudDetail.seasons.ifEmpty { liveEnriched.seasons },
                        images = cloudDetail.images.ifEmpty { liveEnriched.images },
                        related = liveEnriched.related
                    )
                )
            }
            return Result.success(cloudDetail)
        }

        // 2. Fetch directly from appropriate provider based on prefix or cachedHint
        val hintItem = cachedHint ?: MediaItem(subjectId = subjectId, title = "")
        return fetchLiveDetailForItem(hintItem)
    }

    private suspend fun fetchLiveDetailForItem(item: MediaItem): Result<MediaDetail> {
        val id = item.subjectId
        val workerUrls = activeWorkerUrls()
        val isBackendEligible = id.startsWith("tmdb_") ||
            id.startsWith("anilist_") ||
            item.externalIds.tmdbId.isNotBlank() ||
            item.externalIds.anilistId.isNotBlank()

        if (workerUrls.isNotEmpty() && backendCatalogueClient != null && isBackendEligible) {
            val backendDetail = backendCatalogueClient.fetchDetail(workerUrls, item)
            if (backendDetail.isSuccess) return backendDetail
        }

        return when {
            id.startsWith("anilist_") || item.externalIds.anilistId.isNotBlank() -> {
                val extId = item.externalIds.anilistId.ifBlank { id }
                aniListProvider.fetchDetail(extId, MediaType.ANIME)
            }
            id.startsWith("tmdb_") || item.externalIds.tmdbId.isNotBlank() -> {
                val extId = if (item.externalIds.tmdbId.isNotBlank()) {
                    val prefix = if (item.mediaType == MediaType.SERIES || item.mediaType == MediaType.ANIME) {
                        "tmdb_series_"
                    } else "tmdb_movie_"
                    "$prefix${item.externalIds.tmdbId}"
                } else id
                tmdbProvider.fetchDetail(extId, item.mediaType)
            }
            else -> {
                movieBoxProvider.fetchDetail(item.externalIds.movieboxId.ifBlank { id }, item.mediaType)
            }
        }
    }

    /**
     * On-demand TV season episode loader for seasons 4+ (uses Cloud Backend first, then direct TMDB).
     */
    suspend fun loadTvSeasonEpisodes(
        tmdbId: String,
        seasonNumber: Int,
        configOverride: ServerConfig? = null
    ): Result<SeasonGroup> {
        val workerUrls = if (backendCatalogueClient != null) {
            (configOverride ?: serverConfigProvider()).workerCandidateUrls
        } else emptyList()
        if (workerUrls.isNotEmpty() && backendCatalogueClient != null) {
            val fromBackend = backendCatalogueClient.fetchTvSeasonEpisodes(workerUrls, tmdbId, seasonNumber)
            if (fromBackend.isSuccess) return fromBackend
        }
        return tmdbProvider.fetchSeasonEpisodes(tmdbId, seasonNumber)
    }

    private suspend fun fetchCloudDetail(mediaId: String): MediaDetail? {
        val safeId = FirestoreIdUtils.sanitizeId(mediaId, "med")
        val docRef = db.collection("media").document(safeId)
        val snap = docRef.get().await()
        if (!snap.exists()) return null
        val record = snap.toObject(
            CatalogueMediaRecord::class.java,
            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
        ) ?: return null

        val credits = runCatching {
            docRef.collection("credits").orderBy("orderIndex").limit(24).get().await()
                .toObjects(MediaCreditDoc::class.java).map { it.toCreditItem() }
        }.getOrDefault(emptyList())

        val seasonsDocs = runCatching {
            docRef.collection("seasons").orderBy("seasonNumber").limit(30).get().await()
                .toObjects(MediaSeasonDoc::class.java)
        }.getOrDefault(emptyList())

        val episodeDocs = runCatching {
            docRef.collection("episodes").orderBy("seasonNumber").limit(200).get().await()
                .toObjects(MediaEpisodeDoc::class.java)
        }.getOrDefault(emptyList())

        val images = runCatching {
            docRef.collection("images").limit(16).get().await()
                .toObjects(MediaImageDoc::class.java).map { it.toMediaImageItem() }
        }.getOrDefault(emptyList())

        val epsBySeason = episodeDocs.groupBy { it.seasonNumber }
        val seasonGroups = seasonsDocs.map { s ->
            SeasonGroup(
                seasonNumber = s.seasonNumber,
                label = s.title.ifBlank { "Season ${s.seasonNumber}" },
                episodes = epsBySeason[s.seasonNumber].orEmpty()
                    .sortedBy { it.episodeNumber }
                    .map { it.toEpisodeItem() },
                overview = s.overview,
                posterUrl = s.posterUrl,
                airDate = s.airDate
            )
        }

        val item = record.toMediaItem()
        val durationLabel = when {
            record.runtimeMinutes >= 60 -> "${record.runtimeMinutes / 60}h ${record.runtimeMinutes % 60}m"
            record.runtimeMinutes > 0 -> "${record.runtimeMinutes}m"
            else -> ""
        }
        return MediaDetail(
            item = item,
            durationLabel = durationLabel,
            country = record.country,
            cast = credits.filter { it.role == "CAST" || it.role == "CHARACTER" }.map { it.name }.take(12),
            credits = credits,
            images = images,
            seasons = seasonGroups,
            studios = record.studios,
            status = record.status,
            originalTitle = record.originalTitle,
            originalLanguage = record.originalLanguage,
            sourceRatings = item.sourceRatings,
            externalIds = item.externalIds,
            completenessScore = record.completenessScore
        )
    }

    // --- Owner-Only Centralized Catalogue Ingestion Writes ---

    suspend fun ingestMediaItem(
        incoming: MediaItem,
        detail: MediaDetail? = null
    ): Result<UpsertOutcome> {
        return try {
            val candidates = findCandidateRecordsForMatch(incoming)
            when (val decision = MetadataMatcher.findBestMatch(incoming, candidates)) {
                is MatchDecision.ExactMatch -> {
                    val merged = MetadataMatcher.mergeRecords(decision.existingRecord, incoming)
                    writeMediaDocument(merged, isCreate = false)
                    writeExternalIdMappings(merged)
                    if (detail != null) writeDetailSubcollections(merged.id, detail)
                    Result.success(UpsertOutcome(merged.id, inserted = false, updated = true, duplicateFlagged = false))
                }
                is MatchDecision.FuzzyDuplicateCandidate -> {
                    // Do NOT auto-merge uncertain matches; store new record and flag duplicate candidate for admin review
                    val created = MetadataMatcher.mergeRecords(null, incoming)
                    writeMediaDocument(created, isCreate = true)
                    writeExternalIdMappings(created)
                    if (detail != null) writeDetailSubcollections(created.id, detail)
                    recordDuplicateCandidate(decision.existingRecord, incoming, decision.similarityScore)
                    Result.success(UpsertOutcome(created.id, inserted = true, updated = false, duplicateFlagged = true))
                }
                MatchDecision.NewCanonicalRecord -> {
                    val created = MetadataMatcher.mergeRecords(null, incoming)
                    val docSnap = db.collection("media").document(created.id).get().await()
                    val isCreate = !docSnap.exists()
                    val finalRecord = if (isCreate) {
                        created
                    } else {
                        val existing = docSnap.toObject(CatalogueMediaRecord::class.java)
                        MetadataMatcher.mergeRecords(existing, incoming)
                    }
                    writeMediaDocument(finalRecord, isCreate = isCreate)
                    writeExternalIdMappings(finalRecord)
                    if (detail != null) writeDetailSubcollections(finalRecord.id, detail)
                    Result.success(
                        UpsertOutcome(
                            mediaId = finalRecord.id,
                            inserted = isCreate,
                            updated = !isCreate,
                            duplicateFlagged = false
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "media")
            Result.failure(e)
        }
    }

    private suspend fun findCandidateRecordsForMatch(incoming: MediaItem): List<CatalogueMediaRecord> {
        val found = linkedMapOf<String, CatalogueMediaRecord>()

        // 1. Direct external_ids lookup
        val lookupKeys = buildList {
            if (incoming.externalIds.tmdbId.isNotBlank()) {
                add(FirestoreIdUtils.externalLookupKey("TMDB", incoming.mediaType, incoming.externalIds.tmdbId))
            }
            if (incoming.externalIds.anilistId.isNotBlank()) {
                add(FirestoreIdUtils.externalLookupKey("ANILIST", MediaType.ANIME, incoming.externalIds.anilistId))
            }
            if (incoming.externalIds.movieboxId.isNotBlank()) {
                add(FirestoreIdUtils.externalLookupKey("MOVIEBOX", incoming.mediaType, incoming.externalIds.movieboxId))
            }
            if (incoming.externalIds.imdbId.isNotBlank()) {
                add(FirestoreIdUtils.externalLookupKey("IMDB", incoming.mediaType, incoming.externalIds.imdbId))
            }
        }
        for (key in lookupKeys) {
            val mapping = runCatching {
                db.collection("external_ids").document(key).get().await().toObject(ExternalIdDoc::class.java)
            }.getOrNull()
            if (mapping != null && mapping.mediaId.isNotBlank()) {
                val mediaDoc = runCatching {
                    db.collection("media").document(mapping.mediaId).get().await()
                        .toObject(CatalogueMediaRecord::class.java)
                }.getOrNull()
                if (mediaDoc != null) found[mediaDoc.id] = mediaDoc
            }
        }

        // 2. Token-based candidate fetch for normalized title + fuzzy matching
        val normTitle = MetadataMatcher.normalizeTitle(incoming.title)
        val firstWord = normTitle.split(" ").firstOrNull { it.length >= 2 }
        if (!firstWord.isNullOrBlank()) {
            val tokenMatches = runCatching {
                db.collection("media")
                    .whereArrayContains("searchTokens", firstWord)
                    .limit(15)
                    .get()
                    .await()
                    .toObjects(CatalogueMediaRecord::class.java)
            }.getOrDefault(emptyList())
            tokenMatches.forEach { found[it.id] = it }
        }
        return found.values.toList()
    }

    private suspend fun writeMediaDocument(record: CatalogueMediaRecord, isCreate: Boolean) {
        val docRef = db.collection("media").document(record.id)
        if (isCreate) {
            val payload = mapOf(
                "title" to record.title,
                "originalTitle" to record.originalTitle,
                "normalizedTitle" to record.normalizedTitle,
                "alternateTitles" to record.alternateTitles,
                "searchTokens" to record.searchTokens,
                "overview" to record.overview,
                "mediaType" to record.mediaType,
                "category" to record.category,
                "releaseDate" to record.releaseDate,
                "releaseYear" to record.releaseYear,
                "originalLanguage" to record.originalLanguage,
                "country" to record.country,
                "runtimeMinutes" to record.runtimeMinutes,
                "status" to record.status,
                "genres" to record.genres,
                "studios" to record.studios,
                "posterUrl" to record.posterUrl,
                "backdropUrl" to record.backdropUrl,
                "popularity" to record.popularity,
                "averageRating" to record.averageRating,
                "tmdbRating" to record.tmdbRating,
                "anilistRating" to record.anilistRating,
                "movieboxRating" to record.movieboxRating,
                "imdbId" to record.imdbId,
                "tmdbId" to record.tmdbId,
                "anilistId" to record.anilistId,
                "movieboxId" to record.movieboxId,
                "primaryProvider" to record.primaryProvider,
                "completenessScore" to record.completenessScore,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
                "lastSyncedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
        } else {
            val updatePayload = mapOf(
                "title" to record.title,
                "originalTitle" to record.originalTitle,
                "normalizedTitle" to record.normalizedTitle,
                "alternateTitles" to record.alternateTitles,
                "searchTokens" to record.searchTokens,
                "overview" to record.overview,
                "mediaType" to record.mediaType,
                "category" to record.category,
                "releaseDate" to record.releaseDate,
                "releaseYear" to record.releaseYear,
                "originalLanguage" to record.originalLanguage,
                "country" to record.country,
                "runtimeMinutes" to record.runtimeMinutes,
                "status" to record.status,
                "genres" to record.genres,
                "studios" to record.studios,
                "posterUrl" to record.posterUrl,
                "backdropUrl" to record.backdropUrl,
                "popularity" to record.popularity,
                "averageRating" to record.averageRating,
                "tmdbRating" to record.tmdbRating,
                "anilistRating" to record.anilistRating,
                "movieboxRating" to record.movieboxRating,
                "imdbId" to record.imdbId,
                "tmdbId" to record.tmdbId,
                "anilistId" to record.anilistId,
                "movieboxId" to record.movieboxId,
                "primaryProvider" to record.primaryProvider,
                "completenessScore" to record.completenessScore,
                "updatedAt" to FieldValue.serverTimestamp(),
                "lastSyncedAt" to FieldValue.serverTimestamp()
            )
            docRef.update(updatePayload).await()
        }
    }

    private suspend fun writeExternalIdMappings(record: CatalogueMediaRecord) {
        val mType = MediaType.fromRaw(record.mediaType)
        val entries = listOf(
            "TMDB" to record.tmdbId,
            "ANILIST" to record.anilistId,
            "MOVIEBOX" to record.movieboxId,
            "IMDB" to record.imdbId
        ).filter { it.second.isNotBlank() }

        for ((provider, extId) in entries) {
            val key = FirestoreIdUtils.externalLookupKey(provider, mType, extId)
            val payload = mapOf(
                "mediaId" to record.id,
                "provider" to provider,
                "externalId" to extId.take(128),
                "mediaType" to mType.wireValue,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.collection("external_ids").document(key).set(payload).await()
        }
    }

    suspend fun writeDetailSubcollections(mediaId: String, detail: MediaDetail) {
        val mediaRef = db.collection("media").document(mediaId)
        val batch = db.batch()
        var ops = 0

        detail.credits.take(16).forEachIndexed { idx, c: CreditItem ->
            val cid = FirestoreIdUtils.sanitizeId("${c.role.lowercase()}_${idx}_${c.name.take(24)}", "cr")
            batch.set(
                mediaRef.collection("credits").document(cid),
                mapOf(
                    "name" to c.name.take(160).ifBlank { "Unknown" },
                    "role" to c.role.takeIf { it in setOf("CAST", "CREW", "CHARACTER", "STAFF", "STUDIO") }.orEmpty().ifBlank { "CAST" },
                    "characterOrJob" to c.characterOrJob.take(160),
                    "profileUrl" to c.profileUrl.take(1000),
                    "provider" to c.provider.wireValue,
                    "orderIndex" to idx,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            ops++
        }

        detail.images.take(8).forEachIndexed { idx, img: MediaImageItem ->
            val iid = FirestoreIdUtils.sanitizeId("img_${img.imageType.lowercase()}_$idx", "img")
            batch.set(
                mediaRef.collection("images").document(iid),
                mapOf(
                    "imageType" to img.imageType.takeIf { it in setOf("POSTER", "BACKDROP", "LOGO") }.orEmpty().ifBlank { "POSTER" },
                    "url" to img.url.take(1000),
                    "provider" to img.provider.wireValue,
                    "aspectRatio" to img.aspectRatio.coerceIn(0.0, 10.0),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            ops++
        }

        detail.seasons.take(5).forEach { season ->
            val sid = "s${season.seasonNumber}"
            batch.set(
                mediaRef.collection("seasons").document(sid),
                mapOf(
                    "seasonNumber" to season.seasonNumber.coerceIn(0, 999),
                    "title" to season.label.take(200).ifBlank { "Season ${season.seasonNumber}" },
                    "overview" to season.overview.take(2000),
                    "posterUrl" to season.posterUrl.take(1000),
                    "episodeCount" to season.episodes.size.coerceIn(0, 9999),
                    "airDate" to season.airDate.take(32),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            ops++
            season.episodes.take(25).forEach { ep ->
                val eid = "s${ep.seasonNumber}_e${ep.episodeNumber}"
                batch.set(
                    mediaRef.collection("episodes").document(eid),
                    mapOf(
                        "seasonNumber" to ep.seasonNumber.coerceIn(0, 999),
                        "episodeNumber" to ep.episodeNumber.coerceIn(0, 9999),
                        "title" to ep.title.take(200).ifBlank { "Episode ${ep.episodeNumber}" },
                        "overview" to ep.overview.take(2000),
                        "thumbnailUrl" to ep.thumbnailUrl.take(1000),
                        "runtimeMinutes" to ep.durationMinutes.coerceIn(0, 1000),
                        "airDate" to ep.airDate.take(32),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                ops++
            }
        }

        if (ops > 0) batch.commit().await()
    }

    private suspend fun recordDuplicateCandidate(
        existing: CatalogueMediaRecord,
        incoming: MediaItem,
        score: Double
    ) {
        val extId = incoming.externalIds.tmdbId.ifBlank {
            incoming.externalIds.anilistId.ifBlank {
                incoming.externalIds.movieboxId.ifBlank { incoming.subjectId }
            }
        }
        val candId = FirestoreIdUtils.sanitizeId("dup_${existing.id.take(40)}_${extId.take(40)}", "dup")
        val payload = mapOf(
            "existingMediaId" to existing.id,
            "existingTitle" to existing.title.take(240).ifBlank { "Untitled" },
            "incomingProvider" to incoming.primaryProvider.wireValue,
            "incomingExternalId" to extId.take(128).ifBlank { "unknown" },
            "incomingTitle" to incoming.title.take(240).ifBlank { "Untitled" },
            "incomingYear" to MetadataMatcher.extractYear(incoming.releaseYear.ifBlank { incoming.releaseDate }),
            "mediaType" to incoming.mediaType.wireValue,
            "similarityScore" to score.coerceIn(0.0, 1.0),
            "status" to "PENDING",
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        db.collection("duplicate_candidates").document(candId).set(payload).await()
    }

    // --- Owner-Only Admin Monitoring Observers & Actions ---

    fun observeIngestionJobs(): Flow<List<IngestionJobDoc>> =
        db.collection("ingestion_jobs")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(25)
            .snapshots()
            .map { snap ->
                snap.toObjects(IngestionJobDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            }
            .catch { error ->
                unwrapAndLog(error, OperationType.LIST, "ingestion_jobs")
                emit(emptyList())
            }

    fun observeJobLogs(jobId: String): Flow<List<IngestionLogDoc>> =
        db.collection("ingestion_jobs").document(jobId).collection("logs")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(50)
            .snapshots()
            .map { snap ->
                snap.toObjects(IngestionLogDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            }
            .catch { error ->
                unwrapAndLog(error, OperationType.LIST, "ingestion_jobs/$jobId/logs")
                emit(emptyList())
            }

    fun observeIngestionStates(): Flow<List<IngestionStateDoc>> =
        db.collection("ingestion_state")
            .snapshots()
            .map { snap ->
                snap.toObjects(IngestionStateDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .sortedByDescending { it.updatedAt ?: Timestamp(0, 0) }
            }
            .catch { error ->
                unwrapAndLog(error, OperationType.LIST, "ingestion_state")
                emit(emptyList())
            }

    fun observeDuplicateCandidates(): Flow<List<DuplicateCandidateDoc>> =
        db.collection("duplicate_candidates")
            .snapshots()
            .map { snap ->
                snap.toObjects(DuplicateCandidateDoc::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    .filter { it.status == "PENDING" }
                    .sortedByDescending { it.similarityScore }
            }
            .catch { error ->
                unwrapAndLog(error, OperationType.LIST, "duplicate_candidates")
                emit(emptyList())
            }

    suspend fun resolveDuplicateCandidate(candidate: DuplicateCandidateDoc, merge: Boolean): Result<Unit> {
        return try {
            val newStatus = if (merge) "MERGED" else "DISMISSED"
            if (merge) {
                val existingRef = db.collection("media").document(candidate.existingMediaId)
                val incomingCanonicalId = FirestoreIdUtils.canonicalMediaId(
                    ProviderId.fromRaw(candidate.incomingProvider),
                    MediaType.fromRaw(candidate.mediaType),
                    candidate.incomingExternalId
                )
                val existingDoc = existingRef.get().await().toObject(CatalogueMediaRecord::class.java)
                val incomingDoc = db.collection("media").document(incomingCanonicalId).get().await()
                    .toObject(CatalogueMediaRecord::class.java)
                if (existingDoc != null && incomingDoc != null) {
                    val merged = MetadataMatcher.mergeRecords(existingDoc, incomingDoc.toMediaItem())
                    writeMediaDocument(merged, isCreate = false)
                    writeExternalIdMappings(merged)
                    if (incomingCanonicalId != existingDoc.id) {
                        db.collection("media").document(incomingCanonicalId).delete().await()
                    }
                }
            }
            db.collection("duplicate_candidates").document(candidate.id)
                .update(mapOf("status" to newStatus, "updatedAt" to FieldValue.serverTimestamp()))
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "duplicate_candidates/${candidate.id}")
            Result.failure(e)
        }
    }

    fun computeCatalogueStats(
        records: List<CatalogueMediaRecord>,
        pendingDuplicates: Int
    ): CatalogueStats {
        if (records.isEmpty()) return CatalogueStats(pendingDuplicates = pendingDuplicates)
        val movies = records.count { it.mediaType == MediaType.MOVIE.wireValue }
        val series = records.count { it.mediaType == MediaType.SERIES.wireValue }
        val anime = records.count { it.mediaType == MediaType.ANIME.wireValue }
        val dramas = records.count {
            it.category in setOf(
                CatalogueCategory.KDRAMA.wireValue,
                CatalogueCategory.JDRAMA.wireValue,
                CatalogueCategory.CDRAMA.wireValue
            )
        }
        val avgComp = records.map { it.completenessScore }.average().toInt()
        return CatalogueStats(
            totalTitles = records.size,
            moviesCount = movies,
            seriesCount = series,
            animeCount = anime,
            dramaCount = dramas,
            averageCompleteness = avgComp,
            pendingDuplicates = pendingDuplicates
        )
    }

    private fun matchesClientFilter(
        rec: CatalogueMediaRecord,
        filter: DiscoverFilter,
        normQuery: String
    ): Boolean {
        if (filter.category != CatalogueCategory.ALL && rec.category != filter.category.wireValue) {
            return false
        }
        if (filter.mediaType != null && rec.mediaType != filter.mediaType.wireValue) {
            return false
        }
        if (filter.genre.isNotBlank() && rec.genres.none { it.equals(filter.genre, ignoreCase = true) }) {
            return false
        }
        if (filter.releaseYear != null && rec.releaseYear != filter.releaseYear) {
            return false
        }
        if (filter.language.isNotBlank() && !rec.originalLanguage.equals(filter.language, ignoreCase = true)) {
            return false
        }
        if (normQuery.isNotBlank()) {
            val matchesTitle = rec.normalizedTitle.contains(normQuery) ||
                rec.alternateTitles.any { MetadataMatcher.normalizeTitle(it).contains(normQuery) } ||
                rec.searchTokens.any { it.startsWith(normQuery) || normQuery.contains(it) }
            if (!matchesTitle) return false
        }
        return true
    }

    private fun matchesMediaItemFilter(item: MediaItem, filter: DiscoverFilter): Boolean {
        if (filter.mediaType != null && item.mediaType != filter.mediaType) return false
        if (filter.genre.isNotBlank() && item.genres.none { it.equals(filter.genre, ignoreCase = true) }) {
            return false
        }
        if (filter.releaseYear != null) {
            val y = MetadataMatcher.extractYear(item.releaseYear.ifBlank { item.releaseDate })
            if (y > 0 && y != filter.releaseYear) return false
        }
        if (filter.language.isNotBlank() && item.originalLanguage.isNotBlank() &&
            !item.originalLanguage.equals(filter.language, ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    private fun unwrapAndLog(error: Throwable, op: OperationType, path: String) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val ex = firestoreError ?: (error as? Exception)
        if (ex != null) {
            handleFirestoreError(ex, op, path)
        } else {
            Log.w(TAG, "Stream error on $path", error)
        }
    }

    private companion object {
        const val TAG = "CatalogueRepo"
    }
}
