package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

@Serializable
data class LibraryFolder(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val createdAtEpochMs: Long? = null
)

@Serializable
enum class MediaReferenceContent {
    MEDIA_FILE,
    BLURAY_DISC
}

@Serializable
data class MediaReference(
    val id: String,
    val name: String,
    val sourceId: String = "",
    val path: String = "",
    val contentUri: String? = null,
    val sizeBytes: Long = 0L,
    val modifiedEpochSec: Long = 0L,
    val extension: String = "",
    val isBluRayDisc: Boolean = false,
    val remoteEntityTag: String? = null,
    val remoteSourceKey: String? = null,
    val content: MediaReferenceContent = MediaReferenceContent.MEDIA_FILE,
    val bookmarkRootPath: String? = null,
    val relativePath: String = ""
) {
    val isBluRay: Boolean
        get() = isBluRayDisc || content == MediaReferenceContent.BLURAY_DISC
}

sealed interface MediaReferenceLocator {
    data class Document(val contentUri: String) : MediaReferenceLocator
    data class FilePath(val path: String) : MediaReferenceLocator
    data class DirectoryRelative(val rootPath: String, val relativePath: String) : MediaReferenceLocator
}

fun MediaReference.locator(): MediaReferenceLocator? {
    val document = contentUri?.trim().orEmpty()
    if (document.isNotEmpty()) return MediaReferenceLocator.Document(document)
    val root = bookmarkRootPath?.trim().orEmpty()
    if (root.isNotEmpty() && relativePath.isNotBlank()) {
        return MediaReferenceLocator.DirectoryRelative(rootPath = root, relativePath = relativePath)
    }
    if (path.isNotBlank()) return MediaReferenceLocator.FilePath(path)
    return null
}

@Serializable
data class LibraryEntry(
    val folderId: String? = null,
    val reference: MediaReference
)

@Serializable
data class ImportedDirectory(
    val rootFolderId: String,
    val sourceIdentity: String
)

@Serializable
data class LibrarySnapshot(
    val folders: List<LibraryFolder> = emptyList(),
    val entries: List<LibraryEntry> = emptyList(),
    val importedDirectories: List<ImportedDirectory> = emptyList()
)

enum class LibraryFolderError {
    EMPTY_NAME,
    DUPLICATE_NAME,
    FOLDER_NOT_FOUND
}

sealed interface FolderCreation {
    data class Created(val snapshot: LibrarySnapshot, val folder: LibraryFolder) : FolderCreation
    data class Rejected(val error: LibraryFolderError) : FolderCreation
}

fun libraryFolderErrorMessage(error: LibraryFolderError): String {
    return when (error) {
        LibraryFolderError.EMPTY_NAME -> "Folder name is required."
        LibraryFolderError.DUPLICATE_NAME -> "A library folder with this name already exists here."
        LibraryFolderError.FOLDER_NOT_FOUND -> "The library folder no longer exists."
    }
}

fun newLibraryFolder(name: String, parentId: String?): LibraryFolder {
    return LibraryFolder(
        id = UUID.randomUUID().toString(),
        name = name,
        parentId = parentId,
        createdAtEpochMs = System.currentTimeMillis()
    )
}

fun newMediaReference(sourceId: String, path: String): MediaReference {
    val name = path.substringAfterLast('/').ifBlank { path }
    val file = fileFor(path)
    val isBluRay = BluRayLibraryDetector.isBluRayIsoName(name)
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = name,
        sourceId = sourceId,
        path = path,
        sizeBytes = file?.length() ?: 0L,
        modifiedEpochSec = (file?.lastModified() ?: 0L) / 1000L,
        extension = extensionOfName(name),
        isBluRayDisc = isBluRay,
        content = if (isBluRay) MediaReferenceContent.BLURAY_DISC else MediaReferenceContent.MEDIA_FILE
    )
}

fun newDocumentReference(name: String, contentUri: String, sizeBytes: Long, modifiedEpochSec: Long): MediaReference {
    val resolvedName = name.trim().ifBlank { contentUri.substringAfterLast('/') }
    val isBluRay = BluRayLibraryDetector.isBluRayIsoName(resolvedName)
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = resolvedName,
        path = "",
        contentUri = contentUri,
        sizeBytes = sizeBytes,
        modifiedEpochSec = modifiedEpochSec,
        extension = extensionOfName(resolvedName),
        isBluRayDisc = isBluRay,
        content = if (isBluRay) MediaReferenceContent.BLURAY_DISC else MediaReferenceContent.MEDIA_FILE
    )
}

fun extensionOfName(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.length - 1) return ""
    return name.substring(dot + 1).lowercase()
}

private fun fileFor(path: String): File? {
    if (path.isBlank()) return null
    val file = File(path)
    return file.takeIf { it.isAbsolute && it.isFile }
}

fun LibrarySnapshot.folder(id: String): LibraryFolder? {
    return folders.firstOrNull { it.id == id }
}

fun LibrarySnapshot.foldersIn(parentId: String?): List<LibraryFolder> {
    return folders.filter { it.parentId == parentId }
}

fun LibrarySnapshot.referencesIn(folderId: String?): List<MediaReference> {
    return entries.filter { it.folderId == folderId }.map { it.reference }
}

fun LibrarySnapshot.nextReference(afterId: String): MediaReference? {
    val index = entries.indexOfFirst { it.reference.id == afterId }
    if (index < 0) return null
    val folderId = entries[index].folderId
    return entries.drop(index + 1).firstOrNull { it.folderId == folderId }?.reference
}

fun LibrarySnapshot.createFolder(named: String, parentId: String? = null): FolderCreation {
    folderNameProblem(named, parentId)?.let { return FolderCreation.Rejected(it) }
    val created = newLibraryFolder(named.trim(), parentId)
    return FolderCreation.Created(snapshot = copy(folders = folders + created), folder = created)
}

fun LibrarySnapshot.folderNameProblem(name: String, parentId: String?, excluding: String? = null): LibraryFolderError? {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return LibraryFolderError.EMPTY_NAME
    if (parentId != null && folder(parentId) == null) return LibraryFolderError.FOLDER_NOT_FOUND
    if (containsFolderNamed(trimmed, parentId, excluding)) return LibraryFolderError.DUPLICATE_NAME
    return null
}

fun LibrarySnapshot.renameFolder(id: String, name: String): LibrarySnapshot? {
    val target = folder(id) ?: return null
    if (folderNameProblem(name, target.parentId, excluding = id) != null) return null
    val trimmed = name.trim()
    return copy(folders = folders.map { if (it.id == id) it.copy(name = trimmed) else it })
}

fun LibrarySnapshot.removeFolder(id: String): LibrarySnapshot {
    val root = folder(id) ?: return this
    val removed = subtreeIds(id)
    return copy(
        folders = folders.filterNot { it.id in removed },
        entries = entries.map { entry ->
            if (entry.folderId != null && entry.folderId in removed) entry.copy(folderId = root.parentId) else entry
        },
        importedDirectories = importedDirectories.filterNot { it.rootFolderId in removed }
    )
}

fun LibrarySnapshot.addReference(reference: MediaReference, folderId: String?): LibrarySnapshot? {
    if (folderId != null && folder(folderId) == null) return null
    return copy(entries = entries + LibraryEntry(folderId = folderId, reference = reference))
}

fun LibrarySnapshot.removeReferences(ids: Set<String>): LibrarySnapshot {
    if (ids.isEmpty()) return this
    return copy(entries = entries.filterNot { it.reference.id in ids })
}

fun LibrarySnapshot.moveReferences(ids: Set<String>, folderId: String?): LibrarySnapshot? {
    if (folderId != null && folder(folderId) == null) return null
    if (ids.isEmpty()) return this
    return copy(entries = entries.map { if (it.reference.id in ids) it.copy(folderId = folderId) else it })
}

fun LibrarySnapshot.importDirectory(scan: DirectoryScan, parentId: String?): FolderCreation {
    val existing = importedDirectories
        .firstOrNull { it.sourceIdentity == scan.sourceIdentity }
        ?.let { folder(it.rootFolderId) }
    if (existing != null) return FolderCreation.Created(snapshot = this, folder = existing)

    val rootCreation = createFolder(scan.name, parentId)
    if (rootCreation is FolderCreation.Rejected) return rootCreation
    val createdRoot = rootCreation as FolderCreation.Created
    val rootFolder = createdRoot.folder
    var working = createdRoot.snapshot

    val folderIdsByPath = mutableMapOf("" to rootFolder.id)
    val orderedDirectories = scan.directories.sortedWith(
        compareBy<ScannedDirectory> { it.relativePath.count { char -> char == '/' } }
            .thenComparing(compareBy(NaturalMediaNameOrder) { it.relativePath })
    )
    for (directory in orderedDirectories) {
        val parentFolderId = folderIdsByPath[parentPathOf(directory.relativePath)]
            ?: return FolderCreation.Rejected(LibraryFolderError.FOLDER_NOT_FOUND)
        val created = when (val result = working.createFolder(directory.name, parentFolderId)) {
            is FolderCreation.Rejected -> return result
            is FolderCreation.Created -> result
        }
        working = created.snapshot
        folderIdsByPath[directory.relativePath] = created.folder.id
    }

    val orderedFiles = scan.files.sortedWith(compareBy(NaturalMediaNameOrder) { it.relativePath })
    for (file in orderedFiles) {
        val folderId = folderIdsByPath[parentPathOf(file.relativePath)]
            ?: return FolderCreation.Rejected(LibraryFolderError.FOLDER_NOT_FOUND)
        val reference = scannedMediaReference(file, scan.sourceIdentity)
        working = working.addReference(reference, folderId)
            ?: return FolderCreation.Rejected(LibraryFolderError.FOLDER_NOT_FOUND)
    }

    return FolderCreation.Created(
        snapshot = working.copy(
            importedDirectories = working.importedDirectories + ImportedDirectory(
                rootFolderId = rootFolder.id,
                sourceIdentity = scan.sourceIdentity
            )
        ),
        folder = rootFolder
    )
}

fun parentPathOf(relativePath: String): String {
    val slash = relativePath.lastIndexOf('/')
    return if (slash <= 0) "" else relativePath.substring(0, slash)
}

private fun scannedMediaReference(file: ScannedFile, sourceIdentity: String): MediaReference {
    val document = file.contentUri?.trim().orEmpty()
    val isDocument = document.isNotEmpty()
    val isBluRay = BluRayLibraryDetector.isBluRayIsoName(file.name)
    val rootPath = if (!isDocument && File(sourceIdentity).isDirectory) sourceIdentity else null
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = file.name,
        sourceId = "",
        path = if (isDocument) "" else file.path,
        contentUri = document.ifEmpty { null },
        sizeBytes = file.sizeBytes,
        modifiedEpochSec = file.modifiedEpochSec,
        extension = file.extension,
        isBluRayDisc = isBluRay,
        content = if (isBluRay) MediaReferenceContent.BLURAY_DISC else MediaReferenceContent.MEDIA_FILE,
        bookmarkRootPath = rootPath,
        relativePath = if (rootPath != null) file.relativePath else ""
    )
}

private fun LibrarySnapshot.subtreeIds(rootId: String): Set<String> {
    val removed = linkedSetOf(rootId)
    var changed = true
    while (changed) {
        changed = false
        folders.forEach { folder ->
            val parent = folder.parentId
            if (parent != null && parent in removed && folder.id !in removed) {
                removed += folder.id
                changed = true
            }
        }
    }
    return removed
}

private fun LibrarySnapshot.containsFolderNamed(name: String, parentId: String?, excluding: String?): Boolean {
    return folders.any { folder ->
        folder.id != excluding &&
            folder.parentId == parentId &&
            folder.name.equals(name, ignoreCase = true)
    }
}

object MediaLibrarySearch {
    fun matches(title: BluRayTitleItem, query: String): Boolean {
        return matchesVisibleName(title.displayName, query)
    }

    fun matches(folder: LibraryFolder, query: String): Boolean {
        return matchesVisibleName(folder.name, query)
    }

    fun matches(reference: MediaReference, query: String): Boolean {
        val visible = ExternalSubtitleAssociation.stemOfName(reference.name)
        return matchesVisibleName(visible, query)
    }

    private fun matchesVisibleName(name: String, query: String): Boolean {
        val normalized = query.trim()
        return normalized.isEmpty() || name.contains(normalized, ignoreCase = true)
    }
}

object LibrarySnapshotCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun encode(snapshot: LibrarySnapshot): String {
        return json.encodeToString(LibrarySnapshot.serializer(), snapshot)
    }

    fun decodeWithPartialRecovery(raw: String): LibrarySnapshot {
        val root = json.parseToJsonElement(raw).jsonObject
        val foldersElement = root["folders"] ?: root["allFolders"]
        val folders = if (foldersElement is JsonArray) {
            foldersElement.mapNotNull { elem ->
                runCatching { json.decodeFromJsonElement(LibraryFolder.serializer(), elem) }.getOrNull()
            }
        } else {
            emptyList()
        }
        val entriesElement = root["entries"]
        val entries = if (entriesElement is JsonArray) {
            entriesElement.mapNotNull { elem ->
                runCatching {
                    val obj = elem.jsonObject
                    val refObj = obj["reference"] as? JsonObject ?: return@runCatching null
                    val locatorObj = refObj["locator"] as? JsonObject
                    if (locatorObj != null && "photoAsset" in locatorObj) return@runCatching null
                    json.decodeFromJsonElement(LibraryEntry.serializer(), elem)
                }.getOrNull()
            }
        } else {
            emptyList()
        }
        val importedElement = root["importedDirectories"]
        val imported = if (importedElement is JsonArray) {
            importedElement.mapNotNull { elem ->
                runCatching { json.decodeFromJsonElement(ImportedDirectory.serializer(), elem) }.getOrNull()
            }
        } else {
            emptyList()
        }
        return LibrarySnapshot(folders = folders, entries = entries, importedDirectories = imported)
    }
}

class FileReferenceResolutionException(override val message: String) : Exception(message)

object SafeFileReferenceResolver {
    const val UNAVAILABLE_MESSAGE: String = "The original file is unavailable. Choose it again to restore access."

    fun resolve(rootDirectory: File, relativePath: String): File {
        if (relativePath.isEmpty()) {
            val canonical = runCatching { rootDirectory.canonicalFile }.getOrNull()
            if (canonical == null || !canonical.exists()) throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
            return canonical
        }
        if (relativePath.startsWith("/")) {
            throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        }
        val components = relativePath.split('/')
        if (components.any { it.isEmpty() || it == "." || it == ".." }) {
            throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        }
        val rootCanonical = runCatching { rootDirectory.canonicalFile }.getOrNull()
            ?: throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        var target = rootCanonical
        for (segment in components) {
            target = File(target, segment)
        }
        val targetCanonical = runCatching { target.canonicalFile }.getOrNull()
            ?: throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        val rootPath = rootCanonical.toPath()
        val targetPath = targetCanonical.toPath()
        if (targetPath.nameCount <= rootPath.nameCount || !targetPath.startsWith(rootPath)) {
            throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        }
        if (!targetCanonical.exists()) {
            throw FileReferenceResolutionException(UNAVAILABLE_MESSAGE)
        }
        return targetCanonical
    }
}

object LocalDirectoryScanner {
    fun scan(rootDirectory: File): DirectoryScan {
        if (!rootDirectory.exists() || !rootDirectory.isDirectory) {
            throw FileReferenceResolutionException("The selected folder is unavailable. Choose it again to restore access.")
        }
        val rootCanonical = rootDirectory.canonicalFile
        val rootPath = rootCanonical.toPath()
        val directories = mutableListOf<ScannedDirectory>()
        val files = mutableListOf<ScannedFile>()
        val seenRelative = linkedSetOf<String>()
        val queue = ArrayDeque<File>()
        queue.addLast(rootCanonical)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val children = current.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                val childPath = childCanonical.toPath()
                if (childPath.nameCount <= rootPath.nameCount || !childPath.startsWith(rootPath)) {
                    throw FileReferenceResolutionException("The selected folder contains an item outside its authorized directory.")
                }
                val relSegments = (rootPath.nameCount until childPath.nameCount).map { childPath.getName(it).toString() }
                if (relSegments.any { it.isEmpty() || it == "." || it == ".." || it.contains('/') }) {
                    throw FileReferenceResolutionException("The selected folder contains an item outside its authorized directory.")
                }
                val relativePath = relSegments.joinToString("/")
                if (!seenRelative.add(relativePath)) {
                    throw FileReferenceResolutionException("The selected folder contains duplicate relative paths.")
                }
                if (childCanonical.isDirectory) {
                    directories.add(ScannedDirectory(relativePath = relativePath, name = childCanonical.name))
                    queue.addLast(childCanonical)
                } else if (childCanonical.isFile && MediaFileFilter.playable.matchesName(childCanonical.name)) {
                    files.add(
                        ScannedFile(
                            relativePath = relativePath,
                            name = childCanonical.name,
                            sizeBytes = childCanonical.length(),
                            modifiedEpochSec = childCanonical.lastModified() / 1000L,
                            extension = extensionOfName(childCanonical.name),
                            path = childCanonical.absolutePath
                        )
                    )
                }
            }
        }
        return DirectoryScan(
            name = rootCanonical.name,
            sourceIdentity = rootCanonical.absolutePath,
            directories = directories,
            files = files
        )
    }
}
