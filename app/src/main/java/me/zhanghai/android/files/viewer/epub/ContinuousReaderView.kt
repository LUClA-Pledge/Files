package me.zhanghai.android.files.viewer.epub

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingProgressStore.EpubProgress
import me.zhanghai.android.files.viewer.common.attachReadingGestures
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

/** One scroll owner for the whole book. Only visible chapters and their neighbours have WebViews. */
internal class ContinuousReaderView(
    context: Context,
    private val book: OpenedBook,
    initial: EpubProgress?,
    initialZoom: Int,
    private val style: (String) -> String,
    private val onProgress: (EpubProgress) -> Unit,
    private val onToggleBars: () -> Unit,
    private val onReading: () -> Unit,
    private val onZoom: (Int, Boolean) -> Unit,
    private val onLoadingOffset: (Int?) -> Unit
) : ScrollView(context) {
    private val scope = MainScope()
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val pages = mutableListOf<Page>()
    private val lastIndex = book.chapters.lastIndex
    private var zoom = initialZoom
    private var pending: EpubProgress? = null
    private var adjusting = false
    private var scheduled = false
    private var released = false
    private var previousHeight = 0
    private val motion = OverScroller(context)
    private var previousY = 0
    private var pinching = false
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var size = 0f
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            size = zoom.toFloat()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val range = ReadingProgressStore.ebookZoomRange
            size = (size * detector.scaleFactor).coerceIn(range.first.toFloat(), range.last.toFloat())
            onZoom(size.roundToInt(), false)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            onZoom(size.roundToInt(), true)
        }
    }).apply { isQuickScaleEnabled = false }

    init {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        addView(column, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val index = (initial?.chapterIndex ?: 0).coerceIn(0, lastIndex)
        seek(initial?.copy(chapterIndex = index) ?: EpubProgress(index, 0f))
    }

    fun jumpTo(index: Int) {
        if (!released && index in book.chapters.indices) seek(EpubProgress(index, 0f))
    }

    private fun seek(position: EpubProgress) {
        motion.forceFinished(true)
        pending = position
        val target = position.chapterIndex
        updateWindow(ChapterWindow.around(target..target, lastIndex + 1))
        requestLayout()
    }

    fun setZoom(value: Int) {
        if (zoom == value) return
        zoom = value
        pages.forEach { it.browser?.settings?.textZoom = zoom }
        requestLayout()
    }

    // Let the ScrollView intercept vertical drags, but cancel its gesture on a second pointer.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            motion.forceFinished(true)
            pinching = false
        }
        scaler.onTouchEvent(event)
        if (event.pointerCount > 1 && !pinching) {
            pinching = true
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        return pinching || super.dispatchTouchEvent(event)
    }

    // Native flings use absolute Y. Integrate deltas instead, since recycling a chapter changes Y.
    override fun fling(velocityY: Int) {
        previousY = 0
        motion.fling(0, 0, 0, velocityY, 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        super.computeScroll()
        if (!motion.computeScrollOffset()) return
        val dy = motion.currY - previousY
        previousY = motion.currY
        val before = scrollY
        scrollBy(0, dy)
        if (dy != 0 && before == scrollY) motion.forceFinished(true)
        else postInvalidateOnAnimation()
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        if (adjusting || y == oldY || released) return
        onReading()
        pending = null
        reportPosition()
        scheduleWindow()
    }

    private fun pageAt(y: Int): Page? = pages.firstOrNull { y < it.bottom } ?: pages.lastOrNull()

    private fun reportPosition() {
        if (pending != null || height == 0) return
        val page = pageAt(scrollY + height / 3) ?: return
        if (page.ready && page.height > 0) {
            onProgress(ChapterWindow.progress(page.index, scrollY - page.top, page.height, height))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // Children still carry the previous layout here. Keep the same point in the same chapter
        // under the reading line when preceding content changes or the viewport reflows.
        val oldLine = previousHeight / 3
        val oldPage = pages.firstOrNull { it.height > 0 && scrollY + oldLine in it.top until it.bottom }
        val oldPosition = oldPage?.takeIf { previousHeight > 0 && it.ready }?.let {
            ChapterWindow.progress(it.index, scrollY - it.top, it.height, previousHeight)
        }
        val oldOffset = oldPage?.let { scrollY - it.top } ?: 0
        adjusting = true
        super.onLayout(changed, left, top, right, bottom)
        previousHeight = height
        val position = pending ?: oldPosition
        val anchor = position?.let { p -> pages.firstOrNull { it.index == p.chapterIndex } } ?: oldPage
        if (anchor != null && height > 0) {
            val offset = if (position != null && anchor.ready) {
                ChapterWindow.offset(position, anchor.height, height)
            } else if (pending != null) 0 else oldOffset
            val target = anchor.top + offset
            scrollTo(0, target)
            // A short target may still need more neighbours to fill the viewport.
            if (anchor.ready && (scrollY == target ||
                    (target < 0 && pages.first().index == 0) ||
                    (target > scrollY && pages.last().index == lastIndex && pages.last().settled))) {
                pending = null
            }
        }
        adjusting = false
        reportPosition()
        scheduleWindow()
    }

    private val maintain = Runnable {
        scheduled = false
        if (released || height == 0 || pages.isEmpty()) return@Runnable
        val target = pending?.let { position -> pages.firstOrNull { it.index == position.chapterIndex } }
        if (target != null && !target.ready) {
            // A failed target has its own retry button. Never expand from initial placeholders.
            onLoadingOffset(if (target.settled) null else 0)
            return@Runnable
        }
        val first = pageAt(scrollY) ?: return@Runnable
        val last = pageAt(scrollY + height - 1) ?: return@Runnable
        // Only show a local indicator if a visible, unfinished page has room for it.
        val loading = pages.firstOrNull {
            !it.settled && minOf(it.bottom, scrollY + height) - maxOf(it.top, scrollY) >= dp(48)
        }
        onLoadingOffset(loading?.let {
            (maxOf(0, it.top - scrollY) + minOf(height, it.bottom - scrollY) - height) / 2
        })
        val index = target?.index ?: first.index
        val visible = minOf(first.index, index)..maxOf(last.index, index)
        updateWindow(ChapterWindow.around(visible, lastIndex + 1, first.settled, last.settled))
    }

    private fun scheduleWindow() {
        if (released || scheduled) return
        scheduled = true
        postOnAnimation(maintain)
    }

    private fun updateWindow(range: IntRange) {
        for (page in pages.toList()) {
            if (page.index !in range) {
                pages.remove(page)
                column.removeView(page)
                page.dispose()
            }
        }
        for (index in range) {
            if (pages.any { it.index == index }) continue
            val page = Page(index)
            val slot = index - range.first
            pages.add(slot, page)
            column.addView(page, slot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            page.load()
        }
    }

    fun release() {
        released = true
        removeCallbacks(maintain)
        motion.forceFinished(true)
        scope.cancel()
        column.removeAllViews()
        pages.forEach { it.dispose() }
        pages.clear()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private inner class Page(val index: Int) : LinearLayout(context) {
        private val frame = FrameLayout(context)
        private var job: Job? = null
        var browser: WebView? = null
        var ready = false
        var settled = false

        init {
            orientation = VERTICAL
            // Bound the number of active renderers even for empty chapters or cover-only spines.
            frame.minimumHeight = dp(96)
            addView(frame, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            if (index == lastIndex) {
                addView(TextView(context).apply {
                    setText(R.string.ebook_end)
                    gravity = Gravity.CENTER
                    alpha = 0.65f
                    setOnClickListener { onToggleBars() }
                }, LayoutParams(MATCH_PARENT, dp(72)))
            }
        }

        fun load() {
            settled = false
            frame.removeAllViews()
            job = scope.launch {
                try {
                    val html = withContext(Dispatchers.IO) { style(book.readChapterHtml(index)) }
                    display(html)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed()
                }
            }
        }

        private fun failed() {
            settled = true
            ready = false
            frame.removeAllViews()
            destroyBrowser()
            frame.addView(Button(context).apply {
                text = "${context.getString(R.string.ebook_chapter_failed)} · ${context.getString(R.string.retry)}"
                setOnClickListener { load() }
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }

        private fun display(html: String) {
            val view = WebView(context)
            browser = view
            // Tapping text must not focus and reveal the entire chapter. Keep keyboard focus.
            view.isFocusableInTouchMode = false
            view.setBackgroundColor(Color.TRANSPARENT)
            view.overScrollMode = OVER_SCROLL_NEVER
            view.isVerticalScrollBarEnabled = false
            view.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                javaScriptEnabled = false
                setSupportZoom(false)
                textZoom = zoom
            }
            attachReadingGestures(view, onToggleBars = {
                if (browser === view) onToggleBars()
            })
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                    runCatching { book.interceptResource(request.url) }.getOrNull()
                        ?: WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.isForMainFrame && request.hasGesture()) {
                        book.resolveChapter(request.url)?.let { destination ->
                            post { if (browser === view) jumpTo(destination) }
                        }
                    }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (browser !== view) return
                    view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (browser !== view) return
                            ready = true
                            settled = true
                            requestLayout()
                        }
                    })
                }
            }
            frame.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            view.loadDataWithBaseURL(book.chapterUrl(index), html, "text/html", "UTF-8", null)
        }

        private fun destroyBrowser() {
            val view = browser ?: return
            browser = null
            view.stopLoading()
            view.destroy()
        }

        fun dispose() {
            job?.cancel()
            frame.removeAllViews()
            destroyBrowser()
        }
    }
}
