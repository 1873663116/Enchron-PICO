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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
import com.pico.spatial.ui.design.windows.Sheet
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronExpandableSearchField
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronMenuItem
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronSwipeToDeleteRow
import com.xiongzhipeng.enchron.designsystem.EnchronTwinNavCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.EnchronViewModeControl
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.LocalArtworkStore
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

private sealed interface FilesOverlay {
    data object None : FilesOverlay
    data object Smb : FilesOverlay
    data object WebDav : FilesOverlay
}

private const val LIBRARY_ROOT_LEVEL_KEY = "library-root"
private const val SKIPPED_DOCUMENTS_MESSAGE = "Some picked documents cannot be read."

fun mediaThumbnailArtworkKey(mediaId: String): String = "media-thumb::$mediaId"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FilesBrowserScreen(
    controller: FilesBrowsingController,
    libraryController: LibraryController,
    onPlayEntry: suspend (MediaFileEntry, List<MediaFileEntry>) -> String?,
    viewingProgressByMediaId: Map<String, Float> = emptyMap(),
    artworkRevision: Long = 0L,
    modifier: Modifier = Modifier
) {
    val state by controller.state.collectAsState()
    val libraryState by libraryController.state.collectAsState()
    val artworkStore = LocalArtworkStore.current
    val scope = rememberCoroutineScope()
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var isGridMode by rememberSaveable { mutableStateOf(true) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sidebarDeleteMode by rememberSaveable { mutableStateOf(false) }
    var selectedSourceIds by remember { mutableStateOf(emptySet<String>()) }
    var expandedSwipeSourceId by remember { mutableStateOf<String?>(null) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showManageMenu by remember { mutableStateOf(false) }
    var showSidebarMenu by remember { mutableStateOf(false) }
    var showNewLibraryFolder by remember { mutableStateOf(false) }
    var showDeleteSelectionConfirmation by remember { mutableStateOf(false) }
    var libraryRenameTarget by remember { mutableStateOf<LibraryFolder?>(null) }
    var libraryFolderRemoveTarget by remember { mutableStateOf<LibraryFolder?>(null) }
    var contextMenuEntryId by remember { mutableStateOf<String?>(null) }
    var activeSurface by remember { mutableStateOf<FilesOverlay>(FilesOverlay.None) }

    val libraryMode = libraryState.libraryMode
    val hasRemovableRemoteSources = state.sources.any { it.kind != FileSourceKind.LOCAL_FOLDER }
    val deleteSources: (Set<String>) -> Unit = { ids ->
        val removableIds = ids.filter { id ->
            state.sources.any { it.id == id && it.kind != FileSourceKind.LOCAL_FOLDER }
        }.toSet()
        if (removableIds.isNotEmpty()) {
            if (expandedSwipeSourceId in removableIds) {
                expandedSwipeSourceId = null
            }
            val deletingSelected = !libraryMode && state.selectedSourceId in removableIds
            controller.removeSources(removableIds)
            if (deletingSelected) {
                libraryController.enterLibrary()
                libraryController.navigateToRoot()
            }
        }
    }
    val context = LocalContext.current
    val resolver = context.contentResolver
    val activity = remember(context) { DocumentPicker.findActivity(context) }

    val pickDocuments: () -> Unit = {
        val opened = activity != null && DocumentPicker.openDocuments(activity) { uris ->
            scope.launch {
                val references = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri -> SafDocuments.importDocument(resolver, uri) }
                }
                if (references.isNotEmpty()) libraryController.addDocuments(references)
                if (references.size < uris.size) {
                    libraryController.reportError(SKIPPED_DOCUMENTS_MESSAGE)
                }
            }
        }
        if (!opened) reportPickerUnavailable(libraryController)
    }
    val pickFolder: () -> Unit = {
        val opened = activity != null && DocumentPicker.openTree(activity) { treeUri ->
            if (treeUri != null) {
                scope.launch {
                    val scan = withContext(Dispatchers.IO) { SafDocuments.importTree(resolver, treeUri) }
                    if (scan == null) {
                        libraryController.reportError(SafDocuments.TREE_UNREADABLE_MESSAGE)
                    } else {
                        libraryController.importDirectory(scan)
                    }
                }
            }
        }
        if (!opened) reportPickerUnavailable(libraryController)
    }
    val playMediaEntry: (MediaFileEntry, List<MediaFileEntry>) -> Unit = { entry, siblings ->
        scope.launch {
            val failure = onPlayEntry(entry, siblings)
            if (failure != null) {
                if (libraryMode) libraryController.reportError(failure) else controller.reportError(failure)
            }
        }
    }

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
                                text = stringResource(R.string.str_media_library_3b414f).uppercase(),
                                style = PicoTheme.typography.labelLarge,
                                color = EnchronVibrant.secondaryText,
                                maxLines = 1
                            )
                            Box {
                                EnchronCircleIconButton(
                                    icon = EnchronIcons.More,
                                    contentDescription = stringResource(R.string.str_more_source_actions_f3b507),
                                    tag = "SidebarMoreActionsButton",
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
                                        if (!libraryMode) {
                                            MenuItem(
                                                title = { Text(text = stringResource(R.string.str_refresh_0e9161)) },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.Refresh, contentDescription = null) },
                                                onClick = {
                                                    showSidebarMenu = false
                                                    controller.refreshCurrentLocation()
                                                }
                                            )
                                        }
                                        MenuItem(
                                            title = { Text(text = stringResource(R.string.str_delete_e2d0a5)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
                                            modifier = Modifier.alpha(if (hasRemovableRemoteSources) 1f else DesignTokens.Surface.disabledIconOpacity),
                                            onClick = {
                                                if (hasRemovableRemoteSources) {
                                                    showSidebarMenu = false
                                                    expandedSwipeSourceId = null
                                                    sidebarDeleteMode = true
                                                    selectedSourceIds = emptySet()
                                                }
                                            }
                                        )
                                        Divider(modifier = Modifier.fillMaxWidth())
                                        MenuItem(
                                            title = { Text(text = stringResource(R.string.pico_webdav)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.SourceWebDavOutline, contentDescription = null) },
                                            onClick = {
                                                showSidebarMenu = false
                                                activeSurface = FilesOverlay.WebDav
                                            }
                                        )
                                        MenuItem(
                                            title = { Text(text = stringResource(R.string.pico_smb)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.SourceSmbOutline, contentDescription = null) },
                                            onClick = {
                                                showSidebarMenu = false
                                                activeSurface = FilesOverlay.Smb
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
                        SideNavigationItem(
                            selected = !sidebarDeleteMode && libraryMode,
                            leading = {
                                EnchronIconView(
                                    icon = EnchronIcons.LibraryStackFilled,
                                    contentDescription = null
                                )
                            },
                            modifier = Modifier
                                .enchronGazeHighlight()
                                .clickable {
                                    expandedSwipeSourceId = null
                                    if (sidebarDeleteMode) {
                                        selectedSourceIds = emptySet()
                                        sidebarDeleteMode = false
                                    } else {
                                        libraryController.enterLibrary()
                                    }
                                }
                                .semantics { testTag = "LibraryRow" }
                        ) {
                            Text(
                                text = stringResource(R.string.pico_library),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        state.sources.forEach { src ->
                            val isRemovable = src.kind != FileSourceKind.LOCAL_FOLDER
                            val isChecked = src.id in selectedSourceIds
                            val isSwipeExpanded = expandedSwipeSourceId == src.id
                            EnchronSwipeToDeleteRow(
                                enabled = isRemovable && !sidebarDeleteMode,
                                isExpanded = isSwipeExpanded,
                                deleteContentDescription = stringResource(R.string.str_delete_93bca9, src.displayName),
                                deleteTag = "SourceRowDelete_${src.id}",
                                onSwipeBegan = {
                                    if (expandedSwipeSourceId != null && expandedSwipeSourceId != src.id) {
                                        expandedSwipeSourceId = null
                                    }
                                },
                                onExpandedChange = { expanded ->
                                    expandedSwipeSourceId = if (expanded) {
                                        src.id
                                    } else if (expandedSwipeSourceId == src.id) {
                                        null
                                    } else {
                                        expandedSwipeSourceId
                                    }
                                },
                                onDelete = { deleteSources(setOf(src.id)) }
                            ) {
                                SideNavigationItem(
                                    selected = !sidebarDeleteMode && !libraryMode && src.id == state.selectedSourceId,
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
                                        .fillMaxWidth()
                                        .enchronGazeHighlight(enabled = !isSwipeExpanded)
                                        .clickable {
                                            if (isSwipeExpanded) {
                                                expandedSwipeSourceId = null
                                            } else if (sidebarDeleteMode) {
                                                if (isRemovable) {
                                                    selectedSourceIds = if (isChecked) {
                                                        selectedSourceIds - src.id
                                                    } else {
                                                        selectedSourceIds + src.id
                                                    }
                                                }
                                            } else {
                                                expandedSwipeSourceId = null
                                                libraryController.exitLibrary()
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
                            text = pluralStringResource(
                                R.plurals.str_lld_selected_7aeb34,
                                selectedSourceIds.size,
                                selectedSourceIds.size
                            ),
                            style = PicoTheme.typography.labelLarge,
                            color = EnchronVibrant.secondaryText
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                            EnchronCircleIconButton(
                                icon = EnchronIcons.Delete,
                                contentDescription = stringResource(R.string.str_delete_selected_sources_03b358),
                                enabled = selectedSourceIds.isNotEmpty(),
                                onClick = {
                                    deleteSources(selectedSourceIds)
                                    selectedSourceIds = emptySet()
                                    sidebarDeleteMode = false
                                }
                            )
                            EnchronCircleIconButton(
                                icon = EnchronIcons.Check,
                                contentDescription = stringResource(R.string.str_done_11a676),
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
                                contentDescription = stringResource(R.string.pico_toggle_sidebar),
                                tag = "FilesSidebarToggleButton",
                                onClick = { sidebarVisible = !sidebarVisible }
                            )
                            EnchronTwinNavCapsule(
                                canGoBack = if (libraryMode) libraryState.canGoBack else state.canNavigateBack,
                                canGoForward = if (libraryMode) libraryState.canGoForward else state.canNavigateForward,
                                onBack = {
                                    if (libraryMode) {
                                        libraryController.navigateUp()
                                    } else {
                                        controller.navigateUp()
                                    }
                                },
                                onForward = {
                                    if (libraryMode) {
                                        libraryController.navigateForward()
                                    } else {
                                        controller.navigateForward()
                                    }
                                }
                            )
                        }
                    },
                    title = {
                        if (libraryMode && libraryState.isSelecting) {
                            LibrarySelectionHeader(
                                count = libraryState.selectedReferences.size,
                                onCancel = {
                                    showDeleteSelectionConfirmation = false
                                    libraryController.cancelReferenceSelection()
                                },
                                onDelete = { showDeleteSelectionConfirmation = true }
                            )
                        } else {
                            Text(
                                text = if (libraryMode) {
                                    libraryState.title
                                } else {
                                    state.currentLocation?.title ?: stringResource(R.string.str_local_files_024e95)
                                },
                                style = PicoTheme.typography.titleLarge,
                                color = EnchronVibrant.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    trailingActions = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            EnchronViewModeControl(
                                isGridMode = isGridMode,
                                onModeChange = { isGridMode = it }
                            )
                            if (!libraryMode) {
                                Box {
                                    EnchronCircleIconButton(
                                        icon = EnchronIcons.Sort,
                                        contentDescription = stringResource(R.string.str_sort_bec690),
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
                                                title = { Text(text = stringResource(R.string.str_ascending_771845)) },
                                                trailingIcon = if (state.sortAscending) {
                                                    { EnchronIconView(icon = EnchronIcons.Check, contentDescription = null) }
                                                } else null,
                                                onClick = {
                                                    showSortMenu = false
                                                    controller.setSort(state.sortKey, true)
                                                }
                                            )
                                            MenuItem(
                                                title = { Text(text = stringResource(R.string.str_descending_79479a)) },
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
                            }
                            Box {
                                EnchronCircleIconButton(
                                    icon = EnchronIcons.More,
                                    contentDescription = stringResource(R.string.str_manage_media_library_402065),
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
                                        EnchronMenuItem(
                                            title = { Text(text = stringResource(R.string.str_add_files_7e6977)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.Add, contentDescription = null) },
                                            enabled = libraryMode,
                                            onClick = {
                                                showManageMenu = false
                                                pickDocuments()
                                            }
                                        )
                                        EnchronMenuItem(
                                            title = { Text(text = stringResource(R.string.str_add_folder_e23d8e)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.FolderAdd, contentDescription = null) },
                                            enabled = libraryMode,
                                            onClick = {
                                                showManageMenu = false
                                                pickFolder()
                                            }
                                        )
                                        Divider(modifier = Modifier.fillMaxWidth())
                                        EnchronMenuItem(
                                            title = { Text(text = stringResource(R.string.str_new_library_folder_91ffb2)) },
                                            leadingIcon = { EnchronIconView(icon = EnchronIcons.FolderAdd, contentDescription = null) },
                                            enabled = libraryMode,
                                            onClick = {
                                                showManageMenu = false
                                                showNewLibraryFolder = true
                                            }
                                        )
                                        Divider(modifier = Modifier.fillMaxWidth())
                                        EnchronMenuItem(
                                            title = { Text(text = stringResource(R.string.str_select_multiple_ac78b0)) },
                                            leadingIcon = {
                                                EnchronIconView(
                                                    icon = EnchronIcons.CheckCircleFilled,
                                                    contentDescription = null
                                                )
                                            },
                                            enabled = libraryState.canSelectReferences,
                                            onClick = {
                                                showManageMenu = false
                                                libraryController.beginReferenceSelection()
                                            }
                                        )
                                    }
                                }
                            }
                            EnchronExpandableSearchField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = stringResource(R.string.str_search_49c266),
                                tag = "FilesSearchField"
                            )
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
                    val activeError = if (libraryMode) libraryState.errorMessage else state.errorMessage
                    if (!activeError.isNullOrBlank()) {
                        EnchronStatusBanner(
                            title = stringResource(
                                if (libraryMode) R.string.str_media_library_error_9e693e else R.string.pico_source_error
                            ),
                            detail = activeError,
                            isError = true,
                            tag = "FilesErrorBanner"
                        )
                    }

                    val filesLevelKey = if (libraryMode) {
                        "library:${libraryState.currentFolderId ?: LIBRARY_ROOT_LEVEL_KEY}"
                    } else {
                        "source:${state.selectedSourceId.orEmpty()}:${state.currentLocation?.path.orEmpty()}"
                    }
                    val filesLevelReady = libraryMode || (state.currentLevelHasSettled && !state.isLoading)
                    val filesLevelSnapshot = FilesLevelSnapshot(
                        libraryMode = libraryMode,
                        libraryFolders = libraryState.folders,
                        libraryReferences = libraryState.references,
                        librarySelection = libraryState.selection,
                        hasSources = state.sources.isNotEmpty(),
                        entries = filteredEntries,
                        searchQuery = searchQuery,
                        isGridMode = isGridMode,
                        viewingProgressByMediaId = viewingProgressByMediaId,
                        artworkRevision = artworkRevision
                    )

                    LevelContent(
                        levelKey = filesLevelKey,
                        data = filesLevelSnapshot,
                        isReady = filesLevelReady,
                        modifier = Modifier.weight(1f)
                    ) { _, snap ->
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
                        ) {
                            val snapDisplayedCount = snap.displayedCount
                            if (snapDisplayedCount > 0) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Text(
                                        text = pluralStringResource(
                                            R.plurals.str_lld_items_d79826,
                                            snapDisplayedCount,
                                            snapDisplayedCount
                                        ),
                                        style = PicoTheme.typography.labelMedium,
                                        color = EnchronVibrant.secondaryText
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                if (snap.libraryMode) {
                                    LibraryContent(
                                        folders = snap.libraryFolders,
                                        references = snap.libraryReferences,
                                        selection = snap.librarySelection,
                                        isGridMode = snap.isGridMode,
                                        searchQuery = snap.searchQuery,
                                        resolveArtworkUrl = { reference ->
                                            if (reference.isBluRayDisc) {
                                                null
                                            } else {
                                                val entryId = reference.asFileEntry(state.sources).id
                                                artworkStore?.fileUrlIfPresent(mediaThumbnailArtworkKey(entryId))
                                            }
                                        },
                                        resolveWatchedFraction = { reference ->
                                            if (reference.isBluRayDisc) {
                                                0f
                                            } else {
                                                val entryId = reference.asFileEntry(state.sources).id
                                                snap.viewingProgressByMediaId[entryId] ?: 0f
                                            }
                                        },
                                        artworkRevision = snap.artworkRevision,
                                        onOpenFolder = { folder -> libraryController.openFolder(folder.id) },
                                        onPlayReference = { reference, visibleReferences ->
                                            playMediaEntry(
                                                reference.asFileEntry(state.sources),
                                                visibleReferences.map { it.asFileEntry(state.sources) }
                                            )
                                        },
                                        onToggleReferenceSelection = { reference ->
                                            libraryController.toggleReferenceSelection(reference.id)
                                        },
                                        onRenameFolder = { folder -> libraryRenameTarget = folder },
                                        onRemoveFolder = { folder -> libraryFolderRemoveTarget = folder },
                                        onRemoveReference = { reference -> libraryController.removeReferences(setOf(reference.id)) },
                                        onAddFolder = { pickFolder() },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    when {
                                        !snap.hasSources -> {
                                            EnchronEmptyState(
                                                icon = EnchronIcons.FolderAdd,
                                                title = stringResource(R.string.pico_no_media_sources),
                                                description = stringResource(R.string.str_this_location_does_not_currently_expose_any_63ac4a)
                                            )
                                        }
                                        snap.entries.isEmpty() -> {
                                            EnchronEmptyState(
                                                icon = EnchronIcons.Folder,
                                                title = stringResource(
                                                    if (snap.searchQuery.isNotBlank()) R.string.pico_no_matching_files else R.string.pico_empty_folder
                                                ),
                                                description = if (snap.searchQuery.isNotBlank()) {
                                                    stringResource(R.string.str_no_folders_or_playable_videos_found_14a287)
                                                } else {
                                                    stringResource(R.string.str_this_location_does_not_currently_expose_any_63ac4a)
                                                }
                                            )
                                        }
                                        snap.isGridMode -> {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .enchronVerticalScroll(rememberScrollState())
                                            ) {
                                                FlowGridLayout(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    minItemWidth = DesignTokens.Card.gridMin
                                                ) {
                                                    snap.entries.forEach { entry ->
                                                        val cardArtworkUrl = remember(entry.id, entry.isDirectory, entry.isBluRayDisc, snap.artworkRevision, artworkStore) {
                                                            if (entry.isDirectory || entry.isBluRayDisc) {
                                                                null
                                                            } else {
                                                                artworkStore?.fileUrlIfPresent(mediaThumbnailArtworkKey(entry.id))
                                                            }
                                                        }
                                                        val cardWatchedFraction = if (entry.isDirectory || entry.isBluRayDisc) {
                                                            0f
                                                        } else {
                                                            snap.viewingProgressByMediaId[entry.id] ?: 0f
                                                        }
                                                        Box {
                                                            EnchronMediaCard(
                                                                title = entry.name,
                                                                subtitle = null,
                                                                badge = if (entry.isBluRayDisc) "BDMV" else null,
                                                                badgeAlwaysVisible = false,
                                                                artworkUrl = cardArtworkUrl,
                                                                watchedFraction = cardWatchedFraction,
                                                                hoverMetaLeading = if (entry.isDirectory) "Folder" else entryBadge(entry),
                                                                hoverMetaTrailing = if (entry.isDirectory) null else formatFileSize(entry.sizeBytes),
                                                                fallbackIcon = if (entry.isDirectory) EnchronIcons.Folder else EnchronIcons.VideoFile,
                                                                cardWidth = DesignTokens.Card.gridMin,
                                                                cardHeight = DesignTokens.Card.thumbnailHeight,
                                                                tag = "FileCard_${entry.name}",
                                                                onClick = {
                                                                    if (entry.isDirectory) {
                                                                        controller.openDirectory(entry)
                                                                    } else {
                                                                        playMediaEntry(entry, snap.entries)
                                                                    }
                                                                },
                                                                onLongClick = { contextMenuEntryId = entry.id }
                                                            )
                                                            if (contextMenuEntryId == entry.id) {
                                                                SourceEntryContextMenu(
                                                                    onDismiss = { contextMenuEntryId = null },
                                                                    onAddToLibrary = {
                                                                        contextMenuEntryId = null
                                                                        libraryController.addFile(entry.sourceId, entry.path)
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
                                                snap.entries.forEach { entry ->
                                                    Box {
                                                        val folderLabel = stringResource(R.string.pico_folder)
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
                                                                        folderLabel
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
                                                            trailingContent = if (entry.isDirectory) {
                                                                {
                                                                    EnchronIconView(
                                                                        icon = EnchronIcons.ChevronRight,
                                                                        contentDescription = null,
                                                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .enchronGazeHighlight()
                                                                .combinedClickable(
                                                                    onClick = {
                                                                        if (entry.isDirectory) {
                                                                            controller.openDirectory(entry)
                                                                        } else {
                                                                            playMediaEntry(entry, snap.entries)
                                                                        }
                                                                    },
                                                                    onLongClick = { contextMenuEntryId = entry.id }
                                                                )
                                                                .semantics { testTag = "FileCard_${entry.name}" }
                                                        )
                                                        if (contextMenuEntryId == entry.id) {
                                                            SourceEntryContextMenu(
                                                                onDismiss = { contextMenuEntryId = null },
                                                                onAddToLibrary = {
                                                                    contextMenuEntryId = null
                                                                    libraryController.addFile(entry.sourceId, entry.path)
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
                }
            }
        }
    )

    when (activeSurface) {
        FilesOverlay.Smb -> AddSmbSourceSheet(
            onDismiss = { activeSurface = FilesOverlay.None },
            onAdd = { config, password ->
                controller.addSource(
                    config = config,
                    password = password,
                    userInitiatedApproval = true,
                    select = true
                )
                libraryController.exitLibrary()
                activeSurface = FilesOverlay.None
            }
        )
        FilesOverlay.WebDav -> AddWebDavSourceSheet(
            onDismiss = { activeSurface = FilesOverlay.None },
            onAdd = { config, password ->
                controller.addSource(
                    config = config,
                    password = password,
                    userInitiatedApproval = true,
                    select = true
                )
                libraryController.exitLibrary()
                activeSurface = FilesOverlay.None
            }
        )
        FilesOverlay.None -> Unit
    }

    if (showNewLibraryFolder) {
        NewLibraryFolderDialog(
            onDismiss = { showNewLibraryFolder = false },
            onCreate = { name -> libraryController.createFolder(name) }
        )
    }

    libraryRenameTarget?.let { target ->
        var renameAttemptFailed by remember(target.id) { mutableStateOf(false) }
        RenameLibraryFolderDialog(
            initialName = target.name,
            errorMessage = if (renameAttemptFailed) libraryState.errorMessage else null,
            onDismiss = { libraryRenameTarget = null },
            onRename = { name ->
                val ok = libraryController.renameFolder(target.id, name)
                renameAttemptFailed = !ok
                ok
            }
        )
    }

    libraryFolderRemoveTarget?.let { target ->
        RemoveLibraryFolderDialog(
            folderName = target.name,
            onDismiss = { libraryFolderRemoveTarget = null },
            onConfirm = {
                libraryFolderRemoveTarget = null
                libraryController.removeFolder(target.id)
            }
        )
    }

    if (showDeleteSelectionConfirmation && libraryState.isSelecting) {
        RemoveLibraryReferencesDialog(
            count = libraryState.selectedReferences.size,
            onDismiss = { showDeleteSelectionConfirmation = false },
            onConfirm = {
                showDeleteSelectionConfirmation = false
                libraryController.deleteSelectedReferences()
            }
        )
    }
}

@Composable
private fun SourceEntryContextMenu(
    onDismiss: () -> Unit,
    onAddToLibrary: () -> Unit
) {
    Menu(
        onDismissRequest = onDismiss,
        positionProvider = rememberMenuPositionProvider(
            horizontalPlacement = HorizontalPlacement.alignStart(),
            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
        )
    ) {
        MenuItem(
            title = { Text(text = stringResource(R.string.str_add_to_media_library_b52c62)) },
            leadingIcon = { EnchronIconView(icon = EnchronIcons.Add, contentDescription = null) },
            onClick = onAddToLibrary
        )
    }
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
    var addressError by remember { mutableStateOf<String?>(null) }
    val invalidAddressMessage = stringResource(R.string.pico_invalid_address)

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = stringResource(R.string.str_connect_to_5f51bf, stringResource(R.string.pico_smb))) },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = EnchronButtonStyles.neutral(),
                    modifier = Modifier.semantics { testTag = "SmbCancelButton" }
                ) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    enabled = address.trim().isNotEmpty(),
                    modifier = Modifier.semantics { testTag = "SmbConnectButton" },
                    onClick = {
                        addressError = null
                        val raw = address.trim().removePrefix("smb://").removePrefix("//")
                        val authority = raw.substringBefore('/')
                        val parsedHostAndPort = parseHostAndPort(authority, defaultPort = 445)
                        if (parsedHostAndPort == null) {
                            addressError = invalidAddressMessage
                            return@Button
                        }
                        val (hostPart, portPart) = parsedHostAndPort
                        val afterHost = raw.substringAfter('/', "")
                        val sharePart = afterHost.substringBefore('/').ifBlank { "Media" }
                        val rootPart = afterHost.substringAfter('/', "")
                        val label = displayName.trim().ifBlank { "$hostPart/$sharePart" }
                        val pathSuffix = if (rootPart.isNotBlank()) "_${rootPart.hashCode().toUInt()}" else ""
                        val id = "smb_${hostPart}_${portPart}_${sharePart}$pathSuffix".replace(Regex("[^A-Za-z0-9_-]"), "_")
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
                    Text(text = stringResource(R.string.str_connect_1a2303))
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
                placeholder = { Text(text = stringResource(R.string.pico_display_name_optional)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "SmbDisplayNameField" }
            )
            TextField(
                value = address,
                onValueChange = {
                    address = it
                    addressError = null
                },
                placeholder = { Text(text = stringResource(R.string.pico_smb_address_placeholder)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "SmbAddressField" }
            )
            if (addressError != null) {
                Text(
                    text = addressError.orEmpty(),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.destructiveColor,
                    modifier = Modifier.semantics { testTag = "SmbAddressError" }
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = DesignTokens.Spacing.xxs),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.str_connect_as_guest_548001),
                    style = PicoTheme.typography.bodyLarge,
                    color = EnchronVibrant.primaryText
                )
                Switch(
                    checked = connectAsGuest,
                    onCheckedChange = { connectAsGuest = it },
                    modifier = Modifier.semantics { testTag = "SmbGuestSwitch" }
                )
            }
            if (!connectAsGuest) {
                TextField(
                    value = username,
                    onValueChange = { username = it },
                    placeholder = { Text(text = stringResource(R.string.str_username_e3b89e)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "SmbUsernameField" }
                )
                TextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = { Text(text = stringResource(R.string.str_password_e7cf3e)) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "SmbPasswordField" }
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
    var addressError by remember { mutableStateOf<String?>(null) }
    val invalidAddressMessage = stringResource(R.string.pico_invalid_address)

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = stringResource(R.string.str_connect_to_5f51bf, stringResource(R.string.pico_webdav))) },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = EnchronButtonStyles.neutral(),
                    modifier = Modifier.semantics { testTag = "WebDavCancelButton" }
                ) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    enabled = baseUrl.trim().isNotEmpty(),
                    modifier = Modifier.semantics { testTag = "WebDavConnectButton" },
                    onClick = {
                        addressError = null
                        val trimmed = baseUrl.trim()
                        val normalized = if (trimmed.contains("://")) trimmed else "https://$trimmed"
                        val parsed = runCatching { URI(normalized) }.getOrNull()
                        val scheme = parsed?.scheme?.lowercase()?.ifBlank { "https" } ?: "https"
                        val host = parsed?.host.orEmpty()
                        val rawPort = parsed?.port ?: -1
                        val port = if (rawPort > 0) rawPort else if (scheme == "https") 443 else 80
                        val rootPath = parsed?.path?.ifBlank { "/" } ?: "/"
                        if (scheme !in setOf("http", "https") || host.isBlank() || port !in 1..65535) {
                            addressError = invalidAddressMessage
                            return@Button
                        }
                        val label = displayName.trim().ifBlank { host }
                        val pathSuffix = if (rootPath != "/") "_${rootPath.hashCode().toUInt()}" else ""
                        val id = "webdav_${host}_${port}$pathSuffix".replace(Regex("[^A-Za-z0-9_-]"), "_")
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
                ) {
                    Text(text = stringResource(R.string.str_connect_1a2303))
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
                placeholder = { Text(text = stringResource(R.string.pico_display_name_optional)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "WebDavDisplayNameField" }
            )
            TextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    addressError = null
                },
                placeholder = { Text(text = stringResource(R.string.pico_webdav_address_placeholder)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "WebDavUrlField" }
            )
            if (addressError != null) {
                Text(
                    text = addressError.orEmpty(),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.destructiveColor,
                    modifier = Modifier.semantics { testTag = "WebDavAddressError" }
                )
            }
            TextField(
                value = username,
                onValueChange = { username = it },
                placeholder = { Text(text = stringResource(R.string.str_username_e3b89e)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "WebDavUsernameField" }
            )
            TextField(
                value = password,
                onValueChange = { password = it },
                placeholder = { Text(text = stringResource(R.string.str_password_e7cf3e)) },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "WebDavPasswordField" }
            )
        }
    }
}

private fun parseHostAndPort(authority: String, defaultPort: Int): Pair<String, Int>? {
    val trimmed = authority.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("[")) {
        val close = trimmed.indexOf(']')
        if (close <= 1) return null
        val host = trimmed.substring(1, close)
        val remainder = trimmed.substring(close + 1)
        val port = when {
            remainder.isEmpty() -> defaultPort
            remainder.startsWith(":") -> remainder.substring(1).toIntOrNull() ?: return null
            else -> return null
        }
        return if (port in 1..65535) host to port else null
    }
    val colonIdx = trimmed.indexOf(':')
    if (colonIdx < 0) return trimmed to defaultPort
    if (trimmed.indexOf(':', colonIdx + 1) >= 0) return null
    val host = trimmed.substring(0, colonIdx).trim()
    val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
    if (host.isEmpty() || port !in 1..65535) return null
    return host to port
}

private fun iconForSourceKind(kind: FileSourceKind): EnchronIcon {
    return when (kind) {
        FileSourceKind.LOCAL_FOLDER -> EnchronIcons.SourceLocal
        FileSourceKind.SMB -> EnchronIcons.SourceSmb
        FileSourceKind.WEBDAV -> EnchronIcons.SourceWebDav
    }
}

private data class FilesLevelSnapshot(
    val libraryMode: Boolean,
    val libraryFolders: List<LibraryFolder>,
    val libraryReferences: List<MediaReference>,
    val librarySelection: LibrarySelection,
    val hasSources: Boolean,
    val entries: List<MediaFileEntry>,
    val searchQuery: String,
    val isGridMode: Boolean,
    val viewingProgressByMediaId: Map<String, Float> = emptyMap(),
    val artworkRevision: Long = 0L
) {
    val displayedCount: Int
        get() = if (libraryMode) {
            libraryFolders.count { MediaLibrarySearch.matches(it, searchQuery) } +
                libraryReferences.count { MediaLibrarySearch.matches(it, searchQuery) }
        } else {
            entries.size
        }
}

@Composable
private fun sortKeyLabel(key: FileSortKey): String {
    return when (key) {
        FileSortKey.NAME -> stringResource(R.string.pico_sort_name)
        FileSortKey.DATE_MODIFIED -> stringResource(R.string.pico_sort_date_modified)
        FileSortKey.SIZE -> stringResource(R.string.str_size_1af851)
    }
}

private fun entryBadge(entry: MediaFileEntry): String {
    return when {
        entry.isBluRayDisc -> "BDMV"
        entry.isDirectory -> "DIR"
        else -> entry.extension.uppercase().ifBlank { "FILE" }
    }
}

private fun reportPickerUnavailable(libraryController: LibraryController) {
    libraryController.reportError(DocumentPicker.UNAVAILABLE_MESSAGE)
}

internal fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}
