/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.video

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.MediaViewerSystemUiEffect
import me.zhanghai.android.files.ui.MediaViewerTopAppBar
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.isTelevision
import me.zhanghai.android.files.viewer.common.ViewerInput

/** Plays a video opened from the files or from another app, like the player of the gallery. */
class VideoPlayerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val uri = intent.data
        val path = intent.extraPath
        if (uri == null && path == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        if (path != null && path.isArchivePath) {
            ArchiveVideoPlayerScreen(path, uri)
        } else if (uri != null) {
            VideoPlayerScreen(uri, path?.fileName?.toString())
        }
    }
}

private sealed interface PreparedArchiveVideo {
    data object Loading : PreparedArchiveVideo
    data class Ready(val uri: Uri, val handle: ViewerInput.LocalFileHandle) : PreparedArchiveVideo
    data object Error : PreparedArchiveVideo
}

@Composable
private fun ArchiveVideoPlayerScreen(path: Path, fallbackUri: Uri?) {
    val context = LocalContext.current
    var state by remember(path) { mutableStateOf<PreparedArchiveVideo>(PreparedArchiveVideo.Loading) }
    LaunchedEffect(path) {
        state = PreparedArchiveVideo.Loading
        state = try {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val handle = ViewerInput.materializeToFile(context, path, fallbackUri, ext.ifEmpty { "mp4" })
            PreparedArchiveVideo.Ready(Uri.fromFile(handle.file), handle)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            PreparedArchiveVideo.Error
        }
    }
    DisposableEffect(state) {
        val handle = (state as? PreparedArchiveVideo.Ready)?.handle
        onDispose { handle?.close() }
    }
    when (val current = state) {
        PreparedArchiveVideo.Loading -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
        PreparedArchiveVideo.Error -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                MediaViewerError()
            }
        }
        is PreparedArchiveVideo.Ready -> {
            VideoPlayerScreen(current.uri, path.fileName?.toString())
        }
    }
}

// How far the left and right keys of a remote move in the video.
private const val SEEK_INCREMENT_MILLIS = 10_000L

@Composable
private fun VideoPlayerScreen(uri: Uri, fileName: String?) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val title by produceState(fileName ?: uri.lastPathSegment.orEmpty(), context, uri) {
        if (fileName == null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }
    val player = rememberVideoPlayer(uri)
    // On a TV, the bars are hidden while playing, and only there to tell where the video is.
    val isTelevision = remember(context) { context.isTelevision }
    var isUiShown by rememberSaveable { mutableStateOf(!isTelevision) }
    val focusRequester = remember { FocusRequester() }
    // Only intercept Back when we explicitly forced landscape from portrait; on naturally
    // landscape tablets, UNSPECIFIED stays landscape and Back should exit immediately.
    var isForcedLandscape by rememberSaveable { mutableStateOf(false) }
    val toggleOrientation = {
        if (isForcedLandscape) {
            isForcedLandscape = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else if (isLandscape) {
            activity?.requestedOrientation = if (activity?.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT) {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        } else {
            isForcedLandscape = true
            isUiShown = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }
    MediaViewerSystemUiEffect(isUiShown)
    BackHandler(enabled = isForcedLandscape) {
        isForcedLandscape = false
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) {
                    return@onKeyEvent false
                }
                when (it.key) {
                    // A remote's center key plays or pauses the video, with the bars shown while
                    // paused on a TV.
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.MediaPlayPause -> {
                        player.playOrPause()
                        if (isTelevision) {
                            isUiShown = !player.playWhenReady
                        }
                    }
                    // Its left and right keys go back and forth in the video.
                    Key.DirectionLeft, Key.DirectionRight -> {
                        val increment = if (it.key == Key.DirectionLeft) {
                            -SEEK_INCREMENT_MILLIS
                        } else {
                            SEEK_INCREMENT_MILLIS
                        }
                        player.seekTo(player.currentPosition + increment)
                    }
                    // Nothing else is focused on a TV.
                    Key.DirectionUp, Key.DirectionDown -> if (!isTelevision) {
                        return@onKeyEvent false
                    }
                    else -> return@onKeyEvent false
                }
                true
            }
            .focusable()
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            VideoPlayer(
                player = player,
                isControlsShown = isUiShown,
                controlsBottomPadding = 8.dp,
                shutter = {},
                onSingleTap = { isUiShown = !isUiShown },
                onAutoHideControls = { isUiShown = false },
                enableHorizontalSeekGesture = true,
                useSurfaceView = true,
                onToggleOrientation = toggleOrientation
            )
        }
        AnimatedVisibility(
            visible = isUiShown,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it }
        ) {
            MediaViewerTopAppBar(title = title, subtitle = null, actions = {})
        }
    }
    LaunchedEffect(focusRequester) { focusRequester.requestFocus() }
}
