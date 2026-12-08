package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockSizeStabilityTests {
    @Test
    fun blockSizeIsStableWithCachedData() = runBlocking {
        val clock = SimulatedTestClock(initialStep = 0.4)
        val pipeline = makeSimulatedPipeline(clock = clock)
        pipeline.measureLatency()
        val block = pipeline.snapshot().blockSize
        pipeline.read(0L until block)
        assertTrue(pipeline.snapshot().cachedBytes > 0)
        clock.setStep(0.05)
        pipeline.measureLatency()
        assertEquals(block, pipeline.snapshot().blockSize)
    }
}
