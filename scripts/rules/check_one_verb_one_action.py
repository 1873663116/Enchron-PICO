#!/usr/bin/env python3
from __future__ import annotations

import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    console_dir = repo_root / "scripts/console"
    if str(console_dir) not in sys.path:
        sys.path.insert(0, str(console_dir))
    import vocab

    seen_schemas: dict[str, str] = {}
    for name, verb in sorted(vocab.VERBS.items()):
        if not verb.name or verb.name != name:
            violations.append(f"mismatched-verb-name: {name}")
        if verb.budget_ms <= 0:
            violations.append(f"invalid-budget: {name}")
        for key, vals in verb.choices.items():
            if len(vals) != len(set(vals)):
                violations.append(f"duplicate-choice: {name}.{key}")
        if verb.evidence and verb.schema:
            seen_schemas.setdefault(verb.schema, name)
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("One-verb-one-action check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS check_one_verb_one_action")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
