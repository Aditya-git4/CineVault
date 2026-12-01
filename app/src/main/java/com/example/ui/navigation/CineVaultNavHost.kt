package com.example.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.R
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.ui.screens.AdminScreen
import com.example.ui.screens.DetailScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.PlayerScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.screens.ServerScreen
import com.example.ui.viewmodel.AdminViewModel
import com.example.ui.viewmodel.CineVaultViewModel
import com.example.ui.viewmodel.PlayerViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.Serializable

@Serializable
data object HomeRoute

@Serializable
data object SearchRoute

@Serializable
data object LibraryRoute

@Serializable
data object ServerRoute

@Serializable
data object AdminRoute

@Serializable
data class DetailRoute(val subjectId: String)

@Serializable
data class PlayerRoute(
    val canonicalMediaId: String,
    val movieboxSubjectId: String,
    val title: String,
    val posterUrl: String,
    val backdropUrl: String,
    val mediaType: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val episodeTitle: String,
    val totalEpisodesInSeason: Int,
    val resumePositionMs: Long
)

private data class TopLevelDestination(
    val route: Any,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private fun buildTopLevelDestinations(isOwner: Boolean): List<TopLevelDestination> = buildList {
    add(TopLevelDestination(HomeRoute, R.string.nav_home, Icons.Filled.Home, Icons.Outlined.Home, "nav_home"))
    add(TopLevelDestination(SearchRoute, R.string.nav_search, Icons.Filled.Search, Icons.Outlined.Search, "nav_search"))
    add(TopLevelDestination(LibraryRoute, R.string.nav_library, Icons.Filled.Bookmarks, Icons.Outlined.Bookmarks, "nav_library"))
    add(TopLevelDestination(ServerRoute, R.string.nav_server, Icons.Filled.Dns, Icons.Outlined.Dns, "nav_server"))
    if (isOwner) {
        add(TopLevelDestination(AdminRoute, R.string.nav_admin, Icons.Filled.AdminPanelSettings, Icons.Outlined.AdminPanelSettings, "nav_admin"))
    }
}

@Composable
fun CineVaultAppShell(
    isAuthenticated: Boolean,
    userEmail: String,
    userName: String,
    isOwner: Boolean,
    cineVaultViewModel: CineVaultViewModel,
    playerViewModel: PlayerViewModel,
    adminViewModel: AdminViewModel?,
    onTriggerGoogleSignIn: (
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        onCancelled: () -> Unit
    ) -> Unit,
    onOpenAuthScreen: () -> Unit,
    onSignOutClick: () -> Unit
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val canAccessAdmin = isAuthenticated && isOwner && adminViewModel != null
    val topDestinations = remember(canAccessAdmin) { buildTopLevelDestinations(canAccessAdmin) }

    var guestPromptReason by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cineVaultViewModel) {
        cineVaultViewModel.snackbarMessages.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(cineVaultViewModel) {
        cineVaultViewModel.authPromptRequests.collectLatest { reason ->
            if (!isAuthenticated) {
                guestPromptReason = reason
            }
        }
    }

    LaunchedEffect(adminViewModel) {
        adminViewModel?.adminNotices?.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val isTopLevel = currentDestination?.let { dest ->
        dest.hasRoute<HomeRoute>() ||
            dest.hasRoute<SearchRoute>() ||
            dest.hasRoute<LibraryRoute>() ||
            dest.hasRoute<ServerRoute>() ||
            dest.hasRoute<AdminRoute>()
    } ?: true

    val navigateToTopLevel: (Any) -> Unit = { route ->
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val openDetail: (MediaItem) -> Unit = { item ->
        cineVaultViewModel.cacheMediaItem(item)
        navController.navigate(DetailRoute(subjectId = item.subjectId))
    }

    val openPlayer: (MediaItem, String, Int, Int, String, Int, Long) -> Unit =
        { item, movieboxIdHint, season, episode, epTitle, totalEps, resumeMs ->
            cineVaultViewModel.cacheMediaItem(item)
            val resolvedMbHint = movieboxIdHint
                .ifBlank { item.externalIds.movieboxId }
                .ifBlank { cineVaultViewModel.playbackRepository.getCachedMovieBoxId(item.subjectId).orEmpty() }
            navController.navigate(
                PlayerRoute(
                    canonicalMediaId = item.subjectId,
                    movieboxSubjectId = resolvedMbHint,
                    title = item.title,
                    posterUrl = item.posterUrl,
                    backdropUrl = item.backdropUrl,
                    mediaType = item.mediaType.wireValue,
                    seasonNumber = season,
                    episodeNumber = episode,
                    episodeTitle = epTitle,
                    totalEpisodesInSeason = totalEps,
                    resumePositionMs = resumeMs
                )
            )
        }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val useNavRail = maxWidth >= 600.dp

        Scaffold(
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (isTopLevel && !useNavRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        topDestinations.forEach { dest ->
                            val selected = isDestinationSelected(dest.route, currentDestination)
                            val label = stringResource(dest.labelRes)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTopLevel(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.onBackground,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isTopLevel && useNavRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.statusBarsPadding()
                    ) {
                        topDestinations.forEach { dest ->
                            val selected = isDestinationSelected(dest.route, currentDestination)
                            val label = stringResource(dest.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTopLevel(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.onBackground,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                ),
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    NavHost(
                        navController = navController,
                        startDestination = HomeRoute,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable<HomeRoute> {
                            HomeScreen(
                                viewModel = cineVaultViewModel,
                                isAuthenticated = isAuthenticated,
                                onOpenDetail = openDetail,
                                onQuickPlay = { item, se, ep, resumeMs ->
                                    openPlayer(item, "", se, ep, "", 0, resumeMs)
                                },
                                onOpenServerSetup = { navigateToTopLevel(ServerRoute) },
                                onRequireSignIn = { reason -> guestPromptReason = reason }
                            )
                        }

                        composable<SearchRoute> {
                            SearchScreen(
                                viewModel = cineVaultViewModel,
                                onOpenDetail = openDetail,
                                onOpenServerSetup = { navigateToTopLevel(ServerRoute) }
                            )
                        }

                        composable<LibraryRoute> {
                            LibraryScreen(
                                viewModel = cineVaultViewModel,
                                isAuthenticated = isAuthenticated,
                                onOpenDetail = openDetail,
                                onResumePlay = { entry ->
                                    openPlayer(
                                        entry.toMediaItem(),
                                        "",
                                        entry.seasonNumber,
                                        entry.episodeNumber,
                                        entry.episodeTitle,
                                        0,
                                        if (entry.completed) 0L else entry.positionMs
                                    )
                                },
                                onPlayPersonalMedia = { pm ->
                                    openPlayer(pm.toMediaItem(), "", 0, 0, "", 0, 0L)
                                },
                                onTriggerGoogleSignIn = onTriggerGoogleSignIn,
                                onBrowseCatalogue = { navigateToTopLevel(HomeRoute) }
                            )
                        }

                        composable<ServerRoute> {
                            ServerScreen(
                                isAuthenticated = isAuthenticated,
                                userEmail = userEmail,
                                userName = userName,
                                viewModel = cineVaultViewModel,
                                onSignInClick = {
                                    guestPromptReason = "sync your watchlist, favourites, ratings, and watch history across devices"
                                },
                                onOpenAuthScreen = onOpenAuthScreen,
                                onSignOutClick = onSignOutClick,
                                onTestMedia3Player = {
                                    navController.navigate(
                                        PlayerRoute(
                                            canonicalMediaId = PlayerViewModel.DIAGNOSTIC_SAMPLE_MEDIA_ID,
                                            movieboxSubjectId = "",
                                            title = "Media3 HLS Diagnostic Test (Big Buck Bunny)",
                                            posterUrl = "",
                                            backdropUrl = "",
                                            mediaType = MediaType.MOVIE.wireValue,
                                            seasonNumber = 0,
                                            episodeNumber = 0,
                                            episodeTitle = "",
                                            totalEpisodesInSeason = 0,
                                            resumePositionMs = 0L
                                        )
                                    )
                                }
                            )
                        }

                        if (canAccessAdmin && adminViewModel != null) {
                            composable<AdminRoute> {
                                AdminScreen(
                                    adminViewModel = adminViewModel,
                                    cineVaultViewModel = cineVaultViewModel
                                )
                            }
                        }

                        composable<DetailRoute> { entry ->
                            val route = entry.toRoute<DetailRoute>()
                            DetailScreen(
                                subjectId = route.subjectId,
                                viewModel = cineVaultViewModel,
                                isAuthenticated = isAuthenticated,
                                onBack = { navController.popBackStack() },
                                onOpenDetail = openDetail,
                                onPlay = openPlayer,
                                onOpenServerSetup = { navigateToTopLevel(ServerRoute) },
                                onRequireSignIn = { reason -> guestPromptReason = reason }
                            )
                        }

                        composable<PlayerRoute> { entry ->
                            val route = entry.toRoute<PlayerRoute>()
                            val seasonEpisodes = remember(route.canonicalMediaId, route.seasonNumber) {
                                cineVaultViewModel.getEpisodesForPlayer(route.canonicalMediaId, route.seasonNumber)
                            }
                            val cachedItem = remember(route.canonicalMediaId) {
                                cineVaultViewModel.getCachedMediaItem(route.canonicalMediaId)
                            }
                            PlayerScreen(
                                canonicalMediaId = route.canonicalMediaId,
                                movieboxSubjectId = route.movieboxSubjectId,
                                title = route.title,
                                posterUrl = route.posterUrl,
                                backdropUrl = route.backdropUrl,
                                mediaType = MediaType.fromRaw(route.mediaType),
                                seasonNumber = route.seasonNumber,
                                episodeNumber = route.episodeNumber,
                                episodeTitle = route.episodeTitle,
                                totalEpisodesInSeason = route.totalEpisodesInSeason,
                                resumePositionMs = route.resumePositionMs,
                                seasonEpisodes = seasonEpisodes,
                                okHttpClient = cineVaultViewModel.apiClient.okHttpClient,
                                viewModel = playerViewModel,
                                externalIds = cachedItem?.externalIds ?: com.example.data.model.ExternalIdSet(),
                                originalTitle = cachedItem?.originalTitle.orEmpty(),
                                releaseYear = cachedItem?.releaseYear.orEmpty(),
                                alternateTitles = cachedItem?.alternateTitles.orEmpty(),
                                onExit = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }

        val activePrompt = guestPromptReason
        if (activePrompt != null && !isAuthenticated) {
            GuestSignInDialog(
                featureReason = activePrompt,
                onDismiss = { guestPromptReason = null },
                onTriggerGoogleSignIn = onTriggerGoogleSignIn
            )
        }
    }
}

@Composable
private fun GuestSignInDialog(
    featureReason: String,
    onDismiss: () -> Unit,
    onTriggerGoogleSignIn: (
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        onCancelled: () -> Unit
    ) -> Unit
) {
    var isSigningIn by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!isSigningIn) onDismiss() },
        icon = {
            Icon(
                imageVector = Icons.Filled.CloudSync,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
        },
        title = {
            Text(
                text = stringResource(R.string.guest_sign_in_dialog_title),
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Sign in with Google to $featureReason. Your cloud watchlist, favourites, personal ratings, watch history, and personalized recommendations sync automatically across devices.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (errorMessage != null) {
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    isSigningIn = true
                    errorMessage = null
                    onTriggerGoogleSignIn(
                        {
                            isSigningIn = false
                            onDismiss()
                        },
                        { err ->
                            isSigningIn = false
                            errorMessage = err
                        },
                        {
                            isSigningIn = false
                        }
                    )
                },
                enabled = !isSigningIn,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("guest_dialog_sign_in_button")
            ) {
                if (isSigningIn) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Signing in…")
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Login,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.auth_google_button))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSigningIn,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("guest_dialog_dismiss_button")
            ) {
                Text(stringResource(R.string.guest_keep_browsing))
            }
        }
    )
}

private fun isDestinationSelected(
    route: Any,
    currentDestination: androidx.navigation.NavDestination?
): Boolean = when (route) {
    HomeRoute -> currentDestination?.hasRoute<HomeRoute>() == true
    SearchRoute -> currentDestination?.hasRoute<SearchRoute>() == true
    LibraryRoute -> currentDestination?.hasRoute<LibraryRoute>() == true
    ServerRoute -> currentDestination?.hasRoute<ServerRoute>() == true
    AdminRoute -> currentDestination?.hasRoute<AdminRoute>() == true
    else -> false
}
