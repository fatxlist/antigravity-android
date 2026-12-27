#!/usr/bin/env bash
# build_apk.sh - Master orchestrator for building, dexing, packaging, and signing Antigravity APK.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
export BUILD_DIR="$PROJECT_ROOT/build"
export DIST_DIR="$PROJECT_ROOT/dist"
export APP_DIR="$PROJECT_ROOT/app"
export TOOLS_DIR="$PROJECT_ROOT/tools"

if [ -d "/data/user/0/com.agy.dev/files" ] && [ -w "/data/user/0/com.agy.dev/files" ]; then
    export HOME="/data/user/0/com.agy.dev/files"
    export PATH="/data/user/0/com.agy.dev/files/usr/bin:$PATH"
elif [ -d "/data/user/0/com.agy/files" ] && [ -w "/data/user/0/com.agy/files" ]; then
    export HOME="/data/user/0/com.agy/files"
    export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
fi
export LANG=C.UTF-8
export LC_ALL=C.UTF-8

export FAST_BUILD=0
export DEV_MODE=0
export ALLOW_DEBUG_SIGN="${ALLOW_DEBUG_SIGN:-0}"
export REQUIRE_NATIVE="${REQUIRE_NATIVE:-0}"
export NATIVE_CPU="${NATIVE_CPU:-0}"
export TARGET_CPU="${TARGET_CPU:-}"
export RELEASE_OPT="${RELEASE_OPT:-0}"
export SKIP_NATIVE="${AGY_SKIP_NATIVE:-0}"
export SKIP_JNI="${AGY_SKIP_JNI:-0}"
export SIZE_REPORT=0
export CUSTOM_PREFIX=""
export CUSTOM_OUT=""

while [ $# -gt 0 ]; do
    case "$1" in
        --help|-h)
            echo "Usage: bash modules/builder/build_apk.sh [options]"
            echo "  --fast              Fast incremental build"
            echo "  --dev, -d           Build dev edition (com.agy.dev)"
            echo "  --allow-debug-sign  Sign non-dev build with debug keystore"
            echo "  --require-native    Fail if Rust native agy helper cannot be built"
            echo "  --native-cpu        Optimize native libs for host CPU"
            echo "  --target-cpu <cpu>  Target CPU preset (e.g. pixel10; default: armv8-a baseline)"
            echo "  --portable          Force baseline ARMv8-A target"
            echo "  --release-opt       Enable R8 optimization/shrinking"
            echo "  --skip-profgen      Skip baseline profile generation"
            echo "  --skip-native       Skip Rust native helper build"
            echo "  --skip-jni          Skip JNI bridge build"
            echo "  --size-report       Print APK entry size breakdown"
            echo "  --prefix <name>     Custom APK filename prefix"
            echo "  --out, -o <path>    Explicit output APK path"
            echo "  --clean             Clean build artifacts"
            echo "  --clean-all         Deep-clean all outputs and Rust targets"
            exit 0
            ;;
        --fast)
            export FAST_BUILD=1
            shift
            ;;
        --dev|-d)
            export DEV_MODE=1
            shift
            ;;
        --allow-debug-sign)
            export ALLOW_DEBUG_SIGN=1
            shift
            ;;
        --require-native)
            export REQUIRE_NATIVE=1
            shift
            ;;
        --native-cpu)
            export NATIVE_CPU=1
            shift
            ;;
        --target-cpu)
            export TARGET_CPU="$2"
            shift 2
            ;;
        --portable)
            export TARGET_CPU=""
            export NATIVE_CPU=0
            shift
            ;;
        --skip-profgen)
            export AGY_SKIP_PROFGEN=1
            shift
            ;;
        --skip-native)
            export SKIP_NATIVE=1
            shift
            ;;
        --skip-jni)
            export SKIP_JNI=1
            shift
            ;;
        --size-report)
            export SIZE_REPORT=1
            shift
            ;;
        --release-opt)
            export RELEASE_OPT=1
            shift
            ;;
        --prefix)
            export CUSTOM_PREFIX="$2"
            shift 2
            ;;
        --out|-o)
            export CUSTOM_OUT="$2"
            shift 2
            ;;
        --clean)
            rm -rf "$BUILD_DIR" "$PROJECT_ROOT/env/dist" "$PROJECT_ROOT/web/generated"
            find "$PROJECT_ROOT" -type d -name '__pycache__' -exec rm -rf {} + 2>/dev/null || true
            echo "[OK] Cleaned build/, env/dist/, web/generated/, and __pycache__."
            exit 0
            ;;
        --clean-all)
            rm -rf "$BUILD_DIR" "$PROJECT_ROOT/env/dist" "$PROJECT_ROOT/web/generated" \
                   "$PROJECT_ROOT/native/agy/target" "$PROJECT_ROOT/native/agy/target-native" \
                   "$DIST_DIR" "$PROJECT_ROOT/env/bootstrap/bootstrap.tar.gz"
            find "$PROJECT_ROOT" -type d -name '__pycache__' -exec rm -rf {} + 2>/dev/null || true
            echo "[OK] Deep-cleaned all build, Rust target, dist, and bootstrap outputs."
            exit 0
            ;;
        *)
            echo "[WARNING] Unknown argument: $1" >&2
            shift
            ;;
    esac
done

BASE_PREFIX="${CUSTOM_PREFIX:-antigravity}"

if [ -n "$CUSTOM_OUT" ]; then
    OUT_APK="$CUSTOM_OUT"
    EDITION_LABEL="CUSTOM OUTPUT ($OUT_APK)"
elif [ "$DEV_MODE" = "1" ]; then
    OUT_APK="$DIST_DIR/${BASE_PREFIX}-dev.apk"
    EDITION_LABEL="DEV EDITION (com.agy.dev, port 45158, debuggable)"
else
    OUT_APK="$DIST_DIR/${BASE_PREFIX}.apk"
    EDITION_LABEL="RELEASE EDITION (com.agy, port 45157)"
fi

if [ -f "$PROJECT_ROOT/config/tools.env" ]; then
    # shellcheck disable=SC1091
    source "$PROJECT_ROOT/config/tools.env"
fi

if [ "$DEV_MODE" = "1" ] || [ "$ALLOW_DEBUG_SIGN" = "1" ]; then
    SIGN_KEYSTORE="${DEV_KEYSTORE:-$TOOLS_DIR/debug.keystore}"
    SIGN_KEY_ALIAS="${DEV_KEY_ALIAS:-androiddebugkey}"
    SIGN_KEY_PASS="${DEV_KEY_PASS:-android}"
    SIGN_STORE_PASS="${DEV_STORE_PASS:-android}"
    if [ "$DEV_MODE" != "1" ]; then
        echo "[WARNING] Using debug keystore for non-dev build (--allow-debug-sign). Do not distribute as production release." >&2
    fi
else
    SIGN_KEYSTORE="${KEYSTORE:-}"
    SIGN_KEY_ALIAS="${KEY_ALIAS:-}"
    SIGN_KEY_PASS="${KEY_PASS:-}"
    SIGN_STORE_PASS="${STORE_PASS:-}"
    if [ -z "$SIGN_KEYSTORE" ] || [ -z "$SIGN_KEY_ALIAS" ] || [ -z "$SIGN_KEY_PASS" ] || [ -z "$SIGN_STORE_PASS" ]; then
        echo "[ERROR] Missing release signing configuration." >&2
        echo "  Set AGY_RELEASE_KEYSTORE, AGY_RELEASE_KEY_ALIAS, AGY_RELEASE_KEY_PASS, and AGY_RELEASE_STORE_PASS," >&2
        echo "  or pass --dev / --allow-debug-sign for local debug signing." >&2
        exit 1
    fi
fi

if [ ! -f "$SIGN_KEYSTORE" ]; then
    echo "[ERROR] Signing keystore not found: $SIGN_KEYSTORE" >&2
    exit 1
fi
export AGY_SIGN_KEY_PASS="$SIGN_KEY_PASS"
export AGY_SIGN_STORE_PASS="$SIGN_STORE_PASS"


echo "============================================================"
echo "  ANTIGRAVITY V2 APK BUILD PIPELINE"
echo "  $EDITION_LABEL"
if [ "$FAST_BUILD" = "1" ]; then
    echo "  [MODE: FAST ITERATION (UNCOMPRESSED ASSETS & CACHE)]"
fi
echo "============================================================"

# Check host tools
for tool in python3 aapt javac java apksigner; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "[ERROR] Missing required build tool: $tool" >&2
        exit 1
    fi
done

if [ ! -f "$TOOLS_DIR/android.jar" ] || [ ! -f "$TOOLS_DIR/r8.jar" ]; then
    bash "$TOOLS_DIR/fetch_build_jars.sh"
fi

# Clean previous build artifacts (preserve cached runtime/env assets under --fast)
if [ "$FAST_BUILD" = "1" ]; then
    echo "[*] Cleaning build outputs (--fast preserves staged runtime/env/web caches)..."
    rm -rf "$BUILD_DIR/gen" "$BUILD_DIR/res" "$BUILD_DIR/obj" "$BUILD_DIR/dex" \
           "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk" \
           "$BUILD_DIR/mapping.txt"
else
    echo "[*] Cleaning build directories..."
    rm -rf "$BUILD_DIR/gen" "$BUILD_DIR/res" "$BUILD_DIR/obj" "$BUILD_DIR/dex" "$BUILD_DIR/staging" \
           "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk" "$BUILD_DIR/mapping.txt"
fi
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/res" "$BUILD_DIR/obj" "$BUILD_DIR/dex" "$BUILD_DIR/staging" "$DIST_DIR"

# Phase 01: Config Generation (creates BuildConfig.java, gen.xml, and build/AndroidManifest.xml)
echo -e "\n>>> [1/8] Generating Configs..."
python3 "$SCRIPT_DIR/01_gen_config.py" "$BUILD_DIR"

TARGET_MANIFEST="$BUILD_DIR/AndroidManifest.xml"

# Phase 02: Generate R.java
echo -e "\n>>> [2/8] Generating R.java..."
bash "$SCRIPT_DIR/02_r_java.sh" "$BUILD_DIR/gen" "$TARGET_MANIFEST" "$APP_DIR/src/main/res" "$TOOLS_DIR/android.jar" "$BUILD_DIR/res"

# Phase 03: Compile Java Sources
echo -e "\n>>> [3/8] Compiling Java Sources..."
bash "$SCRIPT_DIR/03_compile_java.sh" "$BUILD_DIR/obj" "$BUILD_DIR/gen" "$APP_DIR/src/main/java" "$TOOLS_DIR/android.jar"

# Phase 04: D8 Dexing
echo -e "\n>>> [4/8] Converting Bytecode to classes.dex (D8)..."
bash "$SCRIPT_DIR/04_dex.sh" "$BUILD_DIR/dex" "$BUILD_DIR/obj" "$TOOLS_DIR/r8.jar" "$TOOLS_DIR/android.jar" 24

# Phase 04b: Build Native Rust Helper (optional unless --require-native)
echo -e "\n>>> [4b/8] Building Native Rust Helper..."
if [ "$SKIP_NATIVE" = "1" ]; then
    echo "[*] Skipping native Rust helper (--skip-native)."
elif [ -n "${TARGET_CPU:-}" ]; then
    export AGY_NATIVE_BIN="$BUILD_DIR/native/agy"
    bash "$SCRIPT_DIR/04b_build_native.sh" --target-cpu "$TARGET_CPU" --out "$AGY_NATIVE_BIN"
elif [ "${NATIVE_CPU:-0}" = "1" ]; then
    export AGY_NATIVE_BIN="$BUILD_DIR/native/agy"
    bash "$SCRIPT_DIR/04b_build_native.sh" --native-cpu --out "$AGY_NATIVE_BIN"
else
    unset AGY_NATIVE_BIN || true
    bash "$SCRIPT_DIR/04b_build_native.sh"
fi

# Phase 04c: Build JNI Shared Library (optional fallback to CLI if compiler absent)
echo -e "\n>>> [4c/8] Building JNI Bridge (libagy_jni.so)..."
if [ "$SKIP_JNI" = "1" ]; then
    echo "[*] Skipping JNI bridge (--skip-jni)."
else
    JNI_CPU_ARGS=()
    if [ -n "${TARGET_CPU:-}" ]; then
        JNI_CPU_ARGS=(--target-cpu "$TARGET_CPU")
    elif [ "${NATIVE_CPU:-0}" = "1" ]; then
        JNI_CPU_ARGS=(--native-cpu)
    fi
    bash "$SCRIPT_DIR/04c_build_jni.sh" "${JNI_CPU_ARGS[@]}" --out "$BUILD_DIR/staging/lib"
fi

# Phase 05: Stage Assets
echo -e "\n>>> [5/8] Staging Runtime and Web Assets..."
python3 "$SCRIPT_DIR/05_stage_assets.py" "$BUILD_DIR/staging"

# Phase 06: Generate baseline profile (against dex-only zip to avoid double packaging), then Package & ZipAlign
echo -e "\n>>> [6/8] Packaging and ZipAligning APK..."
if [ "${AGY_SKIP_PROFGEN:-0}" != "1" ]; then
    PROFGEN_BIN=""
    if [ -n "${PROFGEN:-}" ] && [ -x "$PROFGEN" ]; then
        PROFGEN_BIN="$PROFGEN"
    elif command -v profgen >/dev/null 2>&1; then
        PROFGEN_BIN="$(command -v profgen)"
    elif [ -n "${ANDROID_HOME:-}" ] && [ -x "$ANDROID_HOME/cmdline-tools/latest/bin/profgen" ]; then
        PROFGEN_BIN="$ANDROID_HOME/cmdline-tools/latest/bin/profgen"
    elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -x "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/profgen" ]; then
        PROFGEN_BIN="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/profgen"
    elif [ -x "${HOME:-}/android-sdk/cmdline-tools/latest/bin/profgen" ]; then
        PROFGEN_BIN="${HOME:-}/android-sdk/cmdline-tools/latest/bin/profgen"
    elif [ -x "${HOME:-}/Android/Sdk/cmdline-tools/latest/bin/profgen" ]; then
        PROFGEN_BIN="${HOME:-}/Android/Sdk/cmdline-tools/latest/bin/profgen"
    fi
    if [ -n "$PROFGEN_BIN" ]; then
        DEX_ZIP="$BUILD_DIR/dex-only.apk"
        python3 - "$BUILD_DIR/dex/classes.dex" "$DEX_ZIP" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[2], "w", compression=zipfile.ZIP_STORED) as zf:
    zf.write(sys.argv[1], "classes.dex")
PY
        mkdir -p "$BUILD_DIR/staging/assets/dexopt"
        if ! PROFGEN="$PROFGEN_BIN" bash "$TOOLS_DIR/gen_baseline_prof.sh" "$DEX_ZIP" --map "$BUILD_DIR/mapping.txt" --out-dir "$BUILD_DIR/staging/assets/dexopt"; then
            echo "[WARNING] profgen failed; keeping existing baseline.prof" >&2
        fi
        rm -f "$DEX_ZIP"
    else
        echo "[WARNING] profgen missing: shipped baseline.prof may not match this dex"
    fi
fi

bash "$SCRIPT_DIR/06_package.sh" "$BUILD_DIR/aligned.apk" "$TARGET_MANIFEST" "$APP_DIR/src/main/res" "$TOOLS_DIR/android.jar" "$BUILD_DIR/staging/assets" "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/res"

# Phase 07: Verify ZipAlign
echo -e "\n>>> [7/8] Verifying ZipAlign..."
if ! python3 -B "$SCRIPT_DIR/align.py" --check "$BUILD_DIR/aligned.apk" 4; then
    python3 "$SCRIPT_DIR/align.py" "$BUILD_DIR/aligned.apk" "$BUILD_DIR/unaligned.apk" 4
    mv -f "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"
fi

# Phase 08: Sign and Verify APK
echo -e "\n>>> [8/8] Signing and Verifying APK..."
bash "$SCRIPT_DIR/08_sign.sh" "$BUILD_DIR/aligned.apk" "$OUT_APK" "$SIGN_KEYSTORE" "$SIGN_KEY_ALIAS"
bash "$SCRIPT_DIR/09_verify.sh" "$OUT_APK"

echo "============================================================"
echo "  BUILD SUCCESSFUL! APK CREATED:"
echo "  $OUT_APK ($(stat -c%s "$OUT_APK") bytes)"
echo "============================================================"
if [ "$SIZE_REPORT" = "1" ]; then
    python3 - "$OUT_APK" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as zf:
    rows = sorted(((i.compress_size, i.file_size, i.filename) for i in zf.infolist()), reverse=True)[:15]
    print("--- Top 15 APK entries (compressed / raw) ---")
    for c, r, name in rows:
        print(f"  {c/1048576:6.2f} MB / {r/1048576:6.2f} MB  {name}")
PY
fi
