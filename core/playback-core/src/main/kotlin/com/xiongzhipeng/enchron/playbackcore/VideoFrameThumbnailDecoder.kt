package com.xiongzhipeng.enchron.playbackcore

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

data class VideoThumbnailPayload(
    val codecName: String,
    val width: Int,
    val height: Int,
    val bitDepth: Int,
    val annexBCsd: ByteArray?,
    val keyframeBytes: ByteArray,
    val viewPackingKind: VideoViewPackingKind,
    val colorTransfer: String,
    val colorPrimaries: String,
    val colorRange: String
)

object VideoFrameThumbnailDecoder {
    private const val DECODE_TIMEOUT_MS: Long = 2_500L
    private const val DEQUEUE_US: Long = 25_000L

    fun decodeKeyframe(payload: VideoThumbnailPayload, maxDimension: Int = 640): Bitmap? {
        beginPlaybackCoreTrace("enchron.artwork.keyframeDecode")
        try {
            if (payload.keyframeBytes.isEmpty()) return null
            val mime = VideoCodecMimeMapper.mimeForCodecName(payload.codecName) ?: return null
            val candidates = selectCandidateCodecNames(mime, payload.bitDepth)
            for (codecName in candidates) {
                val bitmap = runCatching {
                    decodeWithCodec(codecName, mime, payload, maxDimension)
                }.getOrNull()
                if (bitmap != null) {
                    return bitmap
                }
            }
            return null
        } finally {
            endPlaybackCoreTrace()
        }
    }

    private fun selectCandidateCodecNames(mime: String, bitDepth: Int): List<String> {
        val all = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                }
        }.getOrDefault(emptyList())
        val supportingFlexible = all.filter { info ->
            runCatching {
                val caps = info.getCapabilitiesForType(mime)
                caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            }.getOrDefault(false)
        }.ifEmpty { all }

        val ranked = supportingFlexible.sortedWith(
            compareBy<MediaCodecInfo>(
                { info ->
                    if (bitDepth > 8 && mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                        val supports10Bit = runCatching {
                            val profiles = info.getCapabilitiesForType(mime).profileLevels.map { it.profile }
                            VideoCodecMimeMapper.supportsHighBitDepthHevcProfiles(profiles)
                        }.getOrDefault(false)
                        if (supports10Bit) 0 else 1
                    } else {
                        0
                    }
                },
                { info -> if (info.isHardwareAccelerated) 1 else 0 }
            )
        )
        return ranked.map { it.name }.distinct()
    }

    private fun decodeWithCodec(
        codecName: String,
        mime: String,
        payload: VideoThumbnailPayload,
        maxDimension: Int
    ): Bitmap? {
        var codec: MediaCodec? = null
        var counted = false
        try {
            val instance = MediaCodec.createByCodecName(codecName)
            codec = instance
            MediaCodecVideoDecoder.onVideoDecoderCreated()
            counted = true
            val format = buildFormat(mime, payload)
            instance.configure(format, null, null, 0)
            instance.start()

            val deadlineMs = SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS
            var frameQueued = false
            var eosQueued = false
            val info = MediaCodec.BufferInfo()

            while (SystemClock.elapsedRealtime() < deadlineMs) {
                if (!frameQueued || !eosQueued) {
                    val inIdx = codec.dequeueInputBuffer(DEQUEUE_US)
                    if (inIdx >= 0) {
                        if (!frameQueued) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: return null
                            inBuf.clear()
                            if (payload.keyframeBytes.size > inBuf.remaining()) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                return null
                            }
                            inBuf.put(payload.keyframeBytes)
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                payload.keyframeBytes.size,
                                0L,
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            )
                            frameQueued = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, DEQUEUE_US)
                if (outIdx >= 0) {
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    var decodedBitmap: Bitmap? = null
                    if (!isConfig && info.size > 0) {
                        val image = runCatching { codec.getOutputImage(outIdx) }.getOrNull()
                        if (image != null) {
                            try {
                                decodedBitmap = imageToBitmap(
                                    image = image,
                                    maxDimension = maxDimension,
                                    viewPackingKind = payload.viewPackingKind,
                                    colorRange = payload.colorRange,
                                    colorPrimaries = payload.colorPrimaries
                                )
                            } finally {
                                image.close()
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (decodedBitmap != null) {
                        return decodedBitmap
                    }
                    if (isEos) {
                        return null
                    }
                }
            }
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            if (counted) {
                MediaCodecVideoDecoder.onVideoDecoderReleased()
            }
        }
    }

    private fun buildFormat(mime: String, payload: VideoThumbnailPayload): MediaFormat {
        val width = payload.width.coerceAtLeast(16)
        val height = payload.height.coerceAtLeast(16)
        val format = MediaFormat.createVideoFormat(mime, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        val maxInput = maxOf(
            VideoCodecMimeMapper.recommendedMaxInputSize(width, height, payload.bitDepth),
            payload.keyframeBytes.size + 4096
        )
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInput)
        if (payload.bitDepth > 8) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        val effectiveCsd = payload.annexBCsd?.takeIf { it.isNotEmpty() && isAnnexB(it) }
            ?: VideoCodecMimeMapper.extractParameterSetCsd(mime, payload.keyframeBytes)
        effectiveCsd?.let { raw ->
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

    private fun isAnnexB(bytes: ByteArray): Boolean {
        if (bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 && bytes[2].toInt() == 0 && bytes[3].toInt() == 1) {
            return true
        }
        return bytes.size >= 3 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 && bytes[2].toInt() == 1
    }

    private fun imageToBitmap(
        image: Image,
        maxDimension: Int,
        viewPackingKind: VideoViewPackingKind,
        colorRange: String,
        colorPrimaries: String
    ): Bitmap? {
        val isP010 = image.format == ImageFormat.YCBCR_P010
        val isYuv8 = image.format == ImageFormat.YUV_420_888
        if (!isYuv8 && !isP010) return null
        val planes = image.planes
        if (planes.size < 3) return null

        val rawCrop = image.cropRect.takeIf { it.width() > 0 && it.height() > 0 }
            ?: Rect(0, 0, image.width, image.height)
        val cropLeft = rawCrop.left.coerceIn(0, image.width - 1)
        val cropTop = rawCrop.top.coerceIn(0, image.height - 1)
        val baseWidth = rawCrop.width().coerceAtMost(image.width - cropLeft)
        val baseHeight = rawCrop.height().coerceAtMost(image.height - cropTop)
        val cropWidth = when (viewPackingKind) {
            VideoViewPackingKind.SIDE_BY_SIDE -> (baseWidth / 2).coerceAtLeast(16)
            else -> baseWidth
        }
        val cropHeight = when (viewPackingKind) {
            VideoViewPackingKind.TOP_AND_BOTTOM -> (baseHeight / 2).coerceAtLeast(16)
            else -> baseHeight
        }
        if (cropWidth <= 0 || cropHeight <= 0) return null

        val scale = (maxDimension.toFloat() / max(cropWidth, cropHeight).toFloat()).coerceAtMost(1f)
        val outWidth = (cropWidth * scale).roundToInt().coerceAtLeast(16)
        val outHeight = (cropHeight * scale).roundToInt().coerceAtLeast(16)

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()
        val byteShift = if (isP010) 1 else 0

        val fullRange = colorRange.equals("pc", ignoreCase = true) || colorRange.equals("full", ignoreCase = true)
        val useBt709 = colorPrimaries.equals("bt709", ignoreCase = true) ||
            colorPrimaries.equals("bt2020", ignoreCase = true) ||
            cropHeight >= 720

        val pixels = IntArray(outWidth * outHeight)
        for (oy in 0 until outHeight) {
            val sy = cropTop + (oy * cropHeight) / outHeight
            val yRowOffset = sy * yRowStride
            val uvY = sy shr 1
            val uRowOffset = uvY * uRowStride
            val vRowOffset = uvY * vRowStride
            val dstRow = oy * outWidth
            for (ox in 0 until outWidth) {
                val sx = cropLeft + (ox * cropWidth) / outWidth
                val uvX = sx shr 1
                val yIdx = yRowOffset + sx * yPixStride + byteShift
                val uIdx = uRowOffset + uvX * uPixStride + byteShift
                val vIdx = vRowOffset + uvX * vPixStride + byteShift
                val yVal = if (yIdx in 0 until yLimit) (yBuf.get(yIdx).toInt() and 0xFF) else 0
                val uVal = (if (uIdx in 0 until uLimit) (uBuf.get(uIdx).toInt() and 0xFF) else 128) - 128
                val vVal = (if (vIdx in 0 until vLimit) (vBuf.get(vIdx).toInt() and 0xFF) else 128) - 128

                val yScaled = if (fullRange) yVal * 1024 else (yVal - 16).coerceAtLeast(0) * 1192
                val r: Int
                val g: Int
                val b: Int
                if (useBt709) {
                    r = (yScaled + 1836 * vVal) shr 10
                    g = (yScaled - 218 * uVal - 546 * vVal) shr 10
                    b = (yScaled + 2163 * uVal) shr 10
                } else {
                    r = (yScaled + 1634 * vVal) shr 10
                    g = (yScaled - 400 * uVal - 833 * vVal) shr 10
                    b = (yScaled + 2066 * uVal) shr 10
                }
                val cr = r.coerceIn(0, 255)
                val cg = g.coerceIn(0, 255)
                val cb = b.coerceIn(0, 255)
                pixels[dstRow + ox] = (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
            }
        }
        return Bitmap.createBitmap(pixels, outWidth, outHeight, Bitmap.Config.ARGB_8888)
    }
}
