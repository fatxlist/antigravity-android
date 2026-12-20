#!/usr/bin/env python3
"""
05_stage_assets.py - Stages runtime, web assets, and manifests into build/staging/assets.
Supports incremental reuse when FAST_BUILD=1 (or --fast).
"""
import concurrent.futures
import json
import os
import shutil
import subprocess
import sys

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
MODULES_DIR = os.path.join(PROJECT_ROOT, "modules")
if MODULES_DIR not in sys.path:
    sys.path.insert(0, MODULES_DIR)

sys.path.insert(0, os.path.join(MODULES_DIR, "core", "manifest"))
import manifest_verifier  # noqa: E402
from runner import prepare_runtime  # noqa: E402
from runner.core_tls import require_bundled_cert  # noqa: E402


_PLUGINS_IGNORE = shutil.ignore_patterns("__pycache__", "*.pyc", "*.pyo", "README.md", ".DS_Store")


def _web_ignore_names(directory, files, web_src):
    ignored = set()
    for name in files:
        if name in ("__pycache__", ".DS_Store", "README.md") or name.endswith((".pyc", ".pyo")):
            ignored.add(name)
    rel_dir = os.path.relpath(directory, web_src)
    if rel_dir == ".":
        for name in ("main.js", "compiled_tailwind.css", "src", "tests", "tools", "build.sh", "patch_main.py", "src.manifest"):
            if name in files:
                ignored.add(name)
    elif rel_dir == "generated":
        if "main.js" in files:
            ignored.add("main.js")
    return ignored


def _latest_mtime(path, skip_files=(), skip_paths=()):
    if not os.path.exists(path):
        return 0.0
    if os.path.isfile(path):
        if os.path.abspath(path) in skip_paths or os.path.basename(path) in skip_files:
            return 0.0
        return os.path.getmtime(path)
    latest = os.path.getmtime(path)
    for root, dirs, files in os.walk(path):
        dirs[:] = [d for d in dirs if d != "__pycache__"]
        for fname in files:
            if fname.endswith((".pyc", ".pyo")) or fname in skip_files:
                continue
            full = os.path.join(root, fname)
            if os.path.abspath(full) in skip_paths:
                continue
            try:
                mt = os.path.getmtime(full)
                if mt > latest:
                    latest = mt
            except OSError:
                pass
    return latest


def can_reuse_staged_runtime(runtime_dst, project_root=PROJECT_ROOT):
    manifest_path = os.path.join(runtime_dst, "manifest.json")
    if not os.path.isfile(manifest_path):
        return False
    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
        files = manifest.get("files", {})
        core_sha = files.get("bin/liblanguage_server.so", "").lower()
        if core_sha != prepare_runtime.TARGET_SHA.lower():
            return False
        manifest_mtime = os.path.getmtime(manifest_path)
        for rel in ("shims", "certs", "seed", "glibc"):
            src_dir = os.path.join(project_root, "modules", "core", rel)
            if _latest_mtime(src_dir) > manifest_mtime:
                return False
        for canonical in (
            os.path.join(project_root, "env", "overlay", "etc", "tls", "cert.pem"),
            os.path.join(project_root, "env", "overlay", "etc", "hosts"),
            os.path.join(project_root, "env", "overlay", "etc", "antigravity"),
            os.path.join(project_root, "env", "overlay", "bin", "rish"),
        ):
            if _latest_mtime(canonical) > manifest_mtime:
                return False
        native_agy = os.environ.get("AGY_NATIVE_BIN") or os.path.join(project_root, "env", "overlay", "bin", "agy")
        if os.path.isfile(native_agy):
            if _latest_mtime(native_agy) > manifest_mtime:
                return False
            if files.get("bin/agy", "").lower() != manifest_verifier.hash_file(native_agy).lower():
                return False
        return bool(manifest_verifier.verify_manifest(manifest_path, runtime_dst))
    except Exception:
        return False


def env_assets_need_rebuild(project_root=PROJECT_ROOT):
    env_root = os.path.join(project_root, "env")
    env_dist = os.path.join(env_root, "dist", "env")
    manifest_file = os.path.join(env_dist, "manifest.json")
    if not os.path.isfile(manifest_file):
        return True
    manifest_mtime = os.path.getmtime(manifest_file)
    skip_paths = {os.path.abspath(os.path.join(env_root, "overlay", "bin", "agy"))}
    for rel in ("pkg", "overlay", os.path.join("bootstrap", "bootstrap-aarch64.zip"), "seed-packages.txt", "packages"):
        if _latest_mtime(os.path.join(env_root, rel), skip_files=("README.md",), skip_paths=skip_paths) > manifest_mtime:
            return True
    res = subprocess.run(
        [sys.executable, "-B", os.path.join(env_root, "scripts", "make_manifest.py"), "--check", env_dist],
        capture_output=True,
        text=True,
    )
    return res.returncode != 0


def can_reuse_staged_env(env_src, env_dst):
    src_manifest = os.path.join(env_src, "manifest.json")
    dst_manifest = os.path.join(env_dst, "manifest.json")
    dst_tar = os.path.join(env_dst, "bootstrap", "bootstrap.tar.gz")
    if not (os.path.isfile(src_manifest) and os.path.isfile(dst_manifest) and os.path.isfile(dst_tar)):
        return False
    try:
        with open(src_manifest, "rb") as fs, open(dst_manifest, "rb") as fd:
            return fs.read() == fd.read()
    except OSError:
        return False


def web_generated_needs_rebuild(web_src):
    gen_dir = os.path.join(web_src, "generated")
    required_outputs = (
        os.path.join(gen_dir, "main", "main-00.js"),
        os.path.join(gen_dir, "main", "main-11.js"),
        os.path.join(gen_dir, "vendor", "elk.js"),
        os.path.join(gen_dir, "vendor", "katex.js"),
        os.path.join(gen_dir, "bridge.core.js"),
        os.path.join(gen_dir, "compiled_tailwind.css"),
        os.path.join(gen_dir, "css", "base.css"),
        os.path.join(gen_dir, "css", "deferred.css"),
        os.path.join(gen_dir, "patches", "web_optimizations.js"),
        os.path.join(gen_dir, "patches", "mobile_bridge.js"),
        os.path.join(gen_dir, "routes", "settings.js"),
        os.path.join(gen_dir, "routes", "account.js"),
    )
    mtimes = []
    for out_path in required_outputs:
        if not os.path.isfile(out_path):
            return True
        mtimes.append(os.path.getmtime(out_path))
    gen_mtime = min(mtimes)
    for rel in ("main.js", "compiled_tailwind.css", "patch_main.py", "src.manifest", "index.html", "build.sh", "src", "tools"):
        if _latest_mtime(os.path.join(web_src, rel)) > gen_mtime:
            return True
    return False


def write_web_manifest(web_dst):
    files_map = {}
    for root, dirs, files in os.walk(web_dst):
        dirs.sort()
        for fname in sorted(files):
            if fname == "manifest.json":
                continue
            full = os.path.join(root, fname)
            rel = os.path.relpath(full, web_dst).replace(os.sep, "/")
            files_map[rel] = os.path.getsize(full)
    manifest_path = os.path.join(web_dst, "manifest.json")
    with open(manifest_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump({"files": files_map}, f, sort_keys=True, separators=(",", ":"))
    return manifest_path


def stage_assets(staging_dir, fast_build=False):
    assets_dir = os.path.join(staging_dir, "assets")
    runtime_dst = os.path.join(assets_dir, "runtime")
    web_dst = os.path.join(assets_dir, "web")
    os.makedirs(assets_dir, exist_ok=True)

    def _stage_runtime():
        if fast_build and can_reuse_staged_runtime(runtime_dst, PROJECT_ROOT):
            print(f"[FAST] Reusing verified staged runtime assets -> {runtime_dst}")
        else:
            print(f"[*] Staging fully patched runtime assets -> {runtime_dst}...")
            native_agy = os.environ.get("AGY_NATIVE_BIN") or os.path.join(PROJECT_ROOT, "env", "overlay", "bin", "agy")
            ok = prepare_runtime.prepare(dest_runtime_dir=runtime_dst, native_agy_bin=native_agy)
            if not ok:
                raise RuntimeError("Failed to prepare and stage runtime assets!")
        require_bundled_cert(os.path.join(runtime_dst, "bin", "liblanguage_server.so"), PROJECT_ROOT)

    def _stage_web():
        web_src = os.path.join(PROJECT_ROOT, "web")
        if os.path.isdir(web_src):
            web_build_script = os.path.join(web_src, "build.sh")
            if os.path.isfile(web_build_script):
                if fast_build and not web_generated_needs_rebuild(web_src):
                    print(f"[FAST] Reusing up-to-date web bundles -> {os.path.join(web_src, 'generated')}")
                else:
                    print(f"[*] Building web bundles via {web_build_script}...")
                    subprocess.check_call(["bash", web_build_script], cwd=PROJECT_ROOT)

            print(f"[*] Staging web assets from {web_src} -> {web_dst}...")
            if os.path.exists(web_dst):
                shutil.rmtree(web_dst)

            shutil.copytree(web_src, web_dst, ignore=lambda d, f: _web_ignore_names(d, f, web_src))
            write_web_manifest(web_dst)
            print(f"[OK] Staged web assets.")

    def _stage_env():
        env_src = os.path.join(PROJECT_ROOT, "env", "dist", "env")
        env_dst = os.path.join(assets_dir, "env")
        if env_assets_need_rebuild(PROJECT_ROOT):
            print(f"[*] env manifest missing or stale, rebuilding env assets...")
            subprocess.check_call(["bash", os.path.join(PROJECT_ROOT, "env", "build.sh"), "assets"])
        can_reuse_env = fast_build and can_reuse_staged_env(env_src, env_dst)
        if can_reuse_env:
            print(f"[FAST] Reusing verified staged env assets -> {env_dst}")
        else:
            print(f"[*] Staging env assets from {env_src} -> {env_dst}...")
            if os.path.exists(env_dst):
                shutil.rmtree(env_dst)
            shutil.copytree(env_src, env_dst)
            print(f"[OK] Staged env assets.")

    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        futures = [
            pool.submit(_stage_runtime),
            pool.submit(_stage_web),
            pool.submit(_stage_env),
        ]
        for fut in futures:
            fut.result()

    plugins_src = os.path.join(PROJECT_ROOT, "plugins")
    plugins_dst = os.path.join(assets_dir, "plugins")
    if os.path.exists(plugins_dst):
        shutil.rmtree(plugins_dst)
    if os.path.isdir(plugins_src):
        print(f"[*] Staging plugins from {plugins_src} -> {plugins_dst}...")
        shutil.copytree(plugins_src, plugins_dst, ignore=_PLUGINS_IGNORE)
        print(f"[OK] Staged plugins assets.")

    baseline_prof = os.path.join(PROJECT_ROOT, "env", "baseline.prof")
    if os.path.isfile(baseline_prof):
        dexopt_dst = os.path.join(assets_dir, "dexopt")
        os.makedirs(dexopt_dst, exist_ok=True)
        shutil.copy2(baseline_prof, os.path.join(dexopt_dst, "baseline.prof"))
        prof_m = os.path.join(PROJECT_ROOT, "env", "baseline.profm")
        if os.path.isfile(prof_m):
            shutil.copy2(prof_m, os.path.join(dexopt_dst, "baseline.profm"))
        print(f"[OK] Staged ART baseline profile -> {dexopt_dst}")

    print(f"[OK] Staged all assets into {assets_dir}")
    return assets_dir


def main():
    fast_build = os.environ.get("FAST_BUILD") == "1"
    staging_dir = os.path.join(PROJECT_ROOT, "build", "staging")
    for arg in sys.argv[1:]:
        if arg == "--fast":
            fast_build = True
        elif not arg.startswith("-"):
            staging_dir = arg
    stage_assets(staging_dir, fast_build=fast_build)


if __name__ == "__main__":
    main()
