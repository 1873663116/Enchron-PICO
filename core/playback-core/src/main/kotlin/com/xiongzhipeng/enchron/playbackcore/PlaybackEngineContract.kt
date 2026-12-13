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
    ENDED,
    STARVED,
    FLUSHING,
    STOPPED,
    FAILED
}

enum class PlaybackSeekAfterBehavior {
    PRESERVE,
    PAUSE,
    PLAY,
    END
}

enum class SurfaceOwnerKind {
    NONE,
    WINDOW,
    STAGE
}

enum class PlaybackFailureKind {
    NONE,
    VIDEO_DECODER_UNAVAILABLE,
    VIDEO_DECODER_STALLED,
    VIDEO_DECODE_FAILED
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
            val normalized = raw.lowercase().filter { it.isLetterOrDigit() }
            return when {
                normalized == "vr180" ||
                    normalized == "180" ||
                    normalized.contains("halfequirectangular") ||
                    normalized.contains("equirectangular180") -> VR180
                normalized == "360" ||
                    normalized.contains("equirectangular360") ||
                    normalized.contains("equirectangular") -> EQUIRECTANGULAR360
                normalized == "customangle" ||
                    normalized == "custom" ||
                    normalized.contains("customequirectangular") -> CUSTOM_ANGLE
                normalized == "rectilinear" || normalized == "rectangular" -> RECTANGULAR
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
            val normalized = raw.lowercase().filter { it.isLetterOrDigit() }
            return when {
                normalized == "sbs" ||
                    normalized == "lr" ||
                    normalized.contains("sidebyside") ||
                    normalized.contains("leftright") -> SIDE_BY_SIDE
                normalized == "tab" ||
                    normalized == "tb" ||
                    normalized == "ou" ||
                    normalized.contains("topandbottom") ||
                    normalized.contains("topbottom") ||
                    normalized.contains("overunder") -> TOP_AND_BOTTOM
                else -> MONO
            }
        }
    }
}

data class VideoPictureFormat(
    val projectionKind: VideoProjectionKind = VideoProjectionKind.RECTANGULAR,
    val viewPackingKind: VideoViewPackingKind = VideoViewPackingKind.MONO,
    val horizontalFieldOfViewDegrees: Int = DEFAULT_CUSTOM_FOV_DEGREES,
    val isUserOverride: Boolean = false,
    val aspectRatioOverride: Float? = null,
    val dolbyVisionProfile: Int = -1,
    val colorPrimaries: String = "unknown",
    val colorTransfer: String = "unknown",
    val colorMatrix: String = "unknown",
    val colorRange: String = "unknown",
    val dolbyVisionCrossCompatibilityId: Int = 0,
    val dolbyVisionHasEnhancementLayer: Boolean = false
) {
    val isHdr: Boolean
        get() = dolbyVisionProfile > 0 ||
            colorTransfer.equals("smpte2084", ignoreCase = true) ||
            colorTransfer.equals("arib-std-b67", ignoreCase = true) ||
            colorMatrix.equals("ipt-c2", ignoreCase = true)

    fun normalized(): VideoPictureFormat {
        return copy(
            horizontalFieldOfViewDegrees = normalizedHorizontalFovDegrees(
                projectionKind = projectionKind,
                explicitDegrees = horizontalFieldOfViewDegrees
            )
        )
    }

    companion object {
        const val MIN_PANORAMA_FOV_DEGREES: Int = 180
        const val MAX_PANORAMA_FOV_DEGREES: Int = 360
        const val PANORAMA_FOV_STEP_DEGREES: Int = 10
        const val DEFAULT_CUSTOM_FOV_DEGREES: Int = 200

        fun normalizedCustomFovDegrees(degrees: Int): Int {
            val clamped = degrees.coerceIn(MIN_PANORAMA_FOV_DEGREES, MAX_PANORAMA_FOV_DEGREES)
            val offset = clamped - MIN_PANORAMA_FOV_DEGREES
            val steps = kotlin.math.round(offset.toDouble() / PANORAMA_FOV_STEP_DEGREES.toDouble()).toInt()
            return MIN_PANORAMA_FOV_DEGREES + steps * PANORAMA_FOV_STEP_DEGREES
        }

        fun normalizedHorizontalFovDegrees(
            projectionKind: VideoProjectionKind,
            explicitDegrees: Int?
        ): Int {
            return when (projectionKind) {
                VideoProjectionKind.RECTANGULAR -> DEFAULT_CUSTOM_FOV_DEGREES
                VideoProjectionKind.VR180 -> 180
                VideoProjectionKind.EQUIRECTANGULAR360 -> 360
                VideoProjectionKind.CUSTOM_ANGLE -> normalizedCustomFovDegrees(
                    explicitDegrees ?: DEFAULT_CUSTOM_FOV_DEGREES
                )
            }
        }

        fun resolveFromProbe(
            probeProjection: String?,
            probeViewPacking: String?,
            dolbyVisionProfile: Int = -1,
            colorPrimaries: String = "unknown",
            colorTransfer: String = "unknown",
            colorMatrix: String = "unknown",
            colorRange: String = "unknown",
            dolbyVisionCrossCompatibilityId: Int = 0,
            dolbyVisionHasEnhancementLayer: Boolean = false
        ): VideoPictureFormat {
            val projection = VideoProjectionKind.fromProbe(probeProjection ?: "rectangular")
            val packing = VideoViewPackingKind.fromProbe(probeViewPacking ?: "mono")
            return VideoPictureFormat(
                projectionKind = projection,
                viewPackingKind = packing,
                horizontalFieldOfViewDegrees = normalizedHorizontalFovDegrees(projection, null),
                isUserOverride = false,
                dolbyVisionProfile = dolbyVisionProfile,
                colorPrimaries = colorPrimaries,
                colorTransfer = colorTransfer,
                colorMatrix = colorMatrix,
                colorRange = colorRange,
                dolbyVisionCrossCompatibilityId = dolbyVisionCrossCompatibilityId,
                dolbyVisionHasEnhancementLayer = dolbyVisionHasEnhancementLayer
            )
        }
    }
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
    val pixelAspectRatioNum: Int = 1,
    val pixelAspectRatioDen: Int = 1,
    val fps: Double = 0.0,
    val videoCodec: String = "unknown",
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val audioTracks: List<PlaybackTrackDescriptor> = emptyList(),
    val subtitleTracks: List<PlaybackTrackDescriptor> = emptyList(),
    val fontAttachmentCount: Int = 0,
    val bluRayPlaylistId: Int? = null
) {
    val naturalAspectRatio: Float
        get() {
            if (width <= 0 || height <= 0) return 16f / 9f
            val sar = if (pixelAspectRatioNum > 0 && pixelAspectRatioDen > 0) {
                pixelAspectRatioNum.toFloat() / pixelAspectRatioDen.toFloat()
            } else {
                1f
            }
            return (width.toFloat() * sar) / height.toFloat()
        }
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
    val dynamicRangeMode: String = "",
    val readVideoPackets: Long = 0L,
    val queuedVideoPackets: Long = 0L,
    val lastVideoPacketStatus: String = "",
    val lastCodecOutputCode: Int = 0,
    val surfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE,
    val surfaceSwitchFallbackCount: Int = 0,
    val metadata: PlaybackMediaMetadata = PlaybackMediaMetadata(),
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val failureKind: PlaybackFailureKind = PlaybackFailureKind.NONE,
    val lastError: String? = null,
    val endReason: PlaybackEndReason? = null,
    val isOpening: Boolean = false,
    val isSeekInProgress: Boolean = false,
    val isStarved: Boolean = false,
    val sourceReadBytesPerSecond: Long? = null,
    val sourceReadPendingSeconds: Double = 0.0
)
