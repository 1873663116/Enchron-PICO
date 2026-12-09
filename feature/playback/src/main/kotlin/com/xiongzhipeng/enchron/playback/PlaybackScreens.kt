package com.xiongzhipeng.enchron.playback

import android.graphics.Bitmap
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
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
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.layout.depth
import com.pico.spatial.ui.foundation.layout.offset
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PlayerWindowScreen(
    runtime: PlaybackRuntime,
    onEnterImmersiveStage: () -> Unit,
    onClosePlayerWindow: () -> Unit,
    modifier: Modifier = Modifier,
    developerStatsEnabled: Boolean = false
) {
    val state by runtime.uiState.collectAsState()
    val subtitleFrame by runtime.subtitleFrame.collectAsState()
    val useSpatialRig = state.presentation == PlaybackPresentation.PORTAL ||
        state.pipeline.pictureFormat.projectionKind.isPanoramic ||
        state.pipeline.pictureFormat.viewPackingKind != VideoViewPackingKind.MONO
    val geometryPolicy = remember(
        state.presentation,
        state.pipeline.metadata.width,
        state.pipeline.metadata.height,
        state.pipeline.pictureFormat.viewPackingKind,
        state.pipeline.pictureFormat.aspectRatioOverride,
        state.externalSession
    ) {
        WindowPlaybackGeometryPolicy.resolveForUiState(state)
    }
    val safeAspect = geometryPolicy.aspectRatio
    val tapInteraction = remember { MutableInteractionSource() }
    val isAudioOnly = state.externalSession == null &&
        state.pipeline.metadata.width <= 0 &&
        state.pipeline.metadata.audioTracks.isNotEmpty()
    var seekFeedbackSeconds by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(seekFeedbackSeconds) {
        if (seekFeedbackSeconds != null) {
            delay(900L)
            seekFeedbackSeconds = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DesignTokens.Surface.playerBackdrop)
            .onSizeChanged { size ->
                RenderDiagnostics.lastContainerWidthPx = size.width
                RenderDiagnostics.lastContainerHeightPx = size.height
            }
            .clickable(
                interactionSource = tapInteraction,
                indication = null
            ) {
                runtime.toggleControls()
            }
            .semantics {
                testTagsAsResourceId = true
                testTag = "PlayerWindowRoot"
            }
    ) {
        if (isAudioOnly) {
            AudioSpectrumVisualizer(
                isPlaying = state.pipeline.status == PlaybackPipelineStatus.RUNNING,
                modifier = Modifier.align(Alignment.Center)
            )
        } else if (!useSpatialRig) {
            FlatWindowVideoSurface(
                runtime = runtime,
                state = state,
                aspectRatio = safeAspect,
                subtitleFrame = subtitleFrame,
                modifier = Modifier.align(Alignment.Center)
            )
        } else {
            SpatialWindowVideoSurface(
                runtime = runtime,
                state = state,
                aspectRatio = safeAspect,
                subtitleFrame = subtitleFrame,
                modifier = Modifier.fillMaxSize()
            )
        }

        val activeSeekDelta = seekFeedbackSeconds
        if (activeSeekDelta != null) {
            SurfaceSeekFeedbackBadge(
                deltaSeconds = activeSeekDelta,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        AnimatedVisibility(
            visible = state.controlsVisible || developerStatsEnabled,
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
                    PlayerDeveloperStatsHud(state = state)
                }
                if (state.controlsVisible) {
                    PlayerTopChromeBar(
                        state = state,
                        onClosePlayback = {
                            runtime.stopPlayback()
                            onClosePlayerWindow()
                        },
                        onToggleImmersive = {
                            runtime.enterImmersive()
                            onEnterImmersiveStage()
                        },
                        onSelectEnvironmentAndEnter = { env, appearance ->
                            runtime.setEnvironment(env)
                            if (appearance != null) {
                                runtime.setAppearance(appearance)
                            }
                            runtime.enterImmersive(env)
                            onEnterImmersiveStage()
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
                visible = state.controlsVisible,
                enter = EnchronTransitions.chromeFadeIn,
                exit = EnchronTransitions.chromeFadeOut
            ) {
                WindowPlaybackBottomDeck(
                    state = state,
                    onTogglePlayPause = { runtime.togglePlayPause() },
                    onSeekTo = { runtime.seekTo(it) },
                    onSeekRelative = { deltaUs ->
                        seekFeedbackSeconds = (deltaUs / 1_000_000L).toInt()
                        runtime.seekRelative(deltaUs)
                    },
                    onStepFrames = { runtime.stepFrames(it) },
                    onTogglePrecisionTimeline = { runtime.togglePrecisionTimeline() },
                    onClosePlayback = {
                        runtime.stopPlayback()
                        onClosePlayerWindow()
                    },
                    onDismissIssue = { runtime.dismissIssue() }
                )
            }
        }
    }
}

@Composable
private fun FlatWindowVideoSurface(
    runtime: PlaybackRuntime,
    state: PlaybackUiState,
    aspectRatio: Float,
    subtitleFrame: SubtitleOverlayFrame?,
    modifier: Modifier = Modifier
) {
    var holderSurface by remember { mutableStateOf<android.view.Surface?>(null) }

    DisposableEffect(runtime) {
        RenderDiagnostics.lastRenderPath = "flat"
        runtime.attachSpatialAudioEntity(null)
        onDispose {
            holderSurface = null
            runtime.detachSurface(SurfaceOwnerKind.WINDOW)
        }
    }

    LaunchedEffect(state.presentation, state.pipeline.surfaceOwner, holderSurface) {
        val surface = holderSurface ?: return@LaunchedEffect
        if (!state.presentation.usesImmersiveStage && state.pipeline.surfaceOwner != SurfaceOwnerKind.WINDOW) {
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
            runtime.attachSpatialAudioEntity(null)
        }
    }

    val subtitleBitmap = remember(subtitleFrame?.changeId) {
        subtitleFrame?.let { frame ->
            runCatching {
                val bmp = Bitmap.createBitmap(frame.canvasWidth, frame.canvasHeight, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
                bmp.asImageBitmap()
            }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .aspectRatio(aspectRatio)
            .fillMaxSize()
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            holderSurface = holder.surface
                            runtime.attachSurface(SurfaceOwnerKind.WINDOW, holder.surface)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            holderSurface = null
                            runtime.detachSurface(SurfaceOwnerKind.WINDOW, holder.surface)
                        }
                    })
                }
            }
        )

        if (subtitleBitmap != null) {
            Image(
                bitmap = subtitleBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
private fun SpatialWindowVideoSurface(
    runtime: PlaybackRuntime,
    state: PlaybackUiState,
    aspectRatio: Float,
    subtitleFrame: SubtitleOverlayFrame?,
    modifier: Modifier = Modifier
) {
    val rig = remember { SpatialVideoRig() }
    val density = LocalDensity.current
    var containerSizePx by remember { mutableStateOf(IntSize.Zero) }
    var spatialContent by remember { mutableStateOf<SpatialViewContent?>(null) }
    var measuredMeters by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var measuredCenterOffset by remember { mutableStateOf(Vector3(0f, 0f, 0f)) }
    var measuredCornerRadiusMeters by remember { mutableStateOf(DesignTokens.Window.windowCornerRadiusMeters) }
    var dragYawRadians by remember { mutableFloatStateOf(0f) }
    var dragPitchRadians by remember { mutableFloatStateOf(0f) }
    val dragRotationEnabled = state.pipeline.pictureFormat.projectionKind.isPanoramic

    fun syncPhysicalMetrics(content: SpatialViewContent, sizePx: IntSize) {
        if (sizePx.width <= 0 || sizePx.height <= 0) return
        val converted = runCatching {
            content.convertSize(
                Vector3(sizePx.width.toFloat(), sizePx.height.toFloat(), 0f),
                ViewCoordinateSpace.Local,
                content.localSpatialCoordinateSpace
            )
        }.getOrNull()
        val availW = converted?.x?.let { abs(it) }?.takeIf { it.isFinite() && it > 0.05f }
            ?: (sizePx.width / density.density * DesignTokens.Window.dpToMetersScale)
        val availH = converted?.y?.let { abs(it) }?.takeIf { it.isFinite() && it > 0.05f }
            ?: (sizePx.height / density.density * DesignTokens.Window.dpToMetersScale)
        val prev = measuredMeters
        if (prev == null || abs(prev.first - availW) > 1e-4f || abs(prev.second - availH) > 1e-4f) {
            measuredMeters = availW to availH
        }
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

    var acquiredSurface by remember(rig) { mutableStateOf<android.view.Surface?>(null) }

    DisposableEffect(rig) {
        val acquired = rig.acquireSurface()
        acquiredSurface = acquired
        acquired?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        if (runtime.uiState.value.controlsVisible) runtime.summonControls()
        onDispose {
            acquiredSurface = null
            runtime.detachSurface(SurfaceOwnerKind.WINDOW, acquired)
            rig.close()
        }
    }

    LaunchedEffect(state.presentation, state.pipeline.surfaceOwner, acquiredSurface) {
        val surface = acquiredSurface ?: return@LaunchedEffect
        if (!state.presentation.usesImmersiveStage && state.pipeline.surfaceOwner != SurfaceOwnerKind.WINDOW) {
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
            runtime.attachSpatialAudioEntity(rig.screenEntity)
        }
    }

    LaunchedEffect(spatialContent, containerSizePx, density) {
        val content = spatialContent ?: return@LaunchedEffect
        syncPhysicalMetrics(content, containerSizePx)
    }

    LaunchedEffect(
        state.presentation,
        state.pipeline.pictureFormat,
        aspectRatio,
        measuredMeters,
        measuredCenterOffset,
        measuredCornerRadiusMeters,
        containerSizePx
    ) {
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
        if (state.presentation == PlaybackPresentation.PORTAL || state.pipeline.pictureFormat.projectionKind.isPanoramic) {
            rig.configureForPortalWindow(
                pictureFormat = state.pipeline.pictureFormat,
                widthMeters = fit.widthMeters,
                heightMeters = fit.heightMeters,
                cornerRadiusMeters = measuredCornerRadiusMeters,
                centerOffset = measuredCenterOffset
            )
        } else {
            rig.configureForFlatWindow(
                widthMeters = fit.widthMeters,
                heightMeters = fit.heightMeters,
                pictureFormat = state.pipeline.pictureFormat,
                centerOffset = measuredCenterOffset
            )
        }
    }

    LaunchedEffect(subtitleFrame) {
        rig.updateSubtitleOverlay(subtitleFrame)
    }

    LaunchedEffect(dragYawRadians, dragPitchRadians, dragRotationEnabled) {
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
                content.addEntity(rig.rootEntity)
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ImmersiveCinemaStage(
    runtime: PlaybackRuntime,
    onExitImmersiveStage: () -> Unit,
    onClosePlayback: () -> Unit,
    modifier: Modifier = Modifier,
    developerStatsEnabled: Boolean = false
) {
    val state by runtime.uiState.collectAsState()
    val subtitleFrame by runtime.subtitleFrame.collectAsState()
    val rig = remember { SpatialVideoRig() }
    var seekFeedbackSeconds by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(seekFeedbackSeconds) {
        if (seekFeedbackSeconds != null) {
            delay(900L)
            seekFeedbackSeconds = null
        }
    }

    DisposableEffect(rig) {
        val acquired = rig.acquireSurface()
        acquired?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.STAGE, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        if (runtime.uiState.value.controlsVisible) runtime.summonControls()
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.STAGE, acquired)
            rig.close()
        }
    }

    val isStreamingPlayback = state.externalSession != null
    val hasPlaybackSurface = state.isActive || isStreamingPlayback
    LaunchedEffect(
        state.presentation,
        state.environment,
        state.appearance,
        state.pipeline.pictureFormat,
        state.pipeline.metadata.naturalAspectRatio,
        state.reflectionLod,
        state.reflectionGain,
        state.dockedHeightMeters,
        state.dockedDistanceMeters,
        state.dockedElevationDegrees,
        isStreamingPlayback,
        hasPlaybackSurface
    ) {
        rig.configureForImmersiveStage(
            presentation = state.presentation,
            environment = state.environment,
            appearance = state.appearance,
            pictureFormat = state.pipeline.pictureFormat,
            reflectionLod = state.reflectionLod,
            reflectionGain = state.reflectionGain,
            aspectRatio = state.pipeline.metadata.naturalAspectRatio,
            stageDistanceMeters = state.dockedDistanceMeters,
            stageViewerHeightMeters = state.dockedHeightMeters,
            stageElevationDegrees = state.dockedElevationDegrees,
            enableInteractionSurface = hasPlaybackSurface && !(state.presentation == PlaybackPresentation.DOCKED && isStreamingPlayback),
            showVideoScreen = hasPlaybackSurface
        )
    }

    LaunchedEffect(subtitleFrame) {
        rig.updateSubtitleOverlay(subtitleFrame)
    }

    val context = LocalContext.current
    val density = LocalDensity.current
    val immersivePanelSizePx = remember(density) {
        with(density) {
            IntSize(
                DesignTokens.Window.immersivePanelWidthDp.roundToPx(),
                DesignTokens.Window.immersivePanelHeightDp.roundToPx()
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
                .pointerInput(context, rig) {
                    detectSpatialTapGesture(
                        context = context,
                        targetedToEntity = TargetEntity.hit(rig.interactionRootEntity)
                    ) {
                        runtime.handleImmersiveSurfaceTap()
                    }
                },
            attachments = {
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
                            val activeImmersiveSeek = seekFeedbackSeconds
                            if (activeImmersiveSeek != null) {
                                SurfaceSeekFeedbackBadge(deltaSeconds = activeImmersiveSeek)
                            }
                            if (developerStatsEnabled) {
                                PlayerDeveloperStatsHud(state = state)
                            }
                            AnimatedVisibility(
                                visible = state.controlsVisible,
                                enter = EnchronTransitions.chromeFadeIn,
                                exit = EnchronTransitions.chromeFadeOut
                            ) {
                                PlaybackControlOverlay(
                                    state = state,
                                    onTogglePlayPause = { runtime.togglePlayPause() },
                                    onSeekTo = { runtime.seekTo(it) },
                                    onSeekRelative = { deltaUs ->
                        seekFeedbackSeconds = (deltaUs / 1_000_000L).toInt()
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
                                        runtime.exitImmersive()
                                        onExitImmersiveStage()
                                    },
                                    onClosePlayback = {
                                        runtime.stopPlayback()
                                        onClosePlayback()
                                    },
                                    onDismissIssue = { runtime.dismissIssue() }
                                )
                            }
                        }
                    }
                }
            },
            initial = { content, attachments ->
                content.addEntity(rig.rootEntity)
                attachments.entity(IMMERSIVE_CONTROLS_PANEL_ID)?.let { panelEntity ->
                    panelEntity.components.set(
                        TransformComponent().apply {
                            setPosition(Vector3(0f, 1.14f, -1.10f))
                        }
                    )
                    panelEntity.components.set(
                        AccessibilityComponent(
                            label = IMMERSIVE_CONTROLS_A11Y_LABEL,
                            value = if (state.controlsVisible || developerStatsEnabled) "Visible" else "Hidden"
                        )
                    )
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
                    if (hasPlaybackSurface && (state.controlsVisible || developerStatsEnabled)) {
                        content.addEntity(panelEntity)
                    }
                }
            },
            update = { content, attachments ->
                attachments.entity(IMMERSIVE_CONTROLS_PANEL_ID)?.let { panelEntity ->
                    val shouldShow = hasPlaybackSurface && (state.controlsVisible || developerStatsEnabled)
                    panelEntity.components.set(
                        AccessibilityComponent(
                            label = IMMERSIVE_CONTROLS_A11Y_LABEL,
                            value = if (shouldShow) "Visible" else "Hidden"
                        )
                    )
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

private const val IMMERSIVE_CONTROLS_PANEL_ID: String = "immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_SEMANTIC_ID: String = "enchron_immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_A11Y_LABEL: String = "Immersive Playback Controls"
private const val IMMERSIVE_CONTROLS_TOGGLE_ACTION_LABEL: String = "Toggle Playback Controls"
private const val IMMERSIVE_CONTROLS_PLAY_PAUSE_ACTION_LABEL: String = "Play or Pause"
private const val IMMERSIVE_CONTROLS_EXIT_ACTION_LABEL: String = "Exit Immersive Stage"
