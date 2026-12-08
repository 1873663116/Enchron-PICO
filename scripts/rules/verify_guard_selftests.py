#!/usr/bin/env python3
from __future__ import annotations

import concurrent.futures
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
MANIFEST_REL = "config/guard_selftests.json"
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

_IGNORED_ENTRIES = frozenset({"__pycache__", ".gradle", "build", "TestEvidence", ".scratch"})

_SAMPLE_COST_WEIGHT: dict[str, int] = {
    "upstream-domain-oracle": 500,
    "no-private-literals": 250,
    "upstream-surfaces": 120,
    "regression-core-layering": 115,
    "upstream-parity": 85,
    "operation-evidence-payloads": 75,
    "harness-primitives-gate": 70,
    "test-service-identities": 68,
    "rubric-predicate-coverage": 67,
    "debug-boundary": 62,
    "upstream-native": 55,
    "scripts-inventory": 52,
    "glass-usage": 50,
    "gaze-hover-only": 45,
    "zero-product-comments": 45,
    "design-tokens": 40,
}

_DirEntryInfo = tuple[str, str, bool, bool]


class _DirSnapshotCache:
    def __init__(self, src_root: Path) -> None:
        self._src_root = str(src_root)
        self._lock = threading.Lock()
        self._entries: dict[str, tuple[_DirEntryInfo, ...]] = {}

    def entries_for(self, rel_dir: str) -> tuple[_DirEntryInfo, ...]:
        cached = self._entries.get(rel_dir)
        if cached is not None:
            return cached
        sdir = self._src_root if not rel_dir else os.path.join(self._src_root, rel_dir)
        items: list[_DirEntryInfo] = []
        if os.path.isdir(sdir):
            with os.scandir(sdir) as it:
                for entry in it:
                    if entry.name in _IGNORED_ENTRIES:
                        continue
                    resolved = os.path.realpath(entry.path)
                    is_dir = entry.is_dir(follow_symlinks=True)
                    is_file = entry.is_file(follow_symlinks=True)
                    items.append((entry.name, resolved, is_dir, is_file))
        result = tuple(items)
        with self._lock:
            self._entries.setdefault(rel_dir, result)
            return self._entries[rel_dir]


def _link_tree_except(
    src_root: Path,
    dst_root: Path,
    materialized_rel_paths: set[str],
    dir_cache: _DirSnapshotCache | None = None,
) -> None:
    cache = dir_cache if dir_cache is not None else _DirSnapshotCache(src_root)
    dst_root_str = str(dst_root)
    os.makedirs(dst_root_str, exist_ok=True)
    needed_dirs: set[str] = set()
    for rel in materialized_rel_paths:
        norm = rel.strip("/")
        while "/" in norm:
            norm = norm.rsplit("/", 1)[0]
            if norm in needed_dirs:
                break
            needed_dirs.add(norm)

    def populate(rel_dir: str, ddir: str) -> None:
        os.makedirs(ddir, exist_ok=True)
        for name, resolved, is_dir, is_file in cache.entries_for(rel_dir):
            entry_posix = f"{rel_dir}/{name}" if rel_dir else name
            dst_entry = os.path.join(ddir, name)
            if is_dir and entry_posix in needed_dirs:
                populate(entry_posix, dst_entry)
            elif is_file and entry_posix in materialized_rel_paths:
                shutil.copy2(resolved, dst_entry)
            else:
                os.symlink(resolved, dst_entry)

    populate("", dst_root_str)


def _mutation_content(mutation: dict[str, Any]) -> str:
    if "contentParts" in mutation:
        return "".join(str(p) for p in mutation["contentParts"])
    return str(mutation["content"])


def _apply_mutation(tmp_root: Path, mutation: dict[str, Any]) -> None:
    kind = mutation["kind"]
    target = tmp_root / mutation["path"]
    if kind == "write":
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(_mutation_content(mutation), encoding="utf-8")
    elif kind == "append":
        target.parent.mkdir(parents=True, exist_ok=True)
        existing = target.read_text(encoding="utf-8") if target.is_file() else ""
        target.write_text(existing + _mutation_content(mutation), encoding="utf-8")
    elif kind == "replace":
        existing = target.read_text(encoding="utf-8")
        if mutation["old"] not in existing:
            raise ValueError(f"replace target not found in {mutation['path']}: {mutation['old']!r}")
        target.write_text(existing.replace(mutation["old"], mutation["new"], 1), encoding="utf-8")
    elif kind == "delete":
        if target.is_symlink() or target.is_file():
            target.unlink()
        elif target.is_dir():
            shutil.rmtree(target)
    else:
        raise ValueError(f"unknown mutation kind: {kind!r}")


def _registered_guards(repo_root: Path) -> dict[str, str]:
    import static_tier

    rules = {}
    for name, rel in (*static_tier.CODE_ONLY_RULES, *static_tier.FULL_EXTRA_RULES, *static_tier.OPTIONAL_RULES):
        if name == "guard-selftests":
            continue
        if (repo_root / rel).is_file():
            rules[name] = rel
    return rules


def _run_one_sample(
    repo_root: Path,
    dir_cache: _DirSnapshotCache,
    sample: dict[str, Any],
) -> str | None:
    guard_name = sample["guard"]
    script_rel = sample["script"]
    mutations = sample.get("mutations", [])
    expected_substr = sample.get("expectedReason", "")
    if not mutations:
        return f"{guard_name}: sample has no mutations"

    mat_paths = {script_rel}
    for mut in mutations:
        mat_paths.add(mut["path"])
    with tempfile.TemporaryDirectory(prefix=f"guard-mut-{guard_name}-") as tmp:
        tmp_root = Path(tmp) / "repo"
        _link_tree_except(repo_root, tmp_root, mat_paths, dir_cache=dir_cache)
        try:
            for mut in mutations:
                _apply_mutation(tmp_root, mut)
        except Exception as exc:
            return f"{guard_name}: mutation setup failed: {exc}"
        cmd = [sys.executable, str(tmp_root / script_rel)]
        if sample.get("passRepoRootArg"):
            cmd.append(str(tmp_root))
        proc = subprocess.run(
            cmd,
            cwd=tmp_root,
            capture_output=True,
            text=True,
            check=False,
        )
        combined = (proc.stdout + "\n" + proc.stderr).strip()
        if proc.returncode == 0:
            return f"{guard_name}: FAILED TO REJECT bad sample (exit 0)"
        if expected_substr and expected_substr.lower() not in combined.lower():
            return (
                f"{guard_name}: rejected (exit {proc.returncode}) but missing expected reason "
                f"{expected_substr!r}; got: {combined[:240]}"
            )
    return None


def run_selftests(repo_root: Path) -> tuple[bool, list[str], int]:
    manifest_path = repo_root / MANIFEST_REL
    if not manifest_path.is_file():
        return False, [f"missing manifest: {MANIFEST_REL}"], 0
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    samples = manifest.get("samples", [])
    expected_guards = _registered_guards(repo_root)
    covered: set[str] = {sample["guard"] for sample in samples}

    dir_cache = _DirSnapshotCache(repo_root)
    dir_cache.entries_for("")

    per_index_failures: list[str | None] = [None] * len(samples)
    if samples:
        ordered = sorted(
            enumerate(samples),
            key=lambda item: (-_SAMPLE_COST_WEIGHT.get(item[1]["guard"], 30), item[0]),
        )
        env_workers = os.environ.get("ENCHRON_GUARD_SELFTEST_WORKERS")
        if env_workers and env_workers.isdigit() and int(env_workers) > 0:
            max_workers = min(len(samples), int(env_workers))
        else:
            max_workers = min(len(samples), max(4, os.cpu_count() or 4))
        with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as pool:
            future_to_idx = {
                pool.submit(_run_one_sample, repo_root, dir_cache, sample): idx
                for idx, sample in ordered
            }
            for fut in concurrent.futures.as_completed(future_to_idx):
                idx = future_to_idx[fut]
                per_index_failures[idx] = fut.result()

    failures: list[str] = [msg for msg in per_index_failures if msg is not None]
    uncovered = sorted(set(expected_guards) - covered)
    for name in uncovered:
        failures.append(f"uncovered-guard: {name} ({expected_guards[name]}) has no bad sample in {MANIFEST_REL}")

    return (not failures), failures, len(samples)


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else REPOSITORY_ROOT
    ok, failures, count = run_selftests(repo_root)
    if not ok:
        print("Guard bad-sample mutation self-tests failed:", file=sys.stderr)
        for f in failures:
            print(f"  {f}", file=sys.stderr)
        return 1
    print(f"PASS verify_guard_selftests ({count}/{count} guards rejected bad samples with expected reasons)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
