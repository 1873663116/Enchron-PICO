#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)
FORBIDDEN_KEYS = frozenset({"obligations", "promiseRefs", "success", "oracles", "rubrics"})


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    for p in sorted((repo_root / "regression/preparations").glob("*.md")):
        d = json.loads(FM_RE.match(p.read_text(encoding="utf-8")).group(1))
        for key in sorted(FORBIDDEN_KEYS):
            if key in d and d[key]:
                violations.append(f"{p.name}: preparation must not declare judgement key '{key}'")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Preparation no-judgement check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS check_preparation_no_judgement")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
