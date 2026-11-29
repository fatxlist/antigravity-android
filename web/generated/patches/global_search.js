(function(){
/**
 * patches/global_search/install.js - Global conversation transcript search modal
 * (button + Ctrl+K) with navigation and smooth scroll/highlight to matched message.
 */
var global = typeof window !== 'undefined' ? window : this;
var doc = global.document;

if (!global.__agGlobalSearch && doc) {
  var open = false;
  var debounceTimer = 0;

  function ensureSearchStyles() {
    if (doc.getElementById('ag-gsearch-styles') || !doc.head) return;
    var st = doc.createElement('style');
    st.id = 'ag-gsearch-styles';
    st.textContent =
      '#ag-gsearch-trigger{position:fixed;right:48px;top:max(54px,calc(var(--agy-inset-top,0px) + 46px));z-index:2147482900;' +
      'width:30px;height:30px;border-radius:999px;border:1px solid rgba(148,163,184,0.3);' +
      'background:rgba(15,23,42,0.82);color:#e2e8f0;cursor:pointer;display:flex;align-items:center;justify-content:center;' +
      'font:600 13px/1 sans-serif;box-shadow:0 4px 12px rgba(0,0,0,0.28);}' +
      'html.light #ag-gsearch-trigger{background:rgba(255,255,255,0.9);color:#0f172a;border-color:rgba(15,23,42,0.16);}' +
      '#ag-gsearch-modal{position:fixed;inset:0;z-index:2147483010;background:rgba(2,6,23,0.62);display:none;align-items:flex-start;justify-content:center;padding-top:max(56px,env(safe-area-inset-top,56px));}' +
      '#ag-gsearch-modal.open{display:flex;}' +
      '#ag-gsearch-box{width:min(520px,92vw);max-height:74dvh;display:flex;flex-direction:column;border-radius:14px;padding:12px;' +
      'background:rgba(15,23,42,0.98);color:#f1f5f9;border:1px solid rgba(148,163,184,0.3);box-shadow:0 20px 44px rgba(0,0,0,0.5);font:13px/1.35 sans-serif;}' +
      'html.light #ag-gsearch-box{background:#ffffff;color:#0f172a;border-color:rgba(15,23,42,0.16);}' +
      '.ag-gs-hit{padding:8px 10px;border-radius:8px;cursor:pointer;border:1px solid transparent;margin-top:6px;background:rgba(148,163,184,0.08);}' +
      '.ag-gs-hit:hover{border-color:#38bdf8;}' +
      '.ag-gs-highlight{outline:2px solid #38bdf8 !important;background:rgba(56,189,248,0.18) !important;transition:background 0.4s ease;}';
    doc.head.appendChild(st);
  }

  function jumpToMessageText(matchText) {
    if (!matchText || !doc.body) return;
    var needle = String(matchText).trim().slice(0, 48).toLowerCase();
    if (!needle) return;
    var attempts = 0;

    function tryFindAndScroll() {
      var nodes = doc.querySelectorAll('[data-testid="conversation-view"] p, [data-testid="conversation-view"] li, [data-testid="conversation-view"] pre, main p, main div');
      for (var i = 0; i < nodes.length; i++) {
        var n = nodes[i];
        var txt = (n.textContent || '').toLowerCase();
        if (txt.indexOf(needle) !== -1 && txt.length < 4000) {
          n.scrollIntoView({ behavior: 'smooth', block: 'center' });
          n.classList.add('ag-gs-highlight');
          setTimeout(function () { n.classList.remove('ag-gs-highlight'); }, 2500);
          return true;
        }
      }
      return false;
    }

    if (tryFindAndScroll()) return;
    if (typeof global.MutationObserver === 'function') {
      var obs = new global.MutationObserver(function () {
        attempts++;
        if (tryFindAndScroll() || attempts > 40) {
          obs.disconnect();
        }
      });
      obs.observe(doc.body, { childList: true, subtree: true });
      setTimeout(function () { obs.disconnect(); }, 3200);
    }
  }

  function openSearchResult(hit) {
    toggleModal(false);
    if (!hit || !hit.conversationId) return;
    if (typeof global.__agOpenConversation === 'function') {
      global.__agOpenConversation(hit.conversationId);
    } else if (global.history && typeof global.history.pushState === 'function') {
      global.history.pushState(null, '', '/c/' + encodeURIComponent(hit.conversationId));
      global.dispatchEvent && global.dispatchEvent(new PopStateEvent('popstate'));
    }
    setTimeout(function () {
      jumpToMessageText(hit.matchText || hit.snippet);
    }, 350);
  }

  function runSearchQuery(q, listEl) {
    if (!listEl) return;
    var clean = String(q || '').trim();
    if (clean.length < 2) {
      listEl.innerHTML = '<div style="opacity:0.65;padding:10px 4px;">Type at least 2 characters to search all conversation transcripts.</div>';
      return;
    }
    var bridge = global.Android;
    var tok = global.__AG_NATIVE_BRIDGE_TOKEN__;
    if (!bridge || !tok || typeof bridge.searchConversations !== 'function') {
      listEl.innerHTML = '<div style="opacity:0.65;padding:10px 4px;">Native search bridge unavailable.</div>';
      return;
    }
    var hits = [];
    try {
      hits = JSON.parse(String(bridge.searchConversations(String(tok), clean) || '[]'));
    } catch (_) {}
    if (!Array.isArray(hits) || hits.length === 0) {
      listEl.innerHTML = '<div style="opacity:0.65;padding:10px 4px;">No matches found.</div>';
      return;
    }
    listEl.innerHTML = '';
    hits.forEach(function (hit) {
      var row = doc.createElement('div');
      row.className = 'ag-gs-hit';
      var t = doc.createElement('div');
      t.style.cssText = 'font-weight:700;font-size:12px;margin-bottom:2px;';
      t.textContent = hit.title || hit.conversationId;
      var sn = doc.createElement('div');
      sn.style.cssText = 'font-size:12px;opacity:0.82;word-break:break-word;';
      sn.textContent = hit.snippet || '';
      row.appendChild(t);
      row.appendChild(sn);
      row.addEventListener('click', function () { openSearchResult(hit); });
      listEl.appendChild(row);
    });
  }

  function ensureDom() {
    if (!doc.body) return;
    ensureSearchStyles();
    if (!doc.getElementById('ag-gsearch-trigger')) {
      var trig = doc.createElement('button');
      trig.id = 'ag-gsearch-trigger';
      trig.type = 'button';
      trig.title = 'Search all chats (Ctrl+K)';
      trig.textContent = '\u2315';
      trig.addEventListener('click', function () { toggleModal(true); });
      doc.body.appendChild(trig);
    }
    if (!doc.getElementById('ag-gsearch-modal')) {
      var modal = doc.createElement('div');
      modal.id = 'ag-gsearch-modal';
      modal.innerHTML =
        '<div id="ag-gsearch-box">' +
        '<div style="display:flex;gap:8px;align-items:center;">' +
        '<input id="ag-gsearch-input" type="search" placeholder="Search across all conversations..." ' +
        'style="flex:1;height:36px;padding:0 10px;border-radius:8px;border:1px solid rgba(148,163,184,0.32);background:rgba(148,163,184,0.1);color:inherit;font-size:13px;" />' +
        '<button id="ag-gsearch-close" type="button" style="height:34px;padding:0 10px;border:0;border-radius:8px;background:rgba(148,163,184,0.2);color:inherit;cursor:pointer;">Close</button>' +
        '</div>' +
        '<div id="ag-gsearch-results" style="overflow-y:auto;margin-top:6px;"></div>' +
        '</div>';
      modal.addEventListener('click', function (ev) {
        if (ev.target === modal) toggleModal(false);
      });
      doc.body.appendChild(modal);

      var inp = doc.getElementById('ag-gsearch-input');
      var resEl = doc.getElementById('ag-gsearch-results');
      var cls = doc.getElementById('ag-gsearch-close');
      if (cls) cls.addEventListener('click', function () { toggleModal(false); });
      if (inp) {
        inp.addEventListener('input', function () {
          clearTimeout(debounceTimer);
          debounceTimer = setTimeout(function () { runSearchQuery(inp.value, resEl); }, 180);
        });
      }
    }
  }

  function toggleModal(show) {
    ensureDom();
    open = show === undefined ? !open : !!show;
    var modal = doc.getElementById('ag-gsearch-modal');
    if (modal) modal.className = open ? 'open' : '';
    if (open) {
      var inp = doc.getElementById('ag-gsearch-input');
      var resEl = doc.getElementById('ag-gsearch-results');
      if (inp) {
        inp.focus();
        runSearchQuery(inp.value, resEl);
      }
    }
  }

  doc.addEventListener('keydown', function (ev) {
    if ((ev.ctrlKey || ev.metaKey) && String(ev.key || '').toLowerCase() === 'k') {
      ev.preventDefault();
      toggleModal(true);
    } else if (ev.key === 'Escape' && open) {
      toggleModal(false);
    }
  });

  function scheduleInitialMount() {
    if (typeof global.requestIdleCallback === 'function') {
      setTimeout(function () {
        global.requestIdleCallback(ensureDom, { timeout: 3000 });
      }, 1500);
    } else {
      setTimeout(ensureDom, 2500);
    }
  }

  if (doc.readyState === 'loading') {
    doc.addEventListener('DOMContentLoaded', scheduleInitialMount, { once: true });
  } else {
    scheduleInitialMount();
  }

  global.__agGlobalSearch = { open: function () { toggleModal(true); }, close: function () { toggleModal(false); } };
}


})();
