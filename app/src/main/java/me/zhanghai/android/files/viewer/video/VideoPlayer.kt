/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.video

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import androidx.media3.ui.compose.state.rememberPlayPauseButtonState
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval
import kotlinx.coroutines.delay
import me.zhanghai.android.files.R
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.formatDuration
import kotlin.math.abs
import kotlin.math.roundToInt

private const val PROGRESS_TICK_INTERVAL_MILLIS = 200L
private const val AUTO_HIDE_CONTROLS_DELAY_MILLIS = 3500L

private sealed interface PlayerGestureHud {
    data class Seek(val targetMs: Long, val durationMs: Long, val deltaMs: Long) : PlayerGestureHud
    data class Level(val isBrightness: Boolean, val fraction: Float) : PlayerGestureHud
    data class QuickAction(val label: String) : PlayerGestureHud
    data object SpeedBoost : PlayerGestureHud
}

/** A player of [uri], which plays it from the start, and pauses when leaving the app. */
@Composable
fun rememberVideoPlayer(uri: Uri): ExoPlayer {
    val context = LocalContext.current
    val player = remember(context, uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            playWhenReady = Settings.VIDEO_AUTO_PLAY.value
            repeatMode = if (Settings.VIDEO_LOOP.value) {
                Player.REPEAT_MODE_ONE
            } else {
                Player.REPEAT_MODE_OFF
            }
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause() } }
    return player
}

// Like the play and pause button, from the start again once ended.
@androidx.annotation.OptIn(UnstableApi::class)
fun ExoPlayer.playOrPause() {
    Util.handlePlayPauseButtonAction(this)
}

/**
 * Minimalist, gesture-driven video player shared by standalone playback and gallery viewing.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun VideoPlayer(
    player: ExoPlayer,
    isControlsShown: Boolean,
    controlsBottomPadding: Dp,
    shutter: @Composable () -> Unit,
    onSingleTap: () -> Unit = {},
    onAutoHideControls: (() -> Unit)? = null,
    enableHorizontalSeekGesture: Boolean = true,
    useSurfaceView: Boolean = false,
    onToggleOrientation: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var hasError by remember(player) { mutableStateOf(player.playerError != null) }
    var isPlaying by remember(player) { mutableStateOf(player.isPlaying) }
    var isFirstFrameRendered by remember(player) { mutableStateOf(false) }
    var videoAspectRatio by remember(player) {
        mutableStateOf(
            player.videoSize.let { size ->
                if (size.width > 0 && size.height > 0) {
                    (size.width * size.pixelWidthHeightRatio) / size.height.toFloat()
                } else {
                    null
                }
            }
        )
    }
    var playbackSpeed by remember(player) { mutableFloatStateOf(1f) }
    var scaleModeIndex by remember(player) { mutableIntStateOf(0) }
    var isLooping by remember(player) {
        mutableStateOf(player.repeatMode == Player.REPEAT_MODE_ONE)
    }
    var isUserInteracting by remember { mutableStateOf(false) }
    var hudState by remember { mutableStateOf<PlayerGestureHud?>(null) }
    var transientHudNonce by remember { mutableIntStateOf(0) }

    val latestOnSingleTap by rememberUpdatedState(onSingleTap)
    val latestOnAutoHide by rememberUpdatedState(onAutoHideControls)
    val latestEnableHorizontalSeek by rememberUpdatedState(enableHorizontalSeekGesture)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)

    val contentScale = when (scaleModeIndex) {
        1 -> ContentScale.Crop
        2 -> ContentScale.FillBounds
        else -> ContentScale.Fit
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerErrorChanged(error: PlaybackException?) {
                hasError = error != null
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                isLooping = repeatMode == Player.REPEAT_MODE_ONE
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspectRatio =
                        (videoSize.width * videoSize.pixelWidthHeightRatio) /
                        videoSize.height.toFloat()
                }
            }

            override fun onRenderedFirstFrame() {
                isFirstFrameRendered = true
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Auto-hide controls after inactivity while actively playing.
    LaunchedEffect(isControlsShown, isPlaying, isUserInteracting) {
        if (isControlsShown && isPlaying && !isUserInteracting && latestOnAutoHide != null) {
            delay(AUTO_HIDE_CONTROLS_DELAY_MILLIS)
            latestOnAutoHide?.invoke()
        }
    }

    // Auto-dismiss transient double-tap HUDs.
    LaunchedEffect(transientHudNonce) {
        if (transientHudNonce > 0) {
            delay(850L)
            if (hudState is PlayerGestureHud.QuickAction) {
                hudState = null
            }
        }
    }

    val brightnessLabel = stringResource(R.string.video_player_brightness)
    val volumeLabel = stringResource(R.string.video_player_volume)
    val speed2xLabel = stringResource(R.string.video_player_speed_2x_hint)
    val loopOnLabel = stringResource(R.string.video_player_loop_on)
    val loopOffLabel = stringResource(R.string.video_player_loop_off)

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val ratio = videoAspectRatio
        val frameModifier = if (scaleModeIndex == 0 && ratio != null && ratio > 0f) {
            Modifier.aspectRatio(ratio)
        } else {
            Modifier.fillMaxSize()
        }
        // Constrain Fit frame to the video's true aspect ratio so TextureView doesn't flash-stretch
        // across the whole portrait screen on the first decoded frame.
        ContentFrame(
            player = player,
            modifier = frameModifier,
            surfaceType = if (useSurfaceView) {
                SURFACE_TYPE_SURFACE_VIEW
            } else {
                SURFACE_TYPE_TEXTURE_VIEW
            },
            contentScale = contentScale,
            shutter = {}
        )
        if (!hasError && (!isFirstFrameRendered || ratio == null)) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                shutter()
            }
        }

        // Gesture layer: tap, double-tap seek/pause, long-press 2x speed, horizontal seek,
        // and left/right vertical brightness & volume drags.
        if (!hasError) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(player, activity) {
                        var isSpeedBoostActive = false
                        detectTapGestures(
                            onTap = { latestOnSingleTap() },
                            onDoubleTap = { offset ->
                                val width = size.width.toFloat().coerceAtLeast(1f)
                                when {
                                    offset.x < width / 3f -> {
                                        val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                                        player.seekTo(target)
                                        hudState = PlayerGestureHud.QuickAction("« 10s")
                                        transientHudNonce++
                                    }
                                    offset.x > width * 2f / 3f -> {
                                        val duration = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                                        val target = (player.currentPosition + 10_000L).coerceAtMost(duration)
                                        player.seekTo(target)
                                        hudState = PlayerGestureHud.QuickAction("10s »")
                                        transientHudNonce++
                                    }
                                    else -> {
                                        player.playOrPause()
                                    }
                                }
                            },
                            onLongPress = {
                                if (player.isPlaying || player.playWhenReady) {
                                    isSpeedBoostActive = true
                                    isUserInteracting = true
                                    player.setPlaybackSpeed(2.0f)
                                    hudState = PlayerGestureHud.SpeedBoost
                                }
                            },
                            onPress = {
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    if (isSpeedBoostActive) {
                                        isSpeedBoostActive = false
                                        isUserInteracting = false
                                        player.setPlaybackSpeed(latestPlaybackSpeed)
                                        if (hudState is PlayerGestureHud.SpeedBoost) {
                                            hudState = null
                                        }
                                    }
                                }
                            }
                        )
                    }
                    .pointerInput(player, activity) {
                        val audioManager =
                            context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            .coerceAtLeast(1)
                        val touchSlop = viewConfiguration.touchSlop

                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var lockedMode = 0 // 0=undecided, 1=horizontal, 2=brightness, 3=volume
                            var totalDx = 0f
                            var totalDy = 0f
                            val width = size.width.toFloat().coerceAtLeast(1f)
                            val height = size.height.toFloat().coerceAtLeast(1f)
                            val isLeftHalf = down.position.x < width / 2f

                            val startPositionMs = player.currentPosition.coerceAtLeast(0L)
                            val durationMs = player.duration.coerceAtLeast(0L)
                            var seekTargetMs = startPositionMs

                            val window = activity?.window
                            val initialBrightness = window?.attributes?.screenBrightness
                                ?.takeIf { it in 0.01f..1f }
                                ?: runCatching {
                                    AndroidSettings.System.getInt(
                                        context.contentResolver,
                                        AndroidSettings.System.SCREEN_BRIGHTNESS
                                    ) / 255f
                                }.getOrDefault(0.5f).coerceIn(0.05f, 1f)
                            var currentBrightness = initialBrightness

                            val initialVolume =
                                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                    .toFloat() / maxVolume.toFloat()
                            var currentVolume = initialVolume
                            var lastAppliedVolumeInt = -1

                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.changes.count { it.pressed } > 1) {
                                    break
                                }
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    if (lockedMode == 1 && durationMs > 0L) {
                                        player.seekTo(seekTargetMs)
                                    }
                                    if (lockedMode != 0) {
                                        isUserInteracting = false
                                        hudState = null
                                    }
                                    break
                                }

                                val dx = change.position.x - change.previousPosition.x
                                val dy = change.position.y - change.previousPosition.y
                                totalDx += dx
                                totalDy += dy

                                if (lockedMode == 0) {
                                    if (abs(totalDx) > touchSlop && abs(totalDx) > abs(totalDy)) {
                                        if (latestEnableHorizontalSeek && durationMs > 0L) {
                                            lockedMode = 1
                                            isUserInteracting = true
                                        } else {
                                            // Yield horizontal drag to parent (e.g. gallery pager).
                                            break
                                        }
                                    } else if (abs(totalDy) > touchSlop && abs(totalDy) >= abs(totalDx)) {
                                        lockedMode = if (isLeftHalf) 2 else 3
                                        isUserInteracting = true
                                    }
                                }

                                when (lockedMode) {
                                    1 -> {
                                        change.consume()
                                        val spanMs = durationMs.coerceAtMost(120_000L).coerceAtLeast(30_000L)
                                        val deltaMs = ((totalDx / width) * spanMs).toLong()
                                        seekTargetMs = (startPositionMs + deltaMs).coerceIn(0L, durationMs)
                                        hudState = PlayerGestureHud.Seek(
                                            targetMs = seekTargetMs,
                                            durationMs = durationMs,
                                            deltaMs = seekTargetMs - startPositionMs
                                        )
                                    }
                                    2 -> {
                                        change.consume()
                                        currentBrightness =
                                            (currentBrightness - (dy / (height * 0.65f)))
                                                .coerceIn(0.01f, 1f)
                                        if (window != null) {
                                            val attrs = window.attributes
                                            attrs.screenBrightness = currentBrightness
                                            window.attributes = attrs
                                        }
                                        hudState = PlayerGestureHud.Level(
                                            isBrightness = true,
                                            fraction = currentBrightness
                                        )
                                    }
                                    3 -> {
                                        change.consume()
                                        currentVolume =
                                            (currentVolume - (dy / (height * 0.65f)))
                                                .coerceIn(0f, 1f)
                                        val targetVolInt =
                                            (currentVolume * maxVolume).roundToInt().coerceIn(0, maxVolume)
                                        if (targetVolInt != lastAppliedVolumeInt) {
                                            lastAppliedVolumeInt = targetVolInt
                                            audioManager.setStreamVolume(
                                                AudioManager.STREAM_MUSIC,
                                                targetVolInt,
                                                0
                                            )
                                        }
                                        hudState = PlayerGestureHud.Level(
                                            isBrightness = false,
                                            fraction = currentVolume
                                        )
                                    }
                                }
                            }
                        }
                    }
            )
        }

        if (hasError) {
            MediaViewerError()
        } else {
            // Minimal floating HUD for gesture feedback.
            hudState?.let { hud ->
                GestureHudPill(
                    hud = hud,
                    brightnessLabel = brightnessLabel,
                    volumeLabel = volumeLabel,
                    speed2xLabel = speed2xLabel,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 84.dp)
                )
            }

            AnimatedVisibility(
                visible = isControlsShown,
                modifier = Modifier.fillMaxSize(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                VideoControls(
                    player = player,
                    bottomPadding = controlsBottomPadding,
                    playbackSpeed = playbackSpeed,
                    onCycleSpeed = {
                        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                        val next = speeds[(speeds.indexOf(playbackSpeed) + 1) % speeds.size]
                        playbackSpeed = next
                        player.setPlaybackSpeed(next)
                    },
                    scaleLabel = when (scaleModeIndex) {
                        1 -> stringResource(R.string.video_player_scale_crop)
                        2 -> stringResource(R.string.video_player_scale_fill)
                        else -> stringResource(R.string.video_player_scale_fit)
                    },
                    onCycleScale = { scaleModeIndex = (scaleModeIndex + 1) % 3 },
                    isLooping = isLooping,
                    onToggleLoop = {
                        val next = !isLooping
                        isLooping = next
                        Settings.VIDEO_LOOP.putValue(next)
                        player.repeatMode = if (next) {
                            Player.REPEAT_MODE_ONE
                        } else {
                            Player.REPEAT_MODE_OFF
                        }
                        if (next && player.playbackState == Player.STATE_ENDED) {
                            player.seekTo(0)
                            player.play()
                        }
                        hudState = PlayerGestureHud.QuickAction(
                            if (next) loopOnLabel else loopOffLabel
                        )
                        transientHudNonce++
                    },
                    onToggleOrientation = onToggleOrientation,
                    onSeekingChange = { seeking -> isUserInteracting = seeking }
                )
            }
        }
    }
}

@Composable
private fun GestureHudPill(
    hud: PlayerGestureHud,
    brightnessLabel: String,
    volumeLabel: String,
    speed2xLabel: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = Color.Black.copy(alpha = 0.68f),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.16f))
    ) {
        when (hud) {
            is PlayerGestureHud.QuickAction -> {
                Text(
                    text = hud.label,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            is PlayerGestureHud.SpeedBoost -> {
                Text(
                    text = speed2xLabel,
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            is PlayerGestureHud.Seek -> {
                val sign = if (hud.deltaMs >= 0) "+" else "-"
                val deltaSec = abs(hud.deltaMs) / 1000L
                Text(
                    text = "${formatDuration(hud.targetMs)} / ${formatDuration(hud.durationMs)}  ($sign${deltaSec}s)",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            is PlayerGestureHud.Level -> {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = if (hud.isBrightness) brightnessLabel else volumeLabel,
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                    LinearProgressIndicator(
                        progress = { hud.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .width(84.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.28f)
                    )
                    Text(
                        text = "${(hud.fraction * 100).roundToInt()}%",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                    )
                }
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoControls(
    player: ExoPlayer,
    bottomPadding: Dp,
    playbackSpeed: Float,
    onCycleSpeed: () -> Unit,
    scaleLabel: String,
    onCycleScale: () -> Unit,
    isLooping: Boolean,
    onToggleLoop: () -> Unit,
    onToggleOrientation: (() -> Unit)?,
    onSeekingChange: (Boolean) -> Unit
) {
    val playPauseState = rememberPlayPauseButtonState(player)
    val progressState = rememberProgressStateWithTickInterval(player, PROGRESS_TICK_INTERVAL_MILLIS)
    val durationMs = progressState.durationMs.coerceAtLeast(0L)
    var seekFraction by remember { mutableStateOf<Float?>(null) }
    val positionFraction = if (durationMs > 0L) {
        (progressState.currentPositionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val bufferedFraction = if (durationMs > 0L) {
        (player.bufferedPosition.toFloat() / durationMs).coerceIn(0f, 1f)
    } else {
        0f
    }
    val activeFraction = seekFraction ?: positionFraction
    val displayPositionMs = (activeFraction * durationMs).toLong()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.48f),
                            Color.Black.copy(alpha = 0.82f)
                        )
                    )
                )
                .windowInsetsPadding(WindowInsets.navigationBars)
                .windowInsetsPadding(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                )
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 28.dp,
                    bottom = bottomPadding + 8.dp
                )
        ) {
            SlimVideoSeekBar(
                fraction = activeFraction,
                bufferedFraction = bufferedFraction,
                isDragging = seekFraction != null,
                onSeekFractionChange = { newFraction ->
                    if (seekFraction == null) onSeekingChange(true)
                    seekFraction = newFraction
                },
                onSeekCommit = {
                    seekFraction?.let { player.seekTo((it * durationMs).toLong()) }
                    seekFraction = null
                    onSeekingChange(false)
                }
            )
            Spacer(modifier = Modifier.height(2.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = playPauseState::onClick,
                    modifier = Modifier.size(36.dp),
                    enabled = playPauseState.isEnabled
                ) {
                    Icon(
                        painter = painterResource(
                            if (playPauseState.showPlay) {
                                R.drawable.play_icon_white_24dp
                            } else {
                                R.drawable.pause_icon_white_24dp
                            }
                        ),
                        contentDescription = stringResource(
                            if (playPauseState.showPlay) R.string.play else R.string.pause
                        ),
                        modifier = Modifier.size(24.dp),
                        tint = Color.White
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = formatDuration(displayPositionMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFeatureSettings = "tnum",
                        fontWeight = FontWeight.Medium
                    )
                )
                Text(
                    text = " / ${formatDuration(durationMs)}",
                    color = Color.White.copy(alpha = 0.68f),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                )
                Spacer(modifier = Modifier.weight(1f))
                CompactBarChip(text = "${playbackSpeed}x", onClick = onCycleSpeed)
                Spacer(modifier = Modifier.width(4.dp))
                CompactBarChip(text = scaleLabel, onClick = onCycleScale)
                Spacer(modifier = Modifier.width(2.dp))
                IconButton(
                    onClick = onToggleLoop,
                    modifier = Modifier
                        .size(36.dp)
                        .then(
                            if (isLooping) {
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.White.copy(alpha = 0.22f))
                            } else {
                                Modifier
                            }
                        )
                ) {
                    Icon(
                        painter = painterResource(R.drawable.repeat_one_icon_white_24dp),
                        contentDescription = stringResource(R.string.video_player_loop_single),
                        modifier = Modifier.size(20.dp),
                        tint = if (isLooping) Color.White else Color.White.copy(alpha = 0.5f)
                    )
                }
                if (onToggleOrientation != null) {
                    Spacer(modifier = Modifier.width(2.dp))
                    IconButton(
                        onClick = onToggleOrientation,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.screen_rotation_icon_white_24dp),
                            contentDescription = stringResource(R.string.viewer_toggle_orientation),
                            modifier = Modifier.size(20.dp),
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactBarChip(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.92f),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
        )
    }
}

@Composable
private fun SlimVideoSeekBar(
    fraction: Float,
    bufferedFraction: Float,
    isDragging: Boolean,
    onSeekFractionChange: (Float) -> Unit,
    onSeekCommit: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    down.consume()
                    onSeekFractionChange((down.position.x / width).coerceIn(0f, 1f))
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            onSeekCommit()
                            break
                        }
                        change.consume()
                        onSeekFractionChange((change.position.x / width).coerceIn(0f, 1f))
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(16.dp)
        ) {
            val cy = size.height / 2f
            val trackHeight = if (isDragging) 4.5.dp.toPx() else 3.dp.toPx()
            val thumbRadius = if (isDragging) 7.5.dp.toPx() else 5.5.dp.toPx()
            val startX = thumbRadius
            val endX = (size.width - thumbRadius).coerceAtLeast(startX)
            val span = endX - startX

            drawLine(
                color = Color.White.copy(alpha = 0.28f),
                start = Offset(startX, cy),
                end = Offset(endX, cy),
                strokeWidth = trackHeight,
                cap = StrokeCap.Round
            )
            if (bufferedFraction > 0f) {
                drawLine(
                    color = Color.White.copy(alpha = 0.48f),
                    start = Offset(startX, cy),
                    end = Offset(startX + span * bufferedFraction.coerceIn(0f, 1f), cy),
                    strokeWidth = trackHeight,
                    cap = StrokeCap.Round
                )
            }
            val thumbX = startX + span * fraction.coerceIn(0f, 1f)
            drawLine(
                color = Color.White,
                start = Offset(startX, cy),
                end = Offset(thumbX, cy),
                strokeWidth = trackHeight,
                cap = StrokeCap.Round
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = Offset(thumbX, cy)
            )
        }
    }
}
