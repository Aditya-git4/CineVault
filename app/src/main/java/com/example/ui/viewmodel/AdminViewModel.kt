package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.CatalogueCategory
import com.example.data.model.CatalogueStats
import com.example.data.model.DuplicateCandidateDoc
import com.example.data.model.IngestionJobDoc
import com.example.data.model.IngestionLogDoc
import com.example.data.model.IngestionStateDoc
import com.example.data.model.ProviderCapability
import com.example.data.model.ProviderId
import com.example.data.model.ServerConfig
import com.example.data.repository.CatalogueRepository
import com.example.data.sync.ActiveSyncStatus
import com.example.data.sync.CatalogueSyncCoordinator
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AdminViewModel(
    private val catalogueRepository: CatalogueRepository,
    private val syncCoordinator: CatalogueSyncCoordinator
) : ViewModel() {

    val activeSync: StateFlow<ActiveSyncStatus> = syncCoordinator.activeSync

    val duplicateCandidates: StateFlow<List<DuplicateCandidateDoc>> =
        catalogueRepository.observeDuplicateCandidates()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val catalogueStats: StateFlow<CatalogueStats> = combine(
        catalogueRepository.observeCloudCatalogue(limitCount = 500),
        duplicateCandidates
    ) { records, dupes ->
        catalogueRepository.computeCatalogueStats(records, dupes.size)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), CatalogueStats())

    val ingestionJobs: StateFlow<List<IngestionJobDoc>> =
        catalogueRepository.observeIngestionJobs()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val ingestionStates: StateFlow<List<IngestionStateDoc>> =
        catalogueRepository.observeIngestionStates()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _selectedJobId = MutableStateFlow<String?>(null)
    val selectedJobId: StateFlow<String?> = _selectedJobId.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedJobLogs: StateFlow<List<IngestionLogDoc>> = _selectedJobId
        .flatMapLatest { jobId ->
            if (jobId.isNullOrBlank()) flowOf(emptyList())
            else catalogueRepository.observeJobLogs(jobId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _adminNotices = MutableSharedFlow<String>(extraBufferCapacity = 6)
    val adminNotices: SharedFlow<String> = _adminNotices.asSharedFlow()

    fun getProviderCapabilities(): List<ProviderCapability> =
        catalogueRepository.getProviderCapabilities()

    fun selectJobForLogs(jobId: String?) {
        _selectedJobId.value = if (_selectedJobId.value == jobId) null else jobId
    }

    fun startLocalResumableSync(
        provider: ProviderId,
        category: CatalogueCategory,
        pages: Int,
        resumeFromCheckpoint: Boolean,
        enrichDetails: Boolean
    ) {
        viewModelScope.launch {
            syncCoordinator.runResumableSync(
                provider = provider,
                category = category,
                pagesToFetch = pages,
                resumeFromCheckpoint = resumeFromCheckpoint,
                enrichDetails = enrichDetails
            ).onSuccess { msg ->
                _adminNotices.tryEmit(msg)
            }.onFailure { err ->
                _adminNotices.tryEmit(err.localizedMessage ?: "Sync failed")
            }
        }
    }

    fun pauseActiveSync() {
        syncCoordinator.requestPause()
        _adminNotices.tryEmit("Pause requested — stopping after current page")
    }

    fun cancelActiveSync() {
        syncCoordinator.requestCancel()
        _adminNotices.tryEmit("Cancel requested")
    }

    fun resetCheckpoint(provider: ProviderId, category: CatalogueCategory) {
        viewModelScope.launch {
            syncCoordinator.resetCheckpoint(provider, category)
                .onSuccess { _adminNotices.tryEmit("Checkpoint reset for ${provider.displayName} • ${category.label}") }
                .onFailure { err -> _adminNotices.tryEmit(err.localizedMessage ?: "Reset failed") }
        }
    }

    fun triggerRemoteWorker(
        config: ServerConfig,
        provider: ProviderId,
        category: CatalogueCategory,
        pages: Int
    ) {
        viewModelScope.launch {
            syncCoordinator.triggerRemoteCloudWorker(config, provider, category, pages)
                .onSuccess { msg -> _adminNotices.tryEmit(msg) }
                .onFailure { err -> _adminNotices.tryEmit(err.localizedMessage ?: "Remote worker call failed") }
        }
    }

    fun resolveDuplicate(candidate: DuplicateCandidateDoc, merge: Boolean) {
        viewModelScope.launch {
            catalogueRepository.resolveDuplicateCandidate(candidate, merge)
                .onSuccess {
                    _adminNotices.tryEmit(
                        if (merge) "Merged duplicate into \"${candidate.existingTitle}\""
                        else "Dismissed duplicate candidate \"${candidate.incomingTitle}\""
                    )
                }
                .onFailure { err ->
                    _adminNotices.tryEmit(err.localizedMessage ?: "Failed to update duplicate candidate")
                }
        }
    }

    companion object {
        const val OWNER_EMAIL = "jaiswaladitya880@gmail.com"
        fun isOwnerAccount(email: String?): Boolean =
            email?.trim().equals(OWNER_EMAIL, ignoreCase = true)
    }
}
