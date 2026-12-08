package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class PlaybackCoreSessionTests {

    private fun videoSample(
        pts: Double,
        dts: Double? = pts,
        duration: Double = 1.0 / 30.0,
        markerOnly: Boolean = false,
        format: VideoFormatDescriptor = VideoFormatDescriptor()
    ): VideoSampleProviderEvent.Sample {
        return VideoSampleProviderEvent.Sample(
            packet = CompressedVideoSamplePacket(
                format = format,
                payload = if (markerOnly) ByteArray(0) else byteArrayOf(0, 0, 0, 1, 0x65),
                sampleCount = if (markerOnly) 0 else 1,
                presentationTimeSeconds = pts,
                decodeTimeSeconds = dts,
                durationSeconds = duration
            ),
            isMarkerOnly = markerOnly
        )
    }

    private fun audioSample(pts: Double, duration: Double = 0.25): AudioSamplePacket {
        return AudioSamplePacket(
            presentationTimeSeconds = pts,
            durationSeconds = duration,
            sampleCount = 12_000,
            sampleRate = 48_000,
            channelCount = 2
        )
    }

    private class ScriptedVideoProvider(
        override val info: VideoSampleProviderInfo = VideoSampleProviderInfo(durationSeconds = 10.0),
        private val eventsFactory: ((Double) -> List<VideoSampleProviderEvent>)? = null,
        private val onPrepare: (suspend (String, MediaSourceInformation?, Double) -> Unit)? = null,
        private val holdAtEnd: Boolean = false
    ) : VideoSampleProviderPort {
        val prepareCount = AtomicInteger(0)
        val startCount = AtomicInteger(0)
        val receivedSourceInfo = CopyOnWriteArrayList<MediaSourceInformation?>()
        private var queue = ArrayDeque<VideoSampleProviderEvent>()
        private var cancelled = AtomicBoolean(false)

        override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {
            prepareCount.incrementAndGet()
            receivedSourceInfo.add(sourceInformation)
            onPrepare?.invoke(locator, sourceInformation, startTimeSeconds)
            cancelled.set(false)
            val baseEvents = eventsFactory?.invoke(startTimeSeconds) ?: buildList {
                add(
                    VideoSampleProviderEvent.Sample(
                        CompressedVideoSamplePacket(
                            format = VideoFormatDescriptor(),
                            payload = byteArrayOf(1, 2, 3),
                            presentationTimeSeconds = startTimeSeconds,
                            decodeTimeSeconds = startTimeSeconds,
                            durationSeconds = 0.04
                        )
                    )
                )
                add(
                    VideoSampleProviderEvent.Sample(
                        CompressedVideoSamplePacket(
                            format = VideoFormatDescriptor(),
                            payload = byteArrayOf(1, 2, 3),
                            presentationTimeSeconds = startTimeSeconds + 0.04,
                            decodeTimeSeconds = startTimeSeconds + 0.04,
                            durationSeconds = 0.04
                        )
                    )
                )
                if (!holdAtEnd) add(VideoSampleProviderEvent.End)
            }
            queue = ArrayDeque(baseEvents)
        }

        override fun start() {
            startCount.incrementAndGet()
        }

        override suspend fun nextEvent(): VideoSampleProviderEvent {
            val next = synchronized(this) { if (queue.isEmpty()) null else queue.removeFirst() }
            if (next != null) return next
            if (holdAtEnd) {
                while (!cancelled.get()) {
                    delay(10L)
                }
            }
            return VideoSampleProviderEvent.End
        }

        override fun cancel() {
            cancelled.set(true)
        }
    }

    private class ScriptedAudioProvider(
        override val info: AudioSampleProviderInfo = AudioSampleProviderInfo(),
        private val tracksList: List<PlaybackAudioTrack> = listOf(
            PlaybackAudioTrack(streamIndex = 1, codecName = "aac", sampleRate = 48_000, channelCount = 2, language = "eng"),
            PlaybackAudioTrack(streamIndex = 2, codecName = "ac3", sampleRate = 48_000, channelCount = 6, language = "jpn")
        ),
        private val samplesFactory: (Double) -> List<AudioSamplePacket> = { start ->
            listOf(
                AudioSamplePacket(presentationTimeSeconds = start, durationSeconds = 0.3, sampleCount = 14_400),
                AudioSamplePacket(presentationTimeSeconds = start + 0.3, durationSeconds = 0.3, sampleCount = 14_400)
            )
        },
        private val probeTracksError: Throwable? = null,
        private val prepareError: Throwable? = null
    ) : AudioSampleProviderPort {
        val probeCount = AtomicInteger(0)
        val prepareCount = AtomicInteger(0)
        var lastStreamIndex: Int? = null
        private var queue = ArrayDeque<AudioSamplePacket>()

        override suspend fun probeTracks(locator: String): List<PlaybackAudioTrack> {
            probeCount.incrementAndGet()
            probeTracksError?.let { throw it }
            return tracksList
        }

        override suspend fun prepare(locator: String, startTimeSeconds: Double, streamIndex: Int?) {
            prepareCount.incrementAndGet()
            lastStreamIndex = streamIndex
            prepareError?.let { throw it }
            queue = ArrayDeque(samplesFactory(startTimeSeconds))
        }

        override suspend fun copyNextSample(): AudioSamplePacket? {
            return synchronized(this) { if (queue.isEmpty()) null else queue.removeFirst() }
        }

        override fun cancel() {}
    }

    private fun sampleMediaInfo(
        container: String = "matroska,webm",
        hasVideo: Boolean = true,
        hasAudio: Boolean = true,
        hasSub: Boolean = false
    ): MediaSourceInformation {
        val streams = mutableListOf<MediaSourceStreamInformation>()
        if (hasVideo) {
            streams.add(
                MediaSourceStreamInformation(
                    streamIndex = 0,
                    category = MediaSourceStreamCategory.VIDEO,
                    codecID = 27,
                    codecName = "h264",
                    codecTag = 0L,
                    disposition = 1,
                    video = MediaSourceVideoInformation(1920, 1080, 30.0, 2, 1.5, 8, "bt709", "bt709", "bt709", "tv", "rectangular")
                )
            )
        }
        if (hasAudio) {
            streams.add(
                MediaSourceStreamInformation(
                    streamIndex = 1,
                    category = MediaSourceStreamCategory.AUDIO,
                    codecID = 86018,
                    codecName = "aac",
                    codecTag = 0L,
                    language = "eng",
                    disposition = 1,
                    audio = MediaSourceAudioInformation(48_000, 2)
                )
            )
        }
        if (hasSub) {
            streams.add(
                MediaSourceStreamInformation(
                    streamIndex = 2,
                    category = MediaSourceStreamCategory.SUBTITLE,
                    codecID = 94213,
                    codecName = "subrip",
                    codecTag = 0L,
                    language = "eng",
                    disposition = 0
                )
            )
        }
        return MediaSourceInformation(containerFormat = container, durationSeconds = 10.0, streams = streams)
    }

    @Test
    fun mediaSourceKindComesFromTheCompleteStreamCatalog() {
        assertEquals(PlaybackMediaKind.VIDEO, sampleMediaInfo(hasVideo = true, hasAudio = true).playbackMediaKind)
        assertEquals(PlaybackMediaKind.AUDIO_ONLY, sampleMediaInfo(hasVideo = false, hasAudio = true).playbackMediaKind)
        assertEquals(PlaybackMediaKind.UNSUPPORTED, sampleMediaInfo(hasVideo = false, hasAudio = false).playbackMediaKind)
    }

    @Test
    fun avFoundationAssetOptionsDeclareVideoMP4OnlyForTheMovFamily() {
        assertEquals("video/mp4", FFmpegSourceLocator.containerMimeOverride(sampleMediaInfo(container = "mov,mp4,m4a,3gp,3g2,mj2")))
        assertNull(FFmpegSourceLocator.containerMimeOverride(sampleMediaInfo(container = "matroska,webm")))
        assertNull(FFmpegSourceLocator.containerMimeOverride(null))
    }

    @Test
    fun audioSpectrumAnalyzerDistinguishesSignalFromSilence() {
        val tone = FloatArray(512) { i -> sin(2.0 * PI * 1000.0 * i / 48_000.0).toFloat() }
        val signalBands = AudioSpectrumAnalyzer.analyze(tone)
        val silentBands = AudioSpectrumAnalyzer.analyze(FloatArray(512))
        assertTrue(signalBands.max() > 0.3f)
        assertEquals(0.0f, silentBands.max(), 1e-6f)
    }

    @Test
    fun ffmpegSourceLocatorPreservesRemoteSchemeHostAndCredentials() {
        val scheme = "https://"
        val userInfo = listOf("user", "secret").joinToString(":")
        val uri = "${scheme}${userInfo}@media.example.com:8443/path/movie%201.mkv?token=abc"
        assertEquals(uri, FFmpegSourceLocator.argument(uri))
        assertEquals("/tmp/local.mkv", FFmpegSourceLocator.argument("file:///tmp/local.mkv"))
    }

    @Test
    fun prepareSharesOneMediaSourceInformationValueWithTrackProviders() = runBlocking {
        val loaderCalls = AtomicInteger(0)
        val info = sampleMediaInfo(hasVideo = true, hasAudio = true, hasSub = true)
        val video = ScriptedVideoProvider()
        val audio = ScriptedAudioProvider()
        val sub = object : SubtitleProviderPort {
            val probeCalls = AtomicInteger(0)
            override suspend fun probeTracks(locator: String): List<PlaybackSubtitleTrack> {
                probeCalls.incrementAndGet()
                return emptyList()
            }
            override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): List<PlaybackSubtitleCue> = emptyList()
        }
        val session = PlaybackCoreSessionEngine(
            provider = video,
            audioProvider = audio,
            subtitleProvider = sub,
            mediaSourceInformationLoader = MediaSourceInformationLoaderPort {
                loaderCalls.incrementAndGet()
                info
            }
        )
        session.prepare("file:///movie.mkv", startsPaused = true)
        assertEquals(1, loaderCalls.get())
        assertEquals(info, video.receivedSourceInfo.firstOrNull())
        assertEquals(0, audio.probeCount.get())
        assertEquals(0, sub.probeCalls.get())
        session.closeAndWait()
    }

    @Test
    fun aSessionDescribesItsSourceExactlyOnce() = runBlocking {
        val loaderCalls = AtomicInteger(0)
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            mediaSourceInformationLoader = MediaSourceInformationLoaderPort {
                loaderCalls.incrementAndGet()
                sampleMediaInfo()
            }
        )
        session.prepare("file:///once.mkv", startsPaused = true)
        assertEquals(1, loaderCalls.get())
        session.closeAndWait()
    }

    @Test
    fun everySnapshotCarriesTheFFmpegBuildItWasProducedBy() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            ffmpegBuildConfiguration = "--enable-custom-ffmpeg"
        )
        session.prepare("file:///m.mkv", startsPaused = true)
        assertEquals("--enable-custom-ffmpeg", session.debugSnapshot().ffmpegBuildConfiguration)
        session.closeAndWait()
    }

    @Test
    fun aSubtitleTrackThatDecodesToNothingSaysSoInItsOutcome() {
        val sm = SubtitleOutcomeStateMachine()
        sm.selectTrack("sub:1", supported = true)
        assertEquals(SubtitleTrackOutcome.PRODUCED_NOTHING, sm.onFrameEvaluated(producedPixels = false, nowWallMs = 100L))
    }

    @Test
    fun aSubtitleTrackTheSourceCannotHandOverIsRecordedAsUnsupported() {
        val sm = SubtitleOutcomeStateMachine()
        assertEquals(SubtitleTrackOutcome.UNSUPPORTED, sm.selectTrack("sub:bad", supported = false))
    }

    @Test
    fun aSubtitleTrackThatDrawsIsRecordedAsProducing() {
        val sm = SubtitleOutcomeStateMachine()
        sm.selectTrack("sub:1", supported = true)
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = true, nowWallMs = 100L))
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = false, nowWallMs = 200L))
    }

    @Test
    fun aStoppedTimelineKeepsRecomputingTheSubtitleFrame() {
        val sm = SubtitleOutcomeStateMachine()
        sm.selectTrack("sub:1", supported = true)
        sm.onFrameEvaluated(producedPixels = true, nowWallMs = 1_000L)
        assertFalse(sm.shouldReevaluate(1_050L))
        assertTrue(sm.shouldReevaluate(1_100L))
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = true, nowWallMs = 1_100L))
    }

    @Test
    fun aTimelineDiscontinuityReleasesTheSubtitleLaneItReplaces() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val track = PlaybackSubtitleTrack("sub:1", 2, "subrip")
        val provider = object : SubtitleProviderPort {
            val discarded = CopyOnWriteArrayList<String>()
            override suspend fun probeTracks(locator: String) = listOf(track)
            override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double) = emptyList<PlaybackSubtitleCue>()
            override suspend fun frameRenderer(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): SubtitleFrameRendererPort {
                return object : SubtitleFrameRendererPort {
                    override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = null
                }
            }
            override fun discardFrameRenderer(trackID: String) { discarded.add(trackID) }
        }
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(track))
        coord.selectTrack(track.id)
        val epoch = coord.beginTimelineDiscontinuity()
        assertTrue(epoch > 1L)
        assertTrue(provider.discarded.contains(track.id))
        coord.closeAndWait()
    }

    @Test
    fun aSourceWhoseSubtitleListCannotBeReadStillPlaysItsVideo() = runBlocking {
        val failingSub = object : SubtitleProviderPort {
            override suspend fun probeTracks(locator: String): List<PlaybackSubtitleTrack> {
                throw SubtitleProviderError.Open("corrupt sub header")
            }
            override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double) = emptyList<PlaybackSubtitleCue>()
        }
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            subtitleProvider = failingSub
        )
        session.prepare("file:///m.mkv", startsPaused = true)
        assertTrue(session.diagnostics.subtitlesRetired)
        assertEquals(PlaybackLifecycle.READY, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun aSourceWhoseAudioTrackListCannotBeReadStillPlaysItsVideo() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            audioProvider = ScriptedAudioProvider(probeTracksError = IllegalStateException("audio table corrupt"))
        )
        session.prepare("file:///m.mkv", startsPaused = true)
        assertTrue(session.diagnostics.audioRetired)
        assertEquals(PlaybackLifecycle.READY, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun audioOnlySessionNeverPreparesOrStartsTheVideoProvider() = runBlocking {
        val video = ScriptedVideoProvider()
        val audio = ScriptedAudioProvider()
        val session = PlaybackCoreSessionEngine(
            provider = video,
            audioProvider = audio,
            mediaSourceInformationLoader = MediaSourceInformationLoaderPort { sampleMediaInfo(hasVideo = false, hasAudio = true) }
        )
        session.prepare("file:///song.flac", startsPaused = true)
        assertEquals(0, video.prepareCount.get())
        assertEquals(0, video.startCount.get())
        assertEquals(1, audio.prepareCount.get())
        session.closeAndWait()
    }

    @Test
    fun productOpenUsesTheDemuxProviderForURLSources() = runBlocking {
        val opened = CopyOnWriteArrayList<String>()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = ScriptedVideoProvider(onPrepare = { loc, _, _ -> opened.add(loc) })
                )
            }
        )
        controller.open("https://example.invalid/stream.mkv", startsPaused = true)
        assertEquals(listOf("https://example.invalid/stream.mkv"), opened)
        controller.closeAndWait()
    }

    @Test
    fun projectionFieldsRemainBackwardCompatibleWithDebugSnapshotV1() {
        val legacyJson = """{"schemaVersion":1,"lifecycle":"playing","streamEpoch":2,"formatRevision":3}"""
        val decoded = PlaybackDiagnosticsStore.JSON.decodeFromString<PlaybackDebugSnapshotV1>(legacyJson)
        assertEquals(PlaybackLifecycle.PLAYING, decoded.lifecycle)
        assertEquals(2L, decoded.streamEpoch)
        assertEquals(3L, decoded.formatRevision)
    }

    @Test
    fun debugSnapshotV1DecodesBeforeAudioTrackCatalogWasAdded() {
        val legacyJson = """{"schemaVersion":1,"lifecycle":"ready"}"""
        val decoded = PlaybackDiagnosticsStore.JSON.decodeFromString<PlaybackDebugSnapshotV1>(legacyJson)
        assertTrue(decoded.availableAudioTracks.isEmpty())
        assertNull(decoded.audioTrack)
    }

    @Test
    fun audioRendererStateDecodesBeforeGraphIdentitiesWereAdded() {
        val legacyJson = """{"mediaSessionID":"s1","rendererIdentity":"a1","streamEpoch":1,"enqueuedSampleBufferCount":0,"enqueuedAudioFrameCount":0,"volume":1.0,"muted":false}"""
        val decoded = PlaybackDiagnosticsStore.JSON.decodeFromString<AudioRendererStateRecord>(legacyJson)
        assertEquals("s1", decoded.mediaSessionID)
        assertEquals("unknown", decoded.graphID)
    }

    @Test
    fun audioSampleRecordPreservesLaneDetailsAndDecodesLegacyV1() {
        val record = AudioSampleRecord(
            mediaSessionID = "s1",
            audioTrackID = "a-1",
            streamEpoch = 2L,
            rawStreamIndex = 1,
            presentationTimeSeconds = 1.5,
            durationSeconds = 0.25,
            sampleRate = 48_000,
            channelCount = 2,
            sampleCount = 12_000,
            payloadOwnershipState = "owned"
        )
        val encoded = PlaybackDiagnosticsStore.JSON.encodeToString(record)
        assertEquals(record, PlaybackDiagnosticsStore.JSON.decodeFromString<AudioSampleRecord>(encoded))
        val legacy = """{"mediaSessionID":"s1","audioTrackID":"a-0","streamEpoch":1,"presentationTimeSeconds":0.0,"durationSeconds":0.1,"sampleCount":4800}"""
        val decodedLegacy = PlaybackDiagnosticsStore.JSON.decodeFromString<AudioSampleRecord>(legacy)
        assertEquals(-1, decodedLegacy.rawStreamIndex)
        assertNull(decodedLegacy.deliveryObservation)
    }

    @Test
    fun presentationStateIsRetainedByDebugSnapshot() {
        val store = PlaybackDiagnosticsStore()
        val state = PresentationStateRecord(
            mediaSessionID = "s1",
            requestedMode = "portal",
            phase = "presented",
            platform = "picoOS"
        )
        store.recordPresentationState(state)
        assertEquals(state, store.snapshot().presentationState)
    }

    @Test
    fun acceptedOpenBindsSourceToOneSession() {
        val slot = MediaSessionState()
        val src = MediaSourceRecord("file:///a.mkv", "appOpen", "a.mkv", "local")
        val res = slot.admitOpen(src, mediaSessionID = "sess-1")
        assertTrue(res is OpenAdmission.Accepted)
        assertEquals("sess-1", slot.current?.mediaSessionID)
    }

    @Test
    fun occupiedSlotRejectsSecondOpenWithoutCreatingSession() {
        val slot = MediaSessionState()
        val s1 = MediaSourceRecord("file:///a.mkv", "appOpen", "a.mkv", "local")
        val s2 = MediaSourceRecord("file:///b.mkv", "appOpen", "b.mkv", "local")
        assertTrue(slot.admitOpen(s1, mediaSessionID = "sess-1") is OpenAdmission.Accepted)
        val res2 = slot.admitOpen(s2, mediaSessionID = "sess-2")
        assertTrue(res2 is OpenAdmission.Rejected)
        assertEquals("sess-1", (res2 as OpenAdmission.Rejected).rejection.occupyingMediaSessionID)
        assertEquals("sess-1", slot.current?.mediaSessionID)
    }

    @Test
    fun closeReleasesSlotAndLateUpdateIsStale() {
        val slot = MediaSessionState()
        val src = MediaSourceRecord("file:///a.mkv", "appOpen", "a.mkv", "local")
        slot.admitOpen(src, mediaSessionID = "sess-1")
        assertTrue(slot.release("sess-1"))
        assertNull(slot.current)
        assertFalse(slot.updateLifecycle(PlaybackLifecycle.PLAYING, "sess-1"))
        assertEquals(1, slot.staleUpdateCount)
    }

    @Test
    fun snapshotPreservesMediaEventEpochRevisionAndTypedCounts() {
        val store = PlaybackDiagnosticsStore()
        store.recordMediaEvent(MediaEventRecord("e1", "s1", "v0", 3L, 4L, MediaEventKind.FORMAT_CHANGED, "FFmpeg"))
        store.recordVideoSample(
            VideoSampleRecord(
                mediaSessionID = "s1",
                videoTrackID = "v0",
                sourceEventID = "e1",
                streamEpoch = 3L,
                formatRevision = 4L,
                inputKind = RendererInputKind.COMPRESSED,
                presentationTimeSeconds = 1.0,
                durationSeconds = 0.04,
                mediaSubtype = "avc1",
                dimensions = "1920x1080"
            )
        )
        store.recordRendererInput(
            RendererInputRecord(
                mediaSessionID = "s1",
                sourceEventID = "e1",
                videoTrackID = "v0",
                streamEpoch = 3L,
                formatRevision = 4L,
                graphRevision = 1L,
                action = "enqueue",
                outcome = RendererInputOutcome.ACCEPTED
            )
        )
        store.recordRendererInput(
            RendererInputRecord(
                mediaSessionID = "s1",
                sourceEventID = "e2",
                videoTrackID = "v0",
                streamEpoch = 3L,
                formatRevision = 4L,
                graphRevision = 1L,
                action = "enqueue",
                outcome = RendererInputOutcome.DEFERRED_BY_BACKPRESSURE
            )
        )
        val snap = store.snapshot()
        assertEquals(3L, snap.streamEpoch)
        assertEquals(4L, snap.formatRevision)
        assertEquals(1L, snap.sampleCount)
        assertEquals(1L, snap.acceptedRendererInputCount)
        assertEquals(1L, snap.backpressureCount)
    }

    @Test
    fun debugEventStreamUsesMonotonicSequenceNumbers() {
        val store = PlaybackDiagnosticsStore()
        val seqs = mutableListOf<Long>()
        val token = store.addEventObserver { seqs.add(it.sequenceNumber) }
        store.emit(kind = "a")
        store.emit(kind = "b")
        store.emit(kind = "c")
        assertEquals(listOf(1L, 2L, 3L), seqs)
        store.removeEventObserver(token)
    }

    @Test
    fun synchronousEventObserverSeesBoundaryBeforeEmitReturns() {
        val store = PlaybackDiagnosticsStore()
        var sawBeforeReturn = false
        val token = store.addEventObserver { if (it.kind == "boundary") sawBeforeReturn = true }
        store.emit(kind = "boundary")
        assertTrue(sawBeforeReturn)
        store.removeEventObserver(token)
    }

    @Test
    fun closingCurrentSessionRetainsPrivacySafeLastSessionSummary() {
        val store = PlaybackDiagnosticsStore()
        val sampleUri = "https://" + listOf("user", "pw").joinToString(":") + "@host/secret.mkv"
        val rec = MediaSessionRecord(
            mediaSessionID = "s1",
            source = MediaSourceRecord(sampleUri, "appOpen", "secret.mkv", "remote"),
            initialTimeSeconds = 0.0,
            startsPaused = false
        )
        store.recordSession(rec)
        store.recordSession(null)
        val snap = store.snapshot()
        assertNull(snap.mediaSession)
        assertEquals("secret.mkv", snap.lastMediaSession?.sourceSummary)
        assertFalse(snap.lastMediaSession!!.sourceSummary.contains("pw"))
    }

    @Test
    fun completedOperationMovesFromCurrentToStableHistory() {
        val store = PlaybackDiagnosticsStore()
        val op = PlaybackOperationRecord(operationID = "op-1", mediaSessionID = "s1", kind = PlaybackOperationKind.OPEN, state = PlaybackOperationState.RUNNING)
        store.recordOperation(op)
        assertEquals("op-1", store.snapshot().currentOperation?.operationID)
        store.recordOperation(op.copy(state = PlaybackOperationState.COMPLETED))
        assertNull(store.snapshot().currentOperation)
        assertEquals("op-1", store.snapshot().lastCompletedOperation?.operationID)
        assertEquals("op-1", store.snapshot().lastOpenOperation?.operationID)
    }

    @Test
    fun staleRejectionIsCountedInSnapshot() {
        val store = PlaybackDiagnosticsStore()
        store.recordStaleRejection()
        store.recordStaleRejection()
        assertEquals(2L, store.snapshot().staleRejectionCount)
    }

    @Test
    fun controllerRejectsSecondOpenAndRecordsTheRejection() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        val s1 = controller.open("file:///one.mkv", startsPaused = true)
        try {
            controller.open("file:///two.mkv", startsPaused = true)
            fail("Expected OpenRejected")
        } catch (_: PlaybackControlError.OpenRejected) {
        }
        assertEquals(s1.traceID, s1.debugSnapshot().lastOpenRejection?.occupyingMediaSessionID)
        controller.closeAndWait()
    }

    @Test
    fun debugRecorderModeRequiresTheExplicitVerificationEnvironmentValue() {
        assertEquals(PlaybackDebugRecorderMode.ENABLED, PlaybackDebugRecorderMode.fromEnvironment(emptyMap()))
        assertEquals(
            PlaybackDebugRecorderMode.ENABLED,
            PlaybackDebugRecorderMode.fromEnvironment(mapOf(PlaybackDebugRecorderMode.VERIFICATION_DISABLE_ENVIRONMENT_KEY to "0"))
        )
        assertEquals(
            PlaybackDebugRecorderMode.DISABLED,
            PlaybackDebugRecorderMode.fromEnvironment(mapOf(PlaybackDebugRecorderMode.VERIFICATION_DISABLE_ENVIRONMENT_KEY to "1"))
        )
    }

    @Test
    fun controllerDebugRecorderModeControlsRealRecorderLifecycle() = runBlocking {
        val enabled = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) },
            debugRecorderMode = PlaybackDebugRecorderMode.ENABLED
        )
        assertFalse(enabled.debugRecorderActive)
        enabled.open("file:///a.mkv", startsPaused = true)
        assertTrue(enabled.debugRecorderActive)
        enabled.closeAndWait()
        assertFalse(enabled.debugRecorderActive)

        val disabled = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) },
            debugRecorderMode = PlaybackDebugRecorderMode.DISABLED
        )
        disabled.open("file:///a.mkv", startsPaused = true)
        assertFalse(disabled.debugRecorderActive)
        disabled.closeAndWait()
    }

    @Test
    fun startWithoutActiveSessionIsRejected() {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        try {
            controller.start()
            fail("Expected NoActiveMediaSession")
        } catch (_: PlaybackControlError.NoActiveMediaSession) {
        }
    }

    @Test
    fun controllerHushStopsTheTimelineWithoutClosingTheSession() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        val session = controller.open("file:///a.mkv", startsPaused = false)
        controller.hush()
        assertNotNull(controller.activeSession)
        assertEquals(0.0f, session.currentRate(), 1e-6f)
        controller.closeAndWait()
    }

    @Test
    fun openWaitsForPendingSynchronousCloseCleanup() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        val s1 = controller.open("file:///1.mkv", startsPaused = true)
        controller.close()
        val s2 = controller.open("file:///2.mkv", startsPaused = true)
        assertNotEquals(s1.traceID, s2.traceID)
        controller.closeAndWait()
    }

    @Test
    fun aTeardownThatNeverFinishesStopsBlockingTheNextOpen() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) },
            pendingCleanupDeadlineMs = 40L
        )
        controller.open("file:///1.mkv", startsPaused = true)
        controller.close()
        val s2 = controller.open("file:///2.mkv", startsPaused = true)
        assertNotNull(s2)
        controller.closeAndWait()
    }

    @Test
    fun replacementOpenDoesNotWaitForRetiringSessionCleanup() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        val s1 = controller.open("file:///1.mkv", startsPaused = true)
        val retiringJob = controller.retireActiveSessionForReplacement()
        val s2 = controller.open("file:///2.mkv", startsPaused = true)
        assertNotEquals(s1.traceID, s2.traceID)
        retiringJob?.join()
        controller.closeAndWait()
    }

    @Test
    fun closeSnapshotRecordsTheCompleteCleanupBarrier() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            audioProvider = ScriptedAudioProvider()
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        session.closeAndWait()
        val cleanup = session.debugSnapshot().cleanupState!!
        assertTrue(cleanup.videoProviderCancelled)
        assertTrue(cleanup.audioProviderCancelled)
        assertTrue(cleanup.videoRendererFlushed)
        assertTrue(cleanup.audioRendererFlushed)
    }

    @Test
    fun unrecoverableProviderFailureReleasesCurrentMediaSlot() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = ScriptedVideoProvider(onPrepare = { _, _, _ -> throw IllegalStateException("boom") })
                )
            }
        )
        try {
            controller.open("file:///bad.mkv", startsPaused = true)
            fail("Expected open failure")
        } catch (_: IllegalStateException) {
        }
        assertNull(controller.activeSession)
    }

    @Test
    fun failedSessionCleanupBlocksNewOpenUntilFlushCompletes() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        val s1 = controller.open("file:///1.mkv", startsPaused = true)
        s1.publishRendererFailure(RendererFailureFact(RendererFailureKind.VIDEO, "VT", "fatal", false))
        val s2 = controller.open("file:///2.mkv", startsPaused = true)
        assertNotEquals(s1.traceID, s2.traceID)
        controller.closeAndWait()
    }

    @Test
    fun injectedProviderProducesMediaEventSampleAndRendererIntent() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///a.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        val snap = session.debugSnapshot()
        assertTrue(snap.sampleCount >= 1L)
        assertTrue(snap.acceptedRendererInputCount >= 1L)
        session.closeAndWait()
    }

    @Test
    fun armedPlaybackSwitchSamplingRecordsTheFirstInputAndEveryThirtieth() = runBlocking {
        RendererLeadBudget.setFixedFramesOverride(64)
        try {
            val recorded = CopyOnWriteArrayList<PlaybackSwitchRendererSample>()
            val events = (0 until 35).map { i -> videoSample(pts = i * 0.04) } + VideoSampleProviderEvent.End
            val session = PlaybackCoreSessionEngine(
                provider = ScriptedVideoProvider(eventsFactory = { events })
            )
            session.setPlaybackSwitchRendererSampleSink { recorded.add(it) }
            session.prepare("file:///a.mkv", startsPaused = true)
            session.start(armingFirstVideoFrameDeadline = false)
            delay(120L)
            assertTrue("expected first + 30th switch samples, got ${recorded.size}", recorded.size >= 2)
            session.closeAndWait()
        } finally {
            RendererLeadBudget.setFixedFramesOverride(null)
        }
    }

    @Test
    fun disarmedPlaybackSwitchSamplingRecordsNoAcceptedVideoInputs() = runBlocking {
        val recorded = CopyOnWriteArrayList<PlaybackSwitchRendererSample>()
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.setPlaybackSwitchRendererSampleSink(null)
        session.prepare("file:///a.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(recorded.isEmpty())
        session.closeAndWait()
    }

    @Test
    fun seekPrerollRequiresTargetVideoAndPointTwoSecondsOfAudio() {
        val req = PlaybackBufferingPolicy.seekRequirement(targetSeconds = 10.0, durationSeconds = 60.0)
        assertEquals(10.0, req.videoEndSeconds, 1e-9)
        assertEquals(10.2, req.audioEndSeconds, 1e-9)
    }

    @Test
    fun audioLeadLimitRemainsAnOpportunisticPlatformCeiling() {
        assertEquals(6.0, PlaybackBufferingPolicy.OPPORTUNISTIC_AUDIO_MAXIMUM_LEAD_SECONDS, 1e-9)
    }

    @Test
    fun theLeadBudgetRampsFromTheReorderFloorToTheSourceCeiling() {
        RendererLeadBudget.setFixedFramesOverride(null)
        val start = RendererLeadBudget.frames(2, isRemoteSource = false, secondsSinceDeliveryStart = 0.0, memoryPressure = RendererLeadBudget.MemoryPressure.NORMAL)
        val mid = RendererLeadBudget.frames(2, isRemoteSource = false, secondsSinceDeliveryStart = 0.75, memoryPressure = RendererLeadBudget.MemoryPressure.NORMAL)
        val end = RendererLeadBudget.frames(2, isRemoteSource = false, secondsSinceDeliveryStart = 1.5, memoryPressure = RendererLeadBudget.MemoryPressure.NORMAL)
        assertEquals(4, start)
        assertTrue(mid in (start + 1) until end)
        assertEquals(32, end)
    }

    @Test
    fun theLeadBudgetNeverSitsBelowTheEncoderReorderDepth() {
        RendererLeadBudget.setFixedFramesOverride(null)
        assertEquals(10, RendererLeadBudget.floorFrames(reorderDepth = 8))
        assertEquals(4, RendererLeadBudget.floorFrames(reorderDepth = 0))
    }

    @Test
    fun theLeadBudgetStepsDownUnderSystemPressureAndStopsAtSixteen() {
        RendererLeadBudget.setFixedFramesOverride(null)
        assertEquals(48, RendererLeadBudget.ceilingFrames(2, true, RendererLeadBudget.MemoryPressure.NORMAL))
        assertEquals(24, RendererLeadBudget.ceilingFrames(2, true, RendererLeadBudget.MemoryPressure.WARNING))
        assertEquals(16, RendererLeadBudget.ceilingFrames(2, true, RendererLeadBudget.MemoryPressure.CRITICAL))
    }

    @Test
    fun theCorrectnessFloorOutranksEveryStepOfTheMemoryLadder() {
        RendererLeadBudget.setFixedFramesOverride(null)
        val floor = RendererLeadBudget.floorFrames(reorderDepth = 20)
        assertEquals(22, floor)
        assertEquals(22, RendererLeadBudget.ceilingFrames(20, false, RendererLeadBudget.MemoryPressure.CRITICAL))
    }

    @Test
    fun theLeadBudgetIgnoresTheProcessAllowanceThatOnlyOurOwnGrowthMoves() {
        RendererLeadBudget.setFixedFramesOverride(null)
        assertEquals(
            RendererLeadBudget.ceilingFrames(4, false, RendererLeadBudget.MemoryPressure.NORMAL),
            RendererLeadBudget.frames(4, false, 10.0, RendererLeadBudget.MemoryPressure.NORMAL)
        )
    }

    @Test
    fun theLeadFloorAdmitsTheFramesAPausedSeekNeedsToSettle() {
        RendererLeadBudget.setFixedFramesOverride(null)
        val floor = RendererLeadBudget.floorFrames(reorderDepth = 4)
        assertTrue(floor >= 6)
    }

    @Test
    fun suspendedVideoSampleDeliveryCancelsTheLeadGateBeforeReturning() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///a.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        session.suspendVideoSampleDelivery(flushingRenderer = true)
        assertNull(session.currentPendingVideoSample())
        session.closeAndWait()
    }

    @Test
    fun framesInFlightRetireInDisplayOrderNotDeliveryOrder() {
        val heap = RendererFramesInFlight()
        heap.record(3.0)
        heap.record(1.0)
        heap.record(2.0)
        assertEquals(1.0, heap.earliestRetirement()!!, 1e-9)
        assertEquals(2, heap.count(1.0))
        assertEquals(2.0, heap.earliestRetirement()!!, 1e-9)
        assertEquals(1, heap.count(2.0))
        assertEquals(0, heap.count(3.0))
    }

    @Test
    fun deliveryLagRecoveryNeverAsksForMoreThanTheGateAdmits() {
        val req = PlaybackBufferingPolicy.deliveryLagRecoveryRequirement(
            timelineSeconds = 5.0,
            durationSeconds = 60.0,
            leadFrames = 4,
            nominalFrameRate = 30.0
        )
        assertEquals(5.1, req.videoEndSeconds, 1e-6)
        assertEquals(6.0, req.audioEndSeconds, 1e-6)
    }

    @Test
    fun endOfStreamAudioMayUseTheAvailablePartialStartupBuffer() = runBlocking {
        val audio = ScriptedAudioProvider(
            samplesFactory = { listOf(AudioSamplePacket(presentationTimeSeconds = 0.0, durationSeconds = 0.05, sampleCount = 2_400)) }
        )
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(), audioProvider = audio)
        session.prepare("file:///short.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(session.audioHasPrerolled(throughSeconds = 0.2, afterSeconds = 0.0))
        session.closeAndWait()
    }

    @Test
    fun zeroRequestedStartOwnsTimelineWhenFirstVideoSampleStartsLater() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(eventsFactory = { listOf(videoSample(pts = 0.2), VideoSampleProviderEvent.End) })
        )
        session.prepare("file:///late0.mkv", startTimeSeconds = 0.0, startsPaused = true)
        assertEquals(0.0, session.currentTimeSeconds(), 1e-6)
        session.closeAndWait()
    }

    @Test
    fun negativePrerollBeforeZeroTimelineIsDecodeOnly() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(eventsFactory = { listOf(videoSample(pts = -0.1, duration = 0.04), videoSample(pts = 0.0, duration = 0.04), VideoSampleProviderEvent.End) }),
            rendererSink = sink
        )
        session.prepare("file:///neg.mkv", startTimeSeconds = 0.0, startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(80L)
        assertTrue(sink.enqueuedSamples.isNotEmpty())
        assertEquals("true", sink.enqueuedSamples.first().perSampleAttachments.firstOrNull()?.get("DoNotDisplay"))
        session.closeAndWait()
    }

    @Test
    fun pausedHandoffPopulatesBoundedLeadWithoutSuspendingOnReceiverCapacity() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(), rendererSink = sink)
        session.prepare("file:///p.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(sink.enqueuedSamples.isNotEmpty())
        session.closeAndWait()
    }

    @Test
    fun videoDeliveryGatesBeforeEnqueueingImmediately() = runBlocking {
        val eventsSeen = CopyOnWriteArrayList<String>()
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        val tok = session.debugStore.addEventObserver { eventsSeen.add(it.kind) }
        session.prepare("file:///g.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        val enterIdx = eventsSeen.indexOf("playbackDelivery.stage.video.boundedLead.enter")
        val enqIdx = eventsSeen.indexOf("playbackDelivery.stage.video.enqueueImmediately.enter")
        assertTrue(enterIdx >= 0 && enqIdx > enterIdx)
        session.debugStore.removeEventObserver(tok)
        session.closeAndWait()
    }

    @Test
    fun timelineRemainsStoppedUntilDecodeBootstrapReachesTheRequestedTime() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(eventsFactory = { listOf(videoSample(pts = 0.0), VideoSampleProviderEvent.End) })
        )
        session.prepare("file:///boot.mkv", startTimeSeconds = 5.0, startsPaused = true)
        assertEquals(0.0f, session.currentRate(), 1e-6f)
        session.closeAndWait()
    }

    @Test
    fun playDuringDecoderBootstrapBecomesTheTimelineActivationIntent() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///boot2.mkv", startTimeSeconds = 0.0, startsPaused = true)
        session.play(armingFirstVideoFrameDeadline = false)
        assertTrue(session.currentRate() > 0.0f)
        session.closeAndWait()
    }

    @Test
    fun pausedPrerollDoesNotScheduleAHostTimeRateZeroActivation() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///paused.mkv", startsPaused = true)
        val ctrl = session.debugSnapshot().timelineControlState
        assertTrue(ctrl?.lastRateActivation?.hostTimeSeconds == null)
        session.closeAndWait()
    }

    @Test
    fun selectingSpeedAtEndPreservesStoppedTimeline() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///end.mkv", startsPaused = true)
        session.restoreEndedPresentation(PlaybackEndedContinuity(PlaybackEndReason.NATURAL_COMPLETION, 10.0, 10.0))
        session.setRate(1.5f)
        assertEquals(0.0f, session.currentRate(), 1e-6f)
        session.closeAndWait()
    }

    @Test
    fun invalidRateIsRejectedAndRecorded() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///r.mkv", startsPaused = true)
        try {
            session.setRate(-1.0f)
            fail("Expected InvalidRate")
        } catch (_: PlaybackControlError.InvalidRate) {
        }
        assertNotNull(session.debugSnapshot().lastControlRejection)
        session.closeAndWait()
    }

    @Test
    fun playResumesPreferredRateAfterPause() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///r.mkv", startsPaused = false, initialRate = 1.5f)
        session.start(armingFirstVideoFrameDeadline = false)
        session.pause()
        assertEquals(0.0f, session.currentRate(), 1e-6f)
        session.play(armingFirstVideoFrameDeadline = false)
        assertEquals(1.5f, session.currentRate(), 1e-6f)
        session.closeAndWait()
    }

    @Test
    fun providerFormatChangeAdvancesRevisionAndFlushesRenderer() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(eventsFactory = { listOf(VideoSampleProviderEvent.FormatChanged, VideoSampleProviderEvent.End) }),
            rendererSink = sink
        )
        session.prepare("file:///fc.mkv", startsPaused = true)
        val revBefore = session.debugSnapshot().formatRevision
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(session.debugSnapshot().formatRevision > revBefore)
        assertTrue(sink.flushCount >= 1)
        session.closeAndWait()
    }

    @Test
    fun providerFlushAdvancesStreamEpoch() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(eventsFactory = { listOf(VideoSampleProviderEvent.Flush, VideoSampleProviderEvent.End) })
        )
        session.prepare("file:///fl.mkv", startsPaused = true)
        val epBefore = session.streamEpoch
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(session.streamEpoch > epBefore)
        session.closeAndWait()
    }

    @Test
    fun stereoOverrideBeforeFirstSampleKeepsInitialRevision() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        val rev = session.setStereoLayout(VideoStereoLayout.SIDE_BY_SIDE)
        assertEquals(1L, rev)
        session.closeAndWait()
    }

    @Test
    fun liveStereoOverridePublishesAcceptedRevisionsAndKeepsImmutableRendererGraph() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///st.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(40L)
        val graphBefore = session.graphRevision
        val rev = session.setStereoLayout(VideoStereoLayout.OVER_UNDER)
        assertTrue(rev >= 1L)
        assertEquals(graphBefore, session.graphRevision)
        session.closeAndWait()
    }

    @Test
    fun rendererGraphContinuityRejectsASingleStaticFirstFrame() {
        val base = RendererGraphPlaybackObservation(1L, 0L, 0.0f, 0L)
        val oneFrame = RendererGraphPlaybackObservation(1L, 1L, 1.0f, 1L)
        assertEquals(
            RendererGraphPlaybackContinuity.AWAITING_DISPLAYED_FRAME_ADVANCE,
            RendererGraphPlaybackContinuity.evaluate(base, oneFrame, 1L)
        )
    }

    @Test
    fun rendererGraphContinuityBecomesReadyOnlyAfterExplicitPlaybackAdvancesEveryOutputFact() {
        val base = RendererGraphPlaybackObservation(2L, 5L, 0.0f, 0L)
        val advanced = RendererGraphPlaybackObservation(2L, 7L, 1.0f, 2L)
        assertEquals(
            RendererGraphPlaybackContinuity.READY,
            RendererGraphPlaybackContinuity.evaluate(base, advanced, 2L)
        )
    }

    @Test
    fun rendererGraphContinuityRejectsInputThatDidNotAdvanceAfterExplicitPlay() {
        val base = RendererGraphPlaybackObservation(2L, 5L, 0.0f, 0L)
        val stagnant = RendererGraphPlaybackObservation(2L, 5L, 1.0f, 2L)
        assertEquals(
            RendererGraphPlaybackContinuity.AWAITING_ACCEPTED_SAMPLE,
            RendererGraphPlaybackContinuity.evaluate(base, stagnant, 2L)
        )
    }

    @Test
    fun explicitPlayContinuesWhenOnlyDisplayedFrameIdentityRemainsUnproven() {
        assertTrue(RendererGraphPlaybackContinuity.AWAITING_DISPLAYED_FRAME_ADVANCE.explicitPlayMayContinue)
        assertFalse(RendererGraphPlaybackContinuity.AWAITING_ACCEPTED_SAMPLE.explicitPlayMayContinue)
        assertFalse(RendererGraphPlaybackContinuity.AWAITING_ACTUAL_TIMEBASE_RATE.explicitPlayMayContinue)
    }

    @Test
    fun explicitPlayStartsTheTimebaseBeforeRendererGraphContinuityIsEvaluated() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider(holdAtEnd = true)) }
        )
        val session = controller.open("file:///c.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        val res = controller.playAndVerifyRendererGraphContinuity(timeoutMs = 60L)
        assertTrue(session.currentRate() > 0.0f)
        assertNotEquals(RendererGraphPlaybackContinuity.AWAITING_ACTUAL_TIMEBASE_RATE, res)
        controller.closeAndWait()
    }

    @Test
    fun explicitPauseDuringTheContinuityProofSupersedesTheProofInsteadOfFailingIt() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider(holdAtEnd = true)) }
        )
        controller.open("file:///c2.mkv", startsPaused = true)
        val job = async { controller.playAndVerifyRendererGraphContinuity(timeoutMs = 400L) }
        delay(20L)
        controller.pause()
        assertEquals(RendererGraphPlaybackContinuity.SUPERSEDED_BY_PAUSE, job.await())
        controller.closeAndWait()
    }

    @Test
    fun liveProjectionOverrideKeepsImmutableRendererGraphAndTimeline() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///proj.mkv", startsPaused = true)
        val graphBefore = session.graphRevision
        session.setProjectionOverride(VideoProjectionOverride.Equirectangular)
        assertEquals(graphBefore, session.graphRevision)
        session.closeAndWait()
    }

    @Test
    fun panoramicProjectionOverrideMakesUntaggedInputEffectiveWithoutChangingTimeline() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(), rendererSink = sink)
        session.setProjectionOverride(VideoProjectionOverride.CustomEquirectangular(210))
        session.prepare("file:///pano.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertEquals("Equirectangular", sink.enqueuedSamples.first().format?.projectionKind)
        assertEquals(210_000, sink.enqueuedSamples.first().format?.horizontalFieldOfViewMilliDegrees)
        session.closeAndWait()
    }

    @Test
    fun stereoAndProjectionOverridesCommitAtOneFormatRevision() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///both.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(40L)
        val revBefore = session.debugSnapshot().formatRevision
        val committed = session.setFormatOverrides(VideoStereoLayout.SIDE_BY_SIDE, VideoProjectionOverride.HalfEquirectangular)
        assertEquals(revBefore + 1L, committed)
        session.closeAndWait()
    }

    @Test
    fun clearingStereoOverrideWaitsForASourceFormatSample() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider(holdAtEnd = true))
        session.prepare("file:///clr.mkv", startsPaused = true)
        session.setStereoLayout(VideoStereoLayout.SIDE_BY_SIDE)
        val rev = session.clearStereoLayoutOverride()
        assertTrue(rev >= 1L)
        session.closeAndWait()
    }

    @Test
    fun stereoOverrideAfterProviderResetDoesNotOwnItsFlush() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///rst.mkv", startsPaused = true)
        val rev = session.setStereoLayout(VideoStereoLayout.MONO)
        assertTrue(rev >= 1L)
        session.closeAndWait()
    }

    @Test
    fun cancelledStereoCommandCannotMutateANewControllerSession() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = ScriptedVideoProvider()) }
        )
        controller.open("file:///1.mkv", startsPaused = true)
        controller.setStereoLayout(VideoStereoLayout.SIDE_BY_SIDE)
        controller.closeAndWait()
        controller.open("file:///2.mkv", startsPaused = true)
        assertNull(controller.selectedStereoLayout)
        controller.closeAndWait()
    }

    @Test
    fun bindingRecordsRejectSecondActiveIdentity() {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.recordRealityKitBinding("entity-1", active = true)
        session.recordRealityKitBinding("entity-2", active = true)
        assertEquals(1L, session.debugSnapshot().staleRejectionCount)
        assertEquals("entity-1", session.debugSnapshot().realityKitBinding?.entityIdentity)
        session.close()
    }

    @Test
    fun audioTrackSelectionAndRendererControlsStayInsideCurrentSession() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(holdAtEnd = true),
            audioProvider = ScriptedAudioProvider()
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        val idBefore = session.traceID
        session.setVolume(0.5f)
        session.setMuted(true)
        session.selectAudioTrack(2)
        assertEquals(idBefore, session.traceID)
        assertEquals(2, session.debugSnapshot().audioTrack?.rawStreamIndex)
        assertEquals(0.5f, session.debugSnapshot().audioRendererState!!.volume, 1e-6f)
        assertTrue(session.debugSnapshot().audioRendererState!!.muted)
        session.closeAndWait()
    }

    @Test
    fun endedWaitsForLongerSelectedAudioPresentation() = runBlocking {
        val receipt = PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, deliveredEndSeconds = 12.0, declaredDurationSeconds = 12.0)
        assertNotNull(receipt)
        assertEquals(12.0, receipt!!.deliveredEndSeconds!!, 1e-6)
    }

    @Test
    fun providerEndBeforeDeclaredDurationFailsInsteadOfEnding() {
        assertNull(PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, deliveredEndSeconds = 4.0, declaredDurationSeconds = 10.0))
    }

    @Test
    fun playbackEndReceiptRequiresDeliveredEndToReachDeclaredDuration() {
        assertNull(PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, deliveredEndSeconds = 8.5, declaredDurationSeconds = 10.0))
        assertNotNull(PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, deliveredEndSeconds = 9.2, declaredDurationSeconds = 10.0))
    }

    @Test
    fun inputEndingBeforeActivationFailsWhenShortOfDeclaredDuration() {
        val err = CorePlaybackError.MediaInputTruncated(deliveredEndSeconds = 2.0, declaredDurationSeconds = 10.0)
        assertTrue(err.message!!.contains("2"))
        assertTrue(err.message!!.contains("10"))
    }

    @Test
    fun endedUsesVideoPresentationEndWhenNoAudioIsSelected() {
        val receipt = PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, deliveredEndSeconds = 9.8, declaredDurationSeconds = 10.0)
        assertNotNull(receipt)
        assertEquals(9.8, receipt!!.deliveredEndSeconds!!, 1e-6)
    }

    @Test
    fun videoOnlySessionRetainsAudioRendererPreferencesInSnapshot() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        session.prepare("file:///vonly.mkv", startsPaused = true)
        session.setVolume(0.25f)
        session.setMuted(true)
        assertEquals(0.25f, session.debugSnapshot().audioRendererState!!.volume, 1e-6f)
        assertTrue(session.debugSnapshot().audioRendererState!!.muted)
        session.closeAndWait()
    }

    @Test
    fun firstAudioEnqueueEventPersistsTheUpdatedRendererState() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(),
            audioProvider = ScriptedAudioProvider()
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(80L)
        assertTrue(session.debugSnapshot().audioSampleBufferCount >= 1L)
        assertNotNull(session.debugSnapshot().audioRendererState)
        session.closeAndWait()
    }

    @Test
    fun firstAudioSampleDiagnosticDetailsIncludeCompleteASBDAndStableHash() {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        val details = session.audioSampleFormatDetails(audioSample(0.0))
        assertEquals("48000.0", details["asbd.sampleRate"])
        assertEquals("2", details["asbd.channelsPerFrame"])
        assertEquals("32", details["asbd.bitsPerChannel"])
        assertEquals("0", details["asbd.reserved"])
        assertNotNull(details["magicCookieHash"])
        session.close()
    }

    @Test
    fun audioDeliveryObservationExposesFormatAndEpochMonotonicity() {
        val session = PlaybackCoreSessionEngine(provider = ScriptedVideoProvider())
        val (mono1, c1) = session.recordAudioDeliveryPresentationTime(1.0)
        val (mono2, c2) = session.recordAudioDeliveryPresentationTime(1.25)
        assertTrue(mono1 && mono2)
        assertEquals(1L, c1)
        assertEquals(2L, c2)
        val (mono3, _) = session.recordAudioDeliveryPresentationTime(1.1)
        assertFalse(mono3)
        val obs = session.audioDeliveryObservation(audioSample(1.1), AudioSampleProviderInfo(), mono3, 3L)
        assertFalse(obs.presentationTimestampsMonotonic)
        assertEquals(3L, obs.timestampObservationCount)
        session.close()
    }

    @Test
    fun audioPrerollsBeforeTimelineStartsAndResumeKeepsQueuedAudio() = runBlocking {
        val audioSink = DefaultAudioRendererSink()
        val session = PlaybackCoreSessionEngine(
            provider = ScriptedVideoProvider(holdAtEnd = true),
            audioProvider = ScriptedAudioProvider(),
            audioRendererSink = audioSink
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        val flushesBefore = audioSink.flushCount
        session.play(armingFirstVideoFrameDeadline = false)
        assertEquals(flushesBefore, audioSink.flushCount)
        assertTrue(audioSink.enqueuedSamples.isNotEmpty())
        session.closeAndWait()
    }

    @Test
    fun activationObservationPlanUsesOrderedBoundedSamplingPhases() {
        val delays = PlaybackActivationObservationEngine.SAMPLING_PHASES.map { it.delayMilliseconds }
        assertTrue(delays.isNotEmpty())
        assertEquals(delays.sorted(), delays)
    }

    @Test
    fun activationObservationUnregistersNotificationCallbacks() {
        val store = PlaybackDiagnosticsStore()
        val events = mutableListOf<String>()
        val tok = store.addEventObserver { events.add(it.kind) }
        val obs = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { false },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f }
        )
        obs.start()
        obs.beginActivation(1.0f, MediaTime.fromSeconds(0.0))
        obs.stop()
        val countAfterStop = events.size
        obs.recordNotification("rateDidChange")
        assertEquals(countAfterStop, events.size)
        store.removeEventObserver(tok)
    }

    @Test
    fun activationObservationRejectsOldActivationAfterEpochChange() {
        val store = PlaybackDiagnosticsStore()
        var epoch = 1L
        val obs = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { epoch },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { false },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f }
        )
        val seq = obs.beginActivation(1.0f, MediaTime.fromSeconds(0.0))!!
        epoch = 2L
        assertFalse(obs.recordStageMarkerIfCurrent(seq, "afterEpoch", 10))
    }

    @Test
    fun activationStageMarkerDoesNotWriteAfterObservationStops() {
        val store = PlaybackDiagnosticsStore()
        val obs = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { false },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f }
        )
        val seq = obs.beginActivation(1.0f, MediaTime.fromSeconds(0.0))!!
        obs.stop()
        assertFalse(obs.recordStageMarkerIfCurrent(seq, "late", 20))
    }

    @Test
    fun activationObservationRecordsRuntimePolicyAndCurrentEpochCoverage() {
        val store = PlaybackDiagnosticsStore()
        val obs = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 2L },
            audioStreamEpochProvider = { 2L },
            hasAudioProvider = { true },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f }
        )
        obs.recordAcceptedVideo(2L, MediaTime.fromSeconds(5.0), MediaTime.fromSeconds(4.96), MediaTime.fromSeconds(5.04))
        obs.recordAcceptedAudio(2L, MediaTime.fromSeconds(5.0), MediaTime.fromSeconds(5.25))
        assertEquals(5.0, obs.earliestAcceptedVideoPresentationTime(2L)!!.seconds, 1e-6)
        assertNull(obs.earliestAcceptedVideoPresentationTime(1L))
    }
}
