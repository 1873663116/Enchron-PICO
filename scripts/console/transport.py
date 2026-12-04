#!/usr/bin/env python3
from __future__ import annotations

import argparse
import contextlib
import fcntl
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Iterator

REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
TOOLCHAIN_ENV = Path(os.environ.get("PICO_TOOLCHAIN_ROOT", "/Volumes/Cortisol/DevSpace/PicoToolchain")) / "env.sh"
DEBUG_PACKAGE = "com.xiongzhipeng.enchron.debug"
PROBE_PORT = 18765
STAGED_MEDIA_ROOT = "/sdcard/Download/EnchronTestMedia"

EXIT_SUCCESS = 0
EXIT_UNCAUGHT_EXCEPTION = 1
EXIT_REPORTED_FAILURE = 2

PRODUCT_FAILURE_KINDS = frozenset({"assertion-mismatch", "app-crashed"})

_CACHED_ENV: dict[str, str] | None = None


def toolchain_env() -> dict[str, str]:
    global _CACHED_ENV
    if _CACHED_ENV is not None:
        return dict(_CACHED_ENV)
    env = os.environ.copy()
    if TOOLCHAIN_ENV.is_file():
        cmd = f'source "{TOOLCHAIN_ENV}" >/dev/null 2>&1 && env -0'
        out = subprocess.check_output(["bash", "-c", cmd])
        for entry in out.split(b"\x00"):
            if b"=" in entry:
                k, v = entry.split(b"=", 1)
                env[k.decode("utf-8", "ignore")] = v.decode("utf-8", "ignore")
    _CACHED_ENV = env
    return dict(env)


def attach_failure(
    kind: str,
    diagnosis: str,
    observations: list[dict[str, Any]] | None = None,
    extra_payload: dict[str, Any] | None = None,
) -> dict[str, Any]:
    failure_class = "product" if kind in PRODUCT_FAILURE_KINDS else "instrument"
    doc: dict[str, Any] = {
        "success": False,
        "payload": extra_payload or {},
        "failure": {
            "class": failure_class,
            "kind": kind,
            "evidence": {
                "diagnosis": diagnosis,
                "observations": observations or [],
            },
        },
    }
    return doc


def ok_response(payload: dict[str, Any]) -> dict[str, Any]:
    return {"success": True, "payload": payload}


def _run(
    cmd: list[str],
    timeout_seconds: float,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        timeout=timeout_seconds,
        env=env or toolchain_env(),
        check=False,
    )


def resolve_device_serial(preferred: str | None = None, env: dict[str, str] | None = None) -> str | None:
    resolved_env = env or toolchain_env()
    explicit = (
        (preferred or "").strip()
        or resolved_env.get("PICO_CLI_DEVICE", "").strip()
        or resolved_env.get("ENCHRON_ADB_SERIAL", "").strip()
    )
    proc = _run(["adb", "devices"], timeout_seconds=10.0, env=resolved_env)
    if proc.returncode != 0:
        return None
    online = [
        line.split("\t")[0].strip()
        for line in proc.stdout.splitlines()
        if "\tdevice" in line
    ]
    if explicit:
        return explicit if explicit in online else None
    emu = next((s for s in online if s.startswith("emulator-")), None)
    return emu or (online[0] if online else None)


@contextlib.contextmanager
def device_lock(serial: str) -> Iterator[Path]:
    safe = serial.replace("/", "_").replace(":", "_")
    lock_path = Path(tempfile.gettempdir()) / f"enchron-pico-device-{safe}.lock"
    handle = lock_path.open("a+", encoding="utf-8")
    try:
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise RuntimeError(f"concurrent invocation rejected for device {serial}") from exc
        handle.seek(0)
        handle.truncate()
        handle.write(f"{os.getpid()}\n")
        handle.flush()
        yield lock_path
    finally:
        with contextlib.suppress(OSError):
            fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        handle.close()


def ensure_probe_forward(serial: str, env: dict[str, str]) -> None:
    proc = _run(
        ["adb", "-s", serial, "forward", f"tcp:{PROBE_PORT}", f"tcp:{PROBE_PORT}"],
        timeout_seconds=10.0,
        env=env,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"adb forward failed: {proc.stderr.strip() or proc.stdout.strip()}")


def probe_http(verb: str, params: dict[str, Any] | None = None, timeout_seconds: float = 15.0) -> dict[str, Any]:
    query: dict[str, str] = {"verb": verb}
    for key, value in (params or {}).items():
        if value is not None:
            query[str(key)] = str(value)
    url = f"http://127.0.0.1:{PROBE_PORT}/command?{urllib.parse.urlencode(query)}"
    with urllib.request.urlopen(url, timeout=timeout_seconds) as resp:
        raw = resp.read().decode("utf-8")
        return json.loads(raw)


def _parse_json_stdout(stdout: str) -> dict[str, Any] | None:
    text = stdout.strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
        return parsed if isinstance(parsed, dict) else {"value": parsed}
    except json.JSONDecodeError:
        start = text.find("{")
        end = text.rfind("}")
        if start >= 0 and end > start:
            try:
                parsed = json.loads(text[start : end + 1])
                return parsed if isinstance(parsed, dict) else {"value": parsed}
            except json.JSONDecodeError:
                return None
        return None


def _interact_query(serial: str, env: dict[str, str], timeout_seconds: float, extra_args: list[str] | None = None) -> dict[str, Any]:
    cmd = ["pico-cli", "interact", "query", "-d", serial, "--package", DEBUG_PACKAGE, "--format", "json"]
    if extra_args:
        cmd.extend(extra_args)
    proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
    parsed = _parse_json_stdout(proc.stdout)
    if proc.returncode != 0 or parsed is None:
        return attach_failure(
            "response-undecodable" if proc.returncode == 0 else "app-not-running",
            f"pico-cli interact query failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
        )
    return ok_response(parsed)


def _wait_ready(serial: str, env: dict[str, str], deadline_seconds: float) -> dict[str, Any]:
    end = time.monotonic() + max(deadline_seconds, 5.0)
    last_err = "readiness timeout"
    while time.monotonic() < end:
        try:
            ensure_probe_forward(serial, env)
            ping = probe_http("ping", timeout_seconds=5.0)
            if ping.get("commandResult", {}).get("ok") is True:
                q = _interact_query(serial, env, timeout_seconds=10.0)
                if q.get("success"):
                    payload = q["payload"]
                    nodes = (
                        payload.get("controls")
                        or payload.get("data", {}).get("controls")
                        or payload.get("nodes")
                        or payload.get("data", {}).get("nodes")
                    )
                    if isinstance(nodes, list) and len(nodes) > 0:
                        return ok_response(
                            {
                                "serial": serial,
                                "package": DEBUG_PACKAGE,
                                "nodeCount": len(nodes),
                                "probe": ping,
                            }
                        )
                    last_err = "interact query returned empty nodes"
                else:
                    last_err = q.get("failure", {}).get("evidence", {}).get("diagnosis", "query failed")
            else:
                last_err = "probe ping returned ok=false"
        except Exception as exc:
            last_err = str(exc)
        time.sleep(0.4)
    return attach_failure("wait-expired", f"app did not become ready within {deadline_seconds:.1f}s: {last_err}")


def _resolve_media_source(raw: str, env: dict[str, str]) -> Path:
    if raw.startswith("testmedia:"):
        rel = raw[len("testmedia:"):].lstrip("/")
        root = Path(env.get("ENCHRON_TEST_MEDIA_ROOT", str(REPOSITORY_ROOT.parent / "TestMedia")))
        return root / rel
    if raw == "builtin:gen-ass-mkv":
        out_dir = REPOSITORY_ROOT / ".scratch/fixtures"
        out_dir.mkdir(parents=True, exist_ok=True)
        mkv = out_dir / "enchron_gen_ass.mkv"
        if not mkv.is_file() or mkv.stat().st_size < 1024:
            ass = out_dir / "enchron_gen.ass"
            ass.write_text(
                "[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n"
                "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
                "Style: Default,Sans,48,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,20,1\n\n"
                "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
                "Dialogue: 0,0:00:00.10,0:00:09.00,Default,,0,0,0,,Enchron Embedded ASS Canary\n",
                encoding="utf-8",
            )
            _run(
                [
                    "ffmpeg", "-y", "-v", "error",
                    "-f", "lavfi", "-i", "testsrc=duration=10:size=640x360:rate=30",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=10:sample_rate=48000",
                    "-i", str(ass),
                    "-map", "0:v", "-map", "1:a", "-map", "2:s",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-c:s", "ass",
                    str(mkv),
                ],
                timeout_seconds=60.0,
                env=env,
            )
        return mkv
    if raw == "builtin:gen-ext-srt":
        out_dir = REPOSITORY_ROOT / ".scratch/fixtures"
        out_dir.mkdir(parents=True, exist_ok=True)
        srt = out_dir / "enchron_test_sub.srt"
        srt.write_text(
            "1\n00:00:00,100 --> 00:00:25,000\nEnchron Canary External SRT Line\n\n",
            encoding="utf-8",
        )
        return srt
    return Path(raw)


def _run_webdav_fault_probe(
    serial: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    env: dict[str, str],
) -> dict[str, Any]:
    import shutil
    import threading
    if str(REPOSITORY_ROOT / "scripts") not in sys.path:
        sys.path.insert(0, str(REPOSITORY_ROOT / "scripts"))
    from services.faultable_webdav_server import FaultState, FaultableWebDAVServer

    ensure_probe_forward(serial, env)
    recipe = str(arguments.get("recipe") or "healthy")
    source_name = str(arguments.get("name") or f"dav-{recipe}")
    media_dir = Path(tempfile.mkdtemp(prefix="pico-dav-"))
    try:
        sample = _resolve_media_source(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            env,
        )
        if sample.is_file():
            shutil.copy2(sample, media_dir / "clip.mp4")
        else:
            (media_dir / "clip.mp4").write_bytes(b"\x00" * 4096)
        state = FaultState(media_dir)
        state.set_recipe(recipe)
        srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
        port = srv.server_address[1]
        thread = threading.Thread(target=srv.serve_forever, daemon=True)
        thread.start()
        try:
            rev = _run(["adb", "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"], timeout_seconds=15.0, env=env)
            if rev.returncode != 0:
                return attach_failure("runner-crashed", f"adb reverse failed: {rev.stderr.strip()}")
            snap = probe_http(
                "addWebDavSource",
                {
                    "id": source_name,
                    "baseUrl": f"http://127.0.0.1:{port}/",
                    "name": source_name,
                },
                timeout_seconds=min(timeout_seconds, 30.0),
            )
            payload = dict(snap)
            payload["webdavRecipe"] = recipe
            payload["webdavPort"] = port
            payload["serverLog"] = state.snapshot()
            return ok_response(payload)
        finally:
            _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{port}"], timeout_seconds=10.0, env=env)
            srv.shutdown()
            srv.server_close()
    finally:
        shutil.rmtree(media_dir, ignore_errors=True)


def handle_verb(
    verb: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    device_override: str | None = None,
) -> dict[str, Any]:
    env = toolchain_env()
    serial = resolve_device_serial(device_override or arguments.get("device"), env)
    if not serial:
        return attach_failure("session-lost", "no online PICO emulator or device found via adb")

    try:
        with device_lock(serial):
            if verb == "ensure-session":
                apk = arguments.get("apkPath")
                if apk:
                    inst = _run(["pico-cli", "app", "install", str(apk), "--replace", "-d", serial], timeout_seconds=timeout_seconds, env=env)
                    if inst.returncode != 0:
                        return attach_failure("runner-crashed", f"apk install failed: {inst.stderr.strip() or inst.stdout.strip()}")
                launch = _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=30.0, env=env)
                if launch.returncode != 0:
                    return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                return _wait_ready(serial, env, deadline_seconds=min(timeout_seconds, 60.0))

            if verb in ("halt-session", "halt", "terminate", "stop"):
                _run(["pico-cli", "app", "stop", DEBUG_PACKAGE, "-d", serial], timeout_seconds=15.0, env=env)
                _run(["adb", "-s", serial, "forward", "--remove", f"tcp:{PROBE_PORT}"], timeout_seconds=10.0, env=env)
                return ok_response({"serial": serial, "halted": True})

            if verb in ("relaunch", "activate"):
                if verb == "relaunch":
                    _run(["pico-cli", "app", "stop", DEBUG_PACKAGE, "-d", serial], timeout_seconds=15.0, env=env)
                launch = _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=30.0, env=env)
                if launch.returncode != 0:
                    return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                return _wait_ready(serial, env, deadline_seconds=min(timeout_seconds, 60.0))

            if verb in ("snapshot", "accessibility-inspect"):
                extra: list[str] = []
                if arguments.get("includeHidden"):
                    extra.append("--include-hidden")
                return _interact_query(serial, env, timeout_seconds=timeout_seconds, extra_args=extra)

            if verb in ("app-command", "probe"):
                ensure_probe_forward(serial, env)
                app_verb = str(arguments.get("verb") or arguments.get("probe") or "snapshot")
                app_args = arguments.get("arguments") or {}
                if not isinstance(app_args, dict):
                    return attach_failure("contract-mismatch", "app-command arguments must be a JSON object")
                try:
                    snap = probe_http(app_verb, app_args, timeout_seconds=timeout_seconds)
                except (urllib.error.URLError, TimeoutError, OSError) as exc:
                    return attach_failure("app-not-running", f"DebugProbeServer unreachable: {exc}")
                cmd_res = snap.get("commandResult", {})
                if cmd_res.get("ok") is False:
                    return attach_failure(
                        "assertion-mismatch",
                        str(cmd_res.get("error") or f"app-command {app_verb} returned ok=false"),
                        extra_payload=snap,
                    )
                return ok_response(snap)

            if verb == "app-commands":
                ensure_probe_forward(serial, env)
                calls = arguments.get("calls") or []
                if not isinstance(calls, list):
                    return attach_failure("contract-mismatch", "app-commands calls must be a list")
                results = []
                for call in calls:
                    c_verb = str(call.get("verb", "snapshot"))
                    c_args = call.get("arguments") or {}
                    snap = probe_http(c_verb, c_args, timeout_seconds=timeout_seconds)
                    results.append({"verb": c_verb, "result": snap.get("commandResult", {}), "snapshot": snap})
                    if snap.get("commandResult", {}).get("ok") is False:
                        return attach_failure(
                            "assertion-mismatch",
                            f"app-commands step {c_verb} failed: {snap.get('commandResult', {}).get('error')}",
                            extra_payload={"results": results},
                        )
                return ok_response({"results": results})

            if verb in ("tap", "doubleTap", "press", "tapFirstMatch", "tapAnyOf"):
                cmd = ["pico-cli", "interact", "act", "-d", serial, "--package", DEBUG_PACKAGE, "--action", "click", "--format", "json"]
                if arguments.get("identifier"):
                    cmd.extend(["--semantic-id", str(arguments["identifier"])])
                elif arguments.get("node"):
                    cmd.extend(["--node", str(arguments["node"])])
                elif arguments.get("label"):
                    cmd.extend(["--text", str(arguments["label"])])
                elif arguments.get("text"):
                    cmd.extend(["--text", str(arguments["text"])])
                elif arguments.get("identifiers"):
                    ids = arguments["identifiers"]
                    if isinstance(ids, list) and ids:
                        cmd.extend(["--semantic-id", str(ids[0])])
                else:
                    return attach_failure("contract-mismatch", f"{verb} requires identifier, node, label, or text")
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout)
                if proc.returncode != 0 or parsed is None:
                    return attach_failure(
                        "assertion-mismatch",
                        f"interact act failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                    )
                return ok_response(parsed)

            if verb in ("typeText", "replaceText"):
                node_id = arguments.get("node")
                if not node_id:
                    q = _interact_query(serial, env, timeout_seconds=15.0)
                    if not q.get("success"):
                        return q
                    target_id = arguments.get("identifier") or arguments.get("label") or ""
                    nodes = (
                        q["payload"].get("controls")
                        or q["payload"].get("data", {}).get("controls")
                        or q["payload"].get("nodes")
                        or q["payload"].get("data", {}).get("nodes")
                        or []
                    )
                    for item in nodes:
                        if target_id and (
                            item.get("semanticId") == target_id
                            or item.get("name") == target_id
                            or item.get("resourceId", "").endswith(str(target_id))
                        ):
                            node_id = item.get("node") or item.get("id")
                            break
                if not node_id:
                    return attach_failure("assertion-mismatch", f"{verb} could not resolve target node")
                text_val = str(arguments.get("text", ""))
                arg_json = json.dumps({"ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE": text_val})
                cmd = [
                    "pico-cli", "interact", "perform",
                    "-d", serial,
                    "--package", DEBUG_PACKAGE,
                    "--node", str(node_id),
                    "--action-id", "2097152",
                    "--arguments", arg_json,
                    "--format", "json",
                ]
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout)
                if proc.returncode != 0 or parsed is None:
                    return attach_failure(
                        "assertion-mismatch",
                        f"interact perform SET_TEXT failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                    )
                return ok_response(parsed)

            if verb in ("coordinateTap", "device-hub-pinch"):
                x = int(arguments.get("x", 960))
                y = int(arguments.get("y", 540))
                proc = _run(["adb", "-s", serial, "shell", "input", "tap", str(x), str(y)], timeout_seconds=15.0, env=env)
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb input tap failed: {proc.stderr.strip()}")
                return ok_response({"x": x, "y": y, "tapped": True})

            if verb == "device-hub-prepare":
                return _interact_query(serial, env, timeout_seconds=timeout_seconds)

            if verb in ("screenshot", "screenshotBurst", "simulator-screenshot"):
                out_dir = Path(str(arguments.get("outputDir") or tempfile.mkdtemp(prefix="pico-frames-")))
                out_dir.mkdir(parents=True, exist_ok=True)
                count = int(arguments.get("count", 1 if verb == "screenshot" else 3))
                interval_ms = int(arguments.get("intervalMs", 300))
                spatial = bool(arguments.get("spatial", True))
                size = str(arguments.get("size", "1920x1080"))
                if arguments.get("requireSpatial") and not spatial:
                    return attach_failure("contract-mismatch", "spatial capture requires spatial=true")
                frames: list[str] = []
                for idx in range(count):
                    out_file = out_dir / f"frame-{idx:03d}.png"
                    cmd = ["pico-cli", "capture", "screenshot", "-d", serial, "--out", str(out_file), "--replace", "--format", "json"]
                    if spatial:
                        cmd.extend(["--spatial", "--size", size])
                    proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                    if proc.returncode != 0 or not out_file.is_file() or out_file.stat().st_size == 0:
                        return attach_failure(
                            "runner-crashed",
                            f"capture screenshot failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                        )
                    frames.append(str(out_file))
                    if idx + 1 < count and interval_ms > 0:
                        time.sleep(interval_ms / 1000.0)
                return ok_response({"frames": frames, "spatial": spatial, "size": size})

            if verb == "record":
                out_file = Path(str(arguments.get("out") or (Path(tempfile.mkdtemp(prefix="pico-rec-")) / "recording.mp4")))
                out_file.parent.mkdir(parents=True, exist_ok=True)
                seconds = int(arguments.get("seconds", 5))
                cmd = ["pico-cli", "capture", "record", "-d", serial, "-t", str(seconds), "-o", str(out_file), "--replace", "--format", "json"]
                proc = _run(cmd, timeout_seconds=max(timeout_seconds, seconds + 30.0), env=env)
                if proc.returncode != 0 or not out_file.is_file():
                    return attach_failure(
                        "runner-crashed",
                        f"capture record failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                    )
                return ok_response({"recording": str(out_file), "seconds": seconds, "bytes": out_file.stat().st_size})

            if verb in ("stage-media", "media-push"):
                src = _resolve_media_source(str(arguments.get("source", "")), env)
                if not src.exists():
                    return attach_failure("contract-mismatch", f"stage-media source does not exist: {src}")
                target_name = str(arguments.get("target") or src.name)
                remote_path = target_name if target_name.startswith("/") else f"{STAGED_MEDIA_ROOT}/{target_name}"
                remote_parent = os.path.dirname(remote_path) or STAGED_MEDIA_ROOT
                _run(["adb", "-s", serial, "shell", "mkdir", "-p", remote_parent], timeout_seconds=15.0, env=env)
                proc = _run(["adb", "-s", serial, "push", str(src), remote_path], timeout_seconds=timeout_seconds, env=env)
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb push failed: {proc.stderr.strip() or proc.stdout.strip()}")
                return ok_response({"source": str(src), "remotePath": remote_path})

            if verb in ("remote-preflight-faults", "remote-preflight"):
                return _run_webdav_fault_probe(serial, arguments, timeout_seconds, env)

            if verb == "reverse-port":
                port = int(arguments["port"])
                action = str(arguments.get("action", "add"))
                if action == "remove":
                    proc = _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{port}"], timeout_seconds=10.0, env=env)
                else:
                    proc = _run(["adb", "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"], timeout_seconds=10.0, env=env)
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb reverse failed: {proc.stderr.strip()}")
                return ok_response({"serial": serial, "port": port, "action": action})

            if verb == "logcat":
                lines = int(arguments.get("lines", 200))
                cmd = ["pico-cli", "log", "-d", serial, "-n", str(lines), "--format", "json"]
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout)
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"pico-cli log failed: {proc.stderr.strip()}")
                return ok_response(parsed or {"raw": proc.stdout})

            return attach_failure("contract-mismatch", f"unsupported transport verb: {verb}")
    except subprocess.TimeoutExpired as exc:
        return attach_failure("response-timeout", f"transport verb {verb} timed out after {exc.timeout}s")
    except RuntimeError as exc:
        return attach_failure("session-lost", str(exc))


def run_accessibility_contract(root: Path, action: str, runtime: bool = False) -> tuple[int, dict[str, Any], str]:
    env = toolchain_env()
    contract_path = root / ".pico/accessibility/contract.json"
    if action == "init":
        cmd = ["pico-cli", "accessibility", "contract", "init", "--project", str(root), "--format", "json"]
    elif runtime:
        cmd = ["pico-cli", "accessibility", "runtime-audit", "--project", str(root), "--contract", str(contract_path), "--package", DEBUG_PACKAGE, "--format", "json"]
    else:
        cmd = ["pico-cli", "accessibility", "project-audit", "--project", str(root), "--contract", str(contract_path), "--format", "json"]
    proc = _run(cmd, timeout_seconds=60.0, env=env)
    parsed = _parse_json_stdout(proc.stdout) or {"stdout": proc.stdout, "stderr": proc.stderr}
    return proc.returncode, parsed, (proc.stdout.strip() or proc.stderr.strip())


def probe_host_tools() -> dict[str, bool]:
    import shutil
    env = toolchain_env()
    path = env.get("PATH")
    return {
        "spatialCli": shutil.which("pico-cli", path=path) is not None,
        "deviceBridge": shutil.which("adb", path=path) is not None,
        "java": shutil.which("java", path=path) is not None,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="pico-transport")
    parser.add_argument("verb")
    parser.add_argument("--args-json", default="{}")
    parser.add_argument("--device", default=None)
    parser.add_argument("--timeout-seconds", type=float, default=60.0)
    args = parser.parse_args(argv)
    try:
        parsed_args = json.loads(args.args_json)
        if not isinstance(parsed_args, dict):
            raise ValueError("--args-json must decode to a JSON object")
    except Exception as exc:
        doc = attach_failure("contract-mismatch", f"invalid --args-json: {exc}")
        print(json.dumps(doc, ensure_ascii=False))
        return EXIT_REPORTED_FAILURE

    try:
        doc = handle_verb(args.verb, parsed_args, args.timeout_seconds, args.device)
    except Exception as exc:
        print(json.dumps(attach_failure("runner-crashed", str(exc)), ensure_ascii=False))
        return EXIT_UNCAUGHT_EXCEPTION

    print(json.dumps(doc, ensure_ascii=False))
    return EXIT_SUCCESS if doc.get("success") else EXIT_REPORTED_FAILURE


if __name__ == "__main__":
    raise SystemExit(main())
