package com.xiongzhipeng.enchron.medialibrary

data class ScannedDirectory(
    val relativePath: String,
    val name: String
)

data class ScannedFile(
    val relativePath: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val extension: String,
    val contentUri: String? = null,
    val path: String = ""
)

data class DirectoryScan(
    val name: String,
    val sourceIdentity: String,
    val directories: List<ScannedDirectory> = emptyList(),
    val files: List<ScannedFile> = emptyList()
)

data class SafDocument(
    val documentId: String,
    val contentUri: String,
    val relativePath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val isDirectory: Boolean
)

object SafTreeScan {
    const val DIRECTORY_MIME_TYPE: String = "vnd.android.document/directory"
    const val FALLBACK_ROOT_NAME: String = "Imported Folder"

    fun scan(sourceIdentity: String, rootName: String, documents: List<SafDocument>): DirectoryScan {
        val directories = documents
            .filter { it.isDirectory && it.relativePath.isNotBlank() }
            .map { ScannedDirectory(relativePath = it.relativePath, name = it.displayName) }
        val files = documents
            .filterNot { it.isDirectory }
            .filter { isPlayable(it.displayName) }
            .map { document ->
                ScannedFile(
                    relativePath = document.relativePath,
                    name = document.displayName,
                    sizeBytes = document.sizeBytes,
                    modifiedEpochSec = document.modifiedEpochSec,
                    extension = extensionOfName(document.displayName),
                    contentUri = document.contentUri
                )
            }
        return DirectoryScan(
            name = rootName,
            sourceIdentity = sourceIdentity,
            directories = directories,
            files = files
        )
    }

    fun isPlayable(name: String): Boolean {
        return extensionOfName(name) in MediaFileEntry.VIDEO_EXTENSIONS
    }

    fun rootName(displayName: String?, treeDocumentId: String): String {
        val named = displayName?.trim().orEmpty()
        if (named.isNotEmpty()) return named
        return treeDocumentId.substringAfterLast(':').trim().ifEmpty { FALLBACK_ROOT_NAME }
    }
}

object SafTreePaths {
    const val EXTERNAL_STORAGE_AUTHORITY: String = "com.android.externalstorage.documents"
    private const val VOLUME_ROOT_PREFIX = "/storage/"

    fun localPath(authority: String, treeDocumentId: String, primaryRoot: String): String? {
        if (authority != EXTERNAL_STORAGE_AUTHORITY) return null
        val separator = treeDocumentId.indexOf(':')
        if (separator < 0) return null
        val volume = treeDocumentId.substring(0, separator)
        if (volume.isBlank()) return null
        val relative = treeDocumentId.substring(separator + 1).trim('/')
        val root = if (volume.equals("primary", ignoreCase = true)) {
            primaryRoot.trimEnd('/')
        } else {
            "$VOLUME_ROOT_PREFIX$volume"
        }
        if (root.isBlank()) return null
        return if (relative.isEmpty()) root else "$root/$relative"
    }
}
