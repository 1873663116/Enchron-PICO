package com.xiongzhipeng.enchron.playbackcore

import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DynamicRangePlaybackPolicyTest {
    private val nativeDvHardwareCaps = DeviceDynamicRangeCapabilities(
        supportedDolbyVisionProfiles = setOf(5, 7, 8, 10, 20),
        supportedDisplayHdrTypes = setOf(
            DeviceDynamicRangeCapabilities.HDR_TYPE_DOLBY_VISION,
            DeviceDynamicRangeCapabilities.HDR_TYPE_HDR10,
            DeviceDynamicRangeCapabilities.HDR_TYPE_HLG,
            DeviceDynamicRangeCapabilities.HDR_TYPE_HDR10_PLUS
        ),
        supportsVulkanP010Import = true,
        hasHardwareHevcDecoder = true,
        hasHardwareAv1Decoder = true
    )

    private val hdrOnlyP010Caps = DeviceDynamicRangeCapabilities(
        supportedDolbyVisionProfiles = emptySet(),
        supportedDisplayHdrTypes = setOf(
            DeviceDynamicRangeCapabilities.HDR_TYPE_HDR10,
            DeviceDynamicRangeCapabilities.HDR_TYPE_HLG
        ),
        supportsVulkanP010Import = true,
        hasHardwareHevcDecoder = true,
        hasHardwareAv1Decoder = true
    )

    private val emulatorNoP010Caps = DeviceDynamicRangeCapabilities(
        supportedDolbyVisionProfiles = emptySet(),
        supportedDisplayHdrTypes = setOf(
            DeviceDynamicRangeCapabilities.HDR_TYPE_HDR10,
            DeviceDynamicRangeCapabilities.HDR_TYPE_HLG
        ),
        supportsVulkanP010Import = false,
        hasHardwareHevcDecoder = true,
        hasHardwareAv1Decoder = false
    )

    private val sdrOnlyDisplayCaps = DeviceDynamicRangeCapabilities(
        supportedDolbyVisionProfiles = emptySet(),
        supportedDisplayHdrTypes = emptySet(),
        supportsVulkanP010Import = true,
        hasHardwareHevcDecoder = true,
        hasHardwareAv1Decoder = true
    )

    @Test
    fun nativeDolbyVisionHardwareUsesNativeDecoderForProfiles5_8_10_20() {
        val dvP5 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvh1",
            bitDepth = 10,
            colorMatrix = "ipt-c2",
            dolbyVisionProfile = 5,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 0,
            dolbyVisionRpuPresent = true
        )
        val p5Plan = DynamicRangePlaybackPolicy.resolve(dvP5, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION, p5Plan.mode)
        assertEquals("video/dolby-vision", p5Plan.preferredMime)
        assertEquals("video/hevc", p5Plan.fallbackMime)
        assertFalse(p5Plan.stripHevcRpuEl)
        assertTrue(p5Plan.stripHevcNonBaseLayers)
        assertFalse(p5Plan.useIptPqc2Shader)
        assertFalse(p5Plan.requestSdrToneMapping)

        val dvP81 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvhe",
            bitDepth = 10,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorMatrix = "bt2020nc",
            colorRange = "tv",
            dolbyVisionProfile = 8,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 1,
            dolbyVisionRpuPresent = true
        )
        val p81Plan = DynamicRangePlaybackPolicy.resolve(dvP81, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION, p81Plan.mode)
        assertEquals("video/dolby-vision", p81Plan.preferredMime)
        assertFalse(p81Plan.stripHevcRpuEl)
        assertFalse(p81Plan.useIptPqc2Shader)

        val dvP84 = dvP81.copy(
            colorTransfer = "arib-std-b67",
            dolbyVisionCrossCompatibilityId = 4
        )
        val p84Plan = DynamicRangePlaybackPolicy.resolve(dvP84, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION, p84Plan.mode)
        assertFalse(p84Plan.stripHevcRpuEl)
        assertFalse(p84Plan.useIptPqc2Shader)

        for (compatId in listOf(0, 1, 4)) {
            val dvP10 = StreamDynamicRangeFacts(
                baseCodecName = "av1",
                codecTag = "dav1",
                bitDepth = 10,
                dolbyVisionProfile = 10,
                dolbyVisionLevel = 6,
                dolbyVisionCrossCompatibilityId = compatId,
                dolbyVisionRpuPresent = true
            )
            val p10Plan = DynamicRangePlaybackPolicy.resolve(dvP10, nativeDvHardwareCaps)
            assertEquals(DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION, p10Plan.mode)
            assertEquals("video/dolby-vision", p10Plan.preferredMime)
            assertEquals("video/av01", p10Plan.fallbackMime)
            assertFalse(p10Plan.useIptPqc2Shader)
        }

        val dvP20 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvh1",
            bitDepth = 10,
            colorMatrix = "ipt-c2",
            dolbyVisionProfile = 20,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 0,
            dolbyVisionRpuPresent = true
        )
        val p20Plan = DynamicRangePlaybackPolicy.resolve(dvP20, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION, p20Plan.mode)
        assertEquals("video/dolby-vision", p20Plan.preferredMime)
        assertFalse(p20Plan.stripHevcRpuEl)
        assertFalse(p20Plan.stripHevcNonBaseLayers)
        assertFalse(p20Plan.useIptPqc2Shader)
    }

    @Test
    fun dolbyVisionProfile7DualLayerAlwaysForcesBaseLayerFallback() {
        val dvP7DualLayer = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvhe",
            bitDepth = 10,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorMatrix = "bt2020nc",
            colorRange = "tv",
            dolbyVisionProfile = 7,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 6,
            dolbyVisionHasEnhancementLayer = true,
            dolbyVisionRpuPresent = true
        )
        assertFalse(dvP7DualLayer.isIptPqc2)

        val planOnNativeDv = DynamicRangePlaybackPolicy.resolve(dvP7DualLayer, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK, planOnNativeDv.mode)
        assertEquals("video/hevc", planOnNativeDv.preferredMime)
        assertEquals("video/hevc", planOnNativeDv.fallbackMime)
        assertTrue(planOnNativeDv.stripHevcRpuEl)
        assertTrue(planOnNativeDv.stripHevcNonBaseLayers)
        assertFalse(planOnNativeDv.useIptPqc2Shader)
        assertFalse(planOnNativeDv.requestSdrToneMapping)
        assertEquals("smpte2084", planOnNativeDv.effectiveColorTransfer)
        assertEquals("bt2020", planOnNativeDv.effectiveColorPrimaries)
        assertEquals("tv", planOnNativeDv.effectiveColorRange)

        val planOnSdr = DynamicRangePlaybackPolicy.resolve(dvP7DualLayer, sdrOnlyDisplayCaps)
        assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK, planOnSdr.mode)
        assertTrue(planOnSdr.stripHevcRpuEl)
        assertTrue(planOnSdr.stripHevcNonBaseLayers)
        assertTrue(planOnSdr.requestSdrToneMapping)
    }

    @Test
    fun runtimeAndUserFallbackTransitionsCleanlyFromNativeDolbyVision() {
        val dvP5 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvh1",
            bitDepth = 10,
            dolbyVisionProfile = 5,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 0,
            dolbyVisionRpuPresent = true
        )
        val runtimeFallbackPlan = DynamicRangePlaybackPolicy.resolve(
            facts = dvP5,
            caps = nativeDvHardwareCaps,
            forceBaseLayerFallback = true
        )
        assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK, runtimeFallbackPlan.mode)
        assertEquals("video/hevc", runtimeFallbackPlan.preferredMime)
        assertTrue(runtimeFallbackPlan.stripHevcRpuEl)
        assertTrue(runtimeFallbackPlan.stripHevcNonBaseLayers)
        assertTrue(runtimeFallbackPlan.useIptPqc2Shader)
        assertFalse(runtimeFallbackPlan.requestSdrToneMapping)
        assertEquals("bt709", runtimeFallbackPlan.effectiveColorTransfer)
        assertEquals("bt709", runtimeFallbackPlan.effectiveColorPrimaries)
        assertEquals("pc", runtimeFallbackPlan.effectiveColorRange)

        val dvP81UserFallback = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvhe",
            bitDepth = 10,
            dolbyVisionProfile = 8,
            dolbyVisionLevel = 6,
            dolbyVisionCrossCompatibilityId = 1,
            dolbyVisionRpuPresent = true,
            userRequestedDolbyVisionFallback = true
        )
        val userFallbackPlan = DynamicRangePlaybackPolicy.resolve(dvP81UserFallback, nativeDvHardwareCaps)
        assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK, userFallbackPlan.mode)
        assertEquals("video/hevc", userFallbackPlan.preferredMime)
        assertTrue(userFallbackPlan.stripHevcRpuEl)
        assertFalse(userFallbackPlan.useIptPqc2Shader)
        assertEquals("smpte2084", userFallbackPlan.effectiveColorTransfer)
        assertEquals("bt2020", userFallbackPlan.effectiveColorPrimaries)
        assertEquals("tv", userFallbackPlan.effectiveColorRange)
    }

    @Test
    fun nonDvHdrDeviceWithP010RoutesIptPqc2ToShaderAndBackwardCompatToBaseLayer() {
        val iptStreams = listOf(
            StreamDynamicRangeFacts(
                baseCodecName = "hevc",
                codecTag = "dvh1",
                bitDepth = 10,
                dolbyVisionProfile = 5
            ),
            StreamDynamicRangeFacts(
                baseCodecName = "av1",
                codecTag = "dav1",
                bitDepth = 10,
                dolbyVisionProfile = 10,
                dolbyVisionCrossCompatibilityId = 0
            ),
            StreamDynamicRangeFacts(
                baseCodecName = "hevc",
                codecTag = "dvh1",
                bitDepth = 10,
                colorMatrix = "ipt-c2",
                dolbyVisionProfile = 20,
                dolbyVisionCrossCompatibilityId = 0
            )
        )
        for (stream in iptStreams) {
            assertTrue(stream.isIptPqc2)
            val plan = DynamicRangePlaybackPolicy.resolve(stream, hdrOnlyP010Caps)
            assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK, plan.mode)
            assertTrue(plan.useIptPqc2Shader)
            assertFalse(plan.requestSdrToneMapping)
            assertFalse(plan.requestSdrToneMappingOnSoftwareDecoder)
            assertEquals("bt709", plan.effectiveColorTransfer)
            assertEquals("bt709", plan.effectiveColorPrimaries)
            assertEquals("pc", plan.effectiveColorRange)
        }

        val compatCases = listOf(
            Triple("hevc", 8, 1) to "smpte2084",
            Triple("hevc", 8, 4) to "arib-std-b67",
            Triple("av1", 10, 1) to "smpte2084",
            Triple("av1", 10, 4) to "arib-std-b67"
        )
        for ((triple, expectedTransfer) in compatCases) {
            val (codec, profile, compatId) = triple
            val stream = StreamDynamicRangeFacts(
                baseCodecName = codec,
                bitDepth = 10,
                dolbyVisionProfile = profile,
                dolbyVisionCrossCompatibilityId = compatId
            )
            val plan = DynamicRangePlaybackPolicy.resolve(stream, hdrOnlyP010Caps)
            assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK, plan.mode)
            assertFalse(plan.useIptPqc2Shader)
            assertFalse(plan.requestSdrToneMapping)
            assertFalse(plan.requestSdrToneMappingOnSoftwareDecoder)
            assertEquals(expectedTransfer, plan.effectiveColorTransfer)
            assertEquals("bt2020", plan.effectiveColorPrimaries)
            assertEquals(codec == "hevc", plan.stripHevcRpuEl)
            assertEquals(codec == "hevc", plan.stripHevcNonBaseLayers)
        }

        val hdr10 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            bitDepth = 10,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorRange = "tv"
        )
        val hdr10Plan = DynamicRangePlaybackPolicy.resolve(hdr10, hdrOnlyP010Caps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_HDR, hdr10Plan.mode)
        assertFalse(hdr10Plan.requestSdrToneMapping)
        assertFalse(hdr10Plan.requestSdrToneMappingOnSoftwareDecoder)

        val hlg = hdr10.copy(colorTransfer = "arib-std-b67")
        val hlgPlan = DynamicRangePlaybackPolicy.resolve(hlg, hdrOnlyP010Caps)
        assertEquals(DynamicRangeDeliveryMode.NATIVE_HDR, hlgPlan.mode)
        assertFalse(hlgPlan.requestSdrToneMapping)

        val sdr = StreamDynamicRangeFacts(
            baseCodecName = "h264",
            bitDepth = 8,
            colorTransfer = "bt709",
            colorPrimaries = "bt709",
            colorRange = "tv"
        )
        val sdrPlan = DynamicRangePlaybackPolicy.resolve(sdr, hdrOnlyP010Caps)
        assertEquals(DynamicRangeDeliveryMode.STANDARD_SDR, sdrPlan.mode)
        assertEquals("video/avc", sdrPlan.preferredMime)
        assertFalse(sdrPlan.requestSdrToneMapping)
        assertFalse(sdrPlan.requestSdrToneMappingOnSoftwareDecoder)
    }

    @Test
    fun emulatorWithoutVulkanP010RequestsSdrToneMappingOnSoftwareDecoder() {
        for (compatId in listOf(1, 4)) {
            val dvP10Compat = StreamDynamicRangeFacts(
                baseCodecName = "av1",
                codecTag = "dav1",
                bitDepth = 10,
                dolbyVisionProfile = 10,
                dolbyVisionCrossCompatibilityId = compatId
            )
            val plan = DynamicRangePlaybackPolicy.resolve(dvP10Compat, emulatorNoP010Caps)
            assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK, plan.mode)
            assertFalse(plan.requestSdrToneMapping)
            assertTrue(plan.requestSdrToneMappingOnSoftwareDecoder)
            assertFalse(plan.useIptPqc2Shader)
        }

        val iptCases = listOf(
            StreamDynamicRangeFacts(baseCodecName = "hevc", bitDepth = 10, dolbyVisionProfile = 5),
            StreamDynamicRangeFacts(baseCodecName = "av1", bitDepth = 10, dolbyVisionProfile = 10, dolbyVisionCrossCompatibilityId = 0),
            StreamDynamicRangeFacts(baseCodecName = "hevc", bitDepth = 10, dolbyVisionProfile = 20, colorMatrix = "ipt-c2")
        )
        for (stream in iptCases) {
            val plan = DynamicRangePlaybackPolicy.resolve(stream, emulatorNoP010Caps)
            assertEquals(DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK, plan.mode)
            assertTrue(plan.useIptPqc2Shader)
            assertFalse(plan.requestSdrToneMapping)
            assertTrue(plan.requestSdrToneMappingOnSoftwareDecoder)
        }
    }

    @Test
    fun sdrOnlyDisplayRequestsSdrToneMappingForHdrAndCompatDolbyVision() {
        val hdr10 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            bitDepth = 10,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020",
            colorRange = "tv"
        )
        val hdr10Plan = DynamicRangePlaybackPolicy.resolve(hdr10, sdrOnlyDisplayCaps)
        assertEquals(DynamicRangeDeliveryMode.SDR_TONE_MAPPED, hdr10Plan.mode)
        assertTrue(hdr10Plan.requestSdrToneMapping)
        assertTrue(hdr10Plan.requestSdrToneMappingOnSoftwareDecoder)

        val hlg = hdr10.copy(colorTransfer = "arib-std-b67")
        val hlgPlan = DynamicRangePlaybackPolicy.resolve(hlg, sdrOnlyDisplayCaps)
        assertEquals(DynamicRangeDeliveryMode.SDR_TONE_MAPPED, hlgPlan.mode)
        assertTrue(hlgPlan.requestSdrToneMapping)

        val dvP81 = StreamDynamicRangeFacts(
            baseCodecName = "hevc",
            codecTag = "dvhe",
            bitDepth = 10,
            dolbyVisionProfile = 8,
            dolbyVisionCrossCompatibilityId = 1
        )
        val dvP81Plan = DynamicRangePlaybackPolicy.resolve(dvP81, sdrOnlyDisplayCaps)
        assertEquals(DynamicRangeDeliveryMode.SDR_TONE_MAPPED, dvP81Plan.mode)
        assertTrue(dvP81Plan.requestSdrToneMapping)
        assertTrue(dvP81Plan.stripHevcRpuEl)
        assertFalse(dvP81Plan.useIptPqc2Shader)
    }

    @Test
    fun dolbyVisionCodecProfileConstantsMatchAndroidSdk() {
        assertEquals(0x0001, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(0))
        assertEquals(0x0002, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(1))
        assertEquals(0x0004, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(2))
        assertEquals(0x0008, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(3))
        assertEquals(0x0010, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(4))
        assertEquals(0x0020, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(5))
        assertEquals(0x0040, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(6))
        assertEquals(0x0080, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(7))
        assertEquals(0x0100, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(8))
        assertEquals(0x0200, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(9))
        assertEquals(0x0400, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(10))
        assertEquals(0x2000, DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(20))
        assertNull(DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(-1))
        assertNull(DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(99))
    }

    @Test
    fun iptPqc2NeutralWhiteConvertsToNeutralGrayWithoutColorCast() {
        val sdr = IptPqc2ColorMath.iptPqc2ToSdrRgb(iRaw = 0.5081f, pRaw = 0.5f, tRaw = 0.5f)
        assertTrue("Expected positive luminance, got ${sdr[0]}", sdr[0] > 0.4f && sdr[0] < 0.8f)
        assertTrue(
            "Expected R≈G within 1e-3, got R=${sdr[0]}, G=${sdr[1]}",
            abs(sdr[0] - sdr[1]) < 1e-3f
        )
        assertTrue(
            "Expected G≈B within 1e-3, got G=${sdr[1]}, B=${sdr[2]}",
            abs(sdr[1] - sdr[2]) < 1e-3f
        )
        assertTrue(
            "Expected R≈B within 1e-3, got R=${sdr[0]}, B=${sdr[2]}",
            abs(sdr[0] - sdr[2]) < 1e-3f
        )
    }

    @Test
    fun rgbToYuvAndYuvToRgbRoundTripToIdentityForBt601Bt709Bt2020() {
        val standards = listOf(
            IptPqc2ColorMath.KR_BT601 to IptPqc2ColorMath.KB_BT601,
            IptPqc2ColorMath.KR_BT709 to IptPqc2ColorMath.KB_BT709,
            IptPqc2ColorMath.KR_BT2020 to IptPqc2ColorMath.KB_BT2020
        )
        for ((kr, kb) in standards) {
            val rgbToYuv = IptPqc2ColorMath.rgbToYuvColumnMajor(kr, kb)
            val yuvToRgb = IptPqc2ColorMath.yuvToRgbColumnMajor(kr, kb)
            val product = IptPqc2ColorMath.mulMat3Mat3ColumnMajor(rgbToYuv, yuvToRgb)
            for (col in 0 until 3) {
                for (row in 0 until 3) {
                    val expected = if (row == col) 1.0f else 0.0f
                    val actual = product[col * 3 + row]
                    assertEquals(
                        "Identity mismatch at ($row,$col) for kr=$kr, kb=$kb",
                        expected,
                        actual,
                        1e-5f
                    )
                }
            }
        }
    }

    @Test
    fun dvProfile5MagentaSampleConvertsToWarmRedOrangeWithoutMagentaCast() {
        val sdr = IptPqc2ColorMath.sampledExternalRgbToSdrRgb(
            r = 0.80f,
            g = 0.10f,
            b = 0.75f,
            kr = IptPqc2ColorMath.KR_BT601,
            kb = IptPqc2ColorMath.KB_BT601,
            limitedRange = true
        )
        assertTrue(
            "Expected warm red/orange R > G > B, got (${sdr[0]}, ${sdr[1]}, ${sdr[2]})",
            sdr[0] > sdr[1] && sdr[1] > sdr[2]
        )
        assertTrue("Expected dominant red channel, got ${sdr[0]}", sdr[0] > 0.75f)
        assertTrue("Expected suppressed blue channel (no magenta cast), got ${sdr[2]}", sdr[2] < 0.05f)
    }

    @Test
    fun colorFormatMappingDefaultsToBt601LimitedWhenUnknown() {
        assertEquals(
            IptPqc2ColorMath.KR_BT709 to IptPqc2ColorMath.KB_BT709,
            IptPqc2ColorMath.lumaCoefficientsForColorStandard(MediaFormat.COLOR_STANDARD_BT709)
        )
        assertEquals(
            IptPqc2ColorMath.KR_BT2020 to IptPqc2ColorMath.KB_BT2020,
            IptPqc2ColorMath.lumaCoefficientsForColorStandard(MediaFormat.COLOR_STANDARD_BT2020)
        )
        assertEquals(
            IptPqc2ColorMath.KR_BT601 to IptPqc2ColorMath.KB_BT601,
            IptPqc2ColorMath.lumaCoefficientsForColorStandard(MediaFormat.COLOR_STANDARD_BT601_NTSC)
        )
        assertEquals(
            IptPqc2ColorMath.KR_BT601 to IptPqc2ColorMath.KB_BT601,
            IptPqc2ColorMath.lumaCoefficientsForColorStandard(MediaFormat.COLOR_STANDARD_BT601_PAL)
        )
        assertEquals(
            IptPqc2ColorMath.KR_BT601 to IptPqc2ColorMath.KB_BT601,
            IptPqc2ColorMath.lumaCoefficientsForColorStandard(-1)
        )
        assertFalse(IptPqc2ColorMath.isLimitedColorRange(MediaFormat.COLOR_RANGE_FULL))
        assertTrue(IptPqc2ColorMath.isLimitedColorRange(MediaFormat.COLOR_RANGE_LIMITED))
        assertTrue(IptPqc2ColorMath.isLimitedColorRange(0))
    }

    @Test
    fun p010LittleEndianTenBitDecodeMatchesExpectedNormalizedLevels() {
        assertEquals(0.0f, IptPqc2ColorMath.decodeP010Sample(0x00, 0x00), 1e-6f)
        val midSample = 512 shl 6
        assertEquals(
            0.5f,
            IptPqc2ColorMath.decodeP010Sample(midSample and 0xFF, (midSample ushr 8) and 0xFF),
            1e-4f
        )
        val maxSample = 1023 shl 6
        assertEquals(
            65472.0f / 65535.0f,
            IptPqc2ColorMath.decodeP010Sample(maxSample and 0xFF, (maxSample ushr 8) and 0xFF),
            1e-6f
        )
        val limitedBlack = 64 shl 6
        val limitedWhite = 940 shl 6
        assertEquals(
            4096.0f / 65535.0f,
            IptPqc2ColorMath.decodeP010Sample(limitedBlack and 0xFF, (limitedBlack ushr 8) and 0xFF),
            1e-6f
        )
        assertEquals(
            60160.0f / 65535.0f,
            IptPqc2ColorMath.decodeP010Sample(limitedWhite and 0xFF, (limitedWhite ushr 8) and 0xFF),
            1e-6f
        )
    }

    @Test
    fun bt2020PqYuvToSdrRgbPreservesNeutralGrayAndRgbPrimaries() {
        val black = IptPqc2ColorMath.bt2020PqYuvToSdrRgb(
            yNorm = 16.0f / 255.0f,
            uNorm = 128.0f / 255.0f,
            vNorm = 128.0f / 255.0f,
            limitedRange = true
        )
        assertEquals(0.0f, black[0], 1e-4f)
        assertEquals(0.0f, black[1], 1e-4f)
        assertEquals(0.0f, black[2], 1e-4f)

        val grayY = (0.58f * 219.0f + 16.0f) / 255.0f
        val gray = IptPqc2ColorMath.bt2020PqYuvToSdrRgb(
            yNorm = grayY,
            uNorm = 128.0f / 255.0f,
            vNorm = 128.0f / 255.0f,
            limitedRange = true
        )
        assertTrue("Expected mid-bright SDR gray, got ${gray[0]}", gray[0] > 0.5f && gray[0] < 0.9f)
        assertTrue("Expected R≈G, got R=${gray[0]} G=${gray[1]}", abs(gray[0] - gray[1]) < 1e-3f)
        assertTrue("Expected G≈B, got G=${gray[1]} B=${gray[2]}", abs(gray[1] - gray[2]) < 1e-3f)

        val rgbToYuv2020 = IptPqc2ColorMath.rgbToYuvColumnMajor(
            IptPqc2ColorMath.KR_BT2020,
            IptPqc2ColorMath.KB_BT2020
        )
        fun encodeLimitedYuv(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
            val yuv = IptPqc2ColorMath.mulMat3Vec3ColumnMajor(rgbToYuv2020, r, g, b)
            return Triple(
                (yuv[0] * 219.0f + 16.0f) / 255.0f,
                (yuv[1] * 224.0f + 128.0f) / 255.0f,
                (yuv[2] * 224.0f + 128.0f) / 255.0f
            )
        }

        val (ry, ru, rv) = encodeLimitedYuv(0.58f, 0.0f, 0.0f)
        val red = IptPqc2ColorMath.bt2020PqYuvToSdrRgb(ry, ru, rv, limitedRange = true)
        assertTrue("Expected dominant red, got (${red[0]}, ${red[1]}, ${red[2]})", red[0] > 0.6f && red[1] < 0.05f && red[2] < 0.05f)

        val (gy, gu, gv) = encodeLimitedYuv(0.0f, 0.58f, 0.0f)
        val green = IptPqc2ColorMath.bt2020PqYuvToSdrRgb(gy, gu, gv, limitedRange = true)
        assertTrue("Expected dominant green, got (${green[0]}, ${green[1]}, ${green[2]})", green[1] > 0.6f && green[0] < 0.05f && green[2] < 0.05f)

        val (by, bu, bv) = encodeLimitedYuv(0.0f, 0.0f, 0.58f)
        val blue = IptPqc2ColorMath.bt2020PqYuvToSdrRgb(by, bu, bv, limitedRange = true)
        assertTrue("Expected dominant blue, got (${blue[0]}, ${blue[1]}, ${blue[2]})", blue[2] > 0.5f && blue[0] < 0.05f && blue[1] < 0.05f)
    }

    @Test
    fun bt2020HlgYuvToSdrRgbPreservesNeutralGrayAndRgbPrimaries() {
        val black = IptPqc2ColorMath.bt2020HlgYuvToSdrRgb(
            yNorm = 16.0f / 255.0f,
            uNorm = 128.0f / 255.0f,
            vNorm = 128.0f / 255.0f,
            limitedRange = true
        )
        assertEquals(0.0f, black[0], 1e-4f)
        assertEquals(0.0f, black[1], 1e-4f)
        assertEquals(0.0f, black[2], 1e-4f)

        val diffuseWhiteY = (0.75f * 219.0f + 16.0f) / 255.0f
        val gray = IptPqc2ColorMath.bt2020HlgYuvToSdrRgb(
            yNorm = diffuseWhiteY,
            uNorm = 128.0f / 255.0f,
            vNorm = 128.0f / 255.0f,
            limitedRange = true
        )
        assertTrue("Expected SDR diffuse white in (0.5, 0.8), got ${gray[0]}", gray[0] > 0.5f && gray[0] < 0.8f)
        assertTrue("Expected R≈G, got R=${gray[0]} G=${gray[1]}", abs(gray[0] - gray[1]) < 1e-3f)
        assertTrue("Expected G≈B, got G=${gray[1]} B=${gray[2]}", abs(gray[1] - gray[2]) < 1e-3f)

        val rgbToYuv2020 = IptPqc2ColorMath.rgbToYuvColumnMajor(
            IptPqc2ColorMath.KR_BT2020,
            IptPqc2ColorMath.KB_BT2020
        )
        fun encodeLimitedYuv(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
            val yuv = IptPqc2ColorMath.mulMat3Vec3ColumnMajor(rgbToYuv2020, r, g, b)
            return Triple(
                (yuv[0] * 219.0f + 16.0f) / 255.0f,
                (yuv[1] * 224.0f + 128.0f) / 255.0f,
                (yuv[2] * 224.0f + 128.0f) / 255.0f
            )
        }

        val (ry, ru, rv) = encodeLimitedYuv(0.75f, 0.0f, 0.0f)
        val red = IptPqc2ColorMath.bt2020HlgYuvToSdrRgb(ry, ru, rv, limitedRange = true)
        assertTrue("Expected dominant red, got (${red[0]}, ${red[1]}, ${red[2]})", red[0] > 0.5f && red[1] < 0.05f && red[2] < 0.05f)

        val (gy, gu, gv) = encodeLimitedYuv(0.0f, 0.75f, 0.0f)
        val green = IptPqc2ColorMath.bt2020HlgYuvToSdrRgb(gy, gu, gv, limitedRange = true)
        assertTrue("Expected dominant green, got (${green[0]}, ${green[1]}, ${green[2]})", green[1] > 0.5f && green[0] < 0.05f && green[2] < 0.05f)

        val (by, bu, bv) = encodeLimitedYuv(0.0f, 0.0f, 0.75f)
        val blue = IptPqc2ColorMath.bt2020HlgYuvToSdrRgb(by, bu, bv, limitedRange = true)
        assertTrue("Expected dominant blue, got (${blue[0]}, ${blue[1]}, ${blue[2]})", blue[2] > 0.4f && blue[0] < 0.05f && blue[1] < 0.05f)
    }

    @Test
    fun bt709SdrYuvToRgbPreservesNeutralGrayAndRgbPrimaries() {
        val midY = (0.5f * 219.0f + 16.0f) / 255.0f
        val gray = IptPqc2ColorMath.bt709SdrYuvToRgb(midY, 128.0f / 255.0f, 128.0f / 255.0f, limitedRange = true)
        assertEquals(0.5f, gray[0], 1e-3f)
        assertEquals(0.5f, gray[1], 1e-3f)
        assertEquals(0.5f, gray[2], 1e-3f)

        val rgbToYuv709 = IptPqc2ColorMath.rgbToYuvColumnMajor(
            IptPqc2ColorMath.KR_BT709,
            IptPqc2ColorMath.KB_BT709
        )
        val redYuv = IptPqc2ColorMath.mulMat3Vec3ColumnMajor(rgbToYuv709, 1.0f, 0.0f, 0.0f)
        val red = IptPqc2ColorMath.bt709SdrYuvToRgb(
            (redYuv[0] * 219.0f + 16.0f) / 255.0f,
            (redYuv[1] * 224.0f + 128.0f) / 255.0f,
            (redYuv[2] * 224.0f + 128.0f) / 255.0f,
            limitedRange = true
        )
        assertEquals(1.0f, red[0], 1e-3f)
        assertEquals(0.0f, red[1], 1e-3f)
        assertEquals(0.0f, red[2], 1e-3f)
    }
}
