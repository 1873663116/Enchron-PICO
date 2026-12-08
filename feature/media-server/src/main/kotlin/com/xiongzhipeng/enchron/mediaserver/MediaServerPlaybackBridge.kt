package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.math.roundToLong

enum class MediaServerPlaybackStartAction(val rawValue: String) {
    RESUME("resume"),
    FROM_BEGINNING("fromBeginning")
}

data class MediaServerPlaybackSelection(
    val item: MediaServerLibraryItem,
    val mediaSourceId: String? = null,
    val startAction: MediaServerPlaybackStartAction,
    val seasonEpisodes: List<MediaServerEpisode>? = null
) {
    constructor(
        episode: MediaServerEpisode,
        mediaSourceId: String? = null,
        startAction: MediaServerPlaybackStartAction,
        seasonEpisodes: List<MediaServerEpisode>
    ) : this(
        item = MediaServerLibraryItem.Episode(episode),
        mediaSourceId = mediaSourceId,
        startAction = startAction,
        seasonEpisodes = seasonEpisodes
    )

    val resumeCandidateSeconds: Double
        get() {
            if (startAction != MediaServerPlaybackStartAction.RESUME) return 0.0
            val ticks = item.metadata.userData?.playbackPositionTicks ?: return 0.0
            if (ticks <= 0L) return 0.0
            return ticks.toDouble() / 10_000_000.0
        }

    fun replacingStartAction(startAction: MediaServerPlaybackStartAction): MediaServerPlaybackSelection =
        copy(startAction = startAction)
}

data class MediaServerPreparedPlaybackEvidence(
    val serverId: String,
    val userId: String,
    val itemId: String,
    val mediaSourceId: String,
    val playSessionId: String,
    val requestedAction: MediaServerPlaybackStartAction,
    val freshServerProgressTicks: Long?,
    val appliedStartTicks: Long
)

data class MediaServerAcceptedPlaybackReport(
    val event: Event,
    val serverId: String,
    val userId: String,
    val itemId: String,
    val mediaSourceId: String,
    val playSessionId: String,
    val positionTicks: Long
) {
    enum class Event(val rawValue: String) {
        STARTED("started"),
        PROGRESS("progress"),
        STOPPED("stopped")
    }
}

enum class MediaServerPlaybackProgressReason {
    TIME_UPDATE,
    PAUSE,
    UNPAUSE,
    AUDIO_TRACK_CHANGE,
    SUBTITLE_TRACK_CHANGE
}

data class MediaServerSessionReportInput(
    val positionSeconds: Double,
    val isPaused: Boolean,
    val selectedAudioTrackId: String? = null,
    val selectedSubtitleTrackId: String? = null
)

enum class MediaServerCollectionOrigin {
    STANDALONE,
    MEDIA_SERVER
}

enum class MediaServerViewingStateAuthority {
    LOCAL,
    MEDIA_SERVER
}

sealed interface MediaServerSubtitleTrackPreference {
    data object Off : MediaServerSubtitleTrackPreference
    data class EmbeddedTrack(val id: String) : MediaServerSubtitleTrackPreference
    data class ExternalSource(val id: String) : MediaServerSubtitleTrackPreference
}

data class MediaServerTrackSelectionPreference(
    val audioTrackId: String? = null,
    val subtitleTrack: MediaServerSubtitleTrackPreference = MediaServerSubtitleTrackPreference.Off
)

data class MediaServerResolvedExternalSubtitle(
    val id: String,
    val url: String,
    val displayName: String,
    val remoteUrl: String,
    val handleId: String
)

data class MediaServerPlaybackQueueEntry(
    val id: String,
    val displayName: String,
    val episodeNumber: Int?,
    val isCurrent: Boolean
)

data class MediaServerPlaybackQueueSnapshot(
    val entries: List<MediaServerPlaybackQueueEntry> = emptyList()
) {
    companion object {
        val EMPTY = MediaServerPlaybackQueueSnapshot(emptyList())
    }
}

data class MediaServerPlaybackLaunchRequest(
    val url: String,
    val directPlayUrl: String,
    val byteStreamHandleId: String,
    val byteSource: MediaServerByteSource,
    val displayName: String,
    val fileSizeInBytes: Long?,
    val overview: String?,
    val collectionOrigin: MediaServerCollectionOrigin,
    val versionedIdentity: MediaServerVersionedIdentity?,
    val trackPreferenceScopeKey: String?,
    val externalSubtitleSources: List<MediaServerResolvedExternalSubtitle>,
    val viewingStateAuthority: MediaServerViewingStateAuthority,
    val startPositionSeconds: Double,
    val initialTrackSelection: MediaServerTrackSelectionPreference,
    val sessionReporter: MediaServerPlaybackSessionReporter
) {
    fun updatingMetadata(overview: String?): MediaServerPlaybackLaunchRequest = copy(overview = overview)
}

class MediaServerPlaybackSessionReporter(
    private val client: MediaServerClientProtocol,
    private val server: MediaServerAuthenticatedServer,
    private val itemId: String,
    private val mediaSourceId: String,
    private val playSessionId: String,
    private val externalSubtitleStreamIndexBySourceId: Map<String, Int> = emptyMap(),
    private val serverIndexByPlaybackIndex: Map<Int, Int> = emptyMap(),
    private val durationTicks: Long? = null,
    private val onUnauthorized: (suspend () -> Unit)? = null,
    private val onAcceptedReport: (suspend (MediaServerAcceptedPlaybackReport) -> Unit)? = null
) {
    val serverKind: MediaServerKind get() = server.kind

    private sealed interface Event {
        data object Started : Event
        data class Progress(val reason: MediaServerPlaybackReport.ProgressEvent) : Event
        data object Stopped : Event
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var pendingJob: Job? = null

    fun playbackStarted(report: MediaServerSessionReportInput) {
        enqueue(Event.Started, report)
    }

    fun playbackProgressed(report: MediaServerSessionReportInput, reason: MediaServerPlaybackProgressReason) {
        val mapped = when (reason) {
            MediaServerPlaybackProgressReason.TIME_UPDATE -> MediaServerPlaybackReport.ProgressEvent.TIME_UPDATE
            MediaServerPlaybackProgressReason.PAUSE -> MediaServerPlaybackReport.ProgressEvent.PAUSE
            MediaServerPlaybackProgressReason.UNPAUSE -> MediaServerPlaybackReport.ProgressEvent.UNPAUSE
            MediaServerPlaybackProgressReason.AUDIO_TRACK_CHANGE -> MediaServerPlaybackReport.ProgressEvent.AUDIO_TRACK_CHANGE
            MediaServerPlaybackProgressReason.SUBTITLE_TRACK_CHANGE -> MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE
        }
        enqueue(Event.Progress(mapped), report)
    }

    fun playbackStopped(report: MediaServerSessionReportInput) {
        enqueue(Event.Stopped, report)
    }

    suspend fun waitForPendingReports() {
        val job = synchronized(lock) { pendingJob }
        job?.join()
    }

    private fun enqueue(event: Event, report: MediaServerSessionReportInput) {
        val progressEvent = (event as? Event.Progress)?.reason
        val audioIdx = report.selectedAudioTrackId?.toIntOrNull()?.let { serverIndexByPlaybackIndex[it] ?: it }
        val embyReport = MediaServerPlaybackReport(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            playSessionId = playSessionId,
            positionTicks = ticksFromSeconds(report.positionSeconds),
            durationTicks = durationTicks,
            audioStreamIndex = audioIdx,
            subtitleStreamIndex = subtitleStreamIndex(report.selectedSubtitleTrackId),
            isPaused = report.isPaused,
            progressEvent = progressEvent
        )
        synchronized(lock) {
            val preceding = pendingJob
            pendingJob = scope.launch {
                preceding?.join()
                try {
                    when (event) {
                        Event.Started -> client.sendPlayingStarted(embyReport, server)
                        is Event.Progress -> client.sendProgress(embyReport, server)
                        Event.Stopped -> client.sendStopped(embyReport, server)
                    }
                    val acceptedEvent = when (event) {
                        Event.Started -> MediaServerAcceptedPlaybackReport.Event.STARTED
                        is Event.Progress -> MediaServerAcceptedPlaybackReport.Event.PROGRESS
                        Event.Stopped -> MediaServerAcceptedPlaybackReport.Event.STOPPED
                    }
                    onAcceptedReport?.invoke(
                        MediaServerAcceptedPlaybackReport(
                            event = acceptedEvent,
                            serverId = server.id,
                            userId = server.userId,
                            itemId = itemId,
                            mediaSourceId = mediaSourceId,
                            playSessionId = playSessionId,
                            positionTicks = embyReport.positionTicks
                        )
                    )
                } catch (err: MediaServerError.HttpStatus) {
                    if (err.statusCode == 401) {
                        onUnauthorized?.invoke()
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun subtitleStreamIndex(trackId: String?): Int? {
        if (trackId == null) return -1
        trackId.toIntOrNull()?.let { return serverIndexByPlaybackIndex[it] ?: it }
        if (trackId.startsWith("ffmpeg.subtitle.")) {
            val parsed = trackId.substringAfterLast('.').toIntOrNull()
            if (parsed != null) return serverIndexByPlaybackIndex[parsed] ?: parsed
        }
        for ((sourceId, idx) in externalSubtitleStreamIndexBySourceId) {
            if (trackId == sourceId || trackId.contains(".$sourceId.")) {
                return idx
            }
        }
        return null
    }

    companion object {
        fun ticksFromSeconds(seconds: Double): Long {
            if (!seconds.isFinite() || seconds <= 0.0) return 0L
            val ticks = seconds * 10_000_000.0
            return if (ticks >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else ticks.roundToLong()
        }
    }
}

class MediaServerPlaybackBridge(
    private val client: MediaServerClientProtocol,
    server: MediaServerAuthenticatedServer? = null,
    onUnauthorized: (suspend () -> Unit)? = null,
    onAcceptedReport: (suspend (MediaServerAcceptedPlaybackReport) -> Unit)? = null,
    onPreparedPlayback: (suspend (MediaServerPreparedPlaybackEvidence) -> Unit)? = null
) {
    private data class QueuedEpisode(
        val id: String,
        val episode: MediaServerEpisode
    )

    private val mutex = Mutex()
    private var server: MediaServerAuthenticatedServer? = server
    private var onUnauthorized: (suspend () -> Unit)? = onUnauthorized
    private var onAcceptedReport: (suspend (MediaServerAcceptedPlaybackReport) -> Unit)? = onAcceptedReport
    private var onPreparedPlayback: (suspend (MediaServerPreparedPlaybackEvidence) -> Unit)? = onPreparedPlayback
    private var queue: List<QueuedEpisode> = emptyList()
    private var currentQueueId: String? = null

    suspend fun configure(
        server: MediaServerAuthenticatedServer?,
        onUnauthorized: (suspend () -> Unit)? = null,
        onAcceptedReport: (suspend (MediaServerAcceptedPlaybackReport) -> Unit)? = null,
        onPreparedPlayback: (suspend (MediaServerPreparedPlaybackEvidence) -> Unit)? = null
    ) = mutex.withLock {
        if (this.server != server) {
            queue = emptyList()
            currentQueueId = null
        }
        this.server = server
        this.onUnauthorized = onUnauthorized
        this.onAcceptedReport = onAcceptedReport
        this.onPreparedPlayback = onPreparedPlayback
    }

    suspend fun queueSnapshot(): MediaServerPlaybackQueueSnapshot = mutex.withLock {
        MediaServerPlaybackQueueSnapshot(
            entries = queue.map { q ->
                MediaServerPlaybackQueueEntry(
                    id = q.id,
                    displayName = q.episode.metadata.name,
                    episodeNumber = q.episode.episodeNumber,
                    isCurrent = q.id == currentQueueId
                )
            }
        )
    }

    suspend fun request(selection: MediaServerPlaybackSelection): MediaServerPlaybackLaunchRequest {
        val req = makeRequest(
            item = selection.item,
            mediaSourceId = selection.mediaSourceId,
            startAction = selection.startAction,
            collectionOrigin = if (selection.seasonEpisodes == null) {
                MediaServerCollectionOrigin.STANDALONE
            } else {
                MediaServerCollectionOrigin.MEDIA_SERVER
            }
        )
        mutex.withLock {
            if (selection.seasonEpisodes != null) {
                installQueueLocked(selection.seasonEpisodes, selection.item.metadata.id)
            } else {
                queue = emptyList()
                currentQueueId = null
            }
        }
        return req
    }

    suspend fun nextRequest(): MediaServerPlaybackLaunchRequest? {
        val next = mutex.withLock {
            val currentId = currentQueueId ?: return@withLock null
            val idx = queue.indexOfFirst { it.id == currentId }
            if (idx < 0 || idx + 1 >= queue.size) return@withLock null
            queue[idx + 1]
        } ?: return null
        return requestQueued(next)
    }

    suspend fun requestForQueueId(queueId: String): MediaServerPlaybackLaunchRequest? {
        val queued = mutex.withLock {
            queue.firstOrNull { it.id == queueId }
        } ?: return null
        return requestQueued(queued)
    }

    private suspend fun requestQueued(queued: QueuedEpisode): MediaServerPlaybackLaunchRequest? {
        val unauthorizedHandler = mutex.withLock { onUnauthorized }
        return try {
            val req = makeRequest(
                item = MediaServerLibraryItem.Episode(queued.episode),
                mediaSourceId = null,
                startAction = MediaServerPlaybackStartAction.RESUME,
                collectionOrigin = MediaServerCollectionOrigin.MEDIA_SERVER
            )
            mutex.withLock {
                currentQueueId = queued.id
            }
            req
        } catch (err: MediaServerError.HttpStatus) {
            if (err.statusCode == 401) unauthorizedHandler?.invoke()
            null
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun makeRequest(
        item: MediaServerLibraryItem,
        mediaSourceId: String?,
        startAction: MediaServerPlaybackStartAction,
        collectionOrigin: MediaServerCollectionOrigin
    ): MediaServerPlaybackLaunchRequest {
        val (activeServer, unauthorizedHandler, acceptedHandler, preparedHandler) = mutex.withLock {
            Quad(server, onUnauthorized, onAcceptedReport, onPreparedPlayback)
        }
        val srv = activeServer ?: throw MediaServerError.NotAuthenticated
        val freshItem = client.item(item.metadata.id, srv)
        val playback = client.playbackInfo(freshItem, srv)
        val source = if (mediaSourceId != null) {
            playback.mediaSources.firstOrNull { it.id == mediaSourceId }
                ?: throw MediaServerError.MediaSourceUnavailable(freshItem.metadata.id, mediaSourceId)
        } else {
            playback.mediaSources.firstOrNull()
                ?: throw MediaServerError.DirectPlayUnavailable(freshItem.metadata.id)
        }

        val subtitles = mutableListOf<MediaServerResolvedExternalSubtitle>()
        for (stream in source.mediaStreams) {
            if (stream.kind != MediaServerMediaStreamKind.SUBTITLE || !stream.isExternal) continue
            val sourceId = externalSubtitleSourceId(stream.index)
            val remoteUrl = try {
                client.externalSubtitleUrl(stream, srv)
            } catch (_: MediaServerError.ExternalSubtitleUnavailable) {
                continue
            }
            val subHandleId = UUID.randomUUID().toString()
            subtitles.add(
                MediaServerResolvedExternalSubtitle(
                    id = sourceId,
                    url = "http://127.0.0.1:1/stream/$subHandleId",
                    displayName = stream.displayTitle ?: stream.language ?: "Subtitle ${stream.index}",
                    remoteUrl = remoteUrl,
                    handleId = subHandleId
                )
            )
        }

        val externalIndexes = source.mediaStreams
            .filter { it.kind == MediaServerMediaStreamKind.SUBTITLE && it.isExternal }
            .associate { externalSubtitleSourceId(it.index) to it.index }

        val serverIndexByPlaybackIndex = buildMap<Int, Int> {
            source.mediaStreams.forEach { stream ->
                stream.resolvedPlaybackIndex?.let { put(it, stream.index) }
            }
        }

        val reporter = MediaServerPlaybackSessionReporter(
            client = client,
            server = srv,
            itemId = freshItem.metadata.id,
            mediaSourceId = source.id,
            playSessionId = playback.id,
            externalSubtitleStreamIndexBySourceId = externalIndexes,
            serverIndexByPlaybackIndex = serverIndexByPlaybackIndex,
            durationTicks = freshItem.metadata.runTimeTicks,
            onUnauthorized = unauthorizedHandler,
            onAcceptedReport = acceptedHandler
        )

        val freshServerProgressTicks = freshItem.metadata.userData?.playbackPositionTicks
        val appliedStartTicks = when (startAction) {
            MediaServerPlaybackStartAction.RESUME -> freshServerProgressTicks ?: 0L
            MediaServerPlaybackStartAction.FROM_BEGINNING -> 0L
        }
        val startPosition = appliedStartTicks.toDouble() / 10_000_000.0
        val byteSource = MediaServerByteSource(
            streamUrl = source.directPlayUrl,
            accessToken = srv.accessToken,
            kind = srv.kind,
            contentLength = source.sizeInBytes ?: freshItem.metadata.sizeInBytes
        )
        val handleId = UUID.randomUUID().toString()

        preparedHandler?.invoke(
            MediaServerPreparedPlaybackEvidence(
                serverId = srv.id,
                userId = srv.userId,
                itemId = freshItem.metadata.id,
                mediaSourceId = source.id,
                playSessionId = playback.id,
                requestedAction = startAction,
                freshServerProgressTicks = freshServerProgressTicks,
                appliedStartTicks = appliedStartTicks
            )
        )

        val trackScopeKey = when (freshItem) {
            is MediaServerLibraryItem.Episode ->
                "mediaServer:${srv.kind.rawValue}:${srv.id}:${freshItem.episode.seriesId}"
            else -> source.versionedIdentity?.mediaIdentity?.storageKey?.let { "item:$it" }
        }

        val audioTrackId = source.defaultStreamIndexes.audio?.let { idx ->
            val mapped = source.mediaStreams.firstOrNull { it.index == idx }?.resolvedPlaybackIndex ?: idx
            mapped.toString()
        }

        return MediaServerPlaybackLaunchRequest(
            url = "http://127.0.0.1:1/stream/$handleId",
            directPlayUrl = source.directPlayUrl,
            byteStreamHandleId = handleId,
            byteSource = byteSource,
            displayName = freshItem.metadata.name,
            fileSizeInBytes = source.sizeInBytes ?: freshItem.metadata.sizeInBytes,
            overview = freshItem.metadata.overview,
            collectionOrigin = collectionOrigin,
            versionedIdentity = source.versionedIdentity,
            trackPreferenceScopeKey = trackScopeKey,
            externalSubtitleSources = subtitles,
            viewingStateAuthority = MediaServerViewingStateAuthority.MEDIA_SERVER,
            startPositionSeconds = startPosition,
            initialTrackSelection = MediaServerTrackSelectionPreference(
                audioTrackId = audioTrackId,
                subtitleTrack = subtitleSelection(source)
            ),
            sessionReporter = reporter
        )
    }

    private fun installQueueLocked(episodes: List<MediaServerEpisode>, currentItemId: String) {
        val currentEpisode = episodes.firstOrNull { it.metadata.id == currentItemId }
            ?: throw MediaServerError.ChildrenUnavailable(currentItemId)
        val seasonId = currentEpisode.seasonId ?: throw MediaServerError.ChildrenUnavailable(currentItemId)
        if (!episodes.all { it.seasonId == seasonId }) {
            throw MediaServerError.ChildrenUnavailable(currentItemId)
        }
        queue = episodes.map { QueuedEpisode(id = UUID.randomUUID().toString(), episode = it) }
        currentQueueId = queue.firstOrNull { it.episode.metadata.id == currentItemId }?.id
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        fun externalSubtitleSourceId(streamIndex: Int): String = "emby.subtitle.$streamIndex"

        fun subtitleSelection(source: MediaServerMediaSource): MediaServerSubtitleTrackPreference {
            val index = source.defaultStreamIndexes.subtitle
            if (index == null || index < 0) return MediaServerSubtitleTrackPreference.Off
            if (source.mediaStreams.any { it.index == index && it.isExternal }) {
                return MediaServerSubtitleTrackPreference.ExternalSource(externalSubtitleSourceId(index))
            }
            val fileIndex = source.mediaStreams.firstOrNull { it.index == index }?.resolvedPlaybackIndex ?: index
            return MediaServerSubtitleTrackPreference.EmbeddedTrack("ffmpeg.subtitle.$fileIndex")
        }
    }
}
