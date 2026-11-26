#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import math
import subprocess
import sys
from pathlib import Path


def generate_flash_pattern_video(output_path: Path, duration_sec: int = 10) -> None:
    import random

    output_path.parent.mkdir(parents=True, exist_ok=True)
    w, h, fps = 640, 360, 30
    rng = random.Random(20261126)
    palette = [
        (245, 45, 45),
        (30, 220, 70),
        (40, 120, 250),
        (250, 220, 30),
        (235, 50, 225),
        (25, 225, 230),
        (240, 240, 240),
        (18, 22, 30),
    ]
    cmd = [
        "ffmpeg",
        "-y",
        "-v",
        "error",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgb24",
        "-s",
        f"{w}x{h}",
        "-r",
        str(fps),
        "-i",
        "-",
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-g",
        "15",
        "-movflags",
        "+faststart",
        str(output_path),
    ]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    assert proc.stdin is not None
    top_band = bytes([245, 245, 245]) * (w * 36)
    bot_band = bytes([16, 16, 20]) * (w * 36)
    mid_rows = h - 72
    total_frames = duration_sec * fps
    step_frames = 4
    color_steps = [palette[rng.randrange(len(palette))] for _ in range((total_frames // step_frames) + 2)]
    for idx in range(total_frames):
        col = color_steps[idx // step_frames]
        mid_band = bytes(col) * (w * mid_rows)
        proc.stdin.write(top_band)
        proc.stdin.write(mid_band)
        proc.stdin.write(bot_band)
    proc.stdin.close()
    rc = proc.wait()
    if rc != 0:
        raise RuntimeError(f"ffmpeg pattern generation failed with exit code {rc}")


def probe_video_dimensions(video_path: Path) -> tuple[int, int]:
    out = subprocess.check_output(
        [
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_entries",
            "stream=width,height",
            "-of",
            "csv=p=0:s=x",
            str(video_path),
        ],
        text=True,
    ).strip()
    w, h = out.split("x")
    return int(w), int(h)


def extract_roi_luma_series(
    video_path: Path,
    roi: tuple[float, float, float, float],
    width: int,
    height: int,
) -> list[float]:
    rx, ry, rw, rh = roi
    x = max(0, int(width * rx))
    y = max(0, int(height * ry))
    w = max(4, int(width * rw))
    h = max(4, int(height * rh))
    cmd = [
        "ffmpeg",
        "-v",
        "error",
        "-i",
        str(video_path),
        "-vf",
        f"crop={w}:{h}:{x}:{y},scale=16:16:flags=area",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgb24",
        "-",
    ]
    raw = subprocess.check_output(cmd)
    frame_bytes = 16 * 16 * 3
    frame_count = len(raw) // frame_bytes
    series: list[float] = []
    for i in range(frame_count):
        chunk = raw[i * frame_bytes : (i + 1) * frame_bytes]
        total = 0.0
        for p in range(0, frame_bytes, 3):
            total += 0.299 * chunk[p] + 0.587 * chunk[p + 1] + 0.114 * chunk[p + 2]
        series.append(total / (16 * 16))
    return series


def pearson(xs: list[float], ys: list[float]) -> float:
    n = min(len(xs), len(ys))
    if n < 5:
        return 0.0
    mx = sum(xs[:n]) / n
    my = sum(ys[:n]) / n
    num = sum((xs[i] - mx) * (ys[i] - my) for i in range(n))
    dx = math.sqrt(sum((xs[i] - mx) ** 2 for i in range(n)))
    dy = math.sqrt(sum((ys[i] - my) ** 2 for i in range(n)))
    if dx < 1e-6 or dy < 1e-6:
        return 0.0
    return num / (dx * dy)


def measure_lag(
    video_path: Path,
    screen_roi: tuple[float, float, float, float] = (0.35, 0.40, 0.30, 0.16),
    floor_roi: tuple[float, float, float, float] = (0.35, 0.78, 0.30, 0.16),
    max_lag: int = 4,
) -> dict:
    w, h = probe_video_dimensions(video_path)
    screen = extract_roi_luma_series(video_path, screen_roi, w, h)
    floor = extract_roi_luma_series(video_path, floor_roi, w, h)
    n = min(len(screen), len(floor))
    screen = screen[:n]
    floor = floor[:n]
    correlations: dict[str, float] = {}
    best_lag = 0
    best_r = -2.0
    for lag in range(-max_lag, max_lag + 1):
        if lag < 0:
            xs = screen[-lag:]
            ys = floor[: len(floor) + lag]
        elif lag > 0:
            xs = screen[: len(screen) - lag]
            ys = floor[lag:]
        else:
            xs = screen
            ys = floor
        r = pearson(xs, ys)
        correlations[str(lag)] = round(r, 5)
        if r > best_r:
            best_r = r
            best_lag = lag
    return {
        "video": str(video_path),
        "dimensions": f"{w}x{h}",
        "sampled_frames": n,
        "best_lag_frames": best_lag,
        "lag_zero_correlation": correlations.get("0", 0.0),
        "correlations": correlations,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify zero-lag frame sync between screen and reflection ROI")
    parser.add_argument("--generate-pattern", type=Path, help="Generate deterministic flash-color pattern MP4")
    parser.add_argument("--duration", type=int, default=10)
    parser.add_argument("--video", type=Path, help="Recorded video to analyze")
    parser.add_argument("--out-json", type=Path, help="Write JSON report here")
    parser.add_argument("--min-r", type=float, default=0.75)
    args = parser.parse_args()

    if args.generate_pattern:
        generate_flash_pattern_video(args.generate_pattern, args.duration)
        print(f"GENERATED {args.generate_pattern}")
        return 0

    if not args.video:
        parser.error("Provide --video or --generate-pattern")
    result = measure_lag(args.video)
    text = json.dumps(result, indent=2)
    print(text)
    if args.out_json:
        args.out_json.parent.mkdir(parents=True, exist_ok=True)
        args.out_json.write_text(text + "\n", encoding="utf-8")
    ok = result["best_lag_frames"] == 0 and result["lag_zero_correlation"] >= args.min_r
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
