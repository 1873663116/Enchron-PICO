package com.xiongzhipeng.enchron.mediasource

import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest

@Serializable
data class ContainerIndexDebugRange(
    val lowerBound: Long,
    val upperBoundExclusive: Long,
    val bytes: Long
)

@Serializable
data class ContainerIndexDebugEntry(
    val contentRevision: String,
    val digest: String,
    val bytes: Long,
    val contentLength: Long?,
    val ranges: List<ContainerIndexDebugRange>,
    val invalidFileCount: Int
)

@Serializable
data class ContainerIndexDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val cacheIdentity: String,
    val digest: String,
    val entryCount: Int,
    val entries: List<ContainerIndexDebugEntry>,
    val totalBytes: Long
) {
    companion object {
        const val SCHEMA_VALUE = "enchron.regression.container-index-state@1"

        fun create(cacheIdentity: String, digest: String, entries: List<ContainerIndexDebugEntry>): ContainerIndexDebugSnapshot =
            ContainerIndexDebugSnapshot(
                schema = SCHEMA_VALUE,
                cacheIdentity = cacheIdentity,
                digest = digest,
                entryCount = entries.size,
                entries = entries,
                totalBytes = entries.sumOf { it.bytes }
            )
    }
}

@Serializable
data class MediaByteStreamContainerIndexDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val scope: String,
    val contentRevision: String,
    val containerIndexFinished: Boolean,
    val cacheHitRanges: List<ContainerIndexDebugRange>,
    val sourceReadRanges: List<ContainerIndexDebugRange>,
    val recordedRanges: List<ContainerIndexDebugRange>
) {
    companion object {
        const val SCHEMA_VALUE = "enchron.regression.media-byte-stream-container-index-open@1"

        fun create(
            scope: String,
            contentRevision: String,
            containerIndexFinished: Boolean,
            cacheHitRanges: List<ContainerIndexDebugRange>,
            sourceReadRanges: List<ContainerIndexDebugRange>,
            recordedRanges: List<ContainerIndexDebugRange>
        ): MediaByteStreamContainerIndexDebugSnapshot = MediaByteStreamContainerIndexDebugSnapshot(
            schema = SCHEMA_VALUE,
            scope = scope,
            contentRevision = contentRevision,
            containerIndexFinished = containerIndexFinished,
            cacheHitRanges = sortRanges(cacheHitRanges),
            sourceReadRanges = sortRanges(sourceReadRanges),
            recordedRanges = sortRanges(recordedRanges)
        )

        private fun sortRanges(ranges: List<ContainerIndexDebugRange>): List<ContainerIndexDebugRange> =
            ranges.sortedWith(compareBy<ContainerIndexDebugRange>({ it.lowerBound }, { it.upperBoundExclusive }, { it.bytes }))
    }
}

internal class MediaByteStreamContainerIndexDebugState(val scope: String) {
    var contentRevision: String? = null
    var containerIndexFinished: Boolean = false
    val cacheHitRanges = ArrayList<ContainerIndexDebugRange>()
    val sourceReadRanges = ArrayList<ContainerIndexDebugRange>()
    val recordedRanges = ArrayList<ContainerIndexDebugRange>()

    fun configure(revision: ContentRevision?) {
        contentRevision = revision?.let { "sha256:${it.storageKey}" }
        containerIndexFinished = false
        cacheHitRanges.clear()
        sourceReadRanges.clear()
        recordedRanges.clear()
    }

    fun recordCacheHit(offset: Long, byteCount: Int) = appendRange(offset, byteCount, cacheHitRanges)
    fun recordSourceRead(offset: Long, byteCount: Int) = appendRange(offset, byteCount, sourceReadRanges)
    fun recordIndexWrite(offset: Long, byteCount: Int) = appendRange(offset, byteCount, recordedRanges)

    fun snapshot(): MediaByteStreamContainerIndexDebugSnapshot? {
        val rev = contentRevision ?: return null
        return MediaByteStreamContainerIndexDebugSnapshot.create(
            scope = scope,
            contentRevision = rev,
            containerIndexFinished = containerIndexFinished,
            cacheHitRanges = cacheHitRanges.toList(),
            sourceReadRanges = sourceReadRanges.toList(),
            recordedRanges = recordedRanges.toList()
        )
    }

    private fun appendRange(offset: Long, byteCount: Int, list: MutableList<ContainerIndexDebugRange>) {
        if (offset < 0L || byteCount <= 0) return
        val bytes = byteCount.toLong()
        if (offset > Long.MAX_VALUE - bytes) return
        list.add(ContainerIndexDebugRange(offset, offset + bytes, bytes))
    }
}

class ContainerIndexCache(
    private val rootDir: File = File(System.getProperty("java.io.tmpdir"), "enchron-container-indexes")
) {
    private val ioLock = Any()

    init {
        rootDir.mkdirs()
    }

    fun debugSnapshot(): ContainerIndexDebugSnapshot = synchronized(ioLock) {
        val candidates = rootDir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
        val entries = candidates.mapNotNull { directory ->
            val key = directory.name
            if (key.length != 64 || !key.all { it in '0'..'9' || it in 'a'..'f' } || !directory.isDirectory) {
                return@mapNotNull null
            }
            val files = collectRegularFiles(directory).sortedBy { it.path }
            val hasher = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            var contentLength: Long? = null
            val ranges = ArrayList<ContainerIndexDebugRange>()
            var invalidFileCount = 0
            for (file in files) {
                val data = runCatching { file.readBytes() }.getOrNull() ?: return@mapNotNull null
                val relativePath = file.relativeTo(directory).invariantSeparatorsPath
                hasher.update(relativePath.toByteArray(Charsets.UTF_8))
                hasher.update(0)
                hasher.update(data)
                hasher.update(0)
                bytes += data.size.toLong()
                if (relativePath == "length.txt") {
                    val parsed = String(data, Charsets.UTF_8).toLongOrNull()
                    if (parsed != null && parsed >= 0L) {
                        contentLength = parsed
                    } else {
                        invalidFileCount += 1
                    }
                    continue
                }
                if (file.extension == "bin") {
                    val parsed = parseRangeFilename(file.nameWithoutExtension)
                    if (parsed != null && parsed.second == data.size.toLong() && parsed.first <= Long.MAX_VALUE - parsed.second) {
                        ranges.add(ContainerIndexDebugRange(parsed.first, parsed.first + parsed.second, parsed.second))
                        continue
                    }
                }
                invalidFileCount += 1
            }
            ranges.sortWith(compareBy<ContainerIndexDebugRange>({ it.lowerBound }, { it.upperBoundExclusive }))
            val digestHex = hasher.digest().joinToString("") { "%02x".format(it) }
            ContainerIndexDebugEntry(
                contentRevision = "sha256:$key",
                digest = "sha256:$digestHex",
                bytes = bytes,
                contentLength = contentLength,
                ranges = ranges,
                invalidFileCount = invalidFileCount
            )
        }.sortedBy { it.contentRevision }

        val snapshotHasher = MessageDigest.getInstance("SHA-256")
        for (entry in entries) {
            snapshotHasher.update("${entry.contentRevision}\u0000${entry.digest}\u0000${entry.bytes}\n".toByteArray(Charsets.UTF_8))
        }
        val snapshotDigest = snapshotHasher.digest().joinToString("") { "%02x".format(it) }
        val canonicalRoot = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)
        ContainerIndexDebugSnapshot.create(
            cacheIdentity = "sha256:${sha256HexBytes(canonicalRoot.toByteArray(Charsets.UTF_8))}",
            digest = "sha256:$snapshotDigest",
            entries = entries
        )
    }

    fun diskUsageInBytes(): Long = synchronized(ioLock) {
        collectRegularFiles(rootDir).sumOf { it.length() }
    }

    fun clear() {
        synchronized(ioLock) {
            rootDir.deleteRecursively()
            rootDir.mkdirs()
        }
    }

    internal fun session(revision: ContentRevision): ContainerIndexSession =
        ContainerIndexSession(File(rootDir, revision.storageKey), ioLock)

    private fun collectRegularFiles(dir: File): List<File> {
        if (!dir.exists()) return emptyList()
        val result = ArrayList<File>()
        fun walk(current: File) {
            val children = current.listFiles() ?: return
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    result.add(child)
                }
            }
        }
        walk(dir)
        return result
    }

    companion object {
        val shared = ContainerIndexCache()

        internal fun parseRangeFilename(name: String): Pair<Long, Long>? {
            val parts = name.split('-')
            if (parts.size != 2) return null
            val offset = parts[0].toLongOrNull() ?: return null
            val length = parts[1].toLongOrNull() ?: return null
            if (offset < 0L || length <= 0L) return null
            return Pair(offset, length)
        }
    }
}

internal class ContainerIndexSession(
    private val directory: File,
    private val ioLock: Any
) {
    private data class StoredRange(val start: Long, val endExclusive: Long, val file: File)

    private val lock = Any()
    private val storedRanges = ArrayList<StoredRange>()
    private val pending = LinkedHashMap<Long, ByteArray>()
    private var authoritativeContentLength: Long? = null
    private var recordsReads = true

    init {
        val length = runCatching {
            File(directory, "length.txt").takeIf { it.exists() }?.readText(Charsets.UTF_8)?.toLongOrNull()
        }.getOrNull()
        authoritativeContentLength = length
        val files = directory.listFiles() ?: emptyArray()
        for (file in files) {
            if (!file.isFile || file.name == "length.txt" || file.extension != "bin") continue
            val parsed = ContainerIndexCache.parseRangeFilename(file.nameWithoutExtension) ?: continue
            if (isContainerIndexRange(parsed.first, parsed.second, length)) {
                storedRanges.add(StoredRange(parsed.first, parsed.first + parsed.second, file))
            }
        }
    }

    fun data(range: LongRange): Pair<ByteArray, Long?>? {
        if (range.isEmpty()) return null
        val endExclusive = range.last + 1L
        val cached = synchronized(lock) {
            val hit = storedRanges.firstOrNull { it.start <= range.first && it.endExclusive >= endExclusive }
            Pair(hit, authoritativeContentLength)
        }
        val stored = cached.first ?: return null
        val bytes = runCatching { stored.file.readBytes() }.getOrNull() ?: return null
        val lower = (range.first - stored.start).toInt()
        val upper = lower + (endExclusive - range.first).toInt()
        if (lower < 0 || upper > bytes.size) return null
        return Pair(bytes.copyOfRange(lower, upper), cached.second)
    }

    fun record(data: ByteArray, offset: Long, contentLength: Long?): Boolean = synchronized(lock) {
        if (!recordsReads || data.isEmpty()) return@synchronized false
        val effectiveLength = contentLength ?: authoritativeContentLength
        if (contentLength != null) {
            authoritativeContentLength = contentLength
        }
        if (!isContainerIndexRange(offset, data.size.toLong(), effectiveLength)) {
            return@synchronized false
        }
        pending[offset] = data
        true
    }

    fun finish() {
        val writes = synchronized(lock) {
            if (!recordsReads) return@synchronized emptyList<Pair<Long, ByteArray>>()
            recordsReads = false
            val copy = pending.entries.map { Pair(it.key, it.value) }
            pending.clear()
            copy
        }
        if (writes.isEmpty()) return
        synchronized(ioLock) {
            directory.mkdirs()
            for ((offset, data) in writes) {
                val target = File(directory, "$offset-${data.size}.bin")
                val tmp = File(directory, ".$offset-${data.size}.bin.tmp")
                runCatching {
                    tmp.writeBytes(data)
                    if (!tmp.renameTo(target)) {
                        target.writeBytes(data)
                        tmp.delete()
                    }
                }
            }
            val len = synchronized(lock) { authoritativeContentLength }
            if (len != null) {
                val target = File(directory, "length.txt")
                runCatching { target.writeText(len.toString(), Charsets.UTF_8) }
            }
        }
        val added = writes.map { (offset, data) ->
            StoredRange(offset, offset + data.size.toLong(), File(directory, "$offset-${data.size}.bin"))
        }
        synchronized(lock) {
            storedRanges.addAll(added)
        }
    }

    fun discard() {
        synchronized(lock) {
            recordsReads = false
            pending.clear()
        }
    }

    companion object {
        private const val BOUNDED_FILE_THRESHOLD_BYTES = 2L * 1_024L * 1_024L
        private const val BOUNDED_WINDOW_BYTES = 512L * 1_024L

        private fun isContainerIndexRange(offset: Long, byteCount: Long, contentLength: Long?): Boolean {
            if (contentLength == null || contentLength <= BOUNDED_FILE_THRESHOLD_BYTES) return true
            val end = offset + byteCount
            return offset < BOUNDED_WINDOW_BYTES || end > contentLength - BOUNDED_WINDOW_BYTES
        }
    }
}
