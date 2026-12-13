package com.xiongzhipeng.enchron.mediasource

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    @Test
    fun speculativePrefetchReservesDemandAndIndexBlocksWithoutEvictingDemandBlock() = runBlocking {
        val blockSize = 4L * 1_024L * 1_024L
        val blockFetches64Mb = ConcurrentHashMap<Long, AtomicInteger>()
        val clock64 = SimulatedTestClock(initialStep = 0.005)
        val pipeline64 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 256L * 1_024L,
                maxConcurrentReads = 8,
                maxPrefetchBlocks = 16,
                prefetchTargetSeconds = 4.0,
                cacheCapacityBytes = 64 * 1_024 * 1_024
            ),
            contentLength = 128L * 1_024L * 1_024L,
            clock = { clock64.now() },
            backendRead = { range ->
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                if (count >= blockSize.toInt()) {
                    val blockIdx = range.first / blockSize
                    blockFetches64Mb.computeIfAbsent(blockIdx) { AtomicInteger(0) }.incrementAndGet()
                }
                delay(2L)
                MediaByteRangeRead(ByteArray(count) { (range.first / blockSize).toByte() }, 128L * 1_024L * 1_024L, true)
            }
        )
        clock64.setStep(0.01)
        pipeline64.measureCapacity(blocks = 4)
        pipeline64.cancelAll()
        blockFetches64Mb.clear()

        val tailStart = 31L * blockSize
        pipeline64.read(tailStart until (tailStart + 65_536L))
        pipeline64.read(0L until 65_536L)

        var idleTicks = 0
        var attempts = 0
        while (attempts < 200 && idleTicks < 5) {
            delay(10L)
            if (pipeline64.snapshot().activeReads == 0) {
                idleTicks += 1
            } else {
                idleTicks = 0
            }
            attempts += 1
        }

        val snap64 = pipeline64.snapshot()
        assertEquals(blockSize, snap64.blockSize)
        assertTrue("expected prefetchBlocks <= 14, got ${snap64.prefetchBlocks}", snap64.prefetchBlocks <= 14)
        assertEquals(1, blockFetches64Mb[0L]?.get() ?: 0)
        assertEquals(1, blockFetches64Mb[31L]?.get() ?: 0)

        val rereadDemand = pipeline64.read(0L until 65_536L)
        assertEquals(65_536, rereadDemand.data.size)
        assertEquals(1, blockFetches64Mb[0L]?.get() ?: 0)
        val rereadIndex = pipeline64.read(tailStart until (tailStart + 65_536L))
        assertEquals(65_536, rereadIndex.data.size)
        assertEquals(1, blockFetches64Mb[31L]?.get() ?: 0)
        pipeline64.cancelAll()

        val blockFetches12Mb = ConcurrentHashMap<Long, AtomicInteger>()
        val clock12 = SimulatedTestClock(initialStep = 0.01)
        val pipeline12 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 256L * 1_024L,
                maxConcurrentReads = 8,
                maxPrefetchBlocks = 16,
                cacheCapacityBytes = 12 * 1_024 * 1_024
            ),
            contentLength = 64L * 1_024L * 1_024L,
            clock = { clock12.now() },
            backendRead = { range ->
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                if (count >= blockSize.toInt()) {
                    val blockIdx = range.first / blockSize
                    blockFetches12Mb.computeIfAbsent(blockIdx) { AtomicInteger(0) }.incrementAndGet()
                }
                delay(2L)
                MediaByteRangeRead(ByteArray(count) { 1 }, 64L * 1_024L * 1_024L, true)
            }
        )
        pipeline12.measureCapacity(blocks = 2)
        pipeline12.cancelAll()
        blockFetches12Mb.clear()

        val tail12Start = 15L * blockSize
        pipeline12.read(tail12Start until (tail12Start + 4_096L))
        pipeline12.read(0L until 4_096L)

        idleTicks = 0
        attempts = 0
        while (attempts < 200 && idleTicks < 5) {
            delay(10L)
            if (pipeline12.snapshot().activeReads == 0) {
                idleTicks += 1
            } else {
                idleTicks = 0
            }
            attempts += 1
        }

        val snap12 = pipeline12.snapshot()
        assertEquals(1, snap12.prefetchBlocks)
        assertEquals(1, blockFetches12Mb[0L]?.get() ?: 0)
        pipeline12.read(0L until 4_096L)
        assertEquals(1, blockFetches12Mb[0L]?.get() ?: 0)
        pipeline12.cancelAll()
    }

    @Test
    fun demandReadJoiningPrefetchSurvivesCancelAllPrefetchesAndPreloadCancellation() = runBlocking {
        withTimeout(10_000L) {
            val blockSize = 256L * 1_024L
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pipeline = MediaReadPipeline(
                configuration = MediaReadPipeline.Configuration(
                    blockSize = blockSize,
                    maxConcurrentReads = 4,
                    maxPrefetchBlocks = 4,
                    cacheCapacityBytes = 8 * 1_024 * 1_024,
                    promoteLargeFileBlockSize = false
                ),
                contentLength = 64L * 1_024L * 1_024L,
                backendRead = { range ->
                    val block = range.first / blockSize
                    if (block == 5L) {
                        started.complete(Unit)
                        release.await()
                    }
                    val count = (range.last - range.first + 1L).toInt()
                    MediaByteRangeRead(ByteArray(count) { block.toByte() }, 64L * 1_024L * 1_024L, true)
                }
            )
            val preloadJob = launch(Dispatchers.IO) {
                pipeline.preload((5L * blockSize) until (7L * blockSize))
            }
            started.await()
            val demandTask = async(Dispatchers.IO) {
                pipeline.read((5L * blockSize) until (5L * blockSize + 4_096L))
            }
            delay(30L)
            preloadJob.cancel()
            pipeline.cancelAllPrefetches()
            release.complete(Unit)

            val read = demandTask.await()
            assertEquals(4_096, read.data.size)
            assertEquals(5.toByte(), read.data[0])
            pipeline.cancelAll()
            assertEquals(0, pipeline.snapshot().activeReads)
        }
    }

    @Test
    fun consecutiveBackwardSeeksUnderPrefetchCancellationNeverDeadlock() = runBlocking {
        withTimeout(15_000L) {
            val blockSize = 256L * 1_024L
            val totalLength = 64L * 1_024L * 1_024L
            val pipeline = MediaReadPipeline(
                configuration = MediaReadPipeline.Configuration(
                    blockSize = blockSize,
                    maxConcurrentReads = 4,
                    maxPrefetchBlocks = 8,
                    cacheCapacityBytes = 4 * 1_024 * 1_024,
                    promoteLargeFileBlockSize = false
                ),
                contentLength = totalLength,
                backendRead = { range ->
                    val block = range.first / blockSize
                    delay((block % 4L) + 1L)
                    val count = (range.last - range.first + 1L).toInt()
                    MediaByteRangeRead(ByteArray(count) { (block and 0x7F).toByte() }, totalLength, true)
                }
            )
            val stormJob = launch(Dispatchers.IO) {
                repeat(120) { iter ->
                    val anchor = 80L - (iter % 40)
                    val preload = launch(Dispatchers.IO) {
                        pipeline.preload((anchor * blockSize) until ((anchor + 4L) * blockSize))
                    }
                    delay(2L)
                    pipeline.cancelAllPrefetches()
                    preload.cancel()
                    pipeline.cancelStalePrefetches(anchor - 2L)
                }
            }
            for (step in 0 until 80) {
                val block = (80L - (step % 40)).coerceAtLeast(0L)
                val offset = block * blockSize + 1_024L
                val result = pipeline.read(offset until (offset + 4_096L))
                assertEquals(4_096, result.data.size)
                assertEquals((block and 0x7F).toByte(), result.data[0])
            }
            stormJob.join()
            pipeline.cancelAll()
            assertEquals(0, pipeline.snapshot().activeReads)
        }
    }
}
