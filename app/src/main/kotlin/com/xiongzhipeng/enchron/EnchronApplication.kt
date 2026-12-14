package com.xiongzhipeng.enchron

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.container.SpatialContainer
import com.pico.spatial.core.container.SpatialContainerStateEvent
import com.pico.spatial.core.container.SpatialContainerStateObserver
import com.pico.spatial.core.container.SpatialContainerStateOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.LocalContentColor
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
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
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater
import com.pico.spatial.ui.platform.containers.WindowContainerScope
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction
import com.pico.spatial.ui.platform.resize.ContainerResizeType
import com.pico.spatial.ui.platform.resize.SpatialContainerUtils
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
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
import com.xiongzhipeng.enchron.designsystem.EnchronWindowMinimizeCapsule
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.GameStreamingScreen
import com.xiongzhipeng.enchron.gamestreaming.StreamSessionContentView
import com.xiongzhipeng.enchron.gamestreaming.StreamSpatialInputBridge
import com.xiongzhipeng.enchron.gamestreaming.StreamingCapsuleDeck
import com.xiongzhipeng.enchron.gamestreaming.StreamingCapsuleMode
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowserScreen
import com.xiongzhipeng.enchron.medialibrary.MediaFileEntry
import com.xiongzhipeng.enchron.medialibrary.mediaThumbnailArtworkKey
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediaserver.MediaServerScreen
import com.xiongzhipeng.enchron.mediasource.MediaIdentity
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.playback.EnvironmentPrefetchOwner
import com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository
import com.xiongzhipeng.enchron.playback.ImmersiveCinemaStage
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackLaunchQueue
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import com.xiongzhipeng.enchron.playback.PlayerWindowGlassPolicy
import com.xiongzhipeng.enchron.playback.PlayerWindowScreen
import com.xiongzhipeng.enchron.playback.showsGlass
import com.xiongzhipeng.enchron.playback.ViewingStateAuthority
import com.xiongzhipeng.enchron.playback.WindowPlaybackGeometryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EnchronApplication : Application() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            EnvironmentSceneRepository.shared.evictAll()
        }
    }

    private fun applyTransparentSpatialWindow(activity: Activity) {
        activity.window?.setFormat(PixelFormat.TRANSLUCENT)
        activity.window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        activity.window?.decorView?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                applyTransparentSpatialWindow(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                applyTransparentSpatialWindow(activity)
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        val graph = EnchronAppGraph.get(this)
        graph.startBackgroundPrewarm()
        graph.containerCoordinator.attachToApplication(this)
        StreamSpatialInputBridge.install(
            application = this,
            inputController = graph.moonlightCoordinator.inputController,
            isStreamingActive = { graph.moonlightCoordinator.isStreamingSessionActive() }
        )
        launch {
            DefaultWindowContainer {
                ObserveSpatialContainerResidency(ContainerKind.BROWSE, graph.containerCoordinator)
                val paramsUpdater = LocalWindowContainerParamsUpdater.current
                LaunchedEffect(paramsUpdater) {
                    runCatching { paramsUpdater.toggleMaterialBackground(false) }
                }
                val browseVisible by remember(graph.containerCoordinator) {
                    graph.containerCoordinator.residencyState
                        .map { it.browseVisible }
                        .distinctUntilChanged()
                }.collectAsState(initial = graph.containerCoordinator.residencyState.value.browseVisible)
                val browseShellActiveFlow = remember(graph.containerCoordinator) {
                    graph.containerCoordinator.residencyState
                        .map { it.shouldComposeBrowseShell }
                        .distinctUntilChanged()
                }
                val saveableStateHolder = rememberSaveableStateHolder()
                val browseConstraints = Modifier.windowConstraints(
                    minWidth = DesignTokens.Window.minWidth,
                    minHeight = DesignTokens.Window.minHeight
                )
                EnchronTheme(artworkStore = graph.artworkStore) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = if (browseVisible) 1f else 0f }
                                .let { base ->
                                    if (!browseVisible) base.clearAndSetSemantics {} else base
                                }
                        ) {
                            saveableStateHolder.SaveableStateProvider(BROWSE_WINDOW_ID) {
                                this@DefaultWindowContainer.EnchronBrowseShell(
                                    graph = graph,
                                    isShellActiveFlow = browseShellActiveFlow,
                                    modifier = browseConstraints
                                )
                            }
                        }
                        if (!browseVisible) {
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
                val paramsUpdater = LocalWindowContainerParamsUpdater.current
                EnchronTheme(artworkStore = graph.artworkStore) {
                    val residencySlice by remember(graph.containerCoordinator) {
                        graph.containerCoordinator.residencyState
                            .map { it.toPlayerWindowResidencySlice() }
                            .distinctUntilChanged()
                    }.collectAsState(
                        initial = graph.containerCoordinator.residencyState.value.toPlayerWindowResidencySlice()
                    )
                    val developerOverlayEnabled by remember(graph) {
                        graph.preferences
                            .map { it.developerOverlayEnabled }
                            .distinctUntilChanged()
                    }.collectAsState(initial = graph.preferences.value.developerOverlayEnabled)
                    val containerSlice by remember(graph.playbackRuntime) {
                        graph.playbackRuntime.playerWindowContainerSliceFlow
                    }.collectAsState(
                        initial = graph.playbackRuntime.uiState.value.toPlayerWindowContainerSlice()
                    )
                    val streamingIsLoading by graph.moonlightCoordinator.isSessionLoadingFlow.collectAsState()
                    val showsWindowGlass by remember(graph.playbackRuntime, graph.moonlightCoordinator) {
                        combine(
                            graph.playbackRuntime.uiState,
                            graph.moonlightCoordinator.isSessionLoadingFlow
                        ) { uiState, isLoading ->
                            PlayerWindowGlassPolicy.showsGlass(
                                state = uiState,
                                externalIsLoadingOverride = isLoading
                            )
                        }.distinctUntilChanged()
                    }.collectAsState(
                        initial = PlayerWindowGlassPolicy.showsGlass(
                            state = graph.playbackRuntime.uiState.value,
                            externalIsLoadingOverride = streamingIsLoading
                        )
                    )
                    val activity = LocalContext.current as? Activity
                    var sawActiveWindowSession by remember(activity) {
                        mutableStateOf(
                            containerSlice.isActive ||
                                residencySlice.hasActiveSession ||
                                residencySlice.phase != AppResidencyPhase.BROWSING
                        )
                    }
                    if (containerSlice.isActive ||
                        residencySlice.hasActiveSession ||
                        residencySlice.phase != AppResidencyPhase.BROWSING
                    ) {
                        sawActiveWindowSession = true
                    }
                    val isOrphan = residencySlice.orphanPlayerLaunched ||
                        (!sawActiveWindowSession &&
                            residencySlice.phase == AppResidencyPhase.BROWSING &&
                            !containerSlice.isActive &&
                            !residencySlice.hasActiveSession)
                    val effectiveShowsWindowGlass = !isOrphan &&
                        residencySlice.phase != AppResidencyPhase.CLOSING &&
                        (containerSlice.isActive || residencySlice.hasActiveSession) &&
                        showsWindowGlass
                    LaunchedEffect(paramsUpdater, effectiveShowsWindowGlass) {
                        runCatching { paramsUpdater.toggleMaterialBackground(effectiveShowsWindowGlass) }
                    }
                    if (isOrphan) {
                        LaunchedEffect(isOrphan, residencySlice.orphanPlayerLaunched) {
                            graph.containerCoordinator.recoverFromOrphanContainer(
                                ContainerKind.PLAYER_WINDOW,
                                activity
                            )
                        }
                        Box(modifier = Modifier.fillMaxSize())
                    } else if (residencySlice.phase == AppResidencyPhase.CLOSING ||
                        (!containerSlice.isActive && !residencySlice.hasActiveSession)
                    ) {
                        Box(modifier = Modifier.fillMaxSize())
                    } else {
                        val geometryPolicy = remember(containerSlice) {
                            WindowPlaybackGeometryPolicy.resolveForContainerSlice(containerSlice)
                        }
                        val context = LocalContext.current
                        val density = LocalDensity.current
                        val targetWidthPx = remember(geometryPolicy.defaultWidthDp, density) {
                            with(density) { geometryPolicy.defaultWidthDp.dp.roundToPx() }
                        }
                        val targetHeightPx = remember(geometryPolicy.defaultHeightDp, density) {
                            with(density) { geometryPolicy.defaultHeightDp.dp.roundToPx() }
                        }
                        LaunchedEffect(containerSlice.isActive, targetWidthPx, targetHeightPx) {
                            if (containerSlice.isActive && targetWidthPx > 0 && targetHeightPx > 0) {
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
                            developerStatsEnabled = developerOverlayEnabled,
                            onEnterImmersiveStage = { env, appearance ->
                                graph.containerCoordinator.transitionToImmersiveStage(env, appearance)
                            },
                            onClosePlayerWindow = {
                                graph.containerCoordinator.closePlayerWindowToBrowse()
                            },
                            externalOverlayContent = {
                                StreamSessionContentView(
                                    coordinator = graph.moonlightCoordinator
                                )
                            },
                            externalBottomDeckContent = {
                                StreamingCapsuleDeck(
                                    coordinator = graph.moonlightCoordinator,
                                    runtime = graph.playbackRuntime,
                                    mode = if (containerSlice.presentation == PlaybackPresentation.DOCKED) {
                                        StreamingCapsuleMode.DOCKED
                                    } else {
                                        StreamingCapsuleMode.WINDOW
                                    },
                                    onEnterImmersiveStage = { env, appearance ->
                                        graph.containerCoordinator.transitionToImmersiveStage(env, appearance)
                                    },
                                    onExitImmersiveStage = {
                                        graph.containerCoordinator.transitionFromImmersiveStageToWindow()
                                    }
                                )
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
                    val residencySlice by remember(graph.containerCoordinator) {
                        graph.containerCoordinator.residencyState
                            .map { it.toStageResidencySlice() }
                            .distinctUntilChanged()
                    }.collectAsState(
                        initial = graph.containerCoordinator.residencyState.value.toStageResidencySlice()
                    )
                    val developerOverlayEnabled by remember(graph) {
                        graph.preferences
                            .map { it.developerOverlayEnabled }
                            .distinctUntilChanged()
                    }.collectAsState(initial = graph.preferences.value.developerOverlayEnabled)
                    val stageSlice by remember(graph.playbackRuntime) {
                        graph.playbackRuntime.stageContainerSliceFlow
                    }.collectAsState(
                        initial = graph.playbackRuntime.uiState.value.toStageContainerSlice()
                    )
                    val activity = LocalContext.current as? Activity
                    var sawActiveStageSession by remember(activity) {
                        mutableStateOf(
                            stageSlice.isActive ||
                                residencySlice.hasActiveSession ||
                                residencySlice.environmentPreviewOpen
                        )
                    }
                    if (stageSlice.isActive ||
                        residencySlice.hasActiveSession ||
                        residencySlice.environmentPreviewOpen
                    ) {
                        sawActiveStageSession = true
                    }
                    val isOrphan = residencySlice.orphanPlayerLaunched ||
                        (!sawActiveStageSession &&
                            !stageSlice.isActive &&
                            !residencySlice.hasActiveSession &&
                            !residencySlice.environmentPreviewOpen)
                    if (isOrphan) {
                        LaunchedEffect(isOrphan, residencySlice.orphanPlayerLaunched) {
                            graph.containerCoordinator.recoverFromOrphanContainer(
                                ContainerKind.IMMERSIVE_STAGE,
                                activity
                            )
                        }
                        Box(modifier = Modifier.fillMaxSize())
                    } else if (!stageSlice.isActive &&
                        !residencySlice.hasActiveSession &&
                        !residencySlice.environmentPreviewOpen
                    ) {
                        Box(modifier = Modifier.fillMaxSize())
                    } else {
                        ImmersiveCinemaStage(
                            runtime = graph.playbackRuntime,
                            developerStatsEnabled = developerOverlayEnabled,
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
            coordinator.bindContainerActivity(kind, activity, stateOwner as? SpatialContainer)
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
                        coordinator.onContainerStaged(kind, activity)
                    }
                    SpatialContainerStateEvent.ON_UNSTAGED -> {
                        if (hasBeenStaged) {
                            hasBeenStaged = false
                            coordinator.onContainerUnstaged(kind, activity)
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
    val items: List<PlaybackQueueItem>,
    val startIndex: Int,
    val savedPositionUs: Long
)

@OptIn(ExperimentalComposeUiApi::class, ExperimentalCoroutinesApi::class)
@Composable
private fun WindowContainerScope.EnchronBrowseShell(
    graph: EnchronAppGraph,
    isShellActiveFlow: Flow<Boolean>,
    modifier: Modifier = Modifier
) {
    val selectedTab by graph.selectedTab.collectAsState()
    val preferences by graph.preferences.collectAsState()
    val isPlaybackActive by remember(graph.playbackRuntime) {
        graph.playbackRuntime.uiState.map { it.isActive }.distinctUntilChanged()
    }.collectAsState(initial = graph.playbackRuntime.uiState.value.isActive)
    val browsePlaybackIssue by remember(graph.playbackRuntime) {
        graph.playbackRuntime.uiState
            .map { if (!it.isActive) it.activeIssue else null }
            .distinctUntilChanged()
    }.collectAsState(
        initial = graph.playbackRuntime.uiState.value.let { if (!it.isActive) it.activeIssue else null }
    )
    val activeContainer by graph.containerCoordinator.activeContainer.collectAsState()
    val securityQuestion by graph.connectionSecurityPrompt.questionFlow.collectAsState()
    val layoutDirection = LocalLayoutDirection.current
    val isRtl = remember(layoutDirection) { layoutDirection == LayoutDirection.Rtl }
    val playbackLaunchScope = rememberCoroutineScope()
    val density = LocalDensity.current

    var environmentsCompact by rememberSaveable { mutableStateOf(false) }
    var environmentHomeTransitioning by remember { mutableStateOf(false) }
    var isContainerShrunk by remember { mutableStateOf(false) }
    var didInitializeCompactState by remember { mutableStateOf(false) }
    var isResolvingPlaybackRequest by remember { mutableStateOf(false) }
    var pendingResumeDecision by remember { mutableStateOf<PendingResumeDecision?>(null) }

    val defaultExpandedWidthPx = remember(density) {
        with(density) { DesignTokens.Window.defaultWidth.roundToPx() }
    }
    val defaultExpandedHeightPx = remember(density) {
        with(density) { DesignTokens.Window.defaultHeight.roundToPx() }
    }
    var expandedSizePx by remember {
        mutableStateOf(IntSize(defaultExpandedWidthPx, defaultExpandedHeightPx))
    }

    val compactWidthPx = remember(density) {
        with(density) { DesignTokens.EnvironmentHome.compactWidth.roundToPx() }
    }

    val plateMorph = remember { Animatable(if (environmentsCompact) 0f else 1f) }
    val contentAlpha = remember { Animatable(if (environmentsCompact) 0f else 1f) }
    val miniControlsAlpha = remember { Animatable(if (environmentsCompact) 1f else 0f) }

    LaunchedEffect(selectedTab) {
        if (selectedTab != EnchronPrimaryTab.ENVIRONMENTS && environmentsCompact) {
            environmentsCompact = false
        }
    }

    LaunchedEffect(environmentsCompact) {
        if (!didInitializeCompactState) {
            didInitializeCompactState = true
            if (!environmentsCompact) return@LaunchedEffect
        }
        val morphSpec = spring<Float>(dampingRatio = 0.92f, stiffness = 75f)
        val contentFadeMs = DesignTokens.AnimationToken.environmentContentFadeDurationMs
        val controlsFadeMs = DesignTokens.AnimationToken.environmentControlsFadeDurationMs
        val plateDurationMs = DesignTokens.AnimationToken.environmentPlateMorphDurationMs
        if (environmentsCompact) {
            environmentHomeTransitioning = true
            coroutineScope {
                launch {
                    contentAlpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = contentFadeMs, easing = FastOutSlowInEasing)
                    )
                }
                launch {
                    plateMorph.animateTo(targetValue = 0f, animationSpec = morphSpec)
                }
                launch {
                    delay((plateDurationMs - controlsFadeMs).coerceAtLeast(0).toLong())
                    miniControlsAlpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = controlsFadeMs, easing = LinearOutSlowInEasing)
                    )
                }
            }
            environmentHomeTransitioning = false
            isContainerShrunk = true
        } else {
            environmentHomeTransitioning = true
            isContainerShrunk = false
            coroutineScope {
                launch {
                    miniControlsAlpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = controlsFadeMs, easing = FastOutSlowInEasing)
                    )
                }
                launch {
                    plateMorph.animateTo(targetValue = 1f, animationSpec = morphSpec)
                }
                launch {
                    delay((plateDurationMs - contentFadeMs).coerceAtLeast(0).toLong())
                    contentAlpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = contentFadeMs, easing = LinearOutSlowInEasing)
                    )
                }
            }
            environmentHomeTransitioning = false
        }
    }

    val isEnvironmentOpen = activeContainer == "immersive_stage"
    val isDarkAppearance = preferences.tidalAppearance == EnvironmentAppearance.DARK
    val togglePreviewEnvironment: (CinemaEnvironmentId) -> Unit = { env ->
        if (isEnvironmentOpen) {
            graph.playbackRuntime.exitImmersive()
            if (graph.playbackRuntime.uiState.value.isActive) {
                graph.containerCoordinator.exitImmersiveStageToPlayerWindow()
            } else {
                graph.containerCoordinator.closeImmersiveStageToBrowse()
            }
        } else if (env != CinemaEnvironmentId.OCEAN) {
            val isPlaybackActive = graph.playbackRuntime.uiState.value.isActive
            graph.playbackRuntime.setEnvironment(env)
            graph.playbackRuntime.setAppearance(preferences.tidalAppearance)
            val target = graph.playbackRuntime.enterImmersive(env)
            graph.containerCoordinator.openEnvironmentPreview(
                environment = env,
                appearance = preferences.tidalAppearance
            )
            if (!isPlaybackActive && !environmentsCompact) {
                playbackLaunchScope.launch {
                    delay(DesignTokens.EnvironmentHome.autoCollapsePressDelayMs.toLong())
                    if (graph.containerCoordinator.activeContainer.value == "immersive_stage") {
                        environmentsCompact = true
                    }
                }
            }
        }
    }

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

    val viewingRecords by remember(graph.playbackRuntime.viewingStateStore, isShellActiveFlow) {
        isShellActiveFlow.flatMapLatest { active ->
            if (active) graph.playbackRuntime.viewingStateStore.recordsFlow else emptyFlow()
        }
    }.collectAsState(initial = graph.playbackRuntime.viewingStateStore.recordsFlow.value)
    val artworkRevision by remember(graph.artworkStore, isShellActiveFlow) {
        isShellActiveFlow.flatMapLatest { active ->
            if (active) graph.artworkStore.revision else emptyFlow()
        }
    }.collectAsState(initial = graph.artworkStore.revision.value)
    val viewingProgressByMediaId = remember(viewingRecords) {
        viewingRecords.mapValues { (_, rec) ->
            when {
                rec.watched -> 1f
                rec.durationUs > 0L -> (rec.positionUs.toFloat() / rec.durationUs.toFloat()).coerceIn(0f, 1f)
                else -> 0f
            }
        }
    }

    val launchWithPolicy: (PlaybackLaunchQueue) -> Unit = { launchQueue ->
        val queueItem = launchQueue.targetItem
        if (queueItem != null) {
            val resumePosUs = when (queueItem.viewingStateAuthority) {
                ViewingStateAuthority.MEDIA_SERVER -> queueItem.resumePositionUs.coerceAtLeast(0L)
                ViewingStateAuthority.ENCHRON_PERSISTENCE -> {
                    val savedRecord = graph.playbackRuntime.viewingStateStore.get(queueItem.id)
                    savedRecord?.takeIf { !it.watched && it.positionUs > 0L }?.positionUs ?: 0L
                }
            }
            if (resumePosUs > 0L && preferences.resumePolicy == ResumePlaybackPolicy.ASK_EVERY_TIME) {
                pendingResumeDecision = PendingResumeDecision(
                    items = launchQueue.items,
                    startIndex = launchQueue.startIndex,
                    savedPositionUs = resumePosUs
                )
            } else {
                val effectiveStartUs = when (preferences.resumePolicy) {
                    ResumePlaybackPolicy.ALWAYS_START_OVER -> 0L
                    ResumePlaybackPolicy.ALWAYS_RESUME,
                    ResumePlaybackPolicy.ASK_EVERY_TIME -> resumePosUs
                }
                val effectiveQueue = launchQueue.withTargetStartPosition(effectiveStartUs)
                playbackLaunchScope.launch {
                    isResolvingPlaybackRequest = true
                    try {
                        openQueue(graph, effectiveQueue)
                    } finally {
                        isResolvingPlaybackRequest = false
                    }
                }
            }
        }
    }

    val isMorphingOrCompact = environmentsCompact || environmentHomeTransitioning || plateMorph.value < 0.999f
    val showExpandedPlate = !environmentsCompact || environmentHomeTransitioning || plateMorph.value > 0.001f
    val showMiniControls = environmentsCompact || environmentHomeTransitioning || miniControlsAlpha.value > 0.001f
    val showBrowseTabBar = (activeContainer == "browse_window" || (activeContainer == "immersive_stage" && !isPlaybackActive)) &&
        !environmentsCompact
    val expandedWidthDp = with(density) { expandedSizePx.width.toDp() }
    val expandedHeightDp = with(density) { expandedSizePx.height.toDp() }

    val constrainedModifier = modifier.windowConstraints(
        minWidth = if (isContainerShrunk) DesignTokens.EnvironmentHome.compactWidth else DesignTokens.Window.minWidth,
        minHeight = if (isContainerShrunk) DesignTokens.EnvironmentHome.compactHeight else DesignTokens.Window.minHeight
    )

    Box(
        modifier = constrainedModifier
            .fillMaxSize()
            .onSizeChanged { measured ->
                if (!environmentsCompact && !environmentHomeTransitioning && measured.width > compactWidthPx * 2) {
                    expandedSizePx = measured
                }
            }
            .semantics {
                testTagsAsResourceId = true
                testTag = "BrowseWindowRoot"
            },
        contentAlignment = Alignment.Center
    ) {
        SnackbarHost {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                EnchronEnvironmentMiniControls(
                    isDarkAppearance = isDarkAppearance,
                    isEnvironmentOpen = isEnvironmentOpen,
                    onToggleAppearance = {
                        val next = if (isDarkAppearance) EnvironmentAppearance.LIGHT else EnvironmentAppearance.DARK
                        graph.updatePreferences { it.copy(tidalAppearance = next) }
                        graph.playbackRuntime.setAppearance(next)
                    },
                    onRestore = { environmentsCompact = false },
                    onToggleEnvironment = { togglePreviewEnvironment(CinemaEnvironmentId.TIDAL) },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .let { base ->
                            if (showMiniControls) {
                                base.semantics { testTag = "EnvironmentsCompactScreen" }
                            } else {
                                base
                            }
                        },
                    morphProgress = plateMorph.value,
                    isMorphingOrCompact = isMorphingOrCompact,
                    expandedWidth = expandedWidthDp,
                    expandedHeight = expandedHeightDp,
                    miniControlsAlpha = miniControlsAlpha.value,
                    showMiniControls = showMiniControls,
                    expandedContent = if (showExpandedPlate) {
                        {
                            LevelContent(
                                levelKey = selectedTab,
                                isReady = true,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .alpha(contentAlpha.value)
                            ) { tab ->
                                when (tab) {
                                    EnchronPrimaryTab.FILES -> FilesBrowserScreen(
                                        controller = graph.filesController,
                                        libraryController = graph.libraryController,
                                        viewingProgressByMediaId = viewingProgressByMediaId,
                                        artworkRevision = artworkRevision,
                                        onPlayEntry = { entry, siblings ->
                                            val built = buildFileLaunchQueue(entry, siblings) { candidate ->
                                                buildFileQueueItem(graph, candidate)
                                            }
                                            if (built.errorMessage != null) {
                                                built.errorMessage
                                            } else {
                                                built.queue?.let(launchWithPolicy)
                                                null
                                            }
                                        }
                                    )
                                    EnchronPrimaryTab.EMBY -> MediaServerScreen(
                                        controller = graph.mediaServerController,
                                        filterKind = MediaServerKind.EMBY,
                                        onPlayQueue = launchWithPolicy
                                    )
                                    EnchronPrimaryTab.PLEX -> MediaServerScreen(
                                        controller = graph.mediaServerController,
                                        filterKind = MediaServerKind.PLEX,
                                        onPlayQueue = launchWithPolicy
                                    )
                                    EnchronPrimaryTab.JELLYFIN -> MediaServerScreen(
                                        controller = graph.mediaServerController,
                                        filterKind = MediaServerKind.JELLYFIN,
                                        onPlayQueue = launchWithPolicy
                                    )
                                    EnchronPrimaryTab.MOONLIGHT -> GameStreamingScreen(
                                        coordinator = graph.moonlightCoordinator,
                                        onLaunchStreamWindow = { graph.containerCoordinator.openPlayerWindow() }
                                    )
                                    EnchronPrimaryTab.SETTINGS -> EnchronSettingsScreen(graph = graph)
                                    EnchronPrimaryTab.ENVIRONMENTS -> EnvironmentsGalleryScreen(
                                        graph = graph,
                                        isEnvironmentOpen = isEnvironmentOpen,
                                        onCollapse = { environmentsCompact = true },
                                        onToggleEnvironment = togglePreviewEnvironment
                                    )
                                }
                            }

                            AnimatedVisibility(
                                visible = isResolvingPlaybackRequest,
                                enter = EnchronTransitions.chromeFadeIn,
                                exit = EnchronTransitions.chromeFadeOut,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .semantics { testTag = "PlayerUI-requestResolution-spinner" },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .clip(DesignTokens.ShapeToken.card)
                                            .background(EnchronVibrant.elevatedRowSurface)
                                            .border(
                                                DesignTokens.Stroke.subtle,
                                                DesignTokens.Surface.chromeBorder,
                                                DesignTokens.ShapeToken.card
                                            )
                                            .padding(DesignTokens.Spacing.xl),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)
                                    ) {
                                        EnchronLoadingRing()
                                        Text(
                                            text = stringResource(R.string.str_connecting_72021e),
                                            style = PicoTheme.typography.titleSmall,
                                            color = EnchronVibrant.secondaryText
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    }
                )

                if (showBrowseTabBar) {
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
                        openQueue(
                            graph,
                            PlaybackLaunchQueue(
                                items = activeResume.items,
                                startIndex = activeResume.startIndex
                            ).withTargetStartPosition(activeResume.savedPositionUs)
                        )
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
                        openQueue(
                            graph,
                            PlaybackLaunchQueue(
                                items = activeResume.items,
                                startIndex = activeResume.startIndex
                            ).withTargetStartPosition(0L)
                        )
                    } finally {
                        isResolvingPlaybackRequest = false
                    }
                }
            },
            onDismiss = { pendingResumeDecision = null }
        )
    }

    val activeBrowseIssue = browsePlaybackIssue
    if (activeBrowseIssue != null) {
        BrowsePlaybackErrorDialog(
            issue = activeBrowseIssue,
            onDismiss = { graph.playbackRuntime.dismissIssue() }
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun BrowsePlaybackErrorDialog(
    issue: PlaybackUserVisibleIssue,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = com.xiongzhipeng.enchron.playback.localizedPlaybackIssueTitle(issue),
                style = PicoTheme.typography.headlineSmall,
                color = EnchronVibrant.headlineText
            )
        },
        content = {
            Text(
                text = issue.detail,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText,
                modifier = Modifier.semantics {
                    testTagsAsResourceId = true
                    testTag = "PlaybackIssueBanner_${issue.code}"
                }
            )
        },
        buttons = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTagsAsResourceId = true },
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm, Alignment.End)
            ) {
                Button(
                    onClick = onDismiss,
                    colors = EnchronButtonStyles.neutral(),
                    modifier = Modifier.semantics { testTag = "BrowsePlaybackErrorDismiss" }
                ) {
                    Text(text = stringResource(R.string.str_ok_565339))
                }
            }
        }
    )
}

@OptIn(ExperimentalComposeUiApi::class)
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
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTagsAsResourceId = true },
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

@OptIn(ExperimentalComposeUiApi::class)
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
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { testTagsAsResourceId = true },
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
                    modifier = Modifier.semantics { testTag = "PlayerUI-resumeDecision-primary" }
                ) {
                    Text(text = stringResource(R.string.str_resume_d640c7))
                }
            }
        }
    )
}

private suspend fun openQueue(
    graph: EnchronAppGraph,
    queue: PlaybackLaunchQueue
): String? {
    val target = queue.targetItem ?: return "Unable to open playback item."
    val attempt = withContext(Dispatchers.IO) {
        runCatching {
            graph.playbackRuntime.enqueueAndPlay(queue.items, startIndex = queue.startIndex)
        }
    }
    if (attempt.getOrDefault(false)) {
        graph.containerCoordinator.openPlayerWindow()
        return null
    }
    val issue = graph.playbackRuntime.uiState.value.activeIssue
    if (issue != null) return "${issue.title}. ${issue.detail}"
    return attempt.exceptionOrNull()?.message ?: "Unable to open ${target.title}."
}

internal data class FileQueueBuildResult(
    val item: PlaybackQueueItem? = null,
    val errorMessage: String? = null
)

internal data class FileLaunchQueueBuildResult(
    val queue: PlaybackLaunchQueue? = null,
    val errorMessage: String? = null
)

internal fun buildFileLaunchQueue(
    target: MediaFileEntry,
    siblings: List<MediaFileEntry>,
    buildItem: (MediaFileEntry) -> FileQueueBuildResult
): FileLaunchQueueBuildResult {
    val targetBuilt = buildItem(target)
    if (targetBuilt.errorMessage != null || targetBuilt.item == null) {
        return FileLaunchQueueBuildResult(
            errorMessage = targetBuilt.errorMessage ?: "Unable to open ${target.name}."
        )
    }
    val items = mutableListOf<PlaybackQueueItem>()
    val seenIds = HashSet<String>(siblings.size)
    var startIndex = -1
    for (entry in siblings) {
        if (entry.isDirectory || !seenIds.add(entry.id)) continue
        if (entry.id == target.id) {
            startIndex = items.size
            items.add(targetBuilt.item)
        } else {
            val built = buildItem(entry)
            if (built.errorMessage == null && built.item != null) {
                items.add(built.item)
            }
        }
    }
    val queue = if (startIndex < 0) {
        PlaybackLaunchQueue(items = listOf(targetBuilt.item), startIndex = 0)
    } else {
        PlaybackLaunchQueue(items = items, startIndex = startIndex)
    }
    return FileLaunchQueueBuildResult(queue = queue)
}

private fun buildFileQueueItem(
    graph: EnchronAppGraph,
    entry: MediaFileEntry
): FileQueueBuildResult {
    if (entry.contentUri != null && entry.isBluRayDisc) {
        return FileQueueBuildResult(errorMessage = "Blu-ray ISO documents cannot be opened from document storage.")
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
    val normalizedPath = entry.path.replace('\\', '/')
    val directoryPath = normalizedPath.substringBeforeLast('/', "")
    val itemIdentity = if (entry.sourceKind == FileSourceKind.LOCAL_FOLDER) {
        MediaIdentity.localPathFallback(entry.path)
    } else {
        MediaIdentity.remote(entry.sourceId, entry.path)
    }
    val scopeKey = TrackPreferenceScope.file(
        sourceKey = entry.sourceId,
        directoryPath = directoryPath,
        fileName = entry.name,
        itemIdentity = itemIdentity
    )?.storageKey ?: TrackPreferenceScope.scopeKeyForTitle(entry.sourceId, entry.name)
    val item = PlaybackQueueItem(
        id = entry.id,
        title = entry.name,
        originKind = origin,
        localPath = localPath,
        seriesScopeKey = scopeKey,
        viewingStateAuthority = ViewingStateAuthority.ENCHRON_PERSISTENCE,
        artworkStorageKey = if (entry.isBluRayDisc) null else mediaThumbnailArtworkKey(entry.id),
        byteSourceFactory = if (needsByteSource) {
            {
                graph.filesController.openByteSourceFor(entry)
                    ?: error("Unable to open byte source for ${entry.name}")
            }
        } else null
    )
    return FileQueueBuildResult(item = item)
}

@Composable
private fun EnvironmentsGalleryScreen(
    graph: EnchronAppGraph,
    isEnvironmentOpen: Boolean,
    onCollapse: () -> Unit,
    onToggleEnvironment: (CinemaEnvironmentId) -> Unit
) {
    val preferences by graph.preferences.collectAsState()
    val cardEnvs = remember { listOf(CinemaEnvironmentId.OCEAN, CinemaEnvironmentId.TIDAL) }
    val activeDefault = if (preferences.defaultEnvironment == CinemaEnvironmentId.OCEAN) {
        CinemaEnvironmentId.TIDAL
    } else {
        preferences.defaultEnvironment
    }
    val initialIndex = remember(activeDefault) {
        cardEnvs.indexOf(activeDefault).coerceAtLeast(0)
    }
    var centeredIndex by rememberSaveable { mutableIntStateOf(initialIndex) }
    val isDark = preferences.tidalAppearance == EnvironmentAppearance.DARK

    val oceanTitle = stringResource(R.string.str_ocean_fed126)
    val tidalTitle = stringResource(R.string.str_tidal_f8251b)
    val comingSoonLabel = stringResource(R.string.pico_environment_coming_soon)
    val items = remember(activeDefault, isDark, oceanTitle, tidalTitle, comingSoonLabel) {
        listOf(
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.OCEAN.name,
                title = oceanTitle,
                lightImageRes = R.drawable.environment_ocean,
                darkImageRes = R.drawable.environment_ocean_dark,
                supportsAppearanceToggle = false,
                isDarkAppearance = isDark,
                isDefault = false,
                isPlaceholder = true,
                placeholderLabel = comingSoonLabel
            ),
            EnchronEnvironmentCarouselItem(
                id = CinemaEnvironmentId.TIDAL.name,
                title = tidalTitle,
                lightImageRes = R.drawable.environment_tidal,
                darkImageRes = R.drawable.environment_tidal_dark,
                supportsAppearanceToggle = true,
                isDarkAppearance = isDark,
                isDefault = activeDefault == CinemaEnvironmentId.TIDAL
            )
        )
    }

    val centeredEnv = cardEnvs[centeredIndex.coerceIn(0, cardEnvs.lastIndex)]
    LaunchedEffect(centeredEnv, preferences.tidalAppearance) {
        EnvironmentSceneRepository.shared.prefetch(
            environments = listOf(centeredEnv),
            owner = EnvironmentPrefetchOwner.APP,
            appearance = preferences.tidalAppearance
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .enchronContentPane()
            .semantics { testTag = "EnvironmentsGalleryScreen" },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.EnvironmentHome.headerHeight)
                .padding(horizontal = DesignTokens.Spacing.lg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.str_environments_07437c),
                style = PicoTheme.typography.titleLarge,
                color = EnchronVibrant.primaryText
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            EnchronEnvironmentCarousel(
                items = items,
                selectedIndex = centeredIndex.coerceIn(0, items.lastIndex),
                isEnvironmentActive = isEnvironmentOpen,
                onSelectIndex = { idx ->
                    centeredIndex = idx
                    val selected = cardEnvs[idx.coerceIn(0, cardEnvs.lastIndex)]
                    if (selected != CinemaEnvironmentId.OCEAN) {
                        graph.playbackRuntime.setCardEnvironment(selected)
                    }
                },
                onToggleAppearance = {
                    val next = if (isDark) EnvironmentAppearance.LIGHT else EnvironmentAppearance.DARK
                    graph.updatePreferences { it.copy(tidalAppearance = next) }
                    graph.playbackRuntime.setAppearance(next)
                },
                onSetDefault = { envId ->
                    val env = CinemaEnvironmentId.valueOf(envId)
                    if (env != CinemaEnvironmentId.OCEAN) {
                        graph.updatePreferences { it.copy(defaultEnvironment = env) }
                        graph.playbackRuntime.setCardEnvironment(env)
                    }
                },
                onToggleEnvironment = { envId ->
                    onToggleEnvironment(CinemaEnvironmentId.valueOf(envId))
                }
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesignTokens.EnvironmentHome.headerHeight)
                .padding(horizontal = DesignTokens.Spacing.lg),
            contentAlignment = Alignment.Center
        ) {
            EnchronWindowMinimizeCapsule(
                title = stringResource(R.string.str_collapse_window_daf049),
                accessibilityLabel = stringResource(R.string.str_minimize_environments_c03ab8),
                tag = "EnvironmentsMinimizeButton",
                onClick = onCollapse
            )
        }
    }
}
