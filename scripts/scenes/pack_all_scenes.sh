#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TOOLCHAIN_ROOT="${PICO_TOOLCHAIN_ROOT:-/Volumes/Cortisol/DevSpace/PicoToolchain}"
if [[ -f "$TOOLCHAIN_ROOT/env.sh" ]]; then
  source "$TOOLCHAIN_ROOT/env.sh"
fi

EDITOR_BIN="$TOOLCHAIN_ROOT/pico-home/6.2/editor/Spatial Editor.app/Contents/MacOS/Spatial Editor"
if [[ ! -x "$EDITOR_BIN" ]]; then
  echo "FAIL: Spatial Editor binary not found at $EDITOR_BIN" >&2
  exit 1
fi

pack_scene() {
  local proj_dir="$1"
  local proj_file="$2"
  local scene_rel="$3"
  local out_dir="$4"
  local bundle_name="$5"
  local res_json="$REPO_ROOT/.scratch/pack_${bundle_name}.json"
  local log_file="$REPO_ROOT/.scratch/pack_${bundle_name}.log"

  mkdir -p "$proj_dir/Sources/Assets" "$proj_dir/.Component" "$proj_dir/.ProjectData/UserSettings" "$out_dir" "$REPO_ROOT/.scratch"
  printf 'sceneFile = %s\n' "$scene_rel" > "$proj_dir/ModelView"
  printf '{"components": []}\n' > "$proj_dir/.Component/component.json"
  printf '{"recentSceneFiles": ["%s"], "lastOpenedScene": "%s"}\n' "$scene_rel" "$scene_rel" > "$proj_dir/.ProjectData/UserSettings/history.json"
  rm -f "$res_json" "$proj_dir/.CacheData/lock"

  "$EDITOR_BIN" \
    --project="$proj_dir/$proj_file" \
    --ide_noGraphics \
    --ide_buildOutputDir="$out_dir" \
    --ide_buildResultName="$bundle_name" \
    --ide_buildSpecialScenes="$scene_rel" \
    --ide_resultCodeFile="$res_json" \
    --ide_buildAdditivePath="" > "$log_file" 2>&1

  if [[ ! -f "$res_json" ]] || ! grep -q '"code"[[:space:]]*:[[:space:]]*"0"' "$res_json"; then
    echo "FAIL: pack_scene $bundle_name failed. Result: $(cat "$res_json" 2>/dev/null || echo missing)" >&2
    tail -n 30 "$log_file" >&2
    exit 1
  fi
  if [[ ! -f "$out_dir/${bundle_name}.bundle" ]]; then
    echo "FAIL: expected bundle missing at $out_dir/${bundle_name}.bundle" >&2
    exit 1
  fi
  ls -lh "$out_dir/${bundle_name}.bundle"
}

pack_scene \
  "$REPO_ROOT/scenes/spatial-editor/quiet-room" \
  "QuietRoom.spatialproject" \
  "Sources/Scenes/QuietRoom.usda" \
  "$REPO_ROOT/scene/quiet-room/src/main/assets" \
  "quiet-room"

pack_scene \
  "$REPO_ROOT/scenes/spatial-editor/tidal" \
  "Tidal.spatialproject" \
  "Sources/Scenes/Tidal.usda" \
  "$REPO_ROOT/scene/tidal/src/main/assets" \
  "tidal"

echo "PASS pack_all_scenes"
