package com.xiongzhipeng.enchron.designsystem

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesignTokensTest {
    @Test
    fun concentricRadiusSubtractsPaddingAndFloorsAtZero() {
        assertEquals(24.dp, DesignTokens.Radius.concentric(DesignTokens.Radius.panel, DesignTokens.Spacing.md))
        assertEquals(0.dp, DesignTokens.Radius.concentric(DesignTokens.Radius.small, DesignTokens.Spacing.xl))
        assertEquals(24.dp, DesignTokens.SourceSidebar.rowCornerRadius)
    }

    @Test
    fun pressFeedbackCapsScaleByMaximumVisualInset() {
        val largeScale = DesignTokens.PressFeedback.card.effectivePressedScale(400f, 400f)
        assertEquals(0.98f, largeScale, 0.0001f)
        val compactScale = DesignTokens.PressFeedback.card.effectivePressedScale(100f, 100f)
        assertEquals(0.97f, compactScale, 0.0001f)
    }

    @Test
    fun scrimKeyframesInterpolateSmoothly() {
        val stops = DesignTokens.Surface.textScrimStops(0.6)
        assertEquals(DesignTokens.Surface.textScrimSampleCount + 1, stops.size)
        assertEquals(0f, stops.first().second.alpha, 0.0001f)
        assertEquals(1f, stops.last().second.alpha, 0.0001f)
        assertTrue(stops[stops.size / 2].second.alpha in 0.1f..0.99f)
    }

    @Test
    fun carouselMetricsKeepWindowFrontClearanceUnscaled() {
        val scaled = DesignTokens.EnvironmentCarousel.metrics(0.5f)
        assertEquals(DesignTokens.EnvironmentCarousel.windowFrontClearance, scaled.windowFrontClearance)
        assertEquals(DesignTokens.EnvironmentCarousel.stageWidth.value * 0.5f, scaled.stageWidth.value, 0.001f)
    }

    @Test
    fun sidebarSwipeMathClampsAndCommitsAtUpstreamThreshold() {
        val width = 100f
        assertEquals(0f, SidebarSwipeMath.clampOffset(24f, width), 0.001f)
        assertEquals(-40f, SidebarSwipeMath.clampOffset(-40f, width), 0.001f)
        assertEquals(-100f, SidebarSwipeMath.clampOffset(-180f, width), 0.001f)
        assertEquals(0f, SidebarSwipeMath.revealWidthPx(10f, width), 0.001f)
        assertEquals(40f, SidebarSwipeMath.revealWidthPx(-40f, width), 0.001f)
        assertEquals(100f, SidebarSwipeMath.revealWidthPx(-140f, width), 0.001f)
        assertTrue(!SidebarSwipeMath.shouldExpand(-44.9f, width))
        assertTrue(!SidebarSwipeMath.shouldExpand(-45.0f, width))
        assertTrue(SidebarSwipeMath.shouldExpand(-45.1f, width))
    }

    @Test
    fun environmentCarouselMathMatchesUpstreamCurves() {
        val metrics = DesignTokens.EnvironmentCarousel.metrics(1f)
        assertEquals(1f, EnvironmentCarouselMath.detailVisibility(0f), 0.001f)
        assertEquals(1f, EnvironmentCarouselMath.detailVisibility(0.05f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.detailVisibility(0.46f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.detailVisibility(1f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.atmosphericFade(0f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.atmosphericFade(0.18f), 0.001f)
        assertTrue(EnvironmentCarouselMath.atmosphericFade(1f) in 0.1f..0.52f)
        assertEquals(1f, EnvironmentCarouselMath.cardOpacity(0f), 0.001f)
        assertEquals(DesignTokens.EnvironmentCarousel.firstSideOpacity, EnvironmentCarouselMath.cardOpacity(1f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.cardOpacity(2.2f), 0.001f)
        assertEquals(0f, EnvironmentCarouselMath.xOffsetDp(0f, metrics), 0.001f)
        assertEquals(420f, EnvironmentCarouselMath.xOffsetDp(1f, metrics), 0.001f)
        assertEquals(-420f, EnvironmentCarouselMath.xOffsetDp(-1f, metrics), 0.001f)
    }

    @Test
    fun loadingSpinnerMathMatchesUpstreamMaterialCircularIndeterminateAdvance() {
        val (start0, sweep0) = EnchronLoadingSpinnerMath.segmentDegrees(0f)
        assertEquals(-20f, start0, 0.01f)
        assertEquals(20f, sweep0, 0.01f)

        val (startPeak, sweepPeak) = EnchronLoadingSpinnerMath.segmentDegrees(667f / 5400f)
        assertEquals(1520f * (667f / 5400f) - 20f, startPeak, 0.05f)
        assertEquals(270f, sweepPeak, 0.05f)

        val (startCollapse, sweepCollapse) = EnchronLoadingSpinnerMath.segmentDegrees(1334f / 5400f)
        assertEquals(1520f * (1334f / 5400f) - 20f + 250f, startCollapse, 0.05f)
        assertEquals(20f, sweepCollapse, 0.05f)

        val (startEnd, sweepEnd) = EnchronLoadingSpinnerMath.segmentDegrees(1f)
        assertEquals(2500f, startEnd, 0.05f)
        assertEquals(20f, sweepEnd, 0.05f)
        assertEquals(((start0 % 360f) + 360f) % 360f, ((startEnd % 360f) + 360f) % 360f, 0.05f)
    }
}
