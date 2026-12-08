#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
REPO_ROOT = CONSOLE_DIR.parents[1]
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

import upstream_common as uc

SCHEMA = "enchron-pico.upstream-surfaces@1"
SURFACES_REL = "config/upstream/surfaces.json"
SPATIAL_CONTRACT_REL = ".pico/accessibility/contract.json"
TOUR_UNIT_REL = "config/console/units/surface-parity-tour.md"

VALID_KINDS = frozenset({"route", "sheet", "setting", "gesture", "error-state", "localization-key"})
VALID_STATUSES = frozenset({"present", "equivalent", "absent", "intentional"})

A11Y_LITERAL_RE = re.compile(r'\.accessibilityIdentifier\s*\(\s*"([^"\\]*(?:\\.[^"\\]*)*)"\s*\)')
UI_SELECTOR_RE = re.compile(
    r'(?:buttons|staticTexts|otherElements|textFields|secureTextFields|switches|sliders|'
    r'descendants|navigationBars|sheets|alerts|cells|collectionViews|scrollViews|tabBars|'
    r'popovers|images|toggles|pickers)\s*\[\s*"([^"]+)"\s*\]'
)
UI_PREDICATE_ID_RE = re.compile(
    r'identifier\s*==\s*"([^"]+)"|identifier\s+BEGINSWITH\s+"([^"]+)"|matching\s*\(\s*identifier:\s*"([^"]+)"'
)
GESTURE_MOD_RE = re.compile(
    r"\.(onTapGesture|onLongPressGesture|gesture|simultaneousGesture|highPriorityGesture|"
    r"spatialTapGesture|dragGesture|magnifyGesture)\b"
)
KT_TEST_TAG_RE = re.compile(r'testTag\s*(?:=\s*|\(\s*)"([^"]+)"')
KT_SYMBOL_RE = re.compile(
    r"\b(?:enum\s+class|sealed\s+(?:class|interface)|data\s+class|class|object|interface|fun)\s+([A-Za-z_]\w*)"
)
KT_R_STRING_RE = re.compile(r"\bR\.string\.([A-Za-z0-9_]+)")


def _slug(value: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "-", value).strip("-")
    return cleaned or "unknown"


def _is_structured_identifier(token: str) -> bool:
    if "-" not in token or " " in token:
        return False
    return bool(re.match(r"^[A-Z][A-Za-z0-9]*-[A-Za-z0-9_-]+$", token))


def scan_upstream_accessibility_identifiers(upstream_root: Path, commit: str) -> dict[str, list[str]]:
    all_files = uc.git_ls_tree_files(upstream_root, commit, ["Apps/Enchron", "Modules"])
    swift_files = sorted(f for f in all_files if f.endswith(".swift") and "/.build/" not in f)
    contents = uc.git_batch_show_text(upstream_root, commit, swift_files)
    found: dict[str, set[str]] = {}
    for rel_path, text in contents.items():
        for match in A11Y_LITERAL_RE.finditer(text):
            ident = match.group(1)
            found.setdefault(ident, set()).add(rel_path)
    return {ident: sorted(paths) for ident, paths in sorted(found.items())}


def scan_upstream_ui_test_selectors(upstream_root: Path, commit: str) -> dict[str, list[str]]:
    all_files = uc.git_ls_tree_files(upstream_root, commit, ["Tests/EnchronAppUI"])
    swift_files = sorted(f for f in all_files if f.endswith(".swift"))
    contents = uc.git_batch_show_text(upstream_root, commit, swift_files)
    selectors: dict[str, set[str]] = {}
    for rel_path, text in contents.items():
        for match in UI_SELECTOR_RE.finditer(text):
            selectors.setdefault(match.group(1), set()).add(rel_path)
        for match in UI_PREDICATE_ID_RE.finditer(text):
            val = match.group(1) or match.group(2) or match.group(3)
            if val:
                selectors.setdefault(val, set()).add(rel_path)
    return {sel: sorted(paths) for sel, paths in sorted(selectors.items())}


def _classify_a11y_kind(ident: str, upstream_file: str) -> str:
    low = ident.lower()
    if any(k in low for k in ("error", "failure", "reconnect", "unmet", "missing", "diagnostic")):
        return "error-state"
    if any(
        k in low
        for k in (
            "settings-",
            "numberfield",
            "toggle",
            "dockedplacement",
            "videoformat",
            "menu-speed",
            "menu-audio",
            "menu-subtitles",
            "menu-episodes",
            "dockmenu",
            "sort",
            "automatic",
        )
    ):
        return "setting"
    if any(
        k in low
        for k in (
            "certificatetrust",
            "cleartextexposure",
            "destructiveconfirmation",
            "newfolder",
            "renamefolder",
            "confirmdelete",
            "resumedecision",
            "addhost",
            "addsmb",
            "addwebdav",
            "pairing",
            "connection-",
            "opensourcelicenses",
            "more-menu",
            "dismiss-area",
            "media-information",
            "multiselect",
            "manage-",
            "cancel",
            "apply",
            "confirm",
            "delete",
        )
    ):
        return "sheet"
    if any(
        k in low
        for k in (
            "timeline",
            "progress",
            "thumb",
            "seek-feedback",
            "playback-surface",
            "control-plane",
            "controls",
            "zoom",
            "rewind",
            "forward",
            "button-play",
        )
    ):
        return "gesture"
    if "Settings" in upstream_file:
        return "setting"
    return "route"


def _extract_navigation_tabs(upstream_root: Path, commit: str) -> list[str]:
    text = uc.git_show_text(upstream_root, commit, "Apps/Enchron/AppModel.swift") or ""
    m = re.search(r"enum\s+NavigationTab\b[^{]*\{([^}]*)\}", text, re.S)
    if not m:
        return []
    tabs: list[str] = []
    for cm in re.finditer(r"^\s*case\s+([^\n]+)", m.group(1), re.M):
        for part in cm.group(1).split(","):
            name = part.strip().split("=")[0].strip()
            if name and re.match(r"^[A-Za-z_]\w*$", name):
                tabs.append(name)
    return tabs


def _extract_user_preferences(upstream_root: Path, commit: str) -> list[str]:
    text = uc.git_show_text(upstream_root, commit, "Apps/Enchron/Settings/SettingsModel.swift") or ""
    m = re.search(r"struct\s+UserPreferences\b[^{]*\{(.*?)\n\}", text, re.S)
    if not m:
        return []
    fields: list[str] = []
    for fm in re.finditer(r"^\s*public\s+var\s+([A-Za-z_]\w*)\s*:", m.group(1), re.M):
        fields.append(fm.group(1))
    return fields


def _extract_issue_categories(upstream_root: Path, commit: str) -> list[tuple[str, str]]:
    text = uc.git_show_text(upstream_root, commit, "Modules/Playback/Domain/PlaybackUserVisibleIssue.swift") or ""
    m = re.search(r"enum\s+PlaybackUserVisibleIssueCategory\b[^{]*\{([^}]*)\}", text, re.S)
    if not m:
        return []
    cases: list[tuple[str, str]] = []
    for cm in re.finditer(r'^\s*case\s+([A-Za-z_]\w*)(?:\s*=\s*"([^"]+)")?', m.group(1), re.M):
        case_name = cm.group(1)
        raw_val = cm.group(2) or case_name
        cases.append((case_name, raw_val))
    return cases


def _extract_gesture_files(upstream_root: Path, commit: str) -> list[tuple[str, list[str]]]:
    all_files = uc.git_ls_tree_files(upstream_root, commit, ["Apps/Enchron", "Modules"])
    swift_files = sorted(f for f in all_files if f.endswith(".swift") and "/.build/" not in f)
    contents = uc.git_batch_show_text(upstream_root, commit, swift_files)
    out: list[tuple[str, list[str]]] = []
    for rel_path, text in sorted(contents.items()):
        mods = sorted(set(GESTURE_MOD_RE.findall(text)))
        if mods:
            out.append((rel_path, mods))
    return out


def _categorize_localization_key(key: str) -> str:
    low = key.lower()
    if any(k in low for k in ("certificate", "cleartext", "http://", "failed", "error", "corrupt", "denied", "missing", "unavailable", "trust", "security")):
        return "errors-security"
    if any(k in low for k in ("moonlight", "sunshine", "stream", "host", "pair", "pin", "bitrate", "codec", "mouse", "gamepad")):
        return "game-streaming"
    if any(k in low for k in ("emby", "jellyfin", "plex", "season", "episode", "server", "sign in", "sign out", "next up")):
        return "media-server"
    if any(k in low for k in ("smb", "webdav", "folder", "library", "import", "rename", "move to", "remove from library", "search", "files")):
        return "files-library"
    if any(k in low for k in ("stereo", "panorama", "360", "180", "hdr", "dolby", "aspect", "projection", "format", "3d", "sbs", "ou")):
        return "picture-format"
    if any(k in low for k in ("setting", "preference", "license", "developer", "storage", "cache", "privacy", "language", "appearance", "dimming", "shortcut")):
        return "settings"
    if any(k in low for k in ("play", "pause", "seek", "subtitle", "audio", "track", "speed", "resume", "dock", "environment", "cinema", "quiet", "tidal", "ocean")):
        return "playback"
    return "navigation-general"


def _extract_localization_categories(upstream_root: Path, commit: str) -> dict[str, list[str]]:
    raw = uc.git_show_text(upstream_root, commit, "Apps/Enchron/Resources/Localizable.xcstrings")
    if not raw:
        return {}
    doc = json.loads(raw)
    strings = doc.get("strings") or {}
    buckets: dict[str, list[str]] = {}
    for key in sorted(strings.keys()):
        cat = _categorize_localization_key(key)
        buckets.setdefault(cat, []).append(key)
    return buckets


def scan_upstream_surfaces(upstream_root: Path, commit: str) -> list[dict[str, Any]]:
    a11y_map = scan_upstream_accessibility_identifiers(upstream_root, commit)
    ui_selectors = scan_upstream_ui_test_selectors(upstream_root, commit)
    surfaces: list[dict[str, Any]] = []
    covered_selectors: set[str] = set()

    for ident, files in a11y_map.items():
        primary_file = files[0]
        matched_ui_files: set[str] = set()
        for sel, sfiles in ui_selectors.items():
            if sel == ident:
                matched_ui_files.update(sfiles)
                covered_selectors.add(sel)
            elif "\\(" in ident:
                prefix = ident.split("\\(", 1)[0]
                if prefix and len(prefix) >= 6 and sel.startswith(prefix):
                    matched_ui_files.update(sfiles)
        kind = _classify_a11y_kind(ident, primary_file)
        surfaces.append(
            {
                "surfaceId": f"a11y:{_slug(ident)}",
                "kind": kind,
                "sourceAnchor": "accessibility-identifier",
                "upstreamFile": primary_file,
                "upstreamFiles": files,
                "upstreamIdentifier": ident,
                "uiTestAnchored": bool(matched_ui_files),
                "uiTestFiles": sorted(matched_ui_files),
            }
        )

    for sel, sfiles in ui_selectors.items():
        if sel in covered_selectors or not _is_structured_identifier(sel):
            continue
        kind = _classify_a11y_kind(sel, sfiles[0])
        surfaces.append(
            {
                "surfaceId": f"uitest:{_slug(sel)}",
                "kind": kind,
                "sourceAnchor": "ui-test-selector",
                "upstreamFile": sfiles[0],
                "upstreamFiles": sfiles,
                "upstreamIdentifier": sel,
                "uiTestAnchored": True,
                "uiTestFiles": sfiles,
            }
        )

    for tab in _extract_navigation_tabs(upstream_root, commit):
        surfaces.append(
            {
                "surfaceId": f"route:tab-{_slug(tab)}",
                "kind": "route",
                "sourceAnchor": "route-enum",
                "upstreamFile": "Apps/Enchron/AppModel.swift",
                "upstreamFiles": ["Apps/Enchron/AppModel.swift"],
                "upstreamSymbol": f"NavigationTab.{tab}",
                "uiTestAnchored": False,
                "uiTestFiles": [],
            }
        )

    for pres in ("window", "portal", "docked", "panorama"):
        surfaces.append(
            {
                "surfaceId": f"route:presentation-{pres}",
                "kind": "route",
                "sourceAnchor": "route-enum",
                "upstreamFile": "Apps/Enchron/PlayerView.swift",
                "upstreamFiles": ["Apps/Enchron/PlayerView.swift"],
                "upstreamSymbol": f"PlaybackPresentation.{pres}",
                "uiTestAnchored": True,
                "uiTestFiles": ["Tests/EnchronAppUI/Spatial/SpatialHandoffUITests.swift"],
            }
        )

    for pref in _extract_user_preferences(upstream_root, commit):
        surfaces.append(
            {
                "surfaceId": f"setting:pref-{_slug(pref)}",
                "kind": "setting",
                "sourceAnchor": "setting-model",
                "upstreamFile": "Apps/Enchron/Settings/SettingsModel.swift",
                "upstreamFiles": ["Apps/Enchron/Settings/SettingsModel.swift"],
                "upstreamSymbol": f"UserPreferences.{pref}",
                "uiTestAnchored": False,
                "uiTestFiles": [],
            }
        )

    for case_name, raw_val in _extract_issue_categories(upstream_root, commit):
        surfaces.append(
            {
                "surfaceId": f"error-state:issue-{_slug(raw_val)}",
                "kind": "error-state",
                "sourceAnchor": "error-enum",
                "upstreamFile": "Modules/Playback/Domain/PlaybackUserVisibleIssue.swift",
                "upstreamFiles": ["Modules/Playback/Domain/PlaybackUserVisibleIssue.swift"],
                "upstreamSymbol": f"PlaybackUserVisibleIssueCategory.{case_name}",
                "uiTestAnchored": False,
                "uiTestFiles": [],
            }
        )

    for rel_path, mods in _extract_gesture_files(upstream_root, commit):
        stem = Path(rel_path).stem
        surfaces.append(
            {
                "surfaceId": f"gesture:{_slug(stem)}",
                "kind": "gesture",
                "sourceAnchor": "gesture-modifier",
                "upstreamFile": rel_path,
                "upstreamFiles": [rel_path],
                "upstreamModifiers": mods,
                "uiTestAnchored": False,
                "uiTestFiles": [],
            }
        )

    l10n_buckets = _extract_localization_categories(upstream_root, commit)
    for cat, keys in sorted(l10n_buckets.items()):
        surfaces.append(
            {
                "surfaceId": f"l10n:category-{_slug(cat)}",
                "kind": "localization-key",
                "sourceAnchor": "localization-category",
                "upstreamFile": "Apps/Enchron/Resources/Localizable.xcstrings",
                "upstreamFiles": ["Apps/Enchron/Resources/Localizable.xcstrings"],
                "keyCount": len(keys),
                "sampleKeys": keys[:5],
                "uiTestAnchored": False,
                "uiTestFiles": [],
            }
        )

    return surfaces


def scan_pico_codebase(repo_root: Path) -> dict[str, Any]:
    kt_texts: dict[str, str] = {}
    test_tags: dict[str, str] = {}
    symbols: dict[str, set[str]] = {}
    r_string_refs: set[str] = set()

    for base in ("app/src/main", "app/src/debug", "feature", "core/design-system/src/main", "core/media-source/src/main", "core/playback-core/src/main"):
        root_dir = repo_root / base
        if not root_dir.is_dir():
            continue
        for kt in sorted(root_dir.rglob("*.kt")):
            rel = kt.relative_to(repo_root).as_posix()
            if "/test/" in rel or "/androidTest/" in rel or "/build/" in rel:
                continue
            txt = kt.read_text(encoding="utf-8", errors="ignore")
            kt_texts[rel] = txt
            for m in KT_TEST_TAG_RE.finditer(txt):
                test_tags[m.group(1)] = rel
            file_syms = set(KT_SYMBOL_RE.findall(txt))
            for sym in file_syms:
                symbols.setdefault(sym, set()).add(rel)
            if "/src/main/" in rel:
                for rm in KT_R_STRING_RE.finditer(txt):
                    r_string_refs.add(rm.group(1))

    spatial_ids: dict[str, dict[str, Any]] = {}
    contract_path = repo_root / SPATIAL_CONTRACT_REL
    if contract_path.is_file():
        cdoc = uc.load_json(contract_path)
        for comp in cdoc.get("components") or []:
            if isinstance(comp, dict) and comp.get("semanticId"):
                spatial_ids[str(comp["semanticId"])] = comp

    units = {
        p.stem: p.relative_to(repo_root).as_posix()
        for p in sorted((repo_root / "config/console/units").glob("*.md"))
    } if (repo_root / "config/console/units").is_dir() else {}

    promises = {
        p.stem: p.relative_to(repo_root).as_posix()
        for p in sorted((repo_root / "regression/promises").glob("*.md"))
    } if (repo_root / "regression/promises").is_dir() else {}

    parity_entries: dict[str, dict[str, Any]] = {}
    parity_path = repo_root / "config/upstream/parity.json"
    if parity_path.is_file():
        pdoc = uc.load_json(parity_path)
        for e in pdoc.get("entries") or []:
            if isinstance(e, dict) and e.get("path"):
                parity_entries[str(e["path"])] = e

    strings_xml_rel = None
    for candidate in (
        "core/design-system/src/main/res/values/strings.xml",
        "app/src/main/res/values/strings.xml",
    ):
        if (repo_root / candidate).is_file():
            strings_xml_rel = candidate
            break

    return {
        "ktTexts": kt_texts,
        "testTags": test_tags,
        "symbols": symbols,
        "rStringRefs": r_string_refs,
        "spatialIds": spatial_ids,
        "units": units,
        "promises": promises,
        "parityEntries": parity_entries,
        "stringsXmlRel": strings_xml_rel,
    }


def _present_tag(pico: dict[str, Any], tag: str, *, unit: str | None = None, promise: str | None = None) -> dict[str, Any] | None:
    rel = pico["testTags"].get(tag)
    if not rel:
        return None
    ref: dict[str, Any] = {"file": rel, "testTag": tag}
    if unit and unit in pico["units"]:
        ref["unit"] = pico["units"][unit]
    if promise and promise in pico["promises"]:
        ref["promise"] = pico["promises"][promise]
    return {"status": "present", "downstreamRef": ref}


def _present_symbol(
    pico: dict[str, Any],
    symbol: str,
    *,
    preferred_file: str | None = None,
    unit: str | None = None,
    promise: str | None = None,
) -> dict[str, Any] | None:
    files = pico["symbols"].get(symbol)
    if not files:
        if preferred_file and preferred_file in pico["ktTexts"] and symbol in pico["ktTexts"][preferred_file]:
            rel = preferred_file
        else:
            return None
    else:
        rel = preferred_file if (preferred_file and preferred_file in files) else sorted(files)[0]
    ref: dict[str, Any] = {"file": rel, "symbol": symbol}
    if unit and unit in pico["units"]:
        ref["unit"] = pico["units"][unit]
    if promise and promise in pico["promises"]:
        ref["promise"] = pico["promises"][promise]
    return {"status": "present", "downstreamRef": ref}


def _present_substring(
    pico: dict[str, Any],
    rel_file: str,
    token: str,
    *,
    unit: str | None = None,
    promise: str | None = None,
) -> dict[str, Any] | None:
    txt = pico["ktTexts"].get(rel_file, "")
    if token not in txt:
        return None
    ref: dict[str, Any] = {"file": rel_file, "symbol": token}
    if unit and unit in pico["units"]:
        ref["unit"] = pico["units"][unit]
    if promise and promise in pico["promises"]:
        ref["promise"] = pico["promises"][promise]
    return {"status": "present", "downstreamRef": ref}


def _equivalent(
    repo_root: Path,
    reason: str,
    test_ref: str,
    downstream_ref: dict[str, Any] | None = None,
) -> dict[str, Any]:
    ref_file = test_ref.split("::", 1)[0]
    if not (repo_root / ref_file).is_file():
        return {
            "status": "absent",
            "reason": f"Expected equivalent reference {test_ref} not found in repo.",
            "probeOrUnitRef": TOUR_UNIT_REL,
        }
    out: dict[str, Any] = {
        "status": "equivalent",
        "reason": reason,
        "testRef": test_ref,
    }
    if downstream_ref:
        out["downstreamRef"] = downstream_ref
    return out


def _intentional(reason: str, authority_ref: str) -> dict[str, Any]:
    return {
        "status": "intentional",
        "reason": reason,
        "authorityRef": authority_ref,
    }


def _absent(reason: str, probe_or_unit: str = TOUR_UNIT_REL) -> dict[str, Any]:
    return {
        "status": "absent",
        "reason": reason,
        "probeOrUnitRef": probe_or_unit,
    }


EXACT_A11Y_TAG_MAP: dict[str, tuple[str, str | None, str | None]] = {
    "Navigation-Ornament-tab-environment": ("Tab_${spec.tab.name}", None, None),
    "Navigation-Ornament-tab-files": ("Tab_${spec.tab.name}", None, "library-management"),
    "Navigation-Ornament-tab-settings": ("Tab_${spec.tab.name}", None, "viewing-state"),
    "Navigation-Ornament-tab-streaming": ("Tab_${spec.tab.name}", None, None),
    "Emby-Navigation-Tab": ("Tab_${spec.tab.name}", None, "emby-library"),
    "Jellyfin-Navigation-Tab": ("Tab_${spec.tab.name}", None, None),
    "Plex-Navigation-Tab": ("Tab_${spec.tab.name}", None, None),
    "EnvironmentHome-compact": ("EnvironmentsCompactScreen", None, None),
    "EnvironmentHome-page": ("EnvironmentsGalleryScreen", None, None),
    "EnvironmentCard-card": ("EnvCard_${item.id}", None, None),
    "EnvironmentCard-carousel": ("EnvironmentsGalleryScreen", None, None),
    "EnvironmentCard-default-\\(environment.id)": ("EnvCard_${item.id}", None, None),
    "FileBrowsing-FilesScreen": ("FilesBrowserScreen", None, "library-management"),
    "FileBrowsing-FilesScreen-navBackForward-back": ("FilesBackButton", None, "library-management"),
    "FileBrowsing-FilesScreen-navBackForward-forward": ("FilesForwardButton", None, "library-management"),
    "MediaLibrary-MultiSelect-confirmDelete": ("LibrarySelectionConfirmDelete", "catalog-library-management-confirmed-batch-deletion", "library-management"),
    "MediaLibrary-MultiSelect-count": ("LibrarySelectionCount", "catalog-library-management-confirmed-batch-deletion", "library-management"),
    "MediaLibrary-NewFolder-name": ("NewLibraryFolderField", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-RenameFolder-name": ("RenameLibraryFolderField", "catalog-library-management-folder-naming", "library-management"),
    "Emby-Root": ("MediaServerScreen", "catalog-emby-server-lifecycle-home-poster-and-next-up", "emby-library"),
    "Emby-Home": ("MediaServerScreen", "catalog-emby-server-lifecycle-home-poster-and-next-up", "emby-library"),
    "Emby-Detail-Play": ("DetailPrimaryPlayButton", "catalog-emby-server-lifecycle-episode-resume-and-start-actions", "emby-library"),
    "Emby-Detail-list": ("MediaItemDetailView", "catalog-emby-server-lifecycle-series-season-episode-navigation", "emby-library"),
    "Emby-Detail-\\((viewModel.item?.metadata.id ?? viewModel.itemID).rawValue)": ("MediaItemDetailView", None, "emby-library"),
    "DeveloperStatsOverlay": ("DeveloperStatsHud", None, None),
    "PlayerPanel-DockedPlacement": ("PlayerPanelDockedPlacement", None, "mode-transitions"),
    "PlayerPanel-controls": ("PlaybackControlBar", "catalog-window-spatial-input-window-surface-controls-toggle-and-autohide", "controls-summon"),
    "PlayerPanel-media-information": ("PlayerPanelMediaInformation", None, "format-support"),
    "PlayerPanel-media-information-expanded": ("PlayerPanelMediaInformationExpanded", None, "format-support"),
    "PlayerPanel-precision-timeline": ("PrecisionTimelineBar", None, "controls-summon"),
    "PlayerPanel-immersive-more-menu": ("NativePlaybackOptionsMenu", None, "controls-summon"),
    "WindowPlayback-root": ("PlayerWindowRoot", "catalog-local-media-lifecycle-clean-flat-playback-main-gate", "clean-state-playback"),
    "PlayerUI-window-control-plane": ("PlaybackControlOverlay", "catalog-window-spatial-input-window-surface-controls-toggle-and-autohide", "controls-summon"),
    "PlayerUI-window-playback-surface": ("PlayerWindowRoot", "catalog-window-spatial-input-window-surface-controls-toggle-and-autohide", "controls-summon"),
    "PlayerUI-spatial-state": ("ImmersiveControlsPanel", "catalog-presentation-tour-spatial-controls-summon", "controls-summon"),
    "Settings-SettingsScreen": ("SettingsScreen", "catalog-viewing-state-and-storage-storage-rows-report-and-clear", "viewing-state"),
    "Settings-SettingsScreen-detail": ("SettingsCategory_${category.name}", "catalog-viewing-state-and-storage-storage-rows-report-and-clear", "viewing-state"),
    "Stream-HostSidebar": ("GameStreamingScreen", None, None),
    "Stream-HostRow-\\(host.name)": ("HostRow_${host.id}", None, None),
    "Stream-AppGrid": ("GameStreamingScreen", None, None),
    "Stream-HostDetail": ("GameStreamingScreen", None, None),
}

EXACT_A11Y_SYMBOL_MAP: dict[str, tuple[str, str, str | None, str | None]] = {
    "Settings-mediaLibraryTabs-group": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "TabVisibilityRow", None, None),
    "Settings-mediaLibraryTabs-choice-\\(id)": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "TabVisibilityRow", None, None),
    "Settings-OpenSourceLicenses-row-\\(component.id)": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "OpenSourceLicensesSheet", None, None),
    "Settings-OpenSourceLicenses-\\(component.id)-text": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "OpenSourceLicensesSheet", None, None),
    "Settings-Streaming-requested": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "MoonlightSettingsPane", None, None),
    "Settings-Streaming-negotiated": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "MoonlightSettingsPane", None, None),
    "Settings-action-\\(item.id)": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "StorageSettingsPane", "catalog-viewing-state-and-storage-storage-rows-report-and-clear", "viewing-state"),
    "Settings-menu-\\(item.id)": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "PlaybackSettingsPane", None, None),
    "Settings-toggle-\\(item.id)": ("app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronSettingsScreen.kt", "GeneralSettingsPane", None, None),
    "MediaLibrary-NewFolder-create": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "NewLibraryFolderDialog", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-NewFolder-cancel": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "NewLibraryFolderDialog", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-RenameFolder-confirm": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "RenameLibraryFolderDialog", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-RenameFolder-cancel": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "RenameLibraryFolderDialog", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-MultiSelect-delete": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "RemoveLibraryReferencesDialog", "catalog-library-management-confirmed-batch-deletion", "library-management"),
    "MediaLibrary-MultiSelect-done": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "LibrarySelectionHeader", "catalog-library-management-confirmed-batch-deletion", "library-management"),
    "MediaLibrary-MultiSelect-move": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "ReferenceContextMenu", "catalog-library-management-move-references", "library-management"),
    "MediaLibrary-Manage-newFolder": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "NewLibraryFolderDialog", "catalog-library-management-folder-naming", "library-management"),
    "MediaLibrary-Manage-selectMultiple": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "LibrarySelectionHeader", "catalog-library-management-confirmed-batch-deletion", "library-management"),
    "MediaLibrary-error-dismiss": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "FileBrowsing-Manage-button": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "FileBrowsing-FilesScreen-emptyState": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "FileBrowsing-FilesScreen-itemCount": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", "catalog-library-management-current-folder-search-counts", "library-management"),
    "FileBrowsing-FilesScreen-loadingState": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "FileBrowsing-FilesScreen-noSearchResults": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", "catalog-library-management-current-folder-search-counts", "library-management"),
    "FileBrowsing-FilesScreen-search": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", "catalog-library-management-current-folder-search-counts", "library-management"),
    "FileBrowsing-FilesScreen-search-button": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", "catalog-library-management-current-folder-search-counts", "library-management"),
    "\\(identifierPrefix)-addSMB": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "AddSmbSourceSheet", "catalog-smb-source-lifecycle-smb-browse-shares-and-directories", "remote-source-connection"),
    "\\(identifierPrefix)-addWebDAV": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "AddWebDavSourceSheet", "catalog-webdav-source-lifecycle-webdav-add-source", "remote-source-connection"),
    "\\(identifierPrefix)-source-\\(item.id)": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesSourceSidebar", None, "remote-source-connection"),
    "\\(identifierPrefix)-delete": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "SourceEntryContextMenu", None, "library-management"),
    "\\(identifierPrefix)-refresh": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "\\(identifierPrefix)-category-\\(item.id)": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesBrowserScreen", None, "library-management"),
    "\\(identifierPrefix)-sidebarSelectionActions": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt", "FilesSourceSidebar", None, "library-management"),
    "Emby-Connection-Address": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, "emby-library"),
    "Emby-Connection-Username": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, "emby-library"),
    "Emby-Connection-Password": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, "emby-library"),
    "Emby-Connection-Connect": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, "emby-library"),
    "Emby-Connection-Error": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, "emby-library"),
    "Emby-Detail-About": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "DetailInfoColumn", None, "emby-library"),
    "Emby-Detail-Overview-Expand": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaItemDetailView", None, "emby-library"),
    "Emby-Detail-TechnicalLine": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "DetailMetadataBadge", None, "emby-library"),
    "Emby-Detail-Version": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaItemDetailView", None, "emby-library"),
    "Emby-Library-Sort": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaServerScreen", None, "emby-library"),
    "Emby-Season-Picker": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaItemDetailView", "catalog-emby-server-lifecycle-series-season-episode-navigation", "emby-library"),
    "Emby-Season-\\(season.metadata.id.rawValue)": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaItemDetailView", "catalog-emby-server-lifecycle-series-season-episode-navigation", "emby-library"),
    "Emby-Search-Loading": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaServerScreen", None, "emby-library"),
    "Emby-Search-NoResults": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaServerScreen", None, "emby-library"),
    "Emby-\\(reachabilityPage)-list": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaServerScreen", None, "emby-library"),
    "Emby-Playback-Error": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlaybackIssueView", None, "issue-surface"),
    "Plex-Connection-SignIn": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, None),
    "Plex-Connection-Authorizing": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, None),
    "Plex-Connection-AuthorizationLink": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, None),
    "Plex-Connection-Cancel": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, None),
    "Plex-Connection-Error": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "InlineMediaServerSignInCard", None, None),
    "Plex-Connection-Server-\\(server.id)": ("feature/media-server/src/main/kotlin/com/xiongzhipeng/enchron/mediaserver/MediaServerScreens.kt", "MediaServerScreen", None, None),
    "PlayerPanel-VideoFormat": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", "catalog-presentation-tour-format-application-route", "format-editing"),
    "PlayerUI-VideoFormat": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", "catalog-presentation-tour-format-application-route", "format-editing"),
    "PlayerUI-VideoFormat-apply": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", "catalog-presentation-tour-format-application-route", "format-editing"),
    "PlayerUI-VideoFormat-cancel": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", "catalog-presentation-tour-format-application-route", "format-editing"),
    "\\(identifierPrefix)-apply": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", None, "format-editing"),
    "\\(identifierPrefix)-automatic": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", "catalog-presentation-tour-automatic-source-provenance", "format-editing"),
    "\\(identifierPrefix)-cancel": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", None, "format-editing"),
    "\\(identifierPrefix)-\\(title)-\\(label(option))": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PictureFormatPopupContent", None, "format-editing"),
    "PlayerUI-DockMenu": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "EnvironmentQuickPickerContent", "catalog-presentation-tour-window-docked-round-trip", "mode-transitions"),
    "PlayerUI-DockMenu-default": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "DockEnvironmentRow", "catalog-presentation-tour-window-docked-round-trip", "mode-transitions"),
    "PlayerUI-DockMenu-light": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "DockEnvironmentRow", "catalog-presentation-tour-window-docked-round-trip", "mode-transitions"),
    "PlayerPanel-DockedPlacement-reset": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "DockedPlacementPanel", None, "mode-transitions"),
    "PlayerPanel-menu-audio": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", "catalog-local-media-lifecycle-audio-track-switch-same-session", "track-selection"),
    "PlayerPanel-menu-subtitles": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", "catalog-local-media-lifecycle-subtitle-switch-and-off", "track-selection"),
    "PlayerPanel-menu-speed": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", None, "controls-summon"),
    "PlayerPanel-menu-episodes": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", "catalog-presentation-tour-docked-episode-switch-settles-and-exits", "playback-queue"),
    "PlayerPanel-menu-\\(category)-\\(item.id)": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", None, "track-selection"),
    "PlayerUI-menu-audio": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", "catalog-local-media-lifecycle-audio-track-switch-same-session", "track-selection"),
    "PlayerUI-menu-subtitles": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", "catalog-local-media-lifecycle-subtitle-switch-and-off", "track-selection"),
    "PlayerUI-menu-speed": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", None, "controls-summon"),
    "PlayerUI-menu-episodes": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "NativePlaybackOptionsMenu", None, "playback-queue"),
    "PlayerPanel-menu-dismiss-area": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlaybackControlOverlay", None, "controls-summon"),
    "PlayerPanel-progress": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerPanel-progress-time-bubble": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerPanel-thumb": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerPanel-button-play": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerPanel-button-forward": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerPanel-button-rewind": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "WindowPlaybackBottomDeck", None, "controls-summon"),
    "PlayerUI-InfoBar-button-back": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlayerTopChromeBar", None, "controls-summon"),
    "PlayerUI-window-top-overlay": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlayerTopChromeBar", None, "controls-summon"),
    "PlayerPanel-media-information-overview": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlaybackMediaInfoWell", None, "format-support"),
    "PlayerPanel-media-information-\\(detail.id)": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "ExpandedMediaInformationPanel", None, "format-support"),
    "PlayerPanel-media-information-unmet-\\(capability.id)": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "ExpandedMediaInformationPanel", None, "format-support"),
    "PlayerUI-active-subtitles": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackScreens.kt", "PlayerWindowScreen", "canary-track-embedded-ass-subtitle", "track-selection"),
    "PlayerUI-\\(hostedPlaybackPresentation.rawValue)-playback": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackScreens.kt", "PlayerWindowScreen", "catalog-presentation-tour-initial-presentation-routing", "mode-transitions"),
    "PlayerUI-loading-spinner": ("core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt", "EnchronLoadingRing", None, None),
    "PlayerUI-immersive-loading-spinner": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackScreens.kt", "ImmersiveCinemaStage", None, "mode-transitions"),
    "LoadingSpinner-status": ("core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt", "EnchronLoadingRing", None, None),
    "DesignSystem-PrecisionTimeline-timecode": ("core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt", "PrecisionTimelineBar", None, "controls-summon"),
    "DesignSystem-PrecisionTimeline-zoom": ("core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt", "PrecisionTimelineBar", None, "controls-summon"),
    "DesignSystem-destructiveConfirmation-cancel": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "RemoveLibraryFolderDialog", "catalog-library-management-folder-delete-rehomes-references", "library-management"),
    "DesignSystem-destructiveConfirmation-confirm": ("feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/LibraryPane.kt", "RemoveLibraryFolderDialog", "catalog-library-management-folder-delete-rehomes-references", "library-management"),
    "Stream-AddHost": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "AddMoonlightHostSheet", None, None),
    "Stream-AddHost-error": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "AddMoonlightHostSheet", None, None),
    "Stream-ManualAdd-submitButton": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "AddMoonlightHostSheet", None, None),
    "Stream-EmptyState": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-HostDetail-name": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-HostDetail-error": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-HostDetail-help": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing-PIN": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing-start": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing-status": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing-cancel": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Pairing-error": ("feature/game-streaming/src/main/kotlin/com/xiongzhipeng/enchron/gamestreaming/GameStreamingScreen.kt", "GameStreamingScreen", None, None),
    "Stream-Session-content": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackScreens.kt", "PlayerWindowScreen", None, None),
    "Stream-Session-stats": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlayerDeveloperStatsHud", None, None),
    "Stream-Session-failure": ("feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt", "PlaybackIssueView", None, "issue-surface"),
}

PICO_TAB_MAP: dict[str, str] = {
    "files": "FILES",
    "emby": "EMBY",
    "plex": "PLEX",
    "jellyfin": "JELLYFIN",
    "streaming": "MOONLIGHT",
    "settings": "SETTINGS",
    "environment": "ENVIRONMENTS",
}

PICO_PREF_MAP: dict[str, str] = {
    "resumePolicy": "resumePolicy",
    "playbackEndBehavior": "endBehavior",
    "defaultPlaybackSpeed": "defaultSpeed",
    "playbackShortcutsEnabled": "playbackShortcutsEnabled",
    "holdPlaybackSpeed": "holdPlaybackSpeed",
    "controlsAutoHideSeconds": "autoHideSeconds",
    "developerModeEnabled": "developerOverlayEnabled",
    "surroundingsDimmingEnabled": "lowerAmbientBrightness",
    "mediaLibraryTabs": "showEmbyTab",
    "moonlightEnabled": "moonlightEnabled",
}

PICO_ISSUE_PRESENT_MAP: dict[str, tuple[str, str]] = {
    "serverCertificateChanged": ("ServerCertificateChanged", "catalog-network-resilience-certificate-change-stops-without-trust"),
    "sourceAccessUnavailable": ("SourceUnavailable", "catalog-issue-surface-behavior-source-failure-guidance-matrix"),
    "sourceFileMissing": ("SourceUnavailable", "catalog-issue-surface-behavior-source-failure-guidance-matrix"),
    "sourceAccessDenied": ("SourceUnavailable", "catalog-issue-surface-behavior-source-failure-guidance-matrix"),
    "unsupportedVideoCodec": ("UnsupportedFormat", "catalog-format-coverage-unsupported-codec-guidance"),
    "connectionInterrupted": ("NetworkInterrupted", "catalog-network-resilience-playback-failure-category-matrix"),
    "connectionFailed": ("NetworkInterrupted", "catalog-network-resilience-playback-failure-category-matrix"),
}


def classify_surface(repo_root: Path, entry: dict[str, Any], pico: dict[str, Any]) -> dict[str, Any]:
    anchor = entry.get("sourceAnchor", "")
    ident = str(entry.get("upstreamIdentifier") or "")

    if anchor in ("accessibility-identifier", "ui-test-selector"):
        if ident in EXACT_A11Y_TAG_MAP:
            tag, unit, promise = EXACT_A11Y_TAG_MAP[ident]
            hit = _present_tag(pico, tag, unit=unit, promise=promise)
            if hit:
                return hit

        if ident in EXACT_A11Y_SYMBOL_MAP:
            rel_file, sym, unit, promise = EXACT_A11Y_SYMBOL_MAP[ident]
            hit = _present_substring(pico, rel_file, sym, unit=unit, promise=promise)
            if hit:
                return hit

        if ident.startswith(("AcousticCalibration-", "SampleBufferAcousticCalibration-")):
            return _equivalent(
                repo_root,
                "PICO replaces Apple AudioToolbox mixer-tap acoustic calibration UI with Android AudioTrack DebugAudioPcmMeter and audioOutputProbe.",
                "config/console/units/control-sdr-playback-and-srt.md",
                {"file": "app/src/debug/kotlin/com/xiongzhipeng/enchron/debug/DebugAudioPcmMeter.kt", "symbol": "DebugAudioPcmMeter"},
            )

        if ident in (
            "PlayerUI-application-state",
            "PlayerUI-debug-evidence",
            "PlayerUI-playback-state",
            "PlayerUI-presentation-conversion-diagnostic",
            "Emby-Evidence",
            "Stream-Session-snapshot",
            "DesignSystem-SourcesSidebar-addDebug",
        ):
            return _equivalent(
                repo_root,
                "PICO isolates debug evidence and diagnostic command channels in app/src/debug/ DebugProbeServer rather than hidden production UI accessibility labels.",
                "scripts/rules/verify_debug_boundary.py",
                {"file": "app/src/debug/kotlin/com/xiongzhipeng/enchron/debug/DebugProbeServer.kt", "symbol": "DebugProbeServer"},
            )

        if ident in ("MediaLibrary-Manage-addFiles", "MediaLibrary-Manage-addFolder"):
            return _intentional(
                "PICO replaces the visionOS system document picker import menu with the in-app SAF/directory tree picker declared in parity.json.",
                "config/upstream/parity.json::regression/promises/media-import.md",
            )

        if ident in ("EnvironmentHome-button-minimize", "EnvironmentHome-button-restore"):
            return _intentional(
                "PICO SpatialNavigator manages browse/player container minimize and restore automatically rather than exposing visionOS EnvironmentHome ornament buttons.",
                "docs/EXECUTION_PLAN.md#3.1",
            )

        if ident in (
            "FileBrowsing-CertificateTrust-cancel",
            "FileBrowsing-CertificateTrust-trust",
        ):
            return _absent(
                "ServerTrustPolicy backend exists in :core:media-source, but interactive certificate trust confirmation dialog UI surface is not yet implemented in Compose."
            )

        if ident in (
            "FileBrowsing-CleartextExposure-cancel",
            "FileBrowsing-CleartextExposure-proceed",
        ):
            return _absent(
                "CleartextExposurePolicy backend exists in :core:media-source, but interactive public-internet cleartext confirmation dialog UI surface is not yet implemented in Compose."
            )

        if ident in ("PlayerUI-resumeDecision-primary", "PlayerUI-resumeDecision-secondary"):
            return _absent(
                "ResumePlaybackPolicy preference exists in EnchronAppGraph, but interactive resume-vs-start-over prompt dialog UI surface is not yet implemented in Compose."
            )

        if ident == "PlayerUI-audio-spectrum":
            return _absent(
                "AudioSpectrum DesignTokens exist, but audio-only spectrum visualizer composable surface is not yet implemented in :feature:playback."
            )

        if ident == "LoadingSpinner-reconnect-notice":
            return _absent(
                "Reconnect notice banner inside LoadingSpinner is not yet implemented in EnchronSpatialComponents."
            )

        if ident == "PlayerUI-surface-seek-feedback":
            return _absent(
                "On-surface seek feedback overlay composable is not yet implemented in :feature:playback."
            )

        if ident in ("PlayerUI-requestResolution-spinner",):
            return _absent(
                "Pre-playback request-resolution loading spinner overlay is not yet implemented in EnchronApplication."
            )

        if ident in (
            "Stream-Discovery-empty",
            "Stream-Discovery-list",
            "Stream-Discovery-row-\\(host.instanceName)",
            "Stream-AppCard-remove-\\(application.id.rawValue)",
            "Stream-Session-networkHint",
        ):
            return _absent(
                f"Moonlight surface '{ident}' is not yet exposed in GameStreamingScreen / PlaybackControlsUi."
            )

        if ident in (
            "DesignSystem-numberField-\\(field.id)",
            "DesignSystem-numberField-\\(field.id)-message",
            "\\(accessibilityIdentifier)-clear",
            "\\(identifierPrefix)-primary",
            "\\(identifierPrefix)-secondary",
        ):
            return _equivalent(
                repo_root,
                "PICO Compose Material/Spatial input and confirmation controls use Compose OutlinedTextField and AlertDialog action slots verified by DesignTokens and unit gates.",
                "scripts/rules/verify_design_tokens.py",
                {"file": "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialControls.kt", "symbol": "FilesBackButton"},
            )

        return _absent(f"Upstream accessibilityIdentifier '{ident}' has no verified PICO testTag or composable surface binding yet.")

    if anchor == "route-enum":
        sym = str(entry.get("upstreamSymbol") or "")
        if sym.startswith("NavigationTab."):
            tab_name = sym.split(".", 1)[1]
            pico_tab = PICO_TAB_MAP.get(tab_name)
            if pico_tab:
                hit = _present_substring(pico, "app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronAppGraph.kt", pico_tab)
                if hit:
                    hit["downstreamRef"]["testTag"] = "Tab_${spec.tab.name}"
                    return hit
        if sym.startswith("PlaybackPresentation."):
            pres = sym.split(".", 1)[1].upper()
            hit = _present_substring(
                pico,
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackPresentation.kt",
                pres,
                unit="catalog-presentation-tour-initial-presentation-routing",
                promise="mode-transitions",
            )
            if hit:
                return hit
        return _absent(f"Upstream route '{sym}' not found in PICO navigation or presentation graph.")

    if anchor == "setting-model":
        sym = str(entry.get("upstreamSymbol") or "")
        prop = sym.split(".", 1)[1] if "." in sym else sym
        pico_field = PICO_PREF_MAP.get(prop)
        if pico_field:
            hit = _present_substring(
                pico,
                "app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronAppGraph.kt",
                pico_field,
            )
            if hit:
                return hit
        return _absent(f"Upstream UserPreferences setting '{prop}' not wired in EnchronAppPreferences.")

    if anchor == "error-enum":
        sym = str(entry.get("upstreamSymbol") or "")
        case_name = sym.split(".", 1)[1] if "." in sym else sym
        if case_name in PICO_ISSUE_PRESENT_MAP:
            kt_cls, unit = PICO_ISSUE_PRESENT_MAP[case_name]
            hit = _present_substring(
                pico,
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackDomainState.kt",
                kt_cls,
                unit=unit,
                promise="issue-surface",
            )
            if hit:
                return hit
        if case_name in (
            "mediaOpeningFailed",
            "mediaRequestFailed",
            "playbackFailed",
            "mediaDataCorrupt",
            "rendererRequiresFlush",
            "mediaServicesReset",
            "rendererFailed",
            "capabilityUnavailable",
        ):
            return _equivalent(
                repo_root,
                f"Upstream issue category '{case_name}' is consolidated into PICO's 4-variant PlaybackUserVisibleIssue sealed interface and PlaybackFailureKind contract.",
                "config/console/units/catalog-network-resilience-playback-failure-category-matrix.md",
                {"file": "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackDomainState.kt", "symbol": "PlaybackUserVisibleIssue"},
            )
        return _absent(
            f"Upstream PlaybackUserVisibleIssueCategory.{case_name} does not yet have a dedicated typed surface mapping in PlaybackDomainState.kt."
        )

    if anchor == "gesture-modifier":
        ufile = str(entry.get("upstreamFile") or "")
        stem = Path(ufile).stem
        if stem in ("PlayerView", "ImmersiveSpaceView", "PlaybackSurfaceGestureInput"):
            return _intentional(
                "PICO Spatial viewport taps and ImmersiveCinemaStage attachment actions replace visionOS Device Hub gaze-and-pinch SwiftUI gesture modifiers.",
                "config/upstream/parity.json::regression/facts/input-device-hub-window-pinch-proves-delivery.md",
            )
        if stem in ("PlaybackTimeline", "PlaybackPanel", "DetentedRangeSlider"):
            hit = _present_tag(pico, "PrecisionTimelineBar", promise="controls-summon")
            if hit:
                return hit
        if stem in ("GridCard", "SidebarRow", "AnchoredMenu", "InputComponents", "SettingsComponents", "PlaybackChromeGlassButton", "EnvironmentComponents"):
            return _equivalent(
                repo_root,
                f"PICO Compose clickable/combinedClickable and PICO SpatialHoverEffectGroup/ClipHoverEffect replace visionOS SwiftUI gesture modifiers in {stem}.",
                "scripts/rules/verify_gaze_hover_only.py",
                {"file": "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronGazeHover.kt", "symbol": "EnchronGazeHoverGroup"},
            )
        if stem == "DragRotationModifier":
            return _absent(
                "Panoramic drag-rotation gesture modifier (DragRotationModifier) is not yet wired in SpatialWindowVideoSurface / ImmersiveCinemaStage."
            )
        return _absent(f"Upstream gesture surface from {ufile} has no verified PICO handler.")

    if anchor == "localization-category":
        has_ds_strings = pico["stringsXmlRel"] == "core/design-system/src/main/res/values/strings.xml"
        has_r_refs = len(pico["rStringRefs"]) > 0
        if has_ds_strings and has_r_refs:
            return {
                "status": "present",
                "downstreamRef": {
                    "file": "core/design-system/src/main/res/values/strings.xml",
                    "symbol": "resources",
                },
            }
        return _absent(
            f"8-locale strings.xml catalog exists at {pico['stringsXmlRel'] or 'missing'}, but Compose UI currently has {len(pico['rStringRefs'])} R.string references (Phase 4 Signal 1 migration pending)."
        )

    return _absent("Unclassified upstream surface.")


def extract_surfaces(
    repo_root: Path,
    upstream_root: Path | None = None,
    commit: str | None = None,
    *,
    write: bool = True,
) -> dict[str, Any]:
    up = uc.resolve_upstream_root(upstream_root)
    if up is None:
        raise RuntimeError("Upstream repository not found")
    parity = uc.load_json(repo_root / "config/upstream/parity.json")
    sha = commit or str(parity["upstreamCommit"])

    out_path = repo_root / SURFACES_REL
    existing_overrides: dict[str, dict[str, Any]] = {}
    if out_path.is_file():
        old_doc = uc.load_json(out_path)
        for item in old_doc.get("surfaces") or []:
            if isinstance(item, dict) and item.get("surfaceId") and item.get("manualOverride"):
                existing_overrides[str(item["surfaceId"])] = item

    raw_surfaces = scan_upstream_surfaces(up, sha)
    pico = scan_pico_codebase(repo_root)

    merged: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for raw in sorted(raw_surfaces, key=lambda x: str(x["surfaceId"])):
        sid = str(raw["surfaceId"])
        if sid in seen_ids:
            continue
        seen_ids.add(sid)

        override = existing_overrides.get(sid)
        if override is not None:
            rec = dict(raw)
            for key in ("status", "downstreamRef", "reason", "testRef", "authorityRef", "probeOrUnitRef", "manualOverride"):
                if key in override:
                    rec[key] = override[key]
        else:
            classification = classify_surface(repo_root, raw, pico)
            rec = {**raw, **classification}
        merged.append(rec)

    by_status = {s: 0 for s in sorted(VALID_STATUSES)}
    by_kind = {k: 0 for k in sorted(VALID_KINDS)}
    a11y_count = 0
    ui_test_count = 0
    for item in merged:
        st = str(item.get("status", "absent"))
        kd = str(item.get("kind", "route"))
        if st in by_status:
            by_status[st] += 1
        if kd in by_kind:
            by_kind[kd] += 1
        if item.get("sourceAnchor") == "accessibility-identifier":
            a11y_count += 1
        if item.get("uiTestAnchored"):
            ui_test_count += 1

    payload: dict[str, Any] = {
        "schema": SCHEMA,
        "upstreamCommit": sha,
        "spatialContractRef": SPATIAL_CONTRACT_REL,
        "tourUnitRef": TOUR_UNIT_REL,
        "summary": {
            "total": len(merged),
            "byStatus": by_status,
            "byKind": by_kind,
            "upstreamAccessibilityIdentifiers": a11y_count,
            "uiTestAnchored": ui_test_count,
        },
        "surfaces": merged,
    }
    if write:
        uc.write_json(out_path, payload)
    return payload


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_extract_surfaces")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--commit", default=None)
    parser.add_argument("--no-write", action="store_true")
    args = parser.parse_args(argv)

    doc = extract_surfaces(
        args.repo_root.resolve(),
        args.upstream_root,
        args.commit,
        write=not args.no_write,
    )
    summary = doc["summary"]
    bs = summary["byStatus"]
    print(
        f"Extracted {summary['total']} surfaces at {doc['upstreamCommit'][:8]} "
        f"(a11y={summary['upstreamAccessibilityIdentifiers']}, uiTestAnchored={summary['uiTestAnchored']}): "
        f"present={bs['present']} equivalent={bs['equivalent']} absent={bs['absent']} intentional={bs['intentional']}"
    )
    for kind, count in sorted(summary["byKind"].items()):
        print(f"  kind={kind:18} count={count}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
