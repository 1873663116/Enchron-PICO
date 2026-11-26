#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
TOOLCHAIN_ENV = Path(os.environ.get("PICO_TOOLCHAIN_ROOT", "/Volumes/Cortisol/DevSpace/PicoToolchain")) / "env.sh"

STATIC_RULES = (
    "scripts/rules/verify_zero_product_comments.py",
    "scripts/rules/verify_design_tokens.py",
    "scripts/rules/verify_debug_boundary.py",
    "scripts/rules/verify_network_security_config.py",
    "scripts/rules/verify_no_private_literals.py",
    "scripts/rules/verify_localization_coverage.py",
)

DEBUG_PACKAGE = "com.xiongzhipeng.enchron.debug"
PROBE_PORT = 18765


def with_toolchain_env() -> dict[str, str]:
    env = os.environ.copy()
    if TOOLCHAIN_ENV.exists():
        cmd = f'source "{TOOLCHAIN_ENV}" >/dev/null 2>&1 && env -0'
        out = subprocess.check_output(["bash", "-c", cmd])
        for entry in out.split(b"\x00"):
            if b"=" in entry:
                k, v = entry.split(b"=", 1)
                env[k.decode("utf-8", "ignore")] = v.decode("utf-8", "ignore")
    return env


def run_step(cmd: list[str], env: dict[str, str] | None = None) -> tuple[bool, str]:
    proc = subprocess.run(cmd, cwd=REPO_ROOT, env=env)
    return proc.returncode == 0, ""


def tier_static() -> tuple[bool, list[str]]:
    failures: list[str] = []
    for rule in STATIC_RULES:
        ok, _ = run_step([sys.executable, str(REPO_ROOT / rule)])
        if not ok:
            failures.append(f"static:{Path(rule).stem}")
    return not failures, failures


def tier_build() -> tuple[bool, list[str]]:
    env = with_toolchain_env()
    failures: list[str] = []
    prebuilt = REPO_ROOT / "core/native-media/prebuilt/arm64-v8a/lib/libavformat.a"
    if not prebuilt.exists():
        ok, _ = run_step(["bash", str(REPO_ROOT / "scripts/ndk/build_all_arm64.sh")], env=env)
        if not ok:
            failures.append("build:ndk_arm64")
            return False, failures
    ok, _ = run_step([str(REPO_ROOT / "gradlew"), "assembleDebug", "assembleRelease"], env=env)
    if not ok:
        failures.append("build:gradle_assemble")
    return not failures, failures


def tier_unit() -> tuple[bool, list[str]]:
    env = with_toolchain_env()
    failures: list[str] = []
    ok_rules, _ = run_step([sys.executable, str(REPO_ROOT / "scripts/rules/test_rules_selftest.py"), "-v"], env=env)
    if not ok_rules:
        failures.append("unit:rules_selftest")
    ok_gradle, _ = run_step([str(REPO_ROOT / "gradlew"), "test", "testDebugUnitTest"], env=env)
    if not ok_gradle:
        failures.append("unit:gradle_jvm")
    ok_tla, _ = run_step(["bash", str(REPO_ROOT / "formal/run_all.sh")], env=env)
    if not ok_tla:
        failures.append("unit:tla_models")
    return not failures, failures


def fetch_probe(env: dict[str, str], verb: str = "ping") -> dict:
    subprocess.run(["adb", "forward", f"tcp:{PROBE_PORT}", f"tcp:{PROBE_PORT}"], env=env, check=True)
    url = f"http://127.0.0.1:{PROBE_PORT}/command?verb={verb}"
    with urllib.request.urlopen(url, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def tier_e2e() -> tuple[bool, list[str]]:
    env = with_toolchain_env()
    failures: list[str] = []
    devices = subprocess.check_output(["adb", "devices"], env=env, text=True)
    if "\tdevice" not in devices:
        print("FAIL e2e: no running PICO emulator or device connected via adb", file=sys.stderr)
        return False, ["e2e:no_device"]
    apk = REPO_ROOT / "app/build/outputs/apk/debug/app-debug.apk"
    if not apk.exists():
        print("FAIL e2e: debug APK not built; run tier build first", file=sys.stderr)
        return False, ["e2e:missing_apk"]
    ok_inst, _ = run_step(["adb", "install", "-r", str(apk)], env=env)
    if not ok_inst:
        return False, ["e2e:install"]
    ok_launch, _ = run_step(["pico-cli", "app", "launch", DEBUG_PACKAGE], env=env)
    if not ok_launch:
        run_step(["adb", "shell", "am", "start", "-n", f"{DEBUG_PACKAGE}/com.xiongzhipeng.enchron.MainWindowActivity"], env=env)
    import time
    snapshot = None
    last_err = None
    for _ in range(12):
        time.sleep(1.5)
        try:
            snapshot = fetch_probe(env, "resetState")
            break
        except Exception as exc:
            last_err = exc
    if snapshot is None:
        print(f"FAIL e2e: debug probe unreachable: {last_err}", file=sys.stderr)
        failures.append("e2e:debug_probe")
    else:
        print(json.dumps(snapshot, indent=2, ensure_ascii=False))
        libs = snapshot.get("nativeLibraries", {})
        if not libs.get("loaded") or not libs.get("libsmb2Ready") or not libs.get("moonlightCoreReady"):
            failures.append("e2e:native_libraries_probe")
    return not failures, failures


def load_known_failures() -> set[str]:
    path = REPO_ROOT / "config/console/known-failures.md"
    if not path.exists():
        return set()
    known: set[str] = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("|") and not line.startswith("| Signature") and not line.startswith("| :---"):
            cols = [c.strip().strip("`") for c in line.strip("|").split("|")]
            if cols and cols[0]:
                known.add(cols[0])
    return known


def load_overrides() -> set[str]:
    override_dir = REPO_ROOT / "config/console/merge-overrides"
    if not override_dir.exists():
        return set()
    approved: set[str] = set()
    for p in override_dir.glob("*.json"):
        data = json.loads(p.read_text(encoding="utf-8"))
        sig = data.get("signature")
        if sig and data.get("approvedBy"):
            approved.add(sig)
    return approved


def merge_check() -> int:
    all_failures: list[str] = []
    for fn in (tier_static, tier_build, tier_unit):
        ok, fails = fn()
        if not ok:
            all_failures.extend(fails)
    known = load_known_failures()
    overrides = load_overrides()

    if not all_failures:
        state = "green"
        code = 0
    elif all(f in known for f in all_failures):
        state = "yellow"
        code = 0
    elif all(f in known or f in overrides for f in all_failures):
        state = "override"
        code = 0
    else:
        state = "red"
        code = 1

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out_dir = REPO_ROOT / "TestEvidence/console/merges" / stamp
    out_dir.mkdir(parents=True, exist_ok=True)
    summary = {"timestamp": stamp, "state": state, "failures": all_failures}
    (out_dir / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(f"MERGE_GATE state={state} failures={all_failures}")
    return code


def main() -> int:
    parser = argparse.ArgumentParser(prog="pico-console")
    sub = parser.add_subparsers(dest="cmd", required=True)

    t = sub.add_parser("tier")
    t.add_argument("name", choices=["static", "build", "unit", "e2e"])

    m = sub.add_parser("merge")
    m.add_argument("action", choices=["check"])

    p = sub.add_parser("probe")
    p.add_argument("--verb", default="ping")

    args = parser.parse_args()
    if args.cmd == "tier":
        fn = {"static": tier_static, "build": tier_build, "unit": tier_unit, "e2e": tier_e2e}[args.name]
        ok, _ = fn()
        return 0 if ok else 1
    if args.cmd == "merge":
        return merge_check()
    if args.cmd == "probe":
        env = with_toolchain_env()
        print(json.dumps(fetch_probe(env, args.verb), indent=2, ensure_ascii=False))
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
