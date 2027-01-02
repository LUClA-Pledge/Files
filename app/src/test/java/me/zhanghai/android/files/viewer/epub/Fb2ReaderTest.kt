package me.zhanghai.android.files.viewer.epub

import android.net.Uri
import me.zhanghai.android.files.viewer.common.ViewerInput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class Fb2ReaderTest {
    @get:Rule val folder = TemporaryFolder()

    private fun handle(bytes: ByteArray): ViewerInput.LocalFileHandle {
        val file = folder.newFile().apply { writeBytes(bytes) }
        return ViewerInput.LocalFileHandle(file, deleteOnClose = true)
    }

    private fun archive(entries: ZipOutputStream.() -> Unit): ViewerInput.LocalFileHandle {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use(entries)
        return ViewerInput.LocalFileHandle(file, deleteOnClose = true)
    }

    @Test
    fun utf8NestedChaptersPreserveFormattingAndResolveNotesBothWays() {
        val xml = """
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"
                         xmlns:l="http://www.w3.org/1999/xlink">
              <description><title-info><book-title>春 &amp; 秋</book-title></title-info></description>
              <body>
                <section><title><p>上卷</p></title>
                  <section id="start"><title><p>第一章</p></title>
                    <p>雪<emphasis>落</emphasis> <strong>无声</strong><a type="note" l:href="#n1">1</a></p>
                    <poem><stanza><v>一行</v><v>二行</v></stanza></poem>
                  </section>
                  <section><title><p>第二章</p></title><p>风起</p></section>
                </section>
              </body>
              <body name="notes"><section id="n1"><title><p>注一</p></title>
                <p>注释正文<a href="#start">返回</a></p>
              </section></body>
            </FictionBook>
        """.trimIndent()
        val handle = handle(("\uFEFF" + xml).toByteArray())
        Fb2Reader.open(handle).use { book ->
            assertTrue(handle.file.exists())
            assertEquals("春 & 秋", book.bookTitle)
            assertEquals(listOf("上卷 · 第一章", "第二章", "注一"), book.chapters.map { it.title })
            val first = book.readChapterHtml(0)
            assertTrue(first.contains("<h2>上卷</h2><h2>第一章</h2>"))
            assertTrue(first.contains("<p>雪<em>落</em> <strong>无声</strong>"))
            assertTrue(first.contains("<div>一行</div><div>二行</div>"))
            assertTrue(first.contains("href=\"https://epub.vfiles/${book.chapters[2].entryPath}\""))
            assertFalse(first.contains("风起"))
            assertTrue(book.readChapterHtml(1).contains("<p>风起</p>"))
            val note = book.readChapterHtml(2)
            assertTrue(note.contains("注释正文"))
            assertTrue(note.contains("href=\"https://epub.vfiles/${book.chapters[0].entryPath}\""))
        }
        assertFalse(handle.file.exists())
    }

    @Test
    fun zipDetectedBySignatureAndDeclaredCyrillicEncoding() {
        val xml = """
            <?xml version='1.0' encoding = 'windows-1251'?>
            <f:FictionBook xmlns:f="http://www.gribuser.ru/xml/fictionbook/2.0">
              <f:body><f:p>Привет, мир!</f:p></f:body>
            </f:FictionBook>
        """.trimIndent()
        val handle = archive {
            putNextEntry(ZipEntry("readme.txt"))
            write("metadata".toByteArray())
            putNextEntry(ZipEntry("books/Книга.FB2"))
            write(xml.toByteArray(Charset.forName("windows-1251")))
            putNextEntry(ZipEntry("extra/"))
        }
        Fb2Reader.open(handle).use { book ->
            assertEquals(1, book.chapters.size)
            assertEquals("<p>Привет, мир!</p>", book.readChapterHtml(0))
        }
        assertFalse(handle.file.exists())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onlyEmbeddedRasterImagesAreServedAndMarkupIsEscaped() {
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val xml = """
            <FictionBook xmlns:x="http://www.w3.org/1999/xlink">
              <body><section>
                <p><![CDATA[<script>evil()</script>]]> &amp; <a href="javascript:evil()">text</a></p>
                <image x:href="#photo" alt="&quot;&lt;alt&gt;"/>
                <image href="https://outside.invalid/a.png"/><image href="#vector"/>
              </section></body>
              <binary id="photo" content-type="image/png">${png.chunked(20).joinToString("\n")}</binary>
              <binary id="vector" content-type="image/png">PHN2Zy8+</binary>
            </FictionBook>
        """.trimIndent()
        Fb2Reader.open(handle(xml.toByteArray())).use { book ->
            val html = book.readChapterHtml(0)
            assertTrue(html.contains("&lt;script&gt;evil()&lt;/script&gt; &amp;"))
            assertTrue(html.contains("alt=\"&quot;&lt;alt&gt;\""))
            assertFalse(html.contains("javascript:"))
            assertFalse(html.contains("outside.invalid"))
            val src = Regex("src=\"([^\"]+)\"").findAll(html).single().groupValues[1]
            val response = checkNotNull(book.interceptResource(Uri.parse(src)))
            assertEquals("image/png", response.mimeType)
            val bytes = checkNotNull(response.data).use { it.readBytes() }
            assertArrayEquals(Base64.getDecoder().decode(png), bytes)
            assertNull(book.interceptResource(Uri.parse(src.replace("epub.vfiles", "outside.invalid"))))
        }
    }

    @Test
    fun invalidDocumentsAndDtdLeaveHandleWithCaller() {
        val book = "<FictionBook><body><p>text</p></body></FictionBook>"
        for (xml in listOf(
            "<html><body><p>text</p></body></html>",
            "<FictionBook><body/></FictionBook>",
            "<!DOCTYPE FictionBook>$book",
            "<!DOCTYPE FictionBook SYSTEM 'file:///invalid.dtd'>$book",
            "<FictionBook><body>" + "<section>".repeat(65) + "<p>text</p>" +
                "</section>".repeat(65) + "</body></FictionBook>"
        )) {
            handle(xml.toByteArray()).use { handle ->
                assertThrows(Exception::class.java) { Fb2Reader.open(handle) }
                assertTrue(handle.file.exists())
            }
        }
    }

    @Test
    fun rejectsAmbiguousArchiveAndCountsInflatedBytesOfNonBookEntries() {
        val xml = "<FictionBook><body><p>ok</p></body></FictionBook>".toByteArray()
        archive {
            putNextEntry(ZipEntry("a.fb2"))
            write(xml)
            putNextEntry(ZipEntry("b.fb2"))
            write(xml)
        }.use { handle ->
            assertThrows(IllegalArgumentException::class.java) { Fb2Reader.open(handle) }
            assertTrue(handle.file.exists())
        }
        archive {
            putNextEntry(ZipEntry("a.fb2"))
            write(xml)
            putNextEntry(ZipEntry("other.dat"))
            val block = ByteArray(64 * 1024)
            repeat(24 * 16) { write(block) }
        }.use { handle ->
            assertThrows(IllegalArgumentException::class.java) { Fb2Reader.open(handle) }
        }
    }
}
