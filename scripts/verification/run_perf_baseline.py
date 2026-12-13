#!/usr/bin/env python3
from __future__ import annotations

import argparse
import contextlib
import datetime
import hashlib
import json
import socket
import statistics
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Sequence

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
VERIFICATION_DIR = REPOSITORY_ROOT / "scripts/verification"
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
for _extra_path in (VERIFICATION_DIR, CONSOLE_DIR, SCRIPTS_DIR):
    if str(_extra_path) not in sys.path:
        sys.path.insert(0, str(_extra_path))

from harness.budgets import BudgetProvider
from harness.controller import ControllerClient
from harness.failures import InstrumentFault
from harness.recovery import FaultRecord, Halt, RecoveryPolicy
from harness.waits import wait_for
import machine
import oracles
from selector_resolver import CANONICAL_LOCALES, SelectorRegistry
import transport
import verify_frame_sync

RELEASE_PACKAGE = "com.xiongzhipeng.enchron"
DEBUG_PACKAGE = "com.xiongzhipeng.enchron.debug"
MAIN_ACTIVITY = "com.xiongzhipeng.enchron.MainWindowActivity"
MATRIX_SCHEMA = "enchron-pico.perf-matrix@1"
BASELINE_REPORT_SCHEMA = "enchron-pico.perf-baseline-matrix@1"
VSYNC_MS = 11.111
TWO_VSYNC_MS = 22.222

CANONICAL_59_OP_IDS: tuple[str, ...] = (
    *(f"OP-A{i:02d}" for i in range(1, 8)),
    *(f"OP-B{i:02d}" for i in range(1, 10)),
    *(f"OP-C{i:02d}" for i in range(1, 8)),
    *(f"OP-D{i:02d}" for i in range(1, 7)),
    *(f"OP-E{i:02d}" for i in range(1, 8)),
    *(f"OP-F{i:02d}" for i in range(1, 7)),
    *(f"OP-G{i:02d}" for i in range(1, 9)),
    *(f"OP-H{i:02d}" for i in range(1, 7)),
    *(f"OP-I{i:02d}" for i in range(1, 4)),
)
EXPECTED_59_OP_IDS: frozenset[str] = frozenset(CANONICAL_59_OP_IDS)
VALID_ACCEPTANCE_FAMILIES: frozenset[str] = frozenset(
    {"AC-F1", "AC-F2", "AC-F3", "AC-F4", "AC-F5", "AC-F6"}
)
VALID_LOAD_CLASSES: frozenset[str] = frozenset(
    {"Class 1", "Class 2", "Class 3", "Class 4"}
)
VERDICT_SEVERITY: dict[str, int] = {
    "CONVERGED": 0,
    "FLOOR_BOUND": 1,
    "WASTE_BOUND": 2,
    "HARD_VIOLATION": 3,
    "BLOCKED": 4,
    "INSTRUMENT_FAULT": 5,
}
PACKAGE_SCOPED_VERBS: frozenset[str] = frozenset(
    {
        "ensure-session",
        "relaunch",
        "activate",
        "halt-session",
        "halt",
        "stop",
        "snapshot",
        "accessibility-inspect",
        "tap",
        "doubleTap",
        "press",
        "tapFirstMatch",
        "tapAnyOf",
        "typeText",
        "replaceText",
        "swipeUp",
        "swipeDown",
        "swipeLeft",
        "swipeRight",
        "interact-batch",
        "set-locale",
        "perf-trace",
        "runtime-audit",
        "chaos",
        "am-start",
        "force-stop",
        "stage-dir-tree",
    }
)


def _now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def _percentile(vals: Sequence[float], pct: float) -> float:
    if not vals:
        return 0.0
    ordered = sorted(float(v) for v in vals)
    return round(transport.percentile_linear(ordered, pct), 3)


def _combine_verdicts(*verdicts: str) -> str:
    chosen = "CONVERGED"
    best_rank = -1
    for v in verdicts:
        rank = VERDICT_SEVERITY.get(v, 3)
        if rank > best_rank:
            best_rank = rank
            chosen = v
    return chosen


def _trace_slice_count(trace_payload: dict[str, Any] | None, *slice_names: str) -> int:
    by_name = (trace_payload or {}).get("enchronSlicesByName") or {}
    total = 0
    for name in slice_names:
        entry = by_name.get(name)
        if isinstance(entry, dict) and isinstance(entry.get("count"), (int, float)):
            total += int(entry["count"])
    return total


def _snapshot_nodes(payload: dict[str, Any]) -> list[dict[str, Any]]:
    controls = payload.get("controls") or payload.get("data", {}).get("controls") or []
    content = payload.get("content") or payload.get("data", {}).get("content") or []
    nodes = payload.get("nodes") or payload.get("data", {}).get("nodes") or []
    return [item for item in (*controls, *content, *nodes) if isinstance(item, dict)]


def _snapshot_matches_needle(
    payload: dict[str, Any],
    *,
    needle: str = "",
    prefix: str = "",
) -> int:
    stripped_needle = ""
    for tag_prefix in ("SourceRow_", "FileCard_", "ServerRow_", "FolderChip_"):
        if needle.startswith(tag_prefix):
            stripped_needle = needle[len(tag_prefix):]
            break
    count = 0
    for item in _snapshot_nodes(payload):
        rid = str(item.get("resourceId") or "")
        sid = str(item.get("semanticId") or "")
        name = str(item.get("name") or "")
        if needle and (
            needle in (rid, sid, name)
            or name.startswith(f"{needle} ")
            or rid.endswith(needle)
            or (stripped_needle and (name == stripped_needle or f" {stripped_needle} " in f" {name} "))
        ):
            count += 1
        elif prefix and (
            rid.startswith(prefix)
            or sid.startswith(prefix)
            or name.startswith(prefix)
            or f"/{prefix}" in rid
            or f":{prefix}" in rid
            or (
                prefix == "FileCard_"
                and (
                    name.startswith("Folder ")
                    or any(ext in name.lower() for ext in (".mp4", ".mkv", ".iso", ".avi", ".mov", ".webm"))
                )
            )
        ):
            count += 1
    return count


def normalize_oracle_verdict(raw: Any) -> tuple[str, dict[str, Any], list[str], str]:
    if isinstance(raw, dict):
        doc = dict(raw)
    elif hasattr(raw, "to_dict") and callable(raw.to_dict):
        doc = dict(raw.to_dict())
    else:
        doc = {
            "status": getattr(raw, "status", ""),
            "summary": getattr(raw, "summary", ""),
            "metrics": dict(getattr(raw, "metrics", {}) or {}),
            "violations": list(getattr(raw, "violations", ()) or ()),
            "verdict": getattr(raw, "verdict", None),
        }
    metrics = dict(doc.get("metrics") or {})
    violations = [str(v) for v in (doc.get("violations") or [])]
    summary = str(doc.get("summary") or "")
    candidate = (
        doc.get("verdict")
        or metrics.get("verdict")
        or getattr(raw, "verdict", None)
        or doc.get("status")
        or ""
    )
    cand_str = str(candidate).strip().upper()
    if cand_str in ("CONVERGED", "FLOOR_BOUND", "WASTE_BOUND", "HARD_VIOLATION", "BLOCKED"):
        verdict = "CONVERGED" if cand_str == "FLOOR_BOUND" else cand_str
    elif cand_str == "SATISFIED":
        verdict = "CONVERGED"
    else:
        verdict = "HARD_VIOLATION"
    return verdict, metrics, violations, summary


def compute_physical_floor_ms(
    acceptance_family: str,
    *,
    trace_payload: dict[str, Any] | None = None,
    os_ipc_ms: float = 0.0,
    design_animation_ms: float = 0.0,
    n_rtt_min: int = 0,
    rtt_ms: float = 0.0,
    min_bytes: int = 0,
    bandwidth_bps: float = 0.0,
    miss: bool = False,
    gop_bytes: int = 0,
    d_gop: int = 1,
    crypto_ms: float = 0.0,
    is_cold_scene: bool = False,
) -> float:
    slices_by_name = (trace_payload or {}).get("enchronSlicesByName") or {}

    def _slice_p50(name: str) -> float:
        entry = slices_by_name.get(name)
        if isinstance(entry, dict) and isinstance(entry.get("p50Ms"), (int, float)):
            return max(0.0, float(entry["p50Ms"]))
        return 0.0

    bw_bytes_per_ms = (bandwidth_bps / 8000.0) if bandwidth_bps > 0.0 else 0.0
    if acceptance_family == "AC-F1":
        set_surface_ms = _slice_p50("enchron.codec.setSurface")
        scene_ms = _slice_p50("enchron.scene.load") if is_cold_scene else 0.0
        base = max(VSYNC_MS, max(0.0, os_ipc_ms) + max(0.0, design_animation_ms)) + scene_ms + set_surface_ms
        return round(max(VSYNC_MS, base), 3)

    if acceptance_family == "AC-F2":
        transfer_ms = (min_bytes / bw_bytes_per_ms) if (min_bytes > 0 and bw_bytes_per_ms > 0.0) else 0.0
        codec_first_ms = max(
            VSYNC_MS,
            _slice_p50("enchron.codec.queueInput") + _slice_p50("enchron.codec.dequeueOutput"),
        )
        window_open_ms = max(VSYNC_MS, min(_slice_p50("enchron.container.transition"), 60.0))
        floor = float(max(0, n_rtt_min)) * max(0.0, rtt_ms) + transfer_ms + codec_first_ms + window_open_ms
        return round(max(TWO_VSYNC_MS, floor), 3)

    if acceptance_family == "AC-F3":
        miss_ms = 0.0
        if miss:
            gop_transfer = (gop_bytes / bw_bytes_per_ms) if (gop_bytes > 0 and bw_bytes_per_ms > 0.0) else 0.0
            miss_ms = max(0.0, rtt_ms) + gop_transfer
        flush_ms = _slice_p50("enchron.codec.flush")
        per_frame_hw_ms = max(1.2, _slice_p50("enchron.codec.dequeueOutput") or 2.5)
        floor = miss_ms + flush_ms + max(1, d_gop) * per_frame_hw_ms
        return round(max(VSYNC_MS, floor), 3)

    if acceptance_family == "AC-F4":
        if n_rtt_min > 0 or crypto_ms > 0.0:
            floor = float(max(0, n_rtt_min)) * max(0.0, rtt_ms) + max(0.0, crypto_ms) + VSYNC_MS
            return round(max(VSYNC_MS, floor), 3)
        return VSYNC_MS

    return VSYNC_MS


def load_perf_matrix(root: Path = REPOSITORY_ROOT) -> dict[str, Any]:
    matrix_path = root / "config/perf/perf_matrix.json"
    doc = json.loads(matrix_path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict) or doc.get("schema") != MATRIX_SCHEMA:
        raise ValueError(f"invalid perf matrix schema in {matrix_path}")
    return doc


def _tcp_reachable(host: str, port: int, max_seconds: float = 1.5) -> bool:
    if not host or port <= 0 or port > 65535:
        return False
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.settimeout(max_seconds)
        sock.connect((host, port))
        return True
    except OSError:
        return False
    finally:
        with contextlib.suppress(OSError):
            sock.close()


def _measure_device_tcp_rtt_ms(serial: str) -> float:
    if ":" not in serial:
        return 3.0
    host, _, raw_port = serial.rpartition(":")
    try:
        port = int(raw_port)
    except ValueError:
        return 3.0
    if not host or port <= 0 or port > 65535:
        return 3.0
    samples: list[float] = []
    for _ in range(3):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        t0 = time.perf_counter()
        try:
            sock.settimeout(1.5)
            sock.connect((host, port))
            samples.append((time.perf_counter() - t0) * 1000.0)
        except OSError:
            pass
        finally:
            with contextlib.suppress(OSError):
                sock.close()
    return max(3.0, statistics.median(samples)) if samples else 3.0


def resolve_smb2_endpoint(root: Path, env: dict[str, str]) -> dict[str, Any]:
    host = env.get("ENCHRON_SMB_HOST", "").strip()
    port = int(env.get("ENCHRON_SMB_PORT", "445") or "445")
    share = env.get("ENCHRON_SMB_SHARE", "").strip()
    user = (env.get("ENCHRON_SMB_USER") or env.get("SMB_USER") or "").strip()
    password = (env.get("ENCHRON_SMB_PASSWORD") or env.get("SMB_PASSWORD") or "").strip()

    receipt_path = root.parent / "test-services/smb/ensure-receipt.json"
    candidate_hosts: list[str] = [host] if host else []
    if receipt_path.is_file():
        try:
            doc = json.loads(receipt_path.read_text(encoding="utf-8"))
            ep = doc.get("endpoint") or {}
            if isinstance(ep.get("port"), int) and not env.get("ENCHRON_SMB_PORT"):
                port = int(ep["port"])
            if not share and isinstance(ep.get("path"), str) and ep["path"].strip("/"):
                share = ep["path"].strip("/").split("/")[0]
            for h_cand in (ep.get("host"), doc.get("address")):
                if isinstance(h_cand, str) and h_cand.strip() and h_cand.strip() not in candidate_hosts:
                    candidate_hosts.append(h_cand.strip())
            for cand_obj in (doc.get("evidence") or {}).get("candidates") or []:
                if isinstance(cand_obj, dict):
                    for addr in cand_obj.get("resolvedAddresses") or []:
                        if isinstance(addr, str) and addr.strip() and addr.strip() not in candidate_hosts:
                            candidate_hosts.append(addr.strip())
        except (OSError, json.JSONDecodeError):
            pass

    reachable_host = next((h for h in candidate_hosts if _tcp_reachable(h, port, 1.2)), "")
    ready = bool(reachable_host and share)
    if not reachable_host:
        reason = "missing prerequisite: host-smb2 server unreachable on SMB2 port (set ENCHRON_SMB_HOST/ENCHRON_SMB_SHARE)"
    elif not share:
        reason = "missing prerequisite: host-smb2 share/credentials not configured (set ENCHRON_SMB_SHARE and SMB_USER/SMB_PASSWORD)"
    else:
        reason = ""
    return {
        "ready": ready,
        "host": reachable_host or (candidate_hosts[0] if candidate_hosts else ""),
        "port": port,
        "share": share,
        "user": user,
        "password": password,
        "reason": reason,
    }


def resolve_sunshine_endpoint(
    env: dict[str, str],
    probe_fn: Callable[[str, int], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    host = env.get("ENCHRON_SUNSHINE_HOST", "").strip()
    port = int(env.get("ENCHRON_SUNSHINE_HTTP_PORT", "47989") or "47989")
    if not host:
        remote_cfg_raw = env.get("ENCHRON_REMOTE_EMULATOR_CONFIG", "").strip()
        if remote_cfg_raw:
            cfg_path = Path(remote_cfg_raw)
            if cfg_path.is_file():
                try:
                    cfg_doc = json.loads(cfg_path.read_text(encoding="utf-8"))
                    cand = cfg_doc.get("host") or cfg_doc.get("ip") or ""
                    if isinstance(cand, str) and cand.strip():
                        host = cand.strip()
                except (OSError, json.JSONDecodeError):
                    pass

    if not host:
        return {
            "ready": False,
            "host": "",
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (ENCHRON_SUNSHINE_HOST unset)",
        }

    if not _tcp_reachable(host, port, 1.5):
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": f"missing prerequisite: pre-paired LAN Sunshine host (port {port} unreachable)",
        }

    if probe_fn is None:
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (pairing unverified without active session)",
        }

    info = probe_fn(host, port)
    paired = bool(info.get("paired", False))
    apps = list(info.get("apps") or [])
    host_id = str(info.get("hostId") or "")
    if not info.get("ok"):
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": "",
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (/serverinfo probe failed)",
        }
    if not paired:
        return {
            "ready": False,
            "host": host,
            "port": port,
            "paired": False,
            "hostId": host_id,
            "apps": [],
            "reason": "missing prerequisite: pre-paired LAN Sunshine host (Sunshine requires interactive PIN approval)",
        }
    return {
        "ready": True,
        "host": host,
        "port": port,
        "paired": True,
        "hostId": host_id,
        "apps": apps,
        "reason": "",
    }


@dataclass
class PerfRunContext:
    root: Path
    lane: str
    profile: str
    serial: str
    package: str
    env: dict[str, str]
    selector_registry: SelectorRegistry
    has_probe: bool
    capabilities: dict[str, bool]
    capability_reasons: dict[str, str]
    smb_endpoint: dict[str, Any] = field(default_factory=dict)
    sunshine_endpoint: dict[str, Any] = field(default_factory=dict)
    active_locale: str = "en"
    staged_cache: dict[str, str] = field(default_factory=dict)
    budgets: BudgetProvider = field(
        default_factory=lambda: BudgetProvider(
            timings_directory=REPOSITORY_ROOT / "TestEvidence/perf/timings"
        )
    )
    client: ControllerClient | None = None

    def __post_init__(self) -> None:
        if self.client is None:
            effective_lane = self.lane if self.lane in ("simulator", "device", "host") else "simulator"
            self.client = ControllerClient(
                lane=effective_lane,
                budgets=self.budgets,
                run=transport.in_process_runner,
            )

    @property
    def controller_lane(self) -> str:
        return self.lane if self.lane in ("simulator", "device", "host") else "simulator"

    @property
    def is_device_lane(self) -> bool:
        return self.lane == "device"

    @property
    def is_quick(self) -> bool:
        return self.profile == "quick"

    def scaled_cold_warm(self, entry: dict[str, Any]) -> tuple[int, int]:
        samp = entry.get("sampling") or {}
        cold = int(samp.get("coldRuns") or 0)
        warm = int(samp.get("warmRuns") or 0)
        if self.is_quick:
            return (min(1, cold) if cold > 0 else 0, min(2, max(1, warm)) if warm > 0 else 0)
        return cold, warm

    def scaled_burst_rounds(self, entry: dict[str, Any]) -> int:
        samp = entry.get("sampling") or {}
        rounds = int(samp.get("burstRounds") or 5)
        return min(2, max(1, rounds)) if self.is_quick else max(1, rounds)

    def scaled_cycles(self, entry: dict[str, Any]) -> tuple[int, int]:
        samp = entry.get("sampling") or {}
        warmup = int(samp.get("warmupCycles") or 3)
        measure = int(samp.get("measureCycles") or 10)
        if self.is_quick:
            return min(1, warmup), min(4, max(3, measure))
        return warmup, measure

    def scaled_soak_seconds(self, entry: dict[str, Any]) -> int:
        samp = entry.get("sampling") or {}
        key = "soakSecondsDevice" if self.is_device_lane else "soakSecondsSimulator"
        full_sec = int(samp.get(key) or 300)
        if self.is_quick:
            return min(20, max(10, full_sec))
        return full_sec

    def verb(self, name: str, args: dict[str, Any] | None = None) -> dict[str, Any]:
        payload_args = dict(args or {})
        if name in PACKAGE_SCOPED_VERBS and "package" not in payload_args:
            payload_args["package"] = self.package
        cli_args = ["--args-json", json.dumps(payload_args, ensure_ascii=False)]
        if self.serial:
            cli_args.extend(["--device", self.serial])
        assert self.client is not None
        resp = self.client.invoke(name, cli_args)
        doc = dict(resp.document)
        if name in ("ensure-session", "relaunch") and doc.get("success"):
            det_loc = (doc.get("payload") or {}).get("locale")
            if isinstance(det_loc, str) and det_loc.strip():
                self.active_locale = det_loc.strip()
        return doc

    def hold_seconds(self, seconds: float, *, reason: str) -> None:
        if seconds > 0.0:
            self.verb("hold-seconds", {"seconds": float(seconds), "reason": reason})

    def recover_session(self) -> None:
        with contextlib.suppress(Exception):
            self.verb("keyevent", {"keycode": "KEYCODE_ESCAPE", "settleMs": 120})
        ens_args: dict[str, Any] = {"lane": self.lane, "package": self.package}
        self.verb("ensure-session", ens_args)
        self.reset_to_clean_browse()

    def ui_snapshot(self) -> dict[str, Any]:
        resp = self.verb("snapshot", {"package": self.package})
        return dict(resp.get("payload") or {})

    def probe(self, probe_verb: str = "playbackProbe", arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        if not self.has_probe:
            raise InstrumentFault(
                "contract-mismatch",
                {
                    "verb": probe_verb,
                    "lane": self.lane,
                    "diagnosis": f"probe({probe_verb!r}) requires DebugProbeServer (has_probe=True)",
                },
            )
        resp = self.verb("app-command", {"verb": probe_verb, "arguments": arguments or {}})
        return dict(resp.get("payload") or {})

    def ui_action(self, action: str, selector_args: dict[str, Any]) -> dict[str, Any]:
        resolved = self.selector_registry.resolve_runtime_args(selector_args, locale=self.active_locale)
        return self.verb(action, resolved)

    def tap(self, **selector_args: Any) -> dict[str, Any]:
        return self.ui_action("tap", selector_args)

    def double_tap(self, **selector_args: Any) -> dict[str, Any]:
        return self.ui_action("doubleTap", selector_args)

    def type_text(self, text: str, **selector_args: Any) -> dict[str, Any]:
        args = dict(selector_args)
        args["text"] = text
        return self.ui_action("typeText", args)

    def replace_text(self, text: str, **selector_args: Any) -> dict[str, Any]:
        args = dict(selector_args)
        args["text"] = text
        return self.ui_action("replaceText", args)

    def wait_condition(
        self,
        budget_verb: str,
        check_fn: Callable[[], dict[str, Any] | None],
        observe_fn: Callable[[], list[object]],
        *,
        poll_seconds: float = 0.025,
    ) -> dict[str, Any]:
        lane = self.controller_lane
        budget = self.budgets.budget(lane, budget_verb)
        return wait_for(
            budget_verb,
            check_fn,
            budget,
            observe_fn,
            record=lambda lbl, dur, cens: self.budgets.record_sample(lane, lbl, dur, censored=cens),
            poll_interval_seconds=poll_seconds,
        )

    def await_probe(
        self,
        field_path: str,
        *,
        equals: Any = None,
        gte: float | None = None,
        gt: float | None = None,
        non_empty: bool = False,
        budget_verb: str = "perf-probe-wait",
        poll_seconds: float = 0.025,
        probe_verb: str = "playbackProbe",
    ) -> dict[str, Any]:
        if not self.has_probe:
            raise InstrumentFault(
                "contract-mismatch",
                {
                    "field": field_path,
                    "lane": self.lane,
                    "diagnosis": f"await_probe({field_path!r}) requires DebugProbeServer",
                },
            )
        latest: dict[str, Any] = {}

        def _lookup(doc: Any, dotted: str) -> Any:
            cur = doc
            for part in dotted.split("."):
                if isinstance(cur, dict) and part in cur:
                    cur = cur[part]
                else:
                    return None
            return cur

        def _check() -> dict[str, Any] | None:
            p = self.probe(probe_verb)
            latest.clear()
            latest.update(p)
            val = _lookup(p, field_path)
            if non_empty:
                return p if bool(val) else None
            if gte is not None:
                return p if isinstance(val, (int, float)) and float(val) >= gte else None
            if gt is not None:
                return p if isinstance(val, (int, float)) and float(val) > gt else None
            return p if val == equals else None

        return self.wait_condition(
            budget_verb,
            _check,
            lambda: [dict(latest)] if latest else [],
            poll_seconds=poll_seconds,
        )

    def poll_probe_until(
        self,
        field_path: str,
        *,
        equals: Any = None,
        gte: float | None = None,
        gt: float | None = None,
        non_empty: bool = False,
        budget_verb: str = "perf-settle-check",
        poll_seconds: float = 0.025,
        probe_verb: str = "playbackProbe",
    ) -> dict[str, Any]:
        try:
            return self.await_probe(
                field_path,
                equals=equals,
                gte=gte,
                gt=gt,
                non_empty=non_empty,
                budget_verb=budget_verb,
                poll_seconds=poll_seconds,
                probe_verb=probe_verb,
            )
        except InstrumentFault as exc:
            if exc.kind == "wait-expired":
                return self.probe(probe_verb)
            raise

    def resolve_label(self, string_key: str) -> str:
        resolved = self.selector_registry.resolve_runtime_args({"stringKey": string_key}, locale=self.active_locale)
        return str(resolved.get("label") or resolved.get("text") or string_key)

    def matches_ui_target(self, payload: dict[str, Any], needle: str) -> bool:
        target = self.resolve_label(needle) if needle.startswith("str:") else needle
        if _snapshot_matches_needle(payload, needle=target) > 0:
            return True
        if needle == "BrowseWindowRoot":
            for loc in (self.active_locale, *CANONICAL_LOCALES):
                f_lbl = self.selector_registry.resolve_string("str_files_abc7e9", locale=loc) or ""
                s_lbl = self.selector_registry.resolve_string("str_settings_74a883", locale=loc) or ""
                if f_lbl and _snapshot_matches_needle(payload, needle=f_lbl) > 0 and (
                    (s_lbl and _snapshot_matches_needle(payload, needle=s_lbl) > 0)
                    or _snapshot_matches_needle(payload, needle="Plex") > 0
                ):
                    return True
        elif needle == "PlayerWindowRoot":
            for loc in (self.active_locale, *CANONICAL_LOCALES):
                c_lbl = self.selector_registry.resolve_string("str_close_7d9eb7", locale=loc) or ""
                d_lbl = self.selector_registry.resolve_string("str_dock_49c1e2", locale=loc) or ""
                if (
                    c_lbl
                    and d_lbl
                    and _snapshot_matches_needle(payload, needle=c_lbl) > 0
                    and _snapshot_matches_needle(payload, needle=d_lbl) > 0
                ):
                    return True
        return False

    def await_ui_control(
        self,
        needle: str,
        *,
        budget_verb: str = "perf-ui-wait",
        poll_seconds: float = 0.25,
    ) -> dict[str, Any]:
        latest: dict[str, Any] = {}

        def _check() -> dict[str, Any] | None:
            try:
                resp = self.verb("snapshot", {"package": self.package})
            except InstrumentFault as fault:
                if fault.kind == "app-not-running":
                    latest.clear()
                    latest.update({"transientFault": fault.kind, "evidence": dict(fault.evidence)})
                    return None
                raise
            if not resp.get("success"):
                return None
            payload = dict(resp.get("payload") or {})
            latest.clear()
            latest.update(payload)
            if self.matches_ui_target(payload, needle):
                return payload
            return None

        return self.wait_condition(
            budget_verb,
            _check,
            lambda: [dict(latest)] if latest else [],
            poll_seconds=poll_seconds,
        )

    def poll_ui_control(
        self,
        needle: str,
        *,
        budget_verb: str = "perf-settle-check",
        poll_seconds: float = 0.25,
    ) -> bool:
        try:
            self.await_ui_control(needle, budget_verb=budget_verb, poll_seconds=poll_seconds)
            return True
        except InstrumentFault as exc:
            if exc.kind == "wait-expired":
                return False
            raise

    @property
    def staged_media_root(self) -> str:
        return transport.staged_media_root(self.package)

    _GROUPED_STAGE_PREFIXES: tuple[str, ...] = (
        "perf_artwork/",
        "perf_b04/",
        "perf_d05/",
        "perf_e06/",
        "perf_f01/",
        "perf_g01/",
        "perf_g02/",
        "perf_hdr/",
        "perf_resume/",
        "perf_sidecar/",
    )

    def stage_media(self, source: str, remote_rel: str) -> str:
        effective_rel = remote_rel
        if not remote_rel.startswith("/") and not any(remote_rel.startswith(p) for p in self._GROUPED_STAGE_PREFIXES):
            fname = Path(remote_rel).name
            digest = hashlib.sha1(f"{source}::{fname}".encode("utf-8")).hexdigest()[:10]
            effective_rel = f"perf_shared/{digest}/{fname}"
        remote_path = (
            effective_rel
            if effective_rel.startswith("/")
            else f"{self.staged_media_root}/{effective_rel}"
        )
        cache_key = f"{source}->{remote_path}"
        if cache_key in self.staged_cache:
            return self.staged_cache[cache_key]
        resp = self.verb("media-push", {"source": source, "target": remote_path})
        if not resp.get("success"):
            raise InstrumentFault(
                "contract-mismatch",
                {
                    "source": source,
                    "target": remote_path,
                    "diagnosis": f"failed to stage required fixture {source} to {remote_path}",
                },
            )
        self.staged_cache[cache_key] = remote_path
        return remote_path

    def cleanup_staged_dir(self, rel_dir: str) -> None:
        cleaned_prefix = f"{self.staged_media_root}/{rel_dir.strip('/')}/"
        for k in [key for key, val in self.staged_cache.items() if val.startswith(cleaned_prefix)]:
            self.staged_cache.pop(k, None)
        with contextlib.suppress(Exception):
            self.verb("media-push", {"action": "cleanup", "target": rel_dir})

    def resource_snapshot(self, *, settle_ms: int = 0) -> dict[str, Any]:
        resp = self.verb(
            "perf-trace",
            {"action": "resource-snapshot", "package": self.package, "settleMs": max(0, int(settle_ms))},
        )
        return dict(resp.get("payload") or {})

    def container_index_bytes(self) -> int:
        if not self.has_probe:
            return 0
        snap = self.resource_snapshot()
        return int(snap.get("containerIndexBytes") or 0)

    def trace_around(
        self,
        op_id: str,
        seconds: int,
        action_fn: Callable[[], Any],
    ) -> tuple[Any, dict[str, Any]]:
        with transport.record_perf_trace_around(
            self.serial,
            {
                "package": self.package,
                "seconds": max(2, int(seconds)),
                "spatialDiagnose": self.is_device_lane,
                "metricKey": op_id,
            },
            env=self.env,
        ) as box:
            outcome = action_fn()
        analysis = box.get("analysis")
        if box.get("error") or not isinstance(analysis, dict) or not analysis.get("ok"):
            raise InstrumentFault(
                "runner-crashed",
                {
                    "verb": "perf-trace",
                    "operation": op_id,
                    "diagnosis": str(
                        box.get("error")
                        or (analysis.get("error") if isinstance(analysis, dict) else None)
                        or f"perf trace around for {op_id} produced no valid analysis"
                    ),
                },
            )
        return outcome, dict(analysis)

    def reset_to_clean_browse(self) -> None:
        with contextlib.suppress(Exception):
            self.verb("keyevent", {"keycode": "KEYCODE_ESCAPE", "settleMs": 100})
        if self.has_probe:
            with contextlib.suppress(Exception):
                self.probe("stopPlayback")
            with contextlib.suppress(Exception):
                self.probe("dismissIssue")
            with contextlib.suppress(Exception):
                self.probe("selectTab", {"tab": "FILES"})
            with contextlib.suppress(Exception):
                self.poll_probe_until("residency.phase", equals="BROWSING")
            with contextlib.suppress(Exception):
                self.probe("simulateUserPresent")
            with contextlib.suppress(Exception):
                self.verb("am-start", {"package": self.package, "activity": MAIN_ACTIVITY})
        else:
            with contextlib.suppress(Exception):
                self.tap(stringKey="str:str_close_7d9eb7")
            with contextlib.suppress(Exception):
                self.verb("am-start", {"package": self.package, "activity": MAIN_ACTIVITY})
            with contextlib.suppress(Exception):
                self.tap(stringKey="str:str_files_abc7e9", role="Button")

    def await_new_playback_frames(self, expected_title: str, *, min_frames: int = 1) -> dict[str, Any]:
        latest: dict[str, Any] = {}
        accepted_statuses = ("RUNNING",) if min_frames <= 1 else ("RUNNING", "ENDED", "STARVED")

        def _check() -> dict[str, Any] | None:
            p = self.probe("playbackProbe")
            latest.clear()
            latest.update(p)
            pb = p.get("playback") or {}
            cur_title = str(pb.get("currentTitle") or "")
            title_ok = (not expected_title) or (cur_title == expected_title)
            if (
                bool(pb.get("isActive"))
                and str(pb.get("status") or "") in accepted_statuses
                and str(pb.get("surfaceOwner") or "NONE") not in ("", "NONE")
                and title_ok
                and int(pb.get("decodedVideoFrames") or 0) >= min_frames
            ):
                return p
            return None

        return self.wait_condition(
            "perf-probe-wait",
            _check,
            lambda: [dict(latest)] if latest else [],
            poll_seconds=0.025,
        )

    def await_settled_presentation(self, *, owner: str, presentation: str | None = None) -> dict[str, Any]:
        latest: dict[str, Any] = {}

        def _check() -> dict[str, Any] | None:
            p = self.probe("playbackProbe")
            latest.clear()
            latest.update(p)
            pb = p.get("playback") or {}
            res = p.get("residency") or {}
            settled_pres = str(pb.get("settledPresentation") or "")
            pres_ok = (presentation is None and bool(settled_pres)) or (settled_pres == presentation)
            if (
                str(pb.get("surfaceOwner") or "") == owner
                and pres_ok
                and not bool(pb.get("presentationTransitionActive"))
                and str(res.get("internalTransition") or "NONE") == "NONE"
            ):
                return p
            return None

        return self.wait_condition(
            "perf-probe-wait",
            _check,
            lambda: [dict(latest)] if latest else [],
            poll_seconds=0.025,
        )

    def open_clip_on_lane(self, remote_path: str, *, source_id: str | None = None) -> float:
        file_name = Path(remote_path).name
        if self.has_probe:
            with contextlib.suppress(Exception):
                self.probe("simulateUserPresent")
        if self.has_probe and source_id is None:
            t0 = time.perf_counter()
            self.probe("playLocal", {"path": remote_path})
            self.await_new_playback_frames(file_name, min_frames=1)
            return (time.perf_counter() - t0) * 1000.0
        src_id = source_id or "local-lane"
        if self.has_probe:
            self.probe("addLocalSource", {"id": src_id, "name": src_id, "path": str(Path(remote_path).parent)})
        self.tap(stringKey="str:str_files_abc7e9", role="Button")
        with contextlib.suppress(Exception):
            self.tap(identifier=f"SourceRow_{src_id}")
        tapped = self.tap(identifier=f"FileCard_{file_name}")
        t0 = time.perf_counter()
        if self.has_probe:
            if not tapped.get("success"):
                t0 = time.perf_counter()
                self.probe("playLocal", {"path": remote_path})
            self.await_new_playback_frames(file_name, min_frames=1)
        else:
            self.await_ui_control("PlayerWindowRoot")
        return (time.perf_counter() - t0) * 1000.0

    def close_playback_on_lane(self) -> None:
        if self.has_probe:
            self.probe("stopPlayback")
            latest: dict[str, Any] = {}

            def _check_closed() -> dict[str, Any] | None:
                p = self.probe("playbackProbe")
                latest.clear()
                latest.update(p)
                pb = p.get("playback") or {}
                res = p.get("residency") or {}
                if (
                    not bool(pb.get("isActive"))
                    and not bool(res.get("playerWindowAlive"))
                    and not bool(res.get("stageAlive"))
                    and str(res.get("phase") or "BROWSING") == "BROWSING"
                ):
                    return p
                return None

            self.wait_condition(
                "perf-probe-wait",
                _check_closed,
                lambda: [dict(latest)] if latest else [],
                poll_seconds=0.025,
            )
        else:
            with contextlib.suppress(Exception):
                self.tap(identifier="PlayerWindowRoot")
            self.tap(stringKey="str:str_close_7d9eb7")
            self.await_ui_control("BrowseWindowRoot")


def _format_operation_record(
    entry: dict[str, Any],
    *,
    verdict: str,
    samples: int,
    errors: int,
    work_proof: float | int,
    t_floor_ms: float,
    median_ms: float,
    p95_ms: float,
    range_ms: float,
    top_limiter_slice: str | None = None,
    max_main_running_ms: float = 0.0,
    critical_lock_wait_share: float = 0.0,
    cold_samples_ms: Sequence[float] = (),
    warm_samples_ms: Sequence[float] = (),
    slope_t_stat: float | None = None,
    second_half_slope: float | None = None,
    handle_deltas: dict[str, int] | None = None,
    enchron_slices: Sequence[dict[str, Any]] = (),
    violations: Sequence[str] = (),
    blocked_reason: str | None = None,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    t_waste_ms = round(max(0.0, float(median_ms) - float(t_floor_ms)), 3)
    eta = round(min(1.0, float(t_floor_ms) / float(median_ms)), 4) if median_ms > 0.0 else 1.0
    return {
        "id": entry["id"],
        "domain": entry["domain"],
        "title": entry["title"],
        "loadClass": entry["loadClass"],
        "secondaryLoadClasses": list(entry.get("secondaryLoadClasses") or []),
        "acceptanceFamily": entry["acceptanceFamily"],
        "secondaryAcceptanceFamilies": list(entry.get("secondaryAcceptanceFamilies") or []),
        "verdict": verdict,
        "blockedReason": blocked_reason,
        "samples": int(samples),
        "coldSamplesMs": [round(float(x), 3) for x in cold_samples_ms],
        "warmSamplesMs": [round(float(x), 3) for x in warm_samples_ms],
        "errors": int(errors),
        "workProofField": entry["workProofField"],
        "workProof": work_proof,
        "tFloorMs": round(float(t_floor_ms), 3),
        "tWasteMs": t_waste_ms,
        "efficiencyEta": eta,
        "medianMs": round(float(median_ms), 3),
        "p95Ms": round(float(p95_ms), 3),
        "rangeMs": round(float(range_ms), 3),
        "maxMainThreadRunningMs": round(float(max_main_running_ms), 3),
        "criticalLockWaitShare": round(float(critical_lock_wait_share), 6),
        "slopeTStat": round(float(slope_t_stat), 4) if slope_t_stat is not None else None,
        "secondHalfSlope": round(float(second_half_slope), 4) if second_half_slope is not None else None,
        "handleDeltas": dict(handle_deltas or {}),
        "topLimiterSlice": top_limiter_slice,
        "enchronSlices": list(enchron_slices),
        "violations": list(violations),
        "details": dict(details or {}),
    }


def make_blocked_record(
    entry: dict[str, Any],
    missing_reasons: Sequence[str],
    *,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    reason = "; ".join(r for r in missing_reasons if r) or "missing prerequisite capability"
    return _format_operation_record(
        entry,
        verdict="BLOCKED",
        samples=0,
        errors=0,
        work_proof=0,
        t_floor_ms=VSYNC_MS,
        median_ms=0.0,
        p95_ms=0.0,
        range_ms=0.0,
        blocked_reason=reason,
        details=details,
    )



def _perceptual_budgets(lane: str, acceptance_family: str, t_floor_ms: float) -> tuple[float, float | None, float | None]:
    frame_budget_ms = oracles.frame_budget_ms_for_lane(lane)
    is_sim = str(lane).strip().lower() == "simulator"
    if acceptance_family == "AC-F1":
        margin = 500.0 if is_sim else 300.0
        return frame_budget_ms, max(float(t_floor_ms) + margin, margin), None
    if acceptance_family == "AC-F2":
        margin = 500.0 if is_sim else 400.0
        return frame_budget_ms, max(float(t_floor_ms) + margin, margin), None
    if acceptance_family == "AC-F3":
        if float(t_floor_ms) >= 200.0:
            return frame_budget_ms, 600.0, max(1000.0, 5.0 * float(t_floor_ms))
        if is_sim:
            return frame_budget_ms, max(150.0, float(t_floor_ms) + 150.0), max(350.0, float(t_floor_ms) + 300.0)
        return frame_budget_ms, max(120.0, float(t_floor_ms) + 120.0), max(250.0, float(t_floor_ms) + 200.0)
    if acceptance_family == "AC-F4":
        if is_sim:
            cap = max(float(t_floor_ms) + 250.0, 300.0)
            return frame_budget_ms, cap, cap
        cap = max(float(t_floor_ms) + 150.0, 250.0)
        return frame_budget_ms, cap, cap
    return frame_budget_ms, None, None


def _dist_record(
    entry: dict[str, Any],
    *,
    lane: str = "device",
    warm_ms: Sequence[float],
    cold_ms: Sequence[float] = (),
    trace: dict[str, Any] | None = None,
    t_floor_ms: float,
    work_proof: float | int,
    errors: int = 0,
    audio_underrun_count: int = 0,
    black_frames: int = 0,
    surface_fallback_count: int = 0,
    extra_hard_violations: Sequence[str] = (),
    contract_ceiling_ms: float | None = None,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    fam = entry["acceptanceFamily"]
    warm_list = [round(float(x), 3) for x in warm_ms]
    cold_list = [round(float(x), 3) for x in cold_ms]
    max_main = float(tr.get("maxMainThreadRunningMs") or 0.0)
    p95_main = tr.get("p95MainThreadRunningMs")
    post_first_main = tr.get("postFirstMainThreadRunningMs")
    enchron_main = tr.get("maxEnchronMainThreadRunningMs")
    lock_share = float(tr.get("criticalLockWaitShare") or 0.0)
    top_slice = tr.get("topLimiterSlice")
    frame_budget_ms, perceptual_p50_ms, _ = _perceptual_budgets(lane, fam, t_floor_ms)
    raw_v = oracles.evaluate_operation_distribution(
        warm_list,
        cold_samples_ms=cold_list,
        acceptance_family=fam,
        t_floor_ms=t_floor_ms,
        max_main_running_ms=max_main,
        p95_main_running_ms=p95_main,
        post_first_main_running_ms=post_first_main,
        max_enchron_main_running_ms=enchron_main,
        audio_underrun_count=audio_underrun_count,
        black_frames=black_frames,
        surface_fallback_count=surface_fallback_count,
        extra_hard_violations=extra_hard_violations,
        critical_lock_wait_share=lock_share,
        errors=errors,
        work_proof=float(work_proof),
        top_limiter_slice=top_slice,
        contract_ceiling_ms=contract_ceiling_ms,
        frame_budget_ms=frame_budget_ms,
        perceptual_ceiling_ms=perceptual_p50_ms,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    active = warm_list if warm_list else cold_list
    med = float(metrics.get("medianMs", statistics.median(active) if active else 0.0))
    p95 = float(metrics.get("p95Ms", _percentile(active, 0.95)))
    rng = float(metrics.get("rangeMs", (max(active) - min(active)) if active else 0.0))
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(warm_list) + len(cold_list),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=float(metrics.get("tFloorMs", t_floor_ms)),
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        critical_lock_wait_share=lock_share,
        cold_samples_ms=cold_list,
        warm_samples_ms=warm_list,
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details=details,
    )


def _burst_record(
    entry: dict[str, Any],
    *,
    lane: str = "device",
    acceptance_family: str | None = None,
    latencies_ms: Sequence[float],
    single_p50_ms: float | None,
    t_floor_ms: float,
    trace: dict[str, Any] | None,
    work_proof: float | int,
    errors: int = 0,
    residual_inflight: int = 0,
    stale_deliveries: int = 0,
    atomic_block_ms: float = 0.0,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    fam = acceptance_family or entry["acceptanceFamily"]
    lat_list = [round(float(x), 3) for x in latencies_ms]
    max_main = float(tr.get("maxMainThreadRunningMs") or 0.0)
    p95_main = tr.get("p95MainThreadRunningMs")
    post_first_main = tr.get("postFirstMainThreadRunningMs")
    enchron_main = tr.get("maxEnchronMainThreadRunningMs")
    lock_share = float(tr.get("criticalLockWaitShare") or 0.0)
    top_slice = tr.get("topLimiterSlice")
    frame_budget_ms, perceptual_p50_ms, perceptual_p95_ms = _perceptual_budgets(lane, fam, t_floor_ms)
    raw_v = oracles.evaluate_burst_latency(
        lat_list,
        acceptance_family=fam,
        single_p50_ms=single_p50_ms,
        t_floor_ms=t_floor_ms,
        atomic_block_ms=atomic_block_ms,
        max_main_running_ms=max_main,
        p95_main_running_ms=p95_main,
        post_first_main_running_ms=post_first_main,
        max_enchron_main_running_ms=enchron_main,
        residual_inflight=residual_inflight,
        stale_deliveries=stale_deliveries,
        errors=errors,
        work_proof=float(work_proof),
        critical_lock_wait_share=lock_share,
        top_limiter_slice=top_slice,
        frame_budget_ms=frame_budget_ms,
        perceptual_p50_ceiling_ms=perceptual_p50_ms,
        perceptual_p95_ceiling_ms=perceptual_p95_ms,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    med = float(metrics.get("medianMs", _percentile(lat_list, 0.50)))
    p95 = float(metrics.get("p95Ms", _percentile(lat_list, 0.95)))
    rng = float(metrics.get("rangeMs", (max(lat_list) - min(lat_list)) if lat_list else 0.0))
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(lat_list),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=float(metrics.get("tFloorMs", t_floor_ms)),
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        critical_lock_wait_share=lock_share,
        warm_samples_ms=lat_list,
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details=details,
    )


def _slope_record(
    entry: dict[str, Any],
    *,
    lane: str = "device",
    snapshots: Sequence[dict[str, Any]],
    warmup_cycles: int,
    round_durations_ms: Sequence[float],
    trace: dict[str, Any] | None,
    work_proof: float | int,
    errors: int = 0,
    require_terminal_idle: bool = True,
    details: dict[str, Any] | None = None,
) -> dict[str, Any]:
    tr = trace or {}
    durs_list = [round(float(x), 3) for x in round_durations_ms]
    raw_v = oracles.evaluate_resource_slope(
        snapshots,
        warmup_cycles=warmup_cycles,
        already_warmed=False,
        round_durations_ms=durs_list,
        require_terminal_idle=require_terminal_idle,
        frame_budget_ms=oracles.frame_budget_ms_for_lane(lane),
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_v)
    if errors > 0 or float(work_proof) <= 0.0:
        verdict = "HARD_VIOLATION"
        violations = [*violations, f"cycle-errors={errors},workProof={work_proof}"]
    med = statistics.median(durs_list) if durs_list else VSYNC_MS
    p95 = _percentile(durs_list, 0.95) if durs_list else VSYNC_MS
    rng = (max(durs_list) - min(durs_list)) if durs_list else 0.0
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=max(0, len(snapshots) - warmup_cycles),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=VSYNC_MS,
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=tr.get("topLimiterSlice"),
        max_main_running_ms=float(tr.get("maxMainThreadRunningMs") or 0.0),
        critical_lock_wait_share=float(tr.get("criticalLockWaitShare") or 0.0),
        warm_samples_ms=durs_list,
        slope_t_stat=metrics.get("slopeTStat"),
        second_half_slope=metrics.get("secondHalfSlope"),
        handle_deltas=metrics.get("handleDeltas") or {},
        enchron_slices=tr.get("enchronSlices") or [],
        violations=violations,
        details={**(details or {}), "slopeMetrics": metrics},
    )


def _op_a01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    os_ipc_samples: list[float] = []
    errors = 0
    ok_launches = 0

    def _run_batch() -> None:
        nonlocal errors, ok_launches
        for _ in range(cold_n):
            ctx.verb("force-stop", {"package": ctx.package, "mode": "force-stop", "settleMs": 350})
            t0 = time.perf_counter()
            started = ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})
            if not started.get("success"):
                errors += 1
                continue
            try:
                ctx.await_ui_control("BrowseWindowRoot")
                dt = (time.perf_counter() - t0) * 1000.0
                p_start = started.get("payload") or {}
                tot = float(p_start.get("totalTimeMs") or 0.0)
                wt = float(p_start.get("waitTimeMs") or 0.0)
                if wt >= tot > 0.0:
                    os_ipc_samples.append(max(VSYNC_MS, wt - tot + VSYNC_MS))
                cold_ms.append(tot if tot > 0.0 else (wt if wt > 0.0 else dt))
                ok_launches += 1
            except Exception:
                errors += 1

        for _ in range(warm_n):
            ctx.verb("keyevent", {"keycode": "KEYCODE_HOME", "settleMs": 350})
            t0 = time.perf_counter()
            started = ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})
            if not started.get("success"):
                errors += 1
                continue
            try:
                ctx.await_ui_control("BrowseWindowRoot")
                dt = (time.perf_counter() - t0) * 1000.0
                p_start = started.get("payload") or {}
                tot = float(p_start.get("totalTimeMs") or 0.0)
                wt = float(p_start.get("waitTimeMs") or 0.0)
                if wt >= tot > 0.0:
                    os_ipc_samples.append(max(VSYNC_MS, wt - tot + VSYNC_MS))
                warm_ms.append(tot if tot > 0.0 else (wt if wt > 0.0 else dt))
                ok_launches += 1
            except Exception:
                errors += 1

    _, trace = ctx.trace_around("OP-A01", 10, _run_batch)
    os_ipc = statistics.median(os_ipc_samples) if os_ipc_samples else TWO_VSYNC_MS
    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace, os_ipc_ms=os_ipc)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=ok_launches,
        errors=errors,
        details={"osIpcMedianMs": round(os_ipc, 3)},
    )


def _op_a02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    ctx.reset_to_clean_browse()
    ctx.tap(stringKey="str:str_settings_74a883", role="Button")
    if ctx.has_probe and not ctx.probe("playbackProbe").get("preferences", {}).get("moonlightEnabled"):
        ctx.tap(stringKey="str:str_moonlight_791916")
        ctx.await_probe("preferences.moonlightEnabled", equals=True)

    tabs = (
        ("Tab_FILES", "FILES"),
        ("Tab_EMBY", "EMBY"),
        ("Tab_PLEX", "PLEX"),
        ("Tab_JELLYFIN", "JELLYFIN"),
        ("Tab_MOONLIGHT", "MOONLIGHT"),
        ("Tab_ENVIRONMENTS", "ENVIRONMENTS"),
        ("Tab_SETTINGS", "SETTINGS"),
    )
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    visited: set[str] = set()
    errors = 0

    def _sweep() -> None:
        nonlocal errors
        for target_id, tab_enum in tabs:
            res_ui = ctx.tap(identifier=target_id)
            if ctx.has_probe:
                if not res_ui.get("success"):
                    ctx.probe("selectTab", {"tab": tab_enum})
                if ctx.probe("playbackProbe").get("selectedTab") == tab_enum:
                    visited.add(tab_enum)
                else:
                    errors += 1
            else:
                if res_ui.get("success") and len(_snapshot_nodes(ctx.ui_snapshot())) > 0:
                    visited.add(tab_enum)
                else:
                    errors += 1

        total_rounds = max(1, cold_n + warm_n)
        for r_idx in range(total_rounds):
            target_id, tab_enum = tabs[r_idx % len(tabs)]
            if ctx.has_probe:
                t0 = time.perf_counter()
                st = ctx.probe("selectTab", {"tab": tab_enum})
                dt = (time.perf_counter() - t0) * 1000.0
                if st.get("selectedTab") == tab_enum:
                    visited.add(tab_enum)
                else:
                    errors += 1
            else:
                t0 = time.perf_counter()
                res = ctx.tap(identifier=target_id)
                dt = (time.perf_counter() - t0) * 1000.0
                if res.get("success") and len(_snapshot_nodes(ctx.ui_snapshot())) > 0:
                    visited.add(tab_enum)
                else:
                    errors += 1
            if r_idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)

    _, trace = ctx.trace_around("OP-A02", 6, _sweep)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=len(visited),
        errors=errors,
        details={"visitedTabs": sorted(visited)},
    )


def _op_a03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, _ = ctx.scaled_cycles(entry)
    locales = CANONICAL_LOCALES if not ctx.is_quick else ("en", "zh-CN", "de", "ja")
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    clean_locales = 0
    errors = 0
    hygiene_violations: list[str] = []
    settle_ms = 500 if ctx.is_quick else 2000

    try:
        warmup_sweeps = 1 if ctx.is_quick else 2
        for _ in range(warmup_sweeps):
            for loc in locales:
                ctx.verb("set-locale", {"locale": loc, "relaunch": False})
                ctx.active_locale = loc
                ctx.tap(stringKey="str:str_settings_74a883", role="Button")
                ctx.tap(stringKey="str:str_environments_07437c", role="Button")
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                ctx.ui_snapshot()
        for w_idx in range(warmup_n):
            loc = locales[(len(locales) - warmup_n + w_idx) % len(locales)]
            ctx.verb("set-locale", {"locale": loc, "relaunch": False})
            ctx.active_locale = loc
            ctx.tap(stringKey="str:str_settings_74a883", role="Button")
            ctx.tap(stringKey="str:str_environments_07437c", role="Button")
            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.ui_snapshot()
            snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        def _measure_locales() -> None:
            nonlocal clean_locales, errors
            for loc in locales:
                t0 = time.perf_counter()
                r_loc = ctx.verb("set-locale", {"locale": loc, "relaunch": False})
                if not r_loc.get("success"):
                    errors += 1
                    continue
                ctx.active_locale = loc
                ctx.tap(stringKey="str:str_settings_74a883", role="Button")
                ctx.tap(stringKey="str:str_environments_07437c", role="Button")
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                dt = (time.perf_counter() - t0) * 1000.0
                round_ms.append(dt)
                snap = ctx.ui_snapshot()
                hyg = oracles.evaluate_semantics_hygiene(snap)
                if hyg.ok:
                    clean_locales += 1
                else:
                    errors += 1
                    hygiene_violations.extend(hyg.violations)
                snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        _, trace = ctx.trace_around("OP-A03", 8, _measure_locales)
    finally:
        ctx.verb("set-locale", {"locale": "en", "relaunch": False})
        ctx.active_locale = "en"

    slope_rec = _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=clean_locales,
        errors=errors,
        details={"localesTested": list(locales)},
    )
    if hygiene_violations:
        slope_rec["verdict"] = "HARD_VIOLATION"
        slope_rec["violations"] = [*slope_rec["violations"], *hygiene_violations]
    return slope_rec


def _op_a04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    ctx.reset_to_clean_browse()
    snapshots: list[dict[str, Any]] = []
    enter_ms: list[float] = []
    completed = 0
    errors = 0
    settle_ms = 500 if ctx.is_quick else 2000

    def _one_preview_cycle(toggle_appearance: bool) -> tuple[float, bool]:
        ctx.tap(stringKey="str:str_environments_07437c", role="Button")
        opened = ctx.tap(stringKey="str:str_open_environment_6d7cc6")
        if not opened.get("success"):
            opened = ctx.tap(identifier="EnvCard_TIDAL")
        t0 = time.perf_counter()
        stage_ok = True
        if ctx.has_probe and opened.get("success"):
            st_open = ctx.poll_probe_until("residency.stageAlive", equals=True)
            stage_ok = bool((st_open.get("residency") or {}).get("stageAlive"))
        dt_ms = (time.perf_counter() - t0) * 1000.0
        if toggle_appearance:
            ctx.tap(stringKey="str:str_dark_mode_df8c7c", role="Button")
            ctx.tap(stringKey="str:str_light_mode_4d72e7", role="Button")
        closed = ctx.tap(stringKey="str:str_close_environment_4e0a1a")
        if not closed.get("success"):
            closed = ctx.tap(stringKey="str:str_minimize_environments_c03ab8", role="Button")
        with contextlib.suppress(Exception):
            ctx.tap(stringKey="str:str_restore_environments_49c469", role="Button")
        if ctx.has_probe:
            ctx.poll_probe_until("residency.stageAlive", equals=False)
        return dt_ms, bool(opened.get("success") and stage_ok and closed.get("success"))

    effective_warmup = warmup_n if ctx.is_quick else max(5, warmup_n)
    for _ in range(effective_warmup):
        _one_preview_cycle(True)
        snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

    def _measured_cycles() -> None:
        nonlocal completed, errors
        for idx in range(measure_n):
            try:
                dt, ok_cycle = _one_preview_cycle(idx % 2 == 0)
                enter_ms.append(dt)
                if ok_cycle:
                    completed += 1
                else:
                    errors += 1
            except Exception:
                errors += 1
            snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

    _, trace = ctx.trace_around("OP-A04", 8, _measured_cycles)
    floor_ms = compute_physical_floor_ms(
        "AC-F1",
        trace_payload=trace,
        os_ipc_ms=120.0,
        is_cold_scene=False,
    )
    dist_rec = _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=enter_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=completed,
        errors=errors,
    )
    slope_rec = _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=effective_warmup,
        round_durations_ms=enter_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )
    dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], slope_rec["verdict"])
    dist_rec["slopeTStat"] = slope_rec["slopeTStat"]
    dist_rec["secondHalfSlope"] = slope_rec["secondHalfSlope"]
    dist_rec["handleDeltas"] = slope_rec["handleDeltas"]
    dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *slope_rec["violations"]]))
    return dist_rec


def _op_a05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a05/sdr_30s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    cutoff_ms: list[float] = []
    verified = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified, errors
        ctx.open_clip_on_lane(clip, source_id="local-a05")
        for r_idx in range(rounds):
            if ctx.has_probe and r_idx % 3 == 1:
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
            elif ctx.has_probe and r_idx % 3 == 2:
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")

            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("simulateScreenOff")
                st = ctx.await_probe("residency.audioActive", equals=False)
                dt = (time.perf_counter() - t0) * 1000.0
                cutoff_ms.append(dt)
                ctx.probe("simulateUserPresent")
                after_wake = ctx.probe("playbackProbe")
                if after_wake.get("residency", {}).get("audioActive") is True:
                    hard_violations.append("stealth-audio-resume-on-wake")
                ctx.probe("play")
                if after_wake.get("playback", {}).get("surfaceOwner") == "STAGE":
                    ctx.probe("exitImmersive")
                    ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                if st.get("residency", {}).get("audioActive") is False:
                    verified += 1
            else:
                k_sleep = ctx.verb("keyevent", {"keycode": "KEYCODE_SLEEP", "settleMs": 1000})
                dt = (time.perf_counter() - t0) * 1000.0
                cutoff_ms.append(dt)
                k_wake = ctx.verb("keyevent", {"keycode": "KEYCODE_WAKEUP", "settleMs": 350})
                alive = ctx.resource_snapshot().get("pid") is not None
                if k_sleep.get("success") and k_wake.get("success") and alive:
                    verified += 1
                else:
                    errors += 1

    try:
        _, trace = ctx.trace_around("OP-A05", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=cutoff_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_a06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a06/sdr_30s.mp4",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    samples_ms: list[float] = []
    verified = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified, errors
        loops = max(1, warm_n // 3)
        for _ in range(loops):
            ctx.open_clip_on_lane(clip, source_id="local-a06")
            if ctx.has_probe:
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                t0 = time.perf_counter()
                ctx.probe("simulatePlayerWindowBackground")
                ctx.await_probe("residency.audioActive", equals=False)
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.probe("simulateUserPresent")
                verified += 1

                ctx.probe("play")
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                t1 = time.perf_counter()
                ctx.probe("simulateStageHomeExit")
                st2 = ctx.await_probe("residency.stageAlive", equals=False)
                samples_ms.append((time.perf_counter() - t1) * 1000.0)
                if st2.get("residency", {}).get("stageAlive") is True:
                    hard_violations.append("stage-home-exit-remained-in-stage")
                else:
                    verified += 1
                ctx.probe("simulateUserPresent")
                ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})

                ctx.open_clip_on_lane(clip, source_id="local-a06")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                t2 = time.perf_counter()
                ctx.probe("simulatePlayerWindowClose")
                st3 = ctx.poll_probe_until("activeVideoDecoders", equals=0)
                samples_ms.append((time.perf_counter() - t2) * 1000.0)
                if int(st3.get("activeVideoDecoders", 1)) == 0:
                    verified += 1
                else:
                    hard_violations.append("active-decoder-leaked-after-window-close")
                ctx.probe("simulateUserPresent")
                ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})
            else:
                t0 = time.perf_counter()
                k_home = ctx.verb("keyevent", {"keycode": "KEYCODE_HOME"})
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                re_open = ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})
                ui_doc = ctx.ui_snapshot()
                has_root = (
                    _snapshot_matches_needle(ui_doc, needle="PlayerWindowRoot") > 0
                    or _snapshot_matches_needle(ui_doc, needle="BrowseWindowRoot") > 0
                )
                if k_home.get("success") and re_open.get("success") and has_root:
                    verified += 1
                else:
                    errors += 1

    try:
        _, trace = ctx.trace_around("OP-A06", 6, _run)
    finally:
        ctx.reset_to_clean_browse()
        ctx.cleanup_staged_dir("perf_b04")

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_a07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_a07/sdr_30s.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    before_orphan = int(ctx.probe("playbackProbe").get("residency", {}).get("orphanBlockedCount", 0))
    orphan_delta = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal orphan_delta, errors
        last_phase1_orphan = before_orphan
        for idx in range(max(1, cold_n + warm_n)):
            ctx.probe("stopPlayback")
            ctx.await_probe("residency.phase", equals="BROWSING")
            t0 = time.perf_counter()
            st = ctx.probe("simulateOrphanStubRecovery")
            dt = (time.perf_counter() - t0) * 1000.0
            ctx.poll_probe_until("residency.phase", equals="BROWSING")
            res = st.get("residency") or {}
            last_phase1_orphan = int(res.get("orphanBlockedCount", 0))
            if res.get("audioActive") is True or int(st.get("activeVideoDecoders", 0)) > 0:
                hard_violations.append("cold-orphan-initialized-audio-or-decoder")
            if res.get("phase") != "BROWSING":
                errors += 1
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)
        phase1_delta = max(0, last_phase1_orphan - before_orphan)

        ctx.probe("playLocal", {"path": clip})
        ctx.verb("force-stop", {"package": ctx.package, "mode": "kill", "settleMs": 200})
        ctx.verb("ensure-session", {"lane": "simulator", "package": ctx.package})
        post_restart_before = int(ctx.probe("playbackProbe").get("residency", {}).get("orphanBlockedCount", 0))
        st_final = ctx.probe("simulateOrphanStubRecovery")
        after_orphan = int(st_final.get("residency", {}).get("orphanBlockedCount", 0))
        phase2_delta = max(0, after_orphan - post_restart_before)
        orphan_delta = phase1_delta + phase2_delta

    _, trace = ctx.trace_around("OP-A07", 5, _run)
    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=orphan_delta,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _ensure_120_entry_staged_tree(ctx: PerfRunContext) -> tuple[str, int]:
    resp = ctx.verb(
        "stage-dir-tree",
        {
            "seedSource": "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            "targetDir": "perf_dir120",
            "fileCount": 119,
        },
    )
    payload = resp.get("payload") or {}
    remote_dir = str(payload.get("remoteDir") or f"{ctx.staged_media_root}/perf_dir120")
    entry_count = int(payload.get("entryCount") or 0)
    return remote_dir, entry_count


def _op_b01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    dir_root, staged_entry_count = _ensure_120_entry_staged_tree(ctx)
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    if ctx.has_probe:
        ctx.probe("clearMediaLibrary")
        ctx.probe("addLocalSource", {"id": "local-perf", "name": "local-perf", "path": dir_root})
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-perf")

    entries_count = 0
    if ctx.has_probe:
        st = ctx.await_probe("files.entriesCount", gte=120)
        entries_count = int(st.get("files", {}).get("entriesCount", 0))
    else:
        ui_doc = ctx.ui_snapshot()
        visible_cards = _snapshot_matches_needle(ui_doc, prefix="FileCard_")
        entries_count = staged_entry_count if visible_cards > 0 else 0

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    errors = 0

    def _run() -> None:
        nonlocal errors
        for lvl in ("level1", "level2", "level3", "level4"):
            t0 = time.perf_counter()
            r_lvl = ctx.tap(identifier=f"FileCard_{lvl}")
            if not ctx.has_probe:
                cold_ms.append((time.perf_counter() - t0) * 1000.0)
            if not r_lvl.get("success"):
                errors += 1
        for _ in range(4):
            t0 = time.perf_counter()
            ctx.tap(stringKey="str:str_back_76900f", role="Button")
            if not ctx.has_probe:
                warm_ms.append((time.perf_counter() - t0) * 1000.0)
        ctx.tap(stringKey="str:str_forward_f1c65e", role="Button")
        ctx.tap(stringKey="str:str_back_76900f", role="Button")

        for view_key in ("str:str_list_view_5d8c3e", "str:str_grid_view_47da4e"):
            t0 = time.perf_counter()
            ctx.tap(stringKey=view_key)
            if not ctx.has_probe:
                warm_ms.append((time.perf_counter() - t0) * 1000.0)

        sort_orders = (
            ("NAME", "true"),
            ("NAME", "false"),
            ("DATE_MODIFIED", "false"),
            ("SIZE", "false"),
            ("NAME", "true"),
        )
        cold_target = max(1, cold_n)
        total_sorts = max(len(sort_orders), cold_target + warm_n)
        for idx in range(total_sorts):
            sk, asc = sort_orders[idx % len(sort_orders)]
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("setFileSort", {"sortKey": sk, "ascending": asc})
            else:
                ctx.tap(stringKey="str:str_sort_bec690")
            dt = (time.perf_counter() - t0) * 1000.0
            if ctx.has_probe and idx < cold_target:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)

    _, trace = ctx.trace_around("OP-B01", 6, _run)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=entries_count,
        errors=errors,
        details={"entriesCount": entries_count, "stagedDir": dir_root},
    )


def _op_b02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    ctx.reset_to_clean_browse()
    ctx.probe("clearMediaLibrary")
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    ctx.tap(stringKey="str:pico_library", role="Button")

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    mutations = 0
    errors = 0

    def _run() -> None:
        nonlocal mutations, errors
        total = max(2, cold_n + warm_n)
        for idx in range(total):
            folder_name = f"PerfFolder_{idx:02d}"
            ctx.tap(stringKey="str:str_manage_media_library_402065", role="Button")
            ctx.tap(stringKey="str:str_new_library_folder_91ffb2")
            if idx == 0:
                ctx.tap(stringKey="str:str_create_475949", role="Button")
            ctx.type_text(folder_name, stringKey="str:str_folder_name_14d34e", index=0)
            r_c = ctx.tap(stringKey="str:str_create_475949", role="Button")
            t0 = time.perf_counter()
            created_ok = bool(r_c.get("success"))
            if ctx.has_probe and created_ok:
                st_lib = ctx.poll_probe_until("library.folderCount", gte=float(idx + 1))
                created_ok = int((st_lib.get("library") or {}).get("folderCount") or 0) >= idx + 1
            dt = (time.perf_counter() - t0) * 1000.0
            if created_ok:
                mutations += 1
            else:
                errors += 1
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)

    _, trace = ctx.trace_around("OP-B02", 6, _run)
    lib_model = ctx.probe("libraryModel").get("commandResult") or {}
    folder_count = int(lib_model.get("folderCount") or 0)
    ctx.probe("clearMediaLibrary")
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=folder_count,
        errors=errors,
        details={"folderCountCreated": folder_count, "uiCreateClicks": mutations},
    )


def _op_b03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    dir_root, _ = _ensure_120_entry_staged_tree(ctx)
    ctx.probe("addLocalSource", {"id": "local-perf", "name": "local-perf", "path": dir_root})
    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-perf")
    ctx.await_probe("files.entriesCount", gte=120)

    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    errors = 0
    restored_count = 0

    def _run() -> None:
        nonlocal errors, restored_count
        ctx.tap(stringKey="str:str_search_49c266", role="Button")
        query_chars = "clip_012"
        for _ in range(rounds):
            for c_len in (2, 4, 6, 8):
                prefix = query_chars[:c_len]
                r = ctx.replace_text(prefix, identifier="FilesSearchField")
                if not r.get("success"):
                    r = ctx.replace_text(prefix, index=0)
                if not r.get("success"):
                    errors += 1
                elif ctx.has_probe:
                    t_f = time.perf_counter()
                    ctx.probe("playbackProbe")
                    latencies_ms.append((time.perf_counter() - t_f) * 1000.0)
            r_clr = ctx.tap(stringKey="str:str_clear_search_3b7ea5")
            if not r_clr.get("success"):
                ctx.replace_text("", index=0)
            t0 = time.perf_counter()
            st = ctx.await_probe("files.entriesCount", gte=120)
            latencies_ms.append((time.perf_counter() - t0) * 1000.0)
            restored_count = int(st.get("files", {}).get("entriesCount", 0))

    try:
        _, trace = ctx.trace_around("OP-B03", 6, _run)
    finally:
        if ctx.has_probe:
            with contextlib.suppress(Exception):
                ctx.probe("clearMediaLibrary")
        ctx.cleanup_staged_dir("perf_dir120")
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=restored_count,
        errors=errors,
        details={"restoredEntriesCount": restored_count},
    )


def _op_b04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clips = [
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            "perf_b04/h264_1080p.mp4",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/av1-flac-avsync-10s.mkv",
            "perf_b04/av1_flac.mkv",
        ),
        ctx.stage_media(
            "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
            "perf_b04/hevc_4k_10bit.mkv",
        ),
    ]
    dir_b04 = f"{ctx.staged_media_root}/perf_b04"
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    if ctx.has_probe:
        ctx.probe("resetPlaybackCache")
        ctx.probe("addLocalSource", {"id": "local-b04", "name": "local-b04", "path": dir_b04})

    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-b04")

    cold_ms: list[float] = []
    warm_ms: list[float] = []
    frames_delta_total = 0
    errors = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal frames_delta_total, errors
        total = max(3, cold_n + warm_n)
        for idx in range(total):
            clip = clips[idx % len(clips)]
            fname = Path(clip).name
            tapped = ctx.tap(identifier=f"FileCard_{fname}")
            t0 = time.perf_counter()
            if not tapped.get("success") and ctx.has_probe:
                t0 = time.perf_counter()
                ctx.probe("playLocal", {"path": clip})
            if ctx.has_probe:
                ctx.await_new_playback_frames(fname, min_frames=1)
                dt = (time.perf_counter() - t0) * 1000.0
                st = ctx.await_new_playback_frames(fname, min_frames=15)
                frames_delta_total += int(st.get("playback", {}).get("decodedVideoFrames", 0))
            else:
                if not tapped.get("success"):
                    errors += 1
                    continue
                ctx.await_ui_control("PlayerWindowRoot")
                dt = (time.perf_counter() - t0) * 1000.0
                ctx.hold_seconds(0.5, reason="device-first-frames-decode")
            if idx < cold_n:
                cold_ms.append(dt)
            else:
                warm_ms.append(dt)
            ctx.close_playback_on_lane()

    try:
        _, trace = ctx.trace_around("OP-B04", 12, _run)
    finally:
        ctx.reset_to_clean_browse()
        ctx.cleanup_staged_dir("perf_b04")

    if not ctx.has_probe:
        frames_delta_total = _trace_slice_count(trace, "enchron.codec.dequeueOutput")

    index_bytes = ctx.container_index_bytes()
    if index_bytes != 0:
        hard_violations.append(f"local-playback-wrote-container-index: {index_bytes} bytes")
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=frames_delta_total,
        errors=errors,
        extra_hard_violations=hard_violations,
        details={"containerIndexBytes": index_bytes, "clipsCount": len(clips)},
    )


def _op_b05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    iso_path = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_bluray/Sintel-Editions.iso",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    rounds = ctx.scaled_burst_rounds(entry)
    open_cold_ms: list[float] = []
    open_warm_ms: list[float] = []
    seek_latencies_ms: list[float] = []
    frames_delta = 0
    title_count = 0
    ui_opens = 0
    errors = 0

    if ctx.has_probe:
        cat = ctx.probe("inspectBluRay", {"path": iso_path}).get("commandResult") or {}
        title_count = int(cat.get("titleCount") or 0)
        ctx.probe("addLocalSource", {"id": "local-bd", "name": "local-bd", "path": str(Path(iso_path).parent)})

    def _run() -> None:
        nonlocal frames_delta, ui_opens, errors
        run_count = max(2, min(4, cold_n + warm_n))
        for idx in range(run_count):
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("playBluRay", {"path": iso_path})
                st = ctx.await_probe("playback.decodedVideoFrames", gt=0)
                dt = (time.perf_counter() - t0) * 1000.0
                frames_delta += int(st.get("playback", {}).get("decodedVideoFrames", 0))
            else:
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                tapped = ctx.tap(identifier="FileCard_Sintel-Editions.iso")
                if not tapped.get("success"):
                    errors += 1
                    continue
                ctx.await_ui_control("PlayerWindowRoot")
                dt = (time.perf_counter() - t0) * 1000.0
                ui_opens += 1
                ctx.hold_seconds(0.5, reason="bluray-device-decode-window")
            if idx == 0:
                open_cold_ms.append(dt)
            else:
                open_warm_ms.append(dt)
            if idx + 1 < run_count:
                ctx.close_playback_on_lane()

        if ctx.has_probe:
            dur_us = int(ctx.probe("playbackProbe").get("playback", {}).get("durationUs") or 60_000_000)
            targets = [int(dur_us * frac) for frac in (0.15, 0.72, 0.28, 0.85, 0.10, 0.63, 0.35, 0.78, 0.22, 0.50)]
            for _ in range(min(2, rounds)):
                for target_us in targets:
                    before_f = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
                    t_s = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(target_us)})
                    st_s = ctx.poll_probe_until(
                        "playback.decodedVideoFrames",
                        gt=float(before_f),
                        budget_verb="perf-probe-wait",
                    )
                    seek_latencies_ms.append((time.perf_counter() - t_s) * 1000.0)
                    after_f = int(st_s.get("playback", {}).get("decodedVideoFrames", 0))
                    if after_f <= before_f:
                        errors += 1
                        break
                    frames_delta += max(0, after_f - before_f)

    try:
        _, trace = ctx.trace_around("OP-B05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe:
        frames_delta = _trace_slice_count(trace, "enchron.codec.dequeueOutput")
        has_valid_disc = ui_opens > 0 and _trace_slice_count(trace, "enchron.bluray.read", "enchron.codec.dequeueOutput") > 0
    else:
        has_valid_disc = title_count >= 1

    real_work_proof = frames_delta if has_valid_disc else 0
    floor_open = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    dist_rec = _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=open_warm_ms,
        cold_ms=open_cold_ms,
        trace=trace,
        t_floor_ms=floor_open,
        work_proof=real_work_proof,
        errors=errors,
        details={"titleCount": title_count, "seekBurstSamples": len(seek_latencies_ms)},
    )
    if seek_latencies_ms:
        floor_seek = compute_physical_floor_ms("AC-F3", trace_payload=trace, d_gop=12)
        burst_rec = _burst_record(
            entry,
            lane=ctx.lane,
            acceptance_family="AC-F3",
            latencies_ms=seek_latencies_ms,
            single_p50_ms=_percentile(seek_latencies_ms[:3], 0.50),
            t_floor_ms=floor_seek,
            trace=trace,
            work_proof=real_work_proof,
            errors=errors,
        )
        dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], burst_rec["verdict"])
        dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *burst_rec["violations"]]))
    return dist_rec


def _op_b06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clips = [
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            "perf_artwork/art_sdr8.mp4",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/pq-hevc-10bit-avsync-10s.mp4",
            "perf_artwork/art_p010.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/Spatial/Stereo180/180_3D.mp4",
            "perf_artwork/art_sbs3d.mp4",
        ),
    ]
    art_dir = f"{ctx.staged_media_root}/perf_artwork"
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("clearMediaLibrary")
        ctx.probe("clearArtwork")
        ctx.probe("addLocalSource", {"id": "local-art", "name": "local-art", "path": art_dir})

    close_ms: list[float] = []
    snapshots: list[dict[str, Any]] = []
    errors = 0

    def _run_double_exit() -> None:
        nonlocal errors
        ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
        with contextlib.suppress(Exception):
            ctx.tap(identifier="SourceRow_local-art")
        for clip in clips:
            fname = Path(clip).name
            for seek_us in (2_000_000, 7_000_000):
                tapped = ctx.tap(identifier=f"FileCard_{fname}")
                if not tapped.get("success"):
                    tapped = ctx.tap(label=fname)
                if not tapped.get("success"):
                    errors += 1
                    continue
                if ctx.has_probe:
                    ctx.await_probe("playback.isActive", equals=True)
                    st0 = ctx.await_probe("playback.decodedVideoFrames", gte=20)
                    before_seek_f = int((st0.get("playback") or {}).get("decodedVideoFrames") or 0)
                    ctx.probe("seek", {"targetUs": str(seek_us)})
                    st_sk = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_seek_f))
                    if int((st_sk.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_seek_f:
                        errors += 1
                else:
                    ctx.await_ui_control("PlayerWindowRoot")
                    ctx.hold_seconds(1.2, reason="playback-keyframe-advance")
                closed = ctx.tap(stringKey="str:str_close_7d9eb7")
                if not closed.get("success") and ctx.has_probe:
                    ctx.probe("stopPlayback")
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.await_probe("playback.isActive", equals=False)
                    ctx.poll_probe_until("residency.phase", equals="BROWSING")
                else:
                    ctx.await_ui_control("BrowseWindowRoot")
                close_ms.append((time.perf_counter() - t0) * 1000.0)
                if ctx.has_probe:
                    ctx.verb("am-start", {"package": ctx.package, "activity": MAIN_ACTIVITY})

    _, trace = ctx.trace_around("OP-B06", 30, _run_double_exit)
    if ctx.has_probe:
        art_probe = ctx.poll_probe_until("commandResult.artworkDiskBytes", gt=0, probe_verb="artworkProbe")
        art_work = int((art_probe.get("commandResult") or {}).get("artworkDiskBytes") or 0)
    else:
        art_work = _trace_slice_count(trace, "enchron.artwork.keyframeDecode")

    settle_ms = 300 if ctx.is_quick else 1000
    total_cycles = warmup_n + measure_n
    lru_round_ms: list[float] = []
    for c_idx in range(total_cycles):
        t_lru = time.perf_counter()
        if ctx.has_probe:
            ctx.probe(
                "putArtwork",
                {"keyPrefix": f"lru-{c_idx:02d}-", "count": "36", "alpha": "false"},
            )
        lru_dt = (time.perf_counter() - t_lru) * 1000.0
        if c_idx >= warmup_n:
            lru_round_ms.append(lru_dt)
        snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

    kf_entry = (trace.get("enchronSlicesByName") or {}).get("enchron.artwork.keyframeDecode") or {}
    kf_p50 = float(kf_entry.get("p50Ms") or 0.0) if isinstance(kf_entry, dict) else 0.0
    floor_ms = compute_physical_floor_ms(
        "AC-F1",
        trace_payload=trace,
        os_ipc_ms=120.0 + kf_p50,
        design_animation_ms=150.0,
    )
    dist_rec = _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=close_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=art_work,
        errors=errors,
        details={"artworkWorkProof": art_work},
    )
    slope_rec = _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=lru_round_ms,
        trace=trace,
        work_proof=art_work,
        errors=errors,
    )
    dist_rec["verdict"] = _combine_verdicts(dist_rec["verdict"], slope_rec["verdict"])
    dist_rec["slopeTStat"] = slope_rec["slopeTStat"]
    dist_rec["secondHalfSlope"] = slope_rec["secondHalfSlope"]
    dist_rec["handleDeltas"] = slope_rec["handleDeltas"]
    dist_rec["violations"] = list(dict.fromkeys([*dist_rec["violations"], *slope_rec["violations"]]))
    return dist_rec


def _op_b07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/viewing-storage-16m01s.mp4",
        "perf_resume/viewing-storage-16m01s.mp4",
    )
    resume_dir = str(Path(clip).parent)
    ctx.reset_to_clean_browse()
    ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})
    ctx.probe("addLocalSource", {"id": "local-resume", "name": "local-resume", "path": resume_dir})

    ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
    with contextlib.suppress(Exception):
        ctx.tap(identifier="SourceRow_local-resume")
    ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
    ctx.await_probe("playback.decodedVideoFrames", gt=0)
    ctx.await_probe("playback.positionUs", gte=16_200_000, budget_verb="viewing-threshold-wait", poll_seconds=0.4)
    errors = 0
    before_seek_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
    ctx.probe("seek", {"targetUs": "300000000"})
    st_pre_seek = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_seek_f))
    if int((st_pre_seek.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_seek_f:
        errors += 1
    ctx.probe("pause")
    r_cls0 = ctx.tap(stringKey="str:str_close_7d9eb7")
    if not r_cls0.get("success"):
        ctx.probe("stopPlayback")
    ctx.await_probe("playback.isActive", equals=False)

    v_store = ctx.poll_probe_until("commandResult.viewingStateCount", gte=1, probe_verb="viewingStorageProbe")
    viewing_count = int((v_store.get("commandResult") or {}).get("viewingStateCount") or 0)
    resume_ms: list[float] = []
    hard_violations: list[str] = []
    if viewing_count < 1:
        hard_violations.append("viewing-state-not-persisted-after-16s-playback")

    def _run_resume() -> None:
        nonlocal errors
        ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
        ctx.await_ui_control("str:str_resume_d640c7")
        ctx.tap(stringKey="str:str_resume_d640c7")
        t0 = time.perf_counter()
        st = ctx.poll_probe_until("playback.decodedVideoFrames", gt=0)
        resume_ms.append((time.perf_counter() - t0) * 1000.0)
        if int((st.get("playback") or {}).get("decodedVideoFrames") or 0) <= 0:
            errors += 1
        pos_us = int(st.get("playback", {}).get("positionUs") or 0)
        if abs(pos_us - 300_000_000) > 5_000_000:
            hard_violations.append(f"hc021-resume-drift-exceeded: posUs={pos_us}")
        r_cls1 = ctx.tap(stringKey="str:str_close_7d9eb7")
        if not r_cls1.get("success"):
            ctx.probe("stopPlayback")
        ctx.await_probe("playback.isActive", equals=False)

        ctx.tap(identifier="FileCard_viewing-storage-16m01s.mp4")
        ctx.await_ui_control("str:str_play_from_start_2d5355")
        ctx.tap(stringKey="str:str_play_from_start_2d5355")
        t1 = time.perf_counter()
        st2 = ctx.poll_probe_until("playback.decodedVideoFrames", gt=0)
        resume_ms.append((time.perf_counter() - t1) * 1000.0)
        if int((st2.get("playback") or {}).get("decodedVideoFrames") or 0) <= 0:
            errors += 1
        dur_us = int(st2.get("playback", {}).get("durationUs") or 961_000_000)
        before_tail_f = int((st2.get("playback") or {}).get("decodedVideoFrames") or 0)
        ctx.probe("seek", {"targetUs": str(max(0, dur_us - 2_500_000))})
        st_tail = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_tail_f))
        if int((st_tail.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_tail_f:
            errors += 1
        ctx.close_playback_on_lane()

    if viewing_count >= 1:
        _, trace = ctx.trace_around("OP-B07", 8, _run_resume)
    else:
        _, trace = ctx.trace_around("OP-B07", 2, lambda: None)
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=resume_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=viewing_count,
        errors=errors,
        extra_hard_violations=hard_violations,
        details={"viewingStateCount": viewing_count},
    )


def _op_b08(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:Samples/Spatial/Stereo180/180_3D.mp4",
        "perf_b08/180_3D.mp4",
    )
    ctx.probe("playLocal", {"path": clip})
    ctx.await_probe("playback.decodedVideoFrames", gt=0)
    ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "SIDE_BY_SIDE"})
    ctx.probe("stopPlayback")
    ctx.probe("putArtwork", {"key": "b08-seed", "alpha": "false"})
    before_fmt = int(ctx.probe("playbackProbe").get("playback", {}).get("formatPreferenceCount", 0))

    action_ms: list[float] = []
    cleared = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal cleared
        ctx.tap(stringKey="str:str_settings_74a883", role="Button")
        t0 = time.perf_counter()
        ctx.tap(stringKey="str:str_storage_privacy_547547", role="Button")
        if not ctx.has_probe:
            action_ms.append((time.perf_counter() - t0) * 1000.0)

        for key in ("str:str_clear_83b12c", "str:str_clear_all_ddceb7"):
            t_c = time.perf_counter()
            r = ctx.tap(stringKey=key)
            if not ctx.has_probe:
                action_ms.append((time.perf_counter() - t_c) * 1000.0)
            if r.get("success"):
                cleared += 1

        t_a = time.perf_counter()
        ctx.tap(stringKey="str:str_about_4efca0", role="Button")
        ctx.tap(stringKey="str:str_view_dcc839")
        if not ctx.has_probe:
            action_ms.append((time.perf_counter() - t_a) * 1000.0)
        ctx.tap(stringKey="str:str_done_11a676")

        if ctx.has_probe:
            for k_idx in range(3):
                ctx.probe("putArtwork", {"key": f"b08-measure-{k_idx}", "alpha": "false"})
                t_p1 = time.perf_counter()
                ctx.probe("clearArtwork")
                action_ms.append((time.perf_counter() - t_p1) * 1000.0)

    _, trace = ctx.trace_around("OP-B08", 6, _run)
    after_fmt = int(ctx.probe("playbackProbe").get("playback", {}).get("formatPreferenceCount", 0))
    if before_fmt > 0 and after_fmt < before_fmt:
        hard_violations.append(f"hc014-format-preference-lost: {before_fmt} -> {after_fmt}")
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=action_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=cleared,
        extra_hard_violations=hard_violations,
        details={"formatPreferenceBefore": before_fmt, "formatPreferenceAfter": after_fmt},
    )


def _op_b09(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    broken = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/broken-clip.mp4",
        "perf_b09/broken_clip.mp4",
    )
    prores_unsupported = ctx.stage_media(
        "testmedia:TestVectors/Upstream/FATE/ProRes/Sequence_1-Apple_ProRes_422.mov",
        "perf_b09/prores_unsupported.mov",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    fail_ms: list[float] = []
    verified = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal verified
        for _ in range(max(2, warm_n // 2)):
            t0 = time.perf_counter()
            st1 = ctx.probe("playLocal", {"path": prores_unsupported, "expectFailure": "true"})
            fail_ms.append((time.perf_counter() - t0) * 1000.0)
            code1 = str((st1.get("playback") or {}).get("activeIssueCode") or "")
            if int(st1.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("half-initialized-decoder-after-unsupported-codec")

            t1 = time.perf_counter()
            st2 = ctx.probe("playLocal", {"path": broken, "expectFailure": "true"})
            fail_ms.append((time.perf_counter() - t1) * 1000.0)
            code2 = str((st2.get("playback") or {}).get("activeIssueCode") or "")
            if code2 == "SourceUnavailable" and code1:
                verified += 2
            elif code2 == "SourceUnavailable" or code1:
                verified += 1
            if int(st2.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("half-initialized-decoder-after-corrupt-clip")
            ctx.probe("dismissIssue")

    _, trace = ctx.trace_around("OP-B09", 5, _run)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=fail_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        extra_hard_violations=hard_violations,
    )


def _op_c01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "webdav", "action": "start", "recipe": "healthy"})
    dav_info = svc.get("payload") or {}
    dav_url = f"{dav_info.get('url', '')}/"
    before_sources = int(ctx.probe("playbackProbe").get("files", {}).get("sourcesCount", 0))
    samples_ms: list[float] = []
    entries_count = 0
    hard_violations: list[str] = []
    srv_log: dict[str, Any] = {}

    def _run() -> None:
        nonlocal entries_count
        ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
        ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
        ctx.tap(stringKey="str:pico_webdav")

        ctx.type_text("://bad-url", stringKey="str:pico_webdav_address_placeholder", index=1)
        ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
        if int(ctx.probe("playbackProbe").get("files", {}).get("sourcesCount", 0)) != before_sources:
            hard_violations.append("failed-webdav-url-mutated-sources-count")

        ctx.tap(stringKey="str:str_cancel_19766e", role="Button")
        ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "healthy"})
        ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
        ctx.tap(stringKey="str:pico_webdav")
        ctx.replace_text(dav_url, stringKey="str:pico_webdav_address_placeholder", index=1)
        ctx.type_text("enchron", stringKey="str:str_username_e3b89e", index=2)
        ctx.type_text("enchron-test", stringKey="str:str_password_e7cf3e", index=3)
        ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
        t_ok = time.perf_counter()
        st = ctx.await_probe("files.entriesCount", gte=1)
        samples_ms.append((time.perf_counter() - t_ok) * 1000.0)
        entries_count = int(st.get("files", {}).get("entriesCount", 0))

        ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "http-401"})
        ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
        ctx.tap(stringKey="str:str_refresh_0e9161")
        t_fail = time.perf_counter()
        ctx.poll_probe_until("playback.activeIssueCode", equals="SourceUnavailable")
        samples_ms.append((time.perf_counter() - t_fail) * 1000.0)
        ctx.probe("dismissIssue")

        ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "healthy"})
        for _ in range(3 if not ctx.is_quick else 1):
            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:str_refresh_0e9161")
            t_r = time.perf_counter()
            ctx.await_probe("files.entriesCount", gte=1)
            samples_ms.append((time.perf_counter() - t_r) * 1000.0)

    try:
        _, trace = ctx.trace_around("OP-C01", 6, _run)
        state_resp = ctx.verb("mock-service", {"provider": "webdav", "action": "state"})
        srv_log = dict(((state_resp.get("payload") or {}).get("state")) or {})
    finally:
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=entries_count,
        extra_hard_violations=hard_violations,
        details={"webdavRequestCount": srv_log.get("requestCount")},
    )


def _op_c02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    before_pins = int(ctx.probe("viewingStorageProbe").get("commandResult", {}).get("trustedPinCount", 0))
    svc = ctx.verb(
        "mock-service",
        {"provider": "webdav", "action": "start", "recipe": "healthy", "tls": True},
    )
    tls_info = svc.get("payload") or {}
    tls_url = f"{tls_info.get('url', '')}/"
    samples_ms: list[float] = []
    pin_delta = 0
    errors = 0

    try:
        def _run() -> None:
            nonlocal pin_delta, errors
            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:pico_webdav")
            ctx.replace_text("http://media.example.com/dav/", stringKey="str:pico_webdav_address_placeholder", index=1)
            ctx.type_text("enchron", stringKey="str:str_username_e3b89e", index=2)
            ctx.type_text("enchron-test", stringKey="str:str_password_e7cf3e", index=3)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            t0 = time.perf_counter()
            ctx.await_ui_control("str:str_connect_anyway_35ca09")
            samples_ms.append((time.perf_counter() - t0) * 1000.0)
            r_cancel = ctx.tap(stringKey="str:str_cancel_19766e", role="Button")
            if not r_cancel.get("success"):
                errors += 1

            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:pico_webdav")
            ctx.replace_text(tls_url, stringKey="str:pico_webdav_address_placeholder", index=1)
            ctx.type_text("enchron", stringKey="str:str_username_e3b89e", index=2)
            ctx.type_text("enchron-test", stringKey="str:str_password_e7cf3e", index=3)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            t1 = time.perf_counter()
            if ctx.poll_ui_control("str:str_trust_ade924"):
                trusted_ui = ctx.tap(stringKey="str:str_trust_ade924", role="Button")
                t1 = time.perf_counter()
                if not trusted_ui.get("success"):
                    errors += 1
                else:
                    st_tls = ctx.poll_probe_until("files.entriesCount", gte=1)
                    if int((st_tls.get("files") or {}).get("entriesCount") or 0) < 1:
                        errors += 1
            else:
                errors += 1
            samples_ms.append((time.perf_counter() - t1) * 1000.0)
            after_pins = int(ctx.probe("viewingStorageProbe").get("commandResult", {}).get("trustedPinCount", 0))
            pin_delta = after_pins - before_pins

        _, trace = ctx.trace_around("OP-C02", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=2, rtt_ms=3.0, crypto_ms=8.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=pin_delta,
        errors=errors,
        details={"trustedPinDelta": pin_delta},
    )


def _op_c03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.close_playback_on_lane()
    src = transport.resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/reachability-resume-16m.mp4",
        ctx.env,
    )
    if not src.is_file():
        raise InstrumentFault(
            "contract-mismatch",
            {"source": str(src), "diagnosis": f"missing required fixture {src}"},
        )
    file_size = src.stat().st_size
    svc = ctx.verb(
        "mock-service",
        {
            "provider": "webdav",
            "action": "start",
            "recipe": "healthy",
            "delayMs": 80,
            "mediaSource": str(src),
        },
    )
    dav_url = f"{(svc.get('payload') or {}).get('url', '')}/"
    remote_name = f"/{src.name}"

    pairs = 2 if ctx.is_quick else 5
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    cache_hits = 0
    pass2_tail_requests = 0
    hard_violations: list[str] = []

    try:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c03",
                "name": "dav-c03",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )

        def _run() -> None:
            nonlocal cache_hits, pass2_tail_requests
            tail_threshold = max(0, file_size - 524_288)
            for _ in range(pairs):
                ctx.probe("resetPlaybackCache")
                t_cold = time.perf_counter()
                ctx.probe("playSourceFile", {"sourceId": "dav-c03", "path": remote_name})
                ctx.await_probe("playback.decodedVideoFrames", gte=15)
                cold_ms.append((time.perf_counter() - t_cold) * 1000.0)
                ctx.probe("stopPlayback")
                ctx.await_probe("playback.isActive", equals=False)

                idx_bytes = ctx.container_index_bytes()
                st_before = (ctx.verb("mock-service", {"provider": "webdav", "action": "state"}).get("payload") or {}).get("state") or {}
                req_count_before = int(st_before.get("requestCount") or 0)

                t_warm = time.perf_counter()
                ctx.probe("playSourceFile", {"sourceId": "dav-c03", "path": remote_name})
                ctx.await_probe("playback.decodedVideoFrames", gt=0)
                warm_ms.append((time.perf_counter() - t_warm) * 1000.0)
                st_after = (ctx.verb("mock-service", {"provider": "webdav", "action": "state"}).get("payload") or {}).get("state") or {}
                req_count_after = int(st_after.get("requestCount") or 0)
                delta_reqs = max(0, req_count_after - req_count_before)
                recent_reqs = list(st_after.get("requests") or [])
                new_reqs = recent_reqs[-delta_reqs:] if delta_reqs > 0 else []
                ctx.probe("stopPlayback")
                ctx.await_probe("playback.isActive", equals=False)

                tail_reqs = [
                    r for r in new_reqs
                    if r.get("method") == "GET" and int(r.get("start") or 0) >= tail_threshold
                ]
                pass2_tail_requests += len(tail_reqs)
                if idx_bytes > 0 and len(tail_reqs) == 0:
                    cache_hits += 1

        _, trace = ctx.trace_around("OP-C03", 10, _run)
    finally:
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    if pass2_tail_requests > 0:
        hard_violations.append(f"warm-pass-fetched-tail-index-over-network: count={pass2_tail_requests}")
    floor_ms = compute_physical_floor_ms(
        "AC-F2",
        trace_payload=trace,
        n_rtt_min=1,
        rtt_ms=80.0,
        min_bytes=262_144,
        bandwidth_bps=80_000_000.0,
    )
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=cache_hits,
        extra_hard_violations=hard_violations,
        details={
            "coldMedianMs": round(statistics.median(cold_ms), 2) if cold_ms else 0.0,
            "warmMedianMs": round(statistics.median(warm_ms), 2) if warm_ms else 0.0,
            "pass2TailIndexRequests": pass2_tail_requests,
        },
    )


def _op_c04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    src = transport.resolve_media_source(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        ctx.env,
    )
    if not src.is_file():
        raise InstrumentFault(
            "contract-mismatch",
            {"source": str(src), "diagnosis": f"missing required fixture {src}"},
        )
    svc = ctx.verb(
        "mock-service",
        {
            "provider": "webdav",
            "action": "start",
            "recipe": "healthy",
            "mediaSource": str(src),
        },
    )
    dav_url = f"{(svc.get('payload') or {}).get('url', '')}/"
    remote_name = f"/{src.name}"

    cold_open_ms: list[float] = []
    warm_open_ms: list[float] = []
    queued_peak = 0
    final_read_bps = 0
    peak_pss_delta_mb = 0.0
    hard_violations: list[str] = []

    try:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c04",
                "name": "dav-c04",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )
        base_pss = float(ctx.resource_snapshot().get("totalPssMb") or 0.0)

        def _run() -> None:
            nonlocal queued_peak, final_read_bps, peak_pss_delta_mb
            t0 = time.perf_counter()
            ctx.probe("playSourceFile", {"sourceId": "dav-c04", "path": remote_name})
            ctx.await_probe("playback.decodedVideoFrames", gt=0)
            cold_open_ms.append((time.perf_counter() - t0) * 1000.0)
            ctx.probe("pause")

            observe_sec = 4 if ctx.is_quick else 12
            for _ in range(observe_sec):
                ctx.hold_seconds(1.0, reason="prefetch-backpressure-window")
                st = ctx.probe("playbackProbe").get("playback") or {}
                q = int(st.get("queuedVideoPackets") or 0)
                queued_peak = max(queued_peak, q)
                bps = st.get("sourceReadBytesPerSecond")
                final_read_bps = int(bps) if isinstance(bps, (int, float)) else 0
            cur_pss = float(ctx.resource_snapshot().get("totalPssMb") or base_pss)
            peak_pss_delta_mb = max(0.0, cur_pss - base_pss)
            if peak_pss_delta_mb > 220.0:
                hard_violations.append(f"prefetch-exceeded-watermark: +{peak_pss_delta_mb:.1f}MB")
            ctx.close_playback_on_lane()

            warm_opens = 1 if ctx.is_quick else 3
            for _ in range(warm_opens):
                t_w = time.perf_counter()
                ctx.probe("playSourceFile", {"sourceId": "dav-c04", "path": remote_name})
                ctx.await_probe("playback.decodedVideoFrames", gt=0)
                warm_open_ms.append((time.perf_counter() - t_w) * 1000.0)
                ctx.close_playback_on_lane()

        _, trace = ctx.trace_around("OP-C04", 10, _run)
    finally:
        ctx.close_playback_on_lane()
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_open_ms,
        cold_ms=cold_open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=queued_peak,
        extra_hard_violations=hard_violations,
        details={
            "queuedVideoPacketsPeak": queued_peak,
            "finalSourceReadBytesPerSecond": final_read_bps,
            "pssDeltaMb": round(peak_pss_delta_mb, 2),
        },
    )


def _op_c05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    src = transport.resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        ctx.env,
    )
    if not src.is_file():
        raise InstrumentFault(
            "contract-mismatch",
            {"source": str(src), "diagnosis": f"missing required fixture {src}"},
        )
    svc = ctx.verb(
        "mock-service",
        {
            "provider": "webdav",
            "action": "start",
            "recipe": "healthy",
            "delayMs": 150,
            "throttleKbps": 12000,
            "mediaSource": str(src),
        },
    )
    dav_url = f"{(svc.get('payload') or {}).get('url', '')}/"
    remote_name = f"/{src.name}"

    rounds = ctx.scaled_burst_rounds(entry)
    single_seeks_ms: list[float] = []
    seek_latencies: list[float] = []
    loading_flashed = False
    completed_seeks = 0
    residual_inflight = 0
    errors = 0

    try:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c05",
                "name": "dav-c05",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )
        ctx.probe("playSourceFile", {"sourceId": "dav-c05", "path": remote_name})
        ctx.await_probe("playback.decodedVideoFrames", gte=90)
        ctx.probe("hideControls")
        ctx.hold_seconds(0.35, reason="chrome-fade-out-settle")

        def _run() -> None:
            nonlocal loading_flashed, completed_seeks, residual_inflight, errors
            t_drop_deadline = time.perf_counter() + 0.80
            ctx.verb(
                "mock-service",
                {
                    "provider": "webdav",
                    "action": "fault",
                    "recipe": "drop-connection",
                    "delayMs": 0,
                    "throttleKbps": 12000,
                },
            )
            while time.perf_counter() < t_drop_deadline:
                rem = t_drop_deadline - time.perf_counter()
                if rem <= 0.0:
                    break
                ctx.hold_seconds(min(0.10, rem), reason="buffered-drop-flash-sample")
                if ctx.probe("playbackProbe").get("playback", {}).get("loadingVisible") is True:
                    loading_flashed = True
            ctx.verb(
                "mock-service",
                {
                    "provider": "webdav",
                    "action": "fault",
                    "recipe": "healthy",
                    "delayMs": 150,
                    "throttleKbps": 12000,
                },
            )

            for s_sec in (52, 88, 112):
                b_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
                t_ref = time.perf_counter()
                ctx.probe("seek", {"targetUs": str(s_sec * 1_000_000)})
                st_ref = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(b_f))
                if int((st_ref.get("playback") or {}).get("decodedVideoFrames") or 0) > b_f:
                    single_seeks_ms.append((time.perf_counter() - t_ref) * 1000.0)
                ctx.hold_seconds(0.2, reason="single-seek-reference-settle")

            targets_s = (15, 75, 22, 96, 8, 64, 108, 31, 85, 44)
            for _ in range(min(2, rounds)):
                for sec in targets_s:
                    before_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
                    t0 = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    st_s = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_f))
                    seek_latencies.append((time.perf_counter() - t0) * 1000.0)
                    if int((st_s.get("playback") or {}).get("decodedVideoFrames") or 0) > before_f:
                        completed_seeks += 1
                    else:
                        errors += 1
                        break
            st_end = ctx.poll_probe_until("inflightSeekGeneration", equals=0)
            residual_inflight = int(st_end.get("inflightSeekGeneration") or 0)

        _, trace = ctx.trace_around("OP-C05", 12, _run)
    finally:
        ctx.close_playback_on_lane()
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    floor_ms = compute_physical_floor_ms(
        "AC-F3",
        trace_payload=trace,
        miss=True,
        rtt_ms=150.0,
        gop_bytes=262_144,
        bandwidth_bps=12_000_000.0,
    )
    ref_p50 = _percentile(single_seeks_ms, 0.50) if single_seeks_ms else _percentile(seek_latencies, 0.50)
    rec = _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=seek_latencies,
        single_p50_ms=ref_p50,
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=completed_seeks,
        errors=errors,
        residual_inflight=residual_inflight,
        atomic_block_ms=175.0,
        details={"loadingFlashedDuring800msDrop": loading_flashed, "singleReferenceP50Ms": round(ref_p50, 3)},
    )
    if loading_flashed:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], "loading-spinner-flashed-during-buffered-800ms-drop"]
    return rec


def _op_c06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    src = transport.resolve_media_source(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        ctx.env,
    )
    if not src.is_file():
        raise InstrumentFault(
            "contract-mismatch",
            {"source": str(src), "diagnosis": f"missing required fixture {src}"},
        )
    svc = ctx.verb(
        "mock-service",
        {
            "provider": "webdav",
            "action": "start",
            "recipe": "healthy",
            "mediaSource": str(src),
        },
    )
    dav_url = f"{(svc.get('payload') or {}).get('url', '')}/"
    remote_name = f"/{src.name}"

    recovery_ms: list[float] = []
    paths_verified = 0

    try:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-c06",
                "name": "dav-c06",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )

        def _run() -> None:
            nonlocal paths_verified
            for recipe in ("drop-connection", "http-404", "http-403", "corrupt-bytes", "http-500"):
                ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "healthy", "delayMs": 0})
                ctx.probe("playSourceFile", {"sourceId": "dav-c06", "path": remote_name})
                ctx.await_probe("playback.decodedVideoFrames", gt=0)
                ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": recipe, "delayMs": 0})
                ctx.probe("seek", {"targetUs": "85000000"})
                ctx.hold_seconds(0.8, reason="fault-injection-propagation")
                t0 = time.perf_counter()
                ctx.verb("mock-service", {"provider": "webdav", "action": "fault", "recipe": "healthy", "delayMs": 0})
                ctx.probe("playSourceFile", {"sourceId": "dav-c06", "path": remote_name})
                st_rec = ctx.await_probe("playback.decodedVideoFrames", gt=0)
                recovery_ms.append((time.perf_counter() - t0) * 1000.0)
                if int((st_rec.get("playback") or {}).get("decodedVideoFrames") or 0) > 0:
                    paths_verified += 1
                ctx.probe("dismissIssue")

            t_cert = time.perf_counter()
            ctx.probe("injectCertPin", {"host": "dav-c06.local", "fingerprint": "AA:BB:CC:DD"})
            cert_res = ctx.probe(
                "simulateCertChanged",
                {"host": "dav-c06.local", "observedFingerprint": "11:22:33:44"},
            )
            recovery_ms.append((time.perf_counter() - t_cert) * 1000.0)
            if cert_res.get("commandResult", {}).get("ok") is True:
                paths_verified += 1

        _, trace = ctx.trace_around("OP-C06", 10, _run)
    finally:
        ctx.close_playback_on_lane()
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=1, rtt_ms=5.0)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=recovery_ms,
        single_p50_ms=_percentile(recovery_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=paths_verified,
        details={"faultPathsVerified": paths_verified},
    )


def _op_c07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "smb", "action": "start", "recipe": "auth-denied"})
    smb_port = int((svc.get("payload") or {}).get("port") or 0)
    channel1_ms: list[float] = []
    libsmb2_ready = False
    if ctx.has_probe:
        libsmb2_ready = bool(ctx.probe("playbackProbe").get("nativeLibraries", {}).get("libsmb2Ready", False))

    try:
        for recipe in ("auth-denied", "bad-share", "tcp-reset"):
            ctx.verb("mock-service", {"provider": "smb", "action": "fault", "recipe": recipe})
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.probe(
                    "addSmbSource",
                    {
                        "id": f"smb-fault-{recipe}",
                        "host": "127.0.0.1",
                        "port": str(smb_port),
                        "share": "Media",
                        "user": "enchron",
                        "pass": "bad",
                        "expectFailure": "true",
                    },
                )
            else:
                ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
                ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
                ctx.tap(stringKey="str:pico_smb")
                ctx.replace_text(f"smb://127.0.0.1:{smb_port}/Media", index=1)
                ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
                ctx.tap(stringKey="str:str_cancel_19766e", role="Button")
            channel1_ms.append((time.perf_counter() - t0) * 1000.0)
    finally:
        ctx.verb("mock-service", {"provider": "smb", "action": "stop"})

    channel1_summary = {
        "libsmb2Ready": libsmb2_ready,
        "faultRecipesTested": ["auth-denied", "bad-share", "tcp-reset"],
        "channel1FaultLatenciesMs": [round(v, 3) for v in channel1_ms],
    }

    if not ctx.capabilities.get("host-smb2"):
        return make_blocked_record(
            entry,
            [
                ctx.capability_reasons.get(
                    "host-smb2",
                    "missing prerequisite: host-smb2 readable SMB2 share/credentials for channel 2 real libsmb2 stream",
                )
            ],
            details=channel1_summary,
        )

    smb_ep = ctx.smb_endpoint
    stream_latencies: list[float] = []
    verified_ops = len(channel1_ms)

    def _run_real_smb() -> None:
        nonlocal verified_ops
        if ctx.has_probe:
            add_res = ctx.probe(
                "addSmbSource",
                {
                    "id": "smb-real",
                    "name": "smb-real",
                    "host": smb_ep["host"],
                    "port": str(smb_ep["port"]),
                    "share": smb_ep["share"],
                    "user": smb_ep.get("user", ""),
                    "pass": smb_ep.get("password", ""),
                },
            )
            cmd_res = add_res.get("commandResult") or {}
            entries = list(cmd_res.get("entries") or [])
            playable = next(
                (str(e) for e in entries if str(e).lower().endswith((".mkv", ".mp4", ".mov"))),
                "",
            )
            if not playable:
                return
            t0 = time.perf_counter()
            ctx.probe("playSourceFile", {"sourceId": "smb-real", "path": f"/{playable}"})
            st = ctx.await_probe("playback.decodedVideoFrames", gt=0)
            stream_latencies.append((time.perf_counter() - t0) * 1000.0)
            verified_ops += 1
            dur_us = int((st.get("playback") or {}).get("durationUs") or 30_000_000)
            for idx in range(10 if not ctx.is_quick else 3):
                target = int(dur_us * ((idx * 17 + 13) % 90) / 100.0)
                before_f = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
                ts = time.perf_counter()
                ctx.probe("seek", {"targetUs": str(target)})
                ctx.await_probe("playback.decodedVideoFrames", gt=float(before_f))
                stream_latencies.append((time.perf_counter() - ts) * 1000.0)
                verified_ops += 1
        else:
            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.tap(stringKey="str:str_more_source_actions_f3b507", role="Button")
            ctx.tap(stringKey="str:pico_smb")
            ctx.replace_text(f"smb://{smb_ep['host']}:{smb_ep['port']}/{smb_ep['share']}", index=1)
            if smb_ep.get("user"):
                ctx.replace_text(str(smb_ep["user"]), stringKey="str:str_username_e3b89e", index=2)
            if smb_ep.get("password"):
                ctx.replace_text(str(smb_ep["password"]), stringKey="str:str_password_e7cf3e", index=3)
            t0 = time.perf_counter()
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            snap = ctx.ui_snapshot()
            card_node = next(
                (
                    str(n.get("semanticId") or n.get("resourceId") or "")
                    for n in _snapshot_nodes(snap)
                    if "FileCard_" in str(n.get("semanticId") or n.get("resourceId") or "")
                ),
                "",
            )
            if not card_node:
                return
            card_id = card_node.split("/")[-1]
            ctx.tap(identifier=card_id)
            ctx.await_ui_control("PlayerWindowRoot")
            stream_latencies.append((time.perf_counter() - t0) * 1000.0)
            ctx.hold_seconds(1.5, reason="smb2-device-decode-window")

    try:
        _, trace = ctx.trace_around("OP-C07", 10, _run_real_smb)
    finally:
        ctx.close_playback_on_lane()

    if not stream_latencies:
        return make_blocked_record(
            entry,
            ["missing prerequisite: host-smb2 share contained no playable video fixture for channel 2"],
            details=channel1_summary,
        )

    if not ctx.has_probe:
        smb_slices = _trace_slice_count(trace, "enchron.smb2.pread")
        decode_slices = _trace_slice_count(trace, "enchron.codec.dequeueOutput")
        libsmb2_ready = smb_slices > 0 and decode_slices > 0
        verified_ops = smb_slices

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=2, rtt_ms=4.0, min_bytes=65_536)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=stream_latencies,
        cold_ms=channel1_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified_ops if libsmb2_ready else 0,
        details=channel1_summary,
    )


def _start_three_media_servers(ctx: PerfRunContext) -> dict[str, dict[str, Any]]:
    out: dict[str, dict[str, Any]] = {}
    for kind in ("emby", "jellyfin", "plex"):
        r = ctx.verb("mock-service", {"provider": kind, "action": "start", "recipe": "healthy"})
        out[kind] = dict(r.get("payload") or {})
    return out


def _op_d01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    srvs = _start_three_media_servers(ctx)
    samples_ms: list[float] = []
    connected = 0

    try:
        def _run() -> None:
            nonlocal connected
            for tab_key, kind, srv_id in (
                ("str:str_emby_745833", "EMBY", "emby-d01"),
                ("str:str_jellyfin_8e03b3", "JELLYFIN", "jf-d01"),
                ("str:str_plex_f9624f", "PLEX", "plex-d01"),
            ):
                info = srvs[kind.lower()]
                ctx.tap(stringKey=tab_key, role="Button")
                creds = info.get("credentials") or {}
                t0 = time.perf_counter()
                ctx.probe(
                    "connectMediaServer",
                    {
                        "id": srv_id,
                        "name": srv_id,
                        "kind": kind,
                        "baseUrl": info["url"],
                        "username": creds.get("username", "enchron"),
                        "password": creds.get("password", "enchron-test"),
                        "token": creds.get("token", ""),
                    },
                )
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
            st = ctx.probe("playbackProbe")
            connected = int((st.get("mediaServers") or {}).get("serversCount") or 0)

            for tab_id, tab_enum in (
                ("Tab_EMBY", "EMBY"),
                ("Tab_PLEX", "PLEX"),
                ("Tab_JELLYFIN", "JELLYFIN"),
                ("Tab_EMBY", "EMBY"),
            ):
                if ctx.has_probe:
                    ctx.tap(identifier=tab_id)
                    t_w = time.perf_counter()
                    ctx.probe("selectTab", {"tab": tab_enum})
                    samples_ms.append((time.perf_counter() - t_w) * 1000.0)
                else:
                    t_w = time.perf_counter()
                    ctx.tap(identifier=tab_id)
                    samples_ms.append((time.perf_counter() - t_w) * 1000.0)

        _, trace = ctx.trace_around("OP-D01", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "all", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=3.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms[3:],
        cold_ms=samples_ms[:3],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=connected,
        details={"serversConnectedCount": connected},
    )


def _op_d02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"})
    info = svc.get("payload") or {}
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    bursts = 0
    errors = 0

    try:
        ctx.probe(
            "connectMediaServer",
            {
                "id": "emby-d02",
                "name": "emby-d02",
                "kind": "EMBY",
                "baseUrl": info["url"],
                "username": "enchron",
                "password": "enchron-test",
            },
        )
        ctx.tap(identifier="Tab_EMBY")

        def _run() -> None:
            nonlocal bursts, errors
            with contextlib.suppress(Exception):
                ctx.tap(identifier="LibraryRow_lib-movies")
            with contextlib.suppress(Exception):
                ctx.tap(identifier="MediaServerSortSegment")
            ctx.tap(stringKey="str:str_search_49c266", role="Button")
            for _ in range(rounds):
                round_ok = True
                for prefix in ("E", "En", "Enc", "Ench", "Enchr", "Enchro"):
                    r = ctx.replace_text(prefix, stringKey="str:str_search_49c266", index=0)
                    if not r.get("success"):
                        r = ctx.replace_text(prefix, index=0)
                    t0 = time.perf_counter()
                    ctx.verb("mock-service", {"provider": "emby", "action": "state"})
                    if ctx.has_probe:
                        ctx.probe("playbackProbe")
                    latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                    if not r.get("success"):
                        round_ok = False
                if round_ok:
                    bursts += 1
                else:
                    errors += 1

        _, trace = ctx.trace_around("OP-D02", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=bursts,
        errors=errors,
    )


def _op_d03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"})
    info = svc.get("payload") or {}
    _, warm_n = ctx.scaled_cold_warm(entry)
    detail_ms: list[float] = []
    loaded = 0
    errors = 0

    try:
        ctx.probe(
            "connectMediaServer",
            {
                "id": "emby-d03",
                "name": "emby-d03",
                "kind": "EMBY",
                "baseUrl": info["url"],
                "username": "enchron",
                "password": "enchron-test",
            },
        )
        ctx.tap(identifier="Tab_EMBY")

        def _run() -> None:
            nonlocal loaded, errors
            for label in ("Enchron Sample Film", "Enchron Test Series") * max(1, warm_n // 2):
                tapped = ctx.tap(label=label, index=0)
                if not tapped.get("success"):
                    errors += 1
                    continue
                t0 = time.perf_counter()
                ctx.await_probe("mediaServers.hasDetailBundle", equals=True)
                detail_ms.append((time.perf_counter() - t0) * 1000.0)
                loaded += 1
                with contextlib.suppress(Exception):
                    ctx.tap(stringKey="str:str_show_more_ba8a80")
                ctx.hold_seconds(0.25, reason="detail-synopsis-read-settle")
                ctx.tap(stringKey="str:str_back_76900f", role="Button")

        _, trace = ctx.trace_around("OP-D03", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.5)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=detail_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=loaded,
        errors=errors,
    )


def _op_d04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    srvs = _start_three_media_servers(ctx)
    _, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    played_servers: set[str] = set()
    resume_positions_us: list[int] = []
    errors = 0
    report_counts: dict[str, int] = {}

    trace: dict[str, Any] = {}
    try:
        configs = (
            ("emby", "str:str_emby_745833", "Enchron Sample Film", False),
            ("jellyfin", "str:str_jellyfin_8e03b3", "Enchron Sample Film", False),
            ("plex", "str:str_plex_f9624f", "Plex Sample Film 2025", True),
        )
        connected_configs: list[tuple[str, str, str]] = []
        for kind, tab_key, film_title, is_plex in configs:
            info = srvs[kind]
            ctx.tap(stringKey=tab_key, role="Button")
            ctx.replace_text(info["url"], stringKey="str:pico_server_address_placeholder", index=0)
            if is_plex:
                ctx.replace_text("mock-plex-token-001", stringKey="str:pico_x_plex_token", index=1)
            else:
                ctx.replace_text("enchron", stringKey="str:str_username_e3b89e", index=1)
                ctx.replace_text("enchron-test", stringKey="str:str_password_e7cf3e", index=2)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            ctx.await_ui_control(film_title)
            connected_configs.append((kind, tab_key, film_title))

        warm_per_server = max(1, warm_n // max(1, len(configs)))

        def _play_all_servers() -> None:
            nonlocal errors
            for kind, tab_key, film_title in connected_configs:
                ctx.tap(stringKey=tab_key, role="Button")
                ctx.await_ui_control(film_title)
                tapped_film = ctx.tap(label=film_title, index=0)
                if not tapped_film.get("success"):
                    errors += 1
                    continue
                if ctx.has_probe:
                    ctx.await_probe("mediaServers.hasDetailBundle", equals=True)
                for run_idx in range(1 + warm_per_server):
                    ctx.await_ui_control("str:pico_play")
                    r_play = ctx.tap(stringKey="str:pico_play")
                    if not r_play.get("success"):
                        errors += 1
                        continue
                    ctx.await_ui_control("str:str_resume_d640c7")
                    r_res = ctx.tap(stringKey="str:str_resume_d640c7")
                    if not r_res.get("success"):
                        errors += 1
                        continue
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        st_pb = ctx.await_new_playback_frames("", min_frames=1)
                        dt = (time.perf_counter() - t0) * 1000.0
                        pos_us = int((st_pb.get("playback") or {}).get("positionUs") or 0)
                        resume_positions_us.append(pos_us)
                        if abs(pos_us - 5_000_000) > 1_500_000:
                            errors += 1
                        ctx.await_new_playback_frames("", min_frames=30 if run_idx == 0 else 15)
                        if int((st_pb.get("playback") or {}).get("decodedVideoFrames") or 0) > 0:
                            played_servers.add(kind)
                    else:
                        ctx.await_ui_control("PlayerWindowRoot")
                        dt = (time.perf_counter() - t0) * 1000.0
                        ctx.hold_seconds(1.2, reason="media-server-progress-report")
                        played_servers.add(kind)
                    if run_idx == 0:
                        cold_ms.append(dt)
                    else:
                        warm_ms.append(dt)
                    ctx.close_playback_on_lane()

        _, trace = ctx.trace_around("OP-D04", 60, _play_all_servers)

        for kind, _, _, _ in configs:
            st_srv = ctx.verb("mock-service", {"provider": kind, "action": "state"})
            ctrl = dict(((st_srv.get("payload") or {}).get("state")) or {})
            reps = ctrl.get("playbackReports") or ctrl.get("timelineReports") or []
            report_counts[kind] = len(reps)
    finally:
        ctx.verb("mock-service", {"provider": "all", "action": "stop"})

    played_count = len(played_servers)
    if not ctx.has_probe and _trace_slice_count(trace, "enchron.codec.dequeueOutput") <= 0:
        played_count = 0

    floor_ms = compute_physical_floor_ms(
        "AC-F2",
        trace_payload=trace,
        n_rtt_min=1,
        rtt_ms=_measure_device_tcp_rtt_ms(ctx.serial),
        min_bytes=262_144,
        bandwidth_bps=80_000_000.0,
    )
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms or cold_ms,
        cold_ms=cold_ms if warm_ms else (),
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=played_count,
        errors=errors,
        contract_ceiling_ms=45_000.0,
        details={
            "serversPlayed": played_count,
            "serverTimelineReports": report_counts,
            "resumePositionsUs": resume_positions_us,
        },
    )


def _op_d05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ep1 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E01.mkv",
        "perf_d05/S01E01.mkv",
    )
    ep2 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E02.mkv",
        "perf_d05/S01E02.mkv",
    )
    ext_srt = ctx.stage_media("builtin:gen-ext-srt", "perf_d05/S01E01.en.srt")
    _, warm_n = ctx.scaled_cold_warm(entry)
    initial_snap = ctx.probe("snapshot")
    prior_end_behavior = str(
        (initial_snap.get("preferences") or {}).get("endBehavior")
        or (initial_snap.get("playback") or {}).get("endBehavior")
        or "REPLAY"
    )

    switch_ms: list[float] = []
    transitions = 0
    hard_violations: list[str] = []

    def _run() -> None:
        nonlocal transitions
        for _ in range(max(2, warm_n // 2)):
            ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})
            ctx.probe("setEndBehavior", {"behavior": "PLAY_NEXT"})
            ctx.probe("enqueueLocalQueue", {"paths": f"{ep1},{ep2}"})
            ctx.await_probe("playback.decodedVideoFrames", gt=0)
            ctx.probe("seek", {"targetUs": "2000000"})
            sub_res = ctx.probe("addExternalSubtitle", {"path": ext_srt, "format": "srt"})
            if (sub_res.get("commandResult") or {}).get("subtitleOutcome") != "PRODUCING":
                st_sub = ctx.poll_probe_until(
                    "playback.subtitleOutcome",
                    equals="PRODUCING",
                    budget_verb="perf-probe-wait",
                )
                if (st_sub.get("playback") or {}).get("subtitleOutcome") != "PRODUCING":
                    hard_violations.append("external-subtitle-not-producing")

            st_cur = ctx.probe("playbackProbe")
            dur_us = int((st_cur.get("playback") or {}).get("durationUs") or 10_000_000)
            before_f = int((st_cur.get("playback") or {}).get("decodedVideoFrames") or 0)
            ctx.probe("seek", {"targetUs": str(max(0, dur_us - 1_500_000))})
            st_d05 = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_f))
            if int((st_d05.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_f:
                hard_violations.append("pre-next-seek-wedged")

            t0 = time.perf_counter()
            ctx.probe("playNext")
            st_next = ctx.await_probe("playback.queueIndex", equals=1)
            switch_ms.append((time.perf_counter() - t0) * 1000.0)
            if int((st_next.get("playback") or {}).get("queueIndex", 0)) == 1:
                transitions += 1
            ctx.probe("stopPlayback")
            ctx.await_probe("playback.isActive", equals=False)

    try:
        ctx.probe("setEndBehavior", {"behavior": "PLAY_NEXT"})
        _, trace = ctx.trace_around("OP-D05", 8, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.probe("setEndBehavior", {"behavior": prior_end_behavior})
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=switch_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        extra_hard_violations=hard_violations,
    )


def _op_d06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_d06/sdr_30s.mp4",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    svc = ctx.verb("mock-service", {"provider": "emby", "action": "start", "recipe": "healthy"})
    info = svc.get("payload") or {}
    settle_ms = 500 if ctx.is_quick else 2000

    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        def _cycle(idx: int) -> float:
            t0 = time.perf_counter()
            ctx.probe(
                "connectMediaServer",
                {
                    "id": f"emby-cycle-{idx}",
                    "name": "EmbyCycle",
                    "kind": "EMBY",
                    "baseUrl": info["url"],
                    "username": "enchron",
                    "password": "enchron-test",
                },
            )
            ctx.tap(identifier="Tab_EMBY")
            ctx.probe("playLocal", {"path": clip})
            ctx.await_probe("playback.decodedVideoFrames", gt=0)
            ctx.probe("stopPlayback")
            ctx.await_probe("playback.isActive", equals=False)
            ctx.await_probe("activeVideoDecoders", equals=0)
            signed_out = ctx.tap(stringKey="str:str_sign_out_0b184b")
            if not signed_out.get("success"):
                ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
            return (time.perf_counter() - t0) * 1000.0

        effective_warmup = warmup_n if ctx.is_quick else max(5, warmup_n)
        for w in range(effective_warmup):
            _cycle(w)
            snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        def _measured() -> None:
            nonlocal completed, errors
            for m in range(measure_n):
                try:
                    dt = _cycle(effective_warmup + m)
                    round_ms.append(dt)
                    completed += 1
                except Exception:
                    errors += 1
                snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        _, trace = ctx.trace_around("OP-D06", 8, _measured)
    finally:
        ctx.verb("mock-service", {"provider": "emby", "action": "stop"})

    return _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=effective_warmup,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_e01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e01/sdr_120s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    preemptions = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e01")
        if ctx.has_probe and not ctx.is_quick:
            ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
            ctx.probe("play")
            ctx.probe("openMenu", {"route": "NONE"})
            ctx.hold_seconds(0.25, reason="controls-initial-mount-settle")
            ctx.probe("summonControls")
            ctx.hold_seconds(8.9, reason="controls-auto-hide-8s-timer")
            if ctx.probe("playbackProbe").get("playback", {}).get("controlsVisible") is True:
                hard_violations.append("controls-did-not-auto-hide-after-8s")
            ctx.probe("summonControls")
            ctx.probe("openMenu", {"route": "ROOT"})
            ctx.hold_seconds(8.8, reason="controls-pinned-submenu-8s-timer")
            if ctx.probe("playbackProbe").get("playback", {}).get("controlsVisible") is False:
                hard_violations.append("controls-hid-while-submenu-pinned")
            ctx.probe("openMenu", {"route": "NONE"})

        def _run() -> None:
            nonlocal preemptions, errors
            if ctx.has_probe:
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                ctx.verb("camera", {"action": "move", "yaw": 25.0, "pitch": 10.0})
                ctx.verb("camera", {"action": "reset"})
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")

            if ctx.has_probe:
                ctx.probe("summonControls")
                ctx.tap(label="sdr_120s.mp4")
                ctx.probe("openMenu", {"route": "NONE"})

            for _ in range(rounds):
                for action_kind in ("summon", "mediaInfo", "timeline", "hide"):
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        if action_kind == "summon":
                            ctx.probe("summonControls")
                            step_ok = True
                        elif action_kind == "mediaInfo":
                            ctx.probe("openMenu", {"route": "ROOT"})
                            step_ok = True
                        elif action_kind == "timeline":
                            ctx.probe("togglePrecisionTimeline")
                            step_ok = True
                        else:
                            ctx.probe("hideControls")
                            step_ok = True
                    else:
                        step_ok = bool(ctx.tap(identifier="PlayerWindowRoot").get("success"))
                    latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                    if step_ok:
                        preemptions += 1
                    else:
                        errors += 1

        _, trace = ctx.trace_around("OP-E01", 6, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("camera", {"action": "reset"})
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    rec = _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=preemptions,
        errors=errors,
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_e02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e02/sdr_120s.mp4",
    )
    samples_ms: list[float] = []
    rates_verified = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e02")

        def _run() -> None:
            nonlocal rates_verified, errors
            t_p = time.perf_counter()
            if ctx.has_probe:
                ctx.probe("playPause")
                ctx.probe("playPause")
                pp_ok = True
            else:
                r1 = ctx.tap(identifier="PlaybackPlayPauseButton")
                r2 = ctx.tap(identifier="PlaybackPlayPauseButton")
                pp_ok = bool(r1.get("success") and r2.get("success"))
            samples_ms.append((time.perf_counter() - t_p) * 1000.0)
            if not pp_ok:
                errors += 1

            for skip_key in ("str:str_forward_f1c65e", "str:str_back_76900f"):
                before_sk_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0) if ctx.has_probe else 0
                r_sk = ctx.tap(stringKey=skip_key)
                t_s = time.perf_counter()
                if ctx.has_probe:
                    if not r_sk.get("success"):
                        errors += 1
                    else:
                        st_sk = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_sk_f))
                        if int((st_sk.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_sk_f:
                            errors += 1
                samples_ms.append((time.perf_counter() - t_s) * 1000.0)
                if not ctx.has_probe:
                    if r_sk.get("success"):
                        rates_verified += 1
                    else:
                        errors += 1

            if ctx.has_probe:
                for rate in (0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0):
                    before_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
                    t_r = time.perf_counter()
                    st = ctx.probe("setRate", {"rate": str(rate)})
                    samples_ms.append((time.perf_counter() - t_r) * 1000.0)
                    actual = float((st.get("playback") or {}).get("playbackRate") or 0.0)
                    if abs(actual - rate) <= 0.05:
                        rates_verified += 1
                    st_rf = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_f))
                    if int((st_rf.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_f:
                        errors += 1
                        break
                    av = oracles.evaluate_audio_pcm(ctx.probe("playbackProbe"))
                    if av.metrics.get("avDriftMs") is not None and float(av.metrics["avDriftMs"]) > 90.0 and rate == 1.0:
                        hard_violations.append(f"av-drift-at-1x: {av.metrics['avDriftMs']}ms")
                ctx.probe("setRate", {"rate": "1.0"})
            else:
                t_m = time.perf_counter()
                r_menu = ctx.tap(identifier="PlaybackMenuButton")
                r_spd = ctx.tap(stringKey="str:str_playback_speed_4b2f5d")
                samples_ms.append((time.perf_counter() - t_m) * 1000.0)
                if r_menu.get("success") and r_spd.get("success"):
                    rates_verified += 1
                else:
                    errors += 1

        _, trace = ctx.trace_around("OP-E02", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.codec.dequeueOutput") <= 0:
        rates_verified = 0

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=rates_verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_e03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e03/sdr_120s.mp4",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    single_latencies: list[float] = []
    burst_latencies: list[float] = []
    epoch_delta = 0
    residual_inflight = 0
    scrub_taps_ok = 0
    errors = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e03")
        start_epoch = int(ctx.probe("playbackProbe").get("playback", {}).get("epoch") or 0) if ctx.has_probe else 0

        if ctx.has_probe:
            for single_s in (20, 60, 35):
                f0 = int(ctx.probe("playbackProbe").get("playback", {}).get("decodedVideoFrames", 0))
                t0 = time.perf_counter()
                ctx.probe("seek", {"targetUs": str(single_s * 1_000_000)})
                st_single = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(f0))
                single_latencies.append((time.perf_counter() - t0) * 1000.0)
                if int((st_single.get("playback") or {}).get("decodedVideoFrames") or 0) <= f0:
                    errors += 1
                    break

        targets_s = (18, 4, 95, 12, 110, 2, 84, 7, 105, 25, 73, 9, 114, 31, 60)

        def _run() -> None:
            nonlocal epoch_delta, residual_inflight, scrub_taps_ok, errors
            for _ in range(rounds):
                for sec in targets_s:
                    t0 = time.perf_counter()
                    if ctx.has_probe:
                        ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    else:
                        r_sc = ctx.tap(identifier="PlaybackScrubSlider")
                        if r_sc.get("success"):
                            scrub_taps_ok += 1
                        else:
                            errors += 1
                    burst_latencies.append((time.perf_counter() - t0) * 1000.0)
            if ctx.has_probe:
                st_end = ctx.poll_probe_until("inflightSeekGeneration", equals=0)
                residual_inflight = int(st_end.get("inflightSeekGeneration") or 0)
                end_epoch = int((st_end.get("playback") or {}).get("epoch") or 0)
                epoch_delta = max(0, end_epoch - start_epoch)

        _, trace = ctx.trace_around("OP-E03", 10, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe:
        epoch_delta = _trace_slice_count(trace, "enchron.codec.flush") if scrub_taps_ok > 0 else 0

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    single_p50 = _percentile(single_latencies, 0.50) if single_latencies else _percentile(burst_latencies, 0.50)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=burst_latencies,
        single_p50_ms=single_p50,
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=epoch_delta,
        errors=errors,
        residual_inflight=residual_inflight,
        details={"epochDelta": epoch_delta, "singleSeekP50Ms": single_p50},
    )


def _op_e04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_e04/sdr_120s.mp4",
    )
    samples_ms: list[float] = []
    verified = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e04")

        def _run() -> None:
            nonlocal verified, errors
            if ctx.has_probe:
                ctx.probe("hideControls")
                t0 = time.perf_counter()
                ctx.probe("surfaceGesture", {"action": "doubletap"})
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                ctx.probe("surfaceGesture", {"action": "doubletap"})
                ctx.await_probe("playback.status", equals="RUNNING")
                ctx.probe("hideControls")
                verified += 1

                t1 = time.perf_counter()
                hold_res = ctx.probe("surfaceGesture", {"action": "hold", "holdMs": "1200", "release": "true"})
                hold_total_ms = (time.perf_counter() - t1) * 1000.0
                samples_ms.append(max(0.0, hold_total_ms - 1200.0))
                cmd_r = hold_res.get("commandResult") or {}
                if cmd_r.get("phaseDuringHold") == "HOLDING" and float(cmd_r.get("rateDuringHold") or 0.0) >= 1.9:
                    verified += 1
                else:
                    hard_violations.append(f"hold-gesture-failed: {cmd_r}")

                for dx in ("360", "-240"):
                    t2 = time.perf_counter()
                    drag_res = ctx.probe("surfaceGesture", {"action": "drag", "dx": dx, "release": "true"})
                    samples_ms.append((time.perf_counter() - t2) * 1000.0)
                    if float((drag_res.get("commandResult") or {}).get("previewOffsetSeconds") or 0.0) != 0.0:
                        verified += 1
                ctx.probe("surfaceGesture", {"action": "cancel"})
            else:
                for _ in range(2):
                    t0 = time.perf_counter()
                    r_dt = ctx.double_tap(identifier="PlayerWindowRoot")
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if r_dt.get("success"):
                        verified += 1
                    else:
                        errors += 1

        _, trace = ctx.trace_around("OP-E04", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_e05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_e05/sdr_30s.mp4",
    )
    step_count = 4 if ctx.is_quick else 10
    fwd_ms: list[float] = []
    bwd_ms: list[float] = []
    steps_done = 0
    errors = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-e05")
        if ctx.has_probe:
            before_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
            ctx.probe("seek", {"targetUs": "10000000"})
            st_e05 = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_f))
            if int((st_e05.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_f:
                errors += 1
            ctx.probe("pause")
            ctx.probe("togglePrecisionTimeline")
        else:
            ctx.tap(identifier="PlaybackPlayPauseButton")
            ctx.double_tap(identifier="PlaybackScrubSlider")

        def _run() -> None:
            nonlocal steps_done, errors
            for _ in range(step_count):
                t0 = time.perf_counter()
                if ctx.has_probe:
                    r_step = ctx.probe("stepFrames", {"delta": "1"})
                    ok = bool((r_step.get("commandResult") or {}).get("ok"))
                else:
                    r_tap = ctx.tap(identifier="StepForwardFrameButton")
                    ok = bool(r_tap.get("success"))
                fwd_ms.append((time.perf_counter() - t0) * 1000.0)
                if ok:
                    steps_done += 1
                else:
                    errors += 1

            for _ in range(step_count):
                t1 = time.perf_counter()
                if ctx.has_probe:
                    r_step = ctx.probe("stepFrames", {"delta": "-1"})
                    ok = bool((r_step.get("commandResult") or {}).get("ok"))
                else:
                    r_tap = ctx.tap(identifier="StepBackFrameButton")
                    ok = bool(r_tap.get("success"))
                bwd_ms.append((time.perf_counter() - t1) * 1000.0)
                if ok:
                    steps_done += 1
                else:
                    errors += 1

            if ctx.has_probe:
                ctx.probe("togglePrecisionTimeline")
            else:
                ctx.tap(stringKey="str:str_close_timeline_6f23a7")

        _, trace = ctx.trace_around("OP-E05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.codec.dequeueOutput") <= 0:
        steps_done = 0

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace, d_gop=4)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=[*fwd_ms, *bwd_ms],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=steps_done,
        errors=errors,
        details={
            "forwardStepMedianMs": round(statistics.median(fwd_ms), 3) if fwd_ms else 0.0,
            "backwardStepMedianMs": round(statistics.median(bwd_ms), 3) if bwd_ms else 0.0,
        },
    )


def _op_e06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ep1 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E01.mkv",
        "perf_e06/S01E01.mkv",
    )
    ep2 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/EpisodeSeries/S01E02.mkv",
        "perf_e06/S01E02.mkv",
    )
    audio_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/audio-only-aac-stereo-181s.m4a",
        "perf_e06/audio_only.m4a",
    )
    samples_ms: list[float] = []
    audio_samples = 0

    try:
        def _run() -> None:
            nonlocal audio_samples
            ctx.probe("setEndBehavior", {"behavior": "REPLAY"})
            ctx.probe("enqueueLocalQueue", {"paths": f"{ep1},{ep2}"})
            ctx.await_probe("playback.decodedVideoFrames", gt=0)

            t0 = time.perf_counter()
            ctx.probe("playNext")
            ctx.await_probe("playback.queueIndex", equals=1)
            samples_ms.append((time.perf_counter() - t0) * 1000.0)

            t1 = time.perf_counter()
            ctx.probe("replay")
            samples_ms.append((time.perf_counter() - t1) * 1000.0)
            ctx.probe("stopPlayback")

            t2 = time.perf_counter()
            ctx.probe("playLocal", {"path": audio_clip})
            ctx.await_probe("audioMeter.audible", equals=True)
            samples_ms.append((time.perf_counter() - t2) * 1000.0)
            min_pcm_samples = 96_000 if ctx.is_quick else 240_000
            st_a2 = ctx.await_probe("audioMeter.totalSamplesWritten", gte=float(min_pcm_samples))
            audio_samples = int((st_a2.get("audioMeter") or {}).get("totalSamplesWritten") or 0)

        _, trace = ctx.trace_around("OP-E06", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=audio_samples,
        details={"audioSamplesWritten": audio_samples},
    )


def _op_e07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    local_mp4 = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_e07/local_1080p.mp4",
    )
    local_mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_e07/local_ass.mkv",
    )
    bluray_iso = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_e07/Sintel-Editions.iso",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    svc = ctx.verb("mock-service", {"provider": "webdav", "action": "start", "recipe": "healthy"})
    dav_url = f"{(svc.get('payload') or {}).get('url', '')}/"
    if ctx.has_probe and dav_url:
        ctx.probe(
            "addWebDavSource",
            {
                "id": "dav-e07",
                "name": "dav-e07",
                "baseUrl": dav_url,
                "user": "enchron",
                "pass": "enchron-test",
            },
        )
    settle_ms = 500 if ctx.is_quick else 2000

    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        def _one_open_close(idx: int) -> float:
            mode = idx % 4
            t0 = time.perf_counter()
            if ctx.has_probe:
                if mode == 0:
                    ctx.probe("playLocal", {"path": local_mp4})
                elif mode == 1:
                    ctx.probe("playLocal", {"path": local_mkv})
                elif mode == 2 and dav_url:
                    ctx.probe("playSourceFile", {"sourceId": "dav-e07", "path": "/sample.mp4"})
                else:
                    ctx.probe("playBluRay", {"path": bluray_iso})
                ctx.await_probe("playback.decodedVideoFrames", gte=60)
                dt = (time.perf_counter() - t0) * 1000.0
                ctx.close_playback_on_lane()
                st_dec = ctx.poll_probe_until("activeVideoDecoders", equals=0)
                if int(st_dec.get("activeVideoDecoders", 1)) != 0:
                    raise RuntimeError(f"activeVideoDecoders leaked: {st_dec.get('activeVideoDecoders')}")
            else:
                ctx.open_clip_on_lane(local_mp4 if mode % 2 == 0 else local_mkv, source_id="local-e07")
                ctx.hold_seconds(2.0, reason="device-playback-decode-window")
                dt = (time.perf_counter() - t0) * 1000.0
                ctx.close_playback_on_lane()
            return dt

        effective_warmup = warmup_n if ctx.is_quick else max(8, warmup_n)
        for w in range(effective_warmup):
            _one_open_close(w)
            snapshots.append(ctx.resource_snapshot(settle_ms=1500))

        def _measured() -> None:
            nonlocal completed, errors
            for m in range(measure_n):
                try:
                    dt = _one_open_close(effective_warmup + m)
                    round_ms.append(dt)
                    completed += 1
                except Exception:
                    errors += 1
                snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        _, trace = ctx.trace_around("OP-E07", 10, _measured)
    finally:
        ctx.close_playback_on_lane()
        ctx.verb("mock-service", {"provider": "webdav", "action": "stop"})

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.codec.dequeueOutput") <= 0:
        completed = 0

    return _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=effective_warmup,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_f01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    matrix_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-audio-codec-matrix-15s.mkv",
        "perf_f01/audio_matrix.mkv",
    )
    dup_clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-duplicate-label-audio-30s.mkv",
        "perf_f01/dup_audio.mkv",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    latencies_ms: list[float] = []
    switches = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(matrix_clip, source_id="local-f01")
        stream_indices: list[int] = []
        if ctx.has_probe:
            tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("audioTracks") or [])
            stream_indices = [int(t["index"]) for t in tracks if isinstance(t, dict) and "index" in t]

        def _run() -> None:
            nonlocal switches, errors
            if ctx.has_probe and len(stream_indices) >= 2:
                for _ in range(min(2, rounds)):
                    for idx in range(10):
                        target_idx = stream_indices[idx % len(stream_indices)]
                        t0 = time.perf_counter()
                        st = ctx.probe("selectAudio", {"streamIndex": str(target_idx)})
                        latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                        if int((st.get("playback") or {}).get("selectedAudioStreamIndex", -1)) == target_idx:
                            switches += 1

                ctx.probe("playLocal", {"path": dup_clip})
                ctx.await_probe("playback.decodedVideoFrames", gt=0)
                dup_tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("audioTracks") or [])
                for t_obj in dup_tracks:
                    idx = int(t_obj["index"])
                    t1 = time.perf_counter()
                    st_d = ctx.probe("selectAudio", {"streamIndex": str(idx)})
                    latencies_ms.append((time.perf_counter() - t1) * 1000.0)
                    if int((st_d.get("playback") or {}).get("selectedAudioStreamIndex", -1)) == idx:
                        switches += 1
            else:
                t0 = time.perf_counter()
                r_m = ctx.tap(identifier="PlaybackMenuButton")
                r_a = ctx.tap(stringKey="str:str_audio_track_f3161d")
                latencies_ms.append((time.perf_counter() - t0) * 1000.0)
                if r_m.get("success") and r_a.get("success"):
                    switches += 1
                else:
                    errors += 1

        _, trace = ctx.trace_around("OP-F01", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.ffmpeg.audioDecode") <= 0:
        switches = 0

    flush_entry = (trace.get("enchronSlicesByName") or {}).get("enchron.codec.flush")
    if isinstance(flush_entry, dict) and int(flush_entry.get("count") or 0) > 2:
        hard_violations.append(f"audio-switch-flushed-video-decoder: count={flush_entry.get('count')}")

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    rec = _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=latencies_ms,
        single_p50_ms=_percentile(latencies_ms[:3], 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=switches,
        errors=errors,
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_f02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    video_only = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-video-only-15s.mp4",
        "perf_f02/video_only.mp4",
    )
    normal = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_f02/normal.mp4",
    )
    _, warm_n = ctx.scaled_cold_warm(entry)
    open_ms: list[float] = []
    frames_delta = 0

    try:
        def _run() -> None:
            nonlocal frames_delta
            for idx in range(max(2, warm_n)):
                clip = video_only if idx % 2 == 0 else normal
                t0 = time.perf_counter()
                ctx.probe("playLocal", {"path": clip})
                ctx.await_probe("playback.decodedVideoFrames", gt=0)
                open_ms.append((time.perf_counter() - t0) * 1000.0)
                st = ctx.await_probe("playback.decodedVideoFrames", gte=20)
                frames_delta += int((st.get("playback") or {}).get("decodedVideoFrames") or 0)
                ctx.probe("stopPlayback")
                ctx.await_probe("playback.isActive", equals=False)

        _, trace = ctx.trace_around("OP-F02", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=frames_delta,
    )


def _op_f03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.mkv",
        "perf_sidecar/sdr-bframe-aggregate-30s.mkv",
    )
    srt = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.zh-CN.srt",
        "perf_sidecar/sdr-bframe-aggregate-30s.zh-CN.srt",
    )
    samples_ms: list[float] = []
    producing_hits = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        if ctx.has_probe:
            ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})
        ctx.open_clip_on_lane(mkv, source_id="local-f03")
        if ctx.has_probe:
            init_sub = int((ctx.probe("playbackProbe").get("playback") or {}).get("selectedSubtitleStreamIndex", -1))
            if init_sub != -1:
                hard_violations.append(f"clean-state-subtitle-not-off: {init_sub}")

        def _run() -> None:
            nonlocal producing_hits, errors
            if ctx.has_probe:
                sub_tracks = list((ctx.probe("playbackProbe").get("playback") or {}).get("subtitleTracks") or [])
                if sub_tracks:
                    idx0 = int(sub_tracks[0]["index"])
                    t0 = time.perf_counter()
                    r0 = ctx.probe("selectSubtitle", {"streamIndex": str(idx0)})
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if (r0.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                        producing_hits += 1
                    else:
                        st_s0 = ctx.poll_probe_until("playback.subtitleOutcome", equals="PRODUCING")
                        if (st_s0.get("playback") or {}).get("subtitleOutcome") == "PRODUCING":
                            producing_hits += 1

                t1 = time.perf_counter()
                r_ext = ctx.probe("addExternalSubtitle", {"path": srt, "format": "srt"})
                samples_ms.append((time.perf_counter() - t1) * 1000.0)
                if (r_ext.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                    producing_hits += 1
                else:
                    st_s1 = ctx.poll_probe_until("playback.subtitleOutcome", equals="PRODUCING")
                    if (st_s1.get("playback") or {}).get("subtitleOutcome") == "PRODUCING":
                        producing_hits += 1

                t2 = time.perf_counter()
                ctx.probe("selectSubtitle", {"streamIndex": "-1"})
                samples_ms.append((time.perf_counter() - t2) * 1000.0)
            else:
                t0 = time.perf_counter()
                r_m = ctx.tap(identifier="PlaybackMenuButton")
                r_s = ctx.tap(stringKey="str:str_subtitles_0ee695")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                if not (r_m.get("success") and r_s.get("success")):
                    errors += 1

        _, trace = ctx.trace_around("OP-F03", 6, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe:
        producing_hits = _trace_slice_count(trace, "enchron.sub.textureUpload", "enchron.sub.assRender") if errors == 0 else 0

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=producing_hits,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_f04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ass_4k = ctx.stage_media(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        "perf_f04/eighty_six_4k_ass.mkv",
    )
    styled_ass = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-aggregate-30s.styled.ass",
        "perf_f04/styled.ass",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    seek_ms: list[float] = []
    change_delta = 0
    font_count = 0
    errors = 0

    try:
        ctx.open_clip_on_lane(ass_4k, source_id="local-f04")
        if ctx.has_probe:
            pb = ctx.probe("playbackProbe").get("playback") or {}
            font_count = int(pb.get("fontAttachmentCount") or 0)
            sub_tracks = list(pb.get("subtitleTracks") or [])
            if sub_tracks:
                ctx.probe("selectSubtitle", {"streamIndex": str(sub_tracks[0]["index"])})
            else:
                ctx.probe("addExternalSubtitle", {"path": styled_ass, "format": "ass"})
            ctx.await_probe("playback.subtitleOutcome", equals="PRODUCING")
            ctx.probe("hideControls")
            c0 = int((ctx.probe("playbackProbe").get("playback") or {}).get("activeSubtitleChangeId") or 0)
        else:
            c0 = 0
            ctx.tap(identifier="PlaybackMenuButton")
            ctx.tap(stringKey="str:str_subtitles_0ee695")

        single_seeks_ms: list[float] = []

        def _seek_and_settle(sec: int) -> tuple[float, bool]:
            ep0 = int((ctx.probe("playbackProbe").get("playback") or {}).get("epoch") or 0)
            t0 = time.perf_counter()
            ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
            latest: dict[str, Any] = {}

            def _check_settled() -> dict[str, Any] | None:
                p = ctx.probe("playbackProbe")
                latest.clear()
                latest.update(p)
                pb_now = p.get("playback") or {}
                if int(pb_now.get("epoch") or 0) > ep0 and not bool(pb_now.get("isSeekInProgress")):
                    return p
                return None

            try:
                ctx.wait_condition(
                    "perf-settle-check",
                    _check_settled,
                    lambda: [dict(latest)] if latest else [],
                    poll_seconds=0.025,
                )
                return (time.perf_counter() - t0) * 1000.0, True
            except Exception:
                return (time.perf_counter() - t0) * 1000.0, False

        def _run() -> None:
            nonlocal change_delta, errors
            last_cid = c0
            if ctx.has_probe:
                for ref_sec in (18, 42, 70):
                    dt_r, ok_r = _seek_and_settle(ref_sec)
                    if ok_r:
                        single_seeks_ms.append(dt_r)
                    ctx.hold_seconds(0.15, reason="ass-reference-cue-beat")
                    cur_cid = int((ctx.probe("playbackProbe").get("playback") or {}).get("activeSubtitleChangeId") or 0)
                    if cur_cid > 0 and cur_cid != last_cid:
                        change_delta += 1
                        last_cid = cur_cid

            targets_s = (5, 21, 26, 29, 34, 38, 483, 761)
            for _ in range(min(2, rounds)):
                for sec in targets_s:
                    if ctx.has_probe:
                        dt_s, ok_s = _seek_and_settle(sec)
                        seek_ms.append(dt_s)
                        if not ok_s:
                            errors += 1
                            break
                        ctx.hold_seconds(0.14, reason="ass-cue-evaluation-beat")
                        cur_cid = int((ctx.probe("playbackProbe").get("playback") or {}).get("activeSubtitleChangeId") or 0)
                        if cur_cid > 0 and cur_cid != last_cid:
                            change_delta += 1
                            last_cid = cur_cid
                    else:
                        t0 = time.perf_counter()
                        r_sc = ctx.tap(identifier="PlaybackScrubSlider")
                        seek_ms.append((time.perf_counter() - t0) * 1000.0)
                        if not r_sc.get("success"):
                            errors += 1

        _, trace = ctx.trace_around("OP-F04", 12, _run)
    finally:
        ctx.close_playback_on_lane()

    if ctx.has_probe and change_delta == 0:
        change_delta = _trace_slice_count(trace, "enchron.sub.assRender", "enchron.sub.textureUpload")
    elif not ctx.has_probe:
        change_delta = _trace_slice_count(trace, "enchron.sub.assRender", "enchron.sub.textureUpload")

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace, d_gop=12)
    ref_p50 = _percentile(single_seeks_ms, 0.50) if single_seeks_ms else _percentile(seek_ms, 0.50)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=seek_ms,
        single_p50_ms=ref_p50,
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=change_delta,
        errors=errors,
        details={"fontAttachmentCount": font_count, "subtitleChangeIdDelta": change_delta},
    )


def _op_f05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    iso_path = ctx.stage_media(
        "testmedia:Samples/DiscImages/Sintel-Editions/Sintel-Editions.iso",
        "perf_f05/Sintel-Editions.iso",
    )
    fallback_mkv = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_f05/multiaudio_subtitles.mkv",
    )
    samples_ms: list[float] = []
    bitmap_producing = 0
    errors = 0

    try:
        bd_bmp: dict[str, Any] | None = None
        bmp: dict[str, Any] | None = None
        if ctx.has_probe:
            ctx.probe("playBluRay", {"path": iso_path})
            st_bd = ctx.await_probe("playback.decodedVideoFrames", gt=0)
            bd_subs = list((st_bd.get("playback") or {}).get("subtitleTracks") or [])
            bd_bmp = next((t for t in bd_subs if t.get("bitmap") is True), None)
            if bd_bmp is not None:
                ctx.probe("selectSubtitle", {"streamIndex": str(bd_bmp["index"])})
            ctx.probe("playLocal", {"path": fallback_mkv})
            st = ctx.await_probe("playback.decodedVideoFrames", gt=0)
            ctx.probe("hideControls")
            sub_tracks = list((st.get("playback") or {}).get("subtitleTracks") or [])
            bmp = next((t for t in sub_tracks if t.get("bitmap") is True), None)
        else:
            ctx.open_clip_on_lane(iso_path, source_id="local-f05")

        def _run() -> None:
            nonlocal bitmap_producing, errors
            if ctx.has_probe:
                if bmp is None:
                    return
                t0 = time.perf_counter()
                r_s = ctx.probe("selectSubtitle", {"streamIndex": str(bmp["index"])})
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                if (r_s.get("commandResult") or {}).get("subtitleOutcome") == "PRODUCING":
                    bitmap_producing += 1
                else:
                    st_sub = ctx.poll_probe_until("playback.subtitleOutcome", equals="PRODUCING")
                    if (st_sub.get("playback") or {}).get("subtitleOutcome") == "PRODUCING":
                        bitmap_producing += 1
                for sec in (4, 12, 20):
                    before_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
                    ts = time.perf_counter()
                    ctx.probe("seek", {"targetUs": str(sec * 1_000_000)})
                    st_f05 = ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(before_f))
                    samples_ms.append((time.perf_counter() - ts) * 1000.0)
                    ctx.hold_seconds(0.14, reason="bitmap-cue-evaluation-beat")
                    pb_cur = (ctx.probe("playbackProbe").get("playback") or {})
                    if pb_cur.get("subtitleOutcome") == "PRODUCING":
                        bitmap_producing += 1
                    if int((st_f05.get("playback") or {}).get("decodedVideoFrames") or 0) <= before_f:
                        errors += 1
                        break
            else:
                t0 = time.perf_counter()
                r_m = ctx.tap(identifier="PlaybackMenuButton")
                r_sub = ctx.tap(stringKey="str:str_subtitles_0ee695")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                if not (r_m.get("success") and r_sub.get("success")):
                    errors += 1

        _, trace = ctx.trace_around("OP-F05", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe:
        bitmap_producing = _trace_slice_count(trace, "enchron.sub.textureUpload") if errors == 0 else 0

    floor_ms = compute_physical_floor_ms("AC-F3", trace_payload=trace, d_gop=12)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=bitmap_producing,
        errors=errors,
    )


def _op_f06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-subtitles-30s.mkv",
        "perf_f06/multiaudio_subtitles.mkv",
    )
    rounds = ctx.scaled_burst_rounds(entry)
    step_latencies: list[float] = []
    preserved_rounds = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip, source_id="local-f06")
        wanted_audio = -1
        wanted_sub = -1
        if ctx.has_probe:
            pb = ctx.probe("playbackProbe").get("playback") or {}
            a_tracks = list(pb.get("audioTracks") or [])
            s_tracks = list(pb.get("subtitleTracks") or [])
            if len(a_tracks) >= 2:
                wanted_audio = int(a_tracks[1]["index"])
                ctx.probe("selectAudio", {"streamIndex": str(wanted_audio)})
            elif a_tracks:
                wanted_audio = int(a_tracks[0]["index"])
            if s_tracks:
                wanted_sub = int(s_tracks[0]["index"])
                ctx.probe("selectSubtitle", {"streamIndex": str(wanted_sub)})

        seek_latencies_ms: list[float] = []

        def _run() -> None:
            nonlocal preserved_rounds, errors
            chain_rounds = 1 if ctx.is_quick else max(3, min(3, rounds))
            for _ in range(chain_rounds):
                if ctx.has_probe:
                    for verb_name, v_args, wait_field, wait_val in (
                        ("seek", {"targetUs": "5000000"}, "seek", None),
                        ("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"}, "playback.surfaceOwner", "STAGE"),
                        ("seek", {"targetUs": "15000000"}, "seek", None),
                        ("exitImmersive", {}, "playback.surfaceOwner", "WINDOW"),
                        ("setPictureFormat", {"projection": "VR180", "packing": "MONO"}, "playback.presentation", "PORTAL"),
                        ("enterImmersive", {}, "playback.surfaceOwner", "STAGE"),
                        ("exitImmersive", {}, "playback.surfaceOwner", "WINDOW"),
                        ("restoreAutomaticFormat", {}, "playback.presentation", "WINDOW"),
                        ("seek", {"targetUs": "10000000"}, "seek", None),
                    ):
                        if wait_field == "playback.surfaceOwner":
                            t_step = time.perf_counter()
                            ctx.probe(verb_name, v_args)
                            ctx.await_settled_presentation(owner=str(wait_val))
                            step_latencies.append((time.perf_counter() - t_step) * 1000.0)
                        elif wait_field == "seek":
                            b_f = int((ctx.probe("playbackProbe").get("playback") or {}).get("decodedVideoFrames") or 0)
                            t_sk = time.perf_counter()
                            ctx.probe(verb_name, v_args)
                            ctx.poll_probe_until("playback.decodedVideoFrames", gt=float(b_f))
                            seek_latencies_ms.append((time.perf_counter() - t_sk) * 1000.0)
                        elif wait_field is not None:
                            ctx.probe(verb_name, v_args)
                            ctx.await_probe(wait_field, equals=wait_val)
                        else:
                            ctx.probe(verb_name, v_args)

                    end_pb = ctx.probe("playbackProbe").get("playback") or {}
                    a_ok = wanted_audio < 0 or int(end_pb.get("selectedAudioStreamIndex", -1)) == wanted_audio
                    s_ok = wanted_sub < 0 or (
                        int(end_pb.get("selectedSubtitleStreamIndex", -1)) == wanted_sub
                        and end_pb.get("subtitleOutcome") == "PRODUCING"
                    )
                    if a_ok and s_ok:
                        preserved_rounds += 1
                    else:
                        hard_violations.append(
                            f"tracks-reset-during-chain: audio={end_pb.get('selectedAudioStreamIndex')} sub={end_pb.get('selectedSubtitleStreamIndex')} outcome={end_pb.get('subtitleOutcome')}"
                        )
                else:
                    round_ok = True
                    t_enter = time.perf_counter()
                    r_dock = ctx.tap(stringKey="str:str_dock_49c1e2")
                    r_tid = ctx.tap(stringKey="str:str_tidal_f8251b")
                    if r_dock.get("success") and r_tid.get("success"):
                        ctx.await_ui_control("str:str_return_to_window_ac5e7e")
                        step_latencies.append((time.perf_counter() - t_enter) * 1000.0)
                    else:
                        round_ok = False
                    t_exit = time.perf_counter()
                    r_ret = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                    if r_ret.get("success"):
                        ctx.await_ui_control("PlayerWindowRoot")
                        step_latencies.append((time.perf_counter() - t_exit) * 1000.0)
                    else:
                        round_ok = False
                    if round_ok:
                        preserved_rounds += 1
                    else:
                        errors += 1

        _, trace = ctx.trace_around("OP-F06", 20, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.container.transition", "enchron.codec.setSurface") <= 0:
        preserved_rounds = 0

    floor_ms = compute_physical_floor_ms(
        "AC-F1",
        trace_payload=trace,
        os_ipc_ms=420.0,
        design_animation_ms=880.0,
    )
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=step_latencies,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=preserved_rounds,
        errors=errors,
        extra_hard_violations=hard_violations,
        details={"seekMedianMs": round(statistics.median(seek_latencies_ms), 3) if seek_latencies_ms else 0.0},
    )


def _op_g01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    aspect_clips = [
        ctx.stage_media("testmedia:aspects/qr_9x16.mp4", "perf_g01/qr_9x16.mp4"),
        ctx.stage_media("testmedia:aspects/qr_16x9.mp4", "perf_g01/qr_16x9.mp4"),
        ctx.stage_media("testmedia:aspects/qr_21x9.mp4", "perf_g01/qr_21x9.mp4"),
    ]
    sbs_clip = ctx.stage_media("testmedia:Samples/Spatial/Stereo180/180_3D.mp4", "perf_g01/180_3D.mp4")
    samples_ms: list[float] = []
    mutations = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        def _run() -> None:
            nonlocal mutations, errors
            for a_clip in aspect_clips:
                ctx.open_clip_on_lane(a_clip, source_id="local-g01")
                mutations += 1
                ctx.close_playback_on_lane()

            ctx.open_clip_on_lane(sbs_clip, source_id="local-g01")
            combos = (
                ("VR180", "SIDE_BY_SIDE", "180", "PORTAL"),
                ("PANO360", "MONO", "360", "PORTAL"),
                ("VR180", "TOP_BOTTOM", "220", "PORTAL"),
                ("RECTANGULAR", "MONO", "90", "WINDOW"),
            )
            for proj, pack, fov, expected_pres in combos:
                t0 = time.perf_counter()
                if ctx.has_probe:
                    st = ctx.probe("setPictureFormat", {"projection": proj, "packing": pack, "fov": fov})
                    ctx.await_probe("playback.presentation", equals=expected_pres)
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if int(st.get("activeVideoDecoders") or 1) > 1:
                        hard_violations.append("format-switch-allocated-duplicate-decoder")
                    mutations += 1
                else:
                    r_fmt = ctx.tap(identifier="PlaybackVideoFormatButton")
                    samples_ms.append((time.perf_counter() - t0) * 1000.0)
                    if r_fmt.get("success"):
                        mutations += 1
                    else:
                        errors += 1

            if ctx.has_probe:
                t_r = time.perf_counter()
                st_r = ctx.probe("restoreAutomaticFormat")
                samples_ms.append((time.perf_counter() - t_r) * 1000.0)
                if (st_r.get("playback") or {}).get("formatProvenance") == "source":
                    mutations += 1

        _, trace = ctx.trace_around("OP-G01", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=mutations,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_g02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    specs = [
        (
            "testmedia:Samples/Spatial/Stereo180/Apple-Streaming-Examples/APMP-180-example.mp4",
            "perf_g02/apmp180.mp4",
            "PORTAL",
        ),
        (
            "testmedia:Samples/Spatial/Panorama/Apple-Streaming-Examples/APMP-360-example.mp4",
            "perf_g02/apmp360.mp4",
            "PORTAL",
        ),
        (
            "testmedia:Samples/Spatial/Stereo180/180_3D_TB_4k.mp4",
            "perf_g02/180_tb_4k.mp4",
            "WINDOW",
        ),
        (
            "testmedia:Samples/Spatial/MVHEVC-Apple-Official/spatial_lighthouse_flowers_waves_short.mov",
            "perf_g02/mvhevc.mov",
            "WINDOW",
        ),
    ]
    staged = [(ctx.stage_media(src, rel), exp_pres) for src, rel, exp_pres in specs]
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "true", "resetLibrary": "false"})

    open_ms: list[float] = []
    classified = 0
    hard_violations: list[str] = []
    pano_label = ctx.resolve_label("str:str_enter_panorama_c7e524")

    try:
        def _run() -> None:
            nonlocal classified
            for remote_path, expected_pres in staged:
                dt_open = ctx.open_clip_on_lane(remote_path, source_id="local-g02")
                open_ms.append(dt_open)
                if ctx.has_probe:
                    pb = ctx.probe("playbackProbe").get("playback") or {}
                    actual_pres = str(pb.get("presentation") or "")
                    provenance = str(pb.get("formatProvenance") or "")
                    if actual_pres == "PANORAMA":
                        hard_violations.append(f"hc011-cold-open-jumped-to-panorama: {Path(remote_path).name}")
                    elif actual_pres == expected_pres and provenance == "source":
                        classified += 1
                    else:
                        hard_violations.append(
                            f"format-misclassified:{Path(remote_path).name}:expected={expected_pres},actual={actual_pres},provenance={provenance}"
                        )
                else:
                    ui_doc = ctx.ui_snapshot()
                    has_pano_cta = _snapshot_matches_needle(ui_doc, needle=pano_label) > 0
                    has_player_root = _snapshot_matches_needle(ui_doc, needle="PlayerWindowRoot") > 0
                    if expected_pres == "PORTAL" and has_pano_cta:
                        classified += 1
                    elif expected_pres == "WINDOW" and has_player_root and not has_pano_cta:
                        classified += 1
                    else:
                        hard_violations.append(
                            f"ui-format-misclassified:{Path(remote_path).name}:expected={expected_pres},hasPanoramaCta={has_pano_cta}"
                        )
                ctx.close_playback_on_lane()

        _, trace = ctx.trace_around("OP-G02", 10, _run)
    finally:
        ctx.close_playback_on_lane()
        ctx.cleanup_staged_dir("perf_g02")

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.codec.dequeueOutput") <= 0:
        classified = 0

    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=classified,
        extra_hard_violations=hard_violations,
    )


def _op_g03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_g03/sdr_120s.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    transitions = 0
    errors = 0
    fallback_delta = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g03")
        fb_start = int((ctx.probe("playbackProbe").get("playback") or {}).get("surfaceSwitchFallbackCount") or 0) if ctx.has_probe else 0

        envs = (
            ("QUIET_ROOM", "LIGHT", "str:str_quiet_c0ebb7"),
            ("TIDAL", "LIGHT", "str:str_tidal_f8251b"),
            ("TIDAL", "DARK", "str:str_tidal_f8251b"),
        )

        def _run() -> None:
            nonlocal transitions, errors
            total = max(3, cold_n + warm_n)
            for idx in range(total):
                env_id, app_mode, str_key = envs[idx % len(envs)]
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("enterImmersive", {"environment": env_id, "appearance": app_mode})
                    ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    transitions += 1
                    t1 = time.perf_counter()
                    ctx.probe("exitImmersive")
                    ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                    dt_out = (time.perf_counter() - t1) * 1000.0
                    transitions += 1
                else:
                    r_dock = ctx.tap(stringKey="str:str_dock_49c1e2")
                    r_env = ctx.tap(stringKey=str_key)
                    if r_dock.get("success") and r_env.get("success"):
                        ctx.await_ui_control("str:str_return_to_window_ac5e7e")
                        transitions += 1
                    else:
                        errors += 1
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    t1 = time.perf_counter()
                    r_ret = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                    if r_ret.get("success"):
                        ctx.await_ui_control("PlayerWindowRoot")
                        transitions += 1
                    else:
                        errors += 1
                    dt_out = (time.perf_counter() - t1) * 1000.0
                sample_val = (dt_in + dt_out) * 0.5
                if idx < cold_n:
                    cold_ms.append(sample_val)
                else:
                    warm_ms.append(sample_val)

        _, trace = ctx.trace_around("OP-G03", 10, _run)
        if ctx.has_probe:
            fb_end = int((ctx.probe("playbackProbe").get("playback") or {}).get("surfaceSwitchFallbackCount") or 0)
            fallback_delta = max(0, fb_end - fb_start)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.container.transition", "enchron.codec.setSurface") <= 0:
        transitions = 0

    floor_ms = compute_physical_floor_ms(
        "AC-F1",
        trace_payload=trace,
        os_ipc_ms=120.0,
        design_animation_ms=880.0,
    )
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        errors=errors,
        surface_fallback_count=fallback_delta,
        details={"surfaceSwitchFallbackDelta": fallback_delta},
    )


def _op_g04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    pattern_local = ctx.root / ".scratch/fixtures/flash_sync_pattern.mp4"
    if not pattern_local.is_file():
        verify_frame_sync.generate_flash_pattern_video(pattern_local, duration_sec=10)
    remote_pattern = ctx.stage_media(str(pattern_local), "perf_g04/flash_sync_pattern.mp4")

    placement_ms: list[float] = []
    updates = 0
    errors = 0
    best_lag = 0
    lag_zero_r = 1.0
    debris_members = 0

    try:
        ctx.open_clip_on_lane(remote_pattern, source_id="local-g04")
        if ctx.has_probe:
            ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
            st_stage = ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
            debris_members = int(float((st_stage.get("playback") or {}).get("stageDebrisMembers") or 0))
        else:
            ctx.tap(stringKey="str:str_dock_49c1e2")
            ctx.tap(stringKey="str:str_tidal_f8251b")
            ctx.await_ui_control("str:str_return_to_window_ac5e7e")

        rec_resp = ctx.verb("record", {"seconds": 3})
        rec_file = Path(str((rec_resp.get("payload") or {}).get("recording") or ""))
        if rec_resp.get("success") and rec_file.is_file():
            with contextlib.suppress(Exception):
                lag_doc = verify_frame_sync.measure_lag(rec_file)
                if float(lag_doc.get("lag_zero_correlation") or 0.0) >= 0.4:
                    best_lag = int(lag_doc.get("best_lag_frames") or 0)
                    lag_zero_r = float(lag_doc.get("lag_zero_correlation") or 0.0)

        def _run() -> None:
            nonlocal updates, errors
            if ctx.has_probe:
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                for h_val, d_val, e_val in (
                    (-0.5, 6.0, 5.0),
                    (0.5, 9.0, 15.0),
                    (1.5, 12.0, 35.0),
                    (2.5, 16.0, 60.0),
                    (0.0, 10.0, 0.0),
                ):
                    t0 = time.perf_counter()
                    ctx.probe(
                        "setDockedPlacement",
                        {
                            "heightMeters": str(h_val),
                            "distanceMeters": str(d_val),
                            "elevationDegrees": str(e_val),
                        },
                    )
                    placement_ms.append((time.perf_counter() - t0) * 1000.0)
                    updates += 1

                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                for e_val in (10.0, 25.0, 45.0, 70.0, 0.0):
                    t1 = time.perf_counter()
                    ctx.probe("setDockedPlacement", {"elevationDegrees": str(e_val)})
                    placement_ms.append((time.perf_counter() - t1) * 1000.0)
                    updates += 1
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
            else:
                t0 = time.perf_counter()
                r_ret1 = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                if r_ret1.get("success"):
                    ctx.await_ui_control("PlayerWindowRoot")
                    updates += 1
                else:
                    errors += 1
                placement_ms.append((time.perf_counter() - t0) * 1000.0)

                t1 = time.perf_counter()
                r_dock = ctx.tap(stringKey="str:str_dock_49c1e2")
                r_tid = ctx.tap(stringKey="str:str_tidal_f8251b")
                if r_dock.get("success") and r_tid.get("success"):
                    ctx.await_ui_control("str:str_return_to_window_ac5e7e")
                    updates += 1
                else:
                    errors += 1
                placement_ms.append((time.perf_counter() - t1) * 1000.0)

                t2 = time.perf_counter()
                r_ret2 = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                if r_ret2.get("success"):
                    ctx.await_ui_control("PlayerWindowRoot")
                    updates += 1
                else:
                    errors += 1
                placement_ms.append((time.perf_counter() - t2) * 1000.0)

        _, trace = ctx.trace_around("OP-G04", 8, _run)
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe:
        tidal_frames = _trace_slice_count(trace, "enchron.tidal.updateFrame")
        if tidal_frames <= 0:
            updates = 0

    tidal_slice = (trace.get("enchronSlicesByName") or {}).get("enchron.tidal.updateFrame") or {}
    extra_v = [f"reflection-lag-frames: {best_lag}"] if best_lag != 0 else []
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=placement_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=updates,
        errors=errors,
        extra_hard_violations=extra_v,
        details={
            "bestLagFrames": best_lag,
            "lagZeroCorrelation": round(lag_zero_r, 4),
            "stageDebrisMembers": debris_members,
            "tidalUpdateFrameP95Ms": tidal_slice.get("p95Ms"),
        },
    )


def _op_g05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:Samples/Spatial/Stereo180/180_3D_TB_4k.mp4",
        "perf_g05/180_3D_TB_4k.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    round_trips = 0
    errors = 0

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g05")
        if ctx.has_probe and (ctx.probe("playbackProbe").get("playback") or {}).get("presentation") != "PORTAL":
            ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "TOP_BOTTOM"})

        def _run() -> None:
            nonlocal round_trips, errors
            total = max(2, min(6, cold_n + warm_n))
            for idx in range(total):
                t0 = time.perf_counter()
                if ctx.has_probe:
                    ctx.probe("enterImmersive")
                    ctx.await_settled_presentation(owner="STAGE")
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    ctx.verb("camera", {"action": "move", "yaw": 55.0, "pitch": 20.0})
                    ctx.verb("camera", {"action": "reset"})
                    t1 = time.perf_counter()
                    ctx.probe("exitImmersive")
                    ctx.await_settled_presentation(owner="WINDOW")
                    dt_out = (time.perf_counter() - t1) * 1000.0
                    round_trips += 1
                else:
                    r_in = ctx.tap(stringKey="str:str_enter_panorama_c7e524")
                    dt_in = (time.perf_counter() - t0) * 1000.0
                    ctx.verb("camera", {"action": "move", "yaw": 55.0, "pitch": 20.0})
                    ctx.verb("camera", {"action": "reset"})
                    t1 = time.perf_counter()
                    r_out = ctx.tap(stringKey="str:str_return_to_portal_7feab4")
                    dt_out = (time.perf_counter() - t1) * 1000.0
                    if r_in.get("success") and r_out.get("success"):
                        round_trips += 1
                    else:
                        errors += 1
                avg_dt = (dt_in + dt_out) * 0.5
                if idx == 0:
                    cold_ms.append(avg_dt)
                else:
                    warm_ms.append(avg_dt)

        _, trace = ctx.trace_around("OP-G05", 10, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.verb("camera", {"action": "reset"})
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms(
        "AC-F1",
        trace_payload=trace,
        os_ipc_ms=120.0,
        design_animation_ms=880.0,
    )
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=round_trips,
        errors=errors,
    )


def _op_g06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
        "perf_g06/sdr_30s.mp4",
    )
    cold_n, warm_n = ctx.scaled_cold_warm(entry)
    cold_ms: list[float] = []
    warm_ms: list[float] = []
    rollbacks = 0
    hard_violations: list[str] = []

    try:
        ctx.open_clip_on_lane(clip)
        ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")

        def _run() -> None:
            nonlocal rollbacks
            total_rounds = max(1, cold_n) + max(3, warm_n)
            for idx in range(total_rounds):
                ctx.probe("simulateScreenOff")
                ctx.await_probe("residency.appForeground", equals="SCREEN_OFF")
                t0 = time.perf_counter()
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
                st = ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                dt = (time.perf_counter() - t0) * 1000.0
                if idx < max(1, cold_n):
                    cold_ms.append(dt)
                else:
                    warm_ms.append(dt)
                ctx.probe("simulateUserPresent")
                ctx.probe("play")
                st_resumed = ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                pb = st.get("playback") or {}
                pb_resumed = st_resumed.get("playback") or {}
                if (
                    pb.get("settledPresentation") == "WINDOW"
                    and not bool(pb.get("presentationTransitionActive"))
                    and pb_resumed.get("surfaceOwner") == "WINDOW"
                ):
                    rollbacks += 1
                else:
                    hard_violations.append(
                        f"unsafe-transition-rollback: settled={pb.get('settledPresentation')} active={pb.get('presentationTransitionActive')} resumedOwner={pb_resumed.get('surfaceOwner')}"
                    )

        _, trace = ctx.trace_around("OP-G06", 6, _run)
    finally:
        with contextlib.suppress(Exception):
            ctx.probe("simulateUserPresent")
        ctx.close_playback_on_lane()

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=warm_ms,
        cold_ms=cold_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=rollbacks,
        extra_hard_violations=hard_violations,
    )


def _op_g07(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    clip = ctx.stage_media(
        "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-120s.mp4",
        "perf_g07/sdr_120s.mp4",
    )
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    handoffs = 0
    errors = 0
    hard_violations: list[str] = []
    settle_ms = 500 if ctx.is_quick else 2000

    try:
        ctx.open_clip_on_lane(clip, source_id="local-g07")

        def _one_full_topology_loop() -> tuple[float, int]:
            t0 = time.perf_counter()
            edges = 0
            if ctx.has_probe:
                pos_now = int((ctx.probe("playbackProbe").get("playback") or {}).get("positionUs") or 0)
                if pos_now > 85_000_000:
                    ctx.probe("seek", {"targetUs": "5000000"})
                ctx.probe("enterImmersive", {"environment": "QUIET_ROOM"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                edges += 1
                ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "LIGHT"})
                ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
                edges += 1
                ctx.probe("setEnvironment", {"environment": "TIDAL", "appearance": "DARK"})
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="WINDOW")
                edges += 1
                ctx.probe("setPictureFormat", {"projection": "VR180", "packing": "MONO"})
                ctx.await_probe("playback.presentation", equals="PORTAL")
                edges += 1
                ctx.probe("enterImmersive")
                ctx.await_settled_presentation(owner="STAGE", presentation="PANORAMA")
                edges += 1
                ctx.probe("exitImmersive")
                ctx.await_settled_presentation(owner="WINDOW", presentation="PORTAL")
                edges += 1
                ctx.probe("restoreAutomaticFormat")
                ctx.await_probe("playback.presentation", equals="WINDOW")
                edges += 1
            else:
                for env_key in ("str:str_quiet_c0ebb7", "str:str_tidal_f8251b"):
                    r_d = ctx.tap(stringKey="str:str_dock_49c1e2")
                    r_e = ctx.tap(stringKey=env_key)
                    if r_d.get("success") and r_e.get("success"):
                        ctx.await_ui_control("str:str_return_to_window_ac5e7e")
                        edges += 1
                    r_r = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                    if r_r.get("success"):
                        ctx.await_ui_control("PlayerWindowRoot")
                        edges += 1
            return (time.perf_counter() - t0) * 1000.0, edges

        for _ in range(warmup_n):
            _one_full_topology_loop()
            snapshots.append(ctx.resource_snapshot(settle_ms=1500))

        def _measured() -> None:
            nonlocal handoffs, errors
            for _ in range(measure_n):
                try:
                    dt, e_cnt = _one_full_topology_loop()
                    round_ms.append(dt)
                    if e_cnt > 0:
                        handoffs += e_cnt
                    else:
                        errors += 1
                except Exception:
                    errors += 1
                snapshots.append(ctx.resource_snapshot(settle_ms=settle_ms))

        _, trace = ctx.trace_around("OP-G07", 12, _measured)
        ctx.close_playback_on_lane()
        if ctx.has_probe:
            end_st = ctx.probe("playbackProbe")
            if int(end_st.get("activeVideoDecoders", 0)) != 0:
                hard_violations.append("decoder-leaked-after-16-topology-loops")
            if int(end_st.get("activeSurfaces", 0)) > 1:
                hard_violations.append(f"surfaces-leaked-after-topology-loops: {end_st.get('activeSurfaces')}")
    finally:
        ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.container.transition", "enchron.codec.setSurface") <= 0:
        handoffs = 0

    rec = _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=warmup_n,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=handoffs,
        errors=errors,
        require_terminal_idle=False,
        details={"topologyHandoffsCompleted": handoffs},
    )
    if hard_violations:
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], *hard_violations]
    return rec


def _op_g08(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )
    hdr_clips = [
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/HDR10/LG_2_DEMO_4K_O_H_6_Cymatic Jazz.mkv",
            "perf_hdr/hdr10_4k.mkv",
        ),
        ctx.stage_media(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/hlg-hevc-10bit-avsync-10s.mp4",
            "perf_hdr/hlg_10bit.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/DolbyVision/Dolby Vision Profile 5_8.1 Test/CM4_L3L8_Test_with_CM29_fallback_IPT_P5.mp4",
            "perf_hdr/dv_p5.mp4",
        ),
        ctx.stage_media(
            "testmedia:Samples/DynamicRange/DolbyVision/Dolby Vision Profile 5_8.1 Test/CM4_L3L8_Test_with_CM29_fallback_PQ_P81.mp4",
            "perf_hdr/dv_p81.mp4",
        ),
    ]
    open_ms: list[float] = []
    verified = 0

    def _run() -> None:
        nonlocal verified
        for clip in hdr_clips:
            t0 = time.perf_counter()
            ctx.open_clip_on_lane(clip, source_id="local-hdr")
            open_ms.append((time.perf_counter() - t0) * 1000.0)
            ctx.hold_seconds(3.0, reason="hdr-playback-window")
            verified += 1
            ctx.close_playback_on_lane()

    _, trace = ctx.trace_around("OP-G08", 12, _run)
    decoded_slices = _trace_slice_count(trace, "enchron.codec.dequeueOutput")
    if decoded_slices <= 0:
        verified = 0
    floor_ms = compute_physical_floor_ms("AC-F2", trace_payload=trace, n_rtt_min=0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=open_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=verified,
        details={"decodedFrameSlices": decoded_slices},
    )


def _ensure_moonlight_tab_enabled(ctx: PerfRunContext) -> None:
    if ctx.has_probe and ctx.probe("playbackProbe").get("preferences", {}).get("moonlightEnabled"):
        return
    ctx.tap(stringKey="str:str_settings_74a883", role="Button")
    ctx.tap(stringKey="str:str_moonlight_791916")
    if ctx.has_probe:
        ctx.await_probe("preferences.moonlightEnabled", equals=True)


def _op_h01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": False},
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    samples_ms: list[float] = []
    probed = 0

    try:
        def _run() -> None:
            nonlocal probed
            if ctx.has_probe:
                t_id = time.perf_counter()
                ctx.probe("moonlightGenerateIdentity")
                samples_ms.append((time.perf_counter() - t_id) * 1000.0)

            ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
            ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
            ctx.tap(stringKey="str:str_entry_03c9fc", role="Button")
            with contextlib.suppress(Exception):
                ctx.tap(stringKey="str:str_entry_8e7454")
                ctx.tap(stringKey="str:pico_stop")
                ctx.tap(stringKey="str:str_entry_ddfe2c")

            ctx.replace_text("127.0.0.1", stringKey="str:pico_host_ip_or_domain", index=0)
            ctx.replace_text("99999", stringKey="str:pico_http_port_placeholder", index=1)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")

            st_before = ctx.verb("mock-service", {"provider": "moonlight", "action": "state"})
            reqs_before = int((st_before.get("payload") or {}).get("requestCount") or 0)

            ctx.replace_text(str(ml_port), stringKey="str:pico_http_port_placeholder", index=1)
            ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
            t0 = time.perf_counter()
            if ctx.has_probe:
                ctx.await_probe("moonlight.hostsCount", gte=1)
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                probed += 1
            else:
                st_after = ctx.verb("mock-service", {"provider": "moonlight", "action": "state"})
                reqs_after = int((st_after.get("payload") or {}).get("requestCount") or 0)
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                if reqs_after > reqs_before:
                    probed += 1
                ctx.tap(stringKey="str:str_entry_03c9fc", role="Button")
                ctx.replace_text("127.0.0.1", stringKey="str:pico_host_ip_or_domain", index=0)
                ctx.replace_text(str(ml_port), stringKey="str:pico_http_port_placeholder", index=1)
                ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
                t_w = time.perf_counter()
                st_after2 = ctx.verb("mock-service", {"provider": "moonlight", "action": "state"})
                reqs_after2 = int((st_after2.get("payload") or {}).get("requestCount") or 0)
                samples_ms.append((time.perf_counter() - t_w) * 1000.0)
                if reqs_after2 > reqs_after:
                    probed += 1

            if ctx.has_probe:
                for _ in range(3 if not ctx.is_quick else 1):
                    t_p = time.perf_counter()
                    r_p = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                    samples_ms.append((time.perf_counter() - t_p) * 1000.0)
                    if (r_p.get("commandResult") or {}).get("ok"):
                        probed += 1

        _, trace = ctx.trace_around("OP-H01", 6, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=1, rtt_ms=2.0, crypto_ms=5.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms[1:],
        cold_ms=samples_ms[:1],
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=probed,
    )


def _op_h02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    if ctx.has_probe:
        ctx.probe("resetState", {"keepSources": "false", "resetLibrary": "false"})
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "bad-pin", "paired": False},
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    samples_ms: list[float] = []
    apps_loaded = 0
    hard_violations: list[str] = []

    try:
        def _run() -> None:
            nonlocal apps_loaded
            if ctx.has_probe:
                pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")

                t_bad = time.perf_counter()
                ctx.probe("moonlightPair", {"hostId": host_id, "pin": "0000", "expectFailure": "true"})
                samples_ms.append((time.perf_counter() - t_bad) * 1000.0)

                ctx.verb(
                    "mock-service",
                    {"provider": "moonlight", "action": "fault", "recipe": "healthy", "paired": True},
                )
                t_pair = time.perf_counter()
                ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
                apps_res = ctx.probe("moonlightApps", {"hostId": host_id})
                samples_ms.append((time.perf_counter() - t_pair) * 1000.0)
                apps_loaded = len((apps_res.get("commandResult") or {}).get("apps") or [])

                t_set = time.perf_counter()
                ctx.probe(
                    "moonlightSettings",
                    {
                        "width": "2560",
                        "height": "1440",
                        "fps": "90",
                        "bitrate": "35000",
                        "codec": "HEVC",
                        "hdr": "false",
                    },
                )
                samples_ms.append((time.perf_counter() - t_set) * 1000.0)
                ctx.verb("relaunch", {})
                st_after = ctx.probe("playbackProbe").get("moonlight") or {}
                if int(st_after.get("fps") or 0) != 90 or st_after.get("codecPreference") != "HEVC":
                    hard_violations.append(f"moonlight-settings-not-persisted: {st_after}")
            else:
                ctx.verb(
                    "mock-service",
                    {"provider": "moonlight", "action": "fault", "recipe": "healthy", "paired": True},
                )
                t0 = time.perf_counter()
                ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
                ctx.tap(stringKey="str:str_entry_03c9fc", role="Button")
                ctx.replace_text("127.0.0.1", stringKey="str:pico_host_ip_or_domain", index=0)
                ctx.replace_text(str(ml_port), stringKey="str:pico_http_port_placeholder", index=1)
                ctx.tap(stringKey="str:str_connect_1a2303", role="Button")
                samples_ms.append((time.perf_counter() - t0) * 1000.0)
                snap = ctx.ui_snapshot()
                apps_loaded = _snapshot_matches_needle(snap, prefix="MoonlightApp_")

        _, trace = ctx.trace_around("OP-H02", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace, n_rtt_min=5, rtt_ms=2.5, crypto_ms=10.0)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=samples_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=apps_loaded,
        extra_hard_violations=hard_violations,
    )


def _op_h03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    ctx.reset_to_clean_browse()
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": True},
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    rounds = ctx.scaled_burst_rounds(entry)
    cancel_ms: list[float] = []
    converged = 0

    try:
        pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
        host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")
        ctx.probe("moonlightApps", {"hostId": host_id})

        def _run() -> None:
            nonlocal converged
            ctx.verb(
                "mock-service",
                {"provider": "moonlight", "action": "fault", "recipe": "healthy", "delayMs": 1500, "paired": True},
            )
            for _ in range(rounds):
                ctx.probe(
                    "moonlightStart",
                    {"hostId": host_id, "appId": "1", "title": "Desktop", "presentation": "WINDOW"},
                )
                ctx.hold_seconds(0.15, reason="mid-handshake-cancel-offset")
                t0 = time.perf_counter()
                disc = ctx.probe("moonlightDisconnect", {"quit": "false"})
                dt = (time.perf_counter() - t0) * 1000.0
                cancel_ms.append(dt)
                ml_after = ctx.probe("playbackProbe").get("moonlight") or {}
                state_after = str(ml_after.get("sessionState") or "")
                if (disc.get("commandResult") or {}).get("ok") and state_after not in ("CONNECTING", "STREAMING"):
                    converged += 1

            ctx.verb(
                "mock-service",
                {"provider": "moonlight", "action": "fault", "recipe": "launch-fail", "delayMs": 0},
            )
            ctx.probe(
                "moonlightStart",
                {"hostId": host_id, "appId": "1", "title": "Desktop", "presentation": "WINDOW"},
            )
            ctx.hold_seconds(0.25, reason="launch-fail-settle")
            t_lf = time.perf_counter()
            ctx.probe("moonlightDisconnect", {"quit": "false"})
            cancel_ms.append((time.perf_counter() - t_lf) * 1000.0)
            st_lf = str((ctx.probe("playbackProbe").get("moonlight") or {}).get("sessionState") or "")
            if st_lf not in ("CONNECTING", "STREAMING"):
                converged += 1

            ctx.verb(
                "mock-service",
                {"provider": "moonlight", "action": "fault", "recipe": "offline", "delayMs": 0},
            )
            t_off = time.perf_counter()
            off_res = ctx.probe(
                "moonlightProbeHost",
                {"address": "127.0.0.1", "port": str(ml_port), "expectFailure": "true"},
            )
            cancel_ms.append((time.perf_counter() - t_off) * 1000.0)
            if (off_res.get("commandResult") or {}).get("ok") is False:
                converged += 1

        _, trace = ctx.trace_around("OP-H03", 8, _run)
    finally:
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"})

    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    return _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=cancel_ms,
        single_p50_ms=_percentile(cancel_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=converged,
    )


def _op_h04(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("lan-sunshine"):
        return make_blocked_record(
            entry,
            [ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")],
        )
    ep = ctx.sunshine_endpoint
    host_id = str(ep["hostId"])
    apps = list(ep.get("apps") or [])
    app_id = str(apps[0]["id"]) if apps else "1"
    app_title = str(apps[0]["title"]) if apps else "Desktop"
    input_ms: list[float] = []
    frames_delta = 0

    try:
        if ctx.has_probe:
            ctx.probe(
                "moonlightSettings",
                {"width": "1920", "height": "1080", "fps": "60", "bitrate": "25000", "codec": "HEVC", "hdr": "false"},
            )
            ctx.probe("moonlightStart", {"hostId": host_id, "appId": app_id, "title": app_title, "presentation": "WINDOW"})
            st0 = ctx.await_probe("moonlight.decodedFrames", gt=0)
            f0 = int((st0.get("moonlight") or {}).get("decodedFrames") or 0)
        else:
            f0 = 0
            ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
            ctx.tap(identifier=f"MoonlightApp_{app_id}")
            ctx.await_ui_control("PlayerWindowRoot")

        def _run() -> None:
            nonlocal frames_delta
            if ctx.has_probe:
                for _ in range(15 if not ctx.is_quick else 5):
                    t0 = time.perf_counter()
                    ctx.probe("moonlightSendInput", {"kind": "mouseMove", "dx": "14", "dy": "8"})
                    ctx.probe("moonlightSendInput", {"kind": "keyDown", "vk": "65"})
                    ctx.probe("moonlightSendInput", {"kind": "keyUp", "vk": "65"})
                    input_ms.append((time.perf_counter() - t0) * 1000.0)
                    ctx.hold_seconds(0.08, reason="moonlight-input-cadence")
                ctx.probe("moonlightSendInput", {"kind": "summonControls"})
                st1 = ctx.probe("playbackProbe")
                f1 = int((st1.get("moonlight") or {}).get("decodedFrames") or 0)
                frames_delta = max(0, f1 - f0)
            else:
                for _ in range(15 if not ctx.is_quick else 5):
                    t0 = time.perf_counter()
                    ctx.verb("keyevent", {"keycode": "KEYCODE_A", "settleMs": 0})
                    input_ms.append((time.perf_counter() - t0) * 1000.0)
                    ctx.hold_seconds(0.08, reason="moonlight-input-cadence")
                ctx.tap(identifier="PlayerWindowRoot")

        _, trace = ctx.trace_around("OP-H04", 8, _run)
    finally:
        if ctx.has_probe:
            ctx.probe("moonlightDisconnect", {"quit": "false"})
        else:
            ctx.close_playback_on_lane()

    if not ctx.has_probe:
        frames_delta = _trace_slice_count(trace, "enchron.moonlight.submitFrame")

    submit_slice = (trace.get("enchronSlicesByName") or {}).get("enchron.moonlight.submitFrame") or {}
    submit_p95 = float(submit_slice.get("p95Ms") or 0.0)
    floor_ms = compute_physical_floor_ms("AC-F4", trace_payload=trace)
    rec = _burst_record(
        entry,
        lane=ctx.lane,
        latencies_ms=input_ms,
        single_p50_ms=_percentile(input_ms, 0.50),
        t_floor_ms=floor_ms,
        trace=trace,
        work_proof=frames_delta,
        details={"submitFrameP95Ms": submit_p95, "decodedFramesDelta": frames_delta},
    )
    if submit_p95 >= (1000.0 / 60.0):
        rec["verdict"] = "HARD_VIOLATION"
        rec["violations"] = [*rec["violations"], f"submitFrame-exceeded-60hz-budget: {submit_p95:.2f}ms"]
    return rec


def _op_h05(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("lan-sunshine"):
        return make_blocked_record(
            entry,
            [ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")],
        )
    ep = ctx.sunshine_endpoint
    host_id = str(ep["hostId"])
    apps = list(ep.get("apps") or [])
    app_id = str(apps[0]["id"]) if apps else "1"
    app_title = str(apps[0]["title"]) if apps else "Desktop"
    switch_ms: list[float] = []
    transitions = 0
    errors = 0
    hard_violations: list[str] = []

    try:
        if ctx.has_probe:
            ctx.probe("moonlightStart", {"hostId": host_id, "appId": app_id, "title": app_title, "presentation": "WINDOW"})
            ctx.await_probe("moonlight.decodedFrames", gt=0)
        else:
            ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
            ctx.tap(identifier=f"MoonlightApp_{app_id}")
            ctx.await_ui_control("PlayerWindowRoot")

        def _run() -> None:
            nonlocal transitions, errors
            if ctx.has_probe:
                for env_id in ("QUIET_ROOM", "TIDAL"):
                    t0 = time.perf_counter()
                    ctx.probe("enterImmersive", {"environment": env_id})
                    ctx.await_probe("playback.presentation", equals="DOCKED")
                    switch_ms.append((time.perf_counter() - t0) * 1000.0)
                    transitions += 1
                    ctx.hold_seconds(1.5, reason="moonlight-docked-dwell")
                    t1 = time.perf_counter()
                    ctx.probe("exitImmersive")
                    ctx.await_probe("playback.presentation", equals="WINDOW")
                    switch_ms.append((time.perf_counter() - t1) * 1000.0)
                    transitions += 1

                ctx.probe("moonlightDisconnect", {"quit": "false"})
                ctx.probe("moonlightDisconnect", {"quit": "true"})
                st_end = ctx.probe("playbackProbe")
                if int(st_end.get("activeVideoDecoders", 0)) != 0:
                    hard_violations.append("decoder-leaked-after-moonlight-quit")
            else:
                for env_key in ("str:str_quiet_c0ebb7", "str:str_tidal_f8251b"):
                    t0 = time.perf_counter()
                    r_dock = ctx.tap(stringKey="str:str_dock_49c1e2")
                    r_env = ctx.tap(stringKey=env_key)
                    if r_dock.get("success") and r_env.get("success"):
                        ctx.await_ui_control("str:str_return_to_window_ac5e7e")
                        transitions += 1
                    else:
                        errors += 1
                    switch_ms.append((time.perf_counter() - t0) * 1000.0)
                    ctx.hold_seconds(1.5, reason="moonlight-docked-dwell")
                    t1 = time.perf_counter()
                    r_ret = ctx.tap(stringKey="str:str_return_to_window_ac5e7e")
                    if r_ret.get("success"):
                        ctx.await_ui_control("PlayerWindowRoot")
                        transitions += 1
                    else:
                        errors += 1
                    switch_ms.append((time.perf_counter() - t1) * 1000.0)

        _, trace = ctx.trace_around("OP-H05", 10, _run)
    finally:
        if ctx.has_probe:
            with contextlib.suppress(Exception):
                ctx.probe("moonlightDisconnect", {"quit": "true"})
        else:
            with contextlib.suppress(Exception):
                ctx.close_playback_on_lane()

    if not ctx.has_probe and _trace_slice_count(trace, "enchron.container.transition", "enchron.moonlight.submitFrame") <= 0:
        transitions = 0

    floor_ms = compute_physical_floor_ms("AC-F1", trace_payload=trace)
    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=switch_ms,
        trace=trace,
        t_floor_ms=floor_ms,
        work_proof=transitions,
        errors=errors,
        extra_hard_violations=hard_violations,
    )


def _op_h06(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    warmup_n, measure_n = ctx.scaled_cycles(entry)
    ctx.reset_to_clean_browse()
    _ensure_moonlight_tab_enabled(ctx)
    svc = ctx.verb(
        "mock-service",
        {"provider": "moonlight", "action": "start", "recipe": "healthy", "paired": True},
    )
    ml_port = int((svc.get("payload") or {}).get("port") or 0)
    snapshots: list[dict[str, Any]] = []
    round_ms: list[float] = []
    completed = 0
    errors = 0

    try:
        pr = ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
        host_id = str((pr.get("commandResult") or {}).get("hostId") or "127.0.0.1")

        def _one_cycle() -> float:
            t0 = time.perf_counter()
            ctx.probe("moonlightProbeHost", {"address": "127.0.0.1", "port": str(ml_port)})
            ctx.probe("moonlightApps", {"hostId": host_id})
            ctx.probe("moonlightStart", {"hostId": host_id, "appId": "1", "title": "Desktop", "presentation": "WINDOW"})
            ctx.poll_probe_until("residency.playerWindowAlive", equals=True)
            ctx.hold_seconds(0.6 if ctx.is_quick else 1.5, reason="moonlight-session-active-window")
            ctx.probe("moonlightDisconnect", {"quit": "true"})
            ctx.await_probe("playback.isActive", equals=False)
            ctx.poll_probe_until("residency.playerWindowAlive", equals=False)
            ctx.poll_probe_until("residency.phase", equals="BROWSING")
            return (time.perf_counter() - t0) * 1000.0

        effective_warmup = warmup_n if ctx.is_quick else max(5, warmup_n)
        for _ in range(effective_warmup):
            _one_cycle()
            snapshots.append(ctx.resource_snapshot(settle_ms=1200))

        def _measured() -> None:
            nonlocal completed, errors
            for _ in range(measure_n):
                try:
                    dt = _one_cycle()
                    round_ms.append(dt)
                    completed += 1
                except InstrumentFault:
                    raise
                except Exception:
                    errors += 1
                snapshots.append(ctx.resource_snapshot(settle_ms=500 if ctx.is_quick else 2000))

        _, trace = ctx.trace_around("OP-H06", 8, _measured)
    finally:
        with contextlib.suppress(Exception):
            ctx.probe("moonlightDisconnect", {"quit": "true"})
        ctx.verb("mock-service", {"provider": "moonlight", "action": "stop"})

    return _slope_record(
        entry,
        lane=ctx.lane,
        snapshots=snapshots,
        warmup_cycles=effective_warmup,
        round_durations_ms=round_ms,
        trace=trace,
        work_proof=completed,
        errors=errors,
    )


def _op_i01(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if ctx.is_device_lane and not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )

    soak_seconds = ctx.scaled_soak_seconds(entry)
    clip = ctx.stage_media(
        "testmedia:Samples/SDR/[MAI] EIGHTY SIX [15][Ma10p_2160p][x265_flac_ass].mkv",
        "perf_soak/eighty_six_4k_ass.mkv",
    )
    live_samples: list[dict[str, Any]] = []
    spatial_overviews: list[dict[str, Any]] = []
    resource_snaps: list[dict[str, Any]] = []
    traces: list[dict[str, Any]] = []
    errors = 0
    dropped_frames = 0
    frames_delta = 0

    try:
        if ctx.has_probe:
            ctx.probe("setEndBehavior", {"behavior": "REPLAY"})
        ctx.open_clip_on_lane(clip, source_id="local-soak")
        f0 = 0
        if ctx.has_probe:
            pb0 = ctx.probe("playbackProbe").get("playback") or {}
            f0 = int(pb0.get("decodedVideoFrames") or 0)
            s_tracks = list(pb0.get("subtitleTracks") or [])
            if s_tracks:
                ctx.probe("selectSubtitle", {"streamIndex": str(s_tracks[0]["index"])})
            ctx.probe("enterImmersive", {"environment": "TIDAL", "appearance": "DARK"})
            ctx.await_settled_presentation(owner="STAGE", presentation="DOCKED")
            ctx.probe("hideControls")
        else:
            ctx.tap(identifier="PlaybackMenuButton")
            ctx.tap(stringKey="str:str_subtitles_0ee695")
            ctx.tap(stringKey="str:str_dock_49c1e2")
            ctx.tap(stringKey="str:str_tidal_f8251b")

        resource_snaps.append(ctx.resource_snapshot())

        window_sec = min(30, max(5, soak_seconds // 3))
        elapsed = 0
        window_idx = 0
        while elapsed < soak_seconds:
            chunk = min(window_sec, soak_seconds - elapsed)
            live_resp = ctx.verb(
                "perf-trace",
                {"action": "live", "package": ctx.package, "seconds": max(3, chunk)},
            )
            if live_resp.get("success"):
                live_samples.append(dict(live_resp.get("payload") or {}))
            else:
                errors += 1
            elapsed += max(3, chunk)
            window_idx += 1

            if window_idx in (1, 2) or elapsed >= soak_seconds:
                tr_sec = min(10 if ctx.is_quick else 15, max(4, chunk))
                tr_resp = ctx.verb(
                    "perf-trace",
                    {
                        "action": "spatial-trace" if ctx.is_device_lane else "record",
                        "package": ctx.package,
                        "seconds": tr_sec,
                        "metricKey": f"OP-I01-w{window_idx}",
                    },
                )
                if tr_resp.get("success"):
                    tr_payload = dict(tr_resp.get("payload") or {})
                    traces.append(tr_payload)
                    if isinstance(tr_payload.get("spatialOverview"), dict):
                        spatial_overviews.append(tr_payload["spatialOverview"])

        resource_snaps.append(ctx.resource_snapshot())
        if ctx.has_probe:
            pb_end = ctx.probe("playbackProbe").get("playback") or {}
            frames_delta = max(0, int(pb_end.get("decodedVideoFrames") or 0) - f0)
            dropped_frames = int(pb_end.get("droppedVideoFrames") or 0)
        else:
            frames_delta = sum(_trace_slice_count(t, "enchron.codec.dequeueOutput") for t in traces)
    finally:
        ctx.close_playback_on_lane()

    last_trace = traces[-1] if traces else {}
    max_main = max(
        (
            float(
                t.get("postFirstMainThreadRunningMs")
                if t.get("postFirstMainThreadRunningMs") is not None
                else (t.get("maxMainThreadRunningMs") or 0.0)
            )
            for t in traces
        ),
        default=0.0,
    )
    top_slice = last_trace.get("topLimiterSlice")
    work_proof = len(live_samples) if frames_delta > 0 else 0

    raw_soak = oracles.evaluate_soak_stability(
        live_samples,
        spatial_overviews=spatial_overviews,
        resource_snapshots=resource_snaps,
        audio_underrun_count=0,
        best_lag_frames=0,
        dropped_video_frames=dropped_frames if ctx.is_device_lane else 0,
        max_main_running_ms=max_main,
        frame_budget_ms=oracles.frame_budget_ms_for_lane(ctx.lane),
        is_physical_device=ctx.is_device_lane,
        errors=errors,
        work_proof=float(work_proof),
        top_limiter_slice=top_slice,
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_soak)
    all_intervals = [
        float(dt)
        for s in live_samples
        for dt in (s.get("frameIntervalsMs") or [])
        if isinstance(dt, (int, float))
    ]
    med = float(metrics.get("medianMs", statistics.median(all_intervals) if all_intervals else VSYNC_MS))
    p95 = float(metrics.get("p95Ms", _percentile(all_intervals, 0.95) if all_intervals else VSYNC_MS))
    rng = float(metrics.get("rangeMs", (max(all_intervals) - min(all_intervals)) if all_intervals else 0.0))

    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(live_samples),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=VSYNC_MS,
        median_ms=med,
        p95_ms=p95,
        range_ms=rng,
        top_limiter_slice=top_slice,
        max_main_running_ms=max_main,
        enchron_slices=last_trace.get("enchronSlices") or [],
        violations=violations,
        details={
            "soakSecondsExecuted": soak_seconds,
            "decodedVideoFramesDelta": frames_delta,
            "droppedVideoFrames": dropped_frames,
            "device30MinSoakBlocked": not ctx.is_device_lane,
            "soakMetrics": metrics,
        },
    )


def _op_i02(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    if not ctx.capabilities.get("space-pro"):
        return make_blocked_record(
            entry,
            ["missing prerequisite: physical PICO Space Pro headset (lane=device)"],
        )
    tiers = [
        (
            "4k60_600mbps_422_10bit",
            "testmedia:Samples/CameraOriginals/Sony-A7SIII/a7s III 4K 60p 600Mbps 10 bit 422 Slog3 SGamut3 .MP4",
            "perf_ceiling/sony_4k60_422.mp4",
        ),
        (
            "av1_flac",
            "testmedia:TestVectors/Enchron/PlaybackBehavior/av1-flac-avsync-10s.mkv",
            "perf_ceiling/av1_flac.mkv",
        ),
        (
            "8k_vr180_sbs",
            "testmedia:Samples/Spatial/Stereo180/HNVR-158_H_4096p_8K_LR_180_clip.mp4",
            "perf_ceiling/vr180_8k_sbs.mp4",
        ),
    ]
    tier_results: dict[str, Any] = {}
    open_ms: list[float] = []
    last_trace: dict[str, Any] = {}
    evaluated_ok = 0
    errors = 0

    staged_items = [(label, Path(ctx.stage_media(src, rel))) for label, src, rel in tiers]
    if ctx.has_probe:
        ctx.probe(
            "addLocalSource",
            {"id": "local-ceiling", "name": "local-ceiling", "path": f"{ctx.staged_media_root}/perf_ceiling"},
        )

    for label, remote_p in staged_items:
        pid_before = ctx.resource_snapshot().get("pid")
        if pid_before is None:
            errors += 1
            tier_results[label] = {"outcome": "process-not-running"}
            ctx.recover_session()
            continue

        ctx.tap(stringKey="str:str_files_abc7e9", role="Button")
        if ctx.has_probe:
            with contextlib.suppress(Exception):
                ctx.tap(identifier="SourceRow_local-ceiling")
        else:
            snap_nav = ctx.ui_snapshot()
            if _snapshot_matches_needle(snap_nav, needle=f"FileCard_{remote_p.name}") == 0:
                with contextlib.suppress(Exception):
                    ctx.tap(identifier="FileCard_EnchronTestMedia")
                with contextlib.suppress(Exception):
                    ctx.tap(identifier="FileCard_perf_ceiling")

        t0 = time.perf_counter()
        try:
            tapped = ctx.tap(identifier=f"FileCard_{remote_p.name}")
            if not tapped.get("success"):
                errors += 1
                tier_results[label] = {"outcome": "file-card-not-found", "file": remote_p.name}
                continue

            latest_snap: dict[str, Any] = {}

            def _check_ceiling_outcome() -> dict[str, Any] | None:
                snap = ctx.ui_snapshot()
                latest_snap.clear()
                latest_snap.update(snap)
                if ctx.matches_ui_target(snap, "PlayerWindowRoot"):
                    return {"kind": "player", "snapshot": snap}
                if (
                    _snapshot_matches_needle(snap, needle="FilesErrorBanner") > 0
                    or _snapshot_matches_needle(snap, prefix="PlaybackIssueBanner_") > 0
                ):
                    return {"kind": "issue", "snapshot": snap}
                if ctx.has_probe:
                    issue_code = str(((ctx.probe("playbackProbe").get("playback") or {}).get("activeIssueCode")) or "")
                    if issue_code:
                        return {"kind": "issue", "issueCode": issue_code, "snapshot": snap}
                return None

            outcome_box = ctx.wait_condition(
                "perf-ui-wait",
                _check_ceiling_outcome,
                lambda: [dict(latest_snap)] if latest_snap else [],
                poll_seconds=0.25,
            )
            dt = (time.perf_counter() - t0) * 1000.0
            pid_mid = ctx.resource_snapshot().get("pid")
            if pid_mid is None or pid_mid != pid_before:
                errors += 1
                tier_results[label] = {"outcome": "process-crashed", "openMs": round(dt, 2)}
                ctx.recover_session()
                continue

            if outcome_box.get("kind") == "player":
                tr_resp = ctx.verb(
                    "perf-trace",
                    {"action": "spatial-trace", "package": ctx.package, "seconds": 15 if not ctx.is_quick else 5},
                )
                last_trace = dict(tr_resp.get("payload") or {})
                decoded_slices = _trace_slice_count(last_trace, "enchron.codec.dequeueOutput")
                pid_after = ctx.resource_snapshot().get("pid")
                if pid_after is None or pid_after != pid_before:
                    errors += 1
                    tier_results[label] = {"outcome": "process-crashed", "openMs": round(dt, 2)}
                    ctx.recover_session()
                elif decoded_slices > 0:
                    open_ms.append(dt)
                    evaluated_ok += 1
                    tier_results[label] = {
                        "outcome": "hardware-decoded",
                        "openMs": round(dt, 2),
                        "decodedFrameSlices": decoded_slices,
                        "spatialOverview": last_trace.get("spatialOverview"),
                    }
                    ctx.close_playback_on_lane()
                else:
                    errors += 1
                    tier_results[label] = {
                        "outcome": "zero-decoded-frames",
                        "openMs": round(dt, 2),
                        "spatialOverview": last_trace.get("spatialOverview"),
                    }
                    ctx.close_playback_on_lane()
            else:
                open_ms.append(dt)
                evaluated_ok += 1
                tier_results[label] = {
                    "outcome": "typed-rejection",
                    "openMs": round(dt, 2),
                    "issueCode": outcome_box.get("issueCode") or "ui-issue-banner",
                }
                ctx.reset_to_clean_browse()
        except InstrumentFault as fault:
            pid_check = None
            with contextlib.suppress(Exception):
                pid_check = ctx.resource_snapshot().get("pid")
            if fault.kind == "app-not-running" or pid_check is None or pid_check != pid_before:
                errors += 1
                tier_results[label] = {"outcome": "process-crashed", "faultKind": fault.kind}
                ctx.recover_session()
            elif fault.kind in ("wait-expired", "transport-timeout"):
                errors += 1
                tier_results[label] = {"outcome": "timeout", "faultKind": fault.kind}
                ctx.recover_session()
            else:
                raise

    return _dist_record(
        entry,
        lane=ctx.lane,
        warm_ms=open_ms,
        trace=last_trace,
        t_floor_ms=VSYNC_MS,
        work_proof=evaluated_ok,
        errors=errors,
        details={"ceilingLadder": tier_results},
    )


def _op_i03(ctx: PerfRunContext, entry: dict[str, Any]) -> dict[str, Any]:
    missing: list[str] = []
    if not ctx.capabilities.get("space-pro"):
        missing.append("missing prerequisite: physical PICO Space Pro headset (lane=device)")
    if not ctx.capabilities.get("lan-sunshine"):
        missing.append(ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host"))
    if missing:
        return make_blocked_record(entry, missing)

    soak_seconds = ctx.scaled_soak_seconds(entry)
    live_samples: list[dict[str, Any]] = []
    spatial_overviews: list[dict[str, Any]] = []
    traces: list[dict[str, Any]] = []
    errors = 0

    ctx.tap(stringKey="str:str_moonlight_791916", role="Button")
    ctx.tap(identifier="MoonlightApp_1")
    ctx.await_ui_control("PlayerWindowRoot")
    ctx.tap(stringKey="str:str_dock_49c1e2")
    ctx.tap(stringKey="str:str_quiet_c0ebb7")

    try:
        elapsed = 0
        chunk_sec = min(30, max(5, soak_seconds // 3))
        while elapsed < soak_seconds:
            cur = min(chunk_sec, soak_seconds - elapsed)
            live_resp = ctx.verb(
                "perf-trace",
                {"action": "live", "package": ctx.package, "seconds": max(3, cur)},
            )
            if live_resp.get("success"):
                live_samples.append(dict(live_resp.get("payload") or {}))
            else:
                errors += 1
            elapsed += max(3, cur)
        tr_resp = ctx.verb(
            "perf-trace",
            {"action": "spatial-trace", "package": ctx.package, "seconds": 15 if not ctx.is_quick else 5},
        )
        if tr_resp.get("success"):
            tr_p = dict(tr_resp.get("payload") or {})
            traces.append(tr_p)
            if isinstance(tr_p.get("spatialOverview"), dict):
                spatial_overviews.append(tr_p["spatialOverview"])
    finally:
        ctx.close_playback_on_lane()

    last_trace = traces[-1] if traces else {}
    submit_frames = sum(_trace_slice_count(t, "enchron.moonlight.submitFrame") for t in traces)
    submit_slice = (last_trace.get("enchronSlicesByName") or {}).get("enchron.moonlight.submitFrame") or {}
    submit_p99 = float(submit_slice.get("maxMs") or submit_slice.get("p95Ms") or 0.0) or None
    max_main = float(last_trace.get("maxMainThreadRunningMs") or 0.0)
    work_proof = len(live_samples) if submit_frames > 0 else 0

    raw_soak = oracles.evaluate_soak_stability(
        live_samples,
        spatial_overviews=spatial_overviews,
        submit_frame_p99_ms=submit_p99,
        stream_fps=90.0,
        max_main_running_ms=max_main,
        is_physical_device=True,
        errors=errors,
        work_proof=float(work_proof),
        top_limiter_slice=last_trace.get("topLimiterSlice"),
    )
    verdict, metrics, violations, _ = normalize_oracle_verdict(raw_soak)
    return _format_operation_record(
        entry,
        verdict=verdict,
        samples=len(live_samples),
        errors=errors,
        work_proof=work_proof,
        t_floor_ms=VSYNC_MS,
        median_ms=float(metrics.get("medianMs", VSYNC_MS)),
        p95_ms=float(metrics.get("p95Ms", VSYNC_MS)),
        range_ms=float(metrics.get("rangeMs", 0.0)),
        top_limiter_slice=last_trace.get("topLimiterSlice"),
        max_main_running_ms=max_main,
        enchron_slices=last_trace.get("enchronSlices") or [],
        violations=violations,
        details={
            "soakSecondsExecuted": soak_seconds,
            "submitFrameSlices": submit_frames,
            "submitFrameP99Ms": submit_p99,
        },
    )


OPERATION_HANDLERS: dict[str, Callable[[PerfRunContext, dict[str, Any]], dict[str, Any]]] = {
    "OP-A01": _op_a01,
    "OP-A02": _op_a02,
    "OP-A03": _op_a03,
    "OP-A04": _op_a04,
    "OP-A05": _op_a05,
    "OP-A06": _op_a06,
    "OP-A07": _op_a07,
    "OP-B01": _op_b01,
    "OP-B02": _op_b02,
    "OP-B03": _op_b03,
    "OP-B04": _op_b04,
    "OP-B05": _op_b05,
    "OP-B06": _op_b06,
    "OP-B07": _op_b07,
    "OP-B08": _op_b08,
    "OP-B09": _op_b09,
    "OP-C01": _op_c01,
    "OP-C02": _op_c02,
    "OP-C03": _op_c03,
    "OP-C04": _op_c04,
    "OP-C05": _op_c05,
    "OP-C06": _op_c06,
    "OP-C07": _op_c07,
    "OP-D01": _op_d01,
    "OP-D02": _op_d02,
    "OP-D03": _op_d03,
    "OP-D04": _op_d04,
    "OP-D05": _op_d05,
    "OP-D06": _op_d06,
    "OP-E01": _op_e01,
    "OP-E02": _op_e02,
    "OP-E03": _op_e03,
    "OP-E04": _op_e04,
    "OP-E05": _op_e05,
    "OP-E06": _op_e06,
    "OP-E07": _op_e07,
    "OP-F01": _op_f01,
    "OP-F02": _op_f02,
    "OP-F03": _op_f03,
    "OP-F04": _op_f04,
    "OP-F05": _op_f05,
    "OP-F06": _op_f06,
    "OP-G01": _op_g01,
    "OP-G02": _op_g02,
    "OP-G03": _op_g03,
    "OP-G04": _op_g04,
    "OP-G05": _op_g05,
    "OP-G06": _op_g06,
    "OP-G07": _op_g07,
    "OP-G08": _op_g08,
    "OP-H01": _op_h01,
    "OP-H02": _op_h02,
    "OP-H03": _op_h03,
    "OP-H04": _op_h04,
    "OP-H05": _op_h05,
    "OP-H06": _op_h06,
    "OP-I01": _op_i01,
    "OP-I02": _op_i02,
    "OP-I03": _op_i03,
}


def check_operation_prerequisites(ctx: PerfRunContext, entry: dict[str, Any]) -> list[str]:
    op_id = entry["id"]
    if ctx.lane == "device" and not ctx.capabilities.get("space-pro"):
        return ["missing prerequisite: physical PICO Space Pro headset (lane=device)"]
    if op_id == "OP-C07":
        if not ctx.capabilities.get("emulator"):
            return ["missing prerequisite: online PICO emulator or device"]
        return []

    missing: list[str] = []
    if ctx.lane not in entry.get("lanes", []):
        if "device" in entry.get("lanes", []) and ctx.lane == "simulator":
            missing.append("missing prerequisite: physical PICO Space Pro headset (lane=device)")
        elif "simulator" in entry.get("lanes", []) and ctx.lane == "device" and not ctx.has_probe:
            missing.append("missing prerequisite: DebugProbeServer (lane=simulator debug build)")

    for cap in entry.get("requiredCapabilities") or []:
        if cap == "space-pro" and not ctx.capabilities.get("space-pro"):
            msg = "missing prerequisite: physical PICO Space Pro headset (lane=device)"
            if msg not in missing:
                missing.append(msg)
        elif cap == "lan-sunshine" and not ctx.capabilities.get("lan-sunshine"):
            msg = ctx.capability_reasons.get("lan-sunshine", "missing prerequisite: pre-paired LAN Sunshine host")
            if msg not in missing:
                missing.append(msg)
        elif cap == "host-smb2" and not ctx.capabilities.get("host-smb2"):
            msg = ctx.capability_reasons.get(
                "host-smb2",
                "missing prerequisite: host-smb2 readable SMB2 share/credentials",
            )
            if msg not in missing:
                missing.append(msg)
        elif cap == "emulator" and not ctx.capabilities.get("emulator"):
            msg = "missing prerequisite: online PICO emulator or device"
            if msg not in missing:
                missing.append(msg)
    return missing


def _make_instrument_fault_record(
    entry: dict[str, Any],
    fault: InstrumentFault,
    *,
    reason: str,
    fault_report: dict[str, object],
) -> dict[str, Any]:
    return _format_operation_record(
        entry,
        verdict="INSTRUMENT_FAULT",
        samples=0,
        errors=1,
        work_proof=0,
        t_floor_ms=VSYNC_MS,
        median_ms=0.0,
        p95_ms=0.0,
        range_ms=0.0,
        violations=[f"instrument-fault:{fault.kind}:{reason}"],
        details={
            "halt": {"reason": reason, "faultReport": fault_report},
            "faultKind": fault.kind,
            "faultEvidence": dict(fault.evidence),
        },
    )


def execute_single_operation(
    ctx: PerfRunContext,
    entry: dict[str, Any],
    *,
    policy: RecoveryPolicy | None = None,
    history: list[FaultRecord] | None = None,
) -> dict[str, Any]:
    missing = check_operation_prerequisites(ctx, entry)
    if missing:
        return make_blocked_record(entry, missing)
    recipe_key = str(entry.get("recipe") or entry["id"])
    handler = OPERATION_HANDLERS.get(recipe_key) or OPERATION_HANDLERS.get(entry["id"])
    if handler is None:
        raise KeyError(f"no registered operation handler for {entry['id']} (recipe={recipe_key})")

    active_policy = policy if policy is not None else RecoveryPolicy()
    active_history = history if history is not None else []

    for attempt in (0, 1):
        active_policy.record_action()
        try:
            return handler(ctx, entry)
        except InstrumentFault as fault:
            censored = fault.kind in ("transport-timeout", "wait-expired")
            at_floor = bool(fault.budget.at_floor) if fault.budget is not None else False
            active_history.append(
                FaultRecord(
                    location=entry["id"],
                    kind=fault.kind,
                    censored=censored,
                    at_floor=at_floor,
                )
            )
            decision = active_policy.on_fault(fault, active_history)
            if isinstance(decision, Halt) or attempt >= 1:
                halt_reason = (
                    decision.reason
                    if isinstance(decision, Halt)
                    else f"retry exhausted after {fault.kind} at {entry['id']}"
                )
                halt_report = (
                    decision.report
                    if isinstance(decision, Halt)
                    else active_policy.fault_report()
                )
                return _make_instrument_fault_record(
                    entry,
                    fault,
                    reason=halt_reason,
                    fault_report=halt_report,
                )
            try:
                ctx.recover_session()
            except InstrumentFault as rec_fault:
                rec_censored = rec_fault.kind in ("transport-timeout", "wait-expired")
                rec_floor = bool(rec_fault.budget.at_floor) if rec_fault.budget is not None else False
                active_history.append(
                    FaultRecord(
                        location=f"{entry['id']}:recover",
                        kind=rec_fault.kind,
                        censored=rec_censored,
                        at_floor=rec_floor,
                    )
                )
                active_policy.on_fault(rec_fault, active_history)
                return _make_instrument_fault_record(
                    entry,
                    rec_fault,
                    reason=f"ensure-session recovery faulted ({rec_fault.kind}) after {fault.kind} at {entry['id']}",
                    fault_report=active_policy.fault_report(),
                )
        except Exception as exc:
            return _format_operation_record(
                entry,
                verdict="HARD_VIOLATION",
                samples=0,
                errors=1,
                work_proof=0,
                t_floor_ms=VSYNC_MS,
                median_ms=0.0,
                p95_ms=0.0,
                range_ms=0.0,
                violations=[f"handler-exception:{type(exc).__name__}:{exc}"],
            )
    raise RuntimeError(f"unreachable recovery state for {entry['id']}")


def run_self_test_leak(
    slope_evaluator: Callable[..., Any] | None = None,
) -> tuple[int, dict[str, Any]]:
    eval_fn = slope_evaluator or oracles.evaluate_resource_slope
    warmup = 3
    measure = 10
    total = warmup + measure

    mem_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0,
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    sawtooth_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else (2.0 * (i - warmup) - (1.2 if i % 3 == 0 else 0.0))),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0 + (0.4 if i % 2 == 0 else -0.2),
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    fd_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0,
            "nativeHeapMb": 140.0,
            "dalvikHeapMb": 48.0,
            "fdCount": 84 + (0 if i < warmup else 2 * (i - warmup + 1)),
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    combined_leak_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "nativeHeapMb": 140.0 + (0.0 if i < warmup else 2.0 * (i - warmup)),
            "dalvikHeapMb": 48.0,
            "fdCount": 84 + (0 if i < warmup else 2 * (i - warmup + 1)),
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    clean_plateau_snaps = [
        {
            "cycle": i,
            "totalPssMb": 320.0 + (0.15 if i % 2 == 0 else -0.15),
            "nativeHeapMb": 140.0 + (0.10 if i % 3 == 0 else -0.10),
            "dalvikHeapMb": 48.0,
            "fdCount": 84,
            "threadCount": 46,
            "activeVideoDecoders": 0,
            "activeSurfaces": 0,
        }
        for i in range(total)
    ]

    v_mem, m_mem, viol_mem, _ = normalize_oracle_verdict(
        eval_fn(mem_leak_snaps, warmup_cycles=warmup)
    )
    v_saw, m_saw, viol_saw, _ = normalize_oracle_verdict(
        eval_fn(sawtooth_leak_snaps, warmup_cycles=warmup)
    )
    v_fd, m_fd, viol_fd, _ = normalize_oracle_verdict(
        eval_fn(fd_leak_snaps, warmup_cycles=warmup)
    )
    v_comb, m_comb, viol_comb, _ = normalize_oracle_verdict(
        eval_fn(combined_leak_snaps, warmup_cycles=warmup)
    )
    v_clean, m_clean, viol_clean, _ = normalize_oracle_verdict(
        eval_fn(clean_plateau_snaps, warmup_cycles=warmup)
    )

    checks = {
        "plus2MbPerCycleMemoryLeak": {
            "verdict": v_mem,
            "caughtAsHardViolation": v_mem == "HARD_VIOLATION",
            "violations": viol_mem,
            "slopeTStat": m_mem.get("slopeTStat"),
        },
        "sawtoothGcPlus2MbPerCycleLeak": {
            "verdict": v_saw,
            "caughtAsHardViolation": v_saw == "HARD_VIOLATION",
            "violations": viol_saw,
            "slopeTStat": m_saw.get("slopeTStat"),
        },
        "plus2FdHandleLeak": {
            "verdict": v_fd,
            "caughtAsHardViolation": v_fd == "HARD_VIOLATION",
            "violations": viol_fd,
            "handleDeltas": m_fd.get("handleDeltas"),
        },
        "combinedMemoryAndFdLeak": {
            "verdict": v_comb,
            "caughtAsHardViolation": v_comb == "HARD_VIOLATION",
            "violations": viol_comb,
        },
        "cleanPlateauControl": {
            "verdict": v_clean,
            "convergedWithoutFalsePositive": v_clean == "CONVERGED",
            "violations": viol_clean,
        },
    }
    all_ok = (
        checks["plus2MbPerCycleMemoryLeak"]["caughtAsHardViolation"]
        and checks["sawtoothGcPlus2MbPerCycleLeak"]["caughtAsHardViolation"]
        and checks["plus2FdHandleLeak"]["caughtAsHardViolation"]
        and checks["combinedMemoryAndFdLeak"]["caughtAsHardViolation"]
        and checks["cleanPlateauControl"]["convergedWithoutFalsePositive"]
    )
    report = {
        "schema": "enchron-pico.perf-leak-selftest@1",
        "ok": all_ok,
        "checks": checks,
    }
    return (0 if all_ok else 2), report


def evaluate_repeatability_rounds(
    op_id: str,
    round_records: Sequence[dict[str, Any]],
) -> tuple[int, dict[str, Any]]:
    medians = [float(r["medianMs"]) for r in round_records if float(r.get("medianMs") or 0.0) > 0.0]
    ranges = [float(r["rangeMs"]) for r in round_records if r.get("rangeMs") is not None]
    errors_total = sum(int(r.get("errors") or 0) for r in round_records)
    if len(medians) < 2 or errors_total > 0:
        return 2, {
            "schema": "enchron-pico.perf-repeatability@1",
            "operationId": op_id,
            "rounds": len(round_records),
            "status": "Indeterminate",
            "ok": False,
            "reason": "insufficient valid rounds or non-zero execution errors",
            "roundMediansMs": medians,
            "intraRoundRangesMs": ranges,
        }
    median_drift_ms = round(max(medians) - min(medians), 3)
    intra_round_bound_ms = round(max(max(ranges) if ranges else 0.0, VSYNC_MS), 3)
    repeatable = median_drift_ms < intra_round_bound_ms
    return (0 if repeatable else 2), {
        "schema": "enchron-pico.perf-repeatability@1",
        "operationId": op_id,
        "rounds": len(round_records),
        "status": "Repeatable" if repeatable else "Indeterminate",
        "ok": repeatable,
        "medianDriftMs": median_drift_ms,
        "maxIntraRoundRangeMs": round(max(ranges) if ranges else 0.0, 3),
        "effectiveBoundMs": intra_round_bound_ms,
        "roundMediansMs": [round(m, 3) for m in medians],
        "intraRoundRangesMs": [round(r, 3) for r in ranges],
    }


def build_live_context(
    root: Path,
    lane: str,
    profile: str,
) -> PerfRunContext:
    env = transport.toolchain_env()
    hw_profile = machine.probe(root)
    if lane == "simulator" and not hw_profile.target:
        ensured = transport.ensure_emulator_online(env=env)
        if ensured.get("ok"):
            hw_profile = machine.probe(root)

    serial = hw_profile.physical if lane == "device" and hw_profile.physical else (hw_profile.target or "")
    package = RELEASE_PACKAGE if lane == "device" else DEBUG_PACKAGE
    space_pro_online = bool(lane == "device" and hw_profile.physical and not hw_profile.physical.startswith("emulator-"))
    emulator_online = bool(serial)

    budgets = BudgetProvider(timings_directory=root / "TestEvidence/perf/timings")
    effective_lane = lane if lane in ("simulator", "device", "host") else "simulator"
    client = ControllerClient(
        lane=effective_lane,
        budgets=budgets,
        run=transport.in_process_runner,
    )

    def _invoke_live(verb_name: str, payload_args: dict[str, Any]) -> dict[str, Any]:
        cli_args = ["--args-json", json.dumps(payload_args, ensure_ascii=False)]
        if serial:
            cli_args.extend(["--device", serial])
        return dict(client.invoke(verb_name, cli_args).document)

    has_probe = False
    detected_locale = "en"
    if serial and lane == "simulator":
        ens = _invoke_live(
            "ensure-session",
            {"lane": "simulator", "package": DEBUG_PACKAGE, "verifySha256": True},
        )
        has_probe = bool(ens.get("success"))
        raw_loc = (ens.get("payload") or {}).get("locale")
        if isinstance(raw_loc, str) and raw_loc.strip():
            detected_locale = raw_loc.strip()
    elif serial and space_pro_online:
        rel_apk = root / "app/build/outputs/apk/release/app-release.apk"
        ens_args: dict[str, Any] = {"lane": "device", "package": RELEASE_PACKAGE}
        if rel_apk.is_file():
            ens_args["apkPath"] = str(rel_apk)
        ens_dev = _invoke_live("ensure-session", ens_args)
        raw_loc = (ens_dev.get("payload") or {}).get("locale")
        if isinstance(raw_loc, str) and raw_loc.strip():
            detected_locale = raw_loc.strip()
        has_probe = False

    smb_ep = resolve_smb2_endpoint(root, env)

    def _sunshine_probe(host: str, port: int) -> dict[str, Any]:
        if not serial or not has_probe:
            return {"ok": _tcp_reachable(host, port, 1.5), "paired": False, "apps": []}
        resp = _invoke_live(
            "app-command",
            {
                "verb": "moonlightProbeHost",
                "arguments": {"address": host, "port": str(port), "expectFailure": "true"},
            },
        )
        cmd_res = (resp.get("payload") or {}).get("commandResult") or {}
        if not cmd_res.get("ok"):
            return {"ok": False, "paired": False, "apps": []}
        paired = bool(cmd_res.get("paired", False))
        host_id = str(cmd_res.get("hostId") or host)
        apps: list[dict[str, Any]] = []
        if paired:
            apps_resp = _invoke_live(
                "app-command",
                {
                    "verb": "moonlightApps",
                    "arguments": {"hostId": host_id, "expectFailure": "true"},
                },
            )
            apps = list(((apps_resp.get("payload") or {}).get("commandResult") or {}).get("apps") or [])
        return {"ok": True, "paired": paired, "hostId": host_id, "apps": apps}

    sunshine_ep = resolve_sunshine_endpoint(env, probe_fn=_sunshine_probe if serial else None)

    capabilities = {
        "emulator": emulator_online,
        "space-pro": space_pro_online,
        "host-smb2": bool(smb_ep["ready"]),
        "lan-sunshine": bool(sunshine_ep["ready"]),
    }
    reasons = {
        "space-pro": "" if space_pro_online else "missing prerequisite: physical PICO Space Pro headset (lane=device)",
        "host-smb2": str(smb_ep.get("reason") or ""),
        "lan-sunshine": str(sunshine_ep.get("reason") or ""),
    }

    return PerfRunContext(
        root=root,
        lane=lane,
        profile=profile,
        serial=serial,
        package=package,
        env=env,
        selector_registry=SelectorRegistry(root),
        has_probe=has_probe,
        capabilities=capabilities,
        capability_reasons=reasons,
        smb_endpoint=smb_ep,
        sunshine_endpoint=sunshine_ep,
        active_locale=detected_locale,
        budgets=budgets,
        client=client,
    )


def parse_ops_filter(raw_ops: str | None) -> list[str]:
    if not raw_ops:
        return list(CANONICAL_59_OP_IDS)
    requested = [tok.strip().upper() for tok in raw_ops.split(",") if tok.strip()]
    unknown = [op for op in requested if op not in EXPECTED_59_OP_IDS]
    if unknown:
        raise ValueError(f"unknown operation IDs in --ops: {unknown}")
    return requested


def run_perf_matrix(
    root: Path,
    *,
    lane: str = "simulator",
    profile: str = "full",
    selected_ops: Sequence[str] | None = None,
    output_path: Path | None = None,
    merge_into_path: Path | None = None,
    ctx_override: PerfRunContext | None = None,
    as_json: bool = False,
) -> tuple[int, dict[str, Any]]:
    matrix = load_perf_matrix(root)
    ops_map: dict[str, dict[str, Any]] = matrix["operations"]
    op_ids = list(selected_ops) if selected_ops is not None else list(CANONICAL_59_OP_IDS)

    started_at = _now_iso()
    policy = RecoveryPolicy()
    history: list[FaultRecord] = []
    results: dict[str, dict[str, Any]] = {}
    if merge_into_path is not None:
        merge_file = merge_into_path if merge_into_path.is_absolute() else (root / merge_into_path)
        if merge_file.is_file():
            existing_doc = json.loads(merge_file.read_text(encoding="utf-8"))
            if isinstance(existing_doc, dict) and isinstance(existing_doc.get("operations"), dict):
                started_at = str(existing_doc.get("startedAt") or started_at)
                for cid in CANONICAL_59_OP_IDS:
                    if cid in existing_doc["operations"]:
                        results[cid] = dict(existing_doc["operations"][cid])
    preserve_cm = (
        transport.preserve_user_sources(None, env=transport.toolchain_env())
        if (ctx_override is None and lane == "simulator")
        else contextlib.nullcontext()
    )
    with preserve_cm:
        ctx = ctx_override or build_live_context(root, lane, profile)
        progress_file = root / "TestEvidence/perf" / f"{lane}-live-progress.json"
        progress_file.parent.mkdir(parents=True, exist_ok=True)
        for op_id in op_ids:
            entry = ops_map[op_id]
            rec = execute_single_operation(ctx, entry, policy=policy, history=history)
            results[op_id] = rec
            if ctx_override is None:
                progress_file.write_text(
                    json.dumps(
                        {
                            "completed": len(results),
                            "total": len(op_ids),
                            "latestOp": op_id,
                            "operations": results,
                        },
                        indent=2,
                        ensure_ascii=False,
                    )
                    + "\n",
                    encoding="utf-8",
                )
            if not as_json:
                print(
                    f"[{rec['id']}] verdict={rec['verdict']} median={rec['medianMs']:.2f}ms "
                    f"floor={rec['tFloorMs']:.2f}ms eta={rec['efficiencyEta']:.2f} "
                    f"mainMax={rec['maxMainThreadRunningMs']:.2f}ms "
                    f"work={rec['workProof']} limiter={rec['topLimiterSlice'] or '-'}",
                    flush=True,
                )

    counts = {
        "CONVERGED": sum(1 for r in results.values() if r["verdict"] == "CONVERGED"),
        "FLOOR_BOUND": sum(1 for r in results.values() if r["verdict"] == "FLOOR_BOUND"),
        "WASTE_BOUND": sum(1 for r in results.values() if r["verdict"] == "WASTE_BOUND"),
        "HARD_VIOLATION": sum(1 for r in results.values() if r["verdict"] == "HARD_VIOLATION"),
        "BLOCKED": sum(1 for r in results.values() if r["verdict"] == "BLOCKED"),
        "INSTRUMENT_FAULT": sum(1 for r in results.values() if r["verdict"] == "INSTRUMENT_FAULT"),
    }
    errors_total = sum(int(r.get("errors") or 0) for r in results.values())

    sanitized_target = (
        ("emulator" if ctx.serial else None)
        if lane == "simulator"
        else ("physical-device" if ctx.serial else None)
    )
    report = {
        "schema": BASELINE_REPORT_SCHEMA,
        "matrixSchema": MATRIX_SCHEMA,
        "lane": lane,
        "profile": profile,
        "package": ctx.package,
        "targetSerial": sanitized_target,
        "startedAt": started_at,
        "finishedAt": _now_iso(),
        "capabilities": dict(ctx.capabilities),
        "summary": {
            "totalOperations": len(results),
            "executedOperations": len(results) - counts["BLOCKED"],
            "converged": counts["CONVERGED"],
            "floorBound": counts["FLOOR_BOUND"],
            "wasteBound": counts["WASTE_BOUND"],
            "hardViolation": counts["HARD_VIOLATION"],
            "blocked": counts["BLOCKED"],
            "instrumentFault": counts["INSTRUMENT_FAULT"],
            "errorsTotal": errors_total,
            "faultReport": policy.fault_report(),
        },
        "operations": results,
    }

    resolved_output = output_path or merge_into_path
    if resolved_output is None and ctx_override is None:
        if len(results) == len(CANONICAL_59_OP_IDS):
            default_name = "device-baseline.json" if lane == "device" else "simulator-baseline.json"
            resolved_output = root / "config/perf" / default_name
        else:
            resolved_output = root / "TestEvidence/perf" / f"{lane}-subset-baseline.json"

    if resolved_output is not None:
        out_file = resolved_output if resolved_output.is_absolute() else (root / resolved_output)
        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    exit_code = 0 if errors_total == 0 else 2
    return exit_code, report


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="run_perf_baseline")
    parser.add_argument("--root", type=Path, default=REPOSITORY_ROOT)
    parser.add_argument("--lane", choices=("simulator", "device"), default="simulator")
    parser.add_argument("--ops", default=None)
    parser.add_argument("--profile", choices=("full", "quick"), default="full")
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--merge-into", type=Path, default=None, dest="merge_into")
    parser.add_argument("--repeatability-op", default=None)
    parser.add_argument("--repeatability-rounds", type=int, default=5)
    parser.add_argument("--self-test-leak", action="store_true")
    parser.add_argument("--json", action="store_true", dest="as_json")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    root = args.root.resolve()

    if args.self_test_leak:
        rc, payload = run_self_test_leak()
        if args.as_json:
            print(json.dumps(payload, indent=2, ensure_ascii=False))
        else:
            status_word = "PASS" if rc == 0 else "FAIL"
            print(f"{status_word} --self-test-leak: {json.dumps(payload['checks'])}")
        return rc

    if args.repeatability_op:
        op_id = str(args.repeatability_op).strip().upper()
        if op_id not in EXPECTED_59_OP_IDS:
            raise SystemExit(f"unknown --repeatability-op: {op_id}")
        matrix = load_perf_matrix(root)
        entry = matrix["operations"][op_id]
        policy = RecoveryPolicy()
        history: list[FaultRecord] = []
        round_records: list[dict[str, Any]] = []
        preserve_cm = (
            transport.preserve_user_sources(None, env=transport.toolchain_env())
            if args.lane == "simulator"
            else contextlib.nullcontext()
        )
        with preserve_cm:
            ctx = build_live_context(root, args.lane, args.profile)
            for _ in range(max(2, int(args.repeatability_rounds))):
                round_records.append(
                    execute_single_operation(ctx, entry, policy=policy, history=history)
                )
        rc, rep_doc = evaluate_repeatability_rounds(op_id, round_records)
        if args.output is not None:
            out_p = args.output if args.output.is_absolute() else (root / args.output)
            out_p.parent.mkdir(parents=True, exist_ok=True)
            out_p.write_text(json.dumps(rep_doc, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        if args.as_json:
            print(json.dumps(rep_doc, indent=2, ensure_ascii=False))
        else:
            print(
                f"[repeatability] {op_id}: status={rep_doc['status']} "
                f"drift={rep_doc.get('medianDriftMs')}ms bound={rep_doc.get('effectiveBoundMs')}ms"
            )
        return rc

    selected = parse_ops_filter(args.ops)
    rc, report = run_perf_matrix(
        root,
        lane=args.lane,
        profile=args.profile,
        selected_ops=selected,
        output_path=args.output,
        merge_into_path=args.merge_into,
        as_json=args.as_json,
    )
    if args.as_json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
