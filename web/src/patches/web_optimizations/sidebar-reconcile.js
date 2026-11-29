/**
 * patches/web_optimizations/sidebar-reconcile.js - Reconciles stale sidebar
 * "Working" indicators against native ConnectRPC completion proofs across
 * WebView background/resume transitions and Activity recreations.
 */
var agVerifiedStatus = typeof Map === 'function' ? new Map() : null;
var agVerifiedListeners = typeof Set === 'function' ? new Set() : null;
var agVerifiedEffective = typeof Map === 'function' ? new Map() : null;
var AG_VERIFIED_MAX = 128;

function isValidVerifiedId(id) {
  return typeof id === 'string' && id.length > 0 && id.length <= 128 && /^[A-Za-z0-9_+:-]+$/.test(id);
}

global.__AGY_VERIFIED_AGENT_GET__ = function (id) {
  if (!isValidVerifiedId(id)) return false;
  if (agVerifiedStatus && agVerifiedStatus.get(id) === 1) return true;
  try {
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    return Boolean(bridge && tok && typeof bridge.wasAgentRecentlyFinished === 'function'
      && bridge.wasAgentRecentlyFinished(String(tok), id) === true);
  } catch (_) {
    return false;
  }
};

global.__AGY_VERIFIED_AGENT_SUBSCRIBE__ = function (fn) {
  if (!agVerifiedListeners || typeof fn !== 'function') return function () {};
  agVerifiedListeners.add(fn);
  return function () { agVerifiedListeners.delete(fn); };
};

function recheckVerifiedAgents() {
  if (!agVerifiedListeners) return;
  agVerifiedListeners.forEach(function (cb) {
    try { cb(); } catch (_) {}
  });
}

if (global.addEventListener) {
  global.addEventListener('agy:host-resume', recheckVerifiedAgents);
  global.addEventListener('pageshow', recheckVerifiedAgents);
}
if (doc && doc.addEventListener) {
  doc.addEventListener('visibilitychange', function () {
    if (doc.visibilityState === 'visible') recheckVerifiedAgents();
  });
}

global.__AGY_VERIFIED_AGENT_OBSERVE__ = function (state) {
  try {
    if (!state || !isValidVerifiedId(state.conversationId) || !agVerifiedStatus) return;
    var next;
    if (state.status === 1 && state.fullyIdle === true) next = 1;
    else if (state.status === 2 || state.status === 4) next = 2;
    else return;
    var id = state.conversationId;
    var prev = agVerifiedStatus.get(id);
    if (prev !== next) {
      agVerifiedStatus.delete(id);
      agVerifiedStatus.set(id, next);
      if (agVerifiedStatus.size > AG_VERIFIED_MAX) agVerifiedStatus.delete(agVerifiedStatus.keys().next().value);
    }
    var snapshot = global.__AGY_VERIFIED_AGENT_GET__(id);
    var before = agVerifiedEffective ? agVerifiedEffective.get(id) : undefined;
    if (agVerifiedEffective) {
      agVerifiedEffective.set(id, snapshot);
      if (agVerifiedEffective.size > AG_VERIFIED_MAX) agVerifiedEffective.delete(agVerifiedEffective.keys().next().value);
    }
    if (prev !== next || (before !== undefined && before !== snapshot)) {
      recheckVerifiedAgents();
    }
    try {
      global.dispatchEvent && global.dispatchEvent(new global.CustomEvent('ag:agent-status', {
        detail: { conversationId: id, status: next, fullyIdle: next === 1 }
      }));
    } catch (_) {}
  } catch (_) {}
};
