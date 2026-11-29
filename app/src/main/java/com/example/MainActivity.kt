package com.example

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.data.model.ServerConfig
import com.example.data.playback.MovieBoxPlaybackProvider
import com.example.data.playback.PlaybackRepository
import com.example.data.provider.AniListProviderAdapter
import com.example.data.provider.BackendCatalogueClient
import com.example.data.provider.MovieBoxProviderAdapter
import com.example.data.provider.TmdbProviderAdapter
import com.example.data.remote.MovieBoxApiClient
import com.example.data.repository.CatalogueRepository
import com.example.data.repository.LibraryRepository
import com.example.data.repository.ServerConfigRepository
import com.example.data.sync.CatalogueSyncCoordinator
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.authStateFlow
import com.example.ui.auth.onGoogleSignInClicked
import com.example.ui.auth.performGoogleSignOut
import com.example.ui.navigation.CineVaultAppShell
import com.example.ui.theme.CineVaultTheme
import com.example.ui.viewmodel.AdminViewModel
import com.example.ui.viewmodel.CineVaultViewModel
import com.example.ui.viewmodel.PlayerViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import java.util.concurrent.atomic.AtomicReference

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent {
            CineVaultTheme {
                CineVaultRoot()
            }
        }
    }
}

@Composable
private fun CineVaultRoot() {
    val auth = remember { Firebase.auth }
    val currentUser by auth.authStateFlow()
        .collectAsStateWithLifecycle(initialValue = auth.currentUser)

    var guestModeActive by rememberSaveable { mutableStateOf(false) }
    var allowAutoSignIn by rememberSaveable { mutableStateOf(true) }

    // Clear guest flag automatically whenever a real Firebase user signs in
    LaunchedEffect(currentUser?.uid) {
        if (currentUser != null) {
            guestModeActive = false
        }
    }

    val user = currentUser
    if (user == null && !guestModeActive) {
        AuthScreen(
            onAuthSuccess = { guestModeActive = false },
            onContinueAsGuest = { guestModeActive = true },
            allowAutoSignIn = allowAutoSignIn
        )
    } else {
        key(user?.uid ?: "guest") {
            CineVaultSessionShell(
                user = user,
                onSignOutComplete = {
                    guestModeActive = false
                    allowAutoSignIn = false
                },
                onOpenAuthScreen = {
                    guestModeActive = false
                    allowAutoSignIn = false
                }
            )
        }
    }
}

@Composable
private fun CineVaultSessionShell(
    user: FirebaseUser?,
    onSignOutComplete: () -> Unit,
    onOpenAuthScreen: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val sharedApiClient = remember { MovieBoxApiClient() }
    val isAuthenticated = user != null
    val sessionKey = user?.uid ?: "guest"
    val isOwner = remember(user?.email, isAuthenticated) {
        isAuthenticated && AdminViewModel.isOwnerAccount(user?.email)
    }
    val latestServerConfigRef = remember { AtomicReference(ServerConfig()) }
    val sharedBackendCatalogueClient = remember { BackendCatalogueClient(sharedApiClient.okHttpClient) }

    val sharedPlaybackRepo = remember(sessionKey) {
        val databaseId = context.applicationContext.getString(R.string.firestore_database_id)
        val db = FirebaseFirestore.getInstance(databaseId)
        PlaybackRepository(
            playbackProvider = MovieBoxPlaybackProvider(sharedApiClient.okHttpClient),
            serverConfigRepository = ServerConfigRepository(context.applicationContext),
            db = db,
            backendCatalogueClient = sharedBackendCatalogueClient
        )
    }

    val sharedCatalogueRepo = remember(sessionKey) {
        val databaseId = context.applicationContext.getString(R.string.firestore_database_id)
        val db = FirebaseFirestore.getInstance(databaseId)
        CatalogueRepository(
            db = db,
            aniListProvider = AniListProviderAdapter(sharedApiClient.okHttpClient),
            tmdbProvider = TmdbProviderAdapter(sharedApiClient.okHttpClient),
            movieBoxProvider = MovieBoxProviderAdapter(
                apiClient = sharedApiClient,
                serverConfigProvider = { latestServerConfigRef.get() }
            ),
            backendCatalogueClient = sharedBackendCatalogueClient,
            serverConfigProvider = { latestServerConfigRef.get() }
        )
    }

    val cineVaultViewModel: CineVaultViewModel = viewModel(
        key = "cinevault_$sessionKey",
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                CineVaultViewModel(
                    currentUserId = user?.uid,
                    libraryRepository = LibraryRepository(db),
                    serverConfigRepository = ServerConfigRepository(app),
                    catalogueRepository = sharedCatalogueRepo,
                    apiClient = sharedApiClient,
                    playbackRepository = sharedPlaybackRepo
                )
            }
        }
    )

    val currentConfig by cineVaultViewModel.serverConfig.collectAsStateWithLifecycle()
    latestServerConfigRef.set(currentConfig)

    val playerViewModel: PlayerViewModel = viewModel(
        key = "player_$sessionKey",
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                PlayerViewModel(
                    currentUserId = user?.uid,
                    libraryRepository = LibraryRepository(db),
                    serverConfigRepository = ServerConfigRepository(app),
                    playbackRepository = sharedPlaybackRepo
                )
            }
        }
    )

    val adminViewModel: AdminViewModel? = if (isAuthenticated && isOwner) {
        viewModel(
            key = "admin_$sessionKey",
            factory = viewModelFactory {
                initializer {
                    val app = checkNotNull(this[APPLICATION_KEY]) {
                        "APPLICATION_KEY missing from CreationExtras"
                    }
                    val databaseId = app.getString(R.string.firestore_database_id)
                    val db = FirebaseFirestore.getInstance(databaseId)
                    AdminViewModel(
                        catalogueRepository = sharedCatalogueRepo,
                        syncCoordinator = CatalogueSyncCoordinator(
                            db = db,
                            catalogueRepository = sharedCatalogueRepo,
                            okHttpClient = sharedApiClient.okHttpClient
                        )
                    )
                }
            }
        )
    } else {
        null
    }

    CineVaultAppShell(
        isAuthenticated = isAuthenticated,
        userEmail = user?.email.orEmpty(),
        userName = user?.displayName.orEmpty(),
        isOwner = isOwner,
        cineVaultViewModel = cineVaultViewModel,
        playerViewModel = playerViewModel,
        adminViewModel = adminViewModel,
        onTriggerGoogleSignIn = { onSuccess, onError, onCancelled ->
            onGoogleSignInClicked(
                context = context,
                credentialManager = credentialManager,
                scope = scope,
                onAuthSuccess = onSuccess,
                onAuthError = onError,
                onAuthCancelled = onCancelled
            )
        },
        onOpenAuthScreen = onOpenAuthScreen,
        onSignOutClick = {
            performGoogleSignOut(
                credentialManager = credentialManager,
                scope = scope,
                onSignOutComplete = onSignOutComplete
            )
        }
    )
}
