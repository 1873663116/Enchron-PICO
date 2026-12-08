package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class ParameterGridTests {
    @Test
    fun derivedParametersFollowGrid() = runBlocking {
        val cache = 64 * 1_024 * 1_024
        val initialThroughput = 10_000_000.0
        for (bwMbps in listOf(1, 2, 8, 20, 50)) {
            val bandwidth = bwMbps.toDouble() * 1_000_000.0
            for (latency in listOf(0.005, 0.05, 0.3)) {
                val block = min(max(initialThroughput * latency, 64.0 * 1_024.0), cache.toDouble() / 8.0)
                val clock = SimulatedTestClock(initialStep = latency)
                val pipeline = makeSimulatedPipeline(clock = clock)
                pipeline.measureLatency()
                clock.setStep(block / bandwidth)
                pipeline.measureCapacity(blocks = 1)
                val snapshot = pipeline.snapshot()
                val concurrency = min(max(ceil(1.0 + latency / (block / bandwidth)).toInt(), 2), 8)
                assertEquals("block at B=$bandwidth L=$latency", block.toLong(), snapshot.blockSize)
                assertTrue("concurrency at B=$bandwidth L=$latency", snapshot.concurrency >= concurrency)
                assertTrue("depth below concurrency at B=$bandwidth L=$latency", snapshot.prefetchBlocks >= snapshot.concurrency)
            }
        }
    }
}
