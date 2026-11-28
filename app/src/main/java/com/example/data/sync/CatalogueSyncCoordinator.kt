package com.example.data.sync

import com.example.data.model.CatalogueCategory
import com.example.data.model.DiscoverFilter
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.IngestionStateDoc
import com.example.data.model.ProviderId
import com.example.data.model.ServerConfig
import com.example.data.repository.CatalogueRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class ActiveSyncStatus(
    val running: Boolean = false,
    val jobId: String = "",
    val provider: ProviderId = ProviderId.ANILIST,
    val category: CatalogueCategory = CatalogueCategory.ANIME,
    val currentPage: Int = 0,
    val maxPages: Int = 0,
    val processed: Int = 0,
    val inserted: Int = 0,
    val updated: Int = 0,
    val duplicates: Int = 0,
    val errors: Int = 0,
    val statusMessage: String = ""
)

class CatalogueSyncCoordinator(
    private val db: FirebaseFirestore,
    private val catalogueRepository: CatalogueRepository,
    private val okHttpClient: OkHttpClient,
    private val auth: FirebaseAuth = Firebase.auth
) {
    private val _activeSync = MutableStateFlow(ActiveSyncStatus())
    val activeSync: StateFlow<ActiveSyncStatus> = _activeSync.asStateFlow()

    private val pauseRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    fun requestPause() {
        pauseRequested.set(true)
        _activeSync.value = _activeSync.value.copy(statusMessage = "Pausing after current page…")
    }

    fun requestCancel() {
        cancelRequested.set(true)
        _activeSync.value = _activeSync.value.copy(statusMessage = "Cancelling sync…")
    }

    /**
     * Runs a bounded, resumable, idempotent ingestion batch directly from Android (owner-only),
     * reading/updating checkpoints in /ingestion_state/{stateId} and writing structured logs to
     * /ingestion_jobs/{jobId}/logs/{logId}.
     */
    suspend fun runResumableSync(
        provider: ProviderId,
        category: CatalogueCategory,
        pagesToFetch: Int = 2,
        resumeFromCheckpoint: Boolean = true,
        enrichDetails: Boolean = false
    ): Result<String> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("Sign in as the application owner first."))
        val adapter = catalogueRepository.providerFor(provider)
        if (!adapter.isConfigured()) {
            return Result.failure(IllegalStateException(adapter.capability.statusDetail))
        }
        if (_activeSync.value.running) {
            return Result.failure(IllegalStateException("A sync job is already running."))
        }

        pauseRequested.set(false)
        cancelRequested.set(false)

        val stateId = FirestoreIdUtils.stateDocId(provider, category)
        val stateRef = db.collection("ingestion_state").document(stateId)
        val existingState = runCatching {
            stateRef.get().await().toObject(IngestionStateDoc::class.java)
        }.getOrNull()

        val startPage = if (resumeFromCheckpoint && existingState != null) {
            (existingState.lastCompletedPage + 1).coerceAtLeast(1)
        } else {
            1
        }
        val boundedPages = pagesToFetch.coerceIn(1, 25)
        val targetEndPage = (startPage + boundedPages - 1).coerceAtMost(5000)

        val jobId = FirestoreIdUtils.sanitizeId(
            "job_${provider.wireValue.lowercase()}_${category.wireValue.lowercase()}_${System.currentTimeMillis()}",
            "job"
        )
        val jobRef = db.collection("ingestion_jobs").document(jobId)

        var processed = 0
        var inserted = 0
        var updated = 0
        var duplicates = 0
        var errors = 0
        var lastError = ""
        var lastCompletedPage = existingState?.lastCompletedPage ?: 0
        var totalSynced = existingState?.totalSynced ?: 0

        try {
            jobRef.set(
                mapOf(
                    "provider" to provider.wireValue,
                    "category" to category.wireValue,
                    "status" to "RUNNING",
                    "currentPage" to startPage,
                    "maxPages" to targetEndPage,
                    "processedCount" to 0,
                    "insertedCount" to 0,
                    "updatedCount" to 0,
                    "duplicateCandidateCount" to 0,
                    "errorCount" to 0,
                    "lastError" to "",
                    "triggeredByUid" to uid,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            writeLog(jobId, "INFO", "Started ${provider.displayName} (${category.label}) sync from page $startPage to $targetEndPage", startPage)

            _activeSync.value = ActiveSyncStatus(
                running = true,
                jobId = jobId,
                provider = provider,
                category = category,
                currentPage = startPage,
                maxPages = targetEndPage,
                statusMessage = "Syncing ${provider.displayName} • ${category.label} (page $startPage/$targetEndPage)…"
            )

            var finalStatus = "COMPLETED"
            for (page in startPage..targetEndPage) {
                if (cancelRequested.get()) {
                    finalStatus = "CANCELLED"
                    writeLog(jobId, "WARN", "Sync cancelled by owner before page $page", page)
                    break
                }
                if (pauseRequested.get()) {
                    finalStatus = "PAUSED"
                    writeLog(jobId, "INFO", "Sync paused cleanly before page $page; checkpoint saved at page $lastCompletedPage", page)
                    break
                }

                _activeSync.value = _activeSync.value.copy(
                    currentPage = page,
                    statusMessage = "Fetching ${provider.displayName} page $page of $targetEndPage…"
                )

                val pageRes = adapter.discover(DiscoverFilter(category = category), page)
                if (pageRes.isFailure) {
                    errors++
                    lastError = pageRes.exceptionOrNull()?.localizedMessage.orEmpty().take(900)
                    writeLog(jobId, "ERROR", "Page $page failed: $lastError", page)
                    finalStatus = "FAILED"
                    break
                }

                val paged = pageRes.getOrThrow()
                if (paged.items.isEmpty()) {
                    writeLog(jobId, "INFO", "No more records returned at page $page; ending batch.", page)
                    break
                }

                for (item in paged.items) {
                    if (cancelRequested.get()) break
                    val enrichedDetail = if (enrichDetails) {
                        adapter.fetchDetail(item.subjectId, item.mediaType).getOrNull()
                    } else null

                    val outcome = catalogueRepository.ingestMediaItem(
                        incoming = enrichedDetail?.item ?: item,
                        detail = enrichedDetail
                    )
                    processed++
                    outcome.onSuccess { res ->
                        if (res.inserted) inserted++
                        if (res.updated) updated++
                        if (res.duplicateFlagged) duplicates++
                    }.onFailure { err ->
                        errors++
                        lastError = err.localizedMessage.orEmpty().take(900)
                    }
                }

                lastCompletedPage = page
                totalSynced += paged.items.size

                // Persist checkpoint and progress after every page for true resumability
                stateRef.set(
                    mapOf(
                        "provider" to provider.wireValue,
                        "category" to category.wireValue,
                        "lastCompletedPage" to lastCompletedPage,
                        "totalSynced" to totalSynced,
                        "lastStatus" to "RUNNING",
                        "lastError" to lastError,
                        "lastSyncedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()

                jobRef.update(
                    mapOf(
                        "status" to "RUNNING",
                        "currentPage" to page,
                        "maxPages" to targetEndPage,
                        "processedCount" to processed,
                        "insertedCount" to inserted,
                        "updatedCount" to updated,
                        "duplicateCandidateCount" to duplicates,
                        "errorCount" to errors,
                        "lastError" to lastError,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()

                writeLog(
                    jobId,
                    "INFO",
                    "Page $page synced: +$inserted inserted, $updated updated, $duplicates fuzzy dupes, $errors errors",
                    page
                )

                _activeSync.value = _activeSync.value.copy(
                    currentPage = page,
                    processed = processed,
                    inserted = inserted,
                    updated = updated,
                    duplicates = duplicates,
                    errors = errors
                )

                if (!paged.hasNextPage) {
                    writeLog(jobId, "INFO", "Provider reached last available page ($page).", page)
                    break
                }
            }

            // Finalize job & checkpoint state
            jobRef.update(
                mapOf(
                    "status" to finalStatus,
                    "currentPage" to lastCompletedPage,
                    "maxPages" to targetEndPage,
                    "processedCount" to processed,
                    "insertedCount" to inserted,
                    "updatedCount" to updated,
                    "duplicateCandidateCount" to duplicates,
                    "errorCount" to errors,
                    "lastError" to lastError,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            stateRef.set(
                mapOf(
                    "provider" to provider.wireValue,
                    "category" to category.wireValue,
                    "lastCompletedPage" to lastCompletedPage,
                    "totalSynced" to totalSynced,
                    "lastStatus" to finalStatus,
                    "lastError" to lastError,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            _activeSync.value = ActiveSyncStatus(
                running = false,
                jobId = jobId,
                provider = provider,
                category = category,
                currentPage = lastCompletedPage,
                maxPages = targetEndPage,
                processed = processed,
                inserted = inserted,
                updated = updated,
                duplicates = duplicates,
                errors = errors,
                statusMessage = "$finalStatus: $inserted new, $updated updated, $duplicates duplicates"
            )
            return Result.success("Sync $finalStatus ($inserted inserted, $updated updated)")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = e.localizedMessage ?: "Ingestion job failed."
            runCatching {
                jobRef.update(
                    mapOf(
                        "status" to "FAILED",
                        "errorCount" to (errors + 1),
                        "lastError" to msg.take(900),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            _activeSync.value = _activeSync.value.copy(
                running = false,
                errors = errors + 1,
                statusMessage = "Failed: $msg"
            )
            return Result.failure(e)
        }
    }

    /**
     * Dispatches a background large-scale ingestion job to the owner's deployed Cloud Run
     * ingestion worker (/backend/ingestion-worker), authenticating with the owner's Firebase ID token.
     */
    suspend fun triggerRemoteCloudWorker(
        config: ServerConfig,
        provider: ProviderId,
        category: CatalogueCategory,
        maxPages: Int
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(config.isWorkerConfigured) {
                "Configure your Cloud Run Ingestion Worker URL in the Server tab first."
            }
            val token = auth.currentUser?.getIdToken(false)?.await()?.token
                ?: throw IllegalStateException("Sign in as the owner to authorize remote worker triggers.")
            val bodyJson = JSONObject().apply {
                put("provider", provider.wireValue)
                put("category", category.wireValue)
                put("maxPages", maxPages.coerceIn(1, 100))
                put("resume", true)
            }
            val req = Request.Builder()
                .url("${config.normalizedWorkerBaseUrl}/sync/trigger")
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .post(bodyJson.toString().toRequestBody(JSON_TYPE))
                .build()

            okHttpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code !in 200..299) {
                    throw IOException("Cloud Run worker returned HTTP ${resp.code}: ${raw.take(200)}")
                }
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                val jobId = parsed?.optString("jobId").orEmpty()
                "Cloud Worker queued ${provider.displayName} (${category.label}) ${if (jobId.isNotBlank()) "• Job $jobId" else ""}"
            }
        }
    }

    suspend fun resetCheckpoint(provider: ProviderId, category: CatalogueCategory): Result<Unit> {
        return try {
            val stateId = FirestoreIdUtils.stateDocId(provider, category)
            db.collection("ingestion_state").document(stateId).set(
                mapOf(
                    "provider" to provider.wireValue,
                    "category" to category.wireValue,
                    "lastCompletedPage" to 0,
                    "totalSynced" to 0,
                    "lastStatus" to "IDLE",
                    "lastError" to "",
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun writeLog(jobId: String, level: String, message: String, page: Int) {
        runCatching {
            val logId = "log_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
            db.collection("ingestion_jobs").document(jobId)
                .collection("logs").document(logId)
                .set(
                    mapOf(
                        "level" to level,
                        "message" to message.take(1000).ifBlank { "Event" },
                        "page" to page.coerceIn(0, 5000),
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
        }
    }

    companion object {
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
