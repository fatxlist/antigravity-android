#!/usr/bin/env bash
# test_all_modules.sh - Master test runner for Antigravity v2.
# Usage: bash test_all_modules.sh [--fast|--no-e2e] [--changed [BASE_REF]] [--jobs N] [--verbose]

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$PROJECT_ROOT"

export PYTHONDONTWRITEBYTECODE=1
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}"

RUN_E2E=1
CHANGED_MODE=0
CHANGED_BASE="HEAD"
JOBS="${AGY_TEST_JOBS:-2}"
UNITTEST_VERBOSE=""

while [ $# -gt 0 ]; do
    case "$1" in
        --fast|--no-e2e)
            RUN_E2E=0
            shift
            ;;
        --changed)
            CHANGED_MODE=1
            if [ $# -ge 2 ] && [[ "${2:-}" != -* ]]; then
                CHANGED_BASE="$2"
                shift 2
            else
                shift
            fi
            ;;
        --jobs|-j)
            JOBS="$2"
            shift 2
            ;;
        --verbose|-v)
            UNITTEST_VERBOSE="-v"
            shift
            ;;
        *)
            echo "[WARNING] Unknown argument: $1" >&2
            shift
            ;;
    esac
done

GREEN='\033[0;32m'
BLUE='\033[0;34m'
RED='\033[0;31m'
NC='\033[0m'

TEST_TMP="$(mktemp -d)"
trap 'rm -rf "$TEST_TMP"' EXIT

export AGY_TEST_CORE_BIN="$TEST_TMP/language_server"
export AGY_TEST_CORE_BIN_INPLACE=1

TARGET_SHA="$(python3 -B -c 'import re, pathlib; m=re.search(r"^TARGET_SHA\s*=\s*\"([^\"]+)\"", pathlib.Path("modules/runner/prepare_runtime.py").read_text(), re.M); print(m.group(1) if m else "")')"
if [ -n "$TARGET_SHA" ]; then
    APP_BASE="/data/user/0/com.agy"
    [ -d "/data/user/0/com.agy.dev" ] && [ -w "/data/user/0/com.agy.dev" ] && APP_BASE="/data/user/0/com.agy.dev"
    CACHE_DIR="${AGY_CACHE_DIR:-$APP_BASE/cache}"
    [ -w "$APP_BASE" ] || CACHE_DIR="${AGY_CACHE_DIR:-${TMPDIR:-/tmp}/agy_cache}"
    export AGY_SEED_PATCHED_CACHE="$CACHE_DIR/language_server_patched_${TARGET_SHA:0:8}"
fi

RUN_MODULES=1
RUN_NATIVE=1
RUN_WEB=1
RUN_JAVA=1

if [ "$CHANGED_MODE" = "1" ]; then
    CHANGED_FILES="$(
        {
            git diff --name-only "$CHANGED_BASE" -- 2>/dev/null || true
            git ls-files --others --exclude-standard 2>/dev/null || true
        } | sort -u
    )"
    if [ -z "$CHANGED_FILES" ]; then
        echo "[INFO] No changed files vs $CHANGED_BASE; skipping."
        exit 0
    fi
    RUN_MODULES=0
    RUN_NATIVE=0
    RUN_WEB=0
    RUN_JAVA=0
    RUN_E2E=0
    while IFS= read -r f; do
        [ -n "$f" ] || continue
        case "$f" in
            modules/core/*|modules/patches/*|modules/io/*|modules/env/*|modules/builder/*)
                RUN_MODULES=1
                ;;
            modules/runner/*)
                RUN_MODULES=1
                RUN_E2E=1
                ;;
            native/*|env/*)
                RUN_NATIVE=1
                ;;
            web/*)
                RUN_WEB=1
                ;;
            app/*|config/*)
                RUN_JAVA=1
                ;;
            *)
                RUN_MODULES=1
                RUN_NATIVE=1
                RUN_WEB=1
                RUN_JAVA=1
                RUN_E2E=1
                ;;
        esac
    done <<< "$CHANGED_FILES"
fi

echo -e "\n${BLUE}================================================================${NC}"
echo -e "${BLUE}  ANTIGRAVITY V2 - FULL TEST SUITE (jobs=$JOBS)                 ${NC}"
echo -e "${BLUE}================================================================${NC}\n"

echo -e "${BLUE}>>> [1/12] Checking version consistency...${NC}"
python3 -B "$PROJECT_ROOT/modules/builder/check_versions.py"

run_modules_group() {
    echo -e "\n${BLUE}>>> [2/12] Testing modules/core...${NC}"
    bash "$PROJECT_ROOT/modules/core/tests/run_all.sh"

    echo -e "\n${BLUE}>>> [3/12] Testing modules/patches...${NC}"
    bash "$PROJECT_ROOT/modules/patches/tests/run_all.sh"

    echo -e "\n${BLUE}>>> [4/12] Testing modules/io...${NC}"
    bash "$PROJECT_ROOT/modules/io/tests/run_all.sh"

    echo -e "\n${BLUE}>>> [5/12] Testing modules/env...${NC}"
    bash "$PROJECT_ROOT/modules/env/tests/run_all.sh"

    echo -e "\n${BLUE}>>> [6/12] Testing modules/builder...${NC}"
    bash "$PROJECT_ROOT/modules/builder/tests/run_all.sh"
}

run_native_group() {
    echo -e "\n${BLUE}>>> [7/12] Testing native/agy Rust suite...${NC}"
    if command -v cargo >/dev/null 2>&1; then
        HOST_TRIPLE="$(rustc -vV 2>/dev/null | sed -n 's/^host: //p' | head -n 1 || true)"
        if [ "$HOST_TRIPLE" = "aarch64-linux-android" ] && ! command -v aarch64-linux-android24-clang >/dev/null 2>&1; then
            export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CC:-$(command -v clang)}"
        fi
        cargo test --quiet --manifest-path "$PROJECT_ROOT/native/agy/Cargo.toml"
        cargo build --quiet --bin agy --manifest-path "$PROJECT_ROOT/native/agy/Cargo.toml"
        export AGY_NATIVE_BIN="$PROJECT_ROOT/native/agy/target/debug/agy"
        AGY_DISABLE_NATIVE=1 python3 -B -m unittest "$PROJECT_ROOT/env/tests/test_fix_paths.py" $UNITTEST_VERBOSE
    else
        echo "[SKIP] cargo not found; skipping native/agy Rust tests"
    fi

    echo -e "\n${BLUE}>>> [8/12] Testing env/tests unit suite...${NC}"
    python3 -B -m unittest discover -s "$PROJECT_ROOT/env/tests" $UNITTEST_VERBOSE

    echo -e "\n${BLUE}>>> [9/12] Building env assets and checking invariants...${NC}"
    bash "$PROJECT_ROOT/env/build.sh" assets --if-stale
    bash "$PROJECT_ROOT/env/tests/invariant"
}

run_web_group() {
    echo -e "\n${BLUE}>>> [10/12] Building web bundle and running web tests...${NC}"
    local before_main after_main
    before_main="$(sha256sum "$PROJECT_ROOT/web/main.js" | cut -d' ' -f1)"
    if [ -z "${AGY_REUSE_MAIN_CHUNKS:-}" ] && python3 -B -c '
import os, sys
w = sys.argv[1]
outs = [os.path.join(w, "generated", "main.js")] + [os.path.join(w, "generated", "main", f"main-{i:02d}.js") for i in range(12)]
if not all(os.path.isfile(p) and os.path.getsize(p) > 0 for p in outs):
    sys.exit(1)
out_m = min(os.path.getmtime(p) for p in outs)
ins = [os.path.join(w, "main.js"), os.path.join(w, "patch_main.py"), os.path.join(w, "tools", "split_main.cjs")]
sys.exit(0 if all(os.path.getmtime(p) <= out_m for p in ins) else 1)
' "$PROJECT_ROOT/web"; then
        AGY_REUSE_MAIN_CHUNKS=1 bash "$PROJECT_ROOT/web/build.sh"
    else
        bash "$PROJECT_ROOT/web/build.sh"
    fi
    after_main="$(sha256sum "$PROJECT_ROOT/web/main.js" | cut -d' ' -f1)"
    [ "$before_main" = "$after_main" ] || { echo "web/build.sh modified source main.js" >&2; exit 1; }
    AGY_SELFTEST_INPLACE=1 AGY_SKIP_WEB_PATCHES_TEST=1 bash "$PROJECT_ROOT/web/tests/selftest.sh"
    if command -v node >/dev/null 2>&1; then
        AGY_VERIFY_EXISTING_CHUNKS=1 node "$PROJECT_ROOT/web/tests/test_split_main.mjs"
        node "$PROJECT_ROOT/web/tests/test_web_patches.mjs"
    else
        echo "[SKIP] node not found; skipping web/tests/test_split_main.mjs and web/tests/test_web_patches.mjs"
    fi
}

run_java_group() {
    echo -e "\n${BLUE}>>> [11/12] Running Java unit tests...${NC}"
    bash "$PROJECT_ROOT/app/src/test/run_java_tests.sh"
}

GROUP_NAMES=()
GROUP_CMDS=()
[ "$RUN_MODULES" = "1" ] && { GROUP_NAMES+=("modules"); GROUP_CMDS+=("run_modules_group"); }
[ "$RUN_WEB" = "1" ] && { GROUP_NAMES+=("web"); GROUP_CMDS+=("run_web_group"); }
[ "$RUN_NATIVE" = "1" ] && { GROUP_NAMES+=("native_env"); GROUP_CMDS+=("run_native_group"); }
[ "$RUN_JAVA" = "1" ] && { GROUP_NAMES+=("java"); GROUP_CMDS+=("run_java_group"); }

if [ "${#GROUP_CMDS[@]}" -gt 0 ]; then
    if [ "$JOBS" -le 1 ] || [ "${#GROUP_CMDS[@]}" -eq 1 ]; then
        for fn in "${GROUP_CMDS[@]}"; do
            "$fn"
        done
    else
        PIDS=()
        LOGS=()
        IDX=0
        FAILED=0
        while [ "$IDX" -lt "${#GROUP_CMDS[@]}" ]; do
            BATCH_PIDS=()
            BATCH_LOGS=()
            BATCH_NAMES=()
            while [ "${#BATCH_PIDS[@]}" -lt "$JOBS" ] && [ "$IDX" -lt "${#GROUP_CMDS[@]}" ]; do
                name="${GROUP_NAMES[$IDX]}"
                fn="${GROUP_CMDS[$IDX]}"
                logf="$TEST_TMP/group_${IDX}_${name}.log"
                ( "$fn" ) >"$logf" 2>&1 &
                BATCH_PIDS+=("$!")
                BATCH_LOGS+=("$logf")
                BATCH_NAMES+=("$name")
                IDX=$((IDX + 1))
            done
            for bi in "${!BATCH_PIDS[@]}"; do
                rc=0
                wait "${BATCH_PIDS[$bi]}" || rc=$?
                cat "${BATCH_LOGS[$bi]}"
                if [ "$rc" -ne 0 ]; then
                    echo -e "${RED}[FAIL] Group '${BATCH_NAMES[$bi]}' exited with $rc${NC}" >&2
                    FAILED=1
                fi
            done
        done
        [ "$FAILED" -eq 0 ] || exit 1
    fi
fi

if [ "$RUN_E2E" = "1" ]; then
    echo -e "\n${BLUE}>>> [12/12] Running Live E2E Server & Runtime Test...${NC}"
    AGY_REUSE_RUNTIME=1 bash "$PROJECT_ROOT/modules/runner/test_e2e.sh"
else
    echo -e "\n${BLUE}>>> [12/12] Skipping Live E2E Test (--fast / --no-e2e / --changed)${NC}"
fi

echo -e "\n${GREEN}================================================================${NC}"
echo -e "${GREEN}  ALL SUITES IN ANTIGRAVITY V2 FULLY VERIFIED AND PASSING!      ${NC}"
echo -e "${GREEN}================================================================${NC}\n"
