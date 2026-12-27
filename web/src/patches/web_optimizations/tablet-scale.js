/**
 * patches/web_optimizations/tablet-scale.js - scale the whole UI up on tablets
 * by narrowing the layout viewport via <meta name="viewport"> (never CSS root zoom),
 * while leaving phones (<600 CSS px) and Desktop Mode (Antigravity/) untouched.
 */
function installTabletScale(globalObj, docRef) {
  try {
    var meta = null;
    try {
      meta = docRef && docRef.querySelector('meta[name="viewport"]');
    } catch (e) {}
    if (!meta || typeof meta.getAttribute !== 'function') return;

    var ua = '';
    try {
      ua = (globalObj.navigator && globalObj.navigator.userAgent) || '';
    } catch (e) {}
    if (ua.indexOf('Antigravity/') !== -1) return;

    var original = '';
    try {
      original = meta.getAttribute('content') || '';
    } catch (e) {}
    if (!original) return;

    var interactiveMatch = /\binteractive-widget=[^,\s]+/.exec(original);
    var interactivePart = interactiveMatch ? ', ' + interactiveMatch[0] : '';

    function currentScale() {
      try {
        var m = /initial-scale=([\d.]+)/.exec(meta.getAttribute('content') || '');
        var s = m ? parseFloat(m[1]) : 1;
        return s > 0 ? s : 1;
      } catch (e) {
        return 1;
      }
    }

    function deviceSize() {
      try {
        var dp = globalObj.__AG_VIEWPORT_DP__;
        if (dp && dp.w > 0 && dp.h > 0) {
          return { w: dp.w, h: dp.h };
        }
        var vv = globalObj.visualViewport;
        if (vv && vv.width > 0 && vv.height > 0 && vv.scale > 0) {
          return { w: vv.width * vv.scale, h: vv.height * vv.scale };
        }
        var s = currentScale();
        return {
          w: (globalObj.innerWidth || 0) * s,
          h: (globalObj.innerHeight || 0) * s
        };
      } catch (e) {
        return { w: 0, h: 0 };
      }
    }

    function scaleFor(w, h) {
      // Never tablet-scale phones in portrait or landscape.
      if (h > 0 && Math.min(w, h) < 600) return 1;
      if (w >= 900) return 1.4;
      if (w >= 700) return 1.3;
      if (w >= 600) return 1.2;
      return 1;
    }

    function apply() {
      var size = deviceSize();
      var w = size.w;
      var s = scaleFor(w, size.h);
      try {
        if (s <= 1) {
          if (meta.getAttribute('content') !== original) {
            meta.setAttribute('content', original);
          }
          return;
        }
        var content =
          'width=' + Math.round(w / s) +
          ', initial-scale=' + s +
          ', viewport-fit=cover, maximum-scale=' + s +
          interactivePart;
        if (meta.getAttribute('content') !== content) {
          meta.setAttribute('content', content);
        }
      } catch (e) {}
    }

    apply();
    try {
      globalObj.addEventListener('resize', apply, { passive: true });
      globalObj.addEventListener('orientationchange', apply, { passive: true });
      globalObj.addEventListener('agy:fold-layout', apply, { passive: true });
      if (globalObj.visualViewport && typeof globalObj.visualViewport.addEventListener === 'function') {
        globalObj.visualViewport.addEventListener('resize', apply, { passive: true });
      }
    } catch (e) {}
  } catch (e) {}
}

installTabletScale(global, doc);
