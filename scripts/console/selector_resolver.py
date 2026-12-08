from __future__ import annotations

import json
import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Any


RES_DIR_REL = "core/design-system/src/main/res"
CONTRACT_REL = ".pico/accessibility/contract.json"

LOCALE_DIR_MAP: dict[str, str] = {
    "en": "values",
    "en-US": "values",
    "zh-CN": "values-zh-rCN",
    "zh-Hans": "values-zh-rCN",
    "zh-TW": "values-zh-rTW",
    "zh-Hant": "values-zh-rTW",
    "de": "values-de",
    "de-DE": "values-de",
    "fr": "values-fr",
    "fr-FR": "values-fr",
    "ja": "values-ja",
    "ja-JP": "values-ja",
    "ko": "values-ko",
    "ko-KR": "values-ko",
    "ru": "values-ru",
    "ru-RU": "values-ru",
}

CANONICAL_LOCALES: tuple[str, ...] = ("en", "zh-CN", "zh-TW", "de", "fr", "ja", "ko", "ru")

_ANDROID_ESCAPE_RE = re.compile(r"\\([\'\"nrt\\])")


def _unescape_android_string(raw: str) -> str:
    text = raw.strip()
    if len(text) >= 2 and text[0] == '"' and text[-1] == '"':
        text = text[1:-1]

    def _sub(match: re.Match[str]) -> str:
        ch = match.group(1)
        if ch == "n":
            return "\n"
        if ch == "t":
            return "\t"
        if ch == "r":
            return "\r"
        return ch

    return _ANDROID_ESCAPE_RE.sub(_sub, text)


@dataclass(frozen=True)
class SpatialComponentEntry:
    contract_id: str
    semantic_id: str
    label: str
    actions: tuple[str, ...]


class SelectorRegistry:
    def __init__(self, root: Path) -> None:
        self.root = root
        self._strings_by_locale: dict[str, dict[str, str]] = {}
        self._components_by_id: dict[str, SpatialComponentEntry] = {}
        self._components_by_semantic: dict[str, SpatialComponentEntry] = {}
        self._load_strings()
        self._load_contract()

    def _load_strings(self) -> None:
        res_root = self.root / RES_DIR_REL
        if not res_root.is_dir():
            return
        loaded_dirs: dict[str, dict[str, str]] = {}
        for values_dir_name in sorted(set(LOCALE_DIR_MAP.values())):
            xml_path = res_root / values_dir_name / "strings.xml"
            if not xml_path.is_file():
                continue
            table: dict[str, str] = {}
            try:
                tree = ET.parse(xml_path)
                for elem in tree.getroot().findall("string"):
                    name = elem.attrib.get("name", "").strip()
                    if name:
                        table[name] = _unescape_android_string("".join(elem.itertext()))
            except ET.ParseError:
                continue
            loaded_dirs[values_dir_name] = table
        for locale, dir_name in LOCALE_DIR_MAP.items():
            if dir_name in loaded_dirs:
                self._strings_by_locale[locale] = loaded_dirs[dir_name]

    def _load_contract(self) -> None:
        contract_path = self.root / CONTRACT_REL
        if not contract_path.is_file():
            return
        try:
            doc = json.loads(contract_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return
        for comp in doc.get("components") or []:
            if not isinstance(comp, dict):
                continue
            cid = str(comp.get("contractId") or "").strip()
            sid = str(comp.get("semanticId") or "").strip()
            label = str(comp.get("label") or "").strip()
            acts = tuple(
                str(a.get("key") or "")
                for a in (comp.get("actions") or [])
                if isinstance(a, dict) and a.get("key")
            )
            entry = SpatialComponentEntry(contract_id=cid, semantic_id=sid, label=label, actions=acts)
            if cid:
                self._components_by_id[cid] = entry
            if sid:
                self._components_by_semantic[sid] = entry

    @property
    def string_keys(self) -> frozenset[str]:
        return frozenset(self._strings_by_locale.get("en", {}).keys())

    @property
    def spatial_semantic_ids(self) -> frozenset[str]:
        return frozenset(self._components_by_semantic.keys())

    @property
    def spatial_contract_ids(self) -> frozenset[str]:
        return frozenset(self._components_by_id.keys())

    def has_string(self, key: str, locale: str = "en") -> bool:
        return key in self._strings_by_locale.get(locale, {})

    def resolve_string(self, key: str, locale: str = "en", format_args: list[Any] | None = None) -> str | None:
        table = self._strings_by_locale.get(locale) or self._strings_by_locale.get("en") or {}
        raw = table.get(key)
        if raw is None:
            return None
        if not format_args:
            return raw
        rendered = raw
        for idx, val in enumerate(format_args, start=1):
            rendered = re.sub(rf"%{idx}\$[sdf]", str(val), rendered)
        if "%" in rendered:
            for val in format_args:
                rendered = re.sub(r"%[sdf]", str(val), rendered, count=1)
        return rendered

    def validate_selector_args(self, args: dict[str, Any]) -> list[str]:
        errors: list[str] = []
        str_key = args.get("stringKey")
        if isinstance(str_key, str) and str_key:
            bare = str_key[4:] if str_key.startswith("str:") else str_key
            if bare not in self.string_keys:
                errors.append(f"unknown stringKey {str_key!r}; not present in {RES_DIR_REL}/values/strings.xml")
            else:
                missing_locales = [loc for loc in CANONICAL_LOCALES if not self.has_string(bare, loc)]
                if missing_locales:
                    errors.append(f"stringKey {bare!r} missing in locales {missing_locales}")

        component = args.get("component")
        if isinstance(component, str) and component:
            bare = component[len("component:") :] if component.startswith("component:") else component
            if bare not in self._components_by_id and bare not in self._components_by_semantic:
                errors.append(f"unknown 3D component {component!r}; not registered in {CONTRACT_REL}")

        semantic_id = args.get("semanticId")
        if isinstance(semantic_id, str) and semantic_id:
            bare = semantic_id[len("semantic:") :] if semantic_id.startswith("semantic:") else semantic_id
            if bare not in self._components_by_semantic:
                errors.append(f"unregistered 3D semanticId {semantic_id!r}; not registered in {CONTRACT_REL}")

        return errors

    def resolve_runtime_args(self, args: dict[str, Any], locale: str = "en") -> dict[str, Any]:
        resolved = dict(args)
        str_key = resolved.get("stringKey")
        if isinstance(str_key, str) and str_key:
            bare = str_key[4:] if str_key.startswith("str:") else str_key
            fmt_args = resolved.get("formatArgs")
            text = self.resolve_string(bare, locale=locale, format_args=fmt_args if isinstance(fmt_args, list) else None)
            if text is None:
                raise ValueError(f"cannot resolve stringKey {str_key!r} for locale {locale!r}")
            resolved["label"] = text
        component = resolved.get("component")
        if isinstance(component, str) and component:
            bare = component[len("component:") :] if component.startswith("component:") else component
            entry = self._components_by_id.get(bare) or self._components_by_semantic.get(bare)
            if entry is None:
                raise ValueError(f"cannot resolve 3D component {component!r}")
            resolved["component"] = entry.contract_id
            if entry.semantic_id:
                resolved["semanticId"] = entry.semantic_id
        semantic_id = resolved.get("semanticId")
        if isinstance(semantic_id, str) and semantic_id.startswith("semantic:"):
            resolved["semanticId"] = semantic_id[len("semantic:") :]
        return resolved
