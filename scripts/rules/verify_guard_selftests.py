#!/usr/bin/env python3
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
MANIFEST_REL = "config/guard_selftests.json"
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))


def _link_tree_except(src_root: Path, dst_root: Path, materialized_rel_paths: set[str]) -> None:
    dst_root.mkdir(parents=True, exist_ok=True)
    needed_dirs: set[Path] = set()
    for rel in materialized_rel_paths:
        p = Path(rel)
        for parent in p.parents:
            if parent != Path("."):
                needed_dirs.add(parent)

    def populate(rel_dir: Path) -> None:
        sdir = src_root / rel_dir
        ddir = dst_root / rel_dir
        ddir.mkdir(parents=True, exist_ok=True)
        if not sdir.is_dir():
            return
        for entry in sdir.iterdir():
            if entry.name in ("__pycache__", ".gradle", "build", "TestEvidence", ".scratch"):
                continue
            entry_rel = (rel_dir / entry.name) if rel_dir != Path(".") else Path(entry.name)
            entry_posix = entry_rel.as_posix()
            dst_entry = ddir / entry.name
            if entry.is_dir() and entry_rel in needed_dirs:
                populate(entry_rel)
            elif entry.is_file() and entry_posix in materialized_rel_paths:
                shutil.copy2(entry, dst_entry)
            else:
                os.symlink(entry.resolve(), dst_entry)

    populate(Path("."))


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


def run_selftests(repo_root: Path) -> tuple[bool, list[str], int]:
    manifest_path = repo_root / MANIFEST_REL
    if not manifest_path.is_file():
        return False, [f"missing manifest: {MANIFEST_REL}"], 0
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    samples = manifest.get("samples", [])
    expected_guards = _registered_guards(repo_root)
    covered: set[str] = set()
    failures: list[str] = []

    for sample in samples:
        guard_name = sample["guard"]
        script_rel = sample["script"]
        covered.add(guard_name)
        mutations = sample.get("mutations", [])
        expected_substr = sample.get("expectedReason", "")
        if not mutations:
            failures.append(f"{guard_name}: sample has no mutations")
            continue

        mat_paths = {script_rel}
        for mut in mutations:
            mat_paths.add(mut["path"])
        with tempfile.TemporaryDirectory(prefix=f"guard-mut-{guard_name}-") as tmp:
            tmp_root = Path(tmp) / "repo"
            _link_tree_except(repo_root, tmp_root, mat_paths)
            try:
                for mut in mutations:
                    _apply_mutation(tmp_root, mut)
            except Exception as exc:
                failures.append(f"{guard_name}: mutation setup failed: {exc}")
                continue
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
                failures.append(f"{guard_name}: FAILED TO REJECT bad sample (exit 0)")
            elif expected_substr and expected_substr.lower() not in combined.lower():
                failures.append(
                    f"{guard_name}: rejected (exit {proc.returncode}) but missing expected reason {expected_substr!r}; got: {combined[:240]}"
                )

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
