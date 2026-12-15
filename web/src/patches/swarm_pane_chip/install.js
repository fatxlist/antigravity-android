/**
 * patches/swarm_pane_chip/install.js - Quick-open Swarm chip in conversation toolbars.
 *
 * Reduces the multi-tap sequence (Side Panel -> '+' -> Plugins -> Swarm) to a
 * single mobile-friendly pill button next to the Side Panel toggle (or in the
 * composer container when the top toggle is hidden).
 */
var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_SWARM_PANE_CHIP_INSTALLED__) {
  global.__AG_SWARM_PANE_CHIP_INSTALLED__ = true;

  var CHIP_ATTR = 'data-agy-swarm-chip';
  var STYLE_ID = 'agy-swarm-pane-chip-style';
  var PREF_KEY = 'ag_swarm_chip_enabled';
  var scanPending = false;
  var scanTimer = 0;
  var mountedChip = null;
  var openTimer = 0;

  function isEnabled() {
    try {
      return !global.localStorage || global.localStorage.getItem(PREF_KEY) !== 'false';
    } catch (_) {
      return true;
    }
  }

  function setEnabled(next) {
    var val = next ? 'true' : 'false';
    try {
      if (global.localStorage) global.localStorage.setItem(PREF_KEY, val);
    } catch (_) {}
    syncChip();
    return isEnabled();
  }

  function ensureStyles(doc) {
    if (!doc || !doc.createElement) return;
    if (doc.getElementById && doc.getElementById(STYLE_ID)) return;
    var parent = doc.head || doc.documentElement;
    if (!parent || typeof parent.appendChild !== 'function') return;
    var style = doc.createElement('style');
    style.id = STYLE_ID;
    style.textContent =
      '[' + CHIP_ATTR + '="true"]{' +
        'display:inline-flex;align-items:center;gap:4px;height:26px;padding:0 9px;' +
        'border-radius:9999px;border:1px solid var(--border,rgba(148,163,184,0.28));' +
        'background:var(--secondary,rgba(148,163,184,0.14));' +
        'color:var(--secondary-foreground,inherit);' +
        'font-size:11.5px;font-weight:600;line-height:1;letter-spacing:0.01em;' +
        'cursor:pointer;user-select:none;-webkit-user-select:none;flex-shrink:0;' +
        '-webkit-tap-highlight-color:transparent;white-space:nowrap;' +
      '}' +
      '[' + CHIP_ATTR + '="true"]:active{opacity:0.78;}' +
      '[' + CHIP_ATTR + '="true"] svg{width:13px;height:13px;flex-shrink:0;}';
    parent.appendChild(style);
  }

  function isVisible(el) {
    if (!el || !el.isConnected || el.hidden || (el.style && el.style.display === 'none')) return false;
    try {
      var st = global.getComputedStyle ? global.getComputedStyle(el) : null;
      if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
      var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
      return Boolean(rect && rect.width > 0 && rect.height > 0);
    } catch (_) {
      return false;
    }
  }

  function findSwarmSidecarMenuItem(doc) {
    if (!doc || !doc.querySelectorAll) return null;
    var items = doc.querySelectorAll('[data-testid="plugins-submenu-item"]');
    for (var i = 0; i < items.length; i++) {
      var sid = (items[i].getAttribute('data-sidecar-id') || '').toLowerCase();
      var txt = (items[i].textContent || '').trim().toLowerCase();
      if (sid.indexOf('swarm') >= 0 || txt === 'swarm') {
        return items[i];
      }
    }
    return null;
  }

  function findExistingSwarmTab(doc) {
    if (!doc || !doc.querySelectorAll) return null;
    var candidates = doc.querySelectorAll('[role="tab"], [data-sidecar-id]');
    for (var i = 0; i < candidates.length; i++) {
      var el = candidates[i];
      if (!isVisible(el)) continue;
      if (el.getAttribute('data-testid') === 'plugins-submenu-item') continue;
      var sid = (el.getAttribute('data-sidecar-id') || '').toLowerCase();
      var tid = (el.getAttribute('data-testid') || '').toLowerCase();
      var txt = (el.textContent || '').trim().toLowerCase();
      if (sid.indexOf('swarm') >= 0 || (el.getAttribute('role') === 'tab' && (txt === 'swarm' || tid.indexOf('swarm') >= 0))) {
        return el;
      }
    }
    return null;
  }

  function triggerClick(el) {
    if (!el) return false;
    try {
      if (typeof el.click === 'function') {
        el.click();
        return true;
      }
    } catch (_) {}
    return false;
  }

  function openSwarmPane() {
    var doc = global.document;
    if (!doc) return false;

    if (openTimer) {
      clearTimeout(openTimer);
      openTimer = 0;
    }

    var directTab = findExistingSwarmTab(doc);
    if (directTab) {
      return triggerClick(directTab);
    }

    var plusBtn = doc.querySelector('[data-testid="aux-panel-plus-dropdown-trigger"]');
    if (!isVisible(plusBtn)) {
      var sideToggle =
        doc.querySelector('[data-testid="mobile-toggle-aux-sidebar"]') ||
        doc.querySelector('[data-testid="toggle-aux-sidebar"]');
      if (sideToggle) {
        triggerClick(sideToggle);
      }
    }

    var attempts = 0;
    var maxAttempts = 24;
    var clickedPlus = false;
    var clickedPlugins = false;

    function step() {
      attempts++;
      var item = findSwarmSidecarMenuItem(doc);
      if (item && isVisible(item)) {
        triggerClick(item);
        openTimer = 0;
        return;
      }

      if (!clickedPlugins) {
        var pluginsTrigger = doc.querySelector('[data-testid="plugins-submenu-trigger"]');
        if (pluginsTrigger && isVisible(pluginsTrigger)) {
          clickedPlugins = true;
          triggerClick(pluginsTrigger);
        }
      }

      if (!clickedPlus) {
        var plus = doc.querySelector('[data-testid="aux-panel-plus-dropdown-trigger"]');
        if (plus && isVisible(plus)) {
          clickedPlus = true;
          triggerClick(plus);
        }
      }

      if (attempts < maxAttempts) {
        openTimer = setTimeout(step, 50);
      } else {
        openTimer = 0;
      }
    }

    openTimer = setTimeout(step, 50);
    return true;
  }

  function buildChipElement(doc) {
    var btn = doc.createElement('button');
    btn.type = 'button';
    btn.setAttribute(CHIP_ATTR, 'true');
    btn.setAttribute('data-testid', 'agy-swarm-pane-chip');
    btn.setAttribute('aria-label', 'Open Swarm Board');
    btn.innerHTML =
      '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true">' +
        '<circle cx="8" cy="4" r="2"/>' +
        '<circle cx="4" cy="12" r="2"/>' +
        '<circle cx="12" cy="12" r="2"/>' +
        '<path d="M7 5.8 5 10.2M9 5.8 11 10.2M6 12h4"/>' +
      '</svg>' +
      '<span>Swarm</span>';
    btn.addEventListener('click', function (ev) {
      try {
        if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();
      } catch (_) {}
      openSwarmPane();
    });
    return btn;
  }

  function findChipMount(doc, knownToggle) {
    var toggle = knownToggle !== undefined ? knownToggle : (
      doc.querySelector('[data-testid="mobile-toggle-aux-sidebar"]') ||
      doc.querySelector('[data-testid="toggle-aux-sidebar"]')
    );
    if (toggle && isVisible(toggle) && toggle.parentElement) {
      return { container: toggle.parentElement, before: toggle };
    }
    return null;
  }

  function isMounted() {
    var doc = global.document;
    return Boolean(doc && doc.querySelector('[' + CHIP_ATTR + '="true"]'));
  }

  function syncChip() {
    scanPending = false;
    scanTimer = 0;
    var doc = global.document;
    if (!doc || !doc.body) return;
    ensureStyles(doc);
    var existing = (mountedChip && mountedChip.isConnected) ? mountedChip : doc.querySelector('[' + CHIP_ATTR + '="true"]');
    if (!isEnabled()) {
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
      mountedChip = null;
      return;
    }

    var toggle =
      doc.querySelector('[data-testid="mobile-toggle-aux-sidebar"]') ||
      doc.querySelector('[data-testid="toggle-aux-sidebar"]');
    var inConvo = Boolean(toggle || doc.querySelector('[data-agent-composer-root]'));
    if (!inConvo) {
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
      mountedChip = null;
      return;
    }

    var mount = findChipMount(doc, toggle);
    if (!mount) return;
    if (existing && existing.parentElement === mount.container) {
      mountedChip = existing;
      return;
    }
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);

    var chip = buildChipElement(doc);
    if (mount.before && mount.before.parentElement === mount.container) {
      mount.container.insertBefore(chip, mount.before);
    } else {
      mount.container.appendChild(chip);
    }
    mountedChip = chip;
  }

  function scheduleSync(mutations, meta) {
    if (meta && meta.hasStructuralChange === false) return;
    if (mountedChip && mountedChip.isConnected && isEnabled()) return;
    if (scanPending || scanTimer) return;
    scanPending = true;
    if (typeof global.setTimeout === 'function') {
      scanTimer = global.setTimeout(syncChip, 150);
    } else {
      syncChip();
    }
  }

  if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
    global.__AG_DOM_HUB__.subscribe(scheduleSync, { structuralOnly: true, outsideChatOnly: true });
  } else if (typeof global.MutationObserver === 'function' && global.document) {
    var obs = new global.MutationObserver(scheduleSync);
    var root = global.document.body || global.document.documentElement;
    if (root) {
      obs.observe(root, { childList: true, subtree: true });
    }
  }
  if (typeof global.addEventListener === 'function') {
    global.addEventListener('agy:swarm-chip-pref', scheduleSync);
  }
  scheduleSync();

  global.__agSwarmPaneChip = {
    openSwarmPane: openSwarmPane,
    isMounted: isMounted,
    isEnabled: isEnabled,
    setEnabled: setEnabled
  };
}

if (global.__agLazy && typeof global.__agLazy.markLoaded === 'function') {
  global.__agLazy.markLoaded('patches/swarm_pane_chip.js');
}
