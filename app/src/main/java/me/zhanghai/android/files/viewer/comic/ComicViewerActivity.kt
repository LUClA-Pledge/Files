/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.comic

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.MediaViewerSystemUiEffect
import me.zhanghai.android.files.ui.MediaViewerTopAppBar
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import kotlin.math.roundToInt

/**
 * Built-in CBZ/CBR comic reader leveraging the existing libarchive virtual filesystem, supporting
 * both horizontal page-by-page zoomable reading and vertical webtoon strip reading.
 */
class ComicViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        if (path == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        ComicViewerScreen(archivePath = path)
    }
}

private sealed interface ComicLoadState {
    data object Loading : ComicLoadState
    data class Error(val message: String) : ComicLoadState
    data class Ready(val pages: List<Path>) : ComicLoadState
}

@OptIn(FlowPreview::class)
@Composable
private fun ComicViewerScreen(archivePath: Path) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val initialProgress = remember(context, archivePath) {
        ReadingProgressStore.getComicProgress(context, archivePath)
    }
    var loadState by remember(archivePath) { mutableStateOf<ComicLoadState>(ComicLoadState.Loading) }
    var isVerticalStrip by rememberSaveable(archivePath) {
        mutableStateOf(initialProgress?.isVerticalStrip ?: false)
    }
    var hasRestoredProgress by rememberSaveable(archivePath) { mutableStateOf(false) }
    var isUiShown by rememberSaveable { mutableStateOf(true) }
    MediaViewerSystemUiEffect(isUiShown)

    LaunchedEffect(archivePath) {
        loadState = ComicLoadState.Loading
        loadState = try {
            val pages = withContext(Dispatchers.IO) {
                val root = archivePath.createArchiveRootPath()
                val collected = ArrayList<Path>()
                Files.walk(root).use { stream ->
                    val iterator = stream.iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        if (!Files.isDirectory(entry)) {
                            val mime = MimeType.guessFromPath(entry.toString())
                            if (mime.isImage) {
                                collected.add(entry)
                            }
                        }
                    }
                }
                collected.sortedWith(NaturalPathComparator)
            }
            if (pages.isEmpty()) {
                ComicLoadState.Error(context.getString(R.string.comic_viewer_no_images))
            } else {
                ComicLoadState.Ready(pages)
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            ComicLoadState.Error(t.message ?: t.toString())
        }
    }

    val ready = loadState as? ComicLoadState.Ready
    val pages = ready?.pages.orEmpty()
    val pagerState = rememberPagerState(initialPage = 0) { pages.size }
    val listState = rememberLazyListState()
    val currentPageIndex = if (isVerticalStrip) {
        listState.firstVisibleItemIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    } else {
        pagerState.currentPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    }

    LaunchedEffect(pages.size) {
        if (pages.isEmpty() || hasRestoredProgress) return@LaunchedEffect
        val saved = initialProgress
        if (saved != null) {
            val targetPage = saved.page.coerceIn(0, pages.lastIndex)
            if (isVerticalStrip) {
                listState.scrollToItem(targetPage)
            } else {
                pagerState.scrollToPage(targetPage)
            }
        }
        hasRestoredProgress = true
    }

    LaunchedEffect(pages.size, hasRestoredProgress, isVerticalStrip) {
        if (pages.isEmpty() || !hasRestoredProgress) return@LaunchedEffect
        snapshotFlow { currentPageIndex to isVerticalStrip }
            .distinctUntilChanged()
            .debounce(400L)
            .collect { (page, strip) ->
                ReadingProgressStore.saveComicProgress(context, archivePath, page, strip)
            }
    }

    val latestPage by rememberUpdatedState(currentPageIndex)
    val latestStrip by rememberUpdatedState(isVerticalStrip)
    DisposableEffect(pages.size, hasRestoredProgress) {
        onDispose {
            if (pages.isNotEmpty() && hasRestoredProgress) {
                ReadingProgressStore.saveComicProgress(context, archivePath, latestPage, latestStrip)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        when (val state = loadState) {
            ComicLoadState.Loading -> CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center)
            )
            is ComicLoadState.Error -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                MediaViewerError(state.message)
            }
            is ComicLoadState.Ready -> {
                if (isVerticalStrip) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(interactionSource = null, indication = null) {
                                isUiShown = !isUiShown
                            }
                    ) {
                        itemsIndexed(state.pages, key = { _, p -> p.toString() }) { _, pagePath ->
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(pagePath.fileProviderUri)
                                    .build(),
                                contentDescription = pagePath.fileName?.toString(),
                                contentScale = ContentScale.FillWidth,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                } else {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        beyondViewportPageCount = 1,
                        key = { state.pages[it].toString() }
                    ) { index ->
                        val pagePath = state.pages[index]
                        val zoomState = rememberZoomableImageState()
                        val request = remember(context, pagePath) {
                            ImageRequest.Builder(context)
                                .data(pagePath.fileProviderUri)
                                .build()
                        }
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            ZoomableAsyncImage(
                                model = request,
                                contentDescription = pagePath.fileName?.toString(),
                                modifier = Modifier.fillMaxSize(),
                                state = zoomState,
                                onClick = { isUiShown = !isUiShown }
                            )
                            if (!zoomState.isImageDisplayed) {
                                CircularProgressIndicator()
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = isUiShown,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            MediaViewerTopAppBar(
                title = archivePath.fileName?.toString()
                    ?: stringResource(R.string.comic_viewer_title),
                subtitle = if (pages.isNotEmpty()) {
                    "${currentPageIndex + 1} / ${pages.size}"
                } else {
                    null
                },
                actions = {
                    if (pages.isNotEmpty()) {
                        ActionButton(
                            iconRes = if (isVerticalStrip) {
                                R.drawable.view_grid_icon_control_normal_24dp
                            } else {
                                R.drawable.view_list_icon_control_normal_24dp
                            },
                            contentDescription = stringResource(
                                if (isVerticalStrip) {
                                    R.string.comic_viewer_mode_paged
                                } else {
                                    R.string.comic_viewer_mode_strip
                                }
                            )
                        ) {
                            val targetPage = currentPageIndex
                            isVerticalStrip = !isVerticalStrip
                            coroutineScope.launch {
                                if (isVerticalStrip) {
                                    listState.scrollToItem(targetPage)
                                } else {
                                    pagerState.scrollToPage(targetPage)
                                }
                            }
                        }
                    }
                }
            )
        }

        if (pages.size > 1) {
            AnimatedVisibility(
                visible = isUiShown,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "${currentPageIndex + 1} / ${pages.size}",
                        color = Color.White
                    )
                    Slider(
                        value = currentPageIndex.toFloat(),
                        onValueChange = { value ->
                            val target = value.roundToInt().coerceIn(pages.indices)
                            coroutineScope.launch {
                                if (isVerticalStrip) {
                                    listState.scrollToItem(target)
                                } else {
                                    pagerState.scrollToPage(target)
                                }
                            }
                        },
                        valueRange = 0f..pages.lastIndex.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White
                        )
                    )
                }
            }
        }
    }
}

private object NaturalPathComparator : Comparator<Path> {
    private val chunkRegex = Regex("(\\d+|\\D+)")

    override fun compare(a: Path, b: Path): Int {
        val partsA = chunkRegex.findAll(a.toString().lowercase()).map { it.value }.toList()
        val partsB = chunkRegex.findAll(b.toString().lowercase()).map { it.value }.toList()
        val count = minOf(partsA.size, partsB.size)
        for (i in 0 until count) {
            val pa = partsA[i]
            val pb = partsB[i]
            val na = pa.toBigIntegerOrNull()
            val nb = pb.toBigIntegerOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else pa.compareTo(pb)
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }
}
