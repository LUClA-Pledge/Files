package me.zhanghai.android.files.viewer.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubNativeReaderTest {

    @Test
    fun transitionPolicy_slideAndCoverTransformsAreDistinctAndContinuous() {
        val width = 1080f
        val dragNext = ReaderPageTransitionPolicy.drag(
            deltaPx = -300f,
            pageExtentPx = width,
            hasPrevious = true,
            hasNext = true
        )
        assertEquals(ReaderTurnDirection.NEXT, dragNext.direction)
        assertEquals(-300f, dragNext.offsetPx, 0.01f)

        val slide = ReaderPageTransitionPolicy.transforms(dragNext, EpubPageMode.SLIDE)
        assertEquals(-300f, slide.current.translationX, 0.01f)
        assertNotNull(slide.next)
        assertEquals(780f, slide.next!!.translationX, 0.01f)
        assertTrue(slide.currentOnTop)

        val cover = ReaderPageTransitionPolicy.transforms(dragNext, EpubPageMode.COVER)
        assertEquals(-300f, cover.current.translationX, 0.01f)
        assertNotNull(cover.next)
        assertEquals(0f, cover.next!!.translationX, 0.01f)
        assertTrue(cover.currentOnTop)

        val dragPrev = ReaderPageTransitionPolicy.drag(
            deltaPx = 240f,
            pageExtentPx = width,
            hasPrevious = true,
            hasNext = true
        )
        val coverPrev = ReaderPageTransitionPolicy.transforms(dragPrev, EpubPageMode.COVER)
        assertEquals(0f, coverPrev.current.translationX, 0.01f)
        assertEquals(-840f, coverPrev.previous!!.translationX, 0.01f)
        assertFalse(coverPrev.currentOnTop)
    }

    @Test
    fun scrollPolicy_crossesPagesAndChaptersSeamlesslyWithoutDroppingDelta() {
        // Cross forward into next page/chapter
        val nextCross = ReaderScrollPolicy.apply(
            offsetPx = -950f,
            deltaPx = -100f,
            previousExtentPx = 1000f,
            currentExtentPx = 1000f,
            viewportExtentPx = 800f,
            hasPrevious = true,
            hasNext = true
        )
        assertEquals(ReaderScrollCrossing.NEXT, nextCross.crossing)
        assertEquals(-50f, nextCross.offsetPx, 0.01f)

        // Cross backward into previous page/chapter
        val prevCross = ReaderScrollPolicy.apply(
            offsetPx = -20f,
            deltaPx = 80f,
            previousExtentPx = 1000f,
            currentExtentPx = 1000f,
            viewportExtentPx = 800f,
            hasPrevious = true,
            hasNext = true
        )
        assertEquals(ReaderScrollCrossing.PREVIOUS, prevCross.crossing)
        assertEquals(-940f, prevCross.offsetPx, 0.01f)

        // Clamps at top boundary when no previous page exists
        val topClamp = ReaderScrollPolicy.apply(
            offsetPx = -10f,
            deltaPx = 50f,
            previousExtentPx = 0f,
            currentExtentPx = 1000f,
            viewportExtentPx = 800f,
            hasPrevious = false,
            hasNext = true
        )
        assertNull(topClamp.crossing)
        assertTrue(topClamp.hitBoundary)
        assertEquals(0f, topClamp.offsetPx, 0.01f)
    }

    @Test
    fun extractBlocks_extractsHeadingsParagraphsAndImages() {
        val html = """
            <html><body>
              <h1>第一章 今夜有流星雨</h1>
              <p>她一脸不屑，“第一名有什么了不起？用不着总挂在嘴边。”</p>
              <p>第二段<br/>换行后的第三段</p>
              <div><img src="images/pic1.jpg"/></div>
            </body></html>
        """.trimIndent()

        val blocks = EpubNativePaginator.extractBlocks(
            rawHtml = html,
            chapterTitle = "第一章",
            resolveImagePath = { it },
            measureImageSize = { 800 to 600 }
        )

        assertEquals(5, blocks.size)
        assertTrue(blocks[0] is ChapterContentBlock.Heading)
        assertEquals("第一章 今夜有流星雨", (blocks[0] as ChapterContentBlock.Heading).text)
        assertTrue(blocks[1] is ChapterContentBlock.Paragraph)
        assertEquals("第二段", (blocks[2] as ChapterContentBlock.Paragraph).text)
        assertEquals("换行后的第三段", (blocks[3] as ChapterContentBlock.Paragraph).text)
        assertTrue(blocks[4] is ChapterContentBlock.Image)
        assertEquals("images/pic1.jpg", (blocks[4] as ChapterContentBlock.Image).resolvedPath)
    }
}
