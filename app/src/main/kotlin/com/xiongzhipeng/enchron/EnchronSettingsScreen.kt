package com.xiongzhipeng.enchron

import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.design.windows.Sheet
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.designsystem.enchronGazeHighlight
import com.xiongzhipeng.enchron.designsystem.EnchronButtonStyles
import com.xiongzhipeng.enchron.designsystem.EnchronCircleIconButton
import com.xiongzhipeng.enchron.designsystem.EnchronDetentedRangeSlider
import com.xiongzhipeng.enchron.designsystem.EnchronIcon
import com.xiongzhipeng.enchron.designsystem.EnchronIconView
import com.xiongzhipeng.enchron.designsystem.EnchronIcons
import com.xiongzhipeng.enchron.designsystem.EnchronSettingGroup
import com.xiongzhipeng.enchron.designsystem.EnchronSettingMenuRow
import com.xiongzhipeng.enchron.designsystem.EnchronSettingRow
import com.xiongzhipeng.enchron.designsystem.EnchronSettingSwitchRow
import com.xiongzhipeng.enchron.designsystem.EnchronVibrant
import com.xiongzhipeng.enchron.designsystem.LevelContent
import com.xiongzhipeng.enchron.designsystem.R
import com.xiongzhipeng.enchron.designsystem.enchronContentPane
import com.xiongzhipeng.enchron.designsystem.enchronVerticalScroll
import com.xiongzhipeng.enchron.gamestreaming.MoonlightCodecPreference
import com.xiongzhipeng.enchron.gamestreaming.MoonlightSessionState
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamSettings
import com.xiongzhipeng.enchron.gamestreaming.StreamAudioChannels
import com.xiongzhipeng.enchron.gamestreaming.StreamFramePacing
import com.xiongzhipeng.enchron.gamestreaming.StreamOptions
import com.xiongzhipeng.enchron.gamestreaming.StreamResolution
import com.xiongzhipeng.enchron.gamestreaming.StreamResolutionPreset
import com.xiongzhipeng.enchron.gamestreaming.StreamVideoDecoder
import com.xiongzhipeng.enchron.nativemedia.NativeMediaRuntime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class SettingsCategory(
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int?,
    val icon: EnchronIcon
) {
    GENERAL(
        R.string.str_general_c910d4,
        R.string.str_language_and_app_wide_preferences_fe330d,
        EnchronIcons.SettingsFilled
    ),
    PLAYBACK(
        R.string.str_playback_behavior_908dcc,
        null,
        EnchronIcons.PlayCircleFilled
    ),
    MOONLIGHT(
        R.string.str_moonlight_791916,
        R.string.str_entry_990cbf,
        EnchronIcons.BrandMoonlight
    ),
    STORAGE(
        R.string.str_storage_privacy_547547,
        R.string.str_rebuildable_cache_playback_history_and_data_78dbf6,
        EnchronIcons.StorageDriveFilled
    ),
    DEVELOPER(
        R.string.str_developer_3fb7b3,
        R.string.str_performance_readout_in_every_window_and_spac_3c2e72,
        EnchronIcons.DeveloperToolsFilled
    ),
    ABOUT(
        R.string.str_about_4efca0,
        R.string.str_version_support_and_feedback_6ee536,
        EnchronIcons.InfoFilled
    )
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

            LevelContent(
                levelKey = selectedCategory,
                isReady = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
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
                    category.summaryRes?.let { summaryRes ->
                        Text(
                            text = stringResource(summaryRes),
                            style = PicoTheme.typography.bodyMedium,
                            color = EnchronVibrant.secondaryText,
                            modifier = Modifier
                                .padding(horizontal = DesignTokens.Spacing.md)
                                .semantics { testTag = "SettingsCategorySummary_${category.name}" }
                        )
                    }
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
            subtitle = stringResource(R.string.str_unconscious_pinches_may_be_recognized_as_pla_7d5e2e),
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

private data class StreamCodecHardwareSupport(
    val hevcDecodeSupported: Boolean,
    val av1DecodeSupported: Boolean
) {
    val hdrOutputSupported: Boolean
        get() = hevcDecodeSupported

    val maximumStreamPixelCount: Int
        get() = if (hevcDecodeSupported || av1DecodeSupported) {
            StreamResolution.MAXIMUM_PIXEL_COUNT
        } else {
            1920 * 1080
        }
}

private fun probeStreamCodecHardwareSupport(): StreamCodecHardwareSupport {
    return runCatching {
        val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        fun hasHardwareDecoder(mime: String): Boolean = infos.any { info ->
            !info.isEncoder &&
                info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        StreamCodecHardwareSupport(
            hevcDecodeSupported = hasHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_HEVC),
            av1DecodeSupported = hasHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_AV1)
        )
    }.getOrDefault(
        StreamCodecHardwareSupport(
            hevcDecodeSupported = true,
            av1DecodeSupported = false
        )
    )
}

@Composable
private fun codecDisplayLabel(codec: MoonlightCodecPreference): String = when (codec) {
    MoonlightCodecPreference.AUTO -> stringResource(R.string.str_automatic_d461a4)
    MoonlightCodecPreference.HEVC -> "HEVC"
    MoonlightCodecPreference.H264 -> "H.264"
    MoonlightCodecPreference.AV1 -> "AV1"
}

@Composable
private fun audioChannelsDisplayLabel(channels: StreamAudioChannels): String = when (channels) {
    StreamAudioChannels.STEREO -> stringResource(R.string.str_entry_3acc93)
    StreamAudioChannels.SURROUND_5_1 -> stringResource(R.string.str_k_5_1_c61913)
    StreamAudioChannels.SURROUND_7_1 -> stringResource(R.string.str_k_7_1_fbbbd4)
}

@Composable
private fun framePacingDisplayLabel(pacing: StreamFramePacing): String = when (pacing) {
    StreamFramePacing.SMOOTHNESS -> stringResource(R.string.str_entry_ef1651)
    StreamFramePacing.LOW_LATENCY -> stringResource(R.string.str_entry_338e09)
}

@Composable
private fun MoonlightSettingsPane(graph: EnchronAppGraph) {
    val state by graph.moonlightCoordinator.state.collectAsState()
    val settings = state.settings
    val normalizedSettings = remember(settings) { settings.normalize() }
    val hardwareSupport = remember { probeStreamCodecHardwareSupport() }
    val selectedHost = remember(state.hosts, state.selectedHostId) {
        state.selectedHostId?.let { id -> state.hosts.firstOrNull { it.id == id } }
    }
    val hostCapabilities = selectedHost?.capabilities

    var customResolutionActive by rememberSaveable {
        mutableStateOf(settings.resolutionPreset == StreamResolutionPreset.CUSTOM)
    }
    val isCustomResolution = customResolutionActive || settings.resolutionPreset == StreamResolutionPreset.CUSTOM
    var customWidthText by rememberSaveable { mutableStateOf(settings.width.toString()) }
    var customHeightText by rememberSaveable { mutableStateOf(settings.height.toString()) }
    var customBitrateText by rememberSaveable { mutableStateOf((settings.effectiveBitrateKbps / 1000).toString()) }
    var isConfirmingCustomBitrate by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(settings.width, settings.height, settings.resolutionPreset, isCustomResolution) {
        if (settings.resolutionPreset == StreamResolutionPreset.CUSTOM) {
            customResolutionActive = true
        }
        if (!isCustomResolution) {
            customWidthText = settings.width.toString()
            customHeightText = settings.height.toString()
        }
    }

    LaunchedEffect(settings.useCustomBitrate, settings.effectiveBitrateKbps) {
        if (!settings.useCustomBitrate) {
            customBitrateText = (settings.effectiveBitrateKbps / 1000).toString()
        }
    }

    fun updateWithBitrateFollowing(
        nextCustomResolution: Boolean = isCustomResolution,
        mutate: (MoonlightStreamSettings) -> MoonlightStreamSettings
    ) {
        val updated = mutate(settings)
        val withBitrate = if (!updated.useCustomBitrate && !nextCustomResolution && updated.resolutionPreset != StreamResolutionPreset.CUSTOM) {
            val suggested = updated.toStreamOptions().suggestedBitrateKbps()
            val snapped = StreamOptions.nearestLadderMbps(suggested) * 1000
            updated.copy(bitrateKbps = snapped)
        } else {
            updated
        }
        graph.moonlightCoordinator.updateSettings(withBitrate)
    }

    val customLabel = stringResource(R.string.str_entry_4eafa9)
    val selectedPreset = if (isCustomResolution) StreamResolutionPreset.CUSTOM else settings.resolutionPreset
    val resolutionOptions = StreamResolutionPreset.entries
        .filter { preset ->
            preset.resolution.fits(hardwareSupport.maximumStreamPixelCount) || preset == selectedPreset
        }
        .map { preset ->
            val label = if (preset == StreamResolutionPreset.CUSTOM) {
                customLabel
            } else {
                "${preset.width} × ${preset.height}"
            }
            preset to label
        }
    val resolutionCurrentLabel = if (isCustomResolution) {
        "$customLabel ${settings.width} × ${settings.height}"
    } else {
        "${selectedPreset.width} × ${selectedPreset.height}"
    }
    val resolutionSupportingText = if (hardwareSupport.maximumStreamPixelCount < StreamResolution.MAXIMUM_PIXEL_COUNT) {
        stringResource(R.string.str_k_1080p_084f7c)
    } else {
        null
    }

    val parsedCustomWidth = customWidthText.trim().toIntOrNull()
    val parsedCustomHeight = customHeightText.trim().toIntOrNull()
    val customWidthError = when {
        parsedCustomWidth == null || parsedCustomWidth <= 0 -> stringResource(R.string.str_entry_845eae)
        parsedCustomWidth !in StreamResolution.CUSTOM_WIDTH_RANGE ->
            "${StreamResolution.CUSTOM_WIDTH_RANGE.first}–${StreamResolution.CUSTOM_WIDTH_RANGE.last}"
        !StreamResolution.isCustomDimensionsValid(parsedCustomWidth, parsedCustomHeight ?: settings.height) ->
            stringResource(R.string.str_k_7680_4320_48c85b)
        else -> null
    }
    val customHeightError = when {
        parsedCustomHeight == null || parsedCustomHeight <= 0 -> stringResource(R.string.str_entry_845eae)
        parsedCustomHeight !in StreamResolution.CUSTOM_HEIGHT_RANGE ->
            "${StreamResolution.CUSTOM_HEIGHT_RANGE.first}–${StreamResolution.CUSTOM_HEIGHT_RANGE.last}"
        !StreamResolution.isCustomDimensionsValid(parsedCustomWidth ?: settings.width, parsedCustomHeight) ->
            stringResource(R.string.str_k_7680_4320_48c85b)
        else -> null
    }

    val minCustomMbps = StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.first / 1000
    val maxCustomMbps = StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.last / 1000
    val parsedCustomBitrateMbps = customBitrateText.trim().toIntOrNull()
    val customBitrateError = when {
        customBitrateText.trim().isEmpty() -> stringResource(R.string.str_entry_275555)
        parsedCustomBitrateMbps == null || parsedCustomBitrateMbps !in minCustomMbps..maxCustomMbps ->
            "$minCustomMbps–$maxCustomMbps Mbps"
        else -> null
    }

    val ladder = StreamOptions.BITRATE_LADDER_MBPS
    val ladderDetents = remember(ladder) {
        List(ladder.size) { index -> index.toFloat() / (ladder.size - 1).toFloat() }
    }
    val nearestLadderMbps = StreamOptions.nearestLadderMbps(settings.effectiveBitrateKbps)
    val ladderIndex = ladder.indexOf(nearestLadderMbps).coerceAtLeast(0)
    val ladderFraction = ladderIndex.toFloat() / (ladder.size - 1).toFloat()

    val frameRateOptions = StreamOptions.DEFAULT_FRAME_RATES.map { fps -> fps to "$fps fps" }
    val framePacingOptions = listOf(
        StreamFramePacing.SMOOTHNESS to framePacingDisplayLabel(StreamFramePacing.SMOOTHNESS),
        StreamFramePacing.LOW_LATENCY to framePacingDisplayLabel(StreamFramePacing.LOW_LATENCY)
    )

    val codecCandidates = listOf(
        MoonlightCodecPreference.AUTO,
        MoonlightCodecPreference.HEVC,
        MoonlightCodecPreference.H264,
        MoonlightCodecPreference.AV1
    ).filter { codec ->
        codec == settings.codecPreference ||
            ((codec != MoonlightCodecPreference.AV1 || hardwareSupport.av1DecodeSupported) &&
                (codec != MoonlightCodecPreference.HEVC || hardwareSupport.hevcDecodeSupported))
    }
    val codecOptions = codecCandidates.map { codec -> codec to codecDisplayLabel(codec) }

    val hdrToggleEnabled = settings.codecPreference != MoonlightCodecPreference.H264 &&
        hardwareSupport.hdrOutputSupported
    val hdrSubtitle = when {
        !hardwareSupport.hdrOutputSupported -> stringResource(R.string.str_hdr_hdr_428817)
        hostCapabilities != null && hostCapabilities.hasAnyDeclaration && !hostCapabilities.declaresHdr ->
            stringResource(R.string.str_hdr_sdr_5fee3c)
        else -> stringResource(R.string.str_hdr_hdr_hdr_hdr_h_264_52a844)
    }

    val relativeMouseLabel = stringResource(R.string.str_entry_d33878)
    val absoluteMouseLabel = stringResource(R.string.str_entry_8ff925)
    val mouseTrackingOptions = listOf(
        false to relativeMouseLabel,
        true to absoluteMouseLabel
    )

    val audioChannelOptions = StreamAudioChannels.entries.map { channels ->
        channels to audioChannelsDisplayLabel(channels)
    }

    val activeSession = state.session
    val negotiatedCodec = state.sessionSnapshot.stats.negotiatedCodec.ifBlank {
        if (activeSession.negotiatedVideoFormat != 0) {
            StreamVideoDecoder.codecDisplayName(activeSession.negotiatedVideoFormat)
        } else {
            ""
        }
    }
    val hasNegotiatedSession = activeSession.width > 0 && activeSession.height > 0 &&
        (activeSession.state == MoonlightSessionState.STREAMING ||
            activeSession.state == MoonlightSessionState.CONNECTING ||
            activeSession.state == MoonlightSessionState.RECONNECTING)
    val negotiatedSummary = if (hasNegotiatedSession) {
        buildList {
            add("${activeSession.width} × ${activeSession.height} @ ${activeSession.fps} fps")
            if (activeSession.bitrateKbps > 0) {
                add("${activeSession.bitrateKbps / 1000} Mbps")
            }
            if (negotiatedCodec.isNotBlank()) {
                add(negotiatedCodec)
            }
            add(if (activeSession.hdrActive) "HDR" else "SDR")
            add(
                when (activeSession.audioChannels) {
                    8 -> "7.1"
                    6 -> "5.1"
                    else -> "2.0"
                }
            )
        }.joinToString(" · ")
    } else {
        stringResource(R.string.str_inactive_ac7c94)
    }

    val requestedSummary = listOf(
        "${normalizedSettings.width} × ${normalizedSettings.height} @ ${normalizedSettings.fps} fps",
        "${normalizedSettings.effectiveBitrateKbps / 1000} Mbps",
        codecDisplayLabel(normalizedSettings.codecPreference),
        if (normalizedSettings.enableHdr) "HDR" else "SDR",
        audioChannelsDisplayLabel(normalizedSettings.audioChannels)
    ).joinToString(" · ")

    EnchronSettingGroup(
        title = stringResource(R.string.pico_video_stream),
        modifier = Modifier.semantics { testTag = "Settings-Streaming-resolutionGroup" }
    ) {
        EnchronSettingMenuRow(
            icon = EnchronIcons.Resolution,
            title = stringResource(R.string.pico_resolution),
            subtitle = resolutionSupportingText,
            currentLabel = resolutionCurrentLabel,
            options = resolutionOptions,
            selectedOption = selectedPreset,
            onSelect = { preset ->
                if (preset == StreamResolutionPreset.CUSTOM) {
                    customResolutionActive = true
                    customWidthText = settings.width.toString()
                    customHeightText = settings.height.toString()
                    graph.moonlightCoordinator.updateSettings(
                        settings.copy(resolutionPreset = StreamResolutionPreset.CUSTOM)
                    )
                } else {
                    customResolutionActive = false
                    customWidthText = preset.width.toString()
                    customHeightText = preset.height.toString()
                    updateWithBitrateFollowing(nextCustomResolution = false) {
                        it.copy(
                            resolutionPreset = preset,
                            width = preset.width,
                            height = preset.height
                        )
                    }
                }
            },
            modifier = Modifier.semantics { testTag = "Streaming-resolution" }
        )
        if (isCustomResolution) {
            MoonlightNumberInputRow(
                title = stringResource(R.string.str_entry_3b730d),
                value = customWidthText,
                suffix = null,
                errorMessage = customWidthError,
                fieldTag = "Streaming-customWidth",
                onValueChange = { text ->
                    customWidthText = text
                    val parsed = text.trim().toIntOrNull()
                    if (parsed != null &&
                        parsed in StreamResolution.CUSTOM_WIDTH_RANGE &&
                        StreamResolution.isCustomDimensionsValid(parsed, settings.height)
                    ) {
                        val evenWidth = (parsed / 2) * 2
                        graph.moonlightCoordinator.updateSettings(
                            settings.copy(
                                resolutionPreset = StreamResolutionPreset.CUSTOM,
                                width = evenWidth
                            )
                        )
                    }
                }
            )
            MoonlightNumberInputRow(
                title = stringResource(R.string.str_entry_968dd0),
                value = customHeightText,
                suffix = null,
                errorMessage = customHeightError,
                fieldTag = "Streaming-customHeight",
                onValueChange = { text ->
                    customHeightText = text
                    val parsed = text.trim().toIntOrNull()
                    if (parsed != null &&
                        parsed in StreamResolution.CUSTOM_HEIGHT_RANGE &&
                        StreamResolution.isCustomDimensionsValid(settings.width, parsed)
                    ) {
                        val evenHeight = (parsed / 2) * 2
                        graph.moonlightCoordinator.updateSettings(
                            settings.copy(
                                resolutionPreset = StreamResolutionPreset.CUSTOM,
                                height = evenHeight
                            )
                        )
                    }
                }
            )
        }
    }

    EnchronSettingGroup(
        modifier = Modifier.semantics { testTag = "Settings-Streaming-bitrateGroup" }
    ) {
        MoonlightBitrateLadderRow(
            icon = EnchronIcons.Sliders,
            title = stringResource(R.string.str_entry_339543),
            valueLabel = "${settings.effectiveBitrateKbps / 1000} Mbps",
            fraction = ladderFraction,
            detents = ladderDetents,
            enabled = !settings.useCustomBitrate,
            onFractionChange = { fraction ->
                val index = (fraction * (ladder.size - 1)).roundToInt().coerceIn(0, ladder.lastIndex)
                val targetKbps = ladder[index] * 1000
                if (targetKbps != settings.bitrateKbps) {
                    graph.moonlightCoordinator.updateSettings(settings.copy(bitrateKbps = targetKbps))
                }
            },
            modifier = Modifier.semantics { testTag = "Streaming-bitrate" }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.Sliders,
            title = stringResource(R.string.str_entry_b27283),
            subtitle = stringResource(R.string.str_entry_dfc8ce),
            checked = settings.useCustomBitrate,
            onCheckedChange = { enabled ->
                if (enabled) {
                    customBitrateText = (settings.effectiveBitrateKbps / 1000).toString()
                    isConfirmingCustomBitrate = true
                } else {
                    val snappedKbps = StreamOptions.nearestLadderMbps(settings.effectiveBitrateKbps) * 1000
                    graph.moonlightCoordinator.updateSettings(
                        settings.copy(
                            useCustomBitrate = false,
                            bitrateKbps = snappedKbps
                        )
                    )
                }
            },
            modifier = Modifier.semantics { testTag = "Streaming-customBitrate" }
        )
        if (settings.useCustomBitrate) {
            MoonlightNumberInputRow(
                title = stringResource(R.string.str_entry_8e7ddb),
                value = customBitrateText,
                suffix = "Mbps",
                errorMessage = customBitrateError,
                fieldTag = "Streaming-customBitrateInput",
                onValueChange = { text ->
                    customBitrateText = text
                    val mbps = text.trim().toIntOrNull()
                    if (mbps != null && mbps in minCustomMbps..maxCustomMbps) {
                        val kbps = mbps * 1000
                        graph.moonlightCoordinator.updateSettings(
                            settings.copy(
                                useCustomBitrate = true,
                                customBitrateKbps = kbps,
                                bitrateKbps = kbps
                            )
                        )
                    }
                }
            )
        }
    }

    EnchronSettingGroup(
        modifier = Modifier.semantics { testTag = "Settings-Streaming-timingGroup" }
    ) {
        EnchronSettingMenuRow(
            icon = EnchronIcons.Speed,
            title = stringResource(R.string.str_entry_f9404b),
            currentLabel = "${settings.fps} fps",
            options = frameRateOptions,
            selectedOption = settings.fps,
            onSelect = { fps ->
                updateWithBitrateFollowing { it.copy(fps = fps) }
            },
            modifier = Modifier.semantics { testTag = "Streaming-frameRate" }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.Timer,
            title = stringResource(R.string.str_entry_8d42c7),
            subtitle = stringResource(R.string.str_entry_4977af),
            currentLabel = framePacingDisplayLabel(settings.framePacing),
            options = framePacingOptions,
            selectedOption = settings.framePacing,
            onSelect = { pacing ->
                graph.moonlightCoordinator.updateSettings(settings.copy(framePacing = pacing))
            },
            modifier = Modifier.semantics { testTag = "Streaming-frameBuffer" }
        )
    }

    EnchronSettingGroup(
        modifier = Modifier.semantics { testTag = "Settings-Streaming-qualityGroup" }
    ) {
        EnchronSettingMenuRow(
            icon = EnchronIcons.VideoFile,
            title = stringResource(R.string.str_entry_1111e6),
            currentLabel = codecDisplayLabel(settings.codecPreference),
            options = codecOptions,
            selectedOption = settings.codecPreference,
            onSelect = { codec ->
                graph.moonlightCoordinator.updateSettings(
                    settings.copy(codecPreference = codec).normalize()
                )
            },
            modifier = Modifier.semantics { testTag = "Streaming-codec" }
        )
        MoonlightToggleSettingRow(
            icon = EnchronIcons.LightMode,
            title = stringResource(R.string.pico_hdr_beta),
            subtitle = hdrSubtitle,
            checked = settings.enableHdr && hdrToggleEnabled,
            enabled = hdrToggleEnabled,
            onCheckedChange = { hdr ->
                graph.moonlightCoordinator.updateSettings(
                    settings.copy(enableHdr = hdr).normalize()
                )
            },
            modifier = Modifier.semantics { testTag = "Streaming-hdr" }
        )
    }

    EnchronSettingGroup(
        modifier = Modifier.semantics { testTag = "Settings-Streaming-inputGroup" }
    ) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.HandPinch,
            title = stringResource(R.string.str_abxy_c4de08),
            subtitle = stringResource(R.string.str_a_b_x_y_aad25a),
            checked = settings.swapFaceButtons,
            onCheckedChange = { swapped ->
                graph.moonlightCoordinator.updateSettings(settings.copy(swapFaceButtons = swapped))
            },
            modifier = Modifier.semantics { testTag = "Streaming-swapABXY" }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.DesktopHost,
            title = stringResource(R.string.str_entry_9cceb2),
            subtitle = stringResource(R.string.str_entry_74bf87),
            currentLabel = if (settings.absoluteMouseMode) absoluteMouseLabel else relativeMouseLabel,
            options = mouseTrackingOptions,
            selectedOption = settings.absoluteMouseMode,
            onSelect = { absolute ->
                graph.moonlightCoordinator.updateSettings(settings.copy(absoluteMouseMode = absolute))
            },
            modifier = Modifier.semantics { testTag = "Streaming-mouseTracking" }
        )
    }

    EnchronSettingGroup(
        title = stringResource(R.string.pico_audio_and_host),
        modifier = Modifier.semantics { testTag = "Settings-Streaming-hostGroup" }
    ) {
        EnchronSettingSwitchRow(
            icon = EnchronIcons.SurroundAudio,
            title = stringResource(R.string.str_pc_e0b68f),
            subtitle = stringResource(R.string.str_entry_b68532),
            checked = settings.playAudioOnHost,
            onCheckedChange = { onHost ->
                graph.moonlightCoordinator.updateSettings(settings.copy(playAudioOnHost = onHost))
            },
            modifier = Modifier.semantics { testTag = "Streaming-audioOnPC" }
        )
        EnchronSettingMenuRow(
            icon = EnchronIcons.SurroundAudio,
            title = stringResource(R.string.str_entry_3a79be),
            subtitle = stringResource(R.string.str_entry_b709ab),
            currentLabel = audioChannelsDisplayLabel(settings.audioChannels),
            options = audioChannelOptions,
            selectedOption = settings.audioChannels,
            onSelect = { channels ->
                graph.moonlightCoordinator.updateSettings(
                    settings.copy(
                        audioChannels = channels,
                        enableSurroundAudio = channels != StreamAudioChannels.STEREO
                    )
                )
            },
            modifier = Modifier.semantics { testTag = "Streaming-audioLayout" }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.Speed,
            title = stringResource(R.string.str_entry_ace95a),
            subtitle = stringResource(R.string.str_entry_f2633f),
            checked = settings.showPerformanceStats,
            onCheckedChange = { showStats ->
                graph.moonlightCoordinator.updateSettings(settings.copy(showPerformanceStats = showStats))
            },
            modifier = Modifier.semantics { testTag = "Streaming-statsOverlay" }
        )
        EnchronSettingSwitchRow(
            icon = EnchronIcons.SettingsOutline,
            title = stringResource(R.string.str_entry_93a3a3),
            subtitle = stringResource(R.string.str_geforce_experience_351b4f),
            checked = settings.optimizeGameSettings,
            onCheckedChange = { optimize ->
                graph.moonlightCoordinator.updateSettings(settings.copy(optimizeGameSettings = optimize))
            },
            modifier = Modifier.semantics { testTag = "Streaming-optimizeSettings" }
        )
    }

    EnchronSettingGroup {
        MoonlightConfigurationRow(
            title = stringResource(R.string.str_entry_3e09d8),
            value = negotiatedSummary,
            modifier = Modifier.semantics { testTag = "Settings-Streaming-negotiated" }
        )
        MoonlightConfigurationRow(
            title = stringResource(R.string.str_entry_94071f),
            value = requestedSummary,
            modifier = Modifier.semantics { testTag = "Settings-Streaming-requested" }
        )
    }

    if (isConfirmingCustomBitrate) {
        AlertDialog(
            onDismissRequest = { isConfirmingCustomBitrate = false },
            title = {
                Text(
                    text = stringResource(R.string.str_entry_cca00e),
                    style = PicoTheme.typography.headlineSmall,
                    color = EnchronVibrant.headlineText
                )
            },
            content = {
                Text(
                    text = stringResource(R.string.str_entry_e677e0),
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
                        onClick = { isConfirmingCustomBitrate = false },
                        colors = EnchronButtonStyles.neutral(),
                        modifier = Modifier.semantics { testTag = "Streaming-customBitrate-cancel" }
                    ) {
                        Text(text = stringResource(R.string.str_cancel_19766e))
                    }
                    Button(
                        onClick = {
                            isConfirmingCustomBitrate = false
                            val currentKbps = settings.effectiveBitrateKbps.coerceIn(
                                StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.first,
                                StreamOptions.CUSTOM_BITRATE_KBPS_RANGE.last
                            )
                            customBitrateText = (currentKbps / 1000).toString()
                            graph.moonlightCoordinator.updateSettings(
                                settings.copy(
                                    useCustomBitrate = true,
                                    customBitrateKbps = currentKbps,
                                    bitrateKbps = currentKbps
                                )
                            )
                        },
                        colors = EnchronButtonStyles.destructive(),
                        modifier = Modifier.semantics { testTag = "Streaming-customBitrate-confirm" }
                    ) {
                        Text(text = stringResource(R.string.str_entry_f4f0ea))
                    }
                }
            }
        )
    }
}

@Composable
private fun MoonlightToggleSettingRow(
    icon: EnchronIcon? = null,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    EnchronSettingRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        modifier = modifier.alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
    ) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = EnchronButtonStyles.switchColors(),
            modifier = Modifier.semantics { contentDescription = title }
        )
    }
}

@Composable
private fun MoonlightBitrateLadderRow(
    icon: EnchronIcon,
    title: String,
    valueLabel: String,
    fraction: Float,
    detents: List<Float>,
    enabled: Boolean,
    onFractionChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EnchronVibrant.elevatedRowSurface)
            .alpha(if (enabled) 1f else DesignTokens.Surface.disabledControlOpacity)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            EnchronIconView(
                icon = icon,
                contentDescription = null,
                tint = EnchronVibrant.headlineText,
                modifier = Modifier.size(DesignTokens.ButtonIcon.mediumArtwork)
            )
            Text(
                text = title,
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = valueLabel,
                style = PicoTheme.typography.bodyMedium,
                color = EnchronVibrant.secondaryText
            )
        }
        EnchronDetentedRangeSlider(
            value = fraction,
            detents = detents,
            enabled = enabled,
            onValueChange = onFractionChange,
            tag = "Streaming-bitrate-slider",
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MoonlightNumberInputRow(
    title: String,
    value: String,
    suffix: String?,
    errorMessage: String?,
    fieldTag: String,
    onValueChange: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(EnchronVibrant.elevatedRowSurface)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.sm)
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.bodyLarge,
                color = EnchronVibrant.headlineText,
                modifier = Modifier.weight(1f)
            )
            TextField(
                value = value,
                onValueChange = onValueChange,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier
                    .width(DesignTokens.Layout.settingsValueColumnWidth)
                    .semantics { testTag = fieldTag }
            )
            if (!suffix.isNullOrBlank()) {
                Text(
                    text = suffix,
                    style = PicoTheme.typography.bodyMedium,
                    color = EnchronVibrant.secondaryText
                )
            }
        }
        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = errorMessage,
                style = PicoTheme.typography.bodySmall,
                color = EnchronVibrant.destructiveColor
            )
        }
    }
}

@Composable
private fun MoonlightConfigurationRow(
    title: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = DesignTokens.Interactive.settingRowHeight)
            .background(EnchronVibrant.elevatedRowSurface)
            .padding(horizontal = DesignTokens.Spacing.md, vertical = DesignTokens.Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DesignTokens.Spacing.lg)
    ) {
        Text(
            text = title,
            style = PicoTheme.typography.bodyLarge,
            color = EnchronVibrant.headlineText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = PicoTheme.typography.bodySmall,
            color = EnchronVibrant.secondaryText,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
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
