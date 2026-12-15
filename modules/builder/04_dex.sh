#!/usr/bin/env bash
# 04_dex.sh - Converts compiled Java bytecode into classes.dex via D8/R8.
set -euo pipefail

DEX_DIR="${1:-$BUILD_DIR/dex}"
OBJ_DIR="${2:-$BUILD_DIR/obj}"
R8_JAR="${3:-$TOOLS_DIR/r8.jar}"
ANDROID_JAR="${4:-$TOOLS_DIR/android.jar}"
MIN_API="${5:-24}"

BUILD_DIR="${BUILD_DIR:-$(dirname "$OBJ_DIR")}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="${APP_DIR:-$(cd "$SCRIPT_DIR/../.." && pwd)/app}"
CLASS_LIST="$BUILD_DIR/class_files.txt"
PROGUARD_RULES="$APP_DIR/proguard-rules.pro"

mkdir -p "$DEX_DIR" "$BUILD_DIR"

find "$OBJ_DIR" -name '*.class' > "$CLASS_LIST"
[ -s "$CLASS_LIST" ] || { echo "Error: no class files found under $OBJ_DIR" >&2; exit 1; }

USE_R8=0
if { [ "${DEV_MODE:-0}" != "1" ] || [ "${RELEASE_OPT:-0}" = "1" ]; } \
        && [ "${AGY_USE_D8:-0}" != "1" ] \
        && [ -f "$PROGUARD_RULES" ] \
        && [ -f "$OBJ_DIR/com/agy/AgyApplication.class" ]; then
    USE_R8=1
fi

if [ "$USE_R8" = "1" ]; then
    echo "[*] [04_dex] Running R8 optimizer & dexer..."
    java -Xmx1g -cp "$R8_JAR" com.android.tools.r8.R8 \
        --release \
        --min-api "$MIN_API" \
        --lib "$ANDROID_JAR" \
        --pg-conf "$PROGUARD_RULES" \
        --pg-map-output "$BUILD_DIR/mapping.txt" \
        --output "$DEX_DIR" \
        "@$CLASS_LIST"
else
    echo "[*] [04_dex] Running D8 dexer..."
    D8_ARGS=(
        --output "$DEX_DIR"
        --lib "$ANDROID_JAR"
        --min-api "$MIN_API"
    )
    if [ "${DEV_MODE:-0}" != "1" ] || [ "${RELEASE_OPT:-0}" = "1" ]; then
        D8_ARGS+=(--release)
    fi

    java -Xmx1g -cp "$R8_JAR" com.android.tools.r8.D8 \
        "${D8_ARGS[@]}" \
        "@$CLASS_LIST"
fi

[ -f "$DEX_DIR/classes.dex" ] || { echo "Error: dexer did not produce classes.dex" >&2; exit 1; }
echo "[OK] [04_dex] Produced $(stat -c%s "$DEX_DIR/classes.dex") bytes classes.dex"
