#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PRODUCT_ROOTS = ("app/src/main", "core", "feature", "scene")
ALLOWED_HOVER_AUTHORITY = Path(
    "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronGazeHover.kt"
)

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


def check_text(rel_path: Path, text: str) -> list[str]:
    violations: list[str] = []
    is_authority = rel_path == ALLOWED_HOVER_AUTHORITY
    for lineno, line in enumerate(text.splitlines(), 1):
        for kind, pat in FORBIDDEN_NON_GAZE_PATTERNS:
            if pat.search(line):
                violations.append(
                    f"{rel_path}:{lineno}: forbidden non-gaze hover API ({kind}); use EnchronGazeHover primitives"
                )
        if not is_authority:
            for kind, pat in WHITELISTED_SDK_HOVER_PATTERNS:
                if pat.search(line):
                    violations.append(
                        f"{rel_path}:{lineno}: direct hover SDK usage ({kind}) outside {ALLOWED_HOVER_AUTHORITY}"
                    )
    return violations


def main() -> int:
    violations: list[str] = []
    for root_name in PRODUCT_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for path in sorted(root.rglob("*.kt")):
            rel = path.relative_to(REPO_ROOT)
            if "test" in rel.parts or "androidTest" in rel.parts or "debug" in rel.parts:
                continue
            violations.extend(check_text(rel, path.read_text(encoding="utf-8")))
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_gaze_hover_only")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
