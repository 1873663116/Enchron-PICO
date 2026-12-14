package com.xiongzhipeng.enchron.gamestreaming

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Divider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.xiongzhipeng.enchron.designsystem.AnchoredMenuPanel
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronDetentedRangeSlider
import com.xiongzhipeng.enchron.designsystem.EnchronEnvironmentMiniControls
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronSecondaryPopup
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playback.DockedPlacementBounds
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PlaybackUiState
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.xiongzhipeng.enchron.playback.R as PlaybackR

enum class StreamingCapsuleMode {
    WINDOW,
    DOCKED
}

data class StreamingPlaybackInformationDetail(
    val id: String,
    val title: String,
    val value: String
)

data class StreamingPlaybackInformation(
    val title: String,
    val leadingLabel: String,
    val trailingLabel: String,
    val details: List<StreamingPlaybackInformationDetail> = emptyList()
) {
    val accessibilityValue: String
        get() = (listOf(title, leadingLabel, trailingLabel) + details.map { "${it.title} ${it.value}" })
            .filter { it.isNotEmpty() }
            .joinToString(". ")
}

private enum class StreamingExpandedPanel {
    INFORMATION,
    PLACEMENT
}

@Composable
fun StreamSessionContentView(
    coordinator: MoonlightStreamCoordinator,
    modifier: Modifier = Modifier
) {
    val state by coordinator.state.collectAsState()
    val snapshot by coordinator.sessionSnapshotFlow.collectAsState()
    val showPerformanceStats = state.settings.showPerformanceStats &&
        snapshot.activity == StreamSessionActivity.STREAMING
    val showWeakNetworkHint = snapshot.networkHint == StreamNetworkHint.POOR &&
        snapshot.activity == StreamSessionActivity.STREAMING

    Box(
        modifier = modifier
            .fillMaxSize()
            .semantics { testTag = "Stream-Session-content" }
    ) {
        if (showPerformanceStats) {
            StreamPerformanceStatsOverlay(
                snapshot = snapshot,
                settings = state.settings,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(DesignTokens.Spacing.md)
            )
        }

        if (showWeakNetworkHint) {
            StreamWeakNetworkHintPill(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = DesignTokens.Spacing.md)
            )
        }

        if (snapshot.activity == StreamSessionActivity.FAILED) {
            StreamFailureCard(
                failure = snapshot.failure,
                onReconnect = { coordinator.reconnectActiveStream() },
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(DesignTokens.Spacing.xxl)
            )
        }
    }
}

@Composable
fun StreamingCapsuleDeck(
    coordinator: MoonlightStreamCoordinator,
    runtime: PlaybackRuntime,
    mode: StreamingCapsuleMode,
    onEnterImmersiveStage: (CinemaEnvironmentId?, EnvironmentAppearance?) -> Unit,
    onExitImmersiveStage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by coordinator.state.collectAsState()
    val snapshot by coordinator.sessionSnapshotFlow.collectAsState()
    val playbackState by runtime.structuralChromeStateFlow.collectAsState(initial = runtime.uiState.value)

    var isExpanded by remember { mutableStateOf(false) }
    var activePanel by remember { mutableStateOf(StreamingExpandedPanel.INFORMATION) }
    var dockMenuPresented by remember { mutableStateOf(false) }
    var isMorphing by remember { mutableStateOf(false) }
    var didInitializeExpansion by remember { mutableStateOf(false) }

    val morphProgress = remember { Animatable(0f) }
    val contentAlpha = remember { Animatable(0f) }
    val miniControlsAlpha = remember { Animatable(1f) }

    val information = buildStreamingPlaybackInformation(
        snapshot = snapshot,
        settings = state.settings
    )
    val resolvedPanel = if (mode == StreamingCapsuleMode.WINDOW) {
        StreamingExpandedPanel.INFORMATION
    } else {
        activePanel
    }

    LaunchedEffect(mode) {
        if (mode == StreamingCapsuleMode.WINDOW && activePanel == StreamingExpandedPanel.PLACEMENT) {
            isExpanded = false
            activePanel = StreamingExpandedPanel.INFORMATION
        } else if (mode == StreamingCapsuleMode.DOCKED) {
            dockMenuPresented = false
        }
    }

    LaunchedEffect(isExpanded, resolvedPanel, information) {
        if (isExpanded && resolvedPanel == StreamingExpandedPanel.INFORMATION && information == null) {
            isExpanded = false
        }
    }

    LaunchedEffect(isExpanded) {
        if (!didInitializeExpansion) {
            didInitializeExpansion = true
            if (!isExpanded) return@LaunchedEffect
        }
        val morphSpec = spring<Float>(dampingRatio = 0.92f, stiffness = 75f)
        val contentFadeMs = DesignTokens.AnimationToken.environmentContentFadeDurationMs
        val controlsFadeMs = DesignTokens.AnimationToken.environmentControlsFadeDurationMs
        val plateDurationMs = DesignTokens.AnimationToken.environmentPlateMorphDurationMs
        if (isExpanded) {
            dockMenuPresented = false
            isMorphing = true
            coroutineScope {
                launch {
                    miniControlsAlpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = controlsFadeMs, easing = FastOutSlowInEasing)
                    )
                }
                launch {
                    morphProgress.animateTo(targetValue = 1f, animationSpec = morphSpec)
                }
                launch {
                    delay((plateDurationMs - contentFadeMs).coerceAtLeast(0).toLong())
                    contentAlpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = contentFadeMs, easing = LinearOutSlowInEasing)
                    )
                }
            }
            isMorphing = false
        } else {
            isMorphing = true
            coroutineScope {
                launch {
                    contentAlpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = contentFadeMs, easing = FastOutSlowInEasing)
                    )
                }
                launch {
                    morphProgress.animateTo(targetValue = 0f, animationSpec = morphSpec)
                }
                launch {
                    delay((plateDurationMs - controlsFadeMs).coerceAtLeast(0).toLong())
                    miniControlsAlpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = controlsFadeMs, easing = LinearOutSlowInEasing)
                    )
                }
            }
            isMorphing = false
        }
    }

    val panelWidth = DesignTokens.ControlBar.contentWidth
    val panelHeight = when (resolvedPanel) {
        StreamingExpandedPanel.INFORMATION -> DesignTokens.Layout.playbackMediaInfoHeight * 2
        StreamingExpandedPanel.PLACEMENT -> DesignTokens.Layout.playbackMediaInfoHeight * 4
    }
    val showExpandedContent = isExpanded || isMorphing || morphProgress.value > 0.001f
    val showMiniControls = !isExpanded || miniControlsAlpha.value > 0.001f

    Box(
        modifier = modifier.semantics { testTag = "PlayerUI-StreamingCapsule" },
        contentAlignment = Alignment.Center
    ) {
        EnchronEnvironmentMiniControls(
            leadingSlot = {
                when (mode) {
                    StreamingCapsuleMode.WINDOW -> {
                        EnchronCircleIconButton(
                            icon = EnchronIcons.SettingsOutline,
                            contentDescription = stringResource(R.string.str_settings_74a883),
                            size = DesignTokens.EnvironmentHome.buttonSize,
                            enabled = false,
                            tag = "PlayerUI-StreamingCapsule-button-settings",
                            onClick = {}
                        )
                    }
                    StreamingCapsuleMode.DOCKED -> {
                        EnchronCircleIconButton(
                            icon = EnchronIcons.SettingsOutline,
                            contentDescription = stringResource(R.string.str_settings_74a883),
                            size = DesignTokens.EnvironmentHome.buttonSize,
                            enabled = true,
                            tag = "PlayerUI-StreamingCapsule-button-settings",
                            onClick = {
                                dockMenuPresented = false
                                activePanel = StreamingExpandedPanel.PLACEMENT
                                isExpanded = true
                            }
                        )
                    }
                }
            },
            centerSlot = {
                when (mode) {
                    StreamingCapsuleMode.WINDOW -> {
                        Box {
                            EnchronCircleIconButton(
                                icon = EnchronIcons.EnvironmentFilled,
                                contentDescription = stringResource(R.string.str_dock_49c1e2),
                                size = DesignTokens.EnvironmentHome.buttonSize,
                                enabled = true,
                                tag = "PlayerUI-StreamingCapsule-button-dock",
                                onClick = { dockMenuPresented = !dockMenuPresented }
                            )
                            if (dockMenuPresented && !isExpanded) {
                                EnchronSecondaryPopup(
                                    onDismissRequest = { dockMenuPresented = false },
                                    horizontalPlacement = HorizontalPlacement.center(),
                                    verticalPlacement = VerticalPlacement.above(offset = DesignTokens.Window.popupOffsetAbove),
                                    minWidth = DesignTokens.Layout.environmentMenuWidth
                                ) {
                                    StreamingEnvironmentPickerContent(
                                        playbackState = playbackState,
                                        onSelect = { env, appearance ->
                                            dockMenuPresented = false
                                            onEnterImmersiveStage(env, appearance)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    StreamingCapsuleMode.DOCKED -> {
                        EnchronCircleIconButton(
                            icon = EnchronIcons.CollapseDiagonal,
                            contentDescription = stringResource(R.string.str_return_to_window_ac5e7e),
                            size = DesignTokens.EnvironmentHome.buttonSize,
                            enabled = true,
                            tag = "PlayerUI-StreamingCapsule-button-exit-dock",
                            onClick = {
                                isExpanded = false
                                onExitImmersiveStage()
                            }
                        )
                    }
                }
            },
            trailingSlot = {
                EnchronCircleIconButton(
                    icon = EnchronIcons.InfoOutline,
                    contentDescription = stringResource(R.string.str_streaming_information_5b485f),
                    size = DesignTokens.EnvironmentHome.buttonSize,
                    enabled = information != null,
                    tag = "PlayerUI-StreamingCapsule-button-information",
                    onClick = {
                        if (information != null) {
                            dockMenuPresented = false
                            activePanel = StreamingExpandedPanel.INFORMATION
                            isExpanded = true
                        }
                    }
                )
            },
            morphProgress = morphProgress.value,
            isMorphingOrCompact = true,
            expandedWidth = panelWidth,
            expandedHeight = panelHeight,
            expandedCornerRadius = DesignTokens.Radius.card,
            miniControlsAlpha = miniControlsAlpha.value,
            showMiniControls = showMiniControls,
            gazeExpandRestingCapsule = false,
            expandedContent = if (showExpandedContent) {
                {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(contentAlpha.value)
                    ) {
                        when (resolvedPanel) {
                            StreamingExpandedPanel.INFORMATION -> {
                                if (information != null) {
                                    StreamingCapsuleInformationPanel(
                                        information = information,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                            StreamingExpandedPanel.PLACEMENT -> {
                                StreamingCapsuleDockedPlacementPanel(
                                    playbackState = playbackState,
                                    onUpdatePlacement = { heightMeters, distanceMeters, elevationDegrees ->
                                        runtime.updateDockedPlacement(
                                            heightMeters,
                                            distanceMeters,
                                            elevationDegrees
                                        )
                                    },
                                    onResetDefaults = { runtime.resetDockedPlacement() },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        EnchronCircleIconButton(
                            icon = EnchronIcons.Close,
                            contentDescription = stringResource(R.string.str_close_7d9eb7),
                            tag = "PlayerUI-StreamingCapsule-close",
                            onClick = { isExpanded = false },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(DesignTokens.Spacing.lg)
                        )
                    }
                }
            } else {
                null
            }
        )
    }
}

@Composable
private fun StreamingCapsuleInformationPanel(
    information: StreamingPlaybackInformation,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .padding(
                start = DesignTokens.Spacing.lg,
                top = DesignTokens.Spacing.lg,
                end = DesignTokens.Interactive.large + DesignTokens.Spacing.lg,
                bottom = DesignTokens.Spacing.lg
            )
            .semantics(mergeDescendants = true) {
                testTag = "PlayerUI-StreamingCapsule-panel-information"
                stateDescription = information.accessibilityValue
            },
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        Text(
            text = information.title,
            style = PicoTheme.typography.titleSmall,
            color = EnchronVibrant.headlineText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = information.leadingLabel,
            style = PicoTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = EnchronVibrant.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = information.trailingLabel,
            style = PicoTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = EnchronVibrant.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StreamingCapsuleDockedPlacementPanel(
    playbackState: PlaybackUiState,
    onUpdatePlacement: (Float, Float, Float) -> Unit,
    onResetDefaults: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bounds = remember(playbackState.environment) {
        DockedPlacementBounds.forEnvironment(playbackState.environment)
    }
    val heightSpan = (bounds.heightRange.endInclusive - bounds.heightRange.start).coerceAtLeast(0.001f)
    val distSpan = (bounds.distanceRange.endInclusive - bounds.distanceRange.start).coerceAtLeast(0.001f)
    val elevSpan = (bounds.elevationRange.endInclusive - bounds.elevationRange.start).coerceAtLeast(0.001f)

    val heightFraction = if (bounds.heightEnabled) {
        ((playbackState.dockedHeightMeters - bounds.heightRange.start) / heightSpan).coerceIn(0f, 1f)
    } else {
        0f
    }
    val distFraction = if (bounds.distanceEnabled) {
        ((playbackState.dockedDistanceMeters - bounds.distanceRange.start) / distSpan).coerceIn(0f, 1f)
    } else {
        0f
    }
    val elevFraction = if (bounds.elevationEnabled) {
        ((playbackState.dockedElevationDegrees - bounds.elevationRange.start) / elevSpan).coerceIn(0f, 1f)
    } else {
        0f
    }

    val heightValueText = formatMeters(playbackState.dockedHeightMeters - bounds.heightRange.start)
    val distanceValueText = formatMeters(playbackState.dockedDistanceMeters - bounds.distanceRange.start)
    val elevationValueText = formatDegrees(playbackState.dockedElevationDegrees)

    Column(
        modifier = modifier
            .padding(DesignTokens.Spacing.lg)
            .semantics { testTag = "PlayerUI-StreamingCapsule-panel-placement" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = DesignTokens.Interactive.large),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronCircleIconButton(
                icon = EnchronIcons.Refresh,
                contentDescription = stringResource(R.string.str_restore_defaults_33a392),
                tag = "PlayerUI-StreamingCapsule-placement-reset",
                onClick = onResetDefaults
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.distanceEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.str_distance_b7bdf7),
                    style = PicoTheme.typography.labelLarge,
                    color = EnchronVibrant.secondaryText
                )
                Text(
                    text = distanceValueText,
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = distFraction,
                detents = emptyList(),
                enabled = bounds.distanceEnabled,
                onValueChange = { fraction ->
                    val raw = bounds.distanceRange.start + fraction * distSpan
                    val snapped = (raw * 2f).roundToInt() / 2f
                    onUpdatePlacement(
                        playbackState.dockedHeightMeters,
                        snapped,
                        playbackState.dockedElevationDegrees
                    )
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.heightEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.str_height_bfe2ec),
                    style = PicoTheme.typography.labelLarge,
                    color = EnchronVibrant.secondaryText
                )
                Text(
                    text = heightValueText,
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = heightFraction,
                detents = emptyList(),
                enabled = bounds.heightEnabled,
                onValueChange = { fraction ->
                    val raw = bounds.heightRange.start + fraction * heightSpan
                    val snapped = (raw * 10f).roundToInt() / 10f
                    onUpdatePlacement(
                        snapped,
                        playbackState.dockedDistanceMeters,
                        playbackState.dockedElevationDegrees
                    )
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.elevationEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.str_elevation_8a7d4c),
                    style = PicoTheme.typography.labelLarge,
                    color = EnchronVibrant.secondaryText
                )
                Text(
                    text = elevationValueText,
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = elevFraction,
                detents = emptyList(),
                enabled = bounds.elevationEnabled,
                onValueChange = { fraction ->
                    val raw = bounds.elevationRange.start + fraction * elevSpan
                    val snapped = ((raw / 5f).roundToInt() * 5).toFloat()
                    onUpdatePlacement(
                        playbackState.dockedHeightMeters,
                        playbackState.dockedDistanceMeters,
                        snapped
                    )
                }
            )
        }
    }
}

@Composable
private fun StreamingEnvironmentPickerContent(
    playbackState: PlaybackUiState,
    onSelect: (CinemaEnvironmentId, EnvironmentAppearance?) -> Unit
) {
    Column(
        modifier = Modifier
            .width(DesignTokens.Layout.environmentMenuWidth)
            .semantics { testTag = "PlayerUI-StreamingCapsule-panel-environments" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Text(
            text = stringResource(R.string.str_view_in_an_environment_b69609),
            style = PicoTheme.typography.titleSmall,
            color = EnchronVibrant.headlineText,
            modifier = Modifier.padding(horizontal = DesignTokens.Spacing.sm, vertical = DesignTokens.Spacing.xxs)
        )
        StreamingEnvironmentOptionRow(
            environment = CinemaEnvironmentId.QUIET_ROOM,
            appearance = null,
            selected = playbackState.environment == CinemaEnvironmentId.QUIET_ROOM,
            onClick = { onSelect(CinemaEnvironmentId.QUIET_ROOM, null) }
        )
        Divider(modifier = Modifier.fillMaxWidth())
        StreamingEnvironmentOptionRow(
            environment = CinemaEnvironmentId.TIDAL,
            appearance = EnvironmentAppearance.LIGHT,
            selected = playbackState.environment == CinemaEnvironmentId.TIDAL &&
                playbackState.appearance == EnvironmentAppearance.LIGHT,
            onClick = { onSelect(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.LIGHT) }
        )
        StreamingEnvironmentOptionRow(
            environment = CinemaEnvironmentId.TIDAL,
            appearance = EnvironmentAppearance.DARK,
            selected = playbackState.environment == CinemaEnvironmentId.TIDAL &&
                playbackState.appearance == EnvironmentAppearance.DARK,
            onClick = { onSelect(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK) }
        )
    }
}

@Composable
private fun StreamingEnvironmentOptionRow(
    environment: CinemaEnvironmentId,
    appearance: EnvironmentAppearance?,
    selected: Boolean,
    onClick: () -> Unit
) {
    val envName = streamEnvironmentLabel(environment)
    val appearanceText = appearance?.let { streamAppearanceLabel(it) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = DesignTokens.Menu.environmentRowMinHeight)
            .clip(DesignTokens.ShapeToken.card)
            .background(if (selected) DesignTokens.Surface.selected else Color.Transparent)
            .enchronGazeHighlight()
            .clickable(onClick = onClick)
            .padding(horizontal = DesignTokens.Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(streamEnvironmentThumbnail(environment, appearance)),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(DesignTokens.Menu.environmentThumbnailSize)
                .clip(CircleShape)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = envName,
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText
            )
            if (appearanceText != null) {
                Text(
                    text = appearanceText,
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.secondaryText
                )
            }
        }
        if (selected) {
            EnchronIconView(
                icon = EnchronIcons.Check,
                contentDescription = stringResource(R.string.str_selected_57fd7a),
                tint = EnchronVibrant.headlineText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
            )
        }
    }
}

@Composable
private fun StreamPerformanceStatsOverlay(
    snapshot: StreamSessionSnapshot,
    settings: MoonlightStreamSettings,
    modifier: Modifier = Modifier
) {
    val stats = snapshot.stats
    val negotiatingLabel = stringResource(R.string.str_entry_398c4c)
    val codecAutoLabel = stringResource(R.string.str_automatic_d461a4)
    val lines = remember(stats, settings, negotiatingLabel, codecAutoLabel) {
        buildPerformanceOverlayLines(stats, settings, negotiatingLabel, codecAutoLabel)
    }

    Column(
        modifier = modifier
            .clip(DesignTokens.ShapeToken.element)
            .background(DesignTokens.Surface.hudBackdrop)
            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.divider, DesignTokens.ShapeToken.element)
            .padding(horizontal = DesignTokens.Spacing.sm, vertical = DesignTokens.Spacing.xs)
            .semantics { testTag = "Stream-Session-stats" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
    ) {
        lines.forEach { line ->
            Text(
                text = line,
                color = DesignTokens.Surface.selectionHeaderText,
                style = PicoTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StreamWeakNetworkHintPill(
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(DesignTokens.Surface.hudBackdrop)
            .border(DesignTokens.Stroke.subtle, DesignTokens.SourceConnection.timeoutColor, CircleShape)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.xs)
            .semantics { testTag = "Stream-Session-networkHint" },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.str_entry_ec3820),
            color = DesignTokens.Surface.selectionHeaderText,
            style = PicoTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StreamFailureCard(
    failure: StreamFailure?,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val message = failure?.message?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.str_entry_bdd5f3)
    val canReconnect = failure?.recovery == StreamRecoveryAction.RECONNECT ||
        failure?.recovery == StreamRecoveryAction.RETRY

    Column(
        modifier = modifier
            .widthIn(min = DesignTokens.Window.popupMinWidth, max = DesignTokens.Window.sheetWidth)
            .clip(DesignTokens.ShapeToken.element)
            .background(DesignTokens.SourceConnection.timeoutColor)
            .padding(DesignTokens.Spacing.xl)
            .semantics { testTag = "Stream-Session-failure" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        Text(
            text = message,
            style = PicoTheme.typography.titleSmall,
            color = DesignTokens.Surface.selectionHeaderText,
            textAlign = TextAlign.Center
        )
        if (canReconnect) {
            Button(
                onClick = onReconnect,
                size = ButtonDefaults.Small,
                modifier = Modifier.semantics { testTag = "Stream-Session-failure-reconnect" }
            ) {
                Text(text = stringResource(R.string.str_entry_68891a))
            }
        }
    }
}

@Composable
private fun buildStreamingPlaybackInformation(
    snapshot: StreamSessionSnapshot,
    settings: MoonlightStreamSettings
): StreamingPlaybackInformation? {
    if (snapshot.activity == StreamSessionActivity.IDLE && snapshot.hostId == null) {
        return null
    }
    val stats = snapshot.stats
    val unknownText = stringResource(R.string.str_unknown_b764cd)
    val unknownAppText = stringResource(R.string.str_entry_544fb6)
    val autoCodecText = stringResource(R.string.str_automatic_d461a4)
    val framePacingText = stringResource(
        if (settings.framePacing == StreamFramePacing.SMOOTHNESS) {
            R.string.str_entry_ef1651
        } else {
            R.string.str_entry_338e09
        }
    )
    val resolvedAudioChannels = stats.audioChannels.takeIf { it > 0 } ?: settings.audioChannels.channelCount
    val audioChannelsText = when (resolvedAudioChannels) {
        8 -> stringResource(R.string.str_k_7_1_fbbbd4)
        6 -> stringResource(R.string.str_k_5_1_c61913)
        else -> stringResource(R.string.str_entry_3acc93)
    }
    val statusText = streamActivityLabel(snapshot.activity)

    val hostName = snapshot.hostName.ifBlank { stats.hostName }.ifBlank { unknownText }
    val appName = snapshot.appTitle.ifBlank { stats.appName }.ifBlank { unknownAppText }
    val width = stats.width.takeIf { it > 0 } ?: settings.width
    val height = stats.height.takeIf { it > 0 } ?: settings.height
    val targetFps = stats.fps.takeIf { it > 0 } ?: settings.fps
    val configuredBitrateKbps = settings.effectiveBitrateKbps
    val measuredBitrateKbps = stats.bitrateKbps.takeIf { it > 0 }
    val codecText = stats.negotiatedCodec.ifBlank {
        codecPreferenceLabel(settings.codecPreference, autoCodecText)
    }
    val hdrActive = stats.hdrActive || (snapshot.activity != StreamSessionActivity.STREAMING && settings.enableHdr)
    val hdrText = formatDynamicRange(hdrActive)

    val bitrateSegment = if (measuredBitrateKbps != null) {
        "${formatBitrateNumber(measuredBitrateKbps)} / ${formatBitrateNumber(configuredBitrateKbps)} Mbps"
    } else {
        "${formatBitrateNumber(configuredBitrateKbps)} Mbps"
    }
    val rttSegment = if (stats.rttMs > 0) "RTT ${stats.rttMs} ms" else null
    val dropsSegment = "drops ${stats.droppedFrames}"

    val leadingLabel = joinSummary(listOfNotNull(bitrateSegment, rttSegment, dropsSegment))
    val trailingLabel = joinSummary(
        listOf(formatResolution(width, height), "$targetFps fps", hdrText, codecText)
    )
    val liveBitrateText = formatBitrateMbps(measuredBitrateKbps ?: configuredBitrateKbps)
    val targetActualFpsText = formatTargetActualFps(stats.actualFps, targetFps)
    val networkModeText = stats.connectionType.ifBlank { unknownText }
    val decoderText = stats.decoderName.ifBlank { codecText }
    val framesText = formatReceivedRenderedFrames(stats.receivedFrames, stats.renderedFrames)

    val details = listOf(
        StreamingPlaybackInformationDetail("host", stringResource(R.string.pico_stream_info_host), hostName),
        StreamingPlaybackInformationDetail("application", stringResource(R.string.pico_stream_info_application), appName),
        StreamingPlaybackInformationDetail("resolution", stringResource(R.string.pico_resolution), formatResolution(width, height)),
        StreamingPlaybackInformationDetail("fps", stringResource(R.string.str_entry_f9404b), targetActualFpsText),
        StreamingPlaybackInformationDetail("codec", stringResource(R.string.str_entry_1111e6), codecText),
        StreamingPlaybackInformationDetail("dynamicRange", stringResource(R.string.pico_dynamic_range), hdrText),
        StreamingPlaybackInformationDetail("bitrate", stringResource(R.string.str_entry_339543), liveBitrateText),
        StreamingPlaybackInformationDetail("framePacing", stringResource(R.string.str_entry_8d42c7), framePacingText),
        StreamingPlaybackInformationDetail("audioChannels", stringResource(R.string.str_entry_3a79be), audioChannelsText),
        StreamingPlaybackInformationDetail("networkMode", stringResource(R.string.pico_stream_info_network), networkModeText),
        StreamingPlaybackInformationDetail("decoder", stringResource(R.string.pico_stream_info_decoder), decoderText),
        StreamingPlaybackInformationDetail("frames", stringResource(R.string.pico_stream_info_frames), framesText),
        StreamingPlaybackInformationDetail("droppedFrames", stringResource(R.string.pico_stream_info_dropped_frames), stats.droppedFrames.toString()),
        StreamingPlaybackInformationDetail("status", stringResource(R.string.pico_stream_info_session), statusText)
    )

    return StreamingPlaybackInformation(
        joinSummary(listOf(hostName, appName)),
        leadingLabel,
        trailingLabel,
        details
    )
}

private fun buildPerformanceOverlayLines(
    stats: StreamPlaybackStats,
    settings: MoonlightStreamSettings,
    negotiatingLabel: String,
    autoCodecLabel: String
): List<String> {
    val lines = mutableListOf<String>()
    val width = stats.width
    val height = stats.height
    val targetFps = stats.fps.takeIf { it > 0 } ?: settings.fps
    if (width > 0 && height > 0) {
        val fpsSegment = formatTargetActualFps(stats.actualFps, targetFps)
        lines.add("${formatResolution(width, height)} · $fpsSegment")
        val codec = stats.negotiatedCodec.ifBlank { codecPreferenceLabel(settings.codecPreference, autoCodecLabel) }
        val dynamicRange = formatDynamicRange(stats.hdrActive)
        lines.add("$codec · $dynamicRange")
    } else {
        lines.add(negotiatingLabel)
    }
    val bitrateKbps = stats.bitrateKbps.takeIf { it > 0 } ?: settings.effectiveBitrateKbps
    val netSegments = buildList {
        add(formatBitrateMbps(bitrateKbps))
        if (stats.rttMs > 0) {
            add(formatRtt(stats.rttMs, stats.rttVarianceMs))
        }
    }
    lines.add(joinSummary(netSegments))
    lines.add("${stats.decodedFrames}/${stats.renderedFrames} (${stats.droppedFrames})")
    return lines
}

private fun formatResolution(width: Int, height: Int): String = "${width}×${height}"

private fun formatBitrateNumber(kbps: Int): String {
    val mbps = kbps.toDouble() / 1000.0
    return if (mbps >= 10.0) {
        String.format(Locale.US, "%.0f", mbps)
    } else {
        String.format(Locale.US, "%.1f", mbps)
    }
}

private fun formatBitrateMbps(kbps: Int): String = "${formatBitrateNumber(kbps)} Mbps"

private fun formatTargetActualFps(actualFps: Double, targetFps: Int): String {
    return if (actualFps > 0.0) {
        String.format(Locale.US, "%.1f / %d fps", actualFps, targetFps)
    } else {
        "$targetFps fps"
    }
}

private fun formatRtt(rttMs: Int, varianceMs: Int): String {
    if (rttMs <= 0) return "—"
    return if (varianceMs > 0) {
        "$rttMs ms ±$varianceMs ms"
    } else {
        "$rttMs ms"
    }
}

private fun formatDynamicRange(hdrActive: Boolean): String = if (hdrActive) "HDR" else "SDR"

private fun formatReceivedRenderedFrames(received: Long, rendered: Long): String = "$received / $rendered"

private fun formatMeters(meters: Float): String = String.format(Locale.US, "%.1f m", meters)

private fun formatDegrees(degrees: Float): String = "${degrees.roundToInt()}°"

private fun joinSummary(items: List<String>): String = items.filter { it.isNotBlank() }.joinToString(" · ")

private fun codecPreferenceLabel(preference: MoonlightCodecPreference, autoLabel: String): String = when (preference) {
    MoonlightCodecPreference.AUTO -> autoLabel
    MoonlightCodecPreference.H264 -> "H.264"
    MoonlightCodecPreference.HEVC -> "HEVC"
    MoonlightCodecPreference.AV1 -> "AV1"
}

@Composable
private fun streamActivityLabel(activity: StreamSessionActivity): String = when (activity) {
    StreamSessionActivity.IDLE -> stringResource(R.string.str_entry_541e65)
    StreamSessionActivity.PREPARING,
    StreamSessionActivity.LAUNCHING,
    StreamSessionActivity.CONNECTING,
    StreamSessionActivity.WAITING_FOR_FIRST_FRAME -> stringResource(R.string.str_connecting_72021e)
    StreamSessionActivity.STREAMING -> stringResource(R.string.str_connected_229655)
    StreamSessionActivity.RECONNECTING -> stringResource(R.string.str_reconnecting_27b803)
    StreamSessionActivity.SUSPENDED,
    StreamSessionActivity.DISCONNECTED -> stringResource(R.string.str_disconnected_04dfac)
    StreamSessionActivity.FAILED -> stringResource(R.string.str_connection_failed_42aa4e)
}

@Composable
private fun streamEnvironmentLabel(environment: CinemaEnvironmentId): String = when (environment) {
    CinemaEnvironmentId.QUIET_ROOM -> stringResource(R.string.pico_environment_quiet_room)
    CinemaEnvironmentId.OCEAN -> stringResource(R.string.str_ocean_fed126)
    CinemaEnvironmentId.TIDAL -> stringResource(R.string.str_tidal_f8251b)
}

@Composable
private fun streamAppearanceLabel(appearance: EnvironmentAppearance): String = when (appearance) {
    EnvironmentAppearance.DARK -> stringResource(R.string.str_dark_mode_df8c7c)
    EnvironmentAppearance.LIGHT -> stringResource(R.string.str_light_mode_4d72e7)
}

@DrawableRes
private fun streamEnvironmentThumbnail(
    environment: CinemaEnvironmentId,
    appearance: EnvironmentAppearance?
): Int = when (environment) {
    CinemaEnvironmentId.QUIET_ROOM -> PlaybackR.drawable.dock_environment_quiet_room
    CinemaEnvironmentId.OCEAN -> if (appearance == EnvironmentAppearance.DARK) {
        PlaybackR.drawable.dock_environment_ocean_dark
    } else {
        PlaybackR.drawable.dock_environment_ocean_light
    }
    CinemaEnvironmentId.TIDAL -> if (appearance == EnvironmentAppearance.DARK) {
        PlaybackR.drawable.dock_environment_tidal_dark
    } else {
        PlaybackR.drawable.dock_environment_tidal_light
    }
}
