package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaByteStreamReleaseTests {
    private class ReleaseBox {
        private val lock = Any()
        private var readStarted = false
        private var readOutcome: String? = null

        val started: Boolean get() = synchronized(lock) { readStarted }
        val outcome: String? get() = synchronized(lock) { readOutcome }

        fun markStarted() {
            synchronized(lock) { readStarted = true }
        }

        fun setOutcome(value: String) {
            synchronized(lock) { readOutcome = value }
        }
    }

    @Test
    fun releasingTheHandleCancelsAnUnansweredRead() = runBlocking {
        val box = ReleaseBox()
        val source = ConformanceByteRangeSource(
            payload = "",
            announcedLength = 4_194_304L,
            customRead = { range ->
                box.markStarted()
                try {
                    delay(30_000L)
                    box.setOutcome("completed")
                } catch (err: Throwable) {
                    box.setOutcome("cancelled")
                    throw err
                }
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                MediaByteRangeRead(ByteArray(count), 4_194_304L, true)
            }
        )
        val server = MediaByteStreamServer(readChunkSize = 1_048_576L)
        val handle = server.register(source, "hang.bin")
        val client = async(Dispatchers.IO) {
            runCatching {
                sendConformanceRequest(ConformanceHttpRequest.Range("bytes=0-"), handle.url, timeoutSeconds = 10L).body.size
            }.getOrNull()
        }
        val startDeadline = System.nanoTime() + 3_000_000_000L
        while (!box.started && System.nanoTime() < startDeadline) {
            delay(20L)
        }
        assertTrue(box.started)
        handle.release()
        val outcomeDeadline = System.nanoTime() + 2_000_000_000L
        while (box.outcome == null && System.nanoTime() < outcomeDeadline) {
            delay(20L)
        }
        assertEquals("the source read outlived the released handle: ${box.outcome}", "cancelled", box.outcome)
        client.cancel()
        runCatching { client.await() }
        server.stopAndWait()
    }
}
