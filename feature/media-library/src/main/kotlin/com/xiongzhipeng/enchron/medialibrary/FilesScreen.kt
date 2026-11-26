package com.xiongzhipeng.enchron.medialibrary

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

@Composable
fun FilesBrowserScreen(
    controller: FilesBrowsingController,
    onPlayEntry: (MediaFileEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsState()
    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.lg)
            .semantics { testTag = "FilesBrowserScreen" },
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.SourceSidebar.trailingContentGap)
    ) {
        Column(
            modifier = Modifier
                .width(DesignTokens.SourceSidebar.width)
                .fillMaxHeight()
                .enchronCardSurface()
                .padding(DesignTokens.Spacing.md)
                .semantics { testTag = "FilesSourceSidebar" },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            Text(
                text = "Sources",
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleMedium
            )
            state.sources.forEach { src ->
                EnchronMenuRow(
                    label = src.displayName,
                    value = src.kind.name,
                    selected = src.id == state.selectedSourceId,
                    tag = "SourceRow_${src.id}",
                    onClick = { controller.selectSource(src.id) }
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
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.canNavigateBack) {
                        EnchronPillButton(label = "Back", tag = "FilesBackButton", onClick = { controller.navigateUp() })
                    }
                    Text(
                        text = state.currentLocation?.title ?: "Files",
                        color = DesignTokens.Surface.selectionHeaderText,
                        style = PicoTheme.typography.titleLarge
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                    state.availableSortKeys.forEach { key ->
                        EnchronPillButton(
                            label = key.name,
                            selected = state.sortKey == key,
                            onClick = { controller.setSort(key, state.sortAscending) }
                        )
                    }
                }
            }

            if (!state.errorMessage.isNullOrBlank()) {
                EnchronStatusBanner(
                    title = "Source error",
                    detail = state.errorMessage.orEmpty(),
                    isError = true,
                    tag = "FilesErrorBanner"
                )
            }

            LevelContent(
                levelKey = state.currentLocation?.path ?: "root",
                isReady = !state.isLoading,
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                FlowGridLayout(modifier = Modifier.fillMaxWidth()) {
                    state.entries.forEach { entry ->
                        val badge = when {
                            entry.isBluRayDisc -> "BDMV"
                            entry.isDirectory -> "DIR"
                            else -> entry.extension.uppercase()
                        }
                        GridCard(
                            title = entry.name,
                            subtitle = if (entry.isDirectory) "Folder" else "${entry.sizeBytes / 1024} KB",
                            badge = badge,
                            tag = "FileCard_${entry.name}",
                            onClick = {
                                if (entry.isDirectory) {
                                    controller.openDirectory(entry)
                                } else {
                                    onPlayEntry(entry)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}
