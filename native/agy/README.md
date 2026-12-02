# native/agy

## Overview
Native Bionic ARM64 (`aarch64-linux-android`) Rust multicall binary (`agy`) replacing shell/Python hot paths for `agy-fix-paths`, `agy-notify`, `agy-plugin-env`, `agy-git-credential`, `agy-mcp-android`, `agy-mcp-browser`, `agy-mcp-github`, `agy-daemon`, `pkg-core`, and `runtime/bin` bridge wrappers, with fallback compatibility to the existing bash/Python scripts.

## Interface
- `agy version` / `--version` / `-V`: prints binary version.
- `agy fix-paths [--dry-run] [--normalize-crlf] [PATH...]` (and multicall `argv[0]=agy-fix-paths`): single-pass rewrite of `/data/(data|user/[0-9]+)/[^/]*/files/usr` and line-1 `#!/usr/bin/env [-S]` shebangs to `$PREFIX` (plus optional CRLF normalization on `#!` scripts), skipping symlinks and binary files (NUL in first 8192 bytes) and atomically replacing modified files while preserving mode and owner (4-thread pool for >32 files).
- `agy notify [post|cancel|list] ...` (and multicall `argv[0]=agy-notify`): resolves gateway port (`AGY_GATEWAY_PORT -> $HOME/logs/gateway.port -> $HOME/logs/core.state.json -> 45161/45160`) and token (`AGY_GATEWAY_TOKEN -> AGY_GATEWAY_TOKEN_FILE -> $HOME/logs/gateway.token`), posts Python-identical JSON envelopes (`id = (crc32(tag) & 0x7fffffff) || 1`) to `http://127.0.0.1:<port>/gateway` with `X-Agy-Gateway-Token`, and falls back to `rish` using strict POSIX single-quoting (`'...'`).
- `agy cloud-proxy`: runs the Antigravity Cloud Code quota/telemetry/stream proxy with `memchr::memmem` fast bypass, bounded 16-worker pool, and HTTP/1.1 keep-alive.
- `agy plugin-env [export|eval]` / `agy git-credential [get|store|erase]` (and multicall `argv[0]=agy-plugin-env`, `agy-git-credential`): resolves plugin auth token/env exports and Git credentials natively.
- `agy bridge` (and multicall `<tool>` symlinked in `runtime/bin/`): executes `$PREFIX/bin/<tool>` directly with Bionic `LD_LIBRARY_PATH`/`LD_PRELOAD` and `GODEBUG` sanitization.
- `agy mcp-android`, `agy mcp-browser`, `agy mcp-github` (and multicall `argv[0]=agy-mcp-*`): native stdio MCP JSON-RPC 2.0 servers with keep-alive `GatewayClient`.
- `agy daemon ...` (and multicall `argv[0]=agy-daemon`): native background scheduler with `inotify` + `poll` event loop, cron/interval/delay/GitHub/battery/webhook triggers, and `task` subcommands.
- `agy pkg-core ...`: native `pkg` acceleration subcommands (`vercmp`, `index-build`, `index-lookup`, `index-provider`, `index-search`, `index-list`, `index-all`, `plan`, `db-sync-dpkg`, `deb-install-data`, `rewrite-prefix`).

## Invariants
- Targets `aarch64-linux-android` (Bionic, API 24, `max-page-size=16384`) — never musl or glibc.
- Compiled release binary (`env/overlay/bin/agy`) is staged during APK build by `modules/builder/04b_build_native.sh` and excluded from git via `.gitignore`.
- `[profile.release]` compiles with `opt-level = "s"`, `lto = true`, `codegen-units = 1`, `panic = "abort"`, `strip = true`.

## Verification
- Run: `cargo test --manifest-path native/agy/Cargo.toml`
- Run: `REQUIRE_NATIVE=1 bash modules/builder/04b_build_native.sh`
