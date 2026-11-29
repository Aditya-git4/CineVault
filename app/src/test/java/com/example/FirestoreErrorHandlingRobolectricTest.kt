package com.example

import com.example.data.remote.OperationType
import com.example.data.remote.formatFirestoreUserMessage
import com.example.data.remote.handleFirestoreError
import com.google.firebase.firestore.FirebaseFirestoreException
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FirestoreErrorHandlingRobolectricTest {

    @Test
    fun firestoreErrorHandler_mapsPermissionDeniedUnauthenticatedAndUnavailableCleanly() {
        val permDenied = FirebaseFirestoreException("Denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
        val unauth = FirebaseFirestoreException("Expired", FirebaseFirestoreException.Code.UNAUTHENTICATED)
        val unavailable = FirebaseFirestoreException("Offline", FirebaseFirestoreException.Code.UNAVAILABLE)

        assertTrue(formatFirestoreUserMessage(permDenied).contains("security rules", ignoreCase = true))
        assertTrue(formatFirestoreUserMessage(unauth).contains("Sign in", ignoreCase = true))
        assertTrue(formatFirestoreUserMessage(unavailable).contains("unreachable", ignoreCase = true))

        val loggedJson = handleFirestoreError(permDenied, OperationType.GET, "users/u1/watchlist")
        assertTrue(loggedJson.contains("users/u1/watchlist"))
        assertTrue(loggedJson.contains("Denied"))
    }
}
