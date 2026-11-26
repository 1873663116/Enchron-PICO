package com.xiongzhipeng.enchron

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.launch
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronTheme
import com.xiongzhipeng.enchron.designsystem.enchronCardSurface
import com.xiongzhipeng.enchron.designsystem.enchronWindowGlass
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime

class EnchronApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch {
            DefaultWindowContainer {
                EnchronTheme {
                    EnchronBrowseShell()
                }
            }
            WindowContainer(id = PLAYER_WINDOW_ID) {
                EnchronTheme {
                    EnchronPlaceholderSurface(tag = "PlayerWindowRoot", label = "Enchron Player Window")
                }
            }
            Stage(id = IMMERSIVE_STAGE_ID) {
                EnchronTheme {
                    EnchronPlaceholderSurface(tag = "ImmersiveStageRoot", label = "Enchron Immersive Stage")
                }
            }
        }
    }

    companion object {
        const val PLAYER_WINDOW_ID: String = "player_window"
        const val IMMERSIVE_STAGE_ID: String = "immersive_stage"
    }
}

@Composable
private fun EnchronBrowseShell() {
    val nativeSummary = remember {
        runCatching {
            val v = NativeMediaRuntime.probeVersions()
            listOf(
                "FFmpeg: ${v.ffmpeg}",
                "libass: ${v.libass} / FreeType ${v.freetype} / HarfBuzz ${v.harfbuzz}",
                "libbluray: ${v.libbluray} / libsmb2: ${v.libsmb2Ready}",
                "OpenSSL: ${v.openssl} / Opus: ${v.opus}",
                "Moonlight C Core: ${v.moonlightCoreReady}"
            )
        }.getOrElse { err ->
            listOf("Native media load error: ${err.message ?: err.javaClass.simpleName}")
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .enchronWindowGlass()
            .padding(DesignTokens.Spacing.xxl)
            .semantics { testTag = "BrowseWindowRoot" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Text(
            text = "Enchron",
            color = DesignTokens.Theme.accent,
            style = PicoTheme.typography.titleLarge
        )
        Column(
            modifier = Modifier
                .enchronCardSurface()
                .padding(DesignTokens.Spacing.xl)
                .semantics { testTag = "NativeRuntimeCard" },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            nativeSummary.forEach { line ->
                Text(
                    text = line,
                    color = DesignTokens.Surface.accessoryText,
                    style = PicoTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
private fun EnchronPlaceholderSurface(tag: String, label: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .enchronWindowGlass()
            .padding(DesignTokens.Spacing.xxl)
            .semantics { testTag = tag },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Text(
            text = label,
            color = DesignTokens.Theme.accent,
            style = PicoTheme.typography.titleLarge
        )
    }
}
