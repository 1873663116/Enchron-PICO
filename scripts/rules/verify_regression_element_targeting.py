#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)
TARGETING_OPS = frozenset({"operation:accessibility.activate@2", "operation:accessibility.type@2"})
TARGET_KEYS = frozenset({"identifier", "identifiers", "label", "labels", "text", "node"})


def _fm(path: Path) -> dict:
    return json.loads(FM_RE.match(path.read_text(encoding="utf-8")).group(1))


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    for sfile in sorted((repo_root / "regression/journeys").glob("*/scenarios/*.md")):
        d = _fm(sfile)
        for call in d.get("operations", []):
            if call.get("operation") not in TARGETING_OPS:
                continue
            args = call.get("arguments", {})
            if not any(args.get(k) for k in TARGET_KEYS):
                violations.append(f"{d['id']}:{call.get('callId')}: {call.get('operation')} missing element target")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Element targeting check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_regression_element_targeting")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
