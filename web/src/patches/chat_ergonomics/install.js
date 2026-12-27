var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_CHAT_ERGONOMICS_INSTALLED__) {
  global.__AG_CHAT_ERGONOMICS_INSTALLED__ = true;

  var STYLE_ID = 'agy-chat-ergo-style';
  var BAR_ATTR = 'data-agy-chat-ergonomics';
  var ATTACHED_ATTR = 'data-agy-ergo-attached';
  var ERROR_TEXT_RE = /(?:\b(?:error|failed|terminated|interrupted|aborted|timed out|upstream unreachable|quota exceeded|rate limit)\b|agent already stopped)/i;
  var scanTimer = 0;

  function ensureStyles(doc) {
    if (!doc || !doc.createElement) return;
    if (doc.getElementById && doc.getElementById(STYLE_ID)) return;
    var parent = doc.head || doc.documentElement;
    if (!parent || typeof parent.appendChild !== 'function') return;
    var style = doc.createElement('style');
    style.id = STYLE_ID;
    style.textContent =
      '.agy-ergo-bar{display:inline-flex;flex-wrap:wrap;gap:6px;margin-top:6px;align-items:center;}' +
      '.agy-ergo-btn{min-height:28px;padding:3px 9px;border-radius:7px;border:1px solid var(--border,rgba(148,163,184,0.28));' +
      'background:var(--secondary,rgba(148,163,184,0.14));color:var(--secondary-foreground,inherit);' +
      'font-size:11.5px;font-weight:600;line-height:1.2;cursor:pointer;touch-action:manipulation;}' +
      '.agy-ergo-btn:focus-visible{outline:2px solid #38bdf8;outline-offset:2px;}' +
      '.agy-ergo-btn:active{opacity:0.78;}' +
      '#agy-ergo-toast{position:fixed;bottom:78px;left:50%;transform:translateX(-50%);padding:6px 12px;border-radius:999px;background:rgba(15,23,42,0.92);color:#f8fafc;font-size:12px;z-index:2147483000;pointer-events:none;display:none;}' +
      '#agy-chat-fab-wrap{position:fixed;right:12px;bottom:calc(86px + var(--agy-safe-bottom,0px));display:none;flex-direction:column;gap:6px;z-index:2147482000;}' +
      '#agy-chat-fab-wrap.show{display:flex;}' +
      '.agy-fab-btn{width:34px;height:34px;border-radius:999px;border:1px solid rgba(148,163,184,0.35);background:rgba(15,23,42,0.84);color:#f8fafc;font-size:14px;font-weight:700;display:flex;align-items:center;justify-content:center;cursor:pointer;box-shadow:0 2px 8px rgba(0,0,0,0.28);touch-action:manipulation;}' +
      'html.light .agy-fab-btn{background:rgba(255,255,255,0.94);color:#0f172a;}' +
      '#agy-ergo-sheet{position:fixed;inset:auto 10px 76px 10px;max-height:55vh;display:none;flex-direction:column;gap:8px;padding:12px;border-radius:12px;border:1px solid rgba(148,163,184,0.35);background:rgba(15,23,42,0.96);color:#f1f5f9;z-index:2147482500;overflow:hidden;box-shadow:0 8px 28px rgba(0,0,0,0.45);}' +
      'html.light #agy-ergo-sheet{background:rgba(255,255,255,0.98);color:#0f172a;}' +
      '#agy-ergo-sheet.open{display:flex;}' +
      '#agy-ergo-sheet-list{overflow-y:auto;display:flex;flex-direction:column;gap:6px;max-height:38vh;}' +
      '.agy-sheet-hdr{display:flex;align-items:center;justify-content:space-between;gap:8px;font-size:13px;font-weight:700;}' +
      '.agy-sheet-input{width:100%;padding:6px 10px;border-radius:8px;border:1px solid rgba(148,163,184,0.35);background:transparent;color:inherit;font-size:12.5px;}' +
      '.agy-sheet-item{text-align:left;padding:7px 9px;border-radius:8px;border:1px solid rgba(148,163,184,0.22);background:rgba(148,163,184,0.1);color:inherit;font-size:12px;line-height:1.35;cursor:pointer;white-space:normal;overflow-wrap:anywhere;}';
    parent.appendChild(style);
  }

  function buildBranchPrompt(turns, maxChars) {
    var limit = typeof maxChars === 'number' && maxChars > 0 ? maxChars : 12000;
    var header = '[Conversation Branch Context]\n\n';
    var footer = '\n\nContinue from the point above:';
    var budget = Math.max(200, limit - header.length - footer.length);
    var chunks = [];
    var used = 0;
    var list = Array.isArray(turns) ? turns : [];
    for (var i = list.length - 1; i >= 0; i--) {
      var item = list[i];
      if (!item || !item.text) continue;
      var roleLabel = item.role === 'user' ? '[User]' : '[Assistant]';
      var block = roleLabel + '\n' + String(item.text).trim();
      var sep = chunks.length > 0 ? 2 : 0;
      if (used + sep + block.length > budget) {
        if (chunks.length === 0) {
          chunks.unshift(block.slice(0, budget));
        }
        break;
      }
      chunks.unshift(block);
      used += sep + block.length;
    }
    return header + chunks.join('\n\n') + footer;
  }

  function collectNodeText(node, skipCode) {
    if (!node) return '';
    if (node.nodeType === 3) {
      return String(node.nodeValue !== undefined ? node.nodeValue : (node.textContent || ''));
    }
    if (node.nodeType !== 1) return '';
    if (node.getAttribute && node.getAttribute(BAR_ATTR) === 'true') return '';
    if (skipCode) {
      var tag = node.tagName ? String(node.tagName).toUpperCase() : '';
      if (tag === 'PRE' || tag === 'CODE') return '';
    }
    var hasChildNodes = Boolean(node.childNodes && node.childNodes.length);
    var kids = hasChildNodes ? node.childNodes : node.children;
    if (!kids || !kids.length) {
      return String(node.textContent || '');
    }
    var parts = [];
    for (var i = 0; i < kids.length; i++) {
      var t = collectNodeText(kids[i], skipCode);
      if (t) parts.push(t);
    }
    return parts.join(hasChildNodes ? '' : ' ');
  }

  function extractTurnText(el) {
    if (!el) return '';
    return collectNodeText(el, false).trim();
  }

  function extractNonCodeText(el) {
    if (!el) return '';
    return collectNodeText(el, true).trim();
  }

  function isErrorTurn(el, precomputedText) {
    if (!el) return false;
    try {
      if (el.querySelector && el.querySelector('[role="alert"], [data-testid*="error"], .text-destructive')) {
        return true;
      }
      if (typeof precomputedText === 'string' && (!el.querySelector || !el.querySelector('pre, code'))) {
        return ERROR_TEXT_RE.test(precomputedText);
      }
    } catch (_) {}
    return ERROR_TEXT_RE.test(extractNonCodeText(el));
  }

  function isUserTurnEl(el) {
    if (!el || !el.getAttribute) return false;
    var tid = el.getAttribute('data-testid') || '';
    var aria = el.getAttribute('aria-label') || '';
    return tid === 'user-message' || aria === 'User message';
  }

  function collectTurnsUpTo(turnEl) {
    var doc = global.document;
    if (!doc || !doc.querySelectorAll) return [];
    var nodes = doc.querySelectorAll('[role="article"], [data-testid="user-message"], [data-testid="agent-response"]');
    var out = [];
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      var text = extractTurnText(n);
      if (text) {
        out.push({ role: isUserTurnEl(n) ? 'user' : 'assistant', text: text });
      }
      if (n === turnEl) break;
    }
    return out;
  }

  var toastTimer = 0;
  function notifyToast(msg) {
    var doc = global.document;
    if (!doc) return;
    try {
      var toast = doc.getElementById && doc.getElementById('ag-mb-toast');
      if (!toast && doc.body && doc.createElement) {
        toast = doc.getElementById('agy-ergo-toast');
        if (!toast) {
          toast = doc.createElement('div');
          toast.id = 'agy-ergo-toast';
          doc.body.appendChild(toast);
        }
      }
      if (toast) {
        toast.textContent = msg;
        toast.style.display = 'block';
        if (toastTimer) clearTimeout(toastTimer);
        toastTimer = setTimeout(function () {
          toast.style.display = 'none';
          toastTimer = 0;
        }, 1800);
      }
    } catch (_) {}
  }

  function copyText(text) {
    var val = String(text || '');
    if (!val) return false;
    var nav = global.navigator;
    if (nav && nav.clipboard && typeof nav.clipboard.writeText === 'function') {
      try {
        nav.clipboard.writeText(val);
        notifyToast('Copied');
        return true;
      } catch (_) {}
    }
    var doc = global.document;
    if (doc && typeof doc.execCommand === 'function' && doc.body) {
      try {
        var ta = doc.createElement('textarea');
        ta.value = val;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        doc.body.appendChild(ta);
        ta.select();
        var ok = doc.execCommand('copy');
        doc.body.removeChild(ta);
        if (ok) notifyToast('Copied');
        return !!ok;
      } catch (_) {}
    }
    return false;
  }

  function setComposerValue(text) {
    var doc = global.document;
    if (!doc || !doc.querySelector) return false;
    var el = doc.querySelector('[data-agent-composer-root] textarea, [data-testid="agent-input-box"] textarea, [data-agent-composer-root] [contenteditable="true"], [data-testid="agent-input-box"] [contenteditable="true"], textarea');
    if (!el) return false;
    try { if (typeof el.focus === 'function') el.focus(); } catch (_) {}
    var tag = String(el.tagName || '').toUpperCase();
    if (tag === 'TEXTAREA' || tag === 'INPUT') {
      var proto = tag === 'TEXTAREA'
        ? (global.HTMLTextAreaElement && global.HTMLTextAreaElement.prototype)
        : (global.HTMLInputElement && global.HTMLInputElement.prototype);
      var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
      if (desc && typeof desc.set === 'function') desc.set.call(el, text);
      else el.value = text;
    } else {
      el.textContent = text;
    }
    try {
      if (typeof global.Event === 'function') {
        el.dispatchEvent(new global.Event('input', { bubbles: true }));
      }
    } catch (_) {}
    return true;
  }

  function editAndRetry(turnEl) {
    var turns = collectTurnsUpTo(turnEl);
    for (var i = turns.length - 1; i >= 0; i--) {
      if (turns[i].role === 'user' && turns[i].text) {
        return setComposerValue(turns[i].text);
      }
    }
    return false;
  }

  function findNewConversationButton(doc) {
    if (!doc || !doc.querySelectorAll) return null;
    var btns = doc.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < btns.length; i++) {
      var b = btns[i];
      var tid = (b.getAttribute('data-testid') || '').toLowerCase();
      var aria = (b.getAttribute('aria-label') || '').toLowerCase();
      var txt = (b.textContent || '').trim().toLowerCase();
      if (tid.indexOf('new-conversation') >= 0 || aria.indexOf('new conversation') >= 0 || txt === 'new conversation') {
        return b;
      }
    }
    return null;
  }

  function startBranchFromTurn(turnEl) {
    var turns = collectTurnsUpTo(turnEl);
    var prompt = buildBranchPrompt(turns);
    global.__AG_PENDING_BRANCH_PROMPT__ = prompt;
    try {
      if (typeof global.CustomEvent === 'function' && typeof global.dispatchEvent === 'function') {
        global.dispatchEvent(new global.CustomEvent('agy:new-branch', { detail: { prompt: prompt } }));
      }
    } catch (_) {}
    var doc = global.document;
    var newBtn = findNewConversationButton(doc);
    if (!newBtn) {
      copyText(prompt);
      return prompt;
    }
    try { newBtn.click(); } catch (_) {}
    var tries = 0;
    function pollInsert() {
      tries++;
      if (setComposerValue(prompt)) {
        global.__AG_PENDING_BRANCH_PROMPT__ = '';
        return;
      }
      if (tries < 15) setTimeout(pollInsert, 200);
    }
    setTimeout(pollInsert, 200);
    return prompt;
  }

  function hasNativeCopyButton(turnEl) {
    if (!turnEl || !turnEl.querySelectorAll) return false;
    var btns = turnEl.querySelectorAll('button, [role="button"]');
    for (var i = 0; i < btns.length; i++) {
      if (btns[i].closest && btns[i].closest('[' + BAR_ATTR + '="true"]')) continue;
      var aria = (btns[i].getAttribute('aria-label') || '').toLowerCase();
      var tid = (btns[i].getAttribute('data-testid') || '').toLowerCase();
      if (aria.indexOf('copy') >= 0 || tid.indexOf('copy') >= 0) return true;
    }
    return false;
  }

  function makeButton(doc, label, testId, onClick) {
    var btn = doc.createElement('button');
    btn.type = 'button';
    btn.className = 'agy-ergo-btn';
    btn.setAttribute('data-testid', testId);
    btn.textContent = label;
    btn.addEventListener('click', function (ev) {
      if (ev && typeof ev.preventDefault === 'function') ev.preventDefault();
      if (ev && typeof ev.stopPropagation === 'function') ev.stopPropagation();
      onClick();
    });
    return btn;
  }

  function attachBar(turnEl) {
    var doc = global.document;
    if (!doc || !turnEl || turnEl.getAttribute(ATTACHED_ATTR) === '1') return;
    var text = extractTurnText(turnEl);
    if (!text) return;
    turnEl.setAttribute(ATTACHED_ATTR, '1');
    var errored = isErrorTurn(turnEl, text);

    var bar = doc.createElement('div');
    bar.className = 'agy-ergo-bar';
    bar.setAttribute(BAR_ATTR, 'true');

    if (errored || !hasNativeCopyButton(turnEl)) {
      bar.appendChild(makeButton(doc, 'Copy', 'agy-ergo-copy', function () {
        copyText(extractTurnText(turnEl));
      }));
    }
    if (errored) {
      bar.appendChild(makeButton(doc, 'Edit & Retry', 'agy-ergo-edit-retry', function () {
        editAndRetry(turnEl);
      }));
    }
    bar.appendChild(makeButton(doc, 'New Branch', 'agy-ergo-new-branch', function () {
      startBranchFromTurn(turnEl);
    }));
    turnEl.appendChild(bar);
  }

  var inspectedNonAgent = typeof WeakSet === 'function' ? new WeakSet() : null;

  function scanNow() {
    var doc = global.document;
    if (!doc || !doc.body || !doc.querySelectorAll) return;
    ensureStyles(doc);
    var turns = doc.querySelectorAll('[data-testid="agent-response"], [role="article"]');
    for (var i = 0; i < turns.length; i++) {
      var t = turns[i];
      if (inspectedNonAgent && inspectedNonAgent.has(t)) continue;
      if (t.getAttribute && t.getAttribute(ATTACHED_ATTR) === '1') continue;
      if (t.getAttribute && t.getAttribute('data-testid') !== 'agent-response' && t.getAttribute('aria-label') !== 'Agent response') {
        if (inspectedNonAgent) inspectedNonAgent.add(t);
        continue;
      }
      attachBar(t);
    }
  }

  function scheduleScan(mutations, meta) {
    if (meta && meta.hasStructuralChange === false) return;
    if (scanTimer) return;
    scanTimer = setTimeout(function () {
      scanTimer = 0;
      scanNow();
    }, 250);
  }

  if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
    global.__AG_DOM_HUB__.subscribe(scheduleScan, { structuralOnly: true });
  } else if (typeof global.MutationObserver === 'function' && global.document) {
    var root = global.document.body || global.document.documentElement;
    if (root) {
      try {
        var obs = new global.MutationObserver(scheduleScan);
        obs.observe(root, { childList: true, subtree: true });
      } catch (_) {}
    }
  }
  scanNow();

  // --- Draft persistence, Scroll-to-bottom FAB, Turn Search, Export .md, Quick Prompts & WakeLock ---
  var DRAFT_PREFIX = 'ag_draft_v1:';
  var SNIPPETS_KEY = 'ag_quick_prompts_v1';
  var DEFAULT_SNIPPETS = [
    'Review git diff and list concrete bugs or risks.',
    'Run the relevant tests and summarize any failures.',
    'Explain this concisely with exact file paths and lines.',
    'Refactor to the smallest clean change without extra abstractions.'
  ];
  var wakeLockSentinel = null;

  function draftKey() {
    var p = (global.location && global.location.pathname) || '/';
    return DRAFT_PREFIX + p;
  }
  function getComposerEl() {
    var doc = global.document;
    if (!doc || !doc.querySelector) return null;
    return doc.querySelector('[data-agent-composer-root] textarea, [data-testid="agent-input-box"] textarea, [data-agent-composer-root] [contenteditable="true"], [data-testid="agent-input-box"] [contenteditable="true"]');
  }
  function readComposerText(el) {
    if (!el) return '';
    var tag = String(el.tagName || '').toUpperCase();
    return String(tag === 'TEXTAREA' || tag === 'INPUT' ? (el.value || '') : (el.textContent || ''));
  }
  function saveDraft() {
    try {
      if (!global.localStorage) return;
      var el = getComposerEl();
      if (!el) return;
      var txt = readComposerText(el);
      if (txt && txt.trim()) global.localStorage.setItem(draftKey(), txt);
      else global.localStorage.removeItem(draftKey());
    } catch (_) {}
  }
  function clearDraft() {
    try { if (global.localStorage) global.localStorage.removeItem(draftKey()); } catch (_) {}
  }
  var restoredDraftPath = '';
  function maybeRestoreDraft() {
    try {
      if (!global.localStorage) return;
      var k = draftKey();
      if (restoredDraftPath === k) return;
      var el = getComposerEl();
      if (!el) return;
      restoredDraftPath = k;
      if (readComposerText(el).trim()) return;
      var saved = global.localStorage.getItem(k);
      if (saved && saved.trim()) setComposerValue(saved);
    } catch (_) {}
  }
  function exportConversationMarkdown() {
    var doc = global.document;
    if (!doc || !doc.querySelectorAll) return '';
    var nodes = doc.querySelectorAll('[role="article"], [data-testid="user-message"], [data-testid="agent-response"]');
    var lines = ['# Antigravity Conversation', ''];
    for (var i = 0; i < nodes.length; i++) {
      var text = extractTurnText(nodes[i]);
      if (!text) continue;
      lines.push(isUserTurnEl(nodes[i]) ? '## User' : '## Assistant');
      lines.push('');
      lines.push(text);
      lines.push('');
    }
    var md = lines.join('\n');
    if (lines.length <= 2) { notifyToast('No messages to export'); return ''; }
    try {
      var nav = global.navigator;
      var slug = ((global.location && global.location.pathname) || 'chat').replace(/[^a-zA-Z0-9_-]+/g, '_').replace(/^_+|_+$/g, '') || 'chat';
      var fname = 'antigravity_' + slug + '.md';
      var b = global.Android || global.AndroidBridge;
      var tok = String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
      if (b && typeof b.saveBlob === 'function' && tok && typeof global.btoa === 'function') {
        var b64 = global.btoa(unescape(encodeURIComponent(md)));
        b.saveBlob(tok, 'data:text/markdown;base64,' + b64, fname, 'text/markdown');
        notifyToast('Exported ' + fname);
        return md;
      }
      if (nav && nav.share && typeof global.File === 'function') {
        nav.share({ title: fname, text: md }).catch(function () { copyText(md); });
        return md;
      }
    } catch (_) {}
    copyText(md);
    notifyToast('Copied Markdown');
    return md;
  }
  function loadSnippets() {
    try {
      var raw = global.localStorage && global.localStorage.getItem(SNIPPETS_KEY);
      if (raw) {
        var parsed = JSON.parse(raw);
        if (Array.isArray(parsed) && parsed.length) return parsed.map(String);
      }
    } catch (_) {}
    return DEFAULT_SNIPPETS.slice();
  }
  function saveSnippets(list) {
    try { if (global.localStorage) global.localStorage.setItem(SNIPPETS_KEY, JSON.stringify(list)); } catch (_) {}
  }
  function ensureSheet() {
    var doc = global.document;
    if (!doc || !doc.body) return null;
    ensureStyles(doc);
    var sheet = doc.getElementById('agy-ergo-sheet');
    if (sheet) return sheet;
    sheet = doc.createElement('div');
    sheet.id = 'agy-ergo-sheet';
    sheet.setAttribute(BAR_ATTR, 'true');
    doc.body.appendChild(sheet);
    return sheet;
  }
  function closeSheet() {
    var doc = global.document;
    var sheet = doc && doc.getElementById && doc.getElementById('agy-ergo-sheet');
    if (sheet) sheet.classList.remove('open');
  }
  function openTurnSearch() {
    var doc = global.document;
    var sheet = ensureSheet();
    if (!sheet) return;
    sheet.replaceChildren();
    var hdr = doc.createElement('div');
    hdr.className = 'agy-sheet-hdr';
    var title = doc.createElement('span');
    title.textContent = 'Jump / Search Chat';
    var actWrap = doc.createElement('span');
    var expBtn = makeButton(doc, 'Export .md', 'agy-export-md', exportConversationMarkdown);
    var closeBtn = makeButton(doc, '×', 'agy-sheet-close', closeSheet);
    actWrap.appendChild(expBtn);
    actWrap.appendChild(closeBtn);
    hdr.appendChild(title);
    hdr.appendChild(actWrap);
    var input = doc.createElement('input');
    input.type = 'search';
    input.className = 'agy-sheet-input';
    input.placeholder = 'Filter messages...';
    var list = doc.createElement('div');
    list.id = 'agy-ergo-sheet-list';
    var allNodes = doc.querySelectorAll('[data-testid="autoscroll-viewport"] [data-turn-content], [data-testid="autoscroll-viewport"] [role="article"]');
    var items = [];
    for (var i = 0; i < allNodes.length; i++) {
      var t = extractTurnText(allNodes[i]);
      if (t) items.push({ el: allNodes[i], text: t, isUser: isUserTurnEl(allNodes[i]) });
    }
    function bindJump(btn, node) {
      btn.addEventListener('click', function () {
        closeSheet();
        try {
          if (node.removeAttribute) node.removeAttribute('data-agy-turn');
          if (node.scrollIntoView) node.scrollIntoView({ behavior: 'auto', block: 'center' });
        } catch (_) {}
      });
    }
    function renderItems(q) {
      list.replaceChildren();
      var needle = String(q || '').trim().toLowerCase();
      var shown = 0;
      for (var i = 0; i < items.length; i++) {
        var it = items[i];
        if (needle && it.text.toLowerCase().indexOf(needle) === -1) continue;
        if (!needle && !it.isUser && items.length > 16) continue;
        var b = doc.createElement('button');
        b.type = 'button';
        b.className = 'agy-sheet-item';
        b.textContent = (it.isUser ? 'You: ' : 'AI: ') + (it.text.length > 110 ? it.text.slice(0, 107) + '…' : it.text);
        bindJump(b, it.el);
        list.appendChild(b);
        shown++;
      }
      if (!shown) {
        var empty = doc.createElement('div');
        empty.style.cssText = 'font-size:12px;opacity:0.7;padding:6px;';
        empty.textContent = 'No matching messages.';
        list.appendChild(empty);
      }
    }
    input.addEventListener('input', function () { renderItems(input.value); });
    sheet.appendChild(hdr);
    sheet.appendChild(input);
    sheet.appendChild(list);
    renderItems('');
    sheet.classList.add('open');
  }
  function openQuickPrompts() {
    var doc = global.document;
    var sheet = ensureSheet();
    if (!sheet) return;
    sheet.replaceChildren();
    var snippets = loadSnippets();
    var hdr = doc.createElement('div');
    hdr.className = 'agy-sheet-hdr';
    var title = doc.createElement('span');
    title.textContent = 'Quick Prompts';
    var closeBtn = makeButton(doc, '×', 'agy-sheet-close', closeSheet);
    hdr.appendChild(title);
    hdr.appendChild(closeBtn);
    var list = doc.createElement('div');
    list.id = 'agy-ergo-sheet-list';
    function renderSnippets() {
      list.replaceChildren();
      snippets.forEach(function (txt, idx) {
        var row = doc.createElement('div');
        row.style.cssText = 'display:flex;gap:6px;align-items:center;';
        var b = doc.createElement('button');
        b.type = 'button';
        b.className = 'agy-sheet-item';
        b.style.flex = '1';
        b.textContent = txt;
        b.addEventListener('click', function () {
          setComposerValue(txt);
          closeSheet();
        });
        var del = makeButton(doc, '×', 'agy-snippet-del', function () {
          snippets.splice(idx, 1);
          saveSnippets(snippets);
          renderSnippets();
        });
        row.appendChild(b);
        row.appendChild(del);
        list.appendChild(row);
      });
    }
    var addRow = doc.createElement('div');
    addRow.style.cssText = 'display:flex;gap:6px;';
    var addInput = doc.createElement('input');
    addInput.type = 'text';
    addInput.className = 'agy-sheet-input';
    addInput.placeholder = 'New prompt template...';
    var addBtn = makeButton(doc, 'Add', 'agy-snippet-add', function () {
      var v = String(addInput.value || '').trim();
      if (!v) return;
      snippets.push(v);
      saveSnippets(snippets);
      addInput.value = '';
      renderSnippets();
    });
    addRow.appendChild(addInput);
    addRow.appendChild(addBtn);
    sheet.appendChild(hdr);
    sheet.appendChild(list);
    sheet.appendChild(addRow);
    renderSnippets();
    sheet.classList.add('open');
  }
  function updateFabVisibility() {
    var doc = global.document;
    if (!doc || !doc.body) return;
    var vp = doc.querySelector && doc.querySelector('[data-testid="autoscroll-viewport"]');
    var wrap = doc.getElementById && doc.getElementById('agy-chat-fab-wrap');
    if (!vp) {
      if (wrap) wrap.classList.remove('show');
      return;
    }
    if (!wrap && doc.createElement) {
      ensureStyles(doc);
      wrap = doc.createElement('div');
      wrap.id = 'agy-chat-fab-wrap';
      wrap.setAttribute(BAR_ATTR, 'true');
      var searchFab = doc.createElement('button');
      searchFab.type = 'button';
      searchFab.className = 'agy-fab-btn';
      searchFab.title = 'Search / Jump / Export';
      searchFab.setAttribute('aria-label', 'Search chat');
      searchFab.textContent = '⌕';
      searchFab.addEventListener('click', openTurnSearch);
      var promptFab = doc.createElement('button');
      promptFab.type = 'button';
      promptFab.className = 'agy-fab-btn';
      promptFab.title = 'Quick Prompts';
      promptFab.setAttribute('aria-label', 'Quick prompts');
      promptFab.textContent = '⚡';
      promptFab.addEventListener('click', openQuickPrompts);
      var downFab = doc.createElement('button');
      downFab.type = 'button';
      downFab.id = 'agy-scroll-bottom-fab';
      downFab.className = 'agy-fab-btn';
      downFab.title = 'Scroll to bottom';
      downFab.setAttribute('aria-label', 'Scroll to bottom');
      downFab.textContent = '↓';
      downFab.addEventListener('click', function () {
        var cur = doc.querySelector('[data-testid="autoscroll-viewport"]');
        if (cur) cur.scrollTop = cur.scrollHeight;
        downFab.style.display = 'none';
      });
      wrap.appendChild(promptFab);
      wrap.appendChild(searchFab);
      wrap.appendChild(downFab);
      doc.body.appendChild(wrap);
    }
    if (wrap) {
      wrap.classList.add('show');
      var df = doc.getElementById('agy-scroll-bottom-fab');
      if (df) {
        var maxS = Math.max(0, (vp.scrollHeight || 0) - (vp.clientHeight || 0));
        var nearBottom = global.__AG_AT_BOTTOM__ === true || (maxS - (vp.scrollTop || 0)) <= 120;
        df.style.display = nearBottom || maxS <= 160 ? 'none' : 'flex';
      }
    }
  }
  function setStreamWake(active) {
    try {
      var b = global.Android || global.AndroidBridge;
      var tok = String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
      if (b && typeof b.setStreamWakeActive === 'function' && tok) {
        b.setStreamWakeActive(tok, !!active);
      }
    } catch (_) {}
    try {
      var nav = global.navigator;
      if (active && !wakeLockSentinel && nav && nav.wakeLock && typeof nav.wakeLock.request === 'function') {
        nav.wakeLock.request('screen').then(function (s) { wakeLockSentinel = s; }, function () {});
      } else if (!active && wakeLockSentinel) {
        wakeLockSentinel.release().catch(function () {});
        wakeLockSentinel = null;
      }
    } catch (_) {}
  }

  var docRef = global.document;
  if (docRef && typeof docRef.addEventListener === 'function') {
    docRef.addEventListener('input', function (ev) {
      var t = ev && ev.target;
      if (t && t.closest && t.closest('[data-agent-composer-root], [data-testid="agent-input-box"]')) {
        saveDraft();
      }
    }, true);
    docRef.addEventListener('click', function (ev) {
      var t = ev && ev.target;
      if (t && t.closest && t.closest('button[type="submit"], [data-testid*="send"]')) {
        setTimeout(clearDraft, 120);
      }
    }, true);
    docRef.addEventListener('scroll', function () {
      updateFabVisibility();
    }, { capture: true, passive: true });
    if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
      global.__AG_DOM_HUB__.subscribe(function () {
        maybeRestoreDraft();
        updateFabVisibility();
      }, { structuralOnly: true });
    }
  }
  if (typeof global.addEventListener === 'function') {
    global.addEventListener('agy:stream-active', function () { setStreamWake(true); }, { passive: true });
    global.addEventListener('agy:stream-idle', function () { setStreamWake(false); }, { passive: true });
    global.addEventListener('popstate', function () { restoredDraftPath = ''; maybeRestoreDraft(); }, { passive: true });
  }
  maybeRestoreDraft();
  updateFabVisibility();

  global.__agChatErgonomics = {
    buildBranchPrompt: buildBranchPrompt,
    isErrorTurn: isErrorTurn,
    copyText: copyText,
    editAndRetry: editAndRetry,
    startBranchFromTurn: startBranchFromTurn,
    openTurnSearch: openTurnSearch,
    openQuickPrompts: openQuickPrompts,
    exportConversationMarkdown: exportConversationMarkdown,
    scanNow: scanNow
  };
}

if (global.__agLazy && typeof global.__agLazy.markLoaded === 'function') {
  global.__agLazy.markLoaded('patches/chat_ergonomics.js');
}
