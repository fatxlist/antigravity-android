#!/usr/bin/env bash
# Build web assets on a disposable copy and prove upstream main.js stays intact.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
mkdir -p "$TMP_DIR"
TMP=""
trap '[ -n "$TMP" ] && rm -rf "$TMP"' EXIT

if [ "${AGY_SELFTEST_INPLACE:-0}" = "1" ]; then
    WEB_DIR="$ROOT/web"
else
    TMP="$(mktemp -d "$TMP_DIR/agy-web-test.XXXXXX")"
    WEB_DIR="$TMP/web"
    mkdir -p "$WEB_DIR"
    for item in main.js compiled_tailwind.css src.manifest index.html build.sh patch_main.py compact_layout.css custom_provider.css m3_expressive.css src tools tests i18n i18n_agy; do
        [ -e "$ROOT/web/$item" ] && cp -a "$ROOT/web/$item" "$WEB_DIR/"
    done
    before="$(sha256sum "$WEB_DIR/main.js" | cut -d' ' -f1)"
    bash "$WEB_DIR/build.sh"
    after="$(sha256sum "$WEB_DIR/main.js" | cut -d' ' -f1)"
    [ "$before" = "$after" ] || { echo "web/build.sh modified source main.js" >&2; exit 1; }
fi

[ -s "$WEB_DIR/generated/main.js" ] || { echo "generated/main.js missing" >&2; exit 1; }
[ -s "$WEB_DIR/i18n/en.json" ] || { echo "i18n/en.json missing" >&2; exit 1; }
[ -s "$WEB_DIR/generated/patches/mobile_bridge.js" ] || { echo "generated/patches/mobile_bridge.js missing" >&2; exit 1; }
grep -Fq 'src="./generated/patches/mobile_bridge.js"' "$WEB_DIR/index.html"
for lazy_only in back_navigation.js i18n.js; do
    if grep -Fq "src=\"./generated/patches/$lazy_only\"" "$WEB_DIR/index.html"; then
        echo "index.html must not eagerly load $lazy_only" >&2
        exit 1
    fi
    grep -Fq "patches/$lazy_only" "$WEB_DIR/src/core/lazy-loader.js" \
        || { echo "lazy-loader.js missing patches/$lazy_only" >&2; exit 1; }
    grep -Fq "patches/$lazy_only" "$WEB_DIR/generated/bridge.core.js" \
        || { echo "generated/bridge.core.js missing patches/$lazy_only" >&2; exit 1; }
done
if grep -Fq 'src="./generated/main.js"' "$WEB_DIR/index.html"; then
    echo "index.html still references unsplit ./generated/main.js" >&2
    exit 1
fi
chunk_count=0
for f in "$WEB_DIR"/generated/main/main-*.js; do
    [ -s "$f" ] || { echo "empty or missing main chunk: $f" >&2; exit 1; }
    chunk_count=$((chunk_count + 1))
done
[ "$chunk_count" -eq 12 ] || { echo "expected 12 main chunks, got $chunk_count" >&2; exit 1; }
i=0
while [ "$i" -lt 12 ]; do
    chunk_name="$(printf 'main-%02d.js' "$i")"
    [ -s "$WEB_DIR/generated/main/$chunk_name" ] || { echo "missing chunk: $chunk_name" >&2; exit 1; }
    grep -Fq "src=\"./generated/main/$chunk_name\"" "$WEB_DIR/index.html" \
        || { echo "index.html missing script tag for $chunk_name" >&2; exit 1; }
    i=$((i + 1))
done

# Verify no double IIFE wrappers in generated bundles (excluding vendor main.js)
for f in "$WEB_DIR"/generated/boot/*.js "$WEB_DIR"/generated/patches/*.js; do
    [ -f "$f" ] || continue
    if awk '
        BEGIN { iife_opens = 0; in_block = 0 }
        {
            line = $0
            if (in_block) {
                if (line ~ /\*\//) { sub(/^.*\*\//, "", line); in_block = 0 }
                else next
            }
            if (line ~ /\/\*/) { sub(/\/\*.*$/, "", line); in_block = 1 }
            sub(/^[ \t]+/, "", line)
            if (line ~ /^\(function/) iife_opens++
        }
        END { if (iife_opens > 1) exit 0; exit 1 }
    ' "$f"; then
        echo "Double IIFE wrapper detected in $f" >&2
        exit 1
    fi
done

# Android has no desktop sandboxing: no permission preset in the patched
# bundle may enable it, or every first run_command fails with EINVAL.
if grep -Fq 'sandboxMode:!0' "$WEB_DIR/generated/main.js"; then
    echo "generated main.js still enables desktop sandboxMode" >&2
    exit 1
fi

python3 -B "$ROOT/web/tests/test_patch_main_sandbox.py"
python3 -B "$ROOT/web/tests/test_tablet_scale.py"
python3 -B "$ROOT/web/tests/test_optimize_css.py"

if [ "${AGY_SKIP_WEB_PATCHES_TEST:-0}" != "1" ] && command -v node >/dev/null 2>&1 && [ -f "$WEB_DIR/tests/test_web_patches.mjs" ]; then
    node "$WEB_DIR/tests/test_web_patches.mjs"
fi

echo "web build selftest: OK"
