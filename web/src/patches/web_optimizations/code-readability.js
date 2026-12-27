/**
 * patches/web_optimizations/code-readability.js - Prism code-block readability
 * polish (line-height 1.6, tab-size 2 on narrow screens, dark selection highlight)
 * applied dynamically so upstream jetbox.css updates never clobber it.
 */
function installCodeReadability(doc) {
  try {
    if (!doc || !doc.head || doc.getElementById('agy-code-readability-css')) return;
    var style = doc.createElement('style');
    style.id = 'agy-code-readability-css';
    style.textContent =
      'code[class*="language-"], pre[class*="language-"] {' +
      '  line-height: 1.6 !important;' +
      '  -moz-tab-size: 2;' +
      '  tab-size: 2;' +
      '  -webkit-overflow-scrolling: touch;' +
      '}' +
      'pre[class*="language-"] {' +
      '  border-radius: 0.4em;' +
      '}' +
      ':not(pre) > code[class*="language-"] {' +
      '  padding: 0.1em 0.3em;' +
      '  border-radius: 0.3em;' +
      '}' +
      '.theme-dark pre[class*="language-"]::selection,' +
      '.theme-dark pre[class*="language-"] ::selection,' +
      '.theme-dark code[class*="language-"]::selection,' +
      '.theme-dark code[class*="language-"] ::selection {' +
      '  text-shadow: none;' +
      '  background: var(--bg-selection, #264f78);' +
      '}' +
      'pre.agy-code-wrap, pre.agy-code-wrap > code { white-space: pre-wrap !important; overflow-wrap: anywhere !important; word-break: break-word !important; }' +
      '.agy-code-tools { position: sticky; top: 4px; float: right; display: inline-flex; gap: 4px; margin: 4px 4px -26px 8px; z-index: 2; }' +
      '.agy-code-tool-btn { min-height: 22px; padding: 2px 7px; border-radius: 5px; border: 1px solid rgba(148,163,184,0.35); background: rgba(15,23,42,0.78); color: #e2e8f0; font-size: 10.5px; font-weight: 600; cursor: pointer; touch-action: manipulation; }' +
      'html.light .agy-code-tool-btn { background: rgba(241,245,249,0.92); color: #0f172a; }' +
      '.agy-code-tool-btn:active { opacity: 0.72; }';
    doc.head.appendChild(style);
    if (typeof doc.querySelectorAll === 'function' && typeof doc.createElement === 'function') {
      var timer = 0;
      var bindWrap = function (targetPre, btn) {
        btn.addEventListener('click', function (ev) {
          if (ev && ev.stopPropagation) ev.stopPropagation();
          var wrapped = targetPre.classList.toggle('agy-code-wrap');
          btn.textContent = wrapped ? 'NoWrap' : 'Wrap';
        });
      };
      var bindCopy = function (targetPre, btn) {
        btn.addEventListener('click', function (ev) {
          if (ev && ev.stopPropagation) ev.stopPropagation();
          var code = targetPre.querySelector ? targetPre.querySelector('code') : null;
          var raw = '';
          if (code) {
            raw = String(code.textContent || '');
          } else if (targetPre.childNodes) {
            for (var ci = 0; ci < targetPre.childNodes.length; ci++) {
              var ch = targetPre.childNodes[ci];
              if (ch && ch.getAttribute && ch.getAttribute('data-agy-code-ui') === '1') continue;
              raw += ch ? String(ch.textContent || '') : '';
            }
          }
          if (!raw) return;
          try {
            if (global.navigator && global.navigator.clipboard && global.navigator.clipboard.writeText) {
              global.navigator.clipboard.writeText(raw);
            }
            btn.textContent = 'Copied';
            setTimeout(function () { btn.textContent = 'Copy'; }, 1200);
          } catch (_) {}
        });
      };
      var enhanceCodeBlocks = function () {
        timer = 0;
        if (global.__AG_STREAM_ACTIVE__) return;
        var pres = doc.querySelectorAll('[data-testid="autoscroll-viewport"] pre');
        for (var i = 0; i < pres.length; i++) {
          var pre = pres[i];
          if (!pre || pre.getAttribute('data-agy-code-tools') === '1') continue;
          if (pre.closest && pre.closest('#agy-custom-provider')) continue;
          pre.setAttribute('data-agy-code-tools', '1');
          var tools = doc.createElement('div');
          tools.className = 'agy-code-tools';
          tools.setAttribute('data-agy-code-ui', '1');
          var wrapBtn = doc.createElement('button');
          wrapBtn.type = 'button';
          wrapBtn.className = 'agy-code-tool-btn';
          wrapBtn.textContent = 'Wrap';
          bindWrap(pre, wrapBtn);
          var copyBtn = doc.createElement('button');
          copyBtn.type = 'button';
          copyBtn.className = 'agy-code-tool-btn';
          copyBtn.textContent = 'Copy';
          bindCopy(pre, copyBtn);
          tools.appendChild(wrapBtn);
          tools.appendChild(copyBtn);
          pre.insertBefore(tools, pre.firstChild);
        }
      };
      var scheduleEnhance = function () {
        if (timer) return;
        timer = setTimeout(enhanceCodeBlocks, 260);
      };
      if (global.__AG_DOM_HUB__ && typeof global.__AG_DOM_HUB__.subscribe === 'function') {
        global.__AG_DOM_HUB__.subscribe(scheduleEnhance, { structuralOnly: true });
      }
      if (typeof global.addEventListener === 'function') {
        global.addEventListener('agy:stream-idle', scheduleEnhance, { passive: true });
      }
      enhanceCodeBlocks();
    }
  } catch (e) {}
}

installCodeReadability(doc);
