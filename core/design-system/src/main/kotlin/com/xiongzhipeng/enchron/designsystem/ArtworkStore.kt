package com.xiongzhipeng.enchron.designsystem

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

enum class ArtworkDiskFormat(val extension: String) {
    PNG("png"),
    JPEG("jpg")
}

object ArtworkEncodingSelector {
    fun chooseFormat(hasAlpha: Boolean): ArtworkDiskFormat {
        return if (hasAlpha) ArtworkDiskFormat.PNG else ArtworkDiskFormat.JPEG
    }

    fun cacheKeyFor(urlOrId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(urlOrId.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

class ArtworkStore(
    private val cacheDirectory: File,
    private val maxMemoryEntries: Int = 96,
    private val maxDiskBytes: Long = 128L * 1024L * 1024L
) {
    private val memoryLock = Any()
    private val memoryLru = object : LinkedHashMap<String, ByteArray>(maxMemoryEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean {
            return size > maxMemoryEntries
        }
    }
    private val decodedLru = object : LinkedHashMap<String, ImageBitmap>(maxMemoryEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean {
            return size > maxMemoryEntries
        }
    }

    init {
        if (!cacheDirectory.exists()) {
            cacheDirectory.mkdirs()
        }
    }

    fun putRaw(key: String, rawBytes: ByteArray, hasAlpha: Boolean): File {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        val fmt = ArtworkEncodingSelector.chooseFormat(hasAlpha)
        synchronized(memoryLock) {
            memoryLru[hashed] = rawBytes
        }
        val target = File(cacheDirectory, "$hashed.${fmt.extension}")
        val other = File(cacheDirectory, "$hashed.${if (fmt == ArtworkDiskFormat.PNG) "jpg" else "png"}")
        if (other.exists()) other.delete()
        target.writeBytes(rawBytes)
        enforceDiskBudget()
        return target
    }

    fun putBitmap(key: String, bitmap: Bitmap): File {
        val fmt = ArtworkEncodingSelector.chooseFormat(bitmap.hasAlpha())
        val out = ByteArrayOutputStream()
        val compressFmt = if (fmt == ArtworkDiskFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val quality = if (fmt == ArtworkDiskFormat.PNG) 100 else 90
        bitmap.compress(compressFmt, quality, out)
        return putRaw(key, out.toByteArray(), bitmap.hasAlpha())
    }

    fun getBytes(key: String): ByteArray? {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        synchronized(memoryLock) {
            memoryLru[hashed]?.let { return it }
        }
        val file = findFileForHash(hashed) ?: return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        file.setLastModified(System.currentTimeMillis())
        synchronized(memoryLock) {
            memoryLru[hashed] = bytes
        }
        return bytes
    }

    fun peekImageBitmap(key: String): ImageBitmap? {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        synchronized(memoryLock) {
            return decodedLru[hashed]
        }
    }

    fun cacheImageBitmap(key: String, bitmap: ImageBitmap) {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        synchronized(memoryLock) {
            decodedLru[hashed] = bitmap
        }
    }

    fun getBitmap(key: String): Bitmap? {
        val bytes = getBytes(key) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    fun diskFormatForKey(key: String): ArtworkDiskFormat? {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        if (File(cacheDirectory, "$hashed.png").exists()) return ArtworkDiskFormat.PNG
        if (File(cacheDirectory, "$hashed.jpg").exists()) return ArtworkDiskFormat.JPEG
        return null
    }

    fun totalDiskBytes(): Long {
        val files = cacheDirectory.listFiles() ?: return 0L
        return files.filter { it.isFile }.sumOf { it.length() }
    }

    fun clear() {
        synchronized(memoryLock) {
            memoryLru.clear()
            decodedLru.clear()
        }
        cacheDirectory.listFiles()?.forEach { it.delete() }
    }

    private fun findFileForHash(hashed: String): File? {
        val png = File(cacheDirectory, "$hashed.png")
        if (png.exists()) return png
        val jpg = File(cacheDirectory, "$hashed.jpg")
        if (jpg.exists()) return jpg
        return null
    }

    private fun enforceDiskBudget() {
        val files = cacheDirectory.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxDiskBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }
}
