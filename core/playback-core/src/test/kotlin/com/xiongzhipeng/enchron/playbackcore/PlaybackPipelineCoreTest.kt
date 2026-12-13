package com.xiongzhipeng.enchron.playbackcore

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.view.Surface
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.nativemedia.NativeAudioFrameMeta
import com.xiongzhipeng.enchron.nativemedia.NativeAudioOutputInfo
import com.xiongzhipeng.enchron.nativemedia.NativeFfmpegJsonParser
import com.xiongzhipeng.enchron.nativemedia.NativeMediaProbe
import com.xiongzhipeng.enchron.nativemedia.NativePacketStatus
import com.xiongzhipeng.enchron.nativemedia.NativeStreamInfo
import com.xiongzhipeng.enchron.nativemedia.NativeSubtitlePacketMeta
import com.xiongzhipeng.enchron.nativemedia.NativeVideoPacketMeta
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        assertEquals("video/hevc", VideoCodecMimeMapper.mimeForCodecName("dvh1"))
        assertEquals("video/hevc", VideoCodecMimeMapper.mimeForCodecName("dvhe"))
        assertEquals("video/hevc", VideoCodecMimeMapper.mimeForCodecName("DVH1"))
        assertEquals("video/x-mvhevc", VideoCodecMimeMapper.mimeForCodecName("mvhevc"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("av1"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("dav1"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("dva1"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("DAV1"))
        assertEquals("video/x-vnd.on2.vp9", VideoCodecMimeMapper.mimeForCodecName("vp9"))
        assertEquals("video/x-vnd.on2.vp8", VideoCodecMimeMapper.mimeForCodecName("vp8"))

        assertFalse(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 4)))
        assertTrue(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 2)))
        assertFalse(
            VideoCodecMimeMapper.supportsHighBitDepthAv1Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthAv1Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthAv1Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthAv1Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus)
            )
        )
        assertFalse(
            VideoCodecMimeMapper.supportsHighBitDepthVp9Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.VP9Profile0)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthVp9Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.VP9Profile2)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthVp9Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR)
            )
        )
        assertTrue(
            VideoCodecMimeMapper.supportsHighBitDepthVp9Profiles(
                listOf(MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus)
            )
        )

        val bufSmall8bit = VideoCodecMimeMapper.recommendedMaxInputSize(320, 240, bitDepth = 8)
        val bufSmall10bit = VideoCodecMimeMapper.recommendedMaxInputSize(320, 240, bitDepth = 10)
        val buf1080p = VideoCodecMimeMapper.recommendedMaxInputSize(1920, 1080, bitDepth = 8)
        val buf4k = VideoCodecMimeMapper.recommendedMaxInputSize(3840, 2160, bitDepth = 8)
        val buf4k10bit = VideoCodecMimeMapper.recommendedMaxInputSize(3840, 2160, bitDepth = 10)
        val buf8k = VideoCodecMimeMapper.recommendedMaxInputSize(8192, 4096, bitDepth = 8)
        val buf8k10bit = VideoCodecMimeMapper.recommendedMaxInputSize(8192, 4096, bitDepth = 10)
        assertEquals(256 * 1024, bufSmall8bit)
        assertEquals(512 * 1024, bufSmall10bit)
        assertEquals(((1920L * 1080L * 3L) / 8L).toInt(), buf1080p)
        assertEquals(((3840L * 2160L * 3L) / 8L).toInt(), buf4k)
        assertEquals(((3840L * 2160L) / 2L).toInt(), buf4k10bit)
        assertTrue(buf4k10bit <= 6 * 1024 * 1024)
        assertEquals(4 * 1024 * 1024, buf8k)
        assertEquals(6 * 1024 * 1024, buf8k10bit)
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
        assertFalse(
            PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                status = PlaybackPipelineStatus.RUNNING,
                isPaused = false,
                isOpening = false,
                isSeekInProgress = false,
                deliveryLagMs = 1500L,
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
                pendingReadSeconds = 1.5,
                hasVideo = true,
                decodedVideoFrames = 10L,
                millisSinceLastVideoFrame = 400L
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
        assertTrue(
            PlaybackPipelineTransitionPolicy.shouldExitStarved(
                status = PlaybackPipelineStatus.STARVED,
                isPaused = false,
                deliveryLagMs = 1500L,
                pendingReadSeconds = 0.0,
                hasVideo = true,
                decodedVideoFrames = 12L,
                starvedBaselineDecodedFrames = 10L,
                millisSinceLastVideoFrame = 40L
            )
        )
        assertFalse(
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

    private fun allocateStubSurface(): Surface {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Surface::class.java) as Surface
    }

    private class FakeCodec2VideoBackend(
        override val name: String = "c2.fake.h264.decoder",
        hasInitialFormatCsd: Boolean = false,
        private val wedgeOnUnflushedBFrameSeek: Boolean = true
    ) : VideoCodecBackend {
        private val lock = Any()
        private val inputSlots = Array(8) { ByteBuffer.allocateDirect(8192) }
        private val freeInputs = ArrayDeque<Int>((0 until 8).toList())
        private val readyOutputs = ArrayDeque<DequeuedCodecOutput>()
        private var nextOutputIndex = 100
        private var activeParameterSetLoaded = hasInitialFormatCsd
        private var unflushedNonKeyframeInReorder = false
        private var wedged = false

        val events = CopyOnWriteArrayList<String>()
        val submittedCodecConfigs = CopyOnWriteArrayList<ByteArray>()
        val renderedBufferIndices = CopyOnWriteArrayList<Int>()
        val suppressedBufferIndices = CopyOnWriteArrayList<Int>()
        val flushCount = AtomicInteger(0)
        @Volatile
        var currentSurface: Surface? = null

        fun enqueueReadyOutput(ptsUs: Long, index: Int = nextOutputIndex++): Int {
            synchronized(lock) {
                readyOutputs.addLast(DequeuedCodecOutput(index = index, presentationTimeUs = ptsUs))
                return index
            }
        }

        override fun setOutputSurface(surface: Surface) {
            currentSurface = surface
            events.add("setSurface")
        }

        override fun flush() {
            synchronized(lock) {
                flushCount.incrementAndGet()
                events.add("flush")
                readyOutputs.clear()
                freeInputs.clear()
                for (i in inputSlots.indices) {
                    freeInputs.addLast(i)
                }
                unflushedNonKeyframeInReorder = false
                wedged = false
            }
        }

        override fun dequeueInputBuffer(timeoutUs: Long): Int {
            synchronized(lock) {
                return if (freeInputs.isEmpty()) MediaCodec.INFO_TRY_AGAIN_LATER else freeInputs.removeFirst()
            }
        }

        override fun getInputBuffer(index: Int): ByteBuffer? {
            return inputSlots.getOrNull(index)
        }

        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            synchronized(lock) {
                val buf = inputSlots[index]
                val copy = ByteArray(size)
                val dup = buf.duplicate()
                dup.position(offset)
                dup.limit(offset + size)
                dup.get(copy)
                freeInputs.addLast(index)
                if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    submittedCodecConfigs.add(copy)
                    activeParameterSetLoaded = true
                    events.add("csd:${copy.size}")
                    return
                }
                val isKey = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                if (wedgeOnUnflushedBFrameSeek && isKey && unflushedNonKeyframeInReorder) {
                    wedged = true
                    events.add("wedged")
                    return
                }
                if (!isKey) {
                    unflushedNonKeyframeInReorder = true
                }
                if (!activeParameterSetLoaded) {
                    val hasInBand = VideoCodecMimeMapper.extractParameterSetCsd("video/avc", copy) != null
                    if (!hasInBand) {
                        wedged = true
                        events.add("missing_csd")
                        return
                    }
                    activeParameterSetLoaded = true
                }
                events.add("input:$presentationTimeUs:$flags")
                if (!wedged && size > 0) {
                    val outIdx = nextOutputIndex++
                    readyOutputs.addLast(DequeuedCodecOutput(index = outIdx, presentationTimeUs = presentationTimeUs, flags = flags))
                }
            }
        }

        override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput {
            synchronized(lock) {
                if (wedged || readyOutputs.isEmpty()) {
                    return DequeuedCodecOutput(MediaCodec.INFO_TRY_AGAIN_LATER)
                }
                return readyOutputs.removeFirst()
            }
        }

        override fun releaseOutputBuffer(index: Int, render: Boolean) {
            if (render) {
                renderedBufferIndices.add(index)
                events.add("release:$index:render")
            } else {
                suppressedBufferIndices.add(index)
                events.add("release:$index:drop")
            }
        }

        override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {
            renderedBufferIndices.add(index)
            events.add("release:$index:scheduled")
        }

        override fun stop() {
            events.add("stop")
        }

        override fun release() {
            events.add("releaseCodec")
        }
    }

    @Test
    fun surfaceOwnershipBeginAndCancelDynamicSwitchRemainIdempotentAndGateSubmission() {
        val sm = SpatialSurfaceOwnershipMachine()
        assertEquals(SurfaceOwnershipPhase.DETACHED, sm.beginDynamicSwitch(SurfaceOwnerKind.STAGE).phase)
        assertEquals(SurfaceOwnershipPhase.DETACHED, sm.cancelDynamicSwitch().phase)

        val attached = sm.attach(SurfaceOwnerKind.WINDOW)
        assertEquals(SurfaceOwnerKind.WINDOW, attached.activeOwner)
        assertTrue(attached.canSubmitDecodedFrame)

        val noopSame = sm.beginDynamicSwitch(SurfaceOwnerKind.WINDOW)
        assertEquals(attached, noopSame)
        assertTrue(noopSame.canSubmitDecodedFrame)

        val switching = sm.beginDynamicSwitch(SurfaceOwnerKind.STAGE)
        assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, switching.phase)
        assertEquals(SurfaceOwnerKind.WINDOW, switching.activeOwner)
        assertEquals(SurfaceOwnerKind.STAGE, switching.pendingOwner)
        assertFalse(switching.canSubmitDecodedFrame)

        val idempotentBegin = sm.beginDynamicSwitch(SurfaceOwnerKind.STAGE)
        assertEquals(switching, idempotentBegin)

        val idempotentAttach = sm.attach(SurfaceOwnerKind.STAGE)
        assertEquals(switching, idempotentAttach)

        val cancelled = sm.cancelDynamicSwitch()
        assertEquals(SurfaceOwnershipPhase.ATTACHED, cancelled.phase)
        assertEquals(SurfaceOwnerKind.WINDOW, cancelled.activeOwner)
        assertEquals(SurfaceOwnerKind.NONE, cancelled.pendingOwner)
        assertTrue(cancelled.canSubmitDecodedFrame)

        val switchingAgain = sm.beginDynamicSwitch(SurfaceOwnerKind.STAGE)
        assertFalse(switchingAgain.canSubmitDecodedFrame)
        val redirectedAttach = sm.attach(SurfaceOwnerKind.WINDOW)
        assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, redirectedAttach.phase)
        assertEquals(SurfaceOwnerKind.WINDOW, redirectedAttach.pendingOwner)
        val completed = sm.completeDynamicSwitch(succeeded = true)
        assertEquals(SurfaceOwnerKind.WINDOW, completed.activeOwner)
        assertEquals(SurfaceOwnershipPhase.ATTACHED, completed.phase)
        assertTrue(completed.canSubmitDecodedFrame)
    }

    @Test
    fun flushForSeekFlushesCodecReleasesPendingOutputAndResubmitsParameterSetsWithoutWedging() {
        val spsA = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0x01)
        val ppsA = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val spsB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0x02)
        val ppsB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C, 0x81.toByte())
        val idrSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val bSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x01, 0x9A.toByte(), 0x22, 0x11)

        val surface = allocateStubSurface()
        lateinit var inBandBackend: FakeCodec2VideoBackend
        val inBandDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                    inBandBackend = it
                }
            }
        )
        try {
            assertTrue(
                inBandDecoder.configure(
                    codecName = "h264",
                    videoWidth = 1280,
                    videoHeight = 720,
                    annexBCsd = null,
                    outputSurface = surface,
                    owner = SurfaceOwnerKind.WINDOW,
                    initialEpoch = 1L
                )
            )
            val key0 = spsA + ppsA + idrSlice
            assertTrue(inBandDecoder.queueInput(key0, 0, key0.size, ptsUs = 0L, isKeyframe = true, epoch = 1L))
            assertEquals(1, inBandBackend.submittedCodecConfigs.size)
            assertArrayEquals(spsA + ppsA, inBandBackend.submittedCodecConfigs[0])
            val firstRender = inBandDecoder.drainOutputForSeek(audioClockUs = 0L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, firstRender.kind)
            assertEquals(1L, inBandDecoder.decodedFrameCount)

            assertTrue(inBandDecoder.queueInput(bSlice, 0, bSlice.size, ptsUs = 100_000L, isKeyframe = false, epoch = 1L))
            val earlyHold = inBandDecoder.drainOutputForSeek(audioClockUs = 50_000L, isPaused = false)
            assertEquals(VideoDrainKind.EARLY_WAIT, earlyHold.kind)

            inBandDecoder.flushForSeek(newEpoch = 2L)
            assertEquals(1, inBandBackend.flushCount.get())
            val releaseDropIdx = inBandBackend.events.indexOfFirst { it.endsWith(":drop") }
            val flushIdx = inBandBackend.events.indexOf("flush")
            assertTrue(releaseDropIdx in 0 until flushIdx)
            assertTrue(inBandDecoder.isAwaitingKeyframe())

            assertTrue(inBandDecoder.queueInput(bSlice, 0, bSlice.size, ptsUs = 60_010_000L, isKeyframe = false, epoch = 2L))
            assertTrue(inBandDecoder.isAwaitingKeyframe())

            assertTrue(inBandDecoder.queueInput(idrSlice, 0, idrSlice.size, ptsUs = 60_042_708L, isKeyframe = true, epoch = 2L))
            assertEquals(2, inBandBackend.submittedCodecConfigs.size)
            assertArrayEquals(spsA + ppsA, inBandBackend.submittedCodecConfigs[1])
            val postFlushRender = inBandDecoder.drainOutputForSeek(audioClockUs = 60_042_708L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, postFlushRender.kind)
            assertEquals(60_042_708L, postFlushRender.ptsUs)
            assertEquals(2L, postFlushRender.epoch)
        } finally {
            inBandDecoder.close()
        }

        lateinit var concatBackend: FakeCodec2VideoBackend
        val concatDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                    concatBackend = it
                }
            }
        )
        try {
            assertTrue(
                concatDecoder.configure(
                    codecName = "h264",
                    videoWidth = 1280,
                    videoHeight = 720,
                    annexBCsd = spsA + ppsA,
                    outputSurface = surface,
                    owner = SurfaceOwnerKind.WINDOW,
                    initialEpoch = 1L
                )
            )
            val seg0Key = spsA + ppsA + idrSlice
            val direct0 = ByteBuffer.allocateDirect(seg0Key.size).apply { put(seg0Key); flip() }
            assertEquals(
                VideoQueueOutcome.QUEUED,
                concatDecoder.queueDirectBuffer(direct0, seg0Key.size, ptsUs = 20_000_000L, isKeyframe = true, epoch = 1L)
            )
            val directB = ByteBuffer.allocateDirect(bSlice.size).apply { put(bSlice); flip() }
            assertEquals(
                VideoQueueOutcome.QUEUED,
                concatDecoder.queueDirectBuffer(directB, bSlice.size, ptsUs = 20_033_333L, isKeyframe = false, epoch = 1L)
            )
            assertEquals(0, concatBackend.submittedCodecConfigs.size)

            concatDecoder.flushForSeek(newEpoch = 2L)
            assertEquals(1, concatBackend.flushCount.get())

            val seg2ConcatKey = spsB + ppsB + idrSlice
            val directConcat = ByteBuffer.allocateDirect(seg2ConcatKey.size).apply { put(seg2ConcatKey); flip() }
            assertEquals(
                VideoQueueOutcome.QUEUED,
                concatDecoder.queueDirectBuffer(directConcat, seg2ConcatKey.size, ptsUs = 60_042_708L, isKeyframe = true, epoch = 2L)
            )
            assertEquals(1, concatBackend.submittedCodecConfigs.size)
            assertArrayEquals(spsB + ppsB, concatBackend.submittedCodecConfigs[0])
            val concatDrain = concatDecoder.drainOutputForSeek(audioClockUs = 60_042_708L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, concatDrain.kind)
            assertEquals(60_042_708L, concatDrain.ptsUs)
            assertEquals(2L, concatDrain.epoch)
        } finally {
            concatDecoder.close()
        }
    }

    @Test
    fun surfaceHandoffSuppressesDepartingBufferQueueRenderWithoutCountingDroppedFrames() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val windowSurface = allocateStubSurface()
        val stageSurface = allocateStubSurface()
        val ownership = SpatialSurfaceOwnershipMachine()
        lateinit var backend: FakeCodec2VideoBackend
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                    backend = it
                }
            }
        )
        try {
            assertTrue(
                decoder.configure(
                    codecName = "h264",
                    videoWidth = 1920,
                    videoHeight = 1080,
                    annexBCsd = sps + pps,
                    outputSurface = windowSurface,
                    owner = SurfaceOwnerKind.WINDOW,
                    initialEpoch = 5L
                )
            )
            assertTrue(decoder.queueInput(idr, 0, idr.size, ptsUs = 1_000_000L, isKeyframe = true, epoch = 5L))
            assertEquals(VideoDrainKind.RENDERED, decoder.drainOutputForSeek(audioClockUs = 1_000_000L, isPaused = false).kind)
            assertEquals(1L, decoder.decodedFrameCount)
            assertEquals(0L, decoder.droppedFrameCount)

            assertTrue(decoder.queueInput(idr, 0, idr.size, ptsUs = 1_060_000L, isKeyframe = true, epoch = 5L))
            val heldEarly = decoder.drainOutputForSeek(audioClockUs = 1_010_000L, isPaused = false)
            assertEquals(VideoDrainKind.EARLY_WAIT, heldEarly.kind)
            val suppressedBeforeHandoff = backend.suppressedBufferIndices.size
            val renderedBeforeHandoff = backend.renderedBufferIndices.size

            val handoffState = decoder.beginSurfaceHandoff(SurfaceOwnerKind.STAGE)
            assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, handoffState.phase)
            assertFalse(handoffState.canSubmitDecodedFrame)
            assertEquals(suppressedBeforeHandoff + 1, backend.suppressedBufferIndices.size)
            assertEquals(renderedBeforeHandoff, backend.renderedBufferIndices.size)
            assertEquals(0L, decoder.droppedFrameCount)

            assertTrue(decoder.queueInput(idr, 0, idr.size, ptsUs = 1_090_000L, isKeyframe = true, epoch = 5L))
            val drainedDuringHandoff = decoder.drainOutputForSeek(audioClockUs = 1_090_000L, isPaused = false)
            assertEquals(VideoDrainKind.NONE, drainedDuringHandoff.kind)
            assertEquals(suppressedBeforeHandoff + 2, backend.suppressedBufferIndices.size)
            assertEquals(renderedBeforeHandoff, backend.renderedBufferIndices.size)
            assertEquals(0L, decoder.droppedFrameCount)

            backend.enqueueReadyOutput(ptsUs = 999_999L)
            val staleDrain = decoder.drainOutputForSeek(audioClockUs = 1_090_000L, isPaused = false)
            assertEquals(VideoDrainKind.NONE, staleDrain.kind)
            assertEquals(1L, decoder.droppedFrameCount)

            assertTrue(decoder.switchSurface(owner = SurfaceOwnerKind.STAGE, newSurface = stageSurface))
            assertSame(stageSurface, backend.currentSurface)
            assertEquals(SurfaceOwnerKind.STAGE, ownership.currentState().activeOwner)
            assertEquals(SurfaceOwnershipPhase.ATTACHED, ownership.currentState().phase)
            assertTrue(ownership.currentState().canSubmitDecodedFrame)

            assertTrue(decoder.queueInput(idr, 0, idr.size, ptsUs = 1_120_000L, isKeyframe = true, epoch = 5L))
            val renderedOnStage = decoder.drainOutputForSeek(audioClockUs = 1_120_000L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, renderedOnStage.kind)
            assertEquals(2L, decoder.decodedFrameCount)
            assertEquals(1L, decoder.droppedFrameCount)

            val cancelledHandoff = run {
                decoder.beginSurfaceHandoff(SurfaceOwnerKind.WINDOW)
                decoder.cancelSurfaceHandoff()
            }
            assertEquals(SurfaceOwnershipPhase.ATTACHED, cancelledHandoff.phase)
            assertEquals(SurfaceOwnerKind.STAGE, cancelledHandoff.activeOwner)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun controllerCoalesces15xBurstSeeksAndSettlesSeekInProgressAndSurfaceHandoff() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val bFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x01, 0x9A.toByte(), 0x22)

        val windowSurface = allocateStubSurface()
        val stageSurface = allocateStubSurface()
        val ownership = SpatialSurfaceOwnershipMachine()
        val codecHolder = AtomicReference<FakeCodec2VideoBackend?>(null)
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                    codecHolder.set(it)
                }
            }
        )

        val seekCalls = CopyOnWriteArrayList<Pair<Long, Long>>()
        val slowFirstSeek = AtomicBoolean(true)
        val fakeDemux = object : FfmpegDemuxBackend {
            private val lock = Any()
            private var currentEpoch = 1L
            private var cursorPtsUs = 0L
            private var packetIndexInEpoch = 0

            override fun probe(): NativeMediaProbe {
                return NativeMediaProbe(
                    containerFormat = "mov,mp4",
                    durationUs = 120_064_000L,
                    defaultVideoStreamIndex = 0,
                    streams = listOf(
                        NativeStreamInfo(
                            index = 0,
                            category = "VIDEO",
                            codecName = "h264",
                            width = 1280,
                            height = 720,
                            fps = 30.0,
                            reorderDepth = 2
                        )
                    )
                )
            }

            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 0L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(0, 0, -1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit

            override fun seek(targetUs: Long, newEpoch: Long): Boolean {
                seekCalls.add(targetUs to newEpoch)
                if (slowFirstSeek.compareAndSet(true, false)) {
                    Thread.sleep(35L)
                } else {
                    Thread.sleep(2L)
                }
                synchronized(lock) {
                    currentEpoch = newEpoch
                    cursorPtsUs = targetUs
                    packetIndexInEpoch = 0
                }
                return true
            }

            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
                Thread.sleep(2L)
                synchronized(lock) {
                    val isKey = packetIndexInEpoch == 0
                    val payload = if (isKey) (sps + pps + idr) else bFrame
                    val pts = cursorPtsUs + packetIndexInEpoch * 33_333L
                    packetIndexInEpoch++
                    directBuffer.clear()
                    directBuffer.put(payload)
                    directBuffer.flip()
                    return NativeVideoPacketMeta(
                        status = NativePacketStatus.SAMPLE,
                        size = payload.size,
                        ptsUs = pts,
                        dtsUs = pts,
                        durationUs = 33_333L,
                        isKeyframe = isKey,
                        epoch = currentEpoch
                    )
                }
            }

            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
                return NativeAudioFrameMeta(NativePacketStatus.EOF, 0, 0L, 0, 0, 0L)
            }

            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta {
                return NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 0L)
            }

            override fun interrupt() = Unit
            override fun close() = Unit
        }

        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, windowSurface)
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://concat-120s.mp4", autoPlay = true))

            val startupDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < startupDeadline && controller.liveSnapshot().decodedVideoFrames < 2L) {
                Thread.sleep(10L)
            }
            assertTrue(controller.liveSnapshot().decodedVideoFrames >= 2L)

            val burstTargetsUs = longArrayOf(
                20_000_000L, 60_000_000L, 15_000_000L, 90_060_000L, 5_000_000L,
                45_000_000L, 30_020_000L, 75_000_000L, 10_000_000L, 105_000_000L,
                25_000_000L, 55_000_000L, 85_000_000L, 35_000_000L, 60_042_708L
            )
            for (target in burstTargetsUs) {
                assertTrue(controller.seek(target))
                Thread.sleep(1L)
            }
            val finalEpoch = controller.snapshot.value.epoch

            val settleDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < settleDeadline) {
                val snap = controller.snapshot.value
                if (!snap.isSeekInProgress && snap.epoch == finalEpoch && snap.displayedPtsUs >= 60_042_708L) {
                    break
                }
                Thread.sleep(10L)
            }
            val settled = controller.snapshot.value
            assertFalse("burst seek left isSeekInProgress=true", settled.isSeekInProgress)
            assertEquals(finalEpoch, settled.epoch)
            assertTrue("expected displayedPtsUs >= 60042708, got ${settled.displayedPtsUs}", settled.displayedPtsUs >= 60_042_708L)
            assertTrue("expected coalescing to execute fewer than 15 demux seeks, executed ${seekCalls.size}", seekCalls.size < 15)
            assertTrue((codecHolder.get()?.flushCount?.get() ?: 0) >= 1)

            val droppedBeforeHandoff = controller.liveSnapshot().droppedVideoFrames
            val handoff = controller.beginSurfaceHandoff(SurfaceOwnerKind.STAGE)
            assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, handoff.phase)
            Thread.sleep(30L)
            assertEquals(droppedBeforeHandoff, controller.liveSnapshot().droppedVideoFrames)

            controller.attachOutputSurface(SurfaceOwnerKind.STAGE, stageSurface)
            val stageDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < stageDeadline && controller.snapshot.value.surfaceOwner != SurfaceOwnerKind.STAGE) {
                Thread.sleep(10L)
            }
            assertEquals(SurfaceOwnerKind.STAGE, controller.snapshot.value.surfaceOwner)
            assertEquals(droppedBeforeHandoff, controller.liveSnapshot().droppedVideoFrames)
        } finally {
            controller.close()
        }
    }

    @Test
    fun pausedSeekTrackerRejectsStaleEpochRenderAndEofWithoutWipingNewerSeek() {
        val tracker = PausedSeekTracker()
        tracker.activate(epoch = 28L, targetUs = 145_991_466L, internalRefresh = false)

        val staleRender = tracker.settleRenderedFrame(
            renderedEpoch = 27L,
            currentEpoch = 28L,
            hasPendingSeek = false,
            isPaused = true
        )
        assertFalse(staleRender.settled)
        assertTrue(tracker.isPending())
        assertEquals(145_991_466L, tracker.targetUsForDrain(isPaused = true, currentEpoch = 28L))

        val staleEof = tracker.handleVideoEof(
            eofEpoch = 27L,
            currentEpoch = 28L,
            hasPendingSeek = false,
            isPaused = true
        )
        assertEquals(PausedSeekEofAction.NONE, staleEof.first)
        assertTrue(tracker.isPending())

        val pendingBlocked = tracker.settleRenderedFrame(
            renderedEpoch = 28L,
            currentEpoch = 28L,
            hasPendingSeek = true,
            isPaused = true
        )
        assertFalse(pendingBlocked.settled)
        assertTrue(tracker.isPending())

        val matchingRender = tracker.settleRenderedFrame(
            renderedEpoch = 28L,
            currentEpoch = 28L,
            hasPendingSeek = false,
            isPaused = true
        )
        assertTrue(matchingRender.settled)
        assertEquals(145_991_466L, matchingRender.targetUs)
        assertFalse(matchingRender.internalRefresh)
        assertFalse(tracker.isPending())

        tracker.activate(epoch = 29L, targetUs = 140_000_000L, internalRefresh = false)
        val firstEof = tracker.handleVideoEof(
            eofEpoch = 29L,
            currentEpoch = 29L,
            hasPendingSeek = false,
            isPaused = true
        )
        assertEquals(PausedSeekEofAction.ENABLE_FORCE_DRAIN, firstEof.first)
        assertEquals(Long.MIN_VALUE, tracker.targetUsForDrain(isPaused = true, currentEpoch = 29L))
        assertTrue(tracker.isPending())

        val secondEof = tracker.handleVideoEof(
            eofEpoch = 29L,
            currentEpoch = 29L,
            hasPendingSeek = false,
            isPaused = true
        )
        assertEquals(PausedSeekEofAction.COMPLETE_EOF, secondEof.first)
        assertEquals(140_000_000L, secondEof.second)
        assertFalse(tracker.isPending())
    }

    @Test
    fun controllerSettlesConsecutiveBackwardPausedSeeksWithoutDeadlock() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val bFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x01, 0x9A.toByte(), 0x22)

        val windowSurface = allocateStubSurface()
        val ownership = SpatialSurfaceOwnershipMachine()
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                }
            }
        )

        val fakeDemux = object : FfmpegDemuxBackend {
            private val lock = Any()
            private var currentEpoch = 1L
            private var cursorPtsUs = 180_000_000L
            private var packetIndexInEpoch = 0

            override fun probe(): NativeMediaProbe {
                return NativeMediaProbe(
                    containerFormat = "matroska,webm",
                    durationUs = 300_000_000L,
                    defaultVideoStreamIndex = 0,
                    streams = listOf(
                        NativeStreamInfo(
                            index = 0,
                            category = "VIDEO",
                            codecName = "h264",
                            width = 1280,
                            height = 720,
                            fps = 24.0,
                            reorderDepth = 2
                        )
                    )
                )
            }

            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 0L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(0, 0, -1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit

            override fun seek(targetUs: Long, newEpoch: Long): Boolean {
                Thread.sleep(3L)
                synchronized(lock) {
                    currentEpoch = newEpoch
                    cursorPtsUs = (targetUs - 200_000L).coerceAtLeast(0L)
                    packetIndexInEpoch = 0
                }
                return true
            }

            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
                Thread.sleep(1L)
                synchronized(lock) {
                    val isKey = packetIndexInEpoch == 0
                    val payload = if (isKey) (sps + pps + idr) else bFrame
                    val pts = cursorPtsUs + packetIndexInEpoch * 41_667L
                    packetIndexInEpoch++
                    directBuffer.clear()
                    directBuffer.put(payload)
                    directBuffer.flip()
                    return NativeVideoPacketMeta(
                        status = NativePacketStatus.SAMPLE,
                        size = payload.size,
                        ptsUs = pts,
                        dtsUs = pts,
                        durationUs = 41_667L,
                        isKeyframe = isKey,
                        epoch = currentEpoch
                    )
                }
            }

            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
                return NativeAudioFrameMeta(NativePacketStatus.EOF, 0, 0L, 0, 0, 0L)
            }

            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta {
                return NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 0L)
            }

            override fun interrupt() = Unit
            override fun close() = Unit
        }

        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, windowSurface)
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://precision-backward.mkv", autoPlay = false))

            val initialDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < initialDeadline && controller.liveSnapshot().decodedVideoFrames < 1L) {
                Thread.sleep(10L)
            }
            assertTrue(controller.liveSnapshot().decodedVideoFrames >= 1L)

            var targetUs = 160_000_000L
            for (step in 0 until 25) {
                targetUs -= 1_500_000L
                assertTrue(controller.seek(targetUs, afterBehavior = PlaybackSeekAfterBehavior.PAUSE))
                Thread.sleep((step % 7).toLong() * 3L)
            }
            val finalEpoch = controller.snapshot.value.epoch
            val finalTargetUs = targetUs

            val settleDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < settleDeadline) {
                val snap = controller.snapshot.value
                if (!snap.isSeekInProgress && snap.epoch == finalEpoch) {
                    break
                }
                Thread.sleep(10L)
            }
            val settled = controller.snapshot.value
            assertFalse("consecutive backward paused seeks stranded isSeekInProgress=true", settled.isSeekInProgress)
            assertEquals(PlaybackPipelineStatus.PAUSED, settled.status)
            assertEquals(finalEpoch, settled.epoch)
            assertTrue(
                "expected displayedPtsUs near $finalTargetUs, got ${settled.displayedPtsUs}",
                settled.displayedPtsUs in (finalTargetUs - 50_000L)..(finalTargetUs + 150_000L)
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun decoderPacesSurfaceSubmissionsAndDropsLateBurstFramesByWallClock() {
        val ownership = SpatialSurfaceOwnershipMachine()
        val nowNs = AtomicLong(1_000_000_000L)
        val renderedPts = mutableListOf<Long>()
        val droppedIndices = mutableListOf<Int>()
        val outputQueue = ArrayDeque<DequeuedCodecOutput>()
        val fakeBackend = object : VideoCodecBackend {
            override val name: String = "fake.hevc.decoder"
            override fun setOutputSurface(surface: Surface) = Unit
            override fun flush() = outputQueue.clear()
            override fun dequeueInputBuffer(timeoutUs: Long): Int = 0
            override fun getInputBuffer(index: Int): ByteBuffer = ByteBuffer.allocateDirect(256)
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
                outputQueue.addLast(DequeuedCodecOutput(index = outputQueue.size, presentationTimeUs = presentationTimeUs))
            }
            override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput {
                return outputQueue.removeFirstOrNull() ?: DequeuedCodecOutput(MediaCodec.INFO_TRY_AGAIN_LATER)
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                if (render) renderedPts.add(index.toLong()) else droppedIndices.add(index)
            }
            override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {
                renderedPts.add(renderTimestampNs)
            }
            override fun stop() = Unit
            override fun release() = Unit
        }
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, _, _ -> fakeBackend },
            clockNanos = { nowNs.get() }
        )
        val surface = allocateStubSurface()
        val sps = byteArrayOf(0, 0, 0, 1, 0x42, 0x01, 0x01)
        val pps = byteArrayOf(0, 0, 0, 1, 0x44, 0x01, 0x02)
        val frame = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x03)
        try {
            assertTrue(
                decoder.configure(
                    codecName = "hevc",
                    videoWidth = 1920,
                    videoHeight = 1080,
                    annexBCsd = sps + pps,
                    outputSurface = surface,
                    owner = SurfaceOwnerKind.WINDOW,
                    initialEpoch = 1L
                )
            )
            assertTrue(decoder.queueInput(sps + pps + frame, 0, (sps + pps + frame).size, 1_000_000L, true, 1L))
            val first = decoder.drainOutputForSeek(audioClockUs = 1_000_000L, isPaused = false, lowLatencyImmediate = true)
            assertEquals(VideoDrainKind.RENDERED, first.kind)
            assertEquals(1, renderedPts.size)

            assertEquals(12L, VideoPacketDeliveryPolicy.renderCadenceWaitMs(4_000_000L))
            assertEquals(0L, VideoPacketDeliveryPolicy.renderCadenceWaitMs(16_000_000L))

            nowNs.addAndGet(4_000_000L)
            assertTrue(decoder.queueInput(frame, 0, frame.size, 1_041_667L, false, 1L))
            val pausedTooSoon = decoder.drainOutputForSeek(audioClockUs = 1_041_667L, isPaused = true)
            assertEquals(VideoDrainKind.EARLY_WAIT, pausedTooSoon.kind)
            assertEquals(12L, pausedTooSoon.waitMs)
            assertEquals(1, renderedPts.size)
            assertEquals(0, droppedIndices.size)

            nowNs.addAndGet(12_000_000L)
            val pausedReady = decoder.drainOutputForSeek(audioClockUs = 1_041_667L, isPaused = true)
            assertEquals(VideoDrainKind.RENDERED, pausedReady.kind)
            assertEquals(2, renderedPts.size)

            nowNs.addAndGet(4_000_000L)
            assertTrue(decoder.queueInput(frame, 0, frame.size, 1_060_000L, false, 1L))
            val minorJitter = decoder.drainOutputForSeek(audioClockUs = 1_105_000L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, minorJitter.kind)
            assertEquals(3, renderedPts.size)
            assertEquals(0, droppedIndices.size)

            nowNs.addAndGet(4_000_000L)
            assertTrue(decoder.queueInput(frame, 0, frame.size, 1_083_333L, false, 1L))
            val catchupBurst = decoder.drainOutputForSeek(audioClockUs = 1_150_000L, isPaused = false)
            assertEquals(VideoDrainKind.NONE, catchupBurst.kind)
            assertEquals(1, droppedIndices.size)

            for (i in 0 until 3) {
                nowNs.addAndGet(10_000_000L)
                assertTrue(decoder.queueInput(frame, 0, frame.size, 1_125_000L + i * 41_667L, false, 1L))
                val late = decoder.drainOutputForSeek(audioClockUs = 1_800_000L, isPaused = false)
                assertEquals(VideoDrainKind.NONE, late.kind)
            }
            assertEquals(3, renderedPts.size)
            assertEquals(4, droppedIndices.size)

            nowNs.addAndGet(10_000_000L)
            assertTrue(decoder.queueInput(frame, 0, frame.size, 1_300_000L, false, 1L))
            val progressFrame = decoder.drainOutputForSeek(audioClockUs = 1_800_000L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, progressFrame.kind)
            assertEquals(4, renderedPts.size)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun scheduled60fpsRenderingDoesNotStallOnRenderCadenceWait() {
        val ownership = SpatialSurfaceOwnershipMachine()
        val nowNs = AtomicLong(2_000_000_000L)
        val scheduledTimestamps = mutableListOf<Long>()
        val immediateRenders = mutableListOf<Int>()
        val droppedIndices = mutableListOf<Int>()
        val outputQueue = ArrayDeque<DequeuedCodecOutput>()
        val fakeBackend = object : VideoCodecBackend {
            override val name: String = "fake.hevc.60fps.decoder"
            override fun setOutputSurface(surface: Surface) = Unit
            override fun flush() = outputQueue.clear()
            override fun dequeueInputBuffer(timeoutUs: Long): Int = 0
            override fun getInputBuffer(index: Int): ByteBuffer = ByteBuffer.allocateDirect(256)
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
                outputQueue.addLast(DequeuedCodecOutput(index = outputQueue.size, presentationTimeUs = presentationTimeUs))
            }
            override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput {
                return outputQueue.removeFirstOrNull() ?: DequeuedCodecOutput(MediaCodec.INFO_TRY_AGAIN_LATER)
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                if (render) immediateRenders.add(index) else droppedIndices.add(index)
            }
            override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {
                scheduledTimestamps.add(renderTimestampNs)
            }
            override fun stop() = Unit
            override fun release() = Unit
        }
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, _, _ -> fakeBackend },
            clockNanos = { nowNs.get() }
        )
        val surface = allocateStubSurface()
        val sps = byteArrayOf(0, 0, 0, 1, 0x42, 0x01, 0x01)
        val pps = byteArrayOf(0, 0, 0, 1, 0x44, 0x01, 0x02)
        val frame = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x03)
        try {
            assertTrue(
                decoder.configure(
                    codecName = "hevc",
                    videoWidth = 3840,
                    videoHeight = 2160,
                    annexBCsd = sps + pps,
                    outputSurface = surface,
                    owner = SurfaceOwnerKind.WINDOW,
                    initialEpoch = 1L,
                    videoBitDepth = 10
                )
            )
            assertTrue(decoder.queueInput(sps + pps + frame, 0, (sps + pps + frame).size, 0L, true, 1L))
            val first = decoder.drainOutputForSeek(audioClockUs = 0L, isPaused = false)
            assertEquals(VideoDrainKind.RENDERED, first.kind)
            assertEquals(1, immediateRenders.size)

            val jitteredIntervalsNs = longArrayOf(
                14_000_000L,
                15_000_000L,
                15_500_000L,
                14_500_000L,
                16_000_000L,
                14_200_000L
            )
            var ptsUs = 0L
            for (intervalNs in jitteredIntervalsNs) {
                nowNs.addAndGet(intervalNs)
                ptsUs += 16_683L
                assertTrue(decoder.queueInput(frame, 0, frame.size, ptsUs, false, 1L))
                val res = decoder.drainOutputForSeek(audioClockUs = ptsUs, isPaused = false)
                assertEquals(VideoDrainKind.RENDERED, res.kind)
                assertEquals(0L, res.waitMs)
            }
            assertEquals(jitteredIntervalsNs.size, scheduledTimestamps.size)
            assertEquals(0, droppedIndices.size)
            assertEquals(0L, decoder.droppedFrameCount)

            nowNs.addAndGet(4_000_000L)
            ptsUs += 16_683L
            assertTrue(decoder.queueInput(frame, 0, frame.size, ptsUs, false, 1L))
            val immediate = decoder.drainOutputForSeek(
                audioClockUs = ptsUs,
                isPaused = false,
                lowLatencyImmediate = true
            )
            assertEquals(VideoDrainKind.RENDERED, immediate.kind)
            assertEquals(2, immediateRenders.size)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun startCodecRetriesHardwareWithoutSdrToneMappingBeforeSoftwareAndFiltersSecureAliases() {
        val surface = allocateStubSurface()
        val attempts = mutableListOf<Triple<String?, String, Boolean>>()
        val candidates = listOf(
            VideoCodecCandidate(
                name = "c2.qti.hevc.decoder.secure",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = true
            ),
            VideoCodecCandidate(
                name = "c2.drm.hevc.decoder",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = true
            ),
            VideoCodecCandidate(
                name = "c2.qti.hevc.decoder",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = false
            ),
            VideoCodecCandidate(
                name = "c2.qti.hevc.decoder",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = false
            ),
            VideoCodecCandidate(
                name = "c2.android.hevc.decoder",
                isHardwareAccelerated = false,
                supportsRequiredBitDepth = true,
                isSecure = false
            )
        )
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> candidates },
            testCandidateStarter = { codecName, mime, _, requestSdrToneMapping ->
                attempts.add(Triple(codecName, mime, requestSdrToneMapping))
                if (codecName == "c2.qti.hevc.decoder" && !requestSdrToneMapping) {
                    FakeCodec2VideoBackend(name = codecName)
                } else {
                    null
                }
            }
        )
        try {
            val configured = decoder.configure(
                codecName = "dvh1",
                videoWidth = 3840,
                videoHeight = 2160,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                requestSdrToneMapping = true,
                videoColorTransfer = "smpte2084",
                videoColorPrimaries = "bt2020"
            )
            assertTrue(configured)
            assertEquals("c2.qti.hevc.decoder", decoder.currentCodecName())
            assertEquals(
                listOf(
                    Triple("c2.qti.hevc.decoder", "video/hevc", true),
                    Triple("c2.qti.hevc.decoder", "video/hevc", false)
                ),
                attempts
            )
        } finally {
            decoder.close()
        }

        val fallbackAttempts = mutableListOf<Triple<String?, String, Boolean>>()
        val fallbackDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> candidates },
            testCandidateStarter = { codecName, mime, _, requestSdrToneMapping ->
                fallbackAttempts.add(Triple(codecName, mime, requestSdrToneMapping))
                if (codecName == "c2.android.hevc.decoder" && !requestSdrToneMapping) {
                    FakeCodec2VideoBackend(name = codecName)
                } else {
                    null
                }
            }
        )
        try {
            val configured = fallbackDecoder.configure(
                codecName = "hevc",
                videoWidth = 3840,
                videoHeight = 2160,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                requestSdrToneMapping = true
            )
            assertTrue(configured)
            assertEquals("c2.android.hevc.decoder", fallbackDecoder.currentCodecName())
            assertEquals(
                listOf(
                    Triple("c2.qti.hevc.decoder", "video/hevc", true),
                    Triple("c2.qti.hevc.decoder", "video/hevc", false),
                    Triple("c2.android.hevc.decoder", "video/hevc", true),
                    Triple("c2.android.hevc.decoder", "video/hevc", false)
                ),
                fallbackAttempts
            )
        } finally {
            fallbackDecoder.close()
        }

        val noSurfaceAttempts = mutableListOf<Triple<String?, String, Boolean>>()
        val noSurfaceDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> candidates },
            testCandidateStarter = { codecName, mime, _, requestSdrToneMapping ->
                noSurfaceAttempts.add(Triple(codecName, mime, requestSdrToneMapping))
                if (codecName == "c2.qti.hevc.decoder") {
                    FakeCodec2VideoBackend(name = codecName)
                } else {
                    null
                }
            }
        )
        try {
            val configured = noSurfaceDecoder.configure(
                codecName = "hevc",
                videoWidth = 3840,
                videoHeight = 2160,
                annexBCsd = null,
                outputSurface = null,
                owner = SurfaceOwnerKind.NONE,
                videoBitDepth = 10,
                requestSdrToneMapping = true
            )
            assertTrue(configured)
            assertEquals(
                listOf(Triple("c2.qti.hevc.decoder", "video/hevc", false)),
                noSurfaceAttempts
            )
        } finally {
            noSurfaceDecoder.close()
        }
    }

    @Test
    fun audioTrackClockAnchorsUnanchoredSeekClockAndRejectsStaleEpoch() {
        val output = AudioTrackClockOutput()
        try {
            output.flushForSeek(targetUs = 920_000_000L, keepPaused = true, epoch = 5L)
            assertEquals(920_000_000L, output.currentClockUs())
            assertFalse(output.anchorClockIfUnanchored(positionUs = 916_000_000L, keepPaused = true, epoch = 4L))
            assertEquals(920_000_000L, output.currentClockUs())
            assertTrue(output.anchorClockIfUnanchored(positionUs = 916_000_000L, keepPaused = true, epoch = 5L))
            assertEquals(916_000_000L, output.currentClockUs())
        } finally {
            output.close()
        }
    }

    @Test
    fun probeDeviceDecoderSupportReturnsTrueOnlyWhenCodecAcceptsDimensionsAndReleasesProbe() {
        val releasedCount = AtomicInteger(0)
        val decodersBefore = MediaCodecVideoDecoder.activeVideoDecoderCount()
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = { mime, width, height, _, _ ->
                if (mime == "video/av01" && width <= 4096 && height <= 4096) {
                    object : VideoCodecBackend {
                        override val name: String = "fake.av1.decoder"
                        override fun setOutputSurface(surface: Surface) = Unit
                        override fun flush() = Unit
                        override fun dequeueInputBuffer(timeoutUs: Long): Int = -1
                        override fun getInputBuffer(index: Int): ByteBuffer? = null
                        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) = Unit
                        override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput =
                            DequeuedCodecOutput(MediaCodec.INFO_TRY_AGAIN_LATER)
                        override fun releaseOutputBuffer(index: Int, render: Boolean) = Unit
                        override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) = Unit
                        override fun stop() = Unit
                        override fun release() {
                            releasedCount.incrementAndGet()
                        }
                    }
                } else {
                    null
                }
            }
        )
        try {
            assertFalse(decoder.probeDeviceDecoderSupport("av1", 7680, 3840))
            assertFalse(decoder.probeDeviceDecoderSupport("prores", 1920, 1080))
            assertTrue(decoder.probeDeviceDecoderSupport("av1", 3840, 2160))
            assertEquals(1, releasedCount.get())
            assertEquals(decodersBefore, MediaCodecVideoDecoder.activeVideoDecoderCount())
        } finally {
            decoder.close()
        }
    }

    @Test
    fun controllerFinishOpenFailsCleanlyWithoutClobberingWhenDecoderUnavailableWithOrWithoutSurface() {
        fun makeAv1Demux(closedFlag: AtomicBoolean): FfmpegDemuxBackend = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "mov,mp4",
                durationUs = 60_000_000L,
                defaultVideoStreamIndex = 0,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "VIDEO",
                        codecName = "av1",
                        width = 7680,
                        height = 3840,
                        fps = 30.0
                    ),
                    NativeStreamInfo(
                        index = 1,
                        category = "AUDIO",
                        codecName = "aac",
                        sampleRate = 48_000,
                        channels = 2
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray? = null
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 1L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(48_000, 2, 1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta =
                NativeVideoPacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, 0L, false, 1L)
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta =
                NativeAudioFrameMeta(NativePacketStatus.EOF, 0, 0L, 0, 0, 1L)
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() = Unit
            override fun close() {
                closedFlag.set(true)
            }
        }

        val decodersBefore = MediaCodecVideoDecoder.activeVideoDecoderCount()
        val ownershipNoSurface = SpatialSurfaceOwnershipMachine()
        val decoderNoSurface = MediaCodecVideoDecoder(
            ownershipMachine = ownershipNoSurface,
            testBackendStarter = { _, _, _, _, _ -> null }
        )
        val controllerNoSurface = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownershipNoSurface,
            videoDecoder = decoderNoSurface
        )
        try {
            val closedNoSurface = AtomicBoolean(false)
            val opened = controllerNoSurface.openDemuxBackendForTesting(
                makeAv1Demux(closedNoSurface),
                "test://insta360.mp4",
                autoPlay = true
            )
            assertFalse(opened)
            assertTrue(closedNoSurface.get())
            val snap = controllerNoSurface.snapshot.value
            assertEquals(PlaybackPipelineStatus.FAILED, snap.status)
            assertEquals(PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE, snap.failureKind)
            assertTrue(snap.lastError.orEmpty().contains("7680x3840"))
            assertFalse(snap.isOpening)
            assertEquals(decodersBefore, MediaCodecVideoDecoder.activeVideoDecoderCount())
        } finally {
            controllerNoSurface.close()
        }

        val ownershipWithSurface = SpatialSurfaceOwnershipMachine()
        val decoderWithSurface = MediaCodecVideoDecoder(
            ownershipMachine = ownershipWithSurface,
            testBackendStarter = { _, _, _, _, _ -> null }
        )
        val controllerWithSurface = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownershipWithSurface,
            videoDecoder = decoderWithSurface
        )
        try {
            controllerWithSurface.attachOutputSurface(SurfaceOwnerKind.WINDOW, allocateStubSurface())
            val closedWithSurface = AtomicBoolean(false)
            val opened = controllerWithSurface.openDemuxBackendForTesting(
                makeAv1Demux(closedWithSurface),
                "test://insta360.mp4",
                autoPlay = true
            )
            assertFalse(opened)
            assertTrue(closedWithSurface.get())
            val snap = controllerWithSurface.snapshot.value
            assertEquals(PlaybackPipelineStatus.FAILED, snap.status)
            assertEquals(PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE, snap.failureKind)
            assertTrue(snap.lastError.orEmpty().contains("av1"))
            assertFalse(snap.isOpening)
            assertEquals(decodersBefore, MediaCodecVideoDecoder.activeVideoDecoderCount())
        } finally {
            controllerWithSurface.close()
        }
    }

    @Test
    fun runtimeConsecutiveCodecErrorsTriggerFatalVideoDecodeFailedAndReleaseDecoder() {
        val decodersBefore = MediaCodecVideoDecoder.activeVideoDecoderCount()
        val released = AtomicBoolean(false)
        val ownership = SpatialSurfaceOwnershipMachine()
        val failingBackend = object : VideoCodecBackend {
            override val name: String = "fake.failing.av1"
            override fun setOutputSurface(surface: Surface) = Unit
            override fun flush() = Unit
            override fun dequeueInputBuffer(timeoutUs: Long): Int = 0
            override fun getInputBuffer(index: Int): ByteBuffer = ByteBuffer.allocateDirect(256)
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
                throw IllegalStateException("codec queue fault")
            }
            override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput {
                throw IllegalStateException("codec drain fault")
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) = Unit
            override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) = Unit
            override fun stop() = Unit
            override fun release() {
                released.set(true)
            }
        }
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, _, _ -> failingBackend }
        )
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val fakeDemux = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "mov,mp4",
                durationUs = 60_000_000L,
                defaultVideoStreamIndex = 0,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "VIDEO",
                        codecName = "h264",
                        width = 1920,
                        height = 1080,
                        fps = 30.0
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 0L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(0, 0, -1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
                val payload = sps + pps + idr
                directBuffer.clear()
                directBuffer.put(payload)
                directBuffer.flip()
                return NativeVideoPacketMeta(
                    status = NativePacketStatus.SAMPLE,
                    size = payload.size,
                    ptsUs = 0L,
                    dtsUs = 0L,
                    durationUs = 33_333L,
                    isKeyframe = true,
                    epoch = 1L
                )
            }
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta =
                NativeAudioFrameMeta(NativePacketStatus.EOF, 0, 0L, 0, 0, 1L)
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() = Unit
            override fun close() = Unit
        }
        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, allocateStubSurface())
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://fault.mp4", autoPlay = true))
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline &&
                controller.snapshot.value.status != PlaybackPipelineStatus.FAILED
            ) {
                Thread.sleep(10L)
            }
            val snap = controller.snapshot.value
            assertEquals(PlaybackPipelineStatus.FAILED, snap.status)
            assertEquals(PlaybackFailureKind.VIDEO_DECODE_FAILED, snap.failureKind)
            assertTrue(snap.lastError.orEmpty().contains("fake.failing.av1"))
            assertTrue(released.get())
            assertEquals(decodersBefore, MediaCodecVideoDecoder.activeVideoDecoderCount())
        } finally {
            controller.close()
        }
    }

    @Test
    fun controllerGatesAudioUntilFirstVideoFrameAndPreventsClockJump() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x01, 0x9A.toByte(), 0x22)

        val ownership = SpatialSurfaceOwnershipMachine()
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                }
            }
        )
        val releaseVideoGate = CountDownLatch(1)
        val audioDecodeCalls = AtomicInteger(0)
        val videoIndex = AtomicInteger(0)
        val audioIndex = AtomicInteger(0)

        val fakeDemux = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "mov,mp4",
                durationUs = 60_000_000L,
                defaultVideoStreamIndex = 0,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "VIDEO",
                        codecName = "h264",
                        width = 3840,
                        height = 2160,
                        fps = 30.0
                    ),
                    NativeStreamInfo(
                        index = 1,
                        category = "AUDIO",
                        codecName = "aac",
                        sampleRate = 48_000,
                        channels = 2
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 1L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(48_000, 2, 1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
                releaseVideoGate.await(5, TimeUnit.SECONDS)
                val idx = videoIndex.getAndIncrement()
                val payload = if (idx == 0) (sps + pps + idr) else pFrame
                directBuffer.clear()
                directBuffer.put(payload)
                directBuffer.flip()
                Thread.sleep(16L)
                return NativeVideoPacketMeta(
                    status = NativePacketStatus.SAMPLE,
                    size = payload.size,
                    ptsUs = idx * 33_333L,
                    dtsUs = idx * 33_333L,
                    durationUs = 33_333L,
                    isKeyframe = idx == 0,
                    epoch = 1L
                )
            }
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
                audioDecodeCalls.incrementAndGet()
                val idx = audioIndex.getAndIncrement()
                directBuffer.clear()
                val bytes = 4096
                for (i in 0 until bytes) directBuffer.put(0)
                directBuffer.flip()
                Thread.sleep(10L)
                return NativeAudioFrameMeta(
                    status = NativePacketStatus.SAMPLE,
                    byteCount = bytes,
                    ptsUs = idx * 21_333L,
                    sampleRate = 48_000,
                    channels = 2,
                    epoch = 1L
                )
            }
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() {
                releaseVideoGate.countDown()
            }
            override fun close() {
                releaseVideoGate.countDown()
            }
        }

        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, allocateStubSurface())
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://hevc8k.mp4", autoPlay = true))

            Thread.sleep(220L)
            val duringOpening = controller.liveSnapshot()
            assertTrue(duringOpening.isOpening)
            assertEquals(0L, duringOpening.decodedVideoFrames)
            assertEquals(0, audioDecodeCalls.get())
            assertEquals(0L, duringOpening.audioClockUs)

            releaseVideoGate.countDown()
            val frameDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < frameDeadline &&
                (controller.snapshot.value.isOpening || audioDecodeCalls.get() == 0)
            ) {
                Thread.sleep(10L)
            }
            val afterFirstFrame = controller.snapshot.value
            assertFalse(afterFirstFrame.isOpening)
            assertTrue(afterFirstFrame.decodedVideoFrames >= 1L)
            assertTrue("Expected audio decoding to start after first video frame", audioDecodeCalls.get() > 0)
            assertTrue(
                "Expected no first-frame clock jump lag, got ${afterFirstFrame.deliveryLagMs}ms",
                afterFirstFrame.deliveryLagMs < 250L
            )
            assertEquals(PlaybackPipelineStatus.RUNNING, afterFirstFrame.status)
        } finally {
            controller.close()
        }
    }

    @Test
    fun controllerAllowsAudioOnlyMediaToDecodeImmediatelyWithoutVideoGate() {
        val audioDecodeCalls = AtomicInteger(0)
        val audioOnlyDemux = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "flac",
                durationUs = 30_000_000L,
                defaultVideoStreamIndex = -1,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "AUDIO",
                        codecName = "flac",
                        sampleRate = 48_000,
                        channels = 2
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = false
            override fun getVideoAnnexBCsd(): ByteArray? = null
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 1L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(48_000, 2, 0)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta =
                NativeVideoPacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, 0L, false, 1L)
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
                val n = audioDecodeCalls.incrementAndGet()
                directBuffer.clear()
                directBuffer.putInt(0)
                directBuffer.flip()
                Thread.sleep(10L)
                return NativeAudioFrameMeta(
                    status = NativePacketStatus.SAMPLE,
                    byteCount = 4,
                    ptsUs = n * 20_000L,
                    sampleRate = 48_000,
                    channels = 2,
                    epoch = 1L
                )
            }
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() = Unit
            override fun close() = Unit
        }

        val controller = PlaybackSessionController(containerContext = null)
        try {
            assertTrue(controller.openDemuxBackendForTesting(audioOnlyDemux, "test://track.flac", autoPlay = true))
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && audioDecodeCalls.get() < 2) {
                Thread.sleep(10L)
            }
            assertFalse(controller.snapshot.value.isOpening)
            assertTrue("Expected audio-only media to decode immediately", audioDecodeCalls.get() >= 2)
        } finally {
            controller.close()
        }
    }

    @Test
    fun controllerFreezesAudioDuringStarvedAndRecoversCleanlyWhenFramesResume() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x01, 0x9A.toByte(), 0x22)

        val ownership = SpatialSurfaceOwnershipMachine()
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                }
            }
        )
        val stallVideo = AtomicBoolean(false)
        val videoIndex = AtomicInteger(0)
        val audioDecodeCalls = AtomicInteger(0)

        val fakeDemux = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "mov,mp4",
                durationUs = 60_000_000L,
                defaultVideoStreamIndex = 0,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "VIDEO",
                        codecName = "h264",
                        width = 1920,
                        height = 1080,
                        fps = 24.0
                    ),
                    NativeStreamInfo(
                        index = 1,
                        category = "AUDIO",
                        codecName = "aac",
                        sampleRate = 48_000,
                        channels = 2
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 1L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(48_000, 2, 1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
                while (stallVideo.get()) {
                    Thread.sleep(20L)
                }
                val idx = videoIndex.getAndIncrement()
                val payload = if (idx == 0) (sps + pps + idr) else pFrame
                directBuffer.clear()
                directBuffer.put(payload)
                directBuffer.flip()
                Thread.sleep(20L)
                return NativeVideoPacketMeta(
                    status = NativePacketStatus.SAMPLE,
                    size = payload.size,
                    ptsUs = idx * 41_667L,
                    dtsUs = idx * 41_667L,
                    durationUs = 41_667L,
                    isKeyframe = idx == 0,
                    epoch = 1L
                )
            }
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
                val n = audioDecodeCalls.incrementAndGet()
                directBuffer.clear()
                directBuffer.putInt(0)
                directBuffer.flip()
                Thread.sleep(20L)
                return NativeAudioFrameMeta(
                    status = NativePacketStatus.SAMPLE,
                    byteCount = 4,
                    ptsUs = n * 20_000L,
                    sampleRate = 48_000,
                    channels = 2,
                    epoch = 1L
                )
            }
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() {
                stallVideo.set(false)
            }
            override fun close() {
                stallVideo.set(false)
            }
        }

        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, allocateStubSurface())
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://stall-recover.mp4", autoPlay = true))

            val startDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < startDeadline &&
                (controller.snapshot.value.isOpening || controller.liveSnapshot().decodedVideoFrames < 2L)
            ) {
                Thread.sleep(10L)
            }
            assertFalse(controller.snapshot.value.isOpening)
            assertEquals(PlaybackPipelineStatus.RUNNING, controller.snapshot.value.status)

            stallVideo.set(true)
            val starvedDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < starvedDeadline &&
                controller.snapshot.value.status != PlaybackPipelineStatus.STARVED
            ) {
                Thread.sleep(25L)
            }
            assertEquals(PlaybackPipelineStatus.STARVED, controller.snapshot.value.status)
            assertTrue(controller.snapshot.value.isStarved)

            Thread.sleep(60L)
            val audioCallsWhileStarvedStart = audioDecodeCalls.get()
            Thread.sleep(160L)
            val audioCallsWhileStarvedEnd = audioDecodeCalls.get()
            assertEquals(
                "Expected audioJob to stay gated during STARVED",
                audioCallsWhileStarvedStart,
                audioCallsWhileStarvedEnd
            )

            stallVideo.set(false)
            val recoverDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < recoverDeadline &&
                (controller.snapshot.value.status != PlaybackPipelineStatus.RUNNING ||
                    audioDecodeCalls.get() <= audioCallsWhileStarvedEnd)
            ) {
                Thread.sleep(20L)
            }
            val recovered = controller.snapshot.value
            assertEquals(PlaybackPipelineStatus.RUNNING, recovered.status)
            assertFalse(recovered.isStarved)
            assertTrue(
                "Expected audioJob to resume after STARVED recovery",
                audioDecodeCalls.get() > audioCallsWhileStarvedEnd
            )
        } finally {
            stallVideo.set(false)
            controller.close()
        }
    }

    @Test
    fun metadataNaturalAspectRatioAndProbeParserRespectSampleAspectRatio() {
        val anamorphic = PlaybackMediaMetadata(
            width = 8192,
            height = 4096,
            pixelAspectRatioNum = 1,
            pixelAspectRatioDen = 4
        )
        assertEquals(0.5f, anamorphic.naturalAspectRatio, 0.001f)

        val square = PlaybackMediaMetadata(
            width = 1920,
            height = 1080,
            pixelAspectRatioNum = 1,
            pixelAspectRatioDen = 1
        )
        assertEquals(16f / 9f, square.naturalAspectRatio, 0.001f)

        val invalidSar = PlaybackMediaMetadata(
            width = 8192,
            height = 4096,
            pixelAspectRatioNum = 4,
            pixelAspectRatioDen = 0
        )
        assertEquals(2.0f, invalidSar.naturalAspectRatio, 0.001f)

        val parsed = NativeFfmpegJsonParser.parseProbe(
            """
            {
              "containerFormat": "mov,mp4,m4a,3gp,3g2,mj2",
              "durationUs": 10000000,
              "defaultVideoStreamIndex": 0,
              "streams": [
                {"index":0,"category":"VIDEO","codecName":"hevc","width":8192,"height":4096,"sarNum":1,"sarDen":4,"fps":60.0,"projectionKind":"vr180","viewPackingKind":"top_and_bottom"},
                {"index":1,"category":"VIDEO","codecName":"h264","width":1920,"height":1080,"fps":24.0}
              ]
            }
            """.trimIndent()
        )
        assertEquals(2, parsed.videoStreams.size)
        assertEquals(1, parsed.videoStreams[0].sarNum)
        assertEquals(4, parsed.videoStreams[0].sarDen)
        assertEquals(1, parsed.videoStreams[1].sarNum)
        assertEquals(1, parsed.videoStreams[1].sarDen)
    }

    @Test
    fun nativeDolbyVisionFailureInvokesFallbackAndStartsBaseLayerHardwareDecoder() {
        val surface = allocateStubSurface()
        val rawDvCsd = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x7C, 0x01)
        val strippedCsd = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C, 0x01)
        val attempts = mutableListOf<Triple<String?, String, Boolean>>()
        val fallbackCalls = AtomicInteger(0)
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { mime, _ ->
                if (mime == "video/dolby-vision") {
                    listOf(
                        VideoCodecCandidate(
                            name = "c2.qti.dv.decoder",
                            isHardwareAccelerated = true,
                            supportsRequiredBitDepth = true,
                            isSecure = false
                        ),
                        VideoCodecCandidate(
                            name = "c2.android.dv.decoder",
                            isHardwareAccelerated = false,
                            supportsRequiredBitDepth = true,
                            isSecure = false
                        )
                    )
                } else {
                    listOf(
                        VideoCodecCandidate(
                            name = "c2.qti.hevc.decoder",
                            isHardwareAccelerated = true,
                            supportsRequiredBitDepth = true,
                            isSecure = false
                        ),
                        VideoCodecCandidate(
                            name = "c2.android.hevc.decoder",
                            isHardwareAccelerated = false,
                            supportsRequiredBitDepth = true,
                            isSecure = false
                        )
                    )
                }
            },
            testCandidateStarter = { codecName, mime, _, requestSdrToneMapping ->
                attempts.add(Triple(codecName, mime, requestSdrToneMapping))
                if (mime == "video/hevc" && codecName == "c2.qti.hevc.decoder") {
                    FakeCodec2VideoBackend(name = codecName)
                } else {
                    null
                }
            }
        )
        try {
            val configured = decoder.configure(
                codecName = "hevc",
                videoWidth = 3840,
                videoHeight = 2160,
                annexBCsd = rawDvCsd,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                requestSdrToneMapping = false,
                preferredMimeOverride = "video/dolby-vision",
                dolbyVisionProfile = 5,
                dolbyVisionLevel = 6,
                onNativeDolbyVisionFallback = {
                    fallbackCalls.incrementAndGet()
                    strippedCsd to true
                }
            )
            assertTrue(configured)
            assertEquals(1, fallbackCalls.get())
            assertEquals("c2.qti.hevc.decoder", decoder.currentCodecName())
            assertTrue(decoder.isIptPqc2ShaderEnabled())
            assertArrayEquals(strippedCsd, decoder.currentAnnexBCsdForTesting())
            assertEquals(
                listOf(
                    Triple("c2.qti.dv.decoder", "video/dolby-vision", false),
                    Triple("c2.android.dv.decoder", "video/dolby-vision", false),
                    Triple("c2.qti.hevc.decoder", "video/hevc", false)
                ),
                attempts
            )
        } finally {
            decoder.close()
        }
    }

    @Test
    fun softwareTenBitCandidateRequestsSdrToneMappingWhileHardwareSkipsWhenSoftwareOnlyFlagSet() {
        val surface = allocateStubSurface()
        val attempts = mutableListOf<Triple<String?, String, Boolean>>()
        val candidates = listOf(
            VideoCodecCandidate(
                name = "c2.qti.hevc.decoder",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = false
            ),
            VideoCodecCandidate(
                name = "c2.android.hevc.decoder",
                isHardwareAccelerated = false,
                supportsRequiredBitDepth = true,
                isSecure = false
            )
        )
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> candidates },
            testCandidateStarter = { codecName, mime, _, requestSdrToneMapping ->
                attempts.add(Triple(codecName, mime, requestSdrToneMapping))
                if (codecName == "c2.android.hevc.decoder" && requestSdrToneMapping) {
                    FakeCodec2VideoBackend(name = codecName)
                } else {
                    null
                }
            }
        )
        try {
            val configured = decoder.configure(
                codecName = "hevc",
                videoWidth = 3840,
                videoHeight = 2160,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                requestSdrToneMapping = false,
                requestSdrToneMappingOnSoftwareDecoder = true,
                videoColorTransfer = "smpte2084",
                videoColorPrimaries = "bt2020"
            )
            assertTrue(configured)
            assertEquals("c2.android.hevc.decoder", decoder.currentCodecName())
            assertEquals(
                listOf(
                    Triple("c2.qti.hevc.decoder", "video/hevc", false),
                    Triple("c2.android.hevc.decoder", "video/hevc", true)
                ),
                attempts
            )
        } finally {
            decoder.close()
        }
    }

    @Test
    fun videoPictureFormatTreatsIptC2MatrixAsHdrAndControllerPublishesDynamicRangeMode() {
        val iptFormat = VideoPictureFormat(colorMatrix = "ipt-c2")
        assertTrue(iptFormat.isHdr)
        assertFalse(VideoPictureFormat(colorMatrix = "bt709").isHdr)

        val stripModeCalls = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x02)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xC1.toByte())
        val ownership = SpatialSurfaceOwnershipMachine()
        val decoder = MediaCodecVideoDecoder(
            ownershipMachine = ownership,
            testBackendStarter = { _, _, _, csd, outSurface ->
                FakeCodec2VideoBackend(name = "c2.qti.hevc.decoder", hasInitialFormatCsd = csd != null).also {
                    it.currentSurface = outSurface
                }
            }
        )
        val fakeDemux = object : FfmpegDemuxBackend {
            override fun probe(): NativeMediaProbe = NativeMediaProbe(
                containerFormat = "mov,mp4",
                durationUs = 30_000_000L,
                dolbyVisionProfile = 5,
                dolbyVisionLevel = 6,
                dolbyVisionCrossCompatibilityId = 0,
                dolbyVisionHasEnhancementLayer = false,
                dolbyVisionRpuPresent = true,
                dolbyVisionBlPresent = true,
                defaultVideoStreamIndex = 0,
                streams = listOf(
                    NativeStreamInfo(
                        index = 0,
                        category = "VIDEO",
                        codecName = "hevc",
                        codecTag = "dvh1",
                        width = 3840,
                        height = 2160,
                        bitsPerSample = 10,
                        fps = 24.0,
                        colorMatrix = "ipt-c2"
                    )
                )
            )
            override fun copyStreamExtradata(streamIndex: Int): ByteArray? = null
            override fun selectVideoStream(streamIndex: Int): Boolean = true
            override fun setHevcStripMode(stripRpuEl: Boolean, stripNonBaseLayers: Boolean) {
                stripModeCalls.add(stripRpuEl to stripNonBaseLayers)
            }
            override fun getVideoAnnexBCsd(): ByteArray = sps + pps
            override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long = 0L
            override fun audioOutputInfo(): NativeAudioOutputInfo = NativeAudioOutputInfo(0, 0, -1)
            override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long = 0L
            override fun releaseStream(streamIndex: Int, token: Long) = Unit
            override fun seek(targetUs: Long, newEpoch: Long): Boolean = true
            override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta =
                NativeVideoPacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, 0L, false, 1L)
            override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta =
                NativeAudioFrameMeta(NativePacketStatus.EOF, 0, 0L, 0, 0, 1L)
            override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta =
                NativeSubtitlePacketMeta(NativePacketStatus.EOF, 0, 0L, 0L, -1, 1L)
            override fun interrupt() = Unit
            override fun close() = Unit
        }
        val controller = PlaybackSessionController(
            containerContext = null,
            ownershipMachine = ownership,
            videoDecoder = decoder
        )
        try {
            controller.attachOutputSurface(SurfaceOwnerKind.WINDOW, allocateStubSurface())
            assertTrue(controller.openDemuxBackendForTesting(fakeDemux, "test://dv-p5.mp4", autoPlay = false))
            assertEquals(listOf(true to true), stripModeCalls.toList())
            assertEquals(
                DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK.name,
                controller.snapshot.value.dynamicRangeMode
            )
            assertTrue(decoder.isIptPqc2ShaderEnabled())
        } finally {
            controller.close()
        }
    }

    @Test
    fun softwareTenBitWithoutVulkanP010ConfiguresSurfaceNullImageBridgeWhileHardwareOrP010UsesSurface() {
        data class StartAttempt(
            val codecName: String?,
            val mime: String,
            val surface: Surface?,
            val requestSdrToneMapping: Boolean
        )

        val surface = allocateStubSurface()
        val swOnlyCandidates = listOf(
            VideoCodecCandidate(
                name = "c2.android.av1-dav1d.decoder",
                isHardwareAccelerated = false,
                supportsRequiredBitDepth = true,
                isSecure = false
            )
        )

        val swNoP010Attempts = mutableListOf<StartAttempt>()
        val swNoP010Decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> swOnlyCandidates },
            testCandidateStarter = { codecName, mime, targetSurface, requestSdrToneMapping ->
                swNoP010Attempts.add(StartAttempt(codecName, mime, targetSurface, requestSdrToneMapping))
                FakeCodec2VideoBackend(name = codecName ?: "default")
            }
        )
        try {
            val configured = swNoP010Decoder.configure(
                codecName = "av1",
                videoWidth = 1920,
                videoHeight = 1080,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                requestSdrToneMapping = false,
                requestSdrToneMappingOnSoftwareDecoder = true,
                videoColorTransfer = "smpte2084",
                videoColorPrimaries = "bt2020",
                videoColorRange = "tv",
                supportsVulkanP010Import = false
            )
            assertTrue(configured)
            assertTrue(swNoP010Decoder.isImageUploadBridgeActive())
            assertEquals(1, swNoP010Attempts.size)
            assertEquals("c2.android.av1-dav1d.decoder", swNoP010Attempts[0].codecName)
            assertNull(swNoP010Attempts[0].surface)
            assertFalse(swNoP010Attempts[0].requestSdrToneMapping)
        } finally {
            swNoP010Decoder.close()
        }

        val swWithP010Attempts = mutableListOf<StartAttempt>()
        val swWithP010Decoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> swOnlyCandidates },
            testCandidateStarter = { codecName, mime, targetSurface, requestSdrToneMapping ->
                swWithP010Attempts.add(StartAttempt(codecName, mime, targetSurface, requestSdrToneMapping))
                FakeCodec2VideoBackend(name = codecName ?: "default")
            }
        )
        try {
            val configured = swWithP010Decoder.configure(
                codecName = "av1",
                videoWidth = 1920,
                videoHeight = 1080,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                videoColorTransfer = "smpte2084",
                videoColorPrimaries = "bt2020",
                videoColorRange = "tv",
                supportsVulkanP010Import = true
            )
            assertTrue(configured)
            assertFalse(swWithP010Decoder.isImageUploadBridgeActive())
            assertEquals(1, swWithP010Attempts.size)
            assertSame(surface, swWithP010Attempts[0].surface)
        } finally {
            swWithP010Decoder.close()
        }

        val hwAndSwCandidates = listOf(
            VideoCodecCandidate(
                name = "c2.qti.av1.decoder",
                isHardwareAccelerated = true,
                supportsRequiredBitDepth = true,
                isSecure = false
            ),
            VideoCodecCandidate(
                name = "c2.android.av1-dav1d.decoder",
                isHardwareAccelerated = false,
                supportsRequiredBitDepth = true,
                isSecure = false
            )
        )
        val hwAttempts = mutableListOf<StartAttempt>()
        val hwDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> hwAndSwCandidates },
            testCandidateStarter = { codecName, mime, targetSurface, requestSdrToneMapping ->
                hwAttempts.add(StartAttempt(codecName, mime, targetSurface, requestSdrToneMapping))
                FakeCodec2VideoBackend(name = codecName ?: "default")
            }
        )
        try {
            val configured = hwDecoder.configure(
                codecName = "av1",
                videoWidth = 1920,
                videoHeight = 1080,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 10,
                videoColorTransfer = "smpte2084",
                videoColorPrimaries = "bt2020",
                videoColorRange = "tv",
                supportsVulkanP010Import = false
            )
            assertTrue(configured)
            assertFalse(hwDecoder.isImageUploadBridgeActive())
            assertEquals("c2.qti.av1.decoder", hwDecoder.currentCodecName())
            assertEquals(1, hwAttempts.size)
            assertSame(surface, hwAttempts[0].surface)
        } finally {
            hwDecoder.close()
        }

        val sw8BitAttempts = mutableListOf<StartAttempt>()
        val sw8BitDecoder = MediaCodecVideoDecoder(
            ownershipMachine = SpatialSurfaceOwnershipMachine(),
            testBackendStarter = null,
            testCandidateEnumerator = { _, _ -> swOnlyCandidates },
            testCandidateStarter = { codecName, mime, targetSurface, requestSdrToneMapping ->
                sw8BitAttempts.add(StartAttempt(codecName, mime, targetSurface, requestSdrToneMapping))
                FakeCodec2VideoBackend(name = codecName ?: "default")
            }
        )
        try {
            val configured = sw8BitDecoder.configure(
                codecName = "av1",
                videoWidth = 1920,
                videoHeight = 1080,
                annexBCsd = null,
                outputSurface = surface,
                owner = SurfaceOwnerKind.WINDOW,
                videoBitDepth = 8,
                supportsVulkanP010Import = false
            )
            assertTrue(configured)
            assertFalse(sw8BitDecoder.isImageUploadBridgeActive())
            assertEquals(1, sw8BitAttempts.size)
            assertSame(surface, sw8BitAttempts[0].surface)
        } finally {
            sw8BitDecoder.close()
        }
    }
}
