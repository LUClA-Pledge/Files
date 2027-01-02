package me.zhanghai.android.files.viewer.epub

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Native pagination & page-transition state machines modeled directly after
 * legado-with-MD3's core reader architecture (ReaderPage, ReaderPaginator,
 * ReaderPageTransitionPolicy, ReaderScrollPolicy).
 */

data class ReaderPageId(
    val chapterIndex: Int,
    val pageIndex: Int
)

data class ReaderLine(
    val text: String,
    val x: Float,
    val baselineY: Float,
    val topY: Float,
    val bottomY: Float,
    val isTitle: Boolean = false
)

data class ReaderImageElement(
    val resolvedPath: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class ReaderPage(
    val id: ReaderPageId,
    val chapterTitle: String,
    val totalPagesInChapter: Int,
    val lines: List<ReaderLine>,
    val images: List<ReaderImageElement>,
    val scrollExtentPx: Float
)

data class ReaderPageWindow(
    val previous: ReaderPage? = null,
    val current: ReaderPage,
    val next: ReaderPage? = null,
    val nextPlus: ReaderPage? = null
)

enum class ReaderTurnDirection { PREVIOUS, NEXT }

data class ReaderPageTransition(
    val direction: ReaderTurnDirection? = null,
    val offsetPx: Float = 0f,
    val pageExtentPx: Float = 0f,
    val dragging: Boolean = false
) {
    val progress: Float
        get() = if (pageExtentPx <= 0f) 0f else (abs(offsetPx) / pageExtentPx).coerceIn(0f, 1f)
}

data class ReaderTransitionDecision(
    val targetOffsetPx: Float,
    val commit: Boolean
)

data class ReaderPageTransform(
    val translationX: Float = 0f
)

data class ReaderTransitionTransforms(
    val previous: ReaderPageTransform? = null,
    val current: ReaderPageTransform = ReaderPageTransform(),
    val next: ReaderPageTransform? = null,
    val currentOnTop: Boolean = false
)

object ReaderCoverShadowPolicy {
    const val COLOR_ARGB: Int = 0x38111111
    const val WIDTH_DP: Float = 28f

    fun edgePx(direction: ReaderTurnDirection, offsetPx: Float, pageWidthPx: Float): Float =
        when (direction) {
            ReaderTurnDirection.PREVIOUS -> offsetPx
            ReaderTurnDirection.NEXT -> pageWidthPx + offsetPx
        }
}

object ReaderPageTransitionPolicy {
    const val BASE_DURATION_MILLIS = 300

    fun drag(
        deltaPx: Float,
        pageExtentPx: Float,
        hasPrevious: Boolean,
        hasNext: Boolean,
        lockedDirection: ReaderTurnDirection? = null
    ): ReaderPageTransition {
        if (pageExtentPx <= 0f || (deltaPx == 0f && lockedDirection == null)) {
            return ReaderPageTransition(pageExtentPx = pageExtentPx)
        }
        val direction = lockedDirection ?: if (deltaPx > 0f) ReaderTurnDirection.PREVIOUS else ReaderTurnDirection.NEXT
        val available = if (direction == ReaderTurnDirection.PREVIOUS) hasPrevious else hasNext
        return ReaderPageTransition(
            direction = direction,
            offsetPx = if (!available) 0f else when (direction) {
                ReaderTurnDirection.PREVIOUS -> deltaPx.coerceIn(0f, pageExtentPx)
                ReaderTurnDirection.NEXT -> deltaPx.coerceIn(-pageExtentPx, 0f)
            },
            pageExtentPx = pageExtentPx,
            dragging = available
        )
    }

    fun release(
        transition: ReaderPageTransition,
        velocityPxPerSecond: Float,
        commitProgress: Float = 0.25f,
        flingVelocityPxPerSecond: Float = 750f,
        cancelled: Boolean = false,
        lastDragDeltaPx: Float? = null
    ): ReaderTransitionDecision {
        val direction = transition.direction
            ?: return ReaderTransitionDecision(targetOffsetPx = 0f, commit = false)
        val velocityCommits = when (direction) {
            ReaderTurnDirection.PREVIOUS -> velocityPxPerSecond >= flingVelocityPxPerSecond
            ReaderTurnDirection.NEXT -> velocityPxPerSecond <= -flingVelocityPxPerSecond
        }
        val movingForward = lastDragDeltaPx?.takeIf { abs(it) > 1.5f }?.let {
            if (direction == ReaderTurnDirection.NEXT) it < 0f else it > 0f
        }
        val commit = !cancelled && transition.dragging &&
            (velocityCommits || (movingForward ?: (transition.progress >= commitProgress)))
        val target = if (!commit) 0f else when (direction) {
            ReaderTurnDirection.PREVIOUS -> transition.pageExtentPx
            ReaderTurnDirection.NEXT -> -transition.pageExtentPx
        }
        return ReaderTransitionDecision(targetOffsetPx = target, commit = commit)
    }

    fun settleDurationMillis(
        currentOffsetPx: Float,
        targetOffsetPx: Float,
        pageExtentPx: Float,
        baseDurationMillis: Int = BASE_DURATION_MILLIS
    ): Int {
        if (pageExtentPx <= 0f || baseDurationMillis <= 0 || currentOffsetPx == targetOffsetPx) return 0
        return (baseDurationMillis * abs(targetOffsetPx - currentOffsetPx) / pageExtentPx)
            .toInt()
            .coerceIn(80, baseDurationMillis)
    }

    fun transforms(transition: ReaderPageTransition, mode: EpubPageMode): ReaderTransitionTransforms {
        val width = transition.pageExtentPx
        return when (transition.direction) {
            ReaderTurnDirection.PREVIOUS -> when (mode) {
                EpubPageMode.COVER -> ReaderTransitionTransforms(
                    previous = ReaderPageTransform(translationX = -width + transition.offsetPx),
                    current = ReaderPageTransform(translationX = 0f),
                    currentOnTop = false
                )
                EpubPageMode.SLIDE -> ReaderTransitionTransforms(
                    previous = ReaderPageTransform(translationX = -width + transition.offsetPx),
                    current = ReaderPageTransform(translationX = transition.offsetPx),
                    currentOnTop = false
                )
                EpubPageMode.SCROLL -> ReaderTransitionTransforms()
            }
            ReaderTurnDirection.NEXT -> when (mode) {
                EpubPageMode.COVER -> ReaderTransitionTransforms(
                    current = ReaderPageTransform(translationX = transition.offsetPx),
                    next = ReaderPageTransform(translationX = 0f),
                    currentOnTop = true
                )
                EpubPageMode.SLIDE -> ReaderTransitionTransforms(
                    current = ReaderPageTransform(translationX = transition.offsetPx),
                    next = ReaderPageTransform(translationX = width + transition.offsetPx),
                    currentOnTop = true
                )
                EpubPageMode.SCROLL -> ReaderTransitionTransforms()
            }
            null -> ReaderTransitionTransforms()
        }
    }
}

enum class ReaderScrollCrossing { PREVIOUS, NEXT }

data class ReaderScrollResult(
    val offsetPx: Float,
    val crossing: ReaderScrollCrossing? = null,
    val hitBoundary: Boolean = false
)

/**
 * Continuous vertical scroll reducer (modeled after legado-with-MD3 ReaderScrollPolicy).
 * Synchronously resolves page & chapter crossings within the same frame without dropping delta.
 */
object ReaderScrollPolicy {
    fun apply(
        offsetPx: Float,
        deltaPx: Float,
        previousExtentPx: Float,
        currentExtentPx: Float,
        viewportExtentPx: Float,
        hasPrevious: Boolean,
        hasNext: Boolean
    ): ReaderScrollResult {
        if (currentExtentPx <= 0f) return ReaderScrollResult(0f)
        val next = offsetPx + deltaPx
        if (next > 0f) {
            return if (hasPrevious && previousExtentPx > 0f) {
                ReaderScrollResult(next - previousExtentPx, ReaderScrollCrossing.PREVIOUS)
            } else {
                ReaderScrollResult(0f, hitBoundary = true)
            }
        }
        if (!hasNext && next < 0f && next + currentExtentPx < viewportExtentPx) {
            return ReaderScrollResult(
                offsetPx = min(0f, viewportExtentPx - currentExtentPx),
                hitBoundary = true
            )
        }
        if (next < -currentExtentPx) {
            return if (hasNext) {
                ReaderScrollResult(next + currentExtentPx, ReaderScrollCrossing.NEXT)
            } else {
                ReaderScrollResult(
                    offsetPx = min(0f, viewportExtentPx - currentExtentPx),
                    hitBoundary = true
                )
            }
        }
        return ReaderScrollResult(next)
    }
}

sealed interface ChapterContentBlock {
    data class Heading(val text: String) : ChapterContentBlock
    data class Paragraph(val text: String) : ChapterContentBlock
    data class Image(val resolvedPath: String, val widthPx: Int, val heightPx: Int) : ChapterContentBlock
}

/**
 * Extracts clean structured blocks (headings, paragraphs, images) from EPUB/MOBI chapter HTML
 * and paginates them with Android StaticLayout using the exact same TextPaint used by Canvas.
 */
object EpubNativePaginator {

    private val BLOCK_CONTAINER_TAGS = setOf(
        "p", "div", "section", "article", "blockquote", "li", "dd", "dt", "pre", "tr"
    )
    private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")

    fun extractBlocks(
        rawHtml: String,
        chapterTitle: String,
        resolveImagePath: (String) -> String?,
        measureImageSize: (String) -> Pair<Int, Int>?
    ): List<ChapterContentBlock> {
        val doc = Jsoup.parse(rawHtml)
        doc.select("script, style, noscript").remove()
        val body = doc.body()
        val blocks = ArrayList<ChapterContentBlock>()

        fun flushInlineText(sb: StringBuilder, isHeading: Boolean) {
            val text = sb.toString()
                .replace('\u00A0', ' ')
                .replace(Regex("[ \t]+"), " ")
                .trim()
            sb.clear()
            if (text.isNotEmpty()) {
                if (isHeading) {
                    blocks += ChapterContentBlock.Heading(text)
                } else {
                    blocks += ChapterContentBlock.Paragraph(text)
                }
            }
        }

        fun walk(node: Node, inlineBuf: StringBuilder) {
            when (node) {
                is TextNode -> {
                    val t = node.wholeText.replace(Regex("[\\r\\n]+"), " ")
                    inlineBuf.append(t)
                }
                is Element -> {
                    val tag = node.tagName().lowercase()
                    when {
                        tag == "img" || tag == "image" -> {
                            flushInlineText(inlineBuf, isHeading = false)
                            val rawSrc = node.attr("src").ifBlank {
                                node.attr("xlink:href").ifBlank { node.attr("href") }
                            }
                            val resolved = rawSrc.takeIf { it.isNotBlank() }?.let(resolveImagePath)
                            if (resolved != null) {
                                val (w, h) = measureImageSize(resolved) ?: (600 to 400)
                                blocks += ChapterContentBlock.Image(resolved, w, h)
                            }
                        }
                        tag == "br" -> {
                            flushInlineText(inlineBuf, isHeading = false)
                        }
                        tag in HEADING_TAGS -> {
                            flushInlineText(inlineBuf, isHeading = false)
                            val hText = node.text().replace('\u00A0', ' ').trim()
                            if (hText.isNotEmpty()) {
                                blocks += ChapterContentBlock.Heading(hText)
                            }
                        }
                        tag in BLOCK_CONTAINER_TAGS -> {
                            flushInlineText(inlineBuf, isHeading = false)
                            val hasNestedBlocks = node.children().any { child ->
                                val ct = child.tagName().lowercase()
                                ct in BLOCK_CONTAINER_TAGS || ct in HEADING_TAGS || ct == "img" || ct == "image" || ct == "svg"
                            }
                            if (hasNestedBlocks) {
                                for (child in node.childNodes()) {
                                    walk(child, inlineBuf)
                                }
                                flushInlineText(inlineBuf, isHeading = false)
                            } else {
                                // Leaf paragraph/block: handle <br> inside it cleanly.
                                val subBuf = StringBuilder()
                                for (child in node.childNodes()) {
                                    if (child is Element && child.tagName().equals("br", ignoreCase = true)) {
                                        flushInlineText(subBuf, isHeading = false)
                                    } else if (child is Element && (child.tagName().equals("img", ignoreCase = true) || child.tagName().equals("image", ignoreCase = true))) {
                                        flushInlineText(subBuf, isHeading = false)
                                        walk(child, subBuf)
                                    } else {
                                        subBuf.append(
                                            when (child) {
                                                is TextNode -> child.wholeText
                                                is Element -> child.text()
                                                else -> ""
                                            }
                                        )
                                    }
                                }
                                flushInlineText(subBuf, isHeading = false)
                            }
                        }
                        else -> {
                            for (child in node.childNodes()) {
                                walk(child, inlineBuf)
                            }
                        }
                    }
                }
            }
        }

        val rootBuf = StringBuilder()
        for (child in body.childNodes()) {
            walk(child, rootBuf)
        }
        flushInlineText(rootBuf, isHeading = false)

        if (blocks.isEmpty() && chapterTitle.isNotBlank()) {
            blocks += ChapterContentBlock.Heading(chapterTitle)
        }
        return blocks
    }

    fun buildTextPaint(
        textSizePx: Float,
        colorArgb: Int,
        fontWeight: Int,
        customTypeface: Typeface?,
        isTitle: Boolean = false
    ): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.textSize = if (isTitle) textSizePx * 1.28f else textSizePx
        this.color = colorArgb
        val effectiveWeight = if (isTitle) max(600, fontWeight + 150).coerceAtMost(800) else fontWeight
        val base = customTypeface ?: Typeface.DEFAULT
        this.typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(base, effectiveWeight, false)
        } else {
            Typeface.create(base, if (effectiveWeight >= 600) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    fun paginateChapter(
        chapterIndex: Int,
        chapterTitle: String,
        blocks: List<ChapterContentBlock>,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        paddingHorizontalPx: Float,
        paddingTopPx: Float,
        paddingBottomPx: Float,
        bodyPaint: TextPaint,
        titlePaint: TextPaint,
        lineHeightMultiplier: Float,
        paragraphSpacingPx: Float,
        chapterEndPaddingPx: Float
    ): List<ReaderPage> {
        val contentWidth = (viewportWidthPx - paddingHorizontalPx * 2f).toInt().coerceAtLeast(100)
        val contentBottom = (viewportHeightPx - paddingBottomPx).coerceAtLeast(paddingTopPx + 40f)
        val maxContentHeight = (contentBottom - paddingTopPx).coerceAtLeast(40f)

        val bodyFm = bodyPaint.fontMetrics
        val bodyGlyphHeight = bodyFm.descent - bodyFm.ascent
        val bodyLineAdvance = bodyGlyphHeight * lineHeightMultiplier
        val bodyBaselineDelta = -bodyFm.ascent

        val titleFm = titlePaint.fontMetrics
        val titleGlyphHeight = titleFm.descent - titleFm.ascent
        val titleLineAdvance = titleGlyphHeight * (lineHeightMultiplier * 0.92f).coerceAtLeast(1.25f)
        val titleBaselineDelta = -titleFm.ascent

        val builtPages = ArrayList<Triple<List<ReaderLine>, List<ReaderImageElement>, Float>>()
        var curLines = ArrayList<ReaderLine>()
        var curImages = ArrayList<ReaderImageElement>()
        var curY = paddingTopPx

        fun finishCurrentPage(isLastPage: Boolean) {
            if (curLines.isEmpty() && curImages.isEmpty() && builtPages.isNotEmpty()) return
            val usedHeight = (curY - paddingTopPx).coerceAtLeast(bodyLineAdvance)
            val scrollExtent = if (isLastPage) {
                usedHeight + paddingTopPx + chapterEndPaddingPx
            } else {
                usedHeight + paddingTopPx
            }
            builtPages += Triple(curLines, curImages, scrollExtent)
            curLines = ArrayList()
            curImages = ArrayList()
            curY = paddingTopPx
        }

        fun layoutText(text: String, paint: TextPaint, isTitle: Boolean) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, contentWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()
            val lineAdvance = if (isTitle) titleLineAdvance else bodyLineAdvance
            val baselineDelta = if (isTitle) titleBaselineDelta else bodyBaselineDelta
            val glyphHeight = if (isTitle) titleGlyphHeight else bodyGlyphHeight

            if (isTitle && curLines.isNotEmpty()) {
                curY += paragraphSpacingPx * 0.8f
            }

            for (i in 0 until layout.lineCount) {
                val start = layout.getLineStart(i)
                val end = layout.getLineEnd(i)
                val lineStr = text.substring(start, end).trimEnd('\r', '\n')
                if (curY + glyphHeight > contentBottom && (curLines.isNotEmpty() || curImages.isNotEmpty())) {
                    finishCurrentPage(isLastPage = false)
                }
                curLines += ReaderLine(
                    text = lineStr,
                    x = paddingHorizontalPx,
                    baselineY = curY + baselineDelta,
                    topY = curY,
                    bottomY = curY + glyphHeight,
                    isTitle = isTitle
                )
                curY += lineAdvance
            }
            curY += if (isTitle) paragraphSpacingPx * 1.1f else paragraphSpacingPx
        }

        for (block in blocks) {
            when (block) {
                is ChapterContentBlock.Heading -> layoutText(block.text, titlePaint, isTitle = true)
                is ChapterContentBlock.Paragraph -> {
                    val indented = if (block.text.startsWith("　") || block.text.startsWith("  ")) {
                        block.text
                    } else {
                        "\u3000\u3000${block.text}"
                    }
                    layoutText(indented, bodyPaint, isTitle = false)
                }
                is ChapterContentBlock.Image -> {
                    val aspect = if (block.heightPx > 0) block.widthPx.toFloat() / block.heightPx.toFloat() else 1.5f
                    var drawW = min(contentWidth.toFloat(), block.widthPx.toFloat().coerceAtLeast(contentWidth * 0.7f))
                    var drawH = drawW / aspect.coerceAtLeast(0.1f)
                    val maxImgH = maxContentHeight * 0.78f
                    if (drawH > maxImgH) {
                        drawH = maxImgH
                        drawW = min(contentWidth.toFloat(), drawH * aspect)
                    }
                    if (curY + drawH > contentBottom && (curLines.isNotEmpty() || curImages.isNotEmpty())) {
                        finishCurrentPage(isLastPage = false)
                    }
                    val left = paddingHorizontalPx + (contentWidth - drawW) / 2f
                    curImages += ReaderImageElement(
                        resolvedPath = block.resolvedPath,
                        left = left,
                        top = curY,
                        right = left + drawW,
                        bottom = curY + drawH
                    )
                    curY += drawH + paragraphSpacingPx
                }
            }
        }

        if (curLines.isNotEmpty() || curImages.isNotEmpty() || builtPages.isEmpty()) {
            finishCurrentPage(isLastPage = true)
        } else {
            // Ensure last page includes chapterEndPaddingPx.
            val lastIdx = builtPages.lastIndex
            val (l, imgs, ext) = builtPages[lastIdx]
            builtPages[lastIdx] = Triple(l, imgs, ext + chapterEndPaddingPx)
        }

        val total = builtPages.size
        return builtPages.mapIndexed { idx, (lines, images, scrollExtent) ->
            ReaderPage(
                id = ReaderPageId(chapterIndex = chapterIndex, pageIndex = idx),
                chapterTitle = chapterTitle,
                totalPagesInChapter = total,
                lines = lines,
                images = images,
                scrollExtentPx = scrollExtent
            )
        }
    }
}
