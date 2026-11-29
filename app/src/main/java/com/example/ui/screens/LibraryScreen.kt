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
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.example.data.model.PersonalMediaItem
import com.example.data.model.PersonalMediaLibrary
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
    onPlayPersonalMedia: (PersonalMediaItem) -> Unit = {},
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
    val personalMediaState by viewModel.personalMediaState.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 4) {
            viewModel.refreshPersonalMedia()
        }
    }

    val tabs = listOf(
        stringResource(R.string.library_tab_watchlist),
        stringResource(R.string.library_tab_favorites),
        stringResource(R.string.library_tab_ratings),
        stringResource(R.string.library_tab_history),
        stringResource(R.string.library_tab_personal)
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
            3 -> HistoryTabContent(
                state = progressState,
                onOpenDetail = onOpenDetail,
                onResumePlay = onResumePlay,
                onRemove = { viewModel.removeWatchProgress(it.id, it.title) }
            )
            else -> PersonalMediaTabContent(
                state = personalMediaState,
                onRefresh = { viewModel.refreshPersonalMedia() },
                onPlay = onPlayPersonalMedia,
                onAddStream = { title, type, streamUrl, subtitleUrl ->
                    viewModel.addPersonalMedia(
                        title = title,
                        mediaType = type,
                        streamUrl = streamUrl,
                        subtitleUrl = subtitleUrl
                    )
                },
                onDelete = { item -> viewModel.deletePersonalMedia(item.id, item.title) }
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
private fun PersonalMediaTabContent(
    state: UiState<PersonalMediaLibrary>,
    onRefresh: () -> Unit,
    onPlay: (PersonalMediaItem) -> Unit,
    onAddStream: (title: String, mediaType: MediaType, streamUrl: String, subtitleUrl: String) -> Unit,
    onDelete: (PersonalMediaItem) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { showAddDialog = true },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("library_add_personal_stream_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.personal_add_stream))
            }
            OutlinedButton(
                onClick = onRefresh,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("library_refresh_personal_button")
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = "Refresh personal media", modifier = Modifier.size(18.dp))
            }
        }

        when (state) {
            UiState.Loading -> LoadingBox()
            is UiState.Error -> EmptyLibraryNotice(
                Icons.Filled.VideoLibrary,
                "Personal Media Unavailable",
                state.message
            )
            is UiState.Success -> {
                val library = state.data
                if (library.jellyfinConfigured) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Jellyfin Personal Server connected — authorized streams ready for Media3 playback.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                if (library.items.isEmpty()) {
                    EmptyLibraryNotice(
                        Icons.Filled.VideoLibrary,
                        "No Personal Streams Yet",
                        "Tap Add Stream to register your own legal MP4, HLS (.m3u8), or DASH (.mpd) URLs, or connect a self-hosted Jellyfin server on your backend."
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(bottom = 28.dp)
                    ) {
                        items(library.items, key = { it.id }) { entry ->
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable { onPlay(entry) }
                                    .testTag("personal_item_${entry.id}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.PlayArrow,
                                            contentDescription = "Play ${entry.title}",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            MediaTypePill(mediaType = entry.mediaType)
                                            Text(
                                                text = if (entry.sourceKind == "JELLYFIN") "Jellyfin" else entry.format,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        if (entry.notes.isNotBlank()) {
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = entry.notes,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (entry.sourceKind == "USER_URL") {
                                        IconButton(
                                            onClick = { onDelete(entry) },
                                            modifier = Modifier.testTag("delete_personal_${entry.id}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.DeleteOutline,
                                                contentDescription = "Delete ${entry.title}",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddPersonalStreamDialog(
            onDismiss = { showAddDialog = false },
            onSave = { title, type, streamUrl, subtitleUrl ->
                onAddStream(title, type, streamUrl, subtitleUrl)
                showAddDialog = false
            }
        )
    }
}

@Composable
private fun AddPersonalStreamDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, mediaType: MediaType, streamUrl: String, subtitleUrl: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var streamUrl by remember { mutableStateOf("") }
    var subtitleUrl by remember { mutableStateOf("") }
    var selectedType by remember { mutableStateOf(MediaType.MOVIE) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.personal_add_stream)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Register an authorized MP4, HLS (.m3u8), or DASH (.mpd) stream stored privately in your Firebase-authenticated account.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("personal_title_input")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(MediaType.MOVIE, MediaType.SERIES, MediaType.ANIME).forEach { type ->
                        FilterChip(
                            selected = selectedType == type,
                            onClick = { selectedType = type },
                            label = { Text(type.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = streamUrl,
                    onValueChange = { streamUrl = it },
                    label = { Text("Stream URL (https://…)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("personal_url_input")
                )
                OutlinedTextField(
                    value = subtitleUrl,
                    onValueChange = { subtitleUrl = it },
                    label = { Text("Subtitle URL (optional .vtt/.srt)") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("personal_subtitle_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(title, selectedType, streamUrl, subtitleUrl) },
                enabled = title.isNotBlank() && streamUrl.isNotBlank(),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("personal_save_button")
            ) {
                Text("Save Stream")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.height(48.dp)) {
                Text("Cancel")
            }
        }
    )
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
