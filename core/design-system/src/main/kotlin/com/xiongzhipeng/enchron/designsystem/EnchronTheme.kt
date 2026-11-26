package com.xiongzhipeng.enchron.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight

@Composable
fun EnchronTheme(
    content: @Composable () -> Unit
) {
    PicoTheme(content = content)
}

fun Modifier.enchronWindowGlass(
    material: Material = Material.Regular,
    highlight: MaterialHighlight = MaterialHighlight.Automatic
): Modifier {
    return this.backgroundMaterial(true, material, highlight)
}

fun Modifier.enchronCardSurface(): Modifier {
    return this
        .clip(DesignTokens.ShapeToken.card)
        .background(DesignTokens.Surface.card)
        .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.chromeBorder, DesignTokens.ShapeToken.card)
}
