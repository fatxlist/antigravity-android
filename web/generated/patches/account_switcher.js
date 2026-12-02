(function(){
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
  var lastQuotaSignature = '';
  var lastQuotaSentAtMs = 0;
  var ACCOUNTS_EVENT = 'ag:accounts-updated';
  var AUTO_FAILOVER_KEY = 'ag_auto_account_failover';
  var AUTO_FAILOVER_HIST_KEY = 'ag_auto_failover_history';
  var AUTO_FAILOVER_COOLDOWN_MS = 45 * 1000;
  var AUTO_FAILOVER_WINDOW_MS = 5 * 60 * 1000;
  var AUTO_FAILOVER_MAX_PER_WINDOW = 3;
  var AUTO_FAILOVER_DEFAULT_DELAY_MS = 3500;
  var ag_auto_account_failover = true;
  var autoFailoverInFlight = false;
  var autoFailoverTimer = 0;
  var memFailoverHistory = [];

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
    if (typeof rawReset === 'object' && rawReset.seconds !== undefined) {
      var secs = Number(rawReset.seconds);
      if (isFinite(secs) && secs > 0) return Math.floor(secs * 1000);
    }
    return 0;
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

  function extractQuotaSnapshot(payload) {
    if (!payload || typeof payload !== 'object') return null;
    var root = payload.response || payload.userStatus || payload;
    if (!root || typeof root !== 'object') return null;

    var buckets = [];
    var nowMs = Date.now();
    var minFrac = 2;
    var earliestReset = 0;

    if (Array.isArray(root.groups)) {
      for (var i = 0; i < root.groups.length && buckets.length < 6; i++) {
        var grp = root.groups[i];
        if (!grp || typeof grp !== 'object') continue;
        var grpBuckets = Array.isArray(grp.buckets) ? grp.buckets : [];
        for (var j = 0; j < grpBuckets.length && buckets.length < 6; j++) {
          var b = grpBuckets[j];
          var rem = readBucketFraction(b);
          if (rem < 0) continue;
          var win = b.window ? String(b.window).trim() : '';
          var lbl = String(b.displayName || grp.displayName || win || 'Quota').trim();
          var rAt = parseResetAtMs(b.resetTime || b.resetAtMs);
          buckets.push({
            label: lbl.slice(0, 64),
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
        var cfgMin = 2;
        var cfgReset = 0;
        var foundCfg = false;
        for (var k = 0; k < mConfigs.length; k++) {
          var cfg = mConfigs[k];
          var qi = cfg && cfg.quotaInfo;
          if (!qi || typeof qi.remainingFraction !== 'number' || !isFinite(qi.remainingFraction)) continue;
          var frac = Math.max(0, Math.min(1, qi.remainingFraction));
          var rt = parseResetAtMs(qi.resetTime);
          foundCfg = true;
          if (frac < cfgMin) cfgMin = frac;
          if (rt > nowMs && (cfgReset === 0 || rt < cfgReset)) cfgReset = rt;
        }
        if (foundCfg) {
          buckets.push({
            label: 'Models quota',
            window: '',
            remainingFraction: cfgMin,
            resetAtMs: cfgReset
          });
          minFrac = cfgMin;
          earliestReset = cfgReset;
        }
      }
    }

    if (buckets.length === 0) return null;
    return {
      updatedAtMs: nowMs,
      minRemainingFraction: minFrac > 1 ? 1 : minFrac,
      earliestResetAtMs: earliestReset,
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

  function reportModelQuota(payload) {
    try {
      var snap = extractQuotaSnapshot(payload);
      if (!snap) return false;
      var coreSig = JSON.stringify({ b: snap.buckets, m: snap.minRemainingFraction, r: snap.earliestResetAtMs });
      var now = Date.now();
      if (coreSig === lastQuotaSignature && (now - lastQuotaSentAtMs) < 5000) {
        return false;
      }
      if (coreSig !== lastQuotaSignature && (now - lastQuotaSentAtMs) < 1200 && lastQuotaSentAtMs > 0) {
        // Still allow updated values after 1.2s without flooding JNI
      }
      var bridge = getBridge();
      var tok = getBridgeToken();
      if (!bridge || !tok || typeof bridge.saveAccountQuotaSnapshot !== 'function') return false;
      lastQuotaSignature = coreSig;
      lastQuotaSentAtMs = now;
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
    var sig = JSON.stringify(payload);
    if (sig === lastSyncedSignature) {
      return readSavedAccounts();
    }
    lastSyncedSignature = sig;
    var updated = parseJsonArray(bridge.syncCurrentAccount(getBridgeToken(), sig));
    reportModelQuota(userStatus);
    emitAccountsUpdated();
    return updated;
  }

  function initialLetter(acc) {
    var src = (acc && (acc.name || acc.email)) ? String(acc.name || acc.email).trim() : '?';
    return (src.charAt(0) || '?').toUpperCase();
  }

  function renderAvatar(React, Dgb, acc) {
    if (Dgb && acc && acc.avatarUrl) {
      return React.createElement(Dgb, { src: acc.avatarUrl, name: acc.name || acc.email, email: acc.email, size: 28 });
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

    var authContext = null;
    try {
      if (typeof deps.getStoreState === 'function') {
        var st = deps.getStoreState();
        authContext = st && st.auth ? st.auth.context : null;
      }
    } catch (_) {}
    var outgoing = buildProfilePayload(deps.userStatus, authContext);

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
      if (setBusyId) setBusyId('');
      if (setErrMsg) setErrMsg('Failed to switch account: ' + (res && res.error ? res.error : 'unknown error'));
      return;
    }
    if (refreshList) refreshList(Array.isArray(res.accounts) ? res.accounts : readSavedAccounts());

    Promise.resolve()
      .then(function () {
        if (deps.authService && typeof deps.authService.checkCurrentAuthStatus === 'function') {
          return deps.authService.checkCurrentAuthStatus();
        }
      })
      .then(function () {
        if (typeof deps.refreshUserStatus === 'function') {
          return deps.refreshUserStatus();
        }
      })
      .then(function () {
        if (setBusyId) setBusyId('');
        emitAccountsUpdated();
        if (typeof deps.getStoreState === 'function' && acc.email) {
          try {
            var postState = deps.getStoreState();
            var liveEmail = postState && postState.userStatus && postState.userStatus.email
              ? String(postState.userStatus.email).trim().toLowerCase()
              : '';
            if (liveEmail && liveEmail !== String(acc.email).trim().toLowerCase()) {
              if (typeof bridge.restartCoreForAccountSwitch === 'function') {
                bridge.restartCoreForAccountSwitch(getBridgeToken());
              }
            }
          } catch (_) {}
        }
      })
      .catch(function () {
        if (setBusyId) setBusyId('');
        if (typeof bridge.restartCoreForAccountSwitch === 'function') {
          bridge.restartCoreForAccountSwitch(getBridgeToken());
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
      if (typeof global.addEventListener === 'function') {
        global.addEventListener(ACCOUNTS_EVENT, onUpdated);
        return function () {
          if (typeof global.removeEventListener === 'function') {
            global.removeEventListener(ACCOUNTS_EVENT, onUpdated);
          }
        };
      }
    }, [deps.userStatus && deps.userStatus.email, deps.userStatus && deps.userStatus.userTier && deps.userStatus.userTier.description]);

    var isRc = Boolean(deps.isRemoteControl);

    var rows = accounts.map(function (acc) {
      var titleText = acc.name || acc.email || acc.id;
      var descParts = [];
      if (acc.email && acc.email !== titleText) descParts.push(acc.email);
      if (acc.tier) descParts.push(acc.tier);
      if (acc.projectId) descParts.push('Project: ' + acc.projectId);
      var descText = descParts.join(' · ') || 'Saved standalone session';

      var actions = [];
      if (acc.active) {
        actions.push(React.createElement('span', {
          key: 'active-badge',
          style: {
            fontSize: '11px',
            fontWeight: 600,
            padding: '2px 8px',
            borderRadius: '9999px',
            background: 'rgba(34,197,94,0.16)',
            color: '#4ade80'
          }
        }, 'Active'));
      } else {
        if (acc.bestAvailable) {
          actions.push(React.createElement('span', {
            key: 'best-badge',
            style: {
              fontSize: '11px',
              fontWeight: 600,
              padding: '2px 8px',
              borderRadius: '9999px',
              background: 'rgba(59,130,246,0.18)',
              color: '#60a5fa'
            }
          }, 'Best available'));
        }
        if (acc.healthy === false) {
          actions.push(React.createElement('span', {
            key: 'quota-badge',
            style: {
              fontSize: '11px',
              fontWeight: 600,
              padding: '2px 8px',
              borderRadius: '9999px',
              background: 'rgba(245,158,11,0.18)',
              color: '#fbbf24'
            }
          }, 'Cooldown'));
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

      var descNode = descText;
      var qSnap = acc.quotaSnapshot;
      if (qSnap && ((Array.isArray(qSnap.buckets) && qSnap.buckets.length > 0) ||
          (typeof qSnap.effectiveRemaining === 'number' && qSnap.effectiveRemaining >= 0))) {
        var bucketList = (Array.isArray(qSnap.buckets) && qSnap.buckets.length > 0)
          ? qSnap.buckets.slice(0, 3)
          : [{ label: 'Quota', remainingFraction: qSnap.effectiveRemaining, resetAtMs: qSnap.earliestResetAtMs || 0 }];
        var barNodes = bucketList.map(function (b, idx) {
          var pct = Math.round(Math.max(0, Math.min(1, b.remainingFraction || 0)) * 100);
          var resetTxt = formatResetCountdown(b.resetAtMs || qSnap.earliestResetAtMs || 0);
          var barColor = quotaBarColor(b.remainingFraction || 0);
          return React.createElement('div', {
            key: 'qbar-' + idx,
            style: { display: 'flex', flexDirection: 'column', gap: '2px', marginTop: '4px' }
          },
            React.createElement('div', {
              style: { display: 'flex', justifyContent: 'space-between', fontSize: '11px', opacity: 0.85, gap: '8px' }
            },
              React.createElement('span', null, (b.label || 'Quota') + ' (' + pct + '%)'),
              resetTxt ? React.createElement('span', { style: { opacity: 0.75 } }, resetTxt) : null
            ),
            React.createElement('div', {
              style: {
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
        descNode = React.createElement('div', { style: { display: 'flex', flexDirection: 'column', width: '100%' } },
          React.createElement('span', null, descText),
          barNodes
        );
      }

      return React.createElement(OU, {
        key: acc.id,
        label: React.createElement('div', { style: { display: 'flex', alignItems: 'center', gap: '10px' } },
          renderAvatar(React, Dgb, acc),
          React.createElement('div', { style: { fontWeight: 500, wordBreak: 'break-word' } }, titleText)
        ),
        description: descNode,
        rightElement: React.createElement('div', { style: { display: 'flex', alignItems: 'center', gap: '6px', flexWrap: 'wrap' } }, actions)
      });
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
        var bridge = getBridge();
        if (bridge && typeof bridge.switchSavedAccount === 'function') {
          var res = JSON.parse(String(bridge.switchSavedAccount(getBridgeToken(), alt.id, '{}') || '{}'));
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
        try {
          var bridge = getBridge();
          if (bridge && typeof bridge.switchSavedAccount === 'function') {
            var res = JSON.parse(String(bridge.switchSavedAccount(getBridgeToken(), alt.id, '{}') || '{}'));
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

  global.__agQuotaDetected = function (info) {
    try {
      var bridge = getBridge();
      var tok = getBridgeToken();
      if (!bridge || !tok) return;
      var code = info && info.code ? String(info.code) : 'resource_exhausted';
      var cooldownMs = (info && typeof info.retryAfterMs === 'number' && info.retryAfterMs > 0)
        ? info.retryAfterMs
        : (15 * 60 * 1000);
      if (typeof bridge.markAccountQuotaLimited === 'function') {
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


})();
