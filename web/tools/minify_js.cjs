#!/usr/bin/env node
'use strict';

const fs = require('fs');
const vm = require('vm');

const REGEX_PREV_KEYWORDS = new Set([
  'return', 'typeof', 'void', 'delete', 'throw', 'case', 'in', 'of',
  'instanceof', 'new', 'else', 'do', 'await', 'yield', 'export', 'default'
]);

function isIdentStart(ch) {
  const c = ch.charCodeAt(0);
  return (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c === 36;
}

function isIdentPart(ch) {
  const c = ch.charCodeAt(0);
  return isIdentStart(ch) || (c >= 48 && c <= 57);
}

function canStartRegex(prevKind, prevWord) {
  if (!prevKind) return true;
  if (prevKind === 'punct') return true;
  if (prevKind === 'word' && REGEX_PREV_KEYWORDS.has(prevWord)) return true;
  return false;
}

function minify(src) {
  const n = src.length;
  const out = [];
  let i = 0;
  let lineStart = true;
  let pendingSpace = false;
  let prevKind = ''; // 'word' | 'num' | 'punct' | 'close'
  let prevWord = '';
  let lastOutChar = '';

  const tmplBraceStack = []; // stack of brace depths when inside `${...}` of template literal

  function emitChar(ch) {
    if (pendingSpace && !lineStart && out.length > 0 && lastOutChar !== '\n' && ch !== '\n') {
      out.push(' ');
    }
    pendingSpace = false;
    out.push(ch);
    lastOutChar = ch;
    lineStart = (ch === '\n');
  }

  function emitRaw(str) {
    if (!str) return;
    if (pendingSpace && !lineStart && out.length > 0 && lastOutChar !== '\n') {
      out.push(' ');
    }
    pendingSpace = false;
    out.push(str);
    lastOutChar = str.charAt(str.length - 1);
    lineStart = (lastOutChar === '\n');
  }

  function scanTemplateBody() {
    // Assumes opening backtick or closing '}' of `${...}` already processed/queued.
    while (i < n) {
      const ch = src[i];
      if (ch === '\\') {
        emitRaw(src.slice(i, Math.min(n, i + 2)));
        i += 2;
        continue;
      }
      if (ch === '$' && i + 1 < n && src[i + 1] === '{') {
        emitRaw('${');
        i += 2;
        tmplBraceStack.push(0);
        prevKind = 'punct';
        prevWord = '';
        return;
      }
      if (ch === '`') {
        emitChar('`');
        i++;
        prevKind = 'close';
        prevWord = '';
        return;
      }
      emitChar(ch);
      i++;
    }
  }

  while (i < n) {
    const ch = src[i];

    if (ch === '\r') {
      i++;
      continue;
    }

    if (ch === '\n') {
      pendingSpace = false;
      if (!lineStart && out.length > 0 && lastOutChar !== '\n') {
        out.push('\n');
        lastOutChar = '\n';
        lineStart = true;
      }
      i++;
      continue;
    }

    if (ch === ' ' || ch === '\t' || ch === '\f' || ch === '\v') {
      if (!lineStart) pendingSpace = true;
      i++;
      continue;
    }

    // Line comment
    if (ch === '/' && i + 1 < n && src[i + 1] === '/') {
      i += 2;
      while (i < n && src[i] !== '\n') i++;
      continue;
    }

    // Block comment
    if (ch === '/' && i + 1 < n && src[i + 1] === '*') {
      const keep = (i + 2 < n && src[i + 2] === '!');
      const start = i;
      i += 2;
      while (i < n && !(src[i] === '*' && i + 1 < n && src[i + 1] === '/')) i++;
      if (i < n) i += 2;
      if (keep) {
        emitRaw(src.slice(start, i));
      } else if (!lineStart) {
        pendingSpace = true;
      }
      continue;
    }

    // String literal
    if (ch === '"' || ch === "'") {
      const quote = ch;
      const start = i;
      i++;
      while (i < n) {
        if (src[i] === '\\') {
          i += 2;
          continue;
        }
        if (src[i] === quote) {
          i++;
          break;
        }
        if (src[i] === '\n') {
          break;
        }
        i++;
      }
      emitRaw(src.slice(start, i));
      prevKind = 'close';
      prevWord = '';
      continue;
    }

    // Template literal
    if (ch === '`') {
      emitChar('`');
      i++;
      scanTemplateBody();
      continue;
    }

    // Regex literal
    if (ch === '/' && canStartRegex(prevKind, prevWord)) {
      const start = i;
      i++;
      let inClass = false;
      while (i < n) {
        const rc = src[i];
        if (rc === '\\') {
          i += 2;
          continue;
        }
        if (rc === '[') {
          inClass = true;
          i++;
          continue;
        }
        if (rc === ']') {
          inClass = false;
          i++;
          continue;
        }
        if (rc === '/' && !inClass) {
          i++;
          break;
        }
        if (rc === '\n') {
          break;
        }
        i++;
      }
      while (i < n && isIdentStart(src[i])) i++;
      emitRaw(src.slice(start, i));
      prevKind = 'close';
      prevWord = '';
      continue;
    }

    // Template `${...}` interpolation braces
    if (tmplBraceStack.length > 0) {
      if (ch === '{') {
        tmplBraceStack[tmplBraceStack.length - 1]++;
      } else if (ch === '}') {
        if (tmplBraceStack[tmplBraceStack.length - 1] === 0) {
          tmplBraceStack.pop();
          emitChar('}');
          i++;
          scanTemplateBody();
          continue;
        }
        tmplBraceStack[tmplBraceStack.length - 1]--;
      }
    }

    // Identifiers / keywords
    if (isIdentStart(ch)) {
      const start = i;
      i++;
      while (i < n && isIdentPart(src[i])) i++;
      const word = src.slice(start, i);
      if (pendingSpace || (lastOutChar && (isIdentPart(lastOutChar)))) {
        if (!lineStart && out.length > 0 && lastOutChar !== '\n') {
          // Ensure separator if previous token ended with ident/number
          if (isIdentPart(lastOutChar)) pendingSpace = true;
        }
      }
      emitRaw(word);
      prevKind = 'word';
      prevWord = word;
      continue;
    }

    // Numbers
    const code = ch.charCodeAt(0);
    if (code >= 48 && code <= 57) {
      const start = i;
      i++;
      while (i < n && (isIdentPart(src[i]) || src[i] === '.')) i++;
      emitRaw(src.slice(start, i));
      prevKind = 'num';
      prevWord = '';
      continue;
    }

    // Punctuation / operators
    if (ch === ')' || ch === ']' || ch === '}' || ch === ';') {
      if (ch === ')' || ch === ']') {
        prevKind = 'close';
      } else {
        prevKind = 'punct';
      }
      prevWord = '';
      pendingSpace = false;
      emitChar(ch);
      i++;
      continue;
    }

    // Keep space before unary/binary ambiguity like `a + +b` or `a - -b`
    if ((ch === '+' || ch === '-') && lastOutChar === ch && pendingSpace) {
      emitChar(ch);
      prevKind = 'punct';
      prevWord = '';
      i++;
      continue;
    }

    // Drop unneeded horizontal space around safe punctuators
    if ('(,:{[='.indexOf(ch) !== -1) {
      pendingSpace = false;
    }
    emitChar(ch);
    prevKind = 'punct';
    prevWord = '';
    i++;
  }

  let res = out.join('');
  if (!res.endsWith('\n')) res += '\n';
  return res;
}

function minifyValidated(src, filename) {
  const out = minify(src);
  if (out.length >= src.length) {
    return src;
  }
  try {
    new vm.Script(out, { filename: filename || 'minified.js' });
    return out;
  } catch (_) {
    return src;
  }
}

if (require.main === module) {
  const args = process.argv.slice(2);
  if (args.length < 1) {
    console.error('Usage: minify_js.cjs <in.js> [out.js]');
    process.exit(1);
  }
  const inPath = args[0];
  const outPath = args[1] || inPath;
  const raw = fs.readFileSync(inPath, 'utf8');
  const min = minifyValidated(raw, inPath);
  fs.writeFileSync(outPath, min, 'utf8');
}

module.exports = { minify, minifyValidated };
