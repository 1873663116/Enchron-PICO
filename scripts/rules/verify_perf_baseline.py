#!/usr/bin/env python3
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
PERF_MATRIX_PATH = REPO_ROOT / "config/perf/perf_matrix.json"
SIMULATOR_BASELINE_PATH = REPO_ROOT / "config/perf/simulator-baseline.json"
DEVICE_BASELINE_PATH = REPO_ROOT / "config/perf/device-baseline.json"

LANE_BASELINE_CAPABILITIES: dict[str, frozenset[str]] = {
    "simulator": frozenset({"emulator"}),
    "device": frozenset({"emulator", "space-pro"}),
}


def load_matrix_operations(matrix_path: Path = PERF_MATRIX_PATH) -> dict[str, dict[str, Any]]:
    doc = json.loads(matrix_path.read_text(encoding="utf-8"))
    ops = doc.get("operations")
    if not isinstance(ops, dict):
        raise ValueError(f"{matrix_path}: missing operations mapping")
    return ops


def derive_allowed_blocked_ops(
    matrix_ops: dict[str, dict[str, Any]],
    lane: str,
) -> frozenset[str]:
    lane_key = str(lane).strip().lower()
    base_caps = LANE_BASELINE_CAPABILITIES.get(lane_key, frozenset({"emulator"}))
    allowed: set[str] = set()
    for op_id, entry in matrix_ops.items():
        if not isinstance(entry, dict):
            continue
        lanes = entry.get("lanes")
        req_caps = entry.get("requiredCapabilities")
        lane_list = [str(item) for item in lanes] if isinstance(lanes, list) else []
        cap_set = {str(item) for item in req_caps} if isinstance(req_caps, list) else set()
        if lane_key not in lane_list or bool(cap_set - base_caps):
            allowed.add(op_id)
    return frozenset(allowed)


def _require_int(mapping: dict[str, Any], key: str, *, context: str, failures: list[str]) -> int | None:
    if key not in mapping:
        failures.append(f"{context}: missing required integer field {key}")
        return None
    raw = mapping[key]
    if isinstance(raw, bool) or not isinstance(raw, int):
        failures.append(f"{context}: {key}={raw!r} is not an integer")
        return None
    return raw


def _require_number(mapping: dict[str, Any], key: str, *, context: str, failures: list[str]) -> float | None:
    if key not in mapping:
        failures.append(f"{context}: missing required numeric field {key}")
        return None
    raw = mapping[key]
    if isinstance(raw, bool) or not isinstance(raw, (int, float)):
        failures.append(f"{context}: {key}={raw!r} is not numeric")
        return None
    return float(raw)


def validate_baseline_document(
    doc: dict[str, Any],
    *,
    expected_op_ids: set[str],
    allowed_blocked_ops: frozenset[str],
    label: str,
) -> list[str]:
    failures: list[str] = []
    ops = doc.get("operations")
    if not isinstance(ops, dict):
        return [f"{label}: missing operations dictionary"]

    actual_op_ids = set(ops.keys())
    missing = sorted(expected_op_ids - actual_op_ids)
    extra = sorted(actual_op_ids - expected_op_ids)
    if missing:
        failures.append(f"{label}: missing operations: {', '.join(missing)}")
    if extra:
        failures.append(f"{label}: unexpected operations: {', '.join(extra)}")

    summary = doc.get("summary")
    if not isinstance(summary, dict):
        failures.append(f"{label}: missing summary object")
    else:
        for zero_field in ("hardViolation", "wasteBound", "instrumentFault", "errorsTotal"):
            val = _require_int(summary, zero_field, context=f"{label}.summary", failures=failures)
            if val is not None and val != 0:
                failures.append(f"{label}: summary.{zero_field}={val} != 0")
        total_ops = _require_int(summary, "totalOperations", context=f"{label}.summary", failures=failures)
        if total_ops is not None and total_ops != len(expected_op_ids):
            failures.append(f"{label}: summary.totalOperations={total_ops} != {len(expected_op_ids)}")

    converged_count = 0
    blocked_count = 0
    for op_id in sorted(expected_op_ids & actual_op_ids):
        rec = ops[op_id]
        if not isinstance(rec, dict):
            failures.append(f"{label}: {op_id} record is not an object")
            continue
        verdict = rec.get("verdict")
        if not isinstance(verdict, str) or not verdict:
            failures.append(f"{label}: {op_id} missing string verdict")
            continue
        op_errors = _require_int(rec, "errors", context=f"{label}.{op_id}", failures=failures)
        if verdict == "BLOCKED":
            blocked_count += 1
            if op_id not in allowed_blocked_ops:
                failures.append(f"{label}: {op_id} is BLOCKED outside allowed capability set")
            reason = rec.get("blockedReason")
            if not isinstance(reason, str) or not reason.strip():
                failures.append(f"{label}: {op_id} is BLOCKED without blockedReason")
        elif verdict == "CONVERGED":
            converged_count += 1
            if op_errors is not None and op_errors != 0:
                failures.append(f"{label}: {op_id} has errors={op_errors} != 0")
            work_proof = _require_number(rec, "workProof", context=f"{label}.{op_id}", failures=failures)
            if work_proof is not None and work_proof <= 0.0:
                failures.append(f"{label}: {op_id} has non-positive workProof={work_proof}")
        else:
            failures.append(f"{label}: {op_id} has non-converged verdict={verdict!r}")

    if isinstance(summary, dict):
        summary_converged = _require_int(summary, "converged", context=f"{label}.summary", failures=failures)
        if summary_converged is not None and summary_converged != converged_count:
            failures.append(
                f"{label}: summary.converged={summary_converged} != counted {converged_count}"
            )
        summary_blocked = _require_int(summary, "blocked", context=f"{label}.summary", failures=failures)
        if summary_blocked is not None and summary_blocked != blocked_count:
            failures.append(
                f"{label}: summary.blocked={summary_blocked} != counted {blocked_count}"
            )
    return failures


def verify_repository_baselines(
    *,
    matrix_path: Path = PERF_MATRIX_PATH,
    simulator_path: Path = SIMULATOR_BASELINE_PATH,
    device_path: Path = DEVICE_BASELINE_PATH,
) -> list[str]:
    if not matrix_path.is_file():
        return [f"missing perf matrix: {matrix_path}"]
    matrix_ops = load_matrix_operations(matrix_path)
    expected_op_ids = set(matrix_ops.keys())
    if len(expected_op_ids) != 59:
        return [f"perf_matrix.json contains {len(expected_op_ids)} operations, expected 59"]

    failures: list[str] = []
    if not simulator_path.is_file():
        failures.append(f"missing simulator baseline: {simulator_path}")
    else:
        sim_doc = json.loads(simulator_path.read_text(encoding="utf-8"))
        failures.extend(
            validate_baseline_document(
                sim_doc,
                expected_op_ids=expected_op_ids,
                allowed_blocked_ops=derive_allowed_blocked_ops(matrix_ops, "simulator"),
                label="simulator-baseline",
            )
        )

    if device_path.is_file():
        dev_doc = json.loads(device_path.read_text(encoding="utf-8"))
        failures.extend(
            validate_baseline_document(
                dev_doc,
                expected_op_ids=expected_op_ids,
                allowed_blocked_ops=derive_allowed_blocked_ops(matrix_ops, "device"),
                label="device-baseline",
            )
        )
    return failures


def main() -> int:
    failures = verify_repository_baselines()
    if failures:
        for line in failures:
            print(f"FAIL verify_perf_baseline: {line}", file=sys.stderr)
        return 1
    print("PASS verify_perf_baseline: 59-operation simulator baseline converged")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
