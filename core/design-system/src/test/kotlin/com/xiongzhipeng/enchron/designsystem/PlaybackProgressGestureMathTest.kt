package com.xiongzhipeng.enchron.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProgressGestureMathTest {
    @Test
    fun fractionForXClampsTrackBoundsAndMapsMidpoint() {
        assertEquals(0f, PlaybackProgressGestureMath.fractionForX(0f, 220f, 20f), 1e-5f)
        assertEquals(0f, PlaybackProgressGestureMath.fractionForX(-50f, 220f, 20f), 1e-5f)
        assertEquals(0f, PlaybackProgressGestureMath.fractionForX(10f, 220f, 20f), 1e-5f)
        assertEquals(0.5f, PlaybackProgressGestureMath.fractionForX(110f, 220f, 20f), 1e-5f)
        assertEquals(1f, PlaybackProgressGestureMath.fractionForX(210f, 220f, 20f), 1e-5f)
        assertEquals(1f, PlaybackProgressGestureMath.fractionForX(300f, 220f, 20f), 1e-5f)
        assertEquals(0f, PlaybackProgressGestureMath.fractionForX(5f, 10f, 20f), 1e-5f)
    }

    @Test
    fun isDoubleTapRequiresTemporalAndSpatialProximity() {
        assertFalse(
            PlaybackProgressGestureMath.isDoubleTap(
                nowMs = 1000L,
                lastTapTimeMs = 0L,
                downX = 100f,
                lastTapX = Float.NaN,
                doubleTapTimeoutMs = 300L,
                maxDistancePx = 28f
            )
        )
        assertTrue(
            PlaybackProgressGestureMath.isDoubleTap(
                nowMs = 1200L,
                lastTapTimeMs = 1000L,
                downX = 120f,
                lastTapX = 100f,
                doubleTapTimeoutMs = 300L,
                maxDistancePx = 28f
            )
        )
        assertFalse(
            PlaybackProgressGestureMath.isDoubleTap(
                nowMs = 1200L,
                lastTapTimeMs = 1000L,
                downX = 240f,
                lastTapX = 100f,
                doubleTapTimeoutMs = 300L,
                maxDistancePx = 28f
            )
        )
        assertFalse(
            PlaybackProgressGestureMath.isDoubleTap(
                nowMs = 1400L,
                lastTapTimeMs = 1000L,
                downX = 102f,
                lastTapX = 100f,
                doubleTapTimeoutMs = 300L,
                maxDistancePx = 28f
            )
        )
    }
}
