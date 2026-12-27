#!/usr/bin/env python3
"""Unit tests for the sandboxMode patch in web/patch_main.py.

Run: python3 -B web/tests/test_patch_main_sandbox.py
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import patch_main  # noqa: E402

W1A_UNPATCHED = (
    '/* Desktop Mode */\n'
    'function W1a(a){switch(a){'
    'case "use_global":return{sandboxMode:void 0,autoExecutionPolicy:X};'
    'case "request_review":return{sandboxMode:!1,autoExecutionPolicy:Y};'
    'case "vetted":return{sandboxMode:!1,autoExecutionPolicy:Z};'
    'case "auto":return{sandboxMode:!0,autoExecutionPolicy:A};'
    'case "turbo":return{sandboxMode:!1,autoExecutionPolicy:B};'
    'default:return{sandboxMode:!0,autoExecutionPolicy:C}}}'
)


def _run_patch_main(content):
    with tempfile.NamedTemporaryFile(
        "w", suffix=".js", delete=False, encoding="utf-8"
    ) as f:
        f.write(content)
        path = f.name
    try:
        ok = patch_main.patch_main(path)
        with open(path, encoding="utf-8") as f:
            return ok, f.read()
    finally:
        os.unlink(path)


class SandboxPatchTest(unittest.TestCase):
    def test_flips_auto_and_default_only(self):
        ok, out = _run_patch_main(W1A_UNPATCHED)
        self.assertTrue(ok)
        self.assertIn('case "auto":return{sandboxMode:!1', out)
        self.assertIn("default:return{sandboxMode:!1", out)
        self.assertNotIn("sandboxMode:!0", out)
        self.assertIn('case "use_global":return{sandboxMode:void 0', out)
        self.assertIn('case "request_review":return{sandboxMode:!1', out)
        self.assertIn('case "turbo":return{sandboxMode:!1', out)

    def test_idempotent(self):
        ok, out = _run_patch_main(W1A_UNPATCHED)
        self.assertTrue(ok)
        ok2, out2 = _run_patch_main(out)
        self.assertTrue(ok2)
        self.assertEqual(out, out2)

    def test_already_patched_is_ok(self):
        already = W1A_UNPATCHED.replace("sandboxMode:!0", "sandboxMode:!1")
        ok, out = _run_patch_main(already)
        self.assertTrue(ok)
        self.assertEqual(already, out)

    def test_desktop_marker_does_not_skip_sandbox(self):
        fixture = '/* Desktop Mode */\n' + W1A_UNPATCHED
        ok, out = _run_patch_main(fixture)
        self.assertTrue(ok)
        self.assertNotIn("sandboxMode:!0", out)
        self.assertIn('case "auto":return{sandboxMode:!1', out)

    def test_missing_or_ambiguous_pattern_leaves_content_untouched(self):
        missing_src = 'var x = "Desktop Mode";\n'
        patched, changed = patch_main._disable_desktop_sandbox(missing_src)
        self.assertFalse(changed)
        self.assertEqual(patched, missing_src)

        ambiguous_src = W1A_UNPATCHED + "\n" + W1A_UNPATCHED
        patched2, changed2 = patch_main._disable_desktop_sandbox(ambiguous_src)
        self.assertFalse(changed2)
        self.assertEqual(patched2, ambiguous_src)

        # Graceful fallback through patch_main() leaves unmatched bundle untouched and returns True.
        ok, out = _run_patch_main(missing_src)
        self.assertTrue(ok)
        self.assertEqual(out, missing_src)

    def test_flips_conditional_default_v240(self):
        v240_src = (
            '/* Desktop Mode */\n'
            'function W1a(a,b,c,d){switch(a){'
            'case "use_global":return{sandboxMode:void 0};'
            'case "request_review":return{sandboxMode:!1};'
            'case "auto":return{sandboxMode:!0};'
            'case "turbo":return{sandboxMode:!1};'
            'default:return!d||c&&!b?{sandboxMode:!0}:{sandboxMode:!1}}}'
        )
        ok, out = _run_patch_main(v240_src)
        self.assertTrue(ok)
        self.assertIn('case "auto":return{sandboxMode:!1', out)
        self.assertIn('default:return!d||c&&!b?{sandboxMode:!1', out)
        self.assertNotIn('sandboxMode:!0', out)


class PluginAuthRedirectPatchTest(unittest.TestCase):
    PLUGIN_AUTH_UNPATCHED = (
        '/* Desktop Mode */\n'
        'function qUe(a){a=a?.host;return a!==void 0&&(kUe(x9.Web,a)||kUe(x9.Extension.Cider,a))?2:1}'
    )

    def test_forces_redirect_mode_for_plugin_oauth(self):
        ok, out = _run_patch_main(self.PLUGIN_AUTH_UNPATCHED)
        self.assertTrue(ok)
        self.assertIn("function qUe(a){return 1}", out)
        self.assertNotIn("x9.Extension.Cider", out)

    def test_plugin_auth_patch_is_idempotent(self):
        ok, out = _run_patch_main(self.PLUGIN_AUTH_UNPATCHED)
        self.assertTrue(ok)
        ok2, out2 = _run_patch_main(out)
        self.assertTrue(ok2)
        self.assertEqual(out, out2)

    def test_unmatched_or_ambiguous_plugin_auth_leaves_untouched(self):
        plain = "function foo(x){return x?2:1;}"
        patched, changed = patch_main._force_plugin_auth_redirect_mode(plain)
        self.assertFalse(changed)
        self.assertEqual(patched, plain)

        ambig = self.PLUGIN_AUTH_UNPATCHED + "\n" + self.PLUGIN_AUTH_UNPATCHED
        patched2, changed2 = patch_main._force_plugin_auth_redirect_mode(ambig)
        self.assertFalse(changed2)
        self.assertEqual(patched2, ambig)


class AnyFileAttachmentsPatchTest(unittest.TestCase):
    ATTACH_UNPATCHED = (
        'var exts={txt:"text/plain",dart:"text/plain",scala:"text/plain",gradle:"text/plain"};'
        'function guard(fileObj,mimeVar){if(!fooMap||fooMap.get(mimeVar)===!0)return!1;fileObj=extFn(fileObj.name);return!0}'
        'function check(fileObj){if(fileObj.size>1048576)errCb?.("Text file size exceeds 1MB limit"),logFn(enumObj.VALIDATION_CHECK_FAILED,Error("Text file size exceeds 1MB limit"))}'
    )

    def test_patches_shifted_identifiers_and_adds_markdown(self):
        patched, changed = patch_main._inject_any_file_attachments(self.ATTACH_UNPATCHED)
        self.assertTrue(changed)
        self.assertIn('md:"text/markdown"', patched)
        self.assertIn('markdown:"text/markdown"', patched)
        self.assertIn('smali:"text/plain"', patched)
        self.assertIn('Text file size exceeds 10MB limit', patched)
        self.assertIn('fileObj.size>10485760)errCb?.("Text file size exceeds 10MB limit"),logFn(enumObj.VALIDATION_CHECK_FAILED', patched)
        self.assertIn('mimeVar==="application/octet-stream")return!1;fileObj=extFn(fileObj.name);', patched)

        patched2, changed2 = patch_main._inject_any_file_attachments(patched)
        self.assertFalse(changed2)
        self.assertEqual(patched, patched2)


class Level1And2MainPatchesTest(unittest.TestCase):
    SAMPLE = (
        '/* Desktop Mode */\n'
        'function vda(a,b,c,d){var f=new gg,g=Uf(c),h="",k=new AbortController;'
        'uda(a,c,l=>{g=l;f.fire(l)},k,{...d,onSubscriberIdChanged:l=>{h=l;d?.onSubscriberIdChanged?.(l)}})'
        '.catch(l=>{k.signal.aborted||console.error("[createAgentStateSession] unexpected stream rejection:",String(l))});'
        'return{getState:()=>g,onDidChange:f.event,dispose:()=>{k.abort("disposed");f.dispose()},'
        'requestPageUpdate:async l=>b(vc(Req,{conversationId:c,subscriberId:h,stepPageBounds:l}))}}\n'
        'var Ttb={startIndex:-50},Utb={startIndex:-1},Vtb={startIndex:0,endIndexExclusive:0},'
        'Wtb={expansion:{minBatchSize:15,multiplier:.5,maxBatchSize:50},'
        'timing:{throttleMs:100,retryDelayMs:1E3,oppositeDirectionCooldownMs:1E3},'
        'trigger:{innerRadiusPx:600,contractionSafetyPx:3E3,outerRadiusPx:5E3}};\n'
        'function aub(a,b){a.s.delete(b)}\n'
        'function bub(a,b,c){c.gcTimer!==void 0&&clearTimeout(c.gcTimer);'
        'c.gcTimer=setTimeout(()=>{a.s.get(b)===c&&c.holds<=0&&aub(a,b)},3E4)}'
        'class Xtb{constructor(a){this.s=new Map;this._f=a}'
        'dispose(){for(let [a]of this.s.entries())aub(this,a)}}\n'
        'const Lma=new Map;function Pj(a,b=!1){if(a){var c=b?`${a}\\0no-color`:a,d=Lma.get(c);'
        'if(d)return d;d={};Lma.set(c,d);return d}}\n'
        'var turns=fr({reducerPath:"turnsApi",baseQuery:er(),keepUnusedDataFor:600});\n'
        'var quota=fr({reducerPath:"quotaApi",baseQuery:er(),keepUnusedDataFor:Infinity});\n'
    )

    def test_token_coalescing_windowing_and_store_lru_idempotent(self):
        out, ch1 = patch_main._inject_token_coalescing(self.SAMPLE)
        self.assertTrue(ch1)
        self.assertIn("__agTokenCoalesce", out)
        self.assertIn("_hd?500:66", out)

        out, ch2 = patch_main._optimize_pagination_and_scroll_anchor(out)
        self.assertTrue(ch2)
        self.assertIn("startIndex:-20", out)
        self.assertIn("contractionSafetyPx:900,outerRadiusPx:1500", out)

        out, ch3 = patch_main._inject_store_lru_caches(out)
        self.assertTrue(ch3)
        self.assertIn("__agStoreLru", out)
        self.assertIn("agy:memory-trim", out)
        self.assertIn("Lma.size>=256", out)
        self.assertIn("keepUnusedDataFor:45", out)
        self.assertIn("keepUnusedDataFor:Infinity", out)

        # Idempotency
        out2, c1 = patch_main._inject_token_coalescing(out)
        out2, c2 = patch_main._optimize_pagination_and_scroll_anchor(out2)
        out2, c3 = patch_main._inject_store_lru_caches(out2)
        self.assertFalse(c1 or c2 or c3)
        self.assertEqual(out, out2)


class ErrorBoundaryUiPatchTest(unittest.TestCase):
    SAMPLE = (
        'function vva({error:a}){var [b,c]=I.useState(!1);return I.createElement("div",{style:{padding:".5rem",maxWidth:"100%"}},'
        'I.createElement("div",{style:{display:"flex",alignItems:"center",gap:".5rem"}},'
        'I.createElement("strong",{style:{fontSize:"1rem"}},"Something went wrong!"),'
        'I.createElement("button",{style:{appearance:"none",fontSize:".6em",border:"1px solid currentColor",padding:".1rem .2rem",fontWeight:"bold",borderRadius:".25rem"},onClick:()=>c(d=>!d)},b?"Hide Error":"Show Error")),'
        'I.createElement("div",\n{style:{height:".25rem"}}),'
        'b?I.createElement("div",null,I.createElement("pre",{style:{fontSize:".7em",border:"1px solid red",borderRadius:".25rem",padding:".3rem",color:"red",overflow:"auto"}},'
        'a.message?I.createElement("code",null,a.message):null)):null)}'
    )

    def test_patches_error_boundary_with_safe_area_stack_and_logging(self):
        out, changed = patch_main._patch_error_boundary_ui(self.SAMPLE)
        self.assertTrue(changed)
        self.assertIn('data-agy-error-boundary":"1"', out)
        self.assertIn("--agy-safe-top", out)
        self.assertIn("I.useState(!0)", out)
        self.assertIn("a.stack||a.message", out)
        self.assertIn('console.error("[ErrorBoundary] "+_agTxt)', out)
        self.assertIn("window.__agLastUiError=_agTxt", out)
        self.assertIn('"Copy"', out)
        self.assertIn('"Reload"', out)

        out2, changed2 = patch_main._patch_error_boundary_ui(out)
        self.assertFalse(changed2)
        self.assertEqual(out, out2)

    def test_ambiguous_or_missing_leaves_untouched(self):
        plain = 'function f(){return "Something went wrong!";}'
        out, changed = patch_main._patch_error_boundary_ui(plain)
        self.assertFalse(changed)
        self.assertEqual(out, plain)

        ambig = self.SAMPLE + "\n" + self.SAMPLE
        out2, changed2 = patch_main._patch_error_boundary_ui(ambig)
        self.assertFalse(changed2)
        self.assertEqual(out2, ambig)


if __name__ == "__main__":
    unittest.main(verbosity=2)
