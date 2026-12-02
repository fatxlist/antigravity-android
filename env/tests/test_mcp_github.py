import importlib.machinery
import io
import json
import os
import unittest
import urllib.error
from unittest import mock

SCRIPT_PATH = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "overlay", "bin", "agy-mcp-github")
)
loader = importlib.machinery.SourceFileLoader("agy_mcp_github", SCRIPT_PATH)
mcp = loader.load_module()


class _FakeHttpResp:
    def __init__(self, payload, status=200, headers=None):
        self._raw = json.dumps(payload).encode("utf-8")
        self.status = status
        self.headers = headers or {}

    def read(self, n=-1):
        return self._raw if n is None or n < 0 else self._raw[:n]

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class McpGithubTests(unittest.TestCase):
    def test_initialize_and_tools_list(self):
        init_res = mcp.handle_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
        self.assertEqual(init_res["result"]["serverInfo"]["name"], "github")

        list_res = mcp.handle_message({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
        tools = list_res["result"]["tools"]
        names = {t["name"] for t in tools}
        self.assertEqual(len(tools), 12)
        self.assertIn("github_get_repo", names)
        self.assertIn("github_create_issue", names)
        self.assertIn("github_get_file_contents", names)

    def test_input_validation_rejects_traversal(self):
        with self.assertRaises(ValueError):
            mcp._validate_owner_repo("../bad", "repo")
        with self.assertRaises(ValueError):
            mcp._validate_repo_path("a/../../etc/passwd")

    def test_mocked_rest_calls_and_token_redaction(self):
        with mock.patch.dict(os.environ, {"GH_TOKEN": "ghp_secret_tok_999"}, clear=False):
            with mock.patch.object(
                mcp.urllib.request,
                "urlopen",
                return_value=_FakeHttpResp({"full_name": "octo/repo", "stargazers_count": 7}),
            ):
                res = mcp.handle_message({
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {"name": "github_get_repo", "arguments": {"owner": "octo", "repo": "repo"}},
                })
                body = json.loads(res["result"]["content"][0]["text"])
                self.assertTrue(body["ok"])
                self.assertEqual(body["full_name"], "octo/repo")

            with mock.patch.object(
                mcp.urllib.request,
                "urlopen",
                return_value=_FakeHttpResp({"number": 42, "title": "Bug", "html_url": "https://github.com/octo/repo/issues/42"}),
            ):
                res = mcp.handle_message({
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {
                        "name": "github_create_issue",
                        "arguments": {"owner": "octo", "repo": "repo", "title": "Bug"},
                    },
                })
                body = json.loads(res["result"]["content"][0]["text"])
                self.assertTrue(body["ok"])
                self.assertEqual(body["number"], 42)

            err_body = io.BytesIO(b'{"message":"bad token ghp_secret_tok_999"}')
            http_err = urllib.error.HTTPError("https://api.github.com/user", 401, "Unauthorized", {}, err_body)
            with mock.patch.object(mcp.urllib.request, "urlopen", side_effect=http_err):
                res = mcp.handle_message({
                    "jsonrpc": "2.0",
                    "id": 5,
                    "method": "tools/call",
                    "params": {"name": "github_get_me", "arguments": {}},
                })
                text = res["result"]["content"][0]["text"]
                self.assertNotIn("ghp_secret_tok_999", text)
                self.assertIn("[REDACTED]", text)

    def test_inprocess_token_resolution_and_cache_invalidation(self):
        import shutil
        import tempfile

        tmpdir = tempfile.mkdtemp(prefix="agy_mcp_gh_tok_")
        try:
            secrets_path = os.path.join(tmpdir, "plugin-secrets.json")
            scope_path = os.path.join(tmpdir, "credential-user-scope")
            plugins_dir = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "plugins"))
            with open(scope_path, "w", encoding="utf-8") as f:
                f.write("user-abc\n")
            base = "user-abc/apikey:579d39f8525a22cf"
            with open(secrets_path, "w", encoding="utf-8") as f:
                json.dump({
                    f"{base}_ACCOUNTS": ["1", "2"],
                    f"{base}_DEFAULT": "1",
                    f"{base}@1": "ghp_default_1",
                    f"{base}@2": "ghp_work_2",
                    f"{base}@2_LABEL": "work",
                }, f)
            env_patch = {
                "GH_TOKEN": "",
                "GITHUB_TOKEN": "",
                "AGY_ACCOUNT": "",
                "AGY_PLUGIN_SECRETS_FILE": secrets_path,
                "AGY_CREDENTIAL_USER_SCOPE_FILE": scope_path,
                "AGY_PLUGINS_DIR": plugins_dir,
            }
            with mock.patch.dict(os.environ, env_patch, clear=False):
                mcp._TOKEN_CACHE.clear()
                self.assertEqual(mcp._resolve_github_token(), "ghp_default_1")
                self.assertEqual(mcp._resolve_github_token(account="work"), "ghp_work_2")
                with open(secrets_path, "w", encoding="utf-8") as f:
                    json.dump({
                        f"{base}_ACCOUNTS": ["1", "2"],
                        f"{base}_DEFAULT": "1",
                        f"{base}@1": "ghp_default_updated_3",
                        f"{base}@2": "ghp_work_2",
                        f"{base}@2_LABEL": "work",
                    }, f)
                self.assertEqual(mcp._resolve_github_token(), "ghp_default_updated_3")
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
