#!/usr/bin/env python3
"""
pack_seed.py - Recursively copies default state, seed protobuf configurations,
agent guidelines, and bundled skills into seed/.
"""
import sys
import os
import shutil


_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
_CANONICAL_ANTIGRAVITY_SEED = os.path.join(_REPO_ROOT, "env", "overlay", "etc", "antigravity")


def _copy_seed_tree(src_root: str, dest_seed_dir: str, copied: list, seen: set, skip_names: set = None) -> None:
    if not src_root or not os.path.isdir(src_root):
        return
    for root, dirs, filenames in os.walk(src_root):
        dirs.sort()
        rel_root = os.path.relpath(root, src_root)
        for fn in sorted(filenames):
            if skip_names and fn in skip_names:
                continue
            src = os.path.join(root, fn)
            if not os.path.isfile(src):
                continue
            rel_path = fn if rel_root == "." else os.path.join(rel_root, fn)
            norm_rel = rel_path.replace(os.sep, "/")
            if norm_rel in seen:
                continue
            dst = os.path.join(dest_seed_dir, rel_path)
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            if fn.endswith((".md", ".pbtxt", ".txt", ".json", ".sh", ".env")):
                with open(src, "rb") as rf:
                    raw = rf.read().replace(b"\r\n", b"\n").replace(b"\r", b"\n")
                with open(dst, "wb") as wf:
                    wf.write(raw)
            else:
                shutil.copyfile(src, dst)
            seen.add(norm_rel)
            copied.append(norm_rel)


def pack_seed(seed_dir: str, dest_seed_dir: str) -> list:
    if not os.path.isdir(seed_dir):
        raise NotADirectoryError(f"Seed directory not found: {seed_dir}")
    os.makedirs(dest_seed_dir, exist_ok=True)

    copied = []
    seen = set()
    _copy_seed_tree(seed_dir, dest_seed_dir, copied, seen)
    _copy_seed_tree(_CANONICAL_ANTIGRAVITY_SEED, dest_seed_dir, copied, seen, skip_names={"README.md"})

    agy_state = os.path.join(dest_seed_dir, "antigravity_state.pbtxt")
    jetski_state = os.path.join(dest_seed_dir, "jetski_state.pbtxt")
    if "jetski_state.pbtxt" not in seen and os.path.isfile(agy_state):
        shutil.copyfile(agy_state, jetski_state)
        seen.add("jetski_state.pbtxt")
        copied.append("jetski_state.pbtxt")

    return copied


def main():
    if len(sys.argv) < 3 or sys.argv[1] in ("-h", "--help"):
        print("Usage: pack_seed.py <seed_dir> <dest_seed_dir>")
        sys.exit(1)

    try:
        seeds = pack_seed(sys.argv[1], sys.argv[2])
        print(f"[OK] Packed {len(seeds)} seed files to {sys.argv[2]}")
        sys.exit(0)
    except Exception as e:
        print(f"[ERROR] Failed packing seeds: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
