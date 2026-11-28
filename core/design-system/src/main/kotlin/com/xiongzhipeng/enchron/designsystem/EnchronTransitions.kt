package com.xiongzhipeng.enchron.designsystem

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

object EnchronTransitions {
    val controlsFloatSpec: FiniteAnimationSpec<Float> = tween(
        durationMillis = DesignTokens.AnimationToken.controlsTransitionMs,
        easing = FastOutSlowInEasing
    )

    val controlsSizeSpec: FiniteAnimationSpec<IntSize> = tween(
        durationMillis = DesignTokens.AnimationToken.controlsTransitionMs,
        easing = FastOutSlowInEasing
    )

    val controlsOffsetSpec: FiniteAnimationSpec<IntOffset> = tween(
        durationMillis = DesignTokens.AnimationToken.controlsTransitionMs,
        easing = FastOutSlowInEasing
    )

    val selectionDpSpec: FiniteAnimationSpec<Dp> = spring(
        dampingRatio = DesignTokens.AnimationToken.selectionSpringDampingRatio,
        stiffness = DesignTokens.AnimationToken.selectionSpringStiffness
    )

    val selectionFloatSpec: FiniteAnimationSpec<Float> = spring(
        dampingRatio = DesignTokens.AnimationToken.selectionSpringDampingRatio,
        stiffness = DesignTokens.AnimationToken.selectionSpringStiffness
    )

    val panelSpringSizeSpec: FiniteAnimationSpec<IntSize> = spring(
        dampingRatio = 1f - DesignTokens.AnimationToken.panelSpringBounce,
        stiffness = 80.57f
    )

    val panelSpringFloatSpec: FiniteAnimationSpec<Float> = spring(
        dampingRatio = 1f - DesignTokens.AnimationToken.panelSpringBounce,
        stiffness = 80.57f
    )

    val panelContentExitSpec: FiniteAnimationSpec<Float> = tween(
        durationMillis = DesignTokens.AnimationToken.panelContentExitMs,
        easing = LinearOutSlowInEasing
    )

    val panelContentEntranceSpec: FiniteAnimationSpec<Float> = tween(
        durationMillis = DesignTokens.AnimationToken.panelContentEntranceMs,
        delayMillis = DesignTokens.AnimationToken.panelContentEntranceDelayMs,
        easing = FastOutLinearInEasing
    )

    fun <T> panelReveal(): AnimatedContentTransitionScope<T>.() -> ContentTransform = {
        (fadeIn(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.panelContentEntranceMs,
                delayMillis = DesignTokens.AnimationToken.panelContentEntranceDelayMs,
                easing = FastOutSlowInEasing
            )
        ) togetherWith fadeOut(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.panelContentExitMs,
                easing = FastOutSlowInEasing
            )
        )).using(
            SizeTransform(clip = true) { _, _ -> panelSpringSizeSpec }
        )
    }

    fun <T> screenFade(): AnimatedContentTransitionScope<T>.() -> ContentTransform = {
        fadeIn(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.controlsTransitionMs,
                easing = FastOutSlowInEasing
            )
        ) togetherWith fadeOut(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.controlsTransitionMs,
                easing = FastOutSlowInEasing
            )
        )
    }

    fun <T> levelReplace(): AnimatedContentTransitionScope<T>.() -> ContentTransform = {
        fadeIn(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.levelEnterDurationMs,
                easing = FastOutSlowInEasing
            )
        ) togetherWith fadeOut(
            animationSpec = tween(
                durationMillis = DesignTokens.AnimationToken.levelExitDurationMs,
                easing = FastOutSlowInEasing
            )
        )
    }

    val sidebarEnter: EnterTransition = expandHorizontally(
        animationSpec = controlsSizeSpec,
        expandFrom = Alignment.Start
    ) + slideInHorizontally(
        animationSpec = controlsOffsetSpec,
        initialOffsetX = { -it / 2 }
    ) + fadeIn(animationSpec = controlsFloatSpec)

    val sidebarExit: ExitTransition = shrinkHorizontally(
        animationSpec = controlsSizeSpec,
        shrinkTowards = Alignment.Start
    ) + slideOutHorizontally(
        animationSpec = controlsOffsetSpec,
        targetOffsetX = { -it / 2 }
    ) + fadeOut(animationSpec = controlsFloatSpec)

    val chromeFadeIn: EnterTransition = fadeIn(animationSpec = controlsFloatSpec)
    val chromeFadeOut: ExitTransition = fadeOut(animationSpec = controlsFloatSpec)
}
