/**
 * patches/startup_ready/error-capture.js - surface startup errors to native.
 */
var startupErrors = [];
var MAX_STARTUP_ERRORS = 50;
function isBenignStartupError(text) {
  return typeof text === 'string'
    && /ResizeObserver loop (?:completed with undelivered notifications|limit exceeded)/i.test(text);
}
function pushStartupError(full) {
  if (startupErrors.length >= MAX_STARTUP_ERRORS) {
    startupErrors.shift();
  }
  startupErrors.push(full);
}
try {
  global.addEventListener('error', function (ev) {
    var msg = ev && (ev.message || (ev.error && ev.error.message)) ? (ev.message || ev.error.message) : String(ev);
    if (isBenignStartupError(msg)) return;
    var src = ev && ev.filename ? (ev.filename + ':' + ev.lineno + ':' + ev.colno) : '';
    var full = '[JS Error ' + src + '] ' + msg;
    pushStartupError(full);
    console.error(full);
    if (!state.signalled && global.Android && typeof global.Android.onUiError === 'function') {
      global.Android.onUiError(global.__AG_NATIVE_BRIDGE_TOKEN__, full);
    }
  });
  global.addEventListener('unhandledrejection', function (ev) {
    var reason = ev && ev.reason ? (ev.reason.stack || ev.reason.message || String(ev.reason)) : 'unknown rejection';
    if (isBenignStartupError(reason)) return;
    var full = '[Unhandled Rejection] ' + reason;
    pushStartupError(full);
    console.error(full);
    if (!state.signalled && global.Android && typeof global.Android.onUiError === 'function') {
      global.Android.onUiError(global.__AG_NATIVE_BRIDGE_TOKEN__, full);
    }
  });
} catch (e) {}
