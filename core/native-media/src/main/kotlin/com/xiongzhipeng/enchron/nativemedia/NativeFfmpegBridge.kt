package com.xiongzhipeng.enchron.nativemedia

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer

@Serializable
data class NativeStreamInfo(
    val index: Int,
    val id: Int = 0,
    val category: String = "OTHER",
    val codecId: Int = 0,
    val codecName: String = "unknown",
    val codecTag: String = "",
    val disposition: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val sarNum: Int = 1,
    val sarDen: Int = 1,
    val fps: Double = 0.0,
    val reorderDepth: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val bitsPerSample: Int = 0,
    val extradataSize: Int = 0,
    val language: String = "",
    val title: String = "",
    val filename: String = "",
    val mimetype: String = "",
    val colorPrimaries: String = "unknown",
    val colorTransfer: String = "unknown",
    val colorMatrix: String = "unknown",
    val colorRange: String = "unknown",
    val projectionKind: String = "rectangular",
    val viewPackingKind: String = "mono"
) {
    val streamCategory: PBFFmpegMediaStreamCategory
        get() = PBFFmpegMediaStreamCategory.fromWireName(category)

    val isDefault: Boolean
        get() = (disposition and 1) != 0

    val isForced: Boolean
        get() = (disposition and 64) != 0

    val isFontAttachment: Boolean
        get() {
            if (category != "ATTACHMENT") return false
            val lowerFile = filename.lowercase()
            val lowerMime = mimetype.lowercase()
            return lowerFile.endsWith(".ttf") ||
                lowerFile.endsWith(".otf") ||
                lowerFile.endsWith(".ttc") ||
                lowerMime.contains("font") ||
                lowerMime.contains("truetype") ||
                lowerMime.contains("opentype")
        }

    val isBitmapSubtitle: Boolean
        get() = codecName == "hdmv_pgs_subtitle" ||
            codecName == "dvd_subtitle" ||
            codecName == "dvb_subtitle" ||
            codecName == "xsub"
}

@Serializable
data class NativeMediaProbe(
    val containerFormat: String = "unknown",
    val durationUs: Long = 0L,
    val startTimeUs: Long = 0L,
    val dolbyVisionProfile: Int = -1,
    val dolbyVisionLevel: Int = 0,
    val dolbyVisionCrossCompatibilityId: Int = 0,
    val dolbyVisionHasEnhancementLayer: Boolean = false,
    val dolbyVisionRpuPresent: Boolean = false,
    val dolbyVisionBlPresent: Boolean = true,
    val defaultVideoStreamIndex: Int = -1,
    val streams: List<NativeStreamInfo> = emptyList()
) {
    val videoStreams: List<NativeStreamInfo>
        get() = streams.filter { it.category == "VIDEO" }

    val audioStreams: List<NativeStreamInfo>
        get() = streams.filter { it.category == "AUDIO" }

    val subtitleStreams: List<NativeStreamInfo>
        get() = streams.filter { it.category == "SUBTITLE" }

    val fontAttachments: List<NativeStreamInfo>
        get() = streams.filter { it.isFontAttachment }
}

enum class NativePacketStatus {
    SAMPLE,
    EOF,
    EMPTY,
    BUFFER_TOO_SMALL,
    ERROR
}

data class NativeVideoPacketMeta(
    val status: NativePacketStatus,
    val size: Int,
    val ptsUs: Long,
    val dtsUs: Long,
    val durationUs: Long,
    val isKeyframe: Boolean,
    val epoch: Long
)

data class NativeAudioFrameMeta(
    val status: NativePacketStatus,
    val byteCount: Int,
    val ptsUs: Long,
    val sampleRate: Int,
    val channels: Int,
    val epoch: Long
)

data class NativeSubtitlePacketMeta(
    val status: NativePacketStatus,
    val size: Int,
    val ptsUs: Long,
    val durationUs: Long,
    val streamIndex: Int,
    val epoch: Long
)

data class NativeAudioOutputInfo(
    val sampleRate: Int,
    val channels: Int,
    val streamIndex: Int
)

object NativeFfmpegJsonParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseProbe(raw: String): NativeMediaProbe {
        if (raw.isBlank() || raw == "{}") return NativeMediaProbe()
        return json.decodeFromString(NativeMediaProbe.serializer(), raw)
    }
}

class NativeFfmpegSession private constructor(
    private var handle: Long
) : AutoCloseable {

    val isOpen: Boolean
        get() = handle != 0L

    fun probe(): NativeMediaProbe {
        check(handle != 0L)
        return NativeFfmpegJsonParser.parseProbe(NativeFfmpegBridge.nativeProbeJson(handle))
    }

    fun copyStreamExtradata(streamIndex: Int): ByteArray? {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeCopyStreamExtradata(handle, streamIndex)
    }

    fun selectVideoStream(streamIndex: Int): Boolean {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeSelectVideoStream(handle, streamIndex)
    }

    fun setHevcStripMode(stripRpuEl: Boolean, stripNonBaseLayers: Boolean) {
        check(handle != 0L)
        NativeFfmpegBridge.nativeSetHevcStripMode(handle, stripRpuEl, stripNonBaseLayers)
    }

    fun getVideoAnnexBCsd(): ByteArray? {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeGetVideoAnnexBCsd(handle)
    }

    fun selectAudioStream(streamIndex: Int, maxChannels: Int = 8, minPtsUs: Long = -1L): Long {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeSelectAudioStream(handle, streamIndex, maxChannels, minPtsUs)
    }

    fun audioOutputInfo(): NativeAudioOutputInfo {
        check(handle != 0L)
        val arr = NativeFfmpegBridge.nativeAudioOutputInfo(handle)
        return NativeAudioOutputInfo(
            sampleRate = arr.getOrElse(0) { 0 },
            channels = arr.getOrElse(1) { 0 },
            streamIndex = arr.getOrElse(2) { -1 }
        )
    }

    fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long = -1L): Long {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeTakeOverSubtitleStream(handle, streamIndex, minPtsUs)
    }

    fun releaseStream(streamIndex: Int, token: Long) {
        if (handle != 0L && token != 0L) {
            NativeFfmpegBridge.nativeReleaseStream(handle, streamIndex, token)
        }
    }

    fun seek(targetUs: Long, newEpoch: Long): Boolean {
        check(handle != 0L)
        return NativeFfmpegBridge.nativeSeek(handle, targetUs, newEpoch)
    }

    fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta {
        check(handle != 0L)
        val meta = LongArray(7)
        val rc = NativeFfmpegBridge.nativeReadVideoPacket(handle, directBuffer, meta)
        val status = when (rc) {
            PBFFmpegReadResult.PBFFmpegReadResultSample.rawValue -> NativePacketStatus.SAMPLE
            PBFFmpegReadResult.PBFFmpegReadResultEnd.rawValue -> NativePacketStatus.EOF
            -2 -> NativePacketStatus.BUFFER_TOO_SMALL
            else -> NativePacketStatus.ERROR
        }
        return NativeVideoPacketMeta(
            status = status,
            size = meta[0].toInt(),
            ptsUs = meta[1],
            dtsUs = meta[2],
            durationUs = meta[3],
            isKeyframe = meta[4] != 0L,
            epoch = meta[5]
        )
    }

    fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta {
        check(handle != 0L)
        val meta = LongArray(6)
        val rc = NativeFfmpegBridge.nativeDecodeAudioFrame(handle, directBuffer, meta)
        val status = when (rc) {
            PBFFmpegReadResult.PBFFmpegReadResultSample.rawValue -> NativePacketStatus.SAMPLE
            PBFFmpegReadResult.PBFFmpegReadResultEnd.rawValue -> NativePacketStatus.EOF
            else -> NativePacketStatus.ERROR
        }
        return NativeAudioFrameMeta(
            status = status,
            byteCount = meta[0].toInt(),
            ptsUs = meta[1],
            sampleRate = meta[2].toInt(),
            channels = meta[3].toInt(),
            epoch = meta[4]
        )
    }

    fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta {
        check(handle != 0L)
        val meta = LongArray(6)
        val rc = NativeFfmpegBridge.nativePollSubtitlePacket(handle, directBuffer, meta)
        val status = when (rc) {
            PBFFmpegReadResult.PBFFmpegReadResultSample.rawValue -> NativePacketStatus.SAMPLE
            PBFFmpegReadResult.PBFFmpegReadResultEnd.rawValue -> NativePacketStatus.EOF
            PBFFmpegReadResult.PBFFmpegReadResultCancelled.rawValue -> NativePacketStatus.EMPTY
            -2 -> NativePacketStatus.BUFFER_TOO_SMALL
            else -> NativePacketStatus.ERROR
        }
        return NativeSubtitlePacketMeta(
            status = status,
            size = meta[0].toInt(),
            ptsUs = meta[1],
            durationUs = meta[2],
            streamIndex = meta[3].toInt(),
            epoch = meta[4]
        )
    }

    fun interrupt() {
        val h = handle
        if (h != 0L) {
            NativeFfmpegBridge.nativeInterrupt(h)
        }
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeFfmpegBridge.nativeClose(h)
        }
    }

    companion object {
        fun openPath(path: String): NativeFfmpegSession? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeFfmpegBridge.nativeOpenPath(path)
            return if (h != 0L) NativeFfmpegSession(h) else null
        }

        fun openBluRayPath(path: String, playlistId: Int): NativeFfmpegSession? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeFfmpegBridge.nativeOpenBluRayPath(path, playlistId)
            return if (h != 0L) NativeFfmpegSession(h) else null
        }

        fun openFd(fd: Int, declaredLength: Long = -1L): NativeFfmpegSession? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeFfmpegBridge.nativeOpenFd(fd, declaredLength)
            return if (h != 0L) NativeFfmpegSession(h) else null
        }

        fun openByteSource(callback: NativeByteSourceCallback, declaredLength: Long = -1L): NativeFfmpegSession? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeFfmpegBridge.nativeOpenByteSource(callback, declaredLength)
            return if (h != 0L) NativeFfmpegSession(h) else null
        }
    }
}

object NativeFfmpegBridge {
    @Volatile
    private var vulkanP010ImportCached: Boolean? = null

    fun supportsVulkanP010Import(): Boolean {
        vulkanP010ImportCached?.let { return it }
        if (!NativeMediaRuntime.isLoaded()) {
            return true
        }
        val supported = try {
            nativeSupportsVulkanP010Import()
        } catch (_: UnsatisfiedLinkError) {
            true
        }
        vulkanP010ImportCached = supported
        return supported
    }

    external fun nativeOpenPath(path: String): Long
    external fun nativeOpenBluRayPath(path: String, playlistId: Int): Long
    external fun nativeOpenFd(fd: Int, declaredLength: Long): Long
    external fun nativeOpenByteSource(callback: NativeByteSourceCallback, declaredLength: Long): Long
    external fun nativeInterrupt(handle: Long)
    external fun nativeClose(handle: Long)
    external fun nativeProbeJson(handle: Long): String
    external fun nativeCopyStreamExtradata(handle: Long, streamIndex: Int): ByteArray?
    external fun nativeSelectVideoStream(handle: Long, streamIndex: Int): Boolean
    external fun nativeSetHevcStripMode(handle: Long, stripRpuEl: Boolean, stripNonBaseLayers: Boolean)
    external fun nativeGetVideoAnnexBCsd(handle: Long): ByteArray?
    external fun nativeSelectAudioStream(handle: Long, streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long
    external fun nativeTakeOverSubtitleStream(handle: Long, streamIndex: Int, minPtsUs: Long): Long
    external fun nativeReleaseStream(handle: Long, streamIndex: Int, token: Long)
    external fun nativeSeek(handle: Long, targetUs: Long, newEpoch: Long): Boolean
    external fun nativeReadVideoPacket(handle: Long, directBuffer: ByteBuffer, metaOut: LongArray): Int
    external fun nativeDecodeAudioFrame(handle: Long, directBuffer: ByteBuffer, metaOut: LongArray): Int
    external fun nativePollSubtitlePacket(handle: Long, directBuffer: ByteBuffer, metaOut: LongArray): Int
    external fun nativeAudioOutputInfo(handle: Long): IntArray
    external fun nativeSupportsVulkanP010Import(): Boolean
}
