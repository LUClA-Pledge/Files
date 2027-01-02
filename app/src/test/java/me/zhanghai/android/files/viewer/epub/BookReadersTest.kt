package me.zhanghai.android.files.viewer.epub

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isEbook
import me.zhanghai.android.files.file.isSupportedArchive
import me.zhanghai.android.files.settings.FileOpenAppCategory
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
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

    @Test fun sharedSizeImportsLatestValidBookOnlyOnceAndKeepsPositionsSeparate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ReadingProgressStore
        val a = Uri.parse("content://books/a.epub")
        val b = Uri.parse("content://books/b.azw3")
        val history = context.getSharedPreferences("reading_progress_prefs", Context.MODE_PRIVATE)
        val key = "epub_${store.documentKey(null, a)}"
        val original = """{"chapter":2,"scroll":0.5,"anchor":0.6,"zoom":135,"updatedAt":20}"""
        history.edit()
            .putString(key, original)
            .putString("epub_${store.documentKey(null, b)}", """{"zoom":90,"updatedAt":10}""")
            .putString("epub_broken", "{")
            .putString("epub_invalid", """{"zoom":999,"updatedAt":40}""")
            .putString("pdf_other", """{"zoom":180,"updatedAt":50}""")
            .apply()
        assertEquals(135, store.getEbookTextZoom(context))
        assertEquals(original, history.getString(key, null))
        store.setEbookTextZoom(context, 150)
        store.saveEpubProgress(context, null, b, 7, 0.3f, 0.4f)
        assertEquals(150, store.getEbookTextZoom(context))
        assertEquals(ReadingProgressStore.EpubProgress(2, 0.5f, 0.6f), store.getEpubProgress(context, null, a))
        assertEquals(ReadingProgressStore.EpubProgress(7, 0.3f, 0.4f), store.getEpubProgress(context, null, b))
    }

    @Test fun bookSizeIsBoundedAndIndependentOfWebDocuments() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = ReadingProgressStore
        store.setWebDocTextZoom(context, 140)
        assertEquals(105, store.getEbookTextZoom(context))
        store.setEbookTextZoom(context, 300)
        assertEquals(220, store.getEbookTextZoom(context))
        store.setEbookTextZoom(context, 20)
        assertEquals(70, store.getEbookTextZoom(context))
        assertEquals(140, store.getWebDocTextZoom(context))
    }

    @Test fun fullDocumentsAndFragmentsShareTextDefaults() {
        val text = "<h2>Title</h2><p><strong>Text</strong><code>Code</code></p>"
        val document = "<html><head><style>p{font-size:22px}</style></head><body>$text</body></html>"
        for (source in listOf(document, text)) {
            val html = injectThemeStyle(source, "#000", "#fff", "#abc")
            assertTrue(html.contains(text))
            val head = html.substringBefore("</head>")
            assertTrue(head.contains("font-family: system-ui, sans-serif !important"))
            assertTrue(head.contains("font-size: 16px !important"))
            assertTrue(head.contains("font-size: 1rem !important"))
            assertTrue(head.indexOf("1rem") > head.indexOf("22px"))
        }
    }
}
