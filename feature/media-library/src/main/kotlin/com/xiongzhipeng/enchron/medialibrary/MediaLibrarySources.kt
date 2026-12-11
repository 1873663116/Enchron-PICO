package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.BufferedMediaByteSource
import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.CredentialStore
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
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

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
    val contentUri: String? = null,
    val remoteEntityTag: String? = null,
    val modifiedEpochSecNullable: Long? = modifiedEpochSec.takeIf { it > 0L }
) {
    val extension: String
        get() = extensionOfName(name)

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
    fun isBluRayIsoName(name: String): Boolean = name.lowercase(Locale.US).endsWith(".iso")

    fun isBluRayDirectory(directory: File): Boolean {
        return bluRayDiscRoot(directory) != null
    }

    fun bluRayDiscRoot(directory: File): File? {
        if (!directory.isDirectory) return null
        val bdmvDir = if (directory.name.equals("BDMV", ignoreCase = true)) {
            directory
        } else {
            directory.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("BDMV", ignoreCase = true) }
                ?: return null
        }
        val names = bdmvDir.list()?.toList().orEmpty()
        if (names.any { it.equals("index.bdmv", ignoreCase = true) }) {
            return directory
        }
        val backupIndex = File(File(bdmvDir, "BACKUP"), "index.bdmv")
        return if (backupIndex.isFile) directory else null
    }

    fun isBluRayChildListing(childNames: Collection<String>): Boolean {
        return childNames.any { it.equals("BDMV", ignoreCase = true) }
    }
}

object MediaFileEntrySorter {
    fun availability(entries: List<MediaFileEntry>): SortKeyAvailability {
        val filesCount = entries.count { !it.isDirectory }
        val datedFoldersCount = entries.count { it.isDirectory && it.modifiedEpochSecNullable != null }
        return SortKeyAvailability(
            datedItemCount = filesCount + datedFoldersCount,
            sizedItemCount = filesCount
        )
    }

    fun availableSortKeys(entries: List<MediaFileEntry>): List<FileSortKey> {
        val avail = availability(entries)
        return buildList {
            add(FileSortKey.NAME)
            if (avail.canOrder(FileSortKey.DATE_MODIFIED)) add(FileSortKey.DATE_MODIFIED)
            if (avail.canOrder(FileSortKey.SIZE)) add(FileSortKey.SIZE)
        }
    }

    fun sort(entries: List<MediaFileEntry>, sortKey: FileSortKey, ascending: Boolean = true): List<MediaFileEntry> {
        val folders = entries.filter { it.isDirectory }
        val files = entries.filterNot { it.isDirectory }
        val sortedFolders = sortFolders(folders, sortKey, ascending)
        val sortedFiles = sortFiles(files, sortKey, ascending)
        return sortedFolders + sortedFiles
    }

    private fun sortFolders(folders: List<MediaFileEntry>, sortKey: FileSortKey, ascending: Boolean): List<MediaFileEntry> {
        val byName = folders.sortedWith(Comparator { a, b -> NaturalMediaNameOrder.compare(a.name, b.name) })
        if (sortKey == FileSortKey.DATE_MODIFIED) {
            return MediaSortCriteria.dated(byName, ascending) { it.modifiedEpochSecNullable }
        }
        return if (ascending) byName else byName.reversed()
    }

    private fun sortFiles(files: List<MediaFileEntry>, sortKey: FileSortKey, ascending: Boolean): List<MediaFileEntry> {
        val comparator = Comparator<MediaFileEntry> { a, b ->
            val raw = when (sortKey) {
                FileSortKey.NAME -> NaturalMediaNameOrder.compare(a.name, b.name)
                FileSortKey.DATE_MODIFIED -> a.modifiedEpochSec.compareTo(b.modifiedEpochSec)
                FileSortKey.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
            }
            if (raw != 0) {
                if (ascending) raw else -raw
            } else {
                NaturalMediaNameOrder.compare(a.name, b.name)
            }
        }
        return files.sortedWith(comparator)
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

enum class LocalDataSourceError {
    NOT_CONNECTED,
    UNSUPPORTED_SOURCE_TYPE,
    FILE_NOT_PLAYABLE,
    ITEM_NOT_REACHABLE
}

class LocalDataSourceException(val error: LocalDataSourceError) : Exception(error.name)

fun interface LocalDirectoryLister {
    fun listFiles(directory: File): List<File>
}

class LocalFileDataSourceAdapter(
    private val sourceId: String = UUID.randomUUID().toString(),
    private val filter: MediaFileFilter = MediaFileFilter.playable,
    private val directoryLister: LocalDirectoryLister = LocalDirectoryLister { dir -> dir.listFiles()?.toList().orEmpty() }
) : MediaLibraryFileSource {
    override var ownerDataSourceId: String = sourceId
    private var rootDirectory: File? = null

    override var connectionStatus: SourceConnectionStatus = SourceConnectionStatus.DISCONNECTED
        private set

    override suspend fun connect(info: RemoteConnectionInfo) {
        if (info.sourceType != FileSourceKind.LOCAL_FOLDER) {
            throw LocalDataSourceException(LocalDataSourceError.UNSUPPORTED_SOURCE_TYPE)
        }
        connectionStatus = SourceConnectionStatus.CONNECTING
        val target = info.rootPath.ifEmpty { "/" }
        rootDirectory = File(target).canonicalFile
        connectionStatus = SourceConnectionStatus.CONNECTED
    }

    override fun disconnect() {
        rootDirectory = null
        connectionStatus = SourceConnectionStatus.DISCONNECTED
    }

    override suspend fun listDirectorySinglePass(path: String): DirectoryListingResult {
        val dir = resolveConnectedDirectory(path)
        val children = directoryLister.listFiles(dir)
        val files = mutableListOf<MediaFileEntry>()
        val folders = mutableListOf<MediaFileEntry>()
        for (f in children) {
            if (f.name.startsWith(".")) continue
            val mtimeSec = f.lastModified() / 1000L
            if (f.isDirectory) {
                folders.add(
                    MediaFileEntry(
                        id = "${ownerDataSourceId.lowercase()}:${f.absolutePath}",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.LOCAL_FOLDER,
                        name = f.name,
                        path = f.absolutePath,
                        isDirectory = true,
                        isBluRayDisc = false,
                        sizeBytes = 0L,
                        modifiedEpochSec = mtimeSec,
                        modifiedEpochSecNullable = mtimeSec
                    )
                )
            } else if (f.isFile && filter.matchesName(f.name)) {
                files.add(
                    MediaFileEntry(
                        id = "$ownerDataSourceId:${f.absolutePath}",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.LOCAL_FOLDER,
                        name = f.name,
                        path = f.absolutePath,
                        isDirectory = false,
                        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(f.name),
                        sizeBytes = f.length(),
                        modifiedEpochSec = mtimeSec,
                        modifiedEpochSecNullable = mtimeSec
                    )
                )
            }
        }
        return DirectoryListingResult(files = files, folders = folders)
    }

    override suspend fun listContents(path: String): List<MediaFileEntry> {
        val dir = resolveConnectedDirectory(path)
        return loadFilteredFiles(dir, filter)
    }

    override suspend fun listSubtitleFiles(path: String): List<MediaFileEntry> {
        val dir = resolveConnectedDirectory(path)
        return loadFilteredFiles(dir, MediaFileFilter.externalSubtitles)
    }

    override suspend fun listFolders(path: String): List<MediaFileEntry> {
        val dir = resolveConnectedDirectory(path)
        return directoryLister.listFiles(dir).mapNotNull { f ->
            if (f.name.startsWith(".") || !f.isDirectory) return@mapNotNull null
            val mtimeSec = f.lastModified() / 1000L
            MediaFileEntry(
                id = "${ownerDataSourceId.lowercase()}:${f.absolutePath}",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = f.name,
                path = f.absolutePath,
                isDirectory = true,
                sizeBytes = 0L,
                modifiedEpochSec = mtimeSec,
                modifiedEpochSecNullable = mtimeSec
            )
        }
    }

    override suspend fun resolvePlayableUrl(entry: MediaFileEntry): String {
        if (!filter.matchesName(entry.name)) {
            throw LocalDataSourceException(LocalDataSourceError.FILE_NOT_PLAYABLE)
        }
        val file = File(entry.path)
        if (!file.exists()) {
            throw LocalDataSourceException(LocalDataSourceError.ITEM_NOT_REACHABLE)
        }
        return file.canonicalPath
    }

    fun listDirectory(path: String): List<MediaFileEntry> {
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val children = directoryLister.listFiles(dir)
        val subtitleEntries = children
            .filter { it.isFile && !it.name.startsWith(".") && MediaFileFilter.externalSubtitles.matchesName(it.name) }
            .map { sub ->
                MediaFileEntry(
                    id = "$ownerDataSourceId:${sub.absolutePath}",
                    sourceId = ownerDataSourceId,
                    sourceKind = FileSourceKind.LOCAL_FOLDER,
                    name = sub.name,
                    path = sub.absolutePath,
                    isDirectory = false,
                    sizeBytes = sub.length(),
                    modifiedEpochSec = sub.lastModified() / 1000L
                )
            }
        return children.mapNotNull { f ->
            if (f.name.startsWith(".")) return@mapNotNull null
            val isBluRay = if (f.isDirectory) {
                BluRayLibraryDetector.isBluRayDirectory(f)
            } else {
                BluRayLibraryDetector.isBluRayIsoName(f.name)
            }
            val sidecars = if (f.isFile && !MediaFileFilter.externalSubtitles.matchesName(f.name)) {
                ExternalSubtitleAssociation.matching(f.name, subtitleEntries).map { it.path }
            } else {
                emptyList()
            }
            val mtimeSec = f.lastModified() / 1000L
            MediaFileEntry(
                id = "$ownerDataSourceId:${f.absolutePath}",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = f.name,
                path = f.absolutePath,
                isDirectory = f.isDirectory && !isBluRay,
                isBluRayDisc = isBluRay,
                sizeBytes = if (f.isFile) f.length() else 0L,
                modifiedEpochSec = mtimeSec,
                sidecarSubtitles = sidecars,
                modifiedEpochSecNullable = mtimeSec.takeIf { it > 0L }
            )
        }
    }

    fun openByteSource(path: String): MediaByteSource = LocalFileByteSource(File(path))

    private fun resolveConnectedDirectory(path: String): File {
        val root = rootDirectory
        if (connectionStatus.status != ConnectionStatus.CONNECTED || root == null) {
            throw LocalDataSourceException(LocalDataSourceError.NOT_CONNECTED)
        }
        val candidate = when {
            path.isEmpty() || path == "." -> root
            path.startsWith("/") -> File(path)
            else -> File(root, path)
        }
        return candidate.canonicalFile
    }

    private fun loadFilteredFiles(dir: File, activeFilter: MediaFileFilter): List<MediaFileEntry> {
        return directoryLister.listFiles(dir).mapNotNull { f ->
            if (f.name.startsWith(".") || !f.isFile || !activeFilter.matchesName(f.name)) return@mapNotNull null
            val mtimeSec = f.lastModified() / 1000L
            MediaFileEntry(
                id = "$ownerDataSourceId:${f.absolutePath}",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = f.name,
                path = f.absolutePath,
                isDirectory = false,
                isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(f.name),
                sizeBytes = f.length(),
                modifiedEpochSec = mtimeSec,
                modifiedEpochSecNullable = mtimeSec
            )
        }
    }
}

sealed class SmbError(override val message: String) : Exception(message) {
    class NotConnected : SmbError("SMB data source is not connected.")
    class InvalidConnectionInfo : SmbError("Invalid SMB connection information.")
    class AuthenticationFailed : SmbError("SMB authentication failed. Check username and password.")
    class NoShareSelected : SmbError("No SMB share selected. Please select a share first.")
    class NetworkFailed(reason: String) : SmbError("SMB network failed: $reason")
    class ProtocolFailed(reason: String) : SmbError("SMB protocol failed: $reason")
    class StreamingFailed(reason: String) : SmbError("SMB playback stream failed: $reason")
}

data class SmbSessionIdentity(
    val host: String,
    val port: Int,
    val username: String,
    val secretFingerprint: String
) {
    companion object {
        fun fingerprint(secret: String): String {
            return sha256HexBytes(secret.toByteArray(Charsets.UTF_8))
        }
    }
}

data class SmbSession(
    val identity: SmbSessionIdentity,
    val serverUrl: String,
    val username: String,
    val password: String
)

data class SmbShareInfo(
    val name: String,
    val comment: String = ""
)

data class SmbDirectoryItem(
    val name: String,
    val isDirectory: Boolean,
    val sizeInBytes: Long = 0L,
    val modifiedEpochSec: Long = 0L
)

interface SmbConnectionProviding {
    suspend fun listShares(): List<SmbShareInfo>
    suspend fun connectShare(name: String)
    suspend fun directoryItems(atPath: String): List<SmbDirectoryItem>
    suspend fun directoryItems(shareName: String, atPath: String): List<SmbDirectoryItem>
    suspend fun contentLength(shareName: String, path: String): Long
    suspend fun contents(shareName: String, atPath: String, startInclusive: Long, endExclusive: Long): ByteArray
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
    private val sourceId: String = UUID.randomUUID().toString(),
    private val host: String = "",
    private val share: String = "",
    private val username: String? = null,
    private val password: String? = null,
    private val domain: String? = null,
    private val port: Int = 445,
    private val credentialStore: CredentialStore? = null,
    private val connectionFactory: ((SmbSession) -> SmbConnectionProviding)? = null
) : MediaLibraryFileSource {
    override var ownerDataSourceId: String = sourceId
    private val filter = MediaFileFilter.playable
    private val stateLock = Any()
    private var serverConnection: SmbConnectionProviding? = null
    private var initialShares: List<String>? = null
    private var currentConnectionInfo: RemoteConnectionInfo? = null
    private var connectedShareName: String? = null

    override var connectionStatus: SourceConnectionStatus = SourceConnectionStatus.DISCONNECTED
        private set

    fun resolveSession(info: RemoteConnectionInfo): SmbSession {
        val cleanHost = info.host?.trim().orEmpty()
        if (cleanHost.isEmpty()) throw SmbError.InvalidConnectionInfo()
        val resolvedPort = info.port ?: 445
        var resolvedUser = info.username?.takeIf { it.isNotEmpty() } ?: "guest"
        var resolvedPass = ""
        val stored = credentialStore?.get(info.credentialSourceId)
            ?: credentialStore?.get(info.legacyCredentialSourceId)
        if (stored != null) {
            resolvedUser = stored.username.ifEmpty { "guest" }
            resolvedPass = stored.password
        }
        return SmbSession(
            identity = SmbSessionIdentity(
                host = cleanHost.lowercase(Locale.US),
                port = resolvedPort,
                username = resolvedUser,
                secretFingerprint = SmbSessionIdentity.fingerprint(resolvedPass)
            ),
            serverUrl = "smb://$cleanHost:$resolvedPort",
            username = resolvedUser,
            password = resolvedPass
        )
    }

    override suspend fun connect(info: RemoteConnectionInfo) {
        connectionStatus = SourceConnectionStatus.CONNECTING
        try {
            val session = resolveSession(info)
            val factory = connectionFactory ?: throw SmbError.ProtocolFailed("No SMB connection provider configured.")
            val connection = factory(session)
            val shares = filterShares(connection.listShares().map { it.name })
            serverConnection = connection
            synchronized(stateLock) { initialShares = shares }
            currentConnectionInfo = info
            connectionStatus = SourceConnectionStatus.CONNECTED
        } catch (err: Throwable) {
            disconnect()
            val failure = connectionFailure(classify(err))
            connectionStatus = SourceConnectionStatus.failed(failure)
            throw RemoteConnectionFailureException(failure)
        }
    }

    override fun disconnect() {
        serverConnection = null
        currentConnectionInfo = null
        connectedShareName = null
        synchronized(stateLock) { initialShares = null }
        connectionStatus = SourceConnectionStatus.DISCONNECTED
    }

    override suspend fun listDirectorySinglePass(path: String): DirectoryListingResult {
        val connection = serverConnection ?: throw SmbError.NotConnected()
        if (currentConnectionInfo == null) throw SmbError.NotConnected()
        if (normalizeAbsolutePath(path) == "/") {
            val cached = synchronized(stateLock) {
                val value = initialShares
                initialShares = null
                value
            }
            val shares = cached ?: filterShares(connection.listShares().map { it.name })
            val folders = shares.map { shareName ->
                val folderPath = "/$shareName"
                MediaFileEntry(
                    id = "${ownerDataSourceId.lowercase()}:$folderPath",
                    sourceId = ownerDataSourceId,
                    sourceKind = FileSourceKind.SMB,
                    name = shareName,
                    path = folderPath,
                    isDirectory = true,
                    modifiedEpochSec = 0L,
                    modifiedEpochSecNullable = null
                )
            }
            return DirectoryListingResult(files = emptyList(), folders = folders)
        }
        val smbPath = prepareShare(connection, path)
        val items = connection.directoryItems(smbPath)
        val files = mutableListOf<MediaFileEntry>()
        val folders = mutableListOf<MediaFileEntry>()
        for (item in items) {
            if (item.isDirectory) {
                if (item.name == "." || item.name == "..") continue
                val folderPath = childPath(item.name, path)
                folders.add(
                    MediaFileEntry(
                        id = "${ownerDataSourceId.lowercase()}:$folderPath",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.SMB,
                        name = item.name,
                        path = folderPath,
                        isDirectory = true,
                        modifiedEpochSec = item.modifiedEpochSec,
                        modifiedEpochSecNullable = item.modifiedEpochSec.takeIf { it > 0L }
                    )
                )
            } else {
                val fullPath = childPath(item.name, path)
                if (!filter.matchesName(item.name)) continue
                files.add(
                    MediaFileEntry(
                        id = "$ownerDataSourceId:$fullPath",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.SMB,
                        name = item.name,
                        path = fullPath,
                        isDirectory = false,
                        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(item.name),
                        sizeBytes = item.sizeInBytes,
                        modifiedEpochSec = item.modifiedEpochSec,
                        modifiedEpochSecNullable = item.modifiedEpochSec.takeIf { it > 0L }
                    )
                )
            }
        }
        return DirectoryListingResult(files = files, folders = folders)
    }

    override suspend fun listContents(path: String): List<MediaFileEntry> {
        return listFilesWithFilter(path, filter)
    }

    override suspend fun listSubtitleFiles(path: String): List<MediaFileEntry> {
        return listFilesWithFilter(path, MediaFileFilter.externalSubtitles)
    }

    override suspend fun listFolders(path: String): List<MediaFileEntry> {
        val connection = serverConnection ?: throw SmbError.NotConnected()
        if (currentConnectionInfo == null) throw SmbError.NotConnected()
        if (normalizeAbsolutePath(path) == "/") {
            return filterShares(connection.listShares().map { it.name }).map { shareName ->
                val folderPath = "/$shareName"
                MediaFileEntry(
                    id = "${ownerDataSourceId.lowercase()}:$folderPath",
                    sourceId = ownerDataSourceId,
                    sourceKind = FileSourceKind.SMB,
                    name = shareName,
                    path = folderPath,
                    isDirectory = true,
                    modifiedEpochSec = 0L,
                    modifiedEpochSecNullable = null
                )
            }
        }
        val smbPath = prepareShare(connection, path)
        return connection.directoryItems(smbPath).mapNotNull { item ->
            if (!item.isDirectory || item.name == "." || item.name == "..") return@mapNotNull null
            val folderPath = childPath(item.name, path)
            MediaFileEntry(
                id = "${ownerDataSourceId.lowercase()}:$folderPath",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.SMB,
                name = item.name,
                path = folderPath,
                isDirectory = true,
                modifiedEpochSec = item.modifiedEpochSec,
                modifiedEpochSecNullable = item.modifiedEpochSec.takeIf { it > 0L }
            )
        }
    }

    override suspend fun resolvePlayableUrl(entry: MediaFileEntry): String = entry.path

    private suspend fun listFilesWithFilter(path: String, fileFilter: MediaFileFilter): List<MediaFileEntry> {
        val connection = serverConnection ?: throw SmbError.NotConnected()
        if (normalizeAbsolutePath(path) == "/") return emptyList()
        val smbPath = prepareShare(connection, path)
        return connection.directoryItems(smbPath).mapNotNull { item ->
            if (item.isDirectory || !fileFilter.matchesName(item.name)) return@mapNotNull null
            val fullPath = childPath(item.name, path)
            MediaFileEntry(
                id = "$ownerDataSourceId:$fullPath",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.SMB,
                name = item.name,
                path = fullPath,
                isDirectory = false,
                isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(item.name),
                sizeBytes = item.sizeInBytes,
                modifiedEpochSec = item.modifiedEpochSec,
                modifiedEpochSecNullable = item.modifiedEpochSec.takeIf { it > 0L }
            )
        }
    }

    private suspend fun prepareShare(connection: SmbConnectionProviding, path: String): String {
        val (shareName, relativePath) = shareAndRelativePath(path) ?: throw SmbError.NoShareSelected()
        connection.connectShare(shareName)
        connectedShareName = shareName
        return relativePath
    }

    fun listShares(): List<String> {
        val res = NativeSmb2Session.listShares(host, username, password, domain, port)
        if (!res.ok) {
            throw IOException(res.error.ifBlank { "SMB share enumeration failed for $host:$port" })
        }
        return filterShares(res.shares)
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
            listing.entries.mapNotNull { ent ->
                if (ent.isDirectory && (ent.name == "." || ent.name == "..")) return@mapNotNull null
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
                    modifiedEpochSec = ent.mtimeSec,
                    modifiedEpochSecNullable = ent.mtimeSec.takeIf { it > 0L }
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
        return BufferedMediaByteSource(ResilientMediaByteSource(raw), maxConcurrentReads = 1)
    }

    companion object {
        fun filterShares(shares: Collection<String>): List<String> {
            return shares.filterNot { it.endsWith("$") }.sorted()
        }

        fun normalizeAbsolutePath(path: String): String {
            val trimmed = path.trim()
            if (trimmed.isEmpty()) return "/"
            val leading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
            return if (leading.length > 1 && leading.endsWith("/")) leading.dropLast(1) else leading
        }

        fun shareAndRelativePath(path: String): Pair<String, String>? {
            val components = normalizeAbsolutePath(path).split('/').filter { it.isNotEmpty() }
            val shareName = components.firstOrNull() ?: return null
            val remainder = components.drop(1).joinToString("/")
            return shareName to if (remainder.isEmpty()) "/" else "/$remainder"
        }

        fun shareRelativePath(path: String, rootPath: String): String {
            val normalizedPath = normalizeAbsolutePath(path)
            val shareName = normalizeAbsolutePath(rootPath).split('/').firstOrNull { it.isNotEmpty() }
                ?: return normalizedPath
            val prefix = "/$shareName"
            if (normalizedPath != prefix && !normalizedPath.startsWith("$prefix/")) return normalizedPath
            val relative = normalizedPath.removePrefix(prefix)
            return relative.ifEmpty { "/" }
        }

        fun childPath(name: String, parentPath: String): String {
            val parent = normalizeAbsolutePath(parentPath)
            return if (parent == "/") "/$name" else "$parent/$name"
        }

        fun connectionFailure(error: SmbError): RemoteConnectionFailure {
            return when (error) {
                is SmbError.AuthenticationFailed -> RemoteConnectionFailure.CREDENTIALS_REJECTED
                is SmbError.InvalidConnectionInfo -> RemoteConnectionFailure.INVALID_ADDRESS
                is SmbError.NotConnected,
                is SmbError.NetworkFailed,
                is SmbError.ProtocolFailed,
                is SmbError.StreamingFailed,
                is SmbError.NoShareSelected -> RemoteConnectionFailure.SERVER_UNREACHABLE
            }
        }

        private fun classify(error: Throwable): SmbError {
            if (error is SmbError) return error
            val reason = error.message.orEmpty()
            val lower = reason.lowercase(Locale.US)
            if (lower.contains("auth") || lower.contains("logon") || lower.contains("login") || lower.contains("access denied")) {
                return SmbError.AuthenticationFailed()
            }
            if (lower.contains("network") || lower.contains("timed out") || lower.contains("host") || lower.contains("connect")) {
                return SmbError.NetworkFailed(reason)
            }
            return SmbError.ProtocolFailed(reason)
        }
    }
}

sealed class WebDavError(override val message: String) : Exception(message) {
    class InvalidConnectionInfo : WebDavError("Invalid WebDAV connection information.")
    class NotConnected : WebDavError("WebDAV data source is not connected.")
    class InvalidResponse : WebDavError("WebDAV server returned an invalid response.")
    class MalformedResponse : WebDavError("WebDAV server returned malformed XML.")
    class RequestFailed(val statusCode: Int) : WebDavError("WebDAV request failed with HTTP status $statusCode.")
    class StreamingFailed(reason: String) : WebDavError("WebDAV playback stream failed: $reason")
}

internal data class PropfindResponseItem(
    val href: String?,
    val contentLength: Long?,
    val lastModified: String?,
    val entityTag: String?,
    val isCollection: Boolean
)

internal object WebDavPropfindParser {
    fun parse(xml: String): List<PropfindResponseItem> {
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val handler = Handler()
        val parser = factory.newSAXParser()
        try {
            parser.parse(InputSource(xml.reader()), handler)
        } catch (_: Throwable) {
            throw WebDavError.MalformedResponse()
        }
        return handler.responses
    }

    private class Handler : DefaultHandler() {
        private data class MutableResponse(
            var href: String? = null,
            var contentLength: Long? = null,
            var lastModified: String? = null,
            var entityTag: String? = null,
            var isCollection: Boolean = false
        )

        private data class MutablePropstat(
            var statusCode: Int? = null,
            var contentLength: Long? = null,
            var lastModified: String? = null,
            var entityTag: String? = null,
            var isCollection: Boolean = false
        )

        val responses = mutableListOf<PropfindResponseItem>()
        private val stack = ArrayDeque<String>()
        private var currentResponse: MutableResponse? = null
        private var currentPropstat: MutablePropstat? = null
        private val buffer = StringBuilder()

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            val name = (qName ?: localName.orEmpty()).substringAfter(':').lowercase(Locale.US)
            stack.addLast(name)
            when (name) {
                "response" -> currentResponse = MutableResponse()
                "propstat" -> currentPropstat = MutablePropstat()
                "collection" -> {
                    if (currentPropstat != null && "resourcetype" in stack) {
                        currentPropstat?.isCollection = true
                    }
                }
            }
            if (name in TEXT_ELEMENTS) {
                buffer.setLength(0)
            }
        }

        override fun characters(ch: CharArray?, start: Int, length: Int) {
            if (ch == null || currentResponse == null) return
            val top = stack.lastOrNull() ?: return
            if (top in TEXT_ELEMENTS) {
                buffer.append(ch, start, length)
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val name = (qName ?: localName.orEmpty()).substringAfter(':').lowercase(Locale.US)
            val text = buffer.toString().trim()
            val resp = currentResponse
            if (resp != null) {
                when (name) {
                    "href" -> if (currentPropstat == null) resp.href = text
                    "getcontentlength" -> currentPropstat?.contentLength = text.toLongOrNull()
                    "getlastmodified" -> if (text.isNotEmpty()) currentPropstat?.lastModified = text
                    "getetag" -> if (text.isNotEmpty()) currentPropstat?.entityTag = text
                    "status" -> {
                        val parts = text.split(' ').filter { it.isNotEmpty() }
                        currentPropstat?.statusCode = if (parts.size >= 2) parts[1].toIntOrNull() else null
                    }
                    "propstat" -> {
                        val p = currentPropstat
                        if (p != null && (p.statusCode == null || p.statusCode in 200..299)) {
                            if (p.contentLength != null) resp.contentLength = p.contentLength
                            if (p.lastModified != null) resp.lastModified = p.lastModified
                            if (p.entityTag != null) resp.entityTag = p.entityTag
                            if (p.isCollection) resp.isCollection = true
                        }
                        currentPropstat = null
                    }
                    "response" -> {
                        responses.add(
                            PropfindResponseItem(
                                href = resp.href,
                                contentLength = resp.contentLength,
                                lastModified = resp.lastModified,
                                entityTag = resp.entityTag,
                                isCollection = resp.isCollection
                            )
                        )
                        currentResponse = null
                    }
                }
            }
            if (stack.isNotEmpty()) stack.removeLast()
            buffer.setLength(0)
        }

        companion object {
            private val TEXT_ELEMENTS = setOf("href", "getcontentlength", "getlastmodified", "getetag", "status")
        }
    }
}

class WebDavByteRangeSource(
    private val url: String,
    reportedContentLength: Long,
    private val authorizationHeader: String?,
    private val client: OkHttpClient
) : MediaByteRangeSource {
    override val byteStreamAttributes: MediaByteStreamAttributes = MediaByteStreamAttributes(
        contentLength = reportedContentLength.takeIf { it > 0L },
        supportsSeeking = true,
        isLive = false
    )

    override suspend fun read(startInclusive: Long, endExclusive: Long): MediaByteRangeRead {
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=$startInclusive-${endExclusive - 1L}")
            .header("Accept-Encoding", "identity")
        if (!authorizationHeader.isNullOrEmpty()) {
            reqBuilder.header("Authorization", authorizationHeader)
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            if (code == 200) {
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val cl = resp.header("Content-Length")?.toLongOrNull()
                return MediaByteRangeRead(data = bytes, contentLength = cl, supportsSeeking = false)
            }
            if (code != 206) {
                val mapped = MediaSourceReadFailure.fromHttpStatusCode(code)
                if (mapped != null) throw MediaSourceReadFailureException(mapped, "HTTP $code")
                throw WebDavError.RequestFailed(code)
            }
            val contentRange = resp.header("Content-Range")
            if (contentRange == null || !contentRange.lowercase(Locale.US).startsWith("bytes $startInclusive-")) {
                throw MediaSourceReadFailureException(MediaSourceReadFailure.INVALID_DATA, "Invalid Content-Range")
            }
            val totalLength = contentRange.substringAfter('/', "").toLongOrNull()
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            return MediaByteRangeRead(data = bytes, contentLength = totalLength, supportsSeeking = true)
        }
    }
}

class WebDavBluRayDiscFileSystem(
    private val rootUrl: String,
    private val authorizationHeader: String?,
    private val client: OkHttpClient
) : BluRayDiscFileSystem {
    override suspend fun contents(relativePath: String): List<String> {
        val dirUrl = urlFor(relativePath, isDirectory = true)
        val responses = WebDavDataSourceAdapter.executePropfindRaw(
            client = client,
            targetUrl = dirUrl,
            authHeader = authorizationHeader
        )
        val targetPath = decodedComparablePath(URI(dirUrl).rawPath)
        return responses.mapNotNull { item ->
            val href = item.href ?: return@mapNotNull null
            val resolved = WebDavDataSourceAdapter.resolveHrefUrl(href, dirUrl) ?: return@mapNotNull null
            val itemPath = decodedComparablePath(resolved.rawPath)
            if (itemPath == targetPath) return@mapNotNull null
            URLDecoder.decode(itemPath.substringAfterLast('/'), "UTF-8").ifEmpty { null }
        }
    }

    override suspend fun openFile(relativePath: String): BluRayDiscRandomAccessFile {
        val fileUrl = urlFor(relativePath, isDirectory = false)
        val source = WebDavByteRangeSource(
            url = fileUrl,
            reportedContentLength = 0L,
            authorizationHeader = authorizationHeader,
            client = client
        )
        return WebDavBluRayDiscFile(source)
    }

    private fun urlFor(relativePath: String, isDirectory: Boolean): String {
        val base = rootUrl.trimEnd('/')
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        val built = if (segments.isEmpty()) {
            base
        } else {
            val encoded = segments.joinToString("/") { seg -> URI(null, null, "/$seg", null).rawPath.removePrefix("/") }
            "$base/$encoded"
        }
        return if (isDirectory) WebDavDataSourceAdapter.appendTrailingSlash(built) else built
    }

    private fun decodedComparablePath(rawPath: String): String {
        val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
        return if (decoded.length > 1 && decoded.endsWith("/")) decoded.dropLast(1) else decoded
    }
}

private class WebDavBluRayDiscFile(
    private val source: WebDavByteRangeSource
) : BluRayDiscRandomAccessFile {
    @Volatile
    private var knownSize: Long? = null

    override suspend fun size(): Long {
        knownSize?.let { return it }
        val total = source.read(0L, 1L).contentLength
            ?: throw MediaSourceReadFailureException(MediaSourceReadFailure.INVALID_DATA)
        knownSize = total
        return total
    }

    override suspend fun read(offset: Long, count: Int): ByteArray {
        if (offset < 0L || count < 0 || offset > Long.MAX_VALUE - count.toLong()) {
            throw MediaSourceReadFailureException(MediaSourceReadFailure.INVALID_DATA)
        }
        if (count == 0) return ByteArray(0)
        return source.read(offset, offset + count.toLong()).data
    }
}

class WebDavDataSourceAdapter(
    private val sourceId: String = UUID.randomUUID().toString(),
    private val baseUrl: String = "",
    private val username: String? = null,
    private val password: String? = null,
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null,
    private val credentialStore: CredentialStore? = null,
    private val failureDiagnoser: RemoteConnectionFailureDiagnoser = RemoteConnectionFailureDiagnoser { false },
    private val streamServer: MediaByteStreamServer? = null
) : MediaLibraryFileSource {
    override var ownerDataSourceId: String = sourceId
    private val filter = MediaFileFilter.playable
    private val stateLock = Any()
    private var connectedBaseUrl: String? = null
    private var connectedAuthHeader: String? = null
    private var connectedInfo: RemoteConnectionInfo? = null
    private var initialRootListing: Pair<String, List<PropfindResponseItem>>? = null

    override var connectionStatus: SourceConnectionStatus = SourceConnectionStatus.DISCONNECTED
        private set

    private val normalizedBaseUrl: String
        get() = appendTrailingSlash(connectedBaseUrl ?: baseUrl)

    override suspend fun connect(info: RemoteConnectionInfo) {
        connectionStatus = SourceConnectionStatus.CONNECTING
        var attemptedUrl: String? = null
        try {
            val rootUrl = buildBaseUrl(info)
            attemptedUrl = rootUrl
            connectedAuthHeader = buildAuthHeader(info)
            val validated = validateConnection(rootUrl)
            connectedBaseUrl = validated
            connectedInfo = info
            connectionStatus = SourceConnectionStatus.CONNECTED
        } catch (err: Throwable) {
            val failure = diagnoseConnectionFailure(err, attemptedUrl)
            connectionStatus = SourceConnectionStatus.failed(failure)
            throw RemoteConnectionFailureException(failure)
        }
    }

    override fun disconnect() {
        connectedBaseUrl = null
        connectedAuthHeader = null
        connectedInfo = null
        synchronized(stateLock) { initialRootListing = null }
        connectionStatus = SourceConnectionStatus.DISCONNECTED
    }

    override suspend fun listDirectorySinglePass(path: String): DirectoryListingResult {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        val targetUrl = buildRequestUrl(activeBase, path, asCollection = true)
        val cached = synchronized(stateLock) {
            val hit = initialRootListing
            if (hit != null && hit.first == targetUrl) {
                initialRootListing = null
                hit.second
            } else {
                null
            }
        }
        val responses = cached ?: performPropfind(targetUrl)
        val targetPath = normalizedComparablePath(URI(targetUrl).rawPath)
        val files = mutableListOf<MediaFileEntry>()
        val folders = mutableListOf<MediaFileEntry>()
        for (item in responses) {
            val href = item.href ?: continue
            val resolved = resolveHrefUrl(href, targetUrl) ?: continue
            if (normalizedComparablePath(resolved.rawPath) == targetPath) continue
            val decodedPath = URLDecoder.decode(resolved.rawPath, "UTF-8")
            val trimmedPath = if (decodedPath.length > 1 && decodedPath.endsWith("/")) decodedPath.dropLast(1) else decodedPath
            val name = trimmedPath.substringAfterLast('/').trim()
            if (name.isEmpty()) continue
            val isDir = isDirectoryItem(item)
            val parsedMtime = parseHttpDate(item.lastModified)
            if (isDir) {
                folders.add(
                    MediaFileEntry(
                        id = "${ownerDataSourceId.lowercase()}:$trimmedPath",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.WEBDAV,
                        name = name,
                        path = trimmedPath,
                        isDirectory = true,
                        sizeBytes = 0L,
                        modifiedEpochSec = parsedMtime ?: 0L,
                        modifiedEpochSecNullable = parsedMtime
                    )
                )
            } else if (filter.matchesName(name)) {
                files.add(
                    MediaFileEntry(
                        id = "$ownerDataSourceId:$trimmedPath",
                        sourceId = ownerDataSourceId,
                        sourceKind = FileSourceKind.WEBDAV,
                        name = name,
                        path = resolved.toString(),
                        isDirectory = false,
                        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(name),
                        sizeBytes = item.contentLength ?: 0L,
                        modifiedEpochSec = parsedMtime ?: 0L,
                        remoteEntityTag = item.entityTag,
                        modifiedEpochSecNullable = parsedMtime
                    )
                )
            }
        }
        return DirectoryListingResult(files = files, folders = folders)
    }

    override suspend fun listContents(path: String): List<MediaFileEntry> {
        return listFilesWithFilter(path, filter)
    }

    override suspend fun listSubtitleFiles(path: String): List<MediaFileEntry> {
        return listFilesWithFilter(path, MediaFileFilter.externalSubtitles)
    }

    override suspend fun listFolders(path: String): List<MediaFileEntry> {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        val targetUrl = buildRequestUrl(activeBase, path, asCollection = true)
        val responses = performPropfind(targetUrl)
        val targetPath = normalizedComparablePath(URI(targetUrl).rawPath)
        return responses.mapNotNull { item ->
            if (!isDirectoryItem(item)) return@mapNotNull null
            val href = item.href ?: return@mapNotNull null
            val resolved = resolveHrefUrl(href, targetUrl) ?: return@mapNotNull null
            if (normalizedComparablePath(resolved.rawPath) == targetPath) return@mapNotNull null
            val decodedPath = URLDecoder.decode(resolved.rawPath, "UTF-8")
            val trimmedPath = if (decodedPath.length > 1 && decodedPath.endsWith("/")) decodedPath.dropLast(1) else decodedPath
            val name = trimmedPath.substringAfterLast('/').trim()
            if (name.isEmpty()) return@mapNotNull null
            val parsedMtime = parseHttpDate(item.lastModified)
            MediaFileEntry(
                id = "${ownerDataSourceId.lowercase()}:$trimmedPath",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.WEBDAV,
                name = name,
                path = trimmedPath,
                isDirectory = true,
                sizeBytes = 0L,
                modifiedEpochSec = parsedMtime ?: 0L,
                modifiedEpochSecNullable = parsedMtime
            )
        }
    }

    override suspend fun resolvePlayableUrl(entry: MediaFileEntry): String {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        return if (entry.path.startsWith("http://", ignoreCase = true) || entry.path.startsWith("https://", ignoreCase = true)) {
            entry.path
        } else {
            buildRequestUrl(activeBase, entry.path, asCollection = false)
        }
    }

    fun resolvePlayableStreamHandle(entry: MediaFileEntry, server: MediaByteStreamServer? = streamServer): MediaByteStreamHandle {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        val targetUrl = if (entry.path.startsWith("http://", ignoreCase = true) || entry.path.startsWith("https://", ignoreCase = true)) {
            entry.path
        } else {
            buildRequestUrl(activeBase, entry.path, asCollection = false)
        }
        val client = resolveClient(targetUrl)
        val source = WebDavByteRangeSource(
            url = targetUrl,
            reportedContentLength = entry.sizeBytes,
            authorizationHeader = connectedAuthHeader ?: authHeaders()["Authorization"],
            client = client
        )
        val targetServer = server ?: MediaByteStreamServer()
        return targetServer.register(source, entry.name)
    }

    override suspend fun bluRayDiscSource(folder: MediaFileEntry): BluRayDiscSource? {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        val selectedUrl = if (folder.path.startsWith("http://", ignoreCase = true) || folder.path.startsWith("https://", ignoreCase = true)) {
            folder.path
        } else {
            buildRequestUrl(activeBase, folder.path, asCollection = false)
        }
        val lastComponent = folder.path.trimEnd('/').substringAfterLast('/')
        val isBdmv = lastComponent.equals("BDMV", ignoreCase = true)
        val rootUrl = if (isBdmv) {
            val uri = URI(selectedUrl.trimEnd('/'))
            val parentPath = uri.rawPath.substringBeforeLast('/', "").ifEmpty { "/" }
            URI(uri.scheme, uri.userInfo, uri.host, uri.port, parentPath, null, null).toString()
        } else {
            selectedUrl.trimEnd('/')
        }
        val client = resolveClient(rootUrl)
        val fileSystem = WebDavBluRayDiscFileSystem(
            rootUrl = rootUrl,
            authorizationHeader = connectedAuthHeader ?: authHeaders()["Authorization"],
            client = client
        )
        val rootLast = rootUrl.trimEnd('/').substringAfterLast('/')
        if (!fileSystem.isBluRayRoot(rootLast)) return null
        return BluRayDiscSource.RemoteFileSystem(rootPathOrUrl = rootUrl, fileSystem = fileSystem)
    }

    private suspend fun listFilesWithFilter(path: String, fileFilter: MediaFileFilter): List<MediaFileEntry> {
        val activeBase = connectedBaseUrl ?: throw WebDavError.NotConnected()
        val targetUrl = buildRequestUrl(activeBase, path, asCollection = true)
        val responses = performPropfind(targetUrl)
        val targetPath = normalizedComparablePath(URI(targetUrl).rawPath)
        return responses.mapNotNull { item ->
            if (isDirectoryItem(item)) return@mapNotNull null
            val href = item.href ?: return@mapNotNull null
            val resolved = resolveHrefUrl(href, targetUrl) ?: return@mapNotNull null
            if (normalizedComparablePath(resolved.rawPath) == targetPath) return@mapNotNull null
            val decodedPath = URLDecoder.decode(resolved.rawPath, "UTF-8")
            val name = decodedPath.substringAfterLast('/').trim()
            if (name.isEmpty() || !fileFilter.matchesName(name)) return@mapNotNull null
            val parsedMtime = parseHttpDate(item.lastModified)
            MediaFileEntry(
                id = "$ownerDataSourceId:$decodedPath",
                sourceId = ownerDataSourceId,
                sourceKind = FileSourceKind.WEBDAV,
                name = name,
                path = resolved.toString(),
                isDirectory = false,
                isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(name),
                sizeBytes = item.contentLength ?: 0L,
                modifiedEpochSec = parsedMtime ?: 0L,
                remoteEntityTag = item.entityTag,
                modifiedEpochSecNullable = parsedMtime
            )
        }
    }

    private fun performPropfind(targetUrl: String): List<PropfindResponseItem> {
        val client = resolveClient(targetUrl)
        val primary = executePropfindRaw(client, targetUrl, connectedAuthHeader ?: authHeaders()["Authorization"])
        if (isSelfOnlyResponse(primary, targetUrl)) {
            val retryUrl = appendTrailingSlash(targetUrl)
            if (retryUrl != targetUrl) {
                val retry = executePropfindRaw(client, retryUrl, connectedAuthHeader ?: authHeaders()["Authorization"])
                if (!isSelfOnlyResponse(retry, retryUrl)) {
                    return retry
                }
            }
            return emptyList()
        }
        return primary
    }

    private fun validateConnection(rootUrl: String): String {
        val preferred = appendTrailingSlash(rootUrl)
        val candidates = if (preferred == rootUrl) listOf(rootUrl) else listOf(preferred, rootUrl)
        var lastError: Throwable = WebDavError.InvalidConnectionInfo()
        for (candidate in candidates) {
            try {
                val client = resolveClient(candidate)
                val responses = executePropfindRaw(client, candidate, connectedAuthHeader)
                if (candidate == appendTrailingSlash(candidate)) {
                    val cached = if (isSelfOnlyResponse(responses, candidate)) emptyList() else responses
                    synchronized(stateLock) { initialRootListing = candidate to cached }
                } else {
                    synchronized(stateLock) { initialRootListing = null }
                }
                return candidate
            } catch (err: Throwable) {
                lastError = err
            }
        }
        throw lastError
    }

    private suspend fun diagnoseConnectionFailure(error: Throwable, attemptedUrl: String?): RemoteConnectionFailure {
        if (error is RemoteConnectionFailureException) return error.failure
        if (error is WebDavError) {
            return when (error) {
                is WebDavError.RequestFailed -> when (error.statusCode) {
                    401, 403 -> RemoteConnectionFailure.CREDENTIALS_REJECTED
                    404, 410 -> RemoteConnectionFailure.INVALID_ADDRESS
                    else -> RemoteConnectionFailure.SERVER_UNREACHABLE
                }
                is WebDavError.InvalidConnectionInfo -> RemoteConnectionFailure.INVALID_ADDRESS
                is WebDavError.NotConnected,
                is WebDavError.InvalidResponse,
                is WebDavError.MalformedResponse,
                is WebDavError.StreamingFailed -> RemoteConnectionFailure.SERVER_UNREACHABLE
            }
        }
        if (attemptedUrl != null) {
            val wrapped = if (error is UrlFailureException) error else UrlFailureException(UrlFailureCode.CANNOT_CONNECT_TO_HOST, error.message.orEmpty(), error)
            return failureDiagnoser.diagnose(wrapped, attemptedUrl)
        }
        return RemoteConnectionFailure.SERVER_UNREACHABLE
    }

    private fun buildBaseUrl(info: RemoteConnectionInfo): String {
        val cleanHost = info.host?.trim().orEmpty()
        if (cleanHost.isEmpty()) throw WebDavError.InvalidConnectionInfo()
        val scheme = info.scheme?.takeIf { it.isNotEmpty() } ?: if (info.port == 443) "https" else "http"
        val port = info.port ?: -1
        val path = normalizedPath(info.rootPath)
        return runCatching {
            URI(scheme, null, cleanHost, port, path, null, null).toString()
        }.getOrElse { throw WebDavError.InvalidConnectionInfo() }
    }

    private fun buildAuthHeader(info: RemoteConnectionInfo): String? {
        val cred = credentialStore?.get(info.credentialSourceId)
            ?: credentialStore?.get(info.legacyCredentialSourceId)
        if (cred != null && cred.username.isNotEmpty()) {
            val token = Base64.getEncoder().encodeToString("${cred.username}:${cred.password}".toByteArray(Charsets.UTF_8))
            return "Basic $token"
        }
        val user = info.username?.takeIf { it.isNotEmpty() } ?: return null
        val token = Base64.getEncoder().encodeToString("$user:".toByteArray(Charsets.UTF_8))
        return "Basic $token"
    }

    private fun buildRequestUrl(base: String, path: String, asCollection: Boolean): String {
        val baseUri = URI(base)
        val basePath = baseUri.rawPath.ifEmpty { "/" }
        val requestedPath = encodeRelativeOrAbsolutePath(path)
        val baseComparable = normalizedComparablePath(basePath)
        val requestedComparable = normalizedComparablePath(requestedPath)
        var resolvedPath = when {
            requestedPath == "/" || requestedComparable == baseComparable -> normalizedPath(basePath)
            baseComparable == "/" || requestedComparable.startsWith("$baseComparable/") -> requestedPath
            else -> baseComparable + requestedPath
        }
        if (asCollection && !resolvedPath.endsWith("/")) {
            resolvedPath += "/"
        }
        val portPart = if (baseUri.port > 0) ":${baseUri.port}" else ""
        return "${baseUri.scheme}://${baseUri.host}$portPart$resolvedPath"
    }

    private fun resolveClient(targetUrl: String = normalizedBaseUrl): OkHttpClient {
        if (customClient != null) return customClient
        val uri = URI(targetUrl)
        if (!cleartextPolicy.authorizeBlocking(uri)) {
            throw IOException("Cleartext exposure requires user confirmation for ${uri.host.orEmpty()}")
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
        val responses = executePropfindRaw(client, collectionUrl, connectedAuthHeader ?: authHeaders()["Authorization"])
        if (isSelfOnlyResponse(responses, collectionUrl)) {
            return emptyList()
        }
        return mapPropfindEntries(responses, collectionUrl, relClean)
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
        return BufferedMediaByteSource(ResilientMediaByteSource(raw), maxConcurrentReads = 4)
    }

    private fun mapPropfindEntries(
        responses: List<PropfindResponseItem>,
        requestedUrl: String,
        relParent: String
    ): List<MediaFileEntry> {
        val requestedPath = normalizedComparablePath(URI(requestedUrl).rawPath)
        val basePath = URLDecoder.decode(URI(normalizedBaseUrl).rawPath.trimEnd('/'), "UTF-8")
        val out = mutableListOf<MediaFileEntry>()
        for (item in responses) {
            val rawHref = item.href?.trim() ?: continue
            val resolved = resolveHrefUrl(rawHref, requestedUrl) ?: continue
            val hrefComparable = normalizedComparablePath(resolved.rawPath)
            if (hrefComparable == requestedPath) continue
            val decodedPath = URLDecoder.decode(hrefComparable, "UTF-8")
            val name = decodedPath.substringAfterLast('/').trim()
            if (name.isEmpty()) continue
            val isDir = isDirectoryItem(item)
            val relPath = decodedPath.removePrefix(basePath).trim('/')
            val effectiveRel = relPath.ifEmpty { if (relParent.isEmpty()) name else "$relParent/$name" }
            val parsedMtime = parseHttpDate(item.lastModified)
            out.add(
                MediaFileEntry(
                    id = "$sourceId:$effectiveRel",
                    sourceId = sourceId,
                    sourceKind = FileSourceKind.WEBDAV,
                    name = name,
                    path = effectiveRel,
                    isDirectory = isDir,
                    isBluRayDisc = !isDir && BluRayLibraryDetector.isBluRayIsoName(name),
                    sizeBytes = item.contentLength ?: 0L,
                    modifiedEpochSec = parsedMtime ?: 0L,
                    remoteEntityTag = item.entityTag,
                    modifiedEpochSecNullable = parsedMtime
                )
            )
        }
        return out
    }

    private fun isDirectoryItem(item: PropfindResponseItem): Boolean {
        return item.isCollection || item.href?.trim()?.endsWith("/") == true
    }

    private fun isSelfOnlyResponse(responses: List<PropfindResponseItem>, requestUrl: String): Boolean {
        if (responses.size != 1) return false
        val href = responses.first().href ?: return false
        val resolved = resolveHrefUrl(href, requestUrl) ?: return false
        return normalizedComparablePath(resolved.rawPath) == normalizedComparablePath(URI(requestUrl).rawPath)
    }

    private fun encodeRelativeOrAbsolutePath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        val encoded = segments.joinToString("/") { seg ->
            val decoded = runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
            URI(null, null, "/$decoded", null).rawPath.removePrefix("/")
        }
        val suffix = if (trimmed.endsWith("/")) "/" else ""
        return "/$encoded$suffix"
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
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:href/><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/></D:prop></D:propfind>"""

        fun normalizedPath(path: String): String {
            val trimmed = path.trim()
            if (trimmed.isEmpty()) return "/"
            return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        }

        fun normalizedComparablePath(path: String): String {
            val normalized = normalizedPath(path)
            return if (normalized.length > 1 && normalized.endsWith("/")) normalized.dropLast(1) else normalized
        }

        fun appendTrailingSlash(url: String): String {
            if (url.isEmpty()) return "/"
            val uri = runCatching { URI(url) }.getOrNull() ?: return if (url.endsWith("/")) url else "$url/"
            val existingPath = uri.rawPath.orEmpty()
            if (existingPath.isNotEmpty() && existingPath.endsWith("/")) return url
            val nextPath = if (existingPath.isEmpty()) "/" else "$existingPath/"
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
            return "${uri.scheme}://${uri.host}$portPart$nextPath$queryPart"
        }

        fun parseHttpDate(value: String?): Long? {
            val text = value?.trim().orEmpty()
            if (text.isEmpty()) return null
            return runCatching {
                ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
            }.getOrNull()
        }

        internal fun resolveHrefUrl(href: String, requestUrl: String): URI? {
            val trimmed = href.trim()
            if (trimmed.isEmpty()) return null
            val direct = runCatching { URI(trimmed) }.getOrNull()
            if (direct != null && direct.scheme != null) return direct
            return runCatching { URI(requestUrl).resolve(trimmed) }.getOrNull()
        }

        internal fun executePropfindRaw(
            client: OkHttpClient,
            targetUrl: String,
            authHeader: String?
        ): List<PropfindResponseItem> {
            val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .method("PROPFIND", body)
                .header("Depth", "1")
                .header("Content-Type", "application/xml; charset=utf-8")
            if (!authHeader.isNullOrEmpty()) {
                reqBuilder.header("Authorization", authHeader)
            }
            val xml = client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code !in 200..299) {
                    throw WebDavError.RequestFailed(resp.code)
                }
                resp.body?.string().orEmpty()
            }
            return WebDavPropfindParser.parse(xml)
        }
    }
}
