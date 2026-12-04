#!/usr/bin/env python3
from __future__ import annotations

import datetime
import json
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
MAX_KNOWN_DEFECTS = 0
MAX_KNOWN_FAILURES = 0


def check_repository(repo_root: Path, today: datetime.date | None = None) -> list[str]:
    ref_day = today or datetime.datetime.now(datetime.timezone.utc).date()
    violations: list[str] = []

    defects_path = repo_root / "config/regression/known_defects.json"
    if defects_path.is_file():
        data = json.loads(defects_path.read_text(encoding="utf-8"))
        defects = data.get("defects", [])
        if len(defects) > MAX_KNOWN_DEFECTS:
            violations.append(
                f"known_defects ratchet exceeded: {len(defects)} > {MAX_KNOWN_DEFECTS}"
            )
        for idx, item in enumerate(defects):
            exp = item.get("expiresOn")
            if not isinstance(exp, str) or not exp.strip():
                violations.append(f"known_defects[{idx}]: missing required expiresOn date")
            else:
                try:
                    if datetime.date.fromisoformat(exp.strip()[:10]) < ref_day:
                        violations.append(f"known_defects[{idx}]: expired on {exp}")
                except ValueError:
                    violations.append(f"known_defects[{idx}]: invalid expiresOn date {exp!r}")

    kf_path = repo_root / "config/console/known-failures.md"
    if kf_path.is_file():
        text = kf_path.read_text(encoding="utf-8")
        parts = text.split("---")
        if len(parts) >= 3:
            try:
                payload = json.loads(parts[1])
                failures = payload.get("failures", []) if isinstance(payload, dict) else []
            except json.JSONDecodeError:
                failures = []
        else:
            failures = []
        if len(failures) > MAX_KNOWN_FAILURES:
            violations.append(
                f"known-failures ratchet exceeded: {len(failures)} > {MAX_KNOWN_FAILURES}"
            )
        for idx, item in enumerate(failures):
            exp = item.get("expiresOn") or item.get("expires")
            if not isinstance(exp, str) or not exp.strip():
                violations.append(f"known-failures[{idx}]: missing required expiresOn date")
            else:
                try:
                    if datetime.date.fromisoformat(exp.strip()[:10]) < ref_day:
                        violations.append(f"known-failures[{idx}]: expired on {exp}")
                except ValueError:
                    violations.append(f"known-failures[{idx}]: invalid expiresOn date {exp!r}")

    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Known defects ratchet failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS check_known_defects_ratchet")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
