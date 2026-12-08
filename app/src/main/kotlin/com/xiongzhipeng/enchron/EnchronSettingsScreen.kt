package com.xiongzhipeng.enchron

import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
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
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import com.xiongzhipeng.enchron.gamestreaming.MoonlightCodecPreference
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SettingsCategory(
    @StringRes val titleRes: Int,
    val icon: EnchronIcon
) {
    GENERAL(R.string.str_general_c910d4, EnchronIcons.SettingsFilled),
    PLAYBACK(R.string.str_playback_behavior_908dcc, EnchronIcons.PlayCircleFilled),
    MOONLIGHT(R.string.str_moonlight_791916, EnchronIcons.BrandMoonlight),
    STORAGE(R.string.str_storage_privacy_547547, EnchronIcons.StorageDriveFilled),
    DEVELOPER(R.string.str_developer_3fb7b3, EnchronIcons.DeveloperToolsFilled),
    ABOUT(R.string.str_about_4efca0, EnchronIcons.InfoFilled)
}

private enum class LicenseGroup(@StringRes val titleRes: Int) {
    THIS_APP(R.string.str_this_app_054d12),
    LINKED(R.string.str_linked_into_the_app_7744e3),
    BUILD_TOOLING(R.string.str_used_while_building_bc8d11)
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
                        text = stringResource(R.string.str_settings_74a883),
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
                        Text(text = stringResource(category.titleRes), maxLines = 1)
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
                        text = stringResource(selectedCategory.titleRes),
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
        title = stringResource(R.string.str_media_library_tabs_231422),
        footer = stringResource(R.string.str_select_the_remote_media_libraries_to_show_in_fc42f0)
    ) {
        TabVisibilityRow(
            icon = EnchronIcons.BrandEmby,
            title = stringResource(R.string.str_emby_745833),
            enabled = prefs.showEmbyTab,
            onToggle = { graph.updatePreferences { it.copy(showEmbyTab = !it.showEmbyTab) } }
        )
        TabVisibilityRow(
            icon = EnchronIcons.BrandPlex,
            title = stringResource(R.string.str_plex_f9624f),
            enabled = prefs.showPlexTab,
            onToggle = { graph.updatePreferences { it.copy(showPlexTab = !it.showPlexTab) } }
        )
        TabVisibilityRow(
            icon = EnchronIcons.BrandJellyfin,
            title = stringResource(R.string.str_jellyfin_8e03b3),
            enabled = prefs.showJellyfinTab,
            onToggle = { graph.updatePreferences { it.copy(showJellyfinTab = !it.showJellyfinTab) } }
        )
    }

    EnchronSettingGroup(
        title = stringResource(R.string.pico_game_streaming),
        footer = stringResource(R.string.str_sunshine_gamestream_46d023)
    ) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.BrandMoonlight,
            title = stringResource(R.string.str_moonlight_791916),
            subtitle = stringResource(R.string.pico_show_moonlight_tab),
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
                contentDescription = stringResource(R.string.str_selected_57fd7a),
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
    val resumeOptions = listOf(
        ResumePlaybackPolicy.ASK_EVERY_TIME to stringResource(R.string.str_ask_every_time_139250),
        ResumePlaybackPolicy.ALWAYS_RESUME to stringResource(R.string.str_always_resume_82f250),
        ResumePlaybackPolicy.ALWAYS_START_OVER to stringResource(R.string.str_always_start_over_9deab3)
    )
    val endOptions = listOf(
        PlaybackEndBehavior.REPLAY to stringResource(R.string.str_replay_c8dae6),
        PlaybackEndBehavior.PLAY_NEXT to stringResource(R.string.str_play_next_3391e4)
    )
    val autoHideOptions = listOf(
        5 to stringResource(R.string.str_k_5_seconds_8935a6),
        8 to stringResource(R.string.str_k_8_seconds_ab595e),
        15 to stringResource(R.string.str_k_15_seconds_b2f572),
        0 to stringResource(R.string.str_never_6300ef)
    )

    EnchronSettingGroup(title = stringResource(R.string.str_playback_behavior_908dcc)) {
        EnchronSettingMenuRow(
            icon = EnchronIcons.PlayCircleOutline,
            title = stringResource(R.string.str_resume_playback_f4e7e3),
            currentLabel = resumeOptions.firstOrNull { it.first == prefs.resumePolicy }?.second ?: prefs.resumePolicy.label,
            options = resumeOptions,
            selectedOption = prefs.resumePolicy,
            onSelect = { policy -> graph.updatePreferences { it.copy(resumePolicy = policy) } }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.TrackNext,
            title = stringResource(R.string.str_when_playback_ends_53d1e1),
            currentLabel = endOptions.firstOrNull { it.first == prefs.endBehavior }?.second ?: prefs.endBehavior.label,
            options = endOptions,
            selectedOption = prefs.endBehavior,
            onSelect = { behavior -> graph.updatePreferences { it.copy(endBehavior = behavior) } }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Speed,
            title = stringResource(R.string.str_default_speed_ae8f31),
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
            title = stringResource(R.string.str_auto_hide_playback_controls_5ef0fa),
            currentLabel = autoHideOptions.firstOrNull { it.first == prefs.autoHideSeconds }?.second
                ?: stringResource(R.string.str_never_6300ef),
            options = autoHideOptions,
            selectedOption = prefs.autoHideSeconds,
            onSelect = { sec -> graph.updatePreferences { it.copy(autoHideSeconds = sec) } }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.AppearanceMode,
            title = stringResource(R.string.str_lower_ambient_brightness_34d702),
            subtitle = stringResource(R.string.str_darken_the_room_around_the_player_window_and_db23da),
            checked = prefs.lowerAmbientBrightness,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(lowerAmbientBrightness = enabled) }
            }
        )
    }

    EnchronSettingGroup(title = stringResource(R.string.str_playback_shortcuts_f0f54b)) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.HandPinch,
            title = stringResource(R.string.pico_enable_playback_shortcuts),
            checked = prefs.playbackShortcutsEnabled,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(playbackShortcutsEnabled = enabled) }
            }
        )
        if (prefs.playbackShortcutsEnabled) {
            EnchronSettingMenuRow(
                icon = EnchronIcons.Speed,
                title = stringResource(R.string.str_hold_playback_speed_a2bc7a),
                currentLabel = formatSpeedLabel(prefs.holdPlaybackSpeed),
                options = holdSpeedPresets.map { it to formatSpeedLabel(it) },
                selectedOption = prefs.holdPlaybackSpeed,
                onSelect = { speed -> graph.updatePreferences { it.copy(holdPlaybackSpeed = speed) } }
            )
            ShortcutLegendRow(
                gesture = stringResource(R.string.str_pinch_and_hold_7d50b9),
                action = stringResource(R.string.str_play_at_the_set_speed_9d29b1)
            )
            ShortcutLegendRow(
                gesture = stringResource(R.string.str_pinch_and_drag_left_or_right_3c67c4),
                action = stringResource(R.string.str_adjust_playback_position_bb65a5)
            )
            ShortcutLegendRow(
                gesture = stringResource(R.string.str_double_tap_the_video_d92fed),
                action = stringResource(R.string.str_play_or_pause_a78afa)
            )
            ShortcutLegendRow(
                gesture = stringResource(R.string.str_double_tap_the_playback_progress_bar_cbfdb4),
                action = stringResource(R.string.str_open_the_precise_timeline_a13be3)
            )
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

    EnchronSettingGroup(title = stringResource(R.string.pico_video_stream)) {
        EnchronSettingMenuRow(
            icon = EnchronIcons.Resolution,
            title = stringResource(R.string.pico_resolution),
            currentLabel = currentResLabel,
            options = resolutionOptions,
            selectedOption = currentRes,
            onSelect = { (w, h) ->
                graph.moonlightCoordinator.updateSettings(settings.copy(width = w, height = h))
            }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Speed,
            title = stringResource(R.string.str_entry_f9404b),
            currentLabel = "${settings.fps} fps",
            options = listOf(60 to "60 fps", 90 to "90 fps", 120 to "120 fps"),
            selectedOption = settings.fps,
            onSelect = { fps ->
                graph.moonlightCoordinator.updateSettings(settings.copy(fps = fps))
            }
        )
        EnchronSettingSliderRow(
            icon = EnchronIcons.Sliders,
            title = stringResource(R.string.str_entry_339543),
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
            title = stringResource(R.string.str_entry_1111e6),
            currentLabel = settings.codecPreference.name,
            options = MoonlightCodecPreference.entries.map { it to it.name },
            selectedOption = settings.codecPreference,
            onSelect = { codec ->
                graph.moonlightCoordinator.updateSettings(settings.copy(codecPreference = codec))
            }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.LightMode,
            title = stringResource(R.string.pico_hdr),
            subtitle = stringResource(R.string.str_hdr_hdr_hdr_hdr_h_264_52a844),
            checked = settings.enableHdr,
            onCheckedChange = { hdr ->
                graph.moonlightCoordinator.updateSettings(settings.copy(enableHdr = hdr))
            }
        )
    }

    EnchronSettingGroup(title = stringResource(R.string.pico_audio_and_host)) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.SurroundAudio,
            title = stringResource(R.string.str_k_5_1_c61913),
            subtitle = stringResource(R.string.str_entry_b709ab),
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
    val clearedText = "✓ ${stringResource(R.string.str_cleared_15f3a2)}"
    val clearText = stringResource(R.string.str_clear_83b12c)
    val clearAllText = stringResource(R.string.str_clear_all_ddceb7)

    EnchronSettingGroup(title = stringResource(R.string.str_local_storage_b99e56)) {
        EnchronSettingRow(
            icon = EnchronIcons.PhotoStack,
            title = stringResource(R.string.str_artwork_cache_2e5aa0),
            subtitle = stringResource(R.string.pico_kb_on_disk, artworkKb)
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
                Text(text = if (artworkCleared) clearedText else clearText)
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.StorageDriveFilled,
            title = stringResource(R.string.str_container_index_cache_1ca18f),
            subtitle = stringResource(R.string.pico_kb_on_disk, indexKb)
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
                Text(text = if (indexCleared) clearedText else clearText)
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.History,
            title = stringResource(R.string.str_playback_progress_ed76e1),
            subtitle = stringResource(R.string.pico_saved_entries, historyCount)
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
                Text(text = if (progressCleared) clearedText else clearAllText)
            }
        }
    }

    EnchronSettingGroup(title = stringResource(R.string.pico_privacy)) {
        EnchronSettingRow(
            icon = EnchronIcons.PrivacyHand,
            title = stringResource(R.string.str_privacy_notice_840b0e),
            onClick = { privacyExpanded = !privacyExpanded }
        ) {
            Text(
                text = stringResource(if (privacyExpanded) R.string.pico_hide else R.string.pico_show),
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.secondaryText
            )
        }
        if (privacyExpanded) {
            EnchronSettingRow(
                title = stringResource(R.string.pico_local_media_credentials),
                subtitle = stringResource(R.string.pico_local_media_credentials_desc)
            )
            EnchronSettingRow(
                title = stringResource(R.string.pico_network_connections),
                subtitle = stringResource(R.string.pico_network_connections_desc)
            )
            EnchronSettingRow(
                title = stringResource(R.string.pico_no_analytics),
                subtitle = stringResource(R.string.pico_no_analytics_desc)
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

    EnchronSettingGroup(title = stringResource(R.string.pico_diagnostics_overlay)) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.Speed,
            title = stringResource(R.string.str_performance_overlay_7fa0dc),
            subtitle = stringResource(R.string.pico_performance_overlay_desc),
            checked = prefs.developerOverlayEnabled,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(developerOverlayEnabled = enabled) }
            }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.ListView,
            title = stringResource(R.string.str_detailed_metrics_46b3a6),
            subtitle = stringResource(R.string.pico_detailed_metrics_desc),
            checked = prefs.developerDetailedMetrics,
            onCheckedChange = { enabled ->
                graph.updatePreferences { it.copy(developerDetailedMetrics = enabled) }
            }
        )
    }

    EnchronSettingGroup(
        title = stringResource(R.string.pico_native_media_runtime),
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
    val copiedText = "✓ ${stringResource(R.string.str_copied_8d525e)}"
    val copyText = stringResource(R.string.str_copy_e21f93)

    EnchronSettingGroup(title = stringResource(R.string.str_this_app_054d12)) {
        EnchronSettingRow(
            icon = EnchronIcons.InfoOutline,
            title = stringResource(R.string.str_version_build_d5bd9a),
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
                Text(text = if (versionCopied) copiedText else copyText)
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.Document,
            title = stringResource(R.string.str_open_source_licenses_7ba619),
            onClick = onOpenLicenses
        ) {
            Button(
                onClick = onOpenLicenses,
                size = ButtonDefaults.Small,
                colors = EnchronButtonStyles.neutral()
            ) {
                Text(text = stringResource(R.string.str_view_dcc839))
            }
        }
        EnchronSettingRow(
            icon = EnchronIcons.Help,
            title = stringResource(R.string.str_support_feedback_e3487f),
            onClick = { supportExpanded = !supportExpanded }
        ) {
            Text(
                text = stringResource(if (supportExpanded) R.string.pico_hide else R.string.pico_show),
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.secondaryText
            )
        }
        if (supportExpanded) {
            EnchronSettingRow(
                title = stringResource(R.string.str_email_969ccb),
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
                    Text(text = if (emailCopied) copiedText else copyText)
                }
            }
            EnchronSettingRow(
                title = stringResource(R.string.pico_discord),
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
                    Text(text = if (discordCopied) copiedText else copyText)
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
                    contentDescription = stringResource(R.string.str_back_76900f),
                    onClick = { selectedLicense = null }
                )
            }
        } else null,
        title = {
            Text(
                text = selectedLicense?.name ?: stringResource(R.string.str_open_source_licenses_7ba619),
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
                    Text(text = stringResource(R.string.str_done_11a676))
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
                            text = stringResource(group.titleRes),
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
