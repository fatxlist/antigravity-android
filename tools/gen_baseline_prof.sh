#!/usr/bin/env bash
# gen_baseline_prof.sh - Compile env/baseline.hrf into binary ART baseline.prof + baseline.profm via profgen.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

find_profgen() {
    if [ -n "${PROFGEN:-}" ] && [ -x "$PROFGEN" ]; then
        printf '%s' "$PROFGEN"
        return 0
    fi
    if command -v profgen >/dev/null 2>&1; then
        command -v profgen
        return 0
    fi
    local cand
    for cand in \
        "${ANDROID_HOME:-}/cmdline-tools/latest/bin/profgen" \
        "${ANDROID_SDK_ROOT:-}/cmdline-tools/latest/bin/profgen" \
        "${HOME:-}/android-sdk/cmdline-tools/latest/bin/profgen" \
        "${HOME:-}/Android/Sdk/cmdline-tools/latest/bin/profgen"
    do
        if [ -n "$cand" ] && [ -x "$cand" ]; then
            printf '%s' "$cand"
            return 0
        fi
    done
    return 1
}

PROFGEN_BIN="$(find_profgen || true)"
if [ -z "$PROFGEN_BIN" ]; then
    echo "[ERROR] profgen not found. Install Android cmdline-tools;latest or set PROFGEN=/path/to/profgen." >&2
    exit 1
fi

abs_path() {
    local p="$1"
    local d
    d="$(cd "$(dirname "$p")" && pwd)"
    printf '%s/%s' "$d" "$(basename "$p")"
}

APK_ARG=""
MAP_ARG=""
OUT_DIR="$PROJECT_ROOT/env"
while [ $# -gt 0 ]; do
    case "$1" in
        --map)
            MAP_ARG="${2:-}"
            shift 2
            ;;
        --out-dir)
            OUT_DIR="${2:-}"
            shift 2
            ;;
        *)
            if [ -z "$APK_ARG" ]; then
                APK_ARG="$1"
            fi
            shift
            ;;
    esac
done
APK_REL=""
if [ -n "$APK_ARG" ]; then
    APK_REL="$APK_ARG"
elif [ -f "$PROJECT_ROOT/build/aligned.apk" ]; then
    APK_REL="$PROJECT_ROOT/build/aligned.apk"
elif [ -f "$PROJECT_ROOT/dist/antigravity.apk" ]; then
    APK_REL="$PROJECT_ROOT/dist/antigravity.apk"
elif [ -f "$PROJECT_ROOT/dist/antigravity-pixel10.apk" ]; then
    APK_REL="$PROJECT_ROOT/dist/antigravity-pixel10.apk"
fi

if [ -z "$APK_REL" ] || [ ! -f "$APK_REL" ]; then
    echo "[ERROR] Reference APK not found. Pass APK path as argument or build build/aligned.apk first." >&2
    exit 1
fi

HRF_PATH="$PROJECT_ROOT/env/baseline.hrf"
if [ ! -f "$HRF_PATH" ]; then
    echo "[ERROR] Human-readable baseline profile rules missing: $HRF_PATH" >&2
    exit 1
fi

APK_ABS="$(abs_path "$APK_REL")"
HRF_ABS="$(abs_path "$HRF_PATH")"
mkdir -p "$OUT_DIR"
OUT_PROF_ABS="$(abs_path "$OUT_DIR")/baseline.prof"
OUT_PROFM_ABS="$(abs_path "$OUT_DIR")/baseline.profm"

TMP_BASE="${HOME:-/data/user/0/com.agy/files}/.tmp"
mkdir -p "$TMP_BASE"
TMP_DIR="$(mktemp -d "$TMP_BASE/agy-profgen.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

MAP_ARGS=()
if [ -n "$MAP_ARG" ] && [ -f "$MAP_ARG" ]; then
    MAP_ARGS=(-m "$(abs_path "$MAP_ARG")")
elif [ -f "$PROJECT_ROOT/build/mapping.txt" ]; then
    MAP_ARGS=(-m "$(abs_path "$PROJECT_ROOT/build/mapping.txt")")
fi

echo "[*] Validating baseline profile rules: $HRF_ABS"
"$PROFGEN_BIN" validate "$HRF_ABS"

echo "[*] Compiling binary ART baseline profile using $PROFGEN_BIN..."
"$PROFGEN_BIN" bin "$HRF_ABS" \
    --apk "$APK_ABS" \
    "${MAP_ARGS[@]}" \
    -o "$OUT_PROF_ABS" \
    -om "$OUT_PROFM_ABS"

if [ ! -s "$OUT_PROF_ABS" ]; then
    echo "[ERROR] Generated baseline.prof is missing or empty: $OUT_PROF_ABS" >&2
    exit 1
fi

DUMP_ABS="$TMP_DIR/dump.hrf"
"$PROFGEN_BIN" dumpProfile -p "$OUT_PROF_ABS" -a "$APK_ABS" -o "$DUMP_ABS" >/dev/null 2>&1 || true
if [ -s "$DUMP_ABS" ] && ! grep -q "com/agy" "$DUMP_ABS"; then
    if [ ${#MAP_ARGS[@]} -gt 0 ]; then
        echo "[INFO] dump uses obfuscated names (R8 mapping applied)"
    else
        echo "[WARNING] Dumped profile did not match com/agy classes; check HRF against APK dex." >&2
    fi
fi

echo "[OK] Generated $OUT_PROF_ABS ($(stat -c%s "$OUT_PROF_ABS") bytes) and $OUT_PROFM_ABS ($(stat -c%s "$OUT_PROFM_ABS" 2>/dev/null || echo 0) bytes)"
