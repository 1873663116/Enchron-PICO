from __future__ import annotations

import datetime
import json
import math
import re
import statistics
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Sequence

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from regression.tools.pixel_heuristics import (
    DEFAULT_BLACK_PEAK,
    DEFAULT_BLACK_THRESHOLD,
    all_black,
    capture_failed,
    frame_delta,
    limited_range,
)
from regression.tools.raster import FULL_SCALE, decode_png


UNFORMATTED_PLACEHOLDER_RE = re.compile(r"%(?:\d+\$)?[sdf]")
DEFAULT_AUDIO_MIN_RMS_DB = -60.0
DEFAULT_AUDIO_SILENT_MAX_RMS_DB = -90.0
DEFAULT_MAX_AV_DRIFT_MS = 45.0
DEFAULT_CONSECUTIVE_DROP_LIMIT = 3
DEFAULT_SPIKE_FRAME_MULTIPLE = 3.0
DEFAULT_BASELINE_REL_DRIFT = 0.20
DEFAULT_BASELINE_ABS_DRIFT_MS = 3.0
T_VSYNC_MS = 1000.0 / 90.0
T_SIMULATOR_VSYNC_MS = 1000.0 / 60.0


def frame_budget_ms_for_lane(lane: str) -> float:
    return T_SIMULATOR_VSYNC_MS if str(lane).strip().lower() == "simulator" else T_VSYNC_MS

_STUDENT_T_CRIT_95_TABLE: tuple[float, ...] = (
    6.313752, 2.919986, 2.353363, 2.131847, 2.015048, 1.943180, 1.894579, 1.859548, 1.833113, 1.812461,
    1.795885, 1.782288, 1.770933, 1.761310, 1.753050, 1.745884, 1.739607, 1.734064, 1.729133, 1.724718,
    1.720743, 1.717144, 1.713872, 1.710882, 1.708141, 1.705618, 1.703288, 1.701131, 1.699127, 1.697261,
    1.695519, 1.693889, 1.692360, 1.690924, 1.689572, 1.688298, 1.687094, 1.685954, 1.684875, 1.683851,
    1.682878, 1.681952, 1.681071, 1.680230, 1.679427, 1.678660, 1.677927, 1.677224, 1.676551, 1.675905,
    1.675285, 1.674689, 1.674116, 1.673565, 1.673034, 1.672522, 1.672029, 1.671553, 1.671093, 1.670649,
)


def student_t_crit_95(df: int) -> float:
    if df <= 0:
        return _STUDENT_T_CRIT_95_TABLE[0]
    if df <= len(_STUDENT_T_CRIT_95_TABLE):
        return _STUDENT_T_CRIT_95_TABLE[df - 1]
    z = 1.6448536269514722
    nu = float(df)
    return round(
        z
        + (z**3 + z) / (4.0 * nu)
        + (5.0 * z**5 + 16.0 * z**3 + 3.0 * z) / (96.0 * nu**2)
        + (3.0 * z**7 + 19.0 * z**5 + 17.0 * z**3 - 15.0 * z) / (384.0 * nu**3),
        6,
    )


@dataclass(frozen=True)
class OracleVerdict:
    oracle: str
    status: str
    summary: str
    metrics: dict[str, Any] = field(default_factory=dict)
    violations: tuple[str, ...] = ()

    @property
    def ok(self) -> bool:
        return self.status == "Satisfied"

    def to_dict(self) -> dict[str, Any]:
        return {
            "oracle": self.oracle,
            "status": self.status,
            "summary": self.summary,
            "metrics": self.metrics,
            "violations": list(self.violations),
        }


def _roi_luma(png_bytes: bytes, x0_norm: float, y0_norm: float, x1_norm: float, y1_norm: float) -> tuple[int, ...]:
    raster = decode_png(png_bytes)
    if raster.degenerate:
        return ()
    x0 = max(0, min(raster.width - 1, int(x0_norm * raster.width)))
    x1 = max(x0 + 1, min(raster.width, int(x1_norm * raster.width)))
    y0 = max(0, min(raster.height - 1, int(y0_norm * raster.height)))
    y1 = max(y0 + 1, min(raster.height, int(y1_norm * raster.height)))
    samples = raster.samples
    ch = raster.channels
    width = raster.width
    out: list[int] = []
    for y in range(y0, y1):
        row_off = y * width * ch
        for x in range(x0, x1):
            idx = row_off + x * ch
            if ch <= 2:
                out.append(samples[idx])
            else:
                r, g, b = samples[idx], samples[idx + 1], samples[idx + 2]
                out.append((299 * r + 587 * g + 114 * b) // 1000)
    return tuple(out)


def _roi_delta(
    before_png: bytes,
    after_png: bytes,
    x0_norm: float = 0.0,
    y0_norm: float = 0.0,
    x1_norm: float = 1.0,
    y1_norm: float = 1.0,
) -> float:
    a = _roi_luma(before_png, x0_norm, y0_norm, x1_norm, y1_norm)
    b = _roi_luma(after_png, x0_norm, y0_norm, x1_norm, y1_norm)
    if not a or len(a) != len(b):
        return 0.0
    total = sum(abs(x - y) for x, y in zip(a, b))
    return total / (len(a) * FULL_SCALE)


def evaluate_visual_non_black(
    png_bytes: bytes,
    *,
    threshold: float = DEFAULT_BLACK_THRESHOLD,
    peak: float = DEFAULT_BLACK_PEAK,
) -> OracleVerdict:
    if capture_failed(png_bytes) is not None:
        return OracleVerdict(
            oracle="visual.non-black",
            status="Indeterminate",
            summary="screenshot capture is degenerate (<=1x1)",
            violations=("capture-degenerate",),
        )
    raster = decode_png(png_bytes)
    luma_vals = tuple(limited_range(v) for v in raster.luma())
    mean_y = sum(luma_vals) / max(1, len(luma_vals))
    max_y = max(luma_vals) if luma_vals else 0
    sig = all_black(png_bytes, threshold=threshold, peak=peak)
    metrics = {"width": raster.width, "height": raster.height, "meanLimitedLuma": round(mean_y, 2), "maxLimitedLuma": max_y}
    if sig is not None:
        return OracleVerdict(
            oracle="visual.non-black",
            status="Violated",
            summary=f"frame is black (mean={mean_y:.2f} < {threshold}, max={max_y} < {peak})",
            metrics=metrics,
            violations=("all-black-frame",),
        )
    return OracleVerdict(
        oracle="visual.non-black",
        status="Satisfied",
        summary=f"non-black frame ({raster.width}x{raster.height}, mean={mean_y:.2f}, max={max_y})",
        metrics=metrics,
    )


def evaluate_visual_motion(
    before_png: bytes,
    after_png: bytes,
    *,
    min_delta: float = 0.004,
) -> OracleVerdict:
    nb1 = evaluate_visual_non_black(before_png)
    nb2 = evaluate_visual_non_black(after_png)
    if not nb1.ok:
        return OracleVerdict(
            oracle="visual.motion",
            status=nb1.status,
            summary=f"before frame invalid: {nb1.summary}",
            metrics={"before": nb1.metrics},
            violations=nb1.violations,
        )
    if not nb2.ok:
        return OracleVerdict(
            oracle="visual.motion",
            status=nb2.status,
            summary=f"after frame invalid: {nb2.summary}",
            metrics={"after": nb2.metrics},
            violations=nb2.violations,
        )
    delta = frame_delta(before_png, after_png)
    metrics = {"frameDelta": round(delta, 6), "minDelta": min_delta}
    if delta < min_delta:
        return OracleVerdict(
            oracle="visual.motion",
            status="Violated",
            summary=f"frozen video frame (delta={delta:.6f} < {min_delta})",
            metrics=metrics,
            violations=("frozen-frame",),
        )
    return OracleVerdict(
        oracle="visual.motion",
        status="Satisfied",
        summary=f"active frame motion detected (delta={delta:.6f})",
        metrics=metrics,
    )


def evaluate_visual_subtitle_roi(
    baseline_png: bytes,
    subtitle_png: bytes,
    *,
    expect_visible: bool = True,
    min_delta: float = 0.008,
    roi: tuple[float, float, float, float] = (0.10, 0.72, 0.90, 0.96),
) -> OracleVerdict:
    delta = _roi_delta(baseline_png, subtitle_png, *roi)
    metrics = {"roiDelta": round(delta, 6), "minDelta": min_delta, "expectVisible": expect_visible, "roi": list(roi)}
    if expect_visible and delta < min_delta:
        return OracleVerdict(
            oracle="visual.subtitle-roi",
            status="Violated",
            summary=f"expected visible subtitle pixels in ROI, got delta={delta:.6f} < {min_delta}",
            metrics=metrics,
            violations=("subtitle-not-rendered",),
        )
    if (not expect_visible) and delta >= min_delta:
        return OracleVerdict(
            oracle="visual.subtitle-roi",
            status="Violated",
            summary=f"expected subtitle cleared in ROI, residual delta={delta:.6f} >= {min_delta}",
            metrics=metrics,
            violations=("subtitle-residual-after-off",),
        )
    return OracleVerdict(
        oracle="visual.subtitle-roi",
        status="Satisfied",
        summary=f"subtitle ROI verified (expectVisible={expect_visible}, delta={delta:.6f})",
        metrics=metrics,
    )


def evaluate_visual_camera_delta(
    pose_a_png: bytes,
    pose_b_png: bytes,
    *,
    min_delta: float = 0.015,
) -> OracleVerdict:
    nb_a = evaluate_visual_non_black(pose_a_png)
    nb_b = evaluate_visual_non_black(pose_b_png)
    if not nb_a.ok or not nb_b.ok:
        bad = nb_a if not nb_a.ok else nb_b
        return OracleVerdict(
            oracle="visual.camera-6dof-delta",
            status=bad.status,
            summary=f"6DoF viewpoint capture failed: {bad.summary}",
            metrics={"poseA": nb_a.metrics, "poseB": nb_b.metrics},
            violations=bad.violations,
        )
    delta = frame_delta(pose_a_png, pose_b_png)
    metrics = {"viewpointDelta": round(delta, 6), "minDelta": min_delta}
    if delta < min_delta:
        return OracleVerdict(
            oracle="visual.camera-6dof-delta",
            status="Violated",
            summary=f"6DoF camera rotation produced negligible visual change (delta={delta:.6f} < {min_delta})",
            metrics=metrics,
            violations=("panorama-or-spatial-projection-static",),
        )
    return OracleVerdict(
        oracle="visual.camera-6dof-delta",
        status="Satisfied",
        summary=f"6DoF multi-angle visual delta verified (delta={delta:.6f})",
        metrics=metrics,
    )


def evaluate_audio_pcm(
    probe_payload: dict[str, Any],
    *,
    expect_audible: bool = True,
    min_rms_db: float = DEFAULT_AUDIO_MIN_RMS_DB,
    expected_channels: int | None = None,
    max_av_drift_ms: float = DEFAULT_MAX_AV_DRIFT_MS,
) -> OracleVerdict:
    meter = probe_payload.get("audioMeter") or {}
    playback = probe_payload.get("playback") or {}
    audible = bool(meter.get("audible", False))
    peak_db = float(meter.get("peakRmsDb", -120.0))
    last_db = float(meter.get("lastRmsDb", -120.0))
    channels = int(meter.get("channelCount", 0))
    samples = int(meter.get("totalSamplesWritten", 0))
    violations: list[str] = []

    if expect_audible:
        if not audible or max(peak_db, last_db) < min_rms_db or samples <= 0:
            violations.append(
                f"audio-silent: audible={audible}, peakRmsDb={peak_db:.1f}, lastRmsDb={last_db:.1f}, samples={samples}"
            )
        if expected_channels is not None and channels != expected_channels:
            violations.append(f"audio-channel-mismatch: expected={expected_channels}, actual={channels}")
    else:
        if last_db > DEFAULT_AUDIO_SILENT_MAX_RMS_DB:
            violations.append(f"audio-not-muted: lastRmsDb={last_db:.1f} > {DEFAULT_AUDIO_SILENT_MAX_RMS_DB}")

    audio_us = playback.get("audioClockUs")
    video_us = playback.get("displayedPtsUs")
    drift_ms: float | None = None
    if expect_audible and isinstance(audio_us, (int, float)) and isinstance(video_us, (int, float)) and audio_us > 0 and video_us > 0:
        drift_ms = abs(float(audio_us) - float(video_us)) / 1000.0
        if drift_ms > max_av_drift_ms:
            violations.append(f"av-drift-exceeded: driftMs={drift_ms:.1f} > {max_av_drift_ms}")

    metrics = {
        "audible": audible,
        "peakRmsDb": round(peak_db, 2),
        "lastRmsDb": round(last_db, 2),
        "channelCount": channels,
        "totalSamplesWritten": samples,
        "avDriftMs": round(drift_ms, 2) if drift_ms is not None else None,
    }
    if violations:
        return OracleVerdict(
            oracle="audio.pcm",
            status="Violated",
            summary="; ".join(violations),
            metrics=metrics,
            violations=tuple(violations),
        )
    return OracleVerdict(
        oracle="audio.pcm",
        status="Satisfied",
        summary=f"audio verified (audible={audible}, peakDb={peak_db:.1f}, ch={channels})",
        metrics=metrics,
    )


def evaluate_semantics_hygiene(
    snapshot_payload: dict[str, Any],
    *,
    probe_payload: dict[str, Any] | None = None,
    expected_issue_code: str = "",
    allow_dialogs: bool = False,
) -> OracleVerdict:
    violations: list[str] = []
    controls = snapshot_payload.get("controls") or snapshot_payload.get("data", {}).get("controls") or []
    content = snapshot_payload.get("content") or snapshot_payload.get("data", {}).get("content") or []
    all_nodes = [n for n in (*controls, *content) if isinstance(n, dict)]

    placeholder_hits: list[str] = []
    for node in all_nodes:
        name = str(node.get("name") or "")
        if UNFORMATTED_PLACEHOLDER_RE.search(name):
            placeholder_hits.append(name)
    if placeholder_hits:
        violations.append(f"unformatted-placeholder-visible: {placeholder_hits[:3]}")

    if not allow_dialogs:
        alerts = snapshot_payload.get("alerts") or []
        if alerts:
            violations.append(f"unexpected-system-dialog: {alerts[:2]}")

    actual_issue = ""
    if probe_payload:
        pb = probe_payload.get("playback") or {}
        actual_issue = str(pb.get("activeIssueCode") or "")
        if expected_issue_code:
            if actual_issue != expected_issue_code:
                violations.append(f"expected-issue-missing: expected={expected_issue_code!r}, actual={actual_issue!r}")
        elif actual_issue:
            violations.append(f"unexpected-active-issue: {actual_issue!r}")

    metrics = {
        "controlCount": len(controls),
        "contentCount": len(content),
        "placeholderHits": len(placeholder_hits),
        "activeIssueCode": actual_issue,
    }
    if violations:
        return OracleVerdict(
            oracle="semantics.hygiene",
            status="Violated",
            summary="; ".join(violations),
            metrics=metrics,
            violations=tuple(violations),
        )
    return OracleVerdict(
        oracle="semantics.hygiene",
        status="Satisfied",
        summary=f"semantics clean ({len(controls)} controls, {len(content)} text nodes, issue={actual_issue!r})",
        metrics=metrics,
    )


def evaluate_transition_invariants(
    before_probe: dict[str, Any],
    after_probe: dict[str, Any],
    *,
    expect_presentation: str | None = None,
    expect_failure_rollback: bool = False,
    max_position_regression_us: int = 2_000_000,
) -> OracleVerdict:
    violations: list[str] = []
    pb_before = before_probe.get("playback") or {}
    pb_after = after_probe.get("playback") or {}

    owner_after = str(pb_after.get("surfaceOwner") or "")
    fallback_before = int(pb_before.get("surfaceSwitchFallbackCount", 0))
    fallback_after = int(pb_after.get("surfaceSwitchFallbackCount", 0))
    if not expect_failure_rollback and fallback_after > fallback_before:
        violations.append(
            f"unexpected-surface-fallback: {fallback_before} -> {fallback_after}"
        )

    is_active = bool(pb_after.get("isActive", False))
    if is_active and owner_after in ("", "NONE", "MULTIPLE", "CONFLICT"):
        violations.append(f"invalid-surface-owner-while-active: {owner_after!r}")

    actual_pres = str(pb_after.get("presentation") or "")
    if expect_presentation and actual_pres != expect_presentation:
        violations.append(f"presentation-mismatch: expected={expect_presentation!r}, actual={actual_pres!r}")

    issue_after = str(pb_after.get("activeIssueCode") or "")
    if expect_failure_rollback:
        if not issue_after:
            violations.append("silent-conversion-failure: expected typed activeIssueCode on failed conversion")
    elif issue_after:
        violations.append(f"unexpected-conversion-issue: {issue_after!r}")

    pos_before = int(pb_before.get("positionUs", 0))
    pos_after = int(pb_after.get("positionUs", 0))
    if is_active and pos_before > max_position_regression_us and pos_after + max_position_regression_us < pos_before:
        violations.append(f"playback-position-regressed: {pos_before}us -> {pos_after}us")

    metrics = {
        "presentationBefore": pb_before.get("presentation"),
        "presentationAfter": actual_pres,
        "surfaceOwnerAfter": owner_after,
        "fallbackDelta": fallback_after - fallback_before,
        "positionBeforeUs": pos_before,
        "positionAfterUs": pos_after,
        "activeIssueCode": issue_after,
    }
    if violations:
        return OracleVerdict(
            oracle="transition.invariants",
            status="Violated",
            summary="; ".join(violations),
            metrics=metrics,
            violations=tuple(violations),
        )
    return OracleVerdict(
        oracle="transition.invariants",
        status="Satisfied",
        summary=f"transition clean ({pb_before.get('presentation')} -> {actual_pres}, owner={owner_after})",
        metrics=metrics,
    )


def _percentile(sorted_vals: Sequence[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return float(sorted_vals[0])
    idx = (len(sorted_vals) - 1) * pct
    lo = math.floor(idx)
    hi = math.ceil(idx)
    if lo == hi:
        return float(sorted_vals[lo])
    frac = idx - lo
    return float(sorted_vals[lo]) * (1.0 - frac) + float(sorted_vals[hi]) * frac


def evaluate_smoothness_and_jank(
    frame_intervals_ms: Sequence[float],
    *,
    interval_windows_ms: Sequence[Sequence[float]] | None = None,
    nominal_fps: float = 60.0,
    consecutive_drop_limit: int = DEFAULT_CONSECUTIVE_DROP_LIMIT,
    spike_multiple: float = DEFAULT_SPIKE_FRAME_MULTIPLE,
    interaction_window_intervals_ms: Sequence[float] = (),
    audio_underrun_count: int = 0,
    rss_samples_mb: Sequence[float] = (),
    baseline_p95_ms: float | None = None,
    historical_p95_ms: Sequence[float] = (),
    rel_drift_limit: float = DEFAULT_BASELINE_REL_DRIFT,
    abs_drift_ms: float = DEFAULT_BASELINE_ABS_DRIFT_MS,
) -> OracleVerdict:
    if not frame_intervals_ms:
        return OracleVerdict(
            oracle="perf.smoothness",
            status="Indeterminate",
            summary="no frame interval samples provided",
            violations=("missing-frame-samples",),
        )

    target_frame_ms = 1000.0 / max(1.0, nominal_fps)
    drop_threshold_ms = target_frame_ms * 1.5
    spike_threshold_ms = target_frame_ms * spike_multiple

    windows: Sequence[Sequence[float]] = (
        interval_windows_ms if interval_windows_ms else (frame_intervals_ms,)
    )
    max_consecutive_drops = 0
    spike_count = 0
    for window in windows:
        cur_drops = 0
        for dt in window:
            if dt > spike_threshold_ms:
                spike_count += 1
            if dt > drop_threshold_ms:
                approx_dropped = max(1, int(round(dt / target_frame_ms)) - 1)
                cur_drops += approx_dropped
                if cur_drops > max_consecutive_drops:
                    max_consecutive_drops = cur_drops
            else:
                cur_drops = 0

    sorted_dt = sorted(float(x) for x in frame_intervals_ms)
    p50_ms = _percentile(sorted_dt, 0.50)
    p95_ms = _percentile(sorted_dt, 0.95)
    p99_ms = _percentile(sorted_dt, 0.99)
    max_ms = sorted_dt[-1]

    violations: list[str] = []
    if max_consecutive_drops >= consecutive_drop_limit:
        violations.append(
            f"consecutive-frame-drop-spike: maxConsecutiveDrops={max_consecutive_drops} >= {consecutive_drop_limit}"
        )
    if spike_count > 0:
        violations.append(
            f"single-frame-jank-spike: {spike_count} frame(s) exceeded {spike_threshold_ms:.1f}ms (max={max_ms:.1f}ms)"
        )
    if interaction_window_intervals_ms:
        win_sorted = sorted(float(x) for x in interaction_window_intervals_ms)
        win_p99 = _percentile(win_sorted, 0.99)
        if win_p99 > spike_threshold_ms:
            violations.append(
                f"interaction-window-p99-jank: windowP99={win_p99:.1f}ms > {spike_threshold_ms:.1f}ms"
            )
    if audio_underrun_count > 0:
        violations.append(f"audio-pcm-underrun: count={audio_underrun_count}")

    rss_monotonic_leak = False
    if len(rss_samples_mb) >= 5:
        diffs = [rss_samples_mb[i + 1] - rss_samples_mb[i] for i in range(len(rss_samples_mb) - 1)]
        total_growth = rss_samples_mb[-1] - rss_samples_mb[0]
        if all(d > 1.0 for d in diffs) and total_growth >= 25.0:
            rss_monotonic_leak = True
            violations.append(
                f"monotonic-memory-leak: {rss_samples_mb[0]:.1f}MB -> {rss_samples_mb[-1]:.1f}MB (+{total_growth:.1f}MB across {len(rss_samples_mb)} transitions)"
            )

    if baseline_p95_ms is not None and baseline_p95_ms > 0.0:
        rel_increase = (p95_ms - baseline_p95_ms) / baseline_p95_ms
        abs_increase = p95_ms - baseline_p95_ms
        if rel_increase > rel_drift_limit and abs_increase > abs_drift_ms:
            violations.append(
                f"relative-baseline-p95-drift: p95={p95_ms:.2f}ms vs baseline={baseline_p95_ms:.2f}ms (+{rel_increase*100:.1f}%, +{abs_increase:.2f}ms)"
            )

    if len(historical_p95_ms) >= 3:
        tail = [*list(historical_p95_ms)[-2:], p95_ms]
        if tail[2] > tail[1] > tail[0] and (tail[2] - tail[0]) > abs_drift_ms:
            violations.append(
                f"monotonic-p95-regression: {' -> '.join(f'{v:.2f}ms' for v in tail)}"
            )

    metrics = {
        "samples": len(frame_intervals_ms),
        "nominalFps": nominal_fps,
        "p50Ms": round(p50_ms, 2),
        "p95Ms": round(p95_ms, 2),
        "p99Ms": round(p99_ms, 2),
        "maxMs": round(max_ms, 2),
        "maxConsecutiveDrops": max_consecutive_drops,
        "spikeCount": spike_count,
        "audioUnderrunCount": audio_underrun_count,
        "rssMonotonicLeak": rss_monotonic_leak,
        "baselineP95Ms": baseline_p95_ms,
    }
    if violations:
        return OracleVerdict(
            oracle="perf.smoothness",
            status="Violated",
            summary="; ".join(violations),
            metrics=metrics,
            violations=tuple(violations),
        )
    return OracleVerdict(
        oracle="perf.smoothness",
        status="Satisfied",
        summary=f"smoothness verified (p50={p50_ms:.2f}ms, p95={p95_ms:.2f}ms, maxDrops={max_consecutive_drops})",
        metrics=metrics,
    )


def _extract_snapshot_metric(snap: dict[str, Any], keys: Sequence[str]) -> float | None:
    containers: list[dict[str, Any]] = [snap]
    for nested_key in ("resourceSnapshot", "playback", "summary"):
        nested = snap.get(nested_key)
        if isinstance(nested, dict):
            containers.append(nested)
    for box in containers:
        for key in keys:
            val = box.get(key)
            if isinstance(val, bool):
                continue
            if isinstance(val, (int, float)):
                return float(val)
    return None


def _ols_slope_and_t(vals: Sequence[float]) -> tuple[float, float, float, int]:
    n = len(vals)
    if n < 2:
        return 0.0, 0.0, 0.0, 0
    mean_k = (n - 1) / 2.0
    mean_y = sum(vals) / float(n)
    s_kk = n * (n * n - 1) / 12.0
    s_ky = sum((idx - mean_k) * (y - mean_y) for idx, y in enumerate(vals))
    beta_1 = (s_ky / s_kk) if s_kk > 0.0 else 0.0
    beta_0 = mean_y - beta_1 * mean_k
    df = max(0, n - 2)
    if df >= 1 and s_kk > 0.0:
        ssr = sum((y - (beta_0 + beta_1 * idx)) ** 2 for idx, y in enumerate(vals))
        se = math.sqrt(max(0.0, ssr / float(df)) / s_kk)
        if se > 1e-12:
            t_stat = beta_1 / se
        else:
            t_stat = 1e9 if beta_1 > 1e-12 else (-1e9 if beta_1 < -1e-12 else 0.0)
    else:
        se = 0.0
        t_stat = 1e9 if beta_1 > 1e-12 else (-1e9 if beta_1 < -1e-12 else 0.0)
    return beta_1, se, t_stat, df


def evaluate_resource_slope(
    snapshots: Sequence[dict[str, Any]],
    *,
    warmup_cycles: int = 3,
    already_warmed: bool = False,
    max_peak_working_set_mb: float = 950.0,
    round_durations_ms: Sequence[float] = (),
    require_terminal_idle: bool = True,
    frame_budget_ms: float = T_VSYNC_MS,
) -> OracleVerdict:
    skip = 0 if already_warmed else max(0, int(warmup_cycles))
    steady = [s for s in snapshots[skip:] if isinstance(s, dict)]
    if len(steady) < 2:
        metrics = {
            "samples": len(steady),
            "warmupCycles": skip,
            "handleDeltas": {},
            "slopesMbPerCycle": {},
            "slopeTStats": {},
            "secondHalfSlopes": {},
            "slopeTStat": 0.0,
            "secondHalfSlope": 0.0,
            "peakPssMb": 0.0,
            "state": "HARD_VIOLATION",
            "verdict": "HARD_VIOLATION",
        }
        return OracleVerdict(
            oracle="perf.resource-slope",
            status="Violated",
            summary=f"insufficient post-warmup snapshots ({len(steady)} < 2)",
            metrics=metrics,
            violations=("insufficient-post-warmup-snapshots",),
        )

    handle_specs: tuple[tuple[str, tuple[str, ...]], ...] = (
        ("fdCount", ("fdCount", "openFdCount")),
        ("threadCount", ("threadCount",)),
        ("activeVideoDecoders", ("activeVideoDecoders",)),
        ("activeSurfaces", ("activeSurfaces",)),
        ("activeAudioTracks", ("activeAudioTracks",)),
    )
    hard_violations: list[str] = []
    waste_violations: list[str] = []
    handle_deltas: dict[str, int] = {}

    for canonical, keys in handle_specs:
        series = [
            int(round(v))
            for v in (_extract_snapshot_metric(snap, keys) for snap in steady)
            if v is not None
        ]
        if len(series) >= 2:
            delta = series[-1] - series[0]
        else:
            delta = 0
        handle_deltas[canonical] = delta
        if delta > 0:
            is_os_process_counter = canonical in ("fdCount", "threadCount")
            if is_os_process_counter and len(series) >= 6:
                f_series = [float(x) for x in series]
                h_slope, _, h_t, h_df = _ols_slope_and_t(f_series)
                h_t_crit = student_t_crit_95(h_df)
                h_half_vals = f_series[len(f_series) // 2 :]
                h_second_half = _ols_slope_and_t(h_half_vals)[0] if len(h_half_vals) >= 2 else h_slope
                plateau_ok = canonical == "threadCount" and h_second_half <= 0.0
                if not plateau_ok and h_t > h_t_crit and (delta >= 2 or h_slope >= 0.15):
                    hard_violations.append(
                        f"handle-net-growth:{canonical}:+{delta} ({series[0]}->{series[-1]})"
                    )
            else:
                hard_violations.append(
                    f"handle-net-growth:{canonical}:+{delta} ({series[0]}->{series[-1]})"
                )

    if require_terminal_idle:
        terminal_decoders = _extract_snapshot_metric(steady[-1], ("activeVideoDecoders",))
        if terminal_decoders is not None and int(round(terminal_decoders)) > 0:
            hard_violations.append(f"terminal-active-video-decoders:{int(round(terminal_decoders))}")
        terminal_audio = _extract_snapshot_metric(steady[-1], ("activeAudioTracks",))
        if terminal_audio is not None and int(round(terminal_audio)) > 0:
            hard_violations.append(f"terminal-active-audio-tracks:{int(round(terminal_audio))}")

    pool_specs: tuple[tuple[str, tuple[str, ...]], ...] = (
        ("totalPssMb", ("totalPssMb", "memPss", "pssMb")),
        ("nativeHeapMb", ("nativeHeapMb",)),
        ("dalvikHeapMb", ("dalvikHeapMb", "javaHeapMb")),
    )
    slopes_mb: dict[str, float] = {}
    t_stats: dict[str, float] = {}
    second_half_slopes: dict[str, float] = {}
    pool_has_signal: dict[str, bool] = {}
    failed_pools: list[str] = []
    k_len = len(steady)

    pss_series: list[float] = []
    for pool_name, keys in pool_specs:
        raw_vals = [_extract_snapshot_metric(snap, keys) for snap in steady]
        vals = [float(v) for v in raw_vals if v is not None]
        pool_has_signal[pool_name] = len(vals) >= 2 and any(v > 0.0 for v in vals)
        if pool_name == "totalPssMb":
            pss_series = vals
        if len(vals) < 2:
            if pool_name == "totalPssMb":
                hard_violations.append("missing-total-pss-readings")
            slopes_mb[pool_name] = 0.0
            t_stats[pool_name] = 0.0
            second_half_slopes[pool_name] = 0.0
            continue
        beta_1, _, t_val, pool_df = _ols_slope_and_t(vals)
        pool_t_crit = student_t_crit_95(pool_df)
        half_vals = vals[len(vals) // 2 :]
        if len(half_vals) >= 2:
            beta_1_half, _, _, _ = _ols_slope_and_t(half_vals)
        else:
            beta_1_half = beta_1
        slopes_mb[pool_name] = round(beta_1, 4)
        t_stats[pool_name] = round(t_val, 4)
        second_half_slopes[pool_name] = round(beta_1_half, 4)
        min_leak_slope_mb = 0.25
        pool_conserved = (
            t_val <= pool_t_crit
            or beta_1 <= min_leak_slope_mb
            or beta_1_half <= min_leak_slope_mb
        )
        if not pool_conserved:
            failed_pools.append(pool_name)
            hard_violations.append(
                f"memory-pool-positive-slope:{pool_name}:slope={beta_1:.4f}MB/cycle,"
                f"t={t_val:.3f}>tCrit={pool_t_crit:.3f},secondHalfSlope={beta_1_half:.4f}"
            )

    df = max(0, (len(pss_series) if len(pss_series) >= 2 else k_len) - 2)
    t_crit = student_t_crit_95(df)

    peak_pss = round(max(pss_series) if pss_series else 0.0, 2)
    if peak_pss > float(max_peak_working_set_mb):
        hard_violations.append(
            f"peak-working-set-exceeded:{peak_pss:.2f}MB>{float(max_peak_working_set_mb):.2f}MB"
        )

    if not already_warmed and len(round_durations_ms) == len(snapshots) and skip > 0:
        steady_durs = [float(x) for x in round_durations_ms[skip:]]
    else:
        steady_durs = [float(x) for x in round_durations_ms]
    first_q_median: float | None = None
    last_q_median: float | None = None
    first_q_range: float | None = None
    if len(steady_durs) >= 4:
        q = max(1, len(steady_durs) // 4)
        first_q = steady_durs[:q]
        last_q = steady_durs[-q:]
        first_q_median = round(float(statistics.median(first_q)), 3)
        last_q_median = round(float(statistics.median(last_q)), 3)
        first_q_range = round(float(max(first_q) - min(first_q)), 3)
        first_half = steady_durs[: max(q, len(steady_durs) // 2)]
        baseline_range = max(first_q_range, float(max(first_half) - min(first_half)))
        allowed_last_q = first_q_median + max(2.0 * float(frame_budget_ms), baseline_range)
        if last_q_median > allowed_last_q:
            waste_violations.append(
                f"round-latency-drift:lastQuarterMedian={last_q_median:.2f}ms>{allowed_last_q:.2f}ms"
            )

    if failed_pools:
        primary_pool = max(failed_pools, key=lambda name: t_stats[name])
    elif pool_has_signal.get("totalPssMb", False):
        primary_pool = "totalPssMb"
    else:
        signaled = [name for name, has_sig in pool_has_signal.items() if has_sig]
        primary_pool = max(signaled, key=lambda name: t_stats[name]) if signaled else "totalPssMb"

    primary_t = t_stats[primary_pool]
    primary_half_slope = second_half_slopes[primary_pool]

    if hard_violations:
        verdict = "HARD_VIOLATION"
        state = "HARD_VIOLATION"
        status = "Violated"
        violations = tuple([*hard_violations, *waste_violations])
    elif waste_violations:
        verdict = "WASTE_BOUND"
        state = "WASTE_BOUND"
        status = "Violated"
        violations = tuple(waste_violations)
    else:
        verdict = "CONVERGED"
        state = "FLOOR_BOUND"
        status = "Satisfied"
        violations = ()

    metrics = {
        "samples": k_len,
        "warmupCycles": skip,
        "tCrit95": round(t_crit, 6),
        "handleDeltas": handle_deltas,
        "slopesMbPerCycle": slopes_mb,
        "slopeTStats": t_stats,
        "secondHalfSlopes": second_half_slopes,
        "slopeTStat": primary_t,
        "secondHalfSlope": primary_half_slope,
        "peakPssMb": peak_pss,
        "maxPeakWorkingSetMb": float(max_peak_working_set_mb),
        "firstQuarterMedianMs": first_q_median,
        "lastQuarterMedianMs": last_q_median,
        "firstQuarterRangeMs": first_q_range,
        "state": state,
        "verdict": verdict,
    }
    summary = (
        "; ".join(violations)
        if violations
        else f"resource slope converged (cycles={k_len}, slope={slopes_mb[primary_pool]:.4f}MB/cycle, peakPss={peak_pss:.1f}MB)"
    )
    return OracleVerdict(
        oracle="perf.resource-slope",
        status=status,
        summary=summary,
        metrics=metrics,
        violations=violations,
    )


def evaluate_burst_latency(
    latencies_ms: Sequence[float],
    *,
    acceptance_family: str = "AC-F3",
    single_p50_ms: float | None = None,
    t_floor_ms: float = T_VSYNC_MS,
    atomic_block_ms: float = 0.0,
    max_main_running_ms: float = 0.0,
    p95_main_running_ms: float | None = None,
    post_first_main_running_ms: float | None = None,
    max_enchron_main_running_ms: float | None = None,
    residual_inflight: int = 0,
    stale_deliveries: int = 0,
    errors: int = 0,
    work_proof: float = 1.0,
    critical_lock_wait_share: float = 0.0,
    top_limiter_slice: str | None = None,
    frame_budget_ms: float = T_VSYNC_MS,
    perceptual_p50_ceiling_ms: float | None = None,
    perceptual_p95_ceiling_ms: float | None = None,
) -> OracleVerdict:
    vals = sorted(float(x) for x in latencies_ms)
    samples = len(vals)
    median_ms = _percentile(vals, 0.50) if vals else 0.0
    p95_ms = _percentile(vals, 0.95) if vals else 0.0
    p99_ms = _percentile(vals, 0.99) if vals else 0.0
    range_ms = (vals[-1] - vals[0]) if vals else 0.0
    ref_single_p50 = (
        float(single_p50_ms)
        if (single_p50_ms is not None and float(single_p50_ms) > 0.0)
        else median_ms
    )
    amp_ratio = (p95_ms / max(0.001, ref_single_p50)) if vals else 0.0
    effective_floor = max(0.0, float(t_floor_ms))
    t_waste_ms = max(0.0, median_ms - effective_floor)
    efficiency_eta = (
        min(1.0, effective_floor / median_ms)
        if median_ms > 0.0
        else (1.0 if effective_floor == 0.0 else 0.0)
    )

    hard_violations: list[str] = []
    if int(errors) > 0:
        hard_violations.append(f"burst-errors-nonzero:{int(errors)}")
    if float(work_proof) <= 0.0:
        hard_violations.append(f"zero-work-proof:{work_proof}")
    if not vals:
        hard_violations.append("empty-burst-latencies")
    if int(residual_inflight) != 0:
        hard_violations.append(f"residual-inflight-nonzero:{int(residual_inflight)}")
    if int(stale_deliveries) != 0:
        hard_violations.append(f"stale-deliveries-nonzero:{int(stale_deliveries)}")
    budget_ms = float(frame_budget_ms)
    sim_lane = budget_ms > (T_VSYNC_MS + 0.01)
    if p95_main_running_ms is not None:
        if float(p95_main_running_ms) > budget_ms:
            hard_violations.append(
                f"main-thread-p95-running-exceeded:{float(p95_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
        if max_enchron_main_running_ms is not None and float(max_enchron_main_running_ms) > budget_ms:
            hard_violations.append(
                f"enchron-main-thread-slice-exceeded:{float(max_enchron_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
        if post_first_main_running_ms is not None and acceptance_family in ("AC-F1", "AC-F2", "AC-F3"):
            p100_ceiling = 100.0 if sim_lane else budget_ms
            if float(post_first_main_running_ms) > p100_ceiling:
                hard_violations.append(
                    f"post-first-frame-main-running-exceeded:{float(post_first_main_running_ms):.2f}ms>{p100_ceiling:.2f}ms"
                )
    elif post_first_main_running_ms is not None:
        p100_ceiling = 100.0 if sim_lane else budget_ms
        if float(post_first_main_running_ms) > p100_ceiling:
            hard_violations.append(
                f"post-first-frame-main-running-exceeded:{float(post_first_main_running_ms):.2f}ms>{p100_ceiling:.2f}ms"
            )
        if max_enchron_main_running_ms is not None and float(max_enchron_main_running_ms) > budget_ms:
            hard_violations.append(
                f"enchron-main-thread-slice-exceeded:{float(max_enchron_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
    elif float(max_main_running_ms) > budget_ms:
        hard_violations.append(
            f"main-thread-running-exceeded:{float(max_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
        )

    waste_violations: list[str] = []
    if vals:
        amp_additive_cap = ref_single_p50 + max(2.0 * budget_ms, float(atomic_block_ms))
        within_perceptual_p95 = (
            perceptual_p95_ceiling_ms is not None and p95_ms <= float(perceptual_p95_ceiling_ms)
        )
        if not (amp_ratio <= 1.5 or p95_ms <= amp_additive_cap or within_perceptual_p95):
            waste_violations.append(
                f"burst-amplification-exceeded:ratio={amp_ratio:.3f},p95={p95_ms:.2f}ms,cap={amp_additive_cap:.2f}ms"
            )
        if float(critical_lock_wait_share) > 0.10:
            waste_violations.append(
                f"critical-lock-wait-exceeded:{float(critical_lock_wait_share):.4f}>0.10"
            )
        noise_cap = max(2.0 * budget_ms, range_ms)
        within_perceptual_p50 = (
            perceptual_p50_ceiling_ms is not None and median_ms <= float(perceptual_p50_ceiling_ms)
        )
        if not (efficiency_eta >= 0.80 or t_waste_ms <= noise_cap or within_perceptual_p50):
            waste_violations.append(
                f"waste-bound:eta={efficiency_eta:.3f}<0.80,tWasteMs={t_waste_ms:.2f}ms>{noise_cap:.2f}ms"
            )

    if hard_violations:
        verdict = "HARD_VIOLATION"
        state = "HARD_VIOLATION"
        status = "Violated"
        violations = tuple([*hard_violations, *waste_violations])
    elif waste_violations:
        verdict = "WASTE_BOUND"
        state = "WASTE_BOUND"
        status = "Violated"
        violations = tuple(waste_violations)
    else:
        verdict = "CONVERGED"
        state = "FLOOR_BOUND"
        status = "Satisfied"
        violations = ()

    metrics = {
        "samples": samples,
        "errors": int(errors),
        "workProof": round(float(work_proof), 4),
        "tFloorMs": round(effective_floor, 3),
        "tWasteMs": round(t_waste_ms, 3),
        "efficiencyEta": round(efficiency_eta, 4),
        "medianMs": round(median_ms, 3),
        "p50Ms": round(median_ms, 3),
        "p95Ms": round(p95_ms, 3),
        "p99Ms": round(p99_ms, 3),
        "rangeMs": round(range_ms, 3),
        "refSingleP50Ms": round(ref_single_p50, 3),
        "burstAmplificationRatio": round(amp_ratio, 4),
        "atomicBlockMs": round(float(atomic_block_ms), 3),
        "maxMainRunningMs": round(float(max_main_running_ms), 3),
        "residualInflight": int(residual_inflight),
        "staleDeliveries": int(stale_deliveries),
        "criticalLockWaitShare": round(float(critical_lock_wait_share), 6),
        "topLimiterSlice": top_limiter_slice,
        "state": state,
        "verdict": verdict,
    }
    summary = (
        "; ".join(violations)
        if violations
        else f"burst latency converged (p50={median_ms:.2f}ms, p95={p95_ms:.2f}ms, ratio={amp_ratio:.2f})"
    )
    return OracleVerdict(
        oracle="perf.burst-latency",
        status=status,
        summary=summary,
        metrics=metrics,
        violations=violations,
    )


def evaluate_operation_distribution(
    warm_samples_ms: Sequence[float],
    *,
    cold_samples_ms: Sequence[float] = (),
    acceptance_family: str = "AC-F1",
    t_floor_ms: float = T_VSYNC_MS,
    max_main_running_ms: float = 0.0,
    p95_main_running_ms: float | None = None,
    post_first_main_running_ms: float | None = None,
    max_enchron_main_running_ms: float | None = None,
    audio_underrun_count: int = 0,
    black_frames: int = 0,
    surface_fallback_count: int = 0,
    extra_hard_violations: Sequence[str] = (),
    critical_lock_wait_share: float = 0.0,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
    contract_ceiling_ms: float | None = None,
    frame_budget_ms: float = T_VSYNC_MS,
    perceptual_ceiling_ms: float | None = None,
) -> OracleVerdict:
    warm = sorted(float(x) for x in warm_samples_ms)
    cold = sorted(float(x) for x in cold_samples_ms)
    samples = len(warm)
    median_ms = _percentile(warm, 0.50) if warm else 0.0
    p95_ms = _percentile(warm, 0.95) if warm else 0.0
    range_ms = (warm[-1] - warm[0]) if warm else 0.0
    cold_median_ms = round(_percentile(cold, 0.50), 3) if cold else None
    cold_range_ms = round(cold[-1] - cold[0], 3) if cold else None
    effective_floor = max(0.0, float(t_floor_ms))
    t_waste_ms = max(0.0, median_ms - effective_floor)
    efficiency_eta = (
        min(1.0, effective_floor / median_ms)
        if median_ms > 0.0
        else (1.0 if effective_floor == 0.0 else 0.0)
    )

    hard_violations: list[str] = []
    if int(errors) > 0:
        hard_violations.append(f"operation-errors-nonzero:{int(errors)}")
    if float(work_proof) <= 0.0:
        hard_violations.append(f"zero-work-proof:{work_proof}")
    if not warm:
        hard_violations.append("empty-warm-samples")
    budget_ms = float(frame_budget_ms)
    sim_lane = budget_ms > (T_VSYNC_MS + 0.01)
    if p95_main_running_ms is not None:
        if float(p95_main_running_ms) > budget_ms:
            hard_violations.append(
                f"main-thread-p95-running-exceeded:{float(p95_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
        if max_enchron_main_running_ms is not None and float(max_enchron_main_running_ms) > budget_ms:
            hard_violations.append(
                f"enchron-main-thread-slice-exceeded:{float(max_enchron_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
        if post_first_main_running_ms is not None and acceptance_family in ("AC-F1", "AC-F2", "AC-F3"):
            p100_ceiling = 100.0 if sim_lane else budget_ms
            if float(post_first_main_running_ms) > p100_ceiling:
                hard_violations.append(
                    f"post-first-frame-main-running-exceeded:{float(post_first_main_running_ms):.2f}ms>{p100_ceiling:.2f}ms"
                )
    elif acceptance_family in ("AC-F1", "AC-F2", "AC-F3") and post_first_main_running_ms is not None:
        p100_ceiling = 100.0 if sim_lane else budget_ms
        if float(post_first_main_running_ms) > p100_ceiling:
            hard_violations.append(
                f"post-first-frame-main-running-exceeded:{float(post_first_main_running_ms):.2f}ms>{p100_ceiling:.2f}ms"
            )
        if max_enchron_main_running_ms is not None and float(max_enchron_main_running_ms) > budget_ms:
            hard_violations.append(
                f"enchron-main-thread-slice-exceeded:{float(max_enchron_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
            )
    elif float(max_main_running_ms) > budget_ms:
        hard_violations.append(
            f"main-thread-running-exceeded:{float(max_main_running_ms):.2f}ms>{budget_ms:.2f}ms"
        )
    if int(audio_underrun_count) > 0:
        hard_violations.append(f"audio-underrun:{int(audio_underrun_count)}")
    if int(black_frames) > 0:
        hard_violations.append(f"black-frames:{int(black_frames)}")
    if int(surface_fallback_count) > 0:
        hard_violations.append(f"surface-switch-fallback:{int(surface_fallback_count)}")
    if contract_ceiling_ms is not None and warm and p95_ms > float(contract_ceiling_ms):
        hard_violations.append(
            f"contract-ceiling-exceeded:p95={p95_ms:.2f}ms>{float(contract_ceiling_ms):.2f}ms"
        )
    for extra in extra_hard_violations:
        if extra:
            hard_violations.append(str(extra))

    waste_violations: list[str] = []
    if warm:
        if float(critical_lock_wait_share) > 0.10:
            waste_violations.append(
                f"critical-lock-wait-exceeded:{float(critical_lock_wait_share):.4f}>0.10"
            )
        noise_cap = max(2.0 * budget_ms, range_ms)
        within_perceptual = (
            perceptual_ceiling_ms is not None and median_ms <= float(perceptual_ceiling_ms)
        )
        if not (efficiency_eta >= 0.80 or t_waste_ms <= noise_cap or within_perceptual):
            waste_violations.append(
                f"waste-bound:eta={efficiency_eta:.3f}<0.80,tWasteMs={t_waste_ms:.2f}ms>{noise_cap:.2f}ms"
            )

    if hard_violations:
        verdict = "HARD_VIOLATION"
        state = "HARD_VIOLATION"
        status = "Violated"
        violations = tuple([*hard_violations, *waste_violations])
    elif waste_violations:
        verdict = "WASTE_BOUND"
        state = "WASTE_BOUND"
        status = "Violated"
        violations = tuple(waste_violations)
    else:
        verdict = "CONVERGED"
        state = "FLOOR_BOUND"
        status = "Satisfied"
        violations = ()

    metrics = {
        "acceptanceFamily": acceptance_family,
        "samples": samples,
        "coldSamples": len(cold),
        "errors": int(errors),
        "workProof": round(float(work_proof), 4),
        "tFloorMs": round(effective_floor, 3),
        "tWasteMs": round(t_waste_ms, 3),
        "efficiencyEta": round(efficiency_eta, 4),
        "medianMs": round(median_ms, 3),
        "p95Ms": round(p95_ms, 3),
        "rangeMs": round(range_ms, 3),
        "coldMedianMs": cold_median_ms,
        "coldRangeMs": cold_range_ms,
        "maxMainRunningMs": round(float(max_main_running_ms), 3),
        "p95MainRunningMs": round(float(p95_main_running_ms), 3) if p95_main_running_ms is not None else None,
        "postFirstMainRunningMs": round(float(post_first_main_running_ms), 3) if post_first_main_running_ms is not None else None,
        "maxEnchronMainRunningMs": round(float(max_enchron_main_running_ms), 3) if max_enchron_main_running_ms is not None else None,
        "audioUnderrunCount": int(audio_underrun_count),
        "blackFrames": int(black_frames),
        "surfaceFallbackCount": int(surface_fallback_count),
        "criticalLockWaitShare": round(float(critical_lock_wait_share), 6),
        "contractCeilingMs": float(contract_ceiling_ms) if contract_ceiling_ms is not None else None,
        "topLimiterSlice": top_limiter_slice,
        "state": state,
        "verdict": verdict,
    }
    summary = (
        "; ".join(violations)
        if violations
        else f"{acceptance_family} distribution converged (median={median_ms:.2f}ms, p95={p95_ms:.2f}ms, eta={efficiency_eta:.2f})"
    )
    return OracleVerdict(
        oracle="perf.operation-distribution",
        status=status,
        summary=summary,
        metrics=metrics,
        violations=violations,
    )


def _extract_spatial_overview_stats(doc: dict[str, Any]) -> tuple[float | None, float | None, int]:
    pass_rate: float | None = None
    p99_ms: float | None = None
    max_consec_drops = 0

    for key in ("passRate", "budgetPassRate", "spatialPassRate"):
        raw = doc.get(key)
        if isinstance(raw, (int, float)) and not isinstance(raw, bool):
            val = float(raw)
            pass_rate = val / 100.0 if val > 1.0 else val
            break

    for key in ("p99Ms", "p99_dur_ms", "p99DurMs"):
        raw = doc.get(key)
        if isinstance(raw, (int, float)) and not isinstance(raw, bool):
            p99_ms = float(raw)
            break

    raw_drops = doc.get("maxConsecutiveDrops")
    if isinstance(raw_drops, (int, float)) and not isinstance(raw_drops, bool):
        max_consec_drops = int(raw_drops)

    overview = doc.get("overview")
    if isinstance(overview, dict):
        dur_stats = overview.get("frameDurationStatistic")
        if isinstance(dur_stats, list) and dur_stats and isinstance(dur_stats[0], dict):
            st0 = dur_stats[0]
            if p99_ms is None:
                for key in ("p99_dur_ms", "p99Ms", "p95_dur_ms"):
                    if isinstance(st0.get(key), (int, float)):
                        p99_ms = float(st0[key])
                        break
        type_stats = overview.get("frameTypeStatistic")
        if pass_rate is None and isinstance(type_stats, list) and type_stats:
            total_cnt = 0
            normal_cnt = 0
            for entry in type_stats:
                if not isinstance(entry, dict):
                    continue
                cnt = int(entry.get("cnt") or entry.get("count") or 0)
                ftype = str(entry.get("frame_type") or entry.get("type") or "").lower()
                total_cnt += cnt
                if ftype in ("normal", "ontime", "on_time", "good"):
                    normal_cnt += cnt
            if total_cnt > 0:
                pass_rate = normal_cnt / float(total_cnt)
    return pass_rate, p99_ms, max_consec_drops


def evaluate_soak_stability(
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
    frame_budget_ms: float = T_VSYNC_MS,
    is_physical_device: bool = False,
    errors: int = 0,
    work_proof: float = 1.0,
    top_limiter_slice: str | None = None,
) -> OracleVerdict:
    hard_violations: list[str] = []
    waste_violations: list[str] = []

    if int(errors) > 0:
        hard_violations.append(f"soak-errors-nonzero:{int(errors)}")
    if float(work_proof) <= 0.0:
        hard_violations.append(f"zero-work-proof:{work_proof}")
    if not live_samples and not spatial_overviews and not resource_snapshots:
        hard_violations.append("empty-soak-samples")
    if int(audio_underrun_count) > 0:
        hard_violations.append(f"audio-underrun:{int(audio_underrun_count)}")
    if int(best_lag_frames) != 0:
        hard_violations.append(f"reflection-frame-lag:{int(best_lag_frames)}")
    if float(max_main_running_ms) > float(frame_budget_ms):
        hard_violations.append(
            f"main-thread-running-exceeded:{float(max_main_running_ms):.2f}ms>{float(frame_budget_ms):.2f}ms"
        )

    stream_period_ms = 1000.0 / max(1.0, float(stream_fps))
    if submit_frame_p99_ms is not None and float(submit_frame_p99_ms) >= stream_period_ms:
        hard_violations.append(
            f"moonlight-submit-frame-p99-exceeded:{float(submit_frame_p99_ms):.2f}ms>={stream_period_ms:.2f}ms"
        )

    pass_rates: list[float] = []
    p99_series: list[float] = []
    max_consec_drops = 0
    for ov in spatial_overviews:
        if not isinstance(ov, dict):
            continue
        pr, p99_val, drops = _extract_spatial_overview_stats(ov)
        if pr is not None:
            pass_rates.append(pr)
        if p99_val is not None:
            p99_series.append(p99_val)
        if drops > max_consec_drops:
            max_consec_drops = drops

    min_spatial_pass_rate = min(pass_rates) if pass_rates else None
    early_p99 = p99_series[0] if p99_series else None
    late_p99 = p99_series[-1] if p99_series else None

    if is_physical_device:
        if min_spatial_pass_rate is not None and min_spatial_pass_rate < 0.99:
            hard_violations.append(
                f"spatial-90hz-pass-rate-below-99pct:{min_spatial_pass_rate:.4f}"
            )
        if max_consec_drops > 1:
            hard_violations.append(f"spatial-consecutive-drop-cluster:{max_consec_drops}>1")
        if late_p99 is not None and late_p99 > T_VSYNC_MS:
            waste_violations.append(
                f"late-soak-p99-exceeded-vsync:{late_p99:.2f}ms>{T_VSYNC_MS:.2f}ms"
            )

    if int(dropped_video_frames) > 0:
        waste_violations.append(f"dropped-video-frames:{int(dropped_video_frames)}")

    tail_temp_slope: float | None = None
    if is_physical_device and len(live_samples) >= 6:
        temps: list[float] = []
        fps_vals: list[float] = []
        for sample in live_samples:
            if not isinstance(sample, dict):
                continue
            t_val = _extract_snapshot_metric(sample, ("socTemp", "cpuTemp", "gpuTemp"))
            if t_val is not None and t_val > 0.0:
                temps.append(t_val)
            f_val = _extract_snapshot_metric(sample, ("sysFps", "appFps"))
            if f_val is not None and f_val > 0.0:
                fps_vals.append(f_val)
        if len(temps) >= 4:
            tail_temps = temps[max(0, (2 * len(temps)) // 3) :]
            if len(tail_temps) >= 2:
                slope_c, _, _, _ = _ols_slope_and_t(tail_temps)
                tail_temp_slope = round(slope_c, 5)
        if len(fps_vals) >= 6:
            third = max(1, len(fps_vals) // 3)
            early_fps = float(statistics.median(fps_vals[:third]))
            late_fps = float(statistics.median(fps_vals[-third:]))
            if early_fps >= 85.0 and late_fps < 85.5:
                waste_violations.append(
                    f"thermal-fps-collapse:{early_fps:.1f}fps->{late_fps:.1f}fps"
                )

    resource_slope_verdict: str | None = None
    if len(resource_snapshots) >= 4:
        warmup_n = min(3, max(0, len(resource_snapshots) - 3))
        slope_res = evaluate_resource_slope(
            resource_snapshots,
            warmup_cycles=warmup_n,
            already_warmed=(warmup_n == 0),
            require_terminal_idle=False,
        )
        resource_slope_verdict = str(slope_res.metrics.get("verdict"))
        if resource_slope_verdict == "HARD_VIOLATION":
            hard_violations.extend(slope_res.violations)
        elif resource_slope_verdict == "WASTE_BOUND":
            waste_violations.extend(slope_res.violations)

    if hard_violations:
        verdict = "HARD_VIOLATION"
        state = "HARD_VIOLATION"
        status = "Violated"
        violations = tuple([*hard_violations, *waste_violations])
    elif waste_violations:
        verdict = "WASTE_BOUND"
        state = "WASTE_BOUND"
        status = "Violated"
        violations = tuple(waste_violations)
    else:
        verdict = "CONVERGED"
        state = "FLOOR_BOUND"
        status = "Satisfied"
        violations = ()

    observed_frame_ms = late_p99 if late_p99 is not None else float(max_main_running_ms)
    t_waste_ms = max(0.0, observed_frame_ms - T_VSYNC_MS)
    efficiency_eta = (
        1.0
        if observed_frame_ms <= T_VSYNC_MS
        else min(1.0, T_VSYNC_MS / observed_frame_ms)
    )
    metrics = {
        "samples": len(live_samples),
        "spatialOverviewCount": len(spatial_overviews),
        "resourceSnapshotCount": len(resource_snapshots),
        "isPhysicalDevice": bool(is_physical_device),
        "errors": int(errors),
        "workProof": round(float(work_proof), 4),
        "tFloorMs": round(T_VSYNC_MS, 3),
        "tWasteMs": round(t_waste_ms, 3),
        "efficiencyEta": round(efficiency_eta, 4),
        "medianMs": round(observed_frame_ms, 3),
        "p95Ms": round(observed_frame_ms, 3),
        "rangeMs": round(abs((late_p99 or 0.0) - (early_p99 or 0.0)), 3),
        "audioUnderrunCount": int(audio_underrun_count),
        "bestLagFrames": int(best_lag_frames),
        "droppedVideoFrames": int(dropped_video_frames),
        "maxMainRunningMs": round(float(max_main_running_ms), 3),
        "submitFrameP99Ms": round(float(submit_frame_p99_ms), 3) if submit_frame_p99_ms is not None else None,
        "streamPeriodMs": round(stream_period_ms, 3),
        "spatialPassRate": round(min_spatial_pass_rate, 4) if min_spatial_pass_rate is not None else None,
        "maxConsecutiveDrops": max_consec_drops,
        "earlyP99Ms": round(early_p99, 3) if early_p99 is not None else None,
        "lateP99Ms": round(late_p99, 3) if late_p99 is not None else None,
        "tailTempSlopeCPerSample": tail_temp_slope,
        "resourceSlopeVerdict": resource_slope_verdict,
        "topLimiterSlice": top_limiter_slice,
        "state": state,
        "verdict": verdict,
    }
    summary = (
        "; ".join(violations)
        if violations
        else f"soak stability converged (samples={len(live_samples)}, physical={is_physical_device}, underruns=0)"
    )
    return OracleVerdict(
        oracle="perf.soak-stability",
        status=status,
        summary=summary,
        metrics=metrics,
        violations=violations,
    )


def evaluate_perf_oracle(
    kind: str,
    arguments: dict[str, Any],
    *,
    default_snapshots: Sequence[dict[str, Any]] = (),
    default_live_samples: Sequence[dict[str, Any]] = (),
    default_spatial_overviews: Sequence[dict[str, Any]] = (),
) -> OracleVerdict | None:
    if kind == "perf.resource-slope":
        snaps = arguments.get("snapshots")
        return evaluate_resource_slope(
            snaps if snaps is not None else default_snapshots,
            warmup_cycles=int(arguments.get("warmupCycles", 3)),
            already_warmed=bool(arguments.get("alreadyWarmed", False)),
            max_peak_working_set_mb=float(arguments.get("maxPeakWorkingSetMb", 950.0)),
            round_durations_ms=arguments.get("roundDurationsMs") or (),
            require_terminal_idle=bool(arguments.get("requireTerminalIdle", True)),
        )
    if kind == "perf.burst-latency":
        return evaluate_burst_latency(
            arguments.get("latenciesMs") or (),
            acceptance_family=str(arguments.get("acceptanceFamily", "AC-F3")),
            single_p50_ms=arguments.get("singleP50Ms"),
            t_floor_ms=float(arguments.get("tFloorMs", T_VSYNC_MS)),
            atomic_block_ms=float(arguments.get("atomicBlockMs", 0.0)),
            max_main_running_ms=float(arguments.get("maxMainRunningMs", 0.0)),
            p95_main_running_ms=arguments.get("p95MainRunningMs"),
            post_first_main_running_ms=arguments.get("postFirstMainRunningMs"),
            max_enchron_main_running_ms=arguments.get("maxEnchronMainRunningMs"),
            residual_inflight=int(arguments.get("residualInflight", 0)),
            stale_deliveries=int(arguments.get("staleDeliveries", 0)),
            errors=int(arguments.get("errors", 0)),
            work_proof=float(arguments.get("workProof", 1.0)),
            critical_lock_wait_share=float(arguments.get("criticalLockWaitShare", 0.0)),
            top_limiter_slice=arguments.get("topLimiterSlice"),
        )
    if kind == "perf.operation-distribution":
        return evaluate_operation_distribution(
            arguments.get("warmSamplesMs") or (),
            cold_samples_ms=arguments.get("coldSamplesMs") or (),
            acceptance_family=str(arguments.get("acceptanceFamily", "AC-F1")),
            t_floor_ms=float(arguments.get("tFloorMs", T_VSYNC_MS)),
            max_main_running_ms=float(arguments.get("maxMainRunningMs", 0.0)),
            p95_main_running_ms=arguments.get("p95MainRunningMs"),
            post_first_main_running_ms=arguments.get("postFirstMainRunningMs"),
            max_enchron_main_running_ms=arguments.get("maxEnchronMainRunningMs"),
            audio_underrun_count=int(arguments.get("audioUnderrunCount", 0)),
            black_frames=int(arguments.get("blackFrames", 0)),
            surface_fallback_count=int(arguments.get("surfaceFallbackCount", 0)),
            extra_hard_violations=arguments.get("extraHardViolations") or (),
            critical_lock_wait_share=float(arguments.get("criticalLockWaitShare", 0.0)),
            errors=int(arguments.get("errors", 0)),
            work_proof=float(arguments.get("workProof", 1.0)),
            top_limiter_slice=arguments.get("topLimiterSlice"),
            contract_ceiling_ms=arguments.get("contractCeilingMs"),
        )
    if kind == "perf.soak-stability":
        live = arguments.get("liveSamples")
        spatial = arguments.get("spatialOverviews")
        res_snaps = arguments.get("resourceSnapshots")
        return evaluate_soak_stability(
            live if live is not None else default_live_samples,
            spatial_overviews=spatial if spatial is not None else default_spatial_overviews,
            resource_snapshots=res_snaps if res_snaps is not None else default_snapshots,
            submit_frame_p99_ms=arguments.get("submitFrameP99Ms"),
            stream_fps=float(arguments.get("streamFps", 60.0)),
            audio_underrun_count=int(arguments.get("audioUnderrunCount", 0)),
            best_lag_frames=int(arguments.get("bestLagFrames", 0)),
            dropped_video_frames=int(arguments.get("droppedVideoFrames", 0)),
            max_main_running_ms=float(arguments.get("maxMainRunningMs", 0.0)),
            is_physical_device=bool(arguments.get("isPhysicalDevice", False)),
            errors=int(arguments.get("errors", 0)),
            work_proof=float(arguments.get("workProof", 1.0)),
            top_limiter_slice=arguments.get("topLimiterSlice"),
        )
    return None


def update_perf_baseline(
    baseline_path: Path,
    metric_key: str,
    p95_ms: float,
    *,
    window_size: int = 20,
) -> dict[str, Any]:
    if baseline_path.is_file():
        try:
            doc = json.loads(baseline_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            doc = {}
    else:
        doc = {}
    if not isinstance(doc, dict):
        doc = {}
    series = doc.setdefault("series", {})
    history = list(series.get(metric_key) or [])
    history.append(round(float(p95_ms), 3))
    history = history[-window_size:]
    series[metric_key] = history
    doc["schema"] = "enchron-pico.perf-baseline@1"
    doc["updatedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
    doc.setdefault("medians", {})[metric_key] = round(statistics.median(history), 3)
    baseline_path.parent.mkdir(parents=True, exist_ok=True)
    baseline_path.write_text(json.dumps(doc, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return doc


def write_failure_bundle(
    bundle_dir: Path,
    *,
    unit: str,
    step_index: int,
    step_verb: str,
    diagnosis: str,
    repro_command: str,
    oracles: Sequence[OracleVerdict] = (),
    before_snapshot: dict[str, Any] | None = None,
    after_snapshot: dict[str, Any] | None = None,
    probe_payload: dict[str, Any] | None = None,
    logcat_lines: Sequence[str] = (),
    frame_paths: Sequence[str] = (),
) -> Path:
    bundle_dir.mkdir(parents=True, exist_ok=True)
    summary = {
        "schema": "enchron-pico.failure-bundle@1",
        "generatedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "unit": unit,
        "failedStep": {"index": step_index, "verb": step_verb},
        "diagnosis": diagnosis,
        "reproCommand": repro_command,
        "oracles": [o.to_dict() for o in oracles],
        "frames": list(frame_paths),
    }
    (bundle_dir / "failure-summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    (bundle_dir / "repro.txt").write_text(repro_command.strip() + "\n", encoding="utf-8")
    if before_snapshot is not None:
        (bundle_dir / "snapshot-before.json").write_text(
            json.dumps(before_snapshot, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    if after_snapshot is not None:
        (bundle_dir / "snapshot-after.json").write_text(
            json.dumps(after_snapshot, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    if probe_payload is not None:
        (bundle_dir / "probe.json").write_text(
            json.dumps(probe_payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
    if logcat_lines:
        (bundle_dir / "logcat.txt").write_text("\n".join(logcat_lines) + "\n", encoding="utf-8")
    return bundle_dir / "failure-summary.json"
