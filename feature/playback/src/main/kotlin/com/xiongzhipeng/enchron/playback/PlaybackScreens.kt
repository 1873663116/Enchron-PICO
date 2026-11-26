package com.xiongzhipeng.enchron.playback

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import com.pico.spatial.ui.foundation.content.SpatialView
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind

@Composable
fun PlayerWindowScreen(
    runtime: PlaybackRuntime,
    onEnterImmersiveStage: () -> Unit,
    onClosePlayerWindow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by runtime.uiState.collectAsState()
    val subtitleFrame by runtime.subtitleFrame.collectAsState()
    val rig = remember { SpatialVideoRig() }

    DisposableEffect(rig) {
        rig.acquireSurface()?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.WINDOW, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.WINDOW)
            rig.close()
        }
    }

    LaunchedEffect(state.presentation, state.pipeline.pictureFormat, state.pipeline.metadata.naturalAspectRatio) {
        if (state.presentation == PlaybackPresentation.PORTAL) {
            rig.configureForPortalWindow(state.pipeline.pictureFormat)
        } else {
            rig.configureForFlatWindow(state.pipeline.metadata.naturalAspectRatio, state.pipeline.pictureFormat)
        }
    }

    LaunchedEffect(subtitleFrame) {
        rig.updateSubtitleOverlay(subtitleFrame)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable { runtime.summonControls() }
            .semantics { testTag = "PlayerWindowRoot" }
    ) {
        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                content.addEntity(rig.rootEntity)
            }
        )

        if (state.controlsVisible) {
            PlaybackControlOverlay(
                state = state,
                onTogglePlayPause = { runtime.togglePlayPause() },
                onSeekTo = { runtime.seekTo(it) },
                onSeekRelative = { runtime.seekRelative(it) },
                onStepFrames = { runtime.stepFrames(it) },
                onNext = { runtime.playNextInQueue() },
                onPrevious = { runtime.playPreviousInQueue() },
                onTogglePrecisionTimeline = { runtime.togglePrecisionTimeline() },
                onOpenMenu = { runtime.openMenu(it) },
                onSelectAudio = { runtime.selectAudioTrack(it) },
                onSelectSubtitle = { runtime.selectSubtitleTrack(it) },
                onUpdatePictureFormat = { runtime.setPictureFormat(it) },
                onSetRate = { runtime.setPlaybackRate(it) },
                onSelectEnvironment = { runtime.setEnvironment(it) },
                onSelectAppearance = { runtime.setAppearance(it) },
                onUpdateReflection = { lod, gain -> runtime.setReflectionTuning(lod, gain) },
                onToggleImmersive = {
                    runtime.enterImmersive()
                    onEnterImmersiveStage()
                },
                onClosePlayback = {
                    runtime.stopPlayback()
                    onClosePlayerWindow()
                },
                onDismissIssue = { runtime.dismissIssue() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = DesignTokens.Spacing.xl)
            )
        }
    }
}

@Composable
fun ImmersiveCinemaStage(
    runtime: PlaybackRuntime,
    onExitImmersiveStage: () -> Unit,
    onClosePlayback: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by runtime.uiState.collectAsState()
    val subtitleFrame by runtime.subtitleFrame.collectAsState()
    val rig = remember { SpatialVideoRig() }

    DisposableEffect(rig) {
        rig.acquireSurface()?.let { surface ->
            runtime.attachSurface(SurfaceOwnerKind.STAGE, surface)
        }
        runtime.attachSpatialAudioEntity(rig.screenEntity)
        onDispose {
            runtime.detachSurface(SurfaceOwnerKind.STAGE)
            rig.close()
        }
    }

    LaunchedEffect(
        state.presentation,
        state.environment,
        state.appearance,
        state.pipeline.pictureFormat,
        state.reflectionLod,
        state.reflectionGain
    ) {
        rig.configureForImmersiveStage(
            presentation = state.presentation,
            environment = state.environment,
            appearance = state.appearance,
            pictureFormat = state.pipeline.pictureFormat,
            reflectionLod = state.reflectionLod,
            reflectionGain = state.reflectionGain
        )
    }

    LaunchedEffect(subtitleFrame) {
        rig.updateSubtitleOverlay(subtitleFrame)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable { runtime.summonControls() }
            .semantics { testTag = "ImmersiveStageRoot" }
    ) {
        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                content.addEntity(rig.rootEntity)
            }
        )

        if (state.controlsVisible) {
            PlaybackControlOverlay(
                state = state,
                onTogglePlayPause = { runtime.togglePlayPause() },
                onSeekTo = { runtime.seekTo(it) },
                onSeekRelative = { runtime.seekRelative(it) },
                onStepFrames = { runtime.stepFrames(it) },
                onNext = { runtime.playNextInQueue() },
                onPrevious = { runtime.playPreviousInQueue() },
                onTogglePrecisionTimeline = { runtime.togglePrecisionTimeline() },
                onOpenMenu = { runtime.openMenu(it) },
                onSelectAudio = { runtime.selectAudioTrack(it) },
                onSelectSubtitle = { runtime.selectSubtitleTrack(it) },
                onUpdatePictureFormat = { runtime.setPictureFormat(it) },
                onSetRate = { runtime.setPlaybackRate(it) },
                onSelectEnvironment = { runtime.setEnvironment(it) },
                onSelectAppearance = { runtime.setAppearance(it) },
                onUpdateReflection = { lod, gain -> runtime.setReflectionTuning(lod, gain) },
                onToggleImmersive = {
                    runtime.exitImmersive()
                    onExitImmersiveStage()
                },
                onClosePlayback = {
                    runtime.stopPlayback()
                    onClosePlayback()
                },
                onDismissIssue = { runtime.dismissIssue() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = DesignTokens.Spacing.xxl)
            )
        }
    }
}
