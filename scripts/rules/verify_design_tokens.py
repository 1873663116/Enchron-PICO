#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PRODUCT_UI_ROOTS = ("app/src/main", "feature")
RAW_PATTERNS = (
    ("raw_dp", re.compile(r"(?<![A-Za-z0-9_.])\d+(?:\.\d+)?\.dp\b")),
    ("raw_sp", re.compile(r"(?<![A-Za-z0-9_.])\d+(?:\.\d+)?\.sp\b")),
    ("raw_color", re.compile(r"\bColor\s*\(")),
    ("raw_rounded_shape", re.compile(r"\bRoundedCornerShape\s*\(")),
)


def main() -> int:
    violations: list[str] = []
    for root_name in PRODUCT_UI_ROOTS:
        root = REPO_ROOT / root_name
        if not root.exists():
            continue
        for path in sorted(root.rglob("*.kt")):
            rel = path.relative_to(REPO_ROOT)
            if "test" in rel.parts or "androidTest" in rel.parts:
                continue
            for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
                for kind, pat in RAW_PATTERNS:
                    if pat.search(line):
                        violations.append(f"{rel}:{lineno}: {kind} outside :core:design-system")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_design_tokens")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
