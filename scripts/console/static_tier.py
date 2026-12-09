from __future__ import annotations

import concurrent.futures
import hashlib
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import known
from report import EXIT_KNOWN, EXIT_OK, EXIT_TERMINAL, write_json

_RULE_COST_WEIGHT: dict[str, int] = {
    "guard-selftests": 1000,
    "upstream-domain-oracle": 500,
    "no-private-literals": 250,
    "upstream-surfaces": 120,
    "regression-core-layering": 115,
    "glass-usage": 100,
    "gaze-hover-only": 90,
    "zero-product-comments": 90,
    "upstream-parity": 85,
    "design-tokens": 80,
    "operation-evidence-payloads": 75,
    "harness-primitives-gate": 70,
    "test-service-identities": 68,
    "rubric-predicate-coverage": 67,
    "debug-boundary": 62,
}

CODE_ONLY_RULES = (
    ("zero-product-comments", "scripts/rules/verify_zero_product_comments.py"),
    ("design-tokens", "scripts/rules/verify_design_tokens.py"),
    ("gaze-hover-only", "scripts/rules/verify_gaze_hover_only.py"),
    ("glass-usage", "scripts/rules/verify_glass_usage.py"),
    ("debug-boundary", "scripts/rules/verify_debug_boundary.py"),
    ("network-security-config", "scripts/rules/verify_network_security_config.py"),
    ("no-private-literals", "scripts/rules/verify_no_private_literals.py"),
    ("localization-coverage", "scripts/rules/verify_localization_coverage.py"),
)

FULL_EXTRA_RULES = (
    ("upstream-parity", "scripts/rules/verify_upstream_parity.py"),
    ("upstream-native", "scripts/rules/verify_upstream_native.py"),
    ("upstream-domain-oracle", "scripts/rules/verify_upstream_domain_oracle.py"),
    ("upstream-ratchet", "scripts/rules/verify_upstream_ratchet.py"),
    ("upstream-ledger", "scripts/rules/verify_upstream_ledger.py"),
    ("upstream-surfaces", "scripts/rules/verify_upstream_surfaces.py"),
    ("regression-core-layering", "scripts/rules/verify_regression_core_layering.py"),
    ("harness-primitives-gate", "scripts/rules/harness_primitives_gate.py"),
    ("known-defects-ratchet", "scripts/rules/check_known_defects_ratchet.py"),
    ("test-service-identities", "scripts/rules/verify_test_service_identities.py"),
)

OPTIONAL_RULES = (
    ("guard-selftests", "scripts/rules/verify_guard_selftests.py"),
    ("scripts-inventory", "scripts/rules/verify_scripts_inventory.py"),
    ("rubric-predicate-coverage", "scripts/rules/check_rubric_predicate_coverage.py"),
    ("regression-fact-provenance", "scripts/rules/verify_regression_fact_provenance.py"),
    ("regression-oracle-producers", "scripts/rules/verify_regression_oracle_producers.py"),
    ("regression-related-results-arity", "scripts/rules/verify_regression_related_results_arity.py"),
    ("regression-element-targeting", "scripts/rules/verify_regression_element_targeting.py"),
    ("preparation-no-judgement", "scripts/rules/check_preparation_no_judgement.py"),
    ("precondition-contract-alignment", "scripts/rules/check_precondition_contract_alignment.py"),
    ("operation-evidence-payloads", "scripts/rules/verify_operation_evidence_payloads.py"),
    ("orphan-verbs", "scripts/rules/check_orphan_verbs.py"),
    ("one-verb-one-action", "scripts/rules/check_one_verb_one_action.py"),
)


_FP_SKIP_DIRS = frozenset(
    {".git", "build", ".gradle", ".cxx", "prebuilt", "vendor", "__pycache__", "TestEvidence", ".scratch"}
)


def fingerprint_paths(
    root: Path,
    rel_paths: tuple[str, ...],
    *,
    include_git_head: bool = False,
) -> str:
    h = hashlib.sha256()
    for rel_str in rel_paths:
        target = root / rel_str
        if target.is_file():
            st = target.stat()
            h.update(f"F:{rel_str}:{st.st_mtime_ns}:{st.st_size}\n".encode("utf-8"))
        elif target.is_dir():
            for dirpath, dirnames, filenames in os.walk(target):
                dirnames[:] = sorted(d for d in dirnames if d not in _FP_SKIP_DIRS)
                rel_dir = os.path.relpath(dirpath, root).replace(os.sep, "/")
                if rel_dir == ".":
                    rel_dir = ""
                for name in sorted(filenames):
                    full = os.path.join(dirpath, name)
                    try:
                        st = os.stat(full)
                    except OSError:
                        continue
                    rel_file = f"{rel_dir}/{name}" if rel_dir else name
                    h.update(f"F:{rel_file}:{st.st_mtime_ns}:{st.st_size}\n".encode("utf-8"))
    if include_git_head:
        git_entry = root / ".git"
        git_dir: Path | None = None
        if git_entry.is_dir():
            git_dir = git_entry
        elif git_entry.is_file():
            raw = git_entry.read_text(encoding="utf-8", errors="ignore").strip()
            if raw.startswith("gitdir:"):
                cand = Path(raw.split(":", 1)[1].strip())
                git_dir = cand if cand.is_absolute() else (root / cand).resolve()
        if git_dir is not None:
            head_file = git_dir / "HEAD"
            if head_file.is_file():
                head_text = head_file.read_text(encoding="utf-8", errors="ignore").strip()
                h.update(f"HEAD:{head_text}\n".encode("utf-8"))
                if head_text.startswith("ref:"):
                    ref_rel = head_text.split(":", 1)[1].strip()
                    ref_file = git_dir / ref_rel
                    if ref_file.is_file():
                        h.update(f"REF:{ref_file.read_text(encoding='utf-8', errors='ignore').strip()}\n".encode("utf-8"))
    return "sha256:" + h.hexdigest()


def _source_fingerprint(root: Path, code_only: bool = True) -> str:
    if code_only:
        return fingerprint_paths(
            root,
            ("app/src", "core", "feature", "scene", "scripts/rules", "config"),
        )
    return fingerprint_paths(
        root,
        (
            "app/src",
            "core",
            "feature",
            "scene",
            "scripts",
            "config",
            "regression",
            "formal",
            "docs/EXECUTION_PLAN.md",
            ".pico",
        ),
        include_git_head=True,
    )


def active_rules(root: Path, code_only: bool) -> list[tuple[str, Path]]:
    chosen = list(CODE_ONLY_RULES)
    if not code_only:
        chosen.extend(FULL_EXTRA_RULES)
        for name, rel in OPTIONAL_RULES:
            if (root / rel).is_file():
                chosen.append((name, rel))
    return [(name, root / rel) for name, rel in chosen if (root / rel).is_file()]


def _run_one_rule(
    root: Path,
    idx: int,
    name: str,
    script: Path,
    extra_env: dict[str, str] | None = None,
) -> tuple[int, str, bool, Any, dict[str, Any], str]:
    t0 = time.monotonic()
    env = None
    if extra_env:
        env = os.environ.copy()
        env.update(extra_env)
    proc = subprocess.run(
        [sys.executable, str(script)],
        cwd=root,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    ms = int((time.monotonic() - t0) * 1000)
    combined = (proc.stdout + "\n" + proc.stderr).strip()
    ok = proc.returncode == 0
    matched_known = None if ok else known.checker_matching(root, name, combined)
    check_entry = {
        "name": name,
        "script": script.relative_to(root).as_posix(),
        "ok": ok,
        "known": matched_known is not None,
        "durationMs": ms,
        "exitCode": proc.returncode,
        "output": combined[-800:],
    }
    return idx, name, ok, matched_known, check_entry, combined


def run_static(
    root: Path,
    code_only: bool = False,
    gate: bool = False,
    as_json: bool = False,
    use_cache: bool = False,
) -> tuple[int, dict[str, Any]]:
    cache_enabled = gate or use_cache
    cache_name = "static-gate.json" if gate else ("static-code-only.json" if code_only else "static-full.json")
    cache_file = root / ".scratch/console" / cache_name
    fp = _source_fingerprint(root, code_only=code_only) if cache_enabled else ""
    if cache_enabled and fp and cache_file.is_file():
        try:
            cached = json.loads(cache_file.read_text(encoding="utf-8"))
            if cached.get("fingerprint") == fp and cached.get("verdict") == "passed":
                if gate:
                    payload = {"tier": "static", "verdict": "passed", "cached": True, "fingerprint": fp, "checks": []}
                    if not as_json:
                        print("PASS static --code-only --gate (cached)")
                    return EXIT_OK, payload
                cached_payload = cached.get("payload")
                if isinstance(cached_payload, dict) and isinstance(cached_payload.get("checks"), list):
                    replay_checks = [dict(c, durationMs=0, cached=True) for c in cached_payload["checks"]]
                    payload = dict(cached_payload)
                    payload["durationMs"] = 0
                    payload["cached"] = True
                    payload["fingerprint"] = fp
                    payload["checks"] = replay_checks
                    out_name = "code-only.json" if code_only else "last-run.json"
                    write_json(root / "TestEvidence/console/static" / out_name, payload)
                    if not as_json:
                        for c in replay_checks:
                            print(f"PASS {c['name']} (0 ms, cached)")
                    return EXIT_OK, payload
        except Exception:
            pass

    started = time.monotonic()
    rules = active_rules(root, code_only=code_only)
    checks: list[dict[str, Any]] = []
    red_failures: list[str] = []
    known_failures: list[str] = []

    ordered_results: list[tuple[int, str, bool, Any, dict[str, Any], str] | None] = [None] * len(rules)
    if rules:
        schedule = sorted(
            enumerate(rules),
            key=lambda item: (-_RULE_COST_WEIGHT.get(item[1][0], 30), item[0]),
        )
        cpus = max(4, os.cpu_count() or 4)
        has_selftests = any(name == "guard-selftests" for name, _ in rules)
        if has_selftests and len(rules) > 1:
            selftest_workers = max(2, cpus // 2)
            max_workers = min(len(rules), max(2, cpus - selftest_workers + 1))
            selftest_env = {"ENCHRON_GUARD_SELFTEST_WORKERS": str(selftest_workers)}
        else:
            max_workers = min(len(rules), cpus)
            selftest_env = None
        with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as pool:
            futures = [
                pool.submit(
                    _run_one_rule,
                    root,
                    idx,
                    name,
                    script,
                    selftest_env if name == "guard-selftests" else None,
                )
                for idx, (name, script) in schedule
            ]
            for fut in concurrent.futures.as_completed(futures):
                res = fut.result()
                ordered_results[res[0]] = res

    for res in ordered_results:
        assert res is not None
        _, name, ok, matched_known, check_entry, combined = res
        if not ok:
            if matched_known is not None:
                known_failures.append(name)
            else:
                red_failures.append(name)
        checks.append(check_entry)
        if not as_json:
            ms = check_entry["durationMs"]
            status = "PASS" if ok else ("KNOWN" if matched_known is not None else "FAIL")
            print(f"{status} {name} ({ms} ms)")
            if not ok and combined:
                print(combined, file=sys.stderr)

    duration_ms = int((time.monotonic() - started) * 1000)
    if not red_failures and not known_failures:
        verdict = "passed"
        exit_code = EXIT_OK
    elif not red_failures and known_failures:
        verdict = "known"
        exit_code = EXIT_KNOWN
    else:
        verdict = "failed"
        exit_code = EXIT_TERMINAL

    payload: dict[str, Any] = {
        "tier": "static",
        "mode": "code-only" if code_only else "full",
        "verdict": verdict,
        "durationMs": duration_ms,
        "total": len(checks),
        "failed": red_failures,
        "knownFailed": known_failures,
        "checks": checks,
    }
    out_name = "code-only.json" if code_only else "last-run.json"
    write_json(root / "TestEvidence/console/static" / out_name, payload)
    if cache_enabled and fp and verdict == "passed":
        write_json(cache_file, {"fingerprint": fp, "verdict": "passed", "payload": payload})
    return exit_code, payload
