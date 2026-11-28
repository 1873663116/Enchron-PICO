package com.xiongzhipeng.enchron.playbackcore

enum class SubtitleTrackOutcome {
    NOT_SELECTED,
    SELECTED,
    PRODUCING,
    PRODUCED_NOTHING,
    UNSUPPORTED,
    RETIRED
}

enum class PlaybackPipelineStatus {
    IDLE,
    PREPARING,
    RUNNING,
    PAUSED,
    STARVED,
    FLUSHING,
    STOPPED,
    FAILED
}

enum class SurfaceOwnerKind {
    NONE,
    WINDOW,
    STAGE
}

enum class VideoProjectionKind {
    RECTANGULAR,
    VR180,
    EQUIRECTANGULAR360,
    CUSTOM_ANGLE;

    val isPanoramic: Boolean
        get() = this != RECTANGULAR

    companion object {
        fun fromProbe(raw: String): VideoProjectionKind {
            return when (raw.lowercase()) {
                "vr180" -> VR180
                "equirectangular360", "360" -> EQUIRECTANGULAR360
                "custom_angle", "custom" -> CUSTOM_ANGLE
                else -> RECTANGULAR
            }
        }
    }
}

enum class VideoViewPackingKind {
    MONO,
    SIDE_BY_SIDE,
    TOP_AND_BOTTOM;

    companion object {
        fun fromProbe(raw: String): VideoViewPackingKind {
            return when (raw.lowercase()) {
                "side_by_side", "sbs" -> SIDE_BY_SIDE
                "top_and_bottom", "tab", "ou" -> TOP_AND_BOTTOM
                else -> MONO
            }
        }
    }
}

data class VideoPictureFormat(
    val projectionKind: VideoProjectionKind = VideoProjectionKind.RECTANGULAR,
    val viewPackingKind: VideoViewPackingKind = VideoViewPackingKind.MONO,
    val horizontalFieldOfViewDegrees: Int = 200,
    val isUserOverride: Boolean = false,
    val aspectRatioOverride: Float? = null,
    val dolbyVisionProfile: Int = -1,
    val colorPrimaries: String = "unknown",
    val colorTransfer: String = "unknown",
    val colorMatrix: String = "unknown",
    val colorRange: String = "unknown"
) {
    val isHdr: Boolean
        get() = dolbyVisionProfile >= 0 ||
            colorTransfer.equals("smpte2084", ignoreCase = true) ||
            colorTransfer.equals("arib-std-b67", ignoreCase = true)
}

enum class PlaybackTrackKind {
    VIDEO,
    AUDIO,
    SUBTITLE
}

data class PlaybackTrackDescriptor(
    val streamIndex: Int,
    val kind: PlaybackTrackKind,
    val codecName: String,
    val language: String,
    val title: String,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isBitmap: Boolean = false,
    val isExternal: Boolean = false,
    val externalId: String? = null
)

data class PlaybackMediaMetadata(
    val sourceIdentifier: String = "",
    val containerFormat: String = "unknown",
    val durationUs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val videoCodec: String = "unknown",
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val audioTracks: List<PlaybackTrackDescriptor> = emptyList(),
    val subtitleTracks: List<PlaybackTrackDescriptor> = emptyList(),
    val fontAttachmentCount: Int = 0,
    val bluRayPlaylistId: Int? = null
) {
    val naturalAspectRatio: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 16f / 9f
}

data class SubtitleOverlayFrame(
    val rgbaBytes: ByteArray,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val contentX: Int,
    val contentY: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    val changeId: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleOverlayFrame) return false
        return changeId == other.changeId &&
            canvasWidth == other.canvasWidth &&
            canvasHeight == other.canvasHeight &&
            contentX == other.contentX &&
            contentY == other.contentY &&
            contentWidth == other.contentWidth &&
            contentHeight == other.contentHeight
    }

    override fun hashCode(): Int {
        var result = changeId.hashCode()
        result = 31 * result + canvasWidth
        result = 31 * result + canvasHeight
        return result
    }
}

data class PlaybackPipelineSnapshot(
    val epoch: Long = 0L,
    val status: PlaybackPipelineStatus = PlaybackPipelineStatus.IDLE,
    val positionUs: Long = 0L,
    val durationUs: Long = 0L,
    val audioClockUs: Long = 0L,
    val displayedPtsUs: Long = 0L,
    val playbackRate: Float = 1.0f,
    val isMuted: Boolean = false,
    val volume: Float = 1.0f,
    val selectedAudioStreamIndex: Int = -1,
    val selectedSubtitleStreamIndex: Int = -1,
    val subtitleOutcome: SubtitleTrackOutcome = SubtitleTrackOutcome.NOT_SELECTED,
    val activeSubtitleChangeId: Long = 0L,
    val decodedVideoFrames: Long = 0L,
    val droppedVideoFrames: Long = 0L,
    val deliveryLagMs: Long = 0L,
    val activeVideoCodec: String = "",
    val readVideoPackets: Long = 0L,
    val queuedVideoPackets: Long = 0L,
    val lastVideoPacketStatus: String = "",
    val lastCodecOutputCode: Int = 0,
    val surfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE,
    val surfaceSwitchFallbackCount: Int = 0,
    val metadata: PlaybackMediaMetadata = PlaybackMediaMetadata(),
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val lastError: String? = null
)
