package com.xiongzhipeng.enchron.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentSceneContractTest {
    @Test
    fun definesCanonicalEnvironments() {
        val ids = CinemaEnvironmentId.entries.toSet()
        assertEquals(
            setOf(CinemaEnvironmentId.QUIET_ROOM, CinemaEnvironmentId.OCEAN, CinemaEnvironmentId.TIDAL),
            ids
        )
        assertTrue(CinemaEnvironmentId.OCEAN.isCardEnvironment)
        assertTrue(CinemaEnvironmentId.TIDAL.isCardEnvironment)
        assertTrue(!CinemaEnvironmentId.QUIET_ROOM.isCardEnvironment)
        val spec = EnvironmentReflectionSpec(
            sampleName = "MainVideo",
            blurEnabled = true,
            blurWidth = 128,
            blurHeight = 72,
            refreshIntervalFrames = 1,
            defaultReflectionLod = 3.0f
        )
        assertTrue(spec.blurEnabled)
        assertEquals(1, spec.refreshIntervalFrames)
    }

    @Test
    fun lightSpillGammaPolicy() {
        assertEquals(
            EnvironmentLightSpillGammaPolicy.SDR_TEN_BIT_GAMMA,
            EnvironmentLightSpillGammaPolicy.resolve(isSdr = true, videoBitDepth = 10),
            1e-6f
        )
        assertEquals(
            EnvironmentLightSpillGammaPolicy.IDENTITY_GAMMA,
            EnvironmentLightSpillGammaPolicy.resolve(isSdr = false, videoBitDepth = 10),
            1e-6f
        )
        assertEquals(
            EnvironmentLightSpillGammaPolicy.IDENTITY_GAMMA,
            EnvironmentLightSpillGammaPolicy.resolve(isSdr = true, videoBitDepth = 8),
            1e-6f
        )
        assertEquals(
            EnvironmentLightSpillGammaPolicy.SDR_TEN_BIT_GAMMA,
            EnvironmentLightSpillGammaPolicy.resolve(
                isSdr = true,
                videoBitDepth = 8,
                displayedPixelFormat = EnvironmentLightSpillGammaPolicy.PIXEL_FORMAT_420_10_BIPLANAR_VIDEO
            ),
            1e-6f
        )
        assertEquals(
            EnvironmentLightSpillGammaPolicy.IDENTITY_GAMMA,
            EnvironmentLightSpillGammaPolicy.resolve(
                isSdr = false,
                videoBitDepth = 12,
                displayedPixelFormat = EnvironmentLightSpillGammaPolicy.PIXEL_FORMAT_420_10_BIPLANAR_FULL
            ),
            1e-6f
        )
        assertTrue(EnvironmentLightSpillGammaPolicy.isTenBitPixelFormat(EnvironmentLightSpillGammaPolicy.PIXEL_FORMAT_444_10_BIPLANAR_FULL))
    }
}
