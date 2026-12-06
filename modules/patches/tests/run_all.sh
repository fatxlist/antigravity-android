#!/usr/bin/env bash
# run_all.sh - Runs syntax validation and all unit tests for modules/patches.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PATCHES_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

GREEN='\033[0;32m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "${BLUE}=== [1/3] Syntax Validation (Python & Shell) ===${NC}"
python3 -B -c 'import ast, pathlib, sys
for p in sorted(pathlib.Path(sys.argv[1]).rglob("*.py")):
    ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
' "$PATCHES_ROOT"
echo "  [OK] ast.parse: $PATCHES_ROOT"

while IFS= read -r shfile; do
    bash -n "$shfile"
    echo "  [OK] bash -n: $(basename "$shfile")"
done < <(find "$PATCHES_ROOT" -name "*.sh")

echo -e "\n${BLUE}=== [2/3] Running Python Unit Tests ===${NC}"
python3 -B -m unittest discover -s "$SCRIPT_DIR" -p "test_*.py"

echo -e "\n${GREEN}=== [3/3] ALL PATCHES MODULE TESTS PASSED (Level 999999+1) ===${NC}\n"
