#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
ORACLE_DIR_REL = "config/upstream/test-oracle"
VALID_STATUSES = frozenset({"covered-jvm", "covered-native-c", "covered-e2e", "deferred-or-na", "gap-open"})
VALID_NA_CATEGORIES = frozenset({"apple-framework", "v1.1-deferred", "hardware-deferred"})
ASSERTION_RE = re.compile(r"\b(?:assert\w*|check|require|fail|expect\w*)\s*\(")


def _load_console_extractor(repo_root: Path):
    console_dir = repo_root / "scripts/console"
    if str(console_dir) not in sys.path:
        sys.path.insert(0, str(console_dir))
    import upstream_common as uc
    import upstream_extract_tests as uet

    return uc, uet


def _collect_junit_results(repo_root: Path) -> tuple[bool, dict[str, str]]:
    results: dict[str, str] = {}
    found_any = False
    xml_paths: list[Path] = []
    candidate_roots = [repo_root, repo_root / "app"]
    for group in ("core", "feature", "scene"):
        gdir = repo_root / group
        if gdir.is_dir():
            for child in sorted(gdir.iterdir()):
                if child.is_dir():
                    candidate_roots.append(child)
    for mod_root in candidate_roots:
        tr_dir = mod_root / "build/test-results"
        if tr_dir.is_dir():
            xml_paths.extend(sorted(tr_dir.rglob("TEST-*.xml")))
    host_xml = repo_root / ".scratch/native-host-tests/junit.xml"
    if host_xml.is_file():
        xml_paths.append(host_xml)
    for xml_path in xml_paths:
        if not xml_path.is_file():
            continue
        found_any = True
        try:
            root = ET.parse(xml_path).getroot()
        except Exception:
            continue
        for tc in root.iter("testcase"):
            name = tc.attrib.get("name", "")
            classname = tc.attrib.get("classname", "")
            if not name:
                continue
            failed = tc.find("failure") is not None or tc.find("error") is not None
            skipped = tc.find("skipped") is not None
            verdict = "FAIL" if failed else ("SKIP" if skipped else "PASS")
            short_cls = classname.split(".")[-1] if classname else ""
            results[name] = verdict
            if short_cls:
                results[f"{short_cls}::{name}"] = verdict
            if classname:
                results[f"{classname}::{name}"] = verdict
    return found_any, results


KT_FUN_RE = re.compile(
    r"((?:@\w+(?:\([^)]*\))?\s*)*)fun\s+(?:`([^`]+)`|([A-Za-z_]\w*))\s*\(\s*\)",
    re.M,
)


def _index_kotlin_test_methods(kt_text: str) -> dict[str, tuple[bool, bool]]:
    indexed: dict[str, tuple[bool, bool]] = {}
    n = len(kt_text)
    for m in KT_FUN_RE.finditer(kt_text):
        method_name = m.group(2) or m.group(3)
        if not method_name or method_name in indexed:
            continue
        attrs = m.group(1) or ""
        ignored = "@Ignore" in attrs
        brace_start = kt_text.find("{", m.end())
        if brace_start == -1:
            line_end = kt_text.find("\n", m.end())
            body = kt_text[m.end() : (line_end if line_end != -1 else n)]
            indexed[method_name] = (ignored, bool(ASSERTION_RE.search(body)))
            continue
        depth = 1
        pos = brace_start + 1
        while pos < n and depth > 0:
            ch = kt_text[pos]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
            pos += 1
        body = kt_text[brace_start:pos]
        indexed[method_name] = (ignored, bool(ASSERTION_RE.search(body)))
    return indexed


def _find_kotlin_test_body(kt_text: str, method_name: str) -> tuple[bool, bool, bool]:
    info = _index_kotlin_test_methods(kt_text).get(method_name)
    if info is None:
        return False, False, False
    return True, info[0], info[1]


def count_unregistered(repo_root: Path, upstream_root: Path | None = None) -> int:
    uc, uet = _load_console_extractor(repo_root)
    up = uc.resolve_upstream_root(upstream_root)
    if up is None:
        return 0
    parity_path = repo_root / "config/upstream/parity.json"
    if not parity_path.is_file():
        return 0
    sha = str(uc.load_json(parity_path).get("upstreamCommit") or "")
    if not sha:
        return 0
    scanned = uet.scan_upstream_tests(up, sha)
    expected_ids = {t["id"] for tests in scanned.values() for t in tests}
    oracle_dir = repo_root / ORACLE_DIR_REL
    registered: set[str] = set()
    if oracle_dir.is_dir():
        for p in sorted(oracle_dir.glob("*.json")):
            try:
                doc = json.loads(p.read_text(encoding="utf-8"))
                for item in doc.get("tests", []) or []:
                    if isinstance(item, dict) and item.get("id"):
                        registered.add(str(item["id"]))
            except Exception:
                continue
    return len(expected_ids - registered)


def verify_oracle(
    repo_root: Path,
    upstream_root: Path | None = None,
    *,
    require_junit: bool = False,
) -> list[str]:
    violations: list[str] = []
    oracle_dir = repo_root / ORACLE_DIR_REL
    if not oracle_dir.is_dir():
        return [f"missing-oracle-dir: {ORACLE_DIR_REL}"]

    uc, uet = _load_console_extractor(repo_root)
    up = uc.resolve_upstream_root(upstream_root)
    parity = uc.load_json(repo_root / "config/upstream/parity.json")
    sha = str(parity.get("upstreamCommit") or "")

    shard_files = sorted(oracle_dir.glob("*.json"))
    if len(shard_files) != len(uet.SUITE_SPECS):
        violations.append(
            f"oracle-shard-count-mismatch: expected {len(uet.SUITE_SPECS)}, found {len(shard_files)}"
        )

    registered_ids: set[str] = set()
    kt_index_cache: dict[str, dict[str, tuple[bool, bool]]] = {}
    c_host_text = ""
    c_host_path = repo_root / "core/native-media/host-tests/test_native_media_host.c"
    if c_host_path.is_file():
        c_host_text = c_host_path.read_text(encoding="utf-8", errors="ignore")

    has_junit, junit_results = _collect_junit_results(repo_root) if require_junit else (False, {})

    for shard_path in shard_files:
        try:
            doc: dict[str, Any] = json.loads(shard_path.read_text(encoding="utf-8"))
        except Exception as exc:
            violations.append(f"invalid-oracle-json: {shard_path.name}: {exc}")
            continue
        if doc.get("schema") != "enchron-pico.upstream-test-oracle@1":
            violations.append(f"invalid-oracle-schema: {shard_path.name}")
        tests = doc.get("tests", [])
        if not isinstance(tests, list):
            violations.append(f"invalid-oracle-tests: {shard_path.name}")
            continue
        for item in tests:
            if not isinstance(item, dict):
                violations.append(f"invalid-oracle-entry: {shard_path.name}")
                continue
            tid = str(item.get("id") or "")
            if not tid:
                violations.append(f"missing-test-id: {shard_path.name}")
                continue
            if tid in registered_ids:
                violations.append(f"duplicate-upstream-test: {tid}")
            registered_ids.add(tid)

            status = str(item.get("status") or "")
            if status not in VALID_STATUSES:
                violations.append(f"invalid-test-status: {tid} has {status!r}")
                continue

            if status == "covered-jvm":
                target = str(item.get("downstreamTarget") or "")
                if "::" not in target:
                    violations.append(f"missing-jvm-target: {tid}")
                    continue
                rel_file, method = target.split("::", 1)
                kt_file = repo_root / rel_file
                if not kt_file.is_file():
                    violations.append(f"missing-jvm-test-file: {tid} -> {rel_file}")
                    continue
                if rel_file not in kt_index_cache:
                    kt_index_cache[rel_file] = _index_kotlin_test_methods(
                        kt_file.read_text(encoding="utf-8", errors="ignore")
                    )
                method_info = kt_index_cache[rel_file].get(method)
                if method_info is None:
                    violations.append(f"missing-jvm-test-method: {tid} -> {target}")
                elif method_info[0]:
                    violations.append(f"ignored-jvm-test: {tid} -> {target}")
                elif not method_info[1]:
                    violations.append(f"assertionless-jvm-test: {tid} -> {target}")
                if require_junit:
                    cls_hint = kt_file.stem
                    verdict = junit_results.get(f"{cls_hint}::{method}") or junit_results.get(method)
                    if verdict != "PASS":
                        violations.append(f"unproven-jvm-execution: {tid} -> {target} junit={verdict!r}")
            elif status == "covered-native-c":
                target = str(item.get("downstreamTarget") or "")
                if not target or target not in c_host_text:
                    violations.append(f"missing-native-c-test: {tid} -> {target!r}")
                if require_junit:
                    verdict = junit_results.get(f"NativeMediaHostTests::{target}") or junit_results.get(target)
                    if verdict != "PASS":
                        violations.append(f"unproven-native-c-execution: {tid} -> {target} junit={verdict!r}")
            elif status == "covered-e2e":
                target = str(item.get("downstreamTarget") or "")
                unit_path = repo_root / target if target else Path("")
                if not target or not unit_path.is_file():
                    violations.append(f"missing-e2e-unit: {tid} -> {target!r}")
            elif status == "deferred-or-na":
                cat = str(item.get("naCategory") or "")
                reason = str(item.get("reason") or "").strip()
                if cat not in VALID_NA_CATEGORIES:
                    violations.append(f"invalid-na-category: {tid} has {cat!r}")
                if not reason:
                    violations.append(f"missing-na-reason: {tid}")

    if up is not None and sha:
        scanned = uet.scan_upstream_tests(up, sha)
        expected_ids = {t["id"] for tests in scanned.values() for t in tests}
        for missing in sorted(expected_ids - registered_ids):
            violations.append(f"unregistered-upstream-test: {missing}")
        for stale in sorted(registered_ids - expected_ids):
            violations.append(f"stale-upstream-test: {stale}")

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_domain_oracle")
    parser.add_argument("repo_root_pos", nargs="?", default=None)
    parser.add_argument("--repo-root", type=Path, default=None)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--require-junit", action="store_true")
    args = parser.parse_args(argv)

    if args.repo_root is not None:
        repo_root = args.repo_root.resolve()
    elif args.repo_root_pos is not None:
        repo_root = Path(args.repo_root_pos).resolve()
    else:
        repo_root = REPOSITORY_ROOT

    violations = verify_oracle(repo_root, args.upstream_root, require_junit=args.require_junit)
    if violations:
        print("Upstream domain oracle verification failed:", file=sys.stderr)
        for v in violations[:50]:
            print(f"  {v}", file=sys.stderr)
        if len(violations) > 50:
            print(f"  ... and {len(violations) - 50} more", file=sys.stderr)
        return 1
    print("PASS verify_upstream_domain_oracle")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
