/**
 * patches/account_switcher/install.js - Persistent Account Vault UI & instant
 * switcher for Settings -> Accounts and Settings -> Account.
 *
 * Uses the host app's native Settings React primitives ({ LU, PU, NU, OU, BI,
 * Dgb, Ew, eE }) injected by patch_main.py.
 */
var global = typeof window !== 'undefined' ? window : this;

if (!global.__agAccountSwitcher) {
  var lastSyncedSignature = '';
  var lastOutgoingProfile = null;
  var lastQuotaSignature = '';
  var lastQuotaSentAtMs = 0;
  var lastSummarySentAtMs = 0;
  var SUMMARY_FRESH_MS = 10 * 60 * 1000;
  var ACCOUNTS_EVENT = 'ag:accounts-updated';
  var AUTO_FAILOVER_KEY = 'ag_auto_account_failover';
  var AUTO_FAILOVER_HIST_KEY = 'ag_auto_failover_history';
  var HANDLED_QUOTA_ERR_KEY = 'ag_handled_quota_errors';
  var AUTO_FAILOVER_COOLDOWN_MS = 45 * 1000;
  var AUTO_FAILOVER_WINDOW_MS = 5 * 60 * 1000;
  var AUTO_FAILOVER_MAX_PER_WINDOW = 3;
  var AUTO_FAILOVER_DEFAULT_DELAY_MS = 3500;
  var ag_auto_account_failover = true;
  var autoFailoverInFlight = false;
  var autoFailoverTimer = 0;
  var memFailoverHistory = [];
  var memHandledErrors = [];
  var activeTrajectories = typeof Map === 'function' ? new Map() : null;
  var lastUserTurnAtMs = 0;
  var pendingSwitchSkipEmail = '';
  var pendingSwitchSkipUntilMs = 0;

  try {
    if (global.document && typeof global.document.addEventListener === 'function') {
      global.document.addEventListener('keydown', function (ev) {
        if (ev && ev.key === 'Enter' && !ev.shiftKey) lastUserTurnAtMs = Date.now();
      }, true);
      global.document.addEventListener('click', function (ev) {
        var t = ev && ev.target;
        var btn = t && t.closest ? t.closest('button') : null;
        if (btn && btn.closest && btn.closest('[data-agent-composer-root], [data-testid="agent-input-box"]')) {
          lastUserTurnAtMs = Date.now();
        }
      }, true);
    }
  } catch (_) {}

  function isAutoFailoverEnabled() {
    try {
      if (global.localStorage) {
        var raw = global.localStorage.getItem(AUTO_FAILOVER_KEY);
        if (raw !== null && raw !== undefined) return raw !== 'false';
      }
    } catch (_) {}
    return Boolean(ag_auto_account_failover);
  }

  function setAutoFailoverEnabled(enabled) {
    ag_auto_account_failover = Boolean(enabled);
    try {
      if (global.localStorage) {
        global.localStorage.setItem(AUTO_FAILOVER_KEY, String(ag_auto_account_failover));
      }
    } catch (_) {}
    emitAccountsUpdated();
    return ag_auto_account_failover;
  }

  function readFailoverHistory(nowMs) {
    var cutoff = nowMs - AUTO_FAILOVER_WINDOW_MS;
    var rawList = memFailoverHistory;
    try {
      if (global.localStorage) {
        var raw = global.localStorage.getItem(AUTO_FAILOVER_HIST_KEY);
        if (raw) {
          var parsed = JSON.parse(raw);
          if (Array.isArray(parsed)) rawList = parsed;
        }
      }
    } catch (_) {}
    var pruned = [];
    for (var i = 0; i < rawList.length; i++) {
      var ts = Number(rawList[i]);
      if (isFinite(ts) && ts >= cutoff && ts <= nowMs + 1000) pruned.push(ts);
    }
    memFailoverHistory = pruned;
    return pruned;
  }

  function writeFailoverHistory(list) {
    memFailoverHistory = list.slice();
    try {
      if (global.localStorage) {
        global.localStorage.setItem(AUTO_FAILOVER_HIST_KEY, JSON.stringify(memFailoverHistory));
      }
    } catch (_) {}
  }

  function canTriggerAutoFailover(nowMs) {
    if (autoFailoverInFlight) return false;
    var hist = readFailoverHistory(nowMs);
    if (hist.length >= AUTO_FAILOVER_MAX_PER_WINDOW) return false;
    if (hist.length > 0 && (nowMs - hist[hist.length - 1]) < AUTO_FAILOVER_COOLDOWN_MS) return false;
    return true;
  }

  function recordAutoFailover(nowMs) {
    var hist = readFailoverHistory(nowMs);
    hist.push(nowMs);
    writeFailoverHistory(hist);
  }

  function resetFailoverGuardForTests() {
    if (autoFailoverTimer) {
      try { clearTimeout(autoFailoverTimer); } catch (_) {}
      autoFailoverTimer = 0;
    }
    autoFailoverInFlight = false;
    memFailoverHistory = [];
    try {
      if (global.localStorage && typeof global.localStorage.removeItem === 'function') {
        global.localStorage.removeItem(AUTO_FAILOVER_HIST_KEY);
      }
    } catch (_) {}
  }

  function parseResetAtMs(rawReset) {
    if (!rawReset) return 0;
    if (typeof rawReset === 'number' && isFinite(rawReset)) {
      return rawReset > 1e12 ? Math.floor(rawReset) : Math.floor(rawReset * 1000);
    }
    if (typeof rawReset === 'string') {
      var trimmed = rawReset.trim();
      if (!trimmed) return 0;
      if (/^\d+$/.test(trimmed)) {
        var n = Number(trimmed);
        return n > 1e12 ? n : n * 1000;
      }
      var parsed = Date.parse(trimmed);
      return isFinite(parsed) && parsed > 0 ? parsed : 0;
    }
    if (typeof rawReset === 'object') {
      if (typeof rawReset.getTime === 'function') {
        var dt = rawReset.getTime();
        return isFinite(dt) && dt > 0 ? Math.floor(dt) : 0;
      }
      if (rawReset.seconds !== undefined) {
        var secs = Number(rawReset.seconds);
        if (isFinite(secs) && secs > 0) return Math.floor(secs * 1000);
      }
    }
    return 0;
  }

  function formatWindowLabel(win, groupName) {
    var w = String(win || '').trim();
    var g = String(groupName || '').trim();
    var wPretty = '';
    if (w) {
      var m = w.match(/^(\d+)([a-zA-Z]+)$/);
      if (m) wPretty = m[1] + m[2].toLowerCase() + ' limit';
      else if (/^daily$/i.test(w)) wPretty = 'Daily limit';
      else if (/^weekly$/i.test(w)) wPretty = 'Weekly limit';
      else wPretty = w;
    }
    if (g && wPretty && g.toLowerCase() !== wPretty.toLowerCase()) {
      return g + ' · ' + wPretty;
    }
    return g || wPretty || 'Quota';
  }

  function readBucketFraction(bucket) {
    if (!bucket || typeof bucket !== 'object') return -1;
    if (typeof bucket.remainingFraction === 'number' && isFinite(bucket.remainingFraction)) {
      return Math.max(0, Math.min(1, bucket.remainingFraction));
    }
    if (bucket.remaining && bucket.remaining.case === 'remainingFraction' &&
        typeof bucket.remaining.value === 'number' && isFinite(bucket.remaining.value)) {
      return Math.max(0, Math.min(1, bucket.remaining.value));
    }
    return -1;
  }

  function extractQuotaSnapshot(payload, sourceHint) {
    if (!payload || typeof payload !== 'object') return null;
    var root = payload.response || payload.userStatus || payload;
    if (!root || typeof root !== 'object') return null;

    var buckets = [];
    var nowMs = Date.now();
    var minFrac = 2;
    var earliestReset = 0;
    var detectedSource = sourceHint ? String(sourceHint) : '';

    if (Array.isArray(root.groups)) {
      if (!detectedSource) detectedSource = 'summary';
      for (var i = 0; i < root.groups.length && buckets.length < 8; i++) {
        var grp = root.groups[i];
        if (!grp || typeof grp !== 'object') continue;
        var grpBuckets = Array.isArray(grp.buckets) ? grp.buckets : [];
        for (var j = 0; j < grpBuckets.length && buckets.length < 8; j++) {
          var b = grpBuckets[j];
          if (!b || b.disabled === true) continue;
          var rem = readBucketFraction(b);
          if (rem < 0) continue;
          var win = b.window ? String(b.window).trim() : '';
          var lbl = b.displayName
            ? (grp.displayName && grp.displayName !== b.displayName ? (grp.displayName + ' · ' + b.displayName) : String(b.displayName))
            : formatWindowLabel(win, grp.displayName);
          var rAt = parseResetAtMs(b.resetTime || b.resetAtMs);
          buckets.push({
            label: String(lbl || 'Quota').trim().slice(0, 64),
            window: win.slice(0, 32),
            remainingFraction: rem,
            resetAtMs: rAt
          });
          if (rem < minFrac) minFrac = rem;
          if (rAt > nowMs && (earliestReset === 0 || rAt < earliestReset)) earliestReset = rAt;
        }
      }
    }

    if (buckets.length === 0) {
      var mConfigs = (root.cascadeModelConfigData && Array.isArray(root.cascadeModelConfigData.clientModelConfigs))
        ? root.cascadeModelConfigData.clientModelConfigs
        : (Array.isArray(root.clientModelConfigs) ? root.clientModelConfigs : null);
      if (mConfigs && mConfigs.length > 0) {
        if (!detectedSource) detectedSource = 'models';
        var seenKey = {};
        for (var k = 0; k < mConfigs.length && buckets.length < 4; k++) {
          var cfg = mConfigs[k];
          if (!cfg || cfg.disabled === true) continue;
          var qi = cfg.quotaInfo;
          if (!qi || typeof qi.remainingFraction !== 'number' || !isFinite(qi.remainingFraction)) continue;
          var frac = Math.max(0, Math.min(1, qi.remainingFraction));
          var rt = parseResetAtMs(qi.resetTime);
          var dedupeKey = Math.round(frac * 100) + ':' + rt;
          if (seenKey[dedupeKey]) continue;
          seenKey[dedupeKey] = true;
          var mLabel = String(cfg.label || 'Models quota').trim();
          buckets.push({
            label: mLabel.slice(0, 64),
            window: '',
            remainingFraction: frac,
            resetAtMs: rt
          });
          if (frac < minFrac) minFrac = frac;
          if (rt > nowMs && (earliestReset === 0 || rt < earliestReset)) earliestReset = rt;
        }
      }
    }

    if (buckets.length === 0) return null;
    return {
      updatedAtMs: nowMs,
      minRemainingFraction: minFrac > 1 ? 1 : minFrac,
      earliestResetAtMs: earliestReset,
      source: detectedSource,
      buckets: buckets
    };
  }

  function formatResetCountdown(resetAtMs) {
    if (!resetAtMs || resetAtMs <= Date.now()) return '';
    var totalMins = Math.max(1, Math.floor((resetAtMs - Date.now()) / 60000));
    var days = Math.floor(totalMins / 1440);
    var hours = Math.floor((totalMins % 1440) / 60);
    var mins = totalMins % 60;
    if (days > 0) return hours > 0 ? ('Resets in ' + days + 'd ' + hours + 'h') : ('Resets in ' + days + 'd');
    if (hours > 0) return mins > 0 ? ('Resets in ' + hours + 'h ' + mins + 'm') : ('Resets in ' + hours + 'h');
    return 'Resets in ' + mins + 'm';
  }

  function quotaBarColor(frac) {
    if (frac >= 0.5) return '#4ade80';
    if (frac >= 0.2) return '#fbbf24';
    return '#f87171';
  }

  function reportModelQuota(payload, sourceHint) {
    try {
      var snap = extractQuotaSnapshot(payload, sourceHint);
      if (!snap) return false;
      var now = Date.now();
      if (snap.source === 'models' && lastSummarySentAtMs > 0
          && (now - lastSummarySentAtMs) < SUMMARY_FRESH_MS
          && snap.minRemainingFraction > 0.001) {
        return false;
      }
      var coreSig = JSON.stringify({ b: snap.buckets, m: snap.minRemainingFraction, r: snap.earliestResetAtMs, s: snap.source });
      if (coreSig === lastQuotaSignature && (now - lastQuotaSentAtMs) < 5000) {
        return false;
      }
      var bridge = getBridge();
      var tok = getBridgeToken();
      if (!bridge || !tok || typeof bridge.saveAccountQuotaSnapshot !== 'function') return false;
      lastQuotaSignature = coreSig;
      lastQuotaSentAtMs = now;
      if (snap.source === 'summary') lastSummarySentAtMs = now;
      if (bridge.saveAccountQuotaSnapshot(tok, JSON.stringify(snap))) {
        emitAccountsUpdated();
        return true;
      }
    } catch (_) {}
    return false;
  }

  function getBridge() {
    return global.Android || global.AndroidBridge || null;
  }

  function getBridgeToken() {
    return String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
  }

  function buildProfilePayload(userStatus, authContext) {
    var email = (userStatus && typeof userStatus.email === 'string') ? userStatus.email.trim() : '';
    var name = (userStatus && typeof userStatus.name === 'string') ? userStatus.name.trim() : '';
    var avatarUrl = (userStatus && typeof userStatus.profilePictureUrl === 'string')
      ? userStatus.profilePictureUrl.trim() : '';
    var tier = '';
    if (userStatus && userStatus.userTier) {
      tier = String(userStatus.userTier.description || userStatus.userTier.name || '').trim();
    }
    var projectId = (authContext && typeof authContext.project === 'string') ? authContext.project.trim() : '';
    var location = (authContext && typeof authContext.location === 'string') ? authContext.location.trim() : '';
    var isGcpTos = Boolean(authContext && authContext.isGcpTos);
    return {
      email: email,
      name: name,
      avatarUrl: avatarUrl,
      tier: tier,
      projectId: projectId,
      location: location,
      isGcpTos: isGcpTos
    };
  }

  function parseJsonArray(raw) {
    if (!raw) return [];
    try {
      var parsed = JSON.parse(String(raw));
      return Array.isArray(parsed) ? parsed : [];
    } catch (_) {
      return [];
    }
  }

  function readSavedAccounts() {
    var bridge = getBridge();
    if (!bridge || typeof bridge.listSavedAccounts !== 'function') return [];
    return parseJsonArray(bridge.listSavedAccounts(getBridgeToken()));
  }

  function emitAccountsUpdated() {
    try {
      if (typeof global.dispatchEvent === 'function' && typeof global.CustomEvent === 'function') {
        global.dispatchEvent(new global.CustomEvent(ACCOUNTS_EVENT));
      }
    } catch (_) {}
  }

  function syncProfile(userStatus, authContext) {
    var bridge = getBridge();
    if (!bridge || typeof bridge.syncCurrentAccount !== 'function') return [];
    var payload = buildProfilePayload(userStatus, authContext);
    if (pendingSwitchSkipEmail) {
      if (Date.now() < pendingSwitchSkipUntilMs) {
        var incomingLower = payload.email ? payload.email.toLowerCase() : '';
        if (incomingLower === pendingSwitchSkipEmail) {
          return readSavedAccounts();
        }
        if (incomingLower) {
          pendingSwitchSkipEmail = '';
          pendingSwitchSkipUntilMs = 0;
        }
      } else {
        pendingSwitchSkipEmail = '';
        pendingSwitchSkipUntilMs = 0;
      }
    }
    lastOutgoingProfile = payload;
    var sig = JSON.stringify(payload);
    if (sig === lastSyncedSignature) {
      reportModelQuota(userStatus, 'models');
      return readSavedAccounts();
    }
    lastSyncedSignature = sig;
    var updated = parseJsonArray(bridge.syncCurrentAccount(getBridgeToken(), sig));
    reportModelQuota(userStatus, 'models');
    emitAccountsUpdated();
    return updated;
  }

  function initialLetter(acc) {
    var src = (acc && (acc.name || acc.email)) ? String(acc.name || acc.email).trim() : '?';
    return (src.charAt(0) || '?').toUpperCase();
  }

  function renderAvatar(React, Dgb, acc) {
    if (Dgb && acc && acc.avatarUrl) {
      return React.createElement('div', { style: { flexShrink: 0, display: 'flex' } },
        React.createElement(Dgb, { src: acc.avatarUrl, name: acc.name || acc.email, email: acc.email, size: 28 })
      );
    }
    return React.createElement('div', {
      style: {
        width: '28px',
        height: '28px',
        borderRadius: '9999px',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        fontSize: '12px',
        fontWeight: 600,
        background: 'rgba(148,163,184,0.2)',
        flexShrink: 0
      }
    }, initialLetter(acc));
  }

  function runAccountSwitch(acc, deps, setBusyId, setErrMsg, refreshList) {
    var bridge = getBridge();
    if (!bridge || typeof bridge.switchSavedAccount !== 'function') {
      if (setErrMsg) setErrMsg('Native account bridge unavailable.');
      return;
    }
    if (setErrMsg) setErrMsg('');
    if (setBusyId) setBusyId(acc.id);
    lastSyncedSignature = '';
    lastQuotaSignature = '';
    lastQuotaSentAtMs = 0;
    lastSummarySentAtMs = 0;

    var authContext = (deps.authState && deps.authState.context) ? deps.authState.context : null;
    try {
      if (!authContext && typeof deps.getStoreState === 'function') {
        var st = deps.getStoreState();
        authContext = (st && st.authState && st.authState.current && st.authState.current.context)
          ? st.authState.current.context
          : (st && st.auth ? st.auth.context : null);
      }
    } catch (_) {}
    var outgoing = buildProfilePayload(deps.userStatus, authContext);
    var prevEmail = outgoing.email ? outgoing.email.toLowerCase() : '';
    var targetEmail = acc && acc.email ? String(acc.email).trim().toLowerCase() : '';
    if (prevEmail && targetEmail && prevEmail !== targetEmail) {
      pendingSwitchSkipEmail = prevEmail;
      pendingSwitchSkipUntilMs = Date.now() + 15000;
    }

    if (typeof window.__agClearBootAuthCache === 'function') {
      try { window.__agClearBootAuthCache(); } catch (_) {}
    }

    var res = {};
    try {
      res = JSON.parse(String(bridge.switchSavedAccount(getBridgeToken(), acc.id, JSON.stringify(outgoing)) || '{}'));
    } catch (_) {
      res = { ok: false, error: 'switch_parse_error' };
    }
    if (!res || !res.ok) {
      pendingSwitchSkipEmail = '';
      pendingSwitchSkipUntilMs = 0;
      if (setBusyId) setBusyId('');
      if (setErrMsg) {
        if (res && res.error === 'token_email_mismatch') {
          setErrMsg('Saved credentials for this entry do not match its email. Remove it and sign in again via Add Account.');
        } else {
          setErrMsg('Failed to switch account: ' + (res && res.error ? res.error : 'unknown error'));
        }
      }
      return;
    }
    if (refreshList) refreshList(Array.isArray(res.accounts) ? res.accounts : readSavedAccounts());

    var refreshWork = Promise.resolve()
      .then(function () {
        if (deps.authService && typeof deps.authService.checkCurrentAuthStatus === 'function') {
          return deps.authService.checkCurrentAuthStatus();
        }
      })
      .then(function () {
        if (typeof deps.refreshUserStatus === 'function') {
          return deps.refreshUserStatus();
        }
      });

    var refreshTimer = 0;
    var refreshOutcome = Promise.race([
      refreshWork.then(
        function () {
          if (refreshTimer) { clearTimeout(refreshTimer); refreshTimer = 0; }
          return { timedOut: false };
        },
        function (err) {
          if (refreshTimer) { clearTimeout(refreshTimer); refreshTimer = 0; }
          throw err;
        }
      ),
      new Promise(function (resolve) {
        refreshTimer = setTimeout(function () {
          refreshTimer = 0;
          resolve({ timedOut: true });
        }, 4000);
      })
    ]);

    refreshOutcome
      .then(function (outcome) {
        if (setBusyId) setBusyId('');
        emitAccountsUpdated();
        var needsRestart = Boolean(outcome && outcome.timedOut) || typeof deps.getStoreState !== 'function';
        if (!needsRestart) {
          try {
            var postState = deps.getStoreState();
            var liveEmail = postState && postState.userStatus && postState.userStatus.email
              ? String(postState.userStatus.email).trim().toLowerCase()
              : '';
            var postCtx = (postState && postState.authState && postState.authState.current && postState.authState.current.context)
              ? postState.authState.current.context
              : (postState && postState.auth ? postState.auth.context : null);
            var liveProject = postCtx && postCtx.project ? String(postCtx.project).trim() : '';
            var targetProject = acc && acc.projectId ? String(acc.projectId).trim() : '';
            if (!targetEmail || !liveEmail || liveEmail !== targetEmail) {
              needsRestart = true;
            } else if (prevEmail && prevEmail === targetEmail) {
              needsRestart = true;
            } else if (targetProject && liveProject && liveProject !== targetProject) {
              needsRestart = true;
            }
          } catch (_) {
            needsRestart = true;
          }
        }
        if (needsRestart && typeof bridge.restartCoreForAccountSwitch === 'function') {
          var restarted = bridge.restartCoreForAccountSwitch(getBridgeToken());
          if (restarted === false && setErrMsg) {
            setErrMsg('Account token updated, but core restart could not be scheduled.');
          }
        }
      })
      .catch(function () {
        if (setBusyId) setBusyId('');
        if (typeof bridge.restartCoreForAccountSwitch === 'function') {
          var restarted = bridge.restartCoreForAccountSwitch(getBridgeToken());
          if (restarted === false && setErrMsg) {
            setErrMsg('Account token updated, but core restart could not be scheduled.');
          }
        }
      });
  }

  function AccountsListBody(props) {
    var deps = props.deps;
    var React = deps.React;
    var PU = deps.PU;
    var NU = deps.NU;
    var OU = deps.OU;
    var BI = deps.BI;
    var Dgb = deps.Dgb;
    var eE = deps.eE;

    var useState = React.useState;
    var useEffect = React.useEffect;

    var _listState = useState(function () { return readSavedAccounts(); });
    var accounts = _listState[0];
    var setAccounts = _listState[1];

    var _busyState = useState('');
    var busyId = _busyState[0];
    var setBusyId = _busyState[1];

    var _errState = useState('');
    var errMsg = _errState[0];
    var setErrMsg = _errState[1];

    var _afState = useState(function () { return isAutoFailoverEnabled(); });
    var autoFailover = _afState[0];
    var setAutoFailover = _afState[1];

    var _qrState = useState(function () {
      var bridge = getBridge();
      var tok = getBridgeToken();
      if (bridge && tok && typeof bridge.isQuotaResetNotifyEnabled === 'function') {
        try { return bridge.isQuotaResetNotifyEnabled(tok) !== false; } catch (_) {}
      }
      return true;
    });
    var quotaResetNotify = _qrState[0];
    var setQuotaResetNotify = _qrState[1];

    useEffect(function () {
      if (deps.userStatus && deps.userStatus.email) {
        var authCtx = deps.authState && deps.authState.context ? deps.authState.context : null;
        setAccounts(syncProfile(deps.userStatus, authCtx));
      } else {
        setAccounts(readSavedAccounts());
      }
      function onUpdated() {
        setAccounts(readSavedAccounts());
        setAutoFailover(isAutoFailoverEnabled());
      }
      var skippedTick = false;
      var timerId = typeof global.setInterval === 'function'
        ? global.setInterval(function () {
          if (global.document && global.document.hidden) {
            skippedTick = true;
            return;
          }
          skippedTick = false;
          setAccounts(readSavedAccounts());
        }, 60000)
        : 0;
      function onVisChange() {
        if (skippedTick && global.document && !global.document.hidden) {
          skippedTick = false;
          setAccounts(readSavedAccounts());
        }
      }
      if (global.document && typeof global.document.addEventListener === 'function') {
        global.document.addEventListener('visibilitychange', onVisChange);
      }
      if (typeof global.addEventListener === 'function') {
        global.addEventListener(ACCOUNTS_EVENT, onUpdated);
        return function () {
          if (timerId && typeof global.clearInterval === 'function') global.clearInterval(timerId);
          if (global.document && typeof global.document.removeEventListener === 'function') {
            global.document.removeEventListener('visibilitychange', onVisChange);
          }
          if (typeof global.removeEventListener === 'function') {
            global.removeEventListener(ACCOUNTS_EVENT, onUpdated);
          }
        };
      }
      return function () {
        if (timerId && typeof global.clearInterval === 'function') global.clearInterval(timerId);
        if (global.document && typeof global.document.removeEventListener === 'function') {
          global.document.removeEventListener('visibilitychange', onVisChange);
        }
      };
    }, [deps.userStatus && deps.userStatus.email, deps.userStatus && deps.userStatus.userTier && deps.userStatus.userTier.description]);

    var isRc = Boolean(deps.isRemoteControl);

    var rows = accounts.map(function (acc) {
      var titleText = acc.name || acc.email || acc.id;
      var descParts = [];
      if (acc.email && acc.email !== titleText) descParts.push(acc.email);
      if (acc.tier) descParts.push(acc.tier);
      if (acc.projectId) descParts.push('Project: ' + acc.projectId);
      var descText = descParts.join(' · ') || 'Saved standalone session';

      var badges = [];
      var actions = [];
      if (acc.active) {
        badges.push(React.createElement('span', {
          key: 'active-badge',
          style: {
            fontSize: '11px',
            fontWeight: 600,
            padding: '2px 8px',
            borderRadius: '9999px',
            background: 'rgba(34,197,94,0.16)',
            color: '#4ade80',
            whiteSpace: 'nowrap',
            lineHeight: 1.2
          }
        }, 'Active'));
      } else {
        if (acc.bestAvailable) {
          badges.push(React.createElement('span', {
            key: 'best-badge',
            style: {
              fontSize: '11px',
              fontWeight: 600,
              padding: '2px 8px',
              borderRadius: '9999px',
              background: 'rgba(59,130,246,0.18)',
              color: '#60a5fa',
              whiteSpace: 'nowrap',
              lineHeight: 1.2
            }
          }, 'Best available'));
        }
        if (acc.healthy === false) {
          var cdTxt = formatResetCountdown(acc.quotaLimitedUntilMs || (acc.quotaSnapshot && acc.quotaSnapshot.earliestResetAtMs) || 0);
          badges.push(React.createElement('span', {
            key: 'quota-badge',
            style: {
              fontSize: '11px',
              fontWeight: 600,
              padding: '2px 8px',
              borderRadius: '9999px',
              background: 'rgba(245,158,11,0.18)',
              color: '#fbbf24',
              whiteSpace: 'nowrap',
              lineHeight: 1.2
            }
          }, cdTxt ? ('Cooldown · ' + cdTxt) : 'Cooldown'));
        }
        actions.push(React.createElement(BI, {
          key: 'switch-btn',
          variant: 'secondary',
          size: 'sm',
          disabled: isRc || Boolean(busyId),
          onClick: function () { runAccountSwitch(acc, deps, setBusyId, setErrMsg, setAccounts); }
        }, busyId === acc.id && eE ? React.createElement(eE, { size: 14 }) : (busyId === acc.id ? 'Switching...' : 'Switch')));
      }
      actions.push(React.createElement(BI, {
        key: 'rm-btn',
        variant: 'secondary',
        size: 'sm',
        disabled: isRc || Boolean(busyId),
        onClick: function () {
          var bridge = getBridge();
          if (bridge && typeof bridge.removeSavedAccount === 'function') {
            setAccounts(parseJsonArray(bridge.removeSavedAccount(getBridgeToken(), acc.id)));
            emitAccountsUpdated();
          }
        }
      }, 'Remove'));

      var barNodes = null;
      var qSnap = acc.quotaSnapshot;
      if (qSnap && ((Array.isArray(qSnap.buckets) && qSnap.buckets.length > 0) ||
          (typeof qSnap.effectiveRemaining === 'number' && qSnap.effectiveRemaining >= 0))) {
        var bucketList = (Array.isArray(qSnap.buckets) && qSnap.buckets.length > 0)
          ? qSnap.buckets.slice(0, 4)
          : [{ label: 'Quota', remainingFraction: qSnap.effectiveRemaining, resetAtMs: qSnap.earliestResetAtMs || 0 }];
        barNodes = bucketList.map(function (b, idx) {
          var pct = Math.round(Math.max(0, Math.min(1, b.remainingFraction || 0)) * 100);
          var resetTxt = formatResetCountdown(b.resetAtMs || qSnap.earliestResetAtMs || 0);
          var barColor = quotaBarColor(b.remainingFraction || 0);
          return React.createElement('div', {
            key: 'qbar-' + idx,
            style: { display: 'flex', flexDirection: 'column', gap: '3px', width: '100%' }
          },
            React.createElement('div', {
              style: {
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'baseline',
                gap: '8px',
                fontSize: '11px',
                lineHeight: 1.35,
                opacity: 0.85,
                width: '100%'
              }
            },
              React.createElement('span', { style: { minWidth: 0, flex: '1 1 auto', overflowWrap: 'break-word' } }, (b.label || 'Quota') + ' (' + pct + '%)'),
              resetTxt ? React.createElement('span', { style: { opacity: 0.75, whiteSpace: 'nowrap', flexShrink: 0 } }, resetTxt) : null
            ),
            React.createElement('div', {
              style: {
                width: '100%',
                height: '4px',
                borderRadius: '9999px',
                background: 'rgba(148,163,184,0.22)',
                overflow: 'hidden'
              }
            }, React.createElement('div', {
              style: {
                height: '100%',
                width: pct + '%',
                borderRadius: '9999px',
                background: barColor
              }
            }))
          );
        });
      }

      return React.createElement('div', {
        key: acc.id,
        'data-ag-account-row': 'true',
        style: {
          padding: '12px',
          width: '100%',
          display: 'flex',
          flexDirection: 'column',
          gap: '8px',
          boxSizing: 'border-box'
        }
      },
        React.createElement('div', {
          style: {
            display: 'flex',
            alignItems: 'flex-start',
            justifyContent: 'space-between',
            gap: '8px',
            flexWrap: 'wrap',
            width: '100%',
            minWidth: 0
          }
        },
          React.createElement('div', {
            style: {
              display: 'flex',
              alignItems: 'center',
              gap: '10px',
              minWidth: '150px',
              flex: '1 1 160px'
            }
          },
            renderAvatar(React, Dgb, acc),
            React.createElement('div', {
              style: {
                display: 'flex',
                flexDirection: 'column',
                minWidth: 0,
                flex: '1 1 auto',
                gap: '2px'
              }
            },
              React.createElement('div', {
                style: {
                  fontWeight: 500,
                  fontSize: '14px',
                  lineHeight: 1.3,
                  overflowWrap: 'anywhere',
                  minWidth: 0
                }
              }, titleText),
              React.createElement('div', {
                style: {
                  fontSize: '12px',
                  lineHeight: 1.35,
                  opacity: 0.72,
                  overflowWrap: 'anywhere',
                  minWidth: 0
                }
              }, descText)
            )
          ),
          React.createElement('div', {
            style: {
              display: 'flex',
              alignItems: 'center',
              gap: '6px',
              flexShrink: 0,
              marginLeft: 'auto'
            }
          }, actions)
        ),
        badges.length > 0 ? React.createElement('div', {
          style: {
            display: 'flex',
            alignItems: 'center',
            gap: '6px',
            flexWrap: 'wrap',
            width: '100%'
          }
        }, badges) : null,
        barNodes && barNodes.length > 0 ? React.createElement('div', {
          style: {
            display: 'flex',
            flexDirection: 'column',
            gap: '6px',
            width: '100%',
            marginTop: '2px'
          }
        }, barNodes) : null
      );
    });

    if (rows.length === 0) {
      rows.push(React.createElement(OU, {
        key: 'empty',
        label: 'No saved accounts yet',
        description: 'Sign in with a Google account and it will automatically appear here for instant switching.'
      }));
    }

    rows.push(React.createElement(OU, {
      key: 'add-account',
      label: 'Add Google account',
      description: isRc ? 'Sign in on the local device to add accounts.' : 'Open browser sign-in to add another account into the vault.',
      rightElement: React.createElement(BI, {
        variant: 'primary',
        size: 'sm',
        disabled: isRc || Boolean(busyId) || !(deps.authService && typeof deps.authService.showLoginFlow === 'function'),
        onClick: function () {
          if (typeof deps.closeSettings === 'function') deps.closeSettings();
          if (deps.authService && typeof deps.authService.showLoginFlow === 'function') {
            deps.authService.showLoginFlow();
          }
        }
      }, 'Add Account')
    }));

    if (errMsg) {
      rows.push(React.createElement(OU, {
        key: 'err',
        label: React.createElement('span', { style: { color: '#f87171' } }, errMsg)
      }));
    }

    rows.push(React.createElement(OU, {
      key: 'auto-failover-toggle',
      label: 'Auto-switch on quota limit',
      description: 'Automatically switch to the next healthy account on HTTP 429 or quota exhaustion.',
      rightElement: React.createElement(BI, {
        variant: autoFailover ? 'primary' : 'secondary',
        size: 'sm',
        disabled: isRc,
        onClick: function () {
          var next = !autoFailover;
          setAutoFailoverEnabled(next);
          setAutoFailover(next);
        }
      }, autoFailover ? 'On' : 'Off')
    }));

    rows.push(React.createElement(OU, {
      key: 'quota-reset-notify-toggle',
      label: 'Quota reset notifications',
      description: 'Notify when an exhausted account’s quota refreshes.',
      rightElement: React.createElement(BI, {
        variant: quotaResetNotify ? 'primary' : 'secondary',
        size: 'sm',
        disabled: isRc,
        onClick: function () {
          var next = !quotaResetNotify;
          var bridge = getBridge();
          var tok = getBridgeToken();
          if (bridge && tok && typeof bridge.setQuotaResetNotifyEnabled === 'function') {
            try { bridge.setQuotaResetNotifyEnabled(tok, next); } catch (_) {}
          }
          setQuotaResetNotify(next);
        }
      }, quotaResetNotify ? 'On' : 'Off')
    }));

    return React.createElement(PU, { title: props.sectionTitle || 'Saved Accounts' },
      React.createElement(NU, null, rows)
    );
  }

  function renderSection(deps) {
    if (!deps || !deps.React || !deps.PU || !deps.NU || !deps.OU || !deps.BI) return null;
    return deps.React.createElement(AccountsListBody, { deps: deps, sectionTitle: 'Saved Accounts' });
  }

  function renderScreen(deps) {
    if (!deps || !deps.React || !deps.LU) return null;
    return deps.React.createElement(deps.LU, {
      title: 'Accounts',
      description: 'Switch between saved Antigravity accounts without re-authenticating.'
    }, renderSection(deps));
  }

  function showQuotaSwitchBanner(alt) {
    try {
      var doc = global.document;
      if (!doc || !doc.body || !alt || !alt.id) return;
      var existing = doc.getElementById('ag-quota-banner');
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
      var banner = doc.createElement('div');
      banner.id = 'ag-quota-banner';
      banner.style.cssText =
        'position:fixed;top:max(14px, var(--agy-inset-top, 14px));left:50%;transform:translateX(-50%);' +
        'z-index:2147483006;display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:999px;' +
        'background:rgba(24,24,27,0.95);color:#f8fafc;border:1px solid rgba(251,191,36,0.45);' +
        'box-shadow:0 8px 24px rgba(0,0,0,0.4);font:500 12px/1.2 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;max-width:92vw;';
      var lbl = doc.createElement('span');
      lbl.textContent = 'Quota reached';
      lbl.style.color = '#fbbf24';
      var btn = doc.createElement('button');
      btn.type = 'button';
      btn.textContent = 'Switch to ' + (alt.email || alt.name || 'next account');
      btn.style.cssText =
        'border:0;border-radius:999px;padding:4px 10px;background:#2563eb;color:#fff;font:600 11px/1.2 sans-serif;cursor:pointer;';
      btn.onclick = function () {
        btn.disabled = true;
        btn.textContent = 'Switching...';
        if (typeof global.__agClearBootAuthCache === 'function') {
          try { global.__agClearBootAuthCache(); } catch (_) {}
        }
        lastSyncedSignature = '';
        lastQuotaSignature = '';
        lastQuotaSentAtMs = 0;
        lastSummarySentAtMs = 0;
        var bridge = getBridge();
        if (bridge && typeof bridge.switchSavedAccount === 'function') {
          var res = JSON.parse(String(bridge.switchSavedAccount(
            getBridgeToken(), alt.id, JSON.stringify(lastOutgoingProfile || {})) || '{}'));
          if (res && res.ok && typeof bridge.restartCoreForAccountSwitch === 'function') {
            bridge.restartCoreForAccountSwitch(getBridgeToken());
          }
        }
        if (banner.parentNode) banner.parentNode.removeChild(banner);
      };
      var closeBtn = doc.createElement('button');
      closeBtn.type = 'button';
      closeBtn.textContent = '×';
      closeBtn.style.cssText = 'border:0;background:transparent;color:#94a3b8;font-size:15px;cursor:pointer;padding:0 4px;';
      closeBtn.onclick = function () {
        if (banner.parentNode) banner.parentNode.removeChild(banner);
      };
      banner.appendChild(lbl);
      banner.appendChild(btn);
      banner.appendChild(closeBtn);
      doc.body.appendChild(banner);
    } catch (_) {}
  }

  function showAutoFailoverBanner(alt, delayMs) {
    try {
      var doc = global.document;
      if (!doc || !doc.body || !alt || !alt.id) return;
      if (autoFailoverTimer) {
        try { clearTimeout(autoFailoverTimer); } catch (_) {}
        autoFailoverTimer = 0;
      }
      var existing = doc.getElementById('ag-quota-banner');
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
      var banner = doc.createElement('div');
      banner.id = 'ag-quota-banner';
      banner.setAttribute('data-auto-failover', 'true');
      banner.style.cssText =
        'position:fixed;top:max(14px, var(--agy-inset-top, 14px));left:50%;transform:translateX(-50%);' +
        'z-index:2147483006;display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:999px;' +
        'background:rgba(24,24,27,0.95);color:#f8fafc;border:1px solid rgba(251,191,36,0.45);' +
        'box-shadow:0 8px 24px rgba(0,0,0,0.4);font:500 12px/1.2 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;max-width:92vw;';
      var lbl = doc.createElement('span');
      lbl.textContent = 'Quota reached · ' + (alt.email || alt.name || 'next account');
      lbl.style.color = '#fbbf24';
      var done = false;
      function performSwitch() {
        if (done) return;
        done = true;
        if (autoFailoverTimer) {
          try { clearTimeout(autoFailoverTimer); } catch (_) {}
          autoFailoverTimer = 0;
        }
        if (banner.parentNode) banner.parentNode.removeChild(banner);
        recordAutoFailover(Date.now());
        if (typeof global.__agClearBootAuthCache === 'function') {
          try { global.__agClearBootAuthCache(); } catch (_) {}
        }
        lastSyncedSignature = '';
        lastQuotaSignature = '';
        lastQuotaSentAtMs = 0;
        lastSummarySentAtMs = 0;
        try {
          var bridge = getBridge();
          if (bridge && typeof bridge.switchSavedAccount === 'function') {
            var res = JSON.parse(String(bridge.switchSavedAccount(
              getBridgeToken(), alt.id, JSON.stringify(lastOutgoingProfile || {})) || '{}'));
            if (res && res.ok && typeof bridge.restartCoreForAccountSwitch === 'function') {
              bridge.restartCoreForAccountSwitch(getBridgeToken());
            }
          }
        } finally {
          autoFailoverInFlight = false;
        }
      }
      var switchBtn = doc.createElement('button');
      switchBtn.type = 'button';
      switchBtn.setAttribute('data-action', 'switch-now');
      switchBtn.textContent = 'Switch now';
      switchBtn.style.cssText =
        'border:0;border-radius:999px;padding:4px 10px;background:#2563eb;color:#fff;font:600 11px/1.2 sans-serif;cursor:pointer;';
      switchBtn.onclick = function () {
        switchBtn.disabled = true;
        switchBtn.textContent = 'Switching...';
        performSwitch();
      };
      var cancelBtn = doc.createElement('button');
      cancelBtn.type = 'button';
      cancelBtn.setAttribute('data-action', 'cancel');
      cancelBtn.textContent = 'Cancel';
      cancelBtn.style.cssText = 'border:0;background:transparent;color:#94a3b8;font:600 11px/1.2 sans-serif;cursor:pointer;padding:2px 6px;';
      cancelBtn.onclick = function () {
        done = true;
        if (autoFailoverTimer) {
          try { clearTimeout(autoFailoverTimer); } catch (_) {}
          autoFailoverTimer = 0;
        }
        autoFailoverInFlight = false;
        if (banner.parentNode) banner.parentNode.removeChild(banner);
      };
      banner.appendChild(lbl);
      banner.appendChild(switchBtn);
      banner.appendChild(cancelBtn);
      doc.body.appendChild(banner);
      var waitMs = Math.max(0, typeof delayMs === 'number' ? delayMs : AUTO_FAILOVER_DEFAULT_DELAY_MS);
      autoFailoverTimer = setTimeout(performSwitch, waitMs);
    } catch (_) {
      autoFailoverInFlight = false;
    }
  }

  function showQuotaExhaustedNotice(resetAtMs, modelName) {
    try {
      var doc = global.document;
      if (!doc || !doc.body) return;
      var existing = doc.getElementById('ag-quota-banner');
      if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
      var banner = doc.createElement('div');
      banner.id = 'ag-quota-banner';
      banner.style.cssText =
        'position:fixed;top:max(14px, var(--agy-inset-top, 14px));left:50%;transform:translateX(-50%);' +
        'z-index:2147483006;display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:999px;' +
        'background:rgba(24,24,27,0.95);color:#f8fafc;border:1px solid rgba(248,113,113,0.45);' +
        'box-shadow:0 8px 24px rgba(0,0,0,0.4);font:500 12px/1.2 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;max-width:92vw;';
      var cd = formatResetCountdown(resetAtMs);
      var lbl = doc.createElement('span');
      lbl.textContent = (modelName ? (modelName + ': ') : '') + 'Quota exhausted' + (cd ? (' · ' + cd) : '') + ' · No other healthy account';
      lbl.style.color = '#fca5a5';
      var closeBtn = doc.createElement('button');
      closeBtn.type = 'button';
      closeBtn.textContent = '×';
      closeBtn.style.cssText = 'border:0;background:transparent;color:#94a3b8;font-size:15px;cursor:pointer;padding:0 4px;';
      closeBtn.onclick = function () {
        if (banner.parentNode) banner.parentNode.removeChild(banner);
      };
      banner.appendChild(lbl);
      banner.appendChild(closeBtn);
      doc.body.appendChild(banner);
    } catch (_) {}
  }

  function hasHandledQuotaError(key) {
    var list = memHandledErrors;
    try {
      if (global.localStorage) {
        var raw = global.localStorage.getItem(HANDLED_QUOTA_ERR_KEY);
        if (raw) {
          var parsed = JSON.parse(raw);
          if (Array.isArray(parsed)) list = parsed;
        }
      }
    } catch (_) {}
    memHandledErrors = list;
    return list.indexOf(key) !== -1;
  }

  function markHandledQuotaError(key) {
    var list = memHandledErrors.slice();
    if (list.indexOf(key) !== -1) return;
    list.push(key);
    if (list.length > 32) list = list.slice(list.length - 32);
    memHandledErrors = list;
    try {
      if (global.localStorage) {
        global.localStorage.setItem(HANDLED_QUOTA_ERR_KEY, JSON.stringify(list));
      }
    } catch (_) {}
  }

  global.__agMarkActiveTrajectory = function (trajectoryId) {
    if (!trajectoryId || !activeTrajectories) return;
    activeTrajectories.set(String(trajectoryId), Date.now());
    if (activeTrajectories.size > 64) {
      activeTrajectories.delete(activeTrajectories.keys().next().value);
    }
  };

  global.__agOnTrajectoryQuotaError = function (info) {
    try {
      if (!info || info.quotaRefilled) return;
      var now = Date.now();
      var resetAtMs = parseResetAtMs(info.resetTimestamp);
      if (resetAtMs > 0 && resetAtMs <= now) return;
      var key = [
        String(info.email || '').toLowerCase(),
        String(info.trajectoryId || ''),
        String(info.stepIndex || ''),
        String(resetAtMs || info.kind || '')
      ].join('|');
      if (hasHandledQuotaError(key)) return;
      markHandledQuotaError(key);

      var retryAfterMs = resetAtMs > now ? (resetAtMs - now) : 0;
      var tid = info.trajectoryId ? String(info.trajectoryId) : '';
      var isLive = Boolean((tid && activeTrajectories && activeTrajectories.has(tid))
        || (lastUserTurnAtMs > 0 && (now - lastUserTurnAtMs) < 15 * 60 * 1000));

      if (isLive) {
        global.__agQuotaDetected({
          code: info.kind || 'resource_exhausted',
          modelName: info.modelName || '',
          resetAtMs: resetAtMs,
          retryAfterMs: retryAfterMs
        });
        return;
      }

      var bridge = getBridge();
      var tok = getBridgeToken();
      if (!bridge || !tok) return;
      var cooldownMs = retryAfterMs > 0 ? retryAfterMs : (15 * 60 * 1000);
      if (typeof bridge.markAccountQuotaLimitedWithLabel === 'function') {
        bridge.markAccountQuotaLimitedWithLabel(tok, '', cooldownMs, String(info.kind || 'quota_exceeded'), String(info.modelName || ''));
        emitAccountsUpdated();
      } else if (typeof bridge.markAccountQuotaLimited === 'function') {
        bridge.markAccountQuotaLimited(tok, '', cooldownMs, String(info.kind || 'quota_exceeded'));
        emitAccountsUpdated();
      }
      if (typeof bridge.getRecommendedSwitchAccount === 'function') {
        var alt = JSON.parse(String(bridge.getRecommendedSwitchAccount(tok) || '{}'));
        if (alt && alt.id) showQuotaSwitchBanner(alt);
      }
    } catch (_) {}
  };

  global.__agQuotaDetected = function (info) {
    try {
      var bridge = getBridge();
      var tok = getBridgeToken();
      if (!bridge || !tok) return;
      var now = Date.now();
      var code = info && info.code ? String(info.code) : 'resource_exhausted';
      var modelName = info && info.modelName ? String(info.modelName) : '';
      var resetAtMs = info && typeof info.resetAtMs === 'number' && info.resetAtMs > now ? info.resetAtMs : 0;
      var cooldownMs = resetAtMs > now
        ? (resetAtMs - now)
        : ((info && typeof info.retryAfterMs === 'number' && info.retryAfterMs > 0)
          ? info.retryAfterMs
          : (15 * 60 * 1000));
      if (typeof bridge.markAccountQuotaLimitedWithLabel === 'function') {
        bridge.markAccountQuotaLimitedWithLabel(tok, '', cooldownMs, code, modelName);
        emitAccountsUpdated();
      } else if (typeof bridge.markAccountQuotaLimited === 'function') {
        bridge.markAccountQuotaLimited(tok, '', cooldownMs, code);
        emitAccountsUpdated();
      }
      if (typeof bridge.getRecommendedSwitchAccount === 'function') {
        var raw = bridge.getRecommendedSwitchAccount(tok);
        var alt = JSON.parse(String(raw || '{}'));
        if (alt && alt.id) {
          if (isAutoFailoverEnabled() && canTriggerAutoFailover(Date.now())) {
            autoFailoverInFlight = true;
            var delayMs = (info && typeof info.autoDelayMs === 'number')
              ? info.autoDelayMs
              : AUTO_FAILOVER_DEFAULT_DELAY_MS;
            showAutoFailoverBanner(alt, delayMs);
          } else {
            showQuotaSwitchBanner(alt);
          }
        } else {
          showQuotaExhaustedNotice(resetAtMs || (now + cooldownMs), modelName);
        }
      }
    } catch (_) {}
  };

  global.__agReportModelQuota = reportModelQuota;

  global.__agAccountSwitcher = {
    syncProfile: syncProfile,
    renderSection: renderSection,
    renderScreen: renderScreen,
    listAccounts: readSavedAccounts,
    extractQuotaSnapshot: extractQuotaSnapshot,
    isAutoFailoverEnabled: isAutoFailoverEnabled,
    setAutoFailoverEnabled: setAutoFailoverEnabled,
    resetFailoverGuardForTests: resetFailoverGuardForTests
  };
}
