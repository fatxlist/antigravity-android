/**
 * Cache-safe Shiki Worker coalescing during active Connect-RPC streaming.
 * Intercepts Worker.prototype.postMessage (never Prism.tokenize) so LRU caches stay intact.
 * Defers {type:"tokenize"} messages with content >= 160 chars for 220ms or until agy:stream-idle,
 * and drops stale queued tokenize requests when a matching {type:"cancel"} arrives first.
 */
var _shikiG = typeof window !== 'undefined' ? window : globalThis;
if (_shikiG && !_shikiG.__AG_SHIKI_COALESCE__ && typeof _shikiG.Worker === 'function') {
  var _shikiProto = _shikiG.Worker.prototype;
  if (_shikiProto && typeof _shikiProto.postMessage === 'function') {
    _shikiG.__AG_SHIKI_COALESCE__ = true;
    var _shikiMinChars = 160;
    var _shikiDeferMs = 220;
    var _shikiOrigPost = _shikiProto.postMessage;
    var _shikiPending = new Map();

    var _shikiFlushKey = function (key) {
      var entry = _shikiPending.get(key);
      if (!entry) return;
      _shikiPending.delete(key);
      if (entry.timer) {
        try { clearTimeout(entry.timer); } catch (_) {}
        entry.timer = 0;
      }
      try {
        _shikiOrigPost.apply(entry.worker, entry.args);
      } catch (_) {}
    };

    var _shikiFlushAll = function () {
      if (!_shikiPending.size) return;
      var keys = Array.from(_shikiPending.keys());
      for (var i = 0; i < keys.length; i++) {
        _shikiFlushKey(keys[i]);
      }
    };

    if (typeof _shikiG.addEventListener === 'function') {
      _shikiG.addEventListener('agy:stream-idle', _shikiFlushAll, { passive: true });
    }

    _shikiProto.postMessage = function (msg) {
      if (msg && typeof msg === 'object' && msg.requestId !== undefined) {
        var reqKey = msg.requestId;
        if (msg.type === 'cancel') {
          var existing = _shikiPending.get(reqKey);
          if (existing) {
            _shikiPending.delete(reqKey);
            if (existing.timer) {
              try { clearTimeout(existing.timer); } catch (_) {}
            }
            return;
          }
        } else if (
          msg.type === 'tokenize' &&
          _shikiG.__AG_STREAM_ACTIVE__ &&
          typeof msg.content === 'string' &&
          msg.content.length >= _shikiMinChars
        ) {
          var prev = _shikiPending.get(reqKey);
          if (prev && prev.timer) {
            try { clearTimeout(prev.timer); } catch (_) {}
          }
          var args = Array.prototype.slice.call(arguments);
          var self = this;
          var entry = { worker: self, args: args, timer: 0 };
          entry.timer = setTimeout(function () {
            _shikiFlushKey(reqKey);
          }, _shikiDeferMs);
          _shikiPending.set(reqKey, entry);
          return;
        }
      }
      return _shikiOrigPost.apply(this, arguments);
    };
  }
}
