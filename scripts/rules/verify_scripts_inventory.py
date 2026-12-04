#!/usr/bin/env python3
from __future__ import annotations

import ast
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
RULE_PREFIXES = ("verify_", "check_", "harness_", "merge_", "prune_", "test_")


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    rules_dir = repo_root / "scripts/rules"
    for py in sorted(rules_dir.glob("*.py")):
        if not py.name.startswith(RULE_PREFIXES):
            violations.append(f"uncategorized-rule-script: scripts/rules/{py.name}")
        try:
            ast.parse(py.read_text(encoding="utf-8"), filename=str(py))
        except SyntaxError as exc:
            violations.append(f"syntax-error: scripts/rules/{py.name}: {exc}")
    tests_dir = rules_dir / "tests"
    if tests_dir.is_dir():
        for py in sorted(tests_dir.glob("*.py")):
            if not py.name.startswith("test_"):
                violations.append(f"misnamed-test-file: scripts/rules/tests/{py.name}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Scripts inventory verification failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_scripts_inventory")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
