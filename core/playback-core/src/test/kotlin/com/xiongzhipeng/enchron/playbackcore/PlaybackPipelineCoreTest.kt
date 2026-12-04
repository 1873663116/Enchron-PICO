package com.xiongzhipeng.enchron.playbackcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals(SubtitleTrackOutcome.PRODUCING, sm.onFrameEvaluated(producedPixels = true, nowWallMs = 1000L))
        assertFalse(sm.shouldReevaluate(1050L))
        assertTrue(sm.shouldReevaluate(1100L))
        assertEquals(SubtitleTrackOutcome.PRODUCED_NOTHING, sm.onFrameEvaluated(producedPixels = false, nowWallMs = 1100L))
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
    fun mapsAllPicoSpaceProHardwareCodecMimesAndGuardsFallbackPolicy() {
        assertEquals("video/avc", VideoCodecMimeMapper.mimeForCodecName("h264"))
        assertEquals("video/hevc", VideoCodecMimeMapper.mimeForCodecName("hevc"))
        assertEquals("video/x-mvhevc", VideoCodecMimeMapper.mimeForCodecName("mvhevc"))
        assertEquals("video/av01", VideoCodecMimeMapper.mimeForCodecName("av1"))
        assertEquals("video/x-vnd.on2.vp9", VideoCodecMimeMapper.mimeForCodecName("vp9"))
        assertEquals("video/x-vnd.on2.vp8", VideoCodecMimeMapper.mimeForCodecName("vp8"))

        assertFalse(
            VideoCodecMimeMapper.shouldAttemptSoftwareFallback(
                activeCodecName = "c2.goldfish.hevc.decoder",
                decodedFrameCount = 0L,
                queuedPacketCount = 16L,
                fallbackAttempted = false
            )
        )
        assertTrue(
            VideoCodecMimeMapper.shouldAttemptSoftwareFallback(
                activeCodecName = "c2.goldfish.hevc.decoder",
                decodedFrameCount = 0L,
                queuedPacketCount = 48L,
                fallbackAttempted = false
            )
        )
        assertFalse(
            VideoCodecMimeMapper.shouldAttemptSoftwareFallback(
                activeCodecName = "c2.goldfish.hevc.decoder",
                decodedFrameCount = 1L,
                queuedPacketCount = 64L,
                fallbackAttempted = false
            )
        )
        assertFalse(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 4)))
        assertTrue(VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(listOf(1, 2)))

        assertTrue(
            VideoCodecMimeMapper.shouldUseSoftwareRgbaSurfaceBlit(
                isSoftwareOnly = true,
                isVendor = false,
                bitDepth = 10,
                preferSdrOutput = true
            )
        )
        assertFalse(
            VideoCodecMimeMapper.shouldUseSoftwareRgbaSurfaceBlit(
                isSoftwareOnly = false,
                isVendor = true,
                bitDepth = 10,
                preferSdrOutput = true
            )
        )
        assertFalse(
            VideoCodecMimeMapper.shouldUseSoftwareRgbaSurfaceBlit(
                isSoftwareOnly = true,
                isVendor = true,
                bitDepth = 10,
                preferSdrOutput = true
            )
        )
        assertFalse(
            VideoCodecMimeMapper.shouldUseSoftwareRgbaSurfaceBlit(
                isSoftwareOnly = true,
                isVendor = false,
                bitDepth = 8,
                preferSdrOutput = true
            )
        )
        assertFalse(
            VideoCodecMimeMapper.shouldUseSoftwareRgbaSurfaceBlit(
                isSoftwareOnly = true,
                isVendor = false,
                bitDepth = 10,
                preferSdrOutput = false
            )
        )
    }
}
