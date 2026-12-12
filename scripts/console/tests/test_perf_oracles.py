from __future__ import annotations

import base64
import http.client
import io
import json
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[3]
CONSOLE_DIR = REPO_ROOT / "scripts/console"
SCRIPTS_DIR = REPO_ROOT / "scripts"
for _p in (REPO_ROOT, CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import engine
from journey_units import write_journey_units
from model import Plan, Step, Terminal
import oracles
from service_pool import HostMockServicePool
from scripts.services.faultable_webdav_server import (
    FaultState,
    FaultableWebDAVServer,
    write_throttled_stream,
)
import transport
import vocab


def _cp(cmd: list[str], rc: int = 0, stdout: str = "", stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(cmd, rc, stdout=stdout, stderr=stderr)


class PerfOraclesAndMocksTest(unittest.TestCase):
    def test_student_t_crit_95_table_and_cornish_fisher_fallback(self) -> None:
        self.assertAlmostEqual(oracles.student_t_crit_95(1), 6.313752, places=5)
        self.assertAlmostEqual(oracles.student_t_crit_95(5), 2.015048, places=5)
        self.assertAlmostEqual(oracles.student_t_crit_95(10), 1.812461, places=5)
        self.assertAlmostEqual(oracles.student_t_crit_95(60), 1.670649, places=5)
        vals = [oracles.student_t_crit_95(df) for df in range(1, 120)]
        for prev_val, next_val in zip(vals, vals[1:]):
            self.assertGreater(prev_val, next_val)
        self.assertAlmostEqual(oracles.student_t_crit_95(1000), 1.64638, delta=0.002)

    def test_resource_slope_detects_step_sawtooth_linear_and_fd_leaks_and_accepts_lru_plateau(self) -> None:
        def snap(pss: float, fd: int = 64, decoders: int = 0, audio: int = 0) -> dict[str, Any]:
            return {
                "totalPssMb": pss,
                "nativeHeapMb": round(pss * 0.4, 2),
                "dalvikHeapMb": 24.0,
                "fdCount": fd,
                "threadCount": 32,
                "activeVideoDecoders": decoders,
                "activeSurfaces": 1,
                "activeAudioTracks": audio,
            }

        warmup = [snap(180.0), snap(190.0), snap(198.0)]

        step_leak = warmup + [
            snap(200.0 + 12.0 * (k // 3))
            for k in range(12)
        ]
        v_step = oracles.evaluate_resource_slope(step_leak, warmup_cycles=3)
        self.assertFalse(v_step.ok)
        self.assertEqual(v_step.status, "Violated")
        self.assertEqual(v_step.metrics["verdict"], "HARD_VIOLATION")
        self.assertGreater(v_step.metrics["slopeTStat"], v_step.metrics["tCrit95"])
        self.assertGreater(v_step.metrics["secondHalfSlope"], 0.0)

        sawtooth_leak = warmup + [
            snap(200.0 + 2.4 * k - (4.5 if k % 4 == 3 else 0.0))
            for k in range(16)
        ]
        v_saw = oracles.evaluate_resource_slope(sawtooth_leak, warmup_cycles=3)
        self.assertFalse(v_saw.ok)
        self.assertEqual(v_saw.metrics["verdict"], "HARD_VIOLATION")
        self.assertGreater(v_saw.metrics["slopesMbPerCycle"]["totalPssMb"], 1.5)
        self.assertGreater(v_saw.metrics["secondHalfSlope"], 0.0)

        lru_plateau = warmup + [
            snap(200.0),
            snap(212.0),
            snap(222.0),
            snap(229.0),
            snap(232.0),
            snap(232.4),
            snap(232.5),
            snap(232.2),
            snap(232.4),
            snap(232.1),
            snap(232.3),
            snap(232.0),
        ]
        v_lru = oracles.evaluate_resource_slope(lru_plateau, warmup_cycles=3)
        self.assertTrue(v_lru.ok, msg=v_lru.summary)
        self.assertEqual(v_lru.status, "Satisfied")
        self.assertEqual(v_lru.metrics["verdict"], "CONVERGED")
        self.assertEqual(v_lru.metrics["state"], "FLOOR_BOUND")
        self.assertLessEqual(v_lru.metrics["secondHalfSlope"], 0.0)

        linear_2mb = warmup + [snap(210.0 + 2.0 * k) for k in range(10)]
        v_2mb = oracles.evaluate_resource_slope(linear_2mb, warmup_cycles=3)
        self.assertFalse(v_2mb.ok)
        self.assertAlmostEqual(v_2mb.metrics["slopesMbPerCycle"]["totalPssMb"], 2.0, places=3)
        self.assertEqual(v_2mb.metrics["verdict"], "HARD_VIOLATION")

        peak_exceeded = [snap(220.0 + (0.1 if k % 2 == 0 else -0.1)) for k in range(8)]
        v_peak = oracles.evaluate_resource_slope(
            peak_exceeded,
            already_warmed=True,
            max_peak_working_set_mb=200.0,
        )
        self.assertFalse(v_peak.ok)
        self.assertEqual(v_peak.metrics["verdict"], "HARD_VIOLATION")
        self.assertTrue(any(v.startswith("peak-working-set-exceeded:") for v in v_peak.violations))

        fd_leak_2 = warmup + [
            snap(210.0 + (0.2 if k % 2 == 0 else -0.2), fd=64 + (2 if k >= 5 else 0))
            for k in range(10)
        ]
        v_fd = oracles.evaluate_resource_slope(fd_leak_2, warmup_cycles=3)
        self.assertFalse(v_fd.ok)
        self.assertEqual(v_fd.metrics["verdict"], "HARD_VIOLATION")
        self.assertEqual(v_fd.metrics["handleDeltas"]["fdCount"], 2)

        slow_fd_leak = warmup + [
            snap(210.0, fd=230 + (k // 4))
            for k in range(20)
        ]
        v_slow_fd = oracles.evaluate_resource_slope(slow_fd_leak, warmup_cycles=3)
        self.assertFalse(v_slow_fd.ok)
        self.assertEqual(v_slow_fd.metrics["verdict"], "HARD_VIOLATION")

        transient_socket_jitter = warmup + [
            snap(210.0, fd=224 + (1 if k in (3, 7, 11) else 0))
            for k in range(12)
        ]
        v_jitter = oracles.evaluate_resource_slope(transient_socket_jitter, warmup_cycles=3)
        self.assertTrue(v_jitter.ok, msg=v_jitter.summary)
        self.assertEqual(v_jitter.metrics["verdict"], "CONVERGED")

        thread_pool_plateau = warmup + [
            {**snap(210.0), "threadCount": 56 if k < 3 else 58}
            for k in range(10)
        ]
        v_tp = oracles.evaluate_resource_slope(thread_pool_plateau, warmup_cycles=3)
        self.assertTrue(v_tp.ok, msg=v_tp.summary)

        thread_continuous_leak = warmup + [
            {**snap(210.0), "threadCount": 56 + k}
            for k in range(10)
        ]
        v_tl = oracles.evaluate_resource_slope(thread_continuous_leak, warmup_cycles=3)
        self.assertFalse(v_tl.ok)
        self.assertEqual(v_tl.metrics["verdict"], "HARD_VIOLATION")

        leaked_decoder = warmup + [snap(210.0, decoders=0) for _ in range(9)] + [snap(210.0, decoders=1)]
        v_dec = oracles.evaluate_resource_slope(leaked_decoder, warmup_cycles=3)
        self.assertFalse(v_dec.ok)
        self.assertEqual(v_dec.metrics["verdict"], "HARD_VIOLATION")

        steady_flat = [snap(215.0 + (0.3 if k % 2 == 0 else -0.3)) for k in range(12)]
        drifting_rounds = [40.0, 41.0, 39.5, 48.0, 55.0, 62.0, 70.0, 78.0, 86.0, 92.0, 96.0, 102.0]
        v_round_drift = oracles.evaluate_resource_slope(
            steady_flat,
            already_warmed=True,
            round_durations_ms=drifting_rounds,
        )
        self.assertFalse(v_round_drift.ok)
        self.assertEqual(v_round_drift.metrics["verdict"], "WASTE_BOUND")

        dropped_meminfo_leak = [
            {"totalPssMb": 210.0, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": 214.0, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": None, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": 222.0, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": 226.0, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": 230.0, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
            {"totalPssMb": None, "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64},
        ]
        v_dropped = oracles.evaluate_resource_slope(dropped_meminfo_leak, already_warmed=True)
        self.assertFalse(v_dropped.ok)
        self.assertEqual(v_dropped.metrics["verdict"], "HARD_VIOLATION")
        self.assertGreater(v_dropped.metrics["slopesMbPerCycle"]["totalPssMb"], 3.0)
        self.assertEqual(v_dropped.metrics["slopesMbPerCycle"]["nativeHeapMb"], 0.0)
        self.assertEqual(v_dropped.metrics["slopesMbPerCycle"]["dalvikHeapMb"], 0.0)

        optional_pools_missing_flat = [
            {"totalPssMb": 210.0 + (0.2 if k % 2 == 0 else -0.2), "nativeHeapMb": None, "dalvikHeapMb": None, "fdCount": 64}
            for k in range(8)
        ]
        v_opt_flat = oracles.evaluate_resource_slope(optional_pools_missing_flat, already_warmed=True)
        self.assertTrue(v_opt_flat.ok, msg=v_opt_flat.summary)
        self.assertEqual(v_opt_flat.metrics["verdict"], "CONVERGED")

        missing_pss = [
            {"totalPssMb": 210.0, "fdCount": 64},
            {"totalPssMb": None, "fdCount": 64},
            {"totalPssMb": None, "fdCount": 64},
        ]
        v_missing_pss = oracles.evaluate_resource_slope(missing_pss, already_warmed=True)
        self.assertFalse(v_missing_pss.ok)
        self.assertEqual(v_missing_pss.metrics["verdict"], "HARD_VIOLATION")
        self.assertIn("missing-total-pss-readings", v_missing_pss.violations)

    def test_zero_work_proof_rejected_across_oracles(self) -> None:
        v_op = oracles.evaluate_operation_distribution(
            [12.0, 12.2, 11.9, 12.1, 12.0, 12.3, 12.1],
            t_floor_ms=oracles.T_VSYNC_MS,
            work_proof=0.0,
        )
        self.assertFalse(v_op.ok)
        self.assertEqual(v_op.metrics["verdict"], "HARD_VIOLATION")

        v_burst = oracles.evaluate_burst_latency(
            [14.0, 14.5, 15.0, 14.2, 14.8],
            single_p50_ms=14.0,
            work_proof=0.0,
        )
        self.assertFalse(v_burst.ok)
        self.assertEqual(v_burst.metrics["verdict"], "HARD_VIOLATION")

        v_soak = oracles.evaluate_soak_stability(
            [{"sysFps": 90.0, "cpuTemp": 42.0}],
            work_proof=0.0,
        )
        self.assertFalse(v_soak.ok)
        self.assertEqual(v_soak.metrics["verdict"], "HARD_VIOLATION")

    def test_burst_latency_and_operation_distribution_and_soak_verdicts(self) -> None:
        v_amp_bad = oracles.evaluate_burst_latency(
            [40.0, 42.0, 45.0, 48.0, 96.0, 110.0],
            single_p50_ms=40.0,
            t_floor_ms=36.0,
        )
        self.assertFalse(v_amp_bad.ok)
        self.assertEqual(v_amp_bad.metrics["verdict"], "WASTE_BOUND")
        self.assertGreater(v_amp_bad.metrics["burstAmplificationRatio"], 1.5)

        v_inflight_bad = oracles.evaluate_burst_latency(
            [40.0, 41.0, 42.0, 43.0, 44.0],
            single_p50_ms=40.0,
            t_floor_ms=36.0,
            residual_inflight=1,
        )
        self.assertFalse(v_inflight_bad.ok)
        self.assertEqual(v_inflight_bad.metrics["verdict"], "HARD_VIOLATION")

        v_burst_ok = oracles.evaluate_burst_latency(
            [38.0, 39.5, 41.0, 42.0, 45.0, 48.0],
            single_p50_ms=39.0,
            t_floor_ms=34.0,
            max_main_running_ms=5.2,
            critical_lock_wait_share=0.03,
            top_limiter_slice="enchron.codec.flush",
        )
        self.assertTrue(v_burst_ok.ok, msg=v_burst_ok.summary)
        self.assertEqual(v_burst_ok.metrics["verdict"], "CONVERGED")
        self.assertEqual(v_burst_ok.metrics["state"], "FLOOR_BOUND")

        v_op_waste = oracles.evaluate_operation_distribution(
            [180.0, 182.0, 185.0, 179.0, 181.0, 183.0, 184.0],
            cold_samples_ms=[320.0, 310.0, 315.0],
            acceptance_family="AC-F2",
            t_floor_ms=50.0,
            top_limiter_slice="enchron.io.read",
        )
        self.assertFalse(v_op_waste.ok)
        self.assertEqual(v_op_waste.metrics["verdict"], "WASTE_BOUND")
        self.assertAlmostEqual(v_op_waste.metrics["coldMedianMs"], 315.0, places=2)

        v_op_ok = oracles.evaluate_operation_distribution(
            [150.0, 152.0, 149.0, 151.0, 153.0, 150.5, 151.5],
            cold_samples_ms=[240.0, 235.0, 238.0],
            acceptance_family="AC-F2",
            t_floor_ms=128.0,
            max_main_running_ms=6.4,
            contract_ceiling_ms=45_000.0,
            top_limiter_slice="enchron.io.prefetch",
        )
        self.assertTrue(v_op_ok.ok, msg=v_op_ok.summary)
        self.assertEqual(v_op_ok.metrics["verdict"], "CONVERGED")

        v_soak_ok = oracles.evaluate_soak_stability(
            [{"sysFps": 90.0, "cpuTemp": 44.0 + 0.05 * i} for i in range(12)],
            spatial_overviews=[
                {"passRate": 0.996, "p99Ms": 9.8, "maxConsecutiveDrops": 0},
                {"passRate": 0.995, "p99Ms": 10.1, "maxConsecutiveDrops": 1},
            ],
            resource_snapshots=[
                {
                    "totalPssMb": 220.0 + (0.2 if i % 2 == 0 else -0.2),
                    "fdCount": 72,
                    "threadCount": 36,
                    "activeVideoDecoders": 1,
                    "activeSurfaces": 1,
                    "activeAudioTracks": 1,
                }
                for i in range(8)
            ],
            submit_frame_p99_ms=11.5,
            stream_fps=60.0,
            is_physical_device=True,
        )
        self.assertTrue(v_soak_ok.ok, msg=v_soak_ok.summary)
        self.assertEqual(v_soak_ok.metrics["verdict"], "CONVERGED")
        self.assertEqual(v_soak_ok.metrics["resourceSlopeVerdict"], "CONVERGED")

        v_soak_decoder_growth = oracles.evaluate_soak_stability(
            [{"sysFps": 90.0, "cpuTemp": 44.0} for _ in range(6)],
            resource_snapshots=[
                {
                    "totalPssMb": 220.0,
                    "fdCount": 72,
                    "activeVideoDecoders": 2 if i >= 5 else 1,
                    "activeAudioTracks": 1,
                }
                for i in range(7)
            ],
        )
        self.assertFalse(v_soak_decoder_growth.ok)
        self.assertEqual(v_soak_decoder_growth.metrics["verdict"], "HARD_VIOLATION")

        v_soak_bad_pass = oracles.evaluate_soak_stability(
            [{"sysFps": 82.0, "cpuTemp": 58.0} for _ in range(8)],
            spatial_overviews=[{"passRate": 0.95, "p99Ms": 14.5, "maxConsecutiveDrops": 3}],
            is_physical_device=True,
        )
        self.assertFalse(v_soak_bad_pass.ok)
        self.assertEqual(v_soak_bad_pass.metrics["verdict"], "HARD_VIOLATION")

    def test_faultable_webdav_throttle_kbps_pacing_and_control_endpoint(self) -> None:
        payload = bytes((i % 251 for i in range(65536)))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "clip.bin").write_bytes(payload)
            state = FaultState(root, username="enchron", password="enchron-test")
            srv = FaultableWebDAVServer(("127.0.0.1", 0), state)
            port = srv.server_address[1]
            import threading

            t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            t.start()
            try:
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
                conn.request("GET", "/__fault__?recipe=healthy&delayMs=0&throttleKbps=2000")
                ctrl_resp = conn.getresponse()
                ctrl_doc = json.loads(ctrl_resp.read().decode("utf-8"))
                conn.close()
                self.assertEqual(ctrl_resp.status, 200)
                self.assertEqual(ctrl_doc["throttleKbps"], 2000)

                auth = base64.b64encode(b"enchron:enchron-test").decode("ascii")
                t0 = time.perf_counter()
                conn2 = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
                conn2.request("GET", "/clip.bin", headers={"Authorization": f"Basic {auth}"})
                resp = conn2.getresponse()
                received = resp.read()
                conn2.close()
                elapsed = time.perf_counter() - t0
                self.assertEqual(resp.status, 200)
                self.assertEqual(received, payload)
                self.assertGreaterEqual(elapsed, 0.22)
            finally:
                srv.shutdown()
                srv.server_close()

    def test_mock_media_browser_episode2_external_srt_similar_seasons_versions_and_tls(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            media_dir = Path(tmp)
            (media_dir / "sample.mp4").write_bytes(b"MP4DATA!" * 8192)
            pool = HostMockServicePool(media_dir)
            cert_dirs: list[Path] = []
            try:
                for dialect in ("emby", "jellyfin"):
                    svc = pool.start(dialect, tls=True, throttle_kbps=4000)
                    self.assertEqual(svc.scheme, "https")
                    self.assertTrue(svc.fingerprint_sha256)
                    cert_dir = svc.server.tls_cert_dir
                    self.assertIsNotNone(cert_dir)
                    assert cert_dir is not None
                    self.assertTrue(cert_dir.is_dir())
                    cert_dirs.append(cert_dir)

                    ssl_ctx = ssl._create_unverified_context()
                    conn = http.client.HTTPSConnection("127.0.0.1", svc.port, timeout=5, context=ssl_ctx)
                    try:
                        conn.request(
                            "POST",
                            "/Users/AuthenticateByName",
                            body=json.dumps({"Username": "enchron", "Pw": "enchron-test"}).encode("utf-8"),
                            headers={"Content-Type": "application/json"},
                        )
                        auth_resp = conn.getresponse()
                        token = json.loads(auth_resp.read())["AccessToken"]
                        self.assertEqual(auth_resp.status, 200)

                        hdrs = {"X-Emby-Token": token}
                        conn.request("GET", "/Users/user-001/Items/item-movie-001", headers=hdrs)
                        movie = json.loads(conn.getresponse().read())
                        self.assertEqual(len(movie["MediaSources"]), 2)
                        self.assertEqual(movie["MediaSources"][1]["Id"], "src-movie-002")
                        self.assertEqual(movie["MediaSources"][1]["Bitrate"], 2_000_000)

                        conn.request("GET", "/Items/item-movie-001/Similar", headers=hdrs)
                        similar = json.loads(conn.getresponse().read())
                        self.assertGreaterEqual(similar["TotalRecordCount"], 1)
                        self.assertGreaterEqual(len(similar["Items"]), 1)

                        conn.request("GET", "/Shows/item-series-001/Seasons", headers=hdrs)
                        seasons = json.loads(conn.getresponse().read())
                        season_ids = [s["Id"] for s in seasons["Items"]]
                        self.assertEqual(season_ids, ["item-season-001", "item-season-002"])
                        self.assertEqual(seasons["Items"][0]["SeriesId"], "item-series-001")

                        conn.request("GET", "/Shows/item-series-001/Episodes?SeasonId=item-season-001", headers=hdrs)
                        eps_doc = json.loads(conn.getresponse().read())
                        ep_by_id = {ep["Id"]: ep for ep in eps_doc["Items"]}
                        self.assertIn("item-ep-001", ep_by_id)
                        self.assertIn("item-ep-002", ep_by_id)
                        ep2 = ep_by_id["item-ep-002"]
                        self.assertEqual(ep2["IndexNumber"], 2)
                        self.assertEqual(ep2["UserData"]["PlaybackPositionTicks"], 50_000_000)
                        for ep_id in ("item-ep-001", "item-ep-002"):
                            streams = ep_by_id[ep_id]["MediaSources"][0]["MediaStreams"]
                            ext_subs = [s for s in streams if s.get("Type") == "Subtitle" and s.get("IsExternal")]
                            self.assertEqual(len(ext_subs), 1)
                            self.assertEqual(ext_subs[0]["Codec"], "subrip")
                            self.assertEqual(ext_subs[0]["Index"], 2)

                        for ext_fmt, marker in (("srt", b"-->"), ("vtt", b"WEBVTT"), ("ass", b"[Events]")):
                            conn.request("GET", f"/Videos/item-ep-001/src-ep-001/Subtitles/2/Stream.{ext_fmt}")
                            sub_resp = conn.getresponse()
                            sub_bytes = sub_resp.read()
                            self.assertEqual(sub_resp.status, 200)
                            self.assertIn(marker, sub_bytes)

                        t_vid = time.perf_counter()
                        conn.request("GET", "/Videos/item-movie-001/stream")
                        vid_resp = conn.getresponse()
                        vid_bytes = vid_resp.read()
                        vid_elapsed = time.perf_counter() - t_vid
                        self.assertEqual(vid_resp.status, 200)
                        self.assertEqual(len(vid_bytes), 65536)
                        self.assertGreaterEqual(vid_elapsed, 0.11)
                    finally:
                        conn.close()

                dav_tls = pool.start("webdav", tls=True, throttle_kbps=3000)
                self.assertEqual(dav_tls.scheme, "https")
                self.assertTrue(dav_tls.fingerprint_sha256)
                dav_cert_dir = dav_tls.server.tls_cert_dir
                self.assertIsNotNone(dav_cert_dir)
                assert dav_cert_dir is not None
                self.assertTrue(dav_cert_dir.is_dir())
                cert_dirs.append(dav_cert_dir)

                class BrokenWriter:
                    def write(self, chunk: bytes) -> None:
                        raise BrokenPipeError("client closed")

                    def flush(self) -> None:
                        return

                self.assertFalse(write_throttled_stream(BrokenWriter(), b"payload", 0))

                with (
                    mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
                    mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
                    mock.patch.object(transport, "_get_mock_pool", return_value=pool),
                    mock.patch.object(transport, "_run", return_value=_cp(["adb"], 0)),
                ):
                    started_tls = transport.handle_verb(
                        "mock-service",
                        {
                            "provider": "webdav",
                            "action": "start",
                            "recipe": "healthy",
                            "delayMs": 20,
                            "throttleKbps": 4500,
                            "tls": True,
                        },
                        timeout_seconds=15.0,
                    )
                    self.assertTrue(started_tls["success"], msg=str(started_tls))
                    self.assertEqual(started_tls["payload"]["scheme"], "https")
                    self.assertTrue(started_tls["payload"]["url"].startswith("https://127.0.0.1:"))
                    self.assertTrue(started_tls["payload"]["fingerprintSha256"])
                    self.assertEqual(started_tls["payload"]["throttleKbps"], 4500)
                    self.assertEqual(started_tls["payload"]["state"]["throttleKbps"], 4500)
            finally:
                pool.stop_all()
            for cd in cert_dirs:
                self.assertFalse(cd.exists())

    def test_concurrent_record_perf_trace_around_does_not_block_handle_verb_lock(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            trace_out = Path(tmp) / "concurrent.perfetto-trace"

            class FakePopen:
                def __init__(self, cmd: list[str], **kwargs: Any) -> None:
                    self.cmd = cmd
                    self.returncode: int | None = None
                    out_idx = cmd.index("-o")
                    self._out_path = Path(cmd[out_idx + 1])

                def poll(self) -> int | None:
                    return self.returncode

                def communicate(self, timeout: float | None = None) -> tuple[str, str]:
                    self._out_path.write_bytes(b"PERFETTO_TRACE_BYTES" * 32)
                    self.returncode = 0
                    return ("recorded\n", "")

                def terminate(self) -> None:
                    self.returncode = -15

                def kill(self) -> None:
                    self.returncode = -9

            def fake_run(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
                if cmd[:4] == ["pico-cli", "perf", "trace", "load"]:
                    return _cp(cmd, 1, stderr="use fallback")
                if cmd[0] == "trace_processor_shell":
                    sql = cmd[2]
                    if "LIKE 'enchron.%'" in sql and "WITH app_threads" not in sql:
                        return _cp(cmd, 0, stdout='"name","dur_ns"\n"enchron.codec.flush",5200000\n')
                    if "WITH main_threads" in sql:
                        return _cp(
                            cmd,
                            0,
                            stdout=(
                                '"max_quantum_ms","total_running_ms","quantum_count","max_top_slice_running_ms",'
                                '"max_slice_running_ms","max_slice_dur_ms","max_slice_name"\n'
                                '4.100,18.000,9,4.100,4.100,4.500,"doFrame"\n'
                            ),
                        )
                    return _cp(
                        cmd,
                        0,
                        stdout=(
                            '"critical_total_ms","critical_slice_count","contention_slice_ms",'
                            '"kernel_lock_ms","lock_wait_ms","lock_wait_share"\n'
                            "20.0,4,0.4,0.2,0.4,0.02\n"
                        ),
                    )
                return _cp(cmd, 0, stdout="")

            probe_reply = {"commandResult": {"ok": True}, "playback": {"decodedVideoFrames": 90}}
            with (
                mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
                mock.patch.object(transport, "resolve_device_serial", return_value="test-lock-serial"),
                mock.patch.object(transport.subprocess, "Popen", side_effect=FakePopen),
                mock.patch.object(transport, "_run", side_effect=fake_run),
                mock.patch.object(transport, "_probe_http_with_retry", return_value=probe_reply),
            ):
                with transport.record_perf_trace_around(
                    "test-lock-serial",
                    {"seconds": 2, "outputPath": str(trace_out)},
                ) as box:
                    probe_res = transport.handle_verb(
                        "probe",
                        {"probe": "playbackProbe"},
                        timeout_seconds=10.0,
                    )
                    self.assertTrue(probe_res["success"], msg=str(probe_res))
                    self.assertEqual(probe_res["payload"]["playback"]["decodedVideoFrames"], 90)

                self.assertTrue(box["ok"])
                self.assertIsNotNone(box["analysis"])
                self.assertNotIn("payload", box["analysis"])
                self.assertEqual(box["analysis"]["topLimiterSlice"], "enchron.codec.flush")
                self.assertAlmostEqual(box["analysis"]["maxMainThreadRunningMs"], 4.1, places=2)

            with (
                mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
                mock.patch.object(transport, "resolve_device_serial", return_value=None),
                mock.patch.object(transport, "_run", side_effect=fake_run),
            ):
                offline_analyze = transport.handle_verb(
                    "perf-trace",
                    {"action": "analyze", "tracePath": str(trace_out)},
                    timeout_seconds=30.0,
                )
                self.assertTrue(offline_analyze["success"], msg=str(offline_analyze))
                self.assertNotIn("payload", offline_analyze["payload"])
                self.assertEqual(offline_analyze["payload"]["action"], "analyze")
                self.assertEqual(offline_analyze["payload"]["topLimiterSlice"], "enchron.codec.flush")

            plan = Plan(
                unit="perf-oracles-engine-dispatch",
                tier="unit",
                transport="local",
                target="local",
                layer=2,
                requires=frozenset({"python"}),
                steps=(
                    Step(
                        index=1,
                        verb="device.assert-oracle",
                        args={
                            "kind": "perf.resource-slope",
                            "alreadyWarmed": True,
                            "snapshots": [
                                {"totalPssMb": 200.0, "fdCount": 50, "activeVideoDecoders": 0, "activeAudioTracks": 0},
                                {"totalPssMb": 200.2, "fdCount": 50, "activeVideoDecoders": 0, "activeAudioTracks": 0},
                                {"totalPssMb": 199.9, "fdCount": 50, "activeVideoDecoders": 0, "activeAudioTracks": 0},
                                {"totalPssMb": 200.0, "fdCount": 50, "activeVideoDecoders": 0, "activeAudioTracks": 0},
                            ],
                        },
                        expect=None,
                        evidence="oracle.json",
                    ),
                    Step(
                        index=2,
                        verb="device.assert-oracle",
                        args={
                            "kind": "perf.burst-latency",
                            "latenciesMs": [38.0, 39.5, 41.0, 42.0, 45.0, 48.0],
                            "singleP50Ms": 39.0,
                            "tFloorMs": 34.0,
                            "workProof": 6.0,
                        },
                        expect=None,
                        evidence="oracle.json",
                    ),
                    Step(
                        index=3,
                        verb="device.assert-oracle",
                        args={
                            "kind": "perf.operation-distribution",
                            "warmSamplesMs": [14.0, 14.5, 14.2, 14.8, 14.1, 14.4, 14.3],
                            "tFloorMs": oracles.T_VSYNC_MS,
                            "workProof": 120.0,
                        },
                        expect=None,
                        evidence="oracle.json",
                    ),
                    Step(
                        index=4,
                        verb="device.assert-oracle",
                        args={
                            "kind": "perf.soak-stability",
                            "liveSamples": [{"sysFps": 90.0, "cpuTemp": 42.0} for _ in range(6)],
                            "workProof": 360.0,
                        },
                        expect=None,
                        evidence="oracle.json",
                    ),
                ),
                terminal=Terminal(kind="artifact", path="oracle.json", equals=None, schema=None),
                guardrails=(),
                evidence=("oracle.json",),
                digest="test-digest",
            )
            engine_root = Path(tmp) / "engine_root"
            engine_root.mkdir()
            report = engine.execute_plan(engine_root, plan)
            self.assertEqual(report.verdict, "passed", msg=str(report))
            oracle_doc = json.loads((engine_root / report.evidence_dir / "oracle.json").read_text(encoding="utf-8"))
            self.assertTrue(oracle_doc["allPassed"])
            self.assertEqual(
                [v["oracle"] for v in oracle_doc["verdicts"]],
                [
                    "perf.resource-slope",
                    "perf.burst-latency",
                    "perf.operation-distribution",
                    "perf.soak-stability",
                ],
            )

    def test_vocab_and_tidal_transition_stress_unit(self) -> None:
        ao = vocab.verb_or_none("device.assert-oracle")
        self.assertIsNotNone(ao)
        assert ao is not None
        for kind in (
            "perf.resource-slope",
            "perf.burst-latency",
            "perf.operation-distribution",
            "perf.soak-stability",
        ):
            self.assertIn(kind, ao.choices["kind"])

        ms = vocab.verb_or_none("device.mock-service")
        self.assertIsNotNone(ms)
        assert ms is not None
        self.assertIn("throttleKbps", ms.parameter)
        self.assertIn("tls", ms.parameter)

        pt = vocab.verb_or_none("device.perf-trace")
        self.assertIsNotNone(pt)
        assert pt is not None
        self.assertIn("analyze", pt.choices["action"])
        self.assertIn("tracePath", pt.parameter)

        expected_transitions = [
            {"environment": "QUIET_ROOM"},
            {"environment": "TIDAL", "appearance": "LIGHT"},
            {"environment": "TIDAL", "appearance": "DARK"},
            {"environment": "QUIET_ROOM"},
            {"environment": "TIDAL", "appearance": "LIGHT"},
            {"environment": "TIDAL", "appearance": "DARK"},
        ]
        checked_in_path = REPO_ROOT / "config/console/units/full-memory-slope-transition-stress.md"
        self.assertTrue(checked_in_path.is_file())
        checked_in_md = checked_in_path.read_text(encoding="utf-8")
        self.assertIn("TIDAL", checked_in_md)
        self.assertIn("LIGHT", checked_in_md)
        self.assertIn("DARK", checked_in_md)
        self.assertNotIn("OCEAN", checked_in_md)
        checked_in_spec = json.loads(checked_in_md.split("---")[1].strip())
        checked_in_enters = [
            a["args"]["arguments"]
            for a in checked_in_spec["actions"]
            if a["verb"] == "device.app-command" and a["args"].get("verb") == "enterImmersive"
        ]
        self.assertEqual(checked_in_enters, expected_transitions)

        with tempfile.TemporaryDirectory() as tmp:
            units_dir = Path(tmp) / "units"
            features_dir = Path(tmp) / "features"
            units_dir.mkdir()
            features_dir.mkdir()
            write_journey_units(units_dir, features_dir)
            stress_md = (units_dir / "full-memory-slope-transition-stress.md").read_text(encoding="utf-8")
            self.assertEqual(checked_in_md, stress_md)


if __name__ == "__main__":
    unittest.main()
