package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID

data class MediaDiscoveryAdmissionPolicy(
    val allowedExtensions: Set<String>
) {
    val normalizedExtensions: Set<String> = allowedExtensions.mapTo(linkedSetOf()) { it.lowercase() }

    companion object {
        val mediaFiles: MediaDiscoveryAdmissionPolicy = MediaDiscoveryAdmissionPolicy(
            allowedExtensions = setOf(
                "mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "flv", "iso",
                "m4a", "mp3", "flac", "wav", "ogg", "opus", "aiff"
            )
        )

        fun create(allowedExtensions: Collection<String>): MediaDiscoveryAdmissionPolicy {
            return MediaDiscoveryAdmissionPolicy(allowedExtensions.mapTo(linkedSetOf()) { it.lowercase() })
        }
    }
}

data class MediaFileFilter(
    val allowedExtensions: Set<String>
) {
    val normalizedExtensions: Set<String> = allowedExtensions.mapTo(linkedSetOf()) { it.lowercase() }

    fun matchesName(name: String): Boolean {
        return extensionOfName(name) in normalizedExtensions
    }

    fun matchesPath(pathOrUrl: String): Boolean {
        val clean = pathOrUrl.substringBefore('?').substringBefore('#')
        val decoded = runCatching { URLDecoder.decode(clean, "UTF-8") }.getOrDefault(clean)
        val fileName = decoded.substringAfterLast('/')
        return matchesName(fileName)
    }

    companion object {
        val playable: MediaFileFilter = MediaFileFilter(MediaDiscoveryAdmissionPolicy.mediaFiles.normalizedExtensions)
        val externalSubtitles: MediaFileFilter = MediaFileFilter(setOf("srt", "vtt", "ass", "ssa"))
    }
}

object ExternalSubtitleAssociation {
    fun matching(mediaName: String, subtitleEntries: List<MediaFileEntry>): List<MediaFileEntry> {
        val base = stemOfName(mediaName)
        if (base.isEmpty()) return emptyList()
        return subtitleEntries.filter { entry ->
            if (entry.isDirectory) return@filter false
            if (!MediaFileFilter.externalSubtitles.matchesName(entry.name)) return@filter false
            val subBase = stemOfName(entry.name)
            subBase == base || subBase.startsWith("$base.")
        }.sortedWith(
            Comparator { a, b ->
                val cmp = NaturalMediaNameOrder.compare(a.name, b.name)
                if (cmp != 0) cmp else a.id.compareTo(b.id)
            }
        )
    }

    fun matchingNames(mediaName: String, candidateNames: Collection<String>): List<String> {
        val base = stemOfName(mediaName)
        if (base.isEmpty()) return emptyList()
        return candidateNames.filter { name ->
            if (!MediaFileFilter.externalSubtitles.matchesName(name)) return@filter false
            val subBase = stemOfName(name)
            subBase == base || subBase.startsWith("$base.")
        }.sortedWith(NaturalMediaNameOrder)
    }

    fun stemOfName(name: String): String {
        val fileName = name.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        return if (dot <= 0) fileName else fileName.substring(0, dot)
    }
}

data class SortKeyAvailability(
    val datedItemCount: Int,
    val sizedItemCount: Int
) {
    val orderableByDate: Boolean
        get() = datedItemCount > 0

    val orderableBySize: Boolean
        get() = sizedItemCount > 0

    fun canOrder(key: FileSortKey): Boolean {
        return when (key) {
            FileSortKey.NAME -> true
            FileSortKey.DATE_MODIFIED -> orderableByDate
            FileSortKey.SIZE -> orderableBySize
        }
    }
}

@Serializable
enum class LibraryViewMode {
    GRID,
    LIST
}

@Serializable
data class MediaSortCriteria(
    val key: FileSortKey = FileSortKey.NAME,
    val ascending: Boolean = true
) {
    fun sortedFiles(files: List<MediaFileEntry>): List<MediaFileEntry> {
        val base = when (key) {
            FileSortKey.NAME -> files.sortedWith(Comparator { a, b -> a.name.compareTo(b.name, ignoreCase = true) })
            FileSortKey.DATE_MODIFIED -> files.sortedBy { it.modifiedEpochSec }
            FileSortKey.SIZE -> files.sortedBy { it.sizeBytes }
        }
        return if (ascending) base else base.reversed()
    }

    fun sortedFolders(folders: List<MediaFileEntry>): List<MediaFileEntry> {
        val byName = folders.sortedWith(Comparator { a, b -> a.name.compareTo(b.name, ignoreCase = true) })
        if (key == FileSortKey.DATE_MODIFIED) {
            return dated(byName, ascending) { it.modifiedEpochSecNullable }
        }
        return if (ascending) byName else byName.reversed()
    }

    companion object {
        val NAME_ASCENDING: MediaSortCriteria = MediaSortCriteria(FileSortKey.NAME, true)

        fun <T> dated(
            nameOrdered: List<T>,
            ascending: Boolean,
            dateSelector: (T) -> Long?
        ): List<T> {
            val indexed = nameOrdered.withIndex().toList()
            val undated = indexed.filter { dateSelector(it.value) == null }.map { it.value }
            val dated = indexed.filter { dateSelector(it.value) != null }.sortedWith(
                Comparator { left, right ->
                    val l = dateSelector(left.value)!!
                    val r = dateSelector(right.value)!!
                    if (l == r) {
                        left.index.compareTo(right.index)
                    } else if (ascending) {
                        l.compareTo(r)
                    } else {
                        r.compareTo(l)
                    }
                }
            ).map { it.value }
            return dated + undated
        }
    }
}

@Serializable
data class MediaLibraryUiPreferences(
    val viewMode: LibraryViewMode = LibraryViewMode.GRID,
    val sortCriteria: MediaSortCriteria = MediaSortCriteria.NAME_ASCENDING
)

interface MediaLibraryUiPreferencesStore {
    fun load(): String?
    fun save(raw: String)
}

class FileMediaLibraryUiPreferencesStore(
    private val file: File
) : MediaLibraryUiPreferencesStore {
    override fun load(): String? {
        if (!file.exists()) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    override fun save(raw: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(raw, Charsets.UTF_8)
        }
    }
}

class InMemoryMediaLibraryUiPreferencesStore : MediaLibraryUiPreferencesStore {
    var payload: String? = null
    override fun load(): String? = payload
    override fun save(raw: String) {
        payload = raw
    }
}

class MediaLibraryUiState(
    private val store: MediaLibraryUiPreferencesStore? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var sortObserver: ((MediaSortCriteria) -> Unit)? = null

    var viewMode: LibraryViewMode = LibraryViewMode.GRID
        set(value) {
            if (field != value) {
                field = value
                persist()
            }
        }

    var sortCriteria: MediaSortCriteria = MediaSortCriteria.NAME_ASCENDING
        set(value) {
            if (field != value) {
                field = value
                persist()
                sortObserver?.invoke(value)
            }
        }

    init {
        val loaded = store?.load()?.let { raw ->
            runCatching { json.decodeFromString(MediaLibraryUiPreferences.serializer(), raw) }.getOrNull()
        }
        if (loaded != null) {
            viewMode = loaded.viewMode
            sortCriteria = loaded.sortCriteria
        }
    }

    fun observeSortCriteriaChanges(observer: (MediaSortCriteria) -> Unit) {
        sortObserver = observer
    }

    private fun persist() {
        val target = store ?: return
        runCatching {
            target.save(
                json.encodeToString(
                    MediaLibraryUiPreferences.serializer(),
                    MediaLibraryUiPreferences(viewMode = viewMode, sortCriteria = sortCriteria)
                )
            )
        }
    }
}

enum class RemoteConnectionFailure(val errorDescription: String) {
    CREDENTIALS_REJECTED("Credentials rejected. Check your username and password."),
    SERVER_UNREACHABLE("Server unreachable. Check the address and your network connection."),
    INVALID_ADDRESS("Invalid address. Check the server address and try again."),
    REQUIRES_HTTPS("This server requires HTTPS. Add https:// to the address and try again.");

    val sourceConnectionMessage: String
        get() = errorDescription
}

class RemoteConnectionFailureException(
    val failure: RemoteConnectionFailure
) : Exception(failure.errorDescription)

sealed interface RemoteConnectionResult {
    data object Connected : RemoteConnectionResult
    data class Failed(val failure: RemoteConnectionFailure) : RemoteConnectionResult
}

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    FAILED
}

data class SourceConnectionStatus(
    val status: ConnectionStatus,
    val failure: RemoteConnectionFailure? = null
) {
    companion object {
        val DISCONNECTED = SourceConnectionStatus(ConnectionStatus.DISCONNECTED)
        val CONNECTING = SourceConnectionStatus(ConnectionStatus.CONNECTING)
        val CONNECTED = SourceConnectionStatus(ConnectionStatus.CONNECTED)
        fun failed(failure: RemoteConnectionFailure) = SourceConnectionStatus(ConnectionStatus.FAILED, failure)
    }
}

data class RemoteConnectionEndpoint(
    val host: String,
    val port: Int
)

enum class UrlFailureCode {
    USER_AUTHENTICATION_REQUIRED,
    USER_CANCELLED_AUTHENTICATION,
    BAD_URL,
    UNSUPPORTED_URL,
    TIMED_OUT,
    CANNOT_FIND_HOST,
    CANNOT_CONNECT_TO_HOST,
    NETWORK_CONNECTION_LOST,
    OTHER
}

class UrlFailureException(
    val code: UrlFailureCode,
    message: String = code.name,
    cause: Throwable? = null
) : Exception(message, cause)

class RemoteConnectionFailureDiagnoser(
    private val tlsProbe: suspend (RemoteConnectionEndpoint) -> Boolean
) {
    suspend fun diagnose(error: Throwable, attemptedUrl: String): RemoteConnectionFailure {
        val code = extractUrlFailureCode(error) ?: return RemoteConnectionFailure.SERVER_UNREACHABLE
        when (code) {
            UrlFailureCode.USER_AUTHENTICATION_REQUIRED,
            UrlFailureCode.USER_CANCELLED_AUTHENTICATION -> return RemoteConnectionFailure.CREDENTIALS_REJECTED
            UrlFailureCode.BAD_URL,
            UrlFailureCode.UNSUPPORTED_URL -> return RemoteConnectionFailure.INVALID_ADDRESS
            else -> Unit
        }
        val uri = runCatching { URI(attemptedUrl) }.getOrNull()
        if (uri != null && uri.scheme.equals("http", ignoreCase = true)) {
            val host = uri.host.orEmpty()
            val port = if (uri.port > 0) uri.port else 80
            if (host.isNotEmpty() && tlsProbe(RemoteConnectionEndpoint(host, port))) {
                return RemoteConnectionFailure.REQUIRES_HTTPS
            }
        }
        return RemoteConnectionFailure.SERVER_UNREACHABLE
    }

    private fun extractUrlFailureCode(error: Throwable): UrlFailureCode? {
        var current: Throwable? = error
        val visited = mutableSetOf<Throwable>()
        while (current != null && visited.add(current)) {
            if (current is UrlFailureException) return current.code
            current = current.cause
        }
        return null
    }
}

enum class MediaSourceReadFailure {
    RESOURCE_MISSING,
    ACCESS_DENIED,
    INVALID_DATA,
    TRANSPORT_INTERRUPTED;

    companion object {
        fun fromHttpStatusCode(statusCode: Int): MediaSourceReadFailure? {
            return when (statusCode) {
                404, 410 -> RESOURCE_MISSING
                401, 403 -> ACCESS_DENIED
                416 -> INVALID_DATA
                408, 429, in 500..599 -> TRANSPORT_INTERRUPTED
                else -> null
            }
        }
    }
}

data class MediaSourceReadFailureObservation(
    val sequence: Long,
    val failure: MediaSourceReadFailure
)

enum class ConnectionInfoError(val errorDescription: String) {
    EMPTY_ADDRESS("Server address is required."),
    INVALID_ADDRESS("Invalid server address."),
    INVALID_SMB_ADDRESS("SMB address must be an IP address (e.g., 192.0.2.20). Do not include smb://, paths, or share names.")
}

class ConnectionInfoException(val error: ConnectionInfoError) : Exception(error.errorDescription)

@Serializable
data class RemoteConnectionInfo(
    val sourceType: FileSourceKind,
    val address: String? = null,
    val scheme: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val username: String? = null,
    val rootPath: String = "/"
) {
    val normalizedRootPath: String = normalizedPath(rootPath)

    private val accountNamespace: String
        get() = username?.trim().orEmpty().ifEmpty { "guest" }

    private val sourceTypeKey: String
        get() = when (sourceType) {
            FileSourceKind.LOCAL_FOLDER -> "local"
            FileSourceKind.SMB -> "smb"
            FileSourceKind.WEBDAV -> "webDAV"
        }

    val legacyCredentialSourceId: String
        get() {
            val base = "$sourceTypeKey:${host.orEmpty()}:${port ?: 0}"
            return if (sourceType == FileSourceKind.SMB) base else "$base:$normalizedRootPath"
        }

    val credentialSourceId: String
        get() = "$legacyCredentialSourceId:$accountNamespace"

    val mediaIdentitySourceKey: String
        get() {
            val normalizedScheme = scheme.orEmpty().lowercase()
            val defaultPort = when (normalizedScheme) {
                "http" -> 80
                "https" -> 443
                "smb" -> 445
                else -> 0
            }
            val effectivePort = port ?: defaultPort
            return listOf(
                sourceTypeKey,
                normalizedScheme,
                host.orEmpty().lowercase(),
                effectivePort.toString(),
                accountNamespace
            ).joinToString(":")
        }

    companion object {
        fun remote(
            sourceType: FileSourceKind,
            address: String,
            username: String? = null
        ): RemoteConnectionInfo {
            val trimmed = address.trim()
            if (trimmed.isEmpty()) throw ConnectionInfoException(ConnectionInfoError.EMPTY_ADDRESS)
            val prepared = if (trimmed.contains("://")) {
                trimmed
            } else {
                when (sourceType) {
                    FileSourceKind.SMB -> "smb://$trimmed"
                    FileSourceKind.WEBDAV -> "http://$trimmed"
                    FileSourceKind.LOCAL_FOLDER -> trimmed
                }
            }
            val uri = runCatching { URI(prepared) }.getOrNull()
                ?: throw ConnectionInfoException(
                    if (sourceType == FileSourceKind.SMB) ConnectionInfoError.INVALID_SMB_ADDRESS else ConnectionInfoError.INVALID_ADDRESS
                )
            val host = uri.host?.takeIf { it.isNotEmpty() }
                ?: throw ConnectionInfoException(
                    if (sourceType == FileSourceKind.SMB) ConnectionInfoError.INVALID_SMB_ADDRESS else ConnectionInfoError.INVALID_ADDRESS
                )
            val path = normalizedPath(uri.rawPath.orEmpty())
            val port = uri.port.takeIf { it > 0 }
            if (sourceType == FileSourceKind.SMB) {
                if (path != "/") throw ConnectionInfoException(ConnectionInfoError.INVALID_SMB_ADDRESS)
                return RemoteConnectionInfo(
                    sourceType = sourceType,
                    address = trimmed,
                    scheme = "smb",
                    host = host,
                    port = port,
                    username = username,
                    rootPath = "/"
                )
            }
            return RemoteConnectionInfo(
                sourceType = sourceType,
                address = trimmed,
                scheme = uri.scheme?.lowercase(),
                host = host,
                port = port,
                username = username,
                rootPath = path
            )
        }

        fun normalizedPath(path: String): String {
            val trimmed = path.trim()
            if (trimmed.isEmpty()) return "/"
            return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        }
    }
}

@Serializable
data class PersistedDataSource(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val sourceType: FileSourceKind,
    val connectionInfo: RemoteConnectionInfo
) {
    val credentialSourceId: String
        get() = connectionInfo.credentialSourceId
}

data class LibraryMediaIdentity(val storageKey: String) {
    companion object {
        fun localPathFallback(canonicalPath: String): LibraryMediaIdentity =
            make("local-path-fallback", listOf(canonicalPath))

        fun remote(sourceKey: String, canonicalPath: String): LibraryMediaIdentity =
            make("remote", listOf(sourceKey, canonicalPath))

        fun remoteLegacy(sourceId: String, canonicalPath: String): LibraryMediaIdentity =
            remote("legacy:${sourceId.lowercase()}", canonicalPath)

        fun bluRayPlaylist(disc: LibraryMediaIdentity, playlistId: Int): LibraryMediaIdentity =
            make("bluray-playlist", listOf(disc.storageKey, playlistId.toString()))

        private fun make(scope: String, components: List<String>): LibraryMediaIdentity {
            return LibraryMediaIdentity(sha256Joined(listOf(scope) + components))
        }
    }
}

data class LibraryContentRevision(val storageKey: String) {
    companion object {
        fun bluRayPlaylist(disc: LibraryContentRevision, playlistId: Int): LibraryContentRevision =
            make(listOf("bluray-playlist", disc.storageKey, playlistId.toString()))

        fun directoryManifest(manifest: ByteArray): LibraryContentRevision =
            make(listOf("directory-manifest", sha256HexBytes(manifest)))

        fun remote(entityTag: String, sizeInBytes: Long): LibraryContentRevision =
            make(listOf("remote", entityTag, sizeInBytes.toString()))

        fun remote(modifiedEpochSec: Long, sizeInBytes: Long): LibraryContentRevision =
            make(listOf("remote-metadata", java.lang.Double.doubleToRawLongBits(modifiedEpochSec.toDouble()).toString(), sizeInBytes.toString()))

        fun localFile(canonicalPath: String, sizeInBytes: Long, modifiedEpochSec: Long): LibraryContentRevision =
            make(listOf("file", canonicalPath, sizeInBytes.toString(), modifiedEpochSec.toString()))

        private fun make(components: List<String>): LibraryContentRevision =
            LibraryContentRevision(sha256Joined(components))
    }
}

data class LibraryVersionedMediaIdentity(
    val mediaIdentity: LibraryMediaIdentity,
    val contentRevision: LibraryContentRevision
) {
    companion object {
        fun bluRayPlaylist(disc: LibraryVersionedMediaIdentity, playlistId: Int): LibraryVersionedMediaIdentity {
            return LibraryVersionedMediaIdentity(
                mediaIdentity = LibraryMediaIdentity.bluRayPlaylist(disc.mediaIdentity, playlistId),
                contentRevision = LibraryContentRevision.bluRayPlaylist(disc.contentRevision, playlistId)
            )
        }

        fun remote(
            sourceKey: String,
            canonicalPath: String,
            entityTag: String?,
            sizeInBytes: Long,
            modifiedEpochSec: Long?
        ): LibraryVersionedMediaIdentity? {
            val tag = entityTag?.trim().orEmpty()
            val revision = if (tag.isNotEmpty()) {
                LibraryContentRevision.remote(tag, sizeInBytes)
            } else if (modifiedEpochSec != null && modifiedEpochSec != Long.MIN_VALUE) {
                LibraryContentRevision.remote(modifiedEpochSec, sizeInBytes)
            } else {
                return null
            }
            return LibraryVersionedMediaIdentity(
                mediaIdentity = LibraryMediaIdentity.remote(sourceKey, canonicalPath),
                contentRevision = revision
            )
        }

        fun local(file: File): LibraryVersionedMediaIdentity? {
            if (!file.exists()) return null
            val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            return LibraryVersionedMediaIdentity(
                mediaIdentity = LibraryMediaIdentity.localPathFallback(canonical),
                contentRevision = LibraryContentRevision.localFile(canonical, file.length(), file.lastModified() / 1000L)
            )
        }
    }
}

internal fun sha256HexBytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun sha256Joined(components: List<String>): String {
    return sha256HexBytes(components.joinToString("\u001f").toByteArray(Charsets.UTF_8))
}

data class ResolvedExternalSubtitleSource(
    val id: String,
    val pathOrUrl: String,
    val displayName: String,
    val versionedIdentity: LibraryVersionedMediaIdentity? = null
)

class ExternalSubtitleDiscovery(
    private val resolver: suspend () -> List<ResolvedExternalSubtitleSource>
) {
    suspend fun resolve(): List<ResolvedExternalSubtitleSource> = resolver()
}

enum class MediaCollectionOrigin {
    STANDALONE,
    MEDIA_LIBRARY,
    SOURCE_DIRECTORY
}

sealed interface MediaPlaybackSelection {
    data object FileSelection : MediaPlaybackSelection
    data class BluRayPlaylist(val playlistId: BluRayPlaylistId, val source: BluRayDiscSource) : MediaPlaybackSelection
}

data class LibraryPlaybackItem(
    val id: String,
    val urlOrPath: String,
    val displayName: String,
    val stableIdentifier: String? = null,
    val sizeInBytes: Long? = null,
    val collectionOrigin: MediaCollectionOrigin,
    val versionedIdentity: LibraryVersionedMediaIdentity? = null,
    val externalSubtitleSources: List<ResolvedExternalSubtitleSource> = emptyList(),
    val externalSubtitleDiscovery: ExternalSubtitleDiscovery? = null,
    val selection: MediaPlaybackSelection = MediaPlaybackSelection.FileSelection,
    val streamLanguages: Map<Int, String> = emptyMap()
)

enum class FilesScreenAlertField {
    NEW_FOLDER_NAME,
    RENAME_FOLDER_NAME
}

enum class FilesScreenFileImportKind {
    MEDIA_FILES,
    FOLDER;

    fun action(paths: List<String>): FilesScreenFileImportAction {
        if (this == FOLDER && paths.isNotEmpty()) {
            return FilesScreenFileImportAction.AddFolder(paths.first())
        }
        return FilesScreenFileImportAction.AddFiles(paths)
    }
}

sealed interface FilesScreenFileImportAction {
    data class AddFiles(val paths: List<String>) : FilesScreenFileImportAction
    data class AddFolder(val path: String) : FilesScreenFileImportAction
}

enum class SourceConnectionKind(val rawValue: String) {
    SMB("smb"),
    WEBDAV("webDAV")
}

enum class FilesScreenSourceConnectionInteraction(val rawValue: String) {
    CANCEL("cancel"),
    NAME("name"),
    ADDRESS("address"),
    USERNAME("username"),
    PASSWORD("password"),
    GUEST("guest"),
    CONNECT("connect")
}

enum class FilesScreenManageAction(val rawValue: String, val title: String) {
    ADD_FILES("addFiles", "Add Files"),
    ADD_FOLDER("addFolder", "Add Folder"),
    NEW_FOLDER("newFolder", "New Library Folder"),
    SELECT_MULTIPLE("selectMultiple", "Select Multiple")
}

sealed interface FilesScreenReachabilityAction {
    val probeName: String

    data class SourceConnection(
        val kind: SourceConnectionKind,
        val interaction: FilesScreenSourceConnectionInteraction
    ) : FilesScreenReachabilityAction {
        override val probeName: String = "sourceConnection.${kind.rawValue}.${interaction.rawValue}"
    }

    data class Manage(val action: FilesScreenManageAction) : FilesScreenReachabilityAction {
        override val probeName: String = "manage.${action.rawValue}"
    }

    data class SidebarAddSource(val kind: SourceConnectionKind) : FilesScreenReachabilityAction {
        override val probeName: String = "sidebar.add.${kind.rawValue}"
    }
}

class FilesScreenViewStateModel {
    var isCreatingFolder: Boolean = false
    var newFolderName: String = ""
    var folderToRename: LibraryFolder? = null
    var renamedFolderName: String = ""

    fun applyDebugAlertField(field: FilesScreenAlertField, value: String): Boolean {
        return when (field) {
            FilesScreenAlertField.NEW_FOLDER_NAME -> {
                if (!isCreatingFolder) return false
                newFolderName = value
                true
            }
            FilesScreenAlertField.RENAME_FOLDER_NAME -> {
                if (folderToRename == null) return false
                renamedFolderName = value
                true
            }
        }
    }

    companion object {
        const val REMOVE_FOLDER_CONFIRMATION: String =
            "Remove this library folder and its subfolders? Their media references will move to the parent location. Original media will not be changed."
    }
}

data class FileListGroupItem(
    val id: String,
    val title: String,
    val metadata: String? = null,
    val accessibilityLabel: String? = null
) {
    val resolvedAccessibilityLabel: String
        get() = accessibilityLabel ?: title

    companion object {
        fun video(
            id: String? = null,
            title: String,
            fileSize: String,
            duration: String,
            badges: List<String> = emptyList(),
            accessibilityLabel: String? = null
        ): FileListGroupItem {
            return FileListGroupItem(
                id = id ?: "video-$title",
                title = title,
                metadata = (badges + listOf(fileSize, duration)).joinToString(" · "),
                accessibilityLabel = accessibilityLabel
            )
        }
    }
}

data class DirectoryListingResult(
    val files: List<MediaFileEntry>,
    val folders: List<MediaFileEntry>
)

interface MediaLibraryFileSource {
    var ownerDataSourceId: String
    val connectionStatus: SourceConnectionStatus
    suspend fun connect(info: RemoteConnectionInfo)
    fun disconnect()
    suspend fun listDirectorySinglePass(path: String): DirectoryListingResult
    suspend fun listContents(path: String): List<MediaFileEntry>
    suspend fun listFolders(path: String): List<MediaFileEntry>
    suspend fun listSubtitleFiles(path: String): List<MediaFileEntry>
    suspend fun resolvePlayableUrl(entry: MediaFileEntry): String
    suspend fun bluRayDiscSource(folder: MediaFileEntry): BluRayDiscSource? = null
}

class FakeFileDataSourceError(override val message: String) : Exception(message)

class FakeFileDataSource(
    override var ownerDataSourceId: String = UUID.randomUUID().toString(),
    private val failureMode: FailureMode = FailureMode.None,
    private val catalog: Catalog = Catalog.DEMO
) : MediaLibraryFileSource {
    sealed interface FailureMode {
        data object None : FailureMode
        data class ListingFails(val message: String) : FailureMode
    }

    data class FileSeed(
        val name: String,
        val sizeInBytes: Long,
        val modifiedEpochSec: Long,
        val extension: String
    ) {
        constructor(name: String, gigabytes: Double, daysAgo: Int) : this(
            name = name,
            sizeInBytes = (gigabytes * 1_000_000_000.0).toLong(),
            modifiedEpochSec = EPOCH_BASE - daysAgo.toLong() * 86_400L,
            extension = extensionOfName(name)
        )

        fun makeEntry(parentPath: String, sourceId: String): MediaFileEntry {
            val childPath = if (parentPath == "/") "/$name" else "$parentPath/$name"
            return MediaFileEntry(
                id = "$sourceId:$childPath",
                sourceId = sourceId,
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = name,
                path = fakeUrl(childPath),
                isDirectory = false,
                isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(name),
                sizeBytes = sizeInBytes,
                modifiedEpochSec = modifiedEpochSec
            )
        }

        companion object {
            private const val EPOCH_BASE: Long = 1_704_067_200L

            fun fakeUrl(path: String): String {
                val encoded = path.split("/").joinToString("/") { segment ->
                    if (segment.isEmpty()) "" else URI(null, null, "/$segment", null).rawPath.removePrefix("/")
                }
                return "fake://local$encoded"
            }
        }
    }

    data class Catalog(
        val filesByPath: Map<String, List<FileSeed>>,
        val folderNamesByPath: Map<String, List<String>>
    ) {
        fun files(path: String, sourceId: String): List<MediaFileEntry> {
            return filesByPath[path].orEmpty().map { it.makeEntry(path, sourceId) }
        }

        fun folders(path: String, sourceId: String): List<MediaFileEntry> {
            return folderNamesByPath[path].orEmpty().map { name ->
                val childPath = if (path == "/") "/$name" else "$path/$name"
                MediaFileEntry(
                    id = "$sourceId:$childPath",
                    sourceId = sourceId,
                    sourceKind = FileSourceKind.LOCAL_FOLDER,
                    name = name,
                    path = childPath,
                    isDirectory = true,
                    sizeBytes = 0L,
                    modifiedEpochSec = 0L,
                    modifiedEpochSecNullable = null
                )
            }
        }

        companion object {
            val DEMO: Catalog = Catalog(
                filesByPath = mapOf(
                    "/" to listOf(
                        FileSeed("Interstellar.mkv", 42.8, 3),
                        FileSeed("The Matrix.mkv", 38.2, 12),
                        FileSeed("Dune Part Two.mkv", 56.1, 1),
                        FileSeed("Arrival.mkv", 28.4, 30),
                        FileSeed("Blade Runner 2049.mkv", 45.6, 7),
                        FileSeed("Ex Machina.mov", 22.7, 21),
                        FileSeed("Gravity.mkv", 18.9, 45),
                        FileSeed("2001 A Space Odyssey.mkv", 35.1, 60),
                        FileSeed("The Martian.mkv", 31.5, 5)
                    ),
                    "/Documentaries" to listOf(
                        FileSeed("Cosmos.mkv", 12.4, 9),
                        FileSeed("Planet Earth.mkv", 64.2, 15)
                    )
                ),
                folderNamesByPath = mapOf("/" to listOf("Documentaries", "Empty"))
            )

            val DEMO_DEEP: Catalog = Catalog(
                filesByPath = mapOf(
                    "/" to listOf(
                        FileSeed("Interstellar.mkv", 42.8, 3),
                        FileSeed("Dune Part Two.mkv", 56.1, 1),
                        FileSeed("Arrival.mkv", 28.4, 30)
                    ),
                    "/Movies" to listOf(FileSeed("The Martian.mkv", 31.5, 5)),
                    "/Movies/Sci-Fi" to listOf(
                        FileSeed("Blade Runner 2049.mkv", 45.6, 7),
                        FileSeed("Ex Machina.mov", 22.7, 21),
                        FileSeed("2001 A Space Odyssey.mkv", 35.1, 60)
                    ),
                    "/Movies/Sci-Fi/Series" to listOf(
                        FileSeed("Foundation S01E01.mkv", 8.2, 14),
                        FileSeed("Foundation S01E02.mkv", 8.6, 13),
                        FileSeed("Foundation S01E03.mkv", 8.4, 12)
                    ),
                    "/Movies/Drama" to listOf(
                        FileSeed("Oppenheimer.mkv", 61.3, 8),
                        FileSeed("The Whale.mkv", 19.7, 40)
                    ),
                    "/Movies/Animation" to listOf(
                        FileSeed("Spirited Away.mkv", 24.1, 90),
                        FileSeed("Akira.mkv", 27.8, 120)
                    ),
                    "/Documentaries" to listOf(
                        FileSeed("Cosmos.mkv", 12.4, 9),
                        FileSeed("Planet Earth.mkv", 64.2, 15)
                    ),
                    "/Concerts" to listOf(FileSeed("Live at Pompeii.mkv", 33.0, 50))
                ),
                folderNamesByPath = mapOf(
                    "/" to listOf("Movies", "Documentaries", "Concerts", "Empty"),
                    "/Movies" to listOf("Sci-Fi", "Drama", "Animation"),
                    "/Movies/Sci-Fi" to listOf("Series"),
                    "/Concerts" to listOf("Empty Nested")
                )
            )
        }
    }

    override var connectionStatus: SourceConnectionStatus = SourceConnectionStatus.DISCONNECTED
        private set

    override suspend fun connect(info: RemoteConnectionInfo) {
        connectionStatus = SourceConnectionStatus.CONNECTING
        connectionStatus = SourceConnectionStatus.CONNECTED
    }

    override fun disconnect() {
        connectionStatus = SourceConnectionStatus.DISCONNECTED
    }

    override suspend fun listDirectorySinglePass(path: String): DirectoryListingResult {
        throwIfFailing()
        val normalized = normalizePath(path)
        val files = catalog.files(normalized, ownerDataSourceId).filter { MediaFileFilter.playable.matchesName(it.name) }
        val folders = catalog.folders(normalized, ownerDataSourceId)
        return DirectoryListingResult(files = files, folders = folders)
    }

    override suspend fun listContents(path: String): List<MediaFileEntry> {
        throwIfFailing()
        return catalog.files(normalizePath(path), ownerDataSourceId).filter { MediaFileFilter.playable.matchesName(it.name) }
    }

    override suspend fun listSubtitleFiles(path: String): List<MediaFileEntry> {
        throwIfFailing()
        return catalog.files(normalizePath(path), ownerDataSourceId).filter { MediaFileFilter.externalSubtitles.matchesName(it.name) }
    }

    override suspend fun listFolders(path: String): List<MediaFileEntry> {
        throwIfFailing()
        return catalog.folders(normalizePath(path), ownerDataSourceId)
    }

    override suspend fun resolvePlayableUrl(entry: MediaFileEntry): String = entry.path

    private fun normalizePath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == ".") return "/"
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun throwIfFailing() {
        if (failureMode is FailureMode.ListingFails) {
            connectionStatus = SourceConnectionStatus.failed(RemoteConnectionFailure.SERVER_UNREACHABLE)
            throw FakeFileDataSourceError(failureMode.message)
        }
    }
}
