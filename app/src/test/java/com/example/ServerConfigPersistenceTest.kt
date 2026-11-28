package com.example

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.example.data.model.EndpointPaths
import com.example.data.model.StreamRoutingMode
import com.example.data.repository.ServerConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ServerConfigPersistenceTest {

    @Test
    fun saveServerSettings_persistsWorkerUrlToDiskAndReloadsAfterSimulatedRestart() = runBlocking {
        val tempDir = Files.createTempDirectory("cinevault_datastore_test").toFile()
        val prefsFile = File(tempDir, "cinevault_server_prefs.preferences_pb")

        try {
            // Session 1: Save backend URL & server settings to real DataStore file
            val session1Scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val session1Store = PreferenceDataStoreFactory.create(
                scope = session1Scope,
                produceFile = { prefsFile }
            )
            val session1Repo = ServerConfigRepository(session1Store)
            session1Repo.saveServerSettings(
                baseUrl = "https://moviebox.example.com/",
                authToken = "test-bearer-token",
                routingMode = StreamRoutingMode.PROXY_MEDIA,
                endpoints = EndpointPaths(),
                workerBaseUrl = "https://cinevault-api.example.com/",
                secondaryWorkerBaseUrl = "https://backup-api.example.com/"
            )
            // Confirm file was actually written to disk, then tear down Session 1 scope (simulate process exit)
            assertTrue("DataStore preferences file must exist on disk", prefsFile.exists())
            session1Scope.cancel()

            // Session 2: Create a brand-new DataStore & repository over the same file (simulate app restart)
            val session2Scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val session2Store = PreferenceDataStoreFactory.create(
                    scope = session2Scope,
                    produceFile = { prefsFile }
                )
                val restartedRepo = ServerConfigRepository(session2Store)
                val reloaded = restartedRepo.configFlow.first()

                assertTrue(reloaded.isWorkerConfigured)
                assertTrue(reloaded.isSecondaryWorkerConfigured)
                assertEquals("https://cinevault-api.example.com", reloaded.normalizedWorkerBaseUrl)
                assertEquals("https://backup-api.example.com", reloaded.normalizedSecondaryWorkerBaseUrl)
                assertEquals(
                    listOf("https://cinevault-api.example.com", "https://backup-api.example.com"),
                    reloaded.workerCandidateUrls
                )
                assertEquals("https://moviebox.example.com", reloaded.normalizedBaseUrl)
                assertEquals("test-bearer-token", reloaded.authToken)
                assertEquals(StreamRoutingMode.PROXY_MEDIA, reloaded.routingMode)
            } finally {
                session2Scope.cancel()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
