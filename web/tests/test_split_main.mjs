import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..');
const { splitBundle } = require(path.join(WEB_DIR, 'tools', 'split_main.cjs'));

function buildFixture() {
  const parts = ["'use strict';"];
  parts.push('var __out = {};');
  parts.push('__out.typeofLateFnBefore = typeof lateFn;');
  parts.push('__out.earlyCall = lateFn(3);');
  parts.push('__out.varBeforeAssign = earlyVar === undefined;');
  parts.push('__out.dupBefore = dupFn();');
  parts.push('__out.strictThis = checkStrictThis();');

  for (let i = 0; i < 100; i++) {
    parts.push(`function fillerFn${i}(x) { return x + ${i}; }`);
  }

  parts.push('function lateFn(x) { return fillerFn50(x) * 2; }');
  parts.push('function checkStrictThis() { return this === undefined; }');
  parts.push('function dupFn() { return "first"; }');

  parts.push('var earlyVar = 42;');
  parts.push('__out.varAfterAssign = earlyVar;');
  parts.push('for (var loopI = 0; loopI < 3; loopI++) {}');
  parts.push('__out.loopVarAfter = loopI;');
  parts.push('if (true) { var ifVar = 7; }');
  parts.push('__out.ifVar = ifVar;');
  parts.push('lbl: { var lblVar = 9; break lbl; }');
  parts.push('__out.lblVar = lblVar;');
  parts.push('var { a: destrA, ...destrRest } = { a: 10, b: 20 };');
  parts.push('var [arr0, , arr2 = 99] = [5, 6];');
  parts.push('__out.destr = [destrA, destrRest.b, arr0, arr2];');

  parts.push('const MY_CONST = 11;');
  parts.push('class Box { constructor(v) { this.v = v; } }');
  parts.push('__out.classVal = new Box(MY_CONST).v;');

  for (let i = 0; i < 100; i++) {
    parts.push(`__out.filler_${i} = fillerFn${i}(1);`);
  }

  // Statements relying on ASI (no semicolon), including do..while before '('
  parts.push('let asiVal = 10\nasiVal += 2\ndo { asiVal += 1; } while (false)\n(function() { asiVal += 5; })()\n__out.asiVal = asiVal;');
  parts.push('function dupFn() { return "second"; }');
  parts.push('__out.dupAfter = dupFn();');

  return parts.join('\n') + '\n';
}

function testFixtureEquivalence() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-split-fixture-'));
  try {
    const srcPath = path.join(tmpDir, 'fixture.js');
    const outDir = path.join(tmpDir, 'chunks');
    const fixtureSrc = buildFixture();
    fs.writeFileSync(srcPath, fixtureSrc, 'utf8');

    const res = splitBundle(srcPath, outDir, 4);
    assert.equal(res.written.length, 4, 'expected 4 fixture chunks');

    const ctxSingle = vm.createContext({});
    new vm.Script(fixtureSrc, { filename: 'fixture.js' }).runInContext(ctxSingle);

    const ctxSplit = vm.createContext({});
    for (let i = 0; i < 4; i++) {
      const name = `main-${String(i).padStart(2, '0')}.js`;
      const chunkSrc = fs.readFileSync(path.join(outDir, name), 'utf8');
      new vm.Script(chunkSrc, { filename: name }).runInContext(ctxSplit);
    }

    assert.deepStrictEqual(
      JSON.parse(JSON.stringify(ctxSplit.__out)),
      JSON.parse(JSON.stringify(ctxSingle.__out))
    );
    assert.deepStrictEqual(
      Object.keys(ctxSplit.__out),
      Object.keys(ctxSingle.__out)
    );
    console.log('test_split_main: fixture equivalence OK');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function testRealBundle() {
  const mainJs = path.join(WEB_DIR, 'generated', 'main.js');
  if (!fs.existsSync(mainJs)) {
    console.log('test_split_main: skipped real bundle (web/generated/main.js not built)');
    return;
  }

  if (process.env.AGY_VERIFY_EXISTING_CHUNKS === '1') {
    const existingDir = path.join(WEB_DIR, 'generated', 'main');
    const allExist = Array.from({ length: 12 }, (_, i) =>
      fs.existsSync(path.join(existingDir, `main-${String(i).padStart(2, '0')}.js`))
    ).every(Boolean);
    if (allExist) {
      let maxBytes = 0;
      for (let i = 0; i < 12; i++) {
        const name = `main-${String(i).padStart(2, '0')}.js`;
        const chunkPath = path.join(existingDir, name);
        const size = fs.statSync(chunkPath).size;
        if (size > maxBytes) maxBytes = size;
        assert.ok(size > 0, `empty ${name}`);
        assert.ok(size < 2.5 * 1024 * 1024, `${name} size ${size} exceeds 2.5 MiB`);
        new vm.Script(fs.readFileSync(chunkPath, 'utf8'), { filename: name });
      }
      console.log(`test_split_main: existing bundle OK (12 chunks, max ${(maxBytes / 1024).toFixed(1)} KiB)`);
      return;
    }
  }

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-split-real-'));
  try {
    const res = splitBundle(mainJs, tmpDir, 12);
    assert.equal(res.written.length, 12, 'expected 12 chunks for main.js');
    let maxBytes = 0;
    for (let i = 0; i < 12; i++) {
      const name = `main-${String(i).padStart(2, '0')}.js`;
      const chunkPath = path.join(tmpDir, name);
      assert.ok(fs.existsSync(chunkPath), `missing ${name}`);
      const size = fs.statSync(chunkPath).size;
      if (size > maxBytes) maxBytes = size;
      assert.ok(
        size < 2.5 * 1024 * 1024,
        `${name} size ${size} exceeds 2.5 MiB`
      );
      new vm.Script(fs.readFileSync(chunkPath, 'utf8'), { filename: name });
    }
    console.log(`test_split_main: real bundle OK (12 chunks, max ${(maxBytes / 1024).toFixed(1)} KiB)`);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function testIifeFixtureEquivalence() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'agy-split-iife-'));
  try {
    const srcPath = path.join(tmpDir, 'fixture_iife.js');
    const outDir = path.join(tmpDir, 'chunks');
    const innerSrc = buildFixture();
    const wrappedSrc = `function _agHelper(){return 1}\n(function(){${innerSrc}}).call(this);\n`;
    fs.writeFileSync(srcPath, wrappedSrc, 'utf8');

    const res = splitBundle(srcPath, outDir, 4);
    assert.equal(res.written.length, 4, 'expected 4 IIFE fixture chunks');

    const ctxSingle = vm.createContext({});
    const refSrc = `function _agHelper(){return 1}\n(function(){${innerSrc}\nglobalThis.__out = __out;}).call(this);\n`;
    new vm.Script(refSrc, { filename: 'fixture_iife.js' }).runInContext(ctxSingle);

    const ctxSplit = vm.createContext({});
    for (let i = 0; i < 4; i++) {
      const name = `main-${String(i).padStart(2, '0')}.js`;
      const chunkSrc = fs.readFileSync(path.join(outDir, name), 'utf8');
      assert.ok(chunkSrc.length > 0, `empty ${name}`);
      new vm.Script(chunkSrc, { filename: name }).runInContext(ctxSplit);
    }

    assert.equal(ctxSplit._agHelper(), 1);
    assert.deepStrictEqual(
      JSON.parse(JSON.stringify(ctxSplit.__out)),
      JSON.parse(JSON.stringify(ctxSingle.__out))
    );
    assert.deepStrictEqual(
      Object.keys(ctxSplit.__out),
      Object.keys(ctxSingle.__out)
    );
    console.log('test_split_main: IIFE fixture equivalence OK');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

testFixtureEquivalence();
testIifeFixtureEquivalence();
testRealBundle();
