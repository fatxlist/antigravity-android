/**
 * patches/web_optimizations/agent-notifications.js - Forwards decoded
 * ConnectRPC agent state and summary updates to AndroidBridge and tracks
 * the currently visible conversation.
 */
var agKnownRunning = typeof Set === 'function' ? new Set() : null;
var agLastVisibleId = '';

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
    }
  } catch (_) {}
}

if (global.addEventListener) {
  global.addEventListener('hashchange', reportVisibleConversation);
  global.addEventListener('popstate', reportVisibleConversation);
  global.addEventListener('agy:host-resume', reportVisibleConversation);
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
      if (typeof item.summary === 'string' && typeof bridge.onConversationSummary === 'function') {
        bridge.onConversationSummary(String(tok), id, item.summary);
      }
      var isRunning = item.notFullyIdle === true || item.isRunning === true || item.status === 'CASCADE_RUN_STATUS_RUNNING';
      if (isRunning) {
        if (agKnownRunning) agKnownRunning.add(id);
        if (typeof bridge.onAgentState === 'function') {
          bridge.onAgentState(String(tok), id, 2, false, 'Working...');
        }
      } else if (agKnownRunning && agKnownRunning.has(id) && (item.notFullyIdle === false || item.status === 'CASCADE_RUN_STATUS_IDLE' || item.status === 1)) {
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
    if (status === 2 || status === 4) {
      if (agKnownRunning) agKnownRunning.add(state.conversationId);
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
      bridge.onAgentState(String(tok), state.conversationId, status, state.fullyIdle === true, compactAgentStage(state));
    }
  } catch (_) {}
};
