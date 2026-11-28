package com.xiongzhipeng.enchron.medialibrary

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Divider
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.design.windows.Sheet
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronExpandableSearchField
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronTwinNavCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.EnchronViewModeControl
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import java.net.URI

private enum class SourceDialogKind {
    NONE,
    SMB,
    WEBDAV,
    LOCAL_FOLDER,
    NEW_LIBRARY_FOLDER
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FilesBrowserScreen(
    controller: FilesBrowsingController,
    onPlayEntry: (MediaFileEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsState()
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var isGridMode by rememberSaveable { mutableStateOf(true) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var multiSelectMode by rememberSaveable { mutableStateOf(false) }
    var selectedEntryIds by remember { mutableStateOf(emptySet<String>()) }
    var sidebarDeleteMode by rememberSaveable { mutableStateOf(false) }
    var selectedSourceIds by remember { mutableStateOf(emptySet<String>()) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showManageMenu by remember { mutableStateOf(false) }
    var showSidebarMenu by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var contextMenuEntryId by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<MediaFileEntry?>(null) }
    var activeDialog by rememberSaveable { mutableStateOf(SourceDialogKind.NONE) }

    val selectedSource = state.sources.firstOrNull { it.id == state.selectedSourceId }
    val isRemoteSource = selectedSource != null && selectedSource.kind != FileSourceKind.LOCAL_FOLDER
    val hasRemovableRemoteSources = state.sources.any { it.kind != FileSourceKind.LOCAL_FOLDER }

    val filteredEntries = remember(state.entries, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) state.entries else state.entries.filter { it.name.contains(q, ignoreCase = true) }
    }

    EnchronSidebarSplitLayout(
        sidebarVisible = sidebarVisible,
        modifier = modifier.semantics { testTag = "FilesBrowserScreen" },
        sidebar = {
            Column(modifier = Modifier.fillMaxSize()) {
                SideNavigation(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .semantics { testTag = "FilesSourceSidebar" },
                    header = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = DesignTokens.Spacing.xs,
                                    top = DesignTokens.Spacing.xl,
                                    bottom = DesignTokens.Spacing.md
                                ),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "MEDIA LIBRARY",
                                style = PicoTheme.typography.labelLarge,
                                color = EnchronVibrant.secondaryText,
                                maxLines = 1
                            )
                            Box {
                                EnchronCircleIconButton(
                                    icon = EnchronIcons.More,
                                    contentDescription = "Source Options",
                                    onClick = { showSidebarMenu = true }
                                )
                                if (showSidebarMenu) {
                                    Menu(
                                        onDismissRequest = { showSidebarMenu = false },
                                        positionProvider = rememberMenuPositionProvider(
                                            horizontalPlacement = HorizontalPlacement.alignEnd(),
                                            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                                        )
                                    ) {
                                        MenuItem(
                                            title = { Text(text = "Refresh") },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.Refresh, contentDescription = null) },
                                            onClick = {
                                                showSidebarMenu = false
                                                controller.refreshCurrentLocation()
                                            }
                                        )
                                        MenuItem(
                                            title = { Text(text = "Delete") },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
                                            modifier = Modifier.alpha(if (hasRemovableRemoteSources) 1f else DesignTokens.Surface.disabledIconOpacity),
                                            onClick = {
                                                if (hasRemovableRemoteSources) {
                                                    showSidebarMenu = false
                                                    sidebarDeleteMode = true
                                                    selectedSourceIds = emptySet()
                                                }
                                            }
                                        )
                                        Divider(modifier = Modifier.fillMaxWidth())
                                        MenuItem(
                                            title = { Text(text = "WebDAV") },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.SourceWebDavOutline, contentDescription = null) },
                                            onClick = {
                                                showSidebarMenu = false
                                                activeDialog = SourceDialogKind.WEBDAV
                                            }
                                        )
                                        MenuItem(
                                            title = { Text(text = "SMB") },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.SourceSmbOutline, contentDescription = null) },
                                            onClick = {
                                                showSidebarMenu = false
                                                activeDialog = SourceDialogKind.SMB
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                    ) {
                        state.sources.forEach { src ->
                            val isRemovable = src.kind != FileSourceKind.LOCAL_FOLDER
                            val isChecked = src.id in selectedSourceIds
                            SideNavigationItem(
                                selected = !sidebarDeleteMode && src.id == state.selectedSourceId,
                                leading = {
                                    if (sidebarDeleteMode && isRemovable) {
                                        EnchronIconView(
                                            icon = if (isChecked) EnchronIcons.CheckCircleFilled else EnchronIcons.CircleOutline,
                                            contentDescription = null,
                                            tint = if (isChecked) DesignTokens.Theme.accent else EnchronVibrant.secondaryText
                                        )
                                    } else {
                                        EnchronIconView(
                                            icon = iconForSourceKind(src.kind),
                                            contentDescription = null
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .enchronGazeHighlight()
                                    .clickable {
                                        if (sidebarDeleteMode) {
                                            if (isRemovable) {
                                                selectedSourceIds = if (isChecked) {
                                                    selectedSourceIds - src.id
                                                } else {
                                                    selectedSourceIds + src.id
                                                }
                                            }
                                        } else {
                                            multiSelectMode = false
                                            selectedEntryIds = emptySet()
                                            controller.selectSource(src.id)
                                        }
                                    }
                                    .semantics { testTag = "SourceRow_${src.id}" }
                            ) {
                                Text(
                                    text = src.displayName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                if (sidebarDeleteMode) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(DesignTokens.Stroke.subtle)
                            .background(DesignTokens.Surface.detailLightDivider)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                horizontal = DesignTokens.SourceSidebar.listPaddingH,
                                vertical = DesignTokens.Spacing.sm
                            ),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${selectedSourceIds.size} selected",
                            style = PicoTheme.typography.labelLarge,
                            color = EnchronVibrant.secondaryText
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                            EnchronCircleIconButton(
                                icon = EnchronIcons.Delete,
                                contentDescription = "Delete Selected Sources",
                                enabled = selectedSourceIds.isNotEmpty(),
                                onClick = {
                                    controller.removeSources(selectedSourceIds)
                                    selectedSourceIds = emptySet()
                                    sidebarDeleteMode = false
                                }
                            )
                            EnchronCircleIconButton(
                                icon = EnchronIcons.Check,
                                contentDescription = "Done",
                                selected = true,
                                onClick = {
                                    selectedSourceIds = emptySet()
                                    sidebarDeleteMode = false
                                }
                            )
                        }
                    }
                }
            }
        },
        content = {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .enchronContentPane()
            ) {
                TitleBar(
                    leadingActions = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            EnchronCircleIconButton(
                                icon = if (sidebarVisible) EnchronIcons.SidebarVisible else EnchronIcons.SidebarHidden,
                                contentDescription = "Toggle Sidebar",
                                onClick = { sidebarVisible = !sidebarVisible }
                            )
                            EnchronTwinNavCapsule(
                                canGoBack = state.canNavigateBack,
                                canGoForward = state.canNavigateForward,
                                onBack = {
                                    selectedEntryIds = emptySet()
                                    controller.navigateUp()
                                },
                                onForward = {
                                    selectedEntryIds = emptySet()
                                    controller.navigateForward()
                                }
                            )
                        }
                    },
                    title = {
                        Text(
                            text = state.currentLocation?.title ?: "Local Files",
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailingActions = {
                        if (multiSelectMode) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${selectedEntryIds.size} selected",
                                    style = PicoTheme.typography.titleSmall,
                                    color = EnchronVibrant.headlineText
                                )
                                Button(
                                    enabled = selectedEntryIds.isNotEmpty(),
                                    onClick = { showDeleteConfirm = true },
                                    size = ButtonDefaults.Small,
                                    colors = EnchronButtonStyles.destructive()
                                ) {
                                    Text(text = "Delete")
                                }
                                Button(
                                    onClick = {
                                        multiSelectMode = false
                                        selectedEntryIds = emptySet()
                                    },
                                    size = ButtonDefaults.Small,
                                    colors = EnchronButtonStyles.accent()
                                ) {
                                    Text(text = "Done")
                                }
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                EnchronViewModeControl(
                                    isGridMode = isGridMode,
                                    onModeChange = { isGridMode = it }
                                )
                                Box {
                                    EnchronCircleIconButton(
                                        icon = EnchronIcons.Sort,
                                        contentDescription = "Sort",
                                        onClick = { showSortMenu = true }
                                    )
                                    if (showSortMenu) {
                                        Menu(
                                            onDismissRequest = { showSortMenu = false },
                                            positionProvider = rememberMenuPositionProvider(
                                                horizontalPlacement = HorizontalPlacement.alignEnd(),
                                                verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                                            )
                                        ) {
                                            state.availableSortKeys.forEach { key ->
                                                MenuItem(
                                                    title = { Text(text = sortKeyLabel(key)) },
                                                    trailingIcon = if (state.sortKey == key) {
                                                        { EnchronIconView(icon = EnchronIcons.Check, contentDescription = null) }
                                                    } else null,
                                                    onClick = {
                                                        showSortMenu = false
                                                        controller.setSort(key, state.sortAscending)
                                                    }
                                                )
                                            }
                                            Divider(modifier = Modifier.fillMaxWidth())
                                            MenuItem(
                                                title = { Text(text = "Ascending") },
                                                trailingIcon = if (state.sortAscending) {
                                                    { EnchronIconView(icon = EnchronIcons.Check, contentDescription = null) }
                                                } else null,
                                                onClick = {
                                                    showSortMenu = false
                                                    controller.setSort(state.sortKey, true)
                                                }
                                            )
                                            MenuItem(
                                                title = { Text(text = "Descending") },
                                                trailingIcon = if (!state.sortAscending) {
                                                    { EnchronIconView(icon = EnchronIcons.Check, contentDescription = null) }
                                                } else null,
                                                onClick = {
                                                    showSortMenu = false
                                                    controller.setSort(state.sortKey, false)
                                                }
                                            )
                                        }
                                    }
                                }
                                Box {
                                    EnchronCircleIconButton(
                                        icon = EnchronIcons.More,
                                        contentDescription = "Manage",
                                        enabled = !isRemoteSource,
                                        onClick = { showManageMenu = true }
                                    )
                                    if (showManageMenu) {
                                        Menu(
                                            onDismissRequest = { showManageMenu = false },
                                            positionProvider = rememberMenuPositionProvider(
                                                horizontalPlacement = HorizontalPlacement.alignEnd(),
                                                verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                                            )
                                        ) {
                                            MenuItem(
                                                title = { Text(text = "Add Files") },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.Add, contentDescription = null) },
                                                onClick = {
                                                    showManageMenu = false
                                                    activeDialog = SourceDialogKind.LOCAL_FOLDER
                                                }
                                            )
                                            MenuItem(
                                                title = { Text(text = "Add Folder") },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.FolderAdd, contentDescription = null) },
                                                onClick = {
                                                    showManageMenu = false
                                                    activeDialog = SourceDialogKind.LOCAL_FOLDER
                                                }
                                            )
                                            Divider(modifier = Modifier.fillMaxWidth())
                                            MenuItem(
                                                title = { Text(text = "New Library Folder") },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.Folder, contentDescription = null) },
                                                onClick = {
                                                    showManageMenu = false
                                                    activeDialog = SourceDialogKind.NEW_LIBRARY_FOLDER
                                                }
                                            )
                                            Divider(modifier = Modifier.fillMaxWidth())
                                            MenuItem(
                                                title = { Text(text = "Select Multiple") },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.SelectCircle, contentDescription = null) },
                                                modifier = Modifier.alpha(if (filteredEntries.isNotEmpty()) 1f else DesignTokens.Surface.disabledIconOpacity),
                                                onClick = {
                                                    if (filteredEntries.isNotEmpty()) {
                                                        showManageMenu = false
                                                        multiSelectMode = true
                                                        selectedEntryIds = emptySet()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                                EnchronExpandableSearchField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = "Search",
                                    tag = "FilesSearchField"
                                )
                            }
                        }
                    },
                    titleAlignment = TitleAlignment.Center
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = DesignTokens.Spacing.xl, vertical = DesignTokens.Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
                ) {
                    if (!state.errorMessage.isNullOrBlank()) {
                        EnchronStatusBanner(
                            title = "Source error",
                            detail = state.errorMessage.orEmpty(),
                            isError = true,
                            tag = "FilesErrorBanner"
                        )
                    }

                    if (filteredEntries.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Text(
                                text = "${filteredEntries.size} items",
                                style = PicoTheme.typography.labelMedium,
                                color = EnchronVibrant.secondaryText
                            )
                        }
                    }

                    LevelContent(
                        levelKey = state.currentLocation?.path ?: "root",
                        isReady = !state.isLoading,
                        modifier = Modifier.weight(1f)
                    ) {
                        when {
                            state.sources.isEmpty() -> {
                                EnchronEmptyState(
                                    icon = EnchronIcons.FolderAdd,
                                    title = "No Media Sources",
                                    description = "Add a local folder, SMB share, or WebDAV server to browse and play videos.",
                                    actionLabel = "Add Folder",
                                    onAction = { activeDialog = SourceDialogKind.LOCAL_FOLDER }
                                )
                            }
                            filteredEntries.isEmpty() -> {
                                EnchronEmptyState(
                                    icon = EnchronIcons.Folder,
                                    title = if (searchQuery.isNotBlank()) "No Matching Files" else "Empty Folder",
                                    description = if (searchQuery.isNotBlank()) {
                                        "No items match \"$searchQuery\" in this directory."
                                    } else {
                                        "This location does not contain any files or subfolders."
                                    }
                                )
                            }
                            isGridMode -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .enchronVerticalScroll(rememberScrollState())
                                ) {
                                    FlowGridLayout(
                                        modifier = Modifier.fillMaxWidth(),
                                        minItemWidth = DesignTokens.Card.gridMin
                                    ) {
                                        filteredEntries.forEach { entry ->
                                            val isSelected = entry.id in selectedEntryIds
                                            Box {
                                                EnchronMediaCard(
                                                    title = entry.name,
                                                    subtitle = null,
                                                    badge = if (entry.isBluRayDisc) "BDMV" else null,
                                                    badgeAlwaysVisible = false,
                                                    hoverMetaLeading = if (entry.isDirectory) "Folder" else entryBadge(entry),
                                                    hoverMetaTrailing = if (entry.isDirectory) null else formatFileSize(entry.sizeBytes),
                                                    fallbackIcon = if (entry.isDirectory) EnchronIcons.Folder else EnchronIcons.VideoFile,
                                                    selected = isSelected,
                                                    multiSelectMode = multiSelectMode,
                                                    cardWidth = DesignTokens.Card.gridMin,
                                                    cardHeight = DesignTokens.Card.thumbnailHeight,
                                                    tag = "FileCard_${entry.name}",
                                                    onClick = {
                                                        if (multiSelectMode) {
                                                            selectedEntryIds = if (isSelected) {
                                                                selectedEntryIds - entry.id
                                                            } else {
                                                                selectedEntryIds + entry.id
                                                            }
                                                        } else if (entry.isDirectory) {
                                                            controller.openDirectory(entry)
                                                        } else {
                                                            onPlayEntry(entry)
                                                        }
                                                    },
                                                    onLongClick = {
                                                        if (!multiSelectMode) {
                                                            contextMenuEntryId = entry.id
                                                        }
                                                    }
                                                )
                                                if (contextMenuEntryId == entry.id) {
                                                    EntryContextMenu(
                                                        entry = entry,
                                                        isRemote = isRemoteSource,
                                                        onDismiss = { contextMenuEntryId = null },
                                                        onRename = {
                                                            contextMenuEntryId = null
                                                            renameTarget = entry
                                                        },
                                                        onRemove = {
                                                            contextMenuEntryId = null
                                                            controller.removeLocalEntries(listOf(entry))
                                                        },
                                                        onAddToLibrary = {
                                                            contextMenuEntryId = null
                                                            controller.addRemoteEntryToLibrary(entry)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(DesignTokens.Spacing.xl))
                                }
                            }
                            else -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .enchronVerticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                                ) {
                                    filteredEntries.forEach { entry ->
                                        val isSelected = entry.id in selectedEntryIds
                                        Box {
                                            ListItem(
                                                headlineContent = {
                                                    Text(
                                                        text = entry.name,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                },
                                                supportingContent = {
                                                    Text(
                                                        text = if (entry.isDirectory) {
                                                            "Folder"
                                                        } else {
                                                            "${entryBadge(entry)} · ${formatFileSize(entry.sizeBytes)}"
                                                        }
                                                    )
                                                },
                                                leadingContent = {
                                                    EnchronIconView(
                                                        icon = if (entry.isDirectory) EnchronIcons.Folder else EnchronIcons.VideoFile,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
                                                    )
                                                },
                                                trailingContent = {
                                                    if (multiSelectMode && isSelected) {
                                                        EnchronIconView(
                                                            icon = EnchronIcons.CheckCircleFilled,
                                                            contentDescription = "Selected",
                                                            tint = DesignTokens.Theme.accent,
                                                            modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
                                                        )
                                                    } else if (multiSelectMode) {
                                                        EnchronIconView(
                                                            icon = EnchronIcons.CircleOutline,
                                                            contentDescription = "Unselected",
                                                            tint = EnchronVibrant.secondaryText,
                                                            modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
                                                        )
                                                    } else if (entry.isDirectory) {
                                                        EnchronIconView(
                                                            icon = EnchronIcons.ChevronRight,
                                                            contentDescription = null,
                                                            modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                                        )
                                                    }
                                                },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .enchronGazeHighlight()
                                                    .combinedClickable(
                                                        onClick = {
                                                            if (multiSelectMode) {
                                                                selectedEntryIds = if (isSelected) {
                                                                    selectedEntryIds - entry.id
                                                                } else {
                                                                    selectedEntryIds + entry.id
                                                                }
                                                            } else if (entry.isDirectory) {
                                                                controller.openDirectory(entry)
                                                            } else {
                                                                onPlayEntry(entry)
                                                            }
                                                        },
                                                        onLongClick = {
                                                            if (!multiSelectMode) {
                                                                contextMenuEntryId = entry.id
                                                            }
                                                        }
                                                    )
                                                    .semantics { testTag = "FileCard_${entry.name}" }
                                            )
                                            if (contextMenuEntryId == entry.id) {
                                                EntryContextMenu(
                                                    entry = entry,
                                                    isRemote = isRemoteSource,
                                                    onDismiss = { contextMenuEntryId = null },
                                                    onRename = {
                                                        contextMenuEntryId = null
                                                        renameTarget = entry
                                                    },
                                                    onRemove = {
                                                        contextMenuEntryId = null
                                                        controller.removeLocalEntries(listOf(entry))
                                                    },
                                                    onAddToLibrary = {
                                                        contextMenuEntryId = null
                                                        controller.addRemoteEntryToLibrary(entry)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(DesignTokens.Spacing.xl))
                                }
                            }
                        }
                    }
                }
            }
        }
    )

    when (activeDialog) {
        SourceDialogKind.SMB -> AddSmbSourceSheet(
            onDismiss = { activeDialog = SourceDialogKind.NONE },
            onAdd = { config, password ->
                controller.addSource(config, password)
                controller.selectSource(config.id)
                activeDialog = SourceDialogKind.NONE
            }
        )
        SourceDialogKind.WEBDAV -> AddWebDavSourceSheet(
            onDismiss = { activeDialog = SourceDialogKind.NONE },
            onAdd = { config, password ->
                controller.addSource(config, password)
                controller.selectSource(config.id)
                activeDialog = SourceDialogKind.NONE
            }
        )
        SourceDialogKind.LOCAL_FOLDER -> AddLocalFolderSheet(
            onDismiss = { activeDialog = SourceDialogKind.NONE },
            onAdd = { config ->
                controller.addSource(config)
                controller.selectSource(config.id)
                activeDialog = SourceDialogKind.NONE
            }
        )
        SourceDialogKind.NEW_LIBRARY_FOLDER -> NewLibraryFolderDialog(
            onDismiss = { activeDialog = SourceDialogKind.NONE },
            onCreate = { name ->
                controller.createLocalSubfolder(name)
                activeDialog = SourceDialogKind.NONE
            }
        )
        SourceDialogKind.NONE -> Unit
    }

    renameTarget?.let { target ->
        RenameEntryDialog(
            initialName = target.name,
            onDismiss = { renameTarget = null },
            onRename = { newName ->
                controller.renameLocalEntry(target, newName)
                renameTarget = null
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = {
                Text(
                    text = "Remove from Library?",
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Text(
                    text = "Remove ${selectedEntryIds.size} selected item(s) from this library folder?",
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
                ) {
                    Button(
                        onClick = { showDeleteConfirm = false },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = "Cancel")
                    }
                    Button(
                        onClick = {
                            val targets = state.entries.filter { it.id in selectedEntryIds }
                            controller.removeLocalEntries(targets)
                            selectedEntryIds = emptySet()
                            multiSelectMode = false
                            showDeleteConfirm = false
                        },
                        colors = EnchronButtonStyles.destructive()
                    ) {
                        Text(text = "Delete")
                    }
                }
            }
        )
    }
}

@Composable
private fun EntryContextMenu(
    entry: MediaFileEntry,
    isRemote: Boolean,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onAddToLibrary: () -> Unit
) {
    Menu(
        onDismissRequest = onDismiss,
        positionProvider = rememberMenuPositionProvider(
            horizontalPlacement = HorizontalPlacement.alignStart(),
            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
        )
    ) {
        if (isRemote) {
            MenuItem(
                title = { Text(text = "Add to Media Library") },
                leadingIcon = { EnchronIconView(icon = EnchronIcons.Add, contentDescription = null) },
                onClick = onAddToLibrary
            )
        } else {
            if (entry.isDirectory) {
                MenuItem(
                    title = { Text(text = "Rename") },
                    leadingIcon = { EnchronIconView(icon = EnchronIcons.Sliders, contentDescription = null) },
                    onClick = onRename
                )
            }
            MenuItem(
                title = { Text(text = "Remove from Library") },
                leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
                onClick = onRemove
            )
        }
    }
}

@Composable
private fun NewLibraryFolderDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var folderName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "New Library Folder",
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            TextField(
                value = folderName,
                onValueChange = { folderName = it },
                placeholder = { Text(text = "Folder name") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "Cancel")
                }
                Button(
                    enabled = folderName.isNotBlank(),
                    onClick = { onCreate(folderName.trim()) },
                    colors = EnchronButtonStyles.accent()
                ) {
                    Text(text = "Create")
                }
            }
        }
    )
}

@Composable
private fun RenameEntryDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Rename",
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            TextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text(text = "New name") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "Cancel")
                }
                Button(
                    enabled = name.isNotBlank() && name.trim() != initialName,
                    onClick = { onRename(name.trim()) },
                    colors = EnchronButtonStyles.accent()
                ) {
                    Text(text = "Rename")
                }
            }
        }
    )
}

@Composable
private fun AddSmbSourceSheet(
    onDismiss: () -> Unit,
    onAdd: (FileSourceConfig, String?) -> Unit
) {
    var displayName by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var connectAsGuest by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = "Connect to SMB") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "Cancel")
                }
                Button(
                    enabled = address.trim().isNotEmpty(),
                    onClick = {
                        val raw = address.trim().removePrefix("smb://").removePrefix("//")
                        val hostPart = raw.substringBefore('/').substringBefore(':')
                        val portPart = raw.substringBefore('/').substringAfter(':', "").toIntOrNull() ?: 445
                        val afterHost = raw.substringAfter('/', "")
                        val sharePart = afterHost.substringBefore('/').ifBlank { "Media" }
                        val rootPart = afterHost.substringAfter('/', "")
                        val label = displayName.trim().ifBlank { "$hostPart/$sharePart" }
                        val id = "smb_${hostPart}_${sharePart}".replace(Regex("[^A-Za-z0-9_-]"), "_")
                        onAdd(
                            FileSourceConfig(
                                id = id,
                                kind = FileSourceKind.SMB,
                                displayName = label,
                                scheme = "smb",
                                host = hostPart,
                                port = portPart,
                                rootPath = rootPart,
                                shareName = sharePart,
                                username = if (connectAsGuest) "" else username.trim()
                            ),
                            if (connectAsGuest) null else password.takeIf { it.isNotEmpty() }
                        )
                    }
                ) {
                    Text(text = "Connect")
                }
            }
        }
    ) {
        Column(
            modifier = Modifier.width(DesignTokens.Window.sheetWidth),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            TextField(
                value = displayName,
                onValueChange = { displayName = it },
                placeholder = { Text(text = "Display Name (Optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = address,
                onValueChange = { address = it },
                placeholder = { Text(text = "Address (e.g. smb://server.local/Media)") },
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = DesignTokens.Spacing.xxs),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Connect as Guest",
                    style = PicoTheme.typography.bodyLarge,
                    color = EnchronVibrant.primaryText
                )
                Switch(
                    checked = connectAsGuest,
                    onCheckedChange = { connectAsGuest = it }
                )
            }
            if (!connectAsGuest) {
                TextField(
                    value = username,
                    onValueChange = { username = it },
                    placeholder = { Text(text = "Username") },
                    modifier = Modifier.fillMaxWidth()
                )
                TextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = { Text(text = "Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun AddWebDavSourceSheet(
    onDismiss: () -> Unit,
    onAdd: (FileSourceConfig, String?) -> Unit
) {
    var displayName by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = "Connect to WebDAV") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "Cancel")
                }
                Button(
                    enabled = baseUrl.trim().isNotEmpty(),
                    onClick = {
                        val trimmed = baseUrl.trim()
                        val normalized = if (trimmed.contains("://")) trimmed else "https://$trimmed"
                        val parsed = runCatching { URI(normalized) }.getOrNull()
                        val scheme = parsed?.scheme?.ifBlank { "https" } ?: "https"
                        val host = parsed?.host.orEmpty()
                        val port = parsed?.port?.takeIf { it > 0 } ?: if (scheme == "https") 443 else 80
                        val rootPath = parsed?.path?.ifBlank { "/" } ?: "/"
                        if (host.isNotBlank()) {
                            val label = displayName.trim().ifBlank { host }
                            val id = "webdav_${host}_${port}".replace(Regex("[^A-Za-z0-9_-]"), "_")
                            onAdd(
                                FileSourceConfig(
                                    id = id,
                                    kind = FileSourceKind.WEBDAV,
                                    displayName = label,
                                    scheme = scheme,
                                    host = host,
                                    port = port,
                                    rootPath = rootPath,
                                    username = username.trim()
                                ),
                                password.takeIf { it.isNotEmpty() }
                            )
                        }
                    }
                ) {
                    Text(text = "Connect")
                }
            }
        }
    ) {
        Column(
            modifier = Modifier.width(DesignTokens.Window.sheetWidth),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            TextField(
                value = displayName,
                onValueChange = { displayName = it },
                placeholder = { Text(text = "Display Name (Optional)") },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                placeholder = { Text(text = "Address (e.g. https://server.local/dav)") },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = username,
                onValueChange = { username = it },
                placeholder = { Text(text = "Username") },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = password,
                onValueChange = { password = it },
                placeholder = { Text(text = "Password") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun AddLocalFolderSheet(
    onDismiss: () -> Unit,
    onAdd: (FileSourceConfig) -> Unit
) {
    var folderPath by remember { mutableStateOf("/sdcard/Movies") }
    var displayName by remember { mutableStateOf("Local Files") }

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = "Add Folder") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "Cancel")
                }
                Button(
                    enabled = folderPath.isNotBlank(),
                    onClick = {
                        val trimmedPath = folderPath.trim()
                        val label = displayName.trim().ifBlank { trimmedPath.substringAfterLast('/').ifBlank { "Local Files" } }
                        val id = "local_${trimmedPath.hashCode().toUInt()}"
                        onAdd(
                            FileSourceConfig(
                                id = id,
                                kind = FileSourceKind.LOCAL_FOLDER,
                                displayName = label,
                                scheme = "file",
                                rootPath = trimmedPath
                            )
                        )
                    }
                ) {
                    Text(text = "Add")
                }
            }
        }
    ) {
        Column(
            modifier = Modifier.width(DesignTokens.Window.sheetWidth),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            TextField(
                value = folderPath,
                onValueChange = { folderPath = it },
                placeholder = { Text(text = "/sdcard/Movies") },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = displayName,
                onValueChange = { displayName = it },
                placeholder = { Text(text = "Display Name") },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun iconForSourceKind(kind: FileSourceKind): EnchronIcon {
    return when (kind) {
        FileSourceKind.LOCAL_FOLDER -> EnchronIcons.SourceLocal
        FileSourceKind.SMB -> EnchronIcons.SourceSmb
        FileSourceKind.WEBDAV -> EnchronIcons.SourceWebDav
    }
}

private fun sortKeyLabel(key: FileSortKey): String {
    return when (key) {
        FileSortKey.NAME -> "Name"
        FileSortKey.DATE_MODIFIED -> "Date Modified"
        FileSortKey.SIZE -> "Size"
    }
}

private fun entryBadge(entry: MediaFileEntry): String {
    return when {
        entry.isBluRayDisc -> "BDMV"
        entry.isDirectory -> "DIR"
        else -> entry.extension.uppercase().ifBlank { "FILE" }
    }
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}
