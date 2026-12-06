#!/usr/bin/env python3
"""
pipeline.py - Orchestrator and CLI runner for Antigravity core binary patches.
"""
import sys
import os
import argparse
import hashlib
import json

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "engine"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "syscalls"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "sigill"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "resolv"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "failfast"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "pty_shell"))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "groups", "sandbox"))

import faccessat
import fchmodat
import pidfd
import sigill_handler
import sigprocmask
import resolv_redirect
import crash_suppressor
import pty_shell
import sandbox_bypass
import reporter

ACTIVE_MODULES = [
    faccessat,
    fchmodat,
    pidfd,
    sigill_handler,
    sigprocmask,
    resolv_redirect,
    crash_suppressor,
    pty_shell,
    sandbox_bypass,
]

def sha256_bytes(b: bytes) -> str:
    h = hashlib.sha256()
    h.update(b)
    return h.hexdigest().lower()

def run_pipeline(target_path: str, verify: bool = False, dry_run: bool = False, allow_missing: bool = False, manifest_path: str = None) -> bool:
    if not os.path.isfile(target_path):
        print(f"[FATAL] Target binary not found: {target_path}", file=sys.stderr)
        return False

    size = os.path.getsize(target_path)
    data = bytearray(size)
    with open(target_path, "rb") as f:
        pos = 0
        with memoryview(data) as view:
            while pos < size:
                n = f.readinto(view[pos:])
                if not n:
                    break
                pos += n
        if pos < size:
            del data[pos:]
        else:
            tail = f.read()
            if tail:
                data.extend(tail)

    sha_init = sha256_bytes(data)
    mode = {"verify": verify, "dry_run": dry_run, "allow_missing": allow_missing}

    print(f"[*] Core target: {target_path} ({len(data):,} bytes)")
    print(f"[*] Initial SHA-256: {sha_init}")

    group_results = []
    overall_ok = True

    for mod in ACTIVE_MODULES:
        mod_name = mod.__name__
        ok, info = mod.apply(data, verify=verify, dry_run=dry_run, allow_missing=allow_missing)
        group_results.append(info)
        status = info.get("status", "unknown")
        print(f"  [{'OK' if ok else 'FAIL'}] {mod_name:<20}: {status}")
        if not ok:
            overall_ok = False
            break

    if not overall_ok:
        print("[FATAL] One or more patch modules failed! Aborting without write.", file=sys.stderr)
        return False

    if verify:
        print("\n[OK] Verification PASSED: Core binary contains all required patch signatures.")
        return True

    sha_final = sha256_bytes(data)
    print(f"[*] Final SHA-256:   {sha_final}")

    if not dry_run:
        if sha_init != sha_final:
            with open(target_path, "wb") as f:
                f.write(data)
            print(f"[OK] Patches committed to: {target_path}")
        else:
            print("[OK] Binary was already patched. No bytes changed.")

    rep = reporter.build_report(target_path, sha_init, sha_final, len(data), group_results, mode, overall_ok)
    if manifest_path:
        os.makedirs(os.path.dirname(os.path.abspath(manifest_path)), exist_ok=True)
        with open(manifest_path, "w", encoding="utf-8") as f:
            json.dump(rep, f, indent=2)
            f.write("\n")
        print(f"[*] Report saved to: {manifest_path}")

    return True

def main():
    parser = argparse.ArgumentParser(description="Antigravity modular core binary patcher.")
    parser.add_argument("target", help="Path to staged core binary")
    parser.add_argument("--verify", action="store_true", help="Verify presence of patches without modifying")
    parser.add_argument("--dry-run", action="store_true", help="Compute patches without writing")
    parser.add_argument("--allow-missing", action="store_true", help="Tolerate missing signatures")
    parser.add_argument("--manifest", help="Optional path to output manifest JSON report")

    args = parser.parse_args()
    ok = run_pipeline(args.target, verify=args.verify, dry_run=args.dry_run, allow_missing=args.allow_missing, manifest_path=args.manifest)
    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()
