/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.common

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin zero-dependency reader for Microsoft Compound File Binary (OLE2 / CFB) containers
 * used by legacy Office documents (.doc, .xls, .ppt).
 */
internal class Ole2CompoundFile private constructor(
    private val fileBytes: ByteArray,
    private val sectorSize: Int,
    private val miniSectorSize: Int,
    private val miniCutoff: Int,
    private val fat: IntArray,
    private val miniFat: IntArray,
    private val miniStream: ByteArray,
    private val entries: Map<String, DirEntry>
) {
    private data class DirEntry(
        val name: String,
        val type: Int,
        val startSector: Int,
        val size: Long
    )

    fun hasStream(name: String): Boolean = entries.containsKey(name)

    fun readStream(name: String): ByteArray? {
        val entry = entries[name] ?: return null
        if (entry.size <= 0L) return ByteArray(0)
        val targetSize = entry.size.toInt()
        return if (entry.size < miniCutoff && miniStream.isNotEmpty()) {
            readChain(miniStream, 0, miniSectorSize, miniFat, entry.startSector, targetSize)
        } else {
            readChain(fileBytes, sectorSize, sectorSize, fat, entry.startSector, targetSize)
        }
    }

    companion object {
        private const val END_OF_CHAIN = -2
        private const val FREE_SECT = -1
        private val MAGIC = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )

        @Throws(IOException::class)
        fun open(file: File): Ole2CompoundFile {
            if (file.length() > 64L * 1024L * 1024L) {
                throw IOException("Legacy Office file exceeds 64 MiB limit")
            }
            val bytes = RandomAccessFile(file, "r").use { raf ->
                val buf = ByteArray(raf.length().toInt())
                raf.readFully(buf)
                buf
            }
            if (bytes.size < 512) throw IOException("File too small to be OLE2")
            for (i in MAGIC.indices) {
                if (bytes[i] != MAGIC[i]) throw IOException("Not a valid OLE2 compound document")
            }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val sectorShift = bb.getShort(30).toInt() and 0xFFFF
            val miniSectorShift = bb.getShort(32).toInt() and 0xFFFF
            val sectorSize = 1 shl sectorShift
            val miniSectorSize = 1 shl miniSectorShift
            val fatSectorCount = bb.getInt(44)
            val firstDirSector = bb.getInt(48)
            val miniCutoff = bb.getInt(56)
            val firstMiniFatSector = bb.getInt(60)
            val miniFatSectorCount = bb.getInt(64)
            val firstDifatSector = bb.getInt(68)
            val difatSectorCount = bb.getInt(72)

            // Collect FAT sector indices from header (109 entries) + DIFAT chain
            val fatSectors = ArrayList<Int>(maxOf(fatSectorCount, 0))
            for (i in 0 until 109) {
                val sec = bb.getInt(76 + i * 4)
                if (sec >= 0) fatSectors += sec
            }
            var difatSec = firstDifatSector
            var difatGuard = 0
            while (difatSec >= 0 && difatGuard < difatSectorCount + 16) {
                difatGuard++
                val off = (difatSec + 1) * sectorSize
                if (off + sectorSize > bytes.size) break
                val entriesPerDifat = sectorSize / 4 - 1
                for (i in 0 until entriesPerDifat) {
                    val sec = bb.getInt(off + i * 4)
                    if (sec >= 0) fatSectors += sec
                }
                difatSec = bb.getInt(off + entriesPerDifat * 4)
            }

            // Build FAT table
            val intsPerSector = sectorSize / 4
            val fat = IntArray(fatSectors.size * intsPerSector) { FREE_SECT }
            fatSectors.forEachIndexed { idx, sec ->
                val off = (sec + 1) * sectorSize
                if (off + sectorSize <= bytes.size) {
                    for (j in 0 until intsPerSector) {
                        fat[idx * intsPerSector + j] = bb.getInt(off + j * 4)
                    }
                }
            }

            // Read Directory Stream
            val dirBytes = readChain(bytes, sectorSize, sectorSize, fat, firstDirSector, Int.MAX_VALUE)
            val dirBb = ByteBuffer.wrap(dirBytes).order(ByteOrder.LITTLE_ENDIAN)
            val dirCount = dirBytes.size / 128
            val entries = LinkedHashMap<String, DirEntry>()
            var rootStart = END_OF_CHAIN
            var rootSize = 0L
            for (i in 0 until dirCount) {
                val base = i * 128
                val nameLen = (dirBb.getShort(base + 64).toInt() and 0xFFFF).coerceIn(0, 64)
                val type = dirBb.get(base + 66).toInt() and 0xFF
                if (type == 0) continue
                val name = if (nameLen >= 2) {
                    String(dirBytes, base, nameLen - 2, StandardCharsets.UTF_16LE)
                } else {
                    ""
                }
                val startSec = dirBb.getInt(base + 116)
                val sizeLow = dirBb.getInt(base + 120).toLong() and 0xFFFFFFFFL
                if (type == 5) {
                    rootStart = startSec
                    rootSize = sizeLow
                } else if (type == 2 && name.isNotEmpty()) {
                    entries[name] = DirEntry(name, type, startSec, sizeLow)
                }
            }

            // Read MiniFAT & MiniStream
            val miniFatBytes = if (firstMiniFatSector >= 0 && miniFatSectorCount > 0) {
                readChain(bytes, sectorSize, sectorSize, fat, firstMiniFatSector, miniFatSectorCount * sectorSize)
            } else {
                ByteArray(0)
            }
            val miniFat = IntArray(miniFatBytes.size / 4)
            if (miniFat.isNotEmpty()) {
                val mfBb = ByteBuffer.wrap(miniFatBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in miniFat.indices) miniFat[i] = mfBb.getInt(i * 4)
            }
            val miniStream = if (rootStart >= 0 && rootSize > 0L) {
                readChain(bytes, sectorSize, sectorSize, fat, rootStart, rootSize.toInt())
            } else {
                ByteArray(0)
            }

            return Ole2CompoundFile(
                fileBytes = bytes,
                sectorSize = sectorSize,
                miniSectorSize = miniSectorSize,
                miniCutoff = miniCutoff,
                fat = fat,
                miniFat = miniFat,
                miniStream = miniStream,
                entries = entries
            )
        }

        private fun readChain(
            source: ByteArray,
            baseOffset: Int,
            secSize: Int,
            table: IntArray,
            startSector: Int,
            maxBytes: Int
        ): ByteArray {
            val out = ByteArrayOutputStream()
            var sec = startSector
            val visited = HashSet<Int>()
            while (sec >= 0 && sec < table.size && visited.add(sec) && out.size() < maxBytes) {
                val off = baseOffset + sec * secSize
                if (off < 0 || off >= source.size) break
                val toCopy = minOf(secSize, source.size - off, maxBytes - out.size())
                if (toCopy > 0) out.write(source, off, toCopy)
                sec = table[sec]
                if (sec == END_OF_CHAIN || sec < 0) break
            }
            return out.toByteArray()
        }
    }
}
