#!/usr/bin/env python3
from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


def main() -> int:
    violations: list[str] = []
    manifest = REPO_ROOT / "app/src/main/AndroidManifest.xml"
    net_cfg = REPO_ROOT / "app/src/main/res/xml/network_security_config.xml"
    policy_kt = REPO_ROOT / "core/media-source/src/main/kotlin/com/xiongzhipeng/enchron/mediasource/MediaSourceContracts.kt"

    if not manifest.exists():
        violations.append("missing app/src/main/AndroidManifest.xml")
    else:
        txt = manifest.read_text(encoding="utf-8")
        if 'android:networkSecurityConfig="@xml/network_security_config"' not in txt:
            violations.append("app/src/main/AndroidManifest.xml missing networkSecurityConfig binding")
        if 'android:allowBackup="false"' not in txt:
            violations.append("app/src/main/AndroidManifest.xml must disable allowBackup")

    if not net_cfg.exists():
        violations.append("missing app/src/main/res/xml/network_security_config.xml")
    else:
        root = ET.parse(net_cfg).getroot()
        base = root.find("base-config")
        if base is None or base.attrib.get("cleartextTrafficPermitted") != "true":
            violations.append("network_security_config.xml must permit cleartext for LAN/CGNAT servers")

    if not policy_kt.exists() or "CleartextExposurePolicy" not in policy_kt.read_text(encoding="utf-8"):
        violations.append("missing CleartextExposurePolicy in :core:media-source")

    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print("PASS verify_network_security_config")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
