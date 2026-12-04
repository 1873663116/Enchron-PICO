package com.xiongzhipeng.enchron.playback

import android.graphics.Bitmap
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import com.pico.spatial.core.ecs.AccessibilityComponent
import com.pico.spatial.core.ecs.AttachmentPanelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.setAccessibilityActions
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import java.nio.ByteBuffer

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
    val safeAspect = state.pipeline.metadata.naturalAspectRatio.takeIf { it > 0.2f && it < 5.0f } ?: (16f / 9f)
    val tapInteraction = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DesignTokens.Surface.playerBackdrop)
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
        if (!useSpatialRig) {
            FlatWindowVideoSurface(
                runtime = runtime,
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

        AnimatedVisibility(
            visible = state.controlsVisible || developerStatsEnabled,
            enter = EnchronTransitions.chromeFadeIn,
            exit = EnchronTransitions.chromeFadeOut,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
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
                        onSelectEpisode = { runtime.selectQueueIndex(it) }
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
                    onSeekRelative = { runtime.seekRelative(it) },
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
    aspectRatio: Float,
    subtitleFrame: SubtitleOverlayFrame?,
    modifier: Modifier = Modifier
) {
    DisposableEffect(runtime) {
        runtime.attachSpatialAudioEntity(null)
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.WINDOW)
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
                            runtime.attachSurface(SurfaceOwnerKind.WINDOW, holder.surface)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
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

    DisposableEffect(rig) {
        val acquired = rig.acquireSurface()
        acquired?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.WINDOW, acquired)
            rig.close()
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val targetWidthMeters = (maxWidth.value * DesignTokens.Window.dpToMetersScale)
            .coerceAtLeast(DesignTokens.Window.playerFlatFallbackWidthMeters * 0.4f)
        val targetHeightMeters = (maxHeight.value * DesignTokens.Window.dpToMetersScale)
            .coerceAtLeast(DesignTokens.Window.playerFlatFallbackHeightMeters * 0.4f)
        val fitHeight = minOf(targetHeightMeters, targetWidthMeters / aspectRatio)
        val fitWidth = fitHeight * aspectRatio

        LaunchedEffect(
            state.presentation,
            state.pipeline.pictureFormat,
            fitWidth,
            fitHeight
        ) {
            if (state.presentation == PlaybackPresentation.PORTAL || state.pipeline.pictureFormat.projectionKind.isPanoramic) {
                rig.configureForPortalWindow(state.pipeline.pictureFormat)
            } else {
                rig.configureForFlatWindow(
                    widthMeters = fitWidth,
                    heightMeters = fitHeight,
                    cornerRadiusMeters = DesignTokens.Window.playerCornerRadiusMeters,
                    pictureFormat = state.pipeline.pictureFormat
                )
            }
        }

        LaunchedEffect(subtitleFrame) {
            rig.updateSubtitleOverlay(subtitleFrame)
        }

        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                content.addEntity(rig.rootEntity)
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

    DisposableEffect(rig) {
        val acquired = rig.acquireSurface()
        acquired?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.STAGE, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.STAGE, acquired)
            rig.close()
        }
    }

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
        state.dockedElevationDegrees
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
            stageElevationDegrees = state.dockedElevationDegrees
        )
    }

    LaunchedEffect(subtitleFrame) {
        rig.updateSubtitleOverlay(subtitleFrame)
    }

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
            .clickable { runtime.toggleControls() }
            .semantics {
                testTagsAsResourceId = true
                testTag = "ImmersiveStageRoot"
            }
    ) {
        SpatialView(
            modifier = Modifier.fillMaxSize(),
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
                                    onSeekRelative = { runtime.seekRelative(it) },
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
                    if (state.controlsVisible || developerStatsEnabled) {
                        content.addEntity(panelEntity)
                    }
                }
            },
            update = { content, attachments ->
                attachments.entity(IMMERSIVE_CONTROLS_PANEL_ID)?.let { panelEntity ->
                    val shouldShow = state.controlsVisible || developerStatsEnabled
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

private const val IMMERSIVE_CONTROLS_PANEL_ID: String = "immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_SEMANTIC_ID: String = "enchron_immersive_controls_panel"
private const val IMMERSIVE_CONTROLS_A11Y_LABEL: String = "Immersive Playback Controls"
private const val IMMERSIVE_CONTROLS_TOGGLE_ACTION_LABEL: String = "Toggle Playback Controls"
private const val IMMERSIVE_CONTROLS_PLAY_PAUSE_ACTION_LABEL: String = "Play or Pause"
private const val IMMERSIVE_CONTROLS_EXIT_ACTION_LABEL: String = "Exit Immersive Stage"
