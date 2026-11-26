#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
FORBIDDEN_IN_MAIN = re.compile(
    r"\b(?:DebugProbeServer|DebugCommandReceiver|TestHook|AutomationHarness|FixtureInjector)\b"
)


def main() -> int:
    violations: list[str] = []
    for path in sorted(REPO_ROOT.rglob("*.kt")):
        rel = path.relative_to(REPO_ROOT)
        if "build" in rel.parts or "debug" in rel.parts or "test" in rel.parts or "androidTest" in rel.parts:
            continue
        if "main" not in rel.parts:
            continue
        for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if FORBIDDEN_IN_MAIN.search(line):
                violations.append(f"{rel}:{lineno}: debug-only symbol referenced in main source set")
    debug_manifest = REPO_ROOT / "app/src/debug/AndroidManifest.xml"
    main_manifest = REPO_ROOT / "app/src/main/AndroidManifest.xml"
    if main_manifest.exists() and "DebugCommandReceiver" in main_manifest.read_text(encoding="utf-8"):
        violations.append("app/src/main/AndroidManifest.xml: DebugCommandReceiver must stay in src/debug")
    if not debug_manifest.exists():
        violations.append("app/src/debug/AndroidManifest.xml: missing debug manifest")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_debug_boundary")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
