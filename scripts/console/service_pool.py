from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Any

from scripts.services.faultable_webdav_server import FaultState, FaultableWebDAVServer
from scripts.services.mock_emby_jellyfin_server import start_mock_media_browser_server
from scripts.services.mock_moonlight_server import start_mock_moonlight_server
from scripts.services.mock_plex_server import start_mock_plex_server
from scripts.services.mock_smb_server import MockSmbFaultServer, start_mock_smb_server
import shutil
import threading


@dataclass
class ManagedMockService:
    kind: str
    host: str
    port: int
    server: Any
    state: Any
    credentials: dict[str, str]
    https_port: int | None = None

    def set_recipe(self, recipe: str, delay_ms: int = 0) -> dict[str, Any]:
        self.state.set_recipe(recipe, delay_ms=delay_ms)
        return self.state.snapshot()

    def stop(self) -> None:
        if isinstance(self.server, MockSmbFaultServer):
            self.server.shutdown()
        else:
            https_srv = getattr(self.server, "https_server", None)
            if https_srv is not None:
                try:
                    https_srv.shutdown()
                    https_srv.server_close()
                except Exception:
                    pass
            cert_dir = getattr(self.server, "tls_cert_dir", None)
            if cert_dir is not None:
                shutil.rmtree(cert_dir, ignore_errors=True)
            try:
                self.server.shutdown()
                self.server.server_close()
            except Exception:
                pass


class HostMockServicePool:
    def __init__(self, media_root: Path) -> None:
        self.media_root = media_root.resolve()
        self._services: dict[str, ManagedMockService] = {}

    def start(self, kind: str, *, recipe: str = "healthy", paired: bool = False) -> ManagedMockService:
        normalized = kind.lower()
        existing = self._services.get(normalized)
        if existing is not None:
            existing.set_recipe(recipe)
            return existing

        if normalized == "webdav":
            state = FaultState(self.media_root, username="enchron", password="enchron-test")
            state.set_recipe(recipe)
            srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
            threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
            svc = ManagedMockService(
                kind="webdav",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"username": "enchron", "password": "enchron-test"},
            )
        elif normalized in ("emby", "jellyfin"):
            srv, _, state = start_mock_media_browser_server(self.media_root, dialect=normalized)
            state.set_recipe(recipe)
            svc = ManagedMockService(
                kind=normalized,
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"username": state.username, "password": state.password, "token": state.token},
            )
        elif normalized == "plex":
            srv, _, state = start_mock_plex_server(self.media_root)
            state.set_recipe(recipe)
            svc = ManagedMockService(
                kind="plex",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={"token": state.token},
            )
        elif normalized == "moonlight":
            srv, _, state = start_mock_moonlight_server(paired=paired)
            state.set_recipe(recipe)
            https_srv = getattr(srv, "https_server", None)
            svc = ManagedMockService(
                kind="moonlight",
                host="127.0.0.1",
                port=int(srv.server_address[1]),
                server=srv,
                state=state,
                credentials={},
                https_port=int(https_srv.server_address[1]) if https_srv is not None else None,
            )
        elif normalized == "smb":
            srv = start_mock_smb_server()
            srv.state.set_recipe(recipe if recipe != "healthy" else "auth-denied")
            svc = ManagedMockService(
                kind="smb",
                host=srv.host,
                port=int(srv.port),
                server=srv,
                state=srv.state,
                credentials={},
            )
        else:
            raise ValueError(f"Unsupported mock service kind: {kind}")

        self._services[normalized] = svc
        return svc

    def get(self, kind: str) -> ManagedMockService | None:
        return self._services.get(kind.lower())

    def stop_all(self) -> None:
        for svc in list(self._services.values()):
            svc.stop()
        self._services.clear()
