package me.zhanghai.android.files.viewer.epub

import android.net.Uri
import android.webkit.WebResourceResponse
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isEpub
import me.zhanghai.android.files.file.isFictionBook
import me.zhanghai.android.files.file.isMobiOrAzw3
import me.zhanghai.android.files.viewer.common.ViewerInput

internal data class EpubChapter(val title: String, val entryPath: String)

/** A book owns its handle. Chapter reads and local resource requests can run concurrently. */
internal interface OpenedBook : AutoCloseable {
    val bookTitle: String
    val chapters: List<EpubChapter>
    fun readChapterHtml(index: Int): String
    fun interceptResource(reqUrl: Uri): WebResourceResponse? = null

    fun chapterUrl(index: Int): String = Uri.Builder().scheme("https").authority("epub.vfiles")
        .path("/" + chapters[index].entryPath).build().toString()

    fun resolveChapter(uri: Uri): Int? {
        if (uri.scheme != "https" || uri.host != "epub.vfiles") return null
        val path = uri.path?.removePrefix("/") ?: return null
        return chapters.indexOfFirst { it.entryPath == path }.takeIf { it >= 0 }
    }
}

/** Add a reader here after registering its MIME types with the file manager. */
internal class BookReader(
    val extensionHint: String,
    val accepts: (MimeType) -> Boolean,
    val open: (ViewerInput.LocalFileHandle) -> OpenedBook
)

internal object BookReaders {
    private val epub = BookReader("epub", { it.isEpub }, EpubParser::open)
    private val readers = listOf(
        epub,
        BookReader("mobi", { it.isMobiOrAzw3 }) { MobiOpenedBookAdapter(MobiAzw3Reader.open(it)) },
        BookReader("fb2", { it.isFictionBook }, Fb2Reader::open)
    )

    fun resolve(fileName: String, declaredType: String?): BookReader {
        val guessed = MimeType.guessFromPath(fileName)
        val declared = declaredType?.asMimeTypeOrNull()
        return readers.firstOrNull { it.accepts(guessed) }
            ?: declared?.let { type -> readers.firstOrNull { it.accepts(type) } }
            ?: epub
    }
}
