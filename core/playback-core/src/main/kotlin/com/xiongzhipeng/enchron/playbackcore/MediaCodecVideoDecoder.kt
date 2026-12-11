package com.xiongzhipeng.enchron.playbackcore

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Trace
import android.util.Log
import android.view.Surface
import com.xiongzhipeng.enchron.mediasource.MediaSourceTrace
import com.xiongzhipeng.enchron.mediasource.MediaTraceBridge
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

internal val PLAYBACK_CORE_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

internal fun beginPlaybackCoreTrace(section: String) {
    if (PLAYBACK_CORE_TRACE_AVAILABLE) {
        Trace.beginSection(section)
    }
}

internal fun endPlaybackCoreTrace() {
    if (PLAYBACK_CORE_TRACE_AVAILABLE) {
        Trace.endSection()
    }
}

private object PlaybackCoreMediaTraceBridge : MediaTraceBridge {
    override fun beginSection(name: String) = beginPlaybackCoreTrace(name)
    override fun endSection() = endPlaybackCoreTrace()
    override fun beginAsyncSection(name: String, cookie: Int) {
        if (PLAYBACK_CORE_TRACE_AVAILABLE) {
            Trace.beginAsyncSection(name, cookie)
        }
    }
    override fun endAsyncSection(name: String, cookie: Int) {
        if (PLAYBACK_CORE_TRACE_AVAILABLE) {
            Trace.endAsyncSection(name, cookie)
        }
    }
}

enum class VideoQueueOutcome {
    QUEUED,
    DISCARDED,
    TRY_AGAIN_LATER,
    REJECTED
}

enum class VideoDrainKind {
    NONE,
    EARLY_WAIT,
    SKIPPED_FOR_SEEK,
    RENDERED
}

data class VideoDrainResult(
    val kind: VideoDrainKind,
    val ptsUs: Long = Long.MIN_VALUE
)

object VideoPacketDeliveryPolicy {
    fun shouldPumpVideo(
        isPaused: Boolean,
        stepFrameCredit: Long,
        pausedSeekPending: Boolean
    ): Boolean {
        return !isPaused || stepFrameCredit > 0L || pausedSeekPending
    }

    fun shouldSkipFrameForPausedSeek(
        framePtsUs: Long,
        targetUs: Long,
        toleranceUs: Long = 20_000L
    ): Boolean {
        if (targetUs == Long.MIN_VALUE) {
            return false
        }
        return framePtsUs < (targetUs - toleranceUs).coerceAtLeast(0L)
    }

    fun shouldPaceVideoPacket(
        decodedFrameCount: Long,
        isPaused: Boolean,
        stepFrameCredit: Long
    ): Boolean {
        if (isPaused || stepFrameCredit > 0L) {
            return false
        }
        return decodedFrameCount > 0L
    }

    fun shouldContinueBackpressureWait(
        outcome: VideoQueueOutcome,
        packetEpoch: Long,
        currentEpoch: Long,
        hasSurface: Boolean,
        isDecoderConfigured: Boolean,
        isFailed: Boolean
    ): Boolean {
        if (outcome != VideoQueueOutcome.TRY_AGAIN_LATER) {
            return false
        }
        if (packetEpoch < currentEpoch) {
            return false
        }
        return hasSurface && isDecoderConfigured && !isFailed
    }

    fun shouldHoldForEarlyPresentation(
        deltaUs: Long,
        lowLatencyImmediate: Boolean,
        isPaused: Boolean,
        decodedFrameCount: Long,
        frameEpoch: Long,
        currentEpoch: Long
    ): Boolean {
        return !lowLatencyImmediate &&
            !isPaused &&
            decodedFrameCount > 0L &&
            frameEpoch >= currentEpoch &&
            deltaUs > 15_000L &&
            deltaUs < 500_000L
    }

    fun earlyWaitDelayMs(ptsUs: Long, audioClockUs: Long): Long {
        return ((ptsUs - audioClockUs - 6_000L) / 1000L).coerceIn(1L, 10L)
    }

    fun computeRenderTimestampNs(nowNs: Long, ptsUs: Long, audioClockUs: Long): Long {
        return nowNs + (ptsUs - audioClockUs).coerceIn(0L, 45_000L) * 1_000L
    }

    fun videoLeadBudgetUs(
        nominalFps: Double,
        isRemoteSource: Boolean,
        secondsSinceDeliveryStart: Double?,
        reorderDepth: Int = 4,
        memoryPressure: RendererLeadBudget.MemoryPressure = RendererLeadBudget.MemoryPressure.NORMAL
    ): Long {
        val safeFps = if (nominalFps.isFinite() && nominalFps > 1.0) nominalFps else 60.0
        val leadFrames = RendererLeadBudget.frames(
            reorderDepth = reorderDepth,
            isRemoteSource = isRemoteSource,
            secondsSinceDeliveryStart = secondsSinceDeliveryStart,
            memoryPressure = memoryPressure
        )
        return (leadFrames * 1_000_000.0 / safeFps).toLong().coerceIn(250_000L, 1_500_000L)
    }
}

object VideoCodecMimeMapper {
    const val MIMETYPE_VIDEO_MVHEVC: String = "video/x-mvhevc"
    private const val MIN_INPUT_BUFFER_BYTES: Long = 256L * 1024L
    private const val MAX_INPUT_BUFFER_BYTES: Long = 16L * 1024L * 1024L

    fun mimeForCodecName(codecName: String): String? {
        return when (codecName.lowercase()) {
            "h264", "avc", "avc1" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "hevc", "h265", "hvc1", "hev1" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            "mvhevc", "mv-hevc" -> MIMETYPE_VIDEO_MVHEVC
            "av1", "av01" -> MediaFormat.MIMETYPE_VIDEO_AV1
            "vp9", "vp09" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "mpeg4", "mp4v" -> MediaFormat.MIMETYPE_VIDEO_MPEG4
            "mpeg2video" -> MediaFormat.MIMETYPE_VIDEO_MPEG2
            else -> null
        }
    }

    fun recommendedMaxInputSize(width: Int, height: Int, bitDepth: Int = 8): Int {
        val pixels = width.toLong().coerceAtLeast(16L) * height.toLong().coerceAtLeast(16L)
        val scaleNumerator = if (bitDepth > 8) 3L else 2L
        val estimated = (pixels * scaleNumerator) / 2L
        return estimated.coerceIn(MIN_INPUT_BUFFER_BYTES, MAX_INPUT_BUFFER_BYTES).toInt()
    }

    fun supportsHighBitDepthHevcProfiles(profiles: Collection<Int>): Boolean {
        return profiles.any {
            it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        }
    }

    fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i)
                    i += 3
                    continue
                }
                if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) {
            return if (data.isNotEmpty()) listOf(data) else emptyList()
        }
        val out = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val from = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            if (to > from) {
                out.add(data.copyOfRange(from, to))
            }
        }
        return out
    }

    fun extractParameterSetCsd(mime: String, annexBBytes: ByteArray): ByteArray? {
        if (annexBBytes.size < 5) return null
        val nals = splitAnnexBNals(annexBBytes)
        if (nals.isEmpty()) return null
        val isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC || mime == MIMETYPE_VIDEO_MVHEVC
        val isAvc = mime == MediaFormat.MIMETYPE_VIDEO_AVC
        if (!isHevc && !isAvc) return null
        var hasSps = false
        var hasPps = false
        val kept = mutableListOf<ByteArray>()
        for (nal in nals) {
            val headerIdx = when {
                nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 0 && nal[3].toInt() == 1 -> 4
                nal.size >= 3 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 1 -> 3
                else -> -1
            }
            if (headerIdx < 0 || headerIdx >= nal.size) continue
            val hdr = nal[headerIdx].toInt() and 0xFF
            if (isHevc) {
                val nalType = (hdr ushr 1) and 0x3F
                if (nalType == 32 || nalType == 33 || nalType == 34) {
                    if (nalType == 33) hasSps = true
                    if (nalType == 34) hasPps = true
                    kept.add(nal)
                }
            } else {
                val nalType = hdr and 0x1F
                if (nalType == 7 || nalType == 8) {
                    if (nalType == 7) hasSps = true
                    if (nalType == 8) hasPps = true
                    kept.add(nal)
                }
            }
        }
        if (!hasSps || !hasPps || kept.isEmpty()) return null
        val total = kept.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (nal in kept) {
            System.arraycopy(nal, 0, out, offset, nal.size)
            offset += nal.size
        }
        return out
    }
}

class MediaCodecVideoDecoder(
    private val ownershipMachine: SpatialSurfaceOwnershipMachine = SpatialSurfaceOwnershipMachine()
) : AutoCloseable {

    private val lifecycleLock = ReentrantReadWriteLock()
    private val inputLock = Any()
    private val outputLock = Any()
    private var codec: MediaCodec? = null
    private var codecCounted: Boolean = false
    private var activeCodecName: String = ""
    private var mimeType: String? = null
    private var width: Int = 0
    private var height: Int = 0
    private var bitDepth: Int = 8
    private var preferSdrOutput: Boolean = false
    private var colorTransfer: String = "unknown"
    private var colorPrimaries: String = "unknown"
    private var colorRange: String = "unknown"
    private var csdBytes: ByteArray? = null
    private var csdSubmitted: Boolean = false
    private var lowLatency: Boolean = false
    private var activeSurface: Surface? = null
    @Volatile
    private var awaitingKeyframe: Boolean = false
    private var skippedNonKeyframeCount: Int = 0
    private val queuedPacketCount = AtomicLong(0L)
    private var consecutiveDrops: Int = 0
    private var pendingOutputIdx: Int = -1
    private var pendingOutputPtsUs: Long = Long.MIN_VALUE
    private var pendingOutputEpoch: Long = 0L
    private val currentEpoch = AtomicLong(1L)
    private val ptsToEpoch = ConcurrentHashMap<Long, ConcurrentLinkedQueue<Long>>()

    private fun recordPtsEpoch(ptsUs: Long, epoch: Long) {
        ptsToEpoch.compute(ptsUs) { _, existing ->
            val queue = existing ?: ConcurrentLinkedQueue()
            queue.add(epoch)
            queue
        }
    }

    private fun consumePtsEpoch(ptsUs: Long): Long? {
        var resolved: Long? = null
        ptsToEpoch.computeIfPresent(ptsUs) { _, queue ->
            resolved = queue.poll()
            if (queue.isEmpty()) null else queue
        }
        return resolved
    }

    @Volatile
    var decodedFrameCount: Long = 0L
        private set

    @Volatile
    var droppedFrameCount: Long = 0L
        private set

    @Volatile
    var lastDisplayedPtsUs: Long = 0L
        private set

    @Volatile
    var lastOutputCode: Int = 0
        private set

    fun currentCodecName(): String = lifecycleLock.readLock().withLock { activeCodecName }
    fun currentQueuedCount(): Long = queuedPacketCount.get()

    fun isConfigured(): Boolean = lifecycleLock.readLock().withLock { codec != null }

    fun isAwaitingKeyframe(): Boolean = awaitingKeyframe

    fun releaseCodec() {
        lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            activeCodecName = ""
            ptsToEpoch.clear()
            queuedPacketCount.set(0L)
            consecutiveDrops = 0
            skippedNonKeyframeCount = 0
            awaitingKeyframe = false
        }
    }

    fun configure(
        codecName: String,
        videoWidth: Int,
        videoHeight: Int,
        annexBCsd: ByteArray?,
        outputSurface: Surface?,
        owner: SurfaceOwnerKind,
        enableLowLatency: Boolean = false,
        initialEpoch: Long = 1L,
        videoBitDepth: Int = 8,
        requestSdrToneMapping: Boolean = false,
        videoColorTransfer: String = "unknown",
        videoColorPrimaries: String = "unknown",
        videoColorRange: String = "unknown"
    ): Boolean {
        return lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            val mapped = VideoCodecMimeMapper.mimeForCodecName(codecName) ?: return@withLock false
            mimeType = mapped
            width = videoWidth.coerceAtLeast(16)
            height = videoHeight.coerceAtLeast(16)
            bitDepth = videoBitDepth.coerceAtLeast(8)
            preferSdrOutput = requestSdrToneMapping
            colorTransfer = videoColorTransfer
            colorPrimaries = videoColorPrimaries
            colorRange = videoColorRange
            csdBytes = annexBCsd?.copyOf()
            lowLatency = enableLowLatency
            activeSurface = outputSurface
            currentEpoch.set(initialEpoch)
            ptsToEpoch.clear()
            awaitingKeyframe = true
            skippedNonKeyframeCount = 0
            queuedPacketCount.set(0L)
            consecutiveDrops = 0
            decodedFrameCount = 0L
            droppedFrameCount = 0L
            lastDisplayedPtsUs = 0L
            if (outputSurface != null && owner != SurfaceOwnerKind.NONE) {
                ownershipMachine.attach(owner)
                if (ownershipMachine.currentState().phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                    ownershipMachine.completeDynamicSwitch(true)
                }
            }
            startCodecLocked(outputSurface)
        }
    }

    fun switchSurface(
        owner: SurfaceOwnerKind,
        newSurface: Surface,
        flushBeforeSwitch: Boolean = false
    ): Boolean {
        beginPlaybackCoreTrace("enchron.codec.setSurface")
        return try {
            lifecycleLock.writeLock().withLock {
                val previousSurface = activeSurface
                val prevState = ownershipMachine.attach(owner)
                activeSurface = newSurface
                val activeCodec = codec
                if (activeCodec == null) {
                    if (prevState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                        ownershipMachine.completeDynamicSwitch(true)
                    }
                    return@withLock startCodecLocked(newSurface)
                }
                val needsSurfaceSwap = prevState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC ||
                    previousSurface !== newSurface
                if (!needsSurfaceSwap) {
                    return@withLock true
                }
                releasePendingOutputBufferLocked(activeCodec)
                if (flushBeforeSwitch) {
                    beginPlaybackCoreTrace("enchron.codec.flush")
                    try {
                        runCatching { activeCodec.flush() }.onFailure { err ->
                            Log.w("EnchronVideoDecoder", "flush before setOutputSurface failed on $activeCodecName: ${err.message}")
                        }
                    } finally {
                        endPlaybackCoreTrace()
                    }
                    ptsToEpoch.clear()
                    awaitingKeyframe = true
                    skippedNonKeyframeCount = 0
                    consecutiveDrops = 0
                }
                val switched = runCatching {
                    activeCodec.setOutputSurface(newSurface)
                    true
                }.onFailure { err ->
                    Log.w("EnchronVideoDecoder", "setOutputSurface failed on $activeCodecName: ${err.message}")
                }.getOrDefault(false)
                if (prevState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                    val after = ownershipMachine.completeDynamicSwitch(switched)
                    if (switched) {
                        return@withLock true
                    }
                    if (after.phase == SurfaceOwnershipPhase.FALLBACK_REBUILD) {
                        releaseCodecLocked()
                        val rebuilt = startCodecLocked(newSurface)
                        ptsToEpoch.clear()
                        awaitingKeyframe = true
                        skippedNonKeyframeCount = 0
                        consecutiveDrops = 0
                        ownershipMachine.completeFallbackRebuild()
                        return@withLock rebuilt
                    }
                    return@withLock false
                }
                if (switched) {
                    return@withLock true
                }
                releaseCodecLocked()
                val rebuilt = startCodecLocked(newSurface)
                ptsToEpoch.clear()
                awaitingKeyframe = true
                skippedNonKeyframeCount = 0
                consecutiveDrops = 0
                rebuilt
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    fun detachSurface(owner: SurfaceOwnerKind, surface: Surface? = null) {
        lifecycleLock.writeLock().withLock {
            if (ownershipMachine.currentState().activeOwner != owner) {
                return
            }
            if (surface != null && activeSurface != null && activeSurface !== surface) {
                return
            }
            ownershipMachine.detach(owner)
            activeSurface = null
            releaseCodecLocked()
        }
    }

    fun flushForSeek(newEpoch: Long) {
        beginPlaybackCoreTrace("enchron.codec.flush")
        try {
            lifecycleLock.writeLock().withLock {
                currentEpoch.set(newEpoch)
                ptsToEpoch.clear()
                val activeCodec = codec
                releasePendingOutputBufferLocked(activeCodec)
                awaitingKeyframe = true
                skippedNonKeyframeCount = 0
                consecutiveDrops = 0
                if (activeCodec != null) {
                    val info = MediaCodec.BufferInfo()
                    for (i in 0 until 16) {
                        val outIdx = runCatching { activeCodec.dequeueOutputBuffer(info, 0L) }.getOrDefault(-1)
                        if (outIdx >= 0) {
                            runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        } else if (outIdx != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED &&
                            outIdx != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                        ) {
                            break
                        }
                    }
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    fun queueInput(
        data: ByteArray,
        offset: Int,
        size: Int,
        ptsUs: Long,
        isKeyframe: Boolean,
        epoch: Long,
        timeoutUs: Long = 10_000L
    ): Boolean {
        beginPlaybackCoreTrace("enchron.codec.queueInput")
        return try {
            lifecycleLock.readLock().withLock {
                synchronized(inputLock) {
                    if (epoch < currentEpoch.get()) {
                        return@withLock true
                    }
                    if (awaitingKeyframe && !isKeyframe) {
                        skippedNonKeyframeCount++
                        if (skippedNonKeyframeCount <= 120) {
                            return@withLock true
                        }
                        awaitingKeyframe = false
                    }
                    val activeCodec = codec ?: return@withLock false
                    if (!csdSubmitted) {
                        val packetCopy = data.copyOfRange(offset, offset + size)
                        val extracted = mimeType?.let { VideoCodecMimeMapper.extractParameterSetCsd(it, packetCopy) }
                        if (extracted != null) {
                            val cfgIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
                            if (cfgIdx < 0) return@withLock false
                            val cfgBuf = activeCodec.getInputBuffer(cfgIdx) ?: return@withLock false
                            cfgBuf.clear()
                            if (extracted.size <= cfgBuf.remaining()) {
                                cfgBuf.put(extracted)
                                runCatching {
                                    activeCodec.queueInputBuffer(cfgIdx, 0, extracted.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                                    csdBytes = extracted
                                    csdSubmitted = true
                                }
                            } else {
                                runCatching { activeCodec.queueInputBuffer(cfgIdx, 0, 0, 0L, 0) }
                            }
                        }
                    }
                    val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
                    if (inputIdx < 0) {
                        return@withLock false
                    }
                    val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return@withLock false
                    inputBuf.clear()
                    if (size > inputBuf.remaining()) {
                        Log.e("EnchronVideoDecoder", "Input packet ($size bytes) exceeds $activeCodecName buffer (${inputBuf.remaining()} bytes)")
                        runCatching { activeCodec.queueInputBuffer(inputIdx, 0, 0, 0L, 0) }
                        return@withLock false
                    }
                    inputBuf.put(data, offset, size)
                    val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    val clampedPtsUs = ptsUs.coerceAtLeast(0L)
                    recordPtsEpoch(clampedPtsUs, epoch)
                    activeCodec.queueInputBuffer(inputIdx, 0, size, clampedPtsUs, flags)
                    queuedPacketCount.incrementAndGet()
                    if (isKeyframe) {
                        awaitingKeyframe = false
                        skippedNonKeyframeCount = 0
                    }
                    true
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    fun queueDirectBuffer(
        directBuffer: ByteBuffer,
        size: Int,
        ptsUs: Long,
        isKeyframe: Boolean,
        epoch: Long,
        timeoutUs: Long = 10_000L
    ): VideoQueueOutcome {
        beginPlaybackCoreTrace("enchron.codec.queueInput")
        return try {
            lifecycleLock.readLock().withLock {
                synchronized(inputLock) {
                    if (epoch < currentEpoch.get()) {
                        return@withLock VideoQueueOutcome.DISCARDED
                    }
                    if (awaitingKeyframe && !isKeyframe) {
                        skippedNonKeyframeCount++
                        if (skippedNonKeyframeCount <= 120) {
                            return@withLock VideoQueueOutcome.DISCARDED
                        }
                        awaitingKeyframe = false
                    }
                    val activeCodec = codec ?: return@withLock VideoQueueOutcome.REJECTED
                    if (!csdSubmitted) {
                        val probeBytes = ByteArray(size)
                        val probeDup = directBuffer.duplicate()
                        probeDup.position(0)
                        probeDup.limit(size)
                        probeDup.get(probeBytes)
                        val extracted = mimeType?.let { VideoCodecMimeMapper.extractParameterSetCsd(it, probeBytes) }
                        if (extracted != null) {
                            val cfgIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
                            if (cfgIdx < 0) {
                                return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                            }
                            val cfgBuf = activeCodec.getInputBuffer(cfgIdx) ?: return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                            cfgBuf.clear()
                            if (extracted.size <= cfgBuf.remaining()) {
                                cfgBuf.put(extracted)
                                val cfgOk = runCatching {
                                    activeCodec.queueInputBuffer(cfgIdx, 0, extracted.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                                    true
                                }.getOrDefault(false)
                                if (cfgOk) {
                                    csdBytes = extracted
                                    csdSubmitted = true
                                }
                            } else {
                                runCatching { activeCodec.queueInputBuffer(cfgIdx, 0, 0, 0L, 0) }
                            }
                        }
                    }
                    val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
                    if (inputIdx < 0) {
                        return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                    }
                    val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                    inputBuf.clear()
                    if (size > inputBuf.remaining()) {
                        Log.e("EnchronVideoDecoder", "Direct packet ($size bytes) exceeds $activeCodecName buffer (${inputBuf.remaining()} bytes)")
                        runCatching { activeCodec.queueInputBuffer(inputIdx, 0, 0, 0L, 0) }
                        return@withLock VideoQueueOutcome.REJECTED
                    }
                    val dup = directBuffer.duplicate()
                    dup.position(0)
                    dup.limit(size)
                    inputBuf.put(dup)
                    val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    val clampedPtsUs = ptsUs.coerceAtLeast(0L)
                    recordPtsEpoch(clampedPtsUs, epoch)
                    val queuedOk = runCatching {
                        activeCodec.queueInputBuffer(inputIdx, 0, size, clampedPtsUs, flags)
                        true
                    }.onFailure { err ->
                        Log.w("EnchronVideoDecoder", "queueInputBuffer failed on $activeCodecName: ${err.message}")
                    }.getOrDefault(false)
                    if (!queuedOk) {
                        return@withLock VideoQueueOutcome.REJECTED
                    }
                    queuedPacketCount.incrementAndGet()
                    if (isKeyframe) {
                        awaitingKeyframe = false
                        skippedNonKeyframeCount = 0
                    }
                    VideoQueueOutcome.QUEUED
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    private fun candidateSupportsBitDepth(info: MediaCodecInfo, mime: String, requiredBitDepth: Int): Boolean {
        if (requiredBitDepth <= 8) {
            return true
        }
        if (mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
            val profiles = runCatching {
                info.getCapabilitiesForType(mime).profileLevels.map { it.profile }
            }.getOrDefault(emptyList())
            return VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(profiles)
        }
        return true
    }

    fun drainOutput(
        audioClockUs: Long,
        isPaused: Boolean,
        lowLatencyImmediate: Boolean = false
    ): Long? {
        val result = drainOutputForSeek(
            audioClockUs = audioClockUs,
            isPaused = isPaused,
            lowLatencyImmediate = lowLatencyImmediate
        )
        return if (result.kind == VideoDrainKind.RENDERED) result.ptsUs else null
    }

    fun drainOutputForSeek(
        audioClockUs: Long,
        isPaused: Boolean,
        lowLatencyImmediate: Boolean = false,
        renderAtOrAfterPtsUs: Long = Long.MIN_VALUE,
        dequeueTimeoutUs: Long = 0L
    ): VideoDrainResult {
        beginPlaybackCoreTrace("enchron.codec.dequeueOutput")
        return try {
            lifecycleLock.readLock().withLock {
                synchronized(outputLock) {
                    val activeCodec = codec ?: return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    val outIdx: Int
                    val ptsUs: Long
                    val frameEpoch: Long
                    if (pendingOutputIdx >= 0) {
                        outIdx = pendingOutputIdx
                        ptsUs = pendingOutputPtsUs
                        frameEpoch = pendingOutputEpoch
                        val deltaUs = ptsUs - audioClockUs
                        if (VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                                deltaUs = deltaUs,
                                lowLatencyImmediate = lowLatencyImmediate,
                                isPaused = isPaused,
                                decodedFrameCount = decodedFrameCount,
                                frameEpoch = frameEpoch,
                                currentEpoch = currentEpoch.get()
                            )
                        ) {
                            return@withLock VideoDrainResult(VideoDrainKind.EARLY_WAIT, ptsUs)
                        }
                        pendingOutputIdx = -1
                        pendingOutputPtsUs = Long.MIN_VALUE
                        pendingOutputEpoch = 0L
                    } else {
                        val info = MediaCodec.BufferInfo()
                        var dequeued = MediaCodec.INFO_TRY_AGAIN_LATER
                        for (attempt in 0 until 3) {
                            dequeued = runCatching { activeCodec.dequeueOutputBuffer(info, dequeueTimeoutUs) }.getOrDefault(-99)
                            lastOutputCode = dequeued
                            if (dequeued != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED &&
                                dequeued != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                            ) {
                                break
                            }
                        }
                        if (dequeued < 0) {
                            return@withLock VideoDrainResult(VideoDrainKind.NONE)
                        }
                        outIdx = dequeued
                        ptsUs = info.presentationTimeUs
                        frameEpoch = consumePtsEpoch(ptsUs) ?: (currentEpoch.get() - 1L)
                        val deltaUs = ptsUs - audioClockUs
                        if (VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                                deltaUs = deltaUs,
                                lowLatencyImmediate = lowLatencyImmediate,
                                isPaused = isPaused,
                                decodedFrameCount = decodedFrameCount,
                                frameEpoch = frameEpoch,
                                currentEpoch = currentEpoch.get()
                            )
                        ) {
                            pendingOutputIdx = outIdx
                            pendingOutputPtsUs = ptsUs
                            pendingOutputEpoch = frameEpoch
                            return@withLock VideoDrainResult(VideoDrainKind.EARLY_WAIT, ptsUs)
                        }
                    }
                    val canRender = ownershipMachine.currentState().canSubmitDecodedFrame && activeSurface != null
                    if (frameEpoch < currentEpoch.get() || !canRender) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        droppedFrameCount++
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    if (renderAtOrAfterPtsUs != Long.MIN_VALUE && ptsUs < renderAtOrAfterPtsUs) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        return@withLock VideoDrainResult(VideoDrainKind.SKIPPED_FOR_SEEK, ptsUs)
                    }
                    val deltaUs = ptsUs - audioClockUs
                    val shouldDrop = !lowLatencyImmediate &&
                        !isPaused &&
                        decodedFrameCount > 0L &&
                        consecutiveDrops < 2 &&
                        deltaUs < -250_000L
                    if (shouldDrop) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        droppedFrameCount++
                        consecutiveDrops++
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    val useScheduledTimestamp = !lowLatencyImmediate && !isPaused && decodedFrameCount > 0L
                    val released = runCatching {
                        if (useScheduledTimestamp) {
                            val renderTimestampNs = VideoPacketDeliveryPolicy.computeRenderTimestampNs(
                                nowNs = System.nanoTime(),
                                ptsUs = ptsUs,
                                audioClockUs = audioClockUs
                            )
                            activeCodec.releaseOutputBuffer(outIdx, renderTimestampNs)
                        } else {
                            activeCodec.releaseOutputBuffer(outIdx, true)
                        }
                        true
                    }.onFailure { err ->
                        Log.w("EnchronVideoDecoder", "releaseOutputBuffer failed on $activeCodecName: ${err.message}")
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                    }.getOrDefault(false)
                    if (!released) {
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    consecutiveDrops = 0
                    decodedFrameCount++
                    lastDisplayedPtsUs = ptsUs
                    VideoDrainResult(VideoDrainKind.RENDERED, ptsUs)
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    fun ownershipSnapshot(): SurfaceOwnershipState = ownershipMachine.currentState()

    private fun isAnnexB(bytes: ByteArray): Boolean {
        if (bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 && bytes[2].toInt() == 0 && bytes[3].toInt() == 1) {
            return true
        }
        return bytes.size >= 3 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 && bytes[2].toInt() == 1
    }

    private fun buildMediaFormat(mime: String): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            VideoCodecMimeMapper.recommendedMaxInputSize(width, height, bitDepth)
        )
        if (lowLatency) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        when (colorTransfer.lowercase()) {
            "smpte2084" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            "arib-std-b67" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
            "bt709" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        when (colorPrimaries.lowercase()) {
            "bt2020" -> format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            "bt709" -> format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        }
        when (colorRange.lowercase()) {
            "pc", "full" -> format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            "tv", "limited" -> format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        if (preferSdrOutput && bitDepth > 8) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        csdBytes?.let { raw ->
            if (raw.isNotEmpty() && isAnnexB(raw)) {
                if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                    val nals = VideoCodecMimeMapper.splitAnnexBNals(raw)
                    if (nals.size >= 2) {
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(nals[0]))
                        format.setByteBuffer("csd-1", ByteBuffer.wrap(nals[1]))
                    } else {
                        format.setByteBuffer("csd-0", ByteBuffer.wrap(raw))
                    }
                } else {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(raw))
                }
            }
        }
        return format
    }

    private fun tryStartCodecByFactory(factory: () -> MediaCodec, mime: String, surface: Surface?): Boolean {
        var created: MediaCodec? = null
        var counted = false
        return runCatching {
            val instance = factory()
            created = instance
            onVideoDecoderCreated()
            counted = true
            instance.configure(buildMediaFormat(mime), surface, null, 0)
            instance.start()
            codec = instance
            codecCounted = true
            activeCodecName = runCatching { instance.name }.getOrDefault("")
            csdSubmitted = csdBytes?.let { it.isNotEmpty() && isAnnexB(it) } == true
            true
        }.getOrElse {
            runCatching { created?.release() }
            if (counted) {
                onVideoDecoderReleased()
            }
            false
        }
    }

    private fun startCodecLocked(surface: Surface?): Boolean {
        val mime = mimeType ?: return false
        val allCandidates = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info -> !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
        }.getOrDefault(emptyList())
        if (bitDepth > 8) {
            val highBitDepthPreferred = allCandidates
                .filter { candidateSupportsBitDepth(it, mime, bitDepth) }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
                .map { it.name }
            for (name in highBitDepthPreferred) {
                if (tryStartCodecByFactory({ MediaCodec.createByCodecName(name) }, mime, surface)) {
                    return true
                }
            }
        }
        if (tryStartCodecByFactory({ MediaCodec.createDecoderByType(mime) }, mime, surface)) {
            return true
        }
        for (info in allCandidates.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }) {
            if (tryStartCodecByFactory({ MediaCodec.createByCodecName(info.name) }, mime, surface)) {
                return true
            }
        }
        return false
    }

    private fun releasePendingOutputBufferLocked(activeCodec: MediaCodec?) {
        if (pendingOutputIdx >= 0) {
            val held = pendingOutputIdx
            pendingOutputIdx = -1
            pendingOutputPtsUs = Long.MIN_VALUE
            pendingOutputEpoch = 0L
            runCatching { activeCodec?.releaseOutputBuffer(held, false) }
        }
    }

    private fun releaseCodecLocked() {
        pendingOutputIdx = -1
        pendingOutputPtsUs = Long.MIN_VALUE
        pendingOutputEpoch = 0L
        csdSubmitted = false
        val old = codec
        val wasCounted = codecCounted
        codec = null
        codecCounted = false
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.release() }
            if (wasCounted) {
                onVideoDecoderReleased()
            }
        }
    }

    override fun close() {
        lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            ownershipMachine.detach(ownershipMachine.currentState().activeOwner)
            activeSurface = null
            ptsToEpoch.clear()
            queuedPacketCount.set(0L)
        }
    }

    companion object {
        private val liveVideoDecoders = AtomicInteger(0)

        init {
            if (PLAYBACK_CORE_TRACE_AVAILABLE) {
                MediaSourceTrace.bridge = PlaybackCoreMediaTraceBridge
            }
        }

        fun activeVideoDecoderCount(): Int = liveVideoDecoders.get()

        internal fun onVideoDecoderCreated() {
            liveVideoDecoders.incrementAndGet()
        }

        internal fun onVideoDecoderReleased() {
            liveVideoDecoders.decrementAndGet()
        }
    }
}
