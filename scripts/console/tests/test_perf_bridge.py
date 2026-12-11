from __future__ import annotations

import http.client
import json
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
for _p in (CONSOLE_DIR, SCRIPTS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import machine
import transport
import vocab


SAMPLE_MEMINFO = """Applications Memory Usage (in Kilobytes):
Uptime: 1924810 Realtime: 1924810

** MEMINFO in pid 14823 [com.xiongzhipeng.enchron.debug] **
                   Pss  Private  Private  SwapPss     Heap     Heap     Heap
                 Total    Dirty    Clean    Dirty     Size    Alloc     Free
                ------   ------   ------   ------   ------   ------   ------
  Native Heap    49152    49000        0        0    65536    51200    14336
  Dalvik Heap    16384    16200        0        0    32768    18000    14768
        Stack     1536     1536        0        0
      Gfx dev    20480    20480        0        0
   EGL mtrack    16384    16384        0        0
    GL mtrack     4096     4096        0        0
        TOTAL   143360   112000    14000        0    98304    69200    29104

 App Summary
                       Pss(KB)                        Rss(KB)
                        ------                         ------
           Java Heap:    18432                          24000
         Native Heap:    49000                          50200
                Code:    14000                          36000
               Stack:     1536                           1540
            Graphics:    40960                          40960
       Private Other:     4432
              System:    15000

           TOTAL PSS:   143360            TOTAL RSS:   162700       TOTAL SWAP PSS:        0
"""

SAMPLE_THERMAL = """IsStatusOverride: false
Current temperatures from HAL:
    Temperature{mValue=41.5, mType=0, mName=CPU0, mStatus=0}
    Temperature{mValue=44.25, mType=0, mName=CPU1, mStatus=0}
    Temperature{mValue=39.0, mType=1, mName=GPU, mStatus=0}
"""


def _cp(cmd: list[str], rc: int = 0, stdout: str = "", stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(cmd, rc, stdout=stdout, stderr=stderr)


class PerfBridgeTests(unittest.TestCase):
    def test_pbtx_and_vocab_configuration(self) -> None:
        pbtx_path = REPO_ROOT / "config/perf/enchron_default.pbtx"
        self.assertTrue(pbtx_path.is_file())
        content = pbtx_path.read_text(encoding="utf-8")
        for required_token in (
            'name: "linux.ftrace"',
            'ftrace_events: "sched/sched_switch"',
            'ftrace_events: "sched/sched_wakeup"',
            'ftrace_events: "sched/sched_waking"',
            'atrace_categories: "app"',
            'atrace_categories: "gfx"',
            'atrace_categories: "view"',
            'atrace_categories: "video"',
            'atrace_categories: "audio"',
            'atrace_categories: "hal"',
            'atrace_categories: "binder_driver"',
            'atrace_apps: "com.xiongzhipeng.enchron.debug"',
            'atrace_apps: "com.xiongzhipeng.enchron"',
            'name: "android.surfaceflinger.frametimeline"',
            'name: "linux.process_stats"',
            'name: "linux.sys_stats"',
            "meminfo_period_ms: 500",
        ):
            self.assertIn(required_token, content)

        verb = vocab.verb_or_none("device.perf-trace")
        self.assertIsNotNone(verb)
        assert verb is not None
        for act in ("record", "live", "resource-snapshot", "gfxinfo", "sample", "spatial-trace"):
            self.assertIn(act, verb.choices["action"])
        self.assertIn("trace-processor", machine.synthetic("emulator").capabilities)

    def test_enchron_slice_percentile_computation(self) -> None:
        raw_rows: list[dict[str, Any]] = [
            {"name": "Choreographer#doFrame 1", "dur_ns": 9_000_000},
            {"name": "enchron.io.read", "dur_ns": 1_000_000},
            {"name": "enchron.io.read", "dur_ns": 2_000_000},
            {"name": "enchron.io.read", "dur_ns": 3_000_000},
            {"name": "enchron.io.read", "dur_ns": 4_000_000},
            {"name": "enchron.io.read", "dur_ns": 20_000_000},
            {"name": "enchron.codec.flush", "dur_ns": 6_500_000},
        ]
        aggregated = transport.aggregate_enchron_slices(raw_rows)
        self.assertEqual([item["name"] for item in aggregated], ["enchron.io.read", "enchron.codec.flush"])

        io_stat = aggregated[0]
        self.assertEqual(io_stat["count"], 5)
        self.assertAlmostEqual(io_stat["totalMs"], 30.0, places=3)
        self.assertAlmostEqual(io_stat["minMs"], 1.0, places=3)
        self.assertAlmostEqual(io_stat["avgMs"], 6.0, places=3)
        self.assertAlmostEqual(io_stat["p50Ms"], 3.0, places=3)
        self.assertAlmostEqual(io_stat["p95Ms"], 16.8, places=3)
        self.assertAlmostEqual(io_stat["maxMs"], 20.0, places=3)

        flush_stat = aggregated[1]
        self.assertEqual(flush_stat["count"], 1)
        self.assertAlmostEqual(flush_stat["p50Ms"], 6.5, places=3)
        self.assertAlmostEqual(flush_stat["p95Ms"], 6.5, places=3)

    def test_record_parsing_and_session_close_in_finally(self) -> None:
        session_uuid = "9a1f2c3d-4e5f-6789-abcd-0123456789ef"
        recorded_cmds: list[list[str]] = []

        def fake_run(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            recorded_cmds.append(list(cmd))
            if cmd[:4] == ["pico-cli", "perf", "trace", "record"]:
                out_idx = cmd.index("-o")
                Path(cmd[out_idx + 1]).write_bytes(b"PERFETTO" * 256)
                return _cp(cmd, 0, stdout="recorded\n")
            if cmd[:4] == ["pico-cli", "perf", "trace", "load"]:
                return _cp(cmd, 0, stdout=f"[TraceLoad] Loading trace...\n[TraceLoad] Session: {session_uuid}\n")
            if cmd[:5] == ["pico-cli", "perf", "trace", "analysis", "frame.appOverview"]:
                return _cp(
                    cmd,
                    0,
                    stdout=json.dumps({"sessionId": session_uuid, "overview": {"frameDurationStatistic": [{"frame_count": 120, "p95_dur_ms": 8.4}]}}),
                )
            if cmd[:5] == ["pico-cli", "perf", "trace", "analysis", "frame.appBusyRunnings"]:
                return _cp(cmd, 0, stdout=json.dumps({"sessionId": session_uuid, "rows": []}))
            if cmd[:5] == ["pico-cli", "perf", "trace", "analysis", "frame.spatialOverview"]:
                return _cp(
                    cmd,
                    0,
                    stdout=json.dumps({"sessionId": session_uuid, "overview": {"frameTypeStatistic": [{"frame_type": "Normal", "cnt": 118}]}}),
                )
            if cmd[:4] == ["pico-cli", "perf", "trace", "query"]:
                sql = cmd[cmd.index("--sql") + 1]
                if "LIKE 'enchron.%'" in sql and "WITH app_threads" not in sql:
                    rows = [
                        {"name": "enchron.ffmpeg.demux", "dur_ns": 2_000_000},
                        {"name": "enchron.ffmpeg.demux", "dur_ns": 4_000_000},
                        {"name": "enchron.ffmpeg.demux", "dur_ns": 14_000_000},
                        {"name": "enchron.tidal.updateFrame", "dur_ns": 800_000},
                    ]
                elif "WITH main_threads" in sql:
                    rows = [
                        {
                            "max_quantum_ms": 4.2,
                            "total_running_ms": 51.0,
                            "quantum_count": 40,
                            "max_top_slice_running_ms": 6.8,
                            "max_slice_running_ms": 6.8,
                            "max_slice_dur_ms": 7.5,
                            "max_slice_name": "Choreographer#doFrame 88",
                        }
                    ]
                else:
                    rows = [
                        {
                            "critical_total_ms": 100.0,
                            "critical_slice_count": 25,
                            "contention_slice_ms": 3.5,
                            "kernel_lock_ms": 1.2,
                            "lock_wait_ms": 3.5,
                            "lock_wait_share": 0.035,
                        }
                    ]
                return _cp(cmd, 0, stdout=json.dumps({"success": True, "data": {"rows": rows}}))
            if cmd[:4] == ["pico-cli", "perf", "session", "close"]:
                return _cp(cmd, 0, stdout=f"Session closed: {session_uuid}\n")
            if "pidof" in cmd:
                return _cp(cmd, 0, stdout="14823\n")
            if "meminfo" in cmd:
                return _cp(cmd, 0, stdout=SAMPLE_MEMINFO)
            if any("/proc/14823/fd" in arg for arg in cmd):
                return _cp(cmd, 0, stdout="92\n")
            if any("/proc/14823/task" in arg for arg in cmd):
                return _cp(cmd, 0, stdout="38\n")
            return _cp(cmd, 0, stdout="")

        probe_payload = {
            "commandResult": {
                "ok": True,
                "activeVideoDecoders": 1,
                "activeSurfaces": 2,
                "inflightSeekGeneration": 0,
            }
        }

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_run),
            mock.patch.object(transport, "_probe_http_with_retry", return_value=probe_payload),
        ):
            res = transport.handle_verb(
                "perf-trace",
                {"action": "record", "seconds": 5, "nominalFps": 90, "outputDir": tmp},
                timeout_seconds=60.0,
            )
            self.assertTrue(res["success"], msg=str(res))
            payload = res["payload"]
            self.assertEqual(payload["queryBackend"], "pico-cli")
            self.assertTrue(payload["sessionClosed"])
            self.assertTrue(Path(payload["tracePath"]).is_file())
            self.assertEqual(payload["topLimiterSlice"], "enchron.ffmpeg.demux")
            demux = payload["enchronSlicesByName"]["enchron.ffmpeg.demux"]
            self.assertEqual(demux["count"], 3)
            self.assertAlmostEqual(demux["p50Ms"], 4.0, places=3)
            self.assertAlmostEqual(demux["p95Ms"], 13.0, places=3)
            self.assertAlmostEqual(payload["maxMainThreadRunningMs"], 6.8, places=3)
            self.assertEqual(payload["mainThreadRunning"]["maxSingleSliceName"], "Choreographer#doFrame 88")
            self.assertAlmostEqual(payload["criticalLockWaitShare"], 0.035, places=6)
            self.assertEqual(payload["resourceSnapshot"]["fdCount"], 92)
            self.assertEqual(payload["resourceSnapshot"]["threadCount"], 38)
            self.assertEqual(payload["resourceSnapshot"]["activeVideoDecoders"], 1)
            self.assertAlmostEqual(payload["totalPssMb"], 140.0, places=2)

            load_calls = [c for c in recorded_cmds if c[:4] == ["pico-cli", "perf", "trace", "load"]]
            self.assertEqual(len(load_calls), 1)
            self.assertIn("false", load_calls[0])
            close_calls = [c for c in recorded_cmds if c[:4] == ["pico-cli", "perf", "session", "close"]]
            self.assertEqual(close_calls, [["pico-cli", "perf", "session", "close", session_uuid]])

    def test_record_closes_session_when_query_raises_timeout_and_falls_back_to_tps(self) -> None:
        timeout_sid = "sid-timeout-cleanup"
        closed_sessions: list[str] = []

        def timeout_midway(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            if cmd[:4] == ["pico-cli", "perf", "trace", "record"]:
                Path(cmd[cmd.index("-o") + 1]).write_bytes(b"TRACE" * 64)
                return _cp(cmd, 0)
            if cmd[:4] == ["pico-cli", "perf", "trace", "load"]:
                return _cp(cmd, 0, stdout=f"[TraceLoad] Session: {timeout_sid}\n")
            if cmd[:5] == ["pico-cli", "perf", "trace", "analysis", "frame.appOverview"]:
                raise subprocess.TimeoutExpired(cmd=cmd, timeout=30.0)
            if cmd[:4] == ["pico-cli", "perf", "session", "close"]:
                closed_sessions.append(cmd[4])
                return _cp(cmd, 0)
            return _cp(cmd, 0)

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=timeout_midway),
        ):
            failed = transport.handle_verb(
                "perf-trace",
                {"action": "record", "seconds": 3, "outputDir": tmp},
                timeout_seconds=45.0,
            )
            self.assertFalse(failed["success"])
            self.assertEqual(failed["failure"]["kind"], "response-timeout")
            self.assertEqual(closed_sessions, [timeout_sid])

        def daemon_busy_fallback(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            if cmd[:4] == ["pico-cli", "perf", "trace", "record"]:
                Path(cmd[cmd.index("-o") + 1]).write_bytes(b"TRACE" * 64)
                return _cp(cmd, 0)
            if cmd[:4] == ["pico-cli", "perf", "trace", "load"]:
                return _cp(cmd, 1, stderr="EADDRINUSE: daemon port 9500 busy")
            if cmd[0] == "trace_processor_shell":
                sql = cmd[2]
                if "LIKE 'enchron.%'" in sql and "WITH app_threads" not in sql:
                    csv_out = '"name","dur_ns"\n"enchron.io.read",2500000\n"enchron.io.read",7500000\n'
                elif "WITH main_threads" in sql:
                    csv_out = (
                        '"max_quantum_ms","total_running_ms","quantum_count","max_top_slice_running_ms",'
                        '"max_slice_running_ms","max_slice_dur_ms","max_slice_name"\n'
                        '3.200000,19.500000,12,0.000000,3.200000,3.200000,"[NULL]"\n'
                    )
                else:
                    csv_out = (
                        '"critical_total_ms","critical_slice_count","contention_slice_ms",'
                        '"kernel_lock_ms","lock_wait_ms","lock_wait_share"\n'
                        "10.000000,2,0.500000,0.000000,0.500000,0.050000\n"
                    )
                return _cp(cmd, 0, stdout=csv_out)
            if "pidof" in cmd:
                return _cp(cmd, 0, stdout="14823\n")
            if "meminfo" in cmd:
                return _cp(cmd, 0, stdout=SAMPLE_MEMINFO)
            if any("/proc/14823/" in arg for arg in cmd):
                return _cp(cmd, 0, stdout="24\n")
            return _cp(cmd, 0)

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=daemon_busy_fallback),
            mock.patch.object(transport, "_probe_http_with_retry", side_effect=ConnectionRefusedError("closed")),
        ):
            fallback_res = transport.handle_verb(
                "perf-trace",
                {"action": "record", "seconds": 3, "outputDir": tmp},
                timeout_seconds=45.0,
            )
            self.assertTrue(fallback_res["success"], msg=str(fallback_res))
            p = fallback_res["payload"]
            self.assertEqual(p["queryBackend"], "trace_processor_shell")
            self.assertIsNone(p["mainThreadRunning"]["maxSingleSliceName"])
            self.assertAlmostEqual(p["maxMainThreadRunningMs"], 3.2, places=3)
            self.assertAlmostEqual(p["criticalLockWaitShare"], 0.05, places=6)
            self.assertEqual(p["enchronSlicesByName"]["enchron.io.read"]["count"], 2)
            self.assertAlmostEqual(p["enchronSlicesByName"]["enchron.io.read"]["p50Ms"], 5.0, places=3)

    def test_live_parsing_sets_fps_prop_and_returns_structured_metrics(self) -> None:
        cmds: list[list[str]] = []
        live_report = {
            "summary": {
                "appFps": {"avg": 89.8, "p50": 90.0},
                "sysFps": {"avg": 89.9, "min": 88.0, "max": 90.0, "p50": 90.0},
                "appCpu": {"avg": 18.4, "max": 24.1},
                "systemCpu": {"avg": 42.0, "max": 51.0},
                "gpuUsage": {"avg": 36.5, "max": 44.0},
                "gpuFreq": {"avg": 545, "max": 600},
                "gpuTemp": {"start": 38.0, "end": 39.5, "max": 39.5, "trend": "stable"},
            },
            "diagnosis": {"result": "PASS", "category": "NONE"},
            "rawData": [
                {"timeMs": 1000, "appFps": 90.0, "sysFps": 90.0},
                {"timeMs": 2000, "appFps": 89.5, "sysFps": 90.0},
            ],
        }

        def fake_live_run(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            cmds.append(list(cmd))
            if cmd[:4] == ["pico-cli", "perf", "live", "run"]:
                out_path = Path(cmd[cmd.index("-o") + 1])
                out_path.write_text(json.dumps(live_report), encoding="utf-8")
                return _cp(cmd, 0)
            if "meminfo" in cmd:
                return _cp(cmd, 0, stdout=SAMPLE_MEMINFO)
            if any("thermalservice" in arg for arg in cmd):
                return _cp(cmd, 0, stdout=SAMPLE_THERMAL)
            return _cp(cmd, 0)

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_live_run),
        ):
            res = transport.handle_verb(
                "perf-trace",
                {"action": "live", "seconds": 4, "outputDir": tmp},
                timeout_seconds=45.0,
            )
            self.assertTrue(res["success"], msg=str(res))
            payload = res["payload"]
            self.assertEqual(
                cmds[0],
                ["adb", "-s", "test-device-0", "shell", "setprop", "debug.sprt.fps.log", "1"],
            )
            self.assertEqual(cmds[1][:4], ["pico-cli", "perf", "live", "run"])
            self.assertIn("--save", cmds[1])
            for key in ("sysFps", "appCpu", "gpuUsage", "gpuFreq", "cpuTemp", "gpuTemp", "memPss"):
                self.assertIn(key, payload)
                self.assertIsNotNone(payload[key], msg=f"expected non-null {key}")
                self.assertEqual(payload["summary"][key], payload[key])
            self.assertAlmostEqual(payload["cpuTemp"], 44.25, places=2)
            self.assertAlmostEqual(payload["memPss"], 140.0, places=2)
            self.assertEqual(payload["sampleCount"], 2)
            self.assertEqual(len(payload["frameIntervalsMs"]), 2)

    def test_resource_snapshot_parsing_with_and_without_probe(self) -> None:
        def fake_res_run(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            if "pidof" in cmd:
                return _cp(cmd, 0, stdout="22015\n")
            if "meminfo" in cmd:
                return _cp(cmd, 0, stdout=SAMPLE_MEMINFO)
            if any("/proc/22015/fd" in arg for arg in cmd):
                return _cp(cmd, 0, stdout="0\n1\n2\n3\n4\n")
            if any("/proc/22015/task" in arg for arg in cmd):
                return _cp(cmd, 0, stdout="31\n")
            return _cp(cmd, 0)

        probe_doc = {
            "commandResult": {"ok": True},
            "playback": {
                "activeVideoDecoders": 2,
                "activeSurfaces": 3,
                "inflightSeekGeneration": 7,
            },
        }

        with (
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_res_run),
            mock.patch.object(transport, "_probe_http_with_retry", return_value=probe_doc),
        ):
            res = transport.handle_verb("perf-trace", {"action": "resource-snapshot"}, timeout_seconds=20.0)
            self.assertTrue(res["success"], msg=str(res))
            p = res["payload"]
            self.assertEqual(p["pid"], 22015)
            self.assertAlmostEqual(p["totalPssMb"], 140.0, places=2)
            self.assertAlmostEqual(p["nativeHeapMb"], 48.0, places=2)
            self.assertAlmostEqual(p["dalvikHeapMb"], 16.0, places=2)
            self.assertAlmostEqual(p["graphicsMb"], 40.0, places=2)
            self.assertEqual(p["fdCount"], 5)
            self.assertEqual(p["threadCount"], 31)
            self.assertTrue(p["probeReachable"])
            self.assertEqual(p["activeVideoDecoders"], 2)
            self.assertEqual(p["activeSurfaces"], 3)
            self.assertEqual(p["inflightSeekGeneration"], 7)

        with (
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_res_run),
            mock.patch.object(transport, "_probe_http_with_retry", side_effect=OSError("probe closed")),
        ):
            res_no_probe = transport.handle_verb(
                "perf-trace",
                {"action": "resource-snapshot", "package": "com.xiongzhipeng.enchron"},
                timeout_seconds=20.0,
            )
            self.assertTrue(res_no_probe["success"])
            p2 = res_no_probe["payload"]
            self.assertFalse(p2["probeReachable"])
            self.assertIsNone(p2["activeVideoDecoders"])
            self.assertIsNone(p2["activeSurfaces"])
            self.assertIsNone(p2["inflightSeekGeneration"])
            self.assertEqual(p2["fdCount"], 5)

        with (
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", return_value=_cp(["adb"], 1, stdout="")),
        ):
            dead = transport.handle_verb("perf-trace", {"action": "resource-snapshot"}, timeout_seconds=20.0)
            self.assertFalse(dead["success"])
            self.assertEqual(dead["failure"]["kind"], "app-not-running")

    def test_mock_service_start_applies_delay_ms_immediately(self) -> None:
        from scripts.console.service_pool import HostMockServicePool

        with tempfile.TemporaryDirectory() as tmp:
            media_dir = Path(tmp)
            (media_dir / "sample.mp4").write_bytes(b"0" * 256)
            pool = HostMockServicePool(media_dir)
            try:
                with (
                    mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
                    mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
                    mock.patch.object(transport, "_get_mock_pool", return_value=pool),
                    mock.patch.object(transport, "_run", return_value=_cp(["adb"], 0)),
                ):
                    started = transport.handle_verb(
                        "mock-service",
                        {"provider": "webdav", "action": "start", "recipe": "healthy", "delayMs": 85},
                        timeout_seconds=15.0,
                    )
                    self.assertTrue(started["success"], msg=str(started))
                    sp = started["payload"]
                    self.assertEqual(sp["delayMs"], 85)
                    self.assertEqual(sp["state"]["delayMs"], 85)

                    import base64

                    auth = base64.b64encode(b"enchron:enchron-test").decode("ascii")
                    t0 = time.perf_counter()
                    conn = http.client.HTTPConnection("127.0.0.1", sp["port"], timeout=5)
                    try:
                        conn.request("GET", "/sample.mp4", headers={"Authorization": f"Basic {auth}"})
                        resp = conn.getresponse()
                        resp.read()
                        self.assertEqual(resp.status, 200)
                    finally:
                        conn.close()
                    elapsed_ms = (time.perf_counter() - t0) * 1000.0
                    self.assertGreaterEqual(elapsed_ms, 70.0)

                    ml_started = transport.handle_verb(
                        "mock-service",
                        {
                            "provider": "moonlight",
                            "action": "start",
                            "recipe": "healthy",
                            "delayMs": 60,
                            "paired": True,
                        },
                        timeout_seconds=15.0,
                    )
                    self.assertTrue(ml_started["success"])
                    self.assertEqual(ml_started["payload"]["state"]["delayMs"], 60)
                    self.assertTrue(ml_started["payload"]["state"]["paired"])

                    transport.handle_verb(
                        "mock-service",
                        {"provider": "all", "action": "stop"},
                        timeout_seconds=15.0,
                    )
            finally:
                pool.stop_all()

    def test_backward_compatible_gfxinfo_and_spatial_trace_aliases(self) -> None:
        gfx_out = (
            "---PROFILEDATA---\n"
            "Flags,IntendedVsync,\n"
            "0,1000000000,1005000000\n"
            "0,1011110000,1016000000\n"
            "0,1022220000,1027000000\n"
            "---PROFILEDATA---\n"
        )

        def fake_gfx(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            if "gfxinfo" in cmd:
                return _cp(cmd, 0, stdout=gfx_out)
            if "meminfo" in cmd:
                return _cp(cmd, 0, stdout=SAMPLE_MEMINFO)
            return _cp(cmd, 0)

        with (
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_gfx),
        ):
            res = transport.handle_verb("perf-trace", {"action": "gfxinfo"}, timeout_seconds=20.0)
            self.assertTrue(res["success"])
            self.assertEqual(res["payload"]["source"], "gfxinfo")
            self.assertEqual(res["payload"]["sampleCount"], 2)
            self.assertEqual(res["payload"]["frameIntervalsMs"], [11.11, 11.11])
            self.assertAlmostEqual(res["payload"]["totalPssMb"], 140.0, places=2)

        spatial_loads: list[list[str]] = []

        def fake_spatial(cmd: list[str], timeout_seconds: float, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
            if cmd[:4] == ["pico-cli", "perf", "trace", "record"]:
                Path(cmd[cmd.index("-o") + 1]).write_bytes(b"TRACE" * 64)
                return _cp(cmd, 0)
            if cmd[:4] == ["pico-cli", "perf", "trace", "load"]:
                spatial_loads.append(list(cmd))
                return _cp(cmd, 0, stdout="[TraceLoad] Session: sid-spatial\n")
            if cmd[:4] == ["pico-cli", "perf", "trace", "query"]:
                return _cp(cmd, 0, stdout=json.dumps({"success": True, "data": {"rows": []}}))
            return _cp(cmd, 0, stdout="{}")

        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(transport, "toolchain_env", return_value={"PATH": "/usr/bin"}),
            mock.patch.object(transport, "resolve_device_serial", return_value="test-device-0"),
            mock.patch.object(transport, "_run", side_effect=fake_spatial),
            mock.patch.object(transport, "_probe_http_with_retry", side_effect=OSError("closed")),
        ):
            sp_res = transport.handle_verb(
                "perf-trace",
                {"action": "spatial-trace", "seconds": 3, "outputDir": tmp},
                timeout_seconds=30.0,
            )
            self.assertTrue(sp_res["success"])
            self.assertEqual(len(spatial_loads), 1)
            self.assertIn("true", spatial_loads[0])


if __name__ == "__main__":
    unittest.main()
