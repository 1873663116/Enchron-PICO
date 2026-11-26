package com.xiongzhipeng.enchron.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.xiongzhipeng.enchron.designsystem.AnchoredMenuPanel
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronCenterSlider
import com.xiongzhipeng.enchron.designsystem.EnchronDetentedRangeSlider
import com.xiongzhipeng.enchron.designsystem.EnchronMenuRow
import com.xiongzhipeng.enchron.designsystem.EnchronPillButton
import com.xiongzhipeng.enchron.designsystem.EnchronRangeSlider
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.enchronWindowGlass
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind

@Composable
fun PlaybackControlOverlay(
    state: PlaybackUiState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long) -> Unit,
    onStepFrames: (Int) -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onTogglePrecisionTimeline: () -> Unit,
    onOpenMenu: (PlayerMenuRoute) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int?) -> Unit,
    onUpdatePictureFormat: (com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat) -> Unit,
    onSetRate: (Float) -> Unit,
    onSelectEnvironment: (CinemaEnvironmentId) -> Unit,
    onSelectAppearance: (EnvironmentAppearance) -> Unit,
    onUpdateReflection: (Float, Float) -> Unit,
    onToggleImmersive: () -> Unit,
    onClosePlayback: () -> Unit,
    onDismissIssue: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .width(DesignTokens.ControlBar.outerWidth)
            .semantics { testTag = "PlaybackControlOverlay" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        val issue = state.activeIssue
        if (issue != null) {
            EnchronStatusBanner(
                title = issue.title,
                detail = issue.detail,
                isError = true,
                actionLabel = if (issue.locksPlaybackUntilStopped) "Stop" else "Dismiss",
                onAction = if (issue.locksPlaybackUntilStopped) onClosePlayback else onDismissIssue,
                tag = "PlaybackIssueBanner_${issue.code}"
            )
        }

        if (state.activeMenu != PlayerMenuRoute.NONE) {
            AnchoredPlayerMenu(
                state = state,
                onOpenMenu = onOpenMenu,
                onSelectAudio = onSelectAudio,
                onSelectSubtitle = onSelectSubtitle,
                onUpdatePictureFormat = onUpdatePictureFormat,
                onSetRate = onSetRate,
                onSelectEnvironment = onSelectEnvironment,
                onSelectAppearance = onSelectAppearance,
                onUpdateReflection = onUpdateReflection
            )
        }

        if (state.precisionTimelineExpanded) {
            PrecisionTimelineBar(
                state = state,
                onSeekTo = onSeekTo,
                onStepFrames = onStepFrames
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DesignTokens.ShapeToken.panel)
                .enchronWindowGlass()
                .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, DesignTokens.ShapeToken.panel)
                .padding(horizontal = DesignTokens.ControlBar.paddingH, vertical = DesignTokens.ControlBar.paddingV)
                .semantics { testTag = "PlaybackControlBar" },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.currentItem?.title ?: state.externalSession?.title ?: "Enchron",
                    color = DesignTokens.Surface.selectionHeaderText,
                    style = PicoTheme.typography.titleSmall
                )
                Text(
                    text = "${formatTimeUs(state.pipeline.positionUs)} / ${formatTimeUs(state.pipeline.durationUs)}",
                    color = DesignTokens.Surface.supportingText,
                    style = PicoTheme.typography.bodySmall
                )
            }

            if (state.externalSession == null) {
                val dur = state.pipeline.durationUs.coerceAtLeast(1L)
                val fraction = (state.pipeline.positionUs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                EnchronRangeSlider(
                    value = fraction,
                    enabled = !state.isPlaybackLocked,
                    tag = "PlaybackScrubSlider",
                    onValueChange = { f -> onSeekTo((f * dur.toFloat()).toLong()) }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                EnchronPillButton(
                    label = "Close",
                    destructive = true,
                    tag = "PlaybackCloseButton",
                    onClick = onClosePlayback
                )
                if (state.hasPreviousInQueue) {
                    EnchronPillButton(label = "Prev", onClick = onPrevious)
                }
                if (state.externalSession == null) {
                    EnchronPillButton(
                        label = "-10s",
                        enabled = !state.isPlaybackLocked,
                        onClick = { onSeekRelative(-10_000_000L) }
                    )
                    val isPlaying = state.pipeline.status == PlaybackPipelineStatus.RUNNING
                    EnchronPillButton(
                        label = if (isPlaying) "Pause" else "Play",
                        selected = isPlaying,
                        enabled = !state.isPlaybackLocked,
                        tag = "PlaybackPlayPauseButton",
                        onClick = onTogglePlayPause
                    )
                    EnchronPillButton(
                        label = "+10s",
                        enabled = !state.isPlaybackLocked,
                        onClick = { onSeekRelative(10_000_000L) }
                    )
                }
                if (state.hasNextInQueue) {
                    EnchronPillButton(label = "Next", onClick = onNext)
                }
                if (state.externalSession == null) {
                    EnchronPillButton(
                        label = "Frames",
                        selected = state.precisionTimelineExpanded,
                        onClick = onTogglePrecisionTimeline
                    )
                }
                EnchronPillButton(
                    label = "Menu",
                    selected = state.activeMenu != PlayerMenuRoute.NONE,
                    tag = "PlaybackMenuButton",
                    onClick = {
                        onOpenMenu(if (state.activeMenu == PlayerMenuRoute.NONE) PlayerMenuRoute.ROOT else PlayerMenuRoute.NONE)
                    }
                )
                EnchronPillButton(
                    label = if (state.presentation.usesImmersiveStage) "Window" else "Theater",
                    selected = state.presentation.usesImmersiveStage,
                    tag = "PlaybackImmersiveToggleButton",
                    onClick = onToggleImmersive
                )
            }
        }
    }
}

@Composable
private fun PrecisionTimelineBar(
    state: PlaybackUiState,
    onSeekTo: (Long) -> Unit,
    onStepFrames: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DesignTokens.ShapeToken.card)
            .background(DesignTokens.PrecisionTimeline.filmStripBase)
            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, DesignTokens.ShapeToken.card)
            .padding(DesignTokens.Spacing.md)
            .semantics { testTag = "PrecisionTimelineBar" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Frame Timeline (${state.pipeline.metadata.fps.toInt().coerceAtLeast(24)} fps)",
                color = DesignTokens.PrecisionTimeline.timecodeColor,
                style = PicoTheme.typography.labelMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                EnchronPillButton(label = "-1f", tag = "StepBackFrameButton", onClick = { onStepFrames(-1) })
                EnchronPillButton(label = "+1f", tag = "StepForwardFrameButton", onClick = { onStepFrames(1) })
            }
        }
        val dur = state.pipeline.durationUs.coerceAtLeast(1L)
        val fraction = (state.pipeline.positionUs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        EnchronRangeSlider(
            value = fraction,
            onValueChange = { f -> onSeekTo((f * dur.toFloat()).toLong()) }
        )
    }
}

@Composable
private fun AnchoredPlayerMenu(
    state: PlaybackUiState,
    onOpenMenu: (PlayerMenuRoute) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int?) -> Unit,
    onUpdatePictureFormat: (com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat) -> Unit,
    onSetRate: (Float) -> Unit,
    onSelectEnvironment: (CinemaEnvironmentId) -> Unit,
    onSelectAppearance: (EnvironmentAppearance) -> Unit,
    onUpdateReflection: (Float, Float) -> Unit
) {
    when (state.activeMenu) {
        PlayerMenuRoute.ROOT -> {
            AnchoredMenuPanel(title = "Playback Options", tag = "AnchoredMenuRoot") {
                EnchronMenuRow(
                    label = "Audio Tracks",
                    value = "${state.pipeline.metadata.audioTracks.size}",
                    onClick = { onOpenMenu(PlayerMenuRoute.AUDIO_TRACKS) }
                )
                EnchronMenuRow(
                    label = "Subtitles",
                    value = state.pipeline.subtitleOutcome.name,
                    onClick = { onOpenMenu(PlayerMenuRoute.SUBTITLE_TRACKS) }
                )
                EnchronMenuRow(
                    label = "Picture Format",
                    value = "${state.pipeline.pictureFormat.projectionKind.name} / ${state.pipeline.pictureFormat.viewPackingKind.name}",
                    onClick = { onOpenMenu(PlayerMenuRoute.PICTURE_FORMAT) }
                )
                EnchronMenuRow(
                    label = "Playback Speed",
                    value = "${state.pipeline.playbackRate}x",
                    onClick = { onOpenMenu(PlayerMenuRoute.PLAYBACK_SPEED) }
                )
                EnchronMenuRow(
                    label = "Environments",
                    value = state.environment.name,
                    onClick = { onOpenMenu(PlayerMenuRoute.ENVIRONMENTS) }
                )
            }
        }
        PlayerMenuRoute.AUDIO_TRACKS -> {
            AnchoredMenuPanel(
                title = "Audio Tracks",
                onBack = { onOpenMenu(PlayerMenuRoute.ROOT) }
            ) {
                state.pipeline.metadata.audioTracks.forEach { track ->
                    EnchronMenuRow(
                        label = track.title,
                        value = "${track.channels}ch ${track.codecName}",
                        selected = track.streamIndex == state.pipeline.selectedAudioStreamIndex,
                        onClick = { onSelectAudio(track.streamIndex) }
                    )
                }
            }
        }
        PlayerMenuRoute.SUBTITLE_TRACKS -> {
            AnchoredMenuPanel(
                title = "Subtitles",
                onBack = { onOpenMenu(PlayerMenuRoute.ROOT) }
            ) {
                EnchronMenuRow(
                    label = "Off",
                    selected = state.pipeline.selectedSubtitleStreamIndex < 0,
                    onClick = { onSelectSubtitle(null) }
                )
                state.pipeline.metadata.subtitleTracks.forEach { track ->
                    EnchronMenuRow(
                        label = track.title,
                        value = track.codecName,
                        selected = track.streamIndex == state.pipeline.selectedSubtitleStreamIndex,
                        onClick = { onSelectSubtitle(track.streamIndex) }
                    )
                }
            }
        }
        PlayerMenuRoute.PICTURE_FORMAT -> {
            val fmt = state.pipeline.pictureFormat
            AnchoredMenuPanel(
                title = "Picture Format",
                onBack = { onOpenMenu(PlayerMenuRoute.ROOT) }
            ) {
                VideoProjectionKind.entries.forEach { proj ->
                    EnchronMenuRow(
                        label = "Projection: ${proj.name}",
                        selected = fmt.projectionKind == proj,
                        onClick = { onUpdatePictureFormat(fmt.copy(projectionKind = proj)) }
                    )
                }
                VideoViewPackingKind.entries.forEach { pack ->
                    EnchronMenuRow(
                        label = "Stereo: ${pack.name}",
                        selected = fmt.viewPackingKind == pack,
                        onClick = { onUpdatePictureFormat(fmt.copy(viewPackingKind = pack)) }
                    )
                }
            }
        }
        PlayerMenuRoute.PLAYBACK_SPEED -> {
            AnchoredMenuPanel(
                title = "Playback Speed",
                onBack = { onOpenMenu(PlayerMenuRoute.ROOT) }
            ) {
                val detents = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
                val normalized = ((state.pipeline.playbackRate - 0.5f) / 1.5f).coerceIn(0f, 1f)
                EnchronDetentedRangeSlider(
                    value = normalized,
                    detents = detents,
                    onValueChange = { f -> onSetRate(0.5f + f * 1.5f) }
                )
            }
        }
        PlayerMenuRoute.ENVIRONMENTS -> {
            AnchoredMenuPanel(
                title = "Environments",
                onBack = { onOpenMenu(PlayerMenuRoute.ROOT) }
            ) {
                CinemaEnvironmentId.entries.forEach { env ->
                    EnchronMenuRow(
                        label = env.name,
                        selected = state.environment == env,
                        onClick = { onSelectEnvironment(env) }
                    )
                }
                if (state.environment == CinemaEnvironmentId.TIDAL) {
                    Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
                        EnchronPillButton(
                            label = "Dark",
                            selected = state.appearance == EnvironmentAppearance.DARK,
                            onClick = { onSelectAppearance(EnvironmentAppearance.DARK) }
                        )
                        EnchronPillButton(
                            label = "Light",
                            selected = state.appearance == EnvironmentAppearance.LIGHT,
                            onClick = { onSelectAppearance(EnvironmentAppearance.LIGHT) }
                        )
                    }
                }
                Text(
                    text = "Reflection Softness LOD",
                    color = DesignTokens.Surface.supportingText,
                    style = PicoTheme.typography.labelSmall
                )
                EnchronCenterSlider(
                    value = ((state.reflectionLod / 7f) * 2f - 1f).coerceIn(-1f, 1f),
                    onValueChange = { v ->
                        val nextLod = ((v + 1f) * 0.5f * 7f).coerceIn(0f, 7f)
                        onUpdateReflection(nextLod, state.reflectionGain)
                    }
                )
            }
        }
        PlayerMenuRoute.NONE -> Unit
    }
}

private fun formatTimeUs(us: Long): String {
    val totalSec = (us / 1_000_000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
