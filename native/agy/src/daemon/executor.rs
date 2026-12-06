use crate::gateway::{resolve_prefix_and_home, GatewayClient, PrefixHome};
use serde_json::{json, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub const LANGUAGE_SERVER_SERVICE: &str = "exa.language_server_pb.LanguageServerService";
pub const CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT: i64 = 1;
const MAX_LOG_BYTES: u64 = 512 * 1024;

#[derive(Clone)]
pub struct DaemonPaths {
    pub ph: PrefixHome,
    pub config_dir: PathBuf,
    pub tasks_file: PathBuf,
    pub log_file: PathBuf,
    pub pid_file: PathBuf,
    pub lock_file: PathBuf,
    pub resolv_conf: PathBuf,
    pub brain_dir: PathBuf,
    pub app_id: String,
}

impl DaemonPaths {
    pub fn from_env() -> Self {
        let ph = resolve_prefix_and_home();
        let config_dir = ph.home.join(".gemini").join("antigravity-app").join("daemon");
        let app_id = std::env::var("AGY_APPLICATION_ID")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| std::env::var("RISH_APPLICATION_ID").ok().filter(|s| !s.trim().is_empty()))
            .unwrap_or_else(|| infer_app_id(&ph.prefix));
        Self {
            tasks_file: config_dir.join("tasks.json"),
            log_file: config_dir.join("daemon.log"),
            pid_file: config_dir.join("daemon.pid"),
            lock_file: config_dir.join("daemon.lock"),
            resolv_conf: ph.home.join("etc").join("resolv.conf"),
            brain_dir: ph.home.join(".gemini").join("antigravity-app").join("brain"),
            config_dir,
            ph,
            app_id,
        }
    }
}

fn infer_app_id(prefix: &Path) -> String {
    let Some(files_dir) = prefix.parent() else {
        return String::new();
    };
    if files_dir.file_name().and_then(|s| s.to_str()) != Some("files") {
        return String::new();
    }
    files_dir
        .parent()
        .and_then(|p| p.file_name())
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_string()
}

pub fn ensure_private_dir(dir: &Path) {
    let _ = fs::create_dir_all(dir);
    let _ = fs::set_permissions(dir, fs::Permissions::from_mode(0o700));
}

pub fn now_secs() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

pub fn redact_secrets(text: &str, extra: &[&str]) -> String {
    let mut s = text.to_string();
    for sec in extra {
        if !sec.is_empty() {
            s = s.replace(sec, "[REDACTED]");
        }
    }
    // Redact common bearer/token prefixes quickly without regex overhead on every log line.
    for prefix in ["ghp_", "github_pat_"] {
        while let Some(idx) = s.find(prefix) {
            let end = s[idx..]
                .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
                .map(|o| idx + o)
                .unwrap_or(s.len());
            s.replace_range(idx..end, "[REDACTED]");
        }
    }
    s
}

pub fn log_line(paths: &DaemonPaths, msg: &str) {
    let safe = redact_secrets(msg, &[]);
    let ts = format_utc_timestamp(now_secs() as u64);
    let formatted = format!("[{ts}] {safe}");
    println!("{formatted}");
    ensure_private_dir(&paths.config_dir);
    if let Ok(meta) = fs::metadata(&paths.log_file) {
        if meta.len() >= MAX_LOG_BYTES {
            let old = paths.config_dir.join("daemon.log.old");
            let _ = fs::remove_file(&old);
            let _ = fs::rename(&paths.log_file, &old);
        }
    }
    if let Ok(mut f) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(&paths.log_file)
    {
        let _ = writeln!(f, "{formatted}");
        let _ = fs::set_permissions(&paths.log_file, fs::Permissions::from_mode(0o600));
    }
}

fn format_utc_timestamp(secs: u64) -> String {
    unsafe {
        let t = secs as libc::time_t;
        let mut tm: libc::tm = std::mem::zeroed();
        libc::localtime_r(&t, &mut tm);
        format!(
            "{:04}-{:02}-{:02} {:02}:{:02}:{:02}",
            tm.tm_year + 1900,
            tm.tm_mon + 1,
            tm.tm_mday,
            tm.tm_hour,
            tm.tm_min,
            tm.tm_sec
        )
    }
}

pub fn load_tasks(paths: &DaemonPaths) -> Vec<Value> {
    let Ok(raw) = fs::read_to_string(&paths.tasks_file) else {
        return Vec::new();
    };
    match serde_json::from_str::<Value>(&raw) {
        Ok(Value::Array(arr)) => arr,
        _ => Vec::new(),
    }
}

pub fn save_tasks(paths: &DaemonPaths, tasks: &[Value]) {
    ensure_private_dir(&paths.config_dir);
    let tmp = paths.config_dir.join("tasks.json.tmp");
    if let Ok(mut f) = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&tmp)
    {
        let body = serde_json::to_string_pretty(tasks).unwrap_or_else(|_| "[]".to_string());
        if f.write_all(body.as_bytes()).is_ok() {
            let _ = f.flush();
            drop(f);
            let _ = fs::rename(&tmp, &paths.tasks_file);
            let _ = fs::set_permissions(&paths.tasks_file, fs::Permissions::from_mode(0o600));
        }
    }
}

pub fn notify(paths: &DaemonPaths, title: &str, message: &str, tag: Option<&str>, channel: Option<&str>, cascade_id: Option<&str>) -> bool {
    log_line(paths, &format!("Notification: {title} - {message}"));
    let resolved_tag = tag.unwrap_or("agy_task");
    let stable_id = (crc32fast::hash(resolved_tag.as_bytes()) & 0x7fff_ffff).max(1);
    let mut payload = json!({
        "action": "post",
        "tag": resolved_tag,
        "id": stable_id,
        "title": title,
        "message": message,
    });
    if let Some(ch) = channel.filter(|s| !s.is_empty()) {
        payload["channel"] = json!(ch);
    }
    if let Some(cid) = cascade_id.filter(|s| !s.is_empty()) {
        payload["cascade_id"] = json!(cid);
    }
    let mut client = GatewayClient::new(paths.ph.home.clone());
    let resp = client.post_command("notify", &payload, 3.0);
    resp.get("ok").and_then(Value::as_bool) == Some(true)
}

pub fn wake_antigravity_app(paths: &DaemonPaths) {
    if paths.app_id.is_empty() {
        return;
    }
    log_line(paths, "Waking Antigravity activity to foreground...");
    let rish = paths.ph.prefix.join("bin").join("rish");
    let cmd_str = format!(
        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p '{}'",
        paths.app_id.replace('\'', "'\"'\"'")
    );
    if rish.is_file() {
        let _ = Command::new(rish)
            .arg("-c")
            .arg(cmd_str)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    } else {
        let _ = Command::new("am")
            .args(["start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", &paths.app_id])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
}

fn load_core_state(paths: &DaemonPaths) -> Option<(String, String)> {
    let state_path = paths.ph.home.join("logs").join("core.state.json");
    let raw = fs::read_to_string(&state_path).ok()?;
    let val: Value = serde_json::from_str(&raw).ok()?;
    if val.get("ready").and_then(Value::as_bool) == Some(false) {
        return None;
    }
    let mut base_url = val
        .get("base_url")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .trim_end_matches('/')
        .to_string();
    if base_url.is_empty() {
        if let Some(p) = val.get("https_port").and_then(Value::as_u64) {
            base_url = format!("https://127.0.0.1:{p}");
        }
    }
    if base_url.is_empty() {
        return None;
    }
    let csrf = val
        .get("csrf_token")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    Some((base_url, csrf))
}

fn connect_rpc_call(paths: &DaemonPaths, base_url: &str, method: &str, payload: &Value, csrf: &str, timeout_sec: u64) -> Result<Value, String> {
    let url = format!("{}/{}/{}", base_url.trim_end_matches('/'), LANGUAGE_SERVER_SERVICE, method);
    let body = serde_json::to_string(payload).unwrap_or_else(|_| "{}".to_string());
    if url.starts_with("http://") {
        let agent = ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(timeout_sec))
            .max_idle_connections(0)
            .build();
        let mut req = agent
            .post(&url)
            .set("Content-Type", "application/json")
            .set("Connect-Protocol-Version", "1");
        if !csrf.is_empty() {
            req = req.set("x-codeium-csrf-token", csrf);
        }
        return match req.send_string(&body) {
            Ok(r) => {
                let txt = r.into_string().unwrap_or_default();
                Ok(serde_json::from_str(&txt).unwrap_or_else(|_| json!({})))
            }
            Err(ureq::Error::Status(c, r)) => Err(format!("ConnectRPC {method} HTTP {c}: {}", r.into_string().unwrap_or_default())),
            Err(ureq::Error::Transport(t)) => Err(format!("ConnectRPC {method} connection error: {t}")),
        };
    }

    // Loopback language_server uses an ephemeral self-signed cert; use curl -sk cleanly without extra TLS crates.
    let curl = paths.ph.prefix.join("bin").join("curl");
    let curl_bin = if curl.is_file() { curl } else { PathBuf::from("curl") };
    let mut cmd = Command::new(curl_bin);
    cmd.arg("-sS")
        .arg("-k")
        .arg("--max-time")
        .arg(timeout_sec.to_string())
        .arg("-X")
        .arg("POST")
        .arg(&url)
        .arg("-H")
        .arg("Content-Type: application/json")
        .arg("-H")
        .arg("Connect-Protocol-Version: 1");
    if !csrf.is_empty() {
        cmd.arg("-H").arg(format!("x-codeium-csrf-token: {csrf}"));
    }
    cmd.arg("--data-binary").arg("@-");
    cmd.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
    let mut child = cmd.spawn().map_err(|e| format!("ConnectRPC {method} curl spawn failed: {e}"))?;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(body.as_bytes());
    }
    let output = child.wait_with_output().map_err(|e| format!("ConnectRPC {method} wait failed: {e}"))?;
    if !output.status.success() {
        let err = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(format!("ConnectRPC {method} failed: {err}"));
    }
    let txt = String::from_utf8_lossy(&output.stdout).trim().to_string();
    Ok(if txt.is_empty() { json!({}) } else { serde_json::from_str(&txt).unwrap_or_else(|_| json!({})) })
}

pub fn execute_ai_prompt(paths: &DaemonPaths, prompt: &str, project: &str, convo_id: &str, timeout_sec: u64) -> Result<String, String> {
    let (base_url, csrf) = load_core_state(paths)
        .ok_or_else(|| "core server unavailable (core.state.json missing or not ready)".to_string())?;
    let rpc_timeout = timeout_sec.clamp(5, 120);
    let mut cascade_id = convo_id.trim().to_string();
    if cascade_id.is_empty() {
        let mut start_payload = json!({ "source": CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT });
        if !project.is_empty() {
            let uri = if project.starts_with("file://") {
                project.to_string()
            } else {
                format!("file://{}", fs::canonicalize(project).unwrap_or_else(|_| PathBuf::from(project)).display())
            };
            start_payload["workspaceUris"] = json!([uri]);
        }
        let start_resp = connect_rpc_call(paths, &base_url, "StartCascade", &start_payload, &csrf, rpc_timeout)?;
        cascade_id = start_resp
            .get("cascadeId")
            .or_else(|| start_resp.get("cascade_id"))
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_string();
        if cascade_id.is_empty() {
            return Err(format!("StartCascade did not return cascadeId: {start_resp}"));
        }
    }
    let send_payload = json!({
        "cascadeId": cascade_id,
        "items": [{ "text": prompt }],
    });
    connect_rpc_call(paths, &base_url, "SendUserCascadeMessage", &send_payload, &csrf, rpc_timeout)?;
    Ok(cascade_id)
}

pub struct TaskPool {
    paths: DaemonPaths,
    queue: Arc<(Mutex<std::collections::VecDeque<Value>>, Condvar)>,
    running: Arc<Mutex<std::collections::HashSet<String>>>,
    workers: Arc<Mutex<usize>>,
    tasks_lock: Arc<Mutex<()>>,
}

impl TaskPool {
    const MAX_WORKERS: usize = 2;
    const IDLE_TIMEOUT: Duration = Duration::from_secs(60);

    pub fn new(paths: DaemonPaths) -> Self {
        Self {
            paths,
            queue: Arc::new((Mutex::new(std::collections::VecDeque::<Value>::new()), Condvar::new())),
            running: Arc::new(Mutex::new(std::collections::HashSet::<String>::new())),
            workers: Arc::new(Mutex::new(0)),
            tasks_lock: Arc::new(Mutex::new(())),
        }
    }

    pub fn submit(&self, task: Value) {
        let id = task.get("id").and_then(Value::as_str).unwrap_or("unknown").to_string();
        if let Ok(mut r) = self.running.lock() {
            if r.contains(&id) {
                log_line(&self.paths, &format!("Task [{id}] already running. Skipping overlap."));
                return;
            }
            r.insert(id);
        }
        let (lk, cv) = &*self.queue;
        if let Ok(mut g) = lk.lock() {
            g.push_back(task);
            cv.notify_one();
        }
        let should_spawn = if let Ok(mut w) = self.workers.lock() {
            if *w < Self::MAX_WORKERS {
                *w += 1;
                true
            } else {
                false
            }
        } else {
            false
        };
        if should_spawn {
            let q = Arc::clone(&self.queue);
            let r = Arc::clone(&self.running);
            let w = Arc::clone(&self.workers);
            let tl = Arc::clone(&self.tasks_lock);
            let p = self.paths.clone();
            std::thread::spawn(move || loop {
                let task = {
                    let (lk, cv) = &*q;
                    let mut g = match lk.lock() {
                        Ok(g) => g,
                        Err(_) => break,
                    };
                    while g.is_empty() {
                        let (ng, res) = match cv.wait_timeout(g, Self::IDLE_TIMEOUT) {
                            Ok(pair) => pair,
                            Err(_) => {
                                if let Ok(mut wc) = w.lock() {
                                    *wc = wc.saturating_sub(1);
                                }
                                return;
                            }
                        };
                        g = ng;
                        if g.is_empty() && res.timed_out() {
                            if let Ok(mut wc) = w.lock() {
                                *wc = wc.saturating_sub(1);
                            }
                            return;
                        }
                    }
                    g.pop_front().unwrap()
                };
                run_task_worker(&p, &task, &r, &tl);
            });
        }
    }
}

pub fn run_task_sync(paths: &DaemonPaths, task: &Value) {
    let running = Arc::new(Mutex::new(std::collections::HashSet::new()));
    let tasks_lock = Arc::new(Mutex::new(()));
    run_task_worker(paths, task, &running, &tasks_lock);
}

fn run_task_worker(
    paths: &DaemonPaths,
    task: &Value,
    running: &Arc<Mutex<std::collections::HashSet<String>>>,
    tasks_lock: &Arc<Mutex<()>>,
) {
    let task_id = task.get("id").and_then(Value::as_str).unwrap_or("unknown");
    let name = task.get("name").and_then(Value::as_str).unwrap_or(task_id);
    let command = task.get("command").and_then(Value::as_str).unwrap_or("");
    let prompt = task.get("prompt").and_then(Value::as_str).unwrap_or("");
    let project = task.get("project").and_then(Value::as_str).unwrap_or("");
    let convo_id = task.get("conversation_id").and_then(Value::as_str).unwrap_or("");
    let wake_app = task.get("wake_app").and_then(Value::as_bool).unwrap_or(false);
    let timeout_sec = task.get("timeout_sec").and_then(Value::as_u64).unwrap_or(60);

    log_line(paths, &format!("Worker started for task [{name}] (ID: {task_id})"));
    notify(paths, "Antigravity Daemon", &format!("Running task: {name}"), Some(&format!("task_{task_id}")), None, None);

    let start_t = now_secs();
    let mut success = false;
    let output: String;
    let mut dispatched_cascade = String::new();

    if command.is_empty() && !prompt.is_empty() {
        match execute_ai_prompt(paths, prompt, project, convo_id, timeout_sec) {
            Ok(cid) => {
                success = true;
                dispatched_cascade = cid.clone();
                output = format!("Dispatched AI prompt to cascade {cid}");
                log_line(paths, &format!("Task [{name}] {output}"));
            }
            Err(e) => {
                log_line(paths, &format!("Task [{name}] ConnectRPC AI execution failed ({e}); posting fallback notification."));
                let short_p: String = prompt.chars().take(140).collect();
                notify(paths, "AI Task Trigger", &format!("{name}: {short_p}"), Some(&format!("task_prompt_{task_id}")), None, None);
                output = format!("ConnectRPC unavailable ({e}); posted fallback notification.");
            }
        }
    } else if !command.is_empty() {
        let bash = paths.ph.prefix.join("bin").join("bash");
        let shell = if bash.is_file() { bash } else { PathBuf::from("/system/bin/sh") };
        let cwd = if !project.is_empty() && Path::new(project).is_dir() {
            PathBuf::from(project)
        } else {
            paths.ph.home.clone()
        };
        let mut cmd = Command::new(shell);
        cmd.arg("-c").arg(command).current_dir(&cwd);
        cmd.env("PREFIX", &paths.ph.prefix).env("HOME", &paths.ph.home);
        if !convo_id.is_empty() {
            cmd.env("AGY_CONVERSATION_ID", convo_id);
        }
        if !project.is_empty() {
            cmd.env("AGY_PROJECT_DIR", project);
        }
        match cmd.output() {
            Ok(out) => {
                success = out.status.success();
                let mut combined = String::from_utf8_lossy(&out.stdout).into_owned();
                let err = String::from_utf8_lossy(&out.stderr);
                if !err.is_empty() {
                    combined.push_str(&err);
                }
                output = combined.trim().to_string();
            }
            Err(e) => {
                output = format!("Execution error: {e}");
                log_line(paths, &format!("Task [{name}] failed: {e}"));
            }
        }
    } else {
        output = "Task has neither command nor prompt.".to_string();
    }

    let duration = (now_secs() - start_t).max(0.0) as u64;
    let status_str = if success { "Completed successfully" } else { "Failed" };
    let out_summary: String = output.chars().take(120).collect();
    log_line(paths, &format!("Task [{name}] {status_str} in {duration}s."));
    notify(paths, &format!("Task {status_str}: {name}"), &format!("Finished in {duration}s. {out_summary}"), Some(&format!("task_done_{task_id}")), None, None);

    if wake_app {
        wake_antigravity_app(paths);
    }

    if let Ok(_g) = tasks_lock.lock() {
        let mut all = load_tasks(paths);
        for t in &mut all {
            if t.get("id").and_then(Value::as_str) == Some(task_id) {
                t["last_run_status"] = json!(if success { "success" } else { "failed" });
                t["last_run_duration"] = json!(duration);
                t["last_run_ts"] = json!(now_secs());
                let trunc: String = output.chars().take(1000).collect();
                t["last_output"] = json!(trunc);
                if !dispatched_cascade.is_empty() {
                    t["last_cascade_id"] = json!(dispatched_cascade);
                }
                break;
            }
        }
        save_tasks(paths, &all);
    }

    if let Ok(mut r) = running.lock() {
        r.remove(task_id);
    }
}

pub fn read_last_jsonl_record(path: &Path) -> Option<Value> {
    use std::io::{Read, Seek, SeekFrom};
    let mut f = File::open(path).ok()?;
    let size = f.metadata().ok()?.len();
    if size == 0 {
        return None;
    }
    let read_len = size.min(65536);
    f.seek(SeekFrom::Start(size - read_len)).ok()?;
    let mut buf = Vec::with_capacity(read_len as usize);
    f.read_to_end(&mut buf).ok()?;
    let text = String::from_utf8_lossy(&buf);
    for line in text.lines().rev() {
        let t = line.trim();
        if t.starts_with('{') && t.ends_with('}') {
            if let Ok(v) = serde_json::from_str::<Value>(t) {
                return Some(v);
            }
        }
    }
    None
}

pub fn read_head_lines(path: &Path, limit: usize) -> Vec<Value> {
    let Ok(f) = File::open(path) else { return Vec::new() };
    let mut out = Vec::new();
    for line in BufReader::new(f).lines().take(limit).flatten() {
        let t = line.trim();
        if !t.is_empty() {
            if let Ok(v) = serde_json::from_str::<Value>(t) {
                out.push(v);
            }
        }
    }
    out
}

pub fn _exec_cmd_direct(bin: &Path, args: &[&str]) -> i32 {
    let err = Command::new(bin).args(args).exec();
    eprintln!("exec {} failed: {err}", bin.display());
    127
}
