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
    onOpenFolder: (LibraryFolder) -> Unit,
    onPlayReference: (MediaReference) -> Unit,
    onToggleReferenceSelection: (MediaReference) -> Unit,
    onRenameFolder: (LibraryFolder) -> Unit,
    onRemoveFolder: (LibraryFolder) -> Unit,
    onRemoveReference: (MediaReference) -> Unit,
    onAddFolder: () -> Unit,
    modifier: Modifier = Modifier
) {
    val query = searchQuery.trim()
    val visibleFolders = remember(folders, query) {
        if (query.isEmpty()) folders else folders.filter { it.name.contains(query, ignoreCase = true) }
    }
    val visibleReferences = remember(references, query) {
        if (query.isEmpty()) references else references.filter { it.name.contains(query, ignoreCase = true) }
    }
    var folderMenuId by remember { mutableStateOf<String?>(null) }
    var referenceMenuId by remember { mutableStateOf<String?>(null) }

    when {
        visibleFolders.isEmpty() && visibleReferences.isEmpty() -> {
            EnchronEmptyState(
                icon = EnchronIcons.LibraryStackFilled,
                title = if (query.isEmpty()) "Empty Library Folder" else "No Matching Items",
                description = if (query.isEmpty()) {
                    "Import a folder or add files to build this library folder."
                } else {
                    "No items match \"$query\" in this library folder."
                },
                actionLabel = if (query.isEmpty()) "Add Folder" else null,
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
                        Box {
                            EnchronMediaCard(
                                title = reference.name,
                                subtitle = null,
                                badge = if (reference.isBluRayDisc) "BDMV" else null,
                                badgeAlwaysVisible = false,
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
                                        onPlayReference(reference)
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
                                Text(text = "Library Folder")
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
                                            onPlayReference(reference)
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
            text = "$count selected",
            style = PicoTheme.typography.titleLarge,
            color = EnchronVibrant.primaryText,
            maxLines = 1,
            modifier = Modifier.semantics { testTag = "LibrarySelectionCount" }
        )
        EnchronCircleIconButton(
            icon = EnchronIcons.Close,
            contentDescription = "Cancel selection",
            onClick = onCancel,
            tag = "LibrarySelectionCancel"
        )
        EnchronCircleIconButton(
            icon = EnchronIcons.Delete,
            contentDescription = "Delete selected references",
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
            title = { Text(text = "Rename") },
            leadingIcon = { EnchronIconView(icon = EnchronIcons.Sliders, contentDescription = null) },
            onClick = onRename
        )
        MenuItem(
            title = { Text(text = "Remove Folder") },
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
            title = { Text(text = "Remove from Library") },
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
                text = "New Library Folder",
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
                    placeholder = { Text(text = "Folder name") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "NewLibraryFolderField" }
                )
                val failure = errorMessage
                if (failure != null) {
                    EnchronStatusBanner(
                        title = "Cannot create folder",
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
                    Text(text = "Cancel")
                }
                Button(
                    enabled = name.isNotBlank(),
                    onClick = {
                        when (val creation = onCreate(name.trim())) {
                            is FolderCreation.Created -> onDismiss()
                            is FolderCreation.Rejected -> errorMessage = libraryFolderErrorMessage(creation.error)
                        }
                    },
                    colors = EnchronButtonStyles.accent()
                ) {
                    Text(text = "Create")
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
                text = "Rename Library Folder",
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = { Text(text = "Folder name") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "RenameLibraryFolderField" }
                )
                if (errorMessage != null) {
                    EnchronStatusBanner(
                        title = "Cannot rename folder",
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
                    Text(text = "Cancel")
                }
                Button(
                    enabled = name.isNotBlank() && name.trim() != initialName,
                    onClick = {
                        if (onRename(name.trim())) onDismiss()
                    },
                    colors = EnchronButtonStyles.accent()
                ) {
                    Text(text = "Rename")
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
                text = "Remove \"$folderName\" and its subfolders from the Media Library?",
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = "Their media references will move to the parent location. Original media will not be changed.",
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
                    Text(text = "Cancel")
                }
                Button(
                    onClick = onConfirm,
                    colors = EnchronButtonStyles.destructive(),
                    modifier = Modifier.semantics { testTag = "LibraryFolderConfirmRemove" }
                ) {
                    Text(text = "Remove Folder")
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
                text = "Remove $count selected items from the Media Library?",
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = "Original media will not be changed.",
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
                    Text(text = "Cancel")
                }
                Button(
                    onClick = onConfirm,
                    colors = EnchronButtonStyles.destructive(),
                    modifier = Modifier.semantics { testTag = "LibrarySelectionConfirmDelete" }
                ) {
                    Text(text = "Delete Selected")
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
