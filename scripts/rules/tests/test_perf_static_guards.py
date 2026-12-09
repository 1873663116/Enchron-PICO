#!/usr/bin/env python3
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
for extra in (REPO_ROOT / "scripts/console", REPO_ROOT / "scripts/rules", REPO_ROOT / "scripts/verification"):
    if str(extra) not in sys.path:
        sys.path.insert(0, str(extra))

import harness_primitives_gate
import static_tier
import verify_design_tokens
import verify_gaze_hover_only
import verify_glass_usage
import verify_guard_selftests
import verify_zero_product_comments


def _reference_mask_kotlin_noncode(source: str) -> str:
    characters = list(source)
    index = 0
    length = len(source)
    while index < length:
        if source.startswith("//", index):
            while index < length and source[index] != "\n":
                characters[index] = " "
                index += 1
            continue
        if source.startswith("/*", index):
            depth = 1
            characters[index] = characters[index + 1] = " "
            index += 2
            while index < length and depth:
                if source.startswith("/*", index):
                    characters[index] = characters[index + 1] = " "
                    depth += 1
                    index += 2
                elif source.startswith("*/", index):
                    characters[index] = characters[index + 1] = " "
                    depth -= 1
                    index += 2
                else:
                    if source[index] != "\n":
                        characters[index] = " "
                    index += 1
            continue
        if source.startswith('"""', index):
            for masked_index in range(index, index + 3):
                characters[masked_index] = " "
            index += 3
            while index < length:
                if source.startswith('"""', index):
                    for masked_index in range(index, index + 3):
                        characters[masked_index] = " "
                    index += 3
                    break
                if source[index] != "\n":
                    characters[index] = " "
                index += 1
            continue
        if source[index] == '"':
            characters[index] = " "
            index += 1
            while index < length:
                if source[index] == "\\":
                    characters[index] = " "
                    index += 1
                    if index < length:
                        if source[index] != "\n":
                            characters[index] = " "
                        index += 1
                    continue
                if source[index] == '"':
                    characters[index] = " "
                    index += 1
                    break
                if source[index] != "\n":
                    characters[index] = " "
                index += 1
            continue
        index += 1
    return "".join(characters)


class StaticGuardsPerformanceAndEquivalenceTest(unittest.TestCase):
    def test_mask_kotlin_noncode_matches_reference_on_edge_cases(self) -> None:
        samples = [
            'val url = "https://example.com/a/*b*/" + """triple\n//keep\n"quote"\n""" // tail\nfun f() {}',
            '/* outer /* nested */ still comment\nline2 */ val x = "a\\\"b\\\\"\n',
            'fun clean() { Modifier.enchronGlassPanel() }',
            'val unclosed = "abc\\',
            '/* unclosed nested /* inner */ still open',
            'val raw = """unclosed\nmultiline',
        ]
        for text in samples:
            self.assertEqual(
                verify_glass_usage.mask_kotlin_noncode(text),
                _reference_mask_kotlin_noncode(text),
            )

    def test_mask_kotlin_noncode_matches_reference_on_repo_glass_files(self) -> None:
        for path in verify_glass_usage.production_kotlin_sources(REPO_ROOT):
            text = path.read_text(encoding="utf-8")
            if verify_glass_usage.ANY_GLASS_TOKEN_PATTERN.search(text) is not None:
                self.assertEqual(
                    verify_glass_usage.mask_kotlin_noncode(text),
                    _reference_mask_kotlin_noncode(text),
                    msg=f"mask mismatch in {path}",
                )

    def test_zero_product_comments_detects_line_and_block_comments_but_allows_urls(self) -> None:
        self.assertEqual(
            verify_zero_product_comments.strip_strings('val u = "https://a.b/c"'),
            'val u = ""',
        )
        self.assertIn("//", verify_zero_product_comments.strip_strings('val x = 1 // bad'))
        self.assertIn("/*", verify_zero_product_comments.strip_strings('val x = /* bad */ 1'))

    def test_design_tokens_combined_prefilter_matches_every_raw_pattern(self) -> None:
        positives = [
            "val a = 12.dp",
            "val b = 14.5.sp",
            "val c = Color(0xFFFFFFFF)",
            "val d = RoundedCornerShape(8)",
        ]
        for sample in positives:
            self.assertIsNotNone(verify_design_tokens.COMBINED_RAW_PATTERN.search(sample))
            self.assertTrue(any(p.search(sample) for _, p in verify_design_tokens.RAW_PATTERNS))
        negatives = [
            "val a = DesignTokens.Spacing.md",
            "val b = foo12.dp",
            "val c = MyColor(1)",
        ]
        for sample in negatives:
            self.assertIsNone(verify_design_tokens.COMBINED_RAW_PATTERN.search(sample))
            self.assertFalse(any(p.search(sample) for _, p in verify_design_tokens.RAW_PATTERNS))

    def test_gaze_hover_prefilter_equivalence(self) -> None:
        feature = Path("feature/playback/src/main/kotlin/Sample.kt")
        self.assertEqual(verify_gaze_hover_only.check_text(feature, "val ok = 1\nfun f() {}"), [])
        self.assertEqual(
            len(verify_gaze_hover_only.check_text(feature, "Modifier.hoverable(src)\nModifier.spatialHoverEffect()")),
            2,
        )
        self.assertEqual(
            verify_gaze_hover_only.check_text(
                verify_gaze_hover_only.ALLOWED_HOVER_AUTHORITY,
                "Modifier.spatialHoverEffect()",
            ),
            [],
        )

    def test_glass_usage_prefilter_skips_unrelated_and_catches_violations(self) -> None:
        path = Path("feature/playback/src/main/kotlin/Sample.kt")
        self.assertEqual(verify_glass_usage.inspect_source(path, "fun A() { val x = 1 }"), ((), []))
        calls, violations = verify_glass_usage.inspect_source(
            path,
            "fun A() { Modifier.enchronGlassPanel(); val x = darkGlassPanel }",
        )
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0].enclosing_function, "A")
        self.assertEqual(len(violations), 1)
        self.assertEqual(violations[0].rule, "hardcoded-panel-background")

    def test_static_tier_parallel_preserves_deterministic_order_and_schema(self) -> None:
        expected_names = [name for name, _ in static_tier.active_rules(REPO_ROOT, code_only=True)]
        code, payload = static_tier.run_static(REPO_ROOT, code_only=True, gate=False, as_json=True)
        self.assertEqual(code, 0)
        self.assertEqual(payload["verdict"], "passed")
        self.assertEqual(payload["mode"], "code-only")
        self.assertEqual([c["name"] for c in payload["checks"]], expected_names)
        evidence = json.loads((REPO_ROOT / "TestEvidence/console/static/code-only.json").read_text(encoding="utf-8"))
        self.assertEqual([c["name"] for c in evidence["checks"]], expected_names)

    def test_guard_selftests_parallel_and_dir_cache_pass(self) -> None:
        ok, failures, count = verify_guard_selftests.run_selftests(REPO_ROOT)
        self.assertTrue(ok, msg=f"guard selftests failed: {failures}")
        self.assertGreaterEqual(count, 25)

    def test_harness_primitives_gate_passes_with_bench_script(self) -> None:
        violations = harness_primitives_gate.check_repository(REPO_ROOT)
        self.assertEqual(violations, [])

    def test_link_tree_except_copies_materialized_and_links_rest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dst = Path(tmp) / "repo"
            cache = verify_guard_selftests._DirSnapshotCache(REPO_ROOT)
            verify_guard_selftests._link_tree_except(
                REPO_ROOT,
                dst,
                {"scripts/rules/verify_design_tokens.py"},
                dir_cache=cache,
            )
            mat = dst / "scripts/rules/verify_design_tokens.py"
            self.assertTrue(mat.is_file() and not mat.is_symlink())
            other = dst / "scripts/rules/verify_glass_usage.py"
            self.assertTrue(other.is_symlink())

    def test_fingerprint_paths_detects_edit_add_delete_and_ignores_build(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "app/src/main"
            src.mkdir(parents=True)
            f1 = src / "A.kt"
            f1.write_text("val a = 1\n", encoding="utf-8")
            fp1 = static_tier.fingerprint_paths(root, ("app",))

            bld = root / "app/build/tmp"
            bld.mkdir(parents=True)
            (bld / "artifact.bin").write_bytes(b"1234")
            self.assertEqual(fp1, static_tier.fingerprint_paths(root, ("app",)))

            f1.write_text("val a = 123\n", encoding="utf-8")
            fp2 = static_tier.fingerprint_paths(root, ("app",))
            self.assertNotEqual(fp1, fp2)

            f2 = src / "B.kt"
            f2.write_text("val b = 2\n", encoding="utf-8")
            fp3 = static_tier.fingerprint_paths(root, ("app",))
            self.assertNotEqual(fp2, fp3)

            f2.unlink()
            fp4 = static_tier.fingerprint_paths(root, ("app",))
            self.assertEqual(fp2, fp4)


if __name__ == "__main__":
    unittest.main()
