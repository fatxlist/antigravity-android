#!/usr/bin/env python3
"""
test_sandbox_bypass.py - Unit tests for RunCommandHandler.isSandboxEnabled bypass patch.
"""
import os
import struct
import sys
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "sandbox"))

import sandbox_bypass  # noqa: E402


class TestSandboxBypass(unittest.TestCase):
    def _build_synthetic_elf(self, delta: int = 0xC0) -> bytearray:
        buf = bytearray(0x4000)
        # ELF64 header at offset 0 (EM_AARCH64=183, ET_DYN=3)
        buf[0:4] = b"\x7fELF"
        buf[4] = 2  # EI_CLASS = ELFCLASS64
        buf[5] = 1  # EI_DATA = ELFDATA2LSB
        struct.pack_into("<HHI", buf, 16, 3, 183, 1)
        e_shoff = 0x100
        e_shentsize = 64
        e_shnum = 3
        e_shstrndx = 2
        struct.pack_into("<Q", buf, 40, e_shoff)
        struct.pack_into("<HHHHHH", buf, 52, 64, 56, 0, e_shentsize, e_shnum, e_shstrndx)

        # .shstrtab at 0x200
        shstr_off = 0x200
        shstr = b"\x00.text\x00.shstrtab\x00"
        buf[shstr_off : shstr_off + len(shstr)] = shstr

        text_off = 0x1000
        text_size = 0x1800
        # Section 0: null, Section 1: .text, Section 2: .shstrtab
        struct.pack_into("<IIQQQQ", buf, e_shoff + 1 * 64, 1, 1, 6, text_off, text_off, text_size)
        struct.pack_into("<IIQQQQ", buf, e_shoff + 2 * 64, 7, 3, 0, 0, shstr_off, len(shstr))

        # pclntab header at 0x2800 (version 1.20 magic f1ffffff, minLC=4, ptrSize=8)
        pbase = 0x2800
        nfunc = 10
        funcname_off = 0x100
        pcln_off = 0x400
        struct.pack_into(
            "<IBBBBQQQQQQQQ",
            buf,
            pbase,
            0xFFFFFFF1,
            0,
            0,
            4,
            8,
            nfunc,
            1,
            0,
            funcname_off,
            0x80,
            0x80,
            0x80,
            pcln_off,
        )

        ft = pbase + funcname_off
        pt = pbase + pcln_off

        name_cursor = 0
        code_cursor = 0
        for i in range(nfunc - 1):
            fname = (
                sandbox_bypass.FUNC_NAME.encode("utf-8") + b"\x00"
                if i == 8
                else f"pkg.fn{i}\x00".encode("utf-8")
            )
            fsize = 64 if i == 8 else 272 + i * 32
            buf[ft + name_cursor : ft + name_cursor + len(fname)] = fname

            rec_off = 0x100 + i * 16
            struct.pack_into("<II", buf, pt + i * 8, code_cursor, rec_off)
            struct.pack_into("<Ii", buf, pt + rec_off, code_cursor, name_cursor)

            real_pos = text_off + delta + code_cursor
            if i == 8:
                # Realistic prologue + tail ret
                buf[real_pos : real_pos + 8] = bytes.fromhex("36000141360000a0")
                buf[real_pos + fsize - 4 : real_pos + fsize] = sandbox_bypass.RET_INSN
            else:
                buf[real_pos : real_pos + 4] = sandbox_bypass.GO_STACK_CHECK
                buf[real_pos + fsize - 4 : real_pos + fsize] = sandbox_bypass.RET_INSN

            name_cursor += len(fname)
            code_cursor += fsize

        # Final sentinel entry
        struct.pack_into("<II", buf, pt + (nfunc - 1) * 8, code_cursor, 0)
        return buf

    def test_01_patches_dynamic_go_text_offset_and_verifies(self):
        elf = self._build_synthetic_elf(delta=0xC0)
        # i=0..7 sizes: sum(272 + i*32 for i in 0..7) = 8*272 + 32*28 = 2176 + 896 = 3072
        target_off = 0x1000 + 0xC0 + 3072

        ok_d, info_d = sandbox_bypass.apply(elf, dry_run=True, allow_missing=False)
        self.assertTrue(ok_d, info_d)
        self.assertEqual(info_d["status"], "dry_run")
        self.assertNotEqual(elf[target_off : target_off + 8], sandbox_bypass.PATCH_BYTES)

        ok, info = sandbox_bypass.apply(elf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertEqual(info["patched_sites"], [hex(target_off)])
        self.assertEqual(elf[target_off : target_off + 8], sandbox_bypass.PATCH_BYTES)

        ok_r, info_r = sandbox_bypass.apply(elf, allow_missing=False)
        self.assertTrue(ok_r, info_r)
        self.assertEqual(info_r["status"], "already_patched")

        ok_v, info_v = sandbox_bypass.apply(elf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

    def test_02_fails_closed_if_ret_epilogue_missing(self):
        elf = self._build_synthetic_elf(delta=0xC0)
        target_off = 0x1000 + 0xC0 + 3072
        elf[target_off + 60 : target_off + 64] = b"\x1f\x20\x03\xd5"  # NOP instead of RET
        ok, info = sandbox_bypass.apply(elf, allow_missing=False)
        self.assertFalse(ok)
        self.assertEqual(info["status"], "patch_error")


if __name__ == "__main__":
    unittest.main()
