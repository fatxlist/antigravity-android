(function(){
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

global.BASE_UI_ANIMATIONS_DISABLED = true;

var doc = global.document;
if (!doc) return;

var imeAnimating = false;
var imeFailsafeTimer = 0;
var pendingWindowResize = false;
var pendingResizeObservers = typeof Map === 'function' ? new Map() : null;
var wrappedResizeListeners = typeof WeakMap === 'function' ? new WeakMap() : null;

var SCROLLBAR_DOC_EVENTS = {
  pointerdown: true,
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
    imeAnimating = true;
    if (typeof setTimeout === 'function') {
      imeFailsafeTimer = setTimeout(function () {
        imeFailsafeTimer = 0;
        if (imeAnimating) {
          imeAnimating = false;
          flushDeferredResizes(global);
        }
      }, 450);
    }
    return;
  }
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

    var recordTap = function (ev) {
      if (ev && ev.target && !ev.__agTouchSynthetic) {
        hasAnyUserTap = true;
        var el = ev.target.closest ? ev.target : ev.target.parentElement;
        if (el && el.closest && el.closest(INPUT_SELECTOR)) {
          suppressComposerUntil = 0;
        } else if (el && el.closest) {
          var popup = el.closest(POPUP_SELECTOR);
          if (popup) {
            lastPopupTapTime = Date.now();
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

    var reduceEnabled = false;
    try {
      reduceEnabled = !!(global.localStorage && global.localStorage.getItem('ag_reduce_animations') === 'true');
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
      } else if (oledPref !== 'false'
          && global.Android && global.__AG_NATIVE_BRIDGE_TOKEN__
          && typeof global.Android.isOledBlack === 'function'
          && global.Android.isOledBlack(String(global.__AG_NATIVE_BRIDGE_TOKEN__)) === true) {
        oledEnabled = true;
      }
    } catch (_) {}
    applyOledBlack(oledEnabled);
    global.__agSetOledBlack = function (enabled) {
      applyOledBlack(!!enabled);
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
      '[data-testid="mobile-layout"]:not(:has([data-testid="agent-input-box"])) {',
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
      '.settings-modal-container, .onboarding-shell {',
      '  padding-top: var(--agy-safe-top);',
      '  padding-bottom: var(--agy-safe-bottom);',
      '  padding-left: var(--agy-safe-left);',
      '  padding-right: var(--agy-safe-right);',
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
      '[data-testid="autoscroll-viewport"] .scroll-mt-4:not([data-turn-content="latest"]) {',
      '  content-visibility: auto;',
      '  contain-intrinsic-size: auto 240px;',
      '}',
      '[data-testid="autoscroll-viewport"] [data-step-list] > [data-step-index]:not(:last-child) {',
      '  content-visibility: auto;',
      '  contain-intrinsic-size: auto 96px;',
      '}',
      '[data-testid="autoscroll-viewport"] .code-block,',
      '[data-testid="autoscroll-viewport"] pre {',
      '  content-visibility: auto;',
      '  contain-intrinsic-size: auto 160px;',
      '}',
      '[data-testid="autoscroll-viewport"] > div > .scroll-mt-4,',
      '[data-testid="autoscroll-viewport"] [role="article"][aria-label="Agent response"],',
      '.artifact-viewer, .artifact-card {',
      '  contain: style;',
      '}',
      'pre, .code-block, .md-table-scroll {',
      '  contain: style;',
      '  overscroll-behavior-x: contain;',
      '}',
      '.transition-\\[height\\], .transition-\\[width\\],',
      '[style*="transition: width 500ms"], [style*="transition: padding-left 500ms"], [style*="transition: padding-right 500ms"] {',
      '  transition: none !important;',
      '}',
      '.aux-drawer-backdrop, [data-testid="bottom-sheet-backdrop"] {',
      '  transition: none !important;',
      '  animation: none !important;',
      '  backface-visibility: hidden;',
      '}',
      '.aux-drawer-popup, [data-testid="bottom-sheet"] {',
      '  transition: none !important;',
      '  animation: none !important;',
      '  box-shadow: 0 -2px 10px rgba(0, 0, 0, 0.22) !important;',
      '  contain: layout paint style;',
      '  backface-visibility: hidden;',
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
      'code[class*="language-"], pre[class*="language-"], code[class*="language-"] *, pre[class*="language-"] * {',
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
      '  animation-timing-function: steps(8, end) !important;',
      '  animation-duration: 1.6s !important;',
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
      '}'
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
      documentRef.addEventListener('visibilitychange', syncHiddenAnim, { passive: true });
      syncHiddenAnim();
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

global.__agWebOptimizations = {
  installed: true,
  version: '3.3.0'
};

/**
 * patches/web_optimizations/bidi.js - Automatic BiDi/RTL text alignment (PR #22)
 * while keeping code blocks, inline code, and terminals strictly LTR-isolated.
 */
function installBidi(docRef) {
  try {
    if (!docRef.querySelector('style[data-agy="bidi-fix"]')) {
      var bidiStyle = docRef.createElement('style');
      bidiStyle.setAttribute('data-agy', 'bidi-fix');
      bidiStyle.textContent =
        '[role="listitem"] p, [role="listitem"] li, [role="article"] p, [role="article"] li, ' +
        '[data-testid="conversation-view"] p, [data-testid="conversation-view"] li, ' +
        '.message-row p, .message-row li, .markdown p, .markdown li, article p, article li {' +
        '  unicode-bidi: plaintext !important;' +
        '  text-align: start !important;' +
        '}' +
        '[role="listitem"] pre, [role="article"] pre, .message-row pre, .markdown pre, code, .xterm, .xterm * {' +
        '  unicode-bidi: isolate !important;' +
        '  direction: ltr !important;' +
        '  text-align: left !important;' +
        '}';
      (docRef.head || docRef.documentElement).appendChild(bidiStyle);
    }
  } catch (e) {}
}

installBidi(doc);

/**
 * patches/web_optimizations/viewport.js - keep --agy-vvh / --agy-vvw honest
 * across soft-keyboard settling and foldable inner <-> cover display switches,
 * and adapt sidebar drawer width on narrow cover screens (< 420px).
 */
function installViewport(global, doc) {
  var lastH = 0;
  var lastW = 0;
  var rafId = 0;

  try {
    if (doc && doc.head && !doc.getElementById('agy-foldable-css')) {
      var foldCss = doc.createElement('style');
      foldCss.id = 'agy-foldable-css';
      foldCss.textContent =
        'html { scroll-padding-bottom: calc(4rem + var(--agy-safe-bottom, env(safe-area-inset-bottom, 0px))); }' +
        '@media (max-width: 420px) {' +
        '  [role="dialog"][data-base-ui-swipe-ignore], [data-testid="sidebar"], aside {' +
        '    max-width: min(320px, 90vw) !important;' +
        '    width: min(320px, 90vw) !important;' +
        '    box-sizing: border-box;' +
        '  }' +
        '  [data-agent-composer-root] > *, .ag-mb-row-label { min-inline-size: 0; }' +
        '}' +
        '@media (max-width: 360px) {' +
        '  [role="menu"], [role="listbox"], [data-testid="model-selector-panel"] {' +
        '    max-width: calc(100vw - 16px) !important;' +
        '  }' +
        '  [data-testid="agent-input-box"] {' +
        '    padding-left: 6px !important;' +
        '    padding-right: 6px !important;' +
        '  }' +
        '  [data-agent-composer-root] .flex { flex-wrap: wrap; gap: 4px; }' +
        '}';
      doc.head.appendChild(foldCss);
    }
  } catch (_) {}

  function applyViewportSize() {
    rafId = 0;
    try {
      if (!doc || !doc.documentElement) return;
      if (global.__agIsImeAnimating && global.__agIsImeAnimating()) return;
      var vv = global.visualViewport;
      var rawH = (vv && vv.height) ? vv.height : global.innerHeight;
      var rawW = (vv && vv.width) ? vv.width : global.innerWidth;
      var h = rawH ? Math.round(rawH) : 0;
      var w = rawW ? Math.round(rawW) : 0;
      if (h > 0 && h !== lastH) {
        lastH = h;
        doc.documentElement.style.setProperty('--agy-vvh', h + 'px');
      }
      if (w > 0 && w !== lastW) {
        lastW = w;
        doc.documentElement.style.setProperty('--agy-vvw', w + 'px');
      }
      if (global.scrollX || global.scrollY) {
        global.scrollTo(0, 0);
      }
    } catch (e) {}
  }

  function scheduleViewportSync() {
    if (global.__agIsImeAnimating && global.__agIsImeAnimating()) return;
    if (typeof global.requestAnimationFrame === 'function') {
      if (rafId) return;
      rafId = global.requestAnimationFrame(applyViewportSize);
    } else {
      applyViewportSize();
    }
  }

  try {
    applyViewportSize();
    if (global.visualViewport && typeof global.visualViewport.addEventListener === 'function') {
      global.visualViewport.addEventListener('resize', scheduleViewportSync, { passive: true });
    }
    if (typeof global.addEventListener === 'function') {
      global.addEventListener('resize', scheduleViewportSync, { passive: true });
      global.addEventListener('agy:fold-layout', scheduleViewportSync, { passive: true });
    }
  } catch (e) {}
}

installViewport(global, doc);

/**
 * patches/web_optimizations/tablet-scale.js - scale the whole UI up on tablets
 * by narrowing the layout viewport via <meta name="viewport"> (never CSS root zoom),
 * while leaving phones (<600 CSS px) and Desktop Mode (Antigravity/) untouched.
 */
function installTabletScale(globalObj, docRef) {
  try {
    var meta = null;
    try {
      meta = docRef && docRef.querySelector('meta[name="viewport"]');
    } catch (e) {}
    if (!meta || typeof meta.getAttribute !== 'function') return;

    var ua = '';
    try {
      ua = (globalObj.navigator && globalObj.navigator.userAgent) || '';
    } catch (e) {}
    if (ua.indexOf('Antigravity/') !== -1) return;

    var original = '';
    try {
      original = meta.getAttribute('content') || '';
    } catch (e) {}
    if (!original) return;

    var interactiveMatch = /\binteractive-widget=[^,\s]+/.exec(original);
    var interactivePart = interactiveMatch ? ', ' + interactiveMatch[0] : '';

    function currentScale() {
      try {
        var m = /initial-scale=([\d.]+)/.exec(meta.getAttribute('content') || '');
        var s = m ? parseFloat(m[1]) : 1;
        return s > 0 ? s : 1;
      } catch (e) {
        return 1;
      }
    }

    function deviceWidth() {
      try {
        return (globalObj.innerWidth || 0) * currentScale();
      } catch (e) {
        return 0;
      }
    }

    function scaleFor(w) {
      if (w >= 900) return 1.4;
      if (w >= 700) return 1.3;
      if (w >= 600) return 1.2;
      return 1;
    }

    function apply() {
      var w = deviceWidth();
      var s = scaleFor(w);
      try {
        if (s <= 1) {
          if (meta.getAttribute('content') !== original) {
            meta.setAttribute('content', original);
          }
          return;
        }
        var content =
          'width=' + Math.round(w / s) +
          ', initial-scale=' + s +
          ', viewport-fit=cover, maximum-scale=' + s +
          interactivePart;
        if (meta.getAttribute('content') !== content) {
          meta.setAttribute('content', content);
        }
      } catch (e) {}
    }

    apply();
    try {
      globalObj.addEventListener('resize', apply, { passive: true });
    } catch (e) {}
  } catch (e) {}
}

installTabletScale(global, doc);

/**
 * patches/web_optimizations/terminal_scroll.js - Momentum touch scroll and
 * drawer-swipe protection for the embedded xterm terminal panel.
 */
function installTerminalTouchScroll(global, doc) {
  try {
    var startY = 0;
    var startX = 0;
    var lastY = 0;
    var lastTimestamp = 0;
    var velocityY = 0;
    var activeTerm = null;
    var isScrolling = false;
    var animFrameId = null;
    var lastAnimTs = 0;
    var scrollTarget = null;

    var FRICTION = 0.92;
    var MIN_VELOCITY = 0.3;
    var VELOCITY_SCALE = 2.5;
    var TERM_SELECTOR = '.xterm, [data-testid="terminal-surface"], [data-testid="terminal-view"], .terminal, .xterm-scrollable-element';
    var LEAF_SKIP_TAGS = {
      SPAN: 1, P: 1, A: 1, SVG: 1, PATH: 1, G: 1, CIRCLE: 1, RECT: 1, LINE: 1,
      POLYLINE: 1, CODE: 1, PRE: 1, LI: 1, UL: 1, OL: 1, IMG: 1, BR: 1, HR: 1,
      STRONG: 1, EM: 1, B: 1, I: 1, SMALL: 1, BUTTON: 1, INPUT: 1, LABEL: 1,
      STYLE: 1, SCRIPT: 1, LINK: 1, META: 1, TEXTAREA: 1
    };
    var pendingNodes = [];
    var scanFullDoc = false;
    var markTimer = 0;

    function markElement(el) {
      if (!el || typeof el.setAttribute !== 'function') return;
      if (!el.hasAttribute('data-base-ui-swipe-ignore')) {
        el.setAttribute('data-base-ui-swipe-ignore', '');
      }
      if (!el.hasAttribute('data-swipe-ignore')) {
        el.setAttribute('data-swipe-ignore', '');
      }
    }

    function cancelMomentum() {
      if (animFrameId !== null && typeof global.cancelAnimationFrame === 'function') {
        global.cancelAnimationFrame(animFrameId);
        animFrameId = null;
      }
      lastAnimTs = 0;
    }

    function dispatchWheel(target, deltaY) {
      if (!target || typeof global.WheelEvent !== 'function') return;
      try {
        var evt = new global.WheelEvent('wheel', {
          bubbles: true,
          cancelable: true,
          view: global,
          deltaY: deltaY,
          deltaMode: 0
        });
        target.dispatchEvent(evt);
      } catch (_) {}
    }

    function runMomentum(ts) {
      if (doc.hidden || Math.abs(velocityY) < MIN_VELOCITY || !scrollTarget) {
        animFrameId = null;
        lastAnimTs = 0;
        return;
      }
      var nowTs = typeof ts === 'number' && ts > 0 ? ts : (global.performance && global.performance.now ? global.performance.now() : Date.now());
      var dt = lastAnimTs > 0 ? Math.min(64, Math.max(1, nowTs - lastAnimTs)) : 16.667;
      lastAnimTs = nowTs;
      var scale = dt / 16.667;
      velocityY *= Math.pow(FRICTION, scale);
      dispatchWheel(scrollTarget, -velocityY * scale);
      if (typeof global.requestAnimationFrame === 'function') {
        animFrameId = global.requestAnimationFrame(runMomentum);
      } else {
        animFrameId = null;
        lastAnimTs = 0;
      }
    }

    function markTerminalElements(root) {
      try {
        var container = root && root.querySelectorAll ? root : doc;
        if (root && root.matches && root.matches(TERM_SELECTOR)) {
          markElement(root);
        }
        var elements = container.querySelectorAll(TERM_SELECTOR);
        for (var i = 0; i < elements.length; i++) {
          markElement(elements[i]);
        }
      } catch (_) {}
    }

    function isPotentialTerminalSubtree(node) {
      if (!node || node.nodeType !== 1) return false;
      var tag = node.tagName ? String(node.tagName).toUpperCase() : '';
      if (LEAF_SKIP_TAGS[tag]) return false;
      var cls = typeof node.className === 'string' ? node.className : '';
      if (cls.indexOf('xterm') !== -1 || cls.indexOf('terminal') !== -1) return true;
      if (node.getAttribute) {
        var tid = node.getAttribute('data-testid') || '';
        if (tid.indexOf('terminal') !== -1) return true;
      }
      var hasChildren = typeof node.childElementCount === 'number'
        ? node.childElementCount > 0
        : !!(node.children && node.children.length > 0);
      return hasChildren;
    }

    function flushPendingMarks() {
      markTimer = 0;
      if (scanFullDoc) {
        scanFullDoc = false;
        pendingNodes.length = 0;
        markTerminalElements(doc);
        return;
      }
      var batch = pendingNodes.splice(0, pendingNodes.length);
      for (var i = 0; i < batch.length; i++) {
        var node = batch[i];
        if (node && (node.isConnected === undefined || node.isConnected)) {
          markTerminalElements(node);
        }
      }
    }

    function schedulePendingMarks() {
      if (markTimer) return;
      if (typeof global.setTimeout === 'function') {
        markTimer = global.setTimeout(flushPendingMarks, 150);
      } else {
        flushPendingMarks();
      }
    }

    if (doc.readyState !== 'loading') {
      markTerminalElements(doc);
    } else if (doc.addEventListener) {
      doc.addEventListener('DOMContentLoaded', function () {
        markTerminalElements(doc);
      }, { once: true });
    }

    function onTermMutations(mutations) {
      if (scanFullDoc) return;
      for (var i = 0; i < mutations.length; i++) {
        var m = mutations[i];
        if (m.addedNodes && m.addedNodes.length > 0) {
          for (var j = 0; j < m.addedNodes.length; j++) {
            var node = m.addedNodes[j];
            if (!isPotentialTerminalSubtree(node)) continue;
            if (pendingNodes.length >= 24) {
              scanFullDoc = true;
              pendingNodes.length = 0;
              schedulePendingMarks();
              return;
            }
            pendingNodes.push(node);
          }
        }
      }
      if (pendingNodes.length > 0) {
        schedulePendingMarks();
      }
    }

    if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
      global.__AG_DOM_HUB__.subscribe(onTermMutations, { structuralOnly: true });
    } else if (typeof global.MutationObserver === 'function') {
      var observer = new global.MutationObserver(onTermMutations);
      var obsRoot = doc.body || doc.documentElement;
      if (obsRoot) {
        observer.observe(obsRoot, { childList: true, subtree: true });
      }
    }

    var touchMoveBound = false;

    function onTermTouchMove(e) {
      if (!activeTerm || !e.touches || e.touches.length !== 1) return;
      var cy = e.touches[0].clientY;
      var cx = e.touches[0].clientX;
      var nowTs = e.timeStamp || Date.now();
      var dy = lastY - cy;
      var dt = nowTs - lastTimestamp;
      var totalDy = Math.abs(cy - startY);
      var totalDx = Math.abs(cx - startX);
      if (!isScrolling && totalDy > 8 && totalDy > totalDx) {
        isScrolling = true;
      }
      if (isScrolling) {
        if (e.cancelable) e.preventDefault();
        if (Math.abs(dy) > 0.5) {
          dispatchWheel(scrollTarget, dy * 1.4);
          if (dt > 0 && dt < 120) {
            velocityY = (-(dy) / dt) * 16.0 * VELOCITY_SCALE * 0.5 + velocityY * 0.5;
          }
        }
      }
      lastY = cy;
      lastTimestamp = nowTs;
    }

    function bindTouchMove() {
      if (touchMoveBound || typeof doc.addEventListener !== 'function') return;
      doc.addEventListener('touchmove', onTermTouchMove, { passive: false, capture: true });
      touchMoveBound = true;
    }

    function unbindTouchMove() {
      if (!touchMoveBound) return;
      touchMoveBound = false;
      if (typeof doc.removeEventListener === 'function') {
        doc.removeEventListener('touchmove', onTermTouchMove, true);
      }
    }

    doc.addEventListener('touchstart', function (e) {
      cancelMomentum();
      velocityY = 0;
      if (!e.touches || e.touches.length !== 1) {
        activeTerm = null;
        scrollTarget = null;
        unbindTouchMove();
        return;
      }
      var target = e.target;
      var term = target && target.closest ? target.closest(TERM_SELECTOR) : null;
      if (!term) {
        activeTerm = null;
        scrollTarget = null;
        unbindTouchMove();
        return;
      }
      markElement(term);
      activeTerm = term;
      startY = lastY = e.touches[0].clientY;
      startX = e.touches[0].clientX;
      lastTimestamp = e.timeStamp || Date.now();
      isScrolling = false;
      scrollTarget = (target && target.closest ? target.closest('.xterm-scrollable-element') : null)
        || term.querySelector('.xterm-scrollable-element')
        || term.querySelector('.xterm-screen')
        || term;
      bindTouchMove();
    }, { passive: true, capture: true });

    function onTouchFinish() {
      unbindTouchMove();
      if (isScrolling && Math.abs(velocityY) >= MIN_VELOCITY && typeof global.requestAnimationFrame === 'function') {
        lastAnimTs = 0;
        animFrameId = global.requestAnimationFrame(runMomentum);
      }
      activeTerm = null;
      isScrolling = false;
    }

    if (typeof doc.addEventListener === 'function') {
      doc.addEventListener('visibilitychange', function () {
        if (doc.hidden) cancelMomentum();
      }, { passive: true });
    }

    doc.addEventListener('touchend', onTouchFinish, { passive: true, capture: true });
    doc.addEventListener('touchcancel', function () {
      unbindTouchMove();
      cancelMomentum();
      activeTerm = null;
      scrollTarget = null;
      isScrolling = false;
    }, { passive: true, capture: true });
  } catch (e) {}
}

installTerminalTouchScroll(global, doc);

/**
 * patches/web_optimizations/code-readability.js - Prism code-block readability
 * polish (line-height 1.6, tab-size 2 on narrow screens, dark selection highlight)
 * applied dynamically so upstream jetbox.css updates never clobber it.
 */
function installCodeReadability(doc) {
  try {
    if (!doc || !doc.head || doc.getElementById('agy-code-readability-css')) return;
    var style = doc.createElement('style');
    style.id = 'agy-code-readability-css';
    style.textContent =
      'code[class*="language-"], pre[class*="language-"] {' +
      '  line-height: 1.6 !important;' +
      '  -moz-tab-size: 2;' +
      '  tab-size: 2;' +
      '  -webkit-overflow-scrolling: touch;' +
      '}' +
      'pre[class*="language-"] {' +
      '  border-radius: 0.4em;' +
      '}' +
      ':not(pre) > code[class*="language-"] {' +
      '  padding: 0.1em 0.3em;' +
      '  border-radius: 0.3em;' +
      '}' +
      '.theme-dark pre[class*="language-"]::selection,' +
      '.theme-dark pre[class*="language-"] ::selection,' +
      '.theme-dark code[class*="language-"]::selection,' +
      '.theme-dark code[class*="language-"] ::selection {' +
      '  text-shadow: none;' +
      '  background: var(--bg-selection, #264f78);' +
      '}';
    doc.head.appendChild(style);
  } catch (e) {}
}

installCodeReadability(doc);

/**
 * patches/web_optimizations/agent-notifications.js - Forwards decoded
 * ConnectRPC agent state and summary updates to AndroidBridge and tracks
 * the currently visible conversation.
 */
var agKnownRunning = typeof Set === 'function' ? new Set() : null;
var agSentTitles = typeof Map === 'function' ? new Map() : null;
var agPendingTitles = [];
var agTitleFlushTimer = 0;
var MAX_NATIVE_TITLES = 64;
var agLastVisibleId = '';

function sendTitleIfChanged(bridge, tok, id, summary) {
  if (!bridge || !tok || typeof bridge.onConversationSummary !== 'function') return;
  if (typeof id !== 'string' || !id || typeof summary !== 'string') return;
  var clean = summary.replace(/\s+/g, ' ').trim();
  if (!clean) return;
  if (agSentTitles) {
    if (agSentTitles.get(id) === clean) return;
    agSentTitles.delete(id);
    agSentTitles.set(id, clean);
    if (agSentTitles.size > 128) {
      agSentTitles.delete(agSentTitles.keys().next().value);
    }
  }
  bridge.onConversationSummary(String(tok), id, clean);
}

function flushPendingTitles() {
  agTitleFlushTimer = 0;
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.onConversationSummary !== 'function') {
      agPendingTitles.length = 0;
      return;
    }
    var slice = agPendingTitles.splice(0, 8);
    for (var i = 0; i < slice.length; i++) {
      sendTitleIfChanged(bridge, tok, slice[i][0], slice[i][1]);
    }
    if (agPendingTitles.length > 0 && typeof global.setTimeout === 'function') {
      agTitleFlushTimer = global.setTimeout(flushPendingTitles, 50);
    }
  } catch (_) {
    agPendingTitles.length = 0;
  }
}

function queueBackgroundTitle(id, summary) {
  if (typeof id !== 'string' || !id || typeof summary !== 'string') return;
  var clean = summary.replace(/\s+/g, ' ').trim();
  if (!clean) return;
  if (agSentTitles && agSentTitles.get(id) === clean) return;
  if (agPendingTitles.length >= MAX_NATIVE_TITLES) {
    agPendingTitles.shift();
  }
  agPendingTitles.push([id, clean]);
  if (!agTitleFlushTimer && typeof global.setTimeout === 'function') {
    agTitleFlushTimer = global.setTimeout(flushPendingTitles, 50);
  }
}

function compactAgentStage(state) {
  try {
    var steps = state && state.trajectorySlice && state.trajectorySlice.stepsInSlice;
    var last = steps && steps.length ? steps[steps.length - 1] : null;
    var step = last && last.step;
    var metadata = step && step.metadata;
    var value = metadata && (metadata.toolSummary || metadata.description);
    if (typeof value === 'string' && value.trim()) {
      return value.replace(/\s+/g, ' ').slice(0, 120);
    }
  } catch (_) {}
  return 'Agent is working';
}

function reportVisibleConversation() {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.setVisibleConversation !== 'function') return;
    var activeId = '';
    var loc = String((global.location && (global.location.hash || global.location.pathname)) || '');
    var m = loc.match(/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/);
    if (m) activeId = m[1];
    if (!activeId && doc) {
      var el = doc.querySelector('[data-active-conversation-id], [data-conversation-id][aria-current="page"]');
      if (el) {
        activeId = el.getAttribute('data-active-conversation-id') || el.getAttribute('data-conversation-id') || '';
      }
    }
    if (activeId !== agLastVisibleId) {
      agLastVisibleId = activeId;
      bridge.setVisibleConversation(String(tok), activeId);
    }
  } catch (_) {}
}

if (global.addEventListener) {
  global.addEventListener('hashchange', reportVisibleConversation);
  global.addEventListener('popstate', reportVisibleConversation);
  global.addEventListener('agy:host-resume', reportVisibleConversation);
}
if (global.history && !global.history.__agVisibleHooked) {
  global.history.__agVisibleHooked = true;
  ['pushState', 'replaceState'].forEach(function (fnName) {
    var orig = global.history[fnName];
    if (typeof orig === 'function') {
      global.history[fnName] = function () {
        var res = orig.apply(this, arguments);
        reportVisibleConversation();
        return res;
      };
    }
  });
}

global.__AGY_NOTIFY_SUMMARIES__ = function (updates) {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok) return;
    for (var i = 0; i < (updates ? updates.length : 0); i++) {
      var pair = updates[i];
      var id = pair && pair[0];
      var item = pair && pair[1];
      if (typeof id !== 'string' || !item) continue;
      var isRunning = item.notFullyIdle === true || item.isRunning === true || item.status === 'CASCADE_RUN_STATUS_RUNNING';
      var wasRunning = !!(agKnownRunning && agKnownRunning.has(id));
      if (isRunning || wasRunning) {
        if (typeof item.summary === 'string') {
          sendTitleIfChanged(bridge, tok, id, item.summary);
        }
      } else if (typeof item.summary === 'string') {
        queueBackgroundTitle(id, item.summary);
      }
      if (isRunning) {
        if (agKnownRunning) agKnownRunning.add(id);
        if (!wasRunning && typeof bridge.onAgentState === 'function') {
          bridge.onAgentState(String(tok), id, 2, false, 'Working...');
        }
      } else if (wasRunning && (item.notFullyIdle === false || item.status === 'CASCADE_RUN_STATUS_IDLE' || item.status === 1)) {
        agKnownRunning.delete(id);
        if (typeof bridge.onAgentState === 'function') {
          bridge.onAgentState(String(tok), id, 1, true, '');
        }
      }
    }
  } catch (_) {}
};

global.__AGY_NOTIFY_AGENT_STATE__ = function (state) {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!state || typeof state.conversationId !== 'string') return;
    var rawStatus = state.status;
    var status = rawStatus === 'CASCADE_RUN_STATUS_IDLE' || rawStatus === 1 ? 1
      : (rawStatus === 'CASCADE_RUN_STATUS_RUNNING' || rawStatus === 2 ? 2
      : (rawStatus === 'CASCADE_RUN_STATUS_BUSY' || rawStatus === 4 ? 4 : 0));
    if (status !== 1 && status !== 2 && status !== 4) return;
    if (status === 2 || status === 4) {
      if (agKnownRunning) agKnownRunning.add(state.conversationId);
      if (typeof global.__agMarkActiveTrajectory === 'function') {
        global.__agMarkActiveTrajectory(state.conversationId);
      }
      if (agLastVisibleId !== state.conversationId) {
        agLastVisibleId = state.conversationId;
        if (bridge && tok && typeof bridge.setVisibleConversation === 'function') {
          bridge.setVisibleConversation(String(tok), agLastVisibleId);
        }
      }
    } else if (status === 1 && state.fullyIdle === true) {
      if (agKnownRunning) agKnownRunning.delete(state.conversationId);
    }
    if (typeof global.__AGY_VERIFIED_AGENT_OBSERVE__ === 'function') {
      global.__AGY_VERIFIED_AGENT_OBSERVE__({
        conversationId: state.conversationId,
        status: status,
        fullyIdle: state.fullyIdle === true
      });
    }
    if (bridge && tok && typeof bridge.onAgentState === 'function') {
      var stage = compactAgentStage(state);
      var fullyIdle = state.fullyIdle === true;
      var stateCache = global.__agLastNotifiedAgentState || (global.__agLastNotifiedAgentState = typeof Map === 'function' ? new Map() : null);
      var now = Date.now();
      var prevEntry = stateCache ? stateCache.get(state.conversationId) : null;
      if (prevEntry && prevEntry.status === status && prevEntry.fullyIdle === fullyIdle) {
        if (prevEntry.stage === stage || (now - prevEntry.ts) < 250) {
          return;
        }
      }
      if (stateCache) {
        stateCache.delete(state.conversationId);
        stateCache.set(state.conversationId, { status: status, fullyIdle: fullyIdle, stage: stage, ts: now });
        if (stateCache.size > 64) stateCache.delete(stateCache.keys().next().value);
      }
      bridge.onAgentState(String(tok), state.conversationId, status, fullyIdle, stage);
    }
  } catch (_) {}
};

/**
 * patches/web_optimizations/sidebar-reconcile.js - Reconciles stale sidebar
 * "Working" indicators against native ConnectRPC completion proofs across
 * WebView background/resume transitions and Activity recreations.
 */
var agVerifiedStatus = typeof Map === 'function' ? new Map() : null;
var agVerifiedListeners = typeof Set === 'function' ? new Set() : null;
var agVerifiedEffective = typeof Map === 'function' ? new Map() : null;
var AG_VERIFIED_MAX = 128;

function isValidVerifiedId(id) {
  return typeof id === 'string' && id.length > 0 && id.length <= 128 && /^[A-Za-z0-9_+:-]+$/.test(id);
}

global.__AGY_VERIFIED_AGENT_GET__ = function (id) {
  if (!isValidVerifiedId(id)) return false;
  if (agVerifiedStatus) {
    var cached = agVerifiedStatus.get(id);
    if (cached === 1) return true;
    if (cached === 2) return false;
  }
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    return Boolean(bridge && tok && typeof bridge.wasAgentRecentlyFinished === 'function'
      && bridge.wasAgentRecentlyFinished(String(tok), id) === true);
  } catch (_) {
    return false;
  }
};

global.__AGY_VERIFIED_AGENT_SUBSCRIBE__ = function (fn) {
  if (!agVerifiedListeners || typeof fn !== 'function') return function () {};
  agVerifiedListeners.add(fn);
  return function () { agVerifiedListeners.delete(fn); };
};

function recheckVerifiedAgents() {
  if (!agVerifiedListeners) return;
  agVerifiedListeners.forEach(function (cb) {
    try { cb(); } catch (_) {}
  });
}

if (global.addEventListener) {
  global.addEventListener('agy:host-resume', recheckVerifiedAgents);
  global.addEventListener('pageshow', recheckVerifiedAgents);
}
if (doc && doc.addEventListener) {
  doc.addEventListener('visibilitychange', function () {
    if (doc.visibilityState === 'visible') recheckVerifiedAgents();
  });
}

global.__AGY_VERIFIED_AGENT_OBSERVE__ = function (state) {
  try {
    if (!state || !isValidVerifiedId(state.conversationId) || !agVerifiedStatus) return;
    var next;
    if (state.status === 1 && state.fullyIdle === true) next = 1;
    else if (state.status === 2 || state.status === 4) next = 2;
    else return;
    var id = state.conversationId;
    var prev = agVerifiedStatus.get(id);
    if (prev !== next) {
      agVerifiedStatus.delete(id);
      agVerifiedStatus.set(id, next);
      if (agVerifiedStatus.size > AG_VERIFIED_MAX) agVerifiedStatus.delete(agVerifiedStatus.keys().next().value);
    }
    var snapshot = global.__AGY_VERIFIED_AGENT_GET__(id);
    var before = agVerifiedEffective ? agVerifiedEffective.get(id) : undefined;
    if (agVerifiedEffective) {
      agVerifiedEffective.set(id, snapshot);
      if (agVerifiedEffective.size > AG_VERIFIED_MAX) agVerifiedEffective.delete(agVerifiedEffective.keys().next().value);
    }
    if (prev !== next || (before !== undefined && before !== snapshot)) {
      recheckVerifiedAgents();
    }
  } catch (_) {}
};


})();
