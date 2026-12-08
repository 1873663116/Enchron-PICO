package com.xiongzhipeng.enchron.medialibrary

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class MediaLibraryDomainAndBehaviorOracleTest {
    private class ListingGate(initialOpen: Boolean) {
        @Volatile
        private var isOpen = initialOpen
        private var entered = CompletableDeferred<Unit>()
        private var proceed = CompletableDeferred<Unit>().apply { if (initialOpen) complete(Unit) }

        suspend fun enter() {
            entered.complete(Unit)
            if (!isOpen) {
                proceed.await()
            }
        }

        suspend fun waitForEntry() {
            entered.await()
        }

        fun open() {
            isOpen = true
            proceed.complete(Unit)
        }

        fun close() {
            isOpen = false
            entered = CompletableDeferred()
            proceed = CompletableDeferred()
        }
    }

    private fun makeSettlingController(
        gate: ListingGate,
        failingPaths: Set<String> = emptySet()
    ): FilesBrowsingController {
        val adapter = StubBrowsingFileSource(
            onListContents = { path ->
                gate.enter()
                if (path in failingPaths) throw WebDavError.RequestFailed(404)
                listOf(
                    MediaFileEntry(
                        id = "f-$path",
                        sourceId = "s",
                        sourceKind = FileSourceKind.WEBDAV,
                        name = "$path.mkv",
                        path = "$path/one.mkv",
                        isDirectory = false,
                        sizeBytes = 1L,
                        modifiedEpochSec = 0L
                    )
                )
            }
        )
        return FilesBrowsingController(
            localFileSource = FakeFileDataSource(),
            makeRemoteAdapter = { _, _ -> adapter }
        )
    }

    private fun remoteSource(kind: FileSourceKind = FileSourceKind.WEBDAV): PersistedDataSource {
        val scheme = if (kind == FileSourceKind.SMB) "smb" else "https"
        return PersistedDataSource(
            name = "Test ${kind.name}",
            sourceType = kind,
            connectionInfo = RemoteConnectionInfo(
                sourceType = kind,
                address = "$scheme://media.example.test",
                scheme = scheme,
                host = "media.example.test",
                rootPath = "/"
            )
        )
    }

    private fun folderEntry(path: String): MediaFileEntry {
        return MediaFileEntry(
            id = "dir-$path",
            sourceId = "s",
            sourceKind = FileSourceKind.WEBDAV,
            name = path.substringAfterLast('/'),
            path = path,
            isDirectory = true
        )
    }

    @Test
    fun rootSettlesAndRefreshStaysSettled() = runBlocking {
        val controller = makeSettlingController(ListingGate(initialOpen = true))
        assertEquals(RemoteConnectionResult.Connected, controller.connectToDataSource(remoteSource()))
        assertTrue(controller.state.value.currentLevelHasSettled)
        assertTrue(controller.state.value.files.isNotEmpty())
        controller.loadCurrentLevel()
        assertTrue(controller.state.value.currentLevelHasSettled)
        assertTrue(controller.state.value.files.isNotEmpty())
    }

    @Test
    fun levelTransitionDropsPreviousListing() = runBlocking {
        for (navigatingUp in listOf(false, true)) {
            val gate = ListingGate(initialOpen = true)
            val controller = makeSettlingController(gate)
            assertEquals(RemoteConnectionResult.Connected, controller.connectToDataSource(remoteSource()))
            if (navigatingUp) {
                controller.navigateToFolderAsync(folderEntry("/child"))
                assertEquals(listOf("/child.mkv"), controller.state.value.files.map { it.name })
            }
            gate.close()
            val nav = async(Dispatchers.Default) {
                if (navigatingUp) controller.navigateUpAsync() else controller.navigateToFolderAsync(folderEntry("/child"))
            }
            gate.waitForEntry()
            assertFalse(controller.state.value.currentLevelHasSettled)
            assertTrue(controller.state.value.files.isEmpty())
            assertTrue(controller.state.value.folders.isEmpty())
            gate.open()
            nav.await()
            assertTrue(controller.state.value.currentLevelHasSettled)
            if (navigatingUp) {
                assertTrue(controller.state.value.files.isNotEmpty())
            } else {
                assertEquals(listOf("/child.mkv"), controller.state.value.files.map { it.name })
            }
        }
    }

    @Test
    fun aFailedListingSettlesTheLevel() = runBlocking {
        val controller = makeSettlingController(ListingGate(initialOpen = true), failingPaths = setOf("/child"))
        assertEquals(RemoteConnectionResult.Connected, controller.connectToDataSource(remoteSource()))
        controller.navigateToFolderAsync(folderEntry("/child"))
        assertTrue(controller.state.value.currentLevelHasSettled)
        assertNotNull(controller.state.value.errorMessage)
        assertTrue(controller.state.value.files.isEmpty())
    }

    @Test
    fun sourceDirectoryPlaybackResolvesMatchingExternalSubtitles() = runBlocking {
        val source = FakeFileDataSource(
            catalog = FakeFileDataSource.Catalog(
                filesByPath = mapOf(
                    "/" to listOf(
                        FakeFileDataSource.FileSeed("Movie.mkv", 1.0, 1),
                        FakeFileDataSource.FileSeed("Movie.srt", 0.001, 1),
                        FakeFileDataSource.FileSeed("Movie.zh-CN.ass", 0.001, 1),
                        FakeFileDataSource.FileSeed("Movie.forced.VTT", 0.001, 1),
                        FakeFileDataSource.FileSeed("Movie2.srt", 0.001, 1),
                        FakeFileDataSource.FileSeed("Movie notes.ssa", 0.001, 1),
                        FakeFileDataSource.FileSeed("Other.Movie.srt", 0.001, 1)
                    )
                ),
                folderNamesByPath = emptyMap()
            )
        )
        val controller = FilesBrowsingController(localFileSource = source)
        val video = source.listContents("/").first { it.name == "Movie.mkv" }
        val playbackItem = controller.playbackItemFor(video)
        val sources = playbackItem.externalSubtitleDiscovery!!.resolve()
        assertEquals(listOf("Movie.forced.VTT", "Movie.srt", "Movie.zh-CN.ass"), sources.map { it.displayName })
        assertTrue(sources.all { it.pathOrUrl.substringBeforeLast('/') == video.path.substringBeforeLast('/') })
    }

    @Test
    fun folderBookmarkPlaybackResolvesMatchingExternalSubtitles() = runBlocking {
        val root = Files.createTempDirectory("enchron-sidecars").toFile()
        val season = File(root, "Season 1").apply { mkdirs() }
        val matchingSrt = File(season, "Episode 01.zh-CN.srt")
        val matchingAss = File(season, "Episode 01.styled.ass")
        try {
            File(season, "Episode 01.mkv").writeText("video")
            matchingSrt.writeText("srt subtitle")
            matchingAss.writeText("ass subtitle")
            File(season, "Episode 02.srt").writeText("unrelated")

            val controller = LibraryController()
            assertTrue(controller.addLocalDirectory(root))
            assertNull(controller.state.value.errorMessage)
            assertEquals(1, controller.state.value.folders.size)
            controller.openFolder(controller.state.value.folders.first().id)
            assertEquals(1, controller.state.value.folders.size)
            controller.openFolder(controller.state.value.folders.first().id)
            assertEquals(1, controller.state.value.references.size)
            val reference = controller.state.value.references.first()
            val locator = reference.locator()
            assertTrue(locator is MediaReferenceLocator.DirectoryRelative)
            val dirLoc = locator as MediaReferenceLocator.DirectoryRelative
            assertEquals("Season 1/Episode 01.mkv", dirLoc.relativePath)
            assertEquals(root.canonicalPath, File(dirLoc.rootPath).canonicalPath)

            val playbackItem = controller.playbackItemFor(reference)
            val sources = playbackItem.externalSubtitleDiscovery!!.resolve()
            assertEquals(listOf("Episode 01.styled.ass", "Episode 01.zh-CN.srt"), sources.map { it.displayName })
            assertEquals(listOf(matchingAss.canonicalPath, matchingSrt.canonicalPath), sources.map { it.pathOrUrl })
            assertEquals(2, sources.map { it.id }.toSet().size)
            assertTrue(sources.all { it.id.isNotEmpty() && it.versionedIdentity != null })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun singleFileBookmarkDoesNotResolveSiblingExternalSubtitles() {
        val root = Files.createTempDirectory("enchron-single-file").toFile()
        try {
            val video = File(root, "Movie.mkv").apply { writeText("video") }
            File(root, "Movie.srt").writeText("subtitle")

            val controller = LibraryController()
            assertTrue(controller.addFile("", video.absolutePath))
            val reference = controller.state.value.references.single()
            val playbackItem = controller.playbackItemFor(reference)
            assertEquals(video.canonicalPath, playbackItem.urlOrPath)
            assertTrue(playbackItem.externalSubtitleSources.isEmpty())
            assertNull(playbackItem.externalSubtitleDiscovery)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun savedSourcePlaybackResolvesExternalSubtitles() = runBlocking {
        val sourceId = UUID.randomUUID().toString()
        val source = FakeFileDataSource(
            ownerDataSourceId = sourceId,
            catalog = FakeFileDataSource.Catalog(
                filesByPath = mapOf(
                    "/" to listOf(
                        FakeFileDataSource.FileSeed("Remote Movie.mkv", 1.0, 1),
                        FakeFileDataSource.FileSeed("Remote Movie.en.srt", 0.001, 1),
                        FakeFileDataSource.FileSeed("Remote Movie commentary.srt", 0.001, 1)
                    )
                ),
                folderNamesByPath = emptyMap()
            )
        )
        val browser = FilesBrowsingController(localFileSource = source, localDataSourceId = sourceId)
        val library = LibraryController(
            sourceSubtitleDiscovery = { _, path, ref ->
                val entry = MediaFileEntry(
                    id = ref.id,
                    sourceId = sourceId,
                    sourceKind = FileSourceKind.LOCAL_FOLDER,
                    name = ref.name,
                    path = path,
                    isDirectory = false
                )
                browser.playbackItemFor(entry).externalSubtitleDiscovery!!.resolve()
            }
        )
        assertTrue(library.addFile(sourceId, "fake://local/Remote%20Movie.mkv"))
        val ref = library.state.value.references.single().copy(name = "Remote Movie.mkv")
        val item = library.playbackItemFor(ref)
        val subtitles = item.externalSubtitleDiscovery!!.resolve()
        assertEquals(listOf("Remote Movie.en.srt"), subtitles.map { it.displayName })
    }

    @Test
    fun subtitleDiscoveryFailureDoesNotRejectPlaybackItem() = runBlocking {
        val controller = FilesBrowsingController(
            localFileSource = FakeFileDataSource(
                failureMode = FakeFileDataSource.FailureMode.ListingFails("directory unavailable")
            )
        )
        val video = MediaFileEntry(
            id = "vid-1",
            sourceId = "fake",
            sourceKind = FileSourceKind.LOCAL_FOLDER,
            name = "Movie.mkv",
            path = "fake://local/Movie.mkv",
            isDirectory = false,
            sizeBytes = 1_024L
        )
        val playbackItem = controller.playbackItemFor(video)
        assertEquals("fake://local/Movie.mkv", playbackItem.urlOrPath)
        assertTrue(playbackItem.externalSubtitleSources.isEmpty())
        assertTrue(playbackItem.externalSubtitleDiscovery!!.resolve().isEmpty())
    }

    @Test
    fun defaultCatalogBehavior() = runBlocking {
        val source = FakeFileDataSource()
        val files = source.listContents("/")
        assertEquals(9, files.size)
        assertTrue(files.any { it.name == "Interstellar.mkv" })
        assertTrue(files.any { it.name == "Dune Part Two.mkv" })
        assertEquals(listOf("Documentaries", "Empty"), source.listFolders("/").map { it.name }.sorted())
        assertEquals(listOf("Cosmos.mkv", "Planet Earth.mkv"), source.listContents("/Documentaries").map { it.name }.sorted())
        assertTrue(source.listContents("/Empty").isEmpty())
        assertTrue(source.listFolders("/Empty").isEmpty())
        assertEquals(9, source.listContents(".").size)
        assertEquals(9, source.listContents("").size)

        val arrival = files.first { it.name == "Arrival.mkv" }
        val resolved = source.resolvePlayableUrl(arrival)
        assertEquals(arrival.path, resolved)
        assertTrue(resolved.startsWith("fake://"))

        val failing = FakeFileDataSource(failureMode = FakeFileDataSource.FailureMode.ListingFails("connection dropped"))
        try {
            failing.listContents("/")
            fail("Expected failure")
        } catch (_: FakeFileDataSourceError) {
        }
        assertEquals(ConnectionStatus.FAILED, failing.connectionStatus.status)
        assertEquals(RemoteConnectionFailure.SERVER_UNREACHABLE, failing.connectionStatus.failure)
    }

    @Test
    fun demoDeepCatalogBehavior() = runBlocking {
        val source = FakeFileDataSource(catalog = FakeFileDataSource.Catalog.DEMO_DEEP)
        val rootFolders = source.listFolders("/").map { it.name }
        assertEquals(listOf("Movies", "Documentaries", "Concerts", "Empty"), rootFolders)
        assertEquals(rootFolders, source.listFolders(".").map { it.name })
        assertEquals(listOf("Sci-Fi", "Drama", "Animation"), source.listFolders("/Movies").map { it.name })
        assertEquals(listOf("Series"), source.listFolders("/Movies/Sci-Fi").map { it.name })
        val episodes = source.listContents("/Movies/Sci-Fi/Series")
        assertEquals(3, episodes.size)
        assertTrue(episodes.all { it.name.startsWith("Foundation") })
        assertTrue(source.listContents("/Empty").isEmpty())
        assertTrue(source.listFolders("/Empty").isEmpty())
        assertEquals(listOf("Empty Nested"), source.listFolders("/Concerts").map { it.name })
        assertTrue(source.listContents("/Concerts/Empty Nested").isEmpty())
        assertTrue(source.listFolders("/Concerts/Empty Nested").isEmpty())
    }

    @Test
    fun viewStateContracts() {
        val state = FilesScreenViewStateModel()
        assertFalse(state.applyDebugAlertField(FilesScreenAlertField.NEW_FOLDER_NAME, "Hidden"))
        assertTrue(state.newFolderName.isEmpty())
        state.isCreatingFolder = true
        assertTrue(state.applyDebugAlertField(FilesScreenAlertField.NEW_FOLDER_NAME, "Visible"))
        assertEquals("Visible", state.newFolderName)
        assertFalse(state.applyDebugAlertField(FilesScreenAlertField.RENAME_FOLDER_NAME, "Wrong"))
        assertTrue(state.renamedFolderName.isEmpty())

        val first = "/tmp/first.mkv"
        val second = "/tmp/second.mkv"
        assertEquals(
            FilesScreenFileImportAction.AddFiles(listOf(first, second)),
            FilesScreenFileImportKind.MEDIA_FILES.action(listOf(first, second))
        )
        assertEquals(
            FilesScreenFileImportAction.AddFolder(first),
            FilesScreenFileImportKind.FOLDER.action(listOf(first))
        )
        assertEquals(
            FilesScreenFileImportAction.AddFiles(emptyList()),
            FilesScreenFileImportKind.FOLDER.action(emptyList())
        )

        assertEquals(
            "Remove this library folder and its subfolders? Their media references will move to the parent location. Original media will not be changed.",
            FilesScreenViewStateModel.REMOVE_FOLDER_CONFIRMATION
        )
        assertEquals(
            "sourceConnection.webDAV.connect",
            FilesScreenReachabilityAction.SourceConnection(
                SourceConnectionKind.WEBDAV,
                FilesScreenSourceConnectionInteraction.CONNECT
            ).probeName
        )
        assertEquals(
            "manage.selectMultiple",
            FilesScreenReachabilityAction.Manage(FilesScreenManageAction.SELECT_MULTIPLE).probeName
        )
        assertEquals(
            "sidebar.add.smb",
            FilesScreenReachabilityAction.SidebarAddSource(SourceConnectionKind.SMB).probeName
        )
    }

    @Test
    fun folderOrdering() {
        fun folder(name: String, modified: Long?): MediaFileEntry {
            return MediaFileEntry(
                id = "folder-$name",
                sourceId = "s",
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = name,
                path = "/$name",
                isDirectory = true,
                modifiedEpochSec = modified ?: 0L,
                modifiedEpochSecNullable = modified
            )
        }
        val folders = listOf(folder("Zeta", 100L), folder("alpha", 300L), folder("Mid", null))
        assertEquals(listOf("alpha", "Mid", "Zeta"), MediaSortCriteria(FileSortKey.SIZE, true).sortedFolders(folders).map { it.name })
        assertEquals(listOf("Zeta", "Mid", "alpha"), MediaSortCriteria(FileSortKey.SIZE, false).sortedFolders(folders).map { it.name })
        assertEquals(listOf("Zeta", "alpha", "Mid"), MediaSortCriteria(FileSortKey.DATE_MODIFIED, true).sortedFolders(folders).map { it.name })
        assertEquals(listOf("alpha", "Zeta", "Mid"), MediaSortCriteria(FileSortKey.DATE_MODIFIED, false).sortedFolders(folders).map { it.name })

        val tied = listOf("Zeta", "alpha", "Mid").map { folder(it, 100L) }
        assertEquals(listOf("alpha", "Mid", "Zeta"), MediaSortCriteria(FileSortKey.DATE_MODIFIED, true).sortedFolders(tied).map { it.name })
        assertEquals(listOf("alpha", "Mid", "Zeta"), MediaSortCriteria(FileSortKey.DATE_MODIFIED, false).sortedFolders(tied).map { it.name })
    }

    @Test
    fun availabilityAndLibraryFolders() {
        val folderOnly = SortKeyAvailability(datedItemCount = 2, sizedItemCount = 0)
        assertTrue(folderOnly.canOrder(FileSortKey.NAME))
        assertTrue(folderOnly.canOrder(FileSortKey.DATE_MODIFIED))
        assertFalse(folderOnly.canOrder(FileSortKey.SIZE))

        val undated = SortKeyAvailability(datedItemCount = 0, sizedItemCount = 0)
        assertTrue(undated.canOrder(FileSortKey.NAME))
        assertFalse(undated.canOrder(FileSortKey.DATE_MODIFIED))
        assertFalse(undated.canOrder(FileSortKey.SIZE))

        val mixed = SortKeyAvailability(datedItemCount = 5, sizedItemCount = 3)
        assertTrue(mixed.canOrder(FileSortKey.NAME))
        assertTrue(mixed.canOrder(FileSortKey.DATE_MODIFIED))
        assertTrue(mixed.canOrder(FileSortKey.SIZE))

        val decoded = Json.decodeFromString(
            LibraryFolder.serializer(),
            """{"id":"${UUID.randomUUID()}","name":"Watch Later"}"""
        )
        assertNull(decoded.createdAtEpochMs)
        assertNotNull(newLibraryFolder("New", null).createdAtEpochMs)

        val folders = listOf(
            LibraryFolder(id = "1", name = "alpha", createdAtEpochMs = 300_000L),
            LibraryFolder(id = "2", name = "Mid", createdAtEpochMs = null),
            LibraryFolder(id = "3", name = "Zeta", createdAtEpochMs = 100_000L)
        ).sortedWith(Comparator { a, b -> a.name.compareTo(b.name, ignoreCase = true) })
        assertEquals(listOf("Zeta", "alpha", "Mid"), MediaSortCriteria.dated(folders, true) { it.createdAtEpochMs }.map { it.name })
        assertEquals(listOf("alpha", "Zeta", "Mid"), MediaSortCriteria.dated(folders, false) { it.createdAtEpochMs }.map { it.name })
    }

    @Test
    fun nestedNavigationAndDisconnect() = runBlocking {
        val root = Files.createTempDirectory("enchron-local-source").toFile()
        val season = File(root, "Season 1").apply { mkdirs() }
        val episode = File(season, "Episode 01.mkv")
        try {
            episode.writeText("episode")
            File(season, "notes.txt").writeText("notes")
            File(root, "Feature.mp4").writeText("feature")

            val sourceId = UUID.randomUUID().toString()
            val adapter = LocalFileDataSourceAdapter(sourceId = sourceId)
            adapter.connect(RemoteConnectionInfo(sourceType = FileSourceKind.LOCAL_FOLDER, rootPath = root.absolutePath))

            val rootFolders = adapter.listFolders(".")
            val listedSeason = rootFolders.single()
            assertEquals(listOf("Season 1"), rootFolders.map { it.name })
            assertEquals(sourceId, listedSeason.sourceId)
            assertNotNull(listedSeason.modifiedEpochSecNullable)
            assertEquals(season.canonicalPath, File(listedSeason.path).canonicalPath)
            assertEquals(listOf("Feature.mp4"), adapter.listContents(".").map { it.name })

            val nested = adapter.listContents(listedSeason.path)
            val listedEpisode = nested.single()
            assertEquals(listOf("Episode 01.mkv"), nested.map { it.name })
            assertEquals(episode.canonicalPath, File(listedEpisode.path).canonicalPath)
            assertEquals(episode.canonicalPath, adapter.resolvePlayableUrl(listedEpisode))

            adapter.disconnect()
            try {
                adapter.listContents(".")
                fail("Expected LocalDataSourceException after disconnect")
            } catch (ex: LocalDataSourceException) {
                assertEquals(LocalDataSourceError.NOT_CONNECTED, ex.error)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun singlePassDirectoryListing() = runBlocking {
        val root = Files.createTempDirectory("enchron-local-single-pass").toFile()
        val season = File(root, "Season 1").apply { mkdirs() }
        try {
            File(root, "Feature.mp4").writeText("feature")
            File(root, "notes.txt").writeText("notes")

            val calls = AtomicInteger(0)
            val sourceId = UUID.randomUUID().toString()
            val adapter = LocalFileDataSourceAdapter(
                sourceId = sourceId,
                directoryLister = LocalDirectoryLister { dir ->
                    calls.incrementAndGet()
                    dir.listFiles()?.toList().orEmpty()
                }
            )
            adapter.connect(RemoteConnectionInfo(sourceType = FileSourceKind.LOCAL_FOLDER, rootPath = root.absolutePath))

            val singlePass = adapter.listDirectorySinglePass(".")
            assertEquals(1, calls.get())
            assertEquals(listOf("Feature.mp4"), singlePass.files.map { it.name })
            assertEquals(listOf("Season 1"), singlePass.folders.map { it.name })
            assertEquals(sourceId, singlePass.folders.first().sourceId)

            val separateFiles = adapter.listContents(".")
            val separateFolders = adapter.listFolders(".")
            assertEquals(3, calls.get())
            assertEquals(singlePass.files.map { it.name }, separateFiles.map { it.name })
            assertEquals(singlePass.files.map { it.sizeBytes }, separateFiles.map { it.sizeBytes })
            assertEquals(singlePass.folders, separateFolders)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun testDiscoveryAdmissionScopeNormalizationAndPlayableDerivation() {
        val expected = setOf(
            "mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "flv", "iso",
            "m4a", "mp3", "flac", "wav", "ogg", "opus", "aiff"
        )
        assertEquals(expected, MediaDiscoveryAdmissionPolicy.mediaFiles.normalizedExtensions)
        assertEquals(
            setOf("mp4", "mkv", "iso"),
            MediaDiscoveryAdmissionPolicy.create(listOf("MP4", "MkV", "ISO")).normalizedExtensions
        )
        assertEquals(
            MediaDiscoveryAdmissionPolicy.mediaFiles.normalizedExtensions,
            MediaFileFilter.playable.normalizedExtensions
        )
    }

    @Test
    fun testSortByNameDateAndSize() {
        val files = listOf(
            MediaFileEntry("1", "s", FileSourceKind.LOCAL_FOLDER, "Gamma.mp4", "/tmp/gamma.mp4", false, sizeBytes = 30L, modifiedEpochSec = 20L),
            MediaFileEntry("2", "s", FileSourceKind.LOCAL_FOLDER, "beta.mp4", "/tmp/beta.mp4", false, sizeBytes = 10L, modifiedEpochSec = 30L),
            MediaFileEntry("3", "s", FileSourceKind.LOCAL_FOLDER, "Alpha.mp4", "/tmp/alpha.mp4", false, sizeBytes = 20L, modifiedEpochSec = 10L)
        )
        assertEquals(listOf("Alpha.mp4", "beta.mp4", "Gamma.mp4"), MediaSortCriteria(FileSortKey.NAME, true).sortedFiles(files).map { it.name })
        assertEquals(listOf("beta.mp4", "Gamma.mp4", "Alpha.mp4"), MediaSortCriteria(FileSortKey.DATE_MODIFIED, false).sortedFiles(files).map { it.name })
        assertEquals(listOf("beta.mp4", "Alpha.mp4", "Gamma.mp4"), MediaSortCriteria(FileSortKey.SIZE, true).sortedFiles(files).map { it.name })
    }

    @Test
    fun finiteResultDomain() {
        assertEquals(
            listOf(
                RemoteConnectionFailure.CREDENTIALS_REJECTED,
                RemoteConnectionFailure.SERVER_UNREACHABLE,
                RemoteConnectionFailure.INVALID_ADDRESS,
                RemoteConnectionFailure.REQUIRES_HTTPS
            ),
            RemoteConnectionFailure.entries
        )
        val allResults = listOf(RemoteConnectionResult.Connected) + RemoteConnectionFailure.entries.map { RemoteConnectionResult.Failed(it) }
        assertEquals(5, allResults.size)
    }

    @Test
    fun urlFailureClassification() = runBlocking {
        var tlsProbed = false
        val diagnoser = RemoteConnectionFailureDiagnoser {
            tlsProbed = true
            false
        }
        val url = "https://media.example.test"
        assertEquals(
            RemoteConnectionFailure.CREDENTIALS_REJECTED,
            diagnoser.diagnose(UrlFailureException(UrlFailureCode.USER_AUTHENTICATION_REQUIRED), url)
        )
        assertEquals(
            RemoteConnectionFailure.SERVER_UNREACHABLE,
            diagnoser.diagnose(UrlFailureException(UrlFailureCode.TIMED_OUT), url)
        )
        assertEquals(
            RemoteConnectionFailure.INVALID_ADDRESS,
            diagnoser.diagnose(UrlFailureException(UrlFailureCode.BAD_URL), url)
        )
        assertFalse(tlsProbed)
    }

    @Test
    fun adapterFailureMapping() {
        assertEquals(RemoteConnectionFailure.CREDENTIALS_REJECTED, FilesBrowsingController.connectionFailure(SmbError.AuthenticationFailed()))
        assertEquals(RemoteConnectionFailure.INVALID_ADDRESS, FilesBrowsingController.connectionFailure(SmbError.InvalidConnectionInfo()))
        assertEquals(RemoteConnectionFailure.SERVER_UNREACHABLE, FilesBrowsingController.connectionFailure(SmbError.NetworkFailed("offline")))
        assertEquals(RemoteConnectionFailure.CREDENTIALS_REJECTED, FilesBrowsingController.connectionFailure(WebDavError.RequestFailed(403)))
        assertEquals(RemoteConnectionFailure.SERVER_UNREACHABLE, FilesBrowsingController.connectionFailure(UrlFailureException(UrlFailureCode.CANNOT_FIND_HOST)))
    }

    @Test
    fun viewModelReturnsTypedResult() = runBlocking {
        val source = remoteSource()
        val failingAdapter = StubBrowsingFileSource(
            onConnect = { throw RemoteConnectionFailureException(RemoteConnectionFailure.CREDENTIALS_REJECTED) }
        )
        val failingController = FilesBrowsingController(
            localFileSource = FakeFileDataSource(),
            makeRemoteAdapter = { _, _ -> failingAdapter }
        )
        assertEquals(
            RemoteConnectionResult.Failed(RemoteConnectionFailure.CREDENTIALS_REJECTED),
            failingController.connectToDataSource(source)
        )
        assertNull(failingController.state.value.errorMessage)

        val successController = FilesBrowsingController(
            localFileSource = FakeFileDataSource(),
            makeRemoteAdapter = { _, _ -> StubBrowsingFileSource() }
        )
        assertEquals(RemoteConnectionResult.Connected, successController.connectToDataSource(source))
        assertNull(successController.state.value.errorMessage)
    }

    @Test
    fun automaticReconnectFailuresRemainVisible() = runBlocking {
        for (sourceType in listOf(FileSourceKind.WEBDAV, FileSourceKind.SMB)) {
            val connectCount = AtomicInteger(0)
            val listCount = AtomicInteger(0)
            val adapter = StubBrowsingFileSource(
                onConnect = {
                    val call = connectCount.incrementAndGet()
                    if (call > 1) throw RemoteConnectionFailureException(RemoteConnectionFailure.CREDENTIALS_REJECTED)
                },
                onListContents = {
                    val call = listCount.incrementAndGet()
                    if (call > 1) {
                        if (sourceType == FileSourceKind.SMB) throw SmbError.NotConnected()
                        throw WebDavError.NotConnected()
                    }
                    emptyList()
                }
            )
            val controller = FilesBrowsingController(
                localFileSource = FakeFileDataSource(),
                makeRemoteAdapter = { _, _ -> adapter }
            )
            assertEquals(RemoteConnectionResult.Connected, controller.connectToDataSource(remoteSource(sourceType)))
            controller.loadCurrentLevel()
            assertEquals(2, connectCount.get())
            assertEquals(
                RemoteConnectionFailure.CREDENTIALS_REJECTED.sourceConnectionMessage,
                controller.state.value.errorMessage
            )
            controller.dismissCurrentError()
            controller.loadCurrentLevel()
            assertEquals(3, connectCount.get())
            assertEquals(
                RemoteConnectionFailure.CREDENTIALS_REJECTED.sourceConnectionMessage,
                controller.state.value.errorMessage
            )
        }
    }
}
