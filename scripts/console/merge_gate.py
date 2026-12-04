from __future__ import annotations

import datetime
import json
import subprocess
from pathlib import Path
from typing import Any

import build_tier
import known
import static_tier
from report import EXIT_OK, EXIT_TERMINAL, write_json


def _git_show_head(root: Path, rel_path: str) -> str | None:
    proc = subprocess.run(
        ["git", "-C", str(root), "show", f"HEAD:{rel_path}"],
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.stdout if proc.returncode == 0 else None


def _git_ls_head_dir(root: Path, rel_dir: str) -> list[str]:
    proc = subprocess.run(
        ["git", "-C", str(root), "ls-tree", "--name-only", "HEAD", f"{rel_dir}/"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        return []
    return [line.strip() for line in proc.stdout.splitlines() if line.strip().endswith(".json")]


def load_main_known_failures(root: Path, today: datetime.date | None = None) -> set[str]:
    text = _git_show_head(root, "config/console/known-failures.md")
    if text is None:
        return set()
    items = known.parse_declarations(text)
    active: set[str] = set()
    for item in items:
        if known.is_expired(item, today=today):
            continue
        sig = item.get("signature") or item.get("checker") or item.get("unit")
        if isinstance(sig, str) and sig.strip():
            active.add(sig.strip())
    return active


def load_main_overrides(root: Path, today: datetime.date | None = None) -> set[str]:
    ref_day = today or datetime.datetime.now(datetime.timezone.utc).date()
    approved: set[str] = set()
    for rel in _git_ls_head_dir(root, "config/console/merge-overrides"):
        raw = _git_show_head(root, rel)
        if not raw:
            continue
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            continue
        sig = data.get("signature")
        approver = data.get("approvedBy")
        exp = data.get("expiresOn") or data.get("expires")
        if not (isinstance(sig, str) and sig and isinstance(approver, str) and approver):
            continue
        if not isinstance(exp, str):
            continue
        try:
            if datetime.date.fromisoformat(exp.strip()[:10]) < ref_day:
                continue
        except ValueError:
            continue
        approved.add(sig)
    return approved


def check_e2e_summary(root: Path, e2e_summary_path: Path | None = None) -> tuple[bool, list[str], dict[str, Any]]:
    candidate = e2e_summary_path
    if candidate is None:
        latest = root / "TestEvidence/console/tiers/e2e.json"
        if latest.is_file():
            candidate = latest
    if candidate is None or not candidate.is_file():
        return False, ["e2e:missing_summary"], {"present": False}
    try:
        data = json.loads(candidate.read_text(encoding="utf-8"))
    except Exception as exc:
        return False, [f"e2e:invalid_summary:{exc}"], {"present": True, "error": str(exc)}
    verdict = data.get("verdict")
    if verdict == "passed":
        return True, [], {"present": True, "verdict": verdict, "path": str(candidate)}
    failed = data.get("failures") or ["e2e:failed"]
    return False, [str(x) for x in failed], {"present": True, "verdict": verdict, "path": str(candidate)}


def classify_merge(
    failures: list[str],
    main_known: set[str],
    main_overrides: set[str],
    has_build_failure: bool = False,
) -> tuple[str, int]:
    if not failures:
        return "green", EXIT_OK
    if has_build_failure:
        return "red", EXIT_TERMINAL
    if all(f in main_known for f in failures):
        return "yellow", EXIT_OK
    if all(f in main_known or f in main_overrides for f in failures):
        return "override", EXIT_OK
    return "red", EXIT_TERMINAL


def run_merge_check(
    root: Path,
    as_json: bool = False,
    e2e_summary_path: Path | None = None,
    skip_build: bool = False,
) -> tuple[int, dict[str, Any]]:
    all_failures: list[str] = []
    has_build_failure = False

    st_code, st_doc = static_tier.run_static(root, code_only=False, as_json=as_json)
    if st_code != EXIT_OK:
        all_failures.extend(f"static:{name}" for name in st_doc.get("failed", []))

    if not skip_build:
        b_code, b_doc = build_tier.run_build(root, as_json=as_json)
        if b_code != EXIT_OK:
            has_build_failure = True
            all_failures.extend(b_doc.get("failures", ["build:failed"]))

    u_code, u_doc = build_tier.run_unit(root, as_json=as_json)
    if u_code != EXIT_OK:
        all_failures.extend(u_doc.get("failures", ["unit:failed"]))

    e2e_ok, e2e_fails, e2e_info = check_e2e_summary(root, e2e_summary_path)
    if not e2e_ok:
        all_failures.extend(e2e_fails)

    main_known = load_main_known_failures(root)
    main_overrides = load_main_overrides(root)
    state, code = classify_merge(all_failures, main_known, main_overrides, has_build_failure)

    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out_dir = root / "TestEvidence/console/merges" / stamp
    summary = {
        "timestamp": stamp,
        "state": state,
        "verdict": "passed" if code == EXIT_OK else "failed",
        "failures": all_failures,
        "e2e": e2e_info,
        "mainKnownCount": len(main_known),
        "mainOverrideCount": len(main_overrides),
    }
    write_json(out_dir / "summary.json", summary)
    status_file = root / ".scratch/console/merge-gate/status.txt"
    status_file.parent.mkdir(parents=True, exist_ok=True)
    status_file.write_text(f"Merge-gate: {state}\n", encoding="utf-8")
    if not as_json:
        print(f"MERGE_GATE state={state} failures={all_failures}")
    return code, summary
