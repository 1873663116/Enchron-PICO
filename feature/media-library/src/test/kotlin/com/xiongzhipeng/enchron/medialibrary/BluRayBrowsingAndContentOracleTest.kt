package com.xiongzhipeng.enchron.medialibrary

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class BluRayBrowsingAndContentOracleTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun vectorsRoot(): JsonObject {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            val candidate = File(dir, "config/upstream/vectors/media-library.json")
            if (candidate.isFile) {
                return json.parseToJsonElement(candidate.readText(Charsets.UTF_8)).jsonObject
            }
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate config/upstream/vectors/media-library.json")
    }

    private fun authoredCatalog(name: String): BluRayDiscCatalog {
        val corpus = vectorsRoot()["bluRayAuthoredCorpus"]!!.jsonObject
        return json.decodeFromJsonElement(BluRayDiscCatalog.serializer(), corpus[name]!!)
    }

    private fun bluRayTitle(
        id: Int,
        seconds: Double,
        name: String? = null,
        isMain: Boolean = false,
        clips: List<BluRayClip>
    ): BluRayDiscTitle {
        return BluRayDiscTitle(
            playlistId = BluRayPlaylistId(id),
            ordinal = id,
            optionalName = name,
            durationSeconds = seconds,
            isMain = isMain,
            clips = clips
        )
    }

    private fun bluRayClip(
        id: String,
        seconds: Double,
        start: Double = 0.0,
        inPoint: Double = 0.0,
        stillMode: Int = 0,
        interactive: Boolean = false,
        audioLanguage: String? = null
    ): BluRayClip {
        val streams = mutableListOf(
            BluRayStream(pid = 4_113, codingType = 27, kind = BluRayStreamKind.VIDEO, language = null, format = 6)
        )
        if (audioLanguage != null) {
            streams.add(BluRayStream(pid = 4_352, codingType = 129, kind = BluRayStreamKind.AUDIO, language = audioLanguage))
        }
        return BluRayClip(
            clipId = id,
            startTimeSeconds = start,
            inTimeSeconds = inPoint,
            outTimeSeconds = inPoint + seconds,
            byteStart = 0L,
            byteEnd = 192_000L,
            packetCount = 1_000,
            streams = streams,
            stillMode = stillMode,
            hasInteractiveGraphics = interactive
        )
    }

    @Test
    fun realISOCatalogs() {
        val multiCatalog = authoredCatalog("HDMV-2d")
        assertEquals(110, multiCatalog.titles.size)
        assertEquals(0, multiCatalog.titles.first().playlistId.rawValue)
        assertEquals(0.04171111111111111, multiCatalog.titles.first().durationSeconds, 1e-12)
        assertEquals(43, multiCatalog.titles[43].playlistId.rawValue)
        assertEquals(1500.0402222222222, multiCatalog.titles[43].durationSeconds, 1e-12)
        assertEquals(109, multiCatalog.titles.last().playlistId.rawValue)
        assertEquals(9009.0, multiCatalog.titles.last().durationSeconds, 1e-12)
        assertEquals(listOf(109), multiCatalog.titles.filter { it.isMain }.map { it.playlistId.rawValue })

        val singleCatalog = authoredCatalog("FEL_test_for_AVS")
        assertEquals(listOf(0), singleCatalog.titles.map { it.playlistId.rawValue })
        assertEquals(119.91144444444444, singleCatalog.titles[0].durationSeconds, 1e-12)
        assertTrue(singleCatalog.titles[0].isMain)

        val liveMultiDir = File("/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DiscImages/AVS-HD-709/HDMV-2d")
        if (liveMultiDir.isDirectory) {
            val parsedMulti = BluRayBdmvCatalogParser.parseDirectory(liveMultiDir)
            assertEquals(110, parsedMulti.titles.size)
            assertEquals(9009.0, parsedMulti.titles.last().durationSeconds, 1e-12)
            assertEquals(listOf(109), parsedMulti.titles.filter { it.isMain }.map { it.playlistId.rawValue })
        }
        val liveSingleDir = File("/Volumes/Cortisol/DevSpace/EnchronWorkspace/TestMedia/Samples/DiscImages/DolbyVision-Profile7-FEL/FEL_test_for_AVS")
        if (liveSingleDir.isDirectory) {
            val parsedSingle = BluRayBdmvCatalogParser.parseDirectory(liveSingleDir)
            assertEquals(listOf(0), parsedSingle.titles.map { it.playlistId.rawValue })
            assertEquals(119.91144444444444, parsedSingle.titles[0].durationSeconds, 1e-12)
        }
    }

    @Test
    fun identityAccessibilityAndPersistence() {
        val disc = LibraryVersionedMediaIdentity(
            mediaIdentity = LibraryMediaIdentity.remote(
                sourceKey = "webdav:https:media.example.test:443:guest",
                canonicalPath = "/Films/Feature.iso"
            ),
            contentRevision = LibraryContentRevision.directoryManifest("catalog-v1".toByteArray(Charsets.UTF_8))
        )
        assertEquals(
            LibraryVersionedMediaIdentity.bluRayPlaylist(disc, 42),
            LibraryVersionedMediaIdentity.bluRayPlaylist(disc, 42)
        )
        assertNotEquals(
            LibraryVersionedMediaIdentity.bluRayPlaylist(disc, 42),
            LibraryVersionedMediaIdentity.bluRayPlaylist(disc, 43)
        )

        val title = BluRayTitleItem(
            playlistId = BluRayPlaylistId(42),
            ordinal = 7,
            displayName = "Bonus Feature",
            durationSeconds = 6_005.25,
            isMain = false
        )
        assertEquals("Bonus Feature, Duration 1 hr 40 min", BluRayTitleAccessibility.label(title, "1 hr 40 min"))
        assertEquals(
            "Feature",
            FileListGroupItem.video(title = "Feature", fileSize = "1 GB", duration = "2 hr").resolvedAccessibilityLabel
        )

        val reference = MediaReference(
            id = UUID.randomUUID().toString(),
            name = "Feature.iso",
            sourceId = UUID.randomUUID().toString(),
            path = "/Feature.iso",
            isBluRayDisc = true,
            content = MediaReferenceContent.BLURAY_DISC
        )
        val encoded = json.encodeToString(MediaReference.serializer(), reference)
        assertEquals(MediaReferenceContent.BLURAY_DISC, json.decodeFromString(MediaReference.serializer(), encoded).content)
        val legacyJson = """{"id":"ref-legacy","name":"Feature.mkv","sourceId":"s1","path":"/Feature.mkv"}"""
        assertEquals(MediaReferenceContent.MEDIA_FILE, json.decodeFromString(MediaReference.serializer(), legacyJson).content)
    }

    @Test
    fun directoryManifestAndLocalDetection() = runBlocking {
        val root = Files.createTempDirectory("enchron-manifest").toFile()
        val playlistDir = File(root, "BDMV/PLAYLIST").apply { mkdirs() }
        val clipDir = File(root, "BDMV/CLIPINF").apply { mkdirs() }
        val bdmv = File(root, "BDMV")
        try {
            File(bdmv, "index.bdmv").writeBytes("INDX0200".toByteArray(Charsets.UTF_8))
            val playlistFile = File(playlistDir, "00042.mpls")
            playlistFile.writeBytes("playlist-a".toByteArray(Charsets.UTF_8))
            File(clipDir, "00001.clpi").writeBytes("clip-info".toByteArray(Charsets.UTF_8))
            val clip = BluRayClip(
                clipId = "00001",
                startTimeSeconds = 0.0,
                inTimeSeconds = 1.0,
                outTimeSeconds = 11.0,
                byteStart = 192L,
                byteEnd = 1_920L,
                packetCount = 10,
                streams = emptyList()
            )
            val firstTitle = BluRayDiscTitle(playlistId = BluRayPlaylistId(42), ordinal = 0, durationSeconds = 10.0, clips = listOf(clip))
            val reorderedTitle = BluRayDiscTitle(playlistId = BluRayPlaylistId(42), ordinal = 99, durationSeconds = 10.0, clips = listOf(clip))
            val source = BluRayDiscSource.LocalUrl(root.absolutePath)
            val first = BluRayCatalogProjectionLoader.canonicalManifest(listOf(firstTitle), source)
            val reordered = BluRayCatalogProjectionLoader.canonicalManifest(listOf(reorderedTitle), source)
            playlistFile.writeBytes("playlist-b".toByteArray(Charsets.UTF_8))
            val changed = BluRayCatalogProjectionLoader.canonicalManifest(listOf(firstTitle), source)
            assertTrue(first.contentEquals(reordered))
            assertFalse(first.contentEquals(changed))
            assertEquals(root, BluRayLibraryDetector.bluRayDiscRoot(root))
            assertEquals(bdmv, BluRayLibraryDetector.bluRayDiscRoot(bdmv))
            val ordinary = File(root, "ordinary").apply { mkdirs() }
            assertNull(BluRayLibraryDetector.bluRayDiscRoot(ordinary))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun playAllExcluded() {
        fun clip(id: String, seconds: Double, audio: Int? = null): BluRayClip {
            val streams = mutableListOf(BluRayStream(pid = 4113, codingType = 27, kind = BluRayStreamKind.VIDEO, language = null))
            if (audio != null) {
                streams.add(BluRayStream(pid = audio, codingType = 129, kind = BluRayStreamKind.AUDIO, language = null))
            }
            return BluRayClip(
                clipId = id,
                startTimeSeconds = 0.0,
                inTimeSeconds = 0.0,
                outTimeSeconds = seconds,
                byteStart = 0L,
                byteEnd = 192L,
                packetCount = 1,
                streams = streams
            )
        }
        val catalog = BluRayDiscCatalog(
            titles = listOf(
                BluRayDiscTitle(BluRayPlaylistId(800), 0, null, 8_862.0, true, listOf(clip("00340", 8_862.0))),
                BluRayDiscTitle(BluRayPlaylistId(801), 1, null, 8_862.0, false, listOf(clip("00340", 8_862.0, audio = 4353))),
                BluRayDiscTitle(
                    BluRayPlaylistId(20),
                    2,
                    null,
                    13_346.0,
                    false,
                    (0 until 8).map { idx -> clip(if (idx % 2 == 0) "00336" else "00337", 1_668.0) }
                )
            )
        )
        val titles = LoadedBluRayCatalog(catalog, ByteArray(0)).present("Disc.iso", null).second
        assertEquals(listOf(800, 801), titles.map { it.playlistId.rawValue })
    }

    @Test
    fun discBrowsingAndSelection() = runBlocking {
        val image = MediaFileEntry(
            id = "iso-1",
            sourceId = "local",
            sourceKind = FileSourceKind.LOCAL_FOLDER,
            name = "Feature.iso",
            path = "/fixture/Feature.iso",
            isDirectory = false,
            isBluRayDisc = true,
            sizeBytes = 1_024L,
            modifiedEpochSec = 1_700_000_000L
        )
        val source = StubBrowsingFileSource(files = listOf(image))
        var captured: LibraryPlaybackItem? = null
        val controller = FilesBrowsingController(
            localFileSource = source,
            bluRayCatalogLoader = {
                BluRayDiscCatalog(
                    titles = listOf(
                        bluRayTitle(8, 6_005.25, isMain = true, clips = listOf(bluRayClip("00008", 6_005.25))),
                        bluRayTitle(42, 602.5, name = "Behind the scenes", clips = listOf(bluRayClip("00042", 602.5)))
                    )
                )
            },
            onPlayItem = { captured = it }
        )
        controller.loadCurrentLevel()
        controller.openBluRayDisc(image)
        assertEquals(listOf(8, 42), controller.state.value.currentBluRayTitles.map { it.playlistId.rawValue })
        assertEquals(listOf(6_005.25, 602.5), controller.state.value.currentBluRayTitles.map { it.durationSeconds })
        assertEquals(listOf("Feature", "Behind the scenes"), controller.state.value.currentBluRayTitles.map { it.displayName })
        assertTrue(controller.state.value.currentBluRayGroups.isEmpty())
        assertTrue(controller.state.value.isBrowsingBluRayDisc)
        assertTrue(controller.state.value.canNavigateBack)
        assertTrue(controller.state.value.currentLevelHasSettled)

        val queries = listOf(
            " Feature " to listOf(8),
            "BEHIND" to listOf(42),
            "unavailable title" to emptyList(),
            " " to listOf(8, 42)
        )
        for ((query, expected) in queries) {
            controller.setSearchText(query)
            assertEquals(expected, controller.state.value.displayedBluRayTitles.map { it.playlistId.rawValue })
        }
        controller.openBluRayGroup(BluRayContentGroupKind.ADDITIONAL)
        assertEquals(listOf(8, 42), controller.state.value.currentBluRayTitles.map { it.playlistId.rawValue })
        assertTrue(controller.state.value.currentBluRayGroups.isEmpty())

        assertTrue(controller.navigateUpAsync())
        assertFalse(controller.state.value.isBrowsingBluRayDisc)
        assertTrue(controller.navigateForwardAsync())
        assertEquals(listOf(8, 42), controller.state.value.currentBluRayTitles.map { it.playlistId.rawValue })

        controller.selectBluRayTitle(controller.state.value.currentBluRayTitles.last())
        val item = captured
        assertNotNull(item)
        assertEquals("/fixture/Feature.iso", item!!.urlOrPath)
        assertEquals(
            MediaPlaybackSelection.BluRayPlaylist(BluRayPlaylistId(42), BluRayDiscSource.LocalUrl("/fixture/Feature.iso")),
            item.selection
        )
        assertEquals("Behind the scenes", item.displayName)

        val localSourceId = UUID.randomUUID().toString()
        val resolverController = FilesBrowsingController(localFileSource = source, localDataSourceId = localSourceId)
        val resolved = resolverController.resolveLocalSourcePath(localSourceId, "/Volumes/media/Disc.iso")
        assertEquals("/Volumes/media/Disc.iso", resolved)

        val corruptController = FilesBrowsingController(
            localFileSource = source,
            bluRayCatalogLoader = { throw BluRayDiscError.Corrupt("The Blu-ray disc is damaged or incomplete.") }
        )
        corruptController.loadCurrentLevel()
        corruptController.openBluRayDisc(image)
        assertFalse(corruptController.state.value.isBrowsingBluRayDisc)
        assertEquals("The Blu-ray disc is damaged or incomplete.", corruptController.state.value.errorMessage)
        assertEquals(listOf(image), corruptController.state.value.files)
    }

    @Test
    fun singleFilmAndAuthoredNaming() {
        val single = BluRayDiscContent.project(
            BluRayDiscCatalog(titles = listOf(bluRayTitle(7, 119.911444, clips = listOf(bluRayClip("00001", 119.911444))))),
            sourceName = "FEL_test_for_AVS.iso"
        )
        assertEquals("FEL_test_for_AVS", single.name)
        assertEquals(listOf(7), single.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("FEL_test_for_AVS"), single.primaryTitles.map { it.displayName })
        assertTrue(single.groups.isEmpty())
        assertTrue(single is BluRayDiscContent.Feature)

        val authored = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(bluRayTitle(4, 120.0, name = "  Opening film  ", clips = listOf(bluRayClip("00004", 120.0)))),
                optionalName = "  Author's disc  "
            ),
            sourceName = "Container.iso"
        )
        assertEquals("Author's disc", authored.name)
        assertEquals(listOf("Opening film"), authored.primaryTitles.map { it.displayName })
        assertEquals(listOf(4), authored.primaryTitles.map { it.playlistId.rawValue })
    }

    @Test
    fun editionMatching() {
        val editions = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(20, 110.0, clips = listOf(bluRayClip("A", 60.0), bluRayClip("X", 10.0, start = 60.0), bluRayClip("B", 40.0, start = 70.0))),
                    bluRayTitle(10, 100.0, isMain = true, clips = listOf(bluRayClip("A", 60.0), bluRayClip("B", 40.0, start = 60.0)))
                )
            ),
            sourceName = "Feature.iso"
        )
        assertEquals("Feature", editions.name)
        assertEquals(listOf(10, 20), editions.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("1m 40s · Feature", "1m 50s · Feature"), editions.primaryTitles.map { it.displayName })
        assertTrue(editions.groups.isEmpty())

        val splitClip = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(
                        4,
                        160.0,
                        clips = listOf(
                            bluRayClip("A", 40.0),
                            bluRayClip("X", 10.0, start = 40.0),
                            bluRayClip("A", 60.0, start = 50.0, inPoint = 40.0),
                            bluRayClip("B", 50.0, start = 110.0)
                        )
                    ),
                    bluRayTitle(3, 150.0, isMain = true, clips = listOf(bluRayClip("A", 100.0), bluRayClip("B", 50.0, start = 100.0)))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(3, 4), splitClip.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("2m 30s · Film", "2m 40s · Film"), splitClip.primaryTitles.map { it.displayName })

        val full = 90_090.0 / 90_000.0
        val half = 45_045.0 / 90_000.0
        val tickExact = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, full, clips = listOf(bluRayClip("A", half), bluRayClip("A", half, start = half, inPoint = half))),
                    bluRayTitle(1, full, clips = listOf(bluRayClip("A", full)))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(1, 2), tickExact.primaryTitles.map { it.playlistId.rawValue })
        assertTrue(tickExact.groups.isEmpty())
    }

    @Test
    fun collectionClassification() {
        val repeated = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(1, 100.0, clips = listOf(bluRayClip("A", 100.0))),
                    bluRayTitle(2, 100.0, clips = listOf(bluRayClip("A", 50.0), bluRayClip("A", 50.0, start = 50.0)))
                )
            ),
            sourceName = "Programs"
        )
        assertTrue(repeated.primaryTitles.isEmpty())
        assertEquals(listOf(BluRayContentGroupKind.VIDEOS, BluRayContentGroupKind.SEQUENCES), repeated.groups.map { it.kind })
        assertEquals(listOf(1, 2), repeated.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        val independent = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(3, 100.0, isMain = true, clips = listOf(bluRayClip("B", 100.0))),
                    bluRayTitle(9, 100.0, clips = listOf(bluRayClip("A", 100.0)))
                )
            ),
            sourceName = "Programs.iso"
        )
        assertEquals("Programs", independent.name)
        assertTrue(independent.primaryTitles.isEmpty())
        assertEquals(listOf(BluRayContentGroupKind.VIDEOS), independent.groups.map { it.kind })
        assertEquals(listOf(9, 3), independent.groups[0].titles.map { it.playlistId.rawValue })
        assertEquals(listOf(false, false), independent.groups[0].titles.map { it.isMain })
        assertEquals(
            listOf("Item 1 · Videos · 1m 40s · H.264 1080p", "Item 2 · Videos · 1m 40s · H.264 1080p"),
            independent.groups[0].titles.map { it.displayName }
        )
        assertTrue(independent is BluRayDiscContent.Collection)

        val reordered = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 100.0, clips = listOf(bluRayClip("B", 50.0), bluRayClip("A", 50.0, start = 50.0))),
                    bluRayTitle(1, 100.0, clips = listOf(bluRayClip("A", 50.0), bluRayClip("B", 50.0, start = 50.0)))
                )
            ),
            sourceName = "Programs"
        )
        assertTrue(reordered.primaryTitles.isEmpty())
        assertEquals(listOf(BluRayContentGroupKind.SEQUENCES), reordered.groups.map { it.kind })
        assertEquals(listOf(1, 2), reordered.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        val still = BluRayDiscContent.project(
            BluRayDiscCatalog(titles = listOf(bluRayTitle(11, 15.0, clips = listOf(bluRayClip("S", 15.0, stillMode = 2))))),
            sourceName = "Gallery"
        )
        assertTrue(still.primaryTitles.isEmpty())
        assertEquals(listOf(BluRayContentGroupKind.STILL_IMAGES), still.groups.map { it.kind })
        assertEquals(listOf(11), still.groups.flatMap { it.titles }.map { it.playlistId.rawValue })
        assertEquals(listOf("Still images · 15s · H.264 1080p"), still.groups.flatMap { it.titles }.map { it.displayName })
    }

    @Test
    fun equalLengthVersions() {
        val reordered = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 120.0, clips = listOf(bluRayClip("A", 40.0), bluRayClip("C", 40.0, start = 40.0), bluRayClip("B", 40.0, start = 80.0))),
                    bluRayTitle(1, 120.0, isMain = true, clips = listOf(bluRayClip("A", 40.0), bluRayClip("B", 40.0, start = 40.0), bluRayClip("C", 40.0, start = 80.0)))
                )
            ),
            sourceName = "Feature"
        )
        assertEquals(listOf(1, 2), reordered.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("2m 00s · Version 1 · Feature", "2m 00s · Version 2 · Feature"), reordered.primaryTitles.map { it.displayName })

        val audio = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 100.0, clips = listOf(bluRayClip("A", 100.0, audioLanguage = "fra"))),
                    bluRayTitle(1, 100.0, clips = listOf(bluRayClip("A", 100.0, audioLanguage = "eng")))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(1, 2), audio.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("1m 40s · Version 1 · Film", "1m 40s · Version 2 · Film"), audio.primaryTitles.map { it.displayName })
        assertTrue(audio.groups.isEmpty())
    }

    @Test
    fun primaryAndAdditionalSeparation() {
        val subset = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 10.0, clips = listOf(bluRayClip("A", 10.0))),
                    bluRayTitle(1, 100.0, clips = listOf(bluRayClip("A", 60.0), bluRayClip("B", 40.0, start = 60.0)))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(1), subset.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), subset.groups.map { it.kind })
        assertEquals(listOf(2), subset.groups.flatMap { it.titles }.map { it.playlistId.rawValue })
        assertEquals(listOf("Videos · 10s · H.264 1080p"), subset.groups.flatMap { it.titles }.map { it.displayName })

        val misleading = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(4, 2.0, isMain = true, clips = listOf(bluRayClip("M", 2.0, interactive = true))),
                    bluRayTitle(8, 100.0, clips = listOf(bluRayClip("F", 100.0)))
                )
            ),
            sourceName = "Film.iso"
        )
        assertEquals(listOf(8), misleading.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("Film"), misleading.primaryTitles.map { it.displayName })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), misleading.groups.map { it.kind })
        assertEquals(listOf(4), misleading.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        val withBonus = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2_001, 45.0, name = "Production notes", clips = listOf(bluRayClip("BONUS", 45.0))),
                    bluRayTitle(1_900, 0.458777, clips = listOf(bluRayClip("MENU", 0.458777, interactive = true))),
                    bluRayTitle(0, 888.0, isMain = true, clips = listOf(bluRayClip("MOVIE", 888.0)))
                )
            ),
            sourceName = "Sintel.iso"
        )
        assertEquals("Sintel", withBonus.name)
        assertEquals(listOf(0), withBonus.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("Sintel"), withBonus.primaryTitles.map { it.displayName })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), withBonus.groups.map { it.kind })
        assertEquals(listOf(2_001, 1_900), withBonus.groups.flatMap { it.titles }.map { it.playlistId.rawValue })
        assertEquals(listOf("Production notes", "Videos · 0.459s · H.264 1080p"), withBonus.groups.flatMap { it.titles }.map { it.displayName })

        val dup = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 100.0, clips = listOf(bluRayClip("A", 100.0))),
                    bluRayTitle(1, 100.0, clips = listOf(bluRayClip("A", 100.0)))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(1), dup.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), dup.groups.map { it.kind })
        assertEquals(listOf(2), dup.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        val interactive = BluRayDiscContent.project(
            BluRayDiscCatalog(
                titles = listOf(
                    bluRayTitle(2, 0.458777, clips = listOf(bluRayClip("MENU", 0.458777, interactive = true))),
                    bluRayTitle(1, 888.0, isMain = true, clips = listOf(bluRayClip("MOVIE", 888.0, interactive = true, audioLanguage = "eng")))
                )
            ),
            sourceName = "Film"
        )
        assertEquals(listOf(1), interactive.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("Film"), interactive.primaryTitles.map { it.displayName })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), interactive.groups.map { it.kind })
        assertEquals(listOf(2), interactive.groups.flatMap { it.titles }.map { it.playlistId.rawValue })
    }

    @Test
    fun fallbacksOrderAndEmpty() {
        val catalog = BluRayDiscCatalog(
            titles = listOf(bluRayTitle(1, 60.0, clips = listOf(bluRayClip("A", 60.0)))),
            optionalName = "  "
        )
        val image = BluRayDiscContent.project(catalog, sourceName = "  My Film.ISO  ")
        assertEquals(BluRayDiscContent.project(catalog, sourceName = "My Film"), image)
        assertEquals("My Film", image.name)
        val unnamed = BluRayDiscContent.project(catalog, sourceName = "   ")
        assertEquals("Blu-ray disc", unnamed.name)
        assertEquals(listOf("Blu-ray disc"), unnamed.primaryTitles.map { it.displayName })

        val titles = listOf(
            bluRayTitle(12, 60.0, clips = listOf(bluRayClip("B", 60.0))),
            bluRayTitle(4, 60.0, clips = listOf(bluRayClip("A", 60.0))),
            bluRayTitle(9, 2.0, clips = listOf(bluRayClip("C", 2.0, stillMode = 1)))
        )
        val forward = BluRayDiscContent.project(BluRayDiscCatalog(titles = titles), sourceName = "Programs")
        assertEquals(BluRayDiscContent.project(BluRayDiscCatalog(titles = titles.reversed()), sourceName = "Programs"), forward)
        assertTrue(forward.primaryTitles.isEmpty())
        assertEquals(listOf(BluRayContentGroupKind.VIDEOS, BluRayContentGroupKind.STILL_IMAGES), forward.groups.map { it.kind })
        assertEquals(listOf(4, 12, 9), forward.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        try {
            BluRayDiscContent.project(BluRayDiscCatalog(titles = emptyList()), sourceName = "Empty")
            fail("Expected BluRayDiscError for empty catalog")
        } catch (_: BluRayDiscError) {
        }
    }

    @Test
    fun authoredCorpusProjections() {
        val collection = BluRayDiscContent.project(authoredCatalog("HDMV-2d"), sourceName = "HDMV-2d.iso")
        val film = BluRayDiscContent.project(authoredCatalog("FEL_test_for_AVS"), sourceName = "FEL_test_for_AVS.iso")
        assertEquals("HDMV-2d", collection.name)
        assertTrue(collection.primaryTitles.isEmpty())
        assertEquals(
            listOf(BluRayContentGroupKind.VIDEOS, BluRayContentGroupKind.SEQUENCES, BluRayContentGroupKind.STILL_IMAGES),
            collection.groups.map { it.kind }
        )
        assertEquals(listOf(97, 2, 11), collection.groups.map { it.titles.size })
        val all = collection.groups.flatMap { it.titles }
        assertEquals(110, all.size)
        assertTrue(all.any { it.playlistId.rawValue == 99 })
        assertTrue(all.any { it.playlistId.rawValue == 109 })
        assertTrue(all.none { it.displayName.contains("Playlist") })
        assertEquals("FEL_test_for_AVS", film.name)
        assertEquals(listOf(0), film.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("FEL_test_for_AVS"), film.primaryTitles.map { it.displayName })

        val sintel = BluRayDiscContent.project(authoredCatalog("Sintel-Bluray"), sourceName = "Sintel-Bluray")
        assertEquals("Sintel-Bluray", sintel.name)
        assertEquals(listOf(0), sintel.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(listOf("Sintel-Bluray"), sintel.primaryTitles.map { it.displayName })
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), sintel.groups.map { it.kind })
        assertEquals(listOf(1_900), sintel.groups.flatMap { it.titles }.map { it.playlistId.rawValue })

        val editions = BluRayDiscContent.project(authoredCatalog("Sintel-Editions"), sourceName = "Sintel-Editions")
        assertEquals("Sintel – Edition tests", editions.name)
        assertEquals(listOf(1, 0), editions.primaryTitles.map { it.playlistId.rawValue })
        assertEquals(
            listOf("1m 15s · Sintel – Edition tests", "1m 00s · Sintel – Edition tests"),
            editions.primaryTitles.map { it.displayName }
        )
        assertEquals(listOf(BluRayContentGroupKind.ADDITIONAL), editions.groups.map { it.kind })
        assertEquals(listOf(2), editions.groups.flatMap { it.titles }.map { it.playlistId.rawValue })
    }
}

internal class StubBrowsingFileSource(
    override var ownerDataSourceId: String = UUID.randomUUID().toString(),
    private val files: List<MediaFileEntry> = emptyList(),
    private val onConnect: (suspend (RemoteConnectionInfo) -> Unit)? = null,
    private val onListContents: (suspend (String) -> List<MediaFileEntry>)? = null
) : MediaLibraryFileSource {
    override var connectionStatus: SourceConnectionStatus = SourceConnectionStatus.CONNECTED
        private set

    override suspend fun connect(info: RemoteConnectionInfo) {
        try {
            onConnect?.invoke(info)
            connectionStatus = SourceConnectionStatus.CONNECTED
        } catch (err: RemoteConnectionFailureException) {
            connectionStatus = SourceConnectionStatus.failed(err.failure)
            throw err
        }
    }

    override fun disconnect() {
        connectionStatus = SourceConnectionStatus.DISCONNECTED
    }

    override suspend fun listDirectorySinglePass(path: String): DirectoryListingResult {
        val listed = onListContents?.invoke(path) ?: files
        return DirectoryListingResult(files = listed, folders = emptyList())
    }

    override suspend fun listContents(path: String): List<MediaFileEntry> {
        return onListContents?.invoke(path) ?: files
    }

    override suspend fun listFolders(path: String): List<MediaFileEntry> = emptyList()

    override suspend fun listSubtitleFiles(path: String): List<MediaFileEntry> = emptyList()

    override suspend fun resolvePlayableUrl(entry: MediaFileEntry): String = entry.path
}
