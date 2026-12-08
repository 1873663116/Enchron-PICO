#!/usr/bin/env bash
set -euo pipefail

FORMAL_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$FORMAL_DIR/tla2tools.jar"
WORK="${TMPDIR:-/tmp}/enchron-pico-tlc"
mkdir -p "$WORK"

for spec in PlaybackLanes PlaybackPipeline SpatialSurfaceOwnership PresentationTransitions SourceSecurityAndLibrary MoonlightAndPreferences; do
  echo "=== TLC $spec ==="
  java -XX:+UseParallelGC -cp "$JAR" tlc2.TLC \
    -deadlock \
    -metadir "$WORK/$spec" \
    -config "$FORMAL_DIR/$spec.cfg" \
    "$FORMAL_DIR/$spec.tla"
done
