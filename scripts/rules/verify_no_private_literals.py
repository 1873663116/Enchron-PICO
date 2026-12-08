#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RFC1918 = re.compile(
    r"\b(?:192\.168\.\d{1,3}\.\d{1,3}|10\.\d{1,3}\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[0-1])\.\d{1,3}\.\d{1,3})\b"
)
SSH_FINGERPRINT = re.compile(r"SHA256:[A-Za-z0-9+/=]{32,}")
TAILNET = re.compile(r"\b[A-Za-z0-9][A-Za-z0-9-]*\.ts\.net\b")
SUFFIXES = {".kt", ".java", ".c", ".h", ".cpp", ".py", ".sh", ".md", ".xml", ".json", ".kts"}
EXCLUDED = {".git", "build", ".gradle", "vendor", "prebuilt", ".cxx", "states", "__pycache__", "TestEvidence", ".scratch"}


def main() -> int:
    violations: list[str] = []
    for path in sorted(REPO_ROOT.rglob("*")):
        if not path.is_file() or path.suffix not in SUFFIXES:
            continue
        rel = path.relative_to(REPO_ROOT)
        if EXCLUDED.intersection(rel.parts):
            continue
        rel_posix = rel.as_posix()
        if rel_posix == "scripts/rules/verify_no_private_literals.py":
            continue
        skip_rfc1918 = (
            rel_posix.startswith("core/design-system/src/main/res/values")
            or rel_posix == "config/localization_manifest.json"
            or "test" in rel.parts
        )
        text = path.read_text(encoding="utf-8", errors="ignore")
        for lineno, line in enumerate(text.splitlines(), 1):
            if not skip_rfc1918 and RFC1918.search(line):
                violations.append(f"{rel}:{lineno}: literal RFC1918 address found")
            if SSH_FINGERPRINT.search(line):
                violations.append(f"{rel}:{lineno}: literal SSH host fingerprint found")
            if TAILNET.search(line):
                violations.append(f"{rel}:{lineno}: literal Tailscale MagicDNS name found")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_no_private_literals")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
