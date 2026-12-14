package com.xiongzhipeng.enchron.mediaserver

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.CircularProgressIndicator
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
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.foundation.customscoll.rememberSpatialScrollBehavior
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.EnchronArtworkImage
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEmptyState
import com.xiongzhipeng.enchron.designsystem.EnchronExpandableSearchField
import com.xiongzhipeng.enchron.designsystem.EnchronFloatingGlassCircleButton
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronMediaCard
import com.xiongzhipeng.enchron.designsystem.EnchronSidebarSplitLayout
import com.xiongzhipeng.enchron.designsystem.EnchronStatusBanner
import com.xiongzhipeng.enchron.designsystem.EnchronTextSegmentedCapsule
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import com.xiongzhipeng.enchron.playback.PlaybackLaunchQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class MediaServerLevelSnapshot(
    val showHomeShelves: Boolean,
    val homeShelves: List<MediaServerHomeShelf>,
    val items: List<MediaServerItem>,
    val searchQuery: String
)

@Composable
fun MediaServerScreen(
    controller: MediaServerController,
    onPlayQueue: (PlaybackLaunchQueue) -> Unit,
    modifier: Modifier = Modifier,
    filterKind: MediaServerKind? = null
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredServers = remember(state.servers, filterKind) {
        if (filterKind == null) state.servers else state.servers.filter { it.kind == filterKind }
    }

    LaunchedEffect(filterKind, filteredServers) {
        val currentSelected = state.selectedServerId
        val matchesCurrent = filteredServers.any { it.id == currentSelected }
        if (!matchesCurrent && filteredServers.isNotEmpty()) {
            controller.selectServer(filteredServers.first().id)
        }
    }

    val brandName = when (filterKind) {
        MediaServerKind.EMBY -> stringResource(R.string.str_emby_745833)
        MediaServerKind.PLEX -> stringResource(R.string.str_plex_f9624f)
        MediaServerKind.JELLYFIN -> stringResource(R.string.str_jellyfin_8e03b3)
        null -> stringResource(R.string.str_media_library_3b414f)
    }
    val brandIcon = when (filterKind) {
        MediaServerKind.EMBY -> EnchronIcons.BrandEmby
        MediaServerKind.PLEX -> EnchronIcons.BrandPlex
        MediaServerKind.JELLYFIN -> EnchronIcons.BrandJellyfin
        null -> EnchronIcons.LibraryStackFilled
    }

    if (filteredServers.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .enchronContentPane()
                .semantics { testTag = "MediaServerScreen" },
            contentAlignment = Alignment.Center
        ) {
            InlineMediaServerSignInCard(
                kind = filterKind ?: MediaServerKind.EMBY,
                brandName = brandName,
                brandIcon = brandIcon,
                controller = controller
            )
        }
        return
    }

    val activeBundle = state.detailBundle?.takeIf { filterKind == null || it.item.serverKind == filterKind }
        ?: state.selectedItemDetail?.takeIf { filterKind == null || it.serverKind == filterKind }?.let {
            MediaServerDetailBundle(
                item = it,
                primaryPlaybackItem = it.takeIf { item -> item.versions.isNotEmpty() }
            )
        }

    val activeServer = filteredServers.firstOrNull { it.id == state.selectedServerId } ?: filteredServers.first()
    val displayedItems = remember(state.items, state.homeShelves, searchQuery, state.sortAlphabetical, state.selectedLibraryId) {
        val q = searchQuery.trim()
        val sourceList = if (state.selectedLibraryId != null) {
            state.items
        } else {
            state.homeShelves.flatMap { it.items }.distinctBy { it.id }
        }
        val matched = if (q.isEmpty()) sourceList else sourceList.filter { it.title.contains(q, ignoreCase = true) }
        if (state.sortAlphabetical) matched.sortedBy { it.title.lowercase() } else matched
    }

    EnchronSidebarSplitLayout(
        sidebarVisible = sidebarVisible && activeBundle == null,
        modifier = modifier.semantics { testTag = "MediaServerScreen" },
        sidebar = {
            Column(modifier = Modifier.fillMaxSize()) {
                SideNavigation(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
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
                                text = activeServer.displayName,
                                style = PicoTheme.typography.titleLarge,
                                color = EnchronVibrant.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
                    ) {
                        SideNavigationItem(
                            selected = state.selectedLibraryId == null,
                            leading = {
                                EnchronIconView(icon = EnchronIcons.HomeFilled, contentDescription = null)
                            },
                            modifier = Modifier
                                .enchronGazeHighlight()
                                .clickable {
                                    searchQuery = ""
                                    controller.selectServer(activeServer.id)
                                }
                                .semantics { testTag = "ServerRow_${activeServer.id}" }
                        ) {
                            Text(
                                text = stringResource(R.string.str_home_3a7869),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        state.libraries.forEach { lib ->
                            SideNavigationItem(
                                selected = lib.id == state.selectedLibraryId,
                                leading = {
                                    EnchronIconView(icon = EnchronIcons.LibraryStackFilled, contentDescription = null)
                                },
                                modifier = Modifier
                                    .enchronGazeHighlight()
                                    .clickable {
                                        searchQuery = ""
                                        controller.selectLibrary(lib.id)
                                    }
                                    .semantics { testTag = "LibraryRow_${lib.id}" }
                            ) {
                                Text(
                                    text = lib.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(DesignTokens.Stroke.subtle)
                        .background(DesignTokens.Surface.detailLightDivider)
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = DesignTokens.SourceSidebar.listPaddingH,
                            vertical = DesignTokens.Spacing.sm
                        )
                ) {
                    SideNavigationItem(
                        selected = false,
                        leading = {
                            EnchronIconView(icon = EnchronIcons.SignOut, contentDescription = null)
                        },
                        modifier = Modifier
                            .enchronGazeHighlight()
                            .clickable { controller.removeServer(activeServer.id) }
                            .semantics { testTag = "MediaServerSignOut" }
                    ) {
                        Text(
                            text = stringResource(R.string.str_sign_out_0b184b),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    ) {
        LevelContent(
            levelKey = activeBundle?.item?.id,
            data = activeBundle,
            isReady = true,
            modifier = Modifier.fillMaxSize()
        ) { activeDetailId, detailBundle ->
            if (activeDetailId != null && detailBundle != null) {
                MediaItemDetailView(
                    bundle = detailBundle,
                    onBack = { controller.closeItemDetail() },
                    onSelectSeason = { controller.selectDetailSeason(it) },
                    onOpenRelated = { controller.openItemDetail(it) },
                    onPlayTarget = { targetItem, version ->
                        scope.launch {
                            val siblings = if (detailBundle.episodes.any { it.id == targetItem.id }) {
                                detailBundle.episodes
                            } else {
                                emptyList()
                            }
                            controller.preparePlaybackQueue(targetItem, version, siblings)?.let(onPlayQueue)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .enchronContentPane()
                ) {
                    val activeLibraryTitle = state.libraries.firstOrNull { it.id == state.selectedLibraryId }?.title
                        ?: stringResource(R.string.str_home_3a7869)
                    TitleBar(
                        leadingActions = {
                            EnchronCircleIconButton(
                                icon = if (sidebarVisible) EnchronIcons.SidebarVisible else EnchronIcons.SidebarHidden,
                                contentDescription = stringResource(R.string.pico_toggle_sidebar),
                                tag = "MediaServerSidebarToggleButton",
                                onClick = { sidebarVisible = !sidebarVisible }
                            )
                        },
                        title = {
                            Text(
                                text = if (searchQuery.isNotBlank()) stringResource(R.string.str_search_49c266) else activeLibraryTitle,
                                style = PicoTheme.typography.titleLarge,
                                color = EnchronVibrant.primaryText,
                                maxLines = 1
                            )
                        },
                        trailingActions = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Interactive.buttonSpacing),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (searchQuery.isBlank() && state.selectedLibraryId != null) {
                                    EnchronTextSegmentedCapsule(
                                        labels = listOf(
                                            stringResource(R.string.pico_sort_recently_added),
                                            stringResource(R.string.pico_sort_alphabetical)
                                        ),
                                        selectedIndex = if (state.sortAlphabetical) 1 else 0,
                                        onSelect = { controller.setSortAlphabetical(it == 1) },
                                        modifier = Modifier
                                            .width(DesignTokens.Interactive.mediaServerSortSegmentWidth)
                                            .semantics { testTag = "MediaServerSortSegment" }
                                    )
                                }
                                EnchronExpandableSearchField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = stringResource(R.string.str_search_49c266),
                                    tag = "MediaServerSearchField"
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
                        if (!state.errorMessage.isNullOrBlank()) {
                            EnchronStatusBanner(
                                title = stringResource(R.string.pico_server_error),
                                detail = state.errorMessage.orEmpty(),
                                isError = true,
                                tag = "MediaServerErrorBanner"
                            )
                        }

                        val mediaServerLevelSnapshot = MediaServerLevelSnapshot(
                            showHomeShelves = state.selectedLibraryId == null && searchQuery.isBlank(),
                            homeShelves = state.homeShelves,
                            items = displayedItems,
                            searchQuery = searchQuery
                        )
                        LevelContent(
                            levelKey = "${activeServer.id}:${state.selectedLibraryId ?: "home"}",
                            data = mediaServerLevelSnapshot,
                            isReady = !state.isLoading,
                            placeholder = {},
                            modifier = Modifier.weight(1f)
                        ) { _, snap ->
                            if (snap.showHomeShelves) {
                                if (snap.homeShelves.isEmpty()) {
                                    EnchronEmptyState(
                                        icon = brandIcon,
                                        title = stringResource(R.string.pico_nothing_on_home),
                                        description = stringResource(R.string.str_no_media_here_yet_51a5d3)
                                    )
                                } else {
                                    val shelfScroll = rememberSpatialScrollBehavior()
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .enchronVerticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xl)
                                    ) {
                                        snap.homeShelves.forEach { shelf ->
                                            val shelfTitle = when {
                                                shelf.id == "continue" -> stringResource(R.string.str_continue_watching_34d8eb)
                                                shelf.id == "nextup" -> stringResource(R.string.str_next_up_66aa33)
                                                shelf.id.startsWith("latest_") -> {
                                                    val libTitle = state.libraries.firstOrNull { "latest_${it.id}" == shelf.id }?.title
                                                        ?: shelf.title.removePrefix("Recently Added in ").ifBlank { shelf.title }
                                                    stringResource(R.string.str_recently_added_in_e886ce, libTitle)
                                                }
                                                else -> shelf.title
                                            }
                                            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
                                                Text(
                                                    text = shelfTitle,
                                                    style = PicoTheme.typography.titleMedium,
                                                    color = EnchronVibrant.headlineText
                                                )
                                                LazyRow(
                                                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Card.gridSpacing),
                                                    contentPadding = PaddingValues(end = DesignTokens.Spacing.md),
                                                    flingBehavior = shelfScroll
                                                ) {
                                                    items(shelf.items, key = { "${shelf.id}_${it.id}" }) { item ->
                                                        val rawProgress = if (item.runtimeUs > 0L) {
                                                            item.resumePositionUs.toDouble() / item.runtimeUs.toDouble()
                                                        } else null
                                                        val posterState = GridCardPosterState.create(
                                                            artworkUrl = item.primaryArtworkUrl,
                                                            watchedProgress = rawProgress,
                                                            unplayedCount = item.unplayedCount
                                                        )
                                                        val progress = posterState.watchedProgress?.toFloat() ?: 0f
                                                        if (shelf.isStillShelf) {
                                                            EnchronMediaCard(
                                                                title = item.title,
                                                                subtitle = item.seriesName ?: item.year?.toString(),
                                                                artworkUrl = item.thumbUrl ?: item.backdropUrl ?: item.primaryArtworkUrl,
                                                                fallbackIcon = brandIcon,
                                                                watchedFraction = progress,
                                                                cardWidth = DesignTokens.Card.stillWidth,
                                                                cardHeight = DesignTokens.Card.stillHeight,
                                                                onClick = { controller.openItemDetail(item) }
                                                            )
                                                        } else {
                                                            EnchronMediaCard(
                                                                title = item.title,
                                                                subtitle = item.year?.toString(),
                                                                badge = posterState.unplayedCount?.toString(),
                                                                badgeAlwaysVisible = true,
                                                                artworkUrl = posterState.artworkUrl,
                                                                fallbackIcon = brandIcon,
                                                                watchedFraction = progress,
                                                                cardWidth = DesignTokens.Card.posterWidth,
                                                                cardHeight = DesignTokens.Card.posterHeight,
                                                                onClick = { controller.openItemDetail(item) }
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(DesignTokens.Spacing.xl))
                                    }
                                }
                            } else if (snap.items.isEmpty()) {
                                EnchronEmptyState(
                                    icon = brandIcon,
                                    title = stringResource(
                                        if (snap.searchQuery.isNotBlank()) R.string.pico_no_matching_titles else R.string.pico_library_is_empty
                                    ),
                                    description = stringResource(
                                        if (snap.searchQuery.isNotBlank()) R.string.str_no_titles_852dd4 else R.string.str_no_media_here_yet_51a5d3
                                    )
                                )
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .enchronVerticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xl)
                                ) {
                                    FlowGridLayout(
                                        modifier = Modifier.fillMaxWidth(),
                                        minItemWidth = DesignTokens.Card.posterWidth
                                    ) {
                                        snap.items.forEach { item ->
                                            val rawProgress = if (item.runtimeUs > 0L) {
                                                item.resumePositionUs.toDouble() / item.runtimeUs.toDouble()
                                            } else null
                                            val posterState = GridCardPosterState.create(
                                                artworkUrl = item.primaryArtworkUrl,
                                                watchedProgress = rawProgress,
                                                unplayedCount = item.unplayedCount
                                            )
                                            val progress = posterState.watchedProgress?.toFloat() ?: 0f
                                            EnchronMediaCard(
                                                title = item.title,
                                                subtitle = item.year?.toString(),
                                                badge = posterState.unplayedCount?.toString(),
                                                badgeAlwaysVisible = true,
                                                artworkUrl = posterState.artworkUrl,
                                                fallbackIcon = brandIcon,
                                                watchedFraction = progress,
                                                cardWidth = DesignTokens.Card.posterWidth,
                                                cardHeight = DesignTokens.Card.posterHeight,
                                                tag = "ServerItem_${item.id}",
                                                onClick = { controller.openItemDetail(item) }
                                            )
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

@Composable
private fun InlineMediaServerSignInCard(
    kind: MediaServerKind,
    brandName: String,
    brandIcon: com.xiongzhipeng.enchron.designsystem.EnchronIcon,
    controller: MediaServerController
) {
    var serverAddress by rememberSaveable(kind) { mutableStateOf("") }
    var username by rememberSaveable(kind) { mutableStateOf("") }
    var password by remember(kind) { mutableStateOf("") }
    var plexToken by remember(kind) { mutableStateOf("") }
    var isConnecting by remember(kind) { mutableStateOf(false) }
    var errorText by remember(kind) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val cardWidth = if (kind == MediaServerKind.PLEX) {
        DesignTokens.SignIn.plexCardWidth
    } else {
        DesignTokens.SignIn.standardCardWidth
    }
    val canSubmit = !isConnecting && serverAddress.trim().isNotEmpty() && when (kind) {
        MediaServerKind.PLEX -> plexToken.trim().isNotEmpty()
        MediaServerKind.EMBY, MediaServerKind.JELLYFIN -> username.trim().isNotEmpty()
    }

    Column(
        modifier = Modifier
            .width(cardWidth)
            .clip(DesignTokens.ShapeToken.card)
            .background(DesignTokens.Surface.detailLightCardFill)
            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.detailLightDivider, DesignTokens.ShapeToken.card)
            .padding(DesignTokens.Spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        EnchronIconView(
            icon = brandIcon,
            contentDescription = null,
            tint = EnchronVibrant.primaryText,
            modifier = Modifier.size(DesignTokens.SignIn.brandIconSize)
        )
        Text(
            text = stringResource(R.string.str_connect_to_5f51bf, brandName),
            style = PicoTheme.typography.headlineSmall,
            color = EnchronVibrant.headlineText
        )
        TextField(
            value = serverAddress,
            onValueChange = { serverAddress = it },
            placeholder = { Text(text = stringResource(R.string.pico_server_address_placeholder)) },
            modifier = Modifier.fillMaxWidth()
        )
        if (kind == MediaServerKind.PLEX) {
            TextField(
                value = plexToken,
                onValueChange = { plexToken = it },
                placeholder = { Text(text = stringResource(R.string.pico_x_plex_token)) },
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            TextField(
                value = username,
                onValueChange = { username = it },
                placeholder = { Text(text = stringResource(R.string.str_username_e3b89e)) },
                modifier = Modifier.fillMaxWidth()
            )
            TextField(
                value = password,
                onValueChange = { password = it },
                placeholder = { Text(text = stringResource(R.string.str_password_e7cf3e)) },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (!errorText.isNullOrBlank()) {
            Text(
                text = errorText.orEmpty(),
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.destructiveColor,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Button(
            enabled = canSubmit,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                isConnecting = true
                errorText = null
                val rawAddress = serverAddress.trim().trimEnd('/')
                val normalizedUrl = if (rawAddress.contains("://")) rawAddress else "http://$rawAddress"
                val label = normalizedUrl.substringAfter("://").substringBefore('/')
                val id = "${kind.name.lowercase()}_${normalizedUrl.hashCode().toUInt()}"
                val baseCfg = MediaServerConfig(
                    id = id,
                    kind = kind,
                    displayName = label,
                    baseUrl = normalizedUrl
                )
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (kind == MediaServerKind.PLEX) {
                                Triple(baseCfg, plexToken.trim(), "")
                            } else {
                                val auth = controller.authenticateServer(baseCfg, username.trim(), password)
                                Triple(baseCfg.copy(userId = auth.userId), auth.accessToken, auth.userId)
                            }
                        }
                    }
                    isConnecting = false
                    result.onSuccess { (cfg, token, uid) ->
                        controller.addOrUpdateServer(cfg, accessToken = token, username = username.trim(), userId = uid)
                        controller.selectServer(cfg.id)
                    }.onFailure { err ->
                        errorText = err.message ?: err.javaClass.simpleName
                    }
                }
            }
        ) {
            if (isConnecting) {
                CircularProgressIndicator()
            } else {
                Text(text = stringResource(R.string.str_connect_1a2303))
            }
        }
    }
}

@Composable
private fun StaggeredDetailLayer(
    revealed: Boolean,
    layerIndex: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val delayMs = layerIndex * DesignTokens.EmbyDetail.entranceStaggerMs
    val alpha by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(
            durationMillis = DesignTokens.EmbyDetail.entranceDurationMs,
            delayMillis = if (revealed) delayMs else 0,
            easing = FastOutSlowInEasing
        ),
        label = "DetailLayerAlpha_$layerIndex"
    )
    val offsetY by animateDpAsState(
        targetValue = if (revealed) DesignTokens.Window.zero else DesignTokens.EmbyDetail.entranceTravel,
        animationSpec = tween(
            durationMillis = DesignTokens.EmbyDetail.entranceDurationMs,
            delayMillis = if (revealed) delayMs else 0,
            easing = FastOutSlowInEasing
        ),
        label = "DetailLayerOffset_$layerIndex"
    )
    Box(
        modifier = modifier
            .offset(y = offsetY)
            .alpha(alpha)
    ) {
        content()
    }
}

@Composable
private fun MediaItemDetailView(
    bundle: MediaServerDetailBundle,
    onBack: () -> Unit,
    onSelectSeason: (String) -> Unit,
    onOpenRelated: (MediaServerItem) -> Unit,
    onPlayTarget: (MediaServerItem, MediaServerVersion?) -> Unit,
    modifier: Modifier = Modifier
) {
    val item = bundle.item
    val primaryTarget = bundle.primaryPlaybackItem ?: item.takeIf {
        it.versions.isNotEmpty() || it.kind == MediaServerItemKind.MOVIE || it.kind == MediaServerItemKind.EPISODE
    }
    var selectedVersionId by remember(item.id, primaryTarget?.id) {
        mutableStateOf(primaryTarget?.versions?.firstOrNull()?.id)
    }
    val selectedVersion = remember(primaryTarget, selectedVersionId) {
        primaryTarget?.versions?.firstOrNull { it.id == selectedVersionId }
            ?: primaryTarget?.versions?.firstOrNull()
    }

    var overviewExpanded by remember(item.id) { mutableStateOf(false) }
    var versionMenuExpanded by remember(item.id) { mutableStateOf(false) }
    var seasonMenuExpanded by remember(item.id) { mutableStateOf(false) }

    var backdropRevealed by remember(item.id) { mutableStateOf(false) }
    var contentRevealed by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(item.id) {
        backdropRevealed = false
        contentRevealed = false
        backdropRevealed = true
        delay(DesignTokens.EmbyDetail.heroEntranceDelayMs.toLong())
        contentRevealed = true
    }

    val backdropAlpha by animateFloatAsState(
        targetValue = if (backdropRevealed) 1f else 0f,
        animationSpec = tween(
            durationMillis = DesignTokens.EmbyDetail.backdropEntranceDurationMs,
            easing = FastOutSlowInEasing
        ),
        label = "DetailBackdropEntrance"
    )

    val scrollState = rememberScrollState()
    val rowFling = rememberSpatialScrollBehavior()
    val density = LocalDensity.current

    val actors = remember(item.people) {
        item.people.filter { it.type.equals("Actor", ignoreCase = true) || it.type.isNullOrBlank() }
    }
    val directors = remember(item.people) {
        item.people.filter { it.type.equals("Director", ignoreCase = true) }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .enchronContentPane()
            .semantics { testTag = "MediaItemDetailView" }
    ) {
        val heroHeight = maxOf(
            DesignTokens.EmbyDetail.heroMinimumHeight,
            maxHeight * DesignTokens.EmbyDetail.heroHeightFraction
        )
        val travelPx = with(density) { (heroHeight + DesignTokens.Spacing.xxl).toPx() }.coerceAtLeast(1f)
        val scrollProgress = (scrollState.value.toFloat() / travelPx).coerceIn(0f, 1f)
        val backdropScrollOpacity = (1f - (scrollProgress / DesignTokens.EmbyDetail.backdropFadeFraction).coerceIn(0f, 1f))
        val heroScrollOpacity = (1f - scrollProgress).coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(backdropAlpha * backdropScrollOpacity)
        ) {
            EnchronArtworkImage(
                url = item.backdropUrl ?: item.primaryArtworkUrl,
                contentDescription = item.title,
                fallbackIcon = EnchronIcons.MediaPlaceholder
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .enchronVerticalScroll(scrollState)
                .padding(horizontal = DesignTokens.EmbyDetail.detailHorizontalPadding),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.EmbyDetail.detailSectionSpacing)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = heroHeight)
                    .alpha(heroScrollOpacity),
                contentAlignment = Alignment.BottomStart
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.radialGradient(
                                0.0f to DesignTokens.Surface.playerBackdrop.copy(alpha = DesignTokens.EmbyDetail.titleWashStrength),
                                0.55f to DesignTokens.Surface.playerBackdrop.copy(alpha = DesignTokens.EmbyDetail.titleWashStrength * 0.45f),
                                1.0f to Color.Transparent
                            )
                        )
                        .padding(
                            top = DesignTokens.EmbyDetail.topContentInset,
                            bottom = DesignTokens.EmbyDetail.heroBottomPadding
                        ),
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md, Alignment.Bottom)
                ) {
                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 0) {
                    if (!item.logoUrl.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .widthIn(max = DesignTokens.EmbyDetail.logoMaxWidth)
                                .heightIn(max = DesignTokens.EmbyDetail.logoMaxHeight)
                        ) {
                            EnchronArtworkImage(
                                url = item.logoUrl,
                                contentDescription = item.title,
                                fallbackIcon = EnchronIcons.MediaPlaceholder,
                                contentScale = ContentScale.Fit
                            )
                        }
                    } else {
                        Text(
                            text = item.title,
                            style = PicoTheme.typography.headlineLarge.copy(
                                fontSize = DesignTokens.TypographySizes.detailHeroTitle,
                                fontWeight = FontWeight.Bold
                            ),
                            color = DesignTokens.Surface.detailHeroTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 1) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val kindLabel = formatKindLabel(item.kind)
                        val kindAndGenres = buildList {
                            add(kindLabel)
                            item.genres.take(3).forEach { add(it) }
                        }.joinToString(" · ")
                        Text(
                            text = kindAndGenres,
                            style = PicoTheme.typography.titleSmall,
                            color = DesignTokens.Surface.accessoryText
                        )
                        if (!item.officialRating.isNullOrBlank()) {
                            DetailMetadataBadge(label = item.officialRating)
                        }
                    }
                }

                if (item.overview.isNotBlank()) {
                    StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 2) {
                        Column(
                            modifier = Modifier.widthIn(max = DesignTokens.EmbyDetail.overviewMaxWidth),
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.EmbyDetail.overviewExpandToggleTopPadding)
                        ) {
                            Text(
                                text = item.overview,
                                style = PicoTheme.typography.bodyLarge,
                                color = DesignTokens.Surface.accessoryText,
                                maxLines = if (overviewExpanded) Int.MAX_VALUE else 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (item.overview.length > 140) {
                                Text(
                                    text = stringResource(
                                        if (overviewExpanded) R.string.str_show_less_0264d7 else R.string.str_show_more_ba8a80
                                    ),
                                    style = PicoTheme.typography.labelLarge,
                                    color = DesignTokens.Surface.detailHeroTitle,
                                    modifier = Modifier.clickable { overviewExpanded = !overviewExpanded }
                                )
                            }
                        }
                    }
                }

                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 3) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val summaryParts = buildList {
                            item.year?.let { add(it.toString()) }
                            val effectiveRuntime = item.runtimeUs.takeIf { it > 0L } ?: primaryTarget?.runtimeUs ?: 0L
                            if (effectiveRuntime > 0L) add(formatRuntimeUs(effectiveRuntime))
                            item.communityRating?.let { add("★ %.1f".format(it)) }
                        }
                        if (summaryParts.isNotEmpty()) {
                            Text(
                                text = summaryParts.joinToString(" · "),
                                style = PicoTheme.typography.labelLarge,
                                color = DesignTokens.Surface.supportingText
                            )
                        }
                        selectedVersion?.videoResolution?.takeIf { it.isNotBlank() }?.let {
                            DetailMetadataBadge(label = it)
                        }
                        selectedVersion?.videoRange?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }?.let {
                            DetailMetadataBadge(label = it)
                        }
                        selectedVersion?.videoCodec?.takeIf { it.isNotBlank() }?.let {
                            DetailMetadataBadge(label = it)
                        }
                    }
                }

                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 4) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (primaryTarget != null) {
                                Button(
                                    onClick = { onPlayTarget(primaryTarget, selectedVersion) },
                                    leadingIcon = {
                                        EnchronIconView(
                                            icon = EnchronIcons.PlayFilled,
                                            contentDescription = null,
                                            modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
                                        )
                                    },
                                    modifier = Modifier.semantics { testTag = "DetailPrimaryPlayButton" }
                                ) {
                                    Text(text = stringResource(R.string.pico_play))
                                }
                                if (primaryTarget.versions.size > 1 && selectedVersion != null) {
                                    Box {
                                        Button(
                                            onClick = { versionMenuExpanded = true },
                                            colors = EnchronButtonStyles.neutral(),
                                            trailingIcon = {
                                                EnchronIconView(
                                                    icon = EnchronIcons.ChevronDown,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                                )
                                            },
                                            modifier = Modifier.widthIn(max = DesignTokens.Interactive.versionPickerMaxWidth)
                                        ) {
                                            Text(
                                                text = selectedVersion.name,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (versionMenuExpanded) {
                                            Menu(
                                                onDismissRequest = { versionMenuExpanded = false },
                                                positionProvider = rememberMenuPositionProvider(
                                                    horizontalPlacement = HorizontalPlacement.alignStart(),
                                                    verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow)
                                                )
                                            ) {
                                                primaryTarget.versions.forEach { ver ->
                                                    val mb = ver.sizeBytes / (1024L * 1024L)
                                                    MenuItem(
                                                        title = { Text(text = ver.name) },
                                                        subtitle = {
                                                            Text(
                                                                text = stringResource(
                                                                    R.string.pico_version_size_mb,
                                                                    ver.container.uppercase(),
                                                                    mb
                                                                )
                                                            )
                                                        },
                                                        trailingIcon = if (ver.id == selectedVersion.id) {
                                                            {
                                                                EnchronIconView(
                                                                    icon = EnchronIcons.Check,
                                                                    contentDescription = null,
                                                                    modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                                                )
                                                            }
                                                        } else null,
                                                        onClick = {
                                                            selectedVersionId = ver.id
                                                            versionMenuExpanded = false
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (actors.isNotEmpty() || directors.isNotEmpty()) {
                            Column(
                                modifier = Modifier.widthIn(max = DesignTokens.EmbyDetail.creditMaxWidth),
                                verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs),
                                horizontalAlignment = Alignment.End
                            ) {
                                if (actors.isNotEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.pico_starring_format,
                                            actors.take(3).joinToString(", ") { it.name }
                                        ),
                                        style = PicoTheme.typography.bodySmall,
                                        color = DesignTokens.Surface.supportingText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (directors.isNotEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.pico_directed_by_format,
                                            directors.take(2).joinToString(", ") { it.name }
                                        ),
                                        style = PicoTheme.typography.bodySmall,
                                        color = DesignTokens.Surface.supportingText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }

            if (bundle.seasons.isNotEmpty() || bundle.episodes.isNotEmpty()) {
                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 5) {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (bundle.seasons.size > 1) {
                                val currentSeason = bundle.seasons.firstOrNull { it.id == bundle.selectedSeasonId }
                                    ?: bundle.seasons.first()
                                Box {
                                    Button(
                                        onClick = { seasonMenuExpanded = true },
                                        colors = EnchronButtonStyles.neutral(),
                                        trailingIcon = {
                                            EnchronIconView(
                                                icon = EnchronIcons.ChevronDown,
                                                contentDescription = null,
                                                modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                            )
                                        }
                                    ) {
                                        Text(text = currentSeason.title)
                                    }
                                    if (seasonMenuExpanded) {
                                        Menu(
                                            onDismissRequest = { seasonMenuExpanded = false },
                                            positionProvider = rememberMenuPositionProvider(
                                                horizontalPlacement = HorizontalPlacement.alignStart(),
                                                verticalPlacement = VerticalPlacement.below(offset = DesignTokens.Window.popupOffsetBelow)
                                            )
                                        ) {
                                            bundle.seasons.forEach { season ->
                                                MenuItem(
                                                    title = { Text(text = season.title) },
                                                    trailingIcon = if (season.id == currentSeason.id) {
                                                        {
                                                            EnchronIconView(
                                                                icon = EnchronIcons.Check,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                                            )
                                                        }
                                                    } else null,
                                                    onClick = {
                                                        seasonMenuExpanded = false
                                                        onSelectSeason(season.id)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            } else {
                                Text(
                                    text = bundle.seasons.firstOrNull()?.title ?: stringResource(R.string.str_episodes_83f972),
                                    style = PicoTheme.typography.titleLarge,
                                    color = EnchronVibrant.headlineText
                                )
                            }
                            Text(
                                text = stringResource(R.string.pico_episodes_count, bundle.episodes.size),
                                style = PicoTheme.typography.labelLarge,
                                color = EnchronVibrant.secondaryText
                            )
                        }

                        LevelContent(
                            levelKey = bundle.episodes.firstOrNull()?.id ?: bundle.selectedSeasonId,
                            data = bundle.episodes,
                            isReady = true
                        ) { _, episodes ->
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Card.gridSpacing),
                                contentPadding = PaddingValues(end = DesignTokens.Spacing.xl),
                                flingBehavior = rowFling
                            ) {
                                items(episodes, key = { it.id }) { ep ->
                                    val epProgress = if (ep.runtimeUs > 0L) {
                                        (ep.resumePositionUs.toFloat() / ep.runtimeUs.toFloat()).coerceIn(0f, 1f)
                                    } else 0f
                                    val epBadge = ep.episodeNumber?.let { "E%02d".format(it) }
                                    val epSubtitle = buildList {
                                        if (ep.runtimeUs > 0L) add(formatRuntimeUs(ep.runtimeUs))
                                        ep.versions.firstOrNull()?.videoResolution?.takeIf { it.isNotBlank() }?.let { add(it) }
                                    }.joinToString(" · ").ifBlank { ep.overview.take(60) }
                                    EnchronMediaCard(
                                        title = ep.title,
                                        subtitle = epSubtitle,
                                        badge = epBadge,
                                        artworkUrl = ep.thumbUrl ?: ep.primaryArtworkUrl ?: ep.backdropUrl,
                                        fallbackIcon = EnchronIcons.PlayFilled,
                                        watchedFraction = epProgress,
                                        cardWidth = DesignTokens.Card.stillWidth,
                                        cardHeight = DesignTokens.Card.stillHeight,
                                        tag = "EpisodeCard_${ep.id}",
                                        onClick = {
                                            onPlayTarget(ep, ep.versions.firstOrNull())
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (bundle.specialFeatures.isNotEmpty()) {
                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 6) {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)) {
                        Text(
                            text = stringResource(R.string.str_special_features_81bed0),
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.headlineText
                        )
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Card.gridSpacing),
                            contentPadding = PaddingValues(end = DesignTokens.Spacing.xl),
                            flingBehavior = rowFling
                        ) {
                            items(bundle.specialFeatures, key = { it.id }) { extra ->
                                EnchronMediaCard(
                                    title = extra.title,
                                    subtitle = if (extra.runtimeUs > 0L) formatRuntimeUs(extra.runtimeUs) else null,
                                    artworkUrl = extra.primaryArtworkUrl ?: extra.backdropUrl,
                                    fallbackIcon = EnchronIcons.PlayFilled,
                                    cardWidth = DesignTokens.Card.posterWidth,
                                    cardHeight = DesignTokens.Card.posterHeight,
                                    onClick = {
                                        if (extra.versions.isNotEmpty()) {
                                            onPlayTarget(extra, extra.versions.firstOrNull())
                                        } else {
                                            onOpenRelated(extra)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (bundle.relatedItems.isNotEmpty()) {
                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 7) {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)) {
                        Text(
                            text = stringResource(R.string.str_related_45ca56),
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.headlineText
                        )
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Card.gridSpacing),
                            contentPadding = PaddingValues(end = DesignTokens.Spacing.xl),
                            flingBehavior = rowFling
                        ) {
                            items(bundle.relatedItems, key = { it.id }) { rel ->
                                EnchronMediaCard(
                                    title = rel.title,
                                    subtitle = rel.year?.toString() ?: formatKindLabel(rel.kind),
                                    artworkUrl = rel.primaryArtworkUrl,
                                    fallbackIcon = EnchronIcons.MediaPlaceholder,
                                    cardWidth = DesignTokens.Card.posterWidth,
                                    cardHeight = DesignTokens.Card.posterHeight,
                                    onClick = { onOpenRelated(rel) }
                                )
                            }
                        }
                    }
                }
            }

            if (item.people.isNotEmpty()) {
                StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 8) {
                    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)) {
                        Text(
                            text = stringResource(R.string.str_cast_crew_13a13a),
                            style = PicoTheme.typography.titleLarge,
                            color = EnchronVibrant.headlineText
                        )
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg),
                            contentPadding = PaddingValues(end = DesignTokens.Spacing.xl),
                            flingBehavior = rowFling
                        ) {
                            items(item.people.take(18), key = { "${it.id ?: it.name}_${it.role.orEmpty()}" }) { person ->
                                Column(
                                    modifier = Modifier.width(DesignTokens.EmbyDetail.castCardWidth),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(DesignTokens.EmbyDetail.castAvatarSize)
                                            .clip(CircleShape)
                                            .background(DesignTokens.Surface.detailLightCardFill)
                                            .border(DesignTokens.Stroke.subtle, DesignTokens.Surface.detailLightDivider, CircleShape)
                                    ) {
                                        EnchronArtworkImage(
                                            url = person.avatarUrl,
                                            contentDescription = person.name,
                                            fallbackIcon = EnchronIcons.CircleOutline
                                        )
                                    }
                                    Text(
                                        text = person.name,
                                        style = PicoTheme.typography.titleSmall,
                                        color = EnchronVibrant.headlineText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val roleLabel = person.role?.takeIf { it.isNotBlank() } ?: person.type
                                    if (!roleLabel.isNullOrBlank()) {
                                        Text(
                                            text = roleLabel,
                                            style = PicoTheme.typography.bodySmall,
                                            color = EnchronVibrant.secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            StaggeredDetailLayer(revealed = contentRevealed, layerIndex = 9) {
                Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(DesignTokens.Spacing.hairline)
                            .background(DesignTokens.Surface.detailLightDivider)
                    )
                    Text(
                        text = stringResource(R.string.str_about_4efca0),
                        style = PicoTheme.typography.titleLarge,
                        color = EnchronVibrant.headlineText
                    )
                    if (item.overview.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = DesignTokens.EmbyDetail.aboutCardWidth)
                                .fillMaxWidth()
                                .clip(DesignTokens.ShapeToken.element)
                                .background(DesignTokens.Surface.detailLightCardFill)
                                .border(
                                    DesignTokens.Stroke.subtle,
                                    DesignTokens.Surface.detailLightDivider,
                                    DesignTokens.ShapeToken.element
                                )
                                .padding(DesignTokens.Spacing.lg),
                            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
                        ) {
                            Text(
                                text = item.title,
                                style = PicoTheme.typography.titleMedium,
                                color = EnchronVibrant.headlineText
                            )
                            Text(
                                text = item.overview,
                                style = PicoTheme.typography.bodyMedium,
                                color = EnchronVibrant.secondaryText
                            )
                        }
                    }
                    val typeLabel = stringResource(R.string.pico_media_type)
                    val kindValueLabel = formatKindLabel(item.kind)
                    val sourceLabel = stringResource(R.string.pico_media_source)
                    val releasedLabel = stringResource(R.string.str_released_f33dee)
                    val genresLabel = stringResource(R.string.pico_media_genres)
                    val ratedLabel = stringResource(R.string.str_rated_227db2)
                    val resolutionLabel = stringResource(R.string.pico_resolution)
                    val codecLabel = stringResource(R.string.str_entry_1111e6)
                    val dynamicRangeLabel = stringResource(R.string.pico_dynamic_range)
                    val audioLabel = stringResource(R.string.str_audio_bc1b88)
                    val subtitlesLabel = stringResource(R.string.str_subtitles_0ee695)
                    val noneLabel = stringResource(R.string.pico_media_none)
                    val containerLabel = stringResource(R.string.str_container_0c7823)
                    val sizeLabel = stringResource(R.string.str_size_1af851)
                    val bitrateLabel = stringResource(R.string.str_total_bitrate_c4a812)
                    val externalSubtitlesText = selectedVersion?.let { version ->
                        if (version.externalSubtitles.isNotEmpty()) {
                            stringResource(R.string.pico_external_subtitle_tracks, version.externalSubtitles.size)
                        } else {
                            noneLabel
                        }
                    } ?: noneLabel
                    FlowGridLayout(
                        modifier = Modifier.fillMaxWidth(),
                        minItemWidth = DesignTokens.EmbyDetail.aboutColumnWidth,
                        spacing = DesignTokens.Spacing.xl
                    ) {
                        DetailInfoColumn(
                            title = stringResource(R.string.pico_information),
                            rows = buildList {
                                add(typeLabel to kindValueLabel)
                                add(sourceLabel to item.serverKind.name)
                                item.year?.let { add(releasedLabel to it.toString()) }
                                if (item.genres.isNotEmpty()) add(genresLabel to item.genres.joinToString(", "))
                                item.officialRating?.let { add(ratedLabel to it) }
                            }
                        )
                        if (selectedVersion != null) {
                            DetailInfoColumn(
                                title = stringResource(R.string.pico_video),
                                rows = buildList {
                                    if (selectedVersion.videoResolution.isNotBlank()) {
                                        add(resolutionLabel to selectedVersion.videoResolution)
                                    }
                                    if (selectedVersion.videoCodec.isNotBlank()) {
                                        add(codecLabel to selectedVersion.videoCodec)
                                    }
                                    if (selectedVersion.videoRange.isNotBlank()) {
                                        add(dynamicRangeLabel to selectedVersion.videoRange)
                                    }
                                }
                            )
                            DetailInfoColumn(
                                title = stringResource(R.string.pico_audio_and_subtitles),
                                rows = buildList {
                                    if (selectedVersion.audioSummary.isNotBlank()) {
                                        add(audioLabel to selectedVersion.audioSummary)
                                    }
                                    val subText = selectedVersion.subtitleSummary.ifBlank { externalSubtitlesText }
                                    add(subtitlesLabel to subText)
                                }
                            )
                            DetailInfoColumn(
                                title = stringResource(R.string.pico_file),
                                rows = buildList {
                                    if (selectedVersion.container.isNotBlank()) {
                                        add(containerLabel to selectedVersion.container.uppercase())
                                    }
                                    if (selectedVersion.sizeBytes > 0L) {
                                        val gb = selectedVersion.sizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
                                        val sizeText = if (gb >= 1.0) "%.2f GB".format(gb) else "${selectedVersion.sizeBytes / (1024L * 1024L)} MB"
                                        add(sizeLabel to sizeText)
                                    }
                                    if (selectedVersion.bitrate > 0L) {
                                        val mbps = selectedVersion.bitrate.toDouble() / 1_000_000.0
                                        add(bitrateLabel to "%.1f Mbps".format(mbps))
                                    }
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(DesignTokens.Spacing.xxxl))
                }
            }
        }

        EnchronFloatingGlassCircleButton(
            icon = EnchronIcons.Back,
            contentDescription = stringResource(R.string.str_back_76900f),
            onClick = onBack,
            tag = "MediaDetailBackButton",
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(DesignTokens.Spacing.xl)
        )
    }
}

@Composable
private fun DetailMetadataBadge(label: String) {
    Box(
        modifier = Modifier
            .clip(DesignTokens.ShapeToken.detailBadge)
            .background(DesignTokens.Surface.detailBadgeFill)
            .padding(horizontal = DesignTokens.Spacing.xs, vertical = DesignTokens.Spacing.xxs)
    ) {
        Text(
            text = label,
            style = PicoTheme.typography.labelSmall,
            color = DesignTokens.Surface.selectionHeaderText
        )
    }
}

@Composable
private fun DetailInfoColumn(
    title: String,
    rows: List<Pair<String, String>>
) {
    if (rows.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
        Text(
            text = title,
            style = PicoTheme.typography.titleMedium,
            color = EnchronVibrant.headlineText
        )
        rows.forEach { (k, v) ->
            Column(verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)) {
                Text(
                    text = k,
                    style = PicoTheme.typography.labelMedium,
                    color = EnchronVibrant.secondaryText
                )
                Text(
                    text = v,
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.primaryText
                )
            }
        }
    }
}

@Composable
private fun formatKindLabel(kind: MediaServerItemKind): String {
    return when (kind) {
        MediaServerItemKind.MOVIE -> stringResource(R.string.pico_kind_movie)
        MediaServerItemKind.SERIES -> stringResource(R.string.pico_kind_series)
        MediaServerItemKind.SEASON -> stringResource(R.string.str_season_bad2b8)
        MediaServerItemKind.EPISODE -> stringResource(R.string.pico_kind_episode)
        MediaServerItemKind.BOX_SET,
        MediaServerItemKind.FOLDER -> stringResource(R.string.pico_kind_collection)
        MediaServerItemKind.OTHER -> stringResource(R.string.pico_kind_media)
    }
}

private fun formatRuntimeUs(runtimeUs: Long): String {
    val totalMinutes = (runtimeUs / 60_000_000L).toInt().coerceAtLeast(1)
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
}
