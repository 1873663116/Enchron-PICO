from __future__ import annotations

import datetime
import json
import sys
from pathlib import Path
from typing import Any

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
VERIFICATION_DIR = SCRIPTS_DIR / "verification"
for _p in (SCRIPTS_DIR, VERIFICATION_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from harness.budgets import BudgetProvider
from harness.controller import ControllerClient
from harness.failures import InstrumentFault
from report import EXIT_ENGINE, EXIT_OK, EXIT_TERMINAL, write_json
import transport


def _debug_dir(root: Path, session: str) -> Path:
    d = root / ".scratch/console/debug" / session
    d.mkdir(parents=True, exist_ok=True)
    return d


def run_op(
    root: Path,
    verb: str,
    args_dict: dict[str, Any],
    session: str | None = None,
    device: str | None = None,
    lane: str = "simulator",
) -> tuple[int, dict[str, Any]]:
    client = ControllerClient(
        lane=lane,
        budgets=BudgetProvider(),
        run=transport.in_process_runner,
    )
    cli_args = ["--args-json", json.dumps(args_dict, ensure_ascii=False)]
    if device:
        cli_args.extend(["--device", device])
    t0 = datetime.datetime.now(datetime.timezone.utc)
    try:
        resp = client.invoke(verb, cli_args)
    except InstrumentFault as fault:
        payload = {"verb": verb, "ok": False, "fault": fault.kind, "evidence": dict(fault.evidence)}
        return EXIT_ENGINE, payload
    ms = int((datetime.datetime.now(datetime.timezone.utc) - t0).total_seconds() * 1000)
    ok = resp.failure is None
    record = {
        "timestamp": t0.isoformat(),
        "verb": verb,
        "args": args_dict,
        "ok": ok,
        "durationMs": ms,
        "payload": resp.document.get("payload", {}),
        "failure": None if ok else {"kind": resp.failure.kind, "evidence": dict(resp.failure.evidence)},
    }
    if session:
        sdir = _debug_dir(root, session)
        log_file = sdir / "ops.jsonl"
        with log_file.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(record, ensure_ascii=False) + "\n")
    return (EXIT_OK if ok else EXIT_TERMINAL), record


def replay_session(root: Path, session: str, device: str | None = None) -> tuple[int, dict[str, Any]]:
    log_file = root / ".scratch/console/debug" / session / "ops.jsonl"
    if not log_file.is_file():
        return EXIT_TERMINAL, {"error": f"debug session not found: {session}"}
    diffs: list[dict[str, Any]] = []
    entries = [json.loads(line) for line in log_file.read_text(encoding="utf-8").splitlines() if line.strip()]
    for idx, entry in enumerate(entries):
        code, replayed = run_op(root, entry["verb"], entry.get("args", {}), session=None, device=device)
        if replayed.get("ok") != entry.get("ok"):
            diffs.append({"index": idx, "verb": entry["verb"], "recordedOk": entry.get("ok"), "replayedOk": replayed.get("ok"), "exitCode": code})
    result = {"session": session, "total": len(entries), "diffs": diffs, "ok": not diffs}
    return (EXIT_OK if not diffs else EXIT_TERMINAL), result


def scaffold_unit(root: Path, session: str) -> tuple[int, dict[str, Any]]:
    log_file = root / ".scratch/console/debug" / session / "ops.jsonl"
    if not log_file.is_file():
        return EXIT_TERMINAL, {"error": f"debug session not found: {session}"}
    entries = [json.loads(line) for line in log_file.read_text(encoding="utf-8").splitlines() if line.strip()]
    actions = [
        {"verb": "device.app-command" if e["verb"] == "app-command" else "device.command", "args": e.get("args", {})}
        for e in entries
    ]
    draft = {
        "id": f"draft-{session}",
        "layer": 3,
        "requires": ["emulator"],
        "role": "draft",
        "actions": actions or [{"verb": "device.snapshot", "args": {}}],
        "terminal": {"kind": "assert", "path": "commandResult.ok", "equals": True},
    }
    out_path = root / ".scratch/console/debug" / session / f"draft-{session}.md"
    out_path.write_text(f"---\n{json.dumps(draft, indent=2)}\n---\n\n# Draft {session}\n", encoding="utf-8")
    return EXIT_OK, {"session": session, "draftPath": out_path.relative_to(root).as_posix(), "actions": len(actions)}
