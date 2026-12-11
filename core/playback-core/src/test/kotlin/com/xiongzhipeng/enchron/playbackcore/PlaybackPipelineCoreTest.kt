package com.xiongzhipeng.enchron.playbackcore

import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class PlaybackPipelineCoreTest {
    @Test
    fun surfaceOwnershipAllowsDynamicSwitchAndFallbackRebuildWithoutDualOwnership() {
        val sm = SpatialSurfaceOwnershipMachine()
        assertFalse(sm.currentState().canSubmitDecodedFrame)

        val s1 = sm.attach(SurfaceOwnerKind.WINDOW)
        assertEquals(SurfaceOwnerKind.WINDOW, s1.activeOwner)
        assertTrue(s1.canSubmitDecodedFrame)

        val s2 = sm.attach(SurfaceOwnerKind.STAGE)
        assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, s2.phase)
        assertFalse(s2.canSubmitDecodedFrame)

        val s3 = sm.completeDynamicSwitch(succeeded = false)
        assertEquals(SurfaceOwnershipPhase.FALLBACK_REBUILD, s3.phase)
        assertEquals(SurfaceOwnerKind.NONE, s3.activeOwner)
        assertEquals(1, s3.fallbackCount)
        assertFalse(s3.canSubmitDecodedFrame)

        val s4 = sm.completeFallbackRebuild()
        assertEquals(SurfaceOwnerKind.STAGE, s4.activeOwner)
        assertEquals(SurfaceOwnershipPhase.ATTACHED, s4.phase)
        assertTrue(s4.canSubmitDecodedFrame)

        val s5 = sm.detach(SurfaceOwnerKind.STAGE)
        assertEquals(SurfaceOwnerKind.NONE, s5.activeOwner)
        assertFalse(s5.canSubmitDecodedFrame)
    }

    @Test
    fun subtitleOutcomeStateMachineTracksSixStatesAnd100msBeat() {
        val sm = SubtitleOutcomeStateMachine()
        assertEquals(SubtitleTrackOutcome.NOT_SELECTED, sm.currentOutcome())
        assertEquals(SubtitleTrackOutcome.UNSUPPORTED, sm.selectTrack("bad", supported = false))
        assertEquals(SubtitleTrackOutcome.SELECTED, sm.selectTrack("ass:2", supported = true))
        assertTrue(sm.shouldReevaluate(1000L))
        assertEquals(SubtitleTrackOutcome.PRODUCED_NOTHING, sm.onFrameEvaluated(producedPixels = false, nowWallMs = 1000L))
        assertFalse(sm.shouldReevaluate(1050L))
        assertTrue(sm.shouldReevaluate(1100L))
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = true, nowWallMs = 1100L))
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = false, nowWallMs = 1200L))
        assertEquals(SubtitleTrackOutcome.RETIRED, sm.retire())
    }

    @Test
    fun splitsAnnexBNalsForAvcAndHevcCsd() {
        val blob = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val nals = VideoCodecMimeMapper.splitAnnexBNals(blob)
        assertEquals(2, nals.size)
        assertEquals(6, nals[0].size)
        assertEquals(6, nals[1].size)
    }

    @Test
    fun audioMasterClockRespectsPauseAndPlaybackRate() {
        val clock = AudioMasterClock()
        clock.reset(positionUs = 5_000_000L, startPaused = true)
        assertEquals(5_000_000L, clock.currentPositionUs(System.nanoTime() + 500_000_000L))

        val baseNs = 1_000_000_000L
        clock.anchorHardwareTimestamp(5_000_000L, baseNs)
        clock.setPaused(false)
        clock.anchorHardwareTimestamp(5_000_000L, baseNs)
        clock.setPlaybackRate(2.0f)
        clock.anchorHardwareTimestamp(5_000_000L, baseNs)
        assertEquals(7_000_000L, clock.currentPositionUs(baseNs + 1_000_000_000L))
    }

    @Test
    fun mapsAllPicoSpaceProHardwareCodecMimesAndScalesInputBuffers() {
        assertEquals("video/avc", VideoCodecMimeMapper.mimeForCodecName("h264"))
        assertEquals("video/hevc", VideoCodecMimeMapper.mimeForCodecName("hevc"))
        assertEquals("video/x-mvhevc", VideoCodecMimeMapper.mimeForCodecName("mvhevc"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("av1"))
        assertEquals("video/x-vnd.on2.vp9", VideoCodecMimeMapper.mimeForCodecName("vp9"))
        assertEquals("video/x-vnd.on2.vp8", VideoCodecMimeMapper.mimeForCodecName("vp8"))

        assertFalse(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 4)))
        assertTrue(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 2)))

        val buf1080p = VideoCodecMimeMapper.recommendedMaxInputSize(1920, 1080, bitDepth = 8)
        val buf4k = VideoCodecMimeMapper.recommendedMaxInputSize(3840, 2160, bitDepth = 8)
        val buf8k = VideoCodecMimeMapper.recommendedMaxInputSize(8192, 4096, bitDepth = 8)
        val buf8k10bit = VideoCodecMimeMapper.recommendedMaxInputSize(8192, 4096, bitDepth = 10)
        assertEquals(1920 * 1080, buf1080p)
        assertEquals(3840 * 2160, buf4k)
        assertEquals(16 * 1024 * 1024, buf8k)
        assertEquals(16 * 1024 * 1024, buf8k10bit)
    }

    @Test
    fun resolvesProjectionAndPackingStrictlyFromProbeSignaling() {
        val unsignalled = VideoPictureFormat.resolveFromProbe(
            probeProjection = "rectangular",
            probeViewPacking = "mono"
        )
        assertEquals(VideoProjectionKind.RECTANGULAR, unsignalled.projectionKind)
        assertEquals(VideoViewPackingKind.MONO, unsignalled.viewPackingKind)
        assertFalse(unsignalled.isUserOverride)

        val signalledVr180Sbs = VideoPictureFormat.resolveFromProbe(
            probeProjection = "half-equirectangular",
            probeViewPacking = "side_by_side"
        )
        assertEquals(VideoProjectionKind.VR180, signalledVr180Sbs.projectionKind)
        assertEquals(VideoViewPackingKind.SIDE_BY_SIDE, signalledVr180Sbs.viewPackingKind)
        assertEquals(180, signalledVr180Sbs.horizontalFieldOfViewDegrees)
        assertFalse(signalledVr180Sbs.isUserOverride)

        val signalledVr180Tb = VideoPictureFormat.resolveFromProbe(
            probeProjection = "vr180",
            probeViewPacking = "over_under"
        )
        assertEquals(VideoProjectionKind.VR180, signalledVr180Tb.projectionKind)
        assertEquals(VideoViewPackingKind.TOP_AND_BOTTOM, signalledVr180Tb.viewPackingKind)
        assertEquals(180, signalledVr180Tb.horizontalFieldOfViewDegrees)

        val signalled360 = VideoPictureFormat.resolveFromProbe(
            probeProjection = "equirectangular",
            probeViewPacking = "mono"
        )
        assertEquals(VideoProjectionKind.EQUIRECTANGULAR360, signalled360.projectionKind)
        assertEquals(VideoViewPackingKind.MONO, signalled360.viewPackingKind)
        assertEquals(360, signalled360.horizontalFieldOfViewDegrees)

        assertEquals(180, VideoPictureFormat.normalizedCustomFovDegrees(120))
        assertEquals(210, VideoPictureFormat.normalizedCustomFovDegrees(206))
        assertEquals(360, VideoPictureFormat.normalizedCustomFovDegrees(400))
    }

    @Test
    fun videoPacketDeliveryPolicyRetainsPacketsUnderBackpressureAndSkipsStartupPacing() {
        assertFalse(
            VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                decodedFrameCount = 0L,
                isPaused = false,
                stepFrameCredit = 0L
            )
        )
        assertTrue(
            VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                decodedFrameCount = 1L,
                isPaused = false,
                stepFrameCredit = 0L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                decodedFrameCount = 5L,
                isPaused = true,
                stepFrameCredit = 0L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                decodedFrameCount = 5L,
                isPaused = false,
                stepFrameCredit = 1L
            )
        )

        assertTrue(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.TRY_AGAIN_LATER,
                packetEpoch = 1L,
                currentEpoch = 1L,
                hasSurface = true,
                isDecoderConfigured = true,
                isFailed = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.TRY_AGAIN_LATER,
                packetEpoch = 1L,
                currentEpoch = 2L,
                hasSurface = true,
                isDecoderConfigured = true,
                isFailed = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.REJECTED,
                packetEpoch = 1L,
                currentEpoch = 1L,
                hasSurface = true,
                isDecoderConfigured = true,
                isFailed = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.DISCARDED,
                packetEpoch = 1L,
                currentEpoch = 1L,
                hasSurface = true,
                isDecoderConfigured = true,
                isFailed = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.TRY_AGAIN_LATER,
                packetEpoch = 1L,
                currentEpoch = 1L,
                hasSurface = false,
                isDecoderConfigured = true,
                isFailed = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                outcome = VideoQueueOutcome.TRY_AGAIN_LATER,
                packetEpoch = 1L,
                currentEpoch = 1L,
                hasSurface = true,
                isDecoderConfigured = true,
                isFailed = true
            )
        )
    }

    @Test
    fun videoPacketDeliveryPolicyPumpsAndFiltersPausedSeekFrames() {
        assertTrue(
            VideoPacketDeliveryPolicy.shouldPumpVideo(
                isPaused = false,
                stepFrameCredit = 0L,
                pausedSeekPending = false
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldPumpVideo(
                isPaused = true,
                stepFrameCredit = 0L,
                pausedSeekPending = false
            )
        )
        assertTrue(
            VideoPacketDeliveryPolicy.shouldPumpVideo(
                isPaused = true,
                stepFrameCredit = 1L,
                pausedSeekPending = false
            )
        )
        assertTrue(
            VideoPacketDeliveryPolicy.shouldPumpVideo(
                isPaused = true,
                stepFrameCredit = 0L,
                pausedSeekPending = true
            )
        )

        assertFalse(
            VideoPacketDeliveryPolicy.shouldSkipFrameForPausedSeek(
                framePtsUs = 0L,
                targetUs = Long.MIN_VALUE
            )
        )
        assertTrue(
            VideoPacketDeliveryPolicy.shouldSkipFrameForPausedSeek(
                framePtsUs = 979_999L,
                targetUs = 1_000_000L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldSkipFrameForPausedSeek(
                framePtsUs = 980_000L,
                targetUs = 1_000_000L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldSkipFrameForPausedSeek(
                framePtsUs = 1_000_000L,
                targetUs = 1_000_000L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldSkipFrameForPausedSeek(
                framePtsUs = 0L,
                targetUs = 10_000L
            )
        )
    }

    @Test
    fun pipelineTransitionPolicyHandlesEndedSeekReplayAndStarvation() {
        val seekToEndByTarget = PlaybackPipelineTransitionPolicy.resolveSeek(
            targetUs = 120_000_000L,
            durationUs = 120_000_000L,
            currentStatus = PlaybackPipelineStatus.RUNNING,
            currentlyPaused = false,
            pauseAfterSeek = false,
            afterBehavior = PlaybackSeekAfterBehavior.PRESERVE
        )
        assertTrue(seekToEndByTarget.enterEnded)
        assertEquals(120_000_000L, seekToEndByTarget.clampedTargetUs)
        assertTrue(seekToEndByTarget.shouldPause)

        val seekToEndByBehavior = PlaybackPipelineTransitionPolicy.resolveSeek(
            targetUs = 90_000_000L,
            durationUs = 120_000_000L,
            currentStatus = PlaybackPipelineStatus.RUNNING,
            currentlyPaused = false,
            pauseAfterSeek = false,
            afterBehavior = PlaybackSeekAfterBehavior.END
        )
        assertTrue(seekToEndByBehavior.enterEnded)

        val replayFromEnded = PlaybackPipelineTransitionPolicy.resolveSeek(
            targetUs = 0L,
            durationUs = 120_000_000L,
            currentStatus = PlaybackPipelineStatus.ENDED,
            currentlyPaused = true,
            pauseAfterSeek = false,
            afterBehavior = PlaybackSeekAfterBehavior.PLAY
        )
        assertFalse(replayFromEnded.enterEnded)
        assertEquals(0L, replayFromEnded.clampedTargetUs)
        assertFalse(replayFromEnded.shouldPause)
        assertTrue(replayFromEnded.resumeAudioAfterSeek)

        val backSeekFromEndedPreserve = PlaybackPipelineTransitionPolicy.resolveSeek(
            targetUs = 45_000_000L,
            durationUs = 120_000_000L,
            currentStatus = PlaybackPipelineStatus.ENDED,
            currentlyPaused = true,
            pauseAfterSeek = false,
            afterBehavior = PlaybackSeekAfterBehavior.PRESERVE
        )
        assertFalse(backSeekFromEndedPreserve.enterEnded)
        assertTrue(backSeekFromEndedPreserve.shouldPause)
        assertFalse(backSeekFromEndedPreserve.resumeAudioAfterSeek)

        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterNaturalEndAfterVideoEof(
                selectedAudioStreamIndex = -1,
                audioEofReached = false,
                audioClockUs = 0L,
                durationUs = 60_000_000L,
                videoEofDrainTicks = 1
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldEnterNaturalEndAfterVideoEof(
                selectedAudioStreamIndex = 1,
                audioEofReached = false,
                audioClockUs = 40_000_000L,
                durationUs = 60_000_000L,
                videoEofDrainTicks = 1
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterNaturalEndAfterVideoEof(
                selectedAudioStreamIndex = 1,
                audioEofReached = true,
                audioClockUs = 59_500_000L,
                durationUs = 60_000_000L,
                videoEofDrainTicks = 1
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterNaturalEndAfterVideoEof(
                selectedAudioStreamIndex = 1,
                audioEofReached = false,
                audioClockUs = 50_000_000L,
                durationUs = 60_000_000L,
                videoEofDrainTicks = 4
            )
        )

        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = true,
                isSeekInProgress = false,
                deliveryLagMs = 1200L,
                pendingReadSeconds = 2.0,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 2000L
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 0L,
                pendingReadSeconds = 2.0,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 40L
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 600L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 100L
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 0L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 1000L
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 1000L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 450L
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 0L,
                pendingReadSeconds = 1.6,
                hasVideo = false,
                decodedVideoFrames = 0L,
                millisSinceLastVideoFrame = 0L
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldExitStarved(
                status = PlaybackPipelineStatus.STARVED,
                isPaused = false,
                deliveryLagMs = 100L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 11L,
                starvedBaselineDecodedFrames = 10L,
                millisSinceLastVideoFrame = 40L
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldExitStarved(
                status = PlaybackPipelineStatus.STARVED,
                isPaused = false,
                deliveryLagMs = 500L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 14L,
                starvedBaselineDecodedFrames = 10L,
                millisSinceLastVideoFrame = 40L
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldExitStarved(
                status = PlaybackPipelineStatus.STARVED,
                isPaused = false,
                deliveryLagMs = 200L,
                pendingReadSeconds = 1.2,
                hasVideo = true,
                decodedVideoFrames = 12L,
                starvedBaselineDecodedFrames = 10L,
                millisSinceLastVideoFrame = 40L
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldExitStarved(
                status = PlaybackPipelineStatus.STARVED,
                isPaused = false,
                deliveryLagMs = 100L,
                pendingReadSeconds = 0.1,
                hasVideo = false,
                decodedVideoFrames = 0L,
                starvedBaselineDecodedFrames = 0L,
                millisSinceLastVideoFrame = 0L
            )
        )
    }

    @Test
    fun sessionControllerEnterEndedStateRecordsReasonAndClearsTransientFlags() {
        val controller = PlaybackSessionController()
        controller.enterEndedState(PlaybackEndReason.NATURAL_COMPLETION)
        val naturalSnap = controller.snapshot.value
        assertEquals(PlaybackPipelineStatus.ENDED, naturalSnap.status)
        assertEquals(PlaybackEndReason.NATURAL_COMPLETION, naturalSnap.endReason)
        assertFalse(naturalSnap.isOpening)
        assertFalse(naturalSnap.isSeekInProgress)
        assertFalse(naturalSnap.isStarved)

        controller.enterEndedState(PlaybackEndReason.SEEK_TO_END)
        val seekEndSnap = controller.snapshot.value
        assertEquals(PlaybackPipelineStatus.ENDED, seekEndSnap.status)
        assertEquals(PlaybackEndReason.SEEK_TO_END, seekEndSnap.endReason)
        controller.close()
    }

    @Test
    fun meteredMediaByteSourceTracksRollingRateAndPendingReadDuration() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val delegate = object : MediaByteSource {
            override val identifier: String = "test://remote"
            override val declaredLength: Long = 10_000L
            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                fakeClock.addAndGet(500_000_000L)
                return minOf(length, 4096)
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val metered = MeteredMediaByteSource(delegate, clockNanos = { fakeClock.get() })
        assertNull(metered.bytesPerSecond())
        assertEquals(0.0, metered.pendingReadSeconds(), 1e-6)

        val buf = ByteArray(4096)
        val n = metered.readAt(0L, buf, 0, buf.size)
        assertEquals(4096, n)
        val rate = metered.bytesPerSecond()
        assertNotNull(rate)
        assertTrue(rate!! > 0L)
        assertEquals(0.0, metered.pendingReadSeconds(), 1e-6)

        fakeClock.addAndGet(3_000_000_000L)
        assertEquals(0L, metered.bytesPerSecond())
        metered.close()
    }

    @Test
    fun pausedSurfaceSwitchPolicyControlsFlushAndPausedFrameRefresh() {
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = true,
                status = PlaybackPipelineStatus.PAUSED
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = true,
                status = PlaybackPipelineStatus.ENDED
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = false,
                status = PlaybackPipelineStatus.RUNNING
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = false,
                status = PlaybackPipelineStatus.PAUSED
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = true,
                status = PlaybackPipelineStatus.PREPARING
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
                isPaused = true,
                status = PlaybackPipelineStatus.STOPPED
            )
        )

        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = true,
                status = PlaybackPipelineStatus.PAUSED,
                hasVideoStream = true,
                isDecoderConfigured = true
            )
        )
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = true,
                status = PlaybackPipelineStatus.ENDED,
                hasVideoStream = true,
                isDecoderConfigured = true
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = false,
                status = PlaybackPipelineStatus.RUNNING,
                hasVideoStream = true,
                isDecoderConfigured = true
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = true,
                status = PlaybackPipelineStatus.PAUSED,
                hasVideoStream = false,
                isDecoderConfigured = true
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = true,
                status = PlaybackPipelineStatus.PAUSED,
                hasVideoStream = true,
                isDecoderConfigured = false
            )
        )
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = true,
                status = PlaybackPipelineStatus.PREPARING,
                hasVideoStream = true,
                isDecoderConfigured = true
            )
        )

        assertEquals(
            12_345_000L,
            PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
                displayedPtsUs = 12_345_000L,
                positionUs = 10_000_000L
            )
        )
        assertEquals(
            10_000_000L,
            PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
                displayedPtsUs = 0L,
                positionUs = 10_000_000L
            )
        )
        assertEquals(
            0L,
            PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
                displayedPtsUs = -5L,
                positionUs = -10L
            )
        )
        assertEquals(
            29_500_000L,
            PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
                displayedPtsUs = 30_000_000L,
                positionUs = 30_000_000L,
                durationUs = 30_000_000L,
                status = PlaybackPipelineStatus.ENDED
            )
        )
    }

    @Test
    fun extractParameterSetCsdExtractsInBandHevcAndAvcParameterSetsSkippingAudAndSlices() {
        val aud = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x46, 0x01, 0x10)
        val vps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0c, 0x01)
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x02)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xc1.toByte())
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xaf.toByte(), 0x08)
        val hevcPacket = aud + vps + sps + pps + idr

        val hevcCsd = VideoCodecMimeMapper.extractParameterSetCsd("video/hevc", hevcPacket)
        assertNotNull(hevcCsd)
        assertArrayEquals(vps + sps + pps, hevcCsd)

        val partialHevc = VideoCodecMimeMapper.extractParameterSetCsd("video/hevc", aud + pps + idr)
        assertNull(partialHevc)

        val avcAud = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0x10)
        val avcSps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val avcPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xee.toByte(), 0x3c)
        val avcIdr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val avcCsd = VideoCodecMimeMapper.extractParameterSetCsd("video/avc", avcAud + avcSps + avcPps + avcIdr)
        assertNotNull(avcCsd)
        assertArrayEquals(avcSps + avcPps, avcCsd)
    }

    @Test
    fun earlyWaitPolicyAndScheduledRenderTimestampRespectPresentationWindow() {
        val earlyResult = VideoDrainResult(VideoDrainKind.EARLY_WAIT, ptsUs = 1_030_000L)
        assertEquals(VideoDrainKind.EARLY_WAIT, earlyResult.kind)
        assertEquals(1_030_000L, earlyResult.ptsUs)

        assertTrue(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 15_001L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 1L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertTrue(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 499_999L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 5L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 15_000L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 5L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 500_000L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 5L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 30_000L,
                lowLatencyImmediate = false,
                isPaused = true,
                decodedFrameCount = 5L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 30_000L,
                lowLatencyImmediate = true,
                isPaused = false,
                decodedFrameCount = 5L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 30_000L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 0L,
                frameEpoch = 2L,
                currentEpoch = 2L
            )
        )
        assertFalse(
            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                deltaUs = 30_000L,
                lowLatencyImmediate = false,
                isPaused = false,
                decodedFrameCount = 5L,
                frameEpoch = 1L,
                currentEpoch = 2L
            )
        )

        assertEquals(1L, VideoPacketDeliveryPolicy.earlyWaitDelayMs(ptsUs = 1_006_000L, audioClockUs = 1_000_000L))
        assertEquals(4L, VideoPacketDeliveryPolicy.earlyWaitDelayMs(ptsUs = 1_010_000L, audioClockUs = 1_000_000L))
        assertEquals(10L, VideoPacketDeliveryPolicy.earlyWaitDelayMs(ptsUs = 1_016_000L, audioClockUs = 1_000_000L))
        assertEquals(10L, VideoPacketDeliveryPolicy.earlyWaitDelayMs(ptsUs = 1_250_000L, audioClockUs = 1_000_000L))

        val nowNs = 5_000_000_000L
        assertEquals(
            nowNs,
            VideoPacketDeliveryPolicy.computeRenderTimestampNs(nowNs, ptsUs = 995_000L, audioClockUs = 1_000_000L)
        )
        assertEquals(
            nowNs + 12_000_000L,
            VideoPacketDeliveryPolicy.computeRenderTimestampNs(nowNs, ptsUs = 1_012_000L, audioClockUs = 1_000_000L)
        )
        assertEquals(
            nowNs + 45_000_000L,
            VideoPacketDeliveryPolicy.computeRenderTimestampNs(nowNs, ptsUs = 1_090_000L, audioClockUs = 1_000_000L)
        )
    }

    @Test
    fun videoLeadBudgetRampsFromRendererLeadBudgetAndClampsAcrossFrameRates() {
        RendererLeadBudget.setFixedFramesOverride(null)
        assertEquals(
            250_000L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 60.0,
                isRemoteSource = false,
                secondsSinceDeliveryStart = 0.0
            )
        )
        assertEquals(
            533_333L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 60.0,
                isRemoteSource = false,
                secondsSinceDeliveryStart = 2.0
            )
        )
        assertEquals(
            800_000L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 60.0,
                isRemoteSource = true,
                secondsSinceDeliveryStart = 2.0
            )
        )
        assertEquals(
            1_333_333L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 24.0,
                isRemoteSource = false,
                secondsSinceDeliveryStart = 2.0
            )
        )
        assertEquals(
            1_500_000L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 24.0,
                isRemoteSource = true,
                secondsSinceDeliveryStart = 2.0
            )
        )
        assertEquals(
            400_000L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 60.0,
                isRemoteSource = false,
                secondsSinceDeliveryStart = 2.0,
                memoryPressure = RendererLeadBudget.MemoryPressure.WARNING
            )
        )
        assertEquals(
            266_666L,
            VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                nominalFps = 60.0,
                isRemoteSource = false,
                secondsSinceDeliveryStart = 2.0,
                memoryPressure = RendererLeadBudget.MemoryPressure.CRITICAL
            )
        )
    }

    @Test
    fun decoderConcurrentLocksAndControllerLiveSnapshotRemainThreadSafe() {
        val decoder = MediaCodecVideoDecoder()
        val direct = ByteBuffer.allocateDirect(64)
        val payload = ByteArray(16)
        val failure = AtomicReference<Throwable?>(null)
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(3)
        val pool = Executors.newFixedThreadPool(3)
        try {
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 1..200) {
                        val outcome = decoder.queueDirectBuffer(
                            directBuffer = direct,
                            size = 16,
                            ptsUs = i * 16_666L,
                            isKeyframe = i % 30 == 1,
                            epoch = i.toLong()
                        )
                        assertTrue(
                            outcome == VideoQueueOutcome.DISCARDED ||
                                outcome == VideoQueueOutcome.REJECTED
                        )
                        decoder.queueInput(
                            data = payload,
                            offset = 0,
                            size = payload.size,
                            ptsUs = i * 16_666L,
                            isKeyframe = true,
                            epoch = i.toLong()
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 1..200) {
                        val res = decoder.drainOutputForSeek(
                            audioClockUs = i * 16_666L,
                            isPaused = false,
                            dequeueTimeoutUs = 0L
                        )
                        assertEquals(VideoDrainKind.NONE, res.kind)
                        assertNull(decoder.drainOutput(audioClockUs = i * 16_666L, isPaused = false))
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }
            pool.execute {
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (i in 1..200) {
                        decoder.flushForSeek(i.toLong())
                        assertFalse(decoder.isConfigured())
                        assertEquals("", decoder.currentCodecName())
                        assertEquals(0L, decoder.currentQueuedCount())
                    }
                    decoder.releaseCodec()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    doneGate.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(10, TimeUnit.SECONDS))
            assertNull(failure.get())
        } finally {
            pool.shutdownNow()
            decoder.close()
        }

        val controller = PlaybackSessionController()
        try {
            controller.setPlaybackRate(1.5f)
            controller.setVolume(0.5f, muted = true)
            val idleLive = controller.liveSnapshot()
            assertEquals(1.5f, idleLive.playbackRate, 1e-4f)
            assertEquals(0.5f, idleLive.volume, 1e-4f)
            assertTrue(idleLive.isMuted)
            assertEquals(0L, idleLive.decodedVideoFrames)
            assertEquals(0L, idleLive.droppedVideoFrames)
            assertEquals(0L, idleLive.readVideoPackets)
            assertEquals(0L, idleLive.queuedVideoPackets)

            controller.enterEndedState(PlaybackEndReason.NATURAL_COMPLETION)
            val endedLive = controller.liveSnapshot()
            assertEquals(PlaybackPipelineStatus.ENDED, endedLive.status)
            assertEquals(PlaybackEndReason.NATURAL_COMPLETION, endedLive.endReason)
        } finally {
            controller.close()
        }
    }
}
