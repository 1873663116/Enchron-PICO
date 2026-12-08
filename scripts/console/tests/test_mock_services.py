from __future__ import annotations

import http.client
import json
import socket
import tempfile
import unittest
from pathlib import Path

from scripts.console.service_pool import HostMockServicePool


class MockServicesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.media_dir = Path(self.tmp.name)
        (self.media_dir / "sample.mp4").write_bytes(b"FTYPMP4SAMPLE" * 128)
        self.pool = HostMockServicePool(self.media_dir)

    def tearDown(self) -> None:
        self.pool.stop_all()
        self.tmp.cleanup()

    def _http(self, port: int, method: str, path: str, body: bytes | None = None, headers: dict[str, str] | None = None) -> tuple[int, bytes]:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            conn.request(method, path, body=body, headers=headers or {})
            resp = conn.getresponse()
            return resp.status, resp.read()
        finally:
            conn.close()

    def test_mock_emby_and_jellyfin_auth_catalog_stream_and_faults(self) -> None:
        for dialect in ("emby", "jellyfin"):
            svc = self.pool.start(dialect)
            st, raw = self._http(svc.port, "GET", "/System/Info/Public")
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(raw)["ProductName"].lower(), dialect)

            st, raw = self._http(
                svc.port,
                "POST",
                "/Users/AuthenticateByName",
                body=json.dumps({"Username": "enchron", "Pw": "enchron-test"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
            )
            self.assertEqual(st, 200)
            token = json.loads(raw)["AccessToken"]

            st, raw = self._http(svc.port, "GET", "/Users/user-001/Views", headers={"X-Emby-Token": token})
            self.assertEqual(st, 200)
            self.assertEqual(len(json.loads(raw)["Items"]), 2)

            st, raw = self._http(svc.port, "GET", "/Videos/item-movie-001/stream", headers={"Range": "bytes=0-15"})
            self.assertEqual(st, 206)
            self.assertEqual(len(raw), 16)

            svc.set_recipe("http-401")
            st, _ = self._http(svc.port, "GET", "/Users/user-001/Views", headers={"X-Emby-Token": token})
            self.assertEqual(st, 401)
            svc.set_recipe("healthy")

    def test_mock_plex_sections_search_timeline_and_faults(self) -> None:
        svc = self.pool.start("plex")
        token = svc.credentials["token"]
        st, _ = self._http(svc.port, "GET", "/library/sections")
        self.assertEqual(st, 401)

        st, raw = self._http(svc.port, "GET", "/library/sections", headers={"X-Plex-Token": token})
        self.assertEqual(st, 200)
        self.assertEqual(len(json.loads(raw)["MediaContainer"]["Directory"]), 2)

        st, raw = self._http(svc.port, "GET", "/search?query=Plex", headers={"X-Plex-Token": token})
        self.assertEqual(st, 200)
        self.assertGreaterEqual(len(json.loads(raw)["MediaContainer"]["Metadata"]), 1)

        st, raw = self._http(svc.port, "GET", "/library/parts/2001/file.mp4", headers={"Range": "bytes=0-31"})
        self.assertEqual(st, 206)
        self.assertEqual(len(raw), 32)

        svc.set_recipe("http-500")
        st, _ = self._http(svc.port, "GET", "/library/sections", headers={"X-Plex-Token": token})
        self.assertEqual(st, 500)

    def test_mock_moonlight_serverinfo_applist_launch_and_faults(self) -> None:
        svc = self.pool.start("moonlight", paired=True)
        st, raw = self._http(svc.port, "GET", "/serverinfo?uniqueid=0123")
        self.assertEqual(st, 200)
        self.assertIn(b"<PairStatus>1</PairStatus>", raw)

        st, raw = self._http(svc.port, "GET", "/applist?uniqueid=0123")
        self.assertEqual(st, 200)
        self.assertIn(b"Desktop", raw)

        svc.set_recipe("launch-fail")
        st, raw = self._http(svc.port, "GET", "/launch?appid=1")
        self.assertEqual(st, 200)
        self.assertIn(b'status_code="500"', raw)

        svc.set_recipe("offline")
        st, _ = self._http(svc.port, "GET", "/serverinfo")
        self.assertEqual(st, 503)

    def test_mock_smb_returns_smb2_nt_status_error_frame(self) -> None:
        svc = self.pool.start("smb", recipe="auth-denied")
        with socket.create_connection(("127.0.0.1", svc.port), timeout=3) as sock:
            sock.sendall(b"\x00\x00\x00\x04PING")
            resp = sock.recv(1024)
        self.assertIn(b"\xfeSMB", resp)
        self.assertGreaterEqual(svc.state.snapshot()["connectionCount"], 1)


if __name__ == "__main__":
    unittest.main()
