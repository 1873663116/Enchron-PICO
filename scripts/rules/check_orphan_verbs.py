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

    engine_text = (console_dir / "engine.py").read_text(encoding="utf-8")
    compile_text = (console_dir / "compile.py").read_text(encoding="utf-8")
    catalog_text = (console_dir / "catalog_units.py").read_text(encoding="utf-8")
    combined = engine_text + "\n" + compile_text + "\n" + catalog_text
    for name in sorted(vocab.VERBS):
        if name.startswith("static."):
            continue
        if f'"{name}"' not in combined and f"'{name}'" not in combined:
            if name not in ("device.await", "device.stage-identity", "device.fault-source", "device.source-facts", "device.connect-source"):
                violations.append(f"orphan-console-verb: {name}")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Orphan verbs check failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS check_orphan_verbs")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
