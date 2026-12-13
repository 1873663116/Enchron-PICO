package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.playbackcore.PlaybackMediaMetadata
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackTrackDescriptor
import com.xiongzhipeng.enchron.playbackcore.PlaybackTrackKind
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanoramaSpinnerAndWindowGeometryTest {

    @Test
    fun panoramaGeometryPolicyPreservesPortal16By9ForVr180SideBySide() {
        val vr180SbsFormat = VideoPictureFormat(
            projectionKind = VideoProjectionKind.VR180,
            viewPackingKind = VideoViewPackingKind.SIDE_BY_SIDE,
            horizontalFieldOfViewDegrees = 180
        )
        val vr180SbsMetadata = PlaybackMediaMetadata(
            width = 8192,
            height = 4096,
            pictureFormat = vr180SbsFormat
        )
        val portalState = PlaybackUiState(
            isActive = true,
            presentation = PlaybackPresentation.PORTAL,
            settledPresentation = PlaybackPresentation.PORTAL,
            pipeline = PlaybackPipelineSnapshot(
                metadata = vr180SbsMetadata,
                pictureFormat = vr180SbsFormat
            )
        )
        val panoramaState = portalState.copy(
            presentation = PlaybackPresentation.PANORAMA,
            settledPresentation = PlaybackPresentation.PANORAMA
        )
        val returningToPortalState = panoramaState.copy(
            presentationTransition = PlaybackPresentationTransition(
                previousPresentation = PlaybackPresentation.PANORAMA,
                targetPresentation = PlaybackPresentation.PORTAL,
                previousEnvironment = EnvironmentContext.None,
                targetEnvironment = EnvironmentContext.None
            )
        )

        val portalPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(portalState)
        val panoramaPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(panoramaState)
        val returningPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(returningToPortalState)
        val containerSlicePolicy = WindowPlaybackGeometryPolicy.resolveForContainerSlice(
            panoramaState.toPlayerWindowContainerSlice()
        )

        listOf(portalPolicy, panoramaPolicy, returningPolicy, containerSlicePolicy).forEach { policy ->
            assertEquals(16f / 9f, policy.aspectRatio, 0.001f)
            assertEquals(1280f, policy.defaultWidthDp, 0.5f)
            assertEquals(720f, policy.defaultHeightDp, 0.5f)
        }
        assertEquals(
            PlaybackPresentation.PORTAL,
            PlaybackPresentation.PANORAMA.hostedWindowPresentation()
        )
        assertEquals(
            PlaybackPresentation.PORTAL,
            PlaybackPresentation.DOCKED.hostedWindowPresentation(isPanoramicContent = true)
        )
        assertEquals(
            PlaybackPresentation.WINDOW,
            PlaybackPresentation.DOCKED.hostedWindowPresentation(isPanoramicContent = false)
        )
    }

    @Test
    fun flatDockedGeometryPolicyKeepsFlatVideoAspectRatio() {
        val flat2By1Metadata = PlaybackMediaMetadata(width = 3840, height = 1920)
        val flatDockedState = PlaybackUiState(
            isActive = true,
            presentation = PlaybackPresentation.DOCKED,
            settledPresentation = PlaybackPresentation.DOCKED,
            pipeline = PlaybackPipelineSnapshot(
                metadata = flat2By1Metadata,
                pictureFormat = VideoPictureFormat()
            )
        )
        val policy = WindowPlaybackGeometryPolicy.resolveForUiState(flatDockedState)
        assertEquals(2.0f, policy.aspectRatio, 0.001f)
        assertEquals(1358f, policy.defaultWidthDp, 0.5f)
        assertEquals(679f, policy.defaultHeightDp, 0.5f)
    }

    @Test
    fun playerWindowGlassPolicyMatchesUpstreamVisibilitySemantics() {
        assertFalse(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.VIDEO_VISIBLE,
                isRevealingPlayerWindow = false,
                hasActiveSession = true,
                showsLoadingIndicator = false
            )
        )
        assertFalse(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.VIDEO_VISIBLE,
                isRevealingPlayerWindow = false,
                hasActiveSession = true,
                showsLoadingIndicator = true
            )
        )
        assertTrue(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.AUDIO_VISIBLE,
                isRevealingPlayerWindow = false,
                hasActiveSession = true,
                showsLoadingIndicator = false
            )
        )
        assertTrue(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.PLACEHOLDER,
                isRevealingPlayerWindow = false,
                hasActiveSession = true,
                showsLoadingIndicator = true
            )
        )
        assertFalse(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.PLACEHOLDER,
                isRevealingPlayerWindow = false,
                hasActiveSession = true,
                showsLoadingIndicator = false
            )
        )
        assertTrue(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.HIDDEN,
                isRevealingPlayerWindow = false,
                hasActiveSession = false,
                showsLoadingIndicator = false
            )
        )
        assertFalse(
            PlayerWindowGlassPolicy.showsGlass(
                presentationState = RuntimeVisualPresentationState.AUDIO_VISIBLE,
                isRevealingPlayerWindow = true,
                hasActiveSession = true,
                showsLoadingIndicator = true
            )
        )

        val openingVideoState = PlaybackUiState(
            isActive = true,
            loadingStage = PlaybackLoadingStage.OPENING,
            pipeline = PlaybackPipelineSnapshot(
                decodedVideoFrames = 0L,
                metadata = PlaybackMediaMetadata(width = 1920, height = 1080)
            )
        )
        assertTrue(PlayerWindowGlassPolicy.showsGlass(openingVideoState))

        val visibleVideoState = openingVideoState.copy(
            loadingStage = null,
            pipeline = openingVideoState.pipeline.copy(decodedVideoFrames = 1L)
        )
        assertFalse(PlayerWindowGlassPolicy.showsGlass(visibleVideoState))

        val revealingFromPanoramaState = openingVideoState.copy(
            presentationTransition = PlaybackPresentationTransition(
                previousPresentation = PlaybackPresentation.PANORAMA,
                targetPresentation = PlaybackPresentation.PORTAL,
                previousEnvironment = EnvironmentContext.None,
                targetEnvironment = EnvironmentContext.None
            )
        )
        assertFalse(PlayerWindowGlassPolicy.showsGlass(revealingFromPanoramaState))

        val audioOnlyState = PlaybackUiState(
            isActive = true,
            pipeline = PlaybackPipelineSnapshot(
                decodedVideoFrames = 0L,
                metadata = PlaybackMediaMetadata(
                    width = 0,
                    height = 0,
                    audioTracks = listOf(
                        PlaybackTrackDescriptor(
                            streamIndex = 0,
                            kind = PlaybackTrackKind.AUDIO,
                            codecName = "flac",
                            language = "eng",
                            title = "Stereo"
                        )
                    )
                )
            )
        )
        assertTrue(PlayerWindowGlassPolicy.showsGlass(audioOnlyState))

        val connectedExternalState = PlaybackUiState(
            isActive = true,
            externalSession = ExternalVideoSessionDescriptor(
                sessionId = "ext-1",
                title = "Desktop",
                width = 1920,
                height = 1080,
                fps = 60,
                onSurfaceReady = {},
                onSurfaceDetached = {},
                onStopRequested = {},
                isLoadingProvider = { false }
            ),
            pipeline = PlaybackPipelineSnapshot(surfaceOwner = SurfaceOwnerKind.WINDOW)
        )
        assertFalse(PlayerWindowGlassPolicy.showsGlass(connectedExternalState))
    }

    @Test
    fun panoramaLoadingSpinnerPanelAccommodatesScaledTypographyAndPillWithoutWrapping() {
        val textScale = DesignTokens.LoadingSpinner.panoramaSize.value /
            DesignTokens.LoadingSpinner.defaultSize.value
        assertEquals(6.0f, textScale, 0.001f)

        val scaledFontSizeSp = DesignTokens.LoadingSpinner.baseLabelFontSize.value * textScale
        val scaledLineHeightSp = DesignTokens.LoadingSpinner.baseLabelLineHeight.value * textScale
        assertTrue(scaledLineHeightSp >= scaledFontSizeSp * 1.25f)
        assertEquals(72.0f, scaledFontSizeSp, 0.001f)
        assertEquals(96.0f, scaledLineHeightSp, 0.001f)

        val outerHorizontalPaddingDp = DesignTokens.Spacing.md.value * 2f
        val pillHorizontalPaddingDp = DesignTokens.LoadingSpinner.labelPillPaddingH.value * textScale * 2f
        val worstCaseThroughputWidthDp = "1023.9 MB/s".length * scaledFontSizeSp * 0.62f
        val requiredWidthDp = outerHorizontalPaddingDp + pillHorizontalPaddingDp + worstCaseThroughputWidthDp
        assertTrue(
            "panoramaPanelWidth=${DesignTokens.LoadingSpinner.panoramaPanelWidth.value} must exceed requiredWidth=$requiredWidthDp",
            DesignTokens.LoadingSpinner.panoramaPanelWidth.value > requiredWidthDp
        )

        val outerVerticalPaddingDp = DesignTokens.Spacing.xs.value * 2f
        val spinnerToPillGapDp = DesignTokens.Spacing.xs.value * textScale
        val pillVerticalPaddingDp = DesignTokens.LoadingSpinner.labelPillPaddingV.value * textScale * 2f
        val twoLinePillContentDp = scaledLineHeightSp * 2f + DesignTokens.Spacing.xxs.value * textScale
        val requiredHeightDp = outerVerticalPaddingDp +
            DesignTokens.LoadingSpinner.panoramaSize.value +
            spinnerToPillGapDp +
            pillVerticalPaddingDp +
            twoLinePillContentDp
        assertTrue(
            "panoramaPanelHeight=${DesignTokens.LoadingSpinner.panoramaPanelHeight.value} must exceed requiredHeight=$requiredHeightDp",
            DesignTokens.LoadingSpinner.panoramaPanelHeight.value > requiredHeightDp
        )
    }

    @Test
    fun sampleAspectRatioComputesExpectedWindowAndPortalGeometryForAnamorphicMedia() {
        val anamorphicMetadata = PlaybackMediaMetadata(
            width = 8192,
            height = 4096,
            pixelAspectRatioNum = 1,
            pixelAspectRatioDen = 4
        )
        val monoFlatState = PlaybackUiState(
            isActive = true,
            presentation = PlaybackPresentation.WINDOW,
            settledPresentation = PlaybackPresentation.WINDOW,
            pipeline = PlaybackPipelineSnapshot(
                metadata = anamorphicMetadata,
                pictureFormat = VideoPictureFormat(
                    projectionKind = VideoProjectionKind.RECTANGULAR,
                    viewPackingKind = VideoViewPackingKind.MONO
                )
            )
        )
        val monoPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(monoFlatState)
        assertEquals(0.5f, monoPolicy.aspectRatio, 0.001f)
        assertEquals(750f, monoPolicy.defaultWidthDp, 0.5f)
        assertEquals(1500f, monoPolicy.defaultHeightDp, 0.5f)

        val tabFlatState = monoFlatState.copy(
            pipeline = monoFlatState.pipeline.copy(
                pictureFormat = VideoPictureFormat(
                    projectionKind = VideoProjectionKind.RECTANGULAR,
                    viewPackingKind = VideoViewPackingKind.TOP_AND_BOTTOM
                )
            )
        )
        val tabPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(tabFlatState)
        assertEquals(1.0f, tabPolicy.aspectRatio, 0.001f)
        assertEquals(960f, tabPolicy.defaultWidthDp, 0.5f)
        assertEquals(960f, tabPolicy.defaultHeightDp, 0.5f)
        val tabSlice = tabFlatState.toPlayerWindowContainerSlice()
        assertEquals(1, tabSlice.pixelAspectRatioNum)
        assertEquals(4, tabSlice.pixelAspectRatioDen)
        assertEquals(tabPolicy, WindowPlaybackGeometryPolicy.resolveForContainerSlice(tabSlice))

        val sbsFlatLayout = WindowPlaybackLayout.forVideo(
            width = 8192,
            height = 4096,
            viewPackingKind = VideoViewPackingKind.SIDE_BY_SIDE,
            pixelAspectRatioNum = 1,
            pixelAspectRatioDen = 4
        )
        assertEquals(0.25f, sbsFlatLayout.safeAspectRatio, 0.001f)

        val vr180PortalState = monoFlatState.copy(
            presentation = PlaybackPresentation.PORTAL,
            settledPresentation = PlaybackPresentation.PORTAL,
            pipeline = monoFlatState.pipeline.copy(
                pictureFormat = VideoPictureFormat(
                    projectionKind = VideoProjectionKind.VR180,
                    viewPackingKind = VideoViewPackingKind.TOP_AND_BOTTOM,
                    horizontalFieldOfViewDegrees = 180
                )
            )
        )
        val portalPolicy = WindowPlaybackGeometryPolicy.resolveForUiState(vr180PortalState)
        assertEquals(16f / 9f, portalPolicy.aspectRatio, 0.001f)
        assertEquals(1280f, portalPolicy.defaultWidthDp, 0.5f)
        assertEquals(720f, portalPolicy.defaultHeightDp, 0.5f)

        val square1080pLayout = WindowPlaybackLayout.forVideo(
            width = 1920,
            height = 1080,
            viewPackingKind = VideoViewPackingKind.MONO,
            pixelAspectRatioNum = 1,
            pixelAspectRatioDen = 1
        )
        assertEquals(16f / 9f, square1080pLayout.safeAspectRatio, 0.001f)
        assertEquals(1280f, square1080pLayout.defaultWidthDp, 0.5f)
        assertEquals(720f, square1080pLayout.defaultHeightDp, 0.5f)
    }
}
