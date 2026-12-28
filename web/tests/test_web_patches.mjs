#!/usr/bin/env node
/**
 * web/tests/test_web_patches.mjs
 * Unit & behavioral verification for web/generated bundles:
 *  - patches/mobile_bridge.js (Share Sheet, Extra-Keys, Quick Controls)
 *  - bridge.core.js (https ?port= resolution, random CSRF fallback)
 *  - patches/touch_model_menu.js (MutationObserver submenu reaction)
 *  - patch_main.py (graceful degradation on upstream signature drift)
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import vm from 'node:vm';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const WEB_DIR = path.resolve(__dirname, '..');
const GEN_DIR = path.join(WEB_DIR, 'generated');

function createMockDom() {
  const listeners = new Map();
  let activeElement = null;
  const elementsById = new Map();
  const allElements = [];

  class MockEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.bubbles = !!init.bubbles;
      this.cancelable = !!init.cancelable;
      this.composed = !!init.composed;
      this.defaultPrevented = false;
      this.target = null;
      this.currentTarget = null;
      Object.assign(this, init);
    }
    preventDefault() {
      if (this.cancelable) this.defaultPrevented = true;
    }
    stopPropagation() {}
    stopImmediatePropagation() {}
  }

  class MockKeyboardEvent extends MockEvent {
    constructor(type, init = {}) {
      super(type, init);
      this.key = init.key || '';
      this.code = init.code || '';
      this.keyCode = init.keyCode || 0;
      this.which = init.which || 0;
      this.ctrlKey = !!init.ctrlKey;
      this.shiftKey = !!init.shiftKey;
      this.altKey = !!init.altKey;
      this.metaKey = !!init.metaKey;
    }
  }

  class MockInputEvent extends MockEvent {
    constructor(type, init = {}) {
      super(type, init);
      this.inputType = init.inputType || '';
      this.data = init.data ?? null;
    }
  }

  class MockElement {
    constructor(tagName) {
      this.nodeType = 1;
      this.tagName = tagName.toUpperCase();
      this.attributes = new Map();
      this.children = [];
      this.parentNode = null;
      this.style = {
        _props: new Map(),
        setProperty(k, v) { this._props.set(k, String(v)); },
        getPropertyValue(k) { return this._props.get(k) || ''; }
      };
      this._id = '';
      this._className = '';
      this._value = '';
      this._textContent = '';
      this._listeners = new Map();
      this.isConnected = false;
      this.disabled = false;
      this.readOnly = false;
      this.type = tagName.toUpperCase() === 'INPUT' ? 'text' : '';
      this.selectionStart = 0;
      this.selectionEnd = 0;
      this.dispatched = [];
      this.classList = {
        _set: new Set(),
        add: (...cls) => {
          cls.forEach((c) => this.classList._set.add(c));
          this._className = Array.from(this.classList._set).join(' ');
        },
        remove: (...cls) => {
          cls.forEach((c) => this.classList._set.delete(c));
          this._className = Array.from(this.classList._set).join(' ');
        },
        toggle: (c, force) => {
          const has = this.classList._set.has(c);
          const next = force === undefined ? !has : !!force;
          if (next) this.classList._set.add(c);
          else this.classList._set.delete(c);
          this._className = Array.from(this.classList._set).join(' ');
          return next;
        },
        contains: (c) => this.classList._set.has(c)
      };
    }
    get id() { return this._id; }
    set id(v) {
      if (this._id) elementsById.delete(this._id);
      this._id = String(v);
      if (this._id) elementsById.set(this._id, this);
    }
    get className() { return this._className; }
    set className(v) {
      this._className = String(v);
      this.classList._set = new Set(this._className.split(/\s+/).filter(Boolean));
    }
    get value() { return this._value; }
    set value(v) {
      this._value = String(v);
      this.selectionStart = this._value.length;
      this.selectionEnd = this._value.length;
    }
    get textContent() {
      if (this._textContent) return this._textContent;
      return this.children.map((c) => c.textContent || '').join(' ');
    }
    set textContent(v) { this._textContent = String(v); }
    get isContentEditable() { return this.getAttribute('contenteditable') === 'true'; }
    setAttribute(k, v) { this.attributes.set(k, String(v)); }
    getAttribute(k) { return this.attributes.has(k) ? this.attributes.get(k) : null; }
    hasAttribute(k) { return this.attributes.has(k); }
    appendChild(child) {
      child.parentNode = this;
      this.children.push(child);
      markConnected(child, true);
      if (!allElements.includes(child)) allElements.push(child);
      return child;
    }
    removeChild(child) {
      const idx = this.children.indexOf(child);
      if (idx >= 0) this.children.splice(idx, 1);
      child.parentNode = null;
      markConnected(child, false);
      if (child._id) elementsById.delete(child._id);
      return child;
    }
    contains(other) {
      let cur = other;
      while (cur) {
        if (cur === this) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    closest(selector) {
      const parts = selector.split(',').map((s) => s.trim());
      let cur = this;
      while (cur) {
        for (const p of parts) {
          if (matchesSimple(cur, p)) return cur;
        }
        cur = cur.parentNode;
      }
      return null;
    }
    querySelector(selector) {
      const list = this.querySelectorAll(selector);
      return list[0] || null;
    }
    querySelectorAll(selector) {
      const parts = selector.split(',').map((s) => s.trim());
      const out = [];
      const walk = (node) => {
        for (const ch of node.children) {
          if (parts.some((p) => matchesSimple(ch, p))) out.push(ch);
          walk(ch);
        }
      };
      walk(this);
      return out;
    }
    focus() {
      activeElement = this;
      const ev = new MockEvent('focusin', { bubbles: true });
      ev.target = this;
      document.dispatchEvent(ev);
    }
    setSelectionRange(s, e) {
      this.selectionStart = s;
      this.selectionEnd = e;
    }
    getBoundingClientRect() {
      return { top: 400, left: 10, right: 350, bottom: 520, width: 340, height: 120 };
    }
    addEventListener(type, fn) {
      if (!this._listeners.has(type)) this._listeners.set(type, []);
      this._listeners.get(type).push(fn);
    }
    removeEventListener(type, fn) {
      const arr = this._listeners.get(type);
      if (!arr) return;
      const idx = arr.indexOf(fn);
      if (idx >= 0) arr.splice(idx, 1);
    }
    dispatchEvent(ev) {
      ev.target = ev.target || this;
      ev.currentTarget = this;
      this.dispatched.push(ev);
      const arr = this._listeners.get(ev.type) || [];
      for (const fn of [...arr]) fn(ev);
      return !ev.defaultPrevented;
    }
  }

  function markConnected(node, connected) {
    node.isConnected = connected;
    if (node._id) {
      if (connected) elementsById.set(node._id, node);
      else elementsById.delete(node._id);
    }
    for (const ch of node.children || []) markConnected(ch, connected);
  }

  function matchesSimple(el, sel) {
    if (!el || el.nodeType !== 1) return false;
    if (sel.startsWith('.')) return el.classList.contains(sel.slice(1));
    if (sel.startsWith('#')) return el.id === sel.slice(1);
    if (sel.startsWith('[')) {
      const m = sel.match(/^\[([^=\]]+)(?:="([^"]*)")?\]$/);
      if (!m) return false;
      return m[2] === undefined ? el.hasAttribute(m[1]) : el.getAttribute(m[1]) === m[2];
    }
    if (sel === 'textarea') return el.tagName === 'TEXTAREA';
    if (sel === 'input[type="text"]' || sel === 'input:not([type])') return el.tagName === 'INPUT';
    return el.tagName === sel.toUpperCase();
  }

  const head = new MockElement('head');
  const body = new MockElement('body');
  const documentElement = new MockElement('html');
  documentElement.isConnected = true;
  documentElement.appendChild(head);
  documentElement.appendChild(body);

  const document = {
    readyState: 'complete',
    head,
    body,
    documentElement,
    cookie: '',
    get activeElement() { return activeElement; },
    createElement(tag) { return new MockElement(tag); },
    createTextNode(txt) { return { nodeType: 3, textContent: txt }; },
    getElementById(id) { return elementsById.get(id) || null; },
    querySelector(sel) { return documentElement.querySelector(sel); },
    querySelectorAll(sel) { return documentElement.querySelectorAll(sel); },
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, []);
      listeners.get(type).push(fn);
    },
    removeEventListener(type, fn) {
      const arr = listeners.get(type);
      if (!arr) return;
      const idx = arr.indexOf(fn);
      if (idx >= 0) arr.splice(idx, 1);
    },
    dispatchEvent(ev) {
      const arr = listeners.get(ev.type) || [];
      for (const fn of [...arr]) fn(ev);
      return !ev.defaultPrevented;
    }
  };

  const storage = new Map();
  const localStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k)
  };

  const windowObj = {
    document,
    localStorage,
    innerHeight: 800,
    innerWidth: 400,
    location: { search: '', href: 'https://127.0.0.1:45157/' },
    URL,
    URLSearchParams,
    Event: MockEvent,
    KeyboardEvent: MockKeyboardEvent,
    InputEvent: MockInputEvent,
    ClipboardEvent: MockEvent,
    DragEvent: MockEvent,
    File: globalThis.File,
    atob: globalThis.atob,
    Uint8Array: globalThis.Uint8Array,
    HTMLTextAreaElement: MockElement,
    HTMLInputElement: MockElement,
    navigator: { maxTouchPoints: 5 },
    console,
    setTimeout,
    clearTimeout,
    setInterval: () => 1,
    clearInterval: () => {},
    crypto: globalThis.crypto,
    getComputedStyle: () => ({ display: 'block', visibility: 'visible', opacity: '1' })
  };
  windowObj.window = windowObj;
  windowObj.self = windowObj;

  return { windowObj, document, body, MockElement, MockEvent, MockKeyboardEvent };
}

// ---------------------------------------------------------------------------
// 1. Test patches/mobile_bridge.js
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body } = createMockDom();
  const calls = {
    desktop: [],
    extraKeys: [],
    sidecars: [],
    preview: [],
    remotePortal: [],
    voiceSvcStart: [],
    voiceSvcStop: [],
    voiceMute: [],
    webMicFocusAcquire: [],
    webMicFocusRelease: [],
    dictateStart: [],
    dictateStop: [],
    clipboardReads: []
  };
  let desktopState = false;
  let extraKeysState = false;
  let sidecarsState = false;
  let voiceSvcActive = false;
  let voiceMuted = false;
  let voiceDictating = false;
  let micPermState = 'prompt';
  let mockClipboardImg = null;
  let nextGumError = null;
  let nextGumStream = null;
  let audioCtxCreated = 0;
  let audioCtxClosed = 0;
  const pushedPaths = [];
  const winListeners = new Map();
  const dispatchedConvEvents = [];

  windowObj.location.pathname = '/';
  windowObj.CustomEvent = class MockCustomEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.detail = init.detail;
    }
  };
  windowObj.addEventListener = (type, fn) => {
    if (!winListeners.has(type)) winListeners.set(type, []);
    winListeners.get(type).push(fn);
  };
  windowObj.dispatchEvent = (ev) => {
    for (const fn of (winListeners.get(ev.type) || [])) fn(ev);
    return true;
  };
  windowObj.addEventListener('ag-open-conversation', (ev) => dispatchedConvEvents.push(ev.detail));
  windowObj.history = {
    pushState(_state, _title, url) {
      pushedPaths.push(String(url));
      windowObj.location.pathname = String(url);
    }
  };
  windowObj.navigator.mediaDevices = {
    async getUserMedia(constraints) {
      if (nextGumError) {
        const err = nextGumError;
        nextGumError = null;
        throw err;
      }
      if (nextGumStream) {
        const stream = nextGumStream;
        nextGumStream = null;
        return stream;
      }
      return { getAudioTracks: () => [] };
    }
  };

  windowObj.navigator.permissions = {
    query: async (desc) => ({ name: desc?.name || '', state: 'denied' })
  };

  // Lightweight mock WebSocket so we can verify /voice/ws auto-service hook
  class MockWebSocket {
    constructor(url, protocols) {
      this.url = url;
      this.protocols = protocols;
      this.readyState = 0;
      this.closed = false;
      this._listeners = new Map();
    }
    addEventListener(type, fn) {
      if (!this._listeners.has(type)) this._listeners.set(type, []);
      this._listeners.get(type).push(fn);
    }
    emit(type, extra = {}) {
      if (type === 'open') this.readyState = 1;
      if (type === 'close') this.readyState = 3;
      for (const fn of (this._listeners.get(type) || [])) fn({ type, target: this, ...extra });
    }
    close() {
      this.closed = true;
      this.emit('close');
    }
  }
  MockWebSocket.CONNECTING = 0;
  MockWebSocket.OPEN = 1;
  MockWebSocket.CLOSING = 2;
  MockWebSocket.CLOSED = 3;
  windowObj.WebSocket = MockWebSocket;

  windowObj.AudioContext = class MockAudioContext {
    constructor(opts) {
      this.opts = opts;
      audioCtxCreated++;
    }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
    createAnalyser() { return { fftSize: 256, frequencyBinCount: 128, getByteTimeDomainData() {}, disconnect() {} }; }
    close() { audioCtxClosed++; return Promise.resolve(); }
  };

  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-secret-123';
  windowObj.Android = {
    isDesktopMode: () => desktopState,
    setDesktopMode: (tok, v) => {
      if (tok === 'tok-secret-123') {
        desktopState = !!v;
        calls.desktop.push(!!v);
      }
    },
    isExtraKeysVisible: () => extraKeysState,
    setExtraKeysVisible: (v) => { extraKeysState = !!v; calls.extraKeys.push(!!v); },
    isSidecarsEnabled: () => sidecarsState,
    setSidecarsEnabled: (tok, v) => { sidecarsState = !!v; calls.sidecars.push({ tok, v: !!v }); return sidecarsState; },
    openLocalPreview: (tok, url) => { calls.preview.push({ tok, url }); return true; },
    openRemotePortal: (tok) => { calls.remotePortal.push(tok); return true; },
    startVoiceService: (tok) => { voiceSvcActive = true; calls.voiceSvcStart.push(tok); return true; },
    stopVoiceService: (tok) => { voiceSvcActive = false; voiceMuted = false; calls.voiceSvcStop.push(tok); return true; },
    setVoiceMuted: (tok, m) => { voiceMuted = !!m; calls.voiceMute.push({ tok, muted: !!m }); return true; },
    isVoiceServiceActive: () => voiceSvcActive,
    isVoiceMuted: () => voiceMuted,
    startVoiceDictation: (tok) => { voiceDictating = true; calls.dictateStart.push(tok); return true; },
    stopVoiceDictation: (tok) => { voiceDictating = false; calls.dictateStop.push(tok); return true; },
    isVoiceDictating: () => voiceDictating,
    getMicrophonePermissionState: () => micPermState,
    acquireWebMicAudioFocus: (tok) => { calls.webMicFocusAcquire.push(tok); return true; },
    releaseWebMicAudioFocus: (tok) => { calls.webMicFocusRelease.push(tok); return true; },
    hasClipboardImage: () => !!mockClipboardImg,
    readClipboardImage: (tok) => {
      calls.clipboardReads.push(tok);
      return JSON.stringify(mockClipboardImg || { ok: false, error: 'no_image' });
    }
  };

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  assert.equal(typeof windowObj.__agDeliverSharedPayload, 'function');
  assert.equal(typeof windowObj.__agExtraKey, 'function');
  assert.equal(document.getElementById('ag-mb-pill'), null, 'No floating Tools pill should clutter the chat/Swarm canvas');

  // Mount a native-like Settings -> Appearance screen and verify "Android Tools" card injects cleanly
  const settingsScreen = document.createElement('div');
  const appearanceSec = document.createElement('div');
  appearanceSec.className = 'space-y-2';
  const appearanceCard = document.createElement('div');
  appearanceCard.className = 'agy-card';
  appearanceCard.textContent = 'Appearance Theme Contrast Font';
  appearanceSec.appendChild(appearanceCard);
  settingsScreen.appendChild(appearanceSec);
  body.appendChild(settingsScreen);
  assert.equal(windowObj.__agMobileBridge.injectSettingsControls(), true, 'Android Tools should inject into Settings');
  assert.ok(document.getElementById('ag-mb-settings-section'), 'Android Tools section should exist inside Settings');

  // 1a. Share Sheet before composer exists -> buffers + shows banner
  const bufferedRes = windowObj.__agDeliverSharedPayload({
    subject: 'Bug report',
    text: 'Check this log',
    files: [{ name: 'crash.txt', path: '/data/user/0/com.agy/cache/shared/crash.txt', mime: 'text/plain' }]
  });
  assert.equal(bufferedRes.ok, true);
  assert.equal(bufferedRes.buffered, true);
  assert.ok(document.getElementById('ag-mb-share-banner'), 'Share banner should appear when composer missing');

  // Mount composer and tap banner action button -> inserts text and removes banner
  const composer = document.createElement('textarea');
  composer.setAttribute('placeholder', 'Ask anything...');
  body.appendChild(composer);
  const bannerBtn = document.getElementById('ag-mb-share-banner').children[0];
  bannerBtn.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.ok(composer.value.includes('Bug report'));
  assert.ok(composer.value.includes('Check this log'));
  assert.ok(composer.value.includes('/data/user/0/com.agy/cache/shared/crash.txt'));
  assert.equal(document.getElementById('ag-mb-share-banner'), null);

  // 1b. Extra-Keys in chat composer: '/' and '@' insert cleanly
  composer.value = '';
  composer.focus();
  windowObj.__agExtraKey('/', false);
  windowObj.__agExtraKey('@', false);
  assert.equal(composer.value, '/@');
  assert.ok(composer.dispatched.some((e) => e.type === 'input'), 'input event must be dispatched for React');

  // 1c. Extra-Keys in xterm terminal
  const xtermWrap = document.createElement('div');
  xtermWrap.className = 'xterm';
  const xtermArea = document.createElement('textarea');
  xtermArea.className = 'xterm-helper-textarea';
  xtermWrap.appendChild(xtermArea);
  body.appendChild(xtermWrap);
  xtermArea.focus();

  const receivedInput = [];
  xtermArea.addEventListener('input', (e) => receivedInput.push(e.data));

  const ctrlC = windowObj.__agExtraKey('c', true);
  assert.equal(ctrlC.target, 'terminal');
  assert.equal(ctrlC.ansi, '\x03');
  const ctrlD = windowObj.__agExtraKey('d', true);
  assert.equal(ctrlD.ansi, '\x04');
  const ctrlZ = windowObj.__agExtraKey('z', true);
  assert.equal(ctrlZ.ansi, '\x1a');
  const ctrlL = windowObj.__agExtraKey('l', true);
  assert.equal(ctrlL.ansi, '\x0c');
  const esc = windowObj.__agExtraKey('ESC', false);
  assert.equal(esc.ansi, '\x1b');
  const tab = windowObj.__agExtraKey('TAB', false);
  assert.equal(tab.ansi, '\t');
  const up = windowObj.__agExtraKey('ArrowUp', false);
  assert.equal(up.ansi, '\x1b[A');
  assert.deepEqual(receivedInput, ['\x03', '\x04', '\x1a', '\x0c', '\x1b', '\t', '\x1b[A']);

  // Verify no duplicate input when xterm consumes keydown via preventDefault()
  receivedInput.length = 0;
  xtermArea.addEventListener('keydown', (e) => { if (e.key === 'ArrowDown') e.preventDefault(); });
  windowObj.__agExtraKey('ArrowDown', false);
  assert.equal(receivedInput.length, 0, 'Should not double-inject when xterm handles keydown');

  // 1d. Settings "Android Tools" toggles & Localhost Preview
  document.getElementById('ag-mb-toggle-desktop').dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  document.getElementById('ag-mb-toggle-extrakeys').dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  document.getElementById('ag-mb-toggle-sidecars').dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  const oledToggle = document.getElementById('ag-mb-toggle-oled-black');
  assert.ok(oledToggle, 'AMOLED Pure Black toggle must exist in Android Tools');
  assert.equal(windowObj.__agMobileBridge.isOledBlack(), true, 'AMOLED Pure Black defaults on on pixel10');
  oledToggle.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.equal(windowObj.__agMobileBridge.isOledBlack(), false, 'AMOLED Pure Black toggle turns off');
  const m3Toggle = document.getElementById('ag-mb-toggle-m3-expressive');
  assert.ok(m3Toggle, 'Material 3 Expressive toggle must exist in Android Tools');
  assert.equal(windowObj.__agMobileBridge.isM3Expressive(), false, 'Material 3 Expressive defaults off');
  m3Toggle.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.equal(windowObj.__agMobileBridge.isM3Expressive(), true, 'Material 3 Expressive toggle turns on');
  const m3DynToggle = document.getElementById('ag-mb-toggle-m3-dynamic-color');
  assert.ok(m3DynToggle, 'Dynamic Color toggle must exist in Android Tools');
  assert.equal(windowObj.__agMobileBridge.isM3DynamicColor(), true, 'Dynamic Color defaults on');
  m3DynToggle.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.equal(windowObj.__agMobileBridge.isM3DynamicColor(), false, 'Dynamic Color toggle turns off');
  assert.deepEqual(calls.desktop, [true]);
  assert.deepEqual(calls.extraKeys, [true]);
  assert.deepEqual(calls.sidecars, [{ tok: 'tok-secret-123', v: true }]);
  assert.ok(!document.getElementById('ag-mb-styles').textContent.includes('backdrop-filter: blur(14px)'),
    'mobile_bridge drawer must not use expensive backdrop-filter blur');

  const goodPrev = windowObj.__agMobileBridge.openLocalPreview('5173');
  assert.equal(goodPrev.ok, true);
  assert.deepEqual(calls.preview, [{ tok: 'tok-secret-123', url: 'http://localhost:5173' }]);

  const badPrev = windowObj.__agMobileBridge.openLocalPreview('https://evil.example.com/');
  assert.equal(badPrev.ok, false);
  assert.equal(calls.preview.length, 1);

  // 1e. Native hide callback syncs drawer switch state
  assert.equal(typeof windowObj.__agExtraKeysVisibilityChanged, 'function');
  extraKeysState = false;
  windowObj.__agExtraKeysVisibilityChanged(false);
  assert.equal(document.getElementById('ag-mb-toggle-extrakeys').getAttribute('aria-checked'), 'false');

  // 1f. PC Remote Control button invokes Android.openRemotePortal(token)
  const remoteBtn = document.getElementById('ag-mb-remote-portal');
  assert.ok(remoteBtn, 'PC Remote Control button should be rendered in Quick Controls drawer');
  remoteBtn.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.deepEqual(calls.remotePortal, ['tok-secret-123']);

  // 1g. Native Voice Dictation button + __agDeliverVoiceText (interim + final)
  assert.equal(typeof windowObj.__agDeliverVoiceText, 'function');
  assert.equal(typeof windowObj.__agVoiceDictationStateChanged, 'function');
  const dictateBtn = document.getElementById('ag-mb-voice-dictate');
  assert.ok(dictateBtn, 'Voice Dictation button should be rendered in Quick Controls drawer');
  dictateBtn.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.deepEqual(calls.dictateStart, ['tok-secret-123']);

  composer.value = 'Hello';
  composer.focus();
  const interimRes = windowObj.__agDeliverVoiceText('world', false);
  assert.equal(interimRes.interim, true);
  assert.equal(composer.value, 'Hello', 'Interim transcript should not spam composer');

  const finalRes = windowObj.__agDeliverVoiceText('from Android voice', true);
  assert.equal(finalRes.inserted, true);
  assert.equal(composer.value, 'Hello from Android voice');

  // 1h. Non-invasive WebSocket hook for /voice/ws starts/stops VoiceForegroundService
  const otherWs = new windowObj.WebSocket('wss://127.0.0.1:45157/connect-websocket');
  otherWs.emit('open');
  assert.equal(calls.voiceSvcStart.length, 0, 'Non-voice WebSocket must not trigger VoiceForegroundService');

  const voiceWs = new windowObj.WebSocket('wss://127.0.0.1:45157/voice/ws', ['jetski-voice-proto']);
  voiceWs.emit('open');
  assert.deepEqual(calls.voiceSvcStart, ['tok-secret-123']);
  assert.ok(document.getElementById('ag-mb-voice-status').textContent.includes('Active'));

  // Notification shade Mute & Stop actions update state and close /voice/ws cleanly
  voiceMuted = true;
  windowObj.__agVoiceServiceStateChanged({ active: true, muted: true });
  assert.ok(document.getElementById('ag-mb-voice-status').textContent.includes('Muted'));
  voiceSvcActive = false;
  voiceMuted = false;
  windowObj.__agVoiceServiceStateChanged({ active: false, muted: false });
  assert.equal(voiceWs.closed, true, 'Stop Voice from notification should close active /voice/ws');
  assert.ok(document.getElementById('ag-mb-voice-status').textContent.includes('Idle'));

  // 1h-bis. Microphone permission shim overrides false WebView 'denied' using native state
  micPermState = 'prompt';
  const micPerm1 = await windowObj.navigator.permissions.query({ name: 'microphone' });
  assert.equal(micPerm1.state, 'prompt', 'Should map false WebView denied to prompt');
  micPermState = 'granted';
  const micPerm2 = await windowObj.navigator.permissions.query({ name: 'microphone' });
  assert.equal(micPerm2.state, 'granted', 'Should reflect native granted state');
  const otherPerm = await windowObj.navigator.permissions.query({ name: 'clipboard-read' });
  assert.equal(otherPerm.state, 'denied', 'Non-microphone permissions must pass through untouched');

  // 1h-ter. Notification deep-link (__agOpenConversation) + /voice/ws & getUserMedia diagnostics
  const clone = (o) => JSON.parse(JSON.stringify(o));
  assert.deepEqual(clone(windowObj.__agOpenConversation('')), { ok: false, reason: 'invalid_cascade_id' });
  assert.deepEqual(clone(windowObj.__agOpenConversation('../evil')), { ok: false, reason: 'invalid_cascade_id' });
  assert.deepEqual(clone(windowObj.__agOpenConversation('a/b')), { ok: false, reason: 'invalid_cascade_id' });
  assert.equal(pushedPaths.length, 0, 'Invalid cascade IDs must not mutate history');

  const convOpenRes = clone(windowObj.__agOpenConversation('conv-42_test'));
  assert.deepEqual(convOpenRes, { ok: true, cascadeId: 'conv-42_test', path: '/c/conv-42_test' });
  assert.deepEqual(pushedPaths, ['/c/conv-42_test']);
  assert.equal(dispatchedConvEvents.length, 1);
  assert.deepEqual(clone(dispatchedConvEvents[0]), { cascadeId: 'conv-42_test', path: '/c/conv-42_test' });
  assert.deepEqual(clone(windowObj.__agOpenConversation('conv-42_test')), {
    ok: true,
    cascadeId: 'conv-42_test',
    path: '/c/conv-42_test',
    unchanged: true
  });

  const voiceWsErr = new windowObj.WebSocket('wss://127.0.0.1:45157/voice/ws');
  voiceWsErr.emit('open');
  voiceWsErr.emit('close', { code: 1006, reason: 'network_lost' });
  const diagEl = document.getElementById('ag-mb-voice-diag');
  assert.equal(windowObj.__agMobileBridge.probe().voiceWsState, 'error');
  assert.ok(windowObj.__agMobileBridge.probe().voiceLastError.includes('1006'));
  assert.ok(windowObj.__agMobileBridge.probe().voiceLastError.includes('network_lost'));
  assert.equal(diagEl.style.display, 'block');
  assert.ok(diagEl.textContent.includes('network_lost'));
  assert.ok(document.getElementById('ag-mb-voice-status').textContent.includes('Error'));

  const gumErr = new Error('Permission denied');
  gumErr.name = 'NotAllowedError';
  nextGumError = gumErr;
  await assert.rejects(() => windowObj.navigator.mediaDevices.getUserMedia({ audio: true }));
  await Promise.resolve();
  assert.equal(windowObj.__agMobileBridge.probe().voiceWsState, 'error');
  assert.ok(windowObj.__agMobileBridge.probe().voiceLastError.includes('Microphone permission denied'));
  assert.ok(diagEl.textContent.includes('Microphone permission denied'));
  assert.ok(document.getElementById('ag-mb-toast').textContent.includes('Microphone permission denied'));
  assert.equal(calls.webMicFocusAcquire.length, 1, 'getUserMedia must acquire WebView mic AudioFocus');
  assert.equal(calls.webMicFocusRelease.length, 1, 'Rejected getUserMedia must release WebView mic AudioFocus');

  // 1h-quater. WebView mic AudioFocus lifecycle + gated AudioContext cleanup on track.stop()
  const makeMockTrack = () => {
    const tr = {
      readyState: 'live',
      enabled: true,
      stopped: false,
      addEventListener() {},
      stop() {
        this.stopped = true;
        this.readyState = 'ended';
      }
    };
    return tr;
  };
  const levelFillEl = document.getElementById('ag-mb-voice-level-fill');
  const levelFillParent = levelFillEl ? levelFillEl.parentNode : null;
  if (levelFillEl && levelFillParent) levelFillParent.removeChild(levelFillEl);

  const trackNoMeter = makeMockTrack();
  nextGumStream = { getAudioTracks: () => [trackNoMeter] };
  const acqBefore1 = calls.webMicFocusAcquire.length;
  const relBefore1 = calls.webMicFocusRelease.length;
  const ctxBefore1 = audioCtxCreated;
  const gumPromise1 = windowObj.navigator.mediaDevices.getUserMedia({ audio: true });
  assert.equal(calls.webMicFocusAcquire.length, acqBefore1 + 1, 'AudioFocus must be acquired synchronously before resolve');
  await gumPromise1;
  await Promise.resolve();
  assert.equal(audioCtxCreated, ctxBefore1, 'No AudioContext may be created when level meter element is absent');
  trackNoMeter.stop();
  assert.equal(calls.webMicFocusRelease.length, relBefore1 + 1, 'track.stop() must release AudioFocus even without ended event');

  if (levelFillEl && levelFillParent) levelFillParent.appendChild(levelFillEl);
  const trackWithMeter = makeMockTrack();
  nextGumStream = { getAudioTracks: () => [trackWithMeter] };
  const ctxBefore2 = audioCtxCreated;
  const closeBefore2 = audioCtxClosed;
  await windowObj.navigator.mediaDevices.getUserMedia({ audio: true });
  await Promise.resolve();
  assert.equal(audioCtxCreated, ctxBefore2 + 1, 'AudioContext should be created when meter element is mounted');
  trackWithMeter.stop();
  assert.equal(audioCtxClosed, closeBefore2 + 1, 'AudioContext must close immediately on track.stop()');

  const idleTrack = makeMockTrack();
  nextGumStream = { getAudioTracks: () => [idleTrack] };
  const relBeforeCleanup = calls.webMicFocusRelease.length;
  await windowObj.navigator.mediaDevices.getUserMedia({ audio: true });
  await Promise.resolve();
  windowObj.__agCleanupIdleWebAudio();
  assert.equal(idleTrack.stopped, true, 'cleanupIdleWebAudio must stop orphaned tracks when no /voice/ws is active');
  assert.equal(calls.webMicFocusRelease.length, relBeforeCleanup + 1, 'cleanupIdleWebAudio must release AudioFocus when idle');

  const activeWs = new windowObj.WebSocket('wss://127.0.0.1:45157/voice/ws', ['jetski-voice-proto']);
  activeWs.emit('open');
  const liveTrack = makeMockTrack();
  nextGumStream = { getAudioTracks: () => [liveTrack] };
  await windowObj.navigator.mediaDevices.getUserMedia({ audio: true });
  await Promise.resolve();
  windowObj.__agCleanupIdleWebAudio();
  assert.equal(liveTrack.stopped, false, 'cleanupIdleWebAudio must not kill active /voice/ws mic tracks');
  liveTrack.stop();
  activeWs.close();

  // 1i. Clipboard image paste (__agDeliverPastedImage, paste interceptor, no-double-paste, fallbacks)
  assert.equal(typeof windowObj.__agDeliverPastedImage, 'function');
  const tinyPngB64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
  const pastedFiles = [];
  const droppedFiles = [];
  let acceptPaste = true;
  composer.addEventListener('paste', (ev) => {
    if (!acceptPaste) return;
    const items = Array.from(ev.clipboardData?.items || []);
    const fileItem = items.find((it) => it.kind === 'file');
    if (fileItem) {
      ev.preventDefault();
      pastedFiles.push(fileItem.getAsFile());
    }
  });
  composer.addEventListener('drop', (ev) => {
    const files = Array.from(ev.dataTransfer?.files || []);
    if (files.length > 0) {
      ev.preventDefault();
      droppedFiles.push(files[0]);
    }
  });

  // Direct delivery (IME commitContent / OnReceiveContentListener)
  composer.focus();
  const imgRes = windowObj.__agDeliverPastedImage(tinyPngB64, 'image/png', 'screenshot.png');
  assert.equal(imgRes.ok, true);
  assert.equal(imgRes.method, 'paste');
  assert.equal(pastedFiles.length, 1);
  assert.equal(pastedFiles[0].name, 'screenshot.png');
  assert.equal(pastedFiles[0].type, 'image/png');
  assert.equal(droppedFiles.length, 0, 'Must not double-attach via drop when paste was consumed');

  // Empty WebView paste event falls back to Android.readClipboardImage(token) without re-entry loop
  mockClipboardImg = { ok: true, base64: tinyPngB64, mime: 'image/jpeg', name: 'clip.jpg' };
  const emptyPaste = new windowObj.Event('paste', { bubbles: true, cancelable: true });
  emptyPaste.clipboardData = { files: [], items: [], getData: () => '' };
  emptyPaste.target = composer;
  document.dispatchEvent(emptyPaste);
  assert.equal(emptyPaste.defaultPrevented, true, 'Empty paste should be intercepted when Android clipboard has image');
  assert.deepEqual(calls.clipboardReads, ['tok-secret-123']);
  assert.equal(pastedFiles.length, 2);
  assert.equal(pastedFiles[1].name, 'clip.jpg');

  // Native WebView paste that already carries an image must NOT trigger duplicate Android read
  const nativeImgPaste = new windowObj.Event('paste', { bubbles: true, cancelable: true });
  nativeImgPaste.clipboardData = { files: [{ type: 'image/png' }], items: [], getData: () => '' };
  nativeImgPaste.target = composer;
  document.dispatchEvent(nativeImgPaste);
  assert.equal(calls.clipboardReads.length, 1, 'Should not read Android clipboard if WebView already supplied image');

  // When composer ignores paste, fallback attaches once via drop
  acceptPaste = false;
  const dropRes = windowObj.__agDeliverPastedImage(tinyPngB64, 'image/webp', 'fallback.webp');
  assert.equal(dropRes.ok, true);
  assert.equal(dropRes.method, 'drop');
  assert.equal(droppedFiles.length, 1);
  assert.equal(droppedFiles[0].name, 'fallback.webp');

  // Quick Controls "Paste Image" button reads native clipboard and attaches
  acceptPaste = true;
  const pasteImgBtn = document.getElementById('ag-mb-paste-image');
  assert.ok(pasteImgBtn, 'Paste Image button should be rendered in Quick Controls');
  pasteImgBtn.dispatchEvent(new windowObj.Event('click', { bubbles: true, cancelable: true }));
  assert.equal(calls.clipboardReads.length, 2);
  assert.equal(pastedFiles.length, 3);

  // 1j. Confirm programmatic drawer fallback also works cleanly when Settings is not mounted
  settingsScreen.parentNode.removeChild(settingsScreen);
  assert.equal(document.getElementById('ag-mb-settings-section'), null);
  windowObj.__agMobileBridge.openDrawer();
  assert.ok(document.getElementById('ag-mb-drawer').classList.contains('ag-mb-open'));
  windowObj.__agMobileBridge.closeDrawer();
  assert.equal(document.getElementById('ag-mb-drawer').classList.contains('ag-mb-open'), false);
  assert.equal(document.getElementById('ag-mb-pill'), null, 'Still zero floating pill after programmatic drawer');

  console.log('test mobile_bridge.js: OK');
}

// ---------------------------------------------------------------------------
// 2. Test bridge.core.js (https ?port=, random CSRF fallback, /voice/health retry)
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  windowObj.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
  const nativeNotifications = [];
  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-core-notify';
  windowObj.Android = {
    showAgentNotification: (tok, title, body, tag, silent) => {
      nativeNotifications.push({ tok, title, body, tag, silent });
      return true;
    }
  };
  let vhAttempts = 0;
  windowObj.fetch = async (url) => {
    if (String(url).includes('/voice/health')) {
      vhAttempts++;
      if (vhAttempts === 1) throw new Error('ECONNREFUSED');
      if (vhAttempts === 2) return { status: 503, ok: false };
      return { status: 200, ok: true };
    }
    return { status: 200, ok: true };
  };
  const code = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  assert.equal(windowObj.__AG_ENDPOINTS__.core_http, 'https://127.0.0.1:45123');
  assert.equal(windowObj.__agBridgeCore.baseOrigin(), 'https://127.0.0.1:45123');

  const csrf1 = windowObj.__APP_CONFIG__.csrfToken;
  assert.ok(csrf1 && csrf1.length >= 16, 'CSRF fallback should be non-empty random token');
  assert.notEqual(csrf1, 'agy-standalone-token', 'Hardcoded CSRF fallback must be removed');
  assert.equal(windowObj.__agBridgeCore.syncCsrf(), csrf1, 'Fallback CSRF should remain stable within session');

  const vhResp = await windowObj.fetch('/voice/health');
  assert.equal(vhResp.status, 200, '/voice/health should retry transient cold-boot failures');
  assert.equal(vhAttempts, 3);

  const webNote = new windowObj.Notification('Build Ready', {
    body: 'Completed successfully',
    tag: 'turn_99',
    silent: false
  });
  assert.equal(webNote.title, 'Build Ready');
  assert.deepEqual(nativeNotifications, [{
    tok: 'tok-core-notify',
    title: 'Build Ready',
    body: 'Completed successfully',
    tag: 'turn_99',
    silent: false
  }], 'Notification polyfill should forward web notifications to Android.showAgentNotification');

  console.log('test bridge.core.js: OK');
}

// ---------------------------------------------------------------------------
// 3. Test touch_model_menu.js (MutationObserver reaction & cleanup)
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body } = createMockDom();
  const observers = [];
  windowObj.MutationObserver = class MockMutationObserver {
    constructor(cb) {
      this.cb = cb;
      this.disconnected = false;
      observers.push(this);
    }
    observe() {}
    disconnect() { this.disconnected = true; }
  };
  windowObj.PointerEvent = windowObj.Event;
  windowObj.MouseEvent = windowObj.Event;

  const row = document.createElement('div');
  row.setAttribute('role', 'menuitem');
  const group = document.createElement('div');
  group.setAttribute('data-testid', 'model-selector-effort-group');
  row.appendChild(group);
  body.appendChild(row);

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'touch_model_menu.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  // Tap row -> starts openSubmenu observer
  row.dispatchEvent(new windowObj.Event('pointerdown', { bubbles: true, cancelable: true, button: 0 }));
  assert.ok(observers.length >= 2, 'openSubmenu should attach a MutationObserver');
  const openObs = observers[observers.length - 1];

  // Base UI highlights the row immediately -> observer triggers ArrowRight immediately
  row.setAttribute('data-highlighted', '');
  openObs.cb([]);
  assert.ok(row.dispatched.some((e) => e.type === 'keydown' && e.key === 'ArrowRight'), 'MutationObserver should send ArrowRight immediately on highlight');

  // Base UI mounts effort options -> observer cleans up and disconnects
  const opt = document.createElement('div');
  opt.setAttribute('data-testid', 'model-selector-effort-option');
  body.appendChild(opt);
  openObs.cb([]);
  assert.equal(openObs.disconnected, true, 'MutationObserver should disconnect once options open');

  console.log('test touch_model_menu.js: OK');
}

// ---------------------------------------------------------------------------
// 4. Test patch_main.py graceful fallback on changed upstream signatures
// ---------------------------------------------------------------------------
{
  const tmpFile = path.join(os.tmpdir(), `agy-drift-main-${Date.now()}.js`);
  const dummySrc = 'const completelyChangedUpstream = () => "hello";\n';
  fs.writeFileSync(tmpFile, dummySrc, 'utf8');
  try {
    const py = process.platform === 'win32' ? 'python' : 'python3';
    execFileSync(py, [path.join(WEB_DIR, 'patch_main.py'), tmpFile], { stdio: 'pipe' });
    assert.equal(fs.readFileSync(tmpFile, 'utf8'), dummySrc, 'Unmatched main.js must remain untouched');
  } finally {
    try { fs.unlinkSync(tmpFile); } catch (_) {}
  }
  console.log('test patch_main.py graceful fallback: OK');
}

// ---------------------------------------------------------------------------
// 5. Test patches/web_optimizations.js (IME resize/RO deferral + safe-area CSS)
// ---------------------------------------------------------------------------
{
  const { windowObj, document } = createMockDom();

  class MockEventTarget {
    constructor() {
      this._etListeners = new Map();
    }
    addEventListener(type, fn) {
      if (!this._etListeners.has(type)) this._etListeners.set(type, []);
      this._etListeners.get(type).push(fn);
    }
    removeEventListener(type, fn) {
      const arr = this._etListeners.get(type);
      if (!arr) return;
      const idx = arr.indexOf(fn);
      if (idx >= 0) arr.splice(idx, 1);
    }
    dispatchEvent(ev) {
      const arr = this._etListeners.get(ev.type) || [];
      for (const fn of [...arr]) fn.call(this, ev);
      return true;
    }
  }

  class MockResizeObserver {
    constructor(cb) {
      this.cb = cb;
      this.disconnected = false;
      MockResizeObserver.instances.push(this);
    }
    observe() {}
    disconnect() { this.disconnected = true; }
    trigger(entries) {
      if (!this.disconnected) this.cb(entries, this);
    }
  }
  MockResizeObserver.instances = [];

  const vv = new MockEventTarget();
  vv.height = 800;
  windowObj.EventTarget = MockEventTarget;
  windowObj.HTMLElement = function () {};
  windowObj.HTMLElement.prototype = { focus() {} };
  windowObj.ResizeObserver = MockResizeObserver;
  windowObj.visualViewport = vv;
  windowObj._etListeners = new Map();
  Object.setPrototypeOf(windowObj, MockEventTarget.prototype);

  const addedWorklets = [];
  class MockAudioContext {
    constructor(opts) {
      this.sampleRate = opts?.sampleRate || 48000;
      this.state = 'suspended';
      this._loadedModules = new Set();
      this.audioWorklet = {
        addModule: async (url) => {
          addedWorklets.push(url);
          this._loadedModules.add(url);
        }
      };
    }
    async resume() { this.state = 'running'; }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
  }
  class MockAudioWorkletNode {
    constructor(ctx, name) {
      if (!ctx._loadedModules.size) {
        throw new Error(`AudioWorkletNode ${name} constructed before addModule finished`);
      }
      this.name = name;
    }
  }
  windowObj.AudioContext = MockAudioContext;
  windowObj.AudioWorkletNode = MockAudioWorkletNode;

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  const ctx = vm.createContext(windowObj);
  vm.runInContext(code, ctx);
  const winProxy = vm.runInContext('window', ctx);

  const injectedStyle = document.head.querySelector('[data-agy="web-optimizations"]');
  assert.ok(injectedStyle, 'web-optimizations style tag should be injected');
  assert.ok(injectedStyle.textContent.includes('--agy-safe-top'), 'Safe-area top CSS variable must be defined');
  assert.ok(injectedStyle.textContent.includes('--agy-safe-bottom'), 'Safe-area bottom CSS variable must be defined');
  assert.ok(injectedStyle.textContent.includes('html.agy-extra-keys'), 'Extra-keys bottom safe-area override must be present');
  assert.ok(injectedStyle.textContent.includes('[data-turn-content]'), 'Turn content must be a contain target');
  assert.ok(/\[data-turn-content\][^}]*contain: layout style/s.test(injectedStyle.textContent), 'Turn content must isolate layout/style without content-visibility on latest');
  assert.ok(injectedStyle.textContent.includes('[data-agy-turn="final"]'), 'Finalized offscreen turns must use single [data-agy-turn="final"] rule');
  assert.ok(injectedStyle.textContent.includes('overflow-anchor: auto'), 'Autoscroll viewport must preserve overflow-anchor: auto');
  assert.ok(injectedStyle.textContent.includes('contain-intrinsic-size: auto var(--agy-turn-h, 220px)'), 'Finalized turns must use measured --agy-turn-h');
  assert.ok(!injectedStyle.textContent.includes('.scroll-mt-4:not([data-turn-content="latest"])'), 'Competing broad content-visibility selector must be removed');
  assert.ok(injectedStyle.textContent.includes('content-visibility: auto'), 'Scoped content-visibility:auto must be enabled');
  assert.ok(injectedStyle.textContent.includes('contain-intrinsic-size: auto'), 'contain-intrinsic-size:auto must be paired with content-visibility');
  assert.equal(document.documentElement.classList.contains('no-animations'), true, 'no-animations class must be opt-out (on by default)');
  winProxy.__agSetReduceAnimations(false);
  assert.equal(document.documentElement.classList.contains('no-animations'), false, '__agSetReduceAnimations(false) must disable no-animations');
  winProxy.__agSetReduceAnimations(true);
  assert.equal(document.documentElement.classList.contains('no-animations'), true, '__agSetReduceAnimations(true) must enable no-animations');
  winProxy.__agSetReduceAnimations(false);
  assert.ok(!injectedStyle.textContent.includes('overflow: visible !important'), 'shimmer text must never force overflow:visible (prevents timer overlap)');
  assert.ok(injectedStyle.textContent.includes('.animate-shimmer-text'), 'shimmer override must be present');
  assert.ok(injectedStyle.textContent.includes('agy-compositor-pulse'), 'compositor low-FPS pulse keyframes must be present');
  assert.ok(injectedStyle.textContent.includes('steps('), 'low-FPS stepped animation timing must be present');
  assert.ok(!injectedStyle.textContent.includes('will-change: transform'), 'permanent will-change: transform must be removed');
  assert.ok(injectedStyle.textContent.includes('[data-testid="autoscroll-viewport"],'), 'Autoscroll viewport must suppress its mask-image');
  assert.ok(!injectedStyle.textContent.includes('.settings-modal-container, .onboarding-shell'), 'Settings inner safe-area padding must not apply to non-fullscreen dialogs');
  assert.ok(injectedStyle.textContent.includes('.settings-modal-container.rounded-none, .onboarding-shell'), 'Fullscreen portrait Settings and onboarding must keep safe-area padding');
  assert.ok(injectedStyle.textContent.includes('.settings-modal-backdrop:not(.p-0)'), 'Non-fullscreen Settings modal must apply safe-area padding on backdrop');
  assert.ok(injectedStyle.textContent.includes('@media (orientation: landscape) and (max-height: 540px)'), 'Phone landscape media query must be present');

  let resizeCalls = 0;
  let vvResizeCalls = 0;
  let removedResizeCalls = 0;
  const onWinResize = () => { resizeCalls++; };
  const onRemovedResize = () => { removedResizeCalls++; };
  winProxy.addEventListener('resize', onWinResize);
  winProxy.addEventListener('resize', onRemovedResize);
  winProxy.removeEventListener('resize', onRemovedResize);
  vv.addEventListener('resize', () => { vvResizeCalls++; });

  let roActiveCalls = 0;
  let roDisconnectedCalls = 0;
  const roActive = new winProxy.ResizeObserver(() => { roActiveCalls++; });
  const roStale = new winProxy.ResizeObserver(() => { roDisconnectedCalls++; });
  const origActiveInst = MockResizeObserver.instances[0];
  const origStaleInst = MockResizeObserver.instances[1];

  winProxy.__agSetImeAnimating(true);
  assert.equal(winProxy.__agIsImeAnimating(), true);

  // Fire multiple resize & ResizeObserver frames during IME transition
  vv.height = 600;
  winProxy.dispatchEvent(new winProxy.Event('resize'));
  winProxy.dispatchEvent(new winProxy.Event('resize'));
  vv.dispatchEvent(new winProxy.Event('resize'));
  origActiveInst.trigger([{ target: 'box1' }]);
  origActiveInst.trigger([{ target: 'box2' }]);
  origStaleInst.trigger([{ target: 'stale' }]);
  roStale.disconnect();

  assert.equal(resizeCalls, 0, 'window.resize must be deferred during IME animation');
  assert.equal(vvResizeCalls, 0, 'visualViewport.resize must be deferred during IME animation');
  assert.equal(roActiveCalls, 0, 'ResizeObserver must be deferred during IME animation');

  winProxy.__agSetImeAnimating(false);
  assert.equal(winProxy.__agIsImeAnimating(), false);
  assert.equal(resizeCalls, 1, 'Deferred window.resize must flush once on IME animation end');
  assert.equal(vvResizeCalls, 1, 'Deferred visualViewport.resize must flush once on IME animation end');
  assert.equal(removedResizeCalls, 0, 'Removed resize listener must not fire');
  assert.equal(roActiveCalls, 1, 'Deferred ResizeObserver must flush once with latest entries');
  assert.equal(roDisconnectedCalls, 0, 'Disconnected ResizeObserver must not flush after disconnect()');

  // Verify IME scroll-anchor observer keeps autoscroll-viewport pinned during height changes
  const viewportEl = document.createElement('div');
  viewportEl.setAttribute('data-testid', 'autoscroll-viewport');
  viewportEl.clientHeight = 700;
  viewportEl.scrollHeight = 1400;
  viewportEl.scrollTop = 700;
  document.body.appendChild(viewportEl);

  const roCountBeforeIme = MockResizeObserver.instances.length;
  winProxy.__agSetImeAnimating(true);
  assert.equal(document.documentElement.classList.contains('agy-ime-animating'), true);
  assert.equal(MockResizeObserver.instances.length, roCountBeforeIme + 1);
  const imeAnchorObs = MockResizeObserver.instances[roCountBeforeIme];

  viewportEl.clientHeight = 420;
  imeAnchorObs.trigger([{ target: viewportEl }]);
  assert.equal(viewportEl.scrollTop, 980, 'scrollTop must stay pinned to bottom while shrinking');

  viewportEl.clientHeight = 700;
  imeAnchorObs.trigger([{ target: viewportEl }]);
  assert.equal(viewportEl.scrollTop, 700, 'scrollTop must stay pinned to bottom while expanding');

  winProxy.__agSetImeAnimating(false);
  assert.equal(document.documentElement.classList.contains('agy-ime-animating'), false);
  assert.equal(imeAnchorObs.disconnected, true, 'IME scroll-anchor observer must disconnect on end');
  document.body.removeChild(viewportEl);

  // Verify 48kHz Live Voice AudioContext loads audioWorklet synchronously when awaited
  const voiceCtx = new winProxy.AudioContext({ sampleRate: 48000 });
  await voiceCtx.resume();
  await voiceCtx.audioWorklet.addModule('data:application/javascript;base64,test');
  const node = new winProxy.AudioWorkletNode(voiceCtx, 'audio-streaming-processor');
  assert.equal(node.name, 'audio-streaming-processor');
  assert.equal(addedWorklets.length, 1, '48kHz audioWorklet.addModule must execute eagerly, not be stubbed');

  console.log('test web_optimizations.js: OK');
}

// ---------------------------------------------------------------------------
// 6. Test patches/theme_sync.js (surface color prefers mobile-layout over body)
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body } = createMockDom();
  const syncedColors = [];
  windowObj.__AG_HOST_THEME__ = 'light';
  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-theme';
  windowObj.Android = {
    getTheme: () => 'light',
    setThemeByUser: () => true,
    onVisualThemeChanged: () => {},
    setSurfaceColor: (tok, hex) => {
      if (tok === 'tok-theme') syncedColors.push(hex);
      return true;
    }
  };
  const mobileLayout = document.createElement('div');
  mobileLayout.setAttribute('data-testid', 'mobile-layout');
  body.appendChild(mobileLayout);
  body.style.backgroundColor = 'rgb(0, 0, 0)';
  mobileLayout.style.backgroundColor = 'rgb(255, 255, 255)';
  windowObj.getComputedStyle = (el) => ({
    backgroundColor: el?.style?.backgroundColor || 'transparent'
  });

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'theme_sync.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  assert.ok(syncedColors.includes('#ffffff'), 'Surface sync should read [data-testid="mobile-layout"] background before body');
  console.log('test theme_sync.js: OK');
}

// ---------------------------------------------------------------------------
// 7. Test mobile_bridge.js Settings MutationObserver streaming leaf filter
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body } = createMockDom();
  const rootEl = document.createElement('div');
  rootEl.id = 'root';
  body.appendChild(rootEl);

  const scheduled = [];
  let timerSeq = 1;
  windowObj.setTimeout = (_fn, delay) => {
    scheduled.push(delay);
    return timerSeq++;
  };
  windowObj.clearTimeout = () => {};

  const observers = [];
  windowObj.MutationObserver = class MockMutationObserver {
    constructor(cb) {
      this.cb = cb;
      observers.push(this);
    }
    observe() {}
    disconnect() {}
  };

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  assert.equal(observers.length, 1, 'mobile_bridge should install one Settings MutationObserver');
  const obs = observers[0];

  // Streaming leaf elements (SPAN, P, CODE) must NOT schedule Settings DOM scans
  const spanNode = document.createElement('span');
  const codeNode = document.createElement('code');
  obs.cb([{ addedNodes: [spanNode, codeNode] }]);
  assert.equal(scheduled.length, 0, 'Streaming leaf nodes should be skipped without scheduling Settings scan');

  // Container carrying .agy-card SHOULD schedule a 200ms debounced Settings scan
  const cardNode = document.createElement('div');
  cardNode.className = 'agy-card';
  obs.cb([{ addedNodes: [cardNode] }]);
  assert.deepEqual(scheduled, [200], 'Adding .agy-card should schedule Settings scan with 200ms debounce');

  // Once #ag-mb-settings-section is mounted and connected, observer should early-return
  const mountedSec = document.createElement('div');
  mountedSec.id = 'ag-mb-settings-section';
  body.appendChild(mountedSec);
  obs.cb([{ addedNodes: [cardNode] }]);
  assert.equal(scheduled.length, 1, 'Mounted #ag-mb-settings-section should skip re-scanning mutations');

  console.log('test mobile_bridge.js observer filter: OK');
}

// ---------------------------------------------------------------------------
// 8. Test bridge.core.js wrapStreamingFetch per-stream recovery & multi-chunk
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  const winListeners = new Map();
  windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  windowObj.ReadableStream = globalThis.ReadableStream;
  windowObj.Response = globalThis.Response;
  windowObj.AbortController = globalThis.AbortController;
  windowObj.addEventListener = (type, fn) => {
    if (!winListeners.has(type)) winListeners.set(type, []);
    winListeners.get(type).push(fn);
  };
  windowObj.dispatchEvent = (ev) => {
    for (const fn of (winListeners.get(ev.type) || [])) fn(ev);
    return true;
  };

  let controllerRef;
  windowObj.fetch = async () => {
    const body = new globalThis.ReadableStream({
      start(controller) {
        controllerRef = controller;
        controller.enqueue(new Uint8Array([1, 2]));
        controller.enqueue(new Uint8Array([3, 4]));
      }
    });
    return new globalThis.Response(body, { status: 200, statusText: 'OK' });
  };

  const code = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  const resp = await windowObj.fetch(
    'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates',
    { method: 'POST', body: '{}' }
  );
  assert.equal(windowObj.__agBridgeCore.getActiveStreamCount(), 1, 'Streaming RPC should register active stream closer');

  const reader = resp.body.getReader();
  const c1 = await reader.read();
  assert.equal(c1.done, false);
  assert.deepEqual(Array.from(c1.value), [1, 2]);
  const c2 = await reader.read();
  assert.equal(c2.done, false);
  assert.deepEqual(Array.from(c2.value), [3, 4]);

  // Next read awaits server chunk or host resume; dispatching agy:host-resume must close cleanly
  const pendingRead = reader.read();
  windowObj.dispatchEvent(new windowObj.Event('agy:host-resume'));
  const c3 = await pendingRead;
  assert.equal(c3.done, true, 'agy:host-resume must resolve pending wrapped read cleanly with done: true');
  assert.equal(windowObj.__agBridgeCore.getActiveStreamCount(), 0, 'Active stream closer must be removed after resume');

  console.log('test bridge.core.js streaming recovery: OK');
}

// ---------------------------------------------------------------------------
// 9. Test patches/account_switcher.js (vault sync + Settings UI section/screen)
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  const dispatchedEvents = [];
  let activeId = 'alice@example.com';
  const accountsDb = [
    { id: 'alice@example.com', email: 'alice@example.com', name: 'Alice', tier: 'Pro', active: true },
    {
      id: 'bob@example.com',
      email: 'bob@example.com',
      name: 'Bob',
      tier: 'Free',
      active: false,
      healthy: false,
      quotaLimitedUntilMs: Date.now() + 3600000,
      quotaSnapshot: {
        earliestResetAtMs: Date.now() + 3600000,
        buckets: [{ label: 'Gemini Models · 5h limit', remainingFraction: 0.4, resetAtMs: Date.now() + 3600000 }]
      }
    }
  ];
  const calls = { sync: [], switched: [], removed: [], restarted: 0, authChecks: 0, refreshes: 0 };

  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'acct-tok';
  windowObj.CustomEvent = class MockCustomEvent {
    constructor(type, init = {}) {
      this.type = type;
      this.detail = init.detail;
    }
  };
  windowObj.addEventListener = () => {};
  windowObj.removeEventListener = () => {};
  windowObj.dispatchEvent = (ev) => {
    dispatchedEvents.push(ev.type);
    return true;
  };
  windowObj.Android = {
    listSavedAccounts(tok) {
      assert.equal(tok, 'acct-tok');
      return JSON.stringify(accountsDb.map((a) => ({ ...a, active: a.id === activeId })));
    },
    syncCurrentAccount(tok, profileJson) {
      assert.equal(tok, 'acct-tok');
      calls.sync.push(JSON.parse(profileJson));
      return this.listSavedAccounts(tok);
    },
    switchSavedAccount(tok, id) {
      assert.equal(tok, 'acct-tok');
      calls.switched.push(id);
      activeId = id;
      return JSON.stringify({ ok: true, accountId: id, email: id, accounts: JSON.parse(this.listSavedAccounts(tok)) });
    },
    removeSavedAccount(tok, id) {
      assert.equal(tok, 'acct-tok');
      calls.removed.push(id);
      const idx = accountsDb.findIndex((a) => a.id === id);
      if (idx >= 0) accountsDb.splice(idx, 1);
      return this.listSavedAccounts(tok);
    },
    restartCoreForAccountSwitch(tok) {
      assert.equal(tok, 'acct-tok');
      calls.restarted += 1;
    }
  };

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'account_switcher.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  assert.ok(windowObj.__agAccountSwitcher, '__agAccountSwitcher should be installed');
  const firstSync = windowObj.__agAccountSwitcher.syncProfile(
    { email: 'alice@example.com', name: 'Alice', userTier: { description: 'Pro' } },
    { project: 'proj-1', location: 'us-central1', isGcpTos: true }
  );
  assert.equal(firstSync.length, 2);
  assert.equal(calls.sync.length, 1);
  assert.equal(calls.sync[0].projectId, 'proj-1');
  assert.ok(dispatchedEvents.includes('ag:accounts-updated'));

  // Repeating same payload must dedup without invoking Android.syncCurrentAccount again
  windowObj.__agAccountSwitcher.syncProfile(
    { email: 'alice@example.com', name: 'Alice', userTier: { description: 'Pro' } },
    { project: 'proj-1', location: 'us-central1', isGcpTos: true }
  );
  assert.equal(calls.sync.length, 1, 'syncProfile should deduplicate identical payloads');

  // Minimal synchronous React harness for renderScreen / renderSection
  const stateSlots = [];
  let hookIdx = 0;
  const mockReact = {
    useState(init) {
      const idx = hookIdx++;
      if (!(idx in stateSlots)) stateSlots[idx] = typeof init === 'function' ? init() : init;
      return [stateSlots[idx], (v) => { stateSlots[idx] = v; }];
    },
    useEffect() {},
    createElement(type, props, ...children) {
      if (typeof type === 'function') {
        hookIdx = 0;
        return type({ ...(props || {}), children });
      }
      return { type, props: props || {}, children };
    }
  };
  const screenEl = windowObj.__agAccountSwitcher.renderScreen({
    React: mockReact,
    LU: 'Screen',
    PU: 'Section',
    NU: 'Card',
    OU: 'Row',
    BI: 'Button',
    Dgb: null,
    eE: null,
    userStatus: { email: 'alice@example.com', name: 'Alice' },
    authService: {
      showLoginFlow() {},
      async checkCurrentAuthStatus() { calls.authChecks += 1; }
    },
    async refreshUserStatus() { calls.refreshes += 1; },
    getStoreState: () => ({ userStatus: { email: activeId }, auth: { context: {} } }),
    isRemoteClient: false
  });
  assert.equal(screenEl.props.title, 'Accounts');

  // Find Switch & Remove buttons and stacked account cards inside virtual tree
  const buttons = [];
  const accountRows = [];
  (function walk(node) {
    if (!node) return;
    if (Array.isArray(node)) return node.forEach(walk);
    if (typeof node === 'object') {
      if (node.type === 'div' && node.props && node.props['data-ag-account-row'] === 'true') {
        accountRows.push(node);
      }
      if (node.type === 'Button') buttons.push(node);
      if (node.props && node.props.rightElement) walk(node.props.rightElement);
      if (node.children) walk(node.children);
    }
  })(screenEl);
  assert.equal(accountRows.length, 2, 'Account entries should render as stacked cards');

  const switchBtn = buttons.find((b) => b.children.includes('Switch'));
  assert.ok(switchBtn, 'Switch button should render for inactive Bob account');
  switchBtn.props.onClick();
  await new Promise((r) => setTimeout(r, 10));
  assert.deepEqual(calls.switched, ['bob@example.com']);
  assert.equal(calls.authChecks, 1);
  assert.equal(calls.refreshes, 1);
  assert.equal(calls.restarted, 0, 'In-place auth refresh succeeded without core restart');

  // If live store still holds previous email (or empty) after refresh, core restart must trigger
  activeId = 'alice@example.com';
  const staleScreenEl = windowObj.__agAccountSwitcher.renderScreen({
    React: mockReact,
    LU: 'Screen',
    PU: 'Section',
    NU: 'Card',
    OU: 'Row',
    BI: 'Button',
    Dgb: null,
    eE: null,
    userStatus: { email: 'alice@example.com', name: 'Alice' },
    authService: { showLoginFlow() {}, async checkCurrentAuthStatus() {} },
    async refreshUserStatus() {},
    getStoreState: () => ({ userStatus: { email: 'alice@example.com' }, auth: { context: {} } }),
    isRemoteControl: false
  });
  const staleBtns = [];
  (function walkStale(node) {
    if (!node) return;
    if (Array.isArray(node)) return node.forEach(walkStale);
    if (typeof node === 'object') {
      if (node.type === 'Button') staleBtns.push(node);
      if (node.props && node.props.rightElement) walkStale(node.props.rightElement);
      if (node.children) walkStale(node.children);
    }
  })(staleScreenEl);
  const staleSwitchBtn = staleBtns.find((b) => b.children.includes('Switch'));
  assert.ok(staleSwitchBtn, 'Switch button should render for stale-store fallback test');
  staleSwitchBtn.props.onClick();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(calls.restarted, 1, 'Core restart must trigger when post-refresh liveEmail stays on old account');

  // Mismatch error from switchSavedAccount must fail closed without core restart
  const origSwitch = windowObj.Android.switchSavedAccount;
  windowObj.Android.switchSavedAccount = () => JSON.stringify({ ok: false, error: 'token_email_mismatch' });
  staleSwitchBtn.props.onClick();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(calls.restarted, 1, 'token_email_mismatch must not restart core');
  const errScreenEl = windowObj.__agAccountSwitcher.renderScreen({
    React: mockReact,
    LU: 'Screen',
    PU: 'Section',
    NU: 'Card',
    OU: 'Row',
    BI: 'Button',
    Dgb: null,
    eE: null,
    userStatus: { email: 'alice@example.com', name: 'Alice' },
    authService: { showLoginFlow() {}, async checkCurrentAuthStatus() {} },
    async refreshUserStatus() {},
    getStoreState: () => ({ userStatus: { email: 'alice@example.com' }, auth: { context: {} } }),
    isRemoteControl: false
  });
  let sawMismatchMsg = false;
  (function walkErr(node) {
    if (!node) return;
    if (Array.isArray(node)) return node.forEach(walkErr);
    if (typeof node === 'string' && node.includes('do not match its email')) sawMismatchMsg = true;
    if (typeof node === 'object') {
      if (node.props && node.props.label) walkErr(node.props.label);
      if (node.children) walkErr(node.children);
    }
  })(errScreenEl);
  assert.ok(sawMismatchMsg, 'Mismatch error banner should render');
  windowObj.Android.switchSavedAccount = origSwitch;

  const removeBtns = buttons.filter((b) => b.children.includes('Remove'));
  assert.equal(removeBtns.length, 2);
  removeBtns[0].props.onClick();
  assert.deepEqual(calls.removed, ['alice@example.com']);

  console.log('test patches/account_switcher.js: OK');
}

// ---------------------------------------------------------------------------
// 10. Test patches/mobile_bridge.js clickable file paths & APK install card
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body, MockEvent } = createMockDom();
  const pathCalls = { apk: [], open: [] };
  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'path-tok';
  windowObj.location.pathname = '/';
  windowObj.CustomEvent = class MockCustomEvent { constructor(type, init = {}) { this.type = type; this.detail = init.detail; } };
  windowObj.addEventListener = () => {};
  windowObj.dispatchEvent = () => true;
  windowObj.Android = {
    isDesktopMode: () => false,
    setDesktopMode: () => {},
    isExtraKeysVisible: () => false,
    setExtraKeysVisible: () => {},
    getMicrophonePermissionState: () => 'granted',
    installLocalApk(tok, p) { pathCalls.apk.push([tok, p]); return true; },
    openLocalPath(tok, p, folder) { pathCalls.open.push([tok, p, folder]); return true; }
  };

  const apkLink = document.createElement('a');
  apkLink.setAttribute('href', 'file:///storage/emulated/0/Download/app-release.apk');
  apkLink.textContent = 'app-release.apk';
  body.appendChild(apkLink);

  const codePath = document.createElement('code');
  codePath.textContent = '/storage/emulated/0/Documents/notes.txt';
  body.appendChild(codePath);

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  document.dispatchEvent(Object.assign(new MockEvent('click', { cancelable: true }), { target: apkLink }));
  const installBtn = document.getElementById('ag-mb-path-install-apk');
  assert.ok(installBtn, 'Clicking .apk file:// link should mount #ag-mb-path-card with #ag-mb-path-install-apk');
  installBtn.dispatchEvent(new MockEvent('click'));
  assert.deepEqual(pathCalls.apk, [['path-tok', '/storage/emulated/0/Download/app-release.apk']]);

  document.dispatchEvent(Object.assign(new MockEvent('click', { cancelable: true }), { target: codePath }));
  assert.equal(document.getElementById('ag-mb-path-install-apk'), null, 'Non-APK path should not show APK install button');
  const folderBtn = document.getElementById('ag-mb-path-open-folder');
  assert.ok(folderBtn, 'Clicking local path <code> should offer Open Folder');
  folderBtn.dispatchEvent(new MockEvent('click'));
  assert.deepEqual(pathCalls.open, [['path-tok', '/storage/emulated/0/Documents/notes.txt', true]]);

  console.log('test patches/mobile_bridge.js clickable paths: OK');
}

// ---------------------------------------------------------------------------
// 11. Test patches/web_optimizations.js broken data:video image badge fallback
// ---------------------------------------------------------------------------
{
  const { windowObj, document, body, MockEvent } = createMockDom();
  windowObj.HTMLElement = windowObj.HTMLInputElement;
  windowObj.addEventListener = () => {};
  windowObj.requestAnimationFrame = () => 1;
  windowObj.cancelAnimationFrame = () => {};

  const holder = document.createElement('div');
  const vidImg = document.createElement('img');
  vidImg.setAttribute('src', 'data:video/mp4;base64,AAAA');
  vidImg.src = 'data:video/mp4;base64,AAAA';
  vidImg.setAttribute('alt', 'clip.mp4');
  holder.appendChild(vidImg);
  body.appendChild(holder);

  const code = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  document.dispatchEvent(Object.assign(new MockEvent('error'), { target: vidImg }));
  assert.equal(vidImg.getAttribute('data-agy-broken-video'), 'true');
  assert.equal(vidImg.style.display, 'none');
  const badge = holder.querySelector('[data-agy-video-badge="true"]');
  assert.ok(badge, 'Broken video img should render .agy-video-badge');
  assert.ok(badge.textContent.includes('MP4'), `Expected MP4 label, got ${badge.textContent}`);

  console.log('test patches/web_optimizations.js video badge fallback: OK');
}

// ---------------------------------------------------------------------------
// 12. Test bridge.core.js network reconnect banner
// ---------------------------------------------------------------------------
{
  const { windowObj, document } = createMockDom();
  windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  windowObj.addEventListener = () => {};
  windowObj.dispatchEvent = () => true;
  windowObj.fetch = async () => ({ ok: true, status: 200 });

  const code = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  windowObj.__agBridgeCore.notifyNetworkFailure();
  const warnBanner = document.getElementById('ag-net-banner');
  assert.ok(warnBanner, 'notifyNetworkFailure should mount #ag-net-banner');
  assert.ok(warnBanner.textContent.includes('reconnecting'), 'Warn banner should mention reconnecting');

  windowObj.__agBridgeCore.notifyNetworkSuccess();
  const okBanner = document.getElementById('ag-net-banner');
  assert.ok(okBanner, 'notifyNetworkSuccess after failure should update #ag-net-banner');
  assert.equal(okBanner.textContent, 'Reconnected');

  console.log('test bridge.core.js reconnect banner: OK');
}

// ---------------------------------------------------------------------------
// 13. Test patch_main.py applies all 4 v2.35.2 hooks idempotently on web/main.js
// ---------------------------------------------------------------------------
{
  const mainJs = path.join(WEB_DIR, 'main.js');
  if (fs.existsSync(mainJs)) {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'ag-patch-real-'));
    const tmpTarget = path.join(tmpDir, 'main.js');
    fs.copyFileSync(mainJs, tmpTarget);
    const out1 = execFileSync('python3', ['-B', path.join(WEB_DIR, 'patch_main.py'), tmpTarget], { encoding: 'utf8' });
    assert.ok(out1.includes('Patched Desktop Mode toggle'), `Desktop Mode missing in output: ${out1}`);
    assert.ok(out1.includes('Patched Account Switcher'), `Account Switcher missing in output: ${out1}`);
    assert.ok(out1.includes('Patched composer any-file attachments'), `Attachments missing in output: ${out1}`);
    assert.ok(out1.includes('Disabled desktop sandboxMode'), `Sandbox patch missing in output: ${out1}`);
    assert.ok(!fs.readFileSync(tmpTarget, 'utf8').includes('sandboxMode:!0'), 'Patched main.js must not contain sandboxMode:!0');
    // Second run must be an idempotent no-op
    const patchedSize = fs.statSync(tmpTarget).size;
    execFileSync('python3', ['-B', path.join(WEB_DIR, 'patch_main.py'), tmpTarget], { encoding: 'utf8' });
    assert.equal(fs.statSync(tmpTarget).size, patchedSize, 'patch_main.py must be idempotent on second run');
    fs.rmSync(tmpDir, { recursive: true, force: true });
    console.log('test patch_main.py v2.35.2 hooks & idempotency: OK');
  }
}

// ---------------------------------------------------------------------------
// 14. Test bridge.core.js non-idempotent POST handoff grace period
// ---------------------------------------------------------------------------
{
  const makeFetchEnv = (fetchImpl) => {
    const { windowObj } = createMockDom();
    windowObj.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
    windowObj.Headers = globalThis.Headers;
    windowObj.setTimeout = (fn) => { fn(); return 1; };
    windowObj.fetch = fetchImpl;
    return windowObj;
  };

  // 14a. Non-idempotent POST recovers within 4 network-error retries
  let postAttempts = 0;
  const windowObj = makeFetchEnv(async (url) => {
    if (String(url).includes('/SendUserCascadeMessage')) {
      postAttempts++;
      if (postAttempts <= 3) throw new Error('ERR_NETWORK_CHANGED');
      return { status: 200, ok: true };
    }
    return { status: 200, ok: true };
  });
  const code = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  const okResp = await windowObj.fetch('exa.language_server_pb.LanguageServerService/SendUserCascadeMessage', {
    method: 'POST',
    body: '{}',
  });
  assert.equal(okResp.status, 200);
  assert.equal(postAttempts, 4, 'Non-idempotent POST should recover across 3 transient handoff errors');

  // 14b. Persistently failing non-idempotent POST caps at 4 retries (5 total calls)
  let failAttempts = 0;
  const env2 = makeFetchEnv(async () => {
    failAttempts++;
    throw new Error('ERR_CONNECTION_RESET');
  });
  vm.runInNewContext(code, env2);
  let threw = false;
  try {
    await env2.fetch('exa.language_server_pb.LanguageServerService/SendUserCascadeMessage', {
      method: 'POST',
      body: '{}',
    });
  } catch (_) {
    threw = true;
  }
  assert.equal(threw, true);
  assert.equal(failAttempts, 5, 'Persistent non-idempotent POST must stop after 4 retries (5 attempts total)');

  // 14c. Aborted POST fails immediately with 0 retries
  let abortAttempts = 0;
  const env3 = makeFetchEnv(async () => {
    abortAttempts++;
    const err = new Error('The operation was aborted');
    err.name = 'AbortError';
    throw err;
  });
  vm.runInNewContext(code, env3);
  let aborted = false;
  try {
    await env3.fetch('exa.language_server_pb.LanguageServerService/SendUserCascadeMessage', {
      method: 'POST',
      body: '{}',
      signal: { aborted: true },
    });
  } catch (_) {
    aborted = true;
  }
  assert.equal(aborted, true);
  assert.equal(abortAttempts, 1, 'Aborted POST must fail immediately without retrying');

  console.log('test bridge.core.js handoff grace period: OK');
}

// ---------------------------------------------------------------------------
// 15. Test startup optimizations (terminal_scroll, stream sniffer, notifications)
// ---------------------------------------------------------------------------
{
  // 15a. terminal_scroll ignores leaf nodes (SPAN/P) in MutationObserver and marks on touchstart
  const { windowObj, document, body, MockEvent } = createMockDom();
  windowObj.HTMLElement = windowObj.HTMLInputElement;
  windowObj.addEventListener = () => {};
  windowObj.requestAnimationFrame = () => 1;
  windowObj.cancelAnimationFrame = () => {};
  const observers = [];
  windowObj.MutationObserver = class MockMO {
    constructor(cb) { this.cb = cb; observers.push(this); }
    observe() {}
    disconnect() {}
  };
  let queryCalls = 0;
  const origQsa = document.querySelectorAll.bind(document);
  document.querySelectorAll = (sel) => {
    queryCalls++;
    return origQsa(sel);
  };
  const timers = [];
  windowObj.setTimeout = (fn) => { timers.push(fn); return timers.length; };

  const touchMoveListeners = new Set();
  const origDocAdd = document.addEventListener.bind(document);
  const origDocRemove = document.removeEventListener.bind(document);
  document.addEventListener = (t, fn, opts) => {
    if (t === 'touchmove') touchMoveListeners.add(fn);
    return origDocAdd(t, fn, opts);
  };
  document.removeEventListener = (t, fn, opts) => {
    if (t === 'touchmove') touchMoveListeners.delete(fn);
    return origDocRemove(t, fn, opts);
  };

  const webOptCode = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  vm.runInContext(webOptCode, vm.createContext(windowObj));
  assert.equal(touchMoveListeners.size, 0, 'terminal_scroll must not bind touchmove globally at boot');

  assert.ok(observers.length >= 1, 'terminal_scroll should install MutationObserver');
  const termObs = observers[observers.length - 1];
  const callsBeforeLeaf = queryCalls;
  const leafSpan = document.createElement('span');
  const leafP = document.createElement('p');
  termObs.cb([{ addedNodes: [leafSpan, leafP] }]);
  assert.equal(timers.length, 0, 'Leaf SPAN/P nodes must not schedule terminal DOM scans');
  assert.equal(queryCalls, callsBeforeLeaf, 'Leaf SPAN/P nodes must not run querySelectorAll');

  const termEl = document.createElement('div');
  termEl.className = 'xterm';
  body.appendChild(termEl);
  const touchEvt = Object.assign(new MockEvent('touchstart', { cancelable: true }), {
    target: termEl,
    touches: [{ clientX: 10, clientY: 20 }],
    timeStamp: 100
  });
  document.dispatchEvent(touchEvt);
  assert.equal(termEl.hasAttribute('data-base-ui-swipe-ignore'), true, 'touchstart should mark terminal swipe-ignore');
  assert.equal(touchMoveListeners.size, 1, 'terminal_scroll should bind touchmove while touching terminal');
  document.dispatchEvent(Object.assign(new MockEvent('touchend', { cancelable: true }), { target: termEl }));
  assert.equal(touchMoveListeners.size, 0, 'terminal_scroll should unbind touchmove on touchend');

  // 15b. agent-notifications deduplicates titles and defers non-running summaries
  const summaryCalls = [];
  const stateCalls = [];
  const notifTimers = [];
  const notifEnv = createMockDom();
  notifEnv.windowObj.HTMLElement = notifEnv.windowObj.HTMLInputElement;
  notifEnv.windowObj.addEventListener = () => {};
  notifEnv.windowObj.requestAnimationFrame = () => 1;
  notifEnv.windowObj.cancelAnimationFrame = () => {};
  notifEnv.windowObj.setTimeout = (fn) => { notifTimers.push(fn); return notifTimers.length; };
  notifEnv.windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-notif';
  notifEnv.windowObj.Android = {
    onConversationSummary: (tok, id, title) => summaryCalls.push([tok, id, title]),
    onAgentState: (tok, id, st, idle) => stateCalls.push([tok, id, st, idle])
  };
  vm.runInContext(webOptCode, vm.createContext(notifEnv.windowObj));
  const batch = [];
  for (let i = 0; i < 12; i++) {
    batch.push([`conv-${i}`, { summary: `Chat ${i}`, notFullyIdle: false }]);
  }
  batch.push(['conv-live', { summary: 'Live Chat', notFullyIdle: true }]);
  notifEnv.windowObj.__AGY_NOTIFY_SUMMARIES__(batch);
  // Only the running chat should invoke onConversationSummary synchronously
  assert.deepEqual(summaryCalls, [['tok-notif', 'conv-live', 'Live Chat']]);
  assert.equal(stateCalls.length, 1);
  // Flush queued background titles via scheduled timers
  while (notifTimers.length > 0) {
    notifTimers.shift()();
  }
  assert.equal(summaryCalls.length, 13, 'Deferred flush should deliver all 12 background titles');
  // Re-sending identical summaries must be deduplicated (0 extra JNI calls)
  notifEnv.windowObj.__AGY_NOTIFY_SUMMARIES__(batch);
  while (notifTimers.length > 0) {
    notifTimers.shift()();
  }
  assert.equal(summaryCalls.length, 13, 'Repeated identical summaries must be deduplicated');

  // Pending idle title is flushed immediately when that conversation transitions to RUNNING
  notifEnv.windowObj.__AGY_NOTIFY_SUMMARIES__([['conv-bg-start', { summary: 'Queued Title', notFullyIdle: false }]]);
  assert.equal(summaryCalls.length, 13, 'Idle summary stays queued before running/bg');
  notifEnv.windowObj.__AGY_NOTIFY_AGENT_STATE__({ conversationId: 'conv-bg-start', status: 2, fullyIdle: false });
  assert.equal(summaryCalls.length, 14, 'Transitioning to RUNNING flushes queued summary immediately');
  assert.deepEqual(summaryCalls[13], ['tok-notif', 'conv-bg-start', 'Queued Title']);

  // Background memory-trim flushes any remaining queued titles synchronously
  notifEnv.windowObj.__AGY_NOTIFY_SUMMARIES__([['conv-bg-trim', { summary: 'Trim Flush Title', notFullyIdle: false }]]);
  assert.equal(summaryCalls.length, 14);
  notifEnv.document.hidden = true;
  // Trigger visibilitychange via real listener if registered
  const visEnv = createMockDom();
  const visSummaries = [];
  const visVisible = [];
  const visWinListeners = new Map();
  visEnv.windowObj.HTMLElement = visEnv.windowObj.HTMLInputElement;
  visEnv.windowObj.addEventListener = (t, fn) => {
    if (!visWinListeners.has(t)) visWinListeners.set(t, []);
    visWinListeners.get(t).push(fn);
  };
  visEnv.windowObj.requestAnimationFrame = () => 1;
  visEnv.windowObj.cancelAnimationFrame = () => {};
  visEnv.windowObj.setTimeout = () => 1;
  visEnv.windowObj.clearTimeout = () => {};
  visEnv.windowObj.location.pathname = '/c/11111111-2222-3333-4444-555555555555';
  visEnv.windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-vis';
  visEnv.windowObj.Android = {
    onConversationSummary: (tok, id, title) => visSummaries.push([tok, id, title]),
    setVisibleConversation: (tok, id) => visVisible.push([tok, id])
  };
  vm.runInContext(webOptCode, vm.createContext(visEnv.windowObj));
  visEnv.windowObj.__AGY_NOTIFY_SUMMARIES__([['11111111-2222-3333-4444-555555555555', { summary: 'Before Minimize', notFullyIdle: false }]]);
  visEnv.windowObj.__AGY_NOTIFY_SUMMARIES__([['22222222-3333-4444-5555-666666666666', { summary: 'Pending Background', notFullyIdle: false }]]);
  for (const fn of (visWinListeners.get('agy:memory-trim') || [])) {
    fn({ detail: { reason: 'bg' } });
  }
  assert.deepEqual(visVisible, [['tok-vis', '11111111-2222-3333-4444-555555555555']]);
  assert.equal(visSummaries.length, 2, 'agy:memory-trim(bg) must flush all pending titles before WebView pauses');

  // 15c. resume-stream-recovery enqueues chunks before deferred sniffing and handles multi-chunk frames
  const sEnv = createMockDom();
  sEnv.windowObj.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
  sEnv.windowObj.Headers = globalThis.Headers;
  sEnv.windowObj.ReadableStream = globalThis.ReadableStream;
  sEnv.windowObj.Response = globalThis.Response;
  sEnv.windowObj.AbortController = globalThis.AbortController;
  sEnv.windowObj.TextDecoder = globalThis.TextDecoder;
  sEnv.windowObj.CustomEvent = function (type, init) { this.type = type; this.detail = init?.detail; };
  const sniffedStates = [];
  sEnv.windowObj.__AGY_NOTIFY_AGENT_STATE__ = (upd) => sniffedStates.push(upd);
  const deferredSniff = [];
  sEnv.windowObj.setTimeout = (fn) => { deferredSniff.push(fn); return deferredSniff.length; };
  const jsonPayload = Buffer.from(JSON.stringify({ update: { conversationId: 'c-1', status: 2 } }), 'utf8');
  const frameHdr = Buffer.alloc(5);
  frameHdr[0] = 0;
  frameHdr.writeUInt32BE(jsonPayload.length, 1);
  const fullFrame = Buffer.concat([frameHdr, jsonPayload]);
  const part1 = new Uint8Array(fullFrame.subarray(0, 7));
  const part2 = new Uint8Array(fullFrame.subarray(7));
  let pullCount = 0;
  sEnv.windowObj.fetch = async () => ({
    status: 200,
    statusText: 'OK',
    headers: new globalThis.Headers(),
    body: {
      getReader: () => ({
        async read() {
          pullCount++;
          if (pullCount === 1) return { done: false, value: part1 };
          if (pullCount === 2) return { done: false, value: part2 };
          return { done: true, value: undefined };
        },
        async cancel() {}
      })
    }
  });
  const bridgeCode = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInContext(bridgeCode, vm.createContext(sEnv.windowObj));
  const streamResp = await sEnv.windowObj.fetch(
    'https://127.0.0.1:45123/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates',
    { method: 'POST', body: '{}' }
  );
  const reader = streamResp.body.getReader();
  const r1 = await reader.read();
  assert.equal(r1.done, false);
  assert.equal(r1.value.byteLength, part1.byteLength);
  const r2 = await reader.read();
  assert.equal(r2.done, false);
  assert.equal(r2.value.byteLength, part2.byteLength);
  // Sniffing is deferred, so before flushing timers it has not blocked the read loop
  assert.equal(sniffedStates.length, 0, 'Sniffing must not block ReadableStream.pull');
  while (deferredSniff.length > 0) {
    deferredSniff.shift()();
  }
  assert.equal(sniffedStates.length, 1);
  assert.equal(sniffedStates[0].conversationId, 'c-1');

  console.log('test startup optimizations: OK');
}

// ---------------------------------------------------------------------------
// 16. Test boot-auth-cache.js (SWR GetAuthStatus + gRPC-Web boot caches & loopback unary retry)
// ---------------------------------------------------------------------------
{
  const makeAuthEnv = (fetchImpl, initialStorage = {}, appConfig = {}) => {
    const { windowObj } = createMockDom();
    for (const [k, v] of Object.entries(initialStorage)) {
      windowObj.localStorage.setItem(k, v);
    }
    windowObj.__APP_CONFIG__ = { appVersionCode: 20700, coreVersion: '2.36.0', ...appConfig };
    windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/', reload: () => {} };
    windowObj.Headers = globalThis.Headers;
    windowObj.Response = globalThis.Response;
    windowObj.TextEncoder = globalThis.TextEncoder;
    windowObj.TextDecoder = globalThis.TextDecoder;
    windowObj.btoa = globalThis.btoa;
    windowObj.atob = globalThis.atob;
    windowObj.setTimeout = (fn) => { fn(); return 1; };
    windowObj.fetch = fetchImpl;
    return windowObj;
  };
  const encodeGrpcWebJson = (obj, grpcStatus = 0) => {
    const te = new globalThis.TextEncoder();
    const jsonBytes = te.encode(JSON.stringify(obj));
    const trailerBytes = te.encode(`grpc-status: ${grpcStatus}\r\n`);
    const out = new Uint8Array(5 + jsonBytes.length + 5 + trailerBytes.length);
    const dv = new DataView(out.buffer);
    out[0] = 0x00;
    dv.setUint32(1, jsonBytes.length, false);
    out.set(jsonBytes, 5);
    const tOff = 5 + jsonBytes.length;
    out[tOff] = 0x80;
    dv.setUint32(tOff + 1, trailerBytes.length, false);
    out.set(trailerBytes, tOff + 5);
    return out;
  };
  const decodeGrpcWebJson = (uint8) => {
    const td = new globalThis.TextDecoder();
    const dv = new DataView(uint8.buffer, uint8.byteOffset, uint8.byteLength);
    assert.equal(uint8[0], 0x00);
    const len = dv.getUint32(1, false);
    const data = JSON.parse(td.decode(uint8.subarray(5, 5 + len)));
    const tOff = 5 + len;
    assert.equal(uint8[tOff], 0x80);
    const tLen = dv.getUint32(tOff + 1, false);
    const trailer = td.decode(uint8.subarray(tOff + 5, tOff + 5 + tLen));
    return { data, trailer };
  };
  const bridgeCode = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  const HAS_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/HasAuthToken';
  const AUTH_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetAuthStatus';
  const MENDEL_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetMendelFlags';
  const INFO_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetLocalUserInfo';
  const CFG_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetServerConfiguration';

  // 16a. Cold cache: HasAuthToken -> GetAuthStatus hits network and populates localStorage
  let coldCalls = 0;
  const coldEnv = makeAuthEnv(async (url) => {
    coldCalls++;
    if (String(url) === HAS_URL) {
      return new globalThis.Response(JSON.stringify({ hasToken: true }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    if (String(url) === AUTH_URL) {
      return new globalThis.Response(JSON.stringify({ authResult: { hasValidAuth: true, projectId: 'p1' } }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  });
  vm.runInContext(bridgeCode, vm.createContext(coldEnv));
  const rHas = await coldEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  assert.equal((await rHas.json()).hasToken, true);
  const rAuthCold = await coldEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  assert.equal((await rAuthCold.json()).authResult.hasValidAuth, true);
  assert.equal(coldCalls, 2);
  const cachedRaw = coldEnv.localStorage.getItem('agy_boot_auth_status_v1');
  assert.ok(cachedRaw, 'Cold GetAuthStatus should populate agy_boot_auth_status_v1');

  // 16b. Warm SWR hit: GetAuthStatus resolves immediately from cache and revalidates in background
  let bgAuthResolved = false;
  let warmAuthCalls = 0;
  const warmEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(JSON.stringify({ hasToken: true }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    if (String(url) === AUTH_URL) {
      warmAuthCalls++;
      return new Promise((resolve) => {
        setTimeout(() => {
          bgAuthResolved = true;
          resolve(new globalThis.Response(JSON.stringify({ authResult: { hasValidAuth: true, projectId: 'p2' } }), {
            status: 200,
            headers: { 'content-type': 'application/json' }
          }));
        }, 15);
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_auth_status_v1: cachedRaw });
  vm.runInContext(bridgeCode, vm.createContext(warmEnv));
  await warmEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  const rAuthWarm = await warmEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  assert.equal(bgAuthResolved, false, 'Warm GetAuthStatus must return before background revalidation finishes');
  assert.equal((await rAuthWarm.json()).authResult.projectId, 'p1');
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(warmAuthCalls, 1, 'Background revalidation must hit network once');
  assert.equal(bgAuthResolved, true);
  const updatedCache = JSON.parse(warmEnv.localStorage.getItem('agy_boot_auth_status_v1'));
  assert.equal(JSON.parse(updatedCache.body).authResult.projectId, 'p2', 'Background revalidation must refresh cached payload');

  // 16c. Background invalidation clears cache and triggers __agOnBootAuthInvalidated
  let invalidatedCalled = 0;
  const invEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(JSON.stringify({ hasToken: true }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    if (String(url) === AUTH_URL) {
      return new globalThis.Response(JSON.stringify({ authResult: { hasValidAuth: false } }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_auth_status_v1: cachedRaw });
  invEnv.__agOnBootAuthInvalidated = () => { invalidatedCalled++; };
  vm.runInContext(bridgeCode, vm.createContext(invEnv));
  await invEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  await invEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(invalidatedCalled, 1, 'Invalidated background GetAuthStatus must trigger __agOnBootAuthInvalidated');
  assert.equal(invEnv.localStorage.getItem('agy_boot_auth_status_v1'), null, 'Invalidated auth must clear cache');

  // 16d. Security guard: HasAuthToken=false clears cache and prevents serving cached GetAuthStatus
  let guardAuthCalls = 0;
  const guardEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(JSON.stringify({ hasToken: false }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    if (String(url) === AUTH_URL) {
      guardAuthCalls++;
      return new globalThis.Response(JSON.stringify({ authResult: { hasValidAuth: false } }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_auth_status_v1: cachedRaw });
  vm.runInContext(bridgeCode, vm.createContext(guardEnv));
  await guardEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  assert.equal(guardEnv.localStorage.getItem('agy_boot_auth_status_v1'), null, 'HasAuthToken=false must clear boot auth cache');
  const rGuard = await guardEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  assert.equal(guardAuthCalls, 1, 'GetAuthStatus must hit network when HasAuthToken is false');
  assert.equal((await rGuard.json()).authResult.hasValidAuth, false);

  // 16e. __agClearBootAuthCache clears cache explicitly
  warmEnv.__agClearBootAuthCache();
  assert.equal(warmEnv.localStorage.getItem('agy_boot_auth_status_v1'), null);

  // 16f. Loopback unary ConnectRPC retries on transient error during cold-boot preload
  let infoAttempts = 0;
  const retryEnv = makeAuthEnv(async (url) => {
    if (String(url) === INFO_URL) {
      infoAttempts++;
      if (infoAttempts <= 2) throw new Error('ECONNREFUSED');
      return new globalThis.Response(JSON.stringify({ username: 'dev' }), {
        status: 200,
        headers: { 'content-type': 'application/json' }
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  });
  vm.runInContext(bridgeCode, vm.createContext(retryEnv));
  const rInfo = await retryEnv.fetch(INFO_URL, { method: 'POST', body: '{}' });
  assert.equal((await rInfo.json()).username, 'dev');
  assert.equal(infoAttempts, 3, 'Loopback unary ConnectRPC should retry transient cold-boot socket errors');

  // 16g. gRPC-Web framed HasAuthToken + GetAuthStatus SWR hit & background invalidation
  const grpcHeader = { 'content-type': 'application/grpc-web+json' };
  const grpcColdEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ hasToken: true }), { status: 200, headers: grpcHeader });
    }
    if (String(url) === AUTH_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ authResult: { hasValidAuth: true, projectId: 'grpc-p1' } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  });
  vm.runInContext(bridgeCode, vm.createContext(grpcColdEnv));
  await grpcColdEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  const gColdAuth = await grpcColdEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  const gColdBytes = new Uint8Array(await gColdAuth.arrayBuffer());
  assert.equal(decodeGrpcWebJson(gColdBytes).data.authResult.projectId, 'grpc-p1');
  const grpcAuthCached = grpcColdEnv.localStorage.getItem('agy_boot_auth_status_v1');
  assert.ok(grpcAuthCached && JSON.parse(grpcAuthCached).encoding === 'base64', 'gRPC-Web response must store base64 frames');

  let grpcBgDone = false;
  let grpcWarmCalls = 0;
  const grpcWarmEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ hasToken: true }), { status: 200, headers: grpcHeader });
    }
    if (String(url) === AUTH_URL) {
      grpcWarmCalls++;
      return new Promise((resolve) => {
        setTimeout(() => {
          grpcBgDone = true;
          resolve(new globalThis.Response(encodeGrpcWebJson({ authResult: { hasValidAuth: true, projectId: 'grpc-p2' } }), { status: 200, headers: grpcHeader }));
        }, 15);
      });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_auth_status_v1: grpcAuthCached });
  vm.runInContext(bridgeCode, vm.createContext(grpcWarmEnv));
  await grpcWarmEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  const gWarmAuth = await grpcWarmEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  assert.equal(grpcBgDone, false, 'gRPC-Web SWR GetAuthStatus must resolve before background revalidation');
  assert.equal(gWarmAuth.headers.get('content-type'), 'application/grpc-web+json');
  const gWarmDecoded = decodeGrpcWebJson(new Uint8Array(await gWarmAuth.arrayBuffer()));
  assert.equal(gWarmDecoded.data.authResult.projectId, 'grpc-p1');
  assert.match(gWarmDecoded.trailer, /grpc-status:\s*0/);
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(grpcWarmCalls, 1);
  assert.equal(grpcBgDone, true);

  let grpcInvalidated = 0;
  const grpcInvEnv = makeAuthEnv(async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ hasToken: true }), { status: 200, headers: grpcHeader });
    }
    if (String(url) === AUTH_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ authResult: { hasValidAuth: false } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_auth_status_v1: grpcAuthCached });
  grpcInvEnv.__agOnBootAuthInvalidated = () => { grpcInvalidated++; };
  vm.runInContext(bridgeCode, vm.createContext(grpcInvEnv));
  await grpcInvEnv.fetch(HAS_URL, { method: 'POST', body: '{}' });
  await grpcInvEnv.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(grpcInvalidated, 1, 'gRPC-Web background hasValidAuth=false must invalidate');
  assert.equal(grpcInvEnv.localStorage.getItem('agy_boot_auth_status_v1'), null);

  // 16h. gRPC-Web SWR for GetMendelFlags, GetLocalUserInfo, GetServerConfiguration + appVer & non-zero grpc-status guard
  const lceColdEnv = makeAuthEnv(async (url) => {
    if (String(url) === MENDEL_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ experimentConfig: { experiments: [{ keyString: 'k1' }] } }), { status: 200, headers: grpcHeader });
    }
    if (String(url) === INFO_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ username: 'u0', homeDirUri: 'file:///home' }), { status: 200, headers: grpcHeader });
    }
    if (String(url) === CFG_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ config: { appDataDir: 'antigravity-app' } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  });
  vm.runInContext(bridgeCode, vm.createContext(lceColdEnv));
  await lceColdEnv.fetch(MENDEL_URL, { method: 'POST', body: '{}' });
  await lceColdEnv.fetch(INFO_URL, { method: 'POST', body: '{}' });
  await lceColdEnv.fetch(CFG_URL, { method: 'POST', body: '{}' });
  const mendelRaw = lceColdEnv.localStorage.getItem('agy_boot_mendel_v2');
  const infoRaw = lceColdEnv.localStorage.getItem('agy_boot_userinfo_v1');
  const cfgRaw = lceColdEnv.localStorage.getItem('agy_boot_servercfg_v1');
  assert.ok(mendelRaw && infoRaw && cfgRaw, 'All 3 lce() boot RPCs must populate localStorage');

  let bgLceCalls = 0;
  let lceBgResolved = false;
  const lceWarmEnv = makeAuthEnv(async () => {
    bgLceCalls++;
    return new Promise((resolve) => {
      setTimeout(() => {
        lceBgResolved = true;
        resolve(new globalThis.Response('{}', { status: 200 }));
      }, 15);
    });
  }, {
    agy_boot_mendel_v2: mendelRaw,
    agy_boot_userinfo_v1: infoRaw,
    agy_boot_servercfg_v1: cfgRaw
  });
  vm.runInContext(bridgeCode, vm.createContext(lceWarmEnv));
  const mResp = await lceWarmEnv.fetch(MENDEL_URL, { method: 'POST', body: '{}' });
  const iResp = await lceWarmEnv.fetch(INFO_URL, { method: 'POST', body: '{}' });
  const cResp = await lceWarmEnv.fetch(CFG_URL, { method: 'POST', body: '{}' });
  assert.equal(lceBgResolved, false, 'Warm lce() boot RPCs must resolve before background revalidation');
  assert.equal(decodeGrpcWebJson(new Uint8Array(await mResp.arrayBuffer())).data.experimentConfig.experiments[0].keyString, 'k1');
  assert.equal(decodeGrpcWebJson(new Uint8Array(await iResp.arrayBuffer())).data.homeDirUri, 'file:///home');
  assert.equal(decodeGrpcWebJson(new Uint8Array(await cResp.arrayBuffer())).data.config.appDataDir, 'antigravity-app');
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(bgLceCalls, 3, 'All 3 lce() boot RPCs must revalidate in background');

  // Version mismatch invalidates cached lce() entries
  let verMissCalls = 0;
  const verEnv = makeAuthEnv(async (url) => {
    verMissCalls++;
    if (String(url) === MENDEL_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ experimentConfig: { experiments: [] } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_mendel_v2: mendelRaw }, { appVersionCode: 20800 });
  vm.runInContext(bridgeCode, vm.createContext(verEnv));
  await verEnv.fetch(MENDEL_URL, { method: 'POST', body: '{}' });
  assert.equal(verMissCalls, 1, 'App version change must invalidate cached GetMendelFlags');
  assert.equal(verEnv.localStorage.getItem('agy_boot_mendel_v2'), null, 'Empty GetMendelFlags must NOT be cached');

  // Background revalidation with changed Mendel flags calls __agRefreshMendelFlags, unchanged does not
  let mendelRefreshCount = 0;
  const bgSameEnv = makeAuthEnv(async (url) => {
    if (String(url) === MENDEL_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ experimentConfig: { experiments: [{ keyString: 'k1' }] } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_mendel_v2: mendelRaw, agy_boot_mendel_v1: '{"ts":1,"body":"{}"}' });
  bgSameEnv.__agRefreshMendelFlags = () => { mendelRefreshCount++; };
  vm.runInContext(bridgeCode, vm.createContext(bgSameEnv));
  await bgSameEnv.fetch(MENDEL_URL, { method: 'POST', body: '{}' });
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(mendelRefreshCount, 0, 'Unchanged Mendel background revalidation must not trigger refresh');
  assert.equal(bgSameEnv.localStorage.getItem('agy_boot_mendel_v1'), null, 'Legacy v1 Mendel cache key must be evicted');

  const bgChangedEnv = makeAuthEnv(async (url) => {
    if (String(url) === MENDEL_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ experimentConfig: { experiments: [{ keyString: 'k1' }, { keyString: 'enable-orchestrator-model-selection' }] } }), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  }, { agy_boot_mendel_v2: mendelRaw });
  bgChangedEnv.__agRefreshMendelFlags = () => { mendelRefreshCount++; };
  vm.runInContext(bridgeCode, vm.createContext(bgChangedEnv));
  await bgChangedEnv.fetch(MENDEL_URL, { method: 'POST', body: '{}' });
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(mendelRefreshCount, 1, 'Changed Mendel background revalidation must trigger __agRefreshMendelFlags');

  // Non-zero grpc-status (e.g. grpc-status: 2) must NEVER be cached
  const errGrpcEnv = makeAuthEnv(async (url) => {
    if (String(url) === CFG_URL) {
      return new globalThis.Response(encodeGrpcWebJson({ config: { appDataDir: 'bad' } }, 2), { status: 200, headers: grpcHeader });
    }
    return new globalThis.Response('{}', { status: 200 });
  });
  vm.runInContext(bridgeCode, vm.createContext(errGrpcEnv));
  await errGrpcEnv.fetch(CFG_URL, { method: 'POST', body: '{}' });
  assert.equal(errGrpcEnv.localStorage.getItem('agy_boot_servercfg_v1'), null, 'Non-zero grpc-status must not be cached');

  console.log('test boot-auth-cache & loopback unary retry: OK');
}

// ---------------------------------------------------------------------------
// External Models panel patch & graceful drift check
// ---------------------------------------------------------------------------
{
  const mainJsPath = path.join(GEN_DIR, 'main.js');
  if (fs.existsSync(mainJsPath)) {
    const patchedMain = fs.readFileSync(mainJsPath, 'utf8');
    assert.ok(patchedMain.includes('__agExternalModels'), 'generated/main.js must include __agExternalModels hook');
    assert.ok(patchedMain.includes('__agKeepCustomizations'), 'generated/main.js must include __agKeepCustomizations');
    assert.ok(patchedMain.includes('__agRefreshMendelFlags'), 'generated/main.js must include __agRefreshMendelFlags');
    assert.ok(!patchedMain.includes('.delete("Customizations")'), 'generated/main.js must not delete Customizations');
    assert.ok(!patchedMain.includes('!=="Customizations"'), 'generated/main.js must not filter out Customizations');
  }
  const extScript = path.join(GEN_DIR, 'patches', 'external_models.js');
  assert.ok(fs.existsSync(extScript), 'generated/patches/external_models.js must exist');
  const extCode = fs.readFileSync(extScript, 'utf8');
  assert.ok(extCode.includes('__agClearBootAuthCache'), 'external_models.js must clear boot auth cache on restart');
  const ctx = vm.createContext({ window: {}, globalThis: {} });
  ctx.window = ctx;
  ctx.globalThis = ctx;
  vm.runInContext(extCode, ctx);
  assert.equal(typeof ctx.__agExternalModels?.Panel, 'function', 'external_models.js must export __agExternalModels.Panel');
  assert.equal(typeof ctx.__agExternalModels?.matchModelCatalog, 'function', 'external_models.js must export matchModelCatalog');
  const matchCatalog = ctx.__agExternalModels.matchModelCatalog;
  const claude = matchCatalog('claude-sonnet-4-5');
  assert.equal(claude?.protocol, 'anthropic');
  assert.equal(claude?.supportsImages, true);
  assert.equal(claude?.promptCaching, true);
  const dsChat = matchCatalog('deepseek-chat');
  assert.equal(dsChat?.protocol, 'openai');
  assert.equal(dsChat?.thinking, false);
  assert.equal(dsChat?.supportsImages, false);
  assert.equal(matchCatalog('deepseek-reasoner')?.thinking, true);
  const gpt4o = matchCatalog('gpt-4o');
  assert.equal(gpt4o?.protocol, 'openai');
  assert.equal(gpt4o?.supportsImages, true);
  assert.equal(gpt4o?.thinking, false);
  assert.equal(matchCatalog('qwen-max')?.supportsImages, false);
  assert.equal(matchCatalog('qwen-vl-max')?.supportsImages, true);
  assert.equal(matchCatalog('kimi-k2')?.supportsImages, false);
  assert.equal(matchCatalog('glm-4.6')?.supportsImages, false);
  const orClaude = matchCatalog('anthropic/claude-3.7-sonnet');
  assert.equal(orClaude?.protocol, 'openai');
  assert.equal(orClaude?.baseUrl, 'https://openrouter.ai/api/v1');
  assert.equal(orClaude?.supportsImages, true);

  // Graceful drift test: patch_main.py must succeed even when Model Quota anchor is absent
  const tmpDrift = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-drift-'));
  try {
    const fakeMain = path.join(tmpDrift, 'main.js');
    fs.writeFileSync(fakeMain, 'function noop(){return 1;}', 'utf8');
    execFileSync('python3', [path.join(WEB_DIR, 'patch_main.py'), fakeMain], { stdio: 'pipe' });
  } finally {
    fs.rmSync(tmpDrift, { recursive: true, force: true });
  }
  console.log('test external_models patch & drift: OK');
}

// ---------------------------------------------------------------------------
// Stage 1 & 2 main.js patches: Stop (#23), Resume Auth (#20), Markdown/Scroll Perf, Idempotence
// ---------------------------------------------------------------------------
{
  const mainJsPath = path.join(GEN_DIR, 'main.js');
  if (fs.existsSync(mainJsPath)) {
    const patchedMain = fs.readFileSync(mainJsPath, 'utf8');
    assert.ok(patchedMain.includes('"Agent already stopped"'), 'main.js must include Stop already-stopped fix');
    assert.ok(patchedMain.includes('"transient_invalid_auth"'), 'main.js must include resume transient auth guard');
    const rawMainPath = path.join(WEB_DIR, 'main.js');
    const rawMain = fs.existsSync(rawMainPath) ? fs.readFileSync(rawMainPath, 'utf8') : '';
    const mdDispIdx = rawMain.indexOf('.displayName="CustomMarkdown"');
    const hasInlineMdStyle =
      mdDispIdx !== -1 && rawMain.slice(Math.max(0, mdDispIdx - 20000), mdDispIdx).includes('createElement("style",null,');
    if (hasInlineMdStyle) {
      assert.ok(patchedMain.includes('_agPrCss'), 'main.js must hoist CustomMarkdown styles');
    }
    assert.ok(patchedMain.includes('_agLatestTurn'), 'main.js must include scroll distance cache');
    assert.ok(patchedMain.includes('_agRestoreAnchor'), 'main.js must include scroll anchor coordination');
    assert.ok(
      patchedMain.includes('expansion:{minBatchSize:8,multiplier:.35,maxBatchSize:15},timing:{throttleMs:150,'),
      'main.js must include tuned upward pagination config'
    );

    // Idempotence: running patch_main.py a second time on a copy must be a no-op
    const tmpIdem = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-idem-'));
    try {
      const copyMain = path.join(tmpIdem, 'main.js');
      fs.copyFileSync(mainJsPath, copyMain);
      execFileSync('python3', [path.join(WEB_DIR, 'patch_main.py'), copyMain], { stdio: 'pipe' });
      assert.equal(fs.readFileSync(copyMain, 'utf8'), patchedMain, 'patch_main.py must be idempotent');
    } finally {
      fs.rmSync(tmpIdem, { recursive: true, force: true });
    }
  }

  // Behavioral test for Stop button catch & Resume auth guard via patch_main.py on synthetic snippets
  const tmpSynth = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-synth-'));
  try {
    const synthFile = path.join(tmpSynth, 'synth.js');
    const stopSnippet =
      'async function doStop(errMode){' +
      'var r=function(){},n=function(c,e){calls.push(["err",c,e])},Yg={CONVERSATION_STOP_FAILED:"CSF"},' +
      'p=function(o){calls.push(["toast",o.title,o.message])},qq=function(e){return e.message||String(e)};' +
      'try{throw new Error(errMode)}catch(v){r(),n(Yg.CONVERSATION_STOP_FAILED,v),p({title:"Failed to stop agent",message:qq(v),tag:"stop-conversation-error"})}' +
      '}';
    const authSnippet =
      'var e=x=>x,jmbCalls=0;function jmb(){jmbCalls++;return Promise.resolve()}function gmb(){return !1}function imb(){}' +
      'var Yg={AUTH_STATUS_VALIDATION_FAILED:"ASVF"};' +
      'async function mL(a,b=0){var c=e,d=e;try{if(!a.isLoggingOut){var f=a.sessionTracker.id,g=a._authState.state==="uninitialized";' +
      'var k=d(await c(a._lsClient.hasAuthToken({},g)));if(!a.isLoggingOut&&a.sessionTracker.id===f){var l=a._authState.state;' +
      'if(k.hasToken){var m=d(await c(a._lsClient.getAuthStatus({},g)));if(!a.isLoggingOut&&a.sessionTracker.id===f){var n=m.authResult;' +
      'if(n?.hasValidAuth){a._authActor.send({type:"AUTH_SUCCESS"})}' +
      'else n&&!n.hasValidAuth&&n.failureDetails?.case==="generalError"&&n.uiMessage&&gmb(n.uiMessage)&&(l==="signedIn"||l==="uninitialized"&&k.hasToken&&(!k.isGcpTos||k.projectId))?(l==="uninitialized"&&imb(a,k),a.recordError(Yg.AUTH_STATUS_VALIDATION_FAILED,n?.uiMessage)):d(await c(jmb(a,n,k,g)))' +
      '}}}}}catch(p){}}';
    fs.writeFileSync(synthFile, stopSnippet + '\n' + authSnippet, 'utf8');
    execFileSync('python3', [path.join(WEB_DIR, 'patch_main.py'), synthFile], { stdio: 'pipe' });
    const patchedSynth = fs.readFileSync(synthFile, 'utf8');

    const events = [];
    const ctx = vm.createContext({
      calls: [],
      CustomEvent: function (name, init) { this.type = name; this.detail = init?.detail; },
      window: { dispatchEvent: (ev) => events.push(ev) },
      setTimeout: (fn) => { fn(); return 0; },
      Promise,
    });
    vm.runInContext(patchedSynth, ctx);

    await ctx.doStop('Executor is not currently running for cascade');
    assert.deepStrictEqual(Array.from(ctx.calls[0]), ['toast', 'Agent already stopped', 'Executor is not currently running for cascade']);
    assert.equal(events.length, 1);
    assert.equal(events[0].type, 'agy:host-resume');
    assert.equal(events[0].detail.reason, 'stop_already_stopped');

    ctx.calls.length = 0;
    await ctx.doStop('network timeout');
    assert.equal(ctx.calls[0][0], 'err');
    assert.equal(ctx.calls[1][1], 'Failed to stop agent');

    // Live signedIn session with transient invalid auth (no failureDetails) retries & stays signedIn
    let authCalls = 0;
    const errors = [];
    const signedInAgent = {
      isLoggingOut: false,
      sessionTracker: { id: 1 },
      _authState: { state: 'signedIn' },
      _authActor: { send: () => {} },
      _lsClient: {
        hasAuthToken: async () => ({ hasToken: true }),
        getAuthStatus: async () => {
          authCalls++;
          return { authResult: { hasValidAuth: false } };
        },
      },
      recordError: (code, msg) => errors.push([code, msg]),
    };
    await ctx.mL(signedInAgent, 1);
    assert.equal(authCalls, 2, 'signedIn transient invalid auth must retry');
    assert.equal(ctx.jmbCalls, 0, 'signedIn transient invalid auth must not call jmb');
    assert.deepEqual(errors, [['ASVF', 'transient_invalid_auth']]);

    // Explicit failureDetails or uninitialized still calls jmb
    const uninitAgent = { ...signedInAgent, _authState: { state: 'uninitialized' } };
    await ctx.mL(uninitAgent, 0);
    assert.equal(ctx.jmbCalls, 1, 'uninitialized invalid auth must still call jmb');
  } finally {
    fs.rmSync(tmpSynth, { recursive: true, force: true });
  }
  console.log('test Stage 1 & 2 main.js patches: OK');
}

// ---------------------------------------------------------------------------
// Stage 4: Desktop Ergonomics, Chat Ergonomics, Generative UI, i18n, QoL
// ---------------------------------------------------------------------------
{
  // 4.1 Desktop Mode Enter = Newline (IME-safe) + expand + focus suppression
  const { windowObj, document, body, MockEvent } = createMockDom();
  const store = new Map();
  windowObj.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
  };
  windowObj.HTMLElement = windowObj.HTMLInputElement || function () {};
  windowObj.Android = { isDesktopMode: () => true, isExtraKeysVisible: () => false };
  const webOptCode = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  vm.runInNewContext(webOptCode, windowObj);
  assert.equal(typeof windowObj.__agSuppressComposerFocus, 'function', '__agSuppressComposerFocus must be exported');

  const compHost = document.createElement('div');
  compHost.setAttribute('data-agent-composer-root', '');
  const ta = document.createElement('textarea');
  ta.value = 'hello';
  ta.selectionStart = 5;
  ta.selectionEnd = 5;
  compHost.appendChild(ta);
  body.appendChild(compHost);

  const mbCode = fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8');
  vm.runInNewContext(mbCode, windowObj);
  windowObj.__agMobileBridge.setEnterNewlineDesktop(true);
  assert.equal(windowObj.__agMobileBridge.isEnterNewlineDesktop(), true);

  let prevented = false;
  document.dispatchEvent(Object.assign(new MockEvent('keydown', { cancelable: true }), {
    key: 'Enter', target: ta, isComposing: true, keyCode: 13,
    preventDefault() { prevented = true; }
  }));
  assert.equal(prevented, false, 'IME isComposing Enter must not be intercepted');

  document.dispatchEvent(Object.assign(new MockEvent('keydown', { cancelable: true }), {
    key: 'Enter', target: ta, isComposing: false, keyCode: 229,
    preventDefault() { prevented = true; }
  }));
  assert.equal(prevented, false, 'IME keyCode 229 Enter must not be intercepted');

  document.dispatchEvent(Object.assign(new MockEvent('keydown', { cancelable: true }), {
    key: 'Enter', target: ta, ctrlKey: true, isComposing: false, keyCode: 13,
    preventDefault() { prevented = true; }
  }));
  assert.equal(prevented, false, 'Ctrl+Enter must not be intercepted');

  document.dispatchEvent(Object.assign(new MockEvent('keydown', { cancelable: true }), {
    key: 'Enter', target: ta, isComposing: false, keyCode: 13,
    preventDefault() { prevented = true; }
  }));
  assert.equal(prevented, true, 'Desktop Mode plain Enter must preventDefault and insert newline');
  assert.equal(ta.value, 'hello\n');

  assert.equal(windowObj.__agMobileBridge.toggleComposerExpand(), true);
  assert.equal(windowObj.__agMobileBridge.isComposerExpanded(), true);

  // 4.2 Generative UI main.js unlock + swarm_pane_chip toggle + chat_ergonomics
  const mainJsPath = path.join(GEN_DIR, 'main.js');
  if (fs.existsSync(mainJsPath)) {
    const patchedMain = fs.readFileSync(mainJsPath, 'utf8');
    assert.ok(patchedMain.includes('generativeUi:{feature:{enabled:!0}'), 'main.js must unlock generativeUi');
  }

  const swarmCtx = createMockDom();
  const sStore = new Map();
  swarmCtx.windowObj.localStorage = {
    getItem: (k) => (sStore.has(k) ? sStore.get(k) : null),
    setItem: (k, v) => sStore.set(k, String(v)),
  };
  const sideToggle = swarmCtx.document.createElement('button');
  sideToggle.setAttribute('data-testid', 'mobile-toggle-aux-sidebar');
  sideToggle.isConnected = true;
  sideToggle.getBoundingClientRect = () => ({ width: 24, height: 24 });
  swarmCtx.body.insertBefore = (el) => swarmCtx.body.appendChild(el);
  swarmCtx.body.appendChild(sideToggle);
  sideToggle.parentElement = swarmCtx.body;
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'swarm_pane_chip.js'), 'utf8'), swarmCtx.windowObj);
  assert.equal(swarmCtx.windowObj.__agSwarmPaneChip.isEnabled(), true);
  assert.equal(swarmCtx.windowObj.__agSwarmPaneChip.setEnabled(false), false);
  assert.equal(swarmCtx.windowObj.__agSwarmPaneChip.isMounted(), false);
  assert.equal(swarmCtx.windowObj.__agSwarmPaneChip.setEnabled(true), true);
  assert.equal(swarmCtx.windowObj.__agSwarmPaneChip.isMounted(), true);

  const ergoCtx = createMockDom();
  const errTurn = ergoCtx.document.createElement('div');
  errTurn.setAttribute('role', 'article');
  errTurn.setAttribute('aria-label', 'Agent response');
  errTurn.textContent = 'Upstream unreachable: quota exceeded';
  ergoCtx.body.appendChild(errTurn);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'chat_ergonomics.js'), 'utf8'), ergoCtx.windowObj);
  ergoCtx.windowObj.__agChatErgonomics.scanNow();
  assert.ok(errTurn.querySelector('[data-testid="agy-ergo-copy"]'), 'Errored turn must get Copy button');
  assert.ok(errTurn.querySelector('[data-testid="agy-ergo-edit-retry"]'), 'Errored turn must get Edit & Retry button');
  assert.ok(errTurn.querySelector('[data-testid="agy-ergo-new-branch"]'), 'Agent turn must get New Branch button');
  const codeOnlyTurn = ergoCtx.document.createElement('div');
  codeOnlyTurn.setAttribute('role', 'article');
  codeOnlyTurn.setAttribute('aria-label', 'Agent response');
  const okPara = ergoCtx.document.createElement('p');
  okPara.textContent = 'All good';
  const codeErr = ergoCtx.document.createElement('code');
  codeErr.textContent = 'error: failed';
  codeOnlyTurn.appendChild(okPara);
  codeOnlyTurn.appendChild(codeErr);
  assert.equal(ergoCtx.windowObj.__agChatErgonomics.isErrorTurn(codeOnlyTurn), false, 'isErrorTurn must ignore <code> text without cloneNode');
  const branchPrompt = ergoCtx.windowObj.__agChatErgonomics.buildBranchPrompt([
    { role: 'user', text: 'First question' },
    { role: 'assistant', text: 'First answer' }
  ], 500);
  assert.ok(branchPrompt.includes('[User]\nFirst question') && branchPrompt.includes('[Assistant]\nFirst answer'));

  // 4.3 i18n EN / RU / ZH without touching chat content or code
  const i18nCtx = createMockDom();
  const iStore = new Map();
  i18nCtx.windowObj.localStorage = {
    getItem: (k) => (iStore.has(k) ? iStore.get(k) : null),
    setItem: (k, v) => iStore.set(k, String(v)),
  };
  const chromeBtn = i18nCtx.document.createElement('button');
  chromeBtn.textContent = 'Settings';
  const codeNode = i18nCtx.document.createElement('code');
  codeNode.textContent = 'Settings';
  const msgNode = i18nCtx.document.createElement('div');
  msgNode.setAttribute('data-turn-content', '');
  msgNode.textContent = 'Settings';
  i18nCtx.body.appendChild(chromeBtn);
  i18nCtx.body.appendChild(codeNode);
  i18nCtx.body.appendChild(msgNode);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'i18n.js'), 'utf8'), i18nCtx.windowObj);
  i18nCtx.windowObj.__agI18n.setLocale('ru');
  assert.equal(chromeBtn.textContent, 'Настройки');
  assert.equal(codeNode.textContent, 'Settings', 'i18n must never translate <code>');
  assert.equal(msgNode.textContent, 'Settings', 'i18n must never translate chat content');
  i18nCtx.windowObj.__agI18n.setLocale('zh');
  assert.equal(chromeBtn.textContent, '设置');
  i18nCtx.windowObj.__agI18n.setLocale('en');
  assert.equal(chromeBtn.textContent, 'Settings');
  assert.equal(chromeBtn.textContent, 'Settings');

  // 4.4 paths.js skips source files & viewport.js adds foldable CSS
  const pathCtx = createMockDom();
  pathCtx.windowObj.Android = {
    isDesktopMode: () => false,
    isExtraKeysVisible: () => false,
    getMicrophonePermissionState: () => 'granted',
  };
  const srcLink = pathCtx.document.createElement('a');
  srcLink.setAttribute('href', 'file:///storage/emulated/0/proj/Main.java#L12');
  srcLink.textContent = 'Main.java';
  pathCtx.body.appendChild(srcLink);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8'), pathCtx.windowObj);
  pathCtx.document.dispatchEvent(Object.assign(new pathCtx.MockEvent('click', { cancelable: true }), { target: srcLink }));
  assert.equal(pathCtx.document.getElementById('ag-mb-path-card'), null, 'Source file link must defer to native viewer');

  const foldCss = document.getElementById('agy-foldable-css');
  assert.ok(foldCss && foldCss.textContent.includes('max-width: 420px') && foldCss.textContent.includes('max-width: 360px'));

  console.log('test Stage 4 patches: OK');
}

// ---------------------------------------------------------------------------
// 11. Test Auto-Failover (account_switcher.js + bridge.core.js) & lazy i18n
// ---------------------------------------------------------------------------
{
  const { windowObj, document } = createMockDom();
  const switches = [];
  const quotaMarks = [];
  let restarts = 0;

  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'af-tok';
  windowObj.Android = {
    listSavedAccounts: () => JSON.stringify([
      { id: 'a1', email: 'a1@example.com', active: true },
      { id: 'a2', email: 'a2@example.com', active: false, healthy: true }
    ]),
    markAccountQuotaLimited(tok, id, cooldownMs, code) {
      quotaMarks.push({ tok, id, cooldownMs, code });
      return '{}';
    },
    getRecommendedSwitchAccount: () => JSON.stringify({ id: 'a2', email: 'a2@example.com', name: 'A2' }),
    switchSavedAccount(tok, id) {
      switches.push({ tok, id });
      return JSON.stringify({ ok: true, accountId: id });
    },
    restartCoreForAccountSwitch() { restarts += 1; }
  };

  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'account_switcher.js'), 'utf8'), windowObj);
  assert.equal(windowObj.__agAccountSwitcher.isAutoFailoverEnabled(), true, 'Auto-failover defaults to enabled');

  // Cancel aborts scheduled auto-switch
  windowObj.__agQuotaDetected({ code: 'http_429', retryAfterMs: 120000, autoDelayMs: 40 });
  const banner = document.getElementById('ag-quota-banner');
  assert.ok(banner && banner.getAttribute('data-auto-failover') === 'true', 'Auto-failover banner should mount');
  const cancelBtn = banner.querySelector('[data-action="cancel"]');
  assert.ok(cancelBtn, 'Cancel button should be present');
  cancelBtn.onclick();
  await new Promise((r) => setTimeout(r, 70));
  assert.equal(switches.length, 0, 'Cancelled auto-failover must not switch');

  // Timer triggers switch & core restart, then cooldown blocks immediate 2nd switch
  windowObj.__agAccountSwitcher.resetFailoverGuardForTests();
  windowObj.__agQuotaDetected({ code: 'resource_exhausted', autoDelayMs: 15 });
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(switches.length, 1);
  assert.equal(switches[0].id, 'a2');
  assert.equal(restarts, 1);

  windowObj.__agQuotaDetected({ code: 'http_429', autoDelayMs: 10 });
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(switches.length, 1, 'Cooldown guard must prevent rapid oscillation');

  // Trajectory quota error triggers auto-failover on live turn and dedupes repeats
  windowObj.__agAccountSwitcher.resetFailoverGuardForTests();
  let cacheCleared = 0;
  windowObj.__agClearBootAuthCache = () => { cacheCleared += 1; };
  windowObj.__agMarkActiveTrajectory('traj-live-1');
  const futureIso = new Date(Date.now() + 3600 * 1000).toISOString();
  windowObj.__agOnTrajectoryQuotaError({
    kind: 'longTermQuotaExceeded',
    trajectoryId: 'traj-live-1',
    stepIndex: 5,
    modelName: 'MODEL_PLACEHOLDER',
    resetTimestamp: futureIso,
    quotaRefilled: false,
    email: 'a1@example.com'
  });
  const trajBanner = document.getElementById('ag-quota-banner');
  assert.ok(trajBanner && trajBanner.getAttribute('data-auto-failover') === 'true', 'Live trajectory quota error must trigger auto-failover');
  trajBanner.querySelector('[data-action="switch-now"]').onclick();
  assert.equal(switches.length, 2, 'Switch now must execute account switch');
  assert.ok(cacheCleared >= 1, 'Account switch must clear boot auth cache');

  // Duplicate trajectory error with same key is ignored
  windowObj.__agOnTrajectoryQuotaError({
    kind: 'longTermQuotaExceeded',
    trajectoryId: 'traj-live-1',
    stepIndex: 5,
    modelName: 'MODEL_PLACEHOLDER',
    resetTimestamp: futureIso,
    quotaRefilled: false,
    email: 'a1@example.com'
  });
  assert.equal(switches.length, 2, 'Duplicate trajectory error must be ignored');

  // extractQuotaSnapshot skips disabled buckets and formats group + window labels
  const snap = windowObj.__agAccountSwitcher.extractQuotaSnapshot({
    groups: [{
      displayName: 'Gemini',
      buckets: [
        { window: '5h', remainingFraction: 0.4, disabled: false },
        { window: '7d', remainingFraction: 0.0, disabled: true }
      ]
    }]
  }, 'summary');
  assert.equal(snap.buckets.length, 1);
  assert.equal(snap.buckets[0].label, 'Gemini · 5h limit');

  // fetch-rewrite inspects resp.ok === true RetrieveUserQuotaSummary JSON responses
  const reportedQuotas = [];
  const { windowObj: qWin } = createMockDom();
  qWin.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
  qWin.__agReportModelQuota = (data, source) => reportedQuotas.push({ data, source });
  qWin.Headers = globalThis.Headers;
  qWin.fetch = async () => ({
    status: 200,
    ok: true,
    headers: new globalThis.Headers({ 'content-type': 'application/json' }),
    clone() { return this; },
    async json() { return { groups: [{ displayName: 'Pro', buckets: [{ window: '5h', remainingFraction: 0.8 }] }] }; }
  });
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), qWin);
  await qWin.fetch('https://127.0.0.1:45123/exa.language_server_pb.LanguageServerService/RetrieveUserQuotaSummary');
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(reportedQuotas.length, 1, 'resp.ok JSON RetrieveUserQuotaSummary must be inspected');
  assert.equal(reportedQuotas[0].source, 'summary');

  // fetch-rewrite detects HTTP 429 Retry-After and JSON resource_exhausted
  const detected = [];
  const { windowObj: netWin } = createMockDom();
  netWin.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
  netWin.__agQuotaDetected = (info) => detected.push(info);
  netWin.Headers = globalThis.Headers;
  let fetchStep = 0;
  netWin.fetch = async () => {
    fetchStep += 1;
    if (fetchStep === 1) {
      return { status: 429, ok: false, headers: new globalThis.Headers({ 'retry-after': '120' }), clone() { return this; } };
    }
    return {
      status: 429,
      ok: false,
      headers: new globalThis.Headers({ 'content-type': 'application/json' }),
      clone() { return this; },
      async json() { return { code: 'resource_exhausted', message: 'Quota hit' }; }
    };
  };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), netWin);
  await netWin.fetch('https://127.0.0.1:45123/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage');
  assert.equal(detected.length, 1);
  assert.equal(detected[0].code, 'http_429');
  assert.equal(detected[0].retryAfterMs, 120000);

  netWin.fetch = async () => ({
    status: 500,
    ok: false,
    headers: new globalThis.Headers({ 'content-type': 'application/json' }),
    clone() { return this; },
    async json() { return { code: 'resource_exhausted', message: 'Quota hit' }; }
  });
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), netWin);
  // Call via wrapped fetch from first install won't re-wrap, so test directly on a fresh context for 500 JSON:
  const { windowObj: netWin2 } = createMockDom();
  const detected2 = [];
  netWin2.location = { search: '?port=45123', href: 'https://127.0.0.1:45123/?port=45123' };
  netWin2.__agQuotaDetected = (info) => detected2.push(info);
  netWin2.Headers = globalThis.Headers;
  netWin2.fetch = async () => ({
    status: 500,
    ok: false,
    headers: new globalThis.Headers({ 'content-type': 'application/json' }),
    clone() { return this; },
    async json() { return { code: 'resource_exhausted', message: 'Quota hit' }; }
  });
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), netWin2);
  await netWin2.fetch('https://127.0.0.1:45123/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage');
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(detected2.length, 1);
  assert.equal(detected2[0].code, 'resource_exhausted');

  // Extended RU/ZH i18n JSON parity & lazy loadExtendedDict merge
  const ruDict = JSON.parse(fs.readFileSync(path.join(WEB_DIR, 'i18n_agy', 'ru.json'), 'utf8'));
  const zhDict = JSON.parse(fs.readFileSync(path.join(WEB_DIR, 'i18n_agy', 'zh.json'), 'utf8'));
  const ruKeys = Object.keys(ruDict).sort();
  const zhKeys = Object.keys(zhDict).sort();
  assert.ok(ruKeys.length >= 150, 'ru.json must have >= 150 curated keys');
  assert.deepEqual(ruKeys, zhKeys, 'ru.json and zh.json must have exact key parity');

  // Upstream Chrome i18n catalog presence & message schema
  const enCatalog = JSON.parse(fs.readFileSync(path.join(WEB_DIR, 'i18n', 'en.json'), 'utf8'));
  assert.ok(Object.keys(enCatalog).length >= 5000, 'upstream i18n/en.json must have >= 5000 keys');
  assert.equal(enCatalog['4526237089526874200'].message, 'Account');

  const lazyCtx = createMockDom();
  const extBtn = lazyCtx.document.createElement('button');
  extBtn.textContent = 'Ask anything';
  lazyCtx.body.appendChild(extBtn);
  lazyCtx.windowObj.fetch = async (url) => {
    assert.equal(url, './i18n_agy/ru.json');
    return { ok: true, async json() { return ruDict; } };
  };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'i18n.js'), 'utf8'), lazyCtx.windowObj);
  lazyCtx.windowObj.__agI18n.setLocale('ru');
  await new Promise((r) => setTimeout(r, 15));
  assert.equal(extBtn.textContent, 'Спросите что угодно');

  // Shared __AG_DOM_HUB__ consolidates MutationObservers across patches
  const hubCtx = createMockDom();
  let hubMoCount = 0;
  hubCtx.windowObj.MutationObserver = class CountingMO {
    constructor(cb) { this.cb = cb; hubMoCount++; }
    observe() {}
    disconnect() {}
  };
  hubCtx.windowObj.localStorage = {
    map: new Map([['ag_ui_locale', 'ru']]),
    getItem(k) { return this.map.has(k) ? this.map.get(k) : null; },
    setItem(k, v) { this.map.set(k, String(v)); }
  };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), hubCtx.windowObj);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'chat_ergonomics.js'), 'utf8'), hubCtx.windowObj);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'swarm_pane_chip.js'), 'utf8'), hubCtx.windowObj);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'project_delete_folder.js'), 'utf8'), hubCtx.windowObj);
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'i18n.js'), 'utf8'), hubCtx.windowObj);
  assert.equal(hubMoCount, 1, 'all hub-migrated patches must share a single MutationObserver');
  assert.ok(hubCtx.windowObj.__AG_DOM_HUB__.subscriberCount() >= 4);

  console.log('test auto-failover & lazy i18n: OK');
}

// ---------------------------------------------------------------------------
// 15. Phase 1: synthetic online loop guard, AbortSignal cleanup, gRPC-Web 0x80
// ---------------------------------------------------------------------------
{
  const { windowObj, document } = createMockDom();
  const listeners = new Map();
  let timerId = 0;
  const scheduled = new Map();
  windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  windowObj.Event = class Event { constructor(t) { this.type = t; } };
  windowObj.addEventListener = (t, fn) => {
    if (!listeners.has(t)) listeners.set(t, []);
    listeners.get(t).push(fn);
  };
  windowObj.dispatchEvent = (ev) => {
    for (const fn of (listeners.get(ev.type) || []).slice()) fn(ev);
    return true;
  };
  windowObj.setTimeout = (fn) => {
    const id = ++timerId;
    scheduled.set(id, fn);
    return id;
  };
  windowObj.clearTimeout = (id) => { scheduled.delete(id); };
  windowObj.fetch = async () => ({ ok: true, status: 200 });

  const code = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(code, windowObj);

  windowObj.__agBridgeCore.notifyNetworkFailure();
  for (let i = 0; i < 12; i++) {
    const first = scheduled.entries().next().value;
    assert.ok(first, `Expected reconnect timer at step ${i + 1}`);
    scheduled.delete(first[0]);
    first[1]();
  }
  assert.equal(scheduled.size, 0, 'Reconnect loop must stop after MAX_RECONNECT_ATTEMPTS');
  assert.ok(document.getElementById('ag-net-banner').textContent.includes('offline'));

  // AbortSignal listener removal + gRPC-Web 0x80 trailer detection in stream & unary
  const streamQuota = [];
  const { windowObj: sw } = createMockDom();
  sw.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  sw.TextDecoder = globalThis.TextDecoder;
  sw.TextEncoder = globalThis.TextEncoder;
  sw.ReadableStream = globalThis.ReadableStream;
  sw.Response = globalThis.Response;
  sw.Headers = globalThis.Headers;
  sw.__agQuotaDetected = (q) => streamQuota.push(q);
  const trailerBytes = new TextEncoder().encode('grpc-status: 8\r\ngrpc-message: Stream%20Quota\r\n');
  const frame = new Uint8Array(5 + trailerBytes.length);
  frame[0] = 0x80;
  frame[3] = (trailerBytes.length >> 8) & 0xff;
  frame[4] = trailerBytes.length & 0xff;
  frame.set(trailerBytes, 5);
  let removeCalled = false;
  const sig = {
    aborted: false,
    addEventListener() {},
    removeEventListener(t) { if (t === 'abort') removeCalled = true; }
  };
  sw.fetch = async () => new globalThis.Response(
    new globalThis.ReadableStream({
      start(c) { c.enqueue(frame); c.close(); }
    }),
    { status: 200, headers: { 'content-type': 'application/grpc-web+json' } }
  );
  vm.runInNewContext(code, sw);
  const sResp = await sw.fetch('https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates', { signal: sig });
  const rdr = sResp.body.getReader();
  while (!(await rdr.read()).done) {}
  assert.equal(removeCalled, true, 'AbortSignal listener must be removed on stream completion');
  assert.equal(streamQuota.length, 1);
  assert.equal(streamQuota[0].message, 'Stream Quota');

  const unaryQuota = [];
  const { windowObj: uw } = createMockDom();
  uw.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  uw.TextDecoder = globalThis.TextDecoder;
  uw.TextEncoder = globalThis.TextEncoder;
  uw.Headers = globalThis.Headers;
  uw.__agQuotaDetected = (q) => unaryQuota.push(q);
  uw.fetch = async () => ({
    status: 200,
    ok: true,
    headers: new globalThis.Headers({ 'content-type': 'application/grpc-web+json' }),
    clone() { return this; },
    async arrayBuffer() { return frame.buffer; }
  });
  vm.runInNewContext(code, uw);
  await uw.fetch('https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage', { method: 'POST' });
  await new Promise((r) => setTimeout(r, 15));
  assert.equal(unaryQuota.length, 1);
  assert.equal(unaryQuota[0].code, 'resource_exhausted');

  console.log('test phase 1 streaming & gRPC-Web quota: OK');
}

// ---------------------------------------------------------------------------
// 16. Phase 2: transient auth failure guard, reload cooldown & ResizeObserver filter
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  const ssMap = new Map();
  let reloads = 0;
  windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/', reload() { reloads++; } };
  windowObj.sessionStorage = {
    getItem(k) { return ssMap.has(k) ? ssMap.get(k) : null; },
    setItem(k, v) { ssMap.set(k, String(v)); }
  };
  windowObj.Headers = globalThis.Headers;
  windowObj.Response = globalThis.Response;
  windowObj.TextEncoder = globalThis.TextEncoder;
  windowObj.TextDecoder = globalThis.TextDecoder;
  windowObj.setTimeout = (fn) => { fn(); return 1; };

  const HAS_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/HasAuthToken';
  const AUTH_URL = 'https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetAuthStatus';
  const seeded = JSON.stringify({
    ts: Date.now(),
    contentType: 'application/json',
    encoding: 'utf8',
    body: JSON.stringify({ authResult: { hasValidAuth: true, projectId: 'p-keep' } })
  });
  windowObj.localStorage.setItem('agy_boot_auth_status_v1', seeded);
  windowObj.fetch = async (url) => {
    if (String(url) === HAS_URL) {
      return new globalThis.Response(JSON.stringify({ hasToken: true }), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    if (String(url) === AUTH_URL) {
      return new globalThis.Response(JSON.stringify({ authResult: { hasValidAuth: false, errorMessage: 'network timeout' } }), { status: 200, headers: { 'content-type': 'application/json' } });
    }
    return new globalThis.Response('{}', { status: 200 });
  };
  const bridgeCode = fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8');
  vm.runInNewContext(bridgeCode, windowObj);
  await windowObj.fetch(HAS_URL, { method: 'POST', body: '{}' });
  await windowObj.fetch(AUTH_URL, { method: 'POST', body: '{}' });
  await new Promise((r) => setTimeout(r, 15));
  assert.ok(windowObj.localStorage.getItem('agy_boot_auth_status_v1'), 'Transient auth failure must keep boot auth cache');
  assert.equal(reloads, 0, 'Transient auth failure must not reload');

  // Verify ResizeObserver loop is ignored and startupErrors is capped at 50
  const uiErrors = [];
  const { windowObj: ew } = createMockDom();
  const evListeners = new Map();
  ew.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok';
  ew.Android = { onUiError(_t, msg) { uiErrors.push(msg); }, onUiReady() {} };
  ew.addEventListener = (t, fn) => {
    if (!evListeners.has(t)) evListeners.set(t, []);
    evListeners.get(t).push(fn);
  };
  ew.setTimeout = () => 1;
  ew.setInterval = () => 1;
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'startup_ready.js'), 'utf8'), ew);
  for (const fn of (evListeners.get('error') || [])) {
    fn({ message: 'ResizeObserver loop completed with undelivered notifications.' });
  }
  assert.equal(uiErrors.length, 0, 'Benign ResizeObserver error must not call Android.onUiError');
  for (let i = 0; i < 60; i++) {
    for (const fn of (evListeners.get('error') || [])) {
      fn({ message: 'real err ' + i });
    }
  }
  assert.equal(uiErrors.length, 60);
  assert.equal(ew.__agStartupReady.errorCount(), 50, 'startupErrors must be capped at 50');

  console.log('test phase 2 auth guard & error capture: OK');
}

// ---------------------------------------------------------------------------
// 16. Wave 1: no response clone on 200 OK JSON or streaming RPC + valid OLED CSS
// ---------------------------------------------------------------------------
{
  let cloneCalls = 0;
  const { windowObj } = createMockDom();
  windowObj.location = { search: '?port=45157', href: 'https://127.0.0.1:45157/' };
  windowObj.__agQuotaDetected = () => {};
  windowObj.Headers = globalThis.Headers;
  windowObj.TextDecoder = globalThis.TextDecoder;
  windowObj.TextEncoder = globalThis.TextEncoder;
  windowObj.ReadableStream = globalThis.ReadableStream;
  windowObj.Response = globalThis.Response;
  windowObj.fetch = async (u) => {
    if (String(u).includes('StreamAgentStateUpdates')) {
      return new globalThis.Response(
        new globalThis.ReadableStream({ start(c) { c.enqueue(new Uint8Array([0, 0, 0, 0, 2, 123, 125])); c.close(); } }),
        { status: 200, headers: { 'content-type': 'application/grpc-web+json' } }
      );
    }
    return {
      status: 200,
      ok: true,
      headers: new globalThis.Headers({ 'content-type': 'application/json' }),
      clone() { cloneCalls++; return this; },
      async json() { return { ok: true }; }
    };
  };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), windowObj);
  await windowObj.fetch('https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/GetAllCascadeTrajectories');
  const sr = await windowObj.fetch('https://127.0.0.1:45157/exa.language_server_pb.LanguageServerService/StreamAgentStateUpdates');
  const rdr = sr.body.getReader();
  while (!(await rdr.read()).done) {}
  assert.equal(cloneCalls, 0, '200 OK JSON and streaming RPC must not call resp.clone()');

  const webOptSrc = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  assert.ok(!webOptSrc.includes('0 0% 0%'), 'Invalid HSL triplet --background: 0 0% 0% must be removed');
  assert.ok(webOptSrc.includes('--background: #000000 !important;'), 'OLED Pure Black must set --background: #000000 !important');
  assert.ok(webOptSrc.includes('[style*="backdrop-filter"]'), 'Inline backdrop-filter must be blocked for PowerVR');

  // Wave 2: sidebar-reconcile short-circuits status=2 and agent-notifications deduplicates repeated states
  const w2 = createMockDom();
  let wasFinishedCalls = 0;
  const agentStateCalls = [];
  w2.windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok';
  w2.windowObj.Android = {
    wasAgentRecentlyFinished() { wasFinishedCalls++; return false; },
    onAgentState(_t, id, st, idle, stage) { agentStateCalls.push({ id, st, idle, stage }); },
    setVisibleConversation() {}
  };
  vm.runInNewContext(webOptSrc, w2.windowObj);
  w2.windowObj.__AGY_NOTIFY_AGENT_STATE__({ conversationId: 'conv_w2', status: 2, fullyIdle: false, stage: 'Thinking' });
  w2.windowObj.__AGY_NOTIFY_AGENT_STATE__({ conversationId: 'conv_w2', status: 2, fullyIdle: false, stage: 'Thinking' });
  assert.equal(wasFinishedCalls, 0, 'status=2 must not invoke sync wasAgentRecentlyFinished JNI');
  assert.equal(agentStateCalls.length, 1, 'duplicate onAgentState payload must be deduplicated');

  const mainGenPath = path.join(GEN_DIR, 'main.js');
  if (fs.existsSync(mainGenPath)) {
    const mainGen = fs.readFileSync(mainGenPath, 'utf8');
    for (const marker of ['__agProtoReg', '_agLoadVendor', '_agNoAnim', '_agTokLru', '_agSkipOverlayScrollbar', '_agSlugs']) {
      assert.ok(mainGen.includes(marker), `generated/main.js missing optimization marker: ${marker}`);
    }
    assert.ok(fs.existsSync(path.join(GEN_DIR, 'vendor', 'elk.js')), 'vendor/elk.js must be extracted');
    assert.ok(fs.existsSync(path.join(GEN_DIR, 'vendor', 'katex.js')), 'vendor/katex.js must be extracted');
  }

  console.log('test wave 1 web OOM & OLED guards: OK');
}

// ---------------------------------------------------------------------------
// 17. Lazy loader (__agLazy) & compact chat layout
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  const doc = windowObj.document;
  const appendedScripts = [];
  doc.head = {
    appendChild(el) {
      appendedScripts.push(el);
      if (typeof el.onload === 'function') el.onload();
    }
  };
  windowObj.__AG_ASSET_VERSION__ = 'v42';
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'bridge.core.js'), 'utf8'), windowObj);

  assert.ok(windowObj.__agLazy && typeof windowObj.__agLazy.load === 'function', '__agLazy.load must exist');
  assert.ok(typeof windowObj.__agLazy.ensurePrism === 'function', '__agLazy.ensurePrism must exist');
  assert.ok(fs.existsSync(path.join(GEN_DIR, 'compiled_tailwind.css')), 'generated/compiled_tailwind.css must exist');
  assert.ok(windowObj.__agExternalModels && windowObj.__agExternalModels.__lazy === true, '__agExternalModels lazy stub must exist');
  assert.ok(windowObj.AgyCustomProvider && windowObj.AgyCustomProvider.__lazy === true, 'AgyCustomProvider lazy stub must exist');

  await Promise.all([
    windowObj.__agLazy.load('patches/external_models.js'),
    windowObj.__agLazy.load('patches/external_models.js')
  ]);
  assert.equal(appendedScripts.length, 1, 'duplicate __agLazy.load calls must be deduplicated');
  assert.equal(appendedScripts[0].src, './generated/patches/external_models.js?v=v42');
  assert.equal(windowObj.__agLazy.isLoaded('patches/external_models.js'), true);

  // Compact layout default ON, off-ramp, and live toggle
  const wCompact = createMockDom();
  const attrs = {};
  wCompact.windowObj.document.documentElement = {
    setAttribute(k, v) { attrs[k] = v; },
    removeAttribute(k) { delete attrs[k]; }
  };
  const lsMap = {};
  wCompact.windowObj.localStorage = {
    getItem(k) { return Object.prototype.hasOwnProperty.call(lsMap, k) ? lsMap[k] : null; },
    setItem(k, v) { lsMap[k] = String(v); }
  };
  const webOptSrc = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  vm.runInNewContext(webOptSrc, wCompact.windowObj);
  assert.equal(attrs['data-ag-compact'], '1', 'compact layout must be enabled by default');
  assert.equal(wCompact.windowObj.__agIsCompactLayout(), true);
  wCompact.windowObj.__agSetCompactLayout(false);
  assert.equal(attrs['data-ag-compact'], undefined, '__agSetCompactLayout(false) must remove data-ag-compact');
  assert.equal(lsMap.ag_compact_layout, '0');
  wCompact.windowObj.__agSetCompactLayout(true);
  assert.equal(attrs['data-ag-compact'], '1');

  const indexHtml = fs.readFileSync(path.join(GEN_DIR, '..', 'index.html'), 'utf8');
  const compactLinkIdx = indexHtml.indexOf('./compact_layout.css');
  const m3LinkIdx = indexHtml.indexOf('./m3_expressive.css');
  const tailwindLinkIdx = indexHtml.indexOf('./generated/compiled_tailwind.css');
  assert.ok(compactLinkIdx !== -1 && tailwindLinkIdx !== -1 && compactLinkIdx < tailwindLinkIdx, 'compact_layout.css must precede compiled_tailwind.css in index.html');
  assert.ok(m3LinkIdx !== -1 && m3LinkIdx > compactLinkIdx && m3LinkIdx < tailwindLinkIdx, 'm3_expressive.css must be linked between compact_layout.css and compiled_tailwind.css');

  // M3 Expressive bootstrap & dynamic palette injection
  const wM3 = createMockDom();
  const m3Classes = new Set();
  const m3HeadChildren = [];
  wM3.windowObj.document.documentElement.classList = {
    add(c) { m3Classes.add(c); },
    remove(c) { m3Classes.delete(c); },
    toggle(c, f) { if (f === undefined) { if (m3Classes.has(c)) m3Classes.delete(c); else m3Classes.add(c); return m3Classes.has(c); } if (f) m3Classes.add(c); else m3Classes.delete(c); return f; },
    contains(c) { return m3Classes.has(c); }
  };
  wM3.windowObj.document.head = {
    appendChild(el) { m3HeadChildren.push(el); el.parentNode = wM3.windowObj.document.head; }
  };
  wM3.windowObj.document.getElementById = (id) => m3HeadChildren.find((c) => c.id === id) || null;
  wM3.windowObj.document.head.removeChild = (el) => {
    const i = m3HeadChildren.indexOf(el);
    if (i !== -1) m3HeadChildren.splice(i, 1);
  };
  const m3Ls = { ag_m3_expressive: 'true', ag_m3_dynamic_color: 'true' };
  wM3.windowObj.localStorage = {
    getItem: (k) => (k in m3Ls ? m3Ls[k] : null),
    setItem: (k, v) => { m3Ls[k] = String(v); }
  };
  wM3.windowObj.__AG_HOST_FLAGS__ = {
    m3Expressive: true,
    m3DynamicColor: true,
    m3Palette: {
      dynamic: true,
      light: { '--md-sys-color-primary': '#3355aa', '--md-sys-color-surface': '#fbfaff' },
      dark: { '--md-sys-color-primary': '#b2c5ff', '--md-sys-color-surface': '#121318' }
    }
  };
  const m3BridgeCalls = [];
  wM3.windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-m3';
  wM3.windowObj.Android = {
    setM3Expressive(tok, v) { m3BridgeCalls.push({ tok, v }); return v; }
  };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'boot', 'theme-bootstrap.js'), 'utf8'), wM3.windowObj);
  assert.equal(m3Classes.has('agy-m3-expressive'), true, 'theme-bootstrap must add agy-m3-expressive when enabled');
  const dynStyle = wM3.windowObj.document.getElementById('agy-m3-dynamic-tokens');
  assert.ok(dynStyle && dynStyle.textContent.includes('#b2c5ff') && dynStyle.textContent.includes('#3355aa'), 'dynamic palette style must be mounted at boot');
  assert.equal(wM3.windowObj.__agApplyM3Palette(wM3.windowObj.__AG_HOST_FLAGS__.m3Palette, false), false);
  assert.equal(wM3.windowObj.document.getElementById('agy-m3-dynamic-tokens'), null, 'disabling dynamic color must remove agy-m3-dynamic-tokens style');
  vm.runInNewContext(webOptSrc, wM3.windowObj);
  assert.equal(wM3.windowObj.__agIsM3Expressive(), true);
  wM3.windowObj.__agSetM3Expressive(false);
  assert.equal(m3Classes.has('agy-m3-expressive'), false, '__agSetM3Expressive(false) must remove class');
  assert.equal(m3Ls.ag_m3_expressive, 'false');
  for (const lazyPatch of ['external_models.js', 'github_device_auth.js', 'project_delete_folder.js']) {
    assert.ok(!indexHtml.includes(`./generated/patches/${lazyPatch}`), `index.html must not eagerly load ${lazyPatch}`);
  }

  console.log('test lazy loader & compact layout: OK');
}

// ---------------------------------------------------------------------------
// 18. Android Settings tab (M4) & Custom AI Provider + opencode.json (M5)
// ---------------------------------------------------------------------------
{
  const { windowObj } = createMockDom();
  const doc = windowObj.document;
  doc.head = { appendChild() {} };
  doc.documentElement.classList = { contains(c) { return c === 'dark'; }, add() {}, remove() {} };

  const navBtns = [];
  const navContainer = {
    children: navBtns,
    parentElement: null,
    addEventListener() {},
    querySelectorAll() { return navBtns; },
    appendChild(el) { navBtns.push(el); el.parentElement = navContainer; }
  };
  const accountBtn = { textContent: 'Account', className: 'nav-btn', parentElement: navContainer };
  const feedbackBtn = { textContent: 'Provide Feedback', className: 'nav-btn', parentElement: navContainer };
  navBtns.push(accountBtn, feedbackBtn);
  const nativeContent = { id: 'native-pane', style: {}, contains() { return false; } };
  const wrapper = { children: [navContainer, nativeContent], appendChild() {}, parentElement: doc.body };
  navContainer.parentElement = wrapper;
  doc.body.appendChild = () => {};
  doc.querySelectorAll = (sel) => (sel.includes('button') ? navBtns : []);

  let compactState = true;
  windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-m4';
  windowObj.__agIsCompactLayout = () => compactState;
  windowObj.__agSetCompactLayout = (v) => { compactState = !!v; return compactState; };
  windowObj.Android = {
    isDesktopMode: () => false,
    getTextZoom: () => 100,
    importChatsFromFolder(tok) { assert.equal(tok, 'tok-m4'); },
    syncFromTermux(tok) { assert.equal(tok, 'tok-m4'); }
  };
  windowObj.__AG_DOM_HUB__ = { subscribe() { return () => {}; } };

  const androidSettingsSrc = fs.readFileSync(path.join(GEN_DIR, 'patches', 'android_settings.js'), 'utf8');
  vm.runInNewContext(androidSettingsSrc, windowObj);
  assert.equal(windowObj.__AG_ANDROID_SETTINGS_TAB__, true);
  assert.equal(navBtns.some((b) => b.id === 'agy-settings-nav-btn' && b.textContent === 'Android'), true, 'Android tab button must be injected');

  // mobile_bridge must suppress duplicate #ag-mb-settings-section when __AG_ANDROID_SETTINGS_TAB__ is active
  const mobileBridgeSrc = fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8');
  const wDup = createMockDom();
  wDup.windowObj.__AG_ANDROID_SETTINGS_TAB__ = true;
  wDup.windowObj.__AG_NATIVE_BRIDGE_TOKEN__ = 'tok-mb';
  wDup.windowObj.Android = {};
  vm.runInNewContext(mobileBridgeSrc, wDup.windowObj);
  assert.equal(wDup.windowObj.document.getElementById('ag-mb-settings-section'), null);

  // custom_provider.js: lazy stub replacement, opencode.json import/export
  const wCp = createMockDom();
  wCp.windowObj.document.readyState = 'loading';
  wCp.windowObj.document.addEventListener = () => {};
  wCp.windowObj.document.head = { appendChild() {} };
  wCp.windowObj.localStorage = (() => {
    const m = {};
    return { getItem: (k) => (k in m ? m[k] : null), setItem: (k, v) => { m[k] = String(v); }, removeItem: (k) => { delete m[k]; } };
  })();
  wCp.windowObj.__AG_ASSET_VERSION__ = 'v42';
  wCp.windowObj.AgyCustomProvider = { __lazy: true };
  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'custom_provider.js'), 'utf8'), wCp.windowObj);
  assert.equal(wCp.windowObj.AgyCustomProvider.__installed, true);

  const imported = wCp.windowObj.AgyCustomProvider.importOpenCode(JSON.stringify({
    provider: {
      my_openrouter: {
        name: 'My OpenRouter',
        options: { baseURL: 'https://openrouter.ai/api/v1', apiKey: 'sk-test-123' },
        models: { 'deepseek/deepseek-r1': { name: 'DeepSeek R1' } }
      }
    }
  }));
  assert.ok(imported.imported >= 1 || imported.providers >= 1 || wCp.windowObj.AgyCustomProvider.listProviders().length >= 1, 'importOpenCode must add provider');
  const exported = JSON.parse(wCp.windowObj.AgyCustomProvider.exportOpenCode(false));
  assert.ok(exported && exported.providers && Object.keys(exported.providers).length >= 1, 'exportOpenCode must output providers');

  let bodyTextReads = 0;
  let capturedObserverCb = null;
  const llDoc = {
    documentElement: {},
    head: { appendChild() {} },
    body: Object.defineProperty({}, 'textContent', {
      get() {
        bodyTextReads += 1;
        return '';
      }
    }),
    querySelector() { return null; },
    addEventListener() {}
  };
  const llCtx = {
    window: null,
    document: llDoc,
    __AG_ASSET_VERSION__: 'v42',
    MutationObserver: function (cb) {
      capturedObserverCb = cb;
      return { observe() {}, disconnect() {} };
    }
  };
  llCtx.window = llCtx;
  vm.runInNewContext(fs.readFileSync(path.resolve(GEN_DIR, '..', 'src', 'core', 'lazy-loader.js'), 'utf8'), llCtx);
  assert.equal(typeof capturedObserverCb, 'function', 'lazy-loader must register MutationObserver fallback');
  capturedObserverCb([]);
  assert.equal(bodyTextReads, 0, 'lazy-loader must not scan doc.body.textContent on DOM mutations');

  const webOptCheck = fs.readFileSync(path.join(GEN_DIR, 'patches', 'web_optimizations.js'), 'utf8');
  assert.ok(webOptCheck.includes('__agPauseHiddenIntervals'), 'web_optimizations.js must include __agPauseHiddenIntervals');
  assert.ok(webOptCheck.includes('content-visibility'), 'web_optimizations.js must include content-visibility rules');
  assert.ok(webOptCheck.includes('data-agy-long-chat'), 'web_optimizations.js must include data-agy-long-chat');
  assert.ok(mobileBridgeSrc.includes('document.hidden'), 'mobile_bridge.js must guard voice meter with document.hidden');

  // Verify custom_provider.js never injects Custom Providers into Settings modal,
  // while still injecting into a genuine model-selector-panel.
  {
    const wMenu = createMockDom();
    wMenu.windowObj.localStorage = (() => {
      const m = {};
      return { getItem: (k) => (k in m ? m[k] : null), setItem: (k, v) => { m[k] = String(v); }, removeItem: (k) => { delete m[k]; } };
    })();
    wMenu.windowObj.document.head = wMenu.document.head;
    wMenu.windowObj.document.readyState = 'complete';
    wMenu.windowObj.__AG_ASSET_VERSION__ = 'v42';
    wMenu.windowObj.AgyCustomProvider = { __lazy: true };
    const origQsa = wMenu.MockElement.prototype.querySelectorAll;
    wMenu.MockElement.prototype.matches = function (sel) {
      return sel.split(',').some((part) => {
        const s = part.trim();
        if (s.startsWith('.')) return this.classList.contains(s.slice(1));
        if (s.startsWith('[')) {
          const m = s.match(/^\[([^=\]]+)(?:="([^"]*)")?\]$/);
          return m ? (m[2] === undefined ? this.hasAttribute(m[1]) : this.getAttribute(m[1]) === m[2]) : false;
        }
        return this.tagName === s.toUpperCase();
      });
    };
    const origInsertBefore = wMenu.MockElement.prototype.insertBefore;
    if (!origInsertBefore) {
      wMenu.MockElement.prototype.insertBefore = function (node, ref) {
        node.parentNode = this;
        const idx = ref ? this.children.indexOf(ref) : -1;
        if (idx >= 0) this.children.splice(idx, 0, node);
        else this.children.push(node);
        node.isConnected = true;
        return node;
      };
    }
    wMenu.MockElement.prototype.remove = function () {
      if (this.parentNode && this.parentNode.removeChild) this.parentNode.removeChild(this);
    };
    Object.defineProperty(wMenu.MockElement.prototype, 'parentElement', {
      get() { return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null; },
      configurable: true
    });
    Object.defineProperty(wMenu.MockElement.prototype, 'nextElementSibling', {
      get() {
        if (!this.parentNode) return null;
        const idx = this.parentNode.children.indexOf(this);
        return idx >= 0 && idx + 1 < this.parentNode.children.length ? this.parentNode.children[idx + 1] : null;
      },
      configurable: true
    });
    wMenu.MockElement.prototype.replaceChildren = function (...nodes) {
      this.children = [];
      for (const n of nodes) this.appendChild(n);
    };
    void origQsa;

    const settingsDlg = wMenu.document.createElement('div');
    settingsDlg.setAttribute('role', 'dialog');
    settingsDlg.className = 'agy-dialog settings-modal-container';
    const modelsHeading = wMenu.document.createElement('h2');
    modelsHeading.textContent = 'Models';
    const geminiBtn = wMenu.document.createElement('button');
    geminiBtn.textContent = 'Gemini Neon';
    const claudeBtn = wMenu.document.createElement('button');
    claudeBtn.textContent = 'Claude Opus';
    settingsDlg.appendChild(modelsHeading);
    settingsDlg.appendChild(geminiBtn);
    settingsDlg.appendChild(claudeBtn);
    const strayCp = wMenu.document.createElement('div');
    strayCp.setAttribute('data-agy-cp-injected', '1');
    settingsDlg.appendChild(strayCp);
    wMenu.document.body.appendChild(settingsDlg);

    const modelPanel = wMenu.document.createElement('div');
    modelPanel.setAttribute('data-testid', 'model-selector-panel');
    wMenu.document.body.appendChild(modelPanel);

    vm.runInNewContext(
      fs.readFileSync(path.resolve(GEN_DIR, '..', 'src', 'patches', 'custom_provider', 'install.js'), 'utf8')
        + '\ncpInstallModelMenu();',
      Object.assign(wMenu.windowObj, {
        cpGlobal: wMenu.windowObj,
        cpDoc: wMenu.document,
        cpStore: {
          active: () => null,
          list: () => [],
          subscribe: () => {}
        },
        cpUI: { mount() {}, updateTheme() {}, open() {}, openModel() {} },
        cpScriptUrl: 'https://127.0.0.1/generated/patches/custom_provider.js',
        cpElement: (tag, cls, text) => {
          const el = wMenu.document.createElement(tag);
          if (cls) el.className = cls;
          if (text !== undefined) el.textContent = text;
          return el;
        }
      })
    );
    assert.equal(settingsDlg.querySelector('[data-agy-cp-injected="1"]'), null, 'Settings modal must never receive Custom Providers menu');
    assert.ok(modelPanel.querySelector('[data-agy-cp-injected="1"]'), 'Genuine model-selector-panel must still receive Custom Providers menu');
  }

  console.log('test android_settings & custom_provider: OK');
}

// Launch action contract (Quick Settings tiles: new_run / voice_run)
{
  const env = createMockDom();
  let newConvClicked = 0;
  let dictationStarted = 0;
  const newBtn = env.document.createElement('button');
  newBtn.setAttribute('data-testid', 'new-conversation-button');
  newBtn.click = () => { newConvClicked += 1; };
  env.document.body.appendChild(newBtn);

  const composer = env.document.createElement('textarea');
  composer.setAttribute('placeholder', 'Ask anything');
  env.document.body.appendChild(composer);

  env.windowObj.Android = {
    startVoiceDictation() { dictationStarted += 1; return true; },
    stopVoiceDictation() { return true; },
    isVoiceDictating() { return false; }
  };

  vm.runInNewContext(fs.readFileSync(path.join(GEN_DIR, 'patches', 'mobile_bridge.js'), 'utf8'), env.windowObj);
  assert.equal(typeof env.windowObj.__agLaunchAction, 'function', '__agLaunchAction must be exposed');
  assert.equal(typeof env.windowObj.__agMobileBridge.launchAction, 'function', '__agMobileBridge.launchAction must be exposed');

  const invalidRes = env.windowObj.__agLaunchAction('bogus');
  assert.equal(invalidRes.ok, false, 'invalid launch action must be rejected');
  assert.equal(newConvClicked, 0);

  const newRunRes = env.windowObj.__agLaunchAction('new_run');
  assert.equal(newRunRes.ok, true);
  assert.equal(newRunRes.action, 'new_run');
  assert.equal(newConvClicked, 1, 'new_run must click new conversation button');
  assert.equal(env.document.activeElement, composer, 'new_run must focus composer');
  assert.equal(dictationStarted, 0, 'new_run must not start voice dictation');

  const voiceRunRes = env.windowObj.__agLaunchAction('voice_run');
  assert.equal(voiceRunRes.ok, true);
  assert.equal(voiceRunRes.action, 'voice_run');
  assert.equal(newConvClicked, 2, 'voice_run must click new conversation button');
  assert.equal(dictationStarted, 1, 'voice_run must start native voice dictation');

  console.log('test launch_action: OK');
}
