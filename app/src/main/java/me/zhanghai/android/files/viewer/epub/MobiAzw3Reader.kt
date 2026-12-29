/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.epub

import me.zhanghai.android.files.viewer.common.ViewerInput
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

internal data class MobiChapter(
    val title: String,
    val html: String
)

internal class OpenedMobiBook(
    val bookTitle: String,
    val chapters: List<MobiChapter>,
    val images: Map<Int, Pair<String, ByteArray>>,
    private val handle: ViewerInput.LocalFileHandle
) : AutoCloseable {
    override fun close() {
        handle.close()
    }
}

/**
 * Pure-Kotlin zero-dependency reader for unencrypted .mobi / .azw3 / .azw e-books
 * (PalmDB + PalmDOC LZ77 decompression + MOBI/KF8 header & embedded image extraction).
 */
internal object MobiAzw3Reader {

    @Throws(IOException::class)
    fun open(handle: ViewerInput.LocalFileHandle): OpenedMobiBook {
        val file = handle.file
        RandomAccessFile(file, "r").use { raf ->
            if (file.length() < 80) throw IOException("Invalid MOBI/AZW3 file")
            val pdbHeader = ByteArray(78)
            raf.readFully(pdbHeader)
            val fallbackTitle = String(pdbHeader, 0, 32, StandardCharsets.UTF_8)
                .substringBefore('\u0000')
                .trim()
                .ifBlank { file.nameWithoutExtension }
            val numRecords = u16BE(pdbHeader, 76)
            if (numRecords <= 1) throw IOException("Empty MOBI/AZW3 record table")

            val recordOffsets = LongArray(numRecords)
            val entryBuf = ByteArray(8)
            for (i in 0 until numRecords) {
                raf.readFully(entryBuf)
                recordOffsets[i] = u32BE(entryBuf, 0)
            }

            fun readRecord(index: Int): ByteArray {
                if (index < 0 || index >= numRecords) return ByteArray(0)
                val start = recordOffsets[index]
                val end = if (index + 1 < numRecords) recordOffsets[index + 1] else file.length()
                val len = (end - start).toInt().coerceAtLeast(0)
                if (len == 0) return ByteArray(0)
                val buf = ByteArray(len)
                raf.seek(start)
                raf.readFully(buf)
                return buf
            }

            var headerRecIndex = 0
            var headerRec = readRecord(0)
            if (headerRec.size < 16) throw IOException("Corrupt MOBI header")

            // Check for combo MOBI6 + KF8 (BOUNDARY record)
            val boundaryIndex = findBoundaryRecord(numRecords, ::readRecord)
            if (boundaryIndex in 1 until numRecords - 1) {
                val kf8Header = readRecord(boundaryIndex + 1)
                if (kf8Header.size >= 24 && String(kf8Header, 16, 4, StandardCharsets.US_ASCII) == "MOBI") {
                    headerRecIndex = boundaryIndex + 1
                    headerRec = kf8Header
                }
            }

            val compression = u16BE(headerRec, 0)
            val textRecordCount = u16BE(headerRec, 8)
            val encryptionType = u16BE(headerRec, 12)
            if (encryptionType != 0) {
                throw IOException("DRM-encrypted MOBI/AZW3 files are not supported")
            }
            if (compression != 1 && compression != 2) {
                throw IOException("Unsupported MOBI compression ($compression; HuffCDic not supported)")
            }

            var encoding = StandardCharsets.UTF_8
            var firstImageIndex = headerRecIndex + textRecordCount + 1
            var extraDataFlags = 0
            var bookTitle = fallbackTitle

            if (headerRec.size >= 136 && String(headerRec, 16, 4, StandardCharsets.US_ASCII) == "MOBI") {
                val codePage = u32BE(headerRec, 28).toInt()
                encoding = when (codePage) {
                    65001 -> StandardCharsets.UTF_8
                    1252 -> Charset.forName("windows-1252")
                    else -> StandardCharsets.UTF_8
                }
                val fullNameOffset = u32BE(headerRec, 84).toInt()
                val fullNameLength = u32BE(headerRec, 88).toInt()
                if (fullNameOffset > 0 && fullNameLength > 0 && fullNameOffset + fullNameLength <= headerRec.size) {
                    val parsedTitle = String(headerRec, fullNameOffset, fullNameLength, encoding).trim()
                    if (parsedTitle.isNotEmpty()) bookTitle = parsedTitle
                }
                val imgIdx = u32BE(headerRec, 108).toInt()
                if (imgIdx > 0) {
                    firstImageIndex = if (headerRecIndex > 0) headerRecIndex + imgIdx else imgIdx
                }
                val mobiHeaderLen = u32BE(headerRec, 20).toInt()
                if (mobiHeaderLen >= 228 && headerRec.size >= 244) {
                    extraDataFlags = u16BE(headerRec, 242)
                }
            }

            // Decompress text records
            val textOut = ByteArrayOutputStream(textRecordCount * 4096)
            val startTextRec = headerRecIndex + 1
            val endTextRec = minOf(numRecords - 1, headerRecIndex + textRecordCount)
            for (i in startTextRec..endTextRec) {
                val rawRec = readRecord(i)
                val trimmed = stripExtraData(rawRec, extraDataFlags)
                val decoded = if (compression == 2) decompressPalmDoc(trimmed) else trimmed
                textOut.write(decoded)
            }
            var htmlText = String(textOut.toByteArray(), encoding)

            // Extract embedded images
            val images = LinkedHashMap<Int, Pair<String, ByteArray>>()
            var imgIndex = 1
            for (i in firstImageIndex until numRecords) {
                val rec = readRecord(i)
                val mime = sniffImageMime(rec)
                if (mime != null) {
                    images[imgIndex] = mime to rec
                    imgIndex++
                }
            }

            // Rewrite <img recindex="NNNN"> / kindle:embed:... to virtual URLs
            htmlText = RECINDEX_REGEX.replace(htmlText) { m ->
                val idx = m.groupValues[1].toIntOrNull() ?: 0
                "src=\"https://ebook.local/img/$idx\""
            }
            htmlText = KINDLE_EMBED_REGEX.replace(htmlText) { m ->
                val idx = m.groupValues[1].toIntOrNull(16)?.plus(1) ?: 0
                "https://ebook.local/img/$idx"
            }

            val chapters = splitIntoChapters(htmlText, bookTitle)
            return OpenedMobiBook(bookTitle, chapters, images, handle)
        }
    }

    private fun findBoundaryRecord(numRecords: Int, readRecord: (Int) -> ByteArray): Int {
        val scanLimit = minOf(numRecords, 64)
        for (i in 1 until scanLimit) {
            val rec = readRecord(i)
            if (rec.size == 8 && String(rec, StandardCharsets.US_ASCII) == "BOUNDARY") {
                return i
            }
        }
        return -1
    }

    private fun stripExtraData(rec: ByteArray, flags: Int): ByteArray {
        if (flags == 0 || rec.isEmpty()) return rec
        var end = rec.size
        var f = flags ushr 1
        while (f != 0 && end > 0) {
            if ((f and 1) != 0) {
                var size = 0
                var shift = 0
                while (end > 0) {
                    val b = rec[--end].toInt() and 0xFF
                    size = size or ((b and 0x7F) shl shift)
                    if ((b and 0x80) != 0) break
                    shift += 7
                }
                end = (end - (size - 1)).coerceAtLeast(0)
            }
            f = f ushr 1
        }
        if ((flags and 1) != 0 && end > 0) {
            val mb = (rec[end - 1].toInt() and 0x03) + 1
            end = (end - mb).coerceAtLeast(0)
        }
        return if (end == rec.size) rec else rec.copyOf(end)
    }

    private fun decompressPalmDoc(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size * 2)
        var i = 0
        while (i < src.size) {
            val c = src[i++].toInt() and 0xFF
            when {
                c == 0 -> out.write(0)
                c in 1..8 -> {
                    val count = minOf(c, src.size - i)
                    out.write(src, i, count)
                    i += count
                }
                c <= 0x7F -> out.write(c)
                c >= 0xC0 -> {
                    out.write(' '.code)
                    out.write(c xor 0x80)
                }
                else -> {
                    if (i >= src.size) break
                    val next = src[i++].toInt() and 0xFF
                    val pair = (c shl 8) or next
                    val distance = (pair ushr 3) and 0x07FF
                    val length = (pair and 0x07) + 3
                    val current = out.toByteArray()
                    if (distance in 1..current.size) {
                        var pos = current.size - distance
                        repeat(length) {
                            val b = if (pos < current.size) current[pos] else out.toByteArray()[pos]
                            out.write(b.toInt() and 0xFF)
                            pos++
                        }
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun splitIntoChapters(rawHtml: String, bookTitle: String): List<MobiChapter> {
        val cleanBody = extractBodyOrAll(rawHtml)
        val parts = PAGEBREAK_REGEX.split(cleanBody).filter { it.isNotBlank() }
        val chunks = if (parts.size >= 2) {
            parts
        } else {
            val headingParts = HEADING_SPLIT_REGEX.split(cleanBody).filter { it.isNotBlank() }
            if (headingParts.size >= 2) headingParts else chunkByLength(cleanBody, 48_000)
        }
        return chunks.mapIndexed { idx, chunk ->
            val heading = HEADING_TITLE_REGEX.find(chunk)?.groupValues?.get(1)
                ?.replace(TAG_REGEX, "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: if (chunks.size == 1) bookTitle else "Section ${idx + 1}"
            MobiChapter(title = heading, html = chunk)
        }
    }

    private fun extractBodyOrAll(html: String): String {
        val bodyStart = html.indexOf("<body", ignoreCase = true)
        if (bodyStart < 0) return html
        val gt = html.indexOf('>', bodyStart)
        if (gt < 0) return html
        val bodyEnd = html.lastIndexOf("</body>", ignoreCase = true)
        return if (bodyEnd > gt) html.substring(gt + 1, bodyEnd) else html.substring(gt + 1)
    }

    private fun chunkByLength(html: String, targetLen: Int): List<String> {
        if (html.length <= targetLen) return listOf(html)
        val out = mutableListOf<String>()
        var start = 0
        while (start < html.length) {
            var end = minOf(html.length, start + targetLen)
            if (end < html.length) {
                val pClose = html.indexOf("</p>", end)
                if (pClose in end until minOf(html.length, end + 2048)) {
                    end = pClose + 4
                }
            }
            out += html.substring(start, end)
            start = end
        }
        return out
    }

    private fun sniffImageMime(bytes: ByteArray): String? {
        if (bytes.size < 8) return null
        return when {
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() -> "image/png"
            bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() -> "image/gif"
            bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte() -> "image/bmp"
            else -> null
        }
    }

    private fun u16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32BE(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private val RECINDEX_REGEX = Regex("""recindex\s*=\s*["']?(\d+)["']?""", RegexOption.IGNORE_CASE)
    private val KINDLE_EMBED_REGEX = Regex("""kindle:embed:([0-9a-fA-F]+)(?:\?[^"'\s>]*)?""", RegexOption.IGNORE_CASE)
    private val PAGEBREAK_REGEX = Regex("""<mbp:pagebreak\s*/?>""", RegexOption.IGNORE_CASE)
    private val HEADING_SPLIT_REGEX = Regex("""(?=<h[12][\s>])""", RegexOption.IGNORE_CASE)
    private val HEADING_TITLE_REGEX = Regex("""<h[1-3][^>]*>(.*?)</h[1-3]>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TAG_REGEX = Regex("""<[^>]+>""")
}
