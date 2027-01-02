/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.file.isAudio
import me.zhanghai.android.files.file.isComicArchive
import me.zhanghai.android.files.file.isCsvOrTsv
import me.zhanghai.android.files.file.isDocx
import me.zhanghai.android.files.file.isEbook
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isMarkdown
import me.zhanghai.android.files.file.isPdf
import me.zhanghai.android.files.file.isSupportedArchive
import me.zhanghai.android.files.file.isTextOrCode
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.file.isXlsx
import java.text.Collator

@Parcelize
data class FileSortOptions(
    val by: By,
    val order: Order,
    val isDirectoriesFirst: Boolean
) : Parcelable {
    fun createComparator(): Comparator<FileItem> {
        val nameAscending = Comparator<FileItem> { a, b ->
            val aUnimportant = NAME_UNIMPORTANT_PREFIXES.any { a.name.startsWith(it) }
            val bUnimportant = NAME_UNIMPORTANT_PREFIXES.any { b.name.startsWith(it) }
            if (aUnimportant != bUnimportant) {
                return@Comparator if (aUnimportant) 1 else -1
            }
            NaturalNameComparator.compare(a.name, b.name)
        }

        val primaryComparator: Comparator<FileItem> = when (by) {
            By.NAME -> if (order == Order.ASCENDING) nameAscending else nameAscending.reversed()
            By.TYPE -> {
                val base = Comparator<FileItem> { a, b ->
                    val rankCmp = semanticTypeRank(a.mimeType, a.extension)
                        .compareTo(semanticTypeRank(b.mimeType, b.extension))
                    if (rankCmp != 0) rankCmp
                    else a.extension.compareTo(b.extension, ignoreCase = true)
                }
                val ordered = if (order == Order.ASCENDING) base else base.reversed()
                ordered.then(nameAscending)
            }
            By.SIZE -> {
                val base = compareBy<FileItem> { it.attributes.size() }
                val ordered = if (order == Order.ASCENDING) base else base.reversed()
                ordered.then(nameAscending)
            }
            By.LAST_MODIFIED -> {
                val base = compareBy<FileItem> { it.attributes.lastModifiedTime() }
                val ordered = if (order == Order.ASCENDING) base else base.reversed()
                ordered.then(nameAscending)
            }
        }

        return if (isDirectoriesFirst) {
            Comparator<FileItem> { a, b ->
                val aDir = a.attributes.isDirectory
                val bDir = b.attributes.isDirectory
                when {
                    aDir != bDir -> if (aDir) -1 else 1
                    else -> primaryComparator.compare(a, b)
                }
            }
        } else {
            primaryComparator
        }
    }

    companion object {
        // Same behavior as Nautilus.
        private val NAME_UNIMPORTANT_PREFIXES = listOf(".", "#")
    }

    enum class By {
        NAME,
        TYPE,
        SIZE,
        LAST_MODIFIED
    }

    enum class Order {
        ASCENDING,
        DESCENDING
    }
}

/**
 * Natural alphanumeric comparator: compares digit runs numerically ("2" < "10", "第2章" < "第10章")
 * and text runs with locale-aware collation (Chinese pinyin + case-insensitive ASCII).
 */
object NaturalNameComparator : Comparator<String> {
    private val collator: ThreadLocal<Collator> = ThreadLocal.withInitial {
        Collator.getInstance().apply { strength = Collator.SECONDARY }
    }

    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length
        val locCollator = collator.get()!!

        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                val startA = ia
                while (ia < la && a[ia].isAsciiDigit()) ia++
                val startB = ib
                while (ib < lb && b[ib].isAsciiDigit()) ib++

                var nzA = startA
                while (nzA < ia - 1 && a[nzA] == '0') nzA++
                var nzB = startB
                while (nzB < ib - 1 && b[nzB] == '0') nzB++

                val lenA = ia - nzA
                val lenB = ib - nzB
                if (lenA != lenB) return lenA - lenB
                for (k in 0 until lenA) {
                    val d = a[nzA + k] - b[nzB + k]
                    if (d != 0) return d
                }
                // Equal numeric value: shorter leading zeros first.
                val rawLenDiff = (ia - startA) - (ib - startB)
                if (rawLenDiff != 0) return rawLenDiff
            } else {
                val startA = ia
                while (ia < la && !a[ia].isAsciiDigit()) ia++
                val startB = ib
                while (ib < lb && !b[ib].isAsciiDigit()) ib++
                val cmp = locCollator.compare(a.substring(startA, ia), b.substring(startB, ib))
                if (cmp != 0) return cmp
            }
        }
        return (la - ia) - (lb - ib)
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
}

/** Semantic file type grouping rank so similar formats stay clustered together when sorting by type. */
fun semanticTypeRank(mimeType: MimeType, extension: String): Int {
    val ext = extension.lowercase()
    return when {
        mimeType.isImage -> 1
        mimeType.isVideo -> 2
        mimeType.isAudio -> 3
        mimeType.isPdf || mimeType.isDocx || mimeType.isXlsx || mimeType.isEbook ||
            mimeType.isMarkdown || mimeType.isCsvOrTsv ||
            ext in setOf("doc", "xls", "ppt", "pptx", "rtf", "odt", "ods", "odp") -> 4
        mimeType.isApk || ext in setOf("apk", "apks", "xapk", "apkm") -> 5
        mimeType.isSupportedArchive || mimeType.isComicArchive ||
            ext in setOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst") -> 6
        mimeType.isTextOrCode -> 7
        else -> 8
    }
}
