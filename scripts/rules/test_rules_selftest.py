#!/usr/bin/env python3
from __future__ import annotations

import concurrent.futures
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "scripts/rules"))

import verify_zero_product_comments as comments_rule
import verify_gaze_hover_only as gaze_hover_rule
import verify_glass_usage as glass_usage_rule


class StaticGuardsSelfTest(unittest.TestCase):
    def test_strip_strings_ignores_urls_inside_quotes(self) -> None:
        cleaned = comments_rule.strip_strings('val url = "https://example.com/a//b"')
        self.assertNotIn("//", cleaned)

    def test_strip_strings_preserves_trailing_line_comment(self) -> None:
        cleaned = comments_rule.strip_strings('val x = 1 // forbidden')
        self.assertIn("//", cleaned)

    def test_gaze_hover_rule_blocks_hoverable_and_direct_sdk_usage(self) -> None:
        feature_path = Path("feature/playback/src/main/kotlin/Example.kt")
        bad_hoverable = gaze_hover_rule.check_text(feature_path, "Modifier.hoverable(interactionSource)")
        self.assertEqual(len(bad_hoverable), 1)
        bad_enter = gaze_hover_rule.check_text(feature_path, "PointerEventType.Enter -> hovered = true")
        self.assertEqual(len(bad_enter), 1)
        bad_direct_sdk = gaze_hover_rule.check_text(feature_path, "Modifier.spatialHoverEffect()")
        self.assertEqual(len(bad_direct_sdk), 1)
        good_feature = gaze_hover_rule.check_text(feature_path, "Modifier.enchronGazeTrigger(group)")
        self.assertEqual(good_feature, [])
        authority_path = gaze_hover_rule.ALLOWED_HOVER_AUTHORITY
        good_authority = gaze_hover_rule.check_text(authority_path, "Modifier.spatialHoverEffect()")
        self.assertEqual(good_authority, [])
        bad_authority_hoverable = gaze_hover_rule.check_text(authority_path, "Modifier.hoverable(src)")
        self.assertEqual(len(bad_authority_hoverable), 1)

    def test_glass_usage_rule_blocks_raw_glass_and_hardcoded_dark_panels(self) -> None:
        feature_path = Path("feature/playback/src/main/kotlin/Example.kt")
        calls_raw, violations_raw = glass_usage_rule.inspect_source(
            feature_path,
            "fun Sample() { Box(Modifier.backgroundMaterial(true)) }",
        )
        self.assertEqual(len(calls_raw), 1)
        self.assertEqual(calls_raw[0].callee, "backgroundMaterial")
        self.assertEqual(violations_raw, [])

        _, violations_hardcoded = glass_usage_rule.inspect_source(
            feature_path,
            "fun Sample() { Box(Modifier.enchronDarkGlassPanel().background(DesignTokens.Surface.darkGlassPanel)) }",
        )
        self.assertEqual(len(violations_hardcoded), 2)
        self.assertEqual(violations_hardcoded[0].rule, "hardcoded-panel-background")

        calls_wrapper, _ = glass_usage_rule.inspect_source(
            feature_path,
            "fun UnlistedPanel() { Box(Modifier.enchronGlassPanel()) }",
        )
        self.assertEqual(len(calls_wrapper), 1)
        self.assertEqual(calls_wrapper[0].enclosing_function, "UnlistedPanel")
        self.assertEqual(calls_wrapper[0].callee, "enchronGlassPanel")

    def test_all_static_rules_pass_on_repo(self) -> None:
        rules = [
            "scripts/rules/verify_zero_product_comments.py",
            "scripts/rules/verify_design_tokens.py",
            "scripts/rules/verify_gaze_hover_only.py",
            "scripts/rules/verify_glass_usage.py",
            "scripts/rules/verify_debug_boundary.py",
            "scripts/rules/verify_network_security_config.py",
            "scripts/rules/verify_no_private_literals.py",
            "scripts/rules/verify_localization_coverage.py",
        ]
        def _run_rule(rule: str) -> tuple[str, subprocess.CompletedProcess[str]]:
            return rule, subprocess.run(
                [sys.executable, str(REPO_ROOT / rule)],
                cwd=REPO_ROOT,
                capture_output=True,
                text=True,
            )

        with concurrent.futures.ThreadPoolExecutor(max_workers=len(rules)) as pool:
            for rule, res in pool.map(_run_rule, rules):
                self.assertEqual(res.returncode, 0, msg=f"{rule} failed: {res.stdout}\n{res.stderr}")


if __name__ == "__main__":
    unittest.main()
