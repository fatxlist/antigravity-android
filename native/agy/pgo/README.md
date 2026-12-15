# PGO Profile Workflow for `native/agy`

`modules/builder/04b_build_native.sh` automatically enables `-C profile-use=...` when:
- `AGY_PGO_PROFILE=/path/to/pgo.profdata` is set, or
- `native/agy/pgo.profdata` exists in the repository.

## Generating on Device (Pixel 10 / `aarch64-linux-android`)

```bash
bash native/agy/pgo/build_pgo.sh
bash modules/builder/04b_build_native.sh --target-cpu pixel10 --require-native
```

Ensure `llvm-profdata` matches the LLVM version used by `rustc` (`rustc -vV`).
