package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

interface LibrarySnapshotStore {
    fun load(): LibrarySnapshot?
    fun save(snapshot: LibrarySnapshot)
}

class FileLibrarySnapshotStore(
    private val libraryFile: File
) : LibrarySnapshotStore {
    override fun load(): LibrarySnapshot? {
        if (!libraryFile.exists()) return null
        return LibrarySnapshotCodec.decodeWithPartialRecovery(libraryFile.readText(Charsets.UTF_8))
    }

    override fun save(snapshot: LibrarySnapshot) {
        libraryFile.parentFile?.mkdirs()
        libraryFile.writeText(LibrarySnapshotCodec.encode(snapshot), Charsets.UTF_8)
    }
}

class LibraryArtworkStore(
    private val rootDir: File
) {
    fun store(mediaStorageKey: String, bytes: ByteArray): File {
        rootDir.mkdirs()
        val target = fileFor(mediaStorageKey)
        target.writeBytes(bytes)
        return target
    }

    fun loadFile(mediaStorageKey: String): File? {
        val target = fileFor(mediaStorageKey)
        return target.takeIf { it.isFile }
    }

    private fun fileFor(mediaStorageKey: String): File {
        val safe = sha256HexBytes(mediaStorageKey.toByteArray(Charsets.UTF_8))
        return File(rootDir, "$safe.img")
    }
}

data class LibrarySelection(
    val isActive: Boolean = false,
    val ids: Set<String> = emptySet()
) {
    fun toggled(id: String): LibrarySelection {
        return copy(ids = if (id in ids) ids - id else ids + id)
    }

    companion object {
        val INACTIVE: LibrarySelection = LibrarySelection()
        val ACTIVE: LibrarySelection = LibrarySelection(isActive = true)
    }
}

data class LibraryUiState(
    val snapshot: LibrarySnapshot = LibrarySnapshot(),
    val currentFolderId: String? = null,
    val backStack: List<String?> = emptyList(),
    val forwardStack: List<String?> = emptyList(),
    val libraryMode: Boolean = false,
    val errorMessage: String? = null,
    val selection: LibrarySelection = LibrarySelection.INACTIVE,
    val referenceArtworkFiles: Map<String, File> = emptyMap()
) {
    val currentFolder: LibraryFolder?
        get() = currentFolderId?.let { snapshot.folder(it) }

    val isSelecting: Boolean
        get() = selection.isActive

    val selectedReferences: List<MediaReference>
        get() = references.filter { it.id in selection.ids }

    val canSelectReferences: Boolean
        get() = libraryMode && references.isNotEmpty()

    val folders: List<LibraryFolder>
        get() = snapshot.foldersIn(currentFolderId).sortedWith(compareBy(NaturalMediaNameOrder) { it.name })

    val references: List<MediaReference>
        get() = snapshot.referencesIn(currentFolderId).sortedWith(compareBy(NaturalMediaNameOrder) { it.name })

    val allFolders: List<LibraryFolder>
        get() = collectFolders(null)

    val breadcrumbs: List<LibraryFolder>
        get() {
            val chain = mutableListOf<LibraryFolder>()
            val visited = mutableSetOf<String>()
            var cursor = currentFolder
            while (cursor != null && visited.add(cursor.id)) {
                chain += cursor
                val parentId = cursor.parentId
                cursor = parentId?.let { snapshot.folder(it) }
            }
            return chain.asReversed()
        }

    val title: String
        get() = breadcrumbs.joinToString(" / ") { it.name }.ifBlank { DEFAULT_LIBRARY_TITLE }

    val currentFolderName: String
        get() = currentFolder?.name ?: DEFAULT_LIBRARY_TITLE

    val canGoBack: Boolean
        get() = currentFolderId != null || backStack.isNotEmpty()

    val canGoForward: Boolean
        get() = forwardStack.isNotEmpty()

    fun artworkFile(reference: MediaReference): File? = referenceArtworkFiles[reference.id]

    fun withLocation(
        folderId: String?,
        backStack: List<String?> = this.backStack,
        forwardStack: List<String?> = this.forwardStack
    ): LibraryUiState {
        return copy(
            currentFolderId = folderId,
            backStack = backStack,
            forwardStack = forwardStack,
            errorMessage = null,
            selection = if (folderId == currentFolderId) selection else LibrarySelection.INACTIVE
        )
    }

    fun withLibraryMode(active: Boolean): LibraryUiState {
        return copy(libraryMode = active, errorMessage = null, selection = LibrarySelection.INACTIVE)
    }

    private fun collectFolders(parentId: String?): List<LibraryFolder> {
        return snapshot.foldersIn(parentId).flatMap { listOf(it) + collectFolders(it.id) }
    }

    companion object {
        const val DEFAULT_LIBRARY_TITLE = "Media Library"
    }
}

class LibraryController(
    private val libraryFile: File? = null,
    private val store: LibrarySnapshotStore? = libraryFile?.let(::FileLibrarySnapshotStore),
    private val artworkStore: LibraryArtworkStore? = null,
    private val sourceSubtitleDiscovery: (suspend (sourceId: String, path: String, reference: MediaReference) -> List<ResolvedExternalSubtitleSource>)? = null,
    deferInitialLoad: Boolean = false
) {
    companion object {
        const val NO_DOCUMENT_MESSAGE: String = "The picked document cannot be read."
    }

    private val initialLoadLock = Any()
    @Volatile
    private var initialLibraryLoaded: Boolean = false
    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    init {
        if (!deferInitialLoad) {
            ensureInitialLibraryLoaded()
        }
    }

    fun prewarm() {
        ensureInitialLibraryLoaded()
    }

    private fun ensureInitialLibraryLoaded() {
        if (initialLibraryLoaded) return
        synchronized(initialLoadLock) {
            if (initialLibraryLoaded) return
            initialLibraryLoaded = true
            load()
        }
    }

    fun enterLibrary() {
        _state.value = _state.value.withLibraryMode(true)
    }

    fun exitLibrary() {
        _state.value = _state.value.withLibraryMode(false)
    }

    fun openFolder(folderId: String) {
        val current = _state.value
        val target = current.snapshot.folder(folderId) ?: run {
            reportFolderGone()
            return
        }
        if (current.currentFolderId == target.id) return
        _state.value = current.withLocation(
            folderId = target.id,
            backStack = current.backStack + current.currentFolderId,
            forwardStack = emptyList()
        )
    }

    fun navigateToRoot() {
        val current = _state.value
        if (current.currentFolderId == null) return
        _state.value = current.withLocation(
            folderId = null,
            backStack = current.backStack + current.currentFolderId,
            forwardStack = emptyList()
        )
    }

    fun navigateUp(): Boolean {
        val current = _state.value
        val folderId = current.currentFolderId ?: return false
        val parentId = current.snapshot.folder(folderId)?.parentId
        _state.value = current.withLocation(
            folderId = parentId,
            backStack = current.backStack + folderId,
            forwardStack = emptyList()
        )
        return true
    }

    fun navigateBack(): Boolean {
        val current = _state.value
        val back = current.backStack
        if (back.isEmpty()) return false
        _state.value = current.withLocation(
            folderId = back.last(),
            backStack = back.dropLast(1),
            forwardStack = current.forwardStack + current.currentFolderId
        )
        return true
    }

    fun navigateForward(): Boolean {
        val current = _state.value
        val forward = current.forwardStack
        if (forward.isEmpty()) return false
        _state.value = current.withLocation(
            folderId = forward.last(),
            backStack = current.backStack + current.currentFolderId,
            forwardStack = forward.dropLast(1)
        )
        return true
    }

    fun createFolder(name: String): FolderCreation {
        ensureInitialLibraryLoaded()
        val creation = _state.value.snapshot.createFolder(name, _state.value.currentFolderId)
        if (creation is FolderCreation.Created) {
            if (!applyAtomically(creation.snapshot)) {
                return FolderCreation.Rejected(LibraryFolderError.FOLDER_NOT_FOUND)
            }
        }
        return creation
    }

    fun importDirectory(scan: DirectoryScan): Boolean {
        ensureInitialLibraryLoaded()
        return when (val creation = _state.value.snapshot.importDirectory(scan, _state.value.currentFolderId)) {
            is FolderCreation.Rejected -> reportError(libraryFolderErrorMessage(creation.error))
            is FolderCreation.Created -> {
                val previous = _state.value.currentFolderId
                if (!applyAtomically(creation.snapshot)) return false
                _state.value = _state.value.withLocation(
                    folderId = creation.folder.id,
                    backStack = _state.value.backStack + previous,
                    forwardStack = emptyList()
                )
                true
            }
        }
    }

    fun addLocalDirectory(rootDir: File): Boolean {
        ensureInitialLibraryLoaded()
        return runCatching {
            val scan = LocalDirectoryScanner.scan(rootDir)
            when (val creation = _state.value.snapshot.importDirectory(scan, _state.value.currentFolderId)) {
                is FolderCreation.Rejected -> reportError(libraryFolderErrorMessage(creation.error))
                is FolderCreation.Created -> {
                    if (creation.snapshot == _state.value.snapshot) {
                        _state.value = _state.value.copy(errorMessage = null)
                        true
                    } else {
                        applyAtomically(creation.snapshot)
                    }
                }
            }
        }.getOrElse { err ->
            reportError(err.message ?: err.javaClass.simpleName)
        }
    }

    fun addFile(sourceId: String, path: String): Boolean {
        if (path.isBlank()) return reportError("This file has no path.")
        val reference = newMediaReference(sourceId = sourceId, path = path)
        return addReferences(listOf(reference))
    }

    fun addDocuments(references: List<MediaReference>): Boolean {
        if (references.isEmpty()) return reportError(NO_DOCUMENT_MESSAGE)
        return addReferences(references)
    }

    fun reportError(message: String): Boolean {
        _state.value = _state.value.copy(errorMessage = message)
        return false
    }

    fun removeReferences(ids: Set<String>) {
        ensureInitialLibraryLoaded()
        if (ids.isEmpty()) return
        applyAtomically(_state.value.snapshot.removeReferences(ids))
    }

    fun beginReferenceSelection(): Boolean {
        if (!_state.value.canSelectReferences) return false
        _state.value = _state.value.copy(selection = LibrarySelection.ACTIVE, errorMessage = null)
        return true
    }

    fun toggleReferenceSelection(referenceId: String) {
        val state = _state.value
        if (!state.isSelecting) return
        if (state.references.none { it.id == referenceId }) return
        _state.value = state.copy(selection = state.selection.toggled(referenceId))
    }

    fun cancelReferenceSelection() {
        _state.value = _state.value.copy(selection = LibrarySelection.INACTIVE)
    }

    fun deleteSelectedReferences(): Boolean {
        val state = _state.value
        if (!state.isSelecting) return false
        val ids = state.selectedReferences.map { it.id }.toSet()
        if (ids.isEmpty()) return false
        removeReferences(ids)
        _state.value = _state.value.copy(
            selection = if (_state.value.references.isEmpty()) LibrarySelection.INACTIVE else LibrarySelection.ACTIVE
        )
        return true
    }

    fun renameFolder(id: String, name: String): Boolean {
        ensureInitialLibraryLoaded()
        val snapshot = _state.value.snapshot
        val target = snapshot.folder(id) ?: return reportFolderGone()
        val problem = snapshot.folderNameProblem(name, target.parentId, excluding = id)
        if (problem != null) return reportError(libraryFolderErrorMessage(problem))
        val next = snapshot.renameFolder(id, name) ?: return reportFolderGone()
        return applyAtomically(next)
    }

    fun removeFolder(id: String) {
        ensureInitialLibraryLoaded()
        val snapshot = _state.value.snapshot
        val target = snapshot.folder(id) ?: return
        val next = snapshot.removeFolder(id)
        val current = _state.value.currentFolderId
        val nextCurrent = if (current != null && next.folder(current) == null) target.parentId else current
        if (!applyAtomically(next)) return
        _state.value = _state.value.withLocation(
            folderId = nextCurrent,
            backStack = _state.value.backStack.filter { it == null || next.folder(it) != null },
            forwardStack = _state.value.forwardStack.filter { it == null || next.folder(it) != null }
        )
    }

    fun moveReferences(ids: Set<String>, folderId: String?): Boolean {
        ensureInitialLibraryLoaded()
        val next = _state.value.snapshot.moveReferences(ids, folderId)
            ?: return reportFolderGone()
        return applyAtomically(next)
    }

    fun loadViewingStatesForCurrentFolder() {
        val store = artworkStore ?: return
        val currentRefs = _state.value.references
        val retained = LinkedHashMap(_state.value.referenceArtworkFiles)
        for (ref in currentRefs) {
            val identity = identityFor(ref) ?: continue
            val file = store.loadFile(identity.storageKey)
            if (file != null) {
                retained[ref.id] = file
            } else {
                retained.remove(ref.id)
            }
        }
        _state.value = _state.value.copy(referenceArtworkFiles = retained)
    }

    fun forgetArtwork() {
        _state.value = _state.value.copy(referenceArtworkFiles = emptyMap())
    }

    fun artworkFile(reference: MediaReference): File? = _state.value.artworkFile(reference)

    fun playbackItemFor(reference: MediaReference): LibraryPlaybackItem {
        val locator = reference.locator()
        val urlOrPath: String
        val discovery: ExternalSubtitleDiscovery?
        when (locator) {
            is MediaReferenceLocator.DirectoryRelative -> {
                val root = File(locator.rootPath)
                val resolvedFile = SafeFileReferenceResolver.resolve(root, locator.relativePath)
                urlOrPath = resolvedFile.absolutePath
                discovery = ExternalSubtitleDiscovery {
                    val parentDir = resolvedFile.parentFile ?: return@ExternalSubtitleDiscovery emptyList()
                    val siblings = parentDir.listFiles()?.filter { it.isFile }.orEmpty().map { f ->
                        MediaFileEntry(
                            id = f.absolutePath,
                            sourceId = "",
                            sourceKind = FileSourceKind.LOCAL_FOLDER,
                            name = f.name,
                            path = f.absolutePath,
                            isDirectory = false,
                            sizeBytes = f.length(),
                            modifiedEpochSec = f.lastModified() / 1000L
                        )
                    }
                    ExternalSubtitleAssociation.matching(resolvedFile.name, siblings).map { sub ->
                        val subFile = File(sub.path)
                        val versioned = LibraryVersionedMediaIdentity.local(subFile)
                        val id = versioned?.mediaIdentity?.storageKey
                            ?: LibraryMediaIdentity.localPathFallback(subFile.canonicalPath).storageKey
                        ResolvedExternalSubtitleSource(
                            id = id,
                            pathOrUrl = subFile.canonicalPath,
                            displayName = sub.name,
                            versionedIdentity = versioned
                        )
                    }
                }
            }
            is MediaReferenceLocator.FilePath -> {
                if (reference.sourceId.isNotEmpty()) {
                    urlOrPath = locator.path
                    val sourceDiscovery = sourceSubtitleDiscovery
                    discovery = if (sourceDiscovery != null) {
                        ExternalSubtitleDiscovery {
                            runCatching { sourceDiscovery(reference.sourceId, locator.path, reference) }.getOrDefault(emptyList())
                        }
                    } else {
                        null
                    }
                } else {
                    val file = File(locator.path)
                    urlOrPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                    discovery = null
                }
            }
            is MediaReferenceLocator.Document -> {
                urlOrPath = locator.contentUri
                discovery = null
            }
            null -> throw IOException(SafeFileReferenceResolver.UNAVAILABLE_MESSAGE)
        }
        return LibraryPlaybackItem(
            id = reference.id,
            urlOrPath = urlOrPath,
            displayName = reference.name,
            stableIdentifier = "media-library/${reference.id}|${reference.sizeBytes}|local",
            sizeInBytes = reference.sizeBytes,
            collectionOrigin = MediaCollectionOrigin.MEDIA_LIBRARY,
            externalSubtitleDiscovery = discovery
        )
    }

    fun resetCleanState() {
        synchronized(initialLoadLock) {
            initialLibraryLoaded = true
        }
        libraryFile?.delete()
        _state.value = LibraryUiState()
    }

    private fun identityFor(reference: MediaReference): LibraryMediaIdentity? {
        if (reference.sourceId.isNotEmpty()) {
            val sourceKey = reference.remoteSourceKey ?: "legacy:${reference.sourceId.lowercase()}"
            return LibraryMediaIdentity.remote(sourceKey, reference.path)
        }
        val locator = reference.locator()
        return when (locator) {
            is MediaReferenceLocator.DirectoryRelative -> {
                val resolved = runCatching { SafeFileReferenceResolver.resolve(File(locator.rootPath), locator.relativePath) }.getOrNull()
                resolved?.let { LibraryMediaIdentity.localPathFallback(it.canonicalPath) }
            }
            is MediaReferenceLocator.FilePath -> {
                val f = File(locator.path)
                val canonical = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                LibraryMediaIdentity.localPathFallback(canonical)
            }
            is MediaReferenceLocator.Document -> LibraryMediaIdentity.localPathFallback(locator.contentUri)
            null -> null
        }
    }

    private fun applyAtomically(snapshot: LibrarySnapshot): Boolean {
        val targetStore = store
        if (targetStore != null) {
            val saved = runCatching { targetStore.save(snapshot) }
            if (saved.isFailure) {
                val err = saved.exceptionOrNull()
                reportError(err?.message ?: err?.javaClass?.simpleName ?: "Failed to save library.")
                return false
            }
        }
        _state.value = _state.value.copy(snapshot = snapshot, errorMessage = null)
        return true
    }

    private fun addReferences(references: List<MediaReference>): Boolean {
        ensureInitialLibraryLoaded()
        var working = _state.value.snapshot
        for (reference in references) {
            working = working.addReference(reference, _state.value.currentFolderId) ?: return reportFolderGone()
        }
        return applyAtomically(working)
    }

    private fun reportFolderGone(): Boolean {
        return reportError(libraryFolderErrorMessage(LibraryFolderError.FOLDER_NOT_FOUND))
    }

    private fun load() {
        val targetStore = store ?: return
        runCatching {
            val snapshot = targetStore.load() ?: return
            _state.value = _state.value.copy(snapshot = snapshot)
        }
    }
}
