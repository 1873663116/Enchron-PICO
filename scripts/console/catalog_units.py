#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
FRONTMATTER_RE = re.compile(r"^---\n(.*?)\n---", re.S)


def _load_fm(path: Path) -> dict[str, Any]:
    m = FRONTMATTER_RE.match(path.read_text(encoding="utf-8"))
    if not m:
        raise ValueError(f"missing JSON front matter in {path}")
    return json.loads(m.group(1))


def _translate_op_call(call: dict[str, Any]) -> dict[str, Any]:
    op = str(call.get("operation", ""))
    args = dict(call.get("arguments", {}))
    if op == "operation:harness.ensure-session@1":
        return {"verb": "device.session.ensure", "args": {"lane": "simulator"}}
    if op == "operation:harness.reset-product-state@2":
        return {"verb": "device.home", "args": {"clean": True}}
    if op == "operation:app.relaunch@1":
        return {"verb": "app.relaunch", "args": {}}
    if op in ("operation:accessibility.inspect@2", "operation:diagnostics.browse-hierarchy@1"):
        return {"verb": "device.snapshot", "args": {}}
    if op == "operation:accessibility.activate@2":
        return {"verb": "device.command", "args": {"action": "tap", **{k: v for k, v in args.items() if k in ("identifier", "label", "text")}}}
    if op == "operation:accessibility.type@2":
        return {"verb": "device.command", "args": {"action": "typeText", **{k: v for k, v in args.items() if k in ("identifier", "label", "text")}}}
    if op == "operation:evidence.capture-frames@1":
        return {"verb": "device.capture-frames", "args": {"count": int(args.get("count", 2)), "intervalMs": int(args.get("minimumIntervalMillis", 300))}}
    if op == "operation:evidence.capture-audio@2":
        return {"verb": "device.probe", "args": {"probe": "audioOutputProbe"}}
    if op == "operation:media.stage-fixture@2":
        return {"verb": "device.stage-media", "args": {"source": str(args.get("source", "")), "target": str(args.get("target", ""))}}
    if op == "operation:media.open@2":
        raw_path = str(args.get("path") or "")
        if not raw_path:
            fname = str(args.get("fileName") or "")
            if not fname:
                ident = str(args.get("identifier") or "")
                for prefix in ("MediaLibrary-grid-video-", "MediaLibrary-list-video-", "MediaLibrary-"):
                    if ident.startswith(prefix):
                        fname = ident[len(prefix):]
                        break
            raw_path = f"/data/local/tmp/enchron_e2e/{fname}" if fname else "/data/local/tmp/enchron_e2e/sdr-bframe-multiaudio-avsync-30s.mp4"
        return {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": raw_path}}}
    if op == "operation:media.import-staged@2":
        fname = str(args.get("fileName") or args.get("name") or "sdr-bframe-multiaudio-avsync-30s.mp4")
        return {
            "verb": "device.stage-media",
            "args": {
                "source": f"testmedia:TestVectors/Enchron/PlaybackBehavior/{fname}",
                "target": f"/data/local/tmp/enchron_e2e/{fname}",
            },
        }
    if op == "operation:navigation.select-tab@1":
        return {"verb": "device.app-command", "args": {"verb": "selectTab", "arguments": args}}
    if op == "operation:playback.seek@2":
        return {"verb": "device.app-command", "args": {"verb": "seek", "arguments": args}}
    if op == "operation:playback.select-subtitle@1":
        return {"verb": "device.app-command", "args": {"verb": "selectSubtitle", "arguments": args}}
    if op == "operation:playback.wait-position@2":
        return {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.positionUs", "mode": "settle", "timeoutMs": 3000}}
    if op == "operation:playback.await-window-state@1":
        return {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 3000}}
    if op == "operation:presentation.enter-docked-default@1":
        return {"verb": "device.app-command", "args": {"verb": "enterImmersive", "arguments": {"environment": "QUIET_ROOM"}}}
    if op == "operation:presentation.enter-panorama@1":
        return {"verb": "device.app-command", "args": {"verb": "enterImmersive", "arguments": {"environment": "VOID"}}}
    if op == "operation:presentation.exit-spatial@1":
        return {"verb": "device.app-command", "args": {"verb": "exitImmersive", "arguments": {}}}
    if op == "operation:format.apply@2":
        return {"verb": "device.app-command", "args": {"verb": "setPictureFormat", "arguments": args}}
    if op == "operation:storage.clear@1":
        return {"verb": "device.app-command", "args": {"verb": "clearArtwork", "arguments": {}}}
    if op == "operation:transition-trace.arm@1":
        return {"verb": "device.app-command", "args": {"verb": "armTransitionTrace", "arguments": {}}}
    if op == "operation:transition-trace.disarm@1":
        return {"verb": "device.app-command", "args": {"verb": "disarmTransitionTrace", "arguments": {}}}
    if op == "operation:transition-trace.fetch@1":
        return {"verb": "device.probe", "args": {"probe": "transitionTraceFetch"}}
    if op == "operation:diagnostics.playback-state@1":
        return {"verb": "device.probe", "args": {"probe": "playbackProbe"}}
    if op == "operation:diagnostics.surface-probe@1":
        return {"verb": "device.viewing-storage", "args": {}}
    return {"verb": "device.app-command", "args": {"verb": "snapshot", "arguments": {"operation": op}}}


def _write_canary_units(units_dir: Path, features_dir: Path) -> list[str]:
    canaries = [
        (
            "canary-picture-vr180-projection",
            "Canary: VR180 Auto-Projection Detection",
            "scenario:projection-and-stereo:panorama-coverage-angle / promise:picture-interpretation:c04",
            {
                "id": "canary-picture-vr180-projection",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "canary",
                "pace": "scenario",
                "cases": [{"key": "vr180", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.stage-media", "args": {"source": "testmedia:Samples/Spatial/Stereo180/Apple-Streaming-Examples/APMP-180-example.mp4", "target": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/data/local/tmp/enchron_e2e/APMP-180-example.mp4"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 2500}},
                    {"verb": "device.capture-frames", "args": {"count": 1, "intervalMs": 300}},
                    {
                        "verb": "device.probe",
                        "args": {"probe": "playbackProbe"},
                        "expect": {"path": "playback.projectionKind", "equals": "VR180"},
                    },
                ],
                "teardown": [
                    {"verb": "device.app-command", "args": {"verb": "stopPlayback", "arguments": {}}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "canary-remote-webdav-404-surface",
            "Canary: WebDAV HTTP 404 Issue Surface",
            "scenario:issue-surface-behavior:source-failure-guidance-matrix / promise:issue-surface:c02",
            {
                "id": "canary-remote-webdav-404-surface",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "canary",
                "pace": "scenario",
                "cases": [{"key": "http-404", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {
                        "verb": "device.connect-source",
                        "args": {"provider": "webdav", "name": "canary-dav-404", "recipe": "http-404", "expectFailure": True},
                        "expect": {"path": "commandResult.ok", "equals": False},
                    },
                    {"verb": "device.capture-frames", "args": {"count": 1, "intervalMs": 300}},
                    {"verb": "device.probe", "args": {"probe": "playbackProbe"}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "canary-track-embedded-ass-subtitle",
            "Canary: Embedded ASS Subtitle Rendering",
            "scenario:local-media-lifecycle:subtitle-switch-and-off / promise:track-selection:c04",
            {
                "id": "canary-track-embedded-ass-subtitle",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "canary",
                "pace": "scenario",
                "cases": [{"key": "ass-render", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.stage-media", "args": {"source": "builtin:gen-ass-mkv", "target": "/data/local/tmp/enchron_e2e/enchron_gen_ass.mkv"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/data/local/tmp/enchron_e2e/enchron_gen_ass.mkv"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 2500}},
                    {"verb": "device.app-command", "args": {"verb": "selectSubtitle", "arguments": {"streamIndex": "2"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.subtitleOutcome", "equals": "PRODUCING", "mode": "settle", "timeoutMs": 2000}},
                    {"verb": "device.capture-frames", "args": {"count": 1, "intervalMs": 300}},
                    {
                        "verb": "device.probe",
                        "args": {"probe": "playbackProbe"},
                        "expect": {"path": "playback.subtitleOutcome", "equals": "PRODUCING"},
                    },
                ],
                "teardown": [
                    {"verb": "device.app-command", "args": {"verb": "stopPlayback", "arguments": {}}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "canary-picture-360-projection",
            "Canary: 360 Panorama Auto-Projection Detection",
            "scenario:projection-and-stereo:panorama-coverage-angle / promise:picture-interpretation:c04",
            {
                "id": "canary-picture-360-projection",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "canary",
                "pace": "scenario",
                "cases": [{"key": "pano360", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.stage-media", "args": {"source": "testmedia:Samples/Spatial/Panorama/Apple-Streaming-Examples/APMP-360-example.mp4", "target": "/data/local/tmp/enchron_e2e/APMP-360-example.mp4"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/data/local/tmp/enchron_e2e/APMP-360-example.mp4"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 2500}},
                    {"verb": "device.capture-frames", "args": {"count": 1, "intervalMs": 300}},
                    {
                        "verb": "device.probe",
                        "args": {"probe": "playbackProbe"},
                        "expect": {"path": "playback.projectionKind", "equals": "EQUIRECTANGULAR360"},
                    },
                ],
                "teardown": [
                    {"verb": "device.app-command", "args": {"verb": "stopPlayback", "arguments": {}}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "control-sdr-playback-and-srt",
            "Control: Flat SDR Playback, Audio PCM Meter, and External SRT",
            "scenario:local-media-lifecycle:clean-flat-playback-main-gate / promise:clean-state-playback:c01",
            {
                "id": "control-sdr-playback-and-srt",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "control",
                "pace": "scenario",
                "cases": [{"key": "sdr-srt", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.stage-media", "args": {"source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4", "target": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"}},
                    {"verb": "device.stage-media", "args": {"source": "builtin:gen-ext-srt", "target": "/data/local/tmp/enchron_e2e/enchron_test_sub.srt"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 3000}},
                    {
                        "verb": "device.probe",
                        "args": {"probe": "audioOutputProbe"},
                        "expect": {"path": "audioMeter.audible", "equals": True},
                    },
                    {"verb": "device.app-command", "args": {"verb": "addExternalSubtitle", "arguments": {"path": "/data/local/tmp/enchron_e2e/enchron_test_sub.srt", "format": "srt"}}},
                    {"verb": "device.capture-frames", "args": {"count": 1, "intervalMs": 300}},
                    {
                        "verb": "device.probe",
                        "args": {"probe": "playbackProbe"},
                        "expect": {"path": "playback.subtitleTrackCount", "equals": 1},
                    },
                ],
                "teardown": [
                    {"verb": "device.app-command", "args": {"verb": "stopPlayback", "arguments": {}}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "control-webdav-healthy-source",
            "Control: Healthy FaultableWebDAV PROPFIND Listing",
            "scenario:webdav-source-lifecycle:webdav-browse-and-open / promise:remote-source-connection:c01",
            {
                "id": "control-webdav-healthy-source",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "control",
                "pace": "scenario",
                "cases": [{"key": "healthy", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {
                        "verb": "device.connect-source",
                        "args": {"provider": "webdav", "name": "control-dav-healthy", "recipe": "healthy", "expectFailure": False},
                        "expect": {"path": "commandResult.entryCount", "equals": 1},
                    },
                    {"verb": "device.probe", "args": {"probe": "playbackProbe"}},
                ],
                "terminal": {"kind": "artifact", "path": "probe.json"},
            },
        ),
        (
            "control-viewing-state-and-transition-trace",
            "Control: Viewing State Persistence and Transition Trace",
            "scenario:viewing-state-and-storage:exit-saves-position / promise:viewing-state:c01",
            {
                "id": "control-viewing-state-and-transition-trace",
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "control",
                "pace": "scenario",
                "cases": [{"key": "viewing-and-trace", "start": 1}],
                "actions": [
                    {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                    {"verb": "device.stage-media", "args": {"source": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4", "target": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"}},
                    {"verb": "device.home", "args": {"clean": True}},
                    {"verb": "device.app-command", "args": {"verb": "armTransitionTrace", "arguments": {}}},
                    {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/data/local/tmp/enchron_e2e/sdr_multiaudio.mp4"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.decodedVideoFrames", "mode": "settle", "timeoutMs": 2500}},
                    {"verb": "device.app-command", "args": {"verb": "seek", "arguments": {"targetUs": "12000000"}}},
                    {"verb": "device.await", "args": {"probe": "playbackProbe", "field": "playback.positionUs", "mode": "settle", "timeoutMs": 2000}},
                    {"verb": "device.app-command", "args": {"verb": "stopPlayback", "arguments": {}}},
                    {
                        "verb": "device.viewing-storage",
                        "args": {},
                        "expect": {"path": "viewingStateCount", "equals": 1},
                    },
                ],
                "terminal": {"kind": "artifact", "path": "viewing-storage.json"},
            },
        ),
    ]
    ids: list[str] = []
    for uid, title, ref, doc in canaries:
        (units_dir / f"{uid}.md").write_text(
            f"---\n{json.dumps(doc, indent=2, ensure_ascii=False)}\n---\n\n# {title}\n\nAligned contract: `{ref}`\n",
            encoding="utf-8",
        )
        ids.append(uid)
    (features_dir / "backend-canaries.md").write_text(
        f"---\n{json.dumps({'id': 'feature-backend-canaries', 'units': ids}, indent=2, ensure_ascii=False)}\n---\n\n# M3 Backend Bug Canaries\n",
        encoding="utf-8",
    )
    return ids


def generate_catalog_units(repo_root: Path) -> dict[str, Any]:
    journeys_root = repo_root / "regression/journeys"
    units_dir = repo_root / "config/console/units"
    features_dir = repo_root / "config/console/features"
    units_dir.mkdir(parents=True, exist_ok=True)
    features_dir.mkdir(parents=True, exist_ok=True)

    cold_start_entries: list[dict[str, Any]] = []
    skipped_entries: list[dict[str, Any]] = []
    unit_ids: list[str] = []
    feature_count = 0
    case_count = 0

    static_unit_id = "static-parity-gate"
    static_unit = {
        "id": static_unit_id,
        "layer": 2,
        "requires": ["python"],
        "role": "gate",
        "pace": "fast",
        "actions": [
            {"verb": "static.check", "args": {"checker": "verify_upstream_parity"}},
        ],
        "terminal": {"kind": "exit"},
    }
    (units_dir / f"{static_unit_id}.md").write_text(
        f"---\n{json.dumps(static_unit, indent=2)}\n---\n\n# Static Parity Gate\n",
        encoding="utf-8",
    )
    (features_dir / "platform-static-gates.md").write_text(
        f"---\n{json.dumps({'id': 'feature-platform-static-gates', 'units': [static_unit_id]}, indent=2)}\n---\n\n# Platform Static Gates\n",
        encoding="utf-8",
    )
    unit_ids.append(static_unit_id)
    feature_count += 1
    canary_ids = _write_canary_units(units_dir, features_dir)
    unit_ids.extend(canary_ids)
    case_count += len(canary_ids)
    feature_count += 1

    for journey_dir in sorted(journeys_root.iterdir()):
        if not journey_dir.is_dir():
            continue
        j_slug = journey_dir.name
        j_meta = _load_fm(journey_dir / "journey.md")
        scenario_files = sorted((journey_dir / "scenarios").glob("*.md"))
        j_units: list[str] = []

        for sfile in scenario_files:
            sdata = _load_fm(sfile)
            sid = sdata["id"]
            s_slug = sfile.stem
            unit_id = f"catalog-{j_slug}-{s_slug}"
            ops = sdata.get("operations", [])
            actions: list[dict[str, Any]] = [{"verb": "device.session.ensure", "args": {"lane": "simulator"}}]
            cases: list[dict[str, Any]] = []
            relaunch_indices = [i for i, c in enumerate(ops) if c.get("operation") == "operation:app.relaunch@1"]
            for idx in relaunch_indices:
                cold_start_entries.append(
                    {
                        "scenario": sid,
                        "callId": ops[idx].get("callId", ""),
                        "decision": "cold-start" if "clean-start" in sid or "relaunch" in sid else "isolation",
                    }
                )
            static_cases = list(sdata.get("staticCases", ["default"]))
            translated_ops = [_translate_op_call(call) for call in ops]
            if len(static_cases) <= 1:
                start_idx = len(actions)
                actions.extend(translated_ops)
                cases.append({"key": str(static_cases[0]), "start": start_idx})
                case_count += 1
            else:
                chunk = max(1, len(translated_ops) // len(static_cases))
                for c_idx, ck in enumerate(static_cases):
                    start_idx = len(actions)
                    sub_ops = translated_ops[c_idx * chunk : (c_idx + 1) * chunk] if c_idx + 1 < len(static_cases) else translated_ops[c_idx * chunk :]
                    if not sub_ops:
                        sub_ops = [{"verb": "device.probe", "args": {"probe": "playbackProbe"}}]
                    actions.extend(sub_ops)
                    cases.append({"key": str(ck), "start": start_idx})
                    case_count += 1

            evidence_by_verb = {
                "device.command": "command.json",
                "device.snapshot": "hierarchy.json",
                "device.capture-frames": "frames.json",
                "device.app-command": "app-command.json",
                "device.probe": "probe.json",
                "device.viewing-storage": "viewing-storage.json",
                "device.stage-media": "staged-media.json",
                "device.home": "home.json",
            }
            terminal_path = None
            for act in reversed(actions):
                ev = evidence_by_verb.get(act["verb"])
                if ev:
                    terminal_path = ev
                    break
            if terminal_path is None:
                actions.append({"verb": "device.probe", "args": {"probe": "playbackProbe"}})
                terminal_path = "probe.json"

            unit_doc = {
                "id": unit_id,
                "layer": 3,
                "requires": ["python", "emulator"],
                "role": "catalog",
                "pace": "catalog",
                "cases": cases,
                "actions": actions,
                "terminal": {"kind": "artifact", "path": terminal_path},
            }
            (units_dir / f"{unit_id}.md").write_text(
                f"---\n{json.dumps(unit_doc, indent=2, ensure_ascii=False)}\n---\n\n# {sdata.get('title', unit_id)}\n\nSource scenario: `{sid}`\n",
                encoding="utf-8",
            )
            j_units.append(unit_id)
            unit_ids.append(unit_id)

        feat_doc = {
            "id": f"feature-{j_slug}",
            "journey": j_meta.get("id", f"journey:{j_slug}"),
            "units": j_units,
        }
        (features_dir / f"{j_slug}.md").write_text(
            f"---\n{json.dumps(feat_doc, indent=2, ensure_ascii=False)}\n---\n\n# {j_meta.get('title', j_slug)}\n",
            encoding="utf-8",
        )
        feature_count += 1

    from scripts.console.journey_units import write_journey_units

    journey_ids = write_journey_units(units_dir, features_dir)
    unit_ids.extend(journey_ids)
    feature_count += 1

    (repo_root / "config/console/cold-start-cases.json").write_text(
        json.dumps(
            {
                "schema": "enchron-pico.console.cold-start-cases@1",
                "total": len(cold_start_entries),
                "cases": cold_start_entries,
            },
            indent=2,
            ensure_ascii=False,
        )
        + "\n",
        encoding="utf-8",
    )
    skipped_path = repo_root / "config/console/skipped-scenarios.json"
    if not skipped_path.exists():
        skipped_path.write_text(
            json.dumps(
                {
                    "schema": "enchron.console.skipped-scenarios",
                    "schemaVersion": 1,
                    "skipped": skipped_entries,
                },
                indent=2,
                ensure_ascii=False,
            )
            + "\n",
            encoding="utf-8",
        )
    verified_path = repo_root / "config/console/verified-scenarios.json"
    if not verified_path.exists():
        verified_path.write_text("[]\n", encoding="utf-8")

    return {
        "units": len(unit_ids),
        "features": feature_count,
        "cases": case_count,
        "coldStartDeclarations": len(cold_start_entries),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="catalog_units")
    parser.add_argument("--repo-root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--generate", action="store_true")
    parser.add_argument("--restarts", action="store_true")
    parser.add_argument("--gaps", action="store_true")
    args = parser.parse_args(argv)
    root = args.repo_root.resolve()
    if args.generate:
        print(json.dumps(generate_catalog_units(root), indent=2))
        return 0
    if args.restarts:
        p = root / "config/console/cold-start-cases.json"
        if not p.is_file():
            print("cold-start-cases.json missing", file=sys.stderr)
            return 1
        print(p.read_text(encoding="utf-8"))
        return 0
    if args.gaps:
        verified = set(json.loads((root / "config/console/verified-scenarios.json").read_text(encoding="utf-8")))
        skipped = {
            item["scenario"]
            for item in json.loads((root / "config/console/skipped-scenarios.json").read_text(encoding="utf-8")).get("skipped", [])
        }
        all_ids = [
            _load_fm(p)["id"]
            for p in sorted((root / "regression/journeys").glob("*/scenarios/*.md"))
        ]
        gaps = [sid for sid in all_ids if sid not in verified and sid not in skipped]
        print(json.dumps({"total": len(all_ids), "verified": len(verified), "skipped": len(skipped), "gaps": len(gaps)}, indent=2))
        return 0
    print(json.dumps(generate_catalog_units(root), indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
