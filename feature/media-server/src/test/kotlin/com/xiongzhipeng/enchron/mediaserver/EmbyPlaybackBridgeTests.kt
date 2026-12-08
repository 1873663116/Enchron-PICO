package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class EmbyPlaybackBridgeTests {
    @Test
    fun serverTrackChoicesReachLaunchRequest() = runBlocking {
        for (subtitleIndex in listOf(-1, 3, 7)) {
            val item = EmbyFixture.movie(id = "movie", name = "Movie", resumeTicks = 50_000_000L)
            val source = EmbyFixture.source(
                id = "source",
                streams = listOf(
                    EmbyFixture.stream(index = 3, kind = MediaServerMediaStreamKind.SUBTITLE, external = false),
                    EmbyFixture.stream(index = 7, kind = MediaServerMediaStreamKind.SUBTITLE, external = true, deliveryUrl = "/subtitle/7")
                ),
                defaults = MediaServerDefaultStreamIndexes(video = 0, audio = 2, subtitle = subtitleIndex)
            )
            val bridge = MediaServerPlaybackBridge(
                client = EmbyFixture.client(item, listOf(source)),
                server = EmbyFixture.bridgeServer
            )
            val request = bridge.request(
                MediaServerPlaybackSelection(
                    item = item,
                    mediaSourceId = source.id,
                    startAction = MediaServerPlaybackStartAction.RESUME
                )
            )
            val expectedSubtitle = when (subtitleIndex) {
                -1 -> MediaServerSubtitleTrackPreference.Off
                7 -> MediaServerSubtitleTrackPreference.ExternalSource("emby.subtitle.7")
                else -> MediaServerSubtitleTrackPreference.EmbeddedTrack("ffmpeg.subtitle.3")
            }
            assertEquals(
                MediaServerTrackSelectionPreference(audioTrackId = "2", subtitleTrack = expectedSubtitle),
                request.initialTrackSelection
            )
            assertEquals(request.initialTrackSelection, request.updatingMetadata(null).initialTrackSelection)
        }
    }

    @Test
    fun declaredCodecDoesNotGatePlayback() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", name = "Movie")
        val source = EmbyFixture.source(
            id = "source",
            streams = listOf(EmbyFixture.stream(index = 0, kind = MediaServerMediaStreamKind.VIDEO, external = false, codec = "vc1"))
        )
        val bridge = MediaServerPlaybackBridge(
            client = EmbyFixture.client(item, listOf(source)),
            server = EmbyFixture.bridgeServer
        )
        val request = bridge.request(
            MediaServerPlaybackSelection(
                item = item,
                mediaSourceId = source.id,
                startAction = MediaServerPlaybackStartAction.FROM_BEGINNING
            )
        )
        assertEquals("127.0.0.1", request.url.toHttpUrl().host)
        assertTrue(request.byteStreamHandleId.isNotEmpty())
    }

    @Test
    fun requestConstruction() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", name = "Movie", resumeTicks = 50_000_000L)
        val firstSource = EmbyFixture.source(id = "source-1", container = "mp4")
        val selectedSource = EmbyFixture.source(
            id = "source-2",
            streams = listOf(
                EmbyFixture.stream(index = 3, kind = MediaServerMediaStreamKind.SUBTITLE, external = false),
                EmbyFixture.stream(index = 17, kind = MediaServerMediaStreamKind.SUBTITLE, external = true, deliveryUrl = "/subtitle/17")
            )
        )
        val bridge = MediaServerPlaybackBridge(
            client = EmbyFixture.client(item, listOf(firstSource, selectedSource), sessionId = "play-session"),
            server = EmbyFixture.bridgeServer
        )
        val resumed = bridge.request(
            MediaServerPlaybackSelection(item, selectedSource.id, MediaServerPlaybackStartAction.RESUME)
        )
        val restarted = bridge.request(
            MediaServerPlaybackSelection(item, selectedSource.id, MediaServerPlaybackStartAction.FROM_BEGINNING)
        )
        assertEquals(MediaServerViewingStateAuthority.MEDIA_SERVER, resumed.viewingStateAuthority)
        assertEquals(5.0, resumed.startPositionSeconds, 0.0001)
        assertEquals(0.0, restarted.startPositionSeconds, 0.0001)
        assertEquals("http", resumed.url.toHttpUrl().scheme)
        assertEquals("127.0.0.1", resumed.url.toHttpUrl().host)
        assertTrue(resumed.byteStreamHandleId.isNotEmpty())
        assertNotEquals(selectedSource.directPlayUrl, resumed.url)
        assertEquals(selectedSource.versionedIdentity, resumed.versionedIdentity)
        assertEquals(listOf("emby.subtitle.17"), resumed.externalSubtitleSources.map { it.id })
        assertEquals(MediaServerCollectionOrigin.STANDALONE, resumed.collectionOrigin)
        assertEquals(listOf("127.0.0.1"), resumed.externalSubtitleSources.map { it.url.toHttpUrl().host })
        assertTrue(resumed.externalSubtitleSources.all { it.handleId.isNotEmpty() })
    }

    @Test
    fun externalSubtitleWithoutDeliveryURLIsSkipped() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", name = "Movie")
        val source = EmbyFixture.source(
            id = "source",
            streams = listOf(
                EmbyFixture.stream(index = 7, kind = MediaServerMediaStreamKind.SUBTITLE, external = true, deliveryUrl = null),
                EmbyFixture.stream(index = 9, kind = MediaServerMediaStreamKind.SUBTITLE, external = true, deliveryUrl = "/subtitle/9")
            )
        )
        val bridge = MediaServerPlaybackBridge(
            client = EmbyFixture.client(item, listOf(source), sessionId = "play-session"),
            server = EmbyFixture.bridgeServer
        )
        val request = bridge.request(
            MediaServerPlaybackSelection(item, source.id, MediaServerPlaybackStartAction.FROM_BEGINNING)
        )
        assertTrue(request.byteStreamHandleId.isNotEmpty())
        assertEquals(listOf("emby.subtitle.9"), request.externalSubtitleSources.map { it.id })
    }

    @Test
    fun preparedPlaybackEvidence() = runBlocking {
        val item = EmbyFixture.movie(id = "movie", name = "Movie", resumeTicks = 50_000_000L)
        val source = EmbyFixture.source(id = "source")
        val observations = Collections.synchronizedList(mutableListOf<MediaServerPreparedPlaybackEvidence>())
        val bridge = MediaServerPlaybackBridge(client = EmbyFixture.client(item, listOf(source), sessionId = "play-session"))
        bridge.configure(
            server = EmbyFixture.bridgeServer,
            onPreparedPlayback = { observations.add(it) }
        )
        bridge.request(MediaServerPlaybackSelection(item, source.id, MediaServerPlaybackStartAction.RESUME))
        bridge.request(MediaServerPlaybackSelection(item, source.id, MediaServerPlaybackStartAction.FROM_BEGINNING))
        assertEquals(
            listOf(MediaServerPlaybackStartAction.RESUME, MediaServerPlaybackStartAction.FROM_BEGINNING),
            observations.map { it.requestedAction }
        )
        assertEquals(listOf(50_000_000L, 50_000_000L), observations.map { it.freshServerProgressTicks })
        assertEquals(listOf(50_000_000L, 0L), observations.map { it.appliedStartTicks })
        assertEquals(listOf(item.metadata.id, item.metadata.id), observations.map { it.itemId })
        assertEquals(listOf(source.id, source.id), observations.map { it.mediaSourceId })
        assertEquals(listOf("play-session", "play-session"), observations.map { it.playSessionId })
    }

    @Test
    fun orderedReporting() = runBlocking {
        val client = FakeMediaServerClient()
        val accepted = Collections.synchronizedList(mutableListOf<MediaServerAcceptedPlaybackReport>())
        val reporter = MediaServerPlaybackSessionReporter(
            client = client,
            server = EmbyFixture.bridgeServer,
            itemId = "movie",
            mediaSourceId = "source",
            playSessionId = "session",
            externalSubtitleStreamIndexBySourceId = mapOf("emby.subtitle.4" to 4),
            onAcceptedReport = { accepted.add(it) }
        )
        reporter.playbackStarted(MediaServerSessionReportInput(1.25, false, "2", "ffmpeg.subtitle.3"))
        reporter.playbackProgressed(
            MediaServerSessionReportInput(2.0, true, "2", "external.subtitle.emby.subtitle.4.0"),
            MediaServerPlaybackProgressReason.SUBTITLE_TRACK_CHANGE
        )
        reporter.playbackStopped(MediaServerSessionReportInput(3.0, false, null, null))
        reporter.waitForPendingReports()
        val reports = client.reports
        assertEquals(listOf(FakeReportEvent.STARTED, FakeReportEvent.PROGRESS, FakeReportEvent.STOPPED), reports.map { it.event })
        assertEquals(listOf(12_500_000L, 20_000_000L, 30_000_000L), reports.map { it.report.positionTicks })
        assertEquals(2, reports[0].report.audioStreamIndex)
        assertEquals(3, reports[0].report.subtitleStreamIndex)
        assertEquals(4, reports[1].report.subtitleStreamIndex)
        assertTrue(reports[1].report.isPaused)
        assertEquals(MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE, reports[1].report.progressEvent)
        assertEquals(-1, reports[2].report.subtitleStreamIndex)
        assertEquals(
            listOf(
                MediaServerAcceptedPlaybackReport.Event.STARTED,
                MediaServerAcceptedPlaybackReport.Event.PROGRESS,
                MediaServerAcceptedPlaybackReport.Event.STOPPED
            ),
            accepted.map { it.event }
        )
        assertEquals(
            listOf(EmbyFixture.bridgeServer.id, EmbyFixture.bridgeServer.id, EmbyFixture.bridgeServer.id),
            accepted.map { it.serverId }
        )
    }

    @Test
    fun rejectedReportsAreNotEvidence() = runBlocking {
        val client = FakeMediaServerClient(failingReportEvent = FakeReportEvent.PROGRESS)
        val accepted = Collections.synchronizedList(mutableListOf<MediaServerAcceptedPlaybackReport>())
        val reporter = MediaServerPlaybackSessionReporter(
            client = client,
            server = EmbyFixture.bridgeServer,
            itemId = "movie",
            mediaSourceId = "source",
            playSessionId = "session",
            onAcceptedReport = { accepted.add(it) }
        )
        reporter.playbackProgressed(
            MediaServerSessionReportInput(2.0, false, null, null),
            MediaServerPlaybackProgressReason.TIME_UPDATE
        )
        reporter.waitForPendingReports()
        assertTrue(client.reports.isEmpty())
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun acceptedReportSequence() {
        fun report(event: MediaServerAcceptedPlaybackReport.Event, position: Long) = MediaServerAcceptedPlaybackReport(
            event = event,
            serverId = EmbyFixture.bridgeServer.id,
            userId = EmbyFixture.bridgeServer.userId,
            itemId = "movie",
            mediaSourceId = "source",
            playSessionId = "session",
            positionTicks = position
        )
        val evidence = MediaServerPlaybackEvidence(report(MediaServerAcceptedPlaybackReport.Event.STARTED, 10_000_000L))
        evidence.record(report(MediaServerAcceptedPlaybackReport.Event.PROGRESS, 20_000_000L))
        evidence.record(report(MediaServerAcceptedPlaybackReport.Event.STOPPED, 30_000_000L))
        assertEquals(
            listOf(
                MediaServerAcceptedPlaybackReport.Event.STARTED,
                MediaServerAcceptedPlaybackReport.Event.PROGRESS,
                MediaServerAcceptedPlaybackReport.Event.STOPPED
            ),
            evidence.acceptedReports.map { it.event }
        )
        assertEquals(listOf(10_000_000L, 20_000_000L, 30_000_000L), evidence.acceptedReports.map { it.positionTicks })
        assertEquals(30_000_000L, evidence.latestPositionTicks)
        assertEquals(3, evidence.totalAcceptedReportCount)
        assertFalse(evidence.acceptedReportsWereTruncated)
    }

    @Test
    fun seasonQueue() = runBlocking {
        val episodes = (1..3).map {
            EmbyFixture.episode(
                id = "episode-$it",
                name = "Episode $it",
                seasonId = "season",
                seasonNumber = 1,
                episodeNumber = it,
                resumeTicks = it.toLong() * 10_000_000L,
                entityTag = "etag-$it"
            )
        }
        val items = episodes.associate { it.metadata.id to MediaServerLibraryItem.Episode(it) }
        val playback = episodes.mapIndexed { idx, ep ->
            ep.metadata.id to MediaServerPlaybackSession(
                id = "session-${idx + 1}",
                mediaSources = listOf(EmbyFixture.source("source"))
            )
        }.toMap()
        val bridge = MediaServerPlaybackBridge(
            client = FakeMediaServerClient(itemById = items, playbackById = playback),
            server = EmbyFixture.bridgeServer
        )
        val initial = bridge.request(
            MediaServerPlaybackSelection(
                episode = episodes[1],
                mediaSourceId = "source",
                startAction = MediaServerPlaybackStartAction.RESUME,
                seasonEpisodes = episodes
            )
        )
        val initialSnapshot = bridge.queueSnapshot()
        val next = bridge.nextRequest()
        val end = bridge.nextRequest()
        val selected = bridge.requestForQueueId(initialSnapshot.entries[0].id)
        val selectedSnapshot = bridge.queueSnapshot()
        assertEquals(MediaServerCollectionOrigin.MEDIA_SERVER, initial.collectionOrigin)
        assertEquals(3, initialSnapshot.entries.size)
        assertEquals(listOf(false, true, false), initialSnapshot.entries.map { it.isCurrent })
        assertEquals("Episode 3", next?.displayName)
        assertNull(end)
        assertNotNull(selected)
        assertEquals("Episode 1", selected?.displayName)
        assertEquals(listOf(true, false, false), selectedSnapshot.entries.map { it.isCurrent })
    }
}
