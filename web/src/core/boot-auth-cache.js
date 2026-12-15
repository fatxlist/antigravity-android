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

var BOOT_RPC_RE = Object.create(null);

function isBootRpcUrl(url, methodName) {
  if (!url) return false;
  var re = BOOT_RPC_RE[methodName];
  if (!re) {
    re = new RegExp(
      '(?:^|/)(?:exa\\.language_server_pb\\.LanguageServerService/|LanguageServerService/)'
        + methodName + '(?:[?#]|$)',
      'i'
    );
    BOOT_RPC_RE[methodName] = re;
  }
  return re.test(String(url));
}

function isAuthInvalidatingRpcUrl(url) {
  if (!url) return false;
  var s = String(url);
  return /(?:\/|^)(?:exa\.|jetski\.|[^?#]*Service\/)[^?#]*(?:Logout|SignOut|ClearAuth|RevokeAuth|SwitchAccount|DeleteAllUserData)(?:[?#]|$)/i.test(s);
}

var sharedTextEncoder = null;
var sharedTextDecoder = null;

function encodeUtf8(str) {
  if (!sharedTextEncoder) {
    var TE = global.TextEncoder || (typeof TextEncoder === 'function' ? TextEncoder : null);
    if (TE) sharedTextEncoder = new TE();
  }
  if (sharedTextEncoder) {
    return sharedTextEncoder.encode(str);
  }
  var utf8 = unescape(encodeURIComponent(str));
  var out = new Uint8Array(utf8.length);
  for (var i = 0; i < utf8.length; i++) {
    out[i] = utf8.charCodeAt(i);
  }
  return out;
}

function decodeUtf8(bytes) {
  if (!sharedTextDecoder) {
    var TD = global.TextDecoder || (typeof TextDecoder === 'function' ? TextDecoder : null);
    if (TD) sharedTextDecoder = new TD('utf-8');
  }
  if (sharedTextDecoder) {
    return sharedTextDecoder.decode(bytes);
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
  var bytes = entry.bytes || (entry.encoding === 'base64' ? base64ToBytes(entry.body) : null);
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
      body: parsed.body,
      bytes: bytes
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
