#!/usr/bin/env python3
from __future__ import annotations

import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

RULES_DIR = Path(__file__).resolve().parents[1]
if str(RULES_DIR) not in sys.path:
    sys.path.insert(0, str(RULES_DIR))

import verify_upstream_parity as parity


def _write(path: Path, text: str) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    data = text.encode("utf-8")
    path.write_bytes(data)
    return hashlib.sha256(data).hexdigest()


class VerifyUpstreamParityTests(unittest.TestCase):
    def _fixture(self, root: Path):
        repo = root / "pico"
        up = root / "enchron"
        sha = _write(repo / "scripts/regression/core/a.py", "x = 1\n")
        _write(up / "Scripts/regression/core/a.py", "x = 1\n")
        _write(repo / "scripts/rules/d.py", "y = 2\n")
        _write(up / "Scripts/rules/d.py", "y = 1\n")
        _write(repo / "scripts/rules/p.py", "z = 3\n")
        manifest = {
            "schema": parity.SCHEMA_NAME,
            "upstreamCommit": "713877baf6604a46611a811365dddd904f4194f9",
            "trackedRoots": ["scripts/regression/core"],
            "entries": [
                {
                    "path": "scripts/regression/core/a.py",
                    "category": "byte-identical",
                    "upstreamPath": "Scripts/regression/core/a.py",
                    "sha256": sha,
                },
                {
                    "path": "scripts/rules/d.py",
                    "category": "declared-diff",
                    "upstreamPath": "Scripts/rules/d.py",
                    "reason": "lowercase scripts root",
                },
                {
                    "path": "scripts/rules/p.py",
                    "category": "platform-local",
                    "reason": "pico parity guard",
                },
            ],
        }
        mpath = repo / "config/upstream/parity.json"
        _write(mpath, json.dumps(manifest, indent=2) + "\n")
        return repo, up, mpath, manifest

    def test_valid_manifest_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, _ = self._fixture(Path(tmp))
            self.assertEqual(parity.verify_manifest(repo, mpath, up), [])

    def test_mutated_byte_identical_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, _ = self._fixture(Path(tmp))
            _write(repo / "scripts/regression/core/a.py", "x = 2\n")
            violations = parity.verify_manifest(repo, mpath, up)
            self.assertTrue(any(v.startswith("sha256-mismatch:") for v in violations))

    def test_unregistered_file_in_tracked_root_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, _ = self._fixture(Path(tmp))
            _write(repo / "scripts/regression/core/extra.py", "k = 9\n")
            violations = parity.verify_manifest(repo, mpath, up)
            self.assertTrue(any("unregistered-file: scripts/regression/core/extra.py" in v for v in violations))

    def test_upstream_drift_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, _ = self._fixture(Path(tmp))
            _write(up / "Scripts/regression/core/a.py", "x = 99\n")
            violations = parity.verify_manifest(repo, mpath, up)
            self.assertTrue(any(v.startswith("upstream-drift:") for v in violations))

    def test_declared_diff_without_reason_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, manifest = self._fixture(Path(tmp))
            manifest["entries"][1]["reason"] = ""
            _write(mpath, json.dumps(manifest, indent=2) + "\n")
            violations = parity.verify_manifest(repo, mpath, up)
            self.assertTrue(any(v.startswith("missing-diff-reason:") for v in violations))

    def test_workflow_roots_and_companion_manifests_validated(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, manifest = self._fixture(Path(tmp))
            _write(repo / "formal/spec.tla", "---- MODULE spec ----\n====\n")
            _write(repo / "config/upstream/ledger.json", "{\"schema\": \"test\"}\n")
            manifest["workflowRoots"] = ["formal"]
            manifest["companionManifests"] = ["config/upstream/ledger.json"]
            _write(mpath, json.dumps(manifest, indent=2) + "\n")
            self.assertEqual(parity.verify_manifest(repo, mpath, up), [])

            manifest["companionManifests"].append("config/upstream/missing.json")
            _write(mpath, json.dumps(manifest, indent=2) + "\n")
            violations = parity.verify_manifest(repo, mpath, up)
            self.assertTrue(any("missing-companion-manifest:" in v for v in violations))

    def test_at_manifest_commit_ignores_newer_upstream_head_drift(self) -> None:
        import subprocess

        with tempfile.TemporaryDirectory() as tmp:
            repo, up, mpath, manifest = self._fixture(Path(tmp))
            subprocess.run(["git", "init", "-q"], cwd=up, check=True)
            subprocess.run(["git", "config", "user.email", "t@example.com"], cwd=up, check=True)
            subprocess.run(["git", "config", "user.name", "t"], cwd=up, check=True)
            subprocess.run(["git", "add", "."], cwd=up, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "base"], cwd=up, check=True)
            base_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=up, text=True).strip()
            manifest["upstreamCommit"] = base_sha
            _write(mpath, json.dumps(manifest, indent=2) + "\n")

            _write(up / "Scripts/regression/core/a.py", "x = 999\n")
            subprocess.run(["git", "add", "."], cwd=up, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "newer"], cwd=up, check=True)

            self.assertEqual(parity.verify_manifest(repo, mpath, up, mode="at-manifest-commit"), [])
            head_viols = parity.verify_manifest(repo, mpath, up, mode="against-head")
            self.assertTrue(any(v.startswith("upstream-drift:") for v in head_viols))


if __name__ == "__main__":
    unittest.main()
