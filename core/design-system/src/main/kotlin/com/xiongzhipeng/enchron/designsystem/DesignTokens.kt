package com.xiongzhipeng.enchron.designsystem

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min

object DesignTokens {

    object Spacing {
        val xxs: Dp = 4.dp
        val xs: Dp = 8.dp
        val sm: Dp = 12.dp
        val md: Dp = 16.dp
        val lg: Dp = 20.dp
        val xl: Dp = 24.dp
        val xxl: Dp = 32.dp
        val xxxl: Dp = 48.dp
    }

    object Radius {
        val panel: Dp = 40.dp
        val card: Dp = 32.dp
        val element: Dp = 24.dp
        val small: Dp = 12.dp

        fun concentric(outer: Dp, padding: Dp): Dp {
            return max(outer.value - padding.value, 0f).dp
        }
    }

    object ShapeToken {
        val panel = RoundedCornerShape(Radius.panel)
        val card = RoundedCornerShape(Radius.card)
        val element = RoundedCornerShape(Radius.element)
        val small = RoundedCornerShape(Radius.small)
        val sourceSidebarRow = RoundedCornerShape(SourceSidebar.rowCornerRadius)
        val menuRow = CircleShape
        val menuNumber = RoundedCornerShape(Radius.small)
        val menuNumberTarget = RoundedCornerShape(Radius.small + Spacing.xs)

        fun menu(containerRadius: Dp = 0.dp): RoundedCornerShape {
            val resolved = max(Menu.cornerRadius.value, containerRadius.value).dp
            return RoundedCornerShape(resolved)
        }
    }

    object Interactive {
        val mini: Dp = 28.dp
        val compact: Dp = 36.dp
        val regular: Dp = 44.dp
        val large: Dp = 60.dp
        val xl: Dp = 64.dp
        val rowHeight: Dp = 60.dp
        val buttonSpacing: Dp = 16.dp
        const val inactiveSelectionOpacity: Float = 0.6f
        const val viewModeInactiveOpacity: Float = 0.45f
        val toggleTrackWidth: Dp = 50.dp
        val toggleTrackHeight: Dp = 30.dp
        val toggleKnobSize: Dp = 26.dp
        val toggleKnobInset: Dp = 2.dp
        val detentEmphasis: Dp = 3.dp
        val selectionIndicatorSize: Dp = 22.dp
        val statusDotSize: Dp = 8.dp
        val menuRowVisualHeight: Dp = regular
    }

    object AnimationToken {
        const val controlsTransitionMs: Int = 400
        const val panelSpringDurationMs: Int = 700
        const val panelSpringBounce: Float = 0.15f
        const val environmentPlateMorphDurationMs: Int = 1000
        const val environmentPlateMorphBounce: Float = 0.08f
        const val environmentContentFadeDurationMs: Int = 150
        const val environmentControlsFadeDurationMs: Int = 450
        const val menuPopupDurationMs: Int = 400
        const val menuInitialScale: Float = 0.1f
        const val panelContentExitMs: Int = 315
        const val panelContentEntranceMs: Int = 438
        const val panelContentEntranceDelayMs: Int = 210
        const val fadeInMs: Int = 250
        const val levelTransitionMs: Int = 250
        const val levelExitDurationMs: Int = 120
        const val levelEnterDurationMs: Int = 250
        const val levelPlaceholderThresholdMs: Int = 400
        const val informationRevealMs: Int = 200
        const val skeletonCycleMs: Int = 1000
        const val symbolRotateSpeed: Float = 2.0f
    }

    enum class ScrimCurve {
        LINEAR,
        EASE_IN_OUT;

        fun evaluate(progress: Double): Double {
            val t = progress.coerceIn(0.0, 1.0)
            return when (this) {
                LINEAR -> t
                EASE_IN_OUT -> t * t * (3.0 - 2.0 * t)
            }
        }
    }

    data class ScrimKeyframe(
        val location: Double,
        val opacity: Double,
        val curve: ScrimCurve
    ) {
        companion object {
            fun stops(keyframes: List<ScrimKeyframe>, sampleCount: Int): List<Pair<Float, Color>> {
                return (0..sampleCount).map { index ->
                    val t = index.toDouble() / sampleCount.toDouble()
                    t.toFloat() to Color.Black.copy(alpha = opacity(t, keyframes).toFloat())
                }
            }

            fun opacity(location: Double, keyframes: List<ScrimKeyframe>): Double {
                val first = keyframes.firstOrNull() ?: return 0.0
                val last = keyframes.lastOrNull() ?: return 0.0
                if (location <= first.location) return first.opacity
                if (location >= last.location) return last.opacity
                for (i in 0 until keyframes.size - 1) {
                    val start = keyframes[i]
                    val end = keyframes[i + 1]
                    if (location <= end.location) {
                        val span = end.location - start.location
                        val progress = if (span > 0.0) (location - start.location) / span else 1.0
                        return start.opacity + (end.opacity - start.opacity) * end.curve.evaluate(progress)
                    }
                }
                return last.opacity
            }
        }
    }

    object LoadingSpinner {
        const val glowOpacity: Float = 0.15f
        const val foregroundOpacity: Float = 0.9f
        const val cycleDurationMs: Int = 5400
        const val expandCollapseDurationMs: Int = 667
        const val constantRotationDegrees: Float = 1520f
        const val extraDegreesPerCycle: Float = 250f
        const val tailDegreesOffset: Float = -20f
        const val cyclesPerLoop: Int = 4
        val expandDelaysMs: List<Int> = listOf(0, 1350, 2700, 4050)
        val collapseDelaysMs: List<Int> = listOf(667, 2017, 3367, 4717)
    }

    object Theme {
        val accent: Color = Color(0xFFF4E0E8)
        val surfaceContainerHighest: Color = Color.White.copy(alpha = 0.12f)
        val onSurfaceVariant: Color = Color.White.copy(alpha = 0.68f)
        val tertiary: Color = accent
    }

    object AudioSpectrum {
        val barSpacing: Dp = 6.dp
        val horizontalInset: Dp = Spacing.xxxl
        val verticalInset: Dp = Spacing.xxl
        val barColor: Color = Theme.accent
    }

    data class PressFeedbackSpec(
        val pressedScale: Float,
        val maximumVisualInsetDp: Float,
        val pressDurationMs: Int,
        val releaseResponseSeconds: Float,
        val releaseDampingFraction: Float,
        val holdDurationMs: Int
    ) {
        fun effectivePressedScale(widthDp: Float, heightDp: Float): Float {
            val shortestSide = min(widthDp, heightDp)
            if (shortestSide <= 0f) return pressedScale
            val insetLimitedScale = 1f - (maximumVisualInsetDp * 2f / shortestSide)
            return max(pressedScale, insetLimitedScale)
        }
    }

    object PressFeedback {
        val card = PressFeedbackSpec(0.97f, 4f, 80, 0.30f, 0.60f, 150)
        val row = PressFeedbackSpec(0.985f, 2f, 60, 0.24f, 0.72f, 110)
        val control = PressFeedbackSpec(0.96f, 3f, 80, 0.28f, 0.65f, 140)
        val icon = PressFeedbackSpec(0.90f, 3.5f, 80, 0.26f, 0.48f, 150)
    }

    object Surface {
        const val disabledControlOpacity: Float = 0.42f
        const val disabledIconOpacity: Float = 0.32f
        const val artworkPlaceholderOpacity: Float = 0.58f
        val destructiveAction: Color = Color(0xFFD12C2C).copy(alpha = 0.82f)
        val menuDismissInput: Color = Color.Black.copy(alpha = 0.001f)
        val hudBackdrop: Color = Color.Black.copy(alpha = 0.62f)
        val card: Color = Color.White.copy(alpha = 0.03f)
        val elevated: Color = Color.White.copy(alpha = 0.04f)
        val overlay: Color = Color.White.copy(alpha = 0.06f)
        val selected: Color = Color.White.copy(alpha = 0.08f)
        val border: Color = Color.White.copy(alpha = 0.05f)
        val divider: Color = Color.White.copy(alpha = 0.14f)
        val supportingText: Color = Color.White.copy(alpha = 0.72f)
        const val textScrimCoverageFraction: Float = 0.8f
        const val textScrimPlateauFraction: Float = 0.4f
        const val textScrimOpacity: Double = 1.0
        const val textScrimSampleCount: Int = 24
        val accessoryText: Color = Color.White.copy(alpha = 0.88f)
        val selectionHeaderText: Color = Color.White
        val focusBorder: Color = Theme.accent
        const val edgeStrokeOpacity: Float = 0.25f
        val chromeBorder: Color = Theme.accent.copy(alpha = edgeStrokeOpacity)

        fun textScrimKeyframes(leadFraction: Double): List<ScrimKeyframe> {
            return listOf(
                ScrimKeyframe(0.0, 0.0, ScrimCurve.LINEAR),
                ScrimKeyframe(leadFraction, textScrimOpacity, ScrimCurve.EASE_IN_OUT),
                ScrimKeyframe(1.0, textScrimOpacity, ScrimCurve.LINEAR)
            )
        }

        fun textScrimStops(leadFraction: Double): List<Pair<Float, Color>> {
            return ScrimKeyframe.stops(textScrimKeyframes(leadFraction), textScrimSampleCount)
        }
    }

    object Stroke {
        val subtle: Dp = 0.5.dp
        val regular: Dp = 1.0.dp
        val bold: Dp = 1.5.dp
    }

    object Layout {
        val settingsValueColumnWidth: Dp = 160.dp
        val settingsSelectionPreviewHeight: Dp = 86.dp
        val playerControlsContentWidth: Dp = 680.dp
        val expandedPlayerControlsContentWidth: Dp = 880.dp
        val playbackMediaInfoHeight: Dp = 72.dp
        val ornamentGap: Dp = 20.dp
        val windowEdgeFadeHeight: Dp = 64.dp
        val expandedMediaInformationMinimumHeight: Dp =
            playbackMediaInfoHeight + Spacing.sm + Interactive.large + Spacing.xxl
        val expandedMediaInformationMaximumHeight: Dp = 420.dp
        val videoFormatEditorWidth: Dp = 520.dp
        val environmentMenuWidth: Dp = 360.dp
        val settingsReadingColumnWidth: Dp = 820.dp
    }

    object TypographySizes {
        val monospacedDetail = 9.sp
    }

    object ButtonIcon {
        val compactArtwork: Dp = 16.dp
        val standardArtwork: Dp = 20.dp
        val primaryArtwork: Dp = 32.dp
        val labelArtwork: Dp = 14.dp
    }

    object Card {
        val captionLineHeight: Dp = 22.dp
        const val skeletonMinimumOpacity: Float = 0.55f
        val paddingH: Dp = Spacing.md
        val paddingV: Dp = 14.dp
        val gridMin: Dp = 224.dp
        val posterWidth: Dp = 180.dp
        val posterHeight: Dp = (180f * 3f / 2f).dp
        val stillWidth: Dp = 304.dp
        val stillHeight: Dp = 205.dp
        val thumbnailHeight: Dp = 140.dp
        val gridSpacing: Dp = Spacing.md
        const val gridRevealDurationMs: Int = 250
        const val gridRevealLayoutDelayMs: Int = 16
        const val gridRevealPrefetchCount: Int = 24
        val placeholderIconSize: Dp = 45.dp
    }

    object EnvironmentCard {
        val width: Dp = 390.dp
        val height: Dp = 428.dp
        val informationHeight: Dp = 128.dp
        val cornerRadius: Dp = Radius.card
        val chromePadding: Dp = 18.dp
        val informationPaddingH: Dp = 36.dp
        val informationPaddingBottom: Dp = Spacing.xl
        val topScrimHeight: Dp = 112.dp
        const val atmosphericContrastReduction: Float = 0.68f
        const val atmosphericDesaturation: Float = 0.38f
        val atmosphericBlurRadius: Dp = 2.6.dp

        data class Metrics(
            val width: Dp,
            val height: Dp,
            val informationHeight: Dp,
            val chromePadding: Dp,
            val informationPaddingH: Dp,
            val informationPaddingBottom: Dp,
            val topScrimHeight: Dp,
            val atmosphericBlurRadius: Dp
        )

        fun metrics(scale: Float): Metrics {
            return Metrics(
                width = (width.value * scale).dp,
                height = (height.value * scale).dp,
                informationHeight = (informationHeight.value * scale).dp,
                chromePadding = (chromePadding.value * scale).dp,
                informationPaddingH = (informationPaddingH.value * scale).dp,
                informationPaddingBottom = (informationPaddingBottom.value * scale).dp,
                topScrimHeight = (topScrimHeight.value * scale).dp,
                atmosphericBlurRadius = (atmosphericBlurRadius.value * scale).dp
            )
        }
    }

    object EnvironmentHome {
        val width: Dp = 1088.dp
        val headerHeight: Dp = 84.dp
        val controlsPadding: Dp = 8.dp
        val controlsSpacing: Dp = 8.dp
        val buttonSize: Dp = 60.dp
        val compactWidth: Dp = buttonSize * 3 + controlsSpacing * 2 + controlsPadding * 2
        val compactHeight: Dp = buttonSize + controlsPadding * 2
        const val disabledOpacity: Float = 0.32f
        const val hoverDismissDelayMs: Int = 200
    }

    object EnvironmentCarousel {
        val referenceWindowWidth: Dp = 1536.dp
        val stageWidth: Dp = EnvironmentHome.width
        val stageHeight: Dp = 510.dp
        val centerCardGap: Dp = 420.dp
        val outerCardGap: Dp = 140.dp
        val centerDepthOffset: Dp = 136.dp
        val sideDepthOffset: Dp = 70.dp
        val windowFrontClearance: Dp = 16.dp
        val dragDistance: Dp = 250.dp
        val edgeSlideOutDistance: Dp = 300.dp
        val edgeDepthRetreat: Dp = 42.dp

        data class Metrics(
            val stageWidth: Dp,
            val stageHeight: Dp,
            val dragDistance: Dp,
            val centerCardGap: Dp,
            val outerCardGap: Dp,
            val centerDepthOffset: Dp,
            val sideDepthOffset: Dp,
            val edgeSlideOutDistance: Dp,
            val edgeDepthRetreat: Dp,
            val windowFrontClearance: Dp
        )

        fun metrics(scale: Float): Metrics {
            return Metrics(
                stageWidth = (stageWidth.value * scale).dp,
                stageHeight = (stageHeight.value * scale).dp,
                dragDistance = (dragDistance.value * scale).dp,
                centerCardGap = (centerCardGap.value * scale).dp,
                outerCardGap = (outerCardGap.value * scale).dp,
                centerDepthOffset = (centerDepthOffset.value * scale).dp,
                sideDepthOffset = (sideDepthOffset.value * scale).dp,
                edgeSlideOutDistance = (edgeSlideOutDistance.value * scale).dp,
                edgeDepthRetreat = (edgeDepthRetreat.value * scale).dp,
                windowFrontClearance = windowFrontClearance
            )
        }
    }

    object SourceConnection {
        val panelWidth: Dp = 420.dp
        const val credentialRevealDelayMs: Int = 180
        const val disabledActionOpacity: Float = 0.5f
        const val successHoldDurationMs: Int = 1000
        val failureColor: Color = Color(0xFFE53935)
        val timeoutColor: Color = Color(0xFFFB8C00)
        val successColor: Color = Theme.accent
    }

    object EmbyDetail {
        const val heroHeightFraction: Float = 0.82f
        val heroMinimumHeight: Dp = 520.dp
        val logoMaxWidth: Dp = 460.dp
        val logoMaxHeight: Dp = 160.dp
        val overviewMaxWidth: Dp = 720.dp
        val creditMaxWidth: Dp = 320.dp
        val aboutCardWidth: Dp = 520.dp
        val aboutColumnWidth: Dp = 260.dp
        const val backdropRequestWidth: Int = 2048
        const val titleWashStrength: Float = 0.4f
        const val titleWashSpread: Float = 1.7f
        val topContentInset: Dp = Interactive.large + Spacing.lg * 2
        const val backdropFadeFraction: Float = 0.7f
        const val heroSettleFraction: Float = 0.35f
        const val backdropWaitLimitMs: Int = 1500
        const val backdropPollIntervalMs: Int = 16
        const val backdropEntranceDurationMs: Int = 400
        const val heroEntranceDelayMs: Int = 500
        const val entranceDurationMs: Int = 350
        const val entranceStaggerMs: Int = 150
        val entranceTravel: Dp = 40.dp
        const val entrancePrefetchCount: Int = 12
        const val sidebarHandoffDelayMs: Int = 450
    }

    object Collapsible {
        val collapsedHeight: Dp = 200.dp
        val expandedWidth: Dp = 420.dp
        val expandedMaxHeight: Dp = 520.dp
    }

    object SourceSidebar {
        val width: Dp = 280.dp
        val windowInset: Dp = Spacing.xs
        val trailingContentGap: Dp = Spacing.lg
        val contentPaddingH: Dp = Spacing.lg
        val listPaddingH: Dp = Spacing.md
        val contentPaddingV: Dp = Spacing.xl
        val headerContentGap: Dp = Spacing.lg
        val rowHeight: Dp = Interactive.rowHeight
        val rowSpacing: Dp = 0.dp
        val rowPaddingH: Dp = Spacing.xs
        val rowCornerRadius: Dp = Radius.concentric(Radius.panel, listPaddingH)
        val selectionIndicator: Color = Color.White.copy(alpha = 0.34f)
        val swipeActionWidth: Dp = 56.dp
        val swipeActivationDistance: Dp = Spacing.xs
        val reorderPressSlop: Dp = Spacing.xs
        const val reorderLongPressDurationMs: Int = 350
        const val reorderActivationScale: Float = 1.045f
        const val reorderActivationCueDurationMs: Int = 160
        const val reorderHoverRestoreDelayMs: Int = 420
        val rowInsertionOffset: Dp = Spacing.sm
        const val reorderSwitchThreshold: Float = 0.5f
        const val reorderReturnThreshold: Float = 0.65f
        const val reorderLiftScale: Float = 1.02f
    }

    object Menu {
        val glassPadding: Dp = Spacing.xs
        val rowVisualInset: Dp = Spacing.xxs / 2
        val rowVisualHeight: Dp = Interactive.menuRowVisualHeight
        val rowVerticalInset: Dp = (Interactive.rowHeight - rowVisualHeight) / 2
        const val minimumGridColumns: Int = 3
        const val maximumGridColumns: Int = 6
        val minimumWidth: Dp = Interactive.large * minimumGridColumns + glassPadding * 2
        val maximumWidth: Dp = Interactive.large * maximumGridColumns + glassPadding * 2
        val minimumHeight: Dp = Interactive.rowHeight + glassPadding * 2
        val cornerRadius: Dp = Interactive.rowHeight / 2 + glassPadding
        val edgeInset: Dp = Spacing.sm
        val sourceGap: Dp = Spacing.sm
        val submenuOverlap: Dp = Spacing.xs
        val layerDepth: Dp = Spacing.xs
        val selectedNumberFill: Color = Color.White.copy(alpha = 0.20f)
        val maximumContentHeight: Dp = Layout.expandedMediaInformationMaximumHeight
        val videoFormatContentWidth: Dp = Layout.videoFormatEditorWidth - glassPadding * 2
        val environmentContentWidth: Dp = Layout.environmentMenuWidth - glassPadding * 2
    }

    object ControlBar {
        val contentWidth: Dp = Layout.playerControlsContentWidth
        val buttonSpacing: Dp = Spacing.xl
        val paddingH: Dp = Spacing.xxl
        val paddingV: Dp = Spacing.sm
        val outerWidth: Dp = contentWidth + paddingH * 2
        val primaryFill: Color = Color.White.copy(alpha = 0.72f)
        val primarySymbol: Color = Color.Black.copy(alpha = 0.78f)
    }

    object ProgressBar {
        val inactiveTrackHeight: Dp = ((Interactive.mini.value - 4f) * 0.5f * 0.75f).dp
        val trackHeight: Dp = ((Interactive.mini.value - 4f) * 0.5f * 1.25f).dp
        val thumbDiameter: Dp = trackHeight
        val inactiveScale: Float = inactiveTrackHeight.value / trackHeight.value
        val thumbGrabWidth: Dp = Interactive.large
        val tapDragThreshold: Dp = 6.dp
        val watchedEdgeHeight: Dp = 3.dp
        val hitHeight: Dp = Interactive.regular
        val previewWidth: Dp = ControlBar.contentWidth
        val timeBubbleOffset: Dp = Spacing.xl
        val timeBubblePaddingH: Dp = Spacing.xs
        val timeBubblePaddingV: Dp = Spacing.xxs
        val timeBubbleRadius: Dp = Radius.small
        val thumbStroke: Color = Color.Black.copy(alpha = 0.18f)
        val thumbStrokeWidth: Dp = Stroke.regular
        val playedColor: Color = Color.White.copy(alpha = 0.72f)
        val playedHoverColor: Color = Color.White.copy(alpha = 0.95f)
    }

    object PrecisionTimeline {
        val expandedWidth: Dp = 1152.dp
        val expansionGap: Dp = Spacing.lg
        val dismissMargin: Dp = Spacing.xxxl
        val headerHeight: Dp = 64.dp
        val rulerHeight: Dp = 44.dp
        val filmStripHeight: Dp = 72.dp
        val sprocketWidth: Dp = Spacing.xs
        val sprocketHeight: Dp = Spacing.xxs
        val sprocketSpacing: Dp = Spacing.sm
        val filmImageInset: Dp = Spacing.sm
        val zoomRailHeight: Dp = 22.5.dp
        val zoomRailThumbSize: Dp = 19.5.dp
        val zoomButtonSize: Dp = Interactive.compact
        val frameButtonSize: Dp = Interactive.regular
        val frameButtonHitSize: Dp = Interactive.large
        val frameButtonCenterGap: Dp = Spacing.xxl
        val playheadWidth: Dp = 2.dp
        val majorTickHeight: Dp = Spacing.lg
        val minorTickHeight: Dp = Spacing.xs
        val thumbnailSeparatorWidth: Dp = Stroke.subtle
        val thumbnailMinWidth: Dp = Interactive.large
        val thumbnailSecondsScale: Dp = Spacing.sm
        val majorTickTargetSpacing: Dp = 96.dp
        val minorTickTargetSpacing: Dp = 18.dp
        const val minPixelsPerSecond: Float = 0.04f
        const val maxPixelsPerSecond: Float = 288f
        const val initialPixelsPerSecond: Float = 2.4f
        const val zoomStepRatio: Float = 1.28f
        const val previewDurationSeconds: Double = 8894.0
        const val previewFrameRate: Double = 24.0
        const val collapsedScale: Float = 0.72f
        val timecodeColor: Color = Color.White.copy(alpha = 0.92f)
        val secondaryTextColor: Color = Color.White.copy(alpha = 0.46f)
        val minorTickColor: Color = Color.White.copy(alpha = 0.22f)
        val majorTickColor: Color = Color.White.copy(alpha = 0.46f)
        val playheadColor: Color = Color.White.copy(alpha = 0.95f)
        val playheadShadow: Color = Color.Black.copy(alpha = 0.5f)
        val filmStripHighlight: Color = Color.White.copy(alpha = 0.092f)
        val filmStripBase: Color = Color.Black.copy(alpha = 0.38f)
        val filmStripBand: Color = Color.Black.copy(alpha = 0.472f)
        val sprocketFill: Color = Color.Black.copy(alpha = 0.648f)
        val filmStripSeparator: Color = Color.Black.copy(alpha = 0.348f)
        val zoomRailFill: Color = Color.White.copy(alpha = 0.12f)
        val zoomRailActiveFill: Color = Theme.accent.copy(alpha = 0.72f)
        val thumbnailPalette: List<Color> = listOf(
            Color(0.104f, 0.244f, 0.324f),
            Color(0.228f, 0.176f, 0.324f),
            Color(0.316f, 0.208f, 0.128f),
            Color(0.148f, 0.288f, 0.204f),
            Color(0.340f, 0.274f, 0.128f),
            Color(0.192f, 0.158f, 0.348f)
        )
    }
}
