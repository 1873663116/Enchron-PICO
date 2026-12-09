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


class MockMediaBrowserState:
    def __init__(
        self,
        media_root: Path,
        dialect: str = "emby",
        username: str = "enchron",
        password: str = "enchron-test",
        token: str = "mock-mb-token-001",
    ) -> None:
        self.media_root = media_root.resolve()
        self.dialect = dialect.lower()
        self.username = username
        self.password = password
        self.token = token
        self.user_id = "user-001"
        self.server_id = f"mock-{self.dialect}-server-001"
        self.server_name = f"Mock {self.dialect.title()}"
        self.recipe = "healthy"
        self.delay_ms = 0
        self.playback_reports: list[dict[str, Any]] = []
        self.request_log: list[dict[str, Any]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))

    def record(self, method: str, path: str, status: int) -> None:
        with self.lock:
            self.request_log.append(
                {"method": method, "path": path, "status": status, "recipe": self.recipe}
            )

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "dialect": self.dialect,
                "recipe": self.recipe,
                "delayMs": self.delay_ms,
                "requestCount": len(self.request_log),
                "playbackReports": list(self.playback_reports[-20:]),
                "requests": list(self.request_log[-50:]),
            }

    def media_file(self) -> Path | None:
        if self.media_root.is_file():
            return self.media_root
        if self.media_root.is_dir():
            for ext in ("*.mp4", "*.mkv", "*.mov", "*.webm"):
                matches = sorted(self.media_root.glob(ext))
                if matches:
                    return matches[0]
        return None

    def catalog_items(self) -> list[dict[str, Any]]:
        mf = self.media_file()
        size = mf.stat().st_size if mf and mf.is_file() else 1024
        return [
            {
                "Id": "item-movie-001",
                "Name": "Enchron Sample Film",
                "Type": "Movie",
                "ParentId": "lib-movies",
                "Overview": "Deterministic test movie served by MockMediaBrowserServer.",
                "ProductionYear": 2025,
                "CommunityRating": 8.4,
                "Genres": ["Sci-Fi", "Demo"],
                "RunTimeTicks": 300_000_000,
                "ImageTags": {"Primary": "tag-movie-001", "Backdrop": "tag-bg-001"},
                "UserData": {"PlaybackPositionTicks": 50_000_000, "Played": False},
                "MediaSources": [
                    {
                        "Id": "src-movie-001",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                        ],
                    }
                ],
                "People": [
                    {"Name": "Alex Mercer", "Role": "Lead", "Type": "Actor"},
                    {"Name": "Jordan Vance", "Role": "Director", "Type": "Director"},
                ],
            },
            {
                "Id": "item-series-001",
                "Name": "Enchron Test Series",
                "Type": "Series",
                "ParentId": "lib-shows",
                "Overview": "Deterministic test series.",
                "ProductionYear": 2025,
                "Genres": ["Documentary"],
                "ImageTags": {"Primary": "tag-series-001"},
                "UserData": {"PlaybackPositionTicks": 0, "Played": False},
            },
            {
                "Id": "item-ep-001",
                "Name": "Pilot Episode",
                "Type": "Episode",
                "SeriesId": "item-series-001",
                "SeriesName": "Enchron Test Series",
                "SeasonId": "item-season-001",
                "ParentIndexNumber": 1,
                "IndexNumber": 1,
                "ParentId": "lib-shows",
                "RunTimeTicks": 300_000_000,
                "ImageTags": {"Primary": "tag-ep-001"},
                "UserData": {"PlaybackPositionTicks": 0, "Played": False},
                "MediaSources": [
                    {
                        "Id": "src-ep-001",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                        ],
                    }
                ],
            },
        ]


class MockMediaBrowserServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], state: MockMediaBrowserState) -> None:
        self.state = state
        super().__init__(server_address, MockMediaBrowserHandler)


class MockMediaBrowserHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: object) -> None:
        return

    def _state(self) -> MockMediaBrowserState:
        return self.server.state  # type: ignore[attr-defined]

    def _norm_path(self) -> tuple[str, dict[str, list[str]]]:
        parsed = urllib.parse.urlsplit(self.path)
        p = parsed.path
        if p.startswith("/emby/"):
            p = p[5:]
        return p, urllib.parse.parse_qs(parsed.query)

    def _send_json(self, code: int, payload: Any) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _apply_fault(self, path: str) -> bool:
        st = self._state()
        if st.delay_ms > 0:
            time.sleep(st.delay_ms / 1000.0)
        if st.recipe == "http-401":
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "mock-401"})
            st.record(self.command, path, HTTPStatus.UNAUTHORIZED)
            return True
        if st.recipe == "http-404":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "mock-404"})
            st.record(self.command, path, HTTPStatus.NOT_FOUND)
            return True
        if st.recipe == "http-500":
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "mock-500"})
            st.record(self.command, path, HTTPStatus.INTERNAL_SERVER_ERROR)
            return True
        return False

    def _check_token(self, qs: dict[str, list[str]]) -> bool:
        st = self._state()
        tok = (
            self.headers.get("X-Emby-Token")
            or self.headers.get("X-MediaBrowser-Token")
            or (qs.get("api_key") or [None])[0]
        )
        if not tok:
            auth = self.headers.get("Authorization") or self.headers.get("X-Emby-Authorization") or ""
            m = re.search(r'Token="([^"]+)"', auth)
            if m:
                tok = m.group(1)
        return tok == st.token

    def do_GET(self) -> None:
        st = self._state()
        path, qs = self._norm_path()
        if path == "/__control__/state":
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        if self._apply_fault(path):
            return
        if path == "/System/Info/Public":
            self._send_json(
                HTTPStatus.OK,
                {
                    "Id": st.server_id,
                    "ServerName": st.server_name,
                    "Version": "4.8.10.0" if st.dialect == "emby" else "10.10.0",
                    "ProductName": st.dialect.title(),
                },
            )
            st.record("GET", path, 200)
            return
        if re.match(r"^/Items/[^/]+/Images/", path):
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(TINY_PNG)))
            self.end_headers()
            self.wfile.write(TINY_PNG)
            st.record("GET", path, 200)
            return
        if re.match(r"^/Videos/[^/]+/stream", path):
            self._serve_video(path)
            return
        if not self._check_token(qs):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
            st.record("GET", path, 401)
            return
        if re.match(r"^/Users/[^/]+/Views$", path):
            self._send_json(
                HTTPStatus.OK,
                {
                    "Items": [
                        {"Id": "lib-movies", "Name": "Movies", "CollectionType": "movies", "Type": "CollectionFolder"},
                        {"Id": "lib-shows", "Name": "TV Shows", "CollectionType": "tvshows", "Type": "CollectionFolder"},
                    ],
                    "TotalRecordCount": 2,
                },
            )
            st.record("GET", path, 200)
            return
        items = st.catalog_items()
        if re.match(r"^/Users/[^/]+/Items/Latest$", path):
            parent = (qs.get("ParentId") or [None])[0]
            filtered = [i for i in items if not parent or i.get("ParentId") == parent]
            self._send_json(HTTPStatus.OK, filtered)
            st.record("GET", path, 200)
            return
        m_item = re.match(r"^/Users/[^/]+/Items/([^/]+)$", path)
        if m_item:
            item_id = m_item.group(1)
            match = next((i for i in items if i["Id"] == item_id), None)
            if match is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "not-found"})
                st.record("GET", path, 404)
                return
            self._send_json(HTTPStatus.OK, match)
            st.record("GET", path, 200)
            return
        if re.match(r"^/Users/[^/]+/Items$", path):
            parent = (qs.get("ParentId") or [None])[0]
            term = ((qs.get("SearchTerm") or [""])[0]).lower()
            filters = (qs.get("Filters") or [""])[0]
            filtered = list(items)
            if parent:
                filtered = [i for i in filtered if i.get("ParentId") == parent]
            if term:
                filtered = [i for i in filtered if term in i["Name"].lower()]
            if "IsResumable" in filters:
                filtered = [i for i in filtered if (i.get("UserData") or {}).get("PlaybackPositionTicks", 0) > 0]
            self._send_json(HTTPStatus.OK, {"Items": filtered, "TotalRecordCount": len(filtered)})
            st.record("GET", path, 200)
            return
        if re.match(r"^/Shows/[^/]+/Seasons$", path):
            self._send_json(
                HTTPStatus.OK,
                {"Items": [{"Id": "item-season-001", "Name": "Season 1", "Type": "Season", "IndexNumber": 1}], "TotalRecordCount": 1},
            )
            st.record("GET", path, 200)
            return
        if re.match(r"^/Shows/[^/]+/Episodes$", path) or path == "/Shows/NextUp":
            eps = [i for i in items if i.get("Type") == "Episode"]
            self._send_json(HTTPStatus.OK, {"Items": eps, "TotalRecordCount": len(eps)})
            st.record("GET", path, 200)
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "unknown-endpoint", "path": path})
        st.record("GET", path, 404)

    def do_POST(self) -> None:
        st = self._state()
        path, qs = self._norm_path()
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length > 0 else b"{}"
        body = json.loads(raw.decode("utf-8")) if raw.strip() else {}
        if path == "/__control__/fault":
            st.set_recipe(str(body.get("recipe", "healthy")), int(body.get("delayMs", 0)))
            self._send_json(HTTPStatus.OK, st.snapshot())
            return
        if self._apply_fault(path):
            return
        if path == "/Users/AuthenticateByName":
            user = str(body.get("Username", ""))
            pw = str(body.get("Pw", ""))
            if user != st.username or pw != st.password:
                self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "invalid-credentials"})
                st.record("POST", path, 401)
                return
            self._send_json(
                HTTPStatus.OK,
                {
                    "AccessToken": st.token,
                    "ServerId": st.server_id,
                    "User": {"Id": st.user_id, "Name": st.username},
                },
            )
            st.record("POST", path, 200)
            return
        if path.startswith("/Sessions/Playing"):
            with st.lock:
                st.playback_reports.append({"path": path, "body": body})
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Content-Length", "0")
            self.end_headers()
            st.record("POST", path, 204)
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "unknown-post", "path": path})
        st.record("POST", path, 404)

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
                end = int(m.group(2)) if m.group(2) else total - 1
                end = min(end, total - 1)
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


def start_mock_media_browser_server(
    media_root: Path,
    dialect: str = "emby",
    host: str = "127.0.0.1",
    port: int = 0,
    username: str = "enchron",
    password: str = "enchron-test",
    token: str = "mock-mb-token-001",
) -> tuple[MockMediaBrowserServer, threading.Thread, MockMediaBrowserState]:
    state = MockMediaBrowserState(media_root=media_root, dialect=dialect, username=username, password=password, token=token)
    srv = MockMediaBrowserServer((host, port), state)
    thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
    thread.start()
    return srv, thread, state


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Controllable Mock Emby/Jellyfin Server")
    parser.add_argument("--root", required=True)
    parser.add_argument("--dialect", choices=("emby", "jellyfin"), default="emby")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args(argv)
    srv, _, _ = start_mock_media_browser_server(Path(args.root), dialect=args.dialect, host=args.host, port=args.port)
    print(json.dumps({"host": args.host, "port": srv.server_address[1], "dialect": args.dialect}), flush=True)
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
