package com.xiongzhipeng.enchron

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import android.os.Trace
import com.pico.spatial.core.container.SpatialContainer
import com.pico.spatial.ui.platform.containers.StageStyle
import com.pico.spatial.ui.platform.containers.closeStage as closePlatformStage
import com.pico.spatial.ui.platform.containers.closeWindowContainer
import com.pico.spatial.ui.platform.containers.minimizeWindowContainer
import com.pico.spatial.ui.platform.containers.openStage
import com.pico.spatial.ui.platform.containers.openWindowContainer
import com.pico.spatial.ui.platform.containers.restoreWindowContainer
import com.xiongzhipeng.enchron.designsystem.ArtworkStore
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamCoordinator
import com.xiongzhipeng.enchron.gamestreaming.StreamSessionActivity
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.medialibrary.LibraryController
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.ContainerIndexCache
import com.xiongzhipeng.enchron.mediasource.CredentialStore
import com.xiongzhipeng.enchron.mediasource.EncryptedCredentialStore
import com.xiongzhipeng.enchron.mediasource.MediaSourceTrace
import com.xiongzhipeng.enchron.mediasource.MediaTraceBridge
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import com.xiongzhipeng.enchron.playback.EnvironmentContext
import com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository
import com.xiongzhipeng.enchron.playback.ImmersiveSurroundingsEffect
import com.xiongzhipeng.enchron.playback.ImmersiveSurroundingsEffectPolicy
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackPresentationTransitionAppearance
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val APP_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

private fun beginAppTrace(section: String) {
    if (APP_TRACE_AVAILABLE) {
        Trace.beginSection(section)
    }
}

private fun endAppTrace() {
    if (APP_TRACE_AVAILABLE) {
        Trace.endSection()
    }
}

private fun beginAppAsyncTrace(section: String, cookie: Int) {
    if (APP_TRACE_AVAILABLE) {
        Trace.beginAsyncSection(section, cookie)
    }
}

private fun endAppAsyncTrace(section: String, cookie: Int) {
    if (APP_TRACE_AVAILABLE) {
        Trace.endAsyncSection(section, cookie)
    }
}

private object AndroidAppMediaTraceBridge : MediaTraceBridge {
    override fun beginSection(name: String) = beginAppTrace(name)
    override fun endSection() = endAppTrace()
    override fun beginAsyncSection(name: String, cookie: Int) = beginAppAsyncTrace(name, cookie)
    override fun endAsyncSection(name: String, cookie: Int) = endAppAsyncTrace(name, cookie)
}

enum class EnchronPrimaryTab {
    FILES,
    EMBY,
    PLEX,
    JELLYFIN,
    MOONLIGHT,
    SETTINGS,
    ENVIRONMENTS
}

enum class ResumePlaybackPolicy(val label: String) {
    ASK_EVERY_TIME("Ask Every Time"),
    ALWAYS_RESUME("Always Resume"),
    ALWAYS_START_OVER("Always Start Over")
}

enum class PlaybackEndBehavior(val label: String) {
    REPLAY("Replay"),
    PLAY_NEXT("Play Next");

    fun toPlaybackDomainBehavior(): com.xiongzhipeng.enchron.playback.PlaybackEndBehavior = when (this) {
        REPLAY -> com.xiongzhipeng.enchron.playback.PlaybackEndBehavior.REPEAT_ONE
        PLAY_NEXT -> com.xiongzhipeng.enchron.playback.PlaybackEndBehavior.PLAY_NEXT
    }
}

data class EnchronAppPreferences(
    val showEmbyTab: Boolean = true,
    val showPlexTab: Boolean = true,
    val showJellyfinTab: Boolean = true,
    val moonlightEnabled: Boolean = false,
    val resumePolicy: ResumePlaybackPolicy = ResumePlaybackPolicy.ASK_EVERY_TIME,
    val endBehavior: PlaybackEndBehavior = PlaybackEndBehavior.REPLAY,
    val defaultSpeed: Float = 1.0f,
    val autoHideSeconds: Int = 8,
    val lowerAmbientBrightness: Boolean = true,
    val playbackShortcutsEnabled: Boolean = true,
    val holdPlaybackSpeed: Float = 2.0f,
    val developerOverlayEnabled: Boolean = false,
    val developerDetailedMetrics: Boolean = false,
    val defaultEnvironment: CinemaEnvironmentId = CinemaEnvironmentId.defaultCardEnvironment,
    val tidalAppearance: EnvironmentAppearance = EnvironmentAppearance.LIGHT
)

interface SpatialContainerPlatformActions {
    fun openPlayerWindow()
    fun minimizeBrowseWindow()
    fun restoreBrowseWindow(): Boolean
    fun restoreOrOpenPlayerWindow()
    fun minimizePlayerWindow()
    fun closePlayerWindow()
    suspend fun openStage(
        style: StageStyle,
        surroundings: ImmersiveSurroundingsEffect = ImmersiveSurroundingsEffect.None
    )
    suspend fun closeStage()
    fun launchMainBrowseActivity()
    fun finishActivity(activity: Activity)
}

class DefaultSpatialContainerPlatformActions(
    private val appContext: Context,
    private val browseActivityProvider: () -> Activity? = { null }
) : SpatialContainerPlatformActions {
    override fun openPlayerWindow() {
        runCatching {
            appContext.openWindowContainer(
                EnchronApplication.PLAYER_WINDOW_ID,
                EnchronApplication.PLAYER_WINDOW_ID,
                Bundle()
            )
        }
    }

    override fun minimizeBrowseWindow() {
        val minimized = runCatching {
            appContext.minimizeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID)
        }.getOrDefault(false)
        if (!minimized) {
            runCatching {
                appContext.closeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID)
            }
        }
    }

    override fun restoreBrowseWindow(): Boolean {
        return runCatching {
            appContext.restoreWindowContainer(EnchronApplication.BROWSE_WINDOW_ID)
        }.getOrDefault(false)
    }

    override fun restoreOrOpenPlayerWindow() {
        val restored = runCatching {
            appContext.restoreWindowContainer(
                EnchronApplication.PLAYER_WINDOW_ID,
                EnchronApplication.PLAYER_WINDOW_ID
            )
        }.getOrDefault(false)
        if (!restored) {
            openPlayerWindow()
        }
    }

    override fun minimizePlayerWindow() {
        runCatching {
            appContext.minimizeWindowContainer(
                EnchronApplication.PLAYER_WINDOW_ID,
                EnchronApplication.PLAYER_WINDOW_ID
            )
        }
    }

    override fun closePlayerWindow() {
        runCatching {
            appContext.closeWindowContainer(
                EnchronApplication.PLAYER_WINDOW_ID,
                EnchronApplication.PLAYER_WINDOW_ID
            )
        }
    }

    override suspend fun openStage(
        style: StageStyle,
        surroundings: ImmersiveSurroundingsEffect
    ) {
        runCatching { appContext.openStage(EnchronApplication.IMMERSIVE_STAGE_ID, style, Bundle()) }
    }

    override suspend fun closeStage() {
        runCatching { closePlatformStage() }
    }

    override fun launchMainBrowseActivity() {
        runCatching {
            val intent = Intent(appContext, MainWindowActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            appContext.startActivity(intent)
        }
    }

    override fun finishActivity(activity: Activity) {
        runCatching {
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.finish()
                }
            }
        }
    }
}

class EnchronContainerCoordinator(
    private val appContext: Context,
    private val playbackRuntime: PlaybackRuntime? = null,
    scopeDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    platformActions: SpatialContainerPlatformActions? = null,
    private val transitionStepDelayMs: Long = 150L,
    private val stageTransitionDelayMs: Long = 200L,
    private val exitStageDelayMs: Long = 250L,
    private val environmentSceneRepository: EnvironmentSceneRepository? = EnvironmentSceneRepository.shared,
    private val playbackDimmingProvider: () -> Boolean = { true },
    private val exitScreenFadeDelayMs: Long = 280L,
    private val enterCutoverDurationMs: Long = (PlaybackPresentationTransitionAppearance.TARGET_FADE_DURATION_SECONDS * 1000.0).toLong(),
    private val exitCutoverDurationMs: Long = 280L,
    internal val pipelineSnapshotOverride: (() -> PlaybackPipelineSnapshot)? = null,
    internal val onPausedRefreshRequested: (() -> Unit)? = null,
    private val onStreamingStopRequested: (() -> Unit)? = null,
    private val onStreamingSuspendRequested: (() -> Unit)? = null,
    private val onStreamingResumeRequested: (() -> Unit)? = null,
    private val onAwaitStreamingStopCompletion: ((Long) -> Unit)? = null
) {
    private val mainScope = CoroutineScope(SupervisorJob() + scopeDispatcher)
    private val stateLock = Any()
    private val _residencyState = MutableStateFlow(AppResidencyState())
    val residencyState: StateFlow<AppResidencyState> = _residencyState.asStateFlow()

    private val _activeContainer = MutableStateFlow("browse_window")
    val activeContainer: StateFlow<String> = _activeContainer.asStateFlow()

    private val transitionMutex = Mutex()
    private val transitionEpoch = AtomicLong(0L)
    private val applicationAttached = AtomicBoolean(false)
    private val stageContainerStaged = AtomicBoolean(false)
    private val playerContainerReady = AtomicBoolean(false)
    @Volatile
    private var closingPlayerActivityRef: WeakReference<Activity>? = null
    private val activityRefs = ConcurrentHashMap<ContainerKind, WeakReference<Activity>>()
    private val activityKinds = Collections.synchronizedMap(WeakHashMap<Activity, ContainerKind>())
    private val boundContainers = Collections.synchronizedMap(WeakHashMap<Activity, SpatialContainer>())
    private val containerObservedAlive = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
    )
    private val platformActions: SpatialContainerPlatformActions = platformActions
        ?: DefaultSpatialContainerPlatformActions(appContext) {
            activityRefs[ContainerKind.BROWSE]?.get()
        }

    @Volatile
    private var lastStagePresentation: PlaybackPresentation = PlaybackPresentation.DOCKED

    fun attachToApplication(application: Application) {
        if (!applicationAttached.compareAndSet(false, true)) return

        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val kind = resolveContainerKind(activity) ?: return
                activityRefs[kind] = WeakReference(activity)
                markContainerAliveIfPresent(activity)
                if (kind == ContainerKind.IMMERSIVE_STAGE) {
                    stageContainerStaged.set(true)
                }
                if (kind == ContainerKind.PLAYER_WINDOW) {
                    if (closingPlayerActivityRef?.get() !== activity) {
                        closingPlayerActivityRef = null
                    }
                    playerContainerReady.set(true)
                }
                if (kind == ContainerKind.PLAYER_WINDOW || kind == ContainerKind.IMMERSIVE_STAGE) {
                    syncFromPlaybackRuntimeIfAvailable()
                    val current = _residencyState.value
                    val isOrphan = !current.hasActiveSession &&
                        (kind == ContainerKind.PLAYER_WINDOW || !current.environmentPreviewOpen)
                    if (isOrphan) {
                        dispatch(ResidencyAction.ColdOrphanContainerDetected(kind))
                    }
                }
            }

            override fun onActivityStarted(activity: Activity) {
                val kind = resolveContainerKind(activity) ?: return
                activityRefs[kind] = WeakReference(activity)
                markContainerAliveIfPresent(activity)
                if (kind == ContainerKind.IMMERSIVE_STAGE) {
                    stageContainerStaged.set(true)
                }
                if (kind == ContainerKind.PLAYER_WINDOW) {
                    if (closingPlayerActivityRef?.get() !== activity) {
                        closingPlayerActivityRef = null
                    }
                    playerContainerReady.set(true)
                }
                if (activity.isChangingConfigurations) return
                val interactive = isDeviceInteractive()
                if (interactive) {
                    if (_residencyState.value.appForeground != AppForegroundState.FOREGROUND) {
                        dispatch(ResidencyAction.ReturnToForeground(isInteractive = true))
                    }
                    val current = _residencyState.value
                    if (kind == ContainerKind.BROWSE &&
                        current.phase != AppResidencyPhase.BROWSING &&
                        current.phase != AppResidencyPhase.CLOSING
                    ) {
                        dispatch(ResidencyAction.ContainerStaged(ContainerKind.BROWSE))
                    }
                }
            }

            override fun onActivityResumed(activity: Activity) {
                val kind = resolveContainerKind(activity) ?: return
                if (kind == ContainerKind.PLAYER_WINDOW || kind == ContainerKind.IMMERSIVE_STAGE) {
                    requestPausedFrameRefresh(playbackRuntime)
                }
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                if (activity.isChangingConfigurations) return
                val kind = resolveContainerKind(activity) ?: return
                if (kind == ContainerKind.PLAYER_WINDOW && closingPlayerActivityRef?.get() === activity) {
                    return
                }
                val currentRef = activityRefs[kind]?.get()
                if (currentRef != null && currentRef !== activity) {
                    return
                }
                if (activity.isFinishing || isSpatialContainerClosed(activity)) {
                    dispatch(
                        ResidencyAction.ContainerDestroyed(
                            kind = kind,
                            isFinishing = true
                        )
                    )
                    return
                }
                dispatch(
                    ResidencyAction.ContainerUnstagedOrStopped(
                        kind = kind,
                        isInteractive = isDeviceInteractive()
                    )
                )
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                if (activity.isChangingConfigurations) return
                val kind = resolveContainerKind(activity) ?: return
                if (kind == ContainerKind.PLAYER_WINDOW && closingPlayerActivityRef?.get() === activity) {
                    closingPlayerActivityRef = null
                    containerObservedAlive.remove(activity)
                    boundContainers.remove(activity)
                    return
                }
                val currentRef = activityRefs[kind]?.get()
                if (currentRef != null && currentRef !== activity) {
                    containerObservedAlive.remove(activity)
                    boundContainers.remove(activity)
                    return
                }
                if (currentRef === activity) {
                    activityRefs.remove(kind)
                }
                if (kind == ContainerKind.IMMERSIVE_STAGE) {
                    stageContainerStaged.set(false)
                }
                if (kind == ContainerKind.PLAYER_WINDOW) {
                    playerContainerReady.set(false)
                }
                val containerClosed = isSpatialContainerClosed(activity)
                containerObservedAlive.remove(activity)
                boundContainers.remove(activity)
                val isClosing = activity.isFinishing || containerClosed
                dispatch(
                    ResidencyAction.ContainerDestroyed(
                        kind = kind,
                        isFinishing = isClosing
                    )
                )
                if (kind == ContainerKind.PLAYER_WINDOW || kind == ContainerKind.IMMERSIVE_STAGE) {
                    if (isClosing && _residencyState.value.internalTransition == InternalTransitionKind.OPENING_PLAYER) {
                        onStreamingStopRequested?.invoke()
                    }
                    onAwaitStreamingStopCompletion?.invoke(HOST_QUIT_DESTROY_WAIT_MS)
                }
            }
        })

        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        application.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> dispatch(ResidencyAction.ScreenOffLock)
                        Intent.ACTION_SCREEN_ON -> {
                            val keyguard = runCatching {
                                appContext.getSystemService(KeyguardManager::class.java)
                            }.getOrNull()
                            if (keyguard?.isKeyguardLocked != true && isDeviceInteractive()) {
                                dispatch(ResidencyAction.ReturnToForeground(isInteractive = true))
                            }
                        }
                        Intent.ACTION_USER_PRESENT -> dispatch(
                            ResidencyAction.ReturnToForeground(isInteractive = isDeviceInteractive())
                        )
                    }
                }
            },
            screenFilter,
            Context.RECEIVER_EXPORTED
        )
    }

    fun bindContainerActivity(
        kind: ContainerKind,
        activity: Activity,
        container: SpatialContainer? = null
    ) {
        activityRefs[kind] = WeakReference(activity)
        activityKinds[activity] = kind
        if (container != null) {
            boundContainers[activity] = container
        }
        markContainerAliveIfPresent(activity)
        if (kind == ContainerKind.IMMERSIVE_STAGE) {
            stageContainerStaged.set(true)
        }
        if (kind == ContainerKind.PLAYER_WINDOW) {
            playerContainerReady.set(true)
        }
    }

    private fun retrieveSpatialContainer(activity: Activity): SpatialContainer? {
        return runCatching {
            val mgrClass = Class.forName("com.pico.spatial.core.container.SpatialContainerManager")
            val method = mgrClass.getMethod(
                "retrieveSpatialContainer",
                Activity::class.java,
                Int::class.javaObjectType
            )
            method.invoke(null, activity, null) as? SpatialContainer
        }.getOrNull()
    }

    private fun markContainerAliveIfPresent(activity: Activity) {
        if (retrieveSpatialContainer(activity) != null) {
            containerObservedAlive.add(activity)
        }
    }

    private fun isSpatialContainerClosed(activity: Activity): Boolean {
        val bound = boundContainers[activity]
        if (bound != null) {
            val alive = runCatching {
                bound.javaClass.getMethod("getAlive\$spatialsdk_core_core").invoke(bound) as? Boolean
            }.getOrNull()
            if (alive == false) return true
            val containerId = runCatching {
                bound.javaClass.getMethod("getContainerId\$spatialsdk_core_core").invoke(bound) as? Int
            }.getOrNull()
            if (containerId != null) {
                val inRegistry = runCatching {
                    val mgrClass = Class.forName("com.pico.spatial.core.container.SpatialContainerManager")
                    val instance = mgrClass.getField("INSTANCE").get(null)
                    val map = mgrClass.getMethod("getContainers\$spatialsdk_core_core").invoke(instance) as? Map<*, *>
                    map?.containsKey(containerId)
                }.getOrNull()
                if (inRegistry == false) return true
            }
        }
        if (!containerObservedAlive.contains(activity)) return false
        return retrieveSpatialContainer(activity) == null
    }

    fun resolveContainerKind(activity: Activity): ContainerKind? {
        if (activity is MainWindowActivity) return ContainerKind.BROWSE
        activityKinds[activity]?.let { return it }
        val containerName = retrieveSpatialContainer(activity)?.name
            ?: extractContainerNameFromIntent(activity.intent)
        return when (containerName) {
            EnchronApplication.BROWSE_WINDOW_ID -> ContainerKind.BROWSE
            EnchronApplication.PLAYER_WINDOW_ID -> ContainerKind.PLAYER_WINDOW
            EnchronApplication.IMMERSIVE_STAGE_ID -> ContainerKind.IMMERSIVE_STAGE
            else -> null
        }?.also { activityKinds[activity] = it }
    }

    private fun extractContainerNameFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        val bundles = buildList {
            intent.getBundleExtra("pico_os_params")?.let { add(it) }
            intent.extras?.let { add(it) }
            runCatching {
                val spaceIntentClass = Class.forName("android.content.SpaceIntent")
                val getExtrasMethod = spaceIntentClass.getMethod("getExtras", Intent::class.java)
                (getExtrasMethod.invoke(null, intent) as? Bundle)?.let { add(it) }
            }
        }
        for (bundle in bundles) {
            val stageId = bundle.getString("pico.spatial.stage.id")
            if (!stageId.isNullOrBlank()) return stageId
            val windowId = bundle.getString("pico.spatial.windowcontainer.id")
            if (!windowId.isNullOrBlank()) return windowId
        }
        return null
    }

    fun isDeviceInteractive(): Boolean {
        val pm = runCatching { appContext.getSystemService(PowerManager::class.java) }.getOrNull()
        return pm?.isInteractive ?: true
    }

    fun syncPlaybackStatus(isActive: Boolean, isPlaying: Boolean) {
        dispatch(ResidencyAction.PlaybackSessionSynced(hasActiveSession = isActive, isPlaying = isPlaying))
    }

    fun onContainerStaged(kind: ContainerKind, activity: Activity? = null) {
        if (activity != null) {
            activityRefs[kind] = WeakReference(activity)
            activityKinds[activity] = kind
            markContainerAliveIfPresent(activity)
        }
        if (kind == ContainerKind.IMMERSIVE_STAGE) {
            stageContainerStaged.set(true)
            requestPausedFrameRefresh(playbackRuntime)
        }
        if (kind == ContainerKind.PLAYER_WINDOW) {
            if (activity != null && closingPlayerActivityRef?.get() !== activity) {
                closingPlayerActivityRef = null
            }
            playerContainerReady.set(true)
            requestPausedFrameRefresh(playbackRuntime)
        }
        dispatch(ResidencyAction.ContainerStaged(kind))
    }

    fun onContainerUnstaged(kind: ContainerKind, activity: Activity? = null) {
        if (kind == ContainerKind.PLAYER_WINDOW && activity != null && closingPlayerActivityRef?.get() === activity) {
            return
        }
        if (activity != null) {
            val currentRef = activityRefs[kind]?.get()
            if (currentRef != null && currentRef !== activity) {
                return
            }
        }
        if (kind == ContainerKind.IMMERSIVE_STAGE) {
            stageContainerStaged.set(false)
        }
        dispatch(
            ResidencyAction.ContainerUnstagedOrStopped(
                kind = kind,
                isInteractive = isDeviceInteractive()
            )
        )
    }

    fun recoverFromOrphanContainer(kind: ContainerKind, activity: Activity?) {
        if (activity != null) {
            activityRefs[kind] = WeakReference(activity)
            if (activity.isFinishing) return
        }
        syncFromPlaybackRuntimeIfAvailable()
        val state = _residencyState.value
        val isOrphan = state.phase == AppResidencyPhase.BROWSING &&
            !state.hasActiveSession &&
            (kind == ContainerKind.PLAYER_WINDOW || !state.environmentPreviewOpen)
        if (isOrphan && !state.orphanPlayerLaunched) {
            dispatch(ResidencyAction.ColdOrphanContainerDetected(kind))
        } else if (state.orphanPlayerLaunched && activity != null) {
            platformActions.finishActivity(activity)
        }
    }

    fun openPlayerWindow() {
        syncFromPlaybackRuntimeIfAvailable()
        dispatch(ResidencyAction.OpenPlaybackWindow)
        syncPausedStateIfNeeded()
    }

    fun closePlayerWindowToBrowse() {
        dispatch(ResidencyAction.ClosePlaybackToBrowse)
    }

    fun closePlaybackToBrowseOnFatalError() {
        dispatch(ResidencyAction.ClosePlaybackToBrowse)
    }

    fun openImmersiveStage(presentation: PlaybackPresentation) {
        lastStagePresentation = presentation
        syncFromPlaybackRuntimeIfAvailable()
        dispatch(ResidencyAction.EnterImmersiveStage, presentation)
        syncPausedStateIfNeeded()
    }

    fun transitionToImmersiveStage(
        environment: CinemaEnvironmentId? = null,
        appearance: EnvironmentAppearance? = null
    ): PlaybackPresentation? {
        val rt = playbackRuntime ?: return null
        val transition = rt.beginEnterImmersiveTransition(environment, appearance) ?: return null
        val targetPresentation = transition.targetPresentation
        lastStagePresentation = targetPresentation
        val targetEnv = transition.targetEnvironment.environment
        val targetAppearance = appearance ?: rt.uiState.value.appearance
        val prepEpoch = transitionEpoch.incrementAndGet()
        mainScope.launch {
            if (targetPresentation == PlaybackPresentation.DOCKED &&
                targetEnv != null &&
                stageTransitionDelayMs > 0L
            ) {
                environmentSceneRepository?.waitForPrefetch(targetEnv, targetAppearance)
            }
            if (transitionEpoch.get() != prepEpoch ||
                rt.uiState.value.presentationTransition?.id != transition.id
            ) {
                return@launch
            }
            rt.allowPresentationSourceRendererRelease()
            syncFromPlaybackRuntimeIfAvailable()
            val enterAction = if (rt.uiState.value.externalSession != null) {
                ResidencyAction.EnterImmersiveStageRetainingPlayer
            } else {
                ResidencyAction.EnterImmersiveStage
            }
            val emitted = dispatch(enterAction, targetPresentation)
            if (emitted.none { it is ResidencyEffect.OpenStage }) {
                rt.rollbackPresentationTransition()
            } else {
                syncPausedStateIfNeeded()
            }
        }
        return targetPresentation
    }

    fun openEnvironmentPreview(
        environment: CinemaEnvironmentId,
        appearance: EnvironmentAppearance
    ) {
        val rt = playbackRuntime
        rt?.setEnvironment(environment)
        rt?.setAppearance(appearance)
        val prepEpoch = transitionEpoch.incrementAndGet()
        mainScope.launch {
            if (stageTransitionDelayMs > 0L) {
                environmentSceneRepository?.waitForPrefetch(environment, appearance)
            }
            if (transitionEpoch.get() != prepEpoch) return@launch
            val target = rt?.enterImmersive(environment) ?: PlaybackPresentation.DOCKED
            openImmersiveStage(target)
        }
    }

    fun exitImmersiveStageToPlayerWindow() {
        dispatch(ResidencyAction.ExitImmersiveStageToPlayer)
    }

    fun transitionFromImmersiveStageToWindow(): PlaybackPresentation? {
        val rt = playbackRuntime
        val transition = rt?.beginExitImmersiveTransition()
        val target = transition?.targetPresentation
            ?: rt?.uiState?.value?.presentation?.exitImmersiveTarget()
            ?: PlaybackPresentation.WINDOW
        if (transition == null && rt != null && rt.uiState.value.presentationTransition != null) {
            return null
        }
        val emitted = dispatch(ResidencyAction.ExitImmersiveStageToPlayer, target)
        if (emitted.none { it is ResidencyEffect.CloseStage || it is ResidencyEffect.RestoreOrOpenPlayerWindow }) {
            rt?.rollbackPresentationTransition()
        }
        return target
    }

    fun closeImmersiveStageToBrowse() {
        val state = _residencyState.value
        if (state.phase == AppResidencyPhase.BROWSING && !state.hasActiveSession) {
            dispatch(ResidencyAction.CloseEnvironmentPreview)
        } else {
            dispatch(ResidencyAction.ClosePlaybackToBrowse)
        }
    }

    private fun syncFromPlaybackRuntimeIfAvailable() {
        val rt = playbackRuntime ?: return
        val st = rt.uiState.value
        val isPlaying = st.isActive && (
            st.externalSession != null ||
                st.pipeline.status == PlaybackPipelineStatus.RUNNING
            )
        dispatch(ResidencyAction.PlaybackSessionSynced(hasActiveSession = st.isActive, isPlaying = isPlaying))
    }

    private fun syncPausedStateIfNeeded() {
        val rt = playbackRuntime ?: return
        val st = rt.uiState.value
        if (st.isActive && st.externalSession == null && st.pipeline.status == PlaybackPipelineStatus.PAUSED) {
            dispatch(ResidencyAction.PlaybackSessionSynced(hasActiveSession = true, isPlaying = false))
        }
    }

    fun dispatch(
        action: ResidencyAction,
        presentation: PlaybackPresentation? = null
    ): List<ResidencyEffect> {
        val previousForeground: AppForegroundState
        val effects: List<ResidencyEffect>
        val nextState: AppResidencyState
        synchronized(stateLock) {
            previousForeground = _residencyState.value.appForeground
            val (reduced, emitted) = AppResidencyReducer.reduce(_residencyState.value, action)
            nextState = reduced
            effects = emitted
            _residencyState.value = nextState
            _activeContainer.value = nextState.activeContainerName
        }
        if (effects.isNotEmpty()) {
            executeEffects(effects, nextState, presentation ?: lastStagePresentation)
        }
        if (previousForeground != AppForegroundState.FOREGROUND &&
            nextState.appForeground == AppForegroundState.FOREGROUND &&
            nextState.phase != AppResidencyPhase.BROWSING &&
            nextState.phase != AppResidencyPhase.CLOSING &&
            playbackRuntime?.uiState?.value?.externalSession != null
        ) {
            onStreamingResumeRequested?.invoke()
        }
        return effects
    }

    private fun runImmediateEffects(effects: List<ResidencyEffect>) {
        for (effect in effects) {
            when (effect) {
                ResidencyEffect.PausePlaybackAndFlushProgress -> {
                    if (playbackRuntime?.uiState?.value?.externalSession != null) {
                        onStreamingSuspendRequested?.invoke()
                    } else {
                        playbackRuntime?.pause()
                        playbackRuntime?.flushViewingProgress()
                    }
                }
                ResidencyEffect.StopPlaybackAndFlushProgress -> {
                    onStreamingStopRequested?.invoke()
                    if (playbackRuntime?.uiState?.value?.isActive == true) {
                        playbackRuntime.flushViewingProgress()
                        playbackRuntime.stopPlayback()
                    }
                }
                ResidencyEffect.FlushViewingProgress -> {
                    playbackRuntime?.flushViewingProgress()
                }
                is ResidencyEffect.FinishOrphanContainer -> {
                    activityRefs.remove(effect.kind)?.get()?.let { act ->
                        platformActions.finishActivity(act)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun executeEffects(
        effects: List<ResidencyEffect>,
        targetState: AppResidencyState,
        presentation: PlaybackPresentation
    ) {
        val hasSpatialEffects = effects.any {
            it !is ResidencyEffect.PausePlaybackAndFlushProgress &&
                it !is ResidencyEffect.StopPlaybackAndFlushProgress &&
                it !is ResidencyEffect.FlushViewingProgress
        }
        if (!hasSpatialEffects) {
            runImmediateEffects(effects)
            return
        }

        val epoch = transitionEpoch.incrementAndGet()
        val traceCookie = epoch.toInt()
        val traceEnded = AtomicBoolean(false)
        val endTraceOnce = {
            if (traceEnded.compareAndSet(false, true)) {
                endAppAsyncTrace("enchron.container.transition", traceCookie)
            }
        }
        beginAppAsyncTrace("enchron.container.transition", traceCookie)
        try {
            runImmediateEffects(effects)
            val job = mainScope.launch {
                transitionMutex.withLock {
                    if (transitionEpoch.get() != epoch) return@withLock
                    executeSpatialEffectsLocked(effects, targetState, presentation, epoch)
                }
            }
            job.invokeOnCompletion { endTraceOnce() }
        } catch (t: Throwable) {
            endTraceOnce()
            throw t
        }
    }

    private suspend fun executeSpatialEffectsLocked(
        effects: List<ResidencyEffect>,
        targetState: AppResidencyState,
        presentation: PlaybackPresentation,
        epoch: Long
    ) {
        val hasFinishOrphan = effects.filterIsInstance<ResidencyEffect.FinishOrphanContainer>().firstOrNull()
        if (hasFinishOrphan != null) {
            when (hasFinishOrphan.kind) {
                ContainerKind.PLAYER_WINDOW -> condemnAndClosePlayerWindow()
                ContainerKind.IMMERSIVE_STAGE -> {
                    stageContainerStaged.set(false)
                    platformActions.closeStage()
                }
                ContainerKind.BROWSE -> Unit
            }
            if (ResidencyEffect.RestoreBrowseWindow in effects) {
                restoreBrowseOrLaunchMain()
            }
            dispatch(ResidencyAction.FinishOrphanStubRecovery)
            return
        }

        val hasOpenPlayer = ResidencyEffect.OpenPlayerWindow in effects
        val hasOpenStage = ResidencyEffect.OpenStage in effects
        val hasCloseStage = ResidencyEffect.CloseStage in effects
        val hasClosePlayer = ResidencyEffect.ClosePlayerWindow in effects
        val hasRestorePlayer = ResidencyEffect.RestoreOrOpenPlayerWindow in effects
        val hasMinimizePlayer = ResidencyEffect.MinimizePlayerWindow in effects
        val hasMinimizeBrowse = ResidencyEffect.MinimizeBrowseWindow in effects
        val hasRestoreBrowse = ResidencyEffect.RestoreBrowseWindow in effects

        val restorePlayerBeforeCloseStage = hasCloseStage && hasRestorePlayer && !hasOpenStage
        val restoreBrowseBeforeCloseStage = hasCloseStage &&
            hasRestoreBrowse &&
            !hasOpenStage &&
            targetState.appForeground == AppForegroundState.FOREGROUND
        val restoreBrowseBeforeClosePlayer = hasClosePlayer &&
            hasRestoreBrowse &&
            !hasOpenPlayer &&
            !hasCloseStage &&
            targetState.appForeground == AppForegroundState.FOREGROUND

        if (hasCloseStage && !hasOpenStage && !restorePlayerBeforeCloseStage && !restoreBrowseBeforeCloseStage) {
            stageContainerStaged.set(false)
            platformActions.closeStage()
            playbackRuntime?.commitPresentationTransition()
        }
        if (hasClosePlayer && !restoreBrowseBeforeClosePlayer) {
            condemnAndClosePlayerWindow()
        }

        if (hasOpenPlayer) {
            awaitClosingPlayerTeardown(epoch)
            if (transitionEpoch.get() != epoch) return
            platformActions.openPlayerWindow()
            if (hasMinimizeBrowse) {
                if (transitionStepDelayMs > 0L) delay(transitionStepDelayMs)
                if (transitionEpoch.get() != epoch) return
                platformActions.minimizeBrowseWindow()
            }
            ensurePlayerContainerOpened(epoch)
            if (transitionEpoch.get() != epoch) return
            if (targetState.internalTransition != InternalTransitionKind.NONE &&
                targetState.internalTransition != InternalTransitionKind.CLOSING_TO_BROWSE
            ) {
                dispatch(ResidencyAction.CompleteInternalTransition)
            }
            return
        }

        if (hasOpenStage) {
            val style = if (presentation == PlaybackPresentation.PANORAMA) StageStyle.Full else StageStyle.Progressive
            val surroundings = resolveStageSurroundings(presentation)
            val rt = playbackRuntime
            val activeTransition = rt?.uiState?.value?.presentationTransition
                ?.takeIf { it.targetPresentation.usesImmersiveStage }
            val baselineSnap = rt?.let { readPipelineSnapshot(it) }
            var baselineFrames = baselineSnap?.decodedVideoFrames ?: 0L
            val baselineEpoch = baselineSnap?.epoch ?: 0L
            if (baselineSnap != null &&
                (baselineSnap.surfaceOwner == SurfaceOwnerKind.NONE || baselineSnap.decodedVideoFrames == 0L)
            ) {
                baselineFrames = 0L
            }
            stageContainerStaged.set(false)
            platformActions.openStage(style, surroundings)
            if (rt != null && baselineFrames > 0L) {
                val postOpenSnap = readPipelineSnapshot(rt)
                if (postOpenSnap.surfaceOwner == SurfaceOwnerKind.NONE || postOpenSnap.decodedVideoFrames < baselineFrames) {
                    baselineFrames = 0L
                }
            }
            if (stageTransitionDelayMs > 0L) {
                val pollStepMs = minOf(STAGE_READY_POLL_MS, stageTransitionDelayMs).coerceAtLeast(1L)
                val maxStageWaitMs = stageTransitionDelayMs + STAGE_READY_TIMEOUT_MS
                var waitedMs = 0L
                while (waitedMs < maxStageWaitMs &&
                    transitionEpoch.get() == epoch &&
                    (!stageContainerStaged.get() || !_residencyState.value.stageAlive)
                ) {
                    if (rt != null && baselineFrames > 0L) {
                        val pollSnap = readPipelineSnapshot(rt)
                        if (pollSnap.surfaceOwner == SurfaceOwnerKind.NONE || pollSnap.decodedVideoFrames < baselineFrames) {
                            baselineFrames = 0L
                        }
                    }
                    delay(pollStepMs)
                    waitedMs += pollStepMs
                }
            }
            if (transitionEpoch.get() != epoch) return
            if (rt != null && baselineFrames > 0L) {
                val preBindSnap = readPipelineSnapshot(rt)
                if (preBindSnap.surfaceOwner == SurfaceOwnerKind.NONE || preBindSnap.decodedVideoFrames < baselineFrames) {
                    baselineFrames = 0L
                }
            }
            if (activeTransition != null) {
                rt.allowPresentationTargetRendererBinding()
            }
            requestPausedFrameRefresh(rt)
            val canMinimize = stageTransitionDelayMs == 0L || stageContainerStaged.get()
            if (canMinimize && hasMinimizePlayer) {
                platformActions.minimizePlayerWindow()
            }
            if (canMinimize && hasMinimizeBrowse) {
                platformActions.minimizeBrowseWindow()
            }
            if (activeTransition != null) {
                if (stageTransitionDelayMs > 0L) {
                    waitForTargetSurfaceSettlement(
                        rt = rt,
                        targetOwner = SurfaceOwnerKind.STAGE,
                        baselineDecodedFrames = baselineFrames,
                        baselineEpoch = baselineEpoch,
                        epoch = epoch
                    )
                    if (transitionEpoch.get() != epoch) return
                }
                rt.beginPresentationVisualCutover()
                if (stageTransitionDelayMs > 0L && enterCutoverDurationMs > 0L) {
                    delay(enterCutoverDurationMs)
                    if (transitionEpoch.get() != epoch) return
                }
            }
            if (targetState.internalTransition != InternalTransitionKind.NONE &&
                targetState.internalTransition != InternalTransitionKind.CLOSING_TO_BROWSE
            ) {
                dispatch(ResidencyAction.CompleteInternalTransition)
            }
            if (activeTransition != null) {
                rt.commitPresentationTransition()
            }
            return
        }

        if (hasCloseStage && hasRestorePlayer) {
            val rt = playbackRuntime
            val activeTransition = rt?.uiState?.value?.presentationTransition
                ?.takeIf { it.previousPresentation.usesImmersiveStage && it.targetPresentation.usesPlayerWindow }
            val baselineSnap = rt?.let { readPipelineSnapshot(it) }
            var baselineFrames = baselineSnap?.decodedVideoFrames ?: 0L
            val baselineEpoch = baselineSnap?.epoch ?: 0L
            if (activeTransition != null && transitionStepDelayMs > 0L && exitScreenFadeDelayMs > 0L) {
                delay(exitScreenFadeDelayMs)
                if (transitionEpoch.get() != epoch) return
            }
            if (activeTransition != null) {
                rt.allowPresentationSourceRendererRelease()
            }
            if (rt != null && baselineFrames > 0L) {
                val postReleaseSnap = readPipelineSnapshot(rt)
                if (postReleaseSnap.surfaceOwner == SurfaceOwnerKind.NONE || postReleaseSnap.decodedVideoFrames < baselineFrames) {
                    baselineFrames = 0L
                }
            }
            val hadLivePlayer = playerContainerReady.get()
            platformActions.restoreOrOpenPlayerWindow()
            if (rt != null && baselineFrames > 0L) {
                val postRestoreSnap = readPipelineSnapshot(rt)
                if (postRestoreSnap.surfaceOwner == SurfaceOwnerKind.NONE || postRestoreSnap.decodedVideoFrames < baselineFrames) {
                    baselineFrames = 0L
                }
            }
            if (activeTransition != null) {
                rt.allowPresentationTargetRendererBinding()
            }
            if (transitionStepDelayMs > 0L) {
                delay(transitionStepDelayMs)
                if (!hadLivePlayer) {
                    var waitedMs = 0L
                    while (waitedMs < STAGE_READY_TIMEOUT_MS &&
                        transitionEpoch.get() == epoch &&
                        !playerContainerReady.get()
                    ) {
                        if (rt != null && baselineFrames > 0L) {
                            val pollSnap = readPipelineSnapshot(rt)
                            if (pollSnap.surfaceOwner == SurfaceOwnerKind.NONE || pollSnap.decodedVideoFrames < baselineFrames) {
                                baselineFrames = 0L
                            }
                        }
                        delay(STAGE_READY_POLL_MS)
                        waitedMs += STAGE_READY_POLL_MS
                    }
                }
                if (transitionEpoch.get() != epoch) return
            }
            stageContainerStaged.set(false)
            platformActions.closeStage()
            if (exitStageDelayMs > 0L) {
                delay(exitStageDelayMs)
                if (transitionEpoch.get() != epoch) return
            }
            requestPausedFrameRefresh(rt)
            if (activeTransition != null) {
                if (transitionStepDelayMs > 0L) {
                    waitForTargetSurfaceSettlement(
                        rt = rt,
                        targetOwner = SurfaceOwnerKind.WINDOW,
                        baselineDecodedFrames = baselineFrames,
                        baselineEpoch = baselineEpoch,
                        epoch = epoch
                    )
                    if (transitionEpoch.get() != epoch) return
                }
                rt.beginPresentationVisualCutover()
                if (transitionStepDelayMs > 0L && exitCutoverDurationMs > 0L) {
                    delay(exitCutoverDurationMs)
                    if (transitionEpoch.get() != epoch) return
                }
            }
            if (targetState.internalTransition != InternalTransitionKind.NONE &&
                targetState.internalTransition != InternalTransitionKind.CLOSING_TO_BROWSE
            ) {
                dispatch(ResidencyAction.CompleteInternalTransition)
            }
            if (activeTransition != null) {
                rt.commitPresentationTransition(restoreControlsIfPausedOrEnded = true)
            }
            return
        }

        if (hasRestoreBrowse) {
            if (restoreBrowseBeforeCloseStage) {
                restoreBrowseOrLaunchMain()
                if (transitionStepDelayMs > 0L) {
                    delay(transitionStepDelayMs)
                    if (transitionEpoch.get() != epoch) return
                }
                stageContainerStaged.set(false)
                platformActions.closeStage()
            } else if (restoreBrowseBeforeClosePlayer) {
                restoreBrowseOrLaunchMain()
                if (transitionStepDelayMs > 0L) {
                    delay(transitionStepDelayMs)
                    if (transitionEpoch.get() != epoch) return
                }
                condemnAndClosePlayerWindow()
            } else if (targetState.appForeground == AppForegroundState.FOREGROUND) {
                if (hasClosePlayer) {
                    if (transitionStepDelayMs > 0L) delay(transitionStepDelayMs)
                    if (transitionEpoch.get() != epoch) return
                }
                restoreBrowseOrLaunchMain()
            }
            if (targetState.phase == AppResidencyPhase.CLOSING ||
                targetState.internalTransition == InternalTransitionKind.CLOSING_TO_BROWSE
            ) {
                dispatch(ResidencyAction.CompleteClosingToBrowse)
            }
            return
        }

        if (hasRestorePlayer) {
            awaitClosingPlayerTeardown(epoch)
            if (transitionEpoch.get() != epoch) return
            platformActions.restoreOrOpenPlayerWindow()
            if (hasMinimizeBrowse) {
                if (transitionStepDelayMs > 0L) delay(transitionStepDelayMs)
                if (transitionEpoch.get() != epoch) return
                platformActions.minimizeBrowseWindow()
            }
            ensurePlayerContainerOpened(epoch)
            return
        }

        if (hasMinimizeBrowse) {
            platformActions.minimizeBrowseWindow()
        }
    }

    private fun condemnAndClosePlayerWindow() {
        val condemned = activityRefs.remove(ContainerKind.PLAYER_WINDOW)?.get()
        if (condemned != null && !condemned.isDestroyed) {
            closingPlayerActivityRef = WeakReference(condemned)
        }
        playerContainerReady.set(false)
        platformActions.closePlayerWindow()
    }

    private suspend fun awaitClosingPlayerTeardown(epoch: Long) {
        if (transitionStepDelayMs <= 0L) return
        var waitedMs = 0L
        while (waitedMs < PLAYER_REOPEN_TEARDOWN_TIMEOUT_MS && transitionEpoch.get() == epoch) {
            val closing = closingPlayerActivityRef?.get()
            if (closing == null || closing.isDestroyed || isSpatialContainerClosed(closing)) {
                closingPlayerActivityRef = null
                return
            }
            delay(STAGE_READY_POLL_MS)
            waitedMs += STAGE_READY_POLL_MS
        }
    }

    private suspend fun ensurePlayerContainerOpened(epoch: Long) {
        if (transitionStepDelayMs <= 0L || playerContainerReady.get()) return
        var waitedMs = 0L
        while (waitedMs < 450L && transitionEpoch.get() == epoch && !playerContainerReady.get()) {
            delay(STAGE_READY_POLL_MS)
            waitedMs += STAGE_READY_POLL_MS
        }
        val activePlayerAct = activityRefs[ContainerKind.PLAYER_WINDOW]?.get()
        val hasMountingPlayer = activePlayerAct != null &&
            !activePlayerAct.isFinishing &&
            !activePlayerAct.isDestroyed &&
            closingPlayerActivityRef?.get() !== activePlayerAct
        if (!playerContainerReady.get() && !hasMountingPlayer && transitionEpoch.get() == epoch) {
            platformActions.openPlayerWindow()
            var retryWaitedMs = 0L
            while (retryWaitedMs < 350L && transitionEpoch.get() == epoch && !playerContainerReady.get()) {
                delay(STAGE_READY_POLL_MS)
                retryWaitedMs += STAGE_READY_POLL_MS
            }
        }
    }

    private fun restoreBrowseOrLaunchMain() {
        val restored = platformActions.restoreBrowseWindow()
        if (!restored) {
            platformActions.launchMainBrowseActivity()
        }
    }

    private fun resolveStageSurroundings(presentation: PlaybackPresentation): ImmersiveSurroundingsEffect {
        val ui = playbackRuntime?.uiState?.value ?: return ImmersiveSurroundingsEffect.None
        val envContext = if (presentation == PlaybackPresentation.PANORAMA) {
            EnvironmentContext.None
        } else {
            val env = ui.presentationTransition?.targetEnvironment?.environment ?: ui.environment
            EnvironmentContext.Active(
                environment = env,
                effect = if (env.supportsDarkAppearance) ui.appearance else null
            )
        }
        return ImmersiveSurroundingsEffectPolicy.resolve(
            presentation = presentation,
            environmentContext = envContext,
            transition = ui.presentationTransition,
            sourceRendererMayRelease = ui.sourceRendererMayRelease,
            playbackDimmingEnabled = playbackDimmingProvider()
        )
    }

    private fun readPipelineSnapshot(rt: PlaybackRuntime): PlaybackPipelineSnapshot =
        pipelineSnapshotOverride?.invoke() ?: rt.currentPipelineSnapshot()

    private fun requestPausedFrameRefresh(rt: PlaybackRuntime?) {
        rt?.refreshPausedFrameIfNeeded()
        onPausedRefreshRequested?.invoke()
    }

    private suspend fun waitForTargetSurfaceSettlement(
        rt: PlaybackRuntime,
        targetOwner: SurfaceOwnerKind,
        baselineDecodedFrames: Long,
        baselineEpoch: Long,
        epoch: Long
    ) {
        val ui = rt.uiState.value
        if (pipelineSnapshotOverride == null && (!ui.isActive || ui.externalSession != null)) return
        val initialSnap = readPipelineSnapshot(rt)
        if (initialSnap.metadata.width <= 0) return
        var effectiveBaseline = baselineDecodedFrames
        var requestedPausedRefreshAfterAttach = false
        var waitedMs = 0L
        while (waitedMs < FIRST_FRAME_SETTLE_TIMEOUT_MS && transitionEpoch.get() == epoch) {
            val snap = readPipelineSnapshot(rt)
            if (snap.surfaceOwner == SurfaceOwnerKind.NONE || snap.decodedVideoFrames < effectiveBaseline) {
                effectiveBaseline = 0L
            }
            val ownerReady = snap.surfaceOwner == targetOwner
            if (ownerReady &&
                !requestedPausedRefreshAfterAttach &&
                (snap.status == PlaybackPipelineStatus.PAUSED || snap.status == PlaybackPipelineStatus.ENDED)
            ) {
                requestedPausedRefreshAfterAttach = true
                requestPausedFrameRefresh(rt)
            }
            val decodedAfterSwitch = snap.decodedVideoFrames > effectiveBaseline ||
                (ownerReady && snap.decodedVideoFrames in 1L until effectiveBaseline && !snap.isSeekInProgress) ||
                (ownerReady &&
                    snap.status == PlaybackPipelineStatus.PAUSED &&
                    !snap.isSeekInProgress &&
                    snap.queuedVideoPackets == 0L &&
                    snap.decodedVideoFrames >= 1L &&
                    (snap.epoch > baselineEpoch || requestedPausedRefreshAfterAttach) &&
                    waitedMs >= STAGE_READY_POLL_MS * 2)
            val endedSettledAtEof = ownerReady &&
                snap.status == PlaybackPipelineStatus.ENDED &&
                !snap.isSeekInProgress
            if (ownerReady && (decodedAfterSwitch || endedSettledAtEof)) {
                return
            }
            if (snap.status == PlaybackPipelineStatus.FAILED || snap.status == PlaybackPipelineStatus.STOPPED) {
                return
            }
            delay(STAGE_READY_POLL_MS)
            waitedMs += STAGE_READY_POLL_MS
        }
    }

    private companion object {
        const val STAGE_READY_POLL_MS: Long = 25L
        const val STAGE_READY_TIMEOUT_MS: Long = 1_500L
        const val FIRST_FRAME_SETTLE_TIMEOUT_MS: Long = 1_200L
        const val PLAYER_REOPEN_TEARDOWN_TIMEOUT_MS: Long = 750L
        const val HOST_QUIT_DESTROY_WAIT_MS: Long = 3_000L
    }
}

class EnchronAppGraph(
    val appContext: Context,
    deferStartupIo: Boolean = true,
    autoPrewarmInBackground: Boolean = deferStartupIo,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {
    val storageDir: File = File(appContext.filesDir, "enchron_state")
    private val artworkStoreLazy = lazy { ArtworkStore(File(appContext.cacheDir, "enchron_artwork")) }
    val artworkStore: ArtworkStore by artworkStoreLazy
    val containerIndexDir: File = File(appContext.cacheDir, "enchron_container_index")
    private val containerIndexCacheLazy = lazy { ContainerIndexCache(containerIndexDir) }
    val containerIndexCache: ContainerIndexCache by containerIndexCacheLazy
    private val preferencesKv: JsonFileKeyValueStore = JsonFileKeyValueStore(
        backingFile = File(storageDir, "preferences.json"),
        deferInitialLoad = deferStartupIo
    )
    val preferencesStore: EnchronPreferencesStore = EnchronPreferencesStore(
        kv = preferencesKv,
        isDebugBuild = BuildConfig.DEBUG
    )
    val modalPresentationCoordinator: AppModalPresentationCoordinator = AppModalPresentationCoordinator()
    val connectionSecurityPrompt: ConnectionSecurityPrompt = ConnectionSecurityPrompt(modalPresentationCoordinator)
    private val credentialStoreLazy = lazy {
        storageDir.mkdirs()
        EncryptedCredentialStore(File(storageDir, "credentials.enc"))
    }
    val credentialStore: EncryptedCredentialStore by credentialStoreLazy
    private val deferredCredentialStore: CredentialStore = object : CredentialStore {
        override fun put(credential: StoredCredential) = credentialStore.put(credential)
        override fun get(sourceId: String): StoredCredential? = credentialStore.get(sourceId)
        override fun remove(sourceId: String) = credentialStore.remove(sourceId)
        override fun clearAll() = credentialStore.clearAll()
        override fun allSourceIds(): Set<String> = credentialStore.allSourceIds()
    }
    private val pinStoreLazy = lazy { CertificatePinStore(File(storageDir, "certificate_pins.json")) }
    val pinStore: CertificatePinStore by pinStoreLazy
    val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(
        approvalHandler = { host ->
            connectionSecurityPrompt.requestApproval(ConnectionSecurityQuestion.CleartextCredentials(host))
        }
    )
    val playbackRuntime: PlaybackRuntime = PlaybackRuntime(
        context = appContext,
        storageDir = storageDir,
        deferStoreLoad = deferStartupIo,
        onSaveArtworkBitmap = { key, bitmap ->
            artworkStore.putBitmap(key, bitmap)
        }
    )
    private val storageManagerLazy = lazy {
        AppStorageManager(
            artworkStore = artworkStore,
            containerIndexDirectory = containerIndexDir,
            viewingStateStore = playbackRuntime.viewingStateStore,
            containerIndexCache = containerIndexCache
        )
    }
    val storageManager: AppStorageManager by storageManagerLazy
    val certificateChangePlaybackBoundary: ServerCertificateChangePlaybackBoundary =
        ServerCertificateChangePlaybackBoundary(
            hasActivePlayback = { playbackRuntime.uiState.value.isActive },
            isPlaybackPlaying = {
                val st = playbackRuntime.uiState.value
                st.isActive && st.pipeline.status.name == "RUNNING"
            },
            pausePlayback = { playbackRuntime.pause() },
            setUserVisibleIssue = { issue ->
                if (issue != null) {
                    playbackRuntime.reportIssue(issue)
                }
            },
            recordDiagnostic = {}
        )
    private val trustPolicyLazy = lazy {
        ServerTrustPolicy(
            pinStore = pinStore,
            onApprovalRequested = { host, fp ->
                runBlocking {
                    connectionSecurityPrompt.requestApproval(
                        ConnectionSecurityQuestion.UnverifiedCertificate(
                            ServerCertificateApproval.FirstContact(
                                ServerCertificateInfo(
                                    address = host,
                                    certificateName = host,
                                    sha256Fingerprint = fp
                                )
                            )
                        )
                    )
                }
            },
            onCertificateChanged = { host, prev, obs ->
                certificateChangePlaybackBoundary.receive(
                    ServerCertificateChange(
                        address = host,
                        previousFingerprint = prev,
                        currentFingerprint = obs
                    )
                )
            }
        )
    }
    val trustPolicy: ServerTrustPolicy by trustPolicyLazy
    val filesController: FilesBrowsingController = FilesBrowsingController(
        credentialStore = deferredCredentialStore,
        trustPolicyProvider = { trustPolicy },
        cleartextPolicy = cleartextPolicy,
        sourcesFile = File(storageDir, "file_sources.json"),
        contentResolver = appContext.contentResolver,
        onSourceError = { sourceTitle, err ->
            playbackRuntime.reportIssue(
                PlaybackUserVisibleIssue.SourceUnavailable(
                    title = "Source unavailable: $sourceTitle",
                    detail = err.message ?: err.javaClass.simpleName
                )
            )
        },
        deferInitialLoad = deferStartupIo,
        containerIndexCacheProvider = { containerIndexCache }
    )
    val libraryController: LibraryController = LibraryController(
        libraryFile = File(storageDir, "library.json"),
        deferInitialLoad = deferStartupIo
    )
    val mediaServerController: MediaServerController = MediaServerController(
        credentialStore = deferredCredentialStore,
        trustPolicyProvider = { trustPolicy },
        cleartextPolicy = cleartextPolicy,
        serversFile = File(storageDir, "media_servers.json"),
        deferInitialLoad = deferStartupIo,
        containerIndexCacheProvider = { containerIndexCache }
    )
    private val moonlightCoordinatorLazy = lazy {
        MoonlightStreamCoordinator(
            playbackRuntime = playbackRuntime,
            context = appContext,
            storageDir = storageDir,
            deferInitialLoad = deferStartupIo
        )
    }
    val moonlightCoordinator: MoonlightStreamCoordinator by moonlightCoordinatorLazy
    val isMoonlightStreamingActive: Boolean
        get() = moonlightCoordinatorLazy.isInitialized() &&
            moonlightCoordinator.isStreamingSessionActive()

    private val preferencesSyncLock = Any()
    @Volatile
    private var preferencesHydrated: Boolean = !deferStartupIo
    private val _preferences = MutableStateFlow(
        if (deferStartupIo) EnchronAppPreferences() else preferencesStore.loadPreferences()
    )
    val preferences: StateFlow<EnchronAppPreferences> = _preferences.asStateFlow()

    val containerCoordinator: EnchronContainerCoordinator = EnchronContainerCoordinator(
        appContext = appContext,
        playbackRuntime = playbackRuntime,
        scopeDispatcher = mainDispatcher,
        playbackDimmingProvider = { _preferences.value.lowerAmbientBrightness },
        onStreamingStopRequested = {
            if (moonlightCoordinatorLazy.isInitialized() && moonlightCoordinator.hasActiveOrPendingStream()) {
                moonlightCoordinator.endStream()
            }
        },
        onStreamingSuspendRequested = {
            if (moonlightCoordinatorLazy.isInitialized()) {
                moonlightCoordinator.suspendActiveStream()
            }
        },
        onStreamingResumeRequested = {
            if (moonlightCoordinatorLazy.isInitialized() &&
                moonlightCoordinator.state.value.sessionSnapshot.activity == StreamSessionActivity.SUSPENDED
            ) {
                moonlightCoordinator.resumeSuspendedStream()
            }
        },
        onAwaitStreamingStopCompletion = { timeoutMs ->
            if (moonlightCoordinatorLazy.isInitialized()) {
                moonlightCoordinator.awaitPendingHostQuit(timeoutMs)
            }
        }
    )
    private val graphScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val ioPrewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prewarmStarted = AtomicBoolean(false)

    private val _selectedTab = MutableStateFlow(EnchronPrimaryTab.FILES)
    val selectedTab: StateFlow<EnchronPrimaryTab> = _selectedTab.asStateFlow()

    init {
        MediaSourceTrace.bridge = AndroidAppMediaTraceBridge
        if (!deferStartupIo) {
            storageDir.mkdirs()
            containerIndexDir.mkdirs()
            applyPreferencesToRuntimeAndTabs(_preferences.value)
        } else if (autoPrewarmInBackground) {
            startBackgroundPrewarm()
        }
        playbackRuntime.onFatalPlaybackFailure = {
            containerCoordinator.closePlaybackToBrowseOnFatalError()
        }
        graphScope.launch {
            playbackRuntime.uiState
                .map { st ->
                    val isPlaying = st.isActive && (
                        st.externalSession != null ||
                            st.pipeline.status == PlaybackPipelineStatus.RUNNING
                        )
                    st.isActive to isPlaying
                }
                .distinctUntilChanged()
                .collect { (isActive, isPlaying) ->
                    containerCoordinator.syncPlaybackStatus(isActive = isActive, isPlaying = isPlaying)
                }
        }
    }

    fun startBackgroundPrewarm() {
        if (!prewarmStarted.compareAndSet(false, true)) return
        ioPrewarmScope.launch {
            runCatching { storageDir.mkdirs() }
            runCatching { hydratePreferencesIfNeeded() }
        }
        ioPrewarmScope.launch {
            runCatching { playbackRuntime.prewarmStores() }
            runCatching { artworkStore }
        }
        ioPrewarmScope.launch {
            runCatching { filesController.prewarm() }
            runCatching { libraryController.prewarm() }
            runCatching { mediaServerController.prewarm() }
        }
        ioPrewarmScope.launch {
            runCatching { moonlightCoordinator.prewarm() }
        }
        ioPrewarmScope.launch {
            runCatching { pinStore }
            runCatching { trustPolicy }
            runCatching { credentialStore }
        }
    }

    fun ensurePrewarmed() {
        storageDir.mkdirs()
        hydratePreferencesIfNeeded()
        playbackRuntime.prewarmStores()
        filesController.prewarm()
        libraryController.prewarm()
        mediaServerController.prewarm()
        moonlightCoordinator.prewarm()
        artworkStore
        pinStore
    }

    private fun hydratePreferencesIfNeeded() {
        if (preferencesHydrated) return
        val loaded: EnchronAppPreferences
        synchronized(preferencesSyncLock) {
            if (preferencesHydrated) return
            preferencesKv.prewarm()
            loaded = preferencesStore.loadPreferences()
            _preferences.value = loaded
            preferencesHydrated = true
        }
        applyPreferencesToRuntimeAndTabs(loaded)
    }

    private fun applyPreferencesToRuntimeAndTabs(prefs: EnchronAppPreferences) {
        playbackRuntime.setAutoHideSeconds(prefs.autoHideSeconds)
        playbackRuntime.setPlaybackShortcutsEnabled(prefs.playbackShortcutsEnabled)
        playbackRuntime.setHoldPlaybackSpeed(prefs.holdPlaybackSpeed)
        playbackRuntime.setEndBehavior(prefs.endBehavior.toPlaybackDomainBehavior())
        val visibility = MediaLibraryTabVisibility(
            emby = prefs.showEmbyTab,
            plex = prefs.showPlexTab,
            jellyfin = prefs.showJellyfinTab
        )
        _selectedTab.value = _selectedTab.value.contentDestination(visibility, prefs.moonlightEnabled)
    }

    fun selectTab(tab: EnchronPrimaryTab) {
        val prefs = _preferences.value
        val visibility = MediaLibraryTabVisibility(
            emby = prefs.showEmbyTab,
            plex = prefs.showPlexTab,
            jellyfin = prefs.showJellyfinTab
        )
        _selectedTab.value = tab.contentDestination(visibility, prefs.moonlightEnabled)
    }

    fun updatePreferences(transform: (EnchronAppPreferences) -> EnchronAppPreferences) {
        val current: EnchronAppPreferences
        synchronized(preferencesSyncLock) {
            if (!preferencesHydrated) {
                preferencesKv.prewarm()
                _preferences.value = preferencesStore.loadPreferences()
                preferencesHydrated = true
            }
            _preferences.update { prev ->
                val updated = transform(prev)
                updated.copy(
                    holdPlaybackSpeed = HoldPlaybackSpeedPolicy.normalizeFloat(updated.holdPlaybackSpeed)
                )
            }
            current = _preferences.value
            preferencesStore.savePreferences(current)
        }
        applyPreferencesToRuntimeAndTabs(current)
    }

    fun coldRestartPlayback() {
        playbackRuntime.stopPlayback()
        containerCoordinator.closePlayerWindowToBrowse()
    }

    fun resetPlaybackCache() {
        playbackRuntime.resetCleanState()
        storageManager.clearContainerIndexCache()
        containerCoordinator.closePlayerWindowToBrowse()
    }

    fun resetCleanState(
        keepSources: Boolean = true,
        resetLibrary: Boolean = !keepSources
    ) {
        playbackRuntime.resetCleanState()
        if (resetLibrary) {
            libraryController.resetCleanState()
            if (keepSources) {
                filesController.resetTransientSources()
            }
        }
        if (!keepSources) {
            filesController.resetCleanState()
            mediaServerController.resetCleanState()
            moonlightCoordinator.resetCleanState()
            pinStore.clear()
            credentialStore.clearAll()
        }
        storageManager.clearArtworkCache()
        storageManager.clearContainerIndexCache()
        val defaults = EnchronAppPreferences()
        synchronized(preferencesSyncLock) {
            preferencesHydrated = true
            preferencesStore.clear()
            _preferences.value = defaults
        }
        applyPreferencesToRuntimeAndTabs(defaults)
        _selectedTab.value = EnchronPrimaryTab.FILES
        containerCoordinator.closePlayerWindowToBrowse()
    }

    fun reloadPersistedSources() {
        credentialStore.reload()
        pinStore.reload()
        filesController.reloadPersistedSources()
        mediaServerController.reloadPersistedServers()
        moonlightCoordinator.reloadPersistedHosts()
    }

    companion object {
        @Volatile
        private var instance: EnchronAppGraph? = null

        fun get(context: Context): EnchronAppGraph {
            return instance ?: synchronized(this) {
                instance ?: EnchronAppGraph(context.applicationContext).also { instance = it }
            }
        }
    }
}
