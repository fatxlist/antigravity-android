#!/usr/bin/env python3
"""
test_dynamic_patches.py - Unit tests for dynamic masked ELF patch matching
across shifted ADRP/ADD/LDR/BL encodings, pidfd_open ENOSYS, and /etc/hosts redirection.
"""
import os
import struct
import sys
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "failfast"))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "syscalls"))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "resolv"))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "sigill"))

import crash_suppressor  # noqa: E402
import pidfd  # noqa: E402
import resolv_redirect  # noqa: E402
import sigill_handler  # noqa: E402


def encode_adrp(rd: int, page_delta: int) -> int:
    immlo = page_delta & 0x3
    immhi = (page_delta >> 2) & 0x7FFFF
    return 0x90000000 | (immlo << 29) | (immhi << 5) | (rd & 0x1F)


def encode_add_imm(rd: int, rn: int, imm12: int) -> int:
    return 0x91000000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rd & 0x1F)


def encode_ldr_x_imm(rt: int, rn: int, imm12_scaled: int) -> int:
    return 0xF9400000 | ((imm12_scaled & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rt & 0x1F)


class TestDynamicPatches(unittest.TestCase):
    def test_01_crash_suppressor_v236_24byte_atomic_shifted_pages(self):
        # Synthetic v2.36.0 CPU check with arbitrary shifted ADRP x19 + LDR x8,[x19]
        cpu_prefix = struct.pack(
            "<III",
            encode_adrp(19, 0x1234),
            0x5290600A,  # MOVZ w10, #0x8300
            encode_ldr_x_imm(8, 19, 0x1A),
        )
        # Synthetic v2.36.0 24-byte atomic site (NO trailing NOP) with arbitrary ADRP x8 + ADD x8,x8
        atomic_prefix = struct.pack(
            "<II",
            encode_adrp(8, 0x2468),
            encode_add_imm(8, 8, 0x350),
        )
        buf = bytearray(b"\x00" * 512)
        buf[0x20:0x20 + 12] = cpu_prefix
        buf[0x20 + 12:0x20 + 32] = crash_suppressor.CPU_RAW_TAIL
        buf[0x20 + 0x64:0x20 + 0x70] = crash_suppressor.CPU_EPILOGUE
        buf[0xC0:0xC8] = atomic_prefix
        buf[0xC8:0xC8 + 16] = crash_suppressor.ATOMIC_RAW_TAIL_16

        ok, info = crash_suppressor.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(buf[0x20:0x20 + 32], crash_suppressor.REPLACEMENT_CPU)
        self.assertEqual(buf[0xC0:0xC8], atomic_prefix)
        self.assertEqual(buf[0xC8:0xC8 + 16], crash_suppressor.ATOMIC_PATCHED_TAIL_16)

        ok_v, info_v = crash_suppressor.apply(buf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

    def test_02_pidfd_dynamic_masked_bl_and_cbz(self):
        # mov x1, x0; mov x0, #0x1b2; bl #-0x1234; cbz x2, #+0x28
        raw = bytes.fromhex("e10300aa403680d2") + struct.pack("<II", 0x97FFFF11, 0xB4000142)
        buf = bytearray(b"\x00" * 128)
        buf[0x10:0x20] = raw

        ok, info = pidfd.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(buf[0x10:0x20], pidfd.REPLACEMENT)

        ok_v, info_v = pidfd.apply(buf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

        ok_r, info_r = pidfd.apply(buf, allow_missing=False)
        self.assertTrue(ok_r)
        self.assertEqual(info_r["status"], "already_patched")

    def test_03_resolv_and_hosts_redirect_skips_prose(self):
        blob = bytearray(
            b"invalid /etc/resolv.confhost\x00"
            b"model/etc/hostsnetmarshal\x00"
            b"modifying /etc/hosts, DNS settings\x00"
            b"/etc/hosts.allow"
        )
        ok, info = resolv_redirect.apply(blob, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertIn(b"etc//resolv.conf", blob)
        self.assertIn(b"modeletc//hostsnetmarshal", blob)
        self.assertIn(b"modifying /etc/hosts, DNS settings", blob)
        self.assertIn(b"/etc/hosts.allow", blob)

        ok_v, info_v = resolv_redirect.apply(blob, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

    def test_04_sigill_go_and_crashpad(self):
        # Crashpad: mov w8,#134; mov w0,#4; str q0,[x19,#0xb0]; svc #0; cmn x0,#0x1000
        cp_raw = bytes.fromhex("c810805280008052") + struct.pack("<III", 0x3D802E60, 0xD4000001, 0xB140041F)
        buf = bytearray(b"\x00" * 256)
        buf[0x10:0x10 + len(sigill_handler.TARGET_GO)] = sigill_handler.TARGET_GO
        buf[0x80:0x80 + len(cp_raw)] = cp_raw

        ok, info = sigill_handler.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(buf[0x10:0x10 + len(sigill_handler.REPL_GO)], sigill_handler.REPL_GO)
        self.assertEqual(struct.unpack_from("<I", buf, 0x84)[0], 0x52800000)
        self.assertEqual(struct.unpack_from("<I", buf, 0x88)[0], 0x3D802E60)
        self.assertEqual(struct.unpack_from("<I", buf, 0x8C)[0], 0xAA1F03E0)

        ok_v, info_v = sigill_handler.apply(buf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

        ok_r, info_r = sigill_handler.apply(buf, allow_missing=False)
        self.assertTrue(ok_r, info_r)
        self.assertEqual(info_r["status"], "already_patched")

    def test_05_sigill_crashpad_scheduled_w8(self):
        # Crashpad with mov w8,#134 separated from mov w0,#4 by an intervening nop
        cp_raw = struct.pack("<IIIIII", 0x528010C8, 0xD503201F, 0x52800080, 0x3D802E60, 0xD4000001, 0xB140041F)
        buf = bytearray(b"\x00" * 256)
        buf[0x10:0x10 + len(sigill_handler.TARGET_GO)] = sigill_handler.TARGET_GO
        buf[0x80:0x80 + len(cp_raw)] = cp_raw

        ok, info = sigill_handler.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(struct.unpack_from("<I", buf, 0x88)[0], 0x52800000)
        self.assertEqual(struct.unpack_from("<I", buf, 0x90)[0], 0xAA1F03E0)

        ok_v, info_v = sigill_handler.apply(buf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")


if __name__ == "__main__":
    unittest.main()
