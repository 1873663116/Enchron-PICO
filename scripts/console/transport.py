#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import contextlib
import fcntl
import http.client
import io
import json
import os
import random
import shlex
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Iterator, Sequence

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
_CACHED_SERIAL: tuple[str, float] | None = None
_FORWARDED_SERIALS: set[str] = set()
_STAGED_MEDIA_CACHE: dict[tuple[str, str], tuple[int, int]] = {}
_SERIAL_CACHE_TTL_SEC = 10.0
_REMOTE_KEEPALIVE_INTERVAL_SEC = 300.0
_LAST_REMOTE_KEEPALIVE_TS: dict[str, float] = {}
_MOCK_POOL: Any = None
_MOCK_POOL_MEDIA_DIR: Path | None = None

USER_SOURCE_STATE_FILES: tuple[str, ...] = (
    "file_sources.json",
    "media_servers.json",
    "credentials.enc",
    ".keystore_fallback.bin",
    "certificate_pins.json",
    "moonlight_hosts.json",
    "moonlight_client_identity.json",
)
_PRESERVE_SOURCES_DEPTH: dict[str, int] = {}


def _detect_app_locale(serial: str, env: dict[str, str]) -> str:
    p_app = _run(
        ["adb", "-s", serial, "shell", "cmd", "locale", "get-app-locales", DEBUG_PACKAGE],
        timeout_seconds=10.0,
        env=env,
    )
    out = p_app.stdout.strip() if p_app.returncode == 0 else ""
    if "[" in out and "]" in out:
        inside = out[out.find("[") + 1 : out.find("]")].strip()
        if inside and inside.lower() != "empty":
            first = inside.split(",")[0].strip()
            if first:
                return first
    p_sys = _run(
        ["adb", "-s", serial, "shell", "getprop", "persist.sys.locale"],
        timeout_seconds=10.0,
        env=env,
    )
    sys_loc = p_sys.stdout.strip() if p_sys.returncode == 0 else ""
    if not sys_loc:
        p_sys2 = _run(
            ["adb", "-s", serial, "shell", "getprop", "ro.product.locale"],
            timeout_seconds=10.0,
            env=env,
        )
        sys_loc = p_sys2.stdout.strip() if p_sys2.returncode == 0 else ""
    if sys_loc:
        norm = sys_loc.replace("_", "-")
        if norm.lower().startswith("zh-cn") or norm.lower().startswith("zh-hans"):
            return "zh-CN"
        if norm.lower().startswith("zh-tw") or norm.lower().startswith("zh-hant") or norm.lower().startswith("zh-hk"):
            return "zh-TW"
        return norm.split("-")[0]
    return "en"


def _wait_interact_ready(serial: str, env: dict[str, str], deadline_seconds: float = 8.0) -> None:
    deadline = time.monotonic() + deadline_seconds
    while time.monotonic() < deadline:
        q = _interact_query(serial, env, timeout_seconds=5.0)
        if q.get("success"):
            controls = q["payload"].get("controls") or q["payload"].get("data", {}).get("controls") or []
            if controls:
                return
        time.sleep(0.5)


def _get_mock_pool(media_source: str | None, env: dict[str, str]) -> Any:
    global _MOCK_POOL, _MOCK_POOL_MEDIA_DIR
    if _MOCK_POOL is not None:
        return _MOCK_POOL
    if str(REPOSITORY_ROOT) not in sys.path:
        sys.path.insert(0, str(REPOSITORY_ROOT))
    from scripts.console.service_pool import HostMockServicePool

    media_dir = Path(tempfile.mkdtemp(prefix="enchron-mock-media-"))
    if media_source:
        src = _resolve_media_source(media_source, env)
        if src.is_file():
            shutil.copy2(src, media_dir / src.name)
    else:
        default_src = _resolve_media_source(
            "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4",
            env,
        )
        if default_src.is_file():
            shutil.copy2(default_src, media_dir / "sample.mp4")
        else:
            (media_dir / "sample.mp4").write_bytes(b"\x00" * 4096)
    _MOCK_POOL_MEDIA_DIR = media_dir
    _MOCK_POOL = HostMockServicePool(media_dir)
    return _MOCK_POOL


def _adb_wire_query(payload: str, timeout: float = 3.0) -> str | None:
    try:
        with socket.create_connection(("127.0.0.1", 5037), timeout=timeout) as sock:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            raw = payload.encode("utf-8")
            sock.sendall(f"{len(raw):04x}".encode("ascii") + raw)
            status = sock.recv(4)
            if status != b"OKAY":
                return None
            chunks: list[bytes] = []
            while True:
                buf = sock.recv(65536)
                if not buf:
                    break
                chunks.append(buf)
            return b"".join(chunks).decode("utf-8", errors="ignore")
    except OSError:
        return None


def _adb_wire_devices() -> list[str] | None:
    resp = _adb_wire_query("host:devices", timeout=2.0)
    if resp is None or len(resp) < 4:
        return None
    try:
        body_len = int(resp[:4], 16)
        body = resp[4 : 4 + body_len]
    except ValueError:
        body = resp
    return [
        line.split("\t")[0].strip()
        for line in body.splitlines()
        if "\tdevice" in line
    ]


def _adb_wire_forward(serial: str, port: int) -> bool:
    resp = _adb_wire_query(f"host-serial:{serial}:forward:tcp:{port};tcp:{port}", timeout=2.0)
    return resp is not None


def _invalidate_device_caches(serial: str | None = None) -> None:
    global _CACHED_SERIAL
    _CACHED_SERIAL = None
    if serial:
        _FORWARDED_SERIALS.discard(serial)
        for key in list(_STAGED_MEDIA_CACHE):
            if key[0] == serial:
                _STAGED_MEDIA_CACHE.pop(key, None)
    else:
        _FORWARDED_SERIALS.clear()
        _STAGED_MEDIA_CACHE.clear()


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
    global _CACHED_SERIAL
    resolved_env = env or toolchain_env()
    explicit = (
        (preferred or "").strip()
        or resolved_env.get("PICO_CLI_DEVICE", "").strip()
        or resolved_env.get("ENCHRON_ADB_SERIAL", "").strip()
    )
    now = time.monotonic()
    if not explicit and _CACHED_SERIAL is not None and (now - _CACHED_SERIAL[1]) < _SERIAL_CACHE_TTL_SEC:
        return _CACHED_SERIAL[0]
    online = _adb_wire_devices()
    if online is None:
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
    chosen = emu or (online[0] if online else None)
    if chosen:
        _CACHED_SERIAL = (chosen, now)
    return chosen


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


def snapshot_user_sources(
    serial: str,
    env: dict[str, str] | None = None,
) -> dict[str, bytes] | None:
    resolved_env = env or toolchain_env()
    pm_proc = _run(
        ["adb", "-s", serial, "shell", "pm", "path", DEBUG_PACKAGE],
        timeout_seconds=10.0,
        env=resolved_env,
    )
    if pm_proc.returncode != 0 or not pm_proc.stdout.strip():
        return {}
    names = " ".join(USER_SOURCE_STATE_FILES)
    script = (
        "cd files/enchron_state 2>/dev/null || exit 0; "
        'found=""; '
        f'for f in {names}; do [ -f "$f" ] && found="$found $f"; done; '
        '[ -n "$found" ] && tar -cf - $found | base64 || true'
    )
    proc = _run(
        ["adb", "-s", serial, "shell", f"run-as {DEBUG_PACKAGE} sh -c '{script}'"],
        timeout_seconds=15.0,
        env=resolved_env,
    )
    if proc.returncode != 0:
        return None
    raw_b64 = "".join(proc.stdout.split())
    if not raw_b64:
        return {}
    try:
        archive_bytes = base64.b64decode(raw_b64)
        snapshot: dict[str, bytes] = {}
        with tarfile.open(fileobj=io.BytesIO(archive_bytes), mode="r:*") as tf:
            for member in tf.getmembers():
                if not member.isfile():
                    continue
                base = Path(member.name).name
                if base in USER_SOURCE_STATE_FILES:
                    extracted = tf.extractfile(member)
                    if extracted is not None:
                        snapshot[base] = extracted.read()
        return snapshot
    except Exception:
        return None


def restore_user_sources(
    serial: str,
    snapshot: dict[str, bytes] | None,
    env: dict[str, str] | None = None,
    reload_app: bool = True,
) -> dict[str, Any]:
    if snapshot is None:
        return {"restored": False, "reason": "no-snapshot"}
    resolved_env = env or toolchain_env()
    pm_proc = _run(
        ["adb", "-s", serial, "shell", "pm", "path", DEBUG_PACKAGE],
        timeout_seconds=10.0,
        env=resolved_env,
    )
    if pm_proc.returncode != 0 or not pm_proc.stdout.strip():
        return {"restored": False, "reason": "package-not-installed"}
    names = " ".join(USER_SOURCE_STATE_FILES)
    valid_items = [(k, v) for k, v in snapshot.items() if k in USER_SOURCE_STATE_FILES]
    if not valid_items:
        script = f"mkdir -p files/enchron_state && cd files/enchron_state && rm -f {names}"
        proc = _run(
            ["adb", "-s", serial, "shell", f"run-as {DEBUG_PACKAGE} sh -c '{script}'"],
            timeout_seconds=15.0,
            env=resolved_env,
        )
        ok = proc.returncode == 0
    else:
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w") as tf:
            for name, payload in valid_items:
                info = tarfile.TarInfo(name=name)
                info.size = len(payload)
                info.mode = 0o600
                tf.addfile(info, io.BytesIO(payload))
        b64_payload = base64.b64encode(buf.getvalue()).decode("ascii") + "\n"
        script = (
            f"mkdir -p files/enchron_state && cd files/enchron_state && "
            f"rm -f {names} && base64 -d | tar -xf -"
        )
        proc = subprocess.run(
            ["adb", "-s", serial, "shell", f"run-as {DEBUG_PACKAGE} sh -c '{script}'"],
            input=b64_payload,
            capture_output=True,
            text=True,
            timeout=20.0,
            env=resolved_env,
            check=False,
        )
        ok = proc.returncode == 0
    reloaded = False
    if ok and reload_app:
        try:
            resp = _probe_http_with_retry(serial, resolved_env, "reloadSources", timeout_seconds=10.0)
            reloaded = resp.get("commandResult", {}).get("ok") is True
        except Exception:
            reloaded = False
    return {
        "restored": ok,
        "filesRestored": sorted(k for k, _ in valid_items),
        "reloaded": reloaded,
    }


@contextlib.contextmanager
def preserve_user_sources(
    serial: str | None = None,
    env: dict[str, str] | None = None,
) -> Iterator[dict[str, bytes] | None]:
    resolved_env = env or toolchain_env()
    target_serial = resolve_device_serial(serial, env=resolved_env)
    if not target_serial:
        yield None
        return
    depth = _PRESERVE_SOURCES_DEPTH.get(target_serial, 0)
    if depth > 0:
        _PRESERVE_SOURCES_DEPTH[target_serial] = depth + 1
        try:
            yield None
        finally:
            _PRESERVE_SOURCES_DEPTH[target_serial] = max(0, _PRESERVE_SOURCES_DEPTH.get(target_serial, 1) - 1)
        return
    snapshot = snapshot_user_sources(target_serial, env=resolved_env)
    _PRESERVE_SOURCES_DEPTH[target_serial] = 1
    try:
        yield snapshot
    finally:
        _PRESERVE_SOURCES_DEPTH[target_serial] = 0
        if snapshot is not None:
            with contextlib.suppress(Exception):
                restore_user_sources(target_serial, snapshot, env=resolved_env, reload_app=True)


def ensure_probe_forward(serial: str, env: dict[str, str], force: bool = False) -> None:
    if not force and serial in _FORWARDED_SERIALS:
        return
    if _adb_wire_forward(serial, PROBE_PORT):
        _FORWARDED_SERIALS.add(serial)
        return
    proc = _run(
        ["adb", "-s", serial, "forward", f"tcp:{PROBE_PORT}", f"tcp:{PROBE_PORT}"],
        timeout_seconds=10.0,
        env=env,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"adb forward failed: {proc.stderr.strip() or proc.stdout.strip()}")
    _FORWARDED_SERIALS.add(serial)


def probe_http(verb: str, params: dict[str, Any] | None = None, timeout_seconds: float = 15.0) -> dict[str, Any]:
    query: dict[str, str] = {"verb": verb}
    for key, value in (params or {}).items():
        if value is not None:
            query[str(key)] = str(value)
    path = f"/command?{urllib.parse.urlencode(query)}"
    conn = http.client.HTTPConnection("127.0.0.1", PROBE_PORT, timeout=timeout_seconds)
    try:
        conn.connect()
        if conn.sock is not None:
            conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.request("GET", path, headers={"Connection": "close"})
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8")
        if resp.status >= 400:
            raise urllib.error.HTTPError(
                f"http://127.0.0.1:{PROBE_PORT}{path}", resp.status, resp.reason, resp.headers, None
            )
        return json.loads(raw)
    finally:
        conn.close()


def _probe_http_with_retry(
    serial: str,
    env: dict[str, str],
    verb: str,
    params: dict[str, Any] | None = None,
    timeout_seconds: float = 15.0,
) -> dict[str, Any]:
    ensure_probe_forward(serial, env)
    try:
        return probe_http(verb, params, timeout_seconds=timeout_seconds)
    except (OSError, http.client.HTTPException, urllib.error.URLError):
        ensure_probe_forward(serial, env, force=True)
        return probe_http(verb, params, timeout_seconds=timeout_seconds)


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


def _wait_ready(
    serial: str,
    env: dict[str, str],
    deadline_seconds: float,
    verify_interact: bool = False,
) -> dict[str, Any]:
    end = time.monotonic() + max(deadline_seconds, 5.0)
    last_err = "readiness timeout"
    while time.monotonic() < end:
        try:
            ping = _probe_http_with_retry(serial, env, "ping", timeout_seconds=5.0)
            if ping.get("commandResult", {}).get("ok") is True:
                if not verify_interact:
                    return ok_response(
                        {
                            "serial": serial,
                            "package": DEBUG_PACKAGE,
                            "probe": ping,
                        }
                    )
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
        time.sleep(0.12)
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


def _maybe_pulse_remote_keepalive(serial: str, env: dict[str, str]) -> None:
    if ":" not in serial:
        return
    now = time.monotonic()
    last = _LAST_REMOTE_KEEPALIVE_TS.get(serial, 0.0)
    if last > 0.0 and (now - last) < _REMOTE_KEEPALIVE_INTERVAL_SEC:
        return
    helper = shutil.which("pico-remote-emu", path=env.get("PATH"))
    if not helper:
        return
    _LAST_REMOTE_KEEPALIVE_TS[serial] = now
    try:
        subprocess.Popen(
            [helper, "keepalive"],
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
    except OSError:
        pass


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
    _maybe_pulse_remote_keepalive(serial, env)

    try:
        with device_lock(serial):
            if verb == "ensure-session":
                import target_binding

                apk = arguments.get("apkPath")
                verify_sha = bool(arguments.get("verifySha256", False))
                verify_interact = bool(arguments.get("verifyInteract", False))
                binding_info: dict[str, Any] | None = None
                if apk or verify_sha:
                    class _AdbTargetOps:
                        def read_installed_sha256(self, target_serial: str, pkg: str, marker_path: str) -> str:
                            p = _run(
                                [
                                    "adb", "-s", target_serial, "shell",
                                    f"pm path {shlex.quote(pkg)} >/dev/null 2>&1 && cat {shlex.quote(marker_path)} 2>/dev/null || true",
                                ],
                                timeout_seconds=15.0,
                                env=env,
                            )
                            return p.stdout.strip() if p.returncode == 0 else ""

                        def install_apk(self, target_serial: str, path_obj: Path) -> tuple[bool, str]:
                            p = _run(["adb", "-s", target_serial, "install", "-r", "-d", str(path_obj)], timeout_seconds=180.0, env=env)
                            return p.returncode == 0, (p.stderr or p.stdout).strip()

                        def write_installed_sha256(self, target_serial: str, marker_path: str, sha_hex: str) -> bool:
                            p = _run(
                                ["adb", "-s", target_serial, "shell", f"printf '%s' {shlex.quote(sha_hex)} > {shlex.quote(marker_path)}"],
                                timeout_seconds=15.0,
                                env=env,
                            )
                            return p.returncode == 0

                        def read_device_model(self, target_serial: str) -> str:
                            p = _run(["adb", "-s", target_serial, "shell", "getprop", "ro.product.model"], timeout_seconds=10.0, env=env)
                            return p.stdout.strip() if p.returncode == 0 else ""

                    try:
                        binding = target_binding.bind_and_verify_target(
                            REPOSITORY_ROOT,
                            serial,
                            _AdbTargetOps(),
                            apk_path=apk,
                            package=DEBUG_PACKAGE,
                            auto_install=True,
                        )
                        binding_info = binding.to_dict()
                    except target_binding.TargetBindingError as exc:
                        return attach_failure(exc.kind, str(exc), extra_payload=exc.evidence)
                if not binding_info or not binding_info.get("reinstalled"):
                    try:
                        ping = _probe_http_with_retry(serial, env, "ping", timeout_seconds=3.0)
                        if ping.get("commandResult", {}).get("ok") is True:
                            _wait_interact_ready(serial, env, deadline_seconds=5.0)
                            detected_locale = _detect_app_locale(serial, env)
                            return ok_response(
                                {
                                    "serial": serial,
                                    "package": DEBUG_PACKAGE,
                                    "fastPath": True,
                                    "locale": detected_locale,
                                    "binding": binding_info,
                                    "probe": ping,
                                }
                            )
                    except Exception:
                        pass
                launch = _run(
                    ["adb", "-s", serial, "shell", "monkey", "-p", DEBUG_PACKAGE, "-c", "android.intent.category.LAUNCHER", "1"],
                    timeout_seconds=20.0,
                    env=env,
                )
                if launch.returncode != 0:
                    launch = _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=30.0, env=env)
                    if launch.returncode != 0:
                        return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                ready_resp = _wait_ready(serial, env, deadline_seconds=min(timeout_seconds, 60.0), verify_interact=verify_interact)
                if ready_resp.get("success"):
                    _wait_interact_ready(serial, env, deadline_seconds=8.0)
                    ready_resp["payload"]["locale"] = _detect_app_locale(serial, env)
                    if binding_info:
                        ready_resp["payload"]["binding"] = binding_info
                return ready_resp

            if verb in ("halt-session", "halt", "terminate", "stop"):
                _run(["pico-cli", "app", "stop", DEBUG_PACKAGE, "-d", serial], timeout_seconds=15.0, env=env)
                _run(["adb", "-s", serial, "forward", "--remove", f"tcp:{PROBE_PORT}"], timeout_seconds=10.0, env=env)
                return ok_response({"serial": serial, "halted": True})

            if verb in ("relaunch", "activate"):
                if verb == "relaunch":
                    _run(["pico-cli", "app", "stop", DEBUG_PACKAGE, "-d", serial], timeout_seconds=15.0, env=env)
                    time.sleep(0.3)
                launch = _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=30.0, env=env)
                if launch.returncode != 0:
                    return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                ready_resp = _wait_ready(serial, env, deadline_seconds=min(timeout_seconds, 60.0))
                if ready_resp.get("success"):
                    _wait_interact_ready(serial, env, deadline_seconds=8.0)
                return ready_resp

            if verb in ("snapshot", "accessibility-inspect"):
                extra: list[str] = []
                if arguments.get("includeHidden"):
                    extra.append("--include-hidden")
                return _interact_query(serial, env, timeout_seconds=timeout_seconds, extra_args=extra)

            if verb in ("app-command", "probe"):
                app_verb = str(arguments.get("verb") or arguments.get("probe") or "snapshot")
                app_args = arguments.get("arguments") or {}
                if not isinstance(app_args, dict):
                    return attach_failure("contract-mismatch", "app-command arguments must be a JSON object")
                try:
                    snap = _probe_http_with_retry(serial, env, app_verb, app_args, timeout_seconds=timeout_seconds)
                except (urllib.error.URLError, http.client.HTTPException, TimeoutError, OSError) as exc:
                    _invalidate_device_caches(serial)
                    return attach_failure("app-not-running", f"DebugProbeServer unreachable: {exc}")
                cmd_res = snap.get("commandResult", {})
                if cmd_res.get("ok") is False and not bool(app_args.get("expectFailure")):
                    return attach_failure(
                        "assertion-mismatch",
                        str(cmd_res.get("error") or f"app-command {app_verb} returned ok=false"),
                        extra_payload=snap,
                    )
                return ok_response(snap)

            if verb == "app-commands":
                calls = arguments.get("calls") or []
                if not isinstance(calls, list):
                    return attach_failure("contract-mismatch", "app-commands calls must be a list")
                results = []
                for call in calls:
                    c_verb = str(call.get("verb", "snapshot"))
                    c_args = call.get("arguments") or {}
                    snap = _probe_http_with_retry(serial, env, c_verb, c_args, timeout_seconds=timeout_seconds)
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
                if arguments.get("component"):
                    cmd.extend(["--project", str(REPOSITORY_ROOT), "--contract", ".pico/accessibility/contract.json", "--component", str(arguments["component"])])
                elif arguments.get("semanticId"):
                    cmd.extend(["--semantic-id", str(arguments["semanticId"])])
                elif arguments.get("identifier"):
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
                    return attach_failure("contract-mismatch", f"{verb} requires component, semanticId, identifier, node, label, or text")
                if arguments.get("role"):
                    cmd.extend(["--role", str(arguments["role"])])
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout)
                parsed_data = parsed.get("data") if isinstance(parsed, dict) and isinstance(parsed.get("data"), dict) else parsed
                act_ok = (
                    proc.returncode == 0
                    and isinstance(parsed, dict)
                    and parsed.get("tool_status") != "FAILED"
                    and isinstance(parsed_data, dict)
                    and parsed_data.get("performed") is not False
                    and not parsed_data.get("failure")
                )
                if act_ok:
                    return ok_response(parsed)
                q = _interact_query(serial, env, timeout_seconds=15.0)
                if q.get("success"):
                    controls = q["payload"].get("controls") or q["payload"].get("data", {}).get("controls") or []
                    needle = str(arguments.get("label") or arguments.get("text") or arguments.get("identifier") or arguments.get("semanticId") or "")
                    wanted_role = str(arguments.get("role") or "").lower()
                    matched_node = None
                    for pass_role in (True, False):
                        for item in controls:
                            name = str(item.get("name") or "")
                            rid = str(item.get("resourceId") or "")
                            sid = str(item.get("semanticId") or "")
                            irole = str(item.get("role") or "").lower()
                            if pass_role and wanted_role and irole and wanted_role not in irole:
                                continue
                            if needle and (name == needle or name.lower() == needle.lower() or sid == needle or rid.endswith(needle)):
                                matched_node = item.get("node") or item.get("id")
                                break
                        if matched_node:
                            break
                    if matched_node:
                        p2 = _run(
                            ["pico-cli", "interact", "perform", "-d", serial, "--package", DEBUG_PACKAGE, "--node", str(matched_node), "--action-id", "16", "--format", "json"],
                            timeout_seconds=timeout_seconds,
                            env=env,
                        )
                        parsed2 = _parse_json_stdout(p2.stdout)
                        parsed2_data = parsed2.get("data") if isinstance(parsed2, dict) and isinstance(parsed2.get("data"), dict) else parsed2
                        act2_ok = (
                            p2.returncode == 0
                            and isinstance(parsed2, dict)
                            and parsed2.get("tool_status") != "FAILED"
                            and isinstance(parsed2_data, dict)
                            and parsed2_data.get("performed") is not False
                            and not parsed2_data.get("failure")
                        )
                        if act2_ok:
                            return ok_response(parsed2)
                return attach_failure(
                    "assertion-mismatch",
                    f"interact act failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                )

            if verb == "interact-batch":
                actions_list = arguments.get("actions")
                if not isinstance(actions_list, list) or not actions_list:
                    return attach_failure("contract-mismatch", "interact-batch requires a non-empty actions list")
                cmd = [
                    "pico-cli", "interact", "batch",
                    "-d", serial,
                    "--package", DEBUG_PACKAGE,
                    "--project", str(REPOSITORY_ROOT),
                    "--contract", ".pico/accessibility/contract.json",
                    "--actions", json.dumps(actions_list, ensure_ascii=False),
                    "--compact",
                    "--format", "json",
                ]
                if arguments.get("timeoutMs") is not None:
                    cmd.extend(["--timeout-ms", str(int(arguments["timeoutMs"]))])
                if arguments.get("refresh"):
                    cmd.extend(["--refresh", str(arguments["refresh"])])
                if arguments.get("reuseTargets"):
                    cmd.append("--reuse-targets")
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout)
                if proc.returncode != 0 or parsed is None:
                    return attach_failure(
                        "assertion-mismatch",
                        f"interact batch failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                    )
                return ok_response(parsed)

            if verb == "camera":
                cam_action = str(arguments.get("action") or "get")
                cmd = ["pico-cli", "camera", cam_action, "-d", serial, "--format", "json"]
                if cam_action == "move":
                    flag_map = (
                        ("--horizontal", "yaw"),
                        ("--vertical", "pitch"),
                        ("--radius", "radius"),
                    )
                    has_angle = False
                    for flag, key in flag_map:
                        if arguments.get(key) is not None:
                            cmd.extend([flag, str(arguments[key])])
                            has_angle = True
                    if has_angle:
                        cmd.append("--relative")
                proc = _run(cmd, timeout_seconds=timeout_seconds, env=env)
                parsed = _parse_json_stdout(proc.stdout) or {"raw": proc.stdout.strip()}
                if proc.returncode != 0:
                    return attach_failure(
                        "runner-crashed",
                        f"pico-cli camera {cam_action} failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()[:300]}",
                    )
                return ok_response(parsed)

            if verb == "perf-trace":
                perf_action = str(arguments.get("action") or "gfxinfo")
                if perf_action == "spatial-trace":
                    seconds = int(arguments.get("seconds", 3))
                    cmd = ["pico-cli", "perf", "spatial-trace", "-d", serial, "--duration", str(seconds), "--format", "json"]
                    proc = _run(cmd, timeout_seconds=max(timeout_seconds, seconds + 30.0), env=env)
                    parsed = _parse_json_stdout(proc.stdout)
                    if proc.returncode == 0 and parsed is not None:
                        return ok_response(parsed)
                proc = _run(
                    ["adb", "-s", serial, "shell", "dumpsys", "gfxinfo", DEBUG_PACKAGE, "framestats"],
                    timeout_seconds=15.0,
                    env=env,
                )
                intervals_ms: list[float] = []
                if proc.returncode == 0:
                    in_profile = False
                    prev_vsync: int | None = None
                    for line in proc.stdout.splitlines():
                        s = line.strip()
                        if s == "---PROFILEDATA---":
                            in_profile = not in_profile
                            prev_vsync = None
                            continue
                        if not in_profile or not s or s.startswith("Flags"):
                            continue
                        cols = s.split(",")
                        if len(cols) >= 3:
                            try:
                                vsync_ns = int(cols[1])
                                if prev_vsync is not None and vsync_ns > prev_vsync:
                                    dt_ms = (vsync_ns - prev_vsync) / 1_000_000.0
                                    if 1.0 <= dt_ms <= 2000.0:
                                        intervals_ms.append(round(dt_ms, 3))
                                prev_vsync = vsync_ns
                            except ValueError:
                                continue
                perf_source = "gfxinfo"
                live_summary: dict[str, Any] | None = None
                if not intervals_ms:
                    seconds = max(3, int(arguments.get("seconds", 3)))
                    with tempfile.TemporaryDirectory(prefix="pico-live-") as td:
                        report_path = Path(td) / "live.json"
                        live_proc = _run(
                            [
                                "pico-cli", "perf", "live", "run",
                                "--package", DEBUG_PACKAGE,
                                "--device", serial,
                                "-t", str(seconds),
                                "--save",
                                "-o", str(report_path),
                            ],
                            timeout_seconds=max(timeout_seconds, seconds + 25.0),
                            env=env,
                        )
                        if live_proc.returncode == 0 and report_path.is_file():
                            live_doc = json.loads(report_path.read_text(encoding="utf-8"))
                            perf_source = "pico-perf-live"
                            live_summary = live_doc.get("summary")
                            for sample in live_doc.get("rawData") or []:
                                if not isinstance(sample, dict):
                                    continue
                                fps_val = sample.get("appFps") or sample.get("sysFps")
                                if isinstance(fps_val, (int, float)) and fps_val > 0:
                                    intervals_ms.append(round(1000.0 / float(fps_val), 3))
                mem_proc = _run(
                    ["adb", "-s", serial, "shell", "dumpsys", "meminfo", DEBUG_PACKAGE],
                    timeout_seconds=15.0,
                    env=env,
                )
                rss_mb: float | None = None
                if mem_proc.returncode == 0:
                    for line in mem_proc.stdout.splitlines():
                        if "TOTAL PSS:" in line or "TOTAL:" in line:
                            parts = line.split()
                            for token in parts:
                                if token.isdigit():
                                    rss_mb = round(int(token) / 1024.0, 2)
                                    break
                            if rss_mb is not None:
                                break
                return ok_response(
                    {
                        "source": perf_source,
                        "frameIntervalsMs": intervals_ms,
                        "sampleCount": len(intervals_ms),
                        "totalPssMb": rss_mb,
                        "liveSummary": live_summary,
                    }
                )

            if verb == "runtime-audit":
                rc, parsed, text = run_accessibility_contract(REPOSITORY_ROOT, "audit", runtime=True)
                if rc != 0:
                    return attach_failure("assertion-mismatch", f"runtime accessibility audit failed: {text[:300]}", extra_payload=parsed)
                return ok_response(parsed)

            if verb == "set-locale":
                locale_tag = str(arguments.get("locale") or "en")
                locale_prop = locale_tag.replace("_", "-")
                _run(
                    ["adb", "-s", serial, "shell", "cmd", "locale", "set-app-locales", DEBUG_PACKAGE, "--locales", locale_prop],
                    timeout_seconds=15.0,
                    env=env,
                )
                if arguments.get("relaunch", True):
                    _run(["pico-cli", "app", "stop", DEBUG_PACKAGE, "-d", serial], timeout_seconds=15.0, env=env)
                    time.sleep(0.3)
                    launch = _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=30.0, env=env)
                    if launch.returncode != 0:
                        return attach_failure("app-not-running", f"app relaunch for locale {locale_tag} failed")
                    _wait_ready(serial, env, deadline_seconds=30.0)
                    _wait_interact_ready(serial, env, deadline_seconds=8.0)
                return ok_response({"locale": locale_tag, "applied": True})

            if verb == "mock-service":
                provider = str(arguments.get("provider") or "webdav").lower()
                action = str(arguments.get("action") or "start").lower()
                recipe = str(arguments.get("recipe") or "healthy")
                delay_ms = int(arguments.get("delayMs") or 0)
                paired = bool(arguments.get("paired", False))
                pool = _get_mock_pool(arguments.get("mediaSource"), env)
                if action == "stop":
                    if provider == "all":
                        for svc_item in list(pool._services.values()):
                            _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc_item.port}"], timeout_seconds=10.0, env=env)
                            if getattr(svc_item, "https_port", None):
                                _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc_item.https_port}"], timeout_seconds=10.0, env=env)
                        pool.stop_all()
                        return ok_response({"provider": "all", "stopped": True})
                    svc = pool.get(provider)
                    if svc is not None:
                        _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc.port}"], timeout_seconds=10.0, env=env)
                        if getattr(svc, "https_port", None):
                            _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc.https_port}"], timeout_seconds=10.0, env=env)
                        svc.stop()
                        pool._services.pop(provider, None)
                    return ok_response({"provider": provider, "stopped": True})
                if action == "start":
                    svc = pool.start(provider, recipe=recipe, paired=paired)
                    rev = _run(
                        ["adb", "-s", serial, "reverse", f"tcp:{svc.port}", f"tcp:{svc.port}"],
                        timeout_seconds=15.0,
                        env=env,
                    )
                    if rev.returncode != 0:
                        return attach_failure("runner-crashed", f"adb reverse tcp:{svc.port} failed: {rev.stderr.strip()}")
                    if getattr(svc, "https_port", None):
                        rev_tls = _run(
                            ["adb", "-s", serial, "reverse", f"tcp:{svc.https_port}", f"tcp:{svc.https_port}"],
                            timeout_seconds=15.0,
                            env=env,
                        )
                        if rev_tls.returncode != 0:
                            return attach_failure("runner-crashed", f"adb reverse tcp:{svc.https_port} failed: {rev_tls.stderr.strip()}")
                    scheme = "smb" if provider == "smb" else "http"
                    url = f"{scheme}://127.0.0.1:{svc.port}"
                    return ok_response(
                        {
                            "provider": provider,
                            "host": "127.0.0.1",
                            "port": svc.port,
                            "httpsPort": getattr(svc, "https_port", None),
                            "url": url,
                            "recipe": recipe,
                            "credentials": svc.credentials,
                        }
                    )
                svc = pool.get(provider)
                if svc is None:
                    return attach_failure("contract-mismatch", f"mock-service {provider} is not running")
                if action == "fault":
                    if provider == "moonlight" and "paired" in arguments:
                        svc.state.set_recipe(recipe, delay_ms=delay_ms, paired=bool(arguments["paired"]))
                        snap = svc.state.snapshot()
                    else:
                        snap = svc.set_recipe(recipe, delay_ms=delay_ms)
                    return ok_response({"provider": provider, "port": svc.port, "state": snap})
                return ok_response({"provider": provider, "port": svc.port, "state": svc.state.snapshot()})

            if verb == "chaos":
                steps = max(1, int(arguments.get("steps") or 50))
                seed = int(arguments.get("seed") or 20261208)
                interval_ms = max(50, int(arguments.get("intervalMs") or 180))
                rng = random.Random(seed)
                trace: list[dict[str, Any]] = []
                distinct_controls: set[str] = set()
                _run(["adb", "-s", serial, "logcat", "-c"], timeout_seconds=10.0, env=env)
                tab_groups = [
                    ("Files", "文件", "Dateien", "Fichiers", "ファイル", "파일", "Файлы"),
                    ("Emby",),
                    ("Plex",),
                    ("Jellyfin",),
                    ("Settings", "设置", "設定", "Einstellungen", "Paramètres", "설정", "Настройки"),
                    ("Environments", "环境", "環境", "Umgebungen", "Environnements", "환경", "Окружения"),
                ]
                excluded_names = {
                    "close", "force stop", "uninstall", "back", "关闭", "返回",
                    "add folder", "import", "import files", "add files",
                    "添加文件夹", "导入", "导入文件", "添加文件", "打开环境", "open environment",
                }
                for step_idx in range(steps):
                    q = _interact_query(serial, env, timeout_seconds=15.0)
                    if not q.get("success"):
                        pid_check = _run(["adb", "-s", serial, "shell", "pidof", DEBUG_PACKAGE], timeout_seconds=10.0, env=env)
                        if pid_check.returncode != 0 or not pid_check.stdout.strip():
                            return attach_failure(
                                "runner-crashed",
                                f"chaos step {step_idx + 1}/{steps}: app process died",
                                extra_payload={"trace": trace, "seed": seed, "failedStep": step_idx + 1},
                            )
                        _run(["adb", "-s", serial, "shell", "input", "keyevent", "4"], timeout_seconds=10.0, env=env)
                        time.sleep(0.4)
                        q = _interact_query(serial, env, timeout_seconds=15.0)
                        if not q.get("success"):
                            _run(["pico-cli", "app", "launch", DEBUG_PACKAGE, "-d", serial], timeout_seconds=20.0, env=env)
                            _wait_interact_ready(serial, env, deadline_seconds=6.0)
                            q = _interact_query(serial, env, timeout_seconds=15.0)
                        if not q.get("success"):
                            return attach_failure(
                                "runner-crashed",
                                f"chaos step {step_idx + 1}/{steps}: interact query failed after recovery",
                                extra_payload={"trace": trace, "seed": seed, "failedStep": step_idx + 1},
                            )
                    controls = q["payload"].get("controls") or q["payload"].get("data", {}).get("controls") or []
                    clickable = [
                        c for c in controls
                        if isinstance(c, dict)
                        and c.get("node")
                        and any(a.get("key") == "click" or a.get("id") == 16 for a in (c.get("actions") or []))
                        and str(c.get("name") or "").strip().lower() not in excluded_names
                    ]
                    if not clickable:
                        return attach_failure(
                            "assertion-mismatch",
                            f"chaos step {step_idx + 1}/{steps}: zero clickable controls visible",
                            extra_payload={"trace": trace, "seed": seed, "failedStep": step_idx + 1},
                        )
                    if step_idx % 8 == 0:
                        wanted_names = tab_groups[(step_idx // 8) % len(tab_groups)]
                        chosen = next((c for c in clickable if str(c.get("name") or "") in wanted_names), None) or rng.choice(clickable)
                    else:
                        chosen = rng.choice(clickable)
                    node_id = str(chosen["node"])
                    name = str(chosen.get("name") or node_id)
                    role = str(chosen.get("role") or "")
                    p_act = _run(
                        ["pico-cli", "interact", "perform", "-d", serial, "--package", DEBUG_PACKAGE, "--node", node_id, "--action-id", "16", "--format", "json"],
                        timeout_seconds=15.0,
                        env=env,
                    )
                    distinct_controls.add(name)
                    trace.append(
                        {
                            "step": step_idx + 1,
                            "node": node_id,
                            "name": name,
                            "role": role,
                            "rc": p_act.returncode,
                            "visibleControls": len(clickable),
                        }
                    )
                    time.sleep(interval_ms / 1000.0)
                    if (step_idx + 1) % 10 == 0 or step_idx + 1 == steps:
                        pid_proc = _run(["adb", "-s", serial, "shell", "pidof", DEBUG_PACKAGE], timeout_seconds=10.0, env=env)
                        if pid_proc.returncode != 0 or not pid_proc.stdout.strip():
                            return attach_failure(
                                "runner-crashed",
                                f"chaos step {step_idx + 1}/{steps}: app process died",
                                extra_payload={"trace": trace, "seed": seed, "failedStep": step_idx + 1},
                            )
                log_proc = _run(["adb", "-s", serial, "logcat", "-d", "-s", "AndroidRuntime:E", "DEBUG:F"], timeout_seconds=15.0, env=env)
                fatal_lines = [
                    ln for ln in log_proc.stdout.splitlines()
                    if "FATAL EXCEPTION" in ln or "SIGSEGV" in ln or "ANR in" in ln
                ]
                if fatal_lines:
                    return attach_failure(
                        "runner-crashed",
                        f"chaos detected fatal crash in logcat: {fatal_lines[0][:200]}",
                        extra_payload={"trace": trace, "seed": seed, "fatalLines": fatal_lines[:10]},
                    )
                return ok_response(
                    {
                        "seed": seed,
                        "stepsExecuted": len(trace),
                        "distinctControlsCount": len(distinct_controls),
                        "distinctControls": sorted(distinct_controls),
                        "trace": trace,
                    }
                )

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
                    if arguments.get("index") is not None:
                        edit_nodes = [
                            item for item in nodes
                            if "edit" in str(item.get("role") or "").lower()
                            or any(a.get("id") == 2097152 or a.get("key") == "set_text" for a in (item.get("actions") or []))
                        ]
                        idx = int(arguments["index"])
                        if 0 <= idx < len(edit_nodes):
                            node_id = edit_nodes[idx].get("node") or edit_nodes[idx].get("id")
                    if not node_id:
                        for item in nodes:
                            if target_id and (
                                item.get("semanticId") == target_id
                                or item.get("name") == target_id
                                or str(item.get("name") or "").lower() == str(target_id).lower()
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
                base_idx = len(list(out_dir.glob("frame-*.png")))
                for idx in range(count):
                    out_file = out_dir / f"frame-{base_idx + idx:03d}.png"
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
                if src.is_file():
                    st = src.stat()
                    sig = (st.st_size, st.st_mtime_ns)
                    cache_key = (serial, remote_path)
                    if _STAGED_MEDIA_CACHE.get(cache_key) == sig:
                        return ok_response({"source": str(src), "remotePath": remote_path, "cached": True})
                    stat_proc = _run(
                        ["adb", "-s", serial, "shell", f"stat -c %s {shlex.quote(remote_path)} 2>/dev/null || true"],
                        timeout_seconds=10.0,
                        env=env,
                    )
                    if stat_proc.returncode == 0 and stat_proc.stdout.strip() == str(st.st_size):
                        _STAGED_MEDIA_CACHE[cache_key] = sig
                        return ok_response({"source": str(src), "remotePath": remote_path, "cached": True})
                remote_parent = os.path.dirname(remote_path) or STAGED_MEDIA_ROOT
                _run(["adb", "-s", serial, "shell", "mkdir", "-p", remote_parent], timeout_seconds=15.0, env=env)
                proc = _run(["adb", "-s", serial, "push", str(src), remote_path], timeout_seconds=max(timeout_seconds, 180.0), env=env)
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb push failed: {proc.stderr.strip() or proc.stdout.strip()}")
                if src.is_file():
                    st = src.stat()
                    _STAGED_MEDIA_CACHE[(serial, remote_path)] = (st.st_size, st.st_mtime_ns)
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


def ensure_emulator_online(
    env: dict[str, str] | None = None,
    timeout_seconds: float = 120.0,
) -> dict[str, Any]:
    import shutil

    resolved_env = env or toolchain_env()
    existing = resolve_device_serial(env=resolved_env)
    if existing:
        _maybe_pulse_remote_keepalive(existing, resolved_env)
        return {"ok": True, "serial": existing, "backend": "existing"}
    helper = shutil.which("pico-remote-emu", path=resolved_env.get("PATH"))
    if not helper:
        return {"ok": False, "error": "pico-remote-emu not found on PATH"}
    proc = _run(
        [helper, "ensure", "--timeout", str(int(max(timeout_seconds, 15.0))), "--json"],
        timeout_seconds=max(timeout_seconds + 20.0, 45.0),
        env=resolved_env,
    )
    parsed = _parse_json_stdout(proc.stdout)
    if isinstance(parsed, dict):
        if parsed.get("ok") and isinstance(parsed.get("serial"), str):
            _maybe_pulse_remote_keepalive(parsed["serial"], resolved_env)
        return parsed
    return {
        "ok": proc.returncode == 0,
        "error": proc.stderr.strip() or proc.stdout.strip(),
    }


def probe_host_tools() -> dict[str, bool]:
    import shutil
    env = toolchain_env()
    path = env.get("PATH")
    return {
        "spatialCli": shutil.which("pico-cli", path=path) is not None,
        "deviceBridge": shutil.which("adb", path=path) is not None,
        "java": shutil.which("java", path=path) is not None,
    }


def in_process_runner(command: Sequence[str], timeout_seconds: float):
    scripts_dir = Path(__file__).resolve().parents[1]
    verif_dir = scripts_dir / "verification"
    if str(verif_dir) not in sys.path:
        sys.path.insert(0, str(verif_dir))
    from harness.controller import CompletedInvocation

    argv = list(command)
    if len(argv) >= 2 and Path(argv[1]).name == "transport.py":
        argv = argv[2:]
    elif argv and Path(argv[0]).name == "transport.py":
        argv = argv[1:]
    if argv and argv[0] == "ensure-session":
        timeout_seconds = max(timeout_seconds, 60.0)
    parser = argparse.ArgumentParser(prog="pico-transport")
    parser.add_argument("verb")
    parser.add_argument("--args-json", default="{}")
    parser.add_argument("--device", default=None)
    parser.add_argument("--timeout-seconds", type=float, default=timeout_seconds)
    try:
        parsed = parser.parse_args(argv)
        parsed_args = json.loads(parsed.args_json)
        if not isinstance(parsed_args, dict):
            raise ValueError("--args-json must decode to a JSON object")
    except Exception as exc:
        doc = attach_failure("contract-mismatch", f"invalid runner arguments: {exc}")
        return CompletedInvocation(EXIT_REPORTED_FAILURE, json.dumps(doc, ensure_ascii=False), "")

    try:
        doc = handle_verb(parsed.verb, parsed_args, min(parsed.timeout_seconds, timeout_seconds), parsed.device)
    except Exception as exc:
        doc = attach_failure("runner-crashed", str(exc))
        return CompletedInvocation(EXIT_UNCAUGHT_EXCEPTION, json.dumps(doc, ensure_ascii=False), "")

    rc = EXIT_SUCCESS if doc.get("success") else EXIT_REPORTED_FAILURE
    return CompletedInvocation(rc, json.dumps(doc, ensure_ascii=False), "")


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
