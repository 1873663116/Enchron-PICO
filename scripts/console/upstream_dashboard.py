from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

import upstream_common as uc
import upstream_snapshot


def _check_unregistered_tests(root: Path, upstream_root: Path | None) -> int:
    rule = root / "scripts/rules/verify_upstream_domain_oracle.py"
    if not rule.is_file():
        return 0
    rules_dir = root / "scripts/rules"
    if str(rules_dir) not in sys.path:
        sys.path.insert(0, str(rules_dir))
    import verify_upstream_domain_oracle as vudo

    if hasattr(vudo, "count_unregistered"):
        return int(vudo.count_unregistered(root, upstream_root))
    return 0


def _check_l10n_counts(root: Path) -> tuple[int, int]:
    rule = root / "scripts/rules/verify_localization_coverage.py"
    if not rule.is_file():
        return 0, 0
    rules_dir = root / "scripts/rules"
    if str(rules_dir) not in sys.path:
        sys.path.insert(0, str(rules_dir))
    import verify_localization_coverage as vlc

    if hasattr(vlc, "measure_usage_metrics"):
        metrics = vlc.measure_usage_metrics(root)
        return int(metrics.get("unusedKeys", 0)), int(metrics.get("hardcodedLiterals", 0))
    return 0, 0


def _check_ratchet_violations(root: Path) -> list[str]:
    rule = root / "scripts/rules/verify_upstream_ratchet.py"
    if not rule.is_file():
        return []
    rules_dir = root / "scripts/rules"
    if str(rules_dir) not in sys.path:
        sys.path.insert(0, str(rules_dir))
    import verify_upstream_ratchet as vur

    if hasattr(vur, "verify_ratchet"):
        return list(vur.verify_ratchet(root))
    return []


def _check_pending_owner_triggers(root: Path, snap: dict[str, Any], ratchet_violations: list[str]) -> list[dict[str, str]]:
    triggers: list[dict[str, str]] = []
    triage_dir = root / "config/upstream/triage"
    if triage_dir.is_dir():
        for path in sorted(triage_dir.glob("*.json")):
            try:
                doc = uc.load_json(path)
            except Exception:
                continue
            for trig in doc.get("triggers", []) or []:
                if isinstance(trig, dict) and not trig.get("resolved", False):
                    triggers.append(
                        {
                            "id": str(trig.get("id", "TRIGGER-UNKNOWN")),
                            "summary": str(trig.get("summary", path.name)),
                            "command": str(trig.get("command", f"python3 scripts/pico_console.py upstream triage --sha {doc.get('sha', '')}")),
                        }
                    )
    for viol in ratchet_violations:
        if "deferred-or-na" in viol:
            triggers.append(
                {
                    "id": "TRIGGER-NA-INCREASE",
                    "summary": viol,
                    "command": "python3 scripts/rules/verify_upstream_ratchet.py",
                }
            )
    if snap.get("upstreamAvailable") and snap.get("baseCommit") and snap.get("upstreamHead") and not snap.get("ancestorContinuous"):
        triggers.append(
            {
                "id": "TRIGGER-GATE-RED",
                "summary": f"上游提交不连续：baseCommit {snap['baseCommit'][:8]} 不是 upstreamHead {snap['upstreamHead'][:8]} 的祖先。",
                "command": "python3 scripts/pico_console.py upstream snapshot --json",
            }
        )
    return triggers


def build_dashboard(root: Path, upstream_root: Path | None = None, *, check_mode: bool = False) -> tuple[int, dict[str, Any], str]:
    up = uc.resolve_upstream_root(upstream_root)
    snap = upstream_snapshot.collect_snapshot(root, up)
    ratchet = snap.get("ratchet") or {}
    ratchet_violations = _check_ratchet_violations(root)
    unregistered = _check_unregistered_tests(root, up)
    unused_l10n, hardcoded_l10n = _check_l10n_counts(root)
    triggers = _check_pending_owner_triggers(root, snap, ratchet_violations)

    lag = int(snap["upstreamCommitLag"])
    native_drift = int(snap["native"]["driftCount"])
    open_gaps = int(snap["testOracle"]["gapOpen"])
    max_gap_by_suite = ratchet.get("maxGapOpenBySuite") or {}
    max_gap_total = sum(int(v) for v in max_gap_by_suite.values()) if isinstance(max_gap_by_suite, dict) else 0
    absent_surfaces = int(snap["surfaces"]["absent"])
    stale_parity = int(snap["staleParityDeclarations"])

    if not snap["upstreamAvailable"]:
        verdict = "YELLOW_ENV"
        reason = "上游只读真值源目录不可达，暂停游标推进。"
    elif triggers and any(t["id"] == "TRIGGER-GATE-RED" for t in triggers):
        verdict = "BLOCKED"
        reason = triggers[0]["summary"]
    elif triggers:
        verdict = "NEEDS_OWNER"
        reason = f"存在 {len(triggers)} 项待负责人审批触发器。"
    elif native_drift > 0 or unregistered > 0 or stale_parity > 0 or ratchet_violations:
        verdict = "BLOCKED"
        reason = (
            f"存在阻断项：nativeDrift={native_drift}, unregisteredTests={unregistered}, "
            f"staleParity={stale_parity}, ratchetViolations={len(ratchet_violations)}。"
        )
    elif lag > 0:
        verdict = "LAGGING"
        reason = f"相对上游 main 落后 {lag} 个提交，等待按 triage -> plan -> promote 推进。"
    else:
        verdict = "ALIGNED"
        reason = f"已对齐上游基准 {snap['baseCommit'][:8]}，六项核心指标均满足门禁。"

    metrics = {
        "upstreamCommitLag": lag,
        "nativeSourceAndContractDrift": native_drift,
        "unregisteredUpstreamTests": unregistered,
        "openTestGaps": open_gaps,
        "openTestGapsRatchet": max_gap_total,
        "unusedL10nKeys": unused_l10n,
        "hardcodedUiStringLiterals": hardcoded_l10n,
        "absentSurfaces": absent_surfaces,
        "staleParityDeclarations": stale_parity,
    }

    suite_rows: list[dict[str, Any]] = []
    for suite in snap["testOracle"]["suites"]:
        name = suite["suite"]
        suite_rows.append(
            {
                "suite": name,
                "upstreamTotal": suite["total"],
                "coveredJvm": suite["covered-jvm"],
                "coveredNativeC": suite["covered-native-c"],
                "coveredE2e": suite["covered-e2e"],
                "deferredOrNa": suite["deferred-or-na"],
                "gapOpen": suite["gap-open"],
                "ratchetMax": max_gap_by_suite.get(name, 0) if isinstance(max_gap_by_suite, dict) else 0,
            }
        )

    queue_commands: list[str] = []
    for commit in snap["pendingCommits"]:
        queue_commands.append(f"python3 scripts/pico_console.py upstream triage --sha {commit['sha']}")
    if stale_parity > 0:
        queue_commands.append("python3 scripts/rules/verify_upstream_parity.py --against-head")
    if native_drift > 0:
        queue_commands.append("python3 scripts/rules/verify_upstream_native.py --contract")
    if ratchet_violations:
        queue_commands.append("python3 scripts/rules/verify_upstream_ratchet.py")

    payload: dict[str, Any] = {
        "schema": "enchron-pico.upstream-dashboard@1",
        "generatedAt": uc.utc_now_iso(),
        "verdict": verdict,
        "reason": reason,
        "baseCommit": snap["baseCommit"],
        "upstreamHead": snap["upstreamHead"],
        "metrics": metrics,
        "suites": suite_rows,
        "pendingCommits": snap["pendingCommits"],
        "queueCommands": queue_commands,
        "ownerDecisions": triggers,
        "ratchetViolations": ratchet_violations,
    }

    md_lines = [
        "# Enchron-PICO 上游对齐控制面",
        "",
        f"**裁决：`{verdict}`** — {reason}",
        "",
        f"- 基准提交：`{snap['baseCommit']}`",
        f"- 上游 HEAD：`{snap['upstreamHead'] or 'unavailable'}`",
        f"- 生成时间：`{payload['generatedAt']}`",
        "",
        "## 核心整数指标",
        "",
        "| 指标 | 实测值 | 约束 / 上限 |",
        "| :--- | :--- | :--- |",
        f"| `upstreamCommitLag` | {lag} | 0 |",
        f"| `nativeSourceAndContractDrift` | {native_drift} | 0 |",
        f"| `unregisteredUpstreamTests` | {unregistered} | 0 |",
        f"| `openTestGaps (vs ratchet)` | {open_gaps} | <= {max_gap_total} |",
        f"| `unusedL10nKeys / absentSurfaces` | {unused_l10n} / {absent_surfaces} | <= {ratchet.get('maxUnusedLocalizationKeys', 0)} / <= {ratchet.get('maxAbsentSurfaces', 0)} |",
        f"| `staleParityDeclarations` | {stale_parity} | 0 |",
        "",
        "## 分模块透视表",
        "",
        "| 套件 | 上游总数 | JVM 已证 | 宿主 C 已证 | E2E 已证 | 平台 N/A | 剩余缺口 | 棘轮上限 |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    if suite_rows:
        for r in suite_rows:
            md_lines.append(
                f"| `{r['suite']}` | {r['upstreamTotal']} | {r['coveredJvm']} | {r['coveredNativeC']} | "
                f"{r['coveredE2e']} | {r['deferredOrNa']} | {r['gapOpen']} | {r['ratchetMax']} |"
            )
    else:
        md_lines.append("| _(Phase 2 测试神谕尚未初始化)_ | 0 | 0 | 0 | 0 | 0 | 0 | 0 |")

    md_lines.extend(["", "## 待推进队列与可复制命令", ""])
    if queue_commands:
        for cmd in queue_commands:
            md_lines.append(f"- `{cmd}`")
    else:
        md_lines.append("- 当前无待推进项。")

    if verdict in ("NEEDS_OWNER", "BLOCKED") and triggers:
        md_lines.extend(["", "## 人工决策区", ""])
        for t in triggers:
            md_lines.append(f"- **{t['id']}**：{t['summary']} (`{t['command']}`)")

    markdown = "\n".join(md_lines) + "\n"
    out_dir = root / "TestEvidence/upstream"
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "dashboard.md").write_text(markdown, encoding="utf-8")
    uc.write_json(out_dir / "dashboard.json", payload)

    exit_code = 0
    if check_mode and verdict != "ALIGNED":
        exit_code = 1
    return exit_code, payload, markdown
