from __future__ import annotations

import argparse
from collections import Counter
import datetime
import json
import re
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
REPO_ROOT = CONSOLE_DIR.parents[1]
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

import upstream_common as uc

SCHEMA_NAME = "enchron-pico.upstream-triage@1"
VALID_CLASSIFICATIONS = frozenset({"behavior", "refactor", "infra-retired", "infra", "ignore"})
CLOSED_ITEM_STATUSES = frozenset({"closed", "done", "ported", "verified"})

GOVERNANCE_PATHS = frozenset({"AGENTS.md", "CLAUDE.md"})
GOVERNANCE_PREFIXES = ("Regression/GOVERNANCE", "docs/EXECUTION_PLAN.md")
CONTRACT_PREFIXES = (
    "Regression/promises/",
    "Regression/facts/",
    "Regression/rubrics/",
    "regression/promises/",
    "regression/facts/",
    "regression/rubrics/",
)
INFRA_PREFIXES = (
    "Scripts/",
    ".github/",
    "fastlane/",
    "Tools/",
    "Regression/",
)
INFRA_FILES = frozenset(
    {
        "Package.swift",
        "Package.resolved",
        "Makefile",
        ".gitignore",
        ".swiftlint.yml",
        ".swiftformat",
    }
)
IGNORE_PREFIXES = (
    "Packages/OceanEnvironment/",
    "Packages/RealityKitContent/",
    "docs/",
    "Docs/",
)
IGNORE_SUFFIXES = (
    ".md",
    ".txt",
    ".png",
    ".jpg",
    ".jpeg",
    ".svg",
    ".pdf",
    ".plist",
    ".storyboard",
    ".xcassets",
    ".xcscheme",
    ".pbxproj",
)

HUNK_HEADER_RE = re.compile(r"^@@\s+[^@]+\s+@@\s*(.*)$")
SYMBOL_DECL_RE = re.compile(
    r"\b(func|struct|class|enum|actor|protocol|typedef)\s+([A-Za-z_][A-Za-z0-9_]*)"
)
SWIFT_TEST_LINE_RE = re.compile(r"^\s*(?:@Test\b|func\s+test[A-Za-z0-9_]*\s*\()")
SURFACE_HINT_RE = re.compile(r"\baccessibilityIdentifier\b")
SLUG_SANITIZE_RE = re.compile(r"[^a-z0-9-]+")
COMMENT_ONLY_RE = re.compile(r"^(?://.*|/\*.*\*/|\*.*)$")
IMPORT_LINE_RE = re.compile(r"^(?:@testable\s+)?import\s+[A-Za-z_][A-Za-z0-9_.]*$")


def _load_optional_json(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    try:
        data = uc.load_json(path)
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def _load_box_prefixes(root: Path) -> list[tuple[str, str]]:
    doc = _load_optional_json(root / "config/upstream/box-map.json")
    if not doc:
        return []
    pairs: list[tuple[str, str]] = []
    for box in doc.get("boxes", []) or []:
        if not isinstance(box, dict):
            continue
        bid = str(box.get("id") or "").strip()
        if not bid:
            continue
        for prefix in box.get("upstreamPrefixes", []) or []:
            if isinstance(prefix, str) and prefix:
                pairs.append((prefix, bid))
    pairs.sort(key=lambda item: len(item[0]), reverse=True)
    return pairs


def _match_box(path: str, box_prefixes: list[tuple[str, str]]) -> str | None:
    for prefix, box_id in box_prefixes:
        if path == prefix or path.startswith(prefix):
            return box_id
    return None


def _load_context(root: Path) -> dict[str, Any]:
    parity = _load_optional_json(root / "config/upstream/parity.json") or {}
    parity_upstream: dict[str, dict[str, Any]] = {}
    for entry in parity.get("entries", []) or []:
        if isinstance(entry, dict) and isinstance(entry.get("upstreamPath"), str):
            parity_upstream[entry["upstreamPath"]] = entry

    oracle_files: dict[str, str] = {}
    oracle_dirs: list[tuple[str, str]] = []
    oracle_dir = root / "config/upstream/test-oracle"
    if oracle_dir.is_dir():
        for shard in sorted(oracle_dir.glob("*.json")):
            sdoc = _load_optional_json(shard)
            if not sdoc:
                continue
            suite = str(sdoc.get("suite") or shard.stem)
            for udir in sdoc.get("upstreamDirs", []) or []:
                if isinstance(udir, str) and udir:
                    oracle_dirs.append((udir.rstrip("/") + "/", suite))
            for item in sdoc.get("tests", []) or []:
                if isinstance(item, dict) and isinstance(item.get("upstreamFile"), str):
                    oracle_files[item["upstreamFile"]] = suite

    native_paths: set[str] = set()
    native_sources = _load_optional_json(root / "config/upstream/native-sources.json") or {}
    for bucket in ("tierA", "tierB"):
        for item in native_sources.get(bucket, []) or []:
            if isinstance(item, dict) and isinstance(item.get("upstreamPath"), str):
                native_paths.add(item["upstreamPath"])

    native_contract = _load_optional_json(root / "config/upstream/native-contract.json") or {}
    for hdr in native_contract.get("headers", []) or []:
        if isinstance(hdr, dict) and isinstance(hdr.get("upstreamPath"), str):
            native_paths.add(hdr["upstreamPath"])
    native_symbols: set[str] = set()
    for enum in native_contract.get("enums", []) or []:
        if isinstance(enum, dict):
            if isinstance(enum.get("name"), str):
                native_symbols.add(enum["name"])
            for val in enum.get("values", []) or []:
                if isinstance(val, dict) and isinstance(val.get("name"), str):
                    native_symbols.add(val["name"])
    for st in native_contract.get("structs", []) or []:
        if isinstance(st, dict) and isinstance(st.get("name"), str):
            native_symbols.add(st["name"])

    surface_files: set[str] = set()
    surfaces = _load_optional_json(root / "config/upstream/surfaces.json") or {}
    for item in surfaces.get("surfaces", []) or []:
        if isinstance(item, dict) and isinstance(item.get("upstreamFile"), str):
            surface_files.add(item["upstreamFile"])

    return {
        "parity_upstream": parity_upstream,
        "oracle_files": oracle_files,
        "oracle_dirs": oracle_dirs,
        "native_paths": native_paths,
        "native_symbols": native_symbols,
        "surface_files": surface_files,
        "box_prefixes": _load_box_prefixes(root),
    }


def _parse_diff_u0(diff_text: str) -> dict[str, Any]:
    added_lines: list[str] = []
    removed_lines: list[str] = []
    symbols: list[str] = []
    seen_symbols: set[str] = set()
    touches_surface = False
    removed_test_decl = False

    for line in diff_text.splitlines():
        hunk = HUNK_HEADER_RE.match(line)
        if hunk:
            ctx = hunk.group(1).strip()
            if ctx:
                m = SYMBOL_DECL_RE.search(ctx)
                if m:
                    sym = f"{m.group(1)} {m.group(2)}"
                    if sym not in seen_symbols:
                        seen_symbols.add(sym)
                        symbols.append(sym)
            continue
        if line.startswith("+++") or line.startswith("---"):
            continue
        if line.startswith("+"):
            content = line[1:]
            added_lines.append(content)
            if SURFACE_HINT_RE.search(content):
                touches_surface = True
            m = SYMBOL_DECL_RE.search(content)
            if m:
                sym = f"{m.group(1)} {m.group(2)}"
                if sym not in seen_symbols:
                    seen_symbols.add(sym)
                    symbols.append(sym)
        elif line.startswith("-"):
            content = line[1:]
            removed_lines.append(content)
            if SURFACE_HINT_RE.search(content):
                touches_surface = True
            if SWIFT_TEST_LINE_RE.match(content):
                removed_test_decl = True
            m = SYMBOL_DECL_RE.search(content)
            if m:
                sym = f"{m.group(1)} {m.group(2)}"
                if sym not in seen_symbols:
                    seen_symbols.add(sym)
                    symbols.append(sym)

    return {
        "added_lines": added_lines,
        "removed_lines": removed_lines,
        "symbols": symbols,
        "touches_surface": touches_surface,
        "removed_test_decl": removed_test_decl,
    }


def _is_pure_swift_refactor(git_status: str, diff_info: dict[str, Any]) -> bool:
    if git_status == "R100":
        return True
    added = diff_info["added_lines"]
    removed = diff_info["removed_lines"]
    if not added and not removed:
        return True

    def _significant(lines: list[str]) -> list[str]:
        out: list[str] = []
        for raw in lines:
            stripped = raw.strip()
            if not stripped:
                continue
            if COMMENT_ONLY_RE.match(stripped):
                continue
            if IMPORT_LINE_RE.match(stripped):
                continue
            out.append(" ".join(stripped.split()))
        return out

    sig_added = _significant(added)
    sig_removed = _significant(removed)
    if not sig_added and not sig_removed:
        return True
    if Counter(sig_added) == Counter(sig_removed):
        return True
    return False


def _intersections_for_file(
    path: str,
    diff_info: dict[str, Any],
    ctx: dict[str, Any],
) -> list[str]:
    hits: list[str] = []
    if path in ctx["oracle_files"]:
        hits.append(f"test-oracle:{ctx['oracle_files'][path]}")
    else:
        for prefix, suite in ctx["oracle_dirs"]:
            if path.startswith(prefix):
                hits.append(f"test-oracle:{suite}")
                break
        else:
            if path.startswith("Tests/") or path.startswith("Packages/PlaybackCore/Tests/"):
                hits.append("test-oracle:unmapped")

    if path in ctx["native_paths"]:
        hits.append("native-contract:source")
    elif path.startswith("Packages/PlaybackCore/Sources/") and path.endswith((".c", ".h", ".cpp")):
        hits.append("native-contract:c-unit")
    elif ctx["native_symbols"]:
        changed_blob = "\n".join(diff_info["added_lines"] + diff_info["removed_lines"])
        for sym in sorted(ctx["native_symbols"]):
            if sym in changed_blob:
                hits.append(f"native-contract:{sym}")
                break

    if any(path.startswith(p) for p in CONTRACT_PREFIXES):
        hits.append("regression-contract")

    if path.endswith("Localizable.xcstrings"):
        hits.append("localization:xcstrings")

    if path in ctx["surface_files"] or diff_info["touches_surface"]:
        hits.append("surfaces")

    if path in ctx["parity_upstream"]:
        cat = ctx["parity_upstream"][path].get("category", "tracked")
        hits.append(f"parity:{cat}")

    return sorted(set(hits))


def _classify_file(
    path: str,
    git_status: str,
    diff_info: dict[str, Any],
    intersections: list[str],
    ctx: dict[str, Any],
    box: str | None,
) -> str:
    is_deleted = git_status.startswith("D")
    is_parity_tracked = path in ctx["parity_upstream"]
    is_governance = path in GOVERNANCE_PATHS or any(path.startswith(p) for p in GOVERNANCE_PREFIXES)
    is_behavior_contract = any(path.startswith(p) for p in CONTRACT_PREFIXES)
    is_localization = path.endswith("Localizable.xcstrings")
    has_semantic_hit = any(
        h.startswith(("test-oracle:", "native-contract:", "regression-contract", "localization:", "surfaces"))
        for h in intersections
    )

    if is_deleted and (is_parity_tracked or path.startswith("Scripts/")):
        return "infra-retired"

    if is_governance:
        return "infra"

    if is_behavior_contract or is_localization or has_semantic_hit:
        return "behavior"

    if path in INFRA_FILES or any(path.startswith(p) for p in INFRA_PREFIXES):
        return "infra"

    if any(path.startswith(p) for p in IGNORE_PREFIXES):
        return "ignore"

    if path.endswith(".swift"):
        if box is None:
            return "ignore"
        if _is_pure_swift_refactor(git_status, diff_info):
            return "refactor"
        return "behavior"

    if box is not None and not path.endswith(IGNORE_SUFFIXES):
        return "behavior"

    return "ignore"


def _detect_triggers(
    full_sha: str,
    meta: dict[str, Any],
    items: list[dict[str, Any]],
    diff_map: dict[str, dict[str, Any]],
    ctx: dict[str, Any],
) -> list[dict[str, Any]]:
    triggers: list[dict[str, Any]] = []
    gov_files = [
        it["path"]
        for it in items
        if it["path"] in GOVERNANCE_PATHS or any(it["path"].startswith(p) for p in GOVERNANCE_PREFIXES)
    ]
    if gov_files:
        triggers.append(
            {
                "id": "TRIGGER-UPSTREAM-GOVERNANCE",
                "summary": f"上游提交 {full_sha[:8]} 修改治理契约文件：{', '.join(gov_files)}",
                "files": gov_files,
                "command": f"python3 scripts/pico_console.py upstream triage --sha {full_sha}",
                "resolved": False,
            }
        )

    declared_diff_files: list[str] = []
    surface_or_promise_files: list[str] = []
    for it in items:
        p = it["path"]
        parity_entry = ctx["parity_upstream"].get(p)
        if parity_entry and parity_entry.get("category") == "declared-diff":
            declared_diff_files.append(p)
        if "surfaces" in it["intersections"] or (
            p.startswith(("Regression/promises/", "regression/promises/"))
            and it["gitStatus"][:1] in ("A", "D")
        ):
            surface_or_promise_files.append(p)
    if declared_diff_files or surface_or_promise_files:
        affected = sorted(set(declared_diff_files + surface_or_promise_files))
        triggers.append(
            {
                "id": "TRIGGER-DECLARED-DIFF",
                "summary": f"上游提交 {full_sha[:8]} 触及 declared-diff 或用户可见表面：{', '.join(affected)}",
                "files": affected,
                "command": f"python3 scripts/pico_console.py upstream triage --sha {full_sha}",
                "resolved": False,
            }
        )

    na_files: list[str] = []
    for it in items:
        p = it["path"]
        is_oracle = any(h.startswith("test-oracle:") for h in it["intersections"])
        if not is_oracle:
            continue
        if it["gitStatus"].startswith("D") or diff_map.get(p, {}).get("removed_test_decl", False):
            na_files.append(p)
    body_text = f"{meta.get('subject', '')}\n{meta.get('body', '')}"
    if na_files or "deferred-or-na" in body_text:
        triggers.append(
            {
                "id": "TRIGGER-NA-INCREASE",
                "summary": (
                    f"上游提交 {full_sha[:8]} 删除测试或触发 deferred-or-na 归属评审："
                    f"{', '.join(na_files) if na_files else 'commit-body'}"
                ),
                "files": na_files,
                "command": "python3 scripts/rules/verify_upstream_ratchet.py",
                "resolved": False,
            }
        )

    return triggers


def triage_commit(
    root: Path,
    sha: str,
    upstream_root: Path | None = None,
    *,
    write: bool = True,
    supersedes: list[str] | None = None,
) -> dict[str, Any]:
    up = uc.resolve_upstream_root(upstream_root)
    if up is None:
        raise RuntimeError("Upstream repository not found")

    full_sha = uc.git_rev_parse(up, sha)
    if not full_sha:
        raise ValueError(f"Unknown upstream commit: {sha}")

    meta = uc.git_commit_metadata(up, full_sha)
    numstats = uc.git_numstat(up, full_sha)
    statuses = uc.git_diff_status(up, full_sha)
    ctx = _load_context(root)

    out_path = root / "config/upstream/triage" / f"{full_sha[:8]}.json"
    existing = _load_optional_json(out_path) or {}
    existing_item_status: dict[str, str] = {}
    for old_item in existing.get("items", []) or []:
        if isinstance(old_item, dict) and isinstance(old_item.get("path"), str):
            st = str(old_item.get("status") or "")
            if st in CLOSED_ITEM_STATUSES:
                existing_item_status[old_item["path"]] = st
    existing_resolved_triggers = {
        str(t.get("id"))
        for t in (existing.get("triggers", []) or [])
        if isinstance(t, dict) and t.get("resolved") is True
    }

    numstat_by_path: dict[str, dict[str, int]] = {}
    for row in numstats:
        p = str(row["path"])
        numstat_by_path[p] = {"added": int(row["added"]), "deleted": int(row["deleted"])}
    if statuses:
        all_paths = sorted(statuses.keys())
    else:
        all_paths = [str(row["path"]) for row in numstats]

    items: list[dict[str, Any]] = []
    diff_map: dict[str, dict[str, Any]] = {}
    counts: dict[str, int] = {k: 0 for k in sorted(VALID_CLASSIFICATIONS)}

    for p in all_paths:
        git_status = statuses.get(p, "M")
        diff_text = uc.git_diff_u0(up, full_sha, p)
        diff_info = _parse_diff_u0(diff_text)
        diff_map[p] = diff_info
        intersections = _intersections_for_file(p, diff_info, ctx)
        box = _match_box(p, ctx["box_prefixes"])
        classification = _classify_file(p, git_status, diff_info, intersections, ctx, box)
        counts[classification] = counts.get(classification, 0) + 1

        default_status = "skipped" if classification in ("refactor", "ignore") else "open"
        item_status = existing_item_status.get(p, default_status)
        stats = numstat_by_path.get(p, {"added": 0, "deleted": 0})
        item: dict[str, Any] = {
            "path": p,
            "gitStatus": git_status,
            "added": stats["added"],
            "deleted": stats["deleted"],
            "classification": classification,
            "intersections": intersections,
            "symbols": diff_info["symbols"],
            "box": box if classification not in ("refactor", "ignore") else None,
            "status": item_status,
        }
        items.append(item)

    triggers = _detect_triggers(full_sha, meta, items, diff_map, ctx)
    for trig in triggers:
        if trig["id"] in existing_resolved_triggers:
            trig["resolved"] = True

    unresolved_triggers = [t for t in triggers if not t.get("resolved", False)]
    state = "NEEDS_OWNER" if unresolved_triggers else "TRIAGED"

    merged_supersedes = sorted(
        set(list(existing.get("supersedes", []) or []) + list(supersedes or []))
    )

    doc: dict[str, Any] = {
        "schema": SCHEMA_NAME,
        "origin": "upstream",
        "sha": full_sha,
        "sha8": full_sha[:8],
        "date": meta.get("date", ""),
        "subject": meta.get("subject", ""),
        "body": meta.get("body", ""),
        "generatedAt": uc.utc_now_iso(),
        "state": state,
        "counts": counts,
        "triggers": triggers,
        "supersedes": merged_supersedes,
        "items": items,
    }

    if write:
        uc.write_json(out_path, doc)

    return doc


def record_pico_local(
    root: Path,
    slug: str,
    summary: str,
    files: list[str],
    *,
    date_str: str | None = None,
    box: str | None = None,
    pico_local_tests: list[str] | None = None,
    write: bool = True,
) -> dict[str, Any]:
    clean_slug = SLUG_SANITIZE_RE.sub("-", slug.strip().lower()).strip("-")
    if not clean_slug:
        raise ValueError("pico-local slug must be non-empty")
    if not summary.strip():
        raise ValueError("pico-local summary must be non-empty")
    if not files or not all(isinstance(f, str) and f.strip() for f in files):
        raise ValueError("pico-local record requires at least one file path")

    stamp = date_str or datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d")
    if not re.fullmatch(r"\d{8}", stamp):
        raise ValueError(f"invalid YYYYMMDD date: {stamp}")

    filename = f"pico-local-{stamp}-{clean_slug}.json"
    out_path = root / "config/upstream/triage" / filename

    doc: dict[str, Any] = {
        "schema": SCHEMA_NAME,
        "origin": "pico-local",
        "id": filename[:-5],
        "slug": clean_slug,
        "date": f"{stamp[:4]}-{stamp[4:6]}-{stamp[6:8]}",
        "generatedAt": uc.utc_now_iso(),
        "summary": summary.strip(),
        "box": box,
        "files": sorted(set(f.strip() for f in files)),
        "picoLocalTests": sorted(set(pico_local_tests or [])),
        "state": "SYNCED",
        "triggers": [],
    }
    if write:
        uc.write_json(out_path, doc)
    return doc


def render_triage(doc: dict[str, Any]) -> str:
    if doc.get("origin") == "pico-local":
        return (
            f"pico-local: {doc['id']}\n"
            f"summary: {doc['summary']}\n"
            f"files: {', '.join(doc['files'])}"
        )
    c = doc.get("counts", {})
    lines = [
        f"sha: {doc['sha']} ({doc['state']})",
        f"subject: {doc['subject']}",
        (
            f"counts: behavior={c.get('behavior', 0)} refactor={c.get('refactor', 0)} "
            f"infra-retired={c.get('infra-retired', 0)} infra={c.get('infra', 0)} ignore={c.get('ignore', 0)}"
        ),
    ]
    for item in doc.get("items", []):
        lines.append(
            f"  [{item['classification']:13}] {item['path']} (box={item['box'] or '-'}, status={item['status']})"
        )
    for trig in doc.get("triggers", []):
        mark = "resolved" if trig.get("resolved") else "OPEN"
        lines.append(f"  trigger [{mark}] {trig['id']}: {trig['summary']}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_triage")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--sha", default=None)
    parser.add_argument("--supersedes", action="append", default=[])
    parser.add_argument("--pico-local-slug", default=None)
    parser.add_argument("--summary", default="")
    parser.add_argument("--files", nargs="*", default=[])
    parser.add_argument("--box", default=None)
    parser.add_argument("--date", default=None)
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)

    root = args.repo_root.resolve()
    if args.pico_local_slug:
        doc = record_pico_local(
            root,
            args.pico_local_slug,
            args.summary,
            list(args.files),
            date_str=args.date,
            box=args.box,
        )
    elif args.sha:
        doc = triage_commit(root, args.sha, args.upstream_root, supersedes=list(args.supersedes))
    else:
        parser.error("either --sha or --pico-local-slug is required")
        return 2

    if args.as_json:
        print(json.dumps(doc, indent=2, ensure_ascii=False))
    else:
        print(render_triage(doc))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
