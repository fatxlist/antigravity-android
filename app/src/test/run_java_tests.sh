#!/usr/bin/env bash
# run_java_tests.sh - Compiles Java sources + host JVM unit tests against android.jar and runs them.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
TOOLS_DIR="$PROJECT_ROOT/tools"
ANDROID_JAR="$TOOLS_DIR/android.jar"

if [ ! -f "$ANDROID_JAR" ] && [ -x "$TOOLS_DIR/fetch_build_jars.sh" ]; then
    bash "$TOOLS_DIR/fetch_build_jars.sh"
fi

if [ ! -f "$ANDROID_JAR" ]; then
    echo "[ERROR] Missing android.jar at $ANDROID_JAR" >&2
    exit 1
fi

CACHE_BASE="${TMPDIR:-${HOME:-/tmp}/.tmp}/agy-java-test-cache"
mkdir -p "$CACHE_BASE"

FINGERPRINT="$(python3 -B - "$PROJECT_ROOT" "$ANDROID_JAR" "$SCRIPT_DIR" << 'PYEOF'
import hashlib, os, sys
root, android_jar, test_dir = sys.argv[1], sys.argv[2], sys.argv[3]
h = hashlib.sha256()
st = os.stat(android_jar)
h.update(f"jar:{st.st_size}:{int(st.st_mtime)}".encode())
app_env = os.path.join(root, "config", "app.env")
if os.path.isfile(app_env):
    with open(app_env, "rb") as f:
        h.update(f.read())
for d in (os.path.join(root, "app", "src", "main", "java"), os.path.join(test_dir, "java"), os.path.join(test_dir, "stubs")):
    if not os.path.isdir(d):
        continue
    for r, _, fns in os.walk(d):
        for fn in sorted(fns):
            if fn.endswith(".java"):
                p = os.path.join(r, fn)
                h.update(os.path.relpath(p, root).encode())
                with open(p, "rb") as f:
                    h.update(f.read())
print(h.hexdigest()[:16])
PYEOF
)"

CACHE_DIR="$CACHE_BASE/$FINGERPRINT"
if [ "${AGY_JAVA_TEST_NOCACHE:-0}" = "1" ] || [ ! -f "$CACHE_DIR/.compiled" ]; then
    rm -rf "$CACHE_DIR"
    mkdir -p "$CACHE_DIR/gen" "$CACHE_DIR/classes" "$CACHE_DIR/stubs"

    python3 -B "$PROJECT_ROOT/modules/builder/01_gen_config.py" "$CACHE_DIR" >/dev/null

    python3 -B - "$PROJECT_ROOT/app/src/main/java" "$CACHE_DIR/gen/com/agy/R.java" << 'PYEOF'
import collections, os, re, sys

src_root, out_path = sys.argv[1], sys.argv[2]
refs = collections.defaultdict(set)
for root, _, files in os.walk(src_root):
    for fn in files:
        if fn.endswith(".java"):
            with open(os.path.join(root, fn), encoding="utf-8") as f:
                txt = f.read()
            for t, n in re.findall(r"\bR\.([a-z]+)\.([a-zA-Z0-9_]+)\b", txt):
                refs[t].add(n)

os.makedirs(os.path.dirname(out_path), exist_ok=True)
with open(out_path, "w", encoding="utf-8") as f:
    f.write("package com.agy;\npublic final class R {\n")
    idx = 0x7f010000
    for cls, names in sorted(refs.items()):
        f.write(f"  public static final class {cls} {{\n")
        for n in sorted(names):
            idx += 1
            f.write(f"    public static final int {n} = {idx};\n")
        f.write("  }\n")
    f.write("}\n")
PYEOF

    find "$CACHE_DIR/gen" "$PROJECT_ROOT/app/src/main/java" "$SCRIPT_DIR/java" \
        -name "*.java" > "$CACHE_DIR/sources.txt"

    javac -J-Xmx512m -source 8 -target 8 -encoding UTF-8 -Xlint:all,-deprecation,-options,-serial -Werror \
        -cp "$ANDROID_JAR" \
        -d "$CACHE_DIR/classes" \
        "@$CACHE_DIR/sources.txt"

    if [ -d "$SCRIPT_DIR/stubs" ]; then
        find "$SCRIPT_DIR/stubs" -name "*.java" > "$CACHE_DIR/stubs_sources.txt"
        if [ -s "$CACHE_DIR/stubs_sources.txt" ]; then
            javac -J-Xmx512m -source 8 -target 8 -encoding UTF-8 -Xlint:all,-deprecation,-options,-serial -Werror \
                -d "$CACHE_DIR/stubs" \
                "@$CACHE_DIR/stubs_sources.txt"
        fi
    fi

    : > "$CACHE_DIR/.compiled"
    for old in "$CACHE_BASE"/*; do
        [ -d "$old" ] && [ "$old" != "$CACHE_DIR" ] && rm -rf "$old"
    done
fi

java -Xmx512m -cp "$CACHE_DIR/classes:$CACHE_DIR/stubs:$ANDROID_JAR" com.agy.UnitTests
