package com.xiongzhipeng.enchron.medialibrary

enum class MediaLibrarySourceKind {
    LOCAL,
    SMB,
    WEBDAV,
    BLURAY_DISC
}

data class LibraryEntrySummary(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val sourceKind: MediaLibrarySourceKind
)
