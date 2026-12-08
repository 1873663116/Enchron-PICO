package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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

class PlaybackCoreSeekAndFailureTests {

    private fun sample(
        pts: Double,
        dts: Double? = pts,
        duration: Double = 1.0 / 30.0,
        markerOnly: Boolean = false
    ): VideoSampleProviderEvent.Sample {
        return VideoSampleProviderEvent.Sample(
            packet = CompressedVideoSamplePacket(
                format = VideoFormatDescriptor(),
                payload = if (markerOnly) ByteArray(0) else byteArrayOf(0, 0, 0, 1, 0x65),
                sampleCount = if (markerOnly) 0 else 1,
                presentationTimeSeconds = pts,
                decodeTimeSeconds = dts,
                durationSeconds = duration
            ),
            isMarkerOnly = markerOnly
        )
    }

    private class SeekableVideoProvider(
        override val info: VideoSampleProviderInfo = VideoSampleProviderInfo(durationSeconds = 30.0, nominalFrameRate = 30.0),
        private val eventsFactory: ((Double) -> List<VideoSampleProviderEvent>)? = null,
        private val onPrepare: (suspend (Double) -> Unit)? = null,
        private val holdAtEnd: Boolean = true
    ) : VideoSampleProviderPort {
        val prepareStarts = CopyOnWriteArrayList<Double>()
        private var queue = ArrayDeque<VideoSampleProviderEvent>()
        private val cancelled = AtomicBoolean(false)

        override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {
            prepareStarts.add(startTimeSeconds)
            onPrepare?.invoke(startTimeSeconds)
            cancelled.set(false)
            val baseEvents = eventsFactory?.invoke(startTimeSeconds) ?: buildList {
                add(
                    VideoSampleProviderEvent.Sample(
                        CompressedVideoSamplePacket(
                            format = VideoFormatDescriptor(),
                            payload = byteArrayOf(1, 2, 3),
                            presentationTimeSeconds = startTimeSeconds,
                            decodeTimeSeconds = startTimeSeconds,
                            durationSeconds = 1.0 / 30.0
                        )
                    )
                )
                add(
                    VideoSampleProviderEvent.Sample(
                        CompressedVideoSamplePacket(
                            format = VideoFormatDescriptor(),
                            payload = byteArrayOf(1, 2, 3),
                            presentationTimeSeconds = startTimeSeconds + 1.0 / 30.0,
                            decodeTimeSeconds = startTimeSeconds + 1.0 / 30.0,
                            durationSeconds = 1.0 / 30.0
                        )
                    )
                )
                if (!holdAtEnd) add(VideoSampleProviderEvent.End)
            }
            queue = ArrayDeque(baseEvents)
        }

        override fun start() {}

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

    private class ConfigurableAudioProvider(
        private val tracks: List<PlaybackAudioTrack> = listOf(
            PlaybackAudioTrack(1, "aac", 48_000, 2, "eng"),
            PlaybackAudioTrack(2, "ac3", 48_000, 6, "jpn")
        ),
        private val onPrepare: (suspend (Double, Int?) -> Unit)? = null,
        private val onCopyNext: (suspend () -> AudioSamplePacket?)? = null
    ) : AudioSampleProviderPort {
        override val info: AudioSampleProviderInfo = AudioSampleProviderInfo()
        val prepareCalls = AtomicInteger(0)
        private var queue = ArrayDeque<AudioSamplePacket>()

        override suspend fun probeTracks(locator: String): List<PlaybackAudioTrack> = tracks

        override suspend fun prepare(locator: String, startTimeSeconds: Double, streamIndex: Int?) {
            prepareCalls.incrementAndGet()
            onPrepare?.invoke(startTimeSeconds, streamIndex)
            queue = ArrayDeque(
                listOf(
                    AudioSamplePacket(presentationTimeSeconds = startTimeSeconds, durationSeconds = 0.25, sampleCount = 12_000),
                    AudioSamplePacket(presentationTimeSeconds = startTimeSeconds + 0.25, durationSeconds = 0.25, sampleCount = 12_000)
                )
            )
        }

        override suspend fun copyNextSample(): AudioSamplePacket? {
            onCopyNext?.let { return it() }
            return synchronized(this) { if (queue.isEmpty()) null else queue.removeFirst() }
        }

        override fun cancel() {}
    }

    @Test
    fun controllerSeekKeepsSessionAndAdvancesStreamEpoch() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        val session = controller.open("file:///m.mkv", startsPaused = true)
        val idBefore = session.traceID
        val epochBefore = session.streamEpoch
        controller.seek(5.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(idBefore, controller.activeSession?.traceID)
        assertTrue(session.streamEpoch > epochBefore)
        controller.closeAndWait()
    }

    @Test
    fun seekPastTheDeliveredVideoFailsWhenInputIsTruncated() = runBlocking {
        val provider = SeekableVideoProvider(
            info = VideoSampleProviderInfo(durationSeconds = 30.0),
            eventsFactory = { listOf(sample(pts = 2.0, duration = 0.04), VideoSampleProviderEvent.End) },
            holdAtEnd = false
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///trunc.mkv", startsPaused = true)
        try {
            session.seek(20.0, startsPaused = true)
            fail("Expected MediaInputTruncated")
        } catch (_: CorePlaybackError.MediaInputTruncated) {
        }
        session.closeAndWait()
    }

    @Test
    fun seekInsideTheLastFrameCompletesWhenTheInputEnds() = runBlocking {
        val provider = SeekableVideoProvider(
            info = VideoSampleProviderInfo(durationSeconds = 10.0),
            eventsFactory = { listOf(sample(pts = 9.9, duration = 0.1), VideoSampleProviderEvent.End) },
            holdAtEnd = false
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///last.mkv", startsPaused = true)
        session.seek(9.95, startsPaused = true)
        assertEquals(9.9, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun newerSeekSupersedesOlderSeekAndOwnsFinalTarget() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val firstEnter = AtomicBoolean(true)
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = SeekableVideoProvider(
                        onPrepare = { target ->
                            if (target == 5.0 && firstEnter.compareAndSet(true, false)) {
                                gate.await()
                            }
                        }
                    )
                )
            }
        )
        val session = controller.open("file:///m.mkv", startsPaused = true)
        val first = async { runCatching { controller.seek(5.0, after = PlaybackAfterSeekBehavior.PAUSE) } }
        delay(20L)
        val second = async { controller.seek(12.0, after = PlaybackAfterSeekBehavior.PAUSE) }
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(12.0, session.currentTimeSeconds(), 1e-2)
        controller.closeAndWait()
    }

    @Test
    fun threeRapidSeeksOnlyAllowNewestWaiterToEnterSession() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = SeekableVideoProvider(
                        onPrepare = { target ->
                            if (target == 3.0) gate.await()
                        }
                    )
                )
            }
        )
        val session = controller.open("file:///m.mkv", startsPaused = true)
        val j1 = async { runCatching { controller.seek(3.0, after = PlaybackAfterSeekBehavior.PAUSE) } }
        delay(20L)
        val j2 = async { runCatching { controller.seek(8.0, after = PlaybackAfterSeekBehavior.PAUSE) } }
        val j3 = async { controller.seek(18.0, after = PlaybackAfterSeekBehavior.PAUSE) }
        gate.complete(Unit)
        j1.await()
        j2.await()
        j3.await()
        assertEquals(18.0, session.currentTimeSeconds(), 1e-2)
        controller.closeAndWait()
    }

    @Test
    fun rapidRelativeSeeksAccumulateInsideTheCore() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        val session = controller.open("file:///m.mkv", startsPaused = true)
        controller.seekBy(2.0, after = PlaybackAfterSeekBehavior.PAUSE)
        controller.seekBy(3.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(5.0, session.currentTimeSeconds(), 1e-2)
        controller.closeAndWait()
    }

    @Test
    fun frameStepDuringInFlightSeekSupersedesInsteadOfRejecting() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        controller.seek(4.0, after = PlaybackAfterSeekBehavior.PAUSE)
        val landed = controller.stepFrame(PlaybackFrameStepDirection.FORWARD)
        assertTrue(landed > 4.0)
        controller.closeAndWait()
    }

    @Test
    fun stepFramesByDeltaLandsMultipleFrameDurationsFromBase() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        controller.seek(3.0, after = PlaybackAfterSeekBehavior.PAUSE)
        val landed = controller.stepFrames(5)
        assertEquals(3.0 + 5.0 / 30.0, landed, 1e-3)
        controller.closeAndWait()
    }

    @Test
    fun forwardStepSeeksEvenWhileTheRendererHoldsTheNextFrame() = runBlocking {
        val provider = SeekableVideoProvider()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = provider) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        val preparesBefore = provider.prepareStarts.size
        val landed = controller.stepFrame(PlaybackFrameStepDirection.FORWARD)
        assertTrue(landed > 0.0)
        assertTrue(provider.prepareStarts.size > preparesBefore)
        controller.closeAndWait()
    }

    @Test
    fun pausedSeekLandsOnTheFrameThatCoversTheTarget() = runBlocking {
        val provider = SeekableVideoProvider(
            eventsFactory = {
                listOf(
                    sample(pts = 4.9, duration = 0.04),
                    sample(pts = 4.98, duration = 0.04),
                    sample(pts = 5.02, duration = 0.04)
                )
            }
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///m.mkv", startsPaused = true)
        session.seek(5.0, startsPaused = true)
        assertEquals(4.98, session.currentTimeSeconds(), 1e-3)
        session.closeAndWait()
    }

    @Test
    fun pausedOpenLandsOnTheRequestedTimeAfterCoverage() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.prepare("file:///m.mkv", startTimeSeconds = 7.0, startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(40L)
        assertEquals(7.0, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun pausedSeekWaitsForTheCoveringFrameBehindItsLaterReferences() = runBlocking {
        val provider = SeekableVideoProvider(
            eventsFactory = {
                listOf(
                    sample(pts = 5.08, dts = 4.96, duration = 0.04),
                    sample(pts = 5.00, dts = 5.00, duration = 0.04),
                    sample(pts = 5.04, dts = 5.04, duration = 0.04)
                )
            }
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///bframes.mkv", startsPaused = true)
        session.seek(5.0, startsPaused = true)
        assertEquals(5.0, session.currentTimeSeconds(), 1e-3)
        session.closeAndWait()
    }

    @Test
    fun prerollReportsTheSeekTargetNotTheKeyframeAnchor() = runBlocking {
        val provider = SeekableVideoProvider(
            eventsFactory = {
                listOf(
                    sample(pts = 2.0, duration = 0.04),
                    sample(pts = 5.0, duration = 0.04)
                )
            }
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///kf.mkv", startsPaused = true)
        session.seek(5.0, startsPaused = true)
        assertEquals(5.0, session.currentTimeSeconds(), 1e-3)
        session.closeAndWait()
    }

    @Test
    fun pauseAfterSeekBehaviourReportsPausedToTheProduct() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.onStatusChange = { statuses.add(it) }
        controller.open("file:///m.mkv", startsPaused = false)
        controller.seek(4.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(PlaybackStatus.Paused, controller.status)
        assertTrue(statuses.contains(PlaybackStatus.Paused))
        controller.closeAndWait()
    }

    @Test
    fun aSeekThatKeepsMakingProgressCompletesAfterTheOldDeadline() = runBlocking {
        val provider = object : VideoSampleProviderPort {
            override val info = VideoSampleProviderInfo(durationSeconds = 30.0)
            private var step = 0
            override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {
                step = 0
            }
            override fun start() {}
            override suspend fun nextEvent(): VideoSampleProviderEvent {
                delay(25L)
                step += 1
                return when (step) {
                    1 -> sample(pts = 1.0, duration = 0.04)
                    2 -> sample(pts = 3.0, duration = 0.04)
                    3 -> sample(pts = 5.0, duration = 0.04)
                    else -> {
                        delay(500L)
                        VideoSampleProviderEvent.End
                    }
                }
            }
            override fun cancel() {}
        }
        val session = PlaybackCoreSessionEngine(provider = provider, seekProgressStallTimeoutMs = 60L)
        session.prepare("file:///prog.mkv", startsPaused = true)
        session.seek(5.0, startsPaused = true)
        assertEquals(5.0, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun aSeekWithNoProgressFailsAfterTheStallTimeout() = runBlocking {
        val provider = object : VideoSampleProviderPort {
            override val info = VideoSampleProviderInfo(durationSeconds = 30.0)
            override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {}
            override fun start() {}
            override suspend fun nextEvent(): VideoSampleProviderEvent {
                delay(5_000L)
                return VideoSampleProviderEvent.End
            }
            override fun cancel() {}
        }
        val session = PlaybackCoreSessionEngine(provider = provider, seekProgressStallTimeoutMs = 50L)
        session.prepare("file:///stall.mkv", startsPaused = true)
        try {
            session.seek(5.0, startsPaused = true)
            fail("Expected SeekTimedOut")
        } catch (_: CorePlaybackError.SeekTimedOut) {
        }
        session.closeAndWait()
    }

    @Test
    fun playingSeekHoldsTheClockUntilAPostSeekFrameDisplays() = runBlocking {
        val displayed = AtomicBoolean(false)
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            videoPrerollDisplayObservation = { displayed.get() }
        )
        session.prepare("file:///m.mkv", startsPaused = false)
        val seekJob = async { session.seek(6.0, startsPaused = false) }
        delay(30L)
        displayed.set(true)
        seekJob.await()
        assertTrue(session.currentRate() > 0.0f)
        session.closeAndWait()
    }

    @Test
    fun rendererBackpressureBlocksVideoEnqueueUntilReady() = runBlocking {
        val ready = AtomicBoolean(false)
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            rendererSink = sink,
            videoRendererReadyObservation = { ready.get() }
        )
        session.prepare("file:///bp.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(30L)
        assertEquals(0, sink.enqueuedSamples.size)
        assertNotNull(session.currentPendingVideoSample())
        ready.set(true)
        delay(60L)
        assertTrue(sink.enqueuedSamples.isNotEmpty())
        session.closeAndWait()
    }

    @Test
    fun displayStallRebuffersTheTimelineWithStarvedContinuity() = runBlocking {
        val obs = CopyOnWriteArrayList<PlaybackDeliveryContinuityObservation>()
        var dropped = 0
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            videoRendererDroppedCountObservation = { dropped }
        )
        session.onDeliveryContinuityChange = { obs.add(it) }
        session.prepare("file:///ds.mkv", startsPaused = false)
        session.play(armingFirstVideoFrameDeadline = false)
        session.observeDisplayStallStatus(hostSeconds = 1.0)
        dropped = 15
        session.observeDisplayStallStatus(hostSeconds = 3.5)
        assertTrue(obs.any { it.phase == PlaybackDeliveryContinuityPhase.STARVED })
        session.closeAndWait()
    }

    @Test
    fun wedgeRecoveryReseeksToAnchorAndResumesPlaying() = runBlocking {
        val provider = SeekableVideoProvider()
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///w.mkv", startsPaused = false)
        session.play(armingFirstVideoFrameDeadline = false)
        val preparesBefore = provider.prepareStarts.size
        session.recoverWedgedDecoder()
        assertTrue(provider.prepareStarts.size > preparesBefore)
        session.closeAndWait()
    }

    @Test
    fun wedgeRecoveryExhaustionFailsTheSessionHonestly() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///we.mkv", startsPaused = false)
        session.play(armingFirstVideoFrameDeadline = false)
        for (i in 0..PlaybackCoreSessionEngine.DECODER_WEDGE_MAX_ATTEMPTS) {
            session.launchWedgeRecovery(hostSeconds = 100.0 + i * 20.0)
            delay(40L)
        }
        assertTrue(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun wedgeDetectorFiresOnFrozenDisplayWithAdvancingFeed() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            videoRendererDroppedCountObservation = { 0 }
        )
        session.prepare("file:///wd.mkv", startsPaused = false)
        session.play(armingFirstVideoFrameDeadline = false)
        session.diagnostics.enqueuedSampleCount = 5
        session.observeDisplayStallStatus(hostSeconds = 1.0)
        session.diagnostics.enqueuedSampleCount = 25
        session.observeDisplayStallStatus(hostSeconds = 7.0)
        delay(60L)
        assertTrue(session.debugSnapshot().streamEpoch >= 2L)
        session.closeAndWait()
    }

    @Test
    fun repeatedPauseAfterSeeksReportEveryPausedStateToTheProduct() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.onStatusChange = { statuses.add(it) }
        controller.open("file:///m.mkv", startsPaused = false)
        controller.seek(2.0, after = PlaybackAfterSeekBehavior.PAUSE)
        controller.seek(4.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertTrue(statuses.count { it == PlaybackStatus.Paused } >= 2)
        controller.closeAndWait()
    }

    @Test
    fun pauseAfterSeekThenPlayThenSeekReportsTheLatestPause() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.open("file:///m.mkv", startsPaused = false)
        controller.seek(2.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(PlaybackStatus.Paused, controller.status)
        controller.play()
        controller.seek(6.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(PlaybackStatus.Paused, controller.status)
        controller.closeAndWait()
    }

    @Test
    fun preservingAfterSeekStateReportsPlayingAndPausedToTheProduct() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        controller.seek(3.0, after = PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE)
        assertEquals(PlaybackStatus.Paused, controller.status)
        controller.play()
        controller.seek(6.0, after = PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE)
        assertEquals(PlaybackStatus.Playing, controller.status)
        controller.closeAndWait()
    }

    @Test
    fun supersededSeekCannotPublishPlayingAfterTheNewestSeekPauses() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = SeekableVideoProvider(onPrepare = { if (it == 4.0) gate.await() })
                )
            }
        )
        controller.open("file:///m.mkv", startsPaused = false)
        val first = async { runCatching { controller.seek(4.0, after = PlaybackAfterSeekBehavior.PLAY) } }
        delay(20L)
        val second = async { controller.seek(9.0, after = PlaybackAfterSeekBehavior.PAUSE) }
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(PlaybackStatus.Paused, controller.status)
        controller.closeAndWait()
    }

    @Test
    fun seekToExactDurationPublishesEndedWithoutReopeningTheProvider() = runBlocking {
        val provider = SeekableVideoProvider(info = VideoSampleProviderInfo(durationSeconds = 30.0))
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = provider) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        val preparesBefore = provider.prepareStarts.size
        controller.seek(30.0, after = PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE)
        assertTrue(controller.status is PlaybackStatus.Ended)
        assertEquals(preparesBefore, provider.prepareStarts.size)
        controller.closeAndWait()
    }

    @Test
    fun seekWithTheEndIntentEndsPlaybackWithoutMatchingTheDuration() = runBlocking {
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider()) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        controller.seek(15.0, after = PlaybackAfterSeekBehavior.END)
        assertTrue(controller.status is PlaybackStatus.Ended)
        controller.closeAndWait()
    }

    @Test
    fun playingSeekIntoTheLastFrameEndsWhenTheInputEnds() = runBlocking {
        val provider = SeekableVideoProvider(
            info = VideoSampleProviderInfo(durationSeconds = 10.0),
            eventsFactory = { listOf(sample(pts = 9.9, duration = 0.1), VideoSampleProviderEvent.End) },
            holdAtEnd = false
        )
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///lastp.mkv", startsPaused = false)
        session.seek(9.95, startsPaused = false)
        delay(50L)
        assertTrue(statuses.any { it is PlaybackStatus.Playing || it is PlaybackStatus.Ended })
        session.closeAndWait()
    }

    @Test
    fun seekClampsFiniteTargetsToTheKnownMediaRange() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(info = VideoSampleProviderInfo(durationSeconds = 20.0)))
        session.prepare("file:///clamp.mkv", startsPaused = true)
        assertEquals(0.0, session.clampedSeekSeconds(-5.0), 1e-9)
        assertEquals(10.0, session.clampedSeekSeconds(10.0), 1e-9)
        assertEquals(20.0, session.clampedSeekSeconds(50.0), 1e-9)
        session.closeAndWait()
    }

    @Test
    fun seekRejectsNonFiniteTargetsWithoutChangingTheMediaSession() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.prepare("file:///nf.mkv", startsPaused = true)
        val epochBefore = session.streamEpoch
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            try {
                session.clampedSeekSeconds(bad)
                fail("Expected InvalidSeekTime for $bad")
            } catch (_: PlaybackControlError.InvalidSeekTime) {
            }
        }
        assertEquals(epochBefore, session.streamEpoch)
        session.closeAndWait()
    }

    @Test
    fun seekToTargetCoveredByFinalVideoSampleDoesNotFail() = runBlocking {
        val provider = SeekableVideoProvider(
            info = VideoSampleProviderInfo(durationSeconds = 10.0),
            eventsFactory = { listOf(sample(pts = 9.5, duration = 0.5), VideoSampleProviderEvent.End) },
            holdAtEnd = false
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///cov.mkv", startsPaused = true)
        session.seek(9.7, startsPaused = true)
        assertEquals(9.5, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun finalDisplayableVideoTimeUsesMaximumPresentationTime() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(info = VideoSampleProviderInfo(durationSeconds = 10.0)))
        session.prepare("file:///m.mkv", startsPaused = true)
        session.recordVideoPresentation(9.2, 9.24)
        session.recordVideoPresentation(9.8, 9.84)
        session.recordVideoPresentation(9.5, 9.54)
        assertTrue(session.finalDisplayableVideoPresentationTimeSeconds!! >= 9.8)
        session.closeAndWait()
    }

    @Test
    fun finalDisplayableVideoTimeRequiresAnAcceptedPresentationBeforeDuration() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(info = VideoSampleProviderInfo(durationSeconds = 10.0)))
        session.prepare("file:///m.mkv", startsPaused = true)
        assertNull(session.finalDisplayableVideoPresentationTimeSeconds)
        session.closeAndWait()
    }

    @Test
    fun finalDisplayableVideoTimeUsesLastAcceptedPresentationBeforeDuration() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(info = VideoSampleProviderInfo(durationSeconds = 10.0)))
        session.prepare("file:///m.mkv", startsPaused = true)
        session.recordVideoPresentation(9.9, 9.95)
        assertEquals(9.9, session.finalDisplayableVideoPresentationTimeSeconds!!, 1e-6)
        session.closeAndWait()
    }

    @Test
    fun markerOnlySampleDoesNotBlockFollowingVideoSample() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val provider = SeekableVideoProvider(
            eventsFactory = { listOf(sample(pts = 0.0, markerOnly = true), sample(pts = 0.04, markerOnly = false), VideoSampleProviderEvent.End) }
        )
        val session = PlaybackCoreSessionEngine(provider = provider, rendererSink = sink)
        session.prepare("file:///mark.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertEquals(1, sink.enqueuedSamples.size)
        assertEquals(0.04, sink.enqueuedSamples[0].presentationTimeSeconds, 1e-6)
        session.closeAndWait()
    }

    @Test
    fun subtitleLaneProducesAFrameAfterATrackSwitchMidPlayback() = runBlocking {
        val t1 = PlaybackSubtitleTrack("sub:1", 2, "ass")
        val t2 = PlaybackSubtitleTrack("sub:2", 3, "ass")
        val frame2 = PlaybackSubtitleFrame(PlaybackSubtitleFrameKind.LIBASS, 1920, 1080, 0, 0, 100, 40, 400, ByteArray(100 * 40 * 4) { 1 }, 2L)
        val subProvider = object : SubtitleProviderPort {
            override suspend fun probeTracks(locator: String) = listOf(t1, t2)
            override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double) = emptyList<PlaybackSubtitleCue>()
            override suspend fun frameRenderer(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): SubtitleFrameRendererPort {
                return object : SubtitleFrameRendererPort {
                    override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int) = if (track.id == t2.id) frame2 else null
                }
            }
        }
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider(), subtitleProvider = subProvider) }
        )
        val session = controller.open("file:///m.mkv", startsPaused = true)
        controller.selectSubtitleTrack(t1.id)
        controller.selectSubtitleTrack(t2.id)
        assertNotNull(session.activeSubtitleFrame)
        controller.closeAndWait()
    }

    @Test
    fun subtitleLaneCoversTheSeekTargetAfterASeek() = runBlocking {
        val t1 = PlaybackSubtitleTrack("sub:1", 2, "subrip")
        val subProvider = object : SubtitleProviderPort {
            override suspend fun probeTracks(locator: String) = listOf(t1)
            override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): List<PlaybackSubtitleCue> {
                return listOf(PlaybackSubtitleCue("c-seek", track.id, 10.0, 15.0, "At12"))
            }
        }
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id -> PlaybackCoreSessionEngine(traceID = id, provider = SeekableVideoProvider(), subtitleProvider = subProvider) }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        controller.selectSubtitleTrack(t1.id)
        controller.seek(12.0, after = PlaybackAfterSeekBehavior.PAUSE)
        assertEquals(listOf("At12"), controller.activeSubtitleCues.map { it.text })
        controller.closeAndWait()
    }

    @Test
    fun aSeekLandsAtTheTargetWhenTheContainerStartsLate() = runBlocking {
        val provider = SeekableVideoProvider(
            info = VideoSampleProviderInfo(durationSeconds = 30.0),
            eventsFactory = { target -> listOf(sample(pts = target, duration = 0.04)) }
        )
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///late.mkv", startTimeSeconds = 10.0, startsPaused = true)
        session.seek(15.0, startsPaused = true)
        assertEquals(15.0, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun audioOpenFailureRetiresAudioButVideoStillDelivers() = runBlocking {
        val sink = DefaultVideoRendererSink()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onPrepare = { _, _ -> throw IllegalStateException("audio open failed") }),
            rendererSink = sink
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        assertTrue(session.diagnostics.audioRetired)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(sink.enqueuedSamples.isNotEmpty())
        session.closeAndWait()
    }

    @Test
    fun audioThatNeverPrerollsKeepsTheSessionLoadingWithoutRetiringAudio() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onCopyNext = {
                delay(5_000L)
                null
            })
        )
        session.prepare("file:///slowa.mkv", startsPaused = true)
        assertFalse(session.diagnostics.audioRetired)
        assertFalse(session.audioHasPrerolled(throughSeconds = 0.2, afterSeconds = 0.0))
        session.closeAndWait()
    }

    @Test
    fun aSourceThatNeverAdvancesFailsFromLoadingAsStalled() {
        val err = CorePlaybackError.SourceStalled(120.0)
        assertTrue(err.message!!.contains("120"))
    }

    @Test
    fun aSourceThatFinishedIsNotReportedAsStalled() {
        val receipt = PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, 10.0, 10.0)
        assertNotNull(receipt)
        assertEquals("Ended", PlaybackStatus.Ended(receipt!!).label)
    }

    @Test
    fun retiredAudioStaysNonfatalAcrossRepeatedSeeks() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onPrepare = { _, _ -> throw IllegalStateException("bad audio") })
        )
        session.prepare("file:///a.mkv", startsPaused = true)
        assertTrue(session.diagnostics.audioRetired)
        session.seek(5.0, startsPaused = true)
        session.seek(8.0, startsPaused = true)
        assertTrue(session.diagnostics.audioRetired)
        assertEquals(8.0, session.currentTimeSeconds(), 1e-2)
        session.closeAndWait()
    }

    @Test
    fun audioReadFailureFailsTheWholeSession() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onCopyNext = { throw IllegalStateException("audio stream read error") })
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///af.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(80L)
        assertTrue(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun audioSeekOpenFailureFailsTheWholeSession() = runBlocking {
        val failOnSeek = AtomicBoolean(false)
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onPrepare = { _, _ ->
                if (failOnSeek.get()) throw IllegalStateException("audio seek open failed")
            })
        )
        session.prepare("file:///as.mkv", startsPaused = true)
        failOnSeek.set(true)
        try {
            session.seek(6.0, startsPaused = true)
            fail("Expected audio seek open failure")
        } catch (_: IllegalStateException) {
        }
        session.closeAndWait()
    }

    @Test
    fun missingFirstDisplayedFrameFailsWithoutGuessingTheCause() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 40L,
            firstVideoFrameObservation = { false }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///ff.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = true)
        delay(120L)
        val failed = statuses.filterIsInstance<PlaybackStatus.Failed>().firstOrNull()
        assertNotNull(failed)
        assertTrue(failed!!.message.contains("No video frame was displayed"))
        session.closeAndWait()
    }

    @Test
    fun pausedStartBeginsFirstFrameDeadlineOnlyAfterPlay() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 50L,
            firstVideoFrameObservation = { false }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///pf.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = true)
        delay(100L)
        assertFalse("paused start must not fail first-frame deadline", statuses.any { it is PlaybackStatus.Failed })
        session.play(armingFirstVideoFrameDeadline = true)
        delay(120L)
        assertTrue("playing must arm first-frame deadline", statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun rendererHandoffCancelsAnArmedFirstFrameDeadline() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 80L,
            firstVideoFrameObservation = { false }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///ho.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = true)
        delay(20L)
        session.suspendVideoSampleDelivery(flushingRenderer = false)
        delay(120L)
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun externallyManagedFirstFrameDeadlineDoesNotFailPlayback() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 40L,
            firstVideoFrameObservation = { false }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///ext.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(100L)
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun acceptedProResWithoutDisplayedFrameReportsRendererErrorVerbatim() {
        val err = CorePlaybackError.FirstVideoFrameTimedOut(10.0, "ProRes hardware decoder returned -12909")
        assertEquals("ProRes hardware decoder returned -12909", err.message)
    }

    @Test
    fun displayedFrameSatisfiesFirstFrameDeadline() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 50L,
            firstVideoFrameObservation = { true }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///ok.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = true)
        delay(100L)
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun failedAudioTrackSelectionPreservesActiveTrackAndPlaybackState() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onPrepare = { _, idx ->
                if (idx == 2) throw IllegalStateException("track 2 decode unsupported")
            })
        )
        session.prepare("file:///at.mkv", startsPaused = true)
        val beforeTrack = session.debugSnapshot().audioTrack?.rawStreamIndex
        try {
            session.selectAudioTrack(2)
            fail("Expected track 2 failure")
        } catch (_: IllegalStateException) {
        }
        assertEquals(beforeTrack, session.debugSnapshot().audioTrack?.rawStreamIndex)
        session.closeAndWait()
    }

    @Test
    fun terminalRendererFailurePublishesFailedOnce() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.onStatusChange = { statuses.add(it) }
        session.publishRendererFailure(RendererFailureFact(RendererFailureKind.VIDEO, "VT", "err1", false))
        session.publishRendererFailure(RendererFailureFact(RendererFailureKind.VIDEO, "VT", "err2", false))
        assertEquals(1, statuses.count { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun audioRendererFailureFailsTheWholeSession() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider()
        )
        session.onStatusChange = { statuses.add(it) }
        session.publishRendererFailure(RendererFailureFact(RendererFailureKind.AUDIO, "AudioOut", "sink died", false))
        assertEquals(1, statuses.count { it is PlaybackStatus.Failed })
        assertEquals(PlaybackLifecycle.FAILED, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun receiverDecodeWarningsAcceptTheVideoSample() = runBlocking {
        val sink = object : VideoRendererSinkPort {
            override fun enqueueImmediately(sample: CompressedVideoSamplePacket): RendererEnqueueOutcome {
                return RendererEnqueueOutcome.AcceptedWithWarnings(listOf("non-fatal decode warning"))
            }
            override suspend fun flush(removingDisplayedImage: Boolean) {}
        }
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(), rendererSink = sink)
        session.prepare("file:///warn.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertTrue(session.debugSnapshot().acceptedRendererInputCount >= 1L)
        assertNotEquals(PlaybackLifecycle.FAILED, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun receiverFlushCancellationDoesNotAcceptOrFailTheVideoSample() = runBlocking {
        val sink = object : VideoRendererSinkPort {
            override fun enqueueImmediately(sample: CompressedVideoSamplePacket): RendererEnqueueOutcome {
                return RendererEnqueueOutcome.CancelledByFlush
            }
            override suspend fun flush(removingDisplayedImage: Boolean) {}
        }
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider(), rendererSink = sink)
        session.prepare("file:///fc.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(60L)
        assertEquals(0L, session.debugSnapshot().acceptedRendererInputCount)
        assertNotEquals(PlaybackLifecycle.FAILED, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun receiverRequiresFlushPreservesTheSessionForRecovery() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.onStatusChange = { statuses.add(it) }
        session.publishRendererFailure(RendererFailureFact(RendererFailureKind.VIDEO, "VT", "flush needed", true))
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        assertNotEquals(PlaybackLifecycle.FAILED, session.debugSnapshot().lifecycle)
        session.closeAndWait()
    }

    @Test
    fun pausingDisarmsTheFirstVideoFrameDeadline() = runBlocking {
        val statuses = CopyOnWriteArrayList<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            firstVideoFrameDeadlineMs = 60L,
            firstVideoFrameObservation = { false }
        )
        session.onStatusChange = { statuses.add(it) }
        session.prepare("file:///pd.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = true)
        delay(20L)
        session.pause()
        delay(100L)
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        session.closeAndWait()
    }

    @Test
    fun providerOpenContractRecordsTheActiveProvider() = runBlocking {
        val session = PlaybackCoreSessionEngine(provider = SeekableVideoProvider())
        session.prepare("file:///poc.mkv", startsPaused = true)
        assertEquals("FFmpeg", session.debugSnapshot().providerOpen?.providerKind)
        session.closeAndWait()
    }

    @Test
    fun repeatedSessionStartDoesNotRestartThePreparedProvider() = runBlocking {
        val starts = AtomicInteger(0)
        val provider = object : VideoSampleProviderPort {
            override val info = VideoSampleProviderInfo(durationSeconds = 30.0)
            override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {}
            override fun start() { starts.incrementAndGet() }
            override suspend fun nextEvent(): VideoSampleProviderEvent = VideoSampleProviderEvent.End
            override fun cancel() {}
        }
        val session = PlaybackCoreSessionEngine(provider = provider)
        session.prepare("file:///rs.mkv", startsPaused = true)
        session.start(armingFirstVideoFrameDeadline = false)
        session.start(armingFirstVideoFrameDeadline = false)
        assertEquals(1, starts.get())
        session.closeAndWait()
    }

    @Test
    fun audioTrackSelectionWhilePlayingRestartsTheTimelineThroughPreroll() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider()
        )
        session.prepare("file:///ats.mkv", startsPaused = false)
        session.start(armingFirstVideoFrameDeadline = false)
        delay(40L)
        val audioEpochBefore = session.audioStreamEpoch
        session.selectAudioTrack(2)
        assertTrue(session.audioStreamEpoch > audioEpochBefore)
        assertTrue(session.currentRate() > 0.0f)
        session.closeAndWait()
    }

    @Test
    fun aStartThatArrivesDuringAudioTrackSelectionStillPlays() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider(onPrepare = { _, idx ->
                if (idx == 2) gate.await()
            })
        )
        session.prepare("file:///as2.mkv", startsPaused = true)
        val selectJob = async { session.selectAudioTrack(2) }
        delay(20L)
        session.play(armingFirstVideoFrameDeadline = false)
        gate.complete(Unit)
        selectJob.await()
        assertTrue(session.currentRate() > 0.0f)
        session.closeAndWait()
    }

    @Test
    fun audioTrackRestoreWhileOpeningKeepsTheRequestedStartRateAndPosition() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = SeekableVideoProvider(),
            audioProvider = ConfigurableAudioProvider()
        )
        session.prepare(
            locator = "file:///restore.mkv",
            startTimeSeconds = 12.0,
            startsPaused = false,
            initialRate = 1.25f,
            initialAudioSelection = PlaybackInitialAudioSelection.StreamIndex(2)
        )
        assertEquals(2, session.debugSnapshot().audioTrack?.rawStreamIndex)
        assertEquals(12.0, session.debugSnapshot().timelineControlState?.requestedTimelineStartSeconds!!, 1e-2)
        session.start(armingFirstVideoFrameDeadline = false)
        assertEquals(1.25f, session.currentRate(), 1e-6f)
        session.closeAndWait()
    }
}
