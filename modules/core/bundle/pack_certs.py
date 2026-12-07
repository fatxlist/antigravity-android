#!/usr/bin/env python3
"""
pack_certs.py - Copies SSL CA certificates into certs/.
"""
import sys
import os
import shutil

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
_CANONICAL_CERT = os.path.join(_REPO_ROOT, "env", "overlay", "etc", "tls", "cert.pem")


def _copy_cert_file(src: str, dst: str) -> None:
    if os.path.basename(src).endswith((".crt", ".pem")):
        with open(src, "rb") as rf:
            raw = rf.read().replace(b"\r\n", b"\n").replace(b"\r", b"\n")
        with open(dst, "wb") as wf:
            wf.write(raw)
    else:
        shutil.copyfile(src, dst)


def pack_certs(certs_dir: str, dest_certs_dir: str, fallback_cert_path: str = _CANONICAL_CERT) -> list:
    os.makedirs(dest_certs_dir, exist_ok=True)
    copied = []
    if certs_dir and os.path.isdir(certs_dir):
        for item in sorted(os.listdir(certs_dir)):
            src = os.path.join(certs_dir, item)
            if os.path.isfile(src):
                _copy_cert_file(src, os.path.join(dest_certs_dir, item))
                copied.append(item)

    if "ca-certificates.crt" not in copied and fallback_cert_path and os.path.isfile(fallback_cert_path):
        _copy_cert_file(fallback_cert_path, os.path.join(dest_certs_dir, "ca-certificates.crt"))
        copied.append("ca-certificates.crt")

    if not copied:
        raise FileNotFoundError(f"No certificate files found in {certs_dir} or {fallback_cert_path}")
    return copied

def main():
    if len(sys.argv) < 3 or sys.argv[1] in ("-h", "--help"):
        print("Usage: pack_certs.py <certs_dir> <dest_certs_dir>")
        sys.exit(1)
    
    try:
        certs = pack_certs(sys.argv[1], sys.argv[2])
        print(f"[OK] Packed {len(certs)} certificate files to {sys.argv[2]}")
        sys.exit(0)
    except Exception as e:
        print(f"[ERROR] Failed packing certs: {e}", file=sys.stderr)
        sys.exit(1)

if __name__ == "__main__":
    main()
