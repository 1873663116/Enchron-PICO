#!/usr/bin/env python3
from __future__ import annotations

import json
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, Mapping, Optional

VERIFICATION = Path(__file__).resolve().parents[2] / "verification"
if str(VERIFICATION) not in sys.path:
    sys.path.insert(0, str(VERIFICATION))

from harness.budgets import BudgetProvider
from harness.controller import ControllerClient
from harness.failures import InstrumentFault
from regression.core.events import now_rfc3339_millis

TIMELINE_FILENAME = "timeline.jsonl"
SNAPSHOT_KIND = "snapshot"
MARK_KIND = "mark"
AGENT_MODE = "agent"
HUMAN_MODE = "human"
SESSION_MODES = (AGENT_MODE, HUMAN_MODE)
ENSURE_STAGE = "ensure"
HALT_STAGE = "halt"
SESSION_STAGES = (ENSURE_STAGE, HALT_STAGE)


class SessionToolError(ValueError):
    pass


@dataclass(frozen=True)
class TimelineEntry:
    recorded_at: str
    kind: str
    reading: Mapping[str, Any]

    def payload_line(self) -> Dict[str, Any]:
        return {
            "recordedAt": self.recorded_at,
            "kind": self.kind,
            "reading": dict(self.reading),
        }


def run(
    mode: str,
    device: str,
    stage: str,
    execution_input: Optional[str] = None,
    output_directory: Optional[str] = None,
    lane: str = "simulator",
) -> Dict[str, Any]:
    if mode not in SESSION_MODES:
        raise SessionToolError(f"session runs in {' or '.join(SESSION_MODES)} mode, not {mode!r}")
    if stage not in SESSION_STAGES:
        raise SessionToolError(f"session drives the {' or '.join(SESSION_STAGES)} stage, not {stage!r}")
    if not isinstance(device, str) or not device:
        raise SessionToolError("session needs the device it drives")

    client = ControllerClient(lane=lane, budgets=BudgetProvider())
    verb = "ensure-session" if stage == ENSURE_STAGE else "halt"
    args = ["--device", device, "--args-json", json.dumps({"device": device})]
    try:
        resp = client.invoke(verb, args)
    except InstrumentFault as fault:
        return {
            "mode": mode,
            "stage": stage,
            "device": device,
            "succeeded": False,
            "failure": {"class": "instrument", "kind": fault.kind, "evidence": dict(fault.evidence)},
        }
    return {
        "mode": mode,
        "stage": stage,
        "device": device,
        "succeeded": resp.failure is None,
        "recordedAt": now_rfc3339_millis(),
        "payload": resp.document.get("payload", {}),
    }
