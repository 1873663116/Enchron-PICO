#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
RATCHET_REL = "config/upstream/ratchet.json"
ORACLE_DIR_REL = "config/upstream/test-oracle"
SURFACES_REL = "config/upstream/surfaces.json"


def verify_ratchet(repo_root: Path) -> list[str]:
    violations: list[str] = []
    ratchet_path = repo_root / RATCHET_REL
    if not ratchet_path.is_file():
        return [f"missing-ratchet-manifest: {RATCHET_REL}"]

    try:
        ratchet: dict[str, Any] = json.loads(ratchet_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-ratchet-json: {exc}"]

    if ratchet.get("schema") != "enchron-pico.upstream-ratchet@1":
        violations.append(f"invalid-ratchet-schema: {ratchet.get('schema')!r}")

    max_gaps: dict[str, int] = ratchet.get("maxGapOpenBySuite") or {}
    max_na: dict[str, int] = ratchet.get("maxDeferredOrNaByCategory") or {}

    oracle_dir = repo_root / ORACLE_DIR_REL
    na_counts: dict[str, int] = {k: 0 for k in max_na}
    if oracle_dir.is_dir():
        for shard in sorted(oracle_dir.glob("*.json")):
            try:
                doc = json.loads(shard.read_text(encoding="utf-8"))
            except Exception:
                continue
            suite = str(doc.get("suite") or shard.stem)
            gap_open = 0
            for item in doc.get("tests", []) or []:
                if not isinstance(item, dict):
                    continue
                st = item.get("status")
                if st == "gap-open":
                    gap_open += 1
                elif st == "deferred-or-na":
                    cat = str(item.get("naCategory") or "apple-framework")
                    na_counts[cat] = na_counts.get(cat, 0) + 1
            limit = max_gaps.get(suite)
            if limit is None:
                violations.append(f"ratchet-missing-suite-cap: {suite}")
            elif gap_open > int(limit):
                violations.append(f"ratchet-gap-open-exceeded: {suite} actual={gap_open} max={limit}")

    for cat, count in sorted(na_counts.items()):
        limit = max_na.get(cat, 0)
        if count > int(limit):
            violations.append(
                f"ratchet-deferred-or-na-exceeded: category={cat} actual={count} max={limit}"
            )

    surfaces_path = repo_root / SURFACES_REL
    if surfaces_path.is_file():
        try:
            sdoc = json.loads(surfaces_path.read_text(encoding="utf-8"))
            absent = sum(
                1 for item in (sdoc.get("surfaces") or []) if isinstance(item, dict) and item.get("status") == "absent"
            )
            max_absent = int(ratchet.get("maxAbsentSurfaces", 0))
            if absent > max_absent:
                violations.append(f"ratchet-absent-surfaces-exceeded: actual={absent} max={max_absent}")
        except Exception as exc:
            violations.append(f"invalid-surfaces-json: {exc}")

    rules_dir = repo_root / "scripts/rules"
    if str(rules_dir) not in sys.path:
        sys.path.insert(0, str(rules_dir))
    import verify_localization_coverage as vlc

    if hasattr(vlc, "measure_usage_metrics"):
        metrics = vlc.measure_usage_metrics(repo_root)
        unused = int(metrics.get("unusedKeys", 0))
        hardcoded = int(metrics.get("hardcodedLiterals", 0))
        max_unused = int(ratchet.get("maxUnusedLocalizationKeys", 0))
        max_hardcoded = int(ratchet.get("maxHardcodedUiStringLiterals", 0))
        if unused > max_unused:
            violations.append(f"ratchet-unused-l10n-exceeded: actual={unused} max={max_unused}")
        if hardcoded > max_hardcoded:
            violations.append(f"ratchet-hardcoded-ui-strings-exceeded: actual={hardcoded} max={max_hardcoded}")

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_ratchet")
    parser.add_argument("repo_root_pos", nargs="?", default=None)
    parser.add_argument("--repo-root", type=Path, default=None)
    args = parser.parse_args(argv)

    if args.repo_root is not None:
        repo_root = args.repo_root.resolve()
    elif args.repo_root_pos is not None:
        repo_root = Path(args.repo_root_pos).resolve()
    else:
        repo_root = REPOSITORY_ROOT

    violations = verify_ratchet(repo_root)
    if violations:
        print("Upstream ratchet verification failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_upstream_ratchet")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
