// Fast theme bootstrap. Runs before the app bundle so the first paint already
// uses the host-selected color scheme. Fixed: honor "light" instead of always
// forcing the dark class.
(function () {
  'use strict';

  var theme = 'system';
  try {
    var params = new URLSearchParams(window.location.search);
    theme = params.get('hostTheme') || window.__AG_HOST_THEME__ || 'system';
  } catch (e) {
    theme = window.__AG_HOST_THEME__ || 'system';
  }
  if (theme === 'system') {
    var isDark;
    if (typeof window !== 'undefined' && window.__AG_RESOLVED_THEME__) {
      isDark = (window.__AG_RESOLVED_THEME__ === 'dark');
    }
    if (isDark === undefined && typeof window !== 'undefined' && window.Android && typeof window.Android.getTheme === 'function') {
      try {
        var t = window.Android.getTheme();
        if (t === 'dark' || t === 'light') isDark = (t === 'dark');
      } catch (e) {}
    }
    if (isDark === undefined) {
      isDark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
    }
    theme = isDark ? 'dark' : 'light';
  } else {
    theme = theme === 'light' ? 'light' : 'dark';
  }

  document.documentElement.style.colorScheme = theme;
  document.documentElement.classList.add(theme);

  function buildRule(selector, varsObj) {
    if (!varsObj || typeof varsObj !== 'object') return '';
    var parts = [];
    var keys = Object.keys(varsObj);
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      var v = varsObj[k];
      if (/^--md-sys-color-[a-z0-9-]+$/.test(k) && typeof v === 'string' && /^#[0-9a-fA-F]{3,8}$/.test(v)) {
        parts.push(k + ':' + v);
      }
    }
    return parts.length ? (selector + '{' + parts.join(';') + '}') : '';
  }

  window.__agApplyM3Palette = function (paletteObj, useDynamic) {
    try {
      var doc = document;
      var styleId = 'agy-m3-dynamic-tokens';
      var existing = doc.getElementById ? doc.getElementById(styleId) : null;
      if (useDynamic === false || !paletteObj || !paletteObj.dynamic || !paletteObj.dark || !paletteObj.light) {
        if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
        return false;
      }
      var css = buildRule('html.agy-m3-expressive', paletteObj.dark)
        + buildRule('html.agy-m3-expressive.light', paletteObj.light);
      if (!css) {
        if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
        return false;
      }
      if (!existing && doc.createElement) {
        existing = doc.createElement('style');
        existing.id = styleId;
        (doc.head || doc.documentElement).appendChild(existing);
      }
      if (existing) existing.textContent = css;
      return true;
    } catch (_) {
      return false;
    }
  };

  try {
    var m3Enabled = false;
    var m3Stored = null;
    try {
      m3Stored = window.localStorage ? window.localStorage.getItem('ag_m3_expressive') : null;
    } catch (_) {}
    if (m3Stored === 'true' || m3Stored === '1') {
      m3Enabled = true;
    } else if (m3Stored === 'false' || m3Stored === '0') {
      m3Enabled = false;
    } else if (window.__AG_HOST_FLAGS__ && typeof window.__AG_HOST_FLAGS__.m3Expressive === 'boolean') {
      m3Enabled = window.__AG_HOST_FLAGS__.m3Expressive;
    } else if (window.Android && typeof window.Android.isM3Expressive === 'function') {
      try {
        m3Enabled = !!window.Android.isM3Expressive(String(window.__AG_NATIVE_BRIDGE_TOKEN__ || ''));
      } catch (_) {}
    }

    var dynEnabled = true;
    var dynStored = null;
    try {
      dynStored = window.localStorage ? window.localStorage.getItem('ag_m3_dynamic_color') : null;
    } catch (_) {}
    if (dynStored === 'false' || dynStored === '0') {
      dynEnabled = false;
    } else if (dynStored === 'true' || dynStored === '1') {
      dynEnabled = true;
    } else if (window.__AG_HOST_FLAGS__ && typeof window.__AG_HOST_FLAGS__.m3DynamicColor === 'boolean') {
      dynEnabled = window.__AG_HOST_FLAGS__.m3DynamicColor;
    }

    if (m3Enabled) {
      document.documentElement.classList.add('agy-m3-expressive');
      if (window.__AG_HOST_FLAGS__ && window.__AG_HOST_FLAGS__.m3Palette) {
        window.__agApplyM3Palette(window.__AG_HOST_FLAGS__.m3Palette, dynEnabled);
      }
    }
  } catch (_) {}
})();
