/** Direct provider HTTP client; deliberately does not use core/CSRF helpers. */
var cpClient = (function () {
  var nativeRequests = Object.create(null), nativeEventsInstalled = false;
  function nativeFetch(bridge, url, init, timeoutMs) {
    // A single dispatcher multiplexes concurrent requests. Late events after
    // cancellation/completion are ignored; never retry a native POST via fetch.
    if (!nativeEventsInstalled) {
      var previous = cpGlobal.__agyNativeHttpEvent;
      cpGlobal.__agyNativeHttpEvent = function (id, type, payload) {
        if (Object.prototype.hasOwnProperty.call(nativeRequests, id)) nativeRequests[id](type, payload);
        else if (typeof previous === 'function') previous(id, type, payload);
      };
      nativeEventsInstalled = true;
    }
    return new Promise(function (resolve, reject) {
      var id = cpId('cp-http'), opened = false, finished = false, streamController;
      function detach() {
        finished = true;
        delete nativeRequests[id];
        init.signal.removeEventListener('abort', onAbort);
      }
      function abortNative() {
        try { if (typeof bridge.abortRequest === 'function') bridge.abortRequest(cpGlobal.__AG_NATIVE_BRIDGE_TOKEN__ || '', id); } catch (_) { /* Local cleanup still runs. */ }
      }
      function fail(error) {
        if (finished) return;
        detach();
        if (streamController) streamController.error(error);
        reject(error);
        abortNative();
      }
      function onAbort() {
        var error = new Error('Request cancelled (aborted).'); error.name = 'AbortError'; fail(error);
      }
      var stream = new cpGlobal.ReadableStream({
        start: function (controller) { streamController = controller; },
        cancel: function () { if (!finished) { detach(); abortNative(); } }
      });
      nativeRequests[id] = function (type, payload) {
        if (finished) return;
        try {
          if (type === 'error') { fail(new Error(String(payload || 'Native HTTP request failed.'))); return; }
          if (type === 'open') {
            if (opened) throw new Error('Native HTTP response opened twice.');
            var response = new cpGlobal.Response(stream, { status: payload.status, statusText: payload.statusText || '', headers: payload.headers || {} });
            opened = true; resolve(response);
          } else if (type === 'chunk') {
            if (!opened) throw new Error('Native HTTP body arrived before response headers.');
            // Preserve raw UTF-8 bytes across native chunks. streamResponse's
            // streaming TextDecoder (and Response.text/json) handles split codepoints.
            var binary = cpGlobal.atob(payload), bytes = new Uint8Array(binary.length);
            for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
            streamController.enqueue(bytes);
          } else if (type === 'end') {
            if (!opened) throw new Error('Native HTTP request ended before response headers.');
            detach(); streamController.close();
          }
        } catch (error) { fail(error); }
      };
      init.signal.addEventListener('abort', onAbort, { once: true });
      if (init.signal.aborted) { onAbort(); return; }
      try {
        var requestHeaders = Object.create(null);
        init.headers.forEach(function (value, key) { requestHeaders[key] = value; });
        bridge.startRequest(cpGlobal.__AG_NATIVE_BRIDGE_TOKEN__ || '', id, JSON.stringify({ url: url, method: init.method, headers: requestHeaders, body: init.body || null, timeoutMs: timeoutMs }));
      } catch (error) { fail(error); }
    });
  }
  function safeError(profile, text) {
    var out = String(text || 'Provider request failed.');
    var secrets = [profile.apiKey, profile.customUserAgent];
    Object.keys(profile.customHeaders || {}).forEach(function (key) { secrets.push(profile.customHeaders[key]); });
    secrets.forEach(function (secret) { if (secret && secret.length > 3) out = out.split(secret).join('[redacted]'); });
    return out.slice(0, 700);
  }
  function headers(profile, post) {
    var h = new Headers({ Accept: post ? 'text/event-stream, application/json' : 'application/json' });
    h.set('User-Agent', cpUserAgent(profile));
    if (profile.protocol === 'anthropic') {
      h.set('anthropic-version', '2023-06-01');
      h.set('anthropic-dangerous-direct-browser-access', 'true');
      if (profile.apiKey) h.set('x-api-key', profile.apiKey);
    } else if (profile.apiKey) h.set('Authorization', 'Bearer ' + profile.apiKey);
    Object.keys(profile.customHeaders).forEach(function (key) { h.set(key, profile.customHeaders[key]); });
    if (post) h.set('Content-Type', 'application/json');
    return h;
  }
  function begin(profile, path, body, opts) {
    opts = opts || {};
    var bridge = cpGlobal.AgyNativeHttp;
    var useNative = !!bridge && typeof bridge.startRequest === 'function' && !!cpGlobal.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!useNative && typeof cpGlobal.fetch !== 'function') throw new Error('This WebView does not support fetch.');
    var controller = new AbortController();
    var timedOut = false;
    var timeoutMs = cpNumber(opts.timeoutMs, body ? 180000 : 20000, 1, 1800000, true, 'Timeout');
    var timer = cpGlobal.setTimeout(function () { timedOut = true; controller.abort(); }, timeoutMs);
    var forwardAbort = function () { controller.abort(); };
    if (opts.signal) {
      if (opts.signal.aborted) controller.abort();
      else opts.signal.addEventListener('abort', forwardAbort, { once: true });
    }
    function cleanup() {
      cpGlobal.clearTimeout(timer);
      if (opts.signal) opts.signal.removeEventListener('abort', forwardAbort);
    }
    async function request() {
      if (controller.signal.aborted) throw new Error('Request cancelled (aborted).');
      var init = {
        method: body ? 'POST' : 'GET', headers: headers(profile, !!body),
        body: body ? JSON.stringify(body) : undefined, signal: controller.signal,
        credentials: 'omit', cache: 'no-store', redirect: 'error', referrerPolicy: 'no-referrer'
      };
      var response = await (useNative ? nativeFetch(bridge, profile.baseUrl + path, init, timeoutMs) : cpGlobal.fetch(profile.baseUrl + path, init));
      if (!response.ok) {
        var detail = '';
        try {
          var raw = await response.text();
          try { var parsed = JSON.parse(raw); detail = (parsed.error && (parsed.error.message || parsed.error)) || parsed.message || parsed.detail || raw; }
          catch (e) { detail = raw; }
        } catch (e) { /* HTTP status is enough if the body is unavailable. */ }
        var error = new Error('HTTP ' + response.status + ': ' + safeError(profile, typeof detail === 'string' ? detail : JSON.stringify(detail)));
        error.status = response.status;
        throw error;
      }
      return response;
    }
    return {
      request: request, cleanup: cleanup, signal: controller.signal,
      error: function (err) {
        if (timedOut) return new Error('Request timed out after ' + timeoutMs + ' ms. Check the Base URL and provider availability.');
        if (controller.signal.aborted || (err && err.name === 'AbortError')) {
          var aborted = new Error('Request cancelled (aborted).'); aborted.name = 'AbortError'; return aborted;
        }
        var text = err && err.message ? err.message : String(err);
        if (/failed to fetch|networkerror|network request failed|load failed/i.test(text)) text += useNative ? ' Check the URL, TLS certificate and Android network access.' : ' Check the URL, TLS certificate, CORS permissions and Android network access. HTTP endpoints may be blocked by mixed-content rules.';
        var next = new Error(safeError(profile, text));
        if (err && err.status) next.status = err.status;
        return next;
      }
    };
  }
  function textContent(content) {
    if (typeof content === 'string') return content;
    if (Array.isArray(content) && content.every(function (block) { return block && block.type === 'text' && typeof block.text === 'string'; })) {
      return content.map(function (block) { return block.text; }).join('\n');
    }
    throw new Error('This chat client supports text messages only.');
  }
  function buildBody(profile, messages, opts) {
    if (!Array.isArray(messages) || !messages.length || messages.length > 400) throw new Error('Pass between 1 and 400 text messages.');
    var system = opts.systemPrompt !== undefined ? cpText(opts.systemPrompt, 100000) : profile.systemPrompt;
    if (opts.agentMode) {
      var mode = cpStore.agentModes().filter(function (m) { return m.id === opts.agentMode; })[0];
      if (!mode) throw new Error('Unknown agent mode.');
      system = [mode.systemPrompt, system].filter(Boolean).join('\n\n');
    }
    var items = messages.map(function (m) {
      if (!m || !/^(system|developer|user|assistant)$/.test(m.role)) throw new Error('Supported message roles: system, developer, user, assistant.');
      return { role: m.role, content: textContent(m.content) };
    });
    var modelId = cpText(opts.model || profile.model, 500).trim();
    if (!modelId) throw new Error('Choose a model ID in Providers before sending a message.');
    var model = cpSelectedModel(profile, modelId);
    var body = { model: modelId, stream: opts.stream !== false && model.capabilities.streaming };
    if (!body.model) throw new Error('Choose a model ID in Providers before sending a message.');
    body.max_tokens = cpNumber(opts.maxOutputTokens === undefined ? opts.maxTokens : opts.maxOutputTokens, model.maxOutputTokens, 1, 1000000, true, 'Max tokens');
    var temperature = cpNumber(opts.temperature, model.temperature, 0, profile.protocol === 'anthropic' ? 1 : 2, false, 'Temperature');
    if (temperature !== null) body.temperature = temperature;
    var topP = cpNumber(opts.topP, model.topP, 0, 1, false, 'Top P');
    if (topP !== null) body.top_p = topP;
    var effort = opts.reasoningEffort === undefined ? model.reasoningEffort : opts.reasoningEffort;
    if (cpEfforts.indexOf(effort) < 0) throw new Error('Invalid reasoning effort.');
    if (profile.protocol === 'anthropic') {
      var parts = system ? [system] : [];
      body.messages = [];
      items.forEach(function (m) {
        if (m.role === 'system' || m.role === 'developer') parts.push(m.content);
        else {
          var previous = body.messages[body.messages.length - 1];
          if (previous && previous.role === m.role) previous.content += '\n\n' + m.content;
          else body.messages.push(m);
        }
      });
      if (parts.length) body.system = parts.join('\n\n');
      if (model.capabilities.thinking && effort !== 'none') {
        var budgets = { low: 1024, medium: 4096, high: 8192, xhigh: 16384 };
        var budget = cpNumber(opts.thinkingBudget, model.thinkingBudget, 0, 1000000, true, 'Thinking budget');
        if (budget === null) budget = Math.min(budgets[effort], body.max_tokens - 1);
        body.thinking = { type: 'enabled', budget_tokens: budget };
      }
    } else {
      body.messages = system ? [{ role: 'system', content: system }].concat(items) : items;
      ['frequencyPenalty', 'presencePenalty'].forEach(function (key) {
        var val = cpNumber(opts[key], model[key], -2, 2, false, key);
        if (val !== null) body[key === 'frequencyPenalty' ? 'frequency_penalty' : 'presence_penalty'] = val;
      });
      if (model.capabilities.thinking && effort !== 'none') body.reasoning_effort = effort;
      // Official reasoning models reject the legacy max_tokens field.
      if (new URL(profile.baseUrl).hostname === 'api.openai.com' && /^(?:o\d|gpt-[5-9])/.test(modelId)) {
        body.max_completion_tokens = body.max_tokens; delete body.max_tokens;
      }
      if (body.stream) body.stream_options = { include_usage: true };
    }
    if (!items.some(function (m) { return m.role === 'user'; })) throw new Error('At least one user message is required.');
    var extra = cpMerge(model.extraBody, cpJsonObject(opts.extraBody));
    // Routing, transcript and streaming are owned by this client, not extraBody.
    ['model', 'messages', 'system', 'stream'].forEach(function (key) { if (Object.prototype.hasOwnProperty.call(extra, key)) throw new Error('extraBody cannot override ' + key + '; use the matching chat option.'); });
    body = cpMerge(body, extra);
    if (profile.protocol === 'openai' && Object.prototype.hasOwnProperty.call(extra, 'max_completion_tokens')) delete body.max_tokens;
    else if (profile.protocol === 'openai' && Object.prototype.hasOwnProperty.call(extra, 'max_tokens')) delete body.max_completion_tokens;
    if (profile.protocol === 'anthropic') {
      if (body.thinking && body.thinking.type !== 'enabled') delete body.thinking.budget_tokens;
      if (body.thinking && (body.thinking.type === 'enabled' || body.thinking.type === 'adaptive')) {
        delete body.temperature; delete body.top_p; delete body.top_k;
      }
      if (body.thinking && body.thinking.type === 'enabled') {
        var n = body.thinking.budget_tokens;
        if (!Number.isInteger(n) || n < 1024 || n >= body.max_tokens) throw new Error('Anthropic thinking budget must be at least 1024 and below max output tokens.');
      }
    }
    return body;
  }
  // Incremental line parsing accepts LF, CRLF (even split across chunks), and CR.
  function eventParser(consume) {
    var pending = '', data = [], event = '', done = false;
    function dispatch() {
      if (data.length && !done) done = consume(event, data.join('\n')) === false;
      data = []; event = '';
    }
    function line(value) {
      if (!value) { dispatch(); return; }
      if (value.charAt(0) === ':') return;
      var colon = value.indexOf(':');
      var field = colon < 0 ? value : value.slice(0, colon);
      var text = colon < 0 ? '' : value.slice(colon + 1).replace(/^ /, '');
      if (field === 'data') data.push(text);
      else if (field === 'event') event = text;
    }
    return {
      push: function (chunk, eof) {
        if (done) return false;
        pending += chunk;
        if (pending.length + data.join('').length > 2000000) throw new Error('Provider stream event exceeds the 2 MB safety limit.');
        var start = 0;
        for (var i = 0; i < pending.length; i++) {
          var c = pending.charAt(i);
          if (c !== '\r' && c !== '\n') continue;
          if (c === '\r' && i === pending.length - 1 && !eof) break;
          line(pending.slice(start, i));
          if (c === '\r' && pending.charAt(i + 1) === '\n') i++;
          start = i + 1;
          if (done) break;
        }
        pending = pending.slice(start);
        if (eof && !done) { if (pending) line(pending); pending = ''; dispatch(); }
        return !done;
      }
    };
  }
  async function streamResponse(response, consume, signal) {
    var parser = eventParser(consume);
    if (!response.body || typeof response.body.getReader !== 'function') {
      parser.push(await response.text(), true);
      return;
    }
    var reader = response.body.getReader();
    var decoder = new TextDecoder('utf-8');
    var onAbort = function () { reader.cancel().catch(function () {}); };
    signal.addEventListener('abort', onAbort, { once: true });
    try {
      while (true) {
        if (signal.aborted) throw new Error('Request cancelled (aborted).');
        var item = await reader.read();
        if (signal.aborted) throw new Error('Request cancelled (aborted).');
        if (item.done) { parser.push(decoder.decode(), true); break; }
        if (!parser.push(decoder.decode(item.value, { stream: true }), false)) { await reader.cancel(); break; }
      }
    } finally {
      signal.removeEventListener('abort', onAbort);
      try { await reader.cancel(); } catch (e) { /* Already closed. */ }
      reader.releaseLock();
    }
  }
  function resolveProfile(value) {
    var p = typeof value === 'string' ? cpStore.get(value) : (value || cpStore.active());
    if (!p) throw new Error('Add and save a provider in Providers first.');
    return cpNormalizeProfile(p);
  }
  return {
    fetchModels: async function (value, opts) {
      var profile = resolveProfile(value);
      var request = begin(profile, '/models', null, opts);
      try {
        var response = await request.request();
        var json = await response.json();
        var data = Array.isArray(json) ? json : (json.data || json.models);
        if (!Array.isArray(data)) throw new Error('The /models endpoint did not return a model list. Enter a model ID manually if this provider does not support discovery.');
        var seen = Object.create(null);
        data.slice(0, 4000).forEach(function (m) {
          var id = typeof m === 'string' ? m : m && (m.id || m.name || m.model);
          if (typeof id === 'string' && id.length && id.length <= 500) seen[id] = true;
        });
        return Object.keys(seen).sort().slice(0, 2000);
      } catch (err) { throw request.error(err); }
      finally { request.cleanup(); }
    },
    testConnection: async function (profile, opts) {
      var start = cpGlobal.performance && cpGlobal.performance.now ? cpGlobal.performance.now() : Date.now();
      try {
        var models = await this.fetchModels(profile, opts);
        return { ok: true, latencyMs: Math.round((cpGlobal.performance && cpGlobal.performance.now ? cpGlobal.performance.now() : Date.now()) - start), modelCount: models.length };
      } catch (err) {
        return { ok: false, latencyMs: Math.round((cpGlobal.performance && cpGlobal.performance.now ? cpGlobal.performance.now() : Date.now()) - start), status: err.status || 0, error: err.message };
      }
    },
    chat: async function (messages, opts) {
      opts = opts || {};
      var profile = resolveProfile(opts.provider || opts.providerId);
      var body = buildBody(profile, messages, opts);
      var request = begin(profile, profile.protocol === 'anthropic' ? '/messages' : '/chat/completions', body, opts);
      var startedAt = Date.now(), firstTokenAt = null;
      var result = { content: '', reasoning: '', model: body.model, providerId: profile.id, usage: null, finishReason: null, latencyMs: null, tokensPerSecond: null };
      var terminal = false;
      function stamp() { if (firstTokenAt === null) firstTokenAt = Date.now(); }
      function append(text) {
        if (!text || typeof text !== 'string') return;
        stamp();
        result.content += text;
        if (result.content.length > 2000000) throw new Error('Provider response exceeds the 2 MB safety limit.');
        if (typeof opts.onToken === 'function') opts.onToken(text, result.content);
      }
      function appendReasoning(text) {
        if (!text || typeof text !== 'string') return;
        stamp(); result.reasoning += text;
        if (result.reasoning.length > 2000000) throw new Error('Provider reasoning exceeds the 2 MB safety limit.');
        if (typeof opts.onReasoning === 'function') opts.onReasoning(text, result.reasoning);
      }
      function reasoning(delta) {
        // Providers sometimes send both a summary and details for the same tokens.
        var text = delta.reasoning_content || delta.reasoning || delta.reasoning_text || delta.thinking;
        if (typeof text === 'string') appendReasoning(text);
        else if (Array.isArray(delta.reasoning_details)) delta.reasoning_details.forEach(function (item) {
          if (item && (item.type === 'reasoning.text' || item.type === 'reasoning.summary')) appendReasoning(item.text || item.summary);
        });
      }
      function block(item) {
        if (!item) return;
        if (item.type === 'text' || item.type === 'output_text') append(item.text);
        if (item.type === 'thinking') appendReasoning(item.thinking);
        if (item.type === 'tool_use') throw new Error('This text chat has no tool runner. Disable tools / tool_choice in extraBody or use the main agent.');
      }
      function hasTools(message) { return (Array.isArray(message.tool_calls) ? message.tool_calls.length > 0 : !!message.tool_calls) || !!message.function_call; }
      function consume(event, data) {
        if (data.trim() === '[DONE]') { terminal = true; return false; }
        var json;
        try { json = JSON.parse(data); } catch (e) { throw new Error('Invalid JSON in provider stream event.'); }
        if (!json || typeof json !== 'object') throw new Error('Invalid provider stream event.');
        if (event === 'error' || json.error || json.type === 'error') throw new Error(safeError(profile, (json.error && (json.error.message || json.error)) || json.message || 'Provider stream error.'));
        if (json.model) result.model = json.model;
        if (json.usage) result.usage = Object.assign({}, result.usage || {}, json.usage);
        if (/^response\.(reasoning_summary_text|reasoning_text)\.delta$/.test(json.type)) appendReasoning(json.delta);
        if (json.type === 'response.output_text.delta') append(json.delta);
        if (json.type === 'response.failed' || json.type === 'response.incomplete') throw new Error('Provider response failed or was incomplete.');
        if (json.type === 'response.completed') {
          if (json.response && json.response.usage) result.usage = json.response.usage;
          terminal = true; return false;
        }
        if (profile.protocol === 'anthropic') {
          if (json.type === 'message_start' && json.message) {
            if (json.message.model) result.model = json.message.model;
            if (json.message.usage) result.usage = Object.assign({}, result.usage || {}, json.message.usage);
          }
          if (json.type === 'content_block_start') block(json.content_block);
          if (json.type === 'content_block_delta' && json.delta && json.delta.type === 'text_delta') append(json.delta.text);
          if (json.type === 'content_block_delta' && json.delta && json.delta.type === 'thinking_delta') appendReasoning(json.delta.thinking);
          if (json.type === 'message_delta' && json.delta) result.finishReason = json.delta.stop_reason || result.finishReason;
          if (json.type === 'message_stop') { terminal = true; return false; }
        } else if (Array.isArray(json.choices) && json.choices[0]) {
          var choice = json.choices[0];
          var delta = choice.delta || choice.message || {};
          reasoning(delta);
          if (hasTools(delta)) throw new Error('This text chat has no tool runner. Disable tools / tool_choice in extraBody or use the main agent.');
          if (typeof delta.content === 'string') append(delta.content);
          if (typeof delta.refusal === 'string') append(delta.refusal);
          if (choice.finish_reason) result.finishReason = choice.finish_reason;
        }
        return true;
      }
      try {
        var response = await request.request();
        var contentType = (response.headers.get('Content-Type') || '').toLowerCase();
        if (contentType.indexOf('text/event-stream') >= 0 || (body.stream && contentType.indexOf('json') < 0)) {
          await streamResponse(response, consume, request.signal);
          if (!terminal && !result.finishReason) throw new Error('Provider stream ended before completion. The response may be incomplete.');
        } else {
          var json = await response.json();
          if (json.error) throw new Error(safeError(profile, json.error.message || json.error));
          if (json.model) result.model = json.model;
          result.usage = json.usage || null;
          if (profile.protocol === 'anthropic' && Array.isArray(json.content)) {
            json.content.forEach(block);
            result.finishReason = json.stop_reason || null;
          } else if (Array.isArray(json.choices) && json.choices[0]) {
            var choice = json.choices[0];
            if (choice.message) {
              reasoning(choice.message);
              if (hasTools(choice.message)) throw new Error('This text chat has no tool runner. Use the main agent for tool execution.');
            }
            append(textContent((choice.message && (choice.message.content || choice.message.refusal)) || ''));
            result.finishReason = choice.finish_reason || null;
          } else throw new Error('The provider returned an unsupported chat response. Check the selected protocol.');
        }
        result.durationMs = Math.max(1, Date.now() - startedAt);
        result.latencyMs = Math.max(0, (firstTokenAt === null ? Date.now() : firstTokenAt) - startedAt);
        var completion = result.usage && (result.usage.completion_tokens === undefined ? result.usage.output_tokens : result.usage.completion_tokens);
        if (typeof completion === 'number' && isFinite(completion) && completion >= 0) result.tokensPerSecond = Math.round(completion / (result.durationMs / 1000) * 10) / 10;
        if (typeof opts.onUsage === 'function' && result.usage) opts.onUsage(cpClone(result.usage));
        return result;
      } catch (err) { throw request.error(err); }
      finally { request.cleanup(); }
    }
  };
})();
