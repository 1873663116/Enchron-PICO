package com.xiongzhipeng.enchron.gamestreaming

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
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
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronLoadingRing
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronSwipeToDeleteRow
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronCardSurface
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AddHostSheetMode {
    CHOOSER,
    DISCOVERY,
    MANUAL
}

private data class MatchedHostApps(
    val bigPicture: MoonlightAppEntry? = null,
    val desktop: MoonlightAppEntry? = null,
    val others: List<MoonlightAppEntry> = emptyList()
)

private fun StreamSessionActivity.isWindowReady(): Boolean =
    this == StreamSessionActivity.CONNECTING ||
        this == StreamSessionActivity.WAITING_FOR_FIRST_FRAME ||
        this == StreamSessionActivity.STREAMING

private fun reachabilityDotColor(host: MoonlightHostRecord): Color = when {
    host.reachability == HostReachability.ONLINE && host.paired -> EnchronVibrant.onlineDotColor
    host.reachability == HostReachability.ONLINE && !host.paired -> DesignTokens.SourceConnection.timeoutColor
    host.reachability == HostReachability.OFFLINE -> EnchronVibrant.destructiveColor
    else -> EnchronVibrant.idleDotColor
}

private fun matchHostApps(
    apps: List<MoonlightAppEntry>,
    hiddenAppIds: Set<Int>
): MatchedHostApps {
    val visible = apps.filter { it.id !in hiddenAppIds }
    val claimed = mutableSetOf<Int>()
    val bigPicture = visible.firstOrNull { app ->
        app.id !in claimed && app.title.contains("big picture", ignoreCase = true)
    }?.also { claimed.add(it.id) }
    val desktop = visible.firstOrNull { app ->
        app.id !in claimed && (
            app.title.contains("desktop", ignoreCase = true) ||
                app.title.contains("桌面", ignoreCase = true)
            )
    }?.also { claimed.add(it.id) }
    val others = visible.filter { it.id !in claimed }
    return MatchedHostApps(
        bigPicture = bigPicture,
        desktop = desktop,
        others = others
    )
}

@Composable
private fun localizedFailureTitle(stage: StreamFailureStage): String = when (stage) {
    StreamFailureStage.PAIRING -> stringResource(R.string.str_entry_aea73b)
    StreamFailureStage.LAUNCH -> stringResource(R.string.str_entry_53206b)
    StreamFailureStage.STREAM, StreamFailureStage.DECODE -> stringResource(R.string.str_entry_bdd5f3)
    StreamFailureStage.TEARDOWN -> stringResource(R.string.str_entry_802e71)
    StreamFailureStage.DISCOVERY, StreamFailureStage.CONNECT, StreamFailureStage.NETWORK -> stringResource(R.string.str_entry_b0fef5)
    StreamFailureStage.APPLICATION_LIST -> stringResource(R.string.str_entry_af5bed)
}

@Composable
private fun localizedRecoveryAdvice(recovery: StreamRecoveryAction): String = when (recovery) {
    StreamRecoveryAction.NONE -> stringResource(R.string.str_entry_c7f1d3)
    StreamRecoveryAction.RETRY -> stringResource(R.string.str_entry_f9b13d)
    StreamRecoveryAction.RECONNECT -> stringResource(R.string.str_entry_844bbd)
    StreamRecoveryAction.PAIR_AGAIN -> stringResource(R.string.str_entry_d2801c)
    StreamRecoveryAction.REPICK_APPLICATION -> stringResource(R.string.str_entry_5fc85e)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GameStreamingScreen(
    coordinator: MoonlightStreamCoordinator,
    onLaunchStreamWindow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by coordinator.state.collectAsState()
    val scope = rememberCoroutineScope()
    val latestOnLaunchStreamWindow by rememberUpdatedState(onLaunchStreamWindow)

    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var showAddHostSheet by rememberSaveable { mutableStateOf(false) }
    var expandedSwipeHostId by remember { mutableStateOf<String?>(null) }
    var hostContextMenuId by remember { mutableStateOf<String?>(null) }
    var pendingRemovalHostId by remember { mutableStateOf<String?>(null) }
    var confirmReplaceOccupied by remember { mutableStateOf(false) }
    var showRegularPlaybackBlockedDialog by remember { mutableStateOf(false) }

    DisposableEffect(coordinator) {
        coordinator.startReachabilityPolling()
        onDispose {
            coordinator.stopReachabilityPolling()
        }
    }

    LaunchedEffect(coordinator) {
        var wasWindowReady = coordinator.sessionSnapshotFlow.value.activity.isWindowReady()
        coordinator.sessionSnapshotFlow.collect { snapshot ->
            val isWindowReady = snapshot.activity.isWindowReady()
            if (!wasWindowReady && isWindowReady) {
                latestOnLaunchStreamWindow()
            }
            wasWindowReady = isWindowReady
        }
    }

    LaunchedEffect(state.hosts.size, state.selectedHostId) {
        if (state.selectedHostId == null) {
            state.hosts.firstOrNull()?.id?.let { coordinator.selectHost(it) }
        }
    }

    LaunchedEffect(state.hostOccupiedPrompt) {
        if (state.hostOccupiedPrompt == null) {
            confirmReplaceOccupied = false
        }
    }

    val selectedHost = state.hosts.firstOrNull { it.id == state.selectedHostId }

    LaunchedEffect(selectedHost?.id, selectedHost?.paired) {
        val target = selectedHost ?: return@LaunchedEffect
        if (target.paired) {
            val appsState = state.appsStateByHostId[target.id] ?: HostAppsState.IDLE
            if (appsState == HostAppsState.IDLE) {
                withContext(Dispatchers.IO) {
                    coordinator.refreshAppList(target.id)
                }
            }
        }
    }

    fun launchApplication(host: MoonlightHostRecord, app: MoonlightAppEntry) {
        if (coordinator.hasBlockingRegularPlayback()) {
            showRegularPlaybackBlockedDialog = true
            return
        }
        coordinator.startStream(host.id, app.id, app.title)
    }

    if (state.hosts.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .enchronContentPane()
                .semantics { testTag = "GameStreamingScreen" }
        ) {
            EnchronEmptyState(
                icon = EnchronIcons.BrandMoonlight,
                title = stringResource(R.string.str_entry_ee9fc2),
                description = stringResource(R.string.str_entry_fc8ead),
                actionLabel = stringResource(R.string.str_entry_03c9fc),
                onAction = { showAddHostSheet = true },
                modifier = Modifier.semantics { testTag = "Stream-EmptyState" }
            )
        }
    } else {
        EnchronSidebarSplitLayout(
            sidebarVisible = sidebarVisible,
            modifier = modifier.semantics { testTag = "GameStreamingScreen" },
            sidebar = {
                SideNavigation(
                    modifier = Modifier.fillMaxSize(),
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
                                text = stringResource(R.string.str_entry_e87d9f),
                                style = PicoTheme.typography.titleLarge,
                                color = EnchronVibrant.primaryText,
                                maxLines = 1
                            )
                            EnchronCircleIconButton(
                                icon = EnchronIcons.Add,
                                contentDescription = stringResource(R.string.str_entry_03c9fc),
                                onClick = { showAddHostSheet = true }
                            )
                        }
                    }
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                    ) {
                        state.hosts.forEach { host ->
                            val isSwipeExpanded = expandedSwipeHostId == host.id
                            Box(modifier = Modifier.fillMaxWidth()) {
                                EnchronSwipeToDeleteRow(
                                    enabled = true,
                                    isExpanded = isSwipeExpanded,
                                    deleteContentDescription = stringResource(
                                        R.string.str_delete_93bca9,
                                        host.resolvedDisplayName
                                    ),
                                    deleteTag = "HostRowDelete_${host.id}",
                                    onSwipeBegan = {
                                        if (expandedSwipeHostId != null && expandedSwipeHostId != host.id) {
                                            expandedSwipeHostId = null
                                        }
                                    },
                                    onExpandedChange = { expanded ->
                                        expandedSwipeHostId = if (expanded) {
                                            host.id
                                        } else if (expandedSwipeHostId == host.id) {
                                            null
                                        } else {
                                            expandedSwipeHostId
                                        }
                                    },
                                    onDelete = {
                                        expandedSwipeHostId = null
                                        pendingRemovalHostId = host.id
                                    }
                                ) {
                                    SideNavigationItem(
                                        selected = host.id == state.selectedHostId,
                                        leading = {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(DesignTokens.Interactive.statusDotSize)
                                                        .clip(CircleShape)
                                                        .background(reachabilityDotColor(host))
                                                )
                                                EnchronIconView(
                                                    icon = EnchronIcons.DesktopHost,
                                                    contentDescription = null
                                                )
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .enchronGazeHighlight(enabled = !isSwipeExpanded)
                                            .combinedClickable(
                                                onClick = {
                                                    if (isSwipeExpanded) {
                                                        expandedSwipeHostId = null
                                                    } else {
                                                        expandedSwipeHostId = null
                                                        coordinator.selectHost(host.id)
                                                        if (host.paired &&
                                                            (state.appsStateByHostId[host.id] ?: HostAppsState.IDLE) == HostAppsState.IDLE
                                                        ) {
                                                            scope.launch(Dispatchers.IO) {
                                                                coordinator.refreshAppList(host.id)
                                                            }
                                                        }
                                                    }
                                                },
                                                onLongClick = {
                                                    expandedSwipeHostId = null
                                                    hostContextMenuId = host.id
                                                }
                                            )
                                            .semantics { testTag = "HostRow_${host.id}" }
                                    ) {
                                        Text(
                                            text = host.resolvedDisplayName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                if (hostContextMenuId == host.id) {
                                    Menu(
                                        onDismissRequest = { hostContextMenuId = null },
                                        positionProvider = rememberMenuPositionProvider(
                                            horizontalPlacement = HorizontalPlacement.alignEnd(),
                                            verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                                        )
                                    ) {
                                        MenuItem(
                                            title = { Text(text = stringResource(R.string.str_entry_6135d4)) },
                                            leadingIcon = {
                                                EnchronIconView(
                                                    icon = EnchronIcons.Delete,
                                                    contentDescription = null
                                                )
                                            },
                                            onClick = {
                                                hostContextMenuId = null
                                                pendingRemovalHostId = host.id
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .enchronContentPane()
            ) {
                TitleBar(
                    leadingActions = {
                        EnchronCircleIconButton(
                            icon = if (sidebarVisible) EnchronIcons.SidebarVisible else EnchronIcons.SidebarHidden,
                            contentDescription = stringResource(R.string.pico_toggle_sidebar),
                            onClick = { sidebarVisible = !sidebarVisible }
                        )
                    },
                    title = {
                        Text(
                            text = selectedHost?.resolvedDisplayName ?: stringResource(R.string.str_moonlight_791916),
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { testTag = "Stream-HostDetail-name" }
                        )
                    },
                    trailingActions = {
                        if (selectedHost != null && selectedHost.paired) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selectedHost.hiddenAppIds.isNotEmpty()) {
                                    Button(
                                        onClick = {
                                            selectedHost.hiddenAppIds.forEach { appId ->
                                                coordinator.unhideApp(selectedHost.id, appId)
                                            }
                                        },
                                        size = ButtonDefaults.Small,
                                        colors = EnchronButtonStyles.neutral(),
                                        modifier = Modifier.semantics { testTag = "Stream-HostDetail-RestoreHiddenButton" }
                                    ) {
                                        Text(
                                            text = "${stringResource(R.string.str_restore_defaults_33a392)} (${selectedHost.hiddenAppIds.size})"
                                        )
                                    }
                                }
                                if (selectedHost.reachability == HostReachability.OFFLINE) {
                                    Button(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                coordinator.wakeHost(selectedHost.id)
                                            }
                                        },
                                        size = ButtonDefaults.Small,
                                        colors = EnchronButtonStyles.neutral(),
                                        modifier = Modifier.semantics { testTag = "Stream-HostDetail-WakeButton" }
                                    ) {
                                        Text(text = stringResource(R.string.str_entry_6bb95a))
                                    }
                                }
                            }
                        }
                    },
                    titleAlignment = TitleAlignment.Center
                )

                when {
                    selectedHost == null -> {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.str_entry_ad8082),
                                style = PicoTheme.typography.bodyMedium,
                                color = EnchronVibrant.secondaryText
                            )
                        }
                    }

                    !selectedHost.paired -> {
                        StreamPairingView(
                            host = selectedHost,
                            pendingPin = if (state.pendingPairingHostId == selectedHost.id) state.pendingPin else null,
                            failure = state.hostFailures[selectedHost.id],
                            onStartPairing = { coordinator.startPairing(selectedHost.id) },
                            onCancelPairing = { coordinator.cancelPairing() },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }

                    else -> {
                        val hostApps = state.appsByHostId[selectedHost.id].orEmpty()
                        val appsState = state.appsStateByHostId[selectedHost.id] ?: HostAppsState.IDLE
                        val hostFailure = state.hostFailures[selectedHost.id]
                        val occupiedPrompt = state.hostOccupiedPrompt?.takeIf { it.hostId == selectedHost.id }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(
                                    horizontal = DesignTokens.Spacing.xl,
                                    vertical = DesignTokens.Spacing.sm
                                ),
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
                        ) {
                            if (occupiedPrompt != null) {
                                HostOccupiedCard(
                                    prompt = occupiedPrompt,
                                    onResume = { coordinator.resumeRunningApplication() },
                                    onRequestReplace = { confirmReplaceOccupied = true },
                                    onDismiss = { coordinator.dismissHostOccupiedPrompt() }
                                )
                            } else if (hostFailure != null &&
                                hostFailure.stage != StreamFailureStage.LAUNCH &&
                                hostFailure.stage != StreamFailureStage.APPLICATION_LIST
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
                                ) {
                                    Text(
                                        text = hostFailure.message,
                                        style = PicoTheme.typography.bodyMedium,
                                        color = EnchronVibrant.destructiveColor,
                                        modifier = Modifier.semantics { testTag = "Stream-HostDetail-error" }
                                    )
                                    Text(
                                        text = localizedRecoveryAdvice(hostFailure.recovery),
                                        style = PicoTheme.typography.bodySmall,
                                        color = EnchronVibrant.secondaryText,
                                        modifier = Modifier.semantics { testTag = "Stream-HostDetail-help" }
                                    )
                                }
                            }

                            StreamAppGridView(
                                host = selectedHost,
                                apps = hostApps,
                                appsState = appsState,
                                appArtworkPaths = state.appArtworkPaths,
                                failure = hostFailure?.takeIf { it.stage == StreamFailureStage.APPLICATION_LIST },
                                onLaunch = { app -> launchApplication(selectedHost, app) },
                                onHideApp = { app -> coordinator.hideApp(selectedHost.id, app.id) },
                                onRetry = {
                                    scope.launch(Dispatchers.IO) {
                                        coordinator.refreshAppList(selectedHost.id)
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddHostSheet) {
        AddMoonlightHostSheet(
            coordinator = coordinator,
            state = state,
            onDismiss = { showAddHostSheet = false }
        )
    }

    val removalTargetId = pendingRemovalHostId
    if (removalTargetId != null) {
        AlertDialog(
            onDismissRequest = { pendingRemovalHostId = null },
            title = {
                Text(
                    text = stringResource(R.string.str_entry_59c4ce),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Text(
                    text = stringResource(R.string.str_entry_82e191),
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { pendingRemovalHostId = null },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(R.string.str_entry_2cd0f3))
                    }
                    Button(
                        onClick = {
                            coordinator.forgetHost(removalTargetId)
                            pendingRemovalHostId = null
                        },
                        colors = EnchronButtonStyles.destructive()
                    ) {
                        Text(text = stringResource(R.string.str_entry_6135d4))
                    }
                }
            }
        )
    }

    val occupiedForConfirm = state.hostOccupiedPrompt
    if (confirmReplaceOccupied && occupiedForConfirm != null) {
        AlertDialog(
            onDismissRequest = { confirmReplaceOccupied = false },
            title = {
                Text(
                    text = stringResource(R.string.str_entry_ea10fb),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                    Text(
                        text = occupiedForConfirm.runningAppTitle,
                        style = PicoTheme.typography.titleSmall,
                        color = EnchronVibrant.primaryText
                    )
                    Text(
                        text = stringResource(R.string.str_entry_5fc85e),
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.secondaryText
                    )
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { confirmReplaceOccupied = false },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(R.string.str_entry_2cd0f3))
                    }
                    Button(
                        onClick = {
                            confirmReplaceOccupied = false
                            coordinator.replaceBlockedApplication()
                        },
                        colors = EnchronButtonStyles.destructive()
                    ) {
                        Text(text = stringResource(R.string.str_entry_202804))
                    }
                }
            }
        )
    }

    val launchPrompt = state.launchFailurePrompt
    if (launchPrompt != null) {
        AlertDialog(
            onDismissRequest = { coordinator.dismissLaunchFailurePrompt() },
            title = {
                Text(
                    text = localizedFailureTitle(launchPrompt.failure.stage),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                    Text(
                        text = launchPrompt.failure.message,
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.primaryText
                    )
                    Text(
                        text = localizedRecoveryAdvice(launchPrompt.failure.recovery),
                        style = PicoTheme.typography.bodySmall,
                        color = EnchronVibrant.secondaryText
                    )
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { coordinator.dismissLaunchFailurePrompt() },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(R.string.str_entry_36f33a))
                    }
                    if (launchPrompt.failure.recovery != StreamRecoveryAction.NONE) {
                        Button(
                            onClick = { coordinator.retryLastLaunch() }
                        ) {
                            Text(text = stringResource(R.string.str_entry_b8784c))
                        }
                    }
                }
            }
        )
    }

    val quitAlert = state.hostQuitFailureAlert
    if (quitAlert != null) {
        AlertDialog(
            onDismissRequest = { coordinator.dismissHostQuitFailureAlert() },
            title = {
                Text(
                    text = stringResource(R.string.str_entry_589413),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                    if (quitAlert.appTitle.isNotBlank()) {
                        Text(
                            text = quitAlert.appTitle,
                            style = PicoTheme.typography.titleSmall,
                            color = EnchronVibrant.primaryText
                        )
                    }
                    Text(
                        text = stringResource(R.string.str_entry_93de68),
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.secondaryText
                    )
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { coordinator.dismissHostQuitFailureAlert() },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(R.string.str_entry_36f33a))
                    }
                }
            }
        )
    }

    if (showRegularPlaybackBlockedDialog) {
        AlertDialog(
            onDismissRequest = { showRegularPlaybackBlockedDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.str_entry_404e02),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Text(
                    text = stringResource(R.string.str_entry_ee9612),
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { showRegularPlaybackBlockedDialog = false },
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(R.string.str_entry_36f33a))
                    }
                }
            }
        )
    }
}

@Composable
private fun HostOccupiedCard(
    prompt: HostOccupiedPrompt,
    onResume: () -> Unit,
    onRequestReplace: () -> Unit,
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .enchronCardSurface()
            .padding(DesignTokens.Spacing.md),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
    ) {
        Text(
            text = "${stringResource(R.string.str_entry_5aaa38)} (${prompt.runningAppTitle})",
            style = PicoTheme.typography.bodyMedium,
            color = EnchronVibrant.destructiveColor,
            modifier = Modifier.semantics { testTag = "Stream-HostDetail-error" }
        )
        Text(
            text = stringResource(R.string.str_entry_5fc85e),
            style = PicoTheme.typography.bodySmall,
            color = EnchronVibrant.secondaryText,
            modifier = Modifier.semantics { testTag = "Stream-HostDetail-help" }
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onResume,
                size = ButtonDefaults.Small,
                modifier = Modifier.semantics { testTag = "Stream-HostDetail-ResumeButton" }
            ) {
                Text(text = stringResource(R.string.str_entry_bbd090))
            }
            Button(
                onClick = onRequestReplace,
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.destructive(),
                modifier = Modifier.semantics { testTag = "Stream-HostDetail-SwitchButton" }
            ) {
                Text(text = stringResource(R.string.str_entry_635fb4))
            }
            Button(
                onClick = onDismiss,
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = stringResource(R.string.str_entry_2cd0f3))
            }
        }
    }
}

@Composable
private fun StreamPairingView(
    host: MoonlightHostRecord,
    pendingPin: String?,
    failure: StreamFailure?,
    onStartPairing: () -> Unit,
    onCancelPairing: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isPairing = !pendingPin.isNullOrBlank()
    val pinDisplay = if (isPairing) pendingPin.orEmpty() else "----"
    val statusText = when {
        isPairing -> stringResource(R.string.str_entry_67ac6c)
        failure != null -> stringResource(R.string.str_entry_aea73b)
        else -> stringResource(R.string.str_entry_541e65)
    }

    Column(
        modifier = modifier
            .padding(DesignTokens.Spacing.xl)
            .semantics { testTag = "Stream-Pairing" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
            Text(
                text = host.resolvedDisplayName,
                style = PicoTheme.typography.headlineMedium,
                color = EnchronVibrant.headlineText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = host.primaryHostAddress.displayString,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
            Text(
                text = stringResource(R.string.str_pin_553259),
                style = PicoTheme.typography.titleSmall,
                color = EnchronVibrant.secondaryText
            )
            Text(
                text = pinDisplay,
                style = PicoTheme.typography.displayLarge.copy(fontFamily = FontFamily.Monospace),
                color = EnchronVibrant.primaryText,
                modifier = Modifier.semantics { testTag = "Stream-Pairing-PIN" }
            )
            Text(
                text = stringResource(R.string.str_pin_sunshine_web_ui_c6d1ce),
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText
            )
        }

        Text(
            text = statusText,
            style = PicoTheme.typography.bodyMedium,
            color = EnchronVibrant.secondaryText,
            modifier = Modifier.semantics { testTag = "Stream-Pairing-status" }
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isPairing) {
                Button(
                    onClick = onCancelPairing,
                    colors = EnchronButtonStyles.neutral(),
                    modifier = Modifier.semantics { testTag = "Stream-Pairing-cancel" }
                ) {
                    Text(text = stringResource(R.string.str_entry_2cd0f3))
                }
                CircularProgressIndicator()
            } else {
                Button(
                    onClick = onStartPairing,
                    modifier = Modifier.semantics { testTag = "Stream-Pairing-start" }
                ) {
                    Text(text = stringResource(R.string.str_entry_7d1042))
                }
            }
        }

        if (failure != null) {
            Text(
                text = failure.message,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.destructiveColor,
                modifier = Modifier.semantics { testTag = "Stream-Pairing-error" }
            )
        }
    }
}

@Composable
private fun StreamAppGridView(
    host: MoonlightHostRecord,
    apps: List<MoonlightAppEntry>,
    appsState: HostAppsState,
    appArtworkPaths: Map<String, String>,
    failure: StreamFailure?,
    onLaunch: (MoonlightAppEntry) -> Unit,
    onHideApp: (MoonlightAppEntry) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    var contextMenuAppId by remember(host.id) { mutableStateOf<Int?>(null) }

    val matched = remember(apps, host.hiddenAppIds) {
        matchHostApps(apps, host.hiddenAppIds)
    }

    if ((appsState == HostAppsState.LOADING || appsState == HostAppsState.IDLE) && apps.isEmpty()) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center
        ) {
            EnchronLoadingRing()
        }
        return
    }

    Column(
        modifier = modifier.enchronVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        if (appsState == HostAppsState.FAILED && apps.isEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = failure?.message ?: stringResource(R.string.str_entry_a015b5),
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(DesignTokens.Spacing.md))
                Button(
                    onClick = onRetry,
                    size = ButtonDefaults.Small,
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = stringResource(R.string.str_entry_b8784c))
                }
            }
        }

        FlowGridLayout(
            modifier = Modifier.fillMaxWidth(),
            minItemWidth = DesignTokens.Card.posterWidth
        ) {
            if (matched.bigPicture != null) {
                StreamAppCard(
                    hostId = host.id,
                    app = matched.bigPicture,
                    artworkPath = appArtworkPaths["${host.id}:${matched.bigPicture.id}"],
                    fallbackIcon = EnchronIcons.BrandMoonlight,
                    menuExpanded = contextMenuAppId == matched.bigPicture.id,
                    onMenuExpandChange = { expanded ->
                        contextMenuAppId = if (expanded) matched.bigPicture.id else null
                    },
                    onLaunch = { onLaunch(matched.bigPicture) },
                    onHide = { onHideApp(matched.bigPicture) }
                )
            } else {
                MissingPriorityAppSlot(
                    label = stringResource(R.string.pico_steam_big_picture),
                    icon = EnchronIcons.BrandMoonlight,
                    tag = "Stream-AppMissing-BigPicture"
                )
            }

            if (matched.desktop != null) {
                StreamAppCard(
                    hostId = host.id,
                    app = matched.desktop,
                    artworkPath = appArtworkPaths["${host.id}:${matched.desktop.id}"],
                    fallbackIcon = EnchronIcons.DesktopHost,
                    menuExpanded = contextMenuAppId == matched.desktop.id,
                    onMenuExpandChange = { expanded ->
                        contextMenuAppId = if (expanded) matched.desktop.id else null
                    },
                    onLaunch = { onLaunch(matched.desktop) },
                    onHide = { onHideApp(matched.desktop) }
                )
            } else {
                MissingPriorityAppSlot(
                    label = stringResource(R.string.str_entry_f48d33),
                    icon = EnchronIcons.DesktopHost,
                    tag = "Stream-AppMissing-Desktop"
                )
            }

            matched.others.forEach { app ->
                StreamAppCard(
                    hostId = host.id,
                    app = app,
                    artworkPath = appArtworkPaths["${host.id}:${app.id}"],
                    fallbackIcon = EnchronIcons.DesktopHost,
                    menuExpanded = contextMenuAppId == app.id,
                    onMenuExpandChange = { expanded ->
                        contextMenuAppId = if (expanded) app.id else null
                    },
                    onLaunch = { onLaunch(app) },
                    onHide = { onHideApp(app) }
                )
            }
        }
        Spacer(modifier = Modifier.height(DesignTokens.Spacing.xl))
    }
}

@Composable
private fun StreamAppCard(
    hostId: String,
    app: MoonlightAppEntry,
    artworkPath: String?,
    fallbackIcon: EnchronIcon,
    menuExpanded: Boolean,
    onMenuExpandChange: (Boolean) -> Unit,
    onLaunch: () -> Unit,
    onHide: () -> Unit
) {
    val artworkUrl = remember(hostId, app.id, artworkPath) {
        artworkPath?.takeIf { it.isNotBlank() }?.let { "file://$it" }
    }
    Box {
        EnchronMediaCard(
            title = app.title,
            subtitle = null,
            hoverMetaLeading = if (app.isHdrSupported) stringResource(R.string.pico_hdr) else null,
            artworkUrl = artworkUrl,
            fallbackIcon = fallbackIcon,
            cardWidth = DesignTokens.Card.posterWidth,
            cardHeight = DesignTokens.Card.posterHeight,
            tag = "MoonlightApp_${app.id}",
            onClick = onLaunch,
            onLongClick = { onMenuExpandChange(true) }
        )
        if (menuExpanded) {
            Menu(
                onDismissRequest = { onMenuExpandChange(false) },
                positionProvider = rememberMenuPositionProvider(
                    horizontalPlacement = HorizontalPlacement.alignStart(),
                    verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                )
            ) {
                MenuItem(
                    title = { Text(text = stringResource(R.string.str_entry_330223)) },
                    leadingIcon = {
                        EnchronIconView(
                            icon = EnchronIcons.Delete,
                            contentDescription = null
                        )
                    },
                    modifier = Modifier.semantics { testTag = "Stream-AppCard-remove-${app.id}" },
                    onClick = {
                        onMenuExpandChange(false)
                        onHide()
                    }
                )
            }
        }
    }
}

@Composable
private fun MissingPriorityAppSlot(
    label: String,
    icon: EnchronIcon,
    tag: String
) {
    Box(
        modifier = Modifier
            .width(DesignTokens.Card.posterWidth)
            .height(DesignTokens.Card.posterHeight)
            .alpha(DesignTokens.Card.skeletonMinimumOpacity)
            .clip(DesignTokens.ShapeToken.card)
            .background(DesignTokens.Surface.detailLightCardFill)
            .border(
                DesignTokens.Stroke.subtle,
                DesignTokens.Surface.detailLightDivider,
                DesignTokens.ShapeToken.card
            )
            .padding(DesignTokens.Spacing.md)
            .semantics { testTag = tag },
        contentAlignment = Alignment.TopStart
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            EnchronIconView(
                icon = icon,
                contentDescription = null,
                tint = EnchronVibrant.tertiaryText,
                modifier = Modifier.size(DesignTokens.Interactive.regular)
            )
            Text(
                text = label,
                style = PicoTheme.typography.titleSmall,
                color = EnchronVibrant.secondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(R.string.str_entry_1135fe),
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.tertiaryText
            )
        }
    }
}

@Composable
private fun AddMoonlightHostSheet(
    coordinator: MoonlightStreamCoordinator,
    state: GameStreamingUiState,
    onDismiss: () -> Unit
) {
    var mode by remember { mutableStateOf(AddHostSheetMode.CHOOSER) }
    var address by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var isSubmitting by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val invalidAddressMsg = stringResource(R.string.str_entry_5cc09f)
    val duplicateHostMsg = stringResource(R.string.str_entry_4a0dc9)
    val addHostFailedMsg = stringResource(R.string.str_entry_5fa4fc)

    fun submitHost(rawAddress: String, rawName: String?) {
        errorText = null
        val trimmedAddress = rawAddress.trim()
        val parsed = HostAddress.parse(trimmedAddress)
        if (parsed == null) {
            errorText = invalidAddressMsg
            return
        }
        val duplicate = state.hosts.any { existing ->
            (existing.address.equals(parsed.cleanHost, ignoreCase = true) ||
                existing.alternateAddresses.any { it.equals(parsed.cleanHost, ignoreCase = true) }) &&
                existing.effectivePortBase == parsed.portBase
        }
        if (duplicate) {
            errorText = duplicateHostMsg
            return
        }
        val customNameValue = rawName?.trim()?.takeIf { it.isNotBlank() }
        isSubmitting = true
        scope.launch {
            val added = withContext(Dispatchers.IO) {
                coordinator.addOrProbeHost(
                    address = trimmedAddress,
                    httpPort = parsed.portBase,
                    customName = customNameValue
                )
            }
            isSubmitting = false
            if (added != null) {
                onDismiss()
            } else {
                errorText = coordinator.state.value.statusMessage?.takeIf { it.isNotBlank() } ?: addHostFailedMsg
            }
        }
    }

    Sheet(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        leadingAction = null,
        title = { Text(text = stringResource(R.string.str_entry_03c9fc)) },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator()
                }
                Button(
                    enabled = !isSubmitting,
                    onClick = { if (!isSubmitting) onDismiss() },
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = stringResource(R.string.str_entry_2cd0f3))
                }
                if (mode == AddHostSheetMode.MANUAL) {
                    Button(
                        enabled = !isSubmitting && address.trim().isNotEmpty(),
                        modifier = Modifier.semantics { testTag = "Stream-ManualAdd-submitButton" },
                        onClick = { submitHost(address, displayName) }
                    ) {
                        Text(text = stringResource(R.string.str_entry_7a8a11))
                    }
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .width(DesignTokens.Window.sheetWidth)
                .semantics { testTag = "Stream-AddHost" },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing)
            ) {
                Button(
                    enabled = !isSubmitting,
                    onClick = {
                        errorText = null
                        mode = AddHostSheetMode.DISCOVERY
                    },
                    colors = if (mode == AddHostSheetMode.DISCOVERY) {
                        ButtonDefaults.buttonColors()
                    } else {
                        EnchronButtonStyles.neutral()
                    },
                    leadingIcon = {
                        EnchronIconView(
                            icon = EnchronIcons.DiscoverLan,
                            contentDescription = null,
                            modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .semantics { testTag = "Stream-AddHost-discover-entry" }
                ) {
                    Text(text = stringResource(R.string.str_entry_10493d))
                }
                Button(
                    enabled = !isSubmitting,
                    onClick = {
                        errorText = null
                        mode = AddHostSheetMode.MANUAL
                    },
                    colors = if (mode == AddHostSheetMode.MANUAL) {
                        ButtonDefaults.buttonColors()
                    } else {
                        EnchronButtonStyles.neutral()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .semantics { testTag = "Stream-AddHost-manual-entry" }
                ) {
                    Text(text = stringResource(R.string.str_entry_ddfe2c))
                }
            }

            when (mode) {
                AddHostSheetMode.CHOOSER -> {
                    Text(
                        text = stringResource(R.string.str_enchron_36a2b6),
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.secondaryText
                    )
                }

                AddHostSheetMode.DISCOVERY -> {
                    DisposableEffect(coordinator) {
                        coordinator.startDiscovery()
                        onDispose {
                            coordinator.stopDiscovery()
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.str_entry_3dcead),
                            style = PicoTheme.typography.titleSmall,
                            color = EnchronVibrant.secondaryText
                        )
                        if (state.isDiscovering) {
                            CircularProgressIndicator()
                        }
                    }

                    if (state.discoveredHosts.isEmpty()) {
                        Text(
                            text = stringResource(R.string.str_enchron_8a28ee),
                            style = PicoTheme.typography.bodySmall,
                            color = EnchronVibrant.tertiaryText,
                            modifier = Modifier.semantics { testTag = "Stream-Discovery-empty" }
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { testTag = "Stream-Discovery-list" },
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                        ) {
                            state.discoveredHosts.forEach { discovered ->
                                val alreadyAdded = state.hosts.any { existing ->
                                    (discovered.uniqueId.isNotBlank() &&
                                        existing.uniqueId.equals(discovered.uniqueId, ignoreCase = true) &&
                                        existing.effectivePortBase == discovered.port) ||
                                        ((existing.address.equals(discovered.address, ignoreCase = true) ||
                                            existing.alternateAddresses.any { it.equals(discovered.address, ignoreCase = true) }) &&
                                            existing.effectivePortBase == discovered.port)
                                }
                                val displayAddr = HostAddress(discovered.address, discovered.port).displayString
                                ListItem(
                                    headlineContent = { Text(text = discovered.name) },
                                    supportingContent = { Text(text = displayAddr) },
                                    leadingContent = {
                                        EnchronIconView(
                                            icon = EnchronIcons.DesktopHost,
                                            contentDescription = null
                                        )
                                    },
                                    trailingContent = if (alreadyAdded) {
                                        {
                                            Text(
                                                text = stringResource(R.string.str_entry_889839),
                                                style = PicoTheme.typography.bodySmall,
                                                color = EnchronVibrant.secondaryText
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .let { base ->
                                            if (alreadyAdded || isSubmitting) {
                                                base.alpha(DesignTokens.Surface.disabledControlOpacity)
                                            } else {
                                                base
                                                    .enchronGazeHighlight()
                                                    .clickable {
                                                        submitHost(displayAddr, discovered.name)
                                                    }
                                            }
                                        }
                                        .semantics { testTag = "Stream-Discovery-row-${discovered.name}" }
                                )
                            }
                        }
                    }
                }

                AddHostSheetMode.MANUAL -> {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                        Text(
                            text = stringResource(R.string.str_entry_317c13),
                            style = PicoTheme.typography.titleSmall,
                            color = EnchronVibrant.secondaryText
                        )
                        TextField(
                            value = address,
                            onValueChange = { address = it },
                            enabled = !isSubmitting,
                            placeholder = { Text(text = stringResource(R.string.str_k_192_168_1_20_0cc20d)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { testTag = "Stream-ManualAddress-field" }
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                        Text(
                            text = stringResource(R.string.str_entry_a98585),
                            style = PicoTheme.typography.titleSmall,
                            color = EnchronVibrant.secondaryText
                        )
                        TextField(
                            value = displayName,
                            onValueChange = { displayName = it },
                            enabled = !isSubmitting,
                            placeholder = { Text(text = stringResource(R.string.str_entry_537352)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { testTag = "Stream-ManualName-field" }
                        )
                    }
                }
            }

            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText.orEmpty(),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.destructiveColor,
                    modifier = Modifier.semantics { testTag = "Stream-AddHost-error" }
                )
            }
        }
    }
}
