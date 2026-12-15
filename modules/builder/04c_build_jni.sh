#!/usr/bin/env bash
# 04c_build_jni.sh - Compile JNI shared library libagy_jni.so for arm64-v8a.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$(cd "$SCRIPT_DIR/../.." && pwd)}"
SRC_FILE="$PROJECT_ROOT/app/src/main/jni/agy_jni.c"
JNI_INC_DIR="$PROJECT_ROOT/app/src/main/jni"
OUT_BASE="${BUILD_DIR:-$PROJECT_ROOT/build}/native/jni"
REQUIRE_JNI="${REQUIRE_JNI:-0}"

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

"$CC_BIN" "${TARGET_FLAGS[@]}" \
    -shared -fPIC -O3 -march=armv8-a \
    -fvisibility=hidden -ffunction-sections -fdata-sections \
    -Wall -Wextra -Werror \
    -idirafter "$JNI_INC_DIR" \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--as-needed -Wl,--strip-all \
    -o "$OUT_SO" \
    "$SRC_FILE"

if [ ! -s "$OUT_SO" ]; then
    fail_or_warn "Compiled JNI library is missing or empty: $OUT_SO"
fi

echo "[OK] Built JNI library: $OUT_SO ($(stat -c%s "$OUT_SO") bytes)"
