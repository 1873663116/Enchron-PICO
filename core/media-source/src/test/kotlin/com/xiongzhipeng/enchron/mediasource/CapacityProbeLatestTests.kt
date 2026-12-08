package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CapacityProbeLatestTests {
    @Test
    fun planningFollowsLatestProbe() = runBlocking {
        val clock = SimulatedTestClock(initialStep = 0.5)
        val pipeline = makeSimulatedPipeline(clock = clock)
        pipeline.measureLatency()
        val slow = pipeline.measureCapacity(blocks = 2)
        assertNotNull(slow)
        clock.setStep(0.05)
        val fast = pipeline.measureCapacity(blocks = 2)
        assertNotNull(fast)
        val planned = pipeline.snapshot().throughputBytesPerSecond
        assertTrue("fast=$fast slow=$slow", fast!! > slow!!)
        assertTrue("planned=$planned fast=$fast slow=$slow", abs(planned - fast) / fast < 0.05)
    }
}
