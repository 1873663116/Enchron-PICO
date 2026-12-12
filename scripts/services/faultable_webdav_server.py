#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import html
import json
import os
import re
import shutil
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

RANGE_RE = re.compile(r"^bytes=(\d+)-(\d*)$")
STREAM_CHUNK_BYTES = 32768


def write_throttled_stream(
    wfile: Any,
    data: bytes,
    throttle_kbps: int,
    chunk_bytes: int = 32768,
) -> bool:
    if not data:
        return True
    stream_start = time.monotonic()
    bytes_sent = 0
    step = max(1, int(chunk_bytes))
    rate_bps = (throttle_kbps * 1000.0 / 8.0) if throttle_kbps > 0 else 0.0
    for offset in range(0, len(data), step):
        chunk = data[offset : offset + step]
        next_bytes_sent = bytes_sent + len(chunk)
        if rate_bps > 0.0:
            target_elapsed = next_bytes_sent / rate_bps
            actual_elapsed = time.monotonic() - stream_start
            if target_elapsed > actual_elapsed:
                time.sleep(target_elapsed - actual_elapsed)
        try:
            wfile.write(chunk)
            wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            return False
        bytes_sent = next_bytes_sent
    return True


class FaultState:
    def __init__(self, root: Path, username: str | None = None, password: str | None = None) -> None:
        self.root = root.resolve()
        self.username = username
        self.password = password
        self.recipe = "healthy"
        self.delay_ms = 0
        self.throttle_kbps = 0
        self.request_log: list[dict[str, object]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0, throttle_kbps: int = 0) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))
            self.throttle_kbps = max(0, int(throttle_kbps))

    def snapshot(self) -> dict[str, object]:
        with self.lock:
            return {
                "recipe": self.recipe,
                "delayMs": self.delay_ms,
                "throttleKbps": self.throttle_kbps,
                "requestCount": len(self.request_log),
                "requests": list(self.request_log[-50:]),
            }

    def record(self, method: str, path: str, status: int, extra: dict[str, object] | None = None) -> None:
        with self.lock:
            entry: dict[str, object] = {"method": method, "path": path, "status": status, "recipe": self.recipe}
            if extra:
                entry.update(extra)
            self.request_log.append(entry)


class FaultableWebDAVServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address: tuple[str, int], state: FaultState) -> None:
        self.state = state
        self.tls_cert_dir: Path | None = None
        self.tls_fingerprint_sha256: str = ""
        super().__init__(server_address, FaultableWebDAVHandler)

    def server_close(self) -> None:
        try:
            super().server_close()
        finally:
            if self.tls_cert_dir is not None:
                shutil.rmtree(self.tls_cert_dir, ignore_errors=True)
                self.tls_cert_dir = None


class FaultableWebDAVHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: object) -> None:
        return

    def _state(self) -> FaultState:
        assert isinstance(self.server, FaultableWebDAVServer)
        return self.server.state

    def _send_json(self, code: int, body: dict[str, object]) -> None:
        raw = (json.dumps(body, indent=2) + "\n").encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _check_auth(self) -> bool:
        st = self._state()
        if not st.username:
            return True
        header = self.headers.get("Authorization", "")
        if not header.startswith("Basic "):
            self._reject_auth()
            return False
        try:
            decoded = base64.b64decode(header[6:]).decode("utf-8")
        except Exception:
            self._reject_auth()
            return False
        expected = f"{st.username}:{st.password or ''}"
        if decoded != expected:
            self._reject_auth()
            return False
        return True

    def _reject_auth(self) -> None:
        raw = b"Unauthorized\n"
        self.send_response(HTTPStatus.UNAUTHORIZED)
        self.send_header("WWW-Authenticate", 'Basic realm="EnchronTestWebDAV"')
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)
        self._state().record(self.command, self.path, 401)

    def _resolve_target(self, raw_path: str) -> Path | None:
        parsed = urllib.parse.urlsplit(raw_path)
        rel = urllib.parse.unquote(parsed.path).lstrip("/")
        candidate = (self._state().root / rel).resolve()
        try:
            candidate.relative_to(self._state().root)
        except ValueError:
            return None
        return candidate

    def _apply_fault(self, method: str) -> bool:
        st = self._state()
        with st.lock:
            recipe = st.recipe
            delay_ms = st.delay_ms
        if delay_ms > 0:
            time.sleep(delay_ms / 1000.0)
        if recipe == "http-404":
            self.send_error(HTTPStatus.NOT_FOUND)
            st.record(method, self.path, 404)
            return True
        if recipe == "http-403":
            self.send_error(HTTPStatus.FORBIDDEN)
            st.record(method, self.path, 403)
            return True
        if recipe == "http-401":
            self._reject_auth()
            return True
        if recipe == "http-500":
            self.send_error(HTTPStatus.INTERNAL_SERVER_ERROR)
            st.record(method, self.path, 500)
            return True
        if recipe == "drop-connection":
            st.record(method, self.path, 0, {"dropped": True})
            self.close_connection = True
            return True
        return False

    def _handle_control(self) -> bool:
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path != "/__fault__":
            return False
        qs = urllib.parse.parse_qs(parsed.query)
        st = self._state()
        if "recipe" in qs or "delayMs" in qs or "throttleKbps" in qs:
            with st.lock:
                cur_recipe = st.recipe
                cur_delay = st.delay_ms
                cur_throttle = st.throttle_kbps
            if "recipe" in qs:
                new_recipe = qs["recipe"][0]
                new_delay = int(qs.get("delayMs", ["0"])[0])
                new_throttle = int(qs.get("throttleKbps", ["0"])[0])
            else:
                new_recipe = cur_recipe
                new_delay = int(qs["delayMs"][0]) if "delayMs" in qs else cur_delay
                new_throttle = int(qs["throttleKbps"][0]) if "throttleKbps" in qs else cur_throttle
            st.set_recipe(new_recipe, new_delay, new_throttle)
        self._send_json(200, st.snapshot())
        return True

    def do_OPTIONS(self) -> None:
        self.send_response(HTTPStatus.OK)
        self.send_header("DAV", "1, 2")
        self.send_header("Allow", "OPTIONS, PROPFIND, GET, HEAD")
        self.send_header("Content-Length", "0")
        self.end_headers()
        self._state().record("OPTIONS", self.path, 200)

    def _drain_request_body(self) -> None:
        raw_len = self.headers.get("Content-Length")
        if not raw_len:
            return
        try:
            length = int(raw_len)
        except ValueError:
            return
        if length > 0:
            self.rfile.read(length)

    def do_PROPFIND(self) -> None:
        self._drain_request_body()
        if not self._check_auth():
            return
        if self._apply_fault("PROPFIND"):
            return
        target = self._resolve_target(self.path)
        if target is None or not target.exists():
            self.send_error(HTTPStatus.NOT_FOUND)
            self._state().record("PROPFIND", self.path, 404)
            return
        parsed = urllib.parse.urlsplit(self.path)
        if target.is_dir() and not parsed.path.endswith("/"):
            self.send_error(HTTPStatus.NOT_FOUND, "Directory PROPFIND requires trailing slash")
            self._state().record("PROPFIND", self.path, 404, {"missingTrailingSlash": True})
            return

        depth = self.headers.get("Depth", "1")
        entries: list[Path] = [target]
        if target.is_dir() and depth != "0":
            entries.extend(sorted(target.iterdir(), key=lambda p: p.name))

        xml_parts = ['<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">']
        for item in entries:
            rel = item.relative_to(self._state().root).as_posix()
            href = "/" + urllib.parse.quote(rel) if rel != "." else "/"
            if item.is_dir() and not href.endswith("/"):
                href += "/"
            res_type = "<D:collection/>" if item.is_dir() else ""
            size_tag = "" if item.is_dir() else f"<D:getcontentlength>{item.stat().st_size}</D:getcontentlength>"
            xml_parts.append(
                f"<D:response><D:href>{html.escape(href)}</D:href>"
                f"<D:propstat><D:prop><D:displayname>{html.escape(item.name)}</D:displayname>"
                f"<D:resourcetype>{res_type}</D:resourcetype>{size_tag}</D:prop>"
                f"<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
            )
        xml_parts.append("</D:multistatus>")
        payload = "".join(xml_parts).encode("utf-8")
        self.send_response(207, "Multi-Status")
        self.send_header("Content-Type", "application/xml; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        self._state().record("PROPFIND", self.path, 207, {"entries": len(entries)})

    def do_HEAD(self) -> None:
        self._serve_file(head_only=True)

    def do_GET(self) -> None:
        if self._handle_control():
            return
        self._serve_file(head_only=False)

    def _serve_file(self, head_only: bool) -> None:
        if not self._check_auth():
            return
        if self._apply_fault("HEAD" if head_only else "GET"):
            return
        target = self._resolve_target(self.path)
        if target is None or not target.is_file():
            self.send_error(HTTPStatus.NOT_FOUND)
            self._state().record(self.command, self.path, 404)
            return
        total = target.stat().st_size
        range_hdr = self.headers.get("Range")
        start = 0
        end = total - 1 if total > 0 else 0
        status = HTTPStatus.OK
        if range_hdr:
            m = RANGE_RE.match(range_hdr.strip())
            if not m:
                self.send_error(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                return
            start = int(m.group(1))
            end = int(m.group(2)) if m.group(2) else (total - 1)
            if start >= total or end < start:
                self.send_error(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                return
            end = min(end, total - 1)
            status = HTTPStatus.PARTIAL_CONTENT
        length = (end - start + 1) if total > 0 else 0
        self.send_response(status)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(length))
        if status == HTTPStatus.PARTIAL_CONTENT:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
        self.end_headers()
        if not head_only and length > 0:
            st = self._state()
            with target.open("rb") as handle:
                handle.seek(start)
                data = handle.read(length)
            with st.lock:
                cur_recipe = st.recipe
                cur_throttle = st.throttle_kbps
            if cur_recipe == "drop-connection":
                self.close_connection = True
                return
            if cur_recipe == "corrupt-bytes":
                data = bytes((b ^ 0xFF) for b in data)
            if not write_throttled_stream(self.wfile, data, cur_throttle, STREAM_CHUNK_BYTES):
                self.close_connection = True
                return
        self._state().record(self.command, self.path, int(status), {"start": start, "length": length})


def generate_self_signed_cert(cert_dir: Path, cn: str = "127.0.0.1") -> tuple[Path, Path, str]:
    cert_dir.mkdir(parents=True, exist_ok=True)
    cert = cert_dir / "server.crt"
    key = cert_dir / "server.key"
    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(key), "-out", str(cert),
            "-days", "1", "-subj", f"/CN={cn}",
        ],
        check=True,
        capture_output=True,
    )
    fp = subprocess.check_output(
        ["openssl", "x509", "-in", str(cert), "-noout", "-fingerprint", "-sha256"],
        text=True,
    ).strip().split("=")[-1]
    return cert, key, fp


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="faultable_webdav_server")
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--username", default=None)
    parser.add_argument("--password", default=None)
    parser.add_argument("--tls", action="store_true")
    parser.add_argument("--state-file", type=Path, default=None)
    args = parser.parse_args(argv)

    state = FaultState(args.root, args.username, args.password)
    server = FaultableWebDAVServer((args.host, args.port), state)
    if args.tls:
        cert_dir = Path(tempfile.mkdtemp(prefix="pico-webdav-tls-"))
        server.tls_cert_dir = cert_dir
        try:
            cert, key, fingerprint = generate_self_signed_cert(cert_dir, args.host)
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(certfile=str(cert), keyfile=str(key))
            server.socket = ctx.wrap_socket(server.socket, server_side=True)
            server.tls_fingerprint_sha256 = fingerprint
        except Exception:
            server.server_close()
            raise

    port = server.server_address[1]
    info = {
        "scheme": "https" if args.tls else "http",
        "host": args.host,
        "port": port,
        "url": f"{'https' if args.tls else 'http'}://{args.host}:{port}/",
        "fingerprintSha256": server.tls_fingerprint_sha256,
        "pid": os.getpid(),
    }
    if args.state_file:
        args.state_file.parent.mkdir(parents=True, exist_ok=True)
        args.state_file.write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(info), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
