#!/usr/bin/env python3
from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RES_ROOT = REPO_ROOT / "app/src/main/res"
REQUIRED_DIRS = (
    "values",
    "values-de",
    "values-fr",
    "values-ja",
    "values-ko",
    "values-ru",
    "values-zh-rCN",
    "values-zh-rTW",
)


def parse_strings(xml_path: Path) -> tuple[dict[str, str], dict[str, set[str]]]:
    root = ET.parse(xml_path).getroot()
    strings: dict[str, str] = {}
    plurals: dict[str, set[str]] = {}
    for el in root.findall("string"):
        name = el.attrib.get("name", "")
        strings[name] = (el.text or "").strip()
    for el in root.findall("plurals"):
        name = el.attrib.get("name", "")
        plurals[name] = {
            item.attrib.get("quantity", "")
            for item in el.findall("item")
            if (item.text or "").strip()
        }
    return strings, plurals


def main() -> int:
    base_file = RES_ROOT / "values/strings.xml"
    if not base_file.exists():
        print("missing app/src/main/res/values/strings.xml", file=sys.stderr)
        return 1
    base_strings, base_plurals = parse_strings(base_file)
    if len(base_strings) < 100:
        print(f"expected full catalog in values/strings.xml, found only {len(base_strings)}", file=sys.stderr)
        return 1

    violations: list[str] = []
    for dirname in REQUIRED_DIRS:
        xml_path = RES_ROOT / dirname / "strings.xml"
        if not xml_path.exists():
            violations.append(f"missing {xml_path.relative_to(REPO_ROOT)}")
            continue
        strings, plurals = parse_strings(xml_path)
        for key in sorted(base_strings.keys()):
            if not strings.get(key):
                violations.append(f"{dirname}: missing or empty string '{key}'")
        for key in sorted(base_plurals.keys()):
            if not plurals.get(key):
                violations.append(f"{dirname}: missing or empty plurals '{key}'")

    if violations:
        print("\n".join(violations[:40]), file=sys.stderr)
        return 1
    print(f"PASS verify_localization_coverage ({len(base_strings)} strings, {len(base_plurals)} plurals x {len(REQUIRED_DIRS)} locales)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
