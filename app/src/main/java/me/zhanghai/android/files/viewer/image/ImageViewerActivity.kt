/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.os.Build
import android.os.Parcelable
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.request.ImageRequest
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.fileProviderPath
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.ConfirmationDialog
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.MediaViewerSystemUiEffect
import me.zhanghai.android.files.ui.MediaViewerTopAppBar
import me.zhanghai.android.files.ui.MenuDivider
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.depthPageTransition
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.createSendImageIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.files.viewer.common.ViewerInput
import java.io.File
import java.io.FileInputStream
import java.io.IOException

class ImageViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val paths = remember(intent) {
            intent.extraPathList.ifEmpty {
                listOfNotNull(
                    intent.extraPath ?: intent.data?.let { uri ->
                        runCatching { uri.fileProviderPath }.getOrNull()
                    }
                )
            }
        }
        if (paths.isEmpty()) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        ImageViewerScreen(paths, intent.getIntExtra(EXTRA_POSITION, 0).coerceIn(paths.indices))
    }

    companion object {
        private val EXTRA_POSITION = "${ImageViewerActivity::class.java.name}.extra.POSITION"

        fun putExtras(intent: Intent, paths: List<Path>, position: Int) {
            // All extra put here must be framework classes, or we may crash the resolver activity.
            intent.extraPathList = paths
            intent.putExtra(EXTRA_POSITION, position)
        }
    }
}

@Parcelize
private class PathList(val paths: @WriteWith<ParcelableListParceler> List<Path>) : Parcelable

@Composable
private fun ImageViewerScreen(initialPaths: List<Path>, initialPosition: Int) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var pathList by rememberSaveable { mutableStateOf(PathList(initialPaths)) }
    val paths = pathList.paths
    val pagerState = rememberPagerState(initialPage = initialPosition) { paths.size }
    var isSystemUiShown by rememberSaveable { mutableStateOf(true) }
    var pathToDelete by remember { mutableStateOf<Path?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    MediaViewerSystemUiEffect(isSystemUiShown)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // A remote's left and right keys go to the previous and next images.
            .focusRequester(focusRequester)
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) {
                    return@onKeyEvent false
                }
                val page = when (it.key) {
                    Key.DirectionLeft -> pagerState.currentPage - 1
                    Key.DirectionRight -> pagerState.currentPage + 1
                    else -> return@onKeyEvent false
                }
                if (page in paths.indices) {
                    coroutineScope.launch { pagerState.animateScrollToPage(page) }
                }
                true
            }
            .focusable()
    ) {
        val useDepthTransition by Settings.IMAGE_PAGER_DEPTH_TRANSITION.flow.collectAsStateWithLifecycle()
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            pageSpacing = if (useDepthTransition) 0.dp else 16.dp,
            beyondViewportPageCount = 1,
            key = { paths[it] }
        ) { page ->
            ImageViewerPage(
                path = paths[page],
                // Pages on the right are drawn behind the current one in cover/depth mode.
                modifier = if (useDepthTransition) {
                    Modifier
                        .zIndex(-page.toFloat())
                        .depthPageTransition(pagerState, page)
                } else {
                    Modifier
                },
                onClick = { isSystemUiShown = !isSystemUiShown }
            )
        }
        AnimatedVisibility(
            visible = isSystemUiShown,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it }
        ) {
            val currentPath = paths[pagerState.currentPage.coerceIn(paths.indices)]
            MediaViewerTopAppBar(
                title = currentPath.fileName.toString(),
                subtitle = if (paths.size > 1) {
                    stringResource(
                        R.string.image_viewer_subtitle_format, pagerState.currentPage + 1,
                        paths.size
                    )
                } else {
                    null
                },
                actions = {
                    ActionButton(
                        R.drawable.screen_rotation_icon_white_24dp,
                        stringResource(R.string.viewer_toggle_orientation)
                    ) {
                        activity?.requestedOrientation = if (isLandscape) {
                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    }
                    OverflowMenu { dismiss ->
                        MenuItem(
                            iconRes = null,
                            title = stringResource(
                                if (useDepthTransition) {
                                    R.string.image_pager_switch_to_slide
                                } else {
                                    R.string.image_pager_switch_to_cover
                                }
                            )
                        ) {
                            dismiss()
                            Settings.IMAGE_PAGER_DEPTH_TRANSITION.putValue(!useDepthTransition)
                        }
                        MenuItem(
                            R.drawable.share_icon_control_normal_24dp,
                            stringResource(R.string.share)
                        ) {
                            dismiss()
                            val intent = currentPath.fileProviderUri.createSendImageIntent()
                                .apply { extraPath = currentPath }
                                .withChooser()
                            context.startActivitySafe(intent)
                        }
                        if (!currentPath.fileSystem.isReadOnly) {
                            MenuDivider()
                            MenuItem(
                                R.drawable.delete_icon_control_normal_24dp,
                                stringResource(R.string.delete)
                            ) {
                                dismiss()
                                pathToDelete = currentPath
                            }
                        }
                    }
                }
            )
        }
    }
    LaunchedEffect(focusRequester) { focusRequester.requestFocus() }

    val path = pathToDelete
    if (path != null) {
        ConfirmationDialog(
            text = stringResource(R.string.image_viewer_delete_message_format, path.fileName),
            onConfirm = {
                try {
                    path.delete()
                } catch (e: IOException) {
                    e.printStackTrace()
                    context.showToast(e.toString())
                    return@ConfirmationDialog
                }
                val remainingPaths = paths - path
                if (remainingPaths.isEmpty()) {
                    activity?.finish()
                } else {
                    pathList = PathList(remainingPaths)
                }
            },
            onDismissRequest = { pathToDelete = null }
        )
    }
}

private sealed interface PreparedImage {
    data object Loading : PreparedImage
    data class Ready(val model: Any, val handle: ViewerInput.LocalFileHandle?) : PreparedImage
    data object Error : PreparedImage
}

private const val SUBSAMPLE_MIN_DIMENSION = 3072
private const val BITMAP_FALLBACK_MAX_DIMENSION = 4096

@Composable
private fun ImageViewerPage(path: Path, modifier: Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    var prepared by remember(path) { mutableStateOf<PreparedImage>(PreparedImage.Loading) }
    var hasCoilError by remember(path) { mutableStateOf(false) }
    val zoomableImageState = rememberZoomableImageState()

    LaunchedEffect(path) {
        prepared = PreparedImage.Loading
        hasCoilError = false
        prepared = withContext(Dispatchers.IO) {
            prepareImageForDisplay(context, path)
        }
    }

    DisposableEffect(prepared) {
        val handle = (prepared as? PreparedImage.Ready)?.handle
        onDispose {
            handle?.close()
        }
    }

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (val state = prepared) {
            PreparedImage.Loading -> CircularProgressIndicator()
            PreparedImage.Error -> MediaViewerError()
            is PreparedImage.Ready -> {
                if (hasCoilError) {
                    MediaViewerError()
                } else {
                    val request = remember(context, state.model) {
                        ImageRequest.Builder(context)
                            .data(state.model)
                            .listener(
                                onError = { _, result ->
                                    result.throwable.printStackTrace()
                                    hasCoilError = true
                                }
                            )
                            .build()
                    }
                    ZoomableAsyncImage(
                        model = request,
                        contentDescription = path.fileName.toString(),
                        modifier = Modifier.fillMaxSize(),
                        state = zoomableImageState,
                        onClick = { onClick() }
                    )
                    if (!zoomableImageState.isImageDisplayed) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }
}

/**
 * Prepares a local or remote image for fast, reliable display in [ZoomableAsyncImage]:
 * 1. Local Linux paths are read directly without going through FileProvider/FUSE; remote or
 *    archive images are streamed once into a temporary cache file (avoiding hundreds of tiny
 *    HTTP Range requests through ProxyFileDescriptorCallback).
 * 2. Animated / vector formats (GIF, SVG, animated WebP) are passed directly as [File] to Coil.
 * 3. Very large static images (>3072 px) are verified against [BitmapRegionDecoder] first so
 *    Telephoto sub-sampling never silently stalls on interlaced/16-bit/quirky PNGs.
 * 4. Standard-size static images and any image rejected by [BitmapRegionDecoder] are decoded
 *    directly into a hardware-safe [Bitmap] via [ImageDecoder] / [BitmapFactory].
 */
private suspend fun prepareImageForDisplay(
    context: android.content.Context,
    path: Path
): PreparedImage {
    val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
    val handle = try {
        ViewerInput.materializeToFile(context, path, null, ext.ifEmpty { null })
    } catch (e: Exception) {
        e.printStackTrace()
        return PreparedImage.Error
    }

    val file = handle.file
    if (!file.exists() || file.length() <= 0L) {
        handle.close()
        return PreparedImage.Error
    }

    // Preserve animation and vector fidelity for GIF / SVG / WebP.
    if (ext == "gif" || ext == "svg" || ext == "webp") {
        return PreparedImage.Ready(file, handle)
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight

    // Only delegate to Telephoto's BitmapRegionDecoder sub-sampling when the image is genuinely
    // huge AND BitmapRegionDecoder actually supports this file (interlaced/16-bit PNGs often fail).
    if (maxOf(width, height) > SUBSAMPLE_MIN_DIMENSION && supportsRegionDecoding(file)) {
        return PreparedImage.Ready(file, handle)
    }

    val bitmap = decodeSafeBitmap(file, width, height)
    if (bitmap != null) {
        // Temp cache file is no longer needed once decoded into Bitmap.
        handle.close()
        return PreparedImage.Ready(bitmap, null)
    }

    // Last resort: let Coil's own decoders (e.g. HEIF/AVIF/SVG-with-wrong-ext) try the File.
    return PreparedImage.Ready(file, handle)
}

@Suppress("DEPRECATION")
private fun supportsRegionDecoding(file: File): Boolean =
    try {
        FileInputStream(file).use { input ->
            val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(input)
            } else {
                BitmapRegionDecoder.newInstance(input, false)
            }
            if (decoder != null) {
                val ok = decoder.width > 0 && decoder.height > 0
                decoder.recycle()
                ok
            } else {
                false
            }
        }
    } catch (_: Throwable) {
        false
    }

private fun decodeSafeBitmap(file: File, width: Int, height: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val decoded = runCatching {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val maxDim = maxOf(w, h)
                if (maxDim > BITMAP_FALLBACK_MAX_DIMENSION) {
                    val scale = BITMAP_FALLBACK_MAX_DIMENSION.toFloat() / maxDim
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1)
                    )
                }
            }
        }.getOrNull()
        if (decoded != null) return decoded
    }

    return runCatching {
        var sampleSize = 1
        val maxDim = maxOf(width, height)
        while (maxDim > 0 && maxDim / sampleSize > BITMAP_FALLBACK_MAX_DIMENSION) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(file.path, opts)
    }.getOrNull()
}
