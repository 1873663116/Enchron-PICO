#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import socket
import struct
import threading
import time
from typing import Any


class MockSmbFaultState:
    def __init__(self) -> None:
        self.recipe = "auth-denied"
        self.delay_ms = 0
        self.connections: list[dict[str, Any]] = []
        self.lock = threading.Lock()

    def set_recipe(self, recipe: str, delay_ms: int = 0) -> None:
        with self.lock:
            self.recipe = recipe
            self.delay_ms = max(0, int(delay_ms))

    def record(self, peer: str, bytes_received: int, action: str) -> None:
        with self.lock:
            self.connections.append(
                {"peer": peer, "bytesReceived": bytes_received, "action": action, "recipe": self.recipe}
            )

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "recipe": self.recipe,
                "delayMs": self.delay_ms,
                "connectionCount": len(self.connections),
                "connections": list(self.connections[-50:]),
            }


def _smb2_error_frame(nt_status: int) -> bytes:
    header = bytearray(64)
    header[0:4] = b"\xfeSMB"
    struct.pack_into("<H", header, 4, 64)
    struct.pack_into("<I", header, 8, nt_status)
    struct.pack_into("<I", header, 16, 1)
    body = struct.pack("<HBBII", 9, 0, 0, 0, 0)
    payload = bytes(header) + body
    return struct.pack(">I", len(payload)) + payload


class MockSmbFaultServer:
    def __init__(self, host: str = "127.0.0.1", port: int = 0) -> None:
        self.state = MockSmbFaultState()
        self._sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._sock.bind((host, port))
        self._sock.listen(16)
        self._sock.settimeout(0.02)
        self.host, self.port = self._sock.getsockname()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._serve, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def shutdown(self) -> None:
        self._stop.set()
        try:
            self._sock.close()
        except OSError:
            pass
        self._thread.join(timeout=2.0)

    def _serve(self) -> None:
        while not self._stop.is_set():
            try:
                conn, addr = self._sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle_conn, args=(conn, addr), daemon=True).start()

    def _handle_conn(self, conn: socket.socket, addr: tuple[str, int]) -> None:
        peer = f"{addr[0]}:{addr[1]}"
        try:
            conn.settimeout(2.0)
            data = conn.recv(4096)
            if self.state.delay_ms > 0:
                time.sleep(self.state.delay_ms / 1000.0)
            recipe = self.state.recipe
            if recipe == "tcp-reset":
                self.state.record(peer, len(data), "tcp-reset")
                conn.close()
                return
            if recipe == "bad-share":
                conn.sendall(_smb2_error_frame(0xC00000CC))
                self.state.record(peer, len(data), "STATUS_BAD_NETWORK_NAME")
            else:
                conn.sendall(_smb2_error_frame(0xC000006D))
                self.state.record(peer, len(data), "STATUS_LOGON_FAILURE")
        except OSError:
            self.state.record(peer, 0, "io-error")
        finally:
            try:
                conn.close()
            except OSError:
                pass


def start_mock_smb_server(host: str = "127.0.0.1", port: int = 0) -> MockSmbFaultServer:
    srv = MockSmbFaultServer(host=host, port=port)
    srv.start()
    return srv


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Controllable Mock SMB2 Fault Responder")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args(argv)
    srv = start_mock_smb_server(host=args.host, port=args.port)
    print(json.dumps({"host": srv.host, "port": srv.port}), flush=True)
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
