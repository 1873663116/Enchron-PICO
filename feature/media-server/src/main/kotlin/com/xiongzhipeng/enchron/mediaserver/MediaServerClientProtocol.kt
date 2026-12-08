package com.xiongzhipeng.enchron.mediaserver

interface MediaServerClientProtocol {
    val kind: MediaServerKind
    val capabilities: MediaServerCapabilities
        get() = MediaServerCapabilities.ALL

    suspend fun authenticate(login: MediaServerLogin): MediaServerAuthenticatedServer
    suspend fun views(server: MediaServerAuthenticatedServer): List<MediaServerLibraryView>
    suspend fun items(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery = MediaServerItemQuery()
    ): MediaServerItemPage

    suspend fun item(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): MediaServerLibraryItem

    suspend fun children(
        parent: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery = MediaServerItemQuery(sortBy = emptyList())
    ): MediaServerItemPage

    suspend fun resumeItems(
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery = MediaServerItemQuery(
            sortBy = listOf(MediaServerItemSort.DATE_PLAYED),
            sortOrder = MediaServerSortOrder.DESCENDING
        )
    ): MediaServerItemPage

    suspend fun latestItems(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int? = null
    ): List<MediaServerLibraryItem> = throw MediaServerError.InvalidResponse

    suspend fun nextUp(
        server: MediaServerAuthenticatedServer,
        seriesId: String? = null,
        startIndex: Int? = null,
        limit: Int? = null
    ): MediaServerItemPage

    suspend fun search(
        searchTerm: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery = MediaServerItemQuery()
    ): MediaServerItemPage

    suspend fun specialFeatures(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): List<MediaServerLibraryItem> = throw MediaServerError.InvalidResponse

    suspend fun similarItems(
        itemId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int? = null
    ): MediaServerItemPage = throw MediaServerError.InvalidResponse

    fun imageUrl(
        itemId: String,
        type: MediaServerImageType,
        tag: String? = null,
        size: MediaServerImageSize? = null,
        server: MediaServerAuthenticatedServer
    ): String

    fun backdropImageUrl(
        itemId: String,
        index: Int,
        tag: String? = null,
        size: MediaServerImageSize? = null,
        server: MediaServerAuthenticatedServer
    ): String = imageUrl(itemId, MediaServerImageType.BACKDROP, tag, size, server)

    suspend fun playbackInfo(
        item: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer
    ): MediaServerPlaybackSession

    fun externalSubtitleUrl(
        stream: MediaServerMediaStream,
        server: MediaServerAuthenticatedServer
    ): String

    suspend fun sendPlayingStarted(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    )

    suspend fun sendProgress(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    )

    suspend fun sendStopped(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    )
}
