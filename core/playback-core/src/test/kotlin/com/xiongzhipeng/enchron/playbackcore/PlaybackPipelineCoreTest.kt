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
    fun resolvesProjectionAndPackingFromProbeAndSourceName() {
        val vr180 = VideoPictureFormat.resolveFromProbeAndSource(
            probeProjection = "rectangular",
            probeViewPacking = "mono",
            sourceIdentifier = "/sdcard/TestMedia/180_3D.mp4",
            width = 8192,
            height = 4096
        )
        assertEquals(VideoProjectionKind.VR180, vr180.projectionKind)
        assertEquals(VideoViewPackingKind.SIDE_BY_SIDE, vr180.viewPackingKind)
        assertEquals(180, vr180.horizontalFieldOfViewDegrees)

        val vr180Tb = VideoPictureFormat.resolveFromProbeAndSource(
            probeProjection = "rectangular",
            probeViewPacking = "mono",
            sourceIdentifier = "/sdcard/TestMedia/180_3D_TB.mp4",
            width = 8192,
            height = 4096
        )
        assertEquals(VideoProjectionKind.VR180, vr180Tb.projectionKind)
        assertEquals(VideoViewPackingKind.TOP_AND_BOTTOM, vr180Tb.viewPackingKind)

        val pano360 = VideoPictureFormat.resolveFromProbeAndSource(
            probeProjection = "rectangular",
            probeViewPacking = "mono",
            sourceIdentifier = "/sdcard/TestMedia/360.mp4",
            width = 3840,
            height = 2160
        )
        assertEquals(VideoProjectionKind.EQUIRECTANGULAR360, pano360.projectionKind)
        assertEquals(VideoViewPackingKind.MONO, pano360.viewPackingKind)
        assertEquals(360, pano360.horizontalFieldOfViewDegrees)

        val flat = VideoPictureFormat.resolveFromProbeAndSource(
            probeProjection = "rectangular",
            probeViewPacking = "mono",
            sourceIdentifier = "/sdcard/TestMedia/clip_360p_640x360.mkv",
            width = 640,
            height = 360
        )
        assertEquals(VideoProjectionKind.RECTANGULAR, flat.projectionKind)
        assertEquals(VideoViewPackingKind.MONO, flat.viewPackingKind)

        assertEquals(VideoProjectionKind.VR180, VideoProjectionKind.fromProbe("half-equirectangular"))
        assertEquals(VideoProjectionKind.EQUIRECTANGULAR360, VideoProjectionKind.fromProbe("equirectangular"))
    }
}
