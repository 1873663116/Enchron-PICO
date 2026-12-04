#!/usr/bin/env python3
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

RULES_DIR = Path(__file__).resolve().parents[1]
if str(RULES_DIR) not in sys.path:
    sys.path.insert(0, str(RULES_DIR))

import prune_test_evidence as pruner


class PruneTestEvidenceTests(unittest.TestCase):
    def test_prunes_oldest_runs_and_preserves_merges(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "TestEvidence"
            for i in range(13):
                run = root / "e2e" / f"20261126T0000{i:02d}Z"
                run.mkdir(parents=True)
                (run / "summary.json").write_text("{}", encoding="utf-8")
            merge = root / "console/merges/20261126T000000Z"
            merge.mkdir(parents=True)
            (merge / "summary.json").write_text("{}", encoding="utf-8")

            result = pruner.apply_prune(root, keep_runs=10)
            self.assertEqual(len(result["kept"]), 10)
            self.assertEqual(len(result["pruned"]), 3)
            self.assertTrue((merge / "summary.json").is_file())
            self.assertEqual(len(list((root / "e2e").iterdir())), 10)


if __name__ == "__main__":
    unittest.main()
