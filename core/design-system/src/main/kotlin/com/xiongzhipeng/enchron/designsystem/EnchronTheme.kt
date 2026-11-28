package com.xiongzhipeng.enchron.designsystem

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import com.pico.spatial.ui.design.ButtonColors
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SwitchColors
import com.pico.spatial.ui.design.SwitchDefaults
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.foundation.vibrant.Vibrant
import com.pico.spatial.ui.foundation.vibrant.withVibrant
import com.pico.spatial.ui.graphics.Vibrant
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight

val LocalArtworkStore = staticCompositionLocalOf<ArtworkStore?> { null }

@Composable
fun EnchronTheme(
    artworkStore: ArtworkStore? = null,
    content: @Composable () -> Unit
) {
    PicoTheme {
        if (artworkStore != null) {
            CompositionLocalProvider(LocalArtworkStore provides artworkStore) {
                content()
            }
        } else {
            content()
        }
    }
}

object EnchronVibrant {
    val primaryText: Color
        get() = Color.Vibrant.withVibrant(Vibrant.UltraDark)

    val headlineText: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Darkest)

    val secondaryText: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Semidark)

    val tertiaryText: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Dark)

    val contentSurface: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Light)

    val elevatedRowSurface: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Light)

    val neutralControlFill: Color
        get() = Color.Vibrant.withVibrant(Vibrant.Neutral)

    val sliderActiveFill: Color
        get() = Color.Vibrant.withVibrant(Vibrant.SemiLight)

    val accentColor: Color
        get() = DesignTokens.Theme.accent.withVibrant(Vibrant.None)

    val destructiveColor: Color
        get() = DesignTokens.SourceConnection.failureColor.withVibrant(Vibrant.None)

    val onlineDotColor: Color
        get() = DesignTokens.Surface.statusOnline.withVibrant(Vibrant.None)

    val idleDotColor: Color
        get() = DesignTokens.Surface.statusIdle.withVibrant(Vibrant.None)
}

object EnchronButtonStyles {
    @Composable
    fun neutral(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = EnchronVibrant.neutralControlFill,
        contentColor = EnchronVibrant.headlineText
    )

    @Composable
    fun accent(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = DesignTokens.Theme.accent,
        contentColor = DesignTokens.Theme.accentOnDark
    )

    @Composable
    fun destructive(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = DesignTokens.Surface.destructiveAction,
        contentColor = DesignTokens.Surface.selectionHeaderText
    )

    @Composable
    fun transparentIcon(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = Color.Transparent,
        contentColor = EnchronVibrant.headlineText
    )

    @Composable
    fun switchColors(): SwitchColors = SwitchDefaults.switchColors()
}

fun Modifier.enchronWindowGlass(
    material: Material = Material.Regular,
    highlight: MaterialHighlight = MaterialHighlight.Automatic
): Modifier {
    return this.backgroundMaterial(true, material, highlight)
}

fun Modifier.enchronGlassPanel(
    shape: Shape = DesignTokens.ShapeToken.panel,
    material: Material = Material.Regular,
    highlight: MaterialHighlight = MaterialHighlight.Automatic
): Modifier {
    return this
        .clip(shape)
        .backgroundMaterial(true, material, highlight)
}

fun Modifier.enchronThickMaterialSurface(
    shape: Shape = DesignTokens.ShapeToken.titleWell
): Modifier {
    return this
        .clip(shape)
        .backgroundMaterial(true, Material.Thickest, MaterialHighlight.Hidden)
}

fun Modifier.enchronContentPane(): Modifier {
    return this.background(color = EnchronVibrant.contentSurface)
}

fun Modifier.enchronCardSurface(): Modifier {
    return this
        .clip(DesignTokens.ShapeToken.group)
        .background(EnchronVibrant.elevatedRowSurface)
}
