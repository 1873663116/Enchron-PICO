package com.xiongzhipeng.enchron

import android.app.Application
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.LocalContentColor
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.windows.SnackbarHost
import com.pico.spatial.ui.design.windows.TabBar
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.ViewPoint
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction
import com.pico.spatial.ui.platform.resize.ContainerResizeType
import com.pico.spatial.ui.platform.resize.SpatialContainerUtils
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronEnvironmentCarousel
import com.xiongzhipeng.enchron.designsystem.EnchronEnvironmentCarouselItem
import com.xiongzhipeng.enchron.designsystem.EnchronEnvironmentMiniControls
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronTheme
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.GameStreamingScreen
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowserScreen
import com.xiongzhipeng.enchron.medialibrary.MediaFileEntry
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediaserver.MediaServerScreen
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.playback.ImmersiveCinemaStage
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import com.xiongzhipeng.enchron.playback.PlayerWindowScreen
import com.xiongzhipeng.enchron.playback.WindowPlaybackGeometryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EnchronApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val graph = EnchronAppGraph.get(this)
        launch {
            DefaultWindowContainer {
                EnchronTheme(artworkStore = graph.artworkStore) {
                    EnchronBrowseShell(
                        graph = graph,
                        modifier = Modifier.windowConstraints(
                            minWidth = DesignTokens.Window.minWidth,
                            minHeight = DesignTokens.Window.minHeight
                        )
                    )
                }
            }
            WindowContainer(
                id = PLAYER_WINDOW_ID,
                defaultSize = WindowContainerSize(
                    DesignTokens.Window.playerDefaultWidth,
                    DesignTokens.Window.playerDefaultHeight,
                    DesignTokens.Window.zero
                ),
                resizeType = ContainerResizeType.Automatic,
                defaultResizeRestriction = ContainerResizeRestriction.UniformResizable
            ) {
                EnchronTheme(artworkStore = graph.artworkStore) {
                    val prefs by graph.preferences.collectAsState()
                    val playbackState by graph.playbackRuntime.uiState.collectAsState()
                    val geometryPolicy = remember(
                        playbackState.presentation,
                        playbackState.pipeline.metadata.width,
                        playbackState.pipeline.metadata.height,
                        playbackState.pipeline.pictureFormat.viewPackingKind,
                        playbackState.pipeline.pictureFormat.aspectRatioOverride,
                        playbackState.externalSession
                    ) {
                        WindowPlaybackGeometryPolicy.resolveForUiState(playbackState)
                    }
                    val context = LocalContext.current
                    val density = LocalDensity.current
                    val targetWidthPx = remember(geometryPolicy.defaultWidthDp, density) {
                        with(density) { geometryPolicy.defaultWidthDp.dp.roundToPx() }
                    }
                    val targetHeightPx = remember(geometryPolicy.defaultHeightDp, density) {
                        with(density) { geometryPolicy.defaultHeightDp.dp.roundToPx() }
                    }
                    LaunchedEffect(playbackState.isActive, targetWidthPx, targetHeightPx) {
                        if (playbackState.isActive && targetWidthPx > 0 && targetHeightPx > 0) {
                            val resized = runCatching {
                                SpatialContainerUtils.resizeCurrentWindowContainer(
                                    context,
                                    targetWidthPx,
                                    targetHeightPx
                                )
                            }.getOrDefault(false)
                            if (!resized) {
                                delay(120L)
                                runCatching {
                                    SpatialContainerUtils.resizeCurrentWindowContainer(
                                        context,
                                        targetWidthPx,
                                        targetHeightPx
                                    )
                                }
                            }
                        }
                    }
                    PlayerWindowScreen(
                        runtime = graph.playbackRuntime,
                        developerStatsEnabled = prefs.developerOverlayEnabled,
                        onEnterImmersiveStage = {
                            val target = graph.playbackRuntime.uiState.value.presentation
                            graph.containerCoordinator.openImmersiveStage(target)
                        },
                        onClosePlayerWindow = {
                            graph.containerCoordinator.closePlayerWindowToBrowse()
                        },
                        modifier = Modifier.windowConstraints(
                            minWidth = geometryPolicy.minimumWidthDp.dp,
                            minHeight = geometryPolicy.minimumHeightDp.dp,
                            maxWidth = Dp.Infinity,
                            maxHeight = Dp.Infinity
                        )
                    )
                }
            }
            Stage(
                id = IMMERSIVE_STAGE_ID,
                immersion = Immersion(100, 0, 100)
            ) {
                EnchronTheme(artworkStore = graph.artworkStore) {
                    val prefs by graph.preferences.collectAsState()
                    ImmersiveCinemaStage(
                        runtime = graph.playbackRuntime,
                        developerStatsEnabled = prefs.developerOverlayEnabled,
                        onExitImmersiveStage = {
                            graph.containerCoordinator.exitImmersiveStageToPlayerWindow()
                        },
                        onClosePlayback = {
                            graph.containerCoordinator.closePlayerWindowToBrowse()
                        }
                    )
                }
            }
        }
    }

    companion object {
        const val BROWSE_WINDOW_ID: String = "BrowseWindowContainer"
        const val PLAYER_WINDOW_ID: String = "player_window"
        const val IMMERSIVE_STAGE_ID: String = "immersive_stage"
    }
}

private data class PrimaryTabSpec(
    val tab: EnchronPrimaryTab,
    val label: String,
    val icon: EnchronIcon
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun EnchronBrowseShell(
    graph: EnchronAppGraph,
    modifier: Modifier = Modifier
) {
    val selectedTab by graph.selectedTab.collectAsState()
    val preferences by graph.preferences.collectAsState()
    val activeContainer by graph.containerCoordinator.activeContainer.collectAsState()
    val layoutDirection = LocalLayoutDirection.current
    val isRtl = remember(layoutDirection) { layoutDirection == LayoutDirection.Rtl }
    val playbackLaunchScope = rememberCoroutineScope()
    var environmentsCompact by rememberSaveable { mutableStateOf(false) }

    val visibleTabs = remember(preferences) {
        buildList {
            add(PrimaryTabSpec(EnchronPrimaryTab.FILES, "Files", EnchronIcons.TabFiles))
            if (preferences.showEmbyTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.EMBY, "Emby", EnchronIcons.BrandEmby))
            }
            if (preferences.showPlexTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.PLEX, "Plex", EnchronIcons.BrandPlex))
            }
            if (preferences.showJellyfinTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.JELLYFIN, "Jellyfin", EnchronIcons.BrandJellyfin))
            }
            if (preferences.moonlightEnabled) {
                add(PrimaryTabSpec(EnchronPrimaryTab.MOONLIGHT, "Moonlight", EnchronIcons.BrandMoonlight))
            }
            add(PrimaryTabSpec(EnchronPrimaryTab.SETTINGS, "Settings", EnchronIcons.TabSettings))
            add(PrimaryTabSpec(EnchronPrimaryTab.ENVIRONMENTS, "Environments", EnchronIcons.TabEnvironments))
        }
    }

    SnackbarHost {
        Box(
            modifier = modifier
                .fillMaxSize()
                .semantics {
                    testTagsAsResourceId = true
                    testTag = "BrowseWindowRoot"
                }
        ) {
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = EnchronTransitions.screenFade(),
                modifier = Modifier.fillMaxSize(),
                label = "PrimaryTabTransition"
            ) { tab ->
                when (tab) {
                    EnchronPrimaryTab.FILES -> FilesBrowserScreen(
                        controller = graph.filesController,
                        libraryController = graph.libraryController,
                        onPlayEntry = { entry -> launchFileEntryAsync(graph, entry) }
                    )
                    EnchronPrimaryTab.EMBY -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.EMBY,
                        onPlayItem = { queueItem ->
                            launchQueueItemAsync(playbackLaunchScope, graph, queueItem)
                        }
                    )
                    EnchronPrimaryTab.PLEX -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.PLEX,
                        onPlayItem = { queueItem ->
                            launchQueueItemAsync(playbackLaunchScope, graph, queueItem)
                        }
                    )
                    EnchronPrimaryTab.JELLYFIN -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.JELLYFIN,
                        onPlayItem = { queueItem ->
                            launchQueueItemAsync(playbackLaunchScope, graph, queueItem)
                        }
                    )
                    EnchronPrimaryTab.MOONLIGHT -> GameStreamingScreen(
                        coordinator = graph.moonlightCoordinator,
                        onLaunchStreamWindow = { graph.containerCoordinator.openPlayerWindow() }
                    )
                    EnchronPrimaryTab.SETTINGS -> EnchronSettingsScreen(graph = graph)
                    EnchronPrimaryTab.ENVIRONMENTS -> EnvironmentsGalleryScreen(
                        graph = graph,
                        isCompact = environmentsCompact,
                        onSetCompact = { environmentsCompact = it }
                    )
                }
            }

            if (activeContainer == "browse_window" && !(selectedTab == EnchronPrimaryTab.ENVIRONMENTS && environmentsCompact)) {
                TabBar(
                    followViewpoints = setOf(ViewPoint.Front, if (isRtl) ViewPoint.Right else ViewPoint.Left)
                ) {
                    visibleTabs.forEach { spec ->
                        item(
                            selected = selectedTab == spec.tab,
                            onClick = {
                                environmentsCompact = false
                                graph.selectTab(spec.tab)
                            },
                            modifier = Modifier.semantics { testTag = "Tab_${spec.tab.name}" },
                            mainContent = {
                                EnchronIconView(
                                    icon = spec.icon,
                                    contentDescription = spec.label,
                                    tint = LocalContentColor.current
                                )
                            },
                            supportContent = {
                                Text(text = spec.label, maxLines = 1)
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun launchQueueItemAsync(
    scope: CoroutineScope,
    graph: EnchronAppGraph,
    queueItem: PlaybackQueueItem
) {
    scope.launch {
        openQueueItem(graph, queueItem)
    }
}

private suspend fun openQueueItem(
    graph: EnchronAppGraph,
    queueItem: PlaybackQueueItem
): String? {
    val attempt = withContext(Dispatchers.IO) {
        runCatching {
            graph.playbackRuntime.enqueueAndPlay(listOf(queueItem))
        }
    }
    if (attempt.getOrDefault(false)) {
        graph.containerCoordinator.openPlayerWindow()
        return null
    }
    val issue = graph.playbackRuntime.uiState.value.activeIssue
    if (issue != null) return "${issue.title}. ${issue.detail}"
    return attempt.exceptionOrNull()?.message ?: "Unable to open ${queueItem.title}."
}

private suspend fun launchFileEntryAsync(
    graph: EnchronAppGraph,
    entry: MediaFileEntry
): String? {
    if (entry.contentUri != null && entry.isBluRayDisc) {
        return "Blu-ray ISO documents cannot be opened from document storage."
    }
    val origin = when {
        entry.contentUri != null -> MediaOriginKind.LOCAL_FILE
        entry.isBluRayDisc && entry.sourceKind == FileSourceKind.LOCAL_FOLDER -> MediaOriginKind.LOCAL_BLURAY
        entry.sourceKind == FileSourceKind.SMB -> MediaOriginKind.SMB
        entry.sourceKind == FileSourceKind.WEBDAV -> MediaOriginKind.WEBDAV
        else -> MediaOriginKind.LOCAL_FILE
    }
    val localPath = if (entry.contentUri == null && entry.sourceKind == FileSourceKind.LOCAL_FOLDER) {
        entry.path.takeIf { it.isNotBlank() }
    } else {
        null
    }
    val needsByteSource = entry.contentUri != null || entry.sourceKind != FileSourceKind.LOCAL_FOLDER
    val item = PlaybackQueueItem(
        id = entry.id,
        title = entry.name,
        originKind = origin,
        localPath = localPath,
        seriesScopeKey = TrackPreferenceScope.scopeKeyForTitle(entry.sourceId, entry.name),
        byteSourceFactory = if (needsByteSource) {
            {
                graph.filesController.openByteSourceFor(entry)
                    ?: error("Unable to open byte source for ${entry.name}")
            }
        } else null
    )
    return openQueueItem(graph, item)
}

@Composable
private fun EnvironmentsGalleryScreen(
    graph: EnchronAppGraph,
    isCompact: Boolean,
    onSetCompact: (Boolean) -> Unit
) {
    val preferences by graph.preferences.collectAsState()
    val cardEnvs = remember { listOf(CinemaEnvironmentId.OCEAN, CinemaEnvironmentId.TIDAL) }
    val initialIndex = remember(preferences.defaultEnvironment) {
        cardEnvs.indexOf(preferences.defaultEnvironment).coerceAtLeast(0)
    }
    var centeredIndex by rememberSaveable { mutableIntStateOf(initialIndex) }
    val isDark = preferences.tidalAppearance == EnvironmentAppearance.DARK
    val centeredEnv = cardEnvs[centeredIndex.coerceIn(0, cardEnvs.lastIndex)]

    val items = remember(preferences.defaultEnvironment, isDark) {
        listOf(
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.OCEAN.name,
                title = "Ocean",
                subtitle = "",
                topColor = if (isDark) DesignTokens.Surface.oceanDarkTop else DesignTokens.Surface.oceanLightTop,
                bottomColor = if (isDark) DesignTokens.Surface.oceanDarkBottom else DesignTokens.Surface.oceanLightBottom,
                supportsAppearanceToggle = true,
                isDarkAppearance = isDark,
                isDefault = preferences.defaultEnvironment == CinemaEnvironmentId.OCEAN
            ),
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.TIDAL.name,
                title = "Tidal",
                subtitle = "",
                topColor = if (isDark) DesignTokens.Surface.tidalDarkTop else DesignTokens.Surface.tidalLightTop,
                bottomColor = if (isDark) DesignTokens.Surface.tidalDarkBottom else DesignTokens.Surface.tidalLightBottom,
                supportsAppearanceToggle = true,
                isDarkAppearance = isDark,
                isDefault = preferences.defaultEnvironment == CinemaEnvironmentId.TIDAL
            )
        )
    }

    if (isCompact) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = DesignTokens.Spacing.xxl)
                .semantics { testTag = "EnvironmentsCompactScreen" },
            contentAlignment = Alignment.BottomCenter
        ) {
            EnchronEnvironmentMiniControls(
                isDarkAppearance = isDark,
                isEnvironmentOpen = graph.containerCoordinator.activeContainer.collectAsState().value == "immersive_stage",
                onToggleAppearance = {
                    val next = if (isDark) EnvironmentAppearance.LIGHT else EnvironmentAppearance.DARK
                    graph.updatePreferences { it.copy(tidalAppearance = next) }
                    graph.playbackRuntime.setAppearance(next)
                },
                onRestore = { onSetCompact(false) },
                onToggleEnvironment = {
                    graph.playbackRuntime.setEnvironment(centeredEnv)
                    graph.playbackRuntime.setAppearance(preferences.tidalAppearance)
                    val target = graph.playbackRuntime.enterImmersive(centeredEnv)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .enchronContentPane()
            .semantics { testTag = "EnvironmentsGalleryScreen" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        TitleBar(
            leadingActions = {
                EnchronCircleIconButton(
                    icon = EnchronIcons.Minimize,
                    contentDescription = "Minimize environments",
                    tag = "EnvironmentsMinimizeButton",
                    onClick = { onSetCompact(true) }
                )
            },
            title = {
                Text(
                    text = "Environments",
                    style = PicoTheme.typography.titleLarge,
                    color = EnchronVibrant.primaryText
                )
            },
            titleAlignment = TitleAlignment.CenterInBar
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = DesignTokens.Spacing.xl),
            contentAlignment = Alignment.Center
        ) {
            EnchronEnvironmentCarousel(
                items = items,
                selectedIndex = centeredIndex.coerceIn(0, items.lastIndex),
                onSelectIndex = { idx ->
                    centeredIndex = idx
                    graph.playbackRuntime.setCardEnvironment(cardEnvs[idx.coerceIn(0, cardEnvs.lastIndex)])
                },
                onToggleAppearance = {
                    val next = if (isDark) EnvironmentAppearance.LIGHT else EnvironmentAppearance.DARK
                    graph.updatePreferences { it.copy(tidalAppearance = next) }
                    graph.playbackRuntime.setAppearance(next)
                },
                onSetDefault = { envId ->
                    val env = CinemaEnvironmentId.valueOf(envId)
                    graph.updatePreferences { it.copy(defaultEnvironment = env) }
                    graph.playbackRuntime.setCardEnvironment(env)
                },
                onEnterEnvironment = { envId ->
                    val env = CinemaEnvironmentId.valueOf(envId)
                    graph.playbackRuntime.setEnvironment(env)
                    graph.playbackRuntime.setAppearance(preferences.tidalAppearance)
                    val target = graph.playbackRuntime.enterImmersive(env)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
        }
    }
}
