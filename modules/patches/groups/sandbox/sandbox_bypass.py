"""
sandbox_bypass.py - Disables desktop bwrap command sandboxing on Android by patching
RunCommandHandler.isSandboxEnabled to return false (`mov w0, #0; ret`).
"""
import os
import struct
import sys
from typing import Any, Dict, List, Optional, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
ENGINE_DIR = os.path.join(PATCHES_ROOT, "engine")
if ENGINE_DIR not in sys.path:
    sys.path.insert(0, ENGINE_DIR)

import elf_scanner  # noqa: E402
import pclntab_scanner  # noqa: E402

FUNC_NAME = (
    "google3/third_party/jetski/cortex/handlers/handlers."
    "(*RunCommandHandler).isSandboxEnabled"
)
# AArch64: mov w0, #0 (52800000); ret (d65f03c0)
PATCH_BYTES = bytes.fromhex("00008052c0035fd6")
RET_INSN = bytes.fromhex("c0035fd6")
# Go AArch64 stack-split check prologue: ldr x16, [x28, #16]
GO_STACK_CHECK = b"\x90\x0b\x40\xf9"


def find_go_text_start(
    data: bytearray,
    text_off: int,
    text_size: int,
    pcln: Dict[str, Any],
) -> Optional[int]:
    """
    Resolve the exact start offset of Go `runtime.text` inside `.text`.
    In CGo-linked binaries `.text` begins with CRT/C stubs before Go func[0],
    so pclntab `entry_off` is relative to `text_off + delta`.
    """
    pt = pcln["pcln_base"] + pcln["pcln_off"]
    nfunc = pcln["nfunc"]

    samples: List[int] = []
    step = max(1, nfunc // 400)
    for i in range(0, nfunc - 1, step):
        entry_off = struct.unpack_from("<I", data, pt + i * 8)[0]
        next_entry = struct.unpack_from("<I", data, pt + (i + 1) * 8)[0]
        if next_entry - entry_off >= 256 and entry_off + 256 <= text_size:
            samples.append(entry_off)
            if len(samples) >= 24:
                break

    if len(samples) < 4:
        return None

    threshold = (len(samples) * 3) // 4
    matching_deltas: List[int] = []
    max_delta = min(0x10000, text_size)
    for delta in range(0, max_delta, 16):
        hits = 0
        for entry_off in samples:
            pos = text_off + delta + entry_off
            if pos + 4 <= text_off + text_size and bytes(data[pos : pos + 4]) == GO_STACK_CHECK:
                hits += 1
        if hits >= threshold:
            matching_deltas.append(delta)

    if len(matching_deltas) != 1:
        return None
    return text_off + matching_deltas[0]


def _ends_with_ret(func_body: bytes) -> bool:
    for off in range(len(func_body) - 4, max(-1, len(func_body) - 20), -4):
        word = func_body[off : off + 4]
        if word == b"\x00\x00\x00\x00":
            continue
        return word == RET_INSN
    return False


def apply(
    data: bytearray,
    verify: bool = False,
    dry_run: bool = False,
    allow_missing: bool = False,
) -> Tuple[bool, Dict[str, Any]]:
    bases = elf_scanner.find_elf_headers(data)
    if not bases:
        return False, {"name": "sandbox", "status": "no_elf_found"}

    info: Dict[str, Any] = {
        "name": "sandbox",
        "patched_sites": [],
        "already_sites": [],
    }
    ok = True

    for idx, base in enumerate(bases):
        region_end = bases[idx + 1] if idx + 1 < len(bases) else len(data)
        text = elf_scanner.get_text_section(data, base)
        if text is None:
            continue
        text_off, text_size = text
        pcln = pclntab_scanner.find_pclntab(data, base, region_end)
        if pcln is None:
            continue

        found = pclntab_scanner.find_function(data, pcln, FUNC_NAME)
        if found is None:
            if base == 0 and not allow_missing:
                ok = False
            continue

        entry_off, size = found
        if size < len(PATCH_BYTES):
            ok = False
            continue

        go_text_start = find_go_text_start(data, text_off, text_size, pcln)
        if go_text_start is None:
            ok = False
            continue

        real_start = go_text_start + entry_off
        if real_start < text_off or real_start + size > text_off + text_size:
            ok = False
            continue

        body = bytes(data[real_start : real_start + size])
        if not _ends_with_ret(body):
            ok = False
            continue

        head = body[: len(PATCH_BYTES)]
        if head == PATCH_BYTES:
            info["already_sites"].append(hex(real_start))
        else:
            info["patched_sites"].append(hex(real_start))
            if not verify and not dry_run:
                data[real_start : real_start + len(PATCH_BYTES)] = PATCH_BYTES

    if not ok:
        info["status"] = "patch_error"
        return False, info

    total = len(info["patched_sites"]) + len(info["already_sites"])
    if total == 0:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if verify:
        v_ok = ok and len(info["patched_sites"]) == 0 and len(info["already_sites"]) >= 1
        info["status"] = "verified" if v_ok else "unverified"
        return v_ok, info

    if dry_run:
        info["status"] = "dry_run" if info["patched_sites"] else "already_patched"
    else:
        info["status"] = "patched" if info["patched_sites"] else "already_patched"
    return True, info
