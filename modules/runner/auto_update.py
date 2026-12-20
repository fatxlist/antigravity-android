#!/usr/bin/env python3
"""
auto_update.py - Automated upstream Antigravity Linux ARM64 checker, extractor,
patch verifier, and metadata updater for CI and local automation.
"""
import argparse
import hashlib
import io
import json
import os
import re
import shutil
import struct
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from typing import Dict, Optional, Tuple

RUNNER_DIR = os.path.dirname(os.path.abspath(__file__))
MODULES_DIR = os.path.dirname(RUNNER_DIR)
PROJECT_ROOT = os.path.dirname(MODULES_DIR)

sys.path.insert(0, os.path.join(MODULES_DIR, "patches"))
import pipeline  # noqa: E402
if __package__:
    from .core_tls import require_bundled_cert
else:
    from core_tls import require_bundled_cert

DOWNLOAD_PAGE_URL = "https://antigravity.google/download"
UPSTREAM_URL_RE = re.compile(
    r"https://storage\.googleapis\.com/antigravity-public/antigravity-hub/"
    r"([0-9]+\.[0-9]+\.[0-9]+)-([0-9]+)/linux-arm/Antigravity\.tar\.gz"
)

CUSTOM_WEB_FILES = {
    "index.html",
    "README.md",
    "antigravity-icon.png",
    "build.sh",
    "compact_layout.css",
    "custom_provider.css",
    "m3_expressive.css",
    "patch_main.py",
    "src.manifest",
    "test_harness.html",
}
CUSTOM_WEB_DIRS = {"src", "tests", "generated", "i18n_agy"}


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1048576)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().lower()


def parse_env_file(path: str) -> Dict[str, str]:
    vals: Dict[str, str] = {}
    with open(path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            vals[k.strip()] = v.strip()
    return vals


def fetch_upstream_release(url: str = DOWNLOAD_PAGE_URL) -> Tuple[str, str, str, str]:
    """Return (version, build_id, build_tag, tarball_url) from antigravity.google/download."""
    req = urllib.request.Request(
        url, headers={"User-Agent": "Antigravity-Android-AutoUpdater/1.0"}
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        html = resp.read().decode("utf-8", errors="replace")
    m = UPSTREAM_URL_RE.search(html)
    if not m:
        raise RuntimeError(f"Could not find linux-arm Antigravity.tar.gz URL in {url}")
    ver, build_id = m.group(1), m.group(2)
    return ver, build_id, f"{ver}-{build_id}", m.group(0)


def _safe_extract_zip(zf: zipfile.ZipFile, dest_dir: str) -> int:
    os.makedirs(dest_dir, exist_ok=True)
    dest_real = os.path.realpath(dest_dir)
    extracted = 0
    for info in zf.infolist():
        if ((info.external_attr >> 16) & 0o170000) == 0o120000:
            raise ValueError(f"Unsafe zip symlink entry: {info.filename!r}")
        raw = info.filename.replace("\\", "/")
        if "\x00" in raw or raw.startswith("/"):
            raise ValueError(f"Unsafe zip entry path: {info.filename!r}")
        parts = [p for p in raw.split("/") if p and p != "."]
        if not parts:
            continue
        if ":" in parts[0] or any(p == ".." for p in parts):
            raise ValueError(f"Unsafe zip entry path: {info.filename!r}")
        if info.is_dir() or raw.endswith("/"):
            continue
        target = os.path.realpath(os.path.join(dest_real, *parts))
        if os.path.commonpath([dest_real, target]) != dest_real or target == dest_real:
            raise ValueError(f"Zip entry escapes destination: {info.filename!r}")
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with zf.open(info, "r") as src, open(target, "wb") as dst:
            shutil.copyfileobj(src, dst, 1048576)
        extracted += 1
    return extracted


def extract_embedded_web_zip(core_bytes: bytes, dest_dir: str) -> int:
    """Locate and extract the embedded web asset ZIP inside language_server."""
    pos = len(core_bytes)
    while True:
        eocd = core_bytes.rfind(b"PK\x05\x06", 0, pos)
        if eocd < 0:
            raise RuntimeError("Embedded web asset ZIP EOCD not found in language_server")
        if eocd + 22 <= len(core_bytes):
            cd_size, cd_off = struct.unpack_from("<II", core_bytes, eocd + 12)
            zip_start = eocd - cd_size - cd_off
            if 0 <= zip_start < eocd:
                try:
                    zf = zipfile.ZipFile(io.BytesIO(core_bytes[zip_start:eocd + 22]))
                    names = zf.namelist()
                    if "main.js" in names and "compiled_tailwind.css" in names:
                        return _safe_extract_zip(zf, dest_dir)
                except zipfile.BadZipFile:
                    pass
        pos = eocd


def sync_web_assets(extracted_dir: str, web_dir: str) -> int:
    """Sync upstream web assets into web/, preserving Android custom files and dirs."""
    copied = 0
    for root, dirs, files in os.walk(extracted_dir):
        rel_root = os.path.relpath(root, extracted_dir)
        if rel_root == ".":
            dirs[:] = [d for d in dirs if d not in CUSTOM_WEB_DIRS]
        for fname in files:
            rel_path = fname if rel_root == "." else os.path.join(rel_root, fname)
            norm_rel = rel_path.replace(os.sep, "/")
            if norm_rel == "i18n/en-XA.json":
                continue
            if rel_path in CUSTOM_WEB_FILES or rel_path.split(os.sep)[0] in CUSTOM_WEB_DIRS:
                continue
            src = os.path.join(root, fname)
            dst = os.path.join(web_dir, rel_path)
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            shutil.copy2(src, dst)
            copied += 1
    return copied


def pack_pristine_archive(bin_path: str, dest_tar_gz: str) -> str:
    """Create pristine language_server.tar.gz atomically and return its SHA-256."""
    os.makedirs(os.path.dirname(dest_tar_gz), exist_ok=True)
    tmp_tar = dest_tar_gz + ".tmp"
    with tarfile.open(tmp_tar, "w:gz", compresslevel=6) as tf:
        ti = tf.gettarinfo(bin_path, arcname="language_server")
        ti.mode = 0o755
        with open(bin_path, "rb") as f:
            tf.addfile(ti, f)
    os.replace(tmp_tar, dest_tar_gz)
    return sha256_file(dest_tar_gz)


def replace_regex_once(path: str, pattern: str, repl: str, flags: int = 0) -> None:
    with open(path, "r", encoding="utf-8") as f:
        text = f.read()
    new_text, count = re.subn(pattern, repl, text, count=1, flags=flags)
    if count != 1:
        raise RuntimeError(f"Expected 1 match for {pattern!r} in {path}, got {count}")
    with open(path, "w", encoding="utf-8") as f:
        f.write(new_text)


def update_metadata_files(
    root: str,
    core_ver: str,
    build_tag: str,
    archive_sha: str,
    raw_sha: str,
    raw_size: int,
    final_sha: str,
) -> None:
    """Update core specs, checksums, test expectations, and Core badges."""
    app_env = os.path.join(root, "config", "app.env")
    replace_regex_once(app_env, r"^CORE_VERSION=.*$", f"CORE_VERSION={core_ver}", re.M)
    with open(app_env, "r", encoding="utf-8") as f:
        if re.search(r"^IDE_VERSION=", f.read(), re.M):
            replace_regex_once(app_env, r"^IDE_VERSION=.*$", f"IDE_VERSION={core_ver}", re.M)

    ver_env = os.path.join(root, "modules", "core", "spec", "version.env")
    replace_regex_once(ver_env, r"^CORE_VERSION=.*$", f"CORE_VERSION={core_ver}", re.M)
    replace_regex_once(ver_env, r"^CORE_BUILD_TAG=.*$", f"CORE_BUILD_TAG={build_tag}", re.M)

    checksums_path = os.path.join(root, "modules", "core", "spec", "checksums.json")
    checksums = {
        "archive": {"filename": "language_server.tar.gz", "sha256": archive_sha},
        "binary": {"filename": "language_server", "sha256": raw_sha, "size": raw_size},
    }
    with open(checksums_path, "w", encoding="utf-8") as f:
        json.dump(checksums, f, indent=2)
        f.write("\n")

    prep = os.path.join(root, "modules", "runner", "prepare_runtime.py")
    replace_regex_once(prep, r'^TARGET_SHA = ".*"$', f'TARGET_SHA = "{final_sha}"', re.M)

    full_test = os.path.join(root, "modules", "patches", "tests", "test_full_pipeline.py")
    replace_regex_once(full_test, r'^EXPECTED_FINAL_SHA = ".*"$', f'EXPECTED_FINAL_SHA = "{final_sha}"', re.M)

    elf_test = os.path.join(root, "modules", "core", "tests", "test_elf_validator.py")
    replace_regex_once(elf_test, r'expected_archive_sha = "[^"]+"', f'expected_archive_sha = "{archive_sha}"')

    verify_pipe = os.path.join(root, "modules", "core", "validate", "verify_pipeline.py")
    replace_regex_once(verify_pipe, r'expected_archive_sha = "[^"]+"', f'expected_archive_sha = "{archive_sha}"')
    replace_regex_once(verify_pipe, r"ANTIGRAVITY NEW CORE VERIFICATION PIPELINE \(v[^)]+\)",
                       f"ANTIGRAVITY NEW CORE VERIFICATION PIPELINE (v{core_ver})")

    for readme_name, prefix in (("README.md", "badge/Core-v"), ("README.ru.md", "badge/Ядро-v")):
        rp = os.path.join(root, readme_name)
        if os.path.isfile(rp):
            replace_regex_once(rp, rf"{re.escape(prefix)}[0-9]+\.[0-9]+\.[0-9]+-", f"{prefix}{core_ver}-")


def cmd_check(root: str, force: bool, github_output: Optional[str]) -> int:
    ver_env = parse_env_file(os.path.join(root, "modules", "core", "spec", "version.env"))
    cur_tag = ver_env.get("CORE_BUILD_TAG", "")
    cur_core = ver_env.get("CORE_VERSION", "")
    up_ver, up_build, up_tag, up_url = fetch_upstream_release()
    needs = force or (up_tag != cur_tag)
    print(f"[auto_update] current={cur_core} ({cur_tag}) upstream={up_ver} ({up_tag}) needs_update={needs}")
    if github_output:
        with open(github_output, "a", encoding="utf-8") as f:
            f.write(f"needs_update={'true' if needs else 'false'}\n")
            f.write(f"upstream_version={up_ver}\n")
            f.write(f"upstream_build_id={up_build}\n")
            f.write(f"upstream_build_tag={up_tag}\n")
            f.write(f"upstream_url={up_url}\n")
    return 0


def cmd_apply(root: str, force: bool, summary_out: Optional[str]) -> int:
    ver_env = parse_env_file(os.path.join(root, "modules", "core", "spec", "version.env"))
    cur_tag = ver_env.get("CORE_BUILD_TAG", "")
    up_ver, up_build, up_tag, up_url = fetch_upstream_release()
    if not force and up_tag == cur_tag:
        print(f"[auto_update] already at latest build {up_tag}")
        return 0

    tmp = tempfile.mkdtemp(prefix="agy_autoupdate_")
    try:
        tgz = os.path.join(tmp, "Antigravity.tar.gz")
        print(f"[auto_update] downloading {up_url}...")
        req = urllib.request.Request(up_url, headers={"User-Agent": "Antigravity-Android-AutoUpdater/1.0"})
        with urllib.request.urlopen(req, timeout=300) as resp, open(tgz, "wb") as out:
            shutil.copyfileobj(resp, out, 1048576)

        ext_bin = os.path.join(tmp, "language_server")
        with tarfile.open(tgz, "r:gz") as tf:
            member = tf.getmember("Antigravity-arm64/resources/bin/language_server")
            src_f = tf.extractfile(member)
            if src_f is None:
                raise RuntimeError("Missing language_server inside upstream archive")
            with open(ext_bin, "wb") as out:
                shutil.copyfileobj(src_f, out, 1048576)

        require_bundled_cert(ext_bin, root)
        raw_sha = sha256_file(ext_bin)
        raw_size = os.path.getsize(ext_bin)
        with open(ext_bin, "rb") as f:
            core_bytes = f.read()

        web_ext_dir = os.path.join(tmp, "web_ext")
        extract_embedded_web_zip(core_bytes, web_ext_dir)
        synced = sync_web_assets(web_ext_dir, os.path.join(root, "web"))
        print(f"[auto_update] synced {synced} upstream web files")

        patched_bin = os.path.join(tmp, "language_server.patched")
        shutil.copyfile(ext_bin, patched_bin)
        if not pipeline.run_pipeline(patched_bin, verify=False, dry_run=False, allow_missing=False):
            raise RuntimeError("Patch pipeline failed on upstream binary")
        if not pipeline.run_pipeline(patched_bin, verify=True, dry_run=False, allow_missing=False):
            raise RuntimeError("Patch verification failed on upstream binary")

        final_sha = sha256_file(patched_bin)
        archive_path = os.path.join(root, "modules", "core", "pristine", "language_server.tar.gz")
        archive_sha = pack_pristine_archive(ext_bin, archive_path)

        update_metadata_files(root, up_ver, up_tag, archive_sha, raw_sha, raw_size, final_sha)

        summary = {
            "version": up_ver,
            "build_id": up_build,
            "build_tag": up_tag,
            "archive_sha256": archive_sha,
            "binary_sha256": raw_sha,
            "patched_sha256": final_sha,
            "synced_web_files": synced,
        }
        if summary_out:
            with open(summary_out, "w", encoding="utf-8") as f:
                json.dump(summary, f, indent=2)
                f.write("\n")
        print(f"[auto_update] updated to {up_tag} (patched_sha={final_sha})")
        return 0
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Antigravity upstream core checker and updater.")
    parser.add_argument("--force", action="store_true", help="Proceed even if build tag matches")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_chk = sub.add_parser("check", help="Check upstream version")
    p_chk.add_argument("--github-output", default=None)
    p_app = sub.add_parser("apply", help="Download, patch, and update repo metadata")
    p_app.add_argument("--summary-out", default=None)
    args = parser.parse_args()
    if args.cmd == "check":
        return cmd_check(PROJECT_ROOT, args.force, args.github_output)
    return cmd_apply(PROJECT_ROOT, args.force, args.summary_out)


if __name__ == "__main__":
    raise SystemExit(main())
