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
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamCoordinator
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.EncryptedCredentialStore
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

enum class EnchronPrimaryTab {
    FILES,
    MEDIA_SERVERS,
    ENVIRONMENTS,
    MOONLIGHT,
    SETTINGS
}

class EnchronContainerCoordinator(
    private val appContext: Context
) {
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _activeContainer = MutableStateFlow("browse_window")
    val activeContainer: StateFlow<String> = _activeContainer.asStateFlow()

    fun openPlayerWindow() {
        _activeContainer.value = "player_window"
        mainScope.launch {
            runCatching { appContext.openWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID, Bundle()) }
            delay(200L)
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
        }
    }

    fun closePlayerWindowToBrowse() {
        _activeContainer.value = "browse_window"
        mainScope.launch {
            runCatching { appContext.restoreWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
            delay(100L)
            runCatching { closeStage() }
            runCatching { appContext.closeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
        }
    }

    fun openImmersiveStage(presentation: PlaybackPresentation) {
        _activeContainer.value = "immersive_stage"
        val style = if (presentation == PlaybackPresentation.PANORAMA) StageStyle.Full else StageStyle.Progressive
        mainScope.launch {
            runCatching { appContext.openStage(EnchronApplication.IMMERSIVE_STAGE_ID, style, Bundle()) }
            delay(200L)
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.PLAYER_WINDOW_ID, EnchronApplication.PLAYER_WINDOW_ID) }
            runCatching { appContext.minimizeWindowContainer(EnchronApplication.BROWSE_WINDOW_ID) }
        }
    }

    fun exitImmersiveStageToPlayerWindow() {
        _activeContainer.value = "player_window"
        mainScope.launch {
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
        sourcesFile = File(storageDir, "file_sources.json")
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

    fun selectTab(tab: EnchronPrimaryTab) {
        _selectedTab.value = tab
    }

    fun resetCleanState() {
        playbackRuntime.resetCleanState()
        filesController.resetCleanState()
        mediaServerController.resetCleanState()
        moonlightCoordinator.resetCleanState()
        pinStore.clear()
        credentialStore.clearAll()
        artworkStore.clear()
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
