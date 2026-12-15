var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_I18N_INSTALLED__) {
  global.__AG_I18N_INSTALLED__ = true;

  var STORAGE_KEY = 'ag_ui_locale';
  var SUPPORTED = ['en', 'ru', 'zh'];
  var SKIP_SELECTOR =
    'pre, code, .xterm, .xterm-screen, [data-terminal="true"], ' +
    '[data-turn-content], [data-testid="agent-response"], [data-testid="user-message"], ' +
    '[role="article"], [contenteditable="true"], textarea, input, script, style, svg, ' +
    '[data-agy-i18n-skip="true"]';
  var CHROME_OVERRIDE_SELECTOR =
    '[data-agy-chat-ergonomics="true"], #ag-mb-settings-section, #ag-mb-drawer, ' +
    '#ag-mb-path-card, #ag-mb-toast, [data-agy-swarm-chip="true"]';

  var origTextMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var origAttrMap = typeof WeakMap === 'function' ? new WeakMap() : null;
  var visitedNodes = typeof WeakSet === 'function' ? new WeakSet() : null;
  var observer = null;
  var scanTimer = 0;
  var loadedExtended = {};

  function normalizeLocale(loc) {
    var s = String(loc || '').trim().toLowerCase();
    return SUPPORTED.indexOf(s) >= 0 ? s : 'en';
  }

  function getLocale() {
    try {
      return normalizeLocale(global.localStorage ? global.localStorage.getItem(STORAGE_KEY) : 'en');
    } catch (_) {
      return 'en';
    }
  }

  var currentLocale = getLocale();

  function getDict(loc) {
    if (loc === 'ru' && typeof I18N_DICT_RU !== 'undefined') return I18N_DICT_RU;
    if (loc === 'zh' && typeof I18N_DICT_ZH !== 'undefined') return I18N_DICT_ZH;
    return null;
  }

  function loadExtendedDict(loc) {
    if ((loc !== 'ru' && loc !== 'zh') || loadedExtended[loc] || typeof global.fetch !== 'function') {
      return Promise.resolve(false);
    }
    loadedExtended[loc] = true;
    return global.fetch('./i18n_agy/' + loc + '.json', { cache: 'force-cache' })
      .then(function (resp) {
        if (!resp || !resp.ok) {
          loadedExtended[loc] = false;
          return false;
        }
        return resp.json().then(function (extra) {
          var dict = getDict(loc);
          if (!dict || !extra || typeof extra !== 'object') return false;
          for (var k in extra) {
            if (!Object.prototype.hasOwnProperty.call(extra, k)) continue;
            if (k === '__proto__' || k === 'constructor' || k === 'prototype') continue;
            if (typeof extra[k] === 'string' && !Object.prototype.hasOwnProperty.call(dict, k)) {
              dict[k] = extra[k];
            }
          }
          if (currentLocale === loc) {
            if (typeof WeakSet === 'function') visitedNodes = new WeakSet();
            var doc = global.document;
            if (doc && doc.body) applyTranslations(doc.body);
          }
          return true;
        });
      })
      .catch(function () {
        loadedExtended[loc] = false;
        return false;
      });
  }

  function translateString(str, loc) {
    var raw = String(str == null ? '' : str);
    var targetLoc = loc ? normalizeLocale(loc) : currentLocale;
    if (targetLoc === 'en') return raw;
    var dict = getDict(targetLoc);
    if (!dict) return raw;
    var trimmed = raw.trim();
    if (!trimmed || !Object.prototype.hasOwnProperty.call(dict, trimmed)) return raw;
    if (trimmed === raw) return dict[trimmed];
    var m = raw.match(/^(\s*)([\s\S]*?)(\s*)$/);
    return (m && m[2]) ? (m[1] + dict[trimmed] + m[3]) : dict[trimmed];
  }

  function isSkippedNode(node) {
    var el = node && node.nodeType === 1 ? node : (node ? (node.parentElement || node.parentNode) : null);
    if (!el || !el.closest) return false;
    if (el.closest(CHROME_OVERRIDE_SELECTOR)) return false;
    return Boolean(el.closest(SKIP_SELECTOR));
  }

  function isSkippedElementSelf(el) {
    if (!el) return false;
    if (el.matches) {
      if (el.matches(CHROME_OVERRIDE_SELECTOR)) return false;
      return Boolean(el.matches(SKIP_SELECTOR));
    }
    return isSkippedNode(el);
  }

  function translateElementAttrs(el, loc) {
    if (!el || !el.getAttribute) return;
    var attrs = ['aria-label', 'title'];
    for (var i = 0; i < attrs.length; i++) {
      var attr = attrs[i];
      var val = el.getAttribute(attr);
      if (!val) continue;
      var saved = origAttrMap ? origAttrMap.get(el) : null;
      var base = (saved && Object.prototype.hasOwnProperty.call(saved, attr)) ? saved[attr] : val;
      if (loc === 'en') {
        if (saved && Object.prototype.hasOwnProperty.call(saved, attr) && val !== base) {
          el.setAttribute(attr, base);
        }
        continue;
      }
      var next = translateString(base, loc);
      if (next !== base) {
        if (origAttrMap) {
          if (!saved) {
            saved = {};
            origAttrMap.set(el, saved);
          }
          if (!Object.prototype.hasOwnProperty.call(saved, attr)) saved[attr] = base;
        }
        if (val !== next) el.setAttribute(attr, next);
      }
    }
  }

  function walkAndTranslate(root, loc, ancestorChecked) {
    if (!root) return;
    if (root.nodeType === 3) {
      if (!ancestorChecked && isSkippedNode(root)) return;
      if (visitedNodes && visitedNodes.has(root)) return;
      if (visitedNodes) visitedNodes.add(root);
      var cur = root.nodeValue || '';
      var base = origTextMap && origTextMap.has(root) ? origTextMap.get(root) : cur;
      if (loc === 'en') {
        if (origTextMap && origTextMap.has(root) && cur !== base) {
          root.nodeValue = base;
        }
        return;
      }
      var next = translateString(base, loc);
      if (next !== base) {
        if (origTextMap && !origTextMap.has(root)) origTextMap.set(root, base);
        if (cur !== next) root.nodeValue = next;
      }
      return;
    }
    if (root.nodeType !== 1) return;
    if (ancestorChecked ? isSkippedElementSelf(root) : isSkippedNode(root)) return;
    translateElementAttrs(root, loc);
    var children = root.childNodes || root.children;
    if (!root.childNodes && (!children || children.length === 0) && typeof root.textContent === 'string' && root.textContent) {
      if (visitedNodes && visitedNodes.has(root)) return;
      if (visitedNodes) visitedNodes.add(root);
      var curTxt = root.textContent;
      var baseTxt = origTextMap && origTextMap.has(root) ? origTextMap.get(root) : curTxt;
      if (loc === 'en') {
        if (origTextMap && origTextMap.has(root) && curTxt !== baseTxt) {
          root.textContent = baseTxt;
        }
        return;
      }
      var nextTxt = translateString(baseTxt, loc);
      if (nextTxt !== baseTxt) {
        if (origTextMap && !origTextMap.has(root)) origTextMap.set(root, baseTxt);
        if (curTxt !== nextTxt) root.textContent = nextTxt;
      }
      return;
    }
    if (!children) return;
    for (var i = 0; i < children.length; i++) {
      walkAndTranslate(children[i], loc, true);
    }
  }

  function applyTranslations(root) {
    var doc = global.document;
    var target = root || (doc && doc.body);
    if (!target) return;
    walkAndTranslate(target, currentLocale, false);
  }

  var pendingRoots = [];
  var pendingRootSet = typeof Set === 'function' ? new Set() : null;
  var observerUnsub = null;

  function enqueuePendingRoot(node) {
    if (!node) return;
    if (pendingRootSet) {
      if (pendingRootSet.has(node)) return;
      pendingRootSet.add(node);
    }
    pendingRoots.push(node);
  }

  function onMutations(mutations) {
    if (currentLocale === 'en') return;
    var skipCache = null;
    for (var i = 0; i < mutations.length; i++) {
      var m = mutations[i];
      if (!m || !m.addedNodes || !m.addedNodes.length) continue;
      if (!skipCache && typeof Map === 'function') skipCache = new Map();
      var mt = m.target;
      var targetSkipped = skipCache && skipCache.has(mt) ? skipCache.get(mt) : isSkippedNode(mt);
      if (skipCache && mt) skipCache.set(mt, targetSkipped);
      if (targetSkipped) continue;
      var added = m.addedNodes;
      for (var j = 0; j < added.length; j++) {
        var n = added[j];
        if (!n || (n.nodeType !== 1 && n.nodeType !== 3)) continue;
        if (n.nodeType === 1 && isSkippedElementSelf(n)) continue;
        enqueuePendingRoot(n);
      }
    }
    if (!pendingRoots.length || scanTimer) return;
    scanTimer = setTimeout(function () {
      scanTimer = 0;
      var batch = pendingRoots.splice(0, 128);
      if (pendingRootSet) {
        for (var r = 0; r < batch.length; r++) pendingRootSet.delete(batch[r]);
      }
      for (var k = 0; k < batch.length; k++) {
        walkAndTranslate(batch[k], currentLocale, false);
      }
      if (pendingRoots.length > 0) {
        onMutations([]);
      }
    }, 120);
  }

  function ensureObserver() {
    var doc = global.document;
    if (currentLocale === 'en') {
      if (observerUnsub) {
        try { observerUnsub(); } catch (_) {}
        observerUnsub = null;
      }
      if (observer) {
        try { observer.disconnect(); } catch (_) {}
        observer = null;
      }
      pendingRoots.length = 0;
      return;
    }
    if (observer || observerUnsub || !doc) return;
    if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
      observerUnsub = global.__AG_DOM_HUB__.subscribe(onMutations, { structuralOnly: true, outsideChatOnly: true });
      return;
    }
    if (typeof global.MutationObserver !== 'function') return;
    var root = doc.body || doc.documentElement;
    if (!root) return;
    try {
      observer = new global.MutationObserver(onMutations);
      observer.observe(root, { childList: true, subtree: true });
    } catch (_) {}
  }

  function setLocale(next) {
    currentLocale = normalizeLocale(next);
    try {
      if (global.localStorage) global.localStorage.setItem(STORAGE_KEY, currentLocale);
    } catch (_) {}
    var doc = global.document;
    if (doc && doc.documentElement) {
      doc.documentElement.lang = currentLocale;
    }
    if (typeof WeakSet === 'function') visitedNodes = new WeakSet();
    if (doc && doc.body) applyTranslations(doc.body);
    ensureObserver();
    if (currentLocale !== 'en') loadExtendedDict(currentLocale);
    try {
      if (typeof global.CustomEvent === 'function' && typeof global.dispatchEvent === 'function') {
        global.dispatchEvent(new global.CustomEvent('agy:locale-changed', { detail: { locale: currentLocale } }));
      }
    } catch (_) {}
    return currentLocale;
  }

  if (currentLocale !== 'en') {
    var doc = global.document;
    if (doc && doc.documentElement) doc.documentElement.lang = currentLocale;
    if (doc && doc.body) applyTranslations(doc.body);
    ensureObserver();
    loadExtendedDict(currentLocale);
  }

  global.__agI18n = {
    getLocale: function () { return currentLocale; },
    setLocale: setLocale,
    translateString: translateString,
    applyTranslations: applyTranslations,
    loadExtendedDict: loadExtendedDict,
    supportedLocales: SUPPORTED.slice()
  };
}
