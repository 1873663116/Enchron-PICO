package com.xiongzhipeng.enchron

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.container.SpatialContainerStateEvent
import com.pico.spatial.core.container.SpatialContainerStateObserver
import com.pico.spatial.core.container.SpatialContainerStateOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.LocalContentColor
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.design.windows.SnackbarHost
import com.pico.spatial.ui.design.windows.TabBar
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.LocalSpatialContainerStateOwner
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
import com.xiongzhipeng.enchron.designsystem.EnchronLoadingRing
import com.xiongzhipeng.enchron.designsystem.EnchronTheme
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.R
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
import com.xiongzhipeng.enchron.playback.EnvironmentPrefetchOwner
import com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository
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
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            EnvironmentSceneRepository.shared.evictAll()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val graph = EnchronAppGraph.get(this)
        graph.containerCoordinator.attachToApplication(this)
        launch {
            DefaultWindowContainer {
                ObserveSpatialContainerResidency(ContainerKind.BROWSE, graph.containerCoordinator)
                val residencyState by graph.containerCoordinator.residencyState.collectAsState()
                val browseConstraints = Modifier.windowConstraints(
                    minWidth = DesignTokens.Window.minWidth,
                    minHeight = DesignTokens.Window.minHeight
                )
                EnchronTheme(artworkStore = graph.artworkStore) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        EnchronBrowseShell(
                            graph = graph,
                            modifier = browseConstraints
                        )
                        if (!residencyState.browseVisible) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .pointerInput(Unit) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                awaitPointerEvent().changes.forEach { it.consume() }
                                            }
                                        }
                                    }
                            )
                        }
                    }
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
                ObserveSpatialContainerResidency(ContainerKind.PLAYER_WINDOW, graph.containerCoordinator)
                EnchronTheme(artworkStore = graph.artworkStore) {
                    val residencyState by graph.containerCoordinator.residencyState.collectAsState()
                    val prefs by graph.preferences.collectAsState()
                    val playbackState by graph.playbackRuntime.uiState.collectAsState()
                    val activity = LocalContext.current as? Activity
                    val isOrphan = remember(activity, residencyState.orphanPlayerLaunched) {
                        residencyState.orphanPlayerLaunched ||
                            (!playbackState.isActive && !residencyState.hasActiveSession)
                    }
                    if (isOrphan) {
                        LaunchedEffect(isOrphan, residencyState.orphanPlayerLaunched) {
                            graph.containerCoordinator.recoverFromOrphanContainer(
                                ContainerKind.PLAYER_WINDOW,
                                activity
                            )
                        }
                        Box(modifier = Modifier.fillMaxSize())
                    } else if (residencyState.phase == AppResidencyPhase.CLOSING ||
                        (!playbackState.isActive && !residencyState.hasActiveSession)
                    ) {
                        Box(modifier = Modifier.fillMaxSize())
                    } else {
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
                            onEnterImmersiveStage = { env, appearance ->
                                graph.containerCoordinator.transitionToImmersiveStage(env, appearance)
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
            }
            Stage(
                id = IMMERSIVE_STAGE_ID,
                immersion = Immersion(100, 0, 100)
            ) {
                ObserveSpatialContainerResidency(ContainerKind.IMMERSIVE_STAGE, graph.containerCoordinator)
                EnchronTheme(artworkStore = graph.artworkStore) {
                    val residencyState by graph.containerCoordinator.residencyState.collectAsState()
                    val prefs by graph.preferences.collectAsState()
                    val playbackState by graph.playbackRuntime.uiState.collectAsState()
                    val activity = LocalContext.current as? Activity
                    val isOrphan = remember(activity, residencyState.orphanPlayerLaunched) {
                        residencyState.orphanPlayerLaunched ||
                            (!playbackState.isActive &&
                                !residencyState.hasActiveSession &&
                                !residencyState.environmentPreviewOpen)
                    }
                    if (isOrphan) {
                        LaunchedEffect(isOrphan, residencyState.orphanPlayerLaunched) {
                            graph.containerCoordinator.recoverFromOrphanContainer(
                                ContainerKind.IMMERSIVE_STAGE,
                                activity
                            )
                        }
                        Box(modifier = Modifier.fillMaxSize())
                    } else {
                        ImmersiveCinemaStage(
                            runtime = graph.playbackRuntime,
                            developerStatsEnabled = prefs.developerOverlayEnabled,
                            onExitImmersiveStage = {
                                graph.containerCoordinator.transitionFromImmersiveStageToWindow()
                            },
                            onClosePlayback = {
                                graph.containerCoordinator.closeImmersiveStageToBrowse()
                            }
                        )
                    }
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

@Composable
private fun ObserveSpatialContainerResidency(
    kind: ContainerKind,
    coordinator: EnchronContainerCoordinator
) {
    val stateOwner = LocalSpatialContainerStateOwner.current
    val activity = LocalContext.current as? Activity
    DisposableEffect(stateOwner, kind, coordinator, activity) {
        if (activity != null) {
            coordinator.bindContainerActivity(kind, activity)
        }
        var hasBeenStaged = false
        val observer = object : SpatialContainerStateObserver {
            override fun onStateChanged(
                owner: SpatialContainerStateOwner,
                event: SpatialContainerStateEvent
            ) {
                when (event) {
                    SpatialContainerStateEvent.ON_STAGED -> {
                        hasBeenStaged = true
                        coordinator.onContainerStaged(kind)
                    }
                    SpatialContainerStateEvent.ON_UNSTAGED -> {
                        if (hasBeenStaged) {
                            hasBeenStaged = false
                            coordinator.onContainerUnstaged(kind)
                        }
                    }
                    else -> Unit
                }
            }
        }
        stateOwner.stateObservable.addObserver(observer)
        onDispose {
            stateOwner.stateObservable.removeObserver(observer)
        }
    }
}

private data class PrimaryTabSpec(
    val tab: EnchronPrimaryTab,
    @StringRes val labelRes: Int,
    val icon: EnchronIcon
)

private data class PendingResumeDecision(
    val queueItem: PlaybackQueueItem,
    val savedPositionUs: Long
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun EnchronBrowseShell(
    graph: EnchronAppGraph,
    modifier: Modifier = Modifier
) {
    val selectedTab by graph.selectedTab.collectAsState()
    val preferences by graph.preferences.collectAsState()
    val residencyState by graph.containerCoordinator.residencyState.collectAsState()
    val securityQuestion by graph.connectionSecurityPrompt.questionFlow.collectAsState()
    val layoutDirection = LocalLayoutDirection.current
    val isRtl = remember(layoutDirection) { layoutDirection == LayoutDirection.Rtl }
    val playbackLaunchScope = rememberCoroutineScope()
    var environmentsCompact by rememberSaveable { mutableStateOf(false) }
    var isResolvingPlaybackRequest by remember { mutableStateOf(false) }
    var pendingResumeDecision by remember { mutableStateOf<PendingResumeDecision?>(null) }

    val visibleTabs = remember(preferences) {
        buildList {
            add(PrimaryTabSpec(EnchronPrimaryTab.FILES, R.string.str_files_abc7e9, EnchronIcons.TabFiles))
            if (preferences.showEmbyTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.EMBY, R.string.str_emby_745833, EnchronIcons.BrandEmby))
            }
            if (preferences.showPlexTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.PLEX, R.string.str_plex_f9624f, EnchronIcons.BrandPlex))
            }
            if (preferences.showJellyfinTab) {
                add(PrimaryTabSpec(EnchronPrimaryTab.JELLYFIN, R.string.str_jellyfin_8e03b3, EnchronIcons.BrandJellyfin))
            }
            if (preferences.moonlightEnabled) {
                add(PrimaryTabSpec(EnchronPrimaryTab.MOONLIGHT, R.string.str_moonlight_791916, EnchronIcons.BrandMoonlight))
            }
            add(PrimaryTabSpec(EnchronPrimaryTab.SETTINGS, R.string.str_settings_74a883, EnchronIcons.TabSettings))
            add(PrimaryTabSpec(EnchronPrimaryTab.ENVIRONMENTS, R.string.str_environments_07437c, EnchronIcons.TabEnvironments))
        }
    }

    val launchWithPolicy: (PlaybackQueueItem) -> Unit = { queueItem ->
        val savedRecord = graph.playbackRuntime.viewingStateStore.get(queueItem.id)
        val resumePosUs = savedRecord?.positionUs?.takeIf { it > 0L } ?: queueItem.resumePositionUs
        if (resumePosUs > 0L && preferences.resumePolicy == ResumePlaybackPolicy.ASK_EVERY_TIME) {
            pendingResumeDecision = PendingResumeDecision(queueItem, resumePosUs)
        } else {
            val effectiveItem = when (preferences.resumePolicy) {
                ResumePlaybackPolicy.ALWAYS_START_OVER -> queueItem.copy(resumePositionUs = 0L)
                ResumePlaybackPolicy.ALWAYS_RESUME,
                ResumePlaybackPolicy.ASK_EVERY_TIME -> queueItem.copy(resumePositionUs = resumePosUs)
            }
            playbackLaunchScope.launch {
                isResolvingPlaybackRequest = true
                try {
                    openQueueItem(graph, effectiveItem)
                } finally {
                    isResolvingPlaybackRequest = false
                }
            }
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
                        onPlayEntry = { entry ->
                            isResolvingPlaybackRequest = true
                            try {
                                launchFileEntryAsync(graph, entry)
                            } finally {
                                isResolvingPlaybackRequest = false
                            }
                        }
                    )
                    EnchronPrimaryTab.EMBY -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.EMBY,
                        onPlayItem = launchWithPolicy
                    )
                    EnchronPrimaryTab.PLEX -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.PLEX,
                        onPlayItem = launchWithPolicy
                    )
                    EnchronPrimaryTab.JELLYFIN -> MediaServerScreen(
                        controller = graph.mediaServerController,
                        filterKind = MediaServerKind.JELLYFIN,
                        onPlayItem = launchWithPolicy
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

            if (isResolvingPlaybackRequest) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTag = "PlayerUI-requestResolution-spinner" },
                    contentAlignment = Alignment.Center
                ) {
                    EnchronLoadingRing()
                }
            }

            if ((residencyState.browseVisible || residencyState.phase == AppResidencyPhase.CLOSING) &&
                !(selectedTab == EnchronPrimaryTab.ENVIRONMENTS && environmentsCompact)
            ) {
                val resolvedTabs = visibleTabs.map { spec -> spec to stringResource(spec.labelRes) }
                TabBar(
                    followViewpoints = setOf(ViewPoint.Front, if (isRtl) ViewPoint.Right else ViewPoint.Left)
                ) {
                    resolvedTabs.forEach { (spec, tabLabel) ->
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
                                    contentDescription = tabLabel,
                                    tint = LocalContentColor.current
                                )
                            },
                            supportContent = {
                                Text(text = tabLabel, maxLines = 1)
                            }
                        )
                    }
                }
            }
        }
    }

    val activeQuestion = securityQuestion
    if (activeQuestion != null) {
        ConnectionSecurityPromptDialog(
            question = activeQuestion,
            onResolve = { approved -> graph.connectionSecurityPrompt.resolve(approved) }
        )
    }

    val activeResume = pendingResumeDecision
    if (activeResume != null) {
        ResumePlaybackDecisionDialog(
            decision = activeResume,
            onResume = {
                pendingResumeDecision = null
                playbackLaunchScope.launch {
                    isResolvingPlaybackRequest = true
                    try {
                        openQueueItem(graph, activeResume.queueItem.copy(resumePositionUs = activeResume.savedPositionUs))
                    } finally {
                        isResolvingPlaybackRequest = false
                    }
                }
            },
            onStartOver = {
                pendingResumeDecision = null
                playbackLaunchScope.launch {
                    isResolvingPlaybackRequest = true
                    try {
                        openQueueItem(graph, activeResume.queueItem.copy(resumePositionUs = 0L))
                    } finally {
                        isResolvingPlaybackRequest = false
                    }
                }
            },
            onDismiss = { pendingResumeDecision = null }
        )
    }
}

@Composable
private fun ConnectionSecurityPromptDialog(
    question: ConnectionSecurityQuestion,
    onResolve: (Boolean) -> Unit
) {
    val isCleartext = question is ConnectionSecurityQuestion.CleartextCredentials
    val titleText = when (question) {
        is ConnectionSecurityQuestion.CleartextCredentials ->
            stringResource(R.string.str_this_address_will_not_encrypt_your_password_ba184f)
        is ConnectionSecurityQuestion.UnverifiedCertificate -> when (question.approval) {
            is ServerCertificateApproval.Replacement ->
                stringResource(R.string.str_the_server_certificate_has_changed_af7ceb)
            is ServerCertificateApproval.FirstContact ->
                stringResource(R.string.str_cannot_verify_the_server_certificate_3b6150)
        }
    }
    AlertDialog(
        onDismissRequest = { onResolve(false) },
        title = {
            Text(
                text = titleText,
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = question.message,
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
                    onClick = { onResolve(false) },
                    colors = EnchronButtonStyles.neutral(),
                    modifier = if (isCleartext) {
                        Modifier.semantics { testTag = "FileBrowsing-CleartextExposure-cancel" }
                    } else {
                        Modifier.semantics { testTag = "FileBrowsing-CertificateTrust-cancel" }
                    }
                ) {
                    Text(text = stringResource(R.string.str_cancel_19766e))
                }
                Button(
                    onClick = { onResolve(true) },
                    colors = EnchronButtonStyles.destructive(),
                    modifier = if (isCleartext) {
                        Modifier.semantics { testTag = "FileBrowsing-CleartextExposure-proceed" }
                    } else {
                        Modifier.semantics { testTag = "FileBrowsing-CertificateTrust-trust" }
                    }
                ) {
                    Text(
                        text = stringResource(
                            if (isCleartext) R.string.str_connect_anyway_35ca09 else R.string.str_trust_ade924
                        )
                    )
                }
            }
        }
    )
}

@Composable
private fun ResumePlaybackDecisionDialog(
    decision: PendingResumeDecision,
    onResume: () -> Unit,
    onStartOver: () -> Unit,
    onDismiss: () -> Unit
) {
    val totalSec = (decision.savedPositionUs / 1_000_000L).coerceAtLeast(0L)
    val formattedPos = "%d:%02d".format(totalSec / 60L, totalSec % 60L)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.str_resume_playback_8eb56f),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = stringResource(R.string.str_continue_from_or_start_from_the_beginning_34526f, formattedPos),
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
                    onClick = onStartOver,
                    colors = EnchronButtonStyles.neutral(),
                    modifier = Modifier.semantics { testTag = "PlayerUI-resumeDecision-secondary" }
                ) {
                    Text(text = stringResource(R.string.str_play_from_start_2d5355))
                }
                Button(
                    onClick = onResume,
                    colors = EnchronButtonStyles.accent(),
                    modifier = Modifier.semantics { testTag = "PlayerUI-resumeDecision-primary" }
                ) {
                    Text(text = stringResource(R.string.str_resume_d640c7))
                }
            }
        }
    )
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

    val oceanTitle = stringResource(R.string.str_ocean_fed126)
    val tidalTitle = stringResource(R.string.str_tidal_f8251b)
    val items = remember(preferences.defaultEnvironment, isDark, oceanTitle, tidalTitle) {
        listOf(
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.OCEAN.name,
                title = oceanTitle,
                subtitle = "",
                topColor = if (isDark) DesignTokens.Surface.oceanDarkTop else DesignTokens.Surface.oceanLightTop,
                bottomColor = if (isDark) DesignTokens.Surface.oceanDarkBottom else DesignTokens.Surface.oceanLightBottom,
                supportsAppearanceToggle = true,
                isDarkAppearance = isDark,
                isDefault = preferences.defaultEnvironment == CinemaEnvironmentId.OCEAN
            ),
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.TIDAL.name,
                title = tidalTitle,
                subtitle = "",
                topColor = if (isDark) DesignTokens.Surface.tidalDarkTop else DesignTokens.Surface.tidalLightTop,
                bottomColor = if (isDark) DesignTokens.Surface.tidalDarkBottom else DesignTokens.Surface.tidalLightBottom,
                supportsAppearanceToggle = true,
                isDarkAppearance = isDark,
                isDefault = preferences.defaultEnvironment == CinemaEnvironmentId.TIDAL
            )
        )
    }

    LaunchedEffect(centeredEnv, preferences.tidalAppearance) {
        EnvironmentSceneRepository.shared.prefetch(
            environments = listOf(centeredEnv),
            owner = EnvironmentPrefetchOwner.APP,
            appearance = preferences.tidalAppearance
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
            val residencyState by graph.containerCoordinator.residencyState.collectAsState()
            val isEnvironmentOpen = residencyState.environmentPreviewOpen ||
                residencyState.phase == AppResidencyPhase.PLAYING_STAGE ||
                residencyState.phase == AppResidencyPhase.PAUSED_STAGE
            EnchronEnvironmentMiniControls(
                isDarkAppearance = isDark,
                isEnvironmentOpen = isEnvironmentOpen,
                onToggleAppearance = {
                    val next = if (isDark) EnvironmentAppearance.LIGHT else EnvironmentAppearance.DARK
                    graph.updatePreferences { it.copy(tidalAppearance = next) }
                    graph.playbackRuntime.setAppearance(next)
                },
                onRestore = { onSetCompact(false) },
                onToggleEnvironment = {
                    if (isEnvironmentOpen) {
                        if (graph.playbackRuntime.uiState.value.isActive) {
                            graph.containerCoordinator.transitionFromImmersiveStageToWindow()
                        } else {
                            graph.playbackRuntime.exitImmersive()
                            graph.containerCoordinator.closeImmersiveStageToBrowse()
                        }
                    } else {
                        graph.containerCoordinator.openEnvironmentPreview(
                            environment = centeredEnv,
                            appearance = preferences.tidalAppearance
                        )
                    }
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
                    contentDescription = stringResource(R.string.str_minimize_environments_c03ab8),
                    tag = "EnvironmentsMinimizeButton",
                    onClick = { onSetCompact(true) }
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.str_environments_07437c),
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
                    graph.containerCoordinator.openEnvironmentPreview(
                        environment = env,
                        appearance = preferences.tidalAppearance
                    )
                }
            )
        }
    }
}
