#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import shutil
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
SCRIPTS_DIR = CONSOLE_DIR.parent
REPO_ROOT = SCRIPTS_DIR.parent
for _p in (CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import build_tier
from compile import Compiler, case_plan, check_all, compile_unit
import engine
import explain
from loader import load_units
import machine
import merge_gate
from model import LoadRefusal
import ops
from report import (
    EXIT_CAPABILITY,
    EXIT_ENGINE,
    EXIT_OK,
    EXIT_REFUSED,
    EXIT_TERMINAL,
    EXIT_USAGE,
    diagnostics_payload,
    failure_summary,
    plan_payload,
    render_diagnostics,
    render_plan,
    render_report,
    report_payload,
)
import static_tier
import transport
import upstream_dashboard
import upstream_plan
import upstream_promote
import upstream_snapshot
import upstream_triage


def _profile(root: Path, machine_name: str | None):
    if machine_name:
        return machine.synthetic(machine_name)
    return machine.probe(root)


def _host_profile(root: Path, machine_name: str | None):
    if machine_name:
        return machine.synthetic(machine_name)
    return machine.probe_host(root)


def _ensure_emulator_profile(root: Path, machine_name: str | None, profile):
    if machine_name or profile.has("emulator"):
        return profile
    ensured = transport.ensure_emulator_online()
    if ensured.get("ok"):
        return machine.probe(root)
    return profile


def _emit(payload: Any, text: str, as_json: bool) -> None:
    if as_json:
        print(json.dumps(payload, indent=2, ensure_ascii=False))
    else:
        print(text)


def _cmd_doctor(root: Path, profile, as_json: bool) -> int:
    tier_reqs = {
        "static": {"python"},
        "build": {"python", "gradle"},
        "unit": {"python", "gradle"},
        "e2e": {"python", "emulator"},
    }
    tiers = {}
    for t, req in tier_reqs.items():
        missing = sorted(req - set(profile.capabilities))
        tiers[t] = {"available": not missing, "missing": missing}
    payload = {
        "capabilities": sorted(profile.capabilities),
        "target": profile.target,
        "physical": profile.physical,
        "tiers": tiers,
    }
    lines = [
        f"capabilities: {', '.join(payload['capabilities'])}",
        f"target: {profile.target or 'none'}",
    ]
    for t, info in tiers.items():
        lines.append(f"  tier {t}: {'ready' if info['available'] else 'missing ' + ', '.join(info['missing'])}")
    _emit(payload, "\n".join(lines), as_json)
    return EXIT_OK


def _cmd_list(root: Path, as_json: bool) -> int:
    try:
        units = load_units(root)
    except LoadRefusal as ref:
        _emit({"error": ref.code, "message": ref.message}, f"{ref.code}: {ref.message}", as_json)
        return EXIT_REFUSED
    items = [
        {
            "id": u.identifier,
            "layer": u.layer,
            "pace": u.pace,
            "requires": sorted(u.requires),
            "cases": len(u.cases),
        }
        for u in sorted(units.values(), key=lambda x: x.identifier)
    ]
    lines = [f"{i['id']}  L{i['layer']}  pace={i['pace']}  cases={i['cases']}" for i in items]
    _emit({"count": len(items), "units": items}, "\n".join(lines), as_json)
    return EXIT_OK


def _cmd_plan(root: Path, args, profile, as_json: bool) -> int:
    if args.plan_cmd == "check":
        try:
            findings = check_all(root, args.tier, profile)
        except LoadRefusal as ref:
            findings = [(ref.source or "catalog", ref.code, ref.message)]
        _emit(diagnostics_payload(findings), render_diagnostics(findings), as_json)
        if not findings:
            return EXIT_OK
        if any(code == "C004" for _, code, _ in findings):
            return EXIT_CAPABILITY
        return EXIT_REFUSED

    if len(args.units) != 1:
        _emit({"error": "exactly one unit is required"}, "usage error: pass exactly one unit", as_json)
        return EXIT_USAGE
    unit_id = args.units[0]
    try:
        plan, errors = compile_unit(root, unit_id, args.tier, profile)
    except LoadRefusal as ref:
        _emit({"code": ref.code, "message": ref.message}, f"{ref.code}: {ref.message}", as_json)
        return EXIT_REFUSED
    if errors or plan is None:
        _emit(diagnostics_payload([(unit_id, c, m) for c, m in errors]), render_diagnostics([(unit_id, c, m) for c, m in errors]), as_json)
        return EXIT_CAPABILITY if any(c == "C004" for c, _ in errors) else EXIT_REFUSED
    _emit(plan_payload(plan), render_plan(plan), as_json)
    return EXIT_OK


def _cmd_run(root: Path, args, profile, as_json: bool) -> int:
    if len(args.units) != 1:
        _emit({"error": "run accepts exactly one unit"}, "usage error: run accepts exactly one unit", as_json)
        return EXIT_USAGE
    unit_id = args.units[0]
    try:
        units = load_units(root)
        unit = units.get(unit_id)
        if unit is None:
            _emit({"code": "C011", "message": f"unknown unit {unit_id}"}, f"C011: unknown unit {unit_id}", as_json)
            return EXIT_REFUSED
        plan, errors = Compiler(root).compile(unit, args.tier, profile)
        if errors or plan is None:
            _emit(diagnostics_payload([(unit_id, c, m) for c, m in errors]), render_diagnostics([(unit_id, c, m) for c, m in errors]), as_json)
            return EXIT_CAPABILITY if any(c == "C004" for c, _ in errors) else EXIT_REFUSED
        if args.case:
            plan, case_err = case_plan(plan, unit, args.case)
            if case_err or plan is None:
                _emit({"code": "C019", "message": case_err or "case plan failed"}, f"C019: {case_err}", as_json)
                return EXIT_REFUSED
    except LoadRefusal as ref:
        _emit({"code": ref.code, "message": ref.message}, f"{ref.code}: {ref.message}", as_json)
        return EXIT_REFUSED

    report = engine.execute_plan(root, plan, timeout_scale=args.timeout_scale)
    payload = report_payload(report)
    summary = failure_summary(report, plan)
    text = summary if summary else render_report(report)
    _emit(payload, text, as_json)
    return report.exit_code


def _cmd_next(root: Path, args, as_json: bool) -> int:
    run_dir = Path(args.run_dir)
    if not run_dir.is_dir():
        _emit({"error": f"run directory missing: {run_dir}"}, f"run directory missing: {run_dir}", as_json)
        return EXIT_TERMINAL
    from regression.core.replay import replay

    view = replay(run_dir)
    ready = sorted(str(n) for n in getattr(view, "ready_nodes", ()))
    payload = {"runDir": str(run_dir), "readyNodes": ready, "nextAction": ready[0] if ready else None}
    _emit(payload, json.dumps(payload, indent=2), as_json)
    return EXIT_OK


def _cmd_evidence_pack(root: Path, args, as_json: bool) -> int:
    src = Path(args.source).resolve()
    dst = Path(args.out).resolve()
    if not src.exists():
        _emit({"error": f"evidence source missing: {src}"}, f"evidence source missing: {src}", as_json)
        return EXIT_TERMINAL
    if dst.exists():
        shutil.rmtree(dst)
    if src.is_dir():
        shutil.copytree(src, dst)
    else:
        dst.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst / src.name)
    files = sorted(p.relative_to(dst).as_posix() for p in dst.rglob("*") if p.is_file())
    manifest = {"source": str(src), "packedDir": str(dst), "files": files}
    (dst / "pack-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    _emit(manifest, f"packed {len(files)} file(s) into {dst}", as_json)
    return EXIT_OK


def _cmd_contract(root: Path, args, as_json: bool) -> int:
    if args.contract_cmd not in ("init", "audit"):
        return EXIT_USAGE
    rc, parsed, text = transport.run_accessibility_contract(root, args.contract_cmd, runtime=getattr(args, "runtime", False))
    _emit(parsed, text, as_json)
    return EXIT_OK if rc == 0 else EXIT_TERMINAL


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="pico-console")
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    parser.add_argument("--machine", default=None)
    parser.add_argument("--json", action="store_true", dest="as_json")
    sub = parser.add_subparsers(dest="cmd", required=True)

    plan = sub.add_parser("plan")
    plan_sub = plan.add_subparsers(dest="plan_cmd", required=True)
    for name in ("compile", "show", "check"):
        p = plan_sub.add_parser(name)
        if name != "check":
            p.add_argument("units", nargs="+")
        else:
            p.add_argument("--all", action="store_true")
        p.add_argument("--tier", default="static")

    run_p = sub.add_parser("run")
    run_p.add_argument("units", nargs="+")
    run_p.add_argument("--tier", default="e2e")
    run_p.add_argument("--case", default=None)
    run_p.add_argument("--timeout-scale", type=float, default=1.0)

    insp = sub.add_parser("inspect")
    insp.add_argument("unit")

    sub.add_parser("list")
    sub.add_parser("doctor")

    tier = sub.add_parser("tier")
    tier.add_argument("name", choices=["static", "build", "unit", "e2e"])
    tier.add_argument("--code-only", action="store_true")
    tier.add_argument("--gate", action="store_true")
    tier.add_argument("--no-cache", action="store_true", dest="no_cache")
    tier.add_argument("--debug-only", action="store_true", dest="debug_only")
    tier.add_argument("--smoke", action="store_true")
    tier.add_argument("--full", action="store_true")
    tier.add_argument("--real-services", action="store_true", dest="real_services")

    mg = sub.add_parser("merge")
    mg.add_argument("action", choices=["check"])
    mg.add_argument("--e2e-summary", type=Path, default=None)
    mg.add_argument("--skip-build", action="store_true")

    op_p = sub.add_parser("op")
    op_p.add_argument("verb")
    op_p.add_argument("--args", default="{}")
    op_p.add_argument("--session", default=None)
    op_p.add_argument("--device", default=None)

    rep_p = sub.add_parser("replay")
    rep_p.add_argument("session")
    rep_p.add_argument("--device", default=None)

    unit_p = sub.add_parser("unit")
    unit_sub = unit_p.add_subparsers(dest="unit_cmd", required=True)
    scaf = unit_sub.add_parser("scaffold")
    scaf.add_argument("session")

    probe_p = sub.add_parser("probe")
    probe_p.add_argument("--verb", default="ping")
    probe_p.add_argument("--args", default="{}")

    nxt = sub.add_parser("next")
    nxt.add_argument("run_dir")

    ev = sub.add_parser("evidence")
    ev_sub = ev.add_subparsers(dest="ev_cmd", required=True)
    pack = ev_sub.add_parser("pack")
    pack.add_argument("source")
    pack.add_argument("--out", required=True)

    ct = sub.add_parser("contract")
    ct_sub = ct.add_subparsers(dest="contract_cmd", required=True)
    ct_sub.add_parser("init")
    ct_audit = ct_sub.add_parser("audit")
    ct_audit.add_argument("--runtime", action="store_true")

    up = sub.add_parser("upstream")
    up_sub = up.add_subparsers(dest="upstream_cmd", required=True)
    up_snap = up_sub.add_parser("snapshot")
    up_snap.add_argument("--json", action="store_true", dest="sub_json")
    up_snap.add_argument("--upstream-root", type=Path, default=None)
    up_dash = up_sub.add_parser("dashboard")
    up_dash.add_argument("--check", action="store_true")
    up_dash.add_argument("--json", action="store_true", dest="sub_json")
    up_dash.add_argument("--upstream-root", type=Path, default=None)

    up_tri = up_sub.add_parser("triage")
    up_tri.add_argument("--sha", required=True)
    up_tri.add_argument("--no-write", action="store_true")
    up_tri.add_argument("--json", action="store_true", dest="sub_json")
    up_tri.add_argument("--upstream-root", type=Path, default=None)

    up_plan = up_sub.add_parser("plan")
    up_plan.add_argument("--sha", required=True)
    up_plan.add_argument("--json", action="store_true", dest="sub_json")
    up_plan.add_argument("--upstream-root", type=Path, default=None)

    up_pro = up_sub.add_parser("promote")
    up_pro.add_argument("--sha", required=True)
    up_pro.add_argument("--rollback", action="store_true")
    up_pro.add_argument("--dry-run", action="store_true")
    up_pro.add_argument("--skip-merge-check", action="store_true")
    up_pro.add_argument("--json", action="store_true", dest="sub_json")
    up_pro.add_argument("--upstream-root", type=Path, default=None)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    root = args.root.resolve()

    if args.cmd == "doctor":
        return _cmd_doctor(root, _profile(root, args.machine), args.as_json)
    if args.cmd == "list":
        return _cmd_list(root, args.as_json)
    if args.cmd == "plan":
        return _cmd_plan(root, args, _profile(root, args.machine), args.as_json)
    if args.cmd == "run":
        profile = _profile(root, args.machine)
        if args.tier == "e2e":
            profile = _ensure_emulator_profile(root, args.machine, profile)
        return _cmd_run(root, args, profile, args.as_json)
    if args.cmd == "inspect":
        text = explain.inspect_unit(root, args.unit) if hasattr(explain, "inspect_unit") else f"unit {args.unit}"
        _emit({"unit": args.unit, "summary": text}, text, args.as_json)
        return EXIT_OK
    if args.cmd == "tier":
        use_cache = not bool(getattr(args, "no_cache", False))
        if args.name == "static":
            code, payload = static_tier.run_static(
                root,
                code_only=args.code_only,
                gate=args.gate,
                as_json=args.as_json,
                use_cache=use_cache,
            )
            if args.as_json:
                print(json.dumps(payload, indent=2, ensure_ascii=False))
            return code
        if args.name == "build":
            profile = _host_profile(root, args.machine)
            if not profile.has("gradle"):
                _emit({"error": "missing capability: gradle"}, "missing capability: gradle", args.as_json)
                return EXIT_CAPABILITY
            code, payload = build_tier.run_build(
                root,
                as_json=args.as_json,
                use_cache=use_cache,
                debug_only=bool(getattr(args, "debug_only", False)),
            )
            if args.as_json:
                print(json.dumps(payload, indent=2, ensure_ascii=False))
            return code
        if args.name == "unit":
            profile = _host_profile(root, args.machine)
            if not profile.has("gradle"):
                _emit({"error": "missing capability: gradle"}, "missing capability: gradle", args.as_json)
                return EXIT_CAPABILITY
            code, payload = build_tier.run_unit(root, as_json=args.as_json, use_cache=use_cache)
            if args.as_json:
                print(json.dumps(payload, indent=2, ensure_ascii=False))
            return code
        if args.name == "e2e":
            profile = _ensure_emulator_profile(root, args.machine, _profile(root, args.machine))
            if not profile.has("emulator"):
                _emit({"error": "missing capability: emulator"}, "missing capability: emulator", args.as_json)
                return EXIT_CAPABILITY
            if str(root / "scripts/verification") not in sys.path:
                sys.path.insert(0, str(root / "scripts/verification"))
            import run_emulator_baseline

            mode = "smoke" if getattr(args, "smoke", False) else ("full" if args.full else "gate")
            code, payload = run_emulator_baseline.run_baseline(
                root,
                include_canaries=(mode != "smoke"),
                as_json=args.as_json,
                mode=mode,
                real_services=bool(getattr(args, "real_services", False)),
            )
            if args.as_json:
                print(json.dumps(payload, indent=2, ensure_ascii=False))
            return code
    if args.cmd == "merge":
        code, payload = merge_gate.run_merge_check(
            root, as_json=args.as_json, e2e_summary_path=args.e2e_summary, skip_build=args.skip_build
        )
        if args.as_json:
            print(json.dumps(payload, indent=2, ensure_ascii=False))
        return code
    if args.cmd == "op":
        _ensure_emulator_profile(root, args.machine, _profile(root, args.machine))
        code, payload = ops.run_op(root, args.verb, json.loads(args.args), session=args.session, device=args.device)
        _emit(payload, json.dumps(payload, indent=2, ensure_ascii=False), args.as_json)
        return code
    if args.cmd == "replay":
        _ensure_emulator_profile(root, args.machine, _profile(root, args.machine))
        code, payload = ops.replay_session(root, args.session, device=args.device)
        _emit(payload, json.dumps(payload, indent=2, ensure_ascii=False), args.as_json)
        return code
    if args.cmd == "unit":
        code, payload = ops.scaffold_unit(root, args.session)
        _emit(payload, json.dumps(payload, indent=2, ensure_ascii=False), args.as_json)
        return code
    if args.cmd == "probe":
        _ensure_emulator_profile(root, args.machine, _profile(root, args.machine))
        doc = transport.handle_verb("app-command", {"verb": args.verb, "arguments": json.loads(args.args)}, timeout_seconds=20.0)
        _emit(doc, json.dumps(doc, indent=2, ensure_ascii=False), args.as_json)
        return EXIT_OK if doc.get("success") else EXIT_TERMINAL
    if args.cmd == "next":
        return _cmd_next(root, args, args.as_json)
    if args.cmd == "evidence":
        return _cmd_evidence_pack(root, args, args.as_json)
    if args.cmd == "contract":
        return _cmd_contract(root, args, args.as_json)
    if args.cmd == "upstream":
        use_json = bool(args.as_json or getattr(args, "sub_json", False))
        up_root = getattr(args, "upstream_root", None)
        if args.upstream_cmd == "snapshot":
            doc = upstream_snapshot.collect_snapshot(root, up_root)
            _emit(doc, upstream_snapshot.render_snapshot(doc), use_json)
            return EXIT_OK
        if args.upstream_cmd == "dashboard":
            rc, payload, md = upstream_dashboard.build_dashboard(root, up_root, check_mode=args.check)
            _emit(payload, md.rstrip("\n"), use_json)
            return EXIT_OK if rc == 0 else EXIT_TERMINAL
        if args.upstream_cmd == "triage":
            doc = upstream_triage.triage_commit(root, args.sha, up_root, write=not args.no_write)
            _emit(doc, upstream_triage.render_triage(doc), use_json)
            return EXIT_OK
        if args.upstream_cmd == "plan":
            doc = upstream_plan.plan_commit(root, args.sha, up_root)
            _emit(doc, upstream_plan.render_plan(doc), use_json)
            return EXIT_OK if doc.get("safe", True) else EXIT_TERMINAL
        if args.upstream_cmd == "promote":
            doc = upstream_promote.promote_commit(
                root,
                args.sha,
                up_root,
                rollback=args.rollback,
                dry_run=args.dry_run,
                skip_merge_check=args.skip_merge_check,
            )
            _emit(doc, upstream_promote.render_promote(doc), use_json)
            return EXIT_OK if doc.get("ok", False) else EXIT_TERMINAL
    return EXIT_ENGINE


if __name__ == "__main__":
    raise SystemExit(main())
