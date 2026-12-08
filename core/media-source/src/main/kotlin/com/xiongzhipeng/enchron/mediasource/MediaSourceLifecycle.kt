package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

object MediaSourceDebugTrace {
    private val lock = Any()
    private var sinkStorage: ((String) -> Unit)? = null

    fun event(message: () -> String) {
        val sink = synchronized(lock) { sinkStorage } ?: return
        sink(message())
    }

    fun installSink(sink: ((String) -> Unit)?) {
        synchronized(lock) { sinkStorage = sink }
    }
}

interface NetworkConnectivityWaiting {
    suspend fun waitForConnection(timeoutMs: Long): Boolean
}

class MediaAccessLease : AutoCloseable {
    private val acquireOperation: () -> Boolean
    private val releaseOperation: () -> Unit
    private val lock = Any()
    private var active: Boolean

    constructor(release: () -> Unit = {}) {
        acquireOperation = { false }
        releaseOperation = release
        active = true
    }

    private constructor(acquire: () -> Boolean, release: () -> Unit, startActive: Boolean) {
        acquireOperation = acquire
        releaseOperation = release
        active = startActive
    }

    fun ensureActive(): Boolean = synchronized(lock) {
        if (active) return@synchronized true
        if (!acquireOperation()) return@synchronized false
        active = true
        true
    }

    fun release() {
        val shouldRelease = synchronized(lock) {
            if (!active) return@synchronized false
            active = false
            true
        }
        if (shouldRelease) {
            releaseOperation()
        }
    }

    override fun close() {
        release()
    }

    companion object {
        fun acquire(acquire: () -> Boolean, release: () -> Unit): MediaAccessLease? {
            val lease = MediaAccessLease(acquire = acquire, release = release, startActive = false)
            return if (lease.ensureActive()) lease else null
        }
    }
}

class ResolvedMediaSource(
    val url: URI,
    val accessLease: MediaAccessLease? = null,
    val byteStreamHandle: MediaByteStreamHandle? = null
) : AutoCloseable {
    constructor(byteStreamHandle: MediaByteStreamHandle) : this(
        url = byteStreamHandle.url,
        accessLease = null,
        byteStreamHandle = byteStreamHandle
    )

    fun release() {
        accessLease?.release()
        byteStreamHandle?.release()
    }

    override fun close() {
        release()
    }
}

class ResolvedExternalSubtitleSource(
    val id: String,
    val url: URI,
    val displayName: String,
    val versionedIdentity: VersionedMediaIdentity? = null,
    val accessLease: MediaAccessLease? = null,
    val byteStreamHandle: MediaByteStreamHandle? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResolvedExternalSubtitleSource) return false
        return id == other.id &&
            url == other.url &&
            displayName == other.displayName &&
            versionedIdentity == other.versionedIdentity
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + (versionedIdentity?.hashCode() ?: 0)
        return result
    }
}

class ExternalSubtitleDiscovery(
    private val operation: suspend () -> List<ResolvedExternalSubtitleSource>
) {
    class DeadlineExceededException : Exception("External subtitle discovery deadline exceeded")

    val id: UUID = UUID.randomUUID()

    suspend fun resolve(
        deadlineMs: Long = 30_000L,
        discardingLateSources: ((List<ResolvedExternalSubtitleSource>) -> Unit)? = null
    ): List<ResolvedExternalSubtitleSource> {
        coroutineContext.ensureActive()
        val outcome = CompletableDeferred<Result<List<ResolvedExternalSubtitleSource>>>()
        val finished = AtomicBoolean(false)
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun tryFinish(result: Result<List<ResolvedExternalSubtitleSource>>): Boolean {
            if (!finished.compareAndSet(false, true)) return false
            outcome.complete(result)
            return true
        }

        val opJob = workerScope.launch {
            try {
                val sources = operation()
                if (!tryFinish(Result.success(sources))) {
                    if (discardingLateSources != null) {
                        discardingLateSources(sources)
                    } else {
                        for (source in sources) {
                            source.accessLease?.release()
                            source.byteStreamHandle?.release()
                        }
                    }
                }
            } catch (err: Throwable) {
                tryFinish(Result.failure(err))
            }
        }

        val timerJob = workerScope.launch {
            delay(deadlineMs)
            if (tryFinish(Result.failure(DeadlineExceededException()))) {
                opJob.cancel()
            }
        }

        return try {
            val result = outcome.await()
            timerJob.cancel()
            result.getOrThrow()
        } catch (cancelled: CancellationException) {
            tryFinish(Result.failure(cancelled))
            timerJob.cancel()
            opJob.cancel()
            throw cancelled
        }
    }

    override fun equals(other: Any?): Boolean = other is ExternalSubtitleDiscovery && other.id == id
    override fun hashCode(): Int = id.hashCode()
}

class MediaSourcePreparationResources : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MediaSourcePreparationResources>

    private val lock = Any()
    private val handles = ArrayList<MediaByteStreamHandle>()
    private val servers = ArrayList<MediaByteStreamServer>()
    private var cancelled = false

    internal fun hold(server: MediaByteStreamServer) {
        val accepted = synchronized(lock) {
            if (cancelled) return@synchronized false
            if (servers.none { it === server }) {
                servers.add(server)
            }
            true
        }
        if (!accepted) {
            server.stop()
            throw CancellationException("Preparation cancelled")
        }
    }

    internal fun hold(handle: MediaByteStreamHandle) {
        val accepted = synchronized(lock) {
            if (cancelled) return@synchronized false
            handles.add(handle)
            true
        }
        if (!accepted) {
            handle.release()
            throw CancellationException("Preparation cancelled")
        }
    }

    fun cancel() {
        val retiring = synchronized(lock) {
            cancelled = true
            val h = handles.toList()
            val s = servers.toList()
            handles.clear()
            servers.clear()
            Pair(h, s)
        }
        retiring.first.forEach { it.release() }
        retiring.second.forEach { it.stop() }
    }

    fun handOff() {
        synchronized(lock) {
            handles.clear()
            servers.clear()
        }
    }
}

class MediaSourcePreparation {
    private val lock = Any()
    private var currentId: UUID? = null
    private var cancelCurrent: (() -> Unit)? = null
    private var suspended = false

    fun suspend() {
        synchronized(lock) {
            MediaSourceDebugTrace.event { "preparation.suspend suspended=$suspended" }
            suspended = true
        }
        cancel()
    }

    fun resume() {
        synchronized(lock) {
            MediaSourceDebugTrace.event { "preparation.resume" }
            suspended = false
        }
    }

    fun cancel() {
        val action = synchronized(lock) {
            MediaSourceDebugTrace.event { "preparation.cancel hadWork=${currentId != null} suspended=$suspended" }
            currentId = null
            val fn = cancelCurrent
            cancelCurrent = null
            fn
        }
        action?.invoke()
    }

    suspend fun <T> resolve(operation: suspend () -> T): T {
        val previousCancel: (() -> Unit)?
        val id = UUID.randomUUID()
        val resources = MediaSourcePreparationResources()
        val taskRef = AtomicReference<Job?>(null)
        val cancelSelf: () -> Unit = {
            resources.cancel()
            taskRef.get()?.cancel()
        }

        synchronized(lock) {
            MediaSourceDebugTrace.event { "preparation.resolve cancelledPrevious=${currentId != null} suspended=$suspended" }
            if (suspended) throw CancellationException("Preparation is suspended")
            previousCancel = cancelCurrent
            currentId = id
            cancelCurrent = cancelSelf
        }
        previousCancel?.invoke()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val deferred = CompletableDeferred<Result<T>>()
        val job = scope.launch(resources) {
            try {
                ensureActive()
                val value = operation()
                ensureActive()
                deferred.complete(Result.success(value))
            } catch (err: Throwable) {
                deferred.complete(Result.failure(err))
            }
        }
        taskRef.set(job)

        val stillCurrent = synchronized(lock) { currentId == id }
        if (!stillCurrent) {
            cancelSelf()
        }

        try {
            val result = withContext(coroutineContext) {
                try {
                    deferred.await()
                } catch (cancelled: CancellationException) {
                    cancelSelf()
                    throw cancelled
                }
            }
            val valid = synchronized(lock) {
                val ok = currentId == id && !job.isCancelled
                if (currentId == id) {
                    currentId = null
                    cancelCurrent = null
                }
                ok
            }
            if (!valid) {
                resources.cancel()
                throw CancellationException("Preparation replaced or cancelled")
            }
            if (result.isSuccess) {
                resources.handOff()
                return result.getOrThrow()
            } else {
                resources.cancel()
                throw result.exceptionOrNull() ?: CancellationException("Preparation failed")
            }
        } catch (err: Throwable) {
            resources.cancel()
            val isStillCurrent = synchronized(lock) {
                val ok = currentId == id && !job.isCancelled
                if (currentId == id) {
                    currentId = null
                    cancelCurrent = null
                }
                ok
            }
            if (!isStillCurrent || err is CancellationException) {
                throw CancellationException("Preparation cancelled", err)
            }
            throw err
        }
    }
}
