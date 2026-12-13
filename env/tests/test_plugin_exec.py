"""Unit and integration tests for env/overlay/bin/agy-plugin-exec."""

import hashlib
import importlib.machinery
import importlib.util
import os
import shutil
import socket
import struct
import tempfile
import threading
import unittest

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
SCRIPT_PATH = os.path.join(REPO_ROOT, "env", "overlay", "bin", "agy-plugin-exec")


def _load_module():
    loader = importlib.machinery.SourceFileLoader("agy_plugin_exec", SCRIPT_PATH)
    spec = importlib.util.spec_from_loader("agy_plugin_exec", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


def _make_fake_elf64(interp: bytes | None, phnum: int = 1) -> bytes:
    """Build a minimal valid 64-bit little-endian ELF with optional PT_INTERP."""
    e_ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + b"\x00" * 8
    e_phoff = 64 if phnum > 0 else 0
    e_phentsize = 56
    if phnum == 0:
        return e_ident + struct.pack("<HHIQQQIHHHHHH", 2, 183, 1, 0, 0, 0, 0, 64, e_phentsize, 0, 0, 0, 0)
    if interp is None:
        header = e_ident + struct.pack("<HHIQQQIHHHHHH", 2, 183, 1, 0, e_phoff, 0, 0, 64, e_phentsize, 1, 0, 0, 0)
        ph = struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, 120, 120, 4096)
        return header + ph
    interp_bytes = interp + b"\x00"
    interp_off = 64 + 56
    header = e_ident + struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, e_phoff, 0, 0, 64, e_phentsize, 1, 0, 0, 0)
    ph = struct.pack("<IIQQQQQQ", 3, 4, interp_off, 0, 0, len(interp_bytes), len(interp_bytes), 1)
    return header + ph + interp_bytes


SAMPLE_LAUNCHER = """#!/bin/sh
# Launcher: installs the pinned CLI build for this machine on first use, then runs it.
TOOL=gdrive
CLI_VERSION=1015343799
BASE_URL=https://storage.googleapis.com/antigravity-public/plugin/cli/$CLI_VERSION
set -eu

IS_FALLBACK=0
if [ -z "${ANTIGRAVITY_APP_DATA_DIR:-}" ]; then
  ANTIGRAVITY_APP_DATA_DIR="$HOME/.gemini/antigravity"
  IS_FALLBACK=1
fi

exec "$TARGET" "$@"
"""


class TestAgyPluginExec(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mod = _load_module()

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="agy_plugin_exec_test_")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_classify_elf_variants(self):
        files = {
            "static_go": (_make_fake_elf64(None), "static_elf"),
            "glibc_arm": (_make_fake_elf64(b"/lib/ld-linux-aarch64.so.1"), "glibc"),
            "glibc_x86": (_make_fake_elf64(b"/lib64/ld-linux-x86-64.so.2"), "glibc"),
            "bionic_bin": (_make_fake_elf64(b"/system/bin/linker64"), "bionic"),
            "musl_bin": (_make_fake_elf64(b"/lib/ld-musl-aarch64.so.1"), "other"),
            "elf32": (b"\x7fELF" + bytes([1, 1, 1, 0]) + b"\x00" * 60, "other"),
            "zero_phdr": (_make_fake_elf64(None, phnum=0), "other"),
            "shell_script": (b"#!/system/bin/sh\necho hi\n", "other"),
        }
        for name, (blob, expected) in files.items():
            path = os.path.join(self.tmp, name)
            with open(path, "wb") as f:
                f.write(blob)
            self.assertEqual(self.mod.classify_elf(path), expected, msg=name)

    def test_resolve_relative_args_preserves_non_paths_and_absolutizes_paths(self):
        work = os.path.join(self.tmp, "work")
        sub = os.path.join(work, "sub")
        os.makedirs(sub, exist_ok=True)
        existing_file = os.path.join(work, "report.pdf")
        with open(existing_file, "w", encoding="utf-8") as f:
            f.write("data")

        # Explicit path flags & stdin/stdout "-"
        out = self.mod.resolve_relative_args(
            ["readonly", "download", "1AbC_FileID", "--out", "./dl.pdf"], work
        )
        self.assertEqual(out[2], "1AbC_FileID")
        self.assertEqual(out[4], os.path.join(work, "dl.pdf"))

        out_dash = self.mod.resolve_relative_args(
            ["readonly", "download", "1AbC_FileID", "--out=-"], work
        )
        self.assertEqual(out_dash[3], "--out=-")

        out_eq = self.mod.resolve_relative_args(
            ["readonly", "download", "1AbC_FileID", "--out=./nested/dl.pdf"], work
        )
        self.assertEqual(out_eq[3], f"--out={os.path.join(work, 'nested', 'dl.pdf')}")

        # Existing file + non-path value flags (--parent, --name, --mime-type, -e)
        out2 = self.mod.resolve_relative_args(
            ["mutate", "upload", "report.pdf", "--parent", "FOLDER_123", "--name", "Q4 Report.pdf"],
            work,
        )
        self.assertEqual(out2[2], existing_file)
        self.assertEqual(out2[4], "FOLDER_123")
        self.assertEqual(out2[6], "Q4 Report.pdf")

        out_mime = self.mod.resolve_relative_args(
            ["mutate", "upload", "/tmp/nb.ipynb", "--mime-type", "application/vnd.google.colaboratory"],
            work,
        )
        self.assertEqual(out_mime[2], "/tmp/nb.ipynb")
        self.assertEqual(out_mime[4], "application/vnd.google.colaboratory")

        out_sed = self.mod.resolve_relative_args(
            ["mutate", "sed", "DOC_ID", "-e", "s/Target Text//", "--bold"], work
        )
        self.assertEqual(out_sed, ["mutate", "sed", "DOC_ID", "-e", "s/Target Text//", "--bold"])

        # Non-path title containing "/" whose parent dir does not exist in orig_cwd
        out_rename = self.mod.resolve_relative_args(
            ["mutate", "rename", "FILE_ID", "2026/Q4 Report"], work
        )
        self.assertEqual(out_rename, ["mutate", "rename", "FILE_ID", "2026/Q4 Report"])

        # Relative path under an existing local subdirectory IS absolutized
        out_sub = self.mod.resolve_relative_args(["mutate", "upload", "sub/new.pdf"], work)
        self.assertEqual(out_sub[2], os.path.join(work, "sub", "new.pdf"))

        # Export output filename heuristic
        out3 = self.mod.resolve_relative_args(
            ["readonly", "export", "DOC_ID", "notes.md", "--format=md"], work
        )
        self.assertEqual(out3[2], "DOC_ID")
        self.assertEqual(out3[3], os.path.join(work, "notes.md"))
        self.assertEqual(out3[4], "--format=md")

    def test_build_plugin_cli_command_dual_arch_path_and_ssl_preservation(self):
        home = os.path.join(self.tmp, "home")
        prefix = os.path.join(home, "usr")
        rt_bin = os.path.join(home, "runtime", "bin")
        rt_lib = os.path.join(home, "runtime", "lib")
        rt_certs = os.path.join(home, "runtime", "certs")
        os.makedirs(rt_bin, exist_ok=True)
        os.makedirs(rt_lib, exist_ok=True)
        os.makedirs(rt_certs, exist_ok=True)

        lse = os.path.join(rt_lib, "liblse_compat.so")
        seccomp = os.path.join(rt_lib, "libseccomp_compat.so")
        rt_ca = os.path.join(rt_certs, "ca-certificates.crt")
        temp_ca = os.path.join(self.tmp, "agy-plugin-cli-ca-123.pem")
        for p in (lse, seccomp, rt_ca, temp_ca):
            with open(p, "w", encoding="utf-8") as f:
                f.write("stub")

        # ARMv8.0-A (no native LSE) selects liblse_compat.so, strips Bionic LD_*, preserves custom SSL_CERT_FILE
        cmd_arm, env_arm, cwd_arm = self.mod.build_plugin_cli_command(
            "gdrive",
            ["readonly", "quota"],
            home,
            prefix,
            "/storage/emulated/0/Documents",
            {"LD_PRELOAD": "/bionic/libtermux-exec.so", "LD_LIBRARY_PATH": "/bionic/lib", "SSL_CERT_FILE": temp_ca},
            arch="aarch64",
            has_native_lse=False,
        )
        self.assertEqual(cwd_arm, home)
        self.assertIn(lse, cmd_arm)
        self.assertNotIn(seccomp, cmd_arm)
        self.assertNotIn("LD_PRELOAD", env_arm)
        self.assertNotIn("LD_LIBRARY_PATH", env_arm)
        self.assertEqual(env_arm["GODEBUG"], "netdns=go")
        self.assertEqual(env_arm["AGY_IN_PLUGIN_CLI"], "1")
        self.assertEqual(env_arm["SSL_CERT_FILE"], temp_ca)
        self.assertIn("ANTIGRAVITY_APP_DATA_DIR", env_arm)
        # Order: app_bin < /system/bin < runtime/bin < $PREFIX/bin
        path_parts = env_arm["PATH"].split(":")
        self.assertLess(path_parts.index("/system/bin"), path_parts.index(rt_bin))
        self.assertLess(path_parts.index(rt_bin), path_parts.index(os.path.join(prefix, "bin")))

        # ARMv8.1+ (native LSE atomics) skips liblse_compat.so to avoid stdout banner noise
        cmd_arm_lse, _, _ = self.mod.build_plugin_cli_command(
            "gdrive",
            ["readonly", "quota"],
            home,
            prefix,
            home,
            {},
            arch="aarch64",
            has_native_lse=True,
        )
        self.assertNotIn(lse, cmd_arm_lse)

        # x86_64 selects libseccomp_compat.so and defaults SSL_CERT_FILE to runtime ca-certificates.crt
        cmd_x86, env_x86, _ = self.mod.build_plugin_cli_command(
            "gdocs",
            ["--version"],
            home,
            prefix,
            "/storage/emulated/10/Documents",
            {},
            arch="x86_64",
        )
        self.assertIn(seccomp, cmd_x86)
        self.assertNotIn(lse, cmd_x86)
        self.assertEqual(env_x86["SSL_CERT_FILE"], rt_ca)

    def test_repair_plugins_idempotent_multiskill_and_preserves_binaries(self):
        plugins_dir = os.path.join(self.tmp, "plugins")
        prefix = os.path.join(self.tmp, "usr")
        scripts_dir = os.path.join(plugins_dir, "gdrive", "skills", "gdrive", "scripts")
        multi_dir = os.path.join(plugins_dir, "workspace", "skills", "helper", "scripts")
        bin_dir = os.path.join(self.tmp, "plugin_data", "gdrive", "bin")
        os.makedirs(scripts_dir, exist_ok=True)
        os.makedirs(multi_dir, exist_ok=True)
        os.makedirs(bin_dir, exist_ok=True)

        # Simulate CRLF + legacy agy-go-dns-wrap block upgrade
        legacy_launcher = SAMPLE_LAUNCHER.replace(
            'exec "$TARGET" "$@"',
            'WRAPPER="${PREFIX:-$HOME/usr}/bin/agy-go-dns-wrap"\nif [ -x "$WRAPPER" ]; then\n  exec "$WRAPPER" "$TARGET" "$@"\nfi\nexec "$TARGET" "$@"',
        ).replace("\n", "\r\n")
        launcher = os.path.join(scripts_dir, "gdrive")
        with open(launcher, "wb") as f:
            f.write(legacy_launcher.encode("utf-8"))

        # Multi-skill launcher with quoted TOOL="helper"
        helper_launcher = os.path.join(multi_dir, "helper")
        with open(helper_launcher, "w", encoding="utf-8") as f:
            f.write(SAMPLE_LAUNCHER.replace("TOOL=gdrive", 'TOOL="helper"'))

        # Existing symlink in $PREFIX/bin should be atomically replaced
        prefix_bin = os.path.join(prefix, "bin")
        os.makedirs(prefix_bin, exist_ok=True)
        os.symlink("/nonexistent/old-shim", os.path.join(prefix_bin, "gdrive"))

        # Existing ELF binary in $PREFIX/bin must NEVER be clobbered
        real_elf_dir = os.path.join(plugins_dir, "protect", "skills", "protect", "scripts")
        os.makedirs(real_elf_dir, exist_ok=True)
        with open(os.path.join(real_elf_dir, "curl"), "w", encoding="utf-8") as f:
            f.write(SAMPLE_LAUNCHER.replace("TOOL=gdrive", "TOOL=curl"))
        real_curl = os.path.join(prefix_bin, "curl")
        real_curl_bytes = _make_fake_elf64(b"/system/bin/linker64")
        with open(real_curl, "wb") as f:
            f.write(real_curl_bytes)

        pinned_bin = os.path.join(bin_dir, "gdrive-1015343799")
        bin_bytes = _make_fake_elf64(None) + b"PINNED_PAYLOAD"
        with open(pinned_bin, "wb") as f:
            f.write(bin_bytes)
        expected_sha = hashlib.sha256(bin_bytes).hexdigest()

        res1 = self.mod.repair_plugins(plugins_dir, prefix)
        self.assertEqual(sorted(res1["repaired_launchers"]), ["curl", "gdrive", "helper"])
        self.assertEqual(sorted(res1["repaired_shims"]), ["gdrive", "helper"])

        with open(launcher, encoding="utf-8") as f:
            patched = f.read()
        self.assertTrue(patched.startswith("#!/system/bin/sh\n"))
        self.assertNotIn("\r", patched)
        self.assertNotIn("agy-go-dns-wrap", patched)
        self.assertIn("antigravity-app", patched)
        self.assertIn(
            'LD_LIBRARY_PATH="$AGY_PREFIX/lib" exec "$AGY_PREFIX/bin/python3" "$AGY_PREFIX/bin/agy-plugin-exec" run "$TARGET" "$@"',
            patched,
        )

        # Real ELF binary in $PREFIX/bin/curl must be untouched
        with open(real_curl, "rb") as f:
            self.assertEqual(f.read(), real_curl_bytes)

        # Second pass must be completely idempotent
        res2 = self.mod.repair_plugins(plugins_dir, prefix)
        self.assertEqual(res2["repaired_launchers"], [])
        self.assertEqual(res2["repaired_shims"], [])

        # Pinned binary SHA-256 must remain untouched
        with open(pinned_bin, "rb") as f:
            got_sha = hashlib.sha256(f.read()).hexdigest()
        self.assertEqual(got_sha, expected_sha)

    def test_parse_host_port_and_ssrf_ip_filter(self):
        self.assertEqual(self.mod._parse_host_port("example.com:443", 443), ("example.com", 443))
        self.assertEqual(self.mod._parse_host_port("example.com", 80), ("example.com", 80))
        self.assertEqual(self.mod._parse_host_port("[::1]:8080", 443), ("::1", 8080))
        self.assertEqual(self.mod._parse_host_port("[2001:db8::1]", 443), ("2001:db8::1", 443))
        for bad in ("", "host:0", "host:70000", "host:abc", "[::1", "2001:db8::1"):
            with self.assertRaises(ValueError, msg=bad):
                self.mod._parse_host_port(bad, 443)

        for blocked in ("127.0.0.1", "127.0.0.53", "::1", "::ffff:127.0.0.1", "0.0.0.0", "169.254.169.254", "fe80::1"):
            self.assertTrue(self.mod._is_blocked_ip(blocked), msg=blocked)
        for allowed in ("8.8.8.8", "142.250.80.46", "2001:4860:4860::8888"):
            self.assertFalse(self.mod._is_blocked_ip(allowed), msg=allowed)

    def test_loopback_connect_proxy_auth_ssrf_half_close_and_http(self):
        # 1. Default proxy enforces auth (407) and blocks loopback SSRF (403)
        strict_proxy = self.mod.LoopbackConnectProxy()
        try:
            with socket.create_connection(("127.0.0.1", strict_proxy.port), timeout=5) as c:
                c.sendall(b"CONNECT 127.0.0.1:45160 HTTP/1.1\r\nHost: 127.0.0.1:45160\r\n\r\n")
                self.assertIn(b"407 Proxy Authentication Required", c.recv(256))

            with socket.create_connection(("127.0.0.1", strict_proxy.port), timeout=5) as c:
                c.sendall(
                    (
                        "CONNECT 127.0.0.1:45160 HTTP/1.1\r\n"
                        "Host: 127.0.0.1:45160\r\n"
                        f"Proxy-Authorization: {strict_proxy.auth_header}\r\n\r\n"
                    ).encode("ascii")
                )
                self.assertIn(b"403 Forbidden", c.recv(256))

            with socket.create_connection(("127.0.0.1", strict_proxy.port), timeout=5) as c:
                c.sendall(
                    (
                        "DELETE /relative HTTP/1.1\r\n"
                        f"Proxy-Authorization: {strict_proxy.auth_header}\r\n\r\n"
                    ).encode("ascii")
                )
                self.assertIn(b"405 Method Not Allowed", c.recv(256))
        finally:
            strict_proxy.close()

        # 2. Half-close CONNECT test + plain HTTP header sanitization test
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0))
        srv_port = srv.getsockname()[1]
        srv.listen(4)
        received_http_req: list[bytes] = []

        def _serve_two():
            # Connection 1: wait for client half-close EOF before replying
            c1, _ = srv.accept()
            chunks = []
            while True:
                d = c1.recv(64)
                if not d:
                    break
                chunks.append(d)
            c1.sendall(b"AFTER-HALF-CLOSE:" + b"".join(chunks))
            c1.close()

            # Connection 2: plain HTTP echo of received headers
            c2, _ = srv.accept()
            raw = c2.recv(4096)
            received_http_req.append(raw)
            c2.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
            c2.close()

        t = threading.Thread(target=_serve_two, daemon=True)
        t.start()

        proxy = self.mod.LoopbackConnectProxy(allow_loopback=True, require_auth=True)
        try:
            with socket.create_connection(("127.0.0.1", proxy.port), timeout=5) as c:
                c.sendall(
                    (
                        f"CONNECT 127.0.0.1:{srv_port} HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{srv_port}\r\n"
                        f"Proxy-Authorization: {proxy.auth_header}\r\n\r\n"
                    ).encode("ascii")
                )
                resp = c.recv(128)
                self.assertIn(b"200 Connection Established", resp)
                c.sendall(b"hello-drive")
                c.shutdown(socket.SHUT_WR)
                reply = c.recv(128)
                self.assertEqual(reply, b"AFTER-HALF-CLOSE:hello-drive")

            with socket.create_connection(("127.0.0.1", proxy.port), timeout=5) as c:
                c.sendall(
                    (
                        f"GET http://127.0.0.1:{srv_port}/test HTTP/1.1\r\n"
                        f"Host: 127.0.0.1:{srv_port}\r\n"
                        "Proxy-Connection: keep-alive\r\n"
                        "Connection: keep-alive\r\n"
                        f"Proxy-Authorization: {proxy.auth_header}\r\n\r\n"
                    ).encode("ascii")
                )
                http_reply = c.recv(256)
                self.assertIn(b"200 OK", http_reply)
                self.assertTrue(http_reply.endswith(b"OK"))

            t.join(timeout=3)
            self.assertEqual(len(received_http_req), 1)
            fwd = received_http_req[0].decode("iso-8859-1")
            self.assertTrue(fwd.startswith("GET /test HTTP/1.1\r\n"))
            self.assertNotIn("Proxy-Authorization", fwd)
            self.assertNotIn("Proxy-Connection", fwd)
            self.assertIn("\r\nConnection: close\r\n", fwd)
        finally:
            proxy.close()
            srv.close()
            t.join(timeout=2)

    def test_main_cli_dispatch(self):
        self.assertEqual(self.mod.main(["--help"]), 0)
        self.assertEqual(self.mod.main([]), 2)
        self.assertEqual(self.mod.main(["unknown"]), 2)
        self.assertEqual(self.mod.main(["run"]), 2)
        self.assertEqual(self.mod.main(["cli"]), 2)
        self.assertEqual(
            self.mod.main(["repair", "--quiet", "--plugins-dir", os.path.join(self.tmp, "missing"), "--prefix", self.tmp]),
            0,
        )


if __name__ == "__main__":
    unittest.main()
