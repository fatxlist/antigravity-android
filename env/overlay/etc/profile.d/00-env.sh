# 00-env.sh -- core environment of the tlx prefix.
export HOME="${HOME:-$(dirname "$PREFIX")}"
export TMPDIR="$PREFIX/tmp"
export PATH="$PREFIX/bin:/system/bin:${PATH:-}"
if [ -z "${JAVA_HOME:-}" ]; then
    for _agy_jvm in "$PREFIX/lib/jvm/java-17-openjdk" "$PREFIX/lib/jvm/java-21-openjdk" "$PREFIX/lib/jvm"/java-*-openjdk; do
        if [ -x "$_agy_jvm/bin/java" ]; then
            export JAVA_HOME="$_agy_jvm"
            break
        fi
    done
    unset _agy_jvm
fi
if [ -n "${JAVA_HOME:-}" ] && [ -d "$JAVA_HOME/bin" ]; then
    case ":$PATH:" in
        *":$JAVA_HOME/bin:"*) ;;
        *) export PATH="$PATH:$JAVA_HOME/bin" ;;
    esac
fi
export LD_LIBRARY_PATH="$PREFIX/lib"
if [ -f "$PREFIX/lib/liblse_compat.so" ]; then
    export LD_PRELOAD="$PREFIX/lib/liblse_compat.so:$PREFIX/lib/libtermux-exec.so"
else
    export LD_PRELOAD="$PREFIX/lib/libtermux-exec.so"
fi
export TERMUX__PREFIX="$PREFIX"
export TERMUX__ROOTFS="/"
export TERMUX_APP__DATA_DIR="$(dirname "$PREFIX")"
# Bridges set the package id for core-launched tools; derive it for direct shells.
if [ -z "${AGY_APPLICATION_ID:-}" ]; then
    _agy_pkg_dir="$(dirname "$(dirname "$PREFIX")")"
    AGY_APPLICATION_ID="$(basename "$_agy_pkg_dir")"
    unset _agy_pkg_dir
fi
export AGY_APPLICATION_ID
_agy_ca="$PREFIX/etc/tls/cert.pem"
_agy_extra_node="${NODE_EXTRA_CA_CERTS:-}"
_agy_extra_req="${REQUESTS_CA_BUNDLE:-}"
if [ -n "$_agy_extra_node" ] && [ ! -f "$_agy_extra_node" ]; then _agy_extra_node=""; fi
if [ -n "$_agy_extra_req" ] && [ ! -f "$_agy_extra_req" ]; then _agy_extra_req=""; fi
if [ "$_agy_extra_node" = "$_agy_ca" ]; then _agy_extra_node=""; fi
if [ "$_agy_extra_req" = "$_agy_ca" ] || [ "$_agy_extra_req" = "$_agy_extra_node" ]; then _agy_extra_req=""; fi
if [ -f "$_agy_ca" ] && { [ -n "$_agy_extra_node" ] || [ -n "$_agy_extra_req" ]; }; then
    _agy_merged="$TMPDIR/agy-ca-bundle.pem"
    mkdir -p "$TMPDIR" 2>/dev/null || true
    if { cat "$_agy_ca"
         [ -n "$_agy_extra_node" ] && printf '\n' && cat "$_agy_extra_node"
         [ -n "$_agy_extra_req" ] && printf '\n' && cat "$_agy_extra_req"
       } > "$_agy_merged.tmp" 2>/dev/null && mv -f "$_agy_merged.tmp" "$_agy_merged" 2>/dev/null; then
        _agy_ca="$_agy_merged"
    else
        rm -f "$_agy_merged.tmp" 2>/dev/null || true
    fi
    unset _agy_merged
fi
export SSL_CERT_FILE="$_agy_ca"
export CURL_CA_BUNDLE="$_agy_ca"
export GIT_SSL_CAINFO="$_agy_ca"
export REQUESTS_CA_BUNDLE="$_agy_ca"
export PIP_CERT="$_agy_ca"
export AWS_CA_BUNDLE="$_agy_ca"
export GRPC_DEFAULT_SSL_ROOTS_FILE_PATH="$_agy_ca"
export npm_config_cafile="$_agy_ca"
unset _agy_ca _agy_extra_node _agy_extra_req
export GIT_CONFIG_NOSYSTEM=1
export GIT_ATTR_NOSYSTEM=1
export GIT_TEMPLATE_DIR="$PREFIX/share/git-core/templates"
export GIT_EXEC_PATH="$PREFIX/libexec/git-core"
export PAGER="less"
export OPENSSL_CONF="$PREFIX/etc/tls/openssl.cnf"
export LANG="${LANG:-C.UTF-8}"
export TZ="${TZ:-UTC}"
# Drop glibc language_server's netdns=go so Bionic Go tools (gh, go, etc.) use Android DNS.
case ",${GODEBUG:-}," in
    *,netdns=go,*)
        if [ "$GODEBUG" = "netdns=go" ]; then
            unset GODEBUG
        else
            GODEBUG="$(printf '%s' ",$GODEBUG," | sed ':a;s/,netdns=go,/,/g;ta;s/^,//;s/,$//')"
            [ -n "$GODEBUG" ] && export GODEBUG || unset GODEBUG
        fi
        ;;
esac
unset GOMAXPROCS GOGC GOMEMLIMIT MALLOC_ARENA_MAX GLIBC_TUNABLES 2>/dev/null || true
# CPU & toolchain compatibility: baseline ARMv8.0-A with dynamic outline atomics
export CFLAGS="-march=armv8-a -moutline-atomics ${CFLAGS:-}"
export CXXFLAGS="-march=armv8-a -moutline-atomics ${CXXFLAGS:-}"
mkdir -p "$TMPDIR" "$HOME" 2>/dev/null || true
