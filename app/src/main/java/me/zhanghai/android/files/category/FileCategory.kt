package me.zhanghai.android.files.category

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.navigation.NavigationIconColor

enum class FileCategory(
    val key: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val shortTitleRes: Int,
    @param:DrawableRes val iconRes: Int,
    val iconColor: NavigationIconColor
) {
    RECENT(
        key = "category:recent",
        titleRes = R.string.navigation_category_recent,
        shortTitleRes = R.string.navigation_category_recent_short,
        iconRes = R.drawable.recent_icon_white_24dp,
        iconColor = NavigationIconColor.BLUE
    ),
    DOCUMENTS(
        key = "category:documents",
        titleRes = R.string.navigation_category_documents,
        shortTitleRes = R.string.navigation_category_documents_short,
        iconRes = R.drawable.document_icon_white_24dp,
        iconColor = NavigationIconColor.TEAL
    ),
    APKS(
        key = "category:apks",
        titleRes = R.string.navigation_category_apks,
        shortTitleRes = R.string.navigation_category_apks_short,
        iconRes = R.drawable.apps_icon_white_24dp,
        iconColor = NavigationIconColor.PURPLE
    ),
    ARCHIVES(
        key = "category:archives",
        titleRes = R.string.navigation_category_archives,
        shortTitleRes = R.string.navigation_category_archives_short,
        iconRes = R.drawable.archive_icon_control_normal_24dp,
        iconColor = NavigationIconColor.ORANGE
    );

    companion object {
        fun fromKey(key: String): FileCategory? = entries.firstOrNull { it.key == key }
    }
}

enum class DocumentSubCategory(
    @param:StringRes val titleRes: Int,
    vararg exts: String
) {
    ALL(R.string.category_doc_all),
    PDF(R.string.category_doc_pdf, "pdf"),
    WORD(R.string.category_doc_word, "doc", "docx", "wps", "odt", "rtf"),
    EXCEL(R.string.category_doc_excel, "xls", "xlsx", "et", "ods", "csv", "tsv"),
    PPT(R.string.category_doc_ppt, "ppt", "pptx", "dps", "odp"),
    EBOOK(R.string.category_doc_ebook, "epub", "mobi", "azw3", "azw", "fb2", "fbz", "fb2.zip"),
    TEXT(R.string.category_doc_text, "txt", "md", "markdown"),
    DATA_AND_LOG(R.string.category_doc_data_log, "json", "xml", "yaml", "yml", "log", "ofd", "xmind");

    private val ownExtensions: List<String> = exts.asList()

    val extensions: List<String>
        get() = if (this == ALL) ALL_DOCUMENT_EXTENSIONS else ownExtensions

    val extensionSet: Set<String>
        get() = if (this == ALL) ALL_DOCUMENT_EXTENSION_SET else ownExtensions.toSet()

    val mimeTypes: List<String>
        get() = if (this == ALL || this == PDF) listOf("application/pdf") else emptyList()

    companion object {
        private val ALL_DOCUMENT_EXTENSIONS: List<String> =
            listOf(PDF, WORD, EXCEL, PPT, EBOOK, TEXT).flatMap { it.ownExtensions } + listOf("ofd", "xmind")
        private val ALL_DOCUMENT_EXTENSION_SET: Set<String> = ALL_DOCUMENT_EXTENSIONS.toSet()
    }
}
