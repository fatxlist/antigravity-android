/**
 * patches/theme_sync/public-api.js - expose probe and start immediately.
 */
window.__agThemeSync = {
  __installed: true,
  getTheme: resolveTheme,
  sync: notify,
  syncSurface: syncSurfaceColor,
  probe: function () {
    return {
      installed: state.installed,
      theme: resolveTheme(),
      last: state.last,
      notifications: state.notifications,
      hostTheme: initialHostTheme,
      hasAndroid: state.hasAndroid,
      observers: state.observer ? 1 : 0
    };
  }
};

window.__agOnSystemThemeChanged = function () {
  try {
    if (typeof window.__agIsM3Expressive === 'function' && window.__agIsM3Expressive()
        && typeof window.__agSetM3DynamicColor === 'function'
        && typeof window.__agIsM3DynamicColor === 'function') {
      window.__agSetM3DynamicColor(window.__agIsM3DynamicColor());
    }
  } catch (_) {}
  notify();
  syncSurfaceColor();
};

install();
