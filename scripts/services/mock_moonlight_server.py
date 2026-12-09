#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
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


class MockMoonlightState:
    def __init__(self, https_port: int = 47984, paired: bool = False) -> None:
        self.https_port = https_port
        self.paired = paired
        self.recipe = "healthy"
        self.delay_ms = 0
        self.current_game = 0
        self.request_log: list[dict[str, Any]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0, paired: bool | None = None) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))
            if paired is not None:
                self.paired = bool(paired)

    def record(self, method: str, path: str, status: int) -> None:
        with self.lock:
            self.request_log.append({"method": method, "path": path, "status": status, "recipe": self.recipe})

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "recipe": self.recipe,
                "paired": self.paired,
                "httpsPort": self.https_port,
                "currentGame": self.current_game,
                "requestCount": len(self.request_log),
                "requests": list(self.request_log[-50:]),
            }


class MockMoonlightServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], state: MockMoonlightState) -> None:
        self.state = state
        super().__init__(server_address, MockMoonlightHandler)


class MockMoonlightHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: object) -> None:
        return

    def _state(self) -> MockMoonlightState:
        return self.server.state  # type: ignore[attr-defined]

    def _send_xml(self, code: int, xml_body: str) -> None:
        raw = xml_body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/xml; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _send_json(self, code: int, payload: Any) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        st = self._state()
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        if path == "/__control__/state":
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        if st.delay_ms > 0:
            time.sleep(st.delay_ms / 1000.0)
        if st.recipe == "offline":
            self._send_xml(HTTPStatus.SERVICE_UNAVAILABLE, '<root status_code="503" status_message="Host offline"/>')
            st.record("GET", path, 503)
            return
        if path == "/serverinfo":
            pair_int = 1 if st.paired else 0
            xml = (
                f'<root status_code="200">'
                f"<hostname>MockSunshineHost</hostname>"
                f"<uniqueid>MOCK-SUNSHINE-001</uniqueid>"
                f"<appversion>7.1.431.-1</appversion>"
                f"<GfeVersion>3.23.0.74</GfeVersion>"
                f"<mac>02:00:00:00:00:01</mac>"
                f"<HttpsPort>{st.https_port}</HttpsPort>"
                f"<PairStatus>{pair_int}</PairStatus>"
                f"<currentgame>{st.current_game}</currentgame>"
                f"<ServerCodecModeSupport>257</ServerCodecModeSupport>"
                f"</root>"
            )
            self._send_xml(HTTPStatus.OK, xml)
            st.record("GET", path, 200)
            return
        if path == "/pair":
            if st.recipe == "bad-pin":
                self._send_xml(HTTPStatus.OK, '<root status_code="200"><paired>0</paired></root>')
                st.record("GET", path, 200)
                return
            phrase = (qs.get("phrase") or [""])[0]
            if phrase == "pairchallenge":
                with st.lock:
                    st.paired = True
                self._send_xml(HTTPStatus.OK, '<root status_code="200"><paired>1</paired></root>')
                st.record("GET", path, 200)
                return
            self._send_xml(HTTPStatus.OK, '<root status_code="200"><paired>0</paired></root>')
            st.record("GET", path, 200)
            return
        if path == "/applist":
            xml = (
                '<root status_code="200">'
                "<App><ID>1</ID><AppTitle>Desktop</AppTitle><IsHdrSupported>1</IsHdrSupported></App>"
                "<App><ID>2</ID><AppTitle>Steam Big Picture</AppTitle><IsHdrSupported>0</IsHdrSupported></App>"
                "</root>"
            )
            self._send_xml(HTTPStatus.OK, xml)
            st.record("GET", path, 200)
            return
        if path in ("/launch", "/resume"):
            if st.recipe == "launch-fail":
                self._send_xml(
                    HTTPStatus.OK,
                    '<root status_code="500" status_message="Mock host launch rejected"><gamesession>0</gamesession></root>',
                )
                st.record("GET", path, 200)
                return
            app_id = int((qs.get("appid") or ["1"])[0])
            with st.lock:
                st.current_game = app_id
            self._send_xml(
                HTTPStatus.OK,
                '<root status_code="200"><gamesession>1</gamesession><sessionUrl0>rtsp://127.0.0.1:48010</sessionUrl0></root>',
            )
            st.record("GET", path, 200)
            return
        if path == "/cancel":
            with st.lock:
                st.current_game = 0
            self._send_xml(HTTPStatus.OK, '<root status_code="200"><cancel>1</cancel></root>')
            st.record("GET", path, 200)
            return
        self._send_xml(HTTPStatus.NOT_FOUND, '<root status_code="404" status_message="Not found"/>')
        st.record("GET", path, 404)

    def do_POST(self) -> None:
        st = self._state()
        path = urllib.parse.urlsplit(self.path).path
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length > 0 else b"{}"
        body = json.loads(raw.decode("utf-8")) if raw.strip() else {}
        if path == "/__control__/fault":
            st.set_recipe(
                str(body.get("recipe", "healthy")),
                int(body.get("delayMs", 0)),
                body.get("paired"),
            )
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "unknown-post"})


def _generate_self_signed_tls(cert_dir: Path) -> tuple[Path, Path]:
    cert_dir.mkdir(parents=True, exist_ok=True)
    cert = cert_dir / "moonlight.crt"
    key = cert_dir / "moonlight.key"
    subprocess.run(
        [
            "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", str(key), "-out", str(cert),
            "-days", "1", "-subj", "/CN=127.0.0.1",
        ],
        check=True,
        capture_output=True,
    )
    return cert, key


def start_mock_moonlight_server(
    host: str = "127.0.0.1",
    port: int = 0,
    https_port: int = 0,
    paired: bool = False,
) -> tuple[MockMoonlightServer, threading.Thread, MockMoonlightState]:
    state = MockMoonlightState(https_port=https_port or 47984, paired=paired)
    https_srv: MockMoonlightServer | None = None
    cert_dir: Path | None = None
    try:
        cert_dir = Path(tempfile.mkdtemp(prefix="enchron-mock-ml-tls-"))
        cert_path, key_path = _generate_self_signed_tls(cert_dir)
        https_srv = MockMoonlightServer((host, https_port), state)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
        ctx.verify_mode = ssl.CERT_NONE
        https_srv.socket = ctx.wrap_socket(https_srv.socket, server_side=True)
        state.https_port = int(https_srv.server_address[1])
        threading.Thread(target=https_srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
    except Exception:
        if https_srv is not None:
            try:
                https_srv.server_close()
            except Exception:
                pass
            https_srv = None
        if cert_dir is not None:
            shutil.rmtree(cert_dir, ignore_errors=True)
            cert_dir = None

    srv = MockMoonlightServer((host, port), state)
    srv.https_server = https_srv  # type: ignore[attr-defined]
    srv.tls_cert_dir = cert_dir  # type: ignore[attr-defined]
    thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
    thread.start()
    return srv, thread, state


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Controllable Mock Moonlight/Sunshine Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--paired", action="store_true")
    args = parser.parse_args(argv)
    srv, _, _ = start_mock_moonlight_server(host=args.host, port=args.port, paired=args.paired)
    print(json.dumps({"host": args.host, "port": srv.server_address[1]}), flush=True)
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
