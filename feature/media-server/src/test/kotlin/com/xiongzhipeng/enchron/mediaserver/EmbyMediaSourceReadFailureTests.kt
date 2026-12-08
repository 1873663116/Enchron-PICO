package com.xiongzhipeng.enchron.mediaserver

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import javax.net.ssl.SSLHandshakeException

class EmbyMediaSourceReadFailureTests {
    @Test
    fun httpFailures() {
        val cases = listOf(
            401 to MediaSourceReadFailure.ACCESS_DENIED,
            404 to MediaSourceReadFailure.RESOURCE_MISSING,
            503 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED
        )
        for ((status, expected) in cases) {
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(status))
            server.start()
            try {
                val source = MediaServerByteSource(
                    streamUrl = server.url("/video.mkv").toString(),
                    accessToken = "test-token",
                    contentLength = 1L,
                    clientOverride = OkHttpClient()
                )
                var caught: MediaSourceReadFailureException? = null
                try {
                    source.readRange(0L, 1L)
                } catch (err: MediaSourceReadFailureException) {
                    caught = err
                }
                assertNotNull("Expected failure for HTTP $status", caught)
                assertEquals(expected, caught?.failure)
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun tlsFailure() {
        val failingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw SSLHandshakeException("certificate validation failed") })
            .build()
        val source = MediaServerByteSource(
            streamUrl = "https://emby.example.test/video.mkv",
            accessToken = "test-token",
            contentLength = 1L,
            clientOverride = failingClient
        )
        var caught: MediaSourceReadFailureException? = null
        try {
            source.readRange(0L, 1L)
        } catch (err: MediaSourceReadFailureException) {
            caught = err
        }
        assertNotNull(caught)
        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, caught?.failure)
    }

    @Test
    fun malformedResponse() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
        server.start()
        try {
            val source = MediaServerByteSource(
                streamUrl = server.url("/video.mkv").toString(),
                accessToken = "test-token",
                contentLength = 1L,
                clientOverride = OkHttpClient()
            )
            var caught: MediaSourceReadFailureException? = null
            try {
                source.readRange(0L, 1L)
            } catch (err: MediaSourceReadFailureException) {
                caught = err
            }
            assertNotNull(caught)
            assertEquals(MediaSourceReadFailure.INVALID_DATA, caught?.failure)
        } finally {
            server.shutdown()
        }
    }
}
