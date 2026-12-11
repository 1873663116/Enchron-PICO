from __future__ import annotations

import platform
from pathlib import Path

from model import MachineProfile
import transport


def probe_host(root: Path | None = None) -> MachineProfile:
    caps: set[str] = {"python"}
    if platform.system() == "Darwin":
        caps.add("mac")
    tools = transport.probe_host_tools()
    if (root and (root / "gradlew").is_file()) or tools.get("java"):
        caps.add("gradle")
    if tools.get("spatialCli"):
        caps.add("spatial-cli")
    if tools.get("traceProcessor"):
        caps.add("trace-processor")
    return MachineProfile(capabilities=frozenset(caps), target=None, physical=None)


def probe(root: Path | None = None) -> MachineProfile:
    caps: set[str] = {"python"}
    if platform.system() == "Darwin":
        caps.add("mac")
    tools = transport.probe_host_tools()
    if (root and (root / "gradlew").is_file()) or tools.get("java"):
        caps.add("gradle")
    if tools.get("spatialCli"):
        caps.add("spatial-cli")
    if tools.get("deviceBridge"):
        caps.add("device-bridge")
    if tools.get("traceProcessor"):
        caps.add("trace-processor")
    env = transport.toolchain_env()
    serial = transport.resolve_device_serial(env=env)
    physical: str | None = None
    target: str | None = None
    if serial:
        target = serial
        if serial.startswith("emulator-"):
            caps.update({"emulator", "simulator"})
        else:
            physical = serial
            caps.update({"device", "emulator", "simulator"})
        try:
            transport.ensure_probe_forward(serial, env)
            ping = transport.probe_http("ping", timeout_seconds=3.0)
            if ping.get("commandResult", {}).get("ok") is True:
                caps.add("probe")
        except Exception:
            pass
    return MachineProfile(capabilities=frozenset(caps), target=target, physical=physical)


def synthetic(name: str) -> MachineProfile:
    profiles = {
        "linux": MachineProfile(frozenset({"python"}), None),
        "host": MachineProfile(frozenset({"python", "gradle"}), None),
        "mac": MachineProfile(frozenset({"python", "mac", "gradle"}), None),
        "emulator": MachineProfile(
            frozenset({"python", "mac", "gradle", "spatial-cli", "device-bridge", "trace-processor", "emulator", "simulator", "probe"}),
            "emulator-5554",
        ),
        "device": MachineProfile(
            frozenset({"python", "mac", "gradle", "spatial-cli", "device-bridge", "trace-processor", "emulator", "simulator", "device", "probe"}),
            "pico-device-0",
            "pico-device-0",
        ),
    }
    if name not in profiles:
        raise ValueError(f"unknown synthetic machine profile: {name}")
    return profiles[name]
