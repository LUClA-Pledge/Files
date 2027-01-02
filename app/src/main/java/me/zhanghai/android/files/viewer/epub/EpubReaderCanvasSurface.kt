package me.zhanghai.android.files.viewer.epub

import android.graphics.Bitmap
import android.graphics.RectF
import android.text.TextPaint
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Pure Compose Canvas reader surface modeled after legado-with-MD3's ReaderCanvasSurface:
 * - SLIDE: simultaneous two-page horizontal slide with velocity-aware spring/tween settle
 * - COVER: top page slides away/in with a soft right-edge drop shadow over the stationary bottom page
 * - SCROLL: continuous multi-page vertical stack with spline fling and seamless cross-chapter transitions
 * - Three-zone tap (left 30% prev, center 40% menu, right 30% next) with zero WebView text-selection bugs
 */
@Composable
internal fun EpubReaderCanvasSurface(
    window: ReaderPageWindow,
    pageMode: EpubPageMode,
    backgroundColor: Color,
    bodyPaint: TextPaint,
    titlePaint: TextPaint,
    loadBitmap: (String) -> Bitmap?,
    onStepPrevious: () -> ReaderPageWindow?,
    onStepNext: () -> ReaderPageWindow?,
    onToggleMenu: () -> Unit,
    externalTurns: Flow<ReaderTurnDirection>,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val flingDecay = rememberSplineBasedDecay<Float>()
    val coverShadowWidthPx = with(density) { ReaderCoverShadowPolicy.WIDTH_DP.dp.toPx() }

    val latestWindow by rememberUpdatedState(window)
    val latestMode by rememberUpdatedState(pageMode)
    val latestOnPrev by rememberUpdatedState(onStepPrevious)
    val latestOnNext by rememberUpdatedState(onStepNext)
    val latestToggleMenu by rememberUpdatedState(onToggleMenu)

    var transition by remember { mutableStateOf(ReaderPageTransition()) }
    var scrollOffsetPx by remember { mutableFloatStateOf(0f) }
    var animJob by remember { mutableStateOf<Job?>(null) }

    // Reset offsets cleanly when switching page mode or jumping externally to an unrelated page.
    var lastRenderedPageId by remember { mutableStateOf(window.current.id) }
    LaunchedEffect(pageMode) {
        animJob?.cancel()
        transition = ReaderPageTransition()
        scrollOffsetPx = 0f
    }
    LaunchedEffect(window.current.id) {
        if (window.current.id != lastRenderedPageId && !transition.dragging && animJob?.isActive != true) {
            transition = ReaderPageTransition()
            if (pageMode != EpubPageMode.SCROLL) {
                scrollOffsetPx = 0f
            }
        }
        lastRenderedPageId = window.current.id
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
    ) {
        val widthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        fun animateProgrammaticTurn(direction: ReaderTurnDirection) {
            val w = latestWindow
            val mode = latestMode
            if (mode == EpubPageMode.SCROLL) {
                animJob?.cancel()
                val step = heightPx * 0.82f * if (direction == ReaderTurnDirection.NEXT) -1f else 1f
                animJob = scope.launch {
                    val anim = Animatable(0f)
                    var prevVal = 0f
                    anim.animateTo(
                        targetValue = step,
                        animationSpec = tween(240, easing = FastOutSlowInEasing)
                    ) {
                        val delta = value - prevVal
                        prevVal = value
                        val curWin = latestWindow
                        val res = ReaderScrollPolicy.apply(
                            offsetPx = scrollOffsetPx,
                            deltaPx = delta,
                            previousExtentPx = curWin.previous?.scrollExtentPx ?: 0f,
                            currentExtentPx = curWin.current.scrollExtentPx,
                            viewportExtentPx = heightPx,
                            hasPrevious = curWin.previous != null,
                            hasNext = curWin.next != null
                        )
                        scrollOffsetPx = res.offsetPx
                        when (res.crossing) {
                            ReaderScrollCrossing.NEXT -> {
                                val nextWin = latestOnNext()
                                if (nextWin != null) lastRenderedPageId = nextWin.current.id
                            }
                            ReaderScrollCrossing.PREVIOUS -> {
                                val prevWin = latestOnPrev()
                                if (prevWin != null) lastRenderedPageId = prevWin.current.id
                            }
                            null -> {}
                        }
                    }
                }
                return
            }

            val available = if (direction == ReaderTurnDirection.PREVIOUS) w.previous != null else w.next != null
            if (!available) return
            if (animJob?.isActive == true) return

            val targetOffset = if (direction == ReaderTurnDirection.PREVIOUS) widthPx else -widthPx
            animJob = scope.launch {
                val anim = Animatable(0f)
                anim.animateTo(
                    targetValue = targetOffset,
                    animationSpec = tween(ReaderPageTransitionPolicy.BASE_DURATION_MILLIS, easing = FastOutSlowInEasing)
                ) {
                    transition = ReaderPageTransition(
                        direction = direction,
                        offsetPx = value,
                        pageExtentPx = widthPx,
                        dragging = false
                    )
                }
                val newWin = if (direction == ReaderTurnDirection.PREVIOUS) latestOnPrev() else latestOnNext()
                if (newWin != null) lastRenderedPageId = newWin.current.id
                transition = ReaderPageTransition()
            }
        }

        LaunchedEffect(externalTurns) {
            externalTurns.collect { dir ->
                animateProgrammaticTurn(dir)
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(widthPx, heightPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        animJob?.cancel()
                        val startPos = down.position
                        var totalDx = 0f
                        var totalDy = 0f
                        var dragStarted = false
                        var lockedDir: ReaderTurnDirection? = null
                        var lastDx: Float? = null
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val delta = change.positionChange()
                            if (delta != Offset.Zero) {
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                totalDx += delta.x
                                totalDy += delta.y
                                val mode = latestMode

                                if (!dragStarted) {
                                    if (mode == EpubPageMode.SCROLL) {
                                        if (abs(totalDy) > touchSlop) {
                                            dragStarted = true
                                        }
                                    } else {
                                        if (abs(totalDx) > touchSlop && abs(totalDx) > abs(totalDy) * 0.8f) {
                                            dragStarted = true
                                            lockedDir = if (totalDx > 0f) {
                                                ReaderTurnDirection.PREVIOUS
                                            } else {
                                                ReaderTurnDirection.NEXT
                                            }
                                        }
                                    }
                                }

                                if (dragStarted) {
                                    change.consume()
                                    if (mode == EpubPageMode.SCROLL) {
                                        val curWin = latestWindow
                                        val res = ReaderScrollPolicy.apply(
                                            offsetPx = scrollOffsetPx,
                                            deltaPx = delta.y,
                                            previousExtentPx = curWin.previous?.scrollExtentPx ?: 0f,
                                            currentExtentPx = curWin.current.scrollExtentPx,
                                            viewportExtentPx = heightPx,
                                            hasPrevious = curWin.previous != null,
                                            hasNext = curWin.next != null
                                        )
                                        scrollOffsetPx = res.offsetPx
                                        when (res.crossing) {
                                            ReaderScrollCrossing.NEXT -> {
                                                val nw = latestOnNext()
                                                if (nw != null) lastRenderedPageId = nw.current.id
                                            }
                                            ReaderScrollCrossing.PREVIOUS -> {
                                                val pw = latestOnPrev()
                                                if (pw != null) lastRenderedPageId = pw.current.id
                                            }
                                            null -> {}
                                        }
                                    } else {
                                        if (delta.x != 0f) lastDx = delta.x
                                        val curWin = latestWindow
                                        transition = ReaderPageTransitionPolicy.drag(
                                            deltaPx = totalDx,
                                            pageExtentPx = widthPx,
                                            hasPrevious = curWin.previous != null,
                                            hasNext = curWin.next != null,
                                            lockedDirection = lockedDir
                                        )
                                    }
                                }
                            }
                        }

                        val mode = latestMode
                        if (!dragStarted) {
                            // Clean three-zone tap
                            val ratio = startPos.x / widthPx
                            when {
                                ratio < 0.30f -> animateProgrammaticTurn(ReaderTurnDirection.PREVIOUS)
                                ratio > 0.70f -> animateProgrammaticTurn(ReaderTurnDirection.NEXT)
                                else -> latestToggleMenu()
                            }
                        } else if (mode == EpubPageMode.SCROLL) {
                            val vy = velocityTracker.calculateVelocity().y
                            if (abs(vy) > 120f) {
                                animJob = scope.launch {
                                    val anim = Animatable(0f)
                                    var prevVal = 0f
                                    anim.animateDecay(vy, flingDecay) {
                                        val delta = value - prevVal
                                        prevVal = value
                                        val curWin = latestWindow
                                        val res = ReaderScrollPolicy.apply(
                                            offsetPx = scrollOffsetPx,
                                            deltaPx = delta,
                                            previousExtentPx = curWin.previous?.scrollExtentPx ?: 0f,
                                            currentExtentPx = curWin.current.scrollExtentPx,
                                            viewportExtentPx = heightPx,
                                            hasPrevious = curWin.previous != null,
                                            hasNext = curWin.next != null
                                        )
                                        scrollOffsetPx = res.offsetPx
                                        when (res.crossing) {
                                            ReaderScrollCrossing.NEXT -> {
                                                val nw = latestOnNext()
                                                if (nw != null) lastRenderedPageId = nw.current.id
                                            }
                                            ReaderScrollCrossing.PREVIOUS -> {
                                                val pw = latestOnPrev()
                                                if (pw != null) lastRenderedPageId = pw.current.id
                                            }
                                            null -> {}
                                        }
                                        if (res.hitBoundary) {
                                            animJob?.cancel()
                                        }
                                    }
                                }
                            }
                        } else {
                            val vx = velocityTracker.calculateVelocity().x
                            val currentTrans = transition
                            val decision = ReaderPageTransitionPolicy.release(
                                transition = currentTrans,
                                velocityPxPerSecond = vx,
                                lastDragDeltaPx = lastDx
                            )
                            val duration = ReaderPageTransitionPolicy.settleDurationMillis(
                                currentOffsetPx = currentTrans.offsetPx,
                                targetOffsetPx = decision.targetOffsetPx,
                                pageExtentPx = widthPx
                            )
                            animJob = scope.launch {
                                val anim = Animatable(currentTrans.offsetPx)
                                anim.animateTo(
                                    targetValue = decision.targetOffsetPx,
                                    animationSpec = tween(duration, easing = FastOutSlowInEasing)
                                ) {
                                    transition = currentTrans.copy(offsetPx = value, dragging = false)
                                }
                                if (decision.commit) {
                                    val newWin = when (currentTrans.direction) {
                                        ReaderTurnDirection.PREVIOUS -> latestOnPrev()
                                        ReaderTurnDirection.NEXT -> latestOnNext()
                                        null -> null
                                    }
                                    if (newWin != null) lastRenderedPageId = newWin.current.id
                                }
                                transition = ReaderPageTransition()
                            }
                        }
                    }
                }
        ) {
            drawRect(color = backgroundColor)

            if (pageMode == EpubPageMode.SCROLL) {
                // Seamless vertical multi-page stack (previous + current + next + nextPlus)
                window.previous?.let { prev ->
                    val y = scrollOffsetPx - prev.scrollExtentPx
                    if (y + prev.scrollExtentPx > 0f && y < size.height) {
                        translate(top = y) {
                            drawReaderPage(prev, bodyPaint, titlePaint, loadBitmap, drawBg = false, bg = backgroundColor)
                        }
                    }
                }
                translate(top = scrollOffsetPx) {
                    drawReaderPage(window.current, bodyPaint, titlePaint, loadBitmap, drawBg = false, bg = backgroundColor)
                }
                window.next?.let { next ->
                    val y = scrollOffsetPx + window.current.scrollExtentPx
                    if (y < size.height && y + next.scrollExtentPx > 0f) {
                        translate(top = y) {
                            drawReaderPage(next, bodyPaint, titlePaint, loadBitmap, drawBg = false, bg = backgroundColor)
                        }
                    }
                    window.nextPlus?.let { nextPlus ->
                        val y2 = y + next.scrollExtentPx
                        if (y2 < size.height) {
                            translate(top = y2) {
                                drawReaderPage(nextPlus, bodyPaint, titlePaint, loadBitmap, drawBg = false, bg = backgroundColor)
                            }
                        }
                    }
                }
            } else {
                val transforms = ReaderPageTransitionPolicy.transforms(transition, pageMode)
                val dir = transition.direction

                fun drawSheet(page: ReaderPage?, tx: Float, drawShadowEdge: Boolean) {
                    if (page == null) return
                    clipRect {
                        translate(left = tx) {
                            drawReaderPage(page, bodyPaint, titlePaint, loadBitmap, drawBg = true, bg = backgroundColor)
                        }
                        if (drawShadowEdge && pageMode == EpubPageMode.COVER && dir != null && abs(transition.offsetPx) > 1f) {
                            val edgeX = ReaderCoverShadowPolicy.edgePx(dir, transition.offsetPx, size.width)
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(Color(ReaderCoverShadowPolicy.COLOR_ARGB), Color.Transparent),
                                    startX = edgeX,
                                    endX = edgeX + coverShadowWidthPx
                                ),
                                topLeft = Offset(edgeX, 0f),
                                size = Size(coverShadowWidthPx, size.height)
                            )
                        }
                    }
                }

                if (transforms.currentOnTop) {
                    transforms.next?.let { drawSheet(window.next, it.translationX, drawShadowEdge = false) }
                    transforms.previous?.let { drawSheet(window.previous, it.translationX, drawShadowEdge = false) }
                    drawSheet(window.current, transforms.current.translationX, drawShadowEdge = true)
                } else {
                    drawSheet(window.current, transforms.current.translationX, drawShadowEdge = false)
                    transforms.previous?.let { drawSheet(window.previous, it.translationX, drawShadowEdge = true) }
                    transforms.next?.let { drawSheet(window.next, it.translationX, drawShadowEdge = false) }
                }
            }
        }
    }
}

private fun DrawScope.drawReaderPage(
    page: ReaderPage,
    bodyPaint: TextPaint,
    titlePaint: TextPaint,
    loadBitmap: (String) -> Bitmap?,
    drawBg: Boolean,
    bg: Color
) {
    if (drawBg) {
        drawRect(color = bg)
    }
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        for (line in page.lines) {
            native.drawText(
                line.text,
                line.x,
                line.baselineY,
                if (line.isTitle) titlePaint else bodyPaint
            )
        }
        for (img in page.images) {
            val bmp = loadBitmap(img.resolvedPath) ?: continue
            native.drawBitmap(bmp, null, RectF(img.left, img.top, img.right, img.bottom), null)
        }
    }
}
