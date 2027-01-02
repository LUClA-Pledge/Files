package me.zhanghai.android.files.viewer.common

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import java8.nio.file.Path
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Lightweight SharedPreferences-backed reading progress store shared by the built-in PDF, EPUB,
 * and comic viewers. Uses SHA-256 keys derived from the canonical document URI and caps stored
 * records to [MAX_ENTRIES] most-recently-updated entries.
 */
object ReadingProgressStore {
    private const val PREF_NAME = "reading_progress_prefs"
    private const val MAX_ENTRIES = 500
    private const val PREFIX_PDF = "pdf_"
    private const val PREFIX_EPUB = "epub_"
    private const val PREFIX_COMIC = "comic_"
    private const val EBOOK_SETTINGS = "ebook_reading_prefs"
    private const val KEY_EBOOK_ZOOM = "text_zoom"
    val ebookZoomRange = 70..220

    data class PdfProgress(
        val page: Int,
        val scrollOffset: Int,
        val isFitWidth: Boolean
    )

    data class EpubProgress(
        val chapterIndex: Int,
        val scrollFraction: Float,
        // Legacy records measured the scrollable range, not the full chapter height.
        val anchorFraction: Float? = null
    )

    data class ComicProgress(
        val page: Int,
        val isVerticalStrip: Boolean
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun documentKey(path: Path?, uri: Uri?): String? {
        val raw = path?.toUri()?.toString() ?: uri?.toString() ?: return null
        if (raw.isBlank()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append(HEX[b ushr 4])
                append(HEX[b and 0x0F])
            }
        }
    }

    fun getPdfProgress(context: Context, path: Path?, uri: Uri?): PdfProgress? {
        val key = documentKey(path, uri) ?: return null
        val json = readJson(context, PREFIX_PDF + key) ?: return null
        return PdfProgress(
            page = json.optInt("page", 0).coerceAtLeast(0),
            scrollOffset = json.optInt("offset", 0).coerceAtLeast(0),
            isFitWidth = json.optBoolean("fitWidth", false)
        )
    }

    fun savePdfProgress(
        context: Context,
        path: Path?,
        uri: Uri?,
        page: Int,
        scrollOffset: Int,
        isFitWidth: Boolean
    ) {
        val key = documentKey(path, uri) ?: return
        val json = JSONObject()
            .put("page", page.coerceAtLeast(0))
            .put("offset", scrollOffset.coerceAtLeast(0))
            .put("fitWidth", isFitWidth)
            .put("updatedAt", System.currentTimeMillis())
        writeJson(context, PREFIX_PDF + key, json)
    }

    // Keep the shared preference outside the bounded, per-document progress history.
    private fun ebookSettings(context: Context) =
        context.applicationContext.getSharedPreferences(EBOOK_SETTINGS, Context.MODE_PRIVATE)

    fun getEbookTextZoom(context: Context): Int {
        val settings = ebookSettings(context)
        if (settings.contains(KEY_EBOOK_ZOOM)) {
            return settings.getInt(KEY_EBOOK_ZOOM, 105).coerceIn(ebookZoomRange)
        }
        // Import once, without changing old records or letting an older book reset the size.
        val latest = prefs(context).all.asSequence()
            .filter { it.key.startsWith(PREFIX_EPUB) }
            .mapNotNull { (_, value) -> (value as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } }
            .filter { it.optLong("updatedAt") > 0 && it.optInt("zoom") in 60..ebookZoomRange.last }
            .maxByOrNull { it.optLong("updatedAt") }
        val zoom = (latest?.optInt("zoom") ?: 105).coerceIn(ebookZoomRange)
        setEbookTextZoom(context, zoom)
        return zoom
    }

    fun setEbookTextZoom(context: Context, zoom: Int) {
        ebookSettings(context).edit { putInt(KEY_EBOOK_ZOOM, zoom.coerceIn(ebookZoomRange)) }
    }

    fun getEpubProgress(context: Context, path: Path?, uri: Uri?): EpubProgress? {
        val key = documentKey(path, uri) ?: return null
        val json = readJson(context, PREFIX_EPUB + key) ?: return null
        return EpubProgress(
            chapterIndex = json.optInt("chapter", 0).coerceAtLeast(0),
            scrollFraction = json.optDouble("scroll", 0.0).toFloat().coerceIn(0f, 1f),
            anchorFraction = json.optDouble("anchor", Double.NaN).toFloat()
                .takeIf { it in 0f..1f }
        )
    }

    fun saveEpubProgress(
        context: Context,
        path: Path?,
        uri: Uri?,
        chapterIndex: Int,
        scrollFraction: Float,
        anchorFraction: Float? = null
    ) {
        val key = documentKey(path, uri) ?: return
        val json = JSONObject()
            .put("chapter", chapterIndex.coerceAtLeast(0))
            .put("scroll", scrollFraction.coerceIn(0f, 1f).toDouble())
            .put("updatedAt", System.currentTimeMillis())
        if (anchorFraction != null) json.put("anchor", anchorFraction.coerceIn(0f, 1f).toDouble())
        writeJson(context, PREFIX_EPUB + key, json)
    }

    fun getComicProgress(context: Context, path: Path): ComicProgress? {
        val key = documentKey(path, null) ?: return null
        val json = readJson(context, PREFIX_COMIC + key) ?: return null
        return ComicProgress(
            page = json.optInt("page", 0).coerceAtLeast(0),
            isVerticalStrip = json.optBoolean("strip", false)
        )
    }

    fun saveComicProgress(
        context: Context,
        path: Path,
        page: Int,
        isVerticalStrip: Boolean
    ) {
        val key = documentKey(path, null) ?: return
        val json = JSONObject()
            .put("page", page.coerceAtLeast(0))
            .put("strip", isVerticalStrip)
            .put("updatedAt", System.currentTimeMillis())
        writeJson(context, PREFIX_COMIC + key, json)
    }

    fun getWebDocTextZoom(context: Context): Int =
        prefs(context).getInt(KEY_WEB_DOC_TEXT_ZOOM, 100).coerceIn(70, 220)

    fun setWebDocTextZoom(context: Context, zoomPercent: Int) {
        prefs(context).edit().putInt(KEY_WEB_DOC_TEXT_ZOOM, zoomPercent.coerceIn(70, 220)).apply()
    }

    private const val KEY_WEB_DOC_TEXT_ZOOM = "web_doc_text_zoom"

    private fun readJson(context: Context, prefKey: String): JSONObject? {
        val raw = prefs(context).getString(prefKey, null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun writeJson(context: Context, prefKey: String, json: JSONObject) {
        val p = prefs(context)
        val all = p.all
        val keysToEvict = if (all.size >= MAX_ENTRIES && !all.containsKey(prefKey)) {
            all.entries
                .map { (k, v) ->
                    val ts = (v as? String)?.let {
                        runCatching { JSONObject(it).optLong("updatedAt", 0L) }.getOrDefault(0L)
                    } ?: 0L
                    k to ts
                }
                .sortedBy { it.second }
                .take((all.size - MAX_ENTRIES) + 1)
                .map { it.first }
        } else {
            emptyList()
        }
        p.edit {
            for (evictKey in keysToEvict) {
                remove(evictKey)
            }
            putString(prefKey, json.toString())
        }
    }

    private val HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )
}
