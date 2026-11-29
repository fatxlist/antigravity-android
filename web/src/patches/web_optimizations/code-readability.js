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
      '}';
    doc.head.appendChild(style);
  } catch (e) {}
}

installCodeReadability(doc);
