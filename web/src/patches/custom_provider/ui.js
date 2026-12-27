/** Accessible, lazily-created drawer. All user/provider content uses textContent. */
var cpUI = (function () {
  var root = null, refs = {}, draft = null, dirty = false, tab = 'chat';
  var conversation = null, busy = false, aborter = null, returnFocus = null;
  var renderTimer = null, transferUrl = null, formRequest = null, formRevision = 0;
  var editingModelId = '', reasoningOpen = Object.create(null), transferFormat = 'native';
  var agentPromptDirty = false;
  var modelFields = ['displayName', 'contextWindow', 'reasoningEffort', 'thinkingBudget', 'temperature', 'topP', 'frequencyPenalty', 'presencePenalty'];

  function find(id) { return root.querySelector('#agy-cp-' + id); }
  function action(name) { return root.querySelector('[data-cp-action="' + name + '"]'); }
  function field(name) { return refs.form.elements.namedItem(name); }
  function status(message, kind, provider) {
    var target = provider ? refs.providerStatus : refs.status;
    target.textContent = message || '';
    target.dataset.state = kind || 'info';
  }
  function safely(fn) {
    try { return fn(); } catch (e) { status(e.message, 'error', tab === 'providers'); return null; }
  }
  function discardDraft() { return !dirty || cpGlobal.confirm('Discard unsaved provider changes?'); }
  function fillOptions(select, options, selected, empty) {
    select.replaceChildren();
    if (empty !== undefined) { var first = cpElement('option', '', empty); first.value = ''; select.appendChild(first); }
    options.forEach(function (item) {
      var option = cpElement('option', '', item.name || item.title || item.id);
      option.value = item.id;
      select.appendChild(option);
    });
    select.value = selected || '';
  }
  function modelOptions() {
    var models = draft && draft.models || [];
    fillOptions(field('fetchedModel'), models.map(function (m) { return { id: m.modelId, name: m.displayName === m.modelId ? m.modelId : m.displayName + ' (' + m.modelId + ')' }; }), editingModelId, models.length ? 'Choose a catalog model…' : 'Fetch Models or add a model');
    refs.models.replaceChildren();
    models.forEach(function (m) { var option = cpElement('option'); option.value = m.modelId; refs.models.appendChild(option); });
  }
  function fillModel(model) {
    editingModelId = model ? model.modelId : '';
    var m = model || cpNormalizeModel({ modelId: 'new-model' }, draft);
    field('model').value = model ? m.modelId : '';
    modelFields.forEach(function (key) { field(key).value = m[key] == null ? '' : m[key]; });
    field('maxTokens').value = m.maxOutputTokens;
    field('extraBody').value = JSON.stringify(m.extraBody, null, 2);
    ['streaming', 'thinking', 'vision', 'tools'].forEach(function (key) { field('cap-' + key).checked = m.capabilities[key]; });
  }
  function loadDraft(profile) {
    if (formRequest) { formRequest.abort(); formRequest = null; }
    formRevision++;
    draft = cpClone(profile); dirty = false;
    ['name', 'baseUrl', 'apiKey', 'protocol', 'systemPrompt', 'clientIdentity', 'customUserAgent'].forEach(function (name) { field(name).value = draft[name] == null ? '' : draft[name]; });
    updateIdentity();
    fillModel(draft.model ? cpSelectedModel(draft) : null);
    field('customHeaders').value = JSON.stringify(draft.customHeaders || {}, null, 2);
    field('temperature').max = draft.protocol === 'anthropic' ? '1' : '2';
    field('apiKey').type = 'password'; action('reveal-key').textContent = 'Show';
    modelOptions(); refresh(); status('', 'info', true);
    action('fetch-models').disabled = busy;
    action('test').disabled = busy;
  }
  function readDraft() {
    var next = cpClone(draft);
    ['name', 'baseUrl', 'apiKey', 'protocol', 'systemPrompt', 'customHeaders', 'clientIdentity', 'customUserAgent'].forEach(function (name) { next[name] = field(name).value; });
    var id = field('model').value.trim();
    if (id) {
      var m = { modelId: id, maxOutputTokens: field('maxTokens').value, extraBody: field('extraBody').value, capabilities: {} };
      modelFields.forEach(function (key) { m[key] = field(key).value; });
      ['streaming', 'thinking', 'vision', 'tools'].forEach(function (key) { m.capabilities[key] = field('cap-' + key).checked; });
      var index = next.models.map(function (model) { return model.modelId; }).indexOf(editingModelId);
      if (index < 0) next.models.push(m); else next.models[index] = m;
      next.model = id;
    } else if (editingModelId) throw new Error('Model ID is required. Use Remove model to delete it.');
    return cpNormalizeProfile(next);
  }
  function updateIdentity() {
    var custom = field('clientIdentity').value === 'custom';
    find('custom-user-agent').hidden = !custom;
    field('customUserAgent').required = custom;
    field('customUserAgent').disabled = !custom || busy;
  }
  function newConversation() {
    var active = cpStore.active();
    conversation = active ? { id: cpId('chat'), providerId: active.id, title: 'New conversation', messages: [] } : null;
    renderHistory(); renderMessages();
  }
  function syncConversation() {
    var active = cpStore.active();
    if (busy) return;
    if (!active) conversation = null;
    else if (!conversation || conversation.providerId !== active.id) conversation = cpStore.history.list(active.id)[0] || { id: cpId('chat'), providerId: active.id, title: 'New conversation', messages: [] };
    renderHistory(); renderMessages();
  }
  function refresh() {
    if (!root) return;
    var providers = cpStore.list(), active = cpStore.active();
    fillOptions(refs.active, providers, active && active.id, providers.length ? undefined : 'No saved providers');
    fillOptions(refs.profiles, providers, draft && draft.id, draft && !cpStore.get(draft.id) ? 'Unsaved profile' : undefined);
    var model = active && active.model ? cpSelectedModel(active) : null;
    refs.providerLabel.textContent = model ? model.displayName : (active ? active.name : 'Choose a model');
    refs.modelPicker.title = active ? active.name + (active.model ? ': ' + active.model : '') : 'Connect a provider in Settings';
    fillOptions(refs.quickModel, active ? active.models.map(function (m) { return { id: m.modelId, name: m.displayName }; }) : [], active && active.model, active && active.models.length ? undefined : 'No models');
    refs.quickModel.disabled = busy || !active || !active.models.length;
    refs.effortLabel.textContent = model ? ({ none: 'off', medium: 'med' }[model.reasoningEffort] || model.reasoningEffort) : 'off';
    root.querySelectorAll('[data-cp-effort]').forEach(function (button) {
      button.setAttribute('aria-pressed', String(!!model && model.reasoningEffort === button.dataset.cpEffort));
      button.disabled = busy || !model || !model.capabilities.thinking;
    });
    var mode = cpStore.agentMode();
    fillOptions(refs.agentMode, cpStore.agentModes(), mode.id);
    refs.modelInfo.textContent = model ? (model.contextWindow ? model.contextWindow.toLocaleString() + ' context, ' : '') + model.maxOutputTokens.toLocaleString() + ' max output' + (model.capabilities.thinking ? '' : ', thinking disabled') : 'Configure a model in Settings';
    if (draft && !dirty) {
      var savedDraft = cpStore.get(draft.id);
      if (savedDraft) { draft = savedDraft; fillModel(draft.model ? cpSelectedModel(draft) : null); modelOptions(); }
    }
    if (refs.agentPrompt.dataset.mode !== mode.id || !agentPromptDirty) { refs.agentPrompt.value = mode.systemPrompt; refs.agentPrompt.dataset.mode = mode.id; agentPromptDirty = false; }
    action('delete-provider').disabled = busy || !draft || !cpStore.get(draft.id);
    action('activate').disabled = busy || !draft || !cpStore.get(draft.id) || (active && draft.id === active.id);
    refs.active.disabled = busy || !providers.length;
    refs.send.disabled = !busy && (!active || !active.model);
    if (!busy) syncConversation();
  }
  function renderHistory() {
    var active = cpStore.active();
    var saved = active ? cpStore.history.list(active.id) : [];
    fillOptions(refs.history, saved, conversation && conversation.id, conversation && !saved.some(function (h) { return h.id === conversation.id; }) ? 'New conversation' : (saved.length ? undefined : 'No saved conversations'));
    action('delete-chat').disabled = busy || !conversation || !cpStore.history.get(conversation.id);
  }
  function messageNode(message) {
    var article = cpElement('article', 'agy-cp-message agy-cp-' + message.role);
    var heading = cpElement('div', 'agy-cp-message-heading');
    var author = cpElement('div', 'agy-cp-message-author');
    author.appendChild(cpElement('span', '', message.role === 'user' ? 'You' : 'Assistant'));
    if (message.model) { var modelName = cpElement('span', 'agy-cp-message-model', message.model); modelName.title = message.agentMode || ''; author.appendChild(modelName); }
    heading.appendChild(author);
    var copy = cpElement('button', 'agy-cp-copy', 'Copy'); copy.type = 'button';
    copy.setAttribute('aria-label', 'Copy ' + (message.role === 'user' ? 'message' : 'response'));
    copy.addEventListener('click', function () { cpCopyText(message.content, copy); }); heading.appendChild(copy);
    article.appendChild(heading);
    if (message.reasoning) {
      var details = cpElement('details', 'agy-cp-reasoning');
      var key = conversation ? conversation.id + ':' + conversation.messages.indexOf(message) : '';
      details.open = !!reasoningOpen[key];
      details.addEventListener('toggle', function () { reasoningOpen[key] = details.open; });
      details.appendChild(cpElement('summary', '', 'Reasoning'));
      details.appendChild(cpElement('div', 'agy-cp-reasoning-text', message.reasoning));
      article.appendChild(details);
    }
    var body = cpElement('div', 'agy-cp-markdown');
    if (message.content) {
      if (message.role === 'assistant') cpRenderMarkdown(body, message.content);
      else body.textContent = message.content;
    } else body.textContent = busy ? 'Thinking…' : 'No response received.';
    article.appendChild(body);
    if (message.usage) {
      var input = message.usage.prompt_tokens === undefined ? message.usage.input_tokens : message.usage.prompt_tokens;
      var output = message.usage.completion_tokens === undefined ? message.usage.output_tokens : message.usage.completion_tokens;
      var stats = [];
      if (typeof input === 'number') stats.push(input.toLocaleString() + ' prompt');
      if (typeof output === 'number') stats.push(output.toLocaleString() + ' completion');
      if (typeof message.tokensPerSecond === 'number') stats.push(message.tokensPerSecond.toFixed(1) + ' tok/s');
      if (typeof message.latencyMs === 'number') stats.push(message.latencyMs + ' ms latency');
      var metrics = cpElement('small', 'agy-cp-metrics');
      stats.forEach(function (text) { metrics.appendChild(cpElement('span', '', text)); });
      article.appendChild(metrics);
    }
    if (message.incomplete && !busy) article.appendChild(cpElement('small', 'agy-cp-hint', 'Incomplete response. Not included in subsequent requests.'));
    return article;
  }
  function renderMessages() {
    if (!root) return;
    var nearBottom = refs.messages.scrollHeight - refs.messages.scrollTop - refs.messages.clientHeight < 110;
    refs.messages.replaceChildren();
    if (!conversation || !conversation.messages.length) {
      var empty = cpElement('div', 'agy-cp-empty');
      var active = cpStore.active();
      empty.appendChild(cpElement('h3', '', active && active.model ? 'What are you working on?' : 'Connect your model'));
      empty.appendChild(cpElement('p', '', active && active.model ? 'Ask a question or paste code to begin.' : 'Add a provider in Settings to start a conversation.'));
      if (!active || !active.model) {
        var setup = cpElement('button', 'agy-cp-button', 'Open Settings'); setup.type = 'button';
        setup.addEventListener('click', function () { selectTab('providers'); }); empty.appendChild(setup);
      }
      refs.messages.appendChild(empty);
    } else conversation.messages.forEach(function (message) { refs.messages.appendChild(messageNode(message)); });
    if (nearBottom) refs.messages.scrollTop = refs.messages.scrollHeight;
  }
  function scheduleMessage() {
    if (renderTimer !== null) return;
    renderTimer = cpGlobal.setTimeout(function () {
      renderTimer = null;
      var msgEl = refs.messages;
      if (!msgEl) return;
      var nearBottom = msgEl.scrollHeight - msgEl.scrollTop - msgEl.clientHeight < 110;
      var last = msgEl.lastElementChild;
      var message = conversation && conversation.messages[conversation.messages.length - 1];
      if (last && message && message.role === 'assistant') {
        last.replaceWith(messageNode(message));
        if (nearBottom) msgEl.scrollTop = msgEl.scrollHeight;
      }
    }, 90);
  }
  function setBusy(value) {
    busy = value;
    refs.send.textContent = value ? 'Stop' : 'Send';
    refs.send.setAttribute('aria-label', value ? 'Stop generating' : 'Send message');
    refs.prompt.readOnly = value;
    refs.messages.setAttribute('aria-busy', String(value));
    root.querySelectorAll('[data-cp-lock]').forEach(function (node) { node.disabled = value; });
    updateIdentity();
    refs.active.disabled = value;
    refs.history.disabled = value;
    if (!value) refresh();
  }
  function persistConversation() {
    if (!conversation) return;
    try { cpStore.history.save(conversation); renderHistory(); }
    catch (e) { status(e.message + ' The current conversation is still visible until this page closes.', 'error'); }
  }
  async function send(event) {
    event.preventDefault();
    if (busy) { if (aborter) aborter.abort(); return; }
    var text = refs.prompt.value.trim(), provider = cpStore.active();
    if (!text) return;
    if (text.length > 100000) { status('Message too long. Use fewer than 100000 characters.', 'error'); return; }
    if (!provider || !provider.model) { status('Save a provider and choose a model ID first.', 'error'); selectTab('providers'); return; }
    if (!conversation || conversation.providerId !== provider.id) newConversation();
    if (conversation.messages.length >= 198) { status('This conversation has reached its 200-message limit. Start a new chat.', 'error'); return; }
    conversation.messages.push({ role: 'user', content: text });
    if (conversation.title === 'New conversation') conversation.title = text.replace(/\s+/g, ' ').slice(0, 70);
    var outgoing = conversation.messages.filter(function (m) { return !m.incomplete && m.content; }).map(function (m) { return { role: m.role, content: m.content }; });
    var assistant = { role: 'assistant', content: '', reasoning: '', model: provider.model, agentMode: cpStore.agentMode().id, incomplete: true };
    conversation.messages.push(assistant);
    refs.prompt.value = ''; resizePrompt();
    aborter = new AbortController(); setBusy(true); renderMessages();
    status('Connecting to ' + provider.name + '…');
    persistConversation();
    try {
      var result = await cpClient.chat(outgoing, {
        provider: provider, signal: aborter.signal, agentMode: assistant.agentMode,
        onReasoning: function (_token, all) { status('Thinking with ' + provider.name + '…'); assistant.reasoning = all; scheduleMessage(); },
        onToken: function (_token, all) { if (!assistant.content) status('Receiving from ' + provider.name + '…'); assistant.content = all; scheduleMessage(); }
      });
      assistant.content = result.content; assistant.incomplete = false;
      assistant.reasoning = result.reasoning; assistant.model = result.model;
      assistant.usage = result.usage; assistant.latencyMs = result.latencyMs; assistant.tokensPerSecond = result.tokensPerSecond;
      status('Response complete.', 'success');
    } catch (e) { status(e.name === 'AbortError' ? 'Generation stopped.' : e.message, e.name === 'AbortError' ? 'info' : 'error'); }
    finally {
      if (renderTimer !== null) { cpGlobal.clearTimeout(renderTimer); renderTimer = null; }
      aborter = null;
      persistConversation();
      setBusy(false); renderMessages();
      if (!root.hidden && tab === 'chat') refs.prompt.focus();
    }
  }
  function resizePrompt() { refs.prompt.style.height = 'auto'; refs.prompt.style.height = Math.min(refs.prompt.scrollHeight || 48, 160) + 'px'; }
  function selectTab(value) {
    tab = value === 'providers' ? 'providers' : 'chat';
    root.querySelectorAll('[data-cp-tab]').forEach(function (node) {
      var selected = node.dataset.cpTab === tab;
      node.setAttribute('aria-selected', String(selected)); node.tabIndex = selected ? 0 : -1;
    });
    refs.chatPanel.hidden = tab !== 'chat'; refs.providersPanel.hidden = tab !== 'providers';
    refs.modelPicker.open = false;
    refs.effortPicker.open = false;
    if (tab === 'chat') refs.prompt.focus();
  }
  function updateTheme() {
    if (!root) return;
    var nodes = [cpDoc.body, cpDoc.documentElement], theme = '';
    nodes.some(function (node) {
      if (!node) return false;
      if (node.classList.contains('theme-light') || node.classList.contains('vscode-light') || node.dataset.theme === 'light' || node.dataset.colorMode === 'light') theme = 'light';
      else if (node.classList.contains('theme-dark') || node.classList.contains('vscode-dark') || node.dataset.theme === 'dark' || node.dataset.colorMode === 'dark') theme = 'dark';
      return !!theme;
    });
    if (!theme) theme = cpGlobal.__AG_RESOLVED_THEME__;
    if (theme !== 'dark' && theme !== 'light') theme = cpGlobal.matchMedia && cpGlobal.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
    root.dataset.theme = theme;
    var launcher = cpDoc.getElementById('agy-custom-provider-launcher');
    if (launcher) launcher.dataset.theme = theme;
  }
  async function probe(kind) {
    if (formRequest) return;
    var p = safely(readDraft);
    if (!p) return;
    var revision = formRevision;
    var request = new AbortController(); formRequest = request;
    action('fetch-models').disabled = true; action('test').disabled = true;
    status(kind === 'models' ? 'Fetching models…' : 'Testing GET /models…', 'info', true);
    try {
      if (kind === 'models') {
        var models = await cpClient.fetchModels(p, { signal: request.signal });
        if (revision !== formRevision) return;
        draft = p;
        models.forEach(function (id) { if (draft.models.length < 2000 && !draft.models.some(function (m) { return m.modelId === id; })) draft.models.push(cpNormalizeModel(id, draft)); });
        if (!draft.model && draft.models.length) draft.model = draft.models[0].modelId;
        fillModel(draft.model ? cpSelectedModel(draft) : null); dirty = true;
        modelOptions();
        status(models.length ? models.length + ' models loaded. Save to keep this list.' : 'Connected, but no models were listed. Enter a model ID manually.', models.length ? 'success' : 'info', true);
      } else {
        var result = await cpClient.testConnection(p, { signal: request.signal });
        if (revision !== formRevision) return;
        status(result.ok ? 'OK, ' + result.latencyMs + ' ms, ' + result.modelCount + ' models (GET /models)' : 'Error after ' + result.latencyMs + ' ms: ' + result.error, result.ok ? 'success' : 'error', true);
      }
    } catch (e) { if (revision === formRevision) status(e.message, 'error', true); }
    finally {
      if (revision === formRevision) { formRequest = null; action('fetch-models').disabled = busy; action('test').disabled = busy; }
    }
  }
  function exportConfig(format) {
    var include = refs.includeSecrets.checked;
    if (include && !cpGlobal.confirm('This export will contain API keys and custom headers in plain text. Continue?')) return;
    transferFormat = format === 'opencode' ? 'opencode' : 'native';
    refs.transfer.value = transferFormat === 'opencode' ? cpStore.exportOpenCode(include) : cpStore.exportConfig(include);
    refs.transferDetails.open = true;
    status(include ? 'Export prepared with secrets. Keep it private.' : 'Export prepared without API keys or custom headers.', 'success', true);
  }
  function importConfig(text, format) {
    if (busy || !discardDraft()) return;
    if (!cpGlobal.confirm('Replace all saved provider profiles with this configuration? Conversation history is kept on this device.')) return;
    safely(function () {
      if (format === 'opencode') cpStore.importOpenCode(text); else cpStore.importConfig(text);
      agentPromptDirty = false;
      loadDraft(cpStore.active() || cpStore.create('openai'));
      newConversation();
      status('Configuration imported. Select a provider and review its Base URL before sending.', 'success', true);
    });
  }
  function close() {
    if (!root || root.hidden) return;
    root.hidden = true;
    var launcher = cpDoc.getElementById('agy-custom-provider-launcher');
    if (launcher) launcher.setAttribute('aria-expanded', 'false');
    if (returnFocus && returnFocus.isConnected && returnFocus.focus) returnFocus.focus();
  }
  function keydown(event) {
    if (!root || root.hidden) return;
    if (event.key === 'Escape') { event.preventDefault(); event.stopImmediatePropagation(); close(); return; }
    if (event.key !== 'Tab') return;
    var focusable = Array.prototype.filter.call(root.querySelectorAll('button:not(:disabled), input:not(:disabled), textarea:not(:disabled), select:not(:disabled), a[href], summary, [tabindex="0"]'), function (node) {
      return !node.closest('[hidden]') && !node.classList.contains('agy-cp-copy-buffer') && (node.tagName === 'SUMMARY' || !node.closest('details') || node.closest('details').open);
    });
    if (!focusable.length) return;
    var first = focusable[0], last = focusable[focusable.length - 1], current = cpDoc.activeElement;
    if (event.shiftKey && (current === first || !root.contains(current))) { event.preventDefault(); last.focus(); }
    else if (!event.shiftKey && (current === last || !root.contains(current))) { event.preventDefault(); first.focus(); }
  }
  function ensure() {
    if (root) return true;
    if (!cpDoc.body) return false;
    root = cpElement('div', 'agy-cp'); root.id = 'agy-custom-provider'; root.hidden = true;
    // This is static application markup; never interpolate provider/user strings here.
    root.innerHTML = '<div class="agy-cp-backdrop" data-cp-action="backdrop"></div>' +
      '<section class="agy-cp-drawer" role="dialog" aria-modal="true" aria-labelledby="agy-cp-title">' +
      '<header class="agy-cp-header"><h2 id="agy-cp-title" class="agy-cp-sr">Custom AI</h2>' +
      '<details id="agy-cp-model-picker" class="agy-cp-model-picker"><summary aria-label="Choose model and provider"><span id="agy-cp-provider-label">Choose a model</span></summary>' +
      '<div class="agy-cp-model-popover"><label for="agy-cp-active">Provider</label><select id="agy-cp-active" data-cp-lock></select><label for="agy-cp-quick-model">Model</label><select id="agy-cp-quick-model" data-cp-lock></select><p class="agy-cp-hint" id="agy-cp-model-info"></p></div></details>' +
      '<div class="agy-cp-nav" role="tablist" aria-label="Custom AI views"><button type="button" id="agy-cp-tab-chat" role="tab" data-cp-tab="chat" aria-controls="agy-cp-chat-panel" aria-selected="true">Chat</button><button type="button" id="agy-cp-tab-providers" role="tab" data-cp-tab="providers" aria-controls="agy-cp-providers-panel" aria-selected="false" tabindex="-1">Settings</button></div>' +
      '<button type="button" class="agy-cp-close" data-cp-action="close" aria-label="Close custom AI">×</button></header>' +
      '<div id="agy-cp-chat-panel" class="agy-cp-chat-panel" role="tabpanel" aria-labelledby="agy-cp-tab-chat">' +
      '<div class="agy-cp-mode-toolbar"><details id="agy-cp-effort-picker" class="agy-cp-effort-picker"><summary>Reasoning <span id="agy-cp-effort-label">off</span></summary>' +
      '<div class="agy-cp-efforts" role="group" aria-label="Reasoning effort"><button type="button" data-cp-effort="none" data-cp-lock aria-label="Reasoning off">off</button><button type="button" data-cp-effort="low" data-cp-lock>low</button><button type="button" data-cp-effort="medium" data-cp-lock aria-label="Medium reasoning">med</button><button type="button" data-cp-effort="high" data-cp-lock>high</button><button type="button" data-cp-effort="xhigh" data-cp-lock aria-label="Extra high reasoning">xhigh</button></div></details>' +
      '<label class="agy-cp-sr" for="agy-cp-agent-mode">Mode</label><select id="agy-cp-agent-mode" title="Mode" data-cp-lock></select><button type="button" class="agy-cp-text-button agy-cp-new" data-cp-action="new-chat" data-cp-lock>+ New</button></div>' +
      '<div id="agy-cp-messages" class="agy-cp-messages" role="log" aria-label="Conversation" aria-live="off"></div>' +
      '<div id="agy-cp-status" class="agy-cp-status agy-cp-chat-status" role="status" aria-live="polite"></div>' +
      '<form id="agy-cp-chat-form" class="agy-cp-composer"><label class="agy-cp-sr" for="agy-cp-prompt">Message</label><div class="agy-cp-prompt-row"><textarea id="agy-cp-prompt" rows="1" maxlength="100000" placeholder="Message…" title="Enter to send, Shift+Enter for a new line"></textarea><button id="agy-cp-send" class="agy-cp-button agy-cp-primary" type="submit" aria-label="Send message">Send</button></div></form></div>' +
      '<div id="agy-cp-providers-panel" class="agy-cp-providers-panel" role="tabpanel" aria-labelledby="agy-cp-tab-providers" hidden>' +
      '<div class="agy-cp-template-row"><label for="agy-cp-template">Quick template</label><select id="agy-cp-template" data-cp-lock></select><button type="button" class="agy-cp-button" data-cp-action="add-profile" data-cp-lock>Add profile</button></div>' +
      '<div class="agy-cp-profile-row"><label class="agy-cp-sr" for="agy-cp-profiles">Saved profiles</label><select id="agy-cp-profiles" data-cp-lock></select><button type="button" class="agy-cp-text-button" data-cp-action="activate" data-cp-lock>Use in chat</button><button type="button" class="agy-cp-text-button agy-cp-danger" data-cp-action="delete-provider" data-cp-lock>Delete</button></div>' +
      '<form id="agy-cp-profile-form" class="agy-cp-profile-form" autocomplete="off">' +
      '<div class="agy-cp-form-grid"><label>Profile name<input name="name" maxlength="120" required data-cp-lock></label><label>Protocol<select name="protocol" data-cp-lock><option value="openai">OpenAI compatible</option><option value="anthropic">Anthropic compatible</option></select></label>' +
      '<label class="agy-cp-full">Client identity<select name="clientIdentity" data-cp-lock><option value="opencode">OpenCode</option><option value="claude-code">Claude Code</option><option value="codex">Codex</option><option value="cursor">Cursor</option><option value="custom">Custom</option></select><span class="agy-cp-hint">Sets User-Agent for native requests. Custom headers take priority.</span></label>' +
      '<label id="agy-cp-custom-user-agent" class="agy-cp-full" hidden>Custom User-Agent<input name="customUserAgent" maxlength="1000" placeholder="MyCodingClient/1.0" spellcheck="false" autocapitalize="none" data-cp-lock></label>' +
      '<label class="agy-cp-full">Base URL<input name="baseUrl" type="url" required placeholder="https://api.example.com/v1" spellcheck="false" autocapitalize="none" data-cp-lock></label>' +
      '<label class="agy-cp-full">API key <span class="agy-cp-hint">Optional for local servers</span><span class="agy-cp-key-row"><input name="apiKey" type="password" autocomplete="new-password" autocapitalize="none" spellcheck="false" data-cp-lock><button type="button" class="agy-cp-text-button" data-cp-action="reveal-key">Show</button></span></label>' +
      '<div class="agy-cp-catalog-title agy-cp-full"><h3>Model catalog</h3><p class="agy-cp-hint">Each model keeps its own limits, reasoning and request options. Saving selects the edited model.</p></div>' +
      '<label class="agy-cp-full">Catalog model<select name="fetchedModel" data-cp-lock></select></label>' +
      '<div class="agy-cp-full agy-cp-catalog-actions"><button type="button" class="agy-cp-text-button" data-cp-action="add-model" data-cp-lock>+ Add model</button><button type="button" class="agy-cp-text-button agy-cp-danger" data-cp-action="remove-model" data-cp-lock>Remove model</button></div>' +
      '<label>Model ID<input name="model" list="agy-cp-models" placeholder="Exact API model ID" maxlength="500" spellcheck="false" autocapitalize="none" data-cp-lock><datalist id="agy-cp-models"></datalist></label><label>Display name<input name="displayName" maxlength="500" placeholder="Friendly model name" data-cp-lock></label>' +
      '<label>Context window<input name="contextWindow" type="number" min="1" max="100000000" step="1" placeholder="Unknown / provider default" data-cp-lock></label><label>Max output tokens<input name="maxTokens" type="number" min="1" max="1000000" step="1" required data-cp-lock></label>' +
      '<label>Reasoning effort<select name="reasoningEffort" data-cp-lock><option value="none">None / provider default</option><option value="low">Low</option><option value="medium">Medium</option><option value="high">High</option><option value="xhigh">Extra high</option></select></label><label>Thinking budget (tokens)<input name="thinkingBudget" type="number" min="0" max="1000000" step="1" placeholder="Auto from effort (Anthropic ≥1024)" data-cp-lock></label>' +
      '<label>Temperature<input name="temperature" type="number" min="0" max="2" step="0.01" placeholder="Provider default" data-cp-lock></label><label>Top P<input name="topP" type="number" min="0" max="1" step="0.01" placeholder="Provider default" data-cp-lock></label>' +
      '<label>Frequency penalty<input name="frequencyPenalty" type="number" min="-2" max="2" step="0.01" placeholder="OpenAI-compatible only" data-cp-lock></label><label>Presence penalty<input name="presencePenalty" type="number" min="-2" max="2" step="0.01" placeholder="OpenAI-compatible only" data-cp-lock></label>' +
      '<fieldset class="agy-cp-full agy-cp-capabilities"><legend>Model capabilities</legend><label class="agy-cp-check"><input type="checkbox" name="cap-streaming" data-cp-lock>Streaming</label><label class="agy-cp-check"><input type="checkbox" name="cap-thinking" data-cp-lock>Thinking</label><label class="agy-cp-check"><input type="checkbox" name="cap-vision" data-cp-lock>Vision</label><label class="agy-cp-check"><input type="checkbox" name="cap-tools" data-cp-lock>Tools</label><p class="agy-cp-hint">Declare only features supported by your model. Vision/tools are catalog metadata; this drawer sends text only and does not execute tool calls. Context window is metadata, not automatic truncation.</p></fieldset>' +
      '<label class="agy-cp-full">Extra request body (JSON)<textarea name="extraBody" class="agy-cp-mono" rows="4" maxlength="100000" spellcheck="false" placeholder=\'{"provider":{"order":["provider-name"]},"options":{"num_ctx":128000}}\' data-cp-lock></textarea><span class="agy-cp-hint">Deep-merged last; arrays replace. model/messages/system/stream are reserved. Anthropic manual thinking requires a budget below max output; for adaptive-only models use {"thinking":{"type":"adaptive"},"output_config":{"effort":"high"}}. Sampling is omitted while thinking. Off omits mapped reasoning (provider default); extraBody overrides still apply.</span></label>' +
      '<label class="agy-cp-full">System prompt<textarea name="systemPrompt" rows="3" maxlength="100000" placeholder="Optional instructions for this provider" data-cp-lock></textarea></label>' +
      '<label class="agy-cp-full">Custom headers (JSON)<textarea name="customHeaders" class="agy-cp-mono" rows="3" spellcheck="false" placeholder=\'{"X-Custom-Header":"value"}\' data-cp-lock></textarea></label></div>' +
      '<div class="agy-cp-form-actions"><button type="submit" class="agy-cp-button agy-cp-primary" data-cp-lock>Save profile</button><button type="button" class="agy-cp-button" data-cp-action="fetch-models" data-cp-lock>Fetch Models</button><button type="button" class="agy-cp-button" data-cp-action="test" data-cp-lock>Test</button></div></form>' +
      '<div id="agy-cp-provider-status" class="agy-cp-status" role="status" aria-live="polite"></div>' +
      '<p class="agy-cp-hint">Test checks GET /models only; it does not generate a paid completion. A provider without model discovery can still chat with a manually entered model ID. Android uses the native HTTP bridge when available. Browser fallback requires provider CORS support; HTTPS pages may block local HTTP.</p>' +
      '<details class="agy-cp-settings-section"><summary>Conversation history</summary><div class="agy-cp-history-row"><label class="agy-cp-sr" for="agy-cp-history">Conversation history</label><select id="agy-cp-history" data-cp-lock></select><button type="button" class="agy-cp-text-button agy-cp-danger" data-cp-action="delete-chat" data-cp-lock>Delete chat</button></div></details>' +
      '<details class="agy-cp-agent-editor agy-cp-settings-section"><summary>Edit mode system prompt</summary><label for="agy-cp-agent-prompt" class="agy-cp-hint">Saved per mode. Instruction presets do not execute tools.</label><textarea id="agy-cp-agent-prompt" rows="3" maxlength="100000" data-cp-lock></textarea><button type="button" class="agy-cp-text-button" data-cp-action="save-agent-prompt" data-cp-lock>Save mode prompt</button></details>' +
      '<details id="agy-cp-transfer-details" class="agy-cp-transfer agy-cp-settings-section"><summary>Import / export</summary><p class="agy-cp-hint">Imports replace saved profiles, not history. Supports legacy provider/options and native providers/settings JSON. Environment/file references cannot resolve in this browser: enter keys manually. Other OpenCode agents, permissions and tools are not imported. Custom extraBody can contain secrets: review every export.</p><label class="agy-cp-check"><input id="agy-cp-include-secrets" type="checkbox">Include API keys and custom headers (sensitive)</label><div class="agy-cp-form-actions"><button type="button" class="agy-cp-button" data-cp-action="export" data-cp-lock>Export JSON</button><button type="button" class="agy-cp-button" data-cp-action="export-opencode" data-cp-lock>Export opencode.json</button><button type="button" class="agy-cp-button" data-cp-action="choose-file" data-cp-lock>Open JSON file</button><input id="agy-cp-import-file" type="file" accept="application/json,.json" hidden></div><label for="agy-cp-transfer">Configuration JSON</label><textarea id="agy-cp-transfer" class="agy-cp-mono" rows="6" spellcheck="false" placeholder="Export appears here, or paste opencode.json or native configuration." data-cp-lock></textarea><div class="agy-cp-form-actions"><button type="button" class="agy-cp-button" data-cp-action="copy-config">Copy JSON</button><button type="button" class="agy-cp-button" data-cp-action="download">Download JSON</button><button type="button" class="agy-cp-button" data-cp-action="import" data-cp-lock>Import JSON</button><button type="button" class="agy-cp-button" data-cp-action="import-opencode" data-cp-lock>Import from opencode.json</button></div></details>' +
      '<p class="agy-cp-privacy">Keys, custom headers and conversations are stored in this WebView’s localStorage. Other scripts running here can read them. Do not use untrusted extensions or share exports containing secrets.</p></div></section>';
    cpDoc.body.appendChild(root);
    refs = {
      active: find('active'), quickModel: find('quick-model'), modelPicker: find('model-picker'), effortPicker: find('effort-picker'), effortLabel: find('effort-label'), agentMode: find('agent-mode'), agentPrompt: find('agent-prompt'), modelInfo: find('model-info'), profiles: find('profiles'), history: find('history'), messages: find('messages'),
      prompt: find('prompt'), send: find('send'), status: find('status'), providerStatus: find('provider-status'),
      providerLabel: find('provider-label'), form: find('profile-form'), models: find('models'), template: find('template'),
      chatPanel: find('chat-panel'), providersPanel: find('providers-panel'), transfer: find('transfer'),
      transferDetails: find('transfer-details'), includeSecrets: find('include-secrets'), file: find('import-file')
    };
    fillOptions(refs.template, cpStore.templates(), 'openai');
    loadDraft(cpStore.active() || cpStore.create('openai'));
    root.addEventListener('click', function (event) {
      var button = event.target.closest('[data-cp-action]');
      var effort = event.target.closest('[data-cp-effort]');
      if (!event.target.closest('.agy-cp-model-picker')) refs.modelPicker.open = false;
      if (!event.target.closest('.agy-cp-effort-picker')) refs.effortPicker.open = false;
      if (effort && !effort.disabled && !busy) safely(function () { var active = cpStore.active(); cpStore.setReasoning(active.id, effort.dataset.cpEffort); refs.effortPicker.open = false; refs.effortPicker.querySelector('summary').focus(); status('Reasoning set to ' + effort.textContent + '. Provider support is required.'); });
      if (!button || button.disabled) return;
      var name = button.dataset.cpAction;
      if (name === 'close' || name === 'backdrop') close();
      else if (name === 'new-chat') { newConversation(); status('New conversation.'); refs.prompt.focus(); }
      else if (name === 'delete-chat' && conversation && cpGlobal.confirm('Delete this saved conversation?')) safely(function () { cpStore.history.remove(conversation.id); newConversation(); status('Conversation deleted.'); });
      else if (name === 'add-profile' && discardDraft()) loadDraft(cpStore.create(refs.template.value));
      else if (name === 'activate') safely(function () { cpStore.setActive(draft.id); selectTab('chat'); });
      else if (name === 'delete-provider' && draft && cpGlobal.confirm('Delete this provider and its local conversation history?')) safely(function () { cpStore.remove(draft.id); loadDraft(cpStore.active() || cpStore.create('openai')); });
      else if (name === 'reveal-key') { field('apiKey').type = field('apiKey').type === 'password' ? 'text' : 'password'; button.textContent = field('apiKey').type === 'password' ? 'Show' : 'Hide'; }
      else if (name === 'fetch-models') probe('models');
      else if (name === 'test') probe('test');
      else if (name === 'export') exportConfig();
      else if (name === 'export-opencode') exportConfig('opencode');
      else if (name === 'import') importConfig(refs.transfer.value);
      else if (name === 'import-opencode') importConfig(refs.transfer.value, 'opencode');
      else if (name === 'save-agent-prompt') safely(function () { cpStore.saveAgentPrompt(refs.agentMode.value, refs.agentPrompt.value); agentPromptDirty = false; status('Mode prompt saved.', 'success', true); });
      else if (name === 'add-model') safely(function () {
        draft = readDraft(); fillModel(null); modelOptions(); dirty = true; field('model').focus();
        status('Enter the new model ID and options, then Save profile.', 'info', true);
      });
      else if (name === 'remove-model') safely(function () {
        draft.models = draft.models.filter(function (m) { return m.modelId !== editingModelId; });
        draft.model = draft.models[0] ? draft.models[0].modelId : '';
        fillModel(draft.models[0] || null); modelOptions(); dirty = true;
        status('Model removed from draft. Save profile to apply.', 'info', true);
      });
      else if (name === 'choose-file') refs.file.click();
      else if (name === 'copy-config') cpCopyText(refs.transfer.value, button);
      else if (name === 'download') safely(function () {
        if (!refs.transfer.value.trim()) { exportConfig(); return; }
        if (transferUrl) cpGlobal.URL.revokeObjectURL(transferUrl);
        transferUrl = cpGlobal.URL.createObjectURL(new Blob([refs.transfer.value], { type: 'application/json' }));
        var link = cpElement('a'); link.href = transferUrl; link.download = transferFormat === 'opencode' ? 'opencode.json' : 'agy-custom-providers.json'; root.appendChild(link); link.click(); link.remove();
        status('Download requested. If your WebView blocks file downloads, use Copy JSON instead.', 'info', true);
      });
    });
    root.querySelectorAll('[data-cp-tab]').forEach(function (button) {
      button.addEventListener('click', function () { selectTab(button.dataset.cpTab); });
      button.addEventListener('keydown', function (event) {
        if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
          event.preventDefault(); selectTab(button.dataset.cpTab === 'chat' ? 'providers' : 'chat');
          root.querySelector('[data-cp-tab="' + tab + '"]').focus();
        }
      });
    });
    refs.active.addEventListener('change', function () { safely(function () { cpStore.setActive(refs.active.value); status('Provider selected. Conversations stay separate for each profile.'); }); });
    refs.quickModel.addEventListener('change', function () { safely(function () { var active = cpStore.active(); cpStore.setModel(active.id, refs.quickModel.value); refs.modelPicker.open = false; refs.modelPicker.querySelector('summary').focus(); status('Model selected for the next message.'); }); });
    refs.agentMode.addEventListener('change', function () { safely(function () { cpStore.setAgentMode(refs.agentMode.value); status('Mode preset changed for the next message.'); }); });
    refs.agentPrompt.addEventListener('input', function () { agentPromptDirty = true; });
    refs.profiles.addEventListener('change', function () {
      if (!discardDraft()) { refresh(); return; }
      var p = cpStore.get(refs.profiles.value); if (p) loadDraft(p);
    });
    refs.history.addEventListener('change', function () { var h = cpStore.history.get(refs.history.value); if (h) { conversation = h; renderMessages(); status('Conversation loaded.'); } });
    refs.form.addEventListener('input', function () {
      dirty = true;
      if (formRequest) {
        formRequest.abort(); formRequest = null; formRevision++;
        action('fetch-models').disabled = busy; action('test').disabled = busy;
        status('Profile changed. Run Fetch Models or Test again.', 'info', true);
      }
    });
    field('protocol').addEventListener('change', function () { dirty = true; field('temperature').max = field('protocol').value === 'anthropic' ? '1' : '2'; });
    field('clientIdentity').addEventListener('change', function () { dirty = true; updateIdentity(); });
    field('fetchedModel').addEventListener('change', function () {
      var id = field('fetchedModel').value;
      if (id) safely(function () { draft = readDraft(); draft.model = id; fillModel(cpSelectedModel(draft, id)); modelOptions(); dirty = true; });
    });
    refs.form.addEventListener('submit', function (event) {
      event.preventDefault(); if (busy) return;
      safely(function () { var saved = cpStore.save(readDraft()); loadDraft(saved); status('Profile saved. ' + (cpStore.active().id === saved.id ? 'Ready to chat.' : 'Choose “Use in chat” to activate it.'), 'success', true); });
    });
    find('chat-form').addEventListener('submit', send);
    refs.prompt.addEventListener('input', resizePrompt);
    refs.prompt.addEventListener('keydown', function (event) {
      if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) { event.preventDefault(); send(event); }
    });
    refs.file.addEventListener('change', async function () {
      var file = refs.file.files && refs.file.files[0];
      if (!file) return;
      if (file.size > 2000000) { status('Choose a JSON file smaller than 2 MB.', 'error', true); refs.file.value = ''; return; }
      try { refs.transfer.value = await file.text(); importConfig(refs.transfer.value); }
      catch (e) { status('Could not read this JSON file. Paste its content instead.', 'error', true); }
      refs.file.value = '';
    });
    cpDoc.addEventListener('keydown', keydown, true);
    cpStore.subscribe(refresh);
    if (cpGlobal.MutationObserver) {
      var observer = new cpGlobal.MutationObserver(updateTheme);
      observer.observe(cpDoc.documentElement, { attributes: true, attributeFilter: ['class', 'data-theme', 'data-color-mode'] });
      observer.observe(cpDoc.body, { attributes: true, attributeFilter: ['class', 'data-theme', 'data-color-mode'] });
    }
    if (cpGlobal.matchMedia) {
      var media = cpGlobal.matchMedia('(prefers-color-scheme: dark)');
      if (media.addEventListener) media.addEventListener('change', updateTheme);
    }
    updateTheme();
    if (cpStorageWarning) status(cpStorageWarning, 'error', true);
    return true;
  }
  return {
    mount: ensure,
    refresh: refresh,
    close: close,
    updateTheme: updateTheme,
    isOpen: function () { return !!root && !root.hidden; },
    openModel: function (providerId, modelId) {
      this.open('chat');
      if (busy) { status('Stop the current generation before changing models.'); return; }
      safely(function () { cpStore.setModel(providerId, modelId); cpStore.setActive(providerId); });
    },
    open: function (whichTab) {
      if (!ensure()) { cpDoc.addEventListener('DOMContentLoaded', function () { cpUI.open(whichTab); }, { once: true }); return; }
      if (root.hidden) returnFocus = cpDoc.activeElement;
      root.hidden = false; updateTheme(); refresh();
      selectTab(whichTab === 'providers' || whichTab === 'settings' ? 'providers' : 'chat');
      var launcher = cpDoc.getElementById('agy-custom-provider-launcher'); if (launcher) launcher.setAttribute('aria-expanded', 'true');
      if (tab === 'providers') field('name').focus();
    },
    toggle: function () { if (root && !root.hidden) close(); else this.open(); }
  };
})();
