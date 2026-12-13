package com.xiongzhipeng.enchron.playbackcore

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Trace
import android.util.Log
import android.view.Surface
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
    val ptsUs: Long = Long.MIN_VALUE,
    val epoch: Long = 0L,
    val waitMs: Long = 0L
)

object VideoPacketDeliveryPolicy {
    const val MIN_SURFACE_RENDER_INTERVAL_NS: Long = 16_000_000L
    const val LATE_FRAME_PROGRESS_INTERVAL_NS: Long = 40_000_000L
    const val LATE_DROP_THRESHOLD_US: Long = -250_000L
    const val CATCHUP_BURST_DROP_THRESHOLD_US: Long = -55_000L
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

    fun shouldDropLateFrame(
        deltaUs: Long,
        lowLatencyImmediate: Boolean,
        isPaused: Boolean,
        decodedFrameCount: Long,
        elapsedSinceLastRenderNs: Long
    ): Boolean {
        if (lowLatencyImmediate || isPaused || decodedFrameCount <= 0L) {
            return false
        }
        if (deltaUs < LATE_DROP_THRESHOLD_US) {
            return elapsedSinceLastRenderNs < LATE_FRAME_PROGRESS_INTERVAL_NS
        }
        if (deltaUs < CATCHUP_BURST_DROP_THRESHOLD_US) {
            return elapsedSinceLastRenderNs < MIN_SURFACE_RENDER_INTERVAL_NS
        }
        return false
    }

    fun renderCadenceWaitMs(
        elapsedSinceLastRenderNs: Long,
        minIntervalNs: Long = MIN_SURFACE_RENDER_INTERVAL_NS
    ): Long {
        if (elapsedSinceLastRenderNs < 0L || elapsedSinceLastRenderNs >= minIntervalNs) {
            return 0L
        }
        val remainingNs = minIntervalNs - elapsedSinceLastRenderNs
        return ((remainingNs + 999_999L) / 1_000_000L).coerceIn(1L, 16L)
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
    private const val MIN_INPUT_BUFFER_BYTES_8BIT: Long = 256L * 1024L
    private const val MAX_INPUT_BUFFER_BYTES_8BIT: Long = 4L * 1024L * 1024L
    private const val MIN_INPUT_BUFFER_BYTES_HIGH_BIT_DEPTH: Long = 512L * 1024L
    private const val MAX_INPUT_BUFFER_BYTES_HIGH_BIT_DEPTH: Long = 6L * 1024L * 1024L

    fun mimeForCodecName(codecName: String): String? {
        return when (codecName.lowercase()) {
            "h264", "avc", "avc1" -> MediaFormat.MIMETYPE_VIDEO_AVC
            "hevc", "h265", "hvc1", "hev1", "dvh1", "dvhe" -> MediaFormat.MIMETYPE_VIDEO_HEVC
            "mvhevc", "mv-hevc" -> MIMETYPE_VIDEO_MVHEVC
            "av1", "av01", "dav1", "dva1" -> MediaFormat.MIMETYPE_VIDEO_AV1
            "vp9", "vp09" -> MediaFormat.MIMETYPE_VIDEO_VP9
            "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
            "mpeg4", "mp4v" -> MediaFormat.MIMETYPE_VIDEO_MPEG4
            "mpeg2video" -> MediaFormat.MIMETYPE_VIDEO_MPEG2
            else -> null
        }
    }

    fun recommendedMaxInputSize(width: Int, height: Int, bitDepth: Int = 8): Int {
        val pixels = width.toLong().coerceAtLeast(16L) * height.toLong().coerceAtLeast(16L)
        return if (bitDepth > 8) {
            (pixels / 2L)
                .coerceIn(MIN_INPUT_BUFFER_BYTES_HIGH_BIT_DEPTH, MAX_INPUT_BUFFER_BYTES_HIGH_BIT_DEPTH)
                .toInt()
        } else {
            ((pixels * 3L) / 8L)
                .coerceIn(MIN_INPUT_BUFFER_BYTES_8BIT, MAX_INPUT_BUFFER_BYTES_8BIT)
                .toInt()
        }
    }

    fun supportsHighBitDepthHevcProfiles(profiles: Collection<Int>): Boolean {
        return profiles.any {
            it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        }
    }

    fun supportsHighBitDepthAv1Profiles(profiles: Collection<Int>): Boolean {
        return profiles.any {
            it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 ||
                it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
                it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
        }
    }

    fun supportsHighBitDepthVp9Profiles(profiles: Collection<Int>): Boolean {
        return profiles.any {
            it == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
                it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
                it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus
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

internal data class DequeuedCodecOutput(
    val index: Int,
    val presentationTimeUs: Long = 0L,
    val flags: Int = 0
)

internal interface VideoCodecBackend {
    val name: String
    fun getOutputFormat(): MediaFormat? = null
    fun setOutputSurface(surface: Surface)
    fun flush()
    fun dequeueInputBuffer(timeoutUs: Long): Int
    fun getInputBuffer(index: Int): ByteBuffer?
    fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int)
    fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput
    fun getOutputImage(index: Int): Image? = null
    fun releaseOutputBuffer(index: Int, render: Boolean)
    fun releaseOutputBuffer(index: Int, renderTimestampNs: Long)
    fun stop()
    fun release()
}

private class AndroidVideoCodecBackend(
    private val instance: MediaCodec
) : VideoCodecBackend {
    private val bufferInfo = MediaCodec.BufferInfo()
    override val name: String = runCatching { instance.name }.getOrDefault("")

    override fun getOutputFormat(): MediaFormat? = runCatching { instance.outputFormat }.getOrNull()

    override fun setOutputSurface(surface: Surface) {
        instance.setOutputSurface(surface)
    }

    override fun flush() {
        instance.flush()
    }

    override fun dequeueInputBuffer(timeoutUs: Long): Int {
        return instance.dequeueInputBuffer(timeoutUs)
    }

    override fun getInputBuffer(index: Int): ByteBuffer? {
        return instance.getInputBuffer(index)
    }

    override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        instance.queueInputBuffer(index, offset, size, presentationTimeUs, flags)
    }

    override fun dequeueOutputBuffer(timeoutUs: Long): DequeuedCodecOutput {
        val idx = instance.dequeueOutputBuffer(bufferInfo, timeoutUs)
        return if (idx >= 0) {
            DequeuedCodecOutput(idx, bufferInfo.presentationTimeUs, bufferInfo.flags)
        } else {
            DequeuedCodecOutput(idx)
        }
    }

    override fun getOutputImage(index: Int): Image? {
        return runCatching { instance.getOutputImage(index) }.getOrNull()
    }

    override fun releaseOutputBuffer(index: Int, render: Boolean) {
        instance.releaseOutputBuffer(index, render)
    }

    override fun releaseOutputBuffer(index: Int, renderTimestampNs: Long) {
        instance.releaseOutputBuffer(index, renderTimestampNs)
    }

    override fun stop() {
        instance.stop()
    }

    override fun release() {
        instance.release()
    }
}

internal typealias VideoCodecBackendStarter = (
    mime: String,
    width: Int,
    height: Int,
    annexBCsd: ByteArray?,
    surface: Surface?
) -> VideoCodecBackend?

internal data class VideoCodecCandidate(
    val name: String,
    val isHardwareAccelerated: Boolean,
    val supportsRequiredBitDepth: Boolean,
    val isSecure: Boolean
)

internal typealias VideoCodecCandidateEnumerator = (
    mime: String,
    requiredBitDepth: Int
) -> List<VideoCodecCandidate>

internal typealias VideoCodecCandidateStarter = (
    codecName: String?,
    mime: String,
    surface: Surface?,
    requestSdrToneMapping: Boolean
) -> VideoCodecBackend?

class MediaCodecVideoDecoder internal constructor(
    private val ownershipMachine: SpatialSurfaceOwnershipMachine,
    private val testBackendStarter: VideoCodecBackendStarter?,
    private val clockNanos: () -> Long = System::nanoTime,
    private val testCandidateEnumerator: VideoCodecCandidateEnumerator? = null,
    private val testCandidateStarter: VideoCodecCandidateStarter? = null
) : AutoCloseable {

    constructor(
        ownershipMachine: SpatialSurfaceOwnershipMachine = SpatialSurfaceOwnershipMachine()
    ) : this(ownershipMachine, null, System::nanoTime, null, null)

    private val lifecycleLock = ReentrantReadWriteLock()
    private val inputLock = Any()
    private val outputLock = Any()
    private var codec: VideoCodecBackend? = null
    private var codecCounted: Boolean = false
    private var activeCodecName: String = ""
    private var mimeType: String? = null
    private var width: Int = 0
    private var height: Int = 0
    private var bitDepth: Int = 8
    private var preferSdrOutput: Boolean = false
    private var preferSdrOnSoftwareDecoder: Boolean = false
    private var preferredMimeOverride: String? = null
    private var dolbyVisionProfile: Int = -1
    private var dolbyVisionLevel: Int = 0
    private var nativeDolbyVisionFallbackHandler: (() -> Pair<ByteArray?, Boolean>)? = null
    private var iptPqc2Enabled: Boolean = false
    private var iptPqc2Bridge: IptPqc2SurfaceBridge? = null
    private var iptPqc2OutputFormatLogged: Boolean = false
    private var supportsVulkanP010Import: Boolean = true
    private var codecUsesImageUploadBridge: Boolean = false
    private var imageBridgeColorMode: BridgeShaderColorMode = BridgeShaderColorMode.SDR_BT709
    private var activeDeliveryMode: DynamicRangeDeliveryMode? = null
    private var colorTransfer: String = "unknown"
    private var colorPrimaries: String = "unknown"
    private var colorRange: String = "unknown"
    private var csdBytes: ByteArray? = null
    private var configuredWithFormatCsd: Boolean = false
    private var csdSubmitted: Boolean = false
    private var postFlushCsdPending: Boolean = false
    private var lowLatency: Boolean = false
    private var activeSurface: Surface? = null
    @Volatile
    private var awaitingKeyframe: Boolean = false
    private var skippedNonKeyframeCount: Int = 0
    private val queuedPacketCount = AtomicLong(0L)
    private var lastRenderedWallNs: Long = 0L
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

    @Volatile
    var fatalCodecErrorMessage: String? = null
        private set

    private val consecutiveCodecErrorCount = AtomicInteger(0)

    fun fatalErrorMessage(): String? = fatalCodecErrorMessage

    fun currentCodecName(): String = lifecycleLock.readLock().withLock { activeCodecName }
    fun currentQueuedCount(): Long = queuedPacketCount.get()

    fun isConfigured(): Boolean = lifecycleLock.readLock().withLock { codec != null }

    fun isAwaitingKeyframe(): Boolean = awaitingKeyframe

    internal fun isIptPqc2ShaderEnabled(): Boolean = lifecycleLock.readLock().withLock { iptPqc2Enabled }

    internal fun isImageUploadBridgeActive(): Boolean = lifecycleLock.readLock().withLock { codecUsesImageUploadBridge }

    internal fun currentAnnexBCsdForTesting(): ByteArray? = lifecycleLock.readLock().withLock { csdBytes?.copyOf() }

    fun probeSupportedDolbyVisionProfiles(): Set<Int> {
        val decoders = eligibleAndroidDecodersForMime(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION)
        if (decoders.isEmpty()) return emptySet()
        val rawProfiles = HashSet<Int>()
        for (info in decoders) {
            val levels = runCatching {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION).profileLevels
            }.getOrNull() ?: continue
            for (pl in levels) {
                rawProfiles.add(pl.profile)
            }
        }
        if (rawProfiles.isEmpty()) return emptySet()
        val supported = LinkedHashSet<Int>()
        for (dvProfile in DOLBY_VISION_PROBE_PROFILES) {
            val constant = DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(dvProfile) ?: continue
            if (constant in rawProfiles) {
                supported.add(dvProfile)
            }
        }
        return supported
    }

    fun hasHardwareDecoderForMime(mime: String): Boolean {
        return eligibleAndroidDecodersForMime(mime).any { it.isHardwareAccelerated }
    }

    fun resetSessionCounters() {
        decodedFrameCount = 0L
        droppedFrameCount = 0L
        lastDisplayedPtsUs = 0L
        lastRenderedWallNs = 0L
    }

    fun releaseCodec() {
        lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            activeCodecName = ""
            ptsToEpoch.clear()
            queuedPacketCount.set(0L)
            resetSessionCounters()
            skippedNonKeyframeCount = 0
            awaitingKeyframe = false
            fatalCodecErrorMessage = null
            consecutiveCodecErrorCount.set(0)
        }
    }

    fun probeDeviceDecoderSupport(
        codecName: String,
        videoWidth: Int,
        videoHeight: Int,
        annexBCsd: ByteArray? = null,
        videoBitDepth: Int = 8,
        requestSdrToneMapping: Boolean = false,
        videoColorTransfer: String = "unknown",
        videoColorPrimaries: String = "unknown",
        videoColorRange: String = "unknown",
        preferredMimeOverride: String? = null
    ): Boolean {
        val mime = VideoCodecMimeMapper.mimeForCodecName(codecName) ?: return false
        val safeWidth = videoWidth.coerceAtLeast(16)
        val safeHeight = videoHeight.coerceAtLeast(16)
        val safeBitDepth = videoBitDepth.coerceAtLeast(8)
        val starter = testBackendStarter
        if (starter != null) {
            if (preferredMimeOverride == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) {
                val dvSupported = runCatching {
                    val created = starter(preferredMimeOverride, safeWidth, safeHeight, annexBCsd?.copyOf(), null)
                    if (created != null) {
                        runCatching { created.release() }
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (dvSupported) return true
            }
            return runCatching {
                val created = starter(mime, safeWidth, safeHeight, annexBCsd?.copyOf(), null)
                if (created != null) {
                    runCatching { created.release() }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
        }
        if (preferredMimeOverride == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION &&
            eligibleAndroidDecodersForMime(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION).isNotEmpty()
        ) {
            return true
        }
        val allCandidates = eligibleAndroidDecodersForMime(mime)
        if (allCandidates.isEmpty()) {
            return false
        }
        val hasHardwareSizeSupport = allCandidates.any { info ->
            info.isHardwareAccelerated &&
                candidateSupportsBitDepth(info, mime, safeBitDepth) &&
                runCatching {
                    info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(safeWidth, safeHeight) == true
                }.getOrDefault(false)
        }
        if (hasHardwareSizeSupport) {
            return true
        }
        val format = buildProbeMediaFormat(
            mime = mime,
            videoWidth = safeWidth,
            videoHeight = safeHeight,
            videoBitDepth = safeBitDepth,
            enableLowLatency = false,
            videoColorTransfer = videoColorTransfer,
            videoColorPrimaries = videoColorPrimaries,
            videoColorRange = videoColorRange,
            annexBCsd = annexBCsd
        )
        if (tryProbeConfigureByFactory({ MediaCodec.createDecoderByType(mime) }, format)) {
            return true
        }
        val sortedCandidates = if (safeBitDepth > 8) {
            val highBitDepth = allCandidates
                .filter { candidateSupportsBitDepth(it, mime, safeBitDepth) }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            val rest = allCandidates
                .filterNot { candidateSupportsBitDepth(it, mime, safeBitDepth) }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            highBitDepth + rest
        } else {
            allCandidates.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        }
        for (info in sortedCandidates) {
            if (tryProbeConfigureByFactory({ MediaCodec.createByCodecName(info.name) }, format)) {
                return true
            }
        }
        return false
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
        videoColorRange: String = "unknown",
        preferredMimeOverride: String? = null,
        requestSdrToneMappingOnSoftwareDecoder: Boolean = false,
        useIptPqc2Shader: Boolean = false,
        dolbyVisionProfile: Int = -1,
        dolbyVisionLevel: Int = 0,
        onNativeDolbyVisionFallback: (() -> Pair<ByteArray?, Boolean>)? = null,
        supportsVulkanP010Import: Boolean = true
    ): Boolean {
        return lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            val mapped = VideoCodecMimeMapper.mimeForCodecName(codecName) ?: return@withLock false
            mimeType = mapped
            width = videoWidth.coerceAtLeast(16)
            height = videoHeight.coerceAtLeast(16)
            bitDepth = videoBitDepth.coerceAtLeast(8)
            preferSdrOutput = requestSdrToneMapping
            preferSdrOnSoftwareDecoder = requestSdrToneMappingOnSoftwareDecoder
            this.preferredMimeOverride = preferredMimeOverride
            this.dolbyVisionProfile = dolbyVisionProfile
            this.dolbyVisionLevel = dolbyVisionLevel
            nativeDolbyVisionFallbackHandler = onNativeDolbyVisionFallback
            this.supportsVulkanP010Import = supportsVulkanP010Import
            codecUsesImageUploadBridge = false
            imageBridgeColorMode = BridgeShaderColorMode.SDR_BT709
            iptPqc2Enabled = useIptPqc2Shader
            iptPqc2OutputFormatLogged = false
            activeDeliveryMode = null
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
            lastRenderedWallNs = 0L
            decodedFrameCount = 0L
            droppedFrameCount = 0L
            lastDisplayedPtsUs = 0L
            fatalCodecErrorMessage = null
            consecutiveCodecErrorCount.set(0)
            if (outputSurface != null && owner != SurfaceOwnerKind.NONE) {
                ownershipMachine.attach(owner)
                if (ownershipMachine.currentState().phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
                    ownershipMachine.completeDynamicSwitch(true)
                }
            }
            startCodecLocked(outputSurface)
        }
    }

    fun beginSurfaceHandoff(targetOwner: SurfaceOwnerKind): SurfaceOwnershipState {
        val transitioned = ownershipMachine.beginDynamicSwitch(targetOwner)
        if (transitioned.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
            lifecycleLock.writeLock().withLock {
                releasePendingOutputBufferLocked(codec)
            }
        }
        return ownershipMachine.currentState()
    }

    fun cancelSurfaceHandoff(): SurfaceOwnershipState {
        return lifecycleLock.writeLock().withLock {
            ownershipMachine.cancelDynamicSwitch()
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
                    lastRenderedWallNs = 0L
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
                lastRenderedWallNs = 0L
                releasePendingOutputBufferLocked(activeCodec)
                if (flushBeforeSwitch) {
                    beginPlaybackCoreTrace("enchron.codec.flush")
                    try {
                        flushActiveCodecLocked(activeCodec)
                    } finally {
                        endPlaybackCoreTrace()
                    }
                }
                val bridge = iptPqc2Bridge
                val switched = if ((iptPqc2Enabled || codecUsesImageUploadBridge) && bridge != null) {
                    runCatching {
                        bridge.setOutputSurface(newSurface)
                    }.onFailure { err ->
                        safeLogWarn("iptPqc2Bridge.setOutputSurface failed on $activeCodecName: ${err.message}")
                    }.getOrDefault(false)
                } else {
                    runCatching {
                        activeCodec.setOutputSurface(newSurface)
                        true
                    }.onFailure { err ->
                        safeLogWarn("setOutputSurface failed on $activeCodecName: ${err.message}")
                    }.getOrDefault(false)
                }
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

    fun advanceEpoch(newEpoch: Long) {
        currentEpoch.updateAndGet { prev -> if (newEpoch > prev) newEpoch else prev }
    }

    fun flushForSeek(newEpoch: Long) {
        beginPlaybackCoreTrace("enchron.codec.flush")
        try {
            lifecycleLock.writeLock().withLock {
                currentEpoch.set(newEpoch)
                val activeCodec = codec
                if (activeCodec == null) {
                    resetPostFlushStateLocked()
                    return@withLock
                }
                if (!flushActiveCodecLocked(activeCodec)) {
                    val surface = activeSurface
                    releaseCodecLocked()
                    if (surface != null) {
                        startCodecLocked(surface)
                    }
                    resetPostFlushStateLocked()
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    private fun resetPostFlushStateLocked() {
        ptsToEpoch.clear()
        awaitingKeyframe = true
        skippedNonKeyframeCount = 0
        lastRenderedWallNs = 0L
        fatalCodecErrorMessage = null
        consecutiveCodecErrorCount.set(0)
        if (!configuredWithFormatCsd) {
            csdSubmitted = false
        }
        postFlushCsdPending = true
    }

    private fun flushActiveCodecLocked(activeCodec: VideoCodecBackend): Boolean {
        releasePendingOutputBufferLocked(activeCodec)
        val flushed = runCatching {
            activeCodec.flush()
            true
        }.onFailure { err ->
            safeLogWarn("flush failed on $activeCodecName: ${err.message}")
        }.getOrDefault(false)
        resetPostFlushStateLocked()
        return flushed
    }

    private fun resolveCsdToSubmitLocked(packetBytes: ByteArray): ByteArray? {
        val extracted = mimeType?.let { VideoCodecMimeMapper.extractParameterSetCsd(it, packetBytes) }
        if (!csdSubmitted) {
            return extracted ?: csdBytes?.takeIf { it.isNotEmpty() && isAnnexB(it) }
        }
        if (postFlushCsdPending && extracted != null) {
            val unchanged = csdBytes?.contentEquals(extracted) == true
            if (!unchanged) {
                return extracted
            }
        }
        return null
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
                    if (!csdSubmitted || (postFlushCsdPending && isKeyframe)) {
                        val packetCopy = data.copyOfRange(offset, offset + size)
                        val csdToSubmit = resolveCsdToSubmitLocked(packetCopy)
                        if (csdToSubmit != null) {
                            val cfgIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }
                                .onFailure { err -> recordCodecException("dequeueInputBuffer", err) }
                                .getOrDefault(-1)
                            if (cfgIdx < 0) return@withLock false
                            val cfgBuf = activeCodec.getInputBuffer(cfgIdx) ?: return@withLock false
                            cfgBuf.clear()
                            if (csdToSubmit.size <= cfgBuf.remaining()) {
                                cfgBuf.put(csdToSubmit)
                                val cfgOk = runCatching {
                                    activeCodec.queueInputBuffer(
                                        cfgIdx,
                                        0,
                                        csdToSubmit.size,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    )
                                    true
                                }.onFailure { err ->
                                    recordCodecException("queueInputBuffer", err)
                                }.getOrDefault(false)
                                if (cfgOk) {
                                    consecutiveCodecErrorCount.set(0)
                                    csdBytes = csdToSubmit
                                    csdSubmitted = true
                                    postFlushCsdPending = false
                                }
                            } else {
                                runCatching { activeCodec.queueInputBuffer(cfgIdx, 0, 0, 0L, 0) }
                            }
                        } else if (isKeyframe) {
                            postFlushCsdPending = false
                        }
                    }
                    val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }
                        .onFailure { err -> recordCodecException("dequeueInputBuffer", err) }
                        .getOrDefault(-1)
                    if (inputIdx < 0) {
                        return@withLock false
                    }
                    val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return@withLock false
                    inputBuf.clear()
                    if (size > inputBuf.remaining()) {
                        safeLogError("Input packet ($size bytes) exceeds $activeCodecName buffer (${inputBuf.remaining()} bytes)")
                        runCatching { activeCodec.queueInputBuffer(inputIdx, 0, 0, 0L, 0) }
                        return@withLock false
                    }
                    inputBuf.put(data, offset, size)
                    val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    val clampedPtsUs = ptsUs.coerceAtLeast(0L)
                    recordPtsEpoch(clampedPtsUs, epoch)
                    val queuedOk = runCatching {
                        activeCodec.queueInputBuffer(inputIdx, 0, size, clampedPtsUs, flags)
                        true
                    }.onFailure { err ->
                        recordCodecException("queueInputBuffer", err)
                    }.getOrDefault(false)
                    if (!queuedOk) {
                        consumePtsEpoch(clampedPtsUs)
                        return@withLock false
                    }
                    consecutiveCodecErrorCount.set(0)
                    queuedPacketCount.incrementAndGet()
                    if (isKeyframe) {
                        awaitingKeyframe = false
                        skippedNonKeyframeCount = 0
                        postFlushCsdPending = false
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
                    if (!csdSubmitted || (postFlushCsdPending && isKeyframe)) {
                        val probeBytes = ByteArray(size)
                        val probeDup = directBuffer.duplicate()
                        probeDup.position(0)
                        probeDup.limit(size)
                        probeDup.get(probeBytes)
                        val csdToSubmit = resolveCsdToSubmitLocked(probeBytes)
                        if (csdToSubmit != null) {
                            val cfgIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }
                                .onFailure { err -> recordCodecException("dequeueInputBuffer", err) }
                                .getOrDefault(-1)
                            if (cfgIdx < 0) {
                                return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                            }
                            val cfgBuf = activeCodec.getInputBuffer(cfgIdx) ?: return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                            cfgBuf.clear()
                            if (csdToSubmit.size <= cfgBuf.remaining()) {
                                cfgBuf.put(csdToSubmit)
                                val cfgOk = runCatching {
                                    activeCodec.queueInputBuffer(
                                        cfgIdx,
                                        0,
                                        csdToSubmit.size,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    )
                                    true
                                }.onFailure { err ->
                                    recordCodecException("queueInputBuffer", err)
                                }.getOrDefault(false)
                                if (cfgOk) {
                                    consecutiveCodecErrorCount.set(0)
                                    csdBytes = csdToSubmit
                                    csdSubmitted = true
                                    postFlushCsdPending = false
                                }
                            } else {
                                runCatching { activeCodec.queueInputBuffer(cfgIdx, 0, 0, 0L, 0) }
                            }
                        } else if (isKeyframe) {
                            postFlushCsdPending = false
                        }
                    }
                    val inputIdx = runCatching { activeCodec.dequeueInputBuffer(timeoutUs) }
                        .onFailure { err -> recordCodecException("dequeueInputBuffer", err) }
                        .getOrDefault(-1)
                    if (inputIdx < 0) {
                        return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                    }
                    val inputBuf = activeCodec.getInputBuffer(inputIdx) ?: return@withLock VideoQueueOutcome.TRY_AGAIN_LATER
                    inputBuf.clear()
                    if (size > inputBuf.remaining()) {
                        safeLogError("Direct packet ($size bytes) exceeds $activeCodecName buffer (${inputBuf.remaining()} bytes)")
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
                        recordCodecException("queueInputBuffer", err)
                    }.getOrDefault(false)
                    if (!queuedOk) {
                        consumePtsEpoch(clampedPtsUs)
                        return@withLock VideoQueueOutcome.REJECTED
                    }
                    consecutiveCodecErrorCount.set(0)
                    queuedPacketCount.incrementAndGet()
                    if (isKeyframe) {
                        awaitingKeyframe = false
                        skippedNonKeyframeCount = 0
                        postFlushCsdPending = false
                    }
                    VideoQueueOutcome.QUEUED
                }
            }
        } finally {
            endPlaybackCoreTrace()
        }
    }

    private fun isSecureDecoder(info: MediaCodecInfo, mime: String): Boolean {
        if (info.name.endsWith(".secure", ignoreCase = true)) {
            return true
        }
        return runCatching {
            info.getCapabilitiesForType(mime)
                .isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
        }.getOrDefault(false)
    }

    private fun eligibleAndroidDecodersForMime(mime: String): List<MediaCodecInfo> {
        return runCatching {
            val seenNames = LinkedHashSet<String>()
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                        !isSecureDecoder(info, mime) &&
                        seenNames.add(info.name)
                }
        }.getOrDefault(emptyList())
    }

    private fun filterAndDeduplicateCandidates(candidates: List<VideoCodecCandidate>): List<VideoCodecCandidate> {
        val seenNames = LinkedHashSet<String>()
        return candidates.filter { candidate ->
            !candidate.isSecure &&
                !candidate.name.endsWith(".secure", ignoreCase = true) &&
                seenNames.add(candidate.name)
        }
    }

    private fun enumerateAndroidCodecCandidates(mime: String, requiredBitDepth: Int): List<VideoCodecCandidate> {
        return eligibleAndroidDecodersForMime(mime).map { info ->
            VideoCodecCandidate(
                name = info.name,
                isHardwareAccelerated = info.isHardwareAccelerated,
                supportsRequiredBitDepth = candidateSupportsBitDepth(info, mime, requiredBitDepth),
                isSecure = false
            )
        }
    }

    private fun candidateSupportsBitDepth(info: MediaCodecInfo, mime: String, requiredBitDepth: Int): Boolean {
        if (requiredBitDepth <= 8) {
            return true
        }
        val profiles = runCatching {
            info.getCapabilitiesForType(mime).profileLevels.map { it.profile }
        }.getOrDefault(emptyList())
        return when {
            mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) ->
                VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(profiles)
            mime.equals(MediaFormat.MIMETYPE_VIDEO_AV1, ignoreCase = true) ->
                VideoCodecMimeMapper.supportsHighBitDepthAv1Profiles(profiles)
            mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true) ->
                VideoCodecMimeMapper.supportsHighBitDepthVp9Profiles(profiles)
            else -> true
        }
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
                    val initialOwnership = ownershipMachine.currentState()
                    val canHoldEarly = initialOwnership.canSubmitDecodedFrame && activeSurface != null
                    val outIdx: Int
                    val ptsUs: Long
                    val frameEpoch: Long
                    if (pendingOutputIdx >= 0) {
                        outIdx = pendingOutputIdx
                        ptsUs = pendingOutputPtsUs
                        frameEpoch = pendingOutputEpoch
                        val deltaUs = ptsUs - audioClockUs
                        if (canHoldEarly &&
                            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
                                deltaUs = deltaUs,
                                lowLatencyImmediate = lowLatencyImmediate,
                                isPaused = isPaused,
                                decodedFrameCount = decodedFrameCount,
                                frameEpoch = frameEpoch,
                                currentEpoch = currentEpoch.get()
                            )
                        ) {
                            return@withLock VideoDrainResult(VideoDrainKind.EARLY_WAIT, ptsUs, frameEpoch)
                        }
                        pendingOutputIdx = -1
                        pendingOutputPtsUs = Long.MIN_VALUE
                        pendingOutputEpoch = 0L
                    } else {
                        var dequeued = DequeuedCodecOutput(MediaCodec.INFO_TRY_AGAIN_LATER)
                        for (attempt in 0 until 3) {
                            var threw = false
                            dequeued = runCatching { activeCodec.dequeueOutputBuffer(dequeueTimeoutUs) }
                                .onFailure { err ->
                                    threw = true
                                    recordCodecException("dequeueOutputBuffer", err)
                                }
                                .getOrDefault(DequeuedCodecOutput(-99))
                            lastOutputCode = dequeued.index
                            if (!threw && (dequeued.index >= 0 ||
                                dequeued.index == MediaCodec.INFO_TRY_AGAIN_LATER ||
                                dequeued.index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                                dequeued.index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED)
                            ) {
                                consecutiveCodecErrorCount.set(0)
                            }
                            if (dequeued.index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val bridge = iptPqc2Bridge
                                if ((iptPqc2Enabled || codecUsesImageUploadBridge) && bridge != null) {
                                    val outFmt = runCatching { activeCodec.getOutputFormat() }.getOrNull()
                                    if (outFmt != null) {
                                        val outW = if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                            runCatching { outFmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                                        } else {
                                            0
                                        }
                                        val outH = if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                            runCatching { outFmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                                        } else {
                                            0
                                        }
                                        if (outW > 0 && outH > 0) {
                                            bridge.updateVideoSize(outW, outH)
                                        }
                                        if (iptPqc2Enabled) {
                                            val colorStd = if (outFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                                                runCatching { outFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrDefault(-1)
                                            } else {
                                                -1
                                            }
                                            val colorRng = if (outFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                                                runCatching { outFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrDefault(-1)
                                            } else {
                                                -1
                                            }
                                            bridge.updateInputColorFormat(colorStd, colorRng)
                                            if (!iptPqc2OutputFormatLogged) {
                                                iptPqc2OutputFormatLogged = true
                                                safeLogInfo(
                                                    "IPT-PQ-C2 output format on $activeCodecName: colorStandard=$colorStd colorRange=$colorRng size=${outW}x$outH"
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (dequeued.index != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED &&
                                dequeued.index != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                            ) {
                                break
                            }
                        }
                        if (dequeued.index < 0) {
                            return@withLock VideoDrainResult(VideoDrainKind.NONE)
                        }
                        outIdx = dequeued.index
                        ptsUs = dequeued.presentationTimeUs
                        frameEpoch = consumePtsEpoch(ptsUs) ?: (currentEpoch.get() - 1L)
                        val deltaUs = ptsUs - audioClockUs
                        if (canHoldEarly &&
                            VideoPacketDeliveryPolicy.shouldHoldForEarlyPresentation(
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
                            return@withLock VideoDrainResult(VideoDrainKind.EARLY_WAIT, ptsUs, frameEpoch)
                        }
                    }
                    val ownershipState = ownershipMachine.currentState()
                    val staleEpoch = frameEpoch < currentEpoch.get()
                    val canRender = ownershipState.canSubmitDecodedFrame && activeSurface != null
                    if (staleEpoch || !canRender) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        val intentionalHandoffSuppression = !staleEpoch &&
                            ownershipState.phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC
                        if (!intentionalHandoffSuppression) {
                            droppedFrameCount++
                        }
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    if (renderAtOrAfterPtsUs != Long.MIN_VALUE && ptsUs < renderAtOrAfterPtsUs) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        return@withLock VideoDrainResult(VideoDrainKind.SKIPPED_FOR_SEEK, ptsUs, frameEpoch)
                    }
                    val deltaUs = ptsUs - audioClockUs
                    val nowNs = clockNanos()
                    val elapsedSinceLastRenderNs = if (lastRenderedWallNs > 0L) {
                        (nowNs - lastRenderedWallNs).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }
                    val shouldDrop = VideoPacketDeliveryPolicy.shouldDropLateFrame(
                        deltaUs = deltaUs,
                        lowLatencyImmediate = lowLatencyImmediate,
                        isPaused = isPaused,
                        decodedFrameCount = decodedFrameCount,
                        elapsedSinceLastRenderNs = elapsedSinceLastRenderNs
                    )
                    if (shouldDrop) {
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                        droppedFrameCount++
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    val useScheduledTimestamp = !lowLatencyImmediate && !isPaused && decodedFrameCount > 0L
                    if (!useScheduledTimestamp && !lowLatencyImmediate && canHoldEarly) {
                        val cadenceWaitMs = VideoPacketDeliveryPolicy.renderCadenceWaitMs(
                            elapsedSinceLastRenderNs = elapsedSinceLastRenderNs
                        )
                        if (cadenceWaitMs > 0L) {
                            pendingOutputIdx = outIdx
                            pendingOutputPtsUs = ptsUs
                            pendingOutputEpoch = frameEpoch
                            return@withLock VideoDrainResult(
                                kind = VideoDrainKind.EARLY_WAIT,
                                ptsUs = ptsUs,
                                epoch = frameEpoch,
                                waitMs = cadenceWaitMs
                            )
                        }
                    }
                    val released = runCatching {
                        val bridge = iptPqc2Bridge
                        if (codecUsesImageUploadBridge && bridge != null) {
                            val renderTimestampNs = if (useScheduledTimestamp) {
                                VideoPacketDeliveryPolicy.computeRenderTimestampNs(
                                    nowNs = nowNs,
                                    ptsUs = ptsUs,
                                    audioClockUs = audioClockUs
                                )
                            } else {
                                nowNs
                            }
                            val isFullRange = iptPqc2Enabled ||
                                colorRange.equals("pc", ignoreCase = true) ||
                                colorRange.equals("full", ignoreCase = true)
                            val image = activeCodec.getOutputImage(outIdx)
                            val rendered = if (image != null) {
                                image.use {
                                    bridge.renderOutputImage(
                                        image = it,
                                        colorMode = imageBridgeColorMode,
                                        isFullRange = isFullRange,
                                        presentationTimeNs = renderTimestampNs
                                    )
                                }
                            } else {
                                false
                            }
                            activeCodec.releaseOutputBuffer(outIdx, false)
                            rendered
                        } else if (useScheduledTimestamp) {
                            val renderTimestampNs = VideoPacketDeliveryPolicy.computeRenderTimestampNs(
                                nowNs = nowNs,
                                ptsUs = ptsUs,
                                audioClockUs = audioClockUs
                            )
                            activeCodec.releaseOutputBuffer(outIdx, renderTimestampNs)
                            true
                        } else {
                            activeCodec.releaseOutputBuffer(outIdx, true)
                            true
                        }
                    }.onFailure { err ->
                        recordCodecException("releaseOutputBuffer", err)
                        runCatching { activeCodec.releaseOutputBuffer(outIdx, false) }
                    }.getOrDefault(false)
                    if (!released) {
                        return@withLock VideoDrainResult(VideoDrainKind.NONE)
                    }
                    consecutiveCodecErrorCount.set(0)
                    lastRenderedWallNs = clockNanos()
                    decodedFrameCount++
                    lastDisplayedPtsUs = ptsUs
                    VideoDrainResult(VideoDrainKind.RENDERED, ptsUs, frameEpoch)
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

    private fun buildProbeMediaFormat(
        mime: String,
        videoWidth: Int,
        videoHeight: Int,
        videoBitDepth: Int,
        enableLowLatency: Boolean,
        videoColorTransfer: String,
        videoColorPrimaries: String,
        videoColorRange: String,
        annexBCsd: ByteArray?
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, videoWidth, videoHeight)
        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            VideoCodecMimeMapper.recommendedMaxInputSize(videoWidth, videoHeight, videoBitDepth)
        )
        if (enableLowLatency) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        when (videoColorTransfer.lowercase()) {
            "smpte2084" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            "arib-std-b67" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
            "bt709" -> format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        when (videoColorPrimaries.lowercase()) {
            "bt2020" -> format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            "bt709" -> format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        }
        when (videoColorRange.lowercase()) {
            "pc", "full" -> format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            "tv", "limited" -> format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        annexBCsd?.let { raw ->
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

    private fun buildMediaFormat(
        mime: String,
        surface: Surface?,
        requestSdrToneMapping: Boolean
    ): MediaFormat {
        val format = buildProbeMediaFormat(
            mime = mime,
            videoWidth = width,
            videoHeight = height,
            videoBitDepth = bitDepth,
            enableLowLatency = lowLatency,
            videoColorTransfer = colorTransfer,
            videoColorPrimaries = colorPrimaries,
            videoColorRange = colorRange,
            annexBCsd = csdBytes
        )
        if (mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION && dolbyVisionProfile > 0) {
            DynamicRangePlaybackPolicy.dolbyVisionCodecProfileConstant(dolbyVisionProfile)?.let { profileConst ->
                format.setInteger(MediaFormat.KEY_PROFILE, profileConst)
            }
        }
        if (surface != null && requestSdrToneMapping && bitDepth > 8) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        return format
    }

    private fun recordCodecException(operation: String, err: Throwable) {
        if (ownershipMachine.currentState().phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC) {
            return
        }
        val codecLabel = activeCodecName.ifBlank { mimeType ?: "unknown" }
        val isNonRecoverable = err is MediaCodec.CodecException &&
            runCatching { !err.isTransient && !err.isRecoverable }.getOrDefault(false)
        val count = consecutiveCodecErrorCount.incrementAndGet()
        safeLogWarn("$operation failed on $codecLabel (count=$count): ${err.message ?: err.javaClass.simpleName}")
        if ((isNonRecoverable || count >= FATAL_CONSECUTIVE_CODEC_ERROR_THRESHOLD) && fatalCodecErrorMessage == null) {
            fatalCodecErrorMessage = "Video decoder $codecLabel error: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun tryProbeConfigureByFactory(factory: () -> MediaCodec, format: MediaFormat): Boolean {
        var created: MediaCodec? = null
        return try {
            val instance = factory()
            created = instance
            instance.configure(format, null, null, 0)
            true
        } catch (err: Throwable) {
            val name = runCatching { created?.name }.getOrNull() ?: "unknown"
            safeLogWarn("probe configure failed on $name: ${err.message ?: err.javaClass.simpleName}")
            false
        } finally {
            runCatching { created?.release() }
        }
    }

    private fun safeLogInfo(message: String) {
        runCatching { Log.i("EnchronVideoDecoder", message) }
    }

    private fun safeLogWarn(message: String) {
        runCatching { Log.w("EnchronVideoDecoder", message) }
    }

    private fun safeLogError(message: String) {
        runCatching { Log.e("EnchronVideoDecoder", message) }
    }

    private fun tryStartCodecByFactory(
        factory: () -> MediaCodec,
        mime: String,
        surface: Surface?,
        requestSdrToneMapping: Boolean
    ): Boolean {
        var created: MediaCodec? = null
        var counted = false
        return runCatching {
            val instance = factory()
            created = instance
            onVideoDecoderCreated()
            counted = true
            instance.configure(buildMediaFormat(mime, surface, requestSdrToneMapping), surface, null, 0)
            instance.start()
            val wrapped = AndroidVideoCodecBackend(instance)
            codec = wrapped
            codecCounted = true
            activeCodecName = wrapped.name
            val hasFormatCsd = csdBytes?.let { it.isNotEmpty() && isAnnexB(it) } == true
            configuredWithFormatCsd = hasFormatCsd
            csdSubmitted = hasFormatCsd
            postFlushCsdPending = false
            true
        }.getOrElse { err ->
            val name = runCatching { created?.name }.getOrNull() ?: mime
            safeLogWarn("MediaCodec configure/start failed on $name (${width}x$height, bitDepth=$bitDepth, sdrToneMap=$requestSdrToneMapping): ${err.message ?: err.javaClass.simpleName}")
            runCatching { created?.release() }
            if (counted) {
                onVideoDecoderReleased()
            }
            false
        }
    }

    private fun tryStartSingleCandidateLocked(
        codecName: String?,
        mime: String,
        surface: Surface?,
        requestSdrToneMapping: Boolean
    ): Boolean {
        val candidateStarter = testCandidateStarter
        if (candidateStarter != null) {
            return runCatching {
                val created = candidateStarter(codecName, mime, surface, requestSdrToneMapping)
                    ?: return@runCatching false
                onVideoDecoderCreated()
                codec = created
                codecCounted = true
                activeCodecName = created.name
                val hasFormatCsd = csdBytes?.let { it.isNotEmpty() && isAnnexB(it) } == true
                configuredWithFormatCsd = hasFormatCsd
                csdSubmitted = hasFormatCsd
                postFlushCsdPending = false
                true
            }.getOrDefault(false)
        }
        val factory: () -> MediaCodec = if (codecName != null) {
            { MediaCodec.createByCodecName(codecName) }
        } else {
            { MediaCodec.createDecoderByType(mime) }
        }
        return tryStartCodecByFactory(factory, mime, surface, requestSdrToneMapping)
    }

    private fun closeIptPqc2BridgeLocked() {
        val bridge = iptPqc2Bridge
        iptPqc2Bridge = null
        iptPqc2OutputFormatLogged = false
        if (bridge != null) {
            runCatching { bridge.close() }
        }
    }

    private fun ensureBridgeLocked(outputSurface: Surface): IptPqc2SurfaceBridge? {
        val existing = iptPqc2Bridge
        if (existing != null) {
            val swapped = runCatching { existing.setOutputSurface(outputSurface) }.getOrDefault(false)
            if (swapped) {
                existing.updateVideoSize(width.coerceAtLeast(16), height.coerceAtLeast(16))
                return existing
            }
            closeIptPqc2BridgeLocked()
        }
        val created = runCatching {
            IptPqc2SurfaceBridge(
                initialOutputSurface = outputSurface,
                width = width.coerceAtLeast(16),
                height = height.coerceAtLeast(16)
            )
        }.onFailure { err ->
            safeLogWarn("Failed to create IptPqc2SurfaceBridge: ${err.message ?: err.javaClass.simpleName}")
        }.getOrNull()
        if (created != null) {
            iptPqc2Bridge = created
        }
        return created
    }

    private fun resolveCodecTargetSurfaceLocked(outputSurface: Surface?): Surface? {
        if (outputSurface == null) {
            closeIptPqc2BridgeLocked()
            return null
        }
        if (!iptPqc2Enabled) {
            closeIptPqc2BridgeLocked()
            return outputSurface
        }
        return ensureBridgeLocked(outputSurface)?.inputSurface ?: outputSurface
    }

    private fun resolveImageBridgeColorMode(): BridgeShaderColorMode {
        return when {
            iptPqc2Enabled -> BridgeShaderColorMode.IPT_PQ_C2
            colorTransfer.equals("smpte2084", ignoreCase = true) -> BridgeShaderColorMode.HDR10_PQ
            colorTransfer.equals("arib-std-b67", ignoreCase = true) -> BridgeShaderColorMode.HLG
            else -> BridgeShaderColorMode.SDR_BT709
        }
    }

    private fun tryStartBaseLayerCandidateLocked(
        codecName: String?,
        isHardwareAccelerated: Boolean,
        mime: String,
        outputSurface: Surface?
    ): Boolean {
        val needsSwImageBridge = outputSurface != null &&
            bitDepth > 8 &&
            !isHardwareAccelerated &&
            !supportsVulkanP010Import
        if (needsSwImageBridge) {
            val bridge = ensureBridgeLocked(outputSurface!!)
            if (bridge != null || testCandidateStarter != null) {
                imageBridgeColorMode = resolveImageBridgeColorMode()
                codecUsesImageUploadBridge = true
                if (tryStartSingleCandidateLocked(
                        codecName = codecName,
                        mime = mime,
                        surface = null,
                        requestSdrToneMapping = false
                    )
                ) {
                    return true
                }
                codecUsesImageUploadBridge = false
                return false
            }
        }
        codecUsesImageUploadBridge = false
        val targetSurface = if (iptPqc2Enabled && outputSurface != null) {
            ensureBridgeLocked(outputSurface)?.inputSurface ?: outputSurface
        } else {
            outputSurface
        }
        val started = tryStartCandidateWithSdrRetryLocked(
            codecName = codecName,
            isHardwareAccelerated = isHardwareAccelerated,
            mime = mime,
            surface = targetSurface
        )
        if (started && !iptPqc2Enabled && !codecUsesImageUploadBridge) {
            closeIptPqc2BridgeLocked()
        }
        return started
    }

    private fun tryStartCandidateWithSdrRetryLocked(
        codecName: String?,
        isHardwareAccelerated: Boolean,
        mime: String,
        surface: Surface?
    ): Boolean {
        val wantsSdr = surface != null &&
            bitDepth > 8 &&
            (preferSdrOutput || (!isHardwareAccelerated && preferSdrOnSoftwareDecoder))
        if (wantsSdr) {
            if (tryStartSingleCandidateLocked(codecName, mime, surface, requestSdrToneMapping = true)) {
                return true
            }
            return tryStartSingleCandidateLocked(codecName, mime, surface, requestSdrToneMapping = false)
        }
        return tryStartSingleCandidateLocked(codecName, mime, surface, requestSdrToneMapping = false)
    }

    private fun startCodecLocked(surface: Surface?): Boolean {
        val mime = mimeType ?: return false
        val starter = testBackendStarter
        if (starter != null) {
            if (preferredMimeOverride == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) {
                val dvStarted = runCatching {
                    val created = starter(preferredMimeOverride!!, width, height, csdBytes?.copyOf(), surface)
                        ?: return@runCatching false
                    onVideoDecoderCreated()
                    codec = created
                    codecCounted = true
                    activeCodecName = created.name
                    activeDeliveryMode = DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION
                    val hasFormatCsd = csdBytes?.let { it.isNotEmpty() && isAnnexB(it) } == true
                    configuredWithFormatCsd = hasFormatCsd
                    csdSubmitted = hasFormatCsd
                    postFlushCsdPending = false
                    true
                }.getOrDefault(false)
                if (dvStarted) return true
                val fallback = nativeDolbyVisionFallbackHandler?.invoke()
                if (fallback != null) {
                    csdBytes = fallback.first?.copyOf()
                    iptPqc2Enabled = fallback.second
                    if (iptPqc2Enabled) {
                        colorTransfer = "bt709"
                        colorPrimaries = "bt709"
                        colorRange = "pc"
                    }
                }
                preferredMimeOverride = null
            }
            val targetSurface = resolveCodecTargetSurfaceLocked(surface)
            val started = runCatching {
                val created = starter(mime, width, height, csdBytes?.copyOf(), targetSurface) ?: return@runCatching false
                onVideoDecoderCreated()
                codec = created
                codecCounted = true
                activeCodecName = created.name
                val hasFormatCsd = csdBytes?.let { it.isNotEmpty() && isAnnexB(it) } == true
                configuredWithFormatCsd = hasFormatCsd
                csdSubmitted = hasFormatCsd
                postFlushCsdPending = false
                true
            }.getOrDefault(false)
            if (!started) {
                closeIptPqc2BridgeLocked()
            }
            return started
        }
        if (preferredMimeOverride == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION) {
            val dvMime = MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
            val rawDvCandidates = testCandidateEnumerator?.invoke(dvMime, bitDepth)
                ?: enumerateAndroidCodecCandidates(dvMime, bitDepth)
            val eligibleDvCandidates = filterAndDeduplicateCandidates(rawDvCandidates)
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            for (candidate in eligibleDvCandidates) {
                if (tryStartCandidateWithSdrRetryLocked(
                        codecName = candidate.name,
                        isHardwareAccelerated = candidate.isHardwareAccelerated,
                        mime = dvMime,
                        surface = surface
                    )
                ) {
                    activeDeliveryMode = DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION
                    return true
                }
            }
            val fallback = nativeDolbyVisionFallbackHandler?.invoke()
            if (fallback != null) {
                csdBytes = fallback.first?.copyOf()
                iptPqc2Enabled = fallback.second
                if (iptPqc2Enabled) {
                    colorTransfer = "bt709"
                    colorPrimaries = "bt709"
                    colorRange = "pc"
                }
            }
            preferredMimeOverride = null
        }
        imageBridgeColorMode = resolveImageBridgeColorMode()
        codecUsesImageUploadBridge = false
        val rawCandidates = testCandidateEnumerator?.invoke(mime, bitDepth)
            ?: enumerateAndroidCodecCandidates(mime, bitDepth)
        val eligibleCandidates = filterAndDeduplicateCandidates(rawCandidates)
        val defaultIsHardware = eligibleCandidates.any { it.isHardwareAccelerated }
        val triedNames = HashSet<String>()
        if (bitDepth > 8) {
            val highBitDepthPreferred = eligibleCandidates
                .filter { it.supportsRequiredBitDepth }
                .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            for (candidate in highBitDepthPreferred) {
                if (triedNames.add(candidate.name) &&
                    tryStartBaseLayerCandidateLocked(
                        codecName = candidate.name,
                        isHardwareAccelerated = candidate.isHardwareAccelerated,
                        mime = mime,
                        outputSurface = surface
                    )
                ) {
                    activeDeliveryMode = if (iptPqc2Enabled) {
                        DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK
                    } else {
                        null
                    }
                    return true
                }
            }
        }
        if (tryStartBaseLayerCandidateLocked(
                codecName = null,
                isHardwareAccelerated = defaultIsHardware,
                mime = mime,
                outputSurface = surface
            )
        ) {
            activeDeliveryMode = if (iptPqc2Enabled) {
                DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK
            } else {
                null
            }
            return true
        }
        for (candidate in eligibleCandidates.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }) {
            if (triedNames.add(candidate.name) &&
                tryStartBaseLayerCandidateLocked(
                    codecName = candidate.name,
                    isHardwareAccelerated = candidate.isHardwareAccelerated,
                    mime = mime,
                    outputSurface = surface
                )
            ) {
                activeDeliveryMode = if (iptPqc2Enabled) {
                    DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK
                } else {
                    null
                }
                return true
            }
        }
        codecUsesImageUploadBridge = false
        closeIptPqc2BridgeLocked()
        return false
    }

    private fun releasePendingOutputBufferLocked(activeCodec: VideoCodecBackend?) {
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
        configuredWithFormatCsd = false
        csdSubmitted = false
        postFlushCsdPending = false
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
        codecUsesImageUploadBridge = false
        closeIptPqc2BridgeLocked()
        activeDeliveryMode = null
    }

    override fun close() {
        lifecycleLock.writeLock().withLock {
            releaseCodecLocked()
            val cur = ownershipMachine.currentState()
            if (cur.activeOwner != SurfaceOwnerKind.NONE) {
                ownershipMachine.detach(cur.activeOwner)
            } else if (cur.pendingOwner != SurfaceOwnerKind.NONE) {
                ownershipMachine.detach(cur.pendingOwner)
            }
            activeSurface = null
            ptsToEpoch.clear()
            queuedPacketCount.set(0L)
            resetSessionCounters()
            fatalCodecErrorMessage = null
            consecutiveCodecErrorCount.set(0)
        }
    }

    companion object {
        private const val FATAL_CONSECUTIVE_CODEC_ERROR_THRESHOLD: Int = 3
        private val DOLBY_VISION_PROBE_PROFILES: IntArray = intArrayOf(5, 7, 8, 9, 10, 20)
        private val liveVideoDecoders = AtomicInteger(0)

        fun activeVideoDecoderCount(): Int = liveVideoDecoders.get()

        internal fun onVideoDecoderCreated() {
            liveVideoDecoders.incrementAndGet()
        }

        internal fun onVideoDecoderReleased() {
            liveVideoDecoders.decrementAndGet()
        }
    }
}
