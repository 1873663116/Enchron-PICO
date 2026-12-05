package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID

@Serializable
data class LibraryFolder(
    val id: String,
    val name: String,
    val parentId: String? = null,
    val createdAtEpochMs: Long = 0L
)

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
    val isBluRayDisc: Boolean = false
)

sealed interface MediaReferenceLocator {
    data class Document(val contentUri: String) : MediaReferenceLocator
    data class FilePath(val path: String) : MediaReferenceLocator
}

fun MediaReference.locator(): MediaReferenceLocator? {
    val document = contentUri?.trim().orEmpty()
    if (document.isNotEmpty()) return MediaReferenceLocator.Document(document)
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
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = name,
        sourceId = sourceId,
        path = path,
        sizeBytes = file?.length() ?: 0L,
        modifiedEpochSec = (file?.lastModified() ?: 0L) / 1000L,
        extension = extensionOfName(name),
        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(name)
    )
}

fun newDocumentReference(name: String, contentUri: String, sizeBytes: Long, modifiedEpochSec: Long): MediaReference {
    val resolvedName = name.trim().ifBlank { contentUri.substringAfterLast('/') }
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = resolvedName,
        path = "",
        contentUri = contentUri,
        sizeBytes = sizeBytes,
        modifiedEpochSec = modifiedEpochSec,
        extension = extensionOfName(resolvedName),
        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(resolvedName)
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
        val reference = scannedMediaReference(file)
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

private fun scannedMediaReference(file: ScannedFile): MediaReference {
    val document = file.contentUri?.trim().orEmpty()
    val isDocument = document.isNotEmpty()
    return MediaReference(
        id = UUID.randomUUID().toString(),
        name = file.name,
        sourceId = "",
        path = if (isDocument) "" else file.path,
        contentUri = document.ifEmpty { null },
        sizeBytes = file.sizeBytes,
        modifiedEpochSec = file.modifiedEpochSec,
        extension = file.extension,
        isBluRayDisc = BluRayLibraryDetector.isBluRayIsoName(file.name)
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
