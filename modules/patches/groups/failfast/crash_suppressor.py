"""
crash_suppressor.py - Bypasses preinit CPU feature check and preinit atomic flag initialization for ARMv8.0-A CPUs.
"""
import os
import struct
import sys
from typing import Any, Dict, List, Tuple, Union

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
ENGINE_DIR = os.path.join(PATCHES_ROOT, "engine")
if ENGINE_DIR not in sys.path:
    sys.path.insert(0, ENGINE_DIR)

import elf_scanner  # noqa: E402

# Reference v2.35.2 / v2.36.0 sequences
TARGET_CPU = bytes.fromhex("f30d01d00a609052683e40f9e903282a3f010aeae1020054e8033836e8045036")
REPLACEMENT_CPU = bytes.fromhex("190000141f2003d51f2003d51f2003d51f2003d51f2003d51f2003d51f2003d5")

# Legacy 28-byte preinit atomic init (v2.34.0 / v2.35.2, includes trailing NOP)
TARGET_ATOMIC = bytes.fromhex("a80a01f008a12891290080520801e9f8480000b4c0035fd61f2003d5")
REPLACEMENT_ATOMIC = bytes.fromhex("a80a01f008a12891090140f92a008052490000b4c0035fd60a0100f9")

CPU_RAW_TAIL = bytes.fromhex("e903282a3f010aeae1020054e8033836e8045036")
CPU_EPILOGUE = bytes.fromhex("f30b40f9fd7bc2a8c0035fd6")
CPU_PATCHED_AFTER = bytes.fromhex("e903282a0a6280523f010aeae1050054")

# 20-byte tail (v2.34/v2.35 with trailing NOP) and 16-byte tail (v2.36+ without trailing NOP)
ATOMIC_RAW_TAIL = bytes.fromhex("290080520801e9f8480000b4c0035fd61f2003d5")
ATOMIC_PATCHED_TAIL = bytes.fromhex("090140f92a008052490000b4c0035fd60a0100f9")
ATOMIC_RAW_TAIL_16 = bytes.fromhex("290080520801e9f8480000b4c0035fd6")
ATOMIC_PATCHED_TAIL_16 = bytes.fromhex("090140f9490000b4c0035fd6080100f9")
ARM64_NOP = bytes.fromhex("1f2003d5")


def find_all(
    data: Union[bytes, bytearray, memoryview],
    pattern: bytes,
    start: int = 0,
    end: int = -1,
) -> List[int]:
    """Return non-overlapping ascending offsets of `pattern` in `data[start:end]`."""
    matches = []
    limit = len(data) if end < 0 else min(end, len(data))
    pos = max(0, start)
    while True:
        pos = data.find(pattern, pos, limit)
        if pos == -1:
            break
        matches.append(pos)
        pos += len(pattern)
    return matches


def _scan_regions(data: Union[bytes, bytearray, memoryview]) -> Tuple[List[Tuple[int, int]], bool]:
    """Return `(regions, is_elf)` scoped to all ELF64 `.text` sections when present."""
    bases = elf_scanner.find_elf_headers(data)
    if bases:
        regions: List[Tuple[int, int]] = []
        for base in bases:
            text_info = elf_scanner.get_text_section(data, base)
            if text_info is not None:
                regions.append((text_info[0], text_info[0] + text_info[1]))
        if regions:
            return regions, True
    return [(0, len(data))], False


def _match_cpu_offsets(
    data: Union[bytes, bytearray, memoryview],
    scan_start: int,
    scan_end: int,
    is_elf: bool,
) -> Tuple[List[int], List[int]]:
    """Locate unpatched and patched preinit CPU feature-check sites."""
    raw_cpu: List[int] = []
    for tail_off in find_all(data, CPU_RAW_TAIL, scan_start, scan_end):
        pos = tail_off - 12
        if pos < scan_start or pos % 4 != 0 or pos + 32 > scan_end:
            continue
        w0, w1, w2 = struct.unpack_from("<III", data, pos)
        if (w0 & 0x9F00001F) != 0x90000013:  # ADRP x19, <page>
            continue
        if w1 != 0x5290600A:  # MOVZ w10, #0x8300
            continue
        if (w2 & 0xFFC003FF) != 0xF9400268:  # LDR x8, [x19, #imm12]
            continue
        if is_elf or pos + 0x70 <= scan_end:
            if pos + 0x70 > scan_end or bytes(data[pos + 0x64 : pos + 0x70]) != CPU_EPILOGUE:
                continue
        raw_cpu.append(pos)

    repl_cpu: List[int] = []
    for pos in find_all(data, REPLACEMENT_CPU, scan_start, scan_end):
        if pos % 4 != 0:
            continue
        if is_elf or pos + 0x70 <= scan_end:
            epilogue_ok = (
                pos + 0x70 <= scan_end
                and bytes(data[pos + 0x64 : pos + 0x70]) == CPU_EPILOGUE
            )
            after_ok = (
                pos + len(REPLACEMENT_CPU) + len(CPU_PATCHED_AFTER) <= scan_end
                and bytes(data[pos + len(REPLACEMENT_CPU) : pos + len(REPLACEMENT_CPU) + len(CPU_PATCHED_AFTER)])
                == CPU_PATCHED_AFTER
            )
            if not (epilogue_ok or after_ok):
                continue
        repl_cpu.append(pos)

    return raw_cpu, repl_cpu


def _has_atomic_prefix(data: Union[bytes, bytearray, memoryview], pos: int) -> bool:
    w0, w1 = struct.unpack_from("<II", data, pos)
    if (w0 & 0x9F00001F) != 0x90000008:  # ADRP x8, <page>
        return False
    if (w1 & 0xFF0003FF) != 0x91000108:  # ADD x8, x8, #imm12
        return False
    return True


def _match_atomic_sites(
    data: Union[bytes, bytearray, memoryview],
    scan_start: int,
    scan_end: int,
) -> Tuple[List[Tuple[int, int]], List[Tuple[int, int]]]:
    """Return `(raw_sites, patched_sites)` as `(offset, tail_len)` pairs."""
    raw_sites: List[Tuple[int, int]] = []
    for tail_off in find_all(data, ATOMIC_RAW_TAIL_16, scan_start, scan_end):
        pos = tail_off - 8
        if pos < scan_start or pos % 4 != 0 or pos + 24 > scan_end:
            continue
        if not _has_atomic_prefix(data, pos):
            continue
        if pos + 28 <= scan_end and bytes(data[pos + 24 : pos + 28]) == ARM64_NOP:
            raw_sites.append((pos, 20))
        else:
            raw_sites.append((pos, 16))

    patched_sites: List[Tuple[int, int]] = []
    seen_pos = set()
    for tail in (ATOMIC_PATCHED_TAIL, ATOMIC_PATCHED_TAIL_16):
        for tail_off in find_all(data, tail, scan_start, scan_end):
            pos = tail_off - 8
            if pos in seen_pos or pos < scan_start or pos % 4 != 0 or pos + 8 + len(tail) > scan_end:
                continue
            if not _has_atomic_prefix(data, pos):
                continue
            seen_pos.add(pos)
            patched_sites.append((pos, len(tail)))

    return raw_sites, patched_sites


def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    regions, is_elf = _scan_regions(data)
    raw_cpu: List[int] = []
    repl_cpu: List[int] = []
    raw_atomic: List[Tuple[int, int]] = []
    repl_atomic: List[Tuple[int, int]] = []
    region_atomic_overflow = False

    for scan_start, scan_end in regions:
        rc, rpc = _match_cpu_offsets(data, scan_start, scan_end, is_elf)
        raw_cpu.extend(rc)
        repl_cpu.extend(rpc)

        ra, rpa = _match_atomic_sites(data, scan_start, scan_end)
        if len(ra) + len(rpa) > 1:
            region_atomic_overflow = True
        raw_atomic.extend(ra)
        repl_atomic.extend(rpa)

    info = {
        "name": "failfast_cpu_and_atomic",
        "cpu_raw": [hex(x) for x in raw_cpu],
        "cpu_patched": [hex(x) for x in repl_cpu],
        "atomic_raw": [hex(x) for x, _ in raw_atomic],
        "atomic_patched": [hex(x) for x, _ in repl_atomic],
    }

    cpu_total = len(raw_cpu) + len(repl_cpu)
    atomic_total = len(raw_atomic) + len(repl_atomic)

    if cpu_total == 0 or atomic_total == 0:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if cpu_total != 1 or region_atomic_overflow or atomic_total > max(1, len(regions)):
        info["status"] = f"unexpected_count_cpu_{cpu_total}_atomic_{atomic_total}"
        return False, info

    if verify:
        v_ok = (len(raw_cpu) == 0 and len(repl_cpu) == 1 and len(raw_atomic) == 0 and len(repl_atomic) == atomic_total)
        info["status"] = "verified" if v_ok else "unverified"
        return v_ok, info

    if len(raw_cpu) == 0 and len(raw_atomic) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for pos in raw_cpu:
            data[pos:pos + len(REPLACEMENT_CPU)] = REPLACEMENT_CPU
        for pos, tail_len in raw_atomic:
            # Preserve the target binary's ADRP x8 / ADD x8 prefix (first 8 bytes).
            tail_bytes = ATOMIC_PATCHED_TAIL if tail_len == 20 else ATOMIC_PATCHED_TAIL_16
            data[pos + 8:pos + 8 + tail_len] = tail_bytes
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
