package com.example.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.CatalogueCategory
import com.example.data.model.DiscoverFilter
import com.example.data.model.EndpointPaths
import com.example.data.model.FavoriteEntry
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.HomeFeed
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.PersonalMediaItem
import com.example.data.model.PersonalMediaLibrary
import com.example.data.model.ProviderCapability
import com.example.data.model.ServerConfig
import com.example.data.model.ServerDiagnostics
import com.example.data.model.StreamRoutingMode
import com.example.data.model.UserReviewEntry
import com.example.data.model.WatchProgressEntry
import com.example.data.model.WatchlistEntry
import com.example.data.playback.BackendHealthReport
import com.example.data.playback.EpisodeNavItem
import com.example.data.playback.PlaybackAvailabilityResult
import com.example.data.playback.PlaybackAvailabilityState
import com.example.data.playback.PlaybackRepository
import com.example.data.remote.MovieBoxApiClient
import com.example.data.repository.CatalogueRepository
import com.example.data.repository.LibraryRepository
import com.example.data.repository.ServerConfigRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface HomeContentState {
    data object Unconfigured : HomeContentState
    data object Loading : HomeContentState
    data class Loaded(val feed: HomeFeed) : HomeContentState
    data class Error(val message: String) : HomeContentState
}

data class SearchUiState(
    val query: String = "",
    val typeFilter: MediaType? = null,
    val categoryFilter: CatalogueCategory = CatalogueCategory.ALL,
    val genreFilter: String = "",
    val yearFilter: Int? = null,
    val languageFilter: String = "",
    val isSearching: Boolean = false,
    val isLoadingMore: Boolean = false,
    val results: List<MediaItem> = emptyList(),
    val currentPage: Int = 1,
    val hasNextPage: Boolean = false,
    val sourceLabel: String = "",
    val duplicatesSuppressed: Int = 0,
    val error: String? = null,
    val hasSearched: Boolean = false
)

sealed interface DetailUiState {
    data object Loading : DetailUiState
    data class Loaded(val detail: MediaDetail) : DetailUiState
    data class Error(val message: String, val fallbackItem: MediaItem? = null) : DetailUiState
}

class CineVaultViewModel(
    private val currentUserId: String?,
    private val libraryRepository: LibraryRepository,
    private val serverConfigRepository: ServerConfigRepository,
    val catalogueRepository: CatalogueRepository,
    val apiClient: MovieBoxApiClient,
    val playbackRepository: PlaybackRepository
) : ViewModel() {

    val isAuthenticated: Boolean = !currentUserId.isNullOrBlank()

    val serverConfig: StateFlow<ServerConfig> = serverConfigRepository.configFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = ServerConfig()
        )

    val watchlistState: StateFlow<UiState<List<WatchlistEntry>>> =
        if (currentUserId.isNullOrBlank()) {
            MutableStateFlow<UiState<List<WatchlistEntry>>>(UiState.Success(emptyList())).asStateFlow()
        } else {
            libraryRepository.observeWatchlist(currentUserId)
                .map<List<WatchlistEntry>, UiState<List<WatchlistEntry>>> { UiState.Success(it) }
                .catch { error -> emit(UiState.Error(extractFirestoreMessage(error, "Unable to sync watchlist"))) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
        }

    val watchProgressState: StateFlow<UiState<List<WatchProgressEntry>>> =
        if (currentUserId.isNullOrBlank()) {
            MutableStateFlow<UiState<List<WatchProgressEntry>>>(UiState.Success(emptyList())).asStateFlow()
        } else {
            libraryRepository.observeWatchProgress(currentUserId)
                .map<List<WatchProgressEntry>, UiState<List<WatchProgressEntry>>> { UiState.Success(it) }
                .catch { error -> emit(UiState.Error(extractFirestoreMessage(error, "Unable to sync watch history"))) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
        }

    val favoritesState: StateFlow<UiState<List<FavoriteEntry>>> =
        if (currentUserId.isNullOrBlank()) {
            MutableStateFlow<UiState<List<FavoriteEntry>>>(UiState.Success(emptyList())).asStateFlow()
        } else {
            libraryRepository.observeFavorites(currentUserId)
                .map<List<FavoriteEntry>, UiState<List<FavoriteEntry>>> { UiState.Success(it) }
                .catch { error -> emit(UiState.Error(extractFirestoreMessage(error, "Unable to sync favourites"))) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
        }

    val reviewsState: StateFlow<UiState<List<UserReviewEntry>>> =
        if (currentUserId.isNullOrBlank()) {
            MutableStateFlow<UiState<List<UserReviewEntry>>>(UiState.Success(emptyList())).asStateFlow()
        } else {
            libraryRepository.observeReviews(currentUserId)
                .map<List<UserReviewEntry>, UiState<List<UserReviewEntry>>> { UiState.Success(it) }
                .catch { error -> emit(UiState.Error(extractFirestoreMessage(error, "Unable to sync ratings"))) }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), UiState.Loading)
        }

    private val _selectedCategory = MutableStateFlow(CatalogueCategory.ALL)
    val selectedCategory: StateFlow<CatalogueCategory> = _selectedCategory.asStateFlow()

    private val _homeState = MutableStateFlow<HomeContentState>(HomeContentState.Loading)
    val homeState: StateFlow<HomeContentState> = _homeState.asStateFlow()

    private val _providerCapabilities = MutableStateFlow<List<ProviderCapability>>(emptyList())
    val providerCapabilities: StateFlow<List<ProviderCapability>> = _providerCapabilities.asStateFlow()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _detailState = MutableStateFlow<DetailUiState>(DetailUiState.Loading)
    val detailState: StateFlow<DetailUiState> = _detailState.asStateFlow()

    private val _loadingSeasonNumber = MutableStateFlow<Int?>(null)
    val loadingSeasonNumber: StateFlow<Int?> = _loadingSeasonNumber.asStateFlow()

    private val _personalMediaState = MutableStateFlow<UiState<PersonalMediaLibrary>>(
        UiState.Success(PersonalMediaLibrary())
    )
    val personalMediaState: StateFlow<UiState<PersonalMediaLibrary>> = _personalMediaState.asStateFlow()

    private val _playbackAvailability = MutableStateFlow<PlaybackAvailabilityResult?>(null)
    val playbackAvailability: StateFlow<PlaybackAvailabilityResult?> = _playbackAvailability.asStateFlow()

    private val _diagnostics = MutableStateFlow(ServerDiagnostics())
    val diagnostics: StateFlow<ServerDiagnostics> = _diagnostics.asStateFlow()

    private val _backendHealth = MutableStateFlow<BackendHealthReport?>(null)
    val backendHealth: StateFlow<BackendHealthReport?> = _backendHealth.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 6)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    private val _authPromptRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val authPromptRequests: SharedFlow<String> = _authPromptRequests.asSharedFlow()

    private val itemCache = mutableMapOf<String, MediaItem>()
    private var searchJob: Job? = null
    private var homeJob: Job? = null
    private var availabilityJob: Job? = null

    val recommendedForYou: StateFlow<List<MediaItem>> =
        if (currentUserId.isNullOrBlank()) {
            MutableStateFlow<List<MediaItem>>(emptyList()).asStateFlow()
        } else {
            combine(
                watchlistState,
                favoritesState,
                reviewsState,
                watchProgressState,
                homeState
            ) { wl, fav, rev, prog, home ->
                val watchlist = (wl as? UiState.Success)?.data.orEmpty()
                val favorites = (fav as? UiState.Success)?.data.orEmpty()
                val reviews = (rev as? UiState.Success)?.data.orEmpty()
                val progress = (prog as? UiState.Success)?.data.orEmpty()
                val shelfItems = (home as? HomeContentState.Loaded)
                    ?.feed?.shelves?.flatMap { it.items }.orEmpty()
                val candidates = (shelfItems + itemCache.values).distinctBy { it.subjectId }
                computePersonalizedRecommendations(
                    watchlist = watchlist,
                    favorites = favorites,
                    reviews = reviews,
                    watchProgress = progress,
                    candidates = candidates,
                    cachedItemsById = itemCache.toMap()
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())
        }

    init {
        refreshHomeFeed()
        viewModelScope.launch {
            var lastCheckedPair = ""
            serverConfigRepository.configFlow.collectLatest { cfg ->
                _providerCapabilities.value = catalogueRepository.getProviderCapabilities(cfg)
                val pairKey = "${cfg.normalizedWorkerBaseUrl}|${cfg.normalizedSecondaryWorkerBaseUrl}"
                if (cfg.hasAnyCloudBackend && pairKey != lastCheckedPair) {
                    lastCheckedPair = pairKey
                    refreshHomeFeed(overrideConfig = cfg)
                    _backendHealth.value = playbackRepository.checkBackendHealthWithFailover(
                        primaryWorkerUrl = cfg.normalizedWorkerBaseUrl,
                        secondaryWorkerUrl = cfg.normalizedSecondaryWorkerBaseUrl,
                        authToken = cfg.authToken
                    )
                    if (isAuthenticated) {
                        refreshPersonalMedia(overrideConfig = cfg)
                    }
                } else if (!cfg.hasAnyCloudBackend) {
                    lastCheckedPair = ""
                }
            }
        }
    }

    fun cacheMediaItem(item: MediaItem) {
        itemCache[item.subjectId] = item
    }

    fun getCachedMediaItem(subjectId: String): MediaItem? = itemCache[subjectId]

    fun selectHomeCategory(category: CatalogueCategory) {
        if (_selectedCategory.value == category && _homeState.value is HomeContentState.Loaded) return
        _selectedCategory.value = category
        refreshHomeFeed()
    }

    fun refreshHomeFeed(overrideConfig: ServerConfig? = null) {
        homeJob?.cancel()
        homeJob = viewModelScope.launch {
            val activeCfg = overrideConfig ?: serverConfig.value
            _homeState.value = HomeContentState.Loading
            _providerCapabilities.value = catalogueRepository.getProviderCapabilities(activeCfg)
            try {
                val (hero, shelves) = catalogueRepository.loadDiscoveryShelves(
                    selectedCategory = _selectedCategory.value,
                    configOverride = activeCfg
                )
                hero?.let { cacheMediaItem(it) }
                shelves.forEach { shelf -> shelf.items.forEach { cacheMediaItem(it) } }
                _homeState.value = HomeContentState.Loaded(HomeFeed(hero = hero, shelves = shelves))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _homeState.value = HomeContentState.Error(
                    e.localizedMessage ?: "Failed to load entertainment catalogue."
                )
            }
        }
    }

    // --- Unified Multi-Provider + Cloud Catalogue Search ---

    fun onSearchQueryChanged(newQuery: String) {
        _searchState.value = _searchState.value.copy(query = newQuery, error = null)
        searchJob?.cancel()
        if (newQuery.isBlank() && !hasActiveFilters(_searchState.value)) {
            _searchState.value = _searchState.value.copy(
                isSearching = false,
                results = emptyList(),
                hasSearched = false,
                currentPage = 1,
                hasNextPage = false
            )
            return
        }
        searchJob = viewModelScope.launch {
            delay(350L)
            executeSearch(page = 1, append = false)
        }
    }

    fun onSearchFilterChanged(filter: MediaType?) {
        _searchState.value = _searchState.value.copy(typeFilter = filter)
        triggerSearchIfNeeded()
    }

    fun onSearchCategoryChanged(category: CatalogueCategory) {
        _searchState.value = _searchState.value.copy(categoryFilter = category)
        triggerSearchIfNeeded()
    }

    fun onSearchGenreChanged(genre: String) {
        _searchState.value = _searchState.value.copy(genreFilter = genre)
        triggerSearchIfNeeded()
    }

    fun onSearchYearChanged(year: Int?) {
        _searchState.value = _searchState.value.copy(yearFilter = year)
        triggerSearchIfNeeded()
    }

    fun onSearchLanguageChanged(lang: String) {
        _searchState.value = _searchState.value.copy(languageFilter = lang)
        triggerSearchIfNeeded()
    }

    fun clearSearchFilters() {
        _searchState.value = _searchState.value.copy(
            typeFilter = null,
            categoryFilter = CatalogueCategory.ALL,
            genreFilter = "",
            yearFilter = null,
            languageFilter = ""
        )
        triggerSearchIfNeeded()
    }

    fun submitSearchNow(query: String = _searchState.value.query) {
        _searchState.value = _searchState.value.copy(query = query)
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (query.isNotBlank()) serverConfigRepository.addRecentSearch(query)
            executeSearch(page = 1, append = false)
        }
    }

    fun loadNextSearchPage() {
        val st = _searchState.value
        if (st.isSearching || st.isLoadingMore || !st.hasNextPage) return
        searchJob = viewModelScope.launch {
            executeSearch(page = st.currentPage + 1, append = true)
        }
    }

    fun removeRecentSearch(query: String) {
        viewModelScope.launch { serverConfigRepository.removeRecentSearch(query) }
    }

    private fun triggerSearchIfNeeded() {
        val st = _searchState.value
        if (st.query.isNotBlank() || hasActiveFilters(st)) {
            searchJob?.cancel()
            searchJob = viewModelScope.launch {
                executeSearch(page = 1, append = false)
            }
        }
    }

    private fun hasActiveFilters(st: SearchUiState): Boolean =
        st.typeFilter != null ||
            st.categoryFilter != CatalogueCategory.ALL ||
            st.genreFilter.isNotBlank() ||
            st.yearFilter != null ||
            st.languageFilter.isNotBlank()

    private suspend fun executeSearch(page: Int, append: Boolean) {
        val st = _searchState.value
        val filter = DiscoverFilter(
            category = st.categoryFilter,
            mediaType = st.typeFilter,
            genre = st.genreFilter,
            releaseYear = st.yearFilter,
            language = st.languageFilter
        )
        _searchState.value = if (append) {
            st.copy(isLoadingMore = true, error = null)
        } else {
            st.copy(isSearching = true, error = null)
        }

        try {
            val activeCfg = serverConfig.value
            val paged = if (st.query.isBlank()) {
                catalogueRepository.browseByFilter(filter, page, configOverride = activeCfg)
            } else {
                catalogueRepository.unifiedSearch(st.query, filter, page, configOverride = activeCfg)
            }

            paged.items.forEach { cacheMediaItem(it) }
            val mergedResults = if (append) {
                (st.results + paged.items).distinctBy { it.subjectId }
            } else {
                paged.items
            }
            _searchState.value = _searchState.value.copy(
                isSearching = false,
                isLoadingMore = false,
                results = mergedResults,
                currentPage = page,
                hasNextPage = paged.hasNextPage,
                sourceLabel = paged.sourceLabel,
                duplicatesSuppressed = if (append) st.duplicatesSuppressed + paged.duplicatesSuppressed else paged.duplicatesSuppressed,
                hasSearched = true,
                error = null
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            _searchState.value = _searchState.value.copy(
                isSearching = false,
                isLoadingMore = false,
                hasSearched = true,
                error = e.localizedMessage ?: "Search failed."
            )
        }
    }

    // --- Rich Multi-Provider Detail ---

    fun loadMediaDetail(subjectId: String) {
        val cached = itemCache[subjectId]
        availabilityJob?.cancel()
        _playbackAvailability.value = PlaybackAvailabilityResult(
            state = PlaybackAvailabilityState.CHECKING,
            canonicalMediaId = subjectId,
            message = "Checking playback availability…"
        )
        viewModelScope.launch {
            _detailState.value = DetailUiState.Loading
            catalogueRepository.loadRichDetail(subjectId, cached)
                .onSuccess { detail ->
                    cacheMediaItem(detail.item)
                    detail.related.forEach { cacheMediaItem(it) }
                    detail.relatedSeasons.forEach { cacheMediaItem(it) }
                    _detailState.value = DetailUiState.Loaded(detail)
                    checkPlaybackAvailability(detail)
                }
                .onFailure { err ->
                    _playbackAvailability.value = null
                    _detailState.value = DetailUiState.Error(
                        message = err.localizedMessage ?: "Could not load details.",
                        fallbackItem = cached
                    )
                }
        }
    }

    fun loadSeasonEpisodes(seasonNumber: Int) {
        val loaded = (_detailState.value as? DetailUiState.Loaded)?.detail ?: return
        if (loaded.item.mediaType != MediaType.SERIES) return
        val tmdbId = loaded.externalIds.tmdbId
            .ifBlank { loaded.item.externalIds.tmdbId }
            .ifBlank { loaded.item.subjectId.removePrefix("tmdb_series_").takeIf { it.all(Char::isDigit) }.orEmpty() }
        if (tmdbId.isBlank()) return
        if (_loadingSeasonNumber.value == seasonNumber) return

        viewModelScope.launch {
            _loadingSeasonNumber.value = seasonNumber
            try {
                catalogueRepository.loadTvSeasonEpisodes(
                    tmdbId = tmdbId,
                    seasonNumber = seasonNumber,
                    configOverride = serverConfig.value
                ).onSuccess { fetchedSeason ->
                    val currentLoaded = _detailState.value as? DetailUiState.Loaded ?: return@onSuccess
                    if (currentLoaded.detail.item.subjectId != loaded.item.subjectId) return@onSuccess
                    val updatedSeasons = currentLoaded.detail.seasons.map { existing ->
                        if (existing.seasonNumber == seasonNumber) fetchedSeason else existing
                    }
                    _detailState.value = DetailUiState.Loaded(currentLoaded.detail.copy(seasons = updatedSeasons))
                }
            } finally {
                if (_loadingSeasonNumber.value == seasonNumber) {
                    _loadingSeasonNumber.value = null
                }
            }
        }
    }

    fun recheckPlaybackAvailability() {
        val loaded = (_detailState.value as? DetailUiState.Loaded)?.detail ?: return
        checkPlaybackAvailability(loaded)
    }

    private fun checkPlaybackAvailability(detail: MediaDetail) {
        availabilityJob?.cancel()
        availabilityJob = viewModelScope.launch {
            _playbackAvailability.value = PlaybackAvailabilityResult(
                state = PlaybackAvailabilityState.CHECKING,
                canonicalMediaId = detail.item.subjectId,
                message = "Checking playback availability…"
            )
            val result = try {
                playbackRepository.checkAvailability(detail)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                PlaybackAvailabilityResult(
                    state = PlaybackAvailabilityState.PROVIDER_UNAVAILABLE,
                    canonicalMediaId = detail.item.subjectId,
                    message = e.localizedMessage ?: "Unable to verify playback availability."
                )
            }
            _playbackAvailability.value = result
            // Enrich seasons if MovieBox returned seasons/episodes when metadata had none
            if (result.seasons.isNotEmpty()) {
                val currentLoaded = _detailState.value as? DetailUiState.Loaded
                if (currentLoaded != null &&
                    currentLoaded.detail.item.subjectId == detail.item.subjectId &&
                    currentLoaded.detail.seasons.isEmpty()
                ) {
                    _detailState.value = DetailUiState.Loaded(
                        currentLoaded.detail.copy(seasons = result.seasons)
                    )
                }
            }
        }
    }

    fun getEpisodesForPlayer(subjectId: String, seasonNumber: Int): List<EpisodeNavItem> {
        val loaded = (_detailState.value as? DetailUiState.Loaded)?.detail ?: return emptyList()
        if (loaded.item.subjectId != subjectId) return emptyList()
        val season = loaded.seasons.firstOrNull { it.seasonNumber == seasonNumber }
            ?: loaded.seasons.firstOrNull()
            ?: return emptyList()
        return season.episodes.map { ep ->
            EpisodeNavItem(
                seasonNumber = ep.seasonNumber,
                episodeNumber = ep.episodeNumber,
                title = ep.title
            )
        }
    }

    // --- Watchlist, Favorites, Ratings & History ---

    fun isInWatchlist(subjectId: String): Boolean {
        val state = watchlistState.value as? UiState.Success ?: return false
        val safeId = FirestoreIdUtils.sanitizeId(subjectId, "media")
        return state.data.any { it.id == safeId || it.subjectId == safeId || it.subjectId == subjectId }
    }

    fun isFavorite(subjectId: String): Boolean {
        val state = favoritesState.value as? UiState.Success ?: return false
        val safeId = FirestoreIdUtils.sanitizeId(subjectId, "media")
        return state.data.any { it.id == safeId || it.mediaId == safeId || it.mediaId == subjectId }
    }

    fun getUserReview(subjectId: String): UserReviewEntry? {
        val state = reviewsState.value as? UiState.Success ?: return null
        val safeId = FirestoreIdUtils.sanitizeId(subjectId, "media")
        return state.data.firstOrNull { it.id == safeId || it.mediaId == safeId || it.mediaId == subjectId }
    }

    fun toggleWatchlist(item: MediaItem) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("save \"${item.title}\" to your cloud Watchlist")
            return
        }
        val currentlySaved = isInWatchlist(item.subjectId)
        viewModelScope.launch {
            libraryRepository.toggleWatchlist(uid, item, currentlySaved)
                .onSuccess { nowSaved ->
                    _snackbarMessages.tryEmit(
                        if (nowSaved) "Added \"${item.title}\" to Watchlist"
                        else "Removed \"${item.title}\" from Watchlist"
                    )
                }
                .onFailure { err ->
                    _snackbarMessages.tryEmit(err.localizedMessage ?: "Could not update Watchlist")
                }
        }
    }

    fun toggleFavorite(item: MediaItem) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("add \"${item.title}\" to your Favourites")
            return
        }
        val currentlyFav = isFavorite(item.subjectId)
        viewModelScope.launch {
            libraryRepository.toggleFavorite(uid, item, currentlyFav)
                .onSuccess { nowFav ->
                    _snackbarMessages.tryEmit(
                        if (nowFav) "Added \"${item.title}\" to Favourites"
                        else "Removed \"${item.title}\" from Favourites"
                    )
                }
                .onFailure { err ->
                    _snackbarMessages.tryEmit(err.localizedMessage ?: "Could not update Favourites")
                }
        }
    }

    fun saveUserReview(item: MediaItem, rating: Double, note: String) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("rate and review \"${item.title}\"")
            return
        }
        viewModelScope.launch {
            libraryRepository.saveUserReview(uid, item, rating, note)
                .onSuccess { _snackbarMessages.tryEmit("Saved your ${rating.toInt()}/10 rating for \"${item.title}\"") }
                .onFailure { err -> _snackbarMessages.tryEmit(err.localizedMessage ?: "Could not save rating") }
        }
    }

    fun deleteUserReview(mediaDocId: String, title: String) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("manage your personal ratings")
            return
        }
        viewModelScope.launch {
            libraryRepository.deleteUserReview(uid, mediaDocId)
                .onSuccess { _snackbarMessages.tryEmit("Deleted rating for \"$title\"") }
                .onFailure { err -> _snackbarMessages.tryEmit(err.localizedMessage ?: "Delete failed") }
        }
    }

    fun removeFromWatchlist(docId: String, title: String) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("manage your cloud Watchlist")
            return
        }
        viewModelScope.launch {
            libraryRepository.removeFromWatchlist(uid, docId)
                .onSuccess { _snackbarMessages.tryEmit("Removed \"$title\" from Watchlist") }
                .onFailure { err -> _snackbarMessages.tryEmit(err.localizedMessage ?: "Remove failed") }
        }
    }

    fun removeFavorite(docId: String, title: String) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("manage your Favourites")
            return
        }
        viewModelScope.launch {
            libraryRepository.removeFavorite(uid, docId)
                .onSuccess { _snackbarMessages.tryEmit("Removed \"$title\" from Favourites") }
                .onFailure { err -> _snackbarMessages.tryEmit(err.localizedMessage ?: "Remove failed") }
        }
    }

    fun removeWatchProgress(progressDocId: String, title: String) {
        val uid = currentUserId?.takeIf { it.isNotBlank() } ?: run {
            _authPromptRequests.tryEmit("manage your Watch History")
            return
        }
        viewModelScope.launch {
            libraryRepository.removeWatchProgress(uid, progressDocId)
                .onSuccess { _snackbarMessages.tryEmit("Removed \"$title\" from Watch History") }
                .onFailure { err -> _snackbarMessages.tryEmit(err.localizedMessage ?: "Remove failed") }
        }
    }

    // --- Authorized Personal Media Library (User Streams & Self-Hosted Jellyfin) ---

    fun refreshPersonalMedia(overrideConfig: ServerConfig? = null) {
        if (!isAuthenticated) {
            _personalMediaState.value = UiState.Success(PersonalMediaLibrary())
            return
        }
        val cfg = overrideConfig ?: serverConfig.value
        if (!cfg.hasAnyCloudBackend) {
            _personalMediaState.value = UiState.Error(
                "Connect your CineVault Cloud Backend in the Server tab to manage Personal Media."
            )
            return
        }
        viewModelScope.launch {
            _personalMediaState.value = UiState.Loading
            playbackRepository.listPersonalMedia(configOverride = cfg)
                .onSuccess { lib ->
                    lib.items.forEach { cacheMediaItem(it.toMediaItem()) }
                    _personalMediaState.value = UiState.Success(lib)
                }
                .onFailure { err ->
                    _personalMediaState.value = UiState.Error(
                        err.localizedMessage ?: "Could not load Personal Media library."
                    )
                }
        }
    }

    fun addPersonalMedia(
        title: String,
        mediaType: MediaType,
        streamUrl: String,
        subtitleUrl: String = "",
        posterUrl: String = "",
        notes: String = ""
    ) {
        if (!isAuthenticated) {
            _authPromptRequests.tryEmit("add personal media streams to your private library")
            return
        }
        val cleanTitle = title.trim()
        val cleanUrl = streamUrl.trim()
        if (cleanTitle.isBlank()) {
            _snackbarMessages.tryEmit("Please enter a title.")
            return
        }
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            _snackbarMessages.tryEmit("Stream URL must start with http:// or https://")
            return
        }
        viewModelScope.launch {
            playbackRepository.addPersonalMedia(
                title = cleanTitle,
                mediaType = mediaType,
                streamUrl = cleanUrl,
                subtitleUrl = subtitleUrl.trim(),
                posterUrl = posterUrl.trim(),
                notes = notes.trim(),
                configOverride = serverConfig.value
            ).onSuccess { created ->
                cacheMediaItem(created.toMediaItem())
                _snackbarMessages.tryEmit("Added \"${created.title}\" to Personal Media")
                refreshPersonalMedia()
            }.onFailure { err ->
                _snackbarMessages.tryEmit(err.localizedMessage ?: "Failed to add stream")
            }
        }
    }

    fun deletePersonalMedia(itemId: String, title: String) {
        if (!isAuthenticated) {
            _authPromptRequests.tryEmit("manage your Personal Media library")
            return
        }
        viewModelScope.launch {
            playbackRepository.deletePersonalMedia(itemId, configOverride = serverConfig.value)
                .onSuccess {
                    _snackbarMessages.tryEmit("Removed \"$title\" from Personal Media")
                    refreshPersonalMedia()
                }
                .onFailure { err ->
                    _snackbarMessages.tryEmit(err.localizedMessage ?: "Could not delete item")
                }
        }
    }

    // --- Server & Worker Configuration ---

    fun saveServerConfig(
        baseUrl: String,
        authToken: String,
        routingMode: StreamRoutingMode,
        endpoints: EndpointPaths,
        workerBaseUrl: String? = null,
        secondaryWorkerBaseUrl: String? = null
    ) {
        val cleanBase = normalizeHttpUrl(baseUrl)
        val cleanWorker = workerBaseUrl?.let { normalizeHttpUrl(it) }
        val cleanSecondary = secondaryWorkerBaseUrl?.let { normalizeHttpUrl(it) }
        if (baseUrl.isNotBlank() && cleanBase == null) {
            _snackbarMessages.tryEmit("Server Base URL must start with http:// or https://")
            return
        }
        if (!workerBaseUrl.isNullOrBlank() && cleanWorker == null) {
            _snackbarMessages.tryEmit("Primary Cloud Playback API URL must start with http:// or https://")
            return
        }
        if (!secondaryWorkerBaseUrl.isNullOrBlank() && cleanSecondary == null) {
            _snackbarMessages.tryEmit("Secondary Failover Backend URL must start with http:// or https://")
            return
        }
        viewModelScope.launch {
            serverConfigRepository.saveServerSettings(
                baseUrl = cleanBase.orEmpty(),
                authToken = authToken.trim(),
                routingMode = routingMode,
                endpoints = endpoints,
                workerBaseUrl = cleanWorker,
                secondaryWorkerBaseUrl = cleanSecondary
            )
            _snackbarMessages.tryEmit("Server settings saved")
            _providerCapabilities.value = catalogueRepository.getProviderCapabilities()
            refreshHomeFeed()
            if (!cleanWorker.isNullOrBlank() || !cleanSecondary.isNullOrBlank()) {
                _backendHealth.value = playbackRepository.checkBackendHealthWithFailover(
                    primaryWorkerUrl = cleanWorker.orEmpty(),
                    secondaryWorkerUrl = cleanSecondary.orEmpty(),
                    authToken = authToken.trim()
                )
            } else {
                _backendHealth.value = null
            }
            recheckPlaybackAvailability()
        }
    }

    fun testServerConnection(
        baseUrl: String,
        authToken: String,
        routingMode: StreamRoutingMode,
        endpoints: EndpointPaths,
        workerBaseUrl: String = "",
        secondaryWorkerBaseUrl: String = ""
    ) {
        val trimmedBase = baseUrl.trim()
        val trimmedWorker = workerBaseUrl.trim()
        val trimmedSecondary = secondaryWorkerBaseUrl.trim()
        val cleanBase = normalizeHttpUrl(trimmedBase)
        val cleanWorker = normalizeHttpUrl(trimmedWorker)
        val cleanSecondary = normalizeHttpUrl(trimmedSecondary)

        if (trimmedBase.isBlank() && trimmedWorker.isBlank() && trimmedSecondary.isBlank()) {
            _diagnostics.value = ServerDiagnostics(
                isChecking = false,
                reachable = false,
                summary = "No backend URL entered",
                hint = "Enter your Primary AWS EC2 Cloud Playback API URL, Secondary Failover URL, or MovieBox FastAPI Server URL first."
            )
            return
        }
        if (trimmedBase.isNotBlank() && cleanBase == null) {
            _diagnostics.value = ServerDiagnostics(
                isChecking = false,
                reachable = false,
                summary = "Invalid MovieBox Server URL",
                hint = "URL must start with http:// or https:// (for example https://api.yourdomain.com)."
            )
            return
        }
        if (trimmedWorker.isNotBlank() && cleanWorker == null) {
            _diagnostics.value = ServerDiagnostics(
                isChecking = false,
                reachable = false,
                summary = "Invalid Primary Cloud Playback API URL",
                hint = "URL must start with http:// or https:// (for example https://api.yourdomain.com)."
            )
            return
        }
        if (trimmedSecondary.isNotBlank() && cleanSecondary == null) {
            _diagnostics.value = ServerDiagnostics(
                isChecking = false,
                reachable = false,
                summary = "Invalid Secondary Failover Backend URL",
                hint = "URL must start with http:// or https:// (for example https://backup-api.yourdomain.com)."
            )
            return
        }

        viewModelScope.launch {
            val hasCloudUrl = !cleanWorker.isNullOrBlank() || !cleanSecondary.isNullOrBlank()
            _diagnostics.value = ServerDiagnostics(
                isChecking = true,
                summary = if (hasCloudUrl) {
                    "Probing CineVault Cloud Playback API…"
                } else {
                    "Probing backend health…"
                }
            )

            var healthReport: BackendHealthReport? = null
            if (hasCloudUrl) {
                healthReport = playbackRepository.checkBackendHealthWithFailover(
                    primaryWorkerUrl = cleanWorker.orEmpty(),
                    secondaryWorkerUrl = cleanSecondary.orEmpty(),
                    authToken = authToken.trim()
                )
                _backendHealth.value = healthReport
            } else if (!cleanBase.isNullOrBlank()) {
                // Check whether the URL entered in the direct field is actually a CineVault Node.js backend
                val detectedNodeHealth = playbackRepository.checkBackendHealth(
                    workerBaseUrl = cleanBase,
                    authToken = authToken.trim()
                )
                if (detectedNodeHealth.reachable) {
                    healthReport = detectedNodeHealth
                    _backendHealth.value = detectedNodeHealth
                } else {
                    _backendHealth.value = null
                }
            } else {
                _backendHealth.value = null
            }

            val baseDuplicatesCloud = !cleanBase.isNullOrBlank() &&
                (cleanBase == cleanWorker || cleanBase == cleanSecondary)

            if (healthReport != null && (cleanBase.isNullOrBlank() || baseDuplicatesCloud || !hasCloudUrl)) {
                val badges = buildList {
                    add("Firebase: ${if (healthReport.firebaseReady) "Connected" else "Offline"}")
                    healthReport.metadataProviders.forEach { (name, active) ->
                        if (active) add("Metadata: $name")
                    }
                    val healthyNames = healthReport.playbackProviders
                        .filter { it.healthy == true }
                        .map { it.name }
                    if (healthyNames.isNotEmpty()) {
                        healthyNames.forEach { add("Provider: $it") }
                    } else if (healthReport.playbackProviders.isNotEmpty()) {
                        add("Providers: 0/${healthReport.playbackProviders.size} configured")
                    }
                }
                val extraHint = if (!hasCloudUrl && !cleanBase.isNullOrBlank()) {
                    "Tip: Move this URL into Primary Cloud Playback API URL and tap Save for full playback routing."
                } else {
                    healthReport.errorDetail
                }
                _diagnostics.value = ServerDiagnostics(
                    isChecking = false,
                    reachable = healthReport.reachable,
                    statusCode = if (healthReport.reachable) 200 else null,
                    latencyMs = healthReport.latencyMs,
                    serverTitle = "CineVault Cloud Playback API",
                    detectedRoutes = badges,
                    summary = healthReport.summary,
                    hint = extraHint
                )
            } else if (!cleanBase.isNullOrBlank()) {
                val draftConfig = serverConfig.value.copy(
                    baseUrl = cleanBase,
                    authToken = authToken.trim(),
                    routingMode = routingMode,
                    endpoints = endpoints
                )
                val directResult = apiClient.testConnection(draftConfig)
                // Never overwrite a healthy Cloud Playback API result with a secondary legacy failure
                if (healthReport?.reachable == true && directResult.reachable != true) {
                    _diagnostics.value = ServerDiagnostics(
                        isChecking = false,
                        reachable = true,
                        statusCode = 200,
                        latencyMs = healthReport.latencyMs,
                        serverTitle = "CineVault Cloud Playback API",
                        detectedRoutes = listOf("Firebase: ${if (healthReport.firebaseReady) "Connected" else "Offline"}"),
                        summary = healthReport.summary,
                        hint = "Cloud Playback API is reachable. Optional Direct FastAPI check reported: ${directResult.summary}"
                    )
                } else {
                    _diagnostics.value = directResult
                }
            }
        }
    }

    private fun normalizeHttpUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            null
        }
    }

    fun emitNotice(message: String) {
        _snackbarMessages.tryEmit(message)
    }

    private fun extractFirestoreMessage(error: Throwable, fallback: String): String {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val rootError = firestoreError ?: error
        Log.w(TAG, fallback, rootError)
        return rootError.message ?: fallback
    }

    companion object {
        private const val TAG = "CineVaultVM"
        private const val STOP_TIMEOUT_MS = 5000L

        /**
         * Derives personalized recommendations for authenticated users based on their
         * synced Watchlist, Favourites, Personal Ratings, and Watch History.
         * Returns an empty list if the user has no personal signals yet.
         */
        fun computePersonalizedRecommendations(
            watchlist: List<WatchlistEntry>,
            favorites: List<FavoriteEntry>,
            reviews: List<UserReviewEntry>,
            watchProgress: List<WatchProgressEntry>,
            candidates: List<MediaItem>,
            cachedItemsById: Map<String, MediaItem> = emptyMap(),
            maxResults: Int = 12
        ): List<MediaItem> {
            val hasSignals = watchlist.isNotEmpty() ||
                favorites.isNotEmpty() ||
                reviews.isNotEmpty() ||
                watchProgress.isNotEmpty()
            if (!hasSignals || candidates.isEmpty()) return emptyList()

            val excludedIds = buildSet {
                watchlist.forEach {
                    add(it.id)
                    add(it.subjectId)
                    add(FirestoreIdUtils.sanitizeId(it.subjectId, "media"))
                }
                favorites.forEach {
                    add(it.id)
                    add(it.mediaId)
                    add(FirestoreIdUtils.sanitizeId(it.mediaId, "media"))
                }
                reviews.forEach {
                    add(it.id)
                    add(it.mediaId)
                    add(FirestoreIdUtils.sanitizeId(it.mediaId, "media"))
                }
                watchProgress.forEach {
                    add(it.subjectId)
                    add(FirestoreIdUtils.sanitizeId(it.subjectId, "media"))
                }
            }

            val typeWeights = mutableMapOf<MediaType, Double>()
            val genreWeights = mutableMapOf<String, Double>()
            val lookupMap = buildMap {
                cachedItemsById.forEach { (k, v) ->
                    put(k, v)
                    put(FirestoreIdUtils.sanitizeId(k, "media"), v)
                }
                candidates.forEach { item ->
                    put(item.subjectId, item)
                    put(FirestoreIdUtils.sanitizeId(item.subjectId, "media"), item)
                }
            }

            fun boostItem(rawId: String, rawType: String, weight: Double) {
                val type = MediaType.fromRaw(rawType)
                typeWeights[type] = (typeWeights[type] ?: 0.0) + weight
                val matched = lookupMap[rawId] ?: lookupMap[FirestoreIdUtils.sanitizeId(rawId, "media")]
                matched?.genres?.forEach { genre ->
                    val norm = genre.trim().lowercase()
                    if (norm.isNotBlank()) {
                        genreWeights[norm] = (genreWeights[norm] ?: 0.0) + weight
                    }
                }
            }

            favorites.forEach { boostItem(it.mediaId.ifBlank { it.id }, it.mediaType, 3.0) }
            reviews.forEach { rev ->
                val weight = when {
                    rev.personalRating >= 8.0 -> 3.5
                    rev.personalRating >= 6.0 -> 1.5
                    else -> -1.0
                }
                boostItem(rev.mediaId.ifBlank { rev.id }, rev.mediaType, weight)
            }
            watchlist.forEach { boostItem(it.subjectId.ifBlank { it.id }, it.mediaType, 2.0) }
            watchProgress.forEach { boostItem(it.subjectId, it.mediaType, 1.5) }

            val maxTypeWeight = typeWeights.values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
            val maxGenreWeight = genreWeights.values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0

            return candidates
                .asSequence()
                .filter { item ->
                    val safeId = FirestoreIdUtils.sanitizeId(item.subjectId, "media")
                    item.subjectId !in excludedIds && safeId !in excludedIds
                }
                .map { item ->
                    val typeScore = ((typeWeights[item.mediaType] ?: 0.0) / maxTypeWeight) * 2.5
                    val genreScore = item.genres
                        .mapNotNull { genreWeights[it.trim().lowercase()] }
                        .sum()
                        .let { total -> (total / maxGenreWeight).coerceAtMost(3.0) * 2.0 }
                    val qualityScore = (item.rating.coerceIn(0.0, 10.0) / 10.0) * 1.5
                    item to (typeScore + genreScore + qualityScore)
                }
                .sortedByDescending { it.second }
                .take(maxResults)
                .map { it.first }
                .toList()
        }
    }
}
