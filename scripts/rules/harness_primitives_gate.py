#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST_PATH = REPOSITORY_ROOT / "config/harness_primitives_allowlist.json"

FORBIDDEN_PATTERNS = (
    ("subprocess", re.compile(r"\bsubprocess\b")),
    ("timeout=", re.compile(r"\btimeout\s*=")),
    ("time.sleep", re.compile(r"\btime\.sleep\b")),
    ("time.monotonic", re.compile(r"\btime\.monotonic\b")),
    ("adb", re.compile(r"""["']adb["']""")),
    ("pico-cli", re.compile(r"""["']pico-cli["']""")),
)

SCAN_ROOTS = (
    "scripts/verification",
    "scripts/regression",
    "scripts/console",
)

EXEMPT_PREFIXES = (
    "scripts/verification/harness/",
)

EXEMPT_FILES = frozenset(
    {
        "scripts/console/transport.py",
    }
)


def load_allowlist(repo_root: Path) -> set[str]:
    path = repo_root / "config/harness_primitives_allowlist.json"
    if not path.is_file():
        return set()
    data = json.loads(path.read_text(encoding="utf-8"))
    entries = data.get("allowed", [])
    return {str(item) for item in entries}


def check_repository(repo_root: Path) -> list[str]:
    allowlist = load_allowlist(repo_root)
    violations: list[str] = []
    for root_rel in SCAN_ROOTS:
        root_dir = repo_root / root_rel
        if not root_dir.is_dir():
            continue
        for py in sorted(root_dir.rglob("*.py")):
            if "__pycache__" in py.parts:
                continue
            rel = py.relative_to(repo_root).as_posix()
            if rel in EXEMPT_FILES or rel in allowlist or any(rel.startswith(p) for p in EXEMPT_PREFIXES):
                continue
            if "/tests/" in rel:
                continue
            text = py.read_text(encoding="utf-8", errors="ignore")
            for lineno, line in enumerate(text.splitlines(), 1):
                for name, pat in FORBIDDEN_PATTERNS:
                    if pat.search(line):
                        violations.append(f"{rel}:{lineno}: forbidden primitive '{name}'")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Harness primitives gate failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS harness_primitives_gate")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
