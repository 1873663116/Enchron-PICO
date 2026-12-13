package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

class BufferedMediaByteSource(
    private val delegate: MediaByteSource,
    private val maxConcurrentReads: Int = 4,
    private val blockSize: Long = 262_144L,
    private val maxPrefetchBlocks: Int = 16,
    private val cacheCapacityBytes: Int = 64 * 1_024 * 1_024,
    private val promoteLargeFileBlockSize: Boolean = true
) : MediaByteSource {
    private val cancelled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val pipelineLock = Any()
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastTriggeredBlock = AtomicLong(-1L)

    @Volatile
    private var pipeline: MediaReadPipeline? = null

    @Volatile
    private var effectivePipelineBlockSize: Long = blockSize.coerceAtLeast(1L)

    @Volatile
    private var slidingPrefetchJob: Job? = null

    override val identifier: String
        get() = delegate.identifier

    override val declaredLength: Long?
        get() = delegate.declaredLength

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        MediaSourceTrace.bridge.beginSection("enchron.io.read")
        try {
            if (cancelled.get() || offset < 0L || length <= 0 || bufferOffset < 0 || length > buffer.size - bufferOffset) {
                return -1
            }
            val activePipeline = resolvePipeline()
                ?: return delegate.readAt(offset, buffer, bufferOffset, length)
            val knownLength = delegate.declaredLength
            if (knownLength != null && offset >= knownLength) {
                return 0
            }
            val rawEndExclusive = if (offset > Long.MAX_VALUE - length.toLong()) {
                Long.MAX_VALUE
            } else {
                offset + length.toLong()
            }
            val endExclusive = if (knownLength != null && knownLength >= 0L) {
                min(rawEndExclusive, knownLength)
            } else {
                rawEndExclusive
            }
            if (endExclusive <= offset) {
                return 0
            }
            val result = try {
                runBlocking { activePipeline.read(offset until endExclusive) }
            } catch (_: CancellationException) {
                return -1
            } catch (err: MediaSourceReadFailureException) {
                throw err
            } catch (err: IOException) {
                if (cancelled.get()) return -1
                throw err
            }
            if (cancelled.get()) {
                return -1
            }
            val copied = min(result.data.size, length)
            if (copied > 0) {
                System.arraycopy(result.data, 0, buffer, bufferOffset, copied)
                maybeScheduleSlidingPrefetch(activePipeline, offset, knownLength ?: result.contentLength)
            }
            return copied
        } finally {
            MediaSourceTrace.bridge.endSection()
        }
    }

    override fun onSeek() {
        lastTriggeredBlock.set(-1L)
        slidingPrefetchJob?.cancel()
        val active = pipeline ?: return
        prefetchScope.launch {
            runCatching { active.cancelAllPrefetches() }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        prefetchScope.cancel()
        delegate.cancel()
        cancelPipeline()
    }

    override fun close() {
        cancelled.set(true)
        prefetchScope.cancel()
        delegate.cancel()
        cancelPipeline()
        if (closed.compareAndSet(false, true)) {
            delegate.close()
        }
    }

    private fun resolvePipeline(): MediaReadPipeline? {
        val existing = pipeline
        if (existing != null) return existing
        if (cancelled.get()) return null
        val totalLength = delegate.declaredLength ?: return null
        val minBufferedLength = blockSize.coerceAtLeast(1L)
        if (totalLength <= minBufferedLength) return null
        return synchronized(pipelineLock) {
            pipeline ?: run {
                if (cancelled.get()) return@run null
                val created = MediaReadPipeline(
                    configuration = MediaReadPipeline.Configuration(
                        blockSize = blockSize,
                        maxConcurrentReads = maxConcurrentReads,
                        maxPrefetchBlocks = maxPrefetchBlocks,
                        cacheCapacityBytes = cacheCapacityBytes,
                        promoteLargeFileBlockSize = promoteLargeFileBlockSize,
                        speculativePrefetchEnabled = false
                    ),
                    contentLength = totalLength,
                    backendRead = { range -> readRangeFromDelegate(range) }
                )
                effectivePipelineBlockSize = runBlocking { created.snapshot().blockSize }.coerceAtLeast(1L)
                pipeline = created
                created
            }
        }
    }

    private suspend fun readRangeFromDelegate(range: LongRange): MediaByteRangeRead {
        currentCoroutineContext().ensureActive()
        if (cancelled.get()) {
            throw CancellationException("BufferedMediaByteSource cancelled")
        }
        if (range.isEmpty()) {
            return MediaByteRangeRead(ByteArray(0), delegate.declaredLength, true)
        }
        val start = range.first
        val rawEndExclusive = range.last + 1L
        val knownLength = delegate.declaredLength
        if (knownLength != null && knownLength >= 0L && start >= knownLength) {
            return MediaByteRangeRead(ByteArray(0), knownLength, true)
        }
        val endExclusive = if (knownLength != null && knownLength > 0L) {
            min(rawEndExclusive, knownLength)
        } else {
            rawEndExclusive
        }
        val requested = (endExclusive - start).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (requested <= 0) {
            return MediaByteRangeRead(ByteArray(0), knownLength, true)
        }
        val buf = ByteArray(requested)
        var filled = 0
        val maxSubRead = min(requested, MAX_SUB_READ_BYTES)
        while (filled < requested) {
            currentCoroutineContext().ensureActive()
            if (cancelled.get()) {
                throw CancellationException("BufferedMediaByteSource cancelled")
            }
            val subLength = min(maxSubRead, requested - filled)
            val callScope = CallCancelScope()
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    callScope.abort()
                }
            }
            val n = try {
                MediaSourceCallCancellation.withScope(callScope) {
                    delegate.readAt(start + filled.toLong(), buf, filled, subLength)
                }
            } finally {
                cancelHandle?.dispose()
            }
            if (n == 0) {
                break
            }
            if (n < 0) {
                if (cancelled.get()) {
                    throw CancellationException("BufferedMediaByteSource cancelled")
                }
                throw IOException("Delegate readAt returned $n at offset ${start + filled.toLong()}")
            }
            filled += n
        }
        val data = if (filled == buf.size) buf else buf.copyOf(filled)
        return MediaByteRangeRead(
            data = data,
            contentLength = delegate.declaredLength ?: knownLength,
            supportsSeeking = true
        )
    }

    private fun maybeScheduleSlidingPrefetch(
        activePipeline: MediaReadPipeline,
        offset: Long,
        totalLength: Long?
    ) {
        if (cancelled.get() || totalLength == null || totalLength <= 1_048_576L) return
        val blkSize = effectivePipelineBlockSize.coerceAtLeast(1L)
        val currentBlock = offset / blkSize
        val previous = lastTriggeredBlock.getAndSet(currentBlock)
        if (previous == currentBlock) return
        val isSequentialForward = previous >= 0L && currentBlock == previous + 1L
        if (!isSequentialForward) {
            if (previous >= 0L) {
                slidingPrefetchJob?.cancel()
                slidingPrefetchJob = prefetchScope.launch {
                    if (!cancelled.get()) {
                        runCatching { activePipeline.cancelStalePrefetches(currentBlock) }
                    }
                }
            }
            return
        }
        val lookaheadBlocks = min(maxPrefetchBlocks, maxConcurrentReads.coerceAtLeast(2)).toLong()
        val prefetchStart = (currentBlock + 1L) * blkSize
        if (prefetchStart >= totalLength) return
        val prefetchEndExclusive = min(prefetchStart + lookaheadBlocks * blkSize, totalLength)
        if (prefetchEndExclusive <= prefetchStart) return
        slidingPrefetchJob = prefetchScope.launch {
            if (!cancelled.get()) {
                runCatching { activePipeline.preload(prefetchStart until prefetchEndExclusive) }
            }
        }
    }

    private fun cancelPipeline() {
        val active = synchronized(pipelineLock) { pipeline }
        if (active != null) {
            runBlocking { active.cancelAll() }
        }
    }

    private companion object {
        const val MAX_SUB_READ_BYTES = 4 * 1_024 * 1_024
    }
}
