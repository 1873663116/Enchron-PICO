from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
REPO_ROOT = CONSOLE_DIR.parents[1]
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

import upstream_common as uc

SKIPPED_CLASSIFICATIONS = frozenset({"refactor", "ignore"})
CLOSED_ITEM_STATUSES = frozenset({"closed", "done", "ported", "verified"})
BLOCKING_MERGE_STATES = frozenset({"red", "yellow_env"})


def _load_required_json(path: Path, label: str) -> dict[str, Any]:
    if not path.is_file():
        raise FileNotFoundError(f"missing {label}: {path}")
    data = uc.load_json(path)
    if not isinstance(data, dict):
        raise ValueError(f"invalid {label}: expected JSON object")
    return data


def _check_merge_gate_status(root: Path, ledger: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    if str(ledger.get("state") or "") == "YELLOW_ENV":
        errors.append("merge-gate-blocked: ledger state is YELLOW_ENV")

    dash_path = root / "TestEvidence/upstream/dashboard.json"
    if dash_path.is_file():
        try:
            dash = uc.load_json(dash_path)
            if isinstance(dash, dict) and str(dash.get("verdict") or "").upper() == "YELLOW_ENV":
                errors.append("merge-gate-blocked: dashboard verdict is YELLOW_ENV")
        except Exception:
            pass

    status_file = root / ".scratch/console/merge-gate/status.txt"
    if status_file.is_file():
        text = status_file.read_text(encoding="utf-8", errors="replace").strip()
        state = text.split(":", 1)[1].strip() if ":" in text else text
        if state.lower() in BLOCKING_MERGE_STATES:
            errors.append(f"merge-gate-blocked: status={state}")
        return errors

    merges_dir = root / "TestEvidence/console/merges"
    if merges_dir.is_dir():
        summaries = sorted(merges_dir.glob("*/summary.json"))
        if summaries:
            try:
                latest = uc.load_json(summaries[-1])
                state = str(latest.get("state") or "")
                if state.lower() in BLOCKING_MERGE_STATES:
                    errors.append(f"merge-gate-blocked: summary state={state}")
                return errors
            except Exception as exc:
                errors.append(f"merge-gate-invalid-summary: {exc}")
                return errors

    errors.append("merge-gate-missing: run merge check before promote")
    return errors


def _check_companion_manifests(
    root: Path,
    parity: dict[str, Any],
    candidate_sha: str,
) -> list[str]:
    errors: list[str] = []
    checked: set[str] = set()
    companions = parity.get("companionManifests") or []
    for comp_rel in companions:
        if not isinstance(comp_rel, str) or not comp_rel:
            continue
        if comp_rel == "config/upstream/ledger.json":
            continue
        checked.add(comp_rel)
        comp_path = root / comp_rel
        if not comp_path.is_file():
            errors.append(f"manifest-not-rehashed: {comp_rel} (missing)")
            continue
        try:
            doc = uc.load_json(comp_path)
        except Exception as exc:
            errors.append(f"manifest-not-rehashed: {comp_rel} (invalid json: {exc})")
            continue
        actual_sha = doc.get("upstreamCommit") if isinstance(doc, dict) else None
        if actual_sha != candidate_sha:
            errors.append(
                f"manifest-not-rehashed: {comp_rel} expected={candidate_sha} actual={actual_sha!r}"
            )

    oracle_dir = root / "config/upstream/test-oracle"
    if oracle_dir.is_dir():
        for shard in sorted(oracle_dir.glob("*.json")):
            rel = shard.relative_to(root).as_posix()
            if rel in checked:
                continue
            try:
                doc = uc.load_json(shard)
            except Exception as exc:
                errors.append(f"manifest-not-rehashed: {rel} (invalid json: {exc})")
                continue
            actual_sha = doc.get("upstreamCommit") if isinstance(doc, dict) else None
            if actual_sha != candidate_sha:
                errors.append(
                    f"manifest-not-rehashed: {rel} expected={candidate_sha} actual={actual_sha!r}"
                )

    return errors


def _refresh_parity_hashes(
    root: Path,
    parity: dict[str, Any],
    up: Path | None,
    target_sha: str,
    *,
    strict_drift: bool,
) -> list[str]:
    errors: list[str] = []
    if up is None:
        return errors
    for entry in parity.get("entries", []) or []:
        if not isinstance(entry, dict) or entry.get("category") != "byte-identical":
            continue
        rel_path = entry.get("path")
        up_path = entry.get("upstreamPath")
        if not isinstance(rel_path, str) or not isinstance(up_path, str):
            continue
        local_file = root / rel_path
        if not local_file.is_file():
            if strict_drift:
                errors.append(f"missing-local-file: {rel_path}")
            continue
        up_bytes = uc.git_show_bytes(up, target_sha, up_path)
        if up_bytes is None:
            if strict_drift:
                errors.append(f"missing-upstream-file: {rel_path} -> {up_path} at {target_sha[:8]}")
            continue
        up_sha = uc.sha256_bytes(up_bytes)
        local_sha = uc.sha256_file(local_file)
        if local_sha != up_sha:
            if strict_drift:
                errors.append(
                    f"parity-byte-identical-drift: {rel_path} local={local_sha} upstream={up_sha}"
                )
        else:
            entry["sha256"] = up_sha
    return errors


def _find_rollback_target(
    ledger: dict[str, Any],
    sha: str,
    up: Path | None,
) -> tuple[str | None, str | None, bool]:
    current = str(ledger.get("promotedCommit") or "")
    target_sha = sha.strip()
    if up is not None and target_sha:
        resolved = uc.git_rev_parse(up, target_sha)
        if resolved:
            target_sha = resolved

    history = ledger.get("history") or []
    if (
        ledger.get("state") == "TRIAGED"
        and history
        and isinstance(history[-1], dict)
        and history[-1].get("action") == "rollback"
        and (
            not target_sha
            or str(history[-1].get("rolledBackCommit") or "").startswith(target_sha)
            or target_sha.startswith(str(history[-1].get("rolledBackCommit") or ""))
        )
    ):
        return current, str(history[-1].get("rolledBackCommit") or target_sha), True

    if target_sha and current and not (current == target_sha or current.startswith(target_sha)):
        return None, None, False

    prev = ledger.get("previousPromotedCommit")
    if isinstance(prev, str) and len(prev) == 40 and prev != current:
        return prev, current, False

    for entry in reversed(history):
        if not isinstance(entry, dict):
            continue
        if entry.get("action") == "promote" and entry.get("commit") == current:
            p = entry.get("previousCommit")
            if isinstance(p, str) and len(p) == 40 and p != current:
                return p, current, False

    for entry in reversed(history):
        if not isinstance(entry, dict):
            continue
        c = entry.get("commit")
        if isinstance(c, str) and len(c) == 40 and c != current:
            return c, current, False

    return None, None, False


def _rollback_commit(
    root: Path,
    sha: str,
    up: Path | None,
    parity_path: Path,
    ledger_path: Path,
    parity: dict[str, Any],
    ledger: dict[str, Any],
    *,
    dry_run: bool,
) -> dict[str, Any]:
    prior_commit, rolled_back_commit, already_done = _find_rollback_target(ledger, sha, up)
    if already_done and prior_commit:
        return {
            "ok": True,
            "action": "rollback",
            "alreadyRolledBack": True,
            "rolledBackCommit": rolled_back_commit,
            "promotedCommit": prior_commit,
            "state": "TRIAGED",
            "dryRun": dry_run,
            "errors": [],
        }

    if not prior_commit or not rolled_back_commit:
        return {
            "ok": False,
            "action": "rollback",
            "alreadyRolledBack": False,
            "promotedCommit": str(ledger.get("promotedCommit") or ""),
            "state": str(ledger.get("state") or ""),
            "dryRun": dry_run,
            "errors": [f"no-prior-commit-to-rollback: sha={sha}"],
        }

    now = uc.utc_now_iso()
    updated_parity = json.loads(json.dumps(parity))
    updated_parity["upstreamCommit"] = prior_commit
    _refresh_parity_hashes(root, updated_parity, up, prior_commit, strict_drift=False)

    updated_ledger = json.loads(json.dumps(ledger))
    updated_ledger["state"] = "TRIAGED"
    updated_ledger["promotedCommit"] = prior_commit
    updated_ledger.pop("previousPromotedCommit", None)
    updated_ledger["updatedAt"] = now
    history = list(updated_ledger.get("history") or [])
    history.append(
        {
            "commit": prior_commit,
            "rolledBackCommit": rolled_back_commit,
            "action": "rollback",
            "at": now,
            "note": f"Rolled back {rolled_back_commit[:8]} to {prior_commit[:8]}",
        }
    )
    updated_ledger["history"] = history

    triage_path = root / "config/upstream/triage" / f"{rolled_back_commit[:8]}.json"
    triage_doc: dict[str, Any] | None = None
    if triage_path.is_file():
        try:
            td = uc.load_json(triage_path)
            if isinstance(td, dict):
                td["state"] = "TRIAGED"
                triage_doc = td
        except Exception:
            triage_doc = None

    if not dry_run:
        uc.write_json(parity_path, updated_parity)
        uc.write_json(ledger_path, updated_ledger)
        if triage_doc is not None:
            uc.write_json(triage_path, triage_doc)

    return {
        "ok": True,
        "action": "rollback",
        "alreadyRolledBack": False,
        "rolledBackCommit": rolled_back_commit,
        "promotedCommit": prior_commit,
        "state": "TRIAGED",
        "dryRun": dry_run,
        "errors": [],
    }


def promote_commit(
    root: Path,
    sha: str,
    upstream_root: Path | None = None,
    *,
    rollback: bool = False,
    dry_run: bool = False,
    skip_merge_check: bool = False,
) -> dict[str, Any]:
    parity_path = root / "config/upstream/parity.json"
    ledger_path = root / "config/upstream/ledger.json"
    parity = _load_required_json(parity_path, "parity manifest")
    ledger = _load_required_json(ledger_path, "ledger manifest")
    up = uc.resolve_upstream_root(upstream_root)

    if rollback:
        return _rollback_commit(
            root,
            sha,
            up,
            parity_path,
            ledger_path,
            parity,
            ledger,
            dry_run=dry_run,
        )

    errors: list[str] = []
    if up is None:
        return {
            "ok": False,
            "action": "promote",
            "sha": sha,
            "state": "YELLOW_ENV",
            "dryRun": dry_run,
            "errors": ["upstream-unavailable: cannot verify ancestor continuity"],
        }

    candidate_sha = uc.git_rev_parse(up, sha)
    if not candidate_sha:
        return {
            "ok": False,
            "action": "promote",
            "sha": sha,
            "state": str(ledger.get("state") or ""),
            "dryRun": dry_run,
            "errors": [f"unknown-upstream-commit: {sha}"],
        }

    promoted_commit = str(ledger.get("promotedCommit") or parity.get("upstreamCommit") or "")
    if not promoted_commit or len(promoted_commit) != 40:
        errors.append("invalid-promoted-commit: ledger promotedCommit must be a 40-char SHA")
    elif not uc.git_is_ancestor(up, promoted_commit, candidate_sha):
        errors.append(
            f"non-ancestor-commit: promotedCommit {promoted_commit} is not ancestor of {candidate_sha}"
        )

    if str(parity.get("upstreamCommit") or "") != promoted_commit:
        errors.append(
            f"ledger-parity-commit-mismatch: ledger={promoted_commit} parity={parity.get('upstreamCommit')}"
        )

    triage_path = root / "config/upstream/triage" / f"{candidate_sha[:8]}.json"
    triage_doc: dict[str, Any] | None = None
    if not triage_path.is_file():
        errors.append(f"missing-triage-record: config/upstream/triage/{candidate_sha[:8]}.json")
    else:
        try:
            loaded = uc.load_json(triage_path)
            if not isinstance(loaded, dict) or loaded.get("schema") != "enchron-pico.upstream-triage@1":
                errors.append(f"invalid-triage-record: {triage_path.name}")
            else:
                triage_doc = loaded
                if triage_doc.get("sha") != candidate_sha:
                    errors.append(
                        f"triage-sha-mismatch: expected={candidate_sha} actual={triage_doc.get('sha')!r}"
                    )
                for trig in triage_doc.get("triggers", []) or []:
                    if isinstance(trig, dict) and not trig.get("resolved", False):
                        errors.append(f"unresolved-owner-trigger: {trig.get('id')}")
                for item in triage_doc.get("items", []) or []:
                    if not isinstance(item, dict):
                        continue
                    cls = str(item.get("classification") or "")
                    if cls in SKIPPED_CLASSIFICATIONS:
                        continue
                    st = str(item.get("status") or "")
                    if st not in CLOSED_ITEM_STATUSES:
                        errors.append(
                            f"unclosed-triage-item: {item.get('path')} (classification={cls}, status={st})"
                        )
        except Exception as exc:
            errors.append(f"invalid-triage-json: {exc}")

    errors.extend(_check_companion_manifests(root, parity, candidate_sha))

    if not skip_merge_check:
        errors.extend(_check_merge_gate_status(root, ledger))

    updated_parity = json.loads(json.dumps(parity))
    updated_parity["upstreamCommit"] = candidate_sha
    errors.extend(_refresh_parity_hashes(root, updated_parity, up, candidate_sha, strict_drift=True))

    if errors:
        return {
            "ok": False,
            "action": "promote",
            "sha": candidate_sha,
            "previousCommit": promoted_commit,
            "promotedCommit": promoted_commit,
            "state": str(ledger.get("state") or ""),
            "dryRun": dry_run,
            "errors": errors,
        }

    now = uc.utc_now_iso()
    updated_ledger = json.loads(json.dumps(ledger))
    updated_ledger["state"] = "SYNCED"
    updated_ledger["previousPromotedCommit"] = promoted_commit
    updated_ledger["promotedCommit"] = candidate_sha
    updated_ledger["updatedAt"] = now
    history = list(updated_ledger.get("history") or [])
    history.append(
        {
            "commit": candidate_sha,
            "previousCommit": promoted_commit,
            "action": "promote",
            "at": now,
            "note": f"Promoted upstream commit {candidate_sha[:8]}",
        }
    )
    updated_ledger["history"] = history

    if not dry_run:
        uc.write_json(parity_path, updated_parity)
        uc.write_json(ledger_path, updated_ledger)
        if triage_doc is not None:
            triage_doc["state"] = "SYNCED"
            uc.write_json(triage_path, triage_doc)

    return {
        "ok": True,
        "action": "promote",
        "sha": candidate_sha,
        "previousCommit": promoted_commit,
        "promotedCommit": candidate_sha,
        "state": "SYNCED",
        "dryRun": dry_run,
        "errors": [],
    }


def render_promote(doc: dict[str, Any]) -> str:
    status = "OK" if doc.get("ok") else "BLOCKED"
    lines = [
        f"upstream {doc.get('action', 'promote')}: {status} (state={doc.get('state')}, dryRun={doc.get('dryRun')})",
        f"promotedCommit: {doc.get('promotedCommit', '')}",
    ]
    if doc.get("previousCommit"):
        lines.append(f"previousCommit: {doc['previousCommit']}")
    if doc.get("rolledBackCommit"):
        lines.append(f"rolledBackCommit: {doc['rolledBackCommit']}")
    for err in doc.get("errors", []) or []:
        lines.append(f"  error: {err}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_promote")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--rollback", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--skip-merge-check", action="store_true")
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)

    result = promote_commit(
        args.repo_root.resolve(),
        args.sha,
        args.upstream_root,
        rollback=args.rollback,
        dry_run=args.dry_run,
        skip_merge_check=args.skip_merge_check,
    )
    if args.as_json:
        print(json.dumps(result, indent=2, ensure_ascii=False))
    else:
        print(render_promote(result))
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
