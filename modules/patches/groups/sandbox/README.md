# Sandbox Bypass Patch Group

## Overview
Binary patch module (`sandbox_bypass.py`) neutralizing `isSandboxEnabled` in AArch64 Go `language_server` binaries (`mov w0, #0; ret` -> `00008052c0035fd6`) because Linux bubblewrap (`bwrap`) sandboxing is blocked on Android kernels/SELinux.

## Interface
- `find_go_text_start(data: bytearray, text_off: int, text_size: int) -> int`: Dynamically locates Go `.text` start beyond any CRT prefix using pclntab/stack-check (`900b40f9`) sampling.
- `apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False)`: Resolves `isSandboxEnabled` via `pclntab_scanner` and patches/verifies fail-closed.

## Verification
- Run: `bash modules/patches/tests/run_all.sh`
