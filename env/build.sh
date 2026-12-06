#!/usr/bin/env bash
# build.sh -- pack the env workspace into APK assets (host build).
#   build.sh bootstrap   bootstrap-aarch64.zip -> bootstrap.tar.gz (symlinks+modes)
#   build.sh assets      stage pkg/overlay/bootstrap into dist/env (1:1)
#   build.sh all
set -eo pipefail

ENV_DIR="$(cd "$(dirname "$0")" && pwd)"
ASSETS="${ASSETS:-$ENV_DIR/dist}"

if python3 -c "import sys" >/dev/null 2>&1; then
    PYTHON="python3"
elif python -c "import sys" >/dev/null 2>&1; then
    PYTHON="python"
else
    printf 'build: python3 not found\n' >&2
    exit 1
fi

log() { printf 'build: %s\n' "$*" >&2; }

build_bootstrap_tar() {
    local zip="$ENV_DIR/bootstrap/bootstrap-aarch64.zip"
    local out="$ENV_DIR/bootstrap/bootstrap.tar.gz"
    [ -f "$zip" ] || { log "missing $zip"; return 1; }
    local extra_args=()
    for deb in "$ENV_DIR/packages"/*.deb; do
        [ -f "$deb" ] && extra_args+=("--extra-deb" "$deb")
    done
    "$PYTHON" -B "$ENV_DIR/scripts/pack_bootstrap.py" --zip "$zip" --out "$out" "${extra_args[@]}"
    log "bootstrap.tar.gz: $(du -h "$out" | cut -f1)"
}

pack_assets() {
    [ -f "$ENV_DIR/bootstrap/bootstrap.tar.gz" ] || build_bootstrap_tar
    local boot_src="$ENV_DIR/bootstrap/bootstrap.tar.gz"
    local boot_dst="$ASSETS/env/bootstrap/bootstrap.tar.gz"
    local reuse_boot=0
    if [ -f "$boot_dst" ]; then
        local src_sig dst_sig
        src_sig="$(stat -c '%s:%Y' "$boot_src" 2>/dev/null || true)"
        dst_sig="$(stat -c '%s:%Y' "$boot_dst" 2>/dev/null || true)"
        [ -n "$src_sig" ] && [ "$src_sig" = "$dst_sig" ] && reuse_boot=1
    fi
    mkdir -p "$ASSETS/env/bootstrap"
    rm -rf "$ASSETS/env/pkg" "$ASSETS/env/overlay" "$ASSETS/env/seed-packages.txt" "$ASSETS/env/manifest.json"
    cp -a "$ENV_DIR/pkg"     "$ASSETS/env/pkg"
    cp -a "$ENV_DIR/overlay" "$ASSETS/env/overlay"
    rm -f "$ASSETS/env/overlay/bin/agy"
    if [ "$reuse_boot" -ne 1 ]; then
        cp -f "$boot_src" "$boot_dst"
    fi
    [ -f "$ENV_DIR/seed-packages.txt" ] && cp -f "$ENV_DIR/seed-packages.txt" "$ASSETS/env/seed-packages.txt" || true
    # Strip any __pycache__/*.pyc and normalize CRLF -> LF on staged text/scripts
    if [ -f "$ASSETS/env/seed-packages.txt" ]; then
        "$PYTHON" -B "$ENV_DIR/scripts/sanitize_stage.py" "$ASSETS/env/pkg" "$ASSETS/env/overlay" "$ASSETS/env/seed-packages.txt"
    else
        "$PYTHON" -B "$ENV_DIR/scripts/sanitize_stage.py" "$ASSETS/env/pkg" "$ASSETS/env/overlay"
    fi
    "$PYTHON" -B "$ENV_DIR/scripts/make_manifest.py" "$ASSETS/env"
    log "assets -> $ASSETS"
    find "$ASSETS" -maxdepth 3 | sed 's/^/  /' >&2
}

assets_is_stale() {
    local manifest="$ASSETS/env/manifest.json"
    [ -f "$manifest" ] || return 0
    "$PYTHON" -B -c '
import os, sys
env_dir, manifest = sys.argv[1], sys.argv[2]
m_mtime = os.path.getmtime(manifest)
skip = os.path.abspath(os.path.join(env_dir, "overlay", "bin", "agy"))
for rel in ("pkg", "overlay", os.path.join("bootstrap", "bootstrap-aarch64.zip"), "seed-packages.txt", "packages"):
    p = os.path.join(env_dir, rel)
    if not os.path.exists(p):
        continue
    if os.path.isfile(p):
        if os.path.getmtime(p) > m_mtime:
            sys.exit(0)
        continue
    for r, dirs, fns in os.walk(p):
        dirs[:] = [d for d in dirs if d != "__pycache__"]
        for fn in fns:
            if fn.endswith((".pyc", ".pyo")) or fn == "README.md":
                continue
            full = os.path.abspath(os.path.join(r, fn))
            if full != skip and os.path.getmtime(full) > m_mtime:
                sys.exit(0)
sys.exit(1)
' "$ENV_DIR" "$manifest" && return 0
    "$PYTHON" -B "$ENV_DIR/scripts/make_manifest.py" --check "$ASSETS/env" >/dev/null 2>&1 || return 0
    return 1
}

case "${1:-all}" in
    bootstrap) build_bootstrap_tar ;;
    assets)
        if [ "${2:-}" = "--if-stale" ] && ! assets_is_stale; then
            log "assets up to date -> $ASSETS"
            exit 0
        fi
        pack_assets
        ;;
    all)       pack_assets ;;
    *) printf 'usage: build.sh [bootstrap|assets [--if-stale]|all]\n' >&2; exit 1 ;;
esac
