package com.xiongzhipeng.enchron.mediaserver

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32

enum class FakeReportEvent {
    STARTED,
    PROGRESS,
    STOPPED
}

data class FakeReport(
    val event: FakeReportEvent,
    val report: MediaServerPlaybackReport
)

class FakeMediaServerClient(
    override val kind: MediaServerKind = MediaServerKind.EMBY,
    private val authenticatedServer: MediaServerAuthenticatedServer? = null,
    private val authenticationError: Throwable? = null,
    private val viewValues: List<MediaServerLibraryView> = emptyList(),
    private val itemValues: List<MediaServerLibraryItem> = emptyList(),
    private val resumeValues: List<MediaServerLibraryItem> = emptyList(),
    private val nextUpValues: List<MediaServerLibraryItem> = emptyList(),
    private val latestValues: Map<String, List<MediaServerLibraryItem>> = emptyMap(),
    private val itemById: Map<String, MediaServerLibraryItem> = emptyMap(),
    private val childrenById: Map<String, List<MediaServerLibraryItem>> = emptyMap(),
    private val playbackById: Map<String, MediaServerPlaybackSession> = emptyMap(),
    private val failingReportEvent: FakeReportEvent? = null,
    private val searchResponse: (suspend (String) -> MediaServerItemPage)? = null,
    private val beforeChildren: (suspend (MediaServerLibraryItem) -> Unit)? = null,
    private val beforeItem: (suspend (String) -> Unit)? = null
) : MediaServerClientProtocol {
    private val lock = Any()
    private var _viewsCallCount = 0
    private val _itemQueries = mutableListOf<MediaServerItemQuery>()
    private val _searchTerms = mutableListOf<String>()
    private val _reports = mutableListOf<FakeReport>()

    val viewsCallCount: Int get() = synchronized(lock) { _viewsCallCount }
    val itemQueries: List<MediaServerItemQuery> get() = synchronized(lock) { _itemQueries.toList() }
    val searchTerms: List<String> get() = synchronized(lock) { _searchTerms.toList() }
    val reports: List<FakeReport> get() = synchronized(lock) { _reports.toList() }

    override suspend fun authenticate(login: MediaServerLogin): MediaServerAuthenticatedServer {
        authenticationError?.let { throw it }
        return authenticatedServer ?: EmbyFixture.server
    }

    override suspend fun views(server: MediaServerAuthenticatedServer): List<MediaServerLibraryView> {
        synchronized(lock) { _viewsCallCount += 1 }
        return viewValues
    }

    override suspend fun items(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        synchronized(lock) { _itemQueries.add(query) }
        return MediaServerItemPage(itemValues, itemValues.size)
    }

    override suspend fun item(itemId: String, server: MediaServerAuthenticatedServer): MediaServerLibraryItem {
        beforeItem?.invoke(itemId)
        return itemById[itemId] ?: throw MediaServerError.InvalidResponse
    }

    override suspend fun children(
        parent: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        beforeChildren?.invoke(parent)
        val list = childrenById[parent.metadata.id].orEmpty()
        return MediaServerItemPage(list, list.size)
    }

    override suspend fun resumeItems(
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage = MediaServerItemPage(resumeValues, resumeValues.size)

    override suspend fun latestItems(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): List<MediaServerLibraryItem> = latestValues[viewId].orEmpty()

    override suspend fun nextUp(
        server: MediaServerAuthenticatedServer,
        seriesId: String?,
        startIndex: Int?,
        limit: Int?
    ): MediaServerItemPage = MediaServerItemPage(nextUpValues, nextUpValues.size)

    override suspend fun search(
        searchTerm: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        synchronized(lock) { _searchTerms.add(searchTerm) }
        searchResponse?.let { return it(searchTerm) }
        return MediaServerItemPage(itemValues, itemValues.size)
    }

    override suspend fun specialFeatures(itemId: String, server: MediaServerAuthenticatedServer): List<MediaServerLibraryItem> = emptyList()

    override suspend fun similarItems(itemId: String, server: MediaServerAuthenticatedServer, limit: Int?): MediaServerItemPage =
        MediaServerItemPage(emptyList(), 0)

    override fun imageUrl(
        itemId: String,
        type: MediaServerImageType,
        tag: String?,
        size: MediaServerImageSize?,
        server: MediaServerAuthenticatedServer
    ): String = "http://example.test/image"

    override suspend fun playbackInfo(
        item: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer
    ): MediaServerPlaybackSession =
        playbackById[item.metadata.id] ?: throw MediaServerError.DirectPlayUnavailable(item.metadata.id)

    override fun externalSubtitleUrl(stream: MediaServerMediaStream, server: MediaServerAuthenticatedServer): String {
        val delivery = stream.deliveryUrl ?: throw MediaServerError.ExternalSubtitleUnavailable(stream.index)
        return "http://example.test/emby$delivery?api_key=token"
    }

    override suspend fun sendPlayingStarted(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) {
        record(FakeReportEvent.STARTED, report)
    }

    override suspend fun sendProgress(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) {
        record(FakeReportEvent.PROGRESS, report)
    }

    override suspend fun sendStopped(report: MediaServerPlaybackReport, server: MediaServerAuthenticatedServer) {
        record(FakeReportEvent.STOPPED, report)
    }

    private fun record(event: FakeReportEvent, report: MediaServerPlaybackReport) {
        if (failingReportEvent == event) throw MediaServerError.HttpStatus(500)
        synchronized(lock) { _reports.add(FakeReport(event, report)) }
    }
}

class InMemoryMediaServerStore(
    initialServer: MediaServerAuthenticatedServer? = null,
    private val saveError: Throwable? = null
) : MediaServerServerStoring {
    @Volatile
    var savedServer: MediaServerAuthenticatedServer? = initialServer
        private set

    override fun loadServer(): MediaServerAuthenticatedServer? = savedServer

    override fun saveServer(server: MediaServerAuthenticatedServer) {
        saveError?.let { throw it }
        savedServer = server
    }

    override fun deleteServer() {
        savedServer = null
    }
}

object EmbyFixture {
    val server = MediaServerAuthenticatedServer(
        id = "server",
        name = "Server",
        baseAddress = "http://example.test:8096",
        accessToken = "token",
        userId = "user"
    )

    val bridgeServer = MediaServerAuthenticatedServer(
        id = "server",
        name = "Server",
        baseAddress = "http://example.test",
        accessToken = "token",
        userId = "user"
    )

    val testIdentity = MediaServerClientIdentity(
        name = "Enchron",
        version = "1",
        deviceName = "Tests",
        deviceId = "tests"
    )

    fun session(
        client: MediaServerClientProtocol,
        srv: MediaServerAuthenticatedServer = server
    ): MediaServerSessionViewModel = MediaServerSessionViewModel(
        client = client,
        store = InMemoryMediaServerStore(initialServer = srv)
    )

    fun client(
        item: MediaServerLibraryItem,
        sources: List<MediaServerMediaSource>,
        sessionId: String = "session"
    ): FakeMediaServerClient = FakeMediaServerClient(
        itemById = mapOf(item.metadata.id to item),
        playbackById = mapOf(item.metadata.id to MediaServerPlaybackSession(id = sessionId, mediaSources = sources))
    )

    fun movie(
        id: String,
        name: String? = null,
        resumeTicks: Long = 0L,
        mediaSourceId: String? = null
    ): MediaServerLibraryItem = MediaServerLibraryItem.Movie(
        MediaServerMovie(metadata(id = id, name = name, resumeTicks = resumeTicks, mediaSourceId = mediaSourceId))
    )

    fun series(id: String): MediaServerLibraryItem =
        MediaServerLibraryItem.Series(MediaServerSeries(metadata(id = id)))

    fun boxSet(id: String): MediaServerLibraryItem =
        MediaServerLibraryItem.BoxSet(MediaServerBoxSet(metadata(id = id)))

    fun season(
        id: String,
        name: String? = null,
        seriesId: String = "series",
        indexNumber: Int? = 1
    ): MediaServerSeason = MediaServerSeason(
        metadata = metadata(id = id, name = name),
        seriesId = seriesId,
        indexNumber = indexNumber
    )

    fun episode(
        id: String,
        name: String? = null,
        seriesId: String = "series",
        seasonId: String? = "season-1",
        seasonNumber: Int? = 1,
        episodeNumber: Int? = null,
        resumeTicks: Long = 0L,
        mediaSourceId: String? = null,
        entityTag: String? = null
    ): MediaServerEpisode = MediaServerEpisode(
        metadata = metadata(
            id = id,
            name = name,
            resumeTicks = resumeTicks,
            mediaSourceId = mediaSourceId,
            entityTag = entityTag
        ),
        seriesId = seriesId,
        seasonId = seasonId,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber
    )

    fun metadata(
        id: String,
        name: String? = null,
        resumeTicks: Long = 0L,
        mediaSourceId: String? = null,
        entityTag: String? = null,
        runTimeTicks: Long? = 900_000_000L,
        sizeInBytes: Long? = 1_000L
    ): MediaServerItemMetadata = MediaServerItemMetadata(
        id = id,
        name = name ?: id,
        imageTags = MediaServerImageTags(),
        overview = null,
        runTimeTicks = runTimeTicks,
        userData = MediaServerUserData(playbackPositionTicks = resumeTicks, played = false, unplayedItemCount = null),
        entityTag = entityTag ?: "etag-$id",
        sizeInBytes = sizeInBytes,
        mediaSources = mediaSourceId?.let {
            listOf(
                MediaServerMediaSourceDescription(
                    id = it,
                    displayName = "Version",
                    container = "mkv",
                    mediaStreams = emptyList()
                )
            )
        }.orEmpty()
    )

    fun source(
        id: String,
        itemId: String = "movie",
        container: String = "mkv",
        streams: List<MediaServerMediaStream> = emptyList(),
        defaults: MediaServerDefaultStreamIndexes = MediaServerDefaultStreamIndexes(video = 0, audio = 1, subtitle = null)
    ): MediaServerMediaSource = MediaServerMediaSource(
        id = id,
        displayName = id,
        container = container,
        sizeInBytes = 1_000L,
        mediaStreams = streams,
        defaultStreamIndexes = defaults,
        directPlayUrl = "http://example.test/video/$id.$container",
        versionedIdentity = MediaServerVersionedIdentity.emby(
            serverId = "server",
            itemId = itemId,
            mediaSourceId = id,
            itemEntityTag = "etag-$itemId",
            sizeInBytes = 1_000L,
            runTimeTicks = 900_000_000L
        )
    )

    fun stream(
        index: Int,
        kind: MediaServerMediaStreamKind,
        external: Boolean,
        deliveryUrl: String? = null,
        codec: String = "srt"
    ): MediaServerMediaStream = MediaServerMediaStream(
        index = index,
        kind = kind,
        codec = codec,
        language = "eng",
        displayTitle = "English",
        channels = null,
        isDefault = false,
        isForced = false,
        isExternal = external,
        deliveryUrl = deliveryUrl
    )

    fun minimalJpegBytes(width: Int = 4, height: Int = 4): ByteArray {
        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.writeShort(0xFFD8)
        dos.writeShort(0xFFC0)
        dos.writeShort(11)
        dos.writeByte(8)
        dos.writeShort(height)
        dos.writeShort(width)
        dos.writeByte(1)
        dos.writeByte(1)
        dos.writeByte(0x11)
        dos.writeByte(0)
        dos.writeShort(0xFFD9)
        dos.flush()
        return out.toByteArray()
    }

    fun minimalPngBytes(width: Int = 8, height: Int = 8, withAlpha: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream()
        val ihdrDos = DataOutputStream(ihdr)
        ihdrDos.writeInt(width)
        ihdrDos.writeInt(height)
        ihdrDos.writeByte(8)
        ihdrDos.writeByte(if (withAlpha) 6 else 2)
        ihdrDos.writeByte(0)
        ihdrDos.writeByte(0)
        ihdrDos.writeByte(0)
        ihdrDos.flush()
        writePngChunk(out, "IHDR", ihdr.toByteArray())
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, payload: ByteArray) {
        val dos = DataOutputStream(out)
        dos.writeInt(payload.size)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.write(typeBytes)
        dos.write(payload)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(payload)
        dos.writeInt(crc.value.toInt())
        dos.flush()
    }
}
