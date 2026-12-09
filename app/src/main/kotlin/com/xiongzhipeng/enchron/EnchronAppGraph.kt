package com.xiongzhipeng.enchron

import android.content.Context
import android.os.Bundle
import com.pico.spatial.ui.platform.containers.StageStyle
import com.pico.spatial.ui.platform.containers.closeStage
import com.pico.spatial.ui.platform.containers.closeWindowContainer
import com.pico.spatial.ui.platform.containers.minimizeWindowContainer
import com.pico.spatial.ui.platform.containers.openStage
import com.pico.spatial.ui.platform.containers.openWindowContainer
import com.pico.spatial.ui.platform.containers.restoreWindowContainer
import com.xiongzhipeng.enchron.designsystem.ArtworkStore
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamCoordinator
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.medialibrary.LibraryController
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.EncryptedCredentialStore
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicLong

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
    PLAY_NEXT("Play Next")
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
    val defaultEnvironment: CinemaEnvironmentId = CinemaEnvironmentId.OCEAN,
    val tidalAppearance: EnvironmentAppearance = EnvironmentAppearance.LIGHT
)

class EnchronContainerCoordinator(
    private val appContext: Context
) {
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _activeContainer = MutableStateFlow("browse_window")
    val activeContainer: StateFlow<String> = _activeContainer.asStateFlow()

    private val transitionMutex = Mutex()
    private val transitionEpoch = AtomicLong(0L)

    private fun runTransition(targetContainer: String, block: suspend (Long) -> Unit) {
        val epoch = transitionEpoch.incrementAndGet()
        _activeContainer.value = targetContainer
        mainScope.launch {
            transitionMutex.withLock {
                block(epoch)
            }
        }
    }

    fun openPlayerWindow() {
        runTransition("player_window") { epoch ->
            if (transitionEpoch.get() != epoch) return@runTransition
            runCatching { appContext.openWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID, Bundle()) }
        }
    }

    private fun restoreBrowseWindow() {
        val restored = runCatching {
            appContext.restoreWindowContainer(EnchronApplication.BROWSE_WINDOW_ID)
        }.getOrDefault(false)
        if (!restored) {
            runCatching {
                appContext.openWindowContainer(
                    EnchronApplication.BROWSE_WINDOW_ID,
                    EnchronApplication.BROWSE_WINDOW_ID,
                    Bundle()
                )
            }
        }
    }

    fun closePlayerWindowToBrowse() {
        runTransition("browse_window") { epoch ->
            runCatching { closeStage() }
            runCatching { appContext.closeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
            delay(150L)
            if (transitionEpoch.get() != epoch) return@runTransition
            restoreBrowseWindow()
        }
    }

    fun openImmersiveStage(presentation: PlaybackPresentation) {
        val style = if (presentation == PlaybackPresentation.PANORAMA) StageStyle.Full else StageStyle.Progressive
        runTransition("immersive_stage") { epoch ->
            if (transitionEpoch.get() != epoch) return@runTransition
            runCatching { appContext.openStage(EnchronApplication.IMMERSIVE_STAGE_ID, style, Bundle()) }
            if (transitionEpoch.get() != epoch) return@runTransition
            delay(200L)
            if (transitionEpoch.get() != epoch) return@runTransition
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
        }
    }

    fun exitImmersiveStageToPlayerWindow() {
        runTransition("player_window") { epoch ->
            runCatching { closeStage() }
            delay(250L)
            if (transitionEpoch.get() != epoch) return@runTransition
            val restored = runCatching {
                appContext.restoreWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID)
            }.getOrDefault(false)
            if (!restored) {
                runCatching {
                    appContext.openWindowContainer(
                        EnchronApplication.PLAYER_WINDOW_ID,
                        EnchronApplication.PLAYER_WINDOW_ID,
                        Bundle()
                    )
                }
            }
            restoreBrowseWindow()
        }
    }

    fun closeImmersiveStageToBrowse() {
        runTransition("browse_window") { epoch ->
            runCatching { closeStage() }
            delay(150L)
            if (transitionEpoch.get() != epoch) return@runTransition
            restoreBrowseWindow()
        }
    }
}

class EnchronAppGraph(
    val appContext: Context
) {
    val storageDir: File = File(appContext.filesDir, "enchron_state").apply { mkdirs() }
    val artworkStore: ArtworkStore = ArtworkStore(File(appContext.cacheDir, "enchron_artwork"))
    val containerIndexDir: File = File(appContext.cacheDir, "enchron_container_index").apply { mkdirs() }
    val preferencesStore: EnchronPreferencesStore = EnchronPreferencesStore(
        kv = JsonFileKeyValueStore(File(storageDir, "preferences.json")),
        isDebugBuild = BuildConfig.DEBUG
    )
    val modalPresentationCoordinator: AppModalPresentationCoordinator = AppModalPresentationCoordinator()
    val connectionSecurityPrompt: ConnectionSecurityPrompt = ConnectionSecurityPrompt(modalPresentationCoordinator)
    val credentialStore: EncryptedCredentialStore = EncryptedCredentialStore(File(storageDir, "credentials.enc"))
    val pinStore: CertificatePinStore = CertificatePinStore(File(storageDir, "certificate_pins.json"))
    val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(
        approvalHandler = { host ->
            connectionSecurityPrompt.requestApproval(ConnectionSecurityQuestion.CleartextCredentials(host))
        }
    )
    val playbackRuntime: PlaybackRuntime = PlaybackRuntime(context = appContext, storageDir = storageDir)
    val storageManager: AppStorageManager = AppStorageManager(
        artworkStore = artworkStore,
        containerIndexDirectory = containerIndexDir,
        viewingStateStore = playbackRuntime.viewingStateStore
    )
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
    val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(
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
    val filesController: FilesBrowsingController = FilesBrowsingController(
        credentialStore = credentialStore,
        trustPolicy = trustPolicy,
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
        }
    )
    val libraryController: LibraryController = LibraryController(
        libraryFile = File(storageDir, "library.json")
    )
    val mediaServerController: MediaServerController = MediaServerController(
        credentialStore = credentialStore,
        trustPolicy = trustPolicy,
        cleartextPolicy = cleartextPolicy,
        serversFile = File(storageDir, "media_servers.json")
    )
    val moonlightCoordinator: MoonlightStreamCoordinator = MoonlightStreamCoordinator(
        playbackRuntime = playbackRuntime,
        context = appContext,
        storageDir = storageDir
    )
    val containerCoordinator: EnchronContainerCoordinator = EnchronContainerCoordinator(appContext)

    private val _selectedTab = MutableStateFlow(EnchronPrimaryTab.FILES)
    val selectedTab: StateFlow<EnchronPrimaryTab> = _selectedTab.asStateFlow()

    private val _preferences = MutableStateFlow(preferencesStore.loadPreferences())
    val preferences: StateFlow<EnchronAppPreferences> = _preferences.asStateFlow()

    init {
        val loaded = _preferences.value
        playbackRuntime.setAutoHideSeconds(loaded.autoHideSeconds)
        playbackRuntime.setPlaybackShortcutsEnabled(loaded.playbackShortcutsEnabled)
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
        _preferences.update { prev ->
            val updated = transform(prev)
            updated.copy(
                holdPlaybackSpeed = HoldPlaybackSpeedPolicy.normalizeFloat(updated.holdPlaybackSpeed)
            )
        }
        val current = _preferences.value
        preferencesStore.savePreferences(current)
        playbackRuntime.setAutoHideSeconds(current.autoHideSeconds)
        playbackRuntime.setPlaybackShortcutsEnabled(current.playbackShortcutsEnabled)
        val visibility = MediaLibraryTabVisibility(
            emby = current.showEmbyTab,
            plex = current.showPlexTab,
            jellyfin = current.showJellyfinTab
        )
        _selectedTab.value = _selectedTab.value.contentDestination(visibility, current.moonlightEnabled)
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
        preferencesStore.clear()
        _preferences.value = EnchronAppPreferences()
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
