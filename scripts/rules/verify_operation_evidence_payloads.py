#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    verif_dir = repo_root / "scripts/verification"
    scripts_dir = repo_root / "scripts"
    for p in (scripts_dir, verif_dir):
        if str(p) not in sys.path:
            sys.path.insert(0, str(p))
    import regression_operation_adapter as adapter

    declared = set()
    for p in sorted((repo_root / "regression/operations").glob("*.md")):
        d = json.loads(FM_RE.match(p.read_text(encoding="utf-8")).group(1))
        declared.add(d["id"])
    implemented = set(adapter.SUPPORTED_OPERATIONS)
    for missing in sorted(declared - implemented):
        violations.append(f"unimplemented-operation: {missing}")
    for extra in sorted(implemented - declared):
        violations.append(f"orphan-adapter-operation: {extra}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Operation evidence payloads check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_operation_evidence_payloads")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
