/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import androidx.annotation.StringRes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isAudio
import me.zhanghai.android.files.file.isComicArchive
import me.zhanghai.android.files.file.isCsvOrTsv
import me.zhanghai.android.files.file.isDocx
import me.zhanghai.android.files.file.isEml
import me.zhanghai.android.files.file.isEpub
import me.zhanghai.android.files.file.isFont
import me.zhanghai.android.files.file.isHtml
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isIpynb
import me.zhanghai.android.files.file.isLegacyDoc
import me.zhanghai.android.files.file.isLegacyPpt
import me.zhanghai.android.files.file.isLegacyXls
import me.zhanghai.android.files.file.isMarkdown
import me.zhanghai.android.files.file.isMhtml
import me.zhanghai.android.files.file.isMobiOrAzw3
import me.zhanghai.android.files.file.isOdp
import me.zhanghai.android.files.file.isOds
import me.zhanghai.android.files.file.isOdt
import me.zhanghai.android.files.file.isOfd
import me.zhanghai.android.files.file.isPdf
import me.zhanghai.android.files.file.isPptx
import me.zhanghai.android.files.file.isRtf
import me.zhanghai.android.files.file.isSqliteDatabase
import me.zhanghai.android.files.file.isTextOrCode
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.file.isXlsx
import me.zhanghai.android.files.file.isXmind

/**
 * A broad file category for which the user can pick a default app to open with, à la Windows'
 * "Default apps". [queryMimeType] is the representative MIME used to list candidate apps.
 */
enum class FileOpenAppCategory(
    @param:StringRes val titleRes: Int,
    val queryMimeType: String,
    val matches: (MimeType) -> Boolean
) {
    IMAGE(R.string.settings_default_apps_image, "image/*", { it.isImage }),
    AUDIO(R.string.settings_default_apps_audio, "audio/*", { it.isAudio }),
    VIDEO(R.string.settings_default_apps_video, "video/*", { it.isVideo }),
    PDF(R.string.settings_default_apps_pdf, "application/pdf", { it.isPdf }),
    MARKDOWN_HTML(
        R.string.settings_default_apps_markdown_html,
        "text/markdown",
        { it.isMarkdown || it.isHtml || it.isEml || it.isMhtml || it.isIpynb || it.isOfd || it.isXmind }
    ),
    SPREADSHEET(
        R.string.settings_default_apps_spreadsheet,
        "text/csv",
        { it.isCsvOrTsv || it.isXlsx || it.isLegacyXls || it.isOds }
    ),
    DOCUMENT(
        R.string.settings_default_apps_document,
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        { it.isDocx || it.isLegacyDoc || it.isOdt || it.isRtf }
    ),
    PRESENTATION(
        R.string.settings_default_apps_presentation,
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        { it.isPptx || it.isLegacyPpt || it.isOdp }
    ),
    EBOOK(R.string.settings_default_apps_ebook, "application/epub+zip", { it.isEpub || it.isMobiOrAzw3 }),
    COMIC(R.string.settings_default_apps_comic, "application/vnd.comicbook+zip", { it.isComicArchive }),
    DATABASE(R.string.settings_default_apps_database, "application/vnd.sqlite3", { it.isSqliteDatabase }),
    FONT(R.string.settings_default_apps_font, "font/ttf", { it.isFont }),
    TEXT(R.string.settings_default_apps_text, "text/*", { it.isTextOrCode });

    companion object {
        fun forMimeType(mimeType: MimeType): FileOpenAppCategory? =
            entries.firstOrNull { it.matches(mimeType) }
    }
}
