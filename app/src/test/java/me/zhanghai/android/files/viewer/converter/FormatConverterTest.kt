package me.zhanghai.android.files.viewer.converter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

class FormatConverterTest {

    private fun body(repeat: Int = 25): String =
        "这是一段用于测试电子书分章与防误切逻辑的正常小说正文内容。".repeat(repeat)

    @Test
    fun chapterSplitter_preservesVolumeResetAndFiltersInBodyFalsePositive() {
        val text = buildString {
            appendLine("第一卷 启程")
            appendLine("第一章 少年初醒")
            appendLine(body())
            appendLine("第二章 踏上旅途")
            appendLine(body())
            appendLine("第1章") // Anomalous short in-body line (< 200 chars) should be merged
            appendLine("他随口念了一句。")
            appendLine("第三章 试炼开始")
            appendLine(body())
            appendLine("第二卷 破局")
            appendLine("第1章 新的起点") // Volume reset to 1 WITH full body (> 200 chars) MUST be preserved
            appendLine(body())
            appendLine("第2章 风云再起")
            appendLine(body())
        }

        val plan = ChapterSplitter.analyze(
            openReader = { BufferedReader(StringReader(text)) },
            fallbackTitle = "测试小说",
            preset = SplitPreset.AUTO
        )

        // Expect: [第一卷 启程 · 第一章 少年初醒, 第二章 踏上旅途, 第三章 试炼开始, 第二卷 破局 · 第1章 新的起点, 第2章 风云再起]
        assertEquals(5, plan.chapters.size)
        assertTrue(plan.chapters[0].title.contains("第一章"))
        assertTrue(plan.chapters[1].title.contains("第二章"))
        assertTrue(plan.chapters[2].title.contains("第三章"))
        assertTrue(plan.chapters[3].title.contains("第1章 新的起点"))
        assertTrue(plan.chapters[4].title.contains("第2章 风云再起"))
    }

    @Test
    fun chapterSplitter_isolatesLeadingPlainTextTocBlock() {
        val text = buildString {
            // 10 consecutive empty TOC lines at start
            for (i in 1..10) {
                appendLine("第${i}章 目录占位标题")
            }
            appendLine()
            for (i in 1..3) {
                appendLine("第${i}章 真正正文开始")
                appendLine(body())
            }
        }

        val plan = ChapterSplitter.analyze(
            openReader = { BufferedReader(StringReader(text)) },
            fallbackTitle = "带目录的小说",
            preset = SplitPreset.AUTO
        )

        // Leading TOC should be isolated into 1 preface entry + 3 real chapters = 4 total (NOT 13).
        assertEquals(4, plan.chapters.size)
        assertEquals("前言与目录", plan.chapters[0].title)
        assertTrue(plan.chapters[1].title.contains("第1章"))
        assertTrue(plan.chapters[3].title.contains("第3章"))
    }

    @Test
    fun chapterSplitter_handlesDecoratedAndInlineCompressedTxt() {
        val decorated = buildString {
            appendLine("=== 第一章 初遇 ===")
            appendLine(body())
            appendLine("【第二章 决战】")
            appendLine(body())
            appendLine("☆、番外一 尾声")
            appendLine(body())
        }
        val decoratedPlan = ChapterSplitter.analyze(
            openReader = { BufferedReader(StringReader(decorated)) },
            fallbackTitle = "装饰标题",
            preset = SplitPreset.AUTO
        )
        assertEquals(3, decoratedPlan.chapters.size)
        assertEquals("第一章 初遇", decoratedPlan.chapters[0].title)
        assertEquals("第二章 决战", decoratedPlan.chapters[1].title)

        // Single-line compressed TXT (> 6000 chars, 1 line)
        val singleLine = "序言开头。第一章 陨落的天才　　${body(80)}。第二章 斗气大陆　　${body(80)}。第三章 退婚风波　　${body(80)}"
        val inlinePlan = ChapterSplitter.analyze(
            openReader = { BufferedReader(StringReader(singleLine)) },
            fallbackTitle = "单行压缩小说",
            preset = SplitPreset.AUTO
        )
        assertTrue(inlinePlan.usedInlineBreakExpansion)
        assertTrue(inlinePlan.chapters.size >= 3)
    }

    @Test
    fun xhtmlSanitizer_producesStrictXmlWithXhtmlEntitiesAndMobiMapping() {
        val dirtyMobiHtml = """
            <p align=center>Hello &nbsp; World &mdash; &ldquo;Quote&rdquo; & bare &amp;</p>
            <mbp:pagebreak/>
            <img recindex="00001">
            <img src="https://ebook.local/img/2">
            <script>alert('xss')</script>
            <div><b>Unclosed bold</div>
        """.trimIndent()

        val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
            title = "Test <Chapter> & 1",
            rawHtmlBody = dirtyMobiHtml,
            imageSrcMapper = { src ->
                when (src) {
                    "recindex:00001" -> "images/mobi_1.jpg"
                    "https://ebook.local/img/2" -> "images/mobi_2.png"
                    else -> null
                }
            }
        )

        assertTrue("Generated XHTML must pass strict XML validation", XhtmlSanitizer.isWellFormedXml(xhtml))
        assertFalse("Must not contain undeclared &nbsp;", xhtml.contains("&nbsp;"))
        assertFalse("Must not contain undeclared &mdash;", xhtml.contains("&mdash;"))
        assertFalse("Must not contain script tags", xhtml.contains("<script", ignoreCase = true))
        assertFalse("Must not contain undeclared mbp prefix", xhtml.contains("<mbp:"))
        assertTrue("Must map recindex image", xhtml.contains("images/mobi_1.jpg"))
        assertTrue("Must map ebook.local image", xhtml.contains("images/mobi_2.png"))
    }

    @Test
    fun encodingDetector_detectsUtf16LeAndGb18030WithAsciiHeader() {
        val tmpDir = java.nio.file.Files.createTempDirectory("enc_test").toFile()
        try {
            val utf16File = File(tmpDir, "utf16.txt")
            utf16File.writeBytes(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                    "第一章 你好世界".toByteArray(StandardCharsets.UTF_16LE)
            )
            assertEquals(StandardCharsets.UTF_16LE, EncodingDetector.detect(utf16File))

            val gbFile = File(tmpDir, "gbk_ascii_head.txt")
            val asciiBanner = "========================================\n".repeat(1200)
            val zhBody = "第一章 江湖夜雨十年灯，这是简体中文测试段落内容。\n".repeat(200)
            val gb18030 = Charset.forName("GB18030")
            gbFile.writeBytes(asciiBanner.toByteArray(StandardCharsets.US_ASCII) + zhBody.toByteArray(gb18030))
            val detected = EncodingDetector.detect(gbFile)
            assertTrue(
                "Expected GB18030/GBK for ASCII-headed GB file, got ${detected.name()}",
                detected.name().uppercase().startsWith("GB")
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun epubWriter_createsValidStoredMimetypeAndCompleteStructure() {
        val baos = ByteArrayOutputStream()
        EpubWriter(baos, bookTitle = "测试书籍", author = "作者").use { writer ->
            val ch1 = XhtmlSanitizer.buildPlainTextChapterXhtml(
                title = "第一章 测试",
                lines = sequenceOf("第一段内容", "", "第二段内容")
            )
            writer.addChapterXhtml("第一章 测试", ch1)
            writer.finish()
        }

        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(baos.toByteArray().inputStream()).use { zis ->
            var entry = zis.nextEntry
            var index = 0
            while (entry != null) {
                if (index == 0) {
                    assertEquals("mimetype", entry.name)
                }
                entries[entry.name] = zis.readBytes()
                index++
                entry = zis.nextEntry
            }
        }

        assertEquals("application/epub+zip", String(entries["mimetype"]!!, StandardCharsets.US_ASCII))
        assertTrue(entries.containsKey("META-INF/container.xml"))
        assertTrue(entries.containsKey("OEBPS/content.opf"))
        assertTrue(entries.containsKey("OEBPS/toc.ncx"))
        assertTrue(entries.containsKey("OEBPS/nav.xhtml"))
        assertTrue(entries.containsKey("OEBPS/ch_0001.xhtml"))
        assertTrue(XhtmlSanitizer.isWellFormedXml(String(entries["OEBPS/ch_0001.xhtml"]!!, StandardCharsets.UTF_8)))
        assertTrue(XhtmlSanitizer.isWellFormedXml(String(entries["OEBPS/content.opf"]!!, StandardCharsets.UTF_8)))
        assertTrue(XhtmlSanitizer.isWellFormedXml(String(entries["OEBPS/toc.ncx"]!!, StandardCharsets.UTF_8)))
        assertTrue(XhtmlSanitizer.isWellFormedXml(String(entries["OEBPS/nav.xhtml"]!!, StandardCharsets.UTF_8)))
    }

    @Test
    fun epubWriter_deduplicatesIdenticalImageAssetNamesAcrossChapters() {
        val baos = ByteArrayOutputStream()
        val p1: String
        val p2: String
        EpubWriter(baos, bookTitle = "多文件合并测试").use { writer ->
            p1 = writer.addImageAsset("asset_1.png", "image/png", byteArrayOf(1, 2, 3))
            p2 = writer.addImageAsset("asset_1.png", "image/png", byteArrayOf(4, 5, 6))
            writer.addChapterXhtml("第一章", XhtmlSanitizer.buildXhtmlShell("第一章", "<img src=\"$p1\"/>"))
            writer.addChapterXhtml("第二章", XhtmlSanitizer.buildXhtmlShell("第二章", "<img src=\"$p2\"/>"))
            writer.finish()
        }

        assertFalse("Duplicate image names must receive unique paths", p1 == p2)
        val entryNames = HashSet<String>()
        ZipInputStream(baos.toByteArray().inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                assertTrue("ZIP must not contain duplicate entry ${e.name}", entryNames.add(e.name))
                e = zis.nextEntry
            }
        }
        assertTrue(entryNames.contains("OEBPS/$p1"))
        assertTrue(entryNames.contains("OEBPS/$p2"))
    }

    @Test
    fun htmlToPlainText_preservesLiteralBackslashNAndSkipsHeadTitle() {
        val html = """
            <!DOCTYPE html>
            <html>
            <head><title>文档标题不应重复</title></head>
            <body>
              <h1>文档标题不应重复</h1>
              <p>Windows 路径：C:\notes\new.txt</p>
              <p>第一行<br/>第二行</p>
            </body>
            </html>
        """.trimIndent()

        val plain = XhtmlSanitizer.htmlToPlainText(html)
        assertTrue("Must preserve literal \\n in Windows path, got:\n$plain", plain.contains("""C:\notes\new.txt"""))
        assertEquals(
            "Must not duplicate <head><title> into body plain text",
            1,
            Regex("文档标题不应重复").findAll(plain).count()
        )
        assertTrue("Must convert <br/> to real newline", plain.contains("第一行\n第二行"))
    }

    @Test
    fun htmlToPlainText_preservesNestedCodeBlockNewlinesAndTableCellTabs() {
        val html = """
            <!DOCTYPE html>
            <html><body>
            <pre><code>if ok:
    print(1)
print(2)</code></pre>
            <table>
              <thead><tr><th>第一列</th><th>第二列</th></tr></thead>
              <tbody>
                <tr><td>12</td><td>34</td></tr>
                <tr><td>56</td><td>78</td></tr>
              </tbody>
            </table>
            </body></html>
        """.trimIndent()

        val plain = XhtmlSanitizer.htmlToPlainText(html)
        assertTrue(
            "Must preserve nested <pre><code> newlines and indentation, got:\n$plain",
            plain.contains("if ok:\n    print(1)\nprint(2)")
        )
        assertTrue("Must separate table header cells with tab, got:\n$plain", plain.contains("第一列\t第二列"))
        assertTrue("Must separate numeric table cells with tab, got:\n$plain", plain.contains("12\t34"))
        assertTrue("Must separate numeric table cells with tab, got:\n$plain", plain.contains("56\t78"))
    }

    @Test
    fun htmlToPlainText_preservesLeadingCodeIndentationAndSparseEdgeTableCells() {
        val codeHtml = "<html><body><pre><code>    a()\n    b()</code></pre></body></html>"
        assertEquals("    a()\n    b()", XhtmlSanitizer.htmlToPlainText(codeHtml))

        val sparseTableHtml = """
            <html><body>
            <table>
              <tr><td></td><td>34</td></tr>
              <tr><td>56</td><td></td></tr>
            </table>
            </body></html>
        """.trimIndent()
        val tablePlain = XhtmlSanitizer.htmlToPlainText(sparseTableHtml)
        assertEquals("\t34\n56\t", tablePlain)
    }
}
