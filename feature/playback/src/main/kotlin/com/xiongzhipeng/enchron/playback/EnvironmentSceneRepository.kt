package com.xiongzhipeng.enchron.playback

import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.scene.quietroom.LoadedQuietRoomScene
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomSceneLoader
import com.xiongzhipeng.enchron.scene.tidal.LoadedTidalScene
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.TidalSceneLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class EnvironmentPrefetchOwner {
    APP,
    VIEWS,
    SESSION
}

interface PreparedEnvironmentScene : AutoCloseable {
    val environment: CinemaEnvironmentId
    fun prepareForReuse()

    class QuietRoom(val scene: LoadedQuietRoomScene) : PreparedEnvironmentScene {
        override val environment: CinemaEnvironmentId = CinemaEnvironmentId.QUIET_ROOM
        override fun prepareForReuse() {
            runCatching { scene.rootEntity.removeFromParent() }
            runCatching { scene.prepareForReuse() }
        }

        override fun close() {
            runCatching { scene.close() }
        }
    }

    class Tidal(val scene: LoadedTidalScene) : PreparedEnvironmentScene {
        override val environment: CinemaEnvironmentId = CinemaEnvironmentId.TIDAL
        override fun prepareForReuse() {
            runCatching { scene.rootEntity.removeFromParent() }
            runCatching { scene.prepareForReuse() }
        }

        override fun close() {
            runCatching { scene.close() }
        }
    }
}

class EnvironmentSceneRepository(
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val loader: suspend (CinemaEnvironmentId, EnvironmentAppearance) -> PreparedEnvironmentScene? = { env, appearance ->
        defaultLoad(env, appearance)
    }
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val warmCache = EnvironmentWarmCache<PreparedEnvironmentScene>()
    private val inFlight = LinkedHashMap<CinemaEnvironmentId, Deferred<PreparedEnvironmentScene?>>()
    private val activeOwners = LinkedHashMap<CinemaEnvironmentId, MutableSet<EnvironmentPrefetchOwner>>()
    private val foregroundDemands = LinkedHashSet<CinemaEnvironmentId>()
    private val checkedOutCounts = HashMap<CinemaEnvironmentId, Int>()
    private val returnWaiters = HashMap<CinemaEnvironmentId, MutableList<CompletableDeferred<Unit>>>()
    private var backgroundPrefetchJob: Job? = null
    private var cacheGeneration: Long = 0L

    private val _preparedEnvironments = MutableStateFlow<Set<CinemaEnvironmentId>>(emptySet())
    val preparedEnvironments: StateFlow<Set<CinemaEnvironmentId>> = _preparedEnvironments.asStateFlow()

    private val _loadingEnvironments = MutableStateFlow<Set<CinemaEnvironmentId>>(emptySet())
    val loadingEnvironments: StateFlow<Set<CinemaEnvironmentId>> = _loadingEnvironments.asStateFlow()

    fun canonicalKey(environment: CinemaEnvironmentId): CinemaEnvironmentId {
        return when (environment) {
            CinemaEnvironmentId.QUIET_ROOM,
            CinemaEnvironmentId.OCEAN -> CinemaEnvironmentId.QUIET_ROOM
            CinemaEnvironmentId.TIDAL -> CinemaEnvironmentId.TIDAL
        }
    }

    fun isPrepared(environment: CinemaEnvironmentId): Boolean {
        val key = canonicalKey(environment)
        return synchronized(lock) { warmCache.isPrepared(key) }
    }

    fun prefetch(
        environments: List<CinemaEnvironmentId>,
        owner: EnvironmentPrefetchOwner,
        appearance: EnvironmentAppearance = EnvironmentAppearance.DARK
    ) {
        val ordered = environments.map { canonicalKey(it) }.distinct()
        if (ordered.isEmpty()) return
        val toLoad = synchronized(lock) {
            for (env in ordered) {
                activeOwners.getOrPut(env) { LinkedHashSet() }.add(owner)
            }
            ordered.filter { !warmCache.isPrepared(it) && (checkedOutCounts[it] ?: 0) <= 0 }
        }
        if (toLoad.isEmpty()) return
        val previousJob = synchronized(lock) {
            val prev = backgroundPrefetchJob
            val job = scope.launch {
                for (env in toLoad) {
                    if (isPrepared(env)) continue
                    val deferred = getOrStartLoadLocked(env, appearance, foreground = false)
                    runCatching { deferred.await() }
                }
            }
            backgroundPrefetchJob = job
            prev
        }
        previousJob?.cancel()
    }

    suspend fun waitForPrefetch(
        environment: CinemaEnvironmentId,
        appearance: EnvironmentAppearance = EnvironmentAppearance.DARK
    ): Boolean {
        val key = canonicalKey(environment)
        if (isPrepared(key)) return true
        val returnWaiter = synchronized(lock) {
            if (!warmCache.isPrepared(key) && (checkedOutCounts[key] ?: 0) > 0 && inFlight[key] == null) {
                CompletableDeferred<Unit>().also { waiter ->
                    returnWaiters.getOrPut(key) { mutableListOf() }.add(waiter)
                }
            } else {
                null
            }
        }
        if (returnWaiter != null) {
            withTimeoutOrNull(350L) { returnWaiter.await() }
            synchronized(lock) {
                returnWaiters[key]?.remove(returnWaiter)
                if (returnWaiters[key]?.isEmpty() == true) {
                    returnWaiters.remove(key)
                }
            }
            if (isPrepared(key)) return true
        }
        val deferred = getOrStartLoadLocked(key, appearance, foreground = true)
        return try {
            val loaded = deferred.await()
            loaded != null || isPrepared(key)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            isPrepared(key)
        } finally {
            synchronized(lock) {
                foregroundDemands.remove(key)
            }
        }
    }

    fun takeReadyPrepared(environment: CinemaEnvironmentId): PreparedEnvironmentScene? {
        val key = canonicalKey(environment)
        return synchronized(lock) {
            val taken = warmCache.takeReadyPrepared(key)
            if (taken != null) {
                checkedOutCounts[key] = (checkedOutCounts[key] ?: 0) + 1
                syncObservedSetsLocked()
            }
            taken
        }
    }

    suspend fun takeOrLoad(
        environment: CinemaEnvironmentId,
        appearance: EnvironmentAppearance = EnvironmentAppearance.DARK
    ): PreparedEnvironmentScene? {
        takeReadyPrepared(environment)?.let { return it }
        waitForPrefetch(environment, appearance)
        return takeReadyPrepared(environment)
    }

    fun returnPrepared(
        environment: CinemaEnvironmentId,
        resource: PreparedEnvironmentScene,
        owner: EnvironmentPrefetchOwner = EnvironmentPrefetchOwner.APP
    ) {
        val key = canonicalKey(environment)
        resource.prepareForReuse()
        var duplicateToClose: PreparedEnvironmentScene? = null
        val waitersToNotify: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            val remaining = (checkedOutCounts[key] ?: 0) - 1
            if (remaining > 0) {
                checkedOutCounts[key] = remaining
            } else {
                checkedOutCounts.remove(key)
            }
            activeOwners.getOrPut(key) { LinkedHashSet() }.add(owner)
            if (warmCache.isPrepared(key)) {
                duplicateToClose = resource
            } else {
                warmCache.returnPrepared(key, resource)
                syncObservedSetsLocked()
            }
            waitersToNotify = returnWaiters.remove(key).orEmpty()
        }
        waitersToNotify.forEach { it.complete(Unit) }
        duplicateToClose?.let { runCatching { it.close() } }
    }

    fun releaseOwner(owner: EnvironmentPrefetchOwner) {
        val toClose = mutableListOf<PreparedEnvironmentScene>()
        val toCancel = mutableListOf<Deferred<PreparedEnvironmentScene?>>()
        synchronized(lock) {
            val iterator = activeOwners.entries.iterator()
            while (iterator.hasNext()) {
                val (env, owners) = iterator.next()
                owners.remove(owner)
                if (owners.isEmpty() && env !in foregroundDemands) {
                    iterator.remove()
                    inFlight.remove(env)?.let { toCancel.add(it) }
                    warmCache.takeReadyPrepared(env)?.let { toClose.add(it) }
                }
            }
            syncObservedSetsLocked()
        }
        toCancel.forEach { it.cancel() }
        toClose.forEach { runCatching { it.close() } }
    }

    fun evictAll() {
        val toClose = mutableListOf<PreparedEnvironmentScene>()
        val toCancel = mutableListOf<Deferred<PreparedEnvironmentScene?>>()
        val waitersToNotify = mutableListOf<CompletableDeferred<Unit>>()
        val bgJob: Job?
        synchronized(lock) {
            cacheGeneration += 1L
            bgJob = backgroundPrefetchJob
            backgroundPrefetchJob = null
            toCancel.addAll(inFlight.values)
            inFlight.clear()
            foregroundDemands.clear()
            activeOwners.clear()
            checkedOutCounts.clear()
            returnWaiters.values.forEach { waitersToNotify.addAll(it) }
            returnWaiters.clear()
            for (env in CinemaEnvironmentId.entries) {
                warmCache.takeReadyPrepared(env)?.let { toClose.add(it) }
            }
            warmCache.evictAll()
            syncObservedSetsLocked()
        }
        waitersToNotify.forEach { it.complete(Unit) }
        bgJob?.cancel()
        toCancel.forEach { it.cancel() }
        toClose.forEach { runCatching { it.close() } }
    }

    private fun getOrStartLoadLocked(
        key: CinemaEnvironmentId,
        appearance: EnvironmentAppearance,
        foreground: Boolean
    ): Deferred<PreparedEnvironmentScene?> {
        val toCancel = mutableListOf<Deferred<PreparedEnvironmentScene?>>()
        var bgToCancel: Job? = null
        val deferred = synchronized(lock) {
            if (foreground) {
                foregroundDemands.add(key)
                bgToCancel = backgroundPrefetchJob
                backgroundPrefetchJob = null
                val it = inFlight.entries.iterator()
                while (it.hasNext()) {
                    val (otherKey, otherDeferred) = it.next()
                    if (otherKey != key && otherKey !in foregroundDemands) {
                        toCancel.add(otherDeferred)
                        it.remove()
                    }
                }
            }
            val existing = inFlight[key]
            if (existing != null && !existing.isCancelled && !existing.isCompleted) {
                return@synchronized existing
            }
            val startGen = cacheGeneration
            val created = scope.async {
                var loaded: PreparedEnvironmentScene? = null
                try {
                    loaded = loader(key, appearance)
                } catch (cancelled: CancellationException) {
                    synchronized(lock) {
                        if (inFlight[key] === coroutineContext[Job]) {
                            inFlight.remove(key)
                            syncObservedSetsLocked()
                        }
                    }
                    throw cancelled
                } catch (_: Throwable) {
                    loaded = null
                }
                var discardToClose: PreparedEnvironmentScene? = null
                synchronized(lock) {
                    if (inFlight[key] === coroutineContext[Job]) {
                        inFlight.remove(key)
                    }
                    val result = loaded
                    if (result != null) {
                        if (cacheGeneration != startGen || warmCache.isPrepared(key)) {
                            discardToClose = result
                        } else {
                            warmCache.storePrepared(key, result)
                        }
                    }
                    syncObservedSetsLocked()
                }
                discardToClose?.let { runCatching { it.close() } }
                loaded
            }
            inFlight[key] = created
            syncObservedSetsLocked()
            created
        }
        bgToCancel?.cancel()
        toCancel.forEach { it.cancel() }
        return deferred
    }

    private fun syncObservedSetsLocked() {
        val prepared = LinkedHashSet<CinemaEnvironmentId>()
        for (env in CinemaEnvironmentId.entries) {
            val key = canonicalKey(env)
            if (warmCache.isPrepared(key)) {
                prepared.add(key)
            }
        }
        _preparedEnvironments.value = prepared
        _loadingEnvironments.value = inFlight.keys.toSet()
    }

    companion object {
        val shared: EnvironmentSceneRepository = EnvironmentSceneRepository()

        private suspend fun defaultLoad(
            environment: CinemaEnvironmentId,
            appearance: EnvironmentAppearance
        ): PreparedEnvironmentScene? {
            return when (environment) {
                CinemaEnvironmentId.QUIET_ROOM,
                CinemaEnvironmentId.OCEAN -> {
                    QuietRoomSceneLoader.loadSuspend(
                        bundleLoader = {
                            withContext(Dispatchers.IO) {
                                AssetBundle.load(QuietRoomEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
                            }
                        }
                    )?.let { PreparedEnvironmentScene.QuietRoom(it) }
                }
                CinemaEnvironmentId.TIDAL -> {
                    TidalSceneLoader.loadSuspend(
                        initialAppearance = appearance,
                        bundleLoader = {
                            withContext(Dispatchers.IO) {
                                AssetBundle.load(TidalEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
                            }
                        }
                    )?.let { PreparedEnvironmentScene.Tidal(it) }
                }
            }
        }
    }
}
