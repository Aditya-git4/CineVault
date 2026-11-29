package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.model.CreditItem
import com.example.data.model.EpisodeItem
import com.example.data.model.FirestoreIdUtils
import com.example.data.model.MediaDetail
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import com.example.data.model.UserReviewEntry
import com.example.data.model.WatchProgressEntry
import com.example.data.playback.PlaybackAvailabilityResult
import com.example.data.playback.PlaybackAvailabilityState
import com.example.ui.components.CinemaImage
import com.example.ui.components.MediaTypePill
import com.example.ui.components.PosterCard
import com.example.ui.components.RatingBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.SourceBadgeChip
import com.example.ui.viewmodel.CineVaultViewModel
import com.example.ui.viewmodel.DetailUiState
import com.example.ui.viewmodel.UiState
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    subjectId: String,
    viewModel: CineVaultViewModel,
    isAuthenticated: Boolean,
    onBack: () -> Unit,
    onOpenDetail: (MediaItem) -> Unit,
    onPlay: (MediaItem, String, Int, Int, String, Int, Long) -> Unit,
    onOpenServerSetup: () -> Unit,
    onRequireSignIn: (String) -> Unit
) {
    val detailState by viewModel.detailState.collectAsStateWithLifecycle()
    val playbackAvailability by viewModel.playbackAvailability.collectAsStateWithLifecycle()
    val watchlistState by viewModel.watchlistState.collectAsStateWithLifecycle()
    val favoritesState by viewModel.favoritesState.collectAsStateWithLifecycle()
    val reviewsState by viewModel.reviewsState.collectAsStateWithLifecycle()
    val progressState by viewModel.watchProgressState.collectAsStateWithLifecycle()
    val loadingSeasonNumber by viewModel.loadingSeasonNumber.collectAsStateWithLifecycle()

    LaunchedEffect(subjectId) {
        viewModel.loadMediaDetail(subjectId)
    }

    val safeSubjectId = FirestoreIdUtils.sanitizeId(subjectId, "media")
    val isInWatchlist = if (isAuthenticated) {
        (watchlistState as? UiState.Success)?.data
            ?.any { it.id == safeSubjectId || it.subjectId == safeSubjectId || it.subjectId == subjectId }
            ?: false
    } else {
        false
    }
    val isFavorite = if (isAuthenticated) {
        (favoritesState as? UiState.Success)?.data
            ?.any { it.id == safeSubjectId || it.mediaId == safeSubjectId || it.mediaId == subjectId }
            ?: false
    } else {
        false
    }
    val userReview = if (isAuthenticated) {
        (reviewsState as? UiState.Success)?.data
            ?.firstOrNull { it.id == safeSubjectId || it.mediaId == safeSubjectId || it.mediaId == subjectId }
    } else {
        null
    }
    val itemProgressList = if (isAuthenticated) {
        (progressState as? UiState.Success)?.data
            ?.filter { it.subjectId == safeSubjectId || it.subjectId == subjectId }
            .orEmpty()
    } else {
        emptyList()
    }

    var showRatingDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        when (val state = detailState) {
            DetailUiState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }

            is DetailUiState.Error -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = state.fallbackItem?.title ?: "Media Details",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Button(
                        onClick = { viewModel.loadMediaDetail(subjectId) },
                        modifier = Modifier.testTag("detail_retry_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.action_retry))
                    }
                }
            }

            is DetailUiState.Loaded -> {
                val activeAvailability = playbackAvailability?.takeIf {
                    it.canonicalMediaId == state.detail.item.subjectId || it.canonicalMediaId == subjectId
                } ?: PlaybackAvailabilityResult(
                    state = PlaybackAvailabilityState.CHECKING,
                    canonicalMediaId = state.detail.item.subjectId,
                    message = "Checking playback availability…"
                )

                DetailContent(
                    detail = state.detail,
                    isInWatchlist = isInWatchlist,
                    isFavorite = isFavorite,
                    userReview = userReview,
                    availability = activeAvailability,
                    progressEntries = itemProgressList,
                    onToggleWatchlist = {
                        if (!isAuthenticated) {
                            onRequireSignIn("save \"${state.detail.item.title}\" to your cloud Watchlist")
                        } else {
                            viewModel.toggleWatchlist(state.detail.item)
                        }
                    },
                    onToggleFavorite = {
                        if (!isAuthenticated) {
                            onRequireSignIn("add \"${state.detail.item.title}\" to your Favourites")
                        } else {
                            viewModel.toggleFavorite(state.detail.item)
                        }
                    },
                    onOpenRateDialog = {
                        if (!isAuthenticated) {
                            onRequireSignIn("rate and review \"${state.detail.item.title}\"")
                        } else {
                            showRatingDialog = true
                        }
                    },
                    onRecheckAvailability = { viewModel.recheckPlaybackAvailability() },
                    onOpenServerSetup = onOpenServerSetup,
                    onOpenDetail = onOpenDetail,
                    onPlay = onPlay,
                    loadingSeasonNumber = loadingSeasonNumber,
                    onLoadSeasonEpisodes = { seasonNum -> viewModel.loadSeasonEpisodes(seasonNum) }
                )

                if (showRatingDialog && isAuthenticated) {
                    PersonalRatingDialog(
                        title = state.detail.item.title,
                        initialRating = (userReview?.personalRating ?: 8.0).toFloat(),
                        initialNote = userReview?.note.orEmpty(),
                        onDismiss = { showRatingDialog = false },
                        onSave = { rating, note ->
                            viewModel.saveUserReview(state.detail.item, rating.toDouble(), note)
                            showRatingDialog = false
                        }
                    )
                }
            }
        }

        IconButton(
            onClick = onBack,
            modifier = Modifier
                .statusBarsPadding()
                .padding(12.dp)
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.background.copy(alpha = 0.72f))
                .align(Alignment.TopStart)
                .testTag("detail_back_button")
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Navigate back",
                tint = MaterialTheme.colorScheme.onBackground
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailContent(
    detail: MediaDetail,
    isInWatchlist: Boolean,
    isFavorite: Boolean,
    userReview: UserReviewEntry?,
    availability: PlaybackAvailabilityResult,
    progressEntries: List<WatchProgressEntry>,
    onToggleWatchlist: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenRateDialog: () -> Unit,
    onRecheckAvailability: () -> Unit,
    onOpenServerSetup: () -> Unit,
    onOpenDetail: (MediaItem) -> Unit,
    onPlay: (MediaItem, String, Int, Int, String, Int, Long) -> Unit,
    loadingSeasonNumber: Int? = null,
    onLoadSeasonEpisodes: (Int) -> Unit = {}
) {
    val item = detail.item
    val uriHandler = LocalUriHandler.current
    val canStream = availability.isPlayable
    val resolvedMbId = availability.movieboxSubjectId
    var selectedSeasonIndex by rememberSaveable(item.subjectId) { mutableIntStateOf(0) }
    val activeSeason = detail.seasons.getOrNull(selectedSeasonIndex)

    val latestResume = progressEntries.firstOrNull { !it.completed && it.positionMs > 0L }
        ?: progressEntries.firstOrNull()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(bottom = 36.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item(key = "backdrop_header") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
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
                                0.0f to MaterialTheme.colorScheme.background.copy(alpha = 0.3f),
                                0.55f to MaterialTheme.colorScheme.background.copy(alpha = 0.78f),
                                1.0f to MaterialTheme.colorScheme.background
                            )
                        )
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .width(96.dp)
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                    ) {
                        CinemaImage(
                            url = item.posterUrl.ifBlank { item.backdropUrl },
                            contentDescription = item.title,
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MediaTypePill(mediaType = item.mediaType)
                            if (item.rating > 0.0) RatingBadge(rating = item.rating)
                            SourceBadgeChip(label = item.primaryProvider.displayName)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (detail.originalTitle.isNotBlank() && !detail.originalTitle.equals(item.title, ignoreCase = true)) {
                            Text(
                                text = detail.originalTitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        val metaLine = listOf(
                            item.releaseYear,
                            detail.durationLabel,
                            detail.country,
                            detail.status
                        ).filter { it.isNotBlank() }.joinToString(" • ")
                        if (metaLine.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = metaLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Primary Actions: Watch Now / Availability Banner + Watchlist, Favourite, Rate
        item(key = "cta_row") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PlaybackActionSection(
                    detail = detail,
                    availability = availability,
                    activeSeason = activeSeason,
                    latestResume = latestResume,
                    onWatchClick = {
                        val isEpisodic = item.mediaType == MediaType.SERIES ||
                            (item.mediaType == MediaType.ANIME && detail.seasons.isNotEmpty())
                        if (latestResume != null && !latestResume.completed && latestResume.positionMs > 0L) {
                            val totalEps = detail.seasons
                                .firstOrNull { it.seasonNumber == latestResume.seasonNumber }
                                ?.episodes?.size ?: 0
                            onPlay(
                                item,
                                resolvedMbId,
                                latestResume.seasonNumber,
                                latestResume.episodeNumber,
                                latestResume.episodeTitle,
                                totalEps,
                                latestResume.positionMs
                            )
                        } else if (isEpisodic && activeSeason != null) {
                            val firstEp = activeSeason.episodes.firstOrNull()
                            onPlay(
                                item,
                                resolvedMbId,
                                activeSeason.seasonNumber,
                                firstEp?.episodeNumber ?: 1,
                                firstEp?.title ?: "Episode 1",
                                activeSeason.episodes.size,
                                0L
                            )
                        } else if (isEpisodic) {
                            onPlay(item, resolvedMbId, 1, 1, "Episode 1", 0, 0L)
                        } else {
                            onPlay(item, resolvedMbId, 0, 0, "", 0, 0L)
                        }
                    },
                    onRecheckAvailability = onRecheckAvailability,
                    onOpenServerSetup = onOpenServerSetup
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onToggleWatchlist,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("detail_watchlist_button")
                    ) {
                        Icon(
                            imageVector = if (isInWatchlist) Icons.Filled.Check else Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isInWatchlist) "Saved" else "Watchlist",
                            maxLines = 1
                        )
                    }

                    OutlinedButton(
                        onClick = onToggleFavorite,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("detail_favorite_button")
                    ) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                            contentDescription = null,
                            tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(text = if (isFavorite) "Favourited" else "Favourite", maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = onOpenRateDialog,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("detail_rate_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (userReview != null) "${userReview.personalRating.roundToInt()}/10" else "Rate"
                        )
                    }
                }

                if (detail.trailerUrl.startsWith("https://", ignoreCase = true)) {
                    OutlinedButton(
                        onClick = { runCatching { uriHandler.openUri(detail.trailerUrl) } },
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("detail_trailer_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.OndemandVideo,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = detail.trailerTitle.ifBlank { stringResource(R.string.action_watch_trailer) },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Source Ratings & Personal Note Summary
        val hasSourceRatings = detail.sourceRatings.tmdb > 0.0 ||
            detail.sourceRatings.anilist > 0.0 ||
            detail.sourceRatings.moviebox > 0.0 ||
            userReview != null
        if (hasSourceRatings) {
            item(key = "ratings_strip") {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (detail.sourceRatings.tmdb > 0.0) {
                        RatingChip("TMDB", String.format(Locale.US, "%.1f", detail.sourceRatings.tmdb))
                    }
                    if (detail.sourceRatings.anilist > 0.0) {
                        RatingChip("AniList", String.format(Locale.US, "%.1f", detail.sourceRatings.anilist))
                    }
                    if (detail.sourceRatings.moviebox > 0.0) {
                        RatingChip("MovieBox", String.format(Locale.US, "%.1f", detail.sourceRatings.moviebox))
                    }
                    if (userReview != null) {
                        RatingChip("Your Score", "${userReview.personalRating.roundToInt()}/10")
                    }
                    if (detail.completenessScore > 0) {
                        RatingChip("Metadata", "${detail.completenessScore}%")
                    }
                }
            }
        }

        if (userReview != null && userReview.note.isNotBlank()) {
            item(key = "personal_note") {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Your Personal Note",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = userReview.note,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        // Genres + Synopsis + Studios
        if (item.genres.isNotEmpty() || item.description.isNotBlank() || detail.studios.isNotEmpty()) {
            item(key = "synopsis_block") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (item.genres.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            item.genres.forEach { genre ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    Text(
                                        text = genre,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (item.description.isNotBlank()) {
                        Text(
                            text = item.description,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f)
                        )
                    }

                    if (detail.studios.isNotEmpty()) {
                        Text(
                            text = "Studios: ${detail.studios.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (detail.audioAvailabilityHint.isNotBlank()) {
                        Text(
                            text = detail.audioAvailabilityHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Cast & Crew / Characters & Staff
        if (detail.credits.isNotEmpty()) {
            item(key = "credits_rail") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = if (item.mediaType == MediaType.ANIME) "Characters & Staff" else "Cast & Crew"
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(detail.credits.take(16)) { credit: CreditItem ->
                            CreditCard(credit = credit)
                        }
                    }
                }
            }
        }

        // Seasons & Episodes
        if (detail.seasons.isNotEmpty()) {
            item(key = "seasons_selector") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader(
                        title = "Episodes",
                        subtitle = "${detail.seasons.size} season(s)"
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(detail.seasons.size) { index ->
                            val season = detail.seasons[index]
                            FilterChip(
                                selected = index == selectedSeasonIndex,
                                onClick = {
                                    selectedSeasonIndex = index
                                    val needsLazyLoad = item.mediaType == MediaType.SERIES &&
                                        (season.episodes.isEmpty() ||
                                            season.episodes.all { it.overview.isBlank() && it.thumbnailUrl.isBlank() })
                                    if (needsLazyLoad) {
                                        onLoadSeasonEpisodes(season.seasonNumber)
                                    }
                                },
                                label = { Text(season.label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                ),
                                modifier = Modifier.testTag("season_chip_${season.seasonNumber}")
                            )
                        }
                    }
                    if (activeSeason != null && loadingSeasonNumber == activeSeason.seasonNumber) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (activeSeason != null) {
                items(
                    items = activeSeason.episodes,
                    key = { "s${it.seasonNumber}_e${it.episodeNumber}" }
                ) { episode: EpisodeItem ->
                    val epProgress = progressEntries.firstOrNull {
                        it.seasonNumber == episode.seasonNumber && it.episodeNumber == episode.episodeNumber
                    }
                    EpisodeRowCard(
                        episode = episode,
                        fallbackBackdrop = item.backdropUrl.ifBlank { item.posterUrl },
                        progress = epProgress,
                        canStream = canStream,
                        onClick = {
                            if (canStream) {
                                val startPos = if (epProgress != null && !epProgress.completed) epProgress.positionMs else 0L
                                onPlay(
                                    item,
                                    resolvedMbId,
                                    episode.seasonNumber,
                                    episode.episodeNumber,
                                    episode.title,
                                    activeSeason.episodes.size,
                                    startPos
                                )
                            }
                        }
                    )
                }
            }
        }

        // Related Seasons / Sequels / Prequels (Anime franchise links)
        if (detail.relatedSeasons.isNotEmpty()) {
            item(key = "related_seasons") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeader(title = stringResource(R.string.section_related_seasons))
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(detail.relatedSeasons, key = { "rel_season_${it.subjectId}" }) { rel ->
                            PosterCard(item = rel, onClick = { onOpenDetail(rel) })
                        }
                    }
                }
            }
        }

        // Related Titles
        if (detail.related.isNotEmpty()) {
            item(key = "related_titles") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeader(title = "More Like This")
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(detail.related, key = { "rel_${it.subjectId}" }) { rel ->
                            PosterCard(item = rel, onClick = { onOpenDetail(rel) })
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaybackActionSection(
    detail: MediaDetail,
    availability: PlaybackAvailabilityResult,
    activeSeason: com.example.data.model.SeasonGroup?,
    latestResume: WatchProgressEntry?,
    onWatchClick: () -> Unit,
    onRecheckAvailability: () -> Unit,
    onOpenServerSetup: () -> Unit
) {
    val item = detail.item
    when (availability.state) {
        PlaybackAvailabilityState.CHECKING -> {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("detail_checking_availability")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.action_checking_availability),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        PlaybackAvailabilityState.AVAILABLE -> {
            val isEpisodic = item.mediaType == MediaType.SERIES ||
                (item.mediaType == MediaType.ANIME && detail.seasons.isNotEmpty())
            val hasResume = latestResume != null && !latestResume.completed && latestResume.positionMs > 0L
            val playLabel = when {
                hasResume && isEpisodic && latestResume!!.seasonNumber > 0 ->
                    "Resume S${latestResume.seasonNumber} E${latestResume.episodeNumber} · ${formatShortPosition(latestResume.positionMs)}"
                hasResume ->
                    "${stringResource(R.string.action_resume)} · ${formatShortPosition(latestResume!!.positionMs)}"
                isEpisodic && activeSeason != null ->
                    "Watch S${activeSeason.seasonNumber} E1"
                else -> stringResource(R.string.action_watch_now)
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onWatchClick,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("detail_play_button")
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = playLabel, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }

                // Provider, quality, audio & subtitle availability pills
                val audioPillText = when {
                    availability.audioLanguages.isNotEmpty() -> availability.audioLanguages.take(3).joinToString(", ")
                    availability.availableLanguages.isNotEmpty() -> availability.availableLanguages.take(3).joinToString(", ") { it.label }
                    else -> ""
                }
                val hasMetaPills = availability.providerName.isNotBlank() ||
                    availability.availableQualities.isNotEmpty() ||
                    audioPillText.isNotBlank() ||
                    availability.subtitleLanguages.isNotEmpty()
                if (hasMetaPills) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (availability.providerName.isNotBlank()) {
                            PlaybackInfoPill(
                                icon = Icons.Filled.Cloud,
                                text = availability.providerName
                            )
                        }
                        if (availability.bestQualityLabel.isNotBlank()) {
                            PlaybackInfoPill(
                                icon = Icons.Filled.Hd,
                                text = availability.availableQualities.take(3).joinToString(" / ").ifBlank { availability.bestQualityLabel }
                            )
                        }
                        if (audioPillText.isNotBlank()) {
                            PlaybackInfoPill(
                                icon = Icons.Filled.Language,
                                text = audioPillText
                            )
                        }
                        if (availability.subtitleLanguages.isNotEmpty()) {
                            val subText = if (availability.subtitleLanguages.size <= 2) {
                                availability.subtitleLanguages.joinToString(", ")
                            } else {
                                "${availability.subtitleLanguages.size} Subtitles"
                            }
                            PlaybackInfoPill(
                                icon = Icons.Filled.ClosedCaption,
                                text = subText
                            )
                        }
                    }
                }
            }
        }

        PlaybackAvailabilityState.NOT_RELEASED -> {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                    .testTag("detail_not_released_banner")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Event,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (availability.releaseDateLabel.isNotBlank()) {
                                "${stringResource(R.string.action_coming_soon)} • ${availability.releaseDateLabel}"
                            } else {
                                stringResource(R.string.action_coming_soon)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = availability.detailHint.ifBlank { "This title has not been released yet." },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        PlaybackAvailabilityState.PROVIDER_UNAVAILABLE -> {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                    .testTag("detail_provider_unavailable_banner")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = availability.message.ifBlank { "Playback service not connected" },
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (availability.detailHint.isNotBlank()) {
                                Text(
                                    text = availability.detailHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onOpenServerSetup,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("detail_open_server_setup_button")
                        ) {
                            Icon(Icons.Filled.Dns, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_configure_server))
                        }
                        OutlinedButton(
                            onClick = onRecheckAvailability,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("detail_recheck_availability_button")
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_recheck))
                        }
                    }
                }
            }
        }

        PlaybackAvailabilityState.NO_MOVIEBOX_MATCH,
        PlaybackAvailabilityState.NO_PROVIDER_MATCH,
        PlaybackAvailabilityState.NO_STREAM_FOUND,
        PlaybackAvailabilityState.DRM_PROTECTED,
        PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
        PlaybackAvailabilityState.UNSUPPORTED_FORMAT,
        PlaybackAvailabilityState.PLAYBACK_FAILED -> {
            val statusIcon = when (availability.state) {
                PlaybackAvailabilityState.AUTHENTICATION_REQUIRED,
                PlaybackAvailabilityState.DRM_PROTECTED -> Icons.Filled.Lock
                else -> Icons.Filled.Info
            }
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
                    .testTag("detail_unavailable_banner")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = availability.state.label,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = availability.message.ifBlank { availability.detailHint },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = onRecheckAvailability,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("detail_recheck_availability_button")
                    ) {
                        Text(stringResource(R.string.action_recheck))
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackInfoPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private fun formatShortPosition(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

@Composable
private fun RatingChip(label: String, value: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun CreditCard(credit: CreditItem) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .width(106.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                if (credit.profileUrl.isNotBlank()) {
                    CinemaImage(
                        url = credit.profileUrl,
                        contentDescription = credit.name,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = credit.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (credit.characterOrJob.isNotBlank()) {
                Text(
                    text = credit.characterOrJob,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PersonalRatingDialog(
    title: String,
    initialRating: Float,
    initialNote: String,
    onDismiss: () -> Unit,
    onSave: (Int, String) -> Unit
) {
    var sliderVal by remember { mutableFloatStateOf(initialRating.coerceIn(1f, 10f)) }
    var noteText by remember { mutableStateOf(initialNote) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rate \"$title\"", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Your Rating: ${sliderVal.roundToInt()} / 10",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Slider(
                    value = sliderVal,
                    onValueChange = { sliderVal = it },
                    valueRange = 1f..10f,
                    steps = 8
                )
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Personal review / note (optional)") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(sliderVal.roundToInt(), noteText) },
                modifier = Modifier.testTag("save_personal_rating_button")
            ) {
                Text("Save Rating")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun EpisodeRowCard(
    episode: EpisodeItem,
    fallbackBackdrop: String,
    progress: WatchProgressEntry?,
    canStream: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium)
            .clip(MaterialTheme.shapes.medium)
            .then(if (canStream) Modifier.clickable(onClick = onClick) else Modifier)
            .testTag("episode_card_s${episode.seasonNumber}_e${episode.episodeNumber}")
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
                        .width(116.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    CinemaImage(
                        url = episode.thumbnailUrl.ifBlank { fallbackBackdrop },
                        contentDescription = episode.title,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (canStream) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .align(Alignment.Center)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.background.copy(alpha = 0.72f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = "Play episode ${episode.episodeNumber}",
                                tint = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "E${episode.episodeNumber}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = episode.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (progress?.completed == true) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = "Watched",
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    val subMeta = listOf(
                        if (episode.durationMinutes > 0) "${episode.durationMinutes} min" else "",
                        episode.airDate
                    ).filter { it.isNotBlank() }.joinToString(" • ")
                    if (subMeta.isNotBlank()) {
                        Text(
                            text = subMeta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (episode.overview.isNotBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = episode.overview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (progress != null && progress.progressFraction > 0.02f) {
                LinearProgressIndicator(
                    progress = { progress.progressFraction },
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
