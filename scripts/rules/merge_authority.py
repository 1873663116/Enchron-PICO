#!/usr/bin/env python3
from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import subprocess
import sys
from enum import Enum
from pathlib import Path
from typing import Any

RULES_DIR = Path(__file__).resolve().parent
if str(RULES_DIR) not in sys.path:
    sys.path.insert(0, str(RULES_DIR))

import merge_evidence_tier as evidence_tier

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
RUN_RECEIPT_SCHEMA = "enchron.merge-run-receipt/v1"
APPROVAL_RECEIPT_SCHEMA = "enchron.merge-approval-receipt/v1"


class ChangeKind(str, Enum):
    BEHAVIOR_PRESERVING_REFACTOR = "behavior-preserving-refactor"
    BUG_FIX = "bug-fix"
    NEW_FEATURE = "new-feature"
    REGRESSION_CONTRACT = "regression-contract"
    PUBLIC_API = "public-api"
    MODULE_OWNERSHIP = "module-ownership"
    PERSISTENCE = "persistence"
    CORE_DOMAIN_MODEL = "core-domain-model"


class AuthorityDecision(str, Enum):
    AUTO_MERGE_ELIGIBLE = "AutoMergeEligible"
    HUMAN_REVIEW_REQUIRED = "HumanReviewRequired"


AUTO_MERGE_CHANGE_KINDS = frozenset(
    {ChangeKind.BEHAVIOR_PRESERVING_REFACTOR, ChangeKind.BUG_FIX}
)
EVIDENCE_KINDS = frozenset(
    {
        evidence_tier.VERIFICATION_GREEN,
        evidence_tier.SIMULATOR_E2E,
        evidence_tier.SPATIAL_E2E,
        evidence_tier.REAL_DEVICE_DECODE,
    }
)


class AuthorityError(ValueError):
    pass


def sha256_bytes(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def sha256_file(path: Path) -> str:
    return sha256_bytes(path.read_bytes())


def canonical_json(payload: dict[str, Any]) -> str:
    return json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False) + "\n"


def _git(repo_root: Path, *args: str) -> bytes:
    env = {k: v for k, v in os.environ.items() if k not in evidence_tier.GIT_REDIRECTS}
    proc = subprocess.run(["git", "-C", str(repo_root), *args], capture_output=True, env=env, check=False)
    if proc.returncode != 0:
        raise AuthorityError(f"git {' '.join(args)} failed: {proc.stderr.decode('utf-8', 'ignore').strip()}")
    return proc.stdout


def snapshot_range(repo_root: Path, range_expression: str) -> dict[str, Any]:
    if ".." in range_expression:
        base_expr, head_expr = range_expression.split("..", 1)
    else:
        base_expr, head_expr = f"{range_expression}~1", range_expression
    base_oid = _git(repo_root, "rev-parse", base_expr).decode("utf-8").strip()
    head_oid = _git(repo_root, "rev-parse", head_expr).decode("utf-8").strip()
    diff_bytes = _git(repo_root, "diff", "--raw", "--no-abbrev", f"{base_oid}..{head_oid}")
    paths = [
        line.strip()
        for line in _git(repo_root, "diff", "--name-only", f"{base_oid}..{head_oid}").decode("utf-8").splitlines()
        if line.strip()
    ]
    verdict = evidence_tier.classify_paths(paths, range_expression)
    return {
        "expression": range_expression,
        "baseCommit": base_oid,
        "headCommit": head_oid,
        "diffSha256": sha256_bytes(diff_bytes),
        "tier": verdict.tier,
        "classifications": [
            {"path": c.path, "tier": c.tier, "rule": c.rule}
            for c in verdict.classifications
        ],
    }


def decide_authority(change_kinds: list[str]) -> tuple[list[str], str]:
    if not change_kinds:
        raise AuthorityError("at least one --change-kind is required")
    parsed: list[ChangeKind] = []
    for raw in change_kinds:
        try:
            parsed.append(ChangeKind(raw))
        except ValueError as exc:
            raise AuthorityError(f"unknown change kind: {raw!r}") from exc
    unique = sorted({ck.value for ck in parsed})
    if all(ck in AUTO_MERGE_CHANGE_KINDS for ck in parsed):
        return unique, AuthorityDecision.AUTO_MERGE_ELIGIBLE.value
    return unique, AuthorityDecision.HUMAN_REVIEW_REQUIRED.value


def runtime_identity(repo_root: Path) -> dict[str, Any]:
    authority_file = repo_root / "scripts/rules/merge_authority.py"
    tier_file = repo_root / "scripts/rules/merge_evidence_tier.py"
    return {
        "authorityToolSha256": sha256_file(authority_file),
        "tierToolSha256": sha256_file(tier_file),
        "python": sys.version.split()[0],
        "platform": platform.platform(),
    }


def bind_evidence(repo_root: Path, evidence_specs: list[str]) -> list[dict[str, Any]]:
    bound: list[dict[str, Any]] = []
    for spec in evidence_specs:
        if "=" not in spec:
            raise AuthorityError(f"evidence must have kind=path form: {spec!r}")
        kind, raw_path = spec.split("=", 1)
        if kind not in EVIDENCE_KINDS:
            raise AuthorityError(f"unknown evidence kind: {kind!r}")
        target = (repo_root / raw_path).resolve() if not Path(raw_path).is_absolute() else Path(raw_path).resolve()
        if not target.exists():
            raise AuthorityError(f"evidence path does not exist: {raw_path}")
        files: list[dict[str, Any]] = []
        if target.is_file():
            targets = [target]
        else:
            targets = sorted(p for p in target.rglob("*") if p.is_file())
        if not targets:
            raise AuthorityError(f"evidence directory is empty: {raw_path}")
        for f in targets:
            rel = f.relative_to(repo_root).as_posix() if str(f).startswith(str(repo_root)) else str(f)
            files.append({"path": rel, "bytes": f.stat().st_size, "sha256": sha256_file(f)})
        if kind == evidence_tier.VERIFICATION_GREEN:
            summary_files = [f for f in targets if f.name == "summary.json"]
            if not summary_files:
                raise AuthorityError("verification-green evidence must include summary.json")
            summary = json.loads(summary_files[0].read_text(encoding="utf-8"))
            if summary.get("verdict") != "passed" and summary.get("state") not in ("green", "yellow", "override"):
                raise AuthorityError("verification-green summary.json is not passed/green")
        bound.append({"kind": kind, "root": raw_path, "files": files})
    return sorted(bound, key=lambda x: (x["kind"], x["root"]))


def check_evidence_sufficiency(tier: str, bound: list[dict[str, Any]]) -> None:
    present = {item["kind"] for item in bound}
    required = set(evidence_tier.TIER_EVIDENCE[tier])
    if tier == evidence_tier.W3 and evidence_tier.REAL_DEVICE_DECODE in present and evidence_tier.VERIFICATION_GREEN in present:
        return
    missing = sorted(required - present)
    if missing:
        raise AuthorityError(f"tier {tier} missing required evidence: {', '.join(missing)}")


def generate_approval(
    repo_root: Path,
    range_expression: str,
    change_kinds: list[str],
    authority: str,
    reference: str,
) -> dict[str, Any]:
    if not authority.strip() or not reference.strip():
        raise AuthorityError("approval requires non-empty --authority and --reference")
    snap = snapshot_range(repo_root, range_expression)
    kinds, decision = decide_authority(change_kinds)
    return {
        "schema": APPROVAL_RECEIPT_SCHEMA,
        "range": snap,
        "changeKinds": kinds,
        "decision": decision,
        "authority": authority.strip(),
        "reference": reference.strip(),
    }


def generate_receipt(
    repo_root: Path,
    range_expression: str,
    change_kinds: list[str],
    evidence_specs: list[str],
    approval_path: Path | None = None,
) -> dict[str, Any]:
    snap = snapshot_range(repo_root, range_expression)
    kinds, decision = decide_authority(change_kinds)
    bound = bind_evidence(repo_root, evidence_specs)
    check_evidence_sufficiency(snap["tier"], bound)
    approval_entry: dict[str, Any] | None = None
    if approval_path is not None:
        raw_bytes = approval_path.read_bytes()
        app_doc = json.loads(raw_bytes.decode("utf-8"))
        if app_doc.get("schema") != APPROVAL_RECEIPT_SCHEMA:
            raise AuthorityError("invalid approval receipt schema")
        if app_doc.get("range") != snap or app_doc.get("changeKinds") != kinds:
            raise AuthorityError("approval receipt does not match current range or changeKinds")
        rel = approval_path.resolve().relative_to(repo_root).as_posix() if str(approval_path.resolve()).startswith(str(repo_root)) else str(approval_path)
        approval_entry = {"path": rel, "sha256": sha256_bytes(raw_bytes)}
    elif decision == AuthorityDecision.HUMAN_REVIEW_REQUIRED.value:
        raise AuthorityError("HumanReviewRequired requires --approval receipt")
    return {
        "schema": RUN_RECEIPT_SCHEMA,
        "range": snap,
        "changeKinds": kinds,
        "decision": decision,
        "evidence": bound,
        "runtime": runtime_identity(repo_root),
        "approval": approval_entry,
    }


def verify_receipt(repo_root: Path, receipt_path: Path) -> None:
    raw_text = receipt_path.read_text(encoding="utf-8")
    doc = json.loads(raw_text)
    if canonical_json(doc) != raw_text:
        raise AuthorityError("RunReceipt is not canonical JSON")
    if doc.get("schema") != RUN_RECEIPT_SCHEMA:
        raise AuthorityError(f"unexpected receipt schema: {doc.get('schema')!r}")
    if doc.get("runtime") != runtime_identity(repo_root):
        raise AuthorityError("runtime identity mismatch")
    snap = snapshot_range(repo_root, doc["range"]["expression"])
    if snap != doc["range"]:
        raise AuthorityError("range snapshot or diff mismatch")
    kinds, decision = decide_authority(doc.get("changeKinds", []))
    if kinds != doc.get("changeKinds") or decision != doc.get("decision"):
        raise AuthorityError("changeKinds or authority decision mismatch")
    specs = [f"{ev['kind']}={ev['root']}" for ev in doc.get("evidence", [])]
    bound = bind_evidence(repo_root, specs)
    if bound != doc.get("evidence"):
        raise AuthorityError("evidence files modified since receipt generation")
    check_evidence_sufficiency(snap["tier"], bound)
    approval = doc.get("approval")
    if decision == AuthorityDecision.HUMAN_REVIEW_REQUIRED.value and approval is None:
        raise AuthorityError("HumanReviewRequired receipt missing approval")
    if approval is not None:
        app_path = (repo_root / approval["path"]).resolve()
        if not app_path.is_file() or sha256_file(app_path) != approval["sha256"]:
            raise AuthorityError("approval receipt missing or modified")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="merge_authority")
    parser.add_argument("--repo-root", type=Path, default=REPOSITORY_ROOT)
    sub = parser.add_subparsers(dest="cmd", required=True)

    ap = sub.add_parser("approve")
    ap.add_argument("range")
    ap.add_argument("--change-kind", action="append", required=True)
    ap.add_argument("--authority", required=True)
    ap.add_argument("--reference", required=True)
    ap.add_argument("--output", type=Path, required=True)

    gen = sub.add_parser("generate")
    gen.add_argument("range")
    gen.add_argument("--change-kind", action="append", required=True)
    gen.add_argument("--evidence", action="append", required=True)
    gen.add_argument("--approval", type=Path, default=None)
    gen.add_argument("--output", type=Path, required=True)

    ver = sub.add_parser("verify")
    ver.add_argument("--receipt", type=Path, required=True)

    args = parser.parse_args(argv)
    repo_root = args.repo_root.resolve()
    try:
        if args.cmd == "approve":
            doc = generate_approval(repo_root, args.range, args.change_kind, args.authority, args.reference)
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(canonical_json(doc), encoding="utf-8")
            print(f"Wrote approval receipt: {args.output}")
            return 0
        if args.cmd == "generate":
            doc = generate_receipt(repo_root, args.range, args.change_kind, args.evidence, args.approval)
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(canonical_json(doc), encoding="utf-8")
            print(f"Wrote RunReceipt: {args.output}")
            return 0
        if args.cmd == "verify":
            verify_receipt(repo_root, args.receipt)
            print(f"PASS merge_authority verify ({args.receipt})")
            return 0
    except AuthorityError as exc:
        print(f"merge_authority error: {exc}", file=sys.stderr)
        return 1
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
