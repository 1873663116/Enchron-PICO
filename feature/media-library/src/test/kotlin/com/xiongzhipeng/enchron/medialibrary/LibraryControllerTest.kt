package com.xiongzhipeng.enchron.medialibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LibraryControllerTest {
    private fun libraryFile(): File {
        val dir = Files.createTempDirectory("enchron_library_state").toFile()
        return File(dir, "library.json").also { it.delete() }
    }

    private fun createFolder(controller: LibraryController, name: String): LibraryFolder {
        val creation = controller.createFolder(name)
        assertTrue("expected '$name' to be created", creation is FolderCreation.Created)
        return (creation as FolderCreation.Created).folder
    }

    @Test
    fun persistsFoldersAndReferencesAcrossInstances() {
        val file = libraryFile()
        val controller = LibraryController(file)
        val films = createFolder(controller, "Films")
        val media = Files.createTempFile("enchron_library_media", ".mkv").toFile()
        media.writeBytes(ByteArray(64))
        assertTrue(controller.addFile("", media.absolutePath))
        assertTrue(file.exists())

        val reloaded = LibraryController(file)

        assertEquals(listOf("Films"), reloaded.state.value.folders.map { it.name })
        assertEquals(listOf("Films"), reloaded.state.value.snapshot.folders.map { it.name })
        assertEquals(films.id, reloaded.state.value.folders.single().id)
        val reference = reloaded.state.value.references.single()
        assertEquals(media.name, reference.name)
        assertEquals("mkv", reference.extension)
        assertEquals(64L, reference.sizeBytes)
        assertEquals("", reference.sourceId)
        assertNull(reference.contentUri)

        media.delete()
    }

    @Test
    fun storesOneDocumentReferencePerPickedDocument() {
        val file = libraryFile()
        val controller = LibraryController(file)
        val first = newDocumentReference(
            name = "Episode 1.mkv",
            contentUri = DOCUMENT_ROOT + "%2FEpisode%201.mkv",
            sizeBytes = 128L,
            modifiedEpochSec = 1_700_000_000L
        )
        val second = newDocumentReference(
            name = "Episode 2.mkv",
            contentUri = DOCUMENT_ROOT + "%2FEpisode%202.mkv",
            sizeBytes = 256L,
            modifiedEpochSec = 1_700_000_001L
        )

        assertTrue(controller.addDocuments(listOf(first, second)))

        val reloaded = LibraryController(file)
        val stored = reloaded.state.value.references.sortedBy { it.name }
        assertEquals(listOf("Episode 1.mkv", "Episode 2.mkv"), stored.map { it.name })
        assertEquals(
            listOf(DOCUMENT_ROOT + "%2FEpisode%201.mkv", DOCUMENT_ROOT + "%2FEpisode%202.mkv"),
            stored.map { it.contentUri }
        )
        assertTrue(stored.all { it.path.isEmpty() })
        assertTrue(stored.all { it.locator() is MediaReferenceLocator.Document })
        assertEquals(listOf(128L, 256L), stored.map { it.sizeBytes })
    }

    @Test
    fun reportsEmptyDocumentPickOnState() {
        val controller = LibraryController(libraryFile())
        assertFalse(controller.addDocuments(emptyList()))
        assertEquals(LibraryController.NO_DOCUMENT_MESSAGE, controller.state.value.errorMessage)
        assertTrue(controller.state.value.snapshot.entries.isEmpty())
    }

    @Test
    fun persistsImportedDirectoryTreeAndNavigatesIntoIt() {
        val file = libraryFile()
        val controller = LibraryController(file)

        val imported = controller.importDirectory(documentScan())

        assertTrue(imported)
        val state = controller.state.value
        assertEquals("Shows", state.currentFolder?.name)
        assertEquals(listOf("Season 1"), state.folders.map { it.name })

        val reloaded = LibraryController(file)
        assertEquals(2, reloaded.state.value.snapshot.folders.size)
        assertEquals(1, reloaded.state.value.snapshot.entries.size)
        assertEquals(1, reloaded.state.value.snapshot.importedDirectories.size)
        val reference = reloaded.state.value.snapshot.entries.single().reference
        assertEquals(DOCUMENT_ROOT + "%2FSeason%201%2FEpisode%201.mkv", reference.contentUri)
        assertEquals("", reference.path)
    }

    @Test
    fun reimportingTheSameTreeUriReturnsTheExistingRootFolder() {
        val file = libraryFile()
        val controller = LibraryController(file)
        assertTrue(controller.importDirectory(documentScan()))
        val firstRoot = controller.state.value.currentFolder?.id
        val foldersAfterFirst = controller.state.value.snapshot.folders.size

        assertTrue(controller.importDirectory(documentScan()))

        val state = controller.state.value
        assertEquals(firstRoot, state.currentFolder?.id)
        assertEquals(foldersAfterFirst, state.snapshot.folders.size)
        assertEquals(1, state.snapshot.entries.size)
        assertEquals(1, state.snapshot.importedDirectories.size)
        assertEquals(DOCUMENT_TREE, state.snapshot.importedDirectories.single().sourceIdentity)

        val restarted = LibraryController(file)
        assertTrue(restarted.importDirectory(documentScan()))
        assertEquals(firstRoot, restarted.state.value.currentFolder?.id)
        assertEquals(foldersAfterFirst, restarted.state.value.snapshot.folders.size)
        assertEquals(1, restarted.state.value.snapshot.entries.size)
    }

    @Test
    fun rejectsDuplicateFolderNameWithoutTouchingState() {
        val controller = LibraryController(libraryFile())
        createFolder(controller, "Films")

        val duplicate = controller.createFolder("films")

        assertEquals(FolderCreation.Rejected(LibraryFolderError.DUPLICATE_NAME), duplicate)
        assertEquals(1, controller.state.value.snapshot.folders.size)
        assertEquals(
            FolderCreation.Rejected(LibraryFolderError.EMPTY_NAME),
            controller.createFolder("   ")
        )
    }

    @Test
    fun refusesBlankFilePathsAndReportsThem() {
        val controller = LibraryController(libraryFile())
        assertFalse(controller.addFile("smb_home", ""))
        assertEquals("This file has no path.", controller.state.value.errorMessage)
        controller.reportError("The document is no longer accessible.")
        assertEquals("The document is no longer accessible.", controller.state.value.errorMessage)
    }

    @Test
    fun removesReferencesAndFoldersWithRehome() {
        val controller = LibraryController(libraryFile())
        val parent = createFolder(controller, "Films")
        controller.openFolder(parent.id)
        val child = createFolder(controller, "Action")
        val media = Files.createTempFile("enchron_library_rehome", ".mkv").toFile()
        assertTrue(controller.addFile("", media.absolutePath))
        val referenceId = controller.state.value.references.single().id

        controller.removeFolder(child.id)
        assertNull(controller.state.value.snapshot.folder(child.id))
        assertEquals(parent.id, controller.state.value.currentFolderId)

        controller.navigateUp()
        controller.removeFolder(parent.id)

        assertTrue(controller.state.value.snapshot.folders.isEmpty())
        assertNull(controller.state.value.currentFolderId)
        assertEquals(listOf(referenceId), controller.state.value.references.map { it.id })

        controller.removeReferences(setOf(referenceId))
        assertTrue(controller.state.value.references.isEmpty())
        assertTrue(media.exists())

        media.delete()
    }

    @Test
    fun navigationTracksLibraryModeAndHistory() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        assertFalse(controller.state.value.libraryMode)

        controller.enterLibrary()
        assertTrue(controller.state.value.libraryMode)
        controller.openFolder(films.id)
        assertEquals("Films", controller.state.value.title)
        assertTrue(controller.state.value.canGoBack)

        assertTrue(controller.navigateBack())
        assertNull(controller.state.value.currentFolderId)
        assertFalse(controller.state.value.canGoBack)
        assertTrue(controller.state.value.canGoForward)

        assertTrue(controller.navigateForward())
        assertEquals(films.id, controller.state.value.currentFolderId)

        assertTrue(controller.navigateUp())
        assertNull(controller.state.value.currentFolderId)
        assertFalse(controller.navigateUp())

        controller.exitLibrary()
        assertFalse(controller.state.value.libraryMode)
    }

    @Test
    fun breadcrumbsResolveRootToCurrentFolder() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        controller.openFolder(films.id)
        val action = createFolder(controller, "Action")

        assertEquals(listOf("Films"), controller.state.value.breadcrumbs.map { it.name })
        assertEquals(listOf("Action"), controller.state.value.folders.map { it.name })

        controller.openFolder(action.id)

        assertEquals(listOf("Films", "Action"), controller.state.value.breadcrumbs.map { it.name })
        assertEquals("Films / Action", controller.state.value.title)
        assertTrue(controller.state.value.folders.isEmpty())
        assertEquals(films.id, action.parentId)
    }

    @Test
    fun renamesFolderAndRejectsDuplicates() {
        val controller = LibraryController(libraryFile())
        createFolder(controller, "Films")
        val series = createFolder(controller, "Series")

        assertFalse(controller.renameFolder(series.id, "films"))
        assertEquals(
            "A library folder with this name already exists here.",
            controller.state.value.errorMessage
        )
        assertTrue(controller.renameFolder(series.id, " Shows "))
        assertEquals(setOf("Films", "Shows"), controller.state.value.snapshot.folders.map { it.name }.toSet())
    }

    @Test
    fun moveReferencesRehomesOnlySelectedReferences() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        val one = Files.createTempFile("enchron_library_move_a", ".mkv").toFile()
        val two = Files.createTempFile("enchron_library_move_b", ".mkv").toFile()
        assertTrue(controller.addFile("", one.absolutePath))
        assertTrue(controller.addFile("", two.absolutePath))
        val moved = controller.state.value.references.first { it.name == one.name }

        assertTrue(controller.moveReferences(setOf(moved.id), films.id))

        controller.openFolder(films.id)
        assertEquals(listOf(one.name), controller.state.value.references.map { it.name })
        assertFalse(controller.moveReferences(setOf(moved.id), "missing-folder"))

        one.delete()
        two.delete()
    }

    @Test
    fun resetCleanStateClearsStorage() {
        val file = libraryFile()
        val controller = LibraryController(file)
        createFolder(controller, "Films")
        assertTrue(file.exists())

        controller.resetCleanState()

        assertTrue(controller.state.value.snapshot.folders.isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun selectionStartsOnlyInsideLibraryModeWithCurrentFolderReferences() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        controller.openFolder(films.id)

        assertFalse(controller.beginReferenceSelection())
        assertFalse(controller.state.value.isSelecting)

        controller.enterLibrary()
        assertFalse(controller.beginReferenceSelection())
        assertFalse(controller.state.value.isSelecting)

        val media = Files.createTempFile("enchron_library_select", ".mkv").toFile()
        assertTrue(controller.addFile("", media.absolutePath))

        assertTrue(controller.beginReferenceSelection())
        assertTrue(controller.state.value.isSelecting)
        assertTrue(controller.state.value.selectedReferences.isEmpty())
        assertTrue(controller.state.value.canSelectReferences)

        media.delete()
    }

    @Test
    fun selectionTogglesReferencesAndClearsOnNavigationModeAndCancel() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        val action = createFolder(controller, "Action")
        val first = Files.createTempFile("enchron_library_toggle_a", ".mkv").toFile()
        val second = Files.createTempFile("enchron_library_toggle_b", ".mkv").toFile()
        assertTrue(controller.addFile("", first.absolutePath))
        assertTrue(controller.addFile("", second.absolutePath))
        controller.enterLibrary()
        val references = controller.state.value.references
        val firstId = references.first { it.name == first.name }.id
        val secondId = references.first { it.name == second.name }.id

        assertTrue(controller.beginReferenceSelection())
        controller.toggleReferenceSelection(firstId)
        assertEquals(setOf(firstId), controller.state.value.selection.ids)
        assertEquals(listOf(firstId), controller.state.value.selectedReferences.map { it.id })

        controller.toggleReferenceSelection(firstId)
        assertTrue(controller.state.value.selection.ids.isEmpty())

        controller.toggleReferenceSelection(films.id)
        controller.toggleReferenceSelection(action.id)
        assertTrue(controller.state.value.selection.ids.isEmpty())

        controller.toggleReferenceSelection(secondId)
        controller.openFolder(films.id)
        assertFalse(controller.state.value.isSelecting)
        assertTrue(controller.state.value.selection.ids.isEmpty())

        assertTrue(controller.navigateBack())
        assertTrue(controller.beginReferenceSelection())
        assertTrue(controller.navigateForward())
        assertFalse(controller.state.value.isSelecting)

        assertTrue(controller.navigateBack())
        assertTrue(controller.beginReferenceSelection())
        controller.exitLibrary()
        assertFalse(controller.state.value.isSelecting)
        assertTrue(controller.state.value.selection.ids.isEmpty())

        controller.enterLibrary()
        assertTrue(controller.beginReferenceSelection())
        controller.toggleReferenceSelection(secondId)
        controller.cancelReferenceSelection()
        assertFalse(controller.state.value.isSelecting)
        assertTrue(controller.state.value.selection.ids.isEmpty())

        first.delete()
        second.delete()
    }

    @Test
    fun deletingSelectedReferencesClearsSelectionAndKeepsFolderRecords() {
        val file = libraryFile()
        val controller = LibraryController(file)
        createFolder(controller, "Films")
        createFolder(controller, "Action")
        val folderRecords = controller.state.value.snapshot.folders
        val one = Files.createTempFile("enchron_library_delete_a", ".mkv").toFile()
        val two = Files.createTempFile("enchron_library_delete_b", ".mkv").toFile()
        assertTrue(controller.addFile("", one.absolutePath))
        assertTrue(controller.addFile("", two.absolutePath))
        controller.enterLibrary()

        assertTrue(controller.beginReferenceSelection())
        controller.state.value.references.forEach { controller.toggleReferenceSelection(it.id) }
        assertEquals(2, controller.state.value.selectedReferences.size)

        assertTrue(controller.deleteSelectedReferences())

        val state = controller.state.value
        assertTrue(state.snapshot.entries.isEmpty())
        assertTrue(state.references.isEmpty())
        assertFalse(state.isSelecting)
        assertTrue(state.selection.ids.isEmpty())
        assertEquals(folderRecords, state.snapshot.folders)
        assertTrue(one.exists())
        assertTrue(two.exists())

        val reloaded = LibraryController(file)
        assertTrue(reloaded.state.value.snapshot.entries.isEmpty())
        assertEquals(folderRecords, reloaded.state.value.snapshot.folders)

        one.delete()
        two.delete()
    }

    @Test
    fun deletingPartOfTheSelectionKeepsSelectionModeWhileReferencesRemain() {
        val controller = LibraryController(libraryFile())
        val one = Files.createTempFile("enchron_library_partial_a", ".mkv").toFile()
        val two = Files.createTempFile("enchron_library_partial_b", ".mkv").toFile()
        assertTrue(controller.addFile("", one.absolutePath))
        assertTrue(controller.addFile("", two.absolutePath))
        controller.enterLibrary()
        val removed = controller.state.value.references.first { it.name == one.name }

        assertFalse(controller.deleteSelectedReferences())
        assertTrue(controller.beginReferenceSelection())
        assertFalse(controller.deleteSelectedReferences())

        controller.toggleReferenceSelection(removed.id)
        assertTrue(controller.deleteSelectedReferences())

        val state = controller.state.value
        assertTrue(state.isSelecting)
        assertTrue(state.selection.ids.isEmpty())
        assertEquals(listOf(two.name), state.references.map { it.name })
        assertTrue(one.exists())

        one.delete()
        two.delete()
    }

    @Test
    fun removeReferencesDropsEntriesWithoutTouchingFolderRecords() {
        val controller = LibraryController(libraryFile())
        val films = createFolder(controller, "Films")
        controller.openFolder(films.id)
        createFolder(controller, "Action")
        val media = Files.createTempFile("enchron_library_keep_folders", ".mkv").toFile()
        assertTrue(controller.addFile("", media.absolutePath))
        val referenceId = controller.state.value.references.single().id
        val folderRecords = controller.state.value.snapshot.folders

        controller.removeReferences(setOf(referenceId))

        val state = controller.state.value
        assertTrue(state.snapshot.entries.isEmpty())
        assertTrue(state.references.isEmpty())
        assertEquals(folderRecords, state.snapshot.folders)
        assertEquals(listOf("Action"), state.folders.map { it.name })
        assertTrue(media.exists())

        media.delete()
    }

    private fun documentScan(): DirectoryScan {
        return DirectoryScan(
            name = "Shows",
            sourceIdentity = DOCUMENT_TREE,
            directories = listOf(ScannedDirectory(relativePath = "Season 1", name = "Season 1")),
            files = listOf(
                ScannedFile(
                    relativePath = "Season 1/Episode 1.mkv",
                    name = "Episode 1.mkv",
                    sizeBytes = 100L,
                    modifiedEpochSec = 1_700_000_000L,
                    extension = "mkv",
                    contentUri = DOCUMENT_ROOT + "%2FSeason%201%2FEpisode%201.mkv"
                )
            )
        )
    }

    companion object {
        private const val DOCUMENT_TREE = "content://com.android.externalstorage.documents/tree/primary%3AShows"
        private const val DOCUMENT_ROOT =
            "content://com.android.externalstorage.documents/tree/primary%3AShows/document/primary%3AShows"
    }
}
