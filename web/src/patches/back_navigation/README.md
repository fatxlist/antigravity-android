# Step-by-Step Back Navigation Patch (`web/src/patches/back_navigation`)

## Overview
Exposes `window.__agHandleBack()` invoked by native `BackNavigator.handleAsync` to close/step back through the highest z-index open modal, bottom sheet, Settings drawer, sidebar, TanStack Router history (`__TSR_index > 0`), or breadcrumb before signaling `'exit'` on a clean Home screen (where native `BackNavigator` applies the 2-second double-back exit confirmation guard).
