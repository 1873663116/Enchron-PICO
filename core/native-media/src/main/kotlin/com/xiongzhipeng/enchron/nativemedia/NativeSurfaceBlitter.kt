package com.xiongzhipeng.enchron.nativemedia

import android.media.Image
import android.view.Surface
import java.nio.ByteBuffer

object NativeSurfaceBlitter {
    const val COLOR_SPACE_BT709: Int = 0
    const val COLOR_SPACE_BT2020: Int = 1

    const val TRANSFER_SDR: Int = 0
    const val TRANSFER_PQ: Int = 1
    const val TRANSFER_HLG: Int = 2

    fun blitImageToSurface(
        surface: Surface,
        image: Image,
        colorPrimaries: String,
        colorTransfer: String,
        colorRange: String
    ): Boolean {
        val planes = image.planes
        if (planes.size < 3) {
            return false
        }
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        if (!yBuf.isDirect || !uBuf.isDirect || !vBuf.isDirect) {
            return false
        }
        val crop = image.cropRect
        val cropLeft = crop.left.coerceAtLeast(0)
        val cropTop = crop.top.coerceAtLeast(0)
        val cropWidth = crop.width().takeIf { it > 0 } ?: image.width
        val cropHeight = crop.height().takeIf { it > 0 } ?: image.height
        val colorSpaceMode = if (colorPrimaries.equals("bt2020", ignoreCase = true)) {
            COLOR_SPACE_BT2020
        } else {
            COLOR_SPACE_BT709
        }
        val transferMode = when (colorTransfer.lowercase()) {
            "smpte2084" -> TRANSFER_PQ
            "arib-std-b67" -> TRANSFER_HLG
            else -> TRANSFER_SDR
        }
        val fullRange = if (colorRange.equals("pc", ignoreCase = true) || colorRange.equals("full", ignoreCase = true)) 1 else 0
        NativeMediaRuntime.ensureLoaded()
        return nativeBlitYuvToSurface(
            surface = surface,
            imageFormat = image.format,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            colorSpaceMode = colorSpaceMode,
            transferMode = transferMode,
            fullRange = fullRange,
            yBuffer = yBuf,
            yOffset = yBuf.position(),
            yRowStride = yPlane.rowStride,
            yPixelStride = yPlane.pixelStride,
            uBuffer = uBuf,
            uOffset = uBuf.position(),
            uRowStride = uPlane.rowStride,
            uPixelStride = uPlane.pixelStride,
            vBuffer = vBuf,
            vOffset = vBuf.position(),
            vRowStride = vPlane.rowStride,
            vPixelStride = vPlane.pixelStride
        )
    }

    private external fun nativeBlitYuvToSurface(
        surface: Surface,
        imageFormat: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        colorSpaceMode: Int,
        transferMode: Int,
        fullRange: Int,
        yBuffer: ByteBuffer,
        yOffset: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: ByteBuffer,
        uOffset: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: ByteBuffer,
        vOffset: Int,
        vRowStride: Int,
        vPixelStride: Int
    ): Boolean
}
