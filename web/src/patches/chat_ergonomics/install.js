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
      '.agy-ergo-btn:active{opacity:0.78;}';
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

  function notifyToast(msg) {
    var doc = global.document;
    try {
      if (global.__agMobileBridge && typeof global.__agMobileBridge.openDrawer === 'function') {
        if (doc && doc.getElementById) {
          var toast = doc.getElementById('ag-mb-toast');
          if (toast) {
            toast.textContent = msg;
            toast.style.display = 'block';
          }
        }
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

  global.__agChatErgonomics = {
    buildBranchPrompt: buildBranchPrompt,
    isErrorTurn: isErrorTurn,
    copyText: copyText,
    editAndRetry: editAndRetry,
    startBranchFromTurn: startBranchFromTurn,
    scanNow: scanNow
  };
}

if (global.__agLazy && typeof global.__agLazy.markLoaded === 'function') {
  global.__agLazy.markLoaded('patches/chat_ergonomics.js');
}
