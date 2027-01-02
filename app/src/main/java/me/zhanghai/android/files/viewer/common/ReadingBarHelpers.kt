package me.zhanghai.android.files.viewer.common

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.webkit.WebView
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlin.math.roundToInt

/**
 * Shared system-bar hiding effect for long-form document readers and fullscreen web views.
 * Automatically restores system bars when stopped or disposed.
 */
@Composable
fun ReadingSystemBarsEffect(hideSystemBars: Boolean) {
    val activity = LocalActivity.current
    val view = LocalView.current
    LifecycleStartEffect(hideSystemBars, activity, view) {
        val window = activity?.window
        if (window != null) {
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (hideSystemBars) {
                insetsController.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onStopOrDispose {
            if (hideSystemBars && window != null) {
                WindowCompat.getInsetsController(window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}

/**
 * Attaches a hysteresis scroll listener to a reading [WebView]: scrolling down past a small
 * threshold hides chrome bars, while scrolling up, reaching the top, or reaching the bottom
 * reveals them again without layout jitter.
 */
fun attachReadingScrollListener(
    webView: WebView,
    onScrollFractionChange: ((Float) -> Unit)? = null,
    onBarsVisibilityChange: (Boolean) -> Unit
) {
    var accumulatedDelta = 0
    val thresholdPx = (webView.resources.displayMetrics.density * 24f).toInt().coerceAtLeast(24)
    webView.setOnScrollChangeListener { view, _, scrollY, _, oldScrollY ->
        if (onScrollFractionChange != null) {
            val contentHeightPx = (webView.contentHeight * webView.resources.displayMetrics.density)
                .toInt()
            val maxScroll = (contentHeightPx - webView.height).coerceAtLeast(0)
            val fraction = if (maxScroll > 0) {
                (scrollY.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            onScrollFractionChange(fraction)
        }
        val dy = scrollY - oldScrollY
        if (scrollY <= 16) {
            accumulatedDelta = 0
            onBarsVisibilityChange(true)
            return@setOnScrollChangeListener
        }
        if (dy > 0 && !view.canScrollVertically(1)) {
            accumulatedDelta = 0
            onBarsVisibilityChange(true)
            return@setOnScrollChangeListener
        }
        if ((dy > 0 && accumulatedDelta < 0) || (dy < 0 && accumulatedDelta > 0)) {
            accumulatedDelta = 0
        }
        accumulatedDelta += dy
        if (accumulatedDelta > thresholdPx) {
            accumulatedDelta = 0
            onBarsVisibilityChange(false)
        } else if (accumulatedDelta < -thresholdPx) {
            accumulatedDelta = 0
            onBarsVisibilityChange(true)
        }
    }
}

/**
 * Unified interaction helper for reading [WebView]s:
 * - Scroll direction hysteresis auto-hides/reveals chrome bars;
 * - Single tap on non-link content toggles bars visibility;
 * - Optional pinch-to-zoom adjusts [WebSettings.textZoom] for reflowing text instead of
 *   stretching the viewport.
 */
@SuppressLint("ClickableViewAccessibility")
fun attachReadingWebViewInteraction(
    webView: WebView,
    onScrollFractionChange: ((Float) -> Unit)? = null,
    onBarsVisibilityChange: (Boolean) -> Unit,
    onToggleBars: () -> Unit,
    onTextZoomChange: ((Int) -> Unit)? = null,
    minZoom: Int = 70,
    maxZoom: Int = 220
) {
    attachReadingScrollListener(
        webView = webView,
        onScrollFractionChange = onScrollFractionChange,
        onBarsVisibilityChange = onBarsVisibilityChange
    )
    attachReadingGestures(webView, onToggleBars, onTextZoomChange, minZoom, maxZoom)
}

/** Also used by chapter views whose scrolling is owned by the enclosing reader. */
@SuppressLint("ClickableViewAccessibility")
internal fun attachReadingGestures(
    webView: WebView,
    onToggleBars: () -> Unit,
    onTextZoomChange: ((Int) -> Unit)? = null,
    minZoom: Int = 70,
    maxZoom: Int = 220
) {
    var wasScaling = false
    val gestureDetector = GestureDetector(
        webView.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (wasScaling) return false
                val hitType = webView.hitTestResult.type
                val isInteractiveHit = hitType == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                    hitType == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                    hitType == WebView.HitTestResult.EMAIL_TYPE ||
                    hitType == WebView.HitTestResult.PHONE_TYPE ||
                    hitType == WebView.HitTestResult.GEO_TYPE ||
                    hitType == WebView.HitTestResult.EDIT_TEXT_TYPE
                if (!isInteractiveHit) {
                    onToggleBars()
                }
                return false
            }
        }
    )

    val scaleDetector = if (onTextZoomChange != null) {
        var zoomFloat = webView.settings.textZoom.toFloat()
        ScaleGestureDetector(
            webView.context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    wasScaling = true
                    zoomFloat = webView.settings.textZoom.toFloat()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomFloat = (zoomFloat * detector.scaleFactor).coerceIn(
                        minZoom.toFloat(),
                        maxZoom.toFloat()
                    )
                    val rounded = zoomFloat.roundToInt().coerceIn(minZoom, maxZoom)
                    if (webView.settings.textZoom != rounded) {
                        webView.settings.textZoom = rounded
                        onTextZoomChange(rounded)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    val rounded = zoomFloat.roundToInt().coerceIn(minZoom, maxZoom)
                    onTextZoomChange(rounded)
                }
            }
        )
    } else {
        null
    }

    webView.setOnTouchListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            wasScaling = false
        }
        scaleDetector?.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        scaleDetector?.isInProgress == true
    }
}
