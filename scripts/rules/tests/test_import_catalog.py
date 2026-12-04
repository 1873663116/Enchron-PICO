#!/usr/bin/env python3
from __future__ import annotations

import hashlib
import json
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from regression.core.catalog import load_catalog


class CatalogImportClosureTests(unittest.TestCase):
    def test_catalog_loads_all_promises_and_scenarios(self) -> None:
        draft = load_catalog(REPO_ROOT / "regression")
        self.assertEqual(len(draft.promises), 64)
        self.assertEqual(len(draft.scenarios), 70)
        self.assertEqual(len(draft.operations), 35)
        self.assertEqual(len(draft.oracles), 11)
        self.assertEqual(len(draft.rubrics), 107)
        self.assertEqual(len(draft.facts), 10)
        self.assertEqual(len(draft.journeys), 14)
        self.assertEqual(len(draft.preparations), 28)

    def test_scenario_port_manifest_covers_all_70_scenarios(self) -> None:
        port_path = REPO_ROOT / "config/regression/scenario-port.json"
        data = json.loads(port_path.read_text(encoding="utf-8"))
        self.assertEqual(data["schema"], "enchron-pico.scenario-port@1")
        self.assertEqual(data["totalScenarios"], 70)
        port_ids = {item["id"] for item in data["scenarios"]}
        draft = load_catalog(REPO_ROOT / "regression")
        catalog_ids = {str(s.id) for s in draft.scenarios}
        self.assertEqual(port_ids, catalog_ids)

    def test_semantic_authority_digest_matches_tsv(self) -> None:
        sa = json.loads((REPO_ROOT / "regression/semantic-authority.json").read_text(encoding="utf-8"))
        tsv_path = REPO_ROOT / sa["authority"]["source"]
        self.assertTrue(tsv_path.is_file())
        actual = "sha256:" + hashlib.sha256(tsv_path.read_bytes()).hexdigest()
        self.assertEqual(sa["authority"]["sourceDigest"], actual)
        self.assertFalse(sa["authority"]["runtimeHumanActorAllowed"])
        self.assertEqual(len(sa["decisions"]), 24)


if __name__ == "__main__":
    unittest.main()
