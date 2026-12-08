package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PlaybackSourceAccessTests {
    @Test
    fun leaseLifecycleAndOwnership() {
        val serial = AtomicInteger(0)
        val lease = MediaAccessLease { serial.incrementAndGet() }
        lease.release()
        lease.release()
        assertEquals(1, serial.get())

        val acquired = AtomicInteger(0)
        val released = AtomicInteger(0)
        val retryable = MediaAccessLease.acquire(
            acquire = {
                acquired.incrementAndGet()
                true
            },
            release = { released.incrementAndGet() }
        )
        assertNotNull(retryable)
        assertEquals(1, acquired.get())
        retryable!!.release()
        assertEquals(1, released.get())
        assertTrue(retryable.ensureActive())
        assertEquals(2, acquired.get())
        retryable.release()
        assertEquals(2, released.get())

        val concurrent = AtomicInteger(0)
        val shared = MediaAccessLease { concurrent.incrementAndGet() }
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(64)
        repeat(64) {
            pool.execute {
                shared.release()
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(1, concurrent.get())

        val url = URI("http://127.0.0.1/media")
        val owned = AtomicInteger(0)
        val ownedSource = ResolvedMediaSource(url = url, accessLease = MediaAccessLease { owned.incrementAndGet() })
        assertNotNull(ownedSource.accessLease)
        assertEquals(0, owned.get())
        ownedSource.close()
        assertEquals(1, owned.get())

        val manual = AtomicInteger(0)
        val explicitSource = ResolvedMediaSource(url = url, accessLease = MediaAccessLease { manual.incrementAndGet() })
        val access = explicitSource.accessLease!!
        access.release()
        access.release()
        explicitSource.close()
        assertEquals(1, manual.get())

        val oneShot = ResolvedMediaSource(url = url, accessLease = MediaAccessLease {}).accessLease!!
        oneShot.release()
        assertFalse(oneShot.ensureActive())
    }
}
