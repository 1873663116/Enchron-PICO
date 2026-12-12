package com.xiongzhipeng.enchron.designsystem

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val diskLock = Any()
    private var diskIndexInitialized = false
    private var trackedDiskBytes = 0L
    private val diskSizesByFilename = HashMap<String, Long>()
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
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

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
            decodedLru.remove(hashed)
        }
        val targetName = "$hashed.${fmt.extension}"
        val otherName = "$hashed.${if (fmt == ArtworkDiskFormat.PNG) "jpg" else "png"}"
        val target = File(cacheDirectory, targetName)
        synchronized(diskLock) {
            ensureDiskIndexLocked()
            if (diskSizesByFilename.containsKey(otherName)) {
                val other = File(cacheDirectory, otherName)
                if (!other.exists() || other.delete()) {
                    trackedDiskBytes = (trackedDiskBytes - (diskSizesByFilename.remove(otherName) ?: 0L)).coerceAtLeast(0L)
                }
            } else {
                val other = File(cacheDirectory, otherName)
                if (other.exists()) {
                    other.delete()
                }
            }
            target.writeBytes(rawBytes)
            val prevBytes = diskSizesByFilename.put(targetName, rawBytes.size.toLong()) ?: 0L
            trackedDiskBytes = (trackedDiskBytes - prevBytes + rawBytes.size.toLong()).coerceAtLeast(0L)
            if (trackedDiskBytes > maxDiskBytes) {
                evictToDiskBudgetLocked()
            }
        }
        _revision.value += 1L
        return target
    }

    fun putBitmap(key: String, bitmap: Bitmap): File {
        val fmt = ArtworkEncodingSelector.chooseFormat(bitmap.hasAlpha())
        val out = ByteArrayOutputStream()
        val compressFmt = if (fmt == ArtworkDiskFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val quality = if (fmt == ArtworkDiskFormat.PNG) 100 else 72
        bitmap.compress(compressFmt, quality, out)
        val file = putRaw(key, out.toByteArray(), bitmap.hasAlpha())
        val imageBitmap = runCatching { bitmap.asImageBitmap() }.getOrNull()
        if (imageBitmap != null) {
            cacheImageBitmap(key, imageBitmap)
            cacheImageBitmap(stampedFileUrl(file), imageBitmap)
        }
        return file
    }

    fun fileUrlIfPresent(key: String): String? {
        val hashed = ArtworkEncodingSelector.cacheKeyFor(key)
        val file = findFileForHash(hashed) ?: return null
        return stampedFileUrl(file)
    }

    private fun stampedFileUrl(file: File): String = "file://${file.absolutePath}#${file.lastModified()}"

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
        synchronized(diskLock) {
            ensureDiskIndexLocked()
            return trackedDiskBytes
        }
    }

    fun clear() {
        synchronized(memoryLock) {
            memoryLru.clear()
            decodedLru.clear()
        }
        synchronized(diskLock) {
            cacheDirectory.listFiles()?.forEach { it.delete() }
            diskSizesByFilename.clear()
            trackedDiskBytes = 0L
            diskIndexInitialized = true
        }
        _revision.value += 1L
    }

    private fun findFileForHash(hashed: String): File? {
        val png = File(cacheDirectory, "$hashed.png")
        if (png.exists()) return png
        val jpg = File(cacheDirectory, "$hashed.jpg")
        if (jpg.exists()) return jpg
        return null
    }

    private fun ensureDiskIndexLocked() {
        if (diskIndexInitialized) return
        diskSizesByFilename.clear()
        var sum = 0L
        cacheDirectory.listFiles()?.forEach { file ->
            if (file.isFile) {
                val len = file.length()
                diskSizesByFilename[file.name] = len
                sum += len
            }
        }
        trackedDiskBytes = sum
        diskIndexInitialized = true
    }

    private fun evictToDiskBudgetLocked() {
        val files = cacheDirectory.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        diskSizesByFilename.clear()
        for (file in files) {
            diskSizesByFilename[file.name] = file.length()
        }
        for (file in files) {
            if (total <= maxDiskBytes) break
            val len = diskSizesByFilename[file.name] ?: file.length()
            if (file.delete()) {
                total = (total - len).coerceAtLeast(0L)
                diskSizesByFilename.remove(file.name)
            }
        }
        trackedDiskBytes = total
    }
}
