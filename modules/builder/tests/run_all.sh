#!/usr/bin/env bash
# run_all.sh - Runs syntax validation and tests for modules/builder.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILDER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

GREEN='\033[0;32m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "${BLUE}=== [1/2] Syntax Validation (Python & Shell) ===${NC}"
python3 -B -c 'import ast, pathlib, sys
for p in sorted(pathlib.Path(sys.argv[1]).rglob("*.py")):
    ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
' "$BUILDER_DIR"
echo "  [OK] ast.parse: $BUILDER_DIR"

while IFS= read -r shfile; do
    bash -n "$shfile"
    echo "  [OK] bash -n: $(basename "$shfile")"
done < <(find "$BUILDER_DIR" -name "*.sh")

echo -e "\n${BLUE}=== [2/2] Running Python Unit Tests ===${NC}"
python3 -B -m unittest discover -s "$SCRIPT_DIR" -p "test_*.py"

echo -e "\n${GREEN}=== ALL BUILDER MODULE TESTS PASSED ===${NC}\n"
