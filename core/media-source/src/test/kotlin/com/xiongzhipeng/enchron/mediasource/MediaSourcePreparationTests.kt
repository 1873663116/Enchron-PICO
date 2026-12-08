package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class MediaSourcePreparationTests {
    @Test
    fun preparationLifecycle() = runBlocking {
        val preparation = MediaSourcePreparation()
        var didRun = false
        preparation.suspend()
        try {
            preparation.resolve {
                didRun = true
                "unexpected"
            }
            fail("Expected CancellationException while suspended")
        } catch (_: CancellationException) {
        }
        assertFalse(didRun)
        preparation.resume()
        assertEquals("ready", preparation.resolve { "ready" })

        for (shouldThrow in listOf(false, true)) {
            val waiting = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val old = async(Dispatchers.Default) {
                preparation.resolve {
                    waiting.complete(Unit)
                    try {
                        gate.await()
                    } catch (_: CancellationException) {
                    }
                    if (shouldThrow) throw IOException("cannotConnectToHost")
                    "old"
                }
            }
            waiting.await()
            if (!shouldThrow) preparation.cancel()
            val next = preparation.resolve { "new" }
            gate.complete(Unit)
            assertEquals("new", next)
            try {
                old.await()
                fail("Expected CancellationException for stale resolve")
            } catch (_: CancellationException) {
            }
        }
    }

    @Test
    fun discoveryAccessLifecycle() = runBlocking {
        val readyCount = AtomicInteger(0)
        val ready = ExternalSubtitleDiscovery {
            listOf(
                ResolvedExternalSubtitleSource(
                    id = "ready",
                    url = URI("file:///Movie.srt"),
                    displayName = "Movie.srt",
                    accessLease = MediaAccessLease { readyCount.incrementAndGet() }
                )
            )
        }
        val sources = ready.resolve()
        assertEquals(listOf("ready"), sources.map { it.id })
        assertEquals(0, readyCount.get())
        sources.first().accessLease?.release()
        assertEquals(1, readyCount.get())

        for (useDeadline in listOf(true, false)) {
            supervisorScope {
                val waiting = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                val releases = AtomicInteger(0)
                val discovery = ExternalSubtitleDiscovery {
                    waiting.complete(Unit)
                    while (!gate.isCompleted) {
                        Thread.sleep(5)
                    }
                    listOf(
                        ResolvedExternalSubtitleSource(
                            id = "late",
                            url = URI("file:///Movie.srt"),
                            displayName = "Movie.srt",
                            accessLease = MediaAccessLease { releases.incrementAndGet() }
                        )
                    )
                }
                val resolving = async(Dispatchers.IO) {
                    if (useDeadline) discovery.resolve(deadlineMs = 30L) else discovery.resolve()
                }
                waiting.await()
                if (!useDeadline) resolving.cancel()
                try {
                    resolving.await()
                    fail("Timed out or cancelled subtitle discovery returned a source")
                } catch (err: Throwable) {
                    if (useDeadline) {
                        assertTrue(err is ExternalSubtitleDiscovery.DeadlineExceededException)
                        assertEquals(0, releases.get())
                    } else {
                        assertTrue(err is CancellationException)
                    }
                }
                gate.complete(Unit)
                val deadline = System.nanoTime() + 1_000_000_000L
                while (releases.get() == 0 && System.nanoTime() < deadline) {
                    delay(10L)
                }
                assertEquals(1, releases.get())
            }
        }
    }
}
