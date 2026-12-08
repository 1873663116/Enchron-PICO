from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

import upstream_common as uc


def _load_optional_json(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    try:
        data = uc.load_json(path)
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def _run_parity_against_head(root: Path, upstream_root: Path | None) -> list[str]:
    rules_dir = root / "scripts/rules"
    if str(rules_dir) not in sys.path:
        sys.path.insert(0, str(rules_dir))
    import verify_upstream_parity as vup

    return vup.verify_manifest(
        root,
        root / "config/upstream/parity.json",
        upstream_root,
        mode="against-head",
    )


def _collect_oracle_summary(root: Path) -> dict[str, Any]:
    oracle_dir = root / "config/upstream/test-oracle"
    if not oracle_dir.is_dir():
        return {
            "present": False,
            "suites": [],
            "totalUpstreamTests": 0,
            "coveredJvm": 0,
            "coveredNativeC": 0,
            "coveredE2e": 0,
            "deferredOrNa": 0,
            "gapOpen": 0,
        }
    suites: list[dict[str, Any]] = []
    totals = {
        "totalUpstreamTests": 0,
        "coveredJvm": 0,
        "coveredNativeC": 0,
        "coveredE2e": 0,
        "deferredOrNa": 0,
        "gapOpen": 0,
    }
    for path in sorted(oracle_dir.glob("*.json")):
        doc = _load_optional_json(path)
        if not doc:
            continue
        tests = doc.get("tests", [])
        if not isinstance(tests, list):
            tests = []
        counts = {
            "suite": doc.get("suite", path.stem),
            "total": len(tests),
            "covered-jvm": 0,
            "covered-native-c": 0,
            "covered-e2e": 0,
            "deferred-or-na": 0,
            "gap-open": 0,
            "picoLocalTests": len(doc.get("picoLocalTests", []) or []),
        }
        for item in tests:
            st = item.get("status", "gap-open") if isinstance(item, dict) else "gap-open"
            if st in counts:
                counts[st] += 1
            else:
                counts["gap-open"] += 1
        totals["totalUpstreamTests"] += counts["total"]
        totals["coveredJvm"] += counts["covered-jvm"]
        totals["coveredNativeC"] += counts["covered-native-c"]
        totals["coveredE2e"] += counts["covered-e2e"]
        totals["deferredOrNa"] += counts["deferred-or-na"]
        totals["gapOpen"] += counts["gap-open"]
        suites.append(counts)
    return {"present": bool(suites), "suites": suites, **totals}


def _collect_native_summary(root: Path) -> dict[str, Any]:
    sources = _load_optional_json(root / "config/upstream/native-sources.json")
    contract = _load_optional_json(root / "config/upstream/native-contract.json")
    drift = 0
    violations: list[str] = []
    native_rule = root / "scripts/rules/verify_upstream_native.py"
    if native_rule.is_file() and (sources is not None or contract is not None):
        rules_dir = root / "scripts/rules"
        if str(rules_dir) not in sys.path:
            sys.path.insert(0, str(rules_dir))
        import verify_upstream_native as vun

        violations = vun.verify_native(root, check_contract=True)
        drift = len(violations)
    return {
        "sourcesPresent": sources is not None,
        "contractPresent": contract is not None,
        "driftCount": drift,
        "violations": violations,
    }


def _collect_surfaces_summary(root: Path) -> dict[str, Any]:
    doc = _load_optional_json(root / "config/upstream/surfaces.json")
    if not doc:
        return {"present": False, "total": 0, "presentCount": 0, "equivalent": 0, "absent": 0, "intentional": 0}
    items = doc.get("surfaces", [])
    if not isinstance(items, list):
        items = []
    c = {"present": 0, "equivalent": 0, "absent": 0, "intentional": 0}
    for it in items:
        st = it.get("status", "absent") if isinstance(it, dict) else "absent"
        if st in c:
            c[st] += 1
    return {
        "present": True,
        "total": len(items),
        "presentCount": c["present"],
        "equivalent": c["equivalent"],
        "absent": c["absent"],
        "intentional": c["intentional"],
    }


def collect_snapshot(root: Path, upstream_root: Path | None = None) -> dict[str, Any]:
    up = uc.resolve_upstream_root(upstream_root)
    parity_doc = _load_optional_json(root / "config/upstream/parity.json") or {}
    ledger_doc = _load_optional_json(root / "config/upstream/ledger.json") or {}
    ratchet_doc = _load_optional_json(root / "config/upstream/ratchet.json") or {}

    base_sha = str(parity_doc.get("upstreamCommit") or "")
    head_sha = uc.git_rev_parse(up, "HEAD") if up is not None else None
    new_commits: list[dict[str, str]] = []
    ancestor_ok = False
    if up is not None and base_sha and head_sha:
        ancestor_ok = uc.git_is_ancestor(up, base_sha, head_sha)
        if ancestor_ok:
            new_commits = uc.git_commits_between(up, base_sha, head_sha)

    head_parity_violations = _run_parity_against_head(root, up)
    oracle = _collect_oracle_summary(root)
    native = _collect_native_summary(root)
    surfaces = _collect_surfaces_summary(root)

    return {
        "schema": "enchron-pico.upstream-snapshot@1",
        "generatedAt": uc.utc_now_iso(),
        "repoRoot": str(root),
        "upstreamRoot": str(up) if up else None,
        "upstreamAvailable": up is not None,
        "baseCommit": base_sha,
        "upstreamHead": head_sha,
        "ancestorContinuous": ancestor_ok,
        "upstreamCommitLag": len(new_commits),
        "pendingCommits": new_commits,
        "ledgerState": ledger_doc.get("state", "UNINITIALIZED"),
        "staleParityDeclarations": len(head_parity_violations),
        "headParityViolations": head_parity_violations,
        "native": native,
        "testOracle": oracle,
        "surfaces": surfaces,
        "ratchet": ratchet_doc,
    }


def render_snapshot(doc: dict[str, Any]) -> str:
    lines = [
        f"baseCommit: {doc['baseCommit']}",
        f"upstreamHead: {doc['upstreamHead'] or 'unavailable'}",
        f"upstreamCommitLag: {doc['upstreamCommitLag']}",
        f"ledgerState: {doc['ledgerState']}",
        f"staleParityDeclarations: {doc['staleParityDeclarations']}",
        f"nativeDriftCount: {doc['native']['driftCount']}",
        f"testOracleTotal: {doc['testOracle']['totalUpstreamTests']} (gapOpen={doc['testOracle']['gapOpen']})",
        f"surfacesTotal: {doc['surfaces']['total']} (absent={doc['surfaces']['absent']})",
    ]
    return "\n".join(lines)
