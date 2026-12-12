package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class CallCancelScope {
    private val aborted = AtomicBoolean(false)
    @Volatile
    private var currentCall: okhttp3.Call? = null

    val isAborted: Boolean
        get() = aborted.get()

    fun bind(call: okhttp3.Call) {
        currentCall = call
        if (aborted.get()) {
            call.cancel()
        }
    }

    fun unbind(call: okhttp3.Call) {
        if (currentCall === call) {
            currentCall = null
        }
    }

    fun abort() {
        if (aborted.compareAndSet(false, true)) {
            currentCall?.cancel()
        }
    }
}

object MediaSourceCallCancellation {
    private val threadScope = ThreadLocal<CallCancelScope?>()

    fun current(): CallCancelScope? = threadScope.get()

    fun <T> withScope(scope: CallCancelScope, block: () -> T): T {
        val prev = threadScope.get()
        threadScope.set(scope)
        return try {
            block()
        } finally {
            threadScope.set(prev)
        }
    }
}

object ReconnectBackoffPolicy {
    const val CIRCUIT_BREAKER_THRESHOLD = 3
    const val MAX_TRANSPORT_RETRIES = 2
    const val MIN_BACKOFF_SECONDS = 0.001
    const val MAX_BACKOFF_SECONDS = 5.0
    const val MIN_COOLDOWN_SECONDS = 0.25
    const val COOLDOWN_LATENCY_MULTIPLIER = 10.0
    const val HEDGE_LATENCY_MULTIPLIER = 2.0
    const val SILENCE_TIMEOUT_LATENCY_MULTIPLIER = 3.0

    fun retryDelaySeconds(latencySeconds: Double, retryAttempt: Int): Double {
        if (retryAttempt <= 0) return MIN_BACKOFF_SECONDS
        val scaled = latencySeconds * 2.0.pow((retryAttempt - 1).toDouble())
        return max(min(scaled, MAX_BACKOFF_SECONDS), MIN_BACKOFF_SECONDS)
    }

    fun breakerCooldownSeconds(latencySeconds: Double): Double =
        max(MIN_COOLDOWN_SECONDS, latencySeconds * COOLDOWN_LATENCY_MULTIPLIER)

    fun hedgeDelaySeconds(latencySeconds: Double): Double =
        max(latencySeconds * HEDGE_LATENCY_MULTIPLIER, MIN_BACKOFF_SECONDS)

    fun silenceTimeoutSeconds(baseTimeoutSeconds: Double, latencySeconds: Double): Double =
        max(baseTimeoutSeconds, latencySeconds * SILENCE_TIMEOUT_LATENCY_MULTIPLIER)
}

data class NetworkResiliencePolicy(
    val initialTimeoutMs: Long = 30_000L,
    val degradedTimeoutMs: Long = 10_000L,
    val maxRetriesBeforeDegrade: Int = 1
)

class ResilientMediaByteSource(
    private val delegate: MediaByteSource,
    private val policy: NetworkResiliencePolicy = NetworkResiliencePolicy(),
    private val onTimeoutProfileChanged: ((timeoutMs: Long, degraded: Boolean) -> Unit)? = null
) : MediaByteSource {

    private val cancelled = AtomicBoolean(false)
    private val retryCounter = AtomicInteger(0)
    private val degradedFlag = AtomicBoolean(false)
    private val bytesReadCounter = AtomicLong(0L)

    override val identifier: String
        get() = delegate.identifier

    override val declaredLength: Long?
        get() = delegate.declaredLength

    val retryCount: Int
        get() = retryCounter.get()

    val isDegraded: Boolean
        get() = degradedFlag.get()

    val currentTimeoutMs: Long
        get() = if (degradedFlag.get()) policy.degradedTimeoutMs else policy.initialTimeoutMs

    val totalBytesRead: Long
        get() = bytesReadCounter.get()

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get()) return -1
        var attempt = 0
        val maxAttempts = if (degradedFlag.get()) 1 else 1 + policy.maxRetriesBeforeDegrade
        while (attempt < maxAttempts) {
            if (cancelled.get()) return -1
            if (MediaSourceCallCancellation.current()?.isAborted == true) {
                throw CancellationException("ResilientMediaByteSource call aborted")
            }
            try {
                val got = delegate.readAt(offset, buffer, bufferOffset, length)
                if (got >= 0) {
                    bytesReadCounter.addAndGet(got.toLong())
                    if (degradedFlag.compareAndSet(true, false)) {
                        onTimeoutProfileChanged?.invoke(policy.initialTimeoutMs, false)
                    }
                    return got
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: MediaSourceReadFailureException) {
                if (MediaSourceCallCancellation.current()?.isAborted == true) {
                    throw CancellationException("ResilientMediaByteSource call aborted")
                }
                if (err.failure != MediaSourceReadFailure.TRANSPORT_INTERRUPTED) {
                    throw err
                }
            } catch (_: IOException) {
                if (MediaSourceCallCancellation.current()?.isAborted == true) {
                    throw CancellationException("ResilientMediaByteSource call aborted")
                }
            }
            attempt++
            if (attempt < maxAttempts) {
                retryCounter.incrementAndGet()
            } else {
                if (degradedFlag.compareAndSet(false, true)) {
                    onTimeoutProfileChanged?.invoke(policy.degradedTimeoutMs, true)
                }
            }
        }
        return -1
    }

    override fun cancel() {
        cancelled.set(true)
        delegate.cancel()
    }

    override fun close() {
        cancelled.set(true)
        delegate.close()
    }
}

class HttpRangeByteSource(
    override val identifier: String,
    private val url: String,
    private val client: OkHttpClient,
    private val headers: Map<String, String> = emptyMap(),
    private val knownLength: Long? = null
) : MediaByteSource {

    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var resolvedLength: Long? = knownLength

    private val activeCalls: MutableSet<okhttp3.Call> =
        Collections.newSetFromMap(ConcurrentHashMap<okhttp3.Call, Boolean>())

    override val declaredLength: Long?
        get() {
            if (resolvedLength == null) {
                probeLength()
            }
            return resolvedLength
        }

    private fun probeLength() {
        val reqBuilder = Request.Builder().url(url).head()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val call = client.newCall(reqBuilder.build())
        activeCalls.add(call)
        try {
            runCatching {
                call.execute().use { resp ->
                    if (resp.isSuccessful) {
                        val cl = resp.header("Content-Length")?.toLongOrNull()
                        if (cl != null && cl >= 0L) {
                            resolvedLength = cl
                        }
                    }
                }
            }
        } finally {
            activeCalls.remove(call)
        }
    }

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get() || offset < 0L || length <= 0) return -1
        val cancelScope = MediaSourceCallCancellation.current()
        if (cancelScope?.isAborted == true) {
            throw CancellationException("HttpRangeByteSource call aborted")
        }
        val total = resolvedLength
        if (total != null && offset >= total) return 0
        val end = if (total != null) {
            (offset + length.toLong() - 1L).coerceAtMost(total - 1L)
        } else {
            offset + length.toLong() - 1L
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=$offset-$end")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val call = client.newCall(reqBuilder.build())
        activeCalls.add(call)
        cancelScope?.bind(call)
        return try {
            call.execute().use { resp ->
                if (resp.code == 416) return 0
                if (!resp.isSuccessful) {
                    val classified = MediaSourceReadFailure.fromHttpStatusCode(resp.code)
                    if (classified != null) {
                        throw MediaSourceReadFailureException(classified, "HTTP ${resp.code} reading range $offset-$end")
                    }
                    throw IOException("HTTP ${resp.code} reading range $offset-$end")
                }
                if (resolvedLength == null) {
                    resp.header("Content-Range")?.substringAfter("/")?.toLongOrNull()?.let {
                        resolvedLength = it
                    }
                }
                val stream = resp.body?.byteStream() ?: return 0
                var filled = 0
                while (filled < length && !cancelled.get()) {
                    if (cancelScope?.isAborted == true) {
                        call.cancel()
                        throw CancellationException("HttpRangeByteSource stream aborted")
                    }
                    val n = stream.read(buffer, bufferOffset + filled, length - filled)
                    if (n <= 0) break
                    filled += n
                }
                filled
            }
        } catch (err: IOException) {
            if (cancelScope?.isAborted == true) {
                throw CancellationException("HttpRangeByteSource IO aborted")
            }
            throw err
        } finally {
            cancelScope?.unbind(call)
            activeCalls.remove(call)
        }
    }

    override fun cancel() {
        cancelled.set(true)
        for (c in activeCalls) {
            c.cancel()
        }
    }

    override fun close() {
        cancel()
    }

    fun withReadTimeout(timeoutMs: Long): HttpRangeByteSource {
        val nextClient = client.newBuilder().readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return HttpRangeByteSource(identifier, url, nextClient, headers, resolvedLength)
    }
}
