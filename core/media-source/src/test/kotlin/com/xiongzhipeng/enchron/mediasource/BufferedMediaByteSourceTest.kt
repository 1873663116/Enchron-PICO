package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.min

class BufferedMediaByteSourceTest {

    private class MemoryMockByteSource(
        private val data: ByteArray,
        initialDeclaredLength: Long? = data.size.toLong(),
        private val maxChunkPerRead: Int = Int.MAX_VALUE,
        private val onRead: ((offset: Long, length: Int) -> Unit)? = null
    ) : MediaByteSource {
        override val identifier: String = "mock:memory"
        @Volatile
        var currentDeclaredLength: Long? = initialDeclaredLength
        override val declaredLength: Long?
            get() = currentDeclaredLength

        val readCallCount = AtomicInteger(0)
        val totalBackendBytes = AtomicLong(0L)
        val cancelCallCount = AtomicInteger(0)
        val closeCallCount = AtomicInteger(0)
        private val cancelled = AtomicBoolean(false)

        override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
            if (cancelled.get() || offset < 0L || length <= 0) return -1
            readCallCount.incrementAndGet()
            onRead?.invoke(offset, length)
            if (cancelled.get()) return -1
            if (offset >= data.size.toLong()) return 0
            val available = (data.size.toLong() - offset).toInt()
            val toCopy = min(min(length, available), maxChunkPerRead)
            System.arraycopy(data, offset.toInt(), buffer, bufferOffset, toCopy)
            totalBackendBytes.addAndGet(toCopy.toLong())
            return toCopy
        }

        override fun cancel() {
            cancelled.set(true)
            cancelCallCount.incrementAndGet()
        }

        override fun close() {
            cancelled.set(true)
            closeCallCount.incrementAndGet()
        }
    }

    private fun patternedBytes(size: Int): ByteArray =
        ByteArray(size) { i -> ((i * 31 + (i ushr 8) * 17 + (i ushr 16) * 13) and 0xFF).toByte() }

    @Test
    fun sequentialReadsCoalesceIntoLargeBlocksWithBitExactIntegrity() {
        val totalSize = 2 * 1_024 * 1_024
        val payload = patternedBytes(totalSize)
        val delegate = MemoryMockByteSource(payload)
        val buffered = BufferedMediaByteSource(delegate, maxConcurrentReads = 4)

        val actual = ByteArray(totalSize)
        val chunkSize = 65_536
        var offset = 0
        var callerReads = 0
        buffered.use { source ->
            assertEquals(totalSize.toLong(), source.declaredLength)
            assertEquals(delegate.identifier, source.identifier)
            while (offset < totalSize) {
                val n = source.readAt(offset.toLong(), actual, offset, chunkSize)
                assertEquals(chunkSize, n)
                offset += n
                callerReads += 1
            }
            val eofBuf = ByteArray(chunkSize)
            assertEquals(0, source.readAt(totalSize.toLong(), eofBuf, 0, chunkSize))
        }

        assertArrayEquals(payload, actual)
        assertEquals(32, callerReads)
        val backendReads = delegate.readCallCount.get()
        assertTrue(
            "Expected coalesced backend reads << caller reads ($callerReads), got $backendReads",
            backendReads in 1..12
        )
    }

    @Test
    fun partialDelegateReadsFillFullBlockWithoutDataLoss() {
        val totalSize = 1_024 * 1_024
        val payload = patternedBytes(totalSize)
        val delegate = MemoryMockByteSource(payload, maxChunkPerRead = 32_768)
        val buffered = BufferedMediaByteSource(delegate, maxConcurrentReads = 2)

        val actual = ByteArray(totalSize)
        buffered.use { source ->
            var offset = 0
            while (offset < totalSize) {
                val n = source.readAt(offset.toLong(), actual, offset, 65_536)
                assertTrue(n > 0)
                offset += n
            }
        }
        assertArrayEquals(payload, actual)
    }

    @Test
    fun randomAccessAndCrossBoundarySeeksReturnExactBytes() {
        val totalSize = 1_500_000
        val payload = patternedBytes(totalSize)
        val delegate = MemoryMockByteSource(payload)
        val buffered = BufferedMediaByteSource(delegate, maxConcurrentReads = 4)

        buffered.use { source ->
            val queries = listOf(
                Pair(260_000L, 10_000),
                Pair(1_495_000L, 10_000),
                Pair(0L, 4_096),
                Pair(786_430L, 65_536),
                Pair(524_288L, 1),
                Pair(260_000L, 10_000)
            )
            for ((offset, requested) in queries) {
                val sentinel: Byte = 0x5A
                val bufferOffset = 17
                val buf = ByteArray(bufferOffset + requested + 19) { sentinel }
                val n = source.readAt(offset, buf, bufferOffset, requested)
                val expectedCount = min(requested, totalSize - offset.toInt())
                assertEquals(expectedCount, n)
                val expectedSlice = payload.copyOfRange(offset.toInt(), offset.toInt() + expectedCount)
                val actualSlice = buf.copyOfRange(bufferOffset, bufferOffset + expectedCount)
                assertArrayEquals(expectedSlice, actualSlice)
                for (i in 0 until bufferOffset) {
                    assertEquals(sentinel, buf[i])
                }
                for (i in (bufferOffset + expectedCount) until buf.size) {
                    assertEquals(sentinel, buf[i])
                }
            }

            val small = ByteArray(16)
            assertEquals(-1, source.readAt(-1L, small, 0, 16))
            assertEquals(-1, source.readAt(0L, small, 0, 0))
            assertEquals(-1, source.readAt(0L, small, -1, 4))
            assertEquals(-1, source.readAt(0L, small, 12, 8))
            assertEquals(0, source.readAt(totalSize.toLong(), small, 0, 16))
            assertEquals(0, source.readAt(totalSize.toLong() + 100L, small, 0, 16))
        }
    }

    @Test
    fun readFailureExceptionsPropagateWithoutSwallowing() {
        for (failure in listOf(MediaSourceReadFailure.RESOURCE_MISSING, MediaSourceReadFailure.ACCESS_DENIED)) {
            val failing = object : MediaByteSource {
                override val identifier: String = "mock:failing:${failure.name}"
                override val declaredLength: Long = 1_024L * 1_024L
                override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                    throw MediaSourceReadFailureException(failure, "simulated ${failure.name}")
                }
                override fun cancel() = Unit
                override fun close() = Unit
            }
            val buffered = BufferedMediaByteSource(ResilientMediaByteSource(failing), maxConcurrentReads = 2)
            buffered.use { source ->
                try {
                    source.readAt(0L, ByteArray(65_536), 0, 65_536)
                    fail("Expected MediaSourceReadFailureException($failure)")
                } catch (err: MediaSourceReadFailureException) {
                    assertEquals(failure, err.failure)
                }
            }
        }

        val ioFailing = object : MediaByteSource {
            override val identifier: String = "mock:io-error"
            override val declaredLength: Long = 1_024L * 1_024L
            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                throw IOException("simulated io failure")
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val bufferedIo = BufferedMediaByteSource(ioFailing, maxConcurrentReads = 2)
        bufferedIo.use { source ->
            try {
                source.readAt(0L, ByteArray(65_536), 0, 65_536)
                fail("Expected IOException")
            } catch (_: IOException) {
            }
        }
    }

    @Test
    fun cancelAndCloseStopFurtherReadsAndDelegateProperly() {
        val totalSize = 1_024 * 1_024
        val payload = patternedBytes(totalSize)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingDelegate = MemoryMockByteSource(
            data = payload,
            onRead = { offset, _ ->
                if (offset >= 262_144L) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        )
        val buffered = BufferedMediaByteSource(blockingDelegate, maxConcurrentReads = 2)
        val buf = ByteArray(65_536)
        assertEquals(65_536, buffered.readAt(0L, buf, 0, 65_536))

        val inFlightResult = AtomicInteger(Int.MIN_VALUE)
        val readerThread = thread(start = true) {
            inFlightResult.set(buffered.readAt(262_144L, ByteArray(65_536), 0, 65_536))
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        buffered.cancel()
        release.countDown()
        readerThread.join(5_000L)

        assertEquals(-1, inFlightResult.get())
        assertEquals(-1, buffered.readAt(0L, buf, 0, 65_536))
        assertTrue(blockingDelegate.cancelCallCount.get() >= 1)

        buffered.close()
        buffered.close()
        assertEquals(1, blockingDelegate.closeCallCount.get())
        assertEquals(-1, buffered.readAt(0L, buf, 0, 65_536))
    }

    @Test
    fun fallsBackDirectlyUntilDeclaredLengthExceedsBlockSize() {
        val totalSize = 1_024 * 1_024
        val payload = patternedBytes(totalSize)
        val delegate = MemoryMockByteSource(payload, initialDeclaredLength = null)
        val buffered = BufferedMediaByteSource(delegate, maxConcurrentReads = 2)

        buffered.use { source ->
            val firstChunk = ByteArray(4_096)
            assertEquals(4_096, source.readAt(0L, firstChunk, 0, 4_096))
            assertArrayEquals(payload.copyOfRange(0, 4_096), firstChunk)
            assertEquals(1, delegate.readCallCount.get())

            delegate.currentDeclaredLength = 0L
            val secondChunk = ByteArray(4_096)
            assertEquals(4_096, source.readAt(4_096L, secondChunk, 0, 4_096))
            assertArrayEquals(payload.copyOfRange(4_096, 8_192), secondChunk)
            assertEquals(2, delegate.readCallCount.get())

            delegate.currentDeclaredLength = totalSize.toLong()
            val afterLengthReadsBefore = delegate.readCallCount.get()
            val actual = ByteArray(512 * 1_024)
            var offset = 0
            while (offset < actual.size) {
                val n = source.readAt(offset.toLong(), actual, offset, 65_536)
                assertEquals(65_536, n)
                offset += n
            }
            assertArrayEquals(payload.copyOfRange(0, actual.size), actual)
            val backendReadsAfter = delegate.readCallCount.get() - afterLengthReadsBefore
            assertTrue(
                "Expected coalesced reads after length resolved, got $backendReadsAfter for 8 caller reads",
                backendReadsAfter in 1..4
            )
        }
    }

    @Test
    fun slidingPrefetchAdvancesOnDemandCacheHits() {
        val blockSize = 262_144L
        val totalSize = (blockSize * 12).toInt()
        val payload = patternedBytes(totalSize)
        val maxFetchedOffset = AtomicLong(-1L)
        val delegate = MemoryMockByteSource(
            data = payload,
            onRead = { offset, _ ->
                maxFetchedOffset.accumulateAndGet(offset) { prev, next -> maxOf(prev, next) }
            }
        )
        val buffered = BufferedMediaByteSource(
            delegate = delegate,
            maxConcurrentReads = 4,
            blockSize = blockSize,
            maxPrefetchBlocks = 4
        )
        buffered.use { source ->
            val buf = ByteArray(65_536)
            assertEquals(65_536, source.readAt(0L, buf, 0, 65_536))
            Thread.sleep(100L)
            assertEquals(
                "Single probe read at offset 0 must not trigger speculative prefetch",
                0L,
                maxFetchedOffset.get()
            )
            assertEquals(1, delegate.readCallCount.get())

            assertEquals(65_536, source.readAt(blockSize, buf, 0, 65_536))
            val deadline1 = System.currentTimeMillis() + 3_000L
            while (maxFetchedOffset.get() < blockSize * 3 && System.currentTimeMillis() < deadline1) {
                Thread.sleep(10L)
            }
            val afterBlock1 = maxFetchedOffset.get()
            assertTrue("Expected sequential prefetch ahead of block 1, got $afterBlock1", afterBlock1 >= blockSize * 3)

            assertEquals(65_536, source.readAt(blockSize * 2, buf, 0, 65_536))
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (maxFetchedOffset.get() <= afterBlock1 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(10L)
            }
            assertTrue(
                "Expected demand cache hit on block 2 to slide prefetch beyond $afterBlock1, got ${maxFetchedOffset.get()}",
                maxFetchedOffset.get() > afterBlock1
            )
        }
    }

    @Test
    fun promotesLargeFileBlockSizeToFourMegabytesWithSingleSubReadAndAlignedPrefetch() {
        val promotedBlockSize = 4L * 1_024L * 1_024L
        val totalLength = 40L * 1_024L * 1_024L
        val recordedReads = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Int>>()
        val maxFetchedOffset = AtomicLong(-1L)

        fun byteAt(pos: Long): Byte =
            (((pos * 31L) xor (pos ushr 8) xor (pos ushr 16)) and 0xFFL).toByte()

        val virtualLargeSource = object : MediaByteSource {
            override val identifier: String = "mock:large-remote"
            override val declaredLength: Long = totalLength

            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                if (offset < 0L || length <= 0) return -1
                if (offset >= totalLength) return 0
                val count = min(length.toLong(), totalLength - offset).toInt()
                recordedReads.add(offset to count)
                maxFetchedOffset.accumulateAndGet(offset) { prev, next -> maxOf(prev, next) }
                for (i in 0 until count) {
                    buffer[bufferOffset + i] = byteAt(offset + i.toLong())
                }
                return count
            }

            override fun cancel() = Unit
            override fun close() = Unit
        }

        val buffered = BufferedMediaByteSource(
            delegate = virtualLargeSource,
            maxConcurrentReads = 4,
            blockSize = 262_144L,
            maxPrefetchBlocks = 4
        )
        buffered.use { source ->
            val firstBuf = ByteArray(65_536)
            assertEquals(65_536, source.readAt(0L, firstBuf, 0, firstBuf.size))
            for (i in firstBuf.indices) {
                assertEquals(byteAt(i.toLong()), firstBuf[i])
            }
            Thread.sleep(100L)

            assertEquals(
                "Single probe read at offset 0 must fetch only block 0 without speculative prefetch storm",
                1,
                recordedReads.size
            )
            assertEquals(0L to promotedBlockSize.toInt(), recordedReads[0])

            val eofProbeBuf = ByteArray(65_536)
            val eofProbeOffset = totalLength - 65_536L
            assertEquals(65_536, source.readAt(eofProbeOffset, eofProbeBuf, 0, eofProbeBuf.size))
            Thread.sleep(100L)
            assertEquals(
                "Random header-to-EOF container probe jump must not trigger speculative prefetch",
                2,
                recordedReads.size
            )

            assertEquals(65_536, source.readAt(0L, firstBuf, 0, firstBuf.size))
            assertEquals(
                "Returning to cached block 0 must not trigger extra backend reads",
                2,
                recordedReads.size
            )

            maxFetchedOffset.set(-1L)
            val block1Buf = ByteArray(65_536)
            assertEquals(65_536, source.readAt(promotedBlockSize, block1Buf, 0, block1Buf.size))
            for (i in block1Buf.indices) {
                assertEquals(byteAt(promotedBlockSize + i.toLong()), block1Buf[i])
            }

            val deadline1 = System.currentTimeMillis() + 3_000L
            while (maxFetchedOffset.get() < promotedBlockSize * 3L && System.currentTimeMillis() < deadline1) {
                Thread.sleep(10L)
            }
            val afterBlock1 = maxFetchedOffset.get()
            assertTrue(
                "Expected 4 MB aligned sequential prefetch ahead of block 1, got $afterBlock1",
                afterBlock1 >= promotedBlockSize * 3L
            )
            assertTrue(
                "Expected all backend read offsets aligned to 4 MB promoted blocks, got $recordedReads",
                recordedReads.all { (offset, len) ->
                    offset % promotedBlockSize == 0L && len == promotedBlockSize.toInt()
                }
            )

            val block2Buf = ByteArray(65_536)
            val block2Offset = promotedBlockSize * 2L
            assertEquals(65_536, source.readAt(block2Offset, block2Buf, 0, block2Buf.size))
            for (i in block2Buf.indices) {
                assertEquals(byteAt(block2Offset + i.toLong()), block2Buf[i])
            }
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (maxFetchedOffset.get() <= afterBlock1 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(10L)
            }
            assertTrue(
                "Expected sliding prefetch on promoted block 2 to advance beyond $afterBlock1, got ${maxFetchedOffset.get()}",
                maxFetchedOffset.get() > afterBlock1
            )
        }
    }
}
