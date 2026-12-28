#!/usr/bin/env python3
"""
web/patch_main.py - Dynamic, resilient patcher for web/generated/main.js.

Applies independent, idempotent mobile patches:
1. Appearance -> Desktop Mode toggle.
2. Settings -> Accounts & Saved Accounts switcher (`window.__agAccountSwitcher`).
3. Relaxed chat composer text/code file attachments (`10MB` limit + extra extensions).
4. Disable desktop `sandboxMode` for Default and Auto permission presets (Android uses Application Sandbox; Linux namespace/seccomp re-exec fails with EINVAL).

If minified signatures shift in a future upstream release, unmatched hooks warn
and leave the rest untouched so builds never break (`mobile_bridge.js` provides
fallback Quick Controls).
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile

IDENT_RE = r"[A-Za-z0-9_$]+"


def _find_in_windows(text, anchor, regex, before, after):
    matches = []
    seen = set()
    pos = 0
    alen = len(anchor)
    tlen = len(text)
    while True:
        idx = text.find(anchor, pos)
        if idx == -1:
            break
        ws = max(0, idx - before)
        we = min(tlen, idx + alen + after)
        for m in regex.finditer(text, ws, we):
            key = (m.start(), m.end())
            if key not in seen:
                seen.add(key)
                matches.append(m)
        pos = idx + alen
    return matches


def _identifier_declared(content, ident):
    """Verify a minified component identifier is declared in the bundle."""
    if not ident or not re.fullmatch(IDENT_RE, ident):
        return False
    pattern = re.compile(
        r"(?:^|[;,{\s])(?:var|let|const|function|class)\s+" + re.escape(ident) + r"(?=\s*[=(;,{])"
    )
    return pattern.search(content) is not None


def _detect_setting_components(content, react_id):
    """Dynamically locate the setting row and switch components around rightElement:."""
    escaped_react = re.escape(react_id)
    combo_re = re.compile(
        escaped_react
        + r"\.createElement\(("
        + IDENT_RE
        + r"),\{label:[^}]*rightElement:"
        + escaped_react
        + r"\.createElement\(("
        + IDENT_RE
        + r"),\{checked:",
        re.DOTALL,
    )

    for match in re.finditer(r"rightElement:", content):
        idx = match.start()
        window = content[max(0, idx - 240) : min(len(content), idx + 180)]
        found = combo_re.search(window)
        if found:
            item_comp = found.group(1)
            switch_comp = found.group(2)
            if _identifier_declared(content, item_comp) and _identifier_declared(content, switch_comp):
                return item_comp, switch_comp
    return None, None


def _verify_js_syntax(js_path):
    """Optionally verify patched JS syntax using `node --check` when node is available."""
    node_bin = shutil.which("node")
    if not node_bin:
        return True, "node not found; skipped syntax verification"
    try:
        proc = subprocess.run(
            [node_bin, "--check", js_path],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=30,
        )
    except Exception as exc:
        return False, f"node --check invocation error: {exc}"
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()
        return False, f"node --check failed: {err}"
    return True, "node --check ok"


def _inject_desktop_mode(content):
    """Inject Desktop Mode toggle into Appearance settings, returning (content, changed)."""
    if "Desktop Mode" in content or "ag_desktop_mode" in content:
        print("[web-patch] Desktop Mode toggle already present in main.js")
        return content, False

    theme_idx = content.find('{label:"Theme"')
    theme_match = None
    react_id = None
    if theme_idx != -1:
        window_start = max(0, theme_idx - 100)
        window_end = min(len(content), theme_idx + 500)
        window_text = content[window_start:window_end]
        theme_pattern = re.compile(
            r"(" + IDENT_RE + r")\.createElement\((" + IDENT_RE + r'),\{label:"Theme",.*?onSelect:' + IDENT_RE + r"\}\)",
            re.DOTALL,
        )
        theme_match = theme_pattern.search(window_text)
        if theme_match:
            react_id = theme_match.group(1)

    if not theme_match:
        theme_m_v241 = re.search(IDENT_RE + r"\.THEME_MODE\)&&", content)
        if theme_m_v241:
            theme_idx = theme_m_v241.start()
            window_start = max(0, theme_idx - 100)
            window_end = min(len(content), theme_idx + 500)
            window_text = content[window_start:window_end]
            theme_pattern_v241 = re.compile(
                r"(" + IDENT_RE + r')\.createElement\("div",\{ref:' + IDENT_RE + r"\},\1\.createElement\((" + IDENT_RE + r"),\s*\{label:" + IDENT_RE + r",.*?resolveOptionToIconName:" + IDENT_RE + r",onSelect:" + IDENT_RE + r"\}\)\)",
                re.DOTALL,
            )
            theme_match = theme_pattern_v241.search(window_text)
            if theme_match:
                react_id = theme_match.group(1)

    hook_anchor = None
    if react_id and theme_idx != -1:
        app_window_start = max(0, theme_idx - 1600)
        app_window = content[app_window_start:theme_idx]
        ret_pattern = re.compile(
            r"(;return\s+" + re.escape(react_id) + r'\.createElement\([^;]{0,200}(?:\{title:"Appearance"[,}]|\{title:' + IDENT_RE + r',id:"theme"[,}]))'
        )
        ret_match = ret_pattern.search(app_window)
        if ret_match:
            hook_anchor = ret_match.group(1)

    if not hook_anchor:
        hook_pattern = re.compile(
            r"(var\s+"
            + IDENT_RE
            + r"="
            + IDENT_RE
            + r"!==3,\s*"
            + IDENT_RE
            + r"="
            + IDENT_RE
            + r"!==2,\s*"
            + IDENT_RE
            + r"="
            + IDENT_RE
            + r"=>\s*"
            + IDENT_RE
            + r"=>\{.*?\};)"
        )
        hook_match = hook_pattern.search(content)
        if hook_match:
            hook_anchor = hook_match.group(1)

    item_comp, switch_comp = (
        _detect_setting_components(content, react_id) if react_id else (None, None)
    )

    if not hook_anchor or not theme_match or not react_id or not item_comp or not switch_comp:
        print(
            "[web-patch] WARNING: upstream main.js signatures not matched for Desktop Mode "
            f"(hook={bool(hook_anchor)}, theme={bool(theme_match)}, "
            f"item={item_comp}, switch={switch_comp}); skipping Desktop Mode patch.",
            file=sys.stderr,
        )
        return content, False

    hook_code = (
        f"var [isDesktop,setIsDesktop]=(0,{react_id}.useState)(()=>{{"
        "try{if(window.Android&&typeof window.Android.isDesktopMode==='function')return window.Android.isDesktopMode();"
        "var s=localStorage.getItem('ag_desktop_mode');return s===null?!1:s==='true'}catch(_){return !1}});"
        f"var onDesktopToggle=(0,{react_id}.useCallback)(v=>{{"
        "setIsDesktop(v);try{localStorage.setItem('ag_desktop_mode',String(v));"
        "if(window.Android&&typeof window.Android.setDesktopMode==='function')window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)}catch(_){}},[]);"
        f"var [textZoom,setTextZoom]=(0,{react_id}.useState)(()=>{{"
        "try{if(window.Android&&typeof window.Android.getTextZoom==='function')return window.Android.getTextZoom();"
        "var s=localStorage.getItem('ag_text_zoom');return s===null?100:Number(s)||100}catch(_){return 100}});"
        f"var onTextZoomChange=(0,{react_id}.useCallback)(e=>{{"
        "var v=Number(e&&e.target?e.target.value:e)||100;setTextZoom(v);try{localStorage.setItem('ag_text_zoom',String(v));"
        "if(window.Android&&typeof window.Android.setTextZoom==='function')window.Android.setTextZoom(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)}catch(_){}},[]);"
    )
    if hook_anchor.startswith(";return"):
        injected_hook = ";" + hook_code + hook_anchor[1:]
    else:
        injected_hook = hook_code + hook_anchor

    orig_theme = theme_match.group(0)
    injected_theme = (
        orig_theme
        + f',{react_id}.createElement({item_comp},{{label:"Desktop Mode",description:"Use desktop viewport and user agent for the workspace",'
        + f"rightElement:{react_id}.createElement({switch_comp},{{checked:isDesktop,onCheckedChange:onDesktopToggle}})}})"
        + f',{react_id}.createElement({item_comp},{{label:"Interface Scale",description:"Adjust text and UI zoom level ("+textZoom+"%)",'
        + f'rightElement:{react_id}.createElement("div",{{style:{{display:"flex",alignItems:"center",gap:"8px"}}}},'
        + f'{react_id}.createElement("input",{{type:"range",min:50,max:200,step:5,value:textZoom,onChange:onTextZoomChange,style:{{width:"110px",accentColor:"var(--primary, #3b82f6)"}}}}),'
        + f'{react_id}.createElement("span",{{style:{{minWidth:"38px",textAlign:"right",fontSize:"12px",opacity:0.8}}}},textZoom+"%"))}})'
    )

    patched = content.replace(hook_anchor, injected_hook, 1)
    patched = patched.replace(orig_theme, injected_theme, 1)
    print(f"[web-patch] Patched Desktop Mode toggle (react={react_id}, item={item_comp}, switch={switch_comp})")
    return patched, True


def _inject_m3_expressive(content):
    """Inject Material 3 Expressive toggle into Appearance settings, returning (content, changed)."""
    if "Material 3 Expressive" in content or "ag_m3_expressive" in content:
        print("[web-patch] Material 3 Expressive toggle already present in main.js")
        return content, False

    theme_idx = content.find('{label:"Theme"')
    theme_match = None
    react_id = None
    if theme_idx != -1:
        window_start = max(0, theme_idx - 100)
        window_end = min(len(content), theme_idx + 500)
        window_text = content[window_start:window_end]
        theme_pattern = re.compile(
            r"(" + IDENT_RE + r")\.createElement\((" + IDENT_RE + r'),\{label:"Theme",.*?onSelect:' + IDENT_RE + r"\}\)",
            re.DOTALL,
        )
        theme_match = theme_pattern.search(window_text)
        if theme_match:
            react_id = theme_match.group(1)

    if not theme_match:
        theme_m_v241 = re.search(IDENT_RE + r"\.THEME_MODE\)&&", content)
        if theme_m_v241:
            theme_idx = theme_m_v241.start()
            window_start = max(0, theme_idx - 100)
            window_end = min(len(content), theme_idx + 500)
            window_text = content[window_start:window_end]
            theme_pattern_v241 = re.compile(
                r"(" + IDENT_RE + r')\.createElement\("div",\{ref:' + IDENT_RE + r"\},\1\.createElement\((" + IDENT_RE + r"),\s*\{label:" + IDENT_RE + r",.*?resolveOptionToIconName:" + IDENT_RE + r",onSelect:" + IDENT_RE + r"\}\)\)",
                re.DOTALL,
            )
            theme_match = theme_pattern_v241.search(window_text)
            if theme_match:
                react_id = theme_match.group(1)

    hook_anchor = None
    if react_id and theme_idx != -1:
        app_window_start = max(0, theme_idx - 1600)
        app_window = content[app_window_start:theme_idx]
        ret_pattern = re.compile(
            r"(;return\s+" + re.escape(react_id) + r'\.createElement\([^;]{0,200}(?:\{title:"Appearance"[,}]|\{title:' + IDENT_RE + r',id:"theme"[,}]))'
        )
        ret_match = ret_pattern.search(app_window)
        if ret_match:
            hook_anchor = ret_match.group(1)

    item_comp, switch_comp = (
        _detect_setting_components(content, react_id) if react_id else (None, None)
    )

    if not hook_anchor or not theme_match or not react_id or not item_comp or not switch_comp:
        print(
            "[web-patch] WARNING: upstream main.js signatures not matched for Material 3 Expressive "
            f"(hook={bool(hook_anchor)}, theme={bool(theme_match)}, "
            f"item={item_comp}, switch={switch_comp}); skipping M3 Expressive patch.",
            file=sys.stderr,
        )
        return content, False

    hook_code = (
        f"var [isM3Expr,setIsM3Expr]=(0,{react_id}.useState)(()=>{{"
        "try{if(window.__agMobileBridge&&typeof window.__agMobileBridge.isM3Expressive==='function')return !!window.__agMobileBridge.isM3Expressive();"
        "if(typeof window.__agIsM3Expressive==='function')return !!window.__agIsM3Expressive();"
        "var s=localStorage.getItem('ag_m3_expressive');return s==='true'||s==='1'}catch(_){return !1}});"
        f"var onM3ExprToggle=(0,{react_id}.useCallback)(v=>{{"
        "var n=!!v;setIsM3Expr(n);try{localStorage.setItem('ag_m3_expressive',String(n));"
        "if(window.__agMobileBridge&&typeof window.__agMobileBridge.setM3Expressive==='function')window.__agMobileBridge.setM3Expressive(n);"
        "else{if(window.Android&&typeof window.Android.setM3Expressive==='function')window.Android.setM3Expressive(window.__AG_NATIVE_BRIDGE_TOKEN__||'',n);"
        "if(typeof window.__agSetM3Expressive==='function')window.__agSetM3Expressive(n)}}catch(_){}},[]);"
    )
    injected_hook = ";" + hook_code + hook_anchor[1:]
    orig_theme = theme_match.group(0)
    injected_theme = (
        orig_theme
        + f',{react_id}.createElement({item_comp},{{label:"Material 3 Expressive",description:"Tonal surfaces, expressive shapes, and tactile motion.",'
        + f"rightElement:{react_id}.createElement({switch_comp},{{checked:isM3Expr,onCheckedChange:onM3ExprToggle}})}})"
    )

    patched = content.replace(hook_anchor, injected_hook, 1)
    patched = patched.replace(orig_theme, injected_theme, 1)
    print(f"[web-patch] Patched Material 3 Expressive toggle (react={react_id}, item={item_comp}, switch={switch_comp})")
    return patched, True


def _inject_account_switcher(content):
    """Inject Persistent Account Vault & Switcher into Settings -> Accounts and Account."""
    if "__agAccountSwitcher" in content or "AgAccountsScreen" in content:
        print("[web-patch] Account Switcher already present in main.js")
        return content, False

    gob_idx = content.find("Manage your plan, credentials, and general preferences.")
    if gob_idx == -1:
        gob_idx = content.find('"g1-referral-invite-button"')
    if gob_idx == -1:
        print("[web-patch] WARNING: account switcher anchor not found; skipping.", file=sys.stderr)
        return content, False

    gob_win_start = max(0, gob_idx - 7500)
    gob_win = content[gob_win_start : min(len(content), gob_idx + 4500)]
    gob_m = re.search(
        rf"var\s+({IDENT_RE})=\(\{{isActive:{IDENT_RE}\}}=\{{\}}\)=>\{{var\s+({IDENT_RE})=(?:({IDENT_RE})\(\)\.core\.authService|({IDENT_RE})\(\)),.*?"
        rf"({IDENT_RE})=({IDENT_RE})\(({IDENT_RE})\),({IDENT_RE})=\6\(({IDENT_RE})\),.*?"
        rf"({IDENT_RE})=({IDENT_RE})\(\),.*?"
        rf"({IDENT_RE})=\10\.get\(\"isRemoteControl\"\)\?\?!1",
        gob_win,
        re.DOTALL,
    )
    if not gob_m:
        print("[web-patch] WARNING: account switcher header not matched; skipping.", file=sys.stderr)
        return content, False

    auth_svc_var = gob_m.group(2)
    sd_fn = gob_m.group(3)
    nd_fn = gob_m.group(4)
    auth_svc_expr = f"{sd_fn}().core.authService" if sd_fn else f"{nd_fn}()"
    user_status_var = gob_m.group(5)
    el_fn = gob_m.group(6)
    sb_sel = gob_m.group(7)
    xk_sel = gob_m.group(9)
    nj_fn = gob_m.group(11)
    ol_m = re.search(rf"({IDENT_RE})=({IDENT_RE})\(\),.*?{re.escape(gob_m.group(12))}={re.escape(nj_fn)}\.get\(\"isRemoteControl\"\)", gob_m.group(0), re.DOTALL)
    if ol_m and f"{ol_m.group(1)}.useCloseSettings()" in gob_m.group(0):
        close_call = f"{ol_m.group(2)}().useCloseSettings()"
    else:
        mo_m = re.search(rf",\s*{IDENT_RE}=({IDENT_RE})\(\)", gob_win[gob_m.end() : gob_m.end() + 260])
        if not mo_m:
            print("[web-patch] WARNING: account switcher closeSettings hook not matched; skipping.", file=sys.stderr)
            return content, False
        close_call = f"{mo_m.group(1)}()"

    lu_m = re.search(
        rf'({IDENT_RE})\.createElement\(({IDENT_RE}),\{{title:(?:"Account"|{IDENT_RE}),(?:titleAction:.*?,)?description:(?:"Manage your plan, credentials, and general preferences\."|{IDENT_RE})\}},.*?'
        rf'\1\.createElement\(({IDENT_RE}),\{{title:(?:"Account"|{IDENT_RE})\}},.*?'
        rf'\1\.createElement\(({IDENT_RE}),null,{IDENT_RE}&&(?:\1\.createElement\("div",\{{id:"account-plan",[^}}]*\}},)?\1\.createElement\(({IDENT_RE}),',
        gob_win,
        re.DOTALL,
    )
    if not lu_m:
        print("[web-patch] WARNING: account switcher Settings containers not matched; skipping.", file=sys.stderr)
        return content, False
    react_id, lu_comp, pu_comp, nu_comp, ou_comp = (
        lu_m.group(1), lu_m.group(2), lu_m.group(3), lu_m.group(4), lu_m.group(5)
    )

    bi_m = re.search(
        rf'{re.escape(react_id)}\.createElement\(({IDENT_RE}),\s*\{{variant:"secondary",size:"sm","data-testid":"g1-referral-invite-button"',
        gob_win,
        re.DOTALL,
    )
    nav_idx = content.find('"settings-nav-item-Account"')
    dgb_m = (
        re.search(rf"{re.escape(react_id)}\.createElement\(({IDENT_RE}),\s*\{{src:", content[nav_idx : min(len(content), nav_idx + 900)])
        if nav_idx != -1 else None
    )
    ew_idx = content.find('name:"arrow_back"')
    ew_m = (
        re.search(rf'{re.escape(react_id)}\.createElement\(({IDENT_RE}),\{{name:"arrow_back"', content[max(0, ew_idx - 80) : ew_idx + 40])
        if ew_idx != -1 else None
    )
    ee_idx = content.find('"confirm-delete-all-user-data"')
    ee_m = (
        re.search(rf"{re.escape(react_id)}\.createElement\(({IDENT_RE}),\{{size:16\}}", content[ee_idx : min(len(content), ee_idx + 300)])
        if ee_idx != -1 else None
    )
    kb_idx = content.find("[UserStatusSync] Failed to fetch user status:")
    kb_m = (
        re.search(
            rf"function\s+({IDENT_RE})\(\)\{{var\s+{IDENT_RE}=(?:({IDENT_RE})\(\)|\(0,{re.escape(react_id)}\.useContext\)\(({IDENT_RE})\)\?\.store),{IDENT_RE}=\(0,{re.escape(react_id)}\.useContext\)",
            content[kb_idx : min(len(content), kb_idx + 1200)],
            re.DOTALL,
        )
        if kb_idx != -1 else None
    )
    ib_m = (
        re.search(
            rf"((?:async\s+)?function\s+{IDENT_RE}\(\{{agentService:{IDENT_RE},store:({IDENT_RE}),.*?"
            rf"\{{userStatus:({IDENT_RE})\}}=[^;]+;if\(!(?:\({IDENT_RE}\(\)\|\|.+?\)|{IDENT_RE}\(\))\)\{{if\(\3\)\{{)",
            content[max(0, kb_idx - 2200) : kb_idx],
            re.DOTALL,
        )
        if kb_idx != -1 else None
    )
    wmb_idx = content.find('[{screen:"General"}')
    if wmb_idx == -1:
        wmb_idx = content.find('[{screen:"General",')
    xmb_m = (
        re.search(
            rf"(function\s+{IDENT_RE}\(({IDENT_RE}),({IDENT_RE})\)\{{return\s+{IDENT_RE}\.map\(({IDENT_RE})=>\4\.screen\)\.filter\(\4=>)(\(!{IDENT_RE}\.includes\(\4\)\|\|\3\.includes\(\4\)\)&&\2\(\4\)\)\}})",
            content[wmb_idx : min(len(content), wmb_idx + 1800)],
            re.DOTALL,
        )
        if wmb_idx != -1 else None
    )
    oxb_matches = _find_in_windows(
        content,
        'case "Account":return',
        re.compile(
            rf'(function\s+{IDENT_RE}\({IDENT_RE},{IDENT_RE}=!0\)\{{.*?switch\({IDENT_RE}\)\{{)(case\s+"Account":)',
            re.DOTALL,
        ),
        220,
        60,
    )
    oxb_m = oxb_matches[0] if oxb_matches else None
    gob_tail_m = re.search(
        rf'((?:"Sign In"|{IDENT_RE}\.showLoginFlow\(\)\}}\}},{IDENT_RE})\)\}}\)\)\)\)),({IDENT_RE}&&{IDENT_RE}&&{re.escape(react_id)}\.createElement\({IDENT_RE},\{{deleteAllUserData:{IDENT_RE}\}}\))',
        content[gob_idx : min(len(content), gob_idx + 5200)],
        re.DOTALL,
    )

    missing = [
        k for k, v in (
            ("BI", bi_m), ("Dgb", dgb_m), ("Ew", ew_m), ("eE", ee_m),
            ("K_b", kb_m), ("I_b", ib_m), ("xMb", xmb_m), ("oXb", oxb_m), ("gob_tail", gob_tail_m)
        ) if v is None
    ]
    if missing:
        print(f"[web-patch] WARNING: account switcher anchors missing ({', '.join(missing)}); skipping.", file=sys.stderr)
        return content, False

    bi_comp, dgb_comp, ew_comp, ee_comp = bi_m.group(1), dgb_m.group(1), ew_m.group(1), ee_m.group(1)
    kb_fn = kb_m.group(1)
    store_expr = f"{kb_m.group(2)}()" if kb_m.group(2) else f"(0,{react_id}.useContext)({kb_m.group(3)})?.store"
    ib_prefix, ib_store, ib_status = ib_m.group(1), ib_m.group(2), ib_m.group(3)
    xmb_c = xmb_m.group(4)

    patched = content
    ib_hook = (
        f"try{{window.__agAccountSwitcher&&{ib_status}.email&&"
        f"window.__agAccountSwitcher.syncProfile({ib_status},{xk_sel}({ib_store}.getState())?.context)}}catch(_){{}}"
    )
    patched = patched.replace(ib_prefix, ib_prefix + ib_hook, 1)

    # Re-locate GOb header after earlier replacement shifted offsets minimally
    gob_idx2 = patched.find("Manage your plan, credentials, and general preferences.")
    if gob_idx2 == -1:
        gob_idx2 = patched.find('"g1-referral-invite-button"')
    gob_win2_start = max(0, gob_idx2 - 7500)
    gob_win2 = patched[gob_win2_start : min(len(patched), gob_idx2 + 4500)]
    gob_m2 = re.search(re.escape(gob_m.group(0)), gob_win2)
    if not gob_m2:
        print("[web-patch] WARNING: account switcher GOb re-match failed; skipping.", file=sys.stderr)
        return content, False
    gob_abs_start = gob_win2_start + gob_m2.start()
    gob_header_str = gob_m2.group(0)
    gob_anchor_prefix = f"var {auth_svc_var}={auth_svc_expr}"
    gob_hooks = (
        f"var _agStore={store_expr},_agRefreshStatus={kb_fn}(),"
        f"_agAuthState={el_fn}({xk_sel}),_agRc={nj_fn}().get(\"isRemoteControl\")??!1,"
        f"_agCloseSettings={close_call};"
    )
    patched = (
        patched[:gob_abs_start]
        + gob_header_str.replace(gob_anchor_prefix, gob_hooks + gob_anchor_prefix, 1)
        + patched[gob_abs_start + len(gob_header_str) :]
    )

    section_call = (
        f"(window.__agAccountSwitcher?window.__agAccountSwitcher.renderSection({{"
        f"React:{react_id},LU:{lu_comp},PU:{pu_comp},NU:{nu_comp},OU:{ou_comp},"
        f"BI:{bi_comp},Dgb:{dgb_comp},Ew:{ew_comp},eE:{ee_comp},"
        f"userStatus:{user_status_var},authState:_agAuthState,authService:{auth_svc_var},"
        f"refreshUserStatus:_agRefreshStatus,getStoreState:()=>_agStore?.getState(),"
        f"closeSettings:_agCloseSettings,isRemoteControl:_agRc}}):null)"
    )
    patched = patched.replace(
        gob_tail_m.group(0),
        f"{gob_tail_m.group(1)},{section_call},{gob_tail_m.group(2)}",
        1,
    )

    if '[{screen:"General"},' in patched:
        patched = patched.replace('[{screen:"General"},', '[{screen:"General"},{screen:"Accounts",label:"Accounts"},', 1)
    else:
        patched = patched.replace('[{screen:"General",section:"preferences"},', '[{screen:"General",section:"preferences"},{screen:"Accounts",label:"Accounts",section:"preferences"},', 1)
    patched = patched.replace(xmb_m.group(0), f'{xmb_m.group(1)}{xmb_c}==="Accounts"||{xmb_m.group(5)}', 1)

    ag_screen_comp = (
        f"function AgAccountsScreen(){{"
        f"var _u={el_fn}({sb_sel}),_au={el_fn}({xk_sel}),_as={auth_svc_expr},"
        f"_rf={kb_fn}(),_st={store_expr},_cs={close_call},"
        f"_rc={nj_fn}().get(\"isRemoteControl\")??!1;"
        f"return window.__agAccountSwitcher?window.__agAccountSwitcher.renderScreen({{"
        f"React:{react_id},LU:{lu_comp},PU:{pu_comp},NU:{nu_comp},OU:{ou_comp},"
        f"BI:{bi_comp},Dgb:{dgb_comp},Ew:{ew_comp},eE:{ee_comp},"
        f"userStatus:_u,authState:_au,authService:_as,"
        f"refreshUserStatus:_rf,getStoreState:()=>_st?.getState(),"
        f"closeSettings:_cs,isRemoteControl:_rc}}):null}}"
    )
    patched = patched.replace(
        oxb_m.group(0),
        f'{ag_screen_comp}{oxb_m.group(1)}case "Accounts":return {react_id}.createElement(AgAccountsScreen,null);{oxb_m.group(2)}',
        1,
    )

    print(f"[web-patch] Patched Account Switcher into Settings (react={react_id})")
    return patched, True


def _inject_any_file_attachments(content):
    """Expand composer accepted text/code extensions, raise text limit to 10MB, and relax MIME guard."""
    patched = content
    changed = False

    ext_anchor = 'dart:"text/plain",scala:"text/plain",gradle:"text/plain"}'
    ext_idx = patched.find(ext_anchor)
    if ext_idx != -1 and ('smali:"text/plain"' not in patched or 'md:"text/markdown"' not in patched):
        obj_window = patched[max(0, ext_idx - 700) : ext_idx]
        md_prefix = "" if 'md:"text/markdown"' in obj_window else 'md:"text/markdown",markdown:"text/markdown",'
        extra_exts = (
            'dart:"text/plain",scala:"text/plain",gradle:"text/plain",'
            + md_prefix
            + 'log:"text/plain",ini:"text/plain",cfg:"text/plain",conf:"text/plain",'
            'properties:"text/plain",env:"text/plain",diff:"text/plain",patch:"text/plain",'
            'mk:"text/plain",cmake:"text/plain",groovy:"text/plain",smali:"text/plain",'
            'pro:"text/plain",mdx:"text/plain",rst:"text/plain",tex:"text/plain",'
            'fish:"text/plain",nix:"text/plain",zig:"text/plain",tf:"text/plain",'
            'hcl:"text/plain",sol:"text/plain",bat:"text/plain",cmd:"text/plain",'
            'tsv:"text/csv",lock:"text/plain",plist:"text/plain",svg:"image/svg+xml"}'
        )
        patched = patched[:ext_idx] + extra_exts + patched[ext_idx + len(ext_anchor) :]
        changed = True

    if 'Text file size exceeds 10MB limit' not in patched:
        limit_re = re.compile(
            rf'({IDENT_RE})\.size>1048576\)({IDENT_RE})\?\.\("Text file size exceeds 1MB limit"\),'
            rf'({IDENT_RE})\(({IDENT_RE})\.VALIDATION_CHECK_FAILED,Error\("Text file size exceeds 1MB limit"\)\)'
        )
        limit_matches = _find_in_windows(patched, 'Text file size exceeds 1MB limit', limit_re, 120, 260)
        if limit_matches:
            m = limit_matches[0]
            repl = m.expand(
                r'\1.size>10485760)\2?.("Text file size exceeds 10MB limit"),'
                r'\3(\4.VALIDATION_CHECK_FAILED,Error("Text file size exceeds 10MB limit"))'
            )
            patched = patched[: m.start()] + repl + patched[m.end() :]
            changed = True

    if '==="application/octet-stream"' not in patched:
        mime_re = re.compile(
            rf'if\(!({IDENT_RE})\|\|\1\.get\(({IDENT_RE})\)===!0\)return!1;({IDENT_RE})=({IDENT_RE})\(\3\.name\);'
        )
        mime_matches = _find_in_windows(patched, ')===!0)return!1;', mime_re, 120, 120)
        if mime_matches:
            m = mime_matches[0]
            repl = m.expand(
                r'if(!\1||\1.get(\2)===!0||\2==="text/plain"||\2.startsWith("text/")||\2==="application/json"||\2==="application/octet-stream")return!1;\3=\4(\3.name);'
            )
            patched = patched[: m.start()] + repl + patched[m.end() :]
            changed = True

    if changed:
        print("[web-patch] Patched composer any-file attachments (extra exts, 10MB text limit, text MIME pass-through)")
    elif 'Text file size exceeds 10MB limit' in patched and 'smali:"text/plain"' in patched and '==="application/octet-stream"' in patched:
        print("[web-patch] Any-file attachments already present in main.js")
    else:
        print("[web-patch] WARNING: composer any-file anchors not matched; skipping.", file=sys.stderr)
    return patched, changed


_SANDBOX_AUTO_ON_RE = re.compile(r'case "auto":return\{sandboxMode:!0')
_SANDBOX_AUTO_OFF_RE = re.compile(r'case "auto":return\{sandboxMode:!1')
_SANDBOX_DEFAULT_ON_RE = re.compile(r'default:return(?:[^{;]{0,60}\?)?\{sandboxMode:!0')
_SANDBOX_DEFAULT_OFF_RE = re.compile(r'default:return(?:[^{;]{0,60}\?)?\{sandboxMode:!1')


def _disable_desktop_sandbox(content):
    """Flip Default/Auto presets to sandboxMode:false, returning (content, changed)."""
    checks = []
    already_disabled = 0
    for on_re, off_re, name in (
        (_SANDBOX_AUTO_ON_RE, _SANDBOX_AUTO_OFF_RE, '"auto" preset'),
        (_SANDBOX_DEFAULT_ON_RE, _SANDBOX_DEFAULT_OFF_RE, 'default preset'),
    ):
        on_matches = list(on_re.finditer(content))
        off_matches = list(off_re.finditer(content))
        on_count = len(on_matches)
        off_count = len(off_matches)
        if on_count == 1 and off_count == 0:
            checks.append((on_matches[0].group(0), name))
        elif on_count == 0 and off_count >= 1:
            already_disabled += 1
        else:
            print(
                f"[web-patch] WARNING: sandbox pattern ambiguous/missing for {name} "
                f"(on={on_count}, off={off_count}); skipping sandbox patch.",
                file=sys.stderr,
            )
            return content, False

    if not checks:
        if already_disabled == 2:
            print("[web-patch] Desktop sandboxMode already disabled for Default/Auto presets")
        return content, False

    patched = content
    for matched_str, name in checks:
        patched = patched.replace(matched_str, matched_str.replace("sandboxMode:!0", "sandboxMode:!1", 1), 1)
        print(f"[web-patch] Disabled desktop sandboxMode for {name}")
    return patched, True


_TERM_SWIPE_SEL = (
    "[data-base-ui-swipe-ignore],[data-swipe-ignore],"
    ".xterm,[data-testid=\\\"terminal-surface\\\"],[data-testid=\\\"terminal-view\\\"],"
    ".terminal,.xterm-scrollable-element"
)


def _inject_terminal_swipe_ignore(content):
    """Ensure swipe-dismiss gestures ignore xterm/terminal containers."""
    if 'data-terminal-touch-scroll' in content:
        print("[web-patch] Terminal swipe-ignore already present in main.js")
        return content, False

    patched = content
    changed = False

    fn_re = re.compile(
        rf'function\s+({IDENT_RE})\(({IDENT_RE})\)\{{return!!\2\?\.closest\("\[data-base-ui-swipe-ignore\]"\)\}}'
    )
    fn_matches = _find_in_windows(patched, 'closest("[data-base-ui-swipe-ignore]")', fn_re, 120, 40)
    if fn_matches:
        m_fn = fn_matches[0]
        repl = f'function {m_fn.group(1)}({m_fn.group(2)}){{return!!{m_fn.group(2)}?.closest("{_TERM_SWIPE_SEL}")}}'
        patched = patched[: m_fn.start()] + repl + patched[m_fn.end() :]
        changed = True

    chk_re = re.compile(
        rf"(!({IDENT_RE})\|\|!\2\.closest\('button,a,input,textarea,\[role=\"button\"\],\[data-base-ui-swipe-ignore\],\[data-swipe-ignore\]'\))"
    )
    chk_matches = _find_in_windows(
        patched,
        "closest('button,a,input,textarea,[role=\"button\"],[data-base-ui-swipe-ignore],[data-swipe-ignore]')",
        chk_re,
        80,
        20,
    )
    if chk_matches:
        m_chk = chk_matches[0]
        v = m_chk.group(2)
        repl = (
            f"!{v}||!{v}.closest('button,a,input,textarea,[role=\"button\"],[data-base-ui-swipe-ignore],[data-swipe-ignore],"
            ".xterm,[data-testid=\"terminal-surface\"],[data-testid=\"terminal-view\"],.terminal,.xterm-scrollable-element')"
        )
        patched = patched[: m_chk.start()] + repl + patched[m_chk.end() :]
        changed = True

    surf_re = re.compile(
        rf'({IDENT_RE}\.createElement\("div",\{{?"data-testid":"terminal-surface",)(\s*className:"w-full h-full relative overflow-hidden")'
    )
    surf_matches = _find_in_windows(patched, '"data-testid":"terminal-surface"', surf_re, 80, 120)
    if surf_matches:
        m_surf = surf_matches[0]
        repl = (
            f'{m_surf.group(1)}"data-base-ui-swipe-ignore":"","data-swipe-ignore":"","data-terminal-touch-scroll":"1",{m_surf.group(2)}'
        )
        patched = patched[: m_surf.start()] + repl + patched[m_surf.end() :]
        changed = True

    if changed:
        print("[web-patch] Patched terminal swipe-ignore hooks in main.js")
    else:
        print("[web-patch] WARNING: terminal swipe-ignore anchors not matched; skipping.", file=sys.stderr)
    return patched, changed


def _inject_swipe_dom_perf(content):
    """Rewrite drag/swipe move handler to mutate DOM transform directly instead of React setState per frame."""
    if "data-ag-dom-swipe" in content:
        print("[web-patch] Direct-DOM swipe perf already present in main.js")
        return content, False

    anchor = "ignoreScrollableTarget:"
    idx = content.find(anchor)
    if idx == -1:
        print("[web-patch] WARNING: swipe hook anchor not found; skipping direct-DOM swipe perf.", file=sys.stderr)
        return content, False

    win_start = max(0, idx - 3800)
    win_end = min(len(content), idx + 9000)
    win = content[win_start:win_end]

    # Locate drag ref `q` (`elementRef:q`), setPosition `ea`, trackDrag `E`, swiping setter `$a`, position coords `ob,Ya`
    props_m = re.search(
        rf"var\s+\{{enabled:{IDENT_RE},directions:{IDENT_RE},elementRef:({IDENT_RE}),movementCssVars:{IDENT_RE},.*?"
        rf"trackDrag:({IDENT_RE})=!0\}}=({IDENT_RE}),",
        win,
        re.DOTALL,
    )
    swiping_m = re.search(
        rf"({IDENT_RE})=({IDENT_RE})\(({IDENT_RE})=>\{{({IDENT_RE})\.current!==\3&&\(\4\.current=\3,({IDENT_RE})\(\3\),({IDENT_RE})\?\.\(\3\)\)\}}\)",
        win,
    )
    move_m = re.search(
        rf"({IDENT_RE})\.current=\s*\{{x:({IDENT_RE}),y:({IDENT_RE})\}};({IDENT_RE})&&({IDENT_RE})\(\{{x:\2,y:\3\}}\);",
        win,
    )
    reset_m = re.search(
        rf"({IDENT_RE})=({IDENT_RE})\.useCallback\(\(\)=>\{{({IDENT_RE})\(void 0\);({IDENT_RE})\(!1\);",
        win,
    )
    if not (props_m and swiping_m and move_m and reset_m):
        print("[web-patch] WARNING: swipe hook sub-patterns not matched; skipping direct-DOM swipe perf.", file=sys.stderr)
        return content, False

    el_ref = props_m.group(1)
    track_drag = props_m.group(2)
    swiping_cb = swiping_m.group(0)
    swiping_cb_new = (
        f"{swiping_m.group(1)}={swiping_m.group(2)}({swiping_m.group(3)}=>{{"
        f"if({swiping_m.group(4)}.current!=={swiping_m.group(3)}){{"
        f"{swiping_m.group(4)}.current={swiping_m.group(3)};{swiping_m.group(5)}({swiping_m.group(3)});"
        f"{swiping_m.group(6)}?.({swiping_m.group(3)});"
        f"var _el={el_ref}.current;if(_el){{_el.setAttribute('data-ag-dom-swipe','1');"
        f"if({swiping_m.group(3)})_el.setAttribute('data-swiping','');else{{_el.removeAttribute('data-swiping');_el.style.transform='';_el.style.transition='';}}}}"
        f"}}}})"
    )
    move_old = move_m.group(0)
    ox, oy = move_m.group(2), move_m.group(3)
    move_new = (
        f"{move_m.group(1)}.current={{x:{ox},y:{oy}}};"
        f"if({track_drag}){{var _el={el_ref}.current;"
        f"if(_el){{_el.style.transition='none';_el.style.transform='translate3d('+{ox}+'px,'+{oy}+'px,0)';}}"
        f"else {move_m.group(5)}({{x:{ox},y:{oy}}});}}"
    )
    reset_old = reset_m.group(0)
    reset_new = reset_old + f"try{{var _el={el_ref}.current;if(_el){{_el.style.transform='';_el.style.transition='';_el.removeAttribute('data-swiping');}}}}catch(_){{}}"

    patched_win = win.replace(swiping_cb, swiping_cb_new, 1).replace(move_old, move_new, 1).replace(reset_old, reset_new, 1)
    patched = content[:win_start] + patched_win + content[win_end:]
    print("[web-patch] Patched direct-DOM swipe transform optimization in main.js")
    return patched, True


def _force_plugin_auth_redirect_mode(content):
    """Force PLUGIN_AUTH_SIGN_IN_MODE_REDIRECT (1) so plugin OAuth avoids redirect_uri_mismatch."""
    already_re = re.compile(
        rf"function\s+({IDENT_RE})\(({IDENT_RE})\)\{{return 1\}}"
    )
    pattern = re.compile(
        rf"function\s+({IDENT_RE})\(({IDENT_RE})\)\{{"
        rf"\2=\2\?\.host;return\s+\2!==void 0&&\("
        rf"{IDENT_RE}\({IDENT_RE}\.Web,\2\)\|\|{IDENT_RE}\({IDENT_RE}\.Extension\.Cider,\2\)"
        rf"\)\?2:1\}}"
    )
    # Core 2.43.1+: preferredSignInMode is a runtime-gated feature object instead of a function.
    obj_pattern = re.compile(
        rf"var\s+({IDENT_RE})=\{{feature:1,applyAll:\[\{{runtimeGating:\{{host:\[{IDENT_RE}\.Extension\.VsCode\],customFlag:\"platform-web\"\}},feature:2\}}\],applyFirst:\[\{{runtimeGating:\{{host:\[{IDENT_RE}\.Web,{IDENT_RE}\.Extension\.Cider\]\}},feature:2\}}\]\}};"
    )
    obj_matches = _find_in_windows(content, ".Extension.Cider]},feature:2}]};", obj_pattern, 220, 60)
    if len(obj_matches) == 1:
        m = obj_matches[0]
        patched = content[: m.start()] + f"var {m.group(1)}={{feature:1}};" + content[m.end() :]
        print(f"[web-patch] Forced plugin OAuth redirect mode (obj={m.group(1)})")
        return patched, True

    matches = _find_in_windows(content, '.Extension.Cider,', pattern, 160, 60)
    if not matches:
        if _find_in_windows(content, '{return 1}', already_re, 60, 10) or _find_in_windows(
            content, "{feature:1};", re.compile(rf"var\s+{IDENT_RE}=\{{feature:1\}};"), 30, 10
        ):
            print("[web-patch] Plugin auth sign-in mode already forced to redirect (1)")
        else:
            print(
                "[web-patch] WARNING: plugin auth sign-in mode anchor not matched; skipping.",
                file=sys.stderr,
            )
        return content, False
    if len(matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 plugin auth mode match, got {len(matches)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    m = matches[0]
    patched = (
        content[: m.start()]
        + f"function {m.group(1)}({m.group(2)}){{return 1}}"
        + content[m.end() :]
    )
    print(f"[web-patch] Forced plugin OAuth redirect mode (fn={m.group(1)})")
    return patched, True


def _inject_external_models(content):
    """Inject External Models (DeepSeek / OpenAI API) panel into Settings -> Models."""
    if "__agExternalModels" in content:
        print("[web-patch] External Models panel already present in main.js")
        return content, False

    pattern = re.compile(
        rf'({IDENT_RE})\.createElement\(({IDENT_RE}),null\),((?:{IDENT_RE}\.createElement\([^;{{}}]*(?:\{{[^}}]*\}})?\),\s*)*)({IDENT_RE})\?\1\.createElement\(({IDENT_RE}),\{{(?:title:"Model Quota"|title:[^,}}]+,id:"models-quota"),[^}}]*\}},(?:{IDENT_RE}&&\1\.createElement\([^;]*?\),\s*)?\1\.createElement\(({IDENT_RE}),null,',
        re.DOTALL,
    )
    m = None
    m_offset = 0
    for anchor in ('title:"Model Quota"', 'id:"models-quota"'):
        pos = 0
        while True:
            idx = content.find(anchor, pos)
            if idx == -1:
                break
            win_start = max(0, idx - 320)
            win = content[win_start : min(len(content), idx + 320)]
            cand = pattern.search(win)
            if cand:
                m = cand
                m_offset = win_start
                break
            pos = idx + len(anchor)
        if m:
            break

    if not m:
        # Core 2.43.1+: models-quota moved to the Usage screen; inject into Models next to GUIDED_MODEL_SELECTION/orchestrator.
        m2_re = re.compile(
            rf'({IDENT_RE})\({IDENT_RE}\.GUIDED_MODEL_SELECTION\)&&({IDENT_RE})\.createElement\(({IDENT_RE}),\{{title:{IDENT_RE}\}},\2\.createElement\(({IDENT_RE}),null,\2\.createElement\("div",\{{id:{IDENT_RE}\.GUIDED_MODEL_SELECTION,[^}}]*\}},.*?\)\)\)\),\2\.createElement\(({IDENT_RE}),null\),'
        )
        idx = content.find("GUIDED_MODEL_SELECTION")
        m2 = None
        m2_offset = 0
        while idx != -1:
            ws = max(0, idx - 80)
            cand = m2_re.search(content[ws : min(len(content), idx + 500)])
            if cand:
                m2 = cand
                m2_offset = ws
                break
            idx = content.find("GUIDED_MODEL_SELECTION", idx + 22)
        if m2:
            react_id, section_comp, card_comp, orch_comp = (
                m2.group(2), m2.group(3), m2.group(4), m2.group(5)
            )
            old_tail = f"{react_id}.createElement({orch_comp},null),"
            new_tail = (
                f"{old_tail}"
                f"(globalThis.__agExternalModels?{react_id}.createElement(globalThis.__agExternalModels.Panel,"
                f"{{React:{react_id},Section:{section_comp},Card:{card_comp}}}):null),"
            )
            pos = m2_offset + m2.start() + m2.group(0).rfind(old_tail)
            patched = content[:pos] + new_tail + content[pos + len(old_tail) :]
            print(f"[web-patch] Injected External Models panel into Settings -> Models (react={react_id}, section={section_comp}, card={card_comp})")
            return patched, True
        print("[web-patch] WARNING: external models Settings -> Models anchor not matched; skipping.", file=sys.stderr)
        return content, False

    react_id, orch_comp, extra_elems, quota_cond, section_comp, card_comp = (
        m.group(1), m.group(2), m.group(3), m.group(4), m.group(5), m.group(6)
    )
    inject = (
        f"{react_id}.createElement({orch_comp},null),{extra_elems}"
        f"(globalThis.__agExternalModels?{react_id}.createElement(globalThis.__agExternalModels.Panel,"
        f"{{React:{react_id},Section:{section_comp},Card:{card_comp}}}):null),"
        f"{quota_cond}?{react_id}.createElement({section_comp},"
    )
    start = m_offset + m.start()
    tail_start = start + len(f"{react_id}.createElement({orch_comp},null),{extra_elems}{quota_cond}?{react_id}.createElement({section_comp},")
    patched = content[:start] + inject + content[tail_start:]
    print(f"[web-patch] Patched External Models panel into Settings -> Models (react={react_id})")
    return patched, True


def _keep_customizations_in_settings(content):
    """Keep Customizations visible in Settings nav and section map even when enable-plugins is true."""
    if "__agKeepCustomizations" in content:
        print("[web-patch] Keep Customizations in Settings already present in main.js")
        return content, False

    patched = content
    changed = False

    del_idx = patched.find('.delete("Customizations")')
    if del_idx != -1:
        win_start = max(0, del_idx - 240)
        win_end = min(len(patched), del_idx + 120)
        win = patched[win_start:win_end]
        k2b_re = re.compile(
            rf'(function\s+{IDENT_RE}\(\)\{{var\s+({IDENT_RE})={IDENT_RE}\(\)\.get\("plugins"\)\?\?!1;'
            rf'return\(0,{IDENT_RE}\.useMemo\)\(\(\)=>\{{if\(!\2\)return\s+({IDENT_RE});var\s+({IDENT_RE})=new Map\(\3\);)'
            rf'\4\.delete\("Customizations"\);'
            rf'(return\s+\4\}},\[\2\]\)\}})'
        )
        m_k2b = k2b_re.search(win)
        if m_k2b:
            repl = f'{m_k2b.group(1)}void "__agKeepCustomizations";{m_k2b.group(5)}'
            patched = (
                patched[: win_start + m_k2b.start()]
                + repl
                + patched[win_start + m_k2b.end() :]
            )
            changed = True

    flt_idx = patched.find('!=="Customizations"')
    if flt_idx != -1:
        win_start = max(0, flt_idx - 140)
        win_end = min(len(patched), flt_idx + 80)
        win = patched[win_start:win_end]
        lec_re = re.compile(
            rf'{IDENT_RE}\.get\("plugins"\)&&\(({IDENT_RE})=\1\.filter\(({IDENT_RE})=>\2!=="Customizations"\)\)'
        )
        m_lec = lec_re.search(win)
        if m_lec:
            patched = (
                patched[: win_start + m_lec.start()]
                + 'void "__agKeepCustomizations"'
                + patched[win_start + m_lec.end() :]
            )
            changed = True

    if changed:
        print("[web-patch] Patched Settings to keep Customizations always visible")
    else:
        print("[web-patch] WARNING: Settings Customizations anchors not matched; skipping.", file=sys.stderr)
    return patched, changed


def _accelerate_mendel_boot_refresh(content):
    """Retry empty GetMendelFlags responses rapidly and expose __agRefreshMendelFlags."""
    if "__agRefreshMendelFlags" in content:
        print("[web-patch] Mendel boot refresh acceleration already present in main.js")
        return content, False

    anchor_idx = content.find("flagOverrideSync.retry()")
    if anchor_idx == -1:
        print("[web-patch] WARNING: Mendel flagOverrideSync anchor not found; skipping.", file=sys.stderr)
        return content, False

    win_start = max(0, anchor_idx - 280)
    win_end = min(len(content), anchor_idx + 300)
    win = content[win_start:win_end]
    mendel_re = re.compile(
        rf'(?P<gna_head>async function\s+(?P<gna>{IDENT_RE})\((?P<arg>{IDENT_RE})\)\{{'
        rf'var\s+{IDENT_RE}={IDENT_RE},{IDENT_RE}={IDENT_RE};try\{{'
        rf'let\s+(?:(?P<seq>{IDENT_RE})=\+\+(?P=arg)\.fetchSeq,)?(?P<res>{IDENT_RE})={IDENT_RE}\(await\s+{IDENT_RE}\({IDENT_RE}\((?P=arg)\.lsClient\)\)\);'
        rf'if\((?:(?P=res)!==void 0|!\((?P=res)===void 0\|\|(?P=seq)<(?P=arg)\.appliedFetchSeq\))\)\{{(?:(?P=arg)\.appliedFetchSeq=(?P=seq);)?'
        rf'var\s+{IDENT_RE}=(?P=arg)\.loaded(?:,{IDENT_RE}=!\((?P=arg)\.isFlagsPending\?\.\(\)\?\?!1\))?;(?P=arg)\.loaded=(?:!0|{IDENT_RE});'
        rf'(?P=arg)\.flagOverrideSync\.retry\(\);[^}}]+\.setState\((?P=res)\))'
        rf'(?P<gna_tail>\}}\}}finally\{{{IDENT_RE}\(\)\}}\}})'
        rf'(?P<hna_head>function\s+{IDENT_RE}\((?P<harg>{IDENT_RE})\)\{{'
        rf'{IDENT_RE}\((?P=harg)\);(?P=harg)\.pollTimer=setInterval\(\(\)=>\{{(?P=gna)\((?P=harg)\)\}},3E5\)\}})'
    )
    m = mendel_re.search(win)
    if not m:
        print("[web-patch] WARNING: Mendel polling signature not matched; skipping.", file=sys.stderr)
        return content, False

    gna = m.group("gna")
    arg = m.group("arg")
    res = m.group("res")
    harg = m.group("harg")
    retry_js = (
        f";if(Object.keys({res}).length===0){{var _agR=({arg}._agMendelRetry||0)+1;"
        f"if(_agR<=8){{{arg}._agMendelRetry=_agR;clearTimeout({arg}._agMendelRetryTimer);"
        f"{arg}._agMendelRetryTimer=setTimeout(()=>{{{arg}.pollTimer!==null&&{gna}({arg})}},Math.min(1500*_agR,5000))}}}}"
        f"else{{{arg}._agMendelRetry=0;clearTimeout({arg}._agMendelRetryTimer)}}"
    )
    hna_head = m.group("hna_head")[:-1]
    refresh_hook = f";globalThis.__agRefreshMendelFlags=()=>{{{harg}.pollTimer!==null&&{gna}({harg})}}}}"
    repl = f"{m.group('gna_head')}{retry_js}{m.group('gna_tail')}{hna_head}{refresh_hook}"
    patched = (
        content[: win_start + m.start()]
        + repl
        + content[win_start + m.end() :]
    )
    print(f"[web-patch] Patched Mendel boot retry & __agRefreshMendelFlags (fn={gna})")
    return patched, True


def _fix_stop_button_already_stopped(content):
    """Handle 'executor is not currently running' gracefully in Stop button catch block (#23)."""
    if '"Agent already stopped"' in content:
        print("[web-patch] Stop button already-stopped fix already present in main.js")
        return content, False

    pat = re.compile(
        rf'catch\(({IDENT_RE})\)\{{({IDENT_RE})\(\),({IDENT_RE})\(({IDENT_RE})\.CONVERSATION_STOP_FAILED,\1\),({IDENT_RE})\(\{{title:"Failed to stop agent",\s*message:({IDENT_RE})\(\1\),tag:"stop-conversation-error"\}}\)\}}'
    )
    matches = _find_in_windows(content, '.CONVERSATION_STOP_FAILED,', pat, 120, 220)
    if len(matches) == 1:
        m = matches[0]
        err, clr, rec, enum_id, toast, fmt = m.groups()
        repl = (
            f'catch({err}){{{clr}();var _m={fmt}({err});'
            f'if(/executor is not currently running/i.test(String(_m||{err}))){{'
            f'{toast}({{title:"Agent already stopped",message:_m,tag:"stop-conversation-error"}});'
            f'try{{window.dispatchEvent(new CustomEvent("agy:host-resume",{{detail:{{reason:"stop_already_stopped"}}}}))}}catch(_){{}}'
            f'}}else{{{rec}({enum_id}.CONVERSATION_STOP_FAILED,{err}),'
            f'{toast}({{title:"Failed to stop agent",message:_m,tag:"stop-conversation-error"}})}}}}'
        )
        patched = content[: m.start()] + repl + content[m.end() :]
        print("[web-patch] Patched Stop button already-stopped recovery in main.js")
        return patched, True

    pat_v241 = re.compile(
        rf'catch\(({IDENT_RE})\)\{{({IDENT_RE})\(\);({IDENT_RE})\(({IDENT_RE})\.CONVERSATION_STOP_FAILED,\1\);let\s+({IDENT_RE})=chrome\.i18n\.getMessage\("([^"]+)"\);({IDENT_RE})\(\{{title:\5,tag:"stop-conversation-error"\}}\)\}}'
    )
    matches_v241 = _find_in_windows(content, '.CONVERSATION_STOP_FAILED,', pat_v241, 120, 260)
    if len(matches_v241) != 1:
        print(
            f"[web-patch] WARNING: expected 1 stop-button catch match, got {len(matches_v241)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    m = matches_v241[0]
    err, clr, rec, enum_id, title_var, msg_id, toast = m.groups()
    repl = (
        f'catch({err}){{{clr}();var _m=String({err}?.message||{err}||"");'
        f'if(/executor is not currently running/i.test(_m)){{'
        f'{toast}({{title:"Agent already stopped",message:_m,tag:"stop-conversation-error"}});'
        f'try{{window.dispatchEvent(new CustomEvent("agy:host-resume",{{detail:{{reason:"stop_already_stopped"}}}}))}}catch(_){{}}'
        f'}}else{{{rec}({enum_id}.CONVERSATION_STOP_FAILED,{err});'
        f'let {title_var}=chrome.i18n.getMessage("{msg_id}");'
        f'{toast}({{title:{title_var},tag:"stop-conversation-error"}})}}}}'
    )
    patched = content[: m.start()] + repl + content[m.end() :]
    print("[web-patch] Patched Stop button already-stopped recovery in main.js")
    return patched, True


def _fix_spurious_signout_on_resume(content):
    """Avoid spurious SIGN_OUT on resume when live signedIn session gets transient invalid auth (#20)."""
    if '"transient_invalid_auth"' in content:
        print("[web-patch] Resume spurious sign-out guard already present in main.js")
        return content, False

    pat = re.compile(
        rf'async function\s+(?P<fn>{IDENT_RE})\((?P<a>{IDENT_RE}),(?P<b>{IDENT_RE})=0(?:,(?P<opt_c>{IDENT_RE}))?\)\{{'
        rf'var\s+(?P<c>{IDENT_RE})={IDENT_RE},(?P<d>{IDENT_RE})={IDENT_RE};try\{{if\((?:!(?P=a)\.isDisposed&&)?!(?P=a)\.isLoggingOut\)\{{'
        rf'var\s+(?P<f>{IDENT_RE})=(?P=a)\.sessionTracker\.id,'
        rf'(?P<g>{IDENT_RE})=(?P=a)\._authState\.state==="uninitialized";.*?'
        rf'(?:var\s+(?P<k>{IDENT_RE})=(?P=d)\(await\s+(?P=c)\((?P=a)\._lsClient\.hasAuthToken\(\{{\}},(?P=g)\)\)\);'
        rf'if\(!(?P=a)\.isLoggingOut&&(?P=a)\.sessionTracker\.id===(?P=f)\)\{{|'
        rf'if\(!(?P=opt_c)&&\((?P=opt_c)=(?P=d)\(await\s+(?P=c)\((?P=a)\._lsClient\.hasAuthToken\(\{{\}},(?P=g)\)\)\),'
        rf'{IDENT_RE}\((?P=a),(?P=opt_c)\),{IDENT_RE}\((?P=a),(?P=f)\)\)\)return;.*?'
        rf'if\(!{IDENT_RE}\((?P=a),(?P=f)\)\)\{{'
        rf')'
        rf'var\s+(?P<l>{IDENT_RE})=(?P=a)\._authState\.state(?:;.*?var\s+|,\s*)(?P<n>{IDENT_RE})=\s*{IDENT_RE}\.authResult;if\((?P=n)\?\.hasValidAuth\)\{{.*?\}}'
        rf'(?P<else_part>else\s+(?P<cond>(?P=n)&&!(?P=n)\.hasValidAuth&&(?P=n)\.failureDetails\?\.case==="generalError"'
        rf'&&(?P=n)\.uiMessage&&{IDENT_RE}\((?P=n)\.uiMessage\)&&\((?P=l)==="signedIn"\|\|(?:(?P=l)==="licensePicker"&&(?P=a)\.activePlanSelections>0\|\|)?(?:!(?P=a)\.disableOfflineSessionRestore&&)?(?P=l)===\s*"uninitialized"'
        rf'&&(?P<tok>{IDENT_RE})\.hasToken&&(?:!(?P=tok)\.hasUncommittedCandidate&&)?\(!(?P=tok)\.isGcpTos\|\|(?P=tok)\.projectId\)\))\?'
        rf'\((?P<br1>(?P=l)==="uninitialized"&&{IDENT_RE}\((?P=a),(?P=tok)\),(?P=a)\.recordError\((?P<yg>{IDENT_RE})\.AUTH_STATUS_VALIDATION_FAILED,(?P=n)\?\.uiMessage\))\):'
        rf'(?P<fallback>(?P=d)\(await\s+(?P=c)\((?P<jmb>{IDENT_RE})\((?P=a),\s*(?P=n),\s*(?P=tok),\s*(?P=g)\)\)\)))',
        re.DOTALL,
    )
    matches = _find_in_windows(content, '.AUTH_STATUS_VALIDATION_FAILED,', pat, 2500, 500)
    if len(matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 auth status validation match, got {len(matches)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    m = matches[0]
    fn = m.group("fn")
    a = m.group("a")
    b = m.group("b")
    c = m.group("c")
    d = m.group("d")
    f = m.group("f")
    l = m.group("l")
    n = m.group("n")
    yg = m.group("yg")
    cond = m.group("cond")
    br1 = m.group("br1")
    fallback = m.group("fallback")

    repl_else = (
        f'else if({cond}){{{br1}}}'
        f'else if({l}==="signedIn"&&(!{n}||!{n}.failureDetails?.case)){{'
        f'if({b}>0){{{d}(await {c}(new Promise(_w=>{{setTimeout(_w,1E3*2**(4-{b}))}})));'
        f'return {a}.isLoggingOut||{a}.sessionTracker.id!=={f}?void 0:{fn}({a},{b}-1)}}'
        f'{a}.recordError({yg}.AUTH_STATUS_VALIDATION_FAILED,{n}?.uiMessage||"transient_invalid_auth")}}'
        f'else {fallback}'
    )
    patched = content[: m.start("else_part")] + repl_else + content[m.end("else_part") :]
    print(f"[web-patch] Patched resume transient auth guard in main.js (fn={fn})")
    return patched, True


def _hoist_pr_markdown_styles(content):
    """Hoist CustomMarkdown per-render <style> tags into a single document.head injection."""
    if "_agPrCss" in content or 'data-agy="pr-markdown-styles"' in content:
        print("[web-patch] CustomMarkdown style hoisting already present in main.js")
        return content, False

    disp_matches = _find_in_windows(content, '.displayName="CustomMarkdown"', re.compile(rf'({IDENT_RE})\.displayName="CustomMarkdown"'), 64, 10)
    if not disp_matches:
        print("[web-patch] WARNING: CustomMarkdown displayName anchor not found; skipping.", file=sys.stderr)
        return content, False
    disp_m = disp_matches[0]

    comp = disp_m.group(1)
    comp_re = re.compile(rf'(?:var\s+|,){re.escape(comp)}=({IDENT_RE})\.memo\(')
    comp_matches = list(comp_re.finditer(content, max(0, disp_m.start() - 20000), disp_m.start()))
    if len(comp_matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 CustomMarkdown memo decl, got {len(comp_matches)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    cm = comp_matches[0]
    react_id = cm.group(1)
    style_prefix = f'{react_id}.createElement("style",null,'
    style_start = content.find(style_prefix, cm.start(), disp_m.start())
    if style_start == -1:
        print("[web-patch] CustomMarkdown has no inline <style> tag (upstream already removed); skipping.")
        return content, False

    pos = style_start + len(style_prefix)
    base_strs = []
    cond_flag = None
    cond_str = None
    while pos < disp_m.start():
        while pos < disp_m.start() and content[pos] in " \t\r\n,":
            pos += 1
        if pos >= disp_m.start():
            break
        if content[pos] == ")":
            style_end = pos + 1
            break
        if content[pos] == '"':
            j = pos + 1
            while j < disp_m.start():
                if content[j] == "\\":
                    j += 2
                elif content[j] == '"':
                    break
                else:
                    j += 1
            if j >= disp_m.start() or content[j] != '"':
                style_end = -1
                break
            base_strs.append(content[pos : j + 1])
            pos = j + 1
        else:
            cm_cond = re.match(rf'({IDENT_RE})&&(")', content[pos : disp_m.start()])
            if not cm_cond:
                style_end = -1
                break
            cond_flag = cm_cond.group(1)
            q_start = pos + cm_cond.start(2)
            j = q_start + 1
            while j < disp_m.start():
                if content[j] == "\\":
                    j += 2
                elif content[j] == '"':
                    break
                else:
                    j += 1
            if j >= disp_m.start() or content[j] != '"':
                style_end = -1
                break
            cond_str = content[q_start : j + 1]
            pos = j + 1
    else:
        style_end = -1

    if style_end == -1 or not base_strs:
        print("[web-patch] WARNING: CustomMarkdown <style> args parse failed; skipping.", file=sys.stderr)
        return content, False

    base_expr = "+".join(base_strs)
    cond_expr = cond_str if cond_str is not None else '""'
    call_arg = cond_flag if cond_flag is not None else "!1"
    helper = (
        f'var _agPrCssBase={base_expr},_agPrCssCond={cond_expr},_agPrCssDone=0,_agPrCssCondDone=0;'
        f'function _agPrCss(f){{try{{var d=document,h=d&&(d.head||d.documentElement);if(!h)return;'
        f'if(!_agPrCssDone){{var s=d.querySelector(\'style[data-agy="pr-markdown-styles"]\');'
        f'if(!s){{s=d.createElement("style");s.setAttribute("data-agy","pr-markdown-styles");s.textContent=_agPrCssBase;h.appendChild(s)}}'
        f'_agPrCssDone=1}}'
        f'if(f&&_agPrCssCond&&!_agPrCssCondDone){{var s2=d.querySelector(\'style[data-agy="pr-markdown-styles-divider"]\');'
        f'if(!s2){{s2=d.createElement("style");s2.setAttribute("data-agy","pr-markdown-styles-divider");s2.textContent=_agPrCssCond;h.appendChild(s2)}}'
        f'_agPrCssCondDone=1}}}}catch(_){{}}}}'
    )
    patched = (
        content[: cm.start()]
        + helper
        + content[cm.start() : style_start]
        + f"(_agPrCss({call_arg}),null)"
        + content[style_end:]
    )
    print(f"[web-patch] Hoisted CustomMarkdown <style> ({len(base_strs)} base parts, cond={cond_flag}) in main.js")
    return patched, True


def _optimize_scroll_distance(content):
    """Avoid layout thrashing & repeated querySelector in getDistanceFromBottom."""
    if "_agLatestTurn" in content:
        print("[web-patch] Scroll distance cache already present in main.js")
        return content, False

    pat = re.compile(
        rf'function\s+({IDENT_RE})\(({IDENT_RE})\)\{{var\s+({IDENT_RE})=typeof\s+\2\.querySelector==="function"\?\2\.querySelector\(\'\[data-turn-content="latest"\]\'\):null;'
        rf'return\s+\3\?\(\3=\3\.getBoundingClientRect\(\)\.bottom,\2=\2\.getBoundingClientRect\(\)\.bottom,\3-\2\):\2\.scrollHeight-\2\.clientHeight-\2\.scrollTop\}}'
    )
    matches = _find_in_windows(content, '[data-turn-content="latest"]', pat, 180, 260)
    if len(matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 scroll-distance fn match, got {len(matches)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    m = matches[0]
    fn, a, b = m.groups()
    repl = (
        f'var _agLatestTurn=new WeakMap;function {fn}({a}){{'
        f'var _r={a}.scrollHeight-{a}.clientHeight-{a}.scrollTop;'
        f'if(_r>Math.max(2000,{a}.clientHeight*2))return _r;'
        f'var {b}=_agLatestTurn.get({a});'
        f'if(!{b}||!{b}.isConnected||{b}.getAttribute("data-turn-content")!=="latest"||!{a}.contains({b})){{'
        f'{b}=typeof {a}.querySelector==="function"?{a}.querySelector(\'[data-turn-content="latest"]\'):null;'
        f'{b}?_agLatestTurn.set({a},{b}):_agLatestTurn.delete({a})}}'
        f'return {b}?({b}={b}.getBoundingClientRect().bottom,{a}={a}.getBoundingClientRect().bottom,{b}-{a}):_r}}'
    )
    patched = content[: m.start()] + repl + content[m.end() :]
    print(f"[web-patch] Patched scroll distance fast-path & cache in main.js (fn={fn})")
    return patched, True


def _optimize_pagination_and_scroll_anchor(content):
    """Tighten step windowing/virtualization and coordinate scroll-anchor restore with passive rAF scroll."""
    patched = content
    changed = False

    win_re = re.compile(
        rf'var\s+(?P<ttb>{IDENT_RE})=\{{startIndex:-50\}},(?P<utb>{IDENT_RE})=\{{startIndex:-1\}},'
        rf'(?P<vtb>{IDENT_RE})=\{{startIndex:0,endIndexExclusive:0\}},'
        rf'(?P<wtb>{IDENT_RE})=\{{expansion:\{{minBatchSize:15,multiplier:\.5,maxBatchSize:50\}},'
        rf'timing:\{{throttleMs:100,retryDelayMs:1E3,oppositeDirectionCooldownMs:1E3\}},'
        rf'trigger:\{{innerRadiusPx:600,contractionSafetyPx:3E3,outerRadiusPx:5E3\}}\}}'
    )
    if "contractionSafetyPx:900,outerRadiusPx:1500" in patched:
        print("[web-patch] Step windowing/virtualization tuning already present in main.js")
    else:
        win_matches = _find_in_windows(patched, "contractionSafetyPx:3E3", win_re, 320, 120)
        if len(win_matches) == 1:
            wm = win_matches[0]
            win_new = (
                f'var {wm.group("ttb")}={{startIndex:-20}},{wm.group("utb")}={{startIndex:-1}},'
                f'{wm.group("vtb")}={{startIndex:0,endIndexExclusive:0}},'
                f'{wm.group("wtb")}={{expansion:{{minBatchSize:8,multiplier:.35,maxBatchSize:15}},'
                f'timing:{{throttleMs:150,retryDelayMs:1E3,oppositeDirectionCooldownMs:600}},'
                f'trigger:{{innerRadiusPx:450,contractionSafetyPx:900,outerRadiusPx:1500}}}}'
            )
            patched = patched[: wm.start()] + win_new + patched[wm.end() :]
            changed = True
            print("[web-patch] Patched step windowing/virtualization config in main.js")
        else:
            pag_old = "expansion:{minBatchSize:15,multiplier:.5,maxBatchSize:50},timing:{throttleMs:100,"
            pag_new = "expansion:{minBatchSize:8,multiplier:.35,maxBatchSize:15},timing:{throttleMs:150,"
            if patched.count(pag_old) == 1:
                patched = patched.replace(pag_old, pag_new, 1)
                changed = True
                print("[web-patch] Tuned upward pagination batch size in main.js")
            else:
                print(
                    f"[web-patch] WARNING: expected 1 step-window match, got {len(win_matches)}; skipping.",
                    file=sys.stderr,
                )

    if "_agRestoreAnchor" in patched:
        print("[web-patch] Scroll anchor coordination already present in main.js")
        return patched, changed

    ceb_anchor = patched.find("getSnapshotBeforeUpdate(a){var b=this.props,c=b.anchorKey")
    if ceb_anchor == -1:
        ceb_anchor = patched.find(".anchorKey")
    cq_anchor = patched.find("overflowAnchor=")
    if ceb_anchor == -1 or cq_anchor == -1:
        print(
            f"[web-patch] WARNING: scroll anchor anchors missing (cEb={ceb_anchor}, cQ={cq_anchor}); skipping.",
            file=sys.stderr,
        )
        return patched, changed

    ceb_win_start = max(0, ceb_anchor - 500)
    ceb_win_end = min(len(patched), ceb_anchor + 2200)
    ceb_win = patched[ceb_win_start:ceb_win_end]

    ceb_re = re.compile(
        rf'(?P<decl>var\s+{IDENT_RE}=class\s+extends\s+{IDENT_RE}\.Component\{{.*?getSnapshotBeforeUpdate\([^)]*\)\{{var\s+{IDENT_RE}=this\.props,{IDENT_RE}={IDENT_RE}\.anchorKey.*?)'
        rf'(?P<mark>(?P<h>{IDENT_RE})=(?P<a>{IDENT_RE})\.scrollTop,(?P=h)!==(?P<g>{IDENT_RE})&&(?P<map>{IDENT_RE})\.set\((?P=a),\{{targetTop:(?P=h),markedAt:performance\.now\(\)\}}\))',
        re.DOTALL,
    )
    cq_re = re.compile(
        rf'(?P<z_block>var\s+(?P<z>{IDENT_RE})=\(0,{IDENT_RE}\.useCallback\)\(\(\)=>\{{var\s+(?P<zd>{IDENT_RE})=(?P<m>{IDENT_RE})\.current;'
        rf'(?P=zd)&&\((?P=zd)\.style\.overflowAnchor=\s*(?P<p>{IDENT_RE})\.current&&!(?P<y>{IDENT_RE})\.current\?"none":"auto"\)\}},\[(?:{IDENT_RE})?\]\))'
        rf'(?P<mid>.*?)'
        rf'(?P<eff>var\s+(?P<E>{IDENT_RE})=\(\)=>\{{var\s+(?P<H>{IDENT_RE})=(?P=m)\.current;if\((?P=H)\)\{{'
        rf'var\s+(?:{IDENT_RE}=(?P=H)\.clientHeight,(?P<I>{IDENT_RE})=Math\.max\(0,(?P=H)\.scrollHeight-{IDENT_RE}\),(?P<J>{IDENT_RE})={IDENT_RE}\((?P=H),(?P=I)\)|'
        rf'(?P<J2>{IDENT_RE})=(?P=H)\.scrollTop,(?P<I2>{IDENT_RE})=Math\.max\(0,(?P=H)\.scrollHeight-(?P=H)\.clientHeight\)),'
        rf'(?P<L>{IDENT_RE})=(?:(?P=I)|(?P=I2))-(?:(?P=J)|(?P=J2))<=\s*(?P<thr>{IDENT_RE}),(?P<M>{IDENT_RE})=(?:(?P=I)|(?P=I2))<(?P<r>{IDENT_RE})\.current&&(?:(?P=J)|(?P=J2))>=(?:(?P=I)|(?P=I2))-1,'
        rf'(?P<N>{IDENT_RE})=(?:(?P=J)|(?P=J2))-(?P<q>{IDENT_RE})\.current,(?P<O>{IDENT_RE})=(?P<beb>{IDENT_RE})\((?P=H)\)(?:\|\|{IDENT_RE}\((?P=H)\))?(?:,{IDENT_RE}=!1;if\(.*?\)\{{.*?\}}|,)(?P<P>{IDENT_RE})=\s*(?:(?P=I)|(?P=I2))-(?P=r)\.current;'
        rf'(?P=P)=(?P=O)\|\|(?P=N)>0&&\s*(?P=P)>0&&(?P=N)<=(?P=P)\+1(?:\|\|(?P=N)<0&&(?P=P)<0&&(?P=N)>=(?P=P)-1)?(?:.*?);var\s+(?P<Q>{IDENT_RE})=(?P=p)\.current;'
        rf'.*?(?P=N)<0&&!(?P=M)(?:&&![A-Za-z0-9_$]+)?&&!(?P=O)\?\((?P=p)\.current=!1,(?P<bq>{IDENT_RE})\.delete\((?P=H)\)\):(?P=N)>0&&\s*'
        rf'(?P=L)&&!(?P=y)\.current&&!(?P=P)&&\((?P=p)\.current=!0\);(?P=Q)!==(?P=p)\.current&&\((?P=z)\(\),(?P<w>{IDENT_RE})\.current\?\.\((?P=p)\.current\)\);'
        rf'(?:![A-Za-z0-9_$]+\|\|(?P=L)\|\|(?P=y)\.current\|\|\({IDENT_RE}\(!0\),(?:(?P=J)|(?P=J2))=(?:(?P=H)\.scrollTop|{IDENT_RE}\((?P=H),(?:(?P=I)|(?P=I2))\))\);)?'
        rf'(?P<C>{IDENT_RE})\((?:(?P=J)|(?P=J2))\);(?:(?P<S>{IDENT_RE})\((?:(?P=J)|(?P=J2))\);)?(?P=q)\.current=(?:(?P=J)|(?P=J2));(?P=r)\.current=(?:(?P=I)|(?P=I2))(?:;{IDENT_RE}\.current={IDENT_RE})?\}}\}};'
        rf'(?P<D>{IDENT_RE})\.addEventListener\("scroll",\s*(?P=E),\{{passive:!0\}}\);return\(\)=>\{{(?P=D)\.removeEventListener\("scroll",\s*(?P=E)\)(?:;(?P<Z>{IDENT_RE})\(\))?\}}\}})',
        re.DOTALL,
    )

    ceb_matches = list(ceb_re.finditer(ceb_win))
    cq_win_start = max(0, cq_anchor - 500)
    cq_win_end = min(len(patched), cq_anchor + 3600)
    cq_matches = list(cq_re.finditer(patched[cq_win_start:cq_win_end]))
    if len(ceb_matches) != 1 or len(cq_matches) != 1:
        print(
            f"[web-patch] WARNING: scroll anchor matches cEb={len(ceb_matches)} cQ={len(cq_matches)}; skipping.",
            file=sys.stderr,
        )
        return patched, changed

    cm = ceb_matches[0]
    helper = (
        'var _agRestoreAnchor=new WeakMap,_agAnchorSync=new WeakMap,'
        '_agMarkRestoreAnchor=function(el){if(!el)return;'
        'var prev=_agRestoreAnchor.get(el);prev&&prev.t&&clearTimeout(prev.t);'
        'var rec={at:performance.now(),t:setTimeout(function(){'
        'if(_agRestoreAnchor.get(el)===rec){_agRestoreAnchor.delete(el);var fn=_agAnchorSync.get(el);fn&&fn()}'
        '},260)};_agRestoreAnchor.set(el,rec);var fn=_agAnchorSync.get(el);fn?fn():(el.style.overflowAnchor="none")};'
    )
    h, a, g, mp = cm.group("h"), cm.group("a"), cm.group("g"), cm.group("map")
    new_mark = f'{h}={a}.scrollTop,{h}!=={g}&&({mp}.set({a},{{targetTop:{h},markedAt:performance.now()}}),_agMarkRestoreAnchor({a}))'
    insert_at = ceb_win_start + cm.start("decl")
    patched = (
        patched[:insert_at]
        + helper
        + patched[insert_at : ceb_win_start + cm.start("mark")]
        + new_mark
        + patched[ceb_win_start + cm.end("mark") :]
    )

    # The helper itself mentions overflowAnchor, so resume the search past it.
    cq_anchor2 = patched.find("overflowAnchor=", insert_at + len(helper))
    cq_win_start2 = max(0, cq_anchor2 - 500)
    cq_win_end2 = min(len(patched), cq_anchor2 + 3600)
    qm = cq_re.search(patched, cq_win_start2, cq_win_end2)
    if not qm:
        print("[web-patch] WARNING: cQ re-match failed after cEb patch; skipping cQ.", file=sys.stderr)
        return patched, True

    z = qm.group("z")
    zd = qm.group("zd")
    m_ref = qm.group("m")
    p = qm.group("p")
    y = qm.group("y")
    E = qm.group("E")
    H = qm.group("H")
    J = qm.group("J") or qm.group("J2")
    I = qm.group("I") or qm.group("I2")
    L = qm.group("L")
    thr = qm.group("thr")
    M = qm.group("M")
    r = qm.group("r")
    N = qm.group("N")
    q = qm.group("q")
    O = qm.group("O")
    beb = qm.group("beb")
    P = qm.group("P")
    Q = qm.group("Q")
    bq = qm.group("bq")
    w = qm.group("w")
    C = qm.group("C")
    S_cb = qm.group("S")
    Z_fn = qm.group("Z")
    D = qm.group("D")

    z_new = qm.group("z_block").replace(
        f'{p}.current&&!{y}.current?"none":"auto"',
        f'({p}.current&&!{y}.current)||_agRestoreAnchor.has({zd})?"none":"auto"',
        1,
    )
    eff_body = qm.group("eff")
    # Inject _agAnchorSync + _agRestoreAnchor.has(H) + rAF coalescing around C(J);[S(J);]
    eff_body_new = eff_body.replace(
        f'var {E}=()=>{{',
        f'_agAnchorSync.set({D},{z});var _rf=0,{E}=()=>{{',
        1,
    ).replace(
        f'{O}={beb}({H})',
        f'{O}={beb}({H})||_agRestoreAnchor.has({H})',
        1,
    )
    old_cb_calls = f'{C}({J});' + (f'{S_cb}({J});' if S_cb else '')
    new_cb_calls = (
        f'if({p}.current){{{old_cb_calls}}}else if(!_rf)_rf=requestAnimationFrame(()=>{{_rf=0;var _h={m_ref}.current;if(_h){{{C}(_h.scrollTop);'
        + (f'{S_cb}(_h.scrollTop);' if S_cb else '')
        + f'}}}});'
    )
    eff_body_new = eff_body_new.replace(old_cb_calls, new_cb_calls, 1)
    old_cleanup = f'{D}.removeEventListener("scroll",{E})' + (f';{Z_fn}()' if Z_fn else '')
    new_cleanup = (
        f'{D}.removeEventListener("scroll",{E});'
        + (f'{Z_fn}();' if Z_fn else '')
        + f'_rf&&cancelAnimationFrame(_rf);_agAnchorSync.get({D})==={z}&&_agAnchorSync.delete({D})'
    )
    eff_new = eff_body_new.replace(old_cleanup, new_cleanup, 1)
    patched = (
        patched[: qm.start("z_block")]
        + z_new
        + qm.group("mid")
        + eff_new
        + patched[qm.end("eff") :]
    )
    print("[web-patch] Patched scroll-anchor coordination & rAF coalescing in main.js")
    return patched, True


def _unlock_generative_ui(content):
    target = 'generativeUi:{feature:{enabled:!1},applyAll:[{runtimeGating:{customFlag:"jetski-generative-ui"},feature:{enabled:!0}}]'
    replacement = 'generativeUi:{feature:{enabled:!0},applyAll:[{runtimeGating:{customFlag:"jetski-generative-ui"},feature:{enabled:!0}}]'
    if replacement in content:
        return content, False
    if target not in content:
        print("[web-patch] WARN: generativeUi anchor not found in main.js; skipping", file=sys.stderr)
        return content, False
    print("[web-patch] Unlocked generativeUi default feature flag in main.js")
    return content.replace(target, replacement, 1), True


def _patch_voice_audio_worklet_blob(content):
    """Use Blob URL fallback for AudioWorklet addModule so Android WebView avoids data: URL blocks."""
    if '.audioWorklet.addModule(window.URL&&window.Blob?URL.createObjectURL' in content:
        print("[web-patch] Voice AudioWorklet Blob URL already present in main.js")
        return content, False
    wk_anchor = '.audioWorklet.addModule("data:application/javascript;base64,"+btoa('
    wk_idx = content.find(wk_anchor)
    if wk_idx == -1:
        print("[web-patch] WARNING: audioWorklet addModule anchor not found; skipping.", file=sys.stderr)
        return content, False
    wk_win_start = max(0, wk_idx - 120)
    wk_win_end = min(len(content), wk_idx + 140)
    wk_win = content[wk_win_start:wk_win_end]
    worklet_m = re.search(
        rf'({IDENT_RE})\(await\s+({IDENT_RE})\(({IDENT_RE})\.audioWorklet\.addModule\("data:application/javascript;base64,"\+btoa\(({IDENT_RE})\)\)\)\)',
        wk_win,
    )
    if not worklet_m:
        print("[web-patch] WARNING: audioWorklet addModule signature not matched; skipping.", file=sys.stderr)
        return content, False
    cb, await_fn, ctx_var, src_var = worklet_m.groups()
    repl = (
        f'{cb}(await {await_fn}({ctx_var}.audioWorklet.addModule('
        f'window.URL&&window.Blob?URL.createObjectURL(new Blob([{src_var}],{{type:"application/javascript"}})):'
        f'"data:application/javascript;base64,"+btoa({src_var}))))'
    )
    patched = content[: wk_win_start + worklet_m.start()] + repl + content[wk_win_start + worklet_m.end() :]
    print("[web-patch] Patched voice AudioWorklet addModule to use Blob URL fallback")
    return patched, True


def _patch_voice_abort_error_message(content):
    """Separate AbortError from NotReadableError in voice microphone error handler."""
    if '"Microphone connection was aborted. Please retry."' in content:
        print("[web-patch] Voice AbortError message already patched in main.js")
        return content, False
    err_anchor = 'case "NotReadableError":case "AbortError":'
    err_idx = content.find(err_anchor)
    if err_idx == -1:
        print("[web-patch] WARNING: voice NotReadableError/AbortError anchor not found; skipping.", file=sys.stderr)
        return content, False
    err_win = content[err_idx : min(len(content), err_idx + 200)]
    err_m = re.search(
        rf'case "NotReadableError":case "AbortError":return ({IDENT_RE})\("Microphone is in use or unavailable\."\);',
        err_win,
    )
    if err_m:
        err_fn = err_m.group(1)
        repl = (
            f'case "NotReadableError":return {err_fn}("Microphone is in use or unavailable.");'
            f'case "AbortError":return {err_fn}("Microphone connection was aborted. Please retry.");'
        )
        patched = content.replace(err_m.group(0), repl, 1)
    else:
        err_m2 = re.search(
            rf'case "NotReadableError":case "AbortError":return ({IDENT_RE})=chrome\.i18n\.getMessage\("([^"]+)"\),({IDENT_RE})\(\1\);',
            err_win,
        )
        if not err_m2:
            print("[web-patch] WARNING: voice NotReadableError/AbortError return not matched; skipping.", file=sys.stderr)
            return content, False
        v, msg_id, err_fn = err_m2.groups()
        repl = (
            f'case "NotReadableError":return {v}=chrome.i18n.getMessage("{msg_id}"),{err_fn}({v});'
            f'case "AbortError":return {err_fn}("Microphone connection was aborted. Please retry.");'
        )
        patched = content.replace(err_m2.group(0), repl, 1)
    print("[web-patch] Patched voice AbortError message")
    return patched, True


def _patch_voice_left_home_race(content):
    """Prevent voice unmount cleanup from aborting an in-flight voice session startup."""
    idx = content.find('("left_home")')
    if idx == -1:
        print("[web-patch] WARNING: voice left_home anchor not found; skipping.", file=sys.stderr)
        return content, False
    sub_start = max(0, idx - 80)
    sub_end = min(len(content), idx + 20)
    sub = content[sub_start:sub_end]
    if re.search(rf'{IDENT_RE}\.current!=={IDENT_RE}\|\|{IDENT_RE}\|\|{IDENT_RE}\|\|{IDENT_RE}\("left_home"\)', sub):
        print("[web-patch] Voice left_home unmount race guard already present in main.js")
        return content, False
    anchor_m = re.search(
        rf'({IDENT_RE})\.current!==({IDENT_RE})\|\|({IDENT_RE})\|\|({IDENT_RE})\("left_home"\)',
        sub,
    )
    if not anchor_m:
        print("[web-patch] WARNING: voice left_home anchor not matched; skipping.", file=sys.stderr)
        return content, False
    ref_v, yc_v, jc_v, zc_v = anchor_m.groups()
    win = content[max(0, idx - 12000) : min(len(content), idx + 12000)]
    guard_m = re.search(
        rf'if\(!\(({IDENT_RE})\|\|{re.escape(jc_v)}\|\|[^\n{{]+\)\)\{{\1=!0;var\s+{IDENT_RE}=\+\+{re.escape(yc_v)};',
        win,
    )
    if not guard_m:
        print("[web-patch] WARNING: voice starting-flag guard not matched; skipping left_home patch.", file=sys.stderr)
        return content, False
    xc_v = guard_m.group(1)
    repl = f'{ref_v}.current!=={yc_v}||{jc_v}||{xc_v}||{zc_v}("left_home")'
    abs_start = sub_start + anchor_m.start()
    abs_end = sub_start + anchor_m.end()
    patched = content[:abs_start] + repl + content[abs_end:]
    print(f"[web-patch] Patched voice left_home unmount race condition (starting={xc_v})")
    return patched, True


def _patch_voice_dictation_no_aec(content):
    """Disable echoCancellation/voiceIsolation for one-way dictation and mic visualizer.

    Live Voice (/voice/ws) calls Tbb without createAudioContext and keeps AEC enabled.
    """
    patched = content
    changed = False

    # Sub-patch A: Tbb() dictation path (createAudioContext present)
    tbb_marker = "echoCancellation:!1,voiceIsolation:!1"
    if tbb_marker in patched:
        print("[web-patch] Voice dictation no-AEC guard already present in main.js")
    else:
        anchor = "registerProcessor('audio-streaming-processor'"
        a_idx = patched.find(anchor)
        if a_idx == -1:
            print("[web-patch] WARNING: audio-streaming-processor anchor not found; skipping dictation no-AEC.", file=sys.stderr)
        else:
            win_start = a_idx
            win_end = min(len(patched), a_idx + 10000)
            win = patched[win_start:win_end]
            tbb_re = re.compile(
                rf'(let ({IDENT_RE})=typeof ({IDENT_RE})==="string"\|\|\3===void 0\?\{{deviceId:\3,autoGainControl:!1\}}:\3,)({IDENT_RE})=({IDENT_RE})\(\2\.autoGainControl\)'
            )
            m = tbb_re.search(win)
            if not m:
                print("[web-patch] WARNING: Tbb constraint setup not matched; skipping dictation no-AEC.", file=sys.stderr)
            else:
                prefix, opts_var, _b_var, g_var, obb_var = m.groups()
                repl = (
                    f'{prefix}{g_var}={opts_var}.createAudioContext?'
                    f'{{...{obb_var}({opts_var}.autoGainControl),echoCancellation:!1,voiceIsolation:!1}}:'
                    f'{obb_var}({opts_var}.autoGainControl)'
                )
                patched = patched[: win_start + m.start()] + repl + patched[win_start + m.end() :]
                print(f"[web-patch] Patched voice dictation no-AEC in Tbb (opts={opts_var}, constraints={g_var})")
                changed = True

    # Sub-patch B: Playback-free mic waveform visualizer
    vis_re = re.compile(rf'({IDENT_RE})\(\{{channelCount:1,echoCancellation:!0,noiseSuppression:!0\}},')
    vis_m = vis_re.search(patched)
    if vis_m:
        vis_fn = vis_m.group(1)
        vis_repl = f'{vis_fn}({{channelCount:1,echoCancellation:!1,noiseSuppression:!0}},'
        patched = patched[: vis_m.start()] + vis_repl + patched[vis_m.end() :]
        print(f"[web-patch] Patched mic visualizer no-AEC ({vis_fn})")
        changed = True
    elif "echoCancellation:!1,noiseSuppression:!0}" in patched:
        print("[web-patch] Mic visualizer no-AEC already present in main.js")
    else:
        print("[web-patch] WARNING: mic visualizer getUserMedia constraints not found; skipping.", file=sys.stderr)

    return patched, changed


def _inject_quota_telemetry(content):
    """Hook RetrieveUserQuotaSummary (Ucb), WebSocket onRpcError, and trajectory quota error cards."""
    if "__agQuotaTelemetry" in content:
        print("[web-patch] Quota telemetry hooks already present in main.js")
        return content, False

    patched = content
    changed = False

    # 1. Hook Ucb(a) which normalizes RetrieveUserQuotaSummary responses (works over both WS & HTTP)
    ucb_re = re.compile(
        rf"function\s+({IDENT_RE})\(({IDENT_RE})\)\{{return\{{groups:\2\?\.groups\?\?\[\],"
        rf"bankedResets:\2\?\.bankedResets\?\?\[\],description:\2\?\.description,"
        rf"modelAvailabilities:\2\?\.modelAvailabilities\?\?\{{\}},isInitialized:!0\}}\}}"
    )
    ucb_matches = _find_in_windows(patched, "modelAvailabilities:", ucb_re, 200, 120)
    if len(ucb_matches) == 1:
        m = ucb_matches[0]
        fn, arg = m.group(1), m.group(2)
        repl = (
            f'function {fn}({arg}){{void "__agQuotaTelemetry";'
            f'var _r={{groups:{arg}?.groups??[],bankedResets:{arg}?.bankedResets??[],'
            f'description:{arg}?.description,modelAvailabilities:{arg}?.modelAvailabilities??{{}},isInitialized:!0}};'
            f'try{{{arg}&&window.__agReportModelQuota&&window.__agReportModelQuota(_r,"summary")}}catch(_){{}}'
            f'return _r}}'
        )
        patched = patched[: m.start()] + repl + patched[m.end() :]
        changed = True
    else:
        ucb_re_v241 = re.compile(
            rf"function\s+({IDENT_RE})\(({IDENT_RE}),({IDENT_RE})(?:,({IDENT_RE}))?\)\{{\2=\{{groups:\2\?\.groups\?\?\[\],"
            rf"bankedResets:\2\?\.bankedResets\?\?\[\],description:\2\?\.description,"
            rf"modelAvailabilities:\2\?\.modelAvailabilities\?\?\{{\}},isInitialized:!0\}};\s*\3&&\(\2\.overageEnabled=!0\);"
            rf"(?:\4&&\(\2\.fromBusinessAiCode=!0\);)?return\s+\2\}}"
        )
        ucb_matches_v241 = _find_in_windows(patched, "modelAvailabilities:", ucb_re_v241, 200, 200)
        if len(ucb_matches_v241) == 1:
            m = ucb_matches_v241[0]
            fn, arg, arg2, arg3 = m.groups()
            sig_args = f"{arg},{arg2},{arg3}" if arg3 else f"{arg},{arg2}"
            extra_flag = f"{arg3}&&(_r.fromBusinessAiCode=!0);" if arg3 else ""
            repl = (
                f'function {fn}({sig_args}){{void "__agQuotaTelemetry";'
                f'var _r={{groups:{arg}?.groups??[],bankedResets:{arg}?.bankedResets??[],'
                f'description:{arg}?.description,modelAvailabilities:{arg}?.modelAvailabilities??{{}},isInitialized:!0}};'
                f'{arg2}&&(_r.overageEnabled=!0);{extra_flag}'
                f'try{{{arg}&&window.__agReportModelQuota&&window.__agReportModelQuota(_r,"summary")}}catch(_){{}}'
                f'return _r}}'
            )
            patched = patched[: m.start()] + repl + patched[m.end() :]
            changed = True
        else:
            print(f"[web-patch] WARNING: Ucb quota summary hook matched {len(ucb_matches)} times; skipping.", file=sys.stderr)

    # 2. Hook ConnectRPC WebSocket onRpcError (ene) for code === 8 (RESOURCE_EXHAUSTED)
    ws_re = re.compile(
        rf"({IDENT_RE})=({IDENT_RE})=>\{{\2 instanceof ({IDENT_RE})&&\(({IDENT_RE})\(\2\),({IDENT_RE})\(\2\)\)\}}"
    )
    ws_matches = _find_in_windows(patched, "/connect-websocket", ws_re, 1000, 100)
    if len(ws_matches) == 1:
        m = ws_matches[0]
        var_f, err_p, err_cls, fn_d, fn_cne = m.groups()
        repl = (
            f'{var_f}={err_p}=>{{if({err_p} instanceof {err_cls}){{'
            f'if({err_p}.code===8){{try{{window.__agQuotaDetected&&window.__agQuotaDetected({{'
            f'code:"resource_exhausted",message:String({err_p}.message||"Quota exceeded")}})}}catch(_){{}}}}'
            f'{fn_d}({err_p});{fn_cne}({err_p})}}}}'
        )
        patched = patched[: m.start()] + repl + patched[m.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: WS onRpcError hook matched {len(ws_matches)} times; skipping.", file=sys.stderr)

    # 3. Hook trajectory error card useEffect near cortex_error-
    jlc_re = re.compile(
        rf"({IDENT_RE})=({IDENT_RE})\?{IDENT_RE}\(\{{errorDetails:\2,userStatus:({IDENT_RE}),.*?"
        rf"({IDENT_RE})\.useEffect\(\(\)=>\{{\1\?\.kind===\s*\"tosViolation\"&&({IDENT_RE})\?\.checkCurrentAuthStatus\?\.\(\)\}},"
        rf"\[\1\?\.kind,\5,({IDENT_RE}),({IDENT_RE})\]\)",
        re.DOTALL,
    )
    jlc_matches = _find_in_windows(patched, "cortex_error-", jlc_re, 900, 1400)
    if len(jlc_matches) == 1:
        m = jlc_matches[0]
        y_v, k_v, p_v, react_v, b_v, g_v, l_v = m.groups()
        orig_eff_re = re.compile(
            rf'{re.escape(react_v)}\.useEffect\(\(\)=>\{{\s*{re.escape(y_v)}\?\.kind===\s*"tosViolation"&&{re.escape(b_v)}\?\.checkCurrentAuthStatus\?\.\(\)\}},'
            rf'\[{re.escape(y_v)}\?\.kind,{re.escape(b_v)},{re.escape(g_v)},{re.escape(l_v)}\]\)'
        )
        orig_eff_m = orig_eff_re.search(m.group(0))
        orig_eff = orig_eff_m.group(0) if orig_eff_m else ""
        new_eff = (
            f'{react_v}.useEffect(()=>{{{y_v}?.kind==="tosViolation"&&{b_v}?.checkCurrentAuthStatus?.();'
            f'if({y_v}&&({y_v}.kind==="longTermQuotaExceeded"||{y_v}.kind==="insufficientCredits"||{y_v}.kind==="prepaidBalanceExhausted")'
            f'&&typeof window.__agOnTrajectoryQuotaError==="function"){{try{{window.__agOnTrajectoryQuotaError({{'
            f'kind:{y_v}.kind,trajectoryId:{g_v},stepIndex:{l_v},'
            f'modelName:{y_v}.quotaLimitMessage?.modelName||"",'
            f'resetTimestamp:{y_v}.quotaLimitMessage?.resetTimestamp||"",'
            f'quotaRefilled:!!{y_v}.quotaLimitMessage?.quotaRefilled,'
            f'errorCode:{k_v}?.errorCode||429,email:{p_v}?.email||""}})}}catch(_){{}}}}}},'
            f'[{y_v}?.kind,{b_v},{g_v},{l_v}])'
        )
        if orig_eff and orig_eff in patched[m.start() : m.end()]:
            patched = patched[: m.start()] + m.group(0).replace(orig_eff, new_eff, 1) + patched[m.end() :]
            changed = True
    else:
        print(f"[web-patch] WARNING: trajectory quota error hook matched {len(jlc_matches)} times; skipping.", file=sys.stderr)

    if changed:
        print("[web-patch] Patched Quota Telemetry & Exhaustion hooks in main.js")
    return patched, changed


def _inject_token_coalescing(content):
    """Coalesce high-frequency streaming token updates in createAgentStateSession (66ms FG / 500ms BG)."""
    if "__agTokenCoalesce" in content:
        print("[web-patch] Token coalescing already present in main.js")
        return content, False

    pat = re.compile(
        rf'function\s+(?P<fn>{IDENT_RE})\((?P<a>{IDENT_RE}),(?P<b>{IDENT_RE}),(?P<c>{IDENT_RE}),(?P<d>{IDENT_RE})\)\{{'
        rf'var\s+(?P<f>{IDENT_RE})=new\s+(?P<gg>{IDENT_RE}),(?P<g>{IDENT_RE})=(?P<uf>{IDENT_RE})\((?P=c)\),'
        rf'(?P<h>{IDENT_RE})="",(?P<k>{IDENT_RE})=new\s+AbortController;'
        rf'(?P<uda>{IDENT_RE})\((?P=a),(?P=c),(?P<l>{IDENT_RE})=>\{{(?P=g)=(?P=l);(?P=f)\.fire\((?P=l)\)\}},'
        rf'(?P=k),\{{' + r'\.\.\.' + rf'(?P=d),onSubscriberIdChanged:(?P<l2>{IDENT_RE})=>\{{(?P=h)=(?P=l2);(?P=d)\?\.onSubscriberIdChanged\?\.\((?P=l2)\)\}}\}}\)'
        rf'\.catch\((?P<l3>{IDENT_RE})=>\{{(?P=k)\.signal\.aborted\|\|console\.error\("\[createAgentStateSession\] unexpected stream rejection:",String\((?P=l3)\)\)\}}\);'
        rf'return\{{getState:\(\)=>(?P=g),onDidChange:(?P=f)\.event,dispose:\(\)=>\{{(?P=k)\.abort\("disposed"\);(?P=f)\.dispose\(\)\}},'
        rf'requestPageUpdate:(?P<req>.+?\}}\)\))\}}\}}'
    )
    matches = _find_in_windows(content, "[createAgentStateSession] unexpected stream rejection:", pat, 420, 420)
    if len(matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 createAgentStateSession match, got {len(matches)}; skipping token coalescing.",
            file=sys.stderr,
        )
        return content, False

    m = matches[0]
    fn = m.group("fn")
    a, b, c, d = m.group("a"), m.group("b"), m.group("c"), m.group("d")
    f_var, gg, g_var, uf = m.group("f"), m.group("gg"), m.group("g"), m.group("uf")
    h_var, k_var, uda, l_var = m.group("h"), m.group("k"), m.group("uda"), m.group("l")
    l2, l3, req = m.group("l2"), m.group("l3"), m.group("req")

    repl = (
        f'function {fn}({a},{b},{c},{d}){{void "__agTokenCoalesce";'
        f'var {f_var}=new {gg},{g_var}={uf}({c}),{h_var}="",{k_var}=new AbortController,'
        f'_agInit=0,_agSt=void 0,_agTot=-1,_agS0=void 0,_agS1=void 0,_agT=0,_agRaf=0,_agPd=0,_agPdAt=0,_agNtf=0,'
        f'_agFl=()=>{{if(_agT){{clearTimeout(_agT);_agT=0}}if(_agRaf&&typeof cancelAnimationFrame==="function"){{cancelAnimationFrame(_agRaf);_agRaf=0}}_agPd=0;_agPdAt=0;{f_var}.fire({g_var})}},'
        f'_agStep=()=>{{_agRaf=0;if(!_agPd)return;'
        f'var _busy=typeof window!=="undefined"&&(window.__AG_TOUCH_SCROLLING__||(typeof window.__agIsImeAnimating==="function"&&window.__agIsImeAnimating()));'
        f'if(_busy&&(Date.now()-_agPdAt)<120){{if(typeof requestAnimationFrame==="function")_agRaf=requestAnimationFrame(_agStep);else _agT=setTimeout(_agFl,48);return}}'
        f'_agFl()}},'
        f'_agVis=()=>{{typeof document!=="undefined"&&!document.hidden&&_agPd&&_agFl()}},'
        f'_agRes=()=>{{_agPd&&_agFl()}};'
        f'typeof window!=="undefined"&&(window.__AG_DIRECT_AGENT_STATE__=!0);'
        f'typeof document!=="undefined"&&document.addEventListener("visibilitychange",_agVis,{{passive:!0}});'
        f'typeof window!=="undefined"&&window.addEventListener("agy:host-resume",_agRes,{{passive:!0}});'
        f'{uda}({a},{c},{l_var}=>{{{g_var}={l_var};'
        f'var _sl={l_var}?.trajectorySlice?.stepsSlice,_ns={l_var}?.status,_nt={l_var}?.trajectorySlice?.totalStepsLength??0,'
        f'_s0=_sl?.startIndex,_s1=_sl?.endIndexExclusive,'
        f'_stChg=_ns!==_agSt,_imm=!_agInit||_stChg||_nt!==_agTot||_s0!==_agS0||_s1!==_agS1;'
        f'var _now=Date.now();if(_imm||(_now-_agNtf)>=250){{_agNtf=_now;try{{typeof window!=="undefined"&&typeof window.__AGY_NOTIFY_AGENT_STATE__==="function"&&window.__AGY_NOTIFY_AGENT_STATE__({l_var})}}catch(_){{}}}}'
        f'_agInit=1;_agSt=_ns;_agTot=_nt;_agS0=_s0;_agS1=_s1;'
        f'var _hd=typeof document!=="undefined"&&document.hidden;'
        f'if(_imm&&(!_hd||_stChg))_agFl();'
        f'else{{_agPd=1;if(!_agPdAt)_agPdAt=_now;'
        f'if(!_hd&&typeof requestAnimationFrame==="function"){{if(!_agRaf)_agRaf=requestAnimationFrame(_agStep)}}'
        f'else if(!_agT)_agT=setTimeout(_agFl,_hd?500:66)}}}},'
        f'{k_var},{{...{d},onSubscriberIdChanged:{l2}=>{{{h_var}={l2};{d}?.onSubscriberIdChanged?.({l2})}}}})'
        f'.catch({l3}=>{{{k_var}.signal.aborted||console.error("[createAgentStateSession] unexpected stream rejection:",String({l3}))}});'
        f'return{{getState:()=>{g_var},onDidChange:{f_var}.event,dispose:()=>{{if(_agT){{clearTimeout(_agT);_agT=0}}if(_agRaf&&typeof cancelAnimationFrame==="function"){{cancelAnimationFrame(_agRaf);_agRaf=0}}_agPd=0;_agPdAt=0;'
        f'typeof document!=="undefined"&&document.removeEventListener("visibilitychange",_agVis);'
        f'typeof window!=="undefined"&&window.removeEventListener("agy:host-resume",_agRes);'
        f'{k_var}.abort("disposed");{f_var}.dispose()}},requestPageUpdate:{req}}}}}'
    )
    patched = content[: m.start()] + repl + content[m.end() :]
    print(f"[web-patch] Patched token coalescing in main.js (fn={fn})")
    return patched, True


def _inject_store_lru_caches(content):
    """Bound AgentStateProvider idle cache, inline style Map, and oversized RTK Query TTLs."""
    if "__agStoreLru" in content:
        print("[web-patch] Store LRU caches already present in main.js")
        return content, False

    patched = content
    changed = False

    # 1. AgentStateProvider cache (Xtb / bub / aub) + agy:memory-trim eviction
    xtb_re = re.compile(
        rf'function\s+(?P<bub>{IDENT_RE})\((?P<a>{IDENT_RE}),(?P<b>{IDENT_RE}),(?P<c>{IDENT_RE})\)\{{'
        rf'(?P=c)\.gcTimer!==void 0&&clearTimeout\((?P=c)\.gcTimer\);'
        rf'(?P=c)\.gcTimer=setTimeout\(\(\)=>\{{(?P=a)\.(?P<states>{IDENT_RE})\.get\((?P=b)\)===(?P=c)&&(?P=c)\.holds<=0&&(?P<aub>{IDENT_RE})\((?P=a),(?P=b)\)\}},3E4\)\}}\s*'
        rf'(?P<cls_decl>(?:var\s+{IDENT_RE}=class|class\s+{IDENT_RE}))\{{constructor\((?P<ca>{IDENT_RE})\)\{{this\.(?P=states)=new\s+Map;'
    )
    xtb_matches = _find_in_windows(patched, ".holds<=0&&", xtb_re, 180, 420)
    if len(xtb_matches) == 1:
        xm = xtb_matches[0]
        bub, a, b, c = xm.group("bub"), xm.group("a"), xm.group("b"), xm.group("c")
        states, aub, cls_decl, ca = xm.group("states"), xm.group("aub"), xm.group("cls_decl"), xm.group("ca")
        disp_re = re.compile(
            rf'dispose\(\)\{{for\(let\s+\[(?P<da>{IDENT_RE})\]of\s+this\.{re.escape(states)}\.entries\(\)\){re.escape(aub)}\(this,(?P=da)\)\}}'
        )
        disp_matches = _find_in_windows(patched, f"{cls_decl}{{", disp_re, 0, 2000)
        xtb_repl = (
            f'function {bub}({a},{b},{c}){{void "__agStoreLru";'
            f'{c}.gcTimer!==void 0&&clearTimeout({c}.gcTimer);'
            f'var _m={a}.{states};_m.delete({b});_m.set({b},{c});'
            f'var _idle=0;for(var _e of _m.values())_e.holds<=0&&_idle++;'
            f'if(_idle>2)for(var [_k,_v]of[..._m.entries()])if(_v.holds<=0&&_k!=={b}&&_idle>2){{{aub}({a},_k);_idle--}}'
            f'{c}.gcTimer=setTimeout(()=>{{{a}.{states}.get({b})==={c}&&{c}.holds<=0&&{aub}({a},{b})}},1E4)}}'
            f'{cls_decl}{{constructor({ca}){{this.{states}=new Map;'
            f'this._agTrim=()=>{{for(let [_k,_v]of[...this.{states}.entries()])_v.holds<=0&&{aub}(this,_k)}};'
            f'typeof window!=="undefined"&&window.addEventListener("agy:memory-trim",this._agTrim);'
        )
        patched = patched[: xm.start()] + xtb_repl + patched[xm.end() :]
        if len(disp_matches) == 1:
            dm = _find_in_windows(patched, f"{cls_decl}{{", disp_re, 0, 2400)
            if len(dm) == 1:
                da = dm[0].group("da")
                disp_repl = (
                    f'dispose(){{typeof window!=="undefined"&&this._agTrim&&window.removeEventListener("agy:memory-trim",this._agTrim);'
                    f'for(let [{da}]of this.{states}.entries()){aub}(this,{da})}}'
                )
                patched = patched[: dm[0].start()] + disp_repl + patched[dm[0].end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: Xtb AgentStateProvider match count={len(xtb_matches)}; skipping.", file=sys.stderr)

    # 2. Inline style parser Map (Lma) LRU cap at 256 entries
    lma_re = re.compile(
        rf'(?P<decl>const\s+|var\s+|,)(?P<lma>{IDENT_RE})=new\s+Map;(?P<mid>.*?)if\((?P<d>{IDENT_RE})\)return\s+(?P=d);(?P<body>.*?)'
        rf'(?P=lma)\.set\((?P<c>{IDENT_RE}),(?P=d)\);return\s+(?P=d)'
    )
    lma_matches = _find_in_windows(patched, r'\0no-color', lma_re, 180, 320)
    if len(lma_matches) == 1:
        lm = lma_matches[0]
        decl, lma, mid, d, body, c = lm.group("decl"), lm.group("lma"), lm.group("mid"), lm.group("d"), lm.group("body"), lm.group("c")
        lma_repl = (
            f'{decl}{lma}=new Map;typeof window!=="undefined"&&window.addEventListener("agy:memory-trim",()=>{{{lma}.clear()}});{mid}'
            f'if({d})return {lma}.delete({c}),{lma}.set({c},{d}),{d};{body}'
            f'if({lma}.size>=256){{var _ok={lma}.keys().next().value;_ok!==void 0&&{lma}.delete(_ok)}}'
            f'{lma}.set({c},{d});return {d}'
        )
        patched = patched[: lm.start()] + lma_repl + patched[lm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: Lma style cache match count={len(lma_matches)}; skipping.", file=sys.stderr)

    # 3. Cap oversized RTK Query keepUnusedDataFor TTLs (never touching Infinity)
    ttl_rules = [
        (re.compile(r'(reducerPath:"turnsApi",baseQuery:[A-Za-z0-9_$]+\(\),keepUnusedDataFor:)600\b'), r'\g<1>45'),
        (re.compile(r'(reducerPath:"voiceChatsApi",baseQuery:[A-Za-z0-9_$]+\(\),keepUnusedDataFor:)600\b'), r'\g<1>60'),
        (re.compile(rf'(`\$\{{{IDENT_RE}\}}\\0\$\{{{IDENT_RE}\}}`\),keepUnusedDataFor:)1800\b'), r'\g<1>60'),
        (re.compile(r'(reducerPath:"onboardingPersonasApi",baseQuery:[A-Za-z0-9_$]+\(\),keepUnusedDataFor:)3600\b'), r'\g<1>60'),
        (re.compile(r'(reducerPath:"commandPluginApi",[^}]{0,120}keepUnusedDataFor:)300\b'), r'\g<1>60'),
        (re.compile(r'(reducerPath:"customizationsApi",[^}]{0,120}keepUnusedDataFor:)300\b'), r'\g<1>60'),
        (re.compile(r'("pluginVariableSpecs:all"\),keepUnusedDataFor:)300\b'), r'\g<1>60'),
    ]
    for pat, repl in ttl_rules:
        patched_next, n_sub = pat.subn(repl, patched)
        if n_sub > 0:
            patched = patched_next
            changed = True

    if changed:
        print("[web-patch] Patched store LRU caches and RTK TTL caps in main.js")
    return patched, changed


def _patch_agent_state_caret_css(content):
    """Route inline agentStateCaret animation through --ag-caret-anim so no-animations can disable it."""
    target = 'animation:"agentStateCaret 2.8s ease-in-out infinite"'
    repl = 'animation:"var(--ag-caret-anim, agentStateCaret 2.8s ease-in-out infinite)"'
    if repl in content:
        print("[web-patch] agentStateCaret CSS variable already present in main.js")
        return content, False
    if content.count(target) != 1:
        print(f"[web-patch] WARNING: agentStateCaret match count={content.count(target)}; skipping.", file=sys.stderr)
        return content, False
    print("[web-patch] Patched agentStateCaret CSS variable in main.js")
    return content.replace(target, repl, 1), True


def _optimize_protobuf_boot(content):
    """Optimize protobuf FileDescriptorProto boot decoding (shared registry + cached field map + zero-alloc tag)."""
    if "__agProtoReg" in content:
        print("[web-patch] Protobuf boot optimizations already present in main.js")
        return content, False

    patched = content
    changed = False

    # 1. Cache _fieldsByNumber on shared descriptor (a.desc._agFbn) with fast array lookup for <=64
    xba_re = re.compile(
        rf'function\s+({IDENT_RE})\(({IDENT_RE}),({IDENT_RE})\)\{{'
        rf'\2\._fieldsByNumber\|\|\(\2\._fieldsByNumber=new\s+Map\(\2\.desc\.fields\.map\(({IDENT_RE})=>\[\4\.number,\4\]\)\)\);'
        rf'return\s+\2\._fieldsByNumber\.get\(\3\)\}}'
    )
    xba_matches = _find_in_windows(patched, "_fieldsByNumber", xba_re, 120, 220)
    if len(xba_matches) == 1:
        xm = xba_matches[0]
        fn, a, b, _c = xm.groups()
        xba_repl = (
            f'function {fn}({a},{b}){{var _d={a}.desc,_t=_d._agFbn;'
            f'if(!_t){{var _ar=[],_m=null,_fs=_d.fields;for(var _i=0;_i<_fs.length;_i++){{'
            f'var _f=_fs[_i],_n=_f.number;_n<=64?(_ar[_n]=_f):((_m||(_m=new Map)).set(_n,_f))}}'
            f'_t=_d._agFbn={{a:_ar,m:_m}}}}return {b}<=64?_t.a[{b}]:_t.m?_t.m.get({b}):void 0}}'
        )
        patched = patched[: xm.start()] + xba_repl + patched[xm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: xba field map match count={len(xba_matches)}; skipping.", file=sys.stderr)

    # 2. Eliminate [h,k]=b.tag() array destructuring in Wba wire loop
    tag_m = re.search(rf'tag\(\)\{{var\s+a=this\.({IDENT_RE})\(\),b=a>>>3;a&=7;if\(b<=0\|\|a<0\|\|a>5\)', patched)
    wba_re = re.compile(
        rf'function\s+({IDENT_RE})\(({IDENT_RE}),({IDENT_RE}),({IDENT_RE}),({IDENT_RE}),({IDENT_RE})\)\{{'
        rf'for\(var\s+({IDENT_RE})=\5\?\3\.len:\3\.pos\+\6,({IDENT_RE}),({IDENT_RE}),({IDENT_RE})=\2\.message\.\$unknown\?\?\[\];\3\.pos<\7;\)\{{'
        rf'\[\8,\9\]=\3\.tag\(\);'
    )
    wba_matches = _find_in_windows(patched, "invalid end group tag", wba_re, 320, 60)
    if tag_m and len(wba_matches) == 1:
        uint32_fn = tag_m.group(1)
        wm = wba_matches[0]
        fn, a, b, c, d, f, g, h, k, l = wm.groups()
        wba_repl = (
            f'function {fn}({a},{b},{c},{d},{f}){{'
            f'for(var {g}={d}?{b}.len:{b}.pos+{f},{h},{k},{l}={a}.message.$unknown??[];{b}.pos<{g};){{'
            f'var _tg={b}.{uint32_fn}();{h}=_tg>>>3;{k}=_tg&7;'
            f'if({h}<=0||{k}>5)throw Error("illegal tag: field no "+{h}+" wire type "+{k});'
        )
        patched = patched[: wm.start()] + wba_repl + patched[wm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: Wba tag match count={len(wba_matches)}; skipping.", file=sys.stderr)

    # 3. Share persistent protobuf registry across Ad() calls (eliminates 85k redundant Map insertions)
    ad_re = re.compile(
        rf'function\s+({IDENT_RE})\(({IDENT_RE}),({IDENT_RE})\)\{{'
        rf'\2=({IDENT_RE})\(({IDENT_RE}),({IDENT_RE})\(\2\)\);'
        rf'\2\.messageType\.forEach\(({IDENT_RE})\);'
        rf'\2\.dependency=\3\?\.map\(({IDENT_RE})=>\8\.proto\.name\)\?\?\[\];'
        rf'return\s+({IDENT_RE})\(\2,\8=>\3\?\.find\(({IDENT_RE})=>\10\.proto\.name===\8\)\)\.getFile\(\2\.name\)\}}'
    )
    ad_matches = _find_in_windows(patched, ".proto.name", ad_re, 220, 260)
    if len(ad_matches) == 1:
        am = ad_matches[0]
        ad_fn, a, b, ud_fn, uba_var, ld_fn, saa_fn, c, zaa_fn, d = am.groups()
        zaa_re = re.compile(
            rf'function\s+{re.escape(zaa_fn)}\(\.\.\.{IDENT_RE}\)\{{var\s+{IDENT_RE}=({IDENT_RE})\(\);.*?'
            rf'for\(let\s+{IDENT_RE}\s+of\[{IDENT_RE},\s*\.\.\.{IDENT_RE}\({IDENT_RE}\)\]\.reverse\(\)\)({IDENT_RE})\(',
            re.DOTALL,
        )
        zaa_matches = _find_in_windows(patched, f"function {zaa_fn}(", zaa_re, 10, 620)
        if len(zaa_matches) == 1:
            yaa_fn, aaa_fn = zaa_matches[0].groups()
            ad_repl = (
                f'var __agProtoReg=null;'
                f'function {ad_fn}({a},{b}){{'
                f'{a}={ud_fn}({uba_var},{ld_fn}({a}));'
                f'{a}.messageType.forEach({saa_fn});'
                f'{a}.dependency={b}?.map({c}=>{c}.proto.name)??[];'
                f'if(!__agProtoReg)__agProtoReg={yaa_fn}();'
                f'if(__agProtoReg.getFile({a}.name)!==void 0)'
                f'return {zaa_fn}({a},{c}=>{b}?.find({d}=>{d}.proto.name==={c})).getFile({a}.name);'
                f'if({b})for(var _i=0;_i<{b}.length;_i++){{var _dep={b}[_i];'
                f'if(_dep&&_dep.proto&&__agProtoReg.getFile(_dep.proto.name)===void 0)__agProtoReg.addFile(_dep,!1,!0)}}'
                f'{aaa_fn}({a},__agProtoReg);'
                f'var _f=__agProtoReg.getFile({a}.name);'
                f'_f&&__agProtoReg.addFile(_f,!1,!1);'
                f'return _f}}'
            )
            patched = patched[: am.start()] + ad_repl + patched[am.end() :]
            changed = True
        else:
            print(f"[web-patch] WARNING: zaa helper match count={len(zaa_matches)}; skipping Ad registry.", file=sys.stderr)
    else:
        print(f"[web-patch] WARNING: Ad() match count={len(ad_matches)}; skipping.", file=sys.stderr)

    if changed:
        print("[web-patch] Patched protobuf boot optimizations in main.js")
    return patched, changed


def _extract_lazy_vendors(content, out_dir):
    """Extract eager ELK.js (1.48 MB) and KaTeX (277 KB) IIFEs into lazy on-demand vendor scripts."""
    if "_agLoadVendor" in content:
        print("[web-patch] Lazy vendor extraction already present in main.js")
        return content, False

    patched = content
    changed = False
    vendor_dir = os.path.join(out_dir, "vendor")

    helper_code = (
        'function _agVendorUrl(rel){'
        'var url="./generated/vendor/"+rel;'
        'if(typeof document!=="undefined"){'
        'var s=document.querySelector(\'script[src*="/generated/main/main-00.js"]\');'
        'if(s&&s.src){var i=s.src.indexOf("/generated/main/");'
        'if(i!==-1){var q=s.src.indexOf("?",i);url=s.src.slice(0,i)+"/generated/vendor/"+rel+(q!==-1?s.src.slice(q):"")}}}'
        'return url}'
        'function _agLoadVendor(rel){'
        'if(typeof document==="undefined"||typeof XMLHttpRequest==="undefined")return;'
        'var x=new XMLHttpRequest();x.open("GET",_agVendorUrl(rel),!1);x.send(null);'
        'if(x.status>=200&&x.status<400&&x.responseText){(0,eval)(x.responseText)}'
        'else{throw Error("Failed to load vendor "+rel+": "+x.status)}}'
        '(function(){'
        'var _agVendorPrefetched=Object.create(null);'
        'function _agPreloadVendor(rel){'
        'if(_agVendorPrefetched[rel]||typeof document==="undefined")return;'
        '_agVendorPrefetched[rel]=1;'
        'try{var p=document.head||document.documentElement;if(!p)return;'
        'var l=document.createElement("link");l.rel="prefetch";l.as="script";l.href=_agVendorUrl(rel);p.appendChild(l)}catch(_){}}'
        'globalThis.__agPreloadVendor=_agPreloadVendor;'
        '})();'
    )

    # 1. ELK.js IIFE
    elk_tail_m = re.search(rf'\(function\(\)\{{\}}\)\.call\(globalThis\);\s*var\s+({IDENT_RE})=globalThis\.ELK\.default;', patched)
    if elk_tail_m:
        l4d_var = elk_tail_m.group(1)
        elk_iife_end = elk_tail_m.start()
        elk_iife_start = patched.rfind('(function(){(function(hc){(typeof window!=="undefined"?window:', 0, elk_iife_end)
        if elk_iife_start != -1 and (elk_iife_end - elk_iife_start) > 100_000:
            elk_src = patched[elk_iife_start:elk_iife_end]
            n4d_re = re.compile(rf'(new\s+){re.escape(l4d_var)}\b')
            n4d_window_start = elk_tail_m.end()
            n4d_window_end = min(len(patched), n4d_window_start + 3000)
            n4d_sub, n4d_cnt = n4d_re.subn(r'\g<1>(_agEnsureElk())', patched[n4d_window_start:n4d_window_end])
            if n4d_cnt >= 1:
                os.makedirs(vendor_dir, exist_ok=True)
                with open(os.path.join(vendor_dir, "elk.js"), "w", encoding="utf-8") as vf:
                    vf.write(elk_src)
                elk_stub = (
                    f'var {l4d_var}=null;function _agEnsureElk(){{'
                    f'if(!{l4d_var}){{if(!globalThis.ELK)_agLoadVendor("elk.js");{l4d_var}=globalThis.ELK.default}}return {l4d_var}}}'
                )
                patched = (
                    patched[:elk_iife_start]
                    + elk_stub
                    + n4d_sub
                    + patched[n4d_window_end:]
                )
                changed = True
                print(f"[web-patch] Extracted lazy vendor/elk.js ({len(elk_src)} bytes, var={l4d_var})")

    # 2. KaTeX IIFE
    katex_tail_m = re.search(rf'var\s+({IDENT_RE})=globalThis\.katex;', patched)
    if katex_tail_m:
        kne_var = katex_tail_m.group(1)
        katex_iife_end = katex_tail_m.start()
        katex_iife_start = patched.rfind('(function(){(function(hc,Ge){hc.katex=Ge()})', 0, katex_iife_end)
        if katex_iife_start != -1 and (katex_iife_end - katex_iife_start) > 50_000:
            katex_src = patched[katex_iife_start:katex_iife_end]
            os.makedirs(vendor_dir, exist_ok=True)
            with open(os.path.join(vendor_dir, "katex.js"), "w", encoding="utf-8") as vf:
                vf.write(katex_src)
            katex_stub = (
                f'function _agEnsureKatex(){{if(!globalThis.katex)_agLoadVendor("katex.js");return globalThis.katex}}'
                f'var {kne_var}={{render:function(){{var _k=_agEnsureKatex();return _k.render.apply(_k,arguments)}},'
                f'renderToString:function(){{var _k=_agEnsureKatex();return _k.renderToString.apply(_k,arguments)}}}};'
            )
            patched = patched[:katex_iife_start] + katex_stub + patched[katex_tail_m.end():]
            changed = True
            print(f"[web-patch] Extracted lazy vendor/katex.js ({len(katex_src)} bytes, var={kne_var})")

    if changed:
        strict_m = re.match(r'''^(['"]use strict['"];\s*)''', patched)
        if strict_m:
            patched = strict_m.group(1) + helper_code + "\n" + patched[strict_m.end():]
        else:
            patched = helper_code + "\n" + patched
    return patched, changed


def _gate_reduced_motion_on_no_animations(content):
    """Honor html.no-animations in reduced-motion hooks (kills per-word <span> streaming explosion)."""
    if "_agNoAnim" in content:
        print("[web-patch] Reduced-motion no-animations gate already present in main.js")
        return content, False

    patched = content
    changed = False
    helper = 'function _agNoAnim(){return typeof document!=="undefined"&&!!document.documentElement&&document.documentElement.classList.contains("no-animations")}'

    sp_re = re.compile(rf'function\s+({IDENT_RE})\(\)\{{return\s+({IDENT_RE})\("\(prefers-reduced-motion: reduce\)"\)\?\.matches\?\?!1\}}')
    sp_matches = _find_in_windows(patched, "(prefers-reduced-motion: reduce)", sp_re, 80, 120)
    if len(sp_matches) == 1:
        sm = sp_matches[0]
        fn, gya_fn = sm.groups()
        repl = f'{helper}function {fn}(){{return _agNoAnim()||({gya_fn}("(prefers-reduced-motion: reduce)")?.matches??!1)}}'
        patched = patched[: sm.start()] + repl + patched[sm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: Sp reduced-motion match count={len(sp_matches)}; skipping.", file=sys.stderr)

    snap_old = 'getSnapshot:()=>(c??gya(a))?.matches??!1'
    if snap_old in patched and patched.count(snap_old) == 1:
        snap_new = 'getSnapshot:()=>(a==="(prefers-reduced-motion: reduce)"&&_agNoAnim())||((c??gya(a))?.matches??!1)'
        patched = patched.replace(snap_old, snap_new, 1)
        changed = True
    else:
        jya_re = re.compile(rf'getSnapshot:\(\)=>\(({IDENT_RE})\?\?({IDENT_RE})\(({IDENT_RE})\)\)\?\.matches\?\?!1')
        jm = _find_in_windows(patched, "getSnapshot:()=>", jya_re, 20, 100)
        if len(jm) == 1:
            c_v, gya_v, a_v = jm[0].groups()
            repl = f'getSnapshot:()=>({a_v}==="(prefers-reduced-motion: reduce)"&&_agNoAnim())||(({c_v}??{gya_v}({a_v}))?.matches??!1)'
            patched = patched[: jm[0].start()] + repl + patched[jm[0].end() :]
            changed = True

    if changed:
        print("[web-patch] Patched reduced-motion gate for html.no-animations in main.js")
    return patched, changed


def _optimize_code_highlighting(content):
    """Add 64-entry LRU cache to Dye(Prism.tokenize) and throttle/virtualize streaming CodeBlock (WLb)."""
    if "_agTokLru" in content:
        print("[web-patch] Code highlighting cache/throttle already present in main.js")
        return content, False

    patched = content
    changed = False

    # 1. Wrap const/var Dye=nda("tokenize",Fye); with bounded LRU cache
    dye_re = re.compile(rf'(?:const|var)\s+({IDENT_RE})=({IDENT_RE})\("tokenize",({IDENT_RE})\);')
    dye_matches = _find_in_windows(patched, '("tokenize",', dye_re, 40, 40)
    if len(dye_matches) == 1:
        dm = dye_matches[0]
        dye_fn, nda_fn, fye_fn = dm.groups()
        dye_repl = (
            f'const _agTokLru=new Map,_agTokRaw={nda_fn}("tokenize",{fye_fn});'
            f'const {dye_fn}=(a,b)=>{{if(!a||a.length>262144)return _agTokRaw(a,b);'
            f'var k=String(b||"")+"\\0"+a,hit=_agTokLru.get(k);'
            f'if(hit!==void 0){{_agTokLru.delete(k);_agTokLru.set(k,hit);return hit}}'
            f'var res=_agTokRaw(a,b);'
            f'if(_agTokLru.size>=64){{var ok=_agTokLru.keys().next().value;ok!==void 0&&_agTokLru.delete(ok)}}'
            f'_agTokLru.set(k,res);return res}};'
            f'typeof window!=="undefined"&&window.addEventListener("agy:memory-trim",()=>{{_agTokLru.clear()}});'
        )
        patched = patched[: dm.start()] + dye_repl + patched[dm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: Dye tokenize match count={len(dye_matches)}; skipping LRU.", file=sys.stderr)

    # 2. Throttle rapid streaming CodeBlock re-tokenizations (>512 chars within 320ms) + auto-virtualize >80 lines
    wlb_re = re.compile(
        rf'var\s+({IDENT_RE})=\(0,({IDENT_RE})\.forwardRef\)\(\(\{{tokenizationService:({IDENT_RE}),languageId:({IDENT_RE}),code:({IDENT_RE}),'
        rf'lineNumbers:({IDENT_RE}),highlightRange:({IDENT_RE}),virtualize:({IDENT_RE}),lineNumberOffset:({IDENT_RE})=0\}},({IDENT_RE})\)=>\{{\s*'
        rf'var\s+\[({IDENT_RE}),({IDENT_RE})\]=\(0,\2\.useState\)\(null\),'
        rf'({IDENT_RE})=\(0,\2\.useMemo\)\(\(\)=>\3\.getTokensForContent\(\{{content:\5,language:\4\}}\),\[\3,\5,\4\]\),'
        rf'({IDENT_RE})=\(0,\2\.useMemo\)\(\(\)=>\13 instanceof Promise\?\11\?\?\[\]:\13,\[\13,\11\]\);'
        rf'\(0,\2\.useEffect\)\(\(\)=>\{{\s*if\(\13 instanceof Promise\)\{{var\s+({IDENT_RE})=!0;\13\.then\(({IDENT_RE})=>\{{\15&&\12\(\16\)\}}\);return\(\)=>\{{\15=!1\}}\}}\}},\[\13\]\);'
        rf'var\s+({IDENT_RE})=\(0,\2\.useContext\)\(({IDENT_RE})\),({IDENT_RE})=\(0,\2\.useRef\)\(null\),({IDENT_RE})=!!\8,'
    )
    wlb_matches = _find_in_windows(patched, "tokenizationService:", wlb_re, 100, 620)
    if len(wlb_matches) == 1:
        wm = wlb_matches[0]
        (wlb_fn, react_id, svc, lang, code, line_nums, hi_range, virt, offset, ref_arg,
         l_st, m_set, n_tok, p_lines, z_flag, a_arg, q_ctx, xl_ctx, r_ref, u_virt) = wm.groups()
        wlb_repl = (
            f'var {wlb_fn}=(0,{react_id}.forwardRef)(({{tokenizationService:{svc},languageId:{lang},code:{code},'
            f'lineNumbers:{line_nums},highlightRange:{hi_range},virtualize:{virt},lineNumberOffset:{offset}=0}},{ref_arg})=>{{'
            f'var [{l_st},{m_set}]=(0,{react_id}.useState)(null),'
            f'[_agRev,_agSetRev]=(0,{react_id}.useState)(0),'
            f'_agPrev=(0,{react_id}.useRef)(null),'
            f'{n_tok}=(0,{react_id}.useMemo)(()=>{{'
            f'var _pv=_agPrev.current,_now=typeof performance!=="undefined"?performance.now():Date.now();'
            f'if(_pv&&typeof {code}==="string"&&{code}.length>512&&{lang}===_pv.lang&&{code}.startsWith(_pv.code)&&(_now-_pv.fullAt)<320){{'
            f'var _suf={code}.slice(_pv.code.length).split("\\n"),_out=_pv.lines.slice();'
            f'if(_out.length&&_suf.length){{var _el=_out[_out.length-1];if(_el&&Array.isArray(_el.tokens)){{var _tk=_el.tokens.slice();_suf[0]&&_tk.push({{text:_suf[0],type:""}});_out[_out.length-1]=Object.assign({{}},_el,{{tokens:_tk}})}}}}'
            f'for(var _si=1;_si<_suf.length;_si++)_out.push({{lineNumber:_out.length+1,tokens:_suf[_si]?[{{text:_suf[_si],type:""}}]:[]}});'
            f'return _out}}'
            f'var _res={svc}.getTokensForContent({{content:{code},language:{lang}}});'
            f'if(!(_res instanceof Promise))_agPrev.current={{lang:{lang},code:{code},lines:_res,fullAt:_now}};'
            f'return _res}},[{svc},{code},{lang},_agRev]),'
            f'{p_lines}=(0,{react_id}.useMemo)(()=>{n_tok} instanceof Promise?{l_st}??[]:{n_tok},[{n_tok},{l_st}]);'
            f'(0,{react_id}.useEffect)(()=>{{if(!globalThis.Prism&&globalThis.__agLazy&&typeof globalThis.__agLazy.ensurePrism==="function"){{globalThis.__agLazy.ensurePrism();var _onPr=()=>_agSetRev(_x=>_x+1);typeof window!=="undefined"&&window.addEventListener("agy:prism-ready",_onPr,{{once:!0}});return()=>{{typeof window!=="undefined"&&window.removeEventListener("agy:prism-ready",_onPr)}}}}}},[]);'
            f'(0,{react_id}.useEffect)(()=>{{if({n_tok} instanceof Promise){{var {z_flag}=!0;{n_tok}.then({a_arg}=>{{if({z_flag}){{_agPrev.current={{lang:{lang},code:{code},lines:{a_arg},fullAt:typeof performance!=="undefined"?performance.now():Date.now()}};{m_set}({a_arg})}}}});return()=>{{{z_flag}=!1}}}}'
            f'if(_agPrev.current&&_agPrev.current.code!=={code}){{var _tm=setTimeout(()=>_agSetRev(_x=>_x+1),320);return()=>clearTimeout(_tm)}}}},[{n_tok},{code},{lang}]);'
            f'var {q_ctx}=(0,{react_id}.useContext)({xl_ctx}),{r_ref}=(0,{react_id}.useRef)(null),{u_virt}=!!{virt}||{p_lines}.length>80,'
        )
        patched = patched[: wm.start()] + wlb_repl + patched[wm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: WLb CodeBlock match count={len(wlb_matches)}; skipping throttle.", file=sys.stderr)

    if changed:
        print("[web-patch] Patched CodeBlock LRU cache, streaming throttle & virtualization in main.js")
    return patched, changed


def _optimize_markdown_slug_effect(content):
    """Add dependency array and empty-query fast-skip to CustomMarkdown heading slug useLayoutEffect."""
    if "var _agSlugs=" in content:
        print("[web-patch] CustomMarkdown slug useLayoutEffect already optimized in main.js")
        return content, False

    pat = re.compile(
        rf'\(0,({IDENT_RE})\.useLayoutEffect\)\(\(\)=>\{{\s*'
        rf'if\(({IDENT_RE})&&!({IDENT_RE})&&({IDENT_RE})\.current\)\{{'
        rf'var\s+({IDENT_RE})=\4\.current;\s*let\s+({IDENT_RE})=new\s+Map;'
        rf'for\(let\s+({IDENT_RE})\s+of\s+\5\.querySelectorAll\("\[data-slug-base\]"\)\)\{{'
        rf'if\(\7\.closest\("\[data-markdown-root\]"\)\!==\5\)continue;'
        rf'var\s+({IDENT_RE})=\7\.getAttribute\("data-slug-base"\)\?\?"";'
        rf'\8=`user-content-\$\{{({IDENT_RE})\(\6,\s*\8\)\}}`;\s*\7\.id!==\8&&\(\7\.id=\8\)\}}\}}\}}(?:,\s*\[(?P<deps>[^\]]+)\])?\);'
    )
    matches = _find_in_windows(content, "[data-slug-base]", pat, 180, 260)
    if len(matches) != 1:
        print(f"[web-patch] WARNING: CustomMarkdown useLayoutEffect match count={len(matches)}; skipping.", file=sys.stderr)
        return content, False

    m = matches[0]
    react_id, ba_v, s_v, ca_v, za_v, ta_v, el_v, na_v, psb_fn = m.groups()[:9]
    deps = m.group("deps") or f"{ba_v},{s_v}"
    repl = (
        f'(0,{react_id}.useLayoutEffect)(()=>{{'
        f'if({ba_v}&&!{s_v}&&{ca_v}.current){{'
        f'var {za_v}={ca_v}.current,_agSlugs={za_v}.querySelectorAll("[data-slug-base]");'
        f'if(!_agSlugs.length)return;'
        f'let {ta_v}=new Map;'
        f'for(let {el_v} of _agSlugs){{'
        f'if({el_v}.closest("[data-markdown-root]")!=={za_v})continue;'
        f'var {na_v}={el_v}.getAttribute("data-slug-base")??"";'
        f'{na_v}=`user-content-${{{psb_fn}({ta_v},{na_v})}}`;'
        f'{el_v}.id!=={na_v}&&({el_v}.id={na_v})}}}}}},[{deps}]);'
    )
    print("[web-patch] Patched CustomMarkdown slug useLayoutEffect deps in main.js")
    return content[: m.start()] + repl + content[m.end() :], True


def _disable_hidden_overlay_scrollbar_and_mask(content):
    """Short-circuit hidden desktop OverlayScrollbar (wW) and overridden AutoScroll maskImage."""
    if "_agSkipOverlayScrollbar" in content:
        print("[web-patch] OverlayScrollbar & AutoScroll mask skip already present in main.js")
        return content, False

    patched = content
    changed = False

    ww_re = re.compile(
        rf'(?:var\s+|,)({IDENT_RE})=({IDENT_RE})\.memo\(function\(\{{viewportRef:({IDENT_RE}),orientation:({IDENT_RE})="vertical",'
        rf'hideDelayMs:({IDENT_RE}),floating:({IDENT_RE}),contentRef:({IDENT_RE}),(?:portalContainer:{IDENT_RE},)?style:({IDENT_RE})\}}\)\{{'
    )
    ww_matches = _find_in_windows(patched, 'hideDelayMs:', ww_re, 160, 160)
    if len(ww_matches) == 1:
        wm = ww_matches[0]
        repl = wm.group(0) + 'void "_agSkipOverlayScrollbar";if(typeof window!=="undefined"&&window.BASE_UI_ANIMATIONS_DISABLED)return null;'
        patched = patched[: wm.start()] + repl + patched[wm.end() :]
        changed = True
    else:
        print(f"[web-patch] WARNING: wW OverlayScrollbar match count={len(ww_matches)}; skipping.", file=sys.stderr)

    yqd_re = re.compile(
        rf'\(0,({IDENT_RE})\.useEffect\)\(\(\)=>\{{\s*var\s+({IDENT_RE})=({IDENT_RE})\.current,({IDENT_RE})=({IDENT_RE})>0\?\5:0;'
        rf'if\(\(({IDENT_RE})\|\|\4!==0\)&&\2\)\{{var\s+({IDENT_RE}),({IDENT_RE})=({IDENT_RE})=>\{{\9!==\7&&\(\7=\9,\2\.style\.maskImage=\9,\2\.style\.webkitMaskImage=\9\)\}}'
    )
    yqd_matches = _find_in_windows(patched, "webkitMaskImage", yqd_re, 220, 40)
    if len(yqd_matches) != 1:
        yqd_re2 = re.compile(
            rf'\(0,({IDENT_RE})\.useEffect\)\(\(\)=>\{{(?:\s*)var\s+({IDENT_RE})=({IDENT_RE})\.current,[^\n;]{{0,200}};'
            rf'if\([^\n{{]{{0,120}}\)\{{?[^\n]{{0,240}}\2\.style\.maskImage=({IDENT_RE}),\2\.style\.webkitMaskImage=\4\)\}}'
        )
        yqd_matches = _find_in_windows(patched, "webkitMaskImage", yqd_re2, 360, 40)
    if len(yqd_matches) == 1:
        ym = yqd_matches[0]
        react_id = ym.group(1)
        head = f'(0,{react_id}.useEffect)(()=>{{if(typeof window!=="undefined"&&window.BASE_UI_ANIMATIONS_DISABLED)return;'
        old_head = f'(0,{react_id}.useEffect)(()=>{{'
        if ym.group(0).startswith(old_head):
            repl = head + ym.group(0)[len(old_head):]
            patched = patched[: ym.start()] + repl + patched[ym.end() :]
            changed = True
    else:
        print(f"[web-patch] WARNING: AutoScroll maskImage match count={len(yqd_matches)}; skipping.", file=sys.stderr)

    if changed:
        print("[web-patch] Disabled hidden OverlayScrollbar & AutoScroll maskImage in main.js")
    return patched, changed


def _find_call_end(text, open_paren_idx):
    """Return index after the matching ')' for text[open_paren_idx] == '(', or -1."""
    if open_paren_idx < 0 or open_paren_idx >= len(text) or text[open_paren_idx] != "(":
        return -1
    depth = 0
    quote = None
    escaped = False
    i = open_paren_idx
    n = len(text)
    while i < n:
        ch = text[i]
        if quote is not None:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == quote:
                quote = None
        else:
            if ch in ("'", '"', "`"):
                quote = ch
            elif ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    return i + 1
        i += 1
    return -1


def _expose_android_features(content):
    """Enable standalone-compatible features gated away from Web / Web.Mobile."""
    changed = False

    content, n_gated = re.subn(
        r'(geminiApiKeys:\{feature:\{enabled:!1\},\s*applyAll:\[\{runtimeGating:\{host:\[([A-Za-z0-9_$]+)\.Electron)\]\}(,feature:\{enabled:!0\}\}\])',
        r'\1,\2.Web,\2.Web.Mobile]}\3',
        content,
    )
    content, n_plain = re.subn(
        r'geminiApiKeys:\{feature:\{enabled:!1\}\}',
        'geminiApiKeys:{feature:{enabled:!0}}',
        content,
    )
    if n_gated or n_plain:
        print(f"[web-patch] Exposed geminiApiKeys feature for Web/Mobile (gated={n_gated}, plain={n_plain})")
        changed = True

    if "window.Android.relaunchApp" not in content:
        content, n = re.subn(
            r'(function [A-Za-z0-9_$]+\(\{isActive:[A-Za-z0-9_$]+,flushDraftRef:[A-Za-z0-9_$]+\}\)\{[^;]{0,200}?=)([A-Za-z0-9_$]+)\(\)\.get\("electronNativeFeature"\)\?\.relaunchApp',
            r'\1\2().get("electronNativeFeature")?.relaunchApp??(typeof window!=="undefined"&&window.Android&&typeof window.Android.relaunchApp==="function"?()=>window.Android.relaunchApp(window.__AG_NATIVE_BRIDGE_TOKEN__||""):void 0)',
            content,
            count=1,
        )
        if n:
            print("[web-patch] Bridged Android relaunchApp for Gemini API Key Relaunch button")
            changed = True

    content, n = re.subn(
        r'(holidayFrost:\{feature:\{enabled:!1,ignoreDate:!1\},\s*applyAll:\[\{runtimeGating:\{host:\[([A-Za-z0-9_$]+)\.Web\.Desktop),(\2\.Electron\],customFlag:"enable-holiday-frost"\},feature:\{enabled:!0\}\},\{runtimeGating:\{host:\[\2\.Web\.Desktop),(\2\.Electron\],customFlag:"enable-holiday-frost-ignore-date"\})',
        r'\1,\2.Web.Mobile,\3,\2.Web.Mobile,\4',
        content,
        count=1,
    )
    if n:
        print("[web-patch] Exposed holidayFrost (Seasonal touches) for Web.Mobile")
        changed = True

    content, n = re.subn(
        r'settingsSearch:\{feature:\{enabled:!(?:1|0)\},\s*applyAll:\[\{runtimeGating:\{customFlag:"enable-settings-search"\},feature:\{enabled:!0\}\}\],\s*important:\[\{runtimeGating:\{host:\[([A-Za-z0-9_$]+)\.Extension\]\},feature:null\},\s*\{runtimeGating:\{host:\[\1\.Web\.Mobile\],viewportWidthCohort:\["narrow"\]\},feature:null\}\s*\]\}',
        r'settingsSearch:{feature:{enabled:!0},applyAll:[{runtimeGating:{customFlag:"enable-settings-search"},feature:{enabled:!0}}],important:[{runtimeGating:{host:[\1.Extension]},feature:null}]}',
        content,
        count=1,
    )
    if n:
        print("[web-patch] Enabled settingsSearch for mobile and web")
        changed = True

    content, n = re.subn(
        r'(diffComputation:\{feature:[A-Za-z0-9_$]+,\s*applyFirst:\[\{runtimeGating:\{host:\[([A-Za-z0-9_$]+)\.Web\.Desktop),(\2\.Electron\]\},\s*get feature\(\))',
        r'\1,\2.Web.Mobile,\3',
        content,
        count=1,
    )
    if n:
        print("[web-patch] Exposed diffComputation worker for Web.Mobile")
        changed = True

    content, n = re.subn(
        r'(fileTokenization:\{feature:null,\s*applyAll:\[\{runtimeGating:\{customFlag:"enable-enhanced-file-viewer",\s*host:\[([A-Za-z0-9_$]+)\.Web\.Desktop),(\2\.Electron\]\},\s*get feature\(\))',
        r'\1,\2.Web.Mobile,\3',
        content,
        count=1,
    )
    if n:
        print("[web-patch] Exposed fileTokenization for Web.Mobile")
        changed = True

    return content, changed


def _inject_mobile_settings_search(content):
    """Render the settings search combobox at the top of the mobile Settings root view."""
    if "_agSs" in content:
        print("[web-patch] Mobile settings search already present")
        return content, False

    ss_idx = content.find('"data-settings-search"')
    if ss_idx == -1:
        print("[web-patch] WARNING: settings search input anchor not found; skipping mobile settings search", file=sys.stderr)
        return content, False
    pec_win = content[max(0, ss_idx - 2500):ss_idx]
    pec_matches = re.findall(
        r'function ([A-Za-z0-9_$]+)\(\{screens:[A-Za-z0-9_$]+,query:[A-Za-z0-9_$]+,onQueryChange:[A-Za-z0-9_$]+\}\)\{',
        pec_win,
    )
    if not pec_matches:
        print("[web-patch] WARNING: settings search component not found; skipping mobile settings search", file=sys.stderr)
        return content, False
    pec_fn = pec_matches[-1]

    content, n_pec_sig = re.subn(
        rf'(function {re.escape(pec_fn)}\(\{{screens:[A-Za-z0-9_$]+,query:[A-Za-z0-9_$]+,onQueryChange:[A-Za-z0-9_$]+)(\}}\)\{{)',
        r'\1,mobile:_agMob\2',
        content,
        count=1,
    )
    if n_pec_sig:
        content = content.replace(
            'className:"sticky top-0 bg-sidebar px-2 pt-3 pb-1"',
            'className:_agMob?"sticky top-0 z-10 bg-background px-4 pt-2 pb-2":"sticky top-0 bg-sidebar px-2 pt-3 pb-1"',
            1,
        )
        content = content.replace(
            'className:"agy-field focus-within-ring relative flex items-center h-8 rounded-lg bg-sidebar-muted border border-border"',
            'className:_agMob?"agy-field focus-within-ring relative flex items-center h-9 rounded-lg bg-muted border border-border":"agy-field focus-within-ring relative flex items-center h-8 rounded-lg bg-sidebar-muted border border-border"',
            1,
        )
        _row_cls = '"mx-2 px-2 py-1 rounded-lg cursor-pointer flex flex-col scroll-mt-14",'
        _row_idx = content.find(_row_cls)
        if _row_idx != -1:
            _row_win = content[max(0, _row_idx - 32):_row_idx + len(_row_cls)]
            _row_new, _rn = re.subn(
                r'([A-Za-z0-9_$]+)\("mx-2 px-2 py-1 rounded-lg cursor-pointer flex flex-col scroll-mt-14",',
                r'\1(_agMob?"mx-4 px-3 py-2 rounded-lg cursor-pointer flex flex-col scroll-mt-14":"mx-2 px-2 py-1 rounded-lg cursor-pointer flex flex-col scroll-mt-14",',
                _row_win,
                count=1,
            )
            if _rn:
                content = content[:max(0, _row_idx - 32)] + _row_new + content[_row_idx + len(_row_cls):]

    uac_idx = content.find('text:"Settings"')
    if uac_idx == -1:
        uac_idx = content.find('.setHost,className:"relative h-full w-full overflow-hidden"')
    if uac_idx == -1:
        print("[web-patch] WARNING: mobile Settings root anchor not found", file=sys.stderr)
        return content, False
    win_start = max(0, uac_idx - 1200)
    win_end = min(len(content), uac_idx + 1200)
    win = content[win_start:win_end]

    m1 = re.search(
        r'([A-Za-z0-9_$]+)(?:\(\))?\.settings\.isScreenVisible\("Provide Feedback"\);?'
        r'(?:[A-Za-z0-9_$]+=[A-Za-z0-9_$]+\.get\("settings"\)\?\.navHeading;)?'
        r'(?:var\s+)?\{sharedNavItems:([A-Za-z0-9_$]+),globalScreens:[A-Za-z0-9_$]+,workspaces:[A-Za-z0-9_$]+,showWorkspacesSection:[A-Za-z0-9_$]+\}=[A-Za-z0-9_$]+\(\),'
        r'(?:[A-Za-z0-9_$]+=\2\.filter\([^)]+\),[A-Za-z0-9_$]+=[A-Za-z0-9_$]+\([^)]+\),)?'
        r'([A-Za-z0-9_$]+)=(\[\.\.\.[A-Za-z0-9_$]+[^\n;]+\])[,;]',
        win,
    )
    m2 = re.search(
        r'return ([A-Za-z0-9_$]+)\.createElement\("div",\{ref:([A-Za-z0-9_$]+)\.setHost,className:"relative h-full w-full overflow-hidden"\},'
        r'\1\.createElement\(([A-Za-z0-9_$]+),\{offset:-[A-Za-z0-9_$]+,active:[A-Za-z0-9_$]+,depth:0,footer:(.*?)\},'
        r'(?:\([^)]+\)&&)?(\1\.createElement\([A-Za-z0-9_$]+,\{text:(?:"Settings"|[A-Za-z0-9_$? ]+)(?:,breakWords:[^}]+)?\}\))',
        win,
        re.DOTALL,
    )
    if not m1 or not m2:
        print("[web-patch] WARNING: mobile Settings component pattern not matched", file=sys.stderr)
        return content, False

    xk_var, shared_var, screens_var, screens_expr = m1.groups()
    # Core 2.43.1 reassigns `q = q.includes(...)` and `q = t === 0` before render,
    # so spreading `...q` throws `TypeError: q is not iterable`.
    if re.search(rf'\b{re.escape(screens_var)}=(?!\s*=)', win[m1.end():m2.start()]):
        screens_spread = screens_expr
    else:
        screens_spread = screens_var
    xk_call = f"{xk_var}()" if f"{xk_var}().settings" in m1.group(0) else xk_var
    # Core 2.42.0 reassigns `d = d.get("settings")?.navHeading;` right after
    # `d = qk()`, so calling `d.get(...)` later crashes with TypeError.
    if f"{xk_var}={xk_var}.get(" in m1.group(0):
        getter_m = re.search(rf'\b{re.escape(xk_var)}=([A-Za-z0-9_$]+)\(\),', win[:m1.start() + 30])
        if getter_m:
            xk_call = f"{getter_m.group(1)}()"
    react_id, _, fgb_comp, footer_expr, settings_hdr = m2.groups()

    fgb_call_start = m2.start() + m2.group(0).find(f'{react_id}.createElement({fgb_comp},')
    open_paren = fgb_call_start + len(f'{react_id}.createElement')
    close_paren = _find_call_end(win, open_paren)
    if close_paren == -1:
        print("[web-patch] WARNING: mobile Settings depth-0 panel closing paren not found", file=sys.stderr)
        return content, False

    hdr_rel = m2.start(5)
    body_children = win[hdr_rel:close_paren]

    hooks = (
        f'var _agSs={xk_call}?.get?.("settingsSearch")?.enabled??!1,'
        f'[_agSq,_agSetSq]=(0,{react_id}.useState)(""),'
        f'_agSb=_agSq.trim()!=="";'
    )
    rest_children = body_children[len(settings_hdr):].lstrip(",")
    search_ui = (
        f'{settings_hdr},'
        f'_agSs&&{react_id}.createElement({pec_fn},'
        f'{{screens:[...({shared_var}.includes("Account")?["Account"]:[]),...{screens_spread}],'
        f'query:_agSq,onQueryChange:_agSetSq,mobile:!0}}),'
        f'!_agSb&&{react_id}.createElement({react_id}.Fragment,null,{rest_children})'
    )

    footer_start = m2.start(4)
    new_win = (
        win[:m2.start()]
        + hooks
        + win[m2.start():footer_start]
        + f'_agSb?void 0:({footer_expr})'
        + win[m2.end(4):hdr_rel]
        + search_ui
        + win[close_paren:]
    )
    content = content[:win_start] + new_win + content[win_end:]
    print("[web-patch] Injected Settings Search (PEc) into mobile Settings root view")
    return content, True


def _patch_error_boundary_ui(content):
    """Make TanStack Router's fallback error boundary safe-area aware, expanded, and logged."""
    if "data-agy-error-boundary" in content:
        print("[web-patch] Error boundary UI patch already present")
        return content, False

    pattern = re.compile(
        r'function (' + IDENT_RE + r')\(\{error:(' + IDENT_RE + r')\}\)\{'
        r'var\s*\[(' + IDENT_RE + r'),(' + IDENT_RE + r')\]=(' + IDENT_RE + r')\.useState\(!1\);'
        r'return \5\.createElement\("div",\{style:\{padding:"\.5rem",maxWidth:"100%"\}\},'
        r'\5\.createElement\("div",\{style:\{display:"flex",alignItems:"center",gap:"\.5rem"\}\},'
        r'\5\.createElement\("strong",\{style:\{fontSize:"1rem"\}\},"Something went wrong!"\),'
        r'\5\.createElement\("button",\{style:\{[^}]*\},onClick:\(\)=>\4\([^)]+\)\},\3\?"Hide Error":"Show Error"\)\),'
        r'\5\.createElement\("div",\s*\{style:\{height:"\.25rem"\}\}\),'
        r'\3\?\5\.createElement\("div",null,\5\.createElement\("pre",\{style:\{[^}]*\}\},\2\.message\?\5\.createElement\("code",null,\2\.message\):null\)\):null\)\}',
        re.DOTALL,
    )
    matches = list(pattern.finditer(content))
    if len(matches) != 1:
        print(
            f"[web-patch] WARNING: expected 1 ErrorBoundary fallback match, got {len(matches)}; skipping.",
            file=sys.stderr,
        )
        return content, False

    m = matches[0]
    fn_name, err_var, show_var, set_show_var, react_id = m.groups()
    btn_style = (
        '{appearance:"none",fontSize:".8rem",border:"1px solid currentColor",'
        'padding:".35rem .65rem",fontWeight:"600",borderRadius:".375rem",'
        'background:"transparent",color:"inherit",cursor:"pointer"}'
    )
    replacement = (
        f'function {fn_name}({{error:{err_var}}}){{'
        f'var [{show_var},{set_show_var}]={react_id}.useState(!0),'
        f'[_agCp,_agSetCp]={react_id}.useState(!1),'
        f'_agTxt=({err_var}&&({err_var}.stack||{err_var}.message))?String({err_var}.stack||{err_var}.message):String({err_var}||"Unknown error");'
        f'{react_id}.useEffect(()=>{{try{{window.__agLastUiError=_agTxt;console.error("[ErrorBoundary] "+_agTxt)}}catch(_){{}}}},[_agTxt]);'
        f'var _agCopy=()=>{{try{{if(navigator.clipboard&&navigator.clipboard.writeText){{navigator.clipboard.writeText(_agTxt).then(()=>_agSetCp(!0)).catch(()=>{{}});return}}'
        f'var _t=document.createElement("textarea");_t.value=_agTxt;document.body.appendChild(_t);_t.select();document.execCommand("copy");_t.remove();_agSetCp(!0)}}catch(_){{}}}};'
        f'return {react_id}.createElement("div",{{"data-agy-error-boundary":"1",style:{{boxSizing:"border-box",height:"100%",maxHeight:"100%",overflow:"auto",maxWidth:"100%",'
        f'padding:"calc(var(--agy-safe-top, env(safe-area-inset-top, 0px)) + 16px) max(16px, var(--agy-safe-right, env(safe-area-inset-right, 0px))) calc(var(--agy-safe-bottom, env(safe-area-inset-bottom, 0px)) + 16px) max(16px, var(--agy-safe-left, env(safe-area-inset-left, 0px)))",'
        f'background:"var(--bg-main,#0b0d12)",color:"var(--text-primary,#f1f5f9)"}}}},'
        f'{react_id}.createElement("div",{{style:{{display:"flex",flexWrap:"wrap",alignItems:"center",gap:".5rem"}}}},'
        f'{react_id}.createElement("strong",{{style:{{fontSize:"1rem",marginRight:".25rem"}}}},"Something went wrong!"),'
        f'{react_id}.createElement("button",{{style:{btn_style},onClick:()=>{set_show_var}(_d=>!_d)}},{show_var}?"Hide Error":"Show Error"),'
        f'{react_id}.createElement("button",{{style:{btn_style},onClick:_agCopy}},_agCp?"Copied":"Copy"),'
        f'{react_id}.createElement("button",{{style:{btn_style},onClick:()=>window.location.reload()}},"Reload")),'
        f'{show_var}?{react_id}.createElement("pre",{{style:{{marginTop:".75rem",fontSize:".75rem",lineHeight:"1.4",border:"1px solid #ef4444",borderRadius:".375rem",padding:".75rem",color:"#ef4444",background:"rgba(239,68,68,.08)",overflow:"auto",whiteSpace:"pre-wrap",wordBreak:"break-word"}}}},'
        f'{react_id}.createElement("code",null,_agTxt)):null)}}'
    )
    patched = content[:m.start()] + replacement + content[m.end():]
    print(f"[web-patch] Patched ErrorBoundary UI ({fn_name}, react={react_id})")
    return patched, True


def patch_main(file_path):
    if not os.path.isfile(file_path):
        print(f"[web-patch] file not found: {file_path}", file=sys.stderr)
        return False

    with open(file_path, "r", encoding="utf-8") as f:
        content = f.read()

    patched = content
    any_changed = False
    for fn in (
        _inject_desktop_mode,
        _inject_m3_expressive,
        _inject_account_switcher,
        _inject_any_file_attachments,
        _disable_desktop_sandbox,
        _inject_terminal_swipe_ignore,
        _inject_swipe_dom_perf,
        _force_plugin_auth_redirect_mode,
        _inject_external_models,
        _keep_customizations_in_settings,
        _accelerate_mendel_boot_refresh,
        _fix_stop_button_already_stopped,
        _fix_spurious_signout_on_resume,
        _hoist_pr_markdown_styles,
        _optimize_scroll_distance,
        _optimize_pagination_and_scroll_anchor,
        _inject_token_coalescing,
        _patch_agent_state_caret_css,
        _inject_store_lru_caches,
        _unlock_generative_ui,
        _patch_voice_audio_worklet_blob,
        _patch_voice_abort_error_message,
        _patch_voice_left_home_race,
        _patch_voice_dictation_no_aec,
        _inject_quota_telemetry,
        _optimize_protobuf_boot,
        _gate_reduced_motion_on_no_animations,
        _optimize_code_highlighting,
        _optimize_markdown_slug_effect,
        _disable_hidden_overlay_scrollbar_and_mask,
        _expose_android_features,
        _inject_mobile_settings_search,
        _patch_error_boundary_ui,
    ):
        patched, did = fn(patched)
        any_changed = any_changed or did

    target_dir = os.path.dirname(os.path.abspath(file_path))
    patched, did_vendors = _extract_lazy_vendors(patched, target_dir)
    any_changed = any_changed or did_vendors

    if not any_changed:
        return True

    tmp_path = None
    try:
        fd, tmp_path = tempfile.mkstemp(prefix=".patch_main_", suffix=".js", dir=target_dir)
        with os.fdopen(fd, "w", encoding="utf-8") as tmp_f:
            tmp_f.write(patched)

        ok, msg = _verify_js_syntax(tmp_path)
        if not ok:
            print(
                f"[web-patch] WARNING: patched main.js failed syntax check ({msg}); "
                "keeping unpatched copy (mobile_bridge.js provides resilient fallback controls).",
                file=sys.stderr,
            )
            os.remove(tmp_path)
            tmp_path = None
            return True

        os.replace(tmp_path, file_path)
        tmp_path = None
    finally:
        if tmp_path and os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass

    print(f"[web-patch] Saved patched main.js ({msg})")
    return True


if __name__ == "__main__":
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "main.js")
    if not patch_main(path):
        sys.exit(1)
