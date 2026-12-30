package me.zhanghai.android.files.filelist

import me.zhanghai.android.files.category.FileCategory

sealed interface FileListTabContent {
    data class Directory(
        val trail: TrailData,
        val scrollIndex: Int = 0,
        val scrollOffset: Int = 0
    ) : FileListTabContent

    data class Category(
        val category: FileCategory
    ) : FileListTabContent
}

data class FileListTab(
    val id: Long,
    val content: FileListTabContent
)
