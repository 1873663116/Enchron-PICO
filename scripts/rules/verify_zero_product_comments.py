#!/usr/bin/env python3
from __future__ import annotations

import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCAN_ROOTS = ("app/src", "core", "feature", "scene")
SUFFIXES = {".kt", ".c", ".h", ".cpp"}
_SUFFIXES_TUPLE = (".kt", ".c", ".h", ".cpp")
EXCLUDED_PARTS = {"vendor", "prebuilt", "build", ".cxx"}

LINE_COMMENT = re.compile(r"//")
BLOCK_COMMENT = re.compile(r"/\*")


def strip_strings(line: str) -> str:
    if '"' not in line:
        return line
    out = []
    in_str = False
    esc = False
    for ch in line:
        if esc:
            esc = False
            continue
        if ch == "\\" and in_str:
            esc = True
            continue
        if ch == '"':
            in_str = not in_str
            out.append('"')
            continue
        if not in_str:
            out.append(ch)
    return "".join(out)


def _collect_source_files(root: Path) -> list[str]:
    found: list[str] = []
    stack = [str(root)]
    while stack:
        current = stack.pop()
        with os.scandir(current) as it:
            for entry in it:
                name = entry.name
                if entry.is_dir(follow_symlinks=True):
                    if name not in EXCLUDED_PARTS:
                        stack.append(entry.path)
                elif entry.is_file(follow_symlinks=True) and name.endswith(_SUFFIXES_TUPLE):
                    found.append(entry.path)
    found.sort()
    return found


def main() -> int:
    violations: list[str] = []
    repo_root_str = str(REPO_ROOT)
    prefix_len = len(repo_root_str) + 1
    for root_name in SCAN_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for full_path in _collect_source_files(root):
            with open(full_path, "r", encoding="utf-8") as fh:
                text = fh.read()
            if "//" not in text and "/*" not in text:
                continue
            rel = full_path[prefix_len:]
            for lineno, raw in enumerate(text.splitlines(), 1):
                if "//" not in raw and "/*" not in raw:
                    continue
                cleaned = strip_strings(raw)
                if "//" in cleaned or "/*" in cleaned:
                    violations.append(f"{rel}:{lineno}: comment found in product source")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_zero_product_comments")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
