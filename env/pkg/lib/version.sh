#!/data/data/com.agy/files/usr/bin/bash
# version.sh -- Debian version comparison wrappers.
# Requires PKG_LIB (dir of vercmp.awk).

deb_vercmp() {
    if _has_pkg_core; then
        _pkg_core vercmp "$1" "$2"
        return $?
    fi
    awk -v a="$1" -v b="$2" -f "$PKG_LIB/vercmp.awk"
}
deb_ge() { [ "$(deb_vercmp "$1" "$2")" != "-1" ]; }
deb_gt() { [ "$(deb_vercmp "$1" "$2")" = "1" ]; }
