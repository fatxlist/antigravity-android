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
    try { if (typeof global.dispatchEvent === 'function' && typeof global.Event === 'function') global.dispatchEvent(new global.Event('online')); } catch (e) {}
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
    bindTarget('online', notifyNetworkSuccess);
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
      if ((b0 & ~0x03) !== 0) {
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
        if (slice[0] === 123) {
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
          && jsonStr.indexOf('"trajectorySummaries"') === -1
          && jsonStr.indexOf('TokenCount') === -1
          && jsonStr.indexOf('tokenUsage') === -1
          && jsonStr.indexOf('trajectorySlice') === -1) {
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
      if (jsonStr.indexOf('TokenCount') !== -1 || jsonStr.indexOf('tokenUsage') !== -1 || jsonStr.indexOf('trajectorySlice') !== -1) {
        try {
          global.dispatchEvent && global.dispatchEvent(new global.CustomEvent('ag:context-usage', { detail: { url: streamUrlStr, payload: obj } }));
        } catch (_) {}
      }
    } catch (_) {}
  }

  function resolveResumeOnce() {
    if (resolveResume) {
      var r = resolveResume;
      resolveResume = null;
      try { r({ done: true, value: undefined }); } catch (e) {}
    }
  }

  function onCallerAbort() {
    activeStreamClosers.delete(entry);
    if (streamCtrl) {
      try { streamCtrl.abort(callerSignal && callerSignal.reason); } catch (e) {}
    }
    resolveResumeOnce();
  }

  function closeOnResume() {
    closedByResume = true;
    activeStreamClosers.delete(entry);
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
      return response;
    }
    var realBody = response.body;
    var wrappedStream = new ReadableStream({
      start: function () {
        realReader = realBody.getReader();
      },
      pull: function (controller) {
        if (closedByResume) {
          controller.close();
          return Promise.resolve();
        }
        return Promise.race([realReader.read(), resumeInterrupter]).then(function (res) {
          if (!res || res.done || closedByResume) {
            activeStreamClosers.delete(entry);
            controller.close();
          } else {
            controller.enqueue(res.value);
            enqueueSniffChunk(res.value);
          }
        }).catch(function (err) {
          activeStreamClosers.delete(entry);
          if (closedByResume) {
            controller.close();
          } else {
            controller.error(err);
          }
        });
      },
      cancel: function (reason) {
        activeStreamClosers.delete(entry);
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
    activeStreamClosers.delete(entry);
    throw err;
  });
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

function isRetrySafeCall(url, opts, isStream) {
  var method = String((opts && opts.method) || (url && typeof url === 'object' && url.method) || 'GET').toUpperCase();
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return true;
  if (isStream) return true;
  // Read-only ConnectRPC queries (all sent over HTTP POST) that are safe to retry on cold-boot socket errors.
  var u = String((url && typeof url === 'object' && url.url) || url || '');
  return /\/(?:Get|List|Check|Heartbeat|Stream|Subscribe)[A-Za-z0-9_]*(?:[?#]|$)/.test(u);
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

  function fetchWithStartupRetry(u, opts, retries, isStream) {
    var safeCall = isRetrySafeCall(u, opts, isStream);
    // Allow a brief grace period (up to 4 network retries @ 400ms) for non-idempotent
    // calls across Wi-Fi <-> cellular handoffs; never retry aborted calls or HTTP errors.
    var attempts = safeCall ? retries : Math.min(retries, 4);
    var retryDelay = safeCall ? 120 : 400;
    var doCall = (isStream && typeof wrapStreamingFetch === 'function')
      ? function () { return wrapStreamingFetch(origFetch, u, opts); }
      : function () { return origFetch(u, opts); };
    return doCall().then(function (resp) {
      if (typeof notifyNetworkSuccess === 'function') notifyNetworkSuccess();
      if (resp && resp.status === 429 && typeof global.__agQuotaDetected === 'function') {
        try { global.__agQuotaDetected({ code: 'http_429', message: 'HTTP 429' }); } catch (_) {}
      }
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
              return fetchWithStartupRetry(targetUrl, nextOpts, 30, streamCall);
            });
          } catch (e) { warn('fetch rewrite (Request)', e); }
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
          return fetchWithStartupRetry(url, next, 30, strStreamCall);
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
