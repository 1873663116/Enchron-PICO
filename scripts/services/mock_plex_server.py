#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import json
import re
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

RANGE_RE = re.compile(r"^bytes=(\d+)-(\d*)$")

TINY_PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
)


class MockPlexState:
    def __init__(self, media_root: Path, token: str = "mock-plex-token-001") -> None:
        self.media_root = media_root.resolve()
        self.token = token
        self.recipe = "healthy"
        self.delay_ms = 0
        self.timeline_reports: list[dict[str, Any]] = []
        self.request_log: list[dict[str, Any]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))

    def record(self, method: str, path: str, status: int) -> None:
        with self.lock:
            self.request_log.append({"method": method, "path": path, "status": status, "recipe": self.recipe})

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "recipe": self.recipe,
                "delayMs": self.delay_ms,
                "requestCount": len(self.request_log),
                "timelineReports": list(self.timeline_reports[-20:]),
                "requests": list(self.request_log[-50:]),
            }

    def media_file(self) -> Path | None:
        if self.media_root.is_file():
            return self.media_root
        if self.media_root.is_dir():
            default_sample = self.media_root / "sample.mp4"
            if default_sample.is_file():
                return default_sample
            for ext in ("*.mp4", "*.mkv", "*.mov", "*.webm"):
                matches = sorted(self.media_root.glob(ext))
                if matches:
                    return matches[0]
        return None

    def metadata_items(self) -> list[dict[str, Any]]:
        mf = self.media_file()
        size = mf.stat().st_size if mf and mf.is_file() else 1024
        return [
            {
                "ratingKey": "101",
                "key": "/library/metadata/101",
                "type": "movie",
                "title": "Plex Sample Film",
                "summary": "Deterministic Plex movie fixture.",
                "year": 2025,
                "rating": 8.6,
                "duration": 30000,
                "viewOffset": 5000,
                "thumb": "/library/metadata/101/thumb",
                "art": "/library/metadata/101/art",
                "librarySectionID": "1",
                "Genre": [{"tag": "Sci-Fi"}],
                "Media": [
                    {
                        "id": 1001,
                        "duration": 30000,
                        "bitrate": 4000,
                        "width": 1920,
                        "height": 1080,
                        "videoCodec": "h264",
                        "audioCodec": "aac",
                        "container": "mp4",
                        "Part": [
                            {
                                "id": 2001,
                                "key": "/library/parts/2001/file.mp4",
                                "size": size,
                                "container": "mp4",
                                "Stream": [
                                    {"id": 1, "streamType": 1, "codec": "h264", "width": 1920, "height": 1080},
                                    {"id": 2, "streamType": 2, "codec": "aac", "language": "English", "channels": 2},
                                ],
                            }
                        ],
                    }
                ],
            },
            {
                "ratingKey": "201",
                "key": "/library/metadata/201/children",
                "type": "show",
                "title": "Plex Sample Show",
                "summary": "Deterministic Plex show fixture.",
                "year": 2025,
                "thumb": "/library/metadata/201/thumb",
                "librarySectionID": "2",
            },
        ]


class MockPlexServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], state: MockPlexState) -> None:
        self.state = state
        super().__init__(server_address, MockPlexHandler)


class MockPlexHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: object) -> None:
        return

    def _state(self) -> MockPlexState:
        return self.server.state  # type: ignore[attr-defined]

    def _send_json(self, code: int, payload: Any) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _check_token(self, qs: dict[str, list[str]]) -> bool:
        st = self._state()
        tok = self.headers.get("X-Plex-Token") or (qs.get("X-Plex-Token") or [None])[0]
        return tok == st.token

    def _apply_fault(self, path: str) -> bool:
        st = self._state()
        if st.delay_ms > 0:
            time.sleep(st.delay_ms / 1000.0)
        if st.recipe == "http-401":
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "mock-plex-401"})
            st.record(self.command, path, 401)
            return True
        if st.recipe == "http-500":
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "mock-plex-500"})
            st.record(self.command, path, 500)
            return True
        return False

    def do_GET(self) -> None:
        st = self._state()
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)
        if path == "/__control__/state":
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        if self._apply_fault(path):
            return
        if path.endswith("/thumb") or path.endswith("/art") or path.startswith("/photo/"):
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(TINY_PNG)))
            self.end_headers()
            self.wfile.write(TINY_PNG)
            st.record("GET", path, 200)
            return
        if path.startswith("/library/parts/"):
            self._serve_video(path)
            return
        if not self._check_token(qs):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
            st.record("GET", path, 401)
            return
        if path in ("/", ""):
            self._send_json(
                HTTPStatus.OK,
                {"MediaContainer": {"friendlyName": "Mock Plex", "machineIdentifier": "mock-plex-001", "version": "1.41.0"}},
            )
            st.record("GET", path, 200)
            return
        if path == "/library/sections":
            self._send_json(
                HTTPStatus.OK,
                {
                    "MediaContainer": {
                        "Directory": [
                            {"key": "1", "title": "Movies", "type": "movie"},
                            {"key": "2", "title": "TV Shows", "type": "show"},
                        ]
                    }
                },
            )
            st.record("GET", path, 200)
            return
        items = st.metadata_items()
        m_sec = re.match(r"^/library/sections/([^/]+)/all$", path)
        if m_sec:
            sec = m_sec.group(1)
            matched = [i for i in items if i.get("librarySectionID") == sec]
            self._send_json(HTTPStatus.OK, {"MediaContainer": {"Metadata": matched}})
            st.record("GET", path, 200)
            return
        if path in ("/hubs/home/continueWatching", "/library/onDeck"):
            cw = [i for i in items if i.get("viewOffset", 0) > 0]
            self._send_json(HTTPStatus.OK, {"MediaContainer": {"Metadata": cw}})
            st.record("GET", path, 200)
            return
        if path == "/search":
            q = ((qs.get("query") or [""])[0]).lower()
            matched = [i for i in items if not q or q in i["title"].lower()]
            self._send_json(HTTPStatus.OK, {"MediaContainer": {"Metadata": matched}})
            st.record("GET", path, 200)
            return
        if path == "/:/timeline":
            with st.lock:
                st.timeline_reports.append({k: v[0] for k, v in qs.items()})
            self._send_json(HTTPStatus.OK, {"MediaContainer": {"size": 0}})
            st.record("GET", path, 200)
            return
        m_meta = re.match(r"^/library/metadata/([^/]+)(/children)?$", path)
        if m_meta:
            key = m_meta.group(1)
            children = bool(m_meta.group(2))
            if children:
                self._send_json(
                    HTTPStatus.OK,
                    {
                        "MediaContainer": {
                            "Metadata": [
                                {"ratingKey": "202", "key": "/library/metadata/202/children", "type": "season", "title": "Season 1", "index": 1}
                            ]
                        }
                    },
                )
            else:
                matched = [i for i in items if i["ratingKey"] == key]
                self._send_json(HTTPStatus.OK, {"MediaContainer": {"Metadata": matched}})
            st.record("GET", path, 200)
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "unknown-plex-path", "path": path})
        st.record("GET", path, 404)

    def do_POST(self) -> None:
        st = self._state()
        path = urllib.parse.urlsplit(self.path).path
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length > 0 else b"{}"
        body = json.loads(raw.decode("utf-8")) if raw.strip() else {}
        if path == "/__control__/fault":
            st.set_recipe(str(body.get("recipe", "healthy")), int(body.get("delayMs", 0)))
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "unknown-post"})

    def _serve_video(self, path: str) -> None:
        st = self._state()
        mf = st.media_file()
        data = mf.read_bytes() if mf and mf.is_file() else b"\x00" * 4096
        total = len(data)
        range_hdr = self.headers.get("Range")
        if range_hdr:
            m = RANGE_RE.match(range_hdr.strip())
            if m:
                start = int(m.group(1))
                end = min(int(m.group(2)) if m.group(2) else total - 1, total - 1)
                chunk = data[start : end + 1]
                self.send_response(HTTPStatus.PARTIAL_CONTENT)
                self.send_header("Content-Type", "video/mp4")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                st.record("GET", path, 206)
                return
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(total))
        self.end_headers()
        self.wfile.write(data)
        st.record("GET", path, 200)


def start_mock_plex_server(
    media_root: Path,
    host: str = "127.0.0.1",
    port: int = 0,
    token: str = "mock-plex-token-001",
) -> tuple[MockPlexServer, threading.Thread, MockPlexState]:
    state = MockPlexState(media_root=media_root, token=token)
    srv = MockPlexServer((host, port), state)
    thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
    thread.start()
    return srv, thread, state


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Controllable Mock Plex Server")
    parser.add_argument("--root", required=True)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args(argv)
    srv, _, _ = start_mock_plex_server(Path(args.root), host=args.host, port=args.port)
    print(json.dumps({"host": args.host, "port": srv.server_address[1]}), flush=True)
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
