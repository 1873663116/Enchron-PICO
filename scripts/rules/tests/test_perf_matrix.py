#!/usr/bin/env python3
from __future__ import annotations

import contextlib
import io
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[3]
for _extra in (
    REPO_ROOT / "scripts/console",
    REPO_ROOT / "scripts/rules",
    REPO_ROOT / "scripts/verification",
):
    if str(_extra) not in sys.path:
        sys.path.insert(0, str(_extra))

from harness.failures import InstrumentFault
import oracles
import run_perf_baseline
from selector_resolver import SelectorRegistry
import verify_perf_baseline

EXPECTED_59_OP_IDS: frozenset[str] = frozenset(
    {
        "OP-A01",
        "OP-A02",
        "OP-A03",
        "OP-A04",
        "OP-A05",
        "OP-A06",
        "OP-A07",
        "OP-B01",
        "OP-B02",
        "OP-B03",
        "OP-B04",
        "OP-B05",
        "OP-B06",
        "OP-B07",
        "OP-B08",
        "OP-B09",
        "OP-C01",
        "OP-C02",
        "OP-C03",
        "OP-C04",
        "OP-C05",
        "OP-C06",
        "OP-C07",
        "OP-D01",
        "OP-D02",
        "OP-D03",
        "OP-D04",
        "OP-D05",
        "OP-D06",
        "OP-E01",
        "OP-E02",
        "OP-E03",
        "OP-E04",
        "OP-E05",
        "OP-E06",
        "OP-E07",
        "OP-F01",
        "OP-F02",
        "OP-F03",
        "OP-F04",
        "OP-F05",
        "OP-F06",
        "OP-G01",
        "OP-G02",
        "OP-G03",
        "OP-G04",
        "OP-G05",
        "OP-G06",
        "OP-G07",
        "OP-G08",
        "OP-H01",
        "OP-H02",
        "OP-H03",
        "OP-H04",
        "OP-H05",
        "OP-H06",
        "OP-I01",
        "OP-I02",
        "OP-I03",
    }
)

EXPECTED_17_ATRACE_SLICES: frozenset[str] = frozenset(
    {
        "enchron.container.transition",
        "enchron.scene.load",
        "enchron.tidal.updateFrame",
        "enchron.io.read",
        "enchron.io.prefetch",
        "enchron.smb2.pread",
        "enchron.bluray.read",
        "enchron.ffmpeg.demux",
        "enchron.ffmpeg.audioDecode",
        "enchron.codec.queueInput",
        "enchron.codec.dequeueOutput",
        "enchron.codec.flush",
        "enchron.codec.setSurface",
        "enchron.sub.assRender",
        "enchron.sub.textureUpload",
        "enchron.artwork.keyframeDecode",
        "enchron.moonlight.submitFrame",
    }
)


class _StubPerfRunContext(run_perf_baseline.PerfRunContext):
    def verb(self, name: str, args: dict[str, Any] | None = None) -> dict[str, Any]:
        if name == "mock-service":
            return {"success": True, "payload": {"port": 44555, "url": "smb://127.0.0.1:44555"}}
        return {"success": True, "payload": {}}

    def probe(self, probe_verb: str = "playbackProbe", arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        return {
            "commandResult": {"ok": True},
            "nativeLibraries": {"libsmb2Ready": True},
        }


def _make_stub_context(
    *,
    lane: str = "simulator",
    emulator: bool = True,
    space_pro: bool = False,
    host_smb2: bool = False,
    lan_sunshine: bool = False,
) -> _StubPerfRunContext:
    return _StubPerfRunContext(
        root=REPO_ROOT,
        lane=lane,
        profile="quick",
        serial="stub-device",
        package=run_perf_baseline.RELEASE_PACKAGE if lane == "device" else run_perf_baseline.DEBUG_PACKAGE,
        env={},
        selector_registry=SelectorRegistry(REPO_ROOT),
        has_probe=(lane == "simulator"),
        capabilities={
            "emulator": emulator,
            "space-pro": space_pro,
            "host-smb2": host_smb2,
            "lan-sunshine": lan_sunshine,
        },
        capability_reasons={
            "space-pro": "" if space_pro else "missing prerequisite: physical PICO Space Pro headset (lane=device)",
            "host-smb2": "" if host_smb2 else "missing prerequisite: host-smb2 readable SMB2 share/credentials",
            "lan-sunshine": "" if lan_sunshine else "missing prerequisite: pre-paired LAN Sunshine host",
        },
    )


class PerfMatrixAndBaselineRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.matrix = run_perf_baseline.load_perf_matrix(REPO_ROOT)
        self.operations: dict[str, dict[str, Any]] = self.matrix["operations"]

    def test_exact_59_operation_ids_and_17_atrace_slices(self) -> None:
        self.assertEqual(len(EXPECTED_59_OP_IDS), 59)
        self.assertEqual(self.matrix.get("schema"), "enchron-pico.perf-matrix@1")
        self.assertEqual(set(self.operations.keys()), EXPECTED_59_OP_IDS)
        self.assertEqual(len(self.operations), 59)
        self.assertEqual(set(self.matrix.get("atraceSlices") or []), EXPECTED_17_ATRACE_SLICES)
        self.assertEqual(len(self.matrix.get("atraceSlices") or []), 17)

    def test_every_entry_has_valid_schema_selectors_and_distinct_handler(self) -> None:
        valid_families = {"AC-F1", "AC-F2", "AC-F3", "AC-F4", "AC-F5", "AC-F6"}
        valid_classes = {"Class 1", "Class 2", "Class 3", "Class 4"}
        valid_lanes = {"simulator", "device"}
        valid_drivers = {"ui", "probe", "dual"}

        self.assertEqual(set(run_perf_baseline.OPERATION_HANDLERS.keys()), EXPECTED_59_OP_IDS)
        handler_ids = {id(fn) for fn in run_perf_baseline.OPERATION_HANDLERS.values()}
        self.assertEqual(len(handler_ids), 59)

        registry = SelectorRegistry(REPO_ROOT)
        probe_src = (
            REPO_ROOT / "app/src/debug/kotlin/com/xiongzhipeng/enchron/debug/DebugProbeServer.kt"
        ).read_text(encoding="utf-8")
        known_probe_verbs = set(re.findall(r'"([A-Za-z][A-Za-z0-9]*)"\s*(?:,|\s*->)', probe_src))

        for op_id, entry in self.operations.items():
            with self.subTest(op_id=op_id):
                self.assertEqual(entry.get("id"), op_id)
                self.assertEqual(entry.get("domain"), op_id[3])
                self.assertTrue(isinstance(entry.get("title"), str) and entry["title"].strip())
                self.assertIn(entry.get("acceptanceFamily"), valid_families)
                for sec_fam in entry.get("secondaryAcceptanceFamilies") or []:
                    self.assertIn(sec_fam, valid_families)
                self.assertIn(entry.get("loadClass"), valid_classes)
                for sec_cls in entry.get("secondaryLoadClasses") or []:
                    self.assertIn(sec_cls, valid_classes)
                lanes = entry.get("lanes")
                self.assertTrue(isinstance(lanes, list) and len(lanes) >= 1)
                self.assertTrue(set(lanes).issubset(valid_lanes))
                self.assertIn(entry.get("driver"), valid_drivers)
                self.assertTrue(isinstance(entry.get("workProofField"), str) and entry["workProofField"].strip())
                self.assertTrue(isinstance(entry.get("expectedSlices"), list))
                self.assertTrue(set(entry["expectedSlices"]).issubset(EXPECTED_17_ATRACE_SLICES))

                recipe = entry.get("recipe")
                self.assertIn(recipe, run_perf_baseline.OPERATION_HANDLERS)
                self.assertTrue(callable(run_perf_baseline.OPERATION_HANDLERS[recipe]))

                selectors = entry.get("selectors") or {}
                for sk in selectors.get("stringKeys") or []:
                    self.assertEqual(registry.validate_selector_args({"stringKey": sk}), [])
                for sid in selectors.get("semanticIds") or []:
                    self.assertEqual(registry.validate_selector_args({"semanticId": sid}), [])
                for pv in selectors.get("probeVerbs") or []:
                    self.assertIn(pv, known_probe_verbs)

    def test_self_test_leak_catches_synthetic_memory_and_fd_leaks(self) -> None:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = run_perf_baseline.main(["--self-test-leak", "--json"])
        self.assertEqual(rc, 0)
        doc = json.loads(buf.getvalue())
        self.assertTrue(doc["ok"])
        self.assertNotIn("usingSlice3AOracle", doc)
        checks = doc["checks"]
        self.assertEqual(checks["plus2MbPerCycleMemoryLeak"]["verdict"], "HARD_VIOLATION")
        self.assertEqual(checks["sawtoothGcPlus2MbPerCycleLeak"]["verdict"], "HARD_VIOLATION")
        self.assertEqual(checks["plus2FdHandleLeak"]["verdict"], "HARD_VIOLATION")
        self.assertEqual(checks["combinedMemoryAndFdLeak"]["verdict"], "HARD_VIOLATION")
        self.assertEqual(checks["cleanPlateauControl"]["verdict"], "CONVERGED")

        def _broken_evaluator(snapshots: Any, **kwargs: Any) -> oracles.OracleVerdict:
            return oracles.OracleVerdict(
                oracle="perf.resource-slope",
                status="Satisfied",
                summary="broken",
                metrics={"verdict": "CONVERGED"},
            )

        bad_rc, bad_doc = run_perf_baseline.run_self_test_leak(slope_evaluator=_broken_evaluator)
        self.assertNotEqual(bad_rc, 0)
        self.assertFalse(bad_doc["ok"])

    def test_missing_capabilities_produce_blocked_never_converged(self) -> None:
        sim_ctx = _make_stub_context(
            lane="simulator",
            emulator=True,
            space_pro=False,
            host_smb2=False,
            lan_sunshine=False,
        )
        for blocked_id, expected_token in (
            ("OP-G08", "Space Pro"),
            ("OP-I02", "Space Pro"),
            ("OP-I03", "Space Pro"),
            ("OP-H04", "Sunshine"),
            ("OP-H05", "Sunshine"),
            ("OP-C07", "host-smb2"),
        ):
            with self.subTest(op_id=blocked_id):
                rec = run_perf_baseline.execute_single_operation(sim_ctx, self.operations[blocked_id])
                self.assertEqual(rec["verdict"], "BLOCKED")
                self.assertNotEqual(rec["verdict"], "CONVERGED")
                self.assertTrue(isinstance(rec["blockedReason"], str) and len(rec["blockedReason"]) > 0)
                self.assertIn(expected_token, rec["blockedReason"])

        self.assertEqual(
            run_perf_baseline.check_operation_prerequisites(sim_ctx, self.operations["OP-I01"]),
            [],
        )

        dev_no_headset_ctx = _make_stub_context(
            lane="device",
            emulator=False,
            space_pro=False,
            host_smb2=False,
            lan_sunshine=False,
        )
        rec_i01_dev = run_perf_baseline.execute_single_operation(
            dev_no_headset_ctx,
            self.operations["OP-I01"],
        )
        self.assertEqual(rec_i01_dev["verdict"], "BLOCKED")
        self.assertIn("Space Pro", rec_i01_dev["blockedReason"])

        with tempfile.TemporaryDirectory() as td:
            out_path = Path(td) / "offline-baseline.json"
            offline_ctx = _make_stub_context(
                lane="simulator",
                emulator=False,
                space_pro=False,
                host_smb2=False,
                lan_sunshine=False,
            )
            rc, report = run_perf_baseline.run_perf_matrix(
                REPO_ROOT,
                lane="simulator",
                profile="quick",
                output_path=out_path,
                ctx_override=offline_ctx,
                as_json=True,
            )
            self.assertEqual(rc, 0)
            self.assertEqual(report["summary"]["totalOperations"], 59)
            self.assertEqual(report["summary"]["blocked"], 59)
            self.assertEqual(report["summary"]["converged"], 0)
            for op_id, rec in report["operations"].items():
                self.assertEqual(rec["verdict"], "BLOCKED", msg=op_id)
                self.assertTrue(rec["blockedReason"])

    def test_physical_floor_decomposition_ops_filter_and_repeatability(self) -> None:
        trace_sample = {
            "enchronSlicesByName": {
                "enchron.codec.setSurface": {"p50Ms": 4.5},
                "enchron.codec.flush": {"p50Ms": 6.2},
                "enchron.codec.queueInput": {"p50Ms": 3.0},
                "enchron.codec.dequeueOutput": {"p50Ms": 5.5},
                "enchron.container.transition": {"p50Ms": 28.0},
            }
        }
        f1 = run_perf_baseline.compute_physical_floor_ms("AC-F1", trace_payload=trace_sample, os_ipc_ms=18.0)
        f2_local = run_perf_baseline.compute_physical_floor_ms("AC-F2", trace_payload=trace_sample, n_rtt_min=0)
        f2_remote = run_perf_baseline.compute_physical_floor_ms(
            "AC-F2",
            trace_payload=trace_sample,
            n_rtt_min=1,
            rtt_ms=80.0,
            min_bytes=262_144,
            bandwidth_bps=12_000_000.0,
        )
        f3_miss = run_perf_baseline.compute_physical_floor_ms(
            "AC-F3",
            trace_payload=trace_sample,
            miss=True,
            rtt_ms=150.0,
            gop_bytes=262_144,
            bandwidth_bps=12_000_000.0,
            d_gop=2,
        )
        f4_local = run_perf_baseline.compute_physical_floor_ms("AC-F4")
        f4_crypto = run_perf_baseline.compute_physical_floor_ms("AC-F4", n_rtt_min=2, rtt_ms=10.0, crypto_ms=8.0)

        self.assertGreater(f1, 18.0)
        self.assertGreater(f2_remote, f2_local + 80.0)
        self.assertGreater(f3_miss, 150.0)
        self.assertAlmostEqual(f4_local, 11.111, places=3)
        self.assertGreater(f4_crypto, f4_local + 25.0)

        self.assertEqual(run_perf_baseline.parse_ops_filter("op-a01, OP-E03"), ["OP-A01", "OP-E03"])
        with self.assertRaises(ValueError):
            run_perf_baseline.parse_ops_filter("OP-Z99")

        stable_rounds = [
            {"medianMs": 42.0, "rangeMs": 8.5, "errors": 0},
            {"medianMs": 43.2, "rangeMs": 9.0, "errors": 0},
            {"medianMs": 41.8, "rangeMs": 7.5, "errors": 0},
            {"medianMs": 42.5, "rangeMs": 8.0, "errors": 0},
            {"medianMs": 42.9, "rangeMs": 8.8, "errors": 0},
        ]
        rc_ok, doc_ok = run_perf_baseline.evaluate_repeatability_rounds("OP-B04", stable_rounds)
        self.assertEqual(rc_ok, 0)
        self.assertEqual(doc_ok["status"], "Repeatable")

        noisy_rounds = [
            {"medianMs": 40.0, "rangeMs": 4.0, "errors": 0},
            {"medianMs": 95.0, "rangeMs": 5.0, "errors": 0},
            {"medianMs": 42.0, "rangeMs": 4.5, "errors": 0},
        ]
        rc_bad, doc_bad = run_perf_baseline.evaluate_repeatability_rounds("OP-B04", noisy_rounds)
        self.assertNotEqual(rc_bad, 0)
        self.assertEqual(doc_bad["status"], "Indeterminate")

    def test_recovery_policy_stage_media_failure_and_honest_zero_work_proof(self) -> None:
        class _FailStageContext(_StubPerfRunContext):
            def verb(self, name: str, args: dict[str, Any] | None = None) -> dict[str, Any]:
                if name == "media-push":
                    return {"success": False, "payload": {}}
                return super().verb(name, args)

        fail_stage_ctx = _FailStageContext(
            root=REPO_ROOT,
            lane="simulator",
            profile="quick",
            serial="stub-device",
            package=run_perf_baseline.DEBUG_PACKAGE,
            env={},
            selector_registry=SelectorRegistry(REPO_ROOT),
            has_probe=True,
            capabilities={"emulator": True, "space-pro": False, "host-smb2": False, "lan-sunshine": False},
            capability_reasons={},
        )
        with self.assertRaises(InstrumentFault) as cm:
            fail_stage_ctx.stage_media("testmedia:missing/clip.mkv", "perf_missing/clip.mkv")
        self.assertEqual(cm.exception.kind, "contract-mismatch")

        recoveries: list[str] = []

        class _RecordingRecoveryContext(_StubPerfRunContext):
            def verb(self, name: str, args: dict[str, Any] | None = None) -> dict[str, Any]:
                if name == "ensure-session":
                    recoveries.append(name)
                return super().verb(name, args)

        rec_ctx = _RecordingRecoveryContext(
            root=REPO_ROOT,
            lane="simulator",
            profile="quick",
            serial="stub-device",
            package=run_perf_baseline.DEBUG_PACKAGE,
            env={},
            selector_registry=SelectorRegistry(REPO_ROOT),
            has_probe=True,
            capabilities={"emulator": True, "space-pro": False, "host-smb2": False, "lan-sunshine": False},
            capability_reasons={},
        )

        entry_a01 = dict(self.operations["OP-A01"])
        original_a01 = run_perf_baseline.OPERATION_HANDLERS["OP-A01"]
        attempts = {"count": 0}

        def _transient_fault_handler(ctx: run_perf_baseline.PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
            attempts["count"] += 1
            if attempts["count"] == 1:
                raise InstrumentFault("app-not-running", {"diagnosis": "transient crash"})
            return run_perf_baseline._dist_record(
                entry,
                warm_ms=[20.0, 21.0, 20.5],
                t_floor_ms=11.111,
                work_proof=3,
            )

        def _persistent_fault_handler(ctx: run_perf_baseline.PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
            raise InstrumentFault("runner-crashed", {"diagnosis": "deterministic crash"})

        try:
            run_perf_baseline.OPERATION_HANDLERS["OP-A01"] = _transient_fault_handler
            recovered_rec = run_perf_baseline.execute_single_operation(rec_ctx, entry_a01)
            self.assertEqual(attempts["count"], 2)
            self.assertEqual(recoveries, ["ensure-session"])
            self.assertEqual(recovered_rec["verdict"], "CONVERGED")
            self.assertEqual(recovered_rec["errors"], 0)

            recoveries.clear()
            run_perf_baseline.OPERATION_HANDLERS["OP-A01"] = _persistent_fault_handler
            with tempfile.TemporaryDirectory() as td:
                rc_fault, fault_report = run_perf_baseline.run_perf_matrix(
                    REPO_ROOT,
                    lane="simulator",
                    profile="quick",
                    selected_ops=["OP-A01"],
                    output_path=Path(td) / "fault.json",
                    ctx_override=rec_ctx,
                    as_json=True,
                )
            self.assertEqual(rc_fault, 2)
            self.assertEqual(recoveries, ["ensure-session"])
            self.assertEqual(fault_report["summary"]["instrumentFault"], 1)
            self.assertEqual(fault_report["summary"]["errorsTotal"], 1)
            op_fault = fault_report["operations"]["OP-A01"]
            self.assertEqual(op_fault["verdict"], "INSTRUMENT_FAULT")
            self.assertEqual(op_fault["samples"], 0)
            self.assertEqual(op_fault["errors"], 1)
        finally:
            run_perf_baseline.OPERATION_HANDLERS["OP-A01"] = original_a01

        zero_dist = run_perf_baseline._dist_record(
            entry_a01,
            warm_ms=[15.0, 16.0],
            t_floor_ms=11.111,
            work_proof=0,
        )
        self.assertEqual(zero_dist["verdict"], "HARD_VIOLATION")

        smb_doc = run_perf_baseline.resolve_smb2_endpoint(
            REPO_ROOT,
            {"SMB_USER": "alice", "SMB_PASSWORD": "secret"},
        )
        self.assertEqual(smb_doc["user"], "alice")
        self.assertEqual(smb_doc["password"], "secret")

    def test_verify_perf_baseline_enforces_59_op_convergence_and_lane_budgets(self) -> None:
        self.assertAlmostEqual(oracles.frame_budget_ms_for_lane("simulator"), 1000.0 / 60.0, places=3)
        self.assertAlmostEqual(oracles.frame_budget_ms_for_lane("device"), 1000.0 / 90.0, places=3)

        sim_dist = oracles.evaluate_operation_distribution(
            [180.0, 195.0, 190.0],
            acceptance_family="AC-F2",
            t_floor_ms=70.0,
            post_first_main_running_ms=14.2,
            max_enchron_main_running_ms=8.5,
            frame_budget_ms=oracles.frame_budget_ms_for_lane("simulator"),
            perceptual_ceiling_ms=570.0,
        )
        self.assertEqual(sim_dist.metrics["verdict"], "CONVERGED")

        dev_dist = oracles.evaluate_operation_distribution(
            [180.0, 195.0, 190.0],
            acceptance_family="AC-F2",
            t_floor_ms=70.0,
            post_first_main_running_ms=14.2,
            max_enchron_main_running_ms=8.5,
            frame_budget_ms=oracles.frame_budget_ms_for_lane("device"),
            perceptual_ceiling_ms=470.0,
        )
        self.assertEqual(dev_dist.metrics["verdict"], "HARD_VIOLATION")

        sim_burst_ok = oracles.evaluate_burst_latency(
            [45.0, 48.0, 46.0, 201.0],
            single_p50_ms=46.0,
            t_floor_ms=51.0,
            post_first_main_running_ms=8.0,
            frame_budget_ms=oracles.frame_budget_ms_for_lane("simulator"),
            perceptual_p50_ceiling_ms=150.0,
            perceptual_p95_ceiling_ms=350.0,
        )
        self.assertEqual(sim_burst_ok.metrics["verdict"], "CONVERGED")

        sim_burst_fail = oracles.evaluate_burst_latency(
            [45.0, 48.0, 46.0, 480.0],
            single_p50_ms=46.0,
            t_floor_ms=51.0,
            post_first_main_running_ms=8.0,
            frame_budget_ms=oracles.frame_budget_ms_for_lane("simulator"),
            perceptual_p50_ceiling_ms=150.0,
            perceptual_p95_ceiling_ms=350.0,
        )
        self.assertEqual(sim_burst_fail.metrics["verdict"], "WASTE_BOUND")

        sim_allowed_blocked = verify_perf_baseline.derive_allowed_blocked_ops(
            self.operations,
            "simulator",
        )
        self.assertEqual(
            sim_allowed_blocked,
            frozenset({"OP-C07", "OP-G08", "OP-H04", "OP-H05", "OP-I02", "OP-I03"}),
        )
        dev_allowed_blocked = verify_perf_baseline.derive_allowed_blocked_ops(
            self.operations,
            "device",
        )
        self.assertTrue({"OP-C07", "OP-H04", "OP-H05", "OP-I03"}.issubset(dev_allowed_blocked))
        self.assertNotIn("OP-G08", dev_allowed_blocked)
        self.assertNotIn("OP-I02", dev_allowed_blocked)

        ops_map: dict[str, Any] = {}
        for op_id in sorted(EXPECTED_59_OP_IDS):
            if op_id in sim_allowed_blocked:
                ops_map[op_id] = {
                    "id": op_id,
                    "verdict": "BLOCKED",
                    "errors": 0,
                    "workProof": 0,
                    "blockedReason": "missing physical capability",
                }
            else:
                ops_map[op_id] = {
                    "id": op_id,
                    "verdict": "CONVERGED",
                    "errors": 0,
                    "workProof": 5,
                }
        good_doc = {
            "summary": {
                "totalOperations": 59,
                "executedOperations": 53,
                "converged": 53,
                "blocked": 6,
                "hardViolation": 0,
                "wasteBound": 0,
                "instrumentFault": 0,
                "errorsTotal": 0,
            },
            "operations": ops_map,
        }
        self.assertEqual(
            verify_perf_baseline.validate_baseline_document(
                good_doc,
                expected_op_ids=set(EXPECTED_59_OP_IDS),
                allowed_blocked_ops=sim_allowed_blocked,
                label="test-good",
            ),
            [],
        )

        bad_doc = json.loads(json.dumps(good_doc))
        bad_doc["operations"]["OP-A01"]["verdict"] = "BLOCKED"
        bad_doc["operations"]["OP-A01"]["blockedReason"] = ""
        bad_doc["summary"]["converged"] = 52
        bad_doc["summary"]["blocked"] = 7
        errs = verify_perf_baseline.validate_baseline_document(
            bad_doc,
            expected_op_ids=set(EXPECTED_59_OP_IDS),
            allowed_blocked_ops=sim_allowed_blocked,
            label="test-bad",
        )
        self.assertTrue(any("OP-A01 is BLOCKED outside allowed capability set" in e for e in errs))
        self.assertTrue(any("OP-A01 is BLOCKED without blockedReason" in e for e in errs))

        malformed_doc = json.loads(json.dumps(good_doc))
        del malformed_doc["summary"]["hardViolation"]
        malformed_doc["operations"]["OP-A01"]["errors"] = None
        malformed_errs = verify_perf_baseline.validate_baseline_document(
            malformed_doc,
            expected_op_ids=set(EXPECTED_59_OP_IDS),
            allowed_blocked_ops=sim_allowed_blocked,
            label="test-malformed",
        )
        self.assertTrue(any("missing required integer field hardViolation" in e for e in malformed_errs))
        self.assertTrue(any("errors=None is not an integer" in e for e in malformed_errs))


if __name__ == "__main__":
    unittest.main()
