#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import contextlib
import datetime
import fcntl
import http.client
import io
import json
import math
import os
import random
import re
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
DEFAULT_PERF_PBTX = REPOSITORY_ROOT / "config/perf/enchron_default.pbtx"
PROBE_PORT = 18765
STAGED_MEDIA_ROOT = "/sdcard/Download/EnchronTestMedia"


def staged_media_root(package: str = DEBUG_PACKAGE) -> str:
    pkg = (package or DEBUG_PACKAGE).strip() or DEBUG_PACKAGE
    return f"/sdcard/Android/data/{pkg}/files/EnchronTestMedia"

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


def _detect_app_locale(serial: str, env: dict[str, str], package: str = DEBUG_PACKAGE) -> str:
    p_app = _run(
        ["adb", "-s", serial, "shell", "cmd", "locale", "get-app-locales", package],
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


def _wait_interact_ready(
    serial: str,
    env: dict[str, str],
    deadline_seconds: float = 8.0,
    package: str = DEBUG_PACKAGE,
) -> None:
    deadline = time.monotonic() + deadline_seconds
    while time.monotonic() < deadline:
        q = _interact_query(serial, env, timeout_seconds=5.0, package=package)
        if q.get("success"):
            controls = q["payload"].get("controls") or q["payload"].get("data", {}).get("controls") or []
            if controls:
                return
        time.sleep(0.5)


def _get_mock_pool(media_source: str | None, env: dict[str, str]) -> Any:
    global _MOCK_POOL, _MOCK_POOL_MEDIA_DIR
    if _MOCK_POOL is not None:
        if media_source:
            src = resolve_media_source(media_source, env)
            if not src.is_file():
                raise FileNotFoundError(f"mock-service mediaSource does not exist: {src}")
            dest = _MOCK_POOL.media_root / src.name
            if not dest.is_file() or dest.stat().st_size != src.stat().st_size:
                shutil.copy2(src, dest)
        return _MOCK_POOL
    if str(REPOSITORY_ROOT) not in sys.path:
        sys.path.insert(0, str(REPOSITORY_ROOT))
    from scripts.console.service_pool import HostMockServicePool

    media_dir = Path(tempfile.mkdtemp(prefix="enchron-mock-media-"))
    if media_source:
        src = resolve_media_source(media_source, env)
        if not src.is_file():
            shutil.rmtree(media_dir, ignore_errors=True)
            raise FileNotFoundError(f"mock-service mediaSource does not exist: {src}")
        shutil.copy2(src, media_dir / src.name)
    else:
        default_src = resolve_media_source(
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
    if (
        _CACHED_SERIAL is not None
        and (now - _CACHED_SERIAL[1]) < _SERIAL_CACHE_TTL_SEC
        and (not explicit or _CACHED_SERIAL[0] == explicit)
    ):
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
        if explicit in online:
            _CACHED_SERIAL = (explicit, now)
            return explicit
        return None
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


def _interact_query(
    serial: str,
    env: dict[str, str],
    timeout_seconds: float,
    extra_args: list[str] | None = None,
    package: str = DEBUG_PACKAGE,
) -> dict[str, Any]:
    cmd = ["pico-cli", "interact", "query", "-d", serial, "--package", package, "--format", "json"]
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
    package: str = DEBUG_PACKAGE,
) -> dict[str, Any]:
    end = time.monotonic() + max(deadline_seconds, 5.0)
    last_err = "readiness timeout"
    while time.monotonic() < end:
        if package != DEBUG_PACKAGE:
            pid_p = _run(["adb", "-s", serial, "shell", "pidof", package], timeout_seconds=5.0, env=env)
            if pid_p.returncode == 0 and pid_p.stdout.strip():
                if not verify_interact:
                    return ok_response({"serial": serial, "package": package})
                q = _interact_query(serial, env, timeout_seconds=10.0, package=package)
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
                                "package": package,
                                "nodeCount": len(nodes),
                            }
                        )
                    last_err = "interact query returned empty nodes"
                else:
                    last_err = q.get("failure", {}).get("evidence", {}).get("diagnosis", "query failed")
            else:
                last_err = f"pidof {package} returned empty"
            time.sleep(0.15)
            continue
        try:
            ping = _probe_http_with_retry(serial, env, "ping", timeout_seconds=5.0)
            if ping.get("commandResult", {}).get("ok") is True:
                if not verify_interact:
                    return ok_response(
                        {
                            "serial": serial,
                            "package": package,
                            "probe": ping,
                        }
                    )
                q = _interact_query(serial, env, timeout_seconds=10.0, package=package)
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
                                "package": package,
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


def _resolve_primary_repo_root(repo_root: Path = REPOSITORY_ROOT) -> Path:
    git_entry = repo_root / ".git"
    if git_entry.is_file():
        with contextlib.suppress(OSError):
            lines = git_entry.read_text(encoding="utf-8").splitlines()
            if lines and lines[0].strip().startswith("gitdir:"):
                raw_gitdir = lines[0].strip()[len("gitdir:"):].strip()
                gitdir_path = Path(raw_gitdir)
                if not gitdir_path.is_absolute():
                    gitdir_path = (repo_root / gitdir_path).resolve()
                if gitdir_path.parent.name == "worktrees" and gitdir_path.parents[1].name == ".git":
                    return gitdir_path.parents[2]
    return repo_root


def resolve_media_source(raw: str, env: dict[str, str] | None = None) -> Path:
    resolved_env = env if env is not None else toolchain_env()
    if raw.startswith("testmedia:"):
        rel = raw[len("testmedia:"):].lstrip("/")
        explicit_root = resolved_env.get("ENCHRON_TEST_MEDIA_ROOT", "").strip()
        if explicit_root:
            return Path(explicit_root) / rel
        direct_sibling = REPOSITORY_ROOT.parent / "TestMedia"
        if direct_sibling.is_dir():
            return direct_sibling / rel
        primary_sibling = _resolve_primary_repo_root(REPOSITORY_ROOT).parent / "TestMedia"
        if primary_sibling.is_dir():
            return primary_sibling / rel
        return direct_sibling / rel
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
                env=resolved_env,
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


def _resolve_media_source(raw: str, env: dict[str, str]) -> Path:
    return resolve_media_source(raw, env)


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


def _stage_media_path(
    serial: str,
    src: Path,
    remote_path: str,
    timeout_seconds: float,
    env: dict[str, str],
) -> dict[str, Any]:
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


_IDENTIFIER_TEXT_PREFIXES: tuple[str, ...] = (
    "SourceRow_",
    "FileCard_",
    "ServerRow_",
    "FolderChip_",
    "LibraryFolderCard_",
    "EpisodeCard_",
    "LibraryRow_",
)
_BRAND_TAB_IDENTIFIERS: frozenset[str] = frozenset({
    "Tab_EMBY",
    "Tab_PLEX",
    "Tab_JELLYFIN",
    "Tab_MOONLIGHT",
})


def _infer_text_from_identifier(ident_val: str) -> str:
    for tag_prefix in _IDENTIFIER_TEXT_PREFIXES:
        if ident_val.startswith(tag_prefix):
            return ident_val[len(tag_prefix):]
    if ident_val in _BRAND_TAB_IDENTIFIERS:
        return ident_val[4:].title()
    return ""


def handle_verb(
    verb: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    device_override: str | None = None,
) -> dict[str, Any]:
    if verb == "hold-seconds":
        seconds_val = max(0.0, float(arguments.get("seconds") or 0.0))
        if seconds_val > 0.0:
            time.sleep(seconds_val)
        return ok_response(
            {
                "heldSeconds": round(seconds_val, 3),
                "reason": str(arguments.get("reason") or ""),
            }
        )

    env = toolchain_env()
    serial = resolve_device_serial(device_override or arguments.get("device"), env)
    is_offline_ok = (
        verb == "perf-trace" and str(arguments.get("action") or "").lower() == "analyze"
    )
    if not serial and not is_offline_ok:
        return attach_failure("session-lost", "no online PICO emulator or device found via adb")
    if serial:
        _maybe_pulse_remote_keepalive(serial, env)

    lock_ctx = device_lock(serial) if serial else contextlib.nullcontext()
    try:
        with lock_ctx:
            target_pkg = str(arguments.get("package") or DEBUG_PACKAGE)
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
                            package=target_pkg,
                            auto_install=True,
                        )
                        binding_info = binding.to_dict()
                    except target_binding.TargetBindingError as exc:
                        return attach_failure(exc.kind, str(exc), extra_payload=exc.evidence)
                if not binding_info or not binding_info.get("reinstalled"):
                    if target_pkg == DEBUG_PACKAGE:
                        try:
                            ping = _probe_http_with_retry(serial, env, "ping", timeout_seconds=3.0)
                            if ping.get("commandResult", {}).get("ok") is True:
                                _wait_interact_ready(serial, env, deadline_seconds=5.0, package=target_pkg)
                                detected_locale = _detect_app_locale(serial, env, package=target_pkg)
                                return ok_response(
                                    {
                                        "serial": serial,
                                        "package": target_pkg,
                                        "fastPath": True,
                                        "locale": detected_locale,
                                        "binding": binding_info,
                                        "probe": ping,
                                    }
                                )
                        except Exception:
                            pass
                    else:
                        pid_p = _run(["adb", "-s", serial, "shell", "pidof", target_pkg], timeout_seconds=5.0, env=env)
                        if pid_p.returncode == 0 and pid_p.stdout.strip():
                            _wait_interact_ready(serial, env, deadline_seconds=5.0, package=target_pkg)
                            detected_locale = _detect_app_locale(serial, env, package=target_pkg)
                            return ok_response(
                                {
                                    "serial": serial,
                                    "package": target_pkg,
                                    "fastPath": True,
                                    "locale": detected_locale,
                                    "binding": binding_info,
                                }
                            )
                launch = _run(
                    ["adb", "-s", serial, "shell", "monkey", "-p", target_pkg, "-c", "android.intent.category.LAUNCHER", "1"],
                    timeout_seconds=20.0,
                    env=env,
                )
                if launch.returncode != 0:
                    launch = _run(["pico-cli", "app", "launch", target_pkg, "-d", serial], timeout_seconds=30.0, env=env)
                    if launch.returncode != 0:
                        return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                ready_resp = _wait_ready(
                    serial,
                    env,
                    deadline_seconds=min(timeout_seconds, 60.0),
                    verify_interact=verify_interact,
                    package=target_pkg,
                )
                if ready_resp.get("success"):
                    _wait_interact_ready(serial, env, deadline_seconds=8.0, package=target_pkg)
                    ready_resp["payload"]["locale"] = _detect_app_locale(serial, env, package=target_pkg)
                    if binding_info:
                        ready_resp["payload"]["binding"] = binding_info
                return ready_resp

            if verb in ("halt-session", "halt", "terminate", "stop"):
                _run(["pico-cli", "app", "stop", target_pkg, "-d", serial], timeout_seconds=15.0, env=env)
                if target_pkg == DEBUG_PACKAGE:
                    _run(["adb", "-s", serial, "forward", "--remove", f"tcp:{PROBE_PORT}"], timeout_seconds=10.0, env=env)
                return ok_response({"serial": serial, "package": target_pkg, "halted": True})

            if verb in ("relaunch", "activate"):
                if verb == "relaunch":
                    _run(["pico-cli", "app", "stop", target_pkg, "-d", serial], timeout_seconds=15.0, env=env)
                    time.sleep(0.3)
                launch = _run(["pico-cli", "app", "launch", target_pkg, "-d", serial], timeout_seconds=30.0, env=env)
                if launch.returncode != 0:
                    return attach_failure("app-not-running", f"app launch failed: {launch.stderr.strip() or launch.stdout.strip()}")
                ready_resp = _wait_ready(serial, env, deadline_seconds=min(timeout_seconds, 60.0), package=target_pkg)
                if ready_resp.get("success"):
                    _wait_interact_ready(serial, env, deadline_seconds=8.0, package=target_pkg)
                return ready_resp

            if verb in ("snapshot", "accessibility-inspect"):
                extra: list[str] = []
                if arguments.get("includeHidden"):
                    extra.append("--include-hidden")
                return _interact_query(serial, env, timeout_seconds=timeout_seconds, extra_args=extra, package=target_pkg)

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
                raw_ids = arguments.get("identifiers")
                first_list_ident = str(raw_ids[0]) if isinstance(raw_ids, list) and raw_ids else ""
                ident_val = str(arguments.get("identifier") or first_list_ident or "")
                inferred_text = _infer_text_from_identifier(ident_val)

                cmd: list[str] | None = [
                    "pico-cli", "interact", "act",
                    "-d", serial,
                    "--package", target_pkg,
                    "--action", "click",
                    "--compact",
                    "--format", "json",
                ]
                if arguments.get("component"):
                    cmd.extend(["--project", str(REPOSITORY_ROOT), "--contract", ".pico/accessibility/contract.json", "--component", str(arguments["component"])])
                elif arguments.get("semanticId"):
                    cmd.extend(["--semantic-id", str(arguments["semanticId"])])
                elif arguments.get("node"):
                    cmd.extend(["--node", str(arguments["node"])])
                elif arguments.get("label"):
                    cmd.extend(["--text", str(arguments["label"])])
                elif arguments.get("text"):
                    cmd.extend(["--text", str(arguments["text"])])
                elif inferred_text:
                    cmd.extend(["--text", inferred_text])
                elif ident_val == "enchron_immersive_controls_panel":
                    cmd.extend(["--semantic-id", ident_val])
                elif ident_val or arguments.get("identifiers"):
                    cmd = None
                else:
                    return attach_failure("contract-mismatch", f"{verb} requires component, semanticId, identifier, node, label, or text")
                proc = None
                if cmd is not None:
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
                q = _interact_query(serial, env, timeout_seconds=15.0, package=target_pkg)
                if q.get("success"):
                    controls = q["payload"].get("controls") or q["payload"].get("data", {}).get("controls") or []
                    needle = str(arguments.get("label") or arguments.get("text") or ident_val or arguments.get("semanticId") or "")
                    stripped_needle = _infer_text_from_identifier(needle)
                    wanted_role = str(arguments.get("role") or "").lower()
                    matched_node = None
                    for pass_role in (True, False):
                        for allow_token in (False, True):
                            if allow_token and not stripped_needle:
                                continue
                            for item in controls:
                                name = str(item.get("name") or "")
                                rid = str(item.get("resourceId") or "")
                                sid = str(item.get("semanticId") or "")
                                irole = str(item.get("role") or "").lower()
                                if pass_role and wanted_role and irole and wanted_role not in irole:
                                    continue
                                if not allow_token and needle and (
                                    name == needle
                                    or name.lower() == needle.lower()
                                    or sid == needle
                                    or rid.endswith(needle)
                                    or (stripped_needle and name == stripped_needle)
                                ):
                                    matched_node = item.get("node") or item.get("id")
                                    break
                                if allow_token and stripped_needle and f" {stripped_needle} " in f" {name} ":
                                    matched_node = item.get("node") or item.get("id")
                                    break
                            if matched_node:
                                break
                        if matched_node:
                            break
                    if matched_node:
                        p2 = _run(
                            ["pico-cli", "interact", "perform", "-d", serial, "--package", target_pkg, "--node", str(matched_node), "--action-id", "16", "--compact", "--format", "json"],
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
                err_detail = (proc.stderr.strip() or proc.stdout.strip()[:300]) if proc is not None else f"target not matched in interact query: {arguments}"
                err_rc = proc.returncode if proc is not None else 1
                return attach_failure(
                    "assertion-mismatch",
                    f"interact act failed (rc={err_rc}): {err_detail}",
                )

            if verb in ("swipeUp", "swipeDown", "swipeLeft", "swipeRight"):
                coords = {
                    "swipeUp": ("960", "760", "960", "320"),
                    "swipeDown": ("960", "320", "960", "760"),
                    "swipeLeft": ("1280", "540", "640", "540"),
                    "swipeRight": ("640", "540", "1280", "540"),
                }[verb]
                dur_ms = str(max(80, int(float(arguments.get("duration") or 0.25) * 1000)))
                proc = _run(
                    ["adb", "-s", serial, "shell", "input", "swipe", *coords, dur_ms],
                    timeout_seconds=min(timeout_seconds, 15.0),
                    env=env,
                )
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb input swipe failed: {proc.stderr.strip()}")
                return ok_response({"package": target_pkg, "action": verb, "swiped": True})

            if verb == "interact-batch":
                actions_list = arguments.get("actions")
                if not isinstance(actions_list, list) or not actions_list:
                    return attach_failure("contract-mismatch", "interact-batch requires a non-empty actions list")
                cmd = [
                    "pico-cli", "interact", "batch",
                    "-d", serial,
                    "--package", target_pkg,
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
                perf_action = str(arguments.get("action") or "gfxinfo").lower()
                if perf_action == "analyze":
                    raw_tp = arguments.get("tracePath") or arguments.get("outputPath")
                    if not raw_tp:
                        return attach_failure("contract-mismatch", "perf-trace analyze requires tracePath")
                    tp = Path(str(raw_tp))
                    if not tp.is_absolute():
                        tp = REPOSITORY_ROOT / tp
                    if not tp.is_file() or tp.stat().st_size == 0:
                        return attach_failure(
                            "contract-mismatch",
                            f"tracePath does not exist or is empty: {tp}",
                        )
                    analyzed = analyze_perf_trace_file(
                        serial,
                        tp,
                        pkg=str(arguments.get("package") or DEBUG_PACKAGE),
                        nominal_fps=int(round(float(arguments.get("nominalFps", 90)))),
                        spatial_diagnose=bool(arguments.get("spatialDiagnose", False)),
                        pbtx_arg=_resolve_pbtx_arg(arguments.get("pbtx")),
                        seconds=int(arguments.get("seconds") or 0),
                        action_name="analyze",
                        env=env,
                    )
                    if not analyzed.get("ok"):
                        return attach_failure(
                            "runner-crashed",
                            str(analyzed.get("error") or "trace analysis failed"),
                        )
                    return ok_response(analyzed)
                assert serial is not None
                if perf_action == "record":
                    return _run_perf_trace_record(
                        serial,
                        arguments,
                        timeout_seconds,
                        env,
                        spatial_diagnose_default=False,
                    )
                if perf_action == "spatial-trace":
                    return _run_perf_trace_record(
                        serial,
                        arguments,
                        timeout_seconds,
                        env,
                        spatial_diagnose_default=True,
                    )
                if perf_action == "live":
                    return _run_perf_trace_live(serial, arguments, timeout_seconds, env)
                if perf_action == "resource-snapshot":
                    settle_ms = max(0, int(arguments.get("settleMs") or 0))
                    if settle_ms > 0:
                        time.sleep(min(settle_ms, 10_000) / 1000.0)
                    snap = _collect_resource_snapshot(serial, target_pkg, env)
                    if snap.get("pid") is None:
                        return attach_failure(
                            "app-not-running",
                            f"target package {target_pkg} is not running",
                            extra_payload=snap,
                        )
                    return ok_response(snap)
                if perf_action in ("gfxinfo", "sample"):
                    return _run_perf_trace_gfxinfo(serial, arguments, timeout_seconds, env)
                return attach_failure("contract-mismatch", f"unsupported perf-trace action: {perf_action}")

            if verb == "runtime-audit":
                rc, parsed, text = run_accessibility_contract(REPOSITORY_ROOT, "audit", runtime=True, package=target_pkg)
                if rc != 0:
                    return attach_failure("assertion-mismatch", f"runtime accessibility audit failed: {text[:300]}", extra_payload=parsed)
                return ok_response(parsed)

            if verb == "set-locale":
                locale_tag = str(arguments.get("locale") or "en")
                locale_prop = locale_tag.replace("_", "-")
                _run(
                    ["adb", "-s", serial, "shell", "cmd", "locale", "set-app-locales", target_pkg, "--locales", locale_prop],
                    timeout_seconds=15.0,
                    env=env,
                )
                if arguments.get("relaunch", True):
                    _run(["pico-cli", "app", "stop", target_pkg, "-d", serial], timeout_seconds=15.0, env=env)
                    time.sleep(0.3)
                    launch = _run(["pico-cli", "app", "launch", target_pkg, "-d", serial], timeout_seconds=30.0, env=env)
                    if launch.returncode != 0:
                        return attach_failure("app-not-running", f"app relaunch for locale {locale_tag} failed")
                    _wait_ready(serial, env, deadline_seconds=30.0, package=target_pkg)
                    _wait_interact_ready(serial, env, deadline_seconds=8.0, package=target_pkg)
                else:
                    time.sleep(0.35)
                    _wait_ready(serial, env, deadline_seconds=10.0, package=target_pkg)
                    _wait_interact_ready(serial, env, deadline_seconds=8.0, package=target_pkg)
                return ok_response({"locale": locale_tag, "package": target_pkg, "applied": True})

            if verb == "mock-service":
                assert serial is not None
                provider = str(arguments.get("provider") or "webdav").lower()
                action = str(arguments.get("action") or "start").lower()
                recipe = str(arguments.get("recipe") or "healthy")
                delay_ms = int(arguments.get("delayMs") or 0)
                throttle_kbps = int(arguments.get("throttleKbps") or 0)
                tls = bool(arguments.get("tls", False))
                paired = bool(arguments.get("paired", False))
                try:
                    pool = _get_mock_pool(arguments.get("mediaSource"), env)
                except FileNotFoundError as exc:
                    return attach_failure("contract-mismatch", str(exc))
                if action == "stop":
                    if provider == "all":
                        for svc_item in list(pool._services.values()):
                            _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc_item.port}"], timeout_seconds=10.0, env=env)
                            if svc_item.https_port:
                                _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc_item.https_port}"], timeout_seconds=10.0, env=env)
                        pool.stop_all()
                        return ok_response({"provider": "all", "stopped": True})
                    svc = pool.get(provider)
                    if svc is not None:
                        _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc.port}"], timeout_seconds=10.0, env=env)
                        if svc.https_port:
                            _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{svc.https_port}"], timeout_seconds=10.0, env=env)
                        svc.stop()
                        pool._services.pop(provider, None)
                    return ok_response({"provider": provider, "stopped": True})
                if action == "start":
                    prev_svc = pool.get(provider)
                    prev_port = prev_svc.port if prev_svc is not None else None
                    svc = pool.start(
                        provider,
                        recipe=recipe,
                        delay_ms=delay_ms,
                        throttle_kbps=throttle_kbps,
                        paired=paired,
                        tls=tls,
                    )
                    if prev_port is not None and prev_port != svc.port:
                        _run(["adb", "-s", serial, "reverse", "--remove", f"tcp:{prev_port}"], timeout_seconds=10.0, env=env)
                    state_snap = svc.snapshot()
                    rev = _run(
                        ["adb", "-s", serial, "reverse", f"tcp:{svc.port}", f"tcp:{svc.port}"],
                        timeout_seconds=15.0,
                        env=env,
                    )
                    if rev.returncode != 0:
                        return attach_failure("runner-crashed", f"adb reverse tcp:{svc.port} failed: {rev.stderr.strip()}")
                    if svc.https_port:
                        rev_tls = _run(
                            ["adb", "-s", serial, "reverse", f"tcp:{svc.https_port}", f"tcp:{svc.https_port}"],
                            timeout_seconds=15.0,
                            env=env,
                        )
                        if rev_tls.returncode != 0:
                            return attach_failure("runner-crashed", f"adb reverse tcp:{svc.https_port} failed: {rev_tls.stderr.strip()}")
                    scheme = svc.scheme or ("smb" if provider == "smb" else "http")
                    url = f"{scheme}://127.0.0.1:{svc.port}"
                    return ok_response(
                        {
                            "provider": provider,
                            "scheme": scheme,
                            "host": "127.0.0.1",
                            "port": svc.port,
                            "httpsPort": svc.https_port,
                            "url": url,
                            "tls": scheme == "https",
                            "fingerprintSha256": svc.fingerprint_sha256,
                            "recipe": recipe,
                            "delayMs": delay_ms,
                            "throttleKbps": int(state_snap.get("throttleKbps", throttle_kbps)),
                            "credentials": svc.credentials,
                            "state": state_snap,
                        }
                    )
                svc = pool.get(provider)
                if svc is None:
                    return attach_failure("contract-mismatch", f"mock-service {provider} is not running")
                if action == "fault":
                    snap = svc.set_recipe(
                        recipe,
                        delay_ms=delay_ms,
                        throttle_kbps=throttle_kbps,
                        paired=bool(arguments["paired"]) if "paired" in arguments else None,
                    )
                    return ok_response(
                        {
                            "provider": provider,
                            "port": svc.port,
                            "scheme": svc.scheme,
                            "fingerprintSha256": svc.fingerprint_sha256,
                            "throttleKbps": int(snap.get("throttleKbps", throttle_kbps)),
                            "state": snap,
                        }
                    )
                cur_snap = svc.snapshot()
                return ok_response(
                    {
                        "provider": provider,
                        "port": svc.port,
                        "scheme": svc.scheme,
                        "fingerprintSha256": svc.fingerprint_sha256,
                        "throttleKbps": int(cur_snap.get("throttleKbps", 0)),
                        "state": cur_snap,
                    }
                )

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
                    q = _interact_query(serial, env, timeout_seconds=15.0, package=target_pkg)
                    if not q.get("success"):
                        pid_check = _run(["adb", "-s", serial, "shell", "pidof", target_pkg], timeout_seconds=10.0, env=env)
                        if pid_check.returncode != 0 or not pid_check.stdout.strip():
                            return attach_failure(
                                "runner-crashed",
                                f"chaos step {step_idx + 1}/{steps}: app process died",
                                extra_payload={"trace": trace, "seed": seed, "failedStep": step_idx + 1},
                            )
                        _run(["adb", "-s", serial, "shell", "input", "keyevent", "4"], timeout_seconds=10.0, env=env)
                        time.sleep(0.4)
                        q = _interact_query(serial, env, timeout_seconds=15.0, package=target_pkg)
                        if not q.get("success"):
                            _run(["pico-cli", "app", "launch", target_pkg, "-d", serial], timeout_seconds=20.0, env=env)
                            _wait_interact_ready(serial, env, deadline_seconds=6.0, package=target_pkg)
                            q = _interact_query(serial, env, timeout_seconds=15.0, package=target_pkg)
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
                        ["pico-cli", "interact", "perform", "-d", serial, "--package", target_pkg, "--node", node_id, "--action-id", "16", "--format", "json"],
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
                        pid_proc = _run(["adb", "-s", serial, "shell", "pidof", target_pkg], timeout_seconds=10.0, env=env)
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
                    q = _interact_query(serial, env, timeout_seconds=15.0, package=target_pkg)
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
                    "--package", target_pkg,
                    "--node", str(node_id),
                    "--action-id", "2097152",
                    "--arguments", arg_json,
                    "--compact",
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
                return _interact_query(serial, env, timeout_seconds=timeout_seconds, package=target_pkg)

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
                if str(arguments.get("action") or "") == "cleanup":
                    pkg_stage_root = staged_media_root(target_pkg)
                    rel = str(arguments.get("target") or "").strip().strip("/")
                    if not rel or ".." in rel:
                        return attach_failure("contract-mismatch", f"invalid cleanup target: {rel!r}")
                    remote_clean = f"{pkg_stage_root}/{rel}"
                    _run(["adb", "-s", serial, "shell", f"rm -rf {shlex.quote(remote_clean)}"], timeout_seconds=30.0, env=env)
                    return ok_response({"cleaned": remote_clean})
                src = resolve_media_source(str(arguments.get("source", "")), env)
                if not src.exists():
                    return attach_failure("contract-mismatch", f"stage-media source does not exist: {src}")
                target_name = str(arguments.get("target") or src.name)
                remote_path = target_name if target_name.startswith("/") else f"{STAGED_MEDIA_ROOT}/{target_name}"
                return _stage_media_path(serial, src, remote_path, timeout_seconds, env)

            if verb == "stage-dir-tree":
                seed_raw = str(
                    arguments.get("seedSource")
                    or "testmedia:TestVectors/Enchron/PlaybackBehavior/sdr-bframe-multiaudio-avsync-30s.mp4"
                )
                src = resolve_media_source(seed_raw, env)
                if not src.is_file():
                    return attach_failure("contract-mismatch", f"stage-dir-tree seedSource does not exist: {src}")
                pkg_stage_root = staged_media_root(target_pkg)
                seed_remote = f"{pkg_stage_root}/perf_seed_30s.mp4"
                pushed = _stage_media_path(serial, src, seed_remote, timeout_seconds, env)
                if not pushed.get("success"):
                    return pushed
                target_dir = str(arguments.get("targetDir") or "perf_dir120")
                dir_root = target_dir if target_dir.startswith("/") else f"{pkg_stage_root}/{target_dir}"
                file_count = max(1, int(arguments.get("fileCount") or 119))
                q_dir = shlex.quote(dir_root)
                q_seed = shlex.quote(seed_remote)
                script = (
                    f"mkdir -p {q_dir}/level1/level2/level3/level4 && "
                    f"cnt=$(ls -1 {q_dir}/*.mp4 2>/dev/null | wc -l); "
                    f"if [ \"$cnt\" -lt {file_count} ]; then "
                    f"i=1; while [ $i -le {file_count} ]; do "
                    f"num=$(printf '%03d' $i); "
                    f"[ -f {q_dir}/clip_$num.mp4 ] || head -c 4096 {q_seed} > {q_dir}/clip_$num.mp4; "
                    f"i=$((i+1)); done; "
                    f"fi; "
                    f"[ -f {q_dir}/level1/l1.mp4 ] || head -c 4096 {q_seed} > {q_dir}/level1/l1.mp4; "
                    f"[ -f {q_dir}/level1/level2/l2.mp4 ] || head -c 4096 {q_seed} > {q_dir}/level1/level2/l2.mp4; "
                    f"[ -f {q_dir}/level1/level2/level3/l3.mp4 ] || head -c 4096 {q_seed} > {q_dir}/level1/level2/level3/l3.mp4; "
                    f"[ -f {q_dir}/level1/level2/level3/level4/l4.mp4 ] || head -c 4096 {q_seed} > {q_dir}/level1/level2/level3/level4/l4.mp4; "
                    f"ls -1 {q_dir} | wc -l"
                )
                tree_proc = _run(["adb", "-s", serial, "shell", script], timeout_seconds=max(timeout_seconds, 90.0), env=env)
                if tree_proc.returncode != 0:
                    return attach_failure("runner-crashed", f"stage-dir-tree failed: {tree_proc.stderr.strip()}")
                entry_count = _parse_proc_count(tree_proc.stdout)
                return ok_response({"remoteDir": dir_root, "entryCount": entry_count})

            if verb == "am-start":
                activity = str(arguments.get("activity") or "com.xiongzhipeng.enchron.MainWindowActivity")
                component = activity if "/" in activity else f"{target_pkg}/{activity}"
                proc = _run(
                    ["adb", "-s", serial, "shell", "am", "start", "-W", "-n", component],
                    timeout_seconds=min(timeout_seconds, 30.0),
                    env=env,
                )
                out = proc.stdout or ""
                if proc.returncode != 0 or "Error:" in out or "Exception" in out:
                    return attach_failure(
                        "app-not-running",
                        f"am start failed for {component}: {(proc.stderr or out).strip()[:300]}",
                    )
                total_ms = 0.0
                wait_ms = 0.0
                for line in out.splitlines():
                    s = line.strip()
                    if s.startswith("TotalTime:"):
                        with contextlib.suppress(ValueError):
                            total_ms = float(s.split(":", 1)[1].strip())
                    elif s.startswith("WaitTime:"):
                        with contextlib.suppress(ValueError):
                            wait_ms = float(s.split(":", 1)[1].strip())
                settle_ms = max(0, int(arguments.get("settleMs") or 0))
                if settle_ms > 0:
                    time.sleep(min(settle_ms, 10_000) / 1000.0)
                return ok_response(
                    {
                        "package": target_pkg,
                        "component": component,
                        "totalTimeMs": total_ms,
                        "waitTimeMs": wait_ms,
                        "raw": out.strip(),
                    }
                )

            if verb == "force-stop":
                mode = str(arguments.get("mode") or "force-stop").lower()
                am_sub = "kill" if mode == "kill" else "force-stop"
                proc = _run(
                    ["adb", "-s", serial, "shell", "am", am_sub, target_pkg],
                    timeout_seconds=min(timeout_seconds, 15.0),
                    env=env,
                )
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"am {am_sub} {target_pkg} failed: {proc.stderr.strip()}")
                settle_ms = max(0, int(arguments.get("settleMs") or 0))
                if settle_ms > 0:
                    time.sleep(min(settle_ms, 10_000) / 1000.0)
                return ok_response({"package": target_pkg, "mode": am_sub, "stopped": True})

            if verb == "keyevent":
                keycode = str(arguments.get("keycode") or "").strip()
                if not keycode:
                    return attach_failure("contract-mismatch", "keyevent requires keycode")
                proc = _run(
                    ["adb", "-s", serial, "shell", "input", "keyevent", keycode],
                    timeout_seconds=min(timeout_seconds, 15.0),
                    env=env,
                )
                if proc.returncode != 0:
                    return attach_failure("runner-crashed", f"adb input keyevent {keycode} failed: {proc.stderr.strip()}")
                settle_ms = max(0, int(arguments.get("settleMs") or 0))
                if settle_ms > 0:
                    time.sleep(min(settle_ms, 10_000) / 1000.0)
                return ok_response({"keycode": keycode, "sent": True})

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
                assert serial is not None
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


def run_accessibility_contract(
    root: Path,
    action: str,
    runtime: bool = False,
    package: str = DEBUG_PACKAGE,
) -> tuple[int, dict[str, Any], str]:
    env = toolchain_env()
    contract_path = root / ".pico/accessibility/contract.json"
    if action == "init":
        cmd = ["pico-cli", "accessibility", "contract", "init", "--project", str(root), "--format", "json"]
    elif runtime:
        cmd = ["pico-cli", "accessibility", "runtime-audit", "--project", str(root), "--contract", str(contract_path), "--package", package, "--format", "json"]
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


class _PerfQueryError(RuntimeError):
    pass


def percentile_linear(sorted_vals: Sequence[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return float(sorted_vals[0])
    clamped = min(1.0, max(0.0, float(pct)))
    idx = (len(sorted_vals) - 1) * clamped
    lo = math.floor(idx)
    hi = math.ceil(idx)
    if lo == hi:
        return float(sorted_vals[lo])
    frac = idx - lo
    return float(sorted_vals[lo]) * (1.0 - frac) + float(sorted_vals[hi]) * frac


def parse_meminfo_snapshot(text: str) -> dict[str, float | None]:
    if not text or "No process found" in text:
        return {
            "totalPssMb": None,
            "nativeHeapMb": None,
            "dalvikHeapMb": None,
            "graphicsMb": None,
        }
    total_match = re.search(r"TOTAL\s+PSS:\s*(\d+)", text) or re.search(
        r"^\s*TOTAL:?\s+(\d+)\b", text, re.MULTILINE
    )
    if total_match is None:
        return {
            "totalPssMb": None,
            "nativeHeapMb": None,
            "dalvikHeapMb": None,
            "graphicsMb": None,
        }
    total_pss_mb = round(int(total_match.group(1)) / 1024.0, 2)

    native_match = re.search(r"^\s*Native Heap\s+(\d+)\b", text, re.MULTILINE) or re.search(
        r"^\s*Native Heap:\s*(\d+)\b", text, re.MULTILINE
    )
    native_mb = round(int(native_match.group(1)) / 1024.0, 2) if native_match else 0.0

    dalvik_match = re.search(r"^\s*Dalvik Heap\s+(\d+)\b", text, re.MULTILINE) or re.search(
        r"^\s*(?:Dalvik|Java) Heap:\s*(\d+)\b", text, re.MULTILINE
    )
    dalvik_mb = round(int(dalvik_match.group(1)) / 1024.0, 2) if dalvik_match else 0.0

    gfx_summary = re.search(r"^\s*Graphics:\s*(\d+)\b", text, re.MULTILINE)
    if gfx_summary is not None:
        graphics_mb = round(int(gfx_summary.group(1)) / 1024.0, 2)
    else:
        gfx_rows = re.findall(
            r"^\s*(?:Gfx dev|EGL mtrack|GL mtrack)\s+(\d+)\b", text, re.MULTILINE
        )
        graphics_mb = round(sum(int(v) for v in gfx_rows) / 1024.0, 2) if gfx_rows else 0.0

    return {
        "totalPssMb": total_pss_mb,
        "nativeHeapMb": native_mb,
        "dalvikHeapMb": dalvik_mb,
        "graphicsMb": graphics_mb,
    }


def parse_cpu_temp_c(text: str) -> float | None:
    if not text:
        return None
    candidates: list[float] = []
    for m in re.finditer(
        r"Temperature\{mValue=([-+]?\d+(?:\.\d+)?),\s*mType=(\d+),\s*mName=([^,}]+)",
        text,
    ):
        raw_val = float(m.group(1))
        m_type = int(m.group(2))
        m_name = m.group(3).strip().lower()
        if m_type == 0 or m_name.startswith(("cpu", "cpuss", "soc", "ap", "tsens")):
            val = raw_val / 1000.0 if abs(raw_val) > 200.0 else raw_val
            if 0.0 < val < 150.0:
                candidates.append(val)
    for line in text.splitlines():
        kv = re.match(
            r"^\s*(?:cpu|cpuss|soc|ap|tsens)[A-Za-z0-9_-]*\s*[=:]\s*([-+]?\d+(?:\.\d+)?)\s*$",
            line,
            re.IGNORECASE,
        )
        if kv:
            raw_val = float(kv.group(1))
            val = raw_val / 1000.0 if abs(raw_val) > 200.0 else raw_val
            if 0.0 < val < 150.0:
                candidates.append(val)
    return round(max(candidates), 2) if candidates else None


def _parse_proc_count(stdout: str) -> int:
    lines = [ln.strip() for ln in stdout.splitlines() if ln.strip()]
    if not lines:
        return 0
    if len(lines) == 1 and lines[0].isdigit():
        return int(lines[0])
    return len(lines)


def _first_int(sources: Sequence[dict[str, Any]], key: str) -> int | None:
    for src in sources:
        val = src.get(key)
        if isinstance(val, bool):
            continue
        if isinstance(val, (int, float)):
            return int(val)
    return None


def _collect_resource_snapshot(serial: str, pkg: str, env: dict[str, str]) -> dict[str, Any]:
    pid_proc = _run(["adb", "-s", serial, "shell", "pidof", pkg], timeout_seconds=10.0, env=env)
    pid: int | None = None
    if pid_proc.returncode == 0 and pid_proc.stdout.strip():
        for tok in pid_proc.stdout.split():
            if tok.isdigit():
                pid = int(tok)
                break

    mem_proc = _run(["adb", "-s", serial, "shell", "dumpsys", "meminfo", pkg], timeout_seconds=15.0, env=env)
    mem = parse_meminfo_snapshot(mem_proc.stdout if mem_proc.returncode == 0 else "")

    fd_count = 0
    thread_count = 0
    container_index_bytes = 0
    if pid is not None:
        q_pkg = shlex.quote(pkg)
        fd_proc = _run(
            [
                "adb", "-s", serial, "shell",
                f"(ls -1 /proc/{pid}/fd 2>/dev/null || run-as {q_pkg} ls -1 /proc/{pid}/fd 2>/dev/null) | wc -l",
            ],
            timeout_seconds=10.0,
            env=env,
        )
        if fd_proc.returncode == 0:
            fd_count = _parse_proc_count(fd_proc.stdout)
        task_proc = _run(
            [
                "adb", "-s", serial, "shell",
                f"(ls -1 /proc/{pid}/task 2>/dev/null || run-as {q_pkg} ls -1 /proc/{pid}/task 2>/dev/null) | wc -l",
            ],
            timeout_seconds=10.0,
            env=env,
        )
        if task_proc.returncode == 0:
            thread_count = _parse_proc_count(task_proc.stdout)
        idx_proc = _run(
            [
                "adb", "-s", serial, "shell",
                f"run-as {q_pkg} sh -c 'for d in cache/enchron_container_index cache/enchron-container-indexes; do if [ -d \"$d\" ]; then find \"$d\" -type f -exec stat -c %s {{}} + 2>/dev/null; fi; done' 2>/dev/null || true",
            ],
            timeout_seconds=10.0,
            env=env,
        )
        if idx_proc.returncode == 0 and idx_proc.stdout.strip():
            container_index_bytes = sum(int(tok) for tok in idx_proc.stdout.split() if tok.isdigit())

    probe_reachable = False
    active_decoders: int | None = None
    active_surfaces: int | None = None
    inflight_seek_gen: int | None = None
    if pkg == DEBUG_PACKAGE:
        try:
            probe_doc = _probe_http_with_retry(serial, env, "playbackProbe", timeout_seconds=3.0)
            if isinstance(probe_doc, dict) and probe_doc.get("commandResult", {}).get("ok") is not False:
                probe_reachable = True
                sources = [
                    s
                    for s in (
                        probe_doc.get("commandResult"),
                        probe_doc.get("playback"),
                        probe_doc,
                    )
                    if isinstance(s, dict)
                ]
                active_decoders = _first_int(sources, "activeVideoDecoders")
                active_surfaces = _first_int(sources, "activeSurfaces")
                inflight_seek_gen = _first_int(sources, "inflightSeekGeneration")
                if fd_count == 0:
                    probe_fd = _first_int(sources, "openFdCount")
                    if probe_fd is not None and probe_fd > 0:
                        fd_count = probe_fd
                if thread_count == 0:
                    probe_threads = _first_int(sources, "threadCount")
                    if probe_threads is not None and probe_threads > 0:
                        thread_count = probe_threads
        except Exception:
            probe_reachable = False

    return {
        "action": "resource-snapshot",
        "source": "resource-snapshot",
        "package": pkg,
        "pid": pid,
        "totalPssMb": mem["totalPssMb"],
        "nativeHeapMb": mem["nativeHeapMb"],
        "dalvikHeapMb": mem["dalvikHeapMb"],
        "graphicsMb": mem["graphicsMb"],
        "fdCount": fd_count,
        "threadCount": thread_count,
        "containerIndexBytes": container_index_bytes,
        "activeVideoDecoders": active_decoders,
        "activeSurfaces": active_surfaces,
        "inflightSeekGeneration": inflight_seek_gen,
        "probeReachable": probe_reachable,
    }


def extract_trace_session_id(stdout: str) -> str | None:
    if not stdout:
        return None
    m = re.search(r"\[TraceLoad\]\s*Session:\s*(\S+)", stdout)
    if m:
        return m.group(1).strip()
    parsed = _parse_json_stdout(stdout)
    if isinstance(parsed, dict):
        sid = parsed.get("sessionId") or (
            parsed.get("data", {}).get("sessionId") if isinstance(parsed.get("data"), dict) else None
        )
        if isinstance(sid, str) and sid.strip():
            return sid.strip()
    return None


def _tokenize_rfc4180(text: str) -> list[list[tuple[str, bool]]]:
    rows: list[list[tuple[str, bool]]] = []
    cur_row: list[tuple[str, bool]] = []
    buf: list[str] = []
    in_quotes = False
    was_quoted = False
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if in_quotes:
            if ch == '"':
                if i + 1 < n and text[i + 1] == '"':
                    buf.append('"')
                    i += 2
                    continue
                in_quotes = False
                i += 1
                continue
            buf.append(ch)
            i += 1
            continue
        if ch == '"' and not buf and not was_quoted:
            in_quotes = True
            was_quoted = True
            i += 1
            continue
        if ch == ",":
            cur_row.append(("".join(buf), was_quoted))
            buf = []
            was_quoted = False
            i += 1
            continue
        if ch in ("\r", "\n"):
            if ch == "\r" and i + 1 < n and text[i + 1] == "\n":
                i += 1
            if cur_row or buf or was_quoted:
                cur_row.append(("".join(buf), was_quoted))
                rows.append(cur_row)
                cur_row = []
                buf = []
                was_quoted = False
            i += 1
            continue
        buf.append(ch)
        i += 1
    if cur_row or buf or was_quoted:
        cur_row.append(("".join(buf), was_quoted))
        rows.append(cur_row)
    return rows


def _coerce_csv_cell(val: str, was_quoted: bool) -> Any:
    if val == "[NULL]":
        return None
    if was_quoted:
        return val
    stripped = val.strip()
    if not stripped or stripped == "[NULL]":
        return None
    try:
        return int(stripped)
    except ValueError:
        pass
    try:
        return float(stripped)
    except ValueError:
        return stripped


def parse_trace_processor_csv(stdout: str) -> list[dict[str, Any]]:
    stripped = stdout.strip()
    if not stripped:
        return []
    if stripped[0] in ("{", "["):
        try:
            decoded = json.loads(stripped)
            if isinstance(decoded, list):
                return [r for r in decoded if isinstance(r, dict)]
            if isinstance(decoded, dict):
                data = decoded.get("data")
                rows = data.get("rows") if isinstance(data, dict) else decoded.get("rows")
                if isinstance(rows, list):
                    return [r for r in rows if isinstance(r, dict)]
                return [decoded]
        except json.JSONDecodeError:
            pass
    tokenized = _tokenize_rfc4180(stripped)
    if len(tokenized) < 2:
        return []
    headers = [cell for cell, _ in tokenized[0]]
    out: list[dict[str, Any]] = []
    for row in tokenized[1:]:
        if len(row) == 1 and row[0][0] == "" and not row[0][1] and len(headers) > 1:
            continue
        item: dict[str, Any] = {}
        for idx, header in enumerate(headers):
            if idx < len(row):
                cell_val, quoted = row[idx]
                item[header] = _coerce_csv_cell(cell_val, quoted)
            else:
                item[header] = None
        out.append(item)
    return out


def aggregate_enchron_slices(rows: Sequence[dict[str, Any]]) -> list[dict[str, Any]]:
    grouped_ms: dict[str, list[float]] = {}
    pre_aggregated: list[dict[str, Any]] = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        raw_name = row.get("name")
        if not isinstance(raw_name, str) or not raw_name.startswith("enchron."):
            continue
        if "count" in row and ("totalMs" in row or "total_ms" in row):
            cnt = int(row.get("count") or 0)
            if cnt <= 0:
                continue
            tot = float(row.get("totalMs", row.get("total_ms", 0.0)) or 0.0)
            mn = float(row.get("minMs", row.get("min_ms", 0.0)) or 0.0)
            avg = float(row.get("avgMs", row.get("avg_ms", tot / cnt)) or 0.0)
            p50 = float(row.get("p50Ms", row.get("p50_ms", avg)) or 0.0)
            p95 = float(row.get("p95Ms", row.get("p95_ms", avg)) or 0.0)
            mx = float(row.get("maxMs", row.get("max_ms", p95)) or 0.0)
            pre_aggregated.append(
                {
                    "name": raw_name,
                    "count": cnt,
                    "totalMs": round(tot, 3),
                    "minMs": round(mn, 3),
                    "avgMs": round(avg, 3),
                    "p50Ms": round(p50, 3),
                    "p95Ms": round(p95, 3),
                    "maxMs": round(mx, 3),
                }
            )
            continue
        if row.get("dur_ms") is not None:
            dur_ms = float(row["dur_ms"])
        elif row.get("dur_ns") is not None:
            dur_ms = float(row["dur_ns"]) / 1_000_000.0
        elif row.get("dur") is not None:
            dur_ms = float(row["dur"]) / 1_000_000.0
        else:
            continue
        if dur_ms < 0.0:
            continue
        grouped_ms.setdefault(raw_name, []).append(dur_ms)

    results = list(pre_aggregated)
    for name, vals in grouped_ms.items():
        ordered = sorted(vals)
        cnt = len(ordered)
        total_ms = sum(ordered)
        results.append(
            {
                "name": name,
                "count": cnt,
                "totalMs": round(total_ms, 3),
                "minMs": round(ordered[0], 3),
                "avgMs": round(total_ms / cnt, 3),
                "p50Ms": round(percentile_linear(ordered, 0.50), 3),
                "p95Ms": round(percentile_linear(ordered, 0.95), 3),
                "maxMs": round(ordered[-1], 3),
            }
        )
    results.sort(key=lambda item: (-float(item["totalMs"]), str(item["name"])))
    return results


def _sql_quote(raw: str) -> str:
    return raw.replace("'", "''")


def _enchron_slices_sql() -> str:
    return (
        "SELECT s.name AS name, s.dur AS dur_ns "
        "FROM slice s "
        "WHERE s.name LIKE 'enchron.%' AND s.dur >= 0 "
        "ORDER BY s.name ASC, s.ts ASC;"
    )


def _main_thread_running_sql(pkg: str) -> str:
    q_pkg = _sql_quote(pkg)
    return (
        "WITH main_threads AS ("
        f" SELECT t.utid FROM thread t JOIN process p ON t.upid = p.upid"
        f" WHERE p.name = '{q_pkg}' AND (t.is_main_thread = 1 OR t.tid = p.pid OR t.name = p.name OR t.name = 'main')"
        "), main_tracks AS ("
        " SELECT tt.id AS track_id, tt.utid FROM thread_track tt"
        " JOIN main_threads mt ON tt.utid = mt.utid"
        "), main_running AS ("
        " SELECT ts.utid, ts.ts, ts.dur FROM thread_state ts"
        " JOIN main_threads mt ON ts.utid = mt.utid"
        " WHERE ts.state = 'Running' AND ts.dur > 0"
        "), top_slices AS ("
        " SELECT s.id, s.name, s.ts, s.dur, s.ts + s.dur AS end_ts, mtk.utid, s.track_id"
        " FROM slice s JOIN main_tracks mtk ON s.track_id = mtk.track_id"
        " WHERE s.depth = 0 AND s.dur > 0"
        "), birth_markers AS ("
        " SELECT s.track_id, s.ts FROM slice s JOIN main_tracks mtk ON s.track_id = mtk.track_id"
        " WHERE s.name GLOB '*relayoutWindow#first=true*'"
        " OR s.name GLOB '*Start draw after previous draw not visible*'"
        " OR s.name GLOB '*activityStart*'"
        " OR s.name GLOB '*performCreate*'"
        "), birth_tops AS ("
        " SELECT DISTINCT tsl.id FROM top_slices tsl"
        " JOIN birth_markers bm ON bm.track_id = tsl.track_id AND bm.ts >= tsl.ts AND bm.ts < tsl.end_ts"
        "), first_visible_per_utid AS ("
        " SELECT tsl.utid, COALESCE("
        " MIN(CASE WHEN bt.id IS NOT NULL THEN tsl.end_ts END),"
        " MIN(CASE WHEN tsl.name GLOB 'Choreographer#doFrame*' THEN tsl.end_ts END)"
        " ) AS first_end_ts"
        " FROM top_slices tsl LEFT JOIN birth_tops bt ON bt.id = tsl.id"
        " GROUP BY tsl.utid"
        "), spatial_engine_hooks AS ("
        " SELECT s.id, s.track_id, s.ts, s.ts + s.dur AS end_ts, mtk.utid"
        " FROM slice s JOIN main_tracks mtk ON s.track_id = mtk.track_id"
        " WHERE s.depth >= 1 AND s.dur > 0 AND ("
        " s.name = 'Choreographer#beginSpatialFrame'"
        " OR s.name = 'Choreographer#endSpatialFrame'"
        " OR (s.name = '3d_ec' AND NOT EXISTS ("
        " SELECT 1 FROM slice p WHERE p.track_id = s.track_id AND p.ts <= s.ts AND p.ts + p.dur >= s.ts + s.dur"
        " AND (p.name = 'Choreographer#beginSpatialFrame' OR p.name = 'Choreographer#endSpatialFrame')"
        " ))"
        " )"
        "), seh_running AS ("
        " SELECT seh.id, seh.track_id, seh.ts, seh.end_ts,"
        " COALESCE(SUM(MAX(0, MIN(mr.ts + mr.dur, seh.end_ts) - MAX(mr.ts, seh.ts))), 0) AS engine_hook_ns"
        " FROM spatial_engine_hooks seh LEFT JOIN main_running mr"
        " ON mr.utid = seh.utid AND mr.ts < seh.end_ts AND mr.ts + mr.dur > seh.ts"
        " GROUP BY seh.id, seh.track_id, seh.ts, seh.end_ts"
        "), slice_running AS ("
        " SELECT tsl.id, tsl.utid, tsl.track_id, tsl.ts, tsl.end_ts, tsl.name, tsl.dur AS slice_dur_ns,"
        " COALESCE(SUM(MAX(0, MIN(mr.ts + mr.dur, tsl.end_ts) - MAX(mr.ts, tsl.ts))), 0) AS running_ns"
        " FROM top_slices tsl LEFT JOIN main_running mr"
        " ON mr.utid = tsl.utid AND mr.ts < tsl.end_ts AND mr.ts + mr.dur > tsl.ts"
        " GROUP BY tsl.id, tsl.utid, tsl.track_id, tsl.ts, tsl.end_ts, tsl.name, tsl.dur"
        "), hook_running AS ("
        " SELECT sr.id,"
        " COALESCE(SUM(sehr.engine_hook_ns), 0) AS engine_hook_ns"
        " FROM slice_running sr"
        " JOIN seh_running sehr ON sehr.track_id = sr.track_id AND sehr.ts >= sr.ts AND sehr.end_ts <= sr.end_ts"
        " GROUP BY sr.id"
        "), app_slice_running AS ("
        " SELECT sr.id, sr.utid, sr.ts, sr.end_ts, sr.name, sr.slice_dur_ns, sr.running_ns,"
        " MAX(0, sr.running_ns - COALESCE(hr.engine_hook_ns, 0)) AS app_running_ns"
        " FROM slice_running sr LEFT JOIN hook_running hr ON hr.id = sr.id"
        "), best_slice AS ("
        " SELECT name, slice_dur_ns, running_ns FROM slice_running"
        " ORDER BY running_ns DESC, slice_dur_ns DESC LIMIT 1"
        "), ordered_top AS ("
        " SELECT app_running_ns AS running_ns, ROW_NUMBER() OVER (ORDER BY app_running_ns ASC) AS rn, COUNT(*) OVER () AS cnt"
        " FROM app_slice_running"
        "), p95_top AS ("
        " SELECT running_ns AS p95_running_ns FROM ordered_top"
        " WHERE rn = MAX(1, CAST((cnt * 95 + 99) / 100 AS INT)) LIMIT 1"
        "), post_first_top AS ("
        " SELECT COALESCE(MAX(asr.app_running_ns), 0) AS post_first_max_running_ns"
        " FROM app_slice_running asr"
        " JOIN first_visible_per_utid fv ON fv.utid = asr.utid"
        " LEFT JOIN birth_tops bt ON bt.id = asr.id"
        " WHERE fv.first_end_ts IS NOT NULL AND asr.ts >= fv.first_end_ts AND bt.id IS NULL"
        " AND NOT (asr.name = 'checkForSemanticsChanges' AND asr.ts <= fv.first_end_ts + 250000000)"
        "), enchron_main_slices AS ("
        " SELECT s.id, s.ts, s.ts + s.dur AS end_ts, mtk.utid"
        " FROM slice s JOIN main_tracks mtk ON s.track_id = mtk.track_id"
        " WHERE s.name GLOB 'enchron.*' AND s.dur > 0"
        "), enchron_main_running AS ("
        " SELECT ems.id,"
        " COALESCE(SUM(MAX(0, MIN(mr.ts + mr.dur, ems.end_ts) - MAX(mr.ts, ems.ts))), 0) AS running_ns"
        " FROM enchron_main_slices ems LEFT JOIN main_running mr"
        " ON mr.utid = ems.utid AND mr.ts < ems.end_ts AND mr.ts + mr.dur > ems.ts"
        " GROUP BY ems.id"
        "), max_enchron_main AS ("
        " SELECT COALESCE(MAX(running_ns), 0) AS max_enchron_running_ns FROM enchron_main_running"
        "), quantum_stats AS ("
        " SELECT COALESCE(MAX(dur), 0) AS max_quantum_ns,"
        " COALESCE(SUM(dur), 0) AS total_running_ns,"
        " COUNT(*) AS quantum_count FROM main_running"
        ") SELECT"
        " qs.max_quantum_ns / 1e6 AS max_quantum_ms,"
        " qs.total_running_ns / 1e6 AS total_running_ms,"
        " qs.quantum_count AS quantum_count,"
        " COALESCE(bs.running_ns, 0) / 1e6 AS max_top_slice_running_ms,"
        " MAX(COALESCE(bs.running_ns, 0), qs.max_quantum_ns) / 1e6 AS max_slice_running_ms,"
        " COALESCE(bs.slice_dur_ns, qs.max_quantum_ns) / 1e6 AS max_slice_dur_ms,"
        " bs.name AS max_slice_name,"
        " pt.p95_running_ns / 1e6 AS p95_top_slice_running_ms,"
        " pft.post_first_max_running_ns / 1e6 AS post_first_max_running_ms,"
        " mem.max_enchron_running_ns / 1e6 AS max_enchron_main_running_ms"
        " FROM quantum_stats qs"
        " LEFT JOIN best_slice bs ON 1 = 1"
        " LEFT JOIN p95_top pt ON 1 = 1"
        " LEFT JOIN post_first_top pft ON 1 = 1"
        " LEFT JOIN max_enchron_main mem ON 1 = 1;"
    )


def _critical_lock_wait_sql(pkg: str) -> str:
    q_pkg = _sql_quote(pkg)
    return (
        "WITH app_threads AS ("
        f" SELECT t.utid, t.is_main_thread, t.tid, p.pid FROM thread t"
        f" JOIN process p ON t.upid = p.upid WHERE p.name = '{q_pkg}'"
        "), enchron_roots AS ("
        " SELECT s.id, s.ts, s.dur, s.ts + s.dur AS end_ts, tt.utid"
        " FROM slice s JOIN thread_track tt ON s.track_id = tt.id"
        " JOIN app_threads at ON tt.utid = at.utid"
        " WHERE s.name LIKE 'enchron.%' AND s.dur > 0"
        "), fallback_roots AS ("
        " SELECT s.id, s.ts, s.dur, s.ts + s.dur AS end_ts, tt.utid"
        " FROM slice s JOIN thread_track tt ON s.track_id = tt.id"
        " JOIN app_threads at ON tt.utid = at.utid"
        " WHERE (at.is_main_thread = 1 OR at.tid = at.pid) AND s.depth = 0 AND s.dur > 0"
        " AND NOT EXISTS (SELECT 1 FROM enchron_roots)"
        "), critical_slices AS ("
        " SELECT id, ts, dur, end_ts, utid FROM enchron_roots"
        " UNION ALL SELECT id, ts, dur, end_ts, utid FROM fallback_roots"
        "), contention_slices AS ("
        " SELECT COALESCE(SUM(MAX(0, MIN(cs.end_ts, ls.ts + ls.dur) - MAX(cs.ts, ls.ts))), 0) AS contention_ns"
        " FROM critical_slices cs JOIN thread_track tt ON tt.utid = cs.utid"
        " JOIN slice ls ON ls.track_id = tt.id AND ls.dur > 0"
        " AND ls.ts < cs.end_ts AND ls.ts + ls.dur > cs.ts"
        " AND (ls.name LIKE 'monitor contention%' OR ls.name LIKE 'Lock contention%' OR ls.name LIKE 'futex%')"
        "), kernel_lock_wait AS ("
        " SELECT COALESCE(SUM(MAX(0, MIN(cs.end_ts, ts.ts + ts.dur) - MAX(cs.ts, ts.ts))), 0) AS kernel_lock_ns"
        " FROM critical_slices cs JOIN thread_state ts ON ts.utid = cs.utid"
        " AND ts.dur > 0 AND ts.ts < cs.end_ts AND ts.ts + ts.dur > cs.ts"
        " AND ((ts.state = 'D' AND COALESCE(ts.io_wait, 0) = 0)"
        " OR ts.blocked_function GLOB '*futex*' OR ts.blocked_function GLOB '*mutex*'"
        " OR ts.blocked_function GLOB '*rwsem*')"
        "), critical_totals AS ("
        " SELECT COALESCE(SUM(dur), 0) AS critical_ns, COUNT(*) AS critical_count FROM critical_slices"
        ") SELECT"
        " ct.critical_ns / 1e6 AS critical_total_ms,"
        " ct.critical_count AS critical_slice_count,"
        " csl.contention_ns / 1e6 AS contention_slice_ms,"
        " klw.kernel_lock_ns / 1e6 AS kernel_lock_ms,"
        " MAX(csl.contention_ns, klw.kernel_lock_ns) / 1e6 AS lock_wait_ms,"
        " CASE WHEN ct.critical_ns > 0"
        " THEN ROUND(CAST(MAX(csl.contention_ns, klw.kernel_lock_ns) AS DOUBLE) / ct.critical_ns, 6)"
        " ELSE 0.0 END AS lock_wait_share"
        " FROM critical_totals ct CROSS JOIN contention_slices csl CROSS JOIN kernel_lock_wait klw;"
    )


def _parse_main_thread_running(rows: Sequence[dict[str, Any]]) -> dict[str, Any]:
    row = rows[0] if rows and isinstance(rows[0], dict) else {}
    max_q = round(float(row.get("max_quantum_ms") or 0.0), 3)
    max_top = round(float(row.get("max_top_slice_running_ms") or 0.0), 3)
    raw_max_slice = row.get("max_slice_running_ms")
    max_single = round(float(raw_max_slice if raw_max_slice is not None else max(max_top, max_q)), 3)
    raw_p95 = row.get("p95_top_slice_running_ms")
    p95_top = round(float(raw_p95), 3) if raw_p95 is not None else None
    raw_post_first = row.get("post_first_max_running_ms")
    post_first_top = round(float(raw_post_first), 3) if raw_post_first is not None else None
    raw_enchron_main = row.get("max_enchron_main_running_ms")
    max_enchron_main = round(float(raw_enchron_main), 3) if raw_enchron_main is not None else None
    max_dur = round(float(row.get("max_slice_dur_ms") or max_single), 3)
    total_run = round(float(row.get("total_running_ms") or 0.0), 3)
    q_cnt = int(row.get("quantum_count") or 0)
    slice_name = row.get("max_slice_name")
    return {
        "maxSingleSliceRunningMs": max_single,
        "p95TopSliceRunningMs": p95_top,
        "postFirstMaxSliceRunningMs": post_first_top,
        "maxEnchronMainSliceRunningMs": max_enchron_main,
        "maxTopSliceRunningMs": max_top,
        "maxSingleSliceDurMs": max_dur,
        "maxSingleSliceName": str(slice_name) if isinstance(slice_name, str) and slice_name else None,
        "maxQuantumRunningMs": max_q,
        "totalRunningMs": total_run,
        "quantumCount": q_cnt,
    }


def _parse_lock_wait(rows: Sequence[dict[str, Any]]) -> dict[str, Any]:
    row = rows[0] if rows and isinstance(rows[0], dict) else {}
    crit_total = round(float(row.get("critical_total_ms") or 0.0), 3)
    crit_cnt = int(row.get("critical_slice_count") or 0)
    cont_ms = round(float(row.get("contention_slice_ms") or 0.0), 3)
    kern_ms = round(float(row.get("kernel_lock_ms") or 0.0), 3)
    wait_ms = round(float(row.get("lock_wait_ms") if row.get("lock_wait_ms") is not None else max(cont_ms, kern_ms)), 3)
    if row.get("lock_wait_share") is not None:
        share = round(float(row["lock_wait_share"]), 6)
    elif crit_total > 0.0:
        share = round(min(1.0, wait_ms / crit_total), 6)
    else:
        share = 0.0
    return {
        "criticalTotalMs": crit_total,
        "criticalSliceCount": crit_cnt,
        "contentionSliceMs": cont_ms,
        "kernelLockMs": kern_ms,
        "lockWaitMs": wait_ms,
        "criticalLockWaitShare": share,
    }


def _query_perfetto_sql(
    session_id: str | None,
    trace_path: Path,
    sql: str,
    env: dict[str, str],
    timeout_seconds: float = 30.0,
) -> tuple[list[dict[str, Any]], str]:
    if session_id:
        try:
            q_proc: subprocess.CompletedProcess[str] | None = _run(
                ["pico-cli", "perf", "trace", "query", "--session", session_id, "--sql", sql],
                timeout_seconds=timeout_seconds,
                env=env,
            )
        except subprocess.TimeoutExpired:
            q_proc = None
        if q_proc is not None and q_proc.returncode == 0:
            parsed = _parse_json_stdout(q_proc.stdout)
            if isinstance(parsed, dict) and parsed.get("success") is not False:
                data = parsed.get("data")
                rows = data.get("rows") if isinstance(data, dict) else parsed.get("rows")
                if isinstance(rows, list):
                    return [r for r in rows if isinstance(r, dict)], "pico-cli"
    try:
        tps_proc = _run(
            ["trace_processor_shell", "-Q", sql, str(trace_path)],
            timeout_seconds=max(timeout_seconds, 60.0),
            env=env,
        )
    except subprocess.TimeoutExpired as exc:
        raise _PerfQueryError(f"trace_processor_shell query timed out: {exc}") from exc
    if tps_proc.returncode != 0:
        raise _PerfQueryError(
            f"trace_processor_shell query failed (rc={tps_proc.returncode}): "
            f"{tps_proc.stderr.strip() or tps_proc.stdout.strip()[:300]}"
        )
    return parse_trace_processor_csv(tps_proc.stdout), "trace_processor_shell"


def _resolve_pbtx_arg(raw_pbtx: Any) -> str:
    if raw_pbtx:
        s = str(raw_pbtx).strip()
        if s == "default":
            return s
        cand = Path(s)
        if not cand.is_absolute():
            cand = REPOSITORY_ROOT / cand
        return str(cand)
    if DEFAULT_PERF_PBTX.is_file():
        return str(DEFAULT_PERF_PBTX)
    return "default"


def _resolve_perf_output_path(arguments: dict[str, Any], prefix: str, suffix: str) -> Path:
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    metric_key = re.sub(r"[^A-Za-z0-9_.-]+", "-", str(arguments.get("metricKey") or "")).strip("-")
    stem = f"{prefix}-{metric_key}-{stamp}" if metric_key else f"{prefix}-{stamp}"
    if arguments.get("outputPath"):
        out = Path(str(arguments["outputPath"]))
        if not out.is_absolute():
            out = REPOSITORY_ROOT / out
    elif arguments.get("outputDir"):
        base = Path(str(arguments["outputDir"]))
        if not base.is_absolute():
            base = REPOSITORY_ROOT / base
        out = base / f"{stem}{suffix}"
    else:
        out = REPOSITORY_ROOT / "TestEvidence/perf" / f"{stem}{suffix}"
    out.parent.mkdir(parents=True, exist_ok=True)
    return out


def _empty_resource_snapshot(pkg: str) -> dict[str, Any]:
    return {
        "action": "resource-snapshot",
        "source": "resource-snapshot",
        "package": pkg,
        "pid": None,
        "totalPssMb": None,
        "nativeHeapMb": None,
        "dalvikHeapMb": None,
        "graphicsMb": None,
        "fdCount": 0,
        "threadCount": 0,
        "containerIndexBytes": 0,
        "activeVideoDecoders": None,
        "activeSurfaces": None,
        "inflightSeekGeneration": None,
        "probeReachable": False,
    }


def analyze_perf_trace_file(
    serial: str | None,
    trace_path: Path,
    *,
    pkg: str = DEBUG_PACKAGE,
    nominal_fps: int = 90,
    spatial_diagnose: bool = False,
    pbtx_arg: str = "",
    seconds: int = 0,
    action_name: str = "analyze",
    env: dict[str, str] | None = None,
) -> dict[str, Any]:
    resolved_env = env or toolchain_env()
    trace_file = Path(trace_path)
    if not trace_file.is_file() or trace_file.stat().st_size == 0:
        err = f"trace file missing or empty: {trace_file}"
        return {
            "ok": False,
            "error": err,
            "tracePath": str(trace_file),
        }

    load_proc = _run(
        [
            "pico-cli", "perf", "trace", "load",
            "--spatial-diagnose", "true" if spatial_diagnose else "false",
            str(trace_file),
        ],
        timeout_seconds=60.0,
        env=resolved_env,
    )
    parsed_sid = extract_trace_session_id(load_proc.stdout)
    session_id = parsed_sid if load_proc.returncode == 0 else None
    if load_proc.returncode != 0 and parsed_sid:
        _run(["pico-cli", "perf", "session", "close", parsed_sid], timeout_seconds=15.0, env=resolved_env)

    app_overview: dict[str, Any] | None = None
    app_busy_runnings: dict[str, Any] | None = None
    spatial_overview: dict[str, Any] | None = None
    query_backend = "pico-cli" if session_id else "trace_processor_shell"
    session_closed = False

    try:
        try:
            if session_id:
                ov_proc = _run(
                    [
                        "pico-cli", "perf", "trace", "analysis", "frame.appOverview",
                        "--session", session_id,
                        "--package", pkg,
                        "--fps", str(nominal_fps),
                    ],
                    timeout_seconds=30.0,
                    env=resolved_env,
                )
                if ov_proc.returncode == 0:
                    app_overview = _parse_json_stdout(ov_proc.stdout)

                busy_proc = _run(
                    [
                        "pico-cli", "perf", "trace", "analysis", "frame.appBusyRunnings",
                        "--session", session_id,
                        "--package", pkg,
                        "--fps", str(nominal_fps),
                    ],
                    timeout_seconds=30.0,
                    env=resolved_env,
                )
                if busy_proc.returncode == 0:
                    app_busy_runnings = _parse_json_stdout(busy_proc.stdout)

                sp_proc = _run(
                    [
                        "pico-cli", "perf", "trace", "analysis", "frame.spatialOverview",
                        "--session", session_id,
                    ],
                    timeout_seconds=30.0,
                    env=resolved_env,
                )
                if sp_proc.returncode == 0:
                    spatial_overview = _parse_json_stdout(sp_proc.stdout)

            slice_rows, b1 = _query_perfetto_sql(session_id, trace_file, _enchron_slices_sql(), resolved_env)
            main_rows, b2 = _query_perfetto_sql(session_id, trace_file, _main_thread_running_sql(pkg), resolved_env)
            lock_rows, b3 = _query_perfetto_sql(session_id, trace_file, _critical_lock_wait_sql(pkg), resolved_env)
            if "trace_processor_shell" in (b1, b2, b3):
                query_backend = "trace_processor_shell"
        finally:
            if session_id:
                close_proc = _run(
                    ["pico-cli", "perf", "session", "close", session_id],
                    timeout_seconds=15.0,
                    env=resolved_env,
                )
                session_closed = close_proc.returncode == 0
    except _PerfQueryError as exc:
        return {
            "ok": False,
            "error": str(exc),
            "tracePath": str(trace_file),
        }

    enchron_slices = aggregate_enchron_slices(slice_rows)
    main_running = _parse_main_thread_running(main_rows)
    lock_wait = _parse_lock_wait(lock_rows)
    resource_snap = (
        _collect_resource_snapshot(serial, pkg, resolved_env)
        if serial
        else _empty_resource_snapshot(pkg)
    )

    return {
        "ok": True,
        "action": action_name,
        "source": "perfetto",
        "package": pkg,
        "seconds": seconds,
        "nominalFps": nominal_fps,
        "pbtxPath": pbtx_arg,
        "tracePath": str(trace_file),
        "traceBytes": trace_file.stat().st_size,
        "queryBackend": query_backend,
        "sessionClosed": session_closed,
        "appOverview": app_overview,
        "appBusyRunnings": app_busy_runnings,
        "spatialOverview": spatial_overview,
        "enchronSlices": enchron_slices,
        "enchronSlicesByName": {item["name"]: item for item in enchron_slices},
        "topLimiterSlice": enchron_slices[0]["name"] if enchron_slices else None,
        "mainThreadRunning": main_running,
        "maxMainThreadRunningMs": main_running["maxSingleSliceRunningMs"],
        "p95MainThreadRunningMs": main_running["p95TopSliceRunningMs"],
        "postFirstMainThreadRunningMs": main_running["postFirstMaxSliceRunningMs"],
        "maxEnchronMainThreadRunningMs": main_running["maxEnchronMainSliceRunningMs"],
        "lockWait": lock_wait,
        "criticalLockWaitShare": lock_wait["criticalLockWaitShare"],
        "resourceSnapshot": resource_snap,
        "totalPssMb": resource_snap["totalPssMb"],
        "frameIntervalsMs": [],
        "sampleCount": 0,
    }


@contextlib.contextmanager
def record_perf_trace_around(
    serial: str,
    arguments: dict[str, Any],
    env: dict[str, str] | None = None,
) -> Iterator[dict[str, Any]]:
    resolved_env = env or toolchain_env()
    pkg = str(arguments.get("package") or DEBUG_PACKAGE)
    seconds = max(1, int(arguments.get("seconds", 5)))
    nominal_fps = int(round(float(arguments.get("nominalFps", 90))))
    spatial_diagnose = bool(arguments.get("spatialDiagnose", False))
    pbtx_arg = _resolve_pbtx_arg(arguments.get("pbtx"))
    trace_path = _resolve_perf_output_path(arguments, "trace", ".perfetto-trace")

    cmd = [
        "pico-cli", "perf", "trace", "record",
        "--device", serial,
        "--package", pkg,
        "--pbtx", pbtx_arg,
        "-t", str(seconds),
        "-o", str(trace_path),
    ]
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        env=resolved_env,
    )
    box: dict[str, Any] = {
        "serial": serial,
        "package": pkg,
        "seconds": seconds,
        "nominalFps": nominal_fps,
        "pbtxPath": pbtx_arg,
        "tracePath": str(trace_path),
        "ok": False,
        "returncode": None,
        "analysis": None,
    }
    body_failed = False
    try:
        yield box
    except BaseException:
        body_failed = True
        if proc.poll() is None:
            with contextlib.suppress(OSError):
                proc.terminate()
            try:
                proc.communicate(timeout=5.0)
            except subprocess.TimeoutExpired:
                with contextlib.suppress(OSError):
                    proc.kill()
                with contextlib.suppress(Exception):
                    proc.communicate(timeout=2.0)
        raise
    finally:
        if not body_failed:
            wait_timeout = max(float(arguments.get("timeoutSeconds") or 0.0), seconds + 35.0)
            timed_out = False
            stdout_str = ""
            stderr_str = ""
            try:
                out_data, err_data = proc.communicate(timeout=wait_timeout)
                stdout_str = out_data or ""
                stderr_str = err_data or ""
            except subprocess.TimeoutExpired:
                timed_out = True
                with contextlib.suppress(OSError):
                    proc.kill()
                with contextlib.suppress(Exception):
                    out_data, err_data = proc.communicate(timeout=5.0)
                    stdout_str = out_data or ""
                    stderr_str = err_data or ""
            rc = -1 if timed_out else int(proc.returncode if proc.returncode is not None else -1)
            box["returncode"] = rc
            if not timed_out and rc == 0 and trace_path.is_file() and trace_path.stat().st_size > 0:
                analysis = analyze_perf_trace_file(
                    serial,
                    trace_path,
                    pkg=pkg,
                    nominal_fps=nominal_fps,
                    spatial_diagnose=spatial_diagnose,
                    pbtx_arg=pbtx_arg,
                    seconds=seconds,
                    action_name="record",
                    env=resolved_env,
                )
                box["analysis"] = analysis
                box["ok"] = bool(analysis.get("ok"))
                if not box["ok"] and analysis.get("error"):
                    box["error"] = str(analysis["error"])
            else:
                reason = (
                    f"timed out after {wait_timeout:.1f}s"
                    if timed_out
                    else (stderr_str.strip() or stdout_str.strip())[:300]
                )
                err_msg = f"pico-cli perf trace record failed (rc={rc}): {reason}"
                box["error"] = err_msg
                box["ok"] = False
                box["analysis"] = {
                    "ok": False,
                    "error": err_msg,
                    "tracePath": str(trace_path),
                }


def _run_perf_trace_record(
    serial: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    env: dict[str, str],
    *,
    spatial_diagnose_default: bool = False,
) -> dict[str, Any]:
    pkg = str(arguments.get("package") or DEBUG_PACKAGE)
    seconds = max(1, int(arguments.get("seconds", 5)))
    nominal_fps = int(round(float(arguments.get("nominalFps", 90))))
    spatial_diagnose = bool(
        arguments["spatialDiagnose"]
        if "spatialDiagnose" in arguments and arguments["spatialDiagnose"] is not None
        else spatial_diagnose_default
    )
    pbtx_arg = _resolve_pbtx_arg(arguments.get("pbtx"))
    trace_path = _resolve_perf_output_path(arguments, "trace", ".perfetto-trace")

    rec_proc = _run(
        [
            "pico-cli", "perf", "trace", "record",
            "--device", serial,
            "--package", pkg,
            "--pbtx", pbtx_arg,
            "-t", str(seconds),
            "-o", str(trace_path),
        ],
        timeout_seconds=max(timeout_seconds, seconds + 30.0),
        env=env,
    )
    if rec_proc.returncode != 0 or not trace_path.is_file() or trace_path.stat().st_size == 0:
        return attach_failure(
            "runner-crashed",
            f"pico-cli perf trace record failed (rc={rec_proc.returncode}): "
            f"{rec_proc.stderr.strip() or rec_proc.stdout.strip()[:300]}",
        )

    analyzed = analyze_perf_trace_file(
        serial,
        trace_path,
        pkg=pkg,
        nominal_fps=nominal_fps,
        spatial_diagnose=spatial_diagnose,
        pbtx_arg=pbtx_arg,
        seconds=seconds,
        action_name=str(arguments.get("action") or "record"),
        env=env,
    )
    if not analyzed.get("ok"):
        return attach_failure("runner-crashed", str(analyzed.get("error") or "trace analysis failed"))
    return ok_response(analyzed)


def _read_cpu_temp_c(serial: str, env: dict[str, str]) -> float | None:
    proc = _run(
        [
            "adb", "-s", serial, "shell",
            "dumpsys thermalservice 2>/dev/null; "
            "for z in /sys/class/thermal/thermal_zone*; do "
            "[ -r \"$z/type\" ] && [ -r \"$z/temp\" ] && "
            "printf '%s=%s\\n' \"$(cat \"$z/type\" 2>/dev/null)\" \"$(cat \"$z/temp\" 2>/dev/null)\"; "
            "done",
        ],
        timeout_seconds=10.0,
        env=env,
    )
    return parse_cpu_temp_c(proc.stdout if proc.returncode == 0 else "")


def _run_perf_trace_live(
    serial: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    env: dict[str, str],
) -> dict[str, Any]:
    pkg = str(arguments.get("package") or DEBUG_PACKAGE)
    seconds = max(1, int(arguments.get("seconds", 5)))
    _run(
        ["adb", "-s", serial, "shell", "setprop", "debug.sprt.fps.log", "1"],
        timeout_seconds=10.0,
        env=env,
    )
    report_path = _resolve_perf_output_path(arguments, "live", ".json")
    live_proc = _run(
        [
            "pico-cli", "perf", "live", "run",
            "--device", serial,
            "--package", pkg,
            "-t", str(seconds),
            "--save",
            "-o", str(report_path),
        ],
        timeout_seconds=max(timeout_seconds, seconds + 25.0),
        env=env,
    )
    live_doc: dict[str, Any] | None = None
    if report_path.is_file() and report_path.stat().st_size > 0:
        try:
            decoded = json.loads(report_path.read_text(encoding="utf-8"))
            if isinstance(decoded, dict):
                live_doc = decoded
        except json.JSONDecodeError:
            live_doc = None
    if live_doc is None:
        live_doc = _parse_json_stdout(live_proc.stdout)
    if live_proc.returncode != 0 or not isinstance(live_doc, dict):
        return attach_failure(
            "runner-crashed",
            f"pico-cli perf live run failed (rc={live_proc.returncode}): "
            f"{live_proc.stderr.strip() or live_proc.stdout.strip()[:300]}",
        )

    raw_summary = live_doc.get("summary")
    summary_src = dict(raw_summary) if isinstance(raw_summary, dict) else {}
    intervals_ms: list[float] = []
    raw_series = live_doc.get("rawData") or live_doc.get("rawTimeseries") or []
    if isinstance(raw_series, list):
        for sample in raw_series:
            if not isinstance(sample, dict):
                continue
            fps_val = sample.get("appFps") or sample.get("sysFps")
            if isinstance(fps_val, (int, float)) and fps_val > 0:
                intervals_ms.append(round(1000.0 / float(fps_val), 3))

    mem_proc = _run(
        ["adb", "-s", serial, "shell", "dumpsys", "meminfo", pkg],
        timeout_seconds=15.0,
        env=env,
    )
    mem = parse_meminfo_snapshot(mem_proc.stdout if mem_proc.returncode == 0 else "")
    mem_pss = summary_src["memPss"] if "memPss" in summary_src else mem["totalPssMb"]
    cpu_temp = summary_src["cpuTemp"] if "cpuTemp" in summary_src else _read_cpu_temp_c(serial, env)

    structured_summary = {
        "sysFps": summary_src.get("sysFps"),
        "appFps": summary_src.get("appFps"),
        "appCpu": summary_src.get("appCpu"),
        "systemCpu": summary_src.get("systemCpu"),
        "gpuUsage": summary_src.get("gpuUsage"),
        "gpuFreq": summary_src.get("gpuFreq"),
        "cpuTemp": cpu_temp,
        "gpuTemp": summary_src.get("gpuTemp"),
        "memPss": mem_pss,
    }
    return ok_response(
        {
            "action": "live",
            "source": "pico-perf-live",
            "package": pkg,
            "seconds": seconds,
            "reportPath": str(report_path),
            "sysFps": structured_summary["sysFps"],
            "appFps": structured_summary["appFps"],
            "appCpu": structured_summary["appCpu"],
            "systemCpu": structured_summary["systemCpu"],
            "gpuUsage": structured_summary["gpuUsage"],
            "gpuFreq": structured_summary["gpuFreq"],
            "cpuTemp": structured_summary["cpuTemp"],
            "gpuTemp": structured_summary["gpuTemp"],
            "memPss": structured_summary["memPss"],
            "totalPssMb": mem["totalPssMb"] if mem["totalPssMb"] is not None else (mem_pss if isinstance(mem_pss, (int, float)) else None),
            "summary": structured_summary,
            "liveSummary": raw_summary,
            "diagnosis": live_doc.get("diagnosis"),
            "frameIntervalsMs": intervals_ms,
            "sampleCount": len(intervals_ms),
        }
    )


def _run_perf_trace_gfxinfo(
    serial: str,
    arguments: dict[str, Any],
    timeout_seconds: float,
    env: dict[str, str],
) -> dict[str, Any]:
    pkg = str(arguments.get("package") or DEBUG_PACKAGE)
    proc = _run(
        ["adb", "-s", serial, "shell", "dumpsys", "gfxinfo", pkg, "framestats"],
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
        _run(
            ["adb", "-s", serial, "shell", "setprop", "debug.sprt.fps.log", "1"],
            timeout_seconds=10.0,
            env=env,
        )
        with tempfile.TemporaryDirectory(prefix="pico-live-") as td:
            report_path = Path(td) / "live.json"
            live_proc = _run(
                [
                    "pico-cli", "perf", "live", "run",
                    "--device", serial,
                    "--package", pkg,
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
        ["adb", "-s", serial, "shell", "dumpsys", "meminfo", pkg],
        timeout_seconds=15.0,
        env=env,
    )
    mem = parse_meminfo_snapshot(mem_proc.stdout if mem_proc.returncode == 0 else "")
    return ok_response(
        {
            "source": perf_source,
            "frameIntervalsMs": intervals_ms,
            "sampleCount": len(intervals_ms),
            "totalPssMb": mem["totalPssMb"],
            "liveSummary": live_summary,
        }
    )


def probe_host_tools() -> dict[str, bool]:
    env = toolchain_env()
    path = env.get("PATH")
    return {
        "spatialCli": shutil.which("pico-cli", path=path) is not None,
        "deviceBridge": shutil.which("adb", path=path) is not None,
        "java": shutil.which("java", path=path) is not None,
        "traceProcessor": shutil.which("trace_processor_shell", path=path) is not None,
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
