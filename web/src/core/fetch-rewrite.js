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

  var sharedQuotaTextDecoder = null;

  function parseGrpcWebQuotaTrailer(bytes) {
    try {
      if (!bytes || bytes.length < 5) return null;
      if (!sharedQuotaTextDecoder) {
        var TD = global.TextDecoder || (typeof TextDecoder === 'function' ? TextDecoder : null);
        if (!TD) return null;
        sharedQuotaTextDecoder = new TD('utf-8');
      }
      var pos = 0;
      while (pos + 5 <= bytes.length) {
        var flags = bytes[pos];
        if ((flags & 1) !== 0) return null;
        var len = ((bytes[pos + 1] << 24) | (bytes[pos + 2] << 16) | (bytes[pos + 3] << 8) | bytes[pos + 4]) >>> 0;
        pos += 5;
        if (pos + len > bytes.length) return null;
        if ((flags & 0x80) !== 0) {
          var trailerText = sharedQuotaTextDecoder.decode(bytes.subarray(pos, pos + len));
          if (/grpc-status:\s*0(?:\r|\n|$)/i.test(trailerText)) {
            return { ok: true };
          }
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
            if (trailerQuota.ok) return;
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
        var rurl = resource.url;
        if (rurl.indexOf('voice/health') !== -1 && isVoiceHealthUrl(rurl)) {
          return fetchVoiceHealthWithRetry(resource, init, 15);
        }
        var rpath = rpcPathFrom(rurl);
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
        if (resource.indexOf('voice/health') !== -1 && isVoiceHealthUrl(resource)) {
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

