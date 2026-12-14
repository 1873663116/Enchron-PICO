#!/usr/bin/env python3
from __future__ import annotations

import argparse
import hashlib
import json
import re
import xml.etree.ElementTree as ET
from pathlib import Path

LANGUAGE_TO_RES_DIR = {
    "en": "values",
    "de": "values-de",
    "fr": "values-fr",
    "ja": "values-ja",
    "ko": "values-ko",
    "ru": "values-ru",
    "zh-Hans": "values-zh-rCN",
    "zh-Hant": "values-zh-rTW",
}

APPLE_FORMAT_RE = re.compile(r"%(\d+\$)?(lld|ld|u|@)")


def convert_format_specifiers(text: str) -> str:
    def repl(match: re.Match[str]) -> str:
        pos = match.group(1) or ""
        kind = match.group(2)
        if kind == "@":
            return f"%{pos}s"
        return f"%{pos}d"

    converted = APPLE_FORMAT_RE.sub(repl, text)
    args = re.findall(r"%(?!%)(\d+\$)?[dsfg]", converted)
    if len(args) > 1 and any(a == "" for a in args):
        idx = 0

        def number_args(m: re.Match[str]) -> str:
            nonlocal idx
            idx += 1
            return f"%{idx}${m.group(1)}"

        converted = re.sub(r"%(?!%)([dsfg])", number_args, converted)
    return converted


def escape_android_xml_text(text: str) -> str:
    out = convert_format_specifiers(text)
    out = out.replace("\\", "\\\\")
    out = out.replace("\n", "\\n")
    out = out.replace("\t", "\\t")
    out = out.replace("'", "\\'")
    out = out.replace('"', '\\"')
    if out.startswith("?") or out.startswith("@"):
        out = "\\" + out
    return out


def make_android_key(prefix: str, raw_key: str, used: set[str]) -> str:
    slug = re.sub(r"[^a-zA-Z0-9]+", "_", raw_key.lower()).strip("_")
    slug = slug[:44].strip("_")
    if not slug or slug[0].isdigit():
        slug = f"k_{slug}" if slug else "entry"
    digest = hashlib.sha256(raw_key.encode("utf-8")).hexdigest()[:6]
    candidate = f"{prefix}_{slug}_{digest}"
    counter = 1
    while candidate in used:
        candidate = f"{prefix}_{slug}_{digest}_{counter}"
        counter += 1
    used.add(candidate)
    return candidate


def extract_plural_forms(loc_entry: dict) -> dict[str, str] | None:
    variations = loc_entry.get("variations")
    if not isinstance(variations, dict):
        return None
    plural = variations.get("plural")
    if not isinstance(plural, dict):
        return None
    forms: dict[str, str] = {}
    for qty, payload in plural.items():
        unit = payload.get("stringUnit") if isinstance(payload, dict) else None
        if isinstance(unit, dict) and isinstance(unit.get("value"), str):
            forms[qty] = unit["value"]
    return forms if forms else None


def extract_string_value(loc_entry: dict) -> str | None:
    unit = loc_entry.get("stringUnit")
    if isinstance(unit, dict) and isinstance(unit.get("value"), str):
        return unit["value"]
    return None


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-dir", type=Path, required=True)
    parser.add_argument("--rules", type=Path, required=True)
    parser.add_argument("--output-res", type=Path, required=True)
    parser.add_argument("--manifest-out", type=Path, required=True)
    args = parser.parse_args()

    rules = json.loads(args.rules.read_text(encoding="utf-8"))
    excluded_keys = set(rules.get("excludedKeys", []))
    target_languages = ["en"] + list(rules.get("languages", []))

    used_keys: set[str] = set()
    strings_by_lang: dict[str, list[tuple[str, str]]] = {lang: [] for lang in target_languages}
    plurals_by_lang: dict[str, list[tuple[str, dict[str, str]]]] = {lang: [] for lang in target_languages}
    manifest: list[dict] = []

    strings_by_lang["en"].append(("app_name", "Enchron"))
    for lang in target_languages:
        if lang != "en":
            strings_by_lang[lang].append(("app_name", "Enchron"))
    used_keys.add("app_name")

    catalogs = [
        ("str", args.source_dir / "Localizable.xcstrings"),
        ("plist", args.source_dir / "InfoPlist.xcstrings"),
    ]

    for prefix, catalog_path in catalogs:
        if not catalog_path.exists():
            continue
        data = json.loads(catalog_path.read_text(encoding="utf-8"))
        entries = data.get("strings", {})
        for raw_key in sorted(entries.keys()):
            if not raw_key or raw_key in excluded_keys:
                continue
            if not any(ch.isalpha() for ch in raw_key):
                continue
            item = entries[raw_key]
            if not isinstance(item, dict):
                continue
            locs = item.get("localizations", {})
            if not isinstance(locs, dict):
                locs = {}
            should_translate = item.get("shouldTranslate", True)
            if should_translate is False:
                android_key = make_android_key(prefix, raw_key, used_keys)
                for lang in target_languages:
                    strings_by_lang[lang].append((android_key, raw_key))
                manifest.append({"source": catalog_path.name, "appleKey": raw_key, "androidKey": android_key, "kind": "string"})
                continue

            en_loc = locs.get("en", {})
            en_plural = extract_plural_forms(en_loc) if isinstance(en_loc, dict) else None
            any_plural = en_plural is not None or any(
                isinstance(locs.get(l), dict) and extract_plural_forms(locs[l]) is not None
                for l in target_languages
            )

            android_key = make_android_key(prefix, raw_key, used_keys)
            if any_plural:
                base_forms = en_plural or {"one": raw_key, "other": raw_key}
                for lang in target_languages:
                    loc = locs.get(lang, {})
                    forms = extract_plural_forms(loc) if isinstance(loc, dict) else None
                    if forms:
                        resolved = forms
                    else:
                        single = extract_string_value(loc) if isinstance(loc, dict) else None
                        resolved = {"other": single} if single else base_forms
                    plurals_by_lang[lang].append((android_key, resolved))
                manifest.append({"source": catalog_path.name, "appleKey": raw_key, "androidKey": android_key, "kind": "plural"})
            else:
                en_val = (extract_string_value(en_loc) if isinstance(en_loc, dict) else None) or raw_key
                for lang in target_languages:
                    loc = locs.get(lang, {})
                    val = (extract_string_value(loc) if isinstance(loc, dict) else None) or en_val
                    strings_by_lang[lang].append((android_key, val))
                manifest.append({"source": catalog_path.name, "appleKey": raw_key, "androidKey": android_key, "kind": "string"})

    for lang in target_languages:
        res_dir = args.output_res / LANGUAGE_TO_RES_DIR[lang]
        res_dir.mkdir(parents=True, exist_ok=True)
        root = ET.Element("resources")
        for key, value in strings_by_lang[lang]:
            el = ET.SubElement(root, "string", {"name": key})
            el.text = escape_android_xml_text(value)
        for key, forms in plurals_by_lang[lang]:
            pl = ET.SubElement(root, "plurals", {"name": key})
            for qty in sorted(forms.keys()):
                item_el = ET.SubElement(pl, "item", {"quantity": qty})
                item_el.text = escape_android_xml_text(forms[qty])
        ET.indent(root, space="    ")
        tree = ET.ElementTree(root)
        tree.write(res_dir / "strings.xml", encoding="utf-8", xml_declaration=True)

    args.manifest_out.parent.mkdir(parents=True, exist_ok=True)
    args.manifest_out.write_text(json.dumps({"languages": target_languages, "count": len(manifest), "entries": manifest}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Converted {len(manifest)} entries across {len(target_languages)} languages into {args.output_res}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
