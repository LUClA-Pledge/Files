/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.pdf

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.size.Size
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.applicationScope
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.MediaViewerSystemUiEffect
import me.zhanghai.android.files.ui.MediaViewerTopAppBar
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.RoundedDropdownMenu
import me.zhanghai.android.files.ui.TextFieldDialog
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.createSendStreamIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.isTelevision
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import kotlin.math.roundToInt

/** Shows a PDF opened from the files or from another app, page by page. */
class PdfViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val uri = intent.data
        if (uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        PdfViewerScreen(uri, intent.extraPath)
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun PdfViewerScreen(uri: Uri, path: Path?) {
    val context = LocalContext.current
    val initialProgress = remember(context, path, uri) {
        ReadingProgressStore.getPdfProgress(context, path, uri)
    }
    val nightMode by Settings.PDF_NIGHT_MODE.flow.collectAsState()
    val fileName = path?.fileName?.toString()
    val title by produceState(fileName ?: uri.lastPathSegment.orEmpty(), context, uri) {
        if (fileName == null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }
    val documentResult by produceState<Result<PdfDocument>?>(null, context, uri, path) {
        val result = try {
            Result.success(PdfDocument.open(context, uri, path))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
        value = result
        // Once the pages being drawn are done.
        awaitDispose { result.getOrNull()?.let { applicationScope.launch { it.close() } } }
    }
    val document = documentResult?.getOrNull()
    val pageCount = document?.pageCount ?: 0
    // Pages are either fit whole in the screen one at a time, or as wide as the screen one after
    // the other, like at first on a TV whose wide screen leaves a fit page small.
    var isFitWidth by rememberSaveable(path, uri) {
        mutableStateOf(initialProgress?.isFitWidth ?: context.isTelevision)
    }
    val pagerState = rememberPagerState { pageCount }
    val listState = rememberLazyListState()
    var hasRestoredProgress by rememberSaveable(path, uri) { mutableStateOf(false) }
    // The page in the middle of the screen when fit to its width.
    val listCurrentPage by remember(listState) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val center = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
            layoutInfo.visibleItemsInfo.lastOrNull { it.offset <= center }?.index
                ?: listState.firstVisibleItemIndex
        }
    }
    val currentPage = if (isFitWidth) listCurrentPage else pagerState.currentPage
    LaunchedEffect(document, pageCount) {
        if (document == null || pageCount <= 0 || hasRestoredProgress) {
            return@LaunchedEffect
        }
        val saved = initialProgress
        if (saved != null) {
            val targetPage = saved.page.coerceIn(0, pageCount - 1)
            if (isFitWidth) {
                listState.scrollToItem(targetPage, saved.scrollOffset.coerceAtLeast(0))
            } else {
                pagerState.scrollToPage(targetPage)
            }
        }
        hasRestoredProgress = true
    }
    LaunchedEffect(document, hasRestoredProgress, isFitWidth) {
        if (document == null || !hasRestoredProgress) {
            return@LaunchedEffect
        }
        snapshotFlow {
            Triple(
                currentPage,
                if (isFitWidth) listState.firstVisibleItemScrollOffset else 0,
                isFitWidth
            )
        }
            .distinctUntilChanged()
            .debounce(400L)
            .collect { (page, offset, fitWidth) ->
                ReadingProgressStore.savePdfProgress(context, path, uri, page, offset, fitWidth)
            }
    }
    val latestPage by rememberUpdatedState(currentPage)
    val latestOffset by rememberUpdatedState(
        if (isFitWidth) listState.firstVisibleItemScrollOffset else 0
    )
    val latestFitWidth by rememberUpdatedState(isFitWidth)
    DisposableEffect(document, hasRestoredProgress) {
        onDispose {
            if (document != null && hasRestoredProgress) {
                ReadingProgressStore.savePdfProgress(
                    context, path, uri, latestPage, latestOffset, latestFitWidth
                )
            }
        }
    }
    val density = LocalDensity.current
    var isSystemUiShown by rememberSaveable { mutableStateOf(true) }
    var isGoToPageDialogShown by rememberSaveable { mutableStateOf(false) }
    var isNightModeMenuShown by remember { mutableStateOf(false) }
    var isZooming by remember { mutableStateOf(false) }
    var zoomCommitCount by remember { mutableIntStateOf(0) }
    val coroutineScope = rememberCoroutineScope()
    val scrollToggleThresholdPx = with(density) { SCROLL_TOGGLE_THRESHOLD.roundToPx() }
    val pageSpacingPx = with(density) { WIDE_PAGE_SPACING.toPx() }
    // Auto-hide the PDF top bar on user downward scrolling, and reveal it when scrolling back up.
    // Ignores zoom compensation so pinching and double-tap zoom never toggle the bar.
    LaunchedEffect(listState, isFitWidth, scrollToggleThresholdPx, pageSpacingPx) {
        if (!isFitWidth) return@LaunchedEffect
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        var prevItemSize = listState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == prevIndex }?.size
        var accumulatedDelta = 0
        var lastCommitCount = zoomCommitCount
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val index = listState.firstVisibleItemIndex
            val offset = listState.firstVisibleItemScrollOffset
            val itemSize = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size
            ScrollObservation(
                index = index,
                offset = offset,
                itemSize = itemSize,
                isUserScrolling = listState.isScrollInProgress,
                isZooming = isZooming,
                commitCount = zoomCommitCount
            )
        }
            .collect { obs ->
                if (obs.isZooming || obs.commitCount != lastCommitCount || !obs.isUserScrolling) {
                    prevIndex = obs.index
                    prevOffset = obs.offset
                    prevItemSize = obs.itemSize
                    accumulatedDelta = 0
                    lastCommitCount = obs.commitCount
                    return@collect
                }
                if (obs.index == 0 && obs.offset < scrollToggleThresholdPx) {
                    accumulatedDelta = 0
                    isSystemUiShown = true
                    prevIndex = obs.index
                    prevOffset = obs.offset
                    prevItemSize = obs.itemSize
                    return@collect
                }
                val prevSize = prevItemSize
                val dy = when {
                    obs.index == prevIndex -> obs.offset - prevOffset
                    obs.index == prevIndex + 1 && prevSize != null ->
                        (prevSize + pageSpacingPx.roundToInt() - prevOffset) + obs.offset
                    obs.index == prevIndex - 1 && obs.itemSize != null ->
                        -(prevOffset + (obs.itemSize + pageSpacingPx.roundToInt() - obs.offset))
                    obs.index > prevIndex -> scrollToggleThresholdPx + 1
                    else -> -(scrollToggleThresholdPx + 1)
                }
                if ((dy > 0 && accumulatedDelta < 0) || (dy < 0 && accumulatedDelta > 0)) {
                    accumulatedDelta = 0
                }
                accumulatedDelta += dy
                when {
                    accumulatedDelta > scrollToggleThresholdPx -> {
                        accumulatedDelta = 0
                        isSystemUiShown = false
                    }
                    accumulatedDelta < -scrollToggleThresholdPx -> {
                        accumulatedDelta = 0
                        isSystemUiShown = true
                    }
                }
                prevIndex = obs.index
                prevOffset = obs.offset
                prevItemSize = obs.itemSize
            }
    }
    val focusRequester = remember { FocusRequester() }
    var isFocused by remember { mutableStateOf(false) }
    var isControlFocused by remember { mutableStateOf(false) }
    val actionsFocusRequester = remember { FocusRequester() }
    MediaViewerSystemUiEffect(isSystemUiShown)
    // On a remote, back from the app bar goes back to the pages.
    BackHandler(enabled = isControlFocused) { focusRequester.requestFocus() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // A remote goes through the pages with its arrows, or scrolls them up and down when
            // they are fit to the width, and up from the top reaches the app bar.
            .focusRequester(focusRequester)
            .onFocusChanged {
                isFocused = it.isFocused
                isControlFocused = it.hasFocus && !it.isFocused
            }
            .onKeyEvent {
                if (!isFocused || it.type != KeyEventType.KeyDown) {
                    return@onKeyEvent false
                }
                val isAtTop = if (isFitWidth) !listState.canScrollBackward else currentPage == 0
                if (it.key == Key.DirectionUp && isAtTop) {
                    // The app bar is over the pages, so it's out of the reach of the focus search.
                    isSystemUiShown = true
                    coroutineScope.launch {
                        // Lets the app bar appear.
                        withFrameNanos {}
                        actionsFocusRequester.requestFocus()
                    }
                    return@onKeyEvent true
                }
                if (isFitWidth && (it.key == Key.DirectionUp || it.key == Key.DirectionDown)) {
                    val distance = listState.layoutInfo.viewportSize.height * SCROLL_FRACTION
                    coroutineScope.launch {
                        listState.animateScrollBy(
                            if (it.key == Key.DirectionUp) -distance else distance
                        )
                    }
                    return@onKeyEvent true
                }
                val page = when (it.key) {
                    Key.DirectionUp, Key.DirectionLeft, Key.PageUp, Key.ChannelUp ->
                        currentPage - 1
                    Key.DirectionDown, Key.DirectionRight, Key.PageDown, Key.ChannelDown ->
                        currentPage + 1
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        isSystemUiShown = !isSystemUiShown
                        return@onKeyEvent true
                    }
                    else -> return@onKeyEvent false
                }
                if (page !in 0..<pageCount) {
                    return@onKeyEvent false
                }
                coroutineScope.launch {
                    if (isFitWidth) {
                        listState.animateScrollToItem(page)
                    } else {
                        pagerState.animateScrollToPage(page)
                    }
                }
                true
            }
            .focusable(),
        contentAlignment = Alignment.Center
    ) {
        val result = documentResult
        when {
            result == null -> CircularProgressIndicator()
            document == null -> {
                val throwable = result.exceptionOrNull()!!
                if (throwable is SecurityException) {
                    MediaViewerError(stringResource(R.string.pdf_viewer_password_protected))
                } else {
                    MediaViewerError()
                }
            }
            isFitWidth ->
                PdfWidePages(
                    document = document,
                    listState = listState,
                    nightMode = nightMode,
                    onClick = { isSystemUiShown = !isSystemUiShown },
                    onZoomActiveChange = { isZooming = it },
                    onZoomCommit = { zoomCommitCount++ }
                )
            else ->
                PdfPages(
                    document = document,
                    pagerState = pagerState,
                    nightMode = nightMode,
                    onClick = { isSystemUiShown = !isSystemUiShown }
                )
        }
        AnimatedVisibility(
            visible = isSystemUiShown,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it }
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shadowElevation = 3.dp
            ) {
                AppTopAppBar(
                    title = title,
                    subtitle = document?.let {
                        stringResource(
                            R.string.pdf_viewer_subtitle_format, currentPage + 1, it.pageCount
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                        subtitleContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        actionIconContentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    actions = {
                        Row(
                            modifier = Modifier
                                .focusRequester(actionsFocusRequester)
                                .focusProperties { down = focusRequester }
                        ) {
                            if (document != null) {
                                Box {
                                    ActionButton(
                                        if (nightMode.isEnabled) {
                                            R.drawable.dark_mode_icon_white_24dp
                                        } else {
                                            R.drawable.night_mode_icon_white_24dp
                                        },
                                        stringResource(R.string.pdf_viewer_night_mode)
                                    ) {
                                        isNightModeMenuShown = true
                                    }
                                    RoundedDropdownMenu(
                                        expanded = isNightModeMenuShown,
                                        onDismissRequest = { isNightModeMenuShown = false }
                                    ) {
                                        val options = listOf(
                                            PdfNightMode.OFF to R.string.pdf_viewer_night_mode_off,
                                            PdfNightMode.SMART_INVERT to R.string.pdf_viewer_night_mode_smart,
                                            PdfNightMode.PURE_INVERT to R.string.pdf_viewer_night_mode_pure
                                        )
                                        for ((mode, labelRes) in options) {
                                            MenuItem(
                                                iconRes = null,
                                                title = stringResource(labelRes),
                                                trailingContent = if (nightMode == mode) {
                                                    {
                                                        Icon(
                                                            painter = painterResource(
                                                                R.drawable.check_icon_white_24dp
                                                            ),
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                    }
                                                } else {
                                                    null
                                                }
                                            ) {
                                                isNightModeMenuShown = false
                                                Settings.PDF_NIGHT_MODE.putValue(mode)
                                            }
                                        }
                                    }
                                }
                                ActionButton(
                                    if (isFitWidth) {
                                        R.drawable.fit_page_icon_control_normal_24dp
                                    } else {
                                        R.drawable.fit_width_icon_control_normal_24dp
                                    },
                                    stringResource(
                                        if (isFitWidth) {
                                            R.string.pdf_viewer_fit_page
                                        } else {
                                            R.string.pdf_viewer_fit_width
                                        }
                                    )
                                ) {
                                    // Stays on the same page.
                                    if (isFitWidth) {
                                        pagerState.requestScrollToPage(currentPage)
                                    } else {
                                        listState.requestScrollToItem(currentPage)
                                    }
                                    isFitWidth = !isFitWidth
                                }
                            }
                            if (pageCount > 1) {
                                ActionButton(
                                    R.drawable.navigate_to_icon_control_normal_24dp,
                                    stringResource(R.string.pdf_viewer_go_to_page)
                                ) { isGoToPageDialogShown = true }
                            }
                            ActionButton(
                                R.drawable.share_icon_control_normal_24dp,
                                stringResource(R.string.share)
                            ) {
                                context.startActivitySafe(
                                    uri.createSendStreamIntent(MimeType.PDF).withChooser()
                                )
                            }
                        }
                    }
                )
            }
        }
    }
    LaunchedEffect(focusRequester) { focusRequester.requestFocus() }

    if (isGoToPageDialogShown && document != null) {
        val pageError = stringResource(R.string.pdf_viewer_page_error)
        TextFieldDialog(
            title = stringResource(R.string.pdf_viewer_go_to_page),
            onConfirm = { text ->
                val page = text.toInt() - 1
                if (isFitWidth) {
                    listState.requestScrollToItem(page)
                } else {
                    pagerState.requestScrollToPage(page)
                }
            },
            onDismissRequest = { isGoToPageDialogShown = false },
            initialText = (currentPage + 1).toString(),
            label = stringResource(R.string.pdf_viewer_page_hint_format, pageCount),
            validate = { text ->
                pageError.takeIf { text.toIntOrNull().let { it == null || it !in 1..pageCount } }
            },
            keyboardType = KeyboardType.Number
        )
    }
}

@Composable
private fun PdfPages(
    document: PdfDocument,
    pagerState: PagerState,
    nightMode: PdfNightMode,
    onClick: () -> Unit
) {
    VerticalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize(),
        beyondViewportPageCount = 1,
        key = { it }
    ) { page ->
        PdfPageView(document, page, nightMode, onClick)
    }
}

@Composable
private fun PdfPageView(
    document: PdfDocument,
    index: Int,
    nightMode: PdfNightMode,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var hasError by remember(document, index) { mutableStateOf(false) }
    val zoomableImageState = rememberZoomableImageState()
    val request = remember(context, document, index) {
        ImageRequest.Builder(context)
            .data(PdfPage(document, index))
            .listener(
                onError = { _, result ->
                    result.throwable.printStackTrace()
                    hasError = true
                }
            )
            .build()
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (hasError) {
            MediaViewerError()
        } else {
            ZoomableAsyncImage(
                model = request,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                state = zoomableImageState,
                colorFilter = nightMode.colorFilter,
                onClick = { onClick() }
            )
            if (!zoomableImageState.isImageDisplayed) {
                CircularProgressIndicator()
            }
        }
    }
}

private data class ScrollObservation(
    val index: Int,
    val offset: Int,
    val itemSize: Int?,
    val isUserScrolling: Boolean,
    val isZooming: Boolean,
    val commitCount: Int
)

private class LayoutCommitSync {
    var pendingSeq: Int = 0
    var completedSeq: Int = 0
}

@Composable
private fun PdfWidePages(
    document: PdfDocument,
    listState: LazyListState,
    nightMode: PdfNightMode,
    onClick: () -> Unit,
    onZoomActiveChange: (Boolean) -> Unit,
    onZoomCommit: () -> Unit
) {
    // Supports pinching out below screen width (down to MIN_SCALE) for full-page/multi-page
    // overview, pinching in up to MAX_SCALE with horizontal panning, and double-tap zoom.
    // Transforms run on graphicsLayer and commit atomically on settle — and also mid-gesture
    // whenever zooming out or panning would expose edges beyond currently composed items — so
    // adjacent pages render immediately instead of showing black gaps.
    var scale by rememberSaveable { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var gestureZoom by remember { mutableFloatStateOf(1f) }
    var gestureTx by remember { mutableFloatStateOf(0f) }
    var gestureTy by remember { mutableFloatStateOf(0f) }
    var commitSeq by remember { mutableIntStateOf(0) }
    val layoutSync = remember { LayoutCommitSync() }
    LaunchedEffect(commitSeq) {
        if (commitSeq > layoutSync.completedSeq) {
            withFrameNanos {}
            if (commitSeq > layoutSync.completedSeq) {
                layoutSync.completedSeq = commitSeq
            }
        }
    }
    var zoomAnimJob by remember { mutableStateOf<Job?>(null) }
    val knownAspectRatios = remember(document) { mutableMapOf<Int, Float>() }
    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnZoomActiveChange by rememberUpdatedState(onZoomActiveChange)
    val currentOnZoomCommit by rememberUpdatedState(onZoomCommit)
    val pageSpacingPx = with(density) { WIDE_PAGE_SPACING.toPx() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds(),
        contentAlignment = Alignment.Center
    ) {
        val viewportWidthPx = constraints.maxWidth.toFloat()
        val viewportHeightPx = constraints.maxHeight.toFloat()
        val currentViewportWidthPx by rememberUpdatedState(viewportWidthPx)
        val currentViewportHeightPx by rememberUpdatedState(viewportHeightPx)
        val currentPageSpacingPx by rememberUpdatedState(pageSpacingPx)
        val maxPanX = viewportWidthPx * (maxOf(scale, 1f) - 1f) / 2f
        val effectivePanX = panX.coerceIn(-maxPanX, maxPanX)

        val horizontalScrollableState = rememberScrollableState { delta ->
            val currentMaxPanX = currentViewportWidthPx * (maxOf(scale, 1f) - 1f) / 2f
            if (currentMaxPanX <= 0f) {
                return@rememberScrollableState 0f
            }
            val current = panX.coerceIn(-currentMaxPanX, currentMaxPanX)
            val next = (current + delta).coerceIn(-currentMaxPanX, currentMaxPanX)
            panX = next
            next - current
        }

        val isAwaitingLayout: () -> Boolean = { layoutSync.completedSeq < layoutSync.pendingSeq }

        val hasExposedEdge: (Float, Float) -> Boolean = { zoom, ty ->
            val layoutInfo = listState.layoutInfo
            val viewportStart = layoutInfo.viewportStartOffset
            val viewportEnd = layoutInfo.viewportEndOffset
            val visible = layoutInfo.visibleItemsInfo
            val first = visible.firstOrNull()
            val last = visible.lastOrNull()
            val hasContentAboveViewport = first != null &&
                (first.index > 0 || first.offset < viewportStart)
            val hasContentBelowViewport = last != null &&
                (last.index < document.pageCount - 1 || last.offset + last.size > viewportEnd)
            val topExposed = hasContentAboveViewport && ty > 0.5f
            val bottomExposed = hasContentBelowViewport &&
                currentViewportHeightPx * zoom + ty < currentViewportHeightPx - 0.5f
            topExposed || bottomExposed
        }

        val clampTranslation: (Float, Float, Float) -> Pair<Float, Float> = { zoom, rawTx, rawTy ->
            val vw = currentViewportWidthPx
            val vh = currentViewportHeightPx
            val baseScale = scale
            val baseMaxPanX = vw * (maxOf(baseScale, 1f) - 1f) / 2f
            val basePageLeft = vw * (1f - baseScale) / 2f + panX.coerceIn(-baseMaxPanX, baseMaxPanX)
            val effectiveScale = baseScale * zoom
            val clampedTx = if (effectiveScale <= 1f) {
                vw * (1f - effectiveScale) / 2f - basePageLeft * zoom
            } else {
                val minTx = vw - (basePageLeft + vw * baseScale) * zoom
                val maxTx = -basePageLeft * zoom
                rawTx.coerceIn(minTx, maxTx)
            }
            if (isAwaitingLayout()) {
                clampedTx to rawTy
            } else {
                val layoutInfo = listState.layoutInfo
                val viewportStart = layoutInfo.viewportStartOffset
                val visible = layoutInfo.visibleItemsInfo
                val first = visible.firstOrNull()
                val last = visible.lastOrNull()
                val maxTy = if (first != null && first.index == 0) {
                    -(first.offset - viewportStart) * zoom
                } else {
                    Float.POSITIVE_INFINITY
                }
                val minTy = if (last != null && last.index == document.pageCount - 1) {
                    vh - (last.offset - viewportStart + last.size) * zoom
                } else {
                    Float.NEGATIVE_INFINITY
                }
                val clampedTy = when {
                    minTy > maxTy -> maxTy
                    else -> rawTy.coerceIn(minTy, maxTy)
                }
                clampedTx to clampedTy
            }
        }

        val commitTransform: () -> Unit = {
            val finalZoom = gestureZoom
            val finalTx = gestureTx
            val finalTy = gestureTy
            if (finalZoom != 1f || finalTx != 0f || finalTy != 0f) {
                val vw = currentViewportWidthPx
                val spacing = currentPageSpacingPx
                val baseScale = scale
                val baseMaxPanX = vw * (maxOf(baseScale, 1f) - 1f) / 2f
                val basePageLeft =
                    vw * (1f - baseScale) / 2f + panX.coerceIn(-baseMaxPanX, baseMaxPanX)
                val newScale = (baseScale * finalZoom).coerceIn(MIN_SCALE, MAX_SCALE)
                val newMaxPanX = vw * (maxOf(newScale, 1f) - 1f) / 2f
                val newPageLeft = basePageLeft * finalZoom + finalTx
                val newPanX = if (newScale > 1f) {
                    (newPageLeft - vw * (1f - newScale) / 2f).coerceIn(-newMaxPanX, newMaxPanX)
                } else {
                    0f
                }
                val layoutInfo = listState.layoutInfo
                val viewportStart = layoutInfo.viewportStartOffset
                val visible = layoutInfo.visibleItemsInfo
                var targetIndex: Int? = null
                var targetOffset: Int? = null
                val crossingItem = visible.lastOrNull {
                    (it.offset - viewportStart) * finalZoom + finalTy <= 0f
                }
                if (crossingItem != null) {
                    var idx = crossingItem.index
                    var top = (crossingItem.offset - viewportStart) * finalZoom + finalTy
                    var itemHeight = crossingItem.size * finalZoom
                    val newPageWidthPx = vw * newScale
                    while (idx + 1 < document.pageCount && top + itemHeight + spacing <= 0f) {
                        top += itemHeight + spacing
                        idx += 1
                        val nextRatio = knownAspectRatios[idx] ?: A4_ASPECT_RATIO
                        itemHeight = newPageWidthPx / nextRatio
                    }
                    targetIndex = idx
                    targetOffset = (-top).roundToInt().coerceAtLeast(0)
                } else if (visible.isNotEmpty()) {
                    val first = visible.first()
                    var idx = first.index
                    var top = (first.offset - viewportStart) * finalZoom + finalTy
                    val newPageWidthPx = vw * newScale
                    while (idx > 0 && top > 0f) {
                        idx -= 1
                        val prevRatio = knownAspectRatios[idx] ?: A4_ASPECT_RATIO
                        top -= newPageWidthPx / prevRatio + spacing
                    }
                    targetIndex = idx
                    targetOffset = (-top).roundToInt().coerceAtLeast(0)
                }
                val scaleChanged = newScale != baseScale
                val scrollChanged = targetIndex != null && targetOffset != null &&
                    (targetIndex != listState.firstVisibleItemIndex ||
                        targetOffset != listState.firstVisibleItemScrollOffset)
                val needsLayout = scaleChanged || scrollChanged
                val nextSeq = if (needsLayout) commitSeq + 1 else commitSeq
                if (needsLayout) {
                    layoutSync.pendingSeq = nextSeq
                }
                Snapshot.withMutableSnapshot {
                    scale = newScale
                    panX = newPanX
                    gestureZoom = 1f
                    gestureTx = 0f
                    gestureTy = 0f
                    if (needsLayout) {
                        commitSeq = nextSeq
                    }
                    if (scrollChanged && targetIndex != null && targetOffset != null) {
                        listState.requestScrollToItem(targetIndex, targetOffset)
                    }
                    currentOnZoomCommit()
                }
            }
        }

        val currentHasExposedEdge by rememberUpdatedState(hasExposedEdge)
        val currentClampTranslation by rememberUpdatedState(clampTranslation)
        val currentCommitTransform by rememberUpdatedState(commitTransform)

        val onDoubleTapZoom: (Offset) -> Unit = { tapOffset ->
            val previousJob = zoomAnimJob
            zoomAnimJob = null
            previousJob?.cancel()
            zoomAnimJob = coroutineScope.launch {
                val myJob = coroutineContext[Job]
                currentOnZoomActiveChange(true)
                try {
                    var waitFrames = 0
                    while (isAwaitingLayout() && waitFrames < 3) {
                        withFrameNanos {}
                        waitFrames++
                    }
                    if (zoomAnimJob !== myJob) return@launch
                    currentCommitTransform()
                    val baseScale = scale
                    val targetScale = if (abs(baseScale - 1f) > DOUBLE_TAP_RESET_THRESHOLD) {
                        1f
                    } else {
                        DOUBLE_TAP_SCALE
                    }
                    val targetZoom = (targetScale / baseScale).coerceIn(
                        MIN_SCALE / baseScale, MAX_SCALE / baseScale
                    )
                    val rawTx = tapOffset.x * (1f - targetZoom)
                    val rawTy = tapOffset.y * (1f - targetZoom)
                    val (targetTx, targetTy) = currentClampTranslation(targetZoom, rawTx, rawTy)
                    val anim = Animatable(0f)
                    var prevScaleRatio = 1f
                    var prevAppliedTx = 0f
                    var prevAppliedTy = 0f
                    anim.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = DOUBLE_TAP_ANIM_DURATION_MS,
                            easing = FastOutSlowInEasing
                        )
                    ) {
                        val desiredScaleRatio = 1f + (targetZoom - 1f) * value
                        val desiredTx = targetTx * value
                        val desiredTy = targetTy * value
                        val stepZoom = desiredScaleRatio / prevScaleRatio
                        val stepTx = desiredTx - prevAppliedTx * stepZoom
                        val stepTy = desiredTy - prevAppliedTy * stepZoom
                        val currentScale = scale
                        val newZoom = (gestureZoom * stepZoom).coerceIn(
                            MIN_SCALE / currentScale, MAX_SCALE / currentScale
                        )
                        val appliedZoom = newZoom / gestureZoom
                        gestureZoom = newZoom
                        gestureTx = gestureTx * appliedZoom + stepTx
                        gestureTy = gestureTy * appliedZoom + stepTy
                        prevScaleRatio = desiredScaleRatio
                        prevAppliedTx = desiredTx
                        prevAppliedTy = desiredTy
                        if (!isAwaitingLayout() && currentHasExposedEdge(gestureZoom, gestureTy)) {
                            currentCommitTransform()
                        }
                    }
                    if (zoomAnimJob === myJob) {
                        waitFrames = 0
                        while (isAwaitingLayout() && waitFrames < 3) {
                            withFrameNanos {}
                            waitFrames++
                        }
                        if (zoomAnimJob === myJob) {
                            currentCommitTransform()
                        }
                    }
                } finally {
                    if (zoomAnimJob === myJob) {
                        currentCommitTransform()
                        currentOnZoomActiveChange(false)
                        zoomAnimJob = null
                    }
                }
            }
        }
        val currentOnDoubleTapZoom by rememberUpdatedState(onDoubleTapZoom)

        val listWidth = maxWidth * maxOf(scale, 1f)
        val pageWidth = maxWidth * scale
        val composedCommitSeq = commitSeq

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(listState) {
                    detectTapGestures(
                        onTap = { currentOnClick() },
                        onDoubleTap = { offset -> currentOnDoubleTapZoom(offset) }
                    )
                }
                // Before the list, so pinching takes over without scrolling or leaving a stray
                // drag when one finger lifts first.
                .pointerInput(listState) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        var hasPinched = false
                        try {
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount >= 2) {
                                    if (!hasPinched) {
                                        hasPinched = true
                                        val previousJob = zoomAnimJob
                                        zoomAnimJob = null
                                        previousJob?.cancel()
                                        if (!isAwaitingLayout()) {
                                            currentCommitTransform()
                                        }
                                        currentOnZoomActiveChange(true)
                                    }
                                    val centroid = event.calculateCentroid(useCurrent = true)
                                    if (centroid != Offset.Unspecified) {
                                        val zoomChange = event.calculateZoom()
                                        val panChange = event.calculatePan()
                                        val baseScale = scale
                                        val newZoom = (gestureZoom * zoomChange).coerceIn(
                                            MIN_SCALE / baseScale, MAX_SCALE / baseScale
                                        )
                                        val appliedZoom = newZoom / gestureZoom
                                        val rawTx = gestureTx * appliedZoom +
                                            panChange.x * appliedZoom +
                                            centroid.x * (1f - appliedZoom)
                                        val rawTy = gestureTy * appliedZoom +
                                            panChange.y * appliedZoom +
                                            centroid.y * (1f - appliedZoom)
                                        val (clampedTx, clampedTy) =
                                            currentClampTranslation(newZoom, rawTx, rawTy)
                                        gestureZoom = newZoom
                                        gestureTx = clampedTx
                                        gestureTy = clampedTy
                                        if (
                                            !isAwaitingLayout() &&
                                            currentHasExposedEdge(newZoom, clampedTy)
                                        ) {
                                            currentCommitTransform()
                                        }
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (hasPinched) {
                                    event.changes.forEach { it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        } finally {
                            if (hasPinched) {
                                val hasResidual = gestureZoom != 1f ||
                                    gestureTx != 0f || gestureTy != 0f
                                if (hasResidual && isAwaitingLayout()) {
                                    zoomAnimJob = coroutineScope.launch {
                                        val myJob = coroutineContext[Job]
                                        try {
                                            var waitFrames = 0
                                            while (isAwaitingLayout() && waitFrames < 3) {
                                                withFrameNanos {}
                                                waitFrames++
                                            }
                                            if (zoomAnimJob === myJob) {
                                                currentCommitTransform()
                                            }
                                        } finally {
                                            if (zoomAnimJob === myJob) {
                                                currentOnZoomActiveChange(false)
                                                zoomAnimJob = null
                                            }
                                        }
                                    }
                                } else {
                                    currentCommitTransform()
                                    currentOnZoomActiveChange(false)
                                }
                            }
                        }
                    }
                }
                .graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = gestureZoom
                    scaleY = gestureZoom
                    translationX = gestureTx
                    translationY = gestureTy
                },
            contentAlignment = Alignment.Center
        ) {
            LazyColumn(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        if (composedCommitSeq > layoutSync.completedSeq) {
                            layoutSync.completedSeq = composedCommitSeq
                        }
                        layout(placeable.width, placeable.height) {
                            placeable.place(0, 0)
                        }
                    }
                    .scrollable(
                        state = horizontalScrollableState,
                        orientation = Orientation.Horizontal,
                        enabled = scale > 1f
                    )
                    .graphicsLayer { translationX = effectivePanX }
                    .requiredWidth(listWidth)
                    .fillMaxHeight(),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(WIDE_PAGE_SPACING),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                items(document.pageCount, key = { it }) { index ->
                    PdfWidePageView(
                        document = document,
                        index = index,
                        pageWidth = pageWidth,
                        nightMode = nightMode,
                        onAspectRatioLoaded = { ratio -> knownAspectRatios[index] = ratio }
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfWidePageView(
    document: PdfDocument,
    index: Int,
    pageWidth: Dp,
    nightMode: PdfNightMode,
    onAspectRatioLoaded: (Float) -> Unit
) {
    val context = LocalContext.current
    // Most pages are A4, which keeps the list from jumping while the actual size is read.
    val aspectRatio by produceState(A4_ASPECT_RATIO, document, index) {
        value = document.getPageAspectRatio(index)
        onAspectRatioLoaded(value)
    }
    val request = remember(context, document, index) {
        ImageRequest.Builder(context)
            .data(PdfPage(document, index))
            // As wide as the fetcher draws by default, so that it stays sharp when zoomed in.
            .size(Size.ORIGINAL)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = Modifier
            .width(pageWidth)
            .aspectRatio(aspectRatio)
            .background(nightMode.pagePlaceholderColor),
        contentScale = ContentScale.FillWidth,
        colorFilter = nightMode.colorFilter
    )
}

// How much of the screen a remote's up and down keys scroll pages fit to its width.
private const val SCROLL_FRACTION = 0.8f

private val SCROLL_TOGGLE_THRESHOLD = 24.dp

private val WIDE_PAGE_SPACING = 8.dp

private const val A4_ASPECT_RATIO = 210f / 297f

private const val MIN_SCALE = 0.35f

private const val MAX_SCALE = 4f

private const val DOUBLE_TAP_SCALE = 2f

private const val DOUBLE_TAP_RESET_THRESHOLD = 0.05f

private const val DOUBLE_TAP_ANIM_DURATION_MS = 250
