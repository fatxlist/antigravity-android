#!/usr/bin/env bash
# build.sh - compile liblse_compat.so targeting baseline ARMv8.0-A
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CC="${CC:-clang}"
CFLAGS="${CFLAGS:--march=armv8-a -mno-outline-atomics -O2 -Wall -fPIC -shared}"

# bionic clang targets Android's libc; this shim must link against glibc.
TARGET="$("$CC" -dumpmachine 2>/dev/null || true)"
if printf '%s' "$TARGET" | grep -qi android; then
    echo "error: $CC targets $TARGET (bionic); liblse_compat.so must be built against glibc" >&2
    exit 1
fi

OUT="${OUT:-$DIR/../../modules/core/glibc/liblse_compat.so}"
"$CC" $CFLAGS "$DIR/liblse_compat.c" -o "$OUT"
echo "Built: $OUT"
