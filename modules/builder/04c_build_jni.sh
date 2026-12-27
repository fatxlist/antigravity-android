#!/usr/bin/env bash
# 04c_build_jni.sh - Compile JNI shared library libagy_jni.so for arm64-v8a.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$(cd "$SCRIPT_DIR/../.." && pwd)}"
SRC_FILE="$PROJECT_ROOT/app/src/main/jni/agy_jni.c"
JNI_INC_DIR="$PROJECT_ROOT/app/src/main/jni"
OUT_BASE="${BUILD_DIR:-$PROJECT_ROOT/build}/native/jni"
REQUIRE_JNI="${REQUIRE_JNI:-0}"
NATIVE_CPU="${NATIVE_CPU:-0}"
TARGET_CPU="${TARGET_CPU:-}"

while [ $# -gt 0 ]; do
    case "$1" in
        --out)
            OUT_BASE="$2"
            shift 2
            ;;
        --require-jni)
            REQUIRE_JNI=1
            shift
            ;;
        --native-cpu)
            NATIVE_CPU=1
            shift
            ;;
        --target-cpu)
            TARGET_CPU="$2"
            shift 2
            ;;
        *)
            shift
            ;;
    esac
done

fail_or_warn() {
    local msg="$1"
    if [ "$REQUIRE_JNI" = "1" ]; then
        echo "[ERROR] $msg" >&2
        exit 1
    fi
    echo "[WARNING] $msg; CoreProcessSupervisor will fall back to CLI." >&2
    exit 0
}

if [ ! -f "$SRC_FILE" ]; then
    fail_or_warn "JNI source missing: $SRC_FILE"
fi

find_ndk_clang() {
    if command -v aarch64-linux-android24-clang >/dev/null 2>&1; then
        command -v aarch64-linux-android24-clang
        return 0
    fi
    local root
    for root in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_LATEST_HOME:-}" "${ANDROID_NDK_ROOT:-}" "${NDK_HOME:-}"; do
        [ -n "$root" ] && [ -d "$root" ] || continue
        local cand
        for cand in "$root"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android24-clang; do
            if [ -x "$cand" ]; then
                printf '%s' "$cand"
                return 0
            fi
        done
    done
    return 1
}

CC_BIN=""
TARGET_FLAGS=()
HOST_ARCH="$(uname -m 2>/dev/null || true)"
NDK_CLANG="$(find_ndk_clang || true)"

if [ -n "$NDK_CLANG" ]; then
    CC_BIN="$NDK_CLANG"
    echo "[*] Building libagy_jni.so with NDK clang ($CC_BIN)..."
elif [ "$HOST_ARCH" = "aarch64" ] || [ "$HOST_ARCH" = "arm64" ]; then
    CC_BIN="${CC:-$(command -v clang 2>/dev/null || true)}"
    [ -n "$CC_BIN" ] && [ -x "$CC_BIN" ] || fail_or_warn "On-device clang not found"
    TARGET_FLAGS=(--target=aarch64-linux-android24)
    echo "[*] Building libagy_jni.so on-device ($CC_BIN)..."
else
    fail_or_warn "Android NDK aarch64-linux-android24-clang not found on $HOST_ARCH host"
fi

OUT_DIR="$OUT_BASE/arm64-v8a"
OUT_SO="$OUT_DIR/libagy_jni.so"
mkdir -p "$OUT_DIR"

CPU_FLAG="-march=armv8-a"
if [ "$TARGET_CPU" = "pixel10" ]; then
    if "$CC_BIN" "${TARGET_FLAGS[@]}" -mcpu=cortex-a725+crypto -x c -c /dev/null -o /dev/null 2>/dev/null; then
        CPU_FLAG="-mcpu=cortex-a725+crypto"
    elif "$CC_BIN" "${TARGET_FLAGS[@]}" -march=armv8.2-a+crypto -x c -c /dev/null -o /dev/null 2>/dev/null; then
        CPU_FLAG="-march=armv8.2-a+crypto"
    fi
elif [ "$NATIVE_CPU" = "1" ] && [ -z "$TARGET_CPU" ] && { [ "$HOST_ARCH" = "aarch64" ] || [ "$HOST_ARCH" = "arm64" ]; }; then
    if "$CC_BIN" "${TARGET_FLAGS[@]}" -mcpu=native -x c -c /dev/null -o /dev/null 2>/dev/null; then
        CPU_FLAG="-mcpu=native"
    fi
elif [ -n "$TARGET_CPU" ]; then
    if "$CC_BIN" "${TARGET_FLAGS[@]}" -mcpu="${TARGET_CPU}+crypto" -x c -c /dev/null -o /dev/null 2>/dev/null; then
        CPU_FLAG="-mcpu=${TARGET_CPU}+crypto"
    elif "$CC_BIN" "${TARGET_FLAGS[@]}" -mcpu="$TARGET_CPU" -x c -c /dev/null -o /dev/null 2>/dev/null; then
        CPU_FLAG="-mcpu=$TARGET_CPU"
    fi
fi

STAMP_FILE="$OUT_DIR/.libagy_jni.stamp"
STAMP_VAL="$CPU_FLAG|$(stat -c '%Y:%s' "$SRC_FILE" 2>/dev/null || echo 0)"
if [ -s "$OUT_SO" ] && [ -f "$STAMP_FILE" ] && [ "$(cat "$STAMP_FILE" 2>/dev/null)" = "$STAMP_VAL" ]; then
    echo "[OK] Reusing up-to-date JNI library: $OUT_SO ($(stat -c%s "$OUT_SO") bytes)"
    exit 0
fi

"$CC_BIN" "${TARGET_FLAGS[@]}" \
    -shared -fPIC -O3 "$CPU_FLAG" \
    -fvisibility=hidden -ffunction-sections -fdata-sections \
    -Wall -Wextra -Werror \
    -idirafter "$JNI_INC_DIR" \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--as-needed -Wl,--strip-all \
    -o "$OUT_SO" \
    "$SRC_FILE"

if [ ! -s "$OUT_SO" ]; then
    fail_or_warn "Compiled JNI library is missing or empty: $OUT_SO"
fi
printf '%s' "$STAMP_VAL" > "$STAMP_FILE"

echo "[OK] Built JNI library: $OUT_SO ($(stat -c%s "$OUT_SO") bytes)"
