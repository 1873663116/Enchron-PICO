#!/usr/bin/env python3
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "scripts/rules"))

import verify_zero_product_comments as comments_rule


class StaticGuardsSelfTest(unittest.TestCase):
    def test_strip_strings_ignores_urls_inside_quotes(self) -> None:
        cleaned = comments_rule.strip_strings('val url = "https://example.com/a//b"')
        self.assertNotIn("//", cleaned)

    def test_strip_strings_preserves_trailing_line_comment(self) -> None:
        cleaned = comments_rule.strip_strings('val x = 1 // forbidden')
        self.assertIn("//", cleaned)

    def test_all_six_static_rules_pass_on_repo(self) -> None:
        rules = [
            "scripts/rules/verify_zero_product_comments.py",
            "scripts/rules/verify_design_tokens.py",
            "scripts/rules/verify_debug_boundary.py",
            "scripts/rules/verify_network_security_config.py",
            "scripts/rules/verify_no_private_literals.py",
            "scripts/rules/verify_localization_coverage.py",
        ]
        for rule in rules:
            res = subprocess.run(
                [sys.executable, str(REPO_ROOT / rule)],
                cwd=REPO_ROOT,
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, msg=f"{rule} failed: {res.stdout}\n{res.stderr}")


if __name__ == "__main__":
    unittest.main()
