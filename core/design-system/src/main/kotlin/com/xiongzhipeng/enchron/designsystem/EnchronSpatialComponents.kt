package com.xiongzhipeng.enchron.designsystem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset as layoutOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.LocalContentColor
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.MenuItemDefaults
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.foundation.layout.offset
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt

@Composable
fun FlowGridLayout(
    modifier: Modifier = Modifier,
    minItemWidth: Dp = DesignTokens.Card.gridMin,
    spacing: Dp = DesignTokens.Card.gridSpacing,
    content: @Composable () -> Unit
) {
    Layout(
        content = content,
        modifier = modifier
    ) { measurables, constraints ->
        val spacingPx = spacing.roundToPx()
        val cardWidthPx = minItemWidth.roundToPx().coerceAtLeast(1)
        val availWidth = constraints.maxWidth.coerceAtLeast(cardWidthPx)
        val columns = max(1, floor((availWidth + spacingPx).toDouble() / (cardWidthPx + spacingPx).toDouble()).toInt())
        val itemWidth = minOf(cardWidthPx, availWidth)
        val justifiedGapPx = if (columns > 1) {
            max(spacingPx, (availWidth - columns * itemWidth) / (columns - 1))
        } else {
            spacingPx
        }
        val itemConstraints = constraints.copy(
            minWidth = itemWidth,
            maxWidth = itemWidth,
            minHeight = 0
        )
        val placeables = measurables.map { it.measure(itemConstraints) }
        val rowHeights = mutableListOf<Int>()
        var idx = 0
        while (idx < placeables.size) {
            var rowMax = 0
            for (c in 0 until columns) {
                if (idx + c < placeables.size) {
                    rowMax = max(rowMax, placeables[idx + c].height)
                }
            }
            rowHeights.add(rowMax)
            idx += columns
        }
        val totalHeight = if (rowHeights.isEmpty()) {
            0
        } else {
            rowHeights.sum() + spacingPx * (rowHeights.size - 1)
        }
        layout(availWidth, totalHeight) {
            var y = 0
            var itemIdx = 0
            for (r in rowHeights.indices) {
                var x = 0
                for (c in 0 until columns) {
                    if (itemIdx < placeables.size) {
                        placeables[itemIdx].placeRelative(x, y)
                        x += itemWidth + justifiedGapPx
                        itemIdx++
                    }
                }
                y += rowHeights[r] + spacingPx
            }
        }
    }
}

object MaterialCircularIndeterminateAdvance {
    fun segmentDegrees(animationFraction: Float): Pair<Float, Float> {
        val fraction = animationFraction.coerceIn(0f, 1f).toDouble()
        val playtime = floor(fraction * DesignTokens.LoadingSpinner.cycleDurationMs.toDouble())
        var startDegrees = DesignTokens.LoadingSpinner.constantRotationDegrees.toDouble() * fraction +
            DesignTokens.LoadingSpinner.tailDegreesOffset.toDouble()
        var endDegrees = DesignTokens.LoadingSpinner.constantRotationDegrees.toDouble() * fraction
        val duration = DesignTokens.LoadingSpinner.expandCollapseDurationMs.toDouble()
        val extra = DesignTokens.LoadingSpinner.extraDegreesPerCycle.toDouble()
        for (i in 0 until DesignTokens.LoadingSpinner.cyclesPerLoop) {
            val expandT = ((playtime - DesignTokens.LoadingSpinner.expandDelaysMs[i]) / duration).coerceIn(0.0, 1.0)
            val collapseT = ((playtime - DesignTokens.LoadingSpinner.collapseDelaysMs[i]) / duration).coerceIn(0.0, 1.0)
            endDegrees += fastOutSlowIn(expandT) * extra
            startDegrees += fastOutSlowIn(collapseT) * extra
        }
        return startDegrees.toFloat() to endDegrees.toFloat()
    }

    private fun fastOutSlowIn(t: Double): Double {
        if (t <= 0.0) return 0.0
        if (t >= 1.0) return 1.0
        var s = t
        for (i in 0 until 5) {
            val u = 1.0 - s
            val x = 3.0 * u * u * s * 0.4 + 3.0 * u * s * s * 0.2 + s * s * s - t
            val dx = 3.0 * u * u * 0.4 - 1.2 * u * s + 2.4 * s * s
            if (abs(x) < 1e-5 || abs(dx) < 1e-5) break
            s -= x / dx
        }
        s = s.coerceIn(0.0, 1.0)
        return 3.0 * (1.0 - s) * s * s + s * s * s
    }
}

fun formatSourceReadRate(bytesPerSecond: Long): String {
    val clamped = bytesPerSecond.coerceAtLeast(0L)
    val value = clamped.toDouble()
    return when {
        value < 1_000.0 -> "$clamped B/s"
        value < 1_000_000.0 -> String.format(java.util.Locale.US, "%.1f KB/s", value / 1_000.0)
        value < 1_000_000_000.0 -> String.format(java.util.Locale.US, "%.1f MB/s", value / 1_000_000.0)
        else -> String.format(java.util.Locale.US, "%.1f GB/s", value / 1_000_000_000.0)
    }
}

@Composable
fun EnchronLoadingRing(
    modifier: Modifier = Modifier,
    size: Dp = DesignTokens.LoadingSpinner.defaultSize,
    color: Color = DesignTokens.Theme.accent,
    showBorder: Boolean = true,
    showReconnectNotice: Boolean = false,
    sourceReadBytesPerSecond: Long? = null,
    statusText: String? = null
) {
    val transition = rememberInfiniteTransition(label = "EnchronLoadingRing")
    val animationFraction by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = DesignTokens.LoadingSpinner.cycleDurationMs,
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "EnchronLoadingRingCycle"
    )
    val textScale = (size.value / DesignTokens.LoadingSpinner.defaultSize.value).coerceAtLeast(0.5f)
    val labelFontSize = DesignTokens.LoadingSpinner.baseLabelFontSize * textScale
    val labelStyle = PicoTheme.typography.labelMedium.copy(fontSize = labelFontSize)
    val monospacedLabelStyle = labelStyle.copy(fontFamily = FontFamily.Monospace)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs * textScale)
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(DesignTokens.Surface.hudBackdrop)
                .let { base ->
                    if (showBorder) {
                        base.border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, CircleShape)
                    } else {
                        base
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val (startDeg, endDeg) = MaterialCircularIndeterminateAdvance.segmentDegrees(animationFraction)
                val sweepDeg = (endDeg - startDeg).coerceAtLeast(1f)
                val diameterPx = minOf(this.size.width, this.size.height)
                val strokePx = diameterPx * DesignTokens.LoadingSpinner.strokeWidthFraction
                val insetPx = diameterPx * DesignTokens.LoadingSpinner.insetFraction
                val innerSpan = (diameterPx - insetPx * 2f).coerceAtLeast(1f)
                val radius = innerSpan * DesignTokens.LoadingSpinner.arcRadiusFraction
                val topLeft = Offset(center.x - radius, center.y - radius)
                val arcSize = Size(radius * 2f, radius * 2f)
                drawArc(
                    color = color.copy(alpha = DesignTokens.LoadingSpinner.glowOpacity),
                    startAngle = startDeg,
                    sweepAngle = sweepDeg,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(
                        width = strokePx * DesignTokens.LoadingSpinner.glowStrokeMultiplier,
                        cap = StrokeCap.Round
                    )
                )
                drawArc(
                    color = DesignTokens.LoadingSpinner.foregroundColor.copy(
                        alpha = DesignTokens.LoadingSpinner.foregroundOpacity
                    ),
                    startAngle = startDeg,
                    sweepAngle = sweepDeg,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }
        if (showReconnectNotice) {
            Text(
                text = stringResource(R.string.str_reconnecting_27b803),
                style = labelStyle,
                color = EnchronVibrant.secondaryText,
                modifier = Modifier.semantics { testTag = "LoadingSpinner-reconnect-notice" }
            )
        }
        if (sourceReadBytesPerSecond != null) {
            Text(
                text = formatSourceReadRate(sourceReadBytesPerSecond),
                style = monospacedLabelStyle,
                color = EnchronVibrant.secondaryText,
                modifier = Modifier.semantics { testTag = "LoadingSpinner-read-rate" }
            )
        }
        if (!statusText.isNullOrBlank()) {
            Text(
                text = statusText,
                style = monospacedLabelStyle,
                color = EnchronVibrant.secondaryText,
                modifier = Modifier.semantics { testTag = "LoadingSpinner-status" }
            )
        }
    }
}

enum class EnchronCardVariant(
    val cardWidth: Dp,
    val thumbnailHeight: Dp
) {
    VIDEO(DesignTokens.Card.gridMin, DesignTokens.Card.thumbnailHeight),
    POSTER(DesignTokens.Card.posterWidth, DesignTokens.Card.posterHeight),
    EPISODE(DesignTokens.Card.stillWidth, DesignTokens.Card.stillHeight)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EnchronMediaCard(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    badgeAlwaysVisible: Boolean = true,
    hoverMetaLeading: String? = null,
    hoverMetaTrailing: String? = null,
    artworkUrl: String? = null,
    fallbackIcon: EnchronIcon = EnchronIcons.MediaPlaceholder,
    watchedFraction: Float = 0f,
    selected: Boolean = false,
    multiSelectMode: Boolean = false,
    cardWidth: Dp = DesignTokens.Card.gridMin,
    cardHeight: Dp = DesignTokens.Card.thumbnailHeight,
    tag: String? = null,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    artwork: (@Composable BoxScope.() -> Unit)? = null
) {
    val borderWidth = if (selected) DesignTokens.Stroke.selectedRing else DesignTokens.Stroke.subtle
    val borderColor = if (selected) DesignTokens.Surface.focusBorder else DesignTokens.Surface.border
    val clickInteraction = remember { MutableInteractionSource() }
    val hoverGroup = rememberEnchronGazeHoverGroup()
    Column(
        modifier = modifier
            .width(cardWidth)
            .combinedClickable(
                interactionSource = clickInteraction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base }
    ) {
        Box(
            modifier = Modifier
                .width(cardWidth)
                .height(cardHeight)
                .clip(DesignTokens.ShapeToken.card)
                .background(DesignTokens.Surface.placeholderBottom)
                .border(borderWidth, borderColor, DesignTokens.ShapeToken.card)
                .enchronGazeTriggerWithHighlight(hoverGroup)
        ) {
            if (artwork != null) {
                artwork()
            } else {
                EnchronArtworkImage(
                    url = artworkUrl,
                    contentDescription = title,
                    fallbackIcon = fallbackIcon
                )
            }
            if (!badge.isNullOrBlank() && !multiSelectMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(DesignTokens.Spacing.sm)
                        .let { base ->
                            if (badgeAlwaysVisible) base else base.enchronGazeReveal(hoverGroup)
                        }
                        .clip(CircleShape)
                        .background(DesignTokens.Surface.hudBackdrop)
                        .padding(horizontal = DesignTokens.Spacing.xs, vertical = DesignTokens.Spacing.xxs)
                ) {
                    Text(
                        text = badge,
                        color = DesignTokens.Surface.selectionHeaderText,
                        style = PicoTheme.typography.labelSmall
                    )
                }
            }
            if (multiSelectMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(DesignTokens.Spacing.sm)
                        .size(DesignTokens.Interactive.selectionIndicatorSize)
                        .clip(CircleShape)
                        .background(if (selected) DesignTokens.Theme.accent else DesignTokens.Surface.hudBackdrop)
                        .border(DesignTokens.Stroke.regular, DesignTokens.Theme.accent, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        EnchronIconView(
                            icon = EnchronIcons.Check,
                            contentDescription = null,
                            tint = DesignTokens.Theme.accentOnDark,
                            modifier = Modifier.size(DesignTokens.ButtonIcon.labelArtwork)
                        )
                    }
                }
            }
            if (!hoverMetaLeading.isNullOrBlank() || !hoverMetaTrailing.isNullOrBlank() || watchedFraction > 0.005f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .enchronGazeReveal(hoverGroup)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, DesignTokens.Surface.hudBackdrop)
                            )
                        )
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (!hoverMetaLeading.isNullOrBlank() || !hoverMetaTrailing.isNullOrBlank()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = DesignTokens.Spacing.sm, vertical = DesignTokens.Spacing.xs),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = hoverMetaLeading.orEmpty(),
                                    color = DesignTokens.Surface.selectionHeaderText,
                                    style = PicoTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = hoverMetaTrailing.orEmpty(),
                                    color = DesignTokens.Surface.supportingText,
                                    style = PicoTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (watchedFraction > 0.005f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(DesignTokens.ProgressBar.watchedEdgeHeight)
                                    .background(DesignTokens.Surface.hudBackdrop)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(watchedFraction.coerceIn(0f, 1f))
                                        .fillMaxHeight()
                                        .background(DesignTokens.Theme.accent)
                                )
                            }
                        }
                    }
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DesignTokens.Card.paddingH, vertical = DesignTokens.Card.paddingV),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = title,
                color = EnchronVibrant.headlineText,
                style = PicoTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = EnchronVibrant.secondaryText,
                    style = PicoTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun GridCard(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    watchedFraction: Float = 0f,
    selected: Boolean = false,
    cardWidth: Dp = DesignTokens.Card.gridMin,
    cardHeight: Dp = DesignTokens.Card.thumbnailHeight,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    artwork: @Composable BoxScope.() -> Unit = {}
) {
    EnchronMediaCard(
        title = title,
        subtitle = subtitle,
        badge = badge,
        watchedFraction = watchedFraction,
        selected = selected,
        cardWidth = cardWidth,
        cardHeight = cardHeight,
        tag = tag,
        onClick = onClick,
        modifier = modifier,
        artwork = artwork
    )
}

@Composable
fun <T> LevelContent(
    levelKey: T,
    isReady: Boolean,
    modifier: Modifier = Modifier,
    placeholder: @Composable () -> Unit = {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            EnchronLoadingRing()
        }
    },
    content: @Composable (T) -> Unit
) {
    var showPlaceholder by remember(levelKey) { mutableStateOf(false) }
    LaunchedEffect(levelKey, isReady) {
        if (!isReady) {
            delay(DesignTokens.AnimationToken.levelPlaceholderThresholdMs.toLong())
            showPlaceholder = true
        } else {
            showPlaceholder = false
        }
    }
    AnimatedContent(
        targetState = levelKey,
        modifier = modifier,
        transitionSpec = EnchronTransitions.levelReplace(),
        label = "EnchronLevelContent"
    ) { key ->
        val showLoading = !isReady && showPlaceholder && key == levelKey
        if (showLoading) {
            placeholder()
        } else {
            content(key)
        }
    }
}

@Composable
fun EnchronEmptyState(
    icon: EnchronIcon,
    title: String,
    description: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
            modifier = Modifier.padding(DesignTokens.Spacing.xxl)
        ) {
            EnchronIconView(
                icon = icon,
                contentDescription = null,
                tint = EnchronVibrant.tertiaryText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.emptyStateArtwork)
            )
            Text(
                text = title,
                style = PicoTheme.typography.titleLarge,
                color = EnchronVibrant.primaryText
            )
            Text(
                text = description,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText
            )
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(modifier = Modifier.height(DesignTokens.Spacing.xs))
                Button(
                    onClick = onAction,
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = actionLabel)
                }
            }
        }
    }
}

@Composable
fun EnchronViewModeControl(
    isGridMode: Boolean,
    onModeChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    EnchronSegmentedCapsule(
        items = listOf(true, false),
        selectedIndex = if (isGridMode) 0 else 1,
        onSelect = { idx -> onModeChange(idx == 0) },
        modifier = modifier.width(DesignTokens.Interactive.viewModeSegmentWidth)
    ) { _, grid, _ ->
        EnchronIconView(
            icon = if (grid) EnchronIcons.GridView else EnchronIcons.ListView,
            contentDescription = stringResource(if (grid) R.string.str_grid_view_47da4e else R.string.str_list_view_5d8c3e),
            modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
        )
    }
}

@Composable
fun EnchronSettingGroup(
    title: String? = null,
    footer: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                style = PicoTheme.typography.titleMedium,
                color = EnchronVibrant.secondaryText,
                modifier = Modifier.padding(
                    horizontal = DesignTokens.Spacing.md,
                    vertical = DesignTokens.Spacing.xxs
                )
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DesignTokens.ShapeToken.group),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.hairline)
        ) {
            content()
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.tertiaryText,
                modifier = Modifier.padding(
                    horizontal = DesignTokens.Spacing.md,
                    vertical = DesignTokens.Spacing.xxs
                )
            )
        }
    }
}

@Composable
fun EnchronSettingRow(
    icon: EnchronIcon? = null,
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {}
) {
    val interactive = if (onClick != null) {
        Modifier.enchronGazeHighlight().clickable(onClick = onClick)
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = DesignTokens.Interactive.settingRowHeight)
            .background(EnchronVibrant.elevatedRowSurface)
            .then(interactive)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        if (icon != null) {
            EnchronIconView(
                icon = icon,
                contentDescription = null,
                tint = EnchronVibrant.headlineText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.secondaryText
                )
            }
        }
        trailing()
    }
}

@Composable
fun EnchronSettingSwitchRow(
    icon: EnchronIcon? = null,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    EnchronSettingRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = modifier
    ) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = EnchronButtonStyles.switchColors(),
            modifier = Modifier.semantics { contentDescription = title }
        )
    }
}

@Composable
fun <T> EnchronSettingMenuRow(
    icon: EnchronIcon? = null,
    title: String,
    subtitle: String? = null,
    currentLabel: String,
    options: List<Pair<T, String>>,
    selectedOption: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth()) {
        EnchronSettingRow(
            icon = icon,
            title = title,
            subtitle = subtitle,
            onClick = { expanded = true }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
            ) {
                Text(
                    text = currentLabel,
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText
                )
                EnchronIconView(
                    icon = EnchronIcons.ChevronDown,
                    contentDescription = null,
                    tint = EnchronVibrant.tertiaryText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
            }
        }
        if (expanded) {
            Menu(
                onDismissRequest = { expanded = false },
                positionProvider = rememberMenuPositionProvider(
                    horizontalPlacement = HorizontalPlacement.alignEnd(),
                    verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                )
            ) {
                options.forEach { (option, label) ->
                    MenuItem(
                        title = { Text(text = label) },
                        onClick = {
                            expanded = false
                            onSelect(option)
                        },
                        trailingIcon = if (option == selectedOption) {
                            {
                                EnchronIconView(
                                    icon = EnchronIcons.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                )
                            }
                        } else null
                    )
                }
            }
        }
    }
}

@Composable
fun EnchronSettingSliderRow(
    icon: EnchronIcon? = null,
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    stepSize: Float = 0f,
    labelFormatter: ((Float) -> String)? = null
) {
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    var localFraction by remember(value, valueRange) {
        mutableFloatStateOf(((value - valueRange.start) / span).coerceIn(0f, 1f))
    }
    val displayedValue = remember(localFraction, valueRange, stepSize) {
        val raw = valueRange.start + localFraction * span
        if (stepSize > 0f) {
            val steps = kotlin.math.round((raw - valueRange.start) / stepSize)
            (valueRange.start + steps * stepSize).coerceIn(valueRange.start, valueRange.endInclusive)
        } else {
            raw.coerceIn(valueRange.start, valueRange.endInclusive)
        }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EnchronVibrant.elevatedRowSurface)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            if (icon != null) {
                EnchronIconView(
                    icon = icon,
                    contentDescription = null,
                    tint = EnchronVibrant.headlineText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
                )
            }
            Text(
                text = title,
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = labelFormatter?.invoke(displayedValue) ?: valueLabel,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText
            )
        }
        Slider(
            value = localFraction,
            onValueChange = { f ->
                localFraction = f.coerceIn(0f, 1f)
            },
            valueRange = 0f..1f,
            onValueChangeFinished = {
                val raw = valueRange.start + localFraction * span
                val snapped = if (stepSize > 0f) {
                    val steps = round((raw - valueRange.start) / stepSize)
                    (valueRange.start + steps * stepSize).coerceIn(valueRange.start, valueRange.endInclusive)
                } else {
                    raw.coerceIn(valueRange.start, valueRange.endInclusive)
                }
                localFraction = ((snapped - valueRange.start) / span).coerceIn(0f, 1f)
                onValueChange(snapped)
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
fun EnchronPillButton(
    label: String,
    selected: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = when {
        destructive -> EnchronButtonStyles.destructive()
        selected -> EnchronButtonStyles.accent()
        else -> EnchronButtonStyles.neutral()
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        size = ButtonDefaults.Small,
        colors = colors,
        modifier = modifier.let { base -> if (tag != null) base.semantics { testTag = tag } else base }
    ) {
        Text(text = label, maxLines = 1)
    }
}

@Composable
fun EnchronGlassCircleButton(
    icon: EnchronIcon,
    contentDescription: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    iconRotationDegrees: Float = 0f,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    EnchronCircleIconButton(
        icon = icon,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        size = DesignTokens.Interactive.regular,
        selected = selected,
        enabled = enabled,
        iconRotationDegrees = iconRotationDegrees,
        tag = tag
    )
}

@Composable
fun EnchronFloatingGlassCircleButton(
    icon: EnchronIcon,
    contentDescription: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    iconRotationDegrees: Float = 0f,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tintColor = if (selected) DesignTokens.Theme.accentOnDark else EnchronVibrant.primaryText
    Box(
        modifier = modifier
            .size(DesignTokens.Interactive.regular)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledIconOpacity)
            .let { base ->
                if (selected) {
                    base.clip(CircleShape).background(DesignTokens.Theme.accent)
                } else {
                    base.enchronGlassPanel(shape = CircleShape)
                }
            }
            .let { base ->
                if (enabled) {
                    base.enchronGazeHighlight().clickable(onClick = onClick)
                } else {
                    base
                }
            }
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        contentAlignment = Alignment.Center
    ) {
        EnchronIconView(
            icon = icon,
            contentDescription = contentDescription,
            tint = tintColor,
            modifier = Modifier
                .size(DesignTokens.ButtonIcon.standardArtwork)
                .let { base -> if (iconRotationDegrees != 0f) base.rotate(iconRotationDegrees) else base }
        )
    }
}

@Composable
fun EnchronStatusBanner(
    title: String,
    detail: String,
    isError: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    tag: String? = null,
    modifier: Modifier = Modifier
) {
    val tint = if (isError) EnchronVibrant.destructiveColor else EnchronVibrant.headlineText
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(DesignTokens.ShapeToken.group)
            .background(EnchronVibrant.elevatedRowSurface)
            .border(
                DesignTokens.Stroke.regular,
                if (isError) DesignTokens.SourceConnection.failureColor else DesignTokens.Surface.divider,
                DesignTokens.ShapeToken.group
            )
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        EnchronIconView(
            icon = if (isError) EnchronIcons.ErrorFilled else EnchronIcons.InfoFilled,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = title,
                color = tint,
                style = PicoTheme.typography.titleSmall
            )
            Text(
                text = detail,
                color = EnchronVibrant.secondaryText,
                style = PicoTheme.typography.bodySmall
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Button(
                onClick = onAction,
                size = ButtonDefaults.Small,
                colors = if (isError) EnchronButtonStyles.destructive() else EnchronButtonStyles.neutral()
            ) {
                Text(text = actionLabel)
            }
        }
    }
}

@Composable
fun AnchoredMenuPanel(
    title: String,
    modifier: Modifier = Modifier,
    tag: String? = null,
    onBack: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .widthIn(min = DesignTokens.Menu.minimumWidth, max = DesignTokens.Layout.videoFormatEditorWidth)
            .heightIn(min = DesignTokens.Menu.minimumHeight, max = DesignTokens.Menu.maximumContentHeight)
            .enchronGlassPanel(material = Material.Thick)
            .padding(DesignTokens.Spacing.md)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            if (onBack != null) {
                EnchronGlassCircleButton(
                    icon = EnchronIcons.Back,
                    contentDescription = stringResource(R.string.str_back_76900f),
                    onClick = onBack
                )
            }
            Text(
                text = title,
                color = EnchronVibrant.headlineText,
                style = PicoTheme.typography.titleMedium
            )
        }
        content()
    }
}

@Composable
fun EnchronMenuItem(
    title: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    enabled: Boolean = true
) {
    val iconColor = if (enabled) LocalContentColor.current else DesignTokens.Menu.disabledLabel
    val scopedLeadingIcon: (@Composable () -> Unit)? = leadingIcon?.let { icon ->
        { CompositionLocalProvider(LocalContentColor provides iconColor) { icon() } }
    }
    val scopedTrailingIcon: (@Composable () -> Unit)? = trailingIcon?.let { icon ->
        { CompositionLocalProvider(LocalContentColor provides iconColor) { icon() } }
    }
    MenuItem(
        title = title,
        modifier = modifier
            .focusProperties { canFocus = enabled }
            .enchronDisableGazeHover(disabled = !enabled),
        leadingIcon = scopedLeadingIcon,
        onClick = { if (enabled) onClick() },
        trailingIcon = scopedTrailingIcon,
        contentColors = if (enabled) {
            MenuItemDefaults.menuItemColors()
        } else {
            MenuItemDefaults.menuItemColors(
                containerColor = DesignTokens.Menu.disabledFill,
                titleColor = DesignTokens.Menu.disabledLabel,
                subtitleColor = DesignTokens.Menu.disabledLabel
            )
        }
    )
}

@Composable
fun EnchronMenuRow(
    label: String,
    value: String? = null,
    selected: Boolean = false,
    tag: String? = null,
    onClick: () -> Unit
) {
    val bg = if (selected) EnchronVibrant.neutralControlFill else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(DesignTokens.Menu.rowVisualHeight)
            .clip(DesignTokens.ShapeToken.menuRow)
            .background(bg)
            .enchronGazeHighlight()
            .clickable(onClick = onClick)
            .padding(horizontal = DesignTokens.Spacing.md)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = if (selected) EnchronVibrant.headlineText else EnchronVibrant.primaryText,
            style = PicoTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            if (!value.isNullOrBlank()) {
                Text(
                    text = value,
                    color = EnchronVibrant.secondaryText,
                    style = PicoTheme.typography.bodySmall
                )
            }
            if (selected) {
                EnchronIconView(
                    icon = EnchronIcons.Check,
                    contentDescription = null,
                    tint = EnchronVibrant.headlineText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
            }
        }
    }
}

@Composable
fun EnchronRangeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accentFill: Boolean = false,
    tag: String? = null,
    onValueChangeFinished: ((Float) -> Unit)? = null
) {
    SharedTrackSlider(
        fraction = value.coerceIn(0f, 1f),
        centerOrigin = false,
        detents = emptyList(),
        enabled = enabled,
        accentFill = accentFill,
        tag = tag,
        onFractionChange = onValueChange,
        onFractionCommit = onValueChangeFinished,
        modifier = modifier
    )
}

@Composable
fun EnchronCenterSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null
) {
    SharedTrackSlider(
        fraction = ((value.coerceIn(-1f, 1f) + 1f) * 0.5f),
        centerOrigin = true,
        detents = listOf(0.5f),
        enabled = enabled,
        accentFill = true,
        tag = tag,
        onFractionChange = { f -> onValueChange((f * 2f - 1f).coerceIn(-1f, 1f)) },
        onFractionCommit = null,
        modifier = modifier
    )
}

@Composable
fun EnchronDetentedRangeSlider(
    value: Float,
    detents: List<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null
) {
    SharedTrackSlider(
        fraction = value.coerceIn(0f, 1f),
        centerOrigin = false,
        detents = detents,
        enabled = enabled,
        accentFill = true,
        tag = tag,
        onFractionChange = { raw ->
            val nearest = detents.minByOrNull { abs(it - raw) }
            val snapped = if (nearest != null && abs(nearest - raw) < 0.04f) nearest else raw
            onValueChange(snapped.coerceIn(0f, 1f))
        },
        onFractionCommit = null,
        modifier = modifier
    )
}

@Composable
private fun SharedTrackSlider(
    fraction: Float,
    centerOrigin: Boolean,
    detents: List<Float>,
    enabled: Boolean,
    accentFill: Boolean,
    tag: String?,
    onFractionChange: (Float) -> Unit,
    onFractionCommit: ((Float) -> Unit)?,
    modifier: Modifier = Modifier
) {
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(fraction.coerceIn(0f, 1f)) }
    val clamped = if (isDragging) dragFraction.coerceIn(0f, 1f) else fraction.coerceIn(0f, 1f)
    val latestClamped by rememberUpdatedState(clamped)
    val latestOnChange by rememberUpdatedState(onFractionChange)
    val latestOnCommit by rememberUpdatedState(onFractionCommit)
    val activeColor = if (accentFill) DesignTokens.PrecisionTimeline.zoomRailActiveFill else DesignTokens.ProgressBar.playedColor
    val density = LocalDensity.current
    val dragThresholdPx = with(density) { DesignTokens.ProgressBar.tapDragThreshold.toPx() }
    val knobDiameterPx = with(density) { DesignTokens.ProgressBar.trackHeight.toPx() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.ProgressBar.hitHeight)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val effectiveSlop = max(dragThresholdPx, viewConfiguration.touchSlop * 0.5f)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pointerId = down.id
                    val downPos = down.position
                    var dragActive = false
                    var preSlopDx = 0f
                    var workingFraction = latestClamped

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) {
                                break
                            }
                            val dx = change.positionChange().x
                            if (!dragActive) {
                                preSlopDx += dx
                                if (abs(preSlopDx) >= effectiveSlop) {
                                    dragActive = true
                                    isDragging = true
                                    dragFraction = workingFraction
                                    change.consume()
                                }
                            } else {
                                change.consume()
                                val travel = (size.width.toFloat() - knobDiameterPx).coerceAtLeast(1f)
                                workingFraction = (workingFraction + dx * 0.65f / travel).coerceIn(0f, 1f)
                                dragFraction = workingFraction
                                latestOnChange(workingFraction)
                            }
                        }
                    } finally {
                        if (dragActive) {
                            isDragging = false
                        }
                    }

                    if (dragActive) {
                        val committed = workingFraction.coerceIn(0f, 1f)
                        latestOnCommit?.invoke(committed)
                    } else {
                        val travel = (size.width.toFloat() - knobDiameterPx).coerceAtLeast(1f)
                        val target = ((downPos.x - knobDiameterPx * 0.5f) / travel).coerceIn(0f, 1f)
                        dragFraction = target
                        latestOnChange(target)
                        latestOnCommit?.invoke(target)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.ProgressBar.trackHeight + DesignTokens.Spacing.xs)
        ) {
            val trackH = DesignTokens.ProgressBar.trackHeight.toPx()
            val trackY = (size.height - trackH) / 2f
            val r = trackH / 2f
            val travel = (size.width - trackH).coerceAtLeast(1f)
            val thumbCenterX = (r + clamped * travel).coerceIn(r, size.width - r)
            drawRoundRect(
                color = DesignTokens.ProgressBar.unplayedColor,
                topLeft = Offset(0f, trackY),
                size = Size(size.width, trackH),
                cornerRadius = CornerRadius(r, r)
            )
            if (centerOrigin) {
                val mid = size.width * 0.5f
                val startX = kotlin.math.min(mid, thumbCenterX)
                val fillW = abs(thumbCenterX - mid)
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(startX, trackY),
                    size = Size(fillW, trackH),
                    cornerRadius = CornerRadius(r, r)
                )
            } else {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(0f, trackY),
                    size = Size(thumbCenterX + r, trackH),
                    cornerRadius = CornerRadius(r, r)
                )
            }
            val dotRadius = DesignTokens.Stroke.bold.toPx()
            val dotY = trackY + trackH + DesignTokens.Spacing.xxs.toPx()
            for (d in detents) {
                drawCircle(
                    color = DesignTokens.PrecisionTimeline.majorTickColor,
                    radius = dotRadius,
                    center = Offset(r + d.coerceIn(0f, 1f) * travel, dotY)
                )
            }
            drawCircle(
                color = Color.White,
                radius = r,
                center = Offset(thumbCenterX, trackY + r)
            )
            drawCircle(
                color = DesignTokens.ProgressBar.thumbStroke,
                radius = r,
                center = Offset(thumbCenterX, trackY + r),
                style = Stroke(width = DesignTokens.ProgressBar.thumbStrokeWidth.toPx())
            )
        }
    }
}

@Composable
fun EnchronPrecisionTimeline(
    positionUs: Long,
    durationUs: Long,
    fps: Float,
    isPlaying: Boolean,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onStepFrames: (Int) -> Unit,
    onSeekTo: (Long) -> Unit,
    embedInOuterShell: Boolean = false,
    modifier: Modifier = Modifier,
    primaryIcon: EnchronIcon = if (isPlaying) EnchronIcons.PauseFilled else EnchronIcons.PlayFilled,
    primaryContentDescription: String = stringResource(if (isPlaying) R.string.pico_pause else R.string.pico_play),
    primaryEnabled: Boolean = true,
    canStepForward: Boolean = true
) {
    val safeFps = fps.takeIf { it > 1f } ?: 24f
    val totalSec = (durationUs / 1_000_000.0).coerceAtLeast(1.0)
    val liveSec = (positionUs / 1_000_000.0).coerceIn(0.0, totalSec)
    var isDraggingTimeline by remember { mutableStateOf(false) }
    var dragSec by remember { mutableStateOf(liveSec) }
    var pendingSeekSec by remember { mutableStateOf<Double?>(null) }

    LaunchedEffect(liveSec, pendingSeekSec) {
        val pending = pendingSeekSec ?: return@LaunchedEffect
        if (abs(liveSec - pending) <= 0.25) {
            pendingSeekSec = null
        }
    }

    LaunchedEffect(pendingSeekSec) {
        if (pendingSeekSec != null) {
            delay(1500L)
            pendingSeekSec = null
        }
    }

    val currentSec = when {
        isDraggingTimeline -> dragSec
        pendingSeekSec != null -> pendingSeekSec!!
        else -> liveSec
    }.coerceIn(0.0, totalSec)

    val availableTimelineWidthDp = DesignTokens.Layout.expandedPlayerControlsContentWidth.value
    val minDpPerSec = max(
        DesignTokens.PrecisionTimeline.minPixelsPerSecond,
        (availableTimelineWidthDp / totalSec).toFloat()
    )
    val maxDpPerSec = max(minDpPerSec, DesignTokens.PrecisionTimeline.maxPixelsPerSecond)
    var dpPerSecond by remember(totalSec) {
        mutableFloatStateOf(
            DesignTokens.PrecisionTimeline.initialPixelsPerSecond.coerceIn(minDpPerSec, maxDpPerSec)
        )
    }
    val clampedDpPerSec = dpPerSecond.coerceIn(minDpPerSec, maxDpPerSec)
    val minLog = ln(minDpPerSec.toDouble())
    val maxLog = ln(maxDpPerSec.toDouble())
    val zoomNormalized = if (maxLog > minLog) {
        ((ln(clampedDpPerSec.toDouble()) - minLog) / (maxLog - minLog)).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }

    val density = LocalDensity.current
    val pixelsPerSecond = clampedDpPerSec * density.density
    val latestTotalSec by rememberUpdatedState(totalSec)
    val latestCurrentSec by rememberUpdatedState(currentSec)
    val latestPixelsPerSecond by rememberUpdatedState(pixelsPerSecond)
    val latestOnSeekTo by rememberUpdatedState(onSeekTo)

    val frameRateInt = safeFps.toInt().coerceAtLeast(1)
    val totalFrames = (currentSec * frameRateInt).toLong()
    val framePart = (totalFrames % frameRateInt).toInt()
    val secPart = (currentSec.toLong() % 60L).toInt()
    val minPart = ((currentSec.toLong() / 60L) % 60L).toInt()
    val hourPart = (currentSec.toLong() / 3600L).toInt()
    val timecode = "%02d:%02d:%02d:%02d".format(hourPart, minPart, secPart, framePart)

    val frameInterval = 1.0 / safeFps.toDouble()
    val niceIntervals = remember(frameInterval) {
        listOf(
            frameInterval,
            frameInterval * 2.0,
            frameInterval * 4.0,
            0.25,
            0.5,
            1.0,
            2.0,
            5.0,
            10.0,
            15.0,
            30.0,
            60.0,
            120.0,
            300.0,
            600.0,
            1_200.0,
            1_800.0,
            3_600.0
        )
    }
    val secondsPerDp = 1.0 / clampedDpPerSec.coerceAtLeast(0.001f).toDouble()
    val minorTargetSec = secondsPerDp * DesignTokens.PrecisionTimeline.minorTickTargetSpacing.value.toDouble()
    val majorTargetSec = secondsPerDp * DesignTokens.PrecisionTimeline.majorTickTargetSpacing.value.toDouble()
    val minorStepSec = niceIntervals.firstOrNull { it >= minorTargetSec } ?: max(minorTargetSec, frameInterval)
    val majorStepSec = niceIntervals.firstOrNull { it >= max(majorTargetSec, minorStepSec * 2.0) }
        ?: max(majorTargetSec, minorStepSec * 2.0)

    Column(
        modifier = modifier
            .widthIn(max = DesignTokens.Layout.expandedPlayerControlsContentWidth)
            .fillMaxWidth()
            .let { base ->
                if (embedInOuterShell) base else base.enchronGlassPanel().padding(DesignTokens.Spacing.md)
            }
            .semantics { testTag = "PrecisionTimelineBar" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.ControlBar.buttonSpacing)
        ) {
            EnchronGlassCircleButton(
                icon = EnchronIcons.Back,
                contentDescription = stringResource(R.string.str_close_timeline_6f23a7),
                onClick = onClose
            )
            Spacer(modifier = Modifier.width(DesignTokens.Spacing.xl))
            EnchronGlassCircleButton(
                icon = EnchronIcons.FrameBackward,
                contentDescription = stringResource(R.string.str_back_76900f),
                tag = "StepBackFrameButton",
                onClick = { onStepFrames(-1) }
            )
            EnchronGlassCircleButton(
                icon = primaryIcon,
                contentDescription = primaryContentDescription,
                enabled = primaryEnabled,
                tag = "PlaybackPlayPauseButton",
                onClick = onTogglePlayPause
            )
            EnchronGlassCircleButton(
                icon = EnchronIcons.FrameForward,
                contentDescription = stringResource(R.string.str_forward_f1c65e),
                enabled = canStepForward,
                tag = "StepForwardFrameButton",
                onClick = { onStepFrames(1) }
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
            ) {
                EnchronIconView(
                    icon = EnchronIcons.ZoomOut,
                    contentDescription = null,
                    tint = EnchronVibrant.secondaryText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
                EnchronRangeSlider(
                    value = zoomNormalized,
                    accentFill = true,
                    onValueChange = { normalized ->
                        val nextLog = minLog + normalized.coerceIn(0f, 1f) * (maxLog - minLog)
                        dpPerSecond = kotlin.math.exp(nextLog).toFloat().coerceIn(minDpPerSec, maxDpPerSec)
                    },
                    modifier = Modifier.weight(1f)
                )
                EnchronIconView(
                    icon = EnchronIcons.ZoomIn,
                    contentDescription = null,
                    tint = EnchronVibrant.secondaryText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.PrecisionTimeline.rulerHeight + DesignTokens.PrecisionTimeline.filmStripHeight)
                .clip(DesignTokens.ShapeToken.element)
                .background(DesignTokens.PrecisionTimeline.filmStripBase)
                .border(
                    DesignTokens.Stroke.subtle,
                    DesignTokens.Surface.detailLightDivider,
                    DesignTokens.ShapeToken.element
                )
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragSec = latestCurrentSec
                                pendingSeekSec = null
                                isDraggingTimeline = true
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val pps = latestPixelsPerSecond.coerceAtLeast(0.04f)
                                dragSec = (dragSec - dragAmount / pps).coerceIn(0.0, latestTotalSec)
                            },
                            onDragEnd = {
                                val committed = dragSec.coerceIn(0.0, latestTotalSec)
                                pendingSeekSec = committed
                                isDraggingTimeline = false
                                latestOnSeekTo((committed * 1_000_000.0).toLong())
                            },
                            onDragCancel = {
                                isDraggingTimeline = false
                            }
                        )
                    }
            ) {
                val rulerH = DesignTokens.PrecisionTimeline.rulerHeight.toPx()
                val stripH = (size.height - rulerH).coerceAtLeast(1f)
                val centerX = size.width * 0.5f
                val leadingX = centerX - (currentSec * pixelsPerSecond).toFloat()
                val contentWidthPx = (totalSec * pixelsPerSecond).toFloat()

                val tickBottomY = rulerH - DesignTokens.Spacing.xs.toPx()
                val majorH = DesignTokens.PrecisionTimeline.majorTickHeight.toPx()
                val minorH = DesignTokens.PrecisionTimeline.minorTickHeight.toPx()
                val tickPadPx = DesignTokens.Spacing.lg.toPx()
                val visStartSec = max(0.0, ((-leadingX - tickPadPx) / pixelsPerSecond).toDouble())
                val visEndSec = kotlin.math.min(totalSec, ((size.width - leadingX + tickPadPx) / pixelsPerSecond).toDouble())

                if (visStartSec <= visEndSec) {
                    val firstMinor = floor(visStartSec / minorStepSec) * minorStepSec
                    var tMinor = firstMinor
                    while (tMinor <= visEndSec + minorStepSec * 0.01) {
                        if (tMinor >= 0.0 && tMinor <= totalSec) {
                            val x = leadingX + (tMinor * pixelsPerSecond).toFloat()
                            drawLine(
                                color = DesignTokens.PrecisionTimeline.minorTickColor,
                                start = Offset(x, tickBottomY - minorH),
                                end = Offset(x, tickBottomY),
                                strokeWidth = DesignTokens.Stroke.subtle.toPx()
                            )
                        }
                        tMinor += minorStepSec
                    }
                    val firstMajor = floor(visStartSec / majorStepSec) * majorStepSec
                    var tMajor = firstMajor
                    while (tMajor <= visEndSec + majorStepSec * 0.01) {
                        if (tMajor >= 0.0 && tMajor <= totalSec) {
                            val x = leadingX + (tMajor * pixelsPerSecond).toFloat()
                            drawLine(
                                color = DesignTokens.PrecisionTimeline.majorTickColor,
                                start = Offset(x, tickBottomY - majorH),
                                end = Offset(x, tickBottomY),
                                strokeWidth = DesignTokens.Stroke.regular.toPx()
                            )
                        }
                        tMajor += majorStepSec
                    }
                }

                val visibleStartPx = max(-leadingX, 0f)
                val visibleEndPx = kotlin.math.min(size.width - leadingX, contentWidthPx)
                if (visibleStartPx < visibleEndPx) {
                    val filmLeftX = leadingX + visibleStartPx
                    val filmVisW = visibleEndPx - visibleStartPx
                    val bandH = kotlin.math.min(DesignTokens.PrecisionTimeline.filmImageInset.toPx(), stripH * 0.5f)
                    drawRect(
                        color = DesignTokens.PrecisionTimeline.filmStripBand,
                        topLeft = Offset(filmLeftX, rulerH),
                        size = Size(filmVisW, bandH)
                    )
                    drawRect(
                        color = DesignTokens.PrecisionTimeline.filmStripBand,
                        topLeft = Offset(filmLeftX, rulerH + stripH - bandH),
                        size = Size(filmVisW, bandH)
                    )

                    val segmentW = max(
                        DesignTokens.PrecisionTimeline.thumbnailMinWidth.toPx(),
                        pixelsPerSecond * DesignTokens.PrecisionTimeline.thumbnailSecondsScale.value
                    )
                    val fullCount = floor(contentWidthPx / segmentW).toInt()
                    val remainder = contentWidthPx - fullCount * segmentW
                    val lastDrawIndex = if (remainder >= segmentW * 0.5f) fullCount else max(fullCount - 1, 0)
                    val startIdx = max(floor(visibleStartPx / segmentW).toInt(), 0)
                    val endIdx = kotlin.math.min(max(ceil(visibleEndPx / segmentW).toInt(), startIdx), lastDrawIndex)
                    val palette = DesignTokens.PrecisionTimeline.thumbnailPalette
                    val insetPx = DesignTokens.PrecisionTimeline.filmImageInset.toPx()
                    val cellH = (stripH - insetPx * 2f).coerceAtLeast(1f)
                    val sepW = DesignTokens.PrecisionTimeline.thumbnailSeparatorWidth.toPx()
                    val strokeReg = DesignTokens.Stroke.regular.toPx()
                    val strokeSub = DesignTokens.Stroke.subtle.toPx()

                    for (idx in startIdx..endIdx) {
                        val leftContentX = idx * segmentW
                        val rightContentX = if (idx == lastDrawIndex) contentWidthPx else (idx + 1) * segmentW
                        val cellLeft = leadingX + leftContentX
                        val cellW = (rightContentX - leftContentX).coerceAtLeast(1f)
                        val color = palette[abs(idx) % palette.size]
                        drawRect(
                            color = color,
                            topLeft = Offset(cellLeft + strokeReg, rulerH + insetPx + strokeSub),
                            size = Size((cellW - strokeReg * 2f).coerceAtLeast(1f), (cellH - strokeSub * 2f).coerceAtLeast(1f))
                        )
                        drawRect(
                            color = DesignTokens.PrecisionTimeline.filmStripHighlight,
                            topLeft = Offset(cellLeft + strokeReg, rulerH + insetPx + strokeReg),
                            size = Size((cellW - strokeReg * 2f).coerceAtLeast(0f), cellH * 0.34f)
                        )
                        drawRect(
                            color = DesignTokens.PrecisionTimeline.filmStripSeparator,
                            topLeft = Offset(cellLeft + cellW - sepW, rulerH + insetPx),
                            size = Size(sepW, cellH)
                        )
                    }

                    val holeW = DesignTokens.PrecisionTimeline.sprocketWidth.toPx()
                    val holeH = DesignTokens.PrecisionTimeline.sprocketHeight.toPx()
                    val sprocketStep = holeW + DesignTokens.PrecisionTimeline.sprocketSpacing.toPx()
                    if (sprocketStep > 0f) {
                        val sStart = max(ceil(visibleStartPx / sprocketStep).toInt(), 0)
                        val sEnd = floor((visibleEndPx - holeW) / sprocketStep).toInt()
                        val topY = rulerH + DesignTokens.Spacing.xxs.toPx()
                        val botY = rulerH + stripH - holeH - DesignTokens.Spacing.xxs.toPx()
                        val holeRadius = CornerRadius(DesignTokens.Spacing.xxs.toPx(), DesignTokens.Spacing.xxs.toPx())
                        for (sIdx in sStart..sEnd) {
                            val sx = leadingX + sIdx * sprocketStep
                            drawRoundRect(
                                color = DesignTokens.PrecisionTimeline.sprocketFill,
                                topLeft = Offset(sx, topY),
                                size = Size(holeW, holeH),
                                cornerRadius = holeRadius
                            )
                            drawRoundRect(
                                color = DesignTokens.PrecisionTimeline.sprocketFill,
                                topLeft = Offset(sx, botY),
                                size = Size(holeW, holeH),
                                cornerRadius = holeRadius
                            )
                        }
                    }
                }

                val playheadW = DesignTokens.PrecisionTimeline.playheadWidth.toPx()
                drawLine(
                    color = DesignTokens.PrecisionTimeline.playheadColor,
                    start = Offset(centerX, 0f),
                    end = Offset(centerX, size.height),
                    strokeWidth = playheadW
                )
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = DesignTokens.Spacing.xs)
                    .clip(DesignTokens.ShapeToken.small)
                    .background(EnchronVibrant.elevatedRowSurface)
                    .border(
                        DesignTokens.Stroke.subtle,
                        DesignTokens.Surface.detailLightDivider,
                        DesignTokens.ShapeToken.small
                    )
                    .padding(horizontal = DesignTokens.Spacing.xs, vertical = DesignTokens.Spacing.xxs)
            ) {
                Text(
                    text = timecode,
                    color = EnchronVibrant.headlineText,
                    style = PicoTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
}

data class EnchronEnvironmentCarouselItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val topColor: Color,
    val bottomColor: Color,
    val supportsAppearanceToggle: Boolean,
    val isDarkAppearance: Boolean,
    val isDefault: Boolean,
    val badge: String? = null
)

@Composable
fun EnchronEnvironmentCarousel(
    items: List<EnchronEnvironmentCarouselItem>,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    onToggleAppearance: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onEnterEnvironment: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val count = items.size
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val dragDistancePx = with(density) { DesignTokens.EnvironmentCarousel.dragDistance.toPx() }.coerceAtLeast(1f)

    val scrollPosition = remember { Animatable(selectedIndex.coerceIn(0, count - 1).toFloat()) }
    var dragTranslationPx by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }

    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)

    fun normalizeIndex(pos: Float): Int {
        val rounded = round(pos).toInt()
        return ((rounded % count) + count) % count
    }

    fun animateToPosition(target: Float) {
        scope.launch {
            scrollPosition.animateTo(
                targetValue = target,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 240f)
            )
            val normalized = normalizeIndex(target)
            scrollPosition.snapTo(normalized.toFloat())
            latestOnSelectIndex(normalized)
        }
    }

    val liveScrollPosition = scrollPosition.value + (-dragTranslationPx / dragDistancePx)
    val maxRenderDistance = if (isDragging || scrollPosition.isRunning) 2.2f else 1.5f

    data class CarouselRenderSlot(
        val key: String,
        val envIndex: Int,
        val visualPosition: Float
    )

    val renderSlots = buildList {
        if (count == 1) {
            add(CarouselRenderSlot("0_0", 0, 0f))
        } else {
            val c = count.toFloat()
            for (index in 0 until count) {
                val basePos = index.toFloat() - liveScrollPosition
                val minCycle = ceil((-maxRenderDistance - basePos) / c).toInt()
                val maxCycle = floor((maxRenderDistance - basePos) / c).toInt()
                for (cycle in minCycle..maxCycle) {
                    add(CarouselRenderSlot("${index}_$cycle", index, basePos + cycle * c))
                }
            }
        }
    }

    val centerCardGapDp = DesignTokens.EnvironmentCarousel.centerCardGap
    val outerCardGapDp = DesignTokens.EnvironmentCarousel.outerCardGap
    val edgeSlideOutDp = DesignTokens.EnvironmentCarousel.edgeSlideOutDistance
    val activeZDp = DesignTokens.EnvironmentCarousel.activeZOffset
    val sideDepthStepDp = DesignTokens.EnvironmentCarousel.sideDepthOffset

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.EnvironmentCarousel.stageHeight)
            .pointerInput(count, dragDistancePx) {
                val velocityTracker = VelocityTracker()
                detectHorizontalDragGestures(
                    onDragStart = {
                        velocityTracker.resetTracking()
                        isDragging = true
                        dragTranslationPx = 0f
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        dragTranslationPx += dragAmount
                    },
                    onDragEnd = {
                        val vx = velocityTracker.calculateVelocity().x
                        val actualDelta = -dragTranslationPx / dragDistancePx
                        val projectedDelta = -(dragTranslationPx + vx * 0.14f) / dragDistancePx
                        val dominant = if (abs(projectedDelta) > abs(actualDelta)) projectedDelta else actualDelta
                        val bounded = dominant.coerceIn(
                            -DesignTokens.EnvironmentCarousel.maximumStepPerGesture,
                            DesignTokens.EnvironmentCarousel.maximumStepPerGesture
                        )
                        var step = round(bounded)
                        if (step == 0f && abs(bounded) > DesignTokens.EnvironmentCarousel.snapThreshold) {
                            step = if (bounded > 0f) 1f else -1f
                        }
                        val currentPos = scrollPosition.value + actualDelta
                        val target = scrollPosition.value + step
                        isDragging = false
                        dragTranslationPx = 0f
                        scope.launch {
                            scrollPosition.snapTo(currentPos)
                            animateToPosition(target)
                        }
                    },
                    onDragCancel = {
                        val target = round(scrollPosition.value)
                        isDragging = false
                        dragTranslationPx = 0f
                        animateToPosition(target)
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        renderSlots.forEach { slot ->
            val item = items[slot.envIndex]
            val pos = slot.visualPosition
            val dist = abs(pos)
            val sign = if (pos < 0f) -1f else 1f
            val edgeProgress = if (dist > DesignTokens.EnvironmentCarousel.edgeExitStart) {
                val raw = ((dist - DesignTokens.EnvironmentCarousel.edgeExitStart) /
                    (DesignTokens.EnvironmentCarousel.edgeExitEnd - DesignTokens.EnvironmentCarousel.edgeExitStart)).coerceIn(0f, 1f)
                raw * raw
            } else 0f

            val baseX = if (dist <= 1f) {
                dist * centerCardGapDp.value
            } else {
                centerCardGapDp.value + (dist - 1f) * outerCardGapDp.value
            }
            val xOffsetDp = (sign * (baseX + edgeProgress * edgeSlideOutDp.value)).dp
            val zDepthDp = (activeZDp.value - dist * (sideDepthStepDp.value * 0.5f)).coerceAtLeast(0f).dp
            val cardScale = (1f - dist.coerceIn(0f, 1f) * (1f - DesignTokens.EnvironmentCarousel.sideCardScale))
            val cardOpacity = when {
                dist <= DesignTokens.EnvironmentCarousel.fullOpacityDistance -> 1f
                dist <= DesignTokens.EnvironmentCarousel.firstSideOpacityDistance -> {
                    val t = ((dist - DesignTokens.EnvironmentCarousel.fullOpacityDistance) /
                        (DesignTokens.EnvironmentCarousel.firstSideOpacityDistance - DesignTokens.EnvironmentCarousel.fullOpacityDistance)).coerceIn(0f, 1f)
                    val eased = t * t * (3f - 2f * t)
                    1f + (DesignTokens.EnvironmentCarousel.sideCardAlpha - 1f) * eased
                }
                dist <= DesignTokens.EnvironmentCarousel.fullFadeDistance -> {
                    val t = ((dist - DesignTokens.EnvironmentCarousel.firstSideOpacityDistance) /
                        (DesignTokens.EnvironmentCarousel.fullFadeDistance - DesignTokens.EnvironmentCarousel.firstSideOpacityDistance)).coerceIn(0f, 1f)
                    val eased = t * t * (3f - 2f * t)
                    DesignTokens.EnvironmentCarousel.sideCardAlpha * (1f - eased)
                }
                else -> 0f
            }
            val detailVis = if (isDragging) {
                0f
            } else {
                ((DesignTokens.EnvironmentCarousel.detailRevealStart - dist) /
                    (DesignTokens.EnvironmentCarousel.detailRevealStart - DesignTokens.EnvironmentCarousel.detailRevealComplete)).coerceIn(0f, 1f)
            }
            val isCentered = dist < 0.12f

            Box(
                modifier = Modifier
                    .zIndex(100f - dist * 10f)
                    .layoutOffset(x = xOffsetDp)
                    .offset(z = zDepthDp)
                    .width(DesignTokens.EnvironmentCard.compactCardWidth)
                    .height(DesignTokens.EnvironmentCard.compactCardHeight)
                    .scale(cardScale)
                    .alpha(cardOpacity)
                    .clip(DesignTokens.ShapeToken.card)
                    .background(Brush.verticalGradient(listOf(item.topColor, item.bottomColor)))
                    .border(
                        if (isCentered) DesignTokens.Stroke.bold else DesignTokens.Stroke.subtle,
                        if (isCentered) DesignTokens.Theme.accent else DesignTokens.Surface.border,
                        DesignTokens.ShapeToken.card
                    )
                    .semantics { testTag = "EnvCard_${item.id}" }
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(bottom = DesignTokens.Spacing.xxl),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
                ) {
                    Box(
                        modifier = Modifier
                            .width(DesignTokens.Card.stillWidth * 0.66f)
                            .height(DesignTokens.Card.thumbnailHeight * 0.72f)
                            .clip(DesignTokens.ShapeToken.badge)
                            .background(
                                Brush.linearGradient(
                                    listOf(
                                        DesignTokens.Theme.accent.copy(alpha = 0.82f),
                                        DesignTokens.Surface.selectionHeaderText.copy(alpha = 0.92f),
                                        item.topColor.copy(alpha = 0.72f)
                                    )
                                )
                            )
                            .border(
                                DesignTokens.Stroke.regular,
                                DesignTokens.Surface.chromeBorder,
                                DesignTokens.ShapeToken.badge
                            )
                    )
                    Box(
                        modifier = Modifier
                            .width(DesignTokens.Card.stillWidth * 0.56f)
                            .height(DesignTokens.Spacing.xl)
                            .clip(DesignTokens.ShapeToken.badge)
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        DesignTokens.Theme.accent.copy(alpha = 0.24f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                }

                if (detailVis > 0.01f && isCentered) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .alpha(detailVis)
                            .padding(DesignTokens.EnvironmentCard.chromePadding),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (item.supportsAppearanceToggle) {
                            EnchronFloatingGlassCircleButton(
                                icon = EnchronIcons.AppearanceMode,
                                contentDescription = stringResource(
                                    if (item.isDarkAppearance) R.string.str_light_mode_4d72e7 else R.string.str_dark_mode_df8c7c
                                ),
                                selected = item.isDarkAppearance,
                                iconRotationDegrees = if (item.isDarkAppearance) 180f else 0f,
                                onClick = { onToggleAppearance(item.id) }
                            )
                        } else {
                            Spacer(modifier = Modifier.size(DesignTokens.Interactive.regular))
                        }

                        EnchronFloatingGlassCircleButton(
                            icon = EnchronIcons.ExpandDiagonal,
                            contentDescription = stringResource(R.string.str_open_environment_6d7cc6),
                            onClick = { onEnterEnvironment(item.id) }
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(DesignTokens.EnvironmentCard.informationHeight)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, DesignTokens.Surface.hudBackdrop)
                            )
                        )
                )

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(
                            horizontal = DesignTokens.Spacing.xl,
                            vertical = DesignTokens.Spacing.lg
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Text(
                        text = item.title,
                        style = PicoTheme.typography.titleLarge,
                        color = DesignTokens.Surface.selectionHeaderText,
                        modifier = Modifier.weight(1f)
                    )
                    if (detailVis > 0.01f && isCentered) {
                        Spacer(modifier = Modifier.width(DesignTokens.Spacing.sm))
                        Button(
                            onClick = { onSetDefault(item.id) },
                            enabled = !item.isDefault,
                            size = ButtonDefaults.Small,
                            colors = if (item.isDefault) EnchronButtonStyles.accent() else EnchronButtonStyles.neutral(),
                            leadingIcon = {
                                EnchronIconView(
                                    icon = if (item.isDefault) EnchronIcons.CheckCircleFilled else EnchronIcons.CircleOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                )
                            },
                            modifier = Modifier.alpha(detailVis)
                        ) {
                            Text(
                                text = stringResource(
                                    if (item.isDefault) R.string.str_default_21b111 else R.string.str_set_as_default_d09b4d
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EnchronEnvironmentMiniControls(
    isDarkAppearance: Boolean,
    isEnvironmentOpen: Boolean,
    onToggleAppearance: () -> Unit,
    onRestore: () -> Unit,
    onToggleEnvironment: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hoverGroup = rememberEnchronGazeHoverGroup()
    Row(
        modifier = modifier
            .width(DesignTokens.EnvironmentHome.compactWidth)
            .height(DesignTokens.EnvironmentHome.compactHeight)
            .enchronGazeCapsuleExpand(hoverGroup)
            .enchronGlassPanel(shape = CircleShape)
            .padding(DesignTokens.EnvironmentHome.controlsPadding),
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.EnvironmentHome.controlsSpacing, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        EnchronCircleIconButton(
            icon = EnchronIcons.AppearanceMode,
            contentDescription = stringResource(
                if (isDarkAppearance) R.string.str_light_mode_4d72e7 else R.string.str_dark_mode_df8c7c
            ),
            size = DesignTokens.EnvironmentHome.buttonSize,
            selected = isDarkAppearance,
            iconRotationDegrees = if (isDarkAppearance) 180f else 0f,
            onClick = onToggleAppearance,
            modifier = Modifier.enchronGazeReveal(hoverGroup)
        )
        EnchronCircleIconButton(
            icon = EnchronIcons.ExpandDiagonal,
            contentDescription = stringResource(R.string.str_restore_environments_49c469),
            size = DesignTokens.EnvironmentHome.buttonSize,
            onClick = onRestore
        )
        EnchronCircleIconButton(
            icon = if (isEnvironmentOpen) EnchronIcons.CollapseDiagonal else EnchronIcons.ExpandDiagonal,
            contentDescription = stringResource(
                if (isEnvironmentOpen) R.string.str_close_environment_4e0a1a else R.string.str_open_environment_6d7cc6
            ),
            size = DesignTokens.EnvironmentHome.buttonSize,
            onClick = onToggleEnvironment,
            modifier = Modifier.enchronGazeReveal(hoverGroup)
        )
    }
}
