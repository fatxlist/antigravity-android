/**
 * patches/web_optimizations/terminal_scroll.js - Momentum touch scroll and
 * drawer-swipe protection for the embedded xterm terminal panel.
 */
function installTerminalTouchScroll(global, doc) {
  try {
    var startY = 0;
    var startX = 0;
    var lastY = 0;
    var lastTimestamp = 0;
    var velocityY = 0;
    var activeTerm = null;
    var isScrolling = false;
    var animFrameId = null;
    var lastAnimTs = 0;
    var scrollTarget = null;

    var FRICTION = 0.92;
    var MIN_VELOCITY = 0.3;
    var VELOCITY_SCALE = 2.5;
    var TERM_SELECTOR = '.xterm, [data-testid="terminal-surface"], [data-testid="terminal-view"], .terminal, .xterm-scrollable-element';
    var LEAF_SKIP_TAGS = {
      SPAN: 1, P: 1, A: 1, SVG: 1, PATH: 1, G: 1, CIRCLE: 1, RECT: 1, LINE: 1,
      POLYLINE: 1, CODE: 1, PRE: 1, LI: 1, UL: 1, OL: 1, IMG: 1, BR: 1, HR: 1,
      STRONG: 1, EM: 1, B: 1, I: 1, SMALL: 1, BUTTON: 1, INPUT: 1, LABEL: 1,
      STYLE: 1, SCRIPT: 1, LINK: 1, META: 1, TEXTAREA: 1
    };
    var pendingNodes = [];
    var scanFullDoc = false;
    var markTimer = 0;

    function markElement(el) {
      if (!el || typeof el.setAttribute !== 'function') return;
      if (!el.hasAttribute('data-base-ui-swipe-ignore')) {
        el.setAttribute('data-base-ui-swipe-ignore', '');
      }
      if (!el.hasAttribute('data-swipe-ignore')) {
        el.setAttribute('data-swipe-ignore', '');
      }
    }

    function cancelMomentum() {
      if (animFrameId !== null && typeof global.cancelAnimationFrame === 'function') {
        global.cancelAnimationFrame(animFrameId);
        animFrameId = null;
      }
      lastAnimTs = 0;
    }

    function dispatchWheel(target, deltaY) {
      if (!target || typeof global.WheelEvent !== 'function') return;
      try {
        var evt = new global.WheelEvent('wheel', {
          bubbles: true,
          cancelable: true,
          view: global,
          deltaY: deltaY,
          deltaMode: 0
        });
        target.dispatchEvent(evt);
      } catch (_) {}
    }

    function runMomentum(ts) {
      if (doc.hidden || Math.abs(velocityY) < MIN_VELOCITY || !scrollTarget) {
        animFrameId = null;
        lastAnimTs = 0;
        return;
      }
      var nowTs = typeof ts === 'number' && ts > 0 ? ts : (global.performance && global.performance.now ? global.performance.now() : Date.now());
      var dt = lastAnimTs > 0 ? Math.min(64, Math.max(1, nowTs - lastAnimTs)) : 16.667;
      lastAnimTs = nowTs;
      var scale = dt / 16.667;
      velocityY *= Math.pow(FRICTION, scale);
      dispatchWheel(scrollTarget, -velocityY * scale);
      if (typeof global.requestAnimationFrame === 'function') {
        animFrameId = global.requestAnimationFrame(runMomentum);
      } else {
        animFrameId = null;
        lastAnimTs = 0;
      }
    }

    function markTerminalElements(root) {
      try {
        var container = root && root.querySelectorAll ? root : doc;
        if (root && root.matches && root.matches(TERM_SELECTOR)) {
          markElement(root);
        }
        var elements = container.querySelectorAll(TERM_SELECTOR);
        for (var i = 0; i < elements.length; i++) {
          markElement(elements[i]);
        }
      } catch (_) {}
    }

    function isPotentialTerminalSubtree(node) {
      if (!node || node.nodeType !== 1) return false;
      var tag = node.tagName ? String(node.tagName).toUpperCase() : '';
      if (LEAF_SKIP_TAGS[tag]) return false;
      var cls = typeof node.className === 'string' ? node.className : '';
      if (cls.indexOf('xterm') !== -1 || cls.indexOf('terminal') !== -1) return true;
      if (node.getAttribute) {
        var tid = node.getAttribute('data-testid') || '';
        if (tid.indexOf('terminal') !== -1 || tid.indexOf('aux') !== -1 || tid.indexOf('panel') !== -1) return true;
      }
      if ((tag === 'SECTION' || tag === 'ASIDE') && node.querySelector) {
        try { return Boolean(node.querySelector(TERM_SELECTOR)); } catch (_) {}
      }
      return false;
    }

    function flushPendingMarks() {
      markTimer = 0;
      if (scanFullDoc) {
        scanFullDoc = false;
        pendingNodes.length = 0;
        markTerminalElements(doc);
        return;
      }
      var batch = pendingNodes.splice(0, pendingNodes.length);
      for (var i = 0; i < batch.length; i++) {
        var node = batch[i];
        if (node && (node.isConnected === undefined || node.isConnected)) {
          markTerminalElements(node);
        }
      }
    }

    function schedulePendingMarks() {
      if (markTimer) return;
      if (typeof global.setTimeout === 'function') {
        markTimer = global.setTimeout(flushPendingMarks, 150);
      } else {
        flushPendingMarks();
      }
    }

    if (doc.readyState !== 'loading') {
      markTerminalElements(doc);
    } else if (doc.addEventListener) {
      doc.addEventListener('DOMContentLoaded', function () {
        markTerminalElements(doc);
      }, { once: true });
    }

    function onTermMutations(mutations) {
      if (scanFullDoc) return;
      for (var i = 0; i < mutations.length; i++) {
        var m = mutations[i];
        var added = m && m.addedNodes;
        if (added && added.length > 0) {
          for (var j = 0; j < added.length; j++) {
            var node = added[j];
            if (!node || node.nodeType !== 1 || !isPotentialTerminalSubtree(node)) continue;
            if (pendingNodes.indexOf(node) !== -1) continue;
            if (pendingNodes.length >= 24) {
              scanFullDoc = true;
              pendingNodes.length = 0;
              schedulePendingMarks();
              return;
            }
            pendingNodes.push(node);
          }
        }
      }
      if (pendingNodes.length > 0) {
        schedulePendingMarks();
      }
    }

    if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
      global.__AG_DOM_HUB__.subscribe(onTermMutations, { structuralOnly: true, outsideChatOnly: true });
    } else if (typeof global.MutationObserver === 'function') {
      var observer = new global.MutationObserver(onTermMutations);
      var obsRoot = doc.body || doc.documentElement;
      if (obsRoot) {
        observer.observe(obsRoot, { childList: true, subtree: true });
      }
    }

    var touchMoveBound = false;
    var pendingWheelDelta = 0;
    var wheelRafId = null;

    function flushWheelDelta() {
      wheelRafId = null;
      if (pendingWheelDelta !== 0 && scrollTarget) {
        var delta = pendingWheelDelta;
        pendingWheelDelta = 0;
        dispatchWheel(scrollTarget, delta);
      }
    }

    function scheduleWheelDelta(delta) {
      pendingWheelDelta += delta;
      if (typeof global.requestAnimationFrame === 'function') {
        if (wheelRafId === null) {
          wheelRafId = global.requestAnimationFrame(flushWheelDelta);
        }
      } else {
        flushWheelDelta();
      }
    }

    function onTermTouchMove(e) {
      if (!activeTerm || !e.touches || e.touches.length !== 1) return;
      var cy = e.touches[0].clientY;
      var cx = e.touches[0].clientX;
      var nowTs = e.timeStamp || Date.now();
      var dy = lastY - cy;
      var dt = nowTs - lastTimestamp;
      var totalDy = Math.abs(cy - startY);
      var totalDx = Math.abs(cx - startX);
      if (!isScrolling && totalDy > 8 && totalDy > totalDx) {
        isScrolling = true;
      }
      if (isScrolling) {
        if (e.cancelable) e.preventDefault();
        if (Math.abs(dy) > 0.5) {
          scheduleWheelDelta(dy * 1.4);
          if (dt > 0 && dt < 120) {
            velocityY = (-(dy) / dt) * 16.0 * VELOCITY_SCALE * 0.5 + velocityY * 0.5;
          }
        }
      }
      lastY = cy;
      lastTimestamp = nowTs;
    }

    function bindTouchMove() {
      if (touchMoveBound || typeof doc.addEventListener !== 'function') return;
      doc.addEventListener('touchmove', onTermTouchMove, { passive: false, capture: true });
      touchMoveBound = true;
    }

    function unbindTouchMove() {
      if (!touchMoveBound) return;
      touchMoveBound = false;
      if (typeof doc.removeEventListener === 'function') {
        doc.removeEventListener('touchmove', onTermTouchMove, true);
      }
    }

    doc.addEventListener('touchstart', function (e) {
      cancelMomentum();
      velocityY = 0;
      if (!e.touches || e.touches.length !== 1) {
        activeTerm = null;
        scrollTarget = null;
        unbindTouchMove();
        return;
      }
      var target = e.target;
      var term = target && target.closest ? target.closest(TERM_SELECTOR) : null;
      if (!term) {
        activeTerm = null;
        scrollTarget = null;
        unbindTouchMove();
        return;
      }
      markElement(term);
      activeTerm = term;
      startY = lastY = e.touches[0].clientY;
      startX = e.touches[0].clientX;
      lastTimestamp = e.timeStamp || Date.now();
      isScrolling = false;
      scrollTarget = (target && target.closest ? target.closest('.xterm-scrollable-element') : null)
        || term.querySelector('.xterm-scrollable-element')
        || term.querySelector('.xterm-screen')
        || term;
      bindTouchMove();
    }, { passive: true, capture: true });

    function onTouchFinish() {
      unbindTouchMove();
      flushWheelDelta();
      if (isScrolling && Math.abs(velocityY) >= MIN_VELOCITY && typeof global.requestAnimationFrame === 'function') {
        lastAnimTs = 0;
        animFrameId = global.requestAnimationFrame(runMomentum);
      }
      activeTerm = null;
      isScrolling = false;
    }

    if (typeof doc.addEventListener === 'function') {
      doc.addEventListener('visibilitychange', function () {
        if (doc.hidden) cancelMomentum();
      }, { passive: true });
    }

    doc.addEventListener('touchend', onTouchFinish, { passive: true, capture: true });
    doc.addEventListener('touchcancel', function () {
      unbindTouchMove();
      cancelMomentum();
      activeTerm = null;
      scrollTarget = null;
      isScrolling = false;
    }, { passive: true, capture: true });
  } catch (e) {}
}

installTerminalTouchScroll(global, doc);
