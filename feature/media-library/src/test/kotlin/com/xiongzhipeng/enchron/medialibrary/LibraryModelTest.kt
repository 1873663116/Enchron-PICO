package com.xiongzhipeng.enchron.medialibrary

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryModelTest {
    private fun LibrarySnapshot.withCreated(name: String, parentId: String? = null): Pair<LibrarySnapshot, LibraryFolder> {
        val creation = createFolder(name, parentId)
        assertTrue(creation is FolderCreation.Created)
        val created = creation as FolderCreation.Created
        return created.snapshot to created.folder
    }

    private fun reference(name: String, path: String = "/media/$name"): MediaReference {
        return MediaReference(id = "ref-$name", name = name, sourceId = "", path = path)
    }

    @Test
    fun createsFolderWithTrimmedNameAndParentRecord() {
        val root = LibrarySnapshot()
        val (withParent, parent) = root.withCreated("  Films  ")
        assertEquals("Films", parent.name)
        assertNull(parent.parentId)
        assertEquals(listOf(parent), withParent.foldersIn(null))

        val (withChild, child) = withParent.withCreated("Action", parent.id)
        assertEquals(parent.id, child.parentId)
        assertEquals(listOf(child), withChild.foldersIn(parent.id))
        assertEquals(parent, withChild.folder(parent.id))
        assertNotEquals(parent.id, child.id)
    }

    @Test
    fun rejectsEmptyAndDuplicateSiblingNames() {
        val (snapshot, folder) = LibrarySnapshot().withCreated("Films")
        assertEquals(
            FolderCreation.Rejected(LibraryFolderError.EMPTY_NAME),
            snapshot.createFolder("   ", null)
        )
        assertEquals(
            FolderCreation.Rejected(LibraryFolderError.DUPLICATE_NAME),
            snapshot.createFolder("films", null)
        )
        val (withChild, _) = snapshot.withCreated("Films", folder.id)
        assertEquals(
            FolderCreation.Rejected(LibraryFolderError.DUPLICATE_NAME),
            withChild.createFolder("FILMS", folder.id)
        )
    }

    @Test
    fun allowsSameNameUnderDifferentParents() {
        val (snapshot, films) = LibrarySnapshot().withCreated("Films")
        val (withChild, child) = snapshot.withCreated("Series", films.id)
        val nested = withChild.createFolder("Series", child.id)
        assertTrue(nested is FolderCreation.Created)
        val created = nested as FolderCreation.Created
        assertEquals(3, created.snapshot.folders.size)
        assertEquals(child.id, created.folder.parentId)
        assertEquals(listOf(created.folder), created.snapshot.foldersIn(child.id))
    }

    @Test
    fun rejectsFolderUnderMissingParent() {
        assertEquals(
            FolderCreation.Rejected(LibraryFolderError.FOLDER_NOT_FOUND),
            LibrarySnapshot().createFolder("Films", "missing-parent")
        )
    }

    @Test
    fun renamesFolderAndRejectsDuplicateSibling() {
        val (snapshot, films) = LibrarySnapshot().withCreated("Films")
        val (withSecond, _) = snapshot.withCreated("Series")
        val renamed = withSecond.renameFolder(films.id, " Movies ")
        assertNotNull(renamed)
        assertEquals("Movies", renamed?.folder(films.id)?.name)
        assertEquals(films.parentId, renamed?.folder(films.id)?.parentId)
        assertEquals(films.createdAtEpochMs, renamed?.folder(films.id)?.createdAtEpochMs)
        assertNull(withSecond.renameFolder(films.id, "series"))
        assertNull(withSecond.renameFolder(films.id, "  "))
        assertNull(withSecond.renameFolder("missing", "Movies"))
        assertEquals(
            LibraryFolderError.DUPLICATE_NAME,
            withSecond.folderNameProblem("series", null, excluding = films.id)
        )
    }

    @Test
    fun removeFolderRemovesSubtreeAndRehomesReferences() {
        val (snapshot, films) = LibrarySnapshot().withCreated("Films")
        val (withSeries, series) = snapshot.withCreated("Series", films.id)
        val (withSeason, season) = withSeries.withCreated("Season 1", series.id)
        val withFilmRef = withSeason.addReference(reference("Top.mkv"), null)!!
        val withRefs = withFilmRef
            .addReference(reference("Nested.mkv"), season.id)!!
            .addReference(reference("Series.mkv"), series.id)!!

        val removed = withRefs.removeFolder(films.id)

        assertTrue(removed.folders.isEmpty())
        assertEquals(setOf("Top.mkv", "Nested.mkv", "Series.mkv"), removed.referencesIn(null).map { it.name }.toSet())
        assertNull(removed.folder(series.id))
        assertNull(removed.folder(season.id))
    }

    @Test
    fun removeFolderDropsImportedDirectoryRecord() {
        val scan = documentScan()
        val imported = (LibrarySnapshot().importDirectory(scan, null) as FolderCreation.Created)
        val rootFolder = imported.folder
        assertEquals(1, imported.snapshot.importedDirectories.size)

        val removed = imported.snapshot.removeFolder(rootFolder.id)

        assertTrue(removed.importedDirectories.isEmpty())
        assertTrue(removed.folders.isEmpty())
        assertEquals(2, removed.referencesIn(null).size)
    }

    @Test
    fun addReferenceRequiresExistingFolder() {
        val snapshot = LibrarySnapshot()
        val added = snapshot.addReference(reference("A.mkv"), null)
        assertEquals(1, added!!.entries.size)
        assertNull(snapshot.addReference(reference("B.mkv"), "missing"))

        val (withFolder, folder) = snapshot.withCreated("Films")
        val nested = withFolder.addReference(reference("B.mkv"), folder.id)
        assertEquals(listOf("B.mkv"), nested!!.referencesIn(folder.id).map { it.name })
        assertTrue(nested.referencesIn(null).isEmpty())
    }

    @Test
    fun removeReferencesKeepsFoldersAndOtherReferences() {
        val (snapshot, films) = LibrarySnapshot().withCreated("Films")
        val withRefs = snapshot
            .addReference(reference("A.mkv"), films.id)!!
            .addReference(reference("B.mkv"), null)!!
        val removed = withRefs.removeReferences(setOf("ref-A.mkv"))
        assertEquals(listOf("B.mkv"), removed.referencesIn(null).map { it.name })
        assertEquals(1, removed.folders.size)
        assertEquals(removed, removed.removeReferences(emptySet()))
    }

    @Test
    fun moveReferencesMovesOnlySelectedIds() {
        val (snapshot, films) = LibrarySnapshot().withCreated("Films")
        val withRefs = snapshot
            .addReference(reference("A.mkv"), null)!!
            .addReference(reference("B.mkv"), null)!!
        val moved = withRefs.moveReferences(setOf("ref-A.mkv"), films.id)
        assertEquals(listOf("A.mkv"), moved?.referencesIn(films.id)?.map { it.name })
        assertEquals(listOf("B.mkv"), moved?.referencesIn(null)?.map { it.name })
        assertNull(withRefs.moveReferences(setOf("ref-A.mkv"), "missing"))
    }

    @Test
    fun importDirectoryBuildsTreeAndRecordsImport() {
        val created = LibrarySnapshot().importDirectory(documentScan(), null)
        assertTrue(created is FolderCreation.Created)
        val imported = created as FolderCreation.Created
        val root = imported.folder
        assertEquals("Shows", root.name)

        val seasons = imported.snapshot.foldersIn(root.id)
        assertEquals(listOf("Season 1"), seasons.map { it.name })
        val extras = imported.snapshot.foldersIn(seasons.single().id)
        assertEquals(listOf("Extras"), extras.map { it.name })

        val seasonRefs = imported.snapshot.referencesIn(seasons.single().id)
        assertEquals(listOf("Episode 1.mkv"), seasonRefs.map { it.name })
        assertEquals(DOCUMENT_ROOT + "%2FSeason%201%2FEpisode%201.mkv", seasonRefs.single().contentUri)
        assertEquals("", seasonRefs.single().path)
        assertEquals(100L, seasonRefs.single().sizeBytes)
        assertEquals("mkv", seasonRefs.single().extension)
        assertEquals(listOf("Behind the Scenes.mkv"), imported.snapshot.referencesIn(extras.single().id).map { it.name })
        assertTrue(imported.snapshot.referencesIn(root.id).isEmpty())
        assertEquals("", seasonRefs.single().sourceId)

        assertEquals(
            ImportedDirectory(rootFolderId = root.id, sourceIdentity = DOCUMENT_TREE),
            imported.snapshot.importedDirectories.single()
        )
    }

    @Test
    fun importDirectoryReusesExistingRootForSameSourceIdentity() {
        val first = LibrarySnapshot().importDirectory(documentScan(), null) as FolderCreation.Created
        val second = first.snapshot.importDirectory(documentScan(), null)
        assertTrue(second is FolderCreation.Created)
        val reused = second as FolderCreation.Created
        assertEquals(first.folder.id, reused.folder.id)
        assertEquals(first.snapshot.folders.size, reused.snapshot.folders.size)
        assertEquals(first.snapshot.entries.size, reused.snapshot.entries.size)
        assertEquals(1, reused.snapshot.importedDirectories.size)
    }

    @Test
    fun importDirectoryRejectsDuplicateNameAtTargetLevel() {
        val (snapshot, _) = LibrarySnapshot().withCreated("Shows")
        val rejected = snapshot.importDirectory(documentScan(), null)
        assertEquals(FolderCreation.Rejected(LibraryFolderError.DUPLICATE_NAME), rejected)
    }

    @Test
    fun importDirectoryKeepsPathLocatorForFilesystemScan() {
        val imported = LibrarySnapshot().importDirectory(pathScan(), null) as FolderCreation.Created
        val reference = imported.snapshot.referencesIn(imported.folder.id).single()

        assertNull(reference.contentUri)
        assertEquals("/media/Shows/Film.mkv", reference.path)
        assertEquals(MediaReferenceLocator.FilePath("/media/Shows/Film.mkv"), reference.locator())
    }

    @Test
    fun documentReferenceSerializesContentUriAndDefaultsMissingOneToNull() {
        val reference = newDocumentReference(
            name = "Episode 1.mkv",
            contentUri = DOCUMENT_ROOT + "%2FEpisode%201.mkv",
            sizeBytes = 512L,
            modifiedEpochSec = 1_700_000_000L
        )

        val encoded = Json.encodeToString(MediaReference.serializer(), reference)
        val decoded = Json.decodeFromString(MediaReference.serializer(), encoded)

        assertEquals(reference, decoded)
        assertEquals(DOCUMENT_ROOT + "%2FEpisode%201.mkv", decoded.contentUri)
        assertEquals("", decoded.path)

        val legacy = Json.decodeFromString(
            MediaReference.serializer(),
            """{"id":"ref-1","name":"Film.mkv","sourceId":"","path":"/media/Film.mkv"}"""
        )
        assertNull(legacy.contentUri)
        assertEquals(MediaReferenceLocator.FilePath("/media/Film.mkv"), legacy.locator())
    }

    @Test
    fun locatorPrefersContentUriAndNeverTreatsItAsPath() {
        val document = MediaReference(
            id = "ref-doc",
            name = "Episode 1.mkv",
            contentUri = DOCUMENT_ROOT,
            path = "Episode 1.mkv"
        )
        val plain = MediaReference(id = "ref-path", name = "Film.mkv", path = "/media/Film.mkv")
        val blank = MediaReference(id = "ref-blank", name = "Detached.mkv")

        assertEquals(MediaReferenceLocator.Document(DOCUMENT_ROOT), document.locator())
        assertEquals(MediaReferenceLocator.FilePath("/media/Film.mkv"), plain.locator())
        assertNull(blank.locator())
        assertFalse(document.locator() is MediaReferenceLocator.FilePath)
    }

    @Test
    fun parentPathOfResolvesNestedRelativePaths() {
        assertEquals("", parentPathOf("Show.mkv"))
        assertEquals("Season 1", parentPathOf("Season 1/Episode 1.mkv"))
        assertEquals("Season 1/Extras", parentPathOf("Season 1/Extras/Behind.mkv"))
    }

    @Test
    fun extensionOfNameIgnoresDotFilesAndMissingSuffix() {
        assertEquals("mkv", extensionOfName("Episode.MKV"))
        assertEquals("", extensionOfName("no-extension"))
        assertEquals("", extensionOfName(".hidden"))
        assertEquals("", extensionOfName("trailing."))
    }

    @Test
    fun mediaReferenceDerivesNameAndBluRayFlag() {
        val iso = newMediaReference(sourceId = "smb_home", path = "Movies/Disc.iso")
        assertEquals("Disc.iso", iso.name)
        assertEquals("iso", iso.extension)
        assertTrue(iso.isBluRayDisc)
        assertEquals("smb_home", iso.sourceId)
        assertNull(iso.contentUri)
        val plain = newMediaReference(sourceId = "", path = "/media/Film.mkv")
        assertFalse(plain.isBluRayDisc)
        assertEquals("mkv", plain.extension)
    }

    private fun documentScan(): DirectoryScan {
        return DirectoryScan(
            name = "Shows",
            sourceIdentity = DOCUMENT_TREE,
            directories = listOf(
                ScannedDirectory(relativePath = "Season 1", name = "Season 1"),
                ScannedDirectory(relativePath = "Season 1/Extras", name = "Extras")
            ),
            files = listOf(
                ScannedFile(
                    relativePath = "Season 1/Episode 1.mkv",
                    name = "Episode 1.mkv",
                    sizeBytes = 100L,
                    modifiedEpochSec = 1_700_000_000L,
                    extension = "mkv",
                    contentUri = DOCUMENT_ROOT + "%2FSeason%201%2FEpisode%201.mkv"
                ),
                ScannedFile(
                    relativePath = "Season 1/Extras/Behind the Scenes.mkv",
                    name = "Behind the Scenes.mkv",
                    sizeBytes = 10L,
                    modifiedEpochSec = 1_700_000_000L,
                    extension = "mkv",
                    contentUri = DOCUMENT_ROOT + "%2FSeason%201%2FExtras%2FBehind%20the%20Scenes.mkv"
                )
            )
        )
    }

    private fun pathScan(): DirectoryScan {
        return DirectoryScan(
            name = "Shows",
            sourceIdentity = "/media/Shows",
            directories = emptyList(),
            files = listOf(
                ScannedFile(
                    relativePath = "Film.mkv",
                    name = "Film.mkv",
                    sizeBytes = 32L,
                    modifiedEpochSec = 1_700_000_000L,
                    extension = "mkv",
                    path = "/media/Shows/Film.mkv"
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
