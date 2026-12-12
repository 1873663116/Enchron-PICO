package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackMediaMetadata
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlaybackUiSliceAndStorePrewarmTest {

    @Test
    fun playbackHighFrequencyTicksDoNotChangeContainerSurfaceOrChromeSlices() {
        val basePipeline = PlaybackPipelineSnapshot(
            epoch = 1L,
            status = PlaybackPipelineStatus.RUNNING,
            positionUs = 1_000_000L,
            durationUs = 120_000_000L,
            audioClockUs = 1_000_000L,
            displayedPtsUs = 1_000_000L,
            decodedVideoFrames = 1L,
            droppedVideoFrames = 0L,
            deliveryLagMs = 2L,
            readVideoPackets = 30L,
            queuedVideoPackets = 12L,
            surfaceOwner = SurfaceOwnerKind.WINDOW,
            metadata = PlaybackMediaMetadata(width = 3840, height = 2160, fps = 60.0, videoCodec = "hevc"),
            pictureFormat = VideoPictureFormat()
        )
        val baseState = PlaybackUiState(
            isActive = true,
            presentation = PlaybackPresentation.WINDOW,
            settledPresentation = PlaybackPresentation.WINDOW,
            controlsVisible = false,
            pipeline = basePipeline
        )

        val windowContainer0 = baseState.toPlayerWindowContainerSlice()
        val stageContainer0 = baseState.toStageContainerSlice()
        val videoSurface0 = baseState.toWindowVideoSurfaceState()
        val chrome0 = baseState.structuralChromeSlice()

        for (step in 2..60) {
            val ticked = baseState.copy(
                pipeline = basePipeline.copy(
                    epoch = step.toLong(),
                    positionUs = 1_000_000L + step * 100_000L,
                    audioClockUs = 1_000_000L + step * 100_000L + 1_500L,
                    displayedPtsUs = 1_000_000L + step * 100_000L,
                    activeSubtitleChangeId = step.toLong(),
                    decodedVideoFrames = step * 6L,
                    droppedVideoFrames = (step % 2).toLong(),
                    deliveryLagMs = (step % 7).toLong(),
                    readVideoPackets = 30L + step * 8L,
                    queuedVideoPackets = (step % 16).toLong(),
                    lastVideoPacketStatus = "OK:$step",
                    lastCodecOutputCode = step,
                    isSeekInProgress = (step % 2 == 0),
                    sourceReadBytesPerSecond = 8_000_000L + step,
                    sourceReadPendingSeconds = 0.01 * step
                ),
                loadingStage = if (step % 2 == 0) PlaybackLoadingStage.SEEKING else null
            )
            assertEquals(windowContainer0, ticked.toPlayerWindowContainerSlice())
            assertEquals(stageContainer0, ticked.toStageContainerSlice())
            assertEquals(videoSurface0, ticked.toWindowVideoSurfaceState())
            assertEquals(chrome0, ticked.structuralChromeSlice())
            if (step % 2 == 0) {
                assertNotEquals(baseState.toLoadingSlice(), ticked.toLoadingSlice())
            }
            assertNotEquals(baseState.toTimelineTick(), ticked.toTimelineTick())
        }

        val controlsShownFlat = baseState.copy(controlsVisible = true)
        assertEquals(windowContainer0, controlsShownFlat.toPlayerWindowContainerSlice())
        assertEquals(stageContainer0, controlsShownFlat.toStageContainerSlice())
        assertEquals(videoSurface0, controlsShownFlat.toWindowVideoSurfaceState())
        assertNotEquals(chrome0, controlsShownFlat.structuralChromeSlice())

        val panoramicState = baseState.copy(
            playbackShortcutsEnabled = true,
            controlsVisible = false,
            pipeline = basePipeline.copy(
                pictureFormat = VideoPictureFormat(
                    projectionKind = VideoProjectionKind.EQUIRECTANGULAR360,
                    horizontalFieldOfViewDegrees = 360
                )
            )
        )
        assertFalse(panoramicState.toWindowVideoSurfaceState().dragRotationEnabled)
        assertTrue(panoramicState.copy(controlsVisible = true).toWindowVideoSurfaceState().dragRotationEnabled)

        val stageEntered = baseState.copy(
            presentation = PlaybackPresentation.DOCKED,
            settledPresentation = PlaybackPresentation.DOCKED,
            environment = CinemaEnvironmentId.TIDAL,
            appearance = EnvironmentAppearance.DARK
        )
        assertNotEquals(stageContainer0, stageEntered.toStageContainerSlice())

        val sbsState = baseState.copy(
            pipeline = basePipeline.copy(
                metadata = PlaybackMediaMetadata(width = 3840, height = 1080),
                pictureFormat = VideoPictureFormat(viewPackingKind = VideoViewPackingKind.SIDE_BY_SIDE)
            )
        )
        assertEquals(
            WindowPlaybackGeometryPolicy.resolveForUiState(sbsState),
            WindowPlaybackGeometryPolicy.resolveForContainerSlice(sbsState.toPlayerWindowContainerSlice())
        )
    }

    @Test
    fun deferredPlaybackStoresSkipConstructorDiskReadAndPreservePrePrewarmMutations() {
        val tempDir = Files.createTempDirectory("enchron_playback_stores").toFile()
        try {
            val viewingFile = File(tempDir, "viewing_state.json")
            val trackFile = File(tempDir, "track_preferences.json")
            val formatFile = File(tempDir, "format_preferences.json")

            ViewingStateStore(viewingFile).apply {
                recordProgress("movie-1", positionUs = 30_000_000L, durationUs = 120_000_000L, nowMs = 100L)
            }
            TrackPreferenceStore(trackFile).apply {
                saveAudioPreference("series-a", language = "jpn", title = "Japanese", codec = "flac", channels = 2)
            }
            FormatPreferenceStore(formatFile).apply {
                save(
                    "vr-1",
                    VideoPictureFormat(
                        projectionKind = VideoProjectionKind.VR180,
                        viewPackingKind = VideoViewPackingKind.SIDE_BY_SIDE
                    ),
                    nowMs = 200L
                )
            }

            val deferredViewing = ViewingStateStore(viewingFile, deferInitialLoad = true)
            assertTrue(deferredViewing.recordsFlow.value.isEmpty())
            deferredViewing.prewarm()
            assertEquals(30_000_000L, deferredViewing.recordsFlow.value["movie-1"]?.positionUs)

            val mutatedBeforePrewarm = ViewingStateStore(viewingFile, deferInitialLoad = true)
            mutatedBeforePrewarm.recordProgress("movie-2", positionUs = 45_000_000L, durationUs = 90_000_000L, nowMs = 300L)
            mutatedBeforePrewarm.prewarm()
            assertEquals(30_000_000L, mutatedBeforePrewarm.get("movie-1")?.positionUs)
            assertEquals(45_000_000L, mutatedBeforePrewarm.get("movie-2")?.positionUs)

            val deferredTrack = TrackPreferenceStore(trackFile, deferInitialLoad = true)
            deferredTrack.saveSubtitlePreference("series-b", language = "eng", title = "English", disabled = false)
            deferredTrack.prewarm()
            assertEquals("jpn", deferredTrack.get("series-a")?.preferredAudioLanguage)
            assertEquals("eng", deferredTrack.get("series-b")?.preferredSubtitleLanguage)

            val deferredFormat = FormatPreferenceStore(formatFile, deferInitialLoad = true)
            assertNotNull(deferredFormat.get("vr-1"))
            assertEquals(VideoProjectionKind.VR180.name, deferredFormat.get("vr-1")?.projectionKind)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun subtitleCropBoundsSkipsTransparentCanvasAndPreservesPixelWorldMapping() {
        val width = 1280
        val height = 720
        val empty = ByteArray(width * height * 4)
        assertEquals(null, computeSubtitleCropBounds(empty, width, height))

        val populated = ByteArray(width * height * 4)
        for (y in 620..660) {
            for (x in 340..939) {
                val base = (y * width + x) * 4
                populated[base] = 0xEE.toByte()
                populated[base + 1] = 0xF0.toByte()
                populated[base + 2] = 0xFF.toByte()
                populated[base + 3] = 0xFF.toByte()
            }
        }
        val bounds = computeSubtitleCropBounds(populated, width, height, padPx = 2)
        assertNotNull(bounds)
        val nonNullBounds = bounds!!
        assertEquals(338, nonNullBounds.x0)
        assertEquals(618, nonNullBounds.y0)
        assertEquals(942, nonNullBounds.x1)
        assertEquals(663, nonNullBounds.y1)
        assertEquals(0.0f, nonNullBounds.offsetNormX, 1e-6f)
        assertEquals(0.5f - ((618 + 663) * 0.5f / 720f), nonNullBounds.offsetNormY, 1e-6f)

        val cropped = extractCroppedSubtitleBytes(populated, nonNullBounds)
        assertEquals(nonNullBounds.cropWidth * nonNullBounds.cropHeight * 4, cropped.size)
        val padBase = 0
        assertEquals(0, cropped[padBase + 3].toInt() and 0xFF)
        val innerRow = 2
        val innerCol = 2
        val innerOffset = (innerRow * nonNullBounds.cropWidth + innerCol) * 4
        assertEquals(0xEE, cropped[innerOffset].toInt() and 0xFF)
        assertEquals(0xFF, cropped[innerOffset + 3].toInt() and 0xFF)
    }

    @Test
    fun productLifecyclePreservesPlayingDuringStarvationAndSeekFlushing() {
        val openingState = PlaybackUiState(
            isActive = true,
            pipeline = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.PREPARING,
                isOpening = true,
                decodedVideoFrames = 0L
            )
        )
        assertEquals(PlaybackProductLifecycle.LOADING, openingState.productLifecycle)

        val starvedPlaying = PlaybackUiState(
            isActive = true,
            pipeline = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.STARVED,
                isOpening = false,
                isStarved = true,
                decodedVideoFrames = 45L
            )
        )
        assertEquals(PlaybackProductLifecycle.PLAYING, starvedPlaying.productLifecycle)

        val flushingPlaying = PlaybackUiState(
            isActive = true,
            pipeline = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.FLUSHING,
                isOpening = false,
                isSeekInProgress = true,
                decodedVideoFrames = 45L
            )
        )
        assertEquals(PlaybackProductLifecycle.PLAYING, flushingPlaying.productLifecycle)
        assertEquals(
            PlaybackAfterSeekIntent.PRESERVE_CURRENT_PLAYBACK_INTENT,
            PlaybackSeekPolicy.intent(
                event = PlaybackSeekEvent.PROGRESS_BAR,
                lifecycle = starvedPlaying.productLifecycle,
                targetBoundary = PlaybackSeekTargetBoundary.BEFORE_END
            )
        )
    }
}
