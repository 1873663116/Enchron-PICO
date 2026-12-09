from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
REPO_ROOT = CONSOLE_DIR.parents[1]
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

import upstream_common as uc

SUITE_SPECS: tuple[tuple[str, tuple[str, ...], str], ...] = (
    (
        "playback-core",
        ("Packages/PlaybackCore/Tests/PlaybackCoreTests", "Packages/PlaybackCore/Tests/Standalone"),
        ":core:playback-core",
    ),
    ("bluray", ("Packages/PlaybackCore/Tests/BluRayDiscTests",), ":core:native-media"),
    ("emby", ("Tests/EmbyPackageTests",), ":feature:media-server"),
    ("media-library", ("Tests/MediaLibraryPackageTests",), ":feature:media-library"),
    ("playback-feature", ("Tests/PlaybackFeaturePackageTests",), ":feature:playback"),
    ("playback-presentation", ("Tests/PlaybackPresentationTests",), ":feature:playback"),
    ("media-source", ("Tests/MediaSourceTests",), ":core:media-source"),
    ("media-byte-stream", ("Tests/MediaByteStreamConformance",), ":core:media-source"),
    ("app-logic", ("Tests/EnchronAppLogicTests",), ":app"),
    ("app", ("Tests/EnchronApp",), ":app"),
    ("app-ui", ("Tests/EnchronAppUI",), ":app"),
)

FRAMEWORK_IMPORTS = frozenset(
    {
        "PlaybackFFmpegBridge",
        "BluRayDiscBridge",
        "CoreMedia",
        "AVFoundation",
        "SampleBufferRendering",
        "RealityKit",
        "SwiftUI",
        "UIKit",
        "Metal",
        "AudioToolbox",
        "VideoToolbox",
        "CoreText",
        "CoreGraphics",
        "ImageIO",
        "CompositorServices",
        "ARKit",
        "AVKit",
    }
)

IMPORT_RE = re.compile(r"^\s*(?:@testable\s+)?import\s+([A-Za-z_]\w*)", re.M)
FUNC_DECL_RE = re.compile(
    r"(?:(?:public|internal|private|fileprivate|final|nonisolated|override|open|static|mutating)\s+)*"
    r"func\s+(`[^`]+`|[A-Za-z_]\w*)\s*(?:<[^>]*>)?\s*\("
)
XCTEST_FUNC_RE = re.compile(r"\bfunc\s+(test[A-Za-z0-9_]*)\s*\(")


_SWIFT_TOKEN_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|//[^\n]*|/\*[\s\S]*?\*/')
_HEX40_RE = re.compile(r"^[0-9a-fA-F]{40}$")


def _strip_swift_comments(text: str) -> str:
    if "//" not in text and "/*" not in text:
        return text
    if "/*" not in text:
        return _SWIFT_TOKEN_RE.sub(
            lambda m: (" " * len(m.group(0))) if m.group(0).startswith("//") else m.group(0),
            text,
        )
    out: list[str] = []
    i = 0
    n = len(text)
    in_str = False
    in_triple = False
    block_depth = 0
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if block_depth > 0:
            if c == "/" and nxt == "*":
                block_depth += 1
                i += 2
            elif c == "*" and nxt == "/":
                block_depth -= 1
                i += 2
            elif c == "\n":
                out.append("\n")
                i += 1
            else:
                out.append(" ")
                i += 1
            continue
        if in_triple:
            if text[i : i + 3] == '"""':
                in_triple = False
                out.append('"""')
                i += 3
            else:
                out.append(c)
                i += 1
            continue
        if in_str:
            out.append(c)
            if c == "\\" and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if c == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
            continue
        if c == "/" and nxt == "*":
            block_depth = 1
            out.append("  ")
            i += 2
            continue
        if text[i : i + 3] == '"""':
            in_triple = True
            out.append('"""')
            i += 3
            continue
        if c == '"':
            in_str = True
            out.append(c)
            i += 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def _skip_balanced_parens(text: str, pos: int) -> int:
    n = len(text)
    if pos >= n or text[pos] != "(":
        return pos
    depth = 1
    pos += 1
    in_str = False
    while pos < n and depth > 0:
        c = text[pos]
        if in_str:
            if c == "\\" and pos + 1 < n:
                pos += 2
                continue
            if c == '"':
                in_str = False
        else:
            if c == '"':
                in_str = True
            elif c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
        pos += 1
    return pos


def extract_swift_tests(text: str) -> list[str]:
    cleaned = _strip_swift_comments(text)
    n = len(cleaned)
    found: list[tuple[int, str]] = []
    seen_positions: set[int] = set()

    for match in re.finditer(r"@Test\b", cleaned):
        pos = match.end()
        while pos < n and cleaned[pos].isspace():
            pos += 1
        if pos < n and cleaned[pos] == "(":
            pos = _skip_balanced_parens(cleaned, pos)
        while True:
            while pos < n and cleaned[pos].isspace():
                pos += 1
            if pos < n and cleaned[pos] == "@":
                pos += 1
                while pos < n and (cleaned[pos].isalnum() or cleaned[pos] == "_"):
                    pos += 1
                if pos < n and cleaned[pos] == "(":
                    pos = _skip_balanced_parens(cleaned, pos)
            else:
                break
        mf = FUNC_DECL_RE.match(cleaned, pos)
        if mf:
            name = mf.group(1).strip("`")
            seen_positions.add(mf.start(1))
            found.append((mf.start(1), name))

    for match in XCTEST_FUNC_RE.finditer(cleaned):
        if match.start(1) not in seen_positions:
            found.append((match.start(1), match.group(1)))

    found.sort(key=lambda pair: pair[0])
    names: list[str] = []
    counts: dict[str, int] = {}
    for _, name in found:
        idx = counts.get(name, 0)
        counts[name] = idx + 1
        names.append(name if idx == 0 else f"{name}#{idx + 1}")
    return names


def classify_file(rel_path: str, text: str) -> tuple[str, list[str]]:
    imports = sorted(set(IMPORT_RE.findall(text)))
    if rel_path.startswith("Tests/EnchronAppUI/") or "XCUIApplication" in text:
        return "apple-ui", imports
    if any(imp in FRAMEWORK_IMPORTS for imp in imports):
        return "framework-coupled", imports
    return "pure-domain", imports


def scan_upstream_tests(upstream_root: Path, commit: str) -> dict[str, list[dict[str, Any]]]:
    cache_path: Path | None = None
    if _HEX40_RE.match(commit):
        key = hashlib.sha256(f"{os.path.realpath(upstream_root)}:{commit}".encode("utf-8")).hexdigest()[:24]
        cache_path = REPO_ROOT / ".scratch/console/upstream-tests-cache" / f"{key}.json"
        if cache_path.is_file():
            try:
                cached = json.loads(cache_path.read_text(encoding="utf-8"))
                if isinstance(cached, dict) and all(spec[0] in cached for spec in SUITE_SPECS):
                    return cached
            except Exception:
                pass

    all_files = uc.git_ls_tree_files(upstream_root, commit, ["Tests", "Packages/PlaybackCore/Tests"])
    swift_files = sorted(f for f in all_files if f.endswith(".swift") and "/.build/" not in f)

    file_to_suite: list[tuple[str, str]] = []
    for sf in swift_files:
        for sname, prefixes, _ in SUITE_SPECS:
            if any(sf.startswith(prefix + "/") for prefix in prefixes):
                file_to_suite.append((sf, sname))
                break

    contents = uc.git_batch_show_text(upstream_root, commit, [sf for sf, _ in file_to_suite])
    by_suite: dict[str, list[dict[str, Any]]] = {spec[0]: [] for spec in SUITE_SPECS}
    for sf, suite_name in file_to_suite:
        text = contents.get(sf)
        if not text:
            continue
        test_names = extract_swift_tests(text)
        if not test_names:
            continue
        classification, imports = classify_file(sf, text)
        for tname in test_names:
            by_suite[suite_name].append(
                {
                    "id": f"{sf}::{tname}",
                    "upstreamFile": sf,
                    "testName": tname,
                    "classification": classification,
                    "imports": imports,
                }
            )
    if cache_path is not None:
        try:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            tmp_path = cache_path.with_suffix(f".{os.getpid()}.tmp")
            tmp_path.write_text(json.dumps(by_suite), encoding="utf-8")
            os.replace(tmp_path, cache_path)
        except Exception:
            pass
    return by_suite


def extract_oracles(
    repo_root: Path,
    upstream_root: Path | None = None,
    commit: str | None = None,
    *,
    update_ratchet: bool = False,
) -> dict[str, Any]:
    up = uc.resolve_upstream_root(upstream_root)
    if up is None:
        raise RuntimeError("Upstream repository not found")
    parity = uc.load_json(repo_root / "config/upstream/parity.json")
    sha = commit or str(parity["upstreamCommit"])

    scanned = scan_upstream_tests(up, sha)
    oracle_dir = repo_root / "config/upstream/test-oracle"
    oracle_dir.mkdir(parents=True, exist_ok=True)

    summary_counts: dict[str, dict[str, int]] = {}
    gap_by_suite: dict[str, int] = {}
    na_by_cat: dict[str, int] = {
        "apple-framework": 0,
        "v1.1-deferred": 0,
        "hardware-deferred": 0,
    }

    for suite_name, upstream_dirs, gradle_module in SUITE_SPECS:
        shard_path = oracle_dir / f"{suite_name}.json"
        existing_map: dict[str, dict[str, Any]] = {}
        pico_local: list[dict[str, Any]] = []
        if shard_path.is_file():
            old_doc = uc.load_json(shard_path)
            pico_local = list(old_doc.get("picoLocalTests", []) or [])
            for item in old_doc.get("tests", []) or []:
                if isinstance(item, dict) and item.get("id"):
                    existing_map[str(item["id"])] = item

        merged_tests: list[dict[str, Any]] = []
        counts = {"total": 0, "pure-domain": 0, "framework-coupled": 0, "apple-ui": 0, "gap-open": 0, "deferred-or-na": 0}
        for entry in scanned[suite_name]:
            tid = entry["id"]
            prev = existing_map.get(tid)
            if prev is not None:
                status = str(prev.get("status", "gap-open"))
                rec = {
                    "id": tid,
                    "upstreamFile": entry["upstreamFile"],
                    "testName": entry["testName"],
                    "classification": entry["classification"],
                    "status": status,
                }
                if prev.get("downstreamTarget"):
                    rec["downstreamTarget"] = prev["downstreamTarget"]
                if prev.get("naCategory"):
                    rec["naCategory"] = prev["naCategory"]
                if prev.get("reason"):
                    rec["reason"] = prev["reason"]
            else:
                if entry["classification"] == "apple-ui":
                    rec = {
                        "id": tid,
                        "upstreamFile": entry["upstreamFile"],
                        "testName": entry["testName"],
                        "classification": entry["classification"],
                        "status": "deferred-or-na",
                        "naCategory": "apple-framework",
                        "reason": "XCUIApplication driver shell; behavior anchored in surfaces.json and regression/promises/.",
                    }
                else:
                    rec = {
                        "id": tid,
                        "upstreamFile": entry["upstreamFile"],
                        "testName": entry["testName"],
                        "classification": entry["classification"],
                        "status": "gap-open",
                    }
            merged_tests.append(rec)
            counts["total"] += 1
            counts[entry["classification"]] += 1
            if rec["status"] == "gap-open":
                counts["gap-open"] += 1
            elif rec["status"] == "deferred-or-na":
                counts["deferred-or-na"] += 1
                cat = rec.get("naCategory", "apple-framework")
                if cat in na_by_cat:
                    na_by_cat[cat] += 1

        shard_doc = {
            "schema": "enchron-pico.upstream-test-oracle@1",
            "upstreamCommit": sha,
            "suite": suite_name,
            "gradleModule": gradle_module,
            "upstreamDirs": list(upstream_dirs),
            "picoLocalTests": pico_local,
            "tests": merged_tests,
        }
        uc.write_json(shard_path, shard_doc)
        summary_counts[suite_name] = counts
        gap_by_suite[suite_name] = counts["gap-open"]

    if update_ratchet:
        ratchet_path = repo_root / "config/upstream/ratchet.json"
        ratchet = uc.load_json(ratchet_path) if ratchet_path.is_file() else {"schema": "enchron-pico.upstream-ratchet@1"}
        ratchet["upstreamCommit"] = sha
        ratchet["maxGapOpenBySuite"] = gap_by_suite
        ratchet["maxDeferredOrNaByCategory"] = na_by_cat
        uc.write_json(ratchet_path, ratchet)

    return {
        "upstreamCommit": sha,
        "totalTests": sum(c["total"] for c in summary_counts.values()),
        "suites": summary_counts,
        "naByCategory": na_by_cat,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_extract_tests")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--commit", default=None)
    parser.add_argument("--init-ratchet", action="store_true")
    args = parser.parse_args(argv)
    res = extract_oracles(args.repo_root.resolve(), args.upstream_root, args.commit, update_ratchet=args.init_ratchet)
    print(f"Extracted {res['totalTests']} upstream tests across {len(res['suites'])} shards at {res['upstreamCommit'][:8]}")
    for s, c in res["suites"].items():
        print(f"  {s:24} total={c['total']:3d} pure={c['pure-domain']:3d} fw={c['framework-coupled']:3d} ui={c['apple-ui']:3d} gap={c['gap-open']:3d} na={c['deferred-or-na']:3d}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
