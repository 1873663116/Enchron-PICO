package com.xiongzhipeng.enchron.mediaserver

enum class MediaServerProvider {
    EMBY,
    JELLYFIN,
    PLEX
}

data class MediaServerAccountSummary(
    val id: String,
    val provider: MediaServerProvider,
    val serverName: String
)
