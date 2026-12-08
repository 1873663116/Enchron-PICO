package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.HttpRangeByteSource
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import com.xiongzhipeng.enchron.mediasource.ResilientMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.nativemedia.NativeSmb2Session
import kotlinx.serialization.Serializable
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

enum class FileSourceKind(val isPersistedSource: Boolean) {
    LOCAL_FOLDER(isPersistedSource = false),
    SMB(isPersistedSource = true),
    WEBDAV(isPersistedSource = true)
}

enum class FileSortKey {
    NAME,
    DATE_MODIFIED,
    SIZE
}

@Serializable
data class FileSourceConfig(
    val id: String,
    val kind: FileSourceKind,
    val displayName: String,
    val scheme: String = "file",
    val host: String = "",
    val port: Int = 0,
    val rootPath: String = "",
    val shareName: String = "",
    val username: String = ""
)

data class MediaFileEntry(
    val id: String,
    val sourceId: String,
    val sourceKind: FileSourceKind,
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isBluRayDisc: Boolean = false,
    val sizeBytes: Long = 0L,
    val modifiedEpochSec: Long = 0L,
    val sidecarSubtitles: List<String> = emptyList(),
    val contentUri: String? = null
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase()

    val isVideoFile: Boolean
        get() = !isDirectory && extension in VIDEO_EXTENSIONS

    val isSubtitleFile: Boolean
        get() = !isDirectory && extension in SUBTITLE_EXTENSIONS

    companion object {
        val VIDEO_EXTENSIONS: Set<String> = setOf(
            "mkv", "mp4", "m4v", "mov", "ts", "m2ts", "avi", "webm", "wmv", "flv", "mpg", "mpeg", "iso"
        )
        val SUBTITLE_EXTENSIONS: Set<String> = setOf("ass", "ssa", "srt", "vtt", "sub", "sup")
    }
}

object BluRayLibraryDetector {
    fun isBluRayIsoName(name: String): Boolean = name.lowercase().endsWith(".iso")

    fun isBluRayDirectory(directory: File): Boolean {
        if (!directory.isDirectory) return false
        val index = File(File(directory, "BDMV"), "index.bdmv")
        val backupIndex = File(File(File(directory, "BDMV"), "BACKUP"), "index.bdmv")
        return index.isFile || backupIndex.isFile
    }

    fun isBluRayChildListing(childNames: Collection<String>): Boolean {
        return childNames.any { it.equals("BDMV", ignoreCase = true) }
    }
}

object MediaFileEntrySorter {
    fun availableSortKeys(entries: List<MediaFileEntry>): List<FileSortKey> {
        val hasFiles = entries.any { !it.isDirectory }
        return if (hasFiles) {
            listOf(FileSortKey.NAME, FileSortKey.DATE_MODIFIED, FileSortKey.SIZE)
        } else {
            listOf(FileSortKey.NAME, FileSortKey.DATE_MODIFIED)
        }
    }

    fun sort(entries: List<MediaFileEntry>, sortKey: FileSortKey, ascending: Boolean = true): List<MediaFileEntry> {
        val comparator = Comparator<MediaFileEntry> { a, b ->
            if (a.isDirectory != b.isDirectory) {
                return@Comparator if (a.isDirectory) -1 else 1
            }
            val raw = when (sortKey) {
                FileSortKey.NAME -> NaturalMediaNameOrder.compare(a.name, b.name)
                FileSortKey.DATE_MODIFIED -> a.modifiedEpochSec.compareTo(b.modifiedEpochSec)
                FileSortKey.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
            }
            val effective = if (raw != 0) raw else NaturalMediaNameOrder.compare(a.name, b.name)
            if (ascending) effective else -effective
        }
        return entries.sortedWith(comparator)
    }
}

class LocalFileByteSource(
    private val file: File
) : MediaByteSource {
    private val cancelled = AtomicBoolean(false)
    private val raf = RandomAccessFile(file, "r")
    private val channel = raf.channel

    override val identifier: String = "local:${file.absolutePath}"
    override val declaredLength: Long = file.length()

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get() || offset < 0L || length <= 0) return -1
        if (offset >= declaredLength) return 0
        val wrap = ByteBuffer.wrap(buffer, bufferOffset, length)
        val n = channel.read(wrap, offset)
        return if (n < 0) 0 else n
    }

    override fun cancel() {
        cancelled.set(true)
    }

    override fun close() {
        cancelled.set(true)
        runCatching { channel.close() }
        runCatching { raf.close() }
    }
}

class LocalFileDataSourceAdapter(
    private val sourceId: String
) {
    fun listDirectory(path: String): List<MediaFileEntry> {
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val children = dir.listFiles()?.toList().orEmpty()
        val subtitleFiles = children.filter { it.isFile && it.extension.lowercase() in MediaFileEntry.SUBTITLE_EXTENSIONS }
        return children.mapNotNull { f ->
            if (f.name.startsWith(".")) return@mapNotNull null
            val isBluRay = if (f.isDirectory) {
                BluRayLibraryDetector.isBluRayDirectory(f)
            } else {
                BluRayLibraryDetector.isBluRayIsoName(f.name)
            }
            val stem = f.nameWithoutExtension
            val sidecars = if (f.isFile) {
                subtitleFiles
                    .filter { sub -> sub.nameWithoutExtension.startsWith(stem, ignoreCase = true) }
                    .map { it.absolutePath }
            } else {
                emptyList()
            }
            MediaFileEntry(
                id = "$sourceId:${f.absolutePath}",
                sourceId = sourceId,
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = f.name,
                path = f.absolutePath,
                isDirectory = f.isDirectory && !isBluRay,
                isBluRayDisc = isBluRay,
                sizeBytes = if (f.isFile) f.length() else 0L,
                modifiedEpochSec = f.lastModified() / 1000L,
                sidecarSubtitles = sidecars
            )
        }
    }

    fun openByteSource(path: String): MediaByteSource = LocalFileByteSource(File(path))
}

class SmbMediaByteSource(
    override val identifier: String,
    private val host: String,
    private val share: String,
    private val relativePath: String,
    private val username: String?,
    private val password: String?,
    private val domain: String? = null,
    private val port: Int = 445
) : MediaByteSource {
    private val cancelled = AtomicBoolean(false)
    private var session: NativeSmb2Session? = null
    private var fileHandle: Long = 0L
    private var fileSize: Long? = null

    init {
        val (s, err) = NativeSmb2Session.connectResult(host, share, username, password, domain, port)
        if (s == null) {
            throw IOException("Failed to connect to SMB share //$host:$port/$share: $err")
        }
        val opened = s.openFile(relativePath)
        if (opened == null) {
            s.close()
            throw IOException("Failed to open SMB file $relativePath")
        }
        session = s
        fileHandle = opened.fileHandle
        fileSize = opened.size.takeIf { it >= 0L }
    }

    override val declaredLength: Long?
        get() = fileSize

    @Synchronized
    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get()) return -1
        val s = session ?: return -1
        if (bufferOffset == 0) {
            return s.preadFile(fileHandle, offset, buffer, length)
        }
        val tmp = ByteArray(length)
        val n = s.preadFile(fileHandle, offset, tmp, length)
        if (n > 0) {
            System.arraycopy(tmp, 0, buffer, bufferOffset, n)
        }
        return n
    }

    override fun cancel() {
        cancelled.set(true)
    }

    @Synchronized
    override fun close() {
        cancelled.set(true)
        val s = session
        session = null
        if (s != null) {
            if (fileHandle != 0L) {
                s.closeFile(fileHandle)
                fileHandle = 0L
            }
            s.close()
        }
    }
}

class SmbDataSourceAdapter(
    private val sourceId: String,
    private val host: String,
    private val share: String,
    private val username: String?,
    private val password: String?,
    private val domain: String? = null,
    private val port: Int = 445
) {
    fun listShares(): List<String> {
        val res = NativeSmb2Session.listShares(host, username, password, domain, port)
        if (!res.ok) {
            throw IOException(res.error.ifBlank { "SMB share enumeration failed for $host:$port" })
        }
        return res.shares.filterNot { it.endsWith("$") }
    }

    fun listDirectory(relativePath: String): List<MediaFileEntry> {
        val (session, connectError) = NativeSmb2Session.connectResult(host, share, username, password, domain, port)
        if (session == null) {
            throw IOException(connectError)
        }
        return session.use { s ->
            val listing = s.listDirectory(relativePath)
            if (!listing.ok) {
                throw IOException(listing.error.ifBlank { "SMB directory listing failed for //$host:$port/$share/$relativePath" })
            }
            val prefix = relativePath.trim('/')
            listing.entries.map { ent ->
                val childPath = if (prefix.isEmpty()) ent.name else "$prefix/${ent.name}"
                MediaFileEntry(
                    id = "$sourceId:$share/$childPath",
                    sourceId = sourceId,
                    sourceKind = FileSourceKind.SMB,
                    name = ent.name,
                    path = childPath,
                    isDirectory = ent.isDirectory,
                    isBluRayDisc = !ent.isDirectory && BluRayLibraryDetector.isBluRayIsoName(ent.name),
                    sizeBytes = ent.size,
                    modifiedEpochSec = ent.mtimeSec
                )
            }
        }
    }

    fun openByteSource(relativePath: String): MediaByteSource {
        val raw = SmbMediaByteSource(
            identifier = "smb://$host:$port/$share/$relativePath",
            host = host,
            share = share,
            relativePath = relativePath,
            username = username,
            password = password,
            domain = domain,
            port = port
        )
        return ResilientMediaByteSource(raw)
    }
}

class WebDavDataSourceAdapter(
    private val sourceId: String,
    private val baseUrl: String,
    private val username: String? = null,
    private val password: String? = null,
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null
) {
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/') + "/"

    private fun resolveClient(): OkHttpClient {
        if (customClient != null) return customClient
        val uri = URI(normalizedBaseUrl)
        val decision = cleartextPolicy.decision(uri.scheme.orEmpty(), uri.host.orEmpty())
        if (decision is CleartextDecision.AskBeforeSending) {
            throw IOException("Cleartext exposure requires user confirmation for ${decision.host}")
        }
        return trustPolicy.buildOkHttpClient(uri.host.orEmpty())
    }

    private fun authHeaders(): Map<String, String> {
        if (username.isNullOrBlank()) return emptyMap()
        return mapOf("Authorization" to Credentials.basic(username, password.orEmpty(), Charsets.UTF_8))
    }

    fun listDirectory(relativePath: String): List<MediaFileEntry> {
        val client = resolveClient()
        val relClean = relativePath.trim('/')
        val collectionUrl = if (relClean.isEmpty()) {
            normalizedBaseUrl
        } else {
            "$normalizedBaseUrl${encodePathSegments(relClean)}/"
        }
        if (relClean.isEmpty()) {
            return executePropfind(client, collectionUrl, relClean)
        }
        val firstAttempt = runCatching { executePropfind(client, collectionUrl, relClean) }
        val firstEntries = firstAttempt.getOrNull()
        if (firstEntries != null && firstEntries.isNotEmpty()) {
            return firstEntries
        }
        val noSlashUrl = collectionUrl.trimEnd('/')
        return runCatching { executePropfind(client, noSlashUrl, relClean) }.getOrElse { fallbackErr ->
            if (firstAttempt.isSuccess) {
                firstEntries.orEmpty()
            } else {
                throw firstAttempt.exceptionOrNull() ?: fallbackErr
            }
        }
    }

    fun openByteSource(relativePath: String, knownLength: Long? = null): MediaByteSource {
        val client = resolveClient()
        val relClean = relativePath.trim('/')
        val url = "$normalizedBaseUrl${encodePathSegments(relClean)}"
        val raw = HttpRangeByteSource(
            identifier = "webdav:$sourceId/$relClean",
            url = url,
            client = client,
            headers = authHeaders(),
            knownLength = knownLength
        )
        return ResilientMediaByteSource(raw)
    }

    private fun executePropfind(client: OkHttpClient, targetUrl: String, relParent: String): List<MediaFileEntry> {
        val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .method("PROPFIND", body)
            .header("Depth", "1")
        authHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        val xml = client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 207) {
                throw IOException("WebDAV PROPFIND failed: HTTP ${resp.code} ${resp.message.trim()} ($targetUrl)".trim())
            }
            resp.body?.string().orEmpty()
        }
        return parsePropfindXml(xml, targetUrl, relParent)
    }

    private fun parsePropfindXml(xml: String, requestedUrl: String, relParent: String): List<MediaFileEntry> {
        val requestedPath = URI(requestedUrl).rawPath.trimEnd('/')
        val basePath = URI(normalizedBaseUrl).rawPath.trimEnd('/')
        val responseRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?response\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?response>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val hrefRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?href\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?href>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val sizeRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?getcontentlength\b[^>]*>(\d+)</(?:[a-zA-Z0-9_-]+:)?getcontentlength>""", RegexOption.IGNORE_CASE)
        val collectionRegex = Regex("""<(?:[a-zA-Z0-9_-]+:)?collection\b""", RegexOption.IGNORE_CASE)

        val out = mutableListOf<MediaFileEntry>()
        for (match in responseRegex.findAll(xml)) {
            val block = match.groupValues[1]
            val rawHref = hrefRegex.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val hrefPath = runCatching { URI(rawHref).rawPath }.getOrDefault(rawHref).trimEnd('/')
            if (hrefPath == requestedPath) continue
            val decodedPath = URLDecoder.decode(hrefPath, "UTF-8")
            val name = decodedPath.substringAfterLast('/').trim()
            if (name.isEmpty()) continue
            val isDir = collectionRegex.containsMatchIn(block) || rawHref.endsWith("/")
            val size = sizeRegex.find(block)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val relPath = decodedPath.removePrefix(URLDecoder.decode(basePath, "UTF-8")).trim('/')
            val effectiveRel = relPath.ifEmpty { if (relParent.isEmpty()) name else "$relParent/$name" }
            out.add(
                MediaFileEntry(
                    id = "$sourceId:$effectiveRel",
                    sourceId = sourceId,
                    sourceKind = FileSourceKind.WEBDAV,
                    name = name,
                    path = effectiveRel,
                    isDirectory = isDir,
                    isBluRayDisc = !isDir && BluRayLibraryDetector.isBluRayIsoName(name),
                    sizeBytes = size
                )
            )
        }
        return out
    }

    private fun encodePathSegments(relPath: String): String {
        return relPath.split("/")
            .filter { it.isNotEmpty() }
            .joinToString("/") { seg ->
                URI(null, null, "/$seg", null).rawPath.removePrefix("/")
            }
    }

    companion object {
        private const val PROPFIND_BODY: String =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>"""
    }
}
