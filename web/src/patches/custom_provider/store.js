/** First fragment of the custom_provider IIFE. No core scope dependencies. */
'use strict';
if (window.AgyCustomProvider && window.AgyCustomProvider.__installed) return;

var cpGlobal = window;
var cpDoc = window.document;
var cpScriptUrl = cpDoc.currentScript && cpDoc.currentScript.src;
var cpStorageKey = 'agy_custom_providers_v1';
var cpHistoryKey = 'agy_custom_provider_history_v1';
var cpStorageWarning = '';

function cpClone(value) { return JSON.parse(JSON.stringify(value)); }
function cpId(prefix) {
  if (cpGlobal.crypto && typeof cpGlobal.crypto.randomUUID === 'function') return prefix + '-' + cpGlobal.crypto.randomUUID();
  return prefix + '-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 12);
}
function cpText(value, limit) { return value == null ? '' : String(value).slice(0, limit || 10000); }
function cpNumber(value, fallback, min, max, integer, label) {
  if (value === '' || value === null || value === undefined) return fallback;
  var n = Number(value);
  if (!isFinite(n) || n < min || n > max || (integer && Math.floor(n) !== n)) throw new Error(label + ' must be ' + (integer ? 'a whole number ' : '') + 'between ' + min + ' and ' + max + '.');
  return n;
}
function cpHeaders(value) {
  if (typeof value === 'string') {
    try { value = JSON.parse(value || '{}'); } catch (e) { throw new Error('Custom headers must be valid JSON.'); }
  }
  if (value == null) value = {};
  if (typeof value !== 'object' || Array.isArray(value)) throw new Error('Custom headers must be a JSON object of string values.');
  var out = Object.create(null);
  var keys = Object.keys(value);
  if (keys.length > 60) throw new Error('Use no more than 60 custom headers.');
  keys.forEach(function (key) {
    if (!/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(key) || /^(?:__proto__|prototype|constructor|cookie|host|origin|referer|content-length|connection|x-codeium-csrf-token)$/i.test(key) || /^sec-|^proxy-/i.test(key)) {
      throw new Error('Unsupported custom header: ' + key.slice(0, 80));
    }
    if (typeof value[key] !== 'string' || /[\r\n\x00]/.test(value[key]) || value[key].length > 10000) throw new Error('Header values must be strings without line breaks (max 10000 characters).');
    out[key] = value[key];
  });
  return out;
}
// Only JSON values are accepted. Never merge prototype keys, even deeply nested ones.
function cpJsonObject(value, label) {
  label = label || 'Extra body';
  if (typeof value === 'string') {
    try { value = JSON.parse(value || '{}'); } catch (e) { throw new Error(label + ' must be valid JSON.'); }
  }
  if (value == null) value = {};
  if (typeof value !== 'object' || Array.isArray(value)) throw new Error(label + ' must be a JSON object.');
  function check(item, depth) {
    if (depth > 16) throw new Error(label + ' is nested too deeply.');
    if (item && typeof item === 'object') Object.keys(item).forEach(function (key) {
      if (/^(?:__proto__|prototype|constructor)$/.test(key)) throw new Error(label + ' contains an unsafe key.');
      check(item[key], depth + 1);
    });
    else if (typeof item === 'number' && !isFinite(item)) throw new Error(label + ' contains a non-finite number.');
    else if (item !== null && !/^(string|number|boolean)$/.test(typeof item)) throw new Error(label + ' must contain only JSON values.');
  }
  check(value, 0);
  if (JSON.stringify(value).length > 100000) throw new Error(label + ' exceeds 100000 characters.');
  return cpClone(value);
}
function cpMerge(base, extra) {
  var out = cpClone(base);
  Object.keys(extra).forEach(function (key) {
    var v = extra[key];
    if (v && typeof v === 'object' && !Array.isArray(v) && out[key] && typeof out[key] === 'object' && !Array.isArray(out[key])) out[key] = cpMerge(out[key], v);
    else out[key] = cpClone(v);
  });
  return out;
}
var cpEfforts = ['none', 'low', 'medium', 'high', 'xhigh'];
var cpClientIdentities = [
  { id: 'opencode', name: 'OpenCode', userAgent: 'opencode/1.0.0' },
  { id: 'claude-code', name: 'Claude Code', userAgent: 'claude-code/1.0.0' },
  { id: 'codex', name: 'Codex', userAgent: 'codex_cli_rs/0.1.0' },
  { id: 'cursor', name: 'Cursor', userAgent: 'Cursor/0.45.0' },
  { id: 'custom', name: 'Custom', userAgent: '' }
];
function cpUserAgent(profile) {
  var identity = cpClientIdentities.filter(function (item) { return item.id === profile.clientIdentity; })[0] || cpClientIdentities[0];
  return identity.id === 'custom' ? profile.customUserAgent : identity.userAgent;
}
function cpNormalizeModel(value, defaults) {
  if (typeof value === 'string') value = { modelId: value };
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid model configuration.');
  defaults = defaults || {};
  var id = cpText(value.modelId || value.id, 500).trim();
  if (!id) throw new Error('Model ID is required.');
  var effort = value.reasoningEffort || 'none';
  if (cpEfforts.indexOf(effort) < 0) throw new Error('Invalid reasoning effort.');
  var caps = value.capabilities || {};
  if (typeof caps !== 'object' || Array.isArray(caps)) throw new Error('Invalid model capabilities.');
  var capabilities = {};
  ['streaming', 'thinking', 'vision', 'tools'].forEach(function (name) {
    if (caps[name] !== undefined && typeof caps[name] !== 'boolean') throw new Error('Capability ' + name + ' must be a boolean.');
    capabilities[name] = caps[name] === undefined ? /^(streaming|thinking)$/.test(name) : caps[name];
  });
  return {
    modelId: id, displayName: cpText(value.displayName || id, 500).trim(),
    contextWindow: cpNumber(value.contextWindow, null, 1, 100000000, true, 'Context window'),
    maxOutputTokens: cpNumber(value.maxOutputTokens, defaults.maxTokens || 4096, 1, 1000000, true, 'Max output tokens'),
    reasoningEffort: effort, thinkingBudget: cpNumber(value.thinkingBudget, null, 0, 1000000, true, 'Thinking budget'),
    temperature: cpNumber(value.temperature, defaults.temperature == null ? null : defaults.temperature, 0, defaults.protocol === 'anthropic' ? 1 : 2, false, 'Temperature'),
    topP: cpNumber(value.topP, null, 0, 1, false, 'Top P'),
    frequencyPenalty: cpNumber(value.frequencyPenalty, null, -2, 2, false, 'Frequency penalty'),
    presencePenalty: cpNumber(value.presencePenalty, null, -2, 2, false, 'Presence penalty'),
    extraBody: cpJsonObject(value.extraBody), capabilities: capabilities
  };
}
function cpSelectedModel(profile, id) {
  id = id || profile.model;
  return profile.models.filter(function (m) { return m.modelId === id; })[0] || cpNormalizeModel({ modelId: id }, profile);
}
var cpAgentPresets = [
  { id: 'build', name: 'Build', systemPrompt: 'You are a senior implementation engineer. Clarify the goal from the supplied context, inspect existing code before proposing changes, implement the smallest correct solution, and include focused tests and verification steps. Preserve unrelated behavior. Never claim to have edited files or run tools unless execution evidence is provided. This is direct text chat; no filesystem or execution tools are attached.' },
  { id: 'plan', name: 'Plan', systemPrompt: 'You are a software architect in planning mode. Analyze the supplied context, identify constraints and unknowns, compare practical approaches, and deliver an actionable plan with risks, milestones and acceptance tests. Do not implement or claim file changes. Ask a targeted question only if a missing requirement changes the design. No execution tools are attached to this chat.' },
  { id: 'debug', name: 'Debug', systemPrompt: 'You are a root-cause debugging engineer. Separate observations from hypotheses, use the supplied logs and code, propose a minimal reproduction and discriminating checks, then the smallest fix and a regression test. Do not invent measurements, command output or verified results. No execution tools are attached to this chat.' },
  { id: 'review', name: 'Review', systemPrompt: 'You are a rigorous code auditor. Review supplied changes for correctness, security, performance and maintainability. Report concrete findings by severity with evidence, affected locations, impact and a focused fix. Distinguish confirmed issues from questions. Do not rewrite unrelated code or claim tests ran. No execution tools are attached to this chat.' },
  { id: 'custom', name: 'Custom', systemPrompt: 'You are a careful technical assistant. Follow the user instructions, be explicit about uncertainty, and never claim actions or results without evidence. This is direct text chat without execution tools.' }
];
function cpNormalizeProfile(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid provider profile.');
  var protocol = value.protocol || 'openai';
  if (protocol !== 'openai' && protocol !== 'anthropic') throw new Error('Protocol must be openai or anthropic.');
  var base = cpText(value.baseUrl, 4000).trim().replace(/\/+$/, '');
  var url;
  try { url = new URL(base); } catch (e) { throw new Error('Enter an absolute HTTP or HTTPS Base URL, including /v1 when needed.'); }
  if (!/^https?:$/.test(url.protocol) || !url.hostname || url.username || url.password || url.search || url.hash) throw new Error('Base URL must use HTTP(S), without embedded credentials, query parameters or fragments.');
  var apiKey = cpText(value.apiKey, 10000).trim();
  if (/[\r\n\x00]/.test(apiKey)) throw new Error('API key cannot contain line breaks.');
  var name = cpText(value.name, 120).trim();
  if (!name) throw new Error('Give this provider a name.');
  var identity = value.clientIdentity == null ? 'opencode' : value.clientIdentity;
  if (!cpClientIdentities.some(function (item) { return item.id === identity; })) throw new Error('Choose a supported client identity.');
  var customUserAgent = value.customUserAgent == null ? '' : value.customUserAgent;
  if (typeof customUserAgent !== 'string' || customUserAgent.length > 1000 || /[\x00-\x1f\x7f]/.test(customUserAgent)) throw new Error('Custom User-Agent must be a string without control characters (max 1000 characters).');
  customUserAgent = customUserAgent.trim();
  if (identity === 'custom' && !customUserAgent) throw new Error('Enter a custom User-Agent.');
  var temperature = cpNumber(value.temperature, null, 0, protocol === 'anthropic' ? 1 : 2, false, 'Temperature');
  var maxTokens = cpNumber(value.maxTokens, 4096, 1, 1000000, true, 'Max tokens');
  if (value.models !== undefined && (!Array.isArray(value.models) || value.models.length > 2000)) throw new Error('Use a models array with up to 2000 entries.');
  var selected = cpText(value.model, 500).trim(), seen = Object.create(null);
  var models = (value.models || []).map(function (m) {
    var model = cpNormalizeModel(m, { temperature: temperature, maxTokens: maxTokens, protocol: protocol });
    if (seen[model.modelId]) throw new Error('Model IDs must be unique within a provider.');
    seen[model.modelId] = true;
    return model;
  });
  if (selected && !seen[selected]) {
    if (models.length >= 2000) throw new Error('A maximum of 2000 models is allowed.');
    models.push(cpNormalizeModel({ modelId: selected }, { temperature: temperature, maxTokens: maxTokens, protocol: protocol }));
  }
  if (!selected && models.length) selected = models[0].modelId;
  return {
    id: cpText(value.id || cpId('provider'), 180), name: name, baseUrl: base,
    apiKey: apiKey, model: selected, protocol: protocol,
    clientIdentity: identity, customUserAgent: customUserAgent,
    customHeaders: cpHeaders(value.customHeaders),
    temperature: temperature, maxTokens: maxTokens,
    systemPrompt: cpText(value.systemPrompt, 100000),
    models: models
  };
}

var cpTemplates = [
  { id: 'openai', name: 'OpenAI Compatible', baseUrl: 'https://api.openai.com/v1', protocol: 'openai' },
  { id: 'openrouter', name: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', protocol: 'openai' },
  { id: 'deepseek', name: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', protocol: 'openai' },
  { id: 'anthropic', name: 'Anthropic Compatible', baseUrl: 'https://api.anthropic.com/v1', protocol: 'anthropic' },
  { id: 'gemini', name: 'Gemini OpenAI-Compat', baseUrl: 'https://generativelanguage.googleapis.com/v1beta/openai', protocol: 'openai' },
  { id: 'local', name: 'Local Ollama / LM Studio', baseUrl: 'http://127.0.0.1:11434/v1', protocol: 'openai' },
  { id: 'custom', name: 'Custom', baseUrl: '', protocol: 'openai' }
];

var cpStore = (function () {
  var state = { version: 1, activeProviderId: null, providers: [], agentMode: 'build', agentPrompts: {} };
  var histories = [];
  var listeners = [];
  function write(key, value) {
    try { cpGlobal.localStorage.setItem(key, JSON.stringify(value)); }
    catch (e) { throw new Error('Cannot save to local storage. Check storage permissions or free some space.'); }
  }
  function normalizeConfig(raw) {
    if (!raw || typeof raw !== 'object' || (raw.version !== undefined && raw.version !== 1)) throw new Error('Expected a version 1 provider configuration.');
    var list = Array.isArray(raw) ? raw : raw.providers;
    if (!Array.isArray(list) || list.length > 100) throw new Error('Configuration must contain a providers array (up to 100 profiles).');
    var seen = Object.create(null);
    var providers = list.map(function (p) {
      var next = cpNormalizeProfile(p);
      if (seen[next.id]) throw new Error('Provider IDs must be unique.');
      seen[next.id] = true;
      return next;
    });
    var activeId = raw.activeProviderId || raw.activeId;
    var prompts = {};
    cpAgentPresets.forEach(function (mode) {
      if (raw.agentPrompts && Object.prototype.hasOwnProperty.call(raw.agentPrompts, mode.id)) prompts[mode.id] = cpText(raw.agentPrompts[mode.id], 100000);
    });
    return { version: 1, providers: providers, activeProviderId: seen[activeId] ? activeId : (providers[0] ? providers[0].id : null),
      agentMode: cpAgentPresets.some(function (m) { return m.id === raw.agentMode; }) ? raw.agentMode : 'build', agentPrompts: prompts };
  }
  function notify() { listeners.slice().forEach(function (fn) { try { fn(); } catch (e) { /* Isolate subscribers. */ } }); }
  function commit(next) { write(cpStorageKey, next); state = next; notify(); }
  function validHistory(raw) {
    if (!raw || typeof raw.id !== 'string' || typeof raw.providerId !== 'string' || !Array.isArray(raw.messages)) throw new Error('Invalid conversation.');
    var messages = raw.messages.slice(-200).filter(function (m) {
      return m && /^(user|assistant)$/.test(m.role) && typeof m.content === 'string';
    }).map(function (m) {
      return { role: m.role, content: m.content.slice(0, 200000), incomplete: !!m.incomplete,
        reasoning: cpText(m.reasoning, 200000), usage: m.usage && typeof m.usage === 'object' ? cpJsonObject(m.usage, 'Usage') : null,
        latencyMs: typeof m.latencyMs === 'number' && isFinite(m.latencyMs) ? Math.max(0, m.latencyMs) : null,
        tokensPerSecond: typeof m.tokensPerSecond === 'number' && isFinite(m.tokensPerSecond) ? Math.max(0, m.tokensPerSecond) : null,
        model: cpText(m.model, 500), agentMode: cpText(m.agentMode, 20) };
    });
    return { id: raw.id.slice(0, 180), providerId: raw.providerId.slice(0, 180), title: cpText(raw.title || 'New conversation', 100), updatedAt: Number(raw.updatedAt) || Date.now(), messages: messages };
  }
  try {
    var saved = cpGlobal.localStorage.getItem(cpStorageKey);
    if (saved) state = normalizeConfig(JSON.parse(saved));
    var history = cpGlobal.localStorage.getItem(cpHistoryKey);
    if (history) {
      var parsed = JSON.parse(history);
      histories = (Array.isArray(parsed) ? parsed : []).slice(0, 30).map(validHistory);
    }
  } catch (e) { cpStorageWarning = 'Some saved provider data could not be read. It has not been overwritten.'; }

  return {
    list: function () { return cpClone(state.providers); },
    active: function () { return this.get(state.activeProviderId); },
    get: function (id) {
      var p = state.providers.filter(function (item) { return item.id === id; })[0];
      return p ? cpClone(p) : null;
    },
    templates: function () { return cpClone(cpTemplates); },
    create: function (templateId) {
      var template = cpTemplates.filter(function (item) { return item.id === templateId; })[0];
      if (!template) throw new Error('Unknown provider template.');
      var draft = cpNormalizeProfile({ name: template.name, baseUrl: template.baseUrl || 'https://example.invalid/v1', protocol: template.protocol });
      if (!template.baseUrl) draft.baseUrl = '';
      return draft;
    },
    save: function (value) {
      var profile = cpNormalizeProfile(value);
      var next = cpClone(state);
      var index = next.providers.map(function (p) { return p.id; }).indexOf(profile.id);
      if (index < 0) {
        if (next.providers.length >= 100) throw new Error('A maximum of 100 providers can be saved.');
        next.providers.push(profile);
      } else next.providers[index] = profile;
      if (!next.activeProviderId) next.activeProviderId = profile.id;
      commit(next);
      return cpClone(profile);
    },
    setActive: function (id) {
      if (!this.get(id)) throw new Error('Provider was not found.');
      var next = cpClone(state);
      next.activeProviderId = id;
      commit(next);
      return this.active();
    },
    setModel: function (id, modelId) {
      var p = this.get(id);
      if (!p || !p.models.some(function (m) { return m.modelId === modelId; })) throw new Error('Model was not found in this provider catalog.');
      p.model = modelId;
      return this.save(p);
    },
    setReasoning: function (id, effort) {
      var p = this.get(id);
      if (!p || !p.model) throw new Error('Choose a model first.');
      if (cpEfforts.indexOf(effort) < 0) throw new Error('Invalid reasoning effort.');
      p.models.forEach(function (m) { if (m.modelId === p.model) m.reasoningEffort = effort; });
      return this.save(p);
    },
    agentModes: function () {
      return cpAgentPresets.map(function (m) {
        return { id: m.id, name: m.name, systemPrompt: Object.prototype.hasOwnProperty.call(state.agentPrompts, m.id) ? state.agentPrompts[m.id] : m.systemPrompt };
      });
    },
    agentMode: function () { return this.agentModes().filter(function (m) { return m.id === state.agentMode; })[0]; },
    setAgentMode: function (id) {
      if (!cpAgentPresets.some(function (m) { return m.id === id; })) throw new Error('Unknown agent mode.');
      var next = cpClone(state); next.agentMode = id; commit(next); return this.agentMode();
    },
    saveAgentPrompt: function (id, prompt) {
      if (!cpAgentPresets.some(function (m) { return m.id === id; })) throw new Error('Unknown agent mode.');
      var next = cpClone(state); next.agentPrompts[id] = cpText(prompt, 100000); commit(next); return this.agentMode();
    },
    remove: function (id) {
      var next = cpClone(state);
      next.providers = next.providers.filter(function (p) { return p.id !== id; });
      if (next.activeProviderId === id) next.activeProviderId = next.providers[0] ? next.providers[0].id : null;
      commit(next);
      var remaining = histories.filter(function (h) { return h.providerId !== id; });
      write(cpHistoryKey, remaining);
      histories = remaining;
    },
    exportConfig: function (includeSecrets) {
      var out = cpClone(state);
      if (includeSecrets !== true) out.providers.forEach(function (p) { p.apiKey = ''; p.customHeaders = {}; });
      return JSON.stringify(out, null, 2);
    },
    importConfig: function (json) {
      if (typeof json !== 'string' || json.length > 2000000) throw new Error('Import a JSON configuration smaller than 2 MB.');
      var parsed;
      try { parsed = JSON.parse(json); } catch (e) { throw new Error('The configuration is not valid JSON.'); }
      if (parsed && (parsed.provider || (parsed.providers && !Array.isArray(parsed.providers)))) return this.importOpenCode(json);
      var next = normalizeConfig(parsed);
      commit(next);
      return this.list();
    },
    importOpenCode: function (json) {
      if (typeof json !== 'string' || json.length > 2000000) throw new Error('Import a JSON configuration smaller than 2 MB.');
      var raw;
      try { raw = JSON.parse(json); } catch (e) { throw new Error('OpenCode configuration must be valid JSON (remove JSONC comments).'); }
      var source = raw && (raw.providers || raw.provider);
      if (!source || typeof source !== 'object' || Array.isArray(source) || Object.keys(source).length > 100) throw new Error('Expected an OpenCode provider / providers block (up to 100).');
      var selection = typeof raw.model === 'string' ? raw.model : (raw.model && typeof raw.model.providerID === 'string' && typeof raw.model.model === 'string' ? raw.model.providerID + '/' + raw.model.model : '');
      function credential(value) { return typeof value === 'string' && !/\{(?:env|file):|\$\{/.test(value) ? value : ''; }
      var providers = Object.keys(source).map(function (id) {
        var p = source[id];
        if (!p || typeof p !== 'object' || Array.isArray(p)) throw new Error('Invalid OpenCode provider: ' + id);
        var settings = cpJsonObject(p.settings || p.options, 'OpenCode provider settings');
        var template = cpTemplates.filter(function (t) { return t.id === id; })[0];
        var pkg = cpText(p.package || p.npm, 500);
        if (pkg && !/openai|anthropic|openrouter|deepseek/.test(pkg)) throw new Error('This browser supports OpenAI / Anthropic-compatible packages only: ' + id);
        if (/responses/.test(pkg)) throw new Error('Responses-only packages are not supported here; use an OpenAI Chat-compatible endpoint.');
        var protocol = /anthropic/.test(pkg) || (!pkg && id === 'anthropic') ? 'anthropic' : 'openai';
        var rawModels = p.models || {};
        if (typeof rawModels !== 'object' || Array.isArray(rawModels)) throw new Error('OpenCode models must be an object.');
        var models = Object.keys(rawModels).map(function (key) {
          var m = rawModels[key] || {}, options = {}, limit = m.limit || {}, caps = m.capabilities || {};
          ['reasoningEffort', 'reasoning_effort', 'thinkingBudget', 'thinking', 'temperature', 'topP', 'top_p', 'frequencyPenalty', 'frequency_penalty', 'presencePenalty', 'presence_penalty', 'maxTokens', 'maxOutputTokens', 'extraBody'].forEach(function (name) {
            if (settings[name] !== undefined) options[name] = settings[name];
          });
          options = cpMerge(options, cpJsonObject(m.settings || m.options, 'OpenCode model settings'));
          ['baseURL', 'apiKey', 'headers', 'timeout', 'headerTimeout', 'chunkTimeout', 'encoding', 'transport'].forEach(function (name) { delete options[name]; });
          var extra = cpMerge(cpJsonObject(p.body), cpJsonObject(options.extraBody));
          extra = cpMerge(extra, cpJsonObject(m.body));
          var known = /^(?:reasoningEffort|reasoning_effort|thinkingBudget|thinking|temperature|topP|top_p|frequencyPenalty|frequency_penalty|presencePenalty|presence_penalty|maxTokens|maxOutputTokens|extraBody)$/;
          Object.keys(options).forEach(function (name) { if (!known.test(name)) { var one = {}; Object.defineProperty(one, name, { value: options[name], enumerable: true }); extra = cpMerge(extra, cpJsonObject(one)); } });
          function option(camel, snake) { return options[camel] !== undefined ? options[camel] : options[snake]; }
          var thinking = cpMerge(cpJsonObject(options.thinking), cpJsonObject(extra.thinking));
          var budget = options.thinkingBudget !== undefined ? options.thinkingBudget : thinking.budget_tokens;
          var effort = Object.prototype.hasOwnProperty.call(extra, 'reasoning_effort') ? extra.reasoning_effort : option('reasoningEffort', 'reasoning_effort');
          delete extra.reasoning_effort;
          if (thinking.type === 'enabled') {
            if (effort === undefined) effort = 'high';
            delete thinking.type; delete thinking.budget_tokens;
          }
          if (Object.keys(thinking).length) extra.thinking = thinking; else delete extra.thinking;
          return { modelId: m.modelID || m.id || key, displayName: m.name || key, contextWindow: limit.context,
            maxOutputTokens: options.maxOutputTokens !== undefined ? options.maxOutputTokens : (options.maxTokens !== undefined ? options.maxTokens : limit.output),
            reasoningEffort: effort, thinkingBudget: budget,
            temperature: options.temperature, topP: option('topP', 'top_p'), frequencyPenalty: option('frequencyPenalty', 'frequency_penalty'), presencePenalty: option('presencePenalty', 'presence_penalty'),
            extraBody: extra, capabilities: { streaming: caps.streaming !== false, thinking: caps.reasoning === false ? false : (caps.reasoning ? caps.reasoning.supported !== false : m.reasoning !== false),
              vision: Array.isArray(caps.input) ? caps.input.indexOf('image') >= 0 : !!(m.attachment || (m.modalities && Array.isArray(m.modalities.input) && m.modalities.input.indexOf('image') >= 0)), tools: caps.tools !== undefined ? !!caps.tools : !!m.tool_call } };
        });
        var chosenKey = selection.indexOf(id + '/') === 0 ? selection.slice(id.length + 1).split('#')[0] : '';
        var chosen = chosenKey && rawModels[chosenKey] ? (rawModels[chosenKey].modelID || rawModels[chosenKey].id || chosenKey) : (models[0] && models[0].modelId);
        var customHeaders = {}, importedHeaders = p.headers || settings.headers || {};
        Object.keys(importedHeaders).forEach(function (key) { var v = credential(importedHeaders[key]); if (v) customHeaders[key] = v; });
        return cpNormalizeProfile({ id: id, name: p.name || id, protocol: protocol, baseUrl: settings.baseURL || (template && template.baseUrl),
          apiKey: credential(settings.apiKey), customHeaders: customHeaders, models: models, model: chosen });
      });
      var active = providers.filter(function (p) { return selection.indexOf(p.id + '/') === 0; })[0];
      var next = normalizeConfig({ providers: providers, activeProviderId: active && active.id, agentMode: state.agentMode, agentPrompts: state.agentPrompts });
      commit(next); return this.list();
    },
    exportOpenCode: function (includeSecrets) {
      var out = { $schema: 'https://opencode.ai/config.json', providers: Object.create(null) };
      state.providers.forEach(function (p) {
        var models = Object.create(null), settings = { baseURL: p.baseUrl };
        if (includeSecrets === true && p.apiKey) settings.apiKey = p.apiKey;
        p.models.forEach(function (m) {
          var opts = { reasoningEffort: m.reasoningEffort }, body = {};
          ['temperature', 'topP', 'frequencyPenalty', 'presencePenalty'].forEach(function (key) { if (m[key] !== null) opts[key] = m[key]; });
          if (m.thinkingBudget && p.protocol === 'anthropic' && m.reasoningEffort !== 'none') body.thinking = { type: 'enabled', budget_tokens: m.thinkingBudget };
          body = cpMerge(body, m.extraBody);
          if (body.thinking && body.thinking.type !== 'enabled') delete body.thinking.budget_tokens;
          var limit = { output: m.maxOutputTokens }; if (m.contextWindow) limit.context = m.contextWindow;
          models[m.modelId] = { name: m.displayName, limit: limit, settings: opts, body: body,
            capabilities: { tools: m.capabilities.tools, input: m.capabilities.vision ? ['text', 'image'] : ['text'], output: ['text'], reasoning: { supported: m.capabilities.thinking } } };
        });
        out.providers[p.id] = { name: p.name, package: '@opencode/ai/providers/' + (p.protocol === 'anthropic' ? 'anthropic-compatible' : 'openai-compatible'), settings: settings, models: models };
        if (includeSecrets === true && Object.keys(p.customHeaders).length) out.providers[p.id].headers = cpClone(p.customHeaders);
        if (p.id === state.activeProviderId && p.model) out.model = p.id + '/' + p.model;
      });
      return JSON.stringify(out, null, 2);
    },
    subscribe: function (callback) {
      listeners.push(callback);
      return function () { listeners = listeners.filter(function (fn) { return fn !== callback; }); };
    },
    history: {
      list: function (providerId) { return cpClone(histories.filter(function (h) { return !providerId || h.providerId === providerId; })); },
      get: function (id) {
        var found = histories.filter(function (h) { return h.id === id; })[0];
        return found ? cpClone(found) : null;
      },
      save: function (raw) {
        var h = validHistory(raw);
        h.updatedAt = Date.now();
        var next = [h].concat(histories.filter(function (old) { return old.id !== h.id; })).slice(0, 30);
        write(cpHistoryKey, next);
        histories = next;
        return cpClone(h);
      },
      remove: function (id) {
        var next = histories.filter(function (h) { return h.id !== id; });
        write(cpHistoryKey, next);
        histories = next;
      }
    }
  };
})();
