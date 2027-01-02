package me.zhanghai.android.files.viewer.converter

import java.io.Closeable
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streaming EPUB 3 (+ EPUB 2 NCX compatibility) writer.
 * Writes each chapter directly into the ZIP stream as it is added so large books stay low-memory.
 */
class EpubWriter(
    outputStream: OutputStream,
    private val bookTitle: String,
    private val author: String = "",
    private val language: String = "zh-CN"
) : Closeable {

    private data class ChapterEntry(
        val id: String,
        val fileName: String,
        val title: String
    )

    private data class AssetEntry(
        val id: String,
        val fileName: String,
        val mimeType: String
    )

    private val zip = ZipOutputStream(outputStream)
    private val bookUid = "urn:uuid:${UUID.randomUUID()}"
    private val chapters = ArrayList<ChapterEntry>()
    private val assets = ArrayList<AssetEntry>()
    private val usedAssetPaths = HashSet<String>()
    private var nextAssetSeq = 0
    private var finalized = false

    init {
        writeMimetypeEntry()
        writeUtf8Entry(
            "META-INF/container.xml",
            """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""
        )
        writeUtf8Entry(
            "OEBPS/style.css",
            """body { line-height: 1.75; margin: 0; padding: 0; }
h1, h2, h3 { line-height: 1.35; margin: 0.9em 0 0.5em 0; }
p { margin: 0.55em 0; text-indent: 2em; }
img { max-width: 100%; height: auto; display: block; margin: 0.8em auto; }
pre { overflow-x: auto; padding: 10px; border-radius: 6px; }
blockquote { margin: 0.8em 0; padding-left: 12px; border-left: 3px solid currentColor; opacity: 0.85; }
table { border-collapse: collapse; width: 100%; margin: 12px 0; }
th, td { border: 1px solid currentColor; padding: 6px 8px; }"""
        )
    }

    fun addImageAsset(fileName: String, mimeType: String, bytes: ByteArray): String {
        val base = fileName.substringAfterLast('/').substringBeforeLast('.').ifBlank { "img" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val ext = fileName.substringAfterLast('.', "").lowercase()
            .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "bin"
        var candidate = "images/$base.$ext"
        while (!usedAssetPaths.add(candidate)) {
            nextAssetSeq++
            candidate = "images/${base}_$nextAssetSeq.$ext"
        }
        val id = "img_${assets.size + 1}"
        assets += AssetEntry(id = id, fileName = candidate, mimeType = mimeType)
        writeBytesEntry("OEBPS/$candidate", bytes)
        return candidate
    }

    fun addChapterXhtml(title: String, xhtmlDocument: String) {
        val idx = chapters.size + 1
        val fileName = "ch_%04d.xhtml".format(idx)
        val id = "ch_%04d".format(idx)
        chapters += ChapterEntry(id = id, fileName = fileName, title = title)
        writeUtf8Entry("OEBPS/$fileName", xhtmlDocument)
    }

    fun finish() {
        if (finalized) return
        finalized = true
        writeNavXhtml()
        writeTocNcx()
        writeContentOpf()
        zip.finish()
    }

    override fun close() {
        try {
            if (!finalized) finish()
        } finally {
            zip.close()
        }
    }

    private fun writeMimetypeEntry() {
        val bytes = "application/epub+zip".toByteArray(StandardCharsets.US_ASCII)
        val crc = CRC32().apply { update(bytes) }.value
        val entry = ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun writeUtf8Entry(path: String, content: String) {
        writeBytesEntry(path, content.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBytesEntry(path: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun writeNavXhtml() {
        val safeTitle = XhtmlSanitizer.escapeXml(bookTitle)
        val items = chapters.joinToString("\n") { ch ->
            """      <li><a href="${ch.fileName}">${XhtmlSanitizer.escapeXml(ch.title)}</a></li>"""
        }
        writeUtf8Entry(
            "OEBPS/nav.xhtml",
            """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="$language">
<head>
  <meta charset="utf-8"/>
  <title>$safeTitle</title>
</head>
<body>
  <nav epub:type="toc" id="toc">
    <h1>$safeTitle</h1>
    <ol>
$items
    </ol>
  </nav>
</body>
</html>"""
        )
    }

    private fun writeTocNcx() {
        val safeTitle = XhtmlSanitizer.escapeXml(bookTitle)
        val navPoints = chapters.mapIndexed { index, ch ->
            val order = index + 1
            """    <navPoint id="navPoint-$order" playOrder="$order">
      <navLabel><text>${XhtmlSanitizer.escapeXml(ch.title)}</text></navLabel>
      <content src="${ch.fileName}"/>
    </navPoint>"""
        }.joinToString("\n")
        writeUtf8Entry(
            "OEBPS/toc.ncx",
            """<?xml version="1.0" encoding="UTF-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <head>
    <meta name="dtb:uid" content="$bookUid"/>
    <meta name="dtb:depth" content="1"/>
    <meta name="dtb:totalPageCount" content="0"/>
    <meta name="dtb:maxPageNumber" content="0"/>
  </head>
  <docTitle><text>$safeTitle</text></docTitle>
  <navMap>
$navPoints
  </navMap>
</ncx>"""
        )
    }

    private fun writeContentOpf() {
        val safeTitle = XhtmlSanitizer.escapeXml(bookTitle)
        val creatorTag = if (author.isNotBlank()) {
            "\n    <dc:creator>${XhtmlSanitizer.escapeXml(author)}</dc:creator>"
        } else {
            ""
        }
        val manifestItems = buildString {
            append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
            append("""    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""").append('\n')
            append("""    <item id="css" href="style.css" media-type="text/css"/>""").append('\n')
            for (ch in chapters) {
                append("""    <item id="${ch.id}" href="${ch.fileName}" media-type="application/xhtml+xml"/>""").append('\n')
            }
            for (asset in assets) {
                append("""    <item id="${asset.id}" href="${asset.fileName}" media-type="${asset.mimeType}"/>""").append('\n')
            }
        }
        val spineItems = chapters.joinToString("\n") { ch ->
            """    <itemref idref="${ch.id}"/>"""
        }
        writeUtf8Entry(
            "OEBPS/content.opf",
            """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="BookId">$bookUid</dc:identifier>
    <dc:title>$safeTitle</dc:title>$creatorTag
    <dc:language>$language</dc:language>
  </metadata>
  <manifest>
$manifestItems  </manifest>
  <spine toc="ncx">
$spineItems
  </spine>
</package>"""
        )
    }
}
