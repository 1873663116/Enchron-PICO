package com.xiongzhipeng.enchron.designsystem

import android.graphics.BlendMode
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset as layoutOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

fun resolveLoadingSpinnerStatusLine(lines: List<String>, tickIndex: Int): String? {
    val nonBlank = lines.filter { it.isNotBlank() }
    if (nonBlank.isEmpty()) return null
    val index = ((tickIndex % nonBlank.size) + nonBlank.size) % nonBlank.size
    return nonBlank[index]
}

enum class EnchronSkeletonVariant {
    VIDEO,
    FOLDER,
    POSTER,
    EPISODE
}

fun resolveSkeletonPulseAlpha(fraction: Float, reduceMotion: Boolean): Float {
    if (reduceMotion) return 1f
    val clamped = fraction.coerceIn(0f, 1f)
    return 1f - (1f - DesignTokens.Card.skeletonMinimumOpacity) * clamped
}

@Composable
fun EnchronSkeletonCard(
    variant: EnchronSkeletonVariant,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        }.getOrDefault(false)
    }
    val pulseAlpha = if (reduceMotion) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "EnchronSkeletonCard")
        val fraction by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = DesignTokens.AnimationToken.skeletonCycleMs,
                    easing = FastOutSlowInEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "EnchronSkeletonPulse"
        )
        resolveSkeletonPulseAlpha(fraction, reduceMotion = false)
    }
    val surfaceShape = DesignTokens.ShapeToken.card
    val barShape = DesignTokens.ShapeToken.badge
    Column(
        modifier = modifier
            .alpha(pulseAlpha)
            .clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        when (variant) {
            EnchronSkeletonVariant.POSTER -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(DesignTokens.Card.skeletonPosterAspectRatio)
                        .clip(surfaceShape)
                        .background(DesignTokens.Card.skeletonSurfaceColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(DesignTokens.Card.skeletonTitleWidthFraction)
                        .height(DesignTokens.Card.skeletonTitleHeight)
                        .clip(barShape)
                        .background(DesignTokens.Card.skeletonBarColor)
                )
            }
            EnchronSkeletonVariant.VIDEO -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(DesignTokens.Card.skeletonVideoAspectRatio)
                        .clip(surfaceShape)
                        .background(DesignTokens.Card.skeletonSurfaceColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(DesignTokens.Card.skeletonTitleWidthFraction)
                        .height(DesignTokens.Card.skeletonTitleHeight)
                        .clip(barShape)
                        .background(DesignTokens.Card.skeletonBarColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(DesignTokens.Card.skeletonSubtitleWidthFraction)
                        .height(DesignTokens.Card.skeletonSubtitleHeight)
                        .clip(barShape)
                        .background(DesignTokens.Card.skeletonBarColor)
                )
            }
            EnchronSkeletonVariant.FOLDER -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(DesignTokens.Card.fileCardHeight)
                        .clip(surfaceShape)
                        .background(DesignTokens.Card.skeletonSurfaceColor)
                        .padding(DesignTokens.Card.paddingH),
                    contentAlignment = Alignment.BottomStart
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(DesignTokens.Card.skeletonTitleWidthFraction)
                                .height(DesignTokens.Card.skeletonTitleHeight)
                                .clip(barShape)
                                .background(DesignTokens.Card.skeletonBarColor)
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(DesignTokens.Card.skeletonSubtitleWidthFraction)
                                .height(DesignTokens.Card.skeletonSubtitleHeight)
                                .clip(barShape)
                                .background(DesignTokens.Card.skeletonBarColor)
                        )
                    }
                }
            }
            EnchronSkeletonVariant.EPISODE -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(DesignTokens.Card.skeletonVideoAspectRatio)
                        .clip(surfaceShape)
                        .background(DesignTokens.Card.skeletonSurfaceColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(DesignTokens.Card.skeletonSubtitleWidthFraction)
                        .height(DesignTokens.Card.skeletonSubtitleHeight)
                        .clip(barShape)
                        .background(DesignTokens.Card.skeletonBarColor)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(DesignTokens.Card.skeletonTitleWidthFraction)
                        .height(DesignTokens.Card.skeletonTitleHeight)
                        .clip(barShape)
                        .background(DesignTokens.Card.skeletonBarColor)
                )
            }
        }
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
    statusText: String? = null,
    sourceReadBytesPerSecondProvider: (() -> Long?)? = null,
    sourceReadPendingSecondsProvider: (() -> Double)? = null,
    statusLinesProvider: (() -> List<String>)? = null,
    active: Boolean = true
) {
    val animationFraction = if (active) {
        val transition = rememberInfiniteTransition(label = "EnchronLoadingRing")
        val animated by transition.animateFloat(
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
        animated
    } else {
        0f
    }
    val latestBytesProvider by rememberUpdatedState(sourceReadBytesPerSecondProvider)
    val latestPendingProvider by rememberUpdatedState(sourceReadPendingSecondsProvider)
    val latestStatusProvider by rememberUpdatedState(statusLinesProvider)

    var polledBytesPerSecond by remember { mutableStateOf(if (active) sourceReadBytesPerSecondProvider?.invoke() else null) }
    var polledPendingSeconds by remember { mutableStateOf(if (active) (sourceReadPendingSecondsProvider?.invoke() ?: 0.0) else 0.0) }
    var statusTickIndex by remember { mutableIntStateOf(0) }
    var polledStatusLines by remember { mutableStateOf(if (active) statusLinesProvider?.invoke().orEmpty() else emptyList()) }

    val hasTelemetryProviders = active && (sourceReadBytesPerSecondProvider != null || sourceReadPendingSecondsProvider != null)
    LaunchedEffect(hasTelemetryProviders) {
        if (!hasTelemetryProviders) return@LaunchedEffect
        while (true) {
            polledBytesPerSecond = latestBytesProvider?.invoke()
            polledPendingSeconds = latestPendingProvider?.invoke() ?: 0.0
            delay(DesignTokens.LoadingSpinner.telemetryPollIntervalMs)
        }
    }

    val hasStatusProvider = active && statusLinesProvider != null
    LaunchedEffect(hasStatusProvider) {
        if (!hasStatusProvider) return@LaunchedEffect
        statusTickIndex = 0
        while (true) {
            polledStatusLines = latestStatusProvider?.invoke().orEmpty()
            delay(DesignTokens.LoadingSpinner.statusCycleIntervalMs)
            statusTickIndex += 1
        }
    }

    val effectiveBytesPerSecond = if (sourceReadBytesPerSecondProvider != null) {
        polledBytesPerSecond
    } else {
        sourceReadBytesPerSecond
    }
    val effectiveReconnectNotice = if (sourceReadPendingSecondsProvider != null) {
        polledPendingSeconds >= DesignTokens.LoadingSpinner.reconnectThresholdSeconds
    } else {
        showReconnectNotice
    }
    val effectiveStatusText = if (statusLinesProvider != null) {
        resolveLoadingSpinnerStatusLine(polledStatusLines, statusTickIndex)
    } else {
        statusText
    }

    val glowPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            blendMode = BlendMode.SCREEN
        }
    }
    val glowArcRect = remember { RectF() }
    var cachedBlurRadiusPx by remember { mutableFloatStateOf(-1f) }

    val textScale = (size.value / DesignTokens.LoadingSpinner.defaultSize.value).coerceAtLeast(0.5f)
    val labelFontSize = DesignTokens.LoadingSpinner.baseLabelFontSize * textScale
    val labelLineHeight = DesignTokens.LoadingSpinner.baseLabelLineHeight * textScale
    val labelStyle = PicoTheme.typography.labelMedium.copy(
        fontSize = labelFontSize,
        lineHeight = labelLineHeight
    )
    val monospacedLabelStyle = labelStyle.copy(fontFamily = FontFamily.Monospace)
    Column(
        modifier = modifier.padding(
            horizontal = DesignTokens.Spacing.md,
            vertical = DesignTokens.Spacing.xs
        ),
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
                val blurRadiusPx = (strokePx * DesignTokens.LoadingSpinner.glowBlurRadiusMultiplier).coerceAtLeast(1f)
                if (abs(cachedBlurRadiusPx - blurRadiusPx) > 0.5f) {
                    glowPaint.maskFilter = BlurMaskFilter(blurRadiusPx, BlurMaskFilter.Blur.NORMAL)
                    cachedBlurRadiusPx = blurRadiusPx
                }
                glowPaint.color = color.copy(alpha = DesignTokens.LoadingSpinner.glowOpacity).toArgb()
                glowPaint.strokeWidth = strokePx * DesignTokens.LoadingSpinner.glowStrokeMultiplier
                glowArcRect.set(
                    topLeft.x,
                    topLeft.y,
                    topLeft.x + arcSize.width,
                    topLeft.y + arcSize.height
                )
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawArc(glowArcRect, startDeg, sweepDeg, false, glowPaint)
                }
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
        val hasSubLabels = effectiveReconnectNotice ||
            effectiveBytesPerSecond != null ||
            !effectiveStatusText.isNullOrBlank()
        if (hasSubLabels) {
            val pillShape = RoundedCornerShape(DesignTokens.LoadingSpinner.labelPillCornerRadius * textScale)
            Column(
                modifier = Modifier
                    .clip(pillShape)
                    .background(DesignTokens.Surface.hudBackdrop)
                    .let { base ->
                        if (showBorder) {
                            base.border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, pillShape)
                        } else {
                            base
                        }
                    }
                    .padding(
                        horizontal = DesignTokens.LoadingSpinner.labelPillPaddingH * textScale,
                        vertical = DesignTokens.LoadingSpinner.labelPillPaddingV * textScale
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs * textScale)
            ) {
                if (effectiveReconnectNotice) {
                    Text(
                        text = stringResource(R.string.str_reconnecting_27b803),
                        style = labelStyle,
                        color = DesignTokens.LoadingSpinner.labelForegroundColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.semantics { testTag = "LoadingSpinner-reconnect-notice" }
                    )
                }
                if (effectiveBytesPerSecond != null) {
                    Text(
                        text = formatSourceReadRate(effectiveBytesPerSecond),
                        style = monospacedLabelStyle,
                        color = DesignTokens.LoadingSpinner.labelForegroundColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.semantics { testTag = "LoadingSpinner-read-rate" }
                    )
                }
                if (!effectiveStatusText.isNullOrBlank()) {
                    Text(
                        text = effectiveStatusText,
                        style = monospacedLabelStyle,
                        color = DesignTokens.LoadingSpinner.labelForegroundColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.semantics { testTag = "LoadingSpinner-status" }
                    )
                }
            }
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
    val showSelectedBorder = multiSelectMode && selected
    val borderWidth = if (showSelectedBorder) DesignTokens.Stroke.selectedRing else DesignTokens.Stroke.subtle
    val borderColor = if (showSelectedBorder) DesignTokens.Surface.focusBorder else DesignTokens.Surface.border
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
                        .border(
                            if (selected) DesignTokens.Stroke.bold else DesignTokens.Stroke.regular,
                            if (selected) DesignTokens.Theme.accent else DesignTokens.Surface.accessoryText,
                            CircleShape
                        ),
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

private enum class LevelVisualPhase {
    CONTENT,
    PLACEHOLDER
}

@Composable
fun <K, D> LevelContent(
    levelKey: K,
    data: D,
    isReady: Boolean = true,
    modifier: Modifier = Modifier,
    exitDurationMs: Int = DesignTokens.AnimationToken.levelExitDurationMs,
    enterDurationMs: Int = DesignTokens.AnimationToken.levelEnterDurationMs,
    placeholderThresholdMs: Int = DesignTokens.AnimationToken.levelPlaceholderThresholdMs,
    placeholder: @Composable () -> Unit = {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            EnchronLoadingRing()
        }
    },
    content: @Composable (K, D) -> Unit
) {
    val latestIsReady by rememberUpdatedState(isReady)
    val latestData by rememberUpdatedState(data)
    var displayedKey by remember { mutableStateOf(levelKey) }
    var displayedData by remember { mutableStateOf(data) }
    var displayedPhase by remember { mutableStateOf(LevelVisualPhase.CONTENT) }
    var didInitialMount by remember { mutableStateOf(false) }
    val alpha = remember { Animatable(if (isReady) 1f else 0f) }

    if (displayedKey == levelKey && isReady) {
        displayedData = data
    }

    LaunchedEffect(levelKey) {
        val startedMs = SystemClock.uptimeMillis()
        if (!didInitialMount) {
            didInitialMount = true
            displayedKey = levelKey
            if (latestIsReady) {
                displayedData = latestData
                displayedPhase = LevelVisualPhase.CONTENT
                alpha.snapTo(1f)
                return@LaunchedEffect
            }
            alpha.snapTo(0f)
        } else if (displayedKey != levelKey) {
            if (alpha.value > 0.001f) {
                if (exitDurationMs > 0) {
                    val remainingExitMs = (exitDurationMs * alpha.value).toInt().coerceAtLeast(1)
                    alpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(
                            durationMillis = remainingExitMs,
                            easing = FastOutLinearInEasing
                        )
                    )
                } else {
                    alpha.snapTo(0f)
                }
            }
        }

        var showedPlaceholder = false
        if (!latestIsReady) {
            val elapsedMs = SystemClock.uptimeMillis() - startedMs
            val waitPlaceholderMs = (placeholderThresholdMs - elapsedMs).coerceAtLeast(0L)
            val becameReady = withTimeoutOrNull(waitPlaceholderMs) {
                snapshotFlow { latestIsReady }.first { it }
            } != null
            if (!becameReady && !latestIsReady) {
                showedPlaceholder = true
                displayedKey = levelKey
                displayedPhase = LevelVisualPhase.PLACEHOLDER
                withFrameNanos {}
                withFrameNanos {}
                alpha.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = enterDurationMs,
                        easing = LinearOutSlowInEasing
                    )
                )
                snapshotFlow { latestIsReady }.first { it }
                if (exitDurationMs > 0 && alpha.value > 0.001f) {
                    alpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(
                            durationMillis = exitDurationMs,
                            easing = FastOutLinearInEasing
                        )
                    )
                } else {
                    alpha.snapTo(0f)
                }
            }
        }

        displayedKey = levelKey
        displayedData = latestData
        displayedPhase = LevelVisualPhase.CONTENT
        withFrameNanos {}
        withFrameNanos {}
        val revealDuration = if (showedPlaceholder) {
            DesignTokens.AnimationToken.informationRevealMs
        } else {
            enterDurationMs
        }
        alpha.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = revealDuration,
                easing = LinearOutSlowInEasing
            )
        )
    }

    Box(
        modifier = modifier.graphicsLayer {
            this.alpha = alpha.value
            compositingStrategy = if (alpha.value < 0.999f) {
                CompositingStrategy.ModulateAlpha
            } else {
                CompositingStrategy.Auto
            }
        }
    ) {
        if (displayedPhase == LevelVisualPhase.PLACEHOLDER) {
            placeholder()
        } else {
            key(displayedKey) {
                content(displayedKey, displayedData)
            }
        }
    }
}

@Composable
fun <T> LevelContent(
    levelKey: T,
    isReady: Boolean = true,
    modifier: Modifier = Modifier,
    exitDurationMs: Int = DesignTokens.AnimationToken.levelExitDurationMs,
    enterDurationMs: Int = DesignTokens.AnimationToken.levelEnterDurationMs,
    placeholderThresholdMs: Int = DesignTokens.AnimationToken.levelPlaceholderThresholdMs,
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
    LevelContent(
        levelKey = levelKey,
        data = Unit,
        isReady = isReady,
        modifier = modifier,
        exitDurationMs = exitDurationMs,
        enterDurationMs = enterDurationMs,
        placeholderThresholdMs = placeholderThresholdMs,
        placeholder = placeholder
    ) { key, _ ->
        content(key)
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
        selected -> ButtonDefaults.buttonColors()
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
        enabled = enabled,
        iconRotationDegrees = iconRotationDegrees,
        tag = tag
    )
}

@Composable
fun EnchronFloatingGlassCircleButton(
    icon: EnchronIcon,
    contentDescription: String,
    enabled: Boolean = true,
    iconRotationDegrees: Float = 0f,
    tag: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(DesignTokens.Interactive.regular)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledIconOpacity)
            .enchronGlassPanel(shape = CircleShape)
            .let { base ->
                if (enabled) {
                    base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onClick)
                } else {
                    base
                }
            }
            .semantics {
                role = Role.Button
                if (tag != null) testTag = tag
            },
        contentAlignment = Alignment.Center
    ) {
        EnchronIconView(
            icon = icon,
            contentDescription = contentDescription,
            tint = EnchronVibrant.primaryText,
            modifier = Modifier
                .size(DesignTokens.ButtonIcon.standardArtwork)
                .let { base -> if (iconRotationDegrees != 0f) base.rotate(iconRotationDegrees) else base }
        )
    }
}

@Composable
private fun AppearanceModeGlyph(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val diameter = minOf(size.width, size.height)
        if (diameter <= 0f) return@Canvas
        val center = Offset(size.width / 2f, size.height / 2f)
        val outerStroke = diameter * 0.08f
        val middleStroke = diameter * 0.32f
        val centerDiameter = diameter * 0.36f

        drawCircle(
            color = color,
            radius = (diameter - outerStroke) / 2f,
            center = center,
            style = Stroke(width = outerStroke)
        )
        clipRect(left = center.x) {
            drawCircle(
                color = color,
                radius = (diameter - middleStroke) / 2f,
                center = center,
                style = Stroke(width = middleStroke)
            )
        }
        clipRect(right = center.x) {
            drawCircle(
                color = color,
                radius = centerDiameter / 2f,
                center = center
            )
        }
    }
}

@Composable
fun EnchronAppearanceModeButton(
    isActive: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = DesignTokens.Interactive.regular,
    onMediaSurface: Boolean = false,
    enabled: Boolean = true,
    tag: String? = null
) {
    val rotation by animateFloatAsState(
        targetValue = if (isActive) 180f else 0f,
        animationSpec = EnchronTransitions.selectionFloatSpec,
        label = "AppearanceModeRotation"
    )
    val fillColor = when {
        isActive -> DesignTokens.Surface.selectionHeaderText
        onMediaSurface -> DesignTokens.Surface.environmentCardChromeFill
        else -> EnchronVibrant.neutralControlFill
    }
    val glyphColor = when {
        isActive -> DesignTokens.Surface.playerBackdrop
        onMediaSurface -> DesignTokens.Surface.selectionHeaderText
        else -> EnchronVibrant.primaryText
    }
    Box(
        modifier = modifier
            .size(size)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledIconOpacity)
            .clip(CircleShape)
            .background(fillColor)
            .let { base ->
                if (onMediaSurface && !isActive) {
                    base.border(
                        DesignTokens.Stroke.subtle,
                        DesignTokens.Surface.environmentCardChromeBorder,
                        CircleShape
                    )
                } else {
                    base
                }
            }
            .let { base ->
                if (enabled) {
                    base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onClick)
                } else {
                    base
                }
            }
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
                selected = isActive
                if (tag != null) testTag = tag
            },
        contentAlignment = Alignment.Center
    ) {
        AppearanceModeGlyph(
            color = glyphColor,
            modifier = Modifier
                .size(DesignTokens.ButtonIcon.standardArtwork)
                .rotate(rotation)
        )
    }
}

@Composable
fun EnchronWindowChevronIcon(
    pointsUp: Boolean,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val hw = size.width * 0.42f
        val hh = minOf(size.height * 0.34f, size.width * 0.19f)
        val midX = size.width / 2f
        val midY = size.height / 2f
        val tipY = if (pointsUp) midY - hh else midY + hh
        val tailY = if (pointsUp) midY + hh else midY - hh
        val path = Path().apply {
            moveTo(midX - hw, tailY)
            lineTo(midX, tipY)
            lineTo(midX + hw, tailY)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = DesignTokens.EnvironmentHome.minimizeChevronStrokeWidth.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

@Composable
fun EnchronWindowMinimizeCapsule(
    title: String,
    accessibilityLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null
) {
    val hoverGroup = rememberEnchronGazeHoverGroup()
    val density = LocalDensity.current
    val restingWidthPx = with(density) { DesignTokens.EnvironmentHome.minimizeCapsuleWidth.roundToPx() }
    var fullWidthPx by remember { mutableIntStateOf(restingWidthPx) }
    val restingOffsetDp = with(density) {
        val raw = fullWidthPx / 2f -
            DesignTokens.EnvironmentHome.minimizeExpandedPaddingH.toPx() -
            DesignTokens.EnvironmentHome.minimizeChevronWidth.toPx() / 2f
        raw.coerceAtLeast(0f).toDp()
    }

    Box(
        modifier = modifier
            .height(DesignTokens.EnvironmentHome.minimizeCapsuleHeight)
            .widthIn(min = DesignTokens.EnvironmentHome.minimizeCapsuleWidth)
            .onSizeChanged { fullWidthPx = it.width }
            .enchronGazeFixedCapsuleExpand(
                group = hoverGroup,
                restingWidthPx = restingWidthPx
            )
            .clip(CircleShape)
            .background(EnchronVibrant.neutralControlFill)
            .border(
                DesignTokens.Stroke.subtle,
                DesignTokens.Surface.detailLightDivider,
                CircleShape
            )
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = accessibilityLabel
                if (tag != null) testTag = tag
            },
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .enchronGazeOffsetX(
                    group = hoverGroup,
                    inactiveX = restingOffsetDp,
                    activeX = DesignTokens.Window.zero
                )
                .padding(horizontal = DesignTokens.EnvironmentHome.minimizeExpandedPaddingH),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.EnvironmentHome.minimizeExpandedSpacing),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronWindowChevronIcon(
                pointsUp = false,
                color = EnchronVibrant.primaryText,
                modifier = Modifier
                    .size(
                        width = DesignTokens.EnvironmentHome.minimizeChevronWidth,
                        height = DesignTokens.EnvironmentHome.minimizeChevronHeight
                    )
                    .enchronGazeOffsetY(
                        group = hoverGroup,
                        inactiveY = DesignTokens.Window.zero,
                        activeY = DesignTokens.EnvironmentHome.minimizeChevronHoverOffsetY
                    )
            )
            Text(
                text = title,
                style = PicoTheme.typography.labelLarge,
                color = EnchronVibrant.primaryText,
                maxLines = 1,
                modifier = Modifier.enchronGazeReveal(
                    group = hoverGroup,
                    inactiveAlpha = 0f,
                    activeAlpha = 1f
                )
            )
        }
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
    canStepForward: Boolean = true,
    stepBackEnabled: Boolean = true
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
                enabled = stepBackEnabled,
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

object EnvironmentCarouselMath {
    fun smoothstep(progress: Float): Float {
        val t = progress.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun edgeExitProgress(distance: Float): Float {
        val start = DesignTokens.EnvironmentCarousel.edgeExitStart
        val end = DesignTokens.EnvironmentCarousel.edgeExitEnd
        if (distance <= start) return 0f
        val range = end - start
        if (range <= 0f) return 1f
        val raw = ((distance - start) / range).coerceIn(0f, 1f)
        return raw * raw
    }

    fun xOffsetDp(position: Float, metrics: DesignTokens.EnvironmentCarousel.Metrics): Float {
        val distance = abs(position)
        val sign = if (position < 0f) -1f else 1f
        val baseOffset = if (distance <= 1f) {
            distance * metrics.centerCardGap.value
        } else {
            metrics.centerCardGap.value + (distance - 1f) * metrics.outerCardGap.value
        }
        return sign * (baseOffset + edgeExitProgress(distance) * metrics.edgeSlideOutDistance.value)
    }

    fun zOffsetDp(position: Float, metrics: DesignTokens.EnvironmentCarousel.Metrics): Float {
        val distance = abs(position)
        val baseOffset = metrics.centerDepthOffset.value - distance * metrics.sideDepthOffset.value
        val edgeExitOffset = edgeExitProgress(distance) * metrics.edgeDepthRetreat.value
        return max(metrics.windowFrontClearance.value, baseOffset - edgeExitOffset)
    }

    fun cardOpacity(position: Float): Float {
        val distance = abs(position)
        val fullOpacityDist = DesignTokens.EnvironmentCarousel.fullOpacityDistance
        val firstSideDist = DesignTokens.EnvironmentCarousel.firstSideOpacityDistance
        val fullFadeDist = DesignTokens.EnvironmentCarousel.fullFadeDistance
        val firstSideOpacity = DesignTokens.EnvironmentCarousel.firstSideOpacity
        return when {
            distance <= fullOpacityDist -> 1f
            distance <= firstSideDist -> {
                val range = firstSideDist - fullOpacityDist
                val eased = if (range > 0f) smoothstep((distance - fullOpacityDist) / range) else 1f
                1f + (firstSideOpacity - 1f) * eased
            }
            distance <= fullFadeDist -> {
                val range = fullFadeDist - firstSideDist
                val eased = if (range > 0f) smoothstep((distance - firstSideDist) / range) else 1f
                firstSideOpacity * (1f - eased)
            }
            else -> 0f
        }
    }

    fun detailVisibility(position: Float): Float {
        val distance = abs(position)
        val start = DesignTokens.EnvironmentCarousel.detailRevealStart
        val complete = DesignTokens.EnvironmentCarousel.detailRevealComplete
        if (distance >= start) return 0f
        val range = start - complete
        if (range <= 0f) return 1f
        return smoothstep((start - distance) / range)
    }

    fun atmosphericFade(position: Float): Float {
        val distance = abs(position)
        val start = DesignTokens.EnvironmentCarousel.atmosphericFadeStart
        val end = DesignTokens.EnvironmentCarousel.atmosphericFadeEnd
        if (distance <= start) return 0f
        val range = end - start
        val progress = if (range > 0f) smoothstep((distance - start) / range) else 1f
        val boost = edgeExitProgress(distance) * DesignTokens.EnvironmentCarousel.edgeAtmosphericBoost
        return (progress * DesignTokens.EnvironmentCarousel.atmosphericFadeMaxOpacity + boost).coerceIn(0f, 1f)
    }
}

class EnchronCenteredRevealShape(
    private val revealWidthPx: Float,
    private val revealHeightPx: Float,
    private val cornerRadiusPx: Float,
    private val bottomInsetPx: Float? = null
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        val w = revealWidthPx.coerceIn(0f, size.width)
        val h = revealHeightPx.coerceIn(0f, size.height)
        val left = (size.width - w) / 2f
        val top = if (bottomInsetPx != null) {
            (size.height - bottomInsetPx - h).coerceIn(0f, (size.height - h).coerceAtLeast(0f))
        } else {
            (size.height - h) / 2f
        }
        val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
        return Outline.Rounded(
            RoundRect(
                rect = Rect(left, top, left + w, top + h),
                cornerRadius = CornerRadius(r, r)
            )
        )
    }
}

data class EnchronEnvironmentCarouselItem(
    val id: String,
    val title: String,
    @DrawableRes val lightImageRes: Int,
    @DrawableRes val darkImageRes: Int,
    val supportsAppearanceToggle: Boolean,
    val isDarkAppearance: Boolean,
    val isDefault: Boolean,
    val isPlaceholder: Boolean = false,
    val placeholderLabel: String? = null
)

@Composable
private fun EnvironmentCardActionButton(
    icon: EnchronIcon,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null
) {
    Box(
        modifier = modifier
            .size(DesignTokens.Interactive.regular)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledIconOpacity)
            .clip(CircleShape)
            .background(DesignTokens.Surface.environmentCardChromeFill)
            .border(
                DesignTokens.Stroke.subtle,
                DesignTokens.Surface.environmentCardChromeBorder,
                CircleShape
            )
            .let { base ->
                if (enabled) {
                    base.enchronGazeHighlight().clickable(role = Role.Button, onClick = onClick)
                } else {
                    base
                }
            }
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
                if (tag != null) testTag = tag
            },
        contentAlignment = Alignment.Center
    ) {
        EnchronIconView(
            icon = icon,
            contentDescription = null,
            tint = DesignTokens.Surface.selectionHeaderText,
            modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
        )
    }
}

@Composable
fun EnchronEnvironmentCarousel(
    items: List<EnchronEnvironmentCarouselItem>,
    selectedIndex: Int,
    isEnvironmentActive: Boolean,
    controlsEnabled: Boolean = true,
    onSelectIndex: (Int) -> Unit,
    onToggleAppearance: (String) -> Unit,
    onSetDefault: (String) -> Unit,
    onToggleEnvironment: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val count = items.size
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val scrollPosition = remember { Animatable(selectedIndex.coerceIn(0, count - 1).toFloat()) }
    var dragTranslationPx by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var isSettling by remember { mutableStateOf(false) }
    var motionGeneration by remember { mutableIntStateOf(0) }
    var settleJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val latestOnSelectIndex by rememberUpdatedState(onSelectIndex)
    val dragActivationPx = with(density) { DesignTokens.Stroke.regular.toPx() * 4f }

    fun normalizeIndex(pos: Float): Int {
        val rounded = round(pos).toInt()
        return ((rounded % count) + count) % count
    }

    fun settleToTarget(currentPos: Float, target: Float) {
        motionGeneration += 1
        val generation = motionGeneration
        settleJob?.cancel()
        settleJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scrollPosition.snapTo(currentPos)
            dragTranslationPx = 0f
            isDragging = false
            isSettling = true
            try {
                scrollPosition.animateTo(
                    targetValue = target,
                    animationSpec = spring(dampingRatio = 0.84f, stiffness = 240f)
                )
            } finally {
                if (generation == motionGeneration) {
                    isSettling = false
                    latestOnSelectIndex(normalizeIndex(scrollPosition.value))
                }
            }
        }
    }

    val topScrimBrush = remember {
        val stops = DesignTokens.Surface.textScrimStops(
            1.0 - DesignTokens.Surface.textScrimPlateauFraction.toDouble()
        )
        Brush.verticalGradient(
            colorStops = stops.map { (loc, color) ->
                (1f - loc) to color.copy(alpha = color.alpha * DesignTokens.EnvironmentCard.scrimTintOpacity)
            }.reversed().toTypedArray()
        )
    }
    val bottomScrimBrush = remember {
        val stops = DesignTokens.Surface.textScrimStops(
            1.0 - DesignTokens.Surface.textScrimPlateauFraction.toDouble()
        )
        Brush.verticalGradient(
            colorStops = stops.map { (loc, color) ->
                loc to color.copy(alpha = color.alpha * DesignTokens.EnvironmentCard.scrimTintOpacity)
            }.toTypedArray()
        )
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        val compositionScale = (maxWidth.value / DesignTokens.EnvironmentCarousel.referenceWindowWidth.value)
            .coerceIn(
                DesignTokens.EnvironmentCarousel.minimumCompositionScale,
                DesignTokens.EnvironmentCarousel.maximumCompositionScale
            )
        val cardMetrics = DesignTokens.EnvironmentCard.metrics(compositionScale)
        val carouselMetrics = DesignTokens.EnvironmentCarousel.metrics(compositionScale)
        val dragDistancePx = with(density) { carouselMetrics.dragDistance.toPx() }.coerceAtLeast(1f)

        val liveScrollPosition = scrollPosition.value + (-dragTranslationPx / dragDistancePx)
        val maxRenderDistance = if (isDragging || isSettling) {
            DesignTokens.EnvironmentCarousel.motionRenderCardDistance
        } else {
            DesignTokens.EnvironmentCarousel.stableRenderCardDistance
        }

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

        Box(
            modifier = Modifier
                .width(carouselMetrics.stageWidth)
                .height(carouselMetrics.stageHeight)
                .pointerInput(count, dragDistancePx, dragActivationPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial
                        )
                        val pointerId = down.id
                        val downPos = down.position
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, downPos)
                        var dragging = false
                        var ignored = false
                        var totalDx = 0f

                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                if (!change.pressed) {
                                    if (dragging) {
                                        change.consume()
                                    }
                                    break
                                }
                                totalDx = change.position.x - downPos.x
                                val totalDy = change.position.y - downPos.y
                                velocityTracker.addPosition(change.uptimeMillis, change.position)

                                if (!dragging && !ignored) {
                                    val absX = abs(totalDx)
                                    val absY = abs(totalDy)
                                    if (absX > dragActivationPx && absX > absY) {
                                        dragging = true
                                        motionGeneration += 1
                                        settleJob?.cancel()
                                        isSettling = false
                                        isDragging = true
                                        dragTranslationPx = totalDx
                                        change.consume()
                                    } else if (absY > dragActivationPx && absY >= absX) {
                                        ignored = true
                                    }
                                } else if (dragging) {
                                    dragTranslationPx = totalDx
                                    change.consume()
                                }
                            }
                        } finally {
                            if (dragging) {
                                val vx = velocityTracker.calculateVelocity().x
                                val actualDelta = -totalDx / dragDistancePx
                                val rawProjectedDelta = -(totalDx + vx * 0.14f) / dragDistancePx
                                val projectedDelta = rawProjectedDelta.coerceIn(
                                    actualDelta - DesignTokens.EnvironmentCarousel.maximumPredictedStepLead,
                                    actualDelta + DesignTokens.EnvironmentCarousel.maximumPredictedStepLead
                                )
                                val basePos = round(scrollPosition.value)
                                val currentPos = scrollPosition.value + actualDelta
                                val deltaFromBase = currentPos - basePos
                                val projectedFromBase = deltaFromBase + (projectedDelta - actualDelta)
                                val dominantFromBase = if (abs(projectedFromBase) > abs(deltaFromBase)) projectedFromBase else deltaFromBase
                                val boundedFromBase = dominantFromBase.coerceIn(
                                    -DesignTokens.EnvironmentCarousel.maximumStepPerGesture,
                                    DesignTokens.EnvironmentCarousel.maximumStepPerGesture
                                )
                                var targetStep = round(boundedFromBase)
                                if (targetStep == 0f && abs(boundedFromBase) > DesignTokens.EnvironmentCarousel.snapThreshold) {
                                    targetStep = if (boundedFromBase > 0f) 1f else -1f
                                }
                                val target = basePos + targetStep
                                settleToTarget(currentPos = currentPos, target = target)
                            } else {
                                isDragging = false
                                dragTranslationPx = 0f
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            renderSlots.forEach { slot ->
                key(slot.key) {
                val item = items[slot.envIndex]
                val pos = slot.visualPosition
                val dist = abs(pos)
                val xOffsetDp = EnvironmentCarouselMath.xOffsetDp(pos, carouselMetrics).dp
                val cardScale = 1f - dist.coerceIn(0f, 1f) * (1f - DesignTokens.EnvironmentCarousel.sideCardScale)
                val cardOpacity = EnvironmentCarouselMath.cardOpacity(pos)
                val detailVis = EnvironmentCarouselMath.detailVisibility(pos)
                val atmosphericFade = EnvironmentCarouselMath.atmosphericFade(pos)
                val isCentered = dist < DesignTokens.EnvironmentCarousel.centerHitTestingDistance
                val canInteract = isCentered && !isDragging && controlsEnabled

                val atmosphericColorFilter = remember(atmosphericFade, item.isPlaceholder) {
                    if (atmosphericFade <= 0.001f && !item.isPlaceholder) {
                        null
                    } else {
                        val baseSat = if (item.isPlaceholder) 0.45f else 1f
                        val baseContrast = if (item.isPlaceholder) 0.85f else 1f
                        val sat = (baseSat * (1f - atmosphericFade * DesignTokens.EnvironmentCard.atmosphericDesaturation)).coerceIn(0f, 1f)
                        val contrast = (baseContrast * (1f - atmosphericFade * DesignTokens.EnvironmentCard.atmosphericContrastReduction)).coerceIn(0f, 1f)
                        val translate = (1f - contrast) * 127.5f
                        val satMatrix = ColorMatrix().apply { setToSaturation(sat) }
                        val contrastMatrix = ColorMatrix(
                            floatArrayOf(
                                contrast, 0f, 0f, 0f, translate,
                                0f, contrast, 0f, 0f, translate,
                                0f, 0f, contrast, 0f, translate,
                                0f, 0f, 0f, 1f, 0f
                            )
                        )
                        contrastMatrix.timesAssign(satMatrix)
                        ColorFilter.colorMatrix(contrastMatrix)
                    }
                }
                val blurRadius = (atmosphericFade * cardMetrics.atmosphericBlurRadius.value).dp

                Box(
                    modifier = Modifier
                        .zIndex(DesignTokens.EnvironmentCarousel.zIndexBase - dist * DesignTokens.EnvironmentCarousel.zIndexDistanceStep)
                        .layoutOffset(x = xOffsetDp)
                        .width(cardMetrics.width)
                        .height(cardMetrics.height)
                        .graphicsLayer {
                            scaleX = cardScale
                            scaleY = cardScale
                            alpha = cardOpacity
                        }
                        .clip(DesignTokens.ShapeToken.card)
                        .border(
                            DesignTokens.Stroke.regular,
                            DesignTokens.Surface.overlay,
                            DesignTokens.ShapeToken.card
                        )
                        .semantics { testTag = "EnvCard_${item.id}" }
                ) {
                    Crossfade(
                        targetState = if (item.isDarkAppearance) item.darkImageRes else item.lightImageRes,
                        animationSpec = tween(durationMillis = DesignTokens.AnimationToken.controlsTransitionMs),
                        modifier = Modifier.fillMaxSize(),
                        label = "EnvArtworkCrossfade"
                    ) { imageRes ->
                        Image(
                            painter = painterResource(id = imageRes),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            colorFilter = atmosphericColorFilter,
                            modifier = Modifier
                                .fillMaxSize()
                                .let { base ->
                                    if (blurRadius > DesignTokens.Window.zero) {
                                        base.blur(
                                            radius = blurRadius,
                                            edgeTreatment = BlurredEdgeTreatment(DesignTokens.ShapeToken.card)
                                        )
                                    } else {
                                        base
                                    }
                                }
                                .clip(DesignTokens.ShapeToken.card)
                        )
                    }

                    if (detailVis > 0.001f) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .height(cardMetrics.topScrimHeight)
                                .alpha(detailVis)
                                .background(topScrimBrush)
                        )

                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(cardMetrics.informationHeight)
                                .alpha(detailVis)
                                .background(bottomScrimBrush)
                        )

                        if (!item.isPlaceholder) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .alpha(detailVis)
                                    .padding(cardMetrics.chromePadding),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (item.supportsAppearanceToggle) {
                                    EnchronAppearanceModeButton(
                                        isActive = item.isDarkAppearance,
                                        contentDescription = stringResource(
                                            if (item.isDarkAppearance) R.string.str_light_mode_4d72e7 else R.string.str_dark_mode_df8c7c
                                        ),
                                        onMediaSurface = true,
                                        enabled = canInteract,
                                        onClick = { onToggleAppearance(item.id) }
                                    )
                                } else {
                                    Spacer(modifier = Modifier.size(DesignTokens.Interactive.regular))
                                }

                                EnvironmentCardActionButton(
                                    icon = if (isEnvironmentActive) EnchronIcons.CollapseDiagonal else EnchronIcons.ExpandDiagonal,
                                    contentDescription = stringResource(
                                        if (isEnvironmentActive) R.string.str_close_environment_4e0a1a else R.string.str_open_environment_6d7cc6
                                    ),
                                    enabled = canInteract,
                                    onClick = { onToggleEnvironment(item.id) }
                                )
                            }
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(cardMetrics.informationHeight)
                                .alpha(detailVis)
                                .padding(
                                    start = cardMetrics.informationPaddingH,
                                    end = cardMetrics.informationPaddingH,
                                    bottom = cardMetrics.informationPaddingBottom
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
                            Spacer(modifier = Modifier.width(DesignTokens.Spacing.md))
                            if (item.isPlaceholder) {
                                Button(
                                    onClick = {},
                                    enabled = false,
                                    size = ButtonDefaults.Small
                                ) {
                                    Text(text = item.placeholderLabel.orEmpty())
                                }
                            } else {
                                Button(
                                    onClick = { onSetDefault(item.id) },
                                    enabled = !item.isDefault && canInteract,
                                    size = ButtonDefaults.Small,
                                    leadingIcon = {
                                        EnchronIconView(
                                            icon = if (item.isDefault) EnchronIcons.CheckCircleFilled else EnchronIcons.CircleOutline,
                                            contentDescription = null,
                                            modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                        )
                                    }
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
    modifier: Modifier = Modifier,
    morphProgress: Float = 0f,
    isMorphingOrCompact: Boolean = true,
    expandedWidth: Dp = DesignTokens.Window.defaultWidth,
    expandedHeight: Dp = DesignTokens.Window.defaultHeight,
    miniControlsAlpha: Float = 1f,
    showMiniControls: Boolean = true,
    expandedContent: (@Composable BoxScope.() -> Unit)? = null
) {
    val restoreLabel = stringResource(R.string.str_restore_environments_49c469)
    EnchronEnvironmentMiniControls(
        leadingSlot = {
            EnchronAppearanceModeButton(
                isActive = isDarkAppearance,
                contentDescription = stringResource(
                    if (isDarkAppearance) R.string.str_light_mode_4d72e7 else R.string.str_dark_mode_df8c7c
                ),
                size = DesignTokens.EnvironmentHome.buttonSize,
                onClick = onToggleAppearance
            )
        },
        centerSlot = {
            Box(
                modifier = Modifier
                    .size(DesignTokens.EnvironmentHome.buttonSize)
                    .clip(CircleShape)
                    .background(EnchronVibrant.neutralControlFill)
                    .enchronGazeHighlight()
                    .clickable(role = Role.Button, onClick = onRestore)
                    .semantics {
                        role = Role.Button
                        contentDescription = restoreLabel
                    },
                contentAlignment = Alignment.Center
            ) {
                EnchronWindowChevronIcon(
                    pointsUp = true,
                    color = EnchronVibrant.primaryText,
                    modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
                )
            }
        },
        trailingSlot = {
            EnchronCircleIconButton(
                icon = if (isEnvironmentOpen) EnchronIcons.CollapseDiagonal else EnchronIcons.ExpandDiagonal,
                contentDescription = stringResource(
                    if (isEnvironmentOpen) R.string.str_close_environment_4e0a1a else R.string.str_open_environment_6d7cc6
                ),
                size = DesignTokens.EnvironmentHome.buttonSize,
                onClick = onToggleEnvironment
            )
        },
        modifier = modifier,
        morphProgress = morphProgress,
        isMorphingOrCompact = isMorphingOrCompact,
        expandedWidth = expandedWidth,
        expandedHeight = expandedHeight,
        expandedCornerRadius = DesignTokens.Radius.panel,
        miniControlsAlpha = miniControlsAlpha,
        showMiniControls = showMiniControls,
        gazeExpandRestingCapsule = false,
        expandedContent = expandedContent
    )
}

@Composable
fun EnchronEnvironmentMiniControls(
    leadingSlot: @Composable RowScope.() -> Unit,
    centerSlot: @Composable RowScope.() -> Unit,
    trailingSlot: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    morphProgress: Float = 0f,
    isMorphingOrCompact: Boolean = true,
    expandedWidth: Dp = DesignTokens.Window.defaultWidth,
    expandedHeight: Dp = DesignTokens.Window.defaultHeight,
    expandedCornerRadius: Dp = DesignTokens.Radius.panel,
    miniControlsAlpha: Float = 1f,
    showMiniControls: Boolean = true,
    gazeExpandRestingCapsule: Boolean = false,
    expandedContent: (@Composable BoxScope.() -> Unit)? = null
) {
    val gazeGroup = rememberEnchronGazeHoverGroup()
    val t = morphProgress.coerceIn(0f, 1f)
    val compactRadius = DesignTokens.EnvironmentHome.compactHeight / 2f
    val animatedRadius = compactRadius + (expandedCornerRadius - compactRadius) * t
    val panelShape = RoundedCornerShape(animatedRadius)
    val containerSizeModifier = if (!isMorphingOrCompact && expandedContent != null) {
        Modifier.fillMaxSize()
    } else {
        val w = DesignTokens.EnvironmentHome.compactWidth + (expandedWidth - DesignTokens.EnvironmentHome.compactWidth) * t
        val h = DesignTokens.EnvironmentHome.compactHeight + (expandedHeight - DesignTokens.EnvironmentHome.compactHeight) * t
        Modifier.width(w).height(h)
    }
    val applyRestingGazeExpand = gazeExpandRestingCapsule && showMiniControls && t <= 0.001f

    Box(
        modifier = modifier
            .then(containerSizeModifier)
            .enchronGlassPanel(shape = panelShape)
            .let { base ->
                if (applyRestingGazeExpand) {
                    base.enchronGazeCapsuleExpand(gazeGroup)
                } else {
                    base
                }
            },
        contentAlignment = Alignment.BottomCenter
    ) {
        if (expandedContent != null) {
            Box(
                modifier = if (isMorphingOrCompact) {
                    Modifier.requiredSize(width = expandedWidth, height = expandedHeight)
                } else {
                    Modifier.fillMaxSize()
                },
                contentAlignment = Alignment.Center,
                content = expandedContent
            )
        }
        if (showMiniControls) {
            Row(
                modifier = Modifier
                    .width(DesignTokens.EnvironmentHome.compactWidth)
                    .height(DesignTokens.EnvironmentHome.compactHeight)
                    .alpha(miniControlsAlpha)
                    .padding(DesignTokens.EnvironmentHome.controlsPadding),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.EnvironmentHome.controlsSpacing, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                leadingSlot()
                centerSlot()
                trailingSlot()
            }
        }
    }
}
