package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException
import java.net.URI
import kotlin.math.abs

class MediaByteStreamLifecycleTests {
    @Test
    fun independentStreamsSurviveRetirement() = runBlocking {
        val source = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
        val server1 = MediaByteStreamServer(readChunkSize = 4L)
        val server2 = MediaByteStreamServer(readChunkSize = 4L)
        val first = server1.register(source, "first.bin")
        val second = server2.register(source, "second.bin")
        try {
            assertArrayEquals("23456".toByteArray(Charsets.UTF_8), fetchByteRange("bytes=2-6", first.url).second)
            first.release()
            assertArrayEquals("23456".toByteArray(Charsets.UTF_8), fetchByteRange("bytes=2-6", second.url).second)
            second.release()
        } finally {
            server1.stopAndWait()
            server2.stopAndWait()
        }
    }

    @Test
    fun preparationRetiresOnlyOwnedStreams() = runBlocking {
        val source = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
        val unrelatedServer = MediaByteStreamServer(readChunkSize = 4L)
        val unrelated = unrelatedServer.register(source, "image.bin")
        val preparation = MediaSourcePreparation()
        val playbackServer = MediaByteStreamServer(readChunkSize = 4L)
        val waiting = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val retiredUrls = mutableListOf<URI>()
        val old = async(Dispatchers.Default) {
            preparation.resolve {
                val video = playbackServer.register(source, "video.bin")
                val subtitle = playbackServer.register(source, "subtitle.bin")
                retiredUrls.add(video.url)
                retiredUrls.add(subtitle.url)
                waiting.complete(Unit)
                try {
                    gate.await()
                } catch (_: CancellationException) {
                }
                listOf(video, subtitle)
            }
        }
        waiting.await()
        preparation.cancel()
        gate.complete(Unit)
        try {
            old.await()
            fail("Expected CancellationException after preparation.cancel()")
        } catch (_: CancellationException) {
        }
        for (url in retiredUrls) {
            try {
                fetchByteRange("bytes=2-6", url)
                fail("The retired playback listener still accepts requests")
            } catch (err: Throwable) {
                assertTrue("Expected ConnectException, got $err", err is ConnectException)
            }
        }
        assertArrayEquals("23456".toByteArray(Charsets.UTF_8), fetchByteRange("bytes=2-6", unrelated.url).second)
        unrelated.release()
        playbackServer.stopAndWait()
        unrelatedServer.stopAndWait()
    }

    @Test
    fun backgroundTeardownPermitsImmediateReopen() = runBlocking {
        val source = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
        val server = MediaByteStreamServer(readChunkSize = 4L)
        val before = server.register(source, "before.bin")
        assertArrayEquals("23456".toByteArray(Charsets.UTF_8), fetchByteRange("bytes=2-6", before.url).second)
        server.stop()
        server.stop()
        val after = server.register(source, "after.bin")
        before.release()
        repeat(3) {
            val (code, body) = fetchByteRange("bytes=2-6", after.url)
            assertEquals(206, code)
            assertArrayEquals("23456".toByteArray(Charsets.UTF_8), body)
        }
        after.release()
        server.stopAndWait()
    }

    @Test
    fun activeEndpointBundleRefreshesTogether() = runBlocking {
        val source = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
        val server = MediaByteStreamServer(readChunkSize = 4L)
        val video = server.register(source, "video.bin")
        val subtitle = server.register(source, "subtitle.vtt")
        val refreshed = MediaByteStreamHandle.refreshing(listOf(video, subtitle), restartingListeners = true)
        assertEquals(2, refreshed.size)
        assertNotEquals(video.url, refreshed[0].url)
        assertNotEquals(subtitle.url, refreshed[1].url)
        video.release()
        subtitle.release()
        for (handle in refreshed) {
            assertArrayEquals("23456".toByteArray(Charsets.UTF_8), fetchByteRange("bytes=2-6", handle.url).second)
            handle.release()
        }
        server.stopAndWait()
    }

    @Test
    fun blockSizeAndPrefetchDerivation() = runBlocking {
        val clock = SimulatedTestClock(initialStep = 0.42)
        val largeCache = makeSimulatedPipeline(
            clock = clock,
            configuration = MediaReadPipeline.Configuration(cacheCapacityBytes = 512 * 1_024 * 1_024)
        )
        largeCache.measureLatency()
        val snap1 = largeCache.snapshot()
        val expected = snap1.throughputBytesPerSecond * 0.42
        assertTrue(snap1.blockSize > 64L * 1_024L && snap1.blockSize.toDouble() <= 512.0 * 1_024.0 * 1_024.0 / 8.0)
        if (expected > 64.0 * 1_024.0) {
            assertTrue(abs(snap1.blockSize.toDouble() - expected) < expected * 0.5 + 1.0)
        }

        val smallCache = makeSimulatedPipeline(
            clock = SimulatedTestClock(initialStep = 1.0),
            configuration = MediaReadPipeline.Configuration(
                blockSize = 256L * 1_024L,
                cacheCapacityBytes = 16 * 1_024 * 1_024
            )
        )
        smallCache.measureLatency()
        val snap2 = smallCache.snapshot()
        assertTrue(snap2.blockSize > 0L && snap2.prefetchBlocks.toLong() * snap2.blockSize <= 16L * 1_024L * 1_024L)

        val defaultPipeline = makeSimulatedPipeline(clock = SimulatedTestClock(initialStep = 0.42))
        defaultPipeline.measureLatency()
        val snap3 = defaultPipeline.snapshot()
        assertTrue(snap3.prefetchBlocks in 1..4)
    }

    @Test
    fun capacityAndLatencyProbes() = runBlocking {
        val floorClock = SimulatedTestClock(initialStep = 0.262144)
        val floorPipeline = makeSimulatedPipeline(clock = floorClock)
        floorPipeline.measureCapacity(blocks = 2)
        val fast = floorPipeline.snapshot().throughputBytesPerSecond
        assertTrue(fast > 10_000_000.0)
        floorClock.setStep(0.786432)
        floorPipeline.measureCapacity(blocks = 2)
        assertTrue(floorPipeline.snapshot().throughputBytesPerSecond < fast)

        val latency = makeSimulatedPipeline(clock = SimulatedTestClock(initialStep = 0.12)).measureLatency()
        assertNotNull(latency)
        assertTrue(abs(latency!! - 0.12) < 0.02)

        val rate = makeSimulatedPipeline(clock = SimulatedTestClock(initialStep = 0.524288)).measureCapacity(blocks = 4)
        assertNotNull(rate)
        assertTrue(abs(rate!! - 8_000_000.0) < 8_000_000.0 * 0.05)
    }

    @Test
    fun probeSeparation() {
        val latency = 0.3
        val throughput = 8_000_000.0

        val mixed = MediaReadPipeline.SourceProbe()
        var cursor = 0.0
        for (size in listOf(4_096, 262_144, 1_048_576, 4_194_304)) {
            val duration = latency + size.toDouble() / throughput
            mixed.record(size, cursor, cursor + duration)
            cursor += duration
        }
        val mixedEst = mixed.estimate
        assertNotNull(mixedEst)
        assertTrue(abs(mixedEst!!.latencySeconds - latency) < latency * 0.1)
        assertTrue(abs(mixedEst.throughputBytesPerSecond - throughput) < throughput * 0.1)
        assertEquals(4, mixedEst.sampleCount)

        val concurrent = MediaReadPipeline.SourceProbe()
        val block = 4_194_304.0
        concurrent.record(block.toInt(), 0.0, latency + block / throughput)
        val parallel = latency + block * 2.0 / throughput
        concurrent.record(block.toInt(), 1.0, 1.0 + parallel)
        concurrent.record(block.toInt(), 1.0, 1.0 + parallel)
        val concEst = concurrent.estimate
        assertNotNull(concEst)
        assertTrue(abs(concEst!!.latencySeconds - latency) < latency * 0.1)
        assertTrue(abs(concEst.throughputBytesPerSecond - throughput) < throughput * 0.1)

        val smallReads = MediaReadPipeline.SourceProbe()
        cursor = latency + block / throughput
        smallReads.record(block.toInt(), 0.0, cursor)
        repeat(3) {
            val dur = latency + 4_096.0 / throughput
            smallReads.record(4_096, cursor, cursor + dur)
            cursor += dur
        }
        val smallEst = smallReads.estimate
        assertNotNull(smallEst)
        assertTrue(abs(smallEst!!.throughputBytesPerSecond - throughput) < throughput * 0.2)
        assertTrue(abs(smallEst.latencySeconds - latency) < latency * 0.2)
    }

    @Test
    fun probeEdgeCases() {
        val windowed = MediaReadPipeline.SourceProbe()
        windowed.record(4_194_304, 0.0, 0.524)
        windowed.record(4_194_304, 0.524, 1.048)
        val winRate = windowed.recentRate(window = 10.0, now = 1.048)
        assertNotNull(winRate)
        assertTrue(abs(winRate!! - 8_000_000.0) < 8_000_000.0 * 0.05)

        val pruned = MediaReadPipeline.SourceProbe()
        pruned.record(8_388_608, 0.0, 1.0)
        pruned.record(4_194_304, 10.0, 10.524)
        val prunedRate = pruned.recentRate(window = 2.0, now = 10.524)
        assertNotNull(prunedRate)
        assertTrue(abs(prunedRate!! - 8_000_000.0) < 8_000_000.0 * 0.05)

        val errors = MediaReadPipeline.SourceProbe()
        errors.record(1_024, 0.2)
        assertNull(errors.estimate)
        errors.recordFailure()
        assertNull(errors.estimate)
        errors.record(2_048, 0.3)
        errors.recordFailure()
        assertEquals(0.5, errors.estimate!!.errorRate, 1e-9)

        val identical = MediaReadPipeline.SourceProbe()
        for (idx in 0 until 4) {
            identical.record(1_048_576, idx.toDouble() * 0.431, (idx + 1).toDouble() * 0.431)
        }
        val idEst = identical.estimate
        assertNotNull(idEst)
        val expected = 4.0 * 1_048_576.0 / (4.0 * 0.431)
        assertTrue(abs(idEst!!.throughputBytesPerSecond - expected) < expected * 0.1)
        assertTrue(idEst.latencySeconds >= 0.0 && idEst.latencySeconds < 0.1)
    }

    @Test
    fun pipelineCachingDeduplicationAssemblyAndPrefetch() = runBlocking {
        class RangeCounter {
            val len = 4L * 1_024L * 1_024L
            private val lock = Any()
            private val ranges = ArrayList<LongRange>()
            val count: Int get() = synchronized(lock) { ranges.size }
            fun countOf(range: LongRange): Int = synchronized(lock) { ranges.count { it == range } }
            fun read(range: LongRange): MediaByteRangeRead {
                synchronized(lock) { ranges.add(range) }
                val size = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                val bytes = ByteArray(size) { idx -> (range.first + idx.toLong()).toByte() }
                return MediaByteRangeRead(bytes, len, true)
            }
        }

        val s1 = RangeCounter()
        val p1 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 262_144L,
                maxConcurrentReads = 2,
                maxPrefetchBlocks = 1,
                prefetchTargetSeconds = 0.05
            ),
            contentLength = s1.len,
            backendRead = { s1.read(it) }
        )
        val first = p1.read(0L until 1_024L)
        val second = p1.read(0L until 1_024L)
        assertArrayEquals(first.data, second.data)
        assertEquals(s1.len, first.contentLength)
        assertEquals(1, s1.countOf(0L until 262_144L))

        val s2 = RangeCounter()
        val p2 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 262_144L,
                maxConcurrentReads = 4,
                maxPrefetchBlocks = 1,
                prefetchTargetSeconds = 0.05
            ),
            contentLength = s2.len,
            backendRead = { range ->
                delay(25L)
                s2.read(range)
            }
        )
        val a = async(Dispatchers.IO) { p2.read(0L until 1_024L) }
        val b = async(Dispatchers.IO) { p2.read(1_024L until 2_048L) }
        a.await()
        b.await()
        assertEquals(1, s2.countOf(0L until 262_144L))

        val s3 = RangeCounter()
        val p3 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 4_096L,
                maxConcurrentReads = 2,
                maxPrefetchBlocks = 1,
                prefetchTargetSeconds = 0.05
            ),
            contentLength = s3.len,
            backendRead = { s3.read(it) }
        )
        val assembled = p3.read(4_000L until 4_200L)
        val expectedAssembled = ByteArray(200) { idx -> (4_000 + idx).toByte() }
        assertArrayEquals(expectedAssembled, assembled.data)
        assertEquals(1, s3.countOf(0L until 4_096L))
        assertEquals(1, s3.countOf(4_096L until 8_192L))

        val s4 = RangeCounter()
        val p4 = MediaReadPipeline(
            configuration = MediaReadPipeline.Configuration(
                blockSize = 4_096L,
                maxConcurrentReads = 2,
                maxPrefetchBlocks = 2,
                prefetchTargetSeconds = 0.05
            ),
            contentLength = s4.len,
            backendRead = { s4.read(it) }
        )
        p4.read(0L until 1_024L)
        delay(150L)
        val cachedBlocks = p4.snapshot().cachedBlocks
        assertTrue("s4.count=${s4.count} cachedBlocks=$cachedBlocks", s4.count >= 2 && cachedBlocks >= 2)
    }
}
