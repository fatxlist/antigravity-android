var global = typeof window !== 'undefined' ? window : this;

if (!global.__agExternalModels || global.__agExternalModels.__lazy) {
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

  const MODEL_CATALOG = [
    {
      id: 'claude-4',
      name: 'Claude 4 / 3.7 / 3.5 (Anthropic)',
      match: function (id) { return /(^|\/)claude[-.]?(3[-.]?5|3[-.]?7|4|opus|sonnet|haiku)/i.test(id) || /anthropic/i.test(id); },
      defaults: function () { return { protocol: 'anthropic', baseUrl: 'https://api.anthropic.com', contextTokens: 200000, maxOutputTokens: 16384, thinking: true, supportsImages: true, promptCaching: true }; }
    },
    {
      id: 'deepseek',
      name: 'DeepSeek V4 / R1 / Chat',
      match: function (id) { return /deepseek/i.test(id); },
      defaults: function (id) { return { protocol: 'openai', baseUrl: 'https://api.deepseek.com', contextTokens: 128000, maxOutputTokens: 8192, thinking: /reasoner|r1/i.test(id), supportsImages: false, promptCaching: false }; }
    },
    {
      id: 'gpt-o-series',
      name: 'OpenAI GPT-4o / o1 / o3 / o4',
      match: function (id) { return /(^|\/)(gpt-[34]|o[134])/i.test(id) || /openai/i.test(id); },
      defaults: function (id) { return { protocol: 'openai', baseUrl: 'https://api.openai.com', contextTokens: 128000, maxOutputTokens: 16384, thinking: /(^|\/)o[134]/i.test(id), supportsImages: true, promptCaching: false }; }
    },
    {
      id: 'qwen',
      name: 'Qwen 2.5 / 3 / Coder / VL',
      match: function (id) { return /qwen/i.test(id); },
      defaults: function (id) { return { protocol: 'openai', baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', contextTokens: 131072, maxOutputTokens: 8192, thinking: /qwq|thinking/i.test(id), supportsImages: /vl|vision/i.test(id), promptCaching: false }; }
    },
    {
      id: 'kimi',
      name: 'Kimi K2 / Moonshot',
      match: function (id) { return /kimi|moonshot/i.test(id); },
      defaults: function (id) { return { protocol: 'openai', baseUrl: 'https://api.moonshot.cn', contextTokens: 131072, maxOutputTokens: 16384, thinking: /thinking/i.test(id), supportsImages: /vision|vl/i.test(id), promptCaching: false }; }
    },
    {
      id: 'glm',
      name: 'GLM-4 / 4.5 / 4.6 (Zhipu)',
      match: function (id) { return /glm/i.test(id); },
      defaults: function (id) { return { protocol: 'openai', baseUrl: 'https://open.bigmodel.cn/api/paas/v4', contextTokens: 128000, maxOutputTokens: 8192, thinking: false, supportsImages: /(?:^|[-_0-9])v(?:$|[-_])|vision|vl/i.test(id), promptCaching: false }; }
    },
    {
      id: 'openrouter',
      name: 'OpenRouter (Unified Gateway)',
      match: function (id) { return /^openrouter\//i.test(id) || /^[a-z0-9_-]+\/[a-z0-9._-]+$/i.test(id); },
      defaults: function () { return { protocol: 'openai', baseUrl: 'https://openrouter.ai/api/v1', contextTokens: 128000, maxOutputTokens: 8192, thinking: false, supportsImages: false, promptCaching: false }; }
    }
  ];

  function matchModelCatalog(modelId) {
    var id = String(modelId || '').trim();
    if (!id) return null;
    var isOpenRouter = /^openrouter\//i.test(id) || id.indexOf('/') !== -1;
    var upstreamId = /^openrouter\//i.test(id) ? id.slice('openrouter/'.length) : id;
    var entry = MODEL_CATALOG.find(function (c) {
      return c.id !== 'openrouter' && c.match(upstreamId);
    });
    if (entry) {
      var res = Object.assign({}, entry.defaults(upstreamId));
      if (isOpenRouter) {
        res.protocol = 'openai';
        res.baseUrl = 'https://openrouter.ai/api/v1';
        res.promptCaching = false;
      }
      return res;
    }
    if (isOpenRouter) {
      var orEntry = MODEL_CATALOG.find(function (c) { return c.id === 'openrouter'; });
      return orEntry ? orEntry.defaults(upstreamId) : null;
    }
    return null;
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
        thinking: false,
        protocol: 'openai',
        supportsImages: false,
        promptCaching: false,
        compactThresholdTokens: 0,
        keepRecentMessages: 8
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
        thinking: true,
        protocol: 'openai',
        supportsImages: false,
        promptCaching: false,
        compactThresholdTokens: 0,
        keepRecentMessages: 8
      };
    }
    if (kind === 'claude-anthropic') {
      return {
        id: 'claude-' + ts,
        enabled: true,
        label: '',
        baseUrl: 'https://api.anthropic.com',
        apiKey: '',
        hasApiKey: false,
        apiKeyPreview: '',
        model: 'claude-sonnet-4-5',
        displayModel: 'claude-sonnet-4-5',
        contextTokens: 200000,
        maxOutputTokens: 16384,
        roles: ['executor', 'orchestrator'],
        thinking: true,
        protocol: 'anthropic',
        supportsImages: true,
        promptCaching: true,
        compactThresholdTokens: 0,
        keepRecentMessages: 8
      };
    }
    if (kind === 'openrouter') {
      return {
        id: 'openrouter-' + ts,
        enabled: true,
        label: '',
        baseUrl: 'https://openrouter.ai/api/v1',
        apiKey: '',
        hasApiKey: false,
        apiKeyPreview: '',
        model: '',
        displayModel: '',
        contextTokens: 128000,
        maxOutputTokens: 8192,
        roles: ['executor'],
        thinking: false,
        protocol: 'openai',
        supportsImages: false,
        promptCaching: false,
        compactThresholdTokens: 0,
        keepRecentMessages: 8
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
      thinking: false,
      protocol: 'openai',
      supportsImages: false,
      promptCaching: false,
      compactThresholdTokens: 0,
      keepRecentMessages: 8
    };
  }

  function Panel(props) {
    var R = props && props.React ? props.React : global.React;
    if (!R || typeof R.useState !== 'function') return null;
    var Section = props && props.Section;
    var Card = props && props.Card;
    var h = R.createElement;

    var st = R.useState(function () {
      var initial = callGetConfig() || { version: 1, enabled: false, proxyRunning: false, proxyPort: 45162, connections: [] };
      if (Array.isArray(initial.connections)) {
        initial.connections = initial.connections.map(function (c) {
          return Object.assign({
            protocol: 'openai',
            supportsImages: false,
            promptCaching: false,
            compactThresholdTokens: 0,
            keepRecentMessages: 8
          }, c);
        });
      }
      return initial;
    });
    var cfg = st[0];
    var setCfg = st[1];

    var manualSt = R.useState({});
    var manualFields = manualSt[0];
    var setManualFields = manualSt[1];

    var msgSt = R.useState('');
    var statusMsg = msgSt[0];
    var setStatusMsg = msgSt[1];

    var busySt = R.useState(false);
    var busy = busySt[0];
    var setBusy = busySt[1];

    function markManual(idx, field, isManual) {
      setManualFields(function (prev) {
        var next = Object.assign({}, prev);
        var set = new Set(next[idx] || []);
        if (isManual) set.add(field); else set.delete(field);
        next[idx] = Array.from(set);
        return next;
      });
    }

    function updateField(idx, key, val) {
      markManual(idx, key, true);
      setCfg(function (prev) {
        var nextConns = (prev.connections || []).map(function (c, i) {
          if (i !== idx) return c;
          var copy = Object.assign({}, c);
          copy[key] = val;
          if (key === 'model') {
            var detected = matchModelCatalog(val);
            if (detected) {
              var locked = manualFields[idx] || [];
              Object.keys(detected).forEach(function (dk) {
                if (locked.indexOf(dk) === -1) {
                  copy[dk] = detected[dk];
                }
              });
            }
          }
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
            thinking: !!c.thinking,
            protocol: c.protocol === 'anthropic' ? 'anthropic' : 'openai',
            supportsImages: !!c.supportsImages,
            promptCaching: !!c.promptCaching,
            compactThresholdTokens: Number(c.compactThresholdTokens) || 0,
            keepRecentMessages: Math.max(2, Math.min(64, Number(c.keepRecentMessages) || 8))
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
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('deepseek-flash'); } }, '+ DeepSeek Flash'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('deepseek-v4-pro'); } }, '+ DeepSeek V4 Pro'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('claude-anthropic'); } }, '+ Claude (Anthropic)'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('openrouter'); } }, '+ OpenRouter'),
        h('button', { type: 'button', style: btnStyle, onClick: function () { addPreset('custom'); } }, '+ Custom')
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
              placeholder: 'Upstream Model (e.g. claude-sonnet-4-5, deepseek-chat)',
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
          h('div', { style: { display: 'grid', gridTemplateColumns: '1fr 1fr 1fr 1fr', gap: '6px' } },
            h('select', {
              value: c.protocol === 'anthropic' ? 'anthropic' : 'openai',
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'protocol', e.target.value); }
            },
              h('option', { value: 'openai' }, 'OpenAI'),
              h('option', { value: 'anthropic' }, 'Anthropic')
            ),
            h('input', {
              type: 'number',
              title: 'Context Tokens',
              value: c.contextTokens || 128000,
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'contextTokens', Number(e.target.value) || 128000); }
            }),
            h('input', {
              type: 'number',
              title: 'Max Output Tokens',
              value: c.maxOutputTokens || 8192,
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'maxOutputTokens', Number(e.target.value) || 8192); }
            }),
            h('input', {
              type: 'number',
              title: 'Compact older tool outputs >= tokens (0 = off)',
              placeholder: 'Compact >= tok',
              value: c.compactThresholdTokens || '',
              style: inputStyle,
              onChange: function (e) { updateField(idx, 'compactThresholdTokens', Number(e.target.value) || 0); }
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
            ),
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '4px' } },
              h('input', {
                type: 'checkbox',
                checked: !!c.supportsImages,
                onChange: function (e) { updateField(idx, 'supportsImages', !!(e && e.target && e.target.checked)); }
              }),
              'Vision'
            ),
            h('label', { style: { display: 'flex', alignItems: 'center', gap: '4px', opacity: c.protocol === 'anthropic' ? 1 : 0.5 } },
              h('input', {
                type: 'checkbox',
                checked: !!c.promptCaching,
                disabled: c.protocol !== 'anthropic',
                onChange: function (e) { updateField(idx, 'promptCaching', !!(e && e.target && e.target.checked)); }
              }),
              'Caching'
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
        title: 'External Models (OpenAI / Anthropic / DeepSeek)',
        subtitle: 'Expose external models with Vision, Prompt Caching, Auto-Heal & Context Compaction in Orchestrator Settings and the model picker.'
      }, h(Card, null, body));
    }
    return h('div', null, body);
  }

  global.__agExternalModels = {
    Panel: Panel,
    matchModelCatalog: matchModelCatalog,
    MODEL_CATALOG: MODEL_CATALOG
  };
  if (global.__agLazy && typeof global.__agLazy.markLoaded === 'function') {
    global.__agLazy.markLoaded('patches/external_models.js');
  }
}
