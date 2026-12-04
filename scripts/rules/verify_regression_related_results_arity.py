#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)
RESULT_REF_RE = re.compile(r"^result://([^/]+)/([^/]+)$")


def _fm(path: Path) -> dict:
    return json.loads(FM_RE.match(path.read_text(encoding="utf-8")).group(1))


def _iter_strings(obj):
    if isinstance(obj, str):
        yield obj
    elif isinstance(obj, dict):
        for v in obj.values():
            yield from _iter_strings(v)
    elif isinstance(obj, list):
        for item in obj:
            yield from _iter_strings(item)


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    targets = list(sorted((repo_root / "regression/journeys").glob("*/scenarios/*.md")))
    targets.extend(sorted((repo_root / "regression/preparations").glob("*.md")))
    for path in targets:
        d = _fm(path)
        seen_calls: set[str] = set()
        for call in d.get("operations", []):
            cid = call.get("callId", "")
            for s in _iter_strings(call.get("arguments", {})):
                if s.startswith("result://"):
                    m = RESULT_REF_RE.match(s)
                    if not m:
                        violations.append(f"{d.get('id')}:{cid}: malformed result reference {s!r}")
                    elif m.group(1) not in seen_calls:
                        violations.append(f"{d.get('id')}:{cid}: forward or missing result reference {s!r}")
            seen_calls.add(cid)
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Related results arity check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_regression_related_results_arity")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
