#!/usr/bin/env python3

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
import os
from pathlib import Path
import re
import sys


DEFAULT_REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
PRODUCTION_SOURCE_ROOTS = (
    Path("app/src/main"),
    Path("core"),
    Path("feature"),
)
RAW_GLASS_OWNER = Path(
    "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronTheme.kt"
)
RAW_GLASS_CALLEE = "backgroundMaterial"
WRAPPER_CALLEES = (
    "enchronWindowGlass",
    "enchronGlassPanel",
    "enchronThickMaterialSurface",
)
FORBIDDEN_HARDCODED_GLASS_SYMBOLS = (
    "enchronDarkGlassPanel",
    "darkGlassPanel",
    "darkGlassPill",
    "darkGlassCircle",
    "darkGlassTransparent",
    "titleWellFill",
)


@dataclass(frozen=True, order=True)
class WrapperCallIdentity:
    path: Path
    enclosing_function: str
    callee: str


ALLOWED_WRAPPER_CALLS = Counter(
    {
        WrapperCallIdentity(
            path=Path(
                "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt"
            ),
            enclosing_function="EnchronFloatingGlassCircleButton",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt"
            ),
            enclosing_function="AnchoredMenuPanel",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt"
            ),
            enclosing_function="EnchronPrecisionTimeline",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "core/design-system/src/main/kotlin/com/xiongzhipeng/enchron/designsystem/EnchronSpatialComponents.kt"
            ),
            enclosing_function="EnchronEnvironmentMiniControls",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"
            ),
            enclosing_function="PlayerDeveloperStatsHud",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"
            ),
            enclosing_function="PlaybackSurfaceSeekFeedbackOverlay",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"
            ),
            enclosing_function="PlaybackMorphingDeckShell",
            callee="enchronGlassPanel",
        ): 1,
        WrapperCallIdentity(
            path=Path(
                "feature/playback/src/main/kotlin/com/xiongzhipeng/enchron/playback/PlaybackControlsUi.kt"
            ),
            enclosing_function="PlaybackMediaInfoWell",
            callee="enchronThickMaterialSurface",
        ): 1,
    }
)


@dataclass(frozen=True)
class FunctionRegion:
    name: str
    start: int
    end: int


@dataclass(frozen=True)
class SourceCall:
    path: Path
    line: int
    callee: str
    enclosing_function: str | None

    @property
    def wrapper_identity(self) -> WrapperCallIdentity | None:
        if self.callee not in WRAPPER_CALLEES or self.enclosing_function is None:
            return None
        return WrapperCallIdentity(self.path, self.enclosing_function, self.callee)


@dataclass(frozen=True, order=True)
class Violation:
    path: Path
    line: int
    rule: str
    message: str

    def diagnostic(self) -> str:
        return f"{self.path}:{self.line}: error: [{self.rule}] {self.message}"


RAW_CALL_PATTERN = re.compile(r"\.\s*backgroundMaterial\s*\(")
WRAPPER_CALL_PATTERN = re.compile(
    r"\.\s*(?P<callee>enchronWindowGlass|enchronGlassPanel|enchronThickMaterialSurface)\s*\("
)
FORBIDDEN_SYMBOL_PATTERN = re.compile(
    r"\b(?P<symbol>" + "|".join(FORBIDDEN_HARDCODED_GLASS_SYMBOLS) + r")\b"
)
ANY_GLASS_TOKEN_PATTERN = re.compile(
    r"\b(?:"
    + "|".join((RAW_GLASS_CALLEE, *WRAPPER_CALLEES, *FORBIDDEN_HARDCODED_GLASS_SYMBOLS))
    + r")\b"
)
FUN_DECLARATION_PATTERN = re.compile(
    r"\bfun\s+(?:<[^>]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_.]*\.)?(?P<name>[A-Za-z_][A-Za-z0-9_]*)\s*\(",
    flags=re.MULTILINE,
)
_FUN_LINE_PREFIX_PATTERN = re.compile(r"\bfun\s+(?:<[^>]+>\s+)?[A-Za-z_][A-Za-z0-9_.]*$")
_NONCODE_TOKEN_PATTERN = re.compile(r'//[^\n]*|/\*|"""|"')
_BLOCK_COMMENT_TOKEN_PATTERN = re.compile(r"/\*|\*/")
_STRING_END_PATTERN = re.compile(r'\\.|"', re.DOTALL)
_NON_NEWLINE_PATTERN = re.compile(r"[^\n]")
_EXCLUDED_DIRS = frozenset({"test", "androidTest", "debug", "build", ".gradle", ".cxx"})


def _mask_preserving_newlines(segment: str) -> str:
    if "\n" not in segment:
        return " " * len(segment)
    return _NON_NEWLINE_PATTERN.sub(" ", segment)


def mask_kotlin_noncode(source: str) -> str:
    if _NONCODE_TOKEN_PATTERN.search(source) is None:
        return source
    parts: list[str] = []
    index = 0
    length = len(source)

    while index < length:
        match = _NONCODE_TOKEN_PATTERN.search(source, index)
        if match is None:
            parts.append(source[index:])
            break
        start = match.start()
        if start > index:
            parts.append(source[index:start])
        token = match.group(0)
        if token.startswith("//"):
            parts.append(" " * len(token))
            index = match.end()
        elif token == "/*":
            depth = 1
            cursor = match.end()
            while cursor < length and depth:
                bm = _BLOCK_COMMENT_TOKEN_PATTERN.search(source, cursor)
                if bm is None:
                    cursor = length
                    break
                if bm.group(0) == "/*":
                    depth += 1
                else:
                    depth -= 1
                cursor = bm.end()
            parts.append(_mask_preserving_newlines(source[start:cursor]))
            index = cursor
        elif token == '"""':
            end_pos = source.find('"""', match.end())
            cursor = (end_pos + 3) if end_pos != -1 else length
            parts.append(_mask_preserving_newlines(source[start:cursor]))
            index = cursor
        else:
            cursor = match.end()
            while cursor < length:
                sm = _STRING_END_PATTERN.search(source, cursor)
                if sm is None:
                    cursor = length
                    break
                if sm.group(0) == '"':
                    cursor = sm.end()
                    break
                cursor = sm.end()
            parts.append(_mask_preserving_newlines(source[start:cursor]))
            index = cursor

    return "".join(parts)


def function_regions(masked_source: str) -> tuple[FunctionRegion, ...]:
    regions: list[FunctionRegion] = []
    length = len(masked_source)

    for declaration in FUN_DECLARATION_PATTERN.finditer(masked_source):
        paren_depth = 0
        cursor = declaration.end() - 1
        while cursor < length:
            ch = masked_source[cursor]
            if ch == "(":
                paren_depth += 1
            elif ch == ")":
                paren_depth -= 1
                if paren_depth == 0:
                    cursor += 1
                    break
            cursor += 1

        opening_brace = None
        while cursor < length:
            ch = masked_source[cursor]
            if ch == "{":
                opening_brace = cursor
                break
            if ch == "=":
                break
            cursor += 1

        if opening_brace is None:
            continue

        brace_depth = 0
        for index in range(opening_brace, length):
            ch = masked_source[index]
            if ch == "{":
                brace_depth += 1
            elif ch == "}":
                brace_depth -= 1
                if brace_depth == 0:
                    regions.append(
                        FunctionRegion(
                            name=declaration.group("name"),
                            start=opening_brace,
                            end=index,
                        )
                    )
                    break

    return tuple(regions)


def enclosing_function(offset: int, regions: tuple[FunctionRegion, ...]) -> str | None:
    containing = [region for region in regions if region.start < offset < region.end]
    if not containing:
        return None
    return min(containing, key=lambda region: region.end - region.start).name


def _may_contain_glass_token(source: str) -> bool:
    return (
        "Glass" in source
        or "backgroundMaterial" in source
        or "ThickMaterial" in source
        or "titleWellFill" in source
    )


def inspect_source(path: Path, source: str) -> tuple[tuple[SourceCall, ...], list[Violation]]:
    if not _may_contain_glass_token(source) or ANY_GLASS_TOKEN_PATTERN.search(source) is None:
        return (), []
    masked_source = mask_kotlin_noncode(source)
    calls: list[SourceCall] = []
    violations: list[Violation] = []

    for match in FORBIDDEN_SYMBOL_PATTERN.finditer(masked_source):
        symbol = match.group("symbol")
        line = masked_source.count("\n", 0, match.start()) + 1
        violations.append(
            Violation(
                path=path,
                line=line,
                rule="hardcoded-panel-background",
                message=(
                    f"{symbol} is forbidden; use PICO OS 6 native system materials "
                    "(enchronGlassPanel / enchronThickMaterialSurface / EnchronVibrant)"
                ),
            )
        )

    raw_matches = list(RAW_CALL_PATTERN.finditer(masked_source))
    wrapper_matches = []
    for match in WRAPPER_CALL_PATTERN.finditer(masked_source):
        line_start = masked_source.rfind("\n", 0, match.start()) + 1
        line_prefix = masked_source[line_start:match.start()]
        if _FUN_LINE_PREFIX_PATTERN.search(line_prefix):
            continue
        wrapper_matches.append(match)

    if raw_matches or wrapper_matches:
        regions = function_regions(masked_source)
        for match in raw_matches:
            calls.append(
                SourceCall(
                    path=path,
                    line=masked_source.count("\n", 0, match.start()) + 1,
                    callee=RAW_GLASS_CALLEE,
                    enclosing_function=enclosing_function(match.start(), regions),
                )
            )
        for match in wrapper_matches:
            calls.append(
                SourceCall(
                    path=path,
                    line=masked_source.count("\n", 0, match.start()) + 1,
                    callee=match.group("callee"),
                    enclosing_function=enclosing_function(match.start(), regions),
                )
            )

    return tuple(calls), violations


def production_kotlin_sources(repository_root: Path) -> tuple[Path, ...]:
    sources: list[Path] = []
    root_str = str(repository_root)
    prefix_len = len(root_str) + 1
    for relative_root in PRODUCTION_SOURCE_ROOTS:
        source_root = repository_root / relative_root
        if not source_root.is_dir():
            continue
        stack = [str(source_root)]
        while stack:
            current = stack.pop()
            with os.scandir(current) as it:
                for entry in it:
                    name = entry.name
                    if entry.is_dir(follow_symlinks=True):
                        if name not in _EXCLUDED_DIRS:
                            stack.append(entry.path)
                    elif entry.is_file(follow_symlinks=True) and name.endswith(".kt"):
                        rel_parts = entry.path[prefix_len:].split(os.sep)
                        if "src" in rel_parts and "main" not in rel_parts:
                            continue
                        sources.append(Path(entry.path))
    return tuple(sorted(sources))


def audit_repository(repository_root: Path) -> list[Violation]:
    calls: list[SourceCall] = []
    violations: list[Violation] = []

    for source_path in production_kotlin_sources(repository_root):
        relative_path = source_path.relative_to(repository_root)
        file_calls, file_violations = inspect_source(
            relative_path,
            source_path.read_text(encoding="utf-8"),
        )
        calls.extend(file_calls)
        violations.extend(file_violations)

    for call in calls:
        if call.callee == RAW_GLASS_CALLEE and call.path != RAW_GLASS_OWNER:
            violations.append(
                Violation(
                    path=call.path,
                    line=call.line,
                    rule="raw-glass-outside-owner",
                    message=(
                        f"{RAW_GLASS_CALLEE} is owned by {RAW_GLASS_OWNER}; "
                        "use an approved Enchron native material wrapper at a legal host surface"
                    ),
                )
            )

    wrapper_calls = [call for call in calls if call.callee in WRAPPER_CALLEES]
    actual_wrapper_calls = Counter(
        call.wrapper_identity for call in wrapper_calls if call.wrapper_identity is not None
    )

    for call in wrapper_calls:
        identity = call.wrapper_identity
        if identity is None or actual_wrapper_calls[identity] > ALLOWED_WRAPPER_CALLS[identity]:
            violations.append(
                Violation(
                    path=call.path,
                    line=call.line,
                    rule="unexpected-glass-wrapper-call",
                    message=(
                        f"{call.enclosing_function or 'top-level code'} may not call "
                        f"{call.callee}; register legal host surfaces in ALLOWED_WRAPPER_CALLS "
                        "or use EnchronVibrant / DesignTokens"
                    ),
                )
            )

    for identity, expected_count in ALLOWED_WRAPPER_CALLS.items():
        actual_count = actual_wrapper_calls[identity]
        if actual_count < expected_count:
            violations.append(
                Violation(
                    path=identity.path,
                    line=1,
                    rule="missing-glass-wrapper-call",
                    message=(
                        f"expected {expected_count} {identity.callee} call(s) in "
                        f"{identity.enclosing_function}, found {actual_count}"
                    ),
                )
            )

    return sorted(set(violations))


def parse_arguments(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Enforce Enchron PICO OS 6 native platform-glass ownership and allowlist."
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=DEFAULT_REPOSITORY_ROOT,
        help="repository root to inspect",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    arguments = parse_arguments(argv)
    repository_root = arguments.root.resolve()
    try:
        violations = audit_repository(repository_root)
    except (OSError, UnicodeError, ValueError) as error:
        print(f"glass usage inspection failed: {error}", file=sys.stderr)
        return 2

    if violations:
        for violation in violations:
            print(violation.diagnostic(), file=sys.stderr)
        return 1

    print(
        "PASS verify_glass_usage: raw glass is platform-owned and wrapper calls "
        f"match {sum(ALLOWED_WRAPPER_CALLS.values())} allowed occurrence(s)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
