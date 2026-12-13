use crate::base64;
use crate::gateway::{resolve_prefix_and_home, GatewayClient};
use crate::mcp::{make_text_result, serve_stdio, McpServer};
use serde_json::{json, Value};
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, Instant};

const SERVER_NAME: &str = "chrome-devtools";
const SERVER_VERSION: &str = "1.0.0";
const MAX_INLINE_SCREENSHOT_BYTES: usize = 2 * 1024 * 1024;

const SNAPSHOT_JS: &str = r#"(function(verbose){
  var maxEls = verbose ? 300 : 160;
  var maxText = verbose ? 16000 : 8000;
  var selector = 'a[href],button,input,textarea,select,[role="button"],[role="link"],[role="textbox"],[role="tab"],[contenteditable="true"],h1,h2,h3';
  var nodes = document.querySelectorAll(selector);
  var items = [];
  var idx = 0;
  for (var i = 0; i < nodes.length && idx < maxEls; i++) {
    var el = nodes[i];
    var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
    if (rect && rect.width === 0 && rect.height === 0) continue;
    idx++;
    var uid = 'e' + idx;
    try { el.setAttribute('data-agy-uid', uid); } catch(e) {}
    var tag = (el.tagName || '').toLowerCase();
    var role = el.getAttribute('role') || (tag === 'a' ? 'link' : (tag === 'button' ? 'button' : (tag === 'textarea' ? 'textbox' : (tag === 'input' ? (el.type || 'textbox') : tag))));
    var label = (el.getAttribute('aria-label') || el.innerText || el.textContent || el.getAttribute('placeholder') || el.getAttribute('name') || el.value || '').replace(/\s+/g, ' ').trim().slice(0, 120);
    var entry = {uid: uid, role: role, tag: tag, label: label};
    if (tag === 'a' && el.href) entry.href = String(el.href).slice(0, 160);
    if ((tag === 'input' || tag === 'textarea' || tag === 'select') && el.value) entry.value = String(el.value).slice(0, 120);
    items.push(entry);
  }
  var bodyText = ((document.body && (document.body.innerText || document.body.textContent)) || '').replace(/\r\n/g, '\n').trim();
  var truncated = bodyText.length > maxText;
  if (truncated) bodyText = bodyText.slice(0, maxText);
  return {
    url: location.href,
    title: document.title || '',
    elements: items,
    text: bodyText,
    truncated: truncated
  };
})"#;

pub struct BrowserMcp {
    client: GatewayClient,
    open: bool,
    url: String,
    title: String,
}

impl BrowserMcp {
    pub fn new() -> Self {
        let ph = resolve_prefix_and_home();
        Self {
            client: GatewayClient::new(ph.home),
            open: false,
            url: "about:blank".to_string(),
            title: String::new(),
        }
    }

    fn sync_meta(&mut self, resp: &Value) {
        if resp.get("ok").and_then(Value::as_bool) == Some(true) {
            self.open = true;
            if let Some(u) = resp.get("url").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                self.url = u.to_string();
            }
            if let Some(t) = resp.get("title").and_then(Value::as_str) {
                self.title = t.to_string();
            }
        }
    }
}

fn css_escape_attr(val: &str) -> String {
    val.replace('\\', "\\\\").replace('"', "\\\"")
}

fn resolve_selector(args: &Value) -> String {
    let uid = args.get("uid").and_then(Value::as_str).unwrap_or("").trim();
    if !uid.is_empty() {
        return format!("[data-agy-uid=\"{}\"]", css_escape_attr(uid));
    }
    args.get("selector")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_string()
}

fn is_ok(v: &Value) -> bool {
    v.get("ok").and_then(Value::as_bool) == Some(true)
}

impl McpServer for BrowserMcp {
    fn name(&self) -> &'static str {
        SERVER_NAME
    }
    fn version(&self) -> &'static str {
        SERVER_VERSION
    }
    fn tools(&self) -> Value {
        json!([
            {"name":"list_pages","description":"List open pages in the Android headless WebView browser session.","inputSchema":{"type":"object","properties":{},"additionalProperties":true}},
            {"name":"new_page","description":"Open a URL in the Android WebView browser page (http/https only).","inputSchema":{"type":"object","properties":{"url":{"type":"string"},"timeout":{"type":"integer"},"width":{"type":"integer"},"height":{"type":"integer"}},"required":["url"],"additionalProperties":true}},
            {"name":"select_page","description":"Select the active page in the Android browser session.","inputSchema":{"type":"object","properties":{"pageId":{"type":"integer"},"pageIdx":{"type":"integer"}},"additionalProperties":true}},
            {"name":"close_page","description":"Close the Android WebView page and release browser memory.","inputSchema":{"type":"object","properties":{"pageId":{"type":"integer"}},"additionalProperties":true}},
            {"name":"navigate_page","description":"Navigate the active Android WebView page to a URL, or go back, forward, or reload.","inputSchema":{"type":"object","properties":{"type":{"type":"string","enum":["url","back","forward","reload"],"default":"url"},"url":{"type":"string"},"timeout":{"type":"integer"},"width":{"type":"integer"},"height":{"type":"integer"}},"additionalProperties":true}},
            {"name":"take_snapshot","description":"Capture a structured DOM/accessibility snapshot of the current page, assigning stable uid handles (e1, e2, ...) to interactive elements for click and fill.","inputSchema":{"type":"object","properties":{"verbose":{"type":"boolean"},"filePath":{"type":"string"}},"additionalProperties":true}},
            {"name":"take_screenshot","description":"Capture a PNG screenshot of the current Android WebView page.","inputSchema":{"type":"object","properties":{"filePath":{"type":"string"},"path":{"type":"string"},"fullPage":{"type":"boolean"},"includeBase64":{"type":"boolean","default":true}},"additionalProperties":true}},
            {"name":"click","description":"Click an element on the current page by snapshot uid (e.g. 'e1') or CSS selector.","inputSchema":{"type":"object","properties":{"uid":{"type":"string"},"selector":{"type":"string"}},"additionalProperties":true}},
            {"name":"fill","description":"Focus and fill an input, textarea, or contenteditable element by snapshot uid or CSS selector.","inputSchema":{"type":"object","properties":{"uid":{"type":"string"},"selector":{"type":"string"},"value":{"type":"string"},"text":{"type":"string"},"clear":{"type":"boolean","default":true}},"additionalProperties":true}},
            {"name":"press_key","description":"Dispatch a keyboard key press (e.g. 'Enter', 'Escape', 'Tab') to the active element.","inputSchema":{"type":"object","properties":{"key":{"type":"string"}},"required":["key"],"additionalProperties":true}},
            {"name":"evaluate_script","description":"Evaluate a JavaScript function or expression inside the active Android WebView page.","inputSchema":{"type":"object","properties":{"function":{"type":"string"},"script":{"type":"string"},"args":{"type":"array","items":{"type":"object"}}},"additionalProperties":true}},
            {"name":"list_console_messages","description":"Return buffered JavaScript console messages captured from the Android WebView.","inputSchema":{"type":"object","properties":{"types":{"type":"array","items":{"type":"string"}},"clear":{"type":"boolean","default":false}},"additionalProperties":true}},
            {"name":"wait_for","description":"Wait until specified text appears on the current page or timeout expires.","inputSchema":{"type":"object","properties":{"text":{"oneOf":[{"type":"string"},{"type":"array","items":{"type":"string"}}]},"timeout":{"type":"integer","default":10000}},"required":["text"],"additionalProperties":true}}
        ])
    }

    fn call_tool(&mut self, name: &str, args: &Value) -> Result<Value, String> {
        match name {
            "list_pages" => {
                let pages = if self.open {
                    let probe = self.client.post_command("browser_auto", &json!({"action":"get_text","max_chars":200}), 10.0);
                    if is_ok(&probe) {
                        self.sync_meta(&probe);
                    }
                    json!([{"pageId":1,"url":self.url,"title":self.title,"selected":true}])
                } else {
                    json!([])
                };
                Ok(make_text_result(&json!({"ok":true,"pages":pages}), false))
            }
            "new_page" => {
                let url = args.get("url").and_then(Value::as_str).unwrap_or("").trim();
                if url.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"url is required"}), true));
                }
                let nav_args = json!({
                    "type": "url",
                    "url": url,
                    "timeout": args.get("timeout"),
                    "width": args.get("width"),
                    "height": args.get("height"),
                });
                self.call_tool("navigate_page", &nav_args)
            }
            "select_page" => {
                let pid = args.get("pageId").or_else(|| args.get("pageIdx")).and_then(Value::as_i64).unwrap_or(1);
                if pid != 1 && self.open {
                    return Ok(make_text_result(&json!({"ok":false,"error":format!("Android WebView supports single active pageId=1 (got {pid})")}), true));
                }
                Ok(make_text_result(&json!({"ok":true,"pageId":1,"url":self.url,"title":self.title}), false))
            }
            "close_page" => {
                let resp = self.client.post_command("browser_auto", &json!({"action":"close"}), 15.0);
                if is_ok(&resp) {
                    self.open = false;
                    self.url = "about:blank".to_string();
                    self.title.clear();
                }
                Ok(make_text_result(&resp, !is_ok(&resp)))
            }
            "navigate_page" => {
                let nav_type = args.get("type").and_then(Value::as_str).unwrap_or("url").trim().to_ascii_lowercase();
                let timeout_ms = args.get("timeout").and_then(Value::as_f64);
                let http_timeout = timeout_ms.map(|ms| (ms / 1000.0 + 10.0).max(35.0)).unwrap_or(35.0);

                if matches!(nav_type.as_str(), "back" | "forward" | "reload") {
                    let js = match nav_type.as_str() {
                        "back" => "history.back(); location.href;",
                        "forward" => "history.forward(); location.href;",
                        _ => "location.reload(); location.href;",
                    };
                    let resp = self.client.post_command("browser_auto", &json!({"action":"eval","script":js}), http_timeout);
                    if !is_ok(&resp) {
                        return Ok(make_text_result(&resp, true));
                    }
                    std::thread::sleep(Duration::from_millis(500));
                    let meta = self.client.post_command("browser_auto", &json!({"action":"get_text","max_chars":200}), 10.0);
                    self.sync_meta(&meta);
                    return Ok(make_text_result(&json!({"ok":true,"pageId":1,"type":nav_type,"url":self.url,"title":self.title}), false));
                }

                let url = args.get("url").and_then(Value::as_str).unwrap_or("").trim();
                if url.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"url is required when type is 'url'"}), true));
                }
                let mut payload = json!({"action":"navigate","url":url});
                if let Some(ms) = args.get("timeout").and_then(Value::as_i64) {
                    payload["timeout_ms"] = json!(ms);
                }
                if let Some(w) = args.get("width").and_then(Value::as_i64) {
                    payload["width"] = json!(w);
                }
                if let Some(h) = args.get("height").and_then(Value::as_i64) {
                    payload["height"] = json!(h);
                }
                let mut resp = self.client.post_command("browser_auto", &payload, http_timeout);
                self.sync_meta(&resp);
                if is_ok(&resp) {
                    if let Some(obj) = resp.as_object_mut() {
                        obj.entry("pageId".to_string()).or_insert_with(|| json!(1));
                    }
                }
                Ok(make_text_result(&resp, !is_ok(&resp)))
            }
            "take_snapshot" => {
                let verbose = args.get("verbose").and_then(Value::as_bool).unwrap_or(false);
                let script = format!("{SNAPSHOT_JS}({});", if verbose { "true" } else { "false" });
                let resp = self.client.post_command("browser_auto", &json!({"action":"eval","script":script}), 20.0);
                if !is_ok(&resp) {
                    return Ok(make_text_result(&resp, true));
                }
                let snap = match resp.get("result") {
                    Some(Value::String(s)) => serde_json::from_str::<Value>(s).unwrap_or_else(|_| {
                        json!({"url":self.url,"title":self.title,"elements":[],"text":s})
                    }),
                    Some(v) if v.is_object() => v.clone(),
                    _ => return Ok(make_text_result(&json!({"ok":false,"error":"snapshot returned empty result"}), true)),
                };
                self.sync_meta(&json!({"ok":true,"url":snap.get("url"),"title":snap.get("title")}));

                let title = snap.get("title").and_then(Value::as_str).unwrap_or("");
                let url = snap.get("url").and_then(Value::as_str).unwrap_or("");
                let mut lines = vec![
                    format!("Page: {title} ({url})"),
                    String::new(),
                    "Interactive & Structural Elements:".to_string(),
                ];
                if let Some(els) = snap.get("elements").and_then(Value::as_array) {
                    for el in els {
                        let uid = el.get("uid").and_then(Value::as_str).unwrap_or("");
                        let role = el.get("role").or_else(|| el.get("tag")).and_then(Value::as_str).unwrap_or("node");
                        let mut parts = vec![format!("uid={uid}"), role.to_string()];
                        if let Some(lbl) = el.get("label").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                            parts.push(serde_json::to_string(lbl).unwrap_or_default());
                        }
                        if let Some(href) = el.get("href").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                            parts.push(format!("href={href}"));
                        }
                        if let Some(val) = el.get("value").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                            parts.push(format!("value={}", serde_json::to_string(val).unwrap_or_default()));
                        }
                        lines.push(format!("- {}", parts.join(" ")));
                    }
                }
                if let Some(bt) = snap.get("text").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                    lines.push(String::new());
                    lines.push("Page Text:".to_string());
                    lines.push(bt.to_string());
                    if snap.get("truncated").and_then(Value::as_bool) == Some(true) {
                        lines.push("...[truncated]".to_string());
                    }
                }
                let rendered = lines.join("\n");
                if let Some(fp) = args.get("filePath").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                    let p = PathBuf::from(fp);
                    if let Some(parent) = p.parent() {
                        let _ = fs::create_dir_all(parent);
                    }
                    if let Err(e) = fs::write(&p, &rendered) {
                        return Ok(make_text_result(&json!({"ok":false,"error":format!("failed writing snapshot file: {e}")}), true));
                    }
                    return Ok(make_text_result(&Value::String(format!("Saved snapshot to {fp}\n\n{rendered}")), false));
                }
                Ok(make_text_result(&Value::String(rendered), false))
            }
            "take_screenshot" => {
                let mut payload = json!({"action":"screenshot"});
                if let Some(p) = args.get("filePath").or_else(|| args.get("path")).and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                    payload["path"] = json!(p);
                }
                let resp = self.client.post_command("browser_auto", &payload, 25.0);
                if !is_ok(&resp) {
                    return Ok(make_text_result(&resp, true));
                }
                let mut content = vec![json!({"type":"text","text":serde_json::to_string_pretty(&resp).unwrap_or_default()})];
                let include_b64 = args.get("includeBase64").and_then(Value::as_bool).unwrap_or(true);
                if include_b64 {
                    if let Some(saved) = resp.get("path").and_then(Value::as_str) {
                        if let Ok(bytes) = fs::read(saved) {
                            if !bytes.is_empty() && bytes.len() <= MAX_INLINE_SCREENSHOT_BYTES {
                                content.push(json!({
                                    "type": "image",
                                    "data": base64::encode(&bytes),
                                    "mimeType": "image/png"
                                }));
                            }
                        }
                    }
                }
                Ok(json!({ "content": content, "isError": false }))
            }
            "click" => {
                let sel = resolve_selector(args);
                if sel.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"uid or selector is required"}), true));
                }
                let resp = self.client.post_command("browser_auto", &json!({"action":"click","selector":sel}), 15.0);
                Ok(make_text_result(&resp, !is_ok(&resp)))
            }
            "fill" => {
                let sel = resolve_selector(args);
                if sel.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"uid or selector is required"}), true));
                }
                let Some(val) = args.get("value").or_else(|| args.get("text")) else {
                    return Ok(make_text_result(&json!({"ok":false,"error":"value is required"}), true));
                };
                let text = match val {
                    Value::String(s) => s.clone(),
                    other => other.to_string(),
                };
                let clear = args.get("clear").and_then(Value::as_bool).unwrap_or(true);
                let resp = self.client.post_command("browser_auto", &json!({"action":"type","selector":sel,"text":text,"clear":clear}), 15.0);
                Ok(make_text_result(&resp, !is_ok(&resp)))
            }
            "press_key" => {
                let key = args.get("key").and_then(Value::as_str).unwrap_or("").trim();
                if key.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"key is required"}), true));
                }
                let key_json = serde_json::to_string(key).unwrap_or_else(|_| "\"\"".to_string());
                let script = format!(
                    "(function(k){{var el=document.activeElement||document.body||document.documentElement;if(!el)return {{ok:false,error:'no active element'}};var opts={{key:k,bubbles:true,cancelable:true}};el.dispatchEvent(new KeyboardEvent('keydown',opts));el.dispatchEvent(new KeyboardEvent('keypress',opts));el.dispatchEvent(new KeyboardEvent('keyup',opts));if(k==='Enter'&&el.form&&typeof el.form.requestSubmit==='function'){{try{{el.form.requestSubmit();}}catch(e){{}}}}return {{ok:true,key:k,tag:(el.tagName||'')}};}})({key_json});"
                );
                let resp = self.client.post_command("browser_auto", &json!({"action":"eval","script":script}), 15.0);
                Ok(make_text_result(&resp, !is_ok(&resp)))
            }
            "evaluate_script" => {
                let src = args
                    .get("function")
                    .or_else(|| args.get("script"))
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim();
                if src.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"function or script is required"}), true));
                }
                let mut js_args = Vec::new();
                if let Some(arr) = args.get("args").and_then(Value::as_array) {
                    for item in arr {
                        if let Some(uid) = item.get("uid").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                            let sel = format!("[data-agy-uid=\"{}\"]", css_escape_attr(uid));
                            js_args.push(format!("document.querySelector({})", serde_json::to_string(&sel).unwrap_or_default()));
                        } else {
                            js_args.push(serde_json::to_string(item).unwrap_or_else(|_| "null".to_string()));
                        }
                    }
                }
                let arg_list = js_args.join(", ");
                let wrapped = format!(
                    "(function(){{try{{var __fn=({src});return (typeof __fn==='function')?__fn({arg_list}):__fn;}}catch(__e){{try{{return (function(){{return ({src});}})();}}catch(__e2){{return {{__eval_error:String(__e2)}};}}}}}})();"
                );
                let resp = self.client.post_command("browser_auto", &json!({"action":"eval","script":wrapped}), 20.0);
                if !is_ok(&resp) {
                    return Ok(make_text_result(&resp, true));
                }
                if let Some(err) = resp.get("result").and_then(|r| r.get("__eval_error")).and_then(Value::as_str) {
                    return Ok(make_text_result(&json!({"ok":false,"error":err}), true));
                }
                Ok(make_text_result(&resp, false))
            }
            "list_console_messages" => {
                let clear = args.get("clear").and_then(Value::as_bool).unwrap_or(false);
                let resp = self.client.post_command("browser_auto", &json!({"action":"console_logs","clear":clear}), 15.0);
                if !is_ok(&resp) {
                    return Ok(make_text_result(&resp, true));
                }
                let mut logs = resp.get("logs").and_then(Value::as_array).cloned().unwrap_or_default();
                if let Some(types) = args.get("types").and_then(Value::as_array) {
                    let wanted: Vec<String> = types.iter().filter_map(Value::as_str).map(|s| s.to_ascii_lowercase()).collect();
                    if !wanted.is_empty() {
                        logs.retain(|entry| {
                            entry.get("level").and_then(Value::as_str)
                                .map(|l| wanted.iter().any(|w| w == &l.to_ascii_lowercase()))
                                .unwrap_or(false)
                        });
                    }
                }
                let count = logs.len();
                Ok(make_text_result(&json!({"ok":true,"messages":logs,"count":count}), false))
            }
            "wait_for" => {
                let needles: Vec<String> = match args.get("text") {
                    Some(Value::String(s)) if !s.is_empty() => vec![s.clone()],
                    Some(Value::Array(arr)) => arr.iter().filter_map(Value::as_str).filter(|s| !s.is_empty()).map(str::to_string).collect(),
                    _ => Vec::new(),
                };
                if needles.is_empty() {
                    return Ok(make_text_result(&json!({"ok":false,"error":"text is required"}), true));
                }
                let timeout_ms = args.get("timeout").and_then(Value::as_f64).unwrap_or(10000.0);
                let timeout_sec = (timeout_ms / 1000.0).clamp(0.5, 60.0);
                let deadline = Instant::now() + Duration::from_secs_f64(timeout_sec);
                let mut last_err: Option<String> = None;
                loop {
                    let resp = self.client.post_command("browser_auto", &json!({"action":"get_text","max_chars":32000}), 10.0);
                    if is_ok(&resp) {
                        self.sync_meta(&resp);
                        let hay = resp.get("text").and_then(Value::as_str).unwrap_or("");
                        for needle in &needles {
                            if hay.contains(needle) {
                                return Ok(make_text_result(&json!({
                                    "ok": true,
                                    "matched": needle,
                                    "url": resp.get("url").and_then(Value::as_str).unwrap_or(&self.url),
                                    "title": resp.get("title").and_then(Value::as_str).unwrap_or(&self.title),
                                }), false));
                            }
                        }
                    } else {
                        last_err = resp.get("error").and_then(Value::as_str).map(str::to_string);
                    }
                    let now = Instant::now();
                    if now >= deadline {
                        let suffix = last_err.map(|e| format!(" (last error: {e})")).unwrap_or_default();
                        return Ok(make_text_result(&json!({
                            "ok": false,
                            "error": format!("Timed out waiting for text {:?}{suffix}", needles)
                        }), true));
                    }
                    let rem = deadline - now;
                    std::thread::sleep(rem.min(Duration::from_millis(400)));
                }
            }
            other => Err(format!("Unknown tool: {other}")),
        }
    }
}

pub fn run(args: &[String]) -> i32 {
    crate::cpu_tune::apply_background_priority(6, true);
    if let Some(first) = args.first().map(String::as_str) {
        if first == "--version" || first == "-v" {
            println!("{SERVER_NAME} {SERVER_VERSION}");
            return 0;
        }
        if first == "--help" || first == "-h" {
            println!("agy-mcp-browser: Chrome DevTools-compatible MCP stdio server backed by Android WebView.");
            return 0;
        }
    }
    let mut srv = BrowserMcp::new();
    serve_stdio(&mut srv)
}
