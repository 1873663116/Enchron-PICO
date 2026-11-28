package com.xiongzhipeng.enchron.gamestreaming

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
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
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronTextSegmentedCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GameStreamingScreen(
    coordinator: MoonlightStreamCoordinator,
    onLaunchStreamWindow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by coordinator.state.collectAsState()
    val scope = rememberCoroutineScope()
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var showAddHostSheet by rememberSaveable { mutableStateOf(false) }
    var hiddenAppIds by remember { mutableStateOf(emptySet<Int>()) }
    var contextMenuAppId by remember { mutableStateOf<Int?>(null) }

    val selectedHost = state.hosts.firstOrNull { it.id == state.selectedHostId }

    if (state.hosts.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .enchronContentPane()
                .semantics { testTag = "GameStreamingScreen" }
        ) {
            EnchronEmptyState(
                icon = EnchronIcons.BrandMoonlight,
                title = "还没有主机",
                description = "添加局域网内的 Sunshine 或 GameStream 主机以开始串流。",
                actionLabel = "添加主机",
                onAction = { showAddHostSheet = true }
            )
        }
        if (showAddHostSheet) {
            AddMoonlightHostSheet(
                coordinator = coordinator,
                state = state,
                onDismiss = { showAddHostSheet = false }
            )
        }
        return
    }

    val steamApp = remember(state.apps) {
        state.apps.firstOrNull { it.title.contains("Steam", ignoreCase = true) }
    }
    val desktopApp = remember(state.apps) {
        state.apps.firstOrNull {
            it.title.contains("Desktop", ignoreCase = true) || it.title.contains("桌面", ignoreCase = true)
        }
    }
    val priorityIds = remember(steamApp, desktopApp) {
        setOfNotNull(steamApp?.id, desktopApp?.id)
    }
    val otherApps = remember(state.apps, priorityIds, hiddenAppIds) {
        state.apps.filter { it.id !in priorityIds && it.id !in hiddenAppIds }
    }

    val isHostOffline = selectedHost != null && state.apps.isEmpty() && !state.statusMessage.isNullOrBlank()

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
                            text = "主机",
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.primaryText,
                            maxLines = 1
                        )
                        EnchronCircleIconButton(
                            icon = EnchronIcons.Add,
                            contentDescription = "添加主机",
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
                                            .background(
                                                if (host.paired) EnchronVibrant.onlineDotColor else EnchronVibrant.idleDotColor
                                            )
                                    )
                                    EnchronIconView(
                                        icon = EnchronIcons.DesktopHost,
                                        contentDescription = null
                                    )
                                }
                            },
                            trailing = if (host.paired) {
                                {
                                    EnchronIconView(
                                        icon = EnchronIcons.CheckCircleFilled,
                                        contentDescription = "Paired",
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                    )
                                }
                            } else {
                                {
                                    EnchronIconView(
                                        icon = EnchronIcons.Lock,
                                        contentDescription = "Unpaired",
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                    )
                                }
                            },
                            modifier = Modifier
                                .enchronGazeHighlight()
                                .clickable {
                                    scope.launch(Dispatchers.IO) {
                                        coordinator.refreshAppList(host.id)
                                    }
                                }
                                .semantics { testTag = "HostRow_${host.id}" }
                        ) {
                            Text(
                                text = host.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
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
                        contentDescription = "Toggle Sidebar",
                        onClick = { sidebarVisible = !sidebarVisible }
                    )
                },
                title = {
                    Text(
                        text = selectedHost?.displayName ?: "Moonlight",
                        style = PicoTheme.typography.titleLarge,
                        color = EnchronVibrant.primaryText,
                        maxLines = 1
                    )
                },
                trailingActions = {
                    if (isHostOffline && selectedHost != null) {
                        Button(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    coordinator.addOrProbeHost(selectedHost.address, selectedHost.httpPort)
                                    coordinator.refreshAppList(selectedHost.id)
                                }
                            },
                            size = ButtonDefaults.Small,
                            colors = EnchronButtonStyles.neutral()
                        ) {
                            Text(text = "唤醒主机")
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
                if (!state.statusMessage.isNullOrBlank()) {
                    EnchronStatusBanner(
                        title = "Moonlight Status",
                        detail = state.statusMessage.orEmpty(),
                        tag = "MoonlightStatusBanner"
                    )
                }

                if (selectedHost != null && !selectedHost.paired) {
                    EnchronStatusBanner(
                        title = "主机未配对",
                        detail = "在 Sunshine 中输入 4 位配对码以完成与 ${selectedHost.displayName} 的配对。",
                        actionLabel = "配对主机",
                        onAction = {
                            scope.launch(Dispatchers.IO) {
                                if (coordinator.pairHost(selectedHost.id)) {
                                    coordinator.refreshAppList(selectedHost.id)
                                }
                            }
                        }
                    )
                }

                if (state.session.state == MoonlightSessionState.STREAMING) {
                    EnchronStatusBanner(
                        title = "正在串流 ${state.session.activeAppTitle}",
                        detail = "${state.session.width}×${state.session.height} @ ${state.session.fps}fps · RTT ${state.session.rttMs}ms",
                        actionLabel = "断开连接",
                        onAction = { coordinator.disconnectStream(quitHostApp = false) },
                        tag = "MoonlightLiveHud"
                    )
                }

                if (selectedHost == null || !selectedHost.paired) {
                    EnchronEmptyState(
                        icon = EnchronIcons.Lock,
                        title = "主机尚未配对",
                        description = "完成配对后将显示 Steam Big Picture、桌面及主机应用列表。",
                        actionLabel = "配对主机",
                        onAction = {
                            val target = selectedHost ?: return@EnchronEmptyState
                            scope.launch(Dispatchers.IO) {
                                if (coordinator.pairHost(target.id)) {
                                    coordinator.refreshAppList(target.id)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .enchronVerticalScroll(rememberScrollState())
                    ) {
                        FlowGridLayout(
                            modifier = Modifier.fillMaxWidth(),
                            minItemWidth = DesignTokens.Card.gridMin
                        ) {
                            PriorityAppSlot(
                                label = "Steam Big Picture",
                                app = steamApp,
                                onLaunch = { app ->
                                    coordinator.startStream(selectedHost.id, app)
                                    onLaunchStreamWindow()
                                }
                            )
                            PriorityAppSlot(
                                label = "桌面",
                                app = desktopApp,
                                onLaunch = { app ->
                                    coordinator.startStream(selectedHost.id, app)
                                    onLaunchStreamWindow()
                                }
                            )
                            otherApps.forEach { app ->
                                Box {
                                    EnchronMediaCard(
                                        title = app.title,
                                        subtitle = null,
                                        hoverMetaLeading = if (app.isHdrSupported) "HDR" else null,
                                        fallbackIcon = EnchronIcons.DesktopHost,
                                        cardWidth = DesignTokens.Card.gridMin,
                                        cardHeight = DesignTokens.Card.thumbnailHeight,
                                        tag = "MoonlightApp_${app.id}",
                                        onClick = {
                                            coordinator.startStream(selectedHost.id, app)
                                            onLaunchStreamWindow()
                                        },
                                        onLongClick = { contextMenuAppId = app.id }
                                    )
                                    if (contextMenuAppId == app.id) {
                                        Menu(
                                            onDismissRequest = { contextMenuAppId = null },
                                            positionProvider = rememberMenuPositionProvider(
                                                horizontalPlacement = HorizontalPlacement.alignStart(),
                                                verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Spacing.xxs)
                                            )
                                        ) {
                                            MenuItem(
                                                title = { Text(text = "移除主机应用卡片") },
                                                leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
                                                onClick = {
                                                    hiddenAppIds = hiddenAppIds + app.id
                                                    contextMenuAppId = null
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(DesignTokens.Spacing.xl))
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

    val pin = state.pendingPin
    if (!pin.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    text = "在主机端输入配对码",
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
                ) {
                    Text(
                        text = pin,
                        style = PicoTheme.typography.displaySmall,
                        color = EnchronVibrant.primaryText
                    )
                    Text(
                        text = "在主机的 Sunshine 配对页面输入上方 4 位数字配对码。",
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.secondaryText
                    )
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    CircularProgressIndicator()
                }
            }
        )
    }
}

@Composable
private fun PriorityAppSlot(
    label: String,
    app: MoonlightAppEntry?,
    onLaunch: (MoonlightAppEntry) -> Unit
) {
    if (app != null) {
        EnchronMediaCard(
            title = label,
            subtitle = null,
            fallbackIcon = EnchronIcons.DesktopHost,
            cardWidth = DesignTokens.Card.gridMin,
            cardHeight = DesignTokens.Card.thumbnailHeight,
            tag = "MoonlightApp_${app.id}",
            onClick = { onLaunch(app) }
        )
    } else {
        Column(
            modifier = Modifier
                .width(DesignTokens.Card.gridMin)
                .alpha(0.55f),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            Box(
                modifier = Modifier
                    .width(DesignTokens.Card.gridMin)
                    .height(DesignTokens.Card.thumbnailHeight)
                    .clip(DesignTokens.ShapeToken.card)
                    .background(DesignTokens.Surface.detailLightCardFill)
                    .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.detailLightDivider, DesignTokens.ShapeToken.card),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
                ) {
                    EnchronIconView(
                        icon = EnchronIcons.DesktopHost,
                        contentDescription = null,
                        tint = EnchronVibrant.tertiaryText,
                        modifier = Modifier.size(DesignTokens.Interactive.regular)
                    )
                    Text(
                        text = "主机未提供该应用",
                        style = PicoTheme.typography.bodySmall,
                        color = EnchronVibrant.tertiaryText
                    )
                }
            }
            Text(
                text = label,
                style = PicoTheme.typography.titleSmall,
                color = EnchronVibrant.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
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
    var manualMode by remember { mutableStateOf(true) }
    var address by remember { mutableStateOf("") }
    var portText by remember { mutableStateOf("47989") }
    var isProbing by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = "添加主机") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isProbing) {
                    CircularProgressIndicator()
                }
                Button(onClick = onDismiss, colors = EnchronButtonStyles.neutral()) {
                    Text(text = "取消")
                }
                if (manualMode) {
                    Button(
                        enabled = !isProbing && address.isNotBlank(),
                        onClick = {
                            isProbing = true
                            errorText = null
                            val cleanAddr = address.trim()
                            val port = portText.trim().toIntOrNull() ?: 47989
                            scope.launch {
                                val host = withContext(Dispatchers.IO) {
                                    coordinator.addOrProbeHost(cleanAddr, port)
                                }
                                isProbing = false
                                if (host != null) {
                                    onDismiss()
                                } else {
                                    errorText = "无法连接主机 $cleanAddr:$port"
                                }
                            }
                        }
                    ) {
                        Text(text = "连接")
                    }
                }
            }
        }
    ) {
        Column(
            modifier = Modifier.width(DesignTokens.Window.sheetWidth),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
        ) {
            EnchronTextSegmentedCapsule(
                labels = listOf("自动发现", "手动输入"),
                selectedIndex = if (manualMode) 1 else 0,
                onSelect = { idx ->
                    if (idx == 0) {
                        manualMode = false
                        if (!state.isDiscovering) coordinator.startDiscovery()
                    } else {
                        manualMode = true
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (manualMode) {
                TextField(
                    value = address,
                    onValueChange = { address = it },
                    placeholder = { Text(text = "主机 IP 地址或域名") },
                    modifier = Modifier.fillMaxWidth()
                )
                TextField(
                    value = portText,
                    onValueChange = { portText = it },
                    placeholder = { Text(text = "HTTP 端口（默认 47989）") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText.orEmpty(),
                        style = PicoTheme.typography.bodySmall,
                        color = EnchronVibrant.destructiveColor
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.isDiscovering) "正在扫描局域网…" else "局域网发现",
                        style = PicoTheme.typography.bodyMedium,
                        color = EnchronVibrant.secondaryText
                    )
                    Button(
                        onClick = {
                            if (state.isDiscovering) coordinator.stopDiscovery() else coordinator.startDiscovery()
                        },
                        size = ButtonDefaults.Small,
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = if (state.isDiscovering) "停止" else "扫描")
                    }
                }
                if (state.hosts.isEmpty()) {
                    Text(
                        text = "请确认 Sunshine 或 GameStream 主机已开启且位于同一局域网。",
                        style = PicoTheme.typography.bodySmall,
                        color = EnchronVibrant.tertiaryText
                    )
                } else {
                    state.hosts.forEach { host ->
                        ListItem(
                            headlineContent = { Text(text = host.displayName) },
                            supportingContent = { Text(text = "${host.address}:${host.httpPort}") },
                            leadingContent = { EnchronIconView(icon = EnchronIcons.DesktopHost, contentDescription = null) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .enchronGazeHighlight()
                                .clickable {
                                    scope.launch(Dispatchers.IO) { coordinator.refreshAppList(host.id) }
                                    onDismiss()
                                }
                        )
                    }
                }
            }
        }
    }
}
