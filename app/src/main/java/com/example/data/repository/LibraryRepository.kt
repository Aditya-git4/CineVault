package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.WatchProgressEntry
import com.example.data.model.WatchlistEntry
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class LibraryRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(expectedUserId: String): String {
        val uid = auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in with Google before accessing cloud sync.")
        check(uid == expectedUserId) { "Signed-in account changed; refusing cross-user operation." }
        return uid
    }

    fun observeWatchlist(userId: String): Flow<List<WatchlistEntry>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/watchlist"
        emitAll(
            db.collection("users").document(uid).collection("watchlist")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        WatchlistEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeWatchProgress(userId: String): Flow<List<WatchProgressEntry>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/watchProgress"
        emitAll(
            db.collection("users").document(uid).collection("watchProgress")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        WatchProgressEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun toggleWatchlist(userId: String, item: MediaItem, currentlyInWatchlist: Boolean): Result<Boolean> {
        val docId = FirestoreIdUtils.sanitizeId(item.subjectId, "media")
        val docPath = "users/$userId/watchlist/$docId"
        return try {
            val uid = requireUserId(userId)
            val docRef = db.collection("users").document(uid).collection("watchlist").document(docId)
            if (currentlyInWatchlist) {
                docRef.delete().await()
                Result.success(false)
            } else {
                val safeTitle = item.title.trim().take(200).ifBlank { "Untitled" }
                val payload = mapOf(
                    "userId" to uid,
                    "subjectId" to docId,
                    "title" to safeTitle,
                    "posterUrl" to item.posterUrl.trim().take(1000),
                    "backdropUrl" to item.backdropUrl.trim().take(1000),
                    "mediaType" to item.mediaType.wireValue,
                    "releaseYear" to item.releaseYear.trim().take(16),
                    "rating" to item.rating.coerceIn(0.0, 10.0),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
                Result.success(true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(
                e,
                if (currentlyInWatchlist) OperationType.DELETE else OperationType.CREATE,
                docPath
            )
            Result.failure(e)
        }
    }

    suspend fun removeFromWatchlist(userId: String, docId: String): Result<Unit> {
        val sanitized = FirestoreIdUtils.sanitizeId(docId, "media")
        val docPath = "users/$userId/watchlist/$sanitized"
        return try {
            val uid = requireUserId(userId)
            db.collection("users").document(uid)
                .collection("watchlist").document(sanitized)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveWatchProgress(
        userId: String,
        subjectId: String,
        title: String,
        posterUrl: String,
        backdropUrl: String,
        mediaType: MediaType,
        seasonNumber: Int,
        episodeNumber: Int,
        episodeTitle: String,
        positionMs: Long,
        durationMs: Long
    ): Result<Unit> {
        val safeSubjectId = FirestoreIdUtils.sanitizeId(subjectId, "media")
        val docId = FirestoreIdUtils.progressDocumentId(safeSubjectId, mediaType, seasonNumber, episodeNumber)
        val docPath = "users/$userId/watchProgress/$docId"
        return try {
            val uid = requireUserId(userId)
            val docRef = db.collection("users").document(uid)
                .collection("watchProgress").document(docId)

            val clampedDuration = durationMs.coerceIn(0L, 864_000_000L)
            val clampedPosition = positionMs.coerceIn(0L, 864_000_000L)
            val isCompleted = clampedDuration > 0L &&
                (clampedPosition.toDouble() / clampedDuration.toDouble()) >= 0.92
            val safeTitle = title.trim().take(200).ifBlank { "Untitled" }
            val safeSeason = seasonNumber.coerceIn(0, 999)
            val safeEpisode = episodeNumber.coerceIn(0, 9999)

            val existing = docRef.get().await()
            if (existing.exists()) {
                val updatePayload = mapOf(
                    "title" to safeTitle,
                    "posterUrl" to posterUrl.trim().take(1000),
                    "backdropUrl" to backdropUrl.trim().take(1000),
                    "mediaType" to mediaType.wireValue,
                    "seasonNumber" to safeSeason,
                    "episodeNumber" to safeEpisode,
                    "episodeTitle" to episodeTitle.trim().take(200),
                    "positionMs" to clampedPosition,
                    "durationMs" to clampedDuration,
                    "completed" to isCompleted,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updatePayload).await()
            } else {
                val createPayload = mapOf(
                    "userId" to uid,
                    "subjectId" to safeSubjectId,
                    "title" to safeTitle,
                    "posterUrl" to posterUrl.trim().take(1000),
                    "backdropUrl" to backdropUrl.trim().take(1000),
                    "mediaType" to mediaType.wireValue,
                    "seasonNumber" to safeSeason,
                    "episodeNumber" to safeEpisode,
                    "episodeTitle" to episodeTitle.trim().take(200),
                    "positionMs" to clampedPosition,
                    "durationMs" to clampedDuration,
                    "completed" to isCompleted,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun removeWatchProgress(userId: String, progressDocId: String): Result<Unit> {
        val sanitized = FirestoreIdUtils.sanitizeId(progressDocId, "media")
        val docPath = "users/$userId/watchProgress/$sanitized"
        return try {
            val uid = requireUserId(userId)
            db.collection("users").document(uid)
                .collection("watchProgress").document(sanitized)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    fun observeFavorites(userId: String): Flow<List<com.example.data.model.FavoriteEntry>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/favorites"
        emitAll(
            db.collection("users").document(uid).collection("favorites")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        com.example.data.model.FavoriteEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun toggleFavorite(userId: String, item: MediaItem, currentlyFavorite: Boolean): Result<Boolean> {
        val docId = FirestoreIdUtils.sanitizeId(item.subjectId, "media")
        val docPath = "users/$userId/favorites/$docId"
        return try {
            val uid = requireUserId(userId)
            val docRef = db.collection("users").document(uid).collection("favorites").document(docId)
            if (currentlyFavorite) {
                docRef.delete().await()
                Result.success(false)
            } else {
                val payload = mapOf(
                    "userId" to uid,
                    "mediaId" to docId,
                    "title" to item.title.trim().take(240).ifBlank { "Untitled" },
                    "posterUrl" to item.posterUrl.trim().take(1000),
                    "backdropUrl" to item.backdropUrl.trim().take(1000),
                    "mediaType" to item.mediaType.wireValue,
                    "releaseYear" to item.releaseYear.trim().take(16),
                    "rating" to item.rating.coerceIn(0.0, 10.0),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
                Result.success(true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(
                e,
                if (currentlyFavorite) OperationType.DELETE else OperationType.CREATE,
                docPath
            )
            Result.failure(e)
        }
    }

    suspend fun removeFavorite(userId: String, mediaDocId: String): Result<Unit> {
        val sanitized = FirestoreIdUtils.sanitizeId(mediaDocId, "media")
        val docPath = "users/$userId/favorites/$sanitized"
        return try {
            val uid = requireUserId(userId)
            db.collection("users").document(uid)
                .collection("favorites").document(sanitized)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    fun observeReviews(userId: String): Flow<List<com.example.data.model.UserReviewEntry>> = flow {
        val uid = requireUserId(userId)
        val path = "users/$uid/reviews"
        emitAll(
            db.collection("users").document(uid).collection("reviews")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        com.example.data.model.UserReviewEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun saveUserReview(
        userId: String,
        item: MediaItem,
        personalRating: Double,
        note: String
    ): Result<Unit> {
        val docId = FirestoreIdUtils.sanitizeId(item.subjectId, "media")
        val docPath = "users/$userId/reviews/$docId"
        return try {
            val uid = requireUserId(userId)
            val docRef = db.collection("users").document(uid).collection("reviews").document(docId)
            val clampedRating = personalRating.coerceIn(1.0, 10.0)
            val safeTitle = item.title.trim().take(240).ifBlank { "Untitled" }
            val safePoster = item.posterUrl.trim().take(1000)
            val safeNote = note.trim().take(1000)
            val existing = docRef.get().await()
            if (existing.exists()) {
                val updatePayload = mapOf(
                    "title" to safeTitle,
                    "posterUrl" to safePoster,
                    "mediaType" to item.mediaType.wireValue,
                    "personalRating" to clampedRating,
                    "note" to safeNote,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updatePayload).await()
            } else {
                val createPayload = mapOf(
                    "userId" to uid,
                    "mediaId" to docId,
                    "title" to safeTitle,
                    "posterUrl" to safePoster,
                    "mediaType" to item.mediaType.wireValue,
                    "personalRating" to clampedRating,
                    "note" to safeNote,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteUserReview(userId: String, mediaDocId: String): Result<Unit> {
        val sanitized = FirestoreIdUtils.sanitizeId(mediaDocId, "media")
        val docPath = "users/$userId/reviews/$sanitized"
        return try {
            val uid = requireUserId(userId)
            db.collection("users").document(uid)
                .collection("reviews").document(sanitized)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
