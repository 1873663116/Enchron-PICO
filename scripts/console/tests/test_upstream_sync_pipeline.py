#!/usr/bin/env python3
from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parents[1]
SCRIPTS_DIR = Path(__file__).resolve().parents[2]
RULES_DIR = SCRIPTS_DIR / "rules"
REPO_ROOT = SCRIPTS_DIR.parent
for _p in (CONSOLE_DIR, SCRIPTS_DIR, RULES_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from regression import write_set
import upstream_common as uc
import upstream_plan
import upstream_promote
import upstream_snapshot
import upstream_triage
import verify_upstream_ledger


def _git_init_repo(repo: Path) -> None:
    repo.mkdir(parents=True, exist_ok=True)
    uc.run_git(repo, ["init", "-b", "main"], check=True)
    uc.run_git(repo, ["config", "user.email", "test@example.com"], check=True)
    uc.run_git(repo, ["config", "user.name", "Test Bot"], check=True)


def _git_commit_all(repo: Path, message: str) -> str:
    uc.run_git(repo, ["add", "-A"], check=True)
    uc.run_git(repo, ["commit", "-m", message], check=True)
    sha = uc.git_rev_parse(repo, "HEAD")
    assert sha is not None
    return sha


def _write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class UpstreamSyncPipelineTests(unittest.TestCase):
    def _build_fixture(self, tmp_path: Path) -> tuple[Path, Path, str]:
        up = tmp_path / "upstream"
        down = tmp_path / "downstream"
        _git_init_repo(up)

        _write_text(up / "AGENTS.md", "# Upstream Agents\n")
        _write_text(up / "README.md", "# Upstream Readme\n")
        _write_text(up / "Regression/promises/clean-state-playback.md", "Clean state promise v1.\n")
        _write_text(up / "Regression/promises/media-import.md", "Media import promise v1.\n")
        _write_text(up / "Scripts/rules/old_rule.py", "print('old')\n")
        _write_text(up / "Apps/Enchron/Resources/Localizable.xcstrings", '{"strings": {"ok": {}}}\n')
        _write_text(
            up / "Modules/MediaSource/SourceEngine.swift",
            "import Foundation\n\nstruct SourceEngine {\n    func chunkSize() -> Int { 4096 }\n}\n",
        )
        _write_text(
            up / "Modules/MediaServer/ServerClient.swift",
            "import Foundation\n\nstruct ServerClient {\n    func alpha() -> Int { 1 }\n    func beta() -> Int { 2 }\n}\n",
        )
        _write_text(
            up / "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/PlaybackFFmpegBridge.h",
            "typedef enum { PBFFmpegReadResultSample = 0 } PBFFmpegReadResult;\n",
        )
        _write_text(
            up / "Tests/MediaSourceTests/SourceEngineTests.swift",
            "import Testing\n\n@Test func chunkSizeDefault() {}\n@Test func chunkSizeBounds() {}\n",
        )
        _write_text(up / "Packages/OceanEnvironment/Wave.swift", "struct Wave {}\n")

        c0 = _git_commit_all(up, "Initial upstream baseline")

        down.mkdir(parents=True, exist_ok=True)
        shutil.copy2(REPO_ROOT / "config/upstream/box-map.json", down / "box-map-tmp.json")
        (down / "config/upstream/test-oracle").mkdir(parents=True, exist_ok=True)
        shutil.move(str(down / "box-map-tmp.json"), str(down / "config/upstream/box-map.json"))
        shutil.copy2(REPO_ROOT / "scripts/rules/verify_upstream_parity.py", down / "verify_tmp.py")
        (down / "scripts/rules").mkdir(parents=True, exist_ok=True)
        shutil.move(str(down / "verify_tmp.py"), str(down / "scripts/rules/verify_upstream_parity.py"))

        _write_text(down / "regression/promises/clean-state-playback.md", "Clean state promise v1.\n")
        _write_text(down / "regression/promises/media-import.md", "PICO localized media import.\n")
        _write_text(down / "scripts/rules/old_rule.py", "print('old')\n")
        (down / "formal").mkdir(parents=True, exist_ok=True)

        promise_sha = uc.sha256_file(down / "regression/promises/clean-state-playback.md")
        old_rule_sha = uc.sha256_file(down / "scripts/rules/old_rule.py")

        parity = {
            "schema": "enchron-pico.upstream-parity@1",
            "upstreamCommit": c0,
            "trackedRoots": ["regression/promises"],
            "workflowRoots": ["formal"],
            "companionManifests": [
                "config/upstream/ledger.json",
                "config/upstream/native-contract.json",
                "config/upstream/native-sources.json",
                "config/upstream/ratchet.json",
            ],
            "entries": [
                {
                    "path": "regression/promises/clean-state-playback.md",
                    "category": "byte-identical",
                    "upstreamPath": "Regression/promises/clean-state-playback.md",
                    "sha256": promise_sha,
                },
                {
                    "path": "regression/promises/media-import.md",
                    "category": "declared-diff",
                    "upstreamPath": "Regression/promises/media-import.md",
                    "reason": "PICO localized import",
                },
                {
                    "path": "scripts/rules/old_rule.py",
                    "category": "byte-identical",
                    "upstreamPath": "Scripts/rules/old_rule.py",
                    "sha256": old_rule_sha,
                },
            ],
        }
        uc.write_json(down / "config/upstream/parity.json", parity)
        uc.write_json(
            down / "config/upstream/ledger.json",
            {
                "schema": "enchron-pico.upstream-ledger@1",
                "state": "SYNCED",
                "promotedCommit": c0,
                "updatedAt": "2026-12-08T10:00:00Z",
                "history": [
                    {
                        "commit": c0,
                        "action": "anchor",
                        "at": "2026-12-08T10:00:00Z",
                        "note": "Initial synthetic anchor",
                    }
                ],
            },
        )
        uc.write_json(
            down / "config/upstream/native-contract.json",
            {
                "schema": "enchron-pico.upstream-native-contract@1",
                "upstreamCommit": c0,
                "headers": [
                    {
                        "upstreamPath": "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/PlaybackFFmpegBridge.h",
                        "sha256": "0" * 64,
                    }
                ],
                "enums": [],
                "structs": [],
            },
        )
        uc.write_json(
            down / "config/upstream/native-sources.json",
            {
                "schema": "enchron-pico.upstream-native-sources@1",
                "upstreamCommit": c0,
                "tierA": [],
                "tierB": [],
                "tierC": [],
            },
        )
        uc.write_json(
            down / "config/upstream/ratchet.json",
            {
                "schema": "enchron-pico.upstream-ratchet@1",
                "upstreamCommit": c0,
                "maxGapOpenBySuite": {"media-source": 2},
                "maxDeferredOrNaByCategory": {"apple-framework": 0},
                "maxUnusedLocalizationKeys": 0,
                "maxHardcodedUiStringLiterals": 0,
                "maxAbsentSurfaces": 0,
            },
        )
        uc.write_json(
            down / "config/upstream/test-oracle/media-source.json",
            {
                "schema": "enchron-pico.upstream-test-oracle@1",
                "upstreamCommit": c0,
                "suite": "media-source",
                "gradleModule": ":core:media-source",
                "upstreamDirs": ["Tests/MediaSourceTests"],
                "picoLocalTests": [],
                "tests": [
                    {
                        "id": "Tests/MediaSourceTests/SourceEngineTests.swift::chunkSizeDefault",
                        "upstreamFile": "Tests/MediaSourceTests/SourceEngineTests.swift",
                        "testName": "chunkSizeDefault",
                        "classification": "pure-domain",
                        "status": "gap-open",
                    }
                ],
            },
        )
        return up, down, c0

    def test_repo_box_map_write_scopes_globally_disjoint(self) -> None:
        plan = upstream_plan.validate_box_map_disjoint(REPO_ROOT)
        self.assertEqual(plan.conflicts(), ())
        boxes = upstream_plan.load_box_map(REPO_ROOT)
        no_dep_plan = write_set.WritePlan.parse(
            {
                "version": 1,
                "tasks": [
                    {"id": bid, "dependsOn": [], "writes": list(entry["writes"])}
                    for bid, entry in boxes.items()
                ],
            }
        )
        self.assertEqual(no_dep_plan.conflicts(), ())

    def test_repo_ledger_verification_passes(self) -> None:
        self.assertEqual(verify_upstream_ledger.verify_ledger(REPO_ROOT), [])

    def test_full_snapshot_triage_plan_promote_and_rollback_lifecycle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            up, down, c0 = self._build_fixture(Path(tmp))

            _write_text(
                up / "Modules/MediaSource/SourceEngine.swift",
                "import Foundation\n\nstruct SourceEngine {\n    func chunkSize() -> Int { 8192 }\n}\n",
            )
            _write_text(
                up / "Modules/MediaServer/ServerClient.swift",
                "import Foundation\n\n// MARK: Reordered\nstruct ServerClient {\n    func beta() -> Int { 2 }\n    func alpha() -> Int { 1 }\n}\n",
            )
            (up / "Scripts/rules/old_rule.py").unlink()
            _write_text(up / "AGENTS.md", "# Upstream Agents v2\n")
            _write_text(up / "Regression/promises/media-import.md", "Media import promise v2.\n")
            _write_text(
                up / "Tests/MediaSourceTests/SourceEngineTests.swift",
                "import Testing\n\n@Test func chunkSizeDefault() {}\n",
            )
            _write_text(up / "Packages/OceanEnvironment/Wave.swift", "struct Wave { let h = 1 }\n")
            _write_text(
                up / "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/PlaybackFFmpegBridge.h",
                "typedef enum { PBFFmpegReadResultSample = 0, PBFFmpegReadResultEnd = 1 } PBFFmpegReadResult;\n",
            )
            c1 = _git_commit_all(up, "Update media source, contract, refactor server, retire old rule")

            snap = upstream_snapshot.collect_snapshot(down, up)
            self.assertEqual(snap["baseCommit"], c0)
            self.assertEqual(snap["upstreamHead"], c1)
            self.assertTrue(snap["ancestorContinuous"])
            self.assertEqual(snap["upstreamCommitLag"], 1)
            self.assertEqual(snap["pendingCommits"][0]["sha"], c1)

            triage = upstream_triage.triage_commit(down, c1, up)
            self.assertEqual(triage["schema"], "enchron-pico.upstream-triage@1")
            self.assertEqual(triage["state"], "NEEDS_OWNER")
            by_path = {it["path"]: it for it in triage["items"]}
            self.assertEqual(by_path["Modules/MediaSource/SourceEngine.swift"]["classification"], "behavior")
            self.assertEqual(by_path["Modules/MediaServer/ServerClient.swift"]["classification"], "refactor")
            self.assertEqual(by_path["Modules/MediaServer/ServerClient.swift"]["status"], "skipped")
            self.assertEqual(by_path["Scripts/rules/old_rule.py"]["classification"], "infra-retired")
            self.assertEqual(by_path["AGENTS.md"]["classification"], "infra")
            self.assertEqual(by_path["Packages/OceanEnvironment/Wave.swift"]["classification"], "ignore")
            self.assertEqual(by_path["Packages/OceanEnvironment/Wave.swift"]["status"], "skipped")
            self.assertEqual(
                by_path["Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/PlaybackFFmpegBridge.h"][
                    "classification"
                ],
                "behavior",
            )
            trigger_ids = {t["id"] for t in triage["triggers"]}
            self.assertIn("TRIGGER-UPSTREAM-GOVERNANCE", trigger_ids)
            self.assertIn("TRIGGER-DECLARED-DIFF", trigger_ids)
            self.assertIn("TRIGGER-NA-INCREASE", trigger_ids)

            self.assertEqual(verify_upstream_ledger.verify_ledger(down), [])

            plan = upstream_plan.plan_commit(down, c1, up)
            self.assertTrue(plan["safe"])
            self.assertFalse(plan["noOp"])
            self.assertEqual(plan["conflicts"], [])
            box_ids = [b["id"] for w in plan["waves"] for b in w["boxes"]]
            self.assertIn("media-source", box_ids)
            self.assertIn("native-media", box_ids)
            self.assertIn("governance-and-regression", box_ids)
            self.assertNotIn("media-server", box_ids)
            self.assertLess(box_ids.index("media-source"), box_ids.index("native-media"))

            uc.run_git(up, ["checkout", "-b", "diverged", c0], check=True)
            _write_text(up / "README.md", "# Diverged\n")
            c_div = _git_commit_all(up, "Diverged branch commit")
            uc.run_git(up, ["checkout", "main"], check=True)
            bad_anc = upstream_promote.promote_commit(down, c_div, up, skip_merge_check=True)
            self.assertFalse(bad_anc["ok"])

            bad_open = upstream_promote.promote_commit(down, c1, up, skip_merge_check=True)
            self.assertFalse(bad_open["ok"])
            self.assertTrue(any("unclosed-triage-item" in e for e in bad_open["errors"]))
            self.assertTrue(any("unresolved-owner-trigger" in e for e in bad_open["errors"]))
            self.assertTrue(any("manifest-not-rehashed" in e for e in bad_open["errors"]))

            triage_file = down / "config/upstream/triage" / f"{c1[:8]}.json"
            tdoc = uc.load_json(triage_file)
            for it in tdoc["items"]:
                if it["classification"] not in ("refactor", "ignore"):
                    it["status"] = "closed"
            for trig in tdoc["triggers"]:
                trig["resolved"] = True
            uc.write_json(triage_file, tdoc)

            retriage = upstream_triage.triage_commit(down, c1, up)
            self.assertEqual(retriage["state"], "TRIAGED")
            self.assertTrue(
                all(
                    it["status"] in ("closed", "skipped")
                    for it in retriage["items"]
                )
            )

            not_rehashed = upstream_promote.promote_commit(down, c1, up, skip_merge_check=True)
            self.assertFalse(not_rehashed["ok"])
            self.assertTrue(any("manifest-not-rehashed" in e for e in not_rehashed["errors"]))

            parity_doc = uc.load_json(down / "config/upstream/parity.json")
            parity_doc["entries"] = [
                e for e in parity_doc["entries"] if e["path"] != "scripts/rules/old_rule.py"
            ]
            uc.write_json(down / "config/upstream/parity.json", parity_doc)

            for rel in (
                "config/upstream/native-contract.json",
                "config/upstream/native-sources.json",
                "config/upstream/ratchet.json",
                "config/upstream/test-oracle/media-source.json",
            ):
                mdoc = uc.load_json(down / rel)
                mdoc["upstreamCommit"] = c1
                uc.write_json(down / rel, mdoc)

            _write_text(down / ".scratch/console/merge-gate/status.txt", "Merge-gate: red\n")
            red_res = upstream_promote.promote_commit(down, c1, up)
            self.assertFalse(red_res["ok"])
            self.assertTrue(any("merge-gate-blocked" in e for e in red_res["errors"]))

            _write_text(down / ".scratch/console/merge-gate/status.txt", "Merge-gate: YELLOW_ENV\n")
            yel_res = upstream_promote.promote_commit(down, c1, up)
            self.assertFalse(yel_res["ok"])
            self.assertTrue(any("merge-gate-blocked" in e for e in yel_res["errors"]))

            _write_text(down / ".scratch/console/merge-gate/status.txt", "Merge-gate: green\n")
            dry_res = upstream_promote.promote_commit(down, c1, up, dry_run=True)
            self.assertTrue(dry_res["ok"])
            self.assertEqual(uc.load_json(down / "config/upstream/ledger.json")["promotedCommit"], c0)

            ok_res = upstream_promote.promote_commit(down, c1, up)
            self.assertTrue(ok_res["ok"], ok_res)
            self.assertEqual(ok_res["promotedCommit"], c1)
            self.assertEqual(ok_res["state"], "SYNCED")
            self.assertEqual(uc.load_json(down / "config/upstream/parity.json")["upstreamCommit"], c1)
            self.assertEqual(uc.load_json(down / "config/upstream/ledger.json")["promotedCommit"], c1)
            self.assertEqual(verify_upstream_ledger.verify_ledger(down), [])

            non_anc_after = upstream_promote.promote_commit(down, c_div, up, skip_merge_check=True)
            self.assertFalse(non_anc_after["ok"])
            self.assertTrue(any("non-ancestor-commit" in e for e in non_anc_after["errors"]))

            rb1 = upstream_promote.promote_commit(down, c1, up, rollback=True)
            self.assertTrue(rb1["ok"], rb1)
            self.assertFalse(rb1["alreadyRolledBack"])
            self.assertEqual(rb1["promotedCommit"], c0)
            self.assertEqual(rb1["state"], "TRIAGED")
            self.assertEqual(uc.load_json(down / "config/upstream/parity.json")["upstreamCommit"], c0)
            self.assertEqual(uc.load_json(down / "config/upstream/ledger.json")["state"], "TRIAGED")
            self.assertEqual(verify_upstream_ledger.verify_ledger(down), [])

            rb2 = upstream_promote.promote_commit(down, c1, up, rollback=True)
            self.assertTrue(rb2["ok"])
            self.assertTrue(rb2["alreadyRolledBack"])
            self.assertEqual(rb2["promotedCommit"], c0)

            repromote = upstream_promote.promote_commit(down, c1, up)
            self.assertTrue(repromote["ok"], repromote)
            self.assertEqual(repromote["promotedCommit"], c1)
            self.assertEqual(repromote["state"], "SYNCED")

    def test_pure_refactor_commit_yields_noop_plan_and_pico_local_record(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            up, down, _ = self._build_fixture(Path(tmp))
            _write_text(
                up / "Modules/MediaSource/SourceEngine.swift",
                "import Foundation\n\n// Pure comment tweak\nstruct SourceEngine {\n    func chunkSize() -> Int { 4096 }\n}\n",
            )
            c_ref = _git_commit_all(up, "Comment only refactor")
            triage = upstream_triage.triage_commit(down, c_ref, up)
            self.assertEqual(triage["counts"]["refactor"], 1)
            plan = upstream_plan.plan_commit(down, c_ref, up)
            self.assertTrue(plan["noOp"])
            self.assertTrue(plan["safe"])
            self.assertEqual(plan["waves"], [])

            local = upstream_triage.record_pico_local(
                down,
                "mediacodec-hdr-fix",
                "Guard MediaCodec HDR10 metadata on PICO OS 6",
                ["core/native-media/src/main/cpp/enchron_ffmpeg_jni.c"],
                date_str="20261208",
                box="native-media",
            )
            self.assertEqual(local["origin"], "pico-local")
            self.assertTrue(
                (down / "config/upstream/triage/pico-local-20261208-mediacodec-hdr-fix.json").is_file()
            )
            self.assertEqual(verify_upstream_ledger.verify_ledger(down), [])

    def test_plan_rejects_overlapping_write_sets_and_ledger_verifier_catches_drift(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            up, down, c0 = self._build_fixture(Path(tmp))
            uc.write_json(
                down / "config/upstream/box-map.json",
                {
                    "schema": "enchron-pico.upstream-box-map@1",
                    "boxes": [
                        {
                            "id": "box-a",
                            "wave": "A",
                            "rank": 1,
                            "dependsOn": [],
                            "upstreamPrefixes": ["Modules/MediaSource/"],
                            "writes": ["core/shared/**"],
                            "testCommands": ["./gradlew :a:test"],
                        },
                        {
                            "id": "box-b",
                            "wave": "A",
                            "rank": 1,
                            "dependsOn": [],
                            "upstreamPrefixes": ["Modules/MediaServer/"],
                            "writes": ["core/shared/sub/**"],
                            "testCommands": ["./gradlew :b:test"],
                        },
                    ],
                },
            )
            _write_text(
                up / "Modules/MediaSource/SourceEngine.swift",
                "import Foundation\nstruct SourceEngine { func chunkSize() -> Int { 1234 } }\n",
            )
            _write_text(
                up / "Modules/MediaServer/ServerClient.swift",
                "import Foundation\nstruct ServerClient { func alpha() -> Int { 99 } }\n",
            )
            c_conflict = _git_commit_all(up, "Touch both boxes")
            upstream_triage.triage_commit(down, c_conflict, up)
            with self.assertRaises(write_set.WriteSetError):
                upstream_plan.plan_commit(down, c_conflict, up)

            ledger = uc.load_json(down / "config/upstream/ledger.json")
            ledger["state"] = "BOGUS_STATE"
            ledger["promotedCommit"] = "a" * 40
            uc.write_json(down / "config/upstream/ledger.json", ledger)
            violations = verify_upstream_ledger.verify_ledger(down)
            self.assertTrue(any("invalid-ledger-state" in v for v in violations))
            self.assertTrue(any("ledger-parity-commit-mismatch" in v for v in violations))


if __name__ == "__main__":
    unittest.main()
