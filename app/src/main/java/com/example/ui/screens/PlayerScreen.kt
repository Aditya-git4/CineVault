package com.example.ui.screens

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.util.Rational
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.data.model.ExternalIdSet
import com.example.data.model.MediaType
import com.example.data.model.StreamRoutingMode
import com.example.data.playback.AudioTrackOption
import com.example.data.playback.EpisodeNavItem
import com.example.data.playback.PlaybackAvailabilityState
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.PlayerViewModel
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import java.util.Locale

private enum class PlayerSheet {
    QUALITY, AUDIO, SUBTITLES, SPEED, ROUTING, EPISODES
}

private data class EmbeddedTextTrackOption(
    val id: String,
    val label: String,
    val language: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean
)

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    canonicalMediaId: String,
    movieboxSubjectId: String,
    title: String,
    posterUrl: String,
    backdropUrl: String,
    mediaType: MediaType,
    seasonNumber: Int,
    episodeNumber: Int,
    episodeTitle: String,
    totalEpisodesInSeason: Int,
    resumePositionMs: Long,
    seasonEpisodes: List<EpisodeNavItem>,
    okHttpClient: OkHttpClient,
    viewModel: PlayerViewModel,
    externalIds: ExternalIdSet = ExternalIdSet(),
    originalTitle: String = "",
    releaseYear: String = "",
    alternateTitles: List<String> = emptyList(),
    onExit: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    var controlsVisible by remember { mutableStateOf(true) }
    var isPlaying by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(resumePositionMs) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var playerError by remember { mutableStateOf<String?>(null) }
    var isExpiredUrlError by remember { mutableStateOf(false) }
    // Set once the current source reaches STATE_READY; the 15s watchdog uses
    // it to distinguish a slow-but-working source from a dead one.
    var playbackStarted by remember { mutableStateOf(false) }
    var activeSheet by remember { mutableStateOf<PlayerSheet?>(null) }
    var isLandscape by remember { mutableStateOf(false) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var audioTracks by remember { mutableStateOf<List<AudioTrackOption>>(emptyList()) }
    var embeddedTextTracks by remember { mutableStateOf<List<EmbeddedTextTrackOption>>(emptyList()) }
    var currentTracksSnapshot by remember { mutableStateOf<Tracks>(Tracks.EMPTY) }

    // Enable immersive fullscreen while PlayerScreen is active and restore on dispose
    DisposableEffect(activity) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(canonicalMediaId, movieboxSubjectId, seasonNumber, episodeNumber) {
        viewModel.loadStream(
            canonicalMediaId = canonicalMediaId,
            movieboxSubjectId = movieboxSubjectId,
            title = title,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            mediaType = mediaType,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            totalEpisodesInSeason = totalEpisodesInSeason,
            resumePositionMs = resumePositionMs,
            seasonEpisodes = seasonEpisodes,
            externalIds = externalIds,
            originalTitle = originalTitle,
            releaseYear = releaseYear,
            alternateTitles = alternateTitles
        )
    }

    val dataSourceFactory = remember(okHttpClient, state.activeHeaders) {
        OkHttpDataSource.Factory(okHttpClient).apply {
            if (state.activeHeaders.isNotEmpty()) {
                setDefaultRequestProperties(state.activeHeaders)
            }
        }
    }

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(okHttpClient)))
            .build()
    }

    // Prepare media item whenever playback URL, bundle, headers, or reload counter changes
    LaunchedEffect(state.activePlaybackUrl, state.bundle, state.activeHeaders, state.streamReloadCounter, state.isLoading) {
        val url = state.activePlaybackUrl
        if (url.isBlank()) {
            if (!state.isLoading) {
                isBuffering = false
            }
            return@LaunchedEffect
        }
        playerError = null
        isExpiredUrlError = false
        isBuffering = true
        playbackStarted = false

        val subtitleConfigs = state.bundle?.subtitles.orEmpty().map { track ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.url))
                .setId(track.id)
                .setMimeType(track.mimeType)
                .setLanguage(track.language)
                .setLabel(track.label)
                .setSelectionFlags(
                    if (track.id == state.selectedSubtitleId) C.SELECTION_FLAG_DEFAULT else 0
                )
                .build()
        }

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setSubtitleConfigurations(subtitleConfigs)
        if (!state.activeMimeType.isNullOrBlank()) {
            mediaItemBuilder.setMimeType(state.activeMimeType)
        }

        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(mediaItemBuilder.build())
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.playbackParameters = PlaybackParameters(state.playbackSpeed)
        if (state.resumePositionMs > 0L) {
            exoPlayer.seekTo(state.resumePositionMs)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    // First-frame watchdog: a dead magnet can buffer forever without ever
    // raising a player error. After 15s without STATE_READY, advance to the
    // next ranked source automatically instead of leaving the user staring at
    // a spinner.
    LaunchedEffect(state.activePlaybackUrl, state.streamReloadCounter) {
        if (state.activePlaybackUrl.isBlank()) return@LaunchedEffect
        delay(15_000L)
        if (!playbackStarted && playerError == null && state.error == null) {
            val advanced = viewModel.tryNextSource(
                currentPositionMs = currentPosMs,
                reason = "previous source did not start"
            )
            if (!advanced) {
                isBuffering = false
                playerError = "This source took too long to start. Tap Retry to refresh or pick another source."
            }
        }
    }

    // Apply playback speed updates immediately
    LaunchedEffect(state.playbackSpeed) {
        exoPlayer.playbackParameters = PlaybackParameters(state.playbackSpeed)
    }

    // Apply external subtitle track enable/disable or language preference
    LaunchedEffect(state.selectedSubtitleId, state.bundle) {
        val subId = state.selectedSubtitleId
        val selectedTrack = state.bundle?.subtitles?.firstOrNull { it.id == subId }
        val paramsBuilder = exoPlayer.trackSelectionParameters.buildUpon()
        if (subId == null) {
            paramsBuilder
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else if (selectedTrack != null) {
            paramsBuilder
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setPreferredTextLanguage(selectedTrack.language)
        }
        exoPlayer.trackSelectionParameters = paramsBuilder.build()
    }

    // Dual-audio files often start on the Japanese track. Keep the embedded
    // track aligned with the requested audio: the chosen language for
    // movies/series, English for dub, Japanese for sub.
    LaunchedEffect(audioTracks, state.activeSourceIndex, state.audioPreference, state.isLoading) {
        if (audioTracks.size < 2) return@LaunchedEffect
        val source = state.activeSource ?: return@LaunchedEffect
        val pref = state.audioPreference.trim().lowercase()
        val wantsLanguage = pref.length == 2 && pref.all { it.isLetter() }
        if (source.normalizedAudioKind != "multi" && !wantsLanguage) return@LaunchedEffect
        val target = when {
            pref == "dub" -> audioTracks.firstOrNull {
                it.language.startsWith("en", ignoreCase = true) ||
                    it.label.contains("english", ignoreCase = true) ||
                    it.label.contains("dub", ignoreCase = true)
            }
            pref == "sub" -> audioTracks.firstOrNull {
                it.language.startsWith("ja", ignoreCase = true) ||
                    it.label.contains("japanese", ignoreCase = true) ||
                    it.label.contains("jpn", ignoreCase = true)
            } ?: audioTracks.firstOrNull()
            wantsLanguage -> {
                val display = Locale.forLanguageTag(pref).displayLanguage
                audioTracks.firstOrNull {
                    it.language.startsWith(pref, ignoreCase = true) ||
                        (display.isNotBlank() && it.label.contains(display, ignoreCase = true))
                }
            }
            else -> null
        } ?: return@LaunchedEffect
        if (target.selected) return@LaunchedEffect
        val group = currentTracksSnapshot.groups.getOrNull(target.groupIndex) ?: return@LaunchedEffect
        val override = TrackSelectionOverride(group.mediaTrackGroup, target.trackIndex)
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(override)
            .build()
    }

    // Pause cleanly & save progress when app goes to background (allow smooth PiP on ON_PAUSE)
    DisposableEffect(lifecycleOwner, exoPlayer, activity) {
        val observer = LifecycleEventObserver { _, event ->
            val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                activity?.isInPictureInPictureMode == true
            if ((event == Lifecycle.Event.ON_PAUSE && !inPip) || event == Lifecycle.Event.ON_STOP) {
                if (exoPlayer.isPlaying) {
                    exoPlayer.pause()
                }
                if (exoPlayer.duration > 0L) {
                    viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Observe ExoPlayer callbacks, tracks, errors & cleanup
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) playbackStarted = true
                if (!playing && exoPlayer.duration > 0L) {
                    viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackStarted = true
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                } else if (playbackState == Player.STATE_ENDED && exoPlayer.duration > 0L) {
                    viewModel.saveProgressCheckpoint(exoPlayer.duration, exoPlayer.duration, force = true)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                currentTracksSnapshot = tracks
                audioTracks = extractAudioTracks(tracks)
                embeddedTextTracks = extractEmbeddedTextTracks(tracks)
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                // IO/HTTP/decoder failures are usually source-specific. Try the
                // next ranked source before showing the error card.
                val advanced = viewModel.tryNextSource(
                    currentPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                    reason = "previous source failed"
                )
                if (advanced) {
                    playerError = null
                    isExpiredUrlError = false
                    isBuffering = true
                    return
                }
                val httpCodeError = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                isExpiredUrlError = httpCodeError
                playerError = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                        "Stream link expired or blocked by CDN (HTTP error). Tap Refresh Stream or try Proxy mode."
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED ->
                        "Device decoder could not play this codec. Try Compat mode for H.264 playback."
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                        "Unsupported stream container/manifest format (${error.errorCodeName})."
                    else ->
                        error.localizedMessage
                            ?: "Playback error (${error.errorCodeName}). Try Refresh Stream, Proxy, or Compat mode."
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            if (exoPlayer.duration > 0L) {
                viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
            }
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // Periodic UI position tick & 15-second Firestore progress checkpoint
    LaunchedEffect(exoPlayer) {
        var tickCount = 0
        while (true) {
            delay(1000L)
            currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            if (exoPlayer.duration > 0L) {
                durationMs = exoPlayer.duration
            }
            tickCount++
            if (tickCount % 15 == 0 && exoPlayer.isPlaying && durationMs > 0L) {
                viewModel.saveProgressCheckpoint(currentPosMs, durationMs)
            }
        }
    }

    // Auto-hide controls while playing
    LaunchedEffect(controlsVisible, isPlaying, activeSheet) {
        if (controlsVisible && isPlaying && activeSheet == null) {
            delay(4200L)
            controlsVisible = false
        }
    }

    val handleExit: () -> Unit = {
        if (exoPlayer.duration > 0L) {
            viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
        }
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onExit()
    }

    BackHandler(onBack = handleExit)

    // Auto-dismiss failover / audio-fallback notices.
    LaunchedEffect(state.playbackNotice) {
        if (state.playbackNotice != null) {
            delay(6_000L)
            viewModel.clearPlaybackNotice()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { controlsVisible = !controlsVisible }
    ) {
        // Native Media3 Video Surface
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    this.resizeMode = resizeMode
                    keepScreenOn = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { view ->
                if (view.resizeMode != resizeMode) {
                    view.resizeMode = resizeMode
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Loading / Buffering Indicator
        if (state.isLoading || (isBuffering && state.error == null && playerError == null)) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                if (state.isLoading) {
                    Text(
                        text = "Resolving playback stream…",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.85f)
                    )
                }
            }
        }

        // Transient notice for automatic source switching or audio fallback.
        val notice = state.playbackNotice
        if (notice != null && !state.isLoading) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = Color.Black.copy(alpha = 0.78f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp, start = 16.dp, end = 16.dp)
                    .testTag("player_playback_notice")
            ) {
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }

        // Error State with fresh stream reload, Proxy, and Compat fallbacks
        val combinedError = state.error ?: playerError
        if (combinedError != null) {
            val errorHeading = when {
                state.error != null -> state.availabilityState.label
                else -> "Playback Interrupted"
            }
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.95f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .testTag("player_error_card")
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = errorHeading,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = combinedError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.errorDetailHint.isNotBlank() && state.error != null) {
                        Text(
                            text = state.errorDetailHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                playerError = null
                                isExpiredUrlError = false
                                // Retry advances to the next source first; only
                                // reload the same episode when none remain.
                                val advanced = viewModel.tryNextSource(currentPosMs, "retry")
                                if (!advanced) viewModel.refreshExpiredStream(currentPosMs)
                            },
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("player_retry_button")
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isExpiredUrlError) "Refresh Stream" else "Retry")
                        }
                        if (state.bundle != null && state.routingMode != StreamRoutingMode.PROXY_MEDIA) {
                            OutlinedButton(
                                onClick = {
                                    playerError = null
                                    viewModel.selectRoutingMode(StreamRoutingMode.PROXY_MEDIA, currentPosMs)
                                },
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("Try Proxy")
                            }
                        }
                        if (state.bundle != null && state.routingMode != StreamRoutingMode.PLAY_COMPAT) {
                            TextButton(
                                onClick = {
                                    playerError = null
                                    viewModel.selectRoutingMode(StreamRoutingMode.PLAY_COMPAT, currentPosMs)
                                },
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("Compat")
                            }
                        }
                    }
                }
            }
        }

        // Reliable Skip Intro pill (shown ONLY when provider supplies verified intro timestamps)
        val activeSrcForSkip = state.activeSource
        val inPipMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && activity?.isInPictureInPictureMode == true
        if (!inPipMode &&
            activeSrcForSkip != null &&
            activeSrcForSkip.hasIntroSkip &&
            currentPosMs in activeSrcForSkip.introSkipStartMs until activeSrcForSkip.introSkipEndMs
        ) {
            Button(
                onClick = { exoPlayer.seekTo(activeSrcForSkip.introSkipEndMs) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 20.dp, bottom = 112.dp)
                    .height(48.dp)
                    .testTag("player_skip_intro_button")
            ) {
                Icon(Icons.Filled.FastForward, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Skip Intro")
            }
        }

        // Cinema Overlay Controls
        AnimatedVisibility(
            visible = controlsVisible && !inPipMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Black.copy(alpha = 0.80f),
                            0.35f to Color.Black.copy(alpha = 0.22f),
                            0.65f to Color.Black.copy(alpha = 0.22f),
                            1.0f to Color.Black.copy(alpha = 0.88f)
                        )
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                // Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = handleExit,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Exit player",
                            tint = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.title.ifBlank { title },
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitleLine = buildString {
                            if (state.isEpisodic && state.seasonNumber > 0) {
                                append("S${state.seasonNumber} · E${state.episodeNumber}")
                                if (state.episodeTitle.isNotBlank()) append(" — ${state.episodeTitle}")
                            }
                            if (state.activeProviderLabel.isNotBlank()) {
                                if (isNotEmpty()) append("  •  ")
                                append(state.activeProviderLabel)
                            }
                            val activeSrc = state.activeSource
                            if (activeSrc != null) {
                                if (isNotEmpty()) append("  •  ")
                                append("${activeSrc.qualityLabel} ${activeSrc.format.label}")
                            }
                        }
                        if (subtitleLine.isNotBlank()) {
                            Text(
                                text = subtitleLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.78f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity != null) {
                        IconButton(
                            onClick = {
                                controlsVisible = false
                                runCatching {
                                    val pipParams = PictureInPictureParams.Builder()
                                        .setAspectRatio(Rational(16, 9))
                                        .build()
                                    activity.enterPictureInPictureMode(pipParams)
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("player_pip_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PictureInPictureAlt,
                                contentDescription = "Picture in Picture",
                                tint = Color.White
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            resizeMode = when (resizeMode) {
                                AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                                AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_aspect_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AspectRatio,
                            contentDescription = "Toggle aspect ratio",
                            tint = Color.White
                        )
                    }
                    IconButton(
                        onClick = {
                            isLandscape = !isLandscape
                            activity?.requestedOrientation = if (isLandscape) {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_rotate_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ScreenRotation,
                            contentDescription = "Toggle orientation",
                            tint = Color.White
                        )
                    }
                }

                // Center Transport Controls
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.hasPreviousEpisode) {
                        IconButton(
                            onClick = {
                                if (exoPlayer.duration > 0L) {
                                    viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
                                }
                                viewModel.playPreviousEpisode()
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                                .testTag("player_prev_episode_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SkipPrevious,
                                contentDescription = "Previous episode",
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = { exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)) },
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f))
                            .testTag("player_rewind_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay10,
                            contentDescription = "Rewind 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        },
                        modifier = Modifier
                            .size(68.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .testTag("player_play_pause_button")
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            val target = exoPlayer.currentPosition + 10_000L
                            exoPlayer.seekTo(if (durationMs > 0L) target.coerceAtMost(durationMs) else target)
                        },
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f))
                            .testTag("player_forward_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Forward10,
                            contentDescription = "Forward 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    if (state.hasNextEpisode) {
                        IconButton(
                            onClick = {
                                if (exoPlayer.duration > 0L) {
                                    viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
                                }
                                viewModel.playNextEpisode()
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                                .testTag("player_next_episode_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SkipNext,
                                contentDescription = "Next episode",
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                }

                // Bottom Scrub Bar + Action Strip
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = formatDuration(currentPosMs),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color.White
                        )
                        Text(
                            text = formatDuration(durationMs),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFontFamily,
                            color = Color.White.copy(alpha = 0.78f)
                        )
                    }

                    Slider(
                        value = if (durationMs > 0L) currentPosMs.toFloat().coerceIn(0f, durationMs.toFloat()) else 0f,
                        onValueChange = { newPos ->
                            currentPosMs = newPos.toLong()
                            exoPlayer.seekTo(newPos.toLong())
                        },
                        valueRange = 0f..(durationMs.coerceAtLeast(1L).toFloat()),
                        colors = SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.primary,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color.White.copy(alpha = 0.28f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("player_seek_slider")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PlayerControlAction(
                            icon = Icons.Filled.HighQuality,
                            label = state.activeSource?.qualityLabel ?: stringResource(R.string.player_quality),
                            onClick = { activeSheet = PlayerSheet.QUALITY },
                            testTag = "player_quality_button"
                        )
                        if (audioTracks.size > 1 || state.availableLanguages.isNotEmpty()) {
                            PlayerControlAction(
                                icon = Icons.Filled.Audiotrack,
                                label = stringResource(R.string.player_audio),
                                onClick = { activeSheet = PlayerSheet.AUDIO },
                                testTag = "player_audio_button"
                            )
                        }
                        PlayerControlAction(
                            icon = Icons.Filled.ClosedCaption,
                            label = if (state.selectedSubtitleId != null || embeddedTextTracks.any { it.selected }) "CC On"
                            else stringResource(R.string.player_subtitles),
                            onClick = { activeSheet = PlayerSheet.SUBTITLES },
                            testTag = "player_subtitles_button"
                        )
                        PlayerControlAction(
                            icon = Icons.Filled.Speed,
                            label = "${state.playbackSpeed}x",
                            onClick = { activeSheet = PlayerSheet.SPEED },
                            testTag = "player_speed_button"
                        )
                        PlayerControlAction(
                            icon = Icons.Filled.Tune,
                            label = when (state.routingMode) {
                                StreamRoutingMode.DIRECT -> "Direct"
                                StreamRoutingMode.PROXY_MEDIA -> "Proxy"
                                StreamRoutingMode.PLAY_COMPAT -> "Compat"
                            },
                            onClick = { activeSheet = PlayerSheet.ROUTING },
                            testTag = "player_routing_button"
                        )
                        if (state.seasonEpisodes.isNotEmpty()) {
                            PlayerControlAction(
                                icon = Icons.AutoMirrored.Filled.PlaylistPlay,
                                label = stringResource(R.string.player_episodes),
                                onClick = { activeSheet = PlayerSheet.EPISODES },
                                testTag = "player_episodes_button"
                            )
                        }
                    }
                }
            }
        }
    }

    // Bottom Sheets for Quality, Audio/Languages, Subtitles, Speed, Routing, and Episodes
    if (activeSheet != null) {
        ModalBottomSheet(
            onDismissRequest = { activeSheet = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            when (activeSheet) {
                PlayerSheet.QUALITY -> {
                    val sources = state.playableSources
                    Text(
                        text = "Sources",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    if (sources.isEmpty()) {
                        Text(
                            text = "No alternative sources reported.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp)
                        )
                    } else {
                        LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                            itemsIndexed(sources) { idx, src ->
                                val selected = idx == state.activeSourceIndex
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = src.qualityLabel,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    supportingContent = {
                                        // Provider + audio make two same-quality sources
                                        // distinguishable (e.g. "Nyaa • English Dub").
                                        val meta = listOf(
                                            src.providerName,
                                            src.audioDisplayLabel,
                                            src.format.label,
                                            src.codec,
                                            src.sizeLabel
                                        )
                                            .filter { it.isNotBlank() }
                                            .distinct()
                                            .joinToString(" • ")
                                        if (meta.isNotBlank()) Text(meta)
                                    },
                                    trailingContent = {
                                        if (selected) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = "Selected",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier.clickable {
                                        viewModel.selectQuality(idx, exoPlayer.currentPosition)
                                        activeSheet = null
                                    }
                                )
                            }
                        }
                    }
                }

                PlayerSheet.AUDIO -> {
                    Text(
                        text = "Audio & Language",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                        if (audioTracks.isNotEmpty()) {
                            item(key = "hdr_embedded_audio") {
                                Text(
                                    text = "Stream Audio Tracks",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                                )
                            }
                            items(audioTracks, key = { it.id }) { track ->
                                ListItem(
                                    headlineContent = { Text(track.label) },
                                    supportingContent = {
                                        if (track.language.isNotBlank()) Text(track.language.uppercase(Locale.US))
                                    },
                                    trailingContent = {
                                        if (track.selected) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = "Selected",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier.clickable {
                                        val group = currentTracksSnapshot.groups.getOrNull(track.groupIndex)
                                        if (group != null) {
                                            val override = TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex)
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .setOverrideForType(override)
                                                .build()
                                        }
                                        activeSheet = null
                                    }
                                )
                            }
                        }
                        if (state.availableLanguages.isNotEmpty()) {
                            if (audioTracks.isNotEmpty()) {
                                item(key = "div_lang") { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }
                            }
                            item(key = "hdr_moviebox_langs") {
                                Text(
                                    text = "Audio Language",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                                )
                            }
                            items(state.availableLanguages, key = { "${it.id}_${it.subjectId}" }) { lang ->
                                val selected = state.activeLanguageSubjectId.isNotBlank() &&
                                    (state.activeLanguageSubjectId == lang.subjectId || state.activeLanguageSubjectId == lang.id)
                                val audioLabel = when {
                                    lang.isDub -> "Dubbed Edition"
                                    lang.languageCode.equals("hi", ignoreCase = true) -> "Hindi Audio"
                                    lang.languageCode.equals("en", ignoreCase = true) -> "English Audio"
                                    lang.id == "multi" -> "Multiple Audio Tracks"
                                    else -> "Original / Audio Variant"
                                }
                                ListItem(
                                    headlineContent = { Text(lang.label) },
                                    supportingContent = { Text(audioLabel) },
                                    trailingContent = {
                                        if (selected) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = "Selected",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier.clickable {
                                        viewModel.selectLanguageVariant(lang, exoPlayer.currentPosition)
                                        activeSheet = null
                                    }
                                )
                            }
                        }
                    }
                }

                PlayerSheet.SUBTITLES -> {
                    val externalTracks = state.bundle?.subtitles.orEmpty()
                    Text(
                        text = "Subtitle Tracks",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                        item(key = "sub_off") {
                            val offSelected = state.selectedSubtitleId == null && embeddedTextTracks.none { it.selected }
                            ListItem(
                                headlineContent = { Text("Off") },
                                trailingContent = {
                                    if (offSelected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    viewModel.selectSubtitle(null)
                                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                        .buildUpon()
                                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                        .build()
                                    activeSheet = null
                                }
                            )
                        }
                        items(externalTracks, key = { it.id }) { track ->
                            val selected = state.selectedSubtitleId == track.id
                            ListItem(
                                headlineContent = { Text(track.label) },
                                supportingContent = { Text(track.language.uppercase(Locale.US)) },
                                trailingContent = {
                                    if (selected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    viewModel.selectSubtitle(track)
                                    activeSheet = null
                                }
                            )
                        }
                        val extraEmbedded = embeddedTextTracks.filter { emb ->
                            externalTracks.none { ext -> ext.id == emb.id }
                        }
                        if (extraEmbedded.isNotEmpty()) {
                            item(key = "hdr_embedded_cc") {
                                Text(
                                    text = "Embedded Captions",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                                )
                            }
                            items(extraEmbedded, key = { "emb_${it.groupIndex}_${it.trackIndex}" }) { emb ->
                                ListItem(
                                    headlineContent = { Text(emb.label) },
                                    supportingContent = {
                                        if (emb.language.isNotBlank()) Text(emb.language.uppercase(Locale.US))
                                    },
                                    trailingContent = {
                                        if (emb.selected) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = "Selected",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier.clickable {
                                        val group = currentTracksSnapshot.groups.getOrNull(emb.groupIndex)
                                        if (group != null) {
                                            val override = TrackSelectionOverride(group.mediaTrackGroup, emb.trackIndex)
                                            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                .buildUpon()
                                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                                .setOverrideForType(override)
                                                .build()
                                        }
                                        activeSheet = null
                                    }
                                )
                            }
                        }
                    }
                }

                PlayerSheet.SPEED -> {
                    val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
                    Text(
                        text = "Playback Speed",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                        items(speeds) { speed ->
                            val selected = kotlin.math.abs(state.playbackSpeed - speed) < 0.01f
                            ListItem(
                                headlineContent = { Text("${speed}x" + if (speed == 1.0f) " (Normal)" else "") },
                                trailingContent = {
                                    if (selected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    viewModel.selectPlaybackSpeed(speed)
                                    activeSheet = null
                                }
                            )
                        }
                    }
                }

                PlayerSheet.ROUTING -> {
                    Text(
                        text = "Stream Routing Mode",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                        items(StreamRoutingMode.entries) { mode ->
                            val selected = state.routingMode == mode
                            ListItem(
                                headlineContent = { Text(mode.label) },
                                supportingContent = { Text(mode.subtitle) },
                                trailingContent = {
                                    if (selected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Selected",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    viewModel.selectRoutingMode(mode, exoPlayer.currentPosition)
                                    activeSheet = null
                                }
                            )
                        }
                    }
                }

                PlayerSheet.EPISODES -> {
                    Text(
                        text = "Season ${state.seasonNumber} Episodes",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    )
                    LazyColumn(modifier = Modifier.padding(bottom = 24.dp)) {
                        items(state.seasonEpisodes, key = { "s${it.seasonNumber}_e${it.episodeNumber}" }) { ep ->
                            val selected = ep.seasonNumber == state.seasonNumber && ep.episodeNumber == state.episodeNumber
                            ListItem(
                                headlineContent = {
                                    Text(
                                        text = "E${ep.episodeNumber} · ${ep.title}",
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                trailingContent = {
                                    if (selected) {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = "Playing",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    if (!selected) {
                                        if (exoPlayer.duration > 0L) {
                                            viewModel.saveProgressCheckpoint(exoPlayer.currentPosition, exoPlayer.duration, force = true)
                                        }
                                        viewModel.playEpisode(ep.seasonNumber, ep.episodeNumber, ep.title)
                                    }
                                    activeSheet = null
                                }
                            )
                        }
                    }
                }

                null -> Unit
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun extractAudioTracks(tracks: Tracks): List<AudioTrackOption> {
    val result = mutableListOf<AudioTrackOption>()
    tracks.groups.forEachIndexed { groupIdx, group ->
        if (group.type == C.TRACK_TYPE_AUDIO && group.isSupported) {
            for (trackIdx in 0 until group.length) {
                if (!group.isTrackSupported(trackIdx)) continue
                val fmt = group.getTrackFormat(trackIdx)
                val lang = fmt.language.orEmpty()
                val label = fmt.label?.takeIf { it.isNotBlank() }
                    ?: lang.takeIf { it.isNotBlank() }?.let { Locale.forLanguageTag(it).displayLanguage }
                    ?: "Audio Track ${result.size + 1}"
                result.add(
                    AudioTrackOption(
                        id = fmt.id ?: "audio_${groupIdx}_$trackIdx",
                        label = label,
                        language = lang,
                        groupIndex = groupIdx,
                        trackIndex = trackIdx,
                        selected = group.isTrackSelected(trackIdx)
                    )
                )
            }
        }
    }
    return result
}

@OptIn(UnstableApi::class)
private fun extractEmbeddedTextTracks(tracks: Tracks): List<EmbeddedTextTrackOption> {
    val result = mutableListOf<EmbeddedTextTrackOption>()
    tracks.groups.forEachIndexed { groupIdx, group ->
        if (group.type == C.TRACK_TYPE_TEXT && group.isSupported) {
            for (trackIdx in 0 until group.length) {
                if (!group.isTrackSupported(trackIdx)) continue
                val fmt = group.getTrackFormat(trackIdx)
                val lang = fmt.language.orEmpty()
                val label = fmt.label?.takeIf { it.isNotBlank() }
                    ?: lang.takeIf { it.isNotBlank() }?.let { Locale.forLanguageTag(it).displayLanguage }
                    ?: "Caption ${result.size + 1}"
                result.add(
                    EmbeddedTextTrackOption(
                        id = fmt.id ?: "text_${groupIdx}_$trackIdx",
                        label = label,
                        language = lang,
                        groupIndex = groupIdx,
                        trackIndex = trackIdx,
                        selected = group.isTrackSelected(trackIdx)
                    )
                )
            }
        }
    }
    return result
}

@Composable
private fun PlayerControlAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    testTag: String
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .testTag(testTag)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.9f),
            maxLines = 1
        )
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
