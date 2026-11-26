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
}
