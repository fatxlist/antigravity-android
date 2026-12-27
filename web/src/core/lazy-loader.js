/**
 * core/lazy-loader.js - On-demand script loader for heavy / rarely-used WebUI patches.
 * Defers loading external_models, github_device_auth, project_delete_folder,
 * android_settings, and custom_provider until their triggers or APIs are used.
 */
(function () {
  var global = typeof window !== 'undefined' ? window : this;
  var doc = global.document;
  if (global.__agLazy) return;

  var inflight = Object.create(null);
  var loaded = Object.create(null);
  var readyCallbacks = Object.create(null);
  var routePromises = Object.create(null);
  var ROUTES = {
    settings: ['patches/android_settings.js', 'patches/custom_provider.js', 'patches/external_models.js'],
    github: ['patches/github_device_auth.js'],
    workspace: ['patches/project_delete_folder.js'],
    account: ['patches/account_switcher.js']
  };

  function buildUrl(relPath) {
    var clean = String(relPath || '').replace(/^\.?\//, '');
    var url = './generated/' + clean;
    try {
      var ver = global.__AG_ASSET_VERSION__;
      if (ver) {
        url += (url.indexOf('?') === -1 ? '?' : '&') + 'v=' + encodeURIComponent(String(ver));
      }
    } catch (_) {}
    return url;
  }

  function buildRootAssetUrl(relPath) {
    var clean = String(relPath || '').replace(/^\.?\//, '');
    var base = './';
    try {
      if (doc && doc.querySelector) {
        var s = doc.querySelector('script[src*="/assets/generated/"]');
        if (s && s.src) {
          var idx = s.src.indexOf('/assets/generated/');
          if (idx !== -1) base = s.src.slice(0, idx + '/assets/'.length);
        }
      }
    } catch (_) {}
    var url = base + clean;
    try {
      var ver = global.__AG_ASSET_VERSION__;
      if (ver) {
        url += (url.indexOf('?') === -1 ? '?' : '&') + 'v=' + encodeURIComponent(String(ver));
      }
    } catch (_) {}
    return url;
  }

  function flushCallbacks(relPath) {
    var list = readyCallbacks[relPath];
    if (!list || !list.length) return;
    delete readyCallbacks[relPath];
    for (var i = 0; i < list.length; i++) {
      try { list[i](); } catch (_) {}
    }
  }

  function load(relPath) {
    if (loaded[relPath]) return Promise.resolve();
    if (inflight[relPath]) return inflight[relPath];
    if (!doc || !doc.createElement) return Promise.resolve();

    var p = new Promise(function (resolve, reject) {
      var parent = doc.head || doc.body || doc.documentElement;
      if (!parent) {
        resolve();
        return;
      }
      var script = doc.createElement('script');
      script.defer = true;
      script.async = false;
      script.src = buildUrl(relPath);
      script.onload = function () {
        loaded[relPath] = true;
        delete inflight[relPath];
        flushCallbacks(relPath);
        resolve();
      };
      script.onerror = function (err) {
        delete inflight[relPath];
        reject(err || new Error('Failed to load ' + relPath));
      };
      parent.appendChild(script);
    });
    inflight[relPath] = p;
    return p;
  }

  function isLoaded(relPath) {
    return !!loaded[relPath];
  }

  function whenReady(relPath, cb) {
    if (typeof cb !== 'function') return;
    if (loaded[relPath]) {
      try { cb(); } catch (_) {}
      return;
    }
    if (!readyCallbacks[relPath]) readyCallbacks[relPath] = [];
    readyCallbacks[relPath].push(cb);
    load(relPath).catch(function () {});
  }

  function markLoaded(relPath) {
    loaded[relPath] = true;
    delete inflight[relPath];
    flushCallbacks(relPath);
  }

  function loadAsset(relPath) {
    var key = 'root:' + relPath;
    if (loaded[key]) return Promise.resolve();
    if (inflight[key]) return inflight[key];
    if (!doc || !doc.createElement) return Promise.resolve();

    var p = new Promise(function (resolve, reject) {
      var parent = doc.head || doc.body || doc.documentElement;
      if (!parent) {
        resolve();
        return;
      }
      var script = doc.createElement('script');
      script.defer = true;
      script.async = false;
      script.src = buildRootAssetUrl(relPath);
      script.onload = function () {
        loaded[key] = true;
        delete inflight[key];
        resolve();
      };
      script.onerror = function (err) {
        delete inflight[key];
        reject(err || new Error('Failed to load ' + relPath));
      };
      parent.appendChild(script);
    });
    inflight[key] = p;
    return p;
  }

  function ensurePrism() {
    if (global.Prism && global.Prism.languages) return Promise.resolve();
    return loadAsset('prism_bundle.js').then(function () {
      try {
        if (typeof global.dispatchEvent === 'function' && typeof global.CustomEvent === 'function') {
          global.dispatchEvent(new global.CustomEvent('agy:prism-ready'));
        }
      } catch (_) {}
    }, function () {});
  }

  function loadRoute(routeName) {
    var list = ROUTES[routeName];
    if (!list) return Promise.resolve();
    if (routePromises[routeName]) return routePromises[routeName];
    // Load route patches directly; skip redundant routes/<name>.js wrapper fetch.
    var p = Promise.all(list.map(function (rel) {
      return load(rel).catch(function () {});
    })).catch(function () {});
    routePromises[routeName] = p;
    return p;
  }

  function whenRoute(routeName, cb) {
    if (typeof cb !== 'function') return;
    loadRoute(routeName).then(function () {
      try { cb(); } catch (_) {}
    }, function () {});
  }

  var lazy = {
    load: load,
    loadAsset: loadAsset,
    loadRoute: loadRoute,
    whenRoute: whenRoute,
    ensurePrism: ensurePrism,
    isLoaded: isLoaded,
    whenReady: whenReady,
    markLoaded: markLoaded
  };
  global.__agLazy = lazy;

  // 1. Lazy stub for External Models Settings panel
  if (!global.__agExternalModels) {
    var LazyExternalModelsPanel = function (props) {
      var React = props && props.React;
      if (!React || typeof React.useState !== 'function') return null;
      var pair = React.useState(0);
      var tick = pair[1];
      React.useEffect(function () {
        var cancelled = false;
        lazy.load('patches/external_models.js').then(function () {
          if (!cancelled) tick(function (n) { return n + 1; });
        }, function () {});
        return function () { cancelled = true; };
      }, []);
      if (global.__agExternalModels && !global.__agExternalModels.__lazy && global.__agExternalModels.Panel) {
        return React.createElement(global.__agExternalModels.Panel, props);
      }
      return null;
    };
    global.__agExternalModels = {
      __lazy: true,
      Panel: LazyExternalModelsPanel
    };
  }

  // 2. Lazy stub for Custom AI Provider drawer
  if (!global.AgyCustomProvider) {
    var pendingPanelAction = null;
    var triggerCustomProvider = function (method, args) {
      pendingPanelAction = { method: method, args: Array.prototype.slice.call(args || []) };
      return lazy.load('patches/custom_provider.js').then(function () {
        var api = global.AgyCustomProvider;
        if (api && !api.__lazy && typeof api[method] === 'function') {
          var act = pendingPanelAction;
          pendingPanelAction = null;
          if (act) return api[act.method].apply(api, act.args);
        }
      }, function () {});
    };
    global.AgyCustomProvider = {
      __lazy: true,
      openPanel: function () { return triggerCustomProvider('openPanel', arguments); },
      togglePanel: function () { return triggerCustomProvider('togglePanel', arguments); },
      closePanel: function () { return triggerCustomProvider('closePanel', arguments); }
    };
  }

  // 3. DOM-hub / click triggers for UI-driven patches
  if (!doc) return;

  var pendingTriggers = {
    github: true,
    deleteFolder: true,
    androidSettings: true,
    customProvider: true,
    account: true
  };

  function allTriggered() {
    return !pendingTriggers.github && !pendingTriggers.deleteFolder &&
      !pendingTriggers.androidSettings && !pendingTriggers.customProvider &&
      !pendingTriggers.account;
  }

  function checkRouteFromLocation() {
    try {
      var loc = global.location;
      if (!loc) return;
      var full = ((loc.pathname || '') + ' ' + (loc.hash || '')).toLowerCase();
      if (pendingTriggers.androidSettings && full.indexOf('settings') !== -1) {
        pendingTriggers.androidSettings = false;
        loadRoute('settings');
      }
      if (pendingTriggers.account && (full.indexOf('account') !== -1 || full.indexOf('settings') !== -1)) {
        pendingTriggers.account = false;
        loadRoute('account');
      }
    } catch (_) {}
  }

  function matchOrHas(root, selector) {
    if (!root) return false;
    try {
      if (typeof root.matches === 'function' && root.matches(selector)) return true;
      if (typeof root.querySelector === 'function' && root.querySelector(selector)) return true;
    } catch (_) {}
    return false;
  }

  function scanNodeForTriggers(root) {
    var target = root || doc;
    if (!target) return;
    if (pendingTriggers.androidSettings) {
      if (matchOrHas(target, '[data-settings-search], [data-testid="settings-dialog"], [aria-label="Settings"], .settings-modal-container')) {
        pendingTriggers.androidSettings = false;
        lazy.load('patches/android_settings.js').catch(function () {});
      }
    }
    if (pendingTriggers.github) {
      if (matchOrHas(target, 'a[href*="github.com/login/device"], [data-testid*="github"], [data-testid*="plugin"]')) {
        pendingTriggers.github = false;
        lazy.load('patches/github_device_auth.js').catch(function () {});
      }
    }
    if (pendingTriggers.deleteFolder) {
      if (matchOrHas(target, '[role="menu"], [data-testid*="workspace"]')) {
        pendingTriggers.deleteFolder = false;
        lazy.load('patches/project_delete_folder.js').catch(function () {});
      }
    }
    if (pendingTriggers.customProvider) {
      if (matchOrHas(target, '[data-testid="model-selector-panel"]')) {
        pendingTriggers.customProvider = false;
        lazy.load('patches/custom_provider.js').catch(function () {});
      }
    }
    if (pendingTriggers.account) {
      if (matchOrHas(target, '[data-testid*="account"], [data-ag-account-switcher], [aria-label*="Account" i]')) {
        pendingTriggers.account = false;
        loadRoute('account');
      }
    }
    if (!global.Prism && matchOrHas(target, 'pre, code[class*="language-"]')) {
      ensurePrism();
    }
  }

  checkRouteFromLocation();

  if (typeof global.addEventListener === 'function') {
    global.addEventListener('popstate', checkRouteFromLocation, { passive: true });
    global.addEventListener('hashchange', checkRouteFromLocation, { passive: true });
    global.addEventListener('load', function () {
      var schedule = typeof global.requestIdleCallback === 'function'
        ? function (fn, fallbackMs, idleTimeoutMs) { global.requestIdleCallback(fn, { timeout: idleTimeoutMs }); }
        : function (fn, fallbackMs) { global.setTimeout(fn, fallbackMs); };
      schedule(function () {
        lazy.load('patches/back_navigation.js').catch(function () {});
        var uiLoc = '';
        try { uiLoc = String(global.localStorage && global.localStorage.getItem('ag_ui_locale') || '').toLowerCase(); } catch (_) {}
        if (uiLoc && uiLoc !== 'en' && uiLoc !== 'default') {
          lazy.load('patches/i18n.js').catch(function () {});
        }
        lazy.load('patches/swarm_pane_chip.js').catch(function () {});
        lazy.load('patches/chat_ergonomics.js').catch(function () {});
        lazy.load('patches/mcp_auto_recovery.js').catch(function () {});
        if (doc.querySelector && doc.querySelector('[data-testid="autoscroll-viewport"], pre, code[class*="language-"]')) {
          ensurePrism();
        }
        if (pendingTriggers.account) {
          pendingTriggers.account = false;
          loadRoute('account');
        }
      }, 600, 2000);
    }, { once: true, passive: true });
  }
  if (typeof doc.addEventListener === 'function') {
    doc.addEventListener('ag-account-missing', function () {
      pendingTriggers.account = false;
      loadRoute('account');
    });
  }

  var unsub = null;
  var prismChatUnsub = null;
  function maybeUnsubAll() {
    if (global.Prism && typeof prismChatUnsub === 'function') {
      try { prismChatUnsub(); } catch (_) {}
      prismChatUnsub = null;
    }
    if (allTriggered() && (global.Prism || prismChatUnsub !== null) && typeof unsub === 'function') {
      try { unsub(); } catch (_) {}
      unsub = null;
    }
  }
  function onDomBatch(records) {
    if (Array.isArray(records)) {
      for (var i = 0; i < records.length; i++) {
        var rec = records[i];
        if (!rec || rec.type !== 'childList' || !rec.addedNodes || !rec.addedNodes.length) continue;
        for (var j = 0; j < rec.addedNodes.length; j++) {
          var node = rec.addedNodes[j];
          if (node && node.nodeType === 1) {
            scanNodeForTriggers(node);
            if (allTriggered() && global.Prism) break;
          }
        }
        if (allTriggered() && global.Prism) break;
      }
    } else {
      scanNodeForTriggers(doc);
    }
    maybeUnsubAll();
  }

  if (doc.readyState && doc.readyState !== 'loading') {
    scanNodeForTriggers(doc);
  }

  if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
    unsub = global.__AG_DOM_HUB__.subscribe(onDomBatch, { structuralOnly: true, outsideChatOnly: true });
    if (!global.Prism) {
      prismChatUnsub = global.__AG_DOM_HUB__.subscribe(function () {
        if (global.Prism) {
          maybeUnsubAll();
          return;
        }
        if (doc.querySelector && doc.querySelector('pre, code[class*="language-"]')) {
          ensurePrism().then(maybeUnsubAll, maybeUnsubAll);
        }
      }, { structuralOnly: true });
    }
  } else if (typeof global.MutationObserver === 'function' && doc.documentElement) {
    try {
      var obs = new global.MutationObserver(onDomBatch);
      obs.observe(doc.documentElement, { childList: true, subtree: true });
      unsub = function () { obs.disconnect(); };
    } catch (_) {}
  }

  function onDocumentClick(ev) {
    var t = ev && ev.target;
    if (!t || !t.closest) return;
    if (pendingTriggers.customProvider && t.closest('[data-testid="model-selector-trigger"]')) {
      pendingTriggers.customProvider = false;
      lazy.load('patches/custom_provider.js').catch(function () {});
    }
    if (pendingTriggers.deleteFolder && t.closest('[role="menu"], [role="menuitem"]')) {
      pendingTriggers.deleteFolder = false;
      lazy.load('patches/project_delete_folder.js').catch(function () {});
    }
    if (pendingTriggers.github && t.closest('a[href*="github.com/login/device"], button, [role="button"]')) {
      var txt = (t.textContent || '').toLowerCase();
      if (txt.indexOf('github') !== -1 || txt.indexOf('sign in') !== -1 || txt.indexOf('plugin') !== -1) {
        pendingTriggers.github = false;
        lazy.load('patches/github_device_auth.js').catch(function () {});
      }
    }
    if (pendingTriggers.androidSettings) {
      var tb = t.closest('button, [role="button"], [role="menuitem"]');
      if (tb) {
        var lbl = ((tb.getAttribute && tb.getAttribute('aria-label')) || tb.textContent || '').toLowerCase();
        if (lbl.indexOf('settings') !== -1) {
          pendingTriggers.androidSettings = false;
          loadRoute('settings');
        }
      }
    }
    if (pendingTriggers.account) {
      if (t.closest('[data-testid*="account"], [data-ag-account-switcher]')) {
        pendingTriggers.account = false;
        loadRoute('account');
      } else {
        var ab = t.closest('button, [role="button"], [role="menuitem"]');
        if (ab) {
          var albl = ((ab.getAttribute && ab.getAttribute('aria-label')) || ab.textContent || '').toLowerCase();
          if (albl.indexOf('account') !== -1 || albl.indexOf('switch') !== -1) {
            pendingTriggers.account = false;
            loadRoute('account');
          }
        }
      }
    }
    if (allTriggered() && global.Prism && typeof doc.removeEventListener === 'function') {
      doc.removeEventListener('click', onDocumentClick, true);
    }
  }

  if (typeof doc.addEventListener === 'function') {
    doc.addEventListener('click', onDocumentClick, true);
  }
})();
