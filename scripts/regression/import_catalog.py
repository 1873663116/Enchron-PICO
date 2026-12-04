#!/usr/bin/env python3
from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import re
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_UPSTREAM = Path("/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron")

HARDWARE_ONLY_DEVICE_SCENARIOS = frozenset(
    {
        "scenario:dynamic-range-interpretation:dolby-vision-cross-compatibility-switch",
        "scenario:dynamic-range-interpretation:dolby-vision-profile-matrix",
        "scenario:dynamic-range-interpretation:hdr10-hlg-interpretation",
    }
)

AUDIO_ADAPTED_SCENARIOS = frozenset(
    {
        "scenario:dynamic-range-interpretation:docked-hlg-audio-integrity",
        "scenario:local-media-lifecycle:audio-track-switch-same-session",
    }
)

GESTURE_ADAPTED_SCENARIOS = frozenset(
    {
        "scenario:library-management:files-picker-import-route",
        "scenario:presentation-tour:spatial-controls-summon",
        "scenario:window-spatial-input:window-surface-controls-toggle-and-autohide",
    }
)

PAIRED_PREPARATION_IDS = frozenset(
    {
        "preparation:local-aggregate-device",
        "preparation:local-aggregate-simulator",
        "preparation:presentation-fixtures-device",
        "preparation:presentation-fixtures-simulator",
        "preparation:viewing-storage-fixtures-device",
        "preparation:viewing-storage-fixtures-simulator",
    }
)

EVIDENCE_PATH_MAP = (
    ("Regression/", "regression/"),
    ("Scripts/", "scripts/"),
    ("Config/Enchron-Info.plist", "app/src/main/AndroidManifest.xml"),
    ("Config/regression/", "config/regression/"),
    ("Tests/Fixtures/fixture-registry.json", "scripts/fixtures/fixture-registry.json"),
    ("Apps/Enchron/DebugSupport/AcousticCalibration.swift", "app/src/debug/kotlin/com/xiongzhipeng/enchron/debug/DebugAudioPcmMeter.kt"),
    ("Apps/Enchron/EnchronApplication.swift", "app/src/main/kotlin/com/xiongzhipeng/enchron/EnchronApplication.kt"),
    ("Apps/Enchron/PlayerView.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackScreens.kt"),
    ("Modules/MediaLibrary/Views/FilesScreen.swift", "feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt"),
    ("Modules/MediaLibrary/Model/MediaBrowsing.swift", "feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/MediaLibraryContracts.kt"),
    ("Modules/MediaLibrary/Model/MediaLibrary.swift", "feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/MediaLibrarySources.kt"),
    ("Modules/MediaLibrary/FileBrowsingViewModel.swift", "feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesBrowsingController.kt"),
    ("Modules/MediaLibrary/Views/ConnectionFormPanel.swift", "feature/media-library/src/main/kotlin/com/xiongzhipeng/enchron/medialibrary/FilesScreen.kt"),
    ("Modules/MediaSource/RemoteConnectionFailureDiagnoser.swift", "core/media-source/src/main/kotlin/com/xiongzhipeng/enchron/mediasource/ServerTrustPolicy.kt"),
    ("Modules/Playback/PlaybackAudioSession.swift", "core/playback-core/src/main/kotlin/com/xiongzhipeng/enchron/playbackcore/AudioTrackClockOutput.kt"),
    ("Modules/Playback/Platform/SpatialPlatformEffectExecutor.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/SpatialVideoRig.kt"),
    ("Modules/Playback/Views/PlaybackSurfaceGestureInput.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"),
    ("Modules/Playback/Views/PlaybackPanel.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"),
    ("Modules/Playback/Domain/MediaFormat.swift", "core/playback-core/src/main/kotlin/com/xiongzhipeng/enchron/playbackcore/PlaybackEngineContract.kt"),
    ("Modules/Playback/Domain/MediaFormatInterpreter.swift", "core/playback-core/src/main/kotlin/com/xiongzhipeng/enchron/playbackcore/PlaybackEngineContract.kt"),
    ("Modules/Playback/Domain/PlaybackUserVisibleIssue.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackDomainState.kt"),
    ("Modules/Playback/Domain/MediaStateStore.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackDomainState.kt"),
    ("Modules/Playback/Domain/ViewingState.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackDomainState.kt"),
    ("Modules/Playback/Model/MediaProfile.swift", "core/playback-core/src/main/kotlin/com/xiongzhipeng/enchron/playbackcore/PlaybackEngineContract.kt"),
    ("Modules/Playback/Model/SpatialPlaybackSurfaceSettlementPolicy.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackPresentation.kt"),
    ("Modules/Playback/PlaybackRuntime.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackRuntime.kt"),
    ("Modules/Playback/PlaybackLaunchCoordinator.swift", "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackRuntime.kt"),
    ("Packages/PlaybackCore/Sources/PlaybackCore/SampleBufferPlaybackSession.swift", "core/playback-core/src/main/kotlin/com/xiongzhipeng/enchron/playbackcore/PlaybackSessionController.kt"),
    ("docs/PLAYBACK_PRESENTATION_CONSTRAINTS.md", "docs/EXECUTION_PLAN.md"),
    (".agents/skills/vp-e2e/references/device.md#首次安装顺序", "docs/TEST_INFRASTRUCTURE.md"),
    (".agents/skills/vp-e2e/references/simulator.md#空间手势：Device Hub 的鼠标映射", "docs/TEST_INFRASTRUCTURE.md"),
    (".agents/skills/vp-e2e/features/picture-interpretation.md", "docs/TEST_INFRASTRUCTURE.md"),
    (".agents/skills/vp-e2e/features/emby-library.md#证据", "docs/TEST_INFRASTRUCTURE.md"),
)

FRONTMATTER_RE = re.compile(r"^---\n(.*?)\n---\n?(.*)$", re.S)


def split_frontmatter(text: str) -> tuple[dict, str]:
    match = FRONTMATTER_RE.match(text)
    if not match:
        raise ValueError("missing JSON front matter")
    return json.loads(match.group(1)), match.group(2)


def render_frontmatter(data: dict, body: str) -> str:
    header = json.dumps(data, indent=2, ensure_ascii=False)
    if body and not body.startswith("\n"):
        return f"---\n{header}\n---\n\n{body}"
    return f"---\n{header}\n---\n{body}"


def rewrite_locator(data: dict, repo_root: Path) -> bool:
    impl = data.get("implementation")
    if isinstance(impl, dict) and isinstance(impl.get("locator"), str):
        old = impl["locator"]
        new = old.replace("Scripts/verification/", "scripts/verification/").replace("Scripts/regression/", "scripts/regression/")
        changed = new != old
        impl["locator"] = new
        target = repo_root / new
        if target.is_file():
            digest = "sha256:" + hashlib.sha256(target.read_bytes()).hexdigest()
            if impl.get("digest") != digest:
                impl["digest"] = digest
                changed = True
        return changed
    return False


def remap_evidence_ref(ref: str) -> str:
    base, sep, frag = ref.partition("#")
    for prefix, replacement in EVIDENCE_PATH_MAP:
        if ref == prefix:
            return replacement
        if base == prefix:
            if replacement.endswith(".kt"):
                return replacement
            return f"{replacement}{sep}{frag}" if sep else replacement
        if ref.startswith(prefix):
            mapped = replacement + ref[len(prefix) :]
            if mapped.split("#")[0].endswith(".kt"):
                return mapped.split("#")[0]
            return mapped
    return ref


def build_semantic_authority(upstream_root: Path) -> tuple[str, dict]:
    tsv_src = upstream_root / "Config/regression/semantic-authority-decisions.tsv"
    sa_src = upstream_root / "Regression/semantic-authority.json"
    sa_data = json.loads(sa_src.read_text(encoding="utf-8"))

    rows: list[list[str]] = []
    with tsv_src.open("r", encoding="utf-8", newline="") as handle:
        reader = csv.reader(handle, delimiter="\t")
        header = next(reader)
        rows.append(header)
        decisions_by_id: dict[str, list[str]] = {}
        for row in reader:
            ev_list = json.loads(row[4])
            mapped = [remap_evidence_ref(item) for item in ev_list]
            new_row = [row[0], row[1], row[2], row[3], json.dumps(mapped, ensure_ascii=False, separators=(",", ":")), row[5]]
            rows.append(new_row)
            decisions_by_id[row[0]] = mapped

    buf = io.StringIO()
    writer = csv.writer(buf, delimiter="\t", lineterminator="\n")
    writer.writerows(rows)
    tsv_text = buf.getvalue()
    tsv_digest = "sha256:" + hashlib.sha256(tsv_text.encode("utf-8")).hexdigest()

    sa_data["authority"]["source"] = "config/regression/semantic-authority-decisions.tsv"
    sa_data["authority"]["sourceDigest"] = tsv_digest
    for decision in sa_data.get("decisions", []):
        did = decision.get("id")
        if did in decisions_by_id:
            decision["evidence"] = decisions_by_id[did]
    return tsv_text, sa_data


def import_catalog(upstream_root: Path, repo_root: Path, apply: bool) -> dict:
    up_reg = upstream_root / "Regression"
    dn_reg = repo_root / "regression"
    changes: list[str] = []
    scenario_ports: list[dict] = []

    def write_text(path: Path, content: str) -> None:
        rel = path.relative_to(repo_root).as_posix()
        existing = path.read_text(encoding="utf-8") if path.is_file() else None
        if existing != content:
            changes.append(rel)
            if apply:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")

    for proto in ("README.md", "execution-protocol.md", "oracle-protocol.md", "agent-operability-review-protocol.md", "review-policy.md"):
        src = up_reg / proto
        txt = src.read_text(encoding="utf-8")
        txt = txt.replace("Scripts/verification/", "scripts/verification/").replace("Scripts/regression/", "scripts/regression/").replace("Config/regression/", "config/regression/")
        write_text(dn_reg / proto, txt)

    for folder in ("promises", "facts", "rubrics"):
        for src in sorted((up_reg / folder).glob("*.md")):
            write_text(dn_reg / folder / src.name, src.read_text(encoding="utf-8"))

    for src in sorted((up_reg / "operations").glob("*.md")):
        data, body = split_frontmatter(src.read_text(encoding="utf-8"))
        rewrite_locator(data, repo_root)
        if data.get("id") == "operation:evidence.capture-audio@2":
            data["lanes"] = ["simulator", "device"]
        write_text(dn_reg / "operations" / src.name, render_frontmatter(data, body))

    for src in sorted((up_reg / "oracles").glob("*.md")):
        data, body = split_frontmatter(src.read_text(encoding="utf-8"))
        rewrite_locator(data, repo_root)
        write_text(dn_reg / "oracles" / src.name, render_frontmatter(data, body))

    for src in sorted((up_reg / "preparations").glob("*.md")):
        raw_text = src.read_text(encoding="utf-8")
        data, body = split_frontmatter(raw_text)
        pid = data.get("id", "")
        write_text(dn_reg / "preparations" / src.name, render_frontmatter(data, body))
        if data.get("lane") == "device" and pid not in PAIRED_PREPARATION_IDS:
            sim_id = f"{pid}-simulator"
            sim_raw = raw_text.replace(f'"{pid}"', f'"{sim_id}"').replace(
                f"call:{pid}:", f"call:{sim_id}:"
            )
            sim_data, sim_body = split_frontmatter(sim_raw)
            sim_data["id"] = sim_id
            sim_data["lane"] = "simulator"
            if isinstance(sim_data.get("title"), str):
                sim_data["title"] = f"{sim_data['title']} (PICO Emulator)"
            write_text(
                dn_reg / "preparations" / f"{src.stem}-simulator.md",
                render_frontmatter(sim_data, sim_body),
            )

    for journey_dir in sorted((up_reg / "journeys").iterdir()):
        if not journey_dir.is_dir():
            continue
        jfile = journey_dir / "journey.md"
        write_text(dn_reg / "journeys" / journey_dir.name / "journey.md", jfile.read_text(encoding="utf-8"))
        for sfile in sorted((journey_dir / "scenarios").glob("*.md")):
            data, body = split_frontmatter(sfile.read_text(encoding="utf-8"))
            sid = data["id"]
            up_lane = data["lane"]
            if sid in HARDWARE_ONLY_DEVICE_SCENARIOS:
                pico_lane = "device"
                classification = "adapted"
                reason = "Requires physical PICO Space Pro HDR/Dolby Vision display output; stays on device lane."
            elif up_lane == "device":
                pico_lane = "either"
                if sid in AUDIO_ADAPTED_SCENARIOS:
                    classification = "adapted"
                    reason = "Remapped from visionOS device-only to either; audio evidence collected via app/src/debug AudioTrack PCM output probe."
                else:
                    classification = "ported"
                    reason = "Remapped from visionOS device-only to either; PICO Emulator 6.2.1 supports playback, spatial scenes, and network clients."
            elif sid in GESTURE_ADAPTED_SCENARIOS:
                pico_lane = up_lane
                classification = "adapted"
                reason = "Uses PICO native interact/adb input probe; falls back to explicit skipped/excluded with measured failure evidence if unreachable."
            else:
                pico_lane = up_lane
                classification = "ported"
                reason = "Direct semantic port using PICO Emulator (canonical kernel lane token simulator) and native transport."
            data["lane"] = pico_lane
            write_text(
                dn_reg / "journeys" / journey_dir.name / "scenarios" / sfile.name,
                render_frontmatter(data, body),
            )
            scenario_ports.append(
                {
                    "id": sid,
                    "journey": data["journey"],
                    "upstreamLane": up_lane,
                    "picoLane": pico_lane,
                    "classification": classification,
                    "promiseRefs": data.get("promiseRefs", []),
                    "reason": reason,
                }
            )

    tsv_text, sa_data = build_semantic_authority(upstream_root)
    write_text(repo_root / "config/regression/semantic-authority-decisions.tsv", tsv_text)
    write_text(dn_reg / "semantic-authority.json", json.dumps(sa_data, indent=2, ensure_ascii=False) + "\n")

    port_manifest = {
        "schema": "enchron-pico.scenario-port@1",
        "upstreamCommit": "713877baf6604a46611a811365dddd904f4194f9",
        "kernelSimulatorLaneAlias": "emulator",
        "totalScenarios": len(scenario_ports),
        "scenarios": sorted(scenario_ports, key=lambda x: x["id"]),
    }
    write_text(
        repo_root / "config/regression/scenario-port.json",
        json.dumps(port_manifest, indent=2, ensure_ascii=False) + "\n",
    )

    known_defects_path = repo_root / "config/regression/known_defects.json"
    if not known_defects_path.exists():
        write_text(
            known_defects_path,
            json.dumps({"schema": "enchron.regression.known-defects", "schemaVersion": 1, "defects": []}, indent=2) + "\n",
        )

    return {
        "applied": apply,
        "changedFiles": len(changes),
        "totalScenarios": len(scenario_ports),
        "laneSummary": {
            lane: sum(1 for s in scenario_ports if s["picoLane"] == lane)
            for lane in ("simulator", "either", "both", "device")
        },
        "classificationSummary": {
            cls: sum(1 for s in scenario_ports if s["classification"] == cls)
            for cls in ("ported", "adapted", "excluded")
        },
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="import_catalog")
    parser.add_argument("--upstream", type=Path, default=DEFAULT_UPSTREAM)
    parser.add_argument("--repo-root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args(argv)
    summary = import_catalog(args.upstream.resolve(), args.repo_root.resolve(), args.apply)
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
