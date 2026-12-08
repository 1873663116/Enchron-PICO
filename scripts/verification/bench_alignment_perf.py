#!/usr/bin/env python3
from __future__ import annotations

import argparse
import contextlib
import io
import json
import statistics
import sys
import time
from pathlib import Path
from typing import Any, Callable

REPO_ROOT = Path(__file__).resolve().parents[2]
for extra in (REPO_ROOT / "scripts/console", REPO_ROOT / "scripts/rules"):
    if str(extra) not in sys.path:
        sys.path.insert(0, str(extra))

import static_tier
import verify_design_tokens
import verify_gaze_hover_only
import verify_glass_usage
import verify_guard_selftests
import verify_zero_product_comments


def _measure(
    name: str,
    fn: Callable[[], int],
    samples: int,
    warmup: int = 1,
) -> dict[str, Any]:
    for _ in range(warmup):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            fn()
    timings: list[float] = []
    errors = 0
    for _ in range(samples):
        t0 = time.perf_counter()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            rc = fn()
        dt_ms = (time.perf_counter() - t0) * 1000.0
        if rc != 0:
            errors += 1
        timings.append(dt_ms)
    return {
        "name": name,
        "samples": samples,
        "errors": errors,
        "medianMs": round(statistics.median(timings), 2),
        "minMs": round(min(timings), 2),
        "maxMs": round(max(timings), 2),
        "rawMs": [round(v, 2) for v in timings],
    }


def run_benchmark(samples: int = 5, warmup: int = 1) -> dict[str, Any]:
    def run_static_full() -> int:
        code, _ = static_tier.run_static(REPO_ROOT, code_only=False, gate=False, as_json=True)
        return code

    def run_static_code_only() -> int:
        code, _ = static_tier.run_static(REPO_ROOT, code_only=True, gate=False, as_json=True)
        return code

    def run_guard_selftests_fn() -> int:
        ok, _, _ = verify_guard_selftests.run_selftests(REPO_ROOT)
        return 0 if ok else 1

    results = [
        _measure("static-tier-full", run_static_full, samples=samples, warmup=warmup),
        _measure("static-tier-code-only", run_static_code_only, samples=samples, warmup=warmup),
        _measure("guard-selftests", run_guard_selftests_fn, samples=samples, warmup=warmup),
        _measure("zero-product-comments-inproc", verify_zero_product_comments.main, samples=samples, warmup=warmup),
        _measure("design-tokens-inproc", verify_design_tokens.main, samples=samples, warmup=warmup),
        _measure("gaze-hover-only-inproc", verify_gaze_hover_only.main, samples=samples, warmup=warmup),
        _measure("glass-usage-inproc", lambda: verify_glass_usage.main([]), samples=samples, warmup=warmup),
    ]
    return {
        "schema": "enchron-pico.alignment-perf-bench@1",
        "samples": samples,
        "warmup": warmup,
        "results": results,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Benchmark Enchron-PICO static verification infrastructure.")
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=1)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    report = run_benchmark(samples=args.samples, warmup=args.warmup)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        for row in report["results"]:
            print(
                f"{row['name']:30s} n={row['samples']} errors={row['errors']} "
                f"median={row['medianMs']:7.2f}ms range={row['minMs']:.2f}..{row['maxMs']:.2f}ms"
            )
    return 0 if all(r["errors"] == 0 for r in report["results"]) else 1


if __name__ == "__main__":
    raise SystemExit(main())
