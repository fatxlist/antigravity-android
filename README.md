<div align="center">

  <p>
    <b>English</b> &nbsp;&bull;&nbsp; <a href="README.ru.md">Русский</a>
  </p>

  <img src="docs/assets/logo.png" alt="Antigravity" width="88" height="88" style="border-radius: 20px;" />

  # Antigravity for Android

  **An autonomous AI coding agent that runs natively on your phone. No PRoot, no chroot, no VM.**

  [![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
  [![Arch](https://img.shields.io/badge/ARM64-v8.0--A%2B-blue?style=flat-square)](https://arm.com)
  [![Release](https://img.shields.io/badge/App-v2.10.6-blueviolet?style=flat-square)](https://github.com/fatxlist/antigravity-android/releases)
  [![Core](https://img.shields.io/badge/Core-v2.43.1-0A7EA4?style=flat-square)](modules/core)
  [![Build](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml/badge.svg)](https://github.com/fatxlist/antigravity-android/actions/workflows/build-and-release.yml)
  [![License](https://img.shields.io/badge/License-Apache_2.0-orange?style=flat-square)](LICENSE)

  <p>
    <a href="#overview">Overview</a> &nbsp;&bull;&nbsp;
    <a href="#how-it-works">How it works</a> &nbsp;&bull;&nbsp;
    <a href="#features">Features</a> &nbsp;&bull;&nbsp;
    <a href="#security">Security</a> &nbsp;&bull;&nbsp;
    <a href="#quick-start">Quick start</a> &nbsp;&bull;&nbsp;
    <a href="#development">Development</a> &nbsp;&bull;&nbsp;
    <a href="#repository-structure">Structure</a>
  </p>

  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero_dark.png">
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/hero_light.png">
    <img alt="Antigravity interface" src="docs/assets/hero_dark.png" width="100%" style="border-radius: 12px; border: 1px solid rgba(128,128,128,0.2);" />
  </picture>

</div>

---

## Overview

Antigravity for Android runs the official Antigravity agent **directly in Android userspace (Bionic)**. The upstream `language_server` binary starts through a bundled glibc loader, so there is no emulation layer between the agent and your hardware.

The agent is driven by Gemini and by external OpenAI-compatible models (DeepSeek and others). It reads repositories, edits code across a project tree, runs shell and browser tools, and executes tests, all on the device.

| | |
| :--- | :--- |
| **Native** | No PRoot, chroot or virtualization. Full speed of UFS storage and CPU cores. |
| **Compatible** | Transparent LSE atomic and SIMD emulation for ARMv8.0-A devices. |
| **Self-contained** | Built-in `pkg` package manager, MCP servers, background daemon and Rust helper binary. |
| **Gradle-free** | The APK is built with plain `javac`, D8 and `aapt`, on a phone or on CI. |

---

## How it works

```mermaid
flowchart LR
    UI["WebView UI<br/>(web/)"] <-->|"loopback"| APP["Android host app<br/>(app/)"]
    APP -->|"starts"| CORE["language_server<br/>patched, glibc loader<br/>:45157"]
    APP --- GW["SystemGatewayServer<br/>:45160"]
    GW --- MCP["MCP servers<br/>android-device, chrome_devtools"]
    GW --- DAEMON["agy-daemon<br/>cron, file and GitHub triggers"]
    CORE -->|"CloudCode requests"| PROXY["Rust CloudCode proxy<br/>:45162"]
    PROXY --> MODELS["Gemini and external models"]
```

At build time, `modules/patches` applies signature-based binary patches to the upstream core (syscalls, SIGILL handling, DNS, PTY, sandbox). The patched runtime is staged into the APK together with the web bundle and the `env/` userspace.

---

## Features

### Agent runtime

* **Patched upstream core.** Dynamic, fail-closed binary patching (`faccessat`, `fchmodat`, `pidfd`, `sigill`, `sigprocmask`, `resolv`, `failfast`, `pty_shell`, `sandbox`) with no fixed offsets. Patches are matched by instruction signatures, so they survive upstream releases.
* **External models.** A local Rust CloudCode proxy serves DeepSeek and OpenAI-compatible endpoints, with an in-app External Models panel.
* **Multi-agent swarms.** Swarm UI sidecar overlay (`plugins/swarm`) with a quick-open chip.

### Mobile experience

* **Quota dashboard** for several accounts, with 5h/7d progress bars, reset countdowns and a `Best available` hint.
* **Backup and restore** of skills, plugins and settings. Secrets are excluded.
* **Navigation and controls:** step-by-step Back with a double-back guard, extra-keys bar, Desktop Mode, localhost preview, Android share sheet, voice mode.
* **In-app OTA updates.** `UpdateChecker` installs new APKs after SHA-256 verification.
* **Power-aware.** `CoreServerService` stops itself when idle. Doze wakeups and boot autostart are opt-in.

### Tooling and automation

* **MCP servers** `agy-mcp-android` and `agy-mcp-browser` (`chrome_devtools`) are seeded into `~/.gemini/config/`.
* **GitHub plugin** with RFC 8628 Device Flow, `agy-plugin-env` and `agy-git-credential`.
* **`agy-daemon`:** a lightweight scheduler with a `flock` singleton, cron, file-watch and GitHub triggers, and ConnectRPC task dispatch.
* **`pkg`:** a Termux-compatible package manager with parallel HTTP/2 downloads.
* **Optional Shizuku** for ADB-level commands (`uid=2000`) without root.
* **Rust `agy` multicall binary** (`native/agy`) provides `agy-fix-paths`, `agy-notify`, the CloudCode proxy and more.

---

## Security

| Area | Measure |
| :--- | :--- |
| **Local gateway** | Per-install 256-bit token in `files/logs/gateway.token` (`0600`), compared in constant time on every `/gateway/*` call. |
| **Loopback TLS** | Approval callbacks and ConnectRPC pin the certificate of the current core process and accept only `127.0.0.1` / `localhost`. |
| **File sharing** | `AppFileProvider` fails closed and blocks `.gemini`, `gateway.token`, `core.state.json`, `approvals.json`, `shared_prefs` and `databases`. |
| **Process limits** | `RishExecutor` enforces a 60 s timeout and a 256 KB output cap. `agy-upgrade` is protected against shell and Python injection. |
| **Install identity** | `OnboardingSeeder` generates a unique UUID per install. |
| **Release signing** | Production builds refuse to run without explicit `AGY_RELEASE_*` credentials. Debug signing needs `--dev` or `--allow-debug-sign`. |

---

## Quick start

1. **Download `antigravity.apk`** from [Releases](https://github.com/fatxlist/antigravity-android/releases).
2. **Install it** and grant permissions:
   * **All files access** (`MANAGE_EXTERNAL_STORAGE`) on Android 11+, for projects and downloads.
   * **Notifications** (`POST_NOTIFICATIONS`) on Android 13+, for approval prompts and background tasks.
   * *(Optional)* **Shizuku** for ADB-level privileges.
3. **Install your toolchain** from the built-in terminal, or ask the agent to do it:
   ```bash
   pkg update && pkg install git python nodejs
   ```

**Requirements:** Android 7.0+ (API 24), ARM64 (ARMv8.0-A or newer).

| Port | Purpose |
| :--- | :--- |
| `45157` | Core server (release). `45158` for the dev edition. |
| `45160` | `SystemGatewayServer`. `45161` for the dev edition. |
| `45162` | CloudCode proxy. `45163` for the dev edition. |

These ports are reserved. Bind your own dev servers to `3000`, `5173`, `8000` or `8080` on `127.0.0.1`.

---

## Development

### Build the APK

```bash
bash build.sh --dev                # debuggable dev edition (com.agy.dev), dist/antigravity-dev.apk
bash build.sh --allow-debug-sign   # release package signed with the debug keystore, local testing only
bash build.sh                      # production release, needs AGY_RELEASE_* signing variables
```

Production signing variables: `AGY_RELEASE_KEYSTORE`, `AGY_RELEASE_KEY_ALIAS`, `AGY_RELEASE_KEY_PASS`, `AGY_RELEASE_STORE_PASS`.

> [!IMPORTANT]
> Never distribute `--allow-debug-sign` builds as production releases.

### Test locally

Tests run on your machine before pushing. CI does not run them.

```bash
bash test_all_modules.sh   # all suites plus a live core boot (E2E)
```

The script covers version parity, `modules/*`, the Rust crate, `env/`, the web bundle and Java unit tests. Each suite also runs on its own, see `test_all_modules.sh` for the exact commands.

### Update the upstream core

```bash
python3 modules/runner/auto_update.py check   # compare with the latest upstream build
python3 modules/runner/auto_update.py apply   # download, patch, refresh specs, checksums and badges
bash web/build.sh                             # rebuild patched web bundles, check for [web-patch] warnings
bash test_all_modules.sh                      # verify everything, including the live core boot
```

If a binary patch or a web anchor no longer matches after an upstream release, `apply` stops with an error. Update the signature in `modules/patches` or the anchor in `web/patch_main.py`, then rerun.

### CI

GitHub Actions is used for builds only:

| Workflow | Trigger | Purpose |
| :--- | :--- | :--- |
| `build-and-release.yml` | `v*` tag or manual dispatch | Builds `antigravity.apk` and publishes the release for tags. |
| `auto-update.yml` | Manual | Syncs the upstream core and opens a PR. |
| `sync-core.yml` | Manual | Syncs a specific upstream version and build ID. |

Tagged releases need the secrets `AGY_RELEASE_KEYSTORE_B64`, `AGY_RELEASE_KEY_ALIAS`, `AGY_RELEASE_KEY_PASS` and `AGY_RELEASE_STORE_PASS`. The release body comes from `RELEASE_NOTES.md`, and `modules/builder/check_versions.py` verifies that versions match `config/app.env`.

---

## Repository structure

```text
antigravity-android/
├── app/                # Android host: splash, WebView, gateway, notifications, MCP/Shizuku bridges
├── web/                # Web frontend, upstream bundle patcher, SSE recovery, themes, Desktop Mode
├── native/agy/         # Rust multicall binary (fix-paths, notify, CloudCode proxy)
├── env/                # Bionic userspace, Termux overlay, pkg, agy-daemon, liblse_compat
├── modules/
│   ├── core/           # Pristine core, glibc loader, shims, seed state, SHA-256 manifest
│   ├── patches/        # Binary patcher (syscalls, SIGILL, resolv, failfast, PTY, sandbox)
│   ├── io/             # I/O bus: event broker, FIFO pipes, sockets
│   ├── env/            # Path resolver, authenticated bridge client, diagnostics, CLI
│   ├── builder/        # Gradle-free APK builder with a fail-closed signer
│   └── runner/         # Runtime preparation, health probe, core auto-update, E2E test
├── plugins/            # Built-in plugins (github, swarm)
├── config/             # App constants (app.env, tools.env) and agent rules
├── .github/workflows/  # Release build and manual core sync
├── docs/assets/        # Branding and screenshots
├── build.sh            # APK build entry point
└── test_all_modules.sh # Full local test runner
```

> [!TIP]
> Every directory above has its own `README.md` with interfaces, invariants and verification commands.

---

<div align="center">
  <sub>Licensed under <a href="LICENSE">Apache 2.0</a> &bull; Forked from <a href="https://github.com/werdio325-png/antigravity-android">werdio325-png/antigravity-android</a></sub>
</div>
