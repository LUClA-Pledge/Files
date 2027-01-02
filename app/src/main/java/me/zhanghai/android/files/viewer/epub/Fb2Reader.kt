package me.zhanghai.android.files.viewer.epub

import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.WebResourceResponse
import me.zhanghai.android.files.viewer.common.DocumentParseSupport.escapeHtml
import me.zhanghai.android.files.viewer.common.ViewerInput
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

internal object Fb2Reader {
    private const val MIB = 1024 * 1024
    private const val MAX_BYTES = 24 * MIB
    private const val MAX_HTML = 8 * MIB
    private const val MAX_CHAPTER = 2 * MIB
    private const val MAX_IMAGES = 8 * MIB
    private const val MAX_ID_LENGTH = 256
    private const val ORIGIN = "https://epub.vfiles/"
    private const val IMAGE_PATH = "fb2/images/"
    private const val XLINK = "http://www.w3.org/1999/xlink"
    private val encodingPattern = Regex("""^<\?xml\s+[^>]*\bencoding\s*=\s*["']([^"']+)["']""")
    private val spaces = Regex("\\s+")

    fun open(handle: ViewerInput.LocalFileHandle): OpenedBook {
        require(handle.file.length() in 1L..MAX_BYTES.toLong()) { "Invalid FB2 file size" }
        val parser = BookHandler()
        handle.file.inputStream().buffered().use { input ->
            input.mark(4)
            val zipped = input.read() == 0x50 && input.read() == 0x4B &&
                input.read() == 3 && input.read() == 4
            input.reset()
            if (zipped) {
                ZipInputStream(input).use { zip ->
                    val limited = LimitedInput(zip)
                    val buffer = ByteArray(8192)
                    var count = 0
                    var found = false
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        require(++count <= 128) { "Too many FB2 archive entries" }
                        if (!entry.isDirectory && entry.name.endsWith(".fb2", ignoreCase = true)) {
                            require(!found) { "Multiple FB2 books in archive" }
                            parse(limited, parser)
                            found = true
                        }
                        // Count skipped entries too; nextEntry() would otherwise inflate them unbounded.
                        while (limited.read(buffer) != -1) { /* drain */ }
                    }
                    require(found) { "No FB2 book in archive" }
                }
            } else {
                parse(LimitedInput(input), parser)
            }
        }
        return parser.book(handle)
    }

    // SAX may close its input; the surrounding use block owns the underlying file/ZIP stream.
    private class LimitedInput(private val source: InputStream) : InputStream() {
        private var remaining = MAX_BYTES

        override fun read(): Int = source.read().also { if (it != -1) consume(1) }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
            source.read(bytes, offset, minOf(length, remaining + 1)).also { if (it > 0) consume(it) }

        private fun consume(count: Int) {
            remaining -= count
            require(remaining >= 0) { "FB2 exceeds decompression limit" }
        }
    }

    private fun parse(source: InputStream, handler: BookHandler) {
        // Android's SAX backend cannot natively decode all encodings used by Russian publishers.
        val input = source.buffered()
        input.mark(512)
        val prefix = buildString {
            while (length < 512) {
                val byte = input.read()
                if (byte == -1) break
                append(byte.toChar())
                if (byte == '>'.code) break
            }
        }
        input.reset()
        val charset = if (prefix.startsWith("\u00EF\u00BB\u00BF")) {
            repeat(3) { input.read() }
            Charsets.UTF_8
        } else {
            when (encodingPattern.find(prefix)?.groupValues?.get(1)?.lowercase()) {
                null, "utf-8", "utf8" -> Charsets.UTF_8
                "windows-1251", "cp1251" -> Charset.forName("windows-1251")
                else -> throw SAXException("Unsupported FB2 encoding")
            }
        }
        val reader = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newSAXParser().xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.entityResolver = handler
        reader.parse(InputSource(InputStreamReader(input, charset.newDecoder())))
    }

    private data class Image(val mime: String, val bytes: ByteArray)
    private data class Reference(val offset: Int, val id: String, val image: Boolean)
    private data class Page(val title: String, val html: String, val references: List<Reference>)

    private class Book(
        private val handle: ViewerInput.LocalFileHandle,
        override val bookTitle: String,
        private val pages: List<Page>,
        private val targets: Map<String, Int>,
        private val images: List<Image>,
        private val imageIds: Map<String, Int>
    ) : OpenedBook {
        override val chapters = pages.mapIndexed { index, page ->
            EpubChapter(page.title.ifBlank { "$bookTitle · ${index + 1}" }, "fb2/$index")
        }

        // Notes and binary resources usually follow the main body. Resolve only generated slots,
        // never by replacing arbitrary strings in the author's text.
        override fun readChapterHtml(index: Int): String {
            val page = pages[index]
            if (page.references.isEmpty()) return page.html
            return buildString {
                var start = 0
                for (ref in page.references) {
                    append(page.html, start, ref.offset)
                    start = ref.offset
                    if (ref.image) {
                        imageIds[ref.id]?.let { append(" src=\"$ORIGIN$IMAGE_PATH$it\"") }
                    } else {
                        targets[ref.id]?.let { chapters.getOrNull(it) }?.let {
                            append(" href=\"$ORIGIN${it.entryPath}\"")
                        }
                    }
                }
                append(page.html, start, page.html.length)
            }
        }

        override fun interceptResource(reqUrl: Uri): WebResourceResponse? {
            if (reqUrl.scheme != "https" || reqUrl.authority != "epub.vfiles") return null
            val path = reqUrl.path ?: return null
            if (!path.startsWith("/$IMAGE_PATH")) return null
            val index = path.removePrefix("/$IMAGE_PATH").toIntOrNull() ?: return null
            val image = images.getOrNull(index) ?: return null
            return WebResourceResponse(image.mime, null, ByteArrayInputStream(image.bytes))
        }

        override fun close() = handle.close()
    }

    private class BookHandler : DefaultHandler2() {
        private val path = ArrayList<String>()
        private val pages = ArrayList<Page>()
        private val targets = HashMap<String, Int>()
        private val images = ArrayList<Image>()
        private val imageIds = HashMap<String, Int>()
        private val bookTitle = StringBuilder()
        private val heading = StringBuilder()
        private val html = StringBuilder()
        private var references = ArrayList<Reference>()
        private var hasContent = false
        private var totalHtml = 0
        private var referenceCount = 0
        private var binaryId: String? = null
        private var binary: StringBuilder? = null
        private var imageBytes = 0
        private var coverId: String? = null

        fun book(handle: ViewerInput.LocalFileHandle): OpenedBook {
            require(pages.isNotEmpty()) { "FB2 has no readable body" }
            val title = bookTitle.toString().trim().replace(spaces, " ").ifBlank {
                handle.file.nameWithoutExtension.removeSuffix(".fb2")
            }
            return Book(handle, title, pages, targets, images, imageIds)
        }

        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw SAXException("DTD is not allowed in FB2")
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            throw SAXException("External entities are not allowed in FB2")

        override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
            require(path.size < 64 && attrs.length <= 64) { "FB2 structure too complex" }
            val parent = path.lastOrNull()
            path.add(localName)
            if (path.size == 1) {
                require(localName == "FictionBook") { "Not a FictionBook document" }
                return
            }
            val id = attrs.getValue("", "id")?.takeIf { it.length in 1..MAX_ID_LENGTH }
            when (path[1]) {
                "binary" -> {
                    if (path.size == 2 && id != null && images.size < 256 && imageBytes < MAX_IMAGES) {
                        binaryId = id
                        binary = StringBuilder()
                    }
                    return
                }
                "description" -> {
                    if (parent == "coverpage" && localName == "image") coverId = attrs.target()
                    return
                }
                "body" -> Unit
                else -> return
            }
            if (localName == "section") {
                require(parent == "body" || parent == "section") { "Misplaced FB2 section" }
                // Carry title-only containers into their first nested chapter, not a blank page.
                if (hasContent) finishPage()
            }
            if (id != null) {
                require(targets.size < 32768) { "Too many FB2 anchors" }
                targets.putIfAbsent(id, pages.size)
            }
            when (localName) {
                "body" -> {
                    require(path.size == 2) { "Nested FB2 body" }
                    coverId?.let { image(it, "") }
                    coverId = null
                }
                "title" -> {
                    if ((parent == "body" || parent == "section") && heading.length in 1..509) {
                        heading.append(" · ")
                    }
                    html.append("<h2>")
                }
                "p" -> if (parent == "title") {
                    if (!html.endsWith("<h2>")) {
                        html.append("<br>")
                        if (heading.length < 512) heading.append(' ')
                    }
                } else html.append("<p>")
                "empty-line" -> html.append("<br>")
                "image" -> attrs.target()?.let {
                    image(it, attrs.getValue("", "alt").orEmpty().take(512))
                    hasContent = true
                }
                "a" -> {
                    html.append("<a")
                    attrs.target()?.let { reference(it, false) }
                    html.append('>')
                }
                else -> htmlTag(localName)?.let { html.append("<$it>") }
            }
            checkSize()
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            when (path.getOrNull(1)) {
                "binary" -> binary?.let { data ->
                    for (i in start until start + length) {
                        if (!ch[i].isWhitespace()) data.append(ch[i])
                    }
                    if (data.length > 4 * MIB) binary = null
                }
                "description" -> if (path.getOrNull(2) == "title-info" &&
                    path.getOrNull(3) == "book-title" && bookTitle.length < 512
                ) {
                    bookTitle.append(ch, start, minOf(length, 512 - bookTitle.length))
                }
                "body" -> {
                    val text = String(ch, start, length)
                    if (text.isBlank() && path.last() in blockContainers) return
                    val titleIndex = path.lastIndexOf("title")
                    if (titleIndex > 0 && (path[titleIndex - 1] == "body" || path[titleIndex - 1] == "section")) {
                        if (heading.length < 512) heading.append(text.take(512 - heading.length))
                    } else if (text.isNotBlank()) {
                        hasContent = true
                    }
                    html.append(escapeHtml(text))
                    checkSize()
                }
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            val group = path.getOrNull(1)
            path.removeAt(path.lastIndex)
            if (group == "binary" && path.size == 1) {
                binary?.let { saveImage(it) }
                binary = null
                binaryId = null
            } else if (group == "body") {
                when (localName) {
                    "section", "body" -> finishPage()
                    "title" -> html.append("</h2>")
                    "p" -> if (path.last() != "title") html.append("</p>")
                    "a" -> html.append("</a>")
                    "stanza" -> html.append("</div><br>")
                    else -> htmlTag(localName)?.let { html.append("</$it>") }
                }
                checkSize()
            }
        }

        private fun finishPage() {
            if (hasContent || heading.isNotBlank()) {
                require(pages.size < 4096) { "Too many FB2 chapters" }
                pages.add(Page(heading.toString().trim().replace(spaces, " "), html.toString(), references))
                totalHtml += html.length
            }
            references = ArrayList()
            html.setLength(0)
            heading.setLength(0)
            hasContent = false
        }

        private fun checkSize() {
            require(html.length <= MAX_CHAPTER && totalHtml + html.length <= MAX_HTML) {
                "FB2 text exceeds rendering limit"
            }
        }

        private fun Attributes.target(): String? {
            val href = getValue(XLINK, "href") ?: getValue("", "href") ?: return null
            return href.takeIf { it.startsWith('#') && it.length in 2..MAX_ID_LENGTH + 1 }?.drop(1)
        }

        private fun reference(id: String, image: Boolean) {
            require(++referenceCount <= 32768) { "Too many FB2 references" }
            references.add(Reference(html.length, id, image))
        }

        private fun image(id: String, alt: String) {
            html.append("<img")
            reference(id, true)
            html.append(" alt=\"").append(escapeHtml(alt)).append("\">")
        }

        private fun saveImage(data: StringBuilder) {
            val id = binaryId ?: return
            if (id in imageIds || data.isEmpty()) return
            val bytes = try {
                Base64.getDecoder().decode(data.toString())
            } catch (_: IllegalArgumentException) {
                return
            }
            if (imageBytes + bytes.size > MAX_IMAGES) return
            // Never trust the document's MIME string or hand WebView active formats such as SVG.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val mime = bounds.outMimeType ?: return
            if (mime !in imageTypes || bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                bounds.outWidth.toLong() * bounds.outHeight > 16_000_000L
            ) return
            imageIds[id] = images.size
            images.add(Image(mime, bytes))
            imageBytes += bytes.size
        }
    }

    private val blockContainers = setOf("body", "section", "title", "poem", "stanza", "cite", "epigraph")
    private val imageTypes = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

    private fun htmlTag(name: String): String? = when (name) {
        "strong", "sup", "sub", "code", "table", "tr", "td", "th" -> name
        "emphasis" -> "em"
        "strikethrough" -> "s"
        "subtitle" -> "h3"
        "poem", "cite", "epigraph" -> "blockquote"
        "stanza", "v", "text-author", "date" -> "div"
        else -> null
    }
}
