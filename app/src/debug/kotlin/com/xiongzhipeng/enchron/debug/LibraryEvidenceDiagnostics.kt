package com.xiongzhipeng.enchron.debug

import com.xiongzhipeng.enchron.medialibrary.LibrarySnapshot
import com.xiongzhipeng.enchron.medialibrary.MediaReference
import com.xiongzhipeng.enchron.medialibrary.referencesIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.UUID

enum class StagedMediaFolderEntry {
    ROOT,
    BDMV
}

class StagedMediaFolder(
    inbox: File,
    directory: String,
    entry: StagedMediaFolderEntry
) {
    val directoryFile: File

    init {
        if (directory.isEmpty() || directory == "." || directory == ".." || directory.contains('/') || directory.contains('\\')) {
            throw IllegalArgumentException("The media directory name must be one direct TestMediaInbox child.")
        }
        val root = File(inbox, directory)
        val selected = if (entry == StagedMediaFolderEntry.ROOT) root else File(root, "BDMV")
        for (candidate in listOf(root, selected)) {
            val path = candidate.toPath()
            if (!Files.exists(path) || !Files.isDirectory(path) || Files.isSymbolicLink(path)) {
                throw IOException("The requested TestMediaInbox directory is unavailable or invalid: ${candidate.path}")
            }
        }
        directoryFile = selected
    }
}

@Serializable
data class ProductStateResetReceipt(
    val schema: String = SCHEMA_VALUE,
    val removedReferenceCount: Int,
    val removedFolderCount: Int,
    val removedManagedDefaultKeys: List<String>,
    val remainingReferenceCount: Int,
    val remainingFolderCount: Int,
    val remainingManagedDefaultKeys: List<String>,
    val createdFolderNames: List<String>
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.product-state-reset@1"

        fun create(
            removedReferenceCount: Int,
            removedFolderCount: Int,
            removedManagedDefaultKeys: List<String>,
            remainingReferenceCount: Int,
            remainingFolderCount: Int,
            remainingManagedDefaultKeys: List<String>,
            createdFolderNames: List<String>
        ): ProductStateResetReceipt {
            return ProductStateResetReceipt(
                schema = SCHEMA_VALUE,
                removedReferenceCount = removedReferenceCount,
                removedFolderCount = removedFolderCount,
                removedManagedDefaultKeys = removedManagedDefaultKeys.sorted(),
                remainingReferenceCount = remainingReferenceCount,
                remainingFolderCount = remainingFolderCount,
                remainingManagedDefaultKeys = remainingManagedDefaultKeys.sorted(),
                createdFolderNames = createdFolderNames.sorted()
            )
        }

        fun managedDefaultKeys(keys: Collection<String>): List<String> {
            return keys
                .filter { it.startsWith("enchron.") || it.startsWith("server-certificate-fingerprint.") }
                .sorted()
        }
    }
}

@Serializable
data class LibraryEvidenceSnapshot(
    val folders: List<Folder>,
    val references: List<Reference>,
    val stagedFiles: List<StagedFile>
) {
    @Serializable
    data class Folder(
        val id: String,
        val parentId: String? = null,
        val name: String
    )

    @Serializable
    data class Reference(
        val id: String,
        val folderId: String? = null,
        val name: String,
        val locatorKind: String,
        val sourceIdentity: String,
        val sourcePath: String,
        val sourceExists: Boolean? = null,
        val sourceDigest: String? = null,
        val sizeInBytes: Long
    )

    @Serializable
    data class StagedFile(
        val name: String,
        val sizeInBytes: Long,
        val digest: String
    )

    companion object {
        fun capture(snapshot: LibrarySnapshot, inboxDir: File): LibraryEvidenceSnapshot {
            val folders = snapshot.folders
                .map { Folder(id = it.id.lowercase(), parentId = it.parentId?.lowercase(), name = it.name) }
                .sortedBy { it.id }
            val locations = buildList<Pair<String?, MediaReference>> {
                snapshot.referencesIn(null).forEach { add(null to it) }
                snapshot.folders.forEach { folder ->
                    snapshot.referencesIn(folder.id).forEach { add(folder.id to it) }
                }
            }
            val refs = locations.map { (folderId, ref) -> buildReference(ref, folderId) }.sortedBy { it.id }
            val staged = (inboxDir.listFiles() ?: emptyArray())
                .filter { !it.name.startsWith(".") && Files.isRegularFile(it.toPath()) }
                .mapNotNull { file ->
                    val dig = fileDigest(file) ?: return@mapNotNull null
                    StagedFile(name = file.name, sizeInBytes = file.length(), digest = dig)
                }
                .sortedBy { it.name }
            return LibraryEvidenceSnapshot(folders = folders, references = refs, stagedFiles = staged)
        }

        private fun buildReference(reference: MediaReference, folderId: String?): Reference {
            val id = reference.id.lowercase()
            val folder = folderId?.lowercase()
            val isRemoteSource = reference.sourceId.isNotBlank()
            return if (isRemoteSource) {
                val identityInput = "sourceItem\u0000${reference.sourceId.lowercase()}\u0000${reference.path}"
                Reference(
                    id = id,
                    folderId = folder,
                    name = reference.name,
                    locatorKind = "sourceItem",
                    sourceIdentity = sha256(identityInput.toByteArray(Charsets.UTF_8)),
                    sourcePath = reference.path,
                    sourceExists = null,
                    sourceDigest = null,
                    sizeInBytes = reference.sizeBytes
                )
            } else {
                val file = File(reference.path)
                val exists = file.exists()
                Reference(
                    id = id,
                    folderId = folder,
                    name = reference.name,
                    locatorKind = "file",
                    sourceIdentity = sha256(reference.path.toByteArray(Charsets.UTF_8)),
                    sourcePath = file.path,
                    sourceExists = exists,
                    sourceDigest = if (exists && file.isFile) fileDigest(file) else null,
                    sizeInBytes = reference.sizeBytes
                )
            }
        }

        fun fileDigest(file: File): String? {
            if (!file.isFile) return null
            return runCatching { sha256(file.readBytes()) }.getOrNull()
        }

        fun sha256(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return "sha256:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}

class TestMediaDirectorySource(
    val directoryName: String,
    val mediaFileName: String,
    memberFileNames: List<String>
) {
    val memberFileNames: List<String>

    init {
        require(isDirectChildName(directoryName)) { "The media directory name must be one direct TestMediaInbox child." }
        require(isDirectChildName(mediaFileName)) { "The media file name must be one direct TestMediaInbox child." }
        val unique = LinkedHashSet<String>()
        for (name in memberFileNames) {
            require(isDirectChildName(name)) { "The directory member is not one direct TestMediaInbox file: $name." }
            require(unique.add(name)) { "The media directory contains a duplicate member name: $name." }
        }
        require(mediaFileName in unique) { "The media directory members must include the requested media file." }
        require(directoryName !in unique) { "The media directory name conflicts with one of its member files." }
        this.memberFileNames = unique.sorted()
    }

    fun materialize(inboxDir: File): File {
        val inboxPath = inboxDir.toPath()
        if (!Files.isDirectory(inboxPath) || Files.isSymbolicLink(inboxPath)) {
            throw IOException("TestMediaInbox is unavailable.")
        }
        val members = memberFileNames.map { name ->
            val file = File(inboxDir, name)
            val p = file.toPath()
            if (!Files.isRegularFile(p) || Files.isSymbolicLink(p)) {
                throw IOException("TestMediaInbox does not contain the regular staged file $name.")
            }
            file
        }
        val staging = File(inboxDir, ".enchron-directory-import-${UUID.randomUUID()}")
        if (!staging.mkdir()) {
            throw IOException("Failed to create staging directory.")
        }
        try {
            for (member in members) {
                member.copyTo(File(staging, member.name), overwrite = true)
            }
            val target = File(inboxDir, directoryName)
            if (target.exists()) {
                if (!target.isDirectory) {
                    throw IOException("The requested TestMediaInbox directory name is occupied by a file.")
                }
                target.deleteRecursively()
            }
            if (!staging.renameTo(target)) {
                throw IOException("Failed to move staged directory to ${target.path}")
            }
            return target
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    companion object {
        private fun isDirectChildName(value: String): Boolean {
            return value.isNotEmpty() &&
                value != "." &&
                value != ".." &&
                value.trim() == value &&
                !value.contains('/') &&
                !value.contains('\\')
        }
    }
}

@Serializable
data class DirectoryMediaImportReceipt(
    val schema: String = SCHEMA_VALUE,
    val directoryName: String,
    val mediaFileName: String,
    val memberFileNames: List<String>,
    val referenceId: String,
    val bookmarkRootPath: String,
    val bookmarkRootIsDirectory: Boolean,
    val mediaRelativePath: String,
    val mediaSourcePath: String
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.directory-media-import@1"

        fun create(
            source: TestMediaDirectorySource,
            referenceId: String,
            rootDir: File,
            mediaRelativePath: String
        ): DirectoryMediaImportReceipt {
            require(mediaRelativePath == source.mediaFileName && mediaRelativePath.isNotEmpty()) {
                "The imported media reference does not identify the requested directory media."
            }
            val canonicalRoot = rootDir.canonicalFile
            if (!canonicalRoot.isDirectory || Files.isSymbolicLink(canonicalRoot.toPath())) {
                throw IOException("The imported bookmark does not resolve to a directory.")
            }
            for (member in source.memberFileNames) {
                val f = File(canonicalRoot, member)
                if (!Files.isRegularFile(f.toPath()) || Files.isSymbolicLink(f.toPath())) {
                    throw IOException("The imported directory does not contain the regular member $member.")
                }
            }
            val mediaSource = File(canonicalRoot, mediaRelativePath).canonicalFile
            return DirectoryMediaImportReceipt(
                schema = SCHEMA_VALUE,
                directoryName = source.directoryName,
                mediaFileName = source.mediaFileName,
                memberFileNames = source.memberFileNames,
                referenceId = referenceId.lowercase(),
                bookmarkRootPath = canonicalRoot.path,
                bookmarkRootIsDirectory = true,
                mediaRelativePath = mediaRelativePath,
                mediaSourcePath = mediaSource.path
            )
        }
    }
}

class EmbyRuntimeIdentityCleanup(
    private val file: File,
    private val removeFile: (File) -> Unit = { target ->
        if (!target.exists()) {
            throw NoSuchFileException(target.path)
        }
        if (!target.delete()) {
            throw IOException("Delete failed for ${target.path}")
        }
    }
) {
    class CleanupException : IOException("The staged Emby runtime identity could not be removed.")

    suspend fun <T> perform(operation: suspend () -> T): T {
        val outcome = runCatching { operation() }
        try {
            removeFile(file)
        } catch (_: NoSuchFileException) {
        } catch (_: Throwable) {
            throw CleanupException()
        }
        return outcome.getOrThrow()
    }
}

enum class FileBrowserAlertField {
    NEW_FOLDER_NAME,
    RENAME_FOLDER_NAME
}

class FileBrowserAlertFieldRequest(
    val field: FileBrowserAlertField,
    val value: String
) {
    var wasHandled: Boolean = false
        private set

    fun handle(
        expectedField: FileBrowserAlertField,
        isPresented: Boolean,
        setter: (String) -> Unit
    ) {
        handle { reqField, reqValue ->
            if (reqField != expectedField || !isPresented) return@handle false
            setter(reqValue)
            true
        }
    }

    fun handle(apply: (FileBrowserAlertField, String) -> Boolean) {
        if (wasHandled) return
        if (apply(field, value)) {
            wasHandled = true
        }
    }
}

enum class FilesScreenFileImportKind {
    MEDIA_FILES,
    FOLDER
}

@Serializable
enum class SystemImportDeliveryDomain {
    FILES_PROVIDER_SECURITY_SCOPE
}

@Serializable
enum class SystemImportReturnedIdentityKind {
    FILES_PROVIDER_URL
}

@Serializable
enum class PersistentLibraryDeliveryOutcome {
    PERSISTED,
    FAILED
}

@Serializable
data class SystemImportDeliveryItem(
    val returnedIdentityKind: SystemImportReturnedIdentityKind,
    val returnedIdentity: String,
    val deliveredName: String,
    val byteCount: Long,
    val sha256: String
)

@Serializable
data class PersistentLibraryDeliveryReference(
    val id: String,
    val name: String
)

@Serializable
data class PersistentLibraryDelivery(
    val outcome: PersistentLibraryDeliveryOutcome,
    val references: List<PersistentLibraryDeliveryReference>,
    val errorDescription: String? = null
)

@Serializable
data class SystemImportDeliverySnapshot(
    val schema: String = SCHEMA_VALUE,
    val deliveryDomain: SystemImportDeliveryDomain,
    val items: List<SystemImportDeliveryItem>,
    val persistentLibraryDelivery: PersistentLibraryDelivery
) {
    fun encodeJson(): String = json.encodeToString(this)

    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.system-import-delivery@1"
        private val json = Json { encodeDefaults = true }
    }
}

object SystemImportDeliveryDiagnostics {
    private var pendingRequestId: String? = null
    private var pendingDomain: SystemImportDeliveryDomain? = null
    private var completedRequestId: String? = null
    private var completedFiles: List<File> = emptyList()
    var latestSnapshot: SystemImportDeliverySnapshot? = null
        private set

    fun reset() {
        pendingRequestId = null
        pendingDomain = null
        completedRequestId = null
        completedFiles = emptyList()
        latestSnapshot = null
    }

    fun beginRequest(domain: SystemImportDeliveryDomain): String {
        val id = UUID.randomUUID().toString()
        pendingRequestId = id
        pendingDomain = domain
        return id
    }

    fun discardRequest(requestId: String) {
        if (pendingRequestId == requestId) {
            pendingRequestId = null
            pendingDomain = null
        }
    }

    fun recordFileImporterCompletion(requestId: String, deliveredFiles: List<File>) {
        if (pendingRequestId != requestId) return
        completedRequestId = requestId
        completedFiles = deliveredFiles
        pendingRequestId = null
    }

    fun recordPersistentLibraryDelivery(
        deliveredFiles: List<File>,
        newReferences: List<MediaReference>,
        errorDescription: String?
    ) {
        val domain = pendingDomain ?: return
        if (completedRequestId == null) return
        val expectedPaths = completedFiles.map { it.canonicalPath }
        val actualPaths = deliveredFiles.map { it.canonicalPath }
        if (expectedPaths != actualPaths) return
        val items = deliveredFiles.map { file ->
            val canonical = file.canonicalFile
            val bytes = if (canonical.isFile) canonical.readBytes() else ByteArray(0)
            SystemImportDeliveryItem(
                returnedIdentityKind = SystemImportReturnedIdentityKind.FILES_PROVIDER_URL,
                returnedIdentity = canonical.path,
                deliveredName = canonical.name,
                byteCount = bytes.size.toLong(),
                sha256 = LibraryEvidenceSnapshot.sha256(bytes)
            )
        }
        latestSnapshot = SystemImportDeliverySnapshot(
            deliveryDomain = domain,
            items = items,
            persistentLibraryDelivery = PersistentLibraryDelivery(
                outcome = if (errorDescription == null) {
                    PersistentLibraryDeliveryOutcome.PERSISTED
                } else {
                    PersistentLibraryDeliveryOutcome.FAILED
                },
                references = newReferences.map {
                    PersistentLibraryDeliveryReference(id = it.id.lowercase(), name = it.name)
                },
                errorDescription = errorDescription
            )
        )
        completedRequestId = null
        completedFiles = emptyList()
    }
}

class FilesScreenFileImportCoordinator {
    var isPresented: Boolean = false
        private set
    var kind: FilesScreenFileImportKind = FilesScreenFileImportKind.MEDIA_FILES
        private set
    private var completion: ((Result<List<File>>) -> Unit)? = null
    private var diagnosticRequestId: String? = null

    fun present(kind: FilesScreenFileImportKind, completion: (Result<List<File>>) -> Unit) {
        this.kind = kind
        this.completion = completion
        diagnosticRequestId?.let { SystemImportDeliveryDiagnostics.discardRequest(it) }
        diagnosticRequestId = if (kind == FilesScreenFileImportKind.MEDIA_FILES) {
            SystemImportDeliveryDiagnostics.beginRequest(SystemImportDeliveryDomain.FILES_PROVIDER_SECURITY_SCOPE)
        } else {
            null
        }
        isPresented = true
    }

    fun deliver(result: Result<List<File>>) {
        isPresented = false
        val cb = completion
        completion = null
        val reqId = diagnosticRequestId
        diagnosticRequestId = null
        if (reqId != null) {
            result.fold(
                onSuccess = { files ->
                    SystemImportDeliveryDiagnostics.recordFileImporterCompletion(reqId, files)
                },
                onFailure = {
                    SystemImportDeliveryDiagnostics.discardRequest(reqId)
                }
            )
        }
        cb?.invoke(result)
    }
}
