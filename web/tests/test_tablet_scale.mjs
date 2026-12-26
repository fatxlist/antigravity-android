// test_tablet_scale.mjs - runtime test for tablet-scale.js.
// Run: node web/tests/test_tablet_scale.mjs

import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SRC = fs.readFileSync(
  path.join(root, 'src', 'patches', 'web_optimizations', 'tablet-scale.js'),
  'utf8',
);

const ORIGINAL =
  'width=device-width, initial-scale=1.0, viewport-fit=cover, maximum-scale=1.0, interactive-widget=resizes-content';

const MOBILE_UA =
  'Mozilla/5.0 (Linux; Android 17; Pixel 10 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36';
const DESKTOP_UA =
  'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Antigravity/2.35.2';

function assert(cond, msg) {
  if (!cond) throw new Error('assert: ' + msg);
}

function makeEnv(deviceWidth, ua, withMeta = true, deviceHeight = 800) {
  const listeners = {};
  const vvListeners = {};
  const meta = withMeta
    ? {
        content: ORIGINAL,
        getAttribute(name) {
          return name === 'content' ? this.content : null;
        },
        setAttribute(name, value) {
          if (name === 'content') this.content = value;
        },
      }
    : null;
  const doc = {
    querySelector(sel) {
      return sel === 'meta[name="viewport"]' ? meta : null;
    },
  };
  const win = {
    innerWidth: deviceWidth,
    innerHeight: deviceHeight,
    navigator: { userAgent: ua },
    addEventListener(type, fn) {
      listeners[type] = fn;
    },
    visualViewport: {
      width: deviceWidth,
      height: deviceHeight,
      scale: 1,
      addEventListener(type, fn) {
        vvListeners[type] = fn;
      },
    },
  };
  const sandbox = { global: win, doc, window: win, document: doc, console };
  vm.createContext(sandbox);
  vm.runInContext(SRC, sandbox, { filename: 'tablet-scale.js' });
  return {
    win,
    metaContent() {
      return meta ? meta.content : null;
    },
    setDeviceWidth(w, h = deviceHeight) {
      const m = /initial-scale=([\d.]+)/.exec(meta ? meta.content : '');
      const s = m ? parseFloat(m[1]) : 1;
      win.innerWidth = w / s;
      win.innerHeight = h / s;
      win.visualViewport.width = w / s;
      win.visualViewport.height = h / s;
      win.visualViewport.scale = s;
      if (listeners.resize) listeners.resize();
    },
    emit(type) {
      if (listeners[type]) listeners[type]();
    },
    emitVvResize() {
      if (vvListeners.resize) vvListeners.resize();
    },
  };
}

function scaledMeta(width, scale) {
  return (
    'width=' + Math.round(width / scale) +
    ', initial-scale=' + scale +
    ', viewport-fit=cover, maximum-scale=' + scale +
    ', interactive-widget=resizes-content'
  );
}

// 1. Phone widths: meta untouched.
let env = makeEnv(390, MOBILE_UA);
assert(env.metaContent() === ORIGINAL, 'phone 390px must not touch meta, got ' + env.metaContent());
env = makeEnv(599, MOBILE_UA);
assert(env.metaContent() === ORIGINAL, '599px must not touch meta, got ' + env.metaContent());

// 2. Tablet steps (narrowed layout width + scale + interactive-widget preserved).
env = makeEnv(600, MOBILE_UA);
assert(env.metaContent() === scaledMeta(600, 1.2), '600px must scale 1.2x, got ' + env.metaContent());
env = makeEnv(800, MOBILE_UA);
assert(env.metaContent() === scaledMeta(800, 1.3), '800px must scale 1.3x, got ' + env.metaContent());
env = makeEnv(1280, MOBILE_UA);
assert(env.metaContent() === scaledMeta(1280, 1.4), '1280px must scale 1.4x, got ' + env.metaContent());

// 3. Desktop Mode UA: never scale, even on a wide tablet.
env = makeEnv(1280, DESKTOP_UA);
assert(env.metaContent() === ORIGINAL, 'desktop UA must not touch meta, got ' + env.metaContent());

// 4. Resize follows the width and restores original when narrow.
env = makeEnv(390, MOBILE_UA);
assert(env.metaContent() === ORIGINAL, 'starts unscaled at 390px');
env.setDeviceWidth(800);
assert(env.metaContent() === scaledMeta(800, 1.3), 'resize to 800px must scale 1.3x, got ' + env.metaContent());
env.setDeviceWidth(390);
assert(env.metaContent() === ORIGINAL, 'resize back to 390px must restore original meta, got ' + env.metaContent());

// 5. Step up/down while already scaled: no oscillation, device width recovered.
env = makeEnv(800, MOBILE_UA);
assert(env.metaContent() === scaledMeta(800, 1.3), 'starts scaled 1.3x at 800px');
env.setDeviceWidth(1280);
assert(env.metaContent() === scaledMeta(1280, 1.4), 'resize 800->1280 must step up to 1.4x, got ' + env.metaContent());
env.setDeviceWidth(640);
assert(env.metaContent() === scaledMeta(640, 1.2), 'resize 1280->640 must step down to 1.2x, got ' + env.metaContent());

// 6. Missing viewport meta: no crash, nothing to scale.
env = makeEnv(800, MOBILE_UA, false);
assert(env.metaContent() === null, 'missing meta must stay missing');

// 7. Phone landscape: wide width with short height (<600) must NOT tablet-scale.
env = makeEnv(840, MOBILE_UA, true, 376);
assert(env.metaContent() === ORIGINAL, 'phone landscape 840x376 must not scale, got ' + env.metaContent());
env = makeEnv(915, MOBILE_UA, true, 412);
assert(env.metaContent() === ORIGINAL, 'phone landscape 915x412 must not scale, got ' + env.metaContent());

// 8. Phone portrait -> landscape -> portrait stays ORIGINAL throughout.
env = makeEnv(376, MOBILE_UA, true, 840);
assert(env.metaContent() === ORIGINAL, 'phone portrait starts ORIGINAL');
env.setDeviceWidth(840, 376);
assert(env.metaContent() === ORIGINAL, 'phone rotated to landscape stays ORIGINAL');
env.setDeviceWidth(376, 840);
assert(env.metaContent() === ORIGINAL, 'phone rotated back to portrait stays ORIGINAL');

// 9. Tablet/foldable (840x700 -> 1.3x) folded/rotated to narrow phone (376x840)
// even when innerWidth stays pinned at hardcoded width=646.
env = makeEnv(840, MOBILE_UA, true, 700);
assert(env.metaContent() === scaledMeta(840, 1.3), 'unfolded 840x700 scales 1.3x, got ' + env.metaContent());
env.win.innerWidth = 646;
env.win.visualViewport.width = 646;
env.win.visualViewport.height = 1443;
env.win.visualViewport.scale = 376 / 646;
env.emit('orientationchange');
assert(env.metaContent() === ORIGINAL, 'must restore ORIGINAL via visualViewport when innerWidth is pinned, got ' + env.metaContent());

// 10. Native __AG_VIEWPORT_DP__ overrides pinned innerWidth on agy:fold-layout.
env = makeEnv(840, MOBILE_UA, true, 700);
assert(env.metaContent() === scaledMeta(840, 1.3), 'starts scaled 1.3x');
env.win.innerWidth = 646;
env.win.__AG_VIEWPORT_DP__ = { w: 376, h: 840 };
env.emit('agy:fold-layout');
assert(env.metaContent() === ORIGINAL, 'must restore ORIGINAL via __AG_VIEWPORT_DP__ on agy:fold-layout, got ' + env.metaContent());

// 11. visualViewport resize triggers apply().
env = makeEnv(840, MOBILE_UA, true, 700);
assert(env.metaContent() === scaledMeta(840, 1.3), 'starts scaled 1.3x for vv resize');
env.win.visualViewport.width = 646;
env.win.visualViewport.height = 290;
env.win.visualViewport.scale = 376 / 646;
env.emitVvResize();
assert(env.metaContent() === ORIGINAL, 'must restore ORIGINAL on visualViewport resize, got ' + env.metaContent());

console.log('test_tablet_scale.mjs: OK');
