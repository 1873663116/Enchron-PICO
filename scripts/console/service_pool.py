from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Any
import shutil
import ssl
import tempfile
import threading

from scripts.services.faultable_webdav_server import (
    FaultState,
    FaultableWebDAVServer,
    generate_self_signed_cert,
)
from scripts.services.mock_emby_jellyfin_server import start_mock_media_browser_server
from scripts.services.mock_moonlight_server import start_mock_moonlight_server
from scripts.services.mock_plex_server import start_mock_plex_server
from scripts.services.mock_smb_server import MockSmbFaultServer, start_mock_smb_server


@dataclass
class ManagedMockService:
    kind: str
    host: str
    port: int
    server: Any
    state: Any
    credentials: dict[str, str]
    https_port: int | None = None
    scheme: str = "http"
    fingerprint_sha256: str = ""
    https_server: Any = None
    extra_cert_dir: Path | None = None

    def snapshot(self) -> dict[str, Any]:
        snap = dict(self.state.snapshot())
        if "delayMs" not in snap:
            snap["delayMs"] = int(self.state.delay_ms)
        if "throttleKbps" not in snap:
            snap["throttleKbps"] = 0
        return snap

    def set_recipe(
        self,
        recipe: str,
        delay_ms: int = 0,
        throttle_kbps: int = 0,
        *,
        paired: bool | None = None,
    ) -> dict[str, Any]:
        effective = (
            (recipe if recipe != "healthy" else "auth-denied")
            if self.kind == "smb"
            else recipe
        )
        if self.kind == "moonlight":
            self.state.set_recipe(effective, delay_ms=delay_ms, paired=paired)
        elif self.kind in ("webdav", "emby", "jellyfin"):
            self.state.set_recipe(effective, delay_ms=delay_ms, throttle_kbps=throttle_kbps)
        else:
            self.state.set_recipe(effective, delay_ms=delay_ms)
        return self.snapshot()

    def stop(self) -> None:
        if isinstance(self.server, MockSmbFaultServer):
            self.server.shutdown()
            return
        if self.https_server is not None:
            try:
                self.https_server.shutdown()
                self.https_server.server_close()
            except Exception:
                pass
        if self.extra_cert_dir is not None:
            shutil.rmtree(self.extra_cert_dir, ignore_errors=True)
            self.extra_cert_dir = None
        try:
            self.server.shutdown()
            self.server.server_close()
        except Exception:
            pass


class HostMockServicePool:
    def __init__(self, media_root: Path) -> None:
        self.media_root = media_root.resolve()
        self._services: dict[str, ManagedMockService] = {}

    def start(
        self,
        kind: str,
        *,
        recipe: str = "healthy",
        delay_ms: int = 0,
        throttle_kbps: int = 0,
        paired: bool = False,
        tls: bool = False,
    ) -> ManagedMockService:
        normalized = kind.lower()
        wanted_scheme = (
            "smb"
            if normalized == "smb"
            else ("https" if (tls and normalized in ("webdav", "emby", "jellyfin")) else "http")
        )
        existing = self._services.get(normalized)
        if existing is not None:
            if existing.scheme == wanted_scheme:
                existing.set_recipe(
                    recipe,
                    delay_ms=delay_ms,
                    throttle_kbps=throttle_kbps,
                    paired=paired if normalized == "moonlight" else None,
                )
                return existing
            existing.stop()
            self._services.pop(normalized, None)

        if normalized == "webdav":
            state = FaultState(self.media_root, username="enchron", password="enchron-test")
            srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
            if tls:
                cert_dir = Path(tempfile.mkdtemp(prefix="pico-webdav-tls-"))
                srv.tls_cert_dir = cert_dir
                try:
                    cert, key, fingerprint = generate_self_signed_cert(cert_dir, "127.0.0.1")
                    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                    ctx.load_cert_chain(certfile=str(cert), keyfile=str(key))
                    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
                    srv.tls_fingerprint_sha256 = fingerprint
                except Exception:
                    srv.server_close()
                    raise
            threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
            svc = ManagedMockService(
                kind="webdav",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"username": "enchron", "password": "enchron-test"},
                scheme="https" if tls else "http",
                fingerprint_sha256=srv.tls_fingerprint_sha256,
            )
        elif normalized in ("emby", "jellyfin"):
            srv, _, state = start_mock_media_browser_server(
                self.media_root,
                dialect=normalized,
                tls=tls,
            )
            svc = ManagedMockService(
                kind=normalized,
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"username": state.username, "password": state.password, "token": state.token},
                scheme="https" if tls else "http",
                fingerprint_sha256=srv.tls_fingerprint_sha256,
            )
        elif normalized == "plex":
            srv, _, state = start_mock_plex_server(self.media_root)
            svc = ManagedMockService(
                kind="plex",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"token": state.token},
                scheme="http",
            )
        elif normalized == "moonlight":
            srv, _, state = start_mock_moonlight_server(paired=paired)
            https_srv = srv.https_server
            svc = ManagedMockService(
                kind="moonlight",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={},
                https_port=int(https_srv.server_address[1]) if https_srv is not None else None,
                scheme="http",
                https_server=https_srv,
                extra_cert_dir=srv.tls_cert_dir,
            )
        elif normalized == "smb":
            srv = start_mock_smb_server()
            svc = ManagedMockService(
                kind="smb",
                host=srv.host,
                port=int(srv.port),
                server=srv,
                state=srv.state,
                credentials={},
                scheme="smb",
            )
        else:
            raise ValueError(f"Unsupported mock service kind: {kind}")

        svc.set_recipe(
            recipe,
            delay_ms=delay_ms,
            throttle_kbps=throttle_kbps,
            paired=paired if normalized == "moonlight" else None,
        )
        self._services[normalized] = svc
        return svc

    def get(self, kind: str) -> ManagedMockService | None:
        return self._services.get(kind.lower())

    def stop_all(self) -> None:
        for svc in list(self._services.values()):
            svc.stop()
        self._services.clear()
