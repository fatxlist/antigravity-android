/**
 * patches/mobile_bridge/controls.js - native Settings "Android Tools" section.
 *
 * Keeps the chat and Swarm screens 100% clean (zero floating pill overlay!).
 * Automatically injects a native-styled "Android Tools" card into Settings
 * (Appearance / Application) via MutationObserver, providing resilient access
 * to Desktop Mode, Extra-Keys Bar, Localhost Preview, PC Remote Control,
 * Voice Dictation / Voice Service, and Clipboard Image Paste independent of
 * upstream main.js internals.
 */
var settingsObserver = null;
var settingsScanTimer = 0;

function ensureBridgeStyles() {
  if (!doc || doc.getElementById('ag-mb-styles')) return;
  var style = doc.createElement('style');
  style.id = 'ag-mb-styles';
  style.textContent = [
    '#ag-mb-settings-section {',
    '  margin-top: 20px;',
    '  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;',
    '}',
    '.ag-mb-sec-heading {',
    '  font-size: 13px; font-weight: 600; opacity: 0.9; margin-bottom: 8px;',
    '}',
    '.ag-mb-card {',
    '  border-radius: 12px; overflow: hidden;',
    '  border: 1px solid rgba(148,163,184,0.22);',
    '  background: rgba(15,23,42,0.22);',
    '}',
    'html.light .ag-mb-card {',
    '  border-color: rgba(15,23,42,0.12); background: rgba(15,23,42,0.02);',
    '}',
    '.ag-mb-row {',
    '  display: flex; align-items: center; justify-content: space-between; gap: 12px;',
    '  padding: 12px 14px; border-top: 1px solid rgba(148,163,184,0.14);',
    '}',
    '.ag-mb-row:first-child { border-top: 0; }',
    '.ag-mb-row-col {',
    '  display: flex; flex-direction: column; gap: 6px;',
    '  padding: 12px 14px; border-top: 1px solid rgba(148,163,184,0.14);',
    '}',
    '.ag-mb-row-label { display: flex; flex-direction: column; gap: 2px; min-width: 0; }',
    '.ag-mb-row-title { font-weight: 600; font-size: 13px; }',
    '.ag-mb-row-sub { font-size: 12px; opacity: 0.7; }',
    '.ag-mb-toggle {',
    '  position: relative; width: 42px; height: 24px; flex: 0 0 auto; border: 0;',
    '  border-radius: 999px; background: rgba(148,163,184,0.38); cursor: pointer;',
    '  padding: 0; transition: background 0.16s ease;',
    '}',
    '.ag-mb-toggle[aria-checked="true"] { background: #38bdf8; }',
    'html.light .ag-mb-toggle[aria-checked="true"] { background: #0284c7; }',
    '.ag-mb-toggle::after {',
    '  content: ""; position: absolute; top: 3px; left: 3px; width: 18px; height: 18px;',
    '  border-radius: 50%; background: #ffffff; transition: transform 0.16s ease;',
    '}',
    '.ag-mb-toggle[aria-checked="true"]::after { transform: translateX(18px); }',
    '.ag-mb-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 2px; }',
    '.ag-mb-chip {',
    '  height: 30px; padding: 0 10px; border-radius: 8px; cursor: pointer;',
    '  border: 1px solid rgba(148,163,184,0.28); background: rgba(56,189,248,0.12);',
    '  color: inherit; font: 600 12px/1 monospace;',
    '}',
    '.ag-mb-custom { display: flex; gap: 6px; margin-top: 4px; }',
    '.ag-mb-input {',
    '  flex: 1; min-width: 0; height: 34px; padding: 0 10px; border-radius: 8px;',
    '  border: 1px solid rgba(148,163,184,0.3); background: rgba(148,163,184,0.08);',
    '  color: inherit; font: 12px/1 monospace;',
    '}',
    '.ag-mb-btn {',
    '  height: 34px; padding: 0 12px; border-radius: 8px; border: 0; cursor: pointer;',
    '  background: #38bdf8; color: #082f49; font-weight: 700; font-size: 12px;',
    '}',
    'html.light .ag-mb-btn { background: #0284c7; color: #ffffff; }',
    '.ag-mb-btn-secondary {',
    '  height: 34px; padding: 0 12px; border-radius: 8px; cursor: pointer;',
    '  border: 1px solid rgba(148,163,184,0.32); background: rgba(148,163,184,0.12);',
    '  color: inherit; font-weight: 600; font-size: 12px;',
    '}',
    '.ag-mb-btn[data-active="true"] { background: #ef4444; color: #ffffff; }',
    '.ag-mb-voice-row { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 2px; }',
    '.ag-mb-voice-status { font-size: 12px; opacity: 0.74; }',
    '#ag-mb-voice-level { width: 100%; height: 4px; border-radius: 999px; background: rgba(148,163,184,0.22); overflow: hidden; display: none; }',
    '#ag-mb-voice-level-fill { width: 0%; height: 100%; background: #38bdf8; transition: width 0.14s linear; }',
    '#ag-mb-voice-diag { font-size: 11px; color: #f87171; display: none; }',
    '#ag-mb-voice-interim { font-size: 12px; opacity: 0.85; font-style: italic; display: none; }',
    '#ag-mb-voice-interim.ag-mb-visible { display: block; }',
    '#ag-mb-drawer-share { width: 100%; display: none; }',
    '#ag-mb-drawer-share.ag-mb-visible { display: block; }',
    '#ag-mb-drawer {',
    '  position: fixed; left: 50%; top: 50%; transform: translate(-50%, -50%);',
    '  z-index: 2147483001; width: min(320px, calc(100vw - 24px));',
    '  max-height: calc(100dvh - 48px); overflow-y: auto; overscroll-behavior: contain;',
    '  border-radius: 14px; padding: 14px;',
    '  border: 1px solid rgba(148,163,184,0.28);',
    '  background: rgba(15,23,42,0.97); color: #f1f5f9;',
    '  box-shadow: 0 18px 42px rgba(0,0,0,0.48);',
    '  font: 13px/1.35 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;',
    '  display: none;',
    '}',
    '#ag-mb-drawer.ag-mb-open { display: block; }',
    'html.light #ag-mb-drawer {',
    '  background: rgba(255,255,255,0.98); color: #0f172a;',
    '  border-color: rgba(15,23,42,0.14); box-shadow: 0 18px 42px rgba(15,23,42,0.2);',
    '}',
    '.ag-mb-hdr { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }',
    '.ag-mb-title { font-size: 14px; font-weight: 700; }',
    '.ag-mb-close {',
    '  width: 28px; height: 28px; border: 0; border-radius: 8px; cursor: pointer;',
    '  background: transparent; color: inherit; font-size: 18px; line-height: 1;',
    '}',
    '#ag-mb-share-banner {',
    '  position: fixed; left: 10px; right: 10px; top: max(10px, var(--agy-safe-top, env(safe-area-inset-top, 0px)));',
    '  z-index: 2147483002; display: flex; align-items: center; gap: 8px;',
    '  padding: 8px 10px; border-radius: 12px;',
    '  border: 1px solid rgba(56,189,248,0.45); background: rgba(15,23,42,0.95); color: #f8fafc;',
    '  box-shadow: 0 8px 24px rgba(0,0,0,0.34);',
    '  font: 600 12px/1.3 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;',
    '}',
    'html.light #ag-mb-share-banner { background: rgba(255,255,255,0.98); color: #0f172a; border-color: rgba(2,132,199,0.4); }',
    '.ag-mb-share-action {',
    '  flex: 1; text-align: left; border: 0; background: transparent; color: inherit;',
    '  font: inherit; padding: 4px 2px; cursor: pointer;',
    '}',
    '.ag-mb-share-close {',
    '  width: 28px; height: 28px; flex: 0 0 auto; border: 0; border-radius: 8px;',
    '  background: rgba(148,163,184,0.18); color: inherit; font-size: 17px; cursor: pointer;',
    '}',
    '#ag-mb-toast {',
    '  position: fixed; left: 50%; bottom: calc(20px + var(--agy-safe-bottom, env(safe-area-inset-bottom, 0px))); transform: translateX(-50%);',
    '  z-index: 2147483003; padding: 8px 14px; border-radius: 999px;',
    '  background: rgba(15,23,42,0.92); color: #f8fafc; border: 1px solid rgba(148,163,184,0.28);',
    '  font: 600 12px/1.2 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;',
    '  box-shadow: 0 6px 20px rgba(0,0,0,0.3); pointer-events: none; max-width: calc(100vw - 32px);',
    '  text-align: center;',
    '}',
    'html.light #ag-mb-toast { background: rgba(15,23,42,0.88); color: #ffffff; }',
    '#ag-mb-path-card {',
    '  position: fixed; left: 50%; bottom: calc(18px + var(--agy-safe-bottom, env(safe-area-inset-bottom, 0px))); transform: translateX(-50%);',
    '  z-index: 2147483002; width: min(360px, calc(100vw - 24px)); border-radius: 14px; padding: 12px 14px;',
    '  border: 1px solid rgba(148,163,184,0.28); background: rgba(15,23,42,0.97); color: #f1f5f9;',
    '  box-shadow: 0 16px 38px rgba(0,0,0,0.46);',
    '  font: 13px/1.35 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;',
    '}',
    'html.light #ag-mb-path-card { background: rgba(255,255,255,0.98); color: #0f172a; border-color: rgba(15,23,42,0.14); }',
    '.ag-mb-path-text { font: 11px/1.35 monospace; opacity: 0.78; word-break: break-all; margin-bottom: 10px; }',
    '.ag-mb-composer-expanded { max-height: 55dvh !important; min-height: 180px !important; overflow-y: auto !important; }',
    '#ag-mb-composer-expand-btn { position: relative; display: inline-flex; align-items: center; justify-content: center; width: 26px; height: 26px; border-radius: 6px; border: 1px solid rgba(148,163,184,0.28); background: rgba(148,163,184,0.12); color: inherit; font-size: 13px; cursor: pointer; flex-shrink: 0; }',
    '#ag-mb-composer-expand-btn::after { content: ""; position: absolute; inset: -9px; }',
    '.ag-mb-select { height: 32px; padding: 0 8px; border-radius: 8px; border: 1px solid rgba(148,163,184,0.3); background: rgba(148,163,184,0.08); color: inherit; font: 600 12px/1 inherit; }'
  ].join('\n');
  (doc.head || doc.documentElement).appendChild(style);
}

function showBridgeToast(message) {
  if (!doc || !doc.body || !message) return;
  ensureBridgeStyles();
  var toast = doc.getElementById('ag-mb-toast');
  if (!toast) {
    toast = doc.createElement('div');
    toast.id = 'ag-mb-toast';
    toast.setAttribute('data-ag-mobile-bridge', 'true');
    toast.setAttribute('role', 'status');
    doc.body.appendChild(toast);
  }
  toast.textContent = String(message);
  toast.style.display = 'block';
  if (state.toastTimer) clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(function () {
    if (toast) toast.style.display = 'none';
    state.toastTimer = 0;
  }, 2400);
}

function syncDrawerState() {
  if (!doc) return;
  var desktopBtn = doc.getElementById('ag-mb-toggle-desktop');
  if (desktopBtn) {
    desktopBtn.setAttribute('aria-checked', getDesktopModeState() ? 'true' : 'false');
  }
  var extraBtn = doc.getElementById('ag-mb-toggle-extrakeys');
  if (extraBtn) {
    extraBtn.setAttribute('aria-checked', getExtraKeysState() ? 'true' : 'false');
  }
  var enterNewlineBtn = doc.getElementById('ag-mb-toggle-enter-newline');
  if (enterNewlineBtn) {
    enterNewlineBtn.setAttribute('aria-checked', getEnterNewlineDesktopState() ? 'true' : 'false');
  }
  var swarmChipBtn = doc.getElementById('ag-mb-toggle-swarm-chip');
  if (swarmChipBtn) {
    var chipOn = !(global.__agSwarmPaneChip && typeof global.__agSwarmPaneChip.isEnabled === 'function' && !global.__agSwarmPaneChip.isEnabled());
    swarmChipBtn.setAttribute('aria-checked', chipOn ? 'true' : 'false');
  }
  var sidecarsBtn = doc.getElementById('ag-mb-toggle-sidecars');
  if (sidecarsBtn && typeof getSidecarsEnabledState === 'function') {
    sidecarsBtn.setAttribute('aria-checked', getSidecarsEnabledState() ? 'true' : 'false');
  }
  var oledBtn = doc.getElementById('ag-mb-toggle-oled-black');
  if (oledBtn && typeof getOledBlackState === 'function') {
    oledBtn.setAttribute('aria-checked', getOledBlackState() ? 'true' : 'false');
  }
  var m3Btn = doc.getElementById('ag-mb-toggle-m3-expressive');
  if (m3Btn && typeof getM3ExpressiveState === 'function') {
    m3Btn.setAttribute('aria-checked', getM3ExpressiveState() ? 'true' : 'false');
  }
  var m3DynBtn = doc.getElementById('ag-mb-toggle-m3-dynamic-color');
  if (m3DynBtn && typeof getM3DynamicColorState === 'function') {
    m3DynBtn.setAttribute('aria-checked', getM3DynamicColorState() ? 'true' : 'false');
  }
  var reduceAnimBtn = doc.getElementById('ag-mb-toggle-reduce-anim');
  if (reduceAnimBtn && typeof getReduceAnimationsState === 'function') {
    reduceAnimBtn.setAttribute('aria-checked', getReduceAnimationsState() ? 'true' : 'false');
  }
  var langSelect = doc.getElementById('ag-mb-select-lang');
  if (langSelect && global.__agI18n && typeof global.__agI18n.getLocale === 'function') {
    langSelect.value = global.__agI18n.getLocale();
  }
  var idleStopSelect = doc.getElementById('ag-mb-select-idle-stop');
  if (idleStopSelect && typeof getCoreIdleStopTimeoutMs === 'function') {
    idleStopSelect.value = String(getCoreIdleStopTimeoutMs());
  }
  var uiReclaimSelect = doc.getElementById('ag-mb-select-ui-reclaim');
  if (uiReclaimSelect && typeof getUiReclaimTimeoutMs === 'function') {
    uiReclaimSelect.value = String(getUiReclaimTimeoutMs());
  }
  var shareBtn = doc.getElementById('ag-mb-drawer-share');
  if (shareBtn) {
    if (state.pendingShare && state.pendingShare.formatted) {
      shareBtn.classList.add('ag-mb-visible');
    } else {
      shareBtn.classList.remove('ag-mb-visible');
    }
  }
  var dictateBtn = doc.getElementById('ag-mb-voice-dictate');
  if (dictateBtn) {
    dictateBtn.setAttribute('data-active', state.dictating ? 'true' : 'false');
    dictateBtn.textContent = state.dictating ? 'Stop Dictation' : '\ud83c\udfa4 Voice Dictation';
  }
  var interimEl = doc.getElementById('ag-mb-voice-interim');
  if (interimEl) {
    if (state.voiceInterim) {
      interimEl.textContent = '\u201c' + state.voiceInterim + '\u201d';
      interimEl.classList.add('ag-mb-visible');
    } else {
      interimEl.textContent = '';
      interimEl.classList.remove('ag-mb-visible');
    }
  }
  var voiceStatus = doc.getElementById('ag-mb-voice-status');
  var voiceActive = state.voiceServiceActive;
  if (voiceStatus) {
    if (voiceActive) {
      voiceStatus.textContent = 'Voice service: ' + (state.voiceServiceMuted ? 'Active (Muted)' : 'Active');
    } else if (state.voiceWsState === 'connecting') {
      voiceStatus.textContent = 'Voice service: Connecting\u2026';
    } else if (state.voiceWsState === 'error') {
      voiceStatus.textContent = 'Voice service: Error';
    } else {
      voiceStatus.textContent = 'Voice service: Idle';
    }
  }
  var levelWrap = doc.getElementById('ag-mb-voice-level');
  var levelFill = doc.getElementById('ag-mb-voice-level-fill');
  if (levelWrap && levelFill) {
    levelWrap.style.display = (voiceActive || state.voiceMicLevel > 0) ? 'block' : 'none';
    levelFill.style.width = Math.max(0, Math.min(100, state.voiceMicLevel || 0)) + '%';
  }
  var voiceDiag = doc.getElementById('ag-mb-voice-diag');
  if (voiceDiag) {
    if (state.voiceLastError) {
      voiceDiag.textContent = state.voiceLastError;
      voiceDiag.style.display = 'block';
    } else {
      voiceDiag.textContent = '';
      voiceDiag.style.display = 'none';
    }
  }
  var muteBtn = doc.getElementById('ag-mb-voice-mute');
  if (muteBtn) {
    muteBtn.style.display = voiceActive ? 'inline-block' : 'none';
    muteBtn.textContent = state.voiceServiceMuted ? 'Unmute' : 'Mute';
  }
  var stopSvcBtn = doc.getElementById('ag-mb-voice-stop');
  if (stopSvcBtn) {
    stopSvcBtn.style.display = voiceActive ? 'inline-block' : 'none';
  }
}

function createToggleRow(id, title, subtitle, onToggle) {
  var row = doc.createElement('div');
  row.className = 'ag-mb-row';

  var textCol = doc.createElement('div');
  textCol.className = 'ag-mb-row-label';
  var t = doc.createElement('span');
  t.className = 'ag-mb-row-title';
  t.textContent = title;
  var s = doc.createElement('span');
  s.className = 'ag-mb-row-sub';
  s.textContent = subtitle;
  textCol.appendChild(t);
  textCol.appendChild(s);

  var btn = doc.createElement('button');
  btn.id = id;
  btn.type = 'button';
  btn.className = 'ag-mb-toggle';
  btn.setAttribute('role', 'switch');
  btn.setAttribute('aria-label', title);
  btn.setAttribute('aria-checked', 'false');
  btn.addEventListener('click', function (ev) {
    ev.preventDefault();
    ev.stopPropagation();
    var next = btn.getAttribute('aria-checked') !== 'true';
    onToggle(next);
    syncDrawerState();
  });

  row.appendChild(textCol);
  row.appendChild(btn);
  return row;
}

function buildAndroidToolsCard(onActionDone) {
  var card = doc.createElement('div');
  card.className = 'agy-card bg-transparent rounded-xl border border-border overflow-hidden divide-y divide-border ag-mb-card';

  card.appendChild(createToggleRow(
    'ag-mb-toggle-desktop',
    'Desktop Mode',
    'Use desktop viewport and user agent',
    function (next) {
      setDesktopModeState(next);
      showBridgeToast(next ? 'Desktop Mode enabled' : 'Desktop Mode disabled');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-extrakeys',
    'Extra-Keys Bar',
    'ESC, TAB, CTRL, arrows & symbols above keyboard',
    function (next) {
      setExtraKeysState(next);
      showBridgeToast(next ? 'Extra-Keys Bar shown' : 'Extra-Keys Bar hidden');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-enter-newline',
    'Enter = Newline (Desktop)',
    'Use Enter for line break in Desktop Mode',
    function (next) {
      setEnterNewlineDesktopState(next);
      showBridgeToast(next ? 'Enter inserts newline in Desktop Mode' : 'Enter submits in Desktop Mode');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-swarm-chip',
    'Swarm Quick Chip',
    'Show Swarm shortcut in chat toolbar',
    function (next) {
      if (global.__agSwarmPaneChip && typeof global.__agSwarmPaneChip.setEnabled === 'function') {
        global.__agSwarmPaneChip.setEnabled(next);
      } else {
        writeStorage('ag_swarm_chip_enabled', next ? 'true' : 'false');
      }
      showBridgeToast(next ? 'Swarm Quick Chip shown' : 'Swarm Quick Chip hidden');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-sidecars',
    'Swarm Board Sidecar',
    'Run background Node.js server for Swarm UI (restart core to apply)',
    function (next) {
      var saved = setSidecarsEnabledState(next);
      showBridgeToast(saved
        ? 'Swarm Board Sidecar enabled (restart core to apply)'
        : 'Swarm Board Sidecar disabled (restart core to apply)');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-oled-black',
    'AMOLED Pure Black',
    'Use pure #000000 dark background to save OLED battery',
    function (next) {
      var saved = setOledBlackState(next);
      showBridgeToast(saved ? 'AMOLED Pure Black enabled' : 'AMOLED Pure Black disabled');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-m3-expressive',
    'Material 3 Expressive',
    'Tonal surfaces, expressive shapes & tactile motion',
    function (next) {
      var saved = setM3ExpressiveState(next);
      showBridgeToast(saved ? 'Material 3 Expressive enabled' : 'Material 3 Expressive disabled');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-m3-dynamic-color',
    'Dynamic Color (Material You)',
    'Adapt palette to Android 12+ wallpaper colors',
    function (next) {
      var saved = setM3DynamicColorState(next);
      showBridgeToast(saved ? 'Dynamic Color enabled' : 'Dynamic Color disabled');
    }
  ));

  card.appendChild(createToggleRow(
    'ag-mb-toggle-reduce-anim',
    'Reduce Animations',
    'Disable shimmer, pulse, and spinner animations to save battery',
    function (next) {
      var saved = setReduceAnimationsState(next);
      showBridgeToast(saved ? 'Animations reduced' : 'Animations enabled');
    }
  ));

  var langRow = doc.createElement('div');
  langRow.className = 'ag-mb-row';
  var langText = doc.createElement('div');
  langText.className = 'ag-mb-row-label';
  var langTitle = doc.createElement('span');
  langTitle.className = 'ag-mb-row-title';
  langTitle.textContent = 'UI Language';
  var langSub = doc.createElement('span');
  langSub.className = 'ag-mb-row-sub';
  langSub.textContent = 'Interface chrome language (EN / RU / ZH)';
  langText.appendChild(langTitle);
  langText.appendChild(langSub);
  var langSelect = doc.createElement('select');
  langSelect.id = 'ag-mb-select-lang';
  langSelect.className = 'ag-mb-select';
  langSelect.setAttribute('aria-label', 'UI Language');
  [['en', 'English'], ['ru', 'Русский'], ['zh', '中文']].forEach(function (pair) {
    var opt = doc.createElement('option');
    opt.value = pair[0];
    opt.textContent = pair[1];
    langSelect.appendChild(opt);
  });
  if (global.__agI18n && typeof global.__agI18n.getLocale === 'function') {
    langSelect.value = global.__agI18n.getLocale();
  }
  langSelect.addEventListener('change', function () {
    var nextLoc = langSelect.value;
    try {
      if (global.localStorage) global.localStorage.setItem('ag_ui_locale', nextLoc);
    } catch (_) {}
    if (global.__agI18n && typeof global.__agI18n.setLocale === 'function') {
      global.__agI18n.setLocale(nextLoc);
    } else if (global.__agLazy && typeof global.__agLazy.load === 'function') {
      global.__agLazy.load('patches/i18n.js').then(function () {
        if (global.__agI18n && typeof global.__agI18n.setLocale === 'function') {
          global.__agI18n.setLocale(nextLoc);
        }
      }, function () {});
    }
  });
  langRow.appendChild(langText);
  langRow.appendChild(langSelect);
  card.appendChild(langRow);

  var idleRow = doc.createElement('div');
  idleRow.className = 'ag-mb-row';
  var idleText = doc.createElement('div');
  idleText.className = 'ag-mb-row-label';
  var idleTitle = doc.createElement('span');
  idleTitle.className = 'ag-mb-row-title';
  idleTitle.textContent = 'Auto-stop Idle Service';
  var idleSub = doc.createElement('span');
  idleSub.className = 'ag-mb-row-sub';
  idleSub.textContent = 'Stop background core when fully idle';
  idleText.appendChild(idleTitle);
  idleText.appendChild(idleSub);
  var idleSelect = doc.createElement('select');
  idleSelect.id = 'ag-mb-select-idle-stop';
  idleSelect.className = 'ag-mb-select';
  idleSelect.setAttribute('aria-label', 'Auto-stop Idle Service');
  var idleOptions = [
    ['0', 'Off'],
    ['120000', '2 min'],
    ['300000', '5 min'],
    ['900000', '15 min'],
    ['1800000', '30 min']
  ];
  idleOptions.forEach(function (pair) {
    var opt = doc.createElement('option');
    opt.value = pair[0];
    opt.textContent = pair[1];
    idleSelect.appendChild(opt);
  });
  idleSelect.value = String(getCoreIdleStopTimeoutMs());
  idleSelect.addEventListener('change', function () {
    var ms = Number(idleSelect.value);
    var saved = setCoreIdleStopTimeoutMs(ms);
    idleSelect.value = String(saved);
    if (saved <= 0) {
      showBridgeToast('Auto-stop disabled');
    } else {
      var selectedOpt = idleSelect.options && idleSelect.selectedIndex >= 0
        ? idleSelect.options[idleSelect.selectedIndex]
        : null;
      var label = selectedOpt ? selectedOpt.textContent : (Math.round(saved / 60000) + ' min');
      showBridgeToast('Auto-stop after ' + label + ' idle');
    }
  });
  idleRow.appendChild(idleText);
  idleRow.appendChild(idleSelect);
  card.appendChild(idleRow);

  // Background UI Reclaim
  var uiReclaimRow = doc.createElement('div');
  uiReclaimRow.className = 'ag-mb-row';
  var uiReclaimText = doc.createElement('div');
  uiReclaimText.className = 'ag-mb-row-label';
  var uiReclaimTitle = doc.createElement('span');
  uiReclaimTitle.className = 'ag-mb-row-title';
  uiReclaimTitle.textContent = 'Background UI Reclaim';
  var uiReclaimSub = doc.createElement('span');
  uiReclaimSub.className = 'ag-mb-row-sub';
  uiReclaimSub.textContent = 'Unload WebView in background (:core stays alive)';
  uiReclaimText.appendChild(uiReclaimTitle);
  uiReclaimText.appendChild(uiReclaimSub);
  var uiReclaimSelect = doc.createElement('select');
  uiReclaimSelect.id = 'ag-mb-select-ui-reclaim';
  uiReclaimSelect.className = 'ag-mb-select';
  uiReclaimSelect.setAttribute('aria-label', 'Background UI Reclaim Timeout');
  [
    ['0', 'Off'],
    ['60000', '1 min'],
    ['180000', '3 min'],
    ['300000', '5 min'],
    ['900000', '15 min']
  ].forEach(function (pair) {
    var opt = doc.createElement('option');
    opt.value = pair[0];
    opt.textContent = pair[1];
    uiReclaimSelect.appendChild(opt);
  });
  uiReclaimSelect.value = String(getUiReclaimTimeoutMs());
  uiReclaimSelect.addEventListener('change', function () {
    var ms = Number(uiReclaimSelect.value);
    var saved = setUiReclaimTimeoutMs(ms);
    uiReclaimSelect.value = String(saved);
    if (saved <= 0) {
      showBridgeToast('Background UI reclaim disabled');
    } else {
      var selectedOpt = uiReclaimSelect.options && uiReclaimSelect.selectedIndex >= 0
        ? uiReclaimSelect.options[uiReclaimSelect.selectedIndex]
        : null;
      var label = selectedOpt ? selectedOpt.textContent : (Math.round(saved / 60000) + ' min');
      showBridgeToast('Background UI reclaim after ' + label);
    }
  });
  uiReclaimRow.appendChild(uiReclaimText);
  uiReclaimRow.appendChild(uiReclaimSelect);
  card.appendChild(uiReclaimRow);

  // Localhost Preview
  var previewRow = doc.createElement('div');
  previewRow.className = 'ag-mb-row-col';
  var previewLabel = doc.createElement('div');
  previewLabel.className = 'ag-mb-row-title';
  previewLabel.textContent = 'Localhost Preview';
  var previewSub = doc.createElement('div');
  previewSub.className = 'ag-mb-row-sub';
  previewSub.textContent = 'Open isolated preview for local dev servers';
  previewRow.appendChild(previewLabel);
  previewRow.appendChild(previewSub);

  var chips = doc.createElement('div');
  chips.className = 'ag-mb-chips';
  for (var i = 0; i < PREVIEW_PRESETS.length; i++) {
    var port = PREVIEW_PRESETS[i];
    var chip = doc.createElement('button');
    chip.type = 'button';
    chip.className = 'ag-mb-chip';
    chip.textContent = ':' + port;
    chip.setAttribute('data-port', String(port));
    chip.addEventListener('click', function (ev) {
      var p = ev.currentTarget.getAttribute('data-port');
      writeStorage(STORAGE_KEYS.previewPort, p);
      var res = triggerLocalPreview('http://localhost:' + p);
      if (res.ok) {
        if (onActionDone) onActionDone();
      } else {
        showBridgeToast('Preview bridge unavailable');
      }
    });
    chips.appendChild(chip);
  }
  previewRow.appendChild(chips);

  var customRow = doc.createElement('div');
  customRow.className = 'ag-mb-custom';
  var portInput = doc.createElement('input');
  portInput.id = 'ag-mb-preview-input';
  portInput.className = 'ag-mb-input';
  portInput.type = 'text';
  portInput.placeholder = 'port or localhost:3000';
  portInput.value = readStorage(STORAGE_KEYS.previewPort) || '3000';

  var openBtn = doc.createElement('button');
  openBtn.type = 'button';
  openBtn.className = 'ag-mb-btn';
  openBtn.textContent = 'Open';
  openBtn.addEventListener('click', function () {
    var raw = (portInput.value || '').trim();
    var res = triggerLocalPreview(raw);
    if (res.ok) {
      writeStorage(STORAGE_KEYS.previewPort, raw);
      if (onActionDone) onActionDone();
    } else if (res.reason === 'invalid_url') {
      showBridgeToast('Enter a localhost port or URL');
    } else {
      showBridgeToast('Preview bridge unavailable');
    }
  });
  customRow.appendChild(portInput);
  customRow.appendChild(openBtn);
  previewRow.appendChild(customRow);
  card.appendChild(previewRow);

  // PC Remote Control
  var remoteRow = doc.createElement('div');
  remoteRow.className = 'ag-mb-row';
  var remoteText = doc.createElement('div');
  remoteText.className = 'ag-mb-row-label';
  var remoteTitle = doc.createElement('span');
  remoteTitle.className = 'ag-mb-row-title';
  remoteTitle.textContent = 'PC Remote Control';
  var remoteSub = doc.createElement('span');
  remoteSub.className = 'ag-mb-row-sub';
  remoteSub.textContent = 'Open antigravity.google.com dashboard';
  remoteText.appendChild(remoteTitle);
  remoteText.appendChild(remoteSub);

  var remoteBtn = doc.createElement('button');
  remoteBtn.id = 'ag-mb-remote-portal';
  remoteBtn.type = 'button';
  remoteBtn.className = 'ag-mb-btn';
  remoteBtn.textContent = 'Open';
  remoteBtn.addEventListener('click', function () {
    var res = triggerRemotePortal();
    if (res.ok) {
      if (onActionDone) onActionDone();
    } else {
      showBridgeToast('Remote Control bridge unavailable');
    }
  });
  remoteRow.appendChild(remoteText);
  remoteRow.appendChild(remoteBtn);
  card.appendChild(remoteRow);

  // Voice Dictation & Voice Service
  var voiceRowWrap = doc.createElement('div');
  voiceRowWrap.className = 'ag-mb-row-col';
  var voiceTitle = doc.createElement('div');
  voiceTitle.className = 'ag-mb-row-title';
  voiceTitle.textContent = 'Android Voice';
  var voiceBtns = doc.createElement('div');
  voiceBtns.className = 'ag-mb-voice-row';

  var dictateBtn = doc.createElement('button');
  dictateBtn.id = 'ag-mb-voice-dictate';
  dictateBtn.type = 'button';
  dictateBtn.className = 'ag-mb-btn';
  dictateBtn.textContent = '\ud83c\udfa4 Voice Dictation';
  dictateBtn.addEventListener('click', function () {
    if (state.dictating) {
      stopNativeVoiceDictation();
    } else {
      var res = startNativeVoiceDictation();
      if (!res.ok) {
        showBridgeToast('Voice dictation unavailable');
      }
    }
  });

  var muteBtn = doc.createElement('button');
  muteBtn.id = 'ag-mb-voice-mute';
  muteBtn.type = 'button';
  muteBtn.className = 'ag-mb-btn-secondary';
  muteBtn.style.display = 'none';
  muteBtn.textContent = 'Mute';
  muteBtn.addEventListener('click', function () {
    setNativeVoiceMuted(!state.voiceServiceMuted);
  });

  var stopSvcBtn = doc.createElement('button');
  stopSvcBtn.id = 'ag-mb-voice-stop';
  stopSvcBtn.type = 'button';
  stopSvcBtn.className = 'ag-mb-btn-secondary';
  stopSvcBtn.style.display = 'none';
  stopSvcBtn.textContent = 'Stop';
  stopSvcBtn.addEventListener('click', function () {
    stopNativeVoiceService();
    onVoiceServiceStateChanged({ active: false, muted: false });
  });

  var interimEl = doc.createElement('div');
  interimEl.id = 'ag-mb-voice-interim';

  var voiceStatus = doc.createElement('div');
  voiceStatus.id = 'ag-mb-voice-status';
  voiceStatus.className = 'ag-mb-voice-status';
  voiceStatus.textContent = 'Voice service: Idle';

  var levelWrap = doc.createElement('div');
  levelWrap.id = 'ag-mb-voice-level';
  var levelFill = doc.createElement('div');
  levelFill.id = 'ag-mb-voice-level-fill';
  levelWrap.appendChild(levelFill);

  var voiceDiag = doc.createElement('div');
  voiceDiag.id = 'ag-mb-voice-diag';

  voiceBtns.appendChild(dictateBtn);
  voiceBtns.appendChild(muteBtn);
  voiceBtns.appendChild(stopSvcBtn);
  voiceRowWrap.appendChild(voiceTitle);
  voiceRowWrap.appendChild(voiceBtns);
  voiceRowWrap.appendChild(interimEl);
  voiceRowWrap.appendChild(voiceStatus);
  voiceRowWrap.appendChild(levelWrap);
  voiceRowWrap.appendChild(voiceDiag);
  card.appendChild(voiceRowWrap);

  // Clipboard Image Paste
  var clipRow = doc.createElement('div');
  clipRow.className = 'ag-mb-row';
  var clipText = doc.createElement('div');
  clipText.className = 'ag-mb-row-label';
  var clipTitle = doc.createElement('span');
  clipTitle.className = 'ag-mb-row-title';
  clipTitle.textContent = 'Clipboard Image';
  var clipSub = doc.createElement('span');
  clipSub.className = 'ag-mb-row-sub';
  clipSub.textContent = 'Attach screenshot from Android clipboard';
  clipText.appendChild(clipTitle);
  clipText.appendChild(clipSub);

  var pasteImgBtn = doc.createElement('button');
  pasteImgBtn.id = 'ag-mb-paste-image';
  pasteImgBtn.type = 'button';
  pasteImgBtn.className = 'ag-mb-btn-secondary';
  pasteImgBtn.textContent = 'Paste Image';
  pasteImgBtn.addEventListener('click', function () {
    if (onActionDone) onActionDone();
    pasteImageFromNativeClipboard();
  });
  clipRow.appendChild(clipText);
  clipRow.appendChild(pasteImgBtn);
  card.appendChild(clipRow);

  // Buffered Share Sheet action (only visible when buffered)
  var shareWrap = doc.createElement('div');
  shareWrap.className = 'ag-mb-row-col';
  shareWrap.style.paddingTop = '0';
  shareWrap.style.paddingBottom = '0';
  shareWrap.style.borderTop = '0';
  var pasteBtn = doc.createElement('button');
  pasteBtn.id = 'ag-mb-drawer-share';
  pasteBtn.type = 'button';
  pasteBtn.className = 'ag-mb-btn';
  pasteBtn.style.margin = '10px 0';
  pasteBtn.textContent = 'Paste Shared Content into Chat';
  pasteBtn.addEventListener('click', function () {
    if (onActionDone) onActionDone();
    applyBufferedShare();
  });
  shareWrap.appendChild(pasteBtn);
  card.appendChild(shareWrap);

  if (typeof buildBackupSyncRows === 'function') {
    buildBackupSyncRows(card);
  }

  return card;
}

function findSettingsInjectionHost() {
  if (!doc) return null;
  var cards = [];
  try {
    cards = doc.querySelectorAll('.agy-card');
  } catch (_) {
    return null;
  }
  if (!cards || cards.length === 0) return null;

  var preferredHost = null;
  for (var i = 0; i < cards.length; i++) {
    var card = cards[i];
    if (!card || isOwnBridgeElement(card)) continue;
    var section = card.parentNode;
    var screen = section && section.parentNode ? section.parentNode : null;
    if (!screen || screen === doc.body || screen === doc.documentElement) continue;

    var cardTxt = (card.textContent || '').slice(0, 400);
    var secHead = (section && section.firstElementChild && section.firstElementChild.textContent)
      ? section.firstElementChild.textContent.slice(0, 200)
      : '';
    var txt = cardTxt + ' ' + secHead;
    if (!/\b(Appearance|Application)\b/.test(txt) || !/\b(Theme|Contrast|Font|General|Remote Control|Updates|Desktop Mode)\b/.test(txt)) {
      txt = cardTxt + ' ' + ((section && section.textContent || '') + ' ' + (screen.textContent || '')).slice(0, 800);
    }
    if (/\b(Appearance|Application)\b/.test(txt) && /\b(Theme|Contrast|Font|General|Remote Control|Updates|Desktop Mode)\b/.test(txt)) {
      preferredHost = screen;
      break;
    }
  }
  return preferredHost;
}

var STREAMING_LEAF_TAGS = {
  SPAN: true, P: true, CODE: true, PRE: true, LI: true, UL: true, OL: true,
  A: true, BR: true, STRONG: true, EM: true, B: true, I: true,
  SVG: true, PATH: true, G: true, CIRCLE: true, RECT: true, LINE: true,
  TR: true, TD: true, TH: true, THEAD: true, TBODY: true, HR: true, IMG: true,
  H1: true, H2: true, H3: true, H4: true, H5: true, H6: true, BLOCKQUOTE: true
};

function shouldScanMutationsForSettings(mutations) {
  if (!Array.isArray(mutations) || mutations.length === 0) {
    return true;
  }
  for (var i = 0; i < mutations.length; i++) {
    var m = mutations[i];
    var added = m && m.addedNodes;
    if (!added || !added.length) continue;
    for (var j = 0; j < added.length; j++) {
      var node = added[j];
      if (!node || node.nodeType !== 1) continue;
      if (isOwnBridgeElement(node)) continue;
      var cls = typeof node.className === 'string' ? node.className : '';
      if (cls.indexOf('agy-card') !== -1 || cls.indexOf('settings') !== -1) {
        return true;
      }
      var tag = node.tagName ? String(node.tagName).toUpperCase() : '';
      if (STREAMING_LEAF_TAGS[tag]) continue;
      if (typeof node.querySelector === 'function' && node.querySelector('.agy-card')) {
        return true;
      }
    }
  }
  return false;
}

function tryInjectSettingsSection() {
  if (!doc || !doc.body) return false;
  if (global.__AG_ANDROID_SETTINGS_TAB__ || doc.getElementById('agy-settings-nav-btn')) {
    return false;
  }
  var existing = doc.getElementById('ag-mb-settings-section');
  if (existing && existing.isConnected) {
    syncDrawerState();
    return true;
  }

  var host = findSettingsInjectionHost();
  if (!host) return false;

  // Close programmatic modal if open so element IDs stay unique.
  setDrawerOpen(false);
  var modal = doc.getElementById('ag-mb-drawer');
  if (modal && modal.parentNode) {
    modal.parentNode.removeChild(modal);
  }

  ensureBridgeStyles();
  var section = doc.createElement('div');
  section.id = 'ag-mb-settings-section';
  section.className = 'space-y-2';
  section.setAttribute('data-ag-mobile-bridge', 'true');

  var heading = doc.createElement('div');
  heading.className = 'ag-mb-sec-heading text-sm font-medium text-foreground';
  heading.textContent = 'Android Tools';

  section.appendChild(heading);
  section.appendChild(buildAndroidToolsCard(null));
  host.appendChild(section);
  syncDrawerState();
  return true;
}

function scheduleSettingsScan(mutations) {
  if (typeof handleDesktopMutationErgonomics === 'function') {
    handleDesktopMutationErgonomics(mutations);
  }
  if (!doc) return;
  if (global.__AG_ANDROID_SETTINGS_TAB__ || doc.getElementById('agy-settings-nav-btn')) {
    var dupSec = doc.getElementById('ag-mb-settings-section');
    if (dupSec && dupSec.parentNode) dupSec.parentNode.removeChild(dupSec);
    if (typeof settingsObserver === 'function') {
      try { settingsObserver(); } catch (_) {}
      settingsObserver = null;
    } else if (settingsObserver && typeof settingsObserver.disconnect === 'function') {
      try { settingsObserver.disconnect(); } catch (_) {}
      settingsObserver = null;
    }
    return;
  }
  var existing = doc.getElementById('ag-mb-settings-section');
  if (existing && existing.isConnected) return;
  if (!shouldScanMutationsForSettings(mutations)) return;
  if (settingsScanTimer) return;
  settingsScanTimer = setTimeout(function () {
    settingsScanTimer = 0;
    tryInjectSettingsSection();
    if (typeof ensureComposerExpandButton === 'function') {
      ensureComposerExpandButton();
    }
  }, 200);
}

function setDrawerOpen(open) {
  state.drawerOpen = !!open;
  if (!doc || !doc.body) return;

  var drawer = doc.getElementById('ag-mb-drawer');
  if (!state.drawerOpen) {
    if (drawer) drawer.classList.remove('ag-mb-open');
    return;
  }

  // If Settings section is currently mounted, remove it temporarily only if programmatic drawer opens;
  // usually openDrawer() is only called programmatically when Settings is closed.
  var existingSec = doc.getElementById('ag-mb-settings-section');
  if (existingSec && existingSec.parentNode) {
    existingSec.parentNode.removeChild(existingSec);
  }

  ensureBridgeStyles();
  if (!drawer) {
    drawer = doc.createElement('div');
    drawer.id = 'ag-mb-drawer';
    drawer.setAttribute('data-ag-mobile-bridge', 'true');
    drawer.setAttribute('role', 'dialog');
    drawer.setAttribute('aria-label', 'Android Tools');

    var header = doc.createElement('div');
    header.className = 'ag-mb-hdr';
    var title = doc.createElement('span');
    title.className = 'ag-mb-title';
    title.textContent = 'Android Tools';
    var closeBtn = doc.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'ag-mb-close';
    closeBtn.setAttribute('aria-label', 'Close Android Tools');
    closeBtn.textContent = '\u00d7';
    closeBtn.addEventListener('click', function () { setDrawerOpen(false); });
    header.appendChild(title);
    header.appendChild(closeBtn);
    drawer.appendChild(header);
    drawer.appendChild(buildAndroidToolsCard(function () { setDrawerOpen(false); }));
    doc.body.appendChild(drawer);
  }
  syncDrawerState();
  drawer.classList.add('ag-mb-open');
}

function mountQuickControls() {
  if (state.uiMounted || !doc || !doc.body) return;
  state.uiMounted = true;
  ensureBridgeStyles();

  // No floating pill on the chat/Swarm canvas!
  // Watch for Settings (Appearance / Application) to inject the native Android Tools card.
  tryInjectSettingsSection();
  if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
    settingsObserver = global.__AG_DOM_HUB__.subscribe(scheduleSettingsScan, { structuralOnly: true, outsideChatOnly: true });
  } else if (typeof global.MutationObserver === 'function') {
    var root = doc.getElementById('root') || doc.body;
    if (root) {
      try {
        settingsObserver = new global.MutationObserver(scheduleSettingsScan);
        settingsObserver.observe(root, { childList: true, subtree: true });
      } catch (_) {}
    }
  }

  // Close programmatic modal when tapping outside.
  doc.addEventListener('pointerdown', function (ev) {
    if (!state.drawerOpen) return;
    var target = ev.target;
    if (target && isOwnBridgeElement(target)) return;
    setDrawerOpen(false);
  }, true);

  if (state.pendingShare && state.pendingShare.formatted) {
    showShareBanner();
  }
}
