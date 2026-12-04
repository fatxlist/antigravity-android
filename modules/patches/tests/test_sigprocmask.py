#!/usr/bin/env python3
"""
test_sigprocmask.py - Unit tests for posix_spawn rt_sigprocmask SIGILL preservation patch.
"""
import os
import sys
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
sys.path.insert(0, os.path.join(PATCHES_ROOT, "groups", "sigill"))

import sigprocmask  # noqa: E402


class TestSigprocmask(unittest.TestCase):
    def test_01_patch_verify_and_idempotency(self):
        buf = bytearray(b"\x00" * 64 + sigprocmask.TARGET_POSIX_SPAWN + b"\x00" * 64)

        ok_dry, info_dry = sigprocmask.apply(buf, dry_run=True, allow_missing=False)
        self.assertTrue(ok_dry, info_dry)
        self.assertEqual(info_dry["status"], "dry_run")
        self.assertIn(sigprocmask.TARGET_POSIX_SPAWN, buf)

        ok, info = sigprocmask.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertIn(sigprocmask.REPLACEMENT_POSIX_SPAWN, buf)
        self.assertNotIn(sigprocmask.TARGET_POSIX_SPAWN, buf)

        ok_r, info_r = sigprocmask.apply(buf, allow_missing=False)
        self.assertTrue(ok_r, info_r)
        self.assertEqual(info_r["status"], "already_patched")

        ok_v, info_v = sigprocmask.apply(buf, verify=True, allow_missing=False)
        self.assertTrue(ok_v, info_v)
        self.assertEqual(info_v["status"], "verified")

    def test_02_fail_closed_on_missing_or_duplicate(self):
        empty = bytearray(b"\x00" * 128)
        ok_m, info_m = sigprocmask.apply(empty, allow_missing=False)
        self.assertFalse(ok_m)
        self.assertEqual(info_m["status"], "missing_signature")

        ok_s, info_s = sigprocmask.apply(empty, allow_missing=True)
        self.assertTrue(ok_s)
        self.assertEqual(info_s["status"], "skipped_missing")

        dup = bytearray(sigprocmask.TARGET_POSIX_SPAWN + b"\x00" * 16 + sigprocmask.TARGET_POSIX_SPAWN)
        ok_d, info_d = sigprocmask.apply(dup, allow_missing=False)
        self.assertFalse(ok_d)
        self.assertEqual(info_d["status"], "unexpected_count_2")

    def test_03_shifted_stack_and_reordered_instructions(self):
        raw_v238 = bytes.fromhex("08008092e1430491e263049103018052e0031faae88b00f9e8108052010000d4")
        pat_v238 = bytes.fromhex("08018092e1430491e263049103018052e0031faae88b00f9e8108052010000d4")
        non_matching = bytes.fromhex("089d8092a1630091e223009103018052e0031faae8cfbff2e8108052010000d4")
        buf = bytearray(b"\x00" * 32 + non_matching + b"\x00" * 32 + raw_v238 + b"\x00" * 32)
        ok, info = sigprocmask.apply(buf, allow_missing=False)
        self.assertTrue(ok, info)
        self.assertEqual(info["status"], "patched")
        self.assertIn(pat_v238, buf)
        self.assertIn(non_matching, buf)
        ok_r, info_r = sigprocmask.apply(buf, allow_missing=False)
        self.assertTrue(ok_r, info_r)
        self.assertEqual(info_r["status"], "already_patched")


if __name__ == "__main__":
    unittest.main()
