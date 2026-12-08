package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MediaByteStreamContainerIndexDiagnosticsTests {
    @Test
    fun distinguishesFirstAndSecondOpenRanges() = runBlocking {
        val root = Files.createTempDirectory("enchron_cidx_diag").toFile()
        val server = MediaByteStreamServer(
            readChunkSize = 4L,
            containerIndexCache = ContainerIndexCache(root)
        )
        try {
            val revision = ContentRevision.remote("diagnostic-revision", 12L)
            val expectedRevision = "sha256:${revision.storageKey}"
            val expectedRanges = listOf(
                ContainerIndexDebugRange(0L, 4L, 4L),
                ContainerIndexDebugRange(4L, 8L, 4L)
            )

            val firstSource = ConformanceByteRangeSource(payload = "0123456789ab")
            val firstHandle = server.register(firstSource, "first.mkv")
            firstHandle.useContainerIndex(revision)
            for (range in listOf("bytes=4-7", "bytes=0-3")) {
                val resp = sendConformanceRequest(ConformanceHttpRequest.Range(range), firstHandle.url)
                assertEquals(206, resp.statusCode)
                assertEquals(4, resp.body.size)
            }
            val collecting = firstHandle.debugCounters()?.containerIndexOpen
            assertNotNull(collecting)
            assertEquals(expectedRevision, collecting!!.contentRevision)
            assertFalse(collecting.containerIndexFinished)

            firstHandle.finishContainerIndex()
            val first = firstHandle.debugCounters()?.containerIndexOpen
            firstHandle.release()
            assertNotNull(first)
            assertEquals(collecting.scope, first!!.scope)
            assertEquals(expectedRevision, first.contentRevision)
            assertTrue(first.containerIndexFinished)
            assertTrue(first.cacheHitRanges.isEmpty())
            assertEquals(expectedRanges, first.sourceReadRanges)
            assertEquals(expectedRanges, first.recordedRanges)

            val secondSource = ConformanceByteRangeSource(payload = "abcdefghijkl")
            val secondHandle = server.register(secondSource, "second.mkv")
            try {
                secondHandle.useContainerIndex(revision)
                for (range in listOf("bytes=4-7", "bytes=0-3")) {
                    val resp = sendConformanceRequest(ConformanceHttpRequest.Range(range), secondHandle.url)
                    assertEquals(206, resp.statusCode)
                    assertEquals(4, resp.body.size)
                }
                secondHandle.finishContainerIndex()
                val second = secondHandle.debugCounters()?.containerIndexOpen
                assertNotNull(second)
                assertNotEquals(first.scope, second!!.scope)
                assertEquals(expectedRevision, second.contentRevision)
                assertTrue(second.containerIndexFinished)
                assertEquals(expectedRanges, second.cacheHitRanges)
                assertTrue(second.sourceReadRanges.isEmpty())
                assertTrue(second.recordedRanges.isEmpty())
                assertEquals(listOf(4L until 8L, 0L until 4L), firstSource.requestedRanges)
                assertTrue(secondSource.requestedRanges.isEmpty())
            } finally {
                secondHandle.release()
            }
        } finally {
            server.stopAndWait()
            root.deleteRecursively()
        }
    }
}
