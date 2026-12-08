package com.xiongzhipeng.enchron.mediaserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowGridLayoutTests {
    private val card = FlowGridSize(width = 100.0, height = 50.0)

    @Test
    fun cardsWrapAtTheWidth() {
        val arrangement = FlowGridLayoutEngine.arrange(List(5) { card }, width = 320.0, spacing = 10.0)
        assertEquals(
            listOf(
                FlowGridPoint(0.0, 0.0),
                FlowGridPoint(110.0, 0.0),
                FlowGridPoint(220.0, 0.0),
                FlowGridPoint(0.0, 60.0),
                FlowGridPoint(110.0, 60.0)
            ),
            arrangement.origins
        )
        assertEquals(110.0, arrangement.totalHeight, 0.0001)
    }

    @Test
    fun narrowerWidthKeepsOrder() {
        val wide = FlowGridLayoutEngine.arrange(List(4) { card }, width = 450.0, spacing = 10.0)
        val narrow = FlowGridLayoutEngine.arrange(List(4) { card }, width = 230.0, spacing = 10.0)
        assertEquals(wide.origins.size, narrow.origins.size)
        assertEquals(50.0, wide.totalHeight, 0.0001)
        assertEquals(110.0, narrow.totalHeight, 0.0001)
        assertEquals(FlowGridPoint(0.0, 60.0), narrow.origins[2])
    }

    @Test
    fun fullRowsAreJustified() {
        val arrangement = FlowGridLayoutEngine.arrange(List(5) { card }, width = 370.0, spacing = 10.0)
        assertEquals(270.0, arrangement.origins[2].x, 0.0001)
        assertEquals(FlowGridPoint(0.0, 60.0), arrangement.origins[3])
        assertEquals(135.0, arrangement.origins[4].x, 0.0001)
    }

    @Test
    fun gapsKeepTheBaseSpacing() {
        assertEquals(110.0, FlowGridLayoutEngine.arrange(List(2) { card }, width = 210.0, spacing = 10.0).origins[1].x, 0.0001)
        assertEquals(FlowGridPoint(0.0, 60.0), FlowGridLayoutEngine.arrange(List(2) { card }, width = 150.0, spacing = 10.0).origins[1])
    }

    @Test
    fun cachedLayoutParity() {
        val uniformSizes = List(23) { FlowGridSize(180.0, 310.0) }
        val uniformCache = FlowGridLayoutCache(uniformSizes)
        assertEquals(310.0, uniformCache.uniformHeight!!, 0.0001)
        for (width in listOf(200.0, 400.0, 780.0, 1120.0, 1440.0)) {
            val expected = FlowGridLayoutEngine.arrange(uniformSizes, width = width, spacing = 16.0)
            assertEquals(expected.totalHeight, uniformCache.totalHeight(width = width, spacing = 16.0), 0.0001)
            assertEquals(expected.totalHeight, uniformCache.totalHeight(width = width, spacing = 16.0), 0.0001)
            assertEquals(expected, uniformCache.arrangement(width = width, spacing = 16.0))
        }

        val mixedSizes = listOf(
            FlowGridSize(180.0, 220.0),
            FlowGridSize(180.0, 280.0),
            FlowGridSize(180.0, 200.0),
            FlowGridSize(180.0, 310.0),
            FlowGridSize(180.0, 240.0)
        )
        val mixedCache = FlowGridLayoutCache(mixedSizes)
        assertNull(mixedCache.uniformHeight)
        for (width in listOf(220.0, 500.0, 900.0)) {
            val expected = FlowGridLayoutEngine.arrange(mixedSizes, width = width, spacing = 16.0)
            assertEquals(expected.totalHeight, mixedCache.totalHeight(width = width, spacing = 16.0), 0.0001)
            assertEquals(expected, mixedCache.arrangement(width = width, spacing = 16.0))
        }
    }

    @Test
    fun fiveHundredCardLayoutBenchmark() {
        val sizes = List(500) { FlowGridSize(180.0, 320.0) }
        val cache = FlowGridLayoutCache(sizes)
        val startNs = System.nanoTime()
        for (step in 0 until 30) {
            val width = 900.0 + step * 10.0
            val height = cache.totalHeight(width = width, spacing = 16.0)
            assertTrue(height > 0.0)
        }
        val arrangement = cache.arrangement(width = 1200.0, spacing = 16.0)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(500, arrangement.origins.size)
        assertTrue("Expected < 50ms but took ${elapsedMs}ms", elapsedMs < 50L)
    }
}
