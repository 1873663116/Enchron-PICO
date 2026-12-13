package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentSceneContract
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class PresentationContentFamily {
    FLAT,
    PANORAMIC
}

enum class PresentationEdge {
    IN_PLACE,
    ENTER_IMMERSIVE,
    EXIT_IMMERSIVE,
    PROJECTION_SWAP,
    ILLEGAL
}

enum class PlaybackPresentation {
    WINDOW,
    PORTAL,
    DOCKED,
    PANORAMA;

    val usesPlayerWindow: Boolean
        get() = this == WINDOW || this == PORTAL

    val usesImmersiveStage: Boolean
        get() = this == DOCKED || this == PANORAMA

    val contentFamily: PresentationContentFamily
        get() = when (this) {
            WINDOW, DOCKED -> PresentationContentFamily.FLAT
            PORTAL, PANORAMA -> PresentationContentFamily.PANORAMIC
        }

    fun enterImmersiveTarget(): PlaybackPresentation? {
        if (!usesPlayerWindow) return null
        return when (contentFamily) {
            PresentationContentFamily.FLAT -> DOCKED
            PresentationContentFamily.PANORAMIC -> PANORAMA
        }
    }

    fun exitImmersiveTarget(): PlaybackPresentation? {
        if (!usesImmersiveStage) return null
        return when (contentFamily) {
            PresentationContentFamily.FLAT -> WINDOW
            PresentationContentFamily.PANORAMIC -> PORTAL
        }
    }

    fun hostedWindowPresentation(
        isPanoramicContent: Boolean = contentFamily == PresentationContentFamily.PANORAMIC
    ): PlaybackPresentation = when (this) {
        WINDOW -> WINDOW
        PORTAL -> PORTAL
        PANORAMA -> PORTAL
        DOCKED -> if (isPanoramicContent) PORTAL else WINDOW
    }

    companion object {
        fun hostedWindowPresentation(
            presentation: PlaybackPresentation,
            isPanoramicContent: Boolean = presentation.contentFamily == PresentationContentFamily.PANORAMIC,
            presentationTransition: PlaybackPresentationTransition? = null
        ): PlaybackPresentation {
            val transitionTarget = presentationTransition?.targetPresentation
            if (transitionTarget != null && transitionTarget.usesPlayerWindow) {
                return transitionTarget
            }
            return presentation.hostedWindowPresentation(isPanoramicContent)
        }

        fun edge(source: PlaybackPresentation, target: PlaybackPresentation): PresentationEdge {
            val sameFamily = source.contentFamily == target.contentFamily
            return when {
                sameFamily && !source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.IN_PLACE
                sameFamily && source.usesImmersiveStage && target.usesImmersiveStage -> PresentationEdge.IN_PLACE
                sameFamily && !source.usesImmersiveStage && target.usesImmersiveStage -> PresentationEdge.ENTER_IMMERSIVE
                source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.EXIT_IMMERSIVE
                !sameFamily && !source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.PROJECTION_SWAP
                else -> PresentationEdge.ILLEGAL
            }
        }
    }
}

object EnvironmentSceneRegistry {
    fun descriptorFor(id: CinemaEnvironmentId): EnvironmentSceneContract? {
        return when (id) {
            CinemaEnvironmentId.QUIET_ROOM -> QuietRoomEnvironmentDescriptor
            CinemaEnvironmentId.OCEAN -> QuietRoomEnvironmentDescriptor
            CinemaEnvironmentId.TIDAL -> TidalEnvironmentDescriptor
        }
    }
}

data class DockedPlacementBounds(
    val heightRange: ClosedFloatingPointRange<Float>,
    val defaultHeight: Float,
    val distanceRange: ClosedFloatingPointRange<Float>,
    val defaultDistance: Float,
    val elevationRange: ClosedFloatingPointRange<Float>,
    val defaultElevation: Float
) {
    val heightEnabled: Boolean get() = heightRange.endInclusive > heightRange.start
    val distanceEnabled: Boolean get() = distanceRange.endInclusive > distanceRange.start
    val elevationEnabled: Boolean get() = elevationRange.endInclusive > elevationRange.start

    companion object {
        fun forEnvironment(environment: CinemaEnvironmentId): DockedPlacementBounds {
            return when (environment) {
                CinemaEnvironmentId.QUIET_ROOM -> DockedPlacementBounds(
                    heightRange = -1.0f..3.0f,
                    defaultHeight = 0.5f,
                    distanceRange = 5.0f..18.0f,
                    defaultDistance = 12.0f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
                CinemaEnvironmentId.OCEAN -> DockedPlacementBounds(
                    heightRange = -3.0f..5.0f,
                    defaultHeight = 1.0f,
                    distanceRange = 12.0f..47.0f,
                    defaultDistance = 30.0f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
                CinemaEnvironmentId.TIDAL -> DockedPlacementBounds(
                    heightRange = 0.0f..0.0f,
                    defaultHeight = 0.0f,
                    distanceRange = 14.450059f..14.450059f,
                    defaultDistance = 14.450059f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
            }
        }
    }
}

data class WindowPlaybackLayout(
    val aspectRatio: Float
) {
    val safeAspectRatio: Float = if (aspectRatio.isFinite() && aspectRatio > 0f) {
        aspectRatio
    } else {
        FALLBACK_ASPECT_RATIO
    }

    val minimumWidthDp: Float
    val minimumHeightDp: Float
    val defaultWidthDp: Float
    val defaultHeightDp: Float

    init {
        val minSize = sizeForArea(MINIMUM_AREA_DP2)
        minimumWidthDp = minSize.first
        minimumHeightDp = minSize.second
        val defSize = sizeForArea(DEFAULT_AREA_DP2)
        defaultWidthDp = defSize.first
        defaultHeightDp = defSize.second
    }

    fun hasPlaybackAspectRatio(width: Float, height: Float, tolerance: Float = 0.001f): Boolean {
        if (width <= 0f || height <= 0f) return false
        return kotlin.math.abs(width / height - safeAspectRatio) <= tolerance
    }

    fun contains(width: Float, height: Float, tolerance: Float = 0.5f): Boolean {
        return width >= minimumWidthDp - tolerance && height >= minimumHeightDp - tolerance
    }

    private fun sizeForArea(area: Float): Pair<Float, Float> {
        val rawWidth = sqrt(area * safeAspectRatio).roundToInt().toFloat()
        val rawHeight = rawWidth / safeAspectRatio
        return if (rawWidth < MINIMUM_WIDTH_DP || rawHeight < MINIMUM_HEIGHT_DP) {
            val width = maxOf(MINIMUM_WIDTH_DP, MINIMUM_HEIGHT_DP * safeAspectRatio)
            width to (width / safeAspectRatio)
        } else {
            rawWidth to rawHeight
        }
    }

    companion object {
        const val FALLBACK_ASPECT_RATIO: Float = 16f / 9f
        const val MINIMUM_WIDTH_DP: Float = 750f
        const val MINIMUM_HEIGHT_DP: Float = 513f
        const val MINIMUM_AREA_DP2: Float = 912f * 513f
        const val DEFAULT_AREA_DP2: Float = 1280f * 720f

        val Fallback: WindowPlaybackLayout = WindowPlaybackLayout(FALLBACK_ASPECT_RATIO)

        fun forVideo(
            width: Int,
            height: Int,
            viewPackingKind: VideoViewPackingKind,
            aspectRatioOverride: Float? = null,
            pixelAspectRatioNum: Int = 1,
            pixelAspectRatioDen: Int = 1
        ): WindowPlaybackLayout {
            if (aspectRatioOverride != null && aspectRatioOverride.isFinite() && aspectRatioOverride > 0f) {
                return WindowPlaybackLayout(aspectRatioOverride.coerceIn(0.2f, 5.0f))
            }
            if (width <= 0 || height <= 0) return Fallback
            val sar = if (pixelAspectRatioNum > 0 && pixelAspectRatioDen > 0) {
                pixelAspectRatioNum.toFloat() / pixelAspectRatioDen.toFloat()
            } else {
                1f
            }
            val packedWidth = when (viewPackingKind) {
                VideoViewPackingKind.SIDE_BY_SIDE -> width.toFloat() * 0.5f
                VideoViewPackingKind.TOP_AND_BOTTOM -> width.toFloat()
                VideoViewPackingKind.MONO -> width.toFloat()
            }
            val displayWidth = packedWidth * sar
            val displayHeight = when (viewPackingKind) {
                VideoViewPackingKind.SIDE_BY_SIDE -> height.toFloat()
                VideoViewPackingKind.TOP_AND_BOTTOM -> height.toFloat() * 0.5f
                VideoViewPackingKind.MONO -> height.toFloat()
            }
            if (displayWidth <= 0f || displayHeight <= 0f) return Fallback
            return WindowPlaybackLayout((displayWidth / displayHeight).coerceIn(0.2f, 5.0f))
        }
    }
}

data class WindowPlaybackGeometryPolicy(
    val layout: WindowPlaybackLayout
) {
    val aspectRatio: Float get() = layout.safeAspectRatio
    val defaultWidthDp: Float get() = layout.defaultWidthDp
    val defaultHeightDp: Float get() = layout.defaultHeightDp
    val minimumWidthDp: Float get() = layout.minimumWidthDp
    val minimumHeightDp: Float get() = layout.minimumHeightDp

    companion object {
        fun resolve(
            presentation: PlaybackPresentation,
            videoLayout: WindowPlaybackLayout
        ): WindowPlaybackGeometryPolicy {
            return when (presentation.hostedWindowPresentation()) {
                PlaybackPresentation.PORTAL -> WindowPlaybackGeometryPolicy(WindowPlaybackLayout.Fallback)
                PlaybackPresentation.WINDOW,
                PlaybackPresentation.DOCKED,
                PlaybackPresentation.PANORAMA -> WindowPlaybackGeometryPolicy(videoLayout)
            }
        }

        fun resolveForUiState(state: PlaybackUiState): WindowPlaybackGeometryPolicy {
            return resolveForContainerSlice(state.toPlayerWindowContainerSlice())
        }

        fun resolveForContainerSlice(slice: PlayerWindowContainerSlice): WindowPlaybackGeometryPolicy {
            val videoLayout = if (slice.hasExternalSession) {
                WindowPlaybackLayout.forVideo(
                    width = slice.externalWidth ?: 0,
                    height = slice.externalHeight ?: 0,
                    viewPackingKind = VideoViewPackingKind.MONO
                )
            } else {
                WindowPlaybackLayout.forVideo(
                    width = slice.videoWidth,
                    height = slice.videoHeight,
                    viewPackingKind = slice.pictureFormat.viewPackingKind,
                    aspectRatioOverride = slice.pictureFormat.aspectRatioOverride,
                    pixelAspectRatioNum = slice.pixelAspectRatioNum,
                    pixelAspectRatioDen = slice.pixelAspectRatioDen
                )
            }
            val hostedPresentation = PlaybackPresentation.hostedWindowPresentation(
                presentation = slice.presentation,
                isPanoramicContent = !slice.hasExternalSession && slice.pictureFormat.projectionKind.isPanoramic,
                presentationTransition = slice.presentationTransition
            )
            return resolve(hostedPresentation, videoLayout)
        }
    }
}

fun PlayerWindowGlassPolicy.showsGlass(
    state: PlaybackUiState,
    externalIsLoadingOverride: Boolean? = null
): Boolean {
    if (state.externalSession != null && state.presentation == PlaybackPresentation.DOCKED) {
        return false
    }
    val isAudioOnly = state.externalSession == null &&
        state.pipeline.metadata.width <= 0 &&
        state.pipeline.metadata.audioTracks.isNotEmpty()
    val isStreamingConnecting = state.externalSession != null && (
        externalIsLoadingOverride
            ?: state.externalSession.isLoadingFlow?.value
            ?: state.externalSession.isLoadingProvider?.invoke()
            ?: (state.pipeline.surfaceOwner == SurfaceOwnerKind.NONE)
        )
    val hasVideoVisible = if (state.externalSession != null) {
        !isStreamingConnecting
    } else {
        state.pipeline.decodedVideoFrames > 0L
    }
    val presentationState = when {
        hasVideoVisible -> RuntimeVisualPresentationState.VIDEO_VISIBLE
        isAudioOnly -> RuntimeVisualPresentationState.AUDIO_VISIBLE
        state.isActive -> RuntimeVisualPresentationState.PLACEHOLDER
        else -> RuntimeVisualPresentationState.HIDDEN
    }
    val loadingVisibility = if (state.loadingStage != null || isStreamingConnecting) {
        PlaybackLoadingVisibility.LOADING
    } else {
        PlaybackLoadingVisibility.NONE
    }
    val showsLoadingIndicator = WindowPlaybackLoadingVisibility.shouldShow(
        hasPlaybackError = state.activeIssue != null,
        loadingVisibility = loadingVisibility,
        isPresentationTransitionActive = state.isPresentationTransitionActive
    )
    return showsGlass(
        presentationState = presentationState,
        isRevealingPlayerWindow = state.isRevealingPlayerWindow,
        hasActiveSession = state.isActive,
        showsLoadingIndicator = showsLoadingIndicator
    )
}

data class WindowSurfaceFit(
    val widthMeters: Float,
    val heightMeters: Float
) {
    companion object {
        fun fit(
            availableWidthMeters: Float,
            availableHeightMeters: Float,
            targetAspectRatio: Float
        ): WindowSurfaceFit {
            val safeW = availableWidthMeters.coerceAtLeast(0.05f)
            val safeH = availableHeightMeters.coerceAtLeast(0.05f)
            val safeAspect = if (targetAspectRatio.isFinite() && targetAspectRatio > 0f) {
                targetAspectRatio
            } else {
                WindowPlaybackLayout.FALLBACK_ASPECT_RATIO
            }
            val fitHeight = minOf(safeH, safeW / safeAspect)
            val fitWidth = fitHeight * safeAspect
            return WindowSurfaceFit(
                widthMeters = fitWidth,
                heightMeters = fitHeight
            )
        }
    }
}
