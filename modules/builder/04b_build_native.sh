#!/usr/bin/env bash
# 04b_build_native.sh - Compile native Rust multicall helper (native/agy) for aarch64-linux-android.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$(cd "$SCRIPT_DIR/../.." && pwd)}"
MANIFEST_PATH="$PROJECT_ROOT/native/agy/Cargo.toml"
OUT_BIN="$PROJECT_ROOT/env/overlay/bin/agy"
REQUIRE_NATIVE="${REQUIRE_NATIVE:-0}"
NATIVE_CPU="${NATIVE_CPU:-0}"
TARGET_CPU="${TARGET_CPU:-}"

while [ $# -gt 0 ]; do
    case "$1" in
        --require-native)
            REQUIRE_NATIVE=1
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
        --out)
            OUT_BIN="$2"
            shift 2
            ;;
        *)
            shift
            ;;
    esac
done

fail_or_warn() {
    local msg="$1"
    if [ "$REQUIRE_NATIVE" = "1" ]; then
        echo "[ERROR] $msg" >&2
        exit 1
    fi
    echo "[WARNING] $msg; falling back to bash/Python scripts." >&2
    exit 0
}

if [ ! -f "$MANIFEST_PATH" ]; then
    fail_or_warn "Native manifest missing: $MANIFEST_PATH"
fi

if ! command -v cargo >/dev/null 2>&1 || ! command -v rustc >/dev/null 2>&1; then
    fail_or_warn "Rust toolchain (cargo/rustc) not found"
fi

TARGET="aarch64-linux-android"
HOST_TRIPLE="$(rustc -vV 2>/dev/null | sed -n 's/^host: //p' | head -n 1 || true)"

if [ "$HOST_TRIPLE" != "$TARGET" ]; then
    if ! rustc --print target-libdir --target "$TARGET" >/dev/null 2>&1; then
        fail_or_warn "Rust target '$TARGET' stdlib not installed (run: rustup target add $TARGET)"
    fi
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

if [ "$HOST_TRIPLE" = "$TARGET" ]; then
    # On-device native Bionic build: use local clang directly without NDK.
    CC_BIN="${CC:-$(command -v clang 2>/dev/null || true)}"
    [ -n "$CC_BIN" ] && [ -x "$CC_BIN" ] || fail_or_warn "On-device clang linker not found"
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_BIN"
    echo "[*] Building native agy on-device ($TARGET, linker=$CC_BIN)..."
else
    NDK_CLANG="$(find_ndk_clang || true)"
    [ -n "$NDK_CLANG" ] || fail_or_warn "Android NDK linker aarch64-linux-android24-clang not found"
    NDK_BIN_DIR="$(dirname "$NDK_CLANG")"
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_CLANG"
    export CC_aarch64_linux_android="$NDK_CLANG"
    [ -x "$NDK_BIN_DIR/llvm-ar" ] && export AR_aarch64_linux_android="$NDK_BIN_DIR/llvm-ar"
    [ -x "$NDK_BIN_DIR/llvm-ranlib" ] && export RANLIB_aarch64_linux_android="$NDK_BIN_DIR/llvm-ranlib"
    echo "[*] Cross-compiling native agy ($HOST_TRIPLE -> $TARGET, linker=$NDK_CLANG)..."
fi

RUSTFLAGS_VAL="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--icf=all -C link-arg=-Wl,-O2 -C link-arg=-Wl,--as-needed"
TARGET_FEATURES=""
CARGO_TARGET_DIR_ARGS=()
BUILT_BIN="$PROJECT_ROOT/native/agy/target/$TARGET/release/agy"
if [ "$NATIVE_CPU" = "1" ] && [ -z "$TARGET_CPU" ]; then
    if [ "$HOST_TRIPLE" = "$TARGET" ]; then
        TARGET_CPU="native"
    else
        echo "[ERROR] --native-cpu cannot be used when cross-compiling ($HOST_TRIPLE -> $TARGET); pass --target-cpu <cpu>." >&2
        exit 1
    fi
fi
if [ "$TARGET_CPU" = "pixel10" ]; then
    if rustc --target "$TARGET" --print cfg -C target-cpu=cortex-a725 >/dev/null 2>&1; then
        TARGET_CPU="cortex-a725"
    else
        TARGET_CPU="cortex-a520"
    fi
    EXT_FEATURES="+aes,+sha2,+sha3,+sm4,+sve2,+dotprod,+rcpc,+crc,+lse"
    if rustc --target "$TARGET" --print cfg -C target-cpu="$TARGET_CPU" -C target-feature="$EXT_FEATURES" >/dev/null 2>&1; then
        TARGET_FEATURES="$EXT_FEATURES"
    else
        TARGET_FEATURES="+aes,+sha2,+sha3,+sm4"
    fi
fi
if [ "$HOST_TRIPLE" != "$TARGET" ] && [ -z "${CFLAGS_aarch64_linux_android:-}" ]; then
    if [ -n "$TARGET_CPU" ] && "$NDK_CLANG" -mcpu="${TARGET_CPU}+crypto" -x c -c /dev/null -o /dev/null 2>/dev/null; then
        export CFLAGS_aarch64_linux_android="-mcpu=${TARGET_CPU}+crypto"
    elif [ -n "$TARGET_CPU" ] && "$NDK_CLANG" -march=armv8.2-a+crypto -x c -c /dev/null -o /dev/null 2>/dev/null; then
        export CFLAGS_aarch64_linux_android="-march=armv8.2-a+crypto"
    else
        export CFLAGS_aarch64_linux_android="-march=armv8-a"
    fi
fi
if [ "$HOST_TRIPLE" = "$TARGET" ] && [ -z "${CFLAGS_aarch64_linux_android:-}" ]; then
    HOST_CC="${CC:-clang}"
    if [ -n "$TARGET_CPU" ] && "$HOST_CC" --target=aarch64-linux-android24 -mcpu="${TARGET_CPU}+crypto" -x c -c /dev/null -o /dev/null 2>/dev/null; then
        export CFLAGS_aarch64_linux_android="--target=aarch64-linux-android24 -mcpu=${TARGET_CPU}+crypto -O3"
    elif [ -n "$TARGET_CPU" ] && "$HOST_CC" --target=aarch64-linux-android24 -march=armv8.2-a+crypto -x c -c /dev/null -o /dev/null 2>/dev/null; then
        export CFLAGS_aarch64_linux_android="--target=aarch64-linux-android24 -march=armv8.2-a+crypto -O3"
    else
        export CFLAGS_aarch64_linux_android="--target=aarch64-linux-android24 -O3"
    fi
fi
if [ -n "$TARGET_CPU" ]; then
    RUSTFLAGS_VAL="$RUSTFLAGS_VAL -C target-cpu=$TARGET_CPU"
    if [ -n "$TARGET_FEATURES" ]; then
        RUSTFLAGS_VAL="$RUSTFLAGS_VAL -C target-feature=$TARGET_FEATURES"
    fi
    if [ "${GITHUB_ACTIONS:-false}" != "true" ] && [ -z "${CARGO_TARGET_DIR:-}" ]; then
        NATIVE_TARGET_DIR="$PROJECT_ROOT/native/agy/target-native"
        CARGO_TARGET_DIR_ARGS=(--target-dir "$NATIVE_TARGET_DIR")
        BUILT_BIN="$NATIVE_TARGET_DIR/$TARGET/release/agy"
    fi
    echo "[*] Enabling device-specific optimization (-C target-cpu=$TARGET_CPU${TARGET_FEATURES:+ -C target-feature=$TARGET_FEATURES})..."
fi
if [ -n "${AGY_PGO_PROFILE:-}" ] && [ -f "${AGY_PGO_PROFILE:-}" ]; then
    RUSTFLAGS_VAL="$RUSTFLAGS_VAL -C profile-use=$AGY_PGO_PROFILE -C llvm-args=-pgo-warn-mismatch"
elif [ -f "$PROJECT_ROOT/native/agy/pgo.profdata" ]; then
    RUSTFLAGS_VAL="$RUSTFLAGS_VAL -C profile-use=$PROJECT_ROOT/native/agy/pgo.profdata -C llvm-args=-pgo-warn-mismatch"
fi
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="$RUSTFLAGS_VAL"

cargo build --release --manifest-path "$MANIFEST_PATH" --target "$TARGET" "${CARGO_TARGET_DIR_ARGS[@]}"
if [ ! -f "$BUILT_BIN" ]; then
    fail_or_warn "Expected compiled binary missing: $BUILT_BIN"
fi

mkdir -p "$(dirname "$OUT_BIN")"
cp -f "$BUILT_BIN" "$OUT_BIN.tmp"
chmod 0755 "$OUT_BIN.tmp"
mv -f "$OUT_BIN.tmp" "$OUT_BIN"
echo "[OK] Installed native binary -> $OUT_BIN ($(stat -c%s "$OUT_BIN") bytes)"
