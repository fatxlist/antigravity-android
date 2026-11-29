# Swarm Pane Quick-Open Chip (`web/src/patches/swarm_pane_chip`)

## Overview
Adds a compact `Swarm` pill chip next to the Side Panel toggle (`mobile-toggle-aux-sidebar` / `toggle-aux-sidebar`) inside conversation views so users can open the Swarm Board sidecar (`SIDECAR_UI_ENTRYPOINT_AUX_PANE`) in one tap instead of stepping manually through the Side Panel `+` -> `Plugins` -> `Swarm` menu.

## API
- `window.__agSwarmPaneChip.openSwarmPane()`
- `window.__agSwarmPaneChip.isMounted()`
