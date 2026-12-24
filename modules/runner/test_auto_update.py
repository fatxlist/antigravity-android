#!/usr/bin/env python3
"""
test_auto_update.py - Offline unit tests for modules/runner/auto_update.py.
"""
import io
import os
import sys
import tempfile
import unittest
import zipfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)
import auto_update  # noqa: E402


class TestAutoUpdate(unittest.TestCase):
    def test_core_requires_ephemeral_tls_and_bind_notification(self):
        cert = b"ephemeral self-signed cert"
        bind = b"Language server listening on fixed port at %d for HTTPS (gRPC)"
        with tempfile.NamedTemporaryFile() as binary:
            for data in (cert, bind, cert + bind[:-1]):
                binary.seek(0)
                binary.truncate()
                binary.write(data)
                binary.flush()
                with self.assertRaisesRegex(RuntimeError, "loopback TLS"):
                    auto_update.require_ephemeral_tls(binary.name)
            binary.write(bind[-1:])
            binary.flush()
            auto_update.require_ephemeral_tls(binary.name)

    def test_upstream_url_regex(self):
        html = (
            '<a href="https://storage.googleapis.com/antigravity-public/'
            'antigravity-hub/2.37.1-9988776655443322/linux-arm/Antigravity.tar.gz">dl</a>'
        )
        m = auto_update.UPSTREAM_URL_RE.search(html)
        self.assertIsNotNone(m)
        self.assertEqual(m.group(1), "2.37.1")
        self.assertEqual(m.group(2), "9988776655443322")

    def test_extract_embedded_web_zip_and_sync_preserves_custom_files(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("main.js", "console.log('new');")
            zf.writestr("compiled_tailwind.css", "body{}")
            zf.writestr("index.html", "<html>upstream</html>")
            zf.writestr("m3_expressive.css", "/* upstream */")
            zf.writestr("i18n/en.json", '{"4526237089526874200":{"message":"Account"}}')
            zf.writestr("i18n/en-XA.json", '{"pseudo":true}')
            zf.writestr("prism/components/prism-latex.min.js", "/*latex*/")

        fake_bin = b"\x7fELF" + b"\x00" * 128 + buf.getvalue() + b"\x7fELF" + b"\x00" * 64
        with tempfile.TemporaryDirectory() as tmp:
            ext_dir = os.path.join(tmp, "ext")
            web_dir = os.path.join(tmp, "web")
            os.makedirs(os.path.join(web_dir, "i18n_agy"))
            with open(os.path.join(web_dir, "index.html"), "w", encoding="utf-8") as f:
                f.write("<html>custom-android</html>")
            with open(os.path.join(web_dir, "patch_main.py"), "w", encoding="utf-8") as f:
                f.write("# custom")
            with open(os.path.join(web_dir, "m3_expressive.css"), "w", encoding="utf-8") as f:
                f.write("/* custom-m3 */")
            with open(os.path.join(web_dir, "i18n_agy", "ru.json"), "w", encoding="utf-8") as f:
                f.write('{"Ask anything":"custom-ru"}')

            n = auto_update.extract_embedded_web_zip(fake_bin, ext_dir)
            self.assertEqual(n, 7)
            synced = auto_update.sync_web_assets(ext_dir, web_dir)
            self.assertEqual(synced, 4)

            with open(os.path.join(web_dir, "index.html"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), "<html>custom-android</html>")
            with open(os.path.join(web_dir, "m3_expressive.css"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), "/* custom-m3 */")
            with open(os.path.join(web_dir, "i18n_agy", "ru.json"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), '{"Ask anything":"custom-ru"}')
            with open(os.path.join(web_dir, "i18n", "en.json"), "r", encoding="utf-8") as f:
                self.assertIn("Account", f.read())
            self.assertFalse(os.path.exists(os.path.join(web_dir, "i18n", "en-XA.json")))
            with open(os.path.join(web_dir, "main.js"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), "console.log('new');")
            self.assertTrue(os.path.isfile(os.path.join(web_dir, "prism", "components", "prism-latex.min.js")))

    def test_extract_embedded_web_zip_rejects_zip_slip_and_symlinks(self):
        for bad_name, ext_attr in (
            ("../escape.txt", 0),
            ("/etc/passwd", 0),
            ("link_out", (0o120777 << 16)),
        ):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as zf:
                zf.writestr("main.js", "console.log(1);")
                zf.writestr("compiled_tailwind.css", "body{}")
                zi = zipfile.ZipInfo(bad_name)
                zi.external_attr = ext_attr
                zf.writestr(zi, "pwn")
            fake_bin = b"\x7fELF" + buf.getvalue()
            with tempfile.TemporaryDirectory() as tmp:
                dest = os.path.join(tmp, "out")
                with self.assertRaises(ValueError):
                    auto_update.extract_embedded_web_zip(fake_bin, dest)
                self.assertFalse(os.path.exists(os.path.join(tmp, "escape.txt")))


if __name__ == "__main__":
    unittest.main()
