package com.xiongzhipeng.enchron.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentSceneContractTest {
    @Test
    fun definesExpectedV1EnvironmentsWithoutOcean() {
        val ids = CinemaEnvironmentId.entries.toSet()
        assertEquals(
            setOf(CinemaEnvironmentId.DARK_THEATER, CinemaEnvironmentId.QUIET_ROOM, CinemaEnvironmentId.TIDAL),
            ids
        )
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
