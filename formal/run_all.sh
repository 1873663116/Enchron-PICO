#!/usr/bin/env bash
set -euo pipefail

FORMAL_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$FORMAL_DIR/tla2tools.jar"
WORK="${TMPDIR:-/tmp}/enchron-pico-tlc"
mkdir -p "$WORK"

SPECS=(
  PlaybackLanes
  PlaybackPipeline
  SpatialSurfaceOwnership
  PresentationTransitions
  AppResidencyAndLifecycle
  SourceSecurityAndLibrary
  MoonlightAndPreferences
)

PIDS=()
for spec in "${SPECS[@]}"; do
  mkdir -p "$WORK/$spec/tmp"
  java -XX:+UseParallelGC -XX:TieredStopAtLevel=1 -Xmx256m \
    -Djava.io.tmpdir="$WORK/$spec/tmp" \
    -cp "$JAR" tlc2.TLC \
    -workers 2 \
    -deadlock \
    -metadir "$WORK/$spec" \
    -config "$FORMAL_DIR/$spec.cfg" \
    "$FORMAL_DIR/$spec.tla" >"$WORK/$spec.log" 2>&1 &
  PIDS+=($!)
done

STATUS=0
for i in "${!SPECS[@]}"; do
  spec="${SPECS[$i]}"
  pid="${PIDS[$i]}"
  if ! wait "$pid"; then
    STATUS=1
  fi
  echo "=== TLC $spec ==="
  cat "$WORK/$spec.log"
done

exit "$STATUS"
