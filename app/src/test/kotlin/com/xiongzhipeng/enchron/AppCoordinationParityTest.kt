package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.medialibrary.LibraryController
import com.xiongzhipeng.enchron.medialibrary.WebDavDataSourceAdapter
import com.xiongzhipeng.enchron.mediaserver.MediaBrowserClient
import com.xiongzhipeng.enchron.mediaserver.MediaServerConfig
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediaserver.MediaServerItem
import com.xiongzhipeng.enchron.mediaserver.MediaServerItemKind
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediaserver.MediaServerVersion
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.HttpRangeByteSource
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.RemoteAddressScope
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class AppCoordinationParityTest {
    private val sampleCertificate = ServerCertificateInfo(
        address = "media.local:5006",
        certificateName = "media.local",
        sha256Fingerprint = "AA:BB",
        validFrom = null,
        validUntil = null
    )

    @Test
    fun unmetCapabilityAndOverviewRuntime() {
        var diagnostics = PlaybackCapabilityDiagnostics(codecName = "hevc", isMVHEVC = true)
        assertTrue(UnmetCapability.all(UnmetCapability.factsFrom(diagnostics)).isEmpty())

        diagnostics = diagnostics.copy(
            rendererInputIsMultiview = false,
            audioRetired = true,
            audioRetirementReason = "The selected audio track could not be decoded."
        )
        val facts = UnmetCapability.factsFrom(diagnostics)
        assertEquals("hevc", facts.codecName)
        assertTrue(facts.sourceIsMultiview)
        assertEquals(false, facts.deliveredIsMultiview)
        assertTrue(facts.audioRetired)
        assertEquals(diagnostics.audioRetirementReason, facts.audioRetirementReason)
        assertFalse(facts.rendererFailedToDecode)

        val runtime = UnmetCapabilityRuntimeCoordinator()
        val prores = PlaybackCapabilityDiagnostics(
            codecName = "prores",
            rendererFailedToDecode = true,
            rendererError = "Cannot Decode"
        )
        runtime.onDiagnosticsChange(prores)
        runtime.onFailureStatus("Cannot Decode")
        assertTrue(runtime.unmetCapabilities.first().reason.contains("ProRes decoder"))
        assertTrue(runtime.unmetCapabilities.first().preventsPlayback)
        assertEquals(
            AppSingleSlotIssue.CapabilityUnavailable(CapabilityUnavailableKind.VIDEO_DECODER_UNAVAILABLE),
            runtime.userVisibleIssue
        )
        assertEquals("Cannot Decode", runtime.diagnostics.rendererError)

        runtime.prepareForPlayback(displayName = "Episode", initialOverview = "Episode overview")
        assertTrue(runtime.unmetCapabilities.isEmpty())
        assertEquals("Episode overview", runtime.overview)

        runtime.prepareForPlayback(displayName = "local.mp4", initialOverview = null)
        assertNull(runtime.overview)
    }

    @Test
    fun testPromptWaitsForModalDismissalAndHandlesCancellation() = runBlocking {
        val coordinator = AppModalPresentationCoordinator()
        val modal = AppModalPresentationId("source-connection")
        val dismissalRequested = CompletableDeferred<Unit>()
        coordinator.modalDidPresent(modal) { dismissalRequested.complete(Unit) }
        val prompt = ConnectionSecurityPrompt(coordinator)
        val question = ConnectionSecurityQuestion.UnverifiedCertificate(
            ServerCertificateApproval.FirstContact(sampleCertificate)
        )

        val approval = async(Dispatchers.Default) { prompt.requestApproval(question) }
        dismissalRequested.await()
        assertNull(prompt.question)
        coordinator.modalDidDismiss(modal)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (prompt.question == null && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(question, prompt.question)
        prompt.resolve(approved = true)
        assertTrue(approval.await())

        val cancelPrompt = ConnectionSecurityPrompt(AppModalPresentationCoordinator())
        val cancelTask = async(Dispatchers.Default) { cancelPrompt.requestApproval(question) }
        val cancelDeadline = System.nanoTime() + 2_000_000_000L
        while (cancelPrompt.question == null && System.nanoTime() < cancelDeadline) {
            Thread.sleep(5)
        }
        assertNotNull(cancelPrompt.question)
        cancelPrompt.resolve(approved = false)
        assertFalse(cancelTask.await())
        assertNull(cancelPrompt.question)
    }

    @Test
    fun testQuestionWordingDistinguishesFirstContactReplacementAndCleartext() {
        val first = ConnectionSecurityQuestion.UnverifiedCertificate(
            ServerCertificateApproval.FirstContact(sampleCertificate)
        )
        val replacement = ConnectionSecurityQuestion.UnverifiedCertificate(
            ServerCertificateApproval.Replacement(sampleCertificate, previousFingerprint = "CC:DD")
        )
        assertEquals("Cannot verify the server certificate", first.title)
        assertEquals("The server certificate has changed", replacement.title)
        assertFalse(first.message.contains("CC:DD"))
        assertTrue(replacement.message.contains("CC:DD") && replacement.message.contains("AA:BB"))

        val cleartext = ConnectionSecurityQuestion.CleartextCredentials(host = "203.0.113.92")
        assertEquals("This address will not encrypt your password", cleartext.title)
        assertTrue(cleartext.message.contains("203.0.113.92") && cleartext.message.contains("https://"))
    }

    @Test
    fun testCertificateChangePausesLocksIssueUntilStopAndSkipsPauseWhenIdle() {
        val change = ServerCertificateChange(
            address = "media.example:443",
            previousFingerprint = "AA:BB",
            currentFingerprint = "CC:DD"
        )
        val genericIssue = PlaybackUserVisibleIssue.NetworkInterrupted(
            title = "Interrupted",
            detail = "Connection interrupted"
        )
        val activeFailureObs = PlaybackBoundaryObservation(
            generation = 9L,
            event = PlaybackBoundaryObservationEvent.ActiveFailure(genericIssue)
        )

        var hasActive = true
        var isPlaying = true
        var pauseCount = 0
        var issue: PlaybackUserVisibleIssue? = null
        val diagnostics = mutableListOf<String>()
        val boundary = ServerCertificateChangePlaybackBoundary(
            hasActivePlayback = { hasActive },
            isPlaybackPlaying = { isPlaying },
            pausePlayback = { pauseCount += 1 },
            setUserVisibleIssue = { issue = it },
            recordDiagnostic = { diagnostics.add(it) }
        )

        boundary.receive(change)
        assertEquals(1, pauseCount)
        assertTrue(issue is PlaybackUserVisibleIssue.ServerCertificateChanged)
        assertEquals(listOf("certificateBoundary changed previous=AA:BB new=CC:DD"), diagnostics)

        issue = genericIssue
        boundary.receive(activeFailureObs)
        assertTrue(issue is PlaybackUserVisibleIssue.ServerCertificateChanged)

        boundary.receive(PlaybackBoundaryObservation(9L, PlaybackBoundaryObservationEvent.Stopped))
        issue = genericIssue
        boundary.receive(activeFailureObs)
        assertEquals(genericIssue, issue)

        hasActive = false
        isPlaying = false
        pauseCount = 0
        issue = null
        boundary.receive(change)
        assertEquals(0, pauseCount)
        assertTrue(issue is PlaybackUserVisibleIssue.ServerCertificateChanged)
    }

    @Test
    fun testDiagnoserProbeRoutingAndPresentationCopy() = runBlocking {
        data class Case(
            val errorKind: RemoteConnectionErrorKind,
            val url: String,
            val probeResult: Boolean,
            val expected: RemoteConnectionFailure,
            val endpoints: List<RemoteConnectionEndpoint>
        )
        val cases = listOf(
            Case(
                RemoteConnectionErrorKind.APP_TRANSPORT_SECURITY_REQUIRES_SECURE_CONNECTION,
                "http://100.100.100.100:8096",
                false,
                RemoteConnectionFailure.SERVER_UNREACHABLE,
                listOf(RemoteConnectionEndpoint("100.100.100.100", 8096))
            ),
            Case(
                RemoteConnectionErrorKind.CANNOT_CONNECT_TO_HOST,
                "http://media.local:5006/library",
                true,
                RemoteConnectionFailure.REQUIRES_HTTPS,
                listOf(RemoteConnectionEndpoint("media.local", 5006))
            ),
            Case(
                RemoteConnectionErrorKind.TIMED_OUT,
                "http://offline.local:8080",
                false,
                RemoteConnectionFailure.SERVER_UNREACHABLE,
                listOf(RemoteConnectionEndpoint("offline.local", 8080))
            ),
            Case(
                RemoteConnectionErrorKind.CANNOT_CONNECT_TO_HOST,
                "https://offline.local:8443",
                true,
                RemoteConnectionFailure.SERVER_UNREACHABLE,
                emptyList()
            ),
            Case(
                RemoteConnectionErrorKind.USER_AUTHENTICATION_REQUIRED,
                "https://media.example.test",
                false,
                RemoteConnectionFailure.CREDENTIALS_REJECTED,
                emptyList()
            ),
            Case(
                RemoteConnectionErrorKind.BAD_URL,
                "https://media.example.test",
                false,
                RemoteConnectionFailure.INVALID_ADDRESS,
                emptyList()
            ),
            Case(
                RemoteConnectionErrorKind.OTHER,
                "https://media.example.test",
                true,
                RemoteConnectionFailure.SERVER_UNREACHABLE,
                emptyList()
            )
        )
        for (item in cases) {
            val probed = mutableListOf<RemoteConnectionEndpoint>()
            val diagnoser = RemoteConnectionFailureDiagnoser { endpoint ->
                probed.add(endpoint)
                item.probeResult
            }
            val result = diagnoser.diagnose(item.errorKind, item.url)
            assertEquals(item.expected, result)
            assertEquals(item.endpoints, probed)
        }
        assertEquals(
            "Credentials rejected. Check your username and password.",
            RemoteConnectionFailure.CREDENTIALS_REJECTED.sourceConnectionMessage
        )
        assertEquals(
            "Server unreachable. Check the address and your network connection.",
            RemoteConnectionFailure.SERVER_UNREACHABLE.sourceConnectionMessage
        )
        assertEquals(
            "Invalid address. Check the server address and try again.",
            RemoteConnectionFailure.INVALID_ADDRESS.sourceConnectionMessage
        )
        assertEquals(
            "This server requires HTTPS. Add https:// to the address and try again.",
            RemoteConnectionFailure.REQUIRES_HTTPS.sourceConnectionMessage
        )
    }

    @Test
    fun testDismissalPreservesNonSecretInputAndSuccessClearsDraft() {
        val draft = SourceConnectionDraft(
            name = "Living Room",
            address = "media.local:5006",
            username = "viewer",
            password = "secret",
            connectsAsGuest = true
        )
        draft.clearAfterDismissal()
        assertEquals(listOf("Living Room", "media.local:5006", "viewer"), listOf(draft.name, draft.address, draft.username))
        assertTrue(draft.password.isEmpty() && draft.connectsAsGuest)
        draft.clearAfterSuccessfulConnection()
        assertEquals(SourceConnectionDraft(), draft)
    }

    @Test
    fun testEachPresentationHasExactlyOneDirectSurfaceInputOwner() {
        assertEquals(
            PlaybackSurfaceInputOwner.WINDOW_INTERACTION_SURFACE,
            PlaybackSurfaceInputOwnership.owner(PlaybackPresentation.WINDOW, isStreamingPlayback = false)
        )
        assertEquals(
            PlaybackSurfaceInputOwner.WINDOW_INTERACTION_SURFACE,
            PlaybackSurfaceInputOwnership.owner(PlaybackPresentation.PORTAL, isStreamingPlayback = false)
        )
        assertEquals(
            PlaybackSurfaceInputOwner.DOCKED_INTERACTION_SURFACE,
            PlaybackSurfaceInputOwnership.owner(PlaybackPresentation.DOCKED, isStreamingPlayback = false)
        )
        assertNull(PlaybackSurfaceInputOwnership.owner(PlaybackPresentation.DOCKED, isStreamingPlayback = true))
        assertEquals(
            PlaybackSurfaceInputOwner.PANORAMA_INTERACTION_SURFACE,
            PlaybackSurfaceInputOwnership.owner(PlaybackPresentation.PANORAMA, isStreamingPlayback = false)
        )
    }

    @Test
    fun testImmersiveGesturesAcceptOnlyTheirPresentationInteractionSurface() {
        val cases = listOf(
            Triple(PlaybackSurfaceTapTarget.WINDOW_SURFACE, PlaybackPresentation.WINDOW, false) to true,
            Triple(PlaybackSurfaceTapTarget.WINDOW_SURFACE, PlaybackPresentation.PORTAL, false) to true,
            Triple(PlaybackSurfaceTapTarget.DOCKED_SURFACE, PlaybackPresentation.DOCKED, false) to true,
            Triple(PlaybackSurfaceTapTarget.DOCKED_SURFACE, PlaybackPresentation.DOCKED, true) to false,
            Triple(PlaybackSurfaceTapTarget.WINDOW_SURFACE, PlaybackPresentation.DOCKED, false) to false,
            Triple(PlaybackSurfaceTapTarget.PANORAMA_PANEL, PlaybackPresentation.DOCKED, false) to false,
            Triple(PlaybackSurfaceTapTarget.PANORAMA_PANEL, PlaybackPresentation.PANORAMA, false) to true
        )
        for ((input, expected) in cases) {
            assertEquals(
                expected,
                PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget(input.first, input.second, input.third)
            )
        }
        for (presentation in PlaybackPresentation.entries) {
            assertFalse(
                PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget(
                    PlaybackSurfaceTapTarget.UNRELATED,
                    presentation,
                    isStreamingPlayback = false
                )
            )
        }
    }

    @Test
    fun testVideoFormatEditorDefaultsToFlatMonoAndAutomaticDiscardsItsDraft() {
        val state = PlaybackTopActionsState()
        assertEquals(VideoEditorProjection.FLAT, state.projection)
        assertEquals(VideoEditorStereoLayout.MONO, state.stereoLayout)
        state.toggleMenu(VideoFormatEditorMenu.VIDEO_FORMAT)
        state.projection = VideoEditorProjection.EQUIRECTANGULAR_360
        state.stereoLayout = VideoEditorStereoLayout.SIDE_BY_SIDE
        assertTrue(state.restoreAutomaticFormat())
        assertNull(state.presentedMenu)
        assertEquals(VideoEditorProjection.FLAT, state.projection)
        assertEquals(VideoEditorStereoLayout.MONO, state.stereoLayout)
    }

    @Test
    fun testEachSurfaceTapTogglesControlsExactlyOnce() {
        val model = PlaybackSurfaceControlsModel()
        model.toggleControlsFromPlaybackSurface(atEpochMs = 1_000_000L)
        assertTrue(model.showControls)
        model.toggleControlsFromPlaybackSurface(atEpochMs = 1_000_010L)
        assertFalse(model.showControls)
    }

    @Test
    fun testTheFirstSurfaceTapAfterASecondaryMenuOnlyClosesTheMenu() {
        val model = PlaybackSurfaceControlsModel()
        model.toggleControlsFromPlaybackSurface(atEpochMs = 3_000_000L)
        model.setWindowSecondaryMenuPresented(true)
        model.setControlsFocused(true, atEpochMs = 3_000_000L)
        model.toggleControlsFromPlaybackSurface(atEpochMs = 3_001_000L)
        assertTrue(model.showControls)
        assertFalse(model.windowSecondaryMenuIsPresented)
        assertFalse(model.isControlsFocused)
        model.toggleControlsFromPlaybackSurface(atEpochMs = 3_002_000L)
        assertFalse(model.showControls)
    }

    @Test
    fun testEverySurfaceInputSourceUsesTheSameStableToggleAction() {
        val models = listOf(
            PlaybackSurfaceInputSource.WINDOW_UI,
            PlaybackSurfaceInputSource.SPATIAL_TAP,
            PlaybackSurfaceInputSource.ACCESSIBILITY_ACTIVATE
        ).map { source ->
            val m = PlaybackSurfaceControlsModel()
            PlaybackSurfaceInputAction.perform(source, m, atEpochMs = 2_000_000L)
            m
        }
        assertEquals(models[0].showControls, models[1].showControls)
        assertEquals(models[1].showControls, models[2].showControls)
        assertTrue(models[0].showControls)
        assertTrue(models[1].showControls)
    }

    @Test
    fun testControlsAutoHideCountdownRestartsAfterHoverEnds() {
        val model = PlaybackSurfaceControlsModel()
        model.setControlsFocused(true, atEpochMs = 100_000L)
        model.setControlsFocused(false, atEpochMs = 105_000L)
        assertFalse(model.isControlsFocused)
        assertEquals(105_000L, model.lastControlsInteractionEpochMs)
    }

    private class FakeAudioSession(private val suspendsActivation: Boolean = false) : PlaybackAudioSessionManaging {
        val activationCount = AtomicInteger(0)
        val deactivationCount = AtomicInteger(0)
        val isActivationSuspended = AtomicBoolean(false)
        private val gate = CompletableDeferred<Unit>()

        override suspend fun activateForMoviePlayback() {
            activationCount.incrementAndGet()
            if (suspendsActivation) {
                isActivationSuspended.set(true)
                gate.await()
                isActivationSuspended.set(false)
            }
        }

        override suspend fun deactivate() {
            deactivationCount.incrementAndGet()
        }

        fun finishActivation() {
            gate.complete(Unit)
        }
    }

    @Test
    fun testAudioSessionLifecycleActivatesMoviePlaybackAndDeactivatesExactlyOnce() = runBlocking {
        val session = FakeAudioSession()
        val lifecycle = PlaybackAudioSessionLifecycle(session)
        lifecycle.activateIfNeeded(hasAudio = true)
        lifecycle.activateIfNeeded(hasAudio = true)
        lifecycle.deactivate()
        lifecycle.deactivate()
        assertEquals(1, session.activationCount.get())
        assertEquals(1, session.deactivationCount.get())
        assertFalse(lifecycle.isActive)
    }

    @Test
    fun testAudioSessionLifecycleCanReactivateAfterEndedDeactivation() = runBlocking {
        val session = FakeAudioSession()
        val lifecycle = PlaybackAudioSessionLifecycle(session)
        lifecycle.activateIfNeeded(hasAudio = true)
        lifecycle.deactivate()
        lifecycle.activateIfNeeded(hasAudio = true)
        assertEquals(2, session.activationCount.get())
        assertEquals(1, session.deactivationCount.get())
        assertTrue(lifecycle.isActive)
    }

    @Test
    fun testConcurrentActivationRequestsShareOneSystemActivation() = runBlocking {
        val session = FakeAudioSession(suspendsActivation = true)
        val lifecycle = PlaybackAudioSessionLifecycle(session)
        val first = async(Dispatchers.Default) { lifecycle.activateIfNeeded(hasAudio = true) }
        while (!session.isActivationSuspended.get()) yield()
        val second = async(Dispatchers.Default) { lifecycle.activateIfNeeded(hasAudio = true) }
        Thread.sleep(20)
        session.finishActivation()
        first.await()
        second.await()
        assertEquals(1, session.activationCount.get())
        assertTrue(lifecycle.isActive)
    }

    @Test
    fun testDeactivationWaitsForPendingActivation() = runBlocking {
        val session = FakeAudioSession(suspendsActivation = true)
        val lifecycle = PlaybackAudioSessionLifecycle(session)
        val activation = async(Dispatchers.Default) { lifecycle.activateIfNeeded(hasAudio = true) }
        while (!session.isActivationSuspended.get()) yield()
        val deactivation = async(Dispatchers.Default) { lifecycle.deactivate() }
        Thread.sleep(20)
        assertEquals(0, session.deactivationCount.get())
        session.finishActivation()
        activation.await()
        deactivation.await()
        assertEquals(1, session.activationCount.get())
        assertEquals(1, session.deactivationCount.get())
        assertFalse(lifecycle.isActive)
    }

    @Test
    fun testFileAddedToMediaLibraryResolvesToTheOriginalPlaybackSource() {
        val root = Files.createTempDirectory("enchron_lib_resolve").toFile()
        try {
            val source = File(root, "original.mp4")
            source.writeBytes(byteArrayOf(0x00, 0x01, 0x02))
            val libraryFile = File(root, "library.json")
            val controller = LibraryController(libraryFile = libraryFile)
            val added = controller.addFile(sourceId = "", path = source.path)
            assertTrue(added)
            val reloaded = LibraryController(libraryFile = libraryFile)
            val ref = reloaded.state.value.references.first()
            assertEquals(source.canonicalPath, File(ref.path).canonicalPath)
            assertEquals(source.name, ref.name)
            assertNull(reloaded.state.value.errorMessage)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun testOpenFailureKeepsPlayerVisibleForRetry() {
        val runtime = UnmetCapabilityRuntimeCoordinator()
        runtime.prepareForPlayback(displayName = "Missing Video")
        runtime.onFailureStatus("File not found")
        assertTrue(runtime.isFailed)
        assertEquals(AppSingleSlotIssue.MediaOpeningFailed, runtime.userVisibleIssue)
        assertTrue(runtime.hasActivePlaybackRequest)
        assertEquals("Missing Video", runtime.currentDisplayName)
    }

    @Test
    fun testWaitingForStopAfterOpenFailureClearsThePlaybackProjection() {
        val runtime = UnmetCapabilityRuntimeCoordinator()
        runtime.prepareForPlayback(displayName = "Missing Video")
        runtime.onFailureStatus("File not found")
        assertTrue(runtime.hasActivePlaybackRequest)
        runtime.stopPlaybackAndClearProjection()
        assertFalse(runtime.hasActivePlaybackRequest)
        assertNull(runtime.currentDisplayName)
        assertNull(runtime.activeSessionId)
        assertNull(runtime.userVisibleIssue)
        assertFalse(runtime.isFailed)
    }

    @Test
    fun testPlaybackCoreDimensionSeparatorsProduceTheSameResolution() {
        val ascii = PlaybackResolutionParser.parseResolution("3840x2160")
        assertEquals(ParsedVideoResolution(3840, 2160), ascii)
        assertEquals(ascii, PlaybackResolutionParser.parseResolution("3840×2160"))
        assertNull(PlaybackResolutionParser.parseResolution("unknown"))
    }

    @Test
    fun testAcceptedCoreFormatRevisionIsObservableSessionIdentityOnly() {
        val tracker = AcceptedFormatRevisionTracker()
        tracker.resetForNewRequest()
        assertNull(tracker.effectiveVideoFormatRevision)
        tracker.onAcceptedVideoFormatRevisionChange(7L)
        assertEquals(7L, tracker.effectiveVideoFormatRevision)
        tracker.onAcceptedVideoFormatRevisionChange(8L)
        assertEquals(8L, tracker.effectiveVideoFormatRevision)
        tracker.onAcceptedVideoFormatRevisionChange(7L)
        assertEquals(8L, tracker.effectiveVideoFormatRevision)
        assertEquals(0L, tracker.videoComponentRevision)
        tracker.resetForNewRequest()
        assertNull(tracker.effectiveVideoFormatRevision)
    }

    @Test
    fun navigationLifecycle() {
        val dir = Files.createTempDirectory("enchron_emby_nav").toFile()
        try {
            val controller = MediaServerController(
                credentialStore = InMemoryCredentialStore(),
                serversFile = File(dir, "servers.json")
            )
            val cfg = MediaServerConfig(
                id = "srv-1",
                kind = MediaServerKind.EMBY,
                displayName = "Emby Test",
                baseUrl = "http://127.0.0.1:8096",
                userId = "u1"
            )
            controller.addOrUpdateServer(cfg, accessToken = "tok", userId = "u1")
            val item = MediaServerItem(
                id = "selected-movie",
                serverId = "srv-1",
                serverKind = MediaServerKind.EMBY,
                title = "selected-movie",
                kind = MediaServerItemKind.MOVIE
            )
            controller.selectLibrary("movies")
            controller.openItemDetail(item)
            assertEquals("movies", controller.state.value.selectedLibraryId)
            assertEquals("selected-movie", controller.state.value.selectedItemDetail?.id)

            controller.selectLibrary("movies")
            assertEquals("movies", controller.state.value.selectedLibraryId)
            assertNull(controller.state.value.selectedItemDetail)

            controller.openItemDetail(item)
            controller.resetCleanState()
            assertNull(controller.state.value.selectedServerId)
            assertNull(controller.state.value.selectedLibraryId)
            assertNull(controller.state.value.selectedItemDetail)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun routedRangesCarryToken() {
        val recordedHeaders = CopyOnWriteArrayList<String>()
        val recordedTokens = CopyOnWriteArrayList<String>()
        val payload = "0123456789".toByteArray(Charsets.UTF_8)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                recordedHeaders.add(range)
                recordedTokens.add(request.getHeader("X-Emby-Token").orEmpty())
                val bounds = range.removePrefix("bytes=").split("-")
                val start = bounds[0].toInt()
                val end = minOf(bounds[1].toInt(), payload.size - 1)
                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val cfg = MediaServerConfig("s1", MediaServerKind.EMBY, "Emby", baseUrl, userId = "u1")
            val client = MediaBrowserClient(cfg, accessToken = "fresh-token", customClient = OkHttpClient())
            val version = MediaServerVersion(
                id = "v1",
                name = "Direct",
                container = "mkv",
                sizeBytes = 10L,
                bitrate = 1000L,
                supportsDirectPlay = true,
                streamUrl = client.buildDirectPlayStreamUrl("movie", "v1")
            )
            val source = client.openStreamByteSource(version)
            source.use { bs ->
                assertEquals(10L, bs.declaredLength)
                val b1 = ByteArray(4)
                assertEquals(4, bs.readAt(2L, b1, 0, 4))
                assertEquals("2345", String(b1, Charsets.UTF_8))

                val b2 = ByteArray(3)
                assertEquals(3, bs.readAt(7L, b2, 0, 3))
                assertEquals("789", String(b2, Charsets.UTF_8))

                val b3 = ByteArray(4)
                assertEquals(4, bs.readAt(6L, b3, 0, 4))
                assertEquals("6789", String(b3, Charsets.UTF_8))
            }
            assertEquals(listOf("bytes=2-5", "bytes=7-9", "bytes=6-9"), recordedHeaders.toList())
            assertTrue(recordedTokens.all { it == "fresh-token" })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun lengthRecovery() {
        val payload = "0123456789".toByteArray(Charsets.UTF_8)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                val bounds = range.removePrefix("bytes=").split("-")
                val start = bounds[0].toInt()
                val reqEnd = bounds[1].toInt()
                if (start >= payload.size) {
                    return MockResponse()
                        .setResponseCode(416)
                        .setHeader("Content-Range", "bytes */${payload.size}")
                }
                val end = minOf(reqEnd, payload.size - 1)
                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        try {
            val url = server.url("/Videos/movie/stream.mkv").toString()
            val staleSource = HttpRangeByteSource("emby:stale", url, OkHttpClient(), knownLength = 12L)
            staleSource.use { bs ->
                val oob = ByteArray(1)
                assertEquals(0, bs.readAt(10L, oob, 0, 1))
                val tail = ByteArray(4)
                val n = bs.readAt(8L, tail, 0, 4)
                assertEquals(2, n)
                assertEquals("89", String(tail, 0, n, Charsets.UTF_8))
            }
            val unknownSource = HttpRangeByteSource("emby:unknown", url, OkHttpClient(), knownLength = null)
            unknownSource.use { bs ->
                val tail = ByteArray(4)
                val n = bs.readAt(8L, tail, 0, 4)
                assertEquals(2, n)
                assertEquals("89", String(tail, 0, n, Charsets.UTF_8))
                assertEquals(10L, bs.declaredLength)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testAuthenticatesOverCleartextHTTPToARoutableIPAddress() {
        val routableHost = "203.0.113.42"
        assertEquals(RemoteAddressScope.PUBLIC_INTERNET, RemoteAddressScope.classify(routableHost))
        val policy = CleartextExposurePolicy()
        assertEquals(CleartextDecision.AskBeforeSending(routableHost), policy.decision("http", routableHost))
        policy.acknowledge(routableHost)
        assertEquals(CleartextDecision.Proceed, policy.decision("http", routableHost))

        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody("""{"AccessToken":"tok-cleartext","ServerId":"srv-pub","User":{"Id":"u-pub"}}""")
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val cfg = MediaServerConfig("s-clear", MediaServerKind.EMBY, "Public Emby", baseUrl)
            val client = MediaBrowserClient(cfg, cleartextPolicy = policy)
            val session = client.authenticateByName("alice", "secret")
            assertEquals("tok-cleartext", session.accessToken)
            assertEquals("u-pub", session.userId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testApprovedSelfSignedCertificateAlsoCarriesTheMediaBytes() {
        val dir = Files.createTempDirectory("enchron_tls_emby").toFile()
        val keystoreFile = File(dir, "server.p12")
        val password = "changeit"
        val process = ProcessBuilder(
            "keytool", "-genkeypair", "-alias", "server",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=localhost,O=EnchronTest",
            "-ext", "SAN=DNS:localhost,IP:127.0.0.1",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", password, "-keypass", password
        ).redirectErrorStream(true).start()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode)

        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystoreFile).use { ks.load(it, password.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password.toCharArray())
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(kmf.keyManagers, null, SecureRandom())

        val mediaPayload = ByteArray(2048) { (it % 251).toByte() }
        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.contains("/Users/AuthenticateByName") -> MockResponse().setBody(
                        """{"AccessToken":"tls-tok","ServerId":"tls-srv","User":{"Id":"u1"}}"""
                    )
                    p.contains("/Videos/") -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-1023/${mediaPayload.size}")
                        .setBody(okio.Buffer().write(mediaPayload, 0, 1024))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val approvedHosts = mutableListOf<String>()
            val trustPolicy = ServerTrustPolicy(
                pinStore = CertificatePinStore(File(dir, "pins.json")),
                onApprovalRequested = { host, _ ->
                    approvedHosts.add(host)
                    true
                }
            )
            val baseUrl = server.url("/").toString().trimEnd('/')
            val cfg = MediaServerConfig("s-tls", MediaServerKind.EMBY, "TLS Emby", baseUrl, userId = "u1")
            val authSession = trustPolicy.withApprovalWindow {
                MediaBrowserClient(cfg, trustPolicy = trustPolicy).authenticateByName("user", "pass")
            }
            assertEquals("tls-tok", authSession.accessToken)
            assertTrue(approvedHosts.isNotEmpty())

            val authedClient = MediaBrowserClient(cfg, accessToken = authSession.accessToken, trustPolicy = trustPolicy)
            val version = MediaServerVersion(
                id = "v1",
                name = "Direct",
                container = "mp4",
                sizeBytes = mediaPayload.size.toLong(),
                bitrate = 1000L,
                supportsDirectPlay = true,
                streamUrl = authedClient.buildDirectPlayStreamUrl("m1", "v1")
            )
            val bytes = ByteArray(1024)
            val read = authedClient.openStreamByteSource(version).use { bs ->
                bs.readAt(0L, bytes, 0, 1024)
            }
            assertEquals(1024, read)
            assertEquals(mediaPayload[0], bytes[0])
            assertEquals(mediaPayload[1023], bytes[1023])
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun testAuthenticatedServerListsAndReadsMedia() {
        val sampleBytes = ByteArray(2048) { ((it * 7) % 256).toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val auth = request.getHeader("Authorization").orEmpty()
                if (!auth.startsWith("Basic ")) {
                    return MockResponse().setResponseCode(401)
                }
                return when (request.method) {
                    "PROPFIND" -> MockResponse()
                        .setResponseCode(207)
                        .setBody(
                            """<?xml version="1.0" encoding="utf-8"?>
                            <D:multistatus xmlns:D="DAV:">
                              <D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
                              <D:response><D:href>/dav/clip.mkv</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>${sampleBytes.size}</D:getcontentlength></D:prop></D:propstat></D:response>
                            </D:multistatus>"""
                        )
                    "GET" -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-1023/${sampleBytes.size}")
                        .setBody(okio.Buffer().write(sampleBytes, 0, 1024))
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/dav/").toString()
            val adapter = WebDavDataSourceAdapter(
                sourceId = "wd-1",
                baseUrl = baseUrl,
                username = "viewer",
                password = "secret",
                customClient = OkHttpClient()
            )
            val entries = adapter.listDirectory("")
            assertEquals(1, entries.size)
            assertEquals("clip.mkv", entries.first().name)
            val buf = ByteArray(1024)
            val read = adapter.openByteSource(entries.first().path, entries.first().sizeBytes).use { bs ->
                bs.readAt(0L, buf, 0, 1024)
            }
            assertEquals(1024, read)
            assertEquals(sampleBytes[0], buf[0])
            assertEquals(sampleBytes[1023], buf[1023])
        } finally {
            server.shutdown()
        }
    }
}
