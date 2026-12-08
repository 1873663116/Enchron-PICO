#!/usr/bin/env python3
from __future__ import annotations

import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PRODUCT_UI_ROOTS = ("app/src/main", "feature")
EXCLUDED_DIRS = frozenset({"test", "androidTest", "build", ".gradle", ".cxx"})
RAW_PATTERNS = (
    ("raw_dp", re.compile(r"(?<![A-Za-z0-9_.])\d+(?:\.\d+)?\.dp\b")),
    ("raw_sp", re.compile(r"(?<![A-Za-z0-9_.])\d+(?:\.\d+)?\.sp\b")),
    ("raw_color", re.compile(r"\bColor\s*\(")),
    ("raw_rounded_shape", re.compile(r"\bRoundedCornerShape\s*\(")),
)
COMBINED_RAW_PATTERN = re.compile(
    r"(?<![A-Za-z0-9_.])\d+(?:\.\d+)?\.(?:dp|sp)\b|\b(?:Color|RoundedCornerShape)\s*\("
)
_RAW_HINTS = (
    (".dp", "raw_dp", RAW_PATTERNS[0][1]),
    (".sp", "raw_sp", RAW_PATTERNS[1][1]),
    ("Color", "raw_color", RAW_PATTERNS[2][1]),
    ("RoundedCornerShape", "raw_rounded_shape", RAW_PATTERNS[3][1]),
)


def _may_contain_raw_token(text: str) -> bool:
    return ".dp" in text or ".sp" in text or "Color" in text or "RoundedCornerShape" in text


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
    for root_name in PRODUCT_UI_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for full_path in _collect_kt_files(root):
            with open(full_path, "r", encoding="utf-8") as fh:
                text = fh.read()
            if not _may_contain_raw_token(text):
                continue
            active = [(hint, kind, pat) for hint, kind, pat in _RAW_HINTS if hint in text and pat.search(text) is not None]
            if not active:
                continue
            rel = full_path[prefix_len:]
            for lineno, line in enumerate(text.splitlines(), 1):
                for hint, kind, pat in active:
                    if hint in line and pat.search(line):
                        violations.append(f"{rel}:{lineno}: {kind} outside :core:design-system")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_design_tokens")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
