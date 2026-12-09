from __future__ import annotations

import json
import struct
import sys
import tempfile
import threading
import unittest
import zlib
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
CONSOLE_DIR = REPO_ROOT / "scripts/console"
SCRIPTS_DIR = REPO_ROOT / "scripts"
for _p in (CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from compile import Compiler
from model import CAPABILITIES, MachineProfile, Terminal, Unit
import oracles
from selector_resolver import CANONICAL_LOCALES, SelectorRegistry
import target_binding


def _make_png(width: int, height: int, pixel_fn) -> bytes:
    raw = bytearray()
    for y in range(height):
        raw.append(0)
        for x in range(width):
            r, g, b = pixel_fn(x, y)
            raw.extend((r & 0xFF, g & 0xFF, b & 0xFF))

    def _chunk(tag: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", ihdr)
        + _chunk(b"IDAT", zlib.compress(bytes(raw)))
        + _chunk(b"IEND", b"")
    )


class TestPicoE2EInfrastructure(unittest.TestCase):
    def setUp(self) -> None:
        self.machine = MachineProfile(capabilities=frozenset(CAPABILITIES), target="emulator-5554")
        self.compiler = Compiler(REPO_ROOT)

    def test_visual_oracles_reject_black_frozen_missing_subtitle_and_static_camera(self) -> None:
        black_png = _make_png(64, 64, lambda x, y: (0, 0, 0))
        scene_a = _make_png(64, 64, lambda x, y: (40 + x * 2, 80, 120 + y))
        scene_b = _make_png(64, 64, lambda x, y: (180 - x * 2, 120, 40 + y))
        scene_sub = _make_png(
            64,
            64,
            lambda x, y: (250, 250, 250) if (10 <= x <= 54 and 48 <= y <= 58) else (40 + x * 2, 80, 120 + y),
        )

        self.assertEqual(oracles.evaluate_visual_non_black(black_png).status, "Violated")
        self.assertEqual(oracles.evaluate_visual_non_black(scene_a).status, "Satisfied")

        self.assertEqual(oracles.evaluate_visual_motion(scene_a, scene_a).status, "Violated")
        self.assertEqual(oracles.evaluate_visual_motion(scene_a, scene_b).status, "Satisfied")

        self.assertEqual(oracles.evaluate_visual_subtitle_roi(scene_a, scene_a, expect_visible=True).status, "Violated")
        self.assertEqual(oracles.evaluate_visual_subtitle_roi(scene_a, scene_sub, expect_visible=True).status, "Satisfied")
        self.assertEqual(oracles.evaluate_visual_subtitle_roi(scene_a, scene_sub, expect_visible=False).status, "Violated")
        self.assertEqual(oracles.evaluate_visual_subtitle_roi(scene_a, scene_a, expect_visible=False).status, "Satisfied")

        self.assertEqual(oracles.evaluate_visual_camera_delta(scene_a, scene_a).status, "Violated")
        self.assertEqual(oracles.evaluate_visual_camera_delta(scene_a, scene_b).status, "Satisfied")

    def test_audio_pcm_oracle_rejects_silence_and_av_drift(self) -> None:
        silent = {
            "audioMeter": {"audible": False, "peakRmsDb": -120.0, "lastRmsDb": -120.0, "channelCount": 2, "totalSamplesWritten": 0},
            "playback": {"audioClockUs": 2_000_000, "displayedPtsUs": 2_000_000},
        }
        drifted = {
            "audioMeter": {"audible": True, "peakRmsDb": -22.0, "lastRmsDb": -24.0, "channelCount": 2, "totalSamplesWritten": 48_000},
            "playback": {"audioClockUs": 2_080_000, "displayedPtsUs": 2_000_000},
        }
        healthy = {
            "audioMeter": {"audible": True, "peakRmsDb": -22.0, "lastRmsDb": -24.0, "channelCount": 2, "totalSamplesWritten": 48_000},
            "playback": {"audioClockUs": 2_015_000, "displayedPtsUs": 2_000_000},
        }
        self.assertEqual(oracles.evaluate_audio_pcm(silent, expect_audible=True).status, "Violated")
        self.assertEqual(oracles.evaluate_audio_pcm(drifted, expect_audible=True).status, "Violated")
        self.assertEqual(oracles.evaluate_audio_pcm(healthy, expect_audible=True, expected_channels=2).status, "Satisfied")

    def test_semantics_hygiene_and_transition_invariants(self) -> None:
        bad_snap = {"controls": [{"name": "Delete %1$d items", "role": "Button"}], "content": []}
        self.assertEqual(oracles.evaluate_semantics_hygiene(bad_snap).status, "Violated")

        good_snap = {"controls": [{"name": "General", "role": "Button"}], "content": [{"name": "Settings"}]}
        self.assertEqual(
            oracles.evaluate_semantics_hygiene(good_snap, probe_payload={"playback": {"activeIssueCode": "NETWORK_404"}}).status,
            "Violated",
        )
        self.assertEqual(
            oracles.evaluate_semantics_hygiene(
                good_snap,
                probe_payload={"playback": {"activeIssueCode": "NETWORK_404"}},
                expected_issue_code="NETWORK_404",
            ).status,
            "Satisfied",
        )

        before = {"playback": {"isActive": True, "presentation": "WINDOW", "surfaceOwner": "WINDOW", "surfaceSwitchFallbackCount": 0, "positionUs": 10_000_000}}
        silent_fail = {"playback": {"isActive": True, "presentation": "WINDOW", "surfaceOwner": "WINDOW", "surfaceSwitchFallbackCount": 1, "positionUs": 10_500_000, "activeIssueCode": ""}}
        clean_dock = {"playback": {"isActive": True, "presentation": "DOCKED", "surfaceOwner": "IMMERSIVE", "surfaceSwitchFallbackCount": 0, "positionUs": 10_500_000, "activeIssueCode": ""}}
        self.assertEqual(
            oracles.evaluate_transition_invariants(before, silent_fail, expect_presentation="DOCKED").status,
            "Violated",
        )
        self.assertEqual(
            oracles.evaluate_transition_invariants(before, silent_fail, expect_failure_rollback=True).status,
            "Violated",
        )
        self.assertEqual(
            oracles.evaluate_transition_invariants(before, clean_dock, expect_presentation="DOCKED").status,
            "Satisfied",
        )

    def test_smoothness_oracle_catches_micro_jank_leak_and_relative_drift(self) -> None:
        steady = [16.6] * 120
        self.assertEqual(oracles.evaluate_smoothness_and_jank(steady, nominal_fps=60.0, baseline_p95_ms=17.0).status, "Satisfied")

        jank_spike = [16.6] * 60 + [68.0] + [16.6] * 59
        verdict_spike = oracles.evaluate_smoothness_and_jank(jank_spike, nominal_fps=60.0)
        self.assertEqual(verdict_spike.status, "Violated")
        self.assertTrue(any("single-frame-jank-spike" in v for v in verdict_spike.violations))

        consec_drops = [16.6] * 50 + [34.0, 34.0, 34.0] + [16.6] * 50
        verdict_drops = oracles.evaluate_smoothness_and_jank(consec_drops, nominal_fps=60.0)
        self.assertEqual(verdict_drops.status, "Violated")
        self.assertTrue(any("consecutive-frame-drop-spike" in v for v in verdict_drops.violations))

        drifted = [24.0] * 120
        verdict_drift = oracles.evaluate_smoothness_and_jank(drifted, nominal_fps=60.0, baseline_p95_ms=17.0)
        self.assertEqual(verdict_drift.status, "Violated")
        self.assertTrue(any("relative-baseline-p95-drift" in v for v in verdict_drift.violations))

        leaking_rss = [220.0, 232.0, 245.0, 260.0, 275.0]
        verdict_leak = oracles.evaluate_smoothness_and_jank(steady, nominal_fps=60.0, rss_samples_mb=leaking_rss)
        self.assertEqual(verdict_leak.status, "Violated")
        self.assertTrue(any("monotonic-memory-leak" in v for v in verdict_leak.violations))

        split_windows = [[27.0, 28.5], [33.0, 17.0], [16.7, 16.8]]
        flat_split = [dt for w in split_windows for dt in w]
        verdict_windowed = oracles.evaluate_smoothness_and_jank(
            flat_split, interval_windows_ms=split_windows, nominal_fps=60.0
        )
        self.assertEqual(verdict_windowed.status, "Satisfied")
        self.assertEqual(verdict_windowed.metrics["maxConsecutiveDrops"], 2)

    def test_selector_registry_resolves_8_locales_and_3d_contract(self) -> None:
        reg = SelectorRegistry(REPO_ROOT)
        self.assertGreater(len(reg.string_keys), 400)
        sample_key = next(iter(sorted(reg.string_keys)))
        for locale in CANONICAL_LOCALES:
            resolved = reg.resolve_string(sample_key, locale=locale)
            self.assertIsNotNone(resolved, f"missing {sample_key} in {locale}")
        self.assertIn("enchron_immersive_controls_panel", reg.spatial_semantic_ids)
        self.assertEqual(reg.validate_selector_args({"stringKey": f"str:{sample_key}"}), [])
        self.assertNotEqual(reg.validate_selector_args({"stringKey": "str:nonexistent_key_xyz"}), [])
        self.assertNotEqual(reg.validate_selector_args({"semanticId": "semantic:unregistered_3d_node"}), [])

    def test_compiler_rejects_empty_selector_bad_key_backdoor_rpc_and_missing_oracle(self) -> None:
        unit_empty_tap = Unit(
            identifier="meta-empty-tap",
            layer=3,
            actions=(
                {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                {"verb": "device.command", "args": {"action": "tap"}},
                {"verb": "device.assert-oracle", "args": {"kind": "semantics.hygiene"}},
            ),
            terminal=Terminal(kind="artifact", path="oracle.json", equals=None, schema=None),
            requires=frozenset({"python", "emulator"}),
            role="user-journey",
            source="memory",
        )
        _, errs = self.compiler.compile(unit_empty_tap, "e2e", self.machine)
        self.assertTrue(any(c == "C020" for c, _ in errs), f"expected C020, got {errs}")

        unit_bad_key = Unit(
            identifier="meta-bad-key",
            layer=3,
            actions=(
                {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                {"verb": "device.command", "args": {"action": "tap", "stringKey": "str:does_not_exist_999"}},
                {"verb": "device.assert-oracle", "args": {"kind": "semantics.hygiene"}},
            ),
            terminal=Terminal(kind="artifact", path="oracle.json", equals=None, schema=None),
            requires=frozenset({"python", "emulator"}),
            role="user-journey",
            source="memory",
        )
        _, errs_k = self.compiler.compile(unit_bad_key, "e2e", self.machine)
        self.assertTrue(any(c == "C021" for c, _ in errs_k), f"expected C021, got {errs_k}")

        unit_backdoor = Unit(
            identifier="meta-backdoor",
            layer=3,
            actions=(
                {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/tmp/a.mp4"}}},
                {"verb": "device.assert-oracle", "args": {"kind": "audio.pcm"}},
            ),
            terminal=Terminal(kind="artifact", path="oracle.json", equals=None, schema=None),
            requires=frozenset({"python", "emulator"}),
            role="user-journey",
            source="memory",
        )
        _, errs_b = self.compiler.compile(unit_backdoor, "e2e", self.machine)
        self.assertTrue(any(c == "C022" for c, _ in errs_b), f"expected C022, got {errs_b}")

        unit_codec_matrix = Unit(
            identifier="meta-codec-matrix",
            layer=3,
            actions=(
                {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                {"verb": "device.app-command", "args": {"verb": "playLocal", "arguments": {"path": "/tmp/a.mp4"}}},
                {"verb": "device.assert-oracle", "args": {"kind": "audio.pcm"}},
            ),
            terminal=Terminal(kind="artifact", path="oracle.json", equals=None, schema=None),
            requires=frozenset({"python", "emulator"}),
            role="codec-matrix",
            source="memory",
        )
        plan_cm, errs_cm = self.compiler.compile(unit_codec_matrix, "e2e", self.machine)
        self.assertIsNotNone(plan_cm)
        self.assertEqual(errs_cm, [])

        unit_no_oracle = Unit(
            identifier="meta-no-oracle",
            layer=3,
            actions=(
                {"verb": "device.session.ensure", "args": {"lane": "simulator"}},
                {"verb": "device.snapshot", "args": {}},
            ),
            terminal=Terminal(kind="artifact", path="hierarchy.json", equals=None, schema=None),
            requires=frozenset({"python", "emulator"}),
            role="user-journey",
            source="memory",
        )
        _, errs_o = self.compiler.compile(unit_no_oracle, "e2e", self.machine)
        self.assertTrue(any(c == "C023" for c, _ in errs_o), f"expected C023, got {errs_o}")

    def test_target_binding_detects_apk_sha256_drift_and_auto_reinstalls(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "app-debug.apk"
            apk.write_bytes(b"fake-apk-payload-v2")
            expected_sha = target_binding.compute_file_sha256(apk)
            install_calls: list[Path] = []

            class FakeDeviceOps:
                def __init__(self) -> None:
                    self.sha = "deadbeef_old_sha"

                def read_installed_sha256(self, serial: str, package: str, marker_path: str) -> str:
                    return self.sha

                def install_apk(self, serial: str, apk_path: Path) -> tuple[bool, str]:
                    install_calls.append(apk_path)
                    return True, "Success"

                def write_installed_sha256(self, serial: str, marker_path: str, sha256_hex: str) -> bool:
                    self.sha = sha256_hex
                    return True

                def read_device_model(self, serial: str) -> str:
                    return "PICO_EMU"

            fake_ops = FakeDeviceOps()
            with self.assertRaises(target_binding.TargetBindingError) as ctx:
                target_binding.bind_and_verify_target(
                    REPO_ROOT, "emulator-5554", fake_ops, apk_path=apk, auto_install=False
                )
            self.assertEqual(ctx.exception.kind, "apk-fingerprint-drift")

            binding = target_binding.bind_and_verify_target(
                REPO_ROOT, "emulator-5554", fake_ops, apk_path=apk, auto_install=True
            )
            self.assertTrue(binding.reinstalled)
            self.assertEqual(len(install_calls), 1)
            self.assertEqual(binding.installed_sha256, expected_sha)

            binding_cached = target_binding.bind_and_verify_target(
                REPO_ROOT, "emulator-5554", fake_ops, apk_path=apk, auto_install=True
            )
            self.assertFalse(binding_cached.reinstalled)
            self.assertEqual(len(install_calls), 1)

    def test_faultable_webdav_reproduces_404_and_401_and_failure_bundle_writes(self) -> None:
        import http.client
        from services.faultable_webdav_server import FaultState, FaultableWebDAVServer

        with tempfile.TemporaryDirectory() as tmp:
            media_dir = Path(tmp) / "media"
            media_dir.mkdir()
            (media_dir / "sample.mp4").write_bytes(b"0" * 128)
            state = FaultState(media_dir)
            state.set_recipe("http-404")
            srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            t.start()
            try:
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                conn.request("PROPFIND", "/", headers={"Depth": "1"})
                resp404 = conn.getresponse()
                resp404.read()
                conn.close()
                self.assertEqual(resp404.status, 404)

                state.set_recipe("http-401")
                conn2 = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                conn2.request("PROPFIND", "/", headers={"Depth": "1"})
                resp401 = conn2.getresponse()
                resp401.read()
                conn2.close()
                self.assertEqual(resp401.status, 401)
            finally:
                srv.shutdown()
                srv.server_close()

            bundle_dir = Path(tmp) / "bundle"
            out = oracles.write_failure_bundle(
                bundle_dir,
                unit="journey-test",
                step_index=3,
                step_verb="device.assert-oracle",
                diagnosis="all-black-frame",
                repro_command="python3 scripts/pico_console.py run journey-test --tier e2e",
                oracles=[oracles.OracleVerdict("visual.non-black", "Violated", "frame is black")],
                logcat_lines=["E/Enchron: test error"],
            )
            self.assertTrue(out.is_file())
            self.assertTrue((bundle_dir / "repro.txt").is_file())
            self.assertTrue((bundle_dir / "logcat.txt").is_file())
            summary = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(summary["schema"], "enchron-pico.failure-bundle@1")

    def test_device_home_preserves_sources_for_non_source_plans_and_restores_nested(self) -> None:
        from unittest import mock
        import engine
        from model import Plan, Step
        import transport

        playback_plan = Plan(
            unit="journey-d4-playback-and-6-transitions",
            tier="e2e",
            transport="pico-transport",
            target="emulator-5554",
            layer=3,
            requires=frozenset({"python", "emulator"}),
            steps=(Step(index=1, verb="device.home", args={"clean": True}, expect=None, evidence="home.json"),),
            terminal=Terminal(kind="exit", path=None, equals=0, schema=None),
            guardrails=(),
            evidence=("home.json",),
            digest="sha256:test-playback",
        )
        self.assertFalse(engine.plan_touches_remote_sources(playback_plan))
        verb, args = engine._transport_verb_and_args(playback_plan.steps[0], {"clean": True}, clear_sources=False)
        self.assertEqual(verb, "app-command")
        self.assertEqual(args["verb"], "resetState")
        self.assertEqual(args["arguments"]["keepSources"], "true")

        source_plan = Plan(
            unit="journey-d3-media-servers-emby-plex-jellyfin",
            tier="e2e",
            transport="pico-transport",
            target="emulator-5554",
            layer=3,
            requires=frozenset({"python", "emulator"}),
            steps=(Step(index=1, verb="device.home", args={"clean": True}, expect=None, evidence="home.json"),),
            terminal=Terminal(kind="exit", path=None, equals=0, schema=None),
            guardrails=(),
            evidence=("home.json",),
            digest="sha256:test-sources",
        )
        self.assertTrue(engine.plan_touches_remote_sources(source_plan))
        _, args_clear = engine._transport_verb_and_args(source_plan.steps[0], {"clean": True}, clear_sources=True)
        self.assertEqual(args_clear["arguments"]["keepSources"], "false")

        saved_snap = {"media_servers.json": b'[{"id":"emby-1"}]', "credentials.enc": b"iv.ct"}
        snapshots: list[str] = []
        restores: list[tuple[str, dict[str, bytes] | None]] = []

        with (
            mock.patch.object(transport, "resolve_device_serial", return_value="emulator-5554"),
            mock.patch.object(
                transport,
                "snapshot_user_sources",
                side_effect=lambda s, env=None: (snapshots.append(s) or dict(saved_snap)),
            ),
            mock.patch.object(
                transport,
                "restore_user_sources",
                side_effect=lambda s, snap, env=None, reload_app=True: (
                    restores.append((s, snap)) or {"restored": True}
                ),
            ),
        ):
            with self.assertRaises(RuntimeError):
                with transport.preserve_user_sources("emulator-5554"):
                    with transport.preserve_user_sources("emulator-5554"):
                        raise RuntimeError("boom")
        self.assertEqual(snapshots, ["emulator-5554"])
        self.assertEqual(restores, [("emulator-5554", saved_snap)])


if __name__ == "__main__":
    unittest.main()
