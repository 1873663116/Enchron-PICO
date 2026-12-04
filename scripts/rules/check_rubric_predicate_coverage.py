#!/usr/bin/env python3
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from regression.rubric_compiler import compile_criteria

FM_RE = re.compile(r"^---\n(.*?)\n---", re.S)


def measure_coverage(repo_root: Path) -> dict[str, int]:
    rubrics_dir = repo_root / "regression/rubrics"
    total_criteria = 0
    compiled_criteria = 0
    rubric_count = 0
    for p in sorted(rubrics_dir.glob("*.md")):
        d = json.loads(FM_RE.match(p.read_text(encoding="utf-8")).group(1))
        rubric_count += 1
        criteria = d.get("criteria", [])
        total_criteria += len(criteria)
        compiled, _ = compile_criteria(criteria)
        compiled_criteria += len(compiled)
    return {
        "rubrics": rubric_count,
        "totalCriteria": total_criteria,
        "compiledPredicates": compiled_criteria,
    }


def check_repository(repo_root: Path) -> list[str]:
    baseline_path = repo_root / "config/rubric_predicate_baseline.json"
    if not baseline_path.is_file():
        return ["missing-baseline: config/rubric_predicate_baseline.json"]
    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    measured = measure_coverage(repo_root)
    floor = int(baseline.get("minimumCompiledPredicates", 0))
    if measured["compiledPredicates"] < floor:
        return [
            f"rubric-predicate-regression: compiled={measured['compiledPredicates']} < baseline={floor}"
        ]
    return []


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Rubric predicate coverage check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    measured = measure_coverage(repo_root)
    print(
        f"PASS check_rubric_predicate_coverage ({measured['compiledPredicates']}/{measured['totalCriteria']} across {measured['rubrics']} rubrics)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
