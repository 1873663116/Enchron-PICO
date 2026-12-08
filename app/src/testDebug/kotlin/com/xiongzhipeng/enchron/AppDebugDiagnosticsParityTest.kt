package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.debug.ArtworkStoreDebugSnapshot
import com.xiongzhipeng.enchron.debug.ContainerIndexDebugSnapshot
import com.xiongzhipeng.enchron.debug.ContainerIndexEntryDebug
import com.xiongzhipeng.enchron.debug.ContainerIndexRangeDebug
import com.xiongzhipeng.enchron.debug.DebugProbeJournal
import com.xiongzhipeng.enchron.debug.DebugProbeRetention
import com.xiongzhipeng.enchron.debug.DirectoryMediaImportReceipt
import com.xiongzhipeng.enchron.debug.EmbyRuntimeIdentityCleanup
import com.xiongzhipeng.enchron.debug.FileBrowserAlertField
import com.xiongzhipeng.enchron.debug.FileBrowserAlertFieldRequest
import com.xiongzhipeng.enchron.debug.FilesScreenFileImportCoordinator
import com.xiongzhipeng.enchron.debug.FilesScreenFileImportKind
import com.xiongzhipeng.enchron.debug.LibraryEvidenceSnapshot
import com.xiongzhipeng.enchron.debug.MediaByteStreamContainerIndexDebugSnapshot
import com.xiongzhipeng.enchron.debug.PersistentLibraryDeliveryOutcome
import com.xiongzhipeng.enchron.debug.PlaybackSettlementProbeSignature
import com.xiongzhipeng.enchron.debug.PlaybackSwitchByteStreamCounters
import com.xiongzhipeng.enchron.debug.PlaybackSwitchKind
import com.xiongzhipeng.enchron.debug.PlaybackSwitchRendererSample
import com.xiongzhipeng.enchron.debug.PlaybackSwitchStateAnalysis
import com.xiongzhipeng.enchron.debug.PlaybackSwitchStateRing
import com.xiongzhipeng.enchron.debug.PlaybackSwitchTraceContext
import com.xiongzhipeng.enchron.debug.ProductStateResetReceipt
import com.xiongzhipeng.enchron.debug.StagedMediaFolder
import com.xiongzhipeng.enchron.debug.StagedMediaFolderEntry
import com.xiongzhipeng.enchron.debug.SystemImportDeliveryDiagnostics
import com.xiongzhipeng.enchron.debug.SystemImportDeliveryDomain
import com.xiongzhipeng.enchron.debug.SystemImportReturnedIdentityKind
import com.xiongzhipeng.enchron.debug.TestMediaDirectorySource
import com.xiongzhipeng.enchron.debug.ViewingStateDiagnosticEntry
import com.xiongzhipeng.enchron.debug.ViewingStateDiagnosticSnapshot
import com.xiongzhipeng.enchron.debug.ViewingStateDiagnosticStatus
import com.xiongzhipeng.enchron.debug.ViewingStateProtectedEntry
import com.xiongzhipeng.enchron.debug.ViewingStorageDiagnosticSnapshot
import com.xiongzhipeng.enchron.medialibrary.FolderCreation
import com.xiongzhipeng.enchron.medialibrary.LibrarySnapshot
import com.xiongzhipeng.enchron.medialibrary.MediaReference
import com.xiongzhipeng.enchron.medialibrary.addReference
import com.xiongzhipeng.enchron.medialibrary.createFolder
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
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
import java.time.Instant
import java.util.UUID

class AppDebugDiagnosticsParityTest {
    @Test
    fun testWindowSettlementSignatureIgnoresOnlyFastChangingFields() {
        val first = listOf(
            "settled=false",
            "rendererStatus=rendering",
            "synchronizerTime=1.0",
            "lastVideoPTS=1.0",
            "acceptedRendererInputCount=10"
        )
        val later = listOf(
            "settled=false",
            "rendererStatus=rendering",
            "synchronizerTime=2.0",
            "lastVideoPTS=2.0",
            "acceptedRendererInputCount=20"
        )
        val changed = listOf(
            "settled=true",
            "rendererStatus=rendering",
            "synchronizerTime=2.0",
            "lastVideoPTS=2.0",
            "acceptedRendererInputCount=20"
        )
        assertEquals(
            PlaybackSettlementProbeSignature.make(first),
            PlaybackSettlementProbeSignature.make(later)
        )
        assertNotEquals(
            PlaybackSettlementProbeSignature.make(first),
            PlaybackSettlementProbeSignature.make(changed)
        )
    }

    private fun makeJournalConfig(file: File, byteLimit: Int, compactionTarget: Int, retainsLoadedEvidence: Boolean = true): DebugProbeJournal.Configuration {
        var tickMs = 0L
        return DebugProbeJournal.Configuration(
            file = file,
            byteLimit = byteLimit,
            compactionTarget = compactionTarget,
            now = {
                val t = Instant.ofEpochMilli(1_787_094_000_000L + tickMs)
                tickMs += 1L
                t
            },
            retainsLoadedEvidence = retainsLoadedEvidence
        )
    }

    @Test
    fun testDiagnosticPressureAndCompactionPreserveEvidenceAndBounds() {
        val root = Files.createTempDirectory("enchron_probe_journal").toFile()
        try {
            val boundedFile = File(root, "bounded.log")
            val boundedJournal = DebugProbeJournal(makeJournalConfig(boundedFile, 4_096, 2_048))
            boundedJournal.record("reachability evidence session=bounded-session command=first verb=resetState", DebugProbeRetention.EvidenceSession("bounded-session"))
            boundedJournal.record("reachability files delivered action=remote.folder", DebugProbeRetention.Evidence)
            val pad384 = "x".repeat(384)
            for (index in 0 until 1_000) {
                boundedJournal.record("windowSettlement index=$index,payload=$pad384", DebugProbeRetention.Diagnostic)
                assertTrue(boundedFile.length() <= 4_096L)
            }
            val status = boundedJournal.status
            assertTrue(status.fileBytes <= 4_096)
            assertTrue(status.peakFileBytes <= 4_096)
            assertTrue(status.compactionCount > 0)
            assertFalse(status.evidenceOverflowed)

            val replayFile = File(root, "replay.log")
            val firstJournal = DebugProbeJournal(makeJournalConfig(replayFile, 4_096, 2_048))
            val facts = listOf(
                "reachability evidence session=replay-session command=1 verb=resetState",
                "navigation tab delivered tab=files",
                "reachability files delivered action=remote.folder",
                "testcmd selectMenuItem ok",
                "setWindowSize observed=1280x720",
                "worldLoad event=completed anchor=EnchronPlaybackSurfaceAnchor"
            )
            firstJournal.record(facts[0], DebugProbeRetention.EvidenceSession("replay-session"))
            facts.drop(1).take(2).forEach { firstJournal.record(it, DebugProbeRetention.Evidence) }
            val pad256 = "y".repeat(256)
            for (index in 0 until 300) {
                firstJournal.record("windowSettlement beforeReload=$index,payload=$pad256", DebugProbeRetention.Diagnostic)
            }
            val reloaded = DebugProbeJournal(makeJournalConfig(replayFile, 4_096, 2_048))
            facts.drop(3).forEach { reloaded.record(it, DebugProbeRetention.Evidence) }
            val padZ = "z".repeat(256)
            for (index in 0 until 300) {
                reloaded.record("windowSettlement afterReload=$index,payload=$padZ", DebugProbeRetention.Diagnostic)
            }
            val durable = replayFile.readLines().filter { it.contains("probeRetention=evidence") }
            assertEquals(facts.size, durable.size)
            for ((line, fact) in durable.zip(facts)) {
                assertTrue("Missing durable fact: $fact", line.contains(fact))
                Instant.parse(line.split(" ")[0])
            }
            val seqs = durable.map { line ->
                line.split(" ").first { it.startsWith("probeSequence=") }.removePrefix("probeSequence=").toLong()
            }
            assertEquals(seqs.sorted(), seqs)
            assertEquals(seqs.size, seqs.toSet().size)
            assertTrue(replayFile.length() <= 4_096L)
            assertFalse(reloaded.status.evidenceOverflowed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun testSessionReplacementManualLaunchDemotionOverflowAndEvidencePressure() {
        val root = Files.createTempDirectory("enchron_probe_session").toFile()
        try {
            val replaceFile = File(root, "replace.log")
            val replaceJournal = DebugProbeJournal(makeJournalConfig(replaceFile, 4_096, 2_048))
            replaceJournal.record("reachability evidence session=old command=1 verb=resetState", DebugProbeRetention.EvidenceSession("old"))
            replaceJournal.record("reachability files delivered action=library.folder", DebugProbeRetention.Evidence)
            replaceJournal.record("reachability evidence session=new command=2 verb=resetState", DebugProbeRetention.EvidenceSession("new"))
            val replacedText = replaceFile.readText()
            assertFalse(replacedText.contains("session=old"))
            assertFalse(replacedText.contains("action=library.folder"))
            assertTrue(replacedText.contains("session=new"))

            val manualFile = File(root, "manual.log")
            val harness = DebugProbeJournal(makeJournalConfig(manualFile, 4_096, 2_048))
            harness.record("reachability evidence session=stale command=1 verb=resetState", DebugProbeRetention.EvidenceSession("stale"))
            for (index in 0 until 40) {
                harness.record("reachability fileScroll index=$index" + "s".repeat(64), DebugProbeRetention.Evidence)
            }
            assertTrue(manualFile.length() > 2_048L)
            val manualJournal = DebugProbeJournal(makeJournalConfig(manualFile, 4_096, 2_048, retainsLoadedEvidence = false))
            manualJournal.record("playbackWindowHandover pushed incoming=playback outgoing=main", DebugProbeRetention.Evidence)
            for (index in 0 until 200) {
                manualJournal.record("windowSettlement manual=$index" + "m".repeat(128), DebugProbeRetention.Diagnostic)
            }
            val manualText = manualFile.readText()
            assertTrue(manualText.contains("playbackWindowHandover pushed incoming=playback") && manualText.contains("windowSettlement manual=199"))
            assertFalse(manualText.contains("session=stale"))
            assertTrue(manualFile.length() <= 4_096L)
            assertFalse(manualJournal.status.evidenceOverflowed)
            val manualDurable = manualFile.readLines().filter { it.contains("probeRetention=evidence") }
            assertEquals(1, manualDurable.size)
            assertTrue(manualDurable[0].contains("probeSession=none"))

            val overflowFile = File(root, "overflow.log")
            val overflowJournal = DebugProbeJournal(makeJournalConfig(overflowFile, 512, 256))
            overflowJournal.record("reachability evidence session=overflow command=1 verb=resetState", DebugProbeRetention.EvidenceSession("overflow"))
            val huge = "e".repeat(2_048)
            overflowJournal.record(huge, DebugProbeRetention.Evidence)
            assertTrue(overflowJournal.status.evidenceOverflowed)
            assertTrue(overflowFile.length() <= 512L)
            assertFalse(overflowFile.readText().contains(huge))
            assertTrue(overflowFile.readText().contains("verb=resetState"))

            val pressureFile = File(root, "pressure.log")
            val pressureJournal = DebugProbeJournal(makeJournalConfig(pressureFile, 8_192, 4_096))
            for (index in 0 until 12) {
                pressureJournal.record("evidence $index " + "v".repeat(120), DebugProbeRetention.Evidence)
            }
            for (index in 0 until 40) {
                pressureJournal.record("diagnostic $index " + "d".repeat(120), DebugProbeRetention.Diagnostic)
            }
            assertFalse(pressureJournal.status.evidenceOverflowed)
            assertTrue(pressureJournal.status.compactionCount > 0)
            assertTrue(pressureFile.length() <= 8_192L)
            val pressureText = pressureFile.readText()
            assertTrue(pressureText.contains("diagnostic 39 ") && pressureText.contains("evidence 11 "))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun switchContext(settled: PlaybackPresentation = PlaybackPresentation.WINDOW) =
        PlaybackSwitchTraceContext(logicalSessionId = "logical-session", settledPresentation = settled)

    private fun switchSample(
        time: Long,
        tech: String = "technical-old",
        renderer: Long = 100L,
        graph: Long = 9L,
        displayed: Long = 0L,
        rate: Float = 1f
    ) = PlaybackSwitchRendererSample(
        monotonicNanoseconds = time,
        technicalSessionId = tech,
        rendererIdentity = renderer,
        graphRevision = graph,
        acceptedInputCount = time,
        displayedFrameObservationCount = displayed,
        actualTimebaseRate = rate,
        effectiveTimebaseRate = rate
    )

    @Test
    fun testRingCapacityOverwriteAndGenerationFencing() {
        val ring = PlaybackSwitchStateRing(capacity = 3)
        val firstGen = ring.arm(switchContext())
        for (ts in listOf(10L, 20L, 30L)) {
            ring.record(switchSample(ts))
        }
        assertEquals(listOf(10L, 20L, 30L), ring.snapshot().records.map { it.monotonicNanoseconds })
        assertEquals(0L, ring.snapshot().overwrittenRecordCount)

        ring.record(switchSample(40L))
        assertEquals(listOf(20L, 30L, 40L), ring.snapshot().records.map { it.monotonicNanoseconds })
        assertEquals(1L, ring.snapshot().overwrittenRecordCount)

        assertFalse(ring.disarm(firstGen + 1L))
        ring.record(switchSample(50L))
        assertTrue(ring.disarm(firstGen))
        ring.record(switchSample(60L))
        assertEquals(listOf(30L, 40L, 50L), ring.snapshot().records.map { it.monotonicNanoseconds })

        val secondGen = ring.arm(switchContext(settled = PlaybackPresentation.PORTAL))
        assertTrue(secondGen > firstGen)
        assertTrue(ring.snapshot().records.isEmpty() && ring.snapshot().isArmed)
    }

    @Test
    fun testDerivedSwitchMetricsAndCensoring() {
        val ring = PlaybackSwitchStateRing(capacity = 16)
        val gen = ring.arm(
            switchContext(),
            byteStreamCounters = PlaybackSwitchByteStreamCounters(scope = 7L, acceptedConnectionCount = 3L, requestCount = 8L)
        )
        ring.record(switchSample(0L, displayed = 10L))
        ring.beginSwitch(PlaybackSwitchKind.PRESENTATION, PlaybackPresentation.PORTAL, 10L)
        ring.record(switchSample(20L, displayed = 11L))
        ring.record(switchSample(30L, tech = "technical-new", renderer = 200L, graph = 1L, displayed = 0L, rate = 0f))
        ring.updateByteStreamCounters(PlaybackSwitchByteStreamCounters(scope = 7L, acceptedConnectionCount = 4L, requestCount = 10L))
        ring.record(switchSample(50L, tech = "technical-new", renderer = 200L, graph = 1L, displayed = 1L))
        ring.disarm(gen)

        val metrics = PlaybackSwitchStateAnalysis.derive(ring.snapshot()).switches.first()
        assertEquals(40L, metrics.switchDurationNanoseconds)
        assertEquals(30L, metrics.longestDisplayProgressStallNanoseconds)
        assertTrue(metrics.timebaseRateReachedZero)
        assertEquals(20L, metrics.timebaseRateZeroDurationNanoseconds)
        assertEquals(1, metrics.graphChangeCount)
        assertEquals(1L, metrics.byteStreamAcceptedConnectionDelta)
        assertEquals(2L, metrics.byteStreamRequestDelta)

        val leftRing = PlaybackSwitchStateRing(capacity = 4)
        leftRing.arm(switchContext())
        leftRing.record(switchSample(0L))
        leftRing.beginSwitch(PlaybackSwitchKind.PRESENTATION, PlaybackPresentation.PORTAL, 10L)
        leftRing.record(switchSample(20L))
        leftRing.record(switchSample(30L, tech = "technical-new", renderer = 200L, graph = 1L, displayed = 1L))
        leftRing.record(switchSample(40L, tech = "technical-new", renderer = 200L, graph = 1L, displayed = 2L))
        val left = PlaybackSwitchStateAnalysis.derive(leftRing.snapshot()).switches.first()
        assertTrue(left.isLeftCensored && !left.isRightCensored)

        val rightRing = PlaybackSwitchStateRing(capacity = 4)
        rightRing.arm(switchContext())
        rightRing.record(switchSample(0L))
        rightRing.beginSwitch(PlaybackSwitchKind.PRESENTATION, PlaybackPresentation.PORTAL, 10L)
        rightRing.record(switchSample(20L))
        val right = PlaybackSwitchStateAnalysis.derive(rightRing.snapshot()).switches.first()
        assertTrue(!right.isLeftCensored && right.isRightCensored)
    }

    private fun sha(ch: String): String = "sha256:" + ch.repeat(64)

    @Test
    fun testSnapshotEncodesOneClosedViewingAndStorageState() {
        val resumable = ViewingStateDiagnosticEntry(sha("b"), sha("2"), ViewingStateDiagnosticStatus.RESUMABLE, 120.0, 3_600.0, false)
        val completed = ViewingStateDiagnosticEntry(sha("a"), sha("1"), ViewingStateDiagnosticStatus.COMPLETED, 961.0, 961.0, true)
        val viewing = ViewingStateDiagnosticSnapshot.create(
            storeIdentity = "user-defaults:test",
            persistedRecordCount = 2,
            persistedBytes = 512,
            invalidRecordCount = 0,
            entries = listOf(resumable, completed),
            protectedEntries = listOf(
                ViewingStateProtectedEntry(resumable.mediaIdentity, resumable.contentRevision, "standard", "window", null)
            )
        )
        val container = ContainerIndexDebugSnapshot.create(
            cacheIdentity = sha("c"),
            digest = sha("d"),
            entries = listOf(
                ContainerIndexEntryDebug(
                    contentRevision = resumable.contentRevision,
                    digest = sha("e"),
                    bytes = 1_028L,
                    contentLength = 10_000L,
                    ranges = listOf(ContainerIndexRangeDebug(0L, 1_024L, 1_024L)),
                    invalidFileCount = 0
                )
            )
        )
        val artwork = ArtworkStoreDebugSnapshot.create(sha("f"), sha("0"), emptyList(), 0)
        val open = MediaByteStreamContainerIndexDebugSnapshot(
            scope = "media-byte-stream:open-2",
            contentRevision = resumable.contentRevision,
            containerIndexFinished = true,
            cacheHitRanges = listOf(ContainerIndexRangeDebug(1_024L, 2_048L, 1_024L)),
            sourceReadRanges = listOf(ContainerIndexRangeDebug(8_192L, 9_216L, 1_024L)),
            recordedRanges = emptyList()
        )
        val folder = ViewingStorageDiagnosticSnapshot.ProtectedState.Folder("folder-b", null, "Folder")
        val reference = ViewingStorageDiagnosticSnapshot.ProtectedState.Reference("reference-a", folder.id, "fixture.mp4", 20_000L)
        val protectedState = ViewingStorageDiagnosticSnapshot.ProtectedState.create(
            folders = listOf(folder),
            references = listOf(reference),
            playbackPreferences = ViewingStorageDiagnosticSnapshot.ProtectedState.PlaybackPreferences("always-resume", "stop", 1.0, 8)
        )
        val activePlayback = ViewingStorageDiagnosticSnapshot.ActivePlayback(
            sessionId = "session-1",
            mediaIdentity = resumable.mediaIdentity,
            contentRevision = resumable.contentRevision,
            viewingStateAuthority = "enchron-persistence",
            lifecycle = "playing",
            positionSeconds = 121.0,
            durationSeconds = 3_600.0,
            actualPlaybackSeconds = 16.0,
            endedNaturally = false
        )
        val snapshot = ViewingStorageDiagnosticSnapshot(
            viewingState = viewing,
            containerIndex = container,
            containerIndexOpen = open,
            artwork = artwork,
            protectedState = protectedState,
            activePlayback = activePlayback
        )

        assertEquals(ViewingStorageDiagnosticSnapshot.SCHEMA_VALUE, snapshot.schema)
        assertEquals(listOf(2, 1, 1), listOf(snapshot.viewingState.viewingRecordCount, snapshot.viewingState.resumableCount, snapshot.viewingState.completedCount))
        assertEquals(listOf(completed.mediaIdentity, resumable.mediaIdentity), snapshot.viewingState.entries.map { it.mediaIdentity })
        assertEquals(1_028L, snapshot.containerIndex.totalBytes)
        assertEquals(1, snapshot.containerIndex.entryCount)
        assertEquals(1_024L, snapshot.containerIndex.entries[0].ranges[0].upperBoundExclusive)
        assertEquals(open, snapshot.containerIndexOpen)
        assertEquals(listOf(reference), snapshot.protectedState.references)
        assertEquals(0, snapshot.artwork.entryCount)
        assertEquals(121.0, snapshot.activePlayback?.positionSeconds ?: 0.0, 0.0001)

        val obj = Json.parseToJsonElement(snapshot.encodeJson()).jsonObject
        assertEquals(ViewingStorageDiagnosticSnapshot.SCHEMA_VALUE, obj["schema"]!!.jsonPrimitive.content)
        val viewingObj = obj["viewingState"]!!.jsonObject
        assertEquals(ViewingStateDiagnosticSnapshot.SCHEMA_VALUE, viewingObj["schema"]!!.jsonPrimitive.content)
        assertEquals("user-defaults:test", viewingObj["storeIdentity"]!!.jsonPrimitive.content)
        val containerObj = obj["containerIndex"]!!.jsonObject
        assertEquals(ContainerIndexDebugSnapshot.SCHEMA_VALUE, containerObj["schema"]!!.jsonPrimitive.content)
        assertEquals(container.cacheIdentity, containerObj["cacheIdentity"]!!.jsonPrimitive.content)
        val openObj = obj["containerIndexOpen"]!!.jsonObject
        assertEquals(MediaByteStreamContainerIndexDebugSnapshot.SCHEMA_VALUE, openObj["schema"]!!.jsonPrimitive.content)
        assertEquals(open.scope, openObj["scope"]!!.jsonPrimitive.content)
        assertEquals(resumable.contentRevision, openObj["contentRevision"]!!.jsonPrimitive.content)
        assertTrue(openObj["containerIndexFinished"]!!.jsonPrimitive.boolean)
        val artworkObj = obj["artwork"]!!.jsonObject
        assertEquals(ArtworkStoreDebugSnapshot.SCHEMA_VALUE, artworkObj["schema"]!!.jsonPrimitive.content)
        assertEquals(artwork.storeIdentity, artworkObj["storeIdentity"]!!.jsonPrimitive.content)
        val protectedObj = obj["protectedState"]!!.jsonObject
        assertEquals(ViewingStorageDiagnosticSnapshot.ProtectedState.SCHEMA_VALUE, protectedObj["schema"]!!.jsonPrimitive.content)
        assertEquals(protectedState.digest, protectedObj["digest"]!!.jsonPrimitive.content)
        val activeObj = obj["activePlayback"]!!.jsonObject
        assertEquals(resumable.mediaIdentity, activeObj["mediaIdentity"]!!.jsonPrimitive.content)
        assertEquals(resumable.contentRevision, activeObj["contentRevision"]!!.jsonPrimitive.content)
    }

    @Test
    fun testProtectedStateDigestIsOrderIndependentAndValueSensitive() {
        val prefs = ViewingStorageDiagnosticSnapshot.ProtectedState.PlaybackPreferences("ask-every-time", "play-next", 1.5, 15)
        val folders = listOf(
            ViewingStorageDiagnosticSnapshot.ProtectedState.Folder("b", null, "B"),
            ViewingStorageDiagnosticSnapshot.ProtectedState.Folder("a", null, "A")
        )
        val refs = listOf(
            ViewingStorageDiagnosticSnapshot.ProtectedState.Reference("2", "b", "two.mp4", 2L),
            ViewingStorageDiagnosticSnapshot.ProtectedState.Reference("1", "a", "one.mp4", 1L)
        )
        val first = ViewingStorageDiagnosticSnapshot.ProtectedState.create(folders, refs, prefs)
        val reordered = ViewingStorageDiagnosticSnapshot.ProtectedState.create(folders.reversed(), refs.reversed(), prefs)
        val changed = ViewingStorageDiagnosticSnapshot.ProtectedState.create(
            folders,
            refs,
            prefs.copy(defaultSpeed = 2.0)
        )
        assertEquals(first, reordered)
        assertNotEquals(first.digest, changed.digest)
    }

    @Test
    fun testStagedFolderAndProductStateResetReceipt() {
        val inbox = Files.createTempDirectory("enchron_staged").toFile()
        try {
            val root = File(inbox, "Disc")
            val bdmv = File(root, "BDMV").apply { mkdirs() }
            File(bdmv, "index.bdmv").writeBytes(byteArrayOf(1, 2, 3))
            assertEquals(root.path, StagedMediaFolder(inbox, "Disc", StagedMediaFolderEntry.ROOT).directoryFile.path)
            assertEquals(bdmv.path, StagedMediaFolder(inbox, "Disc", StagedMediaFolderEntry.BDMV).directoryFile.path)
            assertArrayEquals(byteArrayOf(1, 2, 3), File(bdmv, "index.bdmv").readBytes())

            Files.createSymbolicLink(File(inbox, "Link").toPath(), root.toPath())
            for (bad in listOf("", ".", "..", "../Disc", "Disc/BDMV", "Link", "Missing")) {
                var threw = false
                try {
                    StagedMediaFolder(inbox, bad, StagedMediaFolderEntry.ROOT)
                } catch (_: Exception) {
                    threw = true
                }
                assertTrue("Expected error for $bad", threw)
            }

            val keys = listOf("enchron.playback.progress", "server-certificate-fingerprint.example", "unrelated.preference")
            assertEquals(
                listOf("enchron.playback.progress", "server-certificate-fingerprint.example"),
                ProductStateResetReceipt.managedDefaultKeys(keys)
            )
            val receipt = ProductStateResetReceipt.create(
                removedReferenceCount = 2,
                removedFolderCount = 1,
                removedManagedDefaultKeys = listOf("z", "a"),
                remainingReferenceCount = 0,
                remainingFolderCount = 2,
                remainingManagedDefaultKeys = listOf("y", "b"),
                createdFolderNames = listOf("Second", "First")
            )
            assertEquals(ProductStateResetReceipt.SCHEMA_VALUE, receipt.schema)
            assertEquals(listOf("a", "z"), receipt.removedManagedDefaultKeys)
            assertEquals(listOf("b", "y"), receipt.remainingManagedDefaultKeys)
            assertEquals(listOf("First", "Second"), receipt.createdFolderNames)
        } finally {
            inbox.deleteRecursively()
        }
    }

    @Test
    fun testSnapshotsAndDirectoryMediaImportReceipts() {
        val root = Files.createTempDirectory("enchron_evidence").toFile()
        try {
            val inbox = File(root, "TestMediaInbox").apply { mkdirs() }
            val source = File(root, "source.mp4")
            val sourceBytes = "source-bytes".toByteArray(Charsets.UTF_8)
            source.writeBytes(sourceBytes)
            val stagedBytes = "staged-bytes".toByteArray(Charsets.UTF_8)
            File(inbox, "fixture.mp4").writeBytes(stagedBytes)

            val created = LibrarySnapshot().createFolder("Destination") as FolderCreation.Created
            val refId = UUID.randomUUID().toString()
            val lib = created.snapshot.addReference(
                MediaReference(
                    id = refId,
                    name = source.name,
                    path = source.path,
                    sizeBytes = sourceBytes.size.toLong()
                ),
                created.folder.id
            )!!
            val snapshot = LibraryEvidenceSnapshot.capture(lib, inbox)
            assertEquals(
                listOf(LibraryEvidenceSnapshot.Folder(created.folder.id.lowercase(), null, "Destination")),
                snapshot.folders
            )
            val ref = snapshot.references.first()
            assertEquals(refId.lowercase(), ref.id)
            assertEquals(created.folder.id.lowercase(), ref.folderId)
            assertEquals("file", ref.locatorKind)
            assertEquals(source.path, ref.sourcePath)
            assertEquals(true, ref.sourceExists)
            assertEquals(LibraryEvidenceSnapshot.sha256(sourceBytes), ref.sourceDigest)
            assertEquals(
                listOf(LibraryEvidenceSnapshot.StagedFile("fixture.mp4", stagedBytes.size.toLong(), LibraryEvidenceSnapshot.sha256(stagedBytes))),
                snapshot.stagedFiles
            )

            val remoteRefId = UUID.randomUUID().toString()
            val remoteLib = LibrarySnapshot().addReference(
                MediaReference(
                    id = remoteRefId,
                    name = "remote.mkv",
                    sourceId = UUID.randomUUID().toString(),
                    path = "/library/remote.mkv"
                ),
                null
            )!!
            val remoteRef = LibraryEvidenceSnapshot.capture(remoteLib, root).references.first()
            assertEquals(remoteRefId.lowercase(), remoteRef.id)
            assertEquals("sourceItem", remoteRef.locatorKind)
            assertEquals("/library/remote.mkv", remoteRef.sourcePath)
            assertNull(remoteRef.sourceExists)
            assertNull(remoteRef.sourceDigest)
            assertTrue(remoteRef.sourceIdentity.startsWith("sha256:") && remoteRef.sourceIdentity.length == 71)

            val members = listOf("Aggregate.mkv", "Aggregate.zh-CN.srt", "Aggregate.styled.ass")
            members.forEachIndexed { idx, name ->
                File(inbox, name).writeBytes(ByteArray(idx + 1) { (idx + 1).toByte() })
            }
            val dirSource = TestMediaDirectorySource("Aggregate Source", "Aggregate.mkv", members)
            val dir = dirSource.materialize(inbox)
            assertEquals(members.sorted(), dir.list()!!.sorted())
            assertTrue(members.all { File(inbox, it).exists() })
            val dirRefId = UUID.randomUUID().toString()
            val receipt = DirectoryMediaImportReceipt.create(dirSource, dirRefId, dir, "Aggregate.mkv")
            assertEquals(DirectoryMediaImportReceipt.SCHEMA_VALUE, receipt.schema)
            assertEquals(dirRefId.lowercase(), receipt.referenceId)
            assertEquals(dir.canonicalPath, receipt.bookmarkRootPath)
            assertTrue(receipt.bookmarkRootIsDirectory)
            assertEquals("Aggregate.mkv", receipt.mediaRelativePath)
            assertEquals(File(dir, "Aggregate.mkv").canonicalPath, receipt.mediaSourcePath)
            assertEquals(members.sorted(), receipt.memberFileNames)
        } finally {
            root.deleteRecursively()
        }
    }

    private class OpFailure(val code: String) : RuntimeException(code)

    @Test
    fun testCleanupOnSuccessFailureMissingFileAndRemovalError() = runBlocking {
        val dir = Files.createTempDirectory("enchron_emby_cleanup").toFile()
        try {
            val okFile = File(dir, "ok-identity.json").apply { writeBytes(byteArrayOf(0x65, 0x6D, 0x62, 0x79)) }
            val receipt = EmbyRuntimeIdentityCleanup(okFile).perform { "prepared" }
            assertEquals("prepared", receipt)
            assertFalse(okFile.exists())

            for (code in listOf("invalidArguments", "downstreamPreparation")) {
                val failFile = File(dir, "$code.json").apply { writeBytes(byteArrayOf(1, 2)) }
                try {
                    EmbyRuntimeIdentityCleanup(failFile).perform<String> { throw OpFailure(code) }
                    fail("Expected $code")
                } catch (err: OpFailure) {
                    assertEquals(code, err.code)
                }
                assertFalse(failFile.exists())
            }

            val missing = File(dir, "missing-${UUID.randomUUID()}.json")
            try {
                EmbyRuntimeIdentityCleanup(missing).perform<String> { throw OpFailure("missingIdentity") }
                fail("Expected missingIdentity")
            } catch (err: OpFailure) {
                assertEquals("missingIdentity", err.code)
            }

            val protectedFile = File(dir, "protected.json")
            var removedTarget: File? = null
            val failingCleanup = EmbyRuntimeIdentityCleanup(protectedFile) { target ->
                removedTarget = target
                throw IOException("permission denied")
            }
            try {
                failingCleanup.perform { "prepared" }
                fail("Expected cleanup failure")
            } catch (err: EmbyRuntimeIdentityCleanup.CleanupException) {
                assertEquals("The staged Emby runtime identity could not be removed.", err.message)
            }
            assertEquals(protectedFile, removedTarget)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testAlertFieldRequestHandlesOnceRejectsMismatchesAndTracksAcceptance() {
        var value = "Original"
        var writes = 0
        val setter: (String) -> Unit = {
            value = it
            writes += 1
        }
        val req = FileBrowserAlertFieldRequest(FileBrowserAlertField.NEW_FOLDER_NAME, "Round 13")
        req.handle(FileBrowserAlertField.NEW_FOLDER_NAME, isPresented = true, setter = setter)
        req.handle(FileBrowserAlertField.NEW_FOLDER_NAME, isPresented = true, setter = setter)
        assertEquals("Round 13", value)
        assertEquals(1, writes)
        assertTrue(req.wasHandled)

        value = "Original"
        val mismatch = FileBrowserAlertFieldRequest(FileBrowserAlertField.RENAME_FOLDER_NAME, "Round 13")
        mismatch.handle(FileBrowserAlertField.NEW_FOLDER_NAME, isPresented = true, setter = setter)
        mismatch.handle(FileBrowserAlertField.RENAME_FOLDER_NAME, isPresented = false, setter = setter)
        assertEquals("Original", value)
        assertFalse(mismatch.wasHandled)

        var attempts = 0
        mismatch.handle { _, _ -> attempts += 1; false }
        mismatch.handle { f, v -> attempts += 1; f == FileBrowserAlertField.RENAME_FOLDER_NAME && v == "Round 13" }
        mismatch.handle { _, _ -> attempts += 1; true }
        assertEquals(2, attempts)
        assertTrue(mismatch.wasHandled)
    }

    @Test
    fun testFileImporterCoordinatorDeliveryAndDiagnostics() {
        SystemImportDeliveryDiagnostics.reset()
        val coordinator = FilesScreenFileImportCoordinator()
        val root = Files.createTempDirectory("enchron_files_provider").toFile()
        try {
            val sample = File(root, "selected.mkv")
            val deliveries = mutableListOf<List<File>>()
            coordinator.present(FilesScreenFileImportKind.FOLDER) { result ->
                result.onSuccess { deliveries.add(it) }
            }
            assertEquals(FilesScreenFileImportKind.FOLDER, coordinator.kind)
            assertTrue(coordinator.isPresented)
            coordinator.deliver(Result.success(listOf(sample)))
            coordinator.deliver(Result.success(emptyList()))
            assertFalse(coordinator.isPresented)
            assertEquals(listOf(listOf(sample)), deliveries)

            val selectedFile = File(root, "Provider Clip.mov")
            val bytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
            selectedFile.writeBytes(bytes)
            coordinator.present(FilesScreenFileImportKind.MEDIA_FILES) {}
            coordinator.deliver(Result.success(listOf(selectedFile)))
            val refId = UUID.randomUUID().toString()
            SystemImportDeliveryDiagnostics.recordPersistentLibraryDelivery(
                deliveredFiles = listOf(selectedFile),
                newReferences = listOf(MediaReference(id = refId, name = selectedFile.name, path = selectedFile.path, sizeBytes = bytes.size.toLong())),
                errorDescription = null
            )
            val snapshot = SystemImportDeliveryDiagnostics.latestSnapshot
            assertNotNull(snapshot)
            assertEquals(SystemImportDeliveryDomain.FILES_PROVIDER_SECURITY_SCOPE, snapshot!!.deliveryDomain)
            assertEquals(SystemImportReturnedIdentityKind.FILES_PROVIDER_URL, snapshot.items.first().returnedIdentityKind)
            assertEquals(selectedFile.canonicalPath, snapshot.items.first().returnedIdentity)
            assertEquals("Provider Clip.mov", snapshot.items.first().deliveredName)
            assertEquals(bytes.size.toLong(), snapshot.items.first().byteCount)
            assertEquals(
                "sha256:fa22dfe1da9013b3c1145040acae9089e0c08bc1c1a0719614f4b73add6f6ef5",
                snapshot.items.first().sha256
            )
            assertEquals(PersistentLibraryDeliveryOutcome.PERSISTED, snapshot.persistentLibraryDelivery.outcome)
            assertEquals(listOf(refId.lowercase()), snapshot.persistentLibraryDelivery.references.map { it.id })
            val jsonObj = Json.parseToJsonElement(snapshot.encodeJson()).jsonObject
            assertEquals("enchron.regression.system-import-delivery@1", jsonObj["schema"]!!.jsonPrimitive.content)
            assertNotNull(jsonObj["persistentLibraryDelivery"])

            val folder = File(root, "enchron-folder-import").apply { mkdirs() }
            coordinator.present(FilesScreenFileImportKind.FOLDER) {}
            coordinator.deliver(Result.success(listOf(folder)))
            val before = SystemImportDeliveryDiagnostics.latestSnapshot
            SystemImportDeliveryDiagnostics.recordPersistentLibraryDelivery(
                deliveredFiles = listOf(folder),
                newReferences = listOf(MediaReference(id = UUID.randomUUID().toString(), name = folder.name, path = folder.path, sizeBytes = 1L)),
                errorDescription = null
            )
            assertEquals(before, SystemImportDeliveryDiagnostics.latestSnapshot)
        } finally {
            root.deleteRecursively()
        }
    }
}
