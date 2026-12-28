/**
 * patches/mobile_bridge/public-api.js - wire focus tracking, globals & UI mount.
 */
function installFocusTracking() {
  if (!doc) return;
  doc.addEventListener('focusin', function (ev) {
    var el = ev.target;
    if (!el || isOwnBridgeElement(el)) return;
    if (isTerminalElement(el)) {
      if ((el.tagName || '').toUpperCase() === 'TEXTAREA') {
        state.lastTerminal = el;
      } else if (el.querySelector) {
        var helper = el.querySelector('.xterm-helper-textarea, textarea');
        if (helper) state.lastTerminal = helper;
      }
      return;
    }
    if (isEditableElement(el)) {
      state.lastEditable = el;
    }
  }, true);
}

function onExtraKeysVisibilityChanged(visible) {
  writeStorage(STORAGE_KEYS.extraKeys, !!visible);
  syncDrawerState();
}

function openConversation(cascadeId) {
  var id = typeof cascadeId === 'string' ? cascadeId.trim() : '';
  if (!id || !/^[A-Za-z0-9_.-]{1,128}$/.test(id)) {
    return { ok: false, reason: 'invalid_cascade_id' };
  }
  var targetPath = '/c/' + encodeURIComponent(id);
  if (global.location && global.location.pathname === targetPath) {
    return { ok: true, cascadeId: id, path: targetPath, unchanged: true };
  }
  try {
    if (global.history && typeof global.history.pushState === 'function') {
      global.history.pushState(null, '', targetPath);
    }
  } catch (_) {}
  try {
    if (typeof global.CustomEvent === 'function') {
      global.dispatchEvent(new CustomEvent('ag-open-conversation', {
        detail: { cascadeId: id, path: targetPath }
      }));
    }
  } catch (_) {}
  return { ok: true, cascadeId: id, path: targetPath };
}

function findNewConversationButton() {
  if (!doc || !doc.querySelectorAll) return null;
  var btns = doc.querySelectorAll('button, [role="button"]');
  for (var i = 0; i < btns.length; i++) {
    var b = btns[i];
    var tid = (b.getAttribute && b.getAttribute('data-testid') || '').toLowerCase();
    var aria = (b.getAttribute && b.getAttribute('aria-label') || '').toLowerCase();
    var txt = (b.textContent || '').trim().toLowerCase();
    if (tid.indexOf('new-conversation') >= 0 || aria.indexOf('new conversation') >= 0 || txt === 'new conversation') {
      return b;
    }
  }
  return null;
}

function handleLaunchAction(action) {
  var act = typeof action === 'string' ? action.trim() : '';
  if (act !== 'new_run' && act !== 'voice_run') {
    return { ok: false, reason: 'invalid_launch_action' };
  }
  var newBtn = findNewConversationButton();
  if (newBtn && typeof newBtn.click === 'function') {
    try { newBtn.click(); } catch (_) {}
  }
  var attempts = 0;
  var maxAttempts = 10;
  function focusAndMaybeStartVoice() {
    attempts++;
    var composer = findComposer();
    if (composer && typeof composer.focus === 'function') {
      try { composer.focus(); } catch (_) {}
      if (act === 'voice_run') {
        startNativeVoiceDictation();
      }
      return;
    }
    if (attempts < maxAttempts && typeof global.setTimeout === 'function') {
      global.setTimeout(focusAndMaybeStartVoice, 120);
    } else if (act === 'voice_run') {
      startNativeVoiceDictation();
    }
  }
  focusAndMaybeStartVoice();
  return { ok: true, action: act };
}

function installMobileBridge() {
  if (state.installed) return;
  state.installed = true;
  var hf = global.__AG_HOST_FLAGS__;
  state.voiceServiceActive = (hf && typeof hf.voiceActive === 'boolean') ? hf.voiceActive : isVoiceServiceActiveNative();
  state.voiceServiceMuted = (hf && typeof hf.voiceMuted === 'boolean') ? hf.voiceMuted : isVoiceMutedNative();
  state.dictating = (hf && typeof hf.voiceDictating === 'boolean') ? hf.voiceDictating : isVoiceDictatingNative();
  if (typeof global.addEventListener === 'function') {
    global.addEventListener('agy:host-resume', function () {
      cachedDesktopMode = null;
    });
  }
  installClipboardImageInterceptor();
  installPathClickInterceptor();
  installDesktopComposerErgonomics();
  installFocusTracking();
  mountQuickControls();
  // Drain any payload stashed by native before mobile_bridge.js executed.
  if (global.__AG_PENDING_SHARED_PAYLOAD__) {
    var stashed = global.__AG_PENDING_SHARED_PAYLOAD__;
    global.__AG_PENDING_SHARED_PAYLOAD__ = null;
    deliverSharedPayload(stashed);
  }
  if (global.__AG_PENDING_CASCADE_ID__) {
    var pendingConv = global.__AG_PENDING_CASCADE_ID__;
    global.__AG_PENDING_CASCADE_ID__ = null;
    openConversation(pendingConv);
  }
  if (global.__AG_PENDING_LAUNCH_ACTION__) {
    var pendingAction = global.__AG_PENDING_LAUNCH_ACTION__;
    global.__AG_PENDING_LAUNCH_ACTION__ = null;
    handleLaunchAction(pendingAction);
  }
}

// Install WebSocket/mic/permission hooks immediately so early voice checks and connections are observed.
installVoiceWebSocketHook();
installMicTrackObserver();
installMicrophonePermissionShim();

// Expose top-level native callback hooks immediately (before main.js / onUiReady).
global.__agDeliverSharedPayload = deliverSharedPayload;
global.__agOpenConversation = openConversation;
global.__agLaunchAction = handleLaunchAction;
global.__agExtraKey = dispatchExtraKey;
global.__agExtraKeysVisibilityChanged = onExtraKeysVisibilityChanged;
global.__agDeliverVoiceText = deliverVoiceText;
global.__agVoiceDictationStateChanged = onVoiceDictationStateChanged;
global.__agVoiceServiceStateChanged = onVoiceServiceStateChanged;
global.__agCleanupIdleWebAudio = cleanupIdleWebAudio;
global.__agDeliverPastedImage = deliverPastedImage;

global.__agMobileBridge = {
  __installed: true,
  deliverSharedPayload: deliverSharedPayload,
  openConversation: openConversation,
  launchAction: handleLaunchAction,
  dispatchExtraKey: dispatchExtraKey,
  deliverVoiceText: deliverVoiceText,
  deliverPastedImage: deliverPastedImage,
  pasteImageFromClipboard: pasteImageFromNativeClipboard,
  onVoiceDictationStateChanged: onVoiceDictationStateChanged,
  onVoiceServiceStateChanged: onVoiceServiceStateChanged,
  cleanupIdleWebAudio: cleanupIdleWebAudio,
  applyBufferedShare: applyBufferedShare,
  openPathCard: showPathActionCard,
  dismissPathCard: dismissPathCard,
  openDrawer: function () { setDrawerOpen(true); },
  closeDrawer: function () { setDrawerOpen(false); },
  toggleDrawer: function () { setDrawerOpen(!state.drawerOpen); },
  injectSettingsControls: tryInjectSettingsSection,
  buildAndroidToolsCard: buildAndroidToolsCard,
  isDesktopMode: getDesktopModeState,
  setDesktopMode: setDesktopModeState,
  isExtraKeysVisible: getExtraKeysState,
  setExtraKeysVisible: setExtraKeysState,
  isEnterNewlineDesktop: getEnterNewlineDesktopState,
  setEnterNewlineDesktop: setEnterNewlineDesktopState,
  getCoreIdleStopTimeoutMs: getCoreIdleStopTimeoutMs,
  setCoreIdleStopTimeoutMs: setCoreIdleStopTimeoutMs,
  isSidecarsEnabled: getSidecarsEnabledState,
  setSidecarsEnabled: setSidecarsEnabledState,
  isOledBlack: getOledBlackState,
  setOledBlack: setOledBlackState,
  isM3Expressive: getM3ExpressiveState,
  setM3Expressive: setM3ExpressiveState,
  isM3DynamicColor: getM3DynamicColorState,
  setM3DynamicColor: setM3DynamicColorState,
  getUiReclaimTimeoutMs: getUiReclaimTimeoutMs,
  setUiReclaimTimeoutMs: setUiReclaimTimeoutMs,
  toggleComposerExpand: toggleComposerExpand,
  isComposerExpanded: function () { return !!state.composerExpanded; },
  openLocalPreview: triggerLocalPreview,
  openRemotePortal: triggerRemotePortal,
  startVoiceDictation: startNativeVoiceDictation,
  stopVoiceDictation: stopNativeVoiceDictation,
  startVoiceService: startNativeVoiceService,
  stopVoiceService: stopNativeVoiceService,
  setVoiceMuted: setNativeVoiceMuted,
  isVoiceServiceActive: isVoiceServiceActiveNative,
  probe: function () {
    return {
      installed: state.installed,
      uiMounted: state.uiMounted,
      drawerOpen: state.drawerOpen,
      hasPendingShare: !!(state.pendingShare && state.pendingShare.formatted),
      shareDeliveries: state.shareDeliveries,
      extraKeyDispatches: state.extraKeyDispatches,
      voiceDeliveries: state.voiceDeliveries,
      imagePastes: state.imagePastes,
      dictating: state.dictating,
      voiceServiceActive: state.voiceServiceActive || isVoiceServiceActiveNative(),
      voiceServiceMuted: state.voiceServiceMuted,
      voiceWsState: state.voiceWsState,
      voiceLastError: state.voiceLastError,
      voiceMicLevel: state.voiceMicLevel,
      activeVoiceSockets: state.activeVoiceSockets.length,
      desktopMode: getDesktopModeState(),
      extraKeysVisible: getExtraKeysState(),
      hasComposer: !!findComposer(),
      hasAndroid: !!getAndroid()
    };
  }
};

if (doc && doc.readyState === 'loading') {
  doc.addEventListener('DOMContentLoaded', installMobileBridge);
} else {
  installMobileBridge();
}
