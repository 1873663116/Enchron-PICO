package com.xiongzhipeng.enchron.nativemedia

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class NativeBluRayStreamInfo(
    val pid: Int = 0,
    val codingType: Int = 0,
    val kind: Int = 0,
    val language: String = ""
)

@Serializable
data class NativeBluRayTitleInfo(
    val playlistId: Int = 0,
    val duration90k: Long = 0L,
    val clipCount: Int = 0,
    val chapterCount: Int = 0,
    val isMain: Boolean = false,
    val name: String = "",
    val streams: List<NativeBluRayStreamInfo> = emptyList()
) {
    val durationSeconds: Double
        get() = duration90k.toDouble() / 90_000.0
}

@Serializable
data class NativeBluRayCatalog(
    val ok: Boolean = false,
    val error: String = "",
    val titles: List<NativeBluRayTitleInfo> = emptyList()
) {
    val mainTitle: NativeBluRayTitleInfo?
        get() = titles.firstOrNull { it.isMain } ?: titles.maxByOrNull { it.duration90k }
}

object NativeBluRayJsonParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseCatalog(raw: String): NativeBluRayCatalog {
        if (raw.isBlank() || raw == "{}") return NativeBluRayCatalog()
        return json.decodeFromString(NativeBluRayCatalog.serializer(), raw)
    }
}

class NativeBluRayPlaylistReader private constructor(
    private var handle: Long
) : AutoCloseable {

    val byteSize: Long
        get() = if (handle != 0L) NativeBluRayBridge.nativeSize(handle) else 0L

    val duration90k: Long
        get() = if (handle != 0L) NativeBluRayBridge.nativeDuration90k(handle) else 0L

    private var position: Long = 0L

    @Synchronized
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
        if (handle == 0L || offset < 0L || length <= 0) return -1
        if (offset != position) {
            val landed = NativeBluRayBridge.nativeSeekBytes(handle, offset)
            if (landed < 0L) return -1
            position = landed
        }
        val got = NativeBluRayBridge.nativeRead(handle, buffer, 0, length)
        if (got > 0) {
            position += got
        }
        return got
    }

    fun setInterrupted(interrupted: Boolean) {
        val h = handle
        if (h != 0L) {
            NativeBluRayBridge.nativeSetInterrupted(h, interrupted)
        }
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeBluRayBridge.nativeCloseReader(h)
        }
    }

    companion object {
        fun inspectCatalogPath(path: String): NativeBluRayCatalog {
            NativeMediaRuntime.ensureLoaded()
            return NativeBluRayJsonParser.parseCatalog(NativeBluRayBridge.nativeInspectCatalogPath(path))
        }

        fun inspectCatalogByteSource(callback: NativeByteSourceCallback): NativeBluRayCatalog {
            NativeMediaRuntime.ensureLoaded()
            return NativeBluRayJsonParser.parseCatalog(NativeBluRayBridge.nativeInspectCatalogByteSource(callback))
        }

        fun openPath(path: String, playlistId: Int): NativeBluRayPlaylistReader? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeBluRayBridge.nativeOpenReaderPath(path, playlistId)
            return if (h != 0L) NativeBluRayPlaylistReader(h) else null
        }

        fun openByteSource(callback: NativeByteSourceCallback, playlistId: Int): NativeBluRayPlaylistReader? {
            NativeMediaRuntime.ensureLoaded()
            val h = NativeBluRayBridge.nativeOpenReaderByteSource(callback, playlistId)
            return if (h != 0L) NativeBluRayPlaylistReader(h) else null
        }
    }
}

internal object NativeBluRayBridge {
    external fun nativeInspectCatalogPath(path: String): String
    external fun nativeInspectCatalogByteSource(callback: NativeByteSourceCallback): String
    external fun nativeOpenReaderPath(path: String, playlistId: Int): Long
    external fun nativeOpenReaderByteSource(callback: NativeByteSourceCallback, playlistId: Int): Long
    external fun nativeRead(handle: Long, buffer: ByteArray, offset: Int, count: Int): Int
    external fun nativeSeekBytes(handle: Long, offset: Long): Long
    external fun nativeSize(handle: Long): Long
    external fun nativeDuration90k(handle: Long): Long
    external fun nativeSetInterrupted(handle: Long, interrupted: Boolean)
    external fun nativeCloseReader(handle: Long)
}
