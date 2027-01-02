package me.zhanghai.android.files.viewer.common

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import java8.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Lightweight SharedPreferences-backed reading progress store shared by the built-in PDF, EPUB,
 * and comic viewers. Uses SHA-256 keys derived from the canonical document URI and caps stored
 * records to [MAX_ENTRIES] most-recently-updated entries.
 */
object ReadingProgressStore {
    private const val PREF_NAME = "reading_progress_prefs"
    private const val BOOKMARKS_PREF_NAME = "reading_bookmarks_prefs"
    private const val MAX_ENTRIES = 500
    private const val PREFIX_PDF = "pdf_"
    private const val PREFIX_EPUB = "epub_"
    private const val PREFIX_EPUB_BOOKMARKS = "epub_bm_"
    private const val PREFIX_COMIC = "comic_"

    data class PdfProgress(
        val page: Int,
        val scrollOffset: Int,
        val isFitWidth: Boolean
    )

    data class EpubProgress(
        val chapterIndex: Int,
        val scrollFraction: Float,
        val textZoomPercent: Int
    )

    data class EpubBookmark(
        val chapterIndex: Int,
        val chapterTitle: String,
        val fraction: Float,
        val createdAt: Long
    )

    data class ComicProgress(
        val page: Int,
        val isVerticalStrip: Boolean
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun bookmarkPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(BOOKMARKS_PREF_NAME, Context.MODE_PRIVATE)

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

    fun getEpubProgress(context: Context, path: Path?, uri: Uri?): EpubProgress? {
        val key = documentKey(path, uri) ?: return null
        val json = readJson(context, PREFIX_EPUB + key) ?: return null
        return EpubProgress(
            chapterIndex = json.optInt("chapter", 0).coerceAtLeast(0),
            scrollFraction = json.optDouble("scroll", 0.0).toFloat().coerceIn(0f, 1f),
            textZoomPercent = json.optInt("zoom", 105).coerceIn(60, 220)
        )
    }

    fun saveEpubProgress(
        context: Context,
        path: Path?,
        uri: Uri?,
        chapterIndex: Int,
        scrollFraction: Float,
        textZoomPercent: Int
    ) {
        val key = documentKey(path, uri) ?: return
        val json = JSONObject()
            .put("chapter", chapterIndex.coerceAtLeast(0))
            .put("scroll", scrollFraction.coerceIn(0f, 1f).toDouble())
            .put("zoom", textZoomPercent.coerceIn(60, 220))
            .put("updatedAt", System.currentTimeMillis())
        writeJson(context, PREFIX_EPUB + key, json)
    }

    private fun parseBookmarksJsonOrNull(raw: String): List<EpubBookmark>? {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        EpubBookmark(
                            chapterIndex = o.optInt("chapter", 0).coerceAtLeast(0),
                            chapterTitle = o.optString("title", ""),
                            fraction = o.optDouble("fraction", 0.0).toFloat().coerceIn(0f, 1f),
                            createdAt = o.optLong("createdAt", 0L)
                        )
                    )
                }
            }
        }.getOrNull()
    }

    private fun encodeBookmarksJson(bookmarks: List<EpubBookmark>): String {
        val arr = JSONArray()
        for (bm in bookmarks) {
            arr.put(
                JSONObject()
                    .put("chapter", bm.chapterIndex)
                    .put("title", bm.chapterTitle)
                    .put("fraction", bm.fraction.toDouble())
                    .put("createdAt", bm.createdAt)
            )
        }
        return arr.toString()
    }

    fun getEpubBookmarks(context: Context, path: Path?, uri: Uri?): List<EpubBookmark> {
        val key = documentKey(path, uri) ?: return emptyList()
        val fullKey = PREFIX_EPUB_BOOKMARKS + key
        val bmPrefs = bookmarkPrefs(context)
        val currentRaw = bmPrefs.getString(fullKey, null)
        val currentList = if (currentRaw != null) parseBookmarksJsonOrNull(currentRaw) else emptyList()

        val legacyPrefs = prefs(context)
        val legacyRaw = legacyPrefs.getString(fullKey, null)
        if (legacyRaw != null) {
            val legacyList = parseBookmarksJsonOrNull(legacyRaw)
            // If either stored JSON is corrupted, preserve raw records without overwriting or deleting.
            if (currentList == null || legacyList == null) {
                return currentList ?: legacyList ?: emptyList()
            }
            val seen = HashSet<Triple<Int, Int, Long>>()
            val merged = ArrayList<EpubBookmark>(currentList.size + legacyList.size)
            for (bm in currentList + legacyList) {
                val dedupKey = Triple(bm.chapterIndex, (bm.fraction * 10000f).toInt(), bm.createdAt)
                if (seen.add(dedupKey)) {
                    merged += bm
                }
            }
            merged.sortByDescending { it.createdAt }
            val migrated = bmPrefs.edit().putString(fullKey, encodeBookmarksJson(merged)).commit()
            if (migrated) {
                legacyPrefs.edit { remove(fullKey) }
            }
            return merged
        }
        return currentList ?: emptyList()
    }

    fun saveEpubBookmarks(context: Context, path: Path?, uri: Uri?, bookmarks: List<EpubBookmark>) {
        val key = documentKey(path, uri) ?: return
        bookmarkPrefs(context).edit {
            putString(PREFIX_EPUB_BOOKMARKS + key, encodeBookmarksJson(bookmarks))
        }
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

    private fun isProgressKey(key: String): Boolean =
        !key.startsWith(PREFIX_EPUB_BOOKMARKS) &&
            (key.startsWith(PREFIX_PDF) || key.startsWith(PREFIX_EPUB) || key.startsWith(PREFIX_COMIC))

    private fun writeJson(context: Context, prefKey: String, json: JSONObject) {
        val p = prefs(context)
        val progressEntries = p.all.entries.filter { isProgressKey(it.key) }
        val keysToEvict = if (progressEntries.size >= MAX_ENTRIES && progressEntries.none { it.key == prefKey }) {
            progressEntries
                .map { (k, v) ->
                    val ts = (v as? String)?.let {
                        runCatching { JSONObject(it).optLong("updatedAt", 0L) }.getOrDefault(0L)
                    } ?: 0L
                    k to ts
                }
                .sortedBy { it.second }
                .take((progressEntries.size - MAX_ENTRIES) + 1)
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
