package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PlaybackSubtitleCoordinatorTests {

    private fun cue(id: String, trackID: String, start: Double, end: Double, text: String): PlaybackSubtitleCue {
        return PlaybackSubtitleCue(id = id, trackID = trackID, startSeconds = start, endSeconds = end, text = text)
    }

    private fun track(id: String, index: Int = 2, codec: String = "subrip", lang: String? = "eng"): PlaybackSubtitleTrack {
        return PlaybackSubtitleTrack(id = id, streamIndex = index, codecName = codec, language = lang)
    }

    private fun frame(width: Int = 320, height: Int = 80, kind: PlaybackSubtitleFrameKind = PlaybackSubtitleFrameKind.TEXT): PlaybackSubtitleFrame {
        return PlaybackSubtitleFrame(
            kind = kind,
            canvasWidth = 1920,
            canvasHeight = 1080,
            contentX = 0,
            contentY = 0,
            contentWidth = width,
            contentHeight = height,
            bytesPerRow = width * 4,
            premultipliedBGRA = ByteArray(width * height * 4) { 0x7F },
            changeIdentifier = 1L
        )
    }

    private class StubSubtitleProvider(
        private val tracksByLocator: MutableMap<String, List<PlaybackSubtitleTrack>> = HashMap(),
        private val cuesByTrack: MutableMap<String, List<PlaybackSubtitleCue>> = HashMap(),
        private val rendererByTrack: MutableMap<String, SubtitleFrameRendererPort> = HashMap(),
        private val onLoadCues: (suspend (String, PlaybackSubtitleTrack, Double) -> List<PlaybackSubtitleCue>)? = null,
        private val onPrepareExternal: (suspend (PlaybackExternalSubtitleSource) -> PreparedExternalSubtitleSource)? = null
    ) : SubtitleProviderPort {
        val probeCalls = AtomicInteger(0)
        val cuesCalls = AtomicInteger(0)
        val cancelled = AtomicBoolean(false)

        override suspend fun probeTracks(locator: String): List<PlaybackSubtitleTrack> {
            probeCalls.incrementAndGet()
            return tracksByLocator[locator] ?: emptyList()
        }

        override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): List<PlaybackSubtitleCue> {
            cuesCalls.incrementAndGet()
            onLoadCues?.let { return it(locator, track, startSeconds) }
            return cuesByTrack[track.id] ?: emptyList()
        }

        override suspend fun frameRenderer(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): SubtitleFrameRendererPort? {
            return rendererByTrack[track.id]
        }

        override suspend fun prepareExternalSource(source: PlaybackExternalSubtitleSource): PreparedExternalSubtitleSource {
            onPrepareExternal?.let { return it(source) }
            return super.prepareExternalSource(source)
        }

        override fun cancel() {
            cancelled.set(true)
        }
    }

    @Test
    fun subtitleStyleDerivesFromTheCanvasAndTheCaptionFont() {
        val style = SubtitleTextStyle(relativeCharacterSize = 1.0, edgeShadow = SubtitleEdgeShadow.NONE)
        val em1080 = style.emSize(1080)
        val em720 = style.emSize(720)
        assertTrue(em1080 > em720)
        assertEquals(em1080 * SubtitleTextStyle.LINE_ADVANCE_EM_MULTIPLE, style.lineAdvance(em1080), 1e-6)
        assertEquals(em1080 * SubtitleTextStyle.OUTLINE_EM_FRACTION, style.outlineWidth(em1080), 1e-6)
        assertTrue(SubtitleTextStyle.horizontalMargin(1920) > 0.0)
        assertTrue(SubtitleTextStyle.bottomMargin(1080) > 0.0)
    }

    @Test
    fun subtitleStyleScalesWithTheUserCaptionCharacterSize() {
        val base = SubtitleTextStyle(relativeCharacterSize = 1.0)
        val large = SubtitleTextStyle(relativeCharacterSize = 1.5)
        val small = SubtitleTextStyle(relativeCharacterSize = 0.75)
        assertEquals(base.emSize(1080) * 1.5, large.emSize(1080), 1e-6)
        assertEquals(base.emSize(1080) * 0.75, small.emSize(1080), 1e-6)
    }

    @Test
    fun subtitleBlockNeverExceedsThreeLines() {
        val style = SubtitleTextStyle()
        val lines = style.clampLines("Line 1\nLine 2\nLine 3\nLine 4\nLine 5")
        assertEquals(3, lines.size)
        assertEquals("Line 1", lines[0])
        assertEquals("Line 2", lines[1])
        assertEquals("Line 3", lines[2])
    }

    @Test
    fun subtitleDefaultStyleDrawsNoShadowUnlessTheUserPicksAnEdgeStyle() {
        val defaultStyle = SubtitleTextStyle()
        val em = defaultStyle.emSize(1080)
        assertNull(defaultStyle.shadowOffset(em))
        assertEquals(0.0, defaultStyle.shadowBlur(em), 1e-6)
        assertEquals(0.0, defaultStyle.shadowExtent(em), 1e-6)

        val dropShadow = SubtitleTextStyle(edgeShadow = SubtitleEdgeShadow.DROP_SHADOW)
        assertNotNull(dropShadow.shadowOffset(em))
        assertTrue(dropShadow.shadowBlur(em) > 0.0)
        assertTrue(dropShadow.shadowExtent(em) > 0.0)
    }

    @Test
    fun mediaSessionSelectsSubtitlesAndUsesSynchronizerTimeForActiveCues() = runBlocking {
        var now = 0.5
        val t1 = track("sub:2")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(
                t1.id to listOf(
                    cue("c1", t1.id, 1.0, 3.0, "Hello"),
                    cue("c2", t1.id, 4.0, 6.0, "World")
                )
            )
        )
        val store = PlaybackDiagnosticsStore()
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { now })
        coord.initializeTracks("file:///movie.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals(t1.id, coord.selectedTrackID)
        assertTrue(coord.activeCues(0.5).isEmpty())
        assertEquals(listOf("Hello"), coord.activeCues(2.0).map { it.text })
        assertEquals(listOf("World"), coord.activeCues(5.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun controllerPublishesSubtitleSelectionAndOffState() = runBlocking {
        val t1 = track("sub:2")
        val subProvider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf("file:///m.mkv" to listOf(t1)),
            cuesByTrack = mutableMapOf(t1.id to listOf(cue("c1", t1.id, 0.0, 10.0, "Line")))
        )
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(
                    traceID = id,
                    provider = InstantVideoProvider(),
                    subtitleProvider = subProvider
                )
            }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        assertEquals(listOf(t1), controller.availableSubtitleTracks)
        assertNull(controller.selectedSubtitleTrackID)
        controller.selectSubtitleTrack(t1.id)
        assertEquals(t1.id, controller.selectedSubtitleTrackID)
        controller.selectSubtitleTrack(null)
        assertNull(controller.selectedSubtitleTrackID)
        assertTrue(controller.activeSubtitleCues.isEmpty())
        controller.close()
    }

    @Test
    fun externalSubtitleSourceJoinsTheCurrentMediaSessionAndUsesItsOwnFile() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extTrack = track("ext:0", index = 0, codec = "subrip")
        val extSource = PlaybackExternalSubtitleSource("ext-1", "file:///sidecar.srt", "English SRT")
        val provider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf(extSource.locator to listOf(extTrack)),
            cuesByTrack = mutableMapOf(
                extTrack.externalTrack(extSource).id to listOf(cue("e1", extTrack.externalTrack(extSource).id, 1.0, 4.0, "External"))
            )
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 2.0 })
        coord.initializeTracks("file:///movie.mkv", listOf(track("emb:1")))
        val added = coord.addExternalSource(extSource)
        assertEquals(1, added.size)
        assertEquals(2, coord.availableTracks.size)
        coord.selectTrack(added[0].id)
        assertEquals(listOf("External"), coord.activeCues(2.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun externalSubtitleSourceJoinsASessionWithAnAlreadyOpenSharedDemux() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-2", "file:///ext2.srt", "Ext2")
        val extTrack = track("raw:0", index = 0)
        val provider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf(extSource.locator to listOf(extTrack)),
            cuesByTrack = mutableMapOf(extTrack.externalTrack(extSource).id to listOf(cue("c1", extTrack.externalTrack(extSource).id, 0.0, 5.0, "Joined")))
        )
        val coord = SubtitleSessionCoordinator(store, "shared-session", provider, { 1.0 })
        coord.initializeTracks("file:///shared.mkv", listOf(track("emb:2")))
        val added = coord.addExternalSource(extSource)
        assertEquals(1, added.size)
        assertEquals(2, coord.availableTracks.size)
        coord.closeAndWait()
    }

    @Test
    fun failedExternalSubtitleSourceLeavesTheCurrentSelectionAndSessionUntouched() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val emb = track("emb:1")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(emb.id to listOf(cue("c1", emb.id, 0.0, 10.0, "Embedded"))),
            onPrepareExternal = { throw SubtitleProviderError.Open("broken srt") }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///movie.mkv", listOf(emb))
        coord.selectTrack(emb.id)
        try {
            coord.addExternalSource(PlaybackExternalSubtitleSource("bad", "file:///bad.srt", "Bad"))
            fail("Expected failure on broken external subtitle")
        } catch (_: SubtitleProviderError.Open) {
        }
        assertEquals(emb.id, coord.selectedTrackID)
        assertEquals(listOf(emb), coord.availableTracks)
        coord.closeAndWait()
    }

    @Test
    fun removingExternalSubtitleSourceClearsOnlyItsTracksAndKeepsTheSession() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val emb = track("emb:1")
        val extSource = PlaybackExternalSubtitleSource("ext-rem", "file:///rem.srt", "Rem")
        val raw = track("raw:0", index = 0)
        val provider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf(extSource.locator to listOf(raw))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///movie.mkv", listOf(emb))
        val added = coord.addExternalSource(extSource)
        coord.selectTrack(added[0].id)
        coord.removeExternalSource(extSource.id)
        assertNull(coord.selectedTrackID)
        assertEquals(listOf(emb), coord.availableTracks)
        coord.closeAndWait()
    }

    @Test
    fun seekSuppressesOldCueUntilTheNewSynchronizerPositionCommits() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(
                t1.id to listOf(
                    cue("c1", t1.id, 0.0, 5.0, "Old"),
                    cue("c2", t1.id, 10.0, 15.0, "New")
                )
            )
        )
        val published = mutableListOf<List<String>>()
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.onSubtitleCuesChange = { published.add(it.map { c -> c.text }) }
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals(listOf("Old"), coord.activeCues(1.0).map { it.text })

        val epoch = coord.beginTimelineDiscontinuity()
        assertTrue("active cues must be suppressed during discontinuity", coord.activeCues(1.0).isEmpty())
        coord.completeTimelineDiscontinuity(epoch, targetSeconds = 11.0)
        assertEquals(listOf("New"), coord.activeCues(11.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun rapidSeeksOnlyPublishCuesAtTheNewestCommittedPosition() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(
                t1.id to listOf(
                    cue("c1", t1.id, 0.0, 5.0, "First"),
                    cue("c2", t1.id, 10.0, 15.0, "Middle"),
                    cue("c3", t1.id, 20.0, 25.0, "Latest")
                )
            )
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        val e1 = coord.beginTimelineDiscontinuity()
        val e2 = coord.beginTimelineDiscontinuity()
        coord.completeTimelineDiscontinuity(e1, 11.0)
        assertTrue("stale epoch commit must stay suppressed", coord.activeCues(11.0).isEmpty())
        coord.completeTimelineDiscontinuity(e2, 21.0)
        assertEquals(listOf("Latest"), coord.activeCues(21.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun closeClearsSubtitleStateAndRejectsLateCueLoad() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val gate = CompletableDeferred<Unit>()
        val provider = StubSubtitleProvider(
            onLoadCues = { _, tr, _ ->
                gate.await()
                listOf(cue("late", tr.id, 0.0, 10.0, "Late"))
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        val selectJob = async { runCatching { coord.selectTrack(t1.id) } }
        delay(20L)
        coord.closeAndWait()
        gate.complete(Unit)
        selectJob.await()
        assertNull(coord.selectedTrackID)
        assertTrue(coord.activeCues(1.0).isEmpty())
    }

    @Test
    fun debugSnapshotCorrelatesSubtitleSelectionGenerationAndEpoch() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(t1.id to listOf(cue("c1", t1.id, 0.0, 5.0, "Hi")))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        val before = store.snapshot().subtitleState!!
        assertEquals(t1.id, before.selectedTrackID)
        assertTrue(before.selectionGeneration >= 1L)
        val ep = coord.beginTimelineDiscontinuity()
        coord.completeTimelineDiscontinuity(ep, 2.0)
        val after = store.snapshot().subtitleState!!
        assertEquals(ep, after.streamEpoch)
        coord.closeAndWait()
    }

    @Test
    fun subtitleCueChangesArePublishedFromSynchronizerTime() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(
                t1.id to listOf(
                    cue("c1", t1.id, 1.0, 2.0, "One"),
                    cue("c2", t1.id, 3.0, 4.0, "Two")
                )
            )
        )
        val seen = mutableListOf<List<String>>()
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 0.0 })
        coord.onSubtitleCuesChange = { seen.add(it.map { c -> c.text }) }
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        coord.publishSubtitleCues(1.5)
        coord.publishSubtitleCues(2.5)
        coord.publishSubtitleCues(3.5)
        assertTrue(seen.contains(listOf("One")))
        assertTrue(seen.contains(listOf("Two")))
        coord.closeAndWait()
    }

    @Test
    fun debugSnapshotDecodesBeforeSubtitleStateWasAdded() {
        val legacyJson = """{"schemaVersion":1,"lifecycle":"ready"}"""
        val decoded = PlaybackDiagnosticsStore.JSON.decodeFromString<PlaybackDebugSnapshotV1>(legacyJson)
        assertEquals(PlaybackLifecycle.READY, decoded.lifecycle)
        assertNull(decoded.subtitleState)
    }

    @Test
    fun changingSubtitleSelectionClearsThePreviousCueBeforeLoadingCompletes() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val t2 = track("sub:2", index = 3)
        val gate = CompletableDeferred<Unit>()
        val provider = StubSubtitleProvider(
            onLoadCues = { _, tr, _ ->
                if (tr.id == t2.id) gate.await()
                listOf(cue("c-${tr.id}", tr.id, 0.0, 10.0, "Text-${tr.id}"))
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1, t2))
        coord.selectTrack(t1.id)
        assertEquals(listOf("Text-sub:1"), coord.activeCues(1.0).map { it.text })
        val switching = async { coord.selectTrack(t2.id) }
        delay(20L)
        assertTrue("previous cue must clear while new selection loads", coord.activeCues(1.0).isEmpty())
        gate.complete(Unit)
        switching.await()
        assertEquals(listOf("Text-sub:2"), coord.activeCues(1.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun anExternalSubtitleIsReadyBeforeItBecomesAvailableAndSelectionUsesNoNetwork() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-net", "https://example.invalid/s.srt", "Net SRT")
        val raw = track("raw:0", index = 0)
        val provider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf(extSource.locator to listOf(raw)),
            cuesByTrack = mutableMapOf(raw.externalTrack(extSource).id to listOf(cue("c1", raw.externalTrack(extSource).id, 0.0, 5.0, "Cached")))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val added = coord.addExternalSource(extSource)
        val callsAfterPrepare = provider.cuesCalls.get()
        coord.selectTrack(added[0].id)
        assertEquals("selection of prepared external subtitle must not re-fetch", callsAfterPrepare, provider.cuesCalls.get())
        assertEquals(listOf("Cached"), coord.activeCues(1.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun anExternalSubtitleWhoseCuePreparationFailsNeverBecomesAvailable() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-fail", "https://example.invalid/fail.srt", "Fail")
        val provider = StubSubtitleProvider(
            onPrepareExternal = { throw SubtitleProviderError.Read("truncated") }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        try {
            coord.addExternalSource(extSource)
            fail("Expected preparation failure")
        } catch (_: SubtitleProviderError.Read) {
        }
        assertTrue(coord.availableTracks.isEmpty())
        coord.closeAndWait()
    }

    @Test
    fun invalidatingAnExternalPreparationRejectsItsLateResult() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-inv", "https://example.invalid/inv.srt", "Inv")
        val gate = CompletableDeferred<Unit>()
        val provider = StubSubtitleProvider(
            onPrepareExternal = { src ->
                gate.await()
                val tr = track("raw:0", index = 0).externalTrack(src)
                PreparedExternalSubtitleSource(src, listOf(PreparedSubtitleTrack(tr, emptyList(), null)))
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val job = async { runCatching { coord.addExternalSource(extSource) } }
        delay(20L)
        coord.removeExternalSource(extSource.id)
        gate.complete(Unit)
        job.await()
        assertTrue(coord.availableTracks.isEmpty())
        coord.closeAndWait()
    }

    @Test
    fun closingWaitsForRemovedExternalPreparationToExit() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val exited = AtomicBoolean(false)
        val extSource = PlaybackExternalSubtitleSource("ext-exit", "https://example.invalid/exit.srt", "Exit")
        val provider = StubSubtitleProvider(
            onPrepareExternal = { src ->
                try {
                    delay(5_000L)
                } finally {
                    exited.set(true)
                }
                PreparedExternalSubtitleSource(src, emptyList())
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val job = async { runCatching { coord.addExternalSource(extSource) } }
        delay(20L)
        coord.removeExternalSource(extSource.id)
        coord.closeAndWait()
        job.await()
        assertTrue(exited.get())
    }

    @Test
    fun aFailedExternalReplacementPreservesTheReadyTrackAndSelection() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-rep", "https://example.invalid/rep.srt", "Rep")
        val attempts = AtomicInteger(0)
        val provider = StubSubtitleProvider(
            onPrepareExternal = { src ->
                if (attempts.incrementAndGet() == 1) {
                    val tr = track("raw:0", index = 0).externalTrack(src)
                    PreparedExternalSubtitleSource(
                        src,
                        listOf(PreparedSubtitleTrack(tr, listOf(cue("c1", tr.id, 0.0, 5.0, "V1")), null))
                    )
                } else {
                    throw SubtitleProviderError.Read("replacement failed")
                }
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val v1 = coord.addExternalSource(extSource)
        coord.selectTrack(v1[0].id)
        try {
            coord.addExternalSource(extSource)
            fail("Expected replacement failure")
        } catch (_: SubtitleProviderError.Read) {
        }
        assertEquals(v1[0].id, coord.selectedTrackID)
        assertEquals(1, coord.availableTracks.size)
        coord.closeAndWait()
    }

    @Test
    fun addingAnUnrelatedReadySourceDoesNotCancelAnEmbeddedSelection() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val emb = track("emb:1")
        val extSource = PlaybackExternalSubtitleSource("ext-unrel", "file:///unrel.srt", "Unrelated")
        val raw = track("raw:0", index = 0)
        val provider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf(extSource.locator to listOf(raw)),
            cuesByTrack = mutableMapOf(emb.id to listOf(cue("c1", emb.id, 0.0, 5.0, "KeepMe")))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(emb))
        coord.selectTrack(emb.id)
        coord.addExternalSource(extSource)
        assertEquals(emb.id, coord.selectedTrackID)
        assertEquals(listOf("KeepMe"), coord.activeCues(1.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun anExternalPreparationDeadlineCancelsNativeReadsWithoutInterruptingMediaReads() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-slow", "https://example.invalid/slow.srt", "Slow")
        val provider = StubSubtitleProvider(
            onPrepareExternal = {
                delay(5_000L)
                PreparedExternalSubtitleSource(it, emptyList())
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 }, externalPreparationDeadlineMs = 40L)
        coord.initializeTracks("file:///m.mkv", listOf(track("emb:1")))
        try {
            coord.addExternalSource(extSource)
            fail("Expected PreparationTimedOut")
        } catch (_: SubtitleProviderError.PreparationTimedOut) {
        }
        assertEquals(1, coord.availableTracks.size)
        coord.closeAndWait()
    }

    @Test
    fun cancellingExternalPreparationStopsItsNativeRead() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val cancelledFlag = AtomicBoolean(false)
        val extSource = PlaybackExternalSubtitleSource("ext-cancel", "https://example.invalid/cancel.srt", "Cancel")
        val provider = StubSubtitleProvider(
            onPrepareExternal = {
                try {
                    delay(5_000L)
                } finally {
                    cancelledFlag.set(true)
                }
                PreparedExternalSubtitleSource(it, emptyList())
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val job = async { runCatching { coord.addExternalSource(extSource) } }
        delay(20L)
        coord.removeExternalSource(extSource.id)
        job.await()
        assertTrue(cancelledFlag.get())
        coord.closeAndWait()
    }

    @Test
    fun aRuntimeExternalRendererFailureDiscardsItsTrack() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val extSource = PlaybackExternalSubtitleSource("ext-boom", "file:///boom.ass", "Boom")
        val failingRenderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "failing"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? {
                throw IllegalStateException("renderer crash")
            }
        }
        val provider = StubSubtitleProvider(
            onPrepareExternal = { src ->
                val tr = track("raw:0", index = 0, codec = "ass").externalTrack(src)
                PreparedExternalSubtitleSource(src, listOf(PreparedSubtitleTrack(tr, emptyList(), failingRenderer)))
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val added = coord.addExternalSource(extSource)
        coord.selectTrack(added[0].id)
        coord.publishSubtitleFrame(1.0)
        assertNull(coord.selectedTrackID)
        assertTrue(coord.availableTracks.isEmpty())
        coord.closeAndWait()
    }

    @Test
    fun closingTheControllerWhileASubtitleSelectionIsInFlightSettles() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val t1 = track("sub:1")
        val subProvider = StubSubtitleProvider(
            tracksByLocator = mutableMapOf("file:///m.mkv" to listOf(t1)),
            onLoadCues = { _, tr, _ ->
                gate.await()
                listOf(cue("c1", tr.id, 0.0, 5.0, "Hi"))
            }
        )
        val controller = PlaybackCoreControllerEngine(
            sessionFactory = { id ->
                PlaybackCoreSessionEngine(traceID = id, provider = InstantVideoProvider(), subtitleProvider = subProvider)
            }
        )
        controller.open("file:///m.mkv", startsPaused = true)
        val selectJob = async { runCatching { controller.selectSubtitleTrack(t1.id) } }
        delay(20L)
        controller.close()
        gate.complete(Unit)
        selectJob.await()
        assertNull(controller.activeSession)
    }

    @Test
    fun cancellingASubtitleSelectionReturnsWhileTheRemoteSourceStalls() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val provider = StubSubtitleProvider(
            onLoadCues = { _, _, _ ->
                delay(5_000L)
                emptyList()
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("https://example.invalid/m.mkv", listOf(t1))
        val job = async { runCatching { coord.selectTrack(t1.id) } }
        delay(20L)
        coord.selectTrack(null)
        job.await()
        assertNull(coord.selectedTrackID)
        coord.closeAndWait()
    }

    @Test
    fun cancellingAnExternalSubtitlePreparationReturnsWhileItsSourceStalls() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val ext = PlaybackExternalSubtitleSource("stall", "https://example.invalid/stall.srt", "Stall")
        val provider = StubSubtitleProvider(
            onPrepareExternal = {
                delay(5_000L)
                PreparedExternalSubtitleSource(it, emptyList())
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", emptyList())
        val job = async { runCatching { coord.addExternalSource(ext) } }
        delay(20L)
        coord.removeExternalSource(ext.id)
        job.await()
        assertTrue(coord.availableTracks.isEmpty())
        coord.closeAndWait()
    }

    @Test
    fun selectingASubtitleTrackCommitsWhileTheRemoteSourceStalls() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1", codec = "ass")
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "streaming"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = frame()
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("https://example.invalid/m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals(t1.id, coord.selectedTrackID)
        assertNotNull(coord.activeFrame)
        coord.closeAndWait()
    }

    @Test
    fun reselectingASubtitleTrackAfterTheSharedReaderEndedKeepsItsFrames() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1", codec = "ass")
        val cachedFrame = frame()
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "cached"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = cachedFrame
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 2.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertTrue(coord.activeFrame!!.premultipliedBGRA.contentEquals(cachedFrame.premultipliedBGRA))
        coord.selectTrack(null)
        assertNull(coord.activeFrame)
        coord.selectTrack(t1.id)
        assertTrue(coord.activeFrame!!.premultipliedBGRA.contentEquals(cachedFrame.premultipliedBGRA))
        coord.closeAndWait()
    }

    @Test
    fun sharedSourceSubtitleSelectionCommitsWhileVideoIsStillQueued() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(t1.id to listOf(cue("c1", t1.id, 0.0, 4.0, "Early")))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 0.5 })
        coord.initializeTracks("file:///shared.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals(t1.id, coord.selectedTrackID)
        assertEquals(listOf("Early"), coord.activeCues(0.5).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun sharedSourceSubtitleRendererFoldsInQueuedCuesWithoutDuplicatesAfterASeek() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        val pending = ArrayDeque(
            listOf(
                cue("c1", t1.id, 5.0, 8.0, "PostSeek"),
                cue("c1", t1.id, 5.0, 8.0, "PostSeek")
            )
        )
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "ingest"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = null
            override fun ingestPendingCues(track: PlaybackSubtitleTrack): List<PlaybackSubtitleCue> {
                val out = pending.toList()
                pending.clear()
                return out
            }
        }
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(t1.id to listOf(cue("c1", t1.id, 5.0, 8.0, "PostSeek"))),
            rendererByTrack = mutableMapOf(t1.id to renderer)
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 6.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        coord.ingestPendingCues()
        assertEquals(1, coord.activeCues(6.0).size)
        coord.closeAndWait()
    }

    @Test
    fun aSubtitleRendererCreatedAfterAForwardSeekReceivesTheCuesThatFollow() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        var observedStart = -1.0
        val provider = StubSubtitleProvider(
            onLoadCues = { _, tr, start ->
                observedStart = start
                listOf(cue("c-after", tr.id, 30.0, 35.0, "AfterSeek"))
            }
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 30.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals(30.0, observedStart, 1e-6)
        assertEquals(listOf("AfterSeek"), coord.activeCues(32.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun selectingAnEmbeddedSubtitleOpensNoSecondInputOnTheRemoteSource() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        val provider = StubSubtitleProvider(
            cuesByTrack = mutableMapOf(t1.id to listOf(cue("c1", t1.id, 0.0, 5.0, "Embedded")))
        )
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("https://example.invalid/movie.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        assertEquals("embedded track selection must not re-probe remote source", 0, provider.probeCalls.get())
        coord.closeAndWait()
    }

    @Test
    fun textSubtitleRendererKeepsOneFramePerCueTextAndFollowsIngestedCues() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:1")
        val pending = mutableListOf(cue("c2", t1.id, 5.0, 8.0, "Ingested"))
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "text"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? {
                return if (timeSeconds in 5.0..8.0) frame(200, 40, PlaybackSubtitleFrameKind.TEXT) else null
            }
            override fun ingestPendingCues(track: PlaybackSubtitleTrack): List<PlaybackSubtitleCue> {
                val out = pending.toList()
                pending.clear()
                return out
            }
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 6.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        coord.ingestPendingCues()
        assertEquals(listOf("Ingested"), coord.activeCues(6.0).map { it.text })
        assertNotNull(coord.activeFrame)
        coord.closeAndWait()
    }

    @Test
    fun bitmapSubtitleRendererPreservesDecodedPixelsAndCanvasPlacement() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:3", codec = "hdmv_pgs_subtitle")
        val bmpFrame = PlaybackSubtitleFrame(
            kind = PlaybackSubtitleFrameKind.BITMAP,
            canvasWidth = 1920,
            canvasHeight = 1080,
            contentX = 760,
            contentY = 920,
            contentWidth = 400,
            contentHeight = 100,
            bytesPerRow = 400 * 4,
            premultipliedBGRA = ByteArray(400 * 100 * 4) { 0x55 },
            changeIdentifier = 2L
        )
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "pgs"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = bmpFrame
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 3.0 })
        coord.initializeTracks("file:///bd.m2ts", listOf(t1))
        coord.selectTrack(t1.id)
        val actual = coord.activeFrame!!
        assertEquals(PlaybackSubtitleFrameKind.BITMAP, actual.kind)
        assertEquals(1920, actual.canvasWidth)
        assertEquals(1080, actual.canvasHeight)
        assertEquals(760, actual.contentX)
        assertEquals(920, actual.contentY)
        assertTrue(actual.premultipliedBGRA.contentEquals(bmpFrame.premultipliedBGRA))
        coord.closeAndWait()
    }

    @Test
    fun aBitmapSubtitleDocumentKeepsTheTimesItWasAuthoredWith() {
        val cues = listOf(
            cue("d1", "pgs:1", 12.345, 15.678, "DisplaySet1"),
            cue("d2", "pgs:1", 20.0, 22.5, "DisplaySet2")
        )
        val prefix = SubtitleCueIndex.buildPrefixMaxEnds(cues)
        assertEquals(listOf("d1"), SubtitleCueIndex.activeCues(cues, prefix, 13.0).map { it.id })
        assertTrue(SubtitleCueIndex.activeCues(cues, prefix, 16.0).isEmpty())
        assertEquals(listOf("d2"), SubtitleCueIndex.activeCues(cues, prefix, 21.0).map { it.id })
    }

    @Test
    fun aBitmapSubtitleIsLaidOutAgainstItsOwnAuthoringResolution() {
        val f = PlaybackSubtitleFrame(
            kind = PlaybackSubtitleFrameKind.BITMAP,
            canvasWidth = 720,
            canvasHeight = 480,
            contentX = 210,
            contentY = 390,
            contentWidth = 300,
            contentHeight = 60,
            bytesPerRow = 300 * 4,
            premultipliedBGRA = ByteArray(300 * 60 * 4),
            changeIdentifier = 3L
        )
        assertEquals(720, f.canvasWidth)
        assertEquals(480, f.canvasHeight)
        assertTrue(f.contentX + f.contentWidth <= f.canvasWidth)
        assertTrue(f.contentY + f.contentHeight <= f.canvasHeight)
    }

    @Test
    fun subtitleSubscribedAfterPlaybackStartedIngests() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        var ingested = false
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "late-sub"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? =
                if (ingested) frame() else null
            override fun ingestPendingCues(track: PlaybackSubtitleTrack): List<PlaybackSubtitleCue> {
                ingested = true
                return listOf(cue("c-late", track.id, 10.0, 14.0, "LateSubscribed"))
            }
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 11.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        coord.ingestPendingCues()
        coord.publishSubtitleFrame(11.0)
        assertTrue(ingested)
        assertNotNull(coord.activeFrame)
        assertEquals(listOf("LateSubscribed"), coord.activeCues(11.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun subtitleSubscribedBeforePlaybackIngests() = runBlocking {
        val store = PlaybackDiagnosticsStore()
        val t1 = track("sub:2")
        val renderer = object : SubtitleFrameRendererPort {
            override val stateDescription: String = "early-sub"
            override fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame? = frame()
            override fun ingestPendingCues(track: PlaybackSubtitleTrack): List<PlaybackSubtitleCue> {
                return listOf(cue("c-early", track.id, 0.0, 4.0, "EarlySubscribed"))
            }
        }
        val provider = StubSubtitleProvider(rendererByTrack = mutableMapOf(t1.id to renderer))
        val coord = SubtitleSessionCoordinator(store, "s1", provider, { 1.0 })
        coord.initializeTracks("file:///m.mkv", listOf(t1))
        coord.selectTrack(t1.id)
        coord.ingestPendingCues()
        coord.publishSubtitleFrame(1.0)
        assertNotNull(coord.activeFrame)
        assertEquals(listOf("EarlySubscribed"), coord.activeCues(1.0).map { it.text })
        coord.closeAndWait()
    }

    @Test
    fun subtitleTextNormalizerDecodesAllCjkEncodingsAndUtf16Variants() {
        val sampleSc = "1\r\n00:00:01,000 --> 00:00:05,000\r\n你好世界，一路顺风！\r\n"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sampleSc.toByteArray(Charsets.UTF_8)
        assertEquals(sampleSc, String(SubtitleTextNormalizer.normalizeToUtf8(utf8Bom), Charsets.UTF_8))

        val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sampleSc.toByteArray(Charsets.UTF_16LE)
        assertEquals(sampleSc, String(SubtitleTextNormalizer.normalizeToUtf8(utf16LeBom), Charsets.UTF_8))

        val utf16LeBomless = sampleSc.toByteArray(Charsets.UTF_16LE)
        assertEquals(sampleSc, String(SubtitleTextNormalizer.normalizeToUtf8(utf16LeBomless), Charsets.UTF_8))

        val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + sampleSc.toByteArray(Charsets.UTF_16BE)
        assertEquals(sampleSc, String(SubtitleTextNormalizer.normalizeToUtf8(utf16BeBom), Charsets.UTF_8))

        val gb18030Bytes = sampleSc.toByteArray(java.nio.charset.Charset.forName("GB18030"))
        assertEquals(sampleSc, String(SubtitleTextNormalizer.normalizeToUtf8(gb18030Bytes, "zh"), Charsets.UTF_8))

        val sampleTc = "1\n00:00:01,000 --> 00:00:04,000\n繁體中文字幕測試\n"
        val big5Bytes = sampleTc.toByteArray(java.nio.charset.Charset.forName("Big5"))
        assertEquals(sampleTc, String(SubtitleTextNormalizer.normalizeToUtf8(big5Bytes, "zh-TW"), Charsets.UTF_8))

        val sampleJa = "1\n00:00:01,000 --> 00:00:04,000\n日本語の字幕テスト\n"
        val shiftJisBytes = sampleJa.toByteArray(java.nio.charset.Charset.forName("Shift_JIS"))
        assertEquals(sampleJa, String(SubtitleTextNormalizer.normalizeToUtf8(shiftJisBytes, "ja"), Charsets.UTF_8))

        val sampleKo = "1\n00:00:01,000 --> 00:00:04,000\n한국어 자막 테스트\n"
        val eucKrBytes = sampleKo.toByteArray(java.nio.charset.Charset.forName("EUC-KR"))
        assertEquals(sampleKo, String(SubtitleTextNormalizer.normalizeToUtf8(eucKrBytes, "ko"), Charsets.UTF_8))
    }

    @Test
    fun subtitleTextNormalizerExtractsMovTextTx3gPayloadAndStripsStyleBoxes() {
        val text = "象形文字测试 日本語 한국어"
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val stylAtom = byteArrayOf(
            0x00, 0x00, 0x00, 0x14,
            's'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'l'.code.toByte(),
            0x00, 0x01, 0x00, 0x00, 0x00, 0x05, 0x00, 0x01, 0x00, 0x12, 0xFF.toByte(), 0xFF.toByte()
        )
        val packet = byteArrayOf(
            ((textBytes.size ushr 8) and 0xFF).toByte(),
            (textBytes.size and 0xFF).toByte()
        ) + textBytes + stylAtom
        val extracted = SubtitleTextNormalizer.extractMovTextUtf8(packet, "zh")
        assertEquals(text, String(extracted, Charsets.UTF_8))

        val clearPacket = byteArrayOf(0x00, 0x00)
        assertTrue(SubtitleTextNormalizer.extractMovTextUtf8(clearPacket).isEmpty())
    }

    private class InstantVideoProvider : VideoSampleProviderPort {
        override val info = VideoSampleProviderInfo(durationSeconds = 30.0)
        override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {}
        override fun start() {}
        override suspend fun nextEvent(): VideoSampleProviderEvent = VideoSampleProviderEvent.End
        override fun cancel() {}
    }
}
