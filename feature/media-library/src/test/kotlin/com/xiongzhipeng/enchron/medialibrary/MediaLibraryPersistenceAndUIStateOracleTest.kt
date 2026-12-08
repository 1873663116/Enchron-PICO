package com.xiongzhipeng.enchron.medialibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class MediaLibraryPersistenceAndUIStateOracleTest {
    private class FailingLibraryStore : LibrarySnapshotStore {
        override fun load(): LibrarySnapshot? = null
        override fun save(snapshot: LibrarySnapshot) {
            throw IOException("disk full")
        }
    }

    @Test
    fun artworkURLsStayKnownAcrossFolderChanges() {
        val root = Files.createTempDirectory("enchron-artwork").toFile()
        try {
            val artworkStore = LibraryArtworkStore(root)
            val sourceId = UUID.randomUUID().toString()
            val played = MediaReference(id = "ref-played", name = "Played.mkv", sourceId = sourceId, path = "played")
            val unplayed = MediaReference(id = "ref-unplayed", name = "Unplayed.mkv", sourceId = sourceId, path = "unplayed")
            val identity = LibraryMediaIdentity.remote("legacy:${sourceId.lowercase()}", "played")
            artworkStore.store(identity.storageKey, byteArrayOf(0x01, 0x02, 0x03, 0x04))

            val controller = LibraryController(artworkStore = artworkStore)
            val first = (controller.createFolder("First") as FolderCreation.Created).folder
            val second = (controller.createFolder("Second") as FolderCreation.Created).folder
            controller.openFolder(first.id)
            assertTrue(controller.addDocuments(listOf(played)))
            controller.navigateToRoot()
            controller.openFolder(second.id)
            assertTrue(controller.addDocuments(listOf(unplayed)))

            controller.navigateToRoot()
            controller.openFolder(first.id)
            controller.loadViewingStatesForCurrentFolder()
            val playedFile = controller.artworkFile(played)
            assertNotNull(playedFile)
            assertTrue(playedFile!!.isFile)

            controller.navigateToRoot()
            controller.openFolder(second.id)
            controller.loadViewingStatesForCurrentFolder()
            assertEquals(playedFile, controller.artworkFile(played))
            assertNull(controller.artworkFile(unplayed))

            controller.forgetArtwork()
            assertNull(controller.artworkFile(played))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun folderNamingRules() {
        var library = LibrarySnapshot()
        assertEquals(FolderCreation.Rejected(LibraryFolderError.EMPTY_NAME), library.createFolder(" \n "))
        assertTrue(library.foldersIn(null).isEmpty())

        val seriesCreation = library.createFolder("  Series  ") as FolderCreation.Created
        library = seriesCreation.snapshot
        val series = seriesCreation.folder
        assertEquals("Series", series.name)
        assertEquals(FolderCreation.Rejected(LibraryFolderError.DUPLICATE_NAME), library.createFolder("series"))
        assertEquals(listOf(series), library.foldersIn(null))

        val archiveCreation = library.createFolder("Archive") as FolderCreation.Created
        library = archiveCreation.snapshot
        val archive = archiveCreation.folder
        assertNull(library.renameFolder(archive.id, " series "))
        assertEquals("Series", library.folder(series.id)?.name)
        assertEquals("Archive", library.folder(archive.id)?.name)

        val firstCreation = library.createFolder("Favorites", series.id) as FolderCreation.Created
        library = firstCreation.snapshot
        val secondCreation = library.createFolder("favorites", archive.id) as FolderCreation.Created
        library = secondCreation.snapshot
        assertEquals(listOf(firstCreation.folder), library.foldersIn(series.id))
        assertEquals(listOf(secondCreation.folder), library.foldersIn(archive.id))
    }

    @Test
    fun referenceAndFolderMutations() {
        var library = LibrarySnapshot()
        val folderCreation = library.createFolder("Watch Later") as FolderCreation.Created
        library = folderCreation.snapshot
        val folder = folderCreation.folder
        val film = MediaReference(id = "film", name = "Film.mkv", sourceId = UUID.randomUUID().toString(), path = "film")
        library = library.addReference(film, null)!!
        library = library.moveReferences(setOf(film.id), folder.id)!!
        assertTrue(library.referencesIn(null).isEmpty())
        assertEquals(listOf(film), library.referencesIn(folder.id))

        val first = MediaReference(id = "first", name = "First.mkv", sourceId = UUID.randomUUID().toString(), path = "first")
        val second = MediaReference(id = "second", name = "Second.mkv", sourceId = UUID.randomUUID().toString(), path = "second")
        val keep = MediaReference(id = "keep", name = "Keep.mkv", sourceId = UUID.randomUUID().toString(), path = "keep")
        library = library.addReference(first, null)!!.addReference(second, null)!!.addReference(keep, null)!!
        library = library.moveReferences(setOf(first.id, second.id), folder.id)!!
        assertEquals(listOf(keep), library.referencesIn(null))
        assertEquals(listOf(film, first, second), library.referencesIn(folder.id))
        library = library.removeReferences(setOf(first.id, second.id))
        assertEquals(listOf(film), library.referencesIn(folder.id))
        assertEquals(listOf(keep), library.referencesIn(null))

        val topCreation = library.createFolder("Series") as FolderCreation.Created
        library = topCreation.snapshot
        val childCreation = library.createFolder("Season 1", topCreation.folder.id) as FolderCreation.Created
        library = childCreation.snapshot
        library = library.addReference(
            MediaReference(id = "ep1", name = "Episode 01.mkv", sourceId = UUID.randomUUID().toString(), path = "/Series/Episode 01.mkv"),
            childCreation.folder.id
        )!!
        library = library.removeFolder(topCreation.folder.id)
        assertNull(library.folder(topCreation.folder.id))
        assertNull(library.folder(childCreation.folder.id))
        assertTrue(library.referencesIn(childCreation.folder.id).isEmpty())

        val destCreation = library.createFolder("Library") as FolderCreation.Created
        library = destCreation.snapshot
        val removedRootCreation = library.createFolder("Series", destCreation.folder.id) as FolderCreation.Created
        library = removedRootCreation.snapshot
        val descendantCreation = library.createFolder("Season 1", removedRootCreation.folder.id) as FolderCreation.Created
        library = descendantCreation.snapshot
        val direct = MediaReference(id = "direct", name = "Special.mkv", sourceId = UUID.randomUUID().toString(), path = "/Series/Special.mkv")
        val nested = MediaReference(id = "nested", name = "Episode 01.mkv", sourceId = UUID.randomUUID().toString(), path = "/Series/Season 1/Episode 01.mkv")
        library = library.addReference(direct, removedRootCreation.folder.id)!!
            .addReference(nested, descendantCreation.folder.id)!!
        library = library.removeFolder(removedRootCreation.folder.id)
        assertNull(library.folder(removedRootCreation.folder.id))
        assertNull(library.folder(descendantCreation.folder.id))
        assertEquals(listOf(direct, nested), library.referencesIn(destCreation.folder.id))
    }

    @Test
    fun persistenceAndSearch() {
        val dir = Files.createTempDirectory("enchron-persist-search").toFile()
        try {
            val file = File(dir, "library.json")
            val store = FileLibrarySnapshotStore(file)
            var library = LibrarySnapshot()
            val parent = (library.createFolder("Series") as FolderCreation.Created).also { library = it.snapshot }.folder
            library = (library.createFolder("Season 1", parent.id) as FolderCreation.Created).snapshot
            store.save(library)
            assertEquals(library, store.load())
            assertEquals(LibrarySnapshot(), LibrarySnapshotCodec.decodeWithPartialRecovery("""{"allFolders":[],"entries":[]}"""))

            val reference = MediaReference(id = "r1", name = "The Matrix.mkv", sourceId = UUID.randomUUID().toString(), path = "matrix")
            assertTrue(MediaLibrarySearch.matches(reference, " matrix "))
            assertTrue(MediaLibrarySearch.matches(reference, "MATRIX"))
            assertFalse(MediaLibrarySearch.matches(reference, "mkv"))

            val folder = newLibraryFolder("Season 01.mkv", null)
            assertTrue(MediaLibrarySearch.matches(folder, "01.MKV"))
            assertFalse(MediaLibrarySearch.matches(folder, "season 02"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun libraryNavigationRestoresLocations() {
        val controller = LibraryController()
        val series = (controller.createFolder("Series") as FolderCreation.Created).folder
        controller.openFolder(series.id)
        val season = (controller.createFolder("Season 1") as FolderCreation.Created).folder
        controller.openFolder(season.id)
        val episode = MediaReference(id = "ep-1", name = "Episode 01.mkv", sourceId = UUID.randomUUID().toString(), path = "episode-01")
        assertTrue(controller.addDocuments(listOf(episode)))
        controller.navigateToRoot()

        controller.openFolder(series.id)
        controller.openFolder(season.id)
        assertEquals("Season 1", controller.state.value.currentFolderName)
        assertEquals(listOf(episode), controller.state.value.references)
        assertTrue(controller.navigateBack())
        assertEquals("Series", controller.state.value.currentFolderName)
        assertEquals(listOf(season), controller.state.value.folders)
        assertTrue(controller.state.value.canGoForward)
        assertTrue(controller.navigateForward())
        assertEquals("Season 1", controller.state.value.currentFolderName)
        assertEquals(listOf(episode), controller.state.value.references)
    }

    @Test
    fun directoryImportContracts() {
        val container = Files.createTempDirectory("enchron-dir-import").toFile()
        val root = File(container, "TestMedia")
        val outside = File(container, "Outside").apply { mkdirs() }
        val season = File(root, "Season 01")
        val bonus = File(season, "Bonus").apply { mkdirs() }
        File(root, "Empty").mkdirs()
        try {
            File(root, "Root Movie.mp4").writeBytes(byteArrayOf(0x01))
            File(season, "Episode 01.mkv").writeBytes(byteArrayOf(0x02))
            File(bonus, "Behind the Scenes.mov").writeBytes(byteArrayOf(0x03))
            File(root, "Notes.txt").writeBytes(byteArrayOf(0x04))
            File(outside, "Escape.mp4").writeBytes(byteArrayOf(0x05))
            Files.createSymbolicLink(File(root, "Escape").toPath(), outside.toPath())

            val storeFile = File(container, "library.json")
            val controller = LibraryController(storeFile)
            assertTrue(controller.addLocalDirectory(root))
            val importedRoot = controller.state.value.folders.single()
            assertEquals("TestMedia", importedRoot.name)
            assertTrue(controller.state.value.references.isEmpty())
            val firstSnapshot = controller.state.value.snapshot

            assertTrue(controller.addLocalDirectory(root))
            assertEquals(firstSnapshot, controller.state.value.snapshot)
            assertEquals(listOf(importedRoot), controller.state.value.folders)
            assertEquals(firstSnapshot, FileLibrarySnapshotStore(storeFile).load())
            val relativePaths = controller.state.value.allFolders.flatMap { folder ->
                controller.state.value.snapshot.referencesIn(folder.id).mapNotNull { ref ->
                    (ref.locator() as? MediaReferenceLocator.DirectoryRelative)?.relativePath
                }
            }
            assertEquals(3, relativePaths.size)
            assertEquals(relativePaths.size, relativePaths.toSet().size)

            controller.openFolder(importedRoot.id)
            assertEquals(setOf("Empty", "Season 01"), controller.state.value.folders.map { it.name }.toSet())
            assertEquals(listOf("Root Movie.mp4"), controller.state.value.references.map { it.name })
            controller.openFolder(controller.state.value.folders.first { it.name == "Season 01" }.id)
            assertEquals(listOf("Bonus"), controller.state.value.folders.map { it.name })
            assertEquals(listOf("Episode 01.mkv"), controller.state.value.references.map { it.name })
            controller.openFolder(controller.state.value.folders.first().id)
            val bonusRef = controller.state.value.references.first()
            assertEquals("Behind the Scenes.mov", bonusRef.name)
            assertEquals("mov", bonusRef.extension)
            assertEquals(
                "Season 01/Bonus/Behind the Scenes.mov",
                (bonusRef.locator() as MediaReferenceLocator.DirectoryRelative).relativePath
            )

            try {
                SafeFileReferenceResolver.resolve(root, "../Outside/Escape.mp4")
                fail("Expected traversal rejection")
            } catch (_: FileReferenceResolutionException) {
            }

            val failingController = LibraryController(store = FailingLibraryStore())
            assertFalse(failingController.addLocalDirectory(root))
            assertEquals(LibrarySnapshot(), failingController.state.value.snapshot)
            assertNotNull(failingController.state.value.errorMessage)
        } finally {
            container.deleteRecursively()
        }
    }

    @Test
    fun virtualLibraryOperations() {
        var library = LibrarySnapshot()
        val inbox = (library.createFolder("Inbox") as FolderCreation.Created).also { library = it.snapshot }.folder
        val series = (library.createFolder("Untitled") as FolderCreation.Created).also { library = it.snapshot }.folder
        val season = (library.createFolder("Season 1", series.id) as FolderCreation.Created).also { library = it.snapshot }.folder
        val first = MediaReference(
            id = "first",
            name = "Episode 01.mkv",
            bookmarkRootPath = "/root",
            relativePath = "Season 1/Episode 01.mkv"
        )
        val second = MediaReference(id = "second", name = "Episode 02.mkv", sourceId = UUID.randomUUID().toString(), path = "photos-local-id")
        val keepSourceId = UUID.randomUUID().toString()
        val keep = MediaReference(id = "keep", name = "Keep.mov", sourceId = keepSourceId, path = "/Keep.mov")
        library = library.addReference(first, inbox.id)!!.addReference(second, inbox.id)!!.addReference(keep, inbox.id)!!
        assertEquals(listOf(inbox, series), library.foldersIn(null))
        assertEquals(first.locator(), library.referencesIn(inbox.id).first().locator())

        library = library.moveReferences(setOf(second.id), season.id)!!
        assertEquals(second.locator(), library.referencesIn(season.id).first().locator())
        library = library.moveReferences(setOf(first.id), season.id)!!
        assertEquals(setOf(first.id, second.id), library.referencesIn(season.id).map { it.id }.toSet())
        assertEquals(listOf(keep), library.referencesIn(inbox.id))
        assertEquals(second, library.nextReference(first.id))
        assertNull(library.nextReference(second.id))

        library = library.renameFolder(series.id, "Series")!!
        assertEquals("Series", library.folder(series.id)?.name)

        library = library.removeReferences(setOf(second.id))
        assertEquals(listOf(first), library.referencesIn(season.id))
        library = library.removeReferences(setOf(first.id))
        assertTrue(library.referencesIn(season.id).isEmpty())
        assertEquals(listOf(keep), library.referencesIn(inbox.id))
        assertEquals(MediaReferenceLocator.FilePath("/Keep.mov"), keep.locator())

        library = library.removeFolder(series.id)
        assertNull(library.folder(series.id))
        assertNull(library.folder(season.id))
        assertTrue(library.referencesIn(season.id).isEmpty())
    }

    @Test
    fun persistenceAndPartialRecovery() {
        val dir = Files.createTempDirectory("enchron-partial-recovery").toFile()
        try {
            val file = File(dir, "library.json")
            val store = FileLibrarySnapshotStore(file)
            var original = LibrarySnapshot()
            val folder = (original.createFolder("Mixed Sources") as FolderCreation.Created).also { original = it.snapshot }.folder
            original = original
                .addReference(MediaReference(id = "r-local", name = "Local.mov", bookmarkRootPath = "/root", relativePath = "Local.mov"), folder.id)!!
                .addReference(MediaReference(id = "r-remote", name = "Remote.mkv", sourceId = UUID.randomUUID().toString(), path = "/Remote.mkv"), folder.id)!!
            store.save(original)
            assertEquals(original, store.load())

            val partialJson = """
                {
                  "folders": [{"id": "11111111-1111-1111-1111-111111111111", "name": "Mixed Sources", "parentId": null}],
                  "entries": [
                    {"folderId": "11111111-1111-1111-1111-111111111111", "reference": {"id": "22222222-2222-2222-2222-222222222222", "name": "Local.mov", "path": "/Local.mov"}},
                    {"folderId": "11111111-1111-1111-1111-111111111111", "reference": {"id": "33333333-3333-3333-3333-333333333333", "name": "Photos.mov", "locator": {"photoAsset": {"localIdentifier": "asset-id"}}}},
                    {"folderId": "11111111-1111-1111-1111-111111111111", "reference": {"id": "44444444-4444-4444-4444-444444444444", "name": "Remote.mkv", "sourceId": "55555555-5555-5555-5555-555555555555", "path": "/Remote.mkv"}}
                  ],
                  "importedDirectories": []
                }
            """.trimIndent()
            file.writeText(partialJson, Charsets.UTF_8)
            val loaded = store.load()!!
            val recovered = loaded.foldersIn(null).single()
            assertEquals("Mixed Sources", recovered.name)
            assertEquals(setOf("Local.mov", "Remote.mkv"), loaded.referencesIn(recovered.id).map { it.name }.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun folderBookmarkResolution() {
        val root = Files.createTempDirectory("enchron-bookmark").toFile()
        val video = File(root, "Season 1/Episode 01.mkv")
        try {
            video.parentFile?.mkdirs()
            video.writeBytes(byteArrayOf(0x01, 0x02))
            val resolved = SafeFileReferenceResolver.resolve(root, "Season 1/Episode 01.mkv")
            assertEquals(video.canonicalPath, resolved.canonicalPath)
            assertFalse(File(root, "App Library/Episode 01.mkv").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun persistenceAndDefaults() {
        val store = InMemoryMediaLibraryUiPreferencesStore()
        val empty = MediaLibraryUiState(store = store)
        assertEquals(LibraryViewMode.GRID, empty.viewMode)
        assertEquals(MediaSortCriteria.NAME_ASCENDING, empty.sortCriteria)

        empty.viewMode = LibraryViewMode.LIST
        val expected = MediaSortCriteria(FileSortKey.DATE_MODIFIED, ascending = false)
        empty.sortCriteria = expected
        val reloaded = MediaLibraryUiState(store = store)
        assertEquals(LibraryViewMode.LIST, reloaded.viewMode)
        assertEquals(expected, reloaded.sortCriteria)

        store.save("not valid JSON")
        val corrupted = MediaLibraryUiState(store = store)
        assertEquals(LibraryViewMode.GRID, corrupted.viewMode)
        assertEquals(MediaSortCriteria.NAME_ASCENDING, corrupted.sortCriteria)
    }

    @Test
    fun sharedSortStateUpdatesBrowser() {
        val uiState = MediaLibraryUiState(store = InMemoryMediaLibraryUiPreferencesStore())
        val browser = FilesBrowsingController(uiState = uiState)
        browser.setEntriesForTest(
            files = listOf(
                MediaFileEntry("f1", "s", FileSourceKind.LOCAL_FOLDER, "Small.mkv", "/Small.mkv", false, sizeBytes = 10L),
                MediaFileEntry("f2", "s", FileSourceKind.LOCAL_FOLDER, "Large.mkv", "/Large.mkv", false, sizeBytes = 20L)
            ),
            folders = listOf("Zeta", "alpha", "Mid").map {
                MediaFileEntry("d-$it", "s", FileSourceKind.LOCAL_FOLDER, it, "/$it", true)
            }
        )

        val sizeDesc = MediaSortCriteria(FileSortKey.SIZE, ascending = false)
        uiState.sortCriteria = sizeDesc
        assertEquals(FileSortKey.SIZE, browser.state.value.sortKey)
        assertFalse(browser.state.value.sortAscending)
        assertEquals(listOf(20L, 10L), browser.state.value.files.map { it.sizeBytes })
        assertEquals(listOf("Zeta", "Mid", "alpha"), browser.state.value.folders.map { it.name })

        uiState.sortCriteria = MediaSortCriteria(FileSortKey.NAME, ascending = false)
        assertEquals(listOf("Zeta", "Mid", "alpha"), browser.state.value.folders.map { it.name })

        uiState.sortCriteria = MediaSortCriteria(FileSortKey.NAME, ascending = true)
        assertEquals(listOf("alpha", "Mid", "Zeta"), browser.state.value.folders.map { it.name })
    }

    @Test
    fun remoteMediaIdentityScoping() {
        val first = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.10")
        val recreated = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.10")
        assertEquals(
            LibraryMediaIdentity.remote(first.mediaIdentitySourceKey, "/Share/Episode 01.mkv"),
            LibraryMediaIdentity.remote(recreated.mediaIdentitySourceKey, "/Share/Episode 01.mkv")
        )

        val tenantOne = RemoteConnectionInfo.remote(FileSourceKind.WEBDAV, "https://media.example.test/library", username = "tenant-one")
        val tenantTwo = RemoteConnectionInfo.remote(FileSourceKind.WEBDAV, "https://media.example.test/library", username = "tenant-two")
        assertNotEquals(
            LibraryMediaIdentity.remote(tenantOne.mediaIdentitySourceKey, "/video.mkv"),
            LibraryMediaIdentity.remote(tenantTwo.mediaIdentitySourceKey, "/video.mkv")
        )
    }
}
