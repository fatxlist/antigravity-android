"""
sigprocmask.py - Keeps SIGILL (bit 3) unmasked across posix_spawn rt_sigprocmask on ARMv8.0-A CPUs.
"""
import os
import sys
from typing import Any, Dict, List, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
ENGINE_DIR = os.path.join(PATCHES_ROOT, "engine")
if ENGINE_DIR not in sys.path:
    sys.path.insert(0, ENGINE_DIR)

import byte_replacer  # noqa: E402
import elf_scanner  # noqa: E402

# mov x8, #-1 -> mov x8, #-9 (bit 3 cleared so SIGILL=4 remains unmasked)
TARGET_POSIX_SPAWN = bytes.fromhex(
    "08008092e1030491e2230491e0031faa03018052e88300f9e8108052010000d4"
)
REPLACEMENT_POSIX_SPAWN = bytes.fromhex(
    "08018092e1030491e2230491e0031faa03018052e88300f9e8108052010000d4"
)
EXPECTED_COUNT = 1


def _scan_text_regions(data: bytearray) -> List[Tuple[int, int]]:
    bases = elf_scanner.find_elf_headers(data)
    if bases:
        regions: List[Tuple[int, int]] = []
        for base in bases:
            text_info = elf_scanner.get_text_section(data, base)
            if text_info is not None:
                regions.append((text_info[0], text_info[0] + text_info[1]))
        if regions:
            return regions
    return [(0, len(data))]


def _find_offsets(data: bytearray, pattern: bytes, start: int, end: int) -> List[int]:
    offsets: List[int] = []
    pos = max(0, start)
    limit = min(len(data), end)
    while True:
        pos = data.find(pattern, pos, limit)
        if pos == -1:
            break
        offsets.append(pos)
        pos += len(pattern)
    return offsets


def apply(
    data: bytearray,
    verify: bool = False,
    dry_run: bool = False,
    allow_missing: bool = False,
) -> Tuple[bool, Dict[str, Any]]:
    raw_offsets: List[int] = []
    pat_offsets: List[int] = []

    for start, end in _scan_text_regions(data):
        raw_offsets.extend(_find_offsets(data, TARGET_POSIX_SPAWN, start, end))
        pat_offsets.extend(_find_offsets(data, REPLACEMENT_POSIX_SPAWN, start, end))

    total = len(raw_offsets) + len(pat_offsets)
    info: Dict[str, Any] = {
        "name": "sigprocmask",
        "expected": EXPECTED_COUNT,
        "raw_count": len(raw_offsets),
        "patched_count": len(pat_offsets),
        "raw_offsets": [hex(x) for x in raw_offsets],
        "patched_offsets": [hex(x) for x in pat_offsets],
    }

    if total == 0:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if total != EXPECTED_COUNT:
        info["status"] = f"unexpected_count_{total}"
        return False, info

    if verify:
        ok = len(raw_offsets) == 0 and len(pat_offsets) == EXPECTED_COUNT
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(raw_offsets) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for off in raw_offsets:
            data[off : off + len(REPLACEMENT_POSIX_SPAWN)] = REPLACEMENT_POSIX_SPAWN
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
