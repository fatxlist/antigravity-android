#!/usr/bin/env bash
# fetch_build_jars.sh - Verify or download SHA-256 pinned Android build JARs into tools/.
set -euo pipefail

TOOLS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

ANDROID_JAR_SHA256="4fade8d5e04130bd8ccd74d5fec6c86b01ad75c3ee877ccc5d660255c4c78646"
ANDROID_JAR_URL="https://github.com/Sable/android-platforms/raw/1e98db1a199e8f7f85541af26bfc27019501b132/android-33/android.jar"

R8_JAR_SHA256="a1d7f902d56cfa8d1e8cd64aa250e63549359fcd096eb793286787b1a1e76db1"
R8_JAR_URL="https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.2.42/r8-8.2.42.jar"

verify_sha256() {
    local file="$1" expected="$2" actual
    actual="$(sha256sum "$file" | awk '{print tolower($1)}')"
    if [ "$actual" != "$expected" ]; then
        echo "[ERROR] SHA-256 mismatch for $file: got $actual, expected $expected" >&2
        return 1
    fi
}

ensure_jar() {
    local path="$1" url="$2" expected="$3"
    if [ -f "$path" ]; then
        verify_sha256 "$path" "$expected"
        return 0
    fi
    echo "[*] Fetching $(basename "$path")..."
    curl --proto '=https' --tlsv1.2 -fsSL -o "${path}.tmp" "$url" || {
        rm -f "${path}.tmp"
        return 1
    }
    if ! verify_sha256 "${path}.tmp" "$expected"; then
        rm -f "${path}.tmp"
        return 1
    fi
    mv -f "${path}.tmp" "$path"
}

ensure_android_jar() {
    local dest="$TOOLS_DIR/android.jar"
    local sdk_jar="${ANDROID_HOME:-}/platforms/android-33/android.jar"
    if [ -f "$dest" ]; then
        verify_sha256 "$dest" "$ANDROID_JAR_SHA256"
        return 0
    fi
    if [ -n "${ANDROID_HOME:-}" ] && [ -f "$sdk_jar" ] && verify_sha256 "$sdk_jar" "$ANDROID_JAR_SHA256" 2>/dev/null; then
        echo "[*] Reusing SDK android-33 android.jar..."
        cp -f "$sdk_jar" "${dest}.tmp"
        verify_sha256 "${dest}.tmp" "$ANDROID_JAR_SHA256"
        mv -f "${dest}.tmp" "$dest"
        return 0
    fi
    ensure_jar "$dest" "$ANDROID_JAR_URL" "$ANDROID_JAR_SHA256"
}

ensure_android_jar
ensure_jar "$TOOLS_DIR/r8.jar" "$R8_JAR_URL" "$R8_JAR_SHA256"
echo "[OK] Verified tools/android.jar and tools/r8.jar"
