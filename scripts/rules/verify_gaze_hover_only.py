#!/usr/bin/env python3
from __future__ import annotations

import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PRODUCT_ROOTS = ("app/src/main", "core", "feature", "scene")
EXCLUDED_DIRS = frozenset({"test", "androidTest", "debug", "build", ".gradle", ".cxx"})
ALLOWED_HOVER_AUTHORITY = Path(
    "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronGazeHover.kt"
)
_ALLOWED_HOVER_AUTHORITY_STR = ALLOWED_HOVER_AUTHORITY.as_posix()

FORBIDDEN_NON_GAZE_PATTERNS = (
    ("compose_hoverable_import", re.compile(r"\bandroidx\.compose\.foundation\.hoverable\b")),
    ("compose_hoverable_call", re.compile(r"\.hoverable\s*\(")),
    ("collect_is_hovered", re.compile(r"\bcollectIsHoveredAsState\b")),
    ("hover_interaction", re.compile(r"\bHoverInteraction\b")),
    ("pointer_event_enter", re.compile(r"\bPointerEventType\.Enter\b")),
    ("pointer_event_exit", re.compile(r"\bPointerEventType\.Exit\b")),
    ("pointer_hover_icon", re.compile(r"\bpointerHoverIcon\b")),
    ("motion_event_hover", re.compile(r"\bACTION_HOVER_(?:ENTER|EXIT|MOVE)\b")),
    ("view_hover_listener", re.compile(r"\bsetOnHoverListener\b")),
    ("pointer_hovered_state", re.compile(r"\bpointerHovered\b")),
)

WHITELISTED_SDK_HOVER_PATTERNS = (
    ("direct_pico_hover_import", re.compile(r"\bcom\.pico\.spatial\.ui\.foundation\.hover\b")),
    ("direct_spatial_hover_effect", re.compile(r"\.spatialHoverEffect(?:Group)?\s*(?:\(|\{)")),
    ("direct_disable_spatial_hover", re.compile(r"\.disableSpatialHoverEffect\s*\(")),
    ("direct_hover_group_symbol", re.compile(r"\bSpatialHoverEffectGroup\b")),
)

COMBINED_FORBIDDEN_PATTERN = re.compile(
    "|".join(f"(?:{pat.pattern})" for _, pat in FORBIDDEN_NON_GAZE_PATTERNS)
)
COMBINED_WHITELISTED_PATTERN = re.compile(
    "|".join(f"(?:{pat.pattern})" for _, pat in WHITELISTED_SDK_HOVER_PATTERNS)
)


def _may_contain_hover_api(text: str) -> bool:
    return (
        "hover" in text
        or "Hover" in text
        or "HOVER" in text
        or "PointerEventType" in text
    )


def check_text(rel_path: Path, text: str) -> list[str]:
    if not _may_contain_hover_api(text):
        return []
    is_authority = rel_path == ALLOWED_HOVER_AUTHORITY
    has_forbidden = COMBINED_FORBIDDEN_PATTERN.search(text) is not None
    has_whitelisted = (not is_authority) and (COMBINED_WHITELISTED_PATTERN.search(text) is not None)
    if not has_forbidden and not has_whitelisted:
        return []
    violations: list[str] = []
    for lineno, line in enumerate(text.splitlines(), 1):
        if not _may_contain_hover_api(line):
            continue
        if has_forbidden:
            for kind, pat in FORBIDDEN_NON_GAZE_PATTERNS:
                if pat.search(line):
                    violations.append(
                        f"{rel_path}:{lineno}: forbidden non-gaze hover API ({kind}); use EnchronGazeHover primitives"
                    )
        if has_whitelisted:
            for kind, pat in WHITELISTED_SDK_HOVER_PATTERNS:
                if pat.search(line):
                    violations.append(
                        f"{rel_path}:{lineno}: direct hover SDK usage ({kind}) outside {ALLOWED_HOVER_AUTHORITY}"
                    )
    return violations


def _collect_kt_files(root: Path) -> list[str]:
    found: list[str] = []
    stack = [str(root)]
    while stack:
        current = stack.pop()
        with os.scandir(current) as it:
            for entry in it:
                name = entry.name
                if entry.is_dir(follow_symlinks=True):
                    if name not in EXCLUDED_DIRS:
                        stack.append(entry.path)
                elif entry.is_file(follow_symlinks=True) and name.endswith(".kt"):
                    found.append(entry.path)
    found.sort()
    return found


def main() -> int:
    violations: list[str] = []
    prefix_len = len(str(REPO_ROOT)) + 1
    for root_name in PRODUCT_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for full_path in _collect_kt_files(root):
            with open(full_path, "r", encoding="utf-8") as fh:
                text = fh.read()
            if not _may_contain_hover_api(text):
                continue
            rel_str = full_path[prefix_len:]
            violations.extend(check_text(Path(rel_str), text))
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_gaze_hover_only")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
