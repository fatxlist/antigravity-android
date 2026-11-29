# `web/tools/`

Build-time utilities for the Antigravity WebView frontend. Excluded from the APK (`modules/builder/05_stage_assets.py` ignores `web/tools`).

## Contents

- `split_main.cjs`: Splits the upstream Closure-compiled `web/generated/main.js` (~13 MB) into `N` classic deferred scripts (`web/generated/main/main-00.js` .. `main-NN.js`) at top-level AST statement boundaries, preserving `'use strict'`, top-level `FunctionDeclaration` hoisting, and global `var` hoisting so each chunk fits Chromium/V8's per-entry disk code-cache limit and can be stream-compiled in parallel.
- `vendor/acorn.js` & `vendor/acorn.LICENSE`: Vendored `acorn` v8.14.1 (MIT) parser used by `split_main.cjs` for offline, zero-`npm` builds.

## Usage

```bash
node web/tools/split_main.cjs <input.js> <output_dir> <num_chunks>
```
