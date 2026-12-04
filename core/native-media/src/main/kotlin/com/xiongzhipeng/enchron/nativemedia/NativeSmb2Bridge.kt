package com.xiongzhipeng.enchron.nativemedia

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class NativeSmbShareList(
    val ok: Boolean = false,
    val error: String = "",
    val shares: List<String> = emptyList()
)

@Serializable
data class NativeSmbEntry(
    val name: String = "",
    val isDirectory: Boolean = false,
    val size: Long = 0L,
    val mtimeSec: Long = 0L
)

@Serializable
data class NativeSmbDirectoryListing(
    val ok: Boolean = false,
    val error: String = "",
    val entries: List<NativeSmbEntry> = emptyList()
)

data class NativeSmbOpenedFile(
    val fileHandle: Long,
    val size: Long
)

object NativeSmb2JsonParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseShareList(raw: String): NativeSmbShareList {
        if (raw.isBlank() || raw == "{}") return NativeSmbShareList()
        return json.decodeFromString(NativeSmbShareList.serializer(), raw)
    }

    fun parseDirectoryListing(raw: String): NativeSmbDirectoryListing {
        if (raw.isBlank() || raw == "{}") return NativeSmbDirectoryListing()
        return json.decodeFromString(NativeSmbDirectoryListing.serializer(), raw)
    }
}

class NativeSmb2Session private constructor(
    private var handle: Long
) : AutoCloseable {

    fun listDirectory(relativePath: String): NativeSmbDirectoryListing {
        check(handle != 0L)
        return NativeSmb2JsonParser.parseDirectoryListing(NativeSmb2Bridge.nativeListDirectory(handle, relativePath))
    }

    fun openFile(relativePath: String): NativeSmbOpenedFile? {
        check(handle != 0L)
        val arr = NativeSmb2Bridge.nativeOpenFile(handle, relativePath)
        val fh = arr.getOrElse(0) { 0L }
        val sz = arr.getOrElse(1) { -1L }
        return if (fh != 0L) NativeSmbOpenedFile(fh, sz) else null
    }

    fun preadFile(fileHandle: Long, offset: Long, buffer: ByteArray, length: Int): Int {
        check(handle != 0L)
        return NativeSmb2Bridge.nativePreadFile(handle, fileHandle, offset, buffer, length)
    }

    fun closeFile(fileHandle: Long) {
        if (handle != 0L && fileHandle != 0L) {
            NativeSmb2Bridge.nativeCloseFile(handle, fileHandle)
        }
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeSmb2Bridge.nativeDisconnect(h)
        }
    }

    companion object {
        fun listShares(
            host: String,
            user: String?,
            password: String?,
            domain: String? = null,
            port: Int = 445
        ): NativeSmbShareList {
            NativeMediaRuntime.ensureLoaded()
            val raw = NativeSmb2Bridge.nativeListShares(host, port, user.orEmpty(), password.orEmpty(), domain.orEmpty())
            return NativeSmb2JsonParser.parseShareList(raw)
        }

        fun connect(
            host: String,
            share: String,
            user: String?,
            password: String?,
            domain: String? = null,
            port: Int = 445
        ): NativeSmb2Session? {
            return connectResult(host, share, user, password, domain, port).first
        }

        fun connectResult(
            host: String,
            share: String,
            user: String?,
            password: String?,
            domain: String? = null,
            port: Int = 445
        ): Pair<NativeSmb2Session?, String> {
            NativeMediaRuntime.ensureLoaded()
            val errorOut = arrayOfNulls<String>(1)
            val h = NativeSmb2Bridge.nativeConnect(
                host,
                port,
                share,
                user.orEmpty(),
                password.orEmpty(),
                domain.orEmpty(),
                errorOut
            )
            return if (h != 0L) {
                NativeSmb2Session(h) to ""
            } else {
                null to (errorOut[0]?.takeIf { it.isNotBlank() } ?: "SMB connect failed for //$host:$port/$share")
            }
        }
    }
}

internal object NativeSmb2Bridge {
    external fun nativeListShares(host: String, port: Int, user: String, password: String, domain: String): String
    external fun nativeConnect(
        host: String,
        port: Int,
        share: String,
        user: String,
        password: String,
        domain: String,
        errorOut: Array<String?>
    ): Long
    external fun nativeListDirectory(handle: Long, relativePath: String): String
    external fun nativeOpenFile(handle: Long, relativePath: String): LongArray
    external fun nativePreadFile(handle: Long, fileHandle: Long, offset: Long, buffer: ByteArray, length: Int): Int
    external fun nativeCloseFile(handle: Long, fileHandle: Long)
    external fun nativeDisconnect(handle: Long)
}
