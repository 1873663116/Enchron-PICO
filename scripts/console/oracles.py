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
