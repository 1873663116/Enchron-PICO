package com.xiongzhipeng.enchron.designsystem

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.LocalContentColor

@Immutable
@JvmInline
value class EnchronIcon(
    @DrawableRes val resId: Int
)

@Composable
fun EnchronIconView(
    icon: EnchronIcon,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current
) {
    Icon(
        painter = painterResource(id = icon.resId),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint
    )
}

object EnchronIcons {
    val TabFiles: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_folder_outline)
    val TabEnvironments: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_landscape_outline)
    val TabSettings: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_settings_outline)

    val BrandEmby: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_brand_emby)
    val BrandPlex: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_brand_plex)
    val BrandJellyfin: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_brand_jellyfin)
    val BrandMoonlight: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_brand_moonlight)

    val SettingsFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_settings_filled)
    val SettingsOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_settings_outline)
    val PlayCircleFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_play_circle_filled)
    val PlayCircleOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_play_circle_outline)
    val StorageDriveFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_hard_drive_filled)
    val DeveloperToolsFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_handyman_filled)
    val InfoFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_info_filled)
    val InfoOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_info_outline)
    val ErrorFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_error_filled)

    val SourceLocal: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_hard_drive_filled)
    val SourceSmb: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_dns_filled)
    val SourceSmbOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_dns_outline)
    val SourceWebDav: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_cloud_filled)
    val SourceWebDavOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_cloud_outline)

    val HomeFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_home_filled)
    val LibraryStackFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_video_library_filled)
    val MediaPlaceholder: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_video_library_filled)
    val SignOut: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_logout_outline)

    val SidebarVisible: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_sidebar_visible)
    val SidebarHidden: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_sidebar_hidden)
    val Back: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_chevron_left)
    val ChevronRight: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_chevron_right)
    val ChevronDown: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_chevron_down)

    val Sort: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_sort)
    val Search: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_search)
    val Close: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_close)
    val Minimize: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_minimize)
    val Refresh: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_refresh)
    val More: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_more)
    val Add: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_add)
    val Folder: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_folder_outline)
    val FolderAdd: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_folder_add)
    val Delete: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_delete)
    val Check: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_check)
    val SelectCircle: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_check_circle_outline)
    val CheckCircleFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_check_circle_filled)
    val CircleOutline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_circle_outline)
    val GridView: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_grid_view)
    val ListView: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_list_view)
    val VideoFile: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_video_file)

    val DesktopHost: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_desktop)
    val DiscoverLan: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_discover_lan)
    val Lock: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_lock_outline)

    val EnvironmentFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_landscape_filled)
    val AppearanceMode: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_contrast)
    val ExpandDiagonal: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_expand)
    val CollapseDiagonal: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_collapse)
    val Vr360: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_vr_360)

    val PlayFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_play_filled)
    val PauseFilled: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_pause_filled)
    val Replay: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_replay)
    val TrackPrevious: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_skip_previous_filled)
    val TrackNext: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_skip_next_filled)
    val SeekBack15: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_seek_back_15)
    val SeekForward15: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_seek_forward_15)
    val Timeline: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_timeline)
    val FrameBackward: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_frame_backward)
    val FrameForward: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_frame_forward)
    val ZoomIn: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_zoom_in)
    val ZoomOut: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_zoom_out)

    val Speed: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_speed)
    val Timer: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_timer)
    val HandPinch: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_pinch)
    val Resolution: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_aspect_ratio)
    val Sliders: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_tune)
    val LightMode: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_light_mode)
    val SurroundAudio: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_volume_up)
    val PhotoStack: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_photo_library)
    val History: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_history)
    val PrivacyHand: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_privacy_hand)
    val Document: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_document)
    val Help: EnchronIcon = EnchronIcon(R.drawable.ic_enchron_help)
}
