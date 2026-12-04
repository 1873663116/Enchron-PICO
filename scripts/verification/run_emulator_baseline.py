#!/usr/bin/env python3
from __future__ import annotations

import argparse
import datetime
import json
import shutil
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
for _p in (CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import compile as console_compile
import engine
import machine
from report import EXIT_OK, EXIT_TERMINAL, report_payload, write_json

CONTROL_CASES: tuple[tuple[str, str, str], ...] = (
    ("control-sdr-playback-and-srt", "sdr-srt", "playback-audio-srt"),
    ("control-webdav-healthy-source", "healthy", "remote-source-healthy"),
    ("control-viewing-state-and-transition-trace", "viewing-and-trace", "viewing-state"),
    ("catalog-local-media-lifecycle-clean-start-position-zero", "default", "catalog-clean-start"),
)

CANARY_CASES: tuple[tuple[str, str, str, str, str], ...] = (
    (
        "canary-picture-vr180-projection",
        "vr180",
        "picture-interpretation",
        "scenario:projection-and-stereo:panorama-coverage-angle",
        "VR180 180_3D.mp4 auto-projection reports RECTANGULAR/MONO instead of EQUIRECTANGULAR_180",
    ),
    (
        "canary-picture-360-projection",
        "pano360",
        "picture-interpretation",
        "scenario:projection-and-stereo:panorama-coverage-angle",
        "360.mp4 auto-projection reports RECTANGULAR/MONO instead of EQUIRECTANGULAR_360",
    ),
    (
        "canary-remote-webdav-404-surface",
        "http-404",
        "remote-source-and-issue-surface",
        "scenario:issue-surface-behavior:source-failure-guidance-matrix",
        "addWebDavSource swallows HTTP 404 PROPFIND and returns ok=true with empty entries and blank activeIssueCode",
    ),
    (
        "canary-track-embedded-ass-subtitle",
        "ass-render",
        "track-selection-and-subtitles",
        "scenario:local-media-lifecycle:subtitle-switch-and-off",
        "Embedded ASS subtitle track stays PRODUCED_NOTHING with activeSubtitleChangeId=0 while video frames decode",
    ),
)


def _run_case(root: Path, profile, unit_id: str, case_key: str) -> dict[str, Any]:
    plan, errors, unit = console_compile.compile_unit(root, unit_id, "e2e", profile)
    if errors or plan is None or unit is None:
        return {
            "unit": unit_id,
            "case": case_key,
            "verdict": "compile-error",
            "exitCode": EXIT_TERMINAL,
            "errors": errors,
        }
    plan, err = console_compile.case_plan(plan, unit, case_key)
    if err or plan is None:
        return {
            "unit": unit_id,
            "case": case_key,
            "verdict": "case-error",
            "exitCode": EXIT_TERMINAL,
            "error": err,
        }
    report = engine.execute_plan(root, plan)
    payload = report_payload(report)
    payload["case"] = case_key
    payload["reproCommand"] = f"python3 scripts/pico_console.py run {unit_id} --case {case_key} --tier e2e"
    return payload


def _pack_canary_bundle(root: Path, canary_id: str, subsystem: str, scenario: str, description: str, result: dict[str, Any]) -> str:
    bundle_dir = root / "TestEvidence/console/canaries" / canary_id
    if bundle_dir.exists():
        shutil.rmtree(bundle_dir)
    ev_rel = result.get("evidenceDir", "")
    ev_src = root / ev_rel if ev_rel else None
    if ev_src and ev_src.is_dir():
        shutil.copytree(ev_src, bundle_dir)
    else:
        bundle_dir.mkdir(parents=True, exist_ok=True)
    repro_cmd = result.get("reproCommand", "")
    (bundle_dir / "repro.txt").write_text(repro_cmd + "\n", encoding="utf-8")
    failed_steps = [s for s in result.get("steps", []) if not s.get("ok")]
    summary = {
        "canaryId": canary_id,
        "subsystem": subsystem,
        "alignedScenario": scenario,
        "description": description,
        "verdict": result.get("verdict"),
        "exitCode": result.get("exitCode"),
        "reproCommand": repro_cmd,
        "failedSteps": failed_steps,
        "frames": sorted(p.relative_to(bundle_dir).as_posix() for p in (bundle_dir / "frames").glob("*.png"))
        if (bundle_dir / "frames").is_dir()
        else [],
        "sourceEvidenceDir": ev_rel,
    }
    write_json(bundle_dir / "canary-summary.json", summary)
    return bundle_dir.relative_to(root).as_posix()


def run_baseline(root: Path, include_canaries: bool = True, as_json: bool = False) -> tuple[int, dict[str, Any]]:
    profile = machine.probe(root)
    if not profile.has("emulator"):
        payload = {"tier": "e2e", "verdict": "capability-missing", "error": "no online emulator"}
        if not as_json:
            print("FAIL e2e baseline: no online emulator", file=sys.stderr)
        return 4, payload

    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    controls: list[dict[str, Any]] = []
    for unit_id, case_key, label in CONTROL_CASES:
        res = _run_case(root, profile, unit_id, case_key)
        res["label"] = label
        controls.append(res)
        if not as_json:
            print(f"[control] {unit_id}#{case_key}: verdict={res.get('verdict')} exit={res.get('exitCode')}")

    canaries: list[dict[str, Any]] = []
    if include_canaries:
        for unit_id, case_key, subsystem, scenario, desc in CANARY_CASES:
            res = _run_case(root, profile, unit_id, case_key)
            bundle_rel = _pack_canary_bundle(root, unit_id, subsystem, scenario, desc, res)
            res["subsystem"] = subsystem
            res["alignedScenario"] = scenario
            res["description"] = desc
            res["canaryBundle"] = bundle_rel
            canaries.append(res)
            if not as_json:
                print(
                    f"[canary]  {unit_id}#{case_key} ({subsystem}): verdict={res.get('verdict')} "
                    f"exit={res.get('exitCode')} bundle={bundle_rel}"
                )

    controls_ok = all(c.get("exitCode") == EXIT_OK for c in controls)
    canaries_reproduced = [c for c in canaries if c.get("exitCode") == EXIT_TERMINAL and c.get("verdict") == "failed"]
    distinct_subsystems = sorted({c["subsystem"] for c in canaries_reproduced})

    skipped_path = root / "config/console/skipped-scenarios.json"
    skipped = json.loads(skipped_path.read_text(encoding="utf-8")).get("skipped", []) if skipped_path.is_file() else []

    verified_ids = [
        "scenario:local-media-lifecycle:clean-start-position-zero",
        "scenario:local-media-lifecycle:clean-flat-playback-main-gate",
        "scenario:viewing-state-and-storage:exit-saves-position",
        "scenario:webdav-source-lifecycle:webdav-browse-and-open",
    ]
    if controls_ok:
        (root / "config/console/verified-scenarios.json").write_text(
            json.dumps(sorted(set(verified_ids)), indent=2) + "\n",
            encoding="utf-8",
        )

    payload: dict[str, Any] = {
        "schema": "enchron-pico.e2e-baseline@1",
        "tier": "e2e",
        "startedAt": started,
        "finishedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "target": profile.target,
        "verdict": "passed" if controls_ok else "failed",
        "controlsTotal": len(controls),
        "controlsPassed": sum(1 for c in controls if c.get("exitCode") == EXIT_OK),
        "controls": controls,
        "canariesTotal": len(canaries),
        "canariesReproducedProductFailure": len(canaries_reproduced),
        "canarySubsystems": distinct_subsystems,
        "canaries": canaries,
        "skippedScenarios": skipped,
    }
    write_json(root / "TestEvidence/console/tiers/e2e.json", payload)
    exit_code = EXIT_OK if controls_ok else EXIT_TERMINAL
    return exit_code, payload


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="run_emulator_baseline")
    parser.add_argument("--root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--controls-only", action="store_true")
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)
    code, payload = run_baseline(args.root.resolve(), include_canaries=not args.controls_only, as_json=args.as_json)
    if args.as_json:
        print(json.dumps(payload, indent=2, ensure_ascii=False))
    return code


if __name__ == "__main__":
    raise SystemExit(main())
