#!/usr/bin/env bash
# perf_snapshot.sh - Capture device, memory, gfxinfo, and dexopt snapshot via rish.
set -euo pipefail

LABEL="${1:-snapshot}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="$PROJECT_ROOT/build/perf"
mkdir -p "$OUT_DIR"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_FILE="$OUT_DIR/${LABEL}-${STAMP}.txt"

if ! command -v rish >/dev/null 2>&1; then
    echo "[ERROR] rish not found in PATH" >&2
    exit 1
fi

run_rish() {
    local title="$1"
    local cmd="$2"
    {
        echo "=== $title ==="
        rish -c "$cmd" 2>&1 || true
        echo
    } >> "$OUT_FILE"
}

: > "$OUT_FILE"
run_rish "model" "getprop ro.product.model"
run_rish "memtotal" "grep MemTotal /proc/meminfo"
run_rish "display_modes" "dumpsys display | grep -iE 'supportedModes|refreshRate' | head -20"
run_rish "meminfo_ui" "dumpsys meminfo com.agy"
run_rish "meminfo_core" "dumpsys meminfo com.agy:core"
run_rish "processes" "ps -A -o PID,RSS,NAME | grep -E 'com\.agy|language_server|node|sandboxed_process|webview' || true"
run_rish "gfxinfo" "dumpsys gfxinfo com.agy | grep -E 'Total frames|Janky|percentile' || true"
run_rish "dexopt" "dumpsys package dexopt | grep -A4 'com\.agy' || true"

echo "[OK] Wrote snapshot -> $OUT_FILE"
