#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)


def _fm(path: Path) -> dict:
    m = FM_RE.match(path.read_text(encoding="utf-8"))
    if not m:
        raise ValueError(f"missing front matter in {path}")
    return json.loads(m.group(1))


def _collect_fact_refs(obj, out: set[str]) -> None:
    if isinstance(obj, dict):
        if "fact" in obj and isinstance(obj["fact"], str):
            out.add(obj["fact"])
        for v in obj.values():
            _collect_fact_refs(v, out)
    elif isinstance(obj, list):
        for item in obj:
            _collect_fact_refs(item, out)


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    facts_dir = repo_root / "regression/facts"
    if not facts_dir.is_dir():
        return ["missing-facts-dir: regression/facts"]
    declared_facts: set[str] = set()
    for p in sorted(facts_dir.glob("*.md")):
        d = _fm(p)
        fid = d.get("id")
        if not isinstance(fid, str) or not fid.startswith("fact:"):
            violations.append(f"{p.name}: invalid fact id {fid!r}")
            continue
        declared_facts.add(fid)
        if not d.get("valueType") and "value" not in d:
            violations.append(f"{p.name}: fact {fid} missing value or valueType")

    referenced: set[str] = set()
    for sfile in sorted((repo_root / "regression/journeys").glob("*/scenarios/*.md")):
        d = _fm(sfile)
        _collect_fact_refs(d.get("applicability"), referenced)

    for ref in sorted(referenced - declared_facts):
        violations.append(f"undeclared-fact-ref: {ref}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Fact provenance check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_regression_fact_provenance")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
