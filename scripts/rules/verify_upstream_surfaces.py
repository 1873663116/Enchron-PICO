#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path
from typing import Any

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
SURFACES_REL = "config/upstream/surfaces.json"
PARITY_REL = "config/upstream/parity.json"
EXECUTION_PLAN_REL = "docs/EXECUTION_PLAN.md"
SPATIAL_CONTRACT_REL = ".pico/accessibility/contract.json"

SCHEMA = "enchron-pico.upstream-surfaces@1"
VALID_KINDS = frozenset({"route", "sheet", "setting", "gesture", "error-state", "localization-key"})
VALID_STATUSES = frozenset({"present", "equivalent", "absent", "intentional"})
KT_TEST_TAG_RE = re.compile(r'testTag\s*(?:=\s*|\(\s*)"([^"]+)"')


def _load_extractor(repo_root: Path):
    console_dir = repo_root / "scripts/console"
    if str(console_dir) not in sys.path:
        sys.path.insert(0, str(console_dir))
    import upstream_common as uc
    import upstream_extract_surfaces as ues

    return uc, ues


def _file_text_cached(repo_root: Path, rel_path: str, cache: dict[str, str]) -> str | None:
    if rel_path in cache:
        return cache[rel_path]
    path = repo_root / rel_path
    if not path.is_file():
        return None
    text = path.read_text(encoding="utf-8", errors="ignore")
    cache[rel_path] = text
    return text


def _collect_repo_test_tags(repo_root: Path) -> set[str]:
    tags: set[str] = set()
    skip = frozenset({".git", "build", ".gradle", ".cxx", "prebuilt", "__pycache__"})
    for base in ("app/src/main", "feature", "core/design-system/src/main"):
        d = repo_root / base
        if not d.is_dir():
            continue
        for dirpath, dirnames, filenames in os.walk(d):
            dirnames[:] = [dn for dn in dirnames if dn not in skip]
            cur = Path(dirpath)
            for name in filenames:
                if not name.endswith(".kt"):
                    continue
                txt = (cur / name).read_text(encoding="utf-8", errors="ignore")
                for m in KT_TEST_TAG_RE.finditer(txt):
                    tags.add(m.group(1))
    contract_path = repo_root / SPATIAL_CONTRACT_REL
    if contract_path.is_file():
        try:
            cdoc = json.loads(contract_path.read_text(encoding="utf-8"))
            for comp in cdoc.get("components") or []:
                if isinstance(comp, dict) and comp.get("semanticId"):
                    tags.add(str(comp["semanticId"]))
        except Exception:
            pass
    return tags


def _verify_downstream_ref(
    repo_root: Path,
    sid: str,
    ref: Any,
    text_cache: dict[str, str],
    repo_tags: set[str],
    *,
    require_anchor: bool,
) -> list[str]:
    violations: list[str] = []
    if not isinstance(ref, dict):
        return [f"invalid-downstream-ref: {sid} downstreamRef must be an object"]
    rel_file = str(ref.get("file") or "").strip()
    if not rel_file:
        return [f"missing-downstream-file: {sid}"]
    content = _file_text_cached(repo_root, rel_file, text_cache)
    if content is None:
        return [f"missing-downstream-file: {sid} -> {rel_file}"]

    test_tag = ref.get("testTag")
    symbol = ref.get("symbol")
    unit = ref.get("unit")
    promise = ref.get("promise")

    if require_anchor and not any((test_tag, symbol, unit, promise)):
        violations.append(f"missing-downstream-anchor: {sid} must specify testTag, symbol, unit, or promise")

    if test_tag is not None:
        tag_str = str(test_tag).strip()
        if not tag_str:
            violations.append(f"empty-downstream-testTag: {sid}")
        elif tag_str not in repo_tags:
            violations.append(f"missing-downstream-testTag: {sid} -> {tag_str!r} not found in repo")
        elif tag_str not in content and not any(
            rel_file.endswith(suffix) for suffix in ("EnchronAppGraph.kt", "contract.json")
        ):
            violations.append(f"testTag-file-mismatch: {sid} -> {tag_str!r} not in {rel_file}")

    if symbol is not None:
        sym_str = str(symbol).strip()
        if not sym_str:
            violations.append(f"empty-downstream-symbol: {sid}")
        elif sym_str not in content:
            violations.append(f"missing-downstream-symbol: {sid} -> {sym_str!r} not in {rel_file}")

    if unit is not None:
        unit_str = str(unit).strip()
        unit_path = repo_root / unit_str if "/" in unit_str else repo_root / f"config/console/units/{unit_str}.md"
        if not unit_str or not unit_path.is_file():
            violations.append(f"missing-downstream-unit: {sid} -> {unit_str!r}")

    if promise is not None:
        prom_str = str(promise).strip()
        prom_path = repo_root / prom_str if "/" in prom_str else repo_root / f"regression/promises/{prom_str}.md"
        if not prom_str or not prom_path.is_file():
            violations.append(f"missing-downstream-promise: {sid} -> {prom_str!r}")

    return violations


def verify_surfaces(repo_root: Path, upstream_root: Path | None = None) -> list[str]:
    violations: list[str] = []
    surfaces_path = repo_root / SURFACES_REL
    if not surfaces_path.is_file():
        return [f"missing-surfaces-manifest: {SURFACES_REL}"]

    try:
        doc: dict[str, Any] = json.loads(surfaces_path.read_text(encoding="utf-8"))
    except Exception as exc:
        return [f"invalid-surfaces-json: {exc}"]

    if doc.get("schema") != SCHEMA:
        violations.append(f"invalid-surfaces-schema: expected {SCHEMA!r}, got {doc.get('schema')!r}")

    sha = str(doc.get("upstreamCommit") or "").strip()
    if not sha:
        violations.append("missing-upstream-commit: surfaces.json")

    parity_entries: dict[str, dict[str, Any]] = {}
    parity_path = repo_root / PARITY_REL
    if parity_path.is_file():
        try:
            pdoc = json.loads(parity_path.read_text(encoding="utf-8"))
            parity_sha = str(pdoc.get("upstreamCommit") or "").strip()
            if sha and parity_sha and sha != parity_sha:
                violations.append(f"upstream-commit-mismatch: surfaces={sha[:8]} parity={parity_sha[:8]}")
            for e in pdoc.get("entries") or []:
                if isinstance(e, dict) and e.get("path"):
                    parity_entries[str(e["path"])] = e
        except Exception as exc:
            violations.append(f"invalid-parity-json: {exc}")

    spatial_ref = str(doc.get("spatialContractRef") or "").strip()
    if not spatial_ref or not (repo_root / spatial_ref).is_file():
        violations.append(f"missing-spatial-contract-ref: {spatial_ref!r}")
    else:
        try:
            cdoc = json.loads((repo_root / spatial_ref).read_text(encoding="utf-8"))
            if not isinstance(cdoc.get("components"), list):
                violations.append(f"invalid-spatial-contract: {spatial_ref}")
        except Exception as exc:
            violations.append(f"invalid-spatial-contract-json: {exc}")

    tour_ref = str(doc.get("tourUnitRef") or "").strip()
    if not tour_ref or not (repo_root / tour_ref).is_file():
        violations.append(f"missing-tour-unit-ref: {tour_ref!r}")

    surfaces = doc.get("surfaces")
    if not isinstance(surfaces, list) or not surfaces:
        violations.append("empty-surfaces-list: surfaces.json")
        return sorted(violations)

    text_cache: dict[str, str] = {}
    repo_tags = _collect_repo_test_tags(repo_root)

    seen_ids: set[str] = set()
    registered_a11y: set[str] = set()
    observed_kinds: set[str] = set()
    actual_by_status = {s: 0 for s in VALID_STATUSES}
    actual_by_kind = {k: 0 for k in VALID_KINDS}

    for idx, item in enumerate(surfaces):
        if not isinstance(item, dict):
            violations.append(f"invalid-surface-entry: index={idx}")
            continue
        sid = str(item.get("surfaceId") or "").strip()
        if not sid:
            violations.append(f"missing-surface-id: index={idx}")
            continue
        if sid in seen_ids:
            violations.append(f"duplicate-surface-id: {sid}")
        seen_ids.add(sid)

        kind = str(item.get("kind") or "")
        if kind not in VALID_KINDS:
            violations.append(f"invalid-surface-kind: {sid} has {kind!r}")
        else:
            observed_kinds.add(kind)
            actual_by_kind[kind] += 1

        status = str(item.get("status") or "")
        if status not in VALID_STATUSES:
            violations.append(f"invalid-surface-status: {sid} has {status!r}")
            continue
        actual_by_status[status] += 1

        if not str(item.get("upstreamFile") or "").strip():
            violations.append(f"missing-upstream-file: {sid}")

        if item.get("sourceAnchor") == "accessibility-identifier":
            ident = str(item.get("upstreamIdentifier") or "")
            if not ident:
                violations.append(f"missing-upstream-identifier: {sid}")
            else:
                registered_a11y.add(ident)
        elif item.get("upstreamIdentifier"):
            registered_a11y.add(str(item["upstreamIdentifier"]))

        if status == "present":
            violations.extend(
                _verify_downstream_ref(
                    repo_root,
                    sid,
                    item.get("downstreamRef"),
                    text_cache,
                    repo_tags,
                    require_anchor=True,
                )
            )
        elif status == "equivalent":
            reason = str(item.get("reason") or "").strip()
            test_ref = str(item.get("testRef") or "").strip()
            if not reason:
                violations.append(f"missing-equivalent-reason: {sid}")
            if not test_ref:
                violations.append(f"missing-equivalent-test-ref: {sid}")
            else:
                if "::" in test_ref:
                    ref_file, ref_sym = test_ref.split("::", 1)
                else:
                    ref_file, ref_sym = test_ref, ""
                content = _file_text_cached(repo_root, ref_file, text_cache)
                if content is None:
                    violations.append(f"missing-equivalent-test-file: {sid} -> {ref_file}")
                elif ref_sym and ref_sym not in content:
                    violations.append(f"missing-equivalent-test-symbol: {sid} -> {test_ref}")
            if item.get("downstreamRef") is not None:
                violations.extend(
                    _verify_downstream_ref(
                        repo_root,
                        sid,
                        item.get("downstreamRef"),
                        text_cache,
                        repo_tags,
                        require_anchor=False,
                    )
                )
        elif status == "intentional":
            reason = str(item.get("reason") or "").strip()
            auth = str(item.get("authorityRef") or "").strip()
            if not reason:
                violations.append(f"missing-intentional-reason: {sid}")
            if not auth:
                violations.append(f"missing-intentional-authority: {sid}")
            elif auth.startswith(EXECUTION_PLAN_REL):
                if not (repo_root / EXECUTION_PLAN_REL).is_file():
                    violations.append(f"missing-authority-file: {sid} -> {EXECUTION_PLAN_REL}")
            elif auth.startswith(PARITY_REL):
                if not parity_path.is_file():
                    violations.append(f"missing-authority-file: {sid} -> {PARITY_REL}")
                elif "::" in auth:
                    entry_key = auth.split("::", 1)[1]
                    if entry_key not in parity_entries:
                        violations.append(f"missing-parity-authority-entry: {sid} -> {entry_key}")
            else:
                violations.append(
                    f"invalid-intentional-authority: {sid} must cite {EXECUTION_PLAN_REL} or {PARITY_REL}, got {auth!r}"
                )
        elif status == "absent":
            if not str(item.get("reason") or "").strip():
                violations.append(f"missing-absent-reason: {sid}")
            probe_ref = str(item.get("probeOrUnitRef") or "").strip()
            if probe_ref and not (repo_root / probe_ref).is_file():
                violations.append(f"missing-absent-probe-or-unit: {sid} -> {probe_ref}")

    for missing_kind in sorted(VALID_KINDS - observed_kinds):
        violations.append(f"missing-surface-kind-coverage: {missing_kind}")

    summary = doc.get("summary")
    if isinstance(summary, dict):
        if int(summary.get("total", -1)) != len(surfaces):
            violations.append(f"summary-total-mismatch: declared={summary.get('total')} actual={len(surfaces)}")
        decl_status = summary.get("byStatus") or {}
        for s, count in actual_by_status.items():
            if int(decl_status.get(s, -1)) != count:
                violations.append(f"summary-status-mismatch: {s} declared={decl_status.get(s)} actual={count}")
        decl_kind = summary.get("byKind") or {}
        for k, count in actual_by_kind.items():
            if int(decl_kind.get(k, -1)) != count:
                violations.append(f"summary-kind-mismatch: {k} declared={decl_kind.get(k)} actual={count}")

    uc, ues = _load_extractor(repo_root)
    up = uc.resolve_upstream_root(upstream_root)
    if up is not None and sha:
        expected_a11y = ues.scan_upstream_accessibility_identifiers(up, sha)
        expected_set = set(expected_a11y.keys())
        for missing in sorted(expected_set - registered_a11y):
            src = expected_a11y[missing][0]
            violations.append(f"unregistered-upstream-accessibility-identifier: {missing} ({src})")
        declared_a11y_sources = {
            str(item["upstreamIdentifier"])
            for item in surfaces
            if isinstance(item, dict)
            and item.get("sourceAnchor") == "accessibility-identifier"
            and item.get("upstreamIdentifier")
        }
        for stale in sorted(declared_a11y_sources - expected_set):
            violations.append(f"stale-upstream-accessibility-identifier: {stale}")

    return sorted(violations)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="verify_upstream_surfaces")
    parser.add_argument("repo_root_pos", nargs="?", default=None)
    parser.add_argument("--repo-root", type=Path, default=None)
    parser.add_argument("--upstream-root", type=Path, default=None)
    args = parser.parse_args(argv)

    if args.repo_root is not None:
        repo_root = args.repo_root.resolve()
    elif args.repo_root_pos is not None:
        repo_root = Path(args.repo_root_pos).resolve()
    else:
        repo_root = REPOSITORY_ROOT

    violations = verify_surfaces(repo_root, args.upstream_root)
    if violations:
        print("Upstream surfaces verification failed:", file=sys.stderr)
        for v in violations[:50]:
            print(f"  {v}", file=sys.stderr)
        if len(violations) > 50:
            print(f"  ... and {len(violations) - 50} more", file=sys.stderr)
        return 1
    print("PASS verify_upstream_surfaces")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
