/**
 * patches/web_optimizations/bundle.js - Targeted Android WebView optimizations (PR #34):
 * 1. Base UI fast-path (`window.BASE_UI_ANIMATIONS_DISABLED = true`).
 * 2. Passive `scroll` listeners + block desktop overlay-scrollbar listeners.
 * 3. Targeted focus guard preventing startup / sheet-dismiss soft-keyboard popups.
 * 4. Targeted CSS optimizations for chat viewport, bottom sheets, menus, and GPUs.
 */
'use strict';

var global = window;
if (global.__AG_WEB_OPTIMIZATIONS__) return;
global.__AG_WEB_OPTIMIZATIONS__ = true;

function installVisibilityAwareIntervals() {
  if (global.__agPauseHiddenIntervals || typeof global.setInterval !== 'function') return;
  global.__agPauseHiddenIntervals = true;
  var origSetInterval = global.setInterval;
  global.setInterval = function (fn, ms) {
    if (typeof fn !== 'function') return origSetInterval.apply(global, arguments);
    var extra = Array.prototype.slice.call(arguments, 2);
    return origSetInterval(function () {
      var d = global.document;
      if (d && d.hidden) return;
      try {
        return fn.apply(this, extra.length ? extra : arguments);
      } catch (err) {
        if (typeof global.setTimeout === 'function') {
          global.setTimeout(function () { throw err; }, 0);
        }
      }
    }, ms);
  };
}
installVisibilityAwareIntervals();

global.BASE_UI_ANIMATIONS_DISABLED = true;

var doc = global.document;
if (!doc) return;

function isCompactLayoutEnabled() {
  if (global.__AG_COMPACT_LAYOUT__ === false) return false;
  try {
    var stored = global.localStorage && global.localStorage.getItem('ag_compact_layout');
    if (stored === 'false' || stored === '0') return false;
  } catch (e) { /* ignore */ }
  return true;
}

function applyCompactLayoutAttr(enabled) {
  try {
    if (!doc.documentElement) return;
    if (enabled) {
      doc.documentElement.setAttribute('data-ag-compact', '1');
    } else {
      doc.documentElement.removeAttribute('data-ag-compact');
    }
  } catch (e) { /* ignore */ }
}

applyCompactLayoutAttr(isCompactLayoutEnabled());

global.__agIsCompactLayout = isCompactLayoutEnabled;
global.__agSetCompactLayout = function (enabled) {
  var on = !!enabled;
  try {
    if (global.localStorage) {
      global.localStorage.setItem('ag_compact_layout', on ? '1' : '0');
    }
  } catch (e) { /* ignore */ }
  global.__AG_COMPACT_LAYOUT__ = on;
  applyCompactLayoutAttr(on);
  return on;
};

var imeAnimating = false;
var imeFailsafeTimer = 0;
var pendingWindowResize = false;
var pendingResizeObservers = typeof Map === 'function' ? new Map() : null;
var wrappedResizeListeners = typeof WeakMap === 'function' ? new WeakMap() : null;
var origResizeObserver = null;
var imeScrollObserver = null;
var imeScrollTargets = null;

var SCROLLBAR_DOC_EVENTS = {
  pointerdown: true,
  pointerover: true,
  pointerup: true,
  pointercancel: true,
  contextmenu: true,
  dragstart: true,
  keydown: true,
  wheel: true,
  touchstart: true,
  touchmove: true,
  scroll: true
};

function isViewportResizeTarget(win, target) {
  return target === win || (win.visualViewport && target === win.visualViewport);
}

function flushDeferredResizes(win) {
  if (pendingWindowResize) {
    pendingWindowResize = false;
    try {
      var ev;
      if (typeof win.Event === 'function') {
        ev = new win.Event('resize');
      } else if (doc && typeof doc.createEvent === 'function') {
        ev = doc.createEvent('Event');
        ev.initEvent('resize', false, false);
      }
      if (ev && typeof win.dispatchEvent === 'function') {
        win.dispatchEvent(ev);
      }
      if (ev && win.visualViewport && typeof win.visualViewport.dispatchEvent === 'function') {
        win.visualViewport.dispatchEvent(ev);
      }
    } catch (_) {}
  }
  if (pendingResizeObservers && pendingResizeObservers.size > 0) {
    var batch = [];
    pendingResizeObservers.forEach(function (item) {
      batch.push(item);
    });
    pendingResizeObservers.clear();
    for (var i = 0; i < batch.length; i++) {
      var entry = batch[i];
      try {
        entry.cb.call(entry.observer, entry.entries, entry.observer);
      } catch (_) {}
    }
  }
}

function stopImeScrollAnchor() {
  if (imeScrollObserver) {
    try { imeScrollObserver.disconnect(); } catch (_) {}
    imeScrollObserver = null;
  }
  imeScrollTargets = null;
}

function syncImeScrollAnchor() {
  if (!imeScrollTargets || imeScrollTargets.length === 0) return;
  for (var i = 0; i < imeScrollTargets.length; i++) {
    var rec = imeScrollTargets[i];
    var el = rec.el;
    if (!el || !el.isConnected) continue;
    var h = el.clientHeight || 0;
    if (h <= 0 || h === rec.lastHeight) continue;
    var prevH = rec.lastHeight;
    rec.lastHeight = h;
    var maxScroll = Math.max(0, (el.scrollHeight || 0) - h);
    if (rec.pinnedBottom) {
      el.scrollTop = maxScroll;
    } else {
      var delta = prevH - h;
      var nextTop = Math.max(0, Math.min(maxScroll, (el.scrollTop || 0) + delta));
      el.scrollTop = nextTop;
    }
  }
}

function startImeScrollAnchor() {
  stopImeScrollAnchor();
  try {
    if (!doc || typeof doc.querySelectorAll !== 'function') return;
    var viewports = doc.querySelectorAll('[data-testid="autoscroll-viewport"]');
    if (!viewports || viewports.length === 0) return;
    var records = [];
    for (var i = 0; i < viewports.length; i++) {
      var el = viewports[i];
      if (!el || !el.isConnected) continue;
      var h = el.clientHeight || 0;
      if (h <= 0) continue;
      var maxScroll = Math.max(0, (el.scrollHeight || 0) - h);
      var distFromBottom = maxScroll - (el.scrollTop || 0);
      records.push({ el: el, lastHeight: h, pinnedBottom: distFromBottom <= 72 });
    }
    if (records.length === 0) return;
    imeScrollTargets = records;
    var RO = origResizeObserver || global.ResizeObserver;
    if (typeof RO === 'function') {
      imeScrollObserver = new RO(syncImeScrollAnchor);
      for (var j = 0; j < records.length; j++) {
        imeScrollObserver.observe(records[j].el);
      }
    }
  } catch (_) {
    stopImeScrollAnchor();
  }
}

function setImeAnimatingClass(active) {
  try {
    var root = doc && doc.documentElement;
    if (root && root.classList) {
      root.classList.toggle('agy-ime-animating', !!active);
    }
  } catch (_) {}
}

global.__agIsImeAnimating = function () {
  return !!imeAnimating;
};

global.__agSetImeAnimating = function (active) {
  var next = !!active;
  if (imeFailsafeTimer) {
    clearTimeout(imeFailsafeTimer);
    imeFailsafeTimer = 0;
  }
  if (next) {
    if (!imeAnimating || !imeScrollTargets) {
      startImeScrollAnchor();
    }
    imeAnimating = true;
    setImeAnimatingClass(true);
    if (typeof setTimeout === 'function') {
      imeFailsafeTimer = setTimeout(function () {
        imeFailsafeTimer = 0;
        if (imeAnimating) {
          syncImeScrollAnchor();
          stopImeScrollAnchor();
          setImeAnimatingClass(false);
          imeAnimating = false;
          flushDeferredResizes(global);
        }
      }, 1200);
    }
    return;
  }
  syncImeScrollAnchor();
  stopImeScrollAnchor();
  setImeAnimatingClass(false);
  imeAnimating = false;
  flushDeferredResizes(global);
};

function wrapResizeListener(origListener) {
  var wrapped = wrappedResizeListeners.get(origListener);
  if (!wrapped) {
    wrapped = function () {
      if (imeAnimating) {
        pendingWindowResize = true;
        return;
      }
      return origListener.apply(this, arguments);
    };
    wrappedResizeListeners.set(origListener, wrapped);
  }
  return wrapped;
}

function installEventOptimizations(win, documentRef) {
  try {
    var proto = win.EventTarget && win.EventTarget.prototype;
    if (!proto || proto.__agPassivePatched) return;
    var origAdd = proto.addEventListener;
    var origRemove = proto.removeEventListener;
    if (typeof origAdd !== 'function') return;

    var scrollbarListenerCache = typeof WeakMap === 'function' ? new WeakMap() : null;

    function isBlockedScrollbarDocListener(type, listener) {
      var cacheKey = scrollbarListenerCache ? scrollbarListenerCache.get(listener) : undefined;
      if (cacheKey !== undefined) {
        return cacheKey === 'all' || cacheKey === type;
      }
      var classification = 'keep';
      try {
        var fnStr = Function.prototype.toString.call(listener);
        if (fnStr.indexOf('case "dragstart":') !== -1 && fnStr.indexOf('deltaX') !== -1) {
          classification = 'all';
        } else if (fnStr.indexOf('.md-table-scroll') !== -1) {
          classification = 'scroll';
        }
      } catch (_) {}
      if (scrollbarListenerCache) {
        scrollbarListenerCache.set(listener, classification);
      }
      return classification === 'all' || classification === type;
    }

    proto.addEventListener = function (type, listener, options) {
      if (listener && typeof listener === 'function') {
        if (this === documentRef && SCROLLBAR_DOC_EVENTS[type]) {
          if (isBlockedScrollbarDocListener(type, listener)) {
            return;
          }
        }
        if (type === 'wheel' && this && this.getAttribute &&
            this.getAttribute('data-testid') === 'overlay-scrollbar') {
          return;
        }
        if (type === 'resize' && wrappedResizeListeners && isViewportResizeTarget(win, this)) {
          listener = wrapResizeListener(listener);
        }
      }

      if (type === 'scroll') {
        if (options === undefined || typeof options === 'boolean') {
          options = { capture: !!options, passive: true };
        } else if (typeof options === 'object' && options !== null && options.passive === undefined) {
          options = {
            capture: !!options.capture,
            once: !!options.once,
            passive: true,
            signal: options.signal
          };
        }
      }
      return origAdd.call(this, type, listener, options);
    };

    if (typeof origRemove === 'function') {
      proto.removeEventListener = function (type, listener, options) {
        if (type === 'resize' && listener && wrappedResizeListeners && isViewportResizeTarget(win, this)) {
          var wrapped = wrappedResizeListeners.get(listener);
          if (wrapped) {
            return origRemove.call(this, type, wrapped, options);
          }
        }
        return origRemove.call(this, type, listener, options);
      };
    }

    proto.__agPassivePatched = true;
  } catch (e) {}
}

function installResizeObserverGate(win) {
  try {
    var OrigRO = win.ResizeObserver;
    if (!OrigRO || OrigRO.__agGated) return;
    origResizeObserver = OrigRO;

    var WrappedRO = function (cb) {
      var roInstance;
      var wrappedCb = function (entries, observer) {
        var obs = observer || roInstance;
        if (imeAnimating && pendingResizeObservers) {
          pendingResizeObservers.set(obs, { cb: cb, entries: entries, observer: obs });
          return;
        }
        return cb.call(this, entries, obs);
      };
      roInstance = new OrigRO(wrappedCb);
      var origDisconnect = roInstance.disconnect;
      if (typeof origDisconnect === 'function') {
        roInstance.disconnect = function () {
          if (pendingResizeObservers) {
            pendingResizeObservers.delete(roInstance);
          }
          return origDisconnect.apply(this, arguments);
        };
      }
      return roInstance;
    };
    WrappedRO.prototype = OrigRO.prototype;
    WrappedRO.__agGated = true;
    win.ResizeObserver = WrappedRO;
  } catch (e) {}
}

function installFocusGuard(win, documentRef) {
  try {
    var htmlProto = win.HTMLElement && win.HTMLElement.prototype;
    if (!htmlProto || htmlProto.__agFocusGuarded) return;
    var origFocus = htmlProto.focus;
    if (typeof origFocus !== 'function') return;

    var hasAnyUserTap = false;
    var lastPopupTapTime = 0;
    var lastPopupElement = null;
    var suppressComposerUntil = 0;

    win.__agSuppressComposerFocus = function (ms) {
      var dur = Number(ms) > 0 ? Number(ms) : 900;
      suppressComposerUntil = Math.max(suppressComposerUntil, Date.now() + dur);
    };

    var POPUP_SELECTOR =
      '[data-testid="model-selector-trigger"],' +
      '[data-testid="model-selector-panel"],' +
      '[data-testid="model-selector-item"],' +
      '[data-testid="model-selector-effort-group"],' +
      '[data-testid="model-selector-effort-option"],' +
      '[data-testid="bottom-sheet"],' +
      '[data-testid="bottom-sheet-backdrop"],' +
      '[data-testid="sidebar-toggle"],' +
      '[data-testid="sidebar-popover-backdrop"],' +
      '[data-testid*="permission"],' +
      '[data-testid*="confirm"],' +
      '[data-testid*="approval"],' +
      '[data-testid*="command-status"],' +
      '[role="navigation"], [role="menu"], [role="menuitem"],' +
      '[role="menuitemradio"], [role="menuitemcheckbox"],' +
      '[role="listbox"], [role="option"], [role="dialog"], [role="alertdialog"]';

    var INPUT_SELECTOR = '[data-lexical-editor="true"], [contenteditable="true"], textarea, input';

    var lastTapTarget = null;
    var lastTapAt = 0;
    var recordTap = function (ev) {
      if (ev && ev.target && !ev.__agTouchSynthetic) {
        var now = Date.now();
        var tgt = ev.target;
        if (tgt === lastTapTarget && (now - lastTapAt) < 40) return;
        lastTapTarget = tgt;
        lastTapAt = now;
        hasAnyUserTap = true;
        var el = tgt.closest ? tgt : tgt.parentElement;
        if (el && el.closest && el.closest(INPUT_SELECTOR)) {
          suppressComposerUntil = 0;
        } else if (el && el.closest) {
          var popup = el.closest(POPUP_SELECTOR);
          if (popup) {
            lastPopupTapTime = now;
            lastPopupElement = popup;
            return;
          }
        }
        lastPopupTapTime = 0;
        lastPopupElement = null;
      }
    };
    documentRef.addEventListener('pointerdown', recordTap, { capture: true, passive: true });
    documentRef.addEventListener('touchstart', recordTap, { capture: true, passive: true });

    htmlProto.focus = function (options) {
      try {
        var isEditor =
          this.isContentEditable ||
          (this.getAttribute && (
            this.getAttribute('contenteditable') === 'true' ||
            this.hasAttribute('data-lexical-editor')
          )) ||
          (String(this.tagName || '').toUpperCase() === 'TEXTAREA' &&
            this.closest &&
            Boolean(this.closest('[data-agent-composer-root], [data-testid="agent-input-box"]')));

        if (isEditor) {
          if (!hasAnyUserTap) {
            return;
          }
          if (suppressComposerUntil && Date.now() < suppressComposerUntil) {
            return;
          }
          if (lastPopupTapTime && (Date.now() - lastPopupTapTime) < 700) {
            var samePopupDialog = lastPopupElement && lastPopupElement.contains && lastPopupElement.contains(this);
            if (!samePopupDialog) {
              return;
            }
          }

          if (!options || typeof options !== 'object') {
            options = { preventScroll: true };
          } else if (options.preventScroll === undefined) {
            options = { preventScroll: true, focusVisible: options.focusVisible };
          }
        }
      } catch (_) {}
      return origFocus.call(this, options);
    };
    htmlProto.__agFocusGuarded = true;
  } catch (e) {}
}

function installStyles(documentRef) {
  try {
    var existing = documentRef.querySelectorAll(
      'style[data-agy="web-optimizations"], style[data-agy="gpu-acceleration"]'
    );
    for (var i = 0; i < existing.length; i++) {
      if (existing[i].parentNode) existing[i].parentNode.removeChild(existing[i]);
    }

    function applyReduceAnimations(enabled) {
      try {
        var root = documentRef.documentElement;
        if (!root || !root.classList) return;
        if (enabled) root.classList.add('no-animations');
        else root.classList.remove('no-animations');
      } catch (_) {}
    }

    var reduceEnabled = true;
    try {
      reduceEnabled = !(global.localStorage && global.localStorage.getItem('ag_reduce_animations') === 'false');
    } catch (_) {}
    applyReduceAnimations(reduceEnabled);
    global.__agSetReduceAnimations = function (enabled) {
      applyReduceAnimations(!!enabled);
    };

    function applyOledBlack(enabled) {
      try {
        var root = documentRef.documentElement;
        if (!root || !root.classList) return;
        if (enabled) root.classList.add('agy-oled-black');
        else root.classList.remove('agy-oled-black');
      } catch (_) {}
    }

    var oledEnabled = false;
    try {
      var oledPref = global.localStorage ? global.localStorage.getItem('ag_oled_black') : null;
      if (oledPref === 'true') {
        oledEnabled = true;
      } else if (oledPref === 'false') {
        oledEnabled = false;
      } else if (global.__AG_HOST_FLAGS__ && typeof global.__AG_HOST_FLAGS__.oledBlack === 'boolean') {
        oledEnabled = global.__AG_HOST_FLAGS__.oledBlack;
      } else if (global.Android && global.__AG_NATIVE_BRIDGE_TOKEN__
          && typeof global.Android.isOledBlack === 'function'
          && global.Android.isOledBlack(String(global.__AG_NATIVE_BRIDGE_TOKEN__)) === true) {
        oledEnabled = true;
      }
    } catch (_) {}
    applyOledBlack(oledEnabled);
    global.__agSetOledBlack = function (enabled) {
      applyOledBlack(!!enabled);
      if (global.__agThemeSync && typeof global.__agThemeSync.syncSurface === 'function') {
        global.__agThemeSync.syncSurface();
      }
    };

    function isM3ExpressiveEnabled() {
      try {
        var stored = global.localStorage ? global.localStorage.getItem('ag_m3_expressive') : null;
        if (stored === 'true' || stored === '1') return true;
        if (stored === 'false' || stored === '0') return false;
        if (global.__AG_HOST_FLAGS__ && typeof global.__AG_HOST_FLAGS__.m3Expressive === 'boolean') {
          return global.__AG_HOST_FLAGS__.m3Expressive;
        }
        if (global.Android && global.__AG_NATIVE_BRIDGE_TOKEN__
            && typeof global.Android.isM3Expressive === 'function') {
          return !!global.Android.isM3Expressive(String(global.__AG_NATIVE_BRIDGE_TOKEN__));
        }
      } catch (_) {}
      return false;
    }

    function isM3DynamicColorEnabled() {
      try {
        var stored = global.localStorage ? global.localStorage.getItem('ag_m3_dynamic_color') : null;
        if (stored === 'false' || stored === '0') return false;
        if (stored === 'true' || stored === '1') return true;
        if (global.__AG_HOST_FLAGS__ && typeof global.__AG_HOST_FLAGS__.m3DynamicColor === 'boolean') {
          return global.__AG_HOST_FLAGS__.m3DynamicColor;
        }
        if (global.Android && global.__AG_NATIVE_BRIDGE_TOKEN__
            && typeof global.Android.isM3DynamicColor === 'function') {
          return global.Android.isM3DynamicColor(String(global.__AG_NATIVE_BRIDGE_TOKEN__)) !== false;
        }
      } catch (_) {}
      return true;
    }

    function refreshDynamicPalette(dynOn) {
      try {
        if (typeof global.__agApplyM3Palette !== 'function') return;
        if (!dynOn) {
          global.__agApplyM3Palette(null, false);
          return;
        }
        var pal = (global.__AG_HOST_FLAGS__ && global.__AG_HOST_FLAGS__.m3Palette) || null;
        if (global.Android && global.__AG_NATIVE_BRIDGE_TOKEN__
            && typeof global.Android.getM3PaletteJson === 'function') {
          var raw = global.Android.getM3PaletteJson(String(global.__AG_NATIVE_BRIDGE_TOKEN__));
          if (raw && raw !== '{}') {
            pal = JSON.parse(raw);
            if (global.__AG_HOST_FLAGS__) global.__AG_HOST_FLAGS__.m3Palette = pal;
          }
        }
        if (pal) global.__agApplyM3Palette(pal, true);
      } catch (_) {}
    }

    function applyM3Expressive(enabled) {
      try {
        var root = documentRef.documentElement;
        if (!root || !root.classList) return;
        root.classList.toggle('agy-m3-expressive', !!enabled);
        if (enabled) {
          refreshDynamicPalette(isM3DynamicColorEnabled());
        } else if (typeof global.__agApplyM3Palette === 'function') {
          global.__agApplyM3Palette(null, false);
        }
      } catch (_) {}
    }

    applyM3Expressive(isM3ExpressiveEnabled());
    global.__agIsM3Expressive = isM3ExpressiveEnabled;
    global.__agSetM3Expressive = function (enabled) {
      var on = !!enabled;
      try {
        if (global.localStorage) global.localStorage.setItem('ag_m3_expressive', on ? 'true' : 'false');
      } catch (_) {}
      if (global.__AG_HOST_FLAGS__) global.__AG_HOST_FLAGS__.m3Expressive = on;
      applyM3Expressive(on);
      if (global.__agThemeSync) {
        if (typeof global.__agThemeSync.sync === 'function') global.__agThemeSync.sync();
        if (typeof global.__agThemeSync.syncSurface === 'function') global.__agThemeSync.syncSurface();
      }
      return on;
    };
    global.__agIsM3DynamicColor = isM3DynamicColorEnabled;
    global.__agSetM3DynamicColor = function (enabled) {
      var on = !!enabled;
      try {
        if (global.localStorage) global.localStorage.setItem('ag_m3_dynamic_color', on ? 'true' : 'false');
      } catch (_) {}
      if (global.__AG_HOST_FLAGS__) global.__AG_HOST_FLAGS__.m3DynamicColor = on;
      if (isM3ExpressiveEnabled()) {
        refreshDynamicPalette(on);
      }
      if (global.__agThemeSync && typeof global.__agThemeSync.syncSurface === 'function') {
        global.__agThemeSync.syncSurface();
      }
      return on;
    };

    var style = documentRef.createElement('style');
    style.setAttribute('data-agy', 'web-optimizations');
    style.textContent = [
      ':root {',
      '  --agy-safe-top: max(env(safe-area-inset-top, 0px), var(--agy-inset-top, 0px));',
      '  --agy-safe-bottom: max(env(safe-area-inset-bottom, 0px), var(--agy-inset-bottom, 0px));',
      '  --agy-safe-left: max(env(safe-area-inset-left, 0px), var(--agy-inset-left, 0px));',
      '  --agy-safe-right: max(env(safe-area-inset-right, 0px), var(--agy-inset-right, 0px));',
      '}',
      'html.agy-extra-keys { --agy-safe-bottom: 0px; }',
      'html.agy-ime-animating [data-testid="mobile-layout"],',
      'html.agy-ime-animating [data-main-content-body],',
      'html.agy-ime-animating [data-testid="agent-input-box"],',
      'html.agy-ime-animating [data-testid="bottom-sheet"] {',
      '  transition: none !important;',
      '}',
      '[data-testid="mobile-layout"] [style*="calc(48px + env(safe-area-inset-top))"] {',
      '  height: calc(48px + var(--agy-safe-top)) !important;',
      '  padding-top: var(--agy-safe-top) !important;',
      '}',
      '[style*="calc(100% - 48px - env(safe-area-inset-top"] {',
      '  height: calc(100% - 48px - var(--agy-safe-top)) !important;',
      '}',
      '[data-testid="mobile-layout"] {',
      '  padding-left: var(--agy-safe-left);',
      '  padding-right: var(--agy-safe-right);',
      '}',
      '[data-testid="mobile-layout"].agy-no-composer {',
      '  padding-bottom: var(--agy-safe-bottom);',
      '}',
      '[data-testid="mobile-layout"] [data-testid="agent-input-box"],',
      '[data-testid="bottom-sheet"] {',
      '  padding-bottom: var(--agy-safe-bottom) !important;',
      '}',
      '.agy-shell {',
      '  padding-top: var(--agy-safe-top) !important;',
      '  padding-left: var(--agy-safe-left);',
      '  padding-right: var(--agy-safe-right);',
      '  padding-bottom: var(--agy-safe-bottom);',
      '}',
      '.settings-modal-container.rounded-none, .onboarding-shell {',
      '  padding-top: var(--agy-safe-top);',
      '  padding-bottom: var(--agy-safe-bottom);',
      '  padding-left: var(--agy-safe-left);',
      '  padding-right: var(--agy-safe-right);',
      '}',
      '.settings-modal-backdrop:not(.p-0) {',
      '  padding: max(16px, var(--agy-safe-top)) max(16px, var(--agy-safe-right)) max(16px, var(--agy-safe-bottom)) max(16px, var(--agy-safe-left)) !important;',
      '}',
      '@media (orientation: landscape) and (max-height: 540px) {',
      '  .agy-shell {',
      '    padding-top: min(var(--agy-safe-top), 24px) !important;',
      '    padding-bottom: min(var(--agy-safe-bottom), 14px) !important;',
      '  }',
      '  .agy-inset-shell {',
      '    --card-gap: 4px;',
      '    --card-radius: 10px;',
      '    --titlebar-row-height: 36px;',
      '    --sash-line-top: 36px;',
      '  }',
      '  .agy-shell [data-main-content-header] {',
      '    height: 36px !important;',
      '    min-height: 36px !important;',
      '    padding-top: 0 !important;',
      '  }',
      '  [data-testid="conversation-view"] .pb-4:has([data-testid="agent-input-box"]) {',
      '    padding-bottom: 4px !important;',
      '  }',
      '  .agy-shell .surface-composer {',
      '    border-radius: 14px !important;',
      '  }',
      '  .agy-shell .surface-composer > .surface-composer-card {',
      '    padding: 2px 6px !important;',
      '    border-radius: 13px !important;',
      '  }',
      '  .agy-shell [data-agent-composer-root] textarea,',
      '  .agy-shell [data-agent-composer-root] [contenteditable="true"],',
      '  .agy-shell [data-testid="agent-input-box"] textarea,',
      '  .agy-shell [data-testid="agent-input-box"] [contenteditable="true"] {',
      '    max-height: 22vh !important;',
      '    min-height: 28px !important;',
      '    padding-top: 4px !important;',
      '    padding-bottom: 4px !important;',
      '  }',
      '  .agy-shell .home-greeting-mark {',
      '    display: none !important;',
      '  }',
      '  .agy-shell .home-greeting-title {',
      '    margin-top: 0 !important;',
      '    margin-bottom: 6px !important;',
      '    font-size: 1.15rem !important;',
      '    line-height: 1.25 !important;',
      '  }',
      '  .agy-shell [data-testid="new-conversation-button"] {',
      '    min-height: 32px !important;',
      '    padding-top: 4px !important;',
      '    padding-bottom: 4px !important;',
      '  }',
      '  .agy-shell .agy-sidebar-row {',
      '    min-height: 30px !important;',
      '    padding-top: 3px !important;',
      '    padding-bottom: 3px !important;',
      '  }',
      '  .settings-modal-backdrop:not(.p-0) {',
      '    padding: max(4px, min(var(--agy-safe-top), 24px)) max(6px, var(--agy-safe-right)) max(4px, min(var(--agy-safe-bottom), 14px)) max(6px, var(--agy-safe-left)) !important;',
      '  }',
      '  .settings-modal-container:not(.rounded-none),',
      '  html.agy-m3-expressive .settings-modal-container:not(.rounded-none) {',
      '    max-width: 100% !important;',
      '    max-height: 100% !important;',
      '    border-radius: 14px !important;',
      '    padding: 0 !important;',
      '  }',
      '  .settings-modal-container > button.absolute.z-30 {',
      '    top: 6px !important;',
      '    right: 6px !important;',
      '    background-color: var(--background) !important;',
      '    border-radius: 9999px !important;',
      '  }',
      '  .settings-modal-container [data-testid="settings-main-scroller"] > div {',
      '    padding-right: 44px !important;',
      '    box-sizing: border-box !important;',
      '  }',
      '}',
      '*, *::before, *::after { -webkit-tap-highlight-color: transparent; }',
      'button, a, [role="button"], [role="menuitem"], [role="menuitemradio"], [role="option"], [role="tab"], input, select, textarea {',
      '  touch-action: manipulation;',
      '}',
      '[data-testid="autoscroll-viewport"], [data-testid="conversation-view"], [data-step-list] {',
      '  -webkit-overflow-scrolling: touch;',
      '  overscroll-behavior-y: contain;',
      '  touch-action: pan-y pinch-zoom;',
      '  scroll-behavior: auto !important;',
      '  overflow-anchor: auto;',
      '}',
      '.jetski-scrollable-element {',
      '  -webkit-overflow-scrolling: touch;',
      '  touch-action: pan-x pan-y;',
      '  scroll-behavior: auto !important;',
      '}',
      '[role="listbox"], [role="menu"], [data-testid="model-selector-panel"] .overflow-y-auto {',
      '  -webkit-overflow-scrolling: touch;',
      '  touch-action: pan-y;',
      '}',
      '[data-testid="overlay-scrollbar"], [data-testid="overlay-scrollbar-thumb"] {',
      '  display: none !important;',
      '  opacity: 0 !important;',
      '  pointer-events: none !important;',
      '  animation: none !important;',
      '  transition: none !important;',
      '}',
      'html.overlay-scrollbars [data-testid="autoscroll-viewport"], html.overlay-scrollbars .jetski-scrollable-element {',
      '  scrollbar-width: thin;',
      '}',
      '[data-testid="autoscroll-viewport"] [role="article"][aria-label="User message"]::after {',
      '  display: none !important;',
      '  content: none !important;',
      '  background: none !important;',
      '}',
      '[data-turn-content], [data-testid="agent-response"], [data-testid="user-message"] {',
      '  contain: layout style;',
      '}',
      '[data-testid="autoscroll-viewport"] > div > .scroll-mt-4,',
      '.artifact-viewer, .artifact-card {',
      '  contain: style;',
      '}',
      'pre, .code-block, .md-table-scroll {',
      '  contain: layout paint style;',
      '  overscroll-behavior-x: contain;',
      '}',
      '[data-agy-turn="final"] {',
      '  content-visibility: auto;',
      '  contain-intrinsic-size: auto var(--agy-turn-h, 220px);',
      '}',
      '.transition-\\[height\\], .transition-\\[width\\],',
      '[style*="transition: width 500ms"], [style*="transition: padding-left 500ms"], [style*="transition: padding-right 500ms"] {',
      '  transition: none !important;',
      '}',
      '.aux-drawer-backdrop, [data-testid="bottom-sheet-backdrop"] {',
      '  transition: none !important;',
      '  animation: none !important;',
      '}',
      '.aux-drawer-popup, [data-testid="bottom-sheet"] {',
      '  transition: none !important;',
      '  animation: none !important;',
      '  box-shadow: 0 -2px 10px rgba(0, 0, 0, 0.22) !important;',
      '  contain: layout paint style;',
      '}',
      '.animate-slideIn, .animate-overview-panel {',
      '  transition: none !important;',
      '  transition-duration: 0ms !important;',
      '  animation: none !important;',
      '  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.25) !important;',
      '}',
      '.aux-drawer-popup[data-starting-style], .aux-drawer-backdrop[data-starting-style],',
      '.animate-slideIn[data-starting-style], .animate-overview-panel[data-starting-style] {',
      '  opacity: 1 !important;',
      '  transform: none !important;',
      '}',
      '.aux-drawer-popup[data-ending-style], .aux-drawer-backdrop[data-ending-style],',
      '.animate-slideIn[data-ending-style], .animate-overview-panel[data-ending-style] {',
      '  opacity: 0 !important;',
      '  pointer-events: none !important;',
      '  transition: none !important;',
      '}',
      '[data-testid="sidebar-popover-backdrop"] {',
      '  transition: none !important;',
      '}',
      'div[role="dialog"][aria-modal="true"]:not([aria-label="Settings"]) {',
      '  transition: none !important;',
      '  box-shadow: none !important;',
      '}',
      '.animate-in.slide-in-from-left {',
      '  animation-duration: 0ms !important;',
      '}',
      '[data-testid="autoscroll-viewport"],',
      '[role="navigation"] [style*="mask-image"],',
      '[role="dialog"] [style*="mask-image"],',
      '[role="menu"] [style*="mask-image"],',
      '[role="listbox"] [style*="mask-image"],',
      '[data-testid="model-selector-panel"] [style*="mask-image"],',
      '[data-testid="bottom-sheet"] [style*="mask-image"] {',
      '  -webkit-mask-image: none !important;',
      '  mask-image: none !important;',
      '}',
      '.backdrop-blur-sm, .backdrop-blur, .backdrop-blur-md, .backdrop-blur-lg, [class*="backdrop-blur"],',
      '[style*="backdrop-filter"], [style*="backdropFilter"],',
      '.surface-glass, .agy-fastpick.surface-glass, .quick-input-widget.surface-glass,',
      '.surface-composer > .surface-composer-card, .home-greeting-title.home-greeting-frosted {',
      '  -webkit-backdrop-filter: none !important;',
      '  backdrop-filter: none !important;',
      '}',
      '.agy-user-bubble, .surface-composer, .agy-floating-composer-pill {',
      '  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.35) !important;',
      '  transition-property: border-color, opacity !important;',
      '}',
      'html.no-animations .onboarding-shell, html.no-animations .onboarding-shell * {',
      '  animation: none !important;',
      '  filter: none !important;',
      '}',
      'html.agy-hidden *, html.agy-hidden *::before, html.agy-hidden *::after {',
      '  animation-play-state: paused !important;',
      '}',
      'code[class*="language-"], pre[class*="language-"] {',
      '  text-shadow: none !important;',
      '}',
      '[data-testid="input-attachment"] img[alt*="video" i],',
      '[data-testid="input-attachment-open"][aria-label*="video" i] img,',
      'img[src^="data:video/"], img[data-agy-broken-video="true"] {',
      '  display: none !important;',
      '}',
      '.agy-video-badge {',
      '  display: inline-flex; align-items: center; gap: 4px;',
      '  padding: 3px 8px; border-radius: 6px;',
      '  background: rgba(56, 189, 248, 0.14); border: 1px solid rgba(56, 189, 248, 0.35);',
      '  color: #38bdf8; font-size: 11px; font-weight: 600; line-height: 1.2;',
      '  user-select: none;',
      '}',
      'section[aria-label="Accounts"], [data-testid="mcp-server-row"] {',
      '  min-width: 0;',
      '}',
      'section[aria-label="Accounts"] ul[aria-label="Signed-in accounts"] > li {',
      '  display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-width: 0;',
      '}',
      '@media (max-width: 640px) {',
      '  section[aria-label="Accounts"] .flex,',
      '  [data-testid="mcp-server-row"] > .flex {',
      '    flex-wrap: wrap;',
      '    gap: 6px;',
      '    min-width: 0;',
      '  }',
      '  section[aria-label="Accounts"] button,',
      '  [data-testid="mcp-server-row"] button {',
      '    max-width: 100%;',
      '  }',
      '  [data-testid="plugin-detail"] > div > div,',
      '  [data-testid="bundle-detail"] > div > div {',
      '    padding-left: 14px !important; padding-right: 14px !important; padding-top: 14px !important;',
      '  }',
      '  [data-testid="plugin-detail"] > div > div > div,',
      '  [data-testid="bundle-detail"] > div > div > div {',
      '    padding-left: 0 !important; padding-right: 0 !important;',
      '  }',
      '  section[aria-label="Accounts"] div.flex.items-center:has(> input) {',
      '    width: 100% !important; flex-wrap: wrap !important;',
      '  }',
      '  section[aria-label="Accounts"] div.flex.items-center:has(> input) > input {',
      '    flex: 1 1 140px !important; width: auto !important; min-width: 0 !important; height: 32px !important;',
      '  }',
      '  section[aria-label="Accounts"] p.truncate {',
      '    white-space: normal !important; overflow-wrap: anywhere !important;',
      '  }',
      '  [data-testid="plugin-detail"] div.rounded-md.border.flex.items-center.justify-between,',
      '  [data-testid="bundle-detail"] div.rounded-md.border.flex.items-center.justify-between,',
      '  [data-testid="mcp-server-browser-sign-in"] {',
      '    flex-wrap: wrap !important; gap: 8px !important;',
      '  }',
      '  [data-testid="plugin-detail"] div.rounded-md.border.flex.items-center.justify-between > div,',
      '  [data-testid="bundle-detail"] div.rounded-md.border.flex.items-center.justify-between > div {',
      '    flex: 1 1 200px !important; min-width: min(100%, 200px) !important;',
      '  }',
      '  [data-testid="mcp-server-browser-sign-in"] > span {',
      '    flex: 1 1 100% !important;',
      '  }',
      '  [data-testid="plugin-detail"] div.flex.items-center:has(> h1),',
      '  [data-testid="bundle-detail"] div.flex.items-center:has(> h1) {',
      '    flex-wrap: wrap !important; row-gap: 4px !important;',
      '  }',
      '  [data-testid="plugin-detail"] div.flex.items-center > h1,',
      '  [data-testid="bundle-detail"] div.flex.items-center > h1 {',
      '    white-space: normal !important; overflow-wrap: anywhere !important;',
      '  }',
      '  [role="tablist"][aria-label="Plugin details"] {',
      '    flex-wrap: nowrap !important; overflow-x: auto !important; -webkit-overflow-scrolling: touch;',
      '    scrollbar-width: none; padding-bottom: 4px;',
      '  }',
      '  [role="tablist"][aria-label="Plugin details"]::-webkit-scrollbar { display: none; }',
      '  [data-testid="plugin-sidecar-modal"] { max-width: 100vw !important; }',
      '  [data-testid="sidecar-side-panel-callout"] {',
      '    flex-direction: column !important; align-items: stretch !important; gap: 10px !important;',
      '  }',
      '  [data-testid="sidecar-side-panel-callout"] button {',
      '    width: 100% !important; justify-content: center !important; height: 32px !important;',
      '  }',
      '  [data-testid^="sidecar-row-"] {',
      '    flex-direction: column !important; align-items: flex-start !important; gap: 2px !important;',
      '  }',
      '  [data-testid^="sidecar-row-"] > span:last-child {',
      '    white-space: normal !important; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;',
      '  }',
      '  [data-side-panel-open], [data-testid="aux-pane-split"], [data-side-panel-body] {',
      '    width: 100% !important; max-width: 100vw !important;',
      '  }',
      '  [data-testid="side-panel-sash"], .side-panel-sash { display: none !important; }',
      '  iframe[src*="swarm"], iframe[data-sidecar="swarm_board"] {',
      '    width: 100% !important; height: 100% !important; border: 0 !important;',
      '  }',
      '}',
      '@keyframes agy-compositor-pulse {',
      '  0%, 100% { opacity: 0.48; }',
      '  50% { opacity: 0.92; }',
      '}',
      '.animate-shimmer-text,',
      '.animate-shimmer-text.text-muted-foreground {',
      '  overflow: hidden !important;',
      '  overflow: clip !important;',
      '  min-width: 0;',
      '  animation: agy-compositor-pulse 2.2s steps(10, end) infinite !important;',
      '}',
      '.animate-shimmer-text > .shimmer-text-mask,',
      '.animate-shimmer-text > .shimmer-text-mask > .shimmer-text-track,',
      '.animate-shimmer-text > .shimmer-text-mask > .shimmer-text-track > .shimmer-text-content {',
      '  display: contents !important;',
      '  width: auto !important;',
      '  max-width: none !important;',
      '  -webkit-mask-image: none !important;',
      '  mask-image: none !important;',
      '  animation: none !important;',
      '  will-change: auto !important;',
      '}',
      '.skeleton-shimmer,',
      '.skeleton-shimmer-tinted {',
      '  background-image: none !important;',
      '  animation: agy-compositor-pulse 2.2s steps(12, end) infinite !important;',
      '  will-change: auto !important;',
      '}',
      '.animate-pulse,',
      '.animate-pulse-strong,',
      '.animate-unread-ping {',
      '  animation-timing-function: steps(10, end) !important;',
      '  animation-duration: 2.4s !important;',
      '}',
      '.animate-spin {',
      '  animation-timing-function: steps(12, end) !important;',
      '  animation-duration: 1.2s !important;',
      '}',
      'html.no-animations {',
      '  --ag-caret-anim: none;',
      '}',
      'html.no-animations .animate-shimmer-text,',
      'html.no-animations .animate-shimmer-text.text-muted-foreground {',
      '  overflow: hidden !important;',
      '  text-overflow: ellipsis !important;',
      '  color: var(--muted-foreground);',
      '  animation: none !important;',
      '  opacity: 1 !important;',
      '}',
      'html.no-animations .animate-pulse,',
      'html.no-animations .animate-pulse-strong,',
      'html.no-animations .animate-unread-ping,',
      'html.no-animations [data-agent-state-dot],',
      'html.no-animations .skeleton-shimmer,',
      'html.no-animations .skeleton-shimmer-tinted {',
      '  animation: none !important;',
      '  opacity: 1 !important;',
      '}',
      'html.no-animations .skeleton-shimmer,',
      'html.no-animations .skeleton-shimmer-tinted {',
      '  background-image: none !important;',
      '}',
      'html.no-animations .animate-spin {',
      '  animation: none !important;',
      '}',
      'html.agy-oled-black:not(.light),',
      'html.dark.agy-oled-black {',
      '  --bg-main: #000000 !important;',
      '  --background: #000000 !important;',
      '  --shell: #000000 !important;',
      '  --shell-canvas: #000000 !important;',
      '  --sidebar: #000000 !important;',
      '  --sidebar-muted: #000000 !important;',
      '  --muted: #080808 !important;',
      '  --card: #0a0a0a !important;',
      '  --glass: #0a0a0a !important;',
      '  --onyx-frame: #000000 !important;',
      '  --onyx-well: #050505 !important;',
      '  --onyx-raised: #0a0a0a !important;',
      '  --sdk-color-canvas: #000000 !important;',
      '  --sdk-background-viewport: #000000 !important;',
      '  --sdk-background-base: #000000 !important;',
      '  --sdk-background-primary: #000000 !important;',
      '}',
      'html.agy-oled-black:not(.light) body,',
      'html.agy-oled-black:not(.light) #root,',
      'html.dark.agy-oled-black body,',
      'html.dark.agy-oled-black #root {',
      '  background-color: #000000 !important;',
      '}',
      'html.no-animations * { backdrop-filter: none !important; -webkit-backdrop-filter: none !important; }',
      '[data-testid="agent-input-box"], [role="navigation"] { contain: layout style; }',
      '[role="navigation"] [role="listitem"], [role="navigation"] li { content-visibility: auto; contain-intrinsic-size: auto 44px; }'
    ].join('\n');

    (documentRef.head || documentRef.documentElement).appendChild(style);
    if (typeof documentRef.addEventListener === 'function' && !documentRef.__agHiddenAnimHooked) {
      documentRef.__agHiddenAnimHooked = true;
      var syncHiddenAnim = function () {
        try {
          if (documentRef.documentElement && documentRef.documentElement.classList) {
            documentRef.documentElement.classList.toggle('agy-hidden', !!documentRef.hidden);
          }
        } catch (_) {}
      };
      var clearHiddenAnim = function () {
        try {
          if (documentRef.documentElement && documentRef.documentElement.classList) {
            documentRef.documentElement.classList.remove('agy-hidden');
          }
        } catch (_) {}
      };
      documentRef.addEventListener('visibilitychange', syncHiddenAnim, { passive: true });
      if (typeof global.addEventListener === 'function') {
        global.addEventListener('agy:host-resume', clearHiddenAnim, { passive: true });
      }
      syncHiddenAnim();
    }
    if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function' && !documentRef.__agComposerSafeHooked) {
      documentRef.__agComposerSafeHooked = true;
      var syncComposerSafeBottom = function () {
        try {
          var layout = documentRef.querySelector && documentRef.querySelector('[data-testid="mobile-layout"]');
          if (layout && layout.classList) {
            var hasBox = Boolean(documentRef.querySelector('[data-testid="agent-input-box"]'));
            layout.classList.toggle('agy-no-composer', !hasBox);
          }
        } catch (_) {}
      };
      global.__AG_DOM_HUB__.subscribe(syncComposerSafeBottom, { structuralOnly: true, outsideChatOnly: true });
      syncComposerSafeBottom();
    }
  } catch (e) {}
}

function installMediaErrorFallback(documentRef) {
  try {
    if (!documentRef || documentRef.__agMediaFallbackInstalled || typeof documentRef.addEventListener !== 'function') {
      return;
    }
    documentRef.__agMediaFallbackInstalled = true;
    documentRef.addEventListener('error', function (ev) {
      try {
        var img = ev && ev.target;
        if (!img || String(img.tagName || '').toUpperCase() !== 'IMG') return;
        var src = (img.getAttribute && img.getAttribute('src')) || img.src || '';
        var alt = (img.getAttribute && img.getAttribute('alt')) || '';
        var parent = img.parentNode;
        var parentLabel = parent && parent.getAttribute ? (parent.getAttribute('aria-label') || '') : '';
        var combined = src + ' ' + alt + ' ' + parentLabel;
        if (!/^data:video\//i.test(src) && !/(?:\.(?:mp4|mov|webm|mkv|avi)\b|\bvideo\b)/i.test(combined)) {
          return;
        }
        if (img.setAttribute) img.setAttribute('data-agy-broken-video', 'true');
        if (img.style) img.style.display = 'none';
        if (!parent || typeof documentRef.createElement !== 'function') return;
        if (parent.querySelector && parent.querySelector('[data-agy-video-badge="true"]')) return;
        var extMatch = combined.match(/\.(mp4|mov|webm|mkv|avi)\b/i) || src.match(/^data:video\/([a-z0-9]+)/i);
        var label = extMatch ? String(extMatch[1]).toUpperCase() : 'VIDEO';
        var badge = documentRef.createElement('span');
        badge.className = 'agy-video-badge';
        badge.setAttribute('data-agy-video-badge', 'true');
        badge.textContent = '\u25b6 ' + label;
        parent.appendChild(badge);
      } catch (_) {}
    }, true);
  } catch (e) {}
}

installEventOptimizations(global, doc);
installResizeObserverGate(global);
installFocusGuard(global, doc);
installStyles(doc);
installMediaErrorFallback(doc);

function installDynamicTurnVisibility(win, documentRef) {
  try {
    if (!win || !documentRef || win.__agDynTurnVisInstalled) return;
    win.__agDynTurnVisInstalled = true;
    var LONG_CHAT_THRESHOLD = 80;
    var heights = typeof WeakMap === 'function' ? new WeakMap() : null;
    var bottomObserver = null;
    var observedViewport = null;
    var sentinelEl = null;
    var timer = 0;

    function isInteractiveTurn(el, selectionNode) {
      try {
        if (!el) return false;
        if (selectionNode && el.contains && el.contains(selectionNode)) return true;
        if (el.matches && el.matches(':focus-within')) return true;
        if (el.querySelector && el.querySelector('[role="menu"], [role="dialog"], [role="listbox"], [data-state="open"]')) {
          return true;
        }
      } catch (_) {}
      return false;
    }

    function ensureBottomObserver(vp) {
      if (!vp || vp === observedViewport) return;
      if (bottomObserver) {
        try { bottomObserver.disconnect(); } catch (_) {}
        bottomObserver = null;
      }
      observedViewport = vp;
      if (typeof win.IntersectionObserver !== 'function') return;
      try {
        if (!sentinelEl || sentinelEl.parentNode !== vp) {
          sentinelEl = documentRef.createElement('div');
          sentinelEl.setAttribute('data-agy-bottom-sentinel', '1');
          sentinelEl.setAttribute('aria-hidden', 'true');
          sentinelEl.style.cssText = 'height:1px;width:100%;pointer-events:none;flex-shrink:0;';
          vp.appendChild(sentinelEl);
        } else if (vp.lastElementChild !== sentinelEl) {
          vp.appendChild(sentinelEl);
        }
        bottomObserver = new win.IntersectionObserver(function (entries) {
          if (entries && entries.length) {
            win.__AG_AT_BOTTOM__ = !!entries[entries.length - 1].isIntersecting;
          }
        }, { root: vp, rootMargin: '72px' });
        bottomObserver.observe(sentinelEl);
      } catch (_) {}
    }

    function syncTurns() {
      timer = 0;
      if (win.__AG_IS_SCROLLING__ || win.__AG_TOUCH_SCROLLING__) {
        // Never toggle content-visibility mid-scroll; wait until scrolling settles.
        timer = setTimeout(syncTurns, 240);
        return;
      }
      try {
        var root = documentRef.documentElement;
        var vp = documentRef.querySelector && documentRef.querySelector('[data-testid="autoscroll-viewport"]');
        if (!vp) {
          if (root && root.hasAttribute && root.hasAttribute('data-agy-long-chat')) {
            root.removeAttribute('data-agy-long-chat');
          }
          return;
        }
        ensureBottomObserver(vp);
        if (typeof win.IntersectionObserver !== 'function') {
          var maxS = Math.max(0, (vp.scrollHeight || 0) - (vp.clientHeight || 0));
          win.__AG_AT_BOTTOM__ = (maxS - (vp.scrollTop || 0)) <= 72;
        }
        var turns = vp.querySelectorAll('[data-turn-content]');
        var usingTurnContent = turns && turns.length > 0;
        if (!usingTurnContent) {
          turns = vp.querySelectorAll('.scroll-mt-4');
        }
        var len = turns.length;
        var vpRect = vp.getBoundingClientRect ? vp.getBoundingClientRect() : null;
        var vpH = (vpRect && vpRect.height) || vp.clientHeight || 0;
        var keepMin = vpRect ? (vpRect.top - vpH) : -Infinity;
        var keepMax = vpRect ? (vpRect.bottom + vpH) : Infinity;
        var selNode = null;
        try {
          var sel = win.getSelection && win.getSelection();
          if (sel && !sel.isCollapsed && sel.anchorNode) selNode = sel.anchorNode;
        } catch (_) {}
        // Pass 1: read geometry and layout heights without mutating the DOM.
        var toClear = [];
        var toMark = [];
        var turnCount = usingTurnContent ? len : 0;
        for (var i = 0; i < len; i++) {
          var el = turns[i];
          if (!el || !el.setAttribute) continue;
          var isLatest = el.getAttribute('data-turn-content') === 'latest';
          var isTail = i >= len - 2;
          var alreadyFinal = el.getAttribute('data-agy-turn') === 'final';
          var nearViewport = false;
          if (vpRect && el.getBoundingClientRect) {
            var r = el.getBoundingClientRect();
            nearViewport = (r.bottom >= keepMin && r.top <= keepMax);
          }
          if (isLatest || isTail || nearViewport || isInteractiveTurn(el, selNode)) {
            if (alreadyFinal) toClear.push(el);
            continue;
          }
          if (alreadyFinal) {
            // Keep existing measured height; never re-read offsetHeight while collapsed.
            continue;
          }
          var h = heights ? heights.get(el) : 0;
          if (!h) {
            var measured = el.offsetHeight;
            if (measured > 0) {
              h = measured;
              if (heights) heights.set(el, h);
            }
          }
          if (h > 0) toMark.push(el, h);
        }
        // Pass 2: apply DOM writes together to avoid interleaved forced reflows.
        if (root) {
          var isLong = turnCount > LONG_CHAT_THRESHOLD;
          if (isLong) {
            if (root.setAttribute) root.setAttribute('data-agy-long-chat', '1');
          } else if (root.hasAttribute && root.hasAttribute('data-agy-long-chat')) {
            root.removeAttribute('data-agy-long-chat');
          }
        }
        for (var c = 0; c < toClear.length; c++) {
          toClear[c].removeAttribute('data-agy-turn');
        }
        for (var m = 0; m < toMark.length; m += 2) {
          var mel = toMark[m];
          mel.style.setProperty('--agy-turn-h', toMark[m + 1] + 'px');
          mel.setAttribute('data-agy-turn', 'final');
        }
      } catch (_) {}
    }

    function schedule() {
      if (timer) return;
      timer = setTimeout(syncTurns, 180);
    }

    if (win.__AG_DOM_HUB__ && typeof win.__AG_DOM_HUB__.subscribe === 'function') {
      win.__AG_DOM_HUB__.subscribe(schedule, { structuralOnly: true });
    } else if (typeof win.MutationObserver === 'function' && (documentRef.body || documentRef.documentElement)) {
      var obs = new win.MutationObserver(schedule);
      obs.observe(documentRef.body || documentRef.documentElement, { childList: true, subtree: true });
    }
    if (typeof win.addEventListener === 'function') {
      win.addEventListener('agy:stream-idle', schedule, { passive: true });
    }
    documentRef.addEventListener('focusin', schedule, { capture: true, passive: true });
    syncTurns();
  } catch (_) {}
}
installDynamicTurnVisibility(global, doc);

function installScrollLtpoBridge(win, documentRef) {
  try {
    if (win.__agScrollLtpoInstalled || !documentRef || typeof documentRef.addEventListener !== 'function') return;
    win.__agScrollLtpoInstalled = true;
    var active = false;
    var timer = 0;
    var lastScrollAt = 0;
    function notifyHost(next) {
      if (active === next) return;
      active = next;
      win.__AG_TOUCH_SCROLLING__ = next;
      win.__AG_IS_SCROLLING__ = next;
      try {
        if (win.Android && typeof win.Android.onWebScrollState === 'function' && win.__AG_NATIVE_BRIDGE_TOKEN__) {
          win.Android.onWebScrollState(String(win.__AG_NATIVE_BRIDGE_TOKEN__), next);
        }
      } catch (_) {}
    }
    function armScroll() {
      lastScrollAt = Date.now();
      notifyHost(true);
      if (timer) return;
      timer = setTimeout(function tick() {
        var rem = 180 - (Date.now() - lastScrollAt);
        if (rem > 0) { timer = setTimeout(tick, rem); return; }
        timer = 0;
        notifyHost(false);
      }, 180);
    }
    documentRef.addEventListener('scroll', function (ev) {
      var t = ev && ev.target;
      if (t && t.closest && t.closest('[data-testid="autoscroll-viewport"], .jetski-scrollable-element')) {
        armScroll();
      }
    }, { capture: true, passive: true });
    documentRef.addEventListener('scrollend', function () {
      lastScrollAt = 0;
      if (timer) { clearTimeout(timer); timer = 0; }
      notifyHost(false);
    }, { capture: true, passive: true });
  } catch (_) {}
}
installScrollLtpoBridge(global, doc);

global.__agWebOptimizations = {
  installed: true,
  version: '3.5.0'
};

function installMemoryTrimHandler(win) {
  try {
    if (!win || win.__agMemoryTrimHooked || typeof win.addEventListener !== 'function') return;
    win.__agMemoryTrimHooked = true;
    win.addEventListener('agy:memory-trim', function () {
      try { if (pendingResizeObservers && typeof pendingResizeObservers.clear === 'function') pendingResizeObservers.clear(); } catch (_) {}
      try { if (typeof agSentTitles !== 'undefined' && agSentTitles && typeof agSentTitles.clear === 'function') agSentTitles.clear(); } catch (_) {}
      try { if (win.__agLastNotifiedAgentState && typeof win.__agLastNotifiedAgentState.clear === 'function') win.__agLastNotifiedAgentState.clear(); } catch (_) {}
      try { if (typeof agVerifiedEffective !== 'undefined' && agVerifiedEffective && typeof agVerifiedEffective.clear === 'function') agVerifiedEffective.clear(); } catch (_) {}
      try { if (typeof agVerifiedStatus !== 'undefined' && agVerifiedStatus && typeof agVerifiedStatus.clear === 'function') agVerifiedStatus.clear(); } catch (_) {}
    });
  } catch (_) {}
}
installMemoryTrimHandler(global);
