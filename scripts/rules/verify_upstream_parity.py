#!/usr/bin/env python3
from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_MANIFEST = REPOSITORY_ROOT / "config/upstream/parity.json"
DEFAULT_UPSTREAM = Path("/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron")
TRACKED_SUFFIXES = frozenset({".py", ".md", ".json", ".tsv", ".sh", ".yml", ".yaml", ".tla", ".cfg"})
VALID_CATEGORIES = frozenset({"byte-identical", "declared-diff", "platform-local"})
SCHEMA_NAME = "enchron-pico.upstream-parity@1"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def iter_tracked_files(repo_root: Path, tracked_roots: list[str]) -> set[str]:
    found: set[str] = set()
    for rel_root in tracked_roots:
        base = repo_root / rel_root
        if not base.exists():
            continue
        if base.is_file():
            found.add(rel_root)
            continue
        for item in sorted(base.rglob("*")):
            if not item.is_file():
                continue
            if "__pycache__" in item.parts or item.suffix == ".pyc":
                continue
            if item.suffix in TRACKED_SUFFIXES:
                found.add(item.relative_to(repo_root).as_posix())
    return found


def _is_git_repo(path: Path) -> bool:
    return (path / ".git").exists()


def _git_batch_read(upstream_root: Path, commit: str, rel_paths: list[str]) -> dict[str, bytes | None]:
    if not rel_paths:
        return {}
    result: dict[str, bytes | None] = {}
    stdin_payload = "".join(f"{commit}:{p}\n" for p in rel_paths).encode("utf-8")
    proc = subprocess.run(
        ["git", "-C", str(upstream_root), "cat-file", "--batch"],
        input=stdin_payload,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        for p in rel_paths:
            show = subprocess.run(
                ["git", "-C", str(upstream_root), "show", f"{commit}:{p}"],
                capture_output=True,
                check=False,
            )
            result[p] = show.stdout if show.returncode == 0 else None
        return result

    buf = memoryview(proc.stdout)
    pos = 0
    total = len(buf)
    for rel in rel_paths:
        nl = proc.stdout.find(b"\n", pos)
        if nl == -1:
            result[rel] = None
            continue
        header = bytes(buf[pos:nl]).decode("utf-8", errors="replace")
        pos = nl + 1
        if header.endswith(" missing"):
            result[rel] = None
            continue
        parts = header.split()
        if len(parts) < 3:
            result[rel] = None
            continue
        obj_type = parts[1]
        size = int(parts[2])
        content = bytes(buf[pos : pos + size])
        pos += size
        if pos < total and proc.stdout[pos : pos + 1] == b"\n":
            pos += 1
        result[rel] = content if obj_type == "blob" else b""
    return result


def verify_manifest(
    repo_root: Path,
    manifest_path: Path,
    upstream_root: Path | None = None,
    *,
    mode: str = "at-manifest-commit",
) -> list[str]:
    violations: list[str] = []
    if not manifest_path.is_file():
        return [f"missing-manifest: {manifest_path}"]
    try:
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-manifest-json: {exc}"]

    if data.get("schema") != SCHEMA_NAME:
        violations.append(f"invalid-schema: expected {SCHEMA_NAME}, got {data.get('schema')!r}")
    upstream_commit = data.get("upstreamCommit")
    if not isinstance(upstream_commit, str) or len(upstream_commit) != 40:
        violations.append("invalid-upstream-commit: expected 40-char SHA")
        upstream_commit = ""
    tracked_roots = data.get("trackedRoots")
    if not isinstance(tracked_roots, list) or not all(isinstance(r, str) and r for r in tracked_roots):
        violations.append("invalid-tracked-roots: expected non-empty list of strings")
        tracked_roots = []

    workflow_roots = data.get("workflowRoots")
    if workflow_roots is not None:
        if not isinstance(workflow_roots, list) or not all(isinstance(r, str) and r for r in workflow_roots):
            violations.append("invalid-workflow-roots: expected list of non-empty strings")
        else:
            for wf_root in workflow_roots:
                if not (repo_root / wf_root).exists():
                    violations.append(f"missing-workflow-root: {wf_root}")

    companion_manifests = data.get("companionManifests")
    if companion_manifests is not None:
        if not isinstance(companion_manifests, list) or not all(isinstance(m, str) and m for m in companion_manifests):
            violations.append("invalid-companion-manifests: expected list of non-empty strings")
        else:
            for comp in companion_manifests:
                comp_path = repo_root / comp
                if not comp_path.is_file():
                    violations.append(f"missing-companion-manifest: {comp}")
                else:
                    try:
                        json.loads(comp_path.read_text(encoding="utf-8"))
                    except Exception as exc:
                        violations.append(f"invalid-companion-manifest: {comp}: {exc}")

    entries = data.get("entries")
    if not isinstance(entries, list) or not entries:
        violations.append("invalid-entries: expected non-empty list")
        entries = []

    upstream_available = upstream_root is not None and upstream_root.is_dir()
    use_git_commit = (
        upstream_available
        and mode == "at-manifest-commit"
        and bool(upstream_commit)
        and _is_git_repo(upstream_root)
    )

    git_blobs: dict[str, bytes | None] = {}
    if use_git_commit and upstream_root is not None:
        needed = [
            e["upstreamPath"]
            for e in entries
            if isinstance(e, dict)
            and e.get("category") in ("byte-identical", "declared-diff")
            and isinstance(e.get("upstreamPath"), str)
            and e.get("upstreamPath")
        ]
        git_blobs = _git_batch_read(upstream_root, upstream_commit, needed)

    seen_paths: set[str] = set()

    for idx, entry in enumerate(entries):
        if not isinstance(entry, dict):
            violations.append(f"entry[{idx}]: must be an object")
            continue
        rel_path = entry.get("path")
        category = entry.get("category")
        if not isinstance(rel_path, str) or not rel_path:
            violations.append(f"entry[{idx}]: missing path")
            continue
        if rel_path in seen_paths:
            violations.append(f"duplicate-entry: {rel_path}")
            continue
        seen_paths.add(rel_path)
        if category not in VALID_CATEGORIES:
            violations.append(f"invalid-category: {rel_path} has {category!r}")
            continue

        local_file = repo_root / rel_path
        if not local_file.is_file():
            violations.append(f"missing-local-file: {rel_path}")
            continue

        if category == "byte-identical":
            expected_sha = entry.get("sha256")
            upstream_rel = entry.get("upstreamPath")
            if not isinstance(expected_sha, str) or len(expected_sha) != 64:
                violations.append(f"missing-sha256: {rel_path}")
            else:
                actual_sha = sha256_file(local_file)
                if actual_sha != expected_sha:
                    violations.append(
                        f"sha256-mismatch: {rel_path} expected={expected_sha} actual={actual_sha}"
                    )
            if not isinstance(upstream_rel, str) or not upstream_rel:
                violations.append(f"missing-upstream-path: {rel_path}")
            elif upstream_available and upstream_root is not None:
                if use_git_commit:
                    blob = git_blobs.get(upstream_rel)
                    if blob is None:
                        violations.append(f"missing-upstream-file: {rel_path} -> {upstream_rel}")
                    else:
                        up_sha = sha256_bytes(blob)
                        if isinstance(expected_sha, str) and up_sha != expected_sha:
                            violations.append(
                                f"upstream-drift: {rel_path} manifest={expected_sha} upstream={up_sha}"
                            )
                else:
                    up_file = upstream_root / upstream_rel
                    if not up_file.is_file():
                        violations.append(f"missing-upstream-file: {rel_path} -> {upstream_rel}")
                    else:
                        up_sha = sha256_file(up_file)
                        if isinstance(expected_sha, str) and up_sha != expected_sha:
                            violations.append(
                                f"upstream-drift: {rel_path} manifest={expected_sha} upstream={up_sha}"
                            )
        elif category == "declared-diff":
            upstream_rel = entry.get("upstreamPath")
            reason = entry.get("reason")
            if not isinstance(upstream_rel, str) or not upstream_rel:
                violations.append(f"missing-upstream-path: {rel_path}")
            elif upstream_available and upstream_root is not None:
                if use_git_commit:
                    if git_blobs.get(upstream_rel) is None:
                        violations.append(f"missing-upstream-file: {rel_path} -> {upstream_rel}")
                elif not (upstream_root / upstream_rel).exists():
                    violations.append(f"missing-upstream-file: {rel_path} -> {upstream_rel}")
            if not isinstance(reason, str) or not reason.strip():
                violations.append(f"missing-diff-reason: {rel_path}")
        elif category == "platform-local":
            reason = entry.get("reason")
            if not isinstance(reason, str) or not reason.strip():
                violations.append(f"missing-local-reason: {rel_path}")
            if entry.get("upstreamPath"):
                violations.append(f"unexpected-upstream-path: {rel_path}")

    for rel_root in tracked_roots:
        if not (repo_root / rel_root).exists():
            violations.append(f"missing-tracked-root: {rel_root}")

    actual_tracked = iter_tracked_files(repo_root, tracked_roots)
    unregistered = sorted(actual_tracked - seen_paths)
    for extra in unregistered:
        violations.append(f"unregistered-file: {extra}")

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_parity")
    parser.add_argument("--repo-root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--no-upstream", action="store_true")
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument("--at-manifest-commit", action="store_true", default=True)
    mode_group.add_argument("--against-head", action="store_true", default=False)
    args = parser.parse_args(argv)

    repo_root = args.repo_root.resolve()
    manifest_path = args.manifest.resolve() if args.manifest else (repo_root / "config/upstream/parity.json")
    if args.no_upstream:
        upstream_root = None
    elif args.upstream_root is not None:
        upstream_root = args.upstream_root.resolve()
    else:
        env_up = os.environ.get("ENCHRON_UPSTREAM_ROOT", "").strip()
        candidate = Path(env_up) if env_up else DEFAULT_UPSTREAM
        upstream_root = candidate.resolve() if candidate.is_dir() else None

    mode = "against-head" if args.against_head else "at-manifest-commit"
    violations = verify_manifest(repo_root, manifest_path, upstream_root, mode=mode)
    if violations:
        print("Upstream parity verification failed:", file=sys.stderr)
        for item in violations:
            print(f"  {item}", file=sys.stderr)
        return 1
    print(f"Upstream parity verification passed ({manifest_path.relative_to(repo_root)}, mode={mode})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
