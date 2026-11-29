(function(){
/**
 * patches/context_meter/install.js - Circular SVG context usage meter with
 * token breakdown popover, one-tap "/compact" trigger, and idle-safe
 * auto-compaction at 85%.
 */
var global = typeof window !== 'undefined' ? window : this;
var doc = global.document;

if (!global.__agContextMeter && doc) {
  var AUTO_COMPACT_KEY = 'ag_auto_compact_85';
  var DEFAULT_LIMIT = 1000000;
  var state = {
    inputTokens: 0,
    outputTokens: 0,
    limit: DEFAULT_LIMIT,
    pct: 0,
    autoCompact: false,
    autoTriggeredForPct: 0,
    popoverOpen: false,
    lastRenderedPct: -1,
    lastRenderedPopover: false
  };
  var renderTimer = 0;

  try {
    state.autoCompact = global.localStorage && global.localStorage.getItem(AUTO_COMPACT_KEY) === 'true';
  } catch (_) {}

  function readTokensFromPayload(payload) {
    if (!payload || typeof payload !== 'object') return null;
    var bestIn = 0;
    var bestOut = 0;
    var bestLimit = 0;
    var stack = [payload];
    var visited = 0;
    while (stack.length && visited < 80) {
      var cur = stack.pop();
      visited++;
      if (!cur || typeof cur !== 'object') continue;
      if (typeof cur.promptTokenCount === 'number') bestIn = Math.max(bestIn, cur.promptTokenCount);
      if (typeof cur.inputTokens === 'number') bestIn = Math.max(bestIn, cur.inputTokens);
      if (typeof cur.candidatesTokenCount === 'number') bestOut = Math.max(bestOut, cur.candidatesTokenCount);
      if (typeof cur.outputTokens === 'number') bestOut = Math.max(bestOut, cur.outputTokens);
      if (typeof cur.totalTokenCount === 'number' && bestIn === 0) bestIn = cur.totalTokenCount;
      if (typeof cur.contextWindow === 'number' && cur.contextWindow > 1000) bestLimit = cur.contextWindow;
      var keys = Object.keys(cur);
      for (var i = 0; i < keys.length && stack.length < 120; i++) {
        var v = cur[keys[i]];
        if (v && typeof v === 'object') stack.push(v);
      }
    }
    if (bestIn > 0 || bestOut > 0) {
      return { input: bestIn, output: bestOut, limit: bestLimit || DEFAULT_LIMIT };
    }
    return null;
  }

  function estimateDomTokens() {
    try {
      var view = doc.querySelector('[data-testid="conversation-view"]') || doc.body;
      if (!view) return 0;
      var textLen = (view.textContent || '').length;
      return Math.round(textLen / 4);
    } catch (_) {
      return 0;
    }
  }

  function triggerCompactPrompt() {
    try {
      var ed = doc.querySelector('[data-lexical-editor="true"], textarea, [contenteditable="true"]');
      if (!ed) return false;
      ed.focus();
      if (ed.tagName === 'TEXTAREA') {
        var proto = global.HTMLTextAreaElement && global.HTMLTextAreaElement.prototype;
        var desc = proto && Object.getOwnPropertyDescriptor(proto, 'value');
        if (desc && desc.set) desc.set.call(ed, '/compact');
        else ed.value = '/compact';
        ed.dispatchEvent(new Event('input', { bubbles: true }));
      } else {
        doc.execCommand && doc.execCommand('insertText', false, '/compact');
      }
      setTimeout(function () {
        var sendBtn = doc.querySelector('button[aria-label*="Send" i], button[data-testid*="send" i]');
        if (sendBtn && !sendBtn.disabled) sendBtn.click();
      }, 80);
      return true;
    } catch (_) {
      return false;
    }
  }

  function fmtNum(n) {
    if (n >= 1000000) return (n / 1000000).toFixed(1) + 'M';
    if (n >= 1000) return Math.round(n / 1000) + 'k';
    return String(n);
  }

  function ensureStyles() {
    if (doc.getElementById('ag-ctx-styles') || !doc.head) return;
    var s = doc.createElement('style');
    s.id = 'ag-ctx-styles';
    s.textContent =
      '#ag-ctx-btn{position:fixed;right:12px;top:max(54px,calc(var(--agy-inset-top,0px) + 46px));z-index:2147482900;' +
      'width:30px;height:30px;border-radius:999px;border:1px solid rgba(148,163,184,0.3);' +
      'background:rgba(15,23,42,0.82);color:#e2e8f0;padding:2px;cursor:pointer;display:flex;align-items:center;justify-content:center;' +
      'box-shadow:0 4px 12px rgba(0,0,0,0.28);}' +
      'html.light #ag-ctx-btn{background:rgba(255,255,255,0.9);color:#0f172a;border-color:rgba(15,23,42,0.16);}' +
      '#ag-ctx-pop{position:fixed;right:12px;top:max(90px,calc(var(--agy-inset-top,0px) + 82px));z-index:2147482901;' +
      'width:228px;border-radius:12px;padding:10px 12px;background:rgba(15,23,42,0.97);color:#f1f5f9;' +
      'border:1px solid rgba(148,163,184,0.28);box-shadow:0 14px 32px rgba(0,0,0,0.45);font:12px/1.35 sans-serif;display:none;}' +
      'html.light #ag-ctx-pop{background:rgba(255,255,255,0.98);color:#0f172a;border-color:rgba(15,23,42,0.16);}' +
      '#ag-ctx-pop.open{display:block;}';
    doc.head.appendChild(s);
  }

  function renderWidget() {
    if (!doc.body) return;
    ensureStyles();
    var btn = doc.getElementById('ag-ctx-btn');
    var pop = doc.getElementById('ag-ctx-pop');
    if (!btn) {
      state.lastRenderedPct = -1;
      btn = doc.createElement('button');
      btn.id = 'ag-ctx-btn';
      btn.type = 'button';
      btn.title = 'Context window usage';
      btn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        state.popoverOpen = !state.popoverOpen;
        renderWidget();
      });
      doc.body.appendChild(btn);
    }
    if (!pop) {
      pop = doc.createElement('div');
      pop.id = 'ag-ctx-pop';
      doc.body.appendChild(pop);
    }

    var total = state.inputTokens + state.outputTokens;
    if (total === 0) total = estimateDomTokens();
    var pct = Math.min(100, Math.max(0, Math.round((total / (state.limit || DEFAULT_LIMIT)) * 100)));
    state.pct = pct;

    if (pct !== state.lastRenderedPct) {
      state.lastRenderedPct = pct;
      var color = pct >= 85 ? '#ef4444' : (pct >= 60 ? '#f59e0b' : '#38bdf8');
      var r = 10;
      var circ = 2 * Math.PI * r;
      var dash = (circ * pct) / 100;

      btn.innerHTML =
        '<svg width="24" height="24" viewBox="0 0 24 24">' +
        '<circle cx="12" cy="12" r="' + r + '" fill="none" stroke="rgba(148,163,184,0.28)" stroke-width="2.5"/>' +
        '<circle cx="12" cy="12" r="' + r + '" fill="none" stroke="' + color + '" stroke-width="2.5" ' +
        'stroke-dasharray="' + dash.toFixed(1) + ' ' + circ.toFixed(1) + '" transform="rotate(-90 12 12)"/>' +
        '<text x="12" y="15" text-anchor="middle" font-size="7" font-weight="700" fill="currentColor">' + pct + '</text>' +
        '</svg>';
    }

    if (state.popoverOpen !== state.lastRenderedPopover) {
      state.lastRenderedPopover = state.popoverOpen;
      pop.className = state.popoverOpen ? 'open' : '';
    }
    if (state.popoverOpen) {
      pop.innerHTML =
        '<div style="font-weight:700;margin-bottom:6px;">Context Window (' + pct + '%)</div>' +
        '<div style="opacity:0.8;margin-bottom:8px;">In: ' + fmtNum(state.inputTokens || total) +
        ' · Out: ' + fmtNum(state.outputTokens) + ' / ' + fmtNum(state.limit) + '</div>' +
        '<label style="display:flex;align-items:center;gap:6px;margin-bottom:8px;cursor:pointer;">' +
        '<input id="ag-ctx-auto" type="checkbox"' + (state.autoCompact ? ' checked' : '') + '/>' +
        '<span>Auto-compact at 85% (idle)</span></label>' +
        '<button id="ag-ctx-compact" type="button" style="width:100%;padding:6px 10px;border:0;border-radius:8px;background:#38bdf8;color:#082f49;font-weight:700;cursor:pointer;">Compact Now (/compact)</button>';
      var chk = doc.getElementById('ag-ctx-auto');
      if (chk) {
        chk.addEventListener('change', function () {
          state.autoCompact = !!chk.checked;
          try { global.localStorage && global.localStorage.setItem(AUTO_COMPACT_KEY, String(state.autoCompact)); } catch (_) {}
        });
      }
      var cmpBtn = doc.getElementById('ag-ctx-compact');
      if (cmpBtn) {
        cmpBtn.addEventListener('click', function () {
          state.popoverOpen = false;
          renderWidget();
          triggerCompactPrompt();
        });
      }
    }
  }

  function scheduleRender() {
    if (renderTimer) return;
    renderTimer = setTimeout(function () {
      renderTimer = 0;
      renderWidget();
    }, 250);
  }

  if (global.addEventListener) {
    global.addEventListener('ag:context-usage', function (ev) {
      var parsed = readTokensFromPayload(ev && ev.detail && ev.detail.payload);
      if (parsed) {
        state.inputTokens = parsed.input;
        state.outputTokens = parsed.output;
        state.limit = parsed.limit;
        scheduleRender();
      }
    });
    global.addEventListener('ag:agent-status', function (ev) {
      var d = ev && ev.detail;
      if (d && d.fullyIdle && state.autoCompact && state.pct >= 85 && state.autoTriggeredForPct < 85) {
        state.autoTriggeredForPct = state.pct;
        triggerCompactPrompt();
      }
    });
  }

  doc.addEventListener('click', function (ev) {
    if (!state.popoverOpen) return;
    var pop = doc.getElementById('ag-ctx-pop');
    var btn = doc.getElementById('ag-ctx-btn');
    if (pop && !pop.contains(ev.target) && btn && !btn.contains(ev.target)) {
      state.popoverOpen = false;
      renderWidget();
    }
  });

  function scheduleInitialMount() {
    if (typeof global.requestIdleCallback === 'function') {
      setTimeout(function () {
        global.requestIdleCallback(renderWidget, { timeout: 3000 });
      }, 1500);
    } else {
      setTimeout(renderWidget, 2500);
    }
  }

  if (doc.readyState === 'loading') {
    doc.addEventListener('DOMContentLoaded', scheduleInitialMount, { once: true });
  } else {
    scheduleInitialMount();
  }

  global.__agContextMeter = { render: renderWidget, compact: triggerCompactPrompt };
}


})();
