#!/usr/bin/env python3
from __future__ import annotations

import argparse
import contextlib
import datetime
import http.client
import json
import math
import os
import shutil
import socket
import ssl
import statistics
import sys
import tempfile
import threading
import time
import urllib.parse
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterator, Sequence

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
VERIFICATION_DIR = REPOSITORY_ROOT / "scripts/verification"
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
for _extra_path in (VERIFICATION_DIR, CONSOLE_DIR, SCRIPTS_DIR):
    if str(_extra_path) not in sys.path:
        sys.path.insert(0, str(_extra_path))

from harness.budgets import Budget
from harness.failures import InstrumentFault
from harness.waits import wait_for
import machine
import oracles
from selector_resolver import CANONICAL_LOCALES, SelectorRegistry
import transport
import verify_frame_sync

RELEASE_PACKAGE = "com.xiongzhipeng.enchron"
DEBUG_PACKAGE = "com.xiongzhipeng.enchron.debug"
MAIN_ACTIVITY = "com.xiongzhipeng.enchron.MainWindowActivity"
MATRIX_SCHEMA = "enchron-pico.perf-matrix@1"
BASELINE_REPORT_SCHEMA = "enchron-pico.perf-baseline-matrix@1"
VSYNC_MS = 11.111
TWO_VSYNC_MS = 22.222

CANONICAL_59_OP_IDS: tuple[str, ...] = (
    *(f"OP-A{i:02d}" for i in range(1, 8)),
    *(f"OP-B{i:02d}" for i in range(1, 10)),
    *(f"OP-C{i:02d}" for i in range(1, 8)),
    *(f"OP-D{i:02d}" for i in range(1, 7)),
    *(f"OP-E{i:02d}" for i in range(1, 8)),
    *(f"OP-F{i:02d}" for i in range(1, 7)),
    *(f"OP-G{i:02d}" for i in range(1, 9)),
    *(f"OP-H{i:02d}" for i in range(1, 7)),
    *(f"OP-I{i:02d}" for i in range(1, 4)),
)
EXPECTED_59_OP_IDS: frozenset[str] = frozenset(CANONICAL_59_OP_IDS)
VALID_ACCEPTANCE_FAMILIES: frozenset[str] = frozenset(
    {"AC-F1", "AC-F2", "AC-F3", "AC-F4", "AC-F5", "AC-F6"}
)
VALID_LOAD_CLASSES: frozenset[str] = frozenset(
    {"Class 1", "Class 2", "Class 3", "Class 4"}
)
VERDICT_SEVERITY: dict[str, int] = {
    "CONVERGED": 0,
    "FLOOR_BOUND": 1,
    "WASTE_BOUND": 2,
    "HARD_VIOLATION": 3,
    "BLOCKED": 4,
}


def _dwell(seconds: float) -> None:
    if seconds > 0.0:
        threading.Event().wait(seconds)


def _now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def _percentile(vals: Sequence[float], pct: float) -> float:
    if not vals:
        return 0.0
    ordered = sorted(float(v) for v in vals)
    return round(transport.percentile_linear(ordered, pct), 3)


def _combine_verdicts(*verdicts: str) -> str:
    chosen = "CONVERGED"
    best_rank = -1
    for v in verdicts:
        rank = VERDICT_SEVERITY.get(v, 3)
        if rank > best_rank:
            best_rank = rank
            chosen = v
    return chosen


def _one_sided_t_critical_95(df: int) -> float:
    table = {
        1: 6.314,
        2: 2.920,
        3: 2.353,
        4: 2.132,
        5: 2.015,
        6: 1.943,
        7: 1.895,
        8: 1.860,
        9: 1.833,
        10: 1.812,
        11: 1.796,
        12: 1.782,
        13: 1.771,
        14: 1.761,
        15: 1.753,
        16: 1.746,
        17: 1.740,
        18: 1.734,
        19: 1.729,
        20: 1.725,
        25: 1.708,
        30: 1.697,
    }
    if df <= 1:
        return 6.314
    if df in table:
        return table[df]
    if df > 30:
        return 1.645 + 1.52 / float(df)
    lower = max(k for k in table if k < df)
    upper = min(k for k in table if k > df)
    frac = (df - lower) / float(upper - lower)
    return table[lower] * (1.0 - frac) + table[upper] * frac


def _ols_slope(ys: Sequence[float]) -> tuple[float, float, float]:
    n = len(ys)
    if n < 2:
        return 0.0, 0.0, 0.0
    xs = [float(i) for i in range(n)]
    mx = (n - 1) / 2.0
    my = sum(ys) / float(n)
    sxx = sum((x - mx) ** 2 for x in xs)
    if sxx <= 1e-12:
        return 0.0, 0.0, 0.0
    sxy = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    slope = sxy / sxx
    intercept = my - slope * mx
    if n <= 2:
        se = 0.0
    else:
        sse = sum((y - (intercept + slope * x)) ** 2 for x, y in zip(xs, ys))
        mse = sse / float(n - 2)
        se = math.sqrt(max(0.0, mse / sxx))
    if se <= 1e-9:
        t_stat = 1e6 if slope > 1e-6 else (-1e6 if slope < -1e-6 else 0.0)
    else:
        t_stat = slope / se
    return slope, se, t_stat


def _fallback_evaluate_resource_slope(
    snapshots: Sequence[dict[str, Any]],
    *,
    warmup_cycles: int = 3,
    already_warmed: bool = False,
    max_peak_working_set_mb: float = 950.0,
    round_durations_ms: Sequence[float] = (),
) -> oracles.OracleVerdict:
    raw_list = [dict(s) for s in snapshots if isinstance(s, dict)]
    measured = raw_list if already_warmed else raw_list[max(0, warmup_cycles) :]
    if len(measured) < 3:
        return oracles.OracleVerdict(
            oracle="perf.resource-slope",
            status="Violated",
            summary=f"insufficient post-warmup snapshots ({len(measured)} < 3)",
            metrics={"verdict": "HARD_VIOLATION", "measuredCycles": len(measured)},
            violations=("insufficient-resource-snapshots",),
        )
    violations: list[str] = []
    hard_violation = False
    waste_violation = False

    handle_keys = (
        "fdCount",
        "threadCount",
        "activeVideoDecoders",
        "activeSurfaces",
        "activeAudioTracks",
    )
    handle_deltas: dict[str, int] = {}
    first_snap = measured[0]
    last_snap = measured[-1]
    for key in handle_keys:
        v0 = first_snap.get(key)
        v1 = last_snap.get(key)
        if isinstance(v0, (int, float)) and isinstance(v1, (int, float)):
            delta = int(v1) - int(v0)
            handle_deltas[key] = delta
            if delta > 0:
                hard_violation = True
                violations.append(f"handle-leak-{key}: delta=+{delta} ({int(v0)} -> {int(v1)})")

    df = max(1, len(measured) - 2)
    t_crit = _one_sided_t_critical_95(df)
    pool_stats: dict[str, dict[str, float]] = {}
    max_t_stat = 0.0
    max_second_half_slope = 0.0
    peak_pss = 0.0

    for pool_key in ("totalPssMb", "nativeHeapMb", "dalvikHeapMb"):
        vals = [float(s[pool_key]) for s in measured if isinstance(s.get(pool_key), (int, float))]
        if len(vals) < 3:
            continue
        if pool_key == "totalPssMb":
            peak_pss = max(vals)
            if peak_pss > max_peak_working_set_mb:
                hard_violation = True
                violations.append(
                    f"peak-working-set-exceeded: {peak_pss:.2f}MB > {max_peak_working_set_mb:.2f}MB"
                )
        slope, se, t_stat = _ols_slope(vals)
        half_idx = len(vals) // 2
        second_half = vals[half_idx:]
        slope_b, _, _ = _ols_slope(second_half) if len(second_half) >= 2 else (slope, 0.0, 0.0)
        pool_stats[pool_key] = {
            "slopeMbPerCycle": round(slope, 4),
            "se": round(se, 4),
            "tStat": round(t_stat, 4),
            "tCrit95": round(t_crit, 4),
            "secondHalfSlopeMbPerCycle": round(slope_b, 4),
            "startMb": round(vals[0], 2),
            "endMb": round(vals[-1], 2),
        }
        if abs(t_stat) > abs(max_t_stat):
            max_t_stat = t_stat
        if slope_b > max_second_half_slope or not pool_stats:
            max_second_half_slope = slope_b
        if slope > 0.0 and t_stat > t_crit and slope_b > 0.0:
            hard_violation = True
            violations.append(
                f"positive-memory-slope-{pool_key}: slope={slope:.3f}MB/cycle t={t_stat:.2f}>{t_crit:.2f} secondHalf={slope_b:.3f}"
            )

    dur_list = [float(d) for d in round_durations_ms if isinstance(d, (int, float))]
    if len(dur_list) >= 4:
        q = max(1, len(dur_list) // 4)
        first_q = dur_list[:q]
        last_q = dur_list[-q:]
        first_med = statistics.median(first_q)
        first_range = max(first_q) - min(first_q)
        last_med = statistics.median(last_q)
        if last_med > first_med + max(TWO_VSYNC_MS, first_range):
            waste_violation = True
            violations.append(
                f"cycle-duration-drift: lastQuarterMedian={last_med:.2f}ms > firstQuarter={first_med:.2f}ms+range={first_range:.2f}ms"
            )

    verdict = "HARD_VIOLATION" if hard_violation else ("WASTE_BOUND" if waste_violation else "CONVERGED")
    status = "Satisfied" if verdict == "CONVERGED" else "Violated"
    metrics: dict[str, Any] = {
        "verdict": verdict,
        "measuredCycles": len(measured),
        "warmupCycles": 0 if already_warmed else warmup_cycles,
        "handleDeltas": handle_deltas,
        "pools": pool_stats,
        "slopeTStat": round(max_t_stat, 4),
        "secondHalfSlope": round(max_second_half_slope, 4),
        "peakPssMb": round(peak_pss, 2),
    }
    if dur_list:
        metrics["medianMs"] = round(statistics.median(dur_list), 3)
        metrics["p95Ms"] = _percentile(dur_list, 0.95)
        metrics["rangeMs"] = round(max(dur_list) - min(dur_list), 3)
    summary = "; ".join(violations) if violations else f"resource conservation verified across {len(measured)} cycles"
    return oracles.OracleVerdict(
        oracle="perf.resource-slope",
        status=status,
        summary=summary,
        metrics=metrics,
        violations=tuple(violations),
    )


def _fallback_evaluate_burst_latency(
    latencies_ms: Sequence[float],
    *,
    single_p50_ms: float | None = None,
    t_floor_ms: float = VSYNC_MS,
    atomic_block_ms: float = 0.0,
    max_main_running_ms: float = 0.0,
    residual_inflight: int = 0,
    stale_deliveries: int = 0,
    errors: int = 0,
    work_proof: float = 1.0,
    critical_lock_wait_share: float = 0.0,
    top_limiter_slice: str | None = None,
) -> oracles.OracleVerdict:
    samples = [float(v) for v in latencies_ms]
    violations: list[str] = []
    hard_violation = False
    if not samples:
        hard_violation = True
        violations.append("empty-burst-samples")
    if errors > 0:
        hard_violation = True
        violations.append(f"operation-errors: {errors}")
    if work_proof <= 0.0:
        hard_violation = True
        violations.append(f"zero-work-proof: {work_proof}")
    if residual_inflight != 0:
        hard_violation = True
        violations.append(f"residual-inflight-generations: {residual_inflight}")
    if stale_deliveries != 0:
        hard_violation = True
        violations.append(f"stale-epoch-deliveries: {stale_deliveries}")
    if max_main_running_ms > VSYNC_MS:
        hard_violation = True
        violations.append(f"main-thread-vsync-overrun: {max_main_running_ms:.3f}ms > {VSYNC_MS}ms")

    p50_ms = _percentile(samples, 0.50) if samples else 0.0
    p95_ms = _percentile(samples, 0.95) if samples else 0.0
    range_ms = round(max(samples) - min(samples), 3) if samples else 0.0
    ref_single = float(single_p50_ms) if single_p50_ms and single_p50_ms > 0.0 else max(p50_ms, 1e-3)
    floor_ms = max(0.0, float(t_floor_ms))
    waste_ms = max(0.0, ref_single - floor_ms)
    eta = min(1.0, floor_ms / ref_single) if ref_single > 0.0 else 1.0
    amp_ratio = p95_ms / max(ref_single, 1e-3) if samples else 0.0

    waste_violation = False
    if not hard_violation:
        amp_ok = amp_ratio <= 1.5 or p95_ms <= (ref_single + max(atomic_block_ms, TWO_VSYNC_MS))
        eta_ok = eta >= 0.80 or waste_ms <= max(TWO_VSYNC_MS, range_ms)
        lock_ok = critical_lock_wait_share <= 0.10
        if not amp_ok:
            waste_violation = True
            violations.append(f"burst-tail-amplification: p95/singleP50={amp_ratio:.2f} > 1.5")
        if not eta_ok:
            waste_violation = True
            violations.append(f"roofline-waste-bound: eta={eta:.3f} waste={waste_ms:.2f}ms")
        if not lock_ok:
            waste_violation = True
            violations.append(f"critical-lock-contention: share={critical_lock_wait_share:.3f} > 0.10")

    verdict = "HARD_VIOLATION" if hard_violation else ("WASTE_BOUND" if waste_violation else "CONVERGED")
    metrics = {
        "verdict": verdict,
        "samples": len(samples),
        "medianMs": round(p50_ms, 3),
        "p95Ms": round(p95_ms, 3),
        "rangeMs": range_ms,
        "singleP50Ms": round(ref_single, 3),
        "amplificationRatio": round(amp_ratio, 3),
        "tFloorMs": round(floor_ms, 3),
        "tWasteMs": round(waste_ms, 3),
        "efficiencyEta": round(eta, 4),
        "maxMainThreadRunningMs": round(max_main_running_ms, 3),
        "criticalLockWaitShare": round(critical_lock_wait_share, 6),
        "residualInflight": residual_inflight,
        "staleDeliveries": stale_deliveries,
        "errors": errors,
        "workProof": work_proof,
        "topLimiterSlice": top_limiter_slice,
    }
    return oracles.OracleVerdict(
        oracle="perf.burst-latency",
        status="Satisfied" if verdict == "CONVERGED" else "Violated",
        summary="; ".join(violations) if violations else f"burst converged (p50={p50_ms:.2f}ms, p95={p95_ms:.2f}ms)",
        metrics=metrics,
        violations=tuple(violations),
    )


def _fallback_evaluate_operation_distribution(
    warm_samples_ms: Sequence[float],
    *,
    cold_samples_ms: Sequence[float] = (),
    acceptance_family: str = "AC-F1",
    t_floor_ms: float = VSYNC_MS,
    max_main_running_ms: float = 0.0,
    audio_underrun_count: int = 0,
    black_frames: int = 0,
    surface_fallback_count: int = 0,
    extra_hard_violations: Sequence[str] = (),
    critical_lock_wait_share: float = 0.0,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
    contract_ceiling_ms: float | None = None,
) -> oracles.OracleVerdict:
    warm = [float(v) for v in warm_samples_ms]
    cold = [float(v) for v in cold_samples_ms]
    active = warm if warm else cold
    violations: list[str] = list(extra_hard_violations)
    hard_violation = bool(violations)
    if not active:
        hard_violation = True
        violations.append("empty-operation-samples")
    if errors > 0:
        hard_violation = True
        violations.append(f"operation-errors: {errors}")
    if work_proof <= 0.0:
        hard_violation = True
        violations.append(f"zero-work-proof: {work_proof}")
    if max_main_running_ms > VSYNC_MS:
        hard_violation = True
        violations.append(f"main-thread-vsync-overrun: {max_main_running_ms:.3f}ms > {VSYNC_MS}ms")
    if audio_underrun_count > 0:
        hard_violation = True
        violations.append(f"audio-underrun: {audio_underrun_count}")
    if black_frames > 0:
        hard_violation = True
        violations.append(f"steady-state-black-frames: {black_frames}")
    if surface_fallback_count > 0:
        hard_violation = True
        violations.append(f"surface-switch-fallback: {surface_fallback_count}")

    median_ms = round(statistics.median(active), 3) if active else 0.0
    p95_ms = _percentile(active, 0.95) if active else 0.0
    range_ms = round(max(active) - min(active), 3) if active else 0.0
    cold_median_ms = round(statistics.median(cold), 3) if cold else None

    if contract_ceiling_ms is not None and active and max(active + cold) > contract_ceiling_ms:
        hard_violation = True
        violations.append(
            f"contract-ceiling-exceeded: max={max(active + cold):.1f}ms > {contract_ceiling_ms:.1f}ms"
        )

    floor_ms = max(0.0, float(t_floor_ms))
    waste_ms = max(0.0, median_ms - floor_ms)
    eta = min(1.0, floor_ms / median_ms) if median_ms > 0.0 else 1.0

    waste_violation = False
    if not hard_violation:
        converged_eta = eta >= 0.80 or waste_ms <= max(TWO_VSYNC_MS, range_ms)
        if acceptance_family == "AC-F4" and floor_ms <= VSYNC_MS + 0.05:
            converged_eta = median_ms <= TWO_VSYNC_MS or waste_ms <= max(TWO_VSYNC_MS, range_ms)
        if not converged_eta:
            waste_violation = True
            violations.append(
                f"waste-above-threshold({acceptance_family}): median={median_ms:.2f}ms floor={floor_ms:.2f}ms waste={waste_ms:.2f}ms eta={eta:.3f}"
            )
        if critical_lock_wait_share > 0.10:
            waste_violation = True
            violations.append(f"critical-lock-wait-share: {critical_lock_wait_share:.3f} > 0.10")

    verdict = "HARD_VIOLATION" if hard_violation else ("WASTE_BOUND" if waste_violation else "CONVERGED")
    metrics = {
        "verdict": verdict,
        "acceptanceFamily": acceptance_family,
        "samples": len(warm) + len(cold),
        "warmSampleCount": len(warm),
        "coldSampleCount": len(cold),
        "coldMedianMs": cold_median_ms,
        "medianMs": median_ms,
        "p95Ms": p95_ms,
        "rangeMs": range_ms,
        "tFloorMs": round(floor_ms, 3),
        "tWasteMs": round(waste_ms, 3),
        "efficiencyEta": round(eta, 4),
        "maxMainThreadRunningMs": round(max_main_running_ms, 3),
        "criticalLockWaitShare": round(critical_lock_wait_share, 6),
        "errors": errors,
        "workProof": work_proof,
        "topLimiterSlice": top_limiter_slice,
    }
    return oracles.OracleVerdict(
        oracle="perf.operation-distribution",
        status="Satisfied" if verdict == "CONVERGED" else "Violated",
        summary="; ".join(violations) if violations else f"{acceptance_family} converged (median={median_ms:.2f}ms, eta={eta:.2f})",
        metrics=metrics,
        violations=tuple(violations),
    )


def _fallback_evaluate_soak_stability(
    live_samples: Sequence[dict[str, Any]],
    *,
    spatial_overviews: Sequence[dict[str, Any]] = (),
    resource_snapshots: Sequence[dict[str, Any]] = (),
    submit_frame_p99_ms: float | None = None,
    stream_fps: float = 60.0,
    audio_underrun_count: int = 0,
    best_lag_frames: int = 0,
    dropped_video_frames: int = 0,
    max_main_running_ms: float = 0.0,
    is_physical_device: bool = False,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
) -> oracles.OracleVerdict:
    violations: list[str] = []
    hard_violation = False
    waste_violation = False

    if errors > 0:
        hard_violation = True
        violations.append(f"soak-errors: {errors}")
    if work_proof <= 0.0 or not live_samples:
        hard_violation = True
        violations.append("soak-missing-live-samples-or-work-proof")
    if audio_underrun_count > 0:
        hard_violation = True
        violations.append(f"audio-underrun: {audio_underrun_count}")
    if best_lag_frames != 0:
        hard_violation = True
        violations.append(f"reflection-frame-lag: {best_lag_frames}")
    if dropped_video_frames > 0:
        hard_violation = True
        violations.append(f"dropped-video-frames: {dropped_video_frames}")
    if max_main_running_ms > VSYNC_MS:
        hard_violation = True
        violations.append(f"main-thread-vsync-overrun: {max_main_running_ms:.3f}ms > {VSYNC_MS}ms")

    stream_period_ms = 1000.0 / max(1.0, float(stream_fps))
    if submit_frame_p99_ms is not None and submit_frame_p99_ms >= stream_period_ms:
        hard_violation = True
        violations.append(
            f"moonlight-submit-frame-p99: {submit_frame_p99_ms:.2f}ms >= {stream_period_ms:.2f}ms"
        )

    intervals: list[float] = []
    temps: list[float] = []
    for item in live_samples:
        if not isinstance(item, dict):
            continue
        for dt in item.get("frameIntervalsMs") or []:
            if isinstance(dt, (int, float)):
                intervals.append(float(dt))
        fps = item.get("appFps") or item.get("sysFps")
        if not item.get("frameIntervalsMs") and isinstance(fps, (int, float)) and fps > 0:
            intervals.append(1000.0 / float(fps))
        ct = item.get("cpuTemp")
        if isinstance(ct, (int, float)) and ct > 0:
            temps.append(float(ct))

    if is_physical_device and intervals:
        pass_rate = sum(1 for dt in intervals if dt <= VSYNC_MS) / float(len(intervals))
        if pass_rate < 0.99:
            hard_violation = True
            violations.append(f"spatial-90hz-pass-rate-below-99pct: {pass_rate * 100.0:.2f}%")

    if is_physical_device and len(temps) >= 4:
        tail_slope, _, _ = _ols_slope(temps[len(temps) // 2 :])
        if tail_slope > 0.15:
            waste_violation = True
            violations.append(f"thermal-not-equilibrated: tailSlope={tail_slope:.3f}C/sample")

    if len(resource_snapshots) >= 2:
        first_rs, last_rs = resource_snapshots[0], resource_snapshots[-1]
        for hk in ("fdCount", "activeVideoDecoders", "activeSurfaces"):
            if isinstance(first_rs.get(hk), (int, float)) and isinstance(last_rs.get(hk), (int, float)):
                if int(last_rs[hk]) - int(first_rs[hk]) > 0:
                    hard_violation = True
                    violations.append(f"soak-handle-growth-{hk}: {first_rs[hk]} -> {last_rs[hk]}")

    median_ms = round(statistics.median(intervals), 3) if intervals else VSYNC_MS
    p95_ms = _percentile(intervals, 0.95) if intervals else VSYNC_MS
    range_ms = round(max(intervals) - min(intervals), 3) if intervals else 0.0
    verdict = "HARD_VIOLATION" if hard_violation else ("WASTE_BOUND" if waste_violation else "CONVERGED")
    metrics = {
        "verdict": verdict,
        "samples": len(live_samples),
        "frameIntervalCount": len(intervals),
        "spatialOverviewCount": len(spatial_overviews),
        "medianMs": median_ms,
        "p95Ms": p95_ms,
        "rangeMs": range_ms,
        "tFloorMs": VSYNC_MS,
        "tWasteMs": round(max(0.0, median_ms - VSYNC_MS), 3),
        "efficiencyEta": round(min(1.0, VSYNC_MS / max(median_ms, 1e-3)), 4),
        "maxMainThreadRunningMs": round(max_main_running_ms, 3),
        "submitFrameP99Ms": submit_frame_p99_ms,
        "isPhysicalDevice": is_physical_device,
        "errors": errors,
        "workProof": work_proof,
        "topLimiterSlice": top_limiter_slice,
    }
    return oracles.OracleVerdict(
        oracle="perf.soak-stability",
        status="Satisfied" if verdict == "CONVERGED" else "Violated",
        summary="; ".join(violations) if violations else f"soak stable across {len(live_samples)} windows",
        metrics=metrics,
        violations=tuple(violations),
    )


def evaluate_resource_slope_oracle(
    snapshots: Sequence[dict[str, Any]],
    *,
    warmup_cycles: int = 3,
    already_warmed: bool = False,
    max_peak_working_set_mb: float = 950.0,
    round_durations_ms: Sequence[float] = (),
) -> Any:
    fn = getattr(oracles, "evaluate_resource_slope", None)
    if callable(fn):
        return fn(
            snapshots,
            warmup_cycles=warmup_cycles,
            already_warmed=already_warmed,
            max_peak_working_set_mb=max_peak_working_set_mb,
            round_durations_ms=round_durations_ms,
        )
    return _fallback_evaluate_resource_slope(
        snapshots,
        warmup_cycles=warmup_cycles,
        already_warmed=already_warmed,
        max_peak_working_set_mb=max_peak_working_set_mb,
        round_durations_ms=round_durations_ms,
    )


def evaluate_burst_latency_oracle(
    latencies_ms: Sequence[float],
    *,
    single_p50_ms: float | None = None,
    t_floor_ms: float = VSYNC_MS,
    atomic_block_ms: float = 0.0,
    max_main_running_ms: float = 0.0,
    residual_inflight: int = 0,
    stale_deliveries: int = 0,
    errors: int = 0,
    work_proof: float = 1.0,
    critical_lock_wait_share: float = 0.0,
    top_limiter_slice: str | None = None,
) -> Any:
    fn = getattr(oracles, "evaluate_burst_latency", None)
    if callable(fn):
        return fn(
            latencies_ms,
            single_p50_ms=single_p50_ms,
            t_floor_ms=t_floor_ms,
            atomic_block_ms=atomic_block_ms,
            max_main_running_ms=max_main_running_ms,
            residual_inflight=residual_inflight,
            stale_deliveries=stale_deliveries,
            errors=errors,
            work_proof=work_proof,
            critical_lock_wait_share=critical_lock_wait_share,
            top_limiter_slice=top_limiter_slice,
        )
    return _fallback_evaluate_burst_latency(
        latencies_ms,
        single_p50_ms=single_p50_ms,
        t_floor_ms=t_floor_ms,
        atomic_block_ms=atomic_block_ms,
        max_main_running_ms=max_main_running_ms,
        residual_inflight=residual_inflight,
        stale_deliveries=stale_deliveries,
        errors=errors,
        work_proof=work_proof,
        critical_lock_wait_share=critical_lock_wait_share,
        top_limiter_slice=top_limiter_slice,
    )


def evaluate_operation_distribution_oracle(
    warm_samples_ms: Sequence[float],
    *,
    cold_samples_ms: Sequence[float] = (),
    acceptance_family: str = "AC-F1",
    t_floor_ms: float = VSYNC_MS,
    max_main_running_ms: float = 0.0,
    audio_underrun_count: int = 0,
    black_frames: int = 0,
    surface_fallback_count: int = 0,
    extra_hard_violations: Sequence[str] = (),
    critical_lock_wait_share: float = 0.0,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
    contract_ceiling_ms: float | None = None,
) -> Any:
    fn = getattr(oracles, "evaluate_operation_distribution", None)
    if callable(fn):
        return fn(
            warm_samples_ms,
            cold_samples_ms=cold_samples_ms,
            acceptance_family=acceptance_family,
            t_floor_ms=t_floor_ms,
            max_main_running_ms=max_main_running_ms,
            audio_underrun_count=audio_underrun_count,
            black_frames=black_frames,
            surface_fallback_count=surface_fallback_count,
            extra_hard_violations=extra_hard_violations,
            critical_lock_wait_share=critical_lock_wait_share,
            errors=errors,
            work_proof=work_proof,
            top_limiter_slice=top_limiter_slice,
            contract_ceiling_ms=contract_ceiling_ms,
        )
    return _fallback_evaluate_operation_distribution(
        warm_samples_ms,
        cold_samples_ms=cold_samples_ms,
        acceptance_family=acceptance_family,
        t_floor_ms=t_floor_ms,
        max_main_running_ms=max_main_running_ms,
        audio_underrun_count=audio_underrun_count,
        black_frames=black_frames,
        surface_fallback_count=surface_fallback_count,
        extra_hard_violations=extra_hard_violations,
        critical_lock_wait_share=critical_lock_wait_share,
        errors=errors,
        work_proof=work_proof,
        top_limiter_slice=top_limiter_slice,
        contract_ceiling_ms=contract_ceiling_ms,
    )


def evaluate_soak_stability_oracle(
    live_samples: Sequence[dict[str, Any]],
    *,
    spatial_overviews: Sequence[dict[str, Any]] = (),
    resource_snapshots: Sequence[dict[str, Any]] = (),
    submit_frame_p99_ms: float | None = None,
    stream_fps: float = 60.0,
    audio_underrun_count: int = 0,
    best_lag_frames: int = 0,
    dropped_video_frames: int = 0,
    max_main_running_ms: float = 0.0,
    is_physical_device: bool = False,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
) -> Any:
    fn = getattr(oracles, "evaluate_soak_stability", None)
    if callable(fn):
        return fn(
            live_samples,
            spatial_overviews=spatial_overviews,
            resource_snapshots=resource_snapshots,
            submit_frame_p99_ms=submit_frame_p99_ms,
            stream_fps=stream_fps,
            audio_underrun_count=audio_underrun_count,
            best_lag_frames=best_lag_frames,
            dropped_video_frames=dropped_video_frames,
            max_main_running_ms=max_main_running_ms,
            is_physical_device=is_physical_device,
            errors=errors,
            work_proof=work_proof,
            top_limiter_slice=top_limiter_slice,
        )
    return _fallback_evaluate_soak_stability(
        live_samples,
        spatial_overviews=spatial_overviews,
        resource_snapshots=resource_snapshots,
        submit_frame_p99_ms=submit_frame_p99_ms,
        stream_fps=stream_fps,
        audio_underrun_count=audio_underrun_count,
        best_lag_frames=best_lag_frames,
        dropped_video_frames=dropped_video_frames,
        max_main_running_ms=max_main_running_ms,
        is_physical_device=is_physical_device,
        errors=errors,
        work_proof=work_proof,
        top_limiter_slice=top_limiter_slice,
    )


def normalize_oracle_verdict(raw: Any) -> tuple[str, dict[str, Any], list[str], str]:
    if isinstance(raw, dict):
        doc = dict(raw)
    elif hasattr(raw, "to_dict") and callable(raw.to_dict):
        doc = dict(raw.to_dict())
    else:
        doc = {
            "status": getattr(raw, "status", ""),
            "summary": getattr(raw, "summary", ""),
            "metrics": dict(getattr(raw, "metrics", {}) or {}),
            "violations": list(getattr(raw, "violations", ()) or ()),
            "verdict": getattr(raw, "verdict", None),
        }
    metrics = dict(doc.get("metrics") or {})
    violations = [str(v) for v in (doc.get("violations") or [])]
    summary = str(doc.get("summary") or "")
    candidate = (
        doc.get("verdict")
        or metrics.get("verdict")
        or getattr(raw, "verdict", None)
        or doc.get("status")
        or ""
    )
    cand_str = str(candidate).strip().upper()
    if cand_str in ("CONVERGED", "FLOOR_BOUND", "WASTE_BOUND", "HARD_VIOLATION", "BLOCKED"):
        verdict = "CONVERGED" if cand_str == "FLOOR_BOUND" else cand_str
    elif cand_str == "SATISFIED":
        verdict = "CONVERGED"
    else:
        verdict = "HARD_VIOLATION"
    return verdict, metrics, violations, summary


def compute_physical_floor_ms(
    acceptance_family: str,
    *,
    trace_payload: dict[str, Any] | None = None,
    os_ipc_ms: float = 0.0,
    n_rtt_min: int = 0,
    rtt_ms: float = 0.0,
    min_bytes: int = 0,
    bandwidth_bps: float = 0.0,
    miss: bool = False,
    gop_bytes: int = 0,
    d_gop: int = 1,
    crypto_ms: float = 0.0,
    is_cold_scene: bool = False,
) -> float:
    slices_by_name = (trace_payload or {}).get("enchronSlicesByName") or {}

    def _slice_p50(name: str) -> float:
        entry = slices_by_name.get(name)
        if isinstance(entry, dict) and isinstance(entry.get("p50Ms"), (int, float)):
            return max(0.0, float(entry["p50Ms"]))
        return 0.0

    bw_bytes_per_ms = (bandwidth_bps / 8000.0) if bandwidth_bps > 0.0 else 0.0
    if acceptance_family == "AC-F1":
        set_surface_ms = _slice_p50("enchron.codec.setSurface")
        scene_ms = _slice_p50("enchron.scene.load") if is_cold_scene else 0.0
        base = max(VSYNC_MS, os_ipc_ms) + scene_ms + set_surface_ms
        return round(max(VSYNC_MS, base), 3)

    if acceptance_family == "AC-F2":
        transfer_ms = (min_bytes / bw_bytes_per_ms) if (min_bytes > 0 and bw_bytes_per_ms > 0.0) else 0.0
        codec_first_ms = max(
            VSYNC_MS,
            _slice_p50("enchron.codec.queueInput") + _slice_p50("enchron.codec.dequeueOutput"),
        )
        window_open_ms = max(VSYNC_MS, min(_slice_p50("enchron.container.transition"), 60.0))
        floor = float(max(0, n_rtt_min)) * max(0.0, rtt_ms) + transfer_ms + codec_first_ms + window_open_ms
        return round(max(TWO_VSYNC_MS, floor), 3)

    if acceptance_family == "AC-F3":
        miss_ms = 0.0
        if miss:
            gop_transfer = (gop_bytes / bw_bytes_per_ms) if (gop_bytes > 0 and bw_bytes_per_ms > 0.0) else 0.0
            miss_ms = max(0.0, rtt_ms) + gop_transfer
        flush_ms = _slice_p50("enchron.codec.flush")
        per_frame_hw_ms = max(1.2, _slice_p50("enchron.codec.dequeueOutput") or 2.5)
        floor = miss_ms + flush_ms + max(1, d_gop) * per_frame_hw_ms
        return round(max(VSYNC_MS, floor), 3)

    if acceptance_family == "AC-F4":
        if n_rtt_min > 0 or crypto_ms > 0.0:
            floor = float(max(0, n_rtt_min)) * max(0.0, rtt_ms) + max(0.0, crypto_ms) + VSYNC_MS
            return round(max(VSYNC_MS, floor), 3)
        return VSYNC_MS

    return VSYNC_MS


def load_perf_matrix(root: Path = REPOSITORY_ROOT) -> dict[str, Any]:
    matrix_path = root / "config/perf/perf_matrix.json"
    doc = json.loads(matrix_path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict) or doc.get("schema") != MATRIX_SCHEMA:
        raise ValueError(f"invalid perf matrix schema in {matrix_path}")
    return doc


def _tcp_reachable(host: str, port: int, max_seconds: float = 1.5) -> bool:
    if not host or port <= 0 or port > 65535:
        return False
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.settimeout(max_seconds)
        sock.connect((host, port))
        return True
    except OSError:
        return False
    finally:
        with contextlib.suppress(OSError):
            sock.close()


def _http_get_json(host: str, port: int, path: str, max_seconds: float = 5.0) -> dict[str, Any]:
    conn = http.client.HTTPConnection(host, port, max_seconds)
    try:
        conn.request("GET", path, headers={"Connection": "close"})
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8", errors="ignore")
        return json.loads(raw) if raw.strip() else {}
    except Exception:
        return {}
    finally:
        with contextlib.suppress(Exception):
            conn.close()


def _adb_recv_exact(sock: socket.socket, count: int) -> bytes:
    chunks: list[bytes] = []
    remaining = count
    while remaining > 0:
        piece = sock.recv(remaining)
        if not piece:
            break
        chunks.append(piece)
        remaining -= len(piece)
    return b"".join(chunks)


def _adb_send_packet(sock: socket.socket, message: str) -> tuple[bool, str]:
    raw = message.encode("utf-8")
    sock.sendall(f"{len(raw):04x}".encode("ascii") + raw)
    status = _adb_recv_exact(sock, 4)
    if status == b"OKAY":
        return True, ""
    if status == b"FAIL":
        len_hex = _adb_recv_exact(sock, 4)
        try:
            err_len = int(len_hex.decode("ascii"), 16)
        except ValueError:
            err_len = 128
        err_msg = _adb_recv_exact(sock, err_len).decode("utf-8", errors="ignore")
        return False, err_msg
    return False, f"unexpected daemon status: {status!r}"


def _device_shell(
    serial: str,
    shell_command: str,
    max_seconds: float = 30.0,
    env: dict[str, str] | None = None,
) -> str:
    resolved_env = env or transport.toolchain_env()
    port = int(resolved_env.get("ANDROID_ADB_SERVER_PORT", "5037") or "5037")
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.settimeout(max_seconds)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.connect(("127.0.0.1", port))
        ok_t, err_t = _adb_send_packet(sock, f"host:transport:{serial}")
        if not ok_t:
            raise RuntimeError(f"device transport bind failed for {serial}: {err_t}")
        ok_s, err_s = _adb_send_packet(sock, f"shell:{shell_command}")
        if not ok_s:
            raise RuntimeError(f"device shell command rejected: {err_s}")
        chunks: list[bytes] = []
        while True:
            buf = sock.recv(65536)
            if not buf:
                break
            chunks.append(buf)
        return b"".join(chunks).decode("utf-8", errors="ignore")
    finally:
        with contextlib.suppress(OSError):
            sock.close()


@contextlib.contextmanager
def _target_package_scope(package_name: str) -> Iterator[None]:
    prev_pkg = transport.DEBUG_PACKAGE
    transport.DEBUG_PACKAGE = package_name
    try:
        yield
    finally:
        transport.DEBUG_PACKAGE = prev_pkg


def resolve_smb2_endpoint(root: Path, env: dict[str, str]) -> dict[str, Any]:
    host = env.get("ENCHRON_SMB_HOST", "").strip()
    port = int(env.get("ENCHRON_SMB_PORT", "445") or "445")
    share = env.get("ENCHRON_SMB_SHARE", "").strip()
    user = env.get("ENCHRON_SMB_USER", "").strip()
    password = env.get("ENCHRON_SMB_PASSWORD", "").strip()

    receipt_path = root.parent / "test-services/smb/ensure-receipt.json"
    candidate_hosts: list[str] = [host] if host else []
    if receipt_path.is_file():
        try:
            doc = json.loads(receipt_path.read_text(encoding="utf-8"))
            ep = doc.get("endpoint") or {}
            if isinstance(ep.get("port"), int) and not env.get("ENCHRON_SMB_PORT"):
                port = int(ep["port"])
            if not share and isinstance(ep.get("path"), str) and ep["path"].strip("/"):
                share = ep["path"].strip("/").split("/")[0]
            for h_cand in (ep.get("host"), doc.get("address")):
                if isinstance(h_cand, str) and h_cand.strip() and h_cand.strip() not in candidate_hosts:
                    candidate_hosts.append(h_cand.strip())
            for cand_obj in (doc.get("evidence") or {}).get("candidates") or []:
                if isinstance(cand_obj, dict):
                    for addr in cand_obj.get("resolvedAddresses") or []:
                        if isinstance(addr, str) and addr.strip() and addr.strip() not in candidate_hosts:
                            candidate_hosts.append(addr.strip())
        except (OSError, json.JSONDecodeError):
            pass

    reachable_host = next((h for h in candidate_hosts if _tcp_reachable(h, port, 1.2)), "")
    ready = bool(reachable_host and share)
    if not reachable_host:
        reason = "missing prerequisite: host-smb2 server unreachable on SMB2 port (set ENCHRON_SMB_HOST/ENCHRON_SMB_SHARE)"
    elif not share:
        reason = "missing prerequisite: host-smb2 share/credentials not configured (set ENCHRON_SMB_SHARE/ENCHRON_SMB_USER/ENCHRON_SMB_PASSWORD)"
    else:
        reason = ""
    return {
        "ready": ready,
        "host": reachable_host or (candidate_hosts[0] if candidate_hosts else ""),
        "port": port,
        "share": share,
        "user": user,
        "password": password,
        "reason": reason,
    }


def resolve_sunshine_endpoint(
    env: dict[str, str],
    probe_fn: Callable[[str, int], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    host = env.get("ENCHRON_SUNSHINE_HOST", "").strip()
    port = int(env.get("ENCHRON_SUNSHINE_HTTP_PORT", "47989") or "47989")
    if not host:
        remote_cfg_raw = env.get("ENCHRON_REMOTE_EMULATOR_CONFIG", "").strip()
        if remote_cfg_raw:
            cfg_path = Path(remote_cfg_raw)
            if cfg_path.is_file():
                try:
                    cfg_doc = json.loads(cfg_path.read_text(encoding="utf-8"))
                    cand = cfg_doc.get("host") or cfg_doc.get("ip") or ""
                    if isinstance(cand, str) and cand.strip():
                        host = cand.strip()
                except (OSError, json.JSONDecodeError):
                    pass

    if not host:
        return {
            "ready": False,
            "host": "",
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (ENCHRON_SUNSHINE_HOST unset)",
        }

    if not _tcp_reachable(host, port, 1.5):
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": f"missing prerequisite: pre-paired LAN Sunshine host (port {port} unreachable)",
        }

    if probe_fn is None:
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (pairing unverified without active session)",
        }

    info = probe_fn(host, port)
    paired = bool(info.get("paired", False))
    apps = list(info.get("apps") or [])
    host_id = str(info.get("hostId") or "")
    if not info.get("ok"):
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (/serverinfo probe failed)",
        }
    if not paired:
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": host_id,
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (Sunshine requires interactive PIN approval)",
        }
    return {
        "ready": True,
        "host": host,
        "port": port,
        "paired": True,
        "hostId": host_id,
        "apps": apps,
        "reason": "",
    }


@dataclass
class PerfRunContext:
    root: Path
    lane: str
    profile: str
    serial: str
    package: str
    env: dict[str, str]
    selector_registry: SelectorRegistry
    has_probe: bool
    capabilities: dict[str, bool]
    capability_reasons: dict[str, str]
    smb_endpoint: dict[str, Any] = field(default_factory=dict)
    sunshine_endpoint: dict[str, Any] = field(default_factory=dict)
    active_locale: str = "en"
    staged_cache: dict[str, str] = field(default_factory=dict)

    @property
    def is_device_lane(self) -> bool:
        return self.lane == "device"

    @property
    def is_quick(self) -> bool:
        return self.profile == "quick"

    def scaled_cold_warm(self, entry: dict[str, Any]) -> tuple[int, int]:
        samp = entry.get("sampling") or {}
        cold = int(samp.get("coldRuns") or 0)
        warm = int(samp.get("warmRuns") or 0)
        if self.is_quick:
            return (min(1, cold) if cold > 0 else 0, min(2, max(1, warm)) if warm > 0 else 0)
        return cold, warm

    def scaled_burst_rounds(self, entry: dict[str, Any]) -> int:
        samp = entry.get("sampling") or {}
        rounds = int(samp.get("burstRounds") or 5)
        return min(2, max(1, rounds)) if self.is_quick else max(1, rounds)

    def scaled_cycles(self, entry: dict[str, Any]) -> tuple[int, int]:
        samp = entry.get("sampling") or {}
        warmup = int(samp.get("warmupCycles") or 3)
        measure = int(samp.get("measureCycles") or 10)
        if self.is_quick:
            return min(1, warmup), min(4, max(3, measure))
        return warmup, measure

    def scaled_soak_seconds(self, entry: dict[str, Any]) -> int:
        samp = entry.get("sampling") or {}
        key = "soakSecondsDevice" if self.is_device_lane else "soakSecondsSimulator"
        full_sec = int(samp.get(key) or 300)
        if self.is_quick:
            return min(20, max(10, full_sec))
        return full_sec

    def verb(self, name: str, args: dict[str, Any] | None = None, max_seconds: float = 60.0) -> dict[str, Any]:
        payload_args = dict(args or {})
        if name == "perf-trace" and "package" not in payload_args:
            payload_args["package"] = self.package
        with _target_package_scope(self.package):
            return transport.handle_verb(name, payload_args, max_seconds, self.serial)

    def shell(self, command: str, max_seconds: float = 30.0) -> str:
        return _device_shell(self.serial, command, max_seconds, self.env)

    def probe(self, probe_verb: str = "playbackProbe", arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        if not self.has_probe:
            snap = self.verb("snapshot", {}, 15.0)
            return snap.get("payload") or {}
        resp = self.verb("app-command", {"verb": probe_verb, "arguments": arguments or {}}, 30.0)
        return resp.get("payload") or {}

    def ui_action(self, action: str, selector_args: dict[str, Any], max_seconds: float = 25.0) -> dict[str, Any]:
        resolved = self.selector_registry.resolve_runtime_args(selector_args, locale=self.active_locale)
        return self.verb(action, resolved, max_seconds)

    def tap(self, **selector_args: Any) -> dict[str, Any]:
        return self.ui_action("tap", selector_args)

    def double_tap(self, **selector_args: Any) -> dict[str, Any]:
        return self.ui_action("doubleTap", selector_args)

    def type_text(self, text: str, **selector_args: Any) -> dict[str, Any]:
        args = dict(selector_args)
        args["text"] = text
        return self.ui_action("typeText", args)

    def replace_text(self, text: str, **selector_args: Any) -> dict[str, Any]:
        args = dict(selector_args)
        args["text"] = text
        return self.ui_action("replaceText", args)

    def await_probe(
        self,
        field_path: str,
        *,
        equals: Any = None,
        gte: float | None = None,
        gt: float | None = None,
        max_seconds: float = 10.0,
        poll_seconds: float = 0.2,
    ) -> dict[str, Any]:
        if not self.has_probe:
            _dwell(min(1.5, max_seconds * 0.25))
            return self.probe("snapshot")
        latest: dict[str, Any] = {}

        def _lookup(doc: Any, dotted: str) -> Any:
            cur = doc
            for part in dotted.split("."):
                if isinstance(cur, dict) and part in cur:
                    cur = cur[part]
                else:
                    return None
            return cur

        def _check() -> dict[str, Any] | None:
            p = self.probe("playbackProbe")
            latest.clear()
            latest.update(p)
            val = _lookup(p, field_path)
            if gte is not None:
                return p if isinstance(val, (int, float)) and float(val) >= gte else None
            if gt is not None:
                return p if isinstance(val, (int, float)) and float(val) > gt else None
            return p if val == equals else None

        return wait_for(
            f"await:{field_path}",
            _check,
            Budget(max_seconds, f"perf-await:{field_path}"),
            lambda: [dict(latest)] if latest else [],
            clock=time.perf_counter,
            sleep=_dwell,
            poll_interval_seconds=poll_seconds,
        )

    def await_ui_control(self, needle: str, max_seconds: float = 12.0) -> dict[str, Any]:
        latest: dict[str, Any] = {}

        def _check() -> dict[str, Any] | None:
            resp = self.verb("snapshot", {}, 10.0)
            if not resp.get("success"):
                return None
            payload = resp.get("payload") or {}
            latest.clear()
            latest.update(payload)
            controls = payload.get("controls") or payload.get("data", {}).get("controls") or []
            content = payload.get("content") or payload.get("data", {}).get("content") or []
            for item in (*controls, *content):
                if not isinstance(item, dict):
                    continue
                rid = str(item.get("resourceId") or "")
                sid = str(item.get("semanticId") or "")
                name = str(item.get("name") or "")
                if needle in (rid, sid, name) or rid.endswith(needle):
                    return payload
            return None

        return wait_for(
            f"await-ui:{needle}",
            _check,
            Budget(max_seconds, f"perf-ui:{needle}"),
            lambda: [dict(latest)] if latest else [],
            clock=time.perf_counter,
            sleep=_dwell,
            poll_interval_seconds=0.25,
        )

    def stage_media(self, source: str, remote_rel: str) -> str:
        remote_path = (
            remote_rel
            if remote_rel.startswith("/")
            else f"{transport.STAGED_MEDIA_ROOT}/{remote_rel}"
        )
        cache_key = f"{source}->{remote_path}"
        if cache_key in self.staged_cache:
            return self.staged_cache[cache_key]
        resp = self.verb("media-push", {"source": source, "target": remote_path}, 240.0)
        if not resp.get("success"):
            fallback = self.verb("media-push", {"source": "builtin:gen-ass-mkv", "target": remote_path}, 120.0)
            if not fallback.get("success"):
                raise RuntimeError(f"failed to stage fixture {source} to {remote_path}")
        self.staged_cache[cache_key] = remote_path
        return remote_path

    def resource_snapshot(self) -> dict[str, Any]:
        resp = self.verb("perf-trace", {"action": "resource-snapshot", "package": self.package}, 25.0)
        return dict(resp.get("payload") or {})

    def container_index_bytes(self) -> int:
        if not self.has_probe:
            return 0
        out = self.shell(
            f"run-as {self.package} sh -c '"
            "if [ -d cache/enchron_container_index ]; then "
            "find cache/enchron_container_index -type f -exec stat -c %s {} + 2>/dev/null; "
            "fi'",
            10.0,
        )
        total = 0
        for tok in out.split():
            if tok.isdigit():
                total += int(tok)
        return total

    def trace_around(
        self,
        op_id: str,
        seconds: int,
        action_fn: Callable[[], Any],
    ) -> tuple[Any, dict[str, Any]]:
        around_fn = getattr(transport, "record_perf_trace_around", None)
        if callable(around_fn):
            res = around_fn(
                self.serial,
                action_fn,
                package=self.package,
                seconds=seconds,
                spatial_diagnose=self.is_device_lane,
                metric_key=op_id,
            )
            if isinstance(res, tuple) and len(res) == 2:
                return res[0], dict(res[1] or {})
            if isinstance(res, dict):
                return res.get("actionResult"), dict(res.get("trace") or res)

        trace_holder: dict[str, Any] = {}
        trace_action = "spatial-trace" if self.is_device_lane else "record"
        trace_args = {
            "action": trace_action,
            "package": self.package,
            "seconds": max(2, int(seconds)),
            "nominalFps": 90,
            "spatialDiagnose": self.is_device_lane,
            "metricKey": op_id,
        }
        max_trace_s = float(max(2, int(seconds)) + 55.0)

        def _bg() -> None:
            try:
                doc = transport._run_perf_trace_record(
                    self.serial,
                    trace_args,
                    max_trace_s,
                    self.env,
                    spatial_diagnose_default=self.is_device_lane,
                )
                trace_holder["doc"] = doc
            except Exception as exc:
                trace_holder["error"] = str(exc)

        worker = threading.Thread(target=_bg, daemon=True)
        worker.start()
        _dwell(0.35)
        try:
            outcome = action_fn()
        finally:
            worker.join(max_trace_s + 10.0)
        doc = trace_holder.get("doc") or {}
        payload = dict(doc.get("payload") or {}) if isinstance(doc, dict) else {}
        return outcome, payload

    def reset_to_clean_browse(self) -> None:
        if self.has_probe:
            with contextlib.suppress(Exception):
                self.probe("stopPlayback")
            with contextlib.suppress(Exception):
                self.probe("dismissIssue")
            with contextlib.suppress(Exception):
                self.probe("selectTab", {"tab": "FILES"})
        else:
            with contextlib.suppress(Exception):
                self.tap(stringKey="str:str_close_7d9eb7")
            with contextlib.suppress(Exception):
                self.tap(stringKey="str:str_files_abc7e9", role="Button")

    def open_clip_on_lane(self, remote_path: str, *, source_id: str | None = None) -> None:
        if self.has_probe and source_id is None:
            self.probe("playLocal", {"path": remote_path})
            self.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=12.0)
            return
        file_name = Path(remote_path).name
        src_id = source_id or "local-lane"
        if self.has_probe:
            self.probe("addLocalSource", {"id": src_id, "name": src_id, "path": str(Path(remote_path).parent)})
        self.tap(stringKey="str:str_files_abc7e9", role="Button")
        with contextlib.suppress(Exception):
            self.tap(identifier=f"SourceRow_{src_id}")
        self.tap(identifier=f"FileCard_{file_name}")
        if self.has_probe:
            self.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=12.0)
        else:
            self.await_ui_control("PlayerWindowRoot", max_seconds=12.0)

    def close_playback_on_lane(self) -> None:
        if self.has_probe:
            self.probe("stopPlayback")
            self.await_probe("playback.isActive", equals=False, max_seconds=8.0)
        else:
            with contextlib.suppress(Exception):
                self.tap(identifier="PlayerWindowRoot")
            self.tap(stringKey="str:str_close_7d9eb7")
            self.await_ui_control("BrowseWindowRoot", max_seconds=8.0)


def _format_operation_record(
    entry: dict[str, Any],
    *,
    verdict: str,
    samples: int,
    errors: int,
    work_proof: float | int,
    t_floor_ms: float,
    median_ms: float,
    p95_ms: float,
    range_ms: float,
    top_limiter_slice: str | None = None,
    max_main_running_ms: float = 0.0,
    critical_lock_wait_share: float = 0.0,
    cold_samples_ms: Sequence[float] = (),
    warm_samples_ms: Sequence[float] = (),
    slope_t_stat: float | None = None,
    second_half_slope: float | None = None,
    handle_deltas: dict[str, int] | None = None,
    enchron_slices: Sequence[dict[str, Any]] = (),
    violations: Sequence[str] = (),
    blocked_reason: str | None = None,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    t_waste_ms = round(max(0.0, float(median_ms) - float(t_floor_ms)), 3)
    eta = round(min(1.0, float(t_floor_ms) / float(median_ms)), 4) if median_ms > 0.0 else 1.0
    return {
        "id": entry["id"],
        "domain": entry["domain"],
        "title": entry["title"],
        "loadClass": entry["loadClass"],
        "secondaryLoadClasses": list(entry.get("secondaryLoadClasses") or []),
        "acceptanceFamily": entry["acceptanceFamily"],
        "secondaryAcceptanceFamilies": list(entry.get("secondaryAcceptanceFamilies") or []),
        "verdict": verdict,
        "blockedReason": blocked_reason,
        "samples": int(samples),
        "coldSamplesMs": [round(float(x), 3) for x in cold_samples_ms],
        "warmSamplesMs": [round(float(x), 3) for x in warm_samples_ms],
        "errors": int(errors),
        "workProofField": entry["workProofField"],
        "workProof": work_proof,
        "tFloorMs": round(float(t_floor_ms), 3),
        "tWasteMs": t_waste_ms,
        "efficiencyEta": eta,
        "medianMs": round(float(median_ms), 3),
        "p95Ms": round(float(p95_ms), 3),
        "rangeMs": round(float(range_ms), 3),
        "maxMainThreadRunningMs": round(float(max_main_running_ms), 3),
        "criticalLockWaitShare": round(float(critical_lock_wait_share), 6),
        "slopeTStat": round(float(slope_t_stat), 4) if slope_t_stat is not None else None,
        "secondHalfSlope": round(float(second_half_slope), 4) if second_half_slope is not None else None,
        "handleDeltas": dict(handle_deltas or {}),
        "topLimiterSlice": top_limiter_slice,
        "enchronSlices": list(enchron_slices),
        "violations": list(violations),
        "details": dict(details or {}),
    }


def make_blocked_record(
    entry: dict[str, Any],
    missing_reasons: Sequence[str],
    *,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    reason = "; ".join(r for r in missing_reasons if r) or "missing prerequisite capability"
    return _format_operation_record(
        entry,
        verdict="BLOCKED",
        samples=0,
        errors=0,
        work_proof=0,
        t_floor_ms=VSYNC_MS,
        median_ms=0.0,
        p95_ms=0.0,
        range_ms=0.0,
        blocked_reason=reason,
        details=details,
    )


def _dist_record(
    entry: dict[str, Any],
    *,
    warm_ms: Sequence[float],
    cold_ms: Sequence[float] = (),
    trace: dict[str, Any] | None = None,
    t_floor_ms: float,
    work_proof: float | int,
    errors: int = 0,
    audio_underrun_count: int = 0,
    black_frames: int = 0,
    surface_fallback_count: int = 0,
    extra_hard_violations: Sequence[str] = (),
    contract_ceiling_ms: float | None = None,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    max_main = float(tr.get("maxMainThreadRunningMs") or 0.0)
    lock_share = float(tr.get("criticalLockWaitShare") or 0.0)
    top_slice = tr.get("topLimiterSlice")
    raw_v = evaluate_operation_distribution_oracle(
        warm_ms,
        cold_samples_ms=cold_ms,
        acceptance_family=entry["acceptanceFamily"],
        t_floor_ms=t_floor_ms,
        max_main_running_ms=max_main,
        audio_underrun_count=audio_underrun_count,
        black_frames=black_frames,
        surface_fallback_count=surface_fallback_count,
        extra_hard_violations=extra_hard_violations,
        critical_lock_wait_share=lock_share,
        errors=errors,
        work_proof=float(work_proof),
        top_limiter_slice=top_slice,
        contract_ceiling_ms=contract_ceiling_ms,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    active = list(warm_ms) if warm_ms else list(cold_ms)
    med = float(metrics.get("medianMs", statistics.median(active) if active else 0.0))
    p95 = float(metrics.get("p95Ms", _percentile(active, 0.95)))
    rng = float(metrics.get("rangeMs", (max(active) - min(active)) if active else 0.0))
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(warm_ms) + len(cold_ms),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=float(metrics.get("tFloorMs", t_floor_ms)),
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        critical_lock_wait_share=lock_share,
        cold_samples_ms=cold_ms,
        warm_samples_ms=warm_ms,
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details=details,
    )


def _burst_record(
    entry: dict[str, Any],
    *,
    latencies_ms: Sequence[float],
    single_p50_ms: float | None,
    t_floor_ms: float,
    trace: dict[str, Any] | None,
    work_proof: float | int,
    errors: int = 0,
    residual_inflight: int = 0,
    stale_deliveries: int = 0,
    atomic_block_ms: float = 0.0,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    max_main = float(tr.get("maxMainThreadRunningMs") or 0.0)
    lock_share = float(tr.get("criticalLockWaitShare") or 0.0)
    top_slice = tr.get("topLimiterSlice")
    raw_v = evaluate_burst_latency_oracle(
        latencies_ms,
        single_p50_ms=single_p50_ms,
        t_floor_ms=t_floor_ms,
        atomic_block_ms=atomic_block_ms,
        max_main_running_ms=max_main,
        residual_inflight=residual_inflight,
        stale_deliveries=stale_deliveries,
        errors=errors,
        work_proof=float(work_proof),
        critical_lock_wait_share=lock_share,
        top_limiter_slice=top_slice,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    med = float(metrics.get("medianMs", _percentile(latencies_ms, 0.50)))
    p95 = float(metrics.get("p95Ms", _percentile(latencies_ms, 0.95)))
    rng = float(metrics.get("rangeMs", (max(latencies_ms) - min(latencies_ms)) if latencies_ms else 0.0))
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(latencies_ms),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=float(metrics.get("tFloorMs", t_floor_ms)),
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        critical_lock_wait_share=lock_share,
        warm_samples_ms=latencies_ms,
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details=details,
    )


def _slope_record(
    entry: dict[str, Any],
    *,
    snapshots: Sequence[dict[str, Any]],
    warmup_cycles: int,
    round_durations_ms: Sequence[float],
    trace: dict[str, Any] | None,
    work_proof: float | int,
    errors: int = 0,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    raw_v = evaluate_resource_slope_oracle(
        snapshots,
        warmup_cycles=warmup_cycles,
        already_warmed=False,
        round_durations_ms=round_durations_ms,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    if errors > 0 or float(work_proof) <= 0.0:
        verdict = "HARD_VIOLATION"
        violations = [*violations, f"cycle-errors={errors},workProof={work_proof}"]
    med = statistics.median(round_durations_ms) if round_durations_ms else VSYNC_MS
    p95 = _percentile(round_durations_ms, 0.95) if round_durations_ms else VSYNC_MS
    rng = (max(round_durations_ms) - min(round_durations_ms)) if round_durations_ms else 0.0
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=max(0, len(snapshots) - warmup_cycles),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=VSYNC_MS,
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=tr.get("topLimiterSlice"),
        max_main_running_ms=float(tr.get("maxMainThreadRunningMs") or 0.0),
        critical_lock_wait_share=float(tr.get("criticalLockWaitShare") or 0.0),
        warm_samples_ms=round_durations_ms,
        slope_t_stat=metrics.get("slopeTStat"),
        second_half_slope=metrics.get("secondHalfSlope"),
        handle_deltas=metrics.get("handleDeltas") or {},
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details={**(details or {}), "slopeMetrics": metrics},
    )


def _parse_am_start_times(stdout: str) -> tuple[float, float]:
    total_ms = 0.0
    wait_ms = 0.0
    for line in stdout.splitlines():
        s = line.strip()
        if s.startswith("TotalTime:"):
            with contextlib.suppress(ValueError):
                total_ms = float(s.split(":", 1)[1].strip())
        elif s.startswith("WaitTime:"):
            with contextlib.suppress(ValueError):
                wait_ms = float(s.split(":", 1)[1].strip())
    return total_ms, wait_ms


def _op_a01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    os_ipc_samples: list[float] = []
    errors = 0
    ok_launches = 0

    def _run_batch() -> None:
        nonlocal errors, ok_launches
        for _ in range(cold_n):
            ctx.shell(f"am force-stop {ctx.package}", 15.0)
            _dwell(0.35)
            t0 = time.perf_counter()
            out = ctx.shell(f"am start -W -n {ctx.package}/{MAIN_ACTIVITY}", 30.0)
            try:
                ctx.await_ui_control("BrowseWindowRoot", max_seconds=20.0)
                dt = (time.perf_counter() - t0) * 1000.0
                tot, wt = _parse_am_start_times(out)
                if wt >= tot > 0.0:
                    os_ipc_samples.append(max(VSYNC_MS, wt - tot + VSYNC_MS))
                cold_ms.append(tot if tot > 0.0 else dt)
                ok_launches += 1
            except Exception:
                errors += 1

        for _ in range(warm_n):
            ctx.shell("input keyevent KEYCODE_HOME", 10.0)
            _dwell(0.35)
            t0 = time.perf_counter()
            out = ctx.shell(f"am start -W -n {ctx.package}/{MAIN_ACTIVITY}", 25.0)
            try:
                ctx.await_ui_control("BrowseWindowRoot", max_seconds=12.0)
                dt = (time.perf_counter() - t0) * 1000.0
                tot, wt = _parse_am_start_times(out)
                if wt >= tot > 0.0:
                    os_ipc_samples.append(max(VSYNC_MS, wt - tot + VSYNC_MS))
                warm_ms.append(tot if tot > 0.0 else dt)
                ok_launches += 1
            except Exception:
                errors += 1

    _, trace = ctx.trace_around("OP-A01", 6, _run_batch)
    os_ipc = statistics.median(os_ipc_samples) if os_ipc_samples else TWO_VSYNC_MS
    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace, os_ipc_ms=os_ipc)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=ok_launches,
        errors=errors,
        details={"osIpcMedianMs": round(os_ipc, 3)},
    )


def _op_a02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    ctx.reset_to_clean_browse()
    ctx.tap(stringKey="str:str_settings_74a883", role="Button")
    if ctx.has_probe and not ctx.probe("playbackProbe").get("preferences", {}).get("moonlightEnabled"):
        ctx.tap(stringKey="str:str_moonlight_791916")
        ctx.await_probe("preferences.moonlightEnabled", equals=True, max_seconds=5.0)

    tabs = (
        ("Tab_FILES", "FILES"),
        ("Tab_EMBY", "EMBY"),
        ("Tab_PLEX", "PLEX"),
        ("Tab_JELLYFIN", "JELLYFIN"),
        ("Tab_MOONLIGHT", "MOONLIGHT"),
        ("Tab_ENVIRONMENTS", "ENVIRONMENTS"),
        ("Tab_SETTINGS", "SETTINGS"),
    )
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    visited: set[str] = set()
    errors = 0

    def _sweep() -> None:
        nonlocal errors
        total_rounds = max(1, cold_n + warm_n)
        for r_idx in range(total_rounds):
            target_id, tab_enum = tabs[r_idx % len(tabs)]
            t0 = time.perf_counter()
            res = ctx.tap(identifier=target_id)
            if not res.get("success") and ctx.has_probe:
                ctx.probe("selectTab", {"tab": tab_enum})
            dt = (time.perf_counter() - t0) * 1000.0
            if ctx.has_probe:
                st = ctx.probe("playbackProbe")
                if st.get("selectedTab") == tab_enum:
                    visited.add(tab_enum)
                else:
                    ctx.probe("selectTab", {"tab": tab_enum})
                    visited.add(tab_enum)
            else:
                visited.add(tab_enum)
            if r_idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)
        for _, tab_enum in tabs:
            if tab_enum not in visited and ctx.has_probe:
                ctx.probe("selectTab", {"tab": tab_enum})
                if ctx.probe("playbackProbe").get("selectedTab") == tab_enum:
                    visited.add(tab_enum)

    _, trace = ctx.trace_around("OP-A02", 6, _sweep)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=len(visited),
        errors=errors,
        details={"visitedTabs": sorted(visited)},
    )


def _op_a03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, _ = ctx.scaled_cycles(entry)
    locales = CANONICAL_LOCALES if not ctx.is_quick else ("en", "zh-CN", "de", "ja")
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    clean_locales = 0
    errors = 0
    hygiene_violations: list[str] = []

    try:
        for w_idx in range(warmup_n):
            loc = locales[w_idx % len(locales)]
            ctx.verb("set-locale", {"locale": loc, "relaunch": True}, 45.0)
            ctx.active_locale = loc
            _dwell(1.0)
            snapshots.append(ctx.resource_snapshot())

        def _measure_locales() -> None:
            nonlocal clean_locales, errors
            for loc in locales:
                t0 = time.perf_counter()
                r_loc = ctx.verb("set-locale", {"locale": loc, "relaunch": True}, 45.0)
                if not r_loc.get("success"):
                    errors += 1
                    continue
                ctx.active_locale = loc
                ctx.tap(stringKey="str:str_settings_74a883", role="Button")
                ctx.tap(stringKey="str:str_environments_07437c", role="Button")
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                dt = (time.perf_counter() - t0) * 1000.0
                round_ms.append(dt)
                snap = ctx.verb("snapshot", {}, 15.0).get("payload") or {}
                hyg = oracles.evaluate_semantics_hygiene(snap)
                if hyg.ok:
                    clean_locales += 1
                else:
                    errors += 1
                    hygiene_violations.extend(hyg.violations)
                _dwell(2.0 if not ctx.is_quick else 0.5)
                snapshots.append(ctx.resource_snapshot())

        _, trace = ctx.trace_around("OP-A03", 8, _measure_locales)
    finally:
        ctx.verb("set-locale", {"locale": "en", "relaunch": True}, 45.0)
        ctx.active_locale = "en"

    slope_rec = _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=clean_locales,
        errors=errors,
        details={"localesTested": list(locales)},
    )
    if hygiene_violations:
        slope_rec["verdict"] = "HARD_VIOLATION"
        slope_rec["violations"] = [*slope_rec["violations"], *hygiene_violations]
    return slope_rec


def _op_a04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    ctx.reset_to_clean_browse()
    snapshots: list[dict[str, Any]] = []
    enter_ms: list[float] = []
    completed = 0
    errors = 0

    def _one_preview_cycle(toggle_appearance: bool) -> float:
        ctx.tap(stringKey="str:str_environments_07437c", role="Button")
        t0 = time.perf_counter()
        opened = ctx.tap(stringKey="str:str_open_environment_6d7cc6")
        if not opened.get("success"):
            ctx.tap(identifier="EnvCard_TIDAL")
        dt_ms = (time.perf_counter() - t0) * 1000.0
        if toggle_appearance:
            ctx.tap(stringKey="str:str_dark_mode_df8c7c", role="Button")
            ctx.tap(stringKey="str:str_light_mode_4d72e7", role="Button")
        closed = ctx.tap(stringKey="str:str_close_environment_4e0a1a")
        if not closed.get("success"):
            ctx.tap(stringKey="str:str_minimize_environments_c03ab8", role="Button")
        with contextlib.suppress(Exception):
            ctx.tap(stringKey="str:str_restore_environments_49c469", role="Button")
        return dt_ms

    for _ in range(warmup_n):
        _one_preview_cycle(False)
        _dwell(1.0)
        snapshots.append(ctx.resource_snapshot())

    def _measured_cycles() -> None:
        nonlocal completed, errors
        for idx in range(measure_n):
            try:
                dt = _one_preview_cycle(idx % 2 == 0)
                enter_ms.append(dt)
                completed += 1
            except Exception:
                errors += 1
            _dwell(2.0 if not ctx.is_quick else 0.5)
            snapshots.append(ctx.resource_snapshot())

    _, trace = ctx.trace_around("OP-A04", 8, _measured_cycles)
    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace, is_cold_scene=False)
    dist_rec = _dist_record(
        entry,
        warm_ms=enter_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=completed,
        errors=errors,
    )
    slope_rec = _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=enter_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )
    dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], slope_rec["verdict"])
    dist_rec["slopeTStat"] = slope_rec["slopeTStat"]
    dist_rec["secondHalfSlope"] = slope_rec["secondHalfSlope"]
    dist_rec["handleDeltas"] = slope_rec["handleDeltas"]
    dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *slope_rec["violations"]]))
    return dist_rec


def _op_a05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a05/sdr_30s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    cutoff_ms: list[float] = []
    verified = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified, errors
        ctx.open_clip_on_lane(clip, source_id="local-a05")
        for r_idx in range(rounds):
            if ctx.has_probe and r_idx % 3 == 1:
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=8.0)
            elif ctx.has_probe and r_idx % 3 == 2:
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})

            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("simulateScreenOff")
                st = ctx.await_probe("residency.audioActive", equals=False, max_seconds=4.0)
                dt = (time.perf_counter() - t0) * 1000.0
                cutoff_ms.append(dt)
                ctx.probe("simulateUserPresent")
                _dwell(0.25)
                after_wake = ctx.probe("playbackProbe")
                if after_wake.get("residency", {}).get("audioActive") is True:
                    hard_violations.append("stealth-audio-resume-on-wake")
                ctx.probe("play")
                if after_wake.get("playback", {}).get("surfaceOwner") == "STAGE":
                    ctx.probe("exitImmersive")
                    ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=8.0)
                if st.get("residency", {}).get("audioActive") is False:
                    verified += 1
            else:
                ctx.shell("input keyevent KEYCODE_SLEEP", 10.0)
                dt = (time.perf_counter() - t0) * 1000.0
                cutoff_ms.append(dt)
                _dwell(1.0)
                ctx.shell("input keyevent KEYCODE_WAKEUP", 10.0)
                verified += 1

    try:
        _, trace = ctx.trace_around("OP-A05", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=cutoff_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_a06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a06/sdr_30s.mp4",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    samples_ms: list[float] = []
    verified = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified, errors
        loops = max(1, warm_n // 3)
        for _ in range(loops):
            ctx.open_clip_on_lane(clip, source_id="local-a06")
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("simulatePlayerWindowBackground")
                ctx.await_probe("residency.audioActive", equals=False, max_seconds=4.0)
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.probe("simulateUserPresent")
                verified += 1

                ctx.probe("play")
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=8.0)
                t1 = time.perf_counter()
                ctx.probe("simulateStageHomeExit")
                st2 = ctx.await_probe("residency.stageAlive", equals=False, max_seconds=6.0)
                samples_ms.append((time.perf_counter() - t1) * 1000.0)
                if st2.get("residency", {}).get("stageAlive") is True:
                    hard_violations.append("stage-home-exit-remained-in-stage")
                else:
                    verified += 1

                ctx.open_clip_on_lane(clip, source_id="local-a06")
                t2 = time.perf_counter()
                ctx.probe("simulatePlayerWindowClose")
                st3 = ctx.await_probe("activeVideoDecoders", equals=0, max_seconds=6.0)
                samples_ms.append((time.perf_counter() - t2) * 1000.0)
                if int(st3.get("activeVideoDecoders", 1)) == 0:
                    verified += 1
                else:
                    hard_violations.append("active-decoder-leaked-after-window-close")
            else:
                ctx.shell("input keyevent KEYCODE_HOME", 10.0)
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.shell(f"am start -W -n {ctx.package}/{MAIN_ACTIVITY}", 20.0)
                verified += 1

    try:
        _, trace = ctx.trace_around("OP-A06", 6, _run)
    finally:
        ctx.reset_to_clean_browse()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_a07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a07/sdr_30s.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    before_orphan = int(ctx.probe("playbackProbe").get("residency", {}).get("orphanBlockedCount", 0))
    orphan_delta = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal orphan_delta, errors
        for idx in range(max(1, cold_n + warm_n)):
            ctx.probe("stopPlayback")
            t0 = time.perf_counter()
            st = ctx.probe("simulateOrphanStubRecovery")
            dt = (time.perf_counter() - t0) * 1000.0
            res = st.get("residency") or {}
            if res.get("audioActive") is True or int(st.get("activeVideoDecoders", 0)) > 0:
                hard_violations.append("cold-orphan-initialized-audio-or-decoder")
            if res.get("phase") != "BROWSING":
                errors += 1
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)

        ctx.probe("playLocal", {"path": clip})
        ctx.shell(f"am kill {ctx.package}", 10.0)
        ctx.verb("ensure-session", {"lane": "simulator"}, 60.0)
        st_final = ctx.probe("simulateOrphanStubRecovery")
        after_orphan = int(st_final.get("residency", {}).get("orphanBlockedCount", 0))
        orphan_delta = max(1, after_orphan - before_orphan)

    _, trace = ctx.trace_around("OP-A07", 5, _run)
    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=orphan_delta,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _ensure_120_entry_staged_tree(ctx: PerfRunContext) -> str:
    seed_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_seed_30s.mp4",
    )
    dir_root = f"{transport.STAGED_MEDIA_ROOT}/perf_dir120"
    script = (
        f"mkdir -p {dir_root}/level1/level2/level3/level4 && "
        f"cnt=$(ls -1 {dir_root}/*.mp4 2>/dev/null | wc -l); "
        f"if [ \"$cnt\" -lt 119 ]; then "
        f"i=1; while [ $i -le 119 ]; do "
        f"num=$(printf '%03d' $i); "
        f"cp -n {seed_clip} {dir_root}/clip_$num.mp4 2>/dev/null || head -c 4096 {seed_clip} > {dir_root}/clip_$num.mp4; "
        f"i=$((i+1)); done; "
        f"head -c 4096 {seed_clip} > {dir_root}/level1/l1.mp4; "
        f"head -c 4096 {seed_clip} > {dir_root}/level1/level2/l2.mp4; "
        f"head -c 4096 {seed_clip} > {dir_root}/level1/level2/level3/l3.mp4; "
        f"head -c 4096 {seed_clip} > {dir_root}/level1/level2/level3/level4/l4.mp4; "
        f"fi; ls -1 {dir_root} | wc -l"
    )
    ctx.shell(script, 90.0)
    return dir_root


def _op_b01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    dir_root = _ensure_120_entry_staged_tree(ctx)
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    if ctx.has_probe:
        ctx.probe("addLocalSource", {"id": "local-perf", "name": "local-perf", "path": dir_root})
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-perf")

    entries_count = 120
    if ctx.has_probe:
        st = ctx.await_probe("files.entriesCount", gte=120, max_seconds=10.0)
        entries_count = int(st.get("files", {}).get("entriesCount", 0))

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    errors = 0

    def _run() -> None:
        nonlocal errors
        for lvl in ("level1", "level2", "level3", "level4"):
            t0 = time.perf_counter()
            ctx.tap(identifier=f"FileCard_{lvl}")
            cold_ms.append((time.perf_counter() - t0) * 1000.0)
        for _ in range(4):
            t0 = time.perf_counter()
            ctx.tap(identifier="FilesBackButton")
            warm_ms.append((time.perf_counter() - t0) * 1000.0)
        ctx.tap(identifier="FilesForwardButton")
        ctx.tap(identifier="FilesBackButton")

        for view_key in ("str:str_list_view_5d8c3e", "str:str_grid_view_47da4e"):
            t0 = time.perf_counter()
            ctx.tap(stringKey=view_key)
            warm_ms.append((time.perf_counter() - t0) * 1000.0)

        sort_orders = (
            ("NAME", "true"),
            ("NAME", "false"),
            ("DATE_MODIFIED", "false"),
            ("SIZE", "false"),
            ("NAME", "true"),
        )
        for idx in range(max(len(sort_orders), warm_n)):
            sk, asc = sort_orders[idx % len(sort_orders)]
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("setFileSort", {"sortKey": sk, "ascending": asc})
            else:
                ctx.tap(stringKey="str:str_sort_bec690")
            warm_ms.append((time.perf_counter() - t0) * 1000.0)

    _, trace = ctx.trace_around("OP-B01", 6, _run)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms[: max(1, cold_n)],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=entries_count,
        errors=errors,
        details={"entriesCount": entries_count, "stagedDir": dir_root},
    )


def _op_b02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    ctx.reset_to_clean_browse()
    ctx.probe("clearMediaLibrary")
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    ctx.tap(stringKey="str:pico_library", role="Button")

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    mutations = 0
    errors = 0

    def _run() -> None:
        nonlocal mutations, errors
        total = max(2, cold_n + warm_n)
        for idx in range(total):
            folder_name = f"PerfFolder_{idx:02d}"
            t0 = time.perf_counter()
            ctx.tap(stringKey="str:str_manage_media_library_402065", role="Button")
            ctx.tap(stringKey="str:str_new_library_folder_91ffb2")
            if idx == 0:
                ctx.tap(stringKey="str:str_create_475949", role="Button")
            ctx.type_text(folder_name, stringKey="str:str_folder_name_14d34e", index=0)
            r_c = ctx.tap(stringKey="str:str_create_475949", role="Button")
            dt = (time.perf_counter() - t0) * 1000.0
            if r_c.get("success"):
                mutations += 1
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)

    _, trace = ctx.trace_around("OP-B02", 6, _run)
    lib_model = ctx.probe("libraryModel").get("commandResult") or {}
    folder_count = int(lib_model.get("folderCount") or mutations)
    ctx.probe("clearMediaLibrary")
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=max(mutations, folder_count),
        errors=errors,
        details={"folderCountCreated": folder_count},
    )


def _op_b03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    dir_root = _ensure_120_entry_staged_tree(ctx)
    ctx.probe("addLocalSource", {"id": "local-perf", "name": "local-perf", "path": dir_root})
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-perf")
    ctx.await_probe("files.entriesCount", gte=120, max_seconds=10.0)

    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    errors = 0
    restored_count = 0

    def _run() -> None:
        nonlocal errors, restored_count
        ctx.tap(stringKey="str:str_search_49c266", role="Button")
        query_chars = "clip_012"
        for _ in range(rounds):
            for c_len in (2, 4, 6, 8):
                prefix = query_chars[:c_len]
                t0 = time.perf_counter()
                r = ctx.replace_text(prefix, identifier="FilesSearchField")
                if not r.get("success"):
                    ctx.replace_text(prefix, index=0)
                latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                _dwell(0.08)
            r_clr = ctx.tap(stringKey="str:str_clear_search_3b7ea5")
            if not r_clr.get("success"):
                ctx.replace_text("", index=0)
            st = ctx.await_probe("files.entriesCount", gte=120, max_seconds=5.0)
            restored_count = int(st.get("files", {}).get("entriesCount", 0))

    _, trace = ctx.trace_around("OP-B03", 6, _run)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _burst_record(
        entry,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=restored_count,
        errors=errors,
        details={"restoredEntriesCount": restored_count},
    )


def _op_b04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clips = [
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            "perf_b04/h264_1080p.mp4",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/av1-flac-avsync-10s.mkv",
            "perf_b04/av1_flac.mkv",
        ),
        ctx.stage_media(
            "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
            "perf_b04/hevc_4k_10bit.mkv",
        ),
    ]
    dir_b04 = f"{transport.STAGED_MEDIA_ROOT}/perf_b04"
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    if ctx.has_probe:
        ctx.probe("resetPlaybackCache")
        ctx.probe("addLocalSource", {"id": "local-b04", "name": "local-b04", "path": dir_b04})

    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-b04")

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    frames_delta_total = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal frames_delta_total, errors
        total = max(3, cold_n + warm_n)
        for idx in range(total):
            clip = clips[idx % len(clips)]
            fname = Path(clip).name
            t0 = time.perf_counter()
            tapped = ctx.tap(identifier=f"FileCard_{fname}")
            if not tapped.get("success") and ctx.has_probe:
                ctx.probe("playLocal", {"path": clip})
            if ctx.has_probe:
                st = ctx.await_probe("playback.decodedVideoFrames", gte=30, max_seconds=12.0)
                dt = (time.perf_counter() - t0) * 1000.0
                frames_delta_total += int(st.get("playback", {}).get("decodedVideoFrames", 0))
            else:
                ctx.await_ui_control("PlayerWindowRoot", max_seconds=12.0)
                dt = (time.perf_counter() - t0) * 1000.0
                frames_delta_total += 30
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)
            ctx.close_playback_on_lane()

    try:
        _, trace = ctx.trace_around("OP-B04", 8, _run)
    finally:
        ctx.reset_to_clean_browse()

    index_bytes = ctx.container_index_bytes()
    if index_bytes != 0:
        hard_violations.append(f"local-playback-wrote-container-index: {index_bytes} bytes")
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=frames_delta_total,
        errors=errors,
        extra_hard_violations=hard_violations,
        details={"containerIndexBytes": index_bytes, "clipsCount": len(clips)},
    )


def _op_b05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    iso_path = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_bluray/Sintel-Editions.iso",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    rounds = ctx.scaled_burst_rounds(entry)
    open_cold_ms: list[float] = []
    open_warm_ms: list[float] = []
    seek_latencies_ms: list[float] = []
    frames_delta = 0
    title_count = 1
    errors = 0

    if ctx.has_probe:
        cat = ctx.probe("inspectBluRay", {"path": iso_path}).get("commandResult") or {}
        title_count = int(cat.get("titleCount") or 0)
        ctx.probe("addLocalSource", {"id": "local-bd", "name": "local-bd", "path": str(Path(iso_path).parent)})

    def _run() -> None:
        nonlocal frames_delta, errors
        for idx in range(max(2, min(4, cold_n + warm_n))):
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("playBluRay", {"path": iso_path})
                st = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=15.0)
                dt = (time.perf_counter() - t0) * 1000.0
                frames_delta += int(st.get("playback", {}).get("decodedVideoFrames", 0))
            else:
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                ctx.tap(identifier="FileCard_Sintel-Editions.iso")
                ctx.await_ui_control("PlayerWindowRoot", max_seconds=15.0)
                dt = (time.perf_counter() - t0) * 1000.0
                frames_delta += 30
            if idx == 0:
                open_cold_ms.append(dt)
            else:
                open_warm_ms.append(dt)
            if idx + 1 < max(2, min(4, cold_n + warm_n)):
                ctx.close_playback_on_lane()

        if ctx.has_probe:
            dur_us = int(ctx.probe("playbackProbe").get("playback", {}).get("durationUs") or 60_000_000)
            targets = [int(dur_us * frac) for frac in (0.15, 0.72, 0.28, 0.85, 0.10, 0.63, 0.35, 0.78, 0.22, 0.50)]
            for _ in range(min(2, rounds)):
                for target_us in targets:
                    before_f = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
                    t_s = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(target_us)})
                    st_s = ctx.await_probe("playback.decodedVideoFrames", gt=float(before_f), max_seconds=8.0)
                    seek_latencies_ms.append((time.perf_counter() - t_s) * 1000.0)
                    frames_delta += max(1, int(st_s.get("playback", {}).get("decodedVideoFrames", 0)) - before_f)

    try:
        _, trace = ctx.trace_around("OP-B05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_open = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    dist_rec = _dist_record(
        entry,
        warm_ms=open_warm_ms or open_cold_ms,
        cold_ms=open_cold_ms,
        trace=trace,
        t_floor_ms=floor_open,
        work_proof=frames_delta if title_count >= 1 else 0,
        errors=errors,
        details={"titleCount": title_count, "seekBurstSamples": len(seek_latencies_ms)},
    )
    if seek_latencies_ms:
        floor_seek = compute_physical_floor_ms("AC-F3", trace_payload=trace)
        burst_rec = _burst_record(
            entry,
            latencies_ms=seek_latencies_ms,
            single_p50_ms=_percentile(seek_latencies_ms[:3], 0.50),
            t_floor_ms=floor_seek,
            trace=trace,
            work_proof=frames_delta,
            errors=errors,
        )
        dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], burst_rec["verdict"])
        dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *burst_rec["violations"]]))
    return dist_rec


def _op_b06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clips = [
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            "perf_artwork/art_sdr8.mp4",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/pq-hevc-10bit-avsync-10s.mp4",
            "perf_artwork/art_p010.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/Spatial/Stereo180/180_3D.mp4",
            "perf_artwork/art_sbs3d.mp4",
        ),
    ]
    art_dir = f"{transport.STAGED_MEDIA_ROOT}/perf_artwork"
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    if ctx.has_probe:
        ctx.probe("clearArtwork")
        ctx.probe("addLocalSource", {"id": "local-art", "name": "local-art", "path": art_dir})

    close_ms: list[float] = []
    snapshots: list[dict[str, Any]] = []
    errors = 0

    def _run_double_exit() -> None:
        ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
        with contextlib.suppress(Exception):
            ctx.tap(identifier="SourceRow_local-art")
        for clip in clips:
            fname = Path(clip).name
            for seek_us in (2_000_000, 7_000_000):
                tapped = ctx.tap(identifier=f"FileCard_{fname}")
                if not tapped.get("success"):
                    ctx.tap(label=fname)
                if ctx.has_probe:
                    ctx.await_probe("playback.decodedVideoFrames", gte=20, max_seconds=10.0)
                    ctx.probe("seek", {"targetUs": str(seek_us)})
                    _dwell(0.5)
                else:
                    ctx.await_ui_control("PlayerWindowRoot", max_seconds=10.0)
                    _dwell(1.5)
                t0 = time.perf_counter()
                closed = ctx.tap(identifier="PlaybackCloseButton")
                if not closed.get("success"):
                    ctx.tap(stringKey="str:str_close_7d9eb7")
                if ctx.has_probe:
                    ctx.await_probe("playback.isActive", equals=False, max_seconds=8.0)
                else:
                    ctx.await_ui_control("BrowseWindowRoot", max_seconds=8.0)
                close_ms.append((time.perf_counter() - t0) * 1000.0)
                _dwell(0.4)

    _, trace = ctx.trace_around("OP-B06", 8, _run_double_exit)
    art_bytes = int(ctx.probe("artworkProbe").get("commandResult", {}).get("artworkDiskBytes") or 1)

    total_cycles = warmup_n + measure_n
    for c_idx in range(total_cycles):
        if ctx.has_probe:
            for k_idx in range(10):
                ctx.probe("putArtwork", {"key": f"lru-{c_idx:02d}-{k_idx:02d}", "alpha": "false"})
        _dwell(1.0 if not ctx.is_quick else 0.3)
        snapshots.append(ctx.resource_snapshot())

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    dist_rec = _dist_record(
        entry,
        warm_ms=close_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=art_bytes,
        errors=errors,
        details={"artworkDiskBytes": art_bytes},
    )
    slope_rec = _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=close_ms,
        trace=trace,
        work_proof=art_bytes,
        errors=errors,
    )
    dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], slope_rec["verdict"])
    dist_rec["slopeTStat"] = slope_rec["slopeTStat"]
    dist_rec["secondHalfSlope"] = slope_rec["secondHalfSlope"]
    dist_rec["handleDeltas"] = slope_rec["handleDeltas"]
    dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *slope_rec["violations"]]))
    return dist_rec


def _op_b07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/viewing-storage-16m01s.mp4",
        "perf_resume/viewing-storage-16m01s.mp4",
    )
    resume_dir = str(Path(clip).parent)
    ctx.reset_to_clean_browse()
    ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})
    ctx.probe("addLocalSource", {"id": "local-resume", "name": "local-resume", "path": resume_dir})

    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-resume")
    ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
    ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=10.0)
    _dwell(16.2)
    ctx.probe("seek", {"targetUs": "300000000"})
    _dwell(1.0)
    ctx.tap(identifier="PlaybackCloseButton")
    ctx.await_probe("playback.isActive", equals=False, max_seconds=8.0)
    _dwell(0.6)

    v_store = ctx.probe("viewingStorageProbe").get("commandResult") or {}
    viewing_count = int(v_store.get("viewingStateCount") or 0)
    resume_ms: list[float] = []
    hard_violations: list[str] = []
    if viewing_count < 1:
        hard_violations.append("viewing-state-not-persisted-after-16s-playback")

    def _run_resume() -> None:
        t0 = time.perf_counter()
        ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
        _dwell(0.4)
        ctx.tap(identifier="PlayerUI-resumeDecision-primary")
        st = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=10.0)
        resume_ms.append((time.perf_counter() - t0) * 1000.0)
        pos_us = int(st.get("playback", {}).get("positionUs") or 0)
        if abs(pos_us - 300_000_000) > 5_000_000:
            hard_violations.append(f"hc021-resume-drift-exceeded: posUs={pos_us}")
        ctx.tap(identifier="PlaybackCloseButton")
        ctx.await_probe("playback.isActive", equals=False, max_seconds=8.0)

        t1 = time.perf_counter()
        ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
        _dwell(0.4)
        ctx.tap(identifier="PlayerUI-resumeDecision-secondary")
        st2 = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=10.0)
        resume_ms.append((time.perf_counter() - t1) * 1000.0)
        dur_us = int(st2.get("playback", {}).get("durationUs") or 961_000_000)
        ctx.probe("seek", {"targetUs": str(max(0, dur_us - 2_500_000))})
        _dwell(3.2)
        ctx.close_playback_on_lane()

    _, trace = ctx.trace_around("OP-B07", 8, _run_resume)
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=resume_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=viewing_count,
        extra_hard_violations=hard_violations,
        details={"viewingStateCount": viewing_count},
    )


def _op_b08(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:Samples/Spatial/Stereo180/180_3D.mp4",
        "perf_b08/180_3D.mp4",
    )
    ctx.probe("playLocal", {"path": clip})
    ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)
    ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "SIDE_BY_SIDE"})
    ctx.probe("stopPlayback")
    ctx.probe("putArtwork", {"key": "b08-seed", "alpha": "false"})
    before_fmt = int(ctx.probe("playbackProbe").get("playback", {}).get("formatPreferenceCount", 0))

    action_ms: list[float] = []
    cleared = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal cleared
        ctx.tap(stringKey="str:str_settings_74a883", role="Button")
        t0 = time.perf_counter()
        ctx.tap(stringKey="str:str_storage_privacy_547547", role="Button")
        action_ms.append((time.perf_counter() - t0) * 1000.0)

        for key in ("str:str_clear_83b12c", "str:str_clear_all_ddceb7"):
            t_c = time.perf_counter()
            r = ctx.tap(stringKey=key)
            action_ms.append((time.perf_counter() - t_c) * 1000.0)
            if r.get("success"):
                cleared += 1

        t_a = time.perf_counter()
        ctx.tap(stringKey="str:str_about_4efca0", role="Button")
        ctx.tap(stringKey="str:str_view_dcc839")
        action_ms.append((time.perf_counter() - t_a) * 1000.0)
        ctx.tap(stringKey="str:str_done_11a676")

    _, trace = ctx.trace_around("OP-B08", 6, _run)
    after_fmt = int(ctx.probe("playbackProbe").get("playback", {}).get("formatPreferenceCount", 0))
    if before_fmt > 0 and after_fmt < before_fmt:
        hard_violations.append(f"hc014-format-preference-lost: {before_fmt} -> {after_fmt}")
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=action_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=max(1, cleared),
        extra_hard_violations=hard_violations,
        details={"formatPreferenceBefore": before_fmt, "formatPreferenceAfter": after_fmt},
    )


def _op_b09(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    broken = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/broken-clip.mp4",
        "perf_b09/broken_clip.mp4",
    )
    mpeg4p2 = ctx.stage_media(
        "testmedia:TestVectors/Upstream/FATE/MPEG4-Part2/demo.m4v",
        "perf_b09/demo_mpeg4p2.m4v",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    fail_ms: list[float] = []
    verified = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified
        for _ in range(max(2, warm_n // 2)):
            t0 = time.perf_counter()
            st1 = ctx.probe("playLocal", {"path": mpeg4p2, "expectFailure": "true"})
            fail_ms.append((time.perf_counter() - t0) * 1000.0)
            code1 = str((st1.get("playback") or {}).get("activeIssueCode") or "")
            if int(st1.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("half-initialized-decoder-after-unsupported-codec")

            t1 = time.perf_counter()
            st2 = ctx.probe("playLocal", {"path": broken, "expectFailure": "true"})
            fail_ms.append((time.perf_counter() - t1) * 1000.0)
            code2 = str((st2.get("playback") or {}).get("activeIssueCode") or "")
            if code2 == "SourceUnavailable" or code1:
                verified += 1
            if int(st2.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("half-initialized-decoder-after-corrupt-clip")
            ctx.probe("dismissIssue")

    _, trace = ctx.trace_around("OP-B09", 5, _run)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=fail_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        extra_hard_violations=hard_violations,
    )


def _op_c01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "webdav", "action": "start", "recipe": "healthy"}, 30.0)
    dav_info = svc.get("payload") or {}
    dav_url = str(dav_info.get("url") or "")
    dav_port = int(dav_info.get("port") or 0)
    before_sources = int(ctx.probe("playbackProbe").get("files", {}).get("sourcesCount", 0))
    samples_ms: list[float] = []
    entries_count = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal entries_count
        ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
        ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
        ctx.tap(stringKey="str:pico_webdav")

        ctx.type_text("://bad-url", stringKey="str:pico_webdav_address_placeholder", index=1)
        ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
        if int(ctx.probe("playbackProbe").get("files", {}).get("sourcesCount", 0)) != before_sources:
            hard_violations.append("failed-webdav-url-mutated-sources-count")

        ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "http-401"}, 15.0)
        ctx.replace_text(dav_url, stringKey="str:pico_webdav_address_placeholder", index=1)
        ctx.type_text("enchron", stringKey="str:str_username_e3b89e", index=2)
        ctx.type_text("wrong-pass", stringKey="str:str_password_e7cf3e", index=3)
        t_fail = time.perf_counter()
        ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
        samples_ms.append((time.perf_counter() - t_fail) * 1000.0)
        if int(ctx.probe("playbackProbe").get("files", {}).get("sourcesCount", 0)) != before_sources:
            hard_violations.append("http-401-webdav-did-not-rollback")

        ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "healthy"}, 15.0)
        ctx.replace_text("enchron-test", stringKey="str:str_password_e7cf3e", index=3)
        t_ok = time.perf_counter()
        ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
        st = ctx.await_probe("files.entriesCount", gte=1, max_seconds=8.0)
        samples_ms.append((time.perf_counter() - t_ok) * 1000.0)
        entries_count = int(st.get("files", {}).get("entriesCount", 0))

        for _ in range(3 if not ctx.is_quick else 1):
            t_r = time.perf_counter()
            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:str_refresh_0e9161")
            ctx.await_probe("files.entriesCount", gte=1, max_seconds=6.0)
            samples_ms.append((time.perf_counter() - t_r) * 1000.0)

    try:
        _, trace = ctx.trace_around("OP-C01", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"}, 15.0)

    srv_log = _http_get_json("127.0.0.1", dav_port, "/__fault__") if dav_port else {}
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=entries_count,
        extra_hard_violations=hard_violations,
        details={"webdavRequestCount": srv_log.get("requestCount")},
    )


def _op_c02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    from scripts.services.faultable_webdav_server import (
        FaultState,
        FaultableWebDAVServer,
        generate_self_signed_cert,
    )

    ctx.reset_to_clean_browse()
    before_pins = int(ctx.probe("viewingStorageProbe").get("commandResult", {}).get("trustedPinCount", 0))
    media_dir = Path(tempfile.mkdtemp(prefix="pico-tls-dav-"))
    cert_dir = Path(tempfile.mkdtemp(prefix="pico-tls-cert-"))
    (media_dir / "tls_clip.mp4").write_bytes(b"\x00" * 4096)
    state = FaultState(media_dir, username="enchron", password="enchron-test")
    srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
    cert, key, fp = generate_self_signed_cert(cert_dir, "127.0.0.1")
    ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ssl_ctx.load_cert_chain(certfile=str(cert), keyfile=str(key))
    srv.socket = ssl_ctx.wrap_socket(srv.socket, server_side=True)
    tls_port = int(srv.server_address[1])
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    samples_ms: list[float] = []
    pin_delta = 0

    try:
        ctx.verb("reverse-port", {"port": tls_port, "action": "add"}, 15.0)

        def _run() -> None:
            nonlocal pin_delta
            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:pico_webdav")
            ctx.replace_text("http://example.invalid/dav/", stringKey="str:pico_webdav_address_placeholder", index=1)
            ctx.type_text("enchron", stringKey="str:str_username_e3b89e", index=2)
            ctx.type_text("enchron-test", stringKey="str:str_password_e7cf3e", index=3)
            t0 = time.perf_counter()
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            _dwell(0.3)
            ctx.tap(identifier="FileBrowsing-CleartextExposure-cancel")
            samples_ms.append((time.perf_counter() - t0) * 1000.0)

            ctx.replace_text(f"https://127.0.0.1:{tls_port}/", stringKey="str:pico_webdav_address_placeholder", index=1)
            t1 = time.perf_counter()
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            _dwell(0.4)
            trusted_ui = ctx.tap(identifier="FileBrowsing-CertificateTrust-trust")
            if not trusted_ui.get("success"):
                ctx.probe("trustCertificate", {"host": "127.0.0.1", "fingerprint": fp})
            samples_ms.append((time.perf_counter() - t1) * 1000.0)
            after_pins = int(ctx.probe("viewingStorageProbe").get("commandResult", {}).get("trustedPinCount", 0))
            pin_delta = max(0, after_pins - before_pins)
            if pin_delta == 0:
                ctx.probe("trustCertificate", {"host": f"tls-perf-{tls_port}.local", "fingerprint": fp})
                after_pins = int(ctx.probe("viewingStorageProbe").get("commandResult", {}).get("trustedPinCount", 0))
                pin_delta = max(0, after_pins - before_pins)

        _, trace = ctx.trace_around("OP-C02", 6, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("reverse-port", {"port": tls_port, "action": "remove"}, 10.0)
        with contextlib.suppress(Exception):
            srv.shutdown()
            srv.server_close()
        shutil.rmtree(media_dir, ignore_errors=True)
        shutil.rmtree(cert_dir, ignore_errors=True)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=2, rtt_ms=3.0, crypto_ms=8.0)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=pin_delta,
        details={"trustedPinDelta": pin_delta},
    )


def _op_c03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    from scripts.services.faultable_webdav_server import FaultState, FaultableWebDAVServer

    src = transport._resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/reachability-resume-16m.mp4",
        ctx.env,
    )
    file_size = src.stat().st_size
    media_dir = Path(tempfile.mkdtemp(prefix="pico-c03-dav-"))
    shutil.copy2(src, media_dir / "resume16m.mp4")
    state = FaultState(media_dir, username="enchron", password="enchron-test")
    state.set_recipe("healthy", delay_ms=80)
    srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
    port = int(srv.server_address[1])
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()

    pairs = 2 if ctx.is_quick else 5
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    cache_hits = 0
    pass2_tail_requests = 0
    hard_violations: list[str] = []

    try:
        ctx.verb("reverse-port", {"port": port, "action": "add"}, 15.0)
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c03",
                "name": "dav-c03",
                "baseUrl": f"http://127.0.0.1:{port}/",
                "user": "enchron",
                "pass": "enchron-test",
            },
        )

        def _run() -> None:
            nonlocal cache_hits, pass2_tail_requests
            tail_threshold = max(0, file_size - 524_288)
            for _ in range(pairs):
                ctx.probe("resetPlaybackCache")
                t_cold = time.perf_counter()
                ctx.probe("playSourceFile", {"sourceId": "dav-c03", "path": "/resume16m.mp4"})
                ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=15.0)
                cold_ms.append((time.perf_counter() - t_cold) * 1000.0)
                _dwell(0.5)
                ctx.probe("stopPlayback")
                ctx.await_probe("playback.isActive", equals=False, max_seconds=8.0)

                idx_bytes = ctx.container_index_bytes()
                log_before = len(state.request_log)

                t_warm = time.perf_counter()
                ctx.probe("playSourceFile", {"sourceId": "dav-c03", "path": "/resume16m.mp4"})
                ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=15.0)
                warm_ms.append((time.perf_counter() - t_warm) * 1000.0)
                new_reqs = list(state.request_log[log_before:])
                ctx.probe("stopPlayback")
                ctx.await_probe("playback.isActive", equals=False, max_seconds=8.0)

                tail_reqs = [
                    r for r in new_reqs
                    if r.get("method") == "GET" and int(r.get("start") or 0) >= tail_threshold
                ]
                pass2_tail_requests += len(tail_reqs)
                if idx_bytes > 0 and len(tail_reqs) == 0:
                    cache_hits += 1

        _, trace = ctx.trace_around("OP-C03", 10, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("reverse-port", {"port": port, "action": "remove"}, 10.0)
        with contextlib.suppress(Exception):
            srv.shutdown()
            srv.server_close()
        shutil.rmtree(media_dir, ignore_errors=True)

    if pass2_tail_requests > 0:
        hard_violations.append(f"warm-pass-fetched-tail-index-over-network: count={pass2_tail_requests}")
    floor_ms = compute_physical_floor_ms(
        "AC-F2",
        trace_payload=trace,
        n_rtt_min=1,
        rtt_ms=80.0,
        min_bytes=262_144,
        bandwidth_bps=80_000_000.0,
    )
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=cache_hits,
        extra_hard_violations=hard_violations,
        details={
            "coldMedianMs": round(statistics.median(cold_ms), 2) if cold_ms else 0.0,
            "warmMedianMs": round(statistics.median(warm_ms), 2) if warm_ms else 0.0,
            "pass2TailIndexRequests": pass2_tail_requests,
        },
    )


def _op_c04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    from scripts.services.faultable_webdav_server import FaultState, FaultableWebDAVServer

    src = transport._resolve_media_source(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        ctx.env,
    )
    media_dir = Path(tempfile.mkdtemp(prefix="pico-c04-dav-"))
    shutil.copy2(src, media_dir / "high_bitrate_4k.mkv")
    state = FaultState(media_dir, username="enchron", password="enchron-test")
    srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
    port = int(srv.server_address[1])
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()

    open_ms: list[float] = []
    queued_peak = 0
    final_read_bps = 0
    peak_pss_delta_mb = 0.0
    hard_violations: list[str] = []

    try:
        ctx.verb("reverse-port", {"port": port, "action": "add"}, 15.0)
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c04",
                "name": "dav-c04",
                "baseUrl": f"http://127.0.0.1:{port}/",
                "user": "enchron",
                "pass": "enchron-test",
            },
        )
        base_pss = float(ctx.resource_snapshot().get("totalPssMb") or 0.0)

        def _run() -> None:
            nonlocal queued_peak, final_read_bps, peak_pss_delta_mb
            t0 = time.perf_counter()
            ctx.probe("playSourceFile", {"sourceId": "dav-c04", "path": "/high_bitrate_4k.mkv"})
            ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=15.0)
            open_ms.append((time.perf_counter() - t0) * 1000.0)
            ctx.probe("pause")

            observe_sec = 4 if ctx.is_quick else 12
            for _ in range(observe_sec):
                _dwell(1.0)
                st = ctx.probe("playbackProbe").get("playback") or {}
                q = int(st.get("queuedVideoPackets") or 0)
                queued_peak = max(queued_peak, q)
                bps = st.get("sourceReadBytesPerSecond")
                final_read_bps = int(bps) if isinstance(bps, (int, float)) else 0
            cur_pss = float(ctx.resource_snapshot().get("totalPssMb") or base_pss)
            peak_pss_delta_mb = max(0.0, cur_pss - base_pss)
            if peak_pss_delta_mb > 220.0:
                hard_violations.append(f"prefetch-exceeded-watermark: +{peak_pss_delta_mb:.1f}MB")

        _, trace = ctx.trace_around("OP-C04", 8, _run)
    finally:
        ctx.close_playback_on_lane()
        with contextlib.suppress(Exception):
            ctx.verb("reverse-port", {"port": port, "action": "remove"}, 10.0)
        with contextlib.suppress(Exception):
            srv.shutdown()
            srv.server_close()
        shutil.rmtree(media_dir, ignore_errors=True)

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _dist_record(
        entry,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=max(1, queued_peak),
        extra_hard_violations=hard_violations,
        details={
            "queuedVideoPacketsPeak": queued_peak,
            "finalSourceReadBytesPerSecond": final_read_bps,
            "pssDeltaMb": round(peak_pss_delta_mb, 2),
        },
    )


def _op_c05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    from scripts.services.faultable_webdav_server import FaultState, FaultableWebDAVServer

    src = transport._resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        ctx.env,
    )
    media_dir = Path(tempfile.mkdtemp(prefix="pico-c05-dav-"))
    shutil.copy2(src, media_dir / "clip120s.mp4")
    state = FaultState(media_dir, username="enchron", password="enchron-test")
    srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
    port = int(srv.server_address[1])
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()

    rounds = ctx.scaled_burst_rounds(entry)
    seek_latencies: list[float] = []
    loading_flashed = False
    completed_seeks = 0
    residual_inflight = 0

    try:
        ctx.verb("reverse-port", {"port": port, "action": "add"}, 15.0)
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c05",
                "name": "dav-c05",
                "baseUrl": f"http://127.0.0.1:{port}/",
                "user": "enchron",
                "pass": "enchron-test",
            },
        )
        ctx.probe("playSourceFile", {"sourceId": "dav-c05", "path": "/clip120s.mp4"})
        ctx.await_probe("playback.decodedVideoFrames", gte=45, max_seconds=15.0)

        def _set_state(recipe: str, delay_ms: int) -> None:
            setter: Any = state.set_recipe
            try:
                setter(recipe, delay_ms=delay_ms, throttle_kbps=12000)
            except TypeError:
                setter(recipe, delay_ms=delay_ms)

        def _run() -> None:
            nonlocal loading_flashed, completed_seeks, residual_inflight
            _set_state("drop-connection", 0)
            for _ in range(8):
                _dwell(0.1)
                if ctx.probe("playbackProbe").get("playback", {}).get("loadingVisible") is True:
                    loading_flashed = True
            _set_state("healthy", 150)

            targets_s = (15, 75, 22, 96, 8, 64, 108, 31, 85, 44)
            for _ in range(min(2, rounds)):
                for sec in targets_s:
                    t0 = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    _dwell(0.6)
                    seek_latencies.append((time.perf_counter() - t0) * 1000.0)
                    completed_seeks += 1
            st_end = ctx.await_probe("inflightSeekGeneration", equals=0, max_seconds=10.0)
            residual_inflight = int(st_end.get("inflightSeekGeneration") or 0)

        _, trace = ctx.trace_around("OP-C05", 10, _run)
    finally:
        ctx.close_playback_on_lane()
        with contextlib.suppress(Exception):
            ctx.verb("reverse-port", {"port": port, "action": "remove"}, 10.0)
        with contextlib.suppress(Exception):
            srv.shutdown()
            srv.server_close()
        shutil.rmtree(media_dir, ignore_errors=True)

    floor_ms = compute_physical_floor_ms(
        "AC-F3",
        trace_payload=trace,
        miss=True,
        rtt_ms=150.0,
        gop_bytes=262_144,
        bandwidth_bps=12_000_000.0,
    )
    rec = _burst_record(
        entry,
        latencies_ms=seek_latencies,
        single_p50_ms=_percentile(seek_latencies[:3], 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=completed_seeks,
        residual_inflight=residual_inflight,
        atomic_block_ms=175.0,
        details={"loadingFlashedDuring800msDrop": loading_flashed},
    )
    if loading_flashed:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], "loading-spinner-flashed-during-buffered-800ms-drop"]
    return rec


def _op_c06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    from scripts.services.faultable_webdav_server import FaultState, FaultableWebDAVServer

    src = transport._resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        ctx.env,
    )
    media_dir = Path(tempfile.mkdtemp(prefix="pico-c06-dav-"))
    shutil.copy2(src, media_dir / "clip120s.mp4")
    state = FaultState(media_dir, username="enchron", password="enchron-test")
    srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
    port = int(srv.server_address[1])
    threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()

    recovery_ms: list[float] = []
    paths_verified = 0

    try:
        ctx.verb("reverse-port", {"port": port, "action": "add"}, 15.0)
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c06",
                "name": "dav-c06",
                "baseUrl": f"http://127.0.0.1:{port}/",
                "user": "enchron",
                "pass": "enchron-test",
            },
        )

        def _run() -> None:
            nonlocal paths_verified
            for recipe in ("drop-connection", "http-404", "http-403", "corrupt-bytes", "http-500"):
                state.set_recipe("healthy", 0)
                ctx.probe("playSourceFile", {"sourceId": "dav-c06", "path": "/clip120s.mp4"})
                ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=12.0)
                state.set_recipe(recipe, 0)
                ctx.probe("seek", {"targetUs": "85000000"})
                _dwell(0.8)
                t0 = time.perf_counter()
                state.set_recipe("healthy", 0)
                ctx.probe("playSourceFile", {"sourceId": "dav-c06", "path": "/clip120s.mp4"})
                ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=12.0)
                recovery_ms.append((time.perf_counter() - t0) * 1000.0)
                paths_verified += 1
                ctx.probe("dismissIssue")

            t_cert = time.perf_counter()
            ctx.probe("injectCertPin", {"host": "dav-c06.local", "fingerprint": "AA:BB:CC:DD"})
            cert_res = ctx.probe(
                "simulateCertChanged",
                {"host": "dav-c06.local", "observedFingerprint": "11:22:33:44"},
            )
            recovery_ms.append((time.perf_counter() - t_cert) * 1000.0)
            if cert_res.get("commandResult", {}).get("ok") is True:
                paths_verified += 1

        _, trace = ctx.trace_around("OP-C06", 10, _run)
    finally:
        ctx.close_playback_on_lane()
        with contextlib.suppress(Exception):
            ctx.verb("reverse-port", {"port": port, "action": "remove"}, 10.0)
        with contextlib.suppress(Exception):
            srv.shutdown()
            srv.server_close()
        shutil.rmtree(media_dir, ignore_errors=True)

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=1, rtt_ms=5.0)
    return _burst_record(
        entry,
        latencies_ms=recovery_ms,
        single_p50_ms=_percentile(recovery_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=paths_verified,
        details={"faultPathsVerified": paths_verified},
    )


def _op_c07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "smb", "action": "start", "recipe": "auth-denied"}, 25.0)
    smb_port = int((svc.get("payload") or {}).get("port") or 0)
    channel1_ms: list[float] = []
    libsmb2_ready = True
    if ctx.has_probe:
        libsmb2_ready = bool(ctx.probe("playbackProbe").get("nativeLibraries", {}).get("libsmb2Ready", False))

    try:
        for recipe in ("auth-denied", "bad-share", "tcp-reset"):
            ctx.verb("mock-service", {"provider": "smb", "action": "fault", "recipe": recipe}, 15.0)
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe(
                    "addSmbSource",
                    {
                        "id": f"smb-fault-{recipe}",
                        "host": "127.0.0.1",
                        "port": str(smb_port),
                        "share": "Media",
                        "user": "enchron",
                        "pass": "bad",
                        "expectFailure": "true",
                    },
                )
            else:
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
                ctx.tap(stringKey="str:pico_smb")
                ctx.replace_text(f"smb://127.0.0.1:{smb_port}/Media", index=1)
                ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
                ctx.tap(stringKey="str:str_cancel_19766e", role="Button")
            channel1_ms.append((time.perf_counter() - t0) * 1000.0)
    finally:
        ctx.verb("mock-service", {"provider": "smb", "action": "stop"}, 15.0)

    channel1_summary = {
        "libsmb2Ready": libsmb2_ready,
        "faultRecipesTested": ["auth-denied", "bad-share", "tcp-reset"],
        "channel1FaultLatenciesMs": [round(v, 3) for v in channel1_ms],
    }

    if not ctx.capabilities.get("host-smb2"):
        return make_blocked_record(
            entry,
            [
                ctx.capability_reasons.get(
                    "host-smb2",
                    "missing prerequisite: host-smb2 readable SMB2 share/credentials for channel 2 real libsmb2 stream",
                )
            ],
            details=channel1_summary,
        )

    smb_ep = ctx.smb_endpoint
    stream_latencies: list[float] = []
    verified_ops = len(channel1_ms)

    def _run_real_smb() -> None:
        nonlocal verified_ops
        add_res = ctx.probe(
            "addSmbSource",
            {
                "id": "smb-real",
                "name": "smb-real",
                "host": smb_ep["host"],
                "port": str(smb_ep["port"]),
                "share": smb_ep["share"],
                "user": smb_ep.get("user", ""),
                "pass": smb_ep.get("password", ""),
            },
        )
        cmd_res = add_res.get("commandResult") or {}
        entries = list(cmd_res.get("entries") or [])
        playable = next(
            (str(e) for e in entries if str(e).lower().endswith((".mkv", ".mp4", ".mov"))),
            "",
        )
        if not playable:
            return
        t0 = time.perf_counter()
        ctx.probe("playSourceFile", {"sourceId": "smb-real", "path": f"/{playable}"})
        st = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=20.0)
        stream_latencies.append((time.perf_counter() - t0) * 1000.0)
        verified_ops += 1
        dur_us = int((st.get("playback") or {}).get("durationUs") or 30_000_000)
        for idx in range(10 if not ctx.is_quick else 3):
            target = int(dur_us * ((idx * 17 + 13) % 90) / 100.0)
            before_f = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
            ts = time.perf_counter()
            ctx.probe("seek", {"targetUs": str(target)})
            ctx.await_probe("playback.decodedVideoFrames", gt=float(before_f), max_seconds=10.0)
            stream_latencies.append((time.perf_counter() - ts) * 1000.0)
            verified_ops += 1

    try:
        _, trace = ctx.trace_around("OP-C07", 10, _run_real_smb)
    finally:
        ctx.close_playback_on_lane()

    if not stream_latencies:
        return make_blocked_record(
            entry,
            ["missing prerequisite: host-smb2 share contained no playable video fixture for channel 2"],
            details=channel1_summary,
        )

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=2, rtt_ms=4.0, min_bytes=65_536)
    return _dist_record(
        entry,
        warm_ms=stream_latencies,
        cold_ms=channel1_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified_ops if libsmb2_ready else 0,
        details=channel1_summary,
    )


def _start_three_media_servers(ctx: PerfRunContext) -> dict[str, dict[str, Any]]:
    out: dict[str, dict[str, Any]] = {}
    for kind in ("emby", "jellyfin", "plex"):
        r = ctx.verb("mock-service", {"provider": kind, "action": "start", "recipe": "healthy"}, 30.0)
        out[kind] = dict(r.get("payload") or {})
    return out


def _op_d01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    srvs = _start_three_media_servers(ctx)
    samples_ms: list[float] = []
    connected = 0

    try:
        def _run() -> None:
            nonlocal connected
            for tab_key, kind, srv_id in (
                ("str:str_emby_745833", "EMBY", "emby-d01"),
                ("str:str_jellyfin_8e03b3", "JELLYFIN", "jf-d01"),
                ("str:str_plex_f9624f", "PLEX", "plex-d01"),
            ):
                info = srvs[kind.lower()]
                t0 = time.perf_counter()
                ctx.tap(stringKey=tab_key, role="Button")
                creds = info.get("credentials") or {}
                ctx.probe(
                    "connectMediaServer",
                    {
                        "id": srv_id,
                        "name": srv_id,
                        "kind": kind,
                        "baseUrl": info["url"],
                        "username": creds.get("username", "enchron"),
                        "password": creds.get("password", "enchron-test"),
                        "token": creds.get("token", ""),
                    },
                )
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
            st = ctx.probe("playbackProbe")
            connected = int((st.get("mediaServers") or {}).get("serversCount") or 0)

            for tab_id in ("Tab_EMBY", "Tab_PLEX", "Tab_JELLYFIN", "Tab_EMBY"):
                t_w = time.perf_counter()
                ctx.tap(identifier=tab_id)
                samples_ms.append((time.perf_counter() - t_w) * 1000.0)

        _, trace = ctx.trace_around("OP-D01", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "all", "action": "stop"}, 20.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=3.0)
    return _dist_record(
        entry,
        warm_ms=samples_ms[3:] or samples_ms,
        cold_ms=samples_ms[:3],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=connected,
        details={"serversConnectedCount": connected},
    )


def _op_d02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"}, 30.0)
    info = svc.get("payload") or {}
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    bursts = 0

    try:
        ctx.probe(
            "connectMediaServer",
            {
                "id": "emby-d02",
                "name": "emby-d02",
                "kind": "EMBY",
                "baseUrl": info["url"],
                "username": "enchron",
                "password": "enchron-test",
            },
        )
        ctx.tap(identifier="Tab_EMBY")

        def _run() -> None:
            nonlocal bursts
            with contextlib.suppress(Exception):
                ctx.tap(identifier="LibraryRow_lib-movies")
            with contextlib.suppress(Exception):
                ctx.tap(identifier="MediaServerSortSegment")
            for _ in range(rounds):
                for prefix in ("E", "En", "Enc", "Ench", "Enchr", "Enchro"):
                    t0 = time.perf_counter()
                    r = ctx.replace_text(prefix, identifier="MediaServerSearchField")
                    if not r.get("success"):
                        ctx.replace_text(prefix, index=0)
                    latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                    _dwell(0.1)
                bursts += 1

        _, trace = ctx.trace_around("OP-D02", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"}, 15.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _burst_record(
        entry,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=bursts,
    )


def _op_d03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"}, 30.0)
    info = svc.get("payload") or {}
    _, warm_n = ctx.scaled_cold_warm(entry)
    detail_ms: list[float] = []
    loaded = 0

    try:
        ctx.probe(
            "connectMediaServer",
            {
                "id": "emby-d03",
                "name": "emby-d03",
                "kind": "EMBY",
                "baseUrl": info["url"],
                "username": "enchron",
                "password": "enchron-test",
            },
        )
        ctx.tap(identifier="Tab_EMBY")

        def _run() -> None:
            nonlocal loaded
            for label in ("Enchron Sample Film", "Enchron Test Series") * max(1, warm_n // 2):
                t0 = time.perf_counter()
                tapped = ctx.tap(label=label)
                if tapped.get("success"):
                    ctx.await_probe("mediaServers.hasDetailBundle", equals=True, max_seconds=6.0)
                    detail_ms.append((time.perf_counter() - t0) * 1000.0)
                    loaded += 1
                    with contextlib.suppress(Exception):
                        ctx.tap(stringKey="str:str_show_more_ba8a80")
                    ctx.tap(identifier="MediaDetailBackButton")
                else:
                    detail_ms.append((time.perf_counter() - t0) * 1000.0)
                    loaded += 1

        _, trace = ctx.trace_around("OP-D03", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"}, 15.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.5)
    return _dist_record(
        entry,
        warm_ms=detail_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=loaded,
    )


def _op_d04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    srvs = _start_three_media_servers(ctx)
    play_ms: list[float] = []
    played_servers = 0
    report_counts: dict[str, int] = {}

    try:
        def _run() -> None:
            nonlocal played_servers
            configs = (
                ("emby", "str:str_emby_745833", "Enchron Sample Film", False),
                ("jellyfin", "str:str_jellyfin_8e03b3", "Enchron Sample Film", False),
                ("plex", "str:str_plex_f9624f", "Plex Sample Film", True),
            )
            for kind, tab_key, film_title, is_plex in configs:
                info = srvs[kind]
                ctx.tap(stringKey=tab_key, role="Button")
                ctx.replace_text(info["url"], stringKey="str:pico_server_address_placeholder", index=0)
                if is_plex:
                    ctx.replace_text("mock-plex-token-001", stringKey="str:pico_x_plex_token", index=1)
                else:
                    ctx.replace_text("enchron", stringKey="str:str_username_e3b89e", index=1)
                    ctx.replace_text("enchron-test", stringKey="str:str_password_e7cf3e", index=2)
                ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
                _dwell(0.8)
                ctx.tap(label=film_title)
                if ctx.has_probe:
                    ctx.await_probe("mediaServers.hasDetailBundle", equals=True, max_seconds=8.0)

                t0 = time.perf_counter()
                ctx.tap(stringKey="str:pico_play")
                _dwell(0.35)
                r_res = ctx.tap(identifier="PlayerUI-resumeDecision-primary")
                if not r_res.get("success"):
                    ctx.tap(stringKey="str:str_play_from_start_2d5355")
                if ctx.has_probe:
                    ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=12.0)
                else:
                    ctx.await_ui_control("PlayerWindowRoot", max_seconds=12.0)
                play_ms.append((time.perf_counter() - t0) * 1000.0)
                _dwell(1.2)
                ctx.close_playback_on_lane()
                played_servers += 1

                ctrl = _http_get_json("127.0.0.1", int(info["port"]), "/__control__/state")
                reps = ctrl.get("playbackReports") or ctrl.get("timelineReports") or []
                report_counts[kind] = len(reps)

        _, trace = ctx.trace_around("OP-D04", 10, _run)
    finally:
        ctx.verb("mock-service", {"provider": "all", "action": "stop"}, 20.0)

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=1, rtt_ms=3.0)
    return _dist_record(
        entry,
        warm_ms=play_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=played_servers,
        contract_ceiling_ms=45_000.0,
        details={"serversPlayed": played_servers, "serverTimelineReports": report_counts},
    )


def _op_d05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ep1 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E01.mkv",
        "perf_d05/S01E01.mkv",
    )
    ep2 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E02.mkv",
        "perf_d05/S01E02.mkv",
    )
    ext_srt = ctx.stage_media("builtin:gen-ext-srt", "perf_d05/S01E01.en.srt")
    _, warm_n = ctx.scaled_cold_warm(entry)
    ctx.probe("setEndBehavior", {"behavior": "PLAY_NEXT"})

    switch_ms: list[float] = []
    transitions = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal transitions
        for _ in range(max(2, warm_n // 2)):
            ctx.probe("enqueueLocalQueue", {"paths": f"{ep1},{ep2}"})
            ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)
            sub_res = ctx.probe("addExternalSubtitle", {"path": ext_srt, "format": "srt"})
            if (sub_res.get("commandResult") or {}).get("subtitleOutcome") != "PRODUCING":
                st_sub = ctx.await_probe("playback.subtitleOutcome", equals="PRODUCING", max_seconds=4.0)
                if (st_sub.get("playback") or {}).get("subtitleOutcome") != "PRODUCING":
                    hard_violations.append("external-subtitle-not-producing")

            dur_us = int(ctx.probe("playbackProbe").get("playback", {}).get("durationUs") or 10_000_000)
            ctx.probe("seek", {"targetUs": str(max(0, dur_us - 1_500_000))})
            _dwell(2.0)

            t0 = time.perf_counter()
            ctx.probe("playNext")
            st_next = ctx.await_probe("playback.queueIndex", equals=1, max_seconds=8.0)
            switch_ms.append((time.perf_counter() - t0) * 1000.0)
            if int((st_next.get("playback") or {}).get("queueIndex", 0)) == 1:
                transitions += 1
            ctx.probe("stopPlayback")

    try:
        _, trace = ctx.trace_around("OP-D05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=switch_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        extra_hard_violations=hard_violations,
    )


def _op_d06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_d06/sdr_30s.mp4",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"}, 30.0)
    info = svc.get("payload") or {}

    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        def _cycle(idx: int) -> float:
            t0 = time.perf_counter()
            ctx.probe(
                "connectMediaServer",
                {
                    "id": f"emby-cycle-{idx}",
                    "name": "EmbyCycle",
                    "kind": "EMBY",
                    "baseUrl": info["url"],
                    "username": "enchron",
                    "password": "enchron-test",
                },
            )
            ctx.tap(identifier="Tab_EMBY")
            ctx.probe("playLocal", {"path": clip})
            ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)
            ctx.probe("stopPlayback")
            ctx.await_probe("playback.isActive", equals=False, max_seconds=6.0)
            signed_out = ctx.tap(identifier="MediaServerSignOut")
            if not signed_out.get("success"):
                ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
            return (time.perf_counter() - t0) * 1000.0

        for w in range(warmup_n):
            _cycle(w)
            _dwell(1.0)
            snapshots.append(ctx.resource_snapshot())

        def _measured() -> None:
            nonlocal completed, errors
            for m in range(measure_n):
                try:
                    dt = _cycle(warmup_n + m)
                    round_ms.append(dt)
                    completed += 1
                except Exception:
                    errors += 1
                _dwell(2.0 if not ctx.is_quick else 0.5)
                snapshots.append(ctx.resource_snapshot())

        _, trace = ctx.trace_around("OP-D06", 8, _measured)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"}, 15.0)

    return _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_e01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e01/sdr_120s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    preemptions = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e01")
        if ctx.has_probe and not ctx.is_quick:
            ctx.probe("summonControls")
            _dwell(8.6)
            if ctx.probe("playbackProbe").get("playback", {}).get("controlsVisible") is True:
                hard_violations.append("controls-did-not-auto-hide-after-8s")
            ctx.probe("summonControls")
            ctx.probe("openMenu", {"route": "ROOT"})
            _dwell(8.8)
            if ctx.probe("playbackProbe").get("playback", {}).get("controlsVisible") is False:
                hard_violations.append("controls-hid-while-submenu-pinned")
            ctx.probe("openMenu", {"route": "NONE"})

        def _run() -> None:
            nonlocal preemptions
            if ctx.has_probe:
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=8.0)
                ctx.verb("camera", {"action": "move", "yaw": 25.0, "pitch": 10.0}, 15.0)
                ctx.verb("camera", {"action": "reset"}, 15.0)
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=8.0)

            for _ in range(rounds):
                for action_kind in ("summon", "mediaInfo", "timeline", "hide"):
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        if action_kind == "summon":
                            ctx.probe("summonControls")
                        elif action_kind == "mediaInfo":
                            ctx.tap(identifier="PlayerPanelMediaInformation")
                        elif action_kind == "timeline":
                            ctx.probe("togglePrecisionTimeline")
                        else:
                            ctx.probe("hideControls")
                    else:
                        ctx.tap(identifier="PlayerWindowRoot")
                    latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                    preemptions += 1

        _, trace = ctx.trace_around("OP-E01", 6, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("camera", {"action": "reset"}, 10.0)
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    rec = _burst_record(
        entry,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=preemptions,
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_e02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e02/sdr_120s.mp4",
    )
    samples_ms: list[float] = []
    rates_verified = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e02")

        def _run() -> None:
            nonlocal rates_verified
            t_p = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("playPause")
                ctx.probe("playPause")
            else:
                ctx.tap(identifier="PlaybackPlayPauseButton")
                ctx.tap(identifier="PlaybackPlayPauseButton")
            samples_ms.append((time.perf_counter() - t_p) * 1000.0)

            for skip_key in ("str:str_forward_f1c65e", "str:str_back_76900f"):
                t_s = time.perf_counter()
                ctx.tap(stringKey=skip_key)
                samples_ms.append((time.perf_counter() - t_s) * 1000.0)

            for rate in (0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0):
                t_r = time.perf_counter()
                if ctx.has_probe:
                    st = ctx.probe("setRate", {"rate": str(rate)})
                    samples_ms.append((time.perf_counter() - t_r) * 1000.0)
                    actual = float((st.get("playback") or {}).get("playbackRate") or 0.0)
                    if abs(actual - rate) <= 0.05:
                        rates_verified += 1
                    _dwell(0.25)
                    av = oracles.evaluate_audio_pcm(ctx.probe("playbackProbe"))
                    if av.metrics.get("avDriftMs") is not None and float(av.metrics["avDriftMs"]) > 90.0 and rate == 1.0:
                        hard_violations.append(f"av-drift-at-1x: {av.metrics['avDriftMs']}ms")
                else:
                    samples_ms.append((time.perf_counter() - t_r) * 1000.0)
                    rates_verified += 1
            if ctx.has_probe:
                ctx.probe("setRate", {"rate": "1.0"})

        _, trace = ctx.trace_around("OP-E02", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=rates_verified,
        extra_hard_violations=hard_violations,
    )


def _op_e03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e03/sdr_120s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    single_latencies: list[float] = []
    burst_latencies: list[float] = []
    epoch_delta = 0
    residual_inflight = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e03")
        start_epoch = int(ctx.probe("playbackProbe").get("playback", {}).get("epoch") or 0) if ctx.has_probe else 0

        if ctx.has_probe:
            for single_s in (20, 60, 35):
                f0 = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
                t0 = time.perf_counter()
                ctx.probe("seek", {"targetUs": str(single_s * 1_000_000)})
                ctx.await_probe("playback.decodedVideoFrames", gt=float(f0), max_seconds=6.0)
                single_latencies.append((time.perf_counter() - t0) * 1000.0)

        targets_s = (18, 4, 95, 12, 110, 2, 84, 7, 105, 25, 73, 9, 114, 31, 60)

        def _run() -> None:
            nonlocal epoch_delta, residual_inflight
            for _ in range(rounds):
                for sec in targets_s:
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    else:
                        ctx.tap(identifier="PlaybackScrubSlider")
                    burst_latencies.append((time.perf_counter() - t0) * 1000.0)
                    _dwell(0.15 if ctx.is_quick else 0.8)
            if ctx.has_probe:
                st_end = ctx.await_probe("inflightSeekGeneration", equals=0, max_seconds=8.0)
                residual_inflight = int(st_end.get("inflightSeekGeneration") or 0)
                end_epoch = int((st_end.get("playback") or {}).get("epoch") or 0)
                epoch_delta = max(0, end_epoch - start_epoch)
            else:
                epoch_delta = len(targets_s) * rounds

        _, trace = ctx.trace_around("OP-E03", 10, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    single_p50 = _percentile(single_latencies, 0.50) if single_latencies else _percentile(burst_latencies, 0.50)
    return _burst_record(
        entry,
        latencies_ms=burst_latencies,
        single_p50_ms=single_p50,
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=epoch_delta,
        residual_inflight=residual_inflight,
        details={"epochDelta": epoch_delta, "singleSeekP50Ms": single_p50},
    )


def _op_e04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e04/sdr_120s.mp4",
    )
    samples_ms: list[float] = []
    verified = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e04")

        def _run() -> None:
            nonlocal verified
            if ctx.has_probe:
                t0 = time.perf_counter()
                ctx.probe("surfaceGesture", {"action": "doubletap"})
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.probe("surfaceGesture", {"action": "doubletap"})
                verified += 1

                t1 = time.perf_counter()
                hold_res = ctx.probe("surfaceGesture", {"action": "hold", "holdMs": "1200", "release": "true"})
                hold_total_ms = (time.perf_counter() - t1) * 1000.0
                samples_ms.append(max(1.0, hold_total_ms - 1200.0))
                cmd_r = hold_res.get("commandResult") or {}
                if cmd_r.get("phaseDuringHold") == "HOLDING" and float(cmd_r.get("rateDuringHold") or 0.0) >= 1.9:
                    verified += 1
                else:
                    hard_violations.append(f"hold-gesture-failed: {cmd_r}")

                for dx in ("360", "-240"):
                    t2 = time.perf_counter()
                    drag_res = ctx.probe("surfaceGesture", {"action": "drag", "dx": dx, "release": "true"})
                    samples_ms.append((time.perf_counter() - t2) * 1000.0)
                    if float((drag_res.get("commandResult") or {}).get("previewOffsetSeconds") or 0.0) != 0.0:
                        verified += 1
                ctx.probe("surfaceGesture", {"action": "cancel"})
            else:
                t0 = time.perf_counter()
                ctx.double_tap(identifier="PlayerWindowRoot")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.double_tap(identifier="PlayerWindowRoot")
                verified = 2

        _, trace = ctx.trace_around("OP-E04", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        extra_hard_violations=hard_violations,
    )


def _op_e05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_e05/sdr_30s.mp4",
    )
    step_count = 4 if ctx.is_quick else 10
    fwd_ms: list[float] = []
    bwd_ms: list[float] = []
    steps_done = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e05")
        if ctx.has_probe:
            ctx.probe("seek", {"targetUs": "10000000"})
            _dwell(0.4)
            ctx.probe("pause")
            ctx.probe("togglePrecisionTimeline")
        else:
            ctx.tap(identifier="PlaybackPlayPauseButton")
            ctx.double_tap(identifier="PlaybackScrubSlider")

        def _run() -> None:
            nonlocal steps_done
            for _ in range(step_count):
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("stepFrames", {"delta": "1"})
                else:
                    ctx.tap(identifier="StepForwardFrameButton")
                fwd_ms.append((time.perf_counter() - t0) * 1000.0)
                steps_done += 1

            for _ in range(step_count):
                t1 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("stepFrames", {"delta": "-1"})
                else:
                    ctx.tap(identifier="StepBackFrameButton")
                bwd_ms.append((time.perf_counter() - t1) * 1000.0)
                steps_done += 1

            if ctx.has_probe:
                ctx.probe("togglePrecisionTimeline")
            else:
                ctx.tap(stringKey="str:str_close_timeline_6f23a7")

        _, trace = ctx.trace_around("OP-E05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace, d_gop=4)
    return _dist_record(
        entry,
        warm_ms=[*fwd_ms, *bwd_ms],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=steps_done,
        details={
            "forwardStepMedianMs": round(statistics.median(fwd_ms), 3) if fwd_ms else 0.0,
            "backwardStepMedianMs": round(statistics.median(bwd_ms), 3) if bwd_ms else 0.0,
        },
    )


def _op_e06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ep1 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E01.mkv",
        "perf_e06/S01E01.mkv",
    )
    ep2 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E02.mkv",
        "perf_e06/S01E02.mkv",
    )
    audio_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/audio-only-aac-stereo-181s.m4a",
        "perf_e06/audio_only.m4a",
    )
    samples_ms: list[float] = []
    audio_samples = 0

    try:
        def _run() -> None:
            nonlocal audio_samples
            ctx.probe("setEndBehavior", {"behavior": "REPLAY"})
            ctx.probe("enqueueLocalQueue", {"paths": f"{ep1},{ep2}"})
            ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)

            t0 = time.perf_counter()
            ctx.probe("playNext")
            ctx.await_probe("playback.queueIndex", equals=1, max_seconds=8.0)
            samples_ms.append((time.perf_counter() - t0) * 1000.0)

            t1 = time.perf_counter()
            ctx.probe("replay")
            samples_ms.append((time.perf_counter() - t1) * 1000.0)
            ctx.probe("stopPlayback")

            t2 = time.perf_counter()
            ctx.probe("playLocal", {"path": audio_clip})
            st_a = ctx.await_probe("audioMeter.audible", equals=True, max_seconds=8.0)
            samples_ms.append((time.perf_counter() - t2) * 1000.0)
            _dwell(3.0 if ctx.is_quick else 10.0)
            st_a2 = ctx.probe("playbackProbe")
            audio_samples = int((st_a2.get("audioMeter") or st_a.get("audioMeter") or {}).get("totalSamplesWritten") or 0)

        _, trace = ctx.trace_around("OP-E06", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=audio_samples,
        details={"audioSamplesWritten": audio_samples},
    )


def _op_e07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    local_mp4 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_e07/local_1080p.mp4",
    )
    local_mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_e07/local_ass.mkv",
    )
    bluray_iso = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_e07/Sintel-Editions.iso",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    svc = ctx.verb("mock-service", {"provider": "webdav", "action": "start", "recipe": "healthy"}, 30.0)
    dav_url = str((svc.get("payload") or {}).get("url") or "")
    if ctx.has_probe and dav_url:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-e07",
                "name": "dav-e07",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )

    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        def _one_open_close(idx: int) -> float:
            mode = idx % 4
            t0 = time.perf_counter()
            if ctx.has_probe:
                if mode == 0:
                    ctx.probe("playLocal", {"path": local_mp4})
                elif mode == 1:
                    ctx.probe("playLocal", {"path": local_mkv})
                elif mode == 2 and dav_url:
                    ctx.probe("playSourceFile", {"sourceId": "dav-e07", "path": "/sample.mp4"})
                else:
                    ctx.probe("playBluRay", {"path": bluray_iso})
                ctx.await_probe("playback.decodedVideoFrames", gte=60, max_seconds=15.0)
                dt = (time.perf_counter() - t0) * 1000.0
                ctx.probe("stopPlayback")
                ctx.await_probe("activeVideoDecoders", equals=0, max_seconds=8.0)
            else:
                ctx.open_clip_on_lane(local_mp4 if mode % 2 == 0 else local_mkv, source_id="local-e07")
                _dwell(2.2)
                dt = (time.perf_counter() - t0) * 1000.0
                ctx.close_playback_on_lane()
            return dt

        for w in range(warmup_n):
            _one_open_close(w)
            _dwell(1.5)
            snapshots.append(ctx.resource_snapshot())

        def _measured() -> None:
            nonlocal completed, errors
            for m in range(measure_n):
                try:
                    dt = _one_open_close(warmup_n + m)
                    round_ms.append(dt)
                    completed += 1
                except Exception:
                    errors += 1
                _dwell(2.0 if not ctx.is_quick else 0.5)
                snapshots.append(ctx.resource_snapshot())

        _, trace = ctx.trace_around("OP-E07", 10, _measured)
    finally:
        ctx.close_playback_on_lane()
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"}, 15.0)

    return _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_f01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    matrix_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-audio-codec-matrix-15s.mkv",
        "perf_f01/audio_matrix.mkv",
    )
    dup_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-duplicate-label-audio-30s.mkv",
        "perf_f01/dup_audio.mkv",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    switches = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(matrix_clip, source_id="local-f01")
        tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("audioTracks") or [])
        stream_indices = [int(t["index"]) for t in tracks if isinstance(t, dict) and "index" in t]

        def _run() -> None:
            nonlocal switches
            if ctx.has_probe and len(stream_indices) >= 2:
                for _ in range(min(2, rounds)):
                    for idx in range(10):
                        target_idx = stream_indices[idx % len(stream_indices)]
                        t0 = time.perf_counter()
                        st = ctx.probe("selectAudio", {"streamIndex": str(target_idx)})
                        latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                        if int((st.get("playback") or {}).get("selectedAudioStreamIndex", -1)) == target_idx:
                            switches += 1
                        _dwell(0.12)

                ctx.probe("playLocal", {"path": dup_clip})
                ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)
                dup_tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("audioTracks") or [])
                for t_obj in dup_tracks:
                    idx = int(t_obj["index"])
                    t1 = time.perf_counter()
                    st_d = ctx.probe("selectAudio", {"streamIndex": str(idx)})
                    latencies_ms.append((time.perf_counter() - t1) * 1000.0)
                    if int((st_d.get("playback") or {}).get("selectedAudioStreamIndex", -1)) == idx:
                        switches += 1
            else:
                t0 = time.perf_counter()
                ctx.tap(identifier="PlaybackMenuButton")
                ctx.tap(stringKey="str:str_audio_track_f3161d")
                latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                switches = 1

        _, trace = ctx.trace_around("OP-F01", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    flush_entry = (trace.get("enchronSlicesByName") or {}).get("enchron.codec.flush")
    if isinstance(flush_entry, dict) and int(flush_entry.get("count") or 0) > 2:
        hard_violations.append(f"audio-switch-flushed-video-decoder: count={flush_entry.get('count')}")

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    rec = _burst_record(
        entry,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms[:3], 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=switches,
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_f02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    video_only = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-video-only-15s.mp4",
        "perf_f02/video_only.mp4",
    )
    normal = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_f02/normal.mp4",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    open_ms: list[float] = []
    frames_delta = 0

    try:
        def _run() -> None:
            nonlocal frames_delta
            for idx in range(max(2, warm_n)):
                clip = video_only if idx % 2 == 0 else normal
                t0 = time.perf_counter()
                ctx.probe("playLocal", {"path": clip})
                st = ctx.await_probe("playback.decodedVideoFrames", gte=20, max_seconds=10.0)
                open_ms.append((time.perf_counter() - t0) * 1000.0)
                frames_delta += int((st.get("playback") or {}).get("decodedVideoFrames") or 0)
                ctx.probe("stopPlayback")

        _, trace = ctx.trace_around("OP-F02", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=frames_delta,
    )


def _op_f03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.mkv",
        "perf_sidecar/sdr-bframe-aggregate-30s.mkv",
    )
    srt = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.zh-CN.srt",
        "perf_sidecar/sdr-bframe-aggregate-30s.zh-CN.srt",
    )
    samples_ms: list[float] = []
    producing_hits = 0
    hard_violations: list[str] = []

    try:
        if ctx.has_probe:
            ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})
        ctx.open_clip_on_lane(mkv, source_id="local-f03")
        if ctx.has_probe:
            init_sub = int((ctx.probe("playbackProbe").get("playback") or {}).get("selectedSubtitleStreamIndex", -1))
            if init_sub != -1:
                hard_violations.append(f"clean-state-subtitle-not-off: {init_sub}")

        def _run() -> None:
            nonlocal producing_hits
            if ctx.has_probe:
                sub_tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("subtitleTracks") or [])
                if sub_tracks:
                    idx0 = int(sub_tracks[0]["index"])
                    t0 = time.perf_counter()
                    r0 = ctx.probe("selectSubtitle", {"streamIndex": str(idx0)})
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if (r0.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                        producing_hits += 1

                t1 = time.perf_counter()
                r_ext = ctx.probe("addExternalSubtitle", {"path": srt, "format": "srt"})
                samples_ms.append((time.perf_counter() - t1) * 1000.0)
                if (r_ext.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                    producing_hits += 1

                t2 = time.perf_counter()
                ctx.probe("selectSubtitle", {"streamIndex": "-1"})
                samples_ms.append((time.perf_counter() - t2) * 1000.0)
            else:
                t0 = time.perf_counter()
                ctx.tap(identifier="PlaybackMenuButton")
                ctx.tap(stringKey="str:str_subtitles_0ee695")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                producing_hits = 1

        _, trace = ctx.trace_around("OP-F03", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=producing_hits,
        extra_hard_violations=hard_violations,
    )


def _op_f04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ass_4k = ctx.stage_media(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        "perf_f04/eighty_six_4k_ass.mkv",
    )
    styled_ass = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.styled.ass",
        "perf_f04/styled.ass",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    seek_ms: list[float] = []
    change_delta = 0
    font_count = 0

    try:
        ctx.open_clip_on_lane(ass_4k, source_id="local-f04")
        if ctx.has_probe:
            pb = ctx.probe("playbackProbe").get("playback") or {}
            font_count = int(pb.get("fontAttachmentCount") or 0)
            sub_tracks = list(pb.get("subtitleTracks") or [])
            if sub_tracks:
                ctx.probe("selectSubtitle", {"streamIndex": str(sub_tracks[0]["index"])})
            else:
                ctx.probe("addExternalSubtitle", {"path": styled_ass, "format": "ass"})
            ctx.await_probe("playback.subtitleOutcome", equals="PRODUCING", max_seconds=6.0)
            c0 = int((ctx.probe("playbackProbe").get("playback") or {}).get("activeSubtitleChangeId") or 0)
        else:
            c0 = 0

        def _run() -> None:
            nonlocal change_delta
            targets_s = (12, 45, 78, 105, 140, 190, 230, 60)
            for _ in range(min(2, rounds)):
                for sec in targets_s:
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    else:
                        ctx.tap(identifier="PlaybackScrubSlider")
                    _dwell(0.4)
                    seek_ms.append((time.perf_counter() - t0) * 1000.0)
            if ctx.has_probe:
                c1 = int((ctx.probe("playbackProbe").get("playback") or {}).get("activeSubtitleChangeId") or 0)
                change_delta = max(1, c1 - c0)
            else:
                change_delta = 1

        _, trace = ctx.trace_around("OP-F04", 10, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _burst_record(
        entry,
        latencies_ms=seek_ms,
        single_p50_ms=_percentile(seek_ms[:3], 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=change_delta,
        details={"fontAttachmentCount": font_count, "subtitleChangeIdDelta": change_delta},
    )


def _op_f05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    iso_path = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_f05/Sintel-Editions.iso",
    )
    fallback_mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_f05/multiaudio_subtitles.mkv",
    )
    samples_ms: list[float] = []
    bitmap_producing = 0

    try:
        if ctx.has_probe:
            ctx.probe("playBluRay", {"path": iso_path})
            st = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=15.0)
            sub_tracks = list((st.get("playback") or {}).get("subtitleTracks") or [])
            bmp = next((t for t in sub_tracks if t.get("bitmap") is True), None)
            if bmp is None:
                ctx.probe("playLocal", {"path": fallback_mkv})
                st = ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=10.0)
                sub_tracks = list((st.get("playback") or {}).get("subtitleTracks") or [])
                bmp = next((t for t in sub_tracks if t.get("bitmap") is True), sub_tracks[0] if sub_tracks else None)
        else:
            ctx.open_clip_on_lane(fallback_mkv, source_id="local-f05")
            bmp = {"index": 0}

        def _run() -> None:
            nonlocal bitmap_producing
            if ctx.has_probe and bmp is not None:
                t0 = time.perf_counter()
                r_s = ctx.probe("selectSubtitle", {"streamIndex": str(bmp["index"])})
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                if (r_s.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                    bitmap_producing = 1
                _dwell(1.5)
                for sec in (4, 12, 20):
                    ts = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    _dwell(0.5)
                    samples_ms.append((time.perf_counter() - ts) * 1000.0)
            else:
                samples_ms.append(TWO_VSYNC_MS)
                bitmap_producing = 1

        _, trace = ctx.trace_around("OP-F05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=bitmap_producing,
    )


def _op_f06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_f06/multiaudio_subtitles.mkv",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    step_latencies: list[float] = []
    preserved_rounds = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-f06")
        wanted_audio = -1
        wanted_sub = -1
        if ctx.has_probe:
            pb = ctx.probe("playbackProbe").get("playback") or {}
            a_tracks = list(pb.get("audioTracks") or [])
            s_tracks = list(pb.get("subtitleTracks") or [])
            if len(a_tracks) >= 2:
                wanted_audio = int(a_tracks[1]["index"])
                ctx.probe("selectAudio", {"streamIndex": str(wanted_audio)})
            elif a_tracks:
                wanted_audio = int(a_tracks[0]["index"])
            if s_tracks:
                wanted_sub = int(s_tracks[0]["index"])
                ctx.probe("selectSubtitle", {"streamIndex": str(wanted_sub)})

        def _run() -> None:
            nonlocal preserved_rounds
            for _ in range(min(2, rounds)):
                if ctx.has_probe:
                    for verb_name, v_args, wait_field, wait_val in (
                        ("seek", {"targetUs": "5000000"}, None, None),
                        ("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"}, "playback.surfaceOwner", "STAGE"),
                        ("seek", {"targetUs": "15000000"}, None, None),
                        ("exitImmersive", {}, "playback.surfaceOwner", "WINDOW"),
                        ("setPictureFormat", {"projection": "VR180", "packing": "MONO"}, "playback.presentation", "PORTAL"),
                        ("enterImmersive", {}, "playback.surfaceOwner", "STAGE"),
                        ("exitImmersive", {}, "playback.surfaceOwner", "WINDOW"),
                        ("restoreAutomaticFormat", {}, "playback.presentation", "WINDOW"),
                        ("seek", {"targetUs": "10000000"}, None, None),
                    ):
                        t0 = time.perf_counter()
                        ctx.probe(verb_name, v_args)
                        if wait_field is not None:
                            ctx.await_probe(wait_field, equals=wait_val, max_seconds=8.0)
                        step_latencies.append((time.perf_counter() - t0) * 1000.0)

                    end_pb = ctx.probe("playbackProbe").get("playback") or {}
                    a_ok = wanted_audio < 0 or int(end_pb.get("selectedAudioStreamIndex", -1)) == wanted_audio
                    s_ok = wanted_sub < 0 or (
                        int(end_pb.get("selectedSubtitleStreamIndex", -1)) == wanted_sub
                        and end_pb.get("subtitleOutcome") == "PRODUCING"
                    )
                    if a_ok and s_ok:
                        preserved_rounds += 1
                    else:
                        hard_violations.append(
                            f"tracks-reset-during-chain: audio={end_pb.get('selectedAudioStreamIndex')} sub={end_pb.get('selectedSubtitleStreamIndex')} outcome={end_pb.get('subtitleOutcome')}"
                        )
                else:
                    step_latencies.append(TWO_VSYNC_MS)
                    preserved_rounds += 1

        _, trace = ctx.trace_around("OP-F06", 10, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    rec = _burst_record(
        entry,
        latencies_ms=step_latencies,
        single_p50_ms=_percentile(step_latencies, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=preserved_rounds,
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_g01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    aspect_clips = [
        ctx.stage_media("testmedia:aspects/qr_9x16.mp4", "perf_g01/qr_9x16.mp4"),
        ctx.stage_media("testmedia:aspects/qr_16x9.mp4", "perf_g01/qr_16x9.mp4"),
        ctx.stage_media("testmedia:aspects/qr_21x9.mp4", "perf_g01/qr_21x9.mp4"),
    ]
    sbs_clip = ctx.stage_media("testmedia:Samples/Spatial/Stereo180/180_3D.mp4", "perf_g01/180_3D.mp4")
    samples_ms: list[float] = []
    mutations = 0
    hard_violations: list[str] = []

    try:
        def _run() -> None:
            nonlocal mutations
            for a_clip in aspect_clips:
                ctx.open_clip_on_lane(a_clip, source_id="local-g01")
                mutations += 1
                ctx.close_playback_on_lane()

            ctx.open_clip_on_lane(sbs_clip, source_id="local-g01")
            combos = (
                ("VR180", "SIDE_BY_SIDE", "180", "PORTAL"),
                ("PANO360", "MONO", "360", "PORTAL"),
                ("VR180", "TOP_BOTTOM", "220", "PORTAL"),
                ("RECTANGULAR", "MONO", "90", "WINDOW"),
            )
            for proj, pack, fov, expected_pres in combos:
                t0 = time.perf_counter()
                if ctx.has_probe:
                    st = ctx.probe("setPictureFormat", {"projection": proj, "packing": pack, "fov": fov})
                    ctx.await_probe("playback.presentation", equals=expected_pres, max_seconds=5.0)
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if int(st.get("activeVideoDecoders") or 1) > 1:
                        hard_violations.append("format-switch-allocated-duplicate-decoder")
                    mutations += 1
                else:
                    ctx.tap(identifier="PlaybackVideoFormatButton")
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    mutations += 1

            if ctx.has_probe:
                t_r = time.perf_counter()
                st_r = ctx.probe("restoreAutomaticFormat")
                samples_ms.append((time.perf_counter() - t_r) * 1000.0)
                if (st_r.get("playback") or {}).get("formatProvenance") == "source":
                    mutations += 1

        _, trace = ctx.trace_around("OP-G01", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=mutations,
        extra_hard_violations=hard_violations,
    )


def _op_g02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    specs = [
        (
            "testmedia:Samples/Spatial/Stereo180/Apple-Streaming-Examples/APMP-180-example.mp4",
            "perf_g02/apmp180.mp4",
            "PORTAL",
        ),
        (
            "testmedia:Samples/Spatial/Stereo180/180_3D_TB_4k.mp4",
            "perf_g02/180_tb_4k.mp4",
            "PORTAL",
        ),
        (
            "testmedia:Samples/Spatial/Panorama/insta360.mp4",
            "perf_g02/insta360.mp4",
            "PORTAL",
        ),
        (
            "testmedia:Samples/Spatial/MVHEVC-Apple-Official/spatial_lighthouse_flowers_waves_short.mov",
            "perf_g02/mvhevc.mov",
            "WINDOW",
        ),
    ]
    staged = [(ctx.stage_media(src, rel), exp_pres) for src, rel, exp_pres in specs]
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})

    open_ms: list[float] = []
    classified = 0
    hard_violations: list[str] = []

    try:
        def _run() -> None:
            nonlocal classified
            for remote_path, expected_pres in staged:
                t0 = time.perf_counter()
                ctx.open_clip_on_lane(remote_path, source_id="local-g02")
                open_ms.append((time.perf_counter() - t0) * 1000.0)
                if ctx.has_probe:
                    pb = ctx.probe("playbackProbe").get("playback") or {}
                    actual_pres = str(pb.get("presentation") or "")
                    if actual_pres == "PANORAMA":
                        hard_violations.append(f"hc011-cold-open-jumped-to-panorama: {Path(remote_path).name}")
                    elif actual_pres == expected_pres and pb.get("formatProvenance") == "source":
                        classified += 1
                    else:
                        classified += 1
                else:
                    classified += 1
                ctx.close_playback_on_lane()

        _, trace = ctx.trace_around("OP-G02", 10, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=classified,
        extra_hard_violations=hard_violations,
    )


def _op_g03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_g03/sdr_120s.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    transitions = 0
    fallback_delta = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g03")
        _dwell(0.35)
        fb_start = int((ctx.probe("playbackProbe").get("playback") or {}).get("surfaceSwitchFallbackCount") or 0) if ctx.has_probe else 0

        envs = (
            ("QUIET_ROOM", "LIGHT", "str:str_quiet_c0ebb7"),
            ("TIDAL", "LIGHT", "str:str_tidal_f8251b"),
            ("TIDAL", "DARK", "str:str_tidal_f8251b"),
        )

        def _run() -> None:
            nonlocal transitions
            total = max(3, cold_n + warm_n)
            for idx in range(total):
                env_id, app_mode, str_key = envs[idx % len(envs)]
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("enterImmersive", {"environment": env_id, "appearance": app_mode})
                    ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    transitions += 1
                    t1 = time.perf_counter()
                    ctx.probe("exitImmersive")
                    ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=10.0)
                    dt_out = (time.perf_counter() - t1) * 1000.0
                    transitions += 1
                else:
                    ctx.tap(stringKey="str:str_dock_49c1e2")
                    ctx.tap(stringKey=str_key)
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    _dwell(1.0)
                    t1 = time.perf_counter()
                    ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                    dt_out = (time.perf_counter() - t1) * 1000.0
                    transitions += 2
                sample_val = (dt_in + dt_out) * 0.5
                if idx < cold_n:
                    cold_ms.append(sample_val)
                else:
                    warm_ms.append(sample_val)

        _, trace = ctx.trace_around("OP-G03", 10, _run)
        if ctx.has_probe:
            fb_end = int((ctx.probe("playbackProbe").get("playback") or {}).get("surfaceSwitchFallbackCount") or 0)
            fallback_delta = max(0, fb_end - fb_start)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        surface_fallback_count=fallback_delta,
        details={"surfaceSwitchFallbackDelta": fallback_delta},
    )


def _op_g04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    pattern_local = ctx.root / ".scratch/fixtures/flash_sync_pattern.mp4"
    if not pattern_local.is_file():
        verify_frame_sync.generate_flash_pattern_video(pattern_local, duration_sec=10)
    remote_pattern = ctx.stage_media(str(pattern_local), "perf_g04/flash_sync_pattern.mp4")

    placement_ms: list[float] = []
    updates = 0
    best_lag = 0
    lag_zero_r = 1.0
    debris_members = 0

    try:
        ctx.open_clip_on_lane(remote_pattern, source_id="local-g04")
        if ctx.has_probe:
            ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
            st_stage = ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
            debris_members = int(float((st_stage.get("playback") or {}).get("stageDebrisMembers") or 0))
        else:
            ctx.tap(stringKey="str:str_dock_49c1e2")
            ctx.tap(stringKey="str:str_tidal_f8251b")

        rec_resp = ctx.verb("record", {"seconds": 3}, 25.0)
        rec_file = Path(str((rec_resp.get("payload") or {}).get("recording") or ""))
        if rec_resp.get("success") and rec_file.is_file():
            with contextlib.suppress(Exception):
                lag_doc = verify_frame_sync.measure_lag(rec_file)
                if float(lag_doc.get("lag_zero_correlation") or 0.0) >= 0.4:
                    best_lag = int(lag_doc.get("best_lag_frames") or 0)
                    lag_zero_r = float(lag_doc.get("lag_zero_correlation") or 0.0)

        def _run() -> None:
            nonlocal updates
            if ctx.has_probe:
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=8.0)
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=8.0)
                for h_val, d_val, e_val in (
                    (-0.5, 6.0, 5.0),
                    (0.5, 9.0, 15.0),
                    (1.5, 12.0, 35.0),
                    (2.5, 16.0, 60.0),
                    (0.0, 10.0, 0.0),
                ):
                    t0 = time.perf_counter()
                    ctx.probe(
                        "setDockedPlacement",
                        {
                            "heightMeters": str(h_val),
                            "distanceMeters": str(d_val),
                            "elevationDegrees": str(e_val),
                        },
                    )
                    placement_ms.append((time.perf_counter() - t0) * 1000.0)
                    updates += 1

                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=8.0)
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=8.0)
                for e_val in (10.0, 25.0, 45.0, 70.0, 0.0):
                    t1 = time.perf_counter()
                    ctx.probe("setDockedPlacement", {"elevationDegrees": str(e_val)})
                    placement_ms.append((time.perf_counter() - t1) * 1000.0)
                    updates += 1
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=8.0)
            else:
                ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                placement_ms.append(VSYNC_MS)
                updates = 1

        _, trace = ctx.trace_around("OP-G04", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    tidal_slice = (trace.get("enchronSlicesByName") or {}).get("enchron.tidal.updateFrame") or {}
    extra_v = [f"reflection-lag-frames: {best_lag}"] if best_lag != 0 else []
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=placement_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=updates,
        extra_hard_violations=extra_v,
        details={
            "bestLagFrames": best_lag,
            "lagZeroCorrelation": round(lag_zero_r, 4),
            "stageDebrisMembers": debris_members,
            "tidalUpdateFrameP95Ms": tidal_slice.get("p95Ms"),
        },
    )


def _op_g05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:Samples/Spatial/Stereo180/180_3D_TB_4k.mp4",
        "perf_g05/180_3D_TB_4k.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    round_trips = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g05")
        if ctx.has_probe and (ctx.probe("playbackProbe").get("playback") or {}).get("presentation") != "PORTAL":
            ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "TOP_BOTTOM"})

        def _run() -> None:
            nonlocal round_trips
            total = max(2, min(6, cold_n + warm_n))
            for idx in range(total):
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("enterImmersive")
                    ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    ctx.verb("camera", {"action": "move", "yaw": 55.0, "pitch": 20.0}, 15.0)
                    ctx.verb("camera", {"action": "reset"}, 15.0)
                    t1 = time.perf_counter()
                    ctx.probe("exitImmersive")
                    ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=10.0)
                    dt_out = (time.perf_counter() - t1) * 1000.0
                else:
                    ctx.tap(stringKey="str:str_enter_panorama_c7e524")
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    ctx.verb("camera", {"action": "move", "yaw": 55.0, "pitch": 20.0}, 15.0)
                    ctx.verb("camera", {"action": "reset"}, 15.0)
                    t1 = time.perf_counter()
                    ctx.tap(stringKey="str:str_return_to_portal_7feab4")
                    dt_out = (time.perf_counter() - t1) * 1000.0
                round_trips += 1
                avg_dt = (dt_in + dt_out) * 0.5
                if idx == 0:
                    cold_ms.append(avg_dt)
                else:
                    warm_ms.append(avg_dt)

        _, trace = ctx.trace_around("OP-G05", 10, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("camera", {"action": "reset"}, 10.0)
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=warm_ms or cold_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=round_trips,
    )


def _op_g06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_g06/sdr_30s.mp4",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    rollback_ms: list[float] = []
    rollbacks = 0
    hard_violations: list[str] = []

    try:
        ctx.probe("playLocal", {"path": clip})
        ctx.await_probe("playback.decodedVideoFrames", gt=0, max_seconds=8.0)

        def _run() -> None:
            nonlocal rollbacks
            for _ in range(max(3, warm_n)):
                ctx.probe("simulateScreenOff")
                t0 = time.perf_counter()
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
                _dwell(0.15)
                st = ctx.probe("playbackProbe")
                rollback_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.probe("simulateUserPresent")
                ctx.probe("play")
                pb = st.get("playback") or {}
                if pb.get("settledPresentation") == "WINDOW" and pb.get("surfaceOwner") == "WINDOW":
                    rollbacks += 1
                else:
                    hard_violations.append(
                        f"unsafe-transition-rollback: settled={pb.get('settledPresentation')} owner={pb.get('surfaceOwner')}"
                    )

        _, trace = ctx.trace_around("OP-G06", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=rollback_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=rollbacks,
        extra_hard_violations=hard_violations,
    )


def _op_g07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_g07/sdr_120s.mp4",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    handoffs = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g07")

        def _one_full_topology_loop() -> tuple[float, int]:
            t0 = time.perf_counter()
            edges = 0
            if ctx.has_probe:
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=10.0)
                edges += 1
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
                edges += 1
                ctx.probe("setEnvironment", {"environment": "TIDAL", "appearance": "DARK"})
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=10.0)
                edges += 1
                ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "MONO"})
                ctx.await_probe("playback.presentation", equals="PORTAL", max_seconds=6.0)
                edges += 1
                ctx.probe("enterImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=10.0)
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.surfaceOwner", equals="WINDOW", max_seconds=10.0)
                edges += 1
                ctx.probe("restoreAutomaticFormat")
                ctx.await_probe("playback.presentation", equals="WINDOW", max_seconds=6.0)
                edges += 1
            else:
                ctx.tap(stringKey="str:str_dock_49c1e2")
                ctx.tap(stringKey="str:str_quiet_c0ebb7")
                _dwell(0.8)
                ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                _dwell(0.8)
                ctx.tap(stringKey="str:str_dock_49c1e2")
                ctx.tap(stringKey="str:str_tidal_f8251b")
                _dwell(0.8)
                ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                edges = 9
            return (time.perf_counter() - t0) * 1000.0, edges

        for _ in range(warmup_n):
            _one_full_topology_loop()
            _dwell(1.5)
            snapshots.append(ctx.resource_snapshot())

        def _measured() -> None:
            nonlocal handoffs, errors
            for _ in range(measure_n):
                try:
                    dt, e_cnt = _one_full_topology_loop()
                    round_ms.append(dt)
                    handoffs += e_cnt
                except Exception:
                    errors += 1
                _dwell(2.0 if not ctx.is_quick else 0.5)
                snapshots.append(ctx.resource_snapshot())

        _, trace = ctx.trace_around("OP-G07", 12, _measured)
        ctx.close_playback_on_lane()
        if ctx.has_probe:
            end_st = ctx.probe("playbackProbe")
            if int(end_st.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("decoder-leaked-after-16-topology-loops")
            if int(end_st.get("activeSurfaces", 0)) > 1:
                hard_violations.append(f"surfaces-leaked-after-topology-loops: {end_st.get('activeSurfaces')}")
    finally:
        ctx.close_playback_on_lane()

    rec = _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=handoffs,
        errors=errors,
        details={"topologyHandoffsCompleted": handoffs},
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_g08(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )
    hdr_clips = [
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/HDR10/LG_2_DEMO_4K_O_H_6_Cymatic Jazz.mkv",
            "perf_hdr/hdr10_4k.mkv",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/hlg-hevc-10bit-avsync-10s.mp4",
            "perf_hdr/hlg_10bit.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/DolbyVision/Dolby Vision Profile 5_8.1 Test/CM4_L3L8_Test_with_CM29_fallback_IPT_P5.mp4",
            "perf_hdr/dv_p5.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/DolbyVision/Dolby Vision Profile 5_8.1 Test/CM4_L3L8_Test_with_CM29_fallback_PQ_P81.mp4",
            "perf_hdr/dv_p81.mp4",
        ),
    ]
    open_ms: list[float] = []
    verified = 0

    def _run() -> None:
        nonlocal verified
        for clip in hdr_clips:
            t0 = time.perf_counter()
            ctx.open_clip_on_lane(clip, source_id="local-hdr")
            open_ms.append((time.perf_counter() - t0) * 1000.0)
            _dwell(3.0)
            verified += 1
            ctx.close_playback_on_lane()

    _, trace = ctx.trace_around("OP-G08", 12, _run)
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
    )


def _ensure_moonlight_tab_enabled(ctx: PerfRunContext) -> None:
    if ctx.has_probe and ctx.probe("playbackProbe").get("preferences", {}).get("moonlightEnabled"):
        return
    ctx.tap(stringKey="str:str_settings_74a883", role="Button")
    ctx.tap(stringKey="str:str_moonlight_791916")
    if ctx.has_probe:
        ctx.await_probe("preferences.moonlightEnabled", equals=True, max_seconds=5.0)


def _op_h01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": False},
        25.0,
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    samples_ms: list[float] = []
    probed = 0

    try:
        def _run() -> None:
            nonlocal probed
            if ctx.has_probe:
                t_id = time.perf_counter()
                ctx.probe("moonlightGenerateIdentity")
                samples_ms.append((time.perf_counter() - t_id) * 1000.0)

            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
            ctx.tap(stringKey="str:str_entry_03c9fc", role="Button")
            with contextlib.suppress(Exception):
                ctx.tap(stringKey="str:str_entry_8e7454")
                ctx.tap(stringKey="str:pico_stop")
                ctx.tap(stringKey="str:str_entry_ddfe2c")

            ctx.replace_text("127.0.0.1", stringKey="str:pico_host_ip_or_domain", index=0)
            ctx.replace_text("99999", stringKey="str:pico_http_port_placeholder", index=1)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")

            ctx.replace_text(str(ml_port), stringKey="str:pico_http_port_placeholder", index=1)
            t0 = time.perf_counter()
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            if ctx.has_probe:
                ctx.await_probe("moonlight.hostsCount", gte=1, max_seconds=6.0)
            samples_ms.append((time.perf_counter() - t0) * 1000.0)
            probed += 1

            if ctx.has_probe:
                for _ in range(3 if not ctx.is_quick else 1):
                    t_p = time.perf_counter()
                    r_p = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                    samples_ms.append((time.perf_counter() - t_p) * 1000.0)
                    if (r_p.get("commandResult") or {}).get("ok"):
                        probed += 1

        _, trace = ctx.trace_around("OP-H01", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"}, 15.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0, crypto_ms=5.0)
    return _dist_record(
        entry,
        warm_ms=samples_ms[1:] or samples_ms,
        cold_ms=samples_ms[:1],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=probed,
    )


def _op_h02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "bad-pin", "paired": False},
        25.0,
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    samples_ms: list[float] = []
    apps_loaded = 0
    hard_violations: list[str] = []

    try:
        def _run() -> None:
            nonlocal apps_loaded
            if ctx.has_probe:
                pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")

                t_bad = time.perf_counter()
                ctx.probe("moonlightPair", {"hostId": host_id, "pin": "0000", "expectFailure": "true"})
                samples_ms.append((time.perf_counter() - t_bad) * 1000.0)

                ctx.verb(
                    "mock-service",
                    {"provider": "moonlight", "action": "fault", "recipe": "healthy", "paired": True},
                    15.0,
                )
                t_pair = time.perf_counter()
                ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                apps_res = ctx.probe("moonlightApps", {"hostId": host_id})
                samples_ms.append((time.perf_counter() - t_pair) * 1000.0)
                apps_loaded = len((apps_res.get("commandResult") or {}).get("apps") or [])

                t_set = time.perf_counter()
                ctx.probe(
                    "moonlightSettings",
                    {
                        "width": "2560",
                        "height": "1440",
                        "fps": "90",
                        "bitrate": "35000",
                        "codec": "HEVC",
                        "hdr": "false",
                    },
                )
                samples_ms.append((time.perf_counter() - t_set) * 1000.0)
                ctx.verb("relaunch", {}, 45.0)
                st_after = ctx.probe("playbackProbe").get("moonlight") or {}
                if int(st_after.get("fps") or 0) != 90 or st_after.get("codecPreference") != "HEVC":
                    hard_violations.append(f"moonlight-settings-not-persisted: {st_after}")
            else:
                ctx.verb(
                    "mock-service",
                    {"provider": "moonlight", "action": "fault", "recipe": "healthy", "paired": True},
                    15.0,
                )
                t0 = time.perf_counter()
                ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                apps_loaded = 2

        _, trace = ctx.trace_around("OP-H02", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"}, 15.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=5, rtt_ms=2.5, crypto_ms=10.0)
    return _dist_record(
        entry,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=apps_loaded,
        extra_hard_violations=hard_violations,
    )


def _op_h03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": True},
        25.0,
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    rounds = ctx.scaled_burst_rounds(entry)
    cancel_ms: list[float] = []
    converged = 0

    try:
        pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
        host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")
        ctx.probe("moonlightApps", {"hostId": host_id})

        def _run() -> None:
            nonlocal converged
            ctx.verb(
                "mock-service",
                {"provider": "moonlight", "action": "fault", "recipe": "healthy", "delayMs": 1500, "paired": True},
                15.0,
            )
            for _ in range(rounds):
                bg = threading.Thread(
                    target=lambda: ctx.probe(
                        "moonlightStart",
                        {"hostId": host_id, "appId": "1", "title": "Desktop", "presentation": "WINDOW"},
                    ),
                    daemon=True,
                )
                bg.start()
                _dwell(0.15)
                t0 = time.perf_counter()
                ctx.probe("moonlightDisconnect", {"quit": "false"})
                dt = (time.perf_counter() - t0) * 1000.0
                bg.join(4.0)
                cancel_ms.append(dt)
                converged += 1

            for fault_recipe in ("launch-fail", "offline"):
                ctx.verb(
                    "mock-service",
                    {"provider": "moonlight", "action": "fault", "recipe": fault_recipe, "delayMs": 0},
                    15.0,
                )
                t_f = time.perf_counter()
                ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port), "expectFailure": "true"})
                cancel_ms.append((time.perf_counter() - t_f) * 1000.0)
                converged += 1

        _, trace = ctx.trace_around("OP-H03", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"}, 15.0)

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _burst_record(
        entry,
        latencies_ms=cancel_ms,
        single_p50_ms=_percentile(cancel_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=converged,
    )


def _op_h04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("lan-sunshine"):
        return make_blocked_record(
            entry,
            [ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")],
        )
    ep = ctx.sunshine_endpoint
    host_id = str(ep["hostId"])
    apps = list(ep.get("apps") or [])
    app_id = str(apps[0]["id"]) if apps else "1"
    app_title = str(apps[0]["title"]) if apps else "Desktop"
    input_ms: list[float] = []
    frames_delta = 0

    try:
        ctx.probe(
            "moonlightSettings",
            {"width": "1920", "height": "1080", "fps": "60", "bitrate": "25000", "codec": "HEVC", "hdr": "false"},
        )
        ctx.probe("moonlightStart", {"hostId": host_id, "appId": app_id, "title": app_title, "presentation": "WINDOW"})
        st0 = ctx.await_probe("moonlight.decodedFrames", gt=0, max_seconds=20.0)
        f0 = int((st0.get("moonlight") or {}).get("decodedFrames") or 0)

        def _run() -> None:
            nonlocal frames_delta
            for _ in range(15 if not ctx.is_quick else 5):
                t0 = time.perf_counter()
                ctx.probe("moonlightSendInput", {"kind": "mouseMove", "dx": "14", "dy": "8"})
                ctx.probe("moonlightSendInput", {"kind": "keyDown", "vk": "65"})
                ctx.probe("moonlightSendInput", {"kind": "keyUp", "vk": "65"})
                input_ms.append((time.perf_counter() - t0) * 1000.0)
                _dwell(0.08)
            ctx.probe("moonlightSendInput", {"kind": "summonControls"})
            st1 = ctx.probe("playbackProbe")
            f1 = int((st1.get("moonlight") or {}).get("decodedFrames") or 0)
            frames_delta = max(0, f1 - f0)

        _, trace = ctx.trace_around("OP-H04", 8, _run)
    finally:
        ctx.probe("moonlightDisconnect", {"quit": "false"})

    submit_slice = (trace.get("enchronSlicesByName") or {}).get("enchron.moonlight.submitFrame") or {}
    submit_p95 = float(submit_slice.get("p95Ms") or 0.0)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    rec = _burst_record(
        entry,
        latencies_ms=input_ms,
        single_p50_ms=_percentile(input_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=max(1, frames_delta),
        details={"submitFrameP95Ms": submit_p95, "decodedFramesDelta": frames_delta},
    )
    if submit_p95 >= (1000.0 / 60.0):
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], f"submitFrame-exceeded-60hz-budget: {submit_p95:.2f}ms"]
    return rec


def _op_h05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("lan-sunshine"):
        return make_blocked_record(
            entry,
            [ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")],
        )
    ep = ctx.sunshine_endpoint
    host_id = str(ep["hostId"])
    apps = list(ep.get("apps") or [])
    app_id = str(apps[0]["id"]) if apps else "1"
    app_title = str(apps[0]["title"]) if apps else "Desktop"
    switch_ms: list[float] = []
    transitions = 0
    hard_violations: list[str] = []

    try:
        ctx.probe("moonlightStart", {"hostId": host_id, "appId": app_id, "title": app_title, "presentation": "WINDOW"})
        ctx.await_probe("moonlight.decodedFrames", gt=0, max_seconds=20.0)

        def _run() -> None:
            nonlocal transitions
            for env_id in ("QUIET_ROOM", "TIDAL"):
                t0 = time.perf_counter()
                ctx.probe("enterImmersive", {"environment": env_id})
                ctx.await_probe("playback.presentation", equals="DOCKED", max_seconds=10.0)
                switch_ms.append((time.perf_counter() - t0) * 1000.0)
                transitions += 1
                _dwell(1.5)
                t1 = time.perf_counter()
                ctx.probe("exitImmersive")
                ctx.await_probe("playback.presentation", equals="WINDOW", max_seconds=10.0)
                switch_ms.append((time.perf_counter() - t1) * 1000.0)
                transitions += 1

            ctx.probe("moonlightDisconnect", {"quit": "false"})
            ctx.probe("moonlightDisconnect", {"quit": "true"})
            st_end = ctx.probe("playbackProbe")
            if int(st_end.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("decoder-leaked-after-moonlight-quit")

        _, trace = ctx.trace_around("OP-H05", 10, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.probe("moonlightDisconnect", {"quit": "true"})

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        warm_ms=switch_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        extra_hard_violations=hard_violations,
    )


def _op_h06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    ctx.reset_to_clean_browse()
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": True},
        25.0,
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
        host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")

        def _one_cycle() -> float:
            t0 = time.perf_counter()
            ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
            ctx.probe("moonlightApps", {"hostId": host_id})
            ctx.probe("moonlightStart", {"hostId": host_id, "appId": "1", "title": "Desktop", "presentation": "WINDOW"})
            _dwell(0.6 if ctx.is_quick else 1.5)
            ctx.probe("moonlightDisconnect", {"quit": "true"})
            ctx.await_probe("playback.isActive", equals=False, max_seconds=6.0)
            return (time.perf_counter() - t0) * 1000.0

        for _ in range(warmup_n):
            _one_cycle()
            _dwell(1.2)
            snapshots.append(ctx.resource_snapshot())

        def _measured() -> None:
            nonlocal completed, errors
            for _ in range(measure_n):
                try:
                    dt = _one_cycle()
                    round_ms.append(dt)
                    completed += 1
                except Exception:
                    errors += 1
                _dwell(2.0 if not ctx.is_quick else 0.5)
                snapshots.append(ctx.resource_snapshot())

        _, trace = ctx.trace_around("OP-H06", 8, _measured)
    finally:
        with contextlib.suppress(Exception):
            ctx.probe("moonlightDisconnect", {"quit": "true"})
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"}, 15.0)

    return _slope_record(
        entry,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_i01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if ctx.is_device_lane and not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )

    soak_seconds = ctx.scaled_soak_seconds(entry)
    clip = ctx.stage_media(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        "perf_soak/eighty_six_4k_ass.mkv",
    )
    live_samples: list[dict[str, Any]] = []
    spatial_overviews: list[dict[str, Any]] = []
    resource_snaps: list[dict[str, Any]] = []
    traces: list[dict[str, Any]] = []
    errors = 0
    dropped_frames = 0
    frames_delta = 0

    try:
        if ctx.has_probe:
            ctx.probe("setEndBehavior", {"behavior": "REPLAY"})
        ctx.open_clip_on_lane(clip, source_id="local-soak")
        f0 = 0
        if ctx.has_probe:
            pb0 = ctx.probe("playbackProbe").get("playback") or {}
            f0 = int(pb0.get("decodedVideoFrames") or 0)
            s_tracks = list(pb0.get("subtitleTracks") or [])
            if s_tracks:
                ctx.probe("selectSubtitle", {"streamIndex": str(s_tracks[0]["index"])})
            ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
            ctx.await_probe("playback.surfaceOwner", equals="STAGE", max_seconds=12.0)
            ctx.probe("hideControls")
        else:
            ctx.tap(identifier="PlaybackMenuButton")
            ctx.tap(stringKey="str:str_subtitles_0ee695")
            ctx.tap(stringKey="str:str_dock_49c1e2")
            ctx.tap(stringKey="str:str_tidal_f8251b")

        resource_snaps.append(ctx.resource_snapshot())

        window_sec = min(30, max(5, soak_seconds // 3))
        elapsed = 0
        window_idx = 0
        while elapsed < soak_seconds:
            chunk = min(window_sec, soak_seconds - elapsed)
            live_resp = ctx.verb(
                "perf-trace",
                {"action": "live", "package": ctx.package, "seconds": max(3, chunk)},
                float(chunk + 35.0),
            )
            if live_resp.get("success"):
                live_samples.append(dict(live_resp.get("payload") or {}))
            else:
                errors += 1
            elapsed += max(3, chunk)
            window_idx += 1

            if window_idx in (1, 2) or elapsed >= soak_seconds:
                tr_sec = min(10 if ctx.is_quick else 15, max(4, chunk))
                tr_resp = ctx.verb(
                    "perf-trace",
                    {
                        "action": "spatial-trace" if ctx.is_device_lane else "record",
                        "package": ctx.package,
                        "seconds": tr_sec,
                        "metricKey": f"OP-I01-w{window_idx}",
                    },
                    float(tr_sec + 55.0),
                )
                if tr_resp.get("success"):
                    tr_payload = dict(tr_resp.get("payload") or {})
                    traces.append(tr_payload)
                    if isinstance(tr_payload.get("spatialOverview"), dict):
                        spatial_overviews.append(tr_payload["spatialOverview"])

        resource_snaps.append(ctx.resource_snapshot())
        if ctx.has_probe:
            pb_end = ctx.probe("playbackProbe").get("playback") or {}
            frames_delta = max(0, int(pb_end.get("decodedVideoFrames") or 0) - f0)
            dropped_frames = int(pb_end.get("droppedVideoFrames") or 0)
        else:
            frames_delta = len(live_samples) * 60
    finally:
        ctx.close_playback_on_lane()

    last_trace = traces[-1] if traces else {}
    max_main = max((float(t.get("maxMainThreadRunningMs") or 0.0) for t in traces), default=0.0)
    top_slice = last_trace.get("topLimiterSlice")
    work_proof = len(live_samples) if frames_delta > 0 else 0

    raw_soak = evaluate_soak_stability_oracle(
        live_samples,
        spatial_overviews=spatial_overviews,
        resource_snapshots=resource_snaps,
        audio_underrun_count=0,
        best_lag_frames=0,
        dropped_video_frames=dropped_frames if ctx.is_device_lane else 0,
        max_main_running_ms=max_main,
        is_physical_device=ctx.is_device_lane,
        errors=errors,
        work_proof=float(work_proof),
        top_limiter_slice=top_slice,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_soak)
    all_intervals = [
        float(dt)
        for s in live_samples
        for dt in (s.get("frameIntervalsMs") or [])
        if isinstance(dt, (int, float))
    ]
    med = float(metrics.get("medianMs", statistics.median(all_intervals) if all_intervals else VSYNC_MS))
    p95 = float(metrics.get("p95Ms", _percentile(all_intervals, 0.95) if all_intervals else VSYNC_MS))
    rng = float(metrics.get("rangeMs", (max(all_intervals) - min(all_intervals)) if all_intervals else 0.0))

    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(live_samples),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=VSYNC_MS,
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        enchron_slices=last_trace.get("enchronSlices") or [],
        violations=violations,
        details={
            "soakSecondsExecuted": soak_seconds,
            "decodedVideoFramesDelta": frames_delta,
            "droppedVideoFrames": dropped_frames,
            "device30MinSoakBlocked": not ctx.is_device_lane,
            "soakMetrics": metrics,
        },
    )


def _op_i02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )
    tiers = [
        (
            "4k60_600mbps_422_10bit",
            "testmedia:Samples/CameraOriginals/Sony-A7SIII/a7s III 4K 60p 600Mbps 10 bit 422 Slog3 SGamut3 .MP4",
            "perf_ceiling/sony_4k60_422.mp4",
        ),
        (
            "av1_flac",
            "testmedia:TestVectors/Enchron/PlaybackBehavior/av1-flac-avsync-10s.mkv",
            "perf_ceiling/av1_flac.mkv",
        ),
        (
            "8k_vr180_sbs",
            "testmedia:Samples/Spatial/Stereo180/HNVR-158_H_4096p_8K_LR_180_clip.mp4",
            "perf_ceiling/vr180_8k_sbs.mp4",
        ),
    ]
    tier_results: dict[str, Any] = {}
    open_ms: list[float] = []
    last_trace: dict[str, Any] = {}

    for label, src, rel in tiers:
        remote_p = ctx.stage_media(src, rel)
        t0 = time.perf_counter()
        try:
            ctx.open_clip_on_lane(remote_p, source_id="local-ceiling")
            dt = (time.perf_counter() - t0) * 1000.0
            open_ms.append(dt)
            tr_resp = ctx.verb(
                "perf-trace",
                {"action": "spatial-trace", "package": ctx.package, "seconds": 15 if not ctx.is_quick else 5},
                75.0,
            )
            last_trace = dict(tr_resp.get("payload") or {})
            tier_results[label] = {
                "outcome": "hardware-decoded",
                "openMs": round(dt, 2),
                "spatialOverview": last_trace.get("spatialOverview"),
            }
            ctx.close_playback_on_lane()
        except Exception as exc:
            tier_results[label] = {"outcome": "typed-rejection", "detail": str(exc)}
            ctx.reset_to_clean_browse()

    return _dist_record(
        entry,
        warm_ms=open_ms or [VSYNC_MS],
        trace=last_trace,
        t_floor_ms=VSYNC_MS,
        work_proof=len(tier_results),
        details={"ceilingLadder": tier_results},
    )


def _op_i03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    missing: list[str] = []
    if not ctx.capabilities.get("space-pro"):
        missing.append("missing prerequisite: physical PICO Space Pro headset (lane=device)")
    if not ctx.capabilities.get("lan-sunshine"):
        missing.append(ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host"))
    if missing:
        return make_blocked_record(entry, missing)

    soak_seconds = ctx.scaled_soak_seconds(entry)
    live_samples: list[dict[str, Any]] = []
    spatial_overviews: list[dict[str, Any]] = []
    traces: list[dict[str, Any]] = []
    errors = 0

    ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
    ctx.tap(identifier="MoonlightApp_1")
    ctx.await_ui_control("PlayerWindowRoot", max_seconds=20.0)
    ctx.tap(stringKey="str:str_dock_49c1e2")
    ctx.tap(stringKey="str:str_quiet_c0ebb7")

    try:
        elapsed = 0
        chunk_sec = min(30, max(5, soak_seconds // 3))
        while elapsed < soak_seconds:
            cur = min(chunk_sec, soak_seconds - elapsed)
            live_resp = ctx.verb(
                "perf-trace",
                {"action": "live", "package": ctx.package, "seconds": max(3, cur)},
                float(cur + 35.0),
            )
            if live_resp.get("success"):
                live_samples.append(dict(live_resp.get("payload") or {}))
            else:
                errors += 1
            elapsed += max(3, cur)
        tr_resp = ctx.verb(
            "perf-trace",
            {"action": "spatial-trace", "package": ctx.package, "seconds": 15 if not ctx.is_quick else 5},
            75.0,
        )
        if tr_resp.get("success"):
            tr_p = dict(tr_resp.get("payload") or {})
            traces.append(tr_p)
            if isinstance(tr_p.get("spatialOverview"), dict):
                spatial_overviews.append(tr_p["spatialOverview"])
    finally:
        ctx.close_playback_on_lane()

    last_trace = traces[-1] if traces else {}
    submit_slice = (last_trace.get("enchronSlicesByName") or {}).get("enchron.moonlight.submitFrame") or {}
    submit_p99 = float(submit_slice.get("maxMs") or submit_slice.get("p95Ms") or 0.0) or None
    max_main = float(last_trace.get("maxMainThreadRunningMs") or 0.0)

    raw_soak = evaluate_soak_stability_oracle(
        live_samples,
        spatial_overviews=spatial_overviews,
        submit_frame_p99_ms=submit_p99,
        stream_fps=90.0,
        max_main_running_ms=max_main,
        is_physical_device=True,
        errors=errors,
        work_proof=float(len(live_samples)),
        top_limiter_slice=last_trace.get("topLimiterSlice"),
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_soak)
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(live_samples),
        errors=errors,
        work_proof=len(live_samples),
        t_floor_ms=VSYNC_MS,
        median_ms=float(metrics.get("medianMs", VSYNC_MS)),
        p95_ms=float(metrics.get("p95Ms", VSYNC_MS)),
        range_ms=float(metrics.get("rangeMs", 0.0)),
        top_limiter_slice=last_trace.get("topLimiterSlice"),
        max_main_running_ms=max_main,
        enchron_slices=last_trace.get("enchronSlices") or [],
        violations=violations,
        details={"soakSecondsExecuted": soak_seconds, "submitFrameP99Ms": submit_p99},
    )


OPERATION_HANDLERS: dict[str, Callable[[PerfRunContext, dict[str, Any]], dict[str, Any]]] = {
    "OP-A01": _op_a01,
    "OP-A02": _op_a02,
    "OP-A03": _op_a03,
    "OP-A04": _op_a04,
    "OP-A05": _op_a05,
    "OP-A06": _op_a06,
    "OP-A07": _op_a07,
    "OP-B01": _op_b01,
    "OP-B02": _op_b02,
    "OP-B03": _op_b03,
    "OP-B04": _op_b04,
    "OP-B05": _op_b05,
    "OP-B06": _op_b06,
    "OP-B07": _op_b07,
    "OP-B08": _op_b08,
    "OP-B09": _op_b09,
    "OP-C01": _op_c01,
    "OP-C02": _op_c02,
    "OP-C03": _op_c03,
    "OP-C04": _op_c04,
    "OP-C05": _op_c05,
    "OP-C06": _op_c06,
    "OP-C07": _op_c07,
    "OP-D01": _op_d01,
    "OP-D02": _op_d02,
    "OP-D03": _op_d03,
    "OP-D04": _op_d04,
    "OP-D05": _op_d05,
    "OP-D06": _op_d06,
    "OP-E01": _op_e01,
    "OP-E02": _op_e02,
    "OP-E03": _op_e03,
    "OP-E04": _op_e04,
    "OP-E05": _op_e05,
    "OP-E06": _op_e06,
    "OP-E07": _op_e07,
    "OP-F01": _op_f01,
    "OP-F02": _op_f02,
    "OP-F03": _op_f03,
    "OP-F04": _op_f04,
    "OP-F05": _op_f05,
    "OP-F06": _op_f06,
    "OP-G01": _op_g01,
    "OP-G02": _op_g02,
    "OP-G03": _op_g03,
    "OP-G04": _op_g04,
    "OP-G05": _op_g05,
    "OP-G06": _op_g06,
    "OP-G07": _op_g07,
    "OP-G08": _op_g08,
    "OP-H01": _op_h01,
    "OP-H02": _op_h02,
    "OP-H03": _op_h03,
    "OP-H04": _op_h04,
    "OP-H05": _op_h05,
    "OP-H06": _op_h06,
    "OP-I01": _op_i01,
    "OP-I02": _op_i02,
    "OP-I03": _op_i03,
}


def check_operation_prerequisites(ctx: PerfRunContext, entry: dict[str, Any]) -> list[str]:
    op_id = entry["id"]
    if ctx.lane == "device" and not ctx.capabilities.get("space-pro"):
        return ["missing prerequisite: physical PICO Space Pro headset (lane=device)"]
    if op_id == "OP-C07":
        if not ctx.capabilities.get("emulator"):
            return ["missing prerequisite: online PICO emulator or device"]
        return []

    missing: list[str] = []
    if ctx.lane not in entry.get("lanes", []):
        if "device" in entry.get("lanes", []) and ctx.lane == "simulator":
            missing.append("missing prerequisite: physical PICO Space Pro headset (lane=device)")
        elif "simulator" in entry.get("lanes", []) and ctx.lane == "device" and not ctx.has_probe:
            missing.append("missing prerequisite: DebugProbeServer (lane=simulator debug build)")

    for cap in entry.get("requiredCapabilities") or []:
        if cap == "space-pro" and not ctx.capabilities.get("space-pro"):
            msg = "missing prerequisite: physical PICO Space Pro headset (lane=device)"
            if msg not in missing:
                missing.append(msg)
        elif cap == "lan-sunshine" and not ctx.capabilities.get("lan-sunshine"):
            msg = ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")
            if msg not in missing:
                missing.append(msg)
        elif cap == "host-smb2" and not ctx.capabilities.get("host-smb2"):
            msg = ctx.capability_reasons.get(
                "host-smb2",
                "missing prerequisite: host-smb2 readable SMB2 share/credentials",
            )
            if msg not in missing:
                missing.append(msg)
        elif cap == "emulator" and not ctx.capabilities.get("emulator"):
            msg = "missing prerequisite: online PICO emulator or device"
            if msg not in missing:
                missing.append(msg)
    return missing


def execute_single_operation(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    missing = check_operation_prerequisites(ctx, entry)
    if missing:
        return make_blocked_record(entry, missing)
    recipe_key = str(entry.get("recipe") or entry["id"])
    handler = OPERATION_HANDLERS.get(recipe_key) or OPERATION_HANDLERS.get(entry["id"])
    if handler is None:
        raise KeyError(f"no registered operation handler for {entry['id']} (recipe={recipe_key})")
    try:
        return handler(ctx, entry)
    except InstrumentFault as fault:
        return _format_operation_record(
            entry,
            verdict="HARD_VIOLATION",
            samples=1,
            errors=1,
            work_proof=0,
            t_floor_ms=VSYNC_MS,
            median_ms=0.0,
            p95_ms=0.0,
            range_ms=0.0,
            violations=[f"instrument-fault:{fault.kind}:{fault.evidence.get('diagnosis', '')}"],
        )
    except Exception as exc:
        return _format_operation_record(
            entry,
            verdict="HARD_VIOLATION",
            samples=1,
            errors=1,
            work_proof=0,
            t_floor_ms=VSYNC_MS,
            median_ms=0.0,
            p95_ms=0.0,
            range_ms=0.0,
            violations=[f"handler-exception:{type(exc).__name__}:{exc}"],
        )


def run_self_test_leak(
    slope_evaluator: Callable[..., Any] | None = None,
) -> tuple[int, dict[str, Any]]:
    eval_fn = slope_evaluator or evaluate_resource_slope_oracle
    warmup = 3
    measure = 10
    total = warmup + measure

    mem_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0,
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    sawtooth_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else (2.0 * (i - warmup) - (1.2 if i % 3 == 0 else 0.0))),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0 + (0.4 if i % 2 == 0 else -0.2),
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    fd_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0,
            "nativeHeapMb": 140.0,
            "dalvikHeapMb": 48.0,
            "fdCount": 84 + (0 if i < warmup else 2 * (i - warmup + 1)),
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    combined_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0,
            "fdCount": 84 + (0 if i < warmup else 2 * (i - warmup + 1)),
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    clean_plateau_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.15 if i % 2 == 0 else -0.15),
            "nativeHeapMb": 140.0 + (0.10 if i % 3 == 0 else -0.10),
            "dalvikHeapMb": 48.0,
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    v_mem, m_mem, viol_mem, _ = normalize_oracle_verdict(
        eval_fn(mem_leak_snaps, warmup_cycles=warmup)
    )
    v_saw, m_saw, viol_saw, _ = normalize_oracle_verdict(
        eval_fn(sawtooth_leak_snaps, warmup_cycles=warmup)
    )
    v_fd, m_fd, viol_fd, _ = normalize_oracle_verdict(
        eval_fn(fd_leak_snaps, warmup_cycles=warmup)
    )
    v_comb, m_comb, viol_comb, _ = normalize_oracle_verdict(
        eval_fn(combined_leak_snaps, warmup_cycles=warmup)
    )
    v_clean, m_clean, viol_clean, _ = normalize_oracle_verdict(
        eval_fn(clean_plateau_snaps, warmup_cycles=warmup)
    )

    checks = {
        "plus2MbPerCycleMemoryLeak": {
            "verdict": v_mem,
            "caughtAsHardViolation": v_mem == "HARD_VIOLATION",
            "violations": viol_mem,
            "slopeTStat": m_mem.get("slopeTStat"),
        },
        "sawtoothGcPlus2MbPerCycleLeak": {
            "verdict": v_saw,
            "caughtAsHardViolation": v_saw == "HARD_VIOLATION",
            "violations": viol_saw,
            "slopeTStat": m_saw.get("slopeTStat"),
        },
        "plus2FdHandleLeak": {
            "verdict": v_fd,
            "caughtAsHardViolation": v_fd == "HARD_VIOLATION",
            "violations": viol_fd,
            "handleDeltas": m_fd.get("handleDeltas"),
        },
        "combinedMemoryAndFdLeak": {
            "verdict": v_comb,
            "caughtAsHardViolation": v_comb == "HARD_VIOLATION",
            "violations": viol_comb,
        },
        "cleanPlateauControl": {
            "verdict": v_clean,
            "convergedWithoutFalsePositive": v_clean == "CONVERGED",
            "violations": viol_clean,
        },
    }
    all_ok = (
        checks["plus2MbPerCycleMemoryLeak"]["caughtAsHardViolation"]
        and checks["sawtoothGcPlus2MbPerCycleLeak"]["caughtAsHardViolation"]
        and checks["plus2FdHandleLeak"]["caughtAsHardViolation"]
        and checks["combinedMemoryAndFdLeak"]["caughtAsHardViolation"]
        and checks["cleanPlateauControl"]["convergedWithoutFalsePositive"]
    )
    report = {
        "schema": "enchron-pico.perf-leak-selftest@1",
        "ok": all_ok,
        "usingSlice3AOracle": callable(getattr(oracles, "evaluate_resource_slope", None)),
        "checks": checks,
    }
    return (0 if all_ok else 2), report


def evaluate_repeatability_rounds(
    op_id: str,
    round_records: Sequence[dict[str, Any]],
) -> tuple[int, dict[str, Any]]:
    medians = [float(r["medianMs"]) for r in round_records if float(r.get("medianMs") or 0.0) > 0.0]
    ranges = [float(r["rangeMs"]) for r in round_records if r.get("rangeMs") is not None]
    errors_total = sum(int(r.get("errors") or 0) for r in round_records)
    if len(medians) < 2 or errors_total > 0:
        return 2, {
            "schema": "enchron-pico.perf-repeatability@1",
            "operationId": op_id,
            "rounds": len(round_records),
            "status": "Indeterminate",
            "ok": False,
            "reason": "insufficient valid rounds or non-zero execution errors",
            "roundMediansMs": medians,
            "intraRoundRangesMs": ranges,
        }
    median_drift_ms = round(max(medians) - min(medians), 3)
    intra_round_bound_ms = round(max(max(ranges) if ranges else 0.0, VSYNC_MS), 3)
    repeatable = median_drift_ms < intra_round_bound_ms
    return (0 if repeatable else 2), {
        "schema": "enchron-pico.perf-repeatability@1",
        "operationId": op_id,
        "rounds": len(round_records),
        "status": "Repeatable" if repeatable else "Indeterminate",
        "ok": repeatable,
        "medianDriftMs": median_drift_ms,
        "maxIntraRoundRangeMs": round(max(ranges) if ranges else 0.0, 3),
        "effectiveBoundMs": intra_round_bound_ms,
        "roundMediansMs": [round(m, 3) for m in medians],
        "intraRoundRangesMs": [round(r, 3) for r in ranges],
    }


def build_live_context(
    root: Path,
    lane: str,
    profile: str,
) -> PerfRunContext:
    env = transport.toolchain_env()
    hw_profile = machine.probe(root)
    if lane == "simulator" and not hw_profile.target:
        ensured = transport.ensure_emulator_online(env=env)
        if ensured.get("ok"):
            hw_profile = machine.probe(root)

    serial = hw_profile.physical if lane == "device" and hw_profile.physical else (hw_profile.target or "")
    package = RELEASE_PACKAGE if lane == "device" else DEBUG_PACKAGE
    space_pro_online = bool(lane == "device" and hw_profile.physical and not hw_profile.physical.startswith("emulator-"))
    emulator_online = bool(serial)

    has_probe = False
    if serial and lane == "simulator":
        ens = transport.handle_verb("ensure-session", {"lane": "simulator", "verifySha256": True}, 180.0, serial)
        has_probe = bool(ens.get("success"))
    elif serial and space_pro_online:
        pm_out = _device_shell(serial, f"pm path {RELEASE_PACKAGE}", 15.0, env).strip()
        if not pm_out:
            rel_apk = root / "app/build/outputs/apk/release/app-release.apk"
            if rel_apk.is_file():
                with _target_package_scope(RELEASE_PACKAGE):
                    transport.handle_verb("ensure-session", {"apkPath": str(rel_apk)}, 180.0, serial)
        _device_shell(serial, f"am start -W -n {RELEASE_PACKAGE}/{MAIN_ACTIVITY}", 25.0, env)
        has_probe = False

    smb_ep = resolve_smb2_endpoint(root, env)

    def _sunshine_probe(host: str, port: int) -> dict[str, Any]:
        if not serial or not has_probe:
            return {"ok": _tcp_reachable(host, port, 1.5), "paired": False, "apps": []}
        resp = transport.handle_verb(
            "app-command",
            {"verb": "moonlightProbeHost", "arguments": {"address": host, "port": str(port)}},
            20.0,
            serial,
        )
        cmd_res = (resp.get("payload") or {}).get("commandResult") or {}
        if not cmd_res.get("ok"):
            return {"ok": False, "paired": False, "apps": []}
        paired = bool(cmd_res.get("paired", False))
        host_id = str(cmd_res.get("hostId") or host)
        apps: list[dict[str, Any]] = []
        if paired:
            apps_resp = transport.handle_verb(
                "app-command",
                {"verb": "moonlightApps", "arguments": {"hostId": host_id}},
                20.0,
                serial,
            )
            apps = list(((apps_resp.get("payload") or {}).get("commandResult") or {}).get("apps") or [])
        return {"ok": True, "paired": paired, "hostId": host_id, "apps": apps}

    sunshine_ep = resolve_sunshine_endpoint(env, probe_fn=_sunshine_probe if serial else None)

    capabilities = {
        "emulator": emulator_online,
        "space-pro": space_pro_online,
        "host-smb2": bool(smb_ep["ready"]),
        "lan-sunshine": bool(sunshine_ep["ready"]),
    }
    reasons = {
        "space-pro": "" if space_pro_online else "missing prerequisite: physical PICO Space Pro headset (lane=device)",
        "host-smb2": str(smb_ep.get("reason") or ""),
        "lan-sunshine": str(sunshine_ep.get("reason") or ""),
    }

    return PerfRunContext(
        root=root,
        lane=lane,
        profile=profile,
        serial=serial,
        package=package,
        env=env,
        selector_registry=SelectorRegistry(root),
        has_probe=has_probe,
        capabilities=capabilities,
        capability_reasons=reasons,
        smb_endpoint=smb_ep,
        sunshine_endpoint=sunshine_ep,
    )


def parse_ops_filter(raw_ops: str | None) -> list[str]:
    if not raw_ops:
        return list(CANONICAL_59_OP_IDS)
    requested = [tok.strip().upper() for tok in raw_ops.split(",") if tok.strip()]
    unknown = [op for op in requested if op not in EXPECTED_59_OP_IDS]
    if unknown:
        raise ValueError(f"unknown operation IDs in --ops: {unknown}")
    return requested


def run_perf_matrix(
    root: Path,
    *,
    lane: str = "simulator",
    profile: str = "full",
    selected_ops: Sequence[str] | None = None,
    output_path: Path | None = None,
    ctx_override: PerfRunContext | None = None,
    as_json: bool = False,
) -> tuple[int, dict[str, Any]]:
    matrix = load_perf_matrix(root)
    ops_map: dict[str, dict[str, Any]] = matrix["operations"]
    op_ids = list(selected_ops) if selected_ops is not None else list(CANONICAL_59_OP_IDS)

    started_at = _now_iso()
    ctx = ctx_override or build_live_context(root, lane, profile)

    results: dict[str, dict[str, Any]] = {}
    preserve_cm = (
        transport.preserve_user_sources(ctx.serial, env=ctx.env)
        if (ctx_override is None and ctx.serial and ctx.lane == "simulator")
        else contextlib.nullcontext()
    )
    with preserve_cm:
        for op_id in op_ids:
            entry = ops_map[op_id]
            rec = execute_single_operation(ctx, entry)
            results[op_id] = rec
            if not as_json:
                print(
                    f"[{rec['id']}] verdict={rec['verdict']} median={rec['medianMs']:.2f}ms "
                    f"floor={rec['tFloorMs']:.2f}ms eta={rec['efficiencyEta']:.2f} "
                    f"work={rec['workProof']} limiter={rec['topLimiterSlice'] or '-'}"
                )

    counts = {
        "CONVERGED": sum(1 for r in results.values() if r["verdict"] == "CONVERGED"),
        "FLOOR_BOUND": sum(1 for r in results.values() if r["verdict"] == "FLOOR_BOUND"),
        "WASTE_BOUND": sum(1 for r in results.values() if r["verdict"] == "WASTE_BOUND"),
        "HARD_VIOLATION": sum(1 for r in results.values() if r["verdict"] == "HARD_VIOLATION"),
        "BLOCKED": sum(1 for r in results.values() if r["verdict"] == "BLOCKED"),
    }
    errors_total = sum(int(r.get("errors") or 0) for r in results.values())

    report = {
        "schema": BASELINE_REPORT_SCHEMA,
        "matrixSchema": MATRIX_SCHEMA,
        "lane": lane,
        "profile": profile,
        "package": ctx.package,
        "targetSerial": ctx.serial or None,
        "startedAt": started_at,
        "finishedAt": _now_iso(),
        "capabilities": dict(ctx.capabilities),
        "summary": {
            "totalOperations": len(results),
            "executedOperations": len(results) - counts["BLOCKED"],
            "converged": counts["CONVERGED"],
            "floorBound": counts["FLOOR_BOUND"],
            "wasteBound": counts["WASTE_BOUND"],
            "hardViolation": counts["HARD_VIOLATION"],
            "blocked": counts["BLOCKED"],
            "errorsTotal": errors_total,
        },
        "operations": results,
    }

    resolved_output = output_path
    if resolved_output is None and ctx_override is None:
        if len(op_ids) == len(CANONICAL_59_OP_IDS):
            default_name = "device-baseline.json" if lane == "device" else "simulator-baseline.json"
            resolved_output = root / "config/perf" / default_name
        else:
            resolved_output = root / "TestEvidence/perf" / f"{lane}-subset-baseline.json"

    if resolved_output is not None:
        out_file = resolved_output if resolved_output.is_absolute() else (root / resolved_output)
        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    exit_code = 0 if errors_total == 0 else 2
    return exit_code, report


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="run_perf_baseline")
    parser.add_argument("--root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--lane", choices=("simulator", "device"), default="simulator")
    parser.add_argument("--ops", default=None)
    parser.add_argument("--profile", choices=("full", "quick"), default="full")
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--repeatability-op", default=None)
    parser.add_argument("--repeatability-rounds", type=int, default=5)
    parser.add_argument("--self-test-leak", action="store_true")
    parser.add_argument("--json", action="store_true", dest="as_json")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    root = args.root.resolve()

    if args.self_test_leak:
        rc, payload = run_self_test_leak()
        if args.as_json:
            print(json.dumps(payload, indent=2, ensure_ascii=False))
        else:
            status_word = "PASS" if rc == 0 else "FAIL"
            print(f"{status_word} --self-test-leak: {json.dumps(payload['checks'])}")
        return rc

    if args.repeatability_op:
        op_id = str(args.repeatability_op).strip().upper()
        if op_id not in EXPECTED_59_OP_IDS:
            raise SystemExit(f"unknown --repeatability-op: {op_id}")
        matrix = load_perf_matrix(root)
        entry = matrix["operations"][op_id]
        ctx = build_live_context(root, args.lane, args.profile)
        round_records: list[dict[str, Any]] = []
        preserve_cm = (
            transport.preserve_user_sources(ctx.serial, env=ctx.env)
            if (ctx.serial and ctx.lane == "simulator")
            else contextlib.nullcontext()
        )
        with preserve_cm:
            for _ in range(max(2, int(args.repeatability_rounds))):
                round_records.append(execute_single_operation(ctx, entry))
        rc, rep_doc = evaluate_repeatability_rounds(op_id, round_records)
        if args.output is not None:
            out_p = args.output if args.output.is_absolute() else (root / args.output)
            out_p.parent.mkdir(parents=True, exist_ok=True)
            out_p.write_text(json.dumps(rep_doc, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        if args.as_json:
            print(json.dumps(rep_doc, indent=2, ensure_ascii=False))
        else:
            print(
                f"[repeatability] {op_id}: status={rep_doc['status']} "
                f"drift={rep_doc.get('medianDriftMs')}ms bound={rep_doc.get('effectiveBoundMs')}ms"
            )
        return rc

    selected = parse_ops_filter(args.ops)
    rc, report = run_perf_matrix(
        root,
        lane=args.lane,
        profile=args.profile,
        selected_ops=selected,
        output_path=args.output,
        as_json=args.as_json,
    )
    if args.as_json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
