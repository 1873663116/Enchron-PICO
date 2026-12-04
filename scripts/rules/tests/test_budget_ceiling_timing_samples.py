#!/usr/bin/env python3
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

VERIF_DIR = Path(__file__).resolve().parents[2] / "verification"
if str(VERIF_DIR) not in sys.path:
    sys.path.insert(0, str(VERIF_DIR))

from harness.budgets import BudgetProvider, PROVISIONAL_CEILING_VERBS
from harness.failures import InstrumentFault


class BudgetCeilingTimingSamplesTests(unittest.TestCase):
    def test_provisional_wait_verb_uses_ceiling_until_five_samples(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            provider = BudgetProvider(timings_directory=Path(tmp))
            verb = sorted(PROVISIONAL_CEILING_VERBS)[0]
            first = provider.budget("simulator", verb)
            self.assertGreaterEqual(first.seconds, 5.0)
            for idx in range(5):
                provider.record_sample("simulator", verb, 4.0 + idx * 0.5, censored=False)
            derived = provider.budget("simulator", verb)
            self.assertIn("n=5", derived.provenance)
            self.assertGreaterEqual(derived.seconds, 5.0)

    def test_undeclared_verb_raises_budget_undeclared(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            provider = BudgetProvider(timings_directory=Path(tmp))
            with self.assertRaises(InstrumentFault) as ctx:
                provider.budget("simulator", "nonexistent-verb-xyz")
            self.assertEqual(ctx.exception.kind, "budget-undeclared")


if __name__ == "__main__":
    unittest.main()
