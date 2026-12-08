package com.xiongzhipeng.enchron

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.AnnotatedString
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.windows.Sheet
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronSettingGroup
import com.xiongzhipeng.enchron.designsystem.EnchronSettingMenuRow
import com.xiongzhipeng.enchron.designsystem.EnchronSettingRow
import com.xiongzhipeng.enchron.designsystem.EnchronSettingSliderRow
import com.xiongzhipeng.enchron.designsystem.EnchronSettingSwitchRow
import com.xiongzhipeng.enchron.designsystem.EnchronTransitions
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import com.xiongzhipeng.enchron.gamestreaming.MoonlightCodecPreference
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SettingsCategory(
    val title: String,
    val icon: EnchronIcon
) {
    GENERAL("General", EnchronIcons.SettingsFilled),
    PLAYBACK("Playback Behavior", EnchronIcons.PlayCircleFilled),
    MOONLIGHT("Moonlight", EnchronIcons.BrandMoonlight),
    STORAGE("Storage & Privacy", EnchronIcons.StorageDriveFilled),
    DEVELOPER("Developer", EnchronIcons.DeveloperToolsFilled),
    ABOUT("About", EnchronIcons.InfoFilled)
}

private enum class LicenseGroup(val title: String) {
    THIS_APP("This App"),
    LINKED("Linked Into The App"),
    BUILD_TOOLING("Used While Building")
}

private data class OpenSourceLicenseItem(
    val id: String,
    val group: LicenseGroup,
    val name: String,
    val version: String,
    val licenseType: String,
    val notice: String
)

private val bundledLicenses = listOf(
    OpenSourceLicenseItem(
        id = "enchron",
        group = LicenseGroup.THIS_APP,
        name = "Enchron",
        version = "1.0.0",
        licenseType = "Proprietary / Third-Party Notices",
        notice = "Enchron Spatial Media Player for PICO OS 6."
    ),
    OpenSourceLicenseItem(
        id = "ffmpeg",
        group = LicenseGroup.LINKED,
        name = "FFmpeg",
        version = "9.0.1 / LGPL-2.1+",
        licenseType = "LGPL 2.1",
        notice = "FFmpeg multimedia demuxing and decoding libraries licensed under LGPL 2.1."
    ),
    OpenSourceLicenseItem(
        id = "libass",
        group = LicenseGroup.LINKED,
        name = "libass",
        version = "0.17",
        licenseType = "ISC",
        notice = "Portable ASS/SSA subtitle renderer licensed under the ISC License."
    ),
    OpenSourceLicenseItem(
        id = "freetype",
        group = LicenseGroup.LINKED,
        name = "FreeType",
        version = "2.13",
        licenseType = "FTL",
        notice = "Font rasterization engine licensed under the FreeType License."
    ),
    OpenSourceLicenseItem(
        id = "harfbuzz",
        group = LicenseGroup.LINKED,
        name = "HarfBuzz",
        version = "10.x",
        licenseType = "MIT",
        notice = "OpenType text shaping library licensed under the MIT License."
    ),
    OpenSourceLicenseItem(
        id = "fribidi",
        group = LicenseGroup.LINKED,
        name = "GNU FriBidi",
        version = "1.0",
        licenseType = "LGPL 2.1",
        notice = "Unicode Bidirectional Algorithm implementation."
    ),
    OpenSourceLicenseItem(
        id = "libunibreak",
        group = LicenseGroup.LINKED,
        name = "libunibreak",
        version = "6.1",
        licenseType = "zlib",
        notice = "Line and word breaking algorithm implementation."
    ),
    OpenSourceLicenseItem(
        id = "libbluray",
        group = LicenseGroup.LINKED,
        name = "libbluray",
        version = "1.3",
        licenseType = "LGPL 2.1",
        notice = "Blu-ray Disc title and playlist navigation library."
    ),
    OpenSourceLicenseItem(
        id = "libsmb2",
        group = LicenseGroup.LINKED,
        name = "libsmb2",
        version = "6.x",
        licenseType = "LGPL 2.1",
        notice = "SMB2/3 client library for local network shares."
    ),
    OpenSourceLicenseItem(
        id = "moonlight",
        group = LicenseGroup.LINKED,
        name = "moonlight-common-c",
        version = "Upstream",
        licenseType = "GPL 3.0",
        notice = "GameStream and Sunshine client protocol library."
    ),
    OpenSourceLicenseItem(
        id = "openssl",
        group = LicenseGroup.LINKED,
        name = "OpenSSL",
        version = "3.x",
        licenseType = "Apache-2.0",
        notice = "TLS transport security and cryptographic library."
    ),
    OpenSourceLicenseItem(
        id = "opus",
        group = LicenseGroup.LINKED,
        name = "Opus",
        version = "1.5",
        licenseType = "BSD-3-Clause",
        notice = "Low-latency audio codec library."
    ),
    OpenSourceLicenseItem(
        id = "cmake_ndk",
        group = LicenseGroup.BUILD_TOOLING,
        name = "CMake & Android NDK Toolchain",
        version = "3.22+ / NDK 27",
        licenseType = "BSD-3-Clause / Apache-2.0",
        notice = "Build tooling used during native library compilation."
    )
)

@Composable
fun EnchronSettingsScreen(
    graph: EnchronAppGraph,
    modifier: Modifier = Modifier
) {
    val prefs by graph.preferences.collectAsState()
    var selectedCategory by rememberSaveable { mutableStateOf(SettingsCategory.GENERAL) }
    var showLicensesSheet by rememberSaveable { mutableStateOf(false) }

    val visibleCategories = remember(prefs.moonlightEnabled) {
        SettingsCategory.entries.filter { it != SettingsCategory.MOONLIGHT || prefs.moonlightEnabled }
    }

    LaunchedEffect(prefs.moonlightEnabled) {
        if (!prefs.moonlightEnabled && selectedCategory == SettingsCategory.MOONLIGHT) {
            selectedCategory = SettingsCategory.GENERAL
        }
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .semantics { testTag = "SettingsScreen" }
    ) {
        SideNavigation(
            modifier = Modifier
                .fillMaxHeight()
                .width(DesignTokens.SourceSidebar.width),
            header = {
                Box(
                    modifier = Modifier.padding(
                        start = DesignTokens.Spacing.xs,
                        top = DesignTokens.Spacing.xl,
                        bottom = DesignTokens.Spacing.lg
                    )
                ) {
                    Text(
                        text = "Settings",
                        style = PicoTheme.typography.titleLarge,
                        color = EnchronVibrant.primaryText,
                        maxLines = 1
                    )
                }
            }
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xxs)
            ) {
                visibleCategories.forEach { category ->
                    SideNavigationItem(
                        selected = selectedCategory == category,
                        leading = {
                            EnchronIconView(
                                icon = category.icon,
                                contentDescription = null
                            )
                        },
                        modifier = Modifier
                            .enchronGazeHighlight()
                            .clickable { selectedCategory = category }
                            .semantics { testTag = "SettingsCategory_${category.name}" }
                    ) {
                        Text(text = category.title, maxLines = 1)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .enchronContentPane()
        ) {
            TitleBar(
                title = {
                    Text(
                        text = selectedCategory.title,
                        style = PicoTheme.typography.titleLarge,
                        color = EnchronVibrant.primaryText
                    )
                },
                titleAlignment = TitleAlignment.Center
            )

            Crossfade(
                targetState = selectedCategory,
                animationSpec = EnchronTransitions.controlsFloatSpec,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                label = "SettingsCategoryCrossfade"
            ) { category ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .enchronVerticalScroll(rememberScrollState())
                        .padding(
                            horizontal = DesignTokens.Layout.settingsContentPaddingH,
                            vertical = DesignTokens.Spacing.md
                        ),
                    verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xl)
                ) {
                    when (category) {
                        SettingsCategory.GENERAL -> GeneralSettingsPane(graph = graph)
                        SettingsCategory.PLAYBACK -> PlaybackSettingsPane(graph = graph)
                        SettingsCategory.MOONLIGHT -> MoonlightSettingsPane(graph = graph)
                        SettingsCategory.STORAGE -> StorageSettingsPane(graph = graph)
                        SettingsCategory.DEVELOPER -> DeveloperSettingsPane(graph = graph)
                        SettingsCategory.ABOUT -> AboutSettingsPane(
                            onOpenLicenses = { showLicensesSheet = true }
                        )
                    }
                }
            }
        }
    }

    if (showLicensesSheet) {
        OpenSourceLicensesSheet(onDismiss = { showLicensesSheet = false })
    }
}

@Composable
private fun GeneralSettingsPane(graph: EnchronAppGraph) {
    val prefs by graph.preferences.collectAsState()
    EnchronSettingGroup(
        title = "Media Library Tabs",
        footer = "Select which remote media libraries appear in the top spatial TabBar. Changes take effect immediately."
    ) {
        TabVisibilityRow(
            icon = EnchronIcons.BrandEmby,
            title = "Emby",
            enabled = prefs.showEmbyTab,
            onToggle = { graph.updatePreferences { it.copy(showEmbyTab = !it.showEmbyTab) } }
        )
        TabVisibilityRow(
            icon = EnchronIcons.BrandPlex,
            title = "Plex",
            enabled = prefs.showPlexTab,
            onToggle = { graph.updatePreferences { it.copy(showPlexTab = !it.showPlexTab) } }
        )
        TabVisibilityRow(
            icon = EnchronIcons.BrandJellyfin,
            title = "Jellyfin",
            enabled = prefs.showJellyfinTab,
            onToggle = { graph.updatePreferences { it.copy(showJellyfinTab = !it.showJellyfinTab) } }
        )
    }

    EnchronSettingGroup(
        title = "Game Streaming",
        footer = "Requires a Sunshine or GameStream-compatible host on your local network."
    ) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.BrandMoonlight,
            title = "Moonlight",
            subtitle = "Show Moonlight tab in the top spatial TabBar",
            checked = prefs.moonlightEnabled,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(moonlightEnabled = enabled) }
            }
        )
    }
}

@Composable
private fun TabVisibilityRow(
    icon: EnchronIcon,
    title: String,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    EnchronSettingRow(
        icon = icon,
        title = title,
        onClick = onToggle
    ) {
        if (enabled) {
            EnchronIconView(
                icon = EnchronIcons.Check,
                contentDescription = "Enabled",
                tint = EnchronVibrant.headlineText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.standardArtwork)
            )
        }
    }
}

@Composable
private fun PlaybackSettingsPane(graph: EnchronAppGraph) {
    val prefs by graph.preferences.collectAsState()
    val allSpeedPresets = listOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 3.0f, 5.0f)
    val holdSpeedPresets = allSpeedPresets.filter { it != 1.0f }

    EnchronSettingGroup(title = "Playback Behavior") {
        EnchronSettingMenuRow(
            icon = EnchronIcons.PlayCircleOutline,
            title = "Resume Playback",
            currentLabel = prefs.resumePolicy.label,
            options = ResumePlaybackPolicy.entries.map { it to it.label },
            selectedOption = prefs.resumePolicy,
            onSelect = { policy -> graph.updatePreferences { it.copy(resumePolicy = policy) } }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.TrackNext,
            title = "When Playback Ends",
            currentLabel = prefs.endBehavior.label,
            options = PlaybackEndBehavior.entries.map { it to it.label },
            selectedOption = prefs.endBehavior,
            onSelect = { behavior -> graph.updatePreferences { it.copy(endBehavior = behavior) } }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Speed,
            title = "Default Speed",
            currentLabel = formatSpeedLabel(prefs.defaultSpeed),
            options = allSpeedPresets.map { it to formatSpeedLabel(it) },
            selectedOption = prefs.defaultSpeed,
            onSelect = { speed ->
                graph.updatePreferences { it.copy(defaultSpeed = speed) }
                graph.playbackRuntime.setPlaybackRate(speed)
            }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Timer,
            title = "Auto-Hide Controls",
            currentLabel = if (prefs.autoHideSeconds == 0) "Never" else "${prefs.autoHideSeconds} Seconds",
            options = listOf(5 to "5 Seconds", 8 to "8 Seconds", 15 to "15 Seconds", 0 to "Never"),
            selectedOption = prefs.autoHideSeconds,
            onSelect = { sec -> graph.updatePreferences { it.copy(autoHideSeconds = sec) } }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.AppearanceMode,
            title = "Lower Ambient Brightness",
            subtitle = "Dim passthrough surroundings while watching video without altering video luminance.",
            checked = prefs.lowerAmbientBrightness,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(lowerAmbientBrightness = enabled) }
            }
        )
    }

    EnchronSettingGroup(title = "Playback Shortcuts") {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.HandPinch,
            title = "Enable Playback Shortcuts",
            checked = prefs.playbackShortcutsEnabled,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(playbackShortcutsEnabled = enabled) }
            }
        )
        if (prefs.playbackShortcutsEnabled) {
            EnchronSettingMenuRow(
                icon = EnchronIcons.Speed,
                title = "Hold playback speed",
                currentLabel = formatSpeedLabel(prefs.holdPlaybackSpeed),
                options = holdSpeedPresets.map { it to formatSpeedLabel(it) },
                selectedOption = prefs.holdPlaybackSpeed,
                onSelect = { speed -> graph.updatePreferences { it.copy(holdPlaybackSpeed = speed) } }
            )
            ShortcutLegendRow(gesture = "Long press video", action = "Temporary speed boost")
            ShortcutLegendRow(gesture = "Double-tap left side", action = "Rewind 10s")
            ShortcutLegendRow(gesture = "Double-tap right side", action = "Forward 10s")
            ShortcutLegendRow(gesture = "Double-tap center", action = "Play / Pause")
        }
    }
}

@Composable
private fun ShortcutLegendRow(gesture: String, action: String) {
    EnchronSettingRow(title = gesture) {
        Text(
            text = action,
            style = PicoTheme.typography.bodyMedium,
            color = EnchronVibrant.secondaryText
        )
    }
}

@Composable
private fun MoonlightSettingsPane(graph: EnchronAppGraph) {
    val state by graph.moonlightCoordinator.state.collectAsState()
    val settings = state.settings
    val resolutionOptions = listOf(
        (1920 to 1080) to "1080p (1920 × 1080)",
        (2560 to 1440) to "1440p (2560 × 1440)",
        (3840 to 2160) to "4K (3840 × 2160)"
    )
    val currentRes = settings.width to settings.height
    val currentResLabel = resolutionOptions.firstOrNull { it.first == currentRes }?.second
        ?: "${settings.width} × ${settings.height}"

    EnchronSettingGroup(title = "Video Stream") {
        EnchronSettingMenuRow(
            icon = EnchronIcons.Resolution,
            title = "Resolution",
            currentLabel = currentResLabel,
            options = resolutionOptions,
            selectedOption = currentRes,
            onSelect = { (w, h) ->
                graph.moonlightCoordinator.updateSettings(settings.copy(width = w, height = h))
            }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Speed,
            title = "Frame Rate",
            currentLabel = "${settings.fps} fps",
            options = listOf(60 to "60 fps", 90 to "90 fps", 120 to "120 fps"),
            selectedOption = settings.fps,
            onSelect = { fps ->
                graph.moonlightCoordinator.updateSettings(settings.copy(fps = fps))
            }
        )
        EnchronSettingSliderRow(
            icon = EnchronIcons.Sliders,
            title = "Video Bitrate",
            valueLabel = "${settings.bitrateKbps / 1000} Mbps",
            value = (settings.bitrateKbps / 1000f).coerceIn(5f, 150f),
            valueRange = 5f..150f,
            stepSize = 5f,
            labelFormatter = { "${it.toInt()} Mbps" },
            onValueChange = { mbps ->
                graph.moonlightCoordinator.updateSettings(settings.copy(bitrateKbps = mbps.toInt() * 1000))
            }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.VideoFile,
            title = "Video Codec",
            currentLabel = settings.codecPreference.name,
            options = MoonlightCodecPreference.entries.map { it to it.name },
            selectedOption = settings.codecPreference,
            onSelect = { codec ->
                graph.moonlightCoordinator.updateSettings(settings.copy(codecPreference = codec))
            }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.LightMode,
            title = "HDR",
            subtitle = "Request 10-bit Rec.2020 HDR when supported by the host.",
            checked = settings.enableHdr,
            onCheckedChange = { hdr ->
                graph.moonlightCoordinator.updateSettings(settings.copy(enableHdr = hdr))
            }
        )
    }

    EnchronSettingGroup(title = "Audio & Host") {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.SurroundAudio,
            title = "5.1 Surround Audio",
            subtitle = "Request multi-channel surround encoding from Sunshine.",
            checked = settings.enableSurroundAudio,
            onCheckedChange = { surround ->
                graph.moonlightCoordinator.updateSettings(settings.copy(enableSurroundAudio = surround))
            }
        )
    }
}

@Composable
private fun StorageSettingsPane(graph: EnchronAppGraph) {
    val scope = rememberCoroutineScope()
    var artworkCleared by remember { mutableStateOf(false) }
    var indexCleared by remember { mutableStateOf(false) }
    var progressCleared by remember { mutableStateOf(false) }
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }

    var storageReport by remember { mutableStateOf(graph.storageManager.report()) }
    val artworkKb = storageReport.artworkCacheBytes / 1024L
    val indexKb = storageReport.containerIndexBytes / 1024L
    val historyCount = storageReport.viewingProgressCount

    EnchronSettingGroup(title = "Local Storage & Cache") {
        EnchronSettingRow(
            icon = EnchronIcons.PhotoStack,
            title = "Artwork Cache",
            subtitle = "$artworkKb KB on disk"
        ) {
            Button(
                onClick = {
                    storageReport = graph.storageManager.clearArtworkCache()
                    artworkCleared = true
                    scope.launch {
                        delay(1_200L)
                        artworkCleared = false
                    }
                },
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = if (artworkCleared) "✓ Cleared" else "Clear")
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.StorageDriveFilled,
            title = "Container Index Cache",
            subtitle = "$indexKb KB on disk"
        ) {
            Button(
                onClick = {
                    storageReport = graph.storageManager.clearContainerIndexCache()
                    indexCleared = true
                    scope.launch {
                        delay(1_200L)
                        indexCleared = false
                    }
                },
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = if (indexCleared) "✓ Cleared" else "Clear")
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.History,
            title = "Playback Progress",
            subtitle = "$historyCount saved entries"
        ) {
            Button(
                onClick = {
                    storageReport = graph.storageManager.clearViewingProgress()
                    progressCleared = true
                    scope.launch {
                        delay(1_200L)
                        progressCleared = false
                    }
                },
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.destructive()
            ) {
                Text(text = if (progressCleared) "✓ Cleared" else "Clear All")
            }
        }
    }

    EnchronSettingGroup(title = "Privacy") {
        EnchronSettingRow(
            icon = EnchronIcons.PrivacyHand,
            title = "Privacy Notice",
            onClick = { privacyExpanded = !privacyExpanded }
        ) {
            Text(
                text = if (privacyExpanded) "Hide" else "Show",
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.secondaryText
            )
        }
        if (privacyExpanded) {
            EnchronSettingRow(
                title = "Local Media & Credentials",
                subtitle = "Server addresses, access tokens, and viewing history remain stored locally on this headset."
            )
            EnchronSettingRow(
                title = "Network Connections",
                subtitle = "Connections are made only to media servers, network shares, and streaming hosts you explicitly add."
            )
            EnchronSettingRow(
                title = "No Analytics",
                subtitle = "Enchron does not collect telemetry, crash analytics, or viewing profiles."
            )
        }
    }
}

@Composable
private fun DeveloperSettingsPane(graph: EnchronAppGraph) {
    val prefs by graph.preferences.collectAsState()
    val nativeSummary = remember {
        runCatching {
            val v = NativeMediaRuntime.probeVersions()
            listOf(
                "FFmpeg" to v.ffmpeg,
                "libass / FreeType / HarfBuzz" to "${v.libass} / ${v.freetype} / ${v.harfbuzz}",
                "libbluray / libsmb2" to "${v.libbluray} / ready=${v.libsmb2Ready}",
                "OpenSSL / Opus" to "${v.openssl} / ${v.opus}",
                "Moonlight C Core" to "ready=${v.moonlightCoreReady}"
            )
        }.getOrElse { err ->
            listOf("Native media load error" to (err.message ?: err.javaClass.simpleName))
        }
    }

    EnchronSettingGroup(title = "Diagnostics Overlay") {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.Speed,
            title = "Performance Overlay",
            subtitle = "Show real-time codec, frame timing, and dropped frame readout above the player.",
            checked = prefs.developerOverlayEnabled,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(developerOverlayEnabled = enabled) }
            }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.ListView,
            title = "Detailed Metrics",
            subtitle = "Include packet queue depth and audio clock drift.",
            checked = prefs.developerDetailedMetrics,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(developerDetailedMetrics = enabled) }
            }
        )
    }

    EnchronSettingGroup(
        title = "Native Media Runtime",
        modifier = Modifier.semantics { testTag = "NativeRuntimeCard" }
    ) {
        nativeSummary.forEach { (label, value) ->
            EnchronSettingRow(title = label) {
                Text(
                    text = value,
                    style = PicoTheme.typography.bodySmall,
                    color = EnchronVibrant.secondaryText
                )
            }
        }
    }
}

@Composable
private fun AboutSettingsPane(onOpenLicenses: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var versionCopied by remember { mutableStateOf(false) }
    var emailCopied by remember { mutableStateOf(false) }
    var discordCopied by remember { mutableStateOf(false) }
    var supportExpanded by rememberSaveable { mutableStateOf(false) }

    val versionString = "1.0.0 (PICO OS 6)"
    val supportEmail = "xzp1873663116@icloud.com"
    val discordInvite = "https://discord.gg/UUwFtZSYW"

    EnchronSettingGroup(title = "This App") {
        EnchronSettingRow(
            icon = EnchronIcons.InfoOutline,
            title = "Version & Build",
            subtitle = versionString
        ) {
            Button(
                onClick = {
                    clipboard.setText(AnnotatedString(versionString))
                    versionCopied = true
                    scope.launch {
                        delay(1_200L)
                        versionCopied = false
                    }
                },
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = if (versionCopied) "✓ Copied" else "Copy")
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.Document,
            title = "Open-source Licenses",
            onClick = onOpenLicenses
        ) {
            Button(
                onClick = onOpenLicenses,
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = "View")
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.Help,
            title = "Support & Feedback",
            onClick = { supportExpanded = !supportExpanded }
        ) {
            Text(
                text = if (supportExpanded) "Hide" else "Show",
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.secondaryText
            )
        }
        if (supportExpanded) {
            EnchronSettingRow(
                title = "Email",
                subtitle = supportEmail
            ) {
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(supportEmail))
                        emailCopied = true
                        scope.launch {
                            delay(1_200L)
                            emailCopied = false
                        }
                    },
                    size = ButtonDefaults.Small,
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = if (emailCopied) "✓ Copied" else "Copy")
                }
            }
            EnchronSettingRow(
                title = "Discord",
                subtitle = discordInvite
            ) {
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(discordInvite))
                        discordCopied = true
                        scope.launch {
                            delay(1_200L)
                            discordCopied = false
                        }
                    },
                    size = ButtonDefaults.Small,
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = if (discordCopied) "✓ Copied" else "Copy")
                }
            }
        }
    }
}

@Composable
private fun OpenSourceLicensesSheet(onDismiss: () -> Unit) {
    var selectedLicense by remember { mutableStateOf<OpenSourceLicenseItem?>(null) }
    Sheet(
        onDismissRequest = onDismiss,
        leadingAction = if (selectedLicense != null) {
            {
                EnchronCircleIconButton(
                    icon = EnchronIcons.Back,
                    contentDescription = "Back",
                    onClick = { selectedLicense = null }
                )
            }
        } else null,
        title = {
            Text(
                text = selectedLicense?.name ?: "Open-source Licenses",
                style = PicoTheme.typography.titleLarge,
                color = EnchronVibrant.headlineText
            )
        },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Button(
                    onClick = onDismiss,
                    colors = EnchronButtonStyles.neutral()
                ) {
                    Text(text = "Done")
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .width(DesignTokens.Window.sheetWideWidth)
                .height(DesignTokens.Layout.licenseSheetHeight)
                .enchronVerticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            val detail = selectedLicense
            if (detail != null) {
                Text(
                    text = "${detail.version} · ${detail.licenseType}",
                    style = PicoTheme.typography.titleSmall,
                    color = EnchronVibrant.secondaryText
                )
                Spacer(modifier = Modifier.height(DesignTokens.Spacing.xs))
                Text(
                    text = detail.notice,
                    style = PicoTheme.typography.bodyLarge,
                    color = EnchronVibrant.headlineText
                )
            } else {
                LicenseGroup.entries.forEach { group ->
                    val items = bundledLicenses.filter { it.group == group }
                    if (items.isNotEmpty()) {
                        Text(
                            text = group.title,
                            style = PicoTheme.typography.labelLarge,
                            color = EnchronVibrant.secondaryText,
                            modifier = Modifier.padding(top = DesignTokens.Spacing.xs)
                        )
                        items.forEach { lic ->
                            ListItem(
                                headlineContent = { Text(text = lic.name) },
                                supportingContent = { Text(text = "${lic.version} · ${lic.licenseType}") },
                                trailingContent = {
                                    EnchronIconView(
                                        icon = EnchronIcons.ChevronRight,
                                        contentDescription = null,
                                        modifier = Modifier.size(DesignTokens.ButtonIcon.compactArtwork)
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .enchronGazeHighlight()
                                    .clickable { selectedLicense = lic }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatSpeedLabel(speed: Float): String {
    return if (speed == speed.toInt().toFloat()) "${speed.toInt()}×" else "${speed}×"
}
