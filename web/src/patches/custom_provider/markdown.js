/** Small dependency-free Markdown subset. Provider HTML is always plain text. */
function cpElement(tag, className, text) {
  var node = cpDoc.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}
async function cpCopyText(text, button) {
  try {
    if (cpGlobal.navigator.clipboard && cpGlobal.navigator.clipboard.writeText) {
      try { await cpGlobal.navigator.clipboard.writeText(text); }
      catch (e) { fallback(); }
    } else fallback();
    if (button) { button.textContent = 'Copied'; cpGlobal.setTimeout(function () { button.textContent = 'Copy'; }, 1500); }
    return true;
  } catch (e) { if (button) button.textContent = 'Copy failed'; return false; }
  function fallback() {
    var before = cpDoc.activeElement;
    var field = cpElement('textarea', 'agy-cp-copy-buffer');
    field.value = text;
    var host = cpDoc.querySelector('#agy-custom-provider [role="dialog"]') || cpDoc.body;
    host.appendChild(field);
    try {
      field.select();
      if (!cpDoc.execCommand('copy')) throw new Error('Clipboard unavailable');
    } finally { field.remove(); if (before && before.focus) before.focus(); }
  }
}
function cpInlineMarkdown(parent, text) {
  var re = /`([^`\n]+)`|\*\*([^*\n]+)\*\*|__([^_\n]+)__|\*([^*\n]+)\*|\[([^\]\n]+)\]\(([^\s)]+)\)/g;
  var last = 0, match;
  while ((match = re.exec(text))) {
    parent.appendChild(cpDoc.createTextNode(text.slice(last, match.index)));
    var element;
    if (match[1] !== undefined) element = cpElement('code', '', match[1]);
    else if (match[2] !== undefined || match[3] !== undefined) element = cpElement('strong', '', match[2] || match[3]);
    else if (match[4] !== undefined) element = cpElement('em', '', match[4]);
    else {
      try {
        var url = new URL(match[6]);
        if (!/^(https?:|mailto:)$/.test(url.protocol)) throw new Error('Unsafe URL');
        element = cpElement('a', '', match[5]);
        element.href = url.href; element.target = '_blank'; element.rel = 'noopener noreferrer';
      } catch (e) { element = cpDoc.createTextNode(match[0]); }
    }
    parent.appendChild(element);
    last = re.lastIndex;
  }
  parent.appendChild(cpDoc.createTextNode(text.slice(last)));
}
function cpRenderMarkdown(container, source) {
  var text = String(source || '');
  var clipped = text.length > 200000;
  var lines = text.slice(0, 200000).replace(/\r\n?/g, '\n').split('\n');
  var fragment = cpDoc.createDocumentFragment();
  var paragraph = [], list = null, listType = '';
  function flush() {
    if (paragraph.length) { var p = cpElement('p'); cpInlineMarkdown(p, paragraph.join('\n')); fragment.appendChild(p); paragraph = []; }
    list = null; listType = '';
  }
  for (var i = 0; i < lines.length; i++) {
    var line = lines[i];
    var fence = /^\s{0,3}(`{3,}|~{3,})([^\s`]*)\s*$/.exec(line);
    if (fence) {
      flush();
      var code = [], marker = fence[1].charAt(0), minimum = fence[1].length;
      while (++i < lines.length) {
        var closing = /^\s{0,3}(`+|~+)\s*$/.exec(lines[i]);
        if (closing && closing[1].charAt(0) === marker && closing[1].length >= minimum) break;
        code.push(lines[i]);
      }
      var frame = cpElement('div', 'agy-cp-code');
      var bar = cpElement('div', 'agy-cp-code-bar');
      bar.appendChild(cpElement('span', '', fence[2] || 'text'));
      var button = cpElement('button', 'agy-cp-copy', 'Copy'); button.type = 'button';
      button.setAttribute('aria-label', 'Copy code');
      var codeText = code.join('\n');
      button.addEventListener('click', function () { cpCopyText(codeText, button); });
      bar.appendChild(button); frame.appendChild(bar);
      var pre = cpElement('pre'); pre.appendChild(cpElement('code', '', code.join('\n')));
      frame.appendChild(pre); fragment.appendChild(frame);
      continue;
    }
    if (!line.trim()) { flush(); continue; }
    var heading = /^\s{0,3}(#{1,6})\s+(.+)$/.exec(line);
    if (heading) {
      flush(); var h = cpElement('h' + Math.min(6, heading[1].length + 2)); cpInlineMarkdown(h, heading[2]); fragment.appendChild(h); continue;
    }
    if (/^\s{0,3}([-*_])(?:\s*\1){2,}\s*$/.test(line)) { flush(); fragment.appendChild(cpElement('hr')); continue; }
    var quote = /^\s*>\s?(.*)$/.exec(line);
    if (quote) { flush(); var q = cpElement('blockquote'); cpInlineMarkdown(q, quote[1]); fragment.appendChild(q); continue; }
    var item = /^\s{0,6}([-+*]|\d+[.)])\s+(.+)$/.exec(line);
    if (item) {
      var type = /^\d/.test(item[1]) ? 'ol' : 'ul';
      if (!list || listType !== type) { flush(); list = cpElement(type); listType = type; fragment.appendChild(list); }
      var li = cpElement('li'); cpInlineMarkdown(li, item[2]); list.appendChild(li); continue;
    }
    if (list) flush();
    paragraph.push(line);
  }
  flush();
  if (clipped) fragment.appendChild(cpElement('p', 'agy-cp-hint', 'Long response truncated in the preview. Use Copy response for the full text.'));
  container.replaceChildren(fragment);
}
