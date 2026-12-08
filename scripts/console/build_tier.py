from __future__ import annotations

import json
import subprocess
import sys
import time
import zipfile
from pathlib import Path
from typing import Any

from report import EXIT_OK, EXIT_TERMINAL, write_json
import transport

FORBIDDEN_RELEASE_DEX_TOKENS = (
    b"DebugProbeServer",
    b"DebugCommandReceiver",
    b"DebugAudioPcmMeter",
    b"DebugTransitionTraceRing",
)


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


def run_build(root: Path, as_json: bool = False) -> tuple[int, dict[str, Any]]:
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
        ok, ms, out = _run_step([str(root / "gradlew"), "assembleDebug", "assembleRelease"], root, env)
        steps.append({"name": "gradle_assemble", "ok": ok, "durationMs": ms, "output": out})
        if not ok:
            failures.append("build:gradle_assemble")

    audit_report: dict[str, Any] = {}
    if not failures:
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
    if not as_json:
        print(f"BUILD verdict={verdict} failures={failures}")
        if audit_report:
            print(f"RELEASE_AUDIT {json.dumps(audit_report)}")
    return (EXIT_OK if not failures else EXIT_TERMINAL), payload


def run_unit(root: Path, as_json: bool = False) -> tuple[int, dict[str, Any]]:
    env = transport.toolchain_env()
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

    for name, cmd in suites:
        ok, ms, out = _run_step(cmd, root, env)
        steps.append({"name": name, "ok": ok, "durationMs": ms, "output": out})
        if not ok:
            failures.append(f"unit:{name}")
        if not as_json:
            print(f"{'PASS' if ok else 'FAIL'} unit:{name} ({ms} ms)")
            if not ok:
                print(out, file=sys.stderr)

    verdict = "passed" if not failures else "failed"
    payload = {"tier": "unit", "verdict": verdict, "failures": failures, "steps": steps}
    write_json(root / "TestEvidence/console/tiers/unit.json", payload)
    return (EXIT_OK if not failures else EXIT_TERMINAL), payload
