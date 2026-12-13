package com.xiongzhipeng.enchron.designsystem

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.foundation.hover.SpatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.disableSpatialHoverEffect
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.hover.spatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.tween

@Immutable
class EnchronGazeHoverGroup internal constructor(
    internal val raw: SpatialHoverEffectGroup
)

@Composable
fun rememberEnchronGazeHoverGroup(): EnchronGazeHoverGroup {
    return remember { EnchronGazeHoverGroup(SpatialHoverEffectGroup.obtain()) }
}

fun Modifier.enchronGazeHighlight(enabled: Boolean = true): Modifier {
    return if (enabled) this.spatialHoverEffect() else this
}

fun Modifier.enchronGazeTrigger(
    group: EnchronGazeHoverGroup,
    enabled: Boolean = true
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Trigger),
            enable = enabled
        )
        .spatialHoverEffect {
            alpha(1f)
        }
}

fun Modifier.enchronGazeTriggerWithHighlight(
    group: EnchronGazeHoverGroup,
    enabled: Boolean = true
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Trigger),
            enable = enabled
        )
        .spatialHoverEffect()
}

fun Modifier.enchronGazeReveal(
    group: EnchronGazeHoverGroup,
    durationMs: Int = DesignTokens.AnimationToken.controlsTransitionMs,
    inactiveAlpha: Float = 0f,
    activeAlpha: Float = 1f,
    inactiveOffsetY: Dp = DesignTokens.Window.zero,
    activeOffsetY: Dp = DesignTokens.Window.zero,
    forcedActive: Boolean = false
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Responder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val active = forcedActive || ctx.isActive
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                alpha(if (active) activeAlpha else inactiveAlpha)
                if (inactiveOffsetY != DesignTokens.Window.zero || activeOffsetY != DesignTokens.Window.zero) {
                    offset(y = if (active) activeOffsetY else inactiveOffsetY)
                }
            }
        }
}

fun Modifier.enchronGazeOffsetY(
    group: EnchronGazeHoverGroup,
    inactiveY: Dp = DesignTokens.Window.zero,
    activeY: Dp,
    durationMs: Int = DesignTokens.AnimationToken.controlsTransitionMs,
    forcedActive: Boolean = false
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Responder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val active = forcedActive || ctx.isActive
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                offset(y = if (active) activeY else inactiveY)
            }
        }
}

fun Modifier.enchronGazeScaleY(
    group: EnchronGazeHoverGroup,
    inactiveScaleY: Float,
    activeScaleY: Float = 1f,
    durationMs: Int = DesignTokens.AnimationToken.selectionSpringDurationMs,
    forcedActive: Boolean = false
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Responder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val active = forcedActive || ctx.isActive
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                scale(
                    scaleX = 1f,
                    scaleY = if (active) activeScaleY else inactiveScaleY
                )
            }
        }
}

fun Modifier.enchronGazeScaleUniform(
    group: EnchronGazeHoverGroup,
    inactiveScale: Float,
    activeScale: Float = 1f,
    durationMs: Int = DesignTokens.AnimationToken.selectionSpringDurationMs,
    forcedActive: Boolean = false
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Responder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val active = forcedActive || ctx.isActive
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                scale(
                    scale = if (active) activeScale else inactiveScale
                )
            }
        }
}

fun Modifier.enchronGazeCapsuleExpand(
    group: EnchronGazeHoverGroup,
    durationMs: Int = DesignTokens.AnimationToken.controlsTransitionMs,
    dismissDelayMs: Int = DesignTokens.EnvironmentHome.hoverDismissDelayMs
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val size = ctx.size
            val collapsedWidth = size.height.coerceAtMost(size.width)
            val collapsedOffsetX = ((size.width - collapsedWidth) / 2).coerceAtLeast(0)
            animation(
                tween(
                    durationMillis = durationMs,
                    delayMillis = if (ctx.isActive) 0 else dismissDelayMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                clipShape(
                    shape = CircleShape,
                    size = if (ctx.isActive) size else IntSize(collapsedWidth, size.height),
                    offset = if (ctx.isActive) IntOffset.Zero else IntOffset(collapsedOffsetX, 0)
                )
            }
        }
}

fun Modifier.enchronGazeFixedCapsuleExpand(
    group: EnchronGazeHoverGroup,
    restingWidthPx: Int,
    durationMs: Int = DesignTokens.AnimationToken.controlsTransitionMs
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            val size = ctx.size
            val collapsedWidth = restingWidthPx.coerceIn(1, size.width.coerceAtLeast(1))
            val collapsedOffsetX = ((size.width - collapsedWidth) / 2).coerceAtLeast(0)
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                clipShape(
                    shape = CircleShape,
                    size = if (ctx.isActive) size else IntSize(collapsedWidth, size.height),
                    offset = if (ctx.isActive) IntOffset.Zero else IntOffset(collapsedOffsetX, 0)
                )
            }
        }
}

fun Modifier.enchronGazeOffsetX(
    group: EnchronGazeHoverGroup,
    inactiveX: Dp,
    activeX: Dp = DesignTokens.Window.zero,
    durationMs: Int = DesignTokens.AnimationToken.controlsTransitionMs
): Modifier {
    return this
        .spatialHoverEffectGroup(
            group = group.raw.behavior(SpatialHoverEffectGroup.Behavior.Responder),
            enable = true
        )
        .spatialHoverEffect { ctx ->
            animation(
                tween(
                    durationMillis = durationMs,
                    easing = FastOutSlowInEasing
                )
            ) {
                offset(x = if (ctx.isActive) activeX else inactiveX)
            }
        }
}

fun Modifier.enchronDisableGazeHover(disabled: Boolean): Modifier {
    return this.disableSpatialHoverEffect(disabled)
}
