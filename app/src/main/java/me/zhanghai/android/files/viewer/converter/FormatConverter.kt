package me.zhanghai.android.files.viewer.converter

import android.content.Context
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.epub.MobiAzw3Reader
import me.zhanghai.android.files.viewer.web.MarkdownRenderer
import me.zhanghai.android.files.viewer.web.resolveSafeSiblingPath
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

enum class TargetFormat(val extension: String, val label: String) {
    EPUB("epub", "EPUB"),
    TXT("txt", "TXT"),
    HTML("html", "HTML")
}

data class ConvertOptions(
    val targetFormat: TargetFormat,
    val outputFileName: String,
    val bookTitle: String,
    val author: String = "",
    val overrideCharset: Charset? = null,
    val splitPreset: SplitPreset = SplitPreset.AUTO,
    val customRegex: String? = null,
    val collapseBlankLines: Boolean = true
)

data class ConvertResult(
    val outputPath: Path,
    val chapterCount: Int
)

object FormatConverter {

    private val SUPPORTED_TXT = setOf("txt", "log", "text")
    private val SUPPORTED_MD = setOf("md", "markdown", "mkd")
    private val SUPPORTED_HTML = setOf("html", "htm", "xhtml")
    private val SUPPORTED_MOBI = setOf("mobi", "azw3", "azw")
    private val SUPPORTED_EPUB = setOf("epub")

    fun supportedTargetsFor(fileName: String): List<TargetFormat> {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in SUPPORTED_TXT -> listOf(TargetFormat.EPUB)
            in SUPPORTED_MD -> listOf(TargetFormat.EPUB, TargetFormat.HTML, TargetFormat.TXT)
            in SUPPORTED_HTML -> listOf(TargetFormat.EPUB, TargetFormat.TXT)
            in SUPPORTED_MOBI -> listOf(TargetFormat.EPUB, TargetFormat.TXT)
            in SUPPORTED_EPUB -> listOf(TargetFormat.TXT)
            else -> emptyList()
        }
    }

    fun canConvertSingle(fileName: String): Boolean =
        supportedTargetsFor(fileName).isNotEmpty()

    fun canMergeToEpub(fileNames: List<String>): Boolean =
        fileNames.size >= 2 && fileNames.all {
            val ext = it.substringAfterLast('.', "").lowercase()
            ext in SUPPORTED_TXT || ext in SUPPORTED_MD || ext in SUPPORTED_HTML
        }

    fun isTxtSource(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in SUPPORTED_TXT

    suspend fun previewTxtSplit(
        context: Context,
        sourcePath: Path,
        overrideCharset: Charset?,
        preset: SplitPreset,
        customRegex: String?
    ): Pair<Charset, SplitPlan> = withContext(Dispatchers.IO) {
        ViewerInput.materializeToFile(context, sourcePath, null, "txt").use { handle ->
            val charset = overrideCharset ?: EncodingDetector.detect(handle.file)
            val fallbackTitle = sourcePath.fileName?.toString()?.substringBeforeLast('.') ?: "Book"
            val plan = ChapterSplitter.analyze(
                openReader = { openLenientReader(handle.file, charset) },
                fallbackTitle = fallbackTitle,
                preset = preset,
                customRegexPattern = customRegex
            )
            charset to plan
        }
    }

    suspend fun convertSingle(
        context: Context,
        sourcePath: Path,
        outputDir: Path,
        options: ConvertOptions,
        onProgress: (Float) -> Unit = {}
    ): ConvertResult = withContext(Dispatchers.IO) {
        val fileName = sourcePath.fileName?.toString().orEmpty()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val tempOut = File.createTempFile("vfiles_convert_", ".${options.targetFormat.extension}", context.cacheDir)
        try {
            val chapterCount = when {
                ext in SUPPORTED_TXT && options.targetFormat == TargetFormat.EPUB ->
                    convertTxtToEpub(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_MD && options.targetFormat == TargetFormat.EPUB ->
                    convertMarkdownToEpub(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_MD && options.targetFormat == TargetFormat.HTML ->
                    convertMarkdownToHtml(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_MD && options.targetFormat == TargetFormat.TXT ->
                    convertMarkdownToTxt(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_HTML && options.targetFormat == TargetFormat.EPUB ->
                    convertHtmlToEpub(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_HTML && options.targetFormat == TargetFormat.TXT ->
                    convertHtmlToTxt(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_MOBI && options.targetFormat == TargetFormat.EPUB ->
                    convertMobiToEpub(context, sourcePath, tempOut, options, onProgress)
                ext in SUPPORTED_MOBI && options.targetFormat == TargetFormat.TXT ->
                    convertMobiToTxt(context, sourcePath, tempOut, onProgress)
                ext in SUPPORTED_EPUB && options.targetFormat == TargetFormat.TXT ->
                    convertEpubToTxt(context, sourcePath, tempOut, onProgress)
                else -> error("Unsupported conversion: .$ext -> ${options.targetFormat.extension}")
            }

            val finalPath = resolveUniqueOutputPath(outputDir, options.outputFileName, options.targetFormat.extension)
            copyFileToPath(tempOut, finalPath)
            onProgress(1f)
            ConvertResult(outputPath = finalPath, chapterCount = chapterCount)
        } finally {
            runCatching { tempOut.delete() }
        }
    }

    suspend fun mergeFilesToEpub(
        context: Context,
        sourcePaths: List<Path>,
        outputDir: Path,
        options: ConvertOptions,
        onProgress: (Float) -> Unit = {}
    ): ConvertResult = withContext(Dispatchers.IO) {
        val tempOut = File.createTempFile("vfiles_merge_", ".epub", context.cacheDir)
        try {
            FileOutputStream(tempOut).use { fos ->
                EpubWriter(fos, bookTitle = options.bookTitle, author = options.author).use { writer ->
                    val total = sourcePaths.size.coerceAtLeast(1)
                    sourcePaths.forEachIndexed { idx, srcPath ->
                        val name = srcPath.fileName?.toString().orEmpty()
                        val ext = name.substringAfterLast('.', "").lowercase()
                        val title = name.substringBeforeLast('.').ifBlank { "Chapter ${idx + 1}" }
                        ViewerInput.materializeToFile(context, srcPath, null, ext.ifEmpty { "txt" }).use { handle ->
                            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
                            when (ext) {
                                in SUPPORTED_MD -> {
                                    val raw = openLenientReader(handle.file, charset).use { it.readText() }
                                    val bodyHtml = MarkdownRenderer.renderBody(raw)
                                    val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
                                        title = title,
                                        rawHtmlBody = "<h1>${XhtmlSanitizer.escapeXml(title)}</h1>\n$bodyHtml",
                                        imageSrcMapper = createMarkdownImageMapper(srcPath.parent, writer)
                                    )
                                    writer.addChapterXhtml(title, xhtml)
                                }
                                in SUPPORTED_HTML -> {
                                    val raw = openLenientReader(handle.file, charset).use { it.readText() }
                                    val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
                                        title = title,
                                        rawHtmlBody = raw,
                                        imageSrcMapper = createMarkdownImageMapper(srcPath.parent, writer)
                                    )
                                    writer.addChapterXhtml(title, xhtml)
                                }
                                else -> {
                                    openLenientReader(handle.file, charset).use { reader ->
                                        val xhtml = XhtmlSanitizer.buildPlainTextChapterXhtml(
                                            title = title,
                                            lines = reader.lineSequence(),
                                            collapseBlankLines = options.collapseBlankLines
                                        )
                                        writer.addChapterXhtml(title, xhtml)
                                    }
                                }
                            }
                        }
                        onProgress((idx + 1).toFloat() / total.toFloat())
                    }
                    writer.finish()
                }
            }
            val finalPath = resolveUniqueOutputPath(outputDir, options.outputFileName, "epub")
            copyFileToPath(tempOut, finalPath)
            onProgress(1f)
            ConvertResult(outputPath = finalPath, chapterCount = sourcePaths.size)
        } finally {
            runCatching { tempOut.delete() }
        }
    }

    private suspend fun convertTxtToEpub(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "txt").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            // Pass 1: Build line-indexed SplitPlan.
            val plan = ChapterSplitter.analyze(
                openReader = { openLenientReader(handle.file, charset) },
                fallbackTitle = options.bookTitle,
                preset = options.splitPreset,
                customRegexPattern = options.customRegex
            )
            onProgress(0.25f)

            // Pass 2: Sequential single streaming read by line index directly into ZipOutputStream.
            FileOutputStream(outFile).use { fos ->
                EpubWriter(fos, bookTitle = options.bookTitle, author = options.author).use { writer ->
                    val reader = ChapterSplitter.wrapReaderForPlan(
                        openLenientReader(handle.file, charset),
                        plan
                    )
                    reader.use { br ->
                        var currentLine = 0
                        var bufferedLine: String? = br.readLine()
                        val totalChapters = plan.chapters.size.coerceAtLeast(1)

                        for ((chIdx, span) in plan.chapters.withIndex()) {
                            // Advance to bodyStartLine.
                            while (bufferedLine != null && currentLine < span.bodyStartLine) {
                                bufferedLine = br.readLine()
                                currentLine++
                            }
                            val chapterLines = ArrayList<String>()
                            while (bufferedLine != null && currentLine < span.endLineExclusive) {
                                chapterLines += bufferedLine
                                bufferedLine = br.readLine()
                                currentLine++
                            }
                            val xhtml = XhtmlSanitizer.buildPlainTextChapterXhtml(
                                title = span.title,
                                lines = chapterLines.asSequence(),
                                collapseBlankLines = options.collapseBlankLines
                            )
                            writer.addChapterXhtml(span.title, xhtml)
                            onProgress(0.25f + 0.7f * ((chIdx + 1).toFloat() / totalChapters.toFloat()))
                        }
                    }
                    writer.finish()
                }
            }
            return plan.chapters.size
        }
    }

    private suspend fun convertMarkdownToEpub(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "md").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            val rawMd = openLenientReader(handle.file, charset).use { it.readText() }
            val sections = if (options.splitPreset == SplitPreset.NONE) {
                listOf(options.bookTitle to rawMd)
            } else {
                splitMarkdownByHeadings(rawMd, options.bookTitle)
            }
            FileOutputStream(outFile).use { fos ->
                EpubWriter(fos, bookTitle = options.bookTitle, author = options.author).use { writer ->
                    val mapper = createMarkdownImageMapper(sourcePath.parent, writer)
                    sections.forEachIndexed { idx, (title, mdBody) ->
                        val bodyHtml = MarkdownRenderer.renderBody(mdBody)
                        val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
                            title = title,
                            rawHtmlBody = bodyHtml,
                            imageSrcMapper = mapper
                        )
                        writer.addChapterXhtml(title, xhtml)
                        onProgress((idx + 1).toFloat() / sections.size.coerceAtLeast(1))
                    }
                    writer.finish()
                }
            }
            return sections.size
        }
    }

    private suspend fun convertMarkdownToHtml(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "md").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            val rawMd = openLenientReader(handle.file, charset).use { it.readText() }
            val html = MarkdownRenderer.toHtmlDocument(
                markdown = rawMd,
                bgHex = "#FFFFFF",
                fgHex = "#1F1F1F",
                mutedHex = "#5F6368",
                accentHex = "#1A73E8",
                codeBgHex = "#F4F5F7",
                borderHex = "#DADCE0"
            )
            outFile.writeText(html, StandardCharsets.UTF_8)
            onProgress(0.95f)
            return 1
        }
    }

    private suspend fun convertMarkdownToTxt(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "md").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            val rawMd = openLenientReader(handle.file, charset).use { it.readText() }
            val html = MarkdownRenderer.renderBody(rawMd)
            outFile.writeText(XhtmlSanitizer.htmlToPlainText(html), StandardCharsets.UTF_8)
            onProgress(0.95f)
            return 1
        }
    }

    private suspend fun convertHtmlToEpub(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "html").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            val rawHtml = openLenientReader(handle.file, charset).use { it.readText() }
            FileOutputStream(outFile).use { fos ->
                EpubWriter(fos, bookTitle = options.bookTitle, author = options.author).use { writer ->
                    val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
                        title = options.bookTitle,
                        rawHtmlBody = rawHtml,
                        imageSrcMapper = createMarkdownImageMapper(sourcePath.parent, writer)
                    )
                    writer.addChapterXhtml(options.bookTitle, xhtml)
                    writer.finish()
                }
            }
            onProgress(0.95f)
            return 1
        }
    }

    private suspend fun convertHtmlToTxt(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "html").use { handle ->
            val charset = options.overrideCharset ?: EncodingDetector.detect(handle.file)
            val rawHtml = openLenientReader(handle.file, charset).use { it.readText() }
            outFile.writeText(XhtmlSanitizer.htmlToPlainText(rawHtml), StandardCharsets.UTF_8)
            onProgress(0.95f)
            return 1
        }
    }

    private suspend fun convertMobiToEpub(
        context: Context,
        sourcePath: Path,
        outFile: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit
    ): Int {
        val handle = ViewerInput.materializeToFile(context, sourcePath, null, "mobi")
        MobiAzw3Reader.open(handle).use { mobi ->
            FileOutputStream(outFile).use { fos ->
                val title = options.bookTitle.ifBlank { mobi.bookTitle }
                EpubWriter(fos, bookTitle = title, author = options.author).use { writer ->
                    // Pre-pack extracted MOBI images and map their numeric indices to EPUB relative paths.
                    val packedImages = HashMap<Int, String>(mobi.images.size)
                    for ((imgIdx, pair) in mobi.images) {
                        val (mime, bytes) = pair
                        val imgExt = when (mime) {
                            "image/png" -> "png"
                            "image/gif" -> "gif"
                            "image/bmp" -> "bmp"
                            else -> "jpg"
                        }
                        packedImages[imgIdx] = writer.addImageAsset("mobi_$imgIdx.$imgExt", mime, bytes)
                    }
                    val imageMapper: (String) -> String? = { rawSrc ->
                        val idx = when {
                            rawSrc.startsWith("https://ebook.local/img/") ->
                                rawSrc.removePrefix("https://ebook.local/img/").toIntOrNull()
                            rawSrc.startsWith("recindex:") ->
                                rawSrc.removePrefix("recindex:").toIntOrNull()
                            else -> null
                        }
                        idx?.let { packedImages[it] }
                    }
                    val total = mobi.chapters.size.coerceAtLeast(1)
                    mobi.chapters.forEachIndexed { idx, ch ->
                        val xhtml = XhtmlSanitizer.sanitizeBodyToXhtmlDocument(
                            title = ch.title,
                            rawHtmlBody = ch.html,
                            imageSrcMapper = imageMapper
                        )
                        writer.addChapterXhtml(ch.title, xhtml)
                        onProgress((idx + 1).toFloat() / total.toFloat())
                    }
                    writer.finish()
                }
            }
            return mobi.chapters.size
        }
    }

    private suspend fun convertMobiToTxt(
        context: Context,
        sourcePath: Path,
        outFile: File,
        onProgress: (Float) -> Unit
    ): Int {
        val handle = ViewerInput.materializeToFile(context, sourcePath, null, "mobi")
        MobiAzw3Reader.open(handle).use { mobi ->
            OutputStreamWriter(FileOutputStream(outFile), StandardCharsets.UTF_8).use { writer ->
                val total = mobi.chapters.size.coerceAtLeast(1)
                mobi.chapters.forEachIndexed { idx, ch ->
                    if (idx > 0) writer.write("\n\n")
                    writer.write(ch.title)
                    writer.write("\n\n")
                    writer.write(XhtmlSanitizer.htmlToPlainText(ch.html))
                    onProgress((idx + 1).toFloat() / total.toFloat())
                }
            }
            return mobi.chapters.size
        }
    }

    private suspend fun convertEpubToTxt(
        context: Context,
        sourcePath: Path,
        outFile: File,
        onProgress: (Float) -> Unit
    ): Int {
        ViewerInput.materializeToFile(context, sourcePath, null, "epub").use { handle ->
            ZipFile(handle.file).use { zip ->
                val entries = ArrayList<String>()
                val all = zip.entries()
                while (all.hasMoreElements()) {
                    val e = all.nextElement()
                    if (!e.isDirectory && (
                            e.name.endsWith(".xhtml", ignoreCase = true) ||
                                e.name.endsWith(".html", ignoreCase = true) ||
                                e.name.endsWith(".htm", ignoreCase = true)
                            )
                    ) {
                        val lower = e.name.lowercase()
                        if (!lower.endsWith("nav.xhtml") && !lower.endsWith("toc.xhtml")) {
                            entries += e.name
                        }
                    }
                }
                entries.sort()
                OutputStreamWriter(FileOutputStream(outFile), StandardCharsets.UTF_8).use { writer ->
                    val total = entries.size.coerceAtLeast(1)
                    entries.forEachIndexed { idx, entryName ->
                        val html = zip.getEntry(entryName)?.let { ze ->
                            zip.getInputStream(ze).use { it.readBytes().toString(StandardCharsets.UTF_8) }
                        }.orEmpty()
                        val plain = XhtmlSanitizer.htmlToPlainText(html)
                        if (plain.isNotBlank()) {
                            if (idx > 0) writer.write("\n\n")
                            writer.write(plain)
                        }
                        onProgress((idx + 1).toFloat() / total.toFloat())
                    }
                }
                return entries.size
            }
        }
    }

    private fun splitMarkdownByHeadings(rawMd: String, fallbackTitle: String): List<Pair<String, String>> {
        val lines = rawMd.replace("\r\n", "\n").split('\n')
        val sections = ArrayList<Pair<String, String>>()
        var currentTitle = fallbackTitle
        val currentBody = StringBuilder()
        var inCodeFence = false
        var sawHeading = false
        val headingRegex = Regex("^(#{1,2})\\s+(.+)$")

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inCodeFence = !inCodeFence
            }
            val match = if (!inCodeFence) headingRegex.find(trimmed) else null
            if (match != null) {
                if (currentBody.isNotBlank()) {
                    sections += currentTitle to currentBody.toString()
                    currentBody.clear()
                }
                currentTitle = match.groupValues[2].trim()
                sawHeading = true
                currentBody.append(line).append('\n')
            } else {
                currentBody.append(line).append('\n')
            }
        }
        if (currentBody.isNotBlank() || !sawHeading) {
            sections += currentTitle to currentBody.toString()
        }
        return sections
    }

    private fun createMarkdownImageMapper(
        baseDir: Path?,
        writer: EpubWriter
    ): (String) -> String? {
        val cache = HashMap<String, String>()
        var counter = 0
        return mapper@{ rawSrc ->
            if (rawSrc.startsWith("http://", ignoreCase = true) ||
                rawSrc.startsWith("https://", ignoreCase = true) ||
                rawSrc.startsWith("data:", ignoreCase = true)
            ) {
                return@mapper null
            }
            cache[rawSrc]?.let { return@mapper it }
            val dir = baseDir ?: return@mapper null
            val decoded = runCatching { java.net.URLDecoder.decode(rawSrc, "UTF-8") }.getOrDefault(rawSrc)
            val sibling = resolveSafeSiblingPath(dir, decoded) ?: return@mapper null
            val ext = sibling.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val mime = when (ext) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "svg" -> "image/svg+xml"
                else -> return@mapper null
            }
            val bytes = runCatching {
                sibling.newInputStream(LinkOption.NOFOLLOW_LINKS).use { it.readBytes() }
            }.getOrNull() ?: return@mapper null
            counter++
            val packed = writer.addImageAsset("asset_$counter.$ext", mime, bytes)
            cache[rawSrc] = packed
            packed
        }
    }

    internal fun openLenientReader(file: File, charset: Charset): BufferedReader {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return BufferedReader(InputStreamReader(FileInputStream(file), decoder), 16 * 1024)
    }

    private fun resolveUniqueOutputPath(dir: Path, rawName: String, ext: String): Path {
        val base = rawName.trim()
            .removeSuffix(".$ext")
            .ifBlank { "converted" }
            .replace(Regex("""[/\\:*?"<>|]"""), "_")
        var candidate = dir.resolve("$base.$ext")
        var idx = 1
        while (runCatching { Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)) {
            candidate = dir.resolve("$base ($idx).$ext")
            idx++
        }
        return candidate
    }

    private fun copyFileToPath(src: File, dst: Path) {
        FileInputStream(src).use { input ->
            dst.newOutputStream().use { output ->
                input.copyTo(output, 32 * 1024)
            }
        }
    }
}
