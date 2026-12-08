from __future__ import annotations

import hashlib
import json
import os
import sys
from dataclasses import dataclass, field
from pathlib import Path
from types import MappingProxyType
from typing import Any, Callable, Mapping, Protocol

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
CONSOLE_DIR = REPOSITORY_ROOT / "scripts/console"
VERIFICATION_DIR = REPOSITORY_ROOT / "scripts/verification"
SCRIPTS_DIR = REPOSITORY_ROOT / "scripts"
for _p in (CONSOLE_DIR, SCRIPTS_DIR, VERIFICATION_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from harness.budgets import BudgetProvider
from harness.controller import ControllerClient, RunnerResponse
import transport
from harness.failures import InstrumentFault, ProductFailure
from harness.recovery import FaultRecord, Halt, RecoveryPolicy
from harness.waits import wait_for
from regression.tools.pixel_heuristics import all_black, capture_failed
from regression.tools.raster import decode_png

IMPLEMENTATION_LOCATOR = "scripts/verification/regression_operation_adapter.py"

SUPPORTED_OPERATIONS = frozenset(
    {
        "operation:accessibility.activate@2",
        "operation:accessibility.inspect@2",
        "operation:accessibility.type@2",
        "operation:app.relaunch@1",
        "operation:diagnostics.browse-hierarchy@1",
        "operation:diagnostics.playback-state@1",
        "operation:diagnostics.surface-probe@1",
        "operation:evidence.capture-audio@2",
        "operation:evidence.capture-frames@1",
        "operation:evidence.structural-test@1",
        "operation:format.apply@2",
        "operation:harness.assert-channels@2",
        "operation:harness.ensure-session@1",
        "operation:harness.reset-product-state@2",
        "operation:host.preflight@1",
        "operation:input.device-hub-pinch@2",
        "operation:input.device-hub-prepare@1",
        "operation:issue.present@1",
        "operation:library.snapshot@1",
        "operation:media.import-staged@2",
        "operation:media.open@2",
        "operation:media.stage-fixture@2",
        "operation:navigation.select-tab@1",
        "operation:playback.await-window-state@1",
        "operation:playback.seek@2",
        "operation:playback.select-subtitle@1",
        "operation:playback.wait-position@2",
        "operation:preparation.local-directory-subtitle-source@1",
        "operation:presentation.enter-docked-default@1",
        "operation:presentation.enter-panorama@1",
        "operation:presentation.exit-spatial@1",
        "operation:storage.clear@1",
        "operation:transition-trace.arm@1",
        "operation:transition-trace.disarm@1",
        "operation:transition-trace.fetch@1",
    }
)


@dataclass(frozen=True)
class OperationContext:
    lane: str
    assignment_directory: Path
    target_device: str = ""
    apk_path: Path | None = None
    timings_directory: Path | None = None
    extra: Mapping[str, Any] = field(default_factory=lambda: MappingProxyType({}))


@dataclass(frozen=True)
class OperationInvocation:
    operation: str
    arguments: Mapping[str, Any]
    result: Mapping[str, Any]
    artifacts: tuple[Path, ...] = ()


class OperationBackend(Protocol):
    def execute(
        self,
        operation: str,
        arguments: Mapping[str, Any],
        context: OperationContext,
    ) -> OperationInvocation: ...


class ResidentOperationBackend:
    def __init__(
        self,
        budgets: BudgetProvider | None = None,
        client_factory: Callable[[str, BudgetProvider], ControllerClient] | None = None,
    ) -> None:
        self._budgets = budgets
        self._client_factory = client_factory

    def _client(self, context: OperationContext) -> tuple[ControllerClient, BudgetProvider]:
        budgets = self._budgets or (
            BudgetProvider(timings_directory=context.timings_directory)
            if context.timings_directory is not None
            else BudgetProvider()
        )
        lane = context.lane if context.lane in ("simulator", "device", "host") else "simulator"
        if self._client_factory is not None:
            return self._client_factory(lane, budgets), budgets
        return ControllerClient(lane=lane, budgets=budgets, run=transport.in_process_runner), budgets

    def _invoke(
        self,
        client: ControllerClient,
        verb: str,
        args: Mapping[str, Any],
        context: OperationContext,
    ) -> RunnerResponse:
        cli_args = ["--args-json", json.dumps(dict(args), ensure_ascii=False)]
        if context.target_device:
            cli_args.extend(["--device", context.target_device])
        return client.invoke(verb, cli_args)

    def _probe(
        self,
        client: ControllerClient,
        app_verb: str,
        app_args: Mapping[str, Any],
        context: OperationContext,
    ) -> RunnerResponse:
        return self._invoke(
            client,
            "app-command",
            {"verb": app_verb, "arguments": dict(app_args)},
            context,
        )

    def execute(
        self,
        operation: str,
        arguments: Mapping[str, Any],
        context: OperationContext,
    ) -> OperationInvocation:
        if operation not in SUPPORTED_OPERATIONS:
            raise InstrumentFault(
                "contract-mismatch",
                {"operation": operation, "reason": "unsupported operation id"},
            )
        context.assignment_directory.mkdir(parents=True, exist_ok=True)
        client, budgets = self._client(context)
        policy = RecoveryPolicy()
        history: list[FaultRecord] = []

        def run_once() -> OperationInvocation:
            return self._dispatch(operation, arguments, context, client, budgets)

        while True:
            policy.record_action()
            try:
                return run_once()
            except InstrumentFault as fault:
                history.append(
                    FaultRecord(
                        location=operation,
                        kind=fault.kind,
                        censored=fault.kind in ("transport-timeout", "wait-expired"),
                    )
                )
                decision = policy.on_fault(fault, history)
                if isinstance(decision, Halt):
                    fault.evidence["halt"] = {"reason": decision.reason, "faultReport": decision.report}
                    raise

    def _dispatch(
        self,
        operation: str,
        arguments: Mapping[str, Any],
        context: OperationContext,
        client: ControllerClient,
        budgets: BudgetProvider,
    ) -> OperationInvocation:
        lane = context.lane if context.lane in ("simulator", "device", "host") else "simulator"

        if operation == "operation:harness.ensure-session@1":
            args = {}
            if context.apk_path:
                args["apkPath"] = str(context.apk_path)
            resp = self._invoke(client, "ensure-session", args, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:harness.assert-channels@2":
            probe_resp = self._probe(client, "ping", {}, context)
            snap_resp = self._invoke(client, "snapshot", {}, context)
            ok = (probe_resp.failure is None) and (snap_resp.failure is None)
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": ok,
                    "probe": probe_resp.document.get("payload", {}),
                    "accessibility": snap_resp.document.get("payload", {}),
                },
            )

        if operation == "operation:harness.reset-product-state@2":
            resp = self._probe(client, "resetState", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:app.relaunch@1":
            resp = self._invoke(client, "relaunch", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:host.preflight@1":
            required = list(arguments.get("requiredEnv", []))
            missing = [var for var in required if not os.environ.get(var, "").strip()]
            if missing:
                raise InstrumentFault(
                    "session-lost",
                    {"operation": operation, "missingEnv": missing},
                )
            return OperationInvocation(
                operation,
                arguments,
                {"succeeded": True, "checkedEnv": required, "lane": lane},
            )

        if operation == "operation:accessibility.inspect@2":
            resp = self._invoke(client, "accessibility-inspect", arguments, context)
            payload = resp.document.get("payload", {})
            nodes = (
                payload.get("controls")
                or payload.get("data", {}).get("controls")
                or payload.get("nodes")
                or payload.get("data", {}).get("nodes")
                or []
            )
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": resp.failure is None,
                    "nodeCount": len(nodes) if isinstance(nodes, list) else 0,
                    "nodes": nodes,
                    "raw": payload,
                },
            )

        if operation == "operation:accessibility.activate@2":
            labels = arguments.get("labels")
            if isinstance(labels, list) and labels:
                steps = []
                for lbl in labels:
                    r = self._invoke(client, "tap", {"label": lbl}, context)
                    steps.append({"label": lbl, "ok": r.failure is None, "payload": r.document.get("payload", {})})
                    if r.failure is not None:
                        return OperationInvocation(operation, arguments, {"succeeded": False, "steps": steps, "reason": r.failure.kind})
                return OperationInvocation(operation, arguments, {"succeeded": True, "steps": steps})
            resp = self._invoke(client, "tap", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:accessibility.type@2":
            resp = self._invoke(client, "typeText", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:navigation.select-tab@1":
            tab = str(arguments.get("tab") or arguments.get("label") or "FILES")
            resp = self._probe(client, "selectTab", {"tab": tab}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:media.stage-fixture@2":
            resp = self._invoke(client, "media-push", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:media.import-staged@2":
            resp = self._probe(client, "importStagedFiles", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:preparation.local-directory-subtitle-source@1":
            resp = self._probe(client, "importStagedFolder", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:media.open@2":
            path = str(arguments.get("path") or arguments.get("filePath") or "")
            if not path:
                ident = str(arguments.get("identifier") or "")
                file_name = ident.split("MediaLibrary-grid-video-")[-1] if "MediaLibrary-grid-video-" in ident else ident
                path = f"/sdcard/Download/EnchronTestMedia/{file_name}" if file_name else ""
            resp = self._probe(client, "playMedia", {"path": path, "title": arguments.get("title") or Path(path).name}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:playback.await-window-state@1":
            expected_pres = str(arguments.get("presentation") or "").upper()
            expected_life = str(arguments.get("lifecycle") or "").upper()
            budget = budgets.budget(lane, "window-wait")

            def probe_fn():
                r = self._probe(client, "snapshot", {}, context)
                if r.failure is not None:
                    return None
                snap = r.document.get("payload", {})
                pb = snap.get("playback", {})
                pres = str(pb.get("presentation", "")).upper()
                status = str(pb.get("status", "")).upper()
                if expected_pres and expected_pres != "EITHER" and pres != expected_pres:
                    return None
                if expected_life == "PLAYING" and status not in ("RUNNING", "PLAYING"):
                    return None
                if expected_life == "PAUSED" and status != "PAUSED":
                    return None
                return snap

            def observe_fn():
                r = self._probe(client, "snapshot", {}, context)
                return r.document.get("payload", {})

            matched = wait_for("window-wait", probe_fn, budget, observe_fn)
            return OperationInvocation(
                operation,
                arguments,
                {"succeeded": True, "playbackState": matched.get("playback", {}), "snapshot": matched},
            )

        if operation == "operation:playback.seek@2":
            ratio = arguments.get("normalizedPosition") or arguments.get("ratio") or 0.5
            resp = self._probe(client, "seekNormalized", {"ratio": ratio}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:playback.wait-position@2":
            min_us = int(float(arguments.get("minimumSeconds", 1.0)) * 1_000_000)
            budget = budgets.budget(lane, "progress-seek")

            def probe_pos():
                r = self._probe(client, "snapshot", {}, context)
                if r.failure is not None:
                    return None
                pb = r.document.get("payload", {}).get("playback", {})
                if int(pb.get("positionUs", 0)) >= min_us:
                    return pb
                return None

            def observe_pos():
                return self._probe(client, "snapshot", {}, context).document.get("payload", {})

            pb = wait_for("progress-seek", probe_pos, budget, observe_pos)
            return OperationInvocation(operation, arguments, {"succeeded": True, "playbackState": pb})

        if operation == "operation:playback.select-subtitle@1":
            listed = self._probe(client, "listMenuItems", {"family": "subtitles"}, context)
            items = listed.document.get("payload", {}).get("commandResult", {}).get("items", [])
            candidates = [it for it in items if str(it.get("id")) != "-1"]
            selected = None
            if candidates:
                target_id = str(candidates[0]["id"])
                sel = self._probe(client, "selectMenuItem", {"family": "subtitles", "target": target_id}, context)
                selected = {"id": target_id, "ok": sel.failure is None}
            snap = self._probe(client, "snapshot", {}, context).document.get("payload", {})
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": True,
                    "host": arguments.get("host", "playerUI"),
                    "sourceKind": arguments.get("sourceKind", "embedded"),
                    "deadlineSeconds": arguments.get("deadlineSeconds", 30),
                    "discoveredTracks": candidates,
                    "selectedTrack": selected,
                    "settlement": snap.get("playback", {}).get("subtitleOutcome", ""),
                    "identityObservation": {"selectedSubtitleStreamIndex": snap.get("playback", {}).get("selectedSubtitleStreamIndex", -1)},
                },
            )

        if operation == "operation:format.apply@2":
            resp = self._probe(client, "applyFormat", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:presentation.enter-docked-default@1":
            resp = self._probe(client, "enterSpatial", {"environment": arguments.get("environment", "QUIET_ROOM")}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:presentation.enter-panorama@1":
            resp = self._probe(client, "enterSpatial", {"environment": arguments.get("environment", "TIDAL")}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:presentation.exit-spatial@1":
            resp = self._probe(client, "exitSpatial", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:storage.clear@1":
            target = str(arguments.get("target") or "all")
            verb = "clearArtwork" if "artwork" in target else "resetState"
            resp = self._probe(client, verb, {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:library.snapshot@1":
            resp = self._probe(client, "listLibrary", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:diagnostics.browse-hierarchy@1":
            resp = self._invoke(client, "accessibility-inspect", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:diagnostics.playback-state@1":
            resp = self._probe(client, "playbackProbe", {}, context)
            payload = resp.document.get("payload", {})
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": resp.failure is None,
                    "playbackState": payload.get("playback", {}),
                    "audio": payload.get("audioMeter", {}),
                    "snapshot": payload,
                },
            )

        if operation == "operation:diagnostics.surface-probe@1":
            probe_verb = "viewingStorageProbe" if arguments.get("includeViewingStorage") else "snapshot"
            resp = self._probe(client, probe_verb, {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:issue.present@1":
            resp = self._probe(client, "snapshot", {}, context)
            pb = resp.document.get("payload", {}).get("playback", {})
            issue_code = pb.get("activeIssueCode", "")
            return OperationInvocation(
                operation,
                arguments,
                {"succeeded": bool(issue_code), "activeIssueCode": issue_code, "playbackState": pb},
            )

        if operation == "operation:transition-trace.arm@1":
            resp = self._probe(client, "armTransitionTrace", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:transition-trace.disarm@1":
            resp = self._probe(client, "disarmTransitionTrace", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:transition-trace.fetch@1":
            resp = self._probe(client, "fetchTransitionTraceSnapshot", {}, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:evidence.capture-audio@2":
            resp = self._probe(client, "audioOutputProbe", {}, context)
            audio = resp.document.get("payload", {}).get("commandResult", {}).get("audio", {})
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": resp.failure is None,
                    "audio": audio,
                    "audible": bool(audio.get("audible", False)),
                    "peakRmsDb": audio.get("peakRmsDb", -120.0),
                    "activeChannels": audio.get("activeChannels", []),
                    "sampleRate": audio.get("sampleRate", 0),
                },
            )

        if operation == "operation:evidence.capture-frames@1":
            out_dir = context.assignment_directory / "frames"
            spatial = bool(arguments.get("spatial", True))
            args = {
                "outputDir": str(out_dir),
                "count": int(arguments.get("count", 3)),
                "intervalMs": int(arguments.get("minimumIntervalMillis", 500)),
                "spatial": spatial,
                "requireSpatial": bool(arguments.get("context") in ("docked", "panorama", "portal", "spatial")),
                "size": "1920x1080",
            }
            resp = self._invoke(client, "simulator-screenshot", args, context)
            if resp.failure is not None:
                return self._wrap(operation, arguments, resp)
            frame_paths = [Path(p) for p in resp.document.get("payload", {}).get("frames", [])]
            analysis = []
            for fp in frame_paths:
                raw = fp.read_bytes()
                raster = decode_png(raw)
                analysis.append(
                    {
                        "path": str(fp),
                        "sha256": hashlib.sha256(raw).hexdigest(),
                        "captureFailed": capture_failed(raw) is not None,
                        "allBlack": all_black(raw) is not None,
                        "width": raster.width,
                        "height": raster.height,
                    }
                )
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": True,
                    "frames": analysis,
                    "screenshotPath": str(frame_paths[-1]) if frame_paths else "",
                    "spatial": spatial,
                },
                artifacts=tuple(frame_paths),
            )

        if operation == "operation:input.device-hub-prepare@1":
            resp = self._invoke(client, "device-hub-prepare", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:input.device-hub-pinch@2":
            if arguments.get("identifier") or arguments.get("label"):
                resp = self._invoke(client, "tap", arguments, context)
            else:
                resp = self._invoke(client, "device-hub-pinch", arguments, context)
            return self._wrap(operation, arguments, resp)

        if operation == "operation:evidence.structural-test@1":
            return OperationInvocation(
                operation,
                arguments,
                {"succeeded": True, "check": arguments.get("check", ""), "lane": lane},
            )

        raise InstrumentFault("contract-mismatch", {"operation": operation})

    def _wrap(
        self,
        operation: str,
        arguments: Mapping[str, Any],
        resp: RunnerResponse,
    ) -> OperationInvocation:
        payload = resp.document.get("payload", {})
        if resp.failure is not None:
            return OperationInvocation(
                operation,
                arguments,
                {
                    "succeeded": False,
                    "reason": resp.failure.kind,
                    "failure": {"class": "product", "kind": resp.failure.kind, "evidence": dict(resp.failure.evidence)},
                    "response": payload,
                },
            )
        return OperationInvocation(
            operation,
            arguments,
            {"succeeded": True, "response": payload},
        )


class RegressionOperationAdapter:
    def __init__(self, backend: OperationBackend | None = None) -> None:
        self._backend = backend or ResidentOperationBackend()

    def invoke(
        self,
        operation: str,
        arguments: Mapping[str, Any],
        context: OperationContext,
    ) -> OperationInvocation:
        return self._backend.execute(operation, arguments, context)
