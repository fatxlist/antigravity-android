"""
sigill_handler.py - Preserves LD_PRELOAD SIGILL handler for liblse_compat.so by:
1. Skipping Go runtime.rt_sigaction for SIGILL (4).
2. Neutralizing Google Crashpad's direct svc #0 rt_sigaction for SIGILL (4).
"""
import sys
import os
import struct
from typing import Tuple, Dict, Any, List

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

import byte_replacer

TARGET_GO = bytes.fromhex("e00740f9e10b40f9e20f40f9e31340f9c81080d2010000d4e02b00b9c0035fd6")
REPL_GO = bytes.fromhex("e08740a9e28f41a91f1000f1c81080d240000054010000d4ff2b00b9c0035fd6")
TARGET = TARGET_GO
REPLACEMENT = REPL_GO
EXPECTED_COUNT = 2

_CRASHPAD_MOV_W0_4 = bytes.fromhex("80008052")
_CRASHPAD_MOV_W0_0 = bytes.fromhex("00008052")
_INSN_MOV_W8_134 = 0x528010C8
_INSN_MOV_W0_0 = 0x52800000
_INSN_SVC_0 = 0xD4000001
_INSN_MOV_X0_XZR = 0xAA1F03E0


def _has_rt_sigaction_w8(data: bytearray, pos: int, lookback: int = 24) -> bool:
    """Return True if mov w8, #134 precedes pos within lookback bytes."""
    start = max(0, pos - lookback)
    for off in range(start, pos, 4):
        if struct.unpack_from("<I", data, off)[0] == _INSN_MOV_W8_134:
            return True
    return False


def _scan_crashpad(data: bytearray) -> Tuple[List[int], List[int]]:
    """Locate raw and patched Crashpad SIGILL rt_sigaction sites regardless of instruction scheduling or str q0 offset."""
    cp_raw: List[int] = []
    cp_pat: List[int] = []
    limit = len(data) - 12

    for needle, target_insn2, out_list in (
        (_CRASHPAD_MOV_W0_4, _INSN_SVC_0, cp_raw),
        (_CRASHPAD_MOV_W0_0, _INSN_MOV_X0_XZR, cp_pat),
    ):
        pos = 0
        while True:
            pos = data.find(needle, pos)
            if pos < 0 or pos > limit:
                break
            if pos % 4 == 0:
                _, insn1, insn2 = struct.unpack_from("<III", data, pos)
                if (insn1 & 0xFFC0001F) == 0x3D800000 and insn2 == target_insn2 and _has_rt_sigaction_w8(data, pos):
                    out_list.append(pos)
            pos += 4

    return cp_raw, cp_pat


def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    go_raw = byte_replacer.find_offsets(data, TARGET_GO)
    go_pat = byte_replacer.find_offsets(data, REPL_GO)
    cp_raw, cp_pat = _scan_crashpad(data)

    go_total = len(go_raw) + len(go_pat)
    cp_total = len(cp_raw) + len(cp_pat)
    info = {
        "name": "sigill",
        "expected": EXPECTED_COUNT,
        "raw_count": len(go_raw) + len(cp_raw),
        "patched_count": len(go_pat) + len(cp_pat),
        "go_raw": len(go_raw),
        "go_patched": len(go_pat),
        "crashpad_raw": len(cp_raw),
        "crashpad_patched": len(cp_pat),
        "raw_offsets": [hex(x) for x in go_raw + cp_raw],
        "patched_offsets": [hex(x) for x in go_pat + cp_pat],
    }

    if go_total == 0 or cp_total == 0:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if go_total != 1 or cp_total != 1:
        info["status"] = f"unexpected_count_go_{go_total}_cp_{cp_total}"
        return False, info

    if verify:
        ok = (len(go_raw) == 0 and len(go_pat) == 1 and len(cp_raw) == 0 and len(cp_pat) == 1)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(go_raw) == 0 and len(cp_raw) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for off in go_raw:
            data[off:off + len(REPL_GO)] = REPL_GO
        for off in cp_raw:
            struct.pack_into("<I", data, off, _INSN_MOV_W0_0)
            struct.pack_into("<I", data, off + 8, _INSN_MOV_X0_XZR)
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
