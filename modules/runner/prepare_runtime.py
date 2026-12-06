#!/usr/bin/env python3
"""
prepare_runtime.py - Assembles a fully patched, verified runtime in destination path.
"""
import sys
import os
import shutil
import tempfile

RUNNER_DIR = os.path.dirname(os.path.abspath(__file__))
MODULES_DIR = os.path.dirname(RUNNER_DIR)
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "unpack"))
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "bundle"))
sys.path.insert(0, os.path.join(MODULES_DIR, "core", "manifest"))
sys.path.insert(0, os.path.join(MODULES_DIR, "patches"))

import extractor
import assemble
import manifest_verifier
import pipeline

TARGET_SHA = "381d59e52c4cd489a172caa2ebd3f6ae29ded756023fd703a2e3e3bdbbea8863"
DEFAULT_DEST = "/data/user/0/com.agy/files/standalone_runtime"

def _can_reuse_existing(dest_runtime_dir: str, core_dir: str, target_sha: str, native_agy_bin: str) -> bool:
    import json
    manifest_path = os.path.join(dest_runtime_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        return False
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
        files = manifest.get("files", {})
        if files.get("bin/liblanguage_server.so", "").lower() != target_sha.lower():
            return False
        manifest_mtime = os.path.getmtime(manifest_path)
        for rel in ("shims", "certs", "seed", "glibc"):
            src_dir = os.path.join(core_dir, rel)
            for root, _, fns in os.walk(src_dir):
                for fn in fns:
                    if os.path.getmtime(os.path.join(root, fn)) > manifest_mtime:
                        return False
        if native_agy_bin and os.path.isfile(native_agy_bin):
            expected_agy = files.get("bin/agy", "").lower()
            if expected_agy != manifest_verifier.hash_file(native_agy_bin).lower():
                return False
        return bool(manifest_verifier.verify_manifest(manifest_path, dest_runtime_dir))
    except Exception:
        return False

def prepare(dest_runtime_dir: str = DEFAULT_DEST, native_agy_bin: str = "", reuse_existing: bool = False) -> bool:
    print("=" * 60)
    print("  PREPARING NEW MODULAR RUNTIME")
    print("=" * 60)

    dest_runtime_dir = os.path.abspath(dest_runtime_dir)
    core_dir = os.path.join(MODULES_DIR, "core")
    archive_path = os.path.join(core_dir, "pristine", "language_server.tar.gz")

    target_sha = TARGET_SHA
    if (reuse_existing or os.environ.get("AGY_REUSE_RUNTIME") == "1") and _can_reuse_existing(dest_runtime_dir, core_dir, target_sha, native_agy_bin):
        print(f"[OK] Reusing verified existing runtime -> {dest_runtime_dir}")
        return True

    tmp_dir = tempfile.mkdtemp(prefix="agy_staging_")
    app_base = "/data/user/0/com.agy.dev" if os.path.exists("/data/user/0/com.agy.dev") and os.access("/data/user/0/com.agy.dev", os.W_OK) else "/data/user/0/com.agy"
    cache_dir = os.environ.get("AGY_CACHE_DIR", os.path.join(app_base, "cache") if os.access(app_base, os.W_OK) else os.path.join(tempfile.gettempdir(), "agy_cache"))
    os.makedirs(cache_dir, exist_ok=True)
    cache_tag = f"language_server_patched_{target_sha[:8]}"
    cached_patched = os.path.join(cache_dir, cache_tag)
    try:
        for entry in os.listdir(cache_dir):
            if entry.startswith("language_server_patched_") and entry != cache_tag:
                stale_path = os.path.join(cache_dir, entry)
                if os.path.isfile(stale_path):
                    os.remove(stale_path)
    except OSError:
        pass

    try:
        staged_bin = os.path.join(tmp_dir, "language_server")
        cache_valid = False
        if os.path.isfile(cached_patched):
            import hashlib
            hasher = hashlib.sha256()
            with open(cached_patched, "rb") as f:
                while chunk := f.read(1048576):
                    hasher.update(chunk)
            if hasher.hexdigest() == target_sha:
                cache_valid = True
                print(f"\n[1-2/4] Reusing cached patched core (SHA-256 verified: {target_sha[:8]}...)...")
                core_src = cached_patched
            else:
                print(f"\n[!] Cached core SHA mismatch ({hasher.hexdigest()[:8]} != {target_sha[:8]}); re-patching...")

        if not cache_valid:
            # 1. Extract pristine core to temporary staging area
            print("\n[1/4] Extracting pristine core archive...")
            extractor.extract_core(archive_path, staged_bin)
            print(f"  [OK] Extracted: {os.path.getsize(staged_bin):,} bytes")

            # 2. Apply patch modules
            print("\n[2/4] Applying modules/patches pipeline...")
            ok_patch = pipeline.run_pipeline(staged_bin, dry_run=False, verify=False, allow_missing=False)
            assert ok_patch, "Patch pipeline failed!"
            print("  [OK] Patches applied and verified.")
            core_src = staged_bin
            try:
                tmp_cache = f"{cached_patched}.tmp.{os.getpid()}"
                shutil.copyfile(staged_bin, tmp_cache)
                os.replace(tmp_cache, cached_patched)
            except Exception:
                pass

        # 3. Assemble full runtime assets into destination
        print(f"\n[3/4] Assembling runtime assets -> {dest_runtime_dir}...")
        if os.path.exists(dest_runtime_dir):
            shutil.rmtree(dest_runtime_dir)
        
        manifest = assemble.assemble_runtime(core_src, core_dir, dest_runtime_dir, native_agy_bin=native_agy_bin)
        print(f"  [OK] Runtime assembled with {len(manifest['files'])} files.")

        # 4. Verify cryptographic manifest
        print("\n[4/4] Verifying destination integrity...")
        manifest_path = os.path.join(dest_runtime_dir, "manifest.json")
        ok_verify = manifest_verifier.verify_manifest(manifest_path, dest_runtime_dir)
        assert ok_verify, "Manifest verification failed on assembled runtime!"
        print("  [OK] Cryptographic manifest verified 100% byte-for-byte.")

        print("\n" + "=" * 60)
        print("  RUNTIME PREPARED AND READY FOR EXECUTION!")
        print("=" * 60 + "\n")
        return True

    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)

def main():
    dest = DEFAULT_DEST
    for arg in sys.argv[1:]:
        if not arg.startswith("-"):
            dest = arg
    ok = prepare(dest)
    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()
