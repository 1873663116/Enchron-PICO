#!/usr/bin/env python3
from __future__ import annotations

import hashlib
import json
import os
import platform
import subprocess
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
CATALOG_DIRECTORY = Path("regression")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            h.update(chunk)
    return "sha256:" + h.hexdigest()


def _git_output(repo_root: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), *args],
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.stdout.strip() if proc.returncode == 0 else ""


def collect_execution_identity(
    repo_root: Path = REPOSITORY_ROOT,
    lane: str = "simulator",
    target_serial: str = "",
    agent_model: str = "unknown",
) -> dict[str, Any]:
    debug_apk = repo_root / "app/build/outputs/apk/debug/app-debug.apk"
    rel_apk = repo_root / "app/build/outputs/apk/release/app-release-unsigned.apk"
    if not rel_apk.is_file():
        rel_apk = repo_root / "app/build/outputs/apk/release/app-release.apk"

    head_sha = _git_output(repo_root, "rev-parse", "HEAD")
    tree_sha = _git_output(repo_root, "rev-parse", "HEAD^{tree}")
    status_digest = "sha256:" + hashlib.sha256(
        _git_output(repo_root, "status", "--porcelain=v1").encode("utf-8")
    ).hexdigest()

    identity = {
        "schema": "enchron-pico.execution-identity@1",
        "source": {
            "gitRevision": head_sha,
            "treeDigest": tree_sha,
            "workingTreeStatusDigest": status_digest,
        },
        "artifacts": {
            "debugApk": {
                "path": debug_apk.relative_to(repo_root).as_posix() if debug_apk.is_file() else "",
                "sha256": sha256_file(debug_apk) if debug_apk.is_file() else "",
                "sizeBytes": debug_apk.stat().st_size if debug_apk.is_file() else 0,
            },
            "releaseApk": {
                "path": rel_apk.relative_to(repo_root).as_posix() if rel_apk.is_file() else "",
                "sha256": sha256_file(rel_apk) if rel_apk.is_file() else "",
                "sizeBytes": rel_apk.stat().st_size if rel_apk.is_file() else 0,
            },
        },
        "toolchain": {
            "python": sys.version.split()[0],
            "platform": platform.platform(),
            "jdk": os.environ.get("JAVA_HOME", ""),
            "ndk": os.environ.get("ANDROID_NDK_HOME", ""),
            "picoToolchainRoot": os.environ.get("PICO_TOOLCHAIN_ROOT", "/Volumes/Cortisol/DevSpace/PicoToolchain"),
        },
        "lane": {
            "canonical": lane,
            "targetSerial": target_serial,
            "avd": "Pico_Emulator_6_2" if lane == "simulator" else "",
        },
        "adjudicator": {
            "model": agent_model,
            "executable": sys.executable,
        },
    }
    identity["identityDigest"] = "sha256:" + hashlib.sha256(
        json.dumps(identity, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()
    return identity


def main() -> int:
    print(json.dumps(collect_execution_identity(), indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
