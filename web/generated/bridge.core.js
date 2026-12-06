(function(){
/**
 * core/namespace.js - bridge.core bundle scope.
 *
 * Runs first in the bridge.core.js IIFE. Declares the shared scope every other
 * core fragment attaches to: `global`, `CONFIG`, `VERSION`, `warn`, plus the
 * idempotency guard. Window globals stay compatible with the original
 * (`window.__agBridgeCore` is the public API, `window.__AG_BRIDGE_CORE__` the
 * guard).
 */
'use strict';

var AG = (window.__agCore = window.__agCore || {});

if (window.__AG_BRIDGE_CORE__) return;
window.__AG_BRIDGE_CORE__ = true;

var global = window;
var VERSION = '1.2.1';

// Live config: filled by config.js, then kept in sync by csrf.js/endpoints.js.
var CONFIG = window.__APP_CONFIG__ || {};

function warn(where, err) {
  try {
    console.warn('[AGY bridge.core] ' + where + ':', err && err.message ? err.message : err);
  } catch (e) {}
}

/**
 * core/dom-hub.js - Shared MutationObserver hub for web patches.
 * Consolidates body/root subtree observations into a single observer and
 * batches mutation records once per animation frame.
 */
(function () {
  var global = typeof window !== 'undefined' ? window : this;
  if (global.__AG_DOM_HUB__) return;

  var STREAMING_LEAVES = {
    SPAN: 1, P: 1, CODE: 1, STRONG: 1, EM: 1, B: 1, I: 1,
    BR: 1, LI: 1, UL: 1, OL: 1, BLOCKQUOTE: 1,
    H1: 1, H2: 1, H3: 1, H4: 1, H5: 1, H6: 1
  };

  var subscribers = [];
  var observer = null;
  var observingAttrs = false;
  var pendingRecords = [];
  var flushScheduled = false;

  function resolveRoot() {
    var doc = global.document;
    if (!doc) return null;
    return (doc.getElementById && doc.getElementById('root')) || doc.body || doc.documentElement || null;
  }

  function hasStructuralAddition(records) {
    for (var i = 0; i < records.length; i++) {
      var r = records[i];
      if (!r || r.type !== 'childList' || !r.addedNodes || !r.addedNodes.length) continue;
      for (var j = 0; j < r.addedNodes.length; j++) {
        var n = r.addedNodes[j];
        if (!n || n.nodeType !== 1) continue;
        var tag = n.tagName ? String(n.tagName).toUpperCase() : '';
        if (!STREAMING_LEAVES[tag]) return true;
      }
    }
    return false;
  }

  function flush() {
    flushScheduled = false;
    if (!pendingRecords.length || !subscribers.length) {
      pendingRecords.length = 0;
      return;
    }
    var batch = pendingRecords.slice();
    pendingRecords.length = 0;
    var meta = { hasStructuralChange: hasStructuralAddition(batch) };
    var list = subscribers.slice();
    for (var i = 0; i < list.length; i++) {
      if (list[i].structuralOnly && !meta.hasStructuralChange) continue;
      try {
        list[i].cb(batch, meta);
      } catch (_) {}
    }
  }

  function scheduleFlush() {
    if (flushScheduled) return;
    flushScheduled = true;
    if (typeof global.setTimeout === 'function') {
      global.setTimeout(flush, 100);
    } else {
      flush();
    }
  }

  function syncObserver() {
    if (typeof global.MutationObserver !== 'function') return;
    if (!subscribers.length) {
      if (observer) {
        try { observer.disconnect(); } catch (_) {}
        observer = null;
        observingAttrs = false;
      }
      pendingRecords.length = 0;
      return;
    }
    var needAttrs = false;
    for (var i = 0; i < subscribers.length; i++) {
      if (subscribers[i].attributes) {
        needAttrs = true;
        break;
      }
    }
    var root = resolveRoot();
    if (!root) return;
    if (!observer) {
      try {
        observer = new global.MutationObserver(function (records) {
          if (!records || !records.length) return;
          for (var i = 0; i < records.length; i++) pendingRecords.push(records[i]);
          scheduleFlush();
        });
      } catch (_) {
        observer = null;
        return;
      }
    } else if (observingAttrs === needAttrs) {
      return;
    } else {
      try { observer.disconnect(); } catch (_) {}
    }
    observingAttrs = needAttrs;
    var opts = { childList: true, subtree: true };
    if (needAttrs) {
      opts.attributes = true;
      opts.attributeFilter = ['disabled'];
    }
    try {
      observer.observe(root, opts);
    } catch (_) {}
  }

  function subscribe(cb, opts) {
    if (typeof cb !== 'function') return function () {};
    var entry = {
      cb: cb,
      attributes: !!(opts && opts.attributes),
      structuralOnly: !!(opts && opts.structuralOnly)
    };
    subscribers.push(entry);
    syncObserver();
    return function unsubscribe() {
      var idx = subscribers.indexOf(entry);
      if (idx >= 0) {
        subscribers.splice(idx, 1);
        syncObserver();
      }
    };
  }

  global.__AG_DOM_HUB__ = {
    subscribe: subscribe,
    subscriberCount: function () { return subscribers.length; }
  };
})();

/**
 * core/online-and-notifications.js - Fix false "No internet" banner in Android
 * WebView and polyfill Web Notifications API.
 */
try {
  if (typeof Navigator !== 'undefined' && Navigator.prototype) {
    Object.defineProperty(Navigator.prototype, 'onLine', {
      get: function () { return true; },
      configurable: true
    });
  }
  var origAddEventListener = global.addEventListener ? global.addEventListener.bind(global) : null;
  if (origAddEventListener) {
    global.addEventListener = function (type, listener, options) {
      if (type === 'offline') {
        return;
      }
      var protoAdd = global.EventTarget && global.EventTarget.prototype && global.EventTarget.prototype.addEventListener;
      if (typeof protoAdd === 'function' && protoAdd !== global.addEventListener) {
        return protoAdd.call(this, type, listener, options);
      }
      return origAddEventListener(type, listener, options);
    };
  }
} catch (e) { warn('online-shim', e); }

try {
  if (typeof global.Notification === 'undefined') {
    var FakeNotification = function (title, options) {
      var opts = options && typeof options === 'object' ? options : {};
      this.title = String(title || 'Antigravity');
      this.body = opts.body ? String(opts.body) : '';
      this.tag = opts.tag ? String(opts.tag) : ('agy_' + Date.now());
      this.silent = !!opts.silent;
      this.icon = opts.icon ? String(opts.icon) : '';
      this.data = opts.data !== undefined ? opts.data : null;
      this.onclick = null;
      this.onclose = null;
      try {
        var android = global.Android;
        var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
        if (android && typeof android.showAgentNotification === 'function' && tok) {
          android.showAgentNotification(String(tok), this.title, this.body, this.tag, !!this.silent);
        }
      } catch (_) {}
    };
    FakeNotification.permission = 'granted';
    FakeNotification.requestPermission = function (cb) {
      if (typeof cb === 'function') {
        try { cb('granted'); } catch (e) {}
      }
      return Promise.resolve('granted');
    };
    FakeNotification.prototype.close = function () {
      if (typeof this.onclose === 'function') {
        try { this.onclose(); } catch (e) {}
      }
    };
    global.Notification = FakeNotification;
  }
} catch (e) { warn('notification-polyfill', e); }

/**
 * core/polyfills-process.js - window.process polyfill.
 *
 * main.js assumes an Electron-ish `process`. Provide a POSIX-shaped stub
 * without clobbering a real one.
 */
try {
  if (!window.process || typeof window.process !== 'object') window.process = {};
  var p = window.process;
  if (!p.platform) p.platform = 'linux';
  if (!p.arch) p.arch = 'arm64';
  if (!p.type) p.type = 'renderer';
  p.browser = p.browser !== undefined ? p.browser : true;
  if (!p.env || typeof p.env !== 'object') p.env = {};
  if (!p.env.NODE_ENV) p.env.NODE_ENV = (CONFIG && CONFIG.devMode) ? 'development' : 'production';
  if (!p.versions || typeof p.versions !== 'object') p.versions = {};
  if (typeof p.cwd !== 'function') p.cwd = function () { return CONFIG.workspaceRoot || '/'; };
  if (typeof p.nextTick !== 'function') {
    p.nextTick = function (cb) {
      var args = Array.prototype.slice.call(arguments, 1);
      if (typeof queueMicrotask === 'function') queueMicrotask(function () { cb.apply(null, args); });
      else Promise.resolve().then(function () { cb.apply(null, args); });
    };
  }
} catch (e) { warn('process polyfill', e); }

/**
 * core/config.js - window.__APP_CONFIG__ fill.
 *
 * Fill only missing keys, then publish the merged object back and rebind
 * CONFIG so later fragments see the resolved values.
 */
var appConfig = {
  productName: 'Antigravity',
  appName: 'AGY',
  appVersion: VERSION,
  version: VERSION,
  isStandalone: true,
  platform: 'android',
  arch: 'arm64',
  enginePort: null,
  engineReady: false,
  apiPrefix: '',
  csrfToken: '',
  workspaceRoot: (CONFIG.workspaceRoot || (window.process && window.process.env && window.process.env.HOME) || '/storage/emulated/0'),
  activeCascadeId: null,
  devMode: false
};

try {
  var injected = window.__APP_CONFIG__ || {};
  for (var k in injected) {
    if (Object.prototype.hasOwnProperty.call(injected, k)) appConfig[k] = injected[k];
  }
  window.__APP_CONFIG__ = appConfig;
  CONFIG = appConfig;
} catch (e) { warn('__APP_CONFIG__', e); }

/**
 * core/csrf.js - CSRF token resolution and cached cookie sync.
 *
 * Sources (first hit wins): explicit global, meta tag, generated fallback.
 * Publishes `csrfToken`/`csrf_token` cookies that main.js and native read,
 * skipping redundant document.cookie writes when the token is unchanged.
 */
var generatedCsrfFallback = '';
var lastSyncedCookieToken = '';

function generateFallbackCsrf() {
  if (generatedCsrfFallback) return generatedCsrfFallback;
  try {
    var c = global.crypto || global.msCrypto;
    if (c && typeof c.randomUUID === 'function') {
      generatedCsrfFallback = c.randomUUID();
      return generatedCsrfFallback;
    }
    if (c && typeof c.getRandomValues === 'function') {
      var bytes = new Uint8Array(16);
      c.getRandomValues(bytes);
      var hex = '';
      for (var i = 0; i < bytes.length; i++) {
        var b = bytes[i].toString(16);
        hex += b.length < 2 ? '0' + b : b;
      }
      generatedCsrfFallback = hex;
      return generatedCsrfFallback;
    }
  } catch (e) {}
  var out = '';
  for (var j = 0; j < 32; j++) {
    out += Math.floor(Math.random() * 16).toString(16);
  }
  generatedCsrfFallback = out;
  return generatedCsrfFallback;
}

function readCsrf() {
  try {
    if (window.__AG_CSRF__) return String(window.__AG_CSRF__);
    var m = document.querySelector('meta[name="csrf-token"], meta[name="csrfToken"]');
    if (m && m.getAttribute('content')) return m.getAttribute('content');
  } catch (e) {}
  return CONFIG.csrfToken || generateFallbackCsrf();
}

function syncCsrf() {
  var token = readCsrf();
  CONFIG.csrfToken = token;
  CONFIG.csrf_token = token;
  try {
    if (typeof document !== 'undefined' && document.cookie !== undefined) {
      if (token !== lastSyncedCookieToken
          || document.cookie.indexOf('csrfToken=' + token) === -1) {
        document.cookie = 'csrfToken=' + token + '; path=/; SameSite=Lax';
        document.cookie = 'csrf_token=' + token + '; path=/; SameSite=Lax';
        lastSyncedCookieToken = token;
      }
    }
  } catch (e) {}
  return token;
}

syncCsrf();

/**
 * core/endpoints.js - endpoint discovery + core origin resolution.
 *
 * Endpoints come from window.__AG_ENDPOINTS__ or the ?endpoints= query param.
 * `baseOrigin()` prefers a full injected URL, then a bare port mapped to
 * https. Also owns the CSRF header/query helpers shared with fetch-rewrite.
 */
function parseEndpointSpec(raw) {
  var out = {};
  if (!raw) return out;
  if (typeof raw === 'object') {
    for (var k in raw) { if (Object.prototype.hasOwnProperty.call(raw, k)) out[k] = String(raw[k]); }
    return out;
  }
  var s = String(raw).trim();
  if (!s) return out;
  // base64(JSON) or raw JSON
  if (s.charAt(0) === '{') {
    try { return parseEndpointSpec(JSON.parse(s)); } catch (e) {}
  }
  if (/^[A-Za-z0-9+/=]+$/.test(s) && s.length % 4 === 0) {
    try {
      var decoded = global.atob ? global.atob(s) : '';
      if (decoded && decoded.charAt(0) === '{') return parseEndpointSpec(JSON.parse(decoded));
    } catch (e) {}
  }
  // k=v,k2=v2  or k=v&k2=v2
  s.split(/[&,]/).forEach(function (pair) {
    var i = pair.indexOf('=');
    if (i > 0) {
      var k = decodeURIComponent(pair.slice(0, i).trim());
      var v = decodeURIComponent(pair.slice(i + 1).trim());
      if (k) out[k] = v;
    }
  });
  return out;
}

var ENDPOINTS = {};
try {
  ENDPOINTS = parseEndpointSpec(global.__AG_ENDPOINTS__);
  if (global.location && global.location.search) {
    var qp = new URLSearchParams(global.location.search);
    var q = qp.get('endpoints') || qp.get('ag_endpoints');
    if (q) {
      var fromQuery = parseEndpointSpec(q);
      for (var qk in fromQuery) { if (Object.prototype.hasOwnProperty.call(fromQuery, qk)) ENDPOINTS[qk] = fromQuery[qk]; }
    }
    var port = qp.get('port') || qp.get('enginePort');
    if (port) { ENDPOINTS.core_http = 'https://127.0.0.1:' + port; ENDPOINTS.enginePort = port; }
  }
} catch (e) { warn('endpoint parse', e); }
global.__AG_ENDPOINTS__ = ENDPOINTS;

function endpoint(name) {
  if (!name) return null;
  if (ENDPOINTS[name]) return ENDPOINTS[name];
  if (name === 'core' || name === 'core_http' || name === 'engine') return baseOrigin();
  return null;
}

function setEndpoint(name, value) {
  if (!name || value === undefined || value === null) return;
  ENDPOINTS[name] = String(value);
  global.__AG_ENDPOINTS__ = ENDPOINTS;
  return ENDPOINTS[name];
}

// The base origin of the core server. Prefer full injected URLs (the core
// serves ConnectRPC over TLS) over a bare port, which must map to https.
function baseOrigin() {
  if (CONFIG.engineBaseUrl) return String(CONFIG.engineBaseUrl).replace(/\/$/, '');
  if (ENDPOINTS.core) return String(ENDPOINTS.core).replace(/\/$/, '');
  if (ENDPOINTS.core_https) return String(ENDPOINTS.core_https).replace(/\/$/, '');
  if (CONFIG.apiPrefix) return String(CONFIG.apiPrefix).replace(/\/$/, '');
  if (ENDPOINTS.core_http) return String(ENDPOINTS.core_http).replace(/\/$/, '');
  if (CONFIG.enginePort) return 'https://127.0.0.1:' + CONFIG.enginePort;
  if (ENDPOINTS.enginePort) return 'https://127.0.0.1:' + ENDPOINTS.enginePort;
  return '';
}

function coreBase() {
  var p = (CONFIG.enginePort || ENDPOINTS.enginePort || (global.__APP_CONFIG__ && global.__APP_CONFIG__.enginePort) || (global.__AG_ENDPOINTS__ && global.__AG_ENDPOINTS__.enginePort) || 45157);
  return (baseOrigin() || ('https://127.0.0.1:' + p)).replace(/\/$/, '');
}

function ensureCsrf(headers) {
  try {
    if (headers && typeof headers.set === 'function'
        && typeof headers.has === 'function'
        && !headers.has('x-codeium-csrf-token')) {
      headers.set('x-codeium-csrf-token', syncCsrf());
    }
  } catch (e) {}
  return headers;
}

function appendCsrfQuery(url) {
  try {
    if (url.indexOf('csrf_token=') === -1) {
      url += (url.indexOf('?') === -1 ? '?' : '&')
          + 'csrf_token=' + encodeURIComponent(syncCsrf());
    }
  } catch (e) {}
  return url;
}

/**
 * core/resume-stream-recovery.js - Recover ConnectRPC streaming calls
 * (StreamAgentStateUpdates, JetboxSubscribeToState, etc.) after Android
 * WebViewLifecycle.pause() calls webView.pauseTimers().
 */
var activeStreamClosers = new Set();
var lastResumeTs = 0;
var lastHostResumeTs = 0;
var pendingVisibilityTimer = null;
var reconnectTimer = null;
var reconnectHideTimer = null;
var reconnectAttempt = 0;
var MAX_RECONNECT_ATTEMPTS = 12;
var INITIAL_RECONNECT_MS = 1500;
var MAX_RECONNECT_MS = 12000;
var dispatchingSyntheticOnline = false;

var origSetTimeout = typeof global.setTimeout === 'function' ? global.setTimeout.bind(global) : setTimeout;
var origClearTimeout = typeof global.clearTimeout === 'function' ? global.clearTimeout.bind(global) : clearTimeout;

function updateNetBanner(mode, text) {
  try {
    var d = global.document;
    var root = d && (d.body || d.documentElement);
    if (!d || !root || typeof d.getElementById !== 'function') return;
    if (reconnectHideTimer) {
      try { origClearTimeout(reconnectHideTimer); } catch (_) {}
      reconnectHideTimer = null;
    }
    var banner = d.getElementById('ag-net-banner');
    if (mode === 'hidden') {
      if (banner && banner.parentNode) banner.parentNode.removeChild(banner);
      return;
    }
    if (!banner) {
      banner = d.createElement('div');
      banner.id = 'ag-net-banner';
      banner.setAttribute('role', 'status');
      banner.style.cssText =
        'position:fixed;top:max(10px, var(--agy-safe-top, env(safe-area-inset-top, 0px)));left:50%;transform:translateX(-50%);' +
        'z-index:2147483004;padding:6px 12px;border-radius:999px;font:600 12px/1.2 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;' +
        'box-shadow:0 6px 20px rgba(0,0,0,0.35);pointer-events:none;transition:opacity 0.2s ease;';
      root.appendChild(banner);
    }
    if (mode === 'ok') {
      banner.style.background = 'rgba(22,163,74,0.92)';
      banner.style.color = '#ffffff';
      banner.style.border = '1px solid rgba(74,222,128,0.45)';
    } else {
      banner.style.background = 'rgba(217,119,6,0.94)';
      banner.style.color = '#ffffff';
      banner.style.border = '1px solid rgba(251,191,36,0.5)';
    }
    banner.textContent = text;
    if (mode === 'ok') {
      reconnectHideTimer = origSetTimeout(function () {
        reconnectHideTimer = null;
        var b = d.getElementById('ag-net-banner');
        if (b && b.parentNode) b.parentNode.removeChild(b);
      }, 2200);
    }
  } catch (_) {}
}

function scheduleReconnectAttempt() {
  if (reconnectTimer || reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) return;
  reconnectAttempt += 1;
  var delay = Math.min(INITIAL_RECONNECT_MS * Math.pow(1.45, reconnectAttempt - 1), MAX_RECONNECT_MS);
  var sec = Math.max(1, Math.round(delay / 1000));
  updateNetBanner('warn', 'Connection interrupted — reconnecting (' + reconnectAttempt + '/' + MAX_RECONNECT_ATTEMPTS + ', ' + sec + 's)…');
  reconnectTimer = origSetTimeout(function () {
    reconnectTimer = null;
    triggerStreamRecovery('net-reconnect', true);
    if (reconnectAttempt < MAX_RECONNECT_ATTEMPTS) {
      scheduleReconnectAttempt();
    } else {
      updateNetBanner('warn', 'Connection offline — waiting for network\u2026');
    }
  }, delay);
}

function notifyNetworkFailure() {
  if (!reconnectTimer && reconnectAttempt === 0) {
    scheduleReconnectAttempt();
  }
}

function notifyNetworkSuccess() {
  var wasRecovering = reconnectAttempt > 0 || !!reconnectTimer;
  if (reconnectTimer) {
    try { origClearTimeout(reconnectTimer); } catch (_) {}
    reconnectTimer = null;
  }
  reconnectAttempt = 0;
  if (wasRecovering) {
    updateNetBanner('ok', 'Reconnected');
    triggerStreamRecovery('net-online', false);
  }
}

// Fast-forward the 1000ms reconnect backoff right after a host resume.
try {
  global.setTimeout = function (fn, delay) {
    if (delay === 1000 && (Date.now() - lastResumeTs) < 3000) {
      delay = 40;
    }
    var args = Array.prototype.slice.call(arguments, 2);
    return origSetTimeout(function () {
      if (typeof fn === 'function') {
        fn.apply(global, args);
      }
    }, delay);
  };
} catch (e) { warn('setTimeout fast-forward', e); }

function triggerStreamRecovery(reason, force) {
  try {
    var now = Date.now();
    if (!force && (now - lastResumeTs) < 300) {
      return;
    }
    lastResumeTs = now;
    if (activeStreamClosers.size > 0) {
      console.log('[AGY bridge.core] ' + reason + ': rotating ' + activeStreamClosers.size + ' active stream(s)');
      var entries = Array.from(activeStreamClosers);
      entries.forEach(function (entry) {
        if (entry && entry.openedAt <= now) {
          activeStreamClosers.delete(entry);
          try { entry.close(); } catch (e) {}
        }
      });
    }
    dispatchingSyntheticOnline = true;
    try {
      if (typeof global.dispatchEvent === 'function' && typeof global.Event === 'function') global.dispatchEvent(new global.Event('online'));
    } catch (e) {
    } finally {
      dispatchingSyntheticOnline = false;
    }
    try { if (typeof global.dispatchEvent === 'function' && typeof global.Event === 'function') global.dispatchEvent(new global.Event('focus')); } catch (e) {}
  } catch (e) { warn('triggerStreamRecovery', e); }
}

try {
  var bindTarget = typeof origAddEventListener === 'function'
    ? origAddEventListener
    : (typeof global.addEventListener === 'function' ? global.addEventListener.bind(global) : null);
  if (bindTarget) {
    bindTarget('agy:host-resume', function () {
      lastHostResumeTs = Date.now();
      if (pendingVisibilityTimer) {
        try { origClearTimeout(pendingVisibilityTimer); } catch (e) {}
        pendingVisibilityTimer = null;
      }
      triggerStreamRecovery('agy:host-resume', true);
    });
    bindTarget('offline', notifyNetworkFailure);
    bindTarget('online', function () {
      if (dispatchingSyntheticOnline) return;
      notifyNetworkSuccess();
    });
  }
  if (global.document && global.document.addEventListener) {
    global.document.addEventListener('visibilitychange', function () {
      if (global.document.visibilityState === 'visible') {
        if (pendingVisibilityTimer) {
          try { origClearTimeout(pendingVisibilityTimer); } catch (e) {}
        }
        pendingVisibilityTimer = origSetTimeout(function () {
          pendingVisibilityTimer = null;
          if ((Date.now() - lastHostResumeTs) > 500) {
            triggerStreamRecovery('visibilitychange:visible', false);
          }
        }, 150);
      }
    });
  }
} catch (e) { warn('resume listeners', e); }

function isStreamingRpc(pathOrUrl) {
  if (!pathOrUrl) return false;
  var s = String(pathOrUrl);
  return (s.indexOf('/exa.') !== -1 || s.indexOf('/jetski.') !== -1 || s.indexOf('Service/') !== -1)
      && (s.indexOf('Stream') !== -1 || s.indexOf('Subscribe') !== -1);
}

function isLoopbackRpcUrl(url) {
  if (!url) return false;
  var s = String(url);
  return /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?\//i.test(s) && isStreamingRpc(s);
}

function shouldSniffStream(urlStr) {
  if (!urlStr) return true;
  return urlStr.indexOf('StreamAgentStateUpdates') !== -1
    || urlStr.indexOf('Subscribe') !== -1
    || urlStr.indexOf('Summaries') !== -1
    || urlStr.indexOf('Cascade') !== -1
    || urlStr.indexOf('Trajectory') !== -1
    || urlStr.indexOf('AgentState') !== -1;
}

function wrapStreamingFetch(origFetch, url, opts) {
  var callerSignal = (opts && opts.signal) || (url && typeof url === 'object' && url.signal) || null;
  var streamCtrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
  var resolveResume = null;
  var resumeInterrupter = new Promise(function (resolve) {
    resolveResume = resolve;
  });
  var closedByResume = false;
  var realReader = null;
  var streamUrlStr = String((url && typeof url === 'object' && url.url) || url || '');
  var sniffChunks = [];
  var sniffLen = 0;
  var pendingSniffQueue = [];
  var sniffTimer = 0;
  var MAX_SNIFF_FRAME_BYTES = 512 * 1024;
  var sniffDisabled = !shouldSniffStream(streamUrlStr);
  var textDecoder = typeof TextDecoder !== 'undefined' ? new TextDecoder('utf-8') : null;
  var entry = {
    openedAt: Date.now(),
    close: closeOnResume
  };

  function flattenSniffChunks() {
    if (sniffChunks.length === 0) return null;
    if (sniffChunks.length === 1) return sniffChunks[0];
    var merged = new Uint8Array(sniffLen);
    var pos = 0;
    for (var i = 0; i < sniffChunks.length; i++) {
      merged.set(sniffChunks[i], pos);
      pos += sniffChunks[i].byteLength;
    }
    sniffChunks = [merged];
    return merged;
  }

  function disableSniffing() {
    sniffDisabled = true;
    sniffChunks = [];
    sniffLen = 0;
    pendingSniffQueue.length = 0;
  }

  function consumeSniffBytes() {
    while (sniffLen >= 5) {
      var head = sniffChunks[0];
      var b0, b1, b2, b3, b4;
      if (head.byteLength >= 5) {
        b0 = head[0];
        b1 = head[1];
        b2 = head[2];
        b3 = head[3];
        b4 = head[4];
      } else {
        head = flattenSniffChunks();
        if (!head || head.byteLength < 5) return;
        b0 = head[0];
        b1 = head[1];
        b2 = head[2];
        b3 = head[3];
        b4 = head[4];
      }
      if ((b0 & ~0x83) !== 0) {
        disableSniffing();
        return;
      }
      var len = ((b1 << 24) >>> 0) + (b2 << 16) + (b3 << 8) + b4;
      if (len > MAX_SNIFF_FRAME_BYTES) {
        disableSniffing();
        return;
      }
      if (sniffLen < 5 + len) break;
      var buf = flattenSniffChunks();
      if (!buf) return;
      if ((b0 & 0x01) === 0 && len > 2) {
        var slice = buf.subarray(5, 5 + len);
        if ((b0 & 0x80) !== 0) {
          var trailerText = textDecoder.decode(slice);
          if (/grpc-status:\s*8(?:\r|\n|$)/i.test(trailerText) && typeof global.__agQuotaDetected === 'function') {
            var gm = trailerText.match(/grpc-message:\s*([^\r\n]+)/i);
            var qmsg = gm ? gm[1].trim() : 'Quota exceeded';
            try { qmsg = decodeURIComponent(qmsg); } catch (_) {}
            global.__agQuotaDetected({ code: 'resource_exhausted', message: qmsg || 'Quota exceeded' });
          }
        } else if (slice[0] === 123) {
          var jsonStr = textDecoder.decode(slice);
          dispatchSniffedJson(jsonStr, (b0 & 0x02) !== 0);
        }
      }
      var remaining = buf.byteLength - (5 + len);
      if (remaining > 0) {
        var tail = buf.slice(5 + len);
        sniffChunks = [tail];
        sniffLen = remaining;
      } else {
        sniffChunks = [];
        sniffLen = 0;
      }
    }
  }

  function sniffConnectChunk(chunk) {
    if (sniffDisabled || !chunk || !chunk.byteLength || !textDecoder) return;
    try {
      if (sniffLen + chunk.byteLength > MAX_SNIFF_FRAME_BYTES * 2) {
        disableSniffing();
        return;
      }
      sniffChunks.push(chunk);
      sniffLen += chunk.byteLength;
      consumeSniffBytes();
    } catch (_) {
      disableSniffing();
    }
  }

  function flushSniffQueue() {
    sniffTimer = 0;
    if (sniffDisabled || pendingSniffQueue.length === 0) {
      pendingSniffQueue.length = 0;
      return;
    }
    var batch = pendingSniffQueue.splice(0, pendingSniffQueue.length);
    for (var i = 0; i < batch.length; i++) {
      if (sniffDisabled) break;
      sniffConnectChunk(batch[i]);
    }
  }

  function enqueueSniffChunk(chunk) {
    if (sniffDisabled || !chunk || !chunk.byteLength || !textDecoder) return;
    pendingSniffQueue.push(chunk);
    if (!sniffTimer) {
      sniffTimer = origSetTimeout(flushSniffQueue, 0);
    }
  }

  function dispatchSniffedJson(jsonStr, isEndStream) {
    try {
      if (!isEndStream
          && jsonStr.indexOf('"conversationId"') === -1
          && jsonStr.indexOf('"summaries"') === -1
          && jsonStr.indexOf('"trajectorySummaries"') === -1) {
        return;
      }
      var obj = JSON.parse(jsonStr);
      if (!obj || typeof obj !== 'object') return;
      if (isEndStream && obj.error) {
        var code = String(obj.error.code || '').toLowerCase();
        var msg = String(obj.error.message || '');
        if (code === 'resource_exhausted' || /quota|rate.?limit|429/i.test(msg)) {
          if (typeof global.__agQuotaDetected === 'function') {
            global.__agQuotaDetected({ code: code || 'resource_exhausted', message: msg });
          }
        }
        return;
      }
      var upd = obj.update || obj;
      if (upd && typeof upd.conversationId === 'string' && upd.status !== undefined) {
        if (typeof global.__AGY_NOTIFY_AGENT_STATE__ === 'function') {
          global.__AGY_NOTIFY_AGENT_STATE__(upd);
        }
      }
      if (obj.summaries || (obj.trajectorySummaries && typeof obj.trajectorySummaries === 'object')) {
        var mapObj = obj.summaries || obj.trajectorySummaries;
        var pairs = Array.isArray(mapObj) ? mapObj : Object.keys(mapObj).map(function (k) { return [k, mapObj[k]]; });
        if (pairs.length && typeof global.__AGY_NOTIFY_SUMMARIES__ === 'function') {
          global.__AGY_NOTIFY_SUMMARIES__(pairs);
        }
      }
    } catch (_) {}
  }

  var cleanedUp = false;
  function cleanupStream(flushSniff) {
    if (cleanedUp) return;
    cleanedUp = true;
    if (flushSniff && !sniffDisabled && pendingSniffQueue.length > 0) {
      flushSniffQueue();
    }
    activeStreamClosers.delete(entry);
    if (callerSignal && typeof callerSignal.removeEventListener === 'function') {
      try { callerSignal.removeEventListener('abort', onCallerAbort); } catch (_) {}
    }
    if (sniffTimer) {
      try { origClearTimeout(sniffTimer); } catch (_) {}
      sniffTimer = 0;
    }
    pendingSniffQueue.length = 0;
    sniffChunks = [];
    sniffLen = 0;
  }

  function resolveResumeOnce() {
    if (resolveResume) {
      var r = resolveResume;
      resolveResume = null;
      try { r({ done: true, value: undefined }); } catch (e) {}
    }
  }

  function onCallerAbort() {
    cleanupStream(false);
    if (streamCtrl) {
      try { streamCtrl.abort(callerSignal && callerSignal.reason); } catch (e) {}
    }
    resolveResumeOnce();
  }

  function closeOnResume() {
    closedByResume = true;
    cleanupStream(false);
    resolveResumeOnce();
    if (realReader) {
      try { realReader.cancel('agy:host-resume'); } catch (e) {}
    }
    if (streamCtrl) {
      try { streamCtrl.abort(); } catch (e) {}
    }
  }

  if (callerSignal) {
    if (callerSignal.aborted) {
      onCallerAbort();
    } else if (callerSignal.addEventListener) {
      callerSignal.addEventListener('abort', onCallerAbort, { once: true });
    }
  }

  activeStreamClosers.add(entry);

  var fetchOpts = {};
  if (opts) {
    for (var k in opts) {
      if (Object.prototype.hasOwnProperty.call(opts, k)) fetchOpts[k] = opts[k];
    }
  }
  if (streamCtrl) {
    fetchOpts.signal = streamCtrl.signal;
  }

  return origFetch(url, fetchOpts).then(function (response) {
    if (!response || !response.body || typeof response.body.getReader !== 'function' || typeof ReadableStream === 'undefined') {
      cleanupStream(false);
      return response;
    }
    var realBody = response.body;
    var wrappedStream = new ReadableStream({
      start: function () {
        realReader = realBody.getReader();
      },
      pull: function (controller) {
        if (closedByResume) {
          cleanupStream(false);
          controller.close();
          return Promise.resolve();
        }
        return Promise.race([realReader.read(), resumeInterrupter]).then(function (res) {
          if (!res || res.done || closedByResume) {
            cleanupStream(!closedByResume);
            controller.close();
          } else {
            controller.enqueue(res.value);
            enqueueSniffChunk(res.value);
          }
        }).catch(function (err) {
          cleanupStream(false);
          if (closedByResume) {
            controller.close();
          } else {
            controller.error(err);
          }
        });
      },
      cancel: function (reason) {
        cleanupStream(false);
        if (realReader) {
          try { return realReader.cancel(reason); } catch (e) {}
        }
      }
    });

    try {
      return new Response(wrappedStream, {
        status: response.status,
        statusText: response.statusText,
        headers: response.headers
      });
    } catch (e) {
      try {
        Object.defineProperty(response, 'body', {
          get: function () { return wrappedStream; },
          configurable: true
        });
      } catch (e2) {}
      return response;
    }
  }).catch(function (err) {
    cleanupStream(false);
    throw err;
  });
}

/**
 * core/boot-auth-cache.js - Stale-While-Revalidate cache for boot ConnectRPC calls.
 *
 * Supports both gRPC-Web JSON (`application/grpc-web+json`, 5-byte framed) and
 * plain JSON (`application/json`). Caches `GetAuthStatus` (gated on local
 * `HasAuthToken`), `GetMendelFlags`, `GetLocalUserInfo`, and
 * `GetServerConfiguration` (version-tagged by appVersionCode + coreVersion) so
 * warm launches resolve `lce()` and auth state immediately and revalidate in
 * the background.
 */
var BOOT_AUTH_KEY = 'agy_boot_auth_status_v1';
var BOOT_MENDEL_KEY = 'agy_boot_mendel_v2';
var BOOT_MENDEL_LEGACY_KEY = 'agy_boot_mendel_v1';
var BOOT_USERINFO_KEY = 'agy_boot_userinfo_v1';
var BOOT_SERVERCFG_KEY = 'agy_boot_servercfg_v1';
var BOOT_AUTH_TTL_MS = 7 * 24 * 60 * 60 * 1000;
var BOOT_AUTH_RELOAD_KEY = 'agy_boot_auth_reload_ts';
var BOOT_AUTH_RELOAD_COOLDOWN_MS = 30 * 1000;

var sessionHasToken = false;
var servedMap = {
  GetAuthStatus: false,
  GetMendelFlags: false,
  GetLocalUserInfo: false,
  GetServerConfiguration: false
};

function getAppVerTag() {
  var verCode = (typeof CONFIG !== 'undefined' && CONFIG && CONFIG.appVersionCode != null)
    ? String(CONFIG.appVersionCode) : '';
  var coreVer = (typeof CONFIG !== 'undefined' && CONFIG && CONFIG.coreVersion != null)
    ? String(CONFIG.coreVersion) : '';
  return verCode + '_' + coreVer;
}

function removeCacheKey(key) {
  try {
    if (global.localStorage && typeof global.localStorage.removeItem === 'function') {
      global.localStorage.removeItem(key);
    }
  } catch (_) {}
}

function clearBootAuthCache() {
  removeCacheKey(BOOT_AUTH_KEY);
  removeCacheKey(BOOT_MENDEL_KEY);
  removeCacheKey(BOOT_MENDEL_LEGACY_KEY);
}

global.__agClearBootAuthCache = clearBootAuthCache;

function isBootRpcUrl(url, methodName) {
  if (!url) return false;
  var s = String(url);
  var re = new RegExp(
    '(?:^|/)(?:exa\\.language_server_pb\\.LanguageServerService/|LanguageServerService/)'
      + methodName + '(?:[?#]|$)',
    'i'
  );
  return re.test(s);
}

function isAuthInvalidatingRpcUrl(url) {
  if (!url) return false;
  var s = String(url);
  return /(?:\/|^)(?:exa\.|jetski\.|[^?#]*Service\/)[^?#]*(?:Logout|SignOut|ClearAuth|RevokeAuth|SwitchAccount|DeleteAllUserData)(?:[?#]|$)/i.test(s);
}

function encodeUtf8(str) {
  var TE = global.TextEncoder || (typeof TextEncoder === 'function' ? TextEncoder : null);
  if (TE) {
    return new TE().encode(str);
  }
  var utf8 = unescape(encodeURIComponent(str));
  var out = new Uint8Array(utf8.length);
  for (var i = 0; i < utf8.length; i++) {
    out[i] = utf8.charCodeAt(i);
  }
  return out;
}

function decodeUtf8(bytes) {
  var TD = global.TextDecoder || (typeof TextDecoder === 'function' ? TextDecoder : null);
  if (TD) {
    return new TD('utf-8').decode(bytes);
  }
  var raw = '';
  var chunk = 0x2000;
  for (var i = 0; i < bytes.length; i += chunk) {
    raw += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return decodeURIComponent(escape(raw));
}

function bytesToBase64(bytes) {
  var btoaFn = global.btoa || (typeof btoa === 'function' ? btoa : null);
  if (!btoaFn) return null;
  var bin = '';
  var chunk = 0x2000;
  for (var i = 0; i < bytes.length; i += chunk) {
    bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoaFn(bin);
}

function base64ToBytes(b64) {
  var atobFn = global.atob || (typeof atob === 'function' ? atob : null);
  if (!atobFn) return null;
  var bin = atobFn(b64);
  var out = new Uint8Array(bin.length);
  for (var i = 0; i < bin.length; i++) {
    out[i] = bin.charCodeAt(i);
  }
  return out;
}

function parseRpcPayload(bytes, contentType) {
  try {
    if (!bytes || !bytes.length) return null;
    var isGrpc = typeof contentType === 'string'
      && contentType.toLowerCase().indexOf('grpc-web') !== -1;
    if (!isGrpc) {
      var plainText = decodeUtf8(bytes);
      return { json: JSON.parse(plainText), isGrpcWeb: false, plainText: plainText };
    }
    var pos = 0;
    var dataJson = null;
    var hasOkTrailer = false;
    while (pos < bytes.length) {
      if (pos + 5 > bytes.length) return null;
      var flags = bytes[pos];
      if ((flags & 1) !== 0) return null;
      var len = ((bytes[pos + 1] << 24)
        | (bytes[pos + 2] << 16)
        | (bytes[pos + 3] << 8)
        | bytes[pos + 4]) >>> 0;
      pos += 5;
      if (pos + len > bytes.length) return null;
      var frameBytes = bytes.subarray(pos, pos + len);
      pos += len;
      if ((flags & 0x80) !== 0) {
        var trailerText = decodeUtf8(frameBytes);
        if (/grpc-status:\s*0(?:\r|\n|$)/i.test(trailerText)) {
          hasOkTrailer = true;
        } else if (/grpc-status:/i.test(trailerText)) {
          return null;
        }
      } else if (dataJson === null) {
        dataJson = JSON.parse(decodeUtf8(frameBytes));
      }
    }
    if (!hasOkTrailer || dataJson === null) return null;
    return { json: dataJson, isGrpcWeb: true };
  } catch (_) {
    return null;
  }
}

function readResponseBytes(resp) {
  try {
    if (!resp || !resp.ok || typeof resp.clone !== 'function') {
      return Promise.resolve(null);
    }
    var cloned = resp.clone();
    if (typeof cloned.arrayBuffer === 'function') {
      return cloned.arrayBuffer().then(function (buf) {
        return new Uint8Array(buf);
      }).catch(function () { return null; });
    }
    if (typeof cloned.text === 'function') {
      return cloned.text().then(function (txt) {
        return encodeUtf8(txt);
      }).catch(function () { return null; });
    }
    return Promise.resolve(null);
  } catch (_) {
    return Promise.resolve(null);
  }
}

function makeCachedRpcResponse(entry) {
  var ct = entry.contentType || 'application/json';
  var bytes = entry.encoding === 'base64' ? base64ToBytes(entry.body) : null;
  if (typeof global.Response === 'function') {
    var init = {
      status: 200,
      statusText: 'OK',
      headers: { 'content-type': ct }
    };
    return bytes
      ? new global.Response(bytes, init)
      : new global.Response(entry.body, init);
  }
  var bufBytes = bytes || encodeUtf8(entry.body);
  return {
    ok: true,
    status: 200,
    statusText: 'OK',
    headers: {
      get: function (name) {
        return String(name || '').toLowerCase() === 'content-type' ? ct : null;
      }
    },
    arrayBuffer: function () {
      return Promise.resolve(
        bufBytes.buffer.slice(bufBytes.byteOffset, bufBytes.byteOffset + bufBytes.byteLength)
      );
    },
    text: function () {
      return Promise.resolve(bytes ? decodeUtf8(bytes) : entry.body);
    },
    json: function () {
      return Promise.resolve(JSON.parse(bytes ? decodeUtf8(bytes) : entry.body));
    },
    clone: function () { return makeCachedRpcResponse(entry); }
  };
}

function readBootCacheEntry(spec) {
  try {
    if (spec.key === BOOT_MENDEL_KEY) {
      removeCacheKey(BOOT_MENDEL_LEGACY_KEY);
    }
    if (!global.localStorage || typeof global.localStorage.getItem !== 'function') {
      return null;
    }
    var raw = global.localStorage.getItem(spec.key);
    if (!raw) return null;
    var parsed = JSON.parse(raw);
    var now = Date.now();
    if (!parsed || typeof parsed.ts !== 'number' || typeof parsed.body !== 'string') {
      removeCacheKey(spec.key);
      return null;
    }
    if ((now - parsed.ts) > BOOT_AUTH_TTL_MS || parsed.ts > (now + 60000)) {
      removeCacheKey(spec.key);
      return null;
    }
    if (spec.requiresAppVer && parsed.appVer !== getAppVerTag()) {
      removeCacheKey(spec.key);
      return null;
    }
    var ct = typeof parsed.contentType === 'string' && parsed.contentType
      ? parsed.contentType
      : 'application/json';
    var encoding = parsed.encoding === 'base64' ? 'base64' : 'utf8';
    var bytes = encoding === 'base64' ? base64ToBytes(parsed.body) : encodeUtf8(parsed.body);
    var decoded = parseRpcPayload(bytes, ct);
    if (!decoded || !spec.validate(decoded.json)) {
      removeCacheKey(spec.key);
      return null;
    }
    return {
      ts: parsed.ts,
      appVer: parsed.appVer || '',
      contentType: ct,
      encoding: encoding,
      body: parsed.body
    };
  } catch (_) {
    removeCacheKey(spec.key);
    return null;
  }
}

function storeBootCacheEntry(spec, bytes, parsed, contentType) {
  try {
    if (!global.localStorage || typeof global.localStorage.setItem !== 'function') {
      return null;
    }
    var encoding = parsed.isGrpcWeb ? 'base64' : 'utf8';
    var bodyStr = parsed.isGrpcWeb ? bytesToBase64(bytes) : parsed.plainText;
    if (typeof bodyStr !== 'string') return null;
    var record = {
      ts: Date.now(),
      contentType: contentType || 'application/json',
      encoding: encoding,
      body: bodyStr
    };
    if (spec.requiresAppVer) {
      record.appVer = getAppVerTag();
    }
    global.localStorage.setItem(spec.key, JSON.stringify(record));
    return bodyStr;
  } catch (_) {
    return null;
  }
}

function isTransientAuthFailure(json) {
  var ar = json && json.authResult;
  if (!ar || typeof ar !== 'object') return false;
  var fields = [ar.error, ar.errorMessage, ar.message, ar.reason, ar.status, ar.errorCode];
  for (var i = 0; i < fields.length; i++) {
    if (typeof fields[i] === 'string'
        && /network|timeout|deadline|unavailable|dns|lookup|dial|eof|reset|refused|offline|unreachable|502|503|504/i.test(fields[i])) {
      return true;
    }
  }
  return false;
}

function handleBootAuthInvalidated() {
  clearBootAuthCache();
  try {
    if (typeof global.__agOnBootAuthInvalidated === 'function') {
      global.__agOnBootAuthInvalidated();
      return;
    }
    if (global.location && typeof global.location.reload === 'function') {
      var now = Date.now();
      try {
        if (global.sessionStorage && typeof global.sessionStorage.getItem === 'function') {
          var prev = Number(global.sessionStorage.getItem(BOOT_AUTH_RELOAD_KEY) || '0');
          if (prev > 0 && (now - prev) < BOOT_AUTH_RELOAD_COOLDOWN_MS) {
            return;
          }
          if (typeof global.sessionStorage.setItem === 'function') {
            global.sessionStorage.setItem(BOOT_AUTH_RELOAD_KEY, String(now));
          }
        }
      } catch (_) {}
      global.location.reload();
    }
  } catch (_) {}
}

function writeBootCacheFromResponse(spec, resp) {
  var ct = (resp && resp.headers && typeof resp.headers.get === 'function' && resp.headers.get('content-type'))
    || 'application/json';
  return readResponseBytes(resp).then(function (bytes) {
    if (!bytes) return;
    var parsed = parseRpcPayload(bytes, ct);
    if (!parsed) return;
    if (spec.validate(parsed.json)) {
      storeBootCacheEntry(spec, bytes, parsed, ct);
    } else if (spec.isExplicitlyInvalid && spec.isExplicitlyInvalid(parsed.json)) {
      removeCacheKey(spec.key);
    }
  });
}

function revalidateBootRpcInBackground(spec, doRealFetch, servedBody) {
  Promise.resolve().then(doRealFetch).then(function (resp) {
    if (!resp || !resp.ok) return;
    var ct = (resp.headers && typeof resp.headers.get === 'function' && resp.headers.get('content-type'))
      || 'application/json';
    return readResponseBytes(resp).then(function (bytes) {
      if (!bytes) return;
      var parsed = parseRpcPayload(bytes, ct);
      if (!parsed) return;
      if (spec.validate(parsed.json)) {
        var storedBody = storeBootCacheEntry(spec, bytes, parsed, ct);
        if (typeof spec.onBackgroundUpdated === 'function' && servedBody && storedBody && storedBody !== servedBody) {
          spec.onBackgroundUpdated();
        }
      } else {
        if (spec.isExplicitlyInvalid && spec.isExplicitlyInvalid(parsed.json)) {
          removeCacheKey(spec.key);
        }
        if (spec.onBackgroundInvalid) {
          spec.onBackgroundInvalid(parsed.json);
        }
      }
    });
  }).catch(function () {});
}

function observeHasAuthTokenResponse(resp) {
  var ct = (resp && resp.headers && typeof resp.headers.get === 'function' && resp.headers.get('content-type'))
    || 'application/json';
  return readResponseBytes(resp).then(function (bytes) {
    if (!bytes) return;
    var parsed = parseRpcPayload(bytes, ct);
    if (!parsed || !parsed.json || typeof parsed.json !== 'object') return;
    sessionHasToken = !!parsed.json.hasToken;
    if (parsed.json.hasToken === false) {
      clearBootAuthCache();
    }
  }).catch(function () {});
}

var BOOT_CACHE_SPECS = [
  {
    method: 'GetAuthStatus',
    key: BOOT_AUTH_KEY,
    requiresSessionToken: true,
    requiresAppVer: false,
    validate: function (json) {
      return !!(json && json.authResult && json.authResult.hasValidAuth === true);
    },
    isExplicitlyInvalid: function (json) {
      return !!(json && json.authResult && json.authResult.hasValidAuth === false && !isTransientAuthFailure(json));
    },
    onBackgroundInvalid: function (json) {
      if (json && json.authResult && json.authResult.hasValidAuth === false && !isTransientAuthFailure(json)) {
        handleBootAuthInvalidated();
      }
    }
  },
  {
    method: 'GetMendelFlags',
    key: BOOT_MENDEL_KEY,
    requiresSessionToken: false,
    requiresAppVer: true,
    validate: function (json) {
      return !!(
        json && typeof json === 'object'
        && json.experimentConfig
        && Array.isArray(json.experimentConfig.experiments)
        && json.experimentConfig.experiments.length > 0
      );
    },
    isExplicitlyInvalid: function (json) {
      return !!(
        json && typeof json === 'object'
        && json.experimentConfig
        && (!Array.isArray(json.experimentConfig.experiments) || json.experimentConfig.experiments.length === 0)
      );
    },
    onBackgroundUpdated: function () {
      try {
        if (typeof global.__agRefreshMendelFlags === 'function') {
          global.__agRefreshMendelFlags();
        }
      } catch (_) {}
    }
  },
  {
    method: 'GetLocalUserInfo',
    key: BOOT_USERINFO_KEY,
    requiresSessionToken: false,
    requiresAppVer: true,
    validate: function (json) {
      return !!(json && typeof json.homeDirUri === 'string' && json.homeDirUri.length > 0);
    }
  },
  {
    method: 'GetServerConfiguration',
    key: BOOT_SERVERCFG_KEY,
    requiresSessionToken: false,
    requiresAppVer: true,
    validate: function (json) {
      return !!(json && json.config && typeof json.config === 'object');
    }
  }
];

function handleBootAuthFetch(urlStr, doRealFetch) {
  if (isAuthInvalidatingRpcUrl(urlStr)) {
    clearBootAuthCache();
    return doRealFetch();
  }
  if (isBootRpcUrl(urlStr, 'HasAuthToken')) {
    return doRealFetch().then(function (resp) {
      if (!resp || !resp.ok) return resp;
      return observeHasAuthTokenResponse(resp).then(function () {
        return resp;
      });
    });
  }
  for (var i = 0; i < BOOT_CACHE_SPECS.length; i++) {
    var spec = BOOT_CACHE_SPECS[i];
    if (!isBootRpcUrl(urlStr, spec.method)) continue;

    if (!servedMap[spec.method] && (!spec.requiresSessionToken || sessionHasToken)) {
      var cached = readBootCacheEntry(spec);
      if (cached) {
        servedMap[spec.method] = true;
        try {
          console.info('[AGY Startup] SWR cache hit: ' + spec.method);
        } catch (_) {}
        revalidateBootRpcInBackground(spec, doRealFetch, cached.body);
        return Promise.resolve(makeCachedRpcResponse(cached));
      }
    }
    return (function (s) {
      return doRealFetch().then(function (resp) {
        if (!resp || !resp.ok) return resp;
        return writeBootCacheFromResponse(s, resp).then(function () {
          return resp;
        });
      });
    })(spec);
  }
  return null;
}

/**
 * core/fetch-rewrite.js - file:// WebView -> core origin fetch rewrite.
 *
 * Combines ConnectRPC file:// origin rewriting, cold-boot /voice/health retries,
 * non-idempotent POST replay safety (PR #24), and streaming resume recovery (PR #34).
 */
var RPC_MARKERS = ['exa.language_server_pb.', 'exa.host_bridge_pb.', '/exa.', '/jetski.'];

function isVoiceHealthUrl(url) {
  if (!url) return false;
  var s = String(url);
  if (/^(blob|data|wss?|chrome-extension):/i.test(s)) return false;
  if (/^https?:/i.test(s)) {
    try {
      var parsed = new URL(s);
      if (parsed.hostname !== '127.0.0.1' && parsed.hostname !== 'localhost') return false;
      return parsed.pathname === '/voice/health';
    } catch (_) {
      return false;
    }
  }
  return /^\/?voice\/health(?:[?#]|$)/i.test(s);
}

// RPC path (no leading slash) when `url` is a file:// or relative ConnectRPC
// URL; null for anything else (http(s), blob, data, static assets).
function rpcPathFrom(url) {
  if (!url) return null;
  var s = String(url);
  if (/^(https?|blob|data|wss?|chrome-extension):/i.test(s)) return null;
  var best = -1;
  for (var i = 0; i < RPC_MARKERS.length; i++) {
    var at = s.indexOf(RPC_MARKERS[i]);
    if (at >= 0 && (best === -1 || at < best)) best = at;
  }
  if (best === -1) return null;
  return s.slice(best).replace(/^\/+/, '') || null;
}

function isLoopbackConnectRpcUrl(url) {
  if (!url) return false;
  var s = String(url);
  return /^https?:\/\/(?:127\.0\.0\.1|localhost)(?::\d+)?\/.*(?:exa\.language_server_pb\.|exa\.host_bridge_pb\.|\/exa\.|\/jetski\.)/i.test(s);
}

function isRetrySafeCall(url, opts, isStream) {
  var method = String((opts && opts.method) || (url && typeof url === 'object' && url.method) || 'GET').toUpperCase();
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return true;
  if (isStream) return true;
  // Read-only ConnectRPC queries (all sent over HTTP POST) that are safe to retry on cold-boot socket errors.
  var u = String((url && typeof url === 'object' && url.url) || url || '');
  return /\/(?:Get|List|Check|Has|Heartbeat|Stream|Subscribe)[A-Za-z0-9_]*(?:[?#]|$)/.test(u);
}

function isAbortedError(err, opts) {
  if (opts && opts.signal && opts.signal.aborted) return true;
  if (!err) return false;
  return err.name === 'AbortError' || (typeof err.message === 'string' && err.message.indexOf('aborted') !== -1);
}

function installFetchRewrite() {
  if (global.__AG_FETCH_REWRITE__ || typeof global.fetch !== 'function') return;
  var origFetch = global.fetch.bind(global);
  var schedule = typeof origSetTimeout === 'function' ? origSetTimeout : setTimeout;

  function parseGrpcWebQuotaTrailer(bytes) {
    try {
      if (!bytes || bytes.length < 5) return null;
      var TD = global.TextDecoder || (typeof TextDecoder === 'function' ? TextDecoder : null);
      if (!TD) return null;
      var td = new TD('utf-8');
      var pos = 0;
      while (pos + 5 <= bytes.length) {
        var flags = bytes[pos];
        if ((flags & 1) !== 0) return null;
        var len = ((bytes[pos + 1] << 24) | (bytes[pos + 2] << 16) | (bytes[pos + 3] << 8) | bytes[pos + 4]) >>> 0;
        pos += 5;
        if (pos + len > bytes.length) return null;
        if ((flags & 0x80) !== 0) {
          var trailerText = td.decode(bytes.subarray(pos, pos + len));
          if (/grpc-status:\s*8(?:\r|\n|$)/i.test(trailerText)) {
            var m = trailerText.match(/grpc-message:\s*([^\r\n]+)/i);
            var msg = m ? m[1].trim() : 'Quota exceeded';
            try { msg = decodeURIComponent(msg); } catch (_) {}
            return { code: 'resource_exhausted', message: msg };
          }
        }
        pos += len;
      }
    } catch (_) {}
    return null;
  }

  function maybeInspectQuotaResponse(urlOrReq, resp) {
    try {
      if (!resp || !resp.ok || typeof resp.clone !== 'function') return;
      if (typeof global.__agReportModelQuota !== 'function') return;
      var urlStr = typeof urlOrReq === 'string'
        ? urlOrReq
        : (urlOrReq && typeof urlOrReq.url === 'string' ? urlOrReq.url : '');
      if (!urlStr) return;
      var lower = urlStr.toLowerCase();
      if (
        lower.indexOf('retrieveuserquotasummary') === -1 &&
        lower.indexOf('getuserquotasummary') === -1 &&
        lower.indexOf('getuserstatus') === -1 &&
        lower.indexOf('getcommandmodelconfigs') === -1
      ) {
        return;
      }
      var sourceHint = lower.indexOf('quotasummary') !== -1 ? 'summary' : 'models';
      var ct = resp.headers && resp.headers.get ? (resp.headers.get('content-type') || '') : '';
      var ctLower = ct.toLowerCase();
      if (ct && ctLower.indexOf('json') === -1) return;
      if (ctLower.indexOf('grpc-web') !== -1 && typeof readResponseBytes === 'function' && typeof parseRpcPayload === 'function') {
        readResponseBytes(resp).then(function (bytes) {
          if (!bytes) return;
          var parsed = parseRpcPayload(bytes, ct);
          if (parsed && parsed.json && typeof global.__agReportModelQuota === 'function') {
            global.__agReportModelQuota(parsed.json, sourceHint);
          }
        }).catch(function () {});
        return;
      }
      resp.clone().json().then(function (data) {
        if (data && typeof global.__agReportModelQuota === 'function') {
          global.__agReportModelQuota(data, sourceHint);
        }
      }).catch(function () {});
    } catch (_) {}
  }

  function extractQuotaErrorDetails(data) {
    var out = { resetAtMs: 0, retryAfterMs: 0, modelName: '' };
    try {
      var details = (data && Array.isArray(data.details)) ? data.details : [];
      for (var i = 0; i < details.length; i++) {
        var d = details[i];
        if (!d || typeof d !== 'object') continue;
        var meta = d.metadata && typeof d.metadata === 'object' ? d.metadata : null;
        if (meta) {
          if (!out.modelName && meta.model) out.modelName = String(meta.model);
          var rawTs = meta.quotaResetTimeStamp || meta.quotaResetUTCTimestamp || meta.resetTimestamp;
          if (rawTs && !out.resetAtMs) {
            var ts = Date.parse(String(rawTs));
            if (isFinite(ts) && ts > Date.now()) out.resetAtMs = ts;
          }
          var rawDelay = meta.quotaResetDelay || d.retryDelay;
          if (rawDelay && !out.retryAfterMs) {
            var dm = String(rawDelay).match(/^(\d+(?:\.\d+)?)s$/i);
            if (dm) out.retryAfterMs = Math.round(parseFloat(dm[1]) * 1000);
          }
        }
      }
    } catch (_) {}
    return out;
  }

  function maybeInspectQuotaErrorResponse(resp, isStream) {
    try {
      if (isStream) return;
      if (!resp || typeof resp.clone !== 'function' || typeof global.__agQuotaDetected !== 'function') return;
      if (resp.status === 429) return;
      var clRaw = resp.headers && resp.headers.get ? resp.headers.get('content-length') : null;
      if (clRaw !== null && clRaw !== '') {
        var clNum = Number(clRaw);
        if (isFinite(clNum) && clNum > 65536) return;
      }
      var ct = resp.headers && resp.headers.get ? (resp.headers.get('content-type') || '') : '';
      var ctLower = ct.toLowerCase();
      if (ct && ctLower.indexOf('json') === -1 && ctLower.indexOf('grpc-web') === -1) return;
      if (ctLower.indexOf('grpc-web') !== -1 && typeof readResponseBytes === 'function') {
        var grpcStatus = resp.headers && resp.headers.get ? resp.headers.get('grpc-status') : null;
        if (grpcStatus === '0') return;
        readResponseBytes(resp).then(function (bytes) {
          if (!bytes || typeof global.__agQuotaDetected !== 'function') return;
          var trailerQuota = parseGrpcWebQuotaTrailer(bytes);
          if (trailerQuota) {
            global.__agQuotaDetected({
              code: trailerQuota.code,
              message: trailerQuota.message,
              retryAfterMs: parseRetryAfterMs(resp)
            });
            return;
          }
          if (typeof parseRpcPayload === 'function') {
            var parsed = parseRpcPayload(bytes, ct);
            var data = parsed && parsed.json;
            if (data && typeof data === 'object') {
              var code = String(data.code || data.error || data.status || '').toLowerCase();
              if (code === 'resource_exhausted' || code === 'quota_exceeded' || code === 'rate_limit_exceeded') {
                var extraG = extractQuotaErrorDetails(data);
                global.__agQuotaDetected({
                  code: code,
                  message: String(data.message || 'Quota exceeded'),
                  modelName: extraG.modelName,
                  resetAtMs: extraG.resetAtMs,
                  retryAfterMs: extraG.retryAfterMs || parseRetryAfterMs(resp)
                });
              }
            }
          }
        }).catch(function () {});
        return;
      }
      if (resp.ok) return;
      resp.clone().json().then(function (data) {
        if (data && typeof data === 'object') {
          var code = String(data.code || data.error || data.status || '').toLowerCase();
          if (code === 'resource_exhausted' || code === 'quota_exceeded' || code === 'rate_limit_exceeded') {
            if (typeof global.__agQuotaDetected === 'function') {
              var extraJ = extractQuotaErrorDetails(data);
              global.__agQuotaDetected({
                code: code,
                message: String(data.message || 'Quota exceeded'),
                modelName: extraJ.modelName,
                resetAtMs: extraJ.resetAtMs,
                retryAfterMs: extraJ.retryAfterMs || parseRetryAfterMs(resp)
              });
            }
          }
        }
      }).catch(function () {});
    } catch (_) {}
  }

  function parseRetryAfterMs(resp) {
    if (!resp || !resp.headers || typeof resp.headers.get !== 'function') return 0;
    var raw = String(resp.headers.get('retry-after') || '').trim();
    if (!raw) return 0;
    var ms = 0;
    if (/^\d+$/.test(raw)) {
      ms = parseInt(raw, 10) * 1000;
    } else {
      var ts = Date.parse(raw);
      if (isFinite(ts)) {
        ms = ts - Date.now();
      }
    }
    if (!(ms > 0)) return 0;
    var minMs = 60 * 1000;
    var maxMs = 24 * 3600 * 1000;
    if (ms < minMs) ms = minMs;
    if (ms > maxMs) ms = maxMs;
    return ms;
  }

  function fetchWithStartupRetry(u, opts, retries, isStream) {
    var safeCall = isRetrySafeCall(u, opts, isStream);
    // Allow a brief grace period (up to 4 network retries @ 400ms) for non-idempotent
    // calls across Wi-Fi <-> cellular handoffs; never retry aborted calls or HTTP errors.
    var attempts = safeCall ? retries : Math.min(retries, 4);
    var retryDelay = safeCall ? 60 : 400;
    var doCall = (isStream && typeof wrapStreamingFetch === 'function')
      ? function () { return wrapStreamingFetch(origFetch, u, opts); }
      : function () { return origFetch(u, opts); };
    return doCall().then(function (resp) {
      if (typeof notifyNetworkSuccess === 'function') notifyNetworkSuccess();
      if (resp && resp.status === 429 && typeof global.__agQuotaDetected === 'function') {
        try {
          global.__agQuotaDetected({
            code: 'http_429',
            message: 'HTTP 429',
            retryAfterMs: parseRetryAfterMs(resp)
          });
        } catch (_) {}
      }
      maybeInspectQuotaResponse(u, resp);
      maybeInspectQuotaErrorResponse(resp, isStream);
      return resp;
    }).catch(function (err) {
      if (isAbortedError(err, opts)) {
        throw err;
      }
      if (attempts > 0) {
        return new Promise(function (resolve) {
          schedule(function () {
            resolve(fetchWithStartupRetry(u, opts, attempts - 1, isStream));
          }, retryDelay);
        });
      }
      if (typeof notifyNetworkFailure === 'function') notifyNetworkFailure();
      throw err;
    });
  }

  // pYa() in main.js does not retry /voice/health on network errors during cold boot;
  // retry transient failures so the white Live Voice Call icon appears reliably.
  function fetchVoiceHealthWithRetry(u, opts, retries) {
    return origFetch(u, opts).then(function (resp) {
      if (retries > 0 && resp && (resp.status === 502 || resp.status === 503 || resp.status === 504)) {
        return new Promise(function (resolve) {
          schedule(function () {
            resolve(fetchVoiceHealthWithRetry(u, opts, retries - 1));
          }, 300);
        });
      }
      return resp;
    }, function (err) {
      if (isAbortedError(err, opts)) {
        throw err;
      }
      if (retries > 0) {
        return new Promise(function (resolve) {
          schedule(function () {
            resolve(fetchVoiceHealthWithRetry(u, opts, retries - 1));
          }, 300);
        });
      }
      throw err;
    });
  }

  global.fetch = function (resource, init) {
    try {
      // Request object: rebuild against the core origin, keep method/body.
      if (resource && typeof resource === 'object' && typeof resource.url === 'string') {
        if (isVoiceHealthUrl(resource.url)) {
          return fetchVoiceHealthWithRetry(resource, init, 15);
        }
        var rpath = rpcPathFrom(resource.url);
        if (rpath) {
          try {
            var targetUrl = appendCsrfQuery(coreBase() + '/' + rpath);
            var reqMethod = resource.method || (init && init.method) || 'POST';
            var reqHeaders = new Headers(resource.headers || (init && init.headers) || {});
            ensureCsrf(reqHeaders);
            var reqSignal = (init && init.signal) || resource.signal;

            var bodyPromise;
            if (init && init.body !== undefined) {
              bodyPromise = Promise.resolve(init.body);
            } else {
              try {
                bodyPromise = resource.clone().arrayBuffer().then(function (buf) {
                  return buf.byteLength > 0 ? buf : undefined;
                }).catch(function () { return undefined; });
              } catch (e) {
                bodyPromise = Promise.resolve(undefined);
              }
            }

            return bodyPromise.then(function (bodyData) {
              var nextOpts = {
                method: reqMethod,
                headers: reqHeaders,
                body: bodyData,
                credentials: 'omit',
                signal: reqSignal
              };
              var streamCall = typeof isStreamingRpc === 'function' && isStreamingRpc(rpath);
              var runRetry = function () {
                return fetchWithStartupRetry(targetUrl, nextOpts, 60, streamCall);
              };
              var authHandled = typeof handleBootAuthFetch === 'function'
                ? handleBootAuthFetch(targetUrl, runRetry)
                : null;
              return authHandled || runRetry();
            });
          } catch (e) { warn('fetch rewrite (Request)', e); }
        }
        if (isLoopbackConnectRpcUrl(resource.url)) {
          var reqStreamCall = typeof isStreamingRpc === 'function' && isStreamingRpc(resource.url);
          var runReqLoopback = function () {
            return fetchWithStartupRetry(resource, init, 60, reqStreamCall);
          };
          var reqAuthHandled = typeof handleBootAuthFetch === 'function'
            ? handleBootAuthFetch(resource.url, runReqLoopback)
            : null;
          return reqAuthHandled || runReqLoopback();
        }
        if (typeof isLoopbackRpcUrl === 'function' && typeof wrapStreamingFetch === 'function' && isLoopbackRpcUrl(resource.url)) {
          return wrapStreamingFetch(origFetch, resource, init);
        }
        return origFetch(resource, init);
      }

      // String URL: the Connect/grpc-web transport's common path.
      if (typeof resource === 'string') {
        if (isVoiceHealthUrl(resource)) {
          var vhUrl = /^https?:/i.test(resource)
            ? resource
            : (coreBase() + '/' + resource.replace(/^\/+/, ''));
          return fetchVoiceHealthWithRetry(vhUrl, init, 15);
        }
        var path = rpcPathFrom(resource);
        if (path) {
          var url = appendCsrfQuery(coreBase() + '/' + path);
          var headers = new Headers((init && init.headers) || {});
          ensureCsrf(headers);
          var next = {};
          if (init) {
            for (var k in init) {
              if (Object.prototype.hasOwnProperty.call(init, k)) next[k] = init[k];
            }
          }
          next.headers = headers;

          var strStreamCall = typeof isStreamingRpc === 'function' && isStreamingRpc(path);
          var runStrRetry = function () {
            return fetchWithStartupRetry(url, next, 60, strStreamCall);
          };
          var strAuthHandled = typeof handleBootAuthFetch === 'function'
            ? handleBootAuthFetch(url, runStrRetry)
            : null;
          return strAuthHandled || runStrRetry();
        }
        if (isLoopbackConnectRpcUrl(resource)) {
          var lbStreamCall = typeof isStreamingRpc === 'function' && isStreamingRpc(resource);
          var runLbRetry = function () {
            return fetchWithStartupRetry(resource, init, 60, lbStreamCall);
          };
          var lbAuthHandled = typeof handleBootAuthFetch === 'function'
            ? handleBootAuthFetch(resource, runLbRetry)
            : null;
          return lbAuthHandled || runLbRetry();
        }
        if (typeof isLoopbackRpcUrl === 'function' && typeof wrapStreamingFetch === 'function' && isLoopbackRpcUrl(resource)) {
          return wrapStreamingFetch(origFetch, resource, init);
        }
      }
    } catch (e) { warn('fetch rewrite', e); }
    return origFetch(resource, init);
  };
  global.__AG_FETCH_REWRITE__ = true;
}

installFetchRewrite();


/**
 * core/public-api.js - expose window.__agBridgeCore.
 *
 * Dead entries listed in docs/DEADCODE.md are not ported.
 */
var api = {
  version: VERSION,
  config: CONFIG,
  endpoints: ENDPOINTS,
  endpoint: endpoint,
  setEndpoint: setEndpoint,
  baseOrigin: baseOrigin,
  syncCsrf: syncCsrf,
  parseEndpointSpec: parseEndpointSpec,
  triggerStreamRecovery: typeof triggerStreamRecovery === 'function' ? triggerStreamRecovery : function () {},
  getActiveStreamCount: function () { return typeof activeStreamClosers !== 'undefined' ? activeStreamClosers.size : 0; },
  notifyNetworkFailure: typeof notifyNetworkFailure === 'function' ? notifyNetworkFailure : function () {},
  notifyNetworkSuccess: typeof notifyNetworkSuccess === 'function' ? notifyNetworkSuccess : function () {}
};

window.__agBridgeCore = api;

try { console.log('[AGY bridge.core] v' + VERSION + ' ready (loopback stream recovery + online shim active)'); } catch (e) {}


})();
