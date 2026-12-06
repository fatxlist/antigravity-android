#!/usr/bin/env python3
"""
test_full_pipeline.py - Full integration test for the modular patch pipeline on language_server.
"""
import hashlib
import unittest
import os
import sys
import tempfile
import shutil

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(TESTS_DIR)
MODULES_ROOT = os.path.dirname(PATCHES_ROOT)
sys.path.insert(0, PATCHES_ROOT)
sys.path.insert(0, os.path.join(MODULES_ROOT, "core", "unpack"))

import pipeline
import extractor

EXPECTED_FINAL_SHA = "381d59e52c4cd489a172caa2ebd3f6ae29ded756023fd703a2e3e3bdbbea8863"

class TestFullPipeline(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp_dir = tempfile.mkdtemp()
        cls.archive_path = os.path.join(MODULES_ROOT, "core", "pristine", "language_server.tar.gz")
        shared = os.environ.get("AGY_TEST_CORE_BIN", "").strip()
        if shared and os.path.isfile(shared):
            if os.environ.get("AGY_TEST_CORE_BIN_INPLACE") == "1":
                cls.staged_bin = shared
            else:
                cls.staged_bin = os.path.join(cls.tmp_dir, "language_server")
                shutil.copyfile(shared, cls.staged_bin)
        else:
            cls.staged_bin = os.path.join(cls.tmp_dir, "language_server")
            extractor.extract_core(cls.archive_path, cls.staged_bin)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp_dir, ignore_errors=True)

    def test_01_dry_run_pipeline(self):
        ok = pipeline.run_pipeline(self.staged_bin, dry_run=True, allow_missing=True)
        self.assertTrue(ok)

    def test_02_dry_run_without_allow_missing(self):
        ok = pipeline.run_pipeline(self.staged_bin, dry_run=True, allow_missing=False)
        self.assertTrue(ok)

    def test_03_apply_and_verify(self):
        manifest_out = os.path.join(self.tmp_dir, "runtime.manifest.json")
        ok_apply = pipeline.run_pipeline(self.staged_bin, allow_missing=False, manifest_path=manifest_out)
        self.assertTrue(ok_apply)
        self.assertTrue(os.path.isfile(manifest_out))

        h = hashlib.sha256()
        with open(self.staged_bin, "rb") as f:
            for chunk in iter(lambda: f.read(1024 * 1024), b""):
                h.update(chunk)
        self.assertEqual(h.hexdigest().lower(), EXPECTED_FINAL_SHA)

        seed_cache = os.environ.get("AGY_SEED_PATCHED_CACHE", "").strip()
        if seed_cache and not os.path.isfile(seed_cache):
            try:
                os.makedirs(os.path.dirname(os.path.abspath(seed_cache)), exist_ok=True)
                tmp_cache = f"{seed_cache}.tmp.{os.getpid()}"
                shutil.copyfile(self.staged_bin, tmp_cache)
                os.replace(tmp_cache, seed_cache)
            except OSError:
                pass

        ok_verify = pipeline.run_pipeline(self.staged_bin, verify=True, allow_missing=False)
        self.assertTrue(ok_verify)

        ok_reapply = pipeline.run_pipeline(self.staged_bin, allow_missing=False)
        self.assertTrue(ok_reapply)

if __name__ == "__main__":
    unittest.main()
