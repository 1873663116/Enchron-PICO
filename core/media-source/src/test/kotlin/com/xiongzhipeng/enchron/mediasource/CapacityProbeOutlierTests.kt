package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CapacityProbeOutlierTests {
    @Test
    fun hotRoundIsDiscarded() = runBlocking {
        val clock = SimulatedTestClock(initialStep = 0.5) { calls, step ->
            if (calls < 5) step else step / 3.0
        }
        val pipeline = makeSimulatedPipeline(
            clock = clock,
            configuration = MediaReadPipeline.Configuration(blockSize = 4L * 1_024L * 1_024L)
        )
        pipeline.measureLatency()
        val measuredBlock = pipeline.snapshot().blockSize
        val rate = pipeline.measureCapacity(blocks = 4)
        assertNotNull(rate)
        val coldRate = measuredBlock.toDouble() * 4.0 / (0.5 * 4.0)
        assertTrue("rate=$rate cold=$coldRate", abs(rate!! - coldRate) / coldRate < 0.05)
    }
}
