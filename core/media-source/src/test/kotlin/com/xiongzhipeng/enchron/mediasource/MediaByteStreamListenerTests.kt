package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaByteStreamListenerTests {
    @Test
    fun aRegistrationAfterTheListenerDiedServesFromANewListener() = runBlocking {
        val source = ConformanceByteRangeSource()
        val server = MediaByteStreamServer(readChunkSize = 4L)
        val before = server.register(source, "before.bin")
        try {
            val served = sendConformanceRequest(ConformanceHttpRequest.Range("bytes=2-6"), before.url)
            assertEquals(206, served.statusCode)
            assertArrayEquals("23456".toByteArray(Charsets.UTF_8), served.body)

            server.debugCancelListener()

            val after = server.register(source, "after.bin")
            try {
                val reserved = sendConformanceRequest(ConformanceHttpRequest.Range("bytes=2-6"), after.url)
                assertEquals(206, reserved.statusCode)
                assertArrayEquals("23456".toByteArray(Charsets.UTF_8), reserved.body)
            } finally {
                after.release()
            }
        } finally {
            before.release()
            server.stopAndWait()
        }
    }
}
