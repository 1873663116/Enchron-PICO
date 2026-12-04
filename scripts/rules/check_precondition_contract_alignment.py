#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)
VALID_ROLES = frozenset({"setup", "product-behavior", "evidence", "diagnostic-bypass"})


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    for p in sorted((repo_root / "regression/operations").glob("*.md")):
        d = json.loads(FM_RE.match(p.read_text(encoding="utf-8")).group(1))
        role = d.get("role")
        if role not in VALID_ROLES:
            violations.append(f"{p.name}: invalid operation role {role!r}")
        loc = d.get("implementation", {}).get("locator", "")
        if not isinstance(loc, str) or not loc.startswith("scripts/verification/"):
            violations.append(f"{p.name}: implementation locator outside scripts/verification/: {loc!r}")
        elif not (repo_root / loc).is_file():
            violations.append(f"{p.name}: missing implementation file {loc}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Precondition contract alignment check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS check_precondition_contract_alignment")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
