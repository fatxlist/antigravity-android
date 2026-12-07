# Core Shims (`modules/core/shims`)

## Overview
Groups Android POSIX `/system/bin/sh` compatibility shims packaged into the runtime `bin/` directory by `modules/core/bundle/pack_binaries.py`, bridging Linux browser/URL openers and Shizuku privileged shell invocations to Android system services.

## Subdirectories & Boundaries
- System Shims: [system/README.md](./system/README.md) - Primary system URL-opener shim (`xdg_open.sh`) emitting stdout URL markers and dispatching Android Activity Manager intents; browser delegates (`chrome`, `open_helper`, etc.) are created as symlinks by `pack_binaries.py`, and `rish` is sourced from `env/overlay/bin/rish`.

## Invariants
- `[system/xdg_open.sh:LD_PRELOAD]` / `[env/overlay/bin/rish]`: All entrypoints strip `LD_PRELOAD` and `LD_LIBRARY_PATH` before invoking Android `/system/bin/am` or `/system/bin/app_process`.
- `[system/xdg_open.sh:AGY_SHIM_NO_AM]`: Any non-empty `AGY_SHIM_NO_AM` disables `/system/bin/am` intent dispatch while preserving stdout marker emission.

## Side Effects
- `[system/xdg_open.sh:com.agy.ACTION_OPEN_URL]` / `[system/xdg_open.sh:android.intent.action.VIEW]`: Prints `AGY_OPEN_URL=$URL` and `ANTIGRAVITY_OPEN_URL: $URL` to `stdout`, broadcasts `com.agy.ACTION_OPEN_URL` to `com.agy` and `com.agy.dev`, and starts an Android `VIEW` activity via `/system/bin/am`.

## Verification
- Run: `bash modules/core/tests/run_all.sh`
