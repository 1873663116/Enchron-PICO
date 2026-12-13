package com.xiongzhipeng.enchron.playbackcore

enum class DynamicRangeDeliveryMode {
    STANDARD_SDR,
    NATIVE_HDR,
    SDR_TONE_MAPPED,
    NATIVE_DOLBY_VISION,
    DOLBY_VISION_BASE_LAYER_FALLBACK,
    DOLBY_VISION_IPTPQC2_SHADER_FALLBACK
}

data class StreamDynamicRangeFacts(
    val baseCodecName: String,
    val codecTag: String = "",
    val bitDepth: Int = 8,
    val colorTransfer: String = "unknown",
    val colorPrimaries: String = "unknown",
    val colorMatrix: String = "unknown",
    val colorRange: String = "unknown",
    val dolbyVisionProfile: Int = -1,
    val dolbyVisionLevel: Int = 0,
    val dolbyVisionCrossCompatibilityId: Int = 0,
    val dolbyVisionHasEnhancementLayer: Boolean = false,
    val dolbyVisionRpuPresent: Boolean = false,
    val dolbyVisionBlPresent: Boolean = true,
    val userRequestedDolbyVisionFallback: Boolean = false
) {
    val isIptPqc2: Boolean
        get() = colorMatrix.equals("ipt-c2", ignoreCase = true) ||
            dolbyVisionProfile == 5 ||
            (dolbyVisionProfile > 0 && dolbyVisionCrossCompatibilityId == 0 && !dolbyVisionHasEnhancementLayer)

    val isDolbyVision: Boolean
        get() = dolbyVisionProfile > 0 ||
            codecTag.equals("dvh1", ignoreCase = true) ||
            codecTag.equals("dvhe", ignoreCase = true) ||
            codecTag.equals("dav1", ignoreCase = true)
}

data class DeviceDynamicRangeCapabilities(
    val supportedDolbyVisionProfiles: Set<Int> = emptySet(),
    val supportedDisplayHdrTypes: Set<Int> = emptySet(),
    val supportsVulkanP010Import: Boolean = true,
    val hasHardwareHevcDecoder: Boolean = true,
    val hasHardwareAv1Decoder: Boolean = true
) {
    companion object {
        const val HDR_TYPE_DOLBY_VISION: Int = 1
        const val HDR_TYPE_HDR10: Int = 2
        const val HDR_TYPE_HLG: Int = 3
        const val HDR_TYPE_HDR10_PLUS: Int = 4
    }
}

data class DynamicRangePlaybackPlan(
    val mode: DynamicRangeDeliveryMode,
    val preferredMime: String,
    val fallbackMime: String,
    val stripHevcRpuEl: Boolean,
    val stripHevcNonBaseLayers: Boolean,
    val requestSdrToneMapping: Boolean,
    val requestSdrToneMappingOnSoftwareDecoder: Boolean,
    val useIptPqc2Shader: Boolean,
    val effectiveColorTransfer: String,
    val effectiveColorPrimaries: String,
    val effectiveColorRange: String,
    val dolbyVisionProfile: Int,
    val dolbyVisionLevel: Int
)

object DynamicRangePlaybackPolicy {
    private const val MIME_HEVC: String = "video/hevc"
    private const val MIME_DOLBY_VISION: String = "video/dolby-vision"

    fun resolve(
        facts: StreamDynamicRangeFacts,
        caps: DeviceDynamicRangeCapabilities,
        forceBaseLayerFallback: Boolean = false
    ): DynamicRangePlaybackPlan {
        val baseMime = VideoCodecMimeMapper.mimeForCodecName(facts.baseCodecName) ?: MIME_HEVC
        val isHevcBase = baseMime == MIME_HEVC

        if (facts.isDolbyVision) {
            val isProfile7DualLayer = facts.dolbyVisionProfile == 7 && facts.dolbyVisionHasEnhancementLayer
            if (isProfile7DualLayer) {
                val (effTransfer, effPrimaries, effRange) = baseLayerColorMetadata(
                    facts = facts,
                    defaultTransfer = "smpte2084",
                    defaultPrimaries = "bt2020",
                    defaultRange = "tv"
                )
                val displaySupportsTransfer = displaySupportsTransfer(effTransfer, caps)
                val requestSdr = facts.bitDepth > 8 && !displaySupportsTransfer
                val requestSdrSw = facts.bitDepth > 8 && (!displaySupportsTransfer || !caps.supportsVulkanP010Import)
                return DynamicRangePlaybackPlan(
                    mode = DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK,
                    preferredMime = baseMime,
                    fallbackMime = baseMime,
                    stripHevcRpuEl = true,
                    stripHevcNonBaseLayers = true,
                    requestSdrToneMapping = requestSdr,
                    requestSdrToneMappingOnSoftwareDecoder = requestSdrSw,
                    useIptPqc2Shader = false,
                    effectiveColorTransfer = effTransfer,
                    effectiveColorPrimaries = effPrimaries,
                    effectiveColorRange = effRange,
                    dolbyVisionProfile = facts.dolbyVisionProfile,
                    dolbyVisionLevel = facts.dolbyVisionLevel
                )
            }

            val nativeEligible = !forceBaseLayerFallback &&
                !facts.userRequestedDolbyVisionFallback &&
                facts.dolbyVisionProfile > 0 &&
                facts.dolbyVisionProfile in caps.supportedDolbyVisionProfiles &&
                (DeviceDynamicRangeCapabilities.HDR_TYPE_DOLBY_VISION in caps.supportedDisplayHdrTypes || !facts.isIptPqc2)

            if (nativeEligible) {
                val requestSdr = facts.bitDepth > 8 &&
                    DeviceDynamicRangeCapabilities.HDR_TYPE_DOLBY_VISION !in caps.supportedDisplayHdrTypes &&
                    caps.supportedDisplayHdrTypes.isEmpty()
                return DynamicRangePlaybackPlan(
                    mode = DynamicRangeDeliveryMode.NATIVE_DOLBY_VISION,
                    preferredMime = MIME_DOLBY_VISION,
                    fallbackMime = baseMime,
                    stripHevcRpuEl = false,
                    stripHevcNonBaseLayers = facts.dolbyVisionProfile != 20,
                    requestSdrToneMapping = requestSdr,
                    requestSdrToneMappingOnSoftwareDecoder = false,
                    useIptPqc2Shader = false,
                    effectiveColorTransfer = facts.colorTransfer,
                    effectiveColorPrimaries = facts.colorPrimaries,
                    effectiveColorRange = facts.colorRange,
                    dolbyVisionProfile = facts.dolbyVisionProfile,
                    dolbyVisionLevel = facts.dolbyVisionLevel
                )
            }

            if (facts.isIptPqc2) {
                return DynamicRangePlaybackPlan(
                    mode = DynamicRangeDeliveryMode.DOLBY_VISION_IPTPQC2_SHADER_FALLBACK,
                    preferredMime = baseMime,
                    fallbackMime = baseMime,
                    stripHevcRpuEl = isHevcBase,
                    stripHevcNonBaseLayers = isHevcBase,
                    requestSdrToneMapping = false,
                    requestSdrToneMappingOnSoftwareDecoder = facts.bitDepth > 8 && !caps.supportsVulkanP010Import,
                    useIptPqc2Shader = true,
                    effectiveColorTransfer = "bt709",
                    effectiveColorPrimaries = "bt709",
                    effectiveColorRange = "pc",
                    dolbyVisionProfile = facts.dolbyVisionProfile,
                    dolbyVisionLevel = facts.dolbyVisionLevel
                )
            }

            val (effTransfer, effPrimaries, effRange) = baseLayerColorMetadata(
                facts = facts,
                defaultTransfer = facts.colorTransfer,
                defaultPrimaries = facts.colorPrimaries,
                defaultRange = facts.colorRange
            )
            val displaySupportsTransfer = displaySupportsTransfer(effTransfer, caps)
            val requestSdr = facts.bitDepth > 8 && !displaySupportsTransfer
            val requestSdrSw = facts.bitDepth > 8 && (!displaySupportsTransfer || !caps.supportsVulkanP010Import)
            val mode = if (requestSdr) {
                DynamicRangeDeliveryMode.SDR_TONE_MAPPED
            } else {
                DynamicRangeDeliveryMode.DOLBY_VISION_BASE_LAYER_FALLBACK
            }
            return DynamicRangePlaybackPlan(
                mode = mode,
                preferredMime = baseMime,
                fallbackMime = baseMime,
                stripHevcRpuEl = isHevcBase,
                stripHevcNonBaseLayers = isHevcBase,
                requestSdrToneMapping = requestSdr,
                requestSdrToneMappingOnSoftwareDecoder = requestSdrSw,
                useIptPqc2Shader = false,
                effectiveColorTransfer = effTransfer,
                effectiveColorPrimaries = effPrimaries,
                effectiveColorRange = effRange,
                dolbyVisionProfile = facts.dolbyVisionProfile,
                dolbyVisionLevel = facts.dolbyVisionLevel
            )
        }

        val isHdrTransfer = isHdrTransfer(facts.colorTransfer)
        val displaySupportsTransfer = displaySupportsTransfer(facts.colorTransfer, caps)
        val requestSdr = (facts.bitDepth > 8 || isHdrTransfer) && !displaySupportsTransfer
        val requestSdrSw = (facts.bitDepth > 8 || isHdrTransfer) &&
            (!displaySupportsTransfer || !caps.supportsVulkanP010Import)
        val mode = when {
            !isHdrTransfer && facts.bitDepth <= 8 -> DynamicRangeDeliveryMode.STANDARD_SDR
            requestSdr -> DynamicRangeDeliveryMode.SDR_TONE_MAPPED
            else -> DynamicRangeDeliveryMode.NATIVE_HDR
        }
        return DynamicRangePlaybackPlan(
            mode = mode,
            preferredMime = baseMime,
            fallbackMime = baseMime,
            stripHevcRpuEl = false,
            stripHevcNonBaseLayers = isHevcBase,
            requestSdrToneMapping = requestSdr,
            requestSdrToneMappingOnSoftwareDecoder = requestSdrSw,
            useIptPqc2Shader = false,
            effectiveColorTransfer = facts.colorTransfer,
            effectiveColorPrimaries = facts.colorPrimaries,
            effectiveColorRange = facts.colorRange,
            dolbyVisionProfile = facts.dolbyVisionProfile,
            dolbyVisionLevel = facts.dolbyVisionLevel
        )
    }

    fun dolbyVisionCodecProfileConstant(dvProfile: Int): Int? {
        return when (dvProfile) {
            0 -> 0x0001
            1 -> 0x0002
            2 -> 0x0004
            3 -> 0x0008
            4 -> 0x0010
            5 -> 0x0020
            6 -> 0x0040
            7 -> 0x0080
            8 -> 0x0100
            9 -> 0x0200
            10 -> 0x0400
            20 -> 0x2000
            else -> null
        }
    }

    private fun baseLayerColorMetadata(
        facts: StreamDynamicRangeFacts,
        defaultTransfer: String,
        defaultPrimaries: String,
        defaultRange: String
    ): Triple<String, String, String> {
        return when (facts.dolbyVisionCrossCompatibilityId) {
            1, 6 -> Triple("smpte2084", "bt2020", "tv")
            4 -> Triple("arib-std-b67", "bt2020", "tv")
            2 -> Triple("bt709", "bt709", "tv")
            else -> Triple(
                if (facts.colorTransfer.equals("unknown", ignoreCase = true)) defaultTransfer else facts.colorTransfer,
                if (facts.colorPrimaries.equals("unknown", ignoreCase = true)) defaultPrimaries else facts.colorPrimaries,
                if (facts.colorRange.equals("unknown", ignoreCase = true)) defaultRange else facts.colorRange
            )
        }
    }

    private fun isHdrTransfer(transfer: String): Boolean {
        return transfer.equals("smpte2084", ignoreCase = true) ||
            transfer.equals("arib-std-b67", ignoreCase = true)
    }

    private fun displaySupportsTransfer(transfer: String, caps: DeviceDynamicRangeCapabilities): Boolean {
        return when {
            transfer.equals("smpte2084", ignoreCase = true) ->
                DeviceDynamicRangeCapabilities.HDR_TYPE_HDR10 in caps.supportedDisplayHdrTypes
            transfer.equals("arib-std-b67", ignoreCase = true) ->
                DeviceDynamicRangeCapabilities.HDR_TYPE_HLG in caps.supportedDisplayHdrTypes
            else -> true
        }
    }
}
