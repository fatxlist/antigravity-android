/**
 * patches/mobile_bridge/config.js - guard, state, and native bridge helpers.
 *
 * First fragment: if the patch already installed, exit the whole IIFE.
 * Zero dependency on minified identifiers inside upstream main.js.
 */
'use strict';

if (window.__agMobileBridge && window.__agMobileBridge.__installed) {
  return;
}

var global = window;
var doc = global.document;

var STORAGE_KEYS = {
  desktopMode: 'ag_desktop_mode',
  extraKeys: 'ag_extra_keys_visible',
  enterNewlineDesktop: 'ag_enter_newline_desktop',
  coreIdleStopTimeout: 'ag_core_idle_stop_timeout_ms',
  sidecarsEnabled: 'ag_enable_sidecars',
  oledBlack: 'ag_oled_black',
  reduceAnimations: 'ag_reduce_animations',
  pillTop: 'ag_mb_pill_top',
  previewPort: 'ag_mb_preview_port'
};

var PREVIEW_PRESETS = [3000, 5173, 8000, 8080];

var state = {
  installed: false,
  drawerOpen: false,
  lastEditable: null,
  lastTerminal: null,
  pendingShare: null,
  shareDeliveries: 0,
  extraKeyDispatches: 0,
  voiceDeliveries: 0,
  imagePastes: 0,
  pasteInterceptorInstalled: false,
  composerExpanded: false,
  desktopErgonomicsInstalled: false,
  dictating: false,
  voiceInterim: '',
  voiceServiceActive: false,
  voiceServiceMuted: false,
  voiceWsState: 'idle',
  voiceLastError: '',
  voiceMicLevel: 0,
  voiceMeterCleanup: null,
  activeVoiceSockets: [],
  activeMicTracks: [],
  toastTimer: 0,
  uiMounted: false
};

function getAndroid() {
  try {
    return global.Android || global.AndroidBridge || null;
  } catch (_) {
    return null;
  }
}

function getNativeToken() {
  try {
    return typeof global.__AG_NATIVE_BRIDGE_TOKEN__ === 'string'
      ? global.__AG_NATIVE_BRIDGE_TOKEN__
      : '';
  } catch (_) {
    return '';
  }
}

function readStorage(key) {
  try {
    return global.localStorage ? global.localStorage.getItem(key) : null;
  } catch (_) {
    return null;
  }
}

function writeStorage(key, val) {
  try {
    if (global.localStorage) global.localStorage.setItem(key, String(val));
  } catch (_) {}
}

var cachedDesktopMode = null;

function getDesktopModeState() {
  if (cachedDesktopMode !== null) return cachedDesktopMode;
  if (global.__AG_HOST_FLAGS__ && typeof global.__AG_HOST_FLAGS__.desktopMode === 'boolean') {
    cachedDesktopMode = global.__AG_HOST_FLAGS__.desktopMode;
    return cachedDesktopMode;
  }
  var android = getAndroid();
  try {
    if (android && typeof android.isDesktopMode === 'function') {
      cachedDesktopMode = !!android.isDesktopMode();
      return cachedDesktopMode;
    }
  } catch (_) {}
  cachedDesktopMode = readStorage(STORAGE_KEYS.desktopMode) === 'true';
  return cachedDesktopMode;
}

function setDesktopModeState(enabled) {
  var next = !!enabled;
  cachedDesktopMode = next;
  writeStorage(STORAGE_KEYS.desktopMode, next);
  var android = getAndroid();
  try {
    if (android && typeof android.setDesktopMode === 'function') {
      android.setDesktopMode(getNativeToken(), next);
      return true;
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] setDesktopMode failed:', e); } catch (_) {}
  }
  return false;
}

function getExtraKeysState() {
  var android = getAndroid();
  try {
    if (android && typeof android.isExtraKeysVisible === 'function') {
      return !!android.isExtraKeysVisible();
    }
  } catch (_) {}
  return readStorage(STORAGE_KEYS.extraKeys) === 'true';
}

function setExtraKeysState(visible) {
  var next = !!visible;
  writeStorage(STORAGE_KEYS.extraKeys, next);
  var android = getAndroid();
  try {
    if (android && typeof android.setExtraKeysVisible === 'function') {
      android.setExtraKeysVisible(getNativeToken(), next);
      return true;
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] setExtraKeysVisible failed:', e); } catch (_) {}
  }
  return false;
}

function getEnterNewlineDesktopState() {
  return readStorage(STORAGE_KEYS.enterNewlineDesktop) === 'true';
}

function setEnterNewlineDesktopState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.enterNewlineDesktop, next ? 'true' : 'false');
  return next;
}

function getReduceAnimationsState() {
  return readStorage(STORAGE_KEYS.reduceAnimations) !== 'false';
}

function setReduceAnimationsState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.reduceAnimations, next ? 'true' : 'false');
  if (typeof global.__agSetReduceAnimations === 'function') {
    global.__agSetReduceAnimations(next);
  }
  return next;
}

function getOledBlackState() {
  var stored = readStorage(STORAGE_KEYS.oledBlack);
  if (stored === 'false') return false;
  if (stored === 'true') return true;
  var android = getAndroid();
  try {
    if (android && typeof android.isOledBlack === 'function') {
      return android.isOledBlack(getNativeToken()) !== false;
    }
  } catch (_) {}
  return true;
}

function setOledBlackState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.oledBlack, next ? 'true' : 'false');
  if (typeof global.__agSetOledBlack === 'function') {
    global.__agSetOledBlack(next);
  }
  var android = getAndroid();
  try {
    if (android && typeof android.setOledBlack === 'function') {
      return !!android.setOledBlack(getNativeToken(), next);
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] setOledBlack failed:', e); } catch (_) {}
  }
  return next;
}

function getReduceAnimationsState() {
  return readStorage(STORAGE_KEYS.reduceAnimations) !== 'false';
}

function setReduceAnimationsState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.reduceAnimations, next ? 'true' : 'false');
  if (typeof global.__agSetReduceAnimations === 'function') {
    global.__agSetReduceAnimations(next);
  }
  return next;
}

function getCoreIdleStopTimeoutMs() {
  var android = getAndroid();
  try {
    if (android && typeof android.getCoreIdleStopTimeoutMs === 'function') {
      var nativeVal = Number(android.getCoreIdleStopTimeoutMs(getNativeToken()));
      if (!isNaN(nativeVal) && nativeVal >= 0) {
        return nativeVal;
      }
    }
  } catch (_) {}
  var stored = readStorage(STORAGE_KEYS.coreIdleStopTimeout);
  if (stored !== null && stored !== '') {
    var parsed = Number(stored);
    if (!isNaN(parsed) && parsed >= 0) return parsed;
  }
  return 300000;
}

function setCoreIdleStopTimeoutMs(timeoutMs) {
  var num = Number(timeoutMs);
  if (isNaN(num) || num < 0) num = 0;
  writeStorage(STORAGE_KEYS.coreIdleStopTimeout, String(num));
  var android = getAndroid();
  try {
    if (android && typeof android.setCoreIdleStopTimeoutMs === 'function') {
      var saved = Number(android.setCoreIdleStopTimeoutMs(getNativeToken(), num));
      if (!isNaN(saved) && saved >= 0) {
        writeStorage(STORAGE_KEYS.coreIdleStopTimeout, String(saved));
        return saved;
      }
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] setCoreIdleStopTimeoutMs failed:', e); } catch (_) {}
  }
  return num;
}

function getUiReclaimTimeoutMs() {
  var android = getAndroid();
  try {
    if (android && typeof android.getUiReclaimTimeoutMs === 'function') {
      var val = Number(android.getUiReclaimTimeoutMs(getNativeToken()));
      if (!isNaN(val) && val >= 0) return val;
    }
  } catch (_) {}
  return 180000;
}

function setUiReclaimTimeoutMs(timeoutMs) {
  var num = Number(timeoutMs);
  if (isNaN(num) || num < 0) num = 180000;
  var android = getAndroid();
  try {
    if (android && typeof android.setUiReclaimTimeoutMs === 'function') {
      var saved = Number(android.setUiReclaimTimeoutMs(getNativeToken(), num));
      if (!isNaN(saved) && saved >= 0) return saved;
    }
  } catch (_) {}
  return num;
}

function getSidecarsEnabledState() {
  var android = getAndroid();
  try {
    if (android && typeof android.isSidecarsEnabled === 'function') {
      return !!android.isSidecarsEnabled(getNativeToken());
    }
  } catch (_) {}
  return readStorage(STORAGE_KEYS.sidecarsEnabled) === 'true';
}

function setSidecarsEnabledState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.sidecarsEnabled, next ? 'true' : 'false');
  var android = getAndroid();
  try {
    if (android && typeof android.setSidecarsEnabled === 'function') {
      return !!android.setSidecarsEnabled(getNativeToken(), next);
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] setSidecarsEnabled failed:', e); } catch (_) {}
  }
  return next;
}

function getReduceAnimationsState() {
  return readStorage(STORAGE_KEYS.reduceAnimations) !== 'false';
}

function setReduceAnimationsState(enabled) {
  var next = !!enabled;
  writeStorage(STORAGE_KEYS.reduceAnimations, next ? 'true' : 'false');
  if (typeof global.__agSetReduceAnimations === 'function') {
    global.__agSetReduceAnimations(next);
  }
  return next;
}

function normalizeLocalPreviewUrl(raw) {
  var s = String(raw == null ? '' : raw).trim();
  if (!s) return '';
  if (/^\d{1,5}$/.test(s)) {
    var portNum = parseInt(s, 10);
    if (portNum < 1 || portNum > 65535) return '';
    return 'http://localhost:' + portNum;
  }
  if (/^(localhost|127\.0\.0\.1)(:\d{1,5})?(\/.*)?$/i.test(s)) {
    s = 'http://' + s;
  }
  try {
    var parsed = new URL(s);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return '';
    var host = (parsed.hostname || '').toLowerCase();
    if (host !== 'localhost' && host !== '127.0.0.1') return '';
    return parsed.toString();
  } catch (_) {
    return '';
  }
}

function triggerLocalPreview(rawUrl) {
  var url = normalizeLocalPreviewUrl(rawUrl);
  if (!url) return { ok: false, reason: 'invalid_url' };
  var android = getAndroid();
  try {
    if (android && typeof android.openLocalPreview === 'function') {
      var opened = android.openLocalPreview(getNativeToken(), url);
      if (opened === false) return { ok: false, reason: 'native_rejected' };
      return { ok: true, url: url };
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] openLocalPreview failed:', e); } catch (_) {}
    return { ok: false, reason: 'bridge_error' };
  }
  return { ok: false, reason: 'bridge_unavailable' };
}

function triggerRemotePortal() {
  var android = getAndroid();
  try {
    if (android && typeof android.openRemotePortal === 'function') {
      var opened = android.openRemotePortal(getNativeToken());
      if (opened === false) return { ok: false, reason: 'native_rejected' };
      return { ok: true, url: 'https://antigravity.google.com' };
    }
  } catch (e) {
    try { console.warn('[agMobileBridge] openRemotePortal failed:', e); } catch (_) {}
    return { ok: false, reason: 'bridge_error' };
  }
  return { ok: false, reason: 'bridge_unavailable' };
}
