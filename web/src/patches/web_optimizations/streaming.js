/**
 * Cache-safe Shiki Worker coalescing during active Connect-RPC streaming.
 * Intercepts Worker.prototype.postMessage (never Prism.tokenize) so LRU caches stay intact.
 * Defers {type:"tokenize"} messages with content >= 160 chars for 220ms or until agy:stream-idle,
 * and drops stale queued tokenize requests when a matching {type:"cancel"} arrives first.
 */
(function () {
  'use strict';
  var g = typeof window !== 'undefined' ? window : globalThis;
  if (!g || g.__AG_SHIKI_COALESCE__ || typeof g.Worker !== 'function') return;
  var proto = g.Worker.prototype;
  if (!proto || typeof proto.postMessage !== 'function') return;
  g.__AG_SHIKI_COALESCE__ = true;

  var MIN_CHARS = 160;
  var DEFER_MS = 220;
  var origPost = proto.postMessage;
  var pending = new Map();

  function flushKey(key) {
    var entry = pending.get(key);
    if (!entry) return;
    pending.delete(key);
    if (entry.timer) {
      try { clearTimeout(entry.timer); } catch (_) {}
      entry.timer = 0;
    }
    try {
      origPost.apply(entry.worker, entry.args);
    } catch (_) {}
  }

  function flushAll() {
    if (!pending.size) return;
    var keys = Array.from(pending.keys());
    for (var i = 0; i < keys.length; i++) {
      flushKey(keys[i]);
    }
  }

  if (typeof g.addEventListener === 'function') {
    g.addEventListener('agy:stream-idle', flushAll, { passive: true });
  }

  proto.postMessage = function (msg) {
    if (msg && typeof msg === 'object' && msg.requestId !== undefined) {
      var reqKey = msg.requestId;
      if (msg.type === 'cancel') {
        var existing = pending.get(reqKey);
        if (existing) {
          pending.delete(reqKey);
          if (existing.timer) {
            try { clearTimeout(existing.timer); } catch (_) {}
          }
          return;
        }
      } else if (
        msg.type === 'tokenize' &&
        g.__AG_STREAM_ACTIVE__ &&
        typeof msg.content === 'string' &&
        msg.content.length >= MIN_CHARS
      ) {
        var prev = pending.get(reqKey);
        if (prev && prev.timer) {
          try { clearTimeout(prev.timer); } catch (_) {}
        }
        var args = Array.prototype.slice.call(arguments);
        var self = this;
        var entry = { worker: self, args: args, timer: 0 };
        entry.timer = setTimeout(function () {
          flushKey(reqKey);
        }, DEFER_MS);
        pending.set(reqKey, entry);
        return;
      }
    }
    return origPost.apply(this, arguments);
  };
})();
