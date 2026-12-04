#!/usr/bin/env python3
from __future__ import annotations

import datetime
import json
import sys
import tempfile
import unittest
from pathlib import Path

CONSOLE_DIR = Path(__file__).resolve().parents[1]
RULES_DIR = Path(__file__).resolve().parents[2] / "rules"
REPO_ROOT = Path(__file__).resolve().parents[3]
for _p in (CONSOLE_DIR, RULES_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import check_known_defects_ratchet as ratchet
import cli
from compile import check_all
import known
import machine
import merge_authority
import merge_evidence_tier
import merge_gate
from model import LoadRefusal
from loader import load_units


class ConsoleAndGovernanceTests(unittest.TestCase):
    def test_missing_terminal_refused_with_c001(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            u = root / "config/console/units/bad.md"
            u.parent.mkdir(parents=True)
            u.write_text('---\n{"id":"bad","layer":3,"actions":[{"verb":"device.snapshot","args":{}}]}\n---\n', encoding="utf-8")
            with self.assertRaises(LoadRefusal) as ctx:
                load_units(root)
            self.assertEqual(ctx.exception.code, "C001")

    def test_unknown_verb_orphan_and_missing_feature_ref(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "config/console/units").mkdir(parents=True)
            (root / "config/console/features").mkdir(parents=True)
            (root / "config/console/units/u1.md").write_text(
                '---\n{"id":"u1","layer":2,"requires":["python"],"actions":[{"verb":"bogus.verb","args":{}}],"terminal":{"kind":"exit"}}\n---\n',
                encoding="utf-8",
            )
            (root / "config/console/features/f1.md").write_text(
                '---\n{"id":"f1","units":["missing-u"]}\n---\n',
                encoding="utf-8",
            )
            findings = check_all(root, "static", machine.synthetic("linux"))
            codes = {code for _, code, _ in findings}
            self.assertIn("C003", codes)
            self.assertIn("C012", codes)
            self.assertIn("C013", codes)

    def test_run_two_units_is_usage_error_and_linux_build_is_exit_4(self) -> None:
        rc_two = cli.main(["--root", str(REPO_ROOT), "--machine", "emulator", "--json", "run", "a", "b"])
        self.assertEqual(rc_two, 2)
        rc_cap = cli.main(["--root", str(REPO_ROOT), "--machine", "linux", "--json", "tier", "build"])
        self.assertEqual(rc_cap, 4)

    def test_merge_gate_four_states_and_expiry_enforcement(self) -> None:
        self.assertEqual(merge_gate.classify_merge([], set(), set()), ("green", 0))
        self.assertEqual(merge_gate.classify_merge(["static:x"], {"static:x"}, set()), ("yellow", 0))
        self.assertEqual(merge_gate.classify_merge(["static:y"], set(), {"static:y"}), ("override", 0))
        self.assertEqual(merge_gate.classify_merge(["static:z"], set(), set()), ("red", 1))
        self.assertEqual(merge_gate.classify_merge(["build:apk"], {"build:apk"}, {"build:apk"}, has_build_failure=True), ("red", 1))

        today = datetime.date(2026, 12, 3)
        self.assertTrue(known.is_expired({"signature": "a", "expiresOn": "2026-12-02"}, today=today))
        self.assertFalse(known.is_expired({"signature": "a", "expiresOn": "2026-12-04"}, today=today))
        self.assertTrue(known.is_expired({"signature": "a"}, today=today))

    def test_merge_gate_requires_e2e_summary(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ok, fails, _ = merge_gate.check_e2e_summary(Path(tmp))
            self.assertFalse(ok)
            self.assertIn("e2e:missing_summary", fails)

    def test_known_defects_ratchet_rejects_growth_and_expiry(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            p = root / "config/regression/known_defects.json"
            p.parent.mkdir(parents=True)
            p.write_text(json.dumps({"defects": [{"id": "d1", "expiresOn": "2025-01-01"}]}), encoding="utf-8")
            violations = ratchet.check_repository(root, today=datetime.date(2026, 12, 3))
            self.assertTrue(any("ratchet exceeded" in v for v in violations))
            self.assertTrue(any("expired" in v for v in violations))

    def test_merge_evidence_tier_and_authority_roundtrip(self) -> None:
        self.assertEqual(merge_evidence_tier.classify_path("docs/TEST_INFRASTRUCTURE.md").tier, "W0")
        self.assertEqual(merge_evidence_tier.classify_path("scripts/rules/verify_upstream_parity.py").tier, "W1")
        self.assertEqual(merge_evidence_tier.classify_path("feature/media-library/src/test/FooTest.kt").tier, "W1")
        self.assertEqual(merge_evidence_tier.classify_path("feature/media-library/src/main/Foo.kt").tier, "W2")
        self.assertEqual(merge_evidence_tier.classify_path("core/playback-core/src/main/Bar.kt").tier, "W3")

        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp)
            ev_sum = t / "summary.json"
            ev_sum.write_text(json.dumps({"verdict": "passed"}), encoding="utf-8")
            sim_dir = t / "sim"
            sim_dir.mkdir()
            (sim_dir / "e2e.json").write_text("{}", encoding="utf-8")
            sp_dir = t / "spatial"
            sp_dir.mkdir()
            (sp_dir / "frame.png").write_bytes(b"png")

            receipt = merge_authority.generate_receipt(
                REPO_ROOT,
                "HEAD~1..HEAD",
                ["bug-fix"],
                [
                    f"verification-green={ev_sum}",
                    f"simulator-e2e={sim_dir}",
                    f"spatial-e2e={sp_dir}",
                ],
            )
            rpath = t / "run-receipt.json"
            rpath.write_text(merge_authority.canonical_json(receipt), encoding="utf-8")
            merge_authority.verify_receipt(REPO_ROOT, rpath)

            ev_sum.write_text(json.dumps({"verdict": "passed", "tampered": True}), encoding="utf-8")
            with self.assertRaises(merge_authority.AuthorityError):
                merge_authority.verify_receipt(REPO_ROOT, rpath)


if __name__ == "__main__":
    unittest.main()
