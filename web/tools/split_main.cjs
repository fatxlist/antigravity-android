#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');
const acorn = require('./vendor/acorn.js');

function fail(msg) {
  process.stderr.write(`split_main: ${msg}\n`);
  process.exit(1);
}

function isStrictDirective(stmt) {
  return (
    stmt &&
    stmt.type === 'ExpressionStatement' &&
    stmt.directive === 'use strict'
  );
}

function countRealStatements(body) {
  let count = 0;
  for (let i = 0; i < body.length; i++) {
    const stmt = body[i];
    if (stmt.type === 'EmptyStatement') continue;
    if (i === 0 && isStrictDirective(stmt)) continue;
    count++;
  }
  return count;
}

function extractPatternNames(pattern, out, seen) {
  if (!pattern) return;
  switch (pattern.type) {
    case 'Identifier':
      if (!seen.has(pattern.name)) {
        seen.add(pattern.name);
        out.push(pattern.name);
      }
      break;
    case 'ObjectPattern':
      for (const prop of pattern.properties) {
        if (prop.type === 'Property') {
          extractPatternNames(prop.value, out, seen);
        } else if (prop.type === 'RestElement') {
          extractPatternNames(prop.argument, out, seen);
        }
      }
      break;
    case 'ArrayPattern':
      for (const elem of pattern.elements) {
        if (elem) extractPatternNames(elem, out, seen);
      }
      break;
    case 'AssignmentPattern':
      extractPatternNames(pattern.left, out, seen);
      break;
    case 'RestElement':
      extractPatternNames(pattern.argument, out, seen);
      break;
    default:
      break;
  }
}

const SKIP_SCOPE_TYPES = new Set([
  'FunctionDeclaration',
  'FunctionExpression',
  'ArrowFunctionExpression',
  'StaticBlock',
]);

function collectVarsInNode(node, out, seen) {
  if (!node || typeof node !== 'object') return;
  if (Array.isArray(node)) {
    for (let i = 0; i < node.length; i++) {
      collectVarsInNode(node[i], out, seen);
    }
    return;
  }
  if (typeof node.type !== 'string') return;
  if (SKIP_SCOPE_TYPES.has(node.type)) return;

  if (node.type === 'VariableDeclaration' && node.kind === 'var') {
    for (const decl of node.declarations) {
      extractPatternNames(decl.id, out, seen);
    }
    return;
  }

  for (const key of Object.keys(node)) {
    if (key === 'type' || key === 'start' || key === 'end' || key === 'loc') {
      continue;
    }
    const child = node[key];
    if (child && typeof child === 'object') {
      collectVarsInNode(child, out, seen);
    }
  }
}

function collectGlobalVarNames(body, startIdx) {
  const names = [];
  const seen = new Set();
  for (let i = startIdx; i < body.length; i++) {
    const stmt = body[i];
    if (stmt.type === 'FunctionDeclaration') continue;
    collectVarsInNode(stmt, names, seen);
  }
  return names;
}

function balancePieces(pieces, count) {
  const groups = Array.from({ length: count }, () => []);
  if (count === 0 || pieces.length === 0) return groups;

  let total = 0;
  let maxPiece = 0;
  for (let i = 0; i < pieces.length; i++) {
    const len = pieces[i].length;
    total += len;
    if (len > maxPiece) maxPiece = len;
  }
  if (total === 0) {
    groups[0].push(...pieces);
    return groups;
  }
  if (count === 1 || pieces.length <= count) {
    for (let i = 0; i < pieces.length; i++) {
      groups[Math.min(i, count - 1)].push(pieces[i]);
    }
    return groups;
  }

  let lo = maxPiece;
  let hi = total;
  while (lo < hi) {
    const mid = Math.floor((lo + hi) / 2);
    let bins = 1;
    let cur = 0;
    for (let i = 0; i < pieces.length; i++) {
      const len = pieces[i].length;
      if (cur + len > mid && cur > 0) {
        bins++;
        cur = len;
      } else {
        cur += len;
      }
    }
    if (bins <= count) {
      hi = mid;
    } else {
      lo = mid + 1;
    }
  }

  const limit = lo;
  let gIdx = 0;
  let curBytes = 0;
  for (let i = 0; i < pieces.length; i++) {
    const piece = pieces[i];
    const remainingPieces = pieces.length - i;
    const remainingGroups = count - gIdx;
    if (gIdx < count - 1 && (remainingPieces === remainingGroups - 1 || (curBytes > 0 && curBytes + piece.length > limit))) {
      gIdx++;
      curBytes = 0;
    }
    groups[gIdx].push(piece);
    curBytes += piece.length;
  }
  return groups;
}

function isZeroArgIife(stmt) {
  if (!stmt || stmt.type !== 'ExpressionStatement') return null;
  let expr = stmt.expression;
  if (!expr || expr.type !== 'CallExpression') return null;

  let fn = null;
  if (
    expr.callee &&
    expr.callee.type === 'MemberExpression' &&
    !expr.callee.computed &&
    expr.callee.property &&
    expr.callee.property.type === 'Identifier' &&
    expr.callee.property.name === 'call' &&
    expr.callee.object &&
    expr.callee.object.type === 'FunctionExpression' &&
    expr.arguments.length === 1 &&
    expr.arguments[0].type === 'ThisExpression'
  ) {
    fn = expr.callee.object;
  } else if (
    expr.callee &&
    expr.callee.type === 'FunctionExpression' &&
    expr.arguments.length === 0
  ) {
    fn = expr.callee;
  }

  if (
    !fn ||
    fn.params.length !== 0 ||
    fn.async ||
    fn.generator ||
    !fn.body ||
    fn.body.type !== 'BlockStatement' ||
    fn.body.body.length < 2
  ) {
    return null;
  }

  for (const innerStmt of fn.body.body) {
    if (innerStmt.type === 'ReturnStatement') return null;
  }
  return fn;
}

function unwrapOuterIife(body) {
  let iifeIndex = -1;
  for (let i = body.length - 1; i >= 0; i--) {
    if (body[i].type !== 'EmptyStatement') {
      iifeIndex = i;
      break;
    }
  }
  if (iifeIndex === -1) return null;

  const fn = isZeroArgIife(body[iifeIndex]);
  if (!fn) return null;

  return {
    iifeIndex,
    leadingBody: body.slice(0, iifeIndex),
    innerBody: fn.body.body,
    blockStart: fn.body.start + 1,
    blockEnd: fn.body.end - 1,
  };
}

function splitBundle(inFile, outDir, chunkCount) {
  const src = fs.readFileSync(inFile, 'utf8');
  const ast = acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'script' });
  const body = ast.body;

  const unwrapped = unwrapOuterIife(body);
  let strict = false;
  let expectedPieceBytes = 0;
  let origStmtCount = 0;
  const fns = [];
  const rest = [];
  let varNames = [];

  if (unwrapped) {
    const { leadingBody, innerBody, blockStart, blockEnd } = unwrapped;
    const outerStrict = leadingBody.length > 0 && isStrictDirective(leadingBody[0]);
    const leadingStartIdx = outerStrict ? 1 : 0;
    let leadPrevEnd = outerStrict ? leadingBody[0].end : 0;
    const leadLastEnd =
      leadingBody.length > leadingStartIdx
        ? leadingBody[leadingBody.length - 1].end
        : leadPrevEnd;

    for (let i = leadingStartIdx; i < leadingBody.length; i++) {
      const stmt = leadingBody[i];
      const text = src.slice(leadPrevEnd, stmt.end);
      leadPrevEnd = stmt.end;
      if (stmt.type === 'FunctionDeclaration') {
        fns.push(text);
      } else {
        rest.push(text);
      }
    }

    const innerStrict = innerBody.length > 0 && isStrictDirective(innerBody[0]);
    const innerStartIdx = innerStrict ? 1 : 0;
    let innerPrevEnd = innerStrict ? innerBody[0].end : blockStart;
    strict = outerStrict || innerStrict;

    expectedPieceBytes = (leadLastEnd - (outerStrict ? leadingBody[0].end : 0)) + (blockEnd - innerPrevEnd);

    for (let i = innerStartIdx; i < innerBody.length; i++) {
      const stmt = innerBody[i];
      const text = src.slice(innerPrevEnd, stmt.end);
      innerPrevEnd = stmt.end;
      if (stmt.type === 'FunctionDeclaration') {
        fns.push(text);
      } else {
        rest.push(text);
      }
    }

    const innerTrailing = src.slice(innerPrevEnd, blockEnd);
    if (innerTrailing.length > 0) {
      if (rest.length > 0) {
        rest[rest.length - 1] += innerTrailing;
      } else if (fns.length > 0) {
        fns[fns.length - 1] += innerTrailing;
      } else {
        rest.push(innerTrailing);
      }
    }

    varNames = collectGlobalVarNames(leadingBody, leadingStartIdx).concat(
      collectGlobalVarNames(innerBody, innerStartIdx)
    );
    origStmtCount = countRealStatements(leadingBody) + countRealStatements(innerBody);
  } else {
    strict = body.length > 0 && isStrictDirective(body[0]);
    const startIdx = strict ? 1 : 0;
    let prevEnd = strict ? body[0].end : 0;
    expectedPieceBytes = src.length - prevEnd;

    for (let i = startIdx; i < body.length; i++) {
      const stmt = body[i];
      const text = src.slice(prevEnd, stmt.end);
      prevEnd = stmt.end;
      if (stmt.type === 'FunctionDeclaration') {
        fns.push(text);
      } else {
        rest.push(text);
      }
    }

    const trailing = src.slice(prevEnd);
    if (trailing.length > 0) {
      if (rest.length > 0) {
        rest[rest.length - 1] += trailing;
      } else if (fns.length > 0) {
        fns[fns.length - 1] += trailing;
      } else {
        rest.push(trailing);
      }
    }

    varNames = collectGlobalVarNames(body, startIdx);
    origStmtCount = countRealStatements(body);
  }

  let actualPieceBytes = 0;
  for (const p of fns) actualPieceBytes += p.length;
  for (const p of rest) actualPieceBytes += p.length;
  if (actualPieceBytes !== expectedPieceBytes) {
    fail(
      `piece byte mismatch: got ${actualPieceBytes}, expected ${expectedPieceBytes}`
    );
  }

  let fnBytes = 0;
  for (const p of fns) fnBytes += p.length;
  let restBytes = 0;
  for (const p of rest) restBytes += p.length;
  const totalBytes = fnBytes + restBytes;

  let fnCount = 0;
  let restCount = 0;
  if (chunkCount === 1) {
    if (fns.length > 0 && rest.length === 0) {
      fnCount = 1;
    } else {
      restCount = 1;
    }
  } else if (fns.length > 0 && rest.length > 0) {
    const raw = totalBytes > 0 ? Math.round((chunkCount * fnBytes) / totalBytes) : 1;
    fnCount = Math.max(1, Math.min(chunkCount - 1, raw));
    restCount = chunkCount - fnCount;
  } else if (fns.length > 0) {
    fnCount = chunkCount;
  } else {
    restCount = chunkCount;
  }

  let groups;
  if (chunkCount === 1 && fns.length > 0 && rest.length > 0) {
    groups = [fns.concat(rest)];
  } else {
    const fnGroups = balancePieces(fns, fnCount);
    const restGroups = balancePieces(rest, restCount);
    groups = fnGroups.concat(restGroups);
  }

  fs.mkdirSync(outDir, { recursive: true });
  for (const entry of fs.readdirSync(outDir)) {
    if (/^main-\d+\.js$/.test(entry)) {
      fs.rmSync(path.join(outDir, entry));
    }
  }

  let chunkStmtCount = 0;
  const written = [];

  for (let j = 0; j < chunkCount; j++) {
    const pieces = groups[j] || [];
    let chunkText = '';
    if (strict) {
      chunkText += "'use strict';\n";
    }
    if (j === 0 && varNames.length > 0) {
      chunkText += `var ${varNames.join(',')};\n`;
    }
    if (pieces.length > 0) {
      chunkText += `${pieces.join('\n;\n')}\n`;
    }

    let chunkAst;
    try {
      chunkAst = acorn.parse(chunkText, {
        ecmaVersion: 'latest',
        sourceType: 'script',
      });
    } catch (err) {
      fail(`chunk ${j} failed acorn parse: ${err.message}`);
    }
    chunkStmtCount += countRealStatements(chunkAst.body);

    const fileName = `main-${String(j).padStart(2, '0')}.js`;
    const filePath = path.join(outDir, fileName);
    fs.writeFileSync(filePath, chunkText, 'utf8');
    written.push({ fileName, bytes: Buffer.byteLength(chunkText, 'utf8') });
  }

  const hoistStmtCount = varNames.length > 0 ? 1 : 0;
  if (chunkStmtCount - hoistStmtCount !== origStmtCount) {
    fail(
      `statement count mismatch: chunks=${chunkStmtCount} (hoist=${hoistStmtCount}) vs orig=${origStmtCount}`
    );
  }

  return { written, varCount: varNames.length, origStmtCount, fnCount, restCount };
}

function main() {
  const args = process.argv.slice(2);
  if (args.length !== 3) {
    fail('usage: node split_main.cjs <in.js> <outDir> <N>');
  }
  const [inFile, outDir, countRaw] = args;
  const chunkCount = Number(countRaw);
  if (!Number.isInteger(chunkCount) || chunkCount < 1) {
    fail(`invalid chunk count: ${countRaw}`);
  }
  if (!fs.existsSync(inFile)) {
    fail(`input file not found: ${inFile}`);
  }

  const res = splitBundle(inFile, outDir, chunkCount);
  process.stdout.write(
    `split_main: ${res.written.length} chunks (fn=${res.fnCount}, rest=${res.restCount}), ${res.varCount} hoisted var(s), ${res.origStmtCount} stmt(s)\n`
  );
  for (const item of res.written) {
    process.stdout.write(`  ${item.fileName}  ${String(item.bytes).padStart(9)} bytes\n`);
  }
}

if (require.main === module) {
  main();
}

module.exports = { splitBundle };
