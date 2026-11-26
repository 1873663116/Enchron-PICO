package com.xiongzhipeng.enchron.gamestreaming

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronMenuRow
import com.xiongzhipeng.enchron.designsystem.EnchronPillButton
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.GridCard
import com.xiongzhipeng.enchron.designsystem.enchronCardSurface

@Composable
fun GameStreamingScreen(
    coordinator: MoonlightStreamCoordinator,
    onLaunchStreamWindow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by coordinator.state.collectAsState()
    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.lg)
            .semantics { testTag = "GameStreamingScreen" },
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SourceSidebar.trailingContentGap)
    ) {
        Column(
            modifier = Modifier
                .width(DesignTokens.SourceSidebar.width)
                .fillMaxHeight()
                .enchronCardSurface()
                .padding(DesignTokens.Spacing.md),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            Text(
                text = "Streaming Hosts",
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleMedium
            )
            state.hosts.forEach { host ->
                EnchronMenuRow(
                    label = host.displayName,
                    value = if (host.paired) "Paired" else "Unpaired",
                    selected = host.id == state.selectedHostId,
                    tag = "HostRow_${host.id}",
                    onClick = { coordinator.refreshAppList(host.id) }
                )
            }
            EnchronPillButton(
                label = if (state.isDiscovering) "Scanning..." else "Discover LAN",
                onClick = { if (state.isDiscovering) coordinator.stopDiscovery() else coordinator.startDiscovery() }
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Moonlight",
                    color = DesignTokens.Surface.selectionHeaderText,
                    style = PicoTheme.typography.titleLarge
                )
                Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                    listOf(
                        "1080p60" to state.settings.copy(width = 1920, height = 1080, fps = 60),
                        "4K60" to state.settings.copy(width = 3840, height = 2160, fps = 60, bitrateKbps = 45_000)
                    ).forEach { (label, preset) ->
                        EnchronPillButton(
                            label = label,
                            selected = state.settings.width == preset.width && state.settings.fps == preset.fps,
                            onClick = { coordinator.updateSettings(preset) }
                        )
                    }
                    MoonlightCodecPreference.entries.forEach { codec ->
                        EnchronPillButton(
                            label = codec.name,
                            selected = state.settings.codecPreference == codec,
                            onClick = { coordinator.updateSettings(state.settings.copy(codecPreference = codec)) }
                        )
                    }
                }
            }

            if (!state.statusMessage.isNullOrBlank()) {
                EnchronStatusBanner(
                    title = "Moonlight Status",
                    detail = state.statusMessage.orEmpty(),
                    tag = "MoonlightStatusBanner"
                )
            }

            if (state.session.state == MoonlightSessionState.STREAMING) {
                EnchronStatusBanner(
                    title = "Streaming ${state.session.activeAppTitle}",
                    detail = "${state.session.width}x${state.session.height}@${state.session.fps}fps | RTT ${state.session.rttMs}ms | Frames ${state.session.decodedFrames}",
                    actionLabel = "Disconnect",
                    onAction = { coordinator.disconnectStream(quitHostApp = false) },
                    tag = "MoonlightLiveHud"
                )
            }

            FlowGridLayout(modifier = Modifier.fillMaxWidth()) {
                state.apps.forEach { app ->
                    GridCard(
                        title = app.title,
                        subtitle = if (app.isHdrSupported) "HDR Capable" else "SDR",
                        badge = "APP #${app.id}",
                        tag = "MoonlightApp_${app.id}",
                        onClick = {
                            val hostId = state.selectedHostId ?: return@GridCard
                            coordinator.startStream(hostId, app)
                            onLaunchStreamWindow()
                        }
                    )
                }
            }
        }
    }
}
