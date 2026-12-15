use crate::gateway::{resolve_prefix_and_home, GatewayClient, PrefixHome};
use crate::mcp::{make_text_result, serve_stdio, truncate_utf8_bytes, McpServer};
use serde_json::{json, Map, Value};
use std::io::Read;
use std::os::unix::io::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const SERVER_NAME: &str = "android-device";
const SERVER_VERSION: &str = "1.0.0";
const MAX_CMD_OUTPUT_BYTES: usize = 64 * 1024;
static REQ_SEQ: AtomicU64 = AtomicU64::new(1);

pub struct AndroidMcp {
    ph: PrefixHome,
    client: GatewayClient,
}

impl AndroidMcp {
    pub fn new() -> Self {
        let ph = resolve_prefix_and_home();
        let client = GatewayClient::new(ph.home.clone());
        Self { ph, client }
    }

    fn rish_bin(&self) -> PathBuf {
        if let Ok(ov) = std::env::var("AGY_RISH_BIN") {
            let t = ov.trim();
            if !t.is_empty() {
                return PathBuf::from(t);
            }
        }
        let cand = self.ph.prefix.join("bin").join("rish");
        if cand.is_file() {
            cand
        } else {
            PathBuf::from("rish")
        }
    }
}

fn gen_req_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = REQ_SEQ.fetch_add(1, Ordering::Relaxed);
    format!("req_{:012x}", (nanos ^ (seq as u128)) & 0xffff_ffff_ffff)
}

fn is_ok(v: &Value) -> bool {
    v.get("ok").and_then(Value::as_bool) == Some(true)
}

fn url_encode(s: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(s.len());
    for &b in s.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0xF) as usize] as char);
        }
    }
    out
}

fn set_nonblocking(fd: libc::c_int) {
    unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        if flags >= 0 {
            let _ = libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }
}

fn drain_nonblocking<R: Read>(reader: &mut R, buf: &mut Vec<u8>, eof: &mut bool, cap: usize) {
    let mut tmp = [0u8; 4096];
    loop {
        match reader.read(&mut tmp) {
            Ok(0) => {
                *eof = true;
                break;
            }
            Ok(n) => {
                if buf.len() < cap {
                    let take = (cap - buf.len()).min(n);
                    buf.extend_from_slice(&tmp[..take]);
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => {
                *eof = true;
                break;
            }
        }
    }
}

fn run_with_timeout(mut cmd: Command, timeout: Duration) -> Result<(i32, String, String), String> {
    cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
    unsafe {
        cmd.pre_exec(|| {
            crate::cpu_tune::reset_child_priority();
            Ok(())
        });
    }
    let mut child = cmd.spawn().map_err(|e| format!("spawn failed: {e}"))?;
    let mut stdout = child.stdout.take();
    let mut stderr = child.stderr.take();
    if let Some(ref s) = stdout {
        set_nonblocking(s.as_raw_fd());
    }
    if let Some(ref s) = stderr {
        set_nonblocking(s.as_raw_fd());
    }

    let cap = MAX_CMD_OUTPUT_BYTES + 1024;
    let mut out_buf = Vec::new();
    let mut err_buf = Vec::new();
    let mut out_eof = stdout.is_none();
    let mut err_eof = stderr.is_none();
    let deadline = Instant::now() + timeout;

    while !out_eof || !err_eof {
        if let Some(ref mut s) = stdout {
            if !out_eof {
                drain_nonblocking(s, &mut out_buf, &mut out_eof, cap);
            }
        }
        if let Some(ref mut s) = stderr {
            if !err_eof {
                drain_nonblocking(s, &mut err_buf, &mut err_eof, cap);
            }
        }
        if out_eof && err_eof {
            break;
        }
        let now = Instant::now();
        if now >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err("timed out".to_string());
        }
        let rem_ms = (deadline - now).as_millis().clamp(1, 200) as libc::c_int;
        let mut pfds = [
            libc::pollfd {
                fd: if !out_eof { stdout.as_ref().map(|s| s.as_raw_fd()).unwrap_or(-1) } else { -1 },
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: if !err_eof { stderr.as_ref().map(|s| s.as_raw_fd()).unwrap_or(-1) } else { -1 },
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        unsafe {
            libc::poll(pfds.as_mut_ptr(), 2, rem_ms);
        }
    }

    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                let code = status.code().unwrap_or(1);
                let out = String::from_utf8_lossy(&out_buf).into_owned();
                let err = String::from_utf8_lossy(&err_buf).into_owned();
                return Ok((code, out, err));
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err("timed out".to_string());
                }
                std::thread::sleep(Duration::from_millis(5));
            }
            Err(e) => return Err(format!("wait error: {e}")),
        }
    }
}

impl McpServer for AndroidMcp {
    fn name(&self) -> &'static str {
        SERVER_NAME
    }
    fn version(&self) -> &'static str {
        SERVER_VERSION
    }
    fn tools(&self) -> Value {
        json!([
            {"name":"android_device_info","description":"Query live Android device telemetry including battery percentage, charging status, active network type, free internal storage (MB), and free memory (MB).","inputSchema":{"type":"object","properties":{},"additionalProperties":false}},
            {"name":"android_notify","description":"Post, update, or cancel an Android notification. Supports progress bars, channels (agy_tasks, agy_alerts, agy_subagents), one-flag tool approval preset (Approve / Deny / Deny w/ Comment inline reply), and custom interactive RemoteInput action buttons.","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["post","cancel"],"default":"post"},"type":{"type":"string","enum":["default","tool_approval","subagent"]},"approval":{"type":"boolean"},"title":{"type":"string"},"message":{"type":"string"},"tag":{"type":"string"},"id":{"type":"integer"},"channel":{"type":"string","enum":["agy_tasks","agy_alerts","agy_subagents"]},"progress":{"type":"integer","minimum":0},"max":{"type":"integer","minimum":1,"default":100},"indeterminate":{"type":"boolean"},"ongoing":{"type":"boolean"},"request_id":{"type":"string"},"reply_label":{"type":"string"},"cascade_id":{"type":"string"},"interaction_id":{"type":"string"},"subagent_id":{"type":"string"},"actions":{"type":"array","items":{"type":"object","properties":{"id":{"type":"string"},"label":{"type":"string"},"remote_input":{"type":"boolean"},"reply_label":{"type":"string"}},"required":["id","label"]}},"callback_url":{"type":"string"}},"additionalProperties":false}},
            {"name":"android_wait_approval","description":"Wait for the user to tap an interactive action button (Approve, Deny, or Deny w/ Comment inline reply) on an Android notification posted with android_notify. Returns decision and optional comment.","inputSchema":{"type":"object","properties":{"request_id":{"type":"string"},"timeout_sec":{"type":"number","minimum":1,"maximum":300,"default":60},"poll_interval_ms":{"type":"integer","minimum":200,"maximum":5000,"default":1000}},"required":["request_id"],"additionalProperties":false}},
            {"name":"android_subagent_notify","description":"Post, update, complete, or cancel a subagent/swarm progress notification in the low-buzz agy_subagents channel with an optional Cancel button wired to CancelCascadeInvocation.","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["post","cancel","done"],"default":"post"},"subagent_id":{"type":"string"},"cascade_id":{"type":"string"},"role":{"type":"string"},"title":{"type":"string"},"message":{"type":"string"},"progress":{"type":"integer","minimum":0},"max":{"type":"integer","minimum":1,"default":100},"indeterminate":{"type":"boolean"},"ongoing":{"type":"boolean"},"cancellable":{"type":"boolean","default":true},"request_id":{"type":"string"},"callback_url":{"type":"string"},"tag":{"type":"string"},"id":{"type":"integer"}},"additionalProperties":false}},
            {"name":"android_voice_service","description":"Control the Android VoiceForegroundService (background microphone/audio focus, speakerphone routing, and persistent voice notification with Mute/Stop controls).","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["start","stop","mute","unmute","toggle_mute","status"]},"status_text":{"type":"string"},"speakerphone":{"type":"boolean"}},"required":["action"],"additionalProperties":false}},
            {"name":"android_clipboard_get","description":"Read the current plain text contents of the Android system clipboard.","inputSchema":{"type":"object","properties":{},"additionalProperties":false}},
            {"name":"android_clipboard_set","description":"Copy plain text to the Android system clipboard.","inputSchema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"],"additionalProperties":false}},
            {"name":"android_toast","description":"Show a brief Android Toast overlay message on screen.","inputSchema":{"type":"object","properties":{"message":{"type":"string"},"duration":{"type":"string","enum":["short","long"],"default":"short"}},"required":["message"],"additionalProperties":false}},
            {"name":"android_vibrate","description":"Trigger haptic vibration on the Android device.","inputSchema":{"type":"object","properties":{"duration_ms":{"type":"integer","minimum":10,"maximum":5000,"default":100}},"additionalProperties":false}},
            {"name":"android_torch","description":"Turn the Android camera flashlight (torch) on or off.","inputSchema":{"type":"object","properties":{"enabled":{"type":"boolean"}},"required":["enabled"],"additionalProperties":false}},
            {"name":"android_shizuku_exec","description":"Execute an elevated ADB shell command (uid=2000) via Shizuku rish (e.g. logcat, pm, am, dumpsys, screencap). Requires Shizuku service running.","inputSchema":{"type":"object","properties":{"command":{"type":"string"},"timeout_sec":{"type":"integer","minimum":1,"maximum":300,"default":30}},"required":["command"],"additionalProperties":false}},
            {"name":"android_browser_automate","description":"Control an isolated headless Android WebView for web scraping, UI testing, DOM interaction, JS evaluation, console inspection, and PNG screenshots. Call with action='close' when finished to release WebView memory.","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["navigate","eval","click","type","get_text","screenshot","console_logs","close"]},"url":{"type":"string"},"script":{"type":"string"},"selector":{"type":"string"},"text":{"type":"string"},"clear":{"type":"boolean"},"max_chars":{"type":"integer","minimum":100,"maximum":200000},"path":{"type":"string"},"timeout_ms":{"type":"integer","minimum":1000,"maximum":60000},"width":{"type":"integer","minimum":320,"maximum":2160},"height":{"type":"integer","minimum":320,"maximum":3840}},"required":["action"],"additionalProperties":false}},
            {"name":"android_schedule_task","description":"Manage autonomous background cron, delay, interval, file/GitHub/battery watcher tasks in agy-daemon (supports real AI prompts and shell commands).","inputSchema":{"type":"object","properties":{"action":{"type":"string","enum":["add","list","pause","resume","remove","run_now","status"]},"id":{"type":"string"},"name":{"type":"string"},"prompt":{"type":"string"},"command":{"type":"string"},"project":{"type":"string"},"conversation_id":{"type":"string"},"delay":{"type":"string"},"interval":{"type":"string"},"cron":{"type":"string"},"watch_file":{"type":"string"},"github_pr":{"type":"string"},"github_issue":{"type":"string"},"battery_below":{"type":"integer","minimum":1,"maximum":99},"wake_app":{"type":"boolean"},"active_only":{"type":"boolean"}},"required":["action"],"additionalProperties":false}}
        ])
    }

    fn call_tool(&mut self, name: &str, args: &Value) -> Result<Value, String> {
        let res = match name {
            "android_device_info" => self.client.post_command("system_info", &json!({}), 35.0),
            "android_notify" => {
                let mut payload = Map::new();
                let action = args.get("action").and_then(Value::as_str).unwrap_or("post");
                payload.insert("action".to_string(), json!(action));
                for k in [
                    "type", "approval", "title", "message", "tag", "id", "channel",
                    "progress", "max", "indeterminate", "ongoing", "reply_label",
                    "cascade_id", "interaction_id", "subagent_id", "callback_url", "actions",
                ] {
                    if let Some(v) = args.get(k) {
                        if !v.is_null() {
                            payload.insert(k.to_string(), v.clone());
                        }
                    }
                }
                let needs_req_id = args.get("actions").map(|v| !v.is_null()).unwrap_or(false)
                    || args.get("approval").and_then(Value::as_bool) == Some(true)
                    || args.get("type").and_then(Value::as_str) == Some("tool_approval");
                let mut req_id = args
                    .get("request_id")
                    .and_then(Value::as_str)
                    .map(str::to_string);
                if needs_req_id && req_id.as_deref().unwrap_or("").is_empty() {
                    req_id = Some(gen_req_id());
                }
                if let Some(ref rid) = req_id {
                    payload.insert("request_id".to_string(), json!(rid));
                }
                let mut resp = self.client.post_command("notify", &Value::Object(payload), 35.0);
                if let Some(rid) = req_id {
                    if let Some(obj) = resp.as_object_mut() {
                        obj.entry("request_id".to_string()).or_insert_with(|| json!(rid));
                    }
                }
                resp
            }
            "android_wait_approval" => {
                let req_id = args.get("request_id").and_then(Value::as_str).unwrap_or("").trim();
                if req_id.is_empty() {
                    json!({"ok":false,"error":"request_id is required"})
                } else {
                    let timeout_sec = args.get("timeout_sec").and_then(Value::as_f64).unwrap_or(60.0).clamp(1.0, 300.0);
                    let poll_ms = args.get("poll_interval_ms").and_then(Value::as_i64).unwrap_or(1000).clamp(200, 5000);
                    let deadline = Instant::now() + Duration::from_secs_f64(timeout_sec);
                    let encoded = url_encode(req_id);
                    loop {
                        let rem_ms = deadline.saturating_duration_since(Instant::now()).as_millis() as i64;
                        let wait_ms = if rem_ms > 0 { poll_ms.min(rem_ms) } else { 0 };
                        let http_to = ((wait_ms as f64) / 1000.0 + 5.0).max(10.0);
                        let poll_start = Instant::now();
                        let mut resp = self.client.post_command("approval_poll", &json!({"id":req_id,"wait_ms":wait_ms}), http_to);
                        if !is_ok(&resp)
                            && resp.get("error").and_then(Value::as_str).unwrap_or("").to_ascii_lowercase().contains("unknown command")
                        {
                            resp = self.client.get_json(&format!("/gateway/approval?id={encoded}&wait_ms={wait_ms}"), http_to);
                        }
                        if !is_ok(&resp) {
                            break resp;
                        }
                        let status = resp.get("status").and_then(Value::as_str).unwrap_or("pending").to_ascii_lowercase();
                        let decision = resp.get("decision");
                        let has_dec = decision.map(|v| !v.is_null() && v.as_str() != Some("")).unwrap_or(false);
                        if status == "decided" || has_dec {
                            let mut out = json!({
                                "ok": true,
                                "id": req_id,
                                "status": "decided",
                                "decision": decision.cloned().unwrap_or(Value::Null),
                                "comment": resp.get("comment").cloned().unwrap_or(Value::Null),
                                "decided_at": resp.get("decided_at").cloned().unwrap_or(Value::Null),
                            });
                            for k in ["cascade_id", "interaction_id", "subagent_id"] {
                                if let Some(v) = resp.get(k) {
                                    if !v.is_null() {
                                        out[k] = v.clone();
                                    }
                                }
                            }
                            break out;
                        }
                        let now = Instant::now();
                        if now >= deadline {
                            break json!({"ok":true,"id":req_id,"status":"timeout","decision":null,"comment":null});
                        }
                        let elapsed = poll_start.elapsed();
                        let min_long_poll = Duration::from_millis((wait_ms / 2).max(1) as u64);
                        if elapsed < min_long_poll {
                            let rem = deadline - now;
                            std::thread::sleep(rem.min(Duration::from_millis(150)));
                        }
                    }
                }
            }
            "android_subagent_notify" => {
                let mut payload = Map::new();
                let action = args.get("action").and_then(Value::as_str).unwrap_or("post");
                payload.insert("action".to_string(), json!(action));
                for k in [
                    "subagent_id", "cascade_id", "role", "title", "message",
                    "progress", "max", "indeterminate", "ongoing", "cancellable",
                    "request_id", "callback_url", "tag", "id",
                ] {
                    if let Some(v) = args.get(k) {
                        if !v.is_null() {
                            payload.insert(k.to_string(), v.clone());
                        }
                    }
                }
                self.client.post_command("subagent_notify", &Value::Object(payload), 35.0)
            }
            "android_voice_service" => {
                let action = args.get("action").and_then(Value::as_str).unwrap_or("").trim();
                if action.is_empty() {
                    json!({"ok":false,"error":"action is required"})
                } else {
                    let mut payload = json!({"action":action});
                    if let Some(st) = args.get("status_text").filter(|v| !v.is_null()) {
                        payload["status_text"] = st.clone();
                    }
                    if let Some(sp) = args.get("speakerphone").filter(|v| !v.is_null()) {
                        payload["speakerphone"] = sp.clone();
                    }
                    let resp = self.client.post_command("voice_service", &payload, 35.0);
                    if action == "status"
                        && !is_ok(&resp)
                        && resp.get("error").and_then(Value::as_str).unwrap_or("").to_ascii_lowercase().contains("unknown command")
                    {
                        self.client.get_json("/gateway/voice/status", 15.0)
                    } else {
                        resp
                    }
                }
            }
            "android_clipboard_get" => self.client.post_command("clipboard", &json!({"action":"get"}), 35.0),
            "android_clipboard_set" => match args.get("text").and_then(Value::as_str) {
                Some(t) => self.client.post_command("clipboard", &json!({"action":"set","text":t}), 35.0),
                None => json!({"ok":false,"error":"text is required"}),
            },
            "android_toast" => match args.get("message").and_then(Value::as_str) {
                Some(m) => {
                    let dur = args.get("duration").and_then(Value::as_str).unwrap_or("short");
                    self.client.post_command("toast", &json!({"message":m,"duration":dur}), 35.0)
                }
                None => json!({"ok":false,"error":"message is required"}),
            },
            "android_vibrate" => {
                let dur = args.get("duration_ms").and_then(Value::as_i64).unwrap_or(100).clamp(10, 5000);
                self.client.post_command("vibrate", &json!({"duration_ms":dur}), 35.0)
            }
            "android_torch" => match args.get("enabled").and_then(Value::as_bool) {
                Some(en) => {
                    let resp = self.client.post_command("torch", &json!({"enabled":en}), 35.0);
                    if !is_ok(&resp)
                        && resp.get("error").and_then(Value::as_str).unwrap_or("").to_ascii_lowercase().contains("unknown command")
                    {
                        let state = if en { "true" } else { "false" };
                        let mut cmd = Command::new(self.rish_bin());
                        cmd.arg("-c").arg(format!("am broadcast -a com.agy.ACTION_TORCH --ez enabled {state}"));
                        match run_with_timeout(cmd, Duration::from_secs(10)) {
                            Ok((code, out, err)) => json!({
                                "ok": code == 0,
                                "enabled": en,
                                "via": "broadcast_fallback",
                                "stdout": out.trim(),
                                "stderr": err.trim(),
                            }),
                            Err(e) => json!({"ok":false,"error":format!("torch fallback failed: {e}")}),
                        }
                    } else {
                        resp
                    }
                }
                None => json!({"ok":false,"error":"enabled boolean is required"}),
            },
            "android_shizuku_exec" => {
                let command = args.get("command").and_then(Value::as_str).unwrap_or("").trim();
                if command.is_empty() {
                    json!({"ok":false,"error":"command is required"})
                } else {
                    let timeout_sec = args.get("timeout_sec").and_then(Value::as_i64).unwrap_or(30).clamp(1, 300) as u64;
                    let rish = self.rish_bin();
                    let mut cmd = Command::new(&rish);
                    cmd.arg("-c").arg(command);
                    match run_with_timeout(cmd, Duration::from_secs(timeout_sec)) {
                        Ok((code, out, err)) => {
                            let stdout = truncate_utf8_bytes(&out, MAX_CMD_OUTPUT_BYTES);
                            let stderr = truncate_utf8_bytes(&err, MAX_CMD_OUTPUT_BYTES);
                            let mut out_json = json!({
                                "ok": code == 0,
                                "exit_code": code,
                                "stdout": stdout,
                                "stderr": stderr,
                            });
                            if code != 0 && format!("{stderr}{stdout}").to_ascii_lowercase().contains("server is not running") {
                                out_json["hint"] = json!("Shizuku service is not running on the device. Ask the user to start Shizuku.");
                            }
                            out_json
                        }
                        Err(e) if e == "timed out" => json!({"ok":false,"error":format!("Shizuku command timed out after {timeout_sec}s")}),
                        Err(e) => json!({"ok":false,"error":format!("Shizuku exec failed ({}): {e}", rish.display())}),
                    }
                }
            }
            "android_browser_automate" => {
                let action = args.get("action").and_then(Value::as_str).unwrap_or("").trim();
                if action.is_empty() {
                    json!({"ok":false,"error":"action is required"})
                } else {
                    let mut payload = Map::new();
                    payload.insert("action".to_string(), json!(action));
                    for k in ["url", "script", "selector", "text", "clear", "max_chars", "path", "timeout_ms", "width", "height"] {
                        if let Some(v) = args.get(k) {
                            if !v.is_null() {
                                payload.insert(k.to_string(), v.clone());
                            }
                        }
                    }
                    let http_to = args
                        .get("timeout_ms")
                        .and_then(Value::as_f64)
                        .map(|ms| (ms / 1000.0 + 10.0).max(35.0))
                        .unwrap_or(35.0);
                    self.client.post_command("browser_auto", &Value::Object(payload), http_to)
                }
            }
            "android_schedule_task" => {
                let action = args.get("action").and_then(Value::as_str).unwrap_or("").trim();
                let mut cli: Vec<String> = Vec::new();
                let mut valid = true;
                let mut err_msg = String::new();
                match action {
                    "status" => cli.push("status".to_string()),
                    "list" => {
                        cli.extend(["task".to_string(), "list".to_string(), "--json".to_string()]);
                        if args.get("active_only").and_then(Value::as_bool) == Some(true) {
                            cli.push("--active-only".to_string());
                        }
                    }
                    "pause" | "resume" | "remove" | "run_now" => {
                        let id = args.get("id").and_then(Value::as_str).unwrap_or("").trim();
                        if id.is_empty() {
                            valid = false;
                            err_msg = format!("id is required for action '{action}'");
                        } else {
                            let sub = if action == "run_now" { "run-now" } else { action };
                            cli.extend(["task".to_string(), sub.to_string(), id.to_string(), "--json".to_string()]);
                        }
                    }
                    "add" => {
                        cli.extend(["task".to_string(), "add".to_string(), "--json".to_string()]);
                        for (k, flag) in [
                            ("name", "--name"),
                            ("prompt", "--prompt"),
                            ("command", "--command"),
                            ("project", "--project"),
                            ("conversation_id", "--conversation-id"),
                            ("delay", "--delay"),
                            ("interval", "--interval"),
                            ("cron", "--cron"),
                            ("watch_file", "--watch-file"),
                            ("github_pr", "--github-pr"),
                            ("github_issue", "--github-issue"),
                            ("battery_below", "--battery-below"),
                        ] {
                            if let Some(v) = args.get(k).filter(|v| !v.is_null()) {
                                let s = match v {
                                    Value::String(st) => st.clone(),
                                    other => other.to_string(),
                                };
                                if !s.is_empty() {
                                    cli.push(flag.to_string());
                                    cli.push(s);
                                }
                            }
                        }
                        if args.get("wake_app").and_then(Value::as_bool) == Some(true) {
                            cli.push("--wake-app".to_string());
                        }
                    }
                    _ => {
                        valid = false;
                        err_msg = format!("unsupported action: {action}");
                    }
                }
                if !valid {
                    json!({"ok":false,"error":err_msg})
                } else {
                    let exe = std::env::current_exe().ok().filter(|p| p.is_file());
                    let daemon_bin = std::env::var("AGY_DAEMON_BIN")
                        .ok()
                        .filter(|s| !s.trim().is_empty())
                        .map(PathBuf::from);
                    let mut cmd = if let Some(db) = daemon_bin {
                        let mut c = Command::new(db);
                        c.args(&cli);
                        c
                    } else if let Some(me) = exe {
                        let mut c = Command::new(me);
                        c.arg("daemon").args(&cli);
                        c
                    } else {
                        let mut c = Command::new(self.ph.prefix.join("bin").join("agy-daemon"));
                        c.args(&cli);
                        c
                    };
                    cmd.env("PREFIX", &self.ph.prefix).env("HOME", &self.ph.home);
                    match run_with_timeout(cmd, Duration::from_secs(20)) {
                        Ok((code, out, err)) => {
                            let stdout = out.trim();
                            let stderr = err.trim();
                            let parsed = if !stdout.is_empty() {
                                serde_json::from_str::<Value>(stdout).ok()
                            } else {
                                None
                            };
                            if code != 0 {
                                let msg = parsed
                                    .as_ref()
                                    .and_then(|p| p.get("error"))
                                    .and_then(Value::as_str)
                                    .map(str::to_string)
                                    .or_else(|| if !stderr.is_empty() { Some(stderr.to_string()) } else { None })
                                    .or_else(|| if !stdout.is_empty() { Some(stdout.to_string()) } else { None })
                                    .unwrap_or_else(|| format!("agy-daemon exited with {code}"));
                                json!({"ok":false,"exit_code":code,"error":msg,"output":parsed.unwrap_or_else(|| json!(stdout))})
                            } else if let Some(p) = parsed {
                                if let Some(mut obj) = p.as_object().cloned() {
                                    let default_ok = obj.get("status").and_then(Value::as_str) != Some("error");
                                    obj.entry("ok".to_string()).or_insert_with(|| json!(default_ok));
                                    Value::Object(obj)
                                } else {
                                    json!({"ok":true,"tasks":p})
                                }
                            } else {
                                json!({"ok":true,"output":stdout})
                            }
                        }
                        Err(e) => json!({"ok":false,"error":format!("agy-daemon invocation failed: {e}")}),
                    }
                }
            }
            other => return Err(format!("Unknown tool: {other}")),
        };
        Ok(make_text_result(&res, !is_ok(&res)))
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
            println!("agy-mcp-android: MCP stdio server for native Android device tools.");
            return 0;
        }
    }
    let mut srv = AndroidMcp::new();
    serve_stdio(&mut srv)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mcp::handle_message;

    #[test]
    fn exposes_13_tools() {
        let mut srv = AndroidMcp::new();
        let list = handle_message(&mut srv, &json!({"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}})).unwrap();
        assert_eq!(list["result"]["tools"].as_array().unwrap().len(), 13);
    }

    #[test]
    fn run_with_timeout_drains_over_64k_without_deadlock() {
        let shell = if std::path::Path::new("/system/bin/sh").exists() { "/system/bin/sh" } else { "/bin/sh" };
        let mut cmd = Command::new(shell);
        cmd.args(["-c", "head -c 131072 /dev/zero | tr '\\0' 'x'"]);
        let (code, out, _) = run_with_timeout(cmd, Duration::from_secs(3)).expect("must not deadlock");
        assert_eq!(code, 0);
        assert!(out.len() >= MAX_CMD_OUTPUT_BYTES);
    }
}
