/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.coil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Xml
import androidx.core.graphics.createBitmap
import me.zhanghai.android.appiconloader.AppIconLoader
import me.zhanghai.android.files.compat.getPackageArchiveInfoCompat
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isCsvOrTsv
import me.zhanghai.android.files.file.isDocx
import me.zhanghai.android.files.file.isEpub
import me.zhanghai.android.files.file.isOdp
import me.zhanghai.android.files.file.isOds
import me.zhanghai.android.files.file.isOdt
import me.zhanghai.android.files.file.isPptx
import me.zhanghai.android.files.file.isRtf
import me.zhanghai.android.files.file.isTextOrCode
import me.zhanghai.android.files.file.isXlsx
import me.zhanghai.android.files.viewer.text.detectCharset
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Extracts thumbnails for split-APK bundles (.xapk/.apks/.apkm), embedded Office/ODF/EPUB
 * thumbnails, and renders lightweight canvas miniature cards for text/table/Office documents.
 */
object DocumentAndBundleThumbnailHelper {
    private const val MAX_EMBEDDED_IMAGE_BYTES = 4L * 1024L * 1024L
    private const val MAX_SPLIT_BASE_APK_BYTES = 120L * 1024L * 1024L
    private const val MAX_TEXT_SAMPLE_BYTES = 8192
    private const val MAX_PREVIEW_LINES = 8
    private const val MAX_TABLE_ROWS = 6
    private const val MAX_TABLE_COLS = 4

    private val SPLIT_APK_EXTENSIONS = setOf("xapk", "apks", "apkm")

    private val PLAIN_TEXT_EXTENSIONS = setOf(
        "txt", "log", "md", "markdown", "json", "xml", "yaml", "yml",
        "ini", "cfg", "conf", "properties", "sh", "py", "kt", "java", "js", "ts", "css", "html"
    )

    private val OFFICE_THUMBNAIL_PATHS = listOf(
        "docprops/thumbnail.jpeg",
        "docprops/thumbnail.jpg",
        "docprops/thumbnail.png",
        "docprops/thumbnail.bmp",
        "thumbnails/thumbnail.png",
        "thumbnails/thumbnail.jpeg",
        "thumbnails/thumbnail.jpg"
    )

    private val SPLIT_APK_ICON_NAMES = setOf("icon.png", "icon.jpg", "icon.jpeg", "icon.webp")

    fun isSplitApkBundle(extension: String): Boolean =
        extension.lowercase(Locale.ROOT) in SPLIT_APK_EXTENSIONS

    fun supportsDocumentPreview(mimeType: MimeType, extension: String): Boolean {
        val ext = extension.lowercase(Locale.ROOT)
        return mimeType.isDocx || ext == "docx" ||
            mimeType.isOdt || ext == "odt" ||
            mimeType.isRtf || ext == "rtf" ||
            mimeType.isXlsx || ext == "xlsx" ||
            mimeType.isOds || ext == "ods" ||
            mimeType.isCsvOrTsv || ext == "csv" || ext == "tsv" ||
            mimeType.isPptx || ext == "pptx" ||
            mimeType.isOdp || ext == "odp" ||
            mimeType.isEpub || ext == "epub" ||
            mimeType.isTextOrCode || ext in PLAIN_TEXT_EXTENSIONS
    }

    /**
     * Extracts the app icon from a split-APK bundle (.xapk / .apks / .apkm).
     * Prefers an embedded root `icon.png`, falling back to inspecting the bundled base APK.
     */
    fun extractSplitApkIcon(
        file: File,
        context: Context,
        appIconLoader: AppIconLoader,
        targetSizePx: Int
    ): Bitmap? {
        if (!file.isFile || !file.canRead()) return null
        return runCatching {
            ZipFile(file).use { zip ->
                val iconEntry = findEntryByNames(zip, SPLIT_APK_ICON_NAMES)
                if (iconEntry != null && iconEntry.size in 1..MAX_EMBEDDED_IMAGE_BYTES) {
                    decodeSampledBitmapFromZip(zip, iconEntry, targetSizePx)?.let { return@use it }
                }
                val apkEntry = findBestInnerApkEntry(zip) ?: return@use null
                if (apkEntry.size <= 0L || apkEntry.size > MAX_SPLIT_BASE_APK_BYTES) {
                    return@use null
                }
                val tempApk = File.createTempFile("split_apk_icon_", ".apk", context.cacheDir)
                try {
                    zip.getInputStream(apkEntry).use { input ->
                        tempApk.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                    val pkgInfo = context.packageManager
                        .getPackageArchiveInfoCompat(tempApk.path, 0)
                        ?.apply {
                            applicationInfo?.apply {
                                sourceDir = tempApk.path
                                publicSourceDir = tempApk.path
                            }
                        }
                    val appInfo = pkgInfo?.applicationInfo ?: return@use null
                    appIconLoader.loadIcon(appInfo)
                } finally {
                    tempApk.delete()
                }
            }
        }.getOrNull()
    }

    /**
     * Produces a thumbnail bitmap for documents:
     * 1. Embedded thumbnail/cover inside Office/ODF/EPUB ZIP packages when available.
     * 2. Lightweight canvas miniature preview card for DOCX/ODT/RTF, XLSX/ODS/CSV/TSV,
     *    PPTX/ODP, and plain text/code/log files.
     */
    fun loadDocumentThumbnail(
        file: File,
        mimeType: MimeType,
        extension: String,
        targetSizePx: Int
    ): Bitmap? {
        if (!file.isFile || !file.canRead() || file.length() <= 0L) return null
        val ext = extension.lowercase(Locale.ROOT)
        val size = targetSizePx.coerceIn(128, 256)

        if (mimeType.isEpub || ext == "epub") {
            return extractEpubCover(file, size)
        }

        val isZipDocument = mimeType.isDocx || ext == "docx" ||
            mimeType.isOdt || ext == "odt" ||
            mimeType.isXlsx || ext == "xlsx" ||
            mimeType.isOds || ext == "ods" ||
            mimeType.isPptx || ext == "pptx" ||
            mimeType.isOdp || ext == "odp"

        if (isZipDocument) {
            extractEmbeddedOfficeThumbnail(file, size)?.let { return it }
        }

        return when {
            mimeType.isXlsx || ext == "xlsx" -> {
                val rows = extractXlsxPreviewRows(file)
                if (rows.isEmpty()) null
                else renderTableCard(size, "XLSX", 0xFF217346.toInt(), 0xFFE6F4EA.toInt(), rows)
            }
            mimeType.isOds || ext == "ods" -> {
                val rows = extractOdsPreviewRows(file)
                if (rows.isEmpty()) null
                else renderTableCard(size, "ODS", 0xFF217346.toInt(), 0xFFE6F4EA.toInt(), rows)
            }
            mimeType.isCsvOrTsv || ext == "csv" || ext == "tsv" -> {
                val isTsv = ext == "tsv" || mimeType.value == "text/tab-separated-values"
                val rows = extractDelimitedPreviewRows(file, isTsv)
                if (rows.isEmpty()) null
                else renderTableCard(
                    size,
                    if (isTsv) "TSV" else "CSV",
                    0xFF1E7E5A.toInt(),
                    0xFFE6F4EE.toInt(),
                    rows
                )
            }
            mimeType.isDocx || ext == "docx" -> {
                val lines = extractDocxPreviewLines(file)
                if (lines.isEmpty()) null
                else renderTextDocumentCard(size, "DOCX", 0xFF2B579A.toInt(), lines, isMonospace = false)
            }
            mimeType.isOdt || ext == "odt" -> {
                val lines = extractOdtPreviewLines(file)
                if (lines.isEmpty()) null
                else renderTextDocumentCard(size, "ODT", 0xFF2B579A.toInt(), lines, isMonospace = false)
            }
            mimeType.isRtf || ext == "rtf" -> {
                val lines = extractRtfPreviewLines(file)
                if (lines.isEmpty()) null
                else renderTextDocumentCard(size, "RTF", 0xFF3A6EA5.toInt(), lines, isMonospace = false)
            }
            mimeType.isPptx || ext == "pptx" -> {
                val lines = extractPptxPreviewLines(file)
                if (lines.isEmpty()) null
                else renderSlideCard(size, "PPTX", 0xFFD24726.toInt(), lines)
            }
            mimeType.isOdp || ext == "odp" -> {
                val lines = extractOdpPreviewLines(file)
                if (lines.isEmpty()) null
                else renderSlideCard(size, "ODP", 0xFFD24726.toInt(), lines)
            }
            mimeType.isTextOrCode || ext in PLAIN_TEXT_EXTENSIONS -> {
                val lines = extractPlainTextPreviewLines(file)
                if (lines.isEmpty()) null
                else {
                    val (label, accent, mono) = textStyleFor(ext)
                    renderTextDocumentCard(size, label, accent, lines, isMonospace = mono)
                }
            }
            else -> null
        }
    }

    private fun textStyleFor(ext: String): Triple<String, Int, Boolean> = when (ext) {
        "log" -> Triple("LOG", 0xFFB45309.toInt(), true)
        "md", "markdown" -> Triple("MD", 0xFF2563EB.toInt(), false)
        "json" -> Triple("JSON", 0xFF5B4B8A.toInt(), true)
        "xml", "html" -> Triple(ext.uppercase(Locale.ROOT), 0xFF0F766E.toInt(), true)
        "yaml", "yml" -> Triple("YAML", 0xFF6D28D9.toInt(), true)
        "txt" -> Triple("TXT", 0xFF475569.toInt(), false)
        else -> Triple(
            ext.takeIf { it.isNotEmpty() && it.length <= 4 }?.uppercase(Locale.ROOT) ?: "TXT",
            0xFF475569.toInt(),
            true
        )
    }

    private fun findEntryByNames(zip: ZipFile, lowerNames: Set<String>): ZipEntry? {
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val normalized = entry.name.trimStart('/').lowercase(Locale.ROOT)
            if (normalized in lowerNames) return entry
        }
        return null
    }

    private fun findBestInnerApkEntry(zip: ZipFile): ZipEntry? {
        var baseEntry: ZipEntry? = null
        var fallbackEntry: ZipEntry? = null
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val lower = entry.name.lowercase(Locale.ROOT)
            if (!lower.endsWith(".apk")) continue
            val fileName = lower.substringAfterLast('/')
            if (fileName == "base.apk" || fileName.startsWith("base-master") || fileName == "universal.apk") {
                baseEntry = entry
                break
            }
            if (fallbackEntry == null ||
                (!fileName.startsWith("split_config.") && !fileName.startsWith("config."))
            ) {
                fallbackEntry = entry
            }
        }
        return baseEntry ?: fallbackEntry
    }

    private fun extractEmbeddedOfficeThumbnail(file: File, targetSizePx: Int): Bitmap? =
        runCatching {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val normalized = entry.name.trimStart('/').lowercase(Locale.ROOT)
                    if (normalized in OFFICE_THUMBNAIL_PATHS &&
                        entry.size in 1..MAX_EMBEDDED_IMAGE_BYTES
                    ) {
                        return@use decodeSampledBitmapFromZip(zip, entry, targetSizePx)
                    }
                }
                null
            }
        }.getOrNull()

    private fun extractEpubCover(file: File, targetSizePx: Int): Bitmap? =
        runCatching {
            ZipFile(file).use { zip ->
                var bestCover: ZipEntry? = null
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val lower = entry.name.lowercase(Locale.ROOT)
                    val isImg = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                        lower.endsWith(".png") || lower.endsWith(".webp")
                    if (!isImg || entry.size !in 1..MAX_EMBEDDED_IMAGE_BYTES) continue
                    val baseName = lower.substringAfterLast('/').substringBeforeLast('.')
                    if (baseName == "cover" || baseName.contains("cover")) {
                        bestCover = entry
                        if (baseName == "cover") break
                    }
                }
                bestCover?.let { decodeSampledBitmapFromZip(zip, it, targetSizePx) }
            }
        }.getOrNull()

    private fun decodeSampledBitmapFromZip(
        zip: ZipFile,
        entry: ZipEntry,
        targetSizePx: Int
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDim / (sampleSize * 2) >= targetSizePx) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun extractPlainTextPreviewLines(file: File): List<String> =
        runCatching {
            val bytes = readLeadingBytes(file, MAX_TEXT_SAMPLE_BYTES)
            if (bytes.isEmpty() || looksBinary(bytes)) return@runCatching emptyList()
            val charset = bytes.detectCharset()
            val text = String(bytes, charset).removePrefix("\uFEFF")
            collectNonBlankLines(text, MAX_PREVIEW_LINES)
        }.getOrDefault(emptyList())

    private fun extractDelimitedPreviewRows(file: File, isTsv: Boolean): List<List<String>> =
        runCatching {
            val bytes = readLeadingBytes(file, MAX_TEXT_SAMPLE_BYTES)
            if (bytes.isEmpty() || looksBinary(bytes)) return@runCatching emptyList()
            val charset = bytes.detectCharset()
            val text = String(bytes, charset).removePrefix("\uFEFF")
            val delimiter = if (isTsv) '\t' else ','
            val rows = mutableListOf<List<String>>()
            for (rawLine in text.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                val cells = parseSimpleDelimitedLine(trimmed, delimiter, MAX_TABLE_COLS)
                if (cells.any { it.isNotBlank() }) {
                    rows += cells
                    if (rows.size >= MAX_TABLE_ROWS) break
                }
            }
            rows
        }.getOrDefault(emptyList())

    private fun parseSimpleDelimitedLine(
        line: String,
        delimiter: Char,
        maxCols: Int
    ): List<String> {
        val result = ArrayList<String>(maxCols)
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length && result.size < maxCols) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delimiter && !inQuotes -> {
                    result += sb.toString().trim()
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
            i++
        }
        if (result.size < maxCols) {
            result += sb.toString().trim()
        }
        return result
    }

    private fun extractDocxPreviewLines(file: File): List<String> =
        runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("word/document.xml") ?: return@use emptyList()
                zip.getInputStream(entry).use { input ->
                    parseParagraphTexts(input, paragraphTag = "p", textTag = "t", MAX_PREVIEW_LINES)
                }
            }
        }.getOrDefault(emptyList())

    private fun extractOdtPreviewLines(file: File): List<String> =
        runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("content.xml") ?: return@use emptyList()
                zip.getInputStream(entry).use { input ->
                    parseOdfParagraphTexts(input, MAX_PREVIEW_LINES)
                }
            }
        }.getOrDefault(emptyList())

    private fun extractPptxPreviewLines(file: File): List<String> =
        runCatching {
            ZipFile(file).use { zip ->
                val slideEntry = zip.getEntry("ppt/slides/slide1.xml")
                    ?: findFirstMatchingEntry(zip, "ppt/slides/slide", ".xml")
                    ?: return@use emptyList()
                zip.getInputStream(slideEntry).use { input ->
                    parseParagraphTexts(input, paragraphTag = "p", textTag = "t", maxLines = 6)
                }
            }
        }.getOrDefault(emptyList())

    private fun extractOdpPreviewLines(file: File): List<String> =
        runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("content.xml") ?: return@use emptyList()
                zip.getInputStream(entry).use { input ->
                    parseOdfParagraphTexts(input, maxLines = 6)
                }
            }
        }.getOrDefault(emptyList())

    private fun extractRtfPreviewLines(file: File): List<String> =
        runCatching {
            val bytes = readLeadingBytes(file, MAX_TEXT_SAMPLE_BYTES)
            if (bytes.isEmpty()) return@runCatching emptyList()
            val raw = String(bytes, Charsets.ISO_8859_1)
            if (!raw.trimStart().startsWith("{\\rtf")) return@runCatching emptyList()
            val plain = stripRtfToText(raw)
            collectNonBlankLines(plain, MAX_PREVIEW_LINES)
        }.getOrDefault(emptyList())

    private fun stripRtfToText(rtf: String): String {
        val sb = StringBuilder()
        var depth = 0
        var skipDepth = Int.MAX_VALUE
        var i = 0
        val n = rtf.length
        while (i < n && sb.length < 1024) {
            when (val c = rtf[i]) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    if (depth <= skipDepth) skipDepth = Int.MAX_VALUE
                    depth = (depth - 1).coerceAtLeast(0)
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= n) break
                    val next = rtf[i]
                    if (next == '\\' || next == '{' || next == '}') {
                        if (depth < skipDepth) sb.append(next)
                        i++
                    } else if (next == '\'') {
                        // Skip hex escape \'xx
                        i = (i + 3).coerceAtMost(n)
                    } else if (next == '*') {
                        skipDepth = minOf(skipDepth, depth)
                        i++
                    } else {
                        val wordStart = i
                        while (i < n && rtf[i].isLetter()) i++
                        val word = rtf.substring(wordStart, i)
                        if (i < n && (rtf[i] == '-' || rtf[i].isDigit())) {
                            if (rtf[i] == '-') i++
                            while (i < n && rtf[i].isDigit()) i++
                        }
                        if (i < n && rtf[i] == ' ') i++
                        if (word in RTF_SKIP_GROUPS) {
                            skipDepth = minOf(skipDepth, depth)
                        } else if (depth < skipDepth && (word == "par" || word == "line")) {
                            sb.append('\n')
                        } else if (depth < skipDepth && word == "tab") {
                            sb.append(' ')
                        }
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (depth < skipDepth && c >= ' ') sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    private val RTF_SKIP_GROUPS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "listtable"
    )

    private fun extractXlsxPreviewRows(file: File): List<List<String>> =
        runCatching {
            ZipFile(file).use { zip ->
                val sheetEntry = zip.getEntry("xl/worksheets/sheet1.xml")
                    ?: findFirstMatchingEntry(zip, "xl/worksheets/sheet", ".xml")
                    ?: return@use emptyList()

                // First pass: stream only the first MAX_TABLE_ROWS rows of sheet1.xml.
                val rawRows = mutableListOf<List<Pair<String?, String>>>()
                val neededSharedIndices = HashSet<Int>()

                zip.getInputStream(sheetEntry).use { input ->
                    val parser = newXmlParser(input)
                    var event = parser.eventType
                    var inRow = false
                    var currentRow = mutableListOf<Pair<String?, String>>()
                    var cellType: String? = null
                    var cellValue = StringBuilder()
                    var inCellValue = false
                    var inInlineText = false

                    while (event != XmlPullParser.END_DOCUMENT) {
                        when (event) {
                            XmlPullParser.START_TAG -> {
                                when (parser.name) {
                                    "row" -> {
                                        inRow = true
                                        currentRow = mutableListOf()
                                    }
                                    "c" -> if (inRow && currentRow.size < MAX_TABLE_COLS) {
                                        cellType = parser.getAttributeValue(null, "t")
                                        cellValue.setLength(0)
                                    }
                                    "v" -> if (inRow && currentRow.size < MAX_TABLE_COLS) {
                                        inCellValue = true
                                    }
                                    "t" -> if (inRow && currentRow.size < MAX_TABLE_COLS && cellType == "inlineStr") {
                                        inInlineText = true
                                    }
                                }
                            }
                            XmlPullParser.TEXT -> {
                                if (inCellValue || inInlineText) {
                                    cellValue.append(parser.text)
                                }
                            }
                            XmlPullParser.END_TAG -> {
                                when (parser.name) {
                                    "v" -> inCellValue = false
                                    "t" -> inInlineText = false
                                    "c" -> if (inRow && currentRow.size < MAX_TABLE_COLS) {
                                        val value = cellValue.toString().trim()
                                        if (cellType == "s") {
                                            value.toIntOrNull()?.let { neededSharedIndices += it }
                                        }
                                        currentRow += (cellType to value)
                                        cellType = null
                                    }
                                    "row" -> {
                                        inRow = false
                                        if (currentRow.any { it.second.isNotEmpty() }) {
                                            rawRows += currentRow
                                            if (rawRows.size >= MAX_TABLE_ROWS) break
                                        }
                                    }
                                }
                            }
                        }
                        event = parser.next()
                    }
                }

                if (rawRows.isEmpty()) return@use emptyList()

                // Second pass: resolve only the needed shared string indices and stop early.
                val sharedStrings = if (neededSharedIndices.isNotEmpty()) {
                    loadNeededSharedStrings(zip, neededSharedIndices)
                } else {
                    emptyMap()
                }

                rawRows.map { row ->
                    row.map { (type, value) ->
                        if (type == "s") {
                            value.toIntOrNull()?.let { sharedStrings[it] }.orEmpty()
                        } else {
                            value
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())

    private fun loadNeededSharedStrings(zip: ZipFile, needed: Set<Int>): Map<Int, String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyMap()
        val result = HashMap<Int, String>(needed.size)
        val maxNeeded = needed.maxOrNull() ?: return emptyMap()
        zip.getInputStream(entry).use { input ->
            val parser = newXmlParser(input)
            var event = parser.eventType
            var index = 0
            var inSi = false
            var inT = false
            val sb = StringBuilder()

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "si" -> {
                            inSi = true
                            sb.setLength(0)
                        }
                        "t" -> if (inSi && index in needed) inT = true
                    }
                    XmlPullParser.TEXT -> if (inT) sb.append(parser.text)
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "t" -> inT = false
                        "si" -> {
                            if (index in needed) {
                                result[index] = sb.toString().trim()
                                if (result.size >= needed.size) break
                            }
                            index++
                            inSi = false
                            if (index > maxNeeded) break
                        }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun extractOdsPreviewRows(file: File): List<List<String>> =
        runCatching {
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("content.xml") ?: return@use emptyList()
                val rows = mutableListOf<List<String>>()
                zip.getInputStream(entry).use { input ->
                    val parser = newXmlParser(input)
                    var event = parser.eventType
                    var inRow = false
                    var inCell = false
                    var inP = false
                    var currentRow = mutableListOf<String>()
                    val cellText = StringBuilder()

                    while (event != XmlPullParser.END_DOCUMENT) {
                        when (event) {
                            XmlPullParser.START_TAG -> when (parser.name) {
                                "table-row" -> {
                                    inRow = true
                                    currentRow = mutableListOf()
                                }
                                "table-cell" -> if (inRow && currentRow.size < MAX_TABLE_COLS) {
                                    inCell = true
                                    cellText.setLength(0)
                                }
                                "p" -> if (inCell) inP = true
                            }
                            XmlPullParser.TEXT -> if (inP) cellText.append(parser.text)
                            XmlPullParser.END_TAG -> when (parser.name) {
                                "p" -> inP = false
                                "table-cell" -> if (inCell) {
                                    inCell = false
                                    currentRow += cellText.toString().trim()
                                }
                                "table-row" -> if (inRow) {
                                    inRow = false
                                    if (currentRow.any { it.isNotEmpty() }) {
                                        rows += currentRow
                                        if (rows.size >= MAX_TABLE_ROWS) break
                                    }
                                }
                            }
                        }
                        event = parser.next()
                    }
                }
                rows
            }
        }.getOrDefault(emptyList())

    private fun parseParagraphTexts(
        input: InputStream,
        paragraphTag: String,
        textTag: String,
        maxLines: Int
    ): List<String> {
        val lines = mutableListOf<String>()
        val parser = newXmlParser(input)
        var event = parser.eventType
        var inParagraph = false
        var inText = false
        val sb = StringBuilder()

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    paragraphTag -> {
                        inParagraph = true
                        sb.setLength(0)
                    }
                    textTag -> if (inParagraph) inText = true
                }
                XmlPullParser.TEXT -> if (inText) sb.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    textTag -> inText = false
                    paragraphTag -> if (inParagraph) {
                        inParagraph = false
                        val line = sb.toString().replace(Regex("\\s+"), " ").trim()
                        if (line.isNotEmpty()) {
                            lines += line
                            if (lines.size >= maxLines) break
                        }
                    }
                }
            }
            event = parser.next()
        }
        return lines
    }

    private fun parseOdfParagraphTexts(input: InputStream, maxLines: Int): List<String> {
        val lines = mutableListOf<String>()
        val parser = newXmlParser(input)
        var event = parser.eventType
        var inBlock = false
        val sb = StringBuilder()

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "p" || parser.name == "h") {
                        inBlock = true
                        sb.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> if (inBlock) sb.append(parser.text)
                XmlPullParser.END_TAG -> {
                    if ((parser.name == "p" || parser.name == "h") && inBlock) {
                        inBlock = false
                        val line = sb.toString().replace(Regex("\\s+"), " ").trim()
                        if (line.isNotEmpty()) {
                            lines += line
                            if (lines.size >= maxLines) break
                        }
                    }
                }
            }
            event = parser.next()
        }
        return lines
    }

    private fun findFirstMatchingEntry(zip: ZipFile, prefix: String, suffix: String): ZipEntry? {
        var best: ZipEntry? = null
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            if (entry.name.startsWith(prefix) && entry.name.endsWith(suffix)) {
                if (best == null || entry.name < best.name) {
                    best = entry
                }
            }
        }
        return best
    }

    private fun newXmlParser(input: InputStream): XmlPullParser =
        Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(input, null)
        }

    private fun readLeadingBytes(file: File, maxBytes: Int): ByteArray {
        val buffer = ByteArray(maxBytes)
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < maxBytes) {
                val read = input.read(buffer, offset, maxBytes - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == maxBytes) buffer else buffer.copyOf(offset)
        }
    }

    private fun looksBinary(bytes: ByteArray): Boolean {
        val checkLen = minOf(bytes.size, 512)
        // Skip UTF-16 files which naturally contain zero bytes.
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return false
        }
        var nulCount = 0
        for (i in 0 until checkLen) {
            if (bytes[i] == 0.toByte()) {
                nulCount++
                if (nulCount > 2) return true
            }
        }
        return false
    }

    private fun collectNonBlankLines(text: String, maxLines: Int): List<String> {
        val lines = mutableListOf<String>()
        for (raw in text.lineSequence()) {
            val cleaned = raw.replace('\t', ' ').trim()
            if (cleaned.isNotEmpty()) {
                lines += cleaned
                if (lines.size >= maxLines) break
            }
        }
        return lines
    }

    // -------------------------------------------------------------------------
    // Canvas Miniature Card Renderers
    // -------------------------------------------------------------------------

    private fun renderTextDocumentCard(
        size: Int,
        badge: String,
        headerColor: Int,
        lines: List<String>,
        isMonospace: Boolean
    ): Bitmap {
        val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()

        // Clean paper background
        canvas.drawColor(0xFFFAFAFC.toInt())

        val headerHeight = s * 0.25f
        drawHeaderBanner(canvas, s, headerHeight, badge, headerColor)

        val paddingX = s * 0.08f
        val maxTextWidth = s - paddingX * 2f

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1E293B.toInt()
            textSize = s * 0.082f
            typeface = if (isMonospace) Typeface.MONOSPACE else Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF475569.toInt()
            textSize = s * 0.072f
            typeface = if (isMonospace) Typeface.MONOSPACE else Typeface.SANS_SERIF
        }

        var y = headerHeight + s * 0.12f
        val lineStep = s * 0.102f
        for ((index, line) in lines.withIndex()) {
            if (y > s - s * 0.05f) break
            val paint = if (index == 0) titlePaint else bodyPaint
            val clipped = clipTextToWidth(line, paint, maxTextWidth)
            canvas.drawText(clipped, paddingX, y, paint)
            y += lineStep
        }
        return bitmap
    }

    private fun renderTableCard(
        size: Int,
        badge: String,
        headerColor: Int,
        headerRowBg: Int,
        rows: List<List<String>>
    ): Bitmap {
        val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()

        canvas.drawColor(0xFFFAFAFC.toInt())

        val headerHeight = s * 0.24f
        drawHeaderBanner(canvas, s, headerHeight, badge, headerColor)

        val margin = s * 0.06f
        val gridLeft = margin
        val gridTop = headerHeight + margin
        val gridRight = s - margin
        val gridBottom = s - margin
        val colCount = rows.maxOfOrNull { it.size }?.coerceIn(2, MAX_TABLE_COLS) ?: 3
        val rowCount = rows.size.coerceIn(3, MAX_TABLE_ROWS)
        val cellW = (gridRight - gridLeft) / colCount
        val cellH = (gridBottom - gridTop) / rowCount

        // Highlight first row as table header
        val headerRowPaint = Paint().apply { color = headerRowBg }
        canvas.drawRect(gridLeft, gridTop, gridRight, gridTop + cellH, headerRowPaint)

        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFCBD5E1.toInt()
            strokeWidth = (s * 0.008f).coerceAtLeast(1f)
            style = Paint.Style.STROKE
        }
        // Horizontal lines
        for (r in 0..rowCount) {
            val y = gridTop + r * cellH
            canvas.drawLine(gridLeft, y, gridRight, y, gridPaint)
        }
        // Vertical lines
        for (c in 0..colCount) {
            val x = gridLeft + c * cellW
            canvas.drawLine(x, gridTop, x, gridBottom, gridPaint)
        }

        val headerCellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF14532D.toInt()
            textSize = (cellH * 0.56f).coerceIn(s * 0.055f, s * 0.078f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF334155.toInt()
            textSize = (cellH * 0.52f).coerceIn(s * 0.052f, s * 0.072f)
            typeface = Typeface.SANS_SERIF
        }

        val cellPadX = s * 0.02f
        for (r in rows.indices) {
            if (r >= rowCount) break
            val row = rows[r]
            val paint = if (r == 0) headerCellPaint else cellPaint
            val fm = paint.fontMetrics
            val baseline = gridTop + r * cellH + cellH / 2f - (fm.ascent + fm.descent) / 2f
            for (c in 0 until colCount) {
                val cellVal = row.getOrNull(c).orEmpty()
                if (cellVal.isEmpty()) continue
                val clipped = clipTextToWidth(cellVal, paint, (cellW - cellPadX * 2f).coerceAtLeast(4f))
                canvas.drawText(clipped, gridLeft + c * cellW + cellPadX, baseline, paint)
            }
        }
        return bitmap
    }

    private fun renderSlideCard(
        size: Int,
        badge: String,
        headerColor: Int,
        lines: List<String>
    ): Bitmap {
        val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()

        canvas.drawColor(0xFFFFFAF8.toInt())

        val headerHeight = s * 0.25f
        drawHeaderBanner(canvas, s, headerHeight, badge, headerColor)

        val padX = s * 0.09f
        val maxW = s - padX * 2f

        // Slide title
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1E293B.toInt()
            textSize = s * 0.092f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        var y = headerHeight + s * 0.16f
        val titleText = clipTextToWidth(lines.first(), titlePaint, maxW)
        canvas.drawText(titleText, padX, y, titlePaint)

        // Accent divider bar
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = headerColor }
        val barTop = y + s * 0.045f
        canvas.drawRoundRect(
            RectF(padX, barTop, padX + s * 0.28f, barTop + s * 0.022f),
            s * 0.01f,
            s * 0.01f,
            dividerPaint
        )

        // Bullet points
        val bulletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF475569.toInt()
            textSize = s * 0.072f
            typeface = Typeface.SANS_SERIF
        }
        y = barTop + s * 0.13f
        val bulletStep = s * 0.105f
        for (i in 1 until lines.size) {
            if (y > s - s * 0.05f) break
            canvas.drawCircle(padX + s * 0.02f, y - s * 0.025f, s * 0.014f, dividerPaint)
            val clipped = clipTextToWidth(lines[i], bulletPaint, maxW - s * 0.07f)
            canvas.drawText(clipped, padX + s * 0.065f, y, bulletPaint)
            y += bulletStep
        }
        return bitmap
    }

    private fun drawHeaderBanner(
        canvas: Canvas,
        size: Float,
        headerHeight: Float,
        badge: String,
        headerColor: Int
    ) {
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = headerColor }
        canvas.drawRect(0f, 0f, size, headerHeight, headerPaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = headerHeight * 0.56f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.06f
        }
        val fm = badgePaint.fontMetrics
        val baseline = headerHeight / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(badge, size * 0.08f, baseline, badgePaint)
    }

    private fun clipTextToWidth(text: String, paint: Paint, maxWidth: Float): String {
        val count = paint.breakText(text, true, maxWidth, null)
        return if (count >= text.length) text else text.substring(0, count)
    }
}
