from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
SCRIPTS_DIR = CONSOLE_DIR.parent
REPO_ROOT = SCRIPTS_DIR.parent
for _p in (CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from regression import write_set
import upstream_common as uc

SCHEMA_NAME = "enchron-pico.upstream-plan@1"
BOX_MAP_SCHEMA = "enchron-pico.upstream-box-map@1"
SKIPPED_CLASSIFICATIONS = frozenset({"refactor", "ignore"})


def load_box_map(root: Path) -> dict[str, dict[str, Any]]:
    box_map_path = root / "config/upstream/box-map.json"
    if not box_map_path.is_file():
        raise FileNotFoundError(f"missing box-map: {box_map_path}")
    doc = uc.load_json(box_map_path)
    if not isinstance(doc, dict) or doc.get("schema") != BOX_MAP_SCHEMA:
        raise ValueError(f"invalid box-map schema in {box_map_path}")
    boxes_raw = doc.get("boxes")
    if not isinstance(boxes_raw, list) or not boxes_raw:
        raise ValueError(f"box-map must define non-empty boxes list: {box_map_path}")
    boxes: dict[str, dict[str, Any]] = {}
    for entry in boxes_raw:
        if not isinstance(entry, dict) or not isinstance(entry.get("id"), str) or not entry["id"].strip():
            raise ValueError("each box entry requires a non-empty string id")
        bid = entry["id"].strip()
        if bid in boxes:
            raise ValueError(f"duplicate box id in box-map: {bid}")
        writes = entry.get("writes")
        if not isinstance(writes, list) or not writes:
            raise ValueError(f"box {bid} must declare non-empty writes")
        for scope in writes:
            write_set.WriteScope.parse(scope)
        boxes[bid] = entry
    return boxes


def _resolve_box_for_path(path: str, boxes: dict[str, dict[str, Any]]) -> str | None:
    best_id: str | None = None
    best_len = -1
    for bid, entry in boxes.items():
        for prefix in entry.get("upstreamPrefixes", []) or []:
            if isinstance(prefix, str) and prefix and (path == prefix or path.startswith(prefix)):
                if len(prefix) > best_len:
                    best_len = len(prefix)
                    best_id = bid
    return best_id


def _load_triage_doc(root: Path, sha: str, upstream_root: Path | None = None) -> dict[str, Any]:
    triage_dir = root / "config/upstream/triage"
    candidate_sha = sha.strip()
    if upstream_root is not None:
        resolved = uc.git_rev_parse(upstream_root, candidate_sha)
        if resolved:
            candidate_sha = resolved
    sha8 = candidate_sha[:8]
    triage_path = triage_dir / f"{sha8}.json"
    if not triage_path.is_file():
        raise FileNotFoundError(f"missing triage record: config/upstream/triage/{sha8}.json")
    doc = uc.load_json(triage_path)
    if not isinstance(doc, dict) or doc.get("schema") != "enchron-pico.upstream-triage@1":
        raise ValueError(f"invalid triage schema: {triage_path}")
    return doc


def validate_box_map_disjoint(root: Path) -> write_set.WritePlan:
    boxes = load_box_map(root)
    payload = {
        "version": 1,
        "tasks": [
            {
                "id": bid,
                "dependsOn": [d for d in (entry.get("dependsOn") or []) if d in boxes],
                "writes": list(entry["writes"]),
            }
            for bid, entry in boxes.items()
        ],
    }
    plan = write_set.WritePlan.parse(payload)
    conflicts = plan.conflicts()
    if conflicts:
        details = ", ".join(
            f"{c.first_task}({c.first_scope}) <-> {c.second_task}({c.second_scope})"
            for c in conflicts
        )
        raise write_set.WriteSetError(f"box-map write-set conflict: {details}")
    return plan


def plan_commit(
    root: Path,
    sha: str,
    upstream_root: Path | None = None,
) -> dict[str, Any]:
    up = uc.resolve_upstream_root(upstream_root)
    triage = _load_triage_doc(root, sha, up)
    boxes = load_box_map(root)

    full_sha = str(triage.get("sha") or sha)
    items_by_box: dict[str, list[dict[str, Any]]] = {}
    skipped_items: list[dict[str, Any]] = []
    unmapped_paths: list[str] = []

    for item in triage.get("items", []) or []:
        if not isinstance(item, dict):
            continue
        classification = str(item.get("classification") or "")
        if classification in SKIPPED_CLASSIFICATIONS:
            skipped_items.append(item)
            continue
        path = str(item.get("path") or "")
        box_id = item.get("box") if isinstance(item.get("box"), str) and item.get("box") in boxes else None
        if box_id is None:
            box_id = _resolve_box_for_path(path, boxes)
        if box_id is None:
            unmapped_paths.append(path)
            continue
        items_by_box.setdefault(box_id, []).append(item)

    if unmapped_paths:
        raise ValueError(f"unmapped actionable paths in box-map: {', '.join(sorted(unmapped_paths))}")

    active_ids = set(items_by_box.keys())
    if not active_ids:
        return {
            "schema": SCHEMA_NAME,
            "sha": full_sha,
            "sha8": full_sha[:8],
            "generatedAt": uc.utc_now_iso(),
            "noOp": True,
            "safe": True,
            "planDigest": None,
            "conflicts": [],
            "skippedCount": len(skipped_items),
            "waves": [],
            "writePlan": {"version": 1, "tasks": []},
        }

    write_plan_payload: dict[str, Any] = {
        "version": 1,
        "tasks": [],
    }
    for bid in sorted(active_ids):
        entry = boxes[bid]
        deps = [d for d in (entry.get("dependsOn") or []) if d in active_ids]
        write_plan_payload["tasks"].append(
            {
                "id": bid,
                "dependsOn": deps,
                "writes": list(entry["writes"]),
            }
        )

    plan = write_set.WritePlan.parse(write_plan_payload)
    conflicts = plan.conflicts()
    if conflicts:
        details = ", ".join(
            f"{c.first_task}({c.first_scope}) <-> {c.second_task}({c.second_scope})"
            for c in conflicts
        )
        raise write_set.WriteSetError(f"disjoint write-set violation: {details}")

    ws_report = write_set.report(plan)

    wave_groups: dict[tuple[int, str], list[dict[str, Any]]] = {}
    for bid in sorted(active_ids):
        entry = boxes[bid]
        wave = str(entry.get("wave") or "Z")
        rank = int(entry.get("rank", 99))
        deps = sorted(d for d in (entry.get("dependsOn") or []) if d in active_ids)
        box_plan = {
            "id": bid,
            "wave": wave,
            "rank": rank,
            "dependsOn": deps,
            "writes": list(entry["writes"]),
            "testCommands": list(entry.get("testCommands") or []),
            "items": [
                {
                    "path": it["path"],
                    "classification": it["classification"],
                    "status": it["status"],
                }
                for it in items_by_box[bid]
            ],
        }
        wave_groups.setdefault((rank, wave), []).append(box_plan)

    waves: list[dict[str, Any]] = []
    for (rank, wave), wave_boxes in sorted(wave_groups.items()):
        waves.append(
            {
                "wave": wave,
                "rank": rank,
                "boxes": sorted(wave_boxes, key=lambda b: b["id"]),
            }
        )

    return {
        "schema": SCHEMA_NAME,
        "sha": full_sha,
        "sha8": full_sha[:8],
        "generatedAt": uc.utc_now_iso(),
        "noOp": False,
        "safe": bool(ws_report["safe"]),
        "planDigest": ws_report["planDigest"],
        "conflicts": ws_report["conflicts"],
        "skippedCount": len(skipped_items),
        "waves": waves,
        "writePlan": plan.canonical_payload(),
    }


def render_plan(doc: dict[str, Any]) -> str:
    lines = [
        f"sha: {doc['sha']} (safe={doc['safe']}, noOp={doc['noOp']}, skipped={doc['skippedCount']})",
    ]
    if doc.get("planDigest"):
        lines.append(f"planDigest: {doc['planDigest']}")
    if not doc.get("waves"):
        lines.append("  no actionable boxes (pure refactor/ignore commit)")
        return "\n".join(lines)
    for w in doc["waves"]:
        lines.append(f"Wave {w['wave']} (rank={w['rank']}):")
        for b in w["boxes"]:
            deps = ", ".join(b["dependsOn"]) if b["dependsOn"] else "none"
            lines.append(f"  - {b['id']} (dependsOn={deps}, files={len(b['items'])})")
            lines.append(f"    writes: {', '.join(b['writes'])}")
            for cmd in b["testCommands"]:
                lines.append(f"    test: {cmd}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_plan")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)

    doc = plan_commit(args.repo_root.resolve(), args.sha, args.upstream_root)
    if args.as_json:
        print(json.dumps(doc, indent=2, ensure_ascii=False))
    else:
        print(render_plan(doc))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
