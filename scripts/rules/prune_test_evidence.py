#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import shutil
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_KEEP_RUNS = 10


def plan_prune(evidence_root: Path, keep_runs: int = DEFAULT_KEEP_RUNS) -> dict[str, object]:
    e2e_root = evidence_root / "e2e"
    if not e2e_root.is_dir():
        return {"kept": [], "pruned": [], "reclaimedBytes": 0}
    runs = sorted(
        (p for p in e2e_root.iterdir() if p.is_dir()),
        key=lambda p: p.name,
    )
    if len(runs) <= keep_runs:
        return {"kept": [p.name for p in runs], "pruned": [], "reclaimedBytes": 0}
    to_prune = runs[: len(runs) - keep_runs]
    to_keep = runs[len(runs) - keep_runs :]
    reclaimed = 0
    for run_dir in to_prune:
        for item in run_dir.rglob("*"):
            if item.is_file():
                reclaimed += item.stat().st_size
    return {
        "kept": [p.name for p in to_keep],
        "pruned": [p.name for p in to_prune],
        "reclaimedBytes": reclaimed,
    }


def apply_prune(evidence_root: Path, keep_runs: int = DEFAULT_KEEP_RUNS) -> dict[str, object]:
    plan = plan_prune(evidence_root, keep_runs)
    e2e_root = evidence_root / "e2e"
    for name in plan["pruned"]:
        shutil.rmtree(e2e_root / str(name))
    return plan


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="prune_test_evidence")
    parser.add_argument("--evidence-root", type=Path, default=REPOSITORY_ROOT / "TestEvidence")
    parser.add_argument("--keep", type=int, default=DEFAULT_KEEP_RUNS)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args(argv)
    if args.keep < 1:
        print("keep must be >= 1", file=sys.stderr)
        return 2
    result = apply_prune(args.evidence_root, args.keep) if args.apply else plan_prune(args.evidence_root, args.keep)
    result["applied"] = bool(args.apply)
    print(json.dumps(result, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
