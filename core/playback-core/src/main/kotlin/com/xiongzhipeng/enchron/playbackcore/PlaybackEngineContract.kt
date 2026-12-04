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
                "vr180", "half-equirectangular", "half_equirectangular", "equirectangular_180", "180" -> VR180
                "equirectangular360", "equirectangular", "equirectangular_360", "360" -> EQUIRECTANGULAR360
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
                "side_by_side", "sbs", "lr" -> SIDE_BY_SIDE
                "top_and_bottom", "tab", "tb", "ou" -> TOP_AND_BOTTOM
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

    companion object {
        private val TOKEN_REGEX = Regex("[a-z0-9]+")
        private val VR180_DIRECT_TOKENS = setOf("vr180", "180vr", "mkx200", "fisheye180", "180x180")
        private val VR180_COMPANION_TOKENS = setOf("3d", "vr", "sbs", "hsbs", "lr", "rl", "tb", "tab", "htab", "ou", "hou", "stereo", "pano", "mono")
        private val PANO360_DIRECT_TOKENS = setOf("360", "vr360", "360vr", "pano360", "360pano", "insta360", "equirectangular360")
        private val SBS_TOKENS = setOf("sbs", "hsbs", "lr", "rl")
        private val TAB_TOKENS = setOf("tb", "tab", "htab", "ou", "hou", "bt")

        fun resolveFromProbeAndSource(
            probeProjection: String?,
            probeViewPacking: String?,
            sourceIdentifier: String,
            width: Int,
            height: Int,
            dolbyVisionProfile: Int = -1,
            colorPrimaries: String = "unknown",
            colorTransfer: String = "unknown",
            colorMatrix: String = "unknown",
            colorRange: String = "unknown"
        ): VideoPictureFormat {
            var projection = VideoProjectionKind.fromProbe(probeProjection ?: "rectangular")
            var packing = VideoViewPackingKind.fromProbe(probeViewPacking ?: "mono")
            val baseName = sourceIdentifier
                .substringBefore('#')
                .substringBefore('?')
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .substringBeforeLast('.')
                .lowercase()
            val tokens = TOKEN_REGEX.findAll(baseName).map { it.value }.toSet()

            if (projection == VideoProjectionKind.RECTANGULAR && tokens.isNotEmpty()) {
                val isVr180 = tokens.any { it in VR180_DIRECT_TOKENS } ||
                    ("180" in tokens && (tokens.any { it in VR180_COMPANION_TOKENS } || (width > 0 && height > 0 && width == height * 2)))
                val isPano360 = tokens.any { it in PANO360_DIRECT_TOKENS }
                projection = when {
                    isVr180 -> VideoProjectionKind.VR180
                    isPano360 -> VideoProjectionKind.EQUIRECTANGULAR360
                    else -> VideoProjectionKind.RECTANGULAR
                }
            }

            if (packing == VideoViewPackingKind.MONO && tokens.isNotEmpty()) {
                packing = when {
                    tokens.any { it in TAB_TOKENS } || baseName.contains("top_and_bottom") || baseName.contains("top-and-bottom") ->
                        VideoViewPackingKind.TOP_AND_BOTTOM
                    tokens.any { it in SBS_TOKENS } || baseName.contains("side_by_side") || baseName.contains("side-by-side") ->
                        VideoViewPackingKind.SIDE_BY_SIDE
                    projection == VideoProjectionKind.VR180 && "3d" in tokens && (width <= 0 || height <= 0 || width >= height) ->
                        VideoViewPackingKind.SIDE_BY_SIDE
                    else -> VideoViewPackingKind.MONO
                }
            }

            val defaultFov = when (projection) {
                VideoProjectionKind.VR180 -> 180
                VideoProjectionKind.EQUIRECTANGULAR360 -> 360
                else -> 200
            }

            return VideoPictureFormat(
                projectionKind = projection,
                viewPackingKind = packing,
                horizontalFieldOfViewDegrees = defaultFov,
                dolbyVisionProfile = dolbyVisionProfile,
                colorPrimaries = colorPrimaries,
                colorTransfer = colorTransfer,
                colorMatrix = colorMatrix,
                colorRange = colorRange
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
