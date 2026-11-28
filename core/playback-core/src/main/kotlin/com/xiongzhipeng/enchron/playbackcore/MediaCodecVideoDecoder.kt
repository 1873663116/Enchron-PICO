package com.xiongzhipeng.enchron.playbackcore

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

object VideoCodecMimeMapper {
    fun mimeForCodecName(codecName: String): String? {
        return when (codecName.lowercase()) {
            "h264", "avc", "avc1" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "hevc", "h265", "hvc1", "hev1" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            "av1", "av01" -> MediaFormat.MIMETYPE_VIDEO_AV1
            "vp9", "vp09" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "mpeg4", "mp4v" -> MediaFormat.MIMETYPE_VIDEO_MPEG4
            "mpeg2video" -> MediaFormat.MIMETYPE_VIDEO_MPEG2
            else -> null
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
}

class MediaCodecVideoDecoder(
    private val ownershipMachine: SpatialSurfaceOwnershipMachine = SpatialSurfaceOwnershipMachine()
) : AutoCloseable {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var activeCodecName: String = ""
    private var mimeType: String? = null
    private var width: Int = 0
    private var height: Int = 0
    private var csdBytes: ByteArray? = null
    private var lowLatency: Boolean = false
    private var activeSurface: Surface? = null
    private var awaitingKeyframe: Boolean = false
    private var queuedPacketCount: Long = 0L
    private var consecutiveDrops: Int = 0
    private var fallbackAttempted: Boolean = false
    private val currentEpoch = AtomicLong(1L)
    private val ptsToEpoch = ConcurrentHashMap<Long, Long>()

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

    fun currentCodecName(): String = synchronized(lock) { activeCodecName }
    fun currentQueuedCount(): Long = synchronized(lock) { queuedPacketCount }

    fun isConfigured(): Boolean = synchronized(lock) { codec != null }

    fun configure(
        codecName: String,
        videoWidth: Int,
        videoHeight: Int,
        annexBCsd: ByteArray?,
        outputSurface: Surface?,
        owner: SurfaceOwnerKind,
        enableLowLatency: Boolean = false,
        initialEpoch: Long = 1L
    ): Boolean {
        synchronized(lock) {
            releaseCodecLocked()
            val mapped = VideoCodecMimeMapper.mimeForCodecName(codecName) ?: return false
            mimeType = mapped
            width = videoWidth.coerceAtLeast(16)
            height = videoHeight.coerceAtLeast(16)
            csdBytes = annexBCsd?.copyOf()
            lowLatency = enableLowLatency
            activeSurface = outputSurface
            currentEpoch.set(initialEpoch)
            ptsToEpoch.clear()
            awaitingKeyframe = false
            queuedPacketCount = 0L
            consecutiveDrops = 0
            fallbackAttempted = false
            decodedFrameCount = 0L
            droppedFrameCount = 0L
            lastDisplayedPtsUs = 0L
            if (outputSurface != null && owner != SurfaceOwnerKind.NONE) {
                ownershipMachine.attach(owner)
                if (ownershipMachine.currentState().phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                    ownershipMachine.completeDynamicSwitch(true)
                }
            }
            return startCodecLocked(outputSurface)
        }
    }

    fun switchSurface(owner: SurfaceOwnerKind, newSurface: Surface): Boolean {
        synchronized(lock) {
            val prevState = ownershipMachine.attach(owner)
            activeSurface = newSurface
            val activeCodec = codec
            if (activeCodec == null) {
                if (prevState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                    ownershipMachine.completeDynamicSwitch(true)
                }
                return startCodecLocked(newSurface)
            }
            if (prevState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                val switched = runCatching {
                    activeCodec.setOutputSurface(newSurface)
                    true
                }.getOrDefault(false)
                val after = ownershipMachine.completeDynamicSwitch(switched)
                if (switched) {
                    return true
                }
                if (after.phase == SurfaceOwnershipPhase.FALLBACK_REBUILD) {
                    releaseCodecLocked()
                    val rebuilt = startCodecLocked(newSurface)
                    awaitingKeyframe = true
                    ownershipMachine.completeFallbackRebuild()
                    return rebuilt
                }
            }
            return true
        }
    }

    fun detachSurface(owner: SurfaceOwnerKind) {
        synchronized(lock) {
            if (ownershipMachine.currentState().activeOwner != owner) {
                return
            }
            ownershipMachine.detach(owner)
            activeSurface = null
            releaseCodecLocked()
        }
    }

    fun flushForSeek(newEpoch: Long) {
        synchronized(lock) {
            currentEpoch.set(newEpoch)
            ptsToEpoch.clear()
            awaitingKeyframe = true
            runCatching { codec?.flush() }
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
        synchronized(lock) {
            if (epoch < currentEpoch.get()) {
                return true
            }
            if (awaitingKeyframe && !isKeyframe) {
                return true
            }
            val activeCodec = codec ?: return false
            val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
            if (inputIdx < 0) {
                return false
            }
            val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return false
            inputBuf.clear()
            val copyLen = size.coerceAtMost(inputBuf.remaining())
            inputBuf.put(data, offset, copyLen)
            val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ptsToEpoch[ptsUs] = epoch
            activeCodec.queueInputBuffer(inputIdx, 0, copyLen, ptsUs.coerceAtLeast(0L), flags)
            if (isKeyframe) {
                awaitingKeyframe = false
            }
            return true
        }
    }

    fun queueDirectBuffer(
        directBuffer: ByteBuffer,
        size: Int,
        ptsUs: Long,
        isKeyframe: Boolean,
        epoch: Long,
        timeoutUs: Long = 10_000L
    ): Boolean {
        synchronized(lock) {
            if (epoch < currentEpoch.get()) {
                return true
            }
            if (awaitingKeyframe && !isKeyframe) {
                return true
            }
            val activeCodec = codec ?: return false
            val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }.getOrDefault(-1)
            if (inputIdx < 0) {
                return false
            }
            val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return false
            inputBuf.clear()
            val dup = directBuffer.duplicate()
            dup.position(0)
            dup.limit(size.coerceAtMost(inputBuf.remaining()))
            inputBuf.put(dup)
            val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            ptsToEpoch[ptsUs] = epoch
            val queuedOk = runCatching {
                activeCodec.queueInputBuffer(inputIdx, 0, dup.limit(), ptsUs.coerceAtLeast(0L), flags)
                true
            }.onFailure { err ->
                Log.w("EnchronVideoDecoder", "queueInputBuffer failed on $activeCodecName: ${err.message}")
            }.getOrDefault(false)
            if (!queuedOk) {
                return false
            }
            queuedPacketCount++
            if (isKeyframe) {
                awaitingKeyframe = false
            }
            return true
        }
    }

    fun trySoftwareFallbackIfStalled(): Boolean {
        synchronized(lock) {
            if (fallbackAttempted || decodedFrameCount > 0L || queuedPacketCount < 8L) {
                return false
            }
            val mime = mimeType ?: return false
            val surface = activeSurface ?: return false
            if (!activeCodecName.contains("goldfish", ignoreCase = true)) {
                return false
            }
            fallbackAttempted = true
            val alt = runCatching {
                MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                    .filter { info ->
                        !info.isEncoder &&
                            !info.name.equals(activeCodecName, ignoreCase = true) &&
                            info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                    }
                    .map { it.name }
            }.getOrDefault(emptyList())
            for (name in alt) {
                releaseCodecLocked()
                if (tryStartCodecByFactory({ MediaCodec.createByCodecName(name) }, mime, surface)) {
                    activeCodecName = name
                    queuedPacketCount = 0L
                    consecutiveDrops = 0
                    ptsToEpoch.clear()
                    awaitingKeyframe = false
                    return true
                }
            }
            return false
        }
    }

    fun drainOutput(
        audioClockUs: Long,
        isPaused: Boolean,
        lowLatencyImmediate: Boolean = false
    ): Long? {
        synchronized(lock) {
            val activeCodec = codec ?: return null
            val info = MediaCodec.BufferInfo()
            val outIdx = runCatching { activeCodec.dequeueOutputBuffer(info, 2_000L) }.getOrDefault(-99)
            lastOutputCode = outIdx
            if (outIdx < 0) {
                return null
            }
            val ptsUs = info.presentationTimeUs
            val frameEpoch = ptsToEpoch.remove(ptsUs) ?: currentEpoch.get()
            val canRender = ownershipMachine.currentState().canSubmitDecodedFrame && activeSurface != null
            if (frameEpoch < currentEpoch.get() || !canRender) {
                runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                droppedFrameCount++
                return null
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
                return ptsUs
            }
            val released = runCatching {
                activeCodec.releaseOutputBuffer(outIdx, true)
                true
            }.onFailure { err ->
                Log.w("EnchronVideoDecoder", "releaseOutputBuffer failed on $activeCodecName: ${err.message}")
            }.getOrDefault(false)
            if (!released) {
                return null
            }
            consecutiveDrops = 0
            decodedFrameCount++
            lastDisplayedPtsUs = ptsUs
            return ptsUs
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
        if (lowLatency) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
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
        return runCatching {
            created = factory()
            created!!.configure(buildMediaFormat(mime), surface, null, 0)
            created!!.start()
            codec = created
            activeCodecName = runCatching { created!!.name }.getOrDefault("")
            true
        }.getOrElse {
            runCatching { created?.release() }
            false
        }
    }

    private fun startCodecLocked(surface: Surface?): Boolean {
        val mime = mimeType ?: return false
        val candidates = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info -> !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
                .map { it.name }
        }.getOrDefault(emptyList())
        val ordered = if (mime == MediaFormat.MIMETYPE_VIDEO_AVC &&
            candidates.any { it.contains("goldfish", ignoreCase = true) } &&
            candidates.any { it.equals("c2.android.avc.decoder", ignoreCase = true) }
        ) {
            listOf("c2.android.avc.decoder") + candidates.filterNot { it.equals("c2.android.avc.decoder", ignoreCase = true) }
        } else {
            emptyList()
        }
        for (name in ordered) {
            if (tryStartCodecByFactory({ MediaCodec.createByCodecName(name) }, mime, surface)) {
                return true
            }
        }
        if (tryStartCodecByFactory({ MediaCodec.createDecoderByType(mime) }, mime, surface)) {
            return true
        }
        for (name in candidates) {
            if (tryStartCodecByFactory({ MediaCodec.createByCodecName(name) }, mime, surface)) {
                return true
            }
        }
        return false
    }

    private fun releaseCodecLocked() {
        val old = codec
        codec = null
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.release() }
        }
    }

    override fun close() {
        synchronized(lock) {
            releaseCodecLocked()
            ownershipMachine.detach(ownershipMachine.currentState().activeOwner)
            activeSurface = null
            ptsToEpoch.clear()
        }
    }
}
