package me.zhanghai.android.files.viewer.epub

import me.zhanghai.android.files.viewer.common.ReadingProgressStore.EpubProgress
import kotlin.math.roundToInt

/** All offsets and extents are in physical pixels, relative to the scroll container. */
internal object ChapterWindow {
    fun around(visible: IntRange, count: Int): IntRange =
        (visible.first - 1).coerceAtLeast(0)..(visible.last + 1).coerceAtMost(count - 1)

    fun progress(index: Int, offset: Int, height: Int, viewport: Int, zoom: Int): EpubProgress {
        require(height > 0 && viewport > 0)
        val range = height - viewport
        return EpubProgress(
            index,
            if (range > 0) (offset.toFloat() / range).coerceIn(0f, 1f) else 0f,
            zoom,
            ((offset + viewport / 3).toFloat() / height).coerceIn(0f, 1f)
        )
    }

    fun offset(position: EpubProgress, height: Int, viewport: Int): Int =
        position.anchorFraction?.let { (it * height).roundToInt() - viewport / 3 }
            ?: (position.scrollFraction * (height - viewport).coerceAtLeast(0)).roundToInt()
}
