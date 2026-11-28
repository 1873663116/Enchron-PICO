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
}
