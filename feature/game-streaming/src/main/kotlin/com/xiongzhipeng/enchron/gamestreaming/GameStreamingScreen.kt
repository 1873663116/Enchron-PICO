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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.res.stringResource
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
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronSkeletonCard
import com.xiongzhipeng.enchron.designsystem.EnchronSkeletonVariant
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronTextSegmentedCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.R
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

    LaunchedEffect(selectedHost?.id, selectedHost?.paired) {
        val target = selectedHost
        if (target != null && target.paired && state.apps.isEmpty() && !state.isLoadingApps) {
            withContext(Dispatchers.IO) {
                coordinator.refreshAppList(target.id)
            }
        }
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
                                        contentDescription = stringResource(R.string.str_entry_841d07),
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                    )
                                }
                            } else {
                                {
                                    EnchronIconView(
                                        icon = EnchronIcons.Lock,
                                        contentDescription = stringResource(R.string.str_entry_08d2e5),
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
                        contentDescription = stringResource(R.string.str_more_d47d7c),
                        onClick = { sidebarVisible = !sidebarVisible }
                    )
                },
                title = {
                    Text(
                        text = selectedHost?.displayName ?: stringResource(R.string.str_moonlight_791916),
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
                            Text(text = stringResource(R.string.str_entry_6bb95a))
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
                        title = stringResource(R.string.pico_moonlight_status),
                        detail = state.statusMessage.orEmpty(),
                        tag = "MoonlightStatusBanner"
                    )
                }

                if (selectedHost != null && !selectedHost.paired) {
                    EnchronStatusBanner(
                        title = stringResource(R.string.str_entry_08d2e5),
                        detail = stringResource(R.string.str_pin_sunshine_web_ui_c6d1ce),
                        actionLabel = stringResource(R.string.str_entry_7d1042),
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
                        title = stringResource(R.string.pico_streaming_app, state.session.activeAppTitle),
                        detail = "${state.session.width}×${state.session.height} @ ${state.session.fps}fps · RTT ${state.session.rttMs}ms",
                        actionLabel = stringResource(R.string.str_disconnected_04dfac),
                        onAction = { coordinator.disconnectStream(quitHostApp = false) },
                        tag = "MoonlightLiveHud"
                    )
                    if (state.session.rttMs >= 60) {
                        EnchronStatusBanner(
                            title = stringResource(R.string.str_entry_ec3820),
                            detail = stringResource(R.string.str_entry_844bbd),
                            modifier = Modifier.semantics { testTag = "Stream-Session-networkHint" }
                        )
                    }
                }

                if (selectedHost == null || !selectedHost.paired) {
                    EnchronEmptyState(
                        icon = EnchronIcons.Lock,
                        title = stringResource(R.string.pico_host_unpaired_title),
                        description = stringResource(R.string.str_entry_fc8ead),
                        actionLabel = stringResource(R.string.str_entry_7d1042),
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
                            minItemWidth = DesignTokens.Card.posterWidth
                        ) {
                            if (state.isLoadingApps && state.apps.isEmpty()) {
                                repeat(3) {
                                    EnchronSkeletonCard(
                                        variant = EnchronSkeletonVariant.POSTER,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            } else {
                                PriorityAppSlot(
                                    label = stringResource(R.string.pico_steam_big_picture),
                                    icon = EnchronIcons.BrandMoonlight,
                                    app = steamApp,
                                    onLaunch = { app ->
                                        coordinator.startStream(selectedHost.id, app)
                                        onLaunchStreamWindow()
                                    }
                                )
                                PriorityAppSlot(
                                    label = stringResource(R.string.str_entry_f48d33),
                                    icon = EnchronIcons.DesktopHost,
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
                                            hoverMetaLeading = if (app.isHdrSupported) stringResource(R.string.pico_hdr) else null,
                                            fallbackIcon = EnchronIcons.DesktopHost,
                                            cardWidth = DesignTokens.Card.posterWidth,
                                            cardHeight = DesignTokens.Card.posterHeight,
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
                                                    title = { Text(text = stringResource(R.string.str_entry_330223)) },
                                                    leadingIcon = { EnchronIconView(icon = EnchronIcons.Delete, contentDescription = null) },
                                                    modifier = Modifier.semantics { testTag = "Stream-AppCard-remove-${app.id}" },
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
            onDismissRequest = { coordinator.cancelPairing() },
            title = {
                Text(
                    text = stringResource(R.string.pico_enter_pin_on_host),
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
                        text = stringResource(R.string.str_pin_sunshine_web_ui_c6d1ce),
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
                    CircularProgressIndicator()
                    Button(
                        onClick = { coordinator.cancelPairing() },
                        colors = EnchronButtonStyles.neutral(),
                        modifier = Modifier.semantics { testTag = "MoonlightPairingCancelButton" }
                    ) {
                        Text(text = stringResource(R.string.str_entry_2cd0f3))
                    }
                }
            }
        )
    }
}

@Composable
private fun PriorityAppSlot(
    label: String,
    icon: EnchronIcon,
    app: MoonlightAppEntry?,
    onLaunch: (MoonlightAppEntry) -> Unit
) {
    if (app != null) {
        EnchronMediaCard(
            title = label,
            subtitle = null,
            fallbackIcon = icon,
            cardWidth = DesignTokens.Card.posterWidth,
            cardHeight = DesignTokens.Card.posterHeight,
            tag = "MoonlightApp_${app.id}",
            onClick = { onLaunch(app) }
        )
    } else {
        Box(
            modifier = Modifier
                .width(DesignTokens.Card.posterWidth)
                .height(DesignTokens.Card.posterHeight)
                .alpha(0.55f)
                .clip(DesignTokens.ShapeToken.card)
                .background(DesignTokens.Surface.detailLightCardFill)
                .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.detailLightDivider, DesignTokens.ShapeToken.card)
                .padding(DesignTokens.Spacing.md),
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
                    text = stringResource(R.string.pico_host_app_unavailable),
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.tertiaryText
                )
            }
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
    val connectFailedMsg = stringResource(R.string.str_entry_b0fef5)

    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = null,
        title = { Text(text = stringResource(R.string.str_entry_03c9fc)) },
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
                    Text(text = stringResource(R.string.str_entry_2cd0f3))
                }
                if (manualMode) {
                    Button(
                        enabled = !isProbing && address.isNotBlank(),
                        modifier = Modifier.semantics { testTag = "MoonlightAddHostConnectButton" },
                        onClick = {
                            errorText = null
                            val cleanAddr = address.trim()
                            val portRaw = portText.trim()
                            val port = if (portRaw.isEmpty()) 47989 else portRaw.toIntOrNull()
                            if (port == null || port !in 1..65535) {
                                errorText = "$connectFailedMsg ($cleanAddr:$portRaw)"
                                return@Button
                            }
                            isProbing = true
                            scope.launch {
                                val host = withContext(Dispatchers.IO) {
                                    coordinator.addOrProbeHost(cleanAddr, port)
                                }
                                isProbing = false
                                if (host != null) {
                                    onDismiss()
                                } else {
                                    errorText = "$connectFailedMsg ($cleanAddr:$port)"
                                }
                            }
                        }
                    ) {
                        Text(text = stringResource(R.string.str_connect_1a2303))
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
                labels = listOf(
                    stringResource(R.string.str_entry_8e7454),
                    stringResource(R.string.str_entry_ddfe2c)
                ),
                selectedIndex = if (manualMode) 1 else 0,
                onSelect = { idx ->
                    if (idx == 0) {
                        manualMode = false
                        if (!state.isDiscovering) coordinator.startDiscovery()
                    } else {
                        manualMode = true
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTag = "MoonlightAddHostModeSegment" }
            )

            if (manualMode) {
                TextField(
                    value = address,
                    onValueChange = { address = it },
                    placeholder = { Text(text = stringResource(R.string.pico_host_ip_or_domain)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "MoonlightHostAddressField" }
                )
                TextField(
                    value = portText,
                    onValueChange = { portText = it },
                    placeholder = { Text(text = stringResource(R.string.pico_http_port_placeholder)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { testTag = "MoonlightHostPortField" }
                )
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText.orEmpty(),
                        style = PicoTheme.typography.bodySmall,
                        color = EnchronVibrant.destructiveColor,
                        modifier = Modifier.semantics { testTag = "MoonlightAddHostError" }
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.isDiscovering) {
                            CircularProgressIndicator()
                        }
                        Text(
                            text = stringResource(
                                if (state.isDiscovering) R.string.pico_scanning_lan else R.string.pico_lan_discovery
                            ),
                            style = PicoTheme.typography.bodyMedium,
                            color = EnchronVibrant.secondaryText
                        )
                    }
                    Button(
                        onClick = {
                            if (state.isDiscovering) coordinator.stopDiscovery() else coordinator.startDiscovery()
                        },
                        size = ButtonDefaults.Small,
                        colors = EnchronButtonStyles.neutral()
                    ) {
                        Text(text = stringResource(if (state.isDiscovering) R.string.pico_stop else R.string.pico_scan))
                    }
                }
                if (state.hosts.isEmpty()) {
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
                            .semantics { testTag = "Stream-Discovery-list" }
                    ) {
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
                                    .semantics { testTag = "Stream-Discovery-row-${host.displayName}" }
                            )
                        }
                    }
                }
            }
        }
    }
}
