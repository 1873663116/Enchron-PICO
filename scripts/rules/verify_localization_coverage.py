#!/usr/bin/env python3
from __future__ import annotations

import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RES_ROOT = REPO_ROOT / "core/design-system/src/main/res"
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

R_STRING_RE = re.compile(r"\bR\.string\.([A-Za-z0-9_]+)")
R_PLURALS_RE = re.compile(r"\bR\.plurals\.([A-Za-z0-9_]+)")
XML_STRING_REF_RE = re.compile(r"@string/([A-Za-z0-9_]+)")
TEXT_CALL_RE = re.compile(r"(?<![A-Za-z0-9_])Text\s*\(")
NAMED_UI_PARAM_RE = re.compile(r"\b(title|subtitle|label|placeholder|supportingText)\s*=\s*")
ANIMATION_CALL_RE = re.compile(
    r"\b(?:AnimatedContent|Crossfade|animate[A-Za-z0-9_]*AsState|animateFloat|rememberInfiniteTransition|updateTransition)\s*\($"
)
WORD_RE = re.compile(r"[A-Za-z]{2,}|[\u4e00-\u9fff]")
JAVA_FMT_RE = re.compile(r"%(?:(\d+)\$)?([-+# 0,(<]*)(\d+)?(\.\d+)?([a-zA-Z%])")
VALID_JAVA_CONVERSIONS = frozenset("bBhHsScCdoxXeEfgGaAtT%n")
CJK_KANA_HANGUL_RE = re.compile(r"[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]")
KANA_HANGUL_RE = re.compile(r"[\u3040-\u30ff\uac00-\ud7af]")
NON_LATIN_LOCALES = frozenset({"values-zh-rCN", "values-zh-rTW", "values-ja", "values-ko", "values-ru"})
NO_CJK_LOCALES = frozenset({"values", "values-de", "values-fr", "values-ru"})
PROPER_NOUN_ALLOWLIST = frozenset(
    {
        "Enchron",
        "Emby",
        "Plex",
        "Jellyfin",
        "Moonlight",
        "WebDAV",
        "SMB",
        "Discord",
        "HDR",
        "AD",
        "SDH",
        "OK",
        "Steam Big Picture",
        "X-Plex-Token",
        "%1$dch · %2$s",
        "%1$s · %2$d×%3$d @ %4$sfps · %5$s · %6$s",
        "%1$d×%2$d · %3$d fps",
        "%1$s · %2$d MB",
    }
)
TRAD_SIMP_PAIRS = (
    ("体", "體"), ("个", "個"), ("为", "為"), ("这", "這"), ("进", "進"), ("开", "開"), ("关", "關"),
    ("连", "連"), ("选", "選"), ("择", "擇"), ("设", "設"), ("应", "應"), ("档", "檔"), ("资", "資"),
    ("网", "網"), ("预", "預"), ("视", "視"), ("装", "裝"), ("画", "畫"), ("声", "聲"), ("频", "頻"),
    ("码", "碼"), ("轨", "軌"), ("条", "條"), ("与", "與"), ("从", "從"), ("显", "顯"), ("页", "頁"),
    ("无", "無"), ("对", "對"), ("时", "時"), ("问", "問"), ("确", "確"), ("认", "認"), ("载", "載"),
    ("删", "刪"), ("并", "並"), ("还", "還"), ("让", "讓"), ("经", "經"), ("给", "給"), ("长", "長"),
    ("间", "間"), ("过", "過"), ("头", "頭"), ("机", "機"), ("图", "圖"), ("标", "標"), ("盘", "盤"),
    ("库", "庫"), ("录", "錄"), ("错", "錯"), ("误", "誤"), ("败", "敗"), ("闭", "閉"), ("启", "啟"),
    ("动", "動"), ("态", "態"), ("围", "圍"), ("单", "單"), ("双", "雙"), ("击", "擊"), ("备", "備"),
    ("护", "護"), ("证", "證"), ("书", "書"), ("户", "戶"), ("号", "號"), ("处", "處"), ("储", "儲"),
    ("隐", "隱"), ("暂", "暫"), ("断", "斷"), ("续", "續"),
)
TRAD_ONLY_CHARS = frozenset(t for _, t in TRAD_SIMP_PAIRS)
SIMP_ONLY_CHARS = frozenset(s for s, _ in TRAD_SIMP_PAIRS)


def parse_strings_full(xml_path: Path) -> tuple[dict[str, str], dict[str, dict[str, str]]]:
    root = ET.parse(xml_path).getroot()
    strings: dict[str, str] = {}
    plurals: dict[str, dict[str, str]] = {}
    for el in root.findall("string"):
        name = el.attrib.get("name", "")
        strings[name] = (el.text or "").strip()
    for el in root.findall("plurals"):
        name = el.attrib.get("name", "")
        plurals[name] = {
            item.attrib.get("quantity", ""): (item.text or "").strip()
            for item in el.findall("item")
            if (item.text or "").strip()
        }
    return strings, plurals


def _unescape_android_xml(text: str) -> str:
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        if text[i] == "\\" and i + 1 < n:
            nxt = text[i + 1]
            if nxt == "n":
                out.append("\n")
            elif nxt == "t":
                out.append("\t")
            else:
                out.append(nxt)
            i += 2
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def _expected_format_arity(text: str) -> int:
    unescaped = _unescape_android_xml(text)
    max_idx = -1
    auto_idx = 0
    for m in JAVA_FMT_RE.finditer(unescaped):
        conv = m.group(5)
        if conv in ("%", "n"):
            continue
        if m.group(1):
            idx = int(m.group(1)) - 1
        else:
            idx = auto_idx
            auto_idx += 1
        if idx > max_idx:
            max_idx = idx
    return max_idx + 1


def _split_top_level_args(body: str) -> list[str]:
    args: list[str] = []
    cur: list[str] = []
    dp = db = dk = 0
    in_str = False
    esc = False
    for ch in body:
        if in_str:
            cur.append(ch)
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
            cur.append(ch)
        elif ch == "(":
            dp += 1
            cur.append(ch)
        elif ch == ")":
            dp -= 1
            cur.append(ch)
        elif ch == "{":
            db += 1
            cur.append(ch)
        elif ch == "}":
            db -= 1
            cur.append(ch)
        elif ch == "[":
            dk += 1
            cur.append(ch)
        elif ch == "]":
            dk -= 1
            cur.append(ch)
        elif ch == "," and dp == 0 and db == 0 and dk == 0:
            args.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    tail = "".join(cur).strip()
    if tail:
        args.append(tail)
    return args


def check_callsite_format_arity(
    repo_root: Path,
    base_strings: dict[str, str],
    base_plurals_full: dict[str, dict[str, str]],
) -> list[str]:
    violations: list[str] = []
    call_re = re.compile(r"\b(pluralStringResource|stringResource|getString|getQuantityString)\s*\(")
    for kt in _iter_product_kotlin_files(repo_root):
        text = kt.read_text(encoding="utf-8", errors="ignore")
        rel = kt.relative_to(repo_root).as_posix()
        for m in call_re.finditer(text):
            fn = m.group(1)
            body = _extract_balanced_call_body(text, m.end(), max_len=2000)
            args = _split_top_level_args(body)
            if not args:
                continue
            keys = re.findall(r"R\.(string|plurals)\.([A-Za-z0-9_]+)", args[0])
            if not keys:
                continue
            passed = len(args) - (2 if fn in ("pluralStringResource", "getQuantityString") else 1)
            lineno = text[: m.start()].count("\n") + 1
            for kind, key in keys:
                if kind == "string":
                    expected = _expected_format_arity(base_strings.get(key, ""))
                else:
                    forms = base_plurals_full.get(key, {})
                    ref = forms.get("other") or next(iter(forms.values()), "")
                    expected = _expected_format_arity(ref)
                if passed != expected:
                    violations.append(
                        f"{rel}:{lineno}: {fn}(R.{kind}.{key}) passes {passed} format args, expected {expected}"
                    )
    return violations


def _extract_java_format_specifiers(text: str) -> tuple[list[str], list[str]]:
    specs: list[str] = []
    errors: list[str] = []
    pos = 0
    while True:
        idx = text.find("%", pos)
        if idx == -1:
            break
        m = JAVA_FMT_RE.match(text, idx)
        if not m:
            errors.append(f"unescaped '%' at index {idx}")
            pos = idx + 1
            continue
        conv = m.group(5)
        if conv not in VALID_JAVA_CONVERSIONS:
            errors.append(f"invalid Java format specifier '{m.group(0)}'")
        elif conv != "%":
            specs.append(m.group(0))
        pos = m.end()
    return sorted(specs), errors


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


def _resolve_res_root(repo_root: Path) -> Path:
    ds_root = repo_root / "core/design-system/src/main/res"
    if (ds_root / "values/strings.xml").is_file():
        return ds_root
    return repo_root / "app/src/main/res"


def _iter_product_kotlin_files(repo_root: Path) -> list[Path]:
    roots: list[Path] = [repo_root / "app/src/main/kotlin"]
    for parent in ("core", "feature", "scene"):
        p = repo_root / parent
        if p.is_dir():
            roots.extend(sorted(p.glob("*/src/main/kotlin")))
    files: list[Path] = []
    for root in roots:
        if not root.is_dir():
            continue
        for kt in sorted(root.rglob("*.kt")):
            rel = kt.relative_to(repo_root).as_posix()
            if "/test/" in rel or "/androidTest/" in rel or "/build/" in rel or "/src/debug/" in rel:
                continue
            files.append(kt)
    return files


def _skip_kotlin_string(text: str, quote_pos: int, limit: int) -> int:
    i = quote_pos + 1
    esc = False
    while i < limit:
        ch = text[i]
        if esc:
            esc = False
            i += 1
            continue
        if ch == "\\":
            esc = True
            i += 1
            continue
        if ch == "$" and i + 1 < limit and text[i + 1] == "{":
            i += 2
            brace_depth = 1
            while i < limit and brace_depth > 0:
                c2 = text[i]
                if c2 == '"':
                    i = _skip_kotlin_string(text, i, limit)
                    continue
                if c2 == "{":
                    brace_depth += 1
                elif c2 == "}":
                    brace_depth -= 1
                i += 1
            continue
        if ch == '"':
            return i + 1
        i += 1
    return limit


def _extract_balanced_call_body(text: str, open_paren_end: int, max_len: int = 1200) -> str:
    depth = 1
    i = open_paren_end
    limit = min(len(text), open_paren_end + max_len)
    while i < limit and depth > 0:
        ch = text[i]
        if ch == '"':
            i = _skip_kotlin_string(text, i, limit)
            continue
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        i += 1
    return text[open_paren_end : max(open_paren_end, i - 1)]


def _extract_arg_expression(text: str, start_idx: int, max_len: int = 500) -> str:
    depth_paren = 0
    depth_brace = 0
    depth_bracket = 0
    i = start_idx
    limit = min(len(text), start_idx + max_len)
    while i < limit:
        ch = text[i]
        if ch == '"':
            i = _skip_kotlin_string(text, i, limit)
            continue
        if ch == "(":
            depth_paren += 1
        elif ch == ")":
            if depth_paren == 0 and depth_brace == 0 and depth_bracket == 0:
                break
            depth_paren = max(0, depth_paren - 1)
        elif ch == "{":
            if depth_paren == 0 and depth_brace == 0 and depth_bracket == 0 and i == start_idx:
                return ""
            depth_brace += 1
        elif ch == "}":
            if depth_paren == 0 and depth_brace == 0 and depth_bracket == 0:
                break
            depth_brace = max(0, depth_brace - 1)
        elif ch == "[":
            depth_bracket += 1
        elif ch == "]":
            depth_bracket = max(0, depth_bracket - 1)
        elif ch == "," and depth_paren == 0 and depth_brace == 0 and depth_bracket == 0:
            break
        i += 1
    return text[start_idx:i]


def _is_inside_animation_call(text: str, pos: int) -> bool:
    depth = 0
    in_str = False
    i = pos - 1
    limit = max(0, pos - 900)
    while i >= limit:
        ch = text[i]
        if ch == '"' and (i == 0 or text[i - 1] != "\\"):
            in_str = not in_str
        elif not in_str:
            if ch == ")":
                depth += 1
            elif ch == "(":
                if depth == 0:
                    prefix = text[max(0, i - 48) : i + 1]
                    return bool(ANIMATION_CALL_RE.search(prefix))
                depth -= 1
        i -= 1
    return False


def _strip_kotlin_interpolations_and_formats(literal: str) -> str:
    cleaned = re.sub(r"\$\{[^}]*\}", "", literal)
    cleaned = re.sub(r"\$[A-Za-z_]\w*", "", cleaned)
    cleaned = re.sub(r"%(?:\d+\$)?[-+#0-9.]*[a-zA-Z]", "", cleaned)
    return cleaned


def _is_user_visible_string_literal(literal: str) -> bool:
    cleaned = _strip_kotlin_interpolations_and_formats(literal)
    return bool(WORD_RE.search(cleaned))


def _extract_string_literals(expr: str) -> list[str]:
    out: list[str] = []
    i = 0
    n = len(expr)
    while i < n:
        if expr[i] == '"':
            end = _skip_kotlin_string(expr, i, n)
            out.append(expr[i + 1 : max(i + 1, end - 1)])
            i = end
        else:
            i += 1
    return out


def _strip_string_resource_calls(expr: str) -> str:
    out: list[str] = []
    i = 0
    n = len(expr)
    pat = re.compile(r"\b(?:plural)?stringResource\s*\(")
    while i < n:
        m = pat.search(expr, i)
        if not m:
            out.append(expr[i:])
            break
        out.append(expr[i : m.start()])
        body = _extract_balanced_call_body(expr, m.end(), max_len=n)
        i = min(n, m.end() + len(body) + 1)
    return "".join(out)


def scan_hardcoded_ui_literals(repo_root: Path) -> list[tuple[str, int, str, str]]:
    findings: list[tuple[str, int, str, str]] = []
    for kt in _iter_product_kotlin_files(repo_root):
        text = kt.read_text(encoding="utf-8", errors="ignore")
        if "@Composable" not in text:
            continue
        rel = kt.relative_to(repo_root).as_posix()
        seen_positions: set[tuple[int, str]] = set()

        for m in TEXT_CALL_RE.finditer(text):
            body = _extract_balanced_call_body(text, m.end())
            text_param = re.search(r"\btext\s*=\s*", body)
            if text_param:
                expr = _extract_arg_expression(body, text_param.end())
            else:
                expr = _extract_arg_expression(body, 0)
            expr_stripped = _strip_string_resource_calls(expr)
            lineno = text[: m.start()].count("\n") + 1
            for lit in _extract_string_literals(expr_stripped):
                if _is_user_visible_string_literal(lit):
                    key = (lineno, lit)
                    if key not in seen_positions:
                        seen_positions.add(key)
                        findings.append((rel, lineno, "Text", lit))

        for m in NAMED_UI_PARAM_RE.finditer(text):
            param = m.group(1)
            line_start = text.rfind("\n", 0, m.start()) + 1
            before_on_line = text[line_start : m.start()]
            if re.search(r"\b(?:val|var)\s+$", before_on_line):
                continue
            if param == "label" and _is_inside_animation_call(text, m.start()):
                continue
            ws_end = m.end()
            while ws_end < len(text) and text[ws_end] in " \t":
                ws_end += 1
            if ws_end < len(text) and text[ws_end] == "{":
                continue
            expr = _extract_arg_expression(text, ws_end)
            if not expr:
                continue
            if "testTag" in expr:
                continue
            expr_stripped = _strip_string_resource_calls(expr)
            lineno = text[: m.start()].count("\n") + 1
            for lit in _extract_string_literals(expr_stripped):
                if _is_user_visible_string_literal(lit):
                    key = (lineno, lit)
                    if key not in seen_positions:
                        seen_positions.add(key)
                        findings.append((rel, lineno, param, lit))

    return findings


def measure_usage_metrics(repo_root: Path) -> dict[str, int]:
    res_root = _resolve_res_root(repo_root)
    base_file = res_root / "values/strings.xml"
    if not base_file.is_file():
        return {"unusedKeys": 0, "hardcodedLiterals": 0, "totalKeys": 0}

    base_strings, base_plurals = parse_strings(base_file)
    used_strings: set[str] = set()
    used_plurals: set[str] = set()

    for kt in _iter_product_kotlin_files(repo_root):
        text = kt.read_text(encoding="utf-8", errors="ignore")
        used_strings.update(R_STRING_RE.findall(text))
        used_plurals.update(R_PLURALS_RE.findall(text))

    manifest_xml = repo_root / "app/src/main/AndroidManifest.xml"
    if manifest_xml.is_file():
        used_strings.update(XML_STRING_REF_RE.findall(manifest_xml.read_text(encoding="utf-8", errors="ignore")))

    unused_strings = set(base_strings.keys()) - used_strings
    unused_plurals = set(base_plurals.keys()) - used_plurals
    hardcoded = scan_hardcoded_ui_literals(repo_root)
    return {
        "unusedKeys": len(unused_strings) + len(unused_plurals),
        "hardcodedLiterals": len(hardcoded),
        "totalKeys": len(base_strings) + len(base_plurals),
    }


def _resolve_upstream_xcstrings(repo_root: Path) -> Path | None:
    candidates: list[Path] = []
    env_root = os.environ.get("ENCHRON_UPSTREAM_ROOT")
    if env_root:
        candidates.append(Path(env_root) / "Apps/Enchron/Resources/Localizable.xcstrings")
    candidates.append(repo_root.parent / "Enchron/Apps/Enchron/Resources/Localizable.xcstrings")
    candidates.append(Path("/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron/Apps/Enchron/Resources/Localizable.xcstrings"))
    for c in candidates:
        if c.is_file():
            return c
    return None


def main() -> int:
    res_root = _resolve_res_root(REPO_ROOT)
    base_file = res_root / "values/strings.xml"
    if not base_file.exists():
        print("missing core/design-system/src/main/res/values/strings.xml", file=sys.stderr)
        return 1
    base_strings, base_plurals_full = parse_strings_full(base_file)
    base_plurals = {k: set(v.keys()) for k, v in base_plurals_full.items()}
    if len(base_strings) < 100:
        print(f"expected full catalog in values/strings.xml, found only {len(base_strings)}", file=sys.stderr)
        return 1

    violations: list[str] = []
    base_string_specs: dict[str, list[str]] = {}
    base_plural_specs: dict[str, list[str]] = {}
    for key, val in sorted(base_strings.items()):
        specs, errs = _extract_java_format_specifiers(val)
        base_string_specs[key] = specs
        for err in errs:
            violations.append(f"values: string '{key}' {err}")
    for key, forms in sorted(base_plurals_full.items()):
        ref_val = forms.get("other") or next(iter(forms.values()), "")
        specs, errs = _extract_java_format_specifiers(ref_val)
        base_plural_specs[key] = specs
        for qty, val in sorted(forms.items()):
            q_specs, q_errs = _extract_java_format_specifiers(val)
            for err in q_errs:
                violations.append(f"values: plurals '{key}[{qty}]' {err}")
            if q_specs != specs:
                violations.append(f"values: plurals '{key}[{qty}]' format mismatch {q_specs} != {specs}")

    for dirname in REQUIRED_DIRS:
        xml_path = res_root / dirname / "strings.xml"
        if not xml_path.exists():
            violations.append(f"missing {xml_path.relative_to(REPO_ROOT)}")
            continue
        strings, plurals_full = parse_strings_full(xml_path)
        for key in sorted(base_strings.keys()):
            val = strings.get(key)
            if not val:
                violations.append(f"{dirname}: missing or empty string '{key}'")
                continue
            specs, errs = _extract_java_format_specifiers(val)
            for err in errs:
                violations.append(f"{dirname}: string '{key}' {err}")
            if specs != base_string_specs[key]:
                violations.append(
                    f"{dirname}: string '{key}' format mismatch {specs} != {base_string_specs[key]}"
                )
            if dirname in NO_CJK_LOCALES and CJK_KANA_HANGUL_RE.search(val):
                violations.append(f"{dirname}: string '{key}' contains unexpected CJK/Kana/Hangul")
            if dirname in ("values-zh-rCN", "values-zh-rTW") and KANA_HANGUL_RE.search(val):
                violations.append(f"{dirname}: string '{key}' contains unexpected Kana/Hangul")
            if dirname == "values-zh-rCN" and (set(val) & TRAD_ONLY_CHARS):
                violations.append(f"{dirname}: string '{key}' contains Traditional-only characters")
            if dirname == "values-zh-rTW" and (set(val) & SIMP_ONLY_CHARS):
                violations.append(f"{dirname}: string '{key}' contains Simplified-only characters")
            if (
                dirname in NON_LATIN_LOCALES
                and val == base_strings[key]
                and re.search(r"[A-Za-z]{2,}", val)
                and val not in PROPER_NOUN_ALLOWLIST
            ):
                violations.append(f"{dirname}: string '{key}' appears untranslated ({val!r})")
        for key in sorted(base_plurals.keys()):
            forms = plurals_full.get(key)
            if not forms:
                violations.append(f"{dirname}: missing or empty plurals '{key}'")
                continue
            for qty, val in sorted(forms.items()):
                specs, errs = _extract_java_format_specifiers(val)
                for err in errs:
                    violations.append(f"{dirname}: plurals '{key}[{qty}]' {err}")
                if specs != base_plural_specs[key]:
                    violations.append(
                        f"{dirname}: plurals '{key}[{qty}]' format mismatch {specs} != {base_plural_specs[key]}"
                    )
                if dirname in NON_LATIN_LOCALES and val == base_plurals_full[key].get("other"):
                    violations.append(f"{dirname}: plurals '{key}[{qty}]' appears untranslated ({val!r})")

    manifest_path = REPO_ROOT / "config/localization_manifest.json"
    manifest_apple_keys: set[str] = set()
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        for entry in manifest.get("entries", []):
            if not isinstance(entry, dict):
                continue
            ak = str(entry.get("androidKey") or "")
            kind = str(entry.get("kind") or "string")
            if entry.get("source") == "Localizable.xcstrings" and entry.get("appleKey"):
                manifest_apple_keys.add(str(entry["appleKey"]))
            if kind == "plural":
                if ak not in base_plurals:
                    violations.append(f"manifest plural '{ak}' missing from values/strings.xml")
            else:
                if ak not in base_strings:
                    violations.append(f"manifest string '{ak}' missing from values/strings.xml")

    xc_path = _resolve_upstream_xcstrings(REPO_ROOT)
    if xc_path is not None:
        xc_doc = json.loads(xc_path.read_text(encoding="utf-8"))
        base_values_lower = {v.lower() for v in base_strings.values()}
        for raw_key in sorted((xc_doc.get("strings") or {}).keys()):
            if not raw_key or not any(ch.isalpha() for ch in raw_key):
                continue
            if raw_key in manifest_apple_keys:
                continue
            if raw_key.lower() in base_values_lower:
                continue
            violations.append(f"upstream Localizable.xcstrings key missing in catalog: {raw_key!r}")

    violations.extend(check_callsite_format_arity(REPO_ROOT, base_strings, base_plurals_full))

    if violations:
        print("\n".join(violations[:40]), file=sys.stderr)
        return 1

    metrics = measure_usage_metrics(REPO_ROOT)
    print(
        f"PASS verify_localization_coverage ({len(base_strings)} strings, {len(base_plurals)} plurals x {len(REQUIRED_DIRS)} locales; "
        f"unusedKeys={metrics['unusedKeys']}, hardcodedLiterals={metrics['hardcodedLiterals']})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
