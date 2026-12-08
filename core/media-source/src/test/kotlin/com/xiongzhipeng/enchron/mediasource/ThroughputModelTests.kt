package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class ThroughputModelTests {
    @Test
    fun demandThroughputReachesBound() = runBlocking {
        for (bwMbps in listOf(1, 2, 8, 20, 50)) {
            val bandwidth = bwMbps.toDouble() * 1_000_000.0
            for (latency in listOf(0.005, 0.05, 0.3)) {
                val clock = SimulatedTestClock(initialStep = latency)
                val demandEnd = AtomicLong(0L)
                val pipeline = makeSimulatedPipeline(clock = clock) { range ->
                    range.first < demandEnd.get()
                }
                pipeline.measureLatency()
                val block = pipeline.snapshot().blockSize
                val metadataEnd = block * 4L
                demandEnd.set(metadataEnd)
                clock.setStep(block.toDouble() / bandwidth)
                val startedAt = clock.now()
                pipeline.read(0L until metadataEnd)
                val elapsed = clock.now() - startedAt
                assertTrue("B=$bandwidth", elapsed > 0.0)
                val rate = metadataEnd.toDouble() / elapsed
                assertTrue("B=$bandwidth L=$latency: rate $rate", rate >= bandwidth * 0.95)
                val openBound = 1.25 * (latency + metadataEnd.toDouble() / bandwidth)
                assertTrue("B=$bandwidth L=$latency: open $elapsed bound $openBound", elapsed <= openBound)
            }
        }
    }
}
