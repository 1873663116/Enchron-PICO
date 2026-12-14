package com.xiongzhipeng.enchron.playback

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Divider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.SubMenu
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.menu.rememberSubMenuPositionProvider
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronDetentedRangeSlider
import com.xiongzhipeng.enchron.designsystem.EnchronFloatingGlassCircleButton
import com.xiongzhipeng.enchron.designsystem.EnchronGlassCircleButton
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronPlaybackProgressBar
import com.xiongzhipeng.enchron.designsystem.EnchronPrecisionTimeline
import com.xiongzhipeng.enchron.designsystem.EnchronSecondaryPopup
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronTextSegmentedCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.enchronGazeOffsetY
import com.xiongzhipeng.enchron.designsystem.enchronGazeReveal
import com.xiongzhipeng.enchron.designsystem.enchronGazeTrigger
import com.xiongzhipeng.enchron.designsystem.enchronGlassPanel
import com.xiongzhipeng.enchron.designsystem.enchronThickMaterialSurface
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import com.xiongzhipeng.enchron.designsystem.rememberEnchronGazeHoverGroup
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class DeckExpansionMode {
    COLLAPSED,
    MEDIA_INFO,
    PRECISION_TIMELINE,
    DOCKED_PLACEMENT
}

private fun primaryTransportIcon(action: PlaybackPrimaryTransportAction) = when (action) {
    PlaybackPrimaryTransportAction.PAUSE -> EnchronIcons.PauseFilled
    PlaybackPrimaryTransportAction.REPLAY -> EnchronIcons.Replay
    PlaybackPrimaryTransportAction.PLAY_NEXT -> EnchronIcons.TrackNext
    PlaybackPrimaryTransportAction.PLAY -> EnchronIcons.PlayFilled
}

@Composable
private fun primaryTransportDescription(action: PlaybackPrimaryTransportAction): String = stringResource(
    when (action) {
        PlaybackPrimaryTransportAction.PAUSE -> com.xiongzhipeng.enchron.designsystem.R.string.pico_pause
        PlaybackPrimaryTransportAction.REPLAY -> com.xiongzhipeng.enchron.designsystem.R.string.str_replay_c8dae6
        PlaybackPrimaryTransportAction.PLAY_NEXT -> com.xiongzhipeng.enchron.designsystem.R.string.str_play_next_3391e4
        PlaybackPrimaryTransportAction.PLAY -> com.xiongzhipeng.enchron.designsystem.R.string.pico_play
    }
)

@Composable
fun LivePlayerDeveloperStatsHud(
    runtime: PlaybackRuntime,
    modifier: Modifier = Modifier
) {
    val liveState by runtime.uiState.collectAsState()
    PlayerDeveloperStatsHud(state = liveState, modifier = modifier)
}

@Composable
private fun PlaybackTransportProgressBarLeaf(
    runtime: PlaybackRuntime?,
    fallbackPositionUs: Long,
    fallbackDurationUs: Long,
    enabled: Boolean,
    shortcutsEnabled: Boolean,
    onSeekCommit: (Long) -> Unit,
    onDoubleTapTimeline: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    if (runtime != null) {
        val tick by runtime.timelineTickFlow.collectAsState(
            initial = runtime.uiState.value.toTimelineTick()
        )
        EnchronPlaybackProgressBar(
            positionUs = tick.positionUs,
            durationUs = tick.durationUs,
            enabled = enabled,
            shortcutsEnabled = shortcutsEnabled,
            onSeekCommit = onSeekCommit,
            onDoubleTapTimeline = onDoubleTapTimeline,
            tag = tag,
            modifier = modifier
        )
    } else {
        EnchronPlaybackProgressBar(
            positionUs = fallbackPositionUs,
            durationUs = fallbackDurationUs,
            enabled = enabled,
            shortcutsEnabled = shortcutsEnabled,
            onSeekCommit = onSeekCommit,
            onDoubleTapTimeline = onDoubleTapTimeline,
            tag = tag,
            modifier = modifier
        )
    }
}

@Composable
private fun PlaybackPrecisionTimelineLeaf(
    runtime: PlaybackRuntime?,
    fallbackPositionUs: Long,
    fallbackDurationUs: Long,
    fps: Float,
    isPlaying: Boolean,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onStepFrames: (Int) -> Unit,
    onSeekTo: (Long) -> Unit,
    embedInOuterShell: Boolean,
    primaryIcon: EnchronIcon,
    primaryContentDescription: String,
    primaryEnabled: Boolean,
    canStepForward: Boolean,
    stepBackEnabled: Boolean = true
) {
    if (runtime != null) {
        val tick by runtime.timelineTickFlow.collectAsState(
            initial = runtime.uiState.value.toTimelineTick()
        )
        EnchronPrecisionTimeline(
            positionUs = tick.positionUs,
            durationUs = tick.durationUs,
            fps = fps,
            isPlaying = isPlaying,
            onClose = onClose,
            onTogglePlayPause = onTogglePlayPause,
            onStepFrames = onStepFrames,
            onSeekTo = onSeekTo,
            embedInOuterShell = embedInOuterShell,
            primaryIcon = primaryIcon,
            primaryContentDescription = primaryContentDescription,
            primaryEnabled = primaryEnabled,
            canStepForward = canStepForward,
            stepBackEnabled = stepBackEnabled
        )
    } else {
        EnchronPrecisionTimeline(
            positionUs = fallbackPositionUs,
            durationUs = fallbackDurationUs,
            fps = fps,
            isPlaying = isPlaying,
            onClose = onClose,
            onTogglePlayPause = onTogglePlayPause,
            onStepFrames = onStepFrames,
            onSeekTo = onSeekTo,
            embedInOuterShell = embedInOuterShell,
            primaryIcon = primaryIcon,
            primaryContentDescription = primaryContentDescription,
            primaryEnabled = primaryEnabled,
            canStepForward = canStepForward,
            stepBackEnabled = stepBackEnabled
        )
    }
}

@Composable
fun PlayerDeveloperStatsHud(
    state: PlaybackUiState,
    modifier: Modifier = Modifier
) {
    val snap = state.pipeline
    val meta = snap.metadata
    val fpsFormatted = "%.2f".format(meta.fps.takeIf { it > 0.0 } ?: 0.0)
    val hdrTag = if (snap.pictureFormat.isHdr) "HDR" else "SDR"
    Column(
        modifier = modifier
            .widthIn(max = DesignTokens.Layout.devStatsMaxWidth)
            .enchronGlassPanel()
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.xs)
            .semantics { testTag = "DeveloperStatsHud" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
    ) {
        Text(
            text = stringResource(
                com.xiongzhipeng.enchron.designsystem.R.string.pico_dev_stats_line1,
                snap.activeVideoCodec.ifBlank { meta.videoCodec },
                meta.width,
                meta.height,
                fpsFormatted,
                hdrTag,
                snap.status.name
            ),
            color = EnchronVibrant.headlineText,
            style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
        )
        Text(
            text = stringResource(
                com.xiongzhipeng.enchron.designsystem.R.string.pico_dev_stats_line2,
                snap.decodedVideoFrames,
                snap.droppedVideoFrames,
                snap.deliveryLagMs,
                snap.queuedVideoPackets,
                snap.readVideoPackets,
                snap.surfaceOwner.name
            ),
            color = EnchronVibrant.secondaryText,
            style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
        )
    }
}

@Composable
fun AudioSpectrumVisualizer(
    isPlaying: Boolean,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "AudioSpectrumTransition")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 6.2831855f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "AudioSpectrumPhase"
    )
    val spectrumLabel = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_audio_spectrum_888f88)
    val spectrumState = stringResource(
        if (isPlaying) {
            com.xiongzhipeng.enchron.designsystem.R.string.str_active_923406
        } else {
            com.xiongzhipeng.enchron.designsystem.R.string.str_quiet_c0ebb7
        }
    )
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(
                horizontal = DesignTokens.AudioSpectrum.horizontalInset,
                vertical = DesignTokens.AudioSpectrum.verticalInset
            )
            .semantics {
                testTag = "PlayerUI-audio-spectrum"
                contentDescription = spectrumLabel
                stateDescription = spectrumState
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val barCount = 24
            val spacingPx = DesignTokens.AudioSpectrum.barSpacing.toPx()
            val totalSpacing = spacingPx * (barCount - 1)
            val barWidth = ((size.width - totalSpacing) / barCount).coerceAtLeast(2f)
            val maxH = size.height * 0.6f
            val corner = CornerRadius(barWidth * 0.5f, barWidth * 0.5f)
            for (i in 0 until barCount) {
                val factor = if (isPlaying) {
                    val wave = kotlin.math.sin(phase.toDouble() + i * 0.55)
                    (0.25 + 0.75 * ((wave + 1.0) * 0.5)).toFloat()
                } else {
                    0.18f
                }
                val h = (maxH * factor).coerceAtLeast(barWidth)
                val x = i * (barWidth + spacingPx)
                val y = (size.height - h) * 0.5f
                drawRoundRect(
                    color = DesignTokens.AudioSpectrum.barColor,
                    topLeft = Offset(x, y),
                    size = Size(barWidth, h),
                    cornerRadius = corner
                )
            }
        }
    }
}

@Composable
fun PlaybackSurfaceSeekFeedbackOverlay(
    preview: PlaybackSurfaceGesturePreview,
    modifier: Modifier = Modifier
) {
    val originLabel = formatSurfaceSeekOrigin(preview.originSeconds)
    val deltaLabel = PlaybackSurfaceSeekFeedbackGeometry.signedOffset(preview.offsetSeconds)
    val readout = "$originLabel $deltaLabel"
    val range = preview.lowerReachableOffsetSeconds..preview.upperReachableOffsetSeconds
    val minorTicks = remember(preview.lowerReachableOffsetSeconds, preview.upperReachableOffsetSeconds) {
        PlaybackSurfaceSeekFeedbackGeometry.ticks(range, 5.0)
    }
    val majorTicks = remember(preview.lowerReachableOffsetSeconds, preview.upperReachableOffsetSeconds) {
        (PlaybackSurfaceSeekFeedbackGeometry.ticks(range, 10.0) +
            listOf(preview.lowerReachableOffsetSeconds, preview.upperReachableOffsetSeconds))
            .distinct()
            .sorted()
    }
    val rulerHeight = DesignTokens.PrecisionTimeline.rulerHeight

    Box(
        modifier = modifier
            .width(DesignTokens.SurfaceSeekFeedback.width)
            .height(DesignTokens.SurfaceSeekFeedback.height)
            .enchronGlassPanel(shape = DesignTokens.SurfaceSeekFeedback.cardShape)
            .semantics { testTag = "PlayerUI-surface-seek-feedback" }
    ) {
        Text(
            text = readout,
            color = DesignTokens.PrecisionTimeline.timecodeColor,
            style = PicoTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = DesignTokens.Spacing.xs)
                .padding(horizontal = DesignTokens.Spacing.xs, vertical = DesignTokens.Spacing.xxs)
        )

        Canvas(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(rulerHeight)
        ) {
            val scaleX = size.width / PlaybackSurfaceSeekFeedbackGeometry.WIDTH.toFloat()
            val pixelsPerSecPx = PlaybackSurfaceSeekFeedbackGeometry.pixelsPerSecond.toFloat() * scaleX
            val leadingX = size.width * 0.5f - (preview.offsetSeconds.toFloat() * pixelsPerSecPx)
            val baselineY = size.height - DesignTokens.Spacing.xs.toPx()
            val minorH = DesignTokens.PrecisionTimeline.minorTickHeight.toPx()
            val majorH = DesignTokens.PrecisionTimeline.majorTickHeight.toPx()
            val minorStroke = DesignTokens.Stroke.subtle.toPx()
            val majorStroke = DesignTokens.Stroke.regular.toPx()

            for (tickSec in minorTicks) {
                val x = leadingX + tickSec.toFloat() * pixelsPerSecPx
                if (x in 0f..size.width) {
                    drawLine(
                        color = DesignTokens.PrecisionTimeline.minorTickColor,
                        start = Offset(x, baselineY - minorH),
                        end = Offset(x, baselineY),
                        strokeWidth = minorStroke
                    )
                }
            }
            for (tickSec in majorTicks) {
                val x = leadingX + tickSec.toFloat() * pixelsPerSecPx
                if (x in 0f..size.width) {
                    drawLine(
                        color = DesignTokens.PrecisionTimeline.majorTickColor,
                        start = Offset(x, baselineY - majorH),
                        end = Offset(x, baselineY),
                        strokeWidth = majorStroke
                    )
                }
            }

            val centerX = size.width * 0.5f
            val playheadW = DesignTokens.PrecisionTimeline.playheadWidth.toPx()
            val shadowOffsetX = DesignTokens.PrecisionTimeline.playheadShadowOffsetX.toPx()
            drawRect(
                color = DesignTokens.PrecisionTimeline.playheadShadow,
                topLeft = Offset(centerX - playheadW * 0.5f + shadowOffsetX, 0f),
                size = Size(playheadW, size.height)
            )
            drawRect(
                color = DesignTokens.PrecisionTimeline.playheadColor,
                topLeft = Offset(centerX - playheadW * 0.5f, 0f),
                size = Size(playheadW, size.height)
            )
        }
    }
}

private fun formatSurfaceSeekOrigin(seconds: Double): String {
    val totalSec = seconds.toLong().coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

@Composable
fun PlayerTopChromeBar(
    state: PlaybackUiState,
    onClosePlayback: () -> Unit,
    onToggleImmersive: () -> Unit,
    onSelectEnvironmentAndEnter: (CinemaEnvironmentId, EnvironmentAppearance?) -> Unit,
    onUpdatePictureFormat: (VideoPictureFormat) -> Unit,
    onRestoreAutomaticFormat: () -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int?) -> Unit,
    onSetRate: (Float) -> Unit,
    onSelectEpisode: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onPopupVisibilityChanged: (Boolean) -> Unit = {}
) {
    var showEnvPopup by remember { mutableStateOf(false) }
    var showFormatPopup by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var hadOpenPopup by remember { mutableStateOf(false) }
    val anyPopupOpen = showEnvPopup || showFormatPopup || showMoreMenu
    val isPanoramic = state.pipeline.pictureFormat.projectionKind.isPanoramic

    LaunchedEffect(anyPopupOpen) {
        if (anyPopupOpen) {
            hadOpenPopup = true
            onPopupVisibilityChanged(true)
        } else if (hadOpenPopup) {
            hadOpenPopup = false
            onPopupVisibilityChanged(false)
        }
    }

    LaunchedEffect(showEnvPopup, state.cardEnvironment, state.appearance) {
        if (showEnvPopup && !isPanoramic) {
            kotlinx.coroutines.delay(240L)
            EnvironmentSceneRepository.shared.prefetch(
                environments = listOf(CinemaEnvironmentId.QUIET_ROOM, state.cardEnvironment),
                owner = EnvironmentPrefetchOwner.VIEWS,
                appearance = state.appearance
            )
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronFloatingGlassCircleButton(
                icon = EnchronIcons.Back,
                contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_close_7d9eb7),
                tag = "PlaybackCloseButton",
                onClick = onClosePlayback
            )
            Box {
                EnchronFloatingGlassCircleButton(
                    icon = if (isPanoramic) EnchronIcons.ExpandDiagonal else EnchronIcons.EnvironmentFilled,
                    contentDescription = stringResource(
                        if (isPanoramic) com.xiongzhipeng.enchron.designsystem.R.string.str_enter_panorama_c7e524 else com.xiongzhipeng.enchron.designsystem.R.string.str_dock_49c1e2
                    ),
                    tag = "PlaybackImmersiveToggleButton",
                    onClick = {
                        if (isPanoramic) {
                            onToggleImmersive()
                        } else {
                            showFormatPopup = false
                            showMoreMenu = false
                            showEnvPopup = !showEnvPopup
                        }
                    }
                )
                if (showEnvPopup && !isPanoramic) {
                    EnchronSecondaryPopup(
                        onDismissRequest = { showEnvPopup = false },
                        horizontalPlacement = HorizontalPlacement.alignStart(),
                        verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow),
                        minWidth = DesignTokens.Layout.environmentMenuWidth
                    ) {
                        EnvironmentQuickPickerContent(
                            state = state,
                            onSelect = { env, appearance ->
                                showEnvPopup = false
                                onSelectEnvironmentAndEnter(env, appearance)
                            }
                        )
                    }
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                EnchronFloatingGlassCircleButton(
                    icon = EnchronIcons.SettingsOutline,
                    contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_video_format_5a25e1),
                    tag = "PlaybackVideoFormatButton",
                    onClick = {
                        showEnvPopup = false
                        showMoreMenu = false
                        showFormatPopup = !showFormatPopup
                    }
                )
                if (showFormatPopup) {
                    EnchronSecondaryPopup(
                        onDismissRequest = { showFormatPopup = false },
                        horizontalPlacement = HorizontalPlacement.alignEnd(),
                        verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow),
                        minWidth = DesignTokens.Layout.videoFormatEditorWidth
                    ) {
                        PictureFormatPopupContent(
                            format = state.pipeline.pictureFormat,
                            sourceFormat = state.pipeline.metadata.pictureFormat,
                            onRestoreAutomatic = {
                                showFormatPopup = false
                                onRestoreAutomaticFormat()
                            },
                            onCancel = { showFormatPopup = false },
                            onApply = { updated ->
                                showFormatPopup = false
                                onUpdatePictureFormat(updated)
                            }
                        )
                    }
                }
            }

            Box {
                EnchronFloatingGlassCircleButton(
                    icon = EnchronIcons.More,
                    contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_more_playback_settings_21931e),
                    tag = "PlaybackMenuButton",
                    onClick = {
                        showEnvPopup = false
                        showFormatPopup = false
                        showMoreMenu = !showMoreMenu
                    }
                )
                if (showMoreMenu) {
                    NativePlaybackOptionsMenu(
                        state = state,
                        onDismiss = { showMoreMenu = false },
                        onSelectAudio = onSelectAudio,
                        onSelectSubtitle = onSelectSubtitle,
                        onSetRate = onSetRate,
                        onSelectEpisode = onSelectEpisode
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaybackMorphingDeckShell(
    mode: DeckExpansionMode,
    modifier: Modifier = Modifier,
    useFixedEnvelope: Boolean = true,
    content: @Composable (DeckExpansionMode) -> Unit
) {
    val density = LocalDensity.current
    val padHPx = with(density) { (DesignTokens.ControlBar.paddingH * 2).roundToPx() }
    val padVPx = with(density) { (DesignTokens.ControlBar.paddingV * 2).roundToPx() }
    val envelopeWidthPx = with(density) { DesignTokens.ControlBar.morphEnvelopeWidth.roundToPx() }
    val envelopeHeightPx = with(density) { DesignTokens.ControlBar.morphEnvelopeHeight.roundToPx() }

    var activeMode by remember { mutableStateOf(mode) }
    var outgoingMode by remember { mutableStateOf<DeckExpansionMode?>(null) }
    var isMorphing by remember { mutableStateOf(false) }
    var targetOuterSize by remember { mutableStateOf<IntSize?>(null) }
    var lastSettledSize by remember { mutableStateOf<IntSize?>(null) }
    var transitionToken by remember { mutableIntStateOf(0) }
    var animationStartedToken by remember { mutableIntStateOf(0) }

    val animatedWidth = remember { Animatable(0f) }
    val animatedHeight = remember { Animatable(0f) }
    val incomingAlpha = remember { Animatable(1f) }
    val outgoingAlpha = remember { Animatable(0f) }

    if (mode != activeMode) {
        val origin = if (isMorphing && animatedWidth.value > 0f && animatedHeight.value > 0f) {
            IntSize(animatedWidth.value.roundToInt(), animatedHeight.value.roundToInt())
        } else {
            lastSettledSize
        }
        outgoingMode = activeMode
        activeMode = mode
        targetOuterSize = null
        if (origin != null) {
            isMorphing = true
            lastSettledSize = origin
        }
        transitionToken += 1
    }

    LaunchedEffect(transitionToken, targetOuterSize) {
        val target = targetOuterSize ?: return@LaunchedEffect
        if (!isMorphing) {
            animatedWidth.snapTo(target.width.toFloat())
            animatedHeight.snapTo(target.height.toFloat())
            incomingAlpha.snapTo(1f)
            outgoingAlpha.snapTo(0f)
            lastSettledSize = target
            return@LaunchedEffect
        }
        val origin = lastSettledSize ?: target
        if (animatedWidth.value <= 0f) animatedWidth.snapTo(origin.width.toFloat())
        if (animatedHeight.value <= 0f) animatedHeight.snapTo(origin.height.toFloat())
        incomingAlpha.snapTo(0f)
        outgoingAlpha.snapTo(1f)
        animationStartedToken = transitionToken
        coroutineScope {
            launch {
                animatedWidth.animateTo(
                    targetValue = target.width.toFloat(),
                    animationSpec = EnchronTransitions.panelSpringFloatSpec
                )
            }
            launch {
                animatedHeight.animateTo(
                    targetValue = target.height.toFloat(),
                    animationSpec = EnchronTransitions.panelSpringFloatSpec
                )
            }
            launch {
                outgoingAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = EnchronTransitions.panelContentExitSpec
                )
            }
            launch {
                incomingAlpha.animateTo(
                    targetValue = 1f,
                    animationSpec = EnchronTransitions.panelContentEntranceSpec
                )
            }
        }
        outgoingMode = null
        isMorphing = false
        lastSettledSize = target
    }

    val activeContentWidth = if (activeMode == DeckExpansionMode.COLLAPSED) {
        DesignTokens.Layout.playerControlsContentWidth
    } else {
        DesignTokens.Layout.expandedPlayerControlsContentWidth
    }
    val outMode = outgoingMode
    val outgoingContentWidth = if (outMode == DeckExpansionMode.COLLAPSED) {
        DesignTokens.Layout.playerControlsContentWidth
    } else {
        DesignTokens.Layout.expandedPlayerControlsContentWidth
    }
    val activeContentWidthPx = with(density) { activeContentWidth.roundToPx() }
    val outgoingContentWidthPx = with(density) { outgoingContentWidth.roundToPx() }

    val glassModifier = if (isMorphing && animatedWidth.value > 0f && animatedHeight.value > 0f) {
        val wDp = with(density) { animatedWidth.value.roundToInt().coerceIn(1, envelopeWidthPx).toDp() }
        val hDp = with(density) { animatedHeight.value.roundToInt().coerceIn(1, envelopeHeightPx).toDp() }
        Modifier.size(width = wDp, height = hDp)
    } else {
        Modifier
    }

    val shellModifier = if (useFixedEnvelope) {
        modifier.size(
            width = DesignTokens.ControlBar.morphEnvelopeWidth,
            height = DesignTokens.ControlBar.morphEnvelopeHeight
        )
    } else {
        modifier
    }

    Box(
        modifier = shellModifier,
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = glassModifier
                .enchronGlassPanel(shape = DesignTokens.ShapeToken.card)
                .padding(
                    horizontal = DesignTokens.ControlBar.paddingH,
                    vertical = DesignTokens.ControlBar.paddingV
                ),
            contentAlignment = Alignment.Center
        ) {
            Layout(
                content = {
                    Box(
                        modifier = Modifier.width(activeContentWidth),
                        contentAlignment = Alignment.Center
                    ) {
                        key(activeMode) {
                            content(activeMode)
                        }
                    }
                    if (outMode != null) {
                        Box(
                            modifier = Modifier.width(outgoingContentWidth),
                            contentAlignment = Alignment.Center
                        ) {
                            key(outMode) {
                                content(outMode)
                            }
                        }
                    }
                }
            ) { measurables, constraints ->
                val activePlaceable = measurables[0].measure(
                    Constraints(
                        minWidth = activeContentWidthPx,
                        maxWidth = activeContentWidthPx,
                        minHeight = 0,
                        maxHeight = Constraints.Infinity
                    )
                )
                val outgoingPlaceable = measurables.getOrNull(1)?.measure(
                    Constraints(
                        minWidth = outgoingContentWidthPx,
                        maxWidth = outgoingContentWidthPx,
                        minHeight = 0,
                        maxHeight = Constraints.Infinity
                    )
                )

                val measuredTargetOuter = IntSize(
                    width = activePlaceable.width + padHPx,
                    height = activePlaceable.height + padVPx
                )
                if (targetOuterSize != measuredTargetOuter) {
                    targetOuterSize = measuredTargetOuter
                }
                if (!isMorphing && lastSettledSize != measuredTargetOuter) {
                    lastSettledSize = measuredTargetOuter
                }

                val layoutW = if (isMorphing && constraints.hasFixedWidth) {
                    constraints.maxWidth
                } else {
                    activePlaceable.width.coerceIn(constraints.minWidth, constraints.maxWidth)
                }
                val layoutH = if (isMorphing && constraints.hasFixedHeight) {
                    constraints.maxHeight
                } else {
                    activePlaceable.height.coerceIn(constraints.minHeight, constraints.maxHeight)
                }

                val effectiveOutgoingAlpha = if (isMorphing && animationStartedToken != transitionToken) {
                    1f
                } else {
                    outgoingAlpha.value
                }
                val effectiveIncomingAlpha = if (isMorphing && animationStartedToken != transitionToken) {
                    0f
                } else {
                    incomingAlpha.value
                }

                layout(layoutW, layoutH) {
                    if (outgoingPlaceable != null && effectiveOutgoingAlpha > 0.001f) {
                        outgoingPlaceable.placeRelativeWithLayer(
                            x = (layoutW - outgoingPlaceable.width) / 2,
                            y = (layoutH - outgoingPlaceable.height) / 2
                        ) {
                            alpha = effectiveOutgoingAlpha
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                    }
                    if (!isMorphing) {
                        activePlaceable.placeRelative(
                            x = (layoutW - activePlaceable.width) / 2,
                            y = (layoutH - activePlaceable.height) / 2
                        )
                    } else if (effectiveIncomingAlpha > 0.001f) {
                        activePlaceable.placeRelativeWithLayer(
                            x = (layoutW - activePlaceable.width) / 2,
                            y = (layoutH - activePlaceable.height) / 2
                        ) {
                            alpha = effectiveIncomingAlpha
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WindowPlaybackBottomDeck(
    state: PlaybackUiState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long) -> Unit,
    onStepFrames: (Int) -> Unit,
    onTogglePrecisionTimeline: () -> Unit,
    onClosePlayback: () -> Unit,
    onDismissIssue: () -> Unit,
    modifier: Modifier = Modifier,
    onPrecisionSeekTo: (Long) -> Unit = onSeekTo,
    runtime: PlaybackRuntime? = null
) {
    var mediaInfoExpanded by remember(state.controlsVisible) { mutableStateOf(false) }
    val isPlaying = state.pipeline.status == PlaybackPipelineStatus.RUNNING ||
        state.pipeline.status == PlaybackPipelineStatus.STARVED
    val availability = state.transportAvailability
    val primaryIcon = primaryTransportIcon(availability.primaryAction)
    val primaryDescription = primaryTransportDescription(availability.primaryAction)
    val primaryEnabled = !state.isPlaybackLocked && availability.primaryActionEnabled
    val canSkipForward = !state.isPlaybackLocked && availability.canSkipForward
    val canStepForward = !state.isPlaybackLocked && availability.canStepForward && state.pipeline.metadata.width > 0
    val expansionMode = when {
        state.precisionTimelineExpanded && state.externalSession == null -> DeckExpansionMode.PRECISION_TIMELINE
        mediaInfoExpanded -> DeckExpansionMode.MEDIA_INFO
        else -> DeckExpansionMode.COLLAPSED
    }

    Column(
        modifier = modifier.semantics { testTag = "PlaybackControlOverlay" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        PlaybackIssueView(
            issue = state.activeIssue,
            onClosePlayback = onClosePlayback,
            onDismissIssue = onDismissIssue
        )

        PlaybackMorphingDeckShell(mode = expansionMode, useFixedEnvelope = false) { mode ->
            when (mode) {
                DeckExpansionMode.PRECISION_TIMELINE -> {
                    PlaybackPrecisionTimelineLeaf(
                        runtime = runtime,
                        fallbackPositionUs = state.pipeline.positionUs,
                        fallbackDurationUs = state.pipeline.durationUs,
                        fps = state.pipeline.metadata.fps.toFloat(),
                        isPlaying = isPlaying,
                        onClose = onTogglePrecisionTimeline,
                        onTogglePlayPause = onTogglePlayPause,
                        onStepFrames = onStepFrames,
                        onSeekTo = onPrecisionSeekTo,
                        embedInOuterShell = true,
                        primaryIcon = primaryIcon,
                        primaryContentDescription = primaryDescription,
                        primaryEnabled = primaryEnabled,
                        canStepForward = canStepForward,
                        stepBackEnabled = !state.isPlaybackLocked
                    )
                }
                DeckExpansionMode.MEDIA_INFO -> {
                    ExpandedMediaInformationPanel(
                        state = state,
                        onClose = { mediaInfoExpanded = false }
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { testTag = "PlaybackControlBar" },
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
                    ) {
                        PlaybackMediaInfoWell(
                            state = state,
                            onClickExpand = { mediaInfoExpanded = true }
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (state.externalSession == null) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.ControlBar.buttonSpacing),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.SeekBack15,
                                        contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_back_76900f),
                                        enabled = !state.isPlaybackLocked,
                                        onClick = { onSeekRelative(-15_000_000L) }
                                    )
                                    EnchronGlassCircleButton(
                                        icon = primaryIcon,
                                        contentDescription = primaryDescription,
                                        enabled = primaryEnabled,
                                        tag = "PlaybackPlayPauseButton",
                                        onClick = onTogglePlayPause
                                    )
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.SeekForward15,
                                        contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_forward_f1c65e),
                                        enabled = canSkipForward,
                                        onClick = { onSeekRelative(15_000_000L) }
                                    )
                                }
                                PlaybackTransportProgressBarLeaf(
                                    runtime = runtime,
                                    fallbackPositionUs = state.pipeline.positionUs,
                                    fallbackDurationUs = state.pipeline.durationUs,
                                    enabled = !state.isPlaybackLocked,
                                    shortcutsEnabled = state.playbackShortcutsEnabled,
                                    onSeekCommit = onSeekTo,
                                    onDoubleTapTimeline = onTogglePrecisionTimeline,
                                    tag = "PlaybackScrubSlider",
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Spacer(modifier = Modifier.weight(1f))
                                Text(
                                    text = stringResource(
                                        com.xiongzhipeng.enchron.designsystem.R.string.pico_stream_dimensions_fps,
                                        state.externalSession.width,
                                        state.externalSession.height,
                                        state.externalSession.fps
                                    ),
                                    color = EnchronVibrant.secondaryText,
                                    style = PicoTheme.typography.labelMedium
                                )
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PlaybackControlOverlay(
    state: PlaybackUiState,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long) -> Unit,
    onStepFrames: (Int) -> Unit,
    onTogglePrecisionTimeline: () -> Unit,
    onOpenMenu: (PlayerMenuRoute) -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int?) -> Unit,
    onSetRate: (Float) -> Unit,
    onSelectEpisode: (Int) -> Unit,
    onUpdateDockedPlacement: (Float, Float, Float) -> Unit,
    onResetDockedPlacement: () -> Unit,
    onExitImmersive: () -> Unit,
    onClosePlayback: () -> Unit,
    onDismissIssue: () -> Unit,
    modifier: Modifier = Modifier,
    onPrecisionSeekTo: (Long) -> Unit = onSeekTo,
    runtime: PlaybackRuntime? = null
) {
    var mediaInfoExpanded by remember(state.controlsVisible) { mutableStateOf(false) }
    var placementExpanded by remember(state.controlsVisible) { mutableStateOf(false) }
    var showMoreMenu by remember(state.controlsVisible) { mutableStateOf(false) }
    val isPlaying = state.pipeline.status == PlaybackPipelineStatus.RUNNING ||
        state.pipeline.status == PlaybackPipelineStatus.STARVED
    val availability = state.transportAvailability
    val primaryIcon = primaryTransportIcon(availability.primaryAction)
    val primaryDescription = primaryTransportDescription(availability.primaryAction)
    val primaryEnabled = !state.isPlaybackLocked && availability.primaryActionEnabled
    val canSkipForward = !state.isPlaybackLocked && availability.canSkipForward
    val canStepForward = !state.isPlaybackLocked && availability.canStepForward && state.pipeline.metadata.width > 0
    val settingsAvailable = state.presentation == PlaybackPresentation.DOCKED

    val expansionMode = when {
        state.precisionTimelineExpanded && state.externalSession == null -> DeckExpansionMode.PRECISION_TIMELINE
        mediaInfoExpanded -> DeckExpansionMode.MEDIA_INFO
        placementExpanded && settingsAvailable -> DeckExpansionMode.DOCKED_PLACEMENT
        else -> DeckExpansionMode.COLLAPSED
    }

    Column(
        modifier = modifier.semantics { testTag = "PlaybackControlOverlay" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        PlaybackIssueView(
            issue = state.activeIssue,
            onClosePlayback = onClosePlayback,
            onDismissIssue = onDismissIssue
        )

        PlaybackMorphingDeckShell(mode = expansionMode, useFixedEnvelope = false) { mode ->
            when (mode) {
                DeckExpansionMode.PRECISION_TIMELINE -> {
                    PlaybackPrecisionTimelineLeaf(
                        runtime = runtime,
                        fallbackPositionUs = state.pipeline.positionUs,
                        fallbackDurationUs = state.pipeline.durationUs,
                        fps = state.pipeline.metadata.fps.toFloat(),
                        isPlaying = isPlaying,
                        onClose = onTogglePrecisionTimeline,
                        onTogglePlayPause = onTogglePlayPause,
                        onStepFrames = onStepFrames,
                        onSeekTo = onPrecisionSeekTo,
                        embedInOuterShell = true,
                        primaryIcon = primaryIcon,
                        primaryContentDescription = primaryDescription,
                        primaryEnabled = primaryEnabled,
                        canStepForward = canStepForward,
                        stepBackEnabled = !state.isPlaybackLocked
                    )
                }
                DeckExpansionMode.MEDIA_INFO -> {
                    ExpandedMediaInformationPanel(
                        state = state,
                        onClose = { mediaInfoExpanded = false }
                    )
                }
                DeckExpansionMode.DOCKED_PLACEMENT -> {
                    DockedPlacementPanel(
                        state = state,
                        onUpdatePlacement = onUpdateDockedPlacement,
                        onResetDefaults = onResetDockedPlacement,
                        onClose = { placementExpanded = false }
                    )
                }
                DeckExpansionMode.COLLAPSED -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { testTag = "PlaybackControlBar" },
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
                    ) {
                        PlaybackMediaInfoWell(
                            state = state,
                            onClickExpand = { mediaInfoExpanded = true }
                        )

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(DesignTokens.Interactive.large),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.ControlBar.buttonSpacing),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (settingsAvailable) {
                                        EnchronGlassCircleButton(
                                            icon = EnchronIcons.SettingsOutline,
                                            contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_playback_settings_8bfd34),
                                            iconRotationDegrees = if (placementExpanded) 360f else 0f,
                                            tag = "PlayerPanelDockedSettingsButton",
                                            onClick = {
                                                showMoreMenu = false
                                                placementExpanded = true
                                            }
                                        )
                                    }
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.CollapseDiagonal,
                                        contentDescription = stringResource(
                                            if (settingsAvailable) com.xiongzhipeng.enchron.designsystem.R.string.str_return_to_window_ac5e7e else com.xiongzhipeng.enchron.designsystem.R.string.str_return_to_portal_7feab4
                                        ),
                                        tag = "PlaybackImmersiveToggleButton",
                                        onClick = onExitImmersive
                                    )
                                }

                                Box {
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.More,
                                        contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_more_playback_settings_21931e),
                                        tag = "PlaybackMenuButton",
                                        onClick = {
                                            showMoreMenu = !showMoreMenu
                                            onOpenMenu(if (showMoreMenu) PlayerMenuRoute.ROOT else PlayerMenuRoute.NONE)
                                        }
                                    )
                                    if (showMoreMenu) {
                                        NativePlaybackOptionsMenu(
                                            state = state,
                                            verticalPlacement = VerticalPlacement.above(offset = DesignTokens.Window.popupOffsetAbove),
                                            onDismiss = {
                                                showMoreMenu = false
                                                onOpenMenu(PlayerMenuRoute.NONE)
                                            },
                                            onSelectAudio = onSelectAudio,
                                            onSelectSubtitle = onSelectSubtitle,
                                            onSetRate = onSetRate,
                                            onSelectEpisode = onSelectEpisode
                                        )
                                    }
                                }
                            }

                            if (state.externalSession == null) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.ControlBar.buttonSpacing),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.SeekBack15,
                                        contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_back_76900f),
                                        enabled = !state.isPlaybackLocked,
                                        onClick = { onSeekRelative(-15_000_000L) }
                                    )
                                    EnchronGlassCircleButton(
                                        icon = primaryIcon,
                                        contentDescription = primaryDescription,
                                        enabled = primaryEnabled,
                                        tag = "PlaybackPlayPauseButton",
                                        onClick = onTogglePlayPause
                                    )
                                    EnchronGlassCircleButton(
                                        icon = EnchronIcons.SeekForward15,
                                        contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_forward_f1c65e),
                                        enabled = canSkipForward,
                                        onClick = { onSeekRelative(15_000_000L) }
                                    )
                                }
                            }
                        }

                        if (state.externalSession == null) {
                            PlaybackTransportProgressBarLeaf(
                                runtime = runtime,
                                fallbackPositionUs = state.pipeline.positionUs,
                                fallbackDurationUs = state.pipeline.durationUs,
                                enabled = !state.isPlaybackLocked,
                                shortcutsEnabled = state.playbackShortcutsEnabled,
                                onSeekCommit = onSeekTo,
                                onDoubleTapTimeline = onTogglePrecisionTimeline,
                                tag = "PlaybackScrubSlider"
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackMediaInfoWell(
    state: PlaybackUiState,
    onClickExpand: () -> Unit
) {
    val hoverGroup = rememberEnchronGazeHoverGroup()
    val spatialLabel = formatSpatialSummary(state.pipeline.pictureFormat)
    val technicalLabel = formatTechnicalSummary(state)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(DesignTokens.Layout.playbackMediaInfoHeight)
            .enchronThickMaterialSurface(DesignTokens.ShapeToken.element)
            .enchronGazeTrigger(hoverGroup)
            .clickable(onClick = onClickExpand)
            .padding(horizontal = DesignTokens.ControlBar.titleWellPaddingH)
            .semantics { testTag = "PlayerPanelMediaInformation" },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = state.currentItem?.title ?: state.externalSession?.title ?: stringResource(com.xiongzhipeng.enchron.designsystem.R.string.app_name),
            color = EnchronVibrant.headlineText,
            style = PicoTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.enchronGazeOffsetY(
                group = hoverGroup,
                inactiveY = DesignTokens.Window.zero,
                activeY = DesignTokens.ControlBar.titleWellHoverOffsetY,
                durationMs = DesignTokens.AnimationToken.informationRevealMs
            )
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = DesignTokens.Spacing.xs)
                .enchronGazeReveal(
                    group = hoverGroup,
                    durationMs = DesignTokens.AnimationToken.informationRevealMs,
                    inactiveOffsetY = DesignTokens.Spacing.xxs,
                    activeOffsetY = DesignTokens.Window.zero
                ),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = spatialLabel,
                color = EnchronVibrant.secondaryText,
                style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = technicalLabel,
                color = EnchronVibrant.secondaryText,
                style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ExpandedMediaInformationPanel(
    state: PlaybackUiState,
    onClose: () -> Unit
) {
    val spatialLabel = formatSpatialSummary(state.pipeline.pictureFormat)
    val technicalLabel = formatTechnicalSummary(state)
    val overview = state.currentItem?.overview.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(
                min = DesignTokens.Layout.expandedMediaInformationMinimumHeight,
                max = DesignTokens.Layout.expandedMediaInformationMaximumHeight
            )
            .padding(DesignTokens.Spacing.sm)
            .semantics { testTag = "PlayerPanelMediaInformationExpanded" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        EnchronGlassCircleButton(
            icon = EnchronIcons.Back,
            contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_back_76900f),
            tag = "PlayerPanelMediaInfoClose",
            onClick = onClose
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .enchronVerticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            Text(
                text = state.currentItem?.title ?: state.externalSession?.title ?: stringResource(com.xiongzhipeng.enchron.designsystem.R.string.app_name),
                color = EnchronVibrant.headlineText,
                style = PicoTheme.typography.headlineSmall
            )
            if (overview.isNotBlank()) {
                Text(
                    text = overview,
                    color = EnchronVibrant.primaryText,
                    style = PicoTheme.typography.bodyMedium
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = spatialLabel,
                    color = EnchronVibrant.secondaryText,
                    style = PicoTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
                )
                Text(
                    text = technicalLabel,
                    color = EnchronVibrant.secondaryText,
                    style = PicoTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
}

@Composable
private fun DockedPlacementPanel(
    state: PlaybackUiState,
    onUpdatePlacement: (Float, Float, Float) -> Unit,
    onResetDefaults: () -> Unit,
    onClose: () -> Unit
) {
    val bounds = remember(state.environment) { DockedPlacementBounds.forEnvironment(state.environment) }
    val heightSpan = (bounds.heightRange.endInclusive - bounds.heightRange.start).coerceAtLeast(0.001f)
    val distSpan = (bounds.distanceRange.endInclusive - bounds.distanceRange.start).coerceAtLeast(0.001f)
    val elevSpan = (bounds.elevationRange.endInclusive - bounds.elevationRange.start).coerceAtLeast(0.001f)

    val heightFraction = if (bounds.heightEnabled) {
        ((state.dockedHeightMeters - bounds.heightRange.start) / heightSpan).coerceIn(0f, 1f)
    } else 0f
    val distFraction = if (bounds.distanceEnabled) {
        ((state.dockedDistanceMeters - bounds.distanceRange.start) / distSpan).coerceIn(0f, 1f)
    } else 0f
    val elevFraction = if (bounds.elevationEnabled) {
        ((state.dockedElevationDegrees - bounds.elevationRange.start) / elevSpan).coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(DesignTokens.Spacing.sm)
            .semantics { testTag = "PlayerPanelDockedPlacement" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronGlassCircleButton(
                icon = EnchronIcons.Back,
                contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_close_advanced_settings_6df56e),
                onClick = onClose
            )
            EnchronGlassCircleButton(
                icon = EnchronIcons.Refresh,
                contentDescription = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_restore_defaults_33a392),
                onClick = onResetDefaults
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.heightEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_height_bfe2ec), style = PicoTheme.typography.labelLarge, color = EnchronVibrant.secondaryText)
                Text(
                    text = "%.1f m".format(state.dockedHeightMeters - bounds.heightRange.start),
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = heightFraction,
                detents = emptyList(),
                enabled = bounds.heightEnabled,
                onValueChange = { f ->
                    val raw = bounds.heightRange.start + f * heightSpan
                    val snapped = (raw * 10f).roundToInt() / 10f
                    onUpdatePlacement(snapped, state.dockedDistanceMeters, state.dockedElevationDegrees)
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.distanceEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_distance_b7bdf7), style = PicoTheme.typography.labelLarge, color = EnchronVibrant.secondaryText)
                Text(
                    text = "%.1f m".format(state.dockedDistanceMeters - bounds.distanceRange.start),
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = distFraction,
                detents = emptyList(),
                enabled = bounds.distanceEnabled,
                onValueChange = { f ->
                    val raw = bounds.distanceRange.start + f * distSpan
                    val snapped = (raw * 2f).roundToInt() / 2f
                    onUpdatePlacement(state.dockedHeightMeters, snapped, state.dockedElevationDegrees)
                }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (bounds.elevationEnabled) 1f else DesignTokens.Surface.disabledControlOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_elevation_8a7d4c), style = PicoTheme.typography.labelLarge, color = EnchronVibrant.secondaryText)
                Text(
                    text = "${state.dockedElevationDegrees.roundToInt()}°",
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = EnchronVibrant.headlineText
                )
            }
            EnchronDetentedRangeSlider(
                value = elevFraction,
                detents = emptyList(),
                enabled = bounds.elevationEnabled,
                onValueChange = { f ->
                    val raw = bounds.elevationRange.start + f * elevSpan
                    val snapped = ((raw / 5f).roundToInt() * 5).toFloat()
                    onUpdatePlacement(state.dockedHeightMeters, state.dockedDistanceMeters, snapped)
                }
            )
        }
    }
}

@Composable
fun localizedPlaybackIssueTitle(issue: PlaybackUserVisibleIssue): String {
    return when (issue.title.lowercase()) {
        "failed to load" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_failed_to_load_0e5b00)
        "unable to play" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_unable_to_play_765d58)
        "connection failed" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_connection_failed_42aa4e)
        "playback error" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_playback_error_2ed17d)
        "server certificate changed" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_server_certificate_changed_e81f04)
        "unable to change format" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_unable_to_change_format_c5b83c)
        "audio error" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_audio_error_ce5939)
        "subtitle error" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_subtitle_error_585e53)
        "unable to change display" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_unable_to_change_display_f481c3)
        "conversion failed" -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_conversion_failed_2640f6)
        else -> issue.title
    }
}

@Composable
private fun PlaybackIssueView(
    issue: PlaybackUserVisibleIssue?,
    onClosePlayback: () -> Unit,
    onDismissIssue: () -> Unit
) {
    if (issue == null) return
    val localizedTitle = localizedPlaybackIssueTitle(issue)
    if (issue.locksPlaybackUntilStopped) {
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    text = localizedTitle,
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Text(
                    text = issue.detail,
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText,
                    modifier = Modifier.semantics { testTag = "PlaybackIssueBanner_${issue.code}" }
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = onClosePlayback,
                        colors = EnchronButtonStyles.destructive()
                    ) {
                        Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_close_7d9eb7))
                    }
                }
            }
        )
    } else {
        EnchronStatusBanner(
            title = localizedTitle,
            detail = issue.detail,
            isError = true,
            actionLabel = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_ok_565339),
            onAction = onDismissIssue,
            tag = "PlaybackIssueBanner_${issue.code}"
        )
    }
}

@Composable
private fun NativePlaybackOptionsMenu(
    state: PlaybackUiState,
    onDismiss: () -> Unit,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int?) -> Unit,
    onSetRate: (Float) -> Unit,
    onSelectEpisode: (Int) -> Unit,
    verticalPlacement: VerticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow)
) {
    var openSubMenu by remember { mutableStateOf<PlayerMenuRoute?>(null) }
    val audioTracks = state.pipeline.metadata.audioTracks
    val subtitleTracks = state.pipeline.metadata.subtitleTracks
    val activeAudioName = audioTracks.firstOrNull { it.streamIndex == state.pipeline.selectedAudioStreamIndex }?.title
        ?: if (audioTracks.isEmpty()) stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_off_ca7981) else stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_default_21b111)
    val activeSubName = subtitleTracks.firstOrNull { it.streamIndex == state.pipeline.selectedSubtitleStreamIndex }?.title
        ?: stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_off_ca7981)
    val speedPresets = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 3.0f, 5.0f)

    Menu(
        onDismissRequest = onDismiss,
        positionProvider = rememberMenuPositionProvider(
            horizontalPlacement = HorizontalPlacement.alignEnd(),
            verticalPlacement = verticalPlacement
        ),
        modifier = Modifier.semantics { testTag = "NativePlaybackOptionsMenu" }
    ) {
        MenuItem(
            title = { Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_subtitles_0ee695)) },
            subtitle = { Text(text = activeSubName) },
            trailingIcon = {
                EnchronIconView(
                    icon = EnchronIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
            },
            onClick = {
                openSubMenu = if (openSubMenu == PlayerMenuRoute.SUBTITLE_TRACKS) null else PlayerMenuRoute.SUBTITLE_TRACKS
            },
            subMenu = if (openSubMenu == PlayerMenuRoute.SUBTITLE_TRACKS) {
                {
                    SubMenu(
                        onDismissRequest = { openSubMenu = null },
                        positionProvider = rememberSubMenuPositionProvider()
                    ) {
                        subtitleTracks.forEach { track ->
                            MenuItem(
                                title = { Text(text = track.title) },
                                subtitle = { Text(text = track.codecName) },
                                trailingIcon = if (track.streamIndex == state.pipeline.selectedSubtitleStreamIndex) {
                                    {
                                        EnchronIconView(
                                            icon = EnchronIcons.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                        )
                                    }
                                } else null,
                                onClick = {
                                    onSelectSubtitle(track.streamIndex)
                                    openSubMenu = null
                                    onDismiss()
                                }
                            )
                        }
                        MenuItem(
                            title = { Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_off_ca7981)) },
                            trailingIcon = if (state.pipeline.selectedSubtitleStreamIndex == -1) {
                                {
                                    EnchronIconView(
                                        icon = EnchronIcons.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                    )
                                }
                            } else null,
                            onClick = {
                                onSelectSubtitle(null)
                                openSubMenu = null
                                onDismiss()
                            }
                        )
                    }
                }
            } else null
        )

        if (audioTracks.isNotEmpty()) {
            MenuItem(
                title = { Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_audio_track_f3161d)) },
                subtitle = { Text(text = activeAudioName) },
                trailingIcon = {
                    EnchronIconView(
                        icon = EnchronIcons.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                    )
                },
                onClick = {
                    openSubMenu = if (openSubMenu == PlayerMenuRoute.AUDIO_TRACKS) null else PlayerMenuRoute.AUDIO_TRACKS
                },
                subMenu = if (openSubMenu == PlayerMenuRoute.AUDIO_TRACKS) {
                    {
                        SubMenu(
                            onDismissRequest = { openSubMenu = null },
                            positionProvider = rememberSubMenuPositionProvider()
                        ) {
                            audioTracks.forEach { track ->
                                MenuItem(
                                    title = { Text(text = track.title) },
                                    subtitle = {
                                        Text(
                                            text = stringResource(
                                                com.xiongzhipeng.enchron.designsystem.R.string.pico_audio_track_meta,
                                                track.channels,
                                                track.codecName
                                            )
                                        )
                                    },
                                    trailingIcon = if (track.streamIndex == state.pipeline.selectedAudioStreamIndex) {
                                        {
                                            EnchronIconView(
                                                icon = EnchronIcons.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        onSelectAudio(track.streamIndex)
                                        openSubMenu = null
                                        onDismiss()
                                    }
                                )
                            }
                        }
                    }
                } else null
            )
        }

        MenuItem(
            title = { Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_playback_speed_4b2f5d)) },
            subtitle = { Text(text = formatRateLabel(state.pipeline.playbackRate)) },
            trailingIcon = {
                EnchronIconView(
                    icon = EnchronIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
            },
            onClick = {
                openSubMenu = if (openSubMenu == PlayerMenuRoute.PLAYBACK_SPEED) null else PlayerMenuRoute.PLAYBACK_SPEED
            },
            subMenu = if (openSubMenu == PlayerMenuRoute.PLAYBACK_SPEED) {
                {
                    SubMenu(
                        onDismissRequest = { openSubMenu = null },
                        positionProvider = rememberSubMenuPositionProvider()
                    ) {
                        speedPresets.forEach { rate ->
                            MenuItem(
                                title = { Text(text = formatRateLabel(rate)) },
                                trailingIcon = if (abs(state.pipeline.playbackRate - rate) < 0.02f) {
                                    {
                                        EnchronIconView(
                                            icon = EnchronIcons.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                        )
                                    }
                                } else null,
                                onClick = {
                                    onSetRate(rate)
                                    openSubMenu = null
                                    onDismiss()
                                }
                            )
                        }
                    }
                }
            } else null
        )

        if (state.queue.size > 1) {
            MenuItem(
                title = { Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_episodes_83f972)) },
                trailingIcon = {
                    EnchronIconView(
                        icon = EnchronIcons.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                    )
                },
                onClick = {
                    openSubMenu = if (openSubMenu == PlayerMenuRoute.ENVIRONMENTS) null else PlayerMenuRoute.ENVIRONMENTS
                },
                subMenu = if (openSubMenu == PlayerMenuRoute.ENVIRONMENTS) {
                    {
                        SubMenu(
                            onDismissRequest = { openSubMenu = null },
                            positionProvider = rememberSubMenuPositionProvider()
                        ) {
                            state.queue.forEachIndexed { idx, ep ->
                                MenuItem(
                                    title = { Text(text = ep.title) },
                                    trailingIcon = if (idx == state.currentQueueIndex) {
                                        {
                                            EnchronIconView(
                                                icon = EnchronIcons.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        onSelectEpisode(idx)
                                        openSubMenu = null
                                        onDismiss()
                                    }
                                )
                            }
                        }
                    }
                } else null
            )
        }
    }
}

@Composable
private fun EnvironmentQuickPickerContent(
    state: PlaybackUiState,
    onSelect: (CinemaEnvironmentId, EnvironmentAppearance?) -> Unit
) {
    val cardEnv = CinemaEnvironmentId.TIDAL

    Column(
        modifier = Modifier
            .width(DesignTokens.Layout.environmentMenuWidth)
            .padding(DesignTokens.Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Text(
            text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_view_in_an_environment_b69609),
            style = PicoTheme.typography.labelLarge,
            color = EnchronVibrant.secondaryText,
            modifier = Modifier.padding(horizontal = DesignTokens.Spacing.sm, vertical = DesignTokens.Spacing.xxs)
        )
        DockEnvironmentRow(
            environment = CinemaEnvironmentId.QUIET_ROOM,
            appearance = null,
            selected = state.environment == CinemaEnvironmentId.QUIET_ROOM,
            onClick = { onSelect(CinemaEnvironmentId.QUIET_ROOM, null) }
        )
        Divider(modifier = Modifier.fillMaxWidth())
        DockEnvironmentRow(
            environment = cardEnv,
            appearance = EnvironmentAppearance.LIGHT,
            selected = state.environment == cardEnv && state.appearance == EnvironmentAppearance.LIGHT,
            onClick = { onSelect(cardEnv, EnvironmentAppearance.LIGHT) }
        )
        DockEnvironmentRow(
            environment = cardEnv,
            appearance = EnvironmentAppearance.DARK,
            selected = state.environment == cardEnv && state.appearance == EnvironmentAppearance.DARK,
            onClick = { onSelect(cardEnv, EnvironmentAppearance.DARK) }
        )
    }
}

@Composable
private fun DockEnvironmentRow(
    environment: CinemaEnvironmentId,
    appearance: EnvironmentAppearance?,
    selected: Boolean,
    onClick: () -> Unit
) {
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
            painter = painterResource(dockEnvironmentThumbnail(environment, appearance)),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(DesignTokens.Menu.environmentThumbnailSize)
                .clip(CircleShape)
        )
        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)) {
            Text(
                text = environmentLabel(environment),
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText
            )
            if (appearance != null) {
                Text(
                    text = appearanceLabel(appearance),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.secondaryText
                )
            }
        }
    }
}

@Composable
private fun PictureFormatPopupContent(
    format: VideoPictureFormat,
    sourceFormat: VideoPictureFormat,
    onRestoreAutomatic: () -> Unit,
    onCancel: () -> Unit,
    onApply: (VideoPictureFormat) -> Unit
) {
    var draftProjection by remember(format) { mutableStateOf(format.projectionKind) }
    var draftCustomAngle by remember(format) { mutableIntStateOf(format.horizontalFieldOfViewDegrees.coerceIn(180, 360)) }
    var draftStereo by remember(format) { mutableStateOf(format.viewPackingKind) }

    val presetProjections = listOf(
        VideoProjectionKind.RECTANGULAR,
        VideoProjectionKind.VR180,
        VideoProjectionKind.EQUIRECTANGULAR360
    )
    val stereoOptions = listOf(
        VideoViewPackingKind.MONO,
        VideoViewPackingKind.SIDE_BY_SIDE,
        VideoViewPackingKind.TOP_AND_BOTTOM
    )
    val isCustomAngle = draftProjection == VideoProjectionKind.CUSTOM_ANGLE
    val angleDetents = remember { (0..18).map { it / 18f } }

    Column(
        modifier = Modifier
            .width(DesignTokens.Layout.videoFormatEditorWidth)
            .padding(DesignTokens.Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)) {
            Text(
                text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_video_format_5a25e1),
                style = PicoTheme.typography.titleMedium,
                color = EnchronVibrant.headlineText
            )
            Text(
                text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_choose_video_presentation),
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.secondaryText
            )
        }

        val isAutomatic = !format.isUserOverride
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (isAutomatic) DesignTokens.Surface.disabledControlOpacity else 1f)
                .clip(DesignTokens.ShapeToken.small)
                .let { base ->
                    if (!isAutomatic) base.enchronGazeHighlight().clickable(onClick = onRestoreAutomatic) else base
                }
                .padding(vertical = DesignTokens.Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronIconView(
                icon = if (isAutomatic) EnchronIcons.CheckCircleFilled else EnchronIcons.Refresh,
                contentDescription = null,
                tint = EnchronVibrant.headlineText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
            )
            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)) {
                Text(
                    text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_automatic_d461a4),
                    style = PicoTheme.typography.bodyLarge,
                    color = EnchronVibrant.headlineText
                )
                Text(
                    text = formatSpatialSummary(sourceFormat),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.secondaryText
                )
            }
        }

        Divider(modifier = Modifier.fillMaxWidth())

        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
            Text(
                text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_projection_54be5f),
                style = PicoTheme.typography.labelLarge,
                color = EnchronVibrant.secondaryText
            )
            EnchronTextSegmentedCapsule(
                labels = presetProjections.map { projectionLabel(it) },
                selectedIndex = if (isCustomAngle) -1 else presetProjections.indexOf(draftProjection).coerceAtLeast(0),
                onSelect = { idx -> draftProjection = presetProjections[idx] },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (isCustomAngle) 1f else DesignTokens.Interactive.inactiveSelectionOpacity),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_custom_angle_81a118),
                    style = PicoTheme.typography.labelLarge,
                    color = EnchronVibrant.secondaryText
                )
                Text(
                    text = "${draftCustomAngle}°",
                    style = PicoTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    color = if (isCustomAngle) EnchronVibrant.headlineText else EnchronVibrant.secondaryText
                )
            }
            EnchronDetentedRangeSlider(
                value = ((draftCustomAngle - 180f) / 180f).coerceIn(0f, 1f),
                detents = angleDetents,
                onValueChange = { f ->
                    val deg = (180 + (f * 18f).roundToInt() * 10).coerceIn(180, 360)
                    draftCustomAngle = deg
                    draftProjection = VideoProjectionKind.CUSTOM_ANGLE
                }
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
            Text(
                text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_stereo_layout_abd967),
                style = PicoTheme.typography.labelLarge,
                color = EnchronVibrant.secondaryText
            )
            EnchronTextSegmentedCapsule(
                labels = stereoOptions.map { packingLabel(it) },
                selectedIndex = stereoOptions.indexOf(draftStereo).coerceAtLeast(0),
                onSelect = { idx -> draftStereo = stereoOptions[idx] },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
        ) {
            Button(
                onClick = onCancel,
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_cancel_19766e))
            }
            Button(
                onClick = {
                    onApply(
                        format.copy(
                            projectionKind = draftProjection,
                            horizontalFieldOfViewDegrees = draftCustomAngle,
                            viewPackingKind = draftStereo,
                            isUserOverride = true
                        )
                    )
                },
                size = ButtonDefaults.Small
            ) {
                Text(text = stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_apply_31e392))
            }
        }
    }
}

@Composable
private fun formatSpatialSummary(format: VideoPictureFormat): String {
    val proj = if (format.projectionKind == VideoProjectionKind.CUSTOM_ANGLE) {
        "${format.horizontalFieldOfViewDegrees}°"
    } else {
        projectionLabel(format.projectionKind)
    }
    return "$proj · ${packingLabel(format.viewPackingKind)}"
}

@Composable
private fun formatTechnicalSummary(state: PlaybackUiState): String {
    val meta = state.pipeline.metadata
    if (meta.width <= 0 || meta.height <= 0) return stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_media_info_unavailable)
    val range = when {
        state.pipeline.pictureFormat.dolbyVisionProfile >= 0 -> "Dolby Vision"
        state.pipeline.pictureFormat.isHdr -> "HDR"
        else -> "SDR"
    }
    val codec = state.pipeline.activeVideoCodec.ifBlank { meta.videoCodec }.uppercase()
    val fpsPart = if (meta.fps > 0.0) " · ${"%.0f".format(meta.fps)} fps" else ""
    return "${meta.width}×${meta.height} · $range · $codec$fpsPart"
}

private fun formatRateLabel(rate: Float): String {
    val rounded = rate.roundToInt()
    return if (abs(rate - rounded) < 0.01f) "${rounded}×" else "${rate}×"
}

@Composable
private fun environmentLabel(env: CinemaEnvironmentId): String {
    return when (env) {
        CinemaEnvironmentId.QUIET_ROOM -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_environment_quiet_room)
        CinemaEnvironmentId.OCEAN -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_ocean_fed126)
        CinemaEnvironmentId.TIDAL -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_tidal_f8251b)
    }
}

@Composable
private fun appearanceLabel(appearance: EnvironmentAppearance): String {
    return if (appearance == EnvironmentAppearance.DARK) {
        stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_dark_mode_df8c7c)
    } else {
        stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_light_mode_4d72e7)
    }
}

@DrawableRes
private fun dockEnvironmentThumbnail(
    env: CinemaEnvironmentId,
    appearance: EnvironmentAppearance?
): Int {
    return when (env) {
        CinemaEnvironmentId.QUIET_ROOM -> R.drawable.dock_environment_quiet_room
        CinemaEnvironmentId.OCEAN -> if (appearance == EnvironmentAppearance.DARK) {
            R.drawable.dock_environment_ocean_dark
        } else {
            R.drawable.dock_environment_ocean_light
        }
        CinemaEnvironmentId.TIDAL -> if (appearance == EnvironmentAppearance.DARK) {
            R.drawable.dock_environment_tidal_dark
        } else {
            R.drawable.dock_environment_tidal_light
        }
    }
}

@Composable
private fun projectionLabel(proj: VideoProjectionKind): String {
    return when (proj) {
        VideoProjectionKind.RECTANGULAR -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_projection_flat)
        VideoProjectionKind.VR180 -> "180°"
        VideoProjectionKind.EQUIRECTANGULAR360 -> "360°"
        VideoProjectionKind.CUSTOM_ANGLE -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.str_custom_angle_81a118)
    }
}

@Composable
private fun packingLabel(pack: VideoViewPackingKind): String {
    return when (pack) {
        VideoViewPackingKind.MONO -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_packing_mono)
        VideoViewPackingKind.SIDE_BY_SIDE -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_packing_sbs)
        VideoViewPackingKind.TOP_AND_BOTTOM -> stringResource(com.xiongzhipeng.enchron.designsystem.R.string.pico_packing_tb)
    }
}
