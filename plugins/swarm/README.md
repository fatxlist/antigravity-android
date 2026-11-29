# Swarm Plugin UI Overlay (`plugins/swarm`)

Provides Android WebView-friendly asset overrides for the built-in Antigravity Swarm Board sidecar (`$HOME/.gemini/antigravity-app/builtin/plugins/swarm`).

## Contents
- `plugin.json` & `assets/logo.svg`: Plugin metadata and vector icon.
- `sidecars/swarm_board/index.html`: Mobile viewport scaling, tap-highlight suppression, and deferred script ordering (`/preload.js` loaded after DOM containers).
- `sidecars/swarm_board/styles.css` & `hive.css`: Mobile dark/light token contrast fallbacks and responsive graph/board layout adjustments.
- `sidecars/swarm_board/app.js` & `hive.js`: Sidecar token propagation (`X-Sidecar-Token` + query fallback) and cached rasterized sprite frames to prevent Android WebView GPU tile ghosting on the Hive canvas.

## Installation
`modules/builder/05_stage_assets.py` bundles `plugins/` into `assets/plugins/`. On launch/update, `CoreInstaller.syncBuiltinPluginOverlays` non-destructively copies these overlay files over existing `builtin/plugins/swarm/` files without removing `main.mjs`, `sidecar.json`, or `package.json`. Requires `nodejs-lts` (seeded via `env/seed-packages.txt`).
