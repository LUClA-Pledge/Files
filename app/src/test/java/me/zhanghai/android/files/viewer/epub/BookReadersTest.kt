package me.zhanghai.android.files.viewer.epub

import android.net.Uri
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isEbook
import me.zhanghai.android.files.file.isSupportedArchive
import me.zhanghai.android.files.settings.FileOpenAppCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BookReadersTest {
    @Test fun fileManagerAndReaderAgreeOnFormat() {
        for ((extension, format) in mapOf(
            "epub" to "epub", "mobi" to "mobi", "azw3" to "mobi", "azw" to "mobi",
            "fb2" to "fb2", "fbz" to "fb2", "FB2.ZIP" to "fb2"
        )) {
            val name = "novel.$extension"
            val type = MimeType.guessFromPath(name)
            assertTrue(name, type.isEbook)
            assertFalse(name, type.isSupportedArchive)
            assertEquals(name, FileOpenAppCategory.EBOOK, FileOpenAppCategory.forMimeType(type))
            assertEquals(name, format, BookReaders.resolve(name, "application/zip").extensionHint)
        }
        assertTrue(MimeType.guessFromPath("normal.zip").isSupportedArchive)
        assertFalse(MimeType.guessFromPath("novel.fb2.zip.bak").isEbook)
        assertFalse(MimeType.guessFromPath("novel.txt").isEbook)
        assertEquals("fb2", BookReaders.resolve("245", "application/x-fb2+xml").extensionHint)
    }

    @Test fun chapterLinksRoundTripWithoutTreatingTitlesAsUrlFragments() {
        val book = object : OpenedBook {
            override val bookTitle = "Test"
            override val chapters = listOf(EpubChapter("One", "OEBPS/том 1/#01.xhtml"))
            override fun readChapterHtml(index: Int) = "<p>Test</p>"
            override fun close() = Unit
        }
        val url = Uri.parse(book.chapterUrl(0))
        assertEquals(0, book.resolveChapter(url))
        assertNull(book.resolveChapter(url.buildUpon().authority("external.invalid").build()))
    }
}
