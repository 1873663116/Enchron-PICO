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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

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

    @Volatile
    private var transitionJob: Job? = null

    private fun runTransition(targetContainer: String, block: suspend () -> Unit) {
        _activeContainer.value = targetContainer
        transitionJob?.cancel()
        transitionJob = mainScope.launch { block() }
    }

    fun openPlayerWindow() {
        runTransition("player_window") {
            runCatching { appContext.openWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID, Bundle()) }
        }
    }

    fun closePlayerWindowToBrowse() {
        runTransition("browse_window") {
            runCatching { appContext.restoreWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
            delay(100L)
            runCatching { closeStage() }
            runCatching { appContext.closeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
        }
    }

    fun openImmersiveStage(presentation: PlaybackPresentation) {
        val style = if (presentation == PlaybackPresentation.PANORAMA) StageStyle.Full else StageStyle.Progressive
        runTransition("immersive_stage") {
            runCatching { appContext.openStage(EnchronApplication.IMMERSIVE_STAGE_ID, style, Bundle()) }
            delay(200L)
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
        }
    }

    fun exitImmersiveStageToPlayerWindow() {
        runTransition("player_window") {
            runCatching { appContext.restoreWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
            runCatching { appContext.restoreWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
            delay(100L)
            runCatching { closeStage() }
        }
    }
}

class EnchronAppGraph(
    val appContext: Context
) {
    val storageDir: File = File(appContext.filesDir, "enchron_state").apply { mkdirs() }
    val artworkStore: ArtworkStore = ArtworkStore(File(appContext.cacheDir, "enchron_artwork"))
    val credentialStore: EncryptedCredentialStore = EncryptedCredentialStore(File(storageDir, "credentials.enc"))
    val pinStore: CertificatePinStore = CertificatePinStore(File(storageDir, "certificate_pins.json"))
    val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy()
    val playbackRuntime: PlaybackRuntime = PlaybackRuntime(context = appContext, storageDir = storageDir)
    val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(
        pinStore = pinStore,
        onCertificateChanged = { host, prev, obs ->
            playbackRuntime.reportServerCertificateChanged(host, prev, obs)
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

    private val _preferences = MutableStateFlow(EnchronAppPreferences())
    val preferences: StateFlow<EnchronAppPreferences> = _preferences.asStateFlow()

    fun selectTab(tab: EnchronPrimaryTab) {
        _selectedTab.value = tab
    }

    fun updatePreferences(transform: (EnchronAppPreferences) -> EnchronAppPreferences) {
        _preferences.update(transform)
        val current = _preferences.value
        playbackRuntime.setAutoHideSeconds(current.autoHideSeconds)
        playbackRuntime.setPlaybackShortcutsEnabled(current.playbackShortcutsEnabled)
        val activeTab = _selectedTab.value
        val tabHidden = when (activeTab) {
            EnchronPrimaryTab.EMBY -> !current.showEmbyTab
            EnchronPrimaryTab.PLEX -> !current.showPlexTab
            EnchronPrimaryTab.JELLYFIN -> !current.showJellyfinTab
            EnchronPrimaryTab.MOONLIGHT -> !current.moonlightEnabled
            else -> false
        }
        if (tabHidden) {
            _selectedTab.value = EnchronPrimaryTab.FILES
        }
    }

    fun coldRestartPlayback() {
        playbackRuntime.stopPlayback()
        containerCoordinator.closePlayerWindowToBrowse()
    }

    fun resetPlaybackCache() {
        playbackRuntime.resetCleanState()
        containerCoordinator.closePlayerWindowToBrowse()
    }

    fun resetCleanState(keepSources: Boolean = false) {
        playbackRuntime.resetCleanState()
        if (!keepSources) {
            filesController.resetCleanState()
            libraryController.resetCleanState()
            mediaServerController.resetCleanState()
            moonlightCoordinator.resetCleanState()
            pinStore.clear()
            credentialStore.clearAll()
        }
        artworkStore.clear()
        _preferences.value = EnchronAppPreferences()
        _selectedTab.value = EnchronPrimaryTab.FILES
        containerCoordinator.closePlayerWindowToBrowse()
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
