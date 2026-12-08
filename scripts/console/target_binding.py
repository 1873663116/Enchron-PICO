from __future__ import annotations

import hashlib
import os
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Protocol


DEBUG_PACKAGE = "com.xiongzhipeng.enchron.debug"
DEVICE_APK_SHA_PATH = "/data/local/tmp/.enchron_apk_sha256"
DEFAULT_DEBUG_APK_REL = "app/build/outputs/apk/debug/app-debug.apk"


class TargetDeviceOps(Protocol):
    def read_installed_sha256(self, serial: str, package: str, marker_path: str) -> str: ...
    def install_apk(self, serial: str, apk_path: Path) -> tuple[bool, str]: ...
    def write_installed_sha256(self, serial: str, marker_path: str, sha256_hex: str) -> bool: ...
    def read_device_model(self, serial: str) -> str: ...


@dataclass(frozen=True)
class TargetBinding:
    serial: str
    lane: str
    apk_path: str
    apk_sha256: str
    installed_sha256: str
    reinstalled: bool
    device_model: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "serial": self.serial,
            "lane": self.lane,
            "apkPath": self.apk_path,
            "apkSha256": self.apk_sha256,
            "installedSha256": self.installed_sha256,
            "reinstalled": self.reinstalled,
            "deviceModel": self.device_model,
        }


class TargetBindingError(RuntimeError):
    def __init__(self, kind: str, message: str, evidence: dict[str, Any] | None = None) -> None:
        super().__init__(message)
        self.kind = kind
        self.evidence = evidence or {}


def compute_file_sha256(path: Path) -> str:
    if not path.is_file():
        raise TargetBindingError("contract-mismatch", f"APK file does not exist: {path}")
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def resolve_debug_apk(root: Path, explicit: Path | str | None = None) -> Path:
    if explicit:
        return Path(explicit).resolve()
    env_apk = os.environ.get("ENCHRON_DEBUG_APK", "").strip()
    if env_apk:
        return Path(env_apk).resolve()
    return (root / DEFAULT_DEBUG_APK_REL).resolve()


def bind_and_verify_target(
    root: Path,
    serial: str,
    ops: TargetDeviceOps,
    *,
    apk_path: Path | str | None = None,
    package: str = DEBUG_PACKAGE,
    auto_install: bool = True,
) -> TargetBinding:
    if not serial:
        raise TargetBindingError("session-lost", "no online PICO emulator or device serial resolved")
    resolved_apk = resolve_debug_apk(root, apk_path)
    expected_sha = compute_file_sha256(resolved_apk)
    installed_sha = ops.read_installed_sha256(serial, package, DEVICE_APK_SHA_PATH).strip()
    reinstalled = False

    if installed_sha != expected_sha:
        if not auto_install:
            raise TargetBindingError(
                "apk-fingerprint-drift",
                f"installed APK sha256 ({installed_sha or 'none'}) does not match workspace APK ({expected_sha[:12]})",
                {
                    "serial": serial,
                    "expectedSha256": expected_sha,
                    "installedSha256": installed_sha,
                    "apkPath": str(resolved_apk),
                },
            )
        ok, detail = ops.install_apk(serial, resolved_apk)
        if not ok:
            raise TargetBindingError(
                "runner-crashed",
                f"package install failed: {detail}",
                {"serial": serial, "apkPath": str(resolved_apk)},
            )
        if not ops.write_installed_sha256(serial, DEVICE_APK_SHA_PATH, expected_sha):
            raise TargetBindingError(
                "runner-crashed",
                f"failed to persist APK sha256 marker on {serial}",
                {"serial": serial},
            )
        verified_sha = ops.read_installed_sha256(serial, package, DEVICE_APK_SHA_PATH).strip()
        if verified_sha != expected_sha:
            raise TargetBindingError(
                "apk-fingerprint-drift",
                f"post-install APK sha256 verification failed: expected {expected_sha[:12]}, got {verified_sha[:12]}",
                {"serial": serial, "expectedSha256": expected_sha, "installedSha256": verified_sha},
            )
        installed_sha = verified_sha
        reinstalled = True

    model_name = ops.read_device_model(serial).strip()
    lane = "simulator" if (serial.startswith("emulator-") or ":" in serial) else "device"
    return TargetBinding(
        serial=serial,
        lane=lane,
        apk_path=str(resolved_apk),
        apk_sha256=expected_sha,
        installed_sha256=installed_sha,
        reinstalled=reinstalled,
        device_model=model_name,
    )
