#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
LEDGER_REL = "config/upstream/ledger.json"
PARITY_REL = "config/upstream/parity.json"
TRIAGE_DIR_REL = "config/upstream/triage"

LEDGER_SCHEMA = "enchron-pico.upstream-ledger@1"
TRIAGE_SCHEMA = "enchron-pico.upstream-triage@1"

VALID_LEDGER_STATES = frozenset(
    {
        "SYNCED",
        "DISCOVERED",
        "TRIAGED",
        "NEEDS_OWNER",
        "PLANNED",
        "PORTED",
        "VERIFIED",
        "YELLOW_ENV",
    }
)
VALID_HISTORY_ACTIONS = frozenset({"anchor", "promote", "rollback", "state-change"})
VALID_ORIGINS = frozenset({"upstream", "pico-local"})
VALID_CLASSIFICATIONS = frozenset({"behavior", "refactor", "infra-retired", "infra", "ignore"})
VALID_ITEM_STATUSES = frozenset({"open", "closed", "done", "ported", "verified", "skipped"})
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
PICO_LOCAL_FILE_RE = re.compile(r"^pico-local-\d{8}-[a-z0-9][a-z0-9-]*\.json$")


def _is_hex40(value: Any) -> bool:
    return isinstance(value, str) and bool(HEX40_RE.fullmatch(value))


def _verify_triage_file(path: Path) -> list[str]:
    violations: list[str] = []
    name = path.name
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-triage-json: {name}: {exc}"]

    if not isinstance(doc, dict):
        return [f"invalid-triage-object: {name}"]

    if doc.get("schema") != TRIAGE_SCHEMA:
        violations.append(f"invalid-triage-schema: {name} got {doc.get('schema')!r}")

    origin = doc.get("origin")
    if origin not in VALID_ORIGINS:
        violations.append(f"invalid-triage-origin: {name} got {origin!r}")
        return violations

    if origin == "pico-local":
        if not PICO_LOCAL_FILE_RE.fullmatch(name):
            violations.append(f"invalid-pico-local-filename: {name}")
        if not isinstance(doc.get("slug"), str) or not doc["slug"].strip():
            violations.append(f"missing-pico-local-slug: {name}")
        if not isinstance(doc.get("summary"), str) or not doc["summary"].strip():
            violations.append(f"missing-pico-local-summary: {name}")
        files = doc.get("files")
        if not isinstance(files, list) or not files or not all(isinstance(f, str) and f.strip() for f in files):
            violations.append(f"invalid-pico-local-files: {name}")
        return violations

    sha = doc.get("sha")
    sha8 = doc.get("sha8")
    if not _is_hex40(sha):
        violations.append(f"invalid-triage-sha: {name}")
    else:
        if sha8 != sha[:8]:
            violations.append(f"invalid-triage-sha8: {name} expected={sha[:8]} got={sha8!r}")
        if name != f"{sha[:8]}.json":
            violations.append(f"triage-filename-sha-mismatch: {name} expected={sha[:8]}.json")

    state = doc.get("state")
    if state not in VALID_LEDGER_STATES:
        violations.append(f"invalid-triage-state: {name} got {state!r}")

    items = doc.get("items")
    if not isinstance(items, list):
        violations.append(f"invalid-triage-items: {name}")
    else:
        for idx, item in enumerate(items):
            if not isinstance(item, dict):
                violations.append(f"invalid-triage-item: {name}[{idx}]")
                continue
            if not isinstance(item.get("path"), str) or not item["path"].strip():
                violations.append(f"missing-triage-item-path: {name}[{idx}]")
            cls = item.get("classification")
            if cls not in VALID_CLASSIFICATIONS:
                violations.append(f"invalid-triage-classification: {name}[{idx}] got {cls!r}")
            st = item.get("status")
            if st not in VALID_ITEM_STATUSES:
                violations.append(f"invalid-triage-item-status: {name}[{idx}] got {st!r}")

    triggers = doc.get("triggers", [])
    if not isinstance(triggers, list):
        violations.append(f"invalid-triage-triggers: {name}")
    else:
        for idx, trig in enumerate(triggers):
            if not isinstance(trig, dict):
                violations.append(f"invalid-triage-trigger: {name}[{idx}]")
                continue
            tid = trig.get("id")
            if not isinstance(tid, str) or not tid.startswith("TRIGGER-"):
                violations.append(f"invalid-triage-trigger-id: {name}[{idx}] got {tid!r}")
            if not isinstance(trig.get("summary"), str) or not trig["summary"].strip():
                violations.append(f"missing-triage-trigger-summary: {name}[{idx}]")
            if not isinstance(trig.get("resolved"), bool):
                violations.append(f"invalid-triage-trigger-resolved: {name}[{idx}]")

    return violations


def verify_ledger(repo_root: Path) -> list[str]:
    violations: list[str] = []
    ledger_path = repo_root / LEDGER_REL
    if not ledger_path.is_file():
        return [f"missing-ledger-manifest: {LEDGER_REL}"]

    try:
        ledger: Any = json.loads(ledger_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-ledger-json: {exc}"]

    if not isinstance(ledger, dict):
        return ["invalid-ledger-object: expected JSON object"]

    if ledger.get("schema") != LEDGER_SCHEMA:
        violations.append(f"invalid-ledger-schema: expected {LEDGER_SCHEMA}, got {ledger.get('schema')!r}")

    state = ledger.get("state")
    if state not in VALID_LEDGER_STATES:
        violations.append(f"invalid-ledger-state: {state!r}")

    promoted = ledger.get("promotedCommit")
    if not _is_hex40(promoted):
        violations.append(f"invalid-promoted-commit: {promoted!r}")

    if "previousPromotedCommit" in ledger and ledger["previousPromotedCommit"] is not None:
        if not _is_hex40(ledger["previousPromotedCommit"]):
            violations.append(f"invalid-previous-promoted-commit: {ledger['previousPromotedCommit']!r}")

    updated_at = ledger.get("updatedAt")
    if not isinstance(updated_at, str) or not updated_at.strip():
        violations.append("missing-ledger-updated-at")

    history = ledger.get("history")
    if not isinstance(history, list) or not history:
        violations.append("invalid-ledger-history: expected non-empty list")
    else:
        for idx, entry in enumerate(history):
            if not isinstance(entry, dict):
                violations.append(f"invalid-history-entry: history[{idx}]")
                continue
            if not _is_hex40(entry.get("commit")):
                violations.append(f"invalid-history-commit: history[{idx}]")
            action = entry.get("action")
            if action not in VALID_HISTORY_ACTIONS:
                violations.append(f"invalid-history-action: history[{idx}] got {action!r}")
            if not isinstance(entry.get("at"), str) or not entry["at"].strip():
                violations.append(f"missing-history-at: history[{idx}]")

    parity_path = repo_root / PARITY_REL
    if not parity_path.is_file():
        violations.append(f"missing-parity-manifest: {PARITY_REL}")
    else:
        try:
            parity = json.loads(parity_path.read_text(encoding="utf-8"))
            parity_commit = parity.get("upstreamCommit") if isinstance(parity, dict) else None
            if _is_hex40(promoted) and parity_commit != promoted:
                violations.append(
                    f"ledger-parity-commit-mismatch: ledger={promoted} parity={parity_commit!r}"
                )
        except Exception as exc:
            violations.append(f"invalid-parity-json: {exc}")

    triage_dir = repo_root / TRIAGE_DIR_REL
    if triage_dir.is_dir():
        for triage_file in sorted(triage_dir.glob("*.json")):
            violations.extend(_verify_triage_file(triage_file))

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_ledger")
    parser.add_argument("repo_root_pos", nargs="?", default=None)
    parser.add_argument("--repo-root", type=Path, default=None)
    args = parser.parse_args(argv)

    if args.repo_root is not None:
        repo_root = args.repo_root.resolve()
    elif args.repo_root_pos is not None:
        repo_root = Path(args.repo_root_pos).resolve()
    else:
        repo_root = REPOSITORY_ROOT

    violations = verify_ledger(repo_root)
    if violations:
        print("Upstream ledger verification failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_upstream_ledger")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
