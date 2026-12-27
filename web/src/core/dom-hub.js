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
  var dispatchDepth = 0;
  var observer = null;
  var observingAttrs = false;
  var pendingRecords = [];
  var pendingOverflow = false;
  var flushScheduled = false;
  var flushDeferrals = 0;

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

  function isInsideChatTarget(target, cache) {
    if (!target || target.nodeType !== 1 || !target.closest) return false;
    if (cache && cache.has(target)) return cache.get(target);
    var inside = false;
    try {
      inside = Boolean(target.closest('[data-testid="autoscroll-viewport"], [role="article"]'));
    } catch (_) {}
    if (cache) cache.set(target, inside);
    return inside;
  }

  function hasOutsideChatAddition(records) {
    var cache = null;
    for (var i = 0; i < records.length; i++) {
      var r = records[i];
      if (!r || r.type !== 'childList' || !r.addedNodes || !r.addedNodes.length) continue;
      if (!cache && typeof Map === 'function') cache = new Map();
      if (!isInsideChatTarget(r.target, cache)) return true;
    }
    return false;
  }

  function flush() {
    flushScheduled = false;
    if (!pendingRecords.length || !subscribers.length) {
      pendingRecords.length = 0;
      pendingOverflow = false;
      flushDeferrals = 0;
      return;
    }
    var isBusy = !!global.__AG_TOUCH_SCROLLING__
      || (typeof global.__agIsImeAnimating === 'function' && global.__agIsImeAnimating());
    if (isBusy && flushDeferrals < 2 && typeof global.setTimeout === 'function') {
      flushDeferrals++;
      flushScheduled = true;
      global.setTimeout(flush, 80);
      return;
    }
    flushDeferrals = 0;
    var batch = pendingRecords;
    pendingRecords = [];
    var overflowed = pendingOverflow;
    pendingOverflow = false;
    var meta = { overflowed: overflowed };
    var list = subscribers;
    dispatchDepth++;
    try {
      for (var i = 0; i < list.length; i++) {
        var sub = list[i];
        if (sub.structuralOnly && !overflowed) {
          if (meta.hasStructuralChange === undefined) meta.hasStructuralChange = hasStructuralAddition(batch);
          if (!meta.hasStructuralChange) continue;
        }
        if (sub.outsideChatOnly && !overflowed) {
          if (meta.hasOutsideChatChange === undefined) meta.hasOutsideChatChange = hasOutsideChatAddition(batch);
          if (!meta.hasOutsideChatChange) continue;
        }
        try {
          sub.cb(batch, meta);
        } catch (_) {}
      }
    } finally {
      dispatchDepth--;
    }
  }

  function scheduleFlush() {
    if (flushScheduled) return;
    flushScheduled = true;
    if (typeof global.requestIdleCallback === 'function') {
      global.requestIdleCallback(flush, { timeout: 180 });
    } else if (typeof global.setTimeout === 'function') {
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
      pendingOverflow = false;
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
          var MAX_PENDING = 400;
          if (!pendingOverflow) {
            for (var i = 0; i < records.length; i++) {
              if (pendingRecords.length >= MAX_PENDING) {
                pendingOverflow = true;
                pendingRecords.length = 0;
                break;
              }
              pendingRecords.push(records[i]);
            }
          }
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
      structuralOnly: !!(opts && opts.structuralOnly),
      outsideChatOnly: !!(opts && opts.outsideChatOnly)
    };
    if (dispatchDepth > 0) subscribers = subscribers.slice();
    subscribers.push(entry);
    syncObserver();
    return function unsubscribe() {
      var idx = subscribers.indexOf(entry);
      if (idx >= 0) {
        if (dispatchDepth > 0) subscribers = subscribers.slice();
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
