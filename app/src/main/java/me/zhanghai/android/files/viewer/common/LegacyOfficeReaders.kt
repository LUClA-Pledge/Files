/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.common

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.text.DecimalFormat
import kotlin.math.min

/**
 * Pure-Kotlin lightweight read-only parsers for legacy binary Office formats (.doc, .xls, .ppt)
 * backed by [Ole2CompoundFile].
 */
internal object LegacyDocReader {
    @Throws(IOException::class)
    fun convertToHtml(
        file: File,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        val ole = Ole2CompoundFile.open(file)
        val wordDoc = ole.readStream("WordDocument")
            ?: throw IOException("Missing WordDocument stream")
        if (wordDoc.size < 0x1B0) throw IOException("Invalid WordDocument header")
        val bb = ByteBuffer.wrap(wordDoc).order(ByteOrder.LITTLE_ENDIAN)
        val flags = bb.getShort(0x0A).toInt() and 0xFFFF
        if ((flags and 0x0100) != 0) {
            throw IOException("Encrypted .doc files are not supported")
        }
        val tableStreamName = if ((flags and 0x0200) != 0) "1Table" else "0Table"
        val tableBytes = ole.readStream(tableStreamName)
            ?: throw IOException("Missing $tableStreamName stream")

        val fcClx = bb.getInt(0x01A2)
        val lcbClx = bb.getInt(0x01A6)
        val rawText = if (fcClx >= 0 && lcbClx > 0 && fcClx + lcbClx <= tableBytes.size) {
            extractFromPieceTable(wordDoc, tableBytes, fcClx, lcbClx)
        } else {
            val ccpText = bb.getInt(0x004C)
            val fcMin = bb.getInt(0x0018)
            if (ccpText > 0 && fcMin >= 0 && fcMin + ccpText <= wordDoc.size) {
                String(wordDoc, fcMin, ccpText, Charset.forName("windows-1252"))
            } else {
                ""
            }
        }

        val bodyHtml = formatWordTextToHtml(rawText, borderHex, headerBgHex)
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8"/>
              <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
              <style>
                body { margin:0; padding:18px; background:$bgHex; color:$fgHex; font-family:sans-serif; line-height:1.65; word-break:break-word; }
                p { margin:0 0 10px; }
                table { width:100%; border-collapse:collapse; margin:12px 0; font-size:14px; }
                td { border:1px solid $borderHex; padding:6px 8px; vertical-align:top; }
              </style>
            </head>
            <body>$bodyHtml</body>
            </html>
        """.trimIndent()
    }

    private fun extractFromPieceTable(
        wordDoc: ByteArray,
        tableBytes: ByteArray,
        fcClx: Int,
        lcbClx: Int
    ): String {
        var pos = fcClx
        val end = fcClx + lcbClx
        val tableBb = ByteBuffer.wrap(tableBytes).order(ByteOrder.LITTLE_ENDIAN)
        while (pos < end) {
            val clxt = tableBytes[pos].toInt() and 0xFF
            if (clxt == 1) {
                if (pos + 3 > end) break
                val cbGrpprl = tableBb.getShort(pos + 1).toInt() and 0xFFFF
                pos += 3 + cbGrpprl
            } else if (clxt == 2) {
                if (pos + 5 > end) break
                val lcb = tableBb.getInt(pos + 1)
                pos += 5
                val pcdtEnd = min(end, pos + lcb)
                val pieceCount = (pcdtEnd - pos - 4) / 12
                if (pieceCount <= 0) break
                val cpStart = pos
                val pcdStart = pos + (pieceCount + 1) * 4
                val sb = StringBuilder()
                val cp1252 = Charset.forName("windows-1252")
                for (i in 0 until pieceCount) {
                    val cp0 = tableBb.getInt(cpStart + i * 4)
                    val cp1 = tableBb.getInt(cpStart + (i + 1) * 4)
                    val charCount = (cp1 - cp0).coerceAtLeast(0)
                    if (charCount == 0) continue
                    val pcdOff = pcdStart + i * 8
                    if (pcdOff + 8 > pcdtEnd) break
                    val fcRaw = tableBb.getInt(pcdOff + 2)
                    val isCompressed = (fcRaw and 0x40000000) != 0
                    val fc = fcRaw and 0x3FFFFFFF
                    if (isCompressed) {
                        val byteOffset = fc / 2
                        val safeLen = min(charCount, wordDoc.size - byteOffset).coerceAtLeast(0)
                        if (byteOffset >= 0 && safeLen > 0) {
                            sb.append(String(wordDoc, byteOffset, safeLen, cp1252))
                        }
                    } else {
                        val byteLen = charCount * 2
                        val safeLen = min(byteLen, wordDoc.size - fc).coerceAtLeast(0)
                        if (fc >= 0 && safeLen >= 2) {
                            sb.append(String(wordDoc, fc, safeLen and 0x7FFFFFFE, StandardCharsets.UTF_16LE))
                        }
                    }
                }
                return sb.toString()
            } else {
                break
            }
        }
        return ""
    }

    private fun formatWordTextToHtml(raw: String, borderHex: String, headerBgHex: String): String {
        val sb = StringBuilder()
        var inFieldCode = false
        val cleaned = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\u0013' -> inFieldCode = true
                '\u0014' -> inFieldCode = false
                '\u0015' -> inFieldCode = false
                '\u0001', '\u0008', '\u000C' -> {}
                else -> if (!inFieldCode) cleaned.append(ch)
            }
        }
        val lines = cleaned.toString().split('\r', '\n')
        var inTable = false
        for (line in lines) {
            if (line.contains('\u0007')) {
                val cells = line.split('\u0007').dropLastWhile { it.isEmpty() }
                if (cells.isNotEmpty()) {
                    if (!inTable) {
                        sb.append("<table>")
                        inTable = true
                    }
                    sb.append("<tr>")
                    for (c in cells) {
                        sb.append("<td>").append(escHtml(c.trim())).append("</td>")
                    }
                    sb.append("</tr>")
                }
            } else {
                if (inTable) {
                    sb.append("</table>")
                    inTable = false
                }
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    sb.append("<p>").append(escHtml(trimmed)).append("</p>")
                }
            }
        }
        if (inTable) sb.append("</table>")
        if (sb.isEmpty()) sb.append("<p>(Empty document)</p>")
        return sb.toString()
    }
}

internal data class LegacySheetData(
    val name: String,
    val rows: List<List<String>>,
    val columnCount: Int
)

internal object LegacyXlsReader {
    private const val MAX_ROWS = 4000
    private const val MAX_COLS = 100

    @Throws(IOException::class)
    fun readSheets(file: File): List<LegacySheetData> {
        val ole = Ole2CompoundFile.open(file)
        val stream = ole.readStream("Workbook") ?: ole.readStream("Book")
            ?: throw IOException("Missing Workbook stream")
        val bb = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN)

        val boundSheets = mutableListOf<Pair<Int, String>>()
        val sst = mutableListOf<String>()

        // Pass 1: Read Workbook Globals (BOUNDSHEET, SST, FILEPASS)
        var pos = 0
        while (pos + 4 <= stream.size) {
            val recId = bb.getShort(pos).toInt() and 0xFFFF
            val recLen = bb.getShort(pos + 2).toInt() and 0xFFFF
            val dataStart = pos + 4
            val nextPos = dataStart + recLen
            if (nextPos > stream.size) break

            when (recId) {
                0x002F -> throw IOException("Encrypted .xls files are not supported")
                0x0085 -> if (recLen >= 8) {
                    val bofOffset = bb.getInt(dataStart)
                    val name = readBiff8String(stream, dataStart + 6, recLen - 6, shortLen = true)
                    boundSheets += bofOffset to name.ifBlank { "Sheet ${boundSheets.size + 1}" }
                }
                0x00FC -> {
                    pos = parseSstWithContinues(stream, bb, pos, sst)
                    continue
                }
                0x000A -> {
                    // EOF of workbook globals
                    break
                }
            }
            pos = nextPos
        }

        if (boundSheets.isEmpty()) {
            val rows = parseSheetRecords(stream, bb, 0, sst)
            return listOf(toSheetData("Sheet1", rows))
        }

        return boundSheets.map { (bofOffset, name) ->
            val rows = parseSheetRecords(stream, bb, bofOffset, sst)
            toSheetData(name, rows)
        }
    }

    private fun parseSheetRecords(
        stream: ByteArray,
        bb: ByteBuffer,
        startOffset: Int,
        sst: List<String>
    ): Map<Int, MutableMap<Int, String>> {
        val cells = LinkedHashMap<Int, MutableMap<Int, String>>()
        var pos = startOffset
        var lastFormulaRow = -1
        var lastFormulaCol = -1
        val numFmt = DecimalFormat("0.##########")

        while (pos + 4 <= stream.size) {
            val recId = bb.getShort(pos).toInt() and 0xFFFF
            val recLen = bb.getShort(pos + 2).toInt() and 0xFFFF
            val d = pos + 4
            val nextPos = d + recLen
            if (nextPos > stream.size) break

            when (recId) {
                0x000A -> if (pos > startOffset) break
                0x00FD -> if (recLen >= 10) { // LABELSST
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    val idx = bb.getInt(d + 6)
                    if (r < MAX_ROWS && c < MAX_COLS && idx in sst.indices) {
                        cells.getOrPut(r) { LinkedHashMap() }[c] = sst[idx]
                    }
                }
                0x0204 -> if (recLen >= 8) { // LABEL
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    val text = readBiff8String(stream, d + 6, recLen - 6, shortLen = false)
                    if (r < MAX_ROWS && c < MAX_COLS) {
                        cells.getOrPut(r) { LinkedHashMap() }[c] = text
                    }
                }
                0x0203 -> if (recLen >= 14) { // NUMBER
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    val v = bb.getDouble(d + 6)
                    if (r < MAX_ROWS && c < MAX_COLS) {
                        cells.getOrPut(r) { LinkedHashMap() }[c] = numFmt.format(v)
                    }
                }
                0x027E -> if (recLen >= 10) { // RK
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    val v = decodeRk(bb.getInt(d + 6))
                    if (r < MAX_ROWS && c < MAX_COLS) {
                        cells.getOrPut(r) { LinkedHashMap() }[c] = numFmt.format(v)
                    }
                }
                0x00BD -> if (recLen >= 8) { // MULRK
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val cFirst = bb.getShort(d + 2).toInt() and 0xFFFF
                    val count = (recLen - 6) / 6
                    if (r < MAX_ROWS) {
                        val rowMap = cells.getOrPut(r) { LinkedHashMap() }
                        for (i in 0 until count) {
                            val c = cFirst + i
                            if (c < MAX_COLS) {
                                val v = decodeRk(bb.getInt(d + 4 + i * 6 + 2))
                                rowMap[c] = numFmt.format(v)
                            }
                        }
                    }
                }
                0x0205 -> if (recLen >= 8) { // BOOLERR
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    val valByte = stream[d + 6].toInt() and 0xFF
                    val isErr = stream[d + 7].toInt() != 0
                    if (!isErr && r < MAX_ROWS && c < MAX_COLS) {
                        cells.getOrPut(r) { LinkedHashMap() }[c] = if (valByte != 0) "TRUE" else "FALSE"
                    }
                }
                0x0006 -> if (recLen >= 20) { // FORMULA
                    val r = bb.getShort(d).toInt() and 0xFFFF
                    val c = bb.getShort(d + 2).toInt() and 0xFFFF
                    lastFormulaRow = r
                    lastFormulaCol = c
                    val b6 = stream[d + 12].toInt() and 0xFF
                    val b7 = stream[d + 13].toInt() and 0xFF
                    if (b6 != 0xFF || b7 != 0xFF) {
                        val v = bb.getDouble(d + 6)
                        if (r < MAX_ROWS && c < MAX_COLS) {
                            cells.getOrPut(r) { LinkedHashMap() }[c] = numFmt.format(v)
                        }
                    }
                }
                0x0207 -> if (lastFormulaRow in 0 until MAX_ROWS && lastFormulaCol in 0 until MAX_COLS) { // STRING
                    val text = readBiff8String(stream, d, recLen, shortLen = false)
                    cells.getOrPut(lastFormulaRow) { LinkedHashMap() }[lastFormulaCol] = text
                    lastFormulaRow = -1
                }
            }
            pos = nextPos
        }
        return cells
    }

    private fun parseSstWithContinues(
        stream: ByteArray,
        bb: ByteBuffer,
        sstPos: Int,
        out: MutableList<String>
    ): Int {
        val sstLen = bb.getShort(sstPos + 2).toInt() and 0xFFFF
        val chunks = mutableListOf<Pair<Int, Int>>()
        chunks += (sstPos + 4) to (sstPos + 4 + sstLen)
        var cursor = sstPos + 4 + sstLen
        while (cursor + 4 <= stream.size) {
            val id = bb.getShort(cursor).toInt() and 0xFFFF
            val len = bb.getShort(cursor + 2).toInt() and 0xFFFF
            if (id != 0x003C) break // CONTINUE
            chunks += (cursor + 4) to min(stream.size, cursor + 4 + len)
            cursor += 4 + len
        }

        // Flatten SST + CONTINUE segments (sufficient for typical spreadsheets; skips mid-string flags edge cases gracefully)
        var chunkIdx = 0
        var off = chunks[0].first + 8 // skip cstTotal(4) + cstUnique(4)
        val totalUnique = if (chunks[0].first + 8 <= chunks[0].second) bb.getInt(chunks[0].first + 4) else 0

        fun ensureBytes(need: Int): Boolean {
            while (chunkIdx < chunks.size && off + need > chunks[chunkIdx].second) {
                chunkIdx++
                if (chunkIdx < chunks.size) off = chunks[chunkIdx].first
            }
            return chunkIdx < chunks.size && off + need <= chunks[chunkIdx].second
        }

        while (out.size < totalUnique && chunkIdx < chunks.size) {
            if (!ensureBytes(3)) break
            val charCount = bb.getShort(off).toInt() and 0xFFFF
            val flags = stream[off + 2].toInt() and 0xFF
            off += 3
            val isUnicode = (flags and 0x01) != 0
            val hasExt = (flags and 0x04) != 0
            val hasRich = (flags and 0x08) != 0
            val rtRuns = if (hasRich && ensureBytes(2)) (bb.getShort(off).toInt() and 0xFFFF).also { off += 2 } else 0
            val extLen = if (hasExt && ensureBytes(4)) bb.getInt(off).also { off += 4 } else 0

            val sb = StringBuilder(charCount)
            var remaining = charCount
            var curUnicode = isUnicode
            while (remaining > 0 && chunkIdx < chunks.size) {
                if (off >= chunks[chunkIdx].second) {
                    chunkIdx++
                    if (chunkIdx >= chunks.size) break
                    off = chunks[chunkIdx].first
                    if (off < chunks[chunkIdx].second) {
                        curUnicode = (stream[off].toInt() and 0x01) != 0
                        off++
                    }
                }
                val availBytes = chunks[chunkIdx].second - off
                val bytesPerChar = if (curUnicode) 2 else 1
                val takeChars = min(remaining, availBytes / bytesPerChar)
                if (takeChars <= 0) break
                val byteLen = takeChars * bytesPerChar
                if (curUnicode) {
                    sb.append(String(stream, off, byteLen, StandardCharsets.UTF_16LE))
                } else {
                    sb.append(String(stream, off, byteLen, StandardCharsets.ISO_8859_1))
                }
                off += byteLen
                remaining -= takeChars
            }
            out += sb.toString()

            var skipBytes = rtRuns * 4 + extLen
            while (skipBytes > 0 && chunkIdx < chunks.size) {
                val avail = chunks[chunkIdx].second - off
                if (avail >= skipBytes) {
                    off += skipBytes
                    skipBytes = 0
                } else {
                    skipBytes -= avail
                    chunkIdx++
                    if (chunkIdx < chunks.size) off = chunks[chunkIdx].first
                }
            }
        }
        return cursor
    }

    private fun readBiff8String(buf: ByteArray, offset: Int, maxLen: Int, shortLen: Boolean): String {
        if (offset + (if (shortLen) 2 else 3) > buf.size) return ""
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val charCount = if (shortLen) buf[offset].toInt() and 0xFF else bb.getShort(offset).toInt() and 0xFFFF
        val flags = buf[offset + (if (shortLen) 1 else 2)].toInt() and 0xFF
        val strStart = offset + (if (shortLen) 2 else 3)
        val isUnicode = (flags and 0x01) != 0
        val byteLen = if (isUnicode) charCount * 2 else charCount
        val safeLen = min(byteLen, min(buf.size - strStart, maxLen - (if (shortLen) 2 else 3))).coerceAtLeast(0)
        if (safeLen == 0) return ""
        return if (isUnicode) {
            String(buf, strStart, safeLen and 0x7FFFFFFE, StandardCharsets.UTF_16LE)
        } else {
            String(buf, strStart, safeLen, StandardCharsets.ISO_8859_1)
        }
    }

    private fun decodeRk(rk: Int): Double {
        val base = if ((rk and 0x02) != 0) {
            (rk shr 2).toDouble()
        } else {
            val ieeeBits = (rk and 0xFFFFFFFC.toInt()).toLong() shl 32
            java.lang.Double.longBitsToDouble(ieeeBits)
        }
        return if ((rk and 0x01) != 0) base / 100.0 else base
    }

    private fun toSheetData(name: String, cells: Map<Int, Map<Int, String>>): LegacySheetData {
        if (cells.isEmpty()) return LegacySheetData(name, emptyList(), 0)
        val maxRow = cells.keys.maxOrNull() ?: 0
        val maxCol = cells.values.flatMap { it.keys }.maxOrNull() ?: 0
        val colCount = maxCol + 1
        val rows = ArrayList<List<String>>(maxRow + 1)
        for (r in 0..maxRow) {
            val rowMap = cells[r]
            if (rowMap == null) {
                rows += List(colCount) { "" }
            } else {
                rows += List(colCount) { c -> rowMap[c].orEmpty() }
            }
        }
        return LegacySheetData(name, rows, colCount)
    }
}

internal data class LegacySlideData(
    val number: Int,
    val title: String,
    val paragraphs: List<String>
)

internal object LegacyPptReader {
    private const val RT_SLIDE_CONTAINER = 1006
    private const val RT_MAIN_MASTER = 1016
    private const val RT_NOTES_CONTAINER = 1008
    private const val RT_TEXT_CHARS_ATOM = 4000
    private const val RT_TEXT_BYTES_ATOM = 4008

    @Throws(IOException::class)
    fun extractSlides(file: File): List<LegacySlideData> {
        val ole = Ole2CompoundFile.open(file)
        val doc = ole.readStream("PowerPoint Document")
            ?: throw IOException("Missing PowerPoint Document stream")
        val bb = ByteBuffer.wrap(doc).order(ByteOrder.LITTLE_ENDIAN)
        val slides = mutableListOf<LegacySlideData>()

        fun walk(start: Int, end: Int, insideSlide: Boolean, slideTexts: MutableList<String>) {
            var pos = start
            while (pos + 8 <= end) {
                val verInst = bb.getShort(pos).toInt() and 0xFFFF
                val ver = verInst and 0x0F
                val type = bb.getShort(pos + 2).toInt() and 0xFFFF
                val len = bb.getInt(pos + 4)
                val bodyStart = pos + 8
                val bodyEnd = min(end, bodyStart + len.coerceAtLeast(0))
                if (bodyEnd < bodyStart) break

                when {
                    type == RT_MAIN_MASTER || type == RT_NOTES_CONTAINER -> {
                        // Skip master & speaker notes containers
                    }
                    type == RT_SLIDE_CONTAINER -> {
                        val texts = mutableListOf<String>()
                        walk(bodyStart, bodyEnd, insideSlide = true, slideTexts = texts)
                        val clean = texts.flatMap { it.split('\r', '\n') }
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        val num = slides.size + 1
                        val title = clean.firstOrNull() ?: "Slide $num"
                        val body = if (clean.size > 1) clean.drop(1) else emptyList()
                        slides += LegacySlideData(num, title, body)
                    }
                    ver == 0x0F -> {
                        walk(bodyStart, bodyEnd, insideSlide, slideTexts)
                    }
                    insideSlide && type == RT_TEXT_CHARS_ATOM -> {
                        val safeLen = (bodyEnd - bodyStart) and 0x7FFFFFFE
                        if (safeLen > 0) {
                            slideTexts += String(doc, bodyStart, safeLen, StandardCharsets.UTF_16LE)
                        }
                    }
                    insideSlide && type == RT_TEXT_BYTES_ATOM -> {
                        val safeLen = bodyEnd - bodyStart
                        if (safeLen > 0) {
                            slideTexts += String(doc, bodyStart, safeLen, Charset.forName("windows-1252"))
                        }
                    }
                }
                pos = bodyEnd
            }
        }

        walk(0, doc.size, insideSlide = false, slideTexts = mutableListOf())
        return slides
    }
}

private fun escHtml(s: String): String = s
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
