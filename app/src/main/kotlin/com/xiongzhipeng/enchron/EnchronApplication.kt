package com.xiongzhipeng.enchron

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.launch
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.EnchronPillButton
import com.xiongzhipeng.enchron.designsystem.EnchronTheme
import com.xiongzhipeng.enchron.designsystem.FlowGridLayout
import com.xiongzhipeng.enchron.designsystem.GridCard
import com.xiongzhipeng.enchron.designsystem.enchronCardSurface
import com.xiongzhipeng.enchron.designsystem.enchronWindowGlass
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.GameStreamingScreen
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowserScreen
import com.xiongzhipeng.enchron.medialibrary.MediaFileEntry
import com.xiongzhipeng.enchron.mediaserver.MediaServerScreen
import com.xiongzhipeng.enchron.mediasource.TrackPreferenceScope
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import com.xiongzhipeng.enchron.playback.ImmersiveCinemaStage
import com.xiongzhipeng.enchron.playback.MediaOriginKind
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import com.xiongzhipeng.enchron.playback.PlayerWindowScreen

class EnchronApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val graph = EnchronAppGraph.get(this)
        launch {
            DefaultWindowContainer {
                EnchronTheme {
                    EnchronBrowseShell(graph = graph)
                }
            }
            WindowContainer(id = PLAYER_WINDOW_ID) {
                EnchronTheme {
                    PlayerWindowScreen(
                        runtime = graph.playbackRuntime,
                        onEnterImmersiveStage = {
                            val target = graph.playbackRuntime.uiState.value.presentation
                            graph.containerCoordinator.openImmersiveStage(target)
                        },
                        onClosePlayerWindow = {
                            graph.containerCoordinator.closePlayerWindowToBrowse()
                        }
                    )
                }
            }
            Stage(
                id = IMMERSIVE_STAGE_ID,
                immersion = Immersion(100, 0, 100)
            ) {
                EnchronTheme {
                    ImmersiveCinemaStage(
                        runtime = graph.playbackRuntime,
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

@Composable
private fun EnchronBrowseShell(graph: EnchronAppGraph) {
    val selectedTab by graph.selectedTab.collectAsState()
    val playbackState by graph.playbackRuntime.uiState.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .enchronWindowGlass()
            .padding(DesignTokens.Spacing.lg)
            .semantics { testTag = "BrowseWindowRoot" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Enchron",
                color = DesignTokens.Theme.accent,
                style = PicoTheme.typography.titleLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)) {
                EnchronPrimaryTab.entries.forEach { tab ->
                    EnchronPillButton(
                        label = tabLabel(tab),
                        selected = selectedTab == tab,
                        tag = "Tab_${tab.name}",
                        onClick = { graph.selectTab(tab) }
                    )
                }
            }
            if (playbackState.isActive) {
                EnchronPillButton(
                    label = "Now Playing",
                    selected = true,
                    tag = "NowPlayingButton",
                    onClick = { graph.containerCoordinator.openPlayerWindow() }
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedTab) {
                EnchronPrimaryTab.FILES -> FilesBrowserScreen(
                    controller = graph.filesController,
                    onPlayEntry = { entry -> launchFileEntry(graph, entry) }
                )
                EnchronPrimaryTab.MEDIA_SERVERS -> MediaServerScreen(
                    controller = graph.mediaServerController,
                    onPlayItem = { queueItem ->
                        if (graph.playbackRuntime.enqueueAndPlay(listOf(queueItem))) {
                            graph.containerCoordinator.openPlayerWindow()
                        }
                    }
                )
                EnchronPrimaryTab.ENVIRONMENTS -> EnvironmentsGalleryScreen(graph = graph)
                EnchronPrimaryTab.MOONLIGHT -> GameStreamingScreen(
                    coordinator = graph.moonlightCoordinator,
                    onLaunchStreamWindow = { graph.containerCoordinator.openPlayerWindow() }
                )
                EnchronPrimaryTab.SETTINGS -> EnchronSettingsScreen(graph = graph)
            }
        }
    }
}

private fun launchFileEntry(graph: EnchronAppGraph, entry: MediaFileEntry) {
    val origin = when {
        entry.isBluRayDisc && entry.sourceKind == FileSourceKind.LOCAL_FOLDER -> MediaOriginKind.LOCAL_BLURAY
        entry.sourceKind == FileSourceKind.SMB -> MediaOriginKind.SMB
        entry.sourceKind == FileSourceKind.WEBDAV -> MediaOriginKind.WEBDAV
        else -> MediaOriginKind.LOCAL_FILE
    }
    val item = PlaybackQueueItem(
        id = entry.id,
        title = entry.name,
        originKind = origin,
        localPath = if (entry.sourceKind == FileSourceKind.LOCAL_FOLDER) entry.path else null,
        seriesScopeKey = TrackPreferenceScope.scopeKeyForTitle(entry.sourceId, entry.name),
        byteSourceFactory = if (entry.sourceKind != FileSourceKind.LOCAL_FOLDER) {
            {
                graph.filesController.openByteSourceFor(entry)
                    ?: error("Unable to open byte source for ${entry.path}")
            }
        } else null
    )
    if (graph.playbackRuntime.enqueueAndPlay(listOf(item))) {
        graph.containerCoordinator.openPlayerWindow()
    }
}

@Composable
private fun EnvironmentsGalleryScreen(graph: EnchronAppGraph) {
    val playbackState by graph.playbackRuntime.uiState.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.lg)
            .verticalScroll(rememberScrollState())
            .semantics { testTag = "EnvironmentsGalleryScreen" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)
    ) {
        Text(
            text = "Cinema Environments",
            color = DesignTokens.Theme.accent,
            style = PicoTheme.typography.titleLarge
        )
        FlowGridLayout(modifier = Modifier.fillMaxWidth()) {
            GridCard(
                title = "Quiet Room",
                subtitle = "Diffused zero-copy floor & ceiling screen glow",
                badge = "PROGRESSIVE",
                selected = playbackState.environment == CinemaEnvironmentId.QUIET_ROOM,
                tag = "EnvCard_QUIET_ROOM",
                onClick = {
                    graph.playbackRuntime.setEnvironment(CinemaEnvironmentId.QUIET_ROOM)
                    val target = graph.playbackRuntime.enterImmersive(CinemaEnvironmentId.QUIET_ROOM)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
            GridCard(
                title = "Tidal (Dark)",
                subtitle = "Architectural hall with mirror floor reflection",
                badge = "DARK",
                selected = playbackState.environment == CinemaEnvironmentId.TIDAL && playbackState.appearance == EnvironmentAppearance.DARK,
                tag = "EnvCard_TIDAL_DARK",
                onClick = {
                    graph.playbackRuntime.setEnvironment(CinemaEnvironmentId.TIDAL)
                    graph.playbackRuntime.setAppearance(EnvironmentAppearance.DARK)
                    val target = graph.playbackRuntime.enterImmersive(CinemaEnvironmentId.TIDAL)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
            GridCard(
                title = "Tidal (Light)",
                subtitle = "Daylight architectural shell with zero-copy reflection",
                badge = "LIGHT",
                selected = playbackState.environment == CinemaEnvironmentId.TIDAL && playbackState.appearance == EnvironmentAppearance.LIGHT,
                tag = "EnvCard_TIDAL_LIGHT",
                onClick = {
                    graph.playbackRuntime.setEnvironment(CinemaEnvironmentId.TIDAL)
                    graph.playbackRuntime.setAppearance(EnvironmentAppearance.LIGHT)
                    val target = graph.playbackRuntime.enterImmersive(CinemaEnvironmentId.TIDAL)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
            GridCard(
                title = "Dark Theater",
                subtitle = "Pure dark floating cinema screen",
                badge = "THEATER",
                selected = playbackState.environment == CinemaEnvironmentId.DARK_THEATER,
                tag = "EnvCard_DARK_THEATER",
                onClick = {
                    graph.playbackRuntime.setEnvironment(CinemaEnvironmentId.DARK_THEATER)
                    val target = graph.playbackRuntime.enterImmersive(CinemaEnvironmentId.DARK_THEATER)
                    graph.containerCoordinator.openImmersiveStage(target)
                }
            )
        }
    }
}

@Composable
private fun EnchronSettingsScreen(graph: EnchronAppGraph) {
    val nativeSummary = remember {
        runCatching {
            val v = NativeMediaRuntime.probeVersions()
            listOf(
                "FFmpeg: ${v.ffmpeg}",
                "libass: ${v.libass} / FreeType ${v.freetype} / HarfBuzz ${v.harfbuzz}",
                "libbluray: ${v.libbluray} / libsmb2: ${v.libsmb2Ready}",
                "OpenSSL: ${v.openssl} / Opus: ${v.opus}",
                "Moonlight C Core: ${v.moonlightCoreReady}"
            )
        }.getOrElse { err ->
            listOf("Native media load error: ${err.message ?: err.javaClass.simpleName}")
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(DesignTokens.Spacing.lg)
            .verticalScroll(rememberScrollState())
            .semantics { testTag = "SettingsScreen" },
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.md)
    ) {
        Text(
            text = "Settings & Runtime",
            color = DesignTokens.Theme.accent,
            style = PicoTheme.typography.titleLarge
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .enchronCardSurface()
                .padding(DesignTokens.Spacing.xl)
                .semantics { testTag = "NativeRuntimeCard" },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
        ) {
            nativeSummary.forEach { line ->
                Text(
                    text = line,
                    color = DesignTokens.Surface.accessoryText,
                    style = PicoTheme.typography.bodyMedium
                )
            }
            Text(
                text = "Trusted TLS pins: ${graph.pinStore.allPins().size} | Artwork cache: ${graph.artworkStore.totalDiskBytes() / 1024} KB",
                color = DesignTokens.Surface.supportingText,
                style = PicoTheme.typography.bodySmall
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)) {
            EnchronPillButton(
                label = "Clear Artwork Cache",
                onClick = { graph.artworkStore.clear() }
            )
            EnchronPillButton(
                label = "Clear TLS Pins",
                destructive = true,
                onClick = { graph.pinStore.clear() }
            )
        }
    }
}

private fun tabLabel(tab: EnchronPrimaryTab): String {
    return when (tab) {
        EnchronPrimaryTab.FILES -> "Files"
        EnchronPrimaryTab.MEDIA_SERVERS -> "Servers"
        EnchronPrimaryTab.ENVIRONMENTS -> "Environments"
        EnchronPrimaryTab.MOONLIGHT -> "Moonlight"
        EnchronPrimaryTab.SETTINGS -> "Settings"
    }
}
