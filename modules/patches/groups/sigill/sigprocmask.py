"""
sigprocmask.py - Keeps SIGILL (bit 3) unmasked across posix_spawn rt_sigprocmask on ARMv8.0-A CPUs.
"""
import os
import struct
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
SVC_RT_SIGPROCMASK = bytes.fromhex("e8108052010000d4")  # mov w8, #135; svc #0
MOV_X8_NEG1 = 0x92800008
MOV_X8_NEG9 = 0x92800108
MOV_X8_NEG9_BYTES = struct.pack("<I", MOV_X8_NEG9)
MOV_X0_XZR = 0xAA1F03E0
MOV_W3_8 = 0x52800103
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


def _find_sigprocmask_sites(data: bytearray, start: int, end: int) -> Tuple[List[int], List[int]]:
    raw_offsets: List[int] = []
    pat_offsets: List[int] = []
    pos = max(0, start)
    limit = min(len(data), end)
    while True:
        svc_off = data.find(SVC_RT_SIGPROCMASK, pos, limit)
        if svc_off == -1:
            break
        pos = svc_off + 4
        if svc_off < start + 24:
            continue
        words = struct.unpack_from("<6I", data, svc_off - 24)
        if any((w & 0xFF80001F) == 0xF2800008 for w in words):
            continue
        mov_indices = [i for i, w in enumerate(words) if w in (MOV_X8_NEG1, MOV_X8_NEG9)]
        if len(mov_indices) != 1:
            continue
        mov_idx = mov_indices[0]
        if MOV_X0_XZR not in words or MOV_W3_8 not in words:
            continue
        x1_adds = [((w >> 10) & 0xFFF) for w in words if (w & 0xFFC003FF) == 0x910003E1]
        x2_adds = [((w >> 10) & 0xFFF) for w in words if (w & 0xFFC003FF) == 0x910003E2]
        if len(x1_adds) != 1 or len(x2_adds) != 1 or x2_adds[0] != x1_adds[0] + 8:
            continue
        set_off = x1_adds[0]
        has_str = any(
            i > mov_idx and (w & 0xFFC003FF) == 0xF90003E8 and ((w >> 10) & 0xFFF) * 8 == set_off
            for i, w in enumerate(words)
        )
        if not has_str:
            continue
        patch_off = svc_off - 24 + mov_idx * 4
        if words[mov_idx] == MOV_X8_NEG1:
            raw_offsets.append(patch_off)
        else:
            pat_offsets.append(patch_off)
    return raw_offsets, pat_offsets


def apply(
    data: bytearray,
    verify: bool = False,
    dry_run: bool = False,
    allow_missing: bool = False,
) -> Tuple[bool, Dict[str, Any]]:
    raw_offsets: List[int] = []
    pat_offsets: List[int] = []

    for start, end in _scan_text_regions(data):
        r_offs, p_offs = _find_sigprocmask_sites(data, start, end)
        raw_offsets.extend(r_offs)
        pat_offsets.extend(p_offs)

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
            data[off : off + 4] = MOV_X8_NEG9_BYTES
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
