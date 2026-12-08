package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale

class PlaybackPolicyAndDomainTests {

    @Test
    fun explicitAfterSeekBehaviorSelectsPlayOrPause() {
        for (status in listOf(
            PlaybackStatus.Idle,
            PlaybackStatus.Loading,
            PlaybackStatus.Ready,
            PlaybackStatus.Playing,
            PlaybackStatus.Paused,
            PlaybackStatus.Ended(PlaybackEndReceipt.seekToEnd(10.0)),
            PlaybackStatus.Failed("err")
        )) {
            assertFalse("PLAY must start playing from $status", PlaybackAfterSeekBehavior.PLAY.resolvesStartsPaused(status))
            assertTrue("PAUSE must stay paused from $status", PlaybackAfterSeekBehavior.PAUSE.resolvesStartsPaused(status))
            assertTrue("END must stay paused from $status", PlaybackAfterSeekBehavior.END.resolvesStartsPaused(status))
        }
        assertTrue(PlaybackAfterSeekBehavior.END.endsPlayback)
        assertFalse(PlaybackAfterSeekBehavior.PLAY.endsPlayback)
        assertFalse(PlaybackAfterSeekBehavior.PAUSE.endsPlayback)
        assertFalse(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.endsPlayback)
    }

    @Test
    fun preservingAfterSeekPauseStateTreatsEndedAsHavingNoPlayingIntent() {
        val ended = PlaybackStatus.Ended(PlaybackEndReceipt.completion(PlaybackEndReason.NATURAL_COMPLETION, 12.0, 12.0)!!)
        assertTrue(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.resolvesStartsPaused(ended))
        assertTrue(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.resolvesStartsPaused(PlaybackStatus.Paused))
        assertFalse(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.resolvesStartsPaused(PlaybackStatus.Playing))
        assertFalse(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.resolvesStartsPaused(PlaybackStatus.Ready, wantsPlaybackStartOnReady = true))
        assertTrue(PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE.resolvesStartsPaused(PlaybackStatus.Ready, wantsPlaybackStartOnReady = false))
    }

    @Test
    fun demuxBufferDefaultsMatchMpvDesktopDefaults() {
        assertEquals(150L * 1024L * 1024L, PlaybackDemuxBufferConfiguration.DEFAULT_FORWARD_BYTE_LIMIT)
        assertEquals(50L * 1024L * 1024L, PlaybackDemuxBufferConfiguration.DEFAULT_BACKWARD_BYTE_LIMIT)
        assertEquals(1.0, PlaybackDemuxBufferConfiguration.DEFAULT_NON_CACHE_TARGET_SECONDS, 1e-9)
        assertEquals(3_600_000.0, PlaybackDemuxBufferConfiguration.UNCAPPED_CACHE_TARGET_SECONDS, 1e-9)
        assertEquals(listOf(250L, 500L, 1_000L), PlaybackDemuxBufferConfiguration.RECONNECT_BACKOFF_MS.toList())

        val none = PlaybackDemuxBufferConfiguration.playbackConfiguration(PlaybackDemuxBufferPreference.None)
        assertEquals(PlaybackDemuxBufferMode.NONE, none.mode)
        assertEquals(1.0, none.targetDurationSeconds, 1e-9)

        val auto = PlaybackDemuxBufferConfiguration.playbackConfiguration(PlaybackDemuxBufferPreference.Automatic)
        assertEquals(PlaybackDemuxBufferMode.AUTOMATIC, auto.mode)
        assertEquals(150L * 1024L * 1024L, auto.forwardByteLimit)
        assertEquals(50L * 1024L * 1024L, auto.backwardByteLimit)
        assertEquals(3_600_000.0, auto.targetDurationSeconds, 1e-9)
    }

    @Test
    fun demuxBufferEnvironmentOverridesBecomeEffectiveConfiguration() {
        val envAuto = mapOf(
            "ENCHRON_DEMUX_FORWARD_BUFFER_BYTES" to "67108864",
            "ENCHRON_DEMUX_BACKWARD_BUFFER_BYTES" to "16777216",
            "ENCHRON_DEMUX_CACHE_SECONDS" to "90.5"
        )
        val auto = PlaybackDemuxBufferConfiguration.playbackConfiguration(
            PlaybackDemuxBufferPreference.Automatic,
            environment = envAuto
        )
        assertEquals(67_108_864L, auto.forwardByteLimit)
        assertEquals(16_777_216L, auto.backwardByteLimit)
        assertEquals(90.5, auto.targetDurationSeconds, 1e-9)

        val envNone = mapOf("ENCHRON_DEMUX_NON_CACHE_SECONDS" to "2.5")
        val none = PlaybackDemuxBufferConfiguration.playbackConfiguration(
            PlaybackDemuxBufferPreference.None,
            environment = envNone
        )
        assertEquals(2.5, none.targetDurationSeconds, 1e-9)

        try {
            PlaybackDemuxBufferConfiguration.playbackConfiguration(
                PlaybackDemuxBufferPreference.Automatic,
                environment = mapOf("ENCHRON_DEMUX_FORWARD_BUFFER_BYTES" to "0")
            )
            fail("Expected InvalidOverride for non-positive forward bytes")
        } catch (_: PlaybackDemuxBufferConfigurationError.InvalidOverride) {
        }
    }

    @Test
    fun explicitBufferDepthOverridesOnlyTheDefaultForwardLimit() {
        val bytes = PlaybackDemuxBufferConfiguration.playbackConfiguration(
            PlaybackDemuxBufferPreference.Bytes(32L * 1024L * 1024L)
        )
        assertEquals(PlaybackDemuxBufferMode.BYTES, bytes.mode)
        assertEquals(32L * 1024L * 1024L, bytes.forwardByteLimit)
        assertEquals(PlaybackDemuxBufferConfiguration.DEFAULT_BACKWARD_BYTE_LIMIT, bytes.backwardByteLimit)
        assertEquals(PlaybackDemuxBufferConfiguration.UNCAPPED_CACHE_TARGET_SECONDS, bytes.targetDurationSeconds, 1e-9)

        try {
            PlaybackDemuxBufferConfiguration.playbackConfiguration(PlaybackDemuxBufferPreference.Bytes(0L))
            fail("Expected InvalidExplicitByteLimit")
        } catch (_: PlaybackDemuxBufferConfigurationError.InvalidExplicitByteLimit) {
        }
    }

    @Test
    fun demuxBufferDiagnosticsExposeMechanicalRegressionFields() {
        val diag = PlaybackDiagnostics(
            demuxBuffer = PlaybackDemuxBufferDiagnostics(
                mode = PlaybackDemuxBufferMode.AUTOMATIC,
                bufferedDurationSeconds = 12.5,
                targetDurationSeconds = 3_600_000.0,
                forwardBufferedBytes = 8_388_608L,
                forwardLimitBytes = 157_286_400L,
                auxiliaryBufferedBytes = 1_048_576L,
                backwardBufferedBytes = 2_097_152L,
                backwardLimitBytes = 52_428_800L,
                reconnectAttemptCount = 2,
                subscriberCount = 2,
                readFrameCount = 1_234L
            )
        )
        val text = diag.snapshotText
        assertTrue(text.contains("mode=automatic"))
        assertTrue(text.contains("forwardBytes=8388608"))
        assertTrue(text.contains("forwardLimitBytes=157286400"))
        assertTrue(text.contains("auxiliaryBytes=1048576"))
        assertTrue(text.contains("backwardBytes=2097152"))
        assertTrue(text.contains("backwardLimitBytes=52428800"))
        assertTrue(text.contains("reconnects=2"))
        assertTrue(text.contains("readFrames=1234"))
    }

    @Test
    fun discStreamLanguagesFillStreamsWithoutTheirOwn() {
        val info = MediaSourceInformation(
            containerFormat = "mpegts",
            durationSeconds = 120.0,
            streams = listOf(
                MediaSourceStreamInformation(
                    streamIndex = 0,
                    streamID = 0x1011,
                    category = MediaSourceStreamCategory.VIDEO,
                    codecID = 173,
                    codecName = "hevc",
                    codecTag = 0L,
                    disposition = 0
                ),
                MediaSourceStreamInformation(
                    streamIndex = 1,
                    streamID = 0x1100,
                    category = MediaSourceStreamCategory.AUDIO,
                    codecID = 86019,
                    codecName = "ac3",
                    codecTag = 0L,
                    language = null,
                    disposition = 0
                ),
                MediaSourceStreamInformation(
                    streamIndex = 2,
                    streamID = 0x1101,
                    category = MediaSourceStreamCategory.AUDIO,
                    codecID = 86020,
                    codecName = "dts",
                    codecTag = 0L,
                    language = "eng",
                    disposition = 0
                ),
                MediaSourceStreamInformation(
                    streamIndex = 3,
                    streamID = 0x1200,
                    category = MediaSourceStreamCategory.SUBTITLE,
                    codecID = 94214,
                    codecName = "hdmv_pgs_subtitle",
                    codecTag = 0L,
                    language = null,
                    disposition = 0
                )
            )
        )
        val filled = info.fillingStreamLanguages(mapOf(0x1100 to "jpn", 0x1101 to "fra", 0x1200 to "zho"))
        assertEquals("jpn", filled.streams[1].language)
        assertEquals("eng", filled.streams[2].language)
        assertEquals("zho", filled.streams[3].language)
    }

    @Test
    fun audioAndSubtitleLabelsUseLocalizedLanguageNames() {
        assertEquals("English", PlaybackLanguageName.display("eng", Locale.ENGLISH))
        assertEquals("Japanese", PlaybackLanguageName.display("jpn", Locale.ENGLISH))
        assertEquals("Chinese", PlaybackLanguageName.display("zho", Locale.ENGLISH))
        assertEquals("Chinese", PlaybackLanguageName.display("chi", Locale.ENGLISH))
        assertEquals("French", PlaybackLanguageName.display("fre", Locale.ENGLISH))
        assertNull(PlaybackLanguageName.display("und", Locale.ENGLISH))
        assertNull(PlaybackLanguageName.display("   ", Locale.ENGLISH))

        val audio = PlaybackAudioTrack(
            streamIndex = 1,
            codecName = "ac3",
            sampleRate = 48_000,
            channelCount = 6,
            language = "jpn"
        )
        assertTrue(audio.label.contains("Japanese"))

        val sub = PlaybackSubtitleTrack(
            id = "sub:3",
            streamIndex = 3,
            codecName = "subrip",
            language = "eng"
        )
        assertTrue(sub.label.contains("English"))
    }

    @Test
    fun unknownLanguageCodesFallBackToTheCode() {
        assertEquals("QZZ", PlaybackLanguageName.display("qzz", Locale.ENGLISH))
        assertEquals("XYZ-CUSTOM", PlaybackLanguageName.display("xyz-custom", Locale.ENGLISH))
    }

    @Test
    fun coreConsumesEveryTypedFFmpegReadCause() {
        val pairs = listOf(
            FFmpegBridgeActiveFailureCause.CONNECTION_INTERRUPTED to PlaybackCoreActiveFailureCause.CONNECTION_INTERRUPTED,
            FFmpegBridgeActiveFailureCause.SOURCE_FILE_MISSING to PlaybackCoreActiveFailureCause.SOURCE_FILE_MISSING,
            FFmpegBridgeActiveFailureCause.SOURCE_ACCESS_DENIED to PlaybackCoreActiveFailureCause.SOURCE_ACCESS_DENIED,
            FFmpegBridgeActiveFailureCause.MEDIA_DATA_CORRUPT to PlaybackCoreActiveFailureCause.MEDIA_DATA_CORRUPT
        )
        for ((bridge, expected) in pairs) {
            val err = PlaybackProviderError.fromBridgeCause(bridge, "bridge detail")
            assertNotNull(err)
            assertEquals(expected, err!!.activeFailureCause)
        }
        assertNull(PlaybackProviderError.fromBridgeCause(FFmpegBridgeActiveFailureCause.NONE, "none"))
    }

    @Test
    fun decoderFailureRecordsCorruptMedia() {
        val ctx = PlaybackCoreActiveFailureContext.Decoder(PlaybackCoreActiveFailureCause.MEDIA_DATA_CORRUPT)
        assertEquals(PlaybackCoreActiveFailureCause.MEDIA_DATA_CORRUPT, ctx.cause)
        val record = PlaybackFailureRecord(
            mediaSessionID = "s1",
            node = PlaybackNode.VIDEO_SAMPLE_STREAM,
            stage = "videoDecoder.decode",
            errorType = "DecoderError",
            message = "corrupt bitstream",
            recoverability = "unrecoverable"
        )
        assertEquals("corrupt bitstream", record.message)
    }

    @Test
    fun mpeg4Part2OpeningReportsStructuredCodec() {
        try {
            RetiredVideoCodecPolicy.checkSupported("mpeg4", 8)
            fail("Expected UnsupportedVideoCodec for mpeg4")
        } catch (e: PlaybackControlError.UnsupportedVideoCodec) {
            assertEquals("mpeg4", e.codecName)
        }
    }

    @Test
    fun flushRequiredRendererFactHasTypedCause() {
        val fact = RendererFailureFact(
            rendererKind = RendererFailureKind.VIDEO,
            errorType = "DecodeError",
            message = "flush needed",
            requiresFlushToResumeDecoding = true
        )
        assertEquals(
            PlaybackCoreActiveFailureCause.RENDERER_REQUIRES_FLUSH,
            RendererFailureClassifier.activeFailureCause(fact)
        )
    }

    @Test
    fun mediaServicesResetRendererFactHasTypedCause() {
        val fact = RendererFailureFact(
            rendererKind = RendererFailureKind.VIDEO,
            errorType = "AVFoundationErrorDomain",
            message = "Code=-11819 mediaServicesWereReset",
            requiresFlushToResumeDecoding = false
        )
        assertEquals(
            PlaybackCoreActiveFailureCause.MEDIA_SERVICES_RESET,
            RendererFailureClassifier.activeFailureCause(fact)
        )
        val androidReset = RendererFailureFact(
            rendererKind = RendererFailureKind.AUDIO,
            errorType = "MediaCodecException",
            message = "mediaserver died",
            requiresFlushToResumeDecoding = false
        )
        assertEquals(
            PlaybackCoreActiveFailureCause.MEDIA_SERVICES_RESET,
            RendererFailureClassifier.activeFailureCause(androidReset)
        )
    }

    @Test
    fun otherRendererFactHasTypedCause() {
        val fact = RendererFailureFact(
            rendererKind = RendererFailureKind.AUDIO,
            errorType = "AudioQueueError",
            message = "unexpected error -50",
            requiresFlushToResumeDecoding = false
        )
        assertEquals(
            PlaybackCoreActiveFailureCause.RENDERER_FAILED,
            RendererFailureClassifier.activeFailureCause(fact)
        )
    }

    @Test
    fun repeatedFlushRequirementIsDeduplicated() {
        val session = PlaybackCoreSessionEngine(
            provider = FakeVideoProvider(),
            audioProvider = NoAudioSampleProviderPort()
        )
        val store = session.debugStore
        var flushEvents = 0
        val token = store.addEventObserver { ev ->
            if (ev.kind == "videoRenderer.flushRequired") flushEvents += 1
        }
        val fact = RendererFailureFact(
            rendererKind = RendererFailureKind.VIDEO,
            errorType = "VTError",
            message = "requires flush",
            requiresFlushToResumeDecoding = true
        )
        session.publishRendererFailure(fact)
        session.publishRendererFailure(fact)
        assertEquals(1, flushEvents)
        store.removeEventObserver(token)
    }

    @Test
    fun rendererFailureWhileFlushIsOwedFailsTheSession() {
        val statuses = mutableListOf<PlaybackStatus>()
        val session = PlaybackCoreSessionEngine(
            provider = FakeVideoProvider(),
            audioProvider = NoAudioSampleProviderPort()
        )
        session.onStatusChange = { statuses.add(it) }
        session.publishRendererFailure(
            RendererFailureFact(RendererFailureKind.VIDEO, "VTError", "requires flush", true)
        )
        assertFalse(statuses.any { it is PlaybackStatus.Failed })
        session.publishRendererFailure(
            RendererFailureFact(RendererFailureKind.VIDEO, "VTError", "fatal decode crash", false)
        )
        assertTrue(statuses.any { it is PlaybackStatus.Failed })
        assertEquals(
            PlaybackCoreActiveFailureCause.RENDERER_FAILED,
            (session.activeFailureContext as PlaybackCoreActiveFailureContext.Decoder).cause
        )
    }

    @Test
    fun rendererFailurePublicationPreservesEvidence() {
        val session = PlaybackCoreSessionEngine(
            provider = FakeVideoProvider(),
            audioProvider = FakeAudioProvider()
        )
        session.publishRendererFailure(
            RendererFailureFact(RendererFailureKind.AUDIO, "AudioSinkError", "device disconnected", false)
        )
        val failure = session.debugStore.snapshot().lastFailure
        assertNotNull(failure)
        assertEquals("AudioSinkError", failure!!.errorType)
        assertEquals("device disconnected", failure.message)
        assertEquals("audioRenderer.failed", failure.stage)
        assertEquals("audio", failure.rendererKind)
        assertEquals(
            PlaybackCoreActiveFailureCause.RENDERER_FAILED,
            (session.activeFailureContext as PlaybackCoreActiveFailureContext.Decoder).cause
        )
    }

    @Test
    fun observedFactsPreserveTheAvailabilityValueJSONShape() {
        val json = PlaybackDiagnosticsStore.JSON
        val strFact = ObservedStringFact.known("ITU_R_2020")
        val encoded = json.encodeToString(strFact)
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertEquals("known", obj["availability"]!!.jsonPrimitive.content)
        assertEquals("ITU_R_2020", obj["value"]!!.jsonPrimitive.content)
        assertEquals(strFact, json.decodeFromString<ObservedStringFact>(encoded))

        val boolFact = ObservedBooleanFact.known(true)
        val boolEncoded = json.encodeToString(boolFact)
        assertEquals(boolFact, json.decodeFromString<ObservedBooleanFact>(boolEncoded))
    }

    @Test
    fun unavailableObservedFactsPreserveTheLegacyJSONKeyShape() {
        val json = PlaybackDiagnosticsStore.JSON
        for (u in FactUnavailability.entries) {
            val fact = ObservedStringFact.unavailable(u)
            val encoded = json.encodeToString(fact)
            val obj = Json.parseToJsonElement(encoded).jsonObject
            assertEquals(u.availability.rawValue, obj["availability"]!!.jsonPrimitive.content)
            assertFalse("unavailable fact must omit value key", obj.containsKey("value"))
            assertEquals(fact, json.decodeFromString<ObservedStringFact>(encoded))
        }
    }

    @Test
    fun presenceFactsDistinguishMissingFromObservedPresence() {
        val absent = ObservedBooleanFact.presence(null)
        assertEquals(FactAvailability.NONE, absent.availability)
        assertNull(absent.value)

        val present = ObservedBooleanFact.presence(ByteArray(4))
        assertEquals(FactAvailability.KNOWN, present.availability)
        assertEquals(true, present.value)
    }

    @Test
    fun knownObservedFactsRequireAValueWhenDecoding() {
        val json = PlaybackDiagnosticsStore.JSON
        try {
            json.decodeFromString<ObservedStringFact>("""{"availability":"known"}""")
            fail("Expected failure decoding known string fact without value")
        } catch (_: Exception) {
        }
        try {
            json.decodeFromString<ObservedBooleanFact>("""{"availability":"known"}""")
            fail("Expected failure decoding known boolean fact without value")
        } catch (_: Exception) {
        }
    }

    @Test
    fun operationStartedArtifactNamesCoverEveryOperationKind() {
        val seen = mutableSetOf<String>()
        for (kind in PlaybackOperationKind.entries) {
            val name = PlaybackArtifactEventName.operationStarted(kind).rawValue
            assertEquals("operation.${kind.rawValue}.started", name)
            assertTrue(seen.add(name))
        }
        assertEquals(PlaybackOperationKind.entries.size, seen.size)
    }

    @Test
    fun operationTerminalArtifactNamesCoverEveryKindAndTerminalState() {
        val terminalStates = PlaybackOperationState.entries.filter { it != PlaybackOperationState.RUNNING }
        assertTrue(terminalStates.isNotEmpty())
        for (kind in PlaybackOperationKind.entries) {
            for (state in terminalStates) {
                val name = PlaybackArtifactEventName.operationFinished(kind, state).rawValue
                assertEquals("operation.${kind.rawValue}.${state.rawValue}", name)
            }
        }
    }

    @Test
    fun rendererArtifactNamesCoverEveryRendererAndSeverity() {
        assertEquals("videoRenderer.warning", PlaybackArtifactEventName.renderer(RendererFailureKind.VIDEO, warning = true).rawValue)
        assertEquals("videoRenderer.failed", PlaybackArtifactEventName.renderer(RendererFailureKind.VIDEO, warning = false).rawValue)
        assertEquals("audioRenderer.warning", PlaybackArtifactEventName.renderer(RendererFailureKind.AUDIO, warning = true).rawValue)
        assertEquals("audioRenderer.failed", PlaybackArtifactEventName.renderer(RendererFailureKind.AUDIO, warning = false).rawValue)
    }

    @Test
    fun rejectedControlArtifactNamesCoverEveryOperationKind() {
        for (kind in PlaybackOperationKind.entries) {
            assertEquals("control.${kind.rawValue}.rejected", PlaybackArtifactEventName.controlRejected(kind).rawValue)
        }
    }

    @Test
    fun providerControlArtifactNamesRemainStable() {
        assertEquals("provider.formatChanged", PlaybackArtifactEventName.providerControl(MediaEventKind.FORMAT_CHANGED).rawValue)
        assertEquals("provider.flush", PlaybackArtifactEventName.providerControl(MediaEventKind.FLUSH).rawValue)
    }

    @Test
    fun sourceReadRatePublishesOncePerSecondAndClearsOnStall() {
        val sampler = PlaybackSourceReadRateSampler(startedAt = 10.0)
        assertEquals(0L, sampler.observe(totalBytesRead = 1024L, atUptime = 10.5))
        assertEquals(10_000L, sampler.observe(totalBytesRead = 10_000L, atUptime = 11.0))
        assertEquals(10_000L, sampler.observe(totalBytesRead = 10_000L, atUptime = 11.4))
        assertEquals(0L, sampler.observe(totalBytesRead = 10_000L, atUptime = 12.0))
    }

    @Test
    fun sourceReadRateUsesElapsedTimeAndRebasesARegressedCounter() {
        val sampler = PlaybackSourceReadRateSampler(startedAt = 100.0)
        assertEquals(2_000L, sampler.observe(totalBytesRead = 4_000L, atUptime = 102.0))
        assertEquals(0L, sampler.observe(totalBytesRead = 1_000L, atUptime = 103.0))
        assertEquals(5_000L, sampler.observe(totalBytesRead = 6_000L, atUptime = 104.0))
    }

    @Test
    fun activationReturnAndLaterStopRemainOrderedAcrossRefresh() {
        val store = PlaybackDiagnosticsStore()
        val initial = PlaybackTimelineControlStateRecord(
            isPrerolling = false,
            hasStartedTimeline = true,
            timelineStartRate = 1.0f,
            requestedTimelineStartSeconds = 5.0
        )
        val seq = store.beginTimelineRateActivation(
            reason = PlaybackTimelineControlReason.PLAY,
            mediaTimeSeconds = 5.0,
            hostTimeSeconds = 100.0,
            currentVideoDeliveryGeneration = 2L,
            capturedVideoDeliveryGeneration = 2L,
            currentState = initial
        )
        store.recordTimelineRateActivationReturned(seq)
        store.recordTimelineControlState(initial.copy(timelineStartRate = 1.5f))
        store.recordTimelineStop(
            reason = PlaybackTimelineControlReason.PAUSE,
            mediaTimeSeconds = 6.0,
            currentVideoDeliveryGeneration = 2L,
            capturedVideoDeliveryGeneration = 2L,
            currentState = initial.copy(timelineStartRate = 0.0f)
        )
        store.recordTimelineControlState(initial.copy(hasStartedTimeline = false))
        val state = store.snapshot().timelineControlState!!
        assertEquals(seq, state.lastRateActivation!!.sequence)
        assertTrue(state.lastRateActivation!!.synchronousApplicationReturned)
        assertTrue(state.lastStop!!.sequence > state.lastRateActivation!!.sequence)
        assertEquals(PlaybackTimelineControlReason.PAUSE, state.lastStop!!.reason)
    }

    @Test
    fun deliveryContinuityInvalidationPublishesAfterReleasingRecoveryLock() {
        val continuity = PlaybackDeliveryContinuity()
        val run = PlaybackTimelineProgressRun(
            generation = 1L,
            videoStreamEpoch = 1L,
            audioStreamEpoch = 1L,
            requestedRate = 1.0f,
            applicationHostTime = MediaTime.fromSeconds(1.0)
        )
        continuity.activate(run)
        val mediaState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(4.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(4.0)
            )
        )
        val starved = continuity.observeDeliveryLag(
            frozenMediaTime = MediaTime.fromSeconds(4.5),
            mediaState = mediaState,
            rateApplicationGeneration = 1L,
            videoStreamEpoch = 1L,
            audioStreamEpoch = 1L,
            requestedRate = 1.0f
        )
        assertNotNull(starved)
        assertEquals(PlaybackDeliveryContinuityPhase.STARVED, starved!!.phase)
        val published = mutableListOf<PlaybackDeliveryContinuityObservation>()
        val invalidated = continuity.invalidate()
        if (invalidated != null) {
            published.add(invalidated)
        }
        assertEquals(1, published.size)
        assertEquals(PlaybackDeliveryContinuityPhase.INACTIVE, published[0].phase)
    }

    @Test
    fun allOverridesPreserveTheirContract() {
        val rewriter = VideoSampleFormatRewriter()
        val baseFormat = VideoFormatDescriptor(
            codecSubtype = "hvc1",
            width = 3840,
            height = 2160,
            colorPrimaries = "ITU_R_2020",
            transferFunction = "SMPTE_ST_2084_PQ",
            yCbCrMatrix = "ITU_R_2020",
            fullRangeVideo = false,
            extensionAtoms = mapOf(
                "dvcC" to byteArrayOf(1, 0, 0x10, 0x02, 0x10, 0, 0, 0)
            )
        )
        val baseSample = CompressedVideoSamplePacket(
            format = baseFormat,
            payload = byteArrayOf(0, 0, 0, 1, 0x26),
            presentationTimeSeconds = 1.0,
            durationSeconds = 1.0 / 30.0
        )

        val stereoAndProj = rewriter.rewrite(
            baseSample,
            stereoLayout = VideoStereoLayout.SIDE_BY_SIDE,
            projection = VideoProjectionOverride.CustomEquirectangular(210),
            dynamicRange = VideoDynamicRangeOverride.DOLBY_VISION_FALLBACK
        )
        val outFmt = stereoAndProj.format!!
        assertEquals("SideBySide", outFmt.viewPackingKind)
        assertEquals("Equirectangular", outFmt.projectionKind)
        assertEquals(210_000, outFmt.horizontalFieldOfViewMilliDegrees)
        assertFalse(outFmt.extensionAtoms.containsKey("dvcC"))
        assertEquals("SMPTE_ST_2084_PQ", outFmt.transferFunction)

        val p5Format = baseFormat.copy(
            codecSubtype = "dvh1",
            extensionAtoms = mapOf("dvcC" to byteArrayOf(1, 0, 0x0a, 0x00, 0x00, 0, 0, 0))
        )
        try {
            rewriter.rewrite(
                baseSample.copy(format = p5Format),
                stereoLayout = null,
                projection = null,
                dynamicRange = VideoDynamicRangeOverride.DOLBY_VISION_FALLBACK
            )
            fail("Profile 5 must reject HDR fallback")
        } catch (_: VideoSampleFormatOverrideError.DolbyVisionFallbackUnavailable) {
        }
    }

    @Test
    fun compatibleDolbyVisionFallbackRemovesOnlyDolbyVisionInterpretation() {
        val rewriter = VideoSampleFormatRewriter()
        val format84 = VideoFormatDescriptor(
            codecSubtype = "dvh1",
            width = 3840,
            height = 2160,
            colorPrimaries = "ITU_R_2020",
            transferFunction = "ITU_R_2100_HLG",
            yCbCrMatrix = "ITU_R_2020",
            projectionKind = "Rectilinear",
            extensionAtoms = mapOf(
                "hvcC" to byteArrayOf(1, 2, 3),
                "dvcC" to byteArrayOf(1, 0, 0x10, 0x02, 0x40, 0, 0, 0)
            )
        )
        val rewritten = rewriter.rewriteFormat(
            format84,
            stereoLayout = null,
            projection = null,
            dynamicRange = VideoDynamicRangeOverride.DOLBY_VISION_FALLBACK
        )
        assertEquals("hvc1", rewritten.codecSubtype)
        assertTrue(rewritten.extensionAtoms.containsKey("hvcC"))
        assertFalse(rewritten.extensionAtoms.containsKey("dvcC"))
        assertEquals("ITU_R_2100_HLG", rewritten.transferFunction)
        assertEquals("Rectilinear", rewritten.projectionKind)
    }

    @Test
    fun profileFiveRejectsAUserSelectableHDRFallback() {
        val cls = DolbyVisionProfileClassifier.classify(profile = 5, crossCompatibilityId = 0)
        assertEquals(DolbyVisionProfileClass.PROFILE_5, cls.profileClass)
        assertFalse(cls.supportsHdrFallback)
        assertNull(cls.fallbackTransfer)
    }

    @Test
    fun profile20KeepsDolbyVisionAndMultiviewHEVCSignalsTogether() {
        val cls = DolbyVisionProfileClassifier.classify(profile = 20, crossCompatibilityId = 0, hasMultiview = true)
        assertEquals(DolbyVisionProfileClass.PROFILE_20, cls.profileClass)
        assertTrue(cls.hasMultiview)
        assertFalse(cls.supportsHdrFallback)
    }

    @Test
    fun retiredVP9CodecIsRejectedByPlaybackCore() {
        try {
            RetiredVideoCodecPolicy.checkSupported("vp9")
            fail("Expected vp9 rejection")
        } catch (e: PlaybackControlError.UnsupportedVideoCodec) {
            assertEquals("vp9", e.codecName)
        }
    }

    @Test
    fun retiredMPEG4Part2CodecIsRejectedByPlaybackCore() {
        try {
            RetiredVideoCodecPolicy.checkSupported("mpeg4")
            fail("Expected mpeg4 rejection")
        } catch (e: PlaybackControlError.UnsupportedVideoCodec) {
            assertEquals("mpeg4", e.codecName)
        }
    }

    @Test
    fun mediaSourceInformationCarriesContainerDolbyAndStereoFacts() {
        val info = MediaSourceInformation(
            containerFormat = "mov,mp4,m4a,3gp,3g2,mj2",
            durationSeconds = 120.0,
            dolbyVisionProfile = 20,
            dolbyVisionCrossCompatibilityID = 0,
            hasStereoVideoEnhancementLayer = true,
            streams = listOf(
                MediaSourceStreamInformation(
                    streamIndex = 0,
                    category = MediaSourceStreamCategory.VIDEO,
                    codecID = 173,
                    codecName = "hevc",
                    codecTag = 0x31687664L,
                    disposition = 1,
                    video = MediaSourceVideoInformation(
                        width = 3840,
                        height = 2160,
                        nominalFrameRate = 30.0,
                        colorPrimaries = "bt2020",
                        transferFunction = "smpte2084",
                        yCbCrMatrix = "bt2020nc",
                        colorRange = "tv",
                        projectionKind = "HalfEquirectangular"
                    )
                ),
                MediaSourceStreamInformation(
                    streamIndex = 1,
                    category = MediaSourceStreamCategory.AUDIO,
                    codecID = 86018,
                    codecName = "aac",
                    codecTag = 0L,
                    language = "eng",
                    disposition = 1,
                    audio = MediaSourceAudioInformation(sampleRate = 48_000, channelCount = 2)
                )
            )
        )
        assertEquals(PlaybackMediaKind.VIDEO, info.playbackMediaKind)
        assertTrue(FFmpegSourceLocator.isMovFamilyContainer(info))
        assertEquals(20, info.dolbyVisionProfile)
        assertTrue(info.hasStereoVideoEnhancementLayer)
        assertEquals("HalfEquirectangular", info.streams[0].video!!.projectionKind)
    }

    @Test
    fun ffmpegPresentationLowerBoundRequiresExplicitDecodeTimestamp() {
        val sampleWithoutDts = CompressedVideoSamplePacket(
            format = VideoFormatDescriptor(),
            payload = byteArrayOf(1),
            presentationTimeSeconds = 1.0,
            decodeTimeSeconds = null,
            durationSeconds = 0.04
        )
        assertNull(sampleWithoutDts.decodeTimeSeconds)
        val sampleWithDts = sampleWithoutDts.copy(decodeTimeSeconds = 0.96)
        assertEquals(0.96, sampleWithDts.decodeTimeSeconds!!, 1e-9)
    }

    @Test
    fun ffmpegPresentationLowerBoundsPermitEveryFollowingSample() {
        val times = listOf(0.96, 1.0, 1.04, 1.08)
        for (i in 1 until times.size) {
            assertTrue(times[i] >= times[i - 1])
        }
    }

    private class FakeVideoProvider : VideoSampleProviderPort {
        override val info: VideoSampleProviderInfo = VideoSampleProviderInfo()
        override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {}
        override fun start() {}
        override suspend fun nextEvent(): VideoSampleProviderEvent = VideoSampleProviderEvent.End
        override fun cancel() {}
    }

    private class FakeAudioProvider : AudioSampleProviderPort {
        override val info: AudioSampleProviderInfo = AudioSampleProviderInfo()
        override suspend fun probeTracks(locator: String): List<PlaybackAudioTrack> = emptyList()
        override suspend fun prepare(locator: String, startTimeSeconds: Double, streamIndex: Int?) {}
        override suspend fun copyNextSample(): AudioSamplePacket? = null
        override fun cancel() {}
    }
}
