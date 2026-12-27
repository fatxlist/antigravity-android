/**
 * core/resume-stream-recovery.js - Recover ConnectRPC streaming calls
 * (StreamAgentStateUpdates, JetboxSubscribeToState, etc.) after Android
 * WebViewLifecycle.pause() calls webView.pauseTimers().
 */
var activeStreamClosers = new Set();
var streamIdleTimer = null;
var STREAM_IDLE_DEBOUNCE_MS = 260;
var COALESCE_MAX_BYTES = 256 * 1024;
var COALESCE_MAX_FRAME_LEN = 64 * 1024 * 1024;

function markStreamActivity() {
  global.__AG_STREAM_ACTIVE__ = true;
  if (streamIdleTimer) {
    try { origClearTimeout(streamIdleTimer); } catch (_) {}
    streamIdleTimer = null;
  }
}

function scheduleStreamIdle() {
  if (streamIdleTimer) {
    try { origClearTimeout(streamIdleTimer); } catch (_) {}
  }
  streamIdleTimer = origSetTimeout(function () {
    streamIdleTimer = null;
    global.__AG_STREAM_ACTIVE__ = false;
    try {
      if (typeof global.dispatchEvent === 'function' && typeof global.Event === 'function') {
        global.dispatchEvent(new global.Event('agy:stream-idle'));
      }
    } catch (_) {}
  }, STREAM_IDLE_DEBOUNCE_MS);
}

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
    if (arguments.length <= 2 && typeof fn === 'function') {
      return origSetTimeout(fn, delay);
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
  var pendingPullResolve = null;
  var closedByResume = false;
  var realReader = null;
  var streamUrlStr = String((url && typeof url === 'object' && url.url) || url || '');
  var sniffChunks = [];
  var sniffLen = 0;
  var pendingSniffQueue = [];
  var sniffTimer = 0;
  var MAX_SNIFF_FRAME_BYTES = 512 * 1024;
  var sniffDisabled = !shouldSniffStream(streamUrlStr);
  var isAgentStateStream = streamUrlStr.indexOf('StreamAgentStateUpdates') !== -1;
  var textDecoder = null;
  function getDecoder() {
    if (!textDecoder && typeof TextDecoder !== 'undefined') {
      textDecoder = new TextDecoder('utf-8');
    }
    return textDecoder;
  }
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
        var isEndOrTrailer = (b0 & 0x82) !== 0;
        if (!isEndOrTrailer && isAgentStateStream && global.__AG_DIRECT_AGENT_STATE__ === true) {
          // main.js already decodes StreamAgentStateUpdates and forwards via __AGY_NOTIFY_AGENT_STATE__.
        } else {
          var dec = getDecoder();
          if (!dec) {
            disableSniffing();
            return;
          }
          var slice = buf.subarray(5, 5 + len);
          if ((b0 & 0x80) !== 0) {
            var trailerText = dec.decode(slice);
            if (/grpc-status:\s*8(?:\r|\n|$)/i.test(trailerText) && typeof global.__agQuotaDetected === 'function') {
              var gm = trailerText.match(/grpc-message:\s*([^\r\n]+)/i);
              var qmsg = gm ? gm[1].trim() : 'Quota exceeded';
              try { qmsg = decodeURIComponent(qmsg); } catch (_) {}
              global.__agQuotaDetected({ code: 'resource_exhausted', message: qmsg || 'Quota exceeded' });
            }
          } else if (slice[0] === 123) {
            var jsonStr = dec.decode(slice);
            dispatchSniffedJson(jsonStr, (b0 & 0x02) !== 0);
          }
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
    if (sniffDisabled || !chunk || !chunk.byteLength || typeof TextDecoder === 'undefined') return;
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
    if (sniffDisabled || !chunk || !chunk.byteLength || typeof TextDecoder === 'undefined') return;
    if (isAgentStateStream && global.__AG_DIRECT_AGENT_STATE__ === true) return;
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
    if (pendingPullResolve) {
      var r = pendingPullResolve;
      pendingPullResolve = null;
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
    var ctHeader = (response.headers && typeof response.headers.get === 'function')
      ? String(response.headers.get('content-type') || '').toLowerCase()
      : '';
    var coalesceDisabled = !(ctHeader.indexOf('connect') !== -1 || ctHeader.indexOf('grpc-web') !== -1);
    var pendingCoalesce = [];
    var pendingCoalesceBytes = 0;
    var coalesceTimer = 0;
    var coalesceController = null;
    var frameParseOffset = 0;
    var frameParseBuf = [];
    var frameParseLen = 0;

    function mergeByteChunks(chunks, total) {
      if (chunks.length === 1) return chunks[0];
      var merged = new Uint8Array(total);
      var off = 0;
      for (var i = 0; i < chunks.length; i++) {
        merged.set(chunks[i], off);
        off += chunks[i].byteLength;
      }
      return merged;
    }

    function flushCoalesce() {
      if (coalesceTimer) {
        try { origClearTimeout(coalesceTimer); } catch (_) {}
        coalesceTimer = 0;
      }
      if (!pendingCoalesce.length || !coalesceController) return;
      var out = mergeByteChunks(pendingCoalesce, pendingCoalesceBytes);
      pendingCoalesce = [];
      pendingCoalesceBytes = 0;
      try { coalesceController.enqueue(out); } catch (_) {}
      scheduleStreamIdle();
    }

    var frameParseNeeded = 0;

    function containsImmediateControlFrame(chunk) {
      try {
        if (!chunk || !chunk.byteLength) return false;
        frameParseBuf.push(chunk);
        frameParseLen += chunk.byteLength;
        // Fast path: skip O(N^2) merge while waiting for a large in-flight frame body.
        if (frameParseNeeded > 0 && frameParseLen < frameParseNeeded) return false;
        var buf = frameParseBuf.length === 1 ? frameParseBuf[0] : mergeByteChunks(frameParseBuf, frameParseLen);
        var pos = frameParseOffset;
        var immediate = false;
        frameParseNeeded = 0;
        while (pos + 5 <= buf.byteLength) {
          var flags = buf[pos];
          if ((flags & ~0x83) !== 0) {
            coalesceDisabled = true;
            frameParseBuf = [];
            frameParseLen = 0;
            frameParseOffset = 0;
            frameParseNeeded = 0;
            return true;
          }
          var len = ((buf[pos + 1] << 24) >>> 0) + (buf[pos + 2] << 16) + (buf[pos + 3] << 8) + buf[pos + 4];
          if (len > COALESCE_MAX_FRAME_LEN) {
            coalesceDisabled = true;
            frameParseBuf = [];
            frameParseLen = 0;
            frameParseOffset = 0;
            frameParseNeeded = 0;
            return true;
          }
          if ((flags & 0x82) !== 0) {
            immediate = true;
          }
          if (pos + 5 + len > buf.byteLength) {
            frameParseNeeded = 5 + len;
            break;
          }
          pos += 5 + len;
        }
        if (pos > 0) {
          var rem = buf.subarray(pos);
          frameParseBuf = rem.byteLength ? [rem] : [];
          frameParseLen = rem.byteLength;
          frameParseOffset = 0;
        } else {
          frameParseBuf = [buf];
          frameParseLen = buf.byteLength;
        }
        return immediate;
      } catch (_) {
        coalesceDisabled = true;
        return true;
      }
    }

    function enqueueCoalesced(chunk) {
      markStreamActivity();
      if (coalesceDisabled || !chunk || !chunk.byteLength) {
        flushCoalesce();
        try { coalesceController.enqueue(chunk); } catch (_) {}
        scheduleStreamIdle();
        return;
      }
      var hasControl = containsImmediateControlFrame(chunk);
      pendingCoalesce.push(chunk);
      pendingCoalesceBytes += chunk.byteLength;
      if (coalesceDisabled || hasControl || pendingCoalesceBytes >= COALESCE_MAX_BYTES) {
        flushCoalesce();
        return;
      }
      if (!coalesceTimer) {
        var winMs = (global.__AG_IS_SCROLLING__ || global.__AG_TOUCH_SCROLLING__) ? 70 : 33;
        coalesceTimer = origSetTimeout(flushCoalesce, winMs);
      }
    }

    var wrappedStream = new ReadableStream({
      start: function (controller) {
        coalesceController = controller;
        realReader = realBody.getReader();
      },
      pull: function (controller) {
        coalesceController = controller;
        if (closedByResume) {
          flushCoalesce();
          cleanupStream(false);
          controller.close();
          return Promise.resolve();
        }
        return new Promise(function (resolve, reject) {
          var settled = false;
          pendingPullResolve = function (val) {
            if (settled) return;
            settled = true;
            pendingPullResolve = null;
            resolve(val);
          };
          realReader.read().then(function (res) {
            if (settled) return;
            settled = true;
            pendingPullResolve = null;
            resolve(res);
          }, function (err) {
            if (settled) return;
            settled = true;
            pendingPullResolve = null;
            reject(err);
          });
        }).then(function (res) {
          if (!res || res.done || closedByResume) {
            flushCoalesce();
            cleanupStream(!closedByResume);
            controller.close();
          } else {
            enqueueCoalesced(res.value);
            enqueueSniffChunk(res.value);
          }
        }).catch(function (err) {
          flushCoalesce();
          cleanupStream(false);
          if (closedByResume) {
            controller.close();
          } else {
            controller.error(err);
          }
        });
      },
      cancel: function (reason) {
        if (coalesceTimer) {
          try { origClearTimeout(coalesceTimer); } catch (_) {}
          coalesceTimer = 0;
        }
        pendingCoalesce = [];
        pendingCoalesceBytes = 0;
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
