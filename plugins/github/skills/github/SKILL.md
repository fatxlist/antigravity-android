---
name: github
description: >-
  Interact with GitHub repositories, pull requests, issues, and workflows using
  one or more local GitHub accounts managed by the Antigravity GitHub plugin.
  Use whenever the user asks to work with GitHub or switch between labeled
  GitHub accounts (e.g. personal, work).
---

# GitHub (Multi-Account Plugin)

Use connected local GitHub Personal Access Tokens (PATs) managed in
**Customizations → Installed → Plugins → GitHub (Local)** to run `gh` and `git` commands
without storing plaintext tokens in scripts or asking the user to paste secrets
into chat.

## Checking Connected Accounts

Always call `list_plugin_accounts` before running GitHub commands so you know:
1. Whether at least one `github` account is connected.
2. Which account is the default, and the exact account names (`account-1`,
   `account-2`, or resolved GitHub usernames) and user-assigned labels (such as
   `personal` or `work`).

If no `github` account is connected, ask the user to open
**Customizations → Installed → Plugins → GitHub (Local)** and sign in with GitHub
or add a Personal Access Token. Do not ask the user to paste their token into chat.

## Selecting an Account (`AGY_ACCOUNT`)

- **Default account:** Run `gh` or `git` directly; Antigravity automatically
  injects `GH_TOKEN` and `GITHUB_TOKEN` (and configures `agy-git-credential`
  for HTTPS `github.com` remotes on Android) for the default connected account.
- **Specific account:** Prefix the command with `AGY_ACCOUNT=<account>`. On
  desktop, pass the account **name** returned by `list_plugin_accounts`; on
  Android, `agy-plugin-env` accepts the account name (`account-2`), numeric ID
  (`2`), resolved GitHub username, or user-assigned label (`work`):
  ```bash
  AGY_ACCOUNT=account-2 gh api user --jq .login
  AGY_ACCOUNT=work git push
  ```
- Explicit `GH_TOKEN` / `GITHUB_TOKEN` values set in the environment are always
  preserved and never overwritten by `agy-plugin-env`.
- Never inspect environment variables to print `GH_TOKEN` or `GITHUB_TOKEN`.
