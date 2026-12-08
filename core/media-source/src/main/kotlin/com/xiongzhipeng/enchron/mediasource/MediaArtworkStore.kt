package com.xiongzhipeng.enchron.mediasource

import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

data class ArtworkKey(val storageKey: String) {
    val debugStorageKey: String
        get() = storageKey

    companion object {
        fun emby(serverId: String, itemId: String, imageTag: String): ArtworkKey =
            ArtworkKey(sha256HexBytes("emby|$serverId|$itemId|$imageTag".toByteArray(Charsets.UTF_8)))

        fun namespaced(namespace: String, identity: String): ArtworkKey =
            ArtworkKey(sha256HexBytes("$namespace|$identity".toByteArray(Charsets.UTF_8)))

        fun media(mediaStorageKey: String): ArtworkKey =
            ArtworkKey("media-$mediaStorageKey")

        fun remoteImage(remoteImageUrl: URI): ArtworkKey =
            ArtworkKey(sha256HexBytes("alpha-aware|${remoteImageUrl.toASCIIString()}".toByteArray(Charsets.UTF_8)))

        fun fromDebugStorageKey(key: String): ArtworkKey? {
            if (!key.startsWith("media-") || key.length != 70) return null
            val hex = key.substring(6)
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return ArtworkKey(key)
        }
    }
}

data class RawArtworkImage(
    val width: Int,
    val height: Int,
    val rgba: ByteArray,
    val hasAlpha: Boolean = true
) {
    init {
        require(width > 0 && height > 0)
        require(rgba.size == width * height * 4)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawArtworkImage) return false
        return width == other.width && height == other.height && hasAlpha == other.hasAlpha && rgba.contentEquals(other.rgba)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + hasAlpha.hashCode()
        result = 31 * result + rgba.contentHashCode()
        return result
    }
}

data class ArtworkDebugIdentity(
    val artworkKey: String,
    val digest: String,
    val bytes: Int,
    val width: Int,
    val height: Int
)

@Serializable
data class ArtworkStoreDebugEntry(
    val artworkKey: String,
    val digest: String,
    val bytes: Long,
    val hasValidStorageName: Boolean
)

@Serializable
data class ArtworkStoreDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val storeIdentity: String,
    val digest: String,
    val entryCount: Int,
    val invalidFileCount: Int,
    val entries: List<ArtworkStoreDebugEntry>,
    val totalBytes: Long
) {
    companion object {
        const val SCHEMA_VALUE = "enchron.regression.artwork-store-state@1"

        fun create(
            storeIdentity: String,
            digest: String,
            entries: List<ArtworkStoreDebugEntry>,
            invalidFileCount: Int
        ): ArtworkStoreDebugSnapshot = ArtworkStoreDebugSnapshot(
            schema = SCHEMA_VALUE,
            storeIdentity = storeIdentity,
            digest = digest,
            entryCount = entries.size,
            invalidFileCount = invalidFileCount,
            entries = entries,
            totalBytes = entries.sumOf { it.bytes }
        )
    }
}

class MediaArtworkStore(
    private val rootDir: File
) {
    private val ioLock = Any()
    private val memory = LinkedHashMap<String, RawArtworkImage>()

    init {
        rootDir.mkdirs()
    }

    fun store(image: RawArtworkImage, key: ArtworkKey) {
        val data = encodePng(image)
        synchronized(ioLock) {
            rootDir.mkdirs()
            val target = diskFile(key)
            val tmp = File(rootDir, ".${key.storageKey}.tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(target)) {
                target.writeBytes(data)
                tmp.delete()
            }
            memory[key.storageKey] = image
        }
    }

    fun image(key: ArtworkKey): RawArtworkImage? = synchronized(ioLock) {
        memory[key.storageKey]?.let { return@synchronized it }
        val file = diskFile(key)
        if (!file.exists()) return@synchronized null
        val decoded = decodePng(file.readBytes()) ?: return@synchronized null
        memory[key.storageKey] = decoded
        decoded
    }

    fun fileUrl(key: ArtworkKey): URI? = synchronized(ioLock) {
        val file = diskFile(key)
        if (!file.exists()) return@synchronized null
        val modifiedMs = file.lastModified()
        val base = file.toURI()
        URI(base.scheme, base.schemeSpecificPart, modifiedMs.toString())
    }

    fun debugEncodedIdentity(image: RawArtworkImage, key: ArtworkKey): ArtworkDebugIdentity {
        val data = encodePng(image)
        return ArtworkDebugIdentity(
            artworkKey = key.storageKey,
            digest = digest(data),
            bytes = data.size,
            width = image.width,
            height = image.height
        )
    }

    fun debugStoredIdentity(key: ArtworkKey): ArtworkDebugIdentity? = synchronized(ioLock) {
        val file = diskFile(key)
        if (!file.exists()) return@synchronized null
        val data = runCatching { file.readBytes() }.getOrNull() ?: return@synchronized null
        val decoded = decodePng(data) ?: return@synchronized null
        ArtworkDebugIdentity(
            artworkKey = key.storageKey,
            digest = digest(data),
            bytes = data.size,
            width = decoded.width,
            height = decoded.height
        )
    }

    fun debugSnapshot(): ArtworkStoreDebugSnapshot = synchronized(ioLock) {
        val files = rootDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: emptyList()
        val entries = files.mapNotNull { file ->
            val data = runCatching { file.readBytes() }.getOrNull() ?: return@mapNotNull null
            val isJpg = file.extension == "jpg"
            val key = if (isJpg) file.nameWithoutExtension else file.name
            val digestPart = if (key.startsWith("media-")) key.substring(6) else key
            val valid = isJpg && digestPart.length == 64 && digestPart.all { it in '0'..'9' || it in 'a'..'f' }
            ArtworkStoreDebugEntry(
                artworkKey = key,
                digest = digest(data),
                bytes = data.size.toLong(),
                hasValidStorageName = valid
            )
        }.sortedBy { it.artworkKey }
        val hasher = MessageDigest.getInstance("SHA-256")
        for (entry in entries) {
            hasher.update("${entry.artworkKey}\u0000${entry.digest}\u0000${entry.bytes}\u0000${entry.hasValidStorageName}\n".toByteArray(Charsets.UTF_8))
        }
        val canonicalRoot = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)
        val snapHex = hasher.digest().joinToString("") { "%02x".format(it) }
        ArtworkStoreDebugSnapshot.create(
            storeIdentity = "sha256:${sha256HexBytes(canonicalRoot.toByteArray(Charsets.UTF_8))}",
            digest = "sha256:$snapHex",
            entries = entries,
            invalidFileCount = entries.count { !it.hasValidStorageName }
        )
    }

    fun clear() {
        synchronized(ioLock) {
            memory.clear()
            rootDir.deleteRecursively()
            rootDir.mkdirs()
        }
    }

    private fun diskFile(key: ArtworkKey): File = File(rootDir, "${key.storageKey}.jpg")

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )

        fun carriesAlpha(image: RawArtworkImage): Boolean = image.hasAlpha

        private fun digest(data: ByteArray): String = "sha256:${sha256HexBytes(data)}"

        internal fun encodePng(image: RawArtworkImage): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(PNG_SIGNATURE)
            val colorType = if (image.hasAlpha) 6 else 2
            val ihdr = ByteArrayOutputStream()
            DataOutputStream(ihdr).use { dos ->
                dos.writeInt(image.width)
                dos.writeInt(image.height)
                dos.writeByte(8)
                dos.writeByte(colorType)
                dos.writeByte(0)
                dos.writeByte(0)
                dos.writeByte(0)
            }
            writeChunk(out, "IHDR", ihdr.toByteArray())

            val rawScanlines = ByteArrayOutputStream()
            for (y in 0 until image.height) {
                rawScanlines.write(0)
                for (x in 0 until image.width) {
                    val idx = (y * image.width + x) * 4
                    rawScanlines.write(image.rgba[idx].toInt() and 0xFF)
                    rawScanlines.write(image.rgba[idx + 1].toInt() and 0xFF)
                    rawScanlines.write(image.rgba[idx + 2].toInt() and 0xFF)
                    if (image.hasAlpha) {
                        rawScanlines.write(image.rgba[idx + 3].toInt() and 0xFF)
                    }
                }
            }
            val compressed = ByteArrayOutputStream()
            DeflaterOutputStream(compressed).use { it.write(rawScanlines.toByteArray()) }
            writeChunk(out, "IDAT", compressed.toByteArray())
            writeChunk(out, "IEND", ByteArray(0))
            return out.toByteArray()
        }

        internal fun decodePng(bytes: ByteArray): RawArtworkImage? {
            if (bytes.size < 8) return null
            for (i in 0 until 8) {
                if (bytes[i] != PNG_SIGNATURE[i]) return null
            }
            val dis = DataInputStream(ByteArrayInputStream(bytes, 8, bytes.size - 8))
            var width = 0
            var height = 0
            var colorType = 6
            val idat = ByteArrayOutputStream()
            while (dis.available() >= 12) {
                val length = dis.readInt()
                val typeBytes = ByteArray(4)
                dis.readFully(typeBytes)
                val type = String(typeBytes, Charsets.US_ASCII)
                val chunkData = ByteArray(length)
                dis.readFully(chunkData)
                dis.readInt()
                when (type) {
                    "IHDR" -> {
                        val hdr = DataInputStream(ByteArrayInputStream(chunkData))
                        width = hdr.readInt()
                        height = hdr.readInt()
                        hdr.readByte()
                        colorType = hdr.readUnsignedByte()
                    }
                    "IDAT" -> idat.write(chunkData)
                    "IEND" -> break
                }
            }
            if (width <= 0 || height <= 0) return null
            val hasAlpha = colorType == 6
            val bpp = if (hasAlpha) 4 else 3
            val raw = InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).use { it.readBytes() }
            val rgba = ByteArray(width * height * 4)
            var src = 0
            for (y in 0 until height) {
                if (src >= raw.size) return null
                src += 1
                for (x in 0 until width) {
                    val dst = (y * width + x) * 4
                    rgba[dst] = raw[src++]
                    rgba[dst + 1] = raw[src++]
                    rgba[dst + 2] = raw[src++]
                    rgba[dst + 3] = if (hasAlpha) raw[src++] else 0xFF.toByte()
                }
            }
            return RawArtworkImage(width, height, rgba, hasAlpha)
        }

        private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val dos = DataOutputStream(out)
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            dos.writeInt(crc.value.toInt())
        }
    }
}
