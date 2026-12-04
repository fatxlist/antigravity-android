#!/usr/bin/env bash
# test_all_modules.sh - Master test runner for the complete Antigravity v2 modular project.

set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$PROJECT_ROOT"

GREEN='\033[0;32m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "\n${BLUE}================================================================${NC}"
echo -e "${BLUE}  ANTIGRAVITY V2 - FULL TEST SUITE                              ${NC}"
echo -e "${BLUE}================================================================${NC}\n"

echo -e "${BLUE}>>> [1/12] Checking version consistency...${NC}"
python3 "$PROJECT_ROOT/modules/builder/check_versions.py"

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

echo -e "\n${BLUE}>>> [7/12] Testing native/agy Rust suite...${NC}"
if command -v cargo >/dev/null 2>&1; then
    HOST_TRIPLE="$(rustc -vV 2>/dev/null | sed -n 's/^host: //p' | head -n 1 || true)"
    if [ "$HOST_TRIPLE" = "aarch64-linux-android" ] && ! command -v aarch64-linux-android24-clang >/dev/null 2>&1; then
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CC:-$(command -v clang)}"
    fi
    cargo test --manifest-path "$PROJECT_ROOT/native/agy/Cargo.toml"
    cargo build --manifest-path "$PROJECT_ROOT/native/agy/Cargo.toml"
    AGY_NATIVE_BIN="$PROJECT_ROOT/native/agy/target/debug/agy" \
        python3 -B -m unittest "$PROJECT_ROOT/env/tests/test_fix_paths.py" -v
else
    echo "[SKIP] cargo not found; skipping native/agy Rust tests"
fi

echo -e "\n${BLUE}>>> [8/12] Testing env/tests unit suite...${NC}"
python3 -B -m unittest discover -s "$PROJECT_ROOT/env/tests" -v

echo -e "\n${BLUE}>>> [9/12] Building env assets and checking invariants...${NC}"
bash "$PROJECT_ROOT/env/build.sh" assets
bash "$PROJECT_ROOT/env/tests/invariant"

echo -e "\n${BLUE}>>> [10/12] Building web bundle and running web tests...${NC}"
bash "$PROJECT_ROOT/web/build.sh"
bash "$PROJECT_ROOT/web/tests/selftest.sh"
if command -v node >/dev/null 2>&1; then
    node "$PROJECT_ROOT/web/tests/test_split_main.mjs"
    node "$PROJECT_ROOT/web/tests/test_web_patches.mjs"
else
    echo "[SKIP] node not found; skipping web/tests/test_split_main.mjs and web/tests/test_web_patches.mjs"
fi

echo -e "\n${BLUE}>>> [11/12] Running Java unit tests...${NC}"
bash "$PROJECT_ROOT/app/src/test/run_java_tests.sh"

echo -e "\n${BLUE}>>> [12/12] Running Live E2E Server & Runtime Test...${NC}"
bash "$PROJECT_ROOT/modules/runner/test_e2e.sh"

echo -e "\n${GREEN}================================================================${NC}"
echo -e "${GREEN}  ALL SUITES IN ANTIGRAVITY V2 FULLY VERIFIED AND PASSING!      ${NC}"
echo -e "${GREEN}================================================================${NC}\n"
