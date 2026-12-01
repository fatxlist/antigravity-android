(function(){
var global = typeof window !== 'undefined' ? window : this;

if (!global.__agExternalModels) {
  function getBridge() {
    return global.Android || global.AndroidBridge || null;
  }

  function getBridgeToken() {
    return String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
  }

  function callGetConfig() {
    var b = getBridge();
    if (!b || typeof b.getExternalModelsConfig !== 'function') return null;
    try {
      return JSON.parse(b.getExternalModelsConfig(getBridgeToken()) || '{}');
    } catch (e) {
      return null;
    }
  }

  function callSaveConfig(cfg) {
    var b = getBridge();
    if (!b || typeof b.saveExternalModelsConfig !== 'function') {
      return { ok: false, error: 'AndroidBridge unavailable' };
    }
    try {
      return JSON.parse(b.saveExternalModelsConfig(getBridgeToken(), JSON.stringify(cfg)) || '{}');
    } catch (e) {
      return { ok: false, error: String(e && e.message || e) };
    }
  }

  function makePreset(kind) {
    var ts = Date.now().toString(36);
    if (kind === 'deepseek-flash') {
      return {
        id: 'deepseek-flash-' + ts,
        enabled: true,
        label: '',
        baseUrl: 'https://api.deepseek.com',
        apiKey: '',
        hasApiKey: false,
        apiKeyPreview: '',
        model: 'deepseek-chat',
        displayModel: 'deepseek-flash',
        contextTokens: 128000,
        maxOutputTokens: 8192,
        roles: ['executor', 'orchestrator'],
        thinking: false
      };
    }
    if (kind === 'deepseek-v4-pro') {
      return {
        id: 'deepseek-v4-pro-' + ts,
        enabled: true,
        label: '',
        baseUrl: 'https://api.deepseek.com',
        apiKey: '',
        hasApiKey: false,
        apiKeyPreview: '',
        model: 'deepseek-reasoner',
        displayModel: 'deepseek-v4-pro',
        contextTokens: 128000,
        maxOutputTokens: 16384,
        roles: ['executor', 'orchestrator'],
        thinking: true
      };
    }
    return {
      id: 'custom-' + ts,
      enabled: true,
      label: '',
      baseUrl: 'https://api.openai.com',
      apiKey: '',
      hasApiKey: false,
      apiKeyPreview: '',
      model: '',
      displayModel: '',
      contextTokens: 128000,
      maxOutputTokens: 8192,
      roles: ['executor'],
      thinking: false
    };
  }

  function Panel(props) {
    var R = props && props.React ? props.React : global.React;
    if (!R || typeof R.useState !== 'function') return null;
    var Section = props && props.Section;
    var Card = props && props.Card;
    var h = R.createElement;

    var st = R.useState(function () {
      return callGetConfig() || { version: 1, enabled: false, proxyRunning: false, proxyPort: 45162, connections: [] };
    });
    var cfg = st[0];
    var setCfg = st[1];

    var msgSt = R.useState('');
    var statusMsg = msgSt[0];
    var setStatusMsg = msgSt[1];

    var busySt = R.useState(false);
    var busy = busySt[0];
    var setBusy = busySt[1];

    function updateField(idx, key, val) {
      setCfg(function (prev) {
        var nextConns = (prev.connections || []).map(function (c, i) {
          if (i !== idx) return c;
          var copy = Object.assign({}, c);
          copy[key] = val;
          return copy;
        });
        return Object.assign({}, prev, { connections: nextConns });
      });
    }

    function toggleRole(idx, role) {
      setCfg(function (prev) {
        var nextConns = (prev.connections || []).map(function (c, i) {
          if (i !== idx) return c;
          var roles = Array.isArray(c.roles) ? c.roles.slice() : ['executor'];
          var pos = roles.indexOf(role);
          if (pos >= 0) roles.splice(pos, 1);
          else roles.push(role);
          if (roles.length === 0) roles.push('executor');
          return Object.assign({}, c, { roles: roles });
        });
        return Object.assign({}, prev, { connections: nextConns });
      });
    }

    function addPreset(kind) {
      setCfg(function (prev) {
        return Object.assign({}, prev, {
          enabled: true,
          connections: (prev.connections || []).concat([makePreset(kind)])
        });
      });
      setStatusMsg('');
    }

    function removeConn(idx) {
      setCfg(function (prev) {
        return Object.assign({}, prev, {
          connections: (prev.connections || []).filter(function (_, i) { return i !== idx; })
        });
      });
    }

    function onSaveAndRestart() {
      setBusy(true);
      setStatusMsg('');
      var res = callSaveConfig({
        version: 1,
        enabled: !!cfg.enabled,
        connections: (cfg.connections || []).map(function (c) {
          return {
            id: c.id,
            enabled: !!c.enabled,
            label: c.label || '',
            baseUrl: c.baseUrl || '',
            apiKey: c.apiKey || '',
            model: c.model || '',
            displayModel: c.displayModel || '',
            contextTokens: Number(c.contextTokens) || 128000,
            maxOutputTokens: Number(c.maxOutputTokens) || 8192,
            roles: Array.isArray(c.roles) ? c.roles : ['executor'],
            thinking: !!c.thinking
          };
        })
      });
      if (!res || !res.ok) {
        setBusy(false);
        setStatusMsg('Error: ' + (res && res.error ? res.error : 'save failed'));
        return;
      }
      var refreshed = callGetConfig();
      if (refreshed) setCfg(refreshed);
      var b = getBridge();
      if (b && typeof b.restartCoreForAccountSwitch === 'function') {
        setStatusMsg('Saved. Restarting core...');
        try { if (typeof global.__agClearBootAuthCache === 'function') global.__agClearBootAuthCache(); } catch (_) {}
        b.restartCoreForAccountSwitch(getBridgeToken());
      } else {
        setBusy(false);
        setStatusMsg('Saved.');
      }
    }

    var inputStyle = {
      width: '100%',
      padding: '6px 8px',
      borderRadius: '6px',
      border: '1px solid rgba(128,128,128,0.3)',
      background: 'transparent',
      color: 'inherit',
      fontSize: '12px'
    };
    var btnStyle = {
      padding: '5px 10px',
      borderRadius: '6px',
      border: '1px solid rgba(128,128,128,0.35)',
      background: 'rgba(128,128,128,0.12)',
      color: 'inherit',
      fontSize: '12px',
      cursor: 'pointer'
    };

    var conns = Array.isArray(cfg.connections) ? cfg.connections : [];
    var body = h('div', { style: { display: 'flex', flexDirection: 'column', gap: '10px', padding: '10px 12px', fontSize: '12px' } },
      h('div', { style: { display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '8px', flexWrap: 'wrap' } },
        h('label', { style: { display: 'flex', alignItems: 'center', gap: '8px', fontWeight: 600, cursor: 'pointer' } },
          h('input', {
            type: 'checkbox',
            checked: !!cfg.enabled,
            onChange: function (e) {
              var checked = !!(e && e.target && e.target.checked);
              setCfg(function (prev) { return Object.assign({}, prev, { enabled: checked }); });
            }
          }),
          'Enable External Models Proxy'
        ),
        h('span', {
          style: {
            fontSize: '11px',
            padding: '2px 8px',
            borderRadius: '999px',
            background: cfg.proxyRunning ? 'rgba(74,222,128,0.16)' : 'rgba(148,163,184,0.16)',
            color: cfg.proxyRunning ? '#4ade80' : '#94a3b8'
          }
        }, cfg.proxyRunning ? ('Proxy active :' + (cfg.proxyPort || 45162)) : 'Proxy inactive')
      ),
      h('div', { style: { display: 'flex', gap: '6px', flexWrap: 'wrap' } },
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('deepseek-flash'); } }, '+ DeepSeek V4 Flash'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('deepseek-v4-pro'); } }, '+ DeepSeek V4 Pro'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('custom'); } }, '+ Custom OpenAI')
      ),
      conns.map(function (c, idx) {
        var roles = Array.isArray(c.roles) ? c.roles : ['executor'];
        return h('div', {
          key: c.id || String(idx),
          style: {
            border: '1px solid rgba(128,128,128,0.25)',
            borderRadius: '8px',
            padding: '10px',
            display: 'flex',
            flexDirection: 'column',
            gap: '8px'
          }
        },
          h('div', { style: { display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '8px' } },
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '6px', fontWeight: 600 } },
              h('input', {
                type: 'checkbox',
                checked: !!c.enabled,
                onChange: function (e) { updateField(idx, 'enabled', !!(e && e.target && e.target.checked)); }
              }),
              c.displayModel || c.model || 'New Connection'
            ),
            h('button', { type: 'button', style: btnStyle, onClick: function () { removeConn(idx); } }, 'Remove')
          ),
          h('input', {
            type: 'text',
            placeholder: 'Base URL (e.g. https://api.deepseek.com)',
            value: c.baseUrl || '',
            style: inputStyle,
            onChange: function (e) { updateField(idx, 'baseUrl', e.target.value); }
          }),
          h('input', {
            type: 'password',
            placeholder: c.hasApiKey ? ('Saved key (' + (c.apiKeyPreview || '****') + ') — leave blank to keep') : 'API Key (sk-...)',
            value: c.apiKey || '',
            style: inputStyle,
            onChange: function (e) { updateField(idx, 'apiKey', e.target.value); }
          }),
          h('div', { style: { display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '6px' } },
            h('input', {
              type: 'text',
              placeholder: 'Upstream Model (e.g. deepseek-chat)',
              value: c.model || '',
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'model', e.target.value); }
            }),
            h('input', {
              type: 'text',
              placeholder: 'Display Name (e.g. deepseek-flash)',
              value: c.displayModel || '',
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'displayModel', e.target.value); }
            })
          ),
          h('div', { style: { display: 'flex', alignItems: 'center', gap: '12px', flexWrap: 'wrap' } },
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '4px' } },
              h('input', {
                type: 'checkbox',
                checked: roles.indexOf('executor') >= 0,
                onChange: function () { toggleRole(idx, 'executor'); }
              }),
              'Executor'
            ),
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '4px' } },
              h('input', {
                type: 'checkbox',
                checked: roles.indexOf('orchestrator') >= 0,
                onChange: function () { toggleRole(idx, 'orchestrator'); }
              }),
              'Orchestrator'
            ),
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '4px' } },
              h('input', {
                type: 'checkbox',
                checked: !!c.thinking,
                onChange: function (e) { updateField(idx, 'thinking', !!(e && e.target && e.target.checked)); }
              }),
              'Thinking'
            )
          )
        );
      }),
      h('div', { style: { display: 'flex', alignItems: 'center', gap: '10px', flexWrap: 'wrap' } },
        h('button', {
          type: 'button',
          disabled: busy,
          style: Object.assign({}, btnStyle, { fontWeight: 600, background: 'rgba(56,189,248,0.18)', borderColor: 'rgba(56,189,248,0.45)' }),
          onClick: onSaveAndRestart
        }, busy ? 'Saving...' : 'Save & Restart Core'),
        statusMsg ? h('span', { style: { fontSize: '11px', opacity: 0.85 } }, statusMsg) : null
      )
    );

    if (Section && Card) {
      return h(Section, {
        title: 'External Models (DeepSeek / OpenAI API)',
        subtitle: 'Expose external OpenAI-compatible models in Orchestrator Settings (Executor & Orchestrator) and the model picker.'
      }, h(Card, null, body));
    }
    return h('div', null, body);
  }

  global.__agExternalModels = { Panel: Panel };
}


})();
