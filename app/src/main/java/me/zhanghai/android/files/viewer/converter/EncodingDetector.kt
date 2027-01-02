package me.zhanghai.android.files.viewer.converter

import org.mozilla.universalchardet.UniversalDetector
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Multi-point encoding detector that skips pure-ASCII headers/banners and delegates to
 * juniversalchardet with strict UTF-8 and GB18030 fallbacks.
 */
object EncodingDetector {

    val COMMON_CHARSETS: List<Pair<String, Charset?>> = buildList {
        add("Auto" to null)
        val names = listOf(
            "UTF-8",
            "GB18030",
            "GBK",
            "Big5",
            "UTF-16LE",
            "UTF-16BE",
            "Shift_JIS",
            "EUC-KR",
            "ISO-8859-1"
        )
        for (name in names) {
            runCatching { Charset.forName(name) }.getOrNull()?.let { add(name to it) }
        }
    }

    fun detect(file: File): Charset {
        val length = file.length()
        if (length <= 0L) return StandardCharsets.UTF_8

        val samples = readMultiPointSamples(file, length)
        if (samples.isEmpty()) return StandardCharsets.UTF_8

        val head = samples.first()
        detectBom(head)?.let { return it }

        // Feed juniversalchardet with all non-ASCII-rich samples (head, 1/3, 2/3).
        val detector = UniversalDetector(null)
        for (chunk in samples) {
            if (detector.isDone) break
            detector.handleData(chunk, 0, chunk.size)
        }
        detector.dataEnd()
        val detectedName = detector.detectedCharset
        detector.reset()

        if (!detectedName.isNullOrBlank()) {
            val normalized = when (detectedName.uppercase()) {
                "GB2312", "GBK", "HZ-GB-2312" -> "GB18030"
                else -> detectedName
            }
            runCatching { Charset.forName(normalized) }.getOrNull()?.let { charset ->
                // Verify UTF-8 strictly if detector guessed UTF-8; otherwise trust detector.
                if (charset != StandardCharsets.UTF_8 || samples.all { isValidUtf8Sample(it) }) {
                    return charset
                }
            }
        }

        if (samples.all { isValidUtf8Sample(it) }) {
            return StandardCharsets.UTF_8
        }
        return runCatching { Charset.forName("GB18030") }.getOrDefault(StandardCharsets.UTF_8)
    }

    private fun readMultiPointSamples(file: File, length: Long): List<ByteArray> {
        val sampleSize = 32 * 1024
        if (length <= sampleSize * 2L) {
            val buf = ByteArray(length.toInt())
            RandomAccessFile(file, "r").use { it.readFully(buf) }
            return listOf(buf)
        }
        val offsets = longArrayOf(
            0L,
            (length / 3L).coerceAtLeast(0L),
            ((length * 2L) / 3L).coerceAtMost((length - sampleSize).coerceAtLeast(0L))
        )
        val result = ArrayList<ByteArray>(3)
        RandomAccessFile(file, "r").use { raf ->
            for (offset in offsets) {
                val toRead = minOf(sampleSize.toLong(), length - offset).toInt()
                if (toRead <= 0) continue
                val buf = ByteArray(toRead)
                raf.seek(offset)
                val read = raf.read(buf)
                if (read > 0) {
                    val actual = if (read == toRead) buf else buf.copyOf(read)
                    result += actual
                }
            }
        }
        // Prefer chunks that contain non-ASCII bytes if head is pure ASCII (e.g., banner/copyright).
        val nonAsciiChunks = result.filter { hasNonAscii(it) }
        return if (nonAsciiChunks.isNotEmpty()) {
            // Keep head first for BOM check, then non-ASCII chunks.
            val ordered = ArrayList<ByteArray>(result.size)
            ordered += result.first()
            for (chunk in nonAsciiChunks) {
                if (chunk !== result.first()) ordered += chunk
            }
            ordered
        } else {
            result
        }
    }

    private fun hasNonAscii(bytes: ByteArray): Boolean {
        for (b in bytes) {
            if ((b.toInt() and 0x80) != 0) return true
        }
        return false
    }

    fun detectBom(bytes: ByteArray): Charset? = when {
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> StandardCharsets.UTF_8
        bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte() -> StandardCharsets.UTF_16BE
        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() -> StandardCharsets.UTF_16LE
        else -> null
    }

    private fun isValidUtf8Sample(bytes: ByteArray): Boolean {
        // Trim up to 3 trailing bytes in case sample cut a multi-byte UTF-8 sequence.
        var end = bytes.size
        var trimmed = 0
        while (end > 0 && trimmed < 3 && (bytes[end - 1].toInt() and 0xC0) == 0x80) {
            end--
            trimmed++
        }
        if (end > 0 && (bytes[end - 1].toInt() and 0xC0) == 0xC0) {
            end--
        }
        // Trim up to 3 leading continuation bytes for mid-file samples.
        var start = 0
        while (start < end && start < 3 && (bytes[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        if (start >= end) return true
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, start, end - start))
            true
        } catch (_: Exception) {
            false
        }
    }
}
