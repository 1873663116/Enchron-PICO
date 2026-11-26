package com.xiongzhipeng.enchron.mediaserver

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
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.enchronCardSurface
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem

@Composable
fun MediaServerScreen(
    controller: MediaServerController,
    onPlayItem: (PlaybackQueueItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsState()

    val detail = state.selectedItemDetail
    if (detail != null) {
        MediaItemDetailView(
            item = detail,
            onBack = { controller.closeItemDetail() },
            onPlayVersion = { version ->
                controller.buildPlaybackQueueItem(detail, version)?.let(onPlayItem)
            },
            modifier = modifier
        )
        return
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.lg)
            .semantics { testTag = "MediaServerScreen" },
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
                text = "Media Servers",
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleMedium
            )
            state.servers.forEach { srv ->
                EnchronMenuRow(
                    label = srv.displayName,
                    value = srv.kind.name,
                    selected = srv.id == state.selectedServerId,
                    tag = "ServerRow_${srv.id}",
                    onClick = { controller.selectServer(srv.id) }
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                state.libraries.forEach { lib ->
                    EnchronPillButton(
                        label = lib.title,
                        selected = lib.id == state.selectedLibraryId,
                        onClick = { controller.selectLibrary(lib.id) }
                    )
                }
            }

            if (!state.errorMessage.isNullOrBlank()) {
                EnchronStatusBanner(
                    title = "Server error",
                    detail = state.errorMessage.orEmpty(),
                    isError = true
                )
            }

            LevelContent(
                levelKey = state.selectedLibraryId ?: "none",
                isReady = !state.isLoading,
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)) {
                    if (state.continueWatching.isNotEmpty()) {
                        Text(
                            text = "Continue Watching",
                            color = DesignTokens.Theme.accent,
                            style = PicoTheme.typography.titleMedium
                        )
                        FlowGridLayout(modifier = Modifier.fillMaxWidth()) {
                            state.continueWatching.forEach { item ->
                                val progress = if (item.runtimeUs > 0L) {
                                    (item.resumePositionUs.toFloat() / item.runtimeUs.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                GridCard(
                                    title = item.title,
                                    subtitle = item.seriesName ?: item.year?.toString(),
                                    badge = item.serverKind.name,
                                    watchedFraction = progress,
                                    onClick = { controller.openItemDetail(item) }
                                )
                            }
                        }
                    }

                    FlowGridLayout(modifier = Modifier.fillMaxWidth()) {
                        state.items.forEach { item ->
                            GridCard(
                                title = item.title,
                                subtitle = item.year?.toString() ?: item.kind.name,
                                badge = item.versions.firstOrNull()?.container?.uppercase(),
                                tag = "ServerItem_${item.id}",
                                onClick = { controller.openItemDetail(item) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaItemDetailView(
    item: MediaServerItem,
    onBack: () -> Unit,
    onPlayVersion: (MediaServerVersion) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.xxl)
            .verticalScroll(rememberScrollState())
            .semantics { testTag = "MediaItemDetailView" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            EnchronPillButton(label = "Back", onClick = onBack)
            Text(
                text = item.title,
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleLarge
            )
        }
        if (item.overview.isNotBlank()) {
            Text(
                text = item.overview,
                color = DesignTokens.Surface.accessoryText,
                style = PicoTheme.typography.bodyMedium
            )
        }
        Text(
            text = "Direct Play Versions (${item.versions.size})",
            color = DesignTokens.Surface.selectionHeaderText,
            style = PicoTheme.typography.titleMedium
        )
        item.versions.forEach { version ->
            EnchronMenuRow(
                label = "${version.name} (${version.container})",
                value = "${version.sizeBytes / (1024 * 1024)} MB",
                tag = "PlayVersion_${version.id}",
                onClick = { onPlayVersion(version) }
            )
        }
    }
}
