from __future__ import annotations

import datetime
import hashlib
import json
import os
import subprocess
from pathlib import Path
from typing import Any

DEFAULT_UPSTREAM_ROOT = Path("/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron")


def resolve_upstream_root(explicit: Path | None = None) -> Path | None:
    if explicit is not None:
        resolved = explicit.resolve()
        return resolved if resolved.is_dir() else None
    env_up = os.environ.get("ENCHRON_UPSTREAM_ROOT", "").strip()
    candidate = Path(env_up) if env_up else DEFAULT_UPSTREAM_ROOT
    return candidate.resolve() if candidate.is_dir() else None


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def load_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path: Path, payload: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def run_git(repo: Path, args: list[str], *, check: bool = False) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True,
        text=True,
        check=check,
    )


def run_git_bytes(repo: Path, args: list[str], *, check: bool = False) -> subprocess.CompletedProcess[bytes]:
    return subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True,
        check=check,
    )


def git_rev_parse(repo: Path, ref: str = "HEAD") -> str | None:
    proc = run_git(repo, ["rev-parse", "--verify", ref])
    if proc.returncode != 0:
        return None
    return proc.stdout.strip()


def git_is_ancestor(repo: Path, ancestor: str, descendant: str) -> bool:
    proc = run_git(repo, ["merge-base", "--is-ancestor", ancestor, descendant])
    return proc.returncode == 0


def git_commits_between(repo: Path, base_sha: str, head_ref: str = "HEAD") -> list[dict[str, str]]:
    proc = run_git(
        repo,
        ["log", "--reverse", "--format=%H\t%cs\t%s", f"{base_sha}..{head_ref}"],
    )
    if proc.returncode != 0:
        return []
    commits: list[dict[str, str]] = []
    for line in proc.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t", 2)
        if len(parts) == 3:
            commits.append({"sha": parts[0], "date": parts[1], "subject": parts[2]})
    return commits


def git_show_bytes(repo: Path, rev: str, rel_path: str) -> bytes | None:
    proc = run_git_bytes(repo, ["show", f"{rev}:{rel_path}"])
    return proc.stdout if proc.returncode == 0 else None


def git_show_text(repo: Path, rev: str, rel_path: str) -> str | None:
    raw = git_show_bytes(repo, rev, rel_path)
    return raw.decode("utf-8", errors="replace") if raw is not None else None


def git_batch_show_text(repo: Path, rev: str, rel_paths: list[str]) -> dict[str, str]:
    if not rel_paths:
        return {}
    stdin_payload = "".join(f"{rev}:{p}\n" for p in rel_paths).encode("utf-8")
    proc = subprocess.run(
        ["git", "-C", str(repo), "cat-file", "--batch"],
        input=stdin_payload,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        out: dict[str, str] = {}
        for p in rel_paths:
            txt = git_show_text(repo, rev, p)
            if txt is not None:
                out[p] = txt
        return out
    out = {}
    buf = proc.stdout
    pos = 0
    total = len(buf)
    for rel in rel_paths:
        nl = buf.find(b"\n", pos)
        if nl == -1:
            break
        header = buf[pos:nl].decode("utf-8", errors="replace")
        pos = nl + 1
        if header.endswith(" missing"):
            continue
        parts = header.split()
        if len(parts) < 3:
            continue
        size = int(parts[2])
        content = buf[pos : pos + size]
        pos += size
        if pos < total and buf[pos : pos + 1] == b"\n":
            pos += 1
        if parts[1] == "blob":
            out[rel] = content.decode("utf-8", errors="replace")
    return out


def git_commit_metadata(repo: Path, sha: str) -> dict[str, Any]:
    proc = run_git(repo, ["show", "-s", "--format=%H%n%P%n%cs%n%s%n%b", sha])
    if proc.returncode != 0:
        return {}
    lines = proc.stdout.splitlines()
    return {
        "sha": lines[0] if len(lines) > 0 else sha,
        "parents": lines[1].split() if len(lines) > 1 and lines[1] else [],
        "date": lines[2] if len(lines) > 2 else "",
        "subject": lines[3] if len(lines) > 3 else "",
        "body": "\n".join(lines[4:]).strip() if len(lines) > 4 else "",
    }


def git_numstat(repo: Path, sha: str) -> list[dict[str, Any]]:
    proc = run_git(repo, ["show", "--numstat", "--format=", sha])
    if proc.returncode != 0:
        return []
    rows: list[dict[str, Any]] = []
    for line in proc.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) < 3:
            continue
        added = int(parts[0]) if parts[0].isdigit() else -1
        deleted = int(parts[1]) if parts[1].isdigit() else -1
        path = parts[2]
        rows.append({"path": path, "added": added, "deleted": deleted})
    return rows


def git_diff_status(repo: Path, sha: str) -> dict[str, str]:
    proc = run_git(repo, ["diff-tree", "--no-commit-id", "--name-status", "-r", sha])
    if proc.returncode != 0:
        return {}
    out: dict[str, str] = {}
    for line in proc.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) >= 2:
            out[parts[-1]] = parts[0]
    return out


def git_diff_u0(repo: Path, sha: str, rel_path: str) -> str:
    proc = run_git(repo, ["show", "--format=", "-U0", sha, "--", rel_path])
    return proc.stdout if proc.returncode == 0 else ""


def git_ls_tree_files(repo: Path, rev: str, paths: list[str]) -> list[str]:
    proc = run_git(repo, ["ls-tree", "-r", "--name-only", rev, "--", *paths])
    if proc.returncode != 0:
        return []
    return [line.strip() for line in proc.stdout.splitlines() if line.strip()]
