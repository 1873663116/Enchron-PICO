package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class DolbyVisionProfileClass {
    NONE,
    PROFILE_5,
    PROFILE_7,
    PROFILE_8_1,
    PROFILE_8_2,
    PROFILE_8_4,
    PROFILE_10_0,
    PROFILE_10_1,
    PROFILE_10_4,
    PROFILE_20,
    OTHER
}

@Serializable
data class DolbyVisionClassification(
    val profile: Int,
    val crossCompatibilityId: Int,
    val hasEnhancementLayer: Boolean,
    val hasMultiview: Boolean,
    val profileClass: DolbyVisionProfileClass,
    val supportsHdrFallback: Boolean,
    val requiresBaseLayerSplit: Boolean,
    val fallbackPrimaries: String?,
    val fallbackTransfer: String?,
    val fallbackMatrix: String?,
    val fallbackFullRange: Boolean?
)

object DolbyVisionProfileClassifier {
    fun extractCrossCompatibilityId(configAtom: ByteArray?): Int? {
        if (configAtom == null || configAtom.size <= 4) return null
        return (configAtom[4].toInt() ushr 4) and 0x0F
    }

    fun classify(
        profile: Int,
        crossCompatibilityId: Int = 0,
        hasEnhancementLayer: Boolean = false,
        hasMultiview: Boolean = false
    ): DolbyVisionClassification {
        if (profile <= 0) {
            return DolbyVisionClassification(
                profile = 0,
                crossCompatibilityId = 0,
                hasEnhancementLayer = false,
                hasMultiview = hasMultiview,
                profileClass = DolbyVisionProfileClass.NONE,
                supportsHdrFallback = false,
                requiresBaseLayerSplit = false,
                fallbackPrimaries = null,
                fallbackTransfer = null,
                fallbackMatrix = null,
                fallbackFullRange = null
            )
        }
        val profileClass = when (profile) {
            5 -> DolbyVisionProfileClass.PROFILE_5
            7 -> DolbyVisionProfileClass.PROFILE_7
            8 -> when (crossCompatibilityId) {
                1 -> DolbyVisionProfileClass.PROFILE_8_1
                2 -> DolbyVisionProfileClass.PROFILE_8_2
                4 -> DolbyVisionProfileClass.PROFILE_8_4
                else -> DolbyVisionProfileClass.OTHER
            }
            10 -> when (crossCompatibilityId) {
                0 -> DolbyVisionProfileClass.PROFILE_10_0
                1 -> DolbyVisionProfileClass.PROFILE_10_1
                4 -> DolbyVisionProfileClass.PROFILE_10_4
                else -> DolbyVisionProfileClass.OTHER
            }
            20 -> DolbyVisionProfileClass.PROFILE_20
            else -> DolbyVisionProfileClass.OTHER
        }
        val supportsFallback = crossCompatibilityId != 0
        val (primaries, transfer, matrix, fullRange) = when (crossCompatibilityId) {
            1, 6 -> Quad("ITU_R_2020", "SMPTE_ST_2084_PQ", "ITU_R_2020", false)
            2 -> Quad("ITU_R_709_2", "ITU_R_709_2", "ITU_R_709_2", false)
            4 -> Quad("ITU_R_2020", "ITU_R_2100_HLG", "ITU_R_2020", false)
            else -> Quad(null, null, null, null)
        }
        val requiresSplit = profile == 7 && hasEnhancementLayer
        return DolbyVisionClassification(
            profile = profile,
            crossCompatibilityId = crossCompatibilityId,
            hasEnhancementLayer = hasEnhancementLayer,
            hasMultiview = hasMultiview || profile == 20,
            profileClass = profileClass,
            supportsHdrFallback = supportsFallback,
            requiresBaseLayerSplit = requiresSplit,
            fallbackPrimaries = primaries,
            fallbackTransfer = transfer,
            fallbackMatrix = matrix,
            fallbackFullRange = fullRange
        )
    }

    private data class Quad(
        val primaries: String?,
        val transfer: String?,
        val matrix: String?,
        val fullRange: Boolean?
    )
}

@Serializable
enum class VideoStereoLayout(val wireValue: String) {
    @SerialName("mono")
    MONO("mono"),

    @SerialName("sideBySide")
    SIDE_BY_SIDE("sideBySide"),

    @SerialName("overUnder")
    OVER_UNDER("overUnder")
}

sealed class VideoProjectionOverride {
    data object Rectilinear : VideoProjectionOverride()
    data object Equirectangular : VideoProjectionOverride()
    data object HalfEquirectangular : VideoProjectionOverride()
    data class CustomEquirectangular(val horizontalFieldOfViewDegrees: Int) : VideoProjectionOverride()

    val diagnosticLabel: String
        get() = when (this) {
            Rectilinear -> "rectilinear"
            Equirectangular -> "equirectangular"
            HalfEquirectangular -> "halfEquirectangular"
            is CustomEquirectangular -> "customEquirectangular-$horizontalFieldOfViewDegrees"
        }

    val wireProjectionKind: String
        get() = when (this) {
            Rectilinear -> "Rectilinear"
            Equirectangular -> "Equirectangular"
            HalfEquirectangular -> "HalfEquirectangular"
            is CustomEquirectangular -> "Equirectangular"
        }

    val horizontalFieldOfViewMilliDegrees: Int?
        get() = when (this) {
            Rectilinear -> null
            Equirectangular -> 360_000
            HalfEquirectangular -> 180_000
            is CustomEquirectangular -> horizontalFieldOfViewDegrees.coerceIn(180, 360) * 1_000
        }
}

@Serializable
enum class VideoDynamicRangeOverride(val wireValue: String) {
    @SerialName("dolbyVisionFallback")
    DOLBY_VISION_FALLBACK("dolbyVisionFallback")
}

sealed class VideoSampleFormatOverrideError(message: String) : Exception(message) {
    data object MissingFormatDescription : VideoSampleFormatOverrideError("Missing format description")
    data object NonVideoFormat : VideoSampleFormatOverrideError("Non-video format")
    data object MissingCompressedData : VideoSampleFormatOverrideError("Missing compressed data")
    data object DataNotReady : VideoSampleFormatOverrideError("Sample data is not ready")
    data class DolbyVisionFallbackUnavailable(val compatibilityId: Int?) :
        VideoSampleFormatOverrideError("Dolby Vision fallback unavailable for compatibilityId=$compatibilityId")
    data class FormatDescriptionCreationFailed(val status: Int) :
        VideoSampleFormatOverrideError("Format description creation failed: $status")
}

data class VideoFormatDescriptor(
    val mediaType: String = "vide",
    val codecSubtype: String = "avc1",
    val width: Int = 640,
    val height: Int = 360,
    val pixelAspectRatioHorizontal: Int = 1,
    val pixelAspectRatioVertical: Int = 1,
    val colorPrimaries: String? = null,
    val transferFunction: String? = null,
    val yCbCrMatrix: String? = null,
    val fullRangeVideo: Boolean? = null,
    val projectionKind: String? = null,
    val horizontalFieldOfViewMilliDegrees: Int? = null,
    val viewPackingKind: String? = null,
    val hasLeftStereoEyeView: Boolean? = null,
    val hasRightStereoEyeView: Boolean? = null,
    val extensionAtoms: Map<String, ByteArray> = emptyMap(),
    val extraExtensions: Map<String, String> = emptyMap()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoFormatDescriptor) return false
        if (mediaType != other.mediaType ||
            codecSubtype != other.codecSubtype ||
            width != other.width ||
            height != other.height ||
            pixelAspectRatioHorizontal != other.pixelAspectRatioHorizontal ||
            pixelAspectRatioVertical != other.pixelAspectRatioVertical ||
            colorPrimaries != other.colorPrimaries ||
            transferFunction != other.transferFunction ||
            yCbCrMatrix != other.yCbCrMatrix ||
            fullRangeVideo != other.fullRangeVideo ||
            projectionKind != other.projectionKind ||
            horizontalFieldOfViewMilliDegrees != other.horizontalFieldOfViewMilliDegrees ||
            viewPackingKind != other.viewPackingKind ||
            hasLeftStereoEyeView != other.hasLeftStereoEyeView ||
            hasRightStereoEyeView != other.hasRightStereoEyeView ||
            extraExtensions != other.extraExtensions ||
            extensionAtoms.keys != other.extensionAtoms.keys
        ) {
            return false
        }
        return extensionAtoms.all { (k, v) -> other.extensionAtoms[k]?.contentEquals(v) == true }
    }

    override fun hashCode(): Int {
        var result = mediaType.hashCode()
        result = 31 * result + codecSubtype.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + (projectionKind?.hashCode() ?: 0)
        result = 31 * result + (viewPackingKind?.hashCode() ?: 0)
        result = 31 * result + extensionAtoms.keys.hashCode()
        return result
    }
}

data class CompressedVideoSamplePacket(
    val format: VideoFormatDescriptor?,
    val payload: ByteArray?,
    val dataReady: Boolean = true,
    val sampleCount: Int = 1,
    val presentationTimeSeconds: Double = 0.0,
    val decodeTimeSeconds: Double? = null,
    val durationSeconds: Double = 1.0 / 30.0,
    val sampleSizes: List<Int> = emptyList(),
    val perSampleAttachments: List<Map<String, String>> = emptyList(),
    val propagatingAttachments: Map<String, String> = emptyMap(),
    val nonPropagatingAttachments: Map<String, String> = emptyMap(),
    val isPixelBuffer: Boolean = false,
    val taggedPresentation: Boolean = false
)

class VideoSampleFormatRewriter {
    private data class CacheKey(
        val source: VideoFormatDescriptor,
        val stereoLayout: VideoStereoLayout?,
        val projection: VideoProjectionOverride?,
        val dynamicRange: VideoDynamicRangeOverride?
    )

    private val lock = Any()
    private val cache = HashMap<CacheKey, VideoFormatDescriptor>()

    fun rewrite(
        sample: CompressedVideoSamplePacket,
        layout: VideoStereoLayout
    ): CompressedVideoSamplePacket {
        return rewrite(sample, stereoLayout = layout, projection = null, dynamicRange = null)
    }

    fun rewrite(
        sample: CompressedVideoSamplePacket,
        stereoLayout: VideoStereoLayout?,
        projection: VideoProjectionOverride?,
        dynamicRange: VideoDynamicRangeOverride? = null
    ): CompressedVideoSamplePacket {
        val sourceFormat = sample.format ?: throw VideoSampleFormatOverrideError.MissingFormatDescription
        if (sourceFormat.mediaType != "vide") throw VideoSampleFormatOverrideError.NonVideoFormat
        if (sample.payload == null) throw VideoSampleFormatOverrideError.MissingCompressedData
        if (!sample.dataReady) throw VideoSampleFormatOverrideError.DataNotReady
        val targetFormat = rewriteFormat(sourceFormat, stereoLayout, projection, dynamicRange)
        return sample.copy(format = targetFormat)
    }

    fun taggedPresentationSample(
        sample: CompressedVideoSamplePacket,
        stereoLayout: VideoStereoLayout?,
        projection: VideoProjectionOverride?
    ): CompressedVideoSamplePacket {
        if (!sample.isPixelBuffer) return sample
        val usesPackedStereo = stereoLayout == VideoStereoLayout.SIDE_BY_SIDE ||
            stereoLayout == VideoStereoLayout.OVER_UNDER
        if (!usesPackedStereo) return sample
        return sample.copy(taggedPresentation = true)
    }

    fun rewriteFormat(
        source: VideoFormatDescriptor,
        stereoLayout: VideoStereoLayout?,
        projection: VideoProjectionOverride?,
        dynamicRange: VideoDynamicRangeOverride?
    ): VideoFormatDescriptor {
        val key = CacheKey(source, stereoLayout, projection, dynamicRange)
        synchronized(lock) {
            cache[key]?.let { return it }
        }
        var viewPacking = source.viewPackingKind
        var leftEye = source.hasLeftStereoEyeView
        var rightEye = source.hasRightStereoEyeView
        if (stereoLayout != null) {
            when (stereoLayout) {
                VideoStereoLayout.MONO -> {
                    viewPacking = null
                    leftEye = false
                    rightEye = false
                }
                VideoStereoLayout.SIDE_BY_SIDE -> {
                    viewPacking = "SideBySide"
                    leftEye = true
                    rightEye = true
                }
                VideoStereoLayout.OVER_UNDER -> {
                    viewPacking = "OverUnder"
                    leftEye = true
                    rightEye = true
                }
            }
        }
        var projectionKind = source.projectionKind
        var fov = source.horizontalFieldOfViewMilliDegrees
        if (projection != null) {
            projectionKind = projection.wireProjectionKind
            fov = projection.horizontalFieldOfViewMilliDegrees
        }
        var codecSubtype = source.codecSubtype
        var primaries = source.colorPrimaries
        var transfer = source.transferFunction
        var matrix = source.yCbCrMatrix
        var fullRange = source.fullRangeVideo
        val atoms = LinkedHashMap<String, ByteArray>(source.extensionAtoms)
        if (dynamicRange == VideoDynamicRangeOverride.DOLBY_VISION_FALLBACK) {
            val config = atoms["dvvC"] ?: atoms["dvcC"]
            val compatId = DolbyVisionProfileClassifier.extractCrossCompatibilityId(config)
            if (compatId == null || compatId == 0) {
                throw VideoSampleFormatOverrideError.DolbyVisionFallbackUnavailable(compatId)
            }
            atoms.remove("dvcC")
            atoms.remove("dvvC")
            codecSubtype = when (codecSubtype) {
                "dvh1" -> "hvc1"
                "dvhe" -> "hev1"
                "dav1" -> "av01"
                else -> codecSubtype
            }
            when (compatId) {
                1, 6 -> {
                    primaries = "ITU_R_2020"
                    transfer = "SMPTE_ST_2084_PQ"
                    matrix = "ITU_R_2020"
                    fullRange = false
                }
                2 -> {
                    primaries = "ITU_R_709_2"
                    transfer = "ITU_R_709_2"
                    matrix = "ITU_R_709_2"
                    fullRange = false
                }
                4 -> {
                    primaries = "ITU_R_2020"
                    transfer = "ITU_R_2100_HLG"
                    matrix = "ITU_R_2020"
                    fullRange = false
                }
            }
        }
        val rewritten = source.copy(
            codecSubtype = codecSubtype,
            colorPrimaries = primaries,
            transferFunction = transfer,
            yCbCrMatrix = matrix,
            fullRangeVideo = fullRange,
            projectionKind = projectionKind,
            horizontalFieldOfViewMilliDegrees = fov,
            viewPackingKind = viewPacking,
            hasLeftStereoEyeView = leftEye,
            hasRightStereoEyeView = rightEye,
            extensionAtoms = atoms
        )
        synchronized(lock) {
            cache[key] = rewritten
        }
        return rewritten
    }
}
