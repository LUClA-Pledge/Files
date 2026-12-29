/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.coil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max

/**
 * Zero-dependency lightweight Coil decoder for:
 * - Adobe Photoshop (.psd): decodes the trailing composite image data (Raw or PackBits RLE,
 *   8-bit Grayscale / RGB / CMYK) or falls back to embedded 8BIM JPEG thumbnail.
 * - Camera RAW (.dng, .cr2, .cr3, .nef, .arw, .orf, .rw2, .raf, .pef, .srw): extracts the
 *   largest embedded JPEG preview stream without heavy libraw native decoding.
 */
class PsdAndRawDecoder(
    private val source: ImageSource,
    private val isPsd: Boolean
) : Decoder {

    override suspend fun decode(): DecodeResult {
        val bytes = source.source().readByteArray()
        val (bitmap, sampled) = if (isPsd) {
            decodePsd(bytes)
        } else {
            decodeEmbeddedJpeg(bytes)
        } ?: throw IOException("Unable to decode ${if (isPsd) "PSD" else "RAW"} preview")
        return DecodeResult(
            image = bitmap.asImage(),
            isSampled = sampled
        )
    }

    private fun decodePsd(bytes: ByteArray): Pair<Bitmap, Boolean>? {
        if (bytes.size < 26) return null
        if (bytes[0] != '8'.code.toByte() || bytes[1] != 'B'.code.toByte() ||
            bytes[2] != 'P'.code.toByte() || bytes[3] != 'S'.code.toByte()
        ) {
            return null
        }
        val version = u16BE(bytes, 4)
        if (version != 1 && version != 2) return null
        val isPsb = version == 2
        val channels = u16BE(bytes, 12)
        val height = u32BE(bytes, 14).toInt()
        val width = u32BE(bytes, 18).toInt()
        val depth = u16BE(bytes, 22)
        val colorMode = u16BE(bytes, 24)
        if (width <= 0 || height <= 0 || channels <= 0) return null

        var offset = 26
        // 1. Color Mode Data section
        if (offset + 4 > bytes.size) return null
        val colorModeLen = u32BE(bytes, offset).toInt()
        offset += 4 + max(0, colorModeLen)

        // 2. Image Resources section (save range for fallback thumbnail)
        if (offset + 4 > bytes.size) return null
        val imageResLen = u32BE(bytes, offset).toInt()
        val imageResStart = offset + 4
        offset = imageResStart + max(0, imageResLen)

        // 3. Layer and Mask Information section
        if (offset + (if (isPsb) 8 else 4) > bytes.size) {
            return decodeEmbeddedJpeg(bytes)
        }
        val layerLen = if (isPsb) {
            val hi = u32BE(bytes, offset)
            val lo = u32BE(bytes, offset + 4)
            offset += 8
            ((hi shl 32) or lo).toInt()
        } else {
            val l = u32BE(bytes, offset).toInt()
            offset += 4
            l
        }
        offset += max(0, layerLen)

        // 4. Composite Image Data section
        if (depth == 8 && offset + 2 <= bytes.size &&
            (colorMode == 1 || colorMode == 3 || colorMode == 4)
        ) {
            val compression = u16BE(bytes, offset)
            offset += 2
            val decoded = when (compression) {
                0 -> decodePsdRaw(bytes, offset, width, height, channels, colorMode)
                1 -> decodePsdRle(bytes, offset, width, height, channels, colorMode, isPsb)
                else -> null
            }
            if (decoded != null) return decoded
        }

        // Fallback: embedded JPEG thumbnail inside Image Resources (8BIM)
        return decodeEmbeddedJpeg(bytes)
    }

    private fun decodePsdRaw(
        bytes: ByteArray,
        startOffset: Int,
        width: Int,
        height: Int,
        channels: Int,
        colorMode: Int
    ): Pair<Bitmap, Boolean>? {
        val planeSize = width.toLong() * height.toLong()
        val neededChannels = when (colorMode) {
            1 -> 1
            3 -> minOf(channels, 4)
            4 -> 4
            else -> return null
        }
        if (startOffset + planeSize * neededChannels > bytes.size) return null

        val step = computeSampleStep(width, height)
        val outW = max(1, (width + step - 1) / step)
        val outH = max(1, (height + step - 1) / step)
        val pixels = IntArray(outW * outH)

        var outIdx = 0
        for (y in 0 until height step step) {
            val rowOffset = y.toLong() * width
            for (x in 0 until width step step) {
                val p = (rowOffset + x).toInt()
                pixels[outIdx++] = sampleColor(
                    colorMode = colorMode,
                    channels = channels,
                    c0 = bytes[startOffset + p].toInt() and 0xFF,
                    c1 = if (neededChannels > 1) bytes[startOffset + planeSize.toInt() + p].toInt() and 0xFF else 0,
                    c2 = if (neededChannels > 2) bytes[startOffset + (planeSize * 2).toInt() + p].toInt() and 0xFF else 0,
                    c3 = if (neededChannels > 3) bytes[startOffset + (planeSize * 3).toInt() + p].toInt() and 0xFF else 255
                )
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888) to (step > 1)
    }

    private fun decodePsdRle(
        bytes: ByteArray,
        startOffset: Int,
        width: Int,
        height: Int,
        channels: Int,
        colorMode: Int,
        isPsb: Boolean
    ): Pair<Bitmap, Boolean>? {
        val totalRows = height * channels
        val countEntrySize = if (isPsb) 4 else 2
        val countsBytes = totalRows.toLong() * countEntrySize
        if (startOffset + countsBytes > bytes.size) return null

        val rowCounts = IntArray(totalRows)
        var pos = startOffset
        for (i in 0 until totalRows) {
            rowCounts[i] = if (isPsb) u32BE(bytes, pos).toInt() else u16BE(bytes, pos)
            pos += countEntrySize
        }

        val neededChannels = when (colorMode) {
            1 -> 1
            3 -> minOf(channels, 4)
            4 -> 4
            else -> return null
        }

        // Record start offset of each row for channels we need
        val rowOffsets = IntArray(height * neededChannels)
        for (ch in 0 until channels) {
            for (y in 0 until height) {
                val rIdx = ch * height + y
                if (ch < neededChannels) {
                    rowOffsets[rIdx] = pos
                }
                pos += rowCounts[rIdx]
                if (pos > bytes.size) return null
            }
        }

        val step = computeSampleStep(width, height)
        val outW = max(1, (width + step - 1) / step)
        val outH = max(1, (height + step - 1) / step)
        val pixels = IntArray(outW * outH)
        val rowBufs = Array(neededChannels) { ByteArray(width) }

        var outIdx = 0
        for (y in 0 until height step step) {
            for (ch in 0 until neededChannels) {
                val rIdx = ch * height + y
                unpackPackBits(bytes, rowOffsets[rIdx], rowCounts[rIdx], rowBufs[ch])
            }
            for (x in 0 until width step step) {
                pixels[outIdx++] = sampleColor(
                    colorMode = colorMode,
                    channels = channels,
                    c0 = rowBufs[0][x].toInt() and 0xFF,
                    c1 = if (neededChannels > 1) rowBufs[1][x].toInt() and 0xFF else 0,
                    c2 = if (neededChannels > 2) rowBufs[2][x].toInt() and 0xFF else 0,
                    c3 = if (neededChannels > 3) rowBufs[3][x].toInt() and 0xFF else 255
                )
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888) to (step > 1)
    }

    private fun unpackPackBits(src: ByteArray, srcOff: Int, srcLen: Int, dst: ByteArray) {
        var s = srcOff
        val sEnd = minOf(src.size, srcOff + srcLen)
        var d = 0
        while (s < sEnd && d < dst.size) {
            val n = src[s++].toInt()
            when {
                n >= 0 -> {
                    val count = minOf(n + 1, dst.size - d, sEnd - s)
                    System.arraycopy(src, s, dst, d, count)
                    s += n + 1
                    d += count
                }
                n != -128 -> {
                    val count = minOf(1 - n, dst.size - d)
                    if (s >= sEnd) break
                    val v = src[s++]
                    for (i in 0 until count) dst[d++] = v
                }
            }
        }
    }

    private fun sampleColor(colorMode: Int, channels: Int, c0: Int, c1: Int, c2: Int, c3: Int): Int =
        when (colorMode) {
            1 -> Color.rgb(c0, c0, c0)
            3 -> {
                val a = if (channels >= 4) c3 else 255
                Color.argb(a, c0, c1, c2)
            }
            4 -> {
                // PSD stores CMYK inverted (255 = 0% ink, 0 = 100% ink)
                val r = (c0 * c3) / 255
                val g = (c1 * c3) / 255
                val b = (c2 * c3) / 255
                Color.rgb(r, g, b)
            }
            else -> Color.BLACK
        }

    private fun decodeEmbeddedJpeg(bytes: ByteArray): Pair<Bitmap, Boolean>? {
        var bestStart = -1
        var bestEnd = -1
        var bestLen = 0
        var i = 0
        while (i + 3 < bytes.size) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD8.toByte() && bytes[i + 2] == 0xFF.toByte()) {
                val end = findJpegEnd(bytes, i + 3)
                if (end > i) {
                    val len = end - i
                    if (len > bestLen) {
                        bestStart = i
                        bestEnd = end
                        bestLen = len
                    }
                    i = end
                    continue
                }
            }
            i++
        }
        if (bestStart < 0 || bestLen < 1024) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, bestStart, bestLen, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val step = computeSampleStep(bounds.outWidth, bounds.outHeight)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = step }
        val bmp = BitmapFactory.decodeByteArray(bytes, bestStart, bestLen, decodeOpts) ?: return null
        return bmp to (step > 1)
    }

    private fun findJpegEnd(bytes: ByteArray, from: Int): Int {
        var i = from
        while (i + 1 < bytes.size) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD9.toByte()) {
                return i + 2
            }
            i++
        }
        return -1
    }

    private fun computeSampleStep(width: Int, height: Int): Int {
        var step = 1
        var maxDim = max(width, height)
        while (maxDim > MAX_EDGE_PX) {
            step *= 2
            maxDim /= 2
        }
        return step
    }

    private fun u16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32BE(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader
        ): Decoder? {
            val mime = result.mimeType.orEmpty().lowercase()
            val peek = result.source.source().peek()
            val header = ByteArray(16)
            val read = peek.read(header)
            if (read < 4) return null

            val isPsd = header[0] == '8'.code.toByte() && header[1] == 'B'.code.toByte() &&
                header[2] == 'P'.code.toByte() && header[3] == 'S'.code.toByte()
            if (isPsd) {
                return PsdAndRawDecoder(result.source, isPsd = true)
            }

            if (isRawHeaderOrMime(header, read, mime)) {
                return PsdAndRawDecoder(result.source, isPsd = false)
            }
            return null
        }

        private fun isRawHeaderOrMime(header: ByteArray, read: Int, mime: String): Boolean {
            if (mime in RAW_MIME_TYPES) return true
            // Fujifilm RAF
            if (read >= 15 && String(header, 0, 15, Charsets.US_ASCII) == "FUJIFILMCCD-RAW") {
                return true
            }
            // Canon CR3 (ISO BMFF ftypcrx)
            if (read >= 11 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte() &&
                header[8] == 'c'.code.toByte() && header[9] == 'r'.code.toByte() &&
                header[10] == 'x'.code.toByte()
            ) {
                return true
            }
            return false
        }

        private companion object {
            val RAW_MIME_TYPES = setOf(
                "image/x-adobe-dng",
                "image/x-canon-cr2",
                "image/x-canon-cr3",
                "image/x-nikon-nef",
                "image/x-sony-arw",
                "image/x-olympus-orf",
                "image/x-panasonic-rw2",
                "image/x-fuji-raf",
                "image/x-pentax-pef",
                "image/x-samsung-srw"
            )
        }
    }

    private companion object {
        const val MAX_EDGE_PX = 2048
    }
}
