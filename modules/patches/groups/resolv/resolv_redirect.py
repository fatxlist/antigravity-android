"""
resolv_redirect.py - Relative resolver path patch:
  /etc/resolv.conf -> etc//resolv.conf (length 16 in-place)
  /etc/hosts       -> etc//hosts       (length 10 in-place)
"""
from typing import Tuple, Dict, Any, List, Union

TARGET = b"/etc/resolv.conf"
REPLACEMENT = b"etc//resolv.conf"
HOSTS_TARGET = b"/etc/hosts"
HOSTS_REPLACEMENT = b"etc//hosts"
ADJACENT_REJECT = b"/.\\"
EXPECTED_COUNT = 1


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
    total = len(clean) + len(repl)
    hosts_total = len(clean_hosts) + len(repl_hosts)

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
        ok = (len(clean) == 0 and len(repl) == EXPECTED_COUNT and len(clean_hosts) == 0)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(clean) == 0 and len(clean_hosts) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for pos in clean:
            data[pos:pos + len(REPLACEMENT)] = REPLACEMENT
        for pos in clean_hosts:
            data[pos:pos + len(HOSTS_REPLACEMENT)] = HOSTS_REPLACEMENT
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    info["hosts_total"] = hosts_total
    return True, info
