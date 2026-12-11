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
        val (start0, end0) = MaterialCircularIndeterminateAdvance.segmentDegrees(0f)
        assertEquals(-20f, start0, 0.01f)
        assertEquals(20f, end0 - start0, 0.01f)

        val (startPeak, endPeak) = MaterialCircularIndeterminateAdvance.segmentDegrees(667f / 5400f)
        assertEquals(1520f * (667f / 5400f) - 20f, startPeak, 0.05f)
        assertEquals(270f, endPeak - startPeak, 0.05f)

        val (startCollapse, endCollapse) = MaterialCircularIndeterminateAdvance.segmentDegrees(1334f / 5400f)
        assertEquals(1520f * (1334f / 5400f) - 20f + 250f, startCollapse, 0.05f)
        assertEquals(20f, endCollapse - startCollapse, 0.05f)

        val (startEnd, endEnd) = MaterialCircularIndeterminateAdvance.segmentDegrees(1f)
        assertEquals(2500f, startEnd, 0.05f)
        assertEquals(20f, endEnd - startEnd, 0.05f)
        assertEquals(((start0 % 360f) + 360f) % 360f, ((startEnd % 360f) + 360f) % 360f, 0.05f)
    }

    @Test
    fun loadingSpinnerStatusCyclingAndSkeletonPulseMatchUpstreamSemantics() {
        assertEquals(null, resolveLoadingSpinnerStatusLine(emptyList(), 0))
        assertEquals(null, resolveLoadingSpinnerStatusLine(listOf("", "   "), 0))
        val lines = listOf("Desktop", "Video", "40.0 Mbps")
        assertEquals("Desktop", resolveLoadingSpinnerStatusLine(lines, 0))
        assertEquals("Video", resolveLoadingSpinnerStatusLine(lines, 1))
        assertEquals("40.0 Mbps", resolveLoadingSpinnerStatusLine(lines, 2))
        assertEquals("Desktop", resolveLoadingSpinnerStatusLine(lines, 3))

        assertEquals(1f, resolveSkeletonPulseAlpha(0f, reduceMotion = false), 0.0001f)
        assertEquals(DesignTokens.Card.skeletonMinimumOpacity, resolveSkeletonPulseAlpha(1f, reduceMotion = false), 0.0001f)
        assertEquals(1f, resolveSkeletonPulseAlpha(0.75f, reduceMotion = true), 0.0001f)
        assertTrue(DesignTokens.Window.loadingOverlayFrontOffsetZ > DesignTokens.Window.zero)
        assertTrue(DesignTokens.Window.loadingOverlayFrontOffsetZ < DesignTokens.Window.augmentFrontOffsetZ)
        assertTrue(DesignTokens.LoadingSpinner.defaultSize < DesignTokens.LoadingSpinner.dockedSize)
        assertTrue(DesignTokens.LoadingSpinner.dockedSize < DesignTokens.LoadingSpinner.panoramaSize)
    }
}
