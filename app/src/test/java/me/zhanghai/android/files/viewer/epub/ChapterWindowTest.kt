package me.zhanghai.android.files.viewer.epub

import me.zhanghai.android.files.viewer.common.ReadingProgressStore.EpubProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterWindowTest {
    @Test fun neighboursAreBoundedAndShortChaptersAreNotEvicted() {
        assertEquals(0..0, ChapterWindow.around(0..0, 1))
        assertEquals(0..1, ChapterWindow.around(0..0, 2000))
        assertEquals(41..47, ChapterWindow.around(42..46, 2000))
        assertEquals(1998..1999, ChapterWindow.around(1999..1999, 2000))
    }

    @Test fun placeholdersOnlyBlockExpansionOnTheirOwnSide() {
        val visible = 4..6
        assertEquals(visible, ChapterWindow.around(visible, 50, false, false))
        assertEquals(3..6, ChapterWindow.around(visible, 50, true, false))
        assertEquals(4..7, ChapterWindow.around(visible, 50, false, true))
        assertEquals(3..7, ChapterWindow.around(visible, 50, true, true))
        assertEquals(0..1, ChapterWindow.around(0..1, 50, true, false))
    }

    @Test fun existingProgressStillUsesScrollableHeight() {
        val old = EpubProgress(2, 0.75f)
        assertEquals(900, ChapterWindow.offset(old, 2100, 900))
        assertEquals(0, ChapterWindow.offset(old, 300, 900))
    }

    @Test fun restoreWhileTwoChaptersShareTheScreen() {
        // The next chapter starts 220 px below the top; the reading line is 80 px inside it.
        val saved = ChapterWindow.progress(7, -220, 400, 900)
        assertEquals(0f, saved.scrollFraction)
        assertEquals(0.2f, saved.anchorFraction)
        assertEquals(-220, ChapterWindow.offset(saved, 400, 900))
        assertEquals(-140, ChapterWindow.offset(saved, 800, 900))
    }

    @Test fun anchorSurvivesWindowChangesAndRotation() {
        val saved = ChapterWindow.progress(4, 2700, 6000, 900)
        assertEquals(2700, ChapterWindow.offset(saved, 6000, 900))
        assertEquals(1300, ChapterWindow.offset(saved, 3000, 600))
        for (previousChapterHeight in listOf(0, 240, 32000)) {
            val scroll = previousChapterHeight + ChapterWindow.offset(saved, 6000, 900)
            assertEquals(2700, scroll - previousChapterHeight)
        }
    }
}
