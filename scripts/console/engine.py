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
import oracles
import reuse
from selector_resolver import SelectorRegistry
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


REMOTE_SOURCE_APP_COMMANDS = frozenset(
    {
        "addWebDavSource",
        "addSmbSource",
        "connectMediaServer",
        "embySignIn",
        "injectCertPin",
        "simulateCertChanged",
        "moonlightGenerateIdentity",
        "moonlightProbeHost",
        "moonlightPair",
        "moonlightApps",
        "moonlightSettings",
        "moonlightStart",
        "moonlightDisconnect",
        "moonlightSendInput",
    }
)

REMOTE_SOURCE_UNIT_TOKENS = (
    "webdav",
    "smb",
    "emby",
    "plex",
    "jellyfin",
    "moonlight",
    "media-server",
    "chaos",
    "fault-recovery",
    "surface-parity",
    "journey-d2",
    "journey-d3",
    "journey-d5",
    "journey-d6",
    "journey-smoke",
)


def plan_touches_remote_sources(plan: Plan) -> bool:
    unit_lower = plan.unit.lower()
    if any(tok in unit_lower for tok in REMOTE_SOURCE_UNIT_TOKENS):
        return True
    for step in plan.steps:
        if step.verb in (
            "device.mock-service",
            "device.connect-source",
            "device.fault-source",
            "device.source-facts",
            "device.chaos",
        ):
            return True
        if step.verb == "device.app-command":
            rpc_verb = str(step.args.get("verb") or "")
            if rpc_verb in REMOTE_SOURCE_APP_COMMANDS:
                return True
            if rpc_verb == "resetState" and str(step.args.get("arguments", {}).get("keepSources", "")).lower() == "false":
                return True
    return False


def _transport_verb_and_args(
    step: Step,
    args: dict[str, Any],
    *,
    clear_sources: bool = False,
) -> tuple[str, dict[str, Any]]:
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
        return "app-command", {
            "verb": "resetState",
            "arguments": {
                "keepSources": "false" if clear_sources else "true",
                "resetLibrary": "true",
            },
        }
    if step.verb == "device.set-stereo-layout":
        return "app-command", {"verb": "setStereoLayout", "arguments": {"layout": args.get("layout", "MONO")}}
    if step.verb == "device.connect-source":
        return "remote-preflight-faults", args
    if step.verb == "device.fault-source":
        return "remote-preflight-faults", args
    if step.verb == "app.relaunch":
        return "relaunch", {}
    if step.verb == "device.camera":
        return "camera", args
    if step.verb == "device.interact-batch":
        return "interact-batch", args
    if step.verb == "device.perf-trace":
        return "perf-trace", args
    if step.verb == "device.runtime-audit":
        return "runtime-audit", {}
    if step.verb == "device.set-locale":
        return "set-locale", args
    if step.verb == "device.mock-service":
        return "mock-service", args
    if step.verb == "device.chaos":
        return "chaos", args
    return "app-command", {"verb": "snapshot", "arguments": args}


def execute_plan(
    root: Path,
    plan: Plan,
    timeout_scale: float = 1.0,
    budgets: BudgetProvider | None = None,
    client: ControllerClient | None = None,
) -> Report:
    touches_sources = plan_touches_remote_sources(plan)
    should_preserve = client is None and plan.transport == "pico-transport" and touches_sources
    if not should_preserve:
        return _execute_plan_body(
            root,
            plan,
            timeout_scale=timeout_scale,
            budgets=budgets,
            client=client,
            touches_sources=touches_sources,
        )
    with transport.preserve_user_sources(plan.target or None):
        return _execute_plan_body(
            root,
            plan,
            timeout_scale=timeout_scale,
            budgets=budgets,
            client=client,
            touches_sources=touches_sources,
        )


def _execute_plan_body(
    root: Path,
    plan: Plan,
    timeout_scale: float = 1.0,
    budgets: BudgetProvider | None = None,
    client: ControllerClient | None = None,
    *,
    touches_sources: bool = False,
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
    last_snapshot: dict[str, Any] = {}
    prev_snapshot: dict[str, Any] = {}
    last_probe: dict[str, Any] = {}
    prev_probe: dict[str, Any] = {}
    frame_history: list[str] = []
    perf_intervals_history: list[float] = []
    perf_interval_windows: list[list[float]] = []
    rss_history_mb: list[float] = []
    resource_snapshots_history: list[dict[str, Any]] = []
    live_samples_history: list[dict[str, Any]] = []
    spatial_overviews_history: list[dict[str, Any]] = []
    active_locale = "en"
    selector_registry = SelectorRegistry(root)
    oracle_verdicts: list[oracles.OracleVerdict] = []
    guardrail_aborted = False
    engine_fault = False
    started_at = datetime.datetime.now(datetime.timezone.utc)

    for step in plan.steps:
        step_start = datetime.datetime.now(datetime.timezone.utc)
        resolved_args = _resolve_refs(dict(step.args), captured)
        if step.verb == "device.command":
            resolved_args = selector_registry.resolve_runtime_args(resolved_args, locale=active_locale)
        elif step.verb == "device.interact-batch" and isinstance(resolved_args.get("actions"), list):
            resolved_args["actions"] = [
                selector_registry.resolve_runtime_args(item, locale=active_locale) if isinstance(item, dict) else item
                for item in resolved_args["actions"]
            ]
        ok = True
        detail = "ok"
        step_payload: dict[str, Any] = {}
        try:
            supervisor.before(step.verb, last_payload if last_payload else None)
            if step.verb == "device.assert-oracle":
                kind = str(resolved_args.get("kind") or "")
                verdict_obj: oracles.OracleVerdict | None = None
                if kind == "visual.non-black":
                    path_str = str(resolved_args.get("afterFrame") or (frame_history[-1] if frame_history else ""))
                    if not path_str or not Path(path_str).is_file():
                        verdict_obj = oracles.OracleVerdict(kind, "Indeterminate", "no captured PNG frame available")
                    else:
                        verdict_obj = oracles.evaluate_visual_non_black(Path(path_str).read_bytes())
                elif kind in ("visual.motion", "visual.subtitle-roi", "visual.camera-6dof-delta"):
                    before_str = str(resolved_args.get("beforeFrame") or (frame_history[-2] if len(frame_history) >= 2 else ""))
                    after_str = str(resolved_args.get("afterFrame") or (frame_history[-1] if len(frame_history) >= 1 else ""))
                    if not before_str or not after_str or not Path(before_str).is_file() or not Path(after_str).is_file():
                        verdict_obj = oracles.OracleVerdict(kind, "Indeterminate", "need two captured PNG frames")
                    else:
                        b_bytes, a_bytes = Path(before_str).read_bytes(), Path(after_str).read_bytes()
                        min_d = float(resolved_args.get("minDelta", 0.004 if kind == "visual.motion" else (0.008 if kind == "visual.subtitle-roi" else 0.015)))
                        if kind == "visual.motion":
                            verdict_obj = oracles.evaluate_visual_motion(b_bytes, a_bytes, min_delta=min_d)
                        elif kind == "visual.subtitle-roi":
                            verdict_obj = oracles.evaluate_visual_subtitle_roi(
                                b_bytes, a_bytes, expect_visible=bool(resolved_args.get("expectVisible", True)), min_delta=min_d
                            )
                        else:
                            verdict_obj = oracles.evaluate_visual_camera_delta(b_bytes, a_bytes, min_delta=min_d)
                elif kind == "audio.pcm":
                    verdict_obj = oracles.evaluate_audio_pcm(
                        last_probe or last_payload,
                        expect_audible=bool(resolved_args.get("expectAudible", True)),
                        expected_channels=resolved_args.get("expectedChannels"),
                        max_av_drift_ms=float(resolved_args.get("maxAvDriftMs", oracles.DEFAULT_MAX_AV_DRIFT_MS)),
                    )
                elif kind == "semantics.hygiene":
                    verdict_obj = oracles.evaluate_semantics_hygiene(
                        last_snapshot or last_payload,
                        probe_payload=last_probe or None,
                        expected_issue_code=str(resolved_args.get("expectedIssueCode") or ""),
                    )
                elif kind == "transition.invariants":
                    verdict_obj = oracles.evaluate_transition_invariants(
                        prev_probe,
                        last_probe or last_payload,
                        expect_presentation=resolved_args.get("expectPresentation"),
                        expect_failure_rollback=bool(resolved_args.get("expectFailureRollback", False)),
                    )
                elif kind == "perf.smoothness":
                    verdict_obj = oracles.evaluate_smoothness_and_jank(
                        perf_intervals_history,
                        interval_windows_ms=perf_interval_windows or None,
                        nominal_fps=float(resolved_args.get("nominalFps", 60.0)),
                        rss_samples_mb=rss_history_mb,
                    )
                elif kind in (
                    "perf.resource-slope",
                    "perf.burst-latency",
                    "perf.operation-distribution",
                    "perf.soak-stability",
                ):
                    verdict_obj = oracles.evaluate_perf_oracle(
                        kind,
                        resolved_args,
                        default_snapshots=resource_snapshots_history,
                        default_live_samples=live_samples_history,
                        default_spatial_overviews=spatial_overviews_history,
                    )
                if verdict_obj is None:
                    ok = False
                    detail = f"unsupported oracle kind: {kind!r}"
                else:
                    oracle_verdicts.append(verdict_obj)
                    step_payload = verdict_obj.to_dict()
                    ok = verdict_obj.ok
                    detail = verdict_obj.summary
            elif step.verb == "device.await":
                probe_name = str(resolved_args.get("probe") or "playbackProbe")
                field_path = str(resolved_args.get("field") or "")
                target_val = resolved_args.get("equals")
                gte_val = resolved_args.get("gte")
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
                    if gte_val is not None:
                        return p if isinstance(v, (int, float)) and v >= gte_val else None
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
                t_verb, t_args = _transport_verb_and_args(step, resolved_args, clear_sources=touches_sources)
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
                for dotted, var_name in step.capture.items():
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
            if step.verb == "device.snapshot":
                prev_snapshot = last_snapshot
                last_snapshot = step_payload
            elif step.verb in ("device.probe", "device.await", "device.app-command", "device.viewing-storage"):
                prev_probe = last_probe
                last_probe = step_payload
            elif step.verb == "device.capture-frames":
                for fpath in step_payload.get("frames") or []:
                    if isinstance(fpath, str):
                        frame_history.append(fpath)
            elif step.verb == "device.perf-trace":
                window_dts: list[float] = []
                for dt in step_payload.get("frameIntervalsMs") or []:
                    if isinstance(dt, (int, float)):
                        val = float(dt)
                        perf_intervals_history.append(val)
                        window_dts.append(val)
                if window_dts:
                    perf_interval_windows.append(window_dts)
                if isinstance(step_payload.get("totalPssMb"), (int, float)):
                    rss_history_mb.append(float(step_payload["totalPssMb"]))
                if step_payload.get("action") == "resource-snapshot":
                    resource_snapshots_history.append(step_payload)
                elif isinstance(step_payload.get("resourceSnapshot"), dict):
                    resource_snapshots_history.append(step_payload["resourceSnapshot"])
                if step_payload.get("action") == "live" or step_payload.get("source") == "pico-perf-live":
                    live_samples_history.append(step_payload)
                if isinstance(step_payload.get("spatialOverview"), dict):
                    spatial_overviews_history.append(step_payload["spatialOverview"])
            elif step.verb == "device.set-locale" and ok:
                active_locale = str(step_payload.get("locale") or active_locale)
            elif step.verb == "device.session.ensure" and ok and step_payload.get("locale"):
                active_locale = str(step_payload["locale"])
        if not ok and not (guardrail_aborted or engine_fault):
            oracles.write_failure_bundle(
                evidence_dir / "failure-bundle",
                unit=plan.unit,
                step_index=step.index,
                step_verb=step.verb,
                diagnosis=detail,
                repro_command=f"python3 scripts/pico_console.py run {plan.unit.split('#')[0]} --tier {plan.tier}",
                oracles=oracle_verdicts,
                before_snapshot=prev_snapshot or None,
                after_snapshot=last_snapshot or None,
                probe_payload=last_probe or None,
                frame_paths=frame_history[-4:],
            )
        if guardrail_aborted or engine_fault:
            break

    for td_step in plan.teardown_steps:
        try:
            td_verb, td_args = _transport_verb_and_args(td_step, dict(td_step.args), clear_sources=touches_sources)
            td_cli = ["--args-json", json.dumps(td_args, ensure_ascii=False)]
            if plan.target and plan.target != "local":
                td_cli.extend(["--device", plan.target])
            active_client.invoke(td_verb, td_cli)
        except Exception:
            pass

    if oracle_verdicts:
        write_json(
            evidence_dir / "oracle.json",
            {
                "schema": "enchron.console.oracle@1",
                "unit": plan.unit,
                "allPassed": all(v.ok for v in oracle_verdicts),
                "verdicts": [v.to_dict() for v in oracle_verdicts],
            },
        )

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
        if plan.terminal.path == "oracle.json":
            term_ok = art.is_file() and bool(oracle_verdicts) and all(v.ok for v in oracle_verdicts)
        else:
            term_ok = art.exists() or any(
                (steps_dir / f"{s.index:02d}-{s.verb}.json").exists() for s in outcomes
            )
        term_detail = f"artifact {plan.terminal.path} {'present' if term_ok else 'missing'}"

    terminal_outcome = TerminalOutcome(kind=plan.terminal.kind, ok=term_ok, detail=term_detail)
    total_ms = int((datetime.datetime.now(datetime.timezone.utc) - started_at).total_seconds() * 1000)

    allow_known_downgrade = not plan.unit.startswith("journey-")
    if guardrail_aborted:
        verdict = "blocked"
        exit_code = EXIT_GUARDRAIL
    elif engine_fault:
        verdict = "engine-fault"
        exit_code = EXIT_ENGINE
    elif term_ok and all(s.ok for s in outcomes):
        verdict = "passed"
        exit_code = EXIT_OK
    elif allow_known_downgrade and known.matching(root, plan.unit, outcomes) is not None:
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
