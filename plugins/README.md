# Bundled Plugins (`plugins`)

Staged by `modules/builder/05_stage_assets.py` into `assets/plugins/` inside the Android APK.

- `github/` ([./github/README.md](./github/README.md)): Non-destructively seeded into `$HOME/.gemini/config/plugins/github` by `OnboardingSeeder.seedPlugins`. Provides local GitHub PAT integration alongside `agy-plugin-env` / `agy-git-credential` and RFC 8628 Device Flow (`GitHubDeviceAuth`).
- `swarm/` ([./swarm/README.md](./swarm/README.md)): Overlaid non-destructively onto extracted `$HOME/.gemini/antigravity-app/builtin/plugins/swarm` by `CoreInstaller.syncBuiltinPluginOverlays` for mobile Swarm Board UI compatibility.
