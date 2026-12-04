#!/usr/bin/env python3
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
SCRIPTS_DIR = REPO_ROOT / "scripts"
VERIF_DIR = SCRIPTS_DIR / "verification"
for _p in (SCRIPTS_DIR, VERIF_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from harness.budgets import BudgetProvider
from harness.controller import CompletedInvocation, ControllerClient
from harness.failures import InstrumentFault, ProductFailure
from regression.rubric_compiler import compile_criteria
from regression.tools.pixel_heuristics import all_black, capture_failed
from regression.tools.raster import Raster, encode_png
from regression_operation_adapter import OperationContext, RegressionOperationAdapter, ResidentOperationBackend


def _fake_client(lane: str, budgets: BudgetProvider, responder):
    return ControllerClient(lane=lane, budgets=budgets, run=responder)


class E2ENegativeFaultInjectionTests(unittest.TestCase):
    def test_black_and_degenerate_frames_detected_by_l1_heuristics(self) -> None:
        black_png = encode_png(Raster(width=16, height=16, channels=3, samples=bytes(16 * 16 * 3)))
        self.assertIsNotNone(all_black(black_png))
        self.assertIsNone(capture_failed(black_png))
        degen_png = encode_png(Raster(width=1, height=1, channels=3, samples=bytes([255, 255, 255])))
        self.assertIsNotNone(capture_failed(degen_png))

    def test_product_failure_propagated_not_masked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)

            def responder(cmd, timeout):
                doc = {
                    "success": False,
                    "payload": {"playback": {"projectionKind": "RECTANGULAR", "viewPackingKind": "MONO"}},
                    "failure": {
                        "class": "product",
                        "kind": "assertion-mismatch",
                        "evidence": {"diagnosis": "VR180 projection detected as RECTANGULAR/MONO", "observations": []},
                    },
                }
                return CompletedInvocation(returncode=2, stdout=json.dumps(doc), stderr="")

            backend = ResidentOperationBackend(
                budgets=BudgetProvider(timings_directory=t),
                client_factory=lambda lane, budgets: _fake_client(lane, budgets, responder),
            )
            adapter = RegressionOperationAdapter(backend)
            ctx = OperationContext(lane="simulator", assignment_directory=t / "assign", timings_directory=t)
            inv = adapter.invoke("operation:format.apply@2", {"projection": "EQUIRECTANGULAR_180"}, ctx)
            self.assertFalse(inv.result["succeeded"])
            self.assertEqual(inv.result["reason"], "assertion-mismatch")
            self.assertEqual(inv.result["failure"]["class"], "product")

    def test_instrument_fault_raises_typed_exception_and_halts_on_repeat(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)

            def responder(cmd, timeout):
                doc = {
                    "success": False,
                    "payload": {},
                    "failure": {
                        "class": "instrument",
                        "kind": "app-not-running",
                        "evidence": {"diagnosis": "DebugProbeServer refused connection", "observations": []},
                    },
                }
                return CompletedInvocation(returncode=2, stdout=json.dumps(doc), stderr="")

            backend = ResidentOperationBackend(
                budgets=BudgetProvider(timings_directory=t),
                client_factory=lambda lane, budgets: _fake_client(lane, budgets, responder),
            )
            adapter = RegressionOperationAdapter(backend)
            ctx = OperationContext(lane="simulator", assignment_directory=t / "assign", timings_directory=t)
            with self.assertRaises(InstrumentFault) as ctx_err:
                adapter.invoke("operation:diagnostics.playback-state@1", {}, ctx)
            self.assertEqual(ctx_err.exception.kind, "app-not-running")
            self.assertIn("halt", ctx_err.exception.evidence)

    def test_l0_rubric_predicate_rejects_wrong_field_value(self) -> None:
        compiled, _ = compile_criteria(["PlayerUI-menu-subtitles reports isEnabled false"])
        self.assertGreaterEqual(len(compiled), 1)
        pred = compiled[0]
        self.assertEqual(pred.field, "isEnabled")
        self.assertIs(pred.value, False)
        self.assertNotEqual(True, pred.value)


if __name__ == "__main__":
    unittest.main()
