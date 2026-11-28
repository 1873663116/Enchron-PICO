#!/usr/bin/env python3

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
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
FUN_DECLARATION_PATTERN = re.compile(
    r"\bfun\s+(?:<[^>]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_.]*\.)?(?P<name>[A-Za-z_][A-Za-z0-9_]*)\s*\(",
    flags=re.MULTILINE,
)


def mask_kotlin_noncode(source: str) -> str:
    characters = list(source)
    index = 0
    length = len(source)

    while index < length:
        if source.startswith("//", index):
            while index < length and source[index] != "\n":
                characters[index] = " "
                index += 1
            continue

        if source.startswith("/*", index):
            depth = 1
            characters[index] = characters[index + 1] = " "
            index += 2
            while index < length and depth:
                if source.startswith("/*", index):
                    characters[index] = characters[index + 1] = " "
                    depth += 1
                    index += 2
                elif source.startswith("*/", index):
                    characters[index] = characters[index + 1] = " "
                    depth -= 1
                    index += 2
                else:
                    if source[index] != "\n":
                        characters[index] = " "
                    index += 1
            continue

        if source.startswith('"""', index):
            for masked_index in range(index, index + 3):
                characters[masked_index] = " "
            index += 3
            while index < length:
                if source.startswith('"""', index):
                    for masked_index in range(index, index + 3):
                        characters[masked_index] = " "
                    index += 3
                    break
                if source[index] != "\n":
                    characters[index] = " "
                index += 1
            continue

        if source[index] == '"':
            characters[index] = " "
            index += 1
            while index < length:
                if source[index] == "\\":
                    characters[index] = " "
                    index += 1
                    if index < length:
                        if source[index] != "\n":
                            characters[index] = " "
                        index += 1
                    continue
                if source[index] == '"':
                    characters[index] = " "
                    index += 1
                    break
                if source[index] != "\n":
                    characters[index] = " "
                index += 1
            continue

        index += 1

    return "".join(characters)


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


def inspect_source(path: Path, source: str) -> tuple[tuple[SourceCall, ...], list[Violation]]:
    masked_source = mask_kotlin_noncode(source)
    regions = function_regions(masked_source)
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

    for match in RAW_CALL_PATTERN.finditer(masked_source):
        calls.append(
            SourceCall(
                path=path,
                line=masked_source.count("\n", 0, match.start()) + 1,
                callee=RAW_GLASS_CALLEE,
                enclosing_function=enclosing_function(match.start(), regions),
            )
        )

    for match in WRAPPER_CALL_PATTERN.finditer(masked_source):
        line_start = masked_source.rfind("\n", 0, match.start()) + 1
        line_prefix = masked_source[line_start:match.start()]
        if re.search(r"\bfun\s+(?:<[^>]+>\s+)?[A-Za-z_][A-Za-z0-9_.]*$", line_prefix):
            continue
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
    for relative_root in PRODUCTION_SOURCE_ROOTS:
        source_root = repository_root / relative_root
        if not source_root.is_dir():
            continue
        for candidate in source_root.rglob("*.kt"):
            rel = candidate.relative_to(repository_root)
            if any(part in ("test", "androidTest", "debug") for part in rel.parts):
                continue
            if "src" in rel.parts and "main" not in rel.parts:
                continue
            sources.append(candidate)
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
