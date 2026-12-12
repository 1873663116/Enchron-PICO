package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class EnvironmentSceneRepositoryTest {

    private class FakePreparedScene(
        override val environment: CinemaEnvironmentId
    ) : PreparedEnvironmentScene {
        val reuseCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)

        override fun prepareForReuse() {
            reuseCount.incrementAndGet()
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun prefetchStoresAndRecyclesPreparedSceneWithoutReloading() = runBlocking {
        val loadCount = AtomicInteger(0)
        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                loadCount.incrementAndGet()
                FakePreparedScene(env)
            }
        )

        val ready = repo.waitForPrefetch(CinemaEnvironmentId.QUIET_ROOM, EnvironmentAppearance.LIGHT)
        assertTrue(ready)
        assertTrue(repo.isPrepared(CinemaEnvironmentId.QUIET_ROOM))
        assertEquals(1, loadCount.get())

        val first = repo.takeReadyPrepared(CinemaEnvironmentId.QUIET_ROOM) as? FakePreparedScene
        assertNotNull(first)
        assertFalse(repo.isPrepared(CinemaEnvironmentId.QUIET_ROOM))

        repo.returnPrepared(CinemaEnvironmentId.QUIET_ROOM, first!!)
        assertEquals(1, first.reuseCount.get())
        assertEquals(0, first.closeCount.get())
        assertTrue(repo.isPrepared(CinemaEnvironmentId.QUIET_ROOM))

        val second = repo.takeOrLoad(CinemaEnvironmentId.QUIET_ROOM, EnvironmentAppearance.LIGHT) as? FakePreparedScene
        assertSame(first, second)
        assertEquals(1, loadCount.get())

        repo.returnPrepared(CinemaEnvironmentId.QUIET_ROOM, second!!)
        repo.evictAll()
        assertFalse(repo.isPrepared(CinemaEnvironmentId.QUIET_ROOM))
        assertEquals(1, first.closeCount.get())
    }

    @Test
    fun foregroundDemandCancelsCompetingBackgroundPrefetchInsteadOfBlocking() = runBlocking {
        val quietRoomStarted = CompletableDeferred<Unit>()
        val quietRoomCancelled = CompletableDeferred<Unit>()
        val tidalLoads = AtomicInteger(0)

        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                if (env == CinemaEnvironmentId.QUIET_ROOM) {
                    quietRoomStarted.complete(Unit)
                    try {
                        delay(10_000L)
                        FakePreparedScene(env)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        quietRoomCancelled.complete(Unit)
                        throw e
                    }
                } else {
                    tidalLoads.incrementAndGet()
                    FakePreparedScene(env)
                }
            }
        )

        repo.prefetch(listOf(CinemaEnvironmentId.QUIET_ROOM), EnvironmentPrefetchOwner.VIEWS)
        quietRoomStarted.await()

        val ready = repo.waitForPrefetch(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK)
        assertTrue(ready)
        assertEquals(1, tidalLoads.get())
        assertTrue(repo.isPrepared(CinemaEnvironmentId.TIDAL))
        quietRoomCancelled.await()
        assertFalse(repo.isPrepared(CinemaEnvironmentId.QUIET_ROOM))
    }

    @Test
    fun prefetchWhileSceneCheckedOutSkipsDuplicateReloadAndReusesReturnedScene() = runBlocking {
        val loadCount = AtomicInteger(0)
        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                loadCount.incrementAndGet()
                FakePreparedScene(env)
            }
        )

        assertTrue(repo.waitForPrefetch(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK))
        assertEquals(1, loadCount.get())

        val checkedOut = repo.takeReadyPrepared(CinemaEnvironmentId.TIDAL) as? FakePreparedScene
        assertNotNull(checkedOut)
        assertFalse(repo.isPrepared(CinemaEnvironmentId.TIDAL))

        repo.prefetch(listOf(CinemaEnvironmentId.TIDAL), EnvironmentPrefetchOwner.APP, EnvironmentAppearance.DARK)
        delay(60L)
        assertEquals(1, loadCount.get())
        assertFalse(repo.isPrepared(CinemaEnvironmentId.TIDAL))

        repo.returnPrepared(CinemaEnvironmentId.TIDAL, checkedOut!!)
        assertEquals(0, checkedOut.closeCount.get())
        assertEquals(1, checkedOut.reuseCount.get())
        assertTrue(repo.isPrepared(CinemaEnvironmentId.TIDAL))

        val reused = repo.takeOrLoad(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK)
        assertSame(checkedOut, reused)
        assertEquals(1, loadCount.get())
    }
}
