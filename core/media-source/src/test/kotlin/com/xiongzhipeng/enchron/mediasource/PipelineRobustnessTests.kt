package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineRobustnessTests {
    @Test
    fun cacheCapInvalidationAndCancellation() = runBlocking {
        val cap = 1_024 * 1_024
        val capped = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(blockSize = 256L * 1_024L, cacheCapacityBytes = cap),
            contentLength = 64L * 1_024L * 1_024L,
            backendRead = { range ->
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                MediaByteRangeRead(ByteArray(count), null, true)
            }
        )
        for (index in 0 until 16) {
            val start = index.toLong() * 256L * 1_024L
            capped.read(start until (start + 256L * 1_024L))
        }
        assertTrue(capped.snapshot().cachedBytes <= cap)

        val stateLock = Any()
        var currentLength = 10L
        var calls = 0
        val invalidating = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(blockSize = 4L, cacheCapacityBytes = 1_024),
            contentLength = 10L,
            backendRead = { range ->
                val len = synchronized(stateLock) {
                    calls += 1
                    currentLength
                }
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                MediaByteRangeRead(ByteArray(count) { 7 }, len, true)
            }
        )
        invalidating.read(0L until 2L)
        synchronized(stateLock) { currentLength = 20L }
        invalidating.read(4L until 6L)
        val before = synchronized(stateLock) { calls }
        invalidating.read(0L until 2L)
        assertTrue(synchronized(stateLock) { calls } > before)

        val cancelling = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(blockSize = 256L * 1_024L, cacheCapacityBytes = 4 * 1_024 * 1_024),
            contentLength = 64L * 1_024L * 1_024L,
            backendRead = { range ->
                delay(5_000L)
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                MediaByteRangeRead(ByteArray(count), null, true)
            }
        )
        val task = async(Dispatchers.IO) { cancelling.read(0L until (256L * 1_024L)) }
        delay(100L)
        cancelling.cancelAll()
        runCatching { task.await() }
        assertEquals(0, cancelling.snapshot().activeReads)
    }
}
