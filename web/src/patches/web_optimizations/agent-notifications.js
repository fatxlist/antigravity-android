/**
 * patches/web_optimizations/agent-notifications.js - Forwards decoded
 * ConnectRPC agent state and summary updates to AndroidBridge and tracks
 * the currently visible conversation.
 */
var agKnownRunning = typeof Set === 'function' ? new Set() : null;
var agSentTitles = typeof Map === 'function' ? new Map() : null;
var agKnownTitles = typeof Map === 'function' ? new Map() : null;
var agPendingTitles = [];
var agTitleFlushTimer = 0;
var MAX_NATIVE_TITLES = 64;
var agLastVisibleId = '';

function cacheKnownTitle(id, clean) {
  if (!agKnownTitles || !id || !clean) return;
  agKnownTitles.delete(id);
  agKnownTitles.set(id, clean);
  if (agKnownTitles.size > 128) {
    agKnownTitles.delete(agKnownTitles.keys().next().value);
  }
}

function sendTitleIfChanged(bridge, tok, id, summary) {
  if (typeof id !== 'string' || !id || typeof summary !== 'string') return;
  var clean = summary.replace(/\s+/g, ' ').trim();
  if (!clean) return;
  cacheKnownTitle(id, clean);
  if (!bridge || !tok || typeof bridge.onConversationSummary !== 'function') return;
  if (agSentTitles) {
    if (agSentTitles.get(id) === clean) return;
    agSentTitles.delete(id);
    agSentTitles.set(id, clean);
    if (agSentTitles.size > 128) {
      agSentTitles.delete(agSentTitles.keys().next().value);
    }
  }
  bridge.onConversationSummary(String(tok), id, clean);
}

function flushTitleForConversation(bridge, tok, id) {
  if (!bridge || !tok || typeof id !== 'string' || !id) return;
  for (var i = agPendingTitles.length - 1; i >= 0; i--) {
    if (agPendingTitles[i][0] === id) {
      var item = agPendingTitles.splice(i, 1)[0];
      sendTitleIfChanged(bridge, tok, id, item[1]);
      return;
    }
  }
  if (agKnownTitles && agKnownTitles.has(id)) {
    sendTitleIfChanged(bridge, tok, id, agKnownTitles.get(id));
  }
}

function flushAllPendingTitles() {
  if (agTitleFlushTimer && typeof global.clearTimeout === 'function') {
    try { global.clearTimeout(agTitleFlushTimer); } catch (_) {}
  }
  agTitleFlushTimer = 0;
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.onConversationSummary !== 'function') {
      agPendingTitles.length = 0;
      return;
    }
    var pending = agPendingTitles.splice(0, agPendingTitles.length);
    for (var i = 0; i < pending.length; i++) {
      sendTitleIfChanged(bridge, tok, pending[i][0], pending[i][1]);
    }
  } catch (_) {
    agPendingTitles.length = 0;
  }
}

function flushPendingTitles() {
  agTitleFlushTimer = 0;
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.onConversationSummary !== 'function') {
      agPendingTitles.length = 0;
      return;
    }
    var slice = agPendingTitles.splice(0, 8);
    for (var i = 0; i < slice.length; i++) {
      sendTitleIfChanged(bridge, tok, slice[i][0], slice[i][1]);
    }
    if (agPendingTitles.length > 0 && typeof global.setTimeout === 'function') {
      agTitleFlushTimer = global.setTimeout(flushPendingTitles, 50);
    }
  } catch (_) {
    agPendingTitles.length = 0;
  }
}

function queueBackgroundTitle(id, summary) {
  if (typeof id !== 'string' || !id || typeof summary !== 'string') return;
  var clean = summary.replace(/\s+/g, ' ').trim();
  if (!clean) return;
  cacheKnownTitle(id, clean);
  if (agSentTitles && agSentTitles.get(id) === clean) return;
  if (agPendingTitles.length >= MAX_NATIVE_TITLES) {
    agPendingTitles.shift();
  }
  agPendingTitles.push([id, clean]);
  if (!agTitleFlushTimer && typeof global.setTimeout === 'function') {
    agTitleFlushTimer = global.setTimeout(flushPendingTitles, 50);
  }
}

function compactAgentStage(state) {
  try {
    var steps = state && state.trajectorySlice && state.trajectorySlice.stepsInSlice;
    var last = steps && steps.length ? steps[steps.length - 1] : null;
    var step = last && last.step;
    var metadata = step && step.metadata;
    var value = metadata && (metadata.toolSummary || metadata.description);
    if (typeof value === 'string' && value.trim()) {
      return value.replace(/\s+/g, ' ').slice(0, 120);
    }
  } catch (_) {}
  return 'Agent is working';
}

function reportVisibleConversation() {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.setVisibleConversation !== 'function') return;
    var activeId = '';
    var loc = String((global.location && (global.location.hash || global.location.pathname)) || '');
    var m = loc.match(/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/);
    if (m) activeId = m[1];
    if (!activeId && doc) {
      var el = doc.querySelector('[data-active-conversation-id], [data-conversation-id][aria-current="page"]');
      if (el) {
        activeId = el.getAttribute('data-active-conversation-id') || el.getAttribute('data-conversation-id') || '';
      }
    }
    if (activeId !== agLastVisibleId) {
      agLastVisibleId = activeId;
      bridge.setVisibleConversation(String(tok), activeId);
      if (activeId) {
        flushTitleForConversation(bridge, tok, activeId);
      }
    }
  } catch (_) {}
}

function flushBeforeBackground() {
  reportVisibleConversation();
  flushAllPendingTitles();
}

if (global.addEventListener) {
  global.addEventListener('hashchange', reportVisibleConversation);
  global.addEventListener('popstate', reportVisibleConversation);
  global.addEventListener('agy:host-resume', reportVisibleConversation);
  global.addEventListener('pagehide', flushBeforeBackground);
  global.addEventListener('agy:memory-trim', function (ev) {
    if (!ev || !ev.detail || ev.detail.reason === 'bg') {
      flushBeforeBackground();
    }
  });
}
if (doc && doc.addEventListener) {
  doc.addEventListener('visibilitychange', function () {
    if (doc.hidden || doc.visibilityState === 'hidden') {
      flushBeforeBackground();
    } else {
      reportVisibleConversation();
    }
  });
}
if (global.history && !global.history.__agVisibleHooked) {
  global.history.__agVisibleHooked = true;
  ['pushState', 'replaceState'].forEach(function (fnName) {
    var orig = global.history[fnName];
    if (typeof orig === 'function') {
      global.history[fnName] = function () {
        var res = orig.apply(this, arguments);
        reportVisibleConversation();
        return res;
      };
    }
  });
}

global.__AGY_NOTIFY_SUMMARIES__ = function (updates) {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok) return;
    for (var i = 0; i < (updates ? updates.length : 0); i++) {
      var pair = updates[i];
      var id = pair && pair[0];
      var item = pair && pair[1];
      if (typeof id !== 'string' || !item) continue;
      var isRunning = item.notFullyIdle === true
        || item.isRunning === true
        || item.status === 'CASCADE_RUN_STATUS_RUNNING'
        || item.status === 'CASCADE_RUN_STATUS_BUSY'
        || item.status === 2
        || item.status === 4;
      var wasRunning = !!(agKnownRunning && agKnownRunning.has(id));
      if (isRunning || wasRunning || (agLastVisibleId && id === agLastVisibleId)) {
        if (typeof item.summary === 'string') {
          sendTitleIfChanged(bridge, tok, id, item.summary);
        }
      } else if (typeof item.summary === 'string') {
        queueBackgroundTitle(id, item.summary);
      }
      if (isRunning) {
        if (agKnownRunning) agKnownRunning.add(id);
        if (!wasRunning && typeof bridge.onAgentState === 'function') {
          bridge.onAgentState(String(tok), id, 2, false, 'Working...');
        }
      } else if (wasRunning && (item.notFullyIdle === false || item.status === 'CASCADE_RUN_STATUS_IDLE' || item.status === 1)) {
        agKnownRunning.delete(id);
        if (typeof bridge.onAgentState === 'function') {
          bridge.onAgentState(String(tok), id, 1, true, '');
        }
      }
    }
  } catch (_) {}
};

global.__AGY_NOTIFY_AGENT_STATE__ = function (state) {
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!state || typeof state.conversationId !== 'string') return;
    var rawStatus = state.status;
    var status = rawStatus === 'CASCADE_RUN_STATUS_IDLE' || rawStatus === 1 ? 1
      : (rawStatus === 'CASCADE_RUN_STATUS_RUNNING' || rawStatus === 2 ? 2
      : (rawStatus === 'CASCADE_RUN_STATUS_BUSY' || rawStatus === 4 ? 4 : 0));
    if (status !== 1 && status !== 2 && status !== 4) return;
    var inlineSummary = (typeof state.summary === 'string' && state.summary)
      || (typeof state.title === 'string' && state.title)
      || (state.trajectorySlice && state.trajectorySlice.metadata && state.trajectorySlice.metadata.summary)
      || (state.mainTrajectoryUpdate && state.mainTrajectoryUpdate.metadata && state.mainTrajectoryUpdate.metadata.summary)
      || '';
    if (inlineSummary && bridge && tok) {
      sendTitleIfChanged(bridge, tok, state.conversationId, inlineSummary);
    }
    if (status === 2 || status === 4) {
      if (agKnownRunning) agKnownRunning.add(state.conversationId);
      if (typeof global.__agMarkActiveTrajectory === 'function') {
        global.__agMarkActiveTrajectory(state.conversationId);
      }
      if (bridge && tok) {
        flushTitleForConversation(bridge, tok, state.conversationId);
      }
      if (agLastVisibleId !== state.conversationId) {
        agLastVisibleId = state.conversationId;
        if (bridge && tok && typeof bridge.setVisibleConversation === 'function') {
          bridge.setVisibleConversation(String(tok), agLastVisibleId);
        }
      }
    } else if (status === 1 && state.fullyIdle === true) {
      if (agKnownRunning) agKnownRunning.delete(state.conversationId);
    }
    if (typeof global.__AGY_VERIFIED_AGENT_OBSERVE__ === 'function') {
      global.__AGY_VERIFIED_AGENT_OBSERVE__({
        conversationId: state.conversationId,
        status: status,
        fullyIdle: state.fullyIdle === true
      });
    }
    if (bridge && tok && typeof bridge.onAgentState === 'function') {
      var stage = compactAgentStage(state);
      var fullyIdle = state.fullyIdle === true;
      var stateCache = global.__agLastNotifiedAgentState || (global.__agLastNotifiedAgentState = typeof Map === 'function' ? new Map() : null);
      var now = Date.now();
      var prevEntry = stateCache ? stateCache.get(state.conversationId) : null;
      if (prevEntry && prevEntry.status === status && prevEntry.fullyIdle === fullyIdle) {
        if (prevEntry.stage === stage || (now - prevEntry.ts) < 250) {
          return;
        }
      }
      if (stateCache) {
        stateCache.delete(state.conversationId);
        stateCache.set(state.conversationId, { status: status, fullyIdle: fullyIdle, stage: stage, ts: now });
        if (stateCache.size > 64) stateCache.delete(stateCache.keys().next().value);
      }
      bridge.onAgentState(String(tok), state.conversationId, status, fullyIdle, stage);
    }
  } catch (_) {}
};
