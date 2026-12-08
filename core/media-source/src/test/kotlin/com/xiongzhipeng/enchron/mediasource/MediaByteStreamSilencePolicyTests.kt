package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import kotlin.math.max
import kotlin.math.min

class MediaByteStreamSilencePolicyTests {
    private class GatedByteRangeSource : MediaByteRangeSource {
        data class State(
            var readCount: Int = 0,
            var stallRemainingCalls: Int = 0,
            var stallAll: Boolean = false,
            var failRemainingCalls: Int = 0,
            var failAllReads: Boolean = false,
            var httpFailure: Int? = null,
            var responseDelayMs: Long = 0L
        )

        override val byteStreamAttributes = MediaByteStreamAttributes(contentLength = 10L, supportsSeeking = true, isLive = false)
        private val payload = "0123456789".toByteArray(Charsets.UTF_8)
        private val lock = Any()
        private val state = State()

        val readCount: Int
            get() = synchronized(lock) { state.readCount }

        fun configure(mutate: (State) -> Unit) {
            synchronized(lock) { mutate(state) }
        }

        override suspend fun read(range: LongRange): MediaByteRangeRead {
            val decision = synchronized(lock) {
                state.readCount += 1
                if (state.failAllReads || state.failRemainingCalls > 0) {
                    if (!state.failAllReads) state.failRemainingCalls -= 1
                    return@synchronized Quad(state.httpFailure, true, false, 0L)
                }
                val stall = state.stallAll || state.stallRemainingCalls > 0
                if (state.stallRemainingCalls > 0) state.stallRemainingCalls -= 1
                Quad(null, false, stall, state.responseDelayMs)
            }
            if (decision.fail) {
                val failure = decision.failStatus?.let { MediaSourceReadFailure.fromHttpStatusCode(it) }
                    ?: MediaSourceReadFailure.TRANSPORT_INTERRUPTED
                throw MediaSourceReadFailureException(failure)
            }
            if (decision.stall) {
                delay(600_000L)
            }
            if (decision.delayMs > 0L) {
                delay(decision.delayMs)
            }
            val count = payload.size.toLong()
            val lower = min(max(0L, range.first), count)
            val upperExclusive = if (range.isEmpty()) lower else min(max(lower, range.last + 1L), count)
            return MediaByteRangeRead(
                data = payload.copyOfRange(lower.toInt(), upperExclusive.toInt()),
                contentLength = count,
                supportsSeeking = true
            )
        }

        private data class Quad(val failStatus: Int?, val fail: Boolean, val stall: Boolean, val delayMs: Long)
    }

    private suspend fun withStream(source: GatedByteRangeSource, body: suspend (URI) -> Unit) {
        val server = MediaByteStreamServer(
            readChunkSize = 4L,
            silentReadTimeoutMs = 250L,
            silentReadRetryLimit = 1,
            degradedReadTimeoutMs = 60L
        )
        val stream = server.register(source, "test.bin")
        try {
            body(stream.url)
        } finally {
            stream.release()
            server.stopAndWait()
        }
    }

    @Test
    fun recoverableReadsSucceed() = runBlocking {
        data class Case(val delayMs: Long, val stallNext: Int, val failNext: Int, val httpFailure: Int?, val expectedReads: Int)
        val cases = listOf(
            Case(100L, 0, 0, null, 1),
            Case(0L, 1, 0, null, 2),
            Case(0L, 0, 1, null, 2),
            Case(0L, 0, 1, 500, 2)
        )
        for (c in cases) {
            val source = GatedByteRangeSource()
            source.configure {
                it.responseDelayMs = c.delayMs
                it.stallRemainingCalls = c.stallNext
                it.failRemainingCalls = c.failNext
                it.httpFailure = c.httpFailure
            }
            withStream(source) { url ->
                val (code, body) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
                assertEquals(206, code)
                assertArrayEquals("0123".toByteArray(Charsets.UTF_8), body)
                assertEquals(c.expectedReads, source.readCount)
            }
        }
    }

    @Test
    fun stallExhaustionDegradedAndRecovery() = runBlocking {
        val dead = GatedByteRangeSource()
        dead.configure { it.stallAll = true }
        withStream(dead) { url ->
            val (firstCode, _) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertEquals(502, firstCode)
            assertEquals(2, dead.readCount)
            val started = System.nanoTime()
            val (secondCode, _) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals(502, secondCode)
            assertEquals(3, dead.readCount)
            assertTrue("elapsedMs=$elapsedMs", elapsedMs < 400L)
        }

        val flaky = GatedByteRangeSource()
        flaky.configure { it.stallAll = true }
        withStream(flaky) { url ->
            val (initialCode, _) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertEquals(502, initialCode)
            assertEquals(2, flaky.readCount)
            flaky.configure { it.stallAll = false }
            val (recoveredCode, recoveredBody) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertEquals(206, recoveredCode)
            assertArrayEquals("0123".toByteArray(Charsets.UTF_8), recoveredBody)
            assertEquals(3, flaky.readCount)
            flaky.configure { it.stallAll = true }
            val (cachedCode, cachedBody) = fetchByteRange("bytes=4-7", url, timeoutSeconds = 5L)
            assertEquals(206, cachedCode)
            assertArrayEquals("4567".toByteArray(Charsets.UTF_8), cachedBody)
            assertEquals(3, flaky.readCount)
        }
    }

    @Test
    fun breakerOpensAndRecoversAfterCooldown() = runBlocking {
        val source = GatedByteRangeSource()
        source.configure { it.failAllReads = true }
        withStream(source) { url ->
            val (firstCode, _) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertTrue(firstCode >= 500)
            val afterFirst = source.readCount
            val (secondCode, _) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertTrue(secondCode >= 500)
            assertEquals(afterFirst, source.readCount)
            source.configure { it.failAllReads = false }
            delay(1_200L)
            val (recoveredCode, recoveredBody) = fetchByteRange("bytes=0-3", url, timeoutSeconds = 5L)
            assertEquals(206, recoveredCode)
            assertArrayEquals("0123".toByteArray(Charsets.UTF_8), recoveredBody)
        }
    }

    @Test
    fun throttleReleasesConsumer() = runBlocking {
        val throttle = MediaByteStreamServer.SourceThrottle()
        throttle.configure(1.0)
        val waiting = async(Dispatchers.IO) { throttle.consume(100_000) }
        delay(200L)
        val startedAt = System.nanoTime()
        throttle.configure(0.0)
        waiting.await()
        val elapsedSeconds = (System.nanoTime() - startedAt) / 1_000_000_000.0
        assertTrue("elapsed=$elapsedSeconds", elapsedSeconds < 0.5)
    }
}
