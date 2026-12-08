package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MediaByteStreamConformanceTests {
    private enum class RequestShape {
        NO_RANGE,
        CLOSED,
        OPEN_ENDED,
        ZERO_BASED_OPEN_ENDED,
        SUFFIX,
        LAST_BYTE,
        END_PAST_LENGTH,
        STARTS_AT_LENGTH,
        BEYOND_LENGTH,
        MULTIPLE_RANGES;

        fun toRequest(): ConformanceHttpRequest = when (this) {
            NO_RANGE -> ConformanceHttpRequest.Get
            CLOSED -> ConformanceHttpRequest.Range("bytes=2-6")
            OPEN_ENDED -> ConformanceHttpRequest.Range("bytes=4-")
            ZERO_BASED_OPEN_ENDED -> ConformanceHttpRequest.Range("bytes=0-")
            SUFFIX -> ConformanceHttpRequest.Range("bytes=-3")
            LAST_BYTE -> ConformanceHttpRequest.Range("bytes=9-9")
            END_PAST_LENGTH -> ConformanceHttpRequest.Range("bytes=8-14")
            STARTS_AT_LENGTH -> ConformanceHttpRequest.Range("bytes=10-")
            BEYOND_LENGTH -> ConformanceHttpRequest.Range("bytes=12-14")
            MULTIPLE_RANGES -> ConformanceHttpRequest.Range("bytes=0-1,4-5")
        }
    }

    private data class ExpectedResponse(
        val statusCode: Int,
        val contentRange: String?,
        val contentLength: Int?,
        val body: ByteArray
    )

    private fun expectedFor(request: RequestShape, source: ConformanceSourceShape): ExpectedResponse {
        fun resp(status: Int, cr: String?, cl: Int?, body: String) =
            ExpectedResponse(status, cr, cl, body.toByteArray(Charsets.UTF_8))
        if (source == ConformanceSourceShape.SEQUENTIAL) {
            return when (request) {
                RequestShape.NO_RANGE, RequestShape.ZERO_BASED_OPEN_ENDED -> resp(200, null, null, "0123456789")
                else -> resp(416, null, 0, "")
            }
        }
        return when (request) {
            RequestShape.NO_RANGE -> resp(200, null, 10, "0123456789")
            RequestShape.CLOSED -> resp(206, "bytes 2-6/10", 5, "23456")
            RequestShape.OPEN_ENDED -> resp(206, "bytes 4-9/10", 6, "456789")
            RequestShape.ZERO_BASED_OPEN_ENDED -> resp(206, "bytes 0-9/10", 10, "0123456789")
            RequestShape.SUFFIX -> resp(206, "bytes 7-9/10", 3, "789")
            RequestShape.LAST_BYTE -> resp(206, "bytes 9-9/10", 1, "9")
            RequestShape.END_PAST_LENGTH -> resp(206, "bytes 8-9/10", 2, "89")
            RequestShape.STARTS_AT_LENGTH, RequestShape.BEYOND_LENGTH -> resp(416, "bytes */10", 0, "")
            RequestShape.MULTIPLE_RANGES -> resp(416, null, 0, "")
        }
    }

    private suspend fun observe(
        source: ConformanceByteRangeSource,
        request: RequestShape,
        readChunkSize: Long
    ): ConformanceHttpObservation {
        val server = MediaByteStreamServer(readChunkSize = readChunkSize)
        val handle = server.register(source, "contract.bin")
        return try {
            sendConformanceRequest(request.toRequest(), handle.url)
        } finally {
            handle.release()
            server.stopAndWait()
        }
    }

    @Test
    fun requestSourceMatrix() = runBlocking {
        for (request in RequestShape.entries) {
            for (sourceShape in ConformanceSourceShape.entries) {
                val response = observe(ConformanceByteRangeSource(shape = sourceShape), request, 3L)
                val expected = expectedFor(request, sourceShape)
                val label = "request=$request source=$sourceShape"
                assertEquals(label, expected.statusCode, response.statusCode)
                assertEquals(label, expected.contentRange, response.contentRange)
                assertEquals(label, expected.contentLength, response.contentLength)
                assertArrayEquals(label, expected.body, response.body)
            }
        }
    }

    @Test
    fun zeroLengthHintRemainsNonAuthoritative() = runBlocking {
        val source = ConformanceByteRangeSource(shape = ConformanceSourceShape.ZERO_LENGTH_HINT)
        val response = observe(source, RequestShape.OPEN_ENDED, 3L)
        assertEquals(206, response.statusCode)
        assertEquals("bytes 4-9/10", response.contentRange)
        assertArrayEquals("456789".toByteArray(Charsets.UTF_8), response.body)
        assertEquals(4L, source.requestedRanges.first().first)
    }

    @Test
    fun openRangeDoesNotStopAtFirstResponseBody() = runBlocking {
        val source = ConformanceByteRangeSource(
            shape = ConformanceSourceShape.UNKNOWN_LENGTH_SEEKABLE,
            behavior = ConformanceSourceBehavior.LimitEveryRead(2)
        )
        val response = observe(source, RequestShape.OPEN_ENDED, 4L)
        assertEquals(206, response.statusCode)
        assertEquals("bytes 4-9/10", response.contentRange)
        assertArrayEquals("456789".toByteArray(Charsets.UTF_8), response.body)
        assertTrue(source.requestedRanges.size >= 3)
        assertTrue(source.requestedRanges.all { (it.last - it.first + 1L) <= 4L })
    }

    @Test
    fun paddedOutOfBoundsReadIsRejected() = runBlocking {
        val source = ConformanceByteRangeSource(
            shape = ConformanceSourceShape.LARGE_LENGTH_HINT,
            behavior = ConformanceSourceBehavior.PadPastEnd(0)
        )
        val response = observe(source, RequestShape.STARTS_AT_LENGTH, 4L)
        assertEquals(listOf(10L until 14L), source.requestedRanges)
        assertEquals(416, response.statusCode)
        assertEquals("bytes */10", response.contentRange)
        assertTrue(response.body.isEmpty())
    }

    @Test
    fun truncatedRangeFailsTheTransfer() = runBlocking {
        val source = ConformanceByteRangeSource(
            shape = ConformanceSourceShape.UNKNOWN_LENGTH_SEEKABLE,
            behavior = ConformanceSourceBehavior.TruncateAndFail(6L)
        )
        try {
            observe(source, RequestShape.CLOSED, 3L)
            fail("The server completed a response after the source truncated its range")
        } catch (_: Throwable) {
            assertEquals(listOf(2L until 5L, 5L until 7L, 6L until 7L), source.requestedRanges)
        }
    }

    @Test
    fun headUsesOnlyPreviouslyObservedSourceLength() = runBlocking {
        val source = ConformanceByteRangeSource(shape = ConformanceSourceShape.LARGE_LENGTH_HINT)
        val server = MediaByteStreamServer(readChunkSize = 3L)
        val handle = server.register(source, "contract.bin")
        try {
            val firstHead = sendConformanceRequest(ConformanceHttpRequest.Head, handle.url)
            assertEquals(200, firstHead.statusCode)
            assertNull(firstHead.contentLength)
            assertTrue(source.requestedRanges.isEmpty())

            val rangeResp = sendConformanceRequest(ConformanceHttpRequest.Range("bytes=2-5"), handle.url)
            assertEquals("bytes 2-5/10", rangeResp.contentRange)

            val learnedHead = sendConformanceRequest(ConformanceHttpRequest.Head, handle.url)
            assertEquals(200, learnedHead.statusCode)
            assertEquals(10, learnedHead.contentLength)
        } finally {
            handle.release()
            server.stopAndWait()
        }
    }

    @Test
    fun registrationPreservesBufferDepth() = runBlocking {
        val depths = listOf(
            MediaByteBufferDepth.None,
            MediaByteBufferDepth.Automatic,
            MediaByteBufferDepth.Bytes(64L * 1_024L)
        )
        for (depth in depths) {
            val server = MediaByteStreamServer(readChunkSize = 4L)
            val handle = server.register(ConformanceByteRangeSource(payload = "0"), "policy.bin", depth)
            try {
                assertEquals(depth, handle.preferredBufferDepth)
            } finally {
                handle.release()
                server.stopAndWait()
            }
        }
    }
}
