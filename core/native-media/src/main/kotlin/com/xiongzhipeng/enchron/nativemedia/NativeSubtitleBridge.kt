package com.xiongzhipeng.enchron.nativemedia

import java.nio.ByteBuffer

data class NativeSubtitleFrameMeta(
    val hasFrame: Boolean,
    val changed: Boolean,
    val contentX: Int,
    val contentY: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    val canvasWidth: Int,
    val canvasHeight: Int
)

data class NativeBitmapSubtitleMeta(
    val hasFrame: Boolean,
    val isClearEvent: Boolean,
    val startMs: Long,
    val endMs: Long,
    val contentX: Int,
    val contentY: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    val canvasWidth: Int,
    val canvasHeight: Int
)

class NativeAssSubtitleRenderer private constructor(
    private var handle: Long,
    val width: Int,
    val height: Int
) : AutoCloseable {

    fun addFont(name: String, data: ByteArray) {
        if (handle != 0L && data.isNotEmpty()) {
            NativeSubtitleBridge.nativeAddFont(handle, name, data)
        }
    }

    fun loadExternalScript(format: String, data: ByteArray) {
        if (handle != 0L && data.isNotEmpty()) {
            NativeSubtitleBridge.nativeLoadExternalScript(handle, format, data)
        }
    }

    fun ingestPacket(data: ByteArray, ptsUs: Long, durationUs: Long, isPlainText: Boolean) {
        if (handle != 0L && data.isNotEmpty()) {
            NativeSubtitleBridge.nativeIngestAssPacket(handle, data, ptsUs, durationUs, isPlainText)
        }
    }

    fun flushEvents() {
        if (handle != 0L) {
            NativeSubtitleBridge.nativeFlushAssEvents(handle)
        }
    }

    fun renderFrame(timeMs: Long, rgbaDirectBuffer: ByteBuffer): NativeSubtitleFrameMeta {
        check(handle != 0L)
        val info = IntArray(8)
        NativeSubtitleBridge.nativeRenderAssFrame(handle, timeMs, rgbaDirectBuffer, info)
        return NativeSubtitleFrameMeta(
            hasFrame = info[0] == 1,
            changed = info[1] != 0,
            contentX = info[2],
            contentY = info[3],
            contentWidth = info[4],
            contentHeight = info[5],
            canvasWidth = info[6],
            canvasHeight = info[7]
        )
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeSubtitleBridge.nativeDestroyAssRenderer(h)
        }
    }

    companion object {
        fun create(
            width: Int,
            height: Int,
            headerBytes: ByteArray? = null,
            extraFontDir: String? = null
        ): NativeAssSubtitleRenderer? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeSubtitleBridge.nativeCreateAssRenderer(width, height, headerBytes, extraFontDir)
            return if (h != 0L) NativeAssSubtitleRenderer(h, width, height) else null
        }
    }
}

class NativeBitmapSubtitleDecoder private constructor(
    private var handle: Long,
    val width: Int,
    val height: Int
) : AutoCloseable {

    fun decodePacket(
        packetData: ByteArray,
        ptsUs: Long,
        durationUs: Long,
        rgbaDirectBuffer: ByteBuffer
    ): NativeBitmapSubtitleMeta {
        check(handle != 0L)
        val info = IntArray(9)
        NativeSubtitleBridge.nativeDecodeBitmapPacket(handle, packetData, ptsUs, durationUs, rgbaDirectBuffer, info)
        return NativeBitmapSubtitleMeta(
            hasFrame = info[0] == 1,
            isClearEvent = info[0] == 2,
            startMs = info[1].toLong(),
            endMs = info[2].toLong(),
            contentX = info[3],
            contentY = info[4],
            contentWidth = info[5],
            contentHeight = info[6],
            canvasWidth = info[7],
            canvasHeight = info[8]
        )
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeSubtitleBridge.nativeDestroyBitmapDecoder(h)
        }
    }

    companion object {
        fun create(
            codecId: Int,
            extradata: ByteArray?,
            width: Int,
            height: Int
        ): NativeBitmapSubtitleDecoder? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeSubtitleBridge.nativeCreateBitmapDecoder(codecId, extradata, width, height)
            return if (h != 0L) NativeBitmapSubtitleDecoder(h, width, height) else null
        }
    }
}

internal object NativeSubtitleBridge {
    external fun nativeCreateAssRenderer(width: Int, height: Int, headerBytes: ByteArray?, extraFontDir: String?): Long
    external fun nativeAddFont(handle: Long, name: String, data: ByteArray)
    external fun nativeLoadExternalScript(handle: Long, format: String, data: ByteArray)
    external fun nativeIngestAssPacket(handle: Long, data: ByteArray, ptsUs: Long, durationUs: Long, isPlainText: Boolean)
    external fun nativeFlushAssEvents(handle: Long)
    external fun nativeRenderAssFrame(handle: Long, timeMs: Long, rgbaDirectBuffer: ByteBuffer, infoOut: IntArray): Int
    external fun nativeDestroyAssRenderer(handle: Long)
    external fun nativeCreateBitmapDecoder(codecId: Int, extradata: ByteArray?, width: Int, height: Int): Long
    external fun nativeDecodeBitmapPacket(
        handle: Long,
        packetData: ByteArray,
        ptsUs: Long,
        durationUs: Long,
        rgbaDirectBuffer: ByteBuffer,
        infoOut: IntArray
    ): Int
    external fun nativeDestroyBitmapDecoder(handle: Long)
}
