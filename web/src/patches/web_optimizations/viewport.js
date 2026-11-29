/**
 * patches/web_optimizations/viewport.js - keep --agy-vvh / --agy-vvw honest
 * across soft-keyboard settling and foldable inner <-> cover display switches,
 * and adapt sidebar drawer width on narrow cover screens (< 420px).
 */
function installViewport(global, doc) {
  var lastH = 0;
  var lastW = 0;
  var rafId = 0;

  try {
    if (doc && doc.head && !doc.getElementById('agy-foldable-css')) {
      var foldCss = doc.createElement('style');
      foldCss.id = 'agy-foldable-css';
      foldCss.textContent =
        '@media (max-width: 420px) {' +
        '  [role="dialog"][data-base-ui-swipe-ignore], [data-testid="sidebar"], aside {' +
        '    max-width: 100vw !important;' +
        '  }' +
        '}';
      doc.head.appendChild(foldCss);
    }
  } catch (_) {}

  function applyViewportSize() {
    rafId = 0;
    try {
      if (!doc || !doc.documentElement) return;
      if (global.__agIsImeAnimating && global.__agIsImeAnimating()) return;
      var vv = global.visualViewport;
      var rawH = (vv && vv.height) ? vv.height : global.innerHeight;
      var rawW = (vv && vv.width) ? vv.width : global.innerWidth;
      var h = rawH ? Math.round(rawH) : 0;
      var w = rawW ? Math.round(rawW) : 0;
      if (h > 0 && h !== lastH) {
        lastH = h;
        doc.documentElement.style.setProperty('--agy-vvh', h + 'px');
      }
      if (w > 0 && w !== lastW) {
        lastW = w;
        doc.documentElement.style.setProperty('--agy-vvw', w + 'px');
      }
      if (global.scrollX || global.scrollY) {
        global.scrollTo(0, 0);
      }
    } catch (e) {}
  }

  function scheduleViewportSync() {
    if (global.__agIsImeAnimating && global.__agIsImeAnimating()) return;
    if (typeof global.requestAnimationFrame === 'function') {
      if (rafId) return;
      rafId = global.requestAnimationFrame(applyViewportSize);
    } else {
      applyViewportSize();
    }
  }

  try {
    applyViewportSize();
    if (global.visualViewport && typeof global.visualViewport.addEventListener === 'function') {
      global.visualViewport.addEventListener('resize', scheduleViewportSync, { passive: true });
    }
    if (typeof global.addEventListener === 'function') {
      global.addEventListener('resize', scheduleViewportSync, { passive: true });
      global.addEventListener('agy:fold-layout', scheduleViewportSync, { passive: true });
    }
  } catch (e) {}
}

installViewport(global, doc);
