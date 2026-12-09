#!/usr/bin/env python3
from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
REGISTRY_REL = "config/test_service_identities.json"
SCAN_DIRS = ("app/src", "core", "feature", "scene", "scripts", "config")
SCAN_SUFFIXES = frozenset({".py", ".kt", ".c", ".h", ".sh", ".json", ".yml", ".yaml"})
SKIP_DIRS = frozenset({".git", ".gradle", "build", "prebuilt", ".cxx", "__pycache__", ".scratch", "TestEvidence"})

CREDENTIAL_PATTERNS = (
    ("private-key-block", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----\s+[A-Za-z0-9+/=\s]{32,}-----END [A-Z ]*PRIVATE KEY-----")),
    ("url-embedded-creds", re.compile(r"https?://[^/\s:@]+:[^/\s:@]+@")),
    ("literal-auth-header", re.compile(r"Authorization:\s*(?:Basic|Bearer)\s+[A-Za-z0-9+/=._-]{16,}")),
)


def check_repository(repo_root: Path) -> list[str]:
    violations: list[str] = []
    reg_path = repo_root / REGISTRY_REL
    if not reg_path.is_file():
        return [f"missing-registry: {REGISTRY_REL}"]
    reg = json.loads(reg_path.read_text(encoding="utf-8"))
    variables = reg.get("variables", {})
    if not isinstance(variables, dict) or not variables:
        return ["invalid-registry: variables must be non-empty object"]

    secret_values = {
        val
        for name in variables
        for val in (os.environ.get(name, "").strip(),)
        if len(val) >= 8
    }

    for rel_dir in SCAN_DIRS:
        base = repo_root / rel_dir
        if not base.is_dir():
            continue
        for dirpath, dirnames, filenames in os.walk(base):
            dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
            cur = Path(dirpath)
            for name in sorted(filenames):
                dot = name.rfind(".")
                if dot == -1 or name[dot:] not in SCAN_SUFFIXES:
                    continue
                item = cur / name
                rel = item.relative_to(repo_root).as_posix()
                if rel.startswith("scripts/rules/tests/"):
                    continue
                text = item.read_text(encoding="utf-8", errors="ignore")
                for kind, pat in CREDENTIAL_PATTERNS:
                    if pat.search(text):
                        violations.append(f"{rel}: forbidden credential shape ({kind})")
                for val in secret_values:
                    if val in text:
                        violations.append(f"{rel}: literal environment secret leaked in repository")
    return violations


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    violations = check_repository(repo_root)
    if violations:
        print("Test service identities verification failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_test_service_identities")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
