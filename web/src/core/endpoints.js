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

var _baseOriginKey = null;
var _baseOriginVal = '';
var _coreBaseKey = null;
var _coreBaseVal = '';

// The base origin of the core server. Prefer full injected URLs (the core
// serves ConnectRPC over TLS) over a bare port, which must map to https.
function baseOrigin() {
  var key = String(CONFIG.engineBaseUrl || '') + '\n' + String(ENDPOINTS.core || '')
    + '\n' + String(ENDPOINTS.core_https || '') + '\n' + String(CONFIG.apiPrefix || '')
    + '\n' + String(ENDPOINTS.core_http || '') + '\n' + String(CONFIG.enginePort || '')
    + '\n' + String(ENDPOINTS.enginePort || '');
  if (key === _baseOriginKey) return _baseOriginVal;
  var out = '';
  if (CONFIG.engineBaseUrl) out = String(CONFIG.engineBaseUrl).replace(/\/$/, '');
  else if (ENDPOINTS.core) out = String(ENDPOINTS.core).replace(/\/$/, '');
  else if (ENDPOINTS.core_https) out = String(ENDPOINTS.core_https).replace(/\/$/, '');
  else if (CONFIG.apiPrefix) out = String(CONFIG.apiPrefix).replace(/\/$/, '');
  else if (ENDPOINTS.core_http) out = String(ENDPOINTS.core_http).replace(/\/$/, '');
  else if (CONFIG.enginePort) out = 'https://127.0.0.1:' + CONFIG.enginePort;
  else if (ENDPOINTS.enginePort) out = 'https://127.0.0.1:' + ENDPOINTS.enginePort;
  _baseOriginKey = key;
  _baseOriginVal = out;
  return out;
}

function coreBase() {
  var p = (CONFIG.enginePort || ENDPOINTS.enginePort || (global.__APP_CONFIG__ && global.__APP_CONFIG__.enginePort) || (global.__AG_ENDPOINTS__ && global.__AG_ENDPOINTS__.enginePort) || 45157);
  var base = baseOrigin();
  var key = base + '\n' + String(p);
  if (key === _coreBaseKey) return _coreBaseVal;
  var out = (base || ('https://127.0.0.1:' + p)).replace(/\/$/, '');
  _coreBaseKey = key;
  _coreBaseVal = out;
  return out;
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

var _csrfEncRaw = '';
var _csrfEncVal = '';

function appendCsrfQuery(url) {
  try {
    if (url.indexOf('csrf_token=') === -1) {
      var tok = syncCsrf();
      if (tok !== _csrfEncRaw) {
        _csrfEncRaw = tok;
        _csrfEncVal = encodeURIComponent(tok);
      }
      url += (url.indexOf('?') === -1 ? '?' : '&')
          + 'csrf_token=' + _csrfEncVal;
    }
  } catch (e) {}
  return url;
}
