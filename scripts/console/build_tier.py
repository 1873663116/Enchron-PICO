from __future__ import annotations

import concurrent.futures
import json
import os
import subprocess
import sys
import time
import zipfile
from pathlib import Path
from typing import Any

from report import EXIT_OK, EXIT_TERMINAL, write_json
import static_tier
import transport

FORBIDDEN_RELEASE_DEX_TOKENS = (
    b"DebugProbeServer",
    b"DebugCommandReceiver",
    b"DebugAudioPcmMeter",
    b"DebugTransitionTraceRing",
)

BUILD_INPUT_PATHS = (
    "app",
    "core",
    "feature",
    "scene",
    "gradle",
    "build.gradle.kts",
    "settings.gradle.kts",
    "gradle.properties",
    "scripts/rules",
    "scripts/ndk",
    "scripts/scenes",
    "config/localization_manifest.json",
)

UNIT_INPUT_PATHS: dict[str, tuple[tuple[str, ...], bool]] = {
    "rules_selftest": (("app/src", "core", "feature", "scene", "scripts/rules", "config"), False),
    "rules_tests": (("scripts", "config", "regression", "docs/EXECUTION_PLAN.md", ".pico", "app/src", "core", "feature", "scene"), False),
    "console_tests": (("scripts/console", "scripts/services", "scripts/rules", "config", "regression", ".pico"), True),
    "native_host_c": (("core/native-media/src/main/cpp", "core/native-media/host-tests"), False),
    "gradle_jvm": (("app", "core", "feature", "scene", "gradle", "build.gradle.kts", "settings.gradle.kts", "gradle.properties"), False),
    "upstream_oracle_junit": (
        (
            "config/upstream",
            "scripts/rules/verify_upstream_domain_oracle.py",
            "scripts/console/upstream_extract_tests.py",
            "scripts/console/upstream_common.py",
            "core/native-media/host-tests/test_native_media_host.c",
            "app",
            "core",
            "feature",
            "scene",
        ),
        False,
    ),
    "tla_models": (("formal",), False),
}


def _file_stat_sig(path: Path) -> str:
    if not path.is_file():
        return "missing"
    st = path.stat()
    return f"{st.st_mtime_ns}:{st.st_size}"


def _read_cache(path: Path) -> dict[str, Any]:
    if not path.is_file():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def audit_release_apk(apk_path: Path) -> tuple[bool, dict[str, Any]]:
    if not apk_path.is_file():
        return False, {"error": "release APK missing", "path": str(apk_path)}
    with zipfile.ZipFile(apk_path) as zf:
        names = zf.namelist()
        dex_bytes = b"".join(zf.read(n) for n in names if n.endswith(".dex"))
        found_debug = [tok.decode("ascii") for tok in FORBIDDEN_RELEASE_DEX_TOKENS if tok in dex_bytes]
        has_native_so = "lib/arm64-v8a/libenchron_native.so" in names
        has_quiet_room = "assets/quiet-room.bundle" in names
        has_tidal = "assets/tidal.bundle" in names
    report = {
        "releaseApkHasDebugProbe": bool(found_debug),
        "foundDebugTokens": found_debug,
        "releaseApkHasNativeSo": has_native_so,
        "releaseApkHasQuietRoomBundle": has_quiet_room,
        "releaseApkHasTidalBundle": has_tidal,
        "releaseApkSizeBytes": apk_path.stat().st_size,
    }
    ok = (not found_debug) and has_native_so and has_quiet_room and has_tidal
    return ok, report


def _run_step(cmd: list[str], cwd: Path, env: dict[str, str]) -> tuple[bool, int, str]:
    t0 = time.monotonic()
    proc = subprocess.run(cmd, cwd=cwd, env=env, capture_output=True, text=True, check=False)
    ms = int((time.monotonic() - t0) * 1000)
    tail = (proc.stdout + "\n" + proc.stderr).strip()[-1200:]
    return proc.returncode == 0, ms, tail


def run_build(
    root: Path,
    as_json: bool = False,
    use_cache: bool = False,
    debug_only: bool = False,
) -> tuple[int, dict[str, Any]]:
    cache_file = root / ".scratch/console" / ("build-debug-cache.json" if debug_only else "build-cache.json")
    dbg_apk = root / "app/build/outputs/apk/debug/app-debug.apk"
    rel_apk = root / "app/build/outputs/apk/release/app-release-unsigned.apk"
    if not rel_apk.exists():
        rel_apk = root / "app/build/outputs/apk/release/app-release.apk"

    fp = static_tier.fingerprint_paths(root, BUILD_INPUT_PATHS) if use_cache else ""
    if use_cache and fp:
        cached = _read_cache(cache_file)
        apks_ready = dbg_apk.is_file() and (debug_only or rel_apk.is_file())
        if (
            apks_ready
            and cached.get("fingerprint") == fp
            and cached.get("verdict") == "passed"
            and cached.get("debugApkSig") == _file_stat_sig(dbg_apk)
            and (debug_only or cached.get("releaseApkSig") == _file_stat_sig(rel_apk))
        ):
            audit_report = cached.get("releaseAudit", {})
            payload = {
                "tier": "build",
                "verdict": "passed",
                "cached": True,
                "fingerprint": fp,
                "failures": [],
                "steps": [{"name": "gradle_assemble", "ok": True, "durationMs": 0, "cached": True}],
                "releaseAudit": audit_report,
            }
            write_json(root / "TestEvidence/console/tiers/build.json", payload)
            if not as_json:
                print("BUILD verdict=passed failures=[] (cached)")
                if audit_report:
                    print(f"RELEASE_AUDIT {json.dumps(audit_report)}")
            return EXIT_OK, payload

    env = transport.toolchain_env()
    steps: list[dict[str, Any]] = []
    failures: list[str] = []

    prebuilt = root / "core/native-media/prebuilt/arm64-v8a/lib/libavformat.a"
    if not prebuilt.exists():
        ok, ms, out = _run_step(["bash", str(root / "scripts/ndk/build_all_arm64.sh")], root, env)
        steps.append({"name": "ndk_arm64", "ok": ok, "durationMs": ms, "output": out})
        if not ok:
            failures.append("build:ndk_arm64")

    qr_bundle = root / "scene/quiet-room/src/main/assets/quiet-room.bundle"
    td_bundle = root / "scene/tidal/src/main/assets/tidal.bundle"
    if not failures and (not qr_bundle.exists() or not td_bundle.exists()):
        ok, ms, out = _run_step(["bash", str(root / "scripts/scenes/pack_all_scenes.sh")], root, env)
        steps.append({"name": "spatial_bundles", "ok": ok, "durationMs": ms, "output": out})
        if not ok:
            failures.append("build:spatial_bundles")

    if not failures:
        gradle_tasks = [":app:assembleDebug"] if debug_only else [":app:assembleDebug", ":app:assembleRelease"]
        ok, ms, out = _run_step([str(root / "gradlew"), *gradle_tasks], root, env)
        steps.append({"name": "gradle_assemble", "ok": ok, "durationMs": ms, "output": out})
        if not ok:
            failures.append("build:gradle_assemble")

    audit_report: dict[str, Any] = {}
    if not failures and not debug_only:
        rel_apk = root / "app/build/outputs/apk/release/app-release-unsigned.apk"
        if not rel_apk.exists():
            rel_apk = root / "app/build/outputs/apk/release/app-release.apk"
        audit_ok, audit_report = audit_release_apk(rel_apk)
        steps.append({"name": "release_apk_audit", "ok": audit_ok, "report": audit_report})
        if not audit_ok:
            failures.append("build:release_apk_audit")

    verdict = "passed" if not failures else "failed"
    payload = {"tier": "build", "verdict": verdict, "failures": failures, "steps": steps, "releaseAudit": audit_report}
    write_json(root / "TestEvidence/console/tiers/build.json", payload)
    if use_cache and fp and not failures:
        write_json(
            cache_file,
            {
                "fingerprint": fp,
                "verdict": "passed",
                "debugApkSig": _file_stat_sig(dbg_apk),
                "releaseApkSig": "" if debug_only else _file_stat_sig(rel_apk),
                "releaseAudit": audit_report,
            },
        )
    if not as_json:
        print(f"BUILD verdict={verdict} failures={failures}")
        if audit_report:
            print(f"RELEASE_AUDIT {json.dumps(audit_report)}")
    return (EXIT_OK if not failures else EXIT_TERMINAL), payload


def run_unit(root: Path, as_json: bool = False, use_cache: bool = False) -> tuple[int, dict[str, Any]]:
    steps: list[dict[str, Any]] = []
    failures: list[str] = []

    suites: list[tuple[str, list[str]]] = [
        ("rules_selftest", [sys.executable, str(root / "scripts/rules/test_rules_selftest.py"), "-v"]),
        ("rules_tests", [sys.executable, "-m", "unittest", "discover", "-s", str(root / "scripts/rules/tests"), "-p", "test_*.py"]),
    ]
    console_tests = root / "scripts/console/tests"
    if console_tests.is_dir() and any(console_tests.glob("test_*.py")):
        suites.append(
            ("console_tests", [sys.executable, "-m", "unittest", "discover", "-s", str(console_tests), "-p", "test_*.py"])
        )
    host_c = root / "core/native-media/host-tests/run_host_tests.sh"
    if host_c.is_file():
        suites.append(("native_host_c", ["bash", str(host_c)]))
    suites.append(("gradle_jvm", [str(root / "gradlew"), "test", "testDebugUnitTest"]))
    oracle_rule = root / "scripts/rules/verify_upstream_domain_oracle.py"
    if oracle_rule.is_file() and (root / "config/upstream/test-oracle").is_dir():
        suites.append(("upstream_oracle_junit", [sys.executable, str(oracle_rule), "--require-junit"]))
    suites.append(("tla_models", ["bash", str(root / "formal/run_all.sh")]))

    ordered_names = [name for name, _ in suites]
    suite_map = dict(suites)
    cache_file = root / ".scratch/console/unit-cache.json"
    cached_entries: dict[str, Any] = _read_cache(cache_file).get("suites", {}) if use_cache else {}

    suite_fps: dict[str, str] = {}
    results: dict[str, tuple[bool, int, str, bool]] = {}
    if use_cache:
        host_junit = root / ".scratch/native-host-tests/junit.xml"
        for name in ordered_names:
            spec = UNIT_INPUT_PATHS.get(name)
            if spec is None:
                continue
            rel_paths, inc_head = spec
            fp = static_tier.fingerprint_paths(root, rel_paths, include_git_head=inc_head)
            suite_fps[name] = fp
            entry = cached_entries.get(name)
            extra_ok = True
            if name == "native_host_c" and not host_junit.is_file():
                extra_ok = False
            if (
                extra_ok
                and isinstance(entry, dict)
                and entry.get("ok") is True
                and entry.get("fingerprint") == fp
            ):
                results[name] = (True, 0, "", True)
        if "upstream_oracle_junit" in results and (
            ("gradle_jvm" in suite_map and "gradle_jvm" not in results)
            or ("native_host_c" in suite_map and "native_host_c" not in results)
        ):
            results.pop("upstream_oracle_junit", None)

    to_run = [name for name in ordered_names if name not in results]
    if to_run:
        env = transport.toolchain_env()
        has_oracle = "upstream_oracle_junit" in to_run
        junit_producers = [n for n in ("gradle_jvm", "native_host_c") if n in to_run]
        phase1 = [name for name in to_run if name != "upstream_oracle_junit"]
        max_workers = min(len(phase1) + (1 if has_oracle else 0), max(4, os.cpu_count() or 4))
        with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as pool:
            futs: dict[str, concurrent.futures.Future[tuple[bool, int, str]]] = {
                name: pool.submit(_run_step, suite_map[name], root, env)
                for name in phase1
            }
            oracle_fut: concurrent.futures.Future[tuple[bool, int, str]] | None = None
            if has_oracle:
                for prod in junit_producers:
                    ok, ms, out = futs[prod].result()
                    results[prod] = (ok, ms, out, False)
                oracle_fut = pool.submit(_run_step, suite_map["upstream_oracle_junit"], root, env)
            for name in phase1:
                if name not in results:
                    ok, ms, out = futs[name].result()
                    results[name] = (ok, ms, out, False)
            if oracle_fut is not None:
                ok, ms, out = oracle_fut.result()
                results["upstream_oracle_junit"] = (ok, ms, out, False)

    updated_cache = dict(cached_entries)
    for name in ordered_names:
        ok, ms, out, is_cached = results[name]
        step_doc: dict[str, Any] = {"name": name, "ok": ok, "durationMs": ms, "output": out}
        if is_cached:
            step_doc["cached"] = True
        steps.append(step_doc)
        if ok and name in suite_fps:
            updated_cache[name] = {"ok": True, "fingerprint": suite_fps[name]}
        elif not ok:
            updated_cache.pop(name, None)
            failures.append(f"unit:{name}")
        if not as_json:
            suffix = ", cached" if is_cached else ""
            print(f"{'PASS' if ok else 'FAIL'} unit:{name} ({ms} ms{suffix})")
            if not ok:
                print(out, file=sys.stderr)

    if use_cache:
        write_json(cache_file, {"suites": updated_cache})

    verdict = "passed" if not failures else "failed"
    payload = {"tier": "unit", "verdict": verdict, "failures": failures, "steps": steps}
    write_json(root / "TestEvidence/console/tiers/unit.json", payload)
    return (EXIT_OK if not failures else EXIT_TERMINAL), payload
