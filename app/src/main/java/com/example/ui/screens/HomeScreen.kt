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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.model.CatalogueCategory
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.ProviderCapability
import com.example.data.model.WatchProgressEntry
import com.example.ui.components.CinemaImage
import com.example.ui.components.ContinueWatchingCard
import com.example.ui.components.MediaTypePill
import com.example.ui.components.PosterCard
import com.example.ui.components.RatingBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.ServerSetupPromptCard
import com.example.ui.components.ShimmerPosterRow
import com.example.ui.components.SourceBadgeChip
import com.example.ui.viewmodel.CineVaultViewModel
import com.example.ui.viewmodel.HomeContentState
import com.example.ui.viewmodel.UiState

@Composable
fun HomeScreen(
    viewModel: CineVaultViewModel,
    isAuthenticated: Boolean,
    onOpenDetail: (MediaItem) -> Unit,
    onQuickPlay: (MediaItem, Int, Int, Long) -> Unit,
    onOpenServerSetup: () -> Unit,
    onRequireSignIn: (String) -> Unit
) {
    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    val selectedCategory by viewModel.selectedCategory.collectAsStateWithLifecycle()
    val serverConfig by viewModel.serverConfig.collectAsStateWithLifecycle()
    val capabilities by viewModel.providerCapabilities.collectAsStateWithLifecycle()
    val progressState by viewModel.watchProgressState.collectAsStateWithLifecycle()
    val watchlistState by viewModel.watchlistState.collectAsStateWithLifecycle()
    val recommendedItems by viewModel.recommendedForYou.collectAsStateWithLifecycle()

    val continueItems = if (isAuthenticated) {
        (progressState as? UiState.Success)?.data
            ?.filter { !it.completed && it.positionMs > 0L }
            .orEmpty()
    } else {
        emptyList()
    }
    val savedIds = if (isAuthenticated) {
        (watchlistState as? UiState.Success)?.data
            ?.map { it.subjectId }
            ?.toSet()
            .orEmpty()
    } else {
        emptySet()
    }

    val activeProvidersCount = capabilities.count { it.configured }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        when (val state = homeState) {
            is HomeContentState.Loaded -> {
                val hero = state.feed.hero
                if (hero != null) {
                    item(key = "hero_banner") {
                        HeroBanner(
                            item = hero,
                            isAuthenticated = isAuthenticated,
                            isInWatchlist = savedIds.contains(FirestoreIdUtils.sanitizeId(hero.subjectId, "media")),
                            canDirectStream = serverConfig.isConfigured && hero.externalIds.movieboxId.isNotBlank(),
                            providerSummary = "$activeProvidersCount/${capabilities.size.coerceAtLeast(3)} Sources",
                            onPlay = {
                                val se = if (hero.mediaType == MediaType.SERIES) 1 else 0
                                val ep = if (hero.mediaType == MediaType.SERIES) 1 else 0
                                onQuickPlay(hero, se, ep, 0L)
                            },
                            onToggleWatchlist = {
                                if (!isAuthenticated) {
                                    onRequireSignIn("save \"${hero.title}\" to your cloud Watchlist")
                                } else {
                                    viewModel.toggleWatchlist(hero)
                                }
                            },
                            onOpenDetail = { onOpenDetail(hero) },
                            onRefresh = { viewModel.refreshHomeFeed() },
                            onOpenServer = onOpenServerSetup,
                            onGuestSignInClick = {
                                onRequireSignIn("sync your watchlist, favourites, personal ratings, and watch history")
                            }
                        )
                    }
                } else {
                    item(key = "top_bar_empty_hero") {
                        CompactTopHeader(
                            isAuthenticated = isAuthenticated,
                            statusText = "$activeProvidersCount Sources",
                            onRefresh = { viewModel.refreshHomeFeed() },
                            onOpenServer = onOpenServerSetup,
                            onGuestSignInClick = {
                                onRequireSignIn("sync your watchlist, favourites, personal ratings, and watch history")
                            }
                        )
                    }
                }
            }

            else -> {
                item(key = "top_bar") {
                    CompactTopHeader(
                        isAuthenticated = isAuthenticated,
                        statusText = if (serverConfig.isConfigured) "Connected" else "$activeProvidersCount Sources",
                        onRefresh = { viewModel.refreshHomeFeed() },
                        onOpenServer = onOpenServerSetup,
                        onGuestSignInClick = {
                            onRequireSignIn("sync your watchlist, favourites, personal ratings, and watch history")
                        }
                    )
                }
            }
        }

        // Category Discovery Strip (Movies, TV, Anime, K/J/C-Drama, Bollywood, Documentary, Animation)
        item(key = "category_strip") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(CatalogueCategory.entries, key = { it.wireValue }) { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { viewModel.selectHomeCategory(cat) },
                        label = { Text(cat.label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                        ),
                        modifier = Modifier.testTag("home_cat_${cat.wireValue.lowercase()}")
                    )
                }
            }
        }

        // Provider Status Hint Banner only if TMDB is neither configured locally nor served via Cloud Backend
        val tmdbCap = capabilities.firstOrNull { it.provider.wireValue == "TMDB" }
        if (tmdbCap != null && !tmdbCap.configured &&
            !serverConfig.hasAnyCloudBackend &&
            selectedCategory != CatalogueCategory.ANIME
        ) {
            item(key = "provider_hint_banner") {
                ProviderStatusStrip(
                    capabilities = capabilities,
                    onOpenServer = onOpenServerSetup
                )
            }
        }

        // Continue Watching (available for authenticated users via Firebase cloud sync)
        if (isAuthenticated && continueItems.isNotEmpty()) {
            item(key = "continue_watching") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeader(
                        title = stringResource(R.string.section_continue_watching),
                        subtitle = "Synced across your devices"
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(continueItems, key = { it.id }) { entry: WatchProgressEntry ->
                            ContinueWatchingCard(
                                entry = entry,
                                onResumeClick = {
                                    onQuickPlay(
                                        entry.toMediaItem(),
                                        entry.seasonNumber,
                                        entry.episodeNumber,
                                        entry.positionMs
                                    )
                                },
                                onDetailClick = { onOpenDetail(entry.toMediaItem()) }
                            )
                        }
                    }
                }
            }
        }

        // Personalized Recommendations (authenticated users with watchlist/favourites/ratings/history)
        if (isAuthenticated && recommendedItems.isNotEmpty()) {
            item(key = "recommended_for_you") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeader(
                        title = stringResource(R.string.section_recommended_for_you),
                        subtitle = "Tailored to your watchlist, favourites & ratings",
                        trailing = { SourceBadgeChip(label = "For You") }
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(recommendedItems, key = { "rec_${it.subjectId}" }) { item ->
                            PosterCard(
                                item = item,
                                onClick = { onOpenDetail(item) }
                            )
                        }
                    }
                }
            }
        }

        when (val state = homeState) {
            HomeContentState.Unconfigured -> {
                item(key = "unconfigured_card") {
                    ServerSetupPromptCard(
                        title = stringResource(R.string.server_not_configured_title),
                        body = stringResource(R.string.server_not_configured_body),
                        onConfigureClick = onOpenServerSetup,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }

            HomeContentState.Loading -> {
                item(key = "loading_skeleton_1") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionHeader(title = "Loading ${selectedCategory.label}…")
                        ShimmerPosterRow()
                    }
                }
                item(key = "loading_skeleton_2") {
                    ShimmerPosterRow()
                }
            }

            is HomeContentState.Error -> {
                item(key = "home_error_card") {
                    ServerSetupPromptCard(
                        title = "Couldn't Load Catalogue",
                        body = state.message,
                        onConfigureClick = onOpenServerSetup,
                        onRetryClick = { viewModel.refreshHomeFeed() },
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }

            is HomeContentState.Loaded -> {
                if (state.feed.shelves.isEmpty()) {
                    item(key = "empty_feed_card") {
                        ServerSetupPromptCard(
                            title = "No ${selectedCategory.label} Titles Yet",
                            body = "Connect your CineVault Cloud Backend in the Server tab to browse live TMDB Movies, TV Series, Bollywood & K/J/C-Dramas, or switch to Anime to browse AniList immediately.",
                            onConfigureClick = onOpenServerSetup,
                            onRetryClick = { viewModel.refreshHomeFeed() },
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                } else {
                    items(state.feed.shelves, key = { it.id }) { shelf ->
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SectionHeader(
                                title = shelf.title,
                                subtitle = shelf.subtitle.ifBlank { null },
                                trailing = if (shelf.sourceBadge.isNotBlank()) {
                                    { SourceBadgeChip(label = shelf.sourceBadge) }
                                } else null
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                items(shelf.items, key = { "${shelf.id}_${it.subjectId}" }) { item ->
                                    PosterCard(
                                        item = item,
                                        onClick = { onOpenDetail(item) }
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

@Composable
private fun ProviderStatusStrip(
    capabilities: List<ProviderCapability>,
    onOpenServer: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onOpenServer)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                capabilities.forEach { cap ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (cap.configured) {
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ) {
                        Text(
                            text = "${cap.provider.displayName} ${if (cap.configured) "ON" else "OFF"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (cap.configured) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }
            Text(
                text = "AniList is active right now. Connect your CineVault Cloud Backend in the Server tab to unlock TMDB Movies, TV Series, Bollywood & K/J/C-Dramas.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CompactTopHeader(
    isAuthenticated: Boolean,
    statusText: String,
    onRefresh: () -> Unit,
    onOpenServer: () -> Unit,
    onGuestSignInClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (!isAuthenticated) {
                GuestSignInPill(onClick = onGuestSignInClick)
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onOpenServer)
                    .testTag("header_server_pill")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Dns,
                        contentDescription = "Provider & Server status",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                }
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier.testTag("home_refresh_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Refresh home feed",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun GuestSignInPill(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
        modifier = Modifier
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .testTag("home_guest_sign_in_pill")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Login,
                contentDescription = "Sign in",
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "Guest • ${stringResource(R.string.guest_sign_in_cta)}",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun HeroBanner(
    item: MediaItem,
    isAuthenticated: Boolean,
    isInWatchlist: Boolean,
    canDirectStream: Boolean,
    providerSummary: String,
    onPlay: () -> Unit,
    onToggleWatchlist: () -> Unit,
    onOpenDetail: () -> Unit,
    onRefresh: () -> Unit,
    onOpenServer: () -> Unit,
    onGuestSignInClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(430.dp)
            .clickable(onClick = onOpenDetail)
            .testTag("hero_banner_box")
    ) {
        CinemaImage(
            url = item.backdropUrl.ifBlank { item.posterUrl },
            contentDescription = item.title,
            modifier = Modifier.fillMaxSize()
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to MaterialTheme.colorScheme.background.copy(alpha = 0.65f),
                        0.32f to MaterialTheme.colorScheme.background.copy(alpha = 0.15f),
                        0.70f to MaterialTheme.colorScheme.background.copy(alpha = 0.84f),
                        1.0f to MaterialTheme.colorScheme.background
                    )
                )
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (!isAuthenticated) {
                    GuestSignInPill(onClick = onGuestSignInClick)
                }
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.68f),
                    modifier = Modifier
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClick = onOpenServer)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.tertiary)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = providerSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                    }
                }
                IconButton(onClick = onRefresh) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Refresh feed",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomStart)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MediaTypePill(mediaType = item.mediaType)
                if (item.releaseYear.isNotBlank()) {
                    Text(
                        text = item.releaseYear,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f)
                    )
                }
                if (item.rating > 0.0) RatingBadge(rating = item.rating)
                SourceBadgeChip(label = if (item.inCloudCatalogue) "Vault" else item.primaryProvider.displayName)
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = item.title,
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (item.genres.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = item.genres.joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = if (canDirectStream) onPlay else onOpenDetail,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("hero_play_button")
                ) {
                    Icon(
                        imageVector = if (canDirectStream) Icons.Filled.PlayArrow else Icons.Filled.Info,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (canDirectStream) stringResource(R.string.action_play) else "Explore Details",
                        style = MaterialTheme.typography.labelLarge
                    )
                }

                OutlinedButton(
                    onClick = onToggleWatchlist,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("hero_watchlist_button")
                ) {
                    Icon(
                        imageVector = if (isInWatchlist) Icons.Filled.Check else Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isInWatchlist) {
                            stringResource(R.string.action_watchlist_added)
                        } else {
                            stringResource(R.string.action_watchlist_add)
                        }
                    )
                }
            }
        }
    }
}
