#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)


def _fm(path: Path) -> dict:
    return json.loads(FM_RE.match(path.read_text(encoding="utf-8")).group(1))


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    ops: dict[str, set[str]] = {}
    for p in sorted((repo_root / "regression/operations").glob("*.md")):
        d = _fm(p)
        ev = d.get("producesEvidence") or d.get("evidenceTypes") or []
        if isinstance(ev, list):
            types = {e["evidenceType"] if isinstance(e, dict) else str(e) for e in ev}
        else:
            types = set()
        ops[d["id"]] = types

    oracles: dict[str, set[str]] = {}
    for p in sorted((repo_root / "regression/oracles").glob("*.md")):
        d = _fm(p)
        acc = d.get("acceptedEvidenceTypes") or d.get("evidenceTypes") or []
        if isinstance(acc, list):
            oracles[d["id"]] = {str(x) for x in acc}
        else:
            oracles[d["id"]] = set()

    for sfile in sorted((repo_root / "regression/journeys").glob("*/scenarios/*.md")):
        d = _fm(sfile)
        call_ops = {c["callId"]: c["operation"] for c in d.get("operations", [])}
        for ob in d.get("obligations", []):
            cid = ob.get("producedByCall")
            oid = ob.get("oracle")
            ev_type = ob.get("evidenceType")
            if cid not in call_ops:
                violations.append(f"{d['id']}: obligation {ob.get('id')} references missing call {cid}")
                continue
            op_id = call_ops[cid]
            if op_id not in ops:
                violations.append(f"{d['id']}: unknown operation {op_id}")
            if oid not in oracles:
                violations.append(f"{d['id']}: unknown oracle {oid}")
            elif oracles[oid] and ev_type not in oracles[oid]:
                violations.append(f"{d['id']}: oracle {oid} does not accept {ev_type}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Oracle producers check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_regression_oracle_producers")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
