package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.model.FavoriteEntry
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.UserReviewEntry
import com.example.data.model.WatchProgressEntry
import com.example.data.model.WatchlistEntry
import com.example.ui.components.CinemaImage
import com.example.ui.components.MediaTypePill
import com.example.ui.components.RatingBadge
import com.example.ui.viewmodel.CineVaultViewModel
import com.example.ui.viewmodel.UiState

@Composable
fun LibraryScreen(
    viewModel: CineVaultViewModel,
    isAuthenticated: Boolean,
    onOpenDetail: (MediaItem) -> Unit,
    onResumePlay: (WatchProgressEntry) -> Unit,
    onTriggerGoogleSignIn: (
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        onCancelled: () -> Unit
    ) -> Unit,
    onBrowseCatalogue: () -> Unit
) {
    if (!isAuthenticated) {
        GuestLibraryLanding(
            onTriggerGoogleSignIn = onTriggerGoogleSignIn,
            onBrowseCatalogue = onBrowseCatalogue
        )
        return
    }

    val watchlistState by viewModel.watchlistState.collectAsStateWithLifecycle()
    val favoritesState by viewModel.favoritesState.collectAsStateWithLifecycle()
    val reviewsState by viewModel.reviewsState.collectAsStateWithLifecycle()
    val progressState by viewModel.watchProgressState.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val tabs = listOf(
        stringResource(R.string.library_tab_watchlist),
        stringResource(R.string.library_tab_favorites),
        stringResource(R.string.library_tab_ratings),
        stringResource(R.string.library_tab_history)
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.nav_library),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudDone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "Cloud Synced",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tabs.size) { idx ->
                FilterChip(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    label = { Text(tabs[idx]) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    modifier = Modifier.testTag("library_tab_$idx")
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        when (selectedTab) {
            0 -> WatchlistTabContent(
                state = watchlistState,
                onOpenDetail = onOpenDetail,
                onRemove = { viewModel.removeFromWatchlist(it.id, it.title) }
            )
            1 -> FavoritesTabContent(
                state = favoritesState,
                onOpenDetail = onOpenDetail,
                onRemove = { viewModel.removeFavorite(it.id, it.title) }
            )
            2 -> RatingsTabContent(
                state = reviewsState,
                onOpenDetail = onOpenDetail,
                onRemove = { viewModel.deleteUserReview(it.id, it.title) }
            )
            else -> HistoryTabContent(
                state = progressState,
                onOpenDetail = onOpenDetail,
                onResumePlay = onResumePlay,
                onRemove = { viewModel.removeWatchProgress(it.id, it.title) }
            )
        }
    }
}

@Composable
private fun WatchlistTabContent(
    state: UiState<List<WatchlistEntry>>,
    onOpenDetail: (MediaItem) -> Unit,
    onRemove: (WatchlistEntry) -> Unit
) {
    when (state) {
        UiState.Loading -> LoadingBox()
        is UiState.Error -> EmptyLibraryNotice(Icons.Filled.BookmarkBorder, "Watchlist Sync Error", state.message)
        is UiState.Success -> {
            if (state.data.isEmpty()) {
                EmptyLibraryNotice(
                    Icons.Filled.BookmarkBorder,
                    "Your Watchlist Is Empty",
                    "Tap Watchlist on any movie, series, or anime to save it across devices."
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
                    items(state.data, key = { it.id }) { entry ->
                        CompactLibraryRow(
                            title = entry.title,
                            posterUrl = entry.posterUrl.ifBlank { entry.backdropUrl },
                            mediaType = MediaType.fromRaw(entry.mediaType),
                            subtitle = entry.releaseYear,
                            rating = entry.rating,
                            testTag = "watchlist_item_${entry.id}",
                            onClick = { onOpenDetail(entry.toMediaItem()) },
                            onDelete = { onRemove(entry) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoritesTabContent(
    state: UiState<List<FavoriteEntry>>,
    onOpenDetail: (MediaItem) -> Unit,
    onRemove: (FavoriteEntry) -> Unit
) {
    when (state) {
        UiState.Loading -> LoadingBox()
        is UiState.Error -> EmptyLibraryNotice(Icons.Filled.FavoriteBorder, "Favourites Sync Error", state.message)
        is UiState.Success -> {
            if (state.data.isEmpty()) {
                EmptyLibraryNotice(
                    Icons.Filled.FavoriteBorder,
                    "No Favourites Yet",
                    "Mark your all-time favourite titles on any detail page."
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
                    items(state.data, key = { it.id }) { entry ->
                        CompactLibraryRow(
                            title = entry.title,
                            posterUrl = entry.posterUrl.ifBlank { entry.backdropUrl },
                            mediaType = MediaType.fromRaw(entry.mediaType),
                            subtitle = entry.releaseYear,
                            rating = entry.rating,
                            testTag = "favorite_item_${entry.id}",
                            onClick = { onOpenDetail(entry.toMediaItem()) },
                            onDelete = { onRemove(entry) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RatingsTabContent(
    state: UiState<List<UserReviewEntry>>,
    onOpenDetail: (MediaItem) -> Unit,
    onRemove: (UserReviewEntry) -> Unit
) {
    when (state) {
        UiState.Loading -> LoadingBox()
        is UiState.Error -> EmptyLibraryNotice(Icons.Filled.StarBorder, "Ratings Sync Error", state.message)
        is UiState.Success -> {
            if (state.data.isEmpty()) {
                EmptyLibraryNotice(
                    Icons.Filled.StarBorder,
                    "No Personal Ratings Yet",
                    "Score titles from 1 to 10 and save personal notes on any detail screen."
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
                    items(state.data, key = { it.id }) { entry ->
                        CompactLibraryRow(
                            title = entry.title,
                            posterUrl = entry.posterUrl,
                            mediaType = MediaType.fromRaw(entry.mediaType),
                            subtitle = entry.note.ifBlank { "Personal rating saved" },
                            rating = entry.personalRating,
                            testTag = "rating_item_${entry.id}",
                            onClick = { onOpenDetail(entry.toMediaItem()) },
                            onDelete = { onRemove(entry) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactLibraryRow(
    title: String,
    posterUrl: String,
    mediaType: MediaType,
    subtitle: String,
    rating: Double,
    testTag: String,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(62.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp))
            ) {
                CinemaImage(url = posterUrl, contentDescription = title, modifier = Modifier.fillMaxSize())
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MediaTypePill(mediaType = mediaType)
                    if (rating > 0.0) RatingBadge(rating = rating)
                }
                if (subtitle.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Remove $title",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun HistoryTabContent(
    state: UiState<List<WatchProgressEntry>>,
    onOpenDetail: (MediaItem) -> Unit,
    onResumePlay: (WatchProgressEntry) -> Unit,
    onRemove: (WatchProgressEntry) -> Unit
) {
    when (state) {
        UiState.Loading -> LoadingBox()
        is UiState.Error -> EmptyLibraryNotice(Icons.Filled.History, "History Sync Error", state.message)
        is UiState.Success -> {
            if (state.data.isEmpty()) {
                EmptyLibraryNotice(
                    Icons.Filled.History,
                    "No Watch History Yet",
                    "Start watching a movie or episode and your resume timestamp will appear here."
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
                    items(state.data, key = { it.id }) { entry ->
                        val subLabel = buildString {
                            if ((entry.mediaType == MediaType.SERIES.wireValue || entry.mediaType == MediaType.ANIME.wireValue) && entry.seasonNumber > 0) {
                                append("S${entry.seasonNumber} · E${entry.episodeNumber}")
                                if (entry.episodeTitle.isNotBlank()) append(" — ${entry.episodeTitle}")
                            } else {
                                append(MediaType.fromRaw(entry.mediaType).label)
                            }
                        }
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                                .clip(MaterialTheme.shapes.medium)
                                .clickable { onOpenDetail(entry.toMediaItem()) }
                                .testTag("history_item_${entry.id}")
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(104.dp)
                                            .aspectRatio(16f / 9f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { onResumePlay(entry) }
                                    ) {
                                        CinemaImage(
                                            url = entry.backdropUrl.ifBlank { entry.posterUrl },
                                            contentDescription = entry.title,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        Icon(
                                            imageVector = Icons.Filled.PlayArrow,
                                            contentDescription = "Resume",
                                            tint = MaterialTheme.colorScheme.onPrimary,
                                            modifier = Modifier
                                                .size(28.dp)
                                                .align(Alignment.Center)
                                        )
                                    }

                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = entry.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (entry.completed) {
                                                Icon(
                                                    imageVector = Icons.Filled.CheckCircle,
                                                    contentDescription = "Completed",
                                                    tint = MaterialTheme.colorScheme.tertiary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(3.dp))
                                        Text(
                                            text = subLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = if (entry.completed) "Finished" else "${entry.remainingMinutes} min remaining",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }

                                    IconButton(
                                        onClick = { onRemove(entry) },
                                        modifier = Modifier.testTag("remove_history_${entry.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.DeleteOutline,
                                            contentDescription = "Remove from history",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                LinearProgressIndicator(
                                    progress = { entry.progressFraction.coerceAtLeast(0.02f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp),
                                    color = MaterialTheme.colorScheme.primary,
                                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadingBox() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun GuestLibraryLanding(
    onTriggerGoogleSignIn: (
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
        onCancelled: () -> Unit
    ) -> Unit,
    onBrowseCatalogue: () -> Unit
) {
    var isSigningIn by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.nav_library),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Text(
                    text = stringResource(R.string.guest_mode_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudSync,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Text(
                    text = stringResource(R.string.library_guest_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Text(
                    text = stringResource(R.string.library_guest_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuestVaultPerkRow(Icons.Filled.BookmarkBorder, "Cloud Watchlist across all your devices")
                    GuestVaultPerkRow(Icons.Filled.FavoriteBorder, "Personal Favourites collection")
                    GuestVaultPerkRow(Icons.Filled.StarBorder, "1–10 Personal Ratings & private notes")
                    GuestVaultPerkRow(Icons.Filled.History, "Watch History & resume timestamps")
                    GuestVaultPerkRow(Icons.Filled.AutoAwesome, "Personalized Recommendations tailored to your taste")
                }

                if (errorMessage != null) {
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Button(
                    onClick = {
                        isSigningIn = true
                        errorMessage = null
                        onTriggerGoogleSignIn(
                            { isSigningIn = false },
                            { err ->
                                isSigningIn = false
                                errorMessage = err
                            },
                            { isSigningIn = false }
                        )
                    },
                    enabled = !isSigningIn,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("library_google_sign_in_button")
                ) {
                    if (isSigningIn) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Signing in…")
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Login,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.auth_google_button),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                OutlinedButton(
                    onClick = onBrowseCatalogue,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("library_browse_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Explore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.library_browse_catalogue))
                }
            }
        }
    }
}

@Composable
private fun GuestVaultPerkRow(
    icon: ImageVector,
    label: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun EmptyLibraryNotice(
    icon: ImageVector,
    title: String,
    message: String
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(28.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                modifier = Modifier.size(52.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
