/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import android.content.Context
import android.util.LruCache
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.viewer.common.ViewerInput
import java.io.Closeable
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

data class TextChapter(
    val title: String,
    val chunkIndex: Int
)

data class TextSearchHit(
    val chunkIndex: Int,
    val preview: String
)

/**
 * Chunk-indexed streaming text document supporting arbitrarily large TXT novels, logs, and JSON
 * files with minimal RAM footprint, automatic encoding detection, chapter TOC extraction, and
 * cancellable full-file search.
 */
class IndexedTextDocument private constructor(
    private val fileHandle: ViewerInput.LocalFileHandle,
    val fileSize: Long,
    val charset: Charset,
    private val chunkStarts: LongArray,
    val chapters: List<TextChapter>
) : Closeable {
    private val raf = RandomAccessFile(fileHandle.file, "r")
    private val rafLock = Any()
    private val chunkCache = LruCache<Int, String>(28)

    val chunkCount: Int
        get() = (chunkStarts.size - 1).coerceAtLeast(1)

    val isEditable: Boolean
        get() = fileSize <= EDIT_MAX_BYTES

    fun getCachedChunk(index: Int): String? = chunkCache.get(index)

    fun readChunk(index: Int): String {
        if (fileSize == 0L) return ""
        chunkCache.get(index)?.let { return it }
        val start = chunkStarts[index]
        val end = chunkStarts[index + 1]
        val length = (end - start).toInt().coerceAtLeast(0)
        if (length == 0) return ""
        val bytes = ByteArray(length)
        synchronized(rafLock) {
            raf.seek(start)
            var offset = 0
            while (offset < length) {
                val read = raf.read(bytes, offset, length - offset)
                if (read == -1) break
                offset += read
            }
            val text = String(bytes, 0, offset, charset)
                .removePrefix("\uFEFF")
            chunkCache.put(index, text)
            return text
        }
    }

    fun readAllTextForEdit(): String {
        check(isEditable) { "File too large to edit ($fileSize bytes)" }
        if (fileSize == 0L) return ""
        val bytes = ByteArray(fileSize.toInt())
        synchronized(rafLock) {
            raf.seek(0)
            raf.readFully(bytes)
        }
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    suspend fun search(query: String, maxHits: Int = 200): List<TextSearchHit> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val hits = mutableListOf<TextSearchHit>()
            for (i in 0 until chunkCount) {
                currentCoroutineContext().ensureActive()
                val text = readChunk(i)
                val pos = text.indexOf(trimmed, ignoreCase = true)
                if (pos >= 0) {
                    val start = (pos - 18).coerceAtLeast(0)
                    val end = (pos + trimmed.length + 36).coerceAtMost(text.length)
                    val snippet = text.substring(start, end)
                        .replace('\n', ' ')
                        .replace('\r', ' ')
                        .trim()
                    hits += TextSearchHit(i, snippet)
                    if (hits.size >= maxHits) break
                }
            }
            hits
        }

    override fun close() {
        runCatching { synchronized(rafLock) { raf.close() } }
        fileHandle.close()
    }

    companion object {
        const val EDIT_MAX_BYTES = 1024L * 1024L
        private const val TARGET_CHUNK_BYTES = 12 * 1024
        private const val HARD_CHUNK_BYTES = 20 * 1024
        private const val DETECT_SAMPLE_BYTES = 64 * 1024
        private const val MAX_CHAPTERS = 3000

        private val CHAPTER_REGEX = Regex(
            "^\\s*(?:第[零一二三四五六七八九十百千万两0-9]{1,9}[章节回卷节部篇集][^\\n]{0,40}|" +
                "Chapter\\s+[0-9IVX]+[^\\n]{0,40}|" +
                "(?:序章|楔子|引言|尾声|番外|后记)[^\\n]{0,30})\\s*$",
            RegexOption.IGNORE_CASE
        )

        suspend fun open(
            context: Context,
            path: Path,
            overrideCharset: Charset? = null
        ): IndexedTextDocument = withContext(Dispatchers.IO) {
            val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            val handle = ViewerInput.materializeToFile(context, path, null, ext.ifEmpty { null })
            try {
                val file = handle.file
                val fileSize = file.length()
                val detectedCharset = overrideCharset ?: detectCharsetFromSample(file, fileSize)
                val isNovelLike = ext == "txt" || ext.isEmpty() || ext == "md"
                val (starts, chapters) = buildIndex(file, fileSize, detectedCharset, isNovelLike)
                IndexedTextDocument(handle, fileSize, detectedCharset, starts, chapters)
            } catch (t: Throwable) {
                handle.close()
                throw t
            }
        }

        private fun detectCharsetFromSample(file: java.io.File, fileSize: Long): Charset {
            if (fileSize <= 0L) return StandardCharsets.UTF_8
            val sampleLen = minOf(fileSize, DETECT_SAMPLE_BYTES.toLong()).toInt()
            val sample = ByteArray(sampleLen)
            FileInputStream(file).use { input ->
                var offset = 0
                while (offset < sampleLen) {
                    val n = input.read(sample, offset, sampleLen - offset)
                    if (n == -1) break
                    offset += n
                }
            }
            val detected = sample.detectCharset()
            // Prefer GB18030 over GB2312/GBK because GB18030 is a strict superset for Chinese novels.
            return if (detected.name().equals("GB2312", ignoreCase = true) ||
                detected.name().equals("GBK", ignoreCase = true)
            ) {
                runCatching { Charset.forName("GB18030") }.getOrDefault(detected)
            } else {
                detected
            }
        }

        private suspend fun buildIndex(
            file: java.io.File,
            fileSize: Long,
            charset: Charset,
            detectChapters: Boolean
        ): Pair<LongArray, List<TextChapter>> {
            if (fileSize <= 0L) {
                return longArrayOf(0L, 0L) to emptyList()
            }
            val starts = ArrayList<Long>((fileSize / TARGET_CHUNK_BYTES).toInt() + 4)
            starts += 0L
            val chapters = mutableListOf<TextChapter>()

            val isUtf8 = charset == StandardCharsets.UTF_8
            val buffer = ByteArray(64 * 1024)
            var fileOffset = 0L
            var chunkStart = 0L
            val lineBuf = if (detectChapters) java.io.ByteArrayOutputStream(256) else null

            FileInputStream(file).use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    for (i in 0 until read) {
                        val b = buffer[i]
                        val posAfter = fileOffset + i + 1
                        val inChunk = posAfter - chunkStart

                        if (lineBuf != null) {
                            if (b == '\n'.code.toByte()) {
                                if (chapters.size < MAX_CHAPTERS && lineBuf.size() in 2..160) {
                                    val line = String(lineBuf.toByteArray(), charset).trim()
                                    if (line.isNotEmpty() && CHAPTER_REGEX.matches(line)) {
                                        chapters += TextChapter(line, starts.size - 1)
                                    }
                                }
                                lineBuf.reset()
                            } else if (lineBuf.size() < 200 && b != '\r'.code.toByte()) {
                                lineBuf.write(b.toInt())
                            }
                        }

                        if (b == '\n'.code.toByte() && inChunk >= TARGET_CHUNK_BYTES) {
                            starts += posAfter
                            chunkStart = posAfter
                        } else if (inChunk >= HARD_CHUNK_BYTES) {
                            // Minified single-line file: split safely outside UTF-8 continuation bytes.
                            val nextIsContinuation = isUtf8 && (i + 1 < read) &&
                                ((buffer[i + 1].toInt() and 0xC0) == 0x80)
                            if (!nextIsContinuation) {
                                starts += posAfter
                                chunkStart = posAfter
                            }
                        }
                    }
                    fileOffset += read
                }
            }
            if (starts.last() < fileSize) {
                starts += fileSize
            }
            return starts.toLongArray() to chapters
        }
    }
}

/** Persists reading position per file and preferred reader font size. */
object TextReadingPrefs {
    private const val PREF_NAME = "text_reader_prefs"
    private const val KEY_FONT_SIZE = "font_size_sp"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getFontSizeSp(context: Context): Float =
        prefs(context).getFloat(KEY_FONT_SIZE, 15f).coerceIn(12f, 26f)

    fun setFontSizeSp(context: Context, sp: Float) {
        prefs(context).edit().putFloat(KEY_FONT_SIZE, sp.coerceIn(12f, 26f)).apply()
    }

    fun getReadingPosition(context: Context, path: Path): Pair<Int, Int> {
        val key = path.toUri().toString().hashCode().toString()
        val p = prefs(context)
        val index = p.getInt("idx_$key", 0).coerceAtLeast(0)
        val offset = p.getInt("off_$key", 0).coerceAtLeast(0)
        return index to offset
    }

    fun saveReadingPosition(context: Context, path: Path, chunkIndex: Int, scrollOffset: Int) {
        val key = path.toUri().toString().hashCode().toString()
        prefs(context).edit()
            .putInt("idx_$key", chunkIndex.coerceAtLeast(0))
            .putInt("off_$key", scrollOffset.coerceAtLeast(0))
            .apply()
    }
}
