#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCAN_ROOTS = ("app/src", "core", "feature", "scene")
SUFFIXES = {".kt", ".c", ".h", ".cpp"}
EXCLUDED_PARTS = {"vendor", "prebuilt", "build", ".cxx"}

LINE_COMMENT = re.compile(r"//")
BLOCK_COMMENT = re.compile(r"/\*")


def strip_strings(line: str) -> str:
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


def main() -> int:
    violations: list[str] = []
    for root_name in SCAN_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path.suffix not in SUFFIXES:
                continue
            rel = path.relative_to(REPO_ROOT)
            if EXCLUDED_PARTS.intersection(rel.parts):
                continue
            for lineno, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
                cleaned = strip_strings(raw)
                if LINE_COMMENT.search(cleaned) or BLOCK_COMMENT.search(cleaned):
                    violations.append(f"{rel}:{lineno}: comment found in product source")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_zero_product_comments")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
