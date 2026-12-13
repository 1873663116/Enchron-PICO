package com.xiongzhipeng.enchron.playback

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntSize
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.AccessibilityComponent
import com.pico.spatial.core.ecs.AttachmentPanelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.ViewCoordinateSpace
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.setAccessibilityActions
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialPointerEvent
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.geometry.Offset3D
import com.pico.spatial.ui.foundation.layout.depth
import com.pico.spatial.ui.foundation.layout.offset
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronLoadingRing
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.Quat4f
import com.xiongzhipeng.enchron.environment.Vec3f
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PlayerWindowScreen(
    runtime: PlaybackRuntime,
    onEnterImmersiveStage: (CinemaEnvironmentId?, EnvironmentAppearance?) -> Unit,
    onClosePlayerWindow: () -> Unit,
    modifier: Modifier = Modifier,
    developerStatsEnabled: Boolean = false,
    suppressLoadingOverlay: Boolean = false,
    externalOverlayContent: (@Composable BoxScope.() -> Unit)? = null,
    externalBottomDeckContent: (@Composable () -> Unit)? = null
) {
    val state by remember(runtime) {
        runtime.structuralChromeStateFlow
    }.collectAsState(initial = runtime.uiState.value.structuralChromeSlice())
    val surfaceState by remember(runtime) {
        runtime.windowVideoSurfaceStateFlow
    }.collectAsState(initial = runtime.uiState.value.toWindowVideoSurfaceState())
    val localContext = LocalContext.current
    val density = LocalDensity.current
    var windowHeightPx by remember { mutableIntStateOf(0) }
    var bottomDeckHeightPx by remember { mutableIntStateOf(0) }
    val subtitleReservedBottomFraction = if (state.controlsVisible && state.showsWindowBottomChrome) {
        PlaybackWindowChromeOcclusion.bottomFraction(
            ornamentHeight = with(density) { bottomDeckHeightPx.toDp().value.toDouble() },
            surfaceHeight = with(density) { windowHeightPx.toDp().value.toDouble() }
        )
    } else {
        0f
    }
    val geometryPolicy = remember(
        state.presentation,
        state.presentationTransition,
        state.pipeline.metadata.width,
        state.pipeline.metadata.height,
        state.pipeline.metadata.pixelAspectRatioNum,
        state.pipeline.metadata.pixelAspectRatioDen,
        state.pipeline.pictureFormat.projectionKind,
        state.pipeline.pictureFormat.viewPackingKind,
        state.pipeline.pictureFormat.aspectRatioOverride,
        state.externalSession
    ) {
        WindowPlaybackGeometryPolicy.resolveForUiState(state)
    }
    val safeAspect = geometryPolicy.aspectRatio
    val tapInteraction = remember { MutableInteractionSource() }
    val isStreamingPlayback = state.externalSession != null
    val isDockedStreamingHost = isStreamingPlayback && state.presentation == PlaybackPresentation.DOCKED
    val isAudioOnly = state.externalSession == null &&
        state.pipeline.metadata.width <= 0 &&
        state.pipeline.metadata.audioTracks.isNotEmpty()

    val hasDecodedFirstFrame = state.pipeline.decodedVideoFrames > 0L
    LaunchedEffect(state.isActive, hasDecodedFirstFrame, state.environment, state.appearance, state.pipeline.pictureFormat.projectionKind) {
        if (state.isActive &&
            hasDecodedFirstFrame &&
            !state.pipeline.pictureFormat.projectionKind.isPanoramic &&
            !state.presentation.usesImmersiveStage
        ) {
            delay(300L)
            EnvironmentSceneRepository.shared.prefetch(
                environments = listOf(state.environment),
                owner = EnvironmentPrefetchOwner.APP,
                appearance = state.appearance
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { size ->
                windowHeightPx = size.height
                RenderDiagnostics.lastContainerWidthPx = size.width
                RenderDiagnostics.lastContainerHeightPx = size.height
            }
            .let { base ->
                when {
                    isStreamingPlayback -> base
                    isAudioOnly -> base.clickable(
                        interactionSource = tapInteraction,
                        indication = null
                    ) {
                        runtime.toggleControls()
                    }
                    else -> base.enchronWindowSurfaceGesture(runtime = runtime)
                }
            }
            .semantics {
                testTagsAsResourceId = true
                testTag = "PlayerWindowRoot"
            }
    ) {
        if (isAudioOnly) {
            DisposableEffect(runtime, localContext) {
                runtime.attachSpatialAudioEntity(null, localContext)
                onDispose { }
            }
            AudioSpectrumVisualizer(
                isPlaying = state.pipeline.status == PlaybackPipelineStatus.RUNNING,
                modifier = Modifier.align(Alignment.Center)
            )
        } else if (!isDockedStreamingHost) {
            SpatialWindowVideoSurface(
                runtime = runtime,
                surfaceState = surfaceState,
                aspectRatio = safeAspect,
                subtitleReservedBottomFraction = subtitleReservedBottomFraction,
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isStreamingPlayback && externalOverlayContent != null) {
            externalOverlayContent()
        }

        WindowLoadingRingHost(
            runtime = runtime,
            externalSession = state.externalSession,
            surfaceOwner = state.pipeline.surfaceOwner,
            suppressLoadingOverlay = suppressLoadingOverlay,
            modifier = Modifier
                .align(Alignment.Center)
                .offset(z = DesignTokens.Window.loadingOverlayFrontOffsetZ)
        )

        val activeSurfacePreview = state.surfaceGesturePreview
        if (activeSurfacePreview != null) {
            PlaybackSurfaceSeekFeedbackOverlay(
                preview = activeSurfacePreview,
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(z = DesignTokens.Spacing.sm)
            )
        }

        val showWindowTopChrome = !isStreamingPlayback && state.controlsVisible && state.showsWindowBottomChrome
        AnimatedVisibility(
            visible = showWindowTopChrome || developerStatsEnabled,
            enter = EnchronTransitions.chromeFadeIn,
            exit = EnchronTransitions.chromeFadeOut,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .offset(z = DesignTokens.Spacing.sm)
                .padding(
                    start = DesignTokens.Window.playerTopChromePaddingH,
                    end = DesignTokens.Window.playerTopChromePaddingH,
                    top = DesignTokens.Window.playerTopChromePaddingTop
                )
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
            ) {
                if (developerStatsEnabled) {
                    LivePlayerDeveloperStatsHud(runtime = runtime)
                }
                if (showWindowTopChrome) {
                    PlayerTopChromeBar(
                        state = state,
                        onClosePlayback = {
                            runtime.stopPlayback()
                            onClosePlayerWindow()
                        },
                        onToggleImmersive = {
                            onEnterImmersiveStage(null, null)
                        },
                        onSelectEnvironmentAndEnter = { env, appearance ->
                            onEnterImmersiveStage(env, appearance)
                        },
                        onUpdatePictureFormat = { runtime.setPictureFormat(it) },
                        onRestoreAutomaticFormat = { runtime.restoreAutomaticPictureFormat() },
                        onSelectAudio = { runtime.selectAudioTrack(it) },
                        onSelectSubtitle = { runtime.selectSubtitleTrack(it) },
                        onSetRate = { runtime.setPlaybackRate(it) },
                        onSelectEpisode = { runtime.selectQueueIndex(it) },
                        onPopupVisibilityChanged = { open ->
                            runtime.openMenu(if (open) PlayerMenuRoute.ROOT else PlayerMenuRoute.NONE)
                        }
                    )
                }
            }
        }

        if (isStreamingPlayback) {
            Augment(
                anchor = NormalizedPoint3D.Bottom,
                alignment = if (isDockedStreamingHost) {
                    AugmentContentAlignment.Center
                } else {
                    AugmentContentAlignment.TopCenter
                },
                offset = DpOffset3D(
                    x = DesignTokens.Window.zero,
                    y = if (isDockedStreamingHost) {
                        DesignTokens.Window.zero
                    } else {
                        DesignTokens.Spacing.lg
                    },
                    z = if (isDockedStreamingHost) {
                        DesignTokens.Window.zero
                    } else {
                        DesignTokens.Window.augmentFrontOffsetZ
                    }
                ),
                enableMaterialBackground = false
            ) {
                externalBottomDeckContent?.invoke()
            }
        } else {
            Augment(
                anchor = NormalizedPoint3D.Bottom,
                alignment = AugmentContentAlignment.Center,
                offset = DpOffset3D(
                    x = DesignTokens.Window.zero,
                    y = DesignTokens.Window.augmentBottomOffsetY,
                    z = DesignTokens.Window.augmentFrontOffsetZ
                ),
                enableMaterialBackground = false
            ) {
                AnimatedVisibility(
                    visible = state.controlsVisible && state.showsWindowBottomChrome,
                    enter = EnchronTransitions.chromeFadeIn,
                    exit = EnchronTransitions.chromeFadeOut
                ) {
                    WindowPlaybackBottomDeck(
                        state = state,
                        onTogglePlayPause = { runtime.togglePlayPause() },
                        onSeekTo = { runtime.seekTo(it) },
                        onSeekRelative = { deltaUs ->
                            runtime.seekRelative(deltaUs)
                        },
                        onStepFrames = { runtime.stepFrames(it) },
                        onTogglePrecisionTimeline = { runtime.togglePrecisionTimeline() },
                        onClosePlayback = {
                            runtime.stopPlayback()
                            onClosePlayerWindow()
                        },
                        onDismissIssue = { runtime.dismissIssue() },
                        modifier = Modifier.onSizeChanged { size ->
                            if (size.height > 0) {
                                bottomDeckHeightPx = size.height
                            }
                        },
                        onPrecisionSeekTo = { runtime.seekPrecisionTo(it) },
                        runtime = runtime
                    )
                }
            }
        }
    }
}

@Composable
private fun SpatialWindowVideoSurface(
    runtime: PlaybackRuntime,
    surfaceState: WindowVideoSurfaceState,
    aspectRatio: Float,
    subtitleReservedBottomFraction: Float,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    var containerSizePx by remember { mutableStateOf(IntSize.Zero) }
    var spatialContent by remember { mutableStateOf<SpatialViewContent?>(null) }
    var measuredMeters by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var measuredSizePx by remember { mutableStateOf(IntSize.Zero) }
    var measuredCenterOffset by remember { mutableStateOf(Vector3(0f, 0f, 0f)) }
    var measuredCornerRadiusMeters by remember { mutableStateOf(DesignTokens.Window.windowCornerRadiusMeters) }
    var dragYawRadians by remember { mutableFloatStateOf(0f) }
    var dragPitchRadians by remember { mutableFloatStateOf(0f) }
    val dragRotationEnabled = surfaceState.dragRotationEnabled

    fun syncPhysicalMetrics(content: SpatialViewContent, sizePx: IntSize): Boolean {
        if (sizePx.width <= 0 || sizePx.height <= 0) return false
        val converted = runCatching {
            content.convertSize(
                Vector3(sizePx.width.toFloat(), sizePx.height.toFloat(), 0f),
                ViewCoordinateSpace.Local,
                content.localSpatialCoordinateSpace
            )
        }.getOrNull()
        val convertedW = converted?.x?.let { abs(it) }?.takeIf { it.isFinite() && it > 0.05f }
        val convertedH = converted?.y?.let { abs(it) }?.takeIf { it.isFinite() && it > 0.05f }
        val hasValidConversion = convertedW != null && convertedH != null
        val prev = measuredMeters
        val availW: Float
        val availH: Float
        if (hasValidConversion) {
            availW = convertedW
            availH = convertedH
            measuredSizePx = sizePx
        } else {
            if (prev != null && measuredSizePx == sizePx) {
                return false
            }
            availW = sizePx.width / density.density * DesignTokens.Window.dpToMetersScale
            availH = sizePx.height / density.density * DesignTokens.Window.dpToMetersScale
        }
        if (prev == null || abs(prev.first - availW) > 1e-4f || abs(prev.second - availH) > 1e-4f) {
            measuredMeters = availW to availH
        }
        if (hasValidConversion) {
            val convertedCenter = runCatching {
                content.convertPosition(
                    Vector3(sizePx.width * 0.5f, sizePx.height * 0.5f, 0f),
                    ViewCoordinateSpace.Local,
                    content.localSpatialCoordinateSpace
                )
            }.getOrNull()
            if (convertedCenter != null &&
                convertedCenter.x.isFinite() &&
                convertedCenter.y.isFinite() &&
                convertedCenter.z.isFinite()
            ) {
                if (abs(measuredCenterOffset.x - convertedCenter.x) > 1e-4f ||
                    abs(measuredCenterOffset.y - convertedCenter.y) > 1e-4f ||
                    abs(measuredCenterOffset.z - convertedCenter.z) > 1e-4f
                ) {
                    measuredCenterOffset = convertedCenter
                }
            }
            val panelRadiusPx = with(density) { DesignTokens.Radius.panel.toPx() }
            val radius = runCatching {
                abs(
                    content.convertSize(
                        Vector3(panelRadiusPx, 0f, 0f),
                        ViewCoordinateSpace.Local,
                        content.localSpatialCoordinateSpace
                    ).x
                )
            }.getOrNull()?.takeIf { it.isFinite() && it > 0f }
                ?: DesignTokens.Window.windowCornerRadiusMeters
            if (abs(measuredCornerRadiusMeters - radius) > 1e-4f) {
                measuredCornerRadiusMeters = radius
            }
        }
        return hasValidConversion
    }

    LaunchedEffect(
        spatialContent,
        containerSizePx,
        density,
        surfaceState.windowRigGeneration,
        surfaceState.presentation
    ) {
        val content = spatialContent ?: return@LaunchedEffect
        if (containerSizePx.width <= 0 || containerSizePx.height <= 0) return@LaunchedEffect
        val valid = syncPhysicalMetrics(content, containerSizePx)
        if (!valid || surfaceState.windowRigGeneration > 0L) {
            delay(160L)
            val settled = syncPhysicalMetrics(content, containerSizePx)
            if (!settled) {
                delay(320L)
                syncPhysicalMetrics(content, containerSizePx)
            }
        }
    }

    key(surfaceState.windowRigGeneration) {
        WindowVideoRigBinding(
            runtime = runtime,
            surfaceState = surfaceState,
            aspectRatio = aspectRatio,
            spatialContent = spatialContent,
            measuredMeters = measuredMeters,
            measuredCenterOffset = measuredCenterOffset,
            measuredCornerRadiusMeters = measuredCornerRadiusMeters,
            containerSizePx = containerSizePx,
            dragYawRadians = dragYawRadians,
            dragPitchRadians = dragPitchRadians,
            dragRotationEnabled = dragRotationEnabled,
            subtitleReservedBottomFraction = subtitleReservedBottomFraction
        )
    }

    Box(
        modifier = modifier
            .onSizeChanged { containerSizePx = it }
            .enchronPanoramicDragRotation(
                enabled = dragRotationEnabled,
                onRotationChanged = { yaw, pitch ->
                    dragYawRadians = yaw
                    dragPitchRadians = pitch
                }
            )
    ) {
        SpatialView(
            modifier = Modifier
                .fillMaxSize()
                .depth(DesignTokens.Window.zero),
            initial = { content, _ ->
                spatialContent = content
                syncPhysicalMetrics(content, containerSizePx)
            },
            update = { content, _ ->
                spatialContent = content
                syncPhysicalMetrics(content, containerSizePx)
            }
        )
    }
}

@Composable
private fun WindowVideoRigBinding(
    runtime: PlaybackRuntime,
    surfaceState: WindowVideoSurfaceState,
    aspectRatio: Float,
    spatialContent: SpatialViewContent?,
    measuredMeters: Pair<Float, Float>?,
    measuredCenterOffset: Vector3,
    measuredCornerRadiusMeters: Float,
    containerSizePx: IntSize,
    dragYawRadians: Float,
    dragPitchRadians: Float,
    dragRotationEnabled: Boolean,
    subtitleReservedBottomFraction: Float
) {
    val rig = remember { SpatialVideoRig() }
    val localContext = LocalContext.current
    var acquiredSurface by remember(rig) { mutableStateOf<android.view.Surface?>(null) }

    DisposableEffect(rig, spatialContent) {
        val content = spatialContent
        if (content != null) {
            content.addEntity(rig.rootEntity)
        }
        onDispose {
            if (content != null) {
                runCatching { content.removeEntity(rig.rootEntity) }
            }
            runCatching { rig.rootEntity.removeFromParent() }
        }
    }

    DisposableEffect(rig, localContext) {
        val currentState = runtime.uiState.value
        if (currentState.isRevealingPlayerWindow && !currentState.visualCutoverMayBegin) {
            rig.setScreenOpacity(PlaybackPresentationTransitionAppearance.TARGET_PREPARATION_OPACITY.toFloat())
        } else {
            rig.setScreenOpacity(1f)
        }
        val acquired = rig.acquireSurface()
        acquiredSurface = acquired
        if (!currentState.presentation.usesImmersiveStage && currentState.targetRendererMayBind) {
            acquired?.let { surface ->
                runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
            }
            runtime.attachSpatialAudioEntity(rig.screenEntity, localContext)
            if (currentState.controlsVisible && currentState.presentationTransition == null) {
                runtime.summonControls()
            }
        }
        onDispose {
            acquiredSurface = null
            spatialContent?.let { content ->
                runCatching { content.removeEntity(rig.rootEntity) }
            }
            runCatching { rig.rootEntity.removeFromParent() }
            runtime.detachSpatialAudioEntity(rig.screenEntity)
            runtime.detachSurface(SurfaceOwnerKind.WINDOW, acquired)
            rig.close()
        }
    }

    LaunchedEffect(
        surfaceState.presentation,
        surfaceState.targetRendererMayBind,
        surfaceState.surfaceOwner,
        acquiredSurface,
        localContext
    ) {
        val surface = acquiredSurface ?: return@LaunchedEffect
        if (!surfaceState.presentation.usesImmersiveStage &&
            surfaceState.targetRendererMayBind &&
            surfaceState.surfaceOwner != SurfaceOwnerKind.WINDOW
        ) {
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
            runtime.attachSpatialAudioEntity(rig.screenEntity, localContext)
        }
    }

    LaunchedEffect(
        rig,
        surfaceState.isRevealingPlayerWindow,
        surfaceState.visualCutoverMayBegin,
        surfaceState.presentationTransition
    ) {
        if (surfaceState.isRevealingPlayerWindow) {
            if (!surfaceState.visualCutoverMayBegin) {
                rig.setScreenOpacity(PlaybackPresentationTransitionAppearance.TARGET_PREPARATION_OPACITY.toFloat())
            } else {
                rig.animateScreenOpacity(1f, 280L)
            }
        } else if (surfaceState.presentationTransition == null) {
            rig.setScreenOpacity(1f)
        }
    }

    LaunchedEffect(
        rig,
        surfaceState.presentation,
        surfaceState.pictureFormat,
        aspectRatio,
        measuredMeters,
        measuredCenterOffset,
        measuredCornerRadiusMeters,
        containerSizePx
    ) {
        if (surfaceState.presentation.usesImmersiveStage) return@LaunchedEffect
        val bounds = measuredMeters ?: return@LaunchedEffect
        val fit = WindowSurfaceFit.fit(
            availableWidthMeters = bounds.first,
            availableHeightMeters = bounds.second,
            targetAspectRatio = aspectRatio
        )
        RenderDiagnostics.lastContainerWidthPx = containerSizePx.width
        RenderDiagnostics.lastContainerHeightPx = containerSizePx.height
        RenderDiagnostics.lastAvailableWidthMeters = bounds.first
        RenderDiagnostics.lastAvailableHeightMeters = bounds.second
        if (surfaceState.presentation == PlaybackPresentation.PORTAL || surfaceState.pictureFormat.projectionKind.isPanoramic) {
            rig.configureForPortalWindow(
                pictureFormat = surfaceState.pictureFormat,
                widthMeters = fit.widthMeters,
                heightMeters = fit.heightMeters,
                cornerRadiusMeters = measuredCornerRadiusMeters,
                centerOffset = measuredCenterOffset
            )
        } else {
            rig.configureForFlatWindow(
                widthMeters = fit.widthMeters,
                heightMeters = fit.heightMeters,
                pictureFormat = surfaceState.pictureFormat,
                cornerRadiusMeters = measuredCornerRadiusMeters,
                centerOffset = measuredCenterOffset
            )
        }
    }

    SubtitleOverlayRigSync(
        runtime = runtime,
        rig = rig,
        reservedBottomFraction = subtitleReservedBottomFraction
    )

    LaunchedEffect(rig, dragYawRadians, dragPitchRadians, dragRotationEnabled) {
        if (dragRotationEnabled) {
            val halfYaw = dragYawRadians * 0.5f
            val halfPitch = dragPitchRadians * 0.5f
            val cy = cos(halfYaw)
            val sy = sin(halfYaw)
            val cp = cos(halfPitch)
            val sp = sin(halfPitch)
            val rotation = Quat(
                cy * sp,
                sy * cp,
                -sy * sp,
                cy * cp
            )
            val tc = rig.rootEntity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
                rig.rootEntity.components.set(it)
            }
            tc.setQuaternion(rotation)
        }
    }
}

@Composable
private fun WindowLoadingRingHost(
    runtime: PlaybackRuntime,
    externalSession: ExternalVideoSessionDescriptor?,
    surfaceOwner: SurfaceOwnerKind,
    suppressLoadingOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    val loadingSlice by remember(runtime) {
        runtime.loadingSliceFlow
    }.collectAsState(initial = runtime.uiState.value.toLoadingSlice())
    val loadingVisibility = if (loadingSlice.loadingStage != null) {
        PlaybackLoadingVisibility.LOADING
    } else {
        PlaybackLoadingVisibility.NONE
    }
    val externalFlowLoading by remember(externalSession) {
        externalSession?.isLoadingFlow ?: MutableStateFlow(false)
    }.collectAsState()
    val externalFlowStatusLines by remember(externalSession) {
        externalSession?.statusLinesFlow ?: MutableStateFlow(emptyList())
    }.collectAsState()
    val isStreamingConnecting = externalSession != null && (
        if (externalSession.isLoadingFlow != null) {
            externalFlowLoading
        } else {
            externalSession.isLoadingProvider?.invoke()
                ?: (surfaceOwner == SurfaceOwnerKind.NONE)
        }
        )
    val showWindowLoading = !suppressLoadingOverlay && WindowPlaybackLoadingVisibility.shouldShow(
        hasPlaybackError = loadingSlice.activeIssue != null,
        loadingVisibility = if (isStreamingConnecting) PlaybackLoadingVisibility.LOADING else loadingVisibility,
        isPresentationTransitionActive = loadingSlice.isPresentationTransitionActive
    )
    if (showWindowLoading) {
        EnchronLoadingRing(
            sourceReadBytesPerSecondProvider = if (isStreamingConnecting) {
                null
            } else {
                { runtime.uiState.value.pipeline.sourceReadBytesPerSecond }
            },
            sourceReadPendingSecondsProvider = if (isStreamingConnecting) {
                null
            } else {
                { runtime.uiState.value.pipeline.sourceReadPendingSeconds }
            },
            statusLinesProvider = if (isStreamingConnecting) {
                if (externalSession?.statusLinesFlow != null) {
                    { externalFlowStatusLines }
                } else {
                    externalSession?.statusLinesProvider
                }
            } else {
                null
            },
            modifier = modifier.semantics { testTag = "PlayerUI-loading-spinner" }
        )
    }
}

@Composable
private fun SubtitleOverlayRigSync(
    runtime: PlaybackRuntime,
    rig: SpatialVideoRig,
    reservedBottomFraction: Float = 0f,
    panoramaControlsAnchor: Vec3f? = null,
    panoramaControlsDistanceMeters: Float = 0f
) {
    val subtitleFrame by runtime.subtitleFrame.collectAsState()
    LaunchedEffect(rig, reservedBottomFraction, panoramaControlsAnchor, panoramaControlsDistanceMeters) {
        rig.setSubtitlePlacement(
            reservedBottomFraction = reservedBottomFraction,
            panoramaControlsAnchor = panoramaControlsAnchor,
            panoramaControlsDistanceMeters = panoramaControlsDistanceMeters
        )
    }
    LaunchedEffect(rig, subtitleFrame) {
        rig.updateSubtitleOverlayAsync(subtitleFrame)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ImmersiveCinemaStage(
    runtime: PlaybackRuntime,
    onExitImmersiveStage: () -> Unit,
    onClosePlayback: () -> Unit,
    modifier: Modifier = Modifier,
    developerStatsEnabled: Boolean = false
) {
    val state by remember(runtime) {
        runtime.structuralChromeStateFlow
    }.collectAsState(initial = runtime.uiState.value.structuralChromeSlice())
    val loadingSlice by remember(runtime) {
        runtime.loadingSliceFlow
    }.collectAsState(initial = runtime.uiState.value.toLoadingSlice())
    val rig = remember { SpatialVideoRig() }
    val localContext = LocalContext.current
    var acquiredSurface by remember(rig) { mutableStateOf<android.view.Surface?>(null) }
    var stageSpatialContent by remember(rig) { mutableStateOf<SpatialViewContent?>(null) }
    var isStageSceneLoading by remember { mutableStateOf(false) }
    var loadedStageEnvironment by remember { mutableStateOf<CinemaEnvironmentId?>(null) }
    var stageSceneLoadToken by remember { mutableStateOf(0) }
    var stagePoseRevision by remember { mutableIntStateOf(0) }

    val effectiveStagePresentation = state.presentationTransition?.targetPresentation
        ?.takeIf { it.usesImmersiveStage }
        ?: state.presentation

    DisposableEffect(rig, localContext) {
        val cur = runtime.uiState.value
        val enteringStage = cur.presentationTransition?.targetPresentation?.usesImmersiveStage == true
        if (enteringStage && !cur.visualCutoverMayBegin) {
            rig.setScreenOpacity(PlaybackPresentationTransitionAppearance.TARGET_PREPARATION_OPACITY.toFloat())
        } else {
            rig.setScreenOpacity(1f)
        }
        val acquired = rig.acquireSurface()
        acquiredSurface = acquired
        if (cur.presentation.usesImmersiveStage && cur.targetRendererMayBind) {
            acquired?.let { surface ->
                runtime.attachSurface(SurfaceOwnerKind.STAGE, surface)
            }
            runtime.attachSpatialAudioEntity(rig.screenEntity, localContext)
        }
        if (cur.controlsVisible && cur.presentationTransition == null) {
            runtime.summonControls()
        }
        onDispose {
            acquiredSurface = null
            stageSpatialContent?.let { content ->
                runCatching { content.removeEntity(rig.rootEntity) }
            }
            stageSpatialContent = null
            runtime.detachSpatialAudioEntity(rig.screenEntity)
            runtime.detachSurface(SurfaceOwnerKind.STAGE, acquired)
            rig.close()
        }
    }

    val isStreamingPlayback = state.externalSession != null
    val hasPlaybackSurface = state.isActive || isStreamingPlayback
    LaunchedEffect(
        state.presentation,
        state.targetRendererMayBind,
        state.pipeline.surfaceOwner,
        acquiredSurface,
        localContext
    ) {
        val surface = acquiredSurface ?: return@LaunchedEffect
        if (state.presentation.usesImmersiveStage &&
            state.targetRendererMayBind &&
            state.pipeline.surfaceOwner != SurfaceOwnerKind.STAGE
        ) {
            runtime.attachSurface(SurfaceOwnerKind.STAGE, surface)
            runtime.attachSpatialAudioEntity(rig.screenEntity, localContext)
        }
    }

    val stageScreenAspectRatio = remember(
        state.externalSession,
        state.pipeline.metadata.width,
        state.pipeline.metadata.height,
        state.pipeline.metadata.pixelAspectRatioNum,
        state.pipeline.metadata.pixelAspectRatioDen,
        state.pipeline.pictureFormat.viewPackingKind,
        state.pipeline.pictureFormat.aspectRatioOverride
    ) {
        val external = state.externalSession
        if (external != null) {
            WindowPlaybackLayout.forVideo(
                width = external.width,
                height = external.height,
                viewPackingKind = VideoViewPackingKind.MONO
            ).safeAspectRatio
        } else {
            WindowPlaybackLayout.forVideo(
                width = state.pipeline.metadata.width,
                height = state.pipeline.metadata.height,
                viewPackingKind = state.pipeline.pictureFormat.viewPackingKind,
                aspectRatioOverride = state.pipeline.pictureFormat.aspectRatioOverride,
                pixelAspectRatioNum = state.pipeline.metadata.pixelAspectRatioNum,
                pixelAspectRatioDen = state.pipeline.metadata.pixelAspectRatioDen
            ).safeAspectRatio
        }
    }

    LaunchedEffect(
        effectiveStagePresentation,
        state.environment,
        state.appearance,
        state.pipeline.pictureFormat,
        stageScreenAspectRatio,
        state.reflectionLod,
        state.reflectionGain,
        state.dockedHeightMeters,
        state.dockedDistanceMeters,
        state.dockedElevationDegrees,
        isStreamingPlayback,
        hasPlaybackSurface
    ) {
        if (!effectiveStagePresentation.usesImmersiveStage) return@LaunchedEffect
        val needsSceneLoad = effectiveStagePresentation == PlaybackPresentation.DOCKED &&
            !state.pipeline.pictureFormat.projectionKind.isPanoramic &&
            loadedStageEnvironment != state.environment &&
            !EnvironmentSceneRepository.shared.isPrepared(state.environment)
        val token = ++stageSceneLoadToken
        if (needsSceneLoad) {
            isStageSceneLoading = true
        }
        try {
            rig.configureForImmersiveStage(
                presentation = effectiveStagePresentation,
                environment = state.environment,
                appearance = state.appearance,
                pictureFormat = state.pipeline.pictureFormat,
                reflectionLod = state.reflectionLod,
                reflectionGain = state.reflectionGain,
                aspectRatio = stageScreenAspectRatio,
                stageDistanceMeters = state.dockedDistanceMeters,
                stageViewerHeightMeters = state.dockedHeightMeters,
                stageElevationDegrees = state.dockedElevationDegrees,
                enableInteractionSurface = hasPlaybackSurface && !(effectiveStagePresentation == PlaybackPresentation.DOCKED && isStreamingPlayback),
                showVideoScreen = hasPlaybackSurface
            )
            stagePoseRevision += 1
            if (effectiveStagePresentation == PlaybackPresentation.DOCKED &&
                !state.pipeline.pictureFormat.projectionKind.isPanoramic
            ) {
                loadedStageEnvironment = state.environment
            } else {
                loadedStageEnvironment = null
            }
        } finally {
            if (stageSceneLoadToken == token) {
                isStageSceneLoading = false
            }
        }
    }

    val preparedEnvironments by EnvironmentSceneRepository.shared.preparedEnvironments.collectAsState()
    val stageHasVideoFrame = state.pipeline.surfaceOwner == SurfaceOwnerKind.STAGE &&
        (state.pipeline.decodedVideoFrames > 0L || isStreamingPlayback)
    LaunchedEffect(
        rig,
        stagePoseRevision,
        stageHasVideoFrame,
        state.visualCutoverMayBegin,
        state.environment,
        preparedEnvironments
    ) {
        if (stagePoseRevision > 0 && stageHasVideoFrame && state.visualCutoverMayBegin) {
            delay(80L)
            rig.refreshReflectionSampling()
        }
    }

    LaunchedEffect(
        rig,
        state.presentationTransition,
        state.sourceRendererMayRelease,
        state.visualCutoverMayBegin,
        isStageSceneLoading
    ) {
        val transition = state.presentationTransition
        if (transition == null) {
            rig.setScreenOpacity(1f)
            return@LaunchedEffect
        }
        if (transition.targetPresentation.usesImmersiveStage) {
            if (!state.visualCutoverMayBegin) {
                rig.setScreenOpacity(PlaybackPresentationTransitionAppearance.TARGET_PREPARATION_OPACITY.toFloat())
            } else {
                val fadeMs = (PlaybackPresentationTransitionAppearance.TARGET_FADE_DURATION_SECONDS * 1000.0).toLong()
                rig.animateScreenOpacity(1f, fadeMs)
            }
        } else if (transition.previousPresentation.usesImmersiveStage &&
            transition.targetPresentation.usesPlayerWindow
        ) {
            rig.clearSceneLightSpill()
            rig.animateScreenOpacity(0f, 280L)
        }
    }

    val showImmersiveLoading = ImmersivePlaybackStallIndicatorPlacement.isVisible(
        loadingStage = loadingSlice.loadingStage,
        presentation = state.presentation,
        transitionIsActive = loadingSlice.isPresentationTransitionActive
    )
    var lastAppliedLoadingPose by remember(rig) { mutableStateOf<SpatialOverlayPose?>(null) }
    var lastControlsA11yVisible by remember(rig) { mutableStateOf<Boolean?>(null) }
    var immersiveControlsOverlayHeightPx by remember { mutableIntStateOf(0) }

    val density = LocalDensity.current
    val stageSubtitlePresentation = if (effectiveStagePresentation == PlaybackPresentation.PANORAMA ||
        state.pipeline.pictureFormat.projectionKind.isPanoramic
    ) {
        PlaybackPresentation.PANORAMA
    } else {
        PlaybackPresentation.DOCKED
    }
    val stageSubtitleReservedBottomFraction = ImmersivePlaybackControlsAttachmentPolicy.subtitleReservedBottomFraction(
        presentation = stageSubtitlePresentation,
        controlsVisible = hasPlaybackSurface && state.controlsVisible
    )
    val panoramaControlsAnchor = if (stageSubtitlePresentation == PlaybackPresentation.PANORAMA &&
        stageSubtitleReservedBottomFraction > 0f
    ) {
        val panelHeightMeters = DesignTokens.Window.immersivePanelHeightDp.value * DesignTokens.Window.dpToMetersScale
        val overlayHeightDp = with(density) { immersiveControlsOverlayHeightPx.toDp().value }
        val overlayHeightMeters = if (overlayHeightDp > 0f) {
            overlayHeightDp * DesignTokens.Window.dpToMetersScale
        } else {
            panelHeightMeters * 0.42f
        }
        val controlsTopY = IMMERSIVE_CONTROLS_PANEL_BOTTOM_Y_METERS +
            panelHeightMeters * 0.5f +
            overlayHeightMeters * 0.5f
        Vec3f(0f, controlsTopY, IMMERSIVE_CONTROLS_PANEL_Z_METERS)
    } else {
        null
    }

    SubtitleOverlayRigSync(
        runtime = runtime,
        rig = rig,
        reservedBottomFraction = stageSubtitleReservedBottomFraction,
        panoramaControlsAnchor = panoramaControlsAnchor,
        panoramaControlsDistanceMeters = abs(IMMERSIVE_CONTROLS_PANEL_Z_METERS)
    )

    val immersivePanelSizePx = remember(density) {
        with(density) {
            IntSize(
                DesignTokens.Window.immersivePanelWidthDp.roundToPx(),
                DesignTokens.Window.immersivePanelHeightDp.roundToPx()
            )
        }
    }
    val immersiveSeekFeedbackSizePx = remember(density) {
        with(density) {
            IntSize(
                DesignTokens.SurfaceSeekFeedback.immersivePanelWidthDp.roundToPx(),
                DesignTokens.SurfaceSeekFeedback.immersivePanelHeightDp.roundToPx()
            )
        }
    }
    val immersiveLoadingSizePx = remember(density) {
        with(density) {
            IntSize(
                DesignTokens.LoadingSpinner.panoramaPanelWidth.roundToPx(),
                DesignTokens.LoadingSpinner.panoramaPanelHeight.roundToPx()
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .semantics {
                testTagsAsResourceId = true
                testTag = "ImmersiveStageRoot"
            }
    ) {
        SpatialView(
            modifier = Modifier
                .fillMaxSize()
                .enchronImmersiveSurfaceGesture(
                    context = localContext,
                    targetEntity = rig.interactionRootEntity,
                    runtime = runtime
                ),
            attachments = {
                AttachmentPanel(
                    id = IMMERSIVE_LOADING_INDICATOR_PANEL_ID,
                    size = immersiveLoadingSizePx,
                    alignment = AttachmentPanelComponent.Alignment.CENTER
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        if (showImmersiveLoading) {
                            val isPanorama = state.presentation == PlaybackPresentation.PANORAMA ||
                                state.pipeline.pictureFormat.projectionKind.isPanoramic
                            EnchronLoadingRing(
                                size = if (isPanorama) {
                                    DesignTokens.LoadingSpinner.panoramaSize
                                } else {
                                    DesignTokens.LoadingSpinner.dockedSize
                                },
                                sourceReadBytesPerSecondProvider = { runtime.uiState.value.pipeline.sourceReadBytesPerSecond },
                                modifier = Modifier.semantics { testTag = "PlayerUI-immersive-loading-spinner" }
                            )
                        }
                    }
                }
                AttachmentPanel(
                    id = IMMERSIVE_SEEK_FEEDBACK_PANEL_ID,
                    size = immersiveSeekFeedbackSizePx,
                    alignment = AttachmentPanelComponent.Alignment.CENTER
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        val activePreview = state.surfaceGesturePreview
                        if (activePreview != null) {
                            PlaybackSurfaceSeekFeedbackOverlay(preview = activePreview)
                        }
                    }
                }
                AttachmentPanel(
                    id = IMMERSIVE_CONTROLS_PANEL_ID,
                    size = immersivePanelSizePx,
                    alignment = AttachmentPanelComponent.Alignment.BOTTOM_CENTER
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics {
                                testTagsAsResourceId = true
                                testTag = "ImmersiveControlsPanel"
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
                        ) {
                            if (developerStatsEnabled) {
                                LivePlayerDeveloperStatsHud(runtime = runtime)
                            }
                            AnimatedVisibility(
                                visible = !isStreamingPlayback && state.controlsVisible,
                                enter = EnchronTransitions.chromeFadeIn,
                                exit = EnchronTransitions.chromeFadeOut
                            ) {
                                PlaybackControlOverlay(
                                    state = state,
                                    onTogglePlayPause = { runtime.togglePlayPause() },
                                    onSeekTo = { runtime.seekTo(it) },
                                    onSeekRelative = { deltaUs ->
                                        runtime.seekRelative(deltaUs)
                                    },
                                    onStepFrames = { runtime.stepFrames(it) },
                                    onTogglePrecisionTimeline = { runtime.togglePrecisionTimeline() },
                                    onOpenMenu = { runtime.openMenu(it) },
                                    onSelectAudio = { runtime.selectAudioTrack(it) },
                                    onSelectSubtitle = { runtime.selectSubtitleTrack(it) },
                                    onSetRate = { runtime.setPlaybackRate(it) },
                                    onSelectEpisode = { runtime.selectQueueIndex(it) },
                                    onUpdateDockedPlacement = { h, d, e -> runtime.updateDockedPlacement(h, d, e) },
                                    onResetDockedPlacement = { runtime.resetDockedPlacement() },
                                    onExitImmersive = {
                                        onExitImmersiveStage()
                                    },
                                    onClosePlayback = {
                                        runtime.stopPlayback()
                                        onClosePlayback()
                                    },
                                    onDismissIssue = { runtime.dismissIssue() },
                                    modifier = Modifier.onSizeChanged { size ->
                                        if (size.height > 0) {
                                            immersiveControlsOverlayHeightPx = size.height
                                        }
                                    },
                                    onPrecisionSeekTo = { runtime.seekPrecisionTo(it) },
                                    runtime = runtime
                                )
                            }
                        }
                    }
                }
            },
            initial = { content, attachments ->
                stageSpatialContent = content
                content.addEntity(rig.rootEntity)
                attachments.entity(IMMERSIVE_LOADING_INDICATOR_PANEL_ID)?.let { loadingEntity ->
                    lastAppliedLoadingPose = applyImmersiveLoadingPoseIfChanged(
                        entity = loadingEntity,
                        rig = rig,
                        state = state,
                        previousPose = lastAppliedLoadingPose
                    )
                    if (showImmersiveLoading) {
                        content.addEntity(loadingEntity)
                    }
                }
                attachments.entity(IMMERSIVE_SEEK_FEEDBACK_PANEL_ID)?.let { feedbackEntity ->
                    positionImmersiveSeekFeedbackEntity(feedbackEntity, state, rig.activeDockedScreenPose)
                    if (state.surfaceGesturePreview != null) {
                        content.addEntity(feedbackEntity)
                    }
                }
                attachments.entity(IMMERSIVE_CONTROLS_PANEL_ID)?.let { panelEntity ->
                    panelEntity.components.set(
                        TransformComponent().apply {
                            setPosition(
                                Vector3(
                                    0f,
                                    IMMERSIVE_CONTROLS_PANEL_BOTTOM_Y_METERS,
                                    IMMERSIVE_CONTROLS_PANEL_Z_METERS
                                )
                            )
                        }
                    )
                    val initialVisible = hasPlaybackSurface && ((!isStreamingPlayback && state.controlsVisible) || developerStatsEnabled)
                    panelEntity.components.set(
                        AccessibilityComponent(
                            label = IMMERSIVE_CONTROLS_A11Y_LABEL,
                            value = if (initialVisible) "Visible" else "Hidden"
                        )
                    )
                    lastControlsA11yVisible = initialVisible
                    content.setAccessibilityActions(panelEntity, semanticId = IMMERSIVE_CONTROLS_SEMANTIC_ID) {
                        onClick(label = IMMERSIVE_CONTROLS_TOGGLE_ACTION_LABEL) {
                            runtime.toggleControls()
                            true
                        }
                        customActions = listOf(
                            CustomAccessibilityAction(IMMERSIVE_CONTROLS_PLAY_PAUSE_ACTION_LABEL) {
                                runtime.togglePlayPause()
                                true
                            },
                            CustomAccessibilityAction(IMMERSIVE_CONTROLS_EXIT_ACTION_LABEL) {
                                runtime.exitImmersive()
                                onExitImmersiveStage()
                                true
                            }
                        )
                    }
                    if (initialVisible) {
                        content.addEntity(panelEntity)
                    }
                }
            },
            update = { content, attachments ->
                stageSpatialContent = content
                attachments.entity(IMMERSIVE_LOADING_INDICATOR_PANEL_ID)?.let { loadingEntity ->
                    if (showImmersiveLoading) {
                        lastAppliedLoadingPose = applyImmersiveLoadingPoseIfChanged(
                            entity = loadingEntity,
                            rig = rig,
                            state = state,
                            previousPose = lastAppliedLoadingPose
                        )
                        if (!loadingEntity.hasParent()) {
                            content.addEntity(loadingEntity)
                        }
                    } else if (loadingEntity.hasParent()) {
                        loadingEntity.removeFromParent()
                    }
                }
                attachments.entity(IMMERSIVE_SEEK_FEEDBACK_PANEL_ID)?.let { feedbackEntity ->
                    val poseRevision = stagePoseRevision
                    if (poseRevision >= 0) {
                        positionImmersiveSeekFeedbackEntity(feedbackEntity, state, rig.activeDockedScreenPose)
                    }
                    val showFeedback = state.surfaceGesturePreview != null
                    if (showFeedback && !feedbackEntity.hasParent()) {
                        content.addEntity(feedbackEntity)
                    } else if (!showFeedback && feedbackEntity.hasParent()) {
                        feedbackEntity.removeFromParent()
                    }
                }
                attachments.entity(IMMERSIVE_CONTROLS_PANEL_ID)?.let { panelEntity ->
                    val shouldShow = hasPlaybackSurface && ((!isStreamingPlayback && state.controlsVisible) || developerStatsEnabled)
                    if (lastControlsA11yVisible != shouldShow) {
                        panelEntity.components.set(
                            AccessibilityComponent(
                                label = IMMERSIVE_CONTROLS_A11Y_LABEL,
                                value = if (shouldShow) "Visible" else "Hidden"
                            )
                        )
                        lastControlsA11yVisible = shouldShow
                    }
                    if (shouldShow && !panelEntity.hasParent()) {
                        content.addEntity(panelEntity)
                    } else if (!shouldShow && panelEntity.hasParent()) {
                        panelEntity.removeFromParent()
                    }
                }
            }
        )
    }
}

private fun Modifier.enchronWindowSurfaceGesture(
    runtime: PlaybackRuntime
): Modifier = pointerInput(runtime) {
    val owner = UUID.randomUUID()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true)
        val pointerId = down.id
        val startPos = down.position
        if (!runtime.beginSurfaceGesture(owner)) {
            return@awaitEachGesture
        }
        val scale = PlaybackSurfaceSeekTravel.WINDOW_WIDTH / size.width.toDouble().coerceAtLeast(1.0)
        var finished = false
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                if (!change.pressed) {
                    if (change.isConsumed) {
                        runtime.cancelSurfaceGesture(owner)
                    } else {
                        runtime.endSurfaceGesture(owner)
                    }
                    finished = true
                    break
                }
                if (change.isConsumed) {
                    runtime.cancelSurfaceGesture(owner)
                    finished = true
                    break
                }
                val dx = (change.position.x - startPos.x).toDouble() * scale
                val dy = (change.position.y - startPos.y).toDouble() * scale
                runtime.updateSurfaceGesture(dx, dy, owner)
            }
        } finally {
            if (!finished) {
                runtime.cancelSurfaceGesture(owner)
            }
        }
    }
}

private fun Modifier.enchronImmersiveSurfaceGesture(
    context: android.content.Context,
    targetEntity: com.pico.spatial.core.ecs.Entity,
    runtime: PlaybackRuntime
): Modifier = pointerInput(context, targetEntity, runtime) {
    val owner = UUID.randomUUID()
    var activePointerId: Long? = null
    var startHitPos: Offset3D = Offset3D.Zero
    var crossedDeadzone = false

    detectSpatialPointerEvent(
        context = context,
        targetedToEntity = TargetEntity.hit(targetEntity)
    ) { pointers ->
        if (pointers.isEmpty()) {
            if (activePointerId != null) {
                runtime.cancelSurfaceGesture(owner)
                activePointerId = null
                crossedDeadzone = false
            }
            return@detectSpatialPointerEvent false
        }
        val currentId = activePointerId
        if (currentId == null) {
            val down = pointers.firstOrNull { it.isDownEvent() } ?: return@detectSpatialPointerEvent false
            if (!runtime.beginSurfaceGesture(owner)) {
                return@detectSpatialPointerEvent false
            }
            activePointerId = down.pointerId.value
            startHitPos = down.position3D
            crossedDeadzone = false
            return@detectSpatialPointerEvent true
        }
        val tracked = pointers.firstOrNull { it.pointerId.value == currentId }
        if (tracked == null) {
            runtime.cancelSurfaceGesture(owner)
            activePointerId = null
            crossedDeadzone = false
            return@detectSpatialPointerEvent false
        }
        if (tracked.isUpEvent() || !tracked.pressed) {
            runtime.endSurfaceGesture(owner)
            activePointerId = null
            crossedDeadzone = false
            return@detectSpatialPointerEvent true
        }
        val currentHitPos = tracked.position3D
        val mapped = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = startHitPos.x.toDouble(),
            startHitY = startHitPos.y.toDouble(),
            startHitZ = startHitPos.z.toDouble(),
            currentHitX = currentHitPos.x.toDouble(),
            currentHitY = currentHitPos.y.toDouble(),
            currentHitZ = currentHitPos.z.toDouble(),
            viewportWidthPx = size.width.toDouble(),
            alreadyCrossedDeadzone = crossedDeadzone
        )
        crossedDeadzone = mapped.crossedDeadzone
        runtime.updateSurfaceGesture(mapped.horizontal, mapped.vertical, owner)
        true
    }
}

private fun Modifier.enchronPanoramicDragRotation(
    enabled: Boolean,
    pitchLimitDegrees: Float = 30f,
    sensitivity: Float = 0.005f,
    onRotationChanged: (yawRadians: Float, pitchRadians: Float) -> Unit
): Modifier {
    if (!enabled) return this
    return pointerInput(enabled, pitchLimitDegrees, sensitivity) {
        var yaw = 0f
        var pitch = 0f
        val pitchLimitRad = (pitchLimitDegrees * Math.PI / 180.0).toFloat()
        detectDragGestures { change, dragAmount ->
            change.consume()
            yaw += dragAmount.x * sensitivity
            pitch = (atan((pitch + dragAmount.y * sensitivity).toDouble()).toFloat() * (pitchLimitDegrees / 90f))
                .coerceIn(-pitchLimitRad, pitchLimitRad)
            onRotationChanged(yaw, pitch)
        }
    }
}

private fun resolveImmersiveLoadingPose(
    rig: SpatialVideoRig,
    state: PlaybackUiState
): SpatialOverlayPose {
    val isPanorama = state.presentation == PlaybackPresentation.PANORAMA ||
        state.pipeline.pictureFormat.projectionKind.isPanoramic
    if (isPanorama) {
        return SpatialOverlayPose(
            position = Vector3(0f, IMMERSIVE_PANORAMA_LOADING_Y, IMMERSIVE_PANORAMA_LOADING_Z),
            rotation = Quat(0f, 0f, 0f, 1f)
        )
    }
    rig.dockedLoadingAnchorPose?.let { return it }
    val theta = Math.toRadians(state.dockedElevationDegrees.toDouble()).toFloat()
    val distance = (state.dockedDistanceMeters - IMMERSIVE_DOCKED_LOADING_LIFT_METERS).coerceAtLeast(0.5f)
    return SpatialOverlayPose(
        position = Vector3(
            0f,
            IMMERSIVE_EYE_HEIGHT_Y + distance * sin(theta),
            -distance * cos(theta)
        ),
        rotation = Quat(Vector3(1f, 0f, 0f), theta),
        scale = (distance / 1.8f).coerceIn(1f, 10f)
    )
}

private fun applyImmersiveLoadingPoseIfChanged(
    entity: com.pico.spatial.core.ecs.Entity,
    rig: SpatialVideoRig,
    state: PlaybackUiState,
    previousPose: SpatialOverlayPose?
): SpatialOverlayPose {
    val target = resolveImmersiveLoadingPose(rig, state)
    if (previousPose != null && posesApproximatelyEqual(previousPose, target)) {
        return previousPose
    }
    val tc = entity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
        entity.components.set(it)
    }
    tc.setPosition(target.position)
    tc.setQuaternion(target.rotation)
    tc.setScaleVector(Vector3(target.scale, target.scale, 1f))
    return target
}

private fun posesApproximatelyEqual(a: SpatialOverlayPose, b: SpatialOverlayPose): Boolean {
    return abs(a.position.x - b.position.x) < 1e-4f &&
        abs(a.position.y - b.position.y) < 1e-4f &&
        abs(a.position.z - b.position.z) < 1e-4f &&
        abs(a.rotation.x - b.rotation.x) < 1e-4f &&
        abs(a.rotation.y - b.rotation.y) < 1e-4f &&
        abs(a.rotation.z - b.rotation.z) < 1e-4f &&
        abs(a.rotation.w - b.rotation.w) < 1e-4f &&
        abs(a.scale - b.scale) < 1e-4f
}

private fun positionImmersiveSeekFeedbackEntity(
    entity: com.pico.spatial.core.ecs.Entity,
    state: PlaybackUiState,
    dockedScreenPose: DockedScreenPose?
) {
    val isPanorama = state.presentation == PlaybackPresentation.PANORAMA ||
        state.pipeline.pictureFormat.projectionKind.isPanoramic
    val screenPose = dockedScreenPose?.let { pose ->
        ImmersiveSeekFeedbackScreenPose(
            center = Vec3f(pose.center.x, pose.center.y, pose.center.z),
            forward = Vec3f(pose.forward.x, pose.forward.y, pose.forward.z),
            rotation = Quat4f(pose.rotation.x, pose.rotation.y, pose.rotation.z, pose.rotation.w),
            widthMeters = pose.widthMeters,
            heightMeters = pose.heightMeters
        )
    }
    val resolved = ImmersiveSeekFeedbackPlacement.resolve(
        isPanorama = isPanorama,
        screenPose = screenPose,
        dockedElevationDegrees = state.dockedElevationDegrees
    )
    val tc = entity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
        entity.components.set(it)
    }
    tc.setPosition(Vector3(resolved.position.x, resolved.position.y, resolved.position.z))
    tc.setQuaternion(Quat(resolved.rotation.x, resolved.rotation.y, resolved.rotation.z, resolved.rotation.w))
    tc.setScaleVector(Vector3(resolved.scale, resolved.scale, resolved.scale))
}

private const val IMMERSIVE_EYE_HEIGHT_Y: Float = 1.60f
private const val IMMERSIVE_DOCKED_LOADING_LIFT_METERS: Float = 0.05f
private const val IMMERSIVE_PANORAMA_LOADING_Y: Float = 1.46f
private const val IMMERSIVE_PANORAMA_LOADING_Z: Float = -6.00f
private const val IMMERSIVE_LOADING_INDICATOR_PANEL_ID: String = "immersive_loading_indicator_panel"
private const val IMMERSIVE_CONTROLS_PANEL_ID: String = "immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_PANEL_BOTTOM_Y_METERS: Float = 1.14f
private const val IMMERSIVE_CONTROLS_PANEL_Z_METERS: Float = -1.10f
private const val IMMERSIVE_SEEK_FEEDBACK_PANEL_ID: String = "immersive_seek_feedback_panel"
private const val IMMERSIVE_CONTROLS_SEMANTIC_ID: String = "enchron_immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_A11Y_LABEL: String = "Immersive Playback Controls"
private const val IMMERSIVE_CONTROLS_TOGGLE_ACTION_LABEL: String = "Toggle Playback Controls"
private const val IMMERSIVE_CONTROLS_PLAY_PAUSE_ACTION_LABEL: String = "Play or Pause"
private const val IMMERSIVE_CONTROLS_EXIT_ACTION_LABEL: String = "Exit Immersive Stage"
