package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.StreamCorruptedException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

interface MediaTraceBridge {
    fun beginSection(name: String)
    fun endSection()
    fun beginAsyncSection(name: String, cookie: Int)
    fun endAsyncSection(name: String, cookie: Int)
}

object MediaSourceTrace {
    private object NoOp : MediaTraceBridge {
        override fun beginSection(name: String) = Unit
        override fun endSection() = Unit
        override fun beginAsyncSection(name: String, cookie: Int) = Unit
        override fun endAsyncSection(name: String, cookie: Int) = Unit
    }

    private val cookieCounter = AtomicInteger(0)

    @Volatile
    var bridge: MediaTraceBridge = NoOp

    fun nextCookie(): Int = cookieCounter.incrementAndGet()
}

sealed interface MediaByteBufferDepth {
    data object None : MediaByteBufferDepth
    data object Automatic : MediaByteBufferDepth
    data class Bytes(val count: Long) : MediaByteBufferDepth
}

enum class MediaSourceReadFailure {
    TRANSPORT_INTERRUPTED,
    RESOURCE_MISSING,
    ACCESS_DENIED,
    INVALID_DATA;

    companion object {
        fun fromHttpStatusCode(statusCode: Int): MediaSourceReadFailure? = when (statusCode) {
            401, 403 -> ACCESS_DENIED
            404, 410 -> RESOURCE_MISSING
            408, 429, 500, 502, 503, 504 -> TRANSPORT_INTERRUPTED
            416 -> INVALID_DATA
            else -> null
        }

        fun classify(error: Throwable): MediaSourceReadFailure? {
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = error
            while (current != null && visited.add(current)) {
                val direct = classifySingle(current)
                if (direct != null) return direct
                current = current.cause
            }
            return null
        }

        private fun classifySingle(error: Throwable): MediaSourceReadFailure? = when (error) {
            is MediaSourceReadFailureException -> error.failure
            is SocketTimeoutException,
            is UnknownHostException,
            is ConnectException,
            is SocketException,
            is EOFException,
            is InterruptedIOException,
            is SSLException -> TRANSPORT_INTERRUPTED
            is FileNotFoundException,
            is NoSuchFileException -> RESOURCE_MISSING
            is AccessDeniedException,
            is SecurityException -> ACCESS_DENIED
            is CharacterCodingException,
            is StreamCorruptedException -> INVALID_DATA
            else -> null
        }
    }
}

class MediaSourceReadFailureException(
    val failure: MediaSourceReadFailure,
    message: String = failure.name,
    cause: Throwable? = null
) : IOException(message, cause)

data class MediaSourceReadFailureObservation(
    val sequence: Long,
    val failure: MediaSourceReadFailure
)

internal class MediaSourceReadFailureState {
    private val lock = Any()
    private var latest: MediaSourceReadFailureObservation? = null

    fun record(failure: MediaSourceReadFailure) {
        synchronized(lock) {
            val nextSeq = (latest?.sequence ?: 0L) + 1L
            latest = MediaSourceReadFailureObservation(nextSeq, failure)
        }
    }

    fun snapshot(): MediaSourceReadFailureObservation? = synchronized(lock) { latest }
}

data class MediaByteStreamAttributes(
    val contentLength: Long?,
    val supportsSeeking: Boolean,
    val isLive: Boolean
)

data class MediaByteRangeRead(
    val data: ByteArray,
    val contentLength: Long?,
    val supportsSeeking: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaByteRangeRead) return false
        return data.contentEquals(other.data) &&
            contentLength == other.contentLength &&
            supportsSeeking == other.supportsSeeking
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + (contentLength?.hashCode() ?: 0)
        result = 31 * result + supportsSeeking.hashCode()
        return result
    }
}

interface MediaByteRangeSource {
    val byteStreamAttributes: MediaByteStreamAttributes
    suspend fun read(range: LongRange): MediaByteRangeRead
}

class MediaReadPipeline(
    configuration: Configuration = Configuration(),
    contentLength: Long? = null,
    private val clock: () -> Double = { System.nanoTime() / 1_000_000_000.0 },
    private val backendRead: suspend (LongRange) -> MediaByteRangeRead
) {
    data class Configuration(
        val blockSize: Long = 262_144L,
        val maxConcurrentReads: Int = 8,
        val maxPrefetchBlocks: Int = 16,
        val prefetchTargetSeconds: Double = 1.0,
        val cacheCapacityBytes: Int = 64 * 1_024 * 1_024,
        val initialThroughputBytesPerSecond: Double = 10_000_000.0,
        val promoteLargeFileBlockSize: Boolean = true
    ) {
        val normalizedBlockSize: Long = max(1L, blockSize)
        val normalizedMaxConcurrentReads: Int = max(1, maxConcurrentReads)
        val normalizedMaxPrefetchBlocks: Int = max(1, maxPrefetchBlocks)
        val normalizedPrefetchTargetSeconds: Double = max(0.05, prefetchTargetSeconds)
        val normalizedCacheCapacityBytes: Int = max(normalizedBlockSize.toInt(), cacheCapacityBytes)
        val normalizedInitialThroughput: Double = max(1.0, initialThroughputBytesPerSecond)
    }

    data class Snapshot(
        val blockSize: Long,
        val cachedBlocks: Int,
        val cachedBytes: Int,
        val activeReads: Int,
        val latencySeconds: Double,
        val throughputBytesPerSecond: Double,
        val recentBytesPerSecond: Double,
        val burstBytesPerSecond: Double,
        val demandBytes: Long,
        val prefetchBytes: Long,
        val prefetchBlocks: Int,
        val concurrency: Int
    )

    class SourceProbe {
        data class Sample(
            val bytes: Double,
            val seconds: Double,
            val start: Double,
            val end: Double
        )

        data class Estimate(
            val latencySeconds: Double,
            val throughputBytesPerSecond: Double,
            val jitterSeconds: Double,
            val errorRate: Double,
            val sampleCount: Int
        )

        private val samples = ArrayList<Sample>()
        private var attempts = 0
        private var failures = 0

        fun record(bytes: Int, seconds: Double) {
            val end = System.nanoTime() / 1_000_000_000.0
            record(bytes, end - seconds, end)
        }

        fun record(bytes: Int, start: Double, end: Double) {
            attempts += 1
            if (bytes <= 0 || end <= start) return
            samples.add(Sample(bytes.toDouble(), end - start, start, end))
            if (samples.size > 64) {
                val excess = samples.size - 64
                repeat(excess) { samples.removeAt(0) }
            }
        }

        fun recordFailure() {
            attempts += 1
            failures += 1
        }

        val debugSamples: List<String>
            get() {
                val intervals = samples.map { Pair(it.start, it.end) }
                return samples.map { s ->
                    val concurrency = intervals.count { it.first < s.end && s.start < it.second }
                    "bytes=${s.bytes.toInt()} seconds=${s.seconds} start=${s.start} end=${s.end} concurrency=$concurrency"
                }
            }

        fun ratePercentile(window: Double, percentile: Double, now: Double): Double? {
            val anchor = samples.maxOfOrNull { it.end } ?: return null
            if (now - anchor > window * 2.0) return null
            val cutoff = anchor - window
            val rates = samples.filter { it.end > cutoff && it.seconds > 0.0 }
                .map { it.bytes / it.seconds }
                .sorted()
            if (rates.isEmpty()) return null
            val clamped = min(max(percentile, 0.0), 1.0)
            val idx = round((rates.size - 1) * clamped).toInt().coerceIn(0, rates.lastIndex)
            return rates[idx]
        }

        fun recentRate(window: Double, now: Double): Double? {
            val anchor = samples.maxOfOrNull { it.end } ?: return null
            if (now - anchor > window * 2.0) return null
            val recent = samples.filter { it.end > anchor - window }
            if (recent.isEmpty()) return null
            val maxEnd = recent.maxOf { it.end }
            val minStart = recent.minOf { it.start }
            val span = maxEnd - minStart
            if (span <= 0.0) return null
            return recent.sumOf { it.bytes } / span
        }

        val estimate: Estimate?
            get() {
                if (samples.size < 2) return null
                val concurrency = samples.map { s -> samples.count { it.start < s.end && s.start < it.end } }
                val xs = samples.indices.map { i -> samples[i].bytes * max(concurrency[i], 1).toDouble() }
                val ys = samples.map { it.seconds }
                val count = samples.size.toDouble()
                val maxX = xs.maxOrNull() ?: 0.0
                val slopes = ArrayList<Double>()
                for (left in samples.indices) {
                    for (right in (left + 1) until samples.size) {
                        val deltaX = xs[right] - xs[left]
                        if (abs(deltaX) < maxX * 0.5 || deltaX == 0.0) continue
                        val slope = (ys[right] - ys[left]) / deltaX
                        if (slope > 0.0) slopes.add(slope)
                    }
                }
                slopes.sort()
                val middleSlope = if (slopes.isEmpty()) 0.0 else slopes[slopes.size / 2]
                val throughput: Double
                val latency: Double
                if (middleSlope > 0.0) {
                    throughput = 1.0 / middleSlope
                    val latencies = xs.indices.map { i -> max(0.0, ys[i] - middleSlope * xs[i]) }.sorted()
                    latency = if (latencies.isEmpty()) 0.0 else latencies[latencies.size / 2]
                } else {
                    val minStart = samples.minOfOrNull { it.start } ?: 0.0
                    val maxEnd = samples.maxOfOrNull { it.end } ?: 0.0
                    if (maxEnd <= minStart) return null
                    throughput = samples.sumOf { it.bytes } / (maxEnd - minStart)
                    latency = 0.0
                }
                val residuals = xs.indices.map { i -> ys[i] - (latency + xs[i] / throughput) }
                val meanSqResidual = residuals.sumOf { it * it } / count
                val meanY = max(ys.sum() / count, 1e-9)
                if (sqrt(meanSqResidual) / meanY > 0.2) return null
                val mean = residuals.sum() / count
                val variance = residuals.sumOf { (it - mean) * (it - mean) } / count
                return Estimate(
                    latencySeconds = latency,
                    throughputBytesPerSecond = throughput,
                    jitterSeconds = sqrt(variance),
                    errorRate = if (attempts > 0) failures.toDouble() / attempts.toDouble() else 0.0,
                    sampleCount = samples.size
                )
            }
    }

    private val config = configuration
    private val stateMutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var effectiveBlockSize: Long
    internal val cachesBlocks: Boolean
    private val cache = HashMap<Long, ByteArray>()
    private val recency = ArrayList<Long>()
    private var cachedBytes = 0
    private var speculativePrefetchEnabled = true
    private val demandReadDurations = ArrayList<Double>()
    private var demandBytes = 0L
    private var prefetchBytes = 0L
    private val inFlight = HashMap<Long, Deferred<MediaByteRangeRead>>()
    private val inFlightGen = HashMap<Long, Long>()
    private val prefetchTasks = HashMap<Long, Job>()
    private val prefetchTaskGen = HashMap<Long, Long>()
    private val prefetchInFlight = HashSet<Long>()
    private val currentGeneration = AtomicLong(0L)
    private var activeReads = 0
    private var observedContentLength: Long? = null
    private val probe = SourceProbe()
    private var measuredLatency: Double? = null
    private var measuredThroughput: Double? = null
    private var capacityFloor: Double? = null
    private var capacityCeiling: Double? = null
    private var capacityLatest: Double? = null
    private var lastCapacityProbeAt = Double.NEGATIVE_INFINITY

    init {
        if (contentLength != null && contentLength > 0L) {
            val chosen = if (config.promoteLargeFileBlockSize && contentLength >= 32L * 1_024L * 1_024L) {
                4L * 1_024L * 1_024L
            } else {
                config.normalizedBlockSize
            }
            effectiveBlockSize = min(chosen, contentLength)
            cachesBlocks = true
            observedContentLength = contentLength
        } else {
            effectiveBlockSize = config.normalizedBlockSize
            cachesBlocks = false
        }
    }

    suspend fun read(range: LongRange): MediaByteRangeRead {
        if (range.isEmpty()) {
            val len = stateMutex.withLock { observedContentLength }
            return MediaByteRangeRead(ByteArray(0), len, true)
        }
        val rangeLength = range.last - range.first + 1L
        if (!cachesBlocks) {
            val r = backendRead(range)
            return MediaByteRangeRead(r.data, r.contentLength, r.supportsSeeking)
        }
        val bypassSmallUnknown = stateMutex.withLock {
            observedContentLength == null && rangeLength < effectiveBlockSize
        }
        if (bypassSmallUnknown) {
            val r = backendRead(range)
            val obs = stateMutex.withLock {
                if (r.contentLength != null && r.contentLength >= 0L) {
                    observedContentLength = r.contentLength
                }
                observedContentLength
            }
            return MediaByteRangeRead(r.data, obs, true)
        }
        val blockSize = stateMutex.withLock { effectiveBlockSize }
        val result = ArrayList<ByteArray>()
        var totalSize = 0
        var block = range.first / blockSize
        val lastBlock = range.last / blockSize
        while (block <= lastBlock) {
            val read = fetch(block, demand = true)
            stateMutex.withLock { updateObservedLengthLocked(read.contentLength) }
            val blockStart = block * blockSize
            val start = max(range.first, blockStart) - blockStart
            val endExclusive = min(range.last + 1L, blockStart + read.data.size.toLong()) - blockStart
            if (start >= 0L && endExclusive > start && endExclusive <= read.data.size.toLong()) {
                val slice = read.data.copyOfRange(start.toInt(), endExclusive.toInt())
                result.add(slice)
                totalSize += slice.size
            }
            if (read.data.size.toLong() < blockSize) break
            block += 1L
        }
        val merged = ByteArray(totalSize)
        var pos = 0
        for (chunk in result) {
            System.arraycopy(chunk, 0, merged, pos, chunk.size)
            pos += chunk.size
        }
        val len = stateMutex.withLock { observedContentLength }
        return MediaByteRangeRead(merged, len, true)
    }

    suspend fun preload(range: LongRange) {
        if (!cachesBlocks || range.isEmpty()) return
        val blockSize = stateMutex.withLock { effectiveBlockSize }
        val first = range.first / blockSize
        val last = range.last / blockSize
        coroutineScope {
            for (block in first..last) {
                launch {
                    runCatching { fetch(block, demand = false) }
                }
            }
        }
    }

    suspend fun contentLength(): Long? = stateMutex.withLock { observedContentLength }
    suspend fun hasMeasuredLatency(): Boolean = stateMutex.withLock { measuredLatency != null }
    suspend fun setSpeculativePrefetch(enabled: Boolean) {
        stateMutex.withLock { speculativePrefetchEnabled = enabled }
    }

    suspend fun debugRecentRate(window: Double): Double? = stateMutex.withLock {
        probe.recentRate(window, wallClockSeconds())
    }

    suspend fun debugProbeSamples(): List<String> = stateMutex.withLock {
        probe.debugSamples
    }

    suspend fun primeProbe() {
        val shouldPrime = stateMutex.withLock {
            cachesBlocks && cache.isEmpty() && (observedContentLength ?: 0L) > 32L * 1_024L * 1_024L && measuredLatency == null
        }
        if (shouldPrime) {
            measureLatency()
        }
    }

    suspend fun measureLatency(): Double? {
        val offset = stateMutex.withLock { (observedContentLength ?: 0L) / 2L }
        val startedAt = clock()
        runCatching { backendRead(offset until (offset + 4_096L)) }
        val seconds = clock() - startedAt
        if (seconds <= 0.0) return null
        stateMutex.withLock {
            measuredLatency = seconds
            refreshBlockSizeLocked()
        }
        return seconds
    }

    suspend fun measureCapacity(blocks: Int): Double? {
        val canMeasure = stateMutex.withLock { cachesBlocks && activeReads == 0 && inFlight.isEmpty() }
        if (!canMeasure) return null
        val count = max(1, min(blocks, config.normalizedMaxConcurrentReads))
        val rates = ArrayList<Double>(2)
        repeat(2) {
            val base = stateMutex.withLock { max(0L, (cache.keys.maxOrNull() ?: 0L) + 1L) }
            val startedAt = clock()
            val bytes = coroutineScope {
                (0 until count).map { idx ->
                    async {
                        runCatching { fetch(base + idx.toLong(), demand = false).data.size }.getOrDefault(0)
                    }
                }.awaitAll().sum()
            }
            val seconds = clock() - startedAt
            if (seconds <= 0.0 || bytes <= 0) return null
            rates.add(bytes.toDouble() / seconds)
        }
        val rate = rates.minOrNull() ?: return null
        stateMutex.withLock {
            lastCapacityProbeAt = wallClockSeconds()
            measuredThroughput = rate
            capacityLatest = rate
            capacityFloor = min(capacityFloor ?: rate, rate)
            capacityCeiling = max(capacityCeiling ?: rate, rate)
            refreshBlockSizeLocked()
        }
        return rate
    }

    suspend fun snapshot(): Snapshot = stateMutex.withLock {
        val now = wallClockSeconds()
        Snapshot(
            blockSize = effectiveBlockSize,
            cachedBlocks = cache.size,
            cachedBytes = cachedBytes,
            activeReads = activeReads,
            latencySeconds = probeLatencyLocked(),
            throughputBytesPerSecond = probeThroughputLocked(now),
            recentBytesPerSecond = probe.recentRate(5.0, now) ?: 0.0,
            burstBytesPerSecond = probe.recentRate(1.0, now) ?: 0.0,
            demandBytes = demandBytes,
            prefetchBytes = prefetchBytes,
            prefetchBlocks = prefetchBlockCountLocked(now),
            concurrency = concurrencyLimitLocked(now)
        )
    }

    fun advanceSeekGeneration(): Long = currentGeneration.incrementAndGet()

    suspend fun cancelAll() {
        val toCancel = stateMutex.withLock {
            val jobs = ArrayList<Job>()
            jobs.addAll(inFlight.values)
            jobs.addAll(prefetchTasks.values)
            inFlight.clear()
            inFlightGen.clear()
            prefetchTasks.clear()
            prefetchTaskGen.clear()
            prefetchInFlight.clear()
            jobs
        }
        toCancel.forEach { it.cancel() }
    }

    suspend fun cancelStalePrefetches(anchorBlock: Long) {
        val toCancel = stateMutex.withLock {
            collectStalePrefetchesLocked(anchorBlock)
        }
        toCancel.forEach { it.cancel() }
    }

    suspend fun cancelAllPrefetches() {
        val toCancel = stateMutex.withLock {
            val jobs = ArrayList<Job>(prefetchTasks.size + prefetchInFlight.size)
            jobs.addAll(prefetchTasks.values)
            prefetchTasks.clear()
            prefetchTaskGen.clear()
            for (pfBlock in prefetchInFlight) {
                inFlight.remove(pfBlock)?.let { jobs.add(it) }
                inFlightGen.remove(pfBlock)
            }
            prefetchInFlight.clear()
            jobs
        }
        toCancel.forEach { it.cancel() }
    }

    suspend fun cancelInFlightBefore(minValidGeneration: Long) {
        val toCancel = stateMutex.withLock {
            val jobs = ArrayList<Job>(inFlight.size + prefetchTasks.size)
            val inFlightIter = inFlight.entries.iterator()
            while (inFlightIter.hasNext()) {
                val entry = inFlightIter.next()
                val blk = entry.key
                if ((inFlightGen[blk] ?: 0L) < minValidGeneration) {
                    jobs.add(entry.value)
                    inFlightIter.remove()
                    inFlightGen.remove(blk)
                    prefetchInFlight.remove(blk)
                }
            }
            val taskIter = prefetchTasks.entries.iterator()
            while (taskIter.hasNext()) {
                val entry = taskIter.next()
                val blk = entry.key
                if ((prefetchTaskGen[blk] ?: 0L) < minValidGeneration) {
                    jobs.add(entry.value)
                    taskIter.remove()
                    prefetchTaskGen.remove(blk)
                }
            }
            jobs
        }
        toCancel.forEach { it.cancel() }
    }

    private fun collectStalePrefetchesLocked(anchorBlock: Long): List<Job> {
        val windowEnd = anchorBlock + config.normalizedMaxPrefetchBlocks.toLong()
        val jobs = ArrayList<Job>()
        val taskIter = prefetchTasks.entries.iterator()
        while (taskIter.hasNext()) {
            val entry = taskIter.next()
            if (entry.key < anchorBlock || entry.key > windowEnd) {
                jobs.add(entry.value)
                prefetchTaskGen.remove(entry.key)
                taskIter.remove()
            }
        }
        val inFlightIter = prefetchInFlight.iterator()
        while (inFlightIter.hasNext()) {
            val pfBlock = inFlightIter.next()
            if (pfBlock < anchorBlock || pfBlock > windowEnd) {
                inFlight.remove(pfBlock)?.let { jobs.add(it) }
                inFlightGen.remove(pfBlock)
                inFlightIter.remove()
            }
        }
        return jobs
    }

    private fun wallClockSeconds(): Double = System.nanoTime() / 1_000_000_000.0

    private fun isSourceCongestedLocked(): Boolean {
        val latency = measuredLatency ?: return false
        if (latency <= 0.0) return false
        val samples = demandReadDurations.takeLast(4)
        if (samples.size < 2) return false
        val sorted = samples.sorted()
        return sorted[sorted.size / 2] > latency * 4.0
    }

    private fun updateObservedLengthLocked(length: Long?) {
        if (length == null || length < 0L) return
        val known = observedContentLength
        if (known != null && known != length) {
            cache.clear()
            recency.clear()
            cachedBytes = 0
        }
        observedContentLength = length
    }

    private fun refreshBlockSizeLocked() {
        val latency = measuredLatency ?: return
        if (!cachesBlocks || cache.isNotEmpty() || inFlight.isNotEmpty() || latency <= 0.0) return
        val observed = probeThroughputLocked(wallClockSeconds())
        val bandwidth = if (observed > 0.0) observed else config.normalizedInitialThroughput
        if (bandwidth <= 0.0) return
        val target = min(
            max(bandwidth * latency, 64.0 * 1_024.0),
            config.normalizedCacheCapacityBytes.toDouble() / 8.0
        )
        val cap = observedContentLength ?: target.toLong()
        effectiveBlockSize = max(1L, min(target.toLong(), cap))
    }

    private fun probeThroughputLocked(now: Double): Double {
        val planned = capacityLatest
            ?: capacityFloor
            ?: measuredThroughput
            ?: probe.ratePercentile(30.0, 0.25, now)
            ?: probe.recentRate(5.0, now)
            ?: probe.estimate?.throughputBytesPerSecond
            ?: 0.0
        if (now - lastCapacityProbeAt <= 5.0 || planned <= 0.0) return planned
        val recent = probe.recentRate(5.0, now) ?: return planned
        if (recent <= 0.0) return planned
        return if (abs(recent - planned) / planned > 0.2) recent else planned
    }

    private fun probeLatencyLocked(): Double =
        measuredLatency ?: probe.estimate?.latencySeconds ?: 0.1

    private fun ceiling(value: Double): Int {
        val rounded = round(value)
        return if (abs(value - rounded) < 1e-6) rounded.toInt() else ceil(value).toInt()
    }

    private fun concurrencyLimitLocked(now: Double): Int {
        val throughput = probeThroughputLocked(now)
        if (throughput <= 0.0) return min(4, config.normalizedMaxConcurrentReads)
        val required = 1.0 + probeLatencyLocked() / max(effectiveBlockSize.toDouble() / throughput, 0.001)
        return min(max(ceiling(required), 2), config.normalizedMaxConcurrentReads)
    }

    private fun maxSpeculativePrefetchBlocksLocked(): Int {
        val blockSize = max(1L, effectiveBlockSize)
        val capacityBlocks = (config.normalizedCacheCapacityBytes.toLong() / blockSize).toInt()
        val cacheBound = when {
            capacityBlocks >= 3 -> max(1, capacityBlocks - 2)
            capacityBlocks == 2 -> 1
            else -> 1
        }
        return min(config.normalizedMaxPrefetchBlocks, cacheBound)
    }

    private fun prefetchBlockCountLocked(now: Double): Int {
        val limit = maxSpeculativePrefetchBlocksLocked()
        val throughput = probeThroughputLocked(now)
        if (throughput <= 0.0) return min(4, limit)
        val blockSeconds = effectiveBlockSize.toDouble() / throughput
        val blocks = throughput * max(probeLatencyLocked(), blockSeconds) * config.normalizedPrefetchTargetSeconds / effectiveBlockSize.toDouble()
        val floor = min(concurrencyLimitLocked(now) + 1, limit)
        return min(max(ceiling(blocks), floor), limit)
    }

    private suspend fun fetch(block: Long, demand: Boolean): MediaByteRangeRead {
        val existing: Deferred<MediaByteRangeRead>?
        val created: CompletableDeferred<MediaByteRangeRead>?
        val blockRange: LongRange
        val staleToCancel: List<Job>

        stateMutex.withLock {
            val cached = cache[block]
            if (cached != null) {
                touchLocked(block)
                return MediaByteRangeRead(cached, observedContentLength, true)
            }
            val pending = inFlight[block]
            if (pending != null) {
                if (demand) {
                    prefetchInFlight.remove(block)
                    inFlightGen[block] = currentGeneration.get()
                }
                existing = pending
                created = null
                blockRange = 0L..0L
                staleToCancel = if (demand) collectStalePrefetchesLocked(block) else emptyList()
            } else {
                staleToCancel = if (demand) collectStalePrefetchesLocked(block) else emptyList()
                if (!demand && activeReads >= config.normalizedMaxConcurrentReads) {
                    throw CancellationException("Concurrency limit reached for prefetch")
                }
                val start = block * effectiveBlockSize
                blockRange = start until (start + effectiveBlockSize)
                activeReads += 1
                val deferred = CompletableDeferred<MediaByteRangeRead>()
                inFlight[block] = deferred
                inFlightGen[block] = currentGeneration.get()
                if (!demand) {
                    prefetchInFlight.add(block)
                } else {
                    schedulePrefetchLocked(block)
                }
                existing = null
                created = deferred
            }
        }
        staleToCancel.forEach { it.cancel() }

        if (existing != null) {
            return existing.await()
        }

        val deferred = created!!
        val traceCookie = if (!demand) MediaSourceTrace.nextCookie() else 0
        if (!demand) {
            MediaSourceTrace.bridge.beginAsyncSection("enchron.io.prefetch", traceCookie)
        }
        try {
            val startedAt = wallClockSeconds()
            val worker = backgroundScope.async { backendRead(blockRange) }
            deferred.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    worker.cancel(cause)
                }
            }

            return try {
                val read = worker.await()
                val finishedAt = wallClockSeconds()
                stateMutex.withLock {
                    activeReads = max(0, activeReads - 1)
                    if (inFlight[block] === deferred) {
                        inFlight.remove(block)
                        inFlightGen.remove(block)
                    }
                    prefetchInFlight.remove(block)
                    updateObservedLengthLocked(read.contentLength)
                    probe.record(read.data.size, startedAt, finishedAt)
                    if (demand) {
                        demandBytes += read.data.size.toLong()
                        demandReadDurations.add(max(0.0, finishedAt - startedAt))
                        if (demandReadDurations.size > 8) {
                            demandReadDurations.removeAt(0)
                        }
                    } else {
                        prefetchBytes += read.data.size.toLong()
                    }
                    storeLocked(read.data, block)
                    if (demand) {
                        schedulePrefetchLocked(block)
                    }
                }
                deferred.complete(read)
                read
            } catch (err: Throwable) {
                worker.cancel()
                stateMutex.withLock {
                    activeReads = max(0, activeReads - 1)
                    if (inFlight[block] === deferred) {
                        inFlight.remove(block)
                        inFlightGen.remove(block)
                    }
                    prefetchInFlight.remove(block)
                    probe.recordFailure()
                }
                deferred.completeExceptionally(err)
                throw err
            }
        } finally {
            if (!demand) {
                MediaSourceTrace.bridge.endAsyncSection("enchron.io.prefetch", traceCookie)
            }
        }
    }

    private fun storeLocked(data: ByteArray, block: Long) {
        if (data.isEmpty()) return
        val existing = cache.put(block, data)
        if (existing != null) {
            cachedBytes -= existing.size
        }
        cachedBytes += data.size
        touchLocked(block)
        while (cachedBytes > config.normalizedCacheCapacityBytes && recency.isNotEmpty()) {
            val oldest = recency.removeAt(0)
            val evicted = cache.remove(oldest)
            if (evicted != null) {
                cachedBytes -= evicted.size
            }
        }
    }

    private fun touchLocked(block: Long) {
        recency.remove(block)
        recency.add(block)
    }

    private fun schedulePrefetchLocked(block: Long) {
        val length = observedContentLength ?: return
        if (!speculativePrefetchEnabled ||
            isSourceCongestedLocked() ||
            length <= 1_048_576L ||
            config.normalizedCacheCapacityBytes.toLong() < effectiveBlockSize * 2L
        ) return
        val count = prefetchBlockCountLocked(wallClockSeconds())
        if (count <= 0) return
        val gen = currentGeneration.get()
        for (offset in 1..count) {
            val next = block + offset.toLong()
            if (next * effectiveBlockSize >= length) break
            if (cache.containsKey(next) || inFlight.containsKey(next) || prefetchTasks.containsKey(next)) continue
            prefetchTaskGen[next] = gen
            prefetchTasks[next] = backgroundScope.launch {
                runPrefetch(next)
            }
        }
    }

    private suspend fun runPrefetch(block: Long) {
        try {
            val canRun = stateMutex.withLock {
                !cache.containsKey(block) && !inFlight.containsKey(block) && activeReads < config.normalizedMaxConcurrentReads
            }
            if (canRun) {
                runCatching { fetch(block, demand = false) }
            }
        } finally {
            stateMutex.withLock {
                prefetchTasks.remove(block)
                prefetchTaskGen.remove(block)
            }
        }
    }
}
