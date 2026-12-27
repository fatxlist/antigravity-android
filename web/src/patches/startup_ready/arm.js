/**
 * patches/startup_ready/arm.js - watch for the first real UI paint.
 */
function arm() {
  if (!global.document) {
    signal('no-document');
    return;
  }

  if (isUiRendered()) return;

  var observer = null;
  try {
    if (global.MutationObserver) {
      observer = new MutationObserver(function () {
        if (isUiRendered() || state.signalled) {
          try { observer.disconnect(); } catch (e) {}
          observer = null;
        }
      });
      var target = global.document.getElementById('root') || global.document.body || global.document.documentElement;
      if (target) {
        observer.observe(target, { childList: true, subtree: true });
      }
    }
  } catch (e) {}

  // Fallback: 5.5 seconds maximum waiting time
  global.setTimeout(function () {
    if (observer) {
      try { observer.disconnect(); } catch (e) {}
      observer = null;
    }
    if (isUiRendered()) {
      return;
    }
    signal('fallback-timeout');
  }, 5500);
}
