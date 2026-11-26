package com.xiongzhipeng.enchron.mediaserver

import kotlinx.serialization.Serializable

enum class MediaServerKind {
    EMBY,
    JELLYFIN,
    PLEX
}

enum class MediaServerItemKind {
    MOVIE,
    SERIES,
    SEASON,
    EPISODE,
    FOLDER,
    OTHER
}

@Serializable
data class MediaServerConfig(
    val id: String,
    val kind: MediaServerKind,
    val displayName: String,
    val baseUrl: String,
    val userId: String = "",
    val clientDeviceId: String = "enchron-pico-01"
)

data class MediaServerLibrary(
    val id: String,
    val title: String,
    val collectionType: String = ""
)

data class MediaServerExternalSubtitle(
    val streamIndex: Int,
    val deliveryIndex: Int,
    val language: String,
    val title: String,
    val codec: String,
    val deliveryUrl: String
)

data class MediaServerVersion(
    val id: String,
    val name: String,
    val container: String,
    val sizeBytes: Long,
    val bitrate: Long,
    val supportsDirectPlay: Boolean,
    val streamUrl: String,
    val externalSubtitles: List<MediaServerExternalSubtitle> = emptyList()
)

data class MediaServerItem(
    val id: String,
    val serverId: String,
    val serverKind: MediaServerKind,
    val title: String,
    val kind: MediaServerItemKind,
    val overview: String = "",
    val year: Int? = null,
    val runtimeUs: Long = 0L,
    val resumePositionUs: Long = 0L,
    val watched: Boolean = false,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val primaryExtraKey: String? = null,
    val versions: List<MediaServerVersion> = emptyList(),
    val primaryArtworkUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null
)

data class MediaServerAuthSession(
    val userId: String,
    val accessToken: String,
    val serverName: String
)

data class PlexPinResponse(
    val id: Long,
    val code: String,
    val expiresAtEpochMs: Long,
    val authToken: String? = null
)
