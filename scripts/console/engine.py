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

from guard import GuardrailHit, Supervisor
from harness.budgets import Budget, BudgetProvider
from harness.controller import ControllerClient
from harness.failures import InstrumentFault
from harness.waits import wait_for
import known
from model import Plan, Report, Step, StepOutcome, TerminalOutcome
import reuse
import transport
from report import (
    EXIT_ENGINE,
    EXIT_GUARDRAIL,
    EXIT_KNOWN,
    EXIT_OK,
    EXIT_TERMINAL,
    plan_payload,
    report_payload,
    write_json,
)


def _lookup_path(payload: Any, dotted: str) -> Any:
    cur = payload
    for part in dotted.split("."):
        if isinstance(cur, dict) and part in cur:
            cur = cur[part]
        elif isinstance(cur, list):
            try:
                cur = cur[int(part)]
            except (ValueError, IndexError):
                return None
        else:
            return None
    return cur


def _resolve_refs(args: dict[str, Any], captured: dict[str, Any]) -> dict[str, Any]:
    resolved: dict[str, Any] = {}
    for key, val in args.items():
        if isinstance(val, str) and val.startswith("$"):
            ref_name = val[1:]
            resolved[key] = captured.get(ref_name, val)
        elif isinstance(val, dict):
            resolved[key] = _resolve_refs(val, captured)
        else:
            resolved[key] = val
    return resolved


def _transport_verb_and_args(step: Step, args: dict[str, Any]) -> tuple[str, dict[str, Any]]:
    if step.verb == "device.session.ensure":
        return "ensure-session", args
    if step.verb == "device.snapshot":
        return "snapshot", args
    if step.verb == "device.capture-frames":
        return "simulator-screenshot", args
    if step.verb == "device.command":
        action = str(args.get("action") or "tap")
        return action, args
    if step.verb == "device.app-command":
        return "app-command", {"verb": args.get("verb", "snapshot"), "arguments": args.get("arguments", {})}
    if step.verb == "device.app-commands":
        return "app-command", {"verb": "snapshot", "arguments": {}}
    if step.verb == "device.probe":
        return "app-command", {"verb": str(args.get("probe") or "snapshot"), "arguments": {}}
    if step.verb == "device.viewing-storage":
        return "app-command", {"verb": "viewingStorageProbe", "arguments": {}}
    if step.verb == "device.stage-media":
        return "media-push", args
    if step.verb == "device.home":
        return "app-command", {"verb": "resetState", "arguments": {}}
    if step.verb == "device.set-stereo-layout":
        return "app-command", {"verb": "setStereoLayout", "arguments": {"layout": args.get("layout", "MONO")}}
    if step.verb == "device.connect-source":
        return "remote-preflight-faults", args
    if step.verb == "device.fault-source":
        return "remote-preflight-faults", args
    if step.verb == "app.relaunch":
        return "relaunch", {}
    return "app-command", {"verb": "snapshot", "arguments": args}


def execute_plan(
    root: Path,
    plan: Plan,
    timeout_scale: float = 1.0,
    budgets: BudgetProvider | None = None,
    client: ControllerClient | None = None,
) -> Report:
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    evidence_dir = root / "TestEvidence/console" / plan.unit / stamp
    steps_dir = evidence_dir / "steps"
    steps_dir.mkdir(parents=True, exist_ok=True)
    write_json(evidence_dir / "plan.json", plan_payload(plan))

    lane = "device" if plan.target and not plan.target.startswith("emulator-") else "simulator"
    active_budgets = budgets or BudgetProvider()
    active_client = client or ControllerClient(
        lane=lane,
        budgets=active_budgets,
        run=transport.in_process_runner,
    )
    supervisor = Supervisor(plan.guardrails, timeout_scale)

    outcomes: list[StepOutcome] = []
    captured: dict[str, Any] = {}
    last_payload: dict[str, Any] = {}
    guardrail_aborted = False
    engine_fault = False
    started_at = datetime.datetime.now(datetime.timezone.utc)

    for step in plan.steps:
        step_start = datetime.datetime.now(datetime.timezone.utc)
        resolved_args = _resolve_refs(dict(step.args), captured)
        ok = True
        detail = "ok"
        step_payload: dict[str, Any] = {}
        try:
            supervisor.before(step.verb, last_payload if last_payload else None)
            if step.verb == "device.await":
                probe_name = str(resolved_args.get("probe") or "playbackProbe")
                field_path = str(resolved_args.get("field") or "")
                target_val = resolved_args.get("equals")
                mode = str(resolved_args.get("mode") or "equals")
                timeout_s = max(0.5, float(resolved_args.get("timeoutMs", 2500)) / 1000.0)
                interval_s = max(0.2, float(resolved_args.get("intervalMs", 400)) / 1000.0)
                latest_payload: dict[str, Any] = {}

                def _poll() -> dict[str, Any] | None:
                    c_args = ["--args-json", json.dumps({"verb": probe_name, "arguments": {}}, ensure_ascii=False)]
                    if plan.target and plan.target != "local":
                        c_args.extend(["--device", plan.target])
                    r = active_client.invoke("app-command", c_args)
                    p = dict(r.document.get("payload", {}))
                    latest_payload.clear()
                    latest_payload.update(p)
                    v = _lookup_path(p, field_path) if field_path else None
                    if mode == "settle":
                        if target_val is not None:
                            return p if v == target_val else None
                        if isinstance(v, (int, float)) and v > 0:
                            return p
                        return None
                    return p if v == target_val else None

                try:
                    base_budget = active_budgets.budget(lane, "presentation-settle")
                    wait_budget = Budget(seconds=min(timeout_s, base_budget.seconds), provenance=base_budget.provenance)
                    step_payload = wait_for(
                        label=f"await:{probe_name}.{field_path}",
                        probe=_poll,
                        budget=wait_budget,
                        observe=lambda: [dict(latest_payload)] if latest_payload else [],
                        poll_interval_seconds=interval_s,
                    )
                except InstrumentFault:
                    if mode == "settle" and latest_payload:
                        step_payload = dict(latest_payload)
                    else:
                        raise
            else:
                t_verb, t_args = _transport_verb_and_args(step, resolved_args)
                if step.verb == "device.capture-frames":
                    t_args = dict(t_args)
                    t_args["outputDir"] = str(evidence_dir / "frames")
                cli_args = ["--args-json", json.dumps(t_args, ensure_ascii=False)]
                if plan.target and plan.target != "local":
                    cli_args.extend(["--device", plan.target])
                resp = active_client.invoke(t_verb, cli_args)
                step_payload = dict(resp.document.get("payload", {}))
                if resp.failure is not None:
                    ok = False
                    detail = f"{resp.failure.kind}: {resp.failure.evidence.get('diagnosis', '')}"
            if ok and step.expect is not None:
                actual = _lookup_path(step_payload, step.expect.path)
                if step.expect.contains is not None:
                    if step.expect.contains not in str(actual):
                        ok = False
                        detail = f"expected {step.expect.path} to contain {step.expect.contains!r}, got {actual!r}"
                elif actual != step.expect.equals:
                    ok = False
                    detail = f"expected {step.expect.path} == {step.expect.equals!r}, got {actual!r}"
            if step.capture and ok:
                for var_name, dotted in step.capture.items():
                    captured[var_name] = _lookup_path(step_payload, dotted)
            elapsed_ms = int((datetime.datetime.now(datetime.timezone.utc) - step_start).total_seconds() * 1000)
            supervisor.after(step.verb, 600_000, elapsed_ms, step_payload)
        except GuardrailHit as hit:
            ok = False
            detail = hit.detail
            guardrail_aborted = True
        except InstrumentFault as fault:
            ok = False
            detail = f"instrument:{fault.kind}: {fault.evidence}"
            engine_fault = True
        elapsed_ms = int((datetime.datetime.now(datetime.timezone.utc) - step_start).total_seconds() * 1000)
        hits = supervisor.drain()
        write_json(steps_dir / f"{step.index:02d}-{step.verb}.json", {"ok": ok, "detail": detail, "payload": step_payload})
        outcomes.append(
            StepOutcome(
                index=step.index,
                verb=step.verb,
                ok=ok,
                duration_ms=elapsed_ms,
                detail=detail,
                guardrails=hits,
                payload=step_payload,
            )
        )
        if step_payload:
            last_payload = step_payload
        if guardrail_aborted or engine_fault:
            break

    for td_step in plan.teardown_steps:
        try:
            td_verb, td_args = _transport_verb_and_args(td_step, dict(td_step.args))
            td_cli = ["--args-json", json.dumps(td_args, ensure_ascii=False)]
            if plan.target and plan.target != "local":
                td_cli.extend(["--device", plan.target])
            active_client.invoke(td_verb, td_cli)
        except Exception:
            pass

    term_ok = False
    term_detail = ""
    if plan.terminal.kind == "exit":
        term_ok = all(s.ok for s in outcomes) and not guardrail_aborted and not engine_fault
        term_detail = "all steps exited cleanly" if term_ok else "one or more steps failed"
    elif plan.terminal.kind == "assert":
        val = _lookup_path(last_payload, plan.terminal.path or "")
        term_ok = (val == plan.terminal.equals) and all(s.ok for s in outcomes)
        term_detail = f"{plan.terminal.path}={val!r} (expected {plan.terminal.equals!r})"
    elif plan.terminal.kind == "artifact":
        art = evidence_dir / (plan.terminal.path or "")
        term_ok = art.exists() or any(
            (steps_dir / f"{s.index:02d}-{s.verb}.json").exists() for s in outcomes
        )
        term_detail = f"artifact {plan.terminal.path} {'present' if term_ok else 'missing'}"

    terminal_outcome = TerminalOutcome(kind=plan.terminal.kind, ok=term_ok, detail=term_detail)
    total_ms = int((datetime.datetime.now(datetime.timezone.utc) - started_at).total_seconds() * 1000)

    if guardrail_aborted:
        verdict = "blocked"
        exit_code = EXIT_GUARDRAIL
    elif engine_fault:
        verdict = "engine-fault"
        exit_code = EXIT_ENGINE
    elif term_ok and all(s.ok for s in outcomes):
        verdict = "passed"
        exit_code = EXIT_OK
    elif known.matching(root, plan.unit, outcomes) is not None:
        verdict = "known"
        exit_code = EXIT_KNOWN
    else:
        verdict = "failed"
        exit_code = EXIT_TERMINAL

    report = Report(
        unit=plan.unit,
        digest=plan.digest,
        product_digest=reuse.product_digest(root),
        verdict=verdict,
        tier=plan.tier,
        duration_ms=total_ms,
        steps=tuple(outcomes),
        terminal=terminal_outcome,
        evidence_dir=evidence_dir.relative_to(root).as_posix(),
        exit_code=exit_code,
    )
    write_json(evidence_dir / "report.json", report_payload(report))
    index_path = root / "TestEvidence/console/index.jsonl"
    index_path.parent.mkdir(parents=True, exist_ok=True)
    with index_path.open("a", encoding="utf-8") as handle:
        handle.write(
            json.dumps(
                {
                    "unit": report.unit,
                    "digest": report.digest,
                    "verdict": report.verdict,
                    "tier": report.tier,
                    "exitCode": report.exit_code,
                    "evidenceDir": report.evidence_dir,
                    "timestamp": stamp,
                },
                sort_keys=True,
            )
            + "\n"
        )
    return report
