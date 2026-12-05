package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File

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
    val selection: LibrarySelection = LibrarySelection.INACTIVE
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

    val canGoBack: Boolean
        get() = currentFolderId != null

    val canGoForward: Boolean
        get() = forwardStack.isNotEmpty()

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

    companion object {
        const val DEFAULT_LIBRARY_TITLE = "Media Library"
    }
}

class LibraryController(
    private val libraryFile: File? = null
) {
    companion object {
        const val NO_DOCUMENT_MESSAGE: String = "The picked document cannot be read."
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    init {
        load()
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
        val creation = _state.value.snapshot.createFolder(name, _state.value.currentFolderId)
        if (creation is FolderCreation.Created) apply(creation.snapshot)
        return creation
    }

    fun importDirectory(scan: DirectoryScan): Boolean {
        return when (val creation = _state.value.snapshot.importDirectory(scan, _state.value.currentFolderId)) {
            is FolderCreation.Rejected -> reportError(libraryFolderErrorMessage(creation.error))
            is FolderCreation.Created -> {
                val previous = _state.value.currentFolderId
                apply(creation.snapshot)
                _state.value = _state.value.withLocation(
                    folderId = creation.folder.id,
                    backStack = _state.value.backStack + previous,
                    forwardStack = emptyList()
                )
                true
            }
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
        if (ids.isEmpty()) return
        apply(_state.value.snapshot.removeReferences(ids))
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
        val snapshot = _state.value.snapshot
        val target = snapshot.folder(id) ?: return reportFolderGone()
        val problem = snapshot.folderNameProblem(name, target.parentId, excluding = id)
        if (problem != null) return reportError(libraryFolderErrorMessage(problem))
        val next = snapshot.renameFolder(id, name) ?: return reportFolderGone()
        apply(next)
        return true
    }

    fun removeFolder(id: String) {
        val snapshot = _state.value.snapshot
        val target = snapshot.folder(id) ?: return
        val next = snapshot.removeFolder(id)
        val current = _state.value.currentFolderId
        val nextCurrent = if (current != null && next.folder(current) == null) target.parentId else current
        apply(next)
        _state.value = _state.value.withLocation(
            folderId = nextCurrent,
            backStack = _state.value.backStack.filter { it == null || next.folder(it) != null },
            forwardStack = _state.value.forwardStack.filter { it == null || next.folder(it) != null }
        )
    }

    fun moveReferences(ids: Set<String>, folderId: String?): Boolean {
        val next = _state.value.snapshot.moveReferences(ids, folderId)
            ?: return reportFolderGone()
        apply(next)
        return true
    }

    fun resetCleanState() {
        libraryFile?.delete()
        _state.value = LibraryUiState()
    }

    private fun apply(snapshot: LibrarySnapshot) {
        _state.value = _state.value.copy(snapshot = snapshot, errorMessage = null)
        persist(snapshot)
    }

    private fun addReferences(references: List<MediaReference>): Boolean {
        var working = _state.value.snapshot
        for (reference in references) {
            working = working.addReference(reference, _state.value.currentFolderId) ?: return reportFolderGone()
        }
        apply(working)
        return true
    }

    private fun reportFolderGone(): Boolean {
        return reportError(libraryFolderErrorMessage(LibraryFolderError.FOLDER_NOT_FOUND))
    }

    private fun load() {
        val file = libraryFile ?: return
        if (!file.exists()) return
        runCatching {
            val snapshot = json.decodeFromString(LibrarySnapshot.serializer(), file.readText(Charsets.UTF_8))
            _state.value = _state.value.copy(snapshot = snapshot)
        }
    }

    private fun persist(snapshot: LibrarySnapshot) {
        val file = libraryFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(LibrarySnapshot.serializer(), snapshot), Charsets.UTF_8)
        }
    }
}
