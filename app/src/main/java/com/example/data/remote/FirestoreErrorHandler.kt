package com.example.data.remote

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class OperationType(val value: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write")
}

fun handleFirestoreError(
    exception: Throwable,
    operationType: OperationType,
    path: String?
): String {
    val causes = generateSequence(exception) { it.cause }
    val rootError = causes.firstOrNull { it is FirebaseFirestoreException }
        ?: causes.firstOrNull { it !is CancellationException }
        ?: exception

    val currentUser = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()

    val errorInfoJson = buildJsonObject {
        put("error", rootError.message ?: rootError.toString())
        put("operationType", operationType.value)
        put("path", path ?: "")
        put(
            "authInfo",
            buildJsonObject {
                put("userId", currentUser?.uid ?: "")
                put("email", currentUser?.email ?: "")
                put("emailVerified", currentUser?.isEmailVerified ?: false)
                put("tenantId", currentUser?.tenantId ?: "")
                put(
                    "providerInfo",
                    buildJsonArray {
                        currentUser?.providerData?.forEach { provider ->
                            add(
                                buildJsonObject {
                                    put("providerId", provider.providerId)
                                    put("email", provider.email ?: "")
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    val jsonString = errorInfoJson.toString()
    runCatching { Log.e("FirestoreError", "Firestore Error: $jsonString") }
    return jsonString
}

fun formatFirestoreUserMessage(
    exception: Throwable,
    fallback: String = "Cloud sync error. Please try again."
): String {
    val causes = generateSequence(exception) { it.cause }
    val firestoreError = causes.firstOrNull { it is FirebaseFirestoreException } as? FirebaseFirestoreException
    if (firestoreError != null) {
        return when (firestoreError.code) {
            FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                "Access denied by cloud security rules. Sign in with an authorized account and retry."
            FirebaseFirestoreException.Code.UNAUTHENTICATED ->
                "Your session expired. Sign in with Google again to continue."
            FirebaseFirestoreException.Code.UNAVAILABLE,
            FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ->
                "Cloud database temporarily unreachable. Check your internet connection and retry."
            FirebaseFirestoreException.Code.FAILED_PRECONDITION ->
                "Cloud index or precondition not ready. Please retry in a moment."
            FirebaseFirestoreException.Code.NOT_FOUND ->
                "Requested cloud record was not found."
            else -> firestoreError.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
        }
    }
    return exception.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
}
