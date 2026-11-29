#!/usr/bin/env python3
"""
Unit tests for env/overlay/bin/agy-plugin-env and agy-git-credential:
- Reading plugin-secrets.json safely via AGY_PLUGIN_SECRETS_FILE / AGY_PLUGINS_DIR
- Multi-account resolution via AGY_ACCOUNT (id, account-id, identity, label, default)
- Preserving explicit user GH_TOKEN / GITHUB_TOKEN overrides
- Unsetting stale auto-injected tokens when switching to an unknown AGY_ACCOUNT
- Subprocess execution (`exec`) and Git credential helper (`git-credential get`)
"""

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
ENV_DIR = os.path.dirname(TESTS_DIR)
REPO_ROOT = os.path.dirname(ENV_DIR)
PLUGIN_ENV_BIN = os.path.join(ENV_DIR, "overlay", "bin", "agy-plugin-env")
GIT_CRED_BIN = os.path.join(ENV_DIR, "overlay", "bin", "agy-git-credential")
REPO_PLUGINS_DIR = os.path.join(REPO_ROOT, "plugins")


def _clean_env(extra=None):
    env = dict(os.environ)
    for k in (
        "GH_TOKEN",
        "GITHUB_TOKEN",
        "AGY_ACCOUNT",
        "_AGY_GH_TOKEN_SOURCE",
        "_AGY_GH_TOKEN_ACCOUNT",
        "_AGY_GH_TOKEN_FP",
        "AGY_PLUGIN_SECRETS_FILE",
        "AGY_CREDENTIAL_USER_SCOPE_FILE",
        "AGY_PLUGINS_DIR",
    ):
        env.pop(k, None)
    if extra:
        env.update(extra)
    return env


class PluginEnvTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp(prefix="agy_plugin_env_test_")
        self.secrets_path = os.path.join(self.tmpdir, "plugin-secrets.json")
        self.scope_path = os.path.join(self.tmpdir, "credential-user-scope")
        with open(self.scope_path, "w", encoding="utf-8") as f:
            f.write("user-abc\n")
        base = "user-abc/apikey:579d39f8525a22cf"
        secrets = {
            f"{base}_ACCOUNTS": ["1", "2"],
            f"{base}_DEFAULT": "1",
            f"{base}@1": "ghp_personal_tok_111",
            f"{base}@1_IDENTITY": "alice",
            f"{base}@1_LABEL": "personal",
            f"{base}@2": "ghp_work_tok_222",
            f"{base}@2_IDENTITY": "alice-corp",
            f"{base}@2_LABEL": "work",
        }
        with open(self.secrets_path, "w", encoding="utf-8") as f:
            json.dump(secrets, f)
        self.base_extra = {
            "AGY_PLUGIN_SECRETS_FILE": self.secrets_path,
            "AGY_CREDENTIAL_USER_SCOPE_FILE": self.scope_path,
            "AGY_PLUGINS_DIR": REPO_PLUGINS_DIR,
        }

    def tearDown(self):
        import shutil
        shutil.rmtree(self.tmpdir, ignore_errors=True)

    def _run(self, args, extra_env=None, stdin_text=None):
        env_map = dict(self.base_extra)
        if extra_env:
            env_map.update(extra_env)
        return subprocess.run(
            [sys.executable, "-B", PLUGIN_ENV_BIN] + args,
            env=_clean_env(env_map),
            input=stdin_text,
            text=True,
            capture_output=True,
            check=False,
        )

    def test_sh_exports_default_account(self):
        res = self._run(["sh"])
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("export GH_TOKEN=ghp_personal_tok_111", res.stdout)
        self.assertIn("export GITHUB_TOKEN=ghp_personal_tok_111", res.stdout)
        self.assertIn("export _AGY_GH_TOKEN_SOURCE=plugin", res.stdout)

    def test_sh_selects_account_by_id_label_or_identity(self):
        for selector in ("2", "account-2", "alice-corp", "work"):
            res = self._run(["sh"], extra_env={"AGY_ACCOUNT": selector})
            self.assertEqual(res.returncode, 0, f"selector={selector}: {res.stderr}")
            self.assertIn("export GH_TOKEN=ghp_work_tok_222", res.stdout, selector)
            self.assertIn("export GITHUB_TOKEN=ghp_work_tok_222", res.stdout, selector)

    def test_sh_preserves_explicit_user_override(self):
        res = self._run(["sh"], extra_env={"GH_TOKEN": "ghp_manual_override"})
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(res.stdout.strip(), "")

    def test_sh_unsets_stale_plugin_token_on_unknown_account(self):
        fp = hashlib.sha256(b"stale").hexdigest()[:8]
        res = self._run(
            ["sh"],
            extra_env={
                "AGY_ACCOUNT": "nonexistent",
                "_AGY_GH_TOKEN_SOURCE": "plugin",
                "_AGY_GH_TOKEN_FP": fp,
                "GH_TOKEN": "stale",
            },
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("unset GH_TOKEN", res.stdout)
        self.assertIn("unset GITHUB_TOKEN", res.stdout)

    def test_exec_injects_token_and_preserves_override(self):
        res = self._run(
            ["exec", "--", sys.executable, "-c", "import os; print(os.environ.get('GH_TOKEN'))"],
            extra_env={"AGY_ACCOUNT": "work"},
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(res.stdout.strip(), "ghp_work_tok_222")

        res_override = self._run(
            ["exec", "--", sys.executable, "-c", "import os; print(os.environ.get('GH_TOKEN'))"],
            extra_env={"GH_TOKEN": "ghp_caller_wins"},
        )
        self.assertEqual(res_override.returncode, 0, res_override.stderr)
        self.assertEqual(res_override.stdout.strip(), "ghp_caller_wins")

    def test_git_credential_get_github_vs_other_hosts(self):
        res = self._run(
            ["git-credential", "get"],
            stdin_text="protocol=https\nhost=github.com\n\n",
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("username=x-access-token\n", res.stdout)
        self.assertIn("password=ghp_personal_tok_111\n", res.stdout)

        res_other = self._run(
            ["git-credential", "get"],
            stdin_text="protocol=https\nhost=gitlab.com\n\n",
        )
        self.assertEqual(res_other.returncode, 0)
        self.assertEqual(res_other.stdout, "")

        res_http = self._run(
            ["git-credential", "get"],
            stdin_text="protocol=http\nhost=github.com\n\n",
        )
        self.assertEqual(res_http.returncode, 0)
        self.assertEqual(res_http.stdout, "")

        res_erase = self._run(["git-credential", "erase"], stdin_text="")
        self.assertEqual(res_erase.returncode, 0)
        self.assertEqual(res_erase.stdout, "")

        self.assertTrue(os.access(GIT_CRED_BIN, os.X_OK), "agy-git-credential must be executable")
        self.assertTrue(os.access(PLUGIN_ENV_BIN, os.X_OK), "agy-plugin-env must be executable")


if __name__ == "__main__":
    unittest.main(verbosity=2)
