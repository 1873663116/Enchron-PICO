from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Any

CONSOLE_DIR = Path(__file__).resolve().parent
REPO_ROOT = CONSOLE_DIR.parents[1]
if str(CONSOLE_DIR) not in sys.path:
    sys.path.insert(0, str(CONSOLE_DIR))

import upstream_common as uc

FFMPEG_HEADER_REL = "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/PlaybackFFmpegBridge.h"
BLURAY_HEADER_REL = "Packages/PlaybackCore/Sources/BluRayDiscBridge/include/BluRayDiscBridge.h"
BLURAY_SOURCE_REL = "Packages/PlaybackCore/Sources/BluRayDiscBridge/BluRayDiscBridge.c"
FFMPEG_SOURCE_REL = "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/PlaybackFFmpegBridge.c"
SUBTITLE_SOURCE_REL = "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/SubtitleFrameRenderer.c"

ENUM_RE = re.compile(
    r"typedef\s+enum(?:\s+(\w+))?\s*\{([^}]*)\}\s*(\w+)\s*;",
    re.S,
)
STRUCT_RE = re.compile(
    r"typedef\s+struct(?:\s+(\w+))?\s*\{([^}]*)\}\s*(\w+)\s*;",
    re.S,
)


def _strip_c_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    text = re.sub(r"//[^\n]*", "", text)
    return text


def parse_c_enums(header_text: str) -> list[dict[str, Any]]:
    cleaned = _strip_c_comments(header_text)
    enums: list[dict[str, Any]] = []
    for match in ENUM_RE.finditer(cleaned):
        name = match.group(3) or match.group(1)
        body = match.group(2)
        values: list[dict[str, Any]] = []
        next_val = 0
        for raw_item in body.split(","):
            item = raw_item.strip()
            if not item:
                continue
            if "=" in item:
                k, v = item.split("=", 1)
                k = k.strip()
                v_int = int(v.strip(), 0)
                values.append({"name": k, "value": v_int})
                next_val = v_int + 1
            else:
                values.append({"name": item, "value": next_val})
                next_val += 1
        enums.append({"name": name, "values": values})
    return enums


def parse_c_structs(header_text: str) -> list[dict[str, Any]]:
    cleaned = _strip_c_comments(header_text)
    structs: list[dict[str, Any]] = []
    for match in STRUCT_RE.finditer(cleaned):
        name = match.group(3) or match.group(1)
        body = match.group(2)
        fields: list[str] = []
        for raw_line in body.split(";"):
            line = " ".join(raw_line.split())
            if line:
                fields.append(line)
        structs.append({"name": name, "fields": fields})
    return structs


def _tree_digest(dir_path: Path) -> tuple[int, str]:
    files = sorted(p for p in dir_path.rglob("*") if p.is_file())
    parts: list[bytes] = []
    for p in files:
        rel = p.relative_to(dir_path).as_posix().encode("utf-8")
        digest = uc.sha256_file(p).encode("ascii")
        parts.append(rel + b":" + digest + b"\n")
    return len(files), uc.sha256_bytes(b"".join(parts))


def _resolve_bluray_header_rel(upstream_root: Path, commit: str) -> str:
    for candidate in (
        BLURAY_HEADER_REL,
        "Packages/PlaybackCore/Sources/PlaybackFFmpegBridge/include/BluRayDiscBridge.h",
    ):
        if uc.git_show_bytes(upstream_root, commit, candidate) is not None:
            return candidate
    for found in uc.git_ls_tree_files(upstream_root, commit, ["Packages", "Sources"]):
        if found.endswith("BluRayDiscBridge.h"):
            return found
    return BLURAY_HEADER_REL


def _resolve_bluray_source_rel(upstream_root: Path, commit: str) -> str:
    if uc.git_show_bytes(upstream_root, commit, BLURAY_SOURCE_REL) is not None:
        return BLURAY_SOURCE_REL
    for found in uc.git_ls_tree_files(upstream_root, commit, ["Packages", "Sources"]):
        if found.endswith("BluRayDiscBridge.c"):
            return found
    return BLURAY_SOURCE_REL


def extract_contract(repo_root: Path, upstream_root: Path | None = None, commit: str | None = None) -> tuple[dict[str, Any], dict[str, Any]]:
    up = uc.resolve_upstream_root(upstream_root)
    if up is None:
        raise RuntimeError("Upstream repository not found")
    parity = uc.load_json(repo_root / "config/upstream/parity.json")
    sha = commit or str(parity["upstreamCommit"])

    ffmpeg_hdr = uc.git_show_text(up, sha, FFMPEG_HEADER_REL)
    if ffmpeg_hdr is None:
        raise RuntimeError(f"Missing {FFMPEG_HEADER_REL} at {sha}")

    bluray_hdr_rel = _resolve_bluray_header_rel(up, sha)
    bluray_hdr = uc.git_show_text(up, sha, bluray_hdr_rel)
    if bluray_hdr is None:
        raise RuntimeError(f"Missing BluRayDiscBridge.h at {sha}")

    bluray_src_rel = _resolve_bluray_source_rel(up, sha)
    bluray_src_bytes = uc.git_show_bytes(up, sha, bluray_src_rel)
    bluray_hdr_bytes = uc.git_show_bytes(up, sha, bluray_hdr_rel)
    ffmpeg_src_bytes = uc.git_show_bytes(up, sha, FFMPEG_SOURCE_REL)
    subtitle_src_bytes = uc.git_show_bytes(up, sha, SUBTITLE_SOURCE_REL)
    ffmpeg_hdr_bytes = uc.git_show_bytes(up, sha, FFMPEG_HEADER_REL)
    if not all((bluray_src_bytes, bluray_hdr_bytes, ffmpeg_src_bytes, subtitle_src_bytes, ffmpeg_hdr_bytes)):
        raise RuntimeError(f"Missing required upstream native C source(s) at {sha}")

    enums = parse_c_enums(ffmpeg_hdr) + parse_c_enums(bluray_hdr)
    structs = parse_c_structs(ffmpeg_hdr) + parse_c_structs(bluray_hdr)

    contract_doc: dict[str, Any] = {
        "schema": "enchron-pico.upstream-native-contract@1",
        "upstreamCommit": sha,
        "headers": [
            {"upstreamPath": FFMPEG_HEADER_REL, "sha256": uc.sha256_bytes(ffmpeg_hdr_bytes or b"")},
            {"upstreamPath": bluray_hdr_rel, "sha256": uc.sha256_bytes(bluray_hdr_bytes or b"")},
        ],
        "kotlinContractPath": "core/native-media/src/main/kotlin/com/xiongzhipeng/enchron/nativemedia/NativeMediaContract.kt",
        "enums": enums,
        "structs": structs,
    }

    ml_dir = repo_root / "core/native-media/src/main/cpp/vendor/moonlight-common-c"
    ml_count, ml_digest = _tree_digest(ml_dir)

    sources_doc: dict[str, Any] = {
        "schema": "enchron-pico.upstream-native-sources@1",
        "upstreamCommit": sha,
        "forbiddenStaleVendorFiles": [
            "core/native-media/src/main/cpp/vendor/PlaybackFFmpegBridge.c",
            "core/native-media/src/main/cpp/vendor/SubtitleFrameRenderer.c",
            "core/native-media/src/main/cpp/vendor/PlaybackFFmpegBridge.h",
        ],
        "requiredHostTestUnits": [
            "vendor/BluRayDiscBridge.c",
            "enchron_ffmpeg_core.c",
            "enchron_subtitle_core.c",
            "enchron_strbuf.c",
        ],
        "tierA": [
            {
                "localPath": "core/native-media/src/main/cpp/vendor/BluRayDiscBridge.c",
                "upstreamPath": bluray_src_rel,
                "sha256": uc.sha256_bytes(bluray_src_bytes or b""),
            },
            {
                "localPath": "core/native-media/src/main/cpp/vendor/BluRayDiscBridge.h",
                "upstreamPath": bluray_hdr_rel,
                "sha256": uc.sha256_bytes(bluray_hdr_bytes or b""),
            },
        ],
        "tierB": [
            {
                "upstreamPath": FFMPEG_SOURCE_REL,
                "upstreamSha256": uc.sha256_bytes(ffmpeg_src_bytes or b""),
                "localPaths": [
                    "core/native-media/src/main/cpp/enchron_ffmpeg_core.c",
                    "core/native-media/src/main/cpp/enchron_ffmpeg_core.h",
                    "core/native-media/src/main/cpp/enchron_ffmpeg_jni.c",
                ],
                "contractAnchor": "config/upstream/native-contract.json",
            },
            {
                "upstreamPath": SUBTITLE_SOURCE_REL,
                "upstreamSha256": uc.sha256_bytes(subtitle_src_bytes or b""),
                "localPaths": [
                    "core/native-media/src/main/cpp/enchron_subtitle_core.c",
                    "core/native-media/src/main/cpp/enchron_subtitle_core.h",
                    "core/native-media/src/main/cpp/enchron_subtitle_jni.c",
                ],
                "contractAnchor": "config/upstream/native-contract.json",
            },
        ],
        "tierC": [
            {
                "name": "moonlight-common-c",
                "localDir": "core/native-media/src/main/cpp/vendor/moonlight-common-c",
                "fileCount": ml_count,
                "treeSha256": ml_digest,
            }
        ],
    }

    uc.write_json(repo_root / "config/upstream/native-contract.json", contract_doc)
    uc.write_json(repo_root / "config/upstream/native-sources.json", sources_doc)
    return contract_doc, sources_doc


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="upstream_extract_contract")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--upstream-root", type=Path, default=None)
    parser.add_argument("--commit", default=None)
    args = parser.parse_args(argv)
    contract_doc, sources_doc = extract_contract(args.repo_root.resolve(), args.upstream_root, args.commit)
    print(
        f"Extracted native contract ({len(contract_doc['enums'])} enums, {len(contract_doc['structs'])} structs) "
        f"and native sources (tierA={len(sources_doc['tierA'])}, tierB={len(sources_doc['tierB'])}, tierC={len(sources_doc['tierC'])})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
