#!/usr/bin/env python3
from __future__ import annotations

import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

SERVICES_DIR = Path(__file__).resolve().parents[2] / "services"
if str(SERVICES_DIR) not in sys.path:
    sys.path.insert(0, str(SERVICES_DIR))

import faultable_webdav_server as dav


class FaultableWebDAVServerTests(unittest.TestCase):
    def test_propfind_range_and_fault_recipes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "sample.bin").write_bytes(b"0123456789abcdef")
            (root / "sub").mkdir()
            (root / "sub/sidecar.srt").write_text("1\n00:00:01,000 --> 00:00:02,000\nHi\n", encoding="utf-8")

            state = dav.FaultState(root)
            srv = dav.FaultableWebDAVServer(("127.0.0.1", 0), state)
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            t.start()
            try:
                req = urllib.request.Request(f"http://127.0.0.1:{port}/sub/", method="PROPFIND")
                with urllib.request.urlopen(req, timeout=5) as resp:
                    self.assertEqual(resp.status, 207)
                    self.assertIn("sidecar.srt", resp.read().decode("utf-8"))

                bad_req = urllib.request.Request(f"http://127.0.0.1:{port}/sub", method="PROPFIND")
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(bad_req, timeout=5)
                self.assertEqual(ctx.exception.code, 404)

                range_req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/sample.bin",
                    headers={"Range": "bytes=4-7"},
                )
                with urllib.request.urlopen(range_req, timeout=5) as resp:
                    self.assertEqual(resp.status, 206)
                    self.assertEqual(resp.read(), b"4567")

                urllib.request.urlopen(f"http://127.0.0.1:{port}/__fault__?recipe=http-404", timeout=5).read()
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(f"http://127.0.0.1:{port}/sample.bin", timeout=5)
                self.assertEqual(ctx.exception.code, 404)

                urllib.request.urlopen(f"http://127.0.0.1:{port}/__fault__?recipe=corrupt-bytes", timeout=5).read()
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/sample.bin", timeout=5) as resp:
                    self.assertNotEqual(resp.read(), b"0123456789abcdef")
            finally:
                srv.shutdown()
                srv.server_close()


if __name__ == "__main__":
    unittest.main()
