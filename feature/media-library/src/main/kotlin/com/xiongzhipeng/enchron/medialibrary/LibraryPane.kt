package com.xiongzhipeng.enchron.medialibrary

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryContent(
    folders: List<LibraryFolder>,
    references: List<MediaReference>,
    selection: LibrarySelection,
    isGridMode: Boolean,
    searchQuery: String,
    resolveArtworkUrl: (MediaReference) -> String? = { null },
    resolveWatchedFraction: (MediaReference) -> Float = { 0f },
    artworkRevision: Long = 0L,
    onOpenFolder: (LibraryFolder) -> Unit,
    onPlayReference: (MediaReference, List<MediaReference>) -> Unit,
    onToggleReferenceSelection: (MediaReference) -> Unit,
    onRenameFolder: (LibraryFolder) -> Unit,
    onRemoveFolder: (LibraryFolder) -> Unit,
    onRemoveReference: (MediaReference) -> Unit,
    onAddFolder: () -> Unit,
    modifier: Modifier = Modifier
) {
    val query = searchQuery.trim()
    val visibleFolders = remember(folders, query) {
        folders.filter { MediaLibrarySearch.matches(it, query) }
    }
    val visibleReferences = remember(references, query) {
        references.filter { MediaLibrarySearch.matches(it, query) }
    }
    var folderMenuId by remember { mutableStateOf<String?>(null) }
    var referenceMenuId by remember { mutableStateOf<String?>(null) }

    when {
        visibleFolders.isEmpty() && visibleReferences.isEmpty() -> {
            EnchronEmptyState(
                icon = EnchronIcons.LibraryStackFilled,
                title = stringResource(
                    if (query.isEmpty()) R.string.pico_empty_library_folder else R.string.pico_no_matching_items
                ),
                description = stringResource(
                    if (query.isEmpty()) R.string.str_no_media_here_yet_51a5d3 else R.string.str_no_folders_or_playable_videos_found_14a287
                ),
                actionLabel = if (query.isEmpty()) stringResource(R.string.str_add_folder_e23d8e) else null,
                onAction = if (query.isEmpty()) onAddFolder else null,
                modifier = modifier
            )
        }
        isGridMode -> {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .enchronVerticalScroll(rememberScrollState())
            ) {
                FlowGridLayout(
                    modifier = Modifier.fillMaxWidth(),
                    minItemWidth = DesignTokens.Card.gridMin
                ) {
                    visibleFolders.forEach { folder ->
                        Box {
                            EnchronMediaCard(
                                title = folder.name,
                                subtitle = null,
                                hoverMetaLeading = "Folder",
                                hoverMetaTrailing = null,
                                fallbackIcon = EnchronIcons.Folder,
                                cardWidth = DesignTokens.Card.gridMin,
                                cardHeight = DesignTokens.Card.thumbnailHeight,
                                tag = "LibraryFolderCard_${folder.name}",
                                onClick = { onOpenFolder(folder) },
                                onLongClick = { folderMenuId = folder.id }
                            )
                            if (folderMenuId == folder.id) {
                                FolderContextMenu(
                                    onDismiss = { folderMenuId = null },
                                    onRename = {
                                        folderMenuId = null
                                        onRenameFolder(folder)
                                    },
                                    onRemove = {
                                        folderMenuId = null
                                        onRemoveFolder(folder)
                                    }
                                )
                            }
                        }
                    }
                    visibleReferences.forEach { reference ->
                        val refArtworkUrl = remember(reference.id, artworkRevision) {
                            resolveArtworkUrl(reference)
                        }
                        val refWatchedFraction = resolveWatchedFraction(reference)
                        Box {
                            EnchronMediaCard(
                                title = reference.name,
                                subtitle = null,
                                badge = if (reference.isBluRayDisc) "BDMV" else null,
                                badgeAlwaysVisible = false,
                                artworkUrl = refArtworkUrl,
                                watchedFraction = refWatchedFraction,
                                hoverMetaLeading = referenceBadge(reference),
                                hoverMetaTrailing = formatFileSize(reference.sizeBytes),
                                fallbackIcon = EnchronIcons.VideoFile,
                                selected = reference.id in selection.ids,
                                multiSelectMode = selection.isActive,
                                cardWidth = DesignTokens.Card.gridMin,
                                cardHeight = DesignTokens.Card.thumbnailHeight,
                                tag = "LibraryReferenceCard_${reference.name}",
                                onClick = {
                                    if (selection.isActive) {
                                        onToggleReferenceSelection(reference)
                                    } else {
                                        onPlayReference(reference, visibleReferences)
                                    }
                                },
                                onLongClick = { referenceMenuId = reference.id }
                            )
                            if (referenceMenuId == reference.id) {
                                ReferenceContextMenu(
                                    onDismiss = { referenceMenuId = null },
                                    onRemove = {
                                        referenceMenuId = null
                                        onRemoveReference(reference)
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
                modifier = modifier
                    .fillMaxSize()
                    .enchronVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
            ) {
                visibleFolders.forEach { folder ->
                    Box {
                        ListItem(
                            headlineContent = {
                                Text(text = folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(text = stringResource(R.string.pico_library_folder))
                            },
                            leadingContent = {
                                EnchronIconView(
                                    icon = EnchronIcons.Folder,
                                    contentDescription = null,
                                    modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
                                )
                            },
                            trailingContent = {
                                EnchronIconView(
                                    icon = EnchronIcons.ChevronRight,
                                    contentDescription = null,
                                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .enchronGazeHighlight()
                                .combinedClickable(
                                    onClick = { onOpenFolder(folder) },
                                    onLongClick = { folderMenuId = folder.id }
                                )
                                .semantics { testTag = "LibraryFolderRow_${folder.name}" }
                        )
                        if (folderMenuId == folder.id) {
                            FolderContextMenu(
                                onDismiss = { folderMenuId = null },
                                onRename = {
                                    folderMenuId = null
                                    onRenameFolder(folder)
                                },
                                onRemove = {
                                    folderMenuId = null
                                    onRemoveFolder(folder)
                                }
                            )
                        }
                    }
                }
                visibleReferences.forEach { reference ->
                    val isSelected = reference.id in selection.ids
                    Box {
                        ListItem(
                            headlineContent = {
                                Text(text = reference.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(text = "${referenceBadge(reference)} · ${formatFileSize(reference.sizeBytes)}")
                            },
                            leadingContent = {
                                if (selection.isActive) {
                                    EnchronIconView(
                                        icon = if (isSelected) EnchronIcons.CheckCircleFilled else EnchronIcons.CircleOutline,
                                        contentDescription = null,
                                        tint = if (isSelected) DesignTokens.Theme.accent else EnchronVibrant.secondaryText,
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
                                    )
                                } else {
                                    EnchronIconView(
                                        icon = EnchronIcons.VideoFile,
                                        contentDescription = null,
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .enchronGazeHighlight()
                                .combinedClickable(
                                    onClick = {
                                        if (selection.isActive) {
                                            onToggleReferenceSelection(reference)
                                        } else {
                                            onPlayReference(reference, visibleReferences)
                                        }
                                    },
                                    onLongClick = { referenceMenuId = reference.id }
                                )
                                .semantics { testTag = "LibraryReferenceRow_${reference.name}" }
                        )
                        if (referenceMenuId == reference.id) {
                            ReferenceContextMenu(
                                onDismiss = { referenceMenuId = null },
                                onRemove = {
                                    referenceMenuId = null
                                    onRemoveReference(reference)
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

@Composable
internal fun LibrarySelectionHeader(
    count: Int,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = pluralStringResource(R.plurals.str_lld_selected_7aeb34, count, count),
            style = PicoTheme.typography.titleLarge,
            color = EnchronVibrant.primaryText,
            maxLines = 1,
            modifier = Modifier.semantics { testTag = "LibrarySelectionCount" }
        )
        EnchronCircleIconButton(
            icon = EnchronIcons.Close,
            contentDescription = stringResource(R.string.str_finish_selecting_bf16b6),
            onClick = onCancel,
            tag = "LibrarySelectionCancel"
        )
        EnchronCircleIconButton(
            icon = EnchronIcons.Delete,
            contentDescription = stringResource(R.string.str_delete_selected_666275),
            enabled = count > 0,
            onClick = onDelete,
            tag = "LibrarySelectionDelete"
        )
    }
}

@Composable
private fun FolderContextMenu(
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit
) {
    Menu(
        onDismissRequest = onDismiss,
        positionProvider = rememberMenuPositionProvider(
            horizontalPlacement = HorizontalPlacement.alignStart(),
            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
        )
    ) {
        MenuItem(
            title = { Text(text = stringResource(R.string.str_rename_3064d7)) },
            leadingIcon = { EnchronIconView(icon = EnchronIcons.Sliders, contentDescription = null) },
            onClick = onRename
        )
        MenuItem(
            title = { Text(text = stringResource(R.string.pico_remove_folder)) },
            leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
            onClick = onRemove
        )
    }
}

@Composable
private fun ReferenceContextMenu(
    onDismiss: () -> Unit,
    onRemove: () -> Unit
) {
    Menu(
        onDismissRequest = onDismiss,
        positionProvider = rememberMenuPositionProvider(
            horizontalPlacement = HorizontalPlacement.alignStart(),
            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
        )
    ) {
        MenuItem(
            title = { Text(text = stringResource(R.string.str_remove_from_library_8025a3)) },
            leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
            onClick = onRemove
        )
    }
}

@Composable
internal fun NewLibraryFolderDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> FolderCreation
) {
    var name by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.str_new_library_folder_91ffb2),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
                TextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorMessage = null
                    },
                    placeholder = { Text(text = stringResource(R.string.str_folder_name_14d34e)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "NewLibraryFolderField" }
                )
                val failure = errorMessage
                if (failure != null) {
                    EnchronStatusBanner(
                        title = stringResource(R.string.pico_cannot_create_folder),
                        detail = failure,
                        isError = true,
                        tag = "NewLibraryFolderError"
                    )
                }
            }
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    enabled = name.isNotBlank(),
                    onClick = {
                        when (val creation = onCreate(name.trim())) {
                            is FolderCreation.Created -> onDismiss()
                            is FolderCreation.Rejected -> errorMessage = libraryFolderErrorMessage(creation.error)
                        }
                    }
                ) {
                    Text(text = stringResource(R.string.str_create_475949))
                }
            }
        }
    )
}

@Composable
internal fun RenameLibraryFolderDialog(
    initialName: String,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onRename: (String) -> Boolean
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.str_rename_library_folder_eb2afc),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = { Text(text = stringResource(R.string.str_folder_name_14d34e)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "RenameLibraryFolderField" }
                )
                if (errorMessage != null) {
                    EnchronStatusBanner(
                        title = stringResource(R.string.pico_cannot_rename_folder),
                        detail = errorMessage,
                        isError = true,
                        tag = "RenameLibraryFolderError"
                    )
                }
            }
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    enabled = name.isNotBlank() && name.trim() != initialName,
                    onClick = {
                        if (onRename(name.trim())) onDismiss()
                    }
                ) {
                    Text(text = stringResource(R.string.str_rename_3064d7))
                }
            }
        }
    )
}

@Composable
internal fun RemoveLibraryFolderDialog(
    folderName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.pico_remove_folder_confirm_title, folderName),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = stringResource(R.string.pico_remove_folder_confirm_body),
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.secondaryText
            )
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    onClick = onConfirm,
                    colors = EnchronButtonStyles.destructive(),
                    modifier = Modifier.semantics { testTag = "LibraryFolderConfirmRemove" }
                ) {
                    Text(text = stringResource(R.string.pico_remove_folder))
                }
            }
        }
    )
}

@Composable
internal fun RemoveLibraryReferencesDialog(
    count: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = pluralStringResource(R.plurals.str_remove_lld_selected_items_from_the_media_lib_6e1e49, count, count),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = stringResource(R.string.pico_original_media_unchanged),
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.secondaryText
            )
        },
        buttons = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    onClick = onConfirm,
                    colors = EnchronButtonStyles.destructive(),
                    modifier = Modifier.semantics { testTag = "LibrarySelectionConfirmDelete" }
                ) {
                    Text(text = stringResource(R.string.str_delete_selected_666275))
                }
            }
        }
    )
}

internal fun MediaReference.asFileEntry(sources: List<FileSourceConfig>): MediaFileEntry {
    val kind = sources.firstOrNull { it.id == sourceId }?.kind ?: FileSourceKind.LOCAL_FOLDER
    val resolved = locator()
    return MediaFileEntry(
        id = id,
        sourceId = sourceId,
        sourceKind = kind,
        name = name,
        path = (resolved as? MediaReferenceLocator.FilePath)?.path.orEmpty(),
        isDirectory = false,
        isBluRayDisc = isBluRayDisc,
        sizeBytes = sizeBytes,
        modifiedEpochSec = modifiedEpochSec,
        contentUri = (resolved as? MediaReferenceLocator.Document)?.contentUri
    )
}

private fun referenceBadge(reference: MediaReference): String {
    return when {
        reference.isBluRayDisc -> "BDMV"
        else -> reference.extension.uppercase().ifBlank { "FILE" }
    }
}
