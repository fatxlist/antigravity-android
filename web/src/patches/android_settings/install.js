/**
 * patches/android_settings/install.js - Dedicated "Android" tab in Settings.
 * Lazy-loaded via window.__agLazy when Settings opens. Unifies Android controls,
 * Compact Chat Layout toggle, Chat Transfer / Termux Sync, Extended MCP
 * shortcuts, and Custom AI Provider launcher.
 */
'use strict';

var global = typeof window !== 'undefined' ? window : this;
var doc = global.document;

global.__AG_ANDROID_SETTINGS_TAB__ = true;

function getToken() {
  return String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
}

function getAndroidBridge() {
  return global.Android || global.AndroidBridge || null;
}

function isDarkTheme() {
  try {
    if (doc && doc.documentElement && doc.documentElement.classList) {
      if (doc.documentElement.classList.contains('light')) return false;
      if (doc.documentElement.classList.contains('dark')) return true;
    }
    var bg = global.getComputedStyle && doc && doc.documentElement
      ? global.getComputedStyle(doc.documentElement).backgroundColor || '' : '';
    var m = bg.match(/\d+/g);
    if (m && m.length >= 3) {
      return (0.299 * +m[0] + 0.587 * +m[1] + 0.114 * +m[2]) < 128;
    }
  } catch (_) {}
  return true;
}

function injectSettingsStyles() {
  if (!doc || doc.getElementById('agy-native-settings-style')) return;
  var style = doc.createElement('style');
  style.id = 'agy-native-settings-style';
  style.textContent = [
    '#agy-settings-nav-btn.agy-nav-active{background:rgba(128,128,128,0.2) !important;font-weight:600;}',
    '#agy-native-settings-pane{display:none;flex-direction:column;gap:16px;overflow-y:auto;padding:18px;box-sizing:border-box;flex:1;min-height:0;}',
    '#agy-native-settings-pane.open{display:flex;}',
    '#agy-native-settings-pane.dark{background:#09090b;color:#f4f4f5;}',
    '#agy-native-settings-pane.light{background:#ffffff;color:#18181b;}',
    '.agy-pane-hdr{display:flex;align-items:center;gap:10px;padding-bottom:10px;border-bottom:1px solid rgba(128,128,128,0.2);}',
    '.agy-pane-back{padding:4px 10px;border-radius:6px;border:1px solid rgba(128,128,128,0.28);background:transparent;color:inherit;font-size:12px;cursor:pointer;}',
    '.agy-set-group{display:flex;flex-direction:column;gap:6px;}',
    '.agy-set-heading{font-size:12px;font-weight:700;text-transform:uppercase;letter-spacing:0.04em;opacity:0.75;}',
    '.agy-set-row{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:8px 0;border-bottom:1px solid rgba(128,128,128,0.14);}',
    '.agy-set-meta{display:flex;flex-direction:column;gap:2px;min-width:0;}',
    '.agy-set-title{font-size:13px;font-weight:500;}',
    '.agy-set-desc{font-size:11px;opacity:0.65;line-height:1.35;}',
    '.agy-sw{position:relative;width:38px;height:22px;border-radius:999px;border:1px solid rgba(128,128,128,0.35);background:rgba(128,128,128,0.22);cursor:pointer;flex-shrink:0;}',
    '.agy-sw::after{content:"";position:absolute;top:2px;left:2px;width:16px;height:16px;border-radius:999px;background:#fff;transition:transform 0.15s ease;}',
    '.agy-sw.on{background:#0284c7;border-color:#0284c7;}',
    '.agy-sw.on::after{transform:translateX(16px);}',
    '.agy-set-actions{display:flex;flex-wrap:wrap;gap:8px;padding-top:4px;}',
    '.agy-set-btn{padding:6px 11px;border-radius:7px;border:1px solid rgba(128,128,128,0.3);background:rgba(128,128,128,0.08);color:inherit;font-size:12px;font-weight:500;cursor:pointer;}',
    '.agy-set-btn:active{background:rgba(128,128,128,0.2);}',
    '.agy-seg{display:inline-flex;border:1px solid rgba(128,128,128,0.28);border-radius:6px;overflow:hidden;flex-shrink:0;}',
    '.agy-seg-btn{padding:4px 8px;border:none;background:transparent;color:inherit;font-size:11px;cursor:pointer;opacity:0.75;}',
    '.agy-seg-btn.active{background:rgba(56,189,248,0.24);opacity:1;font-weight:600;}',
    '#agy-chat-transfer-status{font-size:11px;opacity:0.85;min-height:16px;word-break:break-word;}'
  ].join('');
  (doc.head || doc.documentElement).appendChild(style);
}

function makeSwitch(initial, onToggle) {
  var btn = doc.createElement('button');
  btn.type = 'button';
  btn.className = 'agy-sw' + (initial ? ' on' : '');
  btn.setAttribute('role', 'switch');
  btn.setAttribute('aria-checked', initial ? 'true' : 'false');
  btn.addEventListener('click', function () {
    var next = !btn.classList.contains('on');
    btn.classList.toggle('on', next);
    btn.setAttribute('aria-checked', next ? 'true' : 'false');
    onToggle(next);
  });
  return btn;
}

function makeRow(title, desc, control) {
  var row = doc.createElement('div');
  row.className = 'agy-set-row';
  var meta = doc.createElement('div');
  meta.className = 'agy-set-meta';
  var t = doc.createElement('div');
  t.className = 'agy-set-title';
  t.textContent = title;
  meta.appendChild(t);
  if (desc) {
    var d = doc.createElement('div');
    d.className = 'agy-set-desc';
    d.textContent = desc;
    meta.appendChild(d);
  }
  row.appendChild(meta);
  if (control) row.appendChild(control);
  return row;
}

function makeGroup(headingText) {
  var g = doc.createElement('div');
  g.className = 'agy-set-group';
  var h = doc.createElement('div');
  h.className = 'agy-set-heading';
  h.textContent = headingText;
  g.appendChild(h);
  return g;
}

function makeButton(label, onClick) {
  var b = doc.createElement('button');
  b.type = 'button';
  b.className = 'agy-set-btn';
  b.textContent = label;
  b.addEventListener('click', onClick);
  return b;
}

function buildPane(onClose) {
  var pane = doc.createElement('div');
  pane.id = 'agy-native-settings-pane';
  pane.className = isDarkTheme() ? 'dark' : 'light';

  var hdr = doc.createElement('div');
  hdr.className = 'agy-pane-hdr';
  if (typeof onClose === 'function') {
    var back = doc.createElement('button');
    back.type = 'button';
    back.className = 'agy-pane-back';
    back.textContent = 'Back';
    back.addEventListener('click', onClose);
    hdr.appendChild(back);
  }
  var title = doc.createElement('div');
  title.style.fontWeight = '700';
  title.style.fontSize = '15px';
  title.textContent = 'Android';
  hdr.appendChild(title);
  pane.appendChild(hdr);

  var bridge = getAndroidBridge();
  var mb = global.__agMobileBridge || null;

  // 1. Display & Input
  var gDisplay = makeGroup('Display & Input');
  var m3On = false;
  try {
    if (mb && typeof mb.isM3Expressive === 'function') m3On = !!mb.isM3Expressive();
    else if (typeof global.__agIsM3Expressive === 'function') m3On = !!global.__agIsM3Expressive();
    else if (bridge && typeof bridge.isM3Expressive === 'function') m3On = !!bridge.isM3Expressive(getToken());
  } catch (_) {}
  gDisplay.appendChild(makeRow(
    'Material 3 Expressive',
    'Tonal surfaces, expressive shapes, and tactile motion.',
    makeSwitch(m3On, function (next) {
      if (mb && typeof mb.setM3Expressive === 'function') {
        mb.setM3Expressive(!!next);
      } else {
        try {
          if (bridge && typeof bridge.setM3Expressive === 'function') bridge.setM3Expressive(getToken(), !!next);
        } catch (_) {}
        if (typeof global.__agSetM3Expressive === 'function') global.__agSetM3Expressive(!!next);
      }
    })
  ));

  var m3DynOn = true;
  try {
    if (mb && typeof mb.isM3DynamicColor === 'function') m3DynOn = !!mb.isM3DynamicColor();
    else if (typeof global.__agIsM3DynamicColor === 'function') m3DynOn = !!global.__agIsM3DynamicColor();
    else if (bridge && typeof bridge.isM3DynamicColor === 'function') m3DynOn = bridge.isM3DynamicColor(getToken()) !== false;
  } catch (_) {}
  gDisplay.appendChild(makeRow(
    'Dynamic Color (Material You)',
    'Match wallpaper colors on Android 12+.',
    makeSwitch(m3DynOn, function (next) {
      if (mb && typeof mb.setM3DynamicColor === 'function') {
        mb.setM3DynamicColor(!!next);
      } else {
        try {
          if (bridge && typeof bridge.setM3DynamicColor === 'function') bridge.setM3DynamicColor(getToken(), !!next);
        } catch (_) {}
        if (typeof global.__agSetM3DynamicColor === 'function') global.__agSetM3DynamicColor(!!next);
      }
    })
  ));

  var compactOn = typeof global.__agIsCompactLayout === 'function' ? global.__agIsCompactLayout() : true;
  gDisplay.appendChild(makeRow(
    'Compact Chat Layout',
    'Tighter line-height, markdown spacing, and composer padding.',
    makeSwitch(compactOn, function (next) {
      if (typeof global.__agSetCompactLayout === 'function') global.__agSetCompactLayout(next);
    })
  ));

  var desktopOn = false;
  try {
    desktopOn = !!(bridge && typeof bridge.isDesktopMode === 'function' && bridge.isDesktopMode(getToken()));
  } catch (_) {}
  gDisplay.appendChild(makeRow(
    'Desktop Mode',
    'Use desktop viewport & user-agent (reloads WebView).',
    makeSwitch(desktopOn, function (next) {
      try {
        if (bridge && typeof bridge.setDesktopMode === 'function') bridge.setDesktopMode(getToken(), !!next);
      } catch (_) {}
    })
  ));

  var zoomSeg = doc.createElement('div');
  zoomSeg.className = 'agy-seg';
  var currentZoom = 100;
  try {
    if (bridge && typeof bridge.getTextZoom === 'function') currentZoom = bridge.getTextZoom(getToken()) || 100;
  } catch (_) {}
  [85, 100, 115, 130].forEach(function (z) {
    var zb = doc.createElement('button');
    zb.type = 'button';
    zb.className = 'agy-seg-btn' + (currentZoom === z ? ' active' : '');
    zb.textContent = z + '%';
    zb.addEventListener('click', function () {
      Array.prototype.forEach.call(zoomSeg.children, function (c) { c.classList.remove('active'); });
      zb.classList.add('active');
      try {
        if (bridge && typeof bridge.setTextZoom === 'function') bridge.setTextZoom(getToken(), z);
      } catch (_) {}
    });
    zoomSeg.appendChild(zb);
  });
  gDisplay.appendChild(makeRow('Text Zoom', 'Adjust WebView font scaling.', zoomSeg));

  if (mb && typeof mb.setExtraKeysVisible === 'function') {
    gDisplay.appendChild(makeRow(
      'Extra-Keys Bar',
      'Show Ctrl / Esc / Tab / Arrow helper bar above keyboard.',
      makeSwitch(typeof mb.isExtraKeysVisible === 'function' ? !!mb.isExtraKeysVisible() : false, function (next) {
        mb.setExtraKeysVisible(!!next);
      })
    ));
  }
  pane.appendChild(gDisplay);

  // 2. Tools & Services
  var gTools = makeGroup('Tools & Services');
  var toolActions = doc.createElement('div');
  toolActions.className = 'agy-set-actions';
  if (mb && typeof mb.openLocalPreview === 'function') {
    toolActions.appendChild(makeButton('Localhost Preview', function () { mb.openLocalPreview('http://localhost:3000'); }));
  }
  if (mb && typeof mb.openRemotePortal === 'function') {
    toolActions.appendChild(makeButton('PC Remote Control', function () { mb.openRemotePortal(); }));
  }
  if (mb && typeof mb.startVoiceDictation === 'function') {
    toolActions.appendChild(makeButton('Voice Dictation', function () { mb.startVoiceDictation(); }));
  }
  if (bridge && typeof bridge.relaunchApp === 'function') {
    toolActions.appendChild(makeButton('Relaunch Core', function () { bridge.relaunchApp(getToken()); }));
  }
  toolActions.appendChild(makeButton('Reconnect MCP', function () {
    if (global.__AG_MCP_RECOVERY__ && typeof global.__AG_MCP_RECOVERY__.checkAndRecover === 'function') {
      global.__AG_MCP_RECOVERY__.checkAndRecover({ force: true, resetBackoff: true });
    } else if (global.__agLazy && typeof global.__agLazy.load === 'function') {
      global.__agLazy.load('patches/mcp_auto_recovery.js').then(function () {
        if (global.__AG_MCP_RECOVERY__ && typeof global.__AG_MCP_RECOVERY__.checkAndRecover === 'function') {
          global.__AG_MCP_RECOVERY__.checkAndRecover({ force: true, resetBackoff: true });
        }
      }, function () {});
    }
  }));
  gTools.appendChild(toolActions);
  pane.appendChild(gTools);

  // 2b. Full Android Host Controls (shared single source of truth from mobile_bridge)
  if (mb && typeof mb.buildAndroidToolsCard === 'function') {
    var gHost = makeGroup('Host, Appearance & Sync');
    gHost.appendChild(mb.buildAndroidToolsCard(null));
    pane.appendChild(gHost);
  }

  // 2c. Voice Dictation, Wake & Security
  var gVoiceSec = makeGroup('Dictation, Screen & Security');
  var langSelect = doc.createElement('select');
  langSelect.className = 'agy-set-btn';
  langSelect.setAttribute('aria-label', 'Dictation Language');
  [['', 'System'], ['ru-RU', 'Русский'], ['en-US', 'English'], ['zh-CN', '中文']].forEach(function (pair) {
    var o = doc.createElement('option');
    o.value = pair[0];
    o.textContent = pair[1];
    langSelect.appendChild(o);
  });
  try {
    if (bridge && typeof bridge.getVoiceDictationLang === 'function') {
      langSelect.value = String(bridge.getVoiceDictationLang(getToken()) || '');
    }
  } catch (_) {}
  langSelect.addEventListener('change', function () {
    try {
      if (bridge && typeof bridge.setVoiceDictationLang === 'function') {
        bridge.setVoiceDictationLang(getToken(), langSelect.value);
      }
    } catch (_) {}
  });
  gVoiceSec.appendChild(makeRow('Dictation Language', 'Speech recognition language.', langSelect));

  var offlineOn = false;
  try {
    if (bridge && typeof bridge.isVoiceDictationOffline === 'function') {
      offlineOn = !!bridge.isVoiceDictationOffline(getToken());
    }
  } catch (_) {}
  gVoiceSec.appendChild(makeRow(
    'Prefer Offline Dictation',
    'Use on-device speech model when available.',
    makeSwitch(offlineOn, function (next) {
      try {
        if (bridge && typeof bridge.setVoiceDictationOffline === 'function') {
          bridge.setVoiceDictationOffline(getToken(), !!next);
        }
      } catch (_) {}
    })
  ));

  var keepScreenOn = false;
  try {
    if (bridge && typeof bridge.isKeepScreenOnEnabled === 'function') {
      keepScreenOn = !!bridge.isKeepScreenOnEnabled(getToken());
    }
  } catch (_) {}
  gVoiceSec.appendChild(makeRow(
    'Keep Screen On (Voice / Stream)',
    'Prevent display sleep while agent is streaming or voice is active.',
    makeSwitch(keepScreenOn, function (next) {
      try {
        if (bridge && typeof bridge.setKeepScreenOnEnabled === 'function') {
          bridge.setKeepScreenOnEnabled(getToken(), !!next);
        }
      } catch (_) {}
    })
  ));

  var secureOn = false;
  try {
    if (bridge && typeof bridge.isFlagSecureEnabled === 'function') {
      secureOn = !!bridge.isFlagSecureEnabled(getToken());
    }
  } catch (_) {}
  gVoiceSec.appendChild(makeRow(
    'Block Screenshots (FLAG_SECURE)',
    'Hide app content from screenshots and recents.',
    makeSwitch(secureOn, function (next) {
      try {
        if (bridge && typeof bridge.setFlagSecureEnabled === 'function') {
          bridge.setFlagSecureEnabled(getToken(), !!next);
        }
      } catch (_) {}
    })
  ));

  var appLockOn = false;
  try {
    if (bridge && typeof bridge.isAppLockEnabled === 'function') {
      appLockOn = !!bridge.isAppLockEnabled(getToken());
    }
  } catch (_) {}
  gVoiceSec.appendChild(makeRow(
    'App Lock',
    'Require device screen lock / biometrics when returning to the app.',
    makeSwitch(appLockOn, function (next) {
      try {
        if (bridge && typeof bridge.setAppLockEnabled === 'function') {
          bridge.setAppLockEnabled(getToken(), !!next);
        }
      } catch (_) {}
    })
  ));
  pane.appendChild(gVoiceSec);

  // 3. Chat Transfer & Termux Sync
  var gTransfer = makeGroup('Chat Transfer & Termux Sync');
  var statusEl = doc.createElement('div');
  statusEl.id = 'agy-chat-transfer-status';
  statusEl.textContent = 'Ready.';
  global.__onChatTransferDone = function (res) {
    try {
      if (!res || res.ok === false) {
        statusEl.textContent = 'Error: ' + ((res && res.error) || 'Operation failed');
        return;
      }
      if (res.path) {
        statusEl.textContent = 'Exported backup: ' + res.path;
      } else if (res.missing) {
        statusEl.textContent = 'Termux sync folder not found (/storage/emulated/0/AntigravitySync).';
      } else {
        statusEl.textContent = 'Done (' + (res.mode || 'transfer') + '): imported ' + (res.imported || 0) + ', skipped ' + (res.skipped || 0);
      }
    } catch (_) {}
  };
  var transferActions = doc.createElement('div');
  transferActions.className = 'agy-set-actions';
  transferActions.appendChild(makeButton('Import Folder', function () {
    if (bridge && typeof bridge.importChatsFromFolder === 'function') {
      statusEl.textContent = 'Opening folder picker...';
      bridge.importChatsFromFolder(getToken());
    }
  }));
  transferActions.appendChild(makeButton('Import ZIP / File', function () {
    if (bridge && typeof bridge.importChatsFromFile === 'function') {
      statusEl.textContent = 'Opening file picker...';
      bridge.importChatsFromFile(getToken());
    }
  }));
  transferActions.appendChild(makeButton('Export Backup ZIP', function () {
    if (bridge && typeof bridge.exportChatsBackup === 'function') {
      statusEl.textContent = 'Exporting chats...';
      bridge.exportChatsBackup(getToken());
    }
  }));
  transferActions.appendChild(makeButton('Sync from Termux', function () {
    if (bridge && typeof bridge.syncFromTermux === 'function') {
      statusEl.textContent = 'Syncing from /storage/emulated/0/AntigravitySync...';
      bridge.syncFromTermux(getToken());
    }
  }));
  gTransfer.appendChild(transferActions);
  gTransfer.appendChild(statusEl);
  pane.appendChild(gTransfer);

  // 4. Custom AI Provider & Extended MCP
  var gAi = makeGroup('Custom AI & Device Agent');
  var aiActions = doc.createElement('div');
  aiActions.className = 'agy-set-actions';
  aiActions.appendChild(makeButton('Open Custom AI Provider', function () {
    if (global.AgyCustomProvider && typeof global.AgyCustomProvider.openPanel === 'function') {
      global.AgyCustomProvider.openPanel('providers');
    }
  }));
  gAi.appendChild(aiActions);
  pane.appendChild(gAi);

  return pane;
}

function findSettingsNavContainer() {
  if (!doc || !doc.querySelectorAll) return null;
  var buttons = doc.querySelectorAll('button, [role="button"], [role="tab"]');
  for (var i = 0; i < buttons.length; i++) {
    var txt = (buttons[i].textContent || '').trim();
    if (txt === 'Account' || txt === 'Appearance' || txt === 'Provide Feedback') {
      var parent = buttons[i].parentElement;
      if (parent && parent.querySelectorAll('button, [role="button"], [role="tab"]').length >= 2) {
        return { container: parent, sampleBtn: buttons[i] };
      }
    }
  }
  return null;
}

function findContentHost(navContainer) {
  var p = navContainer && navContainer.parentElement;
  while (p && p !== doc.body) {
    if (p.children && p.children.length >= 2) {
      for (var i = 0; i < p.children.length; i++) {
        var ch = p.children[i];
        if (ch !== navContainer && !ch.contains(navContainer) && ch.id !== 'agy-native-settings-pane') {
          return { wrapper: p, nativeContent: ch };
        }
      }
    }
    p = p.parentElement;
  }
  return null;
}

function mountAndroidSettingsTab() {
  if (!doc || !doc.body) return false;
  injectSettingsStyles();

  // Remove legacy duplicate section from mobile_bridge if present.
  var dup = doc.getElementById('ag-mb-settings-section');
  if (dup && dup.parentNode) dup.parentNode.removeChild(dup);

  if (doc.getElementById('agy-settings-nav-btn')) return true;
  var nav = findSettingsNavContainer();
  if (!nav) return false;

  var btn = doc.createElement('button');
  btn.id = 'agy-settings-nav-btn';
  btn.type = 'button';
  btn.className = nav.sampleBtn.className || '';
  btn.textContent = 'Android';
  btn.setAttribute('data-ag-android-tab', '1');

  var hostInfo = findContentHost(nav.container);
  var pane = null;

  function closePane() {
    btn.classList.remove('agy-nav-active');
    if (pane) pane.classList.remove('open');
    if (hostInfo && hostInfo.nativeContent) {
      hostInfo.nativeContent.style.display = '';
    }
  }

  btn.addEventListener('click', function (ev) {
    ev.preventDefault();
    ev.stopPropagation();
    if (!pane) {
      pane = buildPane(closePane);
      if (hostInfo && hostInfo.wrapper) {
        hostInfo.wrapper.appendChild(pane);
      } else {
        doc.body.appendChild(pane);
      }
    }
    pane.className = (isDarkTheme() ? 'dark' : 'light') + ' open';
    btn.classList.add('agy-nav-active');
    if (hostInfo && hostInfo.nativeContent) {
      hostInfo.nativeContent.style.display = 'none';
    }
  });

  // Clicking any sibling Settings tab closes the Android pane.
  nav.container.addEventListener('click', function (ev) {
    if (ev.target && ev.target !== btn && !btn.contains(ev.target)) {
      closePane();
    }
  }, true);

  nav.container.appendChild(btn);
  return true;
}

global.__agInstallAndroidSettings = mountAndroidSettingsTab;

if (doc) {
  mountAndroidSettingsTab();
  if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
    var settingsTimer = null;
    global.__AG_DOM_HUB__.subscribe(function () {
      var existing = doc.getElementById && doc.getElementById('agy-settings-nav-btn');
      if (existing && existing.isConnected) return;
      if (settingsTimer !== null) return;
      settingsTimer = global.setTimeout(function () {
        settingsTimer = null;
        mountAndroidSettingsTab();
      }, 150);
    }, { structuralOnly: true, outsideChatOnly: true });
  }
}

if (global.__agLazy && typeof global.__agLazy.markLoaded === 'function') {
  global.__agLazy.markLoaded('patches/android_settings.js');
}
