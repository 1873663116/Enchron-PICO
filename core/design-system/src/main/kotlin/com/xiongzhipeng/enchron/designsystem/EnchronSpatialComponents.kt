package com.xiongzhipeng.enchron.designsystem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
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
        val minWidthPx = minItemWidth.roundToPx().coerceAtLeast(1)
        val availWidth = constraints.maxWidth.coerceAtLeast(minWidthPx)
        val columns = max(1, floor((availWidth + spacingPx).toDouble() / (minWidthPx + spacingPx).toDouble()).toInt())
        val itemWidth = ((availWidth - spacingPx * (columns - 1)) / columns).coerceAtLeast(1)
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
                        x += itemWidth + spacingPx
                        itemIdx++
                    }
                }
                y += rowHeights[r] + spacingPx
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
    cardHeight: Dp = DesignTokens.Card.stillHeight,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    artwork: @Composable BoxScope.() -> Unit = {}
) {
    val scrimStops = remember { DesignTokens.Surface.textScrimStops(0.55) }
    val borderColor = if (selected) DesignTokens.Surface.focusBorder else DesignTokens.Surface.chromeBorder
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(cardHeight)
            .clip(DesignTokens.ShapeToken.card)
            .background(DesignTokens.Surface.card)
            .border(DesignTokens.Stroke.regular, borderColor, DesignTokens.ShapeToken.card)
            .clickable(onClick = onClick)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base }
    ) {
        artwork()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(DesignTokens.Surface.textScrimCoverageFraction)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(colorStops = scrimStops.toTypedArray()))
        )
        if (!badge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(DesignTokens.Spacing.sm)
                    .clip(DesignTokens.ShapeToken.small)
                    .background(DesignTokens.Surface.hudBackdrop)
                    .padding(horizontal = DesignTokens.Spacing.xs, vertical = DesignTokens.Spacing.xxs)
            ) {
                Text(
                    text = badge,
                    color = DesignTokens.Theme.accent,
                    style = PicoTheme.typography.labelSmall
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = DesignTokens.Card.paddingH, vertical = DesignTokens.Card.paddingV),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = title,
                color = DesignTokens.Surface.selectionHeaderText,
                style = PicoTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = DesignTokens.Surface.supportingText,
                    style = PicoTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (watchedFraction > 0.005f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(DesignTokens.ProgressBar.watchedEdgeHeight)
                        .clip(CircleShape)
                        .background(DesignTokens.Surface.divider)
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
            Text(
                text = "...",
                color = DesignTokens.Surface.supportingText,
                style = PicoTheme.typography.bodyMedium
            )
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
        targetState = levelKey to (isReady || !showPlaceholder),
        modifier = modifier,
        transitionSpec = {
            fadeIn(tween(DesignTokens.AnimationToken.levelEnterDurationMs)) togetherWith
                fadeOut(tween(DesignTokens.AnimationToken.levelExitDurationMs))
        },
        label = "EnchronLevelContent"
    ) { (key, visible) ->
        if (visible) {
            content(key)
        } else {
            placeholder()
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
            .widthIn(min = DesignTokens.Menu.minimumWidth, max = DesignTokens.Menu.maximumWidth)
            .heightIn(min = DesignTokens.Menu.minimumHeight, max = DesignTokens.Menu.maximumContentHeight)
            .clip(DesignTokens.ShapeToken.menu())
            .enchronWindowGlass()
            .border(DesignTokens.Stroke.regular, DesignTokens.Surface.chromeBorder, DesignTokens.ShapeToken.menu())
            .padding(DesignTokens.Menu.glassPadding)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DesignTokens.Spacing.sm, vertical = DesignTokens.Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            if (onBack != null) {
                EnchronPillButton(label = "<", onClick = onBack)
            }
            Text(
                text = title,
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleSmall
            )
        }
        content()
    }
}

@Composable
fun EnchronMenuRow(
    label: String,
    value: String? = null,
    selected: Boolean = false,
    tag: String? = null,
    onClick: () -> Unit
) {
    val bg = if (selected) DesignTokens.Surface.selected else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(DesignTokens.Menu.rowVisualHeight)
            .clip(DesignTokens.ShapeToken.menuRow)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = DesignTokens.Spacing.md)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = if (selected) DesignTokens.Theme.accent else DesignTokens.Surface.accessoryText,
            style = PicoTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                color = DesignTokens.Surface.supportingText,
                style = PicoTheme.typography.bodySmall
            )
        }
    }
}

@Composable
fun EnchronRangeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null
) {
    SharedTrackSlider(
        fraction = value.coerceIn(0f, 1f),
        centerOrigin = false,
        detents = emptyList(),
        enabled = enabled,
        tag = tag,
        onFractionChange = onValueChange,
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
        tag = tag,
        onFractionChange = { f -> onValueChange((f * 2f - 1f).coerceIn(-1f, 1f)) },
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
        tag = tag,
        onFractionChange = { raw ->
            val nearest = detents.minByOrNull { abs(it - raw) }
            val snapped = if (nearest != null && abs(nearest - raw) < 0.035f) nearest else raw
            onValueChange(snapped.coerceIn(0f, 1f))
        },
        modifier = modifier
    )
}

@Composable
private fun SharedTrackSlider(
    fraction: Float,
    centerOrigin: Boolean,
    detents: List<Float>,
    enabled: Boolean,
    tag: String?,
    onFractionChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.ProgressBar.hitHeight)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    onFractionChange((offset.x / w).coerceIn(0f, 1f))
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    onFractionChange((change.position.x / w).coerceIn(0f, 1f))
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.ProgressBar.trackHeight)
        ) {
            val h = size.height
            val r = h / 2f
            drawRoundRect(
                color = DesignTokens.Surface.divider,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = CornerRadius(r, r)
            )
            if (centerOrigin) {
                val mid = size.width * 0.5f
                val target = size.width * clamped
                val startX = kotlin.math.min(mid, target)
                val fillW = abs(target - mid)
                drawRoundRect(
                    color = DesignTokens.ProgressBar.playedColor,
                    topLeft = Offset(startX, 0f),
                    size = Size(fillW, h),
                    cornerRadius = CornerRadius(r, r)
                )
            } else {
                drawRoundRect(
                    color = DesignTokens.ProgressBar.playedColor,
                    topLeft = Offset.Zero,
                    size = Size(size.width * clamped, h),
                    cornerRadius = CornerRadius(r, r)
                )
            }
            val detentRadius = DesignTokens.Interactive.detentEmphasis.toPx()
            for (d in detents) {
                drawCircle(
                    color = DesignTokens.Theme.accent,
                    radius = detentRadius,
                    center = Offset(size.width * d.coerceIn(0f, 1f), h / 2f)
                )
            }
            drawCircle(
                color = DesignTokens.ProgressBar.playedHoverColor,
                radius = r,
                center = Offset(size.width * clamped, h / 2f)
            )
        }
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
    val bg = when {
        destructive -> DesignTokens.Surface.destructiveAction
        selected -> DesignTokens.ControlBar.primaryFill
        else -> DesignTokens.Surface.elevated
    }
    val fg = when {
        selected && !destructive -> DesignTokens.ControlBar.primarySymbol
        else -> DesignTokens.Surface.selectionHeaderText
    }
    Box(
        modifier = modifier
            .height(DesignTokens.Interactive.regular)
            .clip(CircleShape)
            .background(bg)
            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, CircleShape)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = DesignTokens.Spacing.md)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            style = PicoTheme.typography.labelLarge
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
    val accentColor = if (isError) DesignTokens.SourceConnection.failureColor else DesignTokens.Theme.accent
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(DesignTokens.ShapeToken.element)
            .background(DesignTokens.Surface.overlay)
            .border(DesignTokens.Stroke.regular, accentColor, DesignTokens.ShapeToken.element)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm)
            .let { base -> if (tag != null) base.semantics { testTag = tag } else base },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
        ) {
            Text(
                text = title,
                color = accentColor,
                style = PicoTheme.typography.titleSmall
            )
            Text(
                text = detail,
                color = DesignTokens.Surface.supportingText,
                style = PicoTheme.typography.bodySmall
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(modifier = Modifier.width(DesignTokens.Spacing.sm))
            EnchronPillButton(label = actionLabel, onClick = onAction)
        }
    }
}
