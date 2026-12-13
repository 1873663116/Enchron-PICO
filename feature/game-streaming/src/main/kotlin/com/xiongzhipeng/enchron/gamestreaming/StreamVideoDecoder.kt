package com.xiongzhipeng.enchron.gamestreaming

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.xiongzhipeng.enchron.nativemedia.NativeHdrMetadata
import com.xiongzhipeng.enchron.nativemedia.NativeMoonlightClient
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class StreamVideoDecoderState {
    enum class ConfigureAction {
        DEFER_UNTIL_SURFACE,
        START_CODEC_AND_REQUEST_IDR
    }

    enum class SurfaceBindAction {
        WAIT_FOR_STREAM_CONFIG,
        TRY_SET_OUTPUT_SURFACE,
        START_CODEC_AND_REQUEST_IDR
    }

    enum class SubmitDecision {
        DROP_AWAITING_SURFACE,
        REQUEST_IDR,
        DECODE
    }

    enum class ErrorRecoveryAction {
        REQUEST_IDR,
        REBUILD_AND_REQUEST_IDR
    }

    data class FrameRenderResult(
        val isFirstFrame: Boolean,
        val renderedFrames: Long
    )

    var streamConfigured: Boolean = false
        private set
    var videoFormat: Int = 0
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var redrawRate: Int = 0
        private set
    var hdrEnabled: Boolean = false
        private set
    var surfaceBound: Boolean = false
        private set
    var codecStarted: Boolean = false
        private set
    var awaitingKeyframe: Boolean = true
        private set
    var consecutiveErrors: Int = 0
        private set
    var receivedFrames: Long = 0L
        private set
    var decodedFrames: Long = 0L
        private set
    var renderedFrames: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set

    fun onConfigureStream(
        videoFormat: Int,
        width: Int,
        height: Int,
        redrawRate: Int,
        hdrEnabled: Boolean
    ): ConfigureAction {
        this.streamConfigured = true
        this.videoFormat = videoFormat
        this.width = width
        this.height = height
        this.redrawRate = redrawRate
        this.hdrEnabled = hdrEnabled
        this.awaitingKeyframe = true
        this.consecutiveErrors = 0
        this.codecStarted = false
        return if (surfaceBound) {
            ConfigureAction.START_CODEC_AND_REQUEST_IDR
        } else {
            ConfigureAction.DEFER_UNTIL_SURFACE
        }
    }

    fun onBindSurface(hadPreviousSurface: Boolean): SurfaceBindAction {
        surfaceBound = true
        if (!streamConfigured) {
            return SurfaceBindAction.WAIT_FOR_STREAM_CONFIG
        }
        if (codecStarted && hadPreviousSurface) {
            return SurfaceBindAction.TRY_SET_OUTPUT_SURFACE
        }
        awaitingKeyframe = true
        consecutiveErrors = 0
        return SurfaceBindAction.START_CODEC_AND_REQUEST_IDR
    }

    fun onSetOutputSurfaceFailed() {
        codecStarted = false
        awaitingKeyframe = true
        consecutiveErrors = 0
    }

    fun onCodecStarted() {
        codecStarted = true
    }

    fun onCodecStopped() {
        codecStarted = false
        awaitingKeyframe = true
    }

    fun onUnbindSurface() {
        surfaceBound = false
        codecStarted = false
        awaitingKeyframe = true
    }

    fun onSubmitFrame(isIdr: Boolean): SubmitDecision {
        receivedFrames += 1L
        if (!surfaceBound || !codecStarted) {
            droppedFrames += 1L
            return SubmitDecision.DROP_AWAITING_SURFACE
        }
        if (awaitingKeyframe && !isIdr) {
            droppedFrames += 1L
            return SubmitDecision.REQUEST_IDR
        }
        if (awaitingKeyframe && isIdr) {
            awaitingKeyframe = false
        }
        return SubmitDecision.DECODE
    }

    fun onFrameRendered(): FrameRenderResult {
        consecutiveErrors = 0
        decodedFrames += 1L
        renderedFrames += 1L
        return FrameRenderResult(
            isFirstFrame = renderedFrames == 1L,
            renderedFrames = renderedFrames
        )
    }

    fun onCodecError(): ErrorRecoveryAction {
        consecutiveErrors += 1
        droppedFrames += 1L
        awaitingKeyframe = true
        return if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            consecutiveErrors = 0
            ErrorRecoveryAction.REBUILD_AND_REQUEST_IDR
        } else {
            ErrorRecoveryAction.REQUEST_IDR
        }
    }

    fun onHdrModeChanged(enabled: Boolean): Boolean {
        hdrEnabled = enabled
        if (streamConfigured && surfaceBound) {
            awaitingKeyframe = true
            consecutiveErrors = 0
            return true
        }
        return false
    }

    fun reset() {
        streamConfigured = false
        videoFormat = 0
        width = 0
        height = 0
        redrawRate = 0
        hdrEnabled = false
        surfaceBound = false
        codecStarted = false
        awaitingKeyframe = true
        consecutiveErrors = 0
        receivedFrames = 0L
        decodedFrames = 0L
        renderedFrames = 0L
        droppedFrames = 0L
    }

    companion object {
        const val MAX_CONSECUTIVE_ERRORS: Int = 3
    }
}

class StreamVideoDecoder(
    private val onRequestIdr: () -> Unit = {},
    private val onFrameRendered: (renderedFrames: Long, isFirstFrame: Boolean) -> Unit = { _, _ -> },
    private val onDecoderConfigured: (decoderName: String) -> Unit = {}
) {
    data class MetricsSnapshot(
        val receivedFrames: Long,
        val decodedFrames: Long,
        val renderedFrames: Long,
        val droppedFrames: Long,
        val decoderName: String
    )

    private val lock = Any()
    private val state = StreamVideoDecoderState()
    private var codec: MediaCodec? = null
    private var activeSurface: Surface? = null
    private var hdrStaticInfo: ByteArray? = null
    private var decoderName: String = ""
    private var released: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()

    fun configureStream(
        videoFormat: Int,
        width: Int,
        height: Int,
        redrawRate: Int,
        hdrEnabled: Boolean,
        hdrMetadata: NativeHdrMetadata? = null
    ) {
        var shouldRequestIdr = false
        var configuredName: String? = null
        synchronized(lock) {
            if (released) return
            hdrStaticInfo = hdrMetadata?.let { encodeHdrStaticInfo(it) }
            val action = state.onConfigureStream(videoFormat, width, height, redrawRate, hdrEnabled)
            releaseCodecLocked()
            if (action == StreamVideoDecoderState.ConfigureAction.START_CODEC_AND_REQUEST_IDR) {
                val surface = activeSurface
                if (surface != null && isSurfaceUsable(surface)) {
                    if (startCodecLocked(surface)) {
                        configuredName = decoderName
                        shouldRequestIdr = true
                    }
                }
            }
        }
        configuredName?.let { onDecoderConfigured(it) }
        if (shouldRequestIdr) {
            onRequestIdr()
        }
    }

    fun bindSurface(surface: Surface) {
        var shouldRequestIdr = false
        var configuredName: String? = null
        synchronized(lock) {
            if (released || !isSurfaceUsable(surface)) return
            if (activeSurface === surface && state.codecStarted && codec != null) return
            val hadPrevious = activeSurface != null
            activeSurface = surface
            when (state.onBindSurface(hadPrevious)) {
                StreamVideoDecoderState.SurfaceBindAction.WAIT_FOR_STREAM_CONFIG -> Unit
                StreamVideoDecoderState.SurfaceBindAction.TRY_SET_OUTPUT_SURFACE -> {
                    val currentCodec = codec
                    val switched = if (currentCodec != null) {
                        runCatching {
                            currentCodec.setOutputSurface(surface)
                            true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (!switched) {
                        state.onSetOutputSurfaceFailed()
                        releaseCodecLocked()
                        if (startCodecLocked(surface)) {
                            configuredName = decoderName
                        }
                        shouldRequestIdr = true
                    }
                }
                StreamVideoDecoderState.SurfaceBindAction.START_CODEC_AND_REQUEST_IDR -> {
                    releaseCodecLocked()
                    if (startCodecLocked(surface)) {
                        configuredName = decoderName
                    }
                    shouldRequestIdr = true
                }
            }
        }
        configuredName?.let { onDecoderConfigured(it) }
        if (shouldRequestIdr) {
            onRequestIdr()
        }
    }

    fun unbindSurface(expectedSurface: Surface? = null) {
        synchronized(lock) {
            if (expectedSurface != null && activeSurface != null && activeSurface !== expectedSurface) {
                return
            }
            activeSurface = null
            state.onUnbindSurface()
            releaseCodecLocked()
        }
    }

    fun onHdrModeChanged(enabled: Boolean, hdrMetadata: NativeHdrMetadata? = null) {
        var shouldRequestIdr = false
        var configuredName: String? = null
        synchronized(lock) {
            if (released) return
            if (hdrMetadata != null) {
                hdrStaticInfo = encodeHdrStaticInfo(hdrMetadata)
            }
            if (state.onHdrModeChanged(enabled)) {
                val surface = activeSurface
                releaseCodecLocked()
                if (surface != null && isSurfaceUsable(surface)) {
                    if (startCodecLocked(surface)) {
                        configuredName = decoderName
                    }
                    shouldRequestIdr = true
                }
            }
        }
        configuredName?.let { onDecoderConfigured(it) }
        if (shouldRequestIdr) {
            onRequestIdr()
        }
    }

    fun submitDecodeUnit(data: ByteArray, frameType: Int, ptsUs: Long): Int {
        val isIdr = frameType == NativeMoonlightClient.FRAME_TYPE_IDR
        val renderedEvents = mutableListOf<StreamVideoDecoderState.FrameRenderResult>()
        var shouldRequestIdr = false
        var configuredName: String? = null
        val result: Int

        synchronized(lock) {
            if (released) return NativeMoonlightClient.DR_OK
            when (state.onSubmitFrame(isIdr)) {
                StreamVideoDecoderState.SubmitDecision.DROP_AWAITING_SURFACE -> {
                    return NativeMoonlightClient.DR_OK
                }
                StreamVideoDecoderState.SubmitDecision.REQUEST_IDR -> {
                    return NativeMoonlightClient.DR_NEED_IDR
                }
                StreamVideoDecoderState.SubmitDecision.DECODE -> Unit
            }

            val currentCodec = codec ?: return NativeMoonlightClient.DR_NEED_IDR
            val submitted = runCatching {
                val inputIndex = currentCodec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
                if (inputIndex < 0) {
                    drainOutputLocked(currentCodec, renderedEvents)
                    val retryIndex = currentCodec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
                    if (retryIndex < 0) {
                        false
                    } else {
                        queueInputBufferLocked(currentCodec, retryIndex, data, ptsUs, isIdr)
                        drainOutputLocked(currentCodec, renderedEvents)
                        true
                    }
                } else {
                    queueInputBufferLocked(currentCodec, inputIndex, data, ptsUs, isIdr)
                    drainOutputLocked(currentCodec, renderedEvents)
                    true
                }
            }.getOrDefault(false)

            if (submitted) {
                result = NativeMoonlightClient.DR_OK
            } else {
                val recovery = state.onCodecError()
                if (recovery == StreamVideoDecoderState.ErrorRecoveryAction.REBUILD_AND_REQUEST_IDR) {
                    releaseCodecLocked()
                    val surface = activeSurface
                    if (surface != null && isSurfaceUsable(surface)) {
                        if (startCodecLocked(surface)) {
                            configuredName = decoderName
                        }
                    }
                    shouldRequestIdr = true
                }
                result = NativeMoonlightClient.DR_NEED_IDR
            }
        }

        configuredName?.let { onDecoderConfigured(it) }
        for (event in renderedEvents) {
            onFrameRendered(event.renderedFrames, event.isFirstFrame)
        }
        if (shouldRequestIdr) {
            onRequestIdr()
        }
        return result
    }

    fun metricsSnapshot(): MetricsSnapshot = synchronized(lock) {
        MetricsSnapshot(
            receivedFrames = state.receivedFrames,
            decodedFrames = state.decodedFrames,
            renderedFrames = state.renderedFrames,
            droppedFrames = state.droppedFrames,
            decoderName = decoderName
        )
    }

    fun release() {
        synchronized(lock) {
            released = true
            activeSurface = null
            hdrStaticInfo = null
            releaseCodecLocked()
            state.reset()
        }
    }

    private fun queueInputBufferLocked(
        currentCodec: MediaCodec,
        inputIndex: Int,
        data: ByteArray,
        ptsUs: Long,
        isIdr: Boolean
    ) {
        val inputBuffer = currentCodec.getInputBuffer(inputIndex) ?: throw IllegalStateException("Null MediaCodec input buffer")
        inputBuffer.clear()
        if (inputBuffer.remaining() < data.size) {
            throw IllegalStateException("Input buffer too small")
        }
        inputBuffer.put(data)
        val flags = if (isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        currentCodec.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
    }

    private fun drainOutputLocked(
        currentCodec: MediaCodec,
        renderedEvents: MutableList<StreamVideoDecoderState.FrameRenderResult>
    ) {
        while (true) {
            val outIndex = currentCodec.dequeueOutputBuffer(bufferInfo, 0L)
            when {
                outIndex >= 0 -> {
                    val render = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size >= 0
                    currentCodec.releaseOutputBuffer(outIndex, render)
                    if (render) {
                        renderedEvents.add(state.onFrameRendered())
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> return
            }
        }
    }

    private fun startCodecLocked(surface: Surface): Boolean {
        val mime = mimeTypeForVideoFormat(state.videoFormat)
        val isHdr = state.hdrEnabled ||
            (state.videoFormat and (NativeMoonlightClient.VIDEO_FORMAT_H265_MAIN10 or NativeMoonlightClient.VIDEO_FORMAT_AV1_MAIN10)) != 0
        val created = runCatching {
            val mc = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, maxOf(state.width, 64), maxOf(state.height, 64))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(state.redrawRate, 60))
            format.setInteger(
                MediaFormat.KEY_COLOR_STANDARD,
                if (isHdr) MediaFormat.COLOR_STANDARD_BT2020 else MediaFormat.COLOR_STANDARD_BT709
            )
            format.setInteger(
                MediaFormat.KEY_COLOR_TRANSFER,
                if (isHdr) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            )
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (isHdr) {
                hdrStaticInfo?.let { info ->
                    format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(info))
                }
            }
            mc.configure(format, surface, null, 0)
            mc.start()
            mc
        }.getOrNull() ?: return false

        codec = created
        decoderName = runCatching { created.name }.getOrDefault(mime)
        state.onCodecStarted()
        return true
    }

    private fun releaseCodecLocked() {
        val existing = codec
        codec = null
        state.onCodecStopped()
        if (existing != null) {
            runCatching { existing.stop() }
            runCatching { existing.release() }
        }
    }

    private fun isSurfaceUsable(surface: Surface): Boolean {
        return runCatching { surface.isValid }.getOrDefault(true)
    }

    companion object {
        private const val INPUT_DEQUEUE_TIMEOUT_US: Long = 10_000L

        fun mimeTypeForVideoFormat(videoFormat: Int): String = when {
            (videoFormat and 0xF000) != 0 -> MediaFormat.MIMETYPE_VIDEO_AV1
            (videoFormat and 0x0F00) != 0 -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }

        fun codecDisplayName(videoFormat: Int): String = when {
            (videoFormat and 0xF000) != 0 -> "AV1"
            (videoFormat and 0x0F00) != 0 -> "HEVC"
            else -> "H.264"
        }

        fun encodeHdrStaticInfo(metadata: NativeHdrMetadata): ByteArray {
            val buf = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(0.toByte())
            buf.putShort(metadata.displayPrimariesX.getOrElse(0) { 0 }.toShort())
            buf.putShort(metadata.displayPrimariesY.getOrElse(0) { 0 }.toShort())
            buf.putShort(metadata.displayPrimariesX.getOrElse(1) { 0 }.toShort())
            buf.putShort(metadata.displayPrimariesY.getOrElse(1) { 0 }.toShort())
            buf.putShort(metadata.displayPrimariesX.getOrElse(2) { 0 }.toShort())
            buf.putShort(metadata.displayPrimariesY.getOrElse(2) { 0 }.toShort())
            buf.putShort(metadata.whitePointX.toShort())
            buf.putShort(metadata.whitePointY.toShort())
            buf.putShort(metadata.maxDisplayLuminance.toShort())
            buf.putShort(metadata.minDisplayLuminance.toShort())
            buf.putShort(metadata.maxContentLightLevel.toShort())
            buf.putShort(metadata.maxFrameAverageLightLevel.toShort())
            return buf.array()
        }
    }
}
