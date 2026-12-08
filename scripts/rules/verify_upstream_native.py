#!/usr/bin/env python3
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
SOURCES_REL = "config/upstream/native-sources.json"
CONTRACT_REL = "config/upstream/native-contract.json"
HOST_CMAKE_REL = "core/native-media/host-tests/CMakeLists.txt"

KOTLIN_ENUM_RE = re.compile(
    r"enum\s+class\s+(\w+)\s*\([^)]*val\s+rawValue\s*:\s*Int[^)]*\)\s*\{([^}]*)\}",
    re.S,
)
KOTLIN_ENTRY_RE = re.compile(r"(\w+)\s*\(\s*(-?\d+)\s*\)")


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _tree_digest(dir_path: Path) -> tuple[int, str]:
    files = sorted(p for p in dir_path.rglob("*") if p.is_file())
    h = hashlib.sha256()
    for p in files:
        rel = p.relative_to(dir_path).as_posix().encode("utf-8")
        h.update(rel + b":" + _sha256_file(p).encode("ascii") + b"\n")
    return len(files), h.hexdigest()


def _parse_kotlin_enums(kt_text: str) -> dict[str, dict[str, int]]:
    out: dict[str, dict[str, int]] = {}
    for match in KOTLIN_ENUM_RE.finditer(kt_text):
        enum_name = match.group(1)
        body = match.group(2).split(";", 1)[0]
        entries: dict[str, int] = {}
        for em in KOTLIN_ENTRY_RE.finditer(body):
            entries[em.group(1)] = int(em.group(2))
        out[enum_name] = entries
    return out


def verify_native(repo_root: Path, *, check_contract: bool = True) -> list[str]:
    violations: list[str] = []
    sources_path = repo_root / SOURCES_REL
    contract_path = repo_root / CONTRACT_REL

    if not sources_path.is_file():
        violations.append(f"missing-native-sources-manifest: {SOURCES_REL}")
        return violations

    try:
        sources: dict[str, Any] = json.loads(sources_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-native-sources-json: {exc}"]

    if sources.get("schema") != "enchron-pico.upstream-native-sources@1":
        violations.append(f"invalid-native-sources-schema: {sources.get('schema')!r}")

    for stale in sources.get("forbiddenStaleVendorFiles", []):
        if (repo_root / stale).exists():
            violations.append(f"stale-vendor-file-present: {stale}")

    for item in sources.get("tierA", []):
        local_rel = item["localPath"]
        expected = item["sha256"]
        local_file = repo_root / local_rel
        if not local_file.is_file():
            violations.append(f"tier-a-missing: {local_rel}")
            continue
        actual = _sha256_file(local_file)
        if actual != expected:
            violations.append(f"tier-a-drift: {local_rel} expected={expected} actual={actual}")

    for item in sources.get("tierB", []):
        for local_rel in item.get("localPaths", []):
            if not (repo_root / local_rel).is_file():
                violations.append(f"tier-b-missing-local: {local_rel}")

    for item in sources.get("tierC", []):
        local_dir = repo_root / item["localDir"]
        if not local_dir.is_dir():
            violations.append(f"tier-c-missing: {item['localDir']}")
            continue
        count, digest = _tree_digest(local_dir)
        if count != item.get("fileCount") or digest != item.get("treeSha256"):
            violations.append(
                f"tier-c-drift: {item['localDir']} files={count} expected={item.get('fileCount')} digest={digest}"
            )

    host_cmake = repo_root / HOST_CMAKE_REL
    if not host_cmake.is_file():
        violations.append(f"missing-host-tests-cmake: {HOST_CMAKE_REL}")
    else:
        cmake_text = host_cmake.read_text(encoding="utf-8", errors="ignore")
        for unit in sources.get("requiredHostTestUnits", []):
            if unit not in cmake_text:
                violations.append(f"host-tests-missing-unit: {unit} not referenced in {HOST_CMAKE_REL}")

    if check_contract:
        if not contract_path.is_file():
            violations.append(f"missing-native-contract-manifest: {CONTRACT_REL}")
            return sorted(violations)
        try:
            contract: dict[str, Any] = json.loads(contract_path.read_text(encoding="utf-8"))
        except Exception as exc:
            violations.append(f"invalid-native-contract-json: {exc}")
            return sorted(violations)
        if contract.get("schema") != "enchron-pico.upstream-native-contract@1":
            violations.append(f"invalid-native-contract-schema: {contract.get('schema')!r}")
        kt_rel = contract.get("kotlinContractPath")
        if not isinstance(kt_rel, str) or not (repo_root / kt_rel).is_file():
            violations.append(f"missing-kotlin-contract: {kt_rel}")
        else:
            kt_enums = _parse_kotlin_enums((repo_root / kt_rel).read_text(encoding="utf-8"))
            for enum_spec in contract.get("enums", []):
                ename = enum_spec["name"]
                if ename not in kt_enums:
                    violations.append(f"contract-enum-mismatch: missing Kotlin enum {ename} in {kt_rel}")
                    continue
                kt_vals = kt_enums[ename]
                expected_map = {v["name"]: int(v["value"]) for v in enum_spec["values"]}
                for k, v in expected_map.items():
                    if k not in kt_vals:
                        violations.append(f"contract-enum-mismatch: {ename}.{k} missing in {kt_rel}")
                    elif kt_vals[k] != v:
                        violations.append(
                            f"contract-enum-mismatch: {ename}.{k} expected={v} actual={kt_vals[k]}"
                        )
                for extra in sorted(set(kt_vals) - set(expected_map)):
                    violations.append(f"contract-enum-mismatch: unexpected {ename}.{extra} in {kt_rel}")

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_native")
    parser.add_argument("repo_root_pos", nargs="?", default=None)
    parser.add_argument("--repo-root", type=Path, default=None)
    parser.add_argument("--contract", action="store_true", default=True)
    args = parser.parse_args(argv)

    if args.repo_root is not None:
        repo_root = args.repo_root.resolve()
    elif args.repo_root_pos is not None:
        repo_root = Path(args.repo_root_pos).resolve()
    else:
        repo_root = REPOSITORY_ROOT

    violations = verify_native(repo_root, check_contract=args.contract)
    if violations:
        print("Upstream native verification failed:", file=sys.stderr)
        for v in violations:
            print(f"  {v}", file=sys.stderr)
        return 1
    print("PASS verify_upstream_native")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
