#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import io
import json
import re
import ssl
import tempfile
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

try:
    from scripts.services.faultable_webdav_server import generate_self_signed_cert
except ImportError:
    from faultable_webdav_server import generate_self_signed_cert

RANGE_RE = re.compile(r"^bytes=(\d+)-(\d*)$")
STREAM_CHUNK_BYTES = 32768

SAMPLE_SRT_PAYLOAD = (
    "1\n"
    "00:00:00,100 --> 00:00:29,000\n"
    "Enchron External SRT Subtitle Line 1\n\n"
    "2\n"
    "00:00:29,100 --> 00:00:59,000\n"
    "Enchron External SRT Subtitle Line 2\n"
).encode("utf-8")

SAMPLE_VTT_PAYLOAD = (
    "WEBVTT\n\n"
    "00:00:00.100 --> 00:00:59.000\n"
    "Enchron External VTT Subtitle Line\n"
).encode("utf-8")

SAMPLE_ASS_PAYLOAD = (
    "[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n"
    "[V4+ Styles]\n"
    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, "
    "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, "
    "Alignment, MarginL, MarginR, MarginV, Encoding\n"
    "Style: Default,Sans,48,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,20,1\n\n"
    "[Events]\n"
    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
    "Dialogue: 0,0:00:00.10,0:00:59.00,Default,,0,0,0,,Enchron External ASS Subtitle Line\n"
).encode("utf-8")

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
        self.throttle_kbps = 0
        self.playback_reports: list[dict[str, Any]] = []
        self.request_log: list[dict[str, Any]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0, throttle_kbps: int = 0) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))
            self.throttle_kbps = max(0, int(throttle_kbps))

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
                "throttleKbps": self.throttle_kbps,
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
        ext_srt_stream = {
            "Type": "Subtitle",
            "Codec": "subrip",
            "Language": "eng",
            "DisplayTitle": "English SRT",
            "IsExternal": True,
            "Index": 2,
        }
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
                        "Name": "1080p",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "SupportsDirectPlay": True,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                        ],
                    },
                    {
                        "Id": "src-movie-002",
                        "Name": "720p",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 2_000_000,
                        "RunTimeTicks": 300_000_000,
                        "SupportsDirectPlay": True,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1280, "Height": 720, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                        ],
                    },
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
                        "Name": "1080p",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "SupportsDirectPlay": True,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                            dict(ext_srt_stream),
                        ],
                    }
                ],
            },
            {
                "Id": "item-ep-002",
                "Name": "Second Episode",
                "Type": "Episode",
                "SeriesId": "item-series-001",
                "SeriesName": "Enchron Test Series",
                "SeasonId": "item-season-001",
                "ParentIndexNumber": 1,
                "IndexNumber": 2,
                "ParentId": "lib-shows",
                "RunTimeTicks": 300_000_000,
                "ImageTags": {"Primary": "tag-ep-002"},
                "UserData": {"PlaybackPositionTicks": 50_000_000, "Played": False},
                "MediaSources": [
                    {
                        "Id": "src-ep-002",
                        "Name": "1080p",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "SupportsDirectPlay": True,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                            dict(ext_srt_stream),
                        ],
                    }
                ],
            },
            {
                "Id": "item-ep-201",
                "Name": "Season 2 Premiere",
                "Type": "Episode",
                "SeriesId": "item-series-001",
                "SeriesName": "Enchron Test Series",
                "SeasonId": "item-season-002",
                "ParentIndexNumber": 2,
                "IndexNumber": 1,
                "ParentId": "lib-shows",
                "RunTimeTicks": 300_000_000,
                "ImageTags": {"Primary": "tag-ep-201"},
                "UserData": {"PlaybackPositionTicks": 0, "Played": False},
                "MediaSources": [
                    {
                        "Id": "src-ep-201",
                        "Name": "1080p",
                        "Container": "mp4",
                        "Size": size,
                        "Bitrate": 4_000_000,
                        "RunTimeTicks": 300_000_000,
                        "SupportsDirectPlay": True,
                        "MediaStreams": [
                            {"Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080, "Index": 0},
                            {"Type": "Audio", "Codec": "aac", "Language": "eng", "Channels": 2, "Index": 1},
                            dict(ext_srt_stream),
                        ],
                    }
                ],
            },
        ]


class MockMediaBrowserServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], state: MockMediaBrowserState) -> None:
        self.state = state
        self.tls_fingerprint_sha256: str = ""
        self.tls_cert_dir: Path | None = None
        super().__init__(server_address, MockMediaBrowserHandler)


class MockMediaBrowserHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: object) -> None:
        return

    def _state(self) -> MockMediaBrowserState:
        return getattr(self.server, "state")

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
        m_sub = re.match(
            r"^/Videos/[^/]+/[^/]+/Subtitles/\d+(?:/\d+)?/Stream\.(srt|vtt|ass)$",
            path,
            re.IGNORECASE,
        )
        if m_sub:
            self._serve_subtitle(path, m_sub.group(1).lower())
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
        if re.match(r"^/Users/[^/]+/Items/[^/]+/SpecialFeatures$", path):
            self._send_json(HTTPStatus.OK, [])
            st.record("GET", path, 200)
            return
        m_similar = re.match(r"^(?:/Users/[^/]+)?/Items/([^/]+)/Similar$", path)
        if m_similar:
            target_id = m_similar.group(1)
            similar = [i for i in items if i["Id"] != target_id and i.get("Type") in ("Movie", "Series")]
            self._send_json(HTTPStatus.OK, {"Items": similar, "TotalRecordCount": len(similar)})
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
            include_types = (qs.get("IncludeItemTypes") or [""])[0]
            filtered = list(items)
            if parent:
                filtered = [i for i in filtered if i.get("ParentId") == parent]
            if include_types:
                allowed = {t.strip().lower() for t in include_types.split(",") if t.strip()}
                if allowed:
                    filtered = [i for i in filtered if str(i.get("Type", "")).lower() in allowed]
            if term:
                filtered = [i for i in filtered if term in i["Name"].lower()]
            if "IsResumable" in filters:
                filtered = [i for i in filtered if (i.get("UserData") or {}).get("PlaybackPositionTicks", 0) > 0]
            self._send_json(HTTPStatus.OK, {"Items": filtered, "TotalRecordCount": len(filtered)})
            st.record("GET", path, 200)
            return
        m_seasons = re.match(r"^/Shows/([^/]+)/Seasons$", path)
        if m_seasons:
            series_id = m_seasons.group(1)
            seasons = [
                {
                    "Id": "item-season-001",
                    "Name": "Season 1",
                    "Type": "Season",
                    "SeriesId": series_id,
                    "IndexNumber": 1,
                },
                {
                    "Id": "item-season-002",
                    "Name": "Season 2",
                    "Type": "Season",
                    "SeriesId": series_id,
                    "IndexNumber": 2,
                },
            ]
            self._send_json(HTTPStatus.OK, {"Items": seasons, "TotalRecordCount": len(seasons)})
            st.record("GET", path, 200)
            return
        if re.match(r"^/Shows/[^/]+/Episodes$", path) or path == "/Shows/NextUp":
            season_id = (qs.get("SeasonId") or [None])[0]
            eps = [
                i
                for i in items
                if i.get("Type") == "Episode"
                and (not season_id or i.get("SeasonId") == season_id)
            ]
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
            st.set_recipe(
                str(body.get("recipe", "healthy")),
                int(body.get("delayMs", 0)),
                int(body.get("throttleKbps", 0)),
            )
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
        m_pb_info = re.match(r"^/Items/([^/]+)/PlaybackInfo$", path)
        if m_pb_info:
            if not self._check_token(qs):
                self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "unauthorized"})
                st.record("POST", path, 401)
                return
            item_id = m_pb_info.group(1)
            match = next((i for i in st.catalog_items() if i["Id"] == item_id), None)
            if match is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "not-found"})
                st.record("POST", path, 404)
                return
            self._send_json(
                HTTPStatus.OK,
                {
                    "PlaySessionId": f"ps-{item_id}",
                    "MediaSources": match.get("MediaSources", []),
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

    def _serve_subtitle(self, path: str, ext: str) -> None:
        st = self._state()
        if ext == "vtt":
            payload = SAMPLE_VTT_PAYLOAD
            ctype = "text/vtt; charset=utf-8"
        elif ext == "ass":
            payload = SAMPLE_ASS_PAYLOAD
            ctype = "text/x-ssa; charset=utf-8"
        else:
            payload = SAMPLE_SRT_PAYLOAD
            ctype = "application/x-subrip; charset=utf-8"
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        st.record("GET", path, 200)

    def _serve_video(self, path: str) -> None:
        st = self._state()
        mf = st.media_file()
        has_file = mf is not None and mf.is_file()
        total = mf.stat().st_size if has_file and mf is not None else 4096
        start = 0
        end = total - 1 if total > 0 else 0
        status = HTTPStatus.OK
        range_hdr = self.headers.get("Range")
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
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        if status == HTTPStatus.PARTIAL_CONTENT:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
        self.send_header("Content-Length", str(length))
        self.end_headers()
        if length > 0:
            stream_start = time.monotonic()
            bytes_sent = 0
            remaining = length
            reader = mf.open("rb") if has_file and mf is not None else io.BytesIO(b"\x00" * 4096)
            try:
                with reader as handle:
                    handle.seek(start)
                    while remaining > 0:
                        chunk = handle.read(min(STREAM_CHUNK_BYTES, remaining))
                        if not chunk:
                            break
                        with st.lock:
                            cur_throttle = st.throttle_kbps
                        next_bytes_sent = bytes_sent + len(chunk)
                        if cur_throttle > 0:
                            rate_bps = cur_throttle * 1000.0 / 8.0
                            target_elapsed = next_bytes_sent / rate_bps
                            actual_elapsed = time.monotonic() - stream_start
                            if target_elapsed > actual_elapsed:
                                time.sleep(target_elapsed - actual_elapsed)
                        self.wfile.write(chunk)
                        self.wfile.flush()
                        bytes_sent = next_bytes_sent
                        remaining -= len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True
                return
        st.record("GET", path, int(status))


def start_mock_media_browser_server(
    media_root: Path,
    dialect: str = "emby",
    host: str = "127.0.0.1",
    port: int = 0,
    username: str = "enchron",
    password: str = "enchron-test",
    token: str = "mock-mb-token-001",
    tls: bool = False,
) -> tuple[MockMediaBrowserServer, threading.Thread, MockMediaBrowserState]:
    state = MockMediaBrowserState(media_root=media_root, dialect=dialect, username=username, password=password, token=token)
    srv = MockMediaBrowserServer((host, port), state)
    if tls:
        cert_dir = Path(tempfile.mkdtemp(prefix=f"pico-{state.dialect}-tls-"))
        cert, key, fingerprint = generate_self_signed_cert(cert_dir, host)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(certfile=str(cert), keyfile=str(key))
        srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
        srv.tls_fingerprint_sha256 = fingerprint
        srv.tls_cert_dir = cert_dir
    thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
    thread.start()
    return srv, thread, state


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Controllable Mock Emby/Jellyfin Server")
    parser.add_argument("--root", required=True)
    parser.add_argument("--dialect", choices=("emby", "jellyfin"), default="emby")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--tls", action="store_true")
    args = parser.parse_args(argv)
    srv, _, _ = start_mock_media_browser_server(
        Path(args.root),
        dialect=args.dialect,
        host=args.host,
        port=args.port,
        tls=bool(args.tls),
    )
    print(
        json.dumps(
            {
                "scheme": "https" if args.tls else "http",
                "host": args.host,
                "port": srv.server_address[1],
                "dialect": args.dialect,
                "fingerprintSha256": srv.tls_fingerprint_sha256,
            }
        ),
        flush=True,
    )
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
