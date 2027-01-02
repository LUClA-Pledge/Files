package me.zhanghai.android.files.viewer.epub

import me.zhanghai.android.files.viewer.common.ReadingProgressStore.EpubProgress
import kotlin.math.roundToInt

/** All offsets and extents are in physical pixels, relative to the scroll container. */
internal object ChapterWindow {
    // A short placeholder isn't evidence that another neighbour needs to be loaded.
    fun around(
        visible: IntRange, count: Int, firstSettled: Boolean = true, lastSettled: Boolean = true
    ): IntRange {
        val start = if (firstSettled) visible.first - 1 else visible.first
        val end = if (lastSettled) visible.last + 1 else visible.last
        return start.coerceAtLeast(0)..end.coerceAtMost(count - 1)
    }

    fun progress(index: Int, offset: Int, height: Int, viewport: Int): EpubProgress {
        require(height > 0 && viewport > 0)
        val range = height - viewport
        return EpubProgress(
            index,
            if (range > 0) (offset.toFloat() / range).coerceIn(0f, 1f) else 0f,
            ((offset + viewport / 3).toFloat() / height).coerceIn(0f, 1f)
        )
    }

    fun offset(position: EpubProgress, height: Int, viewport: Int): Int =
        position.anchorFraction?.let { (it * height).roundToInt() - viewport / 3 }
            ?: (position.scrollFraction * (height - viewport).coerceAtLeast(0)).roundToInt()
}
