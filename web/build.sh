#!/usr/bin/env bash
#
# web/build.sh - concatenate web/src/** fragments into web/generated/**.
#
# Reads web/src.manifest. Each `bundle [iife] <out>` opens a bundle; the
# following `src/...` lines are concatenated in order into web/generated/<out>.
# IIFE bundles are wrapped as:
#     (function(){
#     <fragments>
#     })();
# Non-iife bundles are copied verbatim (fragments share plain scope). Blank
# lines are ignored; `#` and `;` start a comment. Idempotent: generated/ is
# rebuilt from scratch, patched `generated/main.js` is split into MAIN_CHUNKS
# (`web/generated/main/main-00.js..main-11.js`) via tools/split_main.cjs so
# each chunk fits Chromium/V8's per-entry disk code-cache limit, and every file
# is `node --check`ed when node exists.
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MANIFEST="$SCRIPT_DIR/src.manifest"
GEN_DIR="$SCRIPT_DIR/generated"

die() { printf 'build.sh: %s\n' "$*" >&2; exit 1; }

[ -f "$MANIFEST" ] || die "manifest not found: $MANIFEST"

if [ -n "${TMPDIR:-}" ] && [ -d "$TMPDIR" ] && [ -w "$TMPDIR" ]; then
    TMP_DIR="$TMPDIR"
elif [ -n "${HOME:-}" ] && [ -d "$HOME" ] && [ -w "$HOME" ]; then
    TMP_DIR="$HOME/.tmp"
else
    TMP_DIR="/tmp"
fi
mkdir -p "$TMP_DIR" 2>/dev/null || TMP_DIR="."

REUSED_MAIN_DIR=""
if [ "${AGY_REUSE_MAIN_CHUNKS:-0}" = "1" ] && [ -d "$GEN_DIR/main" ]; then
    ALL_CHUNKS_OK=1
    for ci in $(seq -w 0 11); do
        if [ ! -s "$GEN_DIR/main/main-${ci}.js" ]; then
            ALL_CHUNKS_OK=0
            break
        fi
    done
    if [ "$ALL_CHUNKS_OK" = "1" ] && [ -s "$GEN_DIR/vendor/elk.js" ] && [ -s "$GEN_DIR/vendor/katex.js" ]; then
        REUSED_MAIN_DIR="$(mktemp -d "$TMP_DIR/agy-reused-main.XXXXXX")"
        mv "$GEN_DIR/main" "$REUSED_MAIN_DIR/main"
        mv "$GEN_DIR/vendor" "$REUSED_MAIN_DIR/vendor"
        [ -s "$GEN_DIR/main.js" ] && mv "$GEN_DIR/main.js" "$REUSED_MAIN_DIR/main.js"
        echo "web: reusing cached generated/main/ (AGY_REUSE_MAIN_CHUNKS=1)"
    fi
fi

rm -rf "$GEN_DIR"
mkdir -p "$GEN_DIR"

bundle_tmp="$(mktemp "$TMP_DIR/agy-web-bundle.XXXXXX")"
trap 'rm -f "$bundle_tmp"; [ -n "$REUSED_MAIN_DIR" ] && rm -rf "$REUSED_MAIN_DIR"' EXIT

current_out=""
current_iife=0
have_bundle=0

bundle_names=()
bundle_sizes=()
src_count=0

is_already_iife() {
    local file="$1"
    awk '
    BEGIN { first=""; last=""; in_block=0 }
    {
        line = $0
        if (in_block) {
            if (line ~ /\*\//) {
                sub(/^.*\*\//, "", line)
                in_block = 0
            } else {
                next
            }
        }
        while (line ~ /\/\*.*\*\//) {
            sub(/\/\*.*?\*\//, "", line)
        }
        if (line ~ /\/\*/) {
            sub(/\/\*.*$/, "", line)
            in_block = 1
        }
        sub(/^[ \t]+/, "", line)
        sub(/[ \t]+$/, "", line)
        if (line == "" || line ~ /^\/\//) next
        if (first == "") first = line
        last = line
    }
    END {
        if ((first ~ /^\(function/ || first ~ /^!function/ || first ~ /^\(\(\)/) && (last ~ /\)\(\);?$/ || last ~ /}\)\(\);?$/)) {
            exit 0
        }
        exit 1
    }' "$file"
}

emit_bundle() {
    [ "$have_bundle" -eq 1 ] || return 0
    local dest="$GEN_DIR/$current_out"
    mkdir -p "$(dirname "$dest")"
    if [ "$current_iife" -eq 1 ]; then
        if is_already_iife "$bundle_tmp"; then
            cat "$bundle_tmp" > "$dest"
        else
            {
                printf '(function(){\n'
                cat "$bundle_tmp"
                printf '\n})();\n'
            } > "$dest"
        fi
    else
        cat "$bundle_tmp" > "$dest"
    fi
    local size
    size=$(wc -c < "$dest" | tr -d ' ')
    bundle_names+=("$current_out")
    bundle_sizes+=("$size")
    : > "$bundle_tmp"
    current_out=""
    current_iife=0
    have_bundle=0
}

while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    # trim leading then trailing whitespace
    line="${line#"${line%%[![:space:]]*}"}"
    line="${line%"${line##*[![:space:]]}"}"

    [ -z "$line" ] && continue
    case "$line" in
        '#'*|';'*) continue ;;
    esac

    case "$line" in
        bundle\ *|bundle)
            emit_bundle
            read -r _ a b <<< "$line"
            if [ "${a:-}" = "iife" ]; then
                current_out="${b:-}"
                current_iife=1
            else
                current_out="${a:-}"
                current_iife=0
            fi
            [ -n "$current_out" ] || die "bundle line missing output: $line"
            have_bundle=1
            ;;
        src/*)
            [ "$have_bundle" -eq 1 ] || die "src line before any bundle: $line"
            src_path="$SCRIPT_DIR/$line"
            [ -f "$src_path" ] || die "missing source: $line"
            cat "$src_path" >> "$bundle_tmp"
            printf '\n' >> "$bundle_tmp"
            src_count=$((src_count + 1))
            ;;
        *)
            die "unrecognized manifest line: $line"
            ;;
    esac
done < "$MANIFEST"

emit_bundle

[ "${#bundle_names[@]}" -gt 0 ] || die "no bundles emitted"

if [ -f "$SCRIPT_DIR/compiled_tailwind.css" ] && [ -f "$SCRIPT_DIR/tools/optimize_css.py" ]; then
    PYTHON_CSS_BIN="python3"
    command -v python3 >/dev/null 2>&1 || PYTHON_CSS_BIN="python"
    PURGE_SOURCES=("$SCRIPT_DIR/index.html" "$SCRIPT_DIR/main.js")
    while IFS= read -r srcf; do
        [ -n "$srcf" ] && PURGE_SOURCES+=("$srcf")
    done < <(find "$SCRIPT_DIR/src" "$SCRIPT_DIR/i18n_agy" -type f \( -name '*.js' -o -name '*.json' -o -name '*.html' \) 2>/dev/null || true)
    "$PYTHON_CSS_BIN" -B "$SCRIPT_DIR/tools/optimize_css.py" \
        "$SCRIPT_DIR/compiled_tailwind.css" "$GEN_DIR/compiled_tailwind.css" \
        --split-dir "$GEN_DIR/css" \
        --purge-files "${PURGE_SOURCES[@]}" \
        || { cp -f "$SCRIPT_DIR/compiled_tailwind.css" "$GEN_DIR/compiled_tailwind.css"; mkdir -p "$GEN_DIR/css"; cp -f "$GEN_DIR/compiled_tailwind.css" "$GEN_DIR/css/base.css"; : > "$GEN_DIR/css/deferred.css"; }
fi

MAIN_CHUNKS=12
MAIN_SPLIT_DIR="$GEN_DIR/main"
if [ -n "$REUSED_MAIN_DIR" ] && [ -d "$REUSED_MAIN_DIR/main" ]; then
    mv "$REUSED_MAIN_DIR/main" "$MAIN_SPLIT_DIR"
    [ -d "$REUSED_MAIN_DIR/vendor" ] && mv "$REUSED_MAIN_DIR/vendor" "$GEN_DIR/vendor"
    [ -s "$REUSED_MAIN_DIR/main.js" ] && mv "$REUSED_MAIN_DIR/main.js" "$GEN_DIR/main.js"
else
    # Patch only a staged copy: never dirty the checked-in upstream main.js.
    [ -f "$SCRIPT_DIR/main.js" ] || die "main.js not found"
    [ -f "$SCRIPT_DIR/patch_main.py" ] || die "patch_main.py not found"
    cp -f "$SCRIPT_DIR/main.js" "$GEN_DIR/main.js"
    PYTHON_BIN=""
    if command -v python3 >/dev/null 2>&1 && python3 -c 'import sys; sys.exit(0 if sys.version_info[0] >= 3 else 1)' >/dev/null 2>&1; then
        PYTHON_BIN="python3"
    elif command -v python >/dev/null 2>&1 && python -c 'import sys; sys.exit(0 if sys.version_info[0] >= 3 else 1)' >/dev/null 2>&1; then
        PYTHON_BIN="python"
    else
        die "python3 not found"
    fi
    "$PYTHON_BIN" -B "$SCRIPT_DIR/patch_main.py" "$GEN_DIR/main.js" \
        || die "web/patch_main.py failed"

    if command -v node >/dev/null 2>&1; then
        [ -f "$SCRIPT_DIR/tools/split_main.cjs" ] || die "split_main.cjs not found"
        node --max-old-space-size=1024 "$SCRIPT_DIR/tools/split_main.cjs" "$GEN_DIR/main.js" "$MAIN_SPLIT_DIR" "$MAIN_CHUNKS" \
            || die "split_main failed"
    else
        printf 'build.sh: WARNING: node not found; writing unsplit main-00.js fallback\n' >&2
        mkdir -p "$MAIN_SPLIT_DIR"
        cp -f "$GEN_DIR/main.js" "$MAIN_SPLIT_DIR/main-00.js"
        i=1
        while [ "$i" -lt "$MAIN_CHUNKS" ]; do
            printf "'use strict';\n" > "$MAIN_SPLIT_DIR/$(printf 'main-%02d.js' "$i")"
            i=$((i + 1))
        done
    fi
fi

if [ "${AGY_MINIFY_JS:-1}" != "0" ] && command -v node >/dev/null 2>&1 && [ -f "$SCRIPT_DIR/tools/minify_js.cjs" ]; then
    extra_min=()
    if [ -z "$REUSED_MAIN_DIR" ]; then
        for f in "$MAIN_SPLIT_DIR"/main-*.js; do
            [ -s "$f" ] && extra_min+=("main/$(basename "$f")")
        done
        if [ -d "$GEN_DIR/vendor" ]; then
            for f in "$GEN_DIR"/vendor/*.js; do
                [ -s "$f" ] && extra_min+=("vendor/$(basename "$f")")
            done
        fi
    fi
    node -e '
const fs = require("fs");
const path = require("path");
const { minifyValidated } = require(process.argv[1]);
const genDir = process.argv[2];
let rawTotal = 0, minTotal = 0;
for (const rel of process.argv.slice(3)) {
  const full = path.join(genDir, rel);
  const raw = fs.readFileSync(full, "utf8");
  const out = minifyValidated(raw, rel);
  if (out !== raw) fs.writeFileSync(full, out, "utf8");
  rawTotal += raw.length;
  minTotal += out.length;
}
if (rawTotal > 0) {
  const pct = (((rawTotal - minTotal) / rawTotal) * 100).toFixed(1);
  console.log(`web minify: ${rawTotal} -> ${minTotal} bytes (-${pct}%)`);
}
' "$SCRIPT_DIR/tools/minify_js.cjs" "$GEN_DIR" "${bundle_names[@]}" "${extra_min[@]}"
    i=0
    while [ "$i" -lt "${#bundle_names[@]}" ]; do
        bundle_sizes[$i]=$(wc -c < "$GEN_DIR/${bundle_names[$i]}" | tr -d ' ')
        i=$((i + 1))
    done
fi

printf 'web: generated %d bundle(s) from %d fragment(s)\n' \
    "${#bundle_names[@]}" "$src_count"
i=0
while [ "$i" -lt "${#bundle_names[@]}" ]; do
    printf '  %-42s %8s bytes\n' "${bundle_names[$i]}" "${bundle_sizes[$i]}"
    i=$((i + 1))
done

if command -v node >/dev/null 2>&1; then
    printf 'node syntax check:\n'
    CHECK_FILES=()
    for bname in "${bundle_names[@]}"; do
        CHECK_FILES+=("$GEN_DIR/$bname")
    done
    if [ -z "$REUSED_MAIN_DIR" ]; then
        CHECK_FILES+=("$GEN_DIR/main.js")
        for chunk in "$MAIN_SPLIT_DIR"/main-*.js; do
            [ -f "$chunk" ] || die "missing main chunk: $chunk"
            CHECK_FILES+=("$chunk")
        done
        if [ -d "$GEN_DIR/vendor" ]; then
            for vfile in "$GEN_DIR"/vendor/*.js; do
                [ -f "$vfile" ] && CHECK_FILES+=("$vfile")
            done
        fi
    fi
    node -e '
const fs = require("fs"), path = require("path"), vm = require("vm");
const genDir = process.argv[1];
for (const p of process.argv.slice(2)) {
  try {
    new vm.Script(fs.readFileSync(p, "utf8"), { filename: p });
    console.log("  ok   " + path.relative(genDir, p));
  } catch (err) {
    console.error("node syntax check failed: " + p + "\n" + err.message);
    process.exit(1);
  }
}
' "$GEN_DIR" "${CHECK_FILES[@]}" || die "node syntax check failed"
else
    printf 'node not found; skipped node --check\n'
fi

exit 0
