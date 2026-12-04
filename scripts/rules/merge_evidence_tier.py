#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

GIT_REDIRECTS = (
    "GIT_DIR",
    "GIT_WORK_TREE",
    "GIT_INDEX_FILE",
    "GIT_OBJECT_DIRECTORY",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    "GIT_COMMON_DIR",
    "GIT_PREFIX",
    "GIT_QUARANTINE_PATH",
)
REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
STANDARD_DOCUMENT = "docs/TEST_INFRASTRUCTURE.md"
DEFAULT_RANGE = "HEAD~1..HEAD"

W0 = "W0"
W1 = "W1"
W2 = "W2"
W3 = "W3"
TIERS = (W0, W1, W2, W3)

VERIFICATION_GREEN = "verification-green"
SIMULATOR_E2E = "simulator-e2e"
SPATIAL_E2E = "spatial-e2e"
REAL_DEVICE_DECODE = "real-device-decode"

TIER_EVIDENCE = {
    W0: (VERIFICATION_GREEN,),
    W1: (VERIFICATION_GREEN,),
    W2: (VERIFICATION_GREEN, SIMULATOR_E2E),
    W3: (VERIFICATION_GREEN, SIMULATOR_E2E, SPATIAL_E2E),
}

PATH_RULES = (
    ("docs/", W0),
    (".agents/", W0),
    ("regression/", W1),
    ("scripts/", W1),
    ("config/", W1),
    ("formal/", W1),
    (".githooks/", W1),
    (".github/", W1),
    ("core/native-media/host-tests/", W1),
    ("core/design-system/", W2),
    ("core/media-source/", W2),
    ("feature/media-library/", W2),
    ("feature/media-server/", W2),
    ("feature/game-streaming/", W2),
    ("app/src/main/", W2),
    ("app/src/debug/", W1),
    ("core/native-media/", W3),
    ("core/playback-core/", W3),
    ("core/environment-contract/", W3),
    ("feature/playback/", W3),
    ("scene/", W3),
    ("scenes/", W3),
)
UNCLASSIFIED_RULE = "unclassified"
UNCLASSIFIED_TIER = W3


def tier_rank(tier: str) -> int:
    return TIERS.index(tier)


@dataclass(frozen=True)
class Classification:
    path: str
    tier: str
    rule: str


@dataclass(frozen=True)
class Verdict:
    range_expression: str
    classifications: tuple[Classification, ...]
    tier: str | None
    reason: str


def classify_path(path: str) -> Classification:
    normalized = path.replace("\\", "/").lstrip("./")
    if "/src/test/" in f"/{normalized}":
        return Classification(path=normalized, tier=W1, rule="*/src/test/")
    matches = [(prefix, tier) for prefix, tier in PATH_RULES if normalized.startswith(prefix)]
    if not matches:
        return Classification(path=normalized, tier=UNCLASSIFIED_TIER, rule=UNCLASSIFIED_RULE)
    prefix, tier = max(matches, key=lambda item: len(item[0]))
    return Classification(path=normalized, tier=tier, rule=prefix)


def classify_paths(paths: list[str], range_expression: str = DEFAULT_RANGE) -> Verdict:
    if not paths:
        return Verdict(range_expression=range_expression, classifications=(), tier=W0, reason="no changed paths")
    classified = tuple(classify_path(p) for p in sorted(set(paths)))
    highest = max((c.tier for c in classified), key=tier_rank)
    return Verdict(
        range_expression=range_expression,
        classifications=classified,
        tier=highest,
        reason=f"highest tier across {len(classified)} path(s) is {highest}",
    )


def git_changed_paths(repo_root: Path, range_expression: str) -> list[str]:
    env = {k: v for k, v in os.environ.items() if k not in GIT_REDIRECTS}
    proc = subprocess.run(
        ["git", "-C", str(repo_root), "diff", "--name-only", range_expression],
        capture_output=True,
        text=True,
        env=env,
        check=False,
    )
    if proc.returncode != 0:
        return []
    return [line.strip() for line in proc.stdout.splitlines() if line.strip()]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="merge_evidence_tier")
    parser.add_argument("range", nargs="?", default=DEFAULT_RANGE)
    parser.add_argument("--repo-root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--paths", nargs="*", default=None)
    args = parser.parse_args(argv)
    paths = args.paths if args.paths is not None else git_changed_paths(args.repo_root.resolve(), args.range)
    verdict = classify_paths(paths, args.range)
    payload = {
        "range": verdict.range_expression,
        "tier": verdict.tier,
        "requiredEvidence": list(TIER_EVIDENCE.get(verdict.tier or W0, ())),
        "reason": verdict.reason,
        "classifications": [
            {"path": c.path, "tier": c.tier, "rule": c.rule}
            for c in verdict.classifications
        ],
    }
    print(json.dumps(payload, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
