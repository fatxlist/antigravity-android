"""
resolv_redirect.py - Relative resolver path patch:
  /etc/resolv.conf -> etc//resolv.conf (length 16 in-place)
  /etc/hosts       -> etc//hosts       (length 10 in-place)
  net.defaultNS    -> 8.8.8.8:53       (Go public DNS fallback)
"""
import struct
from typing import Tuple, Dict, Any, List, Optional, Union

TARGET = b"/etc/resolv.conf"
REPLACEMENT = b"etc//resolv.conf"
HOSTS_TARGET = b"/etc/hosts"
HOSTS_REPLACEMENT = b"etc//hosts"
ADJACENT_REJECT = b"/.\\"
EXPECTED_COUNT = 1

DNS_FALLBACK_TARGET = b"127.0.0.1:53"
DNS_FALLBACK_PATCHED_PREFIX = b"8.8.8.8:53"
DNS_FALLBACK_REPL = b"8.8.8.8:53\x00\x00"


def _resolve_dns_offsets_from_elf(data: Union[bytes, bytearray, memoryview]) -> Optional[Tuple[int, int, int]]:
    """Dynamically locate net.defaultNS string/array/slice offsets via ELF PT_LOAD + .rela.dyn."""
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return None
    try:
        e_phoff = struct.unpack_from("<Q", data, 32)[0]
        e_shoff = struct.unpack_from("<Q", data, 40)[0]
        e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)
        if e_shoff == 0 or e_shstrndx >= e_shnum:
            return None

        segs = []
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, off)
            if p_type == 1:
                segs.append((p_offset, p_vaddr, p_filesz))

        def off_to_vaddr(file_off: int) -> Optional[int]:
            for p_off, p_va, p_fsz in segs:
                if p_off <= file_off < p_off + p_fsz:
                    return p_va + (file_off - p_off)
            return None

        def vaddr_to_off(va: int) -> Optional[int]:
            for p_off, p_va, p_fsz in segs:
                if p_va <= va < p_va + p_fsz:
                    return p_off + (va - p_va)
            return None

        shstr_off, shstr_size = struct.unpack_from("<QQ", data, e_shoff + e_shstrndx * e_shentsize + 24)
        shstr = bytes(data[shstr_off:shstr_off + shstr_size])

        rela_off = rela_size = 0
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            sh_name, _, _, _, sh_offset, sh_size = struct.unpack_from("<IIQQQQ", data, off)
            name = shstr[sh_name:].split(b"\x00", 1)[0]
            if name == b".rela.dyn":
                rela_off, rela_size = sh_offset, sh_size
                break
        if rela_off == 0 or rela_size == 0:
            return None

        str_vaddrs: Dict[int, int] = {}
        for needle in (DNS_FALLBACK_TARGET, DNS_FALLBACK_PATCHED_PREFIX):
            pos = 0
            while True:
                pos = data.find(needle, pos)
                if pos < 0:
                    break
                va = off_to_vaddr(pos)
                if va is not None:
                    str_vaddrs[va] = pos
                pos += len(needle)

        if not str_vaddrs:
            return None

        arr_candidates: Dict[int, Tuple[int, int]] = {}
        for r in range(rela_off, rela_off + rela_size, 24):
            r_offset, _, r_addend = struct.unpack_from("<QQq", data, r)
            if r_addend in str_vaddrs:
                arr_off = vaddr_to_off(r_offset)
                if arr_off is not None and arr_off + 32 <= len(data):
                    len1 = struct.unpack_from("<Q", data, arr_off + 8)[0]
                    len2 = struct.unpack_from("<Q", data, arr_off + 24)[0]
                    if len1 in (10, 12) and len2 == 8:
                        arr_candidates[r_offset] = (str_vaddrs[r_addend], arr_off + 8)

        if not arr_candidates:
            return None

        for r in range(rela_off, rela_off + rela_size, 24):
            r_offset, _, r_addend = struct.unpack_from("<QQq", data, r)
            if r_addend in arr_candidates:
                sl_off = vaddr_to_off(r_offset)
                if sl_off is not None and sl_off + 24 <= len(data):
                    sl_len, sl_cap = struct.unpack_from("<QQ", data, sl_off + 8)
                    if sl_len in (1, 2) and sl_cap == 2:
                        str_off, arr_len_off = arr_candidates[r_addend]
                        return (str_off, arr_len_off, sl_off + 8)
    except Exception:
        return None
    return None


def _scan_dns_fallback(data: Union[bytes, bytearray, memoryview]) -> Tuple[Optional[Tuple[int, int, int]], bool, bool]:
    """Return (offsets, is_raw, is_patched) for Go's net.defaultNS fallback."""
    offsets = _resolve_dns_offsets_from_elf(data)
    if offsets is None:
        return None, False, False
    str_off, arr_len_off, slice_len_off = offsets
    s = bytes(data[str_off:str_off + 12])
    arr_len = struct.unpack_from("<Q", data, arr_len_off)[0]
    slice_len = struct.unpack_from("<Q", data, slice_len_off)[0]
    is_raw = (s == DNS_FALLBACK_TARGET and arr_len == 12 and slice_len == 2)
    is_patched = (s.startswith(DNS_FALLBACK_PATCHED_PREFIX) and arr_len == 10 and slice_len == 1)
    return offsets, is_raw, is_patched


def _scan_pair(
    data: Union[bytes, bytearray, memoryview],
    target: bytes,
    replacement: bytes,
    reject_adjacent_space: bool = False,
) -> Tuple[List[int], List[int], List[int]]:
    clean = []
    rejected = []
    pos = 0
    while True:
        pos = data.find(target, pos)
        if pos < 0:
            break
        prev_b = data[pos - 1] if pos > 0 else None
        next_b = data[pos + len(target)] if pos + len(target) < len(data) else None
        adjacent = (prev_b is not None and bytes([prev_b]) in ADJACENT_REJECT) or (
            next_b is not None and bytes([next_b]) in ADJACENT_REJECT
        )
        if not adjacent and reject_adjacent_space:
            # Skip documentation/prompt prose like "modifying /etc/hosts, DNS"
            if prev_b == ord(" ") and next_b in (ord(","), ord(")"), ord("."), ord("\n")):
                adjacent = True
        (rejected if adjacent else clean).append(pos)
        pos += len(target)

    repl = []
    pos = 0
    while True:
        pos = data.find(replacement, pos)
        if pos < 0:
            break
        repl.append(pos)
        pos += len(replacement)
    return clean, rejected, repl


def scan(data: Union[bytes, bytearray, memoryview]) -> Tuple[List[int], List[int], List[int]]:
    return _scan_pair(data, TARGET, REPLACEMENT)


def scan_hosts(data: Union[bytes, bytearray, memoryview]) -> Tuple[List[int], List[int], List[int]]:
    return _scan_pair(data, HOSTS_TARGET, HOSTS_REPLACEMENT, reject_adjacent_space=True)


def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    clean, rejected, repl = scan(data)
    clean_hosts, rejected_hosts, repl_hosts = scan_hosts(data)
    dns_offsets, dns_raw, dns_patched = _scan_dns_fallback(data)
    total = len(clean) + len(repl)
    hosts_total = len(clean_hosts) + len(repl_hosts)
    is_elf = len(data) >= 64 and data[:4] == b"\x7fELF"

    info = {
        "name": "resolv_redirect",
        "expected": EXPECTED_COUNT,
        "clean_count": len(clean),
        "rejected_count": len(rejected),
        "replacement_count": len(repl),
        "clean_offsets": [hex(x) for x in clean],
        "replacement_offsets": [hex(x) for x in repl],
        "clean_hosts_count": len(clean_hosts),
        "rejected_hosts_count": len(rejected_hosts),
        "replacement_hosts_count": len(repl_hosts),
        "clean_hosts_offsets": [hex(x) for x in clean_hosts],
        "replacement_hosts_offsets": [hex(x) for x in repl_hosts],
        "dns_fallback_found": dns_offsets is not None,
        "dns_fallback_clean": dns_raw,
        "dns_fallback_patched": dns_patched,
    }

    if total == 0 or (is_elf and dns_offsets is None and not allow_missing):
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if total != EXPECTED_COUNT:
        info["status"] = f"unexpected_count_{total}"
        return False, info

    if verify:
        dns_ok = (dns_offsets is None) or (dns_patched and not dns_raw)
        ok = (len(clean) == 0 and len(repl) == EXPECTED_COUNT and len(clean_hosts) == 0 and dns_ok)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(clean) == 0 and len(clean_hosts) == 0 and not dns_raw:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for pos in clean:
            data[pos:pos + len(REPLACEMENT)] = REPLACEMENT
        for pos in clean_hosts:
            data[pos:pos + len(HOSTS_REPLACEMENT)] = HOSTS_REPLACEMENT
        if dns_raw and dns_offsets is not None:
            str_off, arr_len_off, slice_len_off = dns_offsets
            data[str_off:str_off + len(DNS_FALLBACK_REPL)] = DNS_FALLBACK_REPL
            struct.pack_into("<Q", data, arr_len_off, 10)
            struct.pack_into("<Q", data, slice_len_off, 1)
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    info["hosts_total"] = hosts_total
    return True, info
