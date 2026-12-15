use crate::gateway::{resolve_prefix_and_home, GatewayClient, PrefixHome};
use serde_json::{json, Value};
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::os::unix::io::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub static DAEMONIZED: AtomicBool = AtomicBool::new(false);
static GW_CLIENT: OnceLock<Mutex<GatewayClient>> = OnceLock::new();
static LOOPBACK_RPC_AGENT: OnceLock<ureq::Agent> = OnceLock::new();

pub fn gateway_post_command(home: &Path, command: &str, payload: &Value, timeout_secs: f64) -> Value {
    let lock = GW_CLIENT.get_or_init(|| Mutex::new(GatewayClient::new(home.to_path_buf())));
    if let Ok(mut client) = lock.lock() {
        return client.post_command(command, payload, timeout_secs);
    }
    GatewayClient::new(home.to_path_buf()).post_command(command, payload, timeout_secs)
}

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

pub fn redact_secrets_cow<'a>(text: &'a str, extra: &[&str]) -> std::borrow::Cow<'a, str> {
    let has_extra = extra.iter().any(|s| !s.is_empty());
    if !has_extra && !text.contains("ghp_") && !text.contains("github_pat_") {
        return std::borrow::Cow::Borrowed(text);
    }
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
    std::borrow::Cow::Owned(s)
}

pub fn redact_secrets(text: &str, extra: &[&str]) -> String {
    redact_secrets_cow(text, extra).into_owned()
}

pub fn log_line(paths: &DaemonPaths, msg: &str) {
    let safe = redact_secrets_cow(msg, &[]);
    let ts = format_utc_timestamp(now_secs() as u64);
    let formatted = format!("[{ts}] {safe}");
    let daemonized = DAEMONIZED.load(Ordering::Relaxed);
    if !daemonized {
        println!("{formatted}");
    }
    let meta = fs::metadata(&paths.log_file).ok();
    let rotated = if let Some(ref m) = meta {
        if m.len() >= MAX_LOG_BYTES {
            let old = paths.config_dir.join("daemon.log.old");
            let _ = fs::remove_file(&old);
            let _ = fs::rename(&paths.log_file, &old);
            true
        } else {
            false
        }
    } else {
        ensure_private_dir(&paths.config_dir);
        false
    };
    let need_chmod = meta.is_none() || rotated;
    if let Ok(mut f) = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(&paths.log_file)
    {
        if need_chmod {
            let _ = fs::set_permissions(&paths.log_file, fs::Permissions::from_mode(0o600));
            if rotated && daemonized {
                unsafe {
                    libc::dup2(f.as_raw_fd(), 1);
                    libc::dup2(f.as_raw_fd(), 2);
                }
            }
        }
        let _ = writeln!(f, "{formatted}");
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
    let resp = gateway_post_command(&paths.ph.home, "notify", &payload, 3.0);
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

const CORE_CERT_PEM: &str = include_str!("../../../../app/src/main/res/raw/agy_core_cert.pem");
static PINNED_CORE_CERT_SHA256: OnceLock<[u8; 32]> = OnceLock::new();

fn decode_pem_cert_der(pem: &str) -> Vec<u8> {
    let b64: String = pem
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with("-----"))
        .collect();
    crate::base64::decode_lossy(&b64)
}

fn pinned_core_cert_sha256() -> &'static [u8; 32] {
    PINNED_CORE_CERT_SHA256.get_or_init(|| {
        let der = decode_pem_cert_der(CORE_CERT_PEM);
        let d = ring::digest::digest(&ring::digest::SHA256, &der);
        let mut out = [0u8; 32];
        out.copy_from_slice(d.as_ref());
        out
    })
}

#[derive(Debug)]
struct LoopbackCertVerifier;

impl rustls::client::danger::ServerCertVerifier for LoopbackCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &rustls_pki_types::CertificateDer<'_>,
        _intermediates: &[rustls_pki_types::CertificateDer<'_>],
        server_name: &rustls_pki_types::ServerName<'_>,
        _ocsp_response: &[u8],
        _now: rustls_pki_types::UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        let is_loopback = match server_name {
            rustls_pki_types::ServerName::IpAddress(ip) => match ip {
                rustls_pki_types::IpAddr::V4(v4) => std::net::Ipv4Addr::from(*v4).is_loopback(),
                rustls_pki_types::IpAddr::V6(v6) => std::net::Ipv6Addr::from(*v6).is_loopback(),
            },
            rustls_pki_types::ServerName::DnsName(d) => d.as_ref().eq_ignore_ascii_case("localhost"),
            _ => false,
        };
        if !is_loopback {
            return Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::NotValidForName,
            ));
        }
        let actual = ring::digest::digest(&ring::digest::SHA256, end_entity.as_ref());
        if crate::gateway::constant_time_eq(actual.as_ref(), pinned_core_cert_sha256()) {
            Ok(rustls::client::danger::ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::UnknownIssuer,
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &rustls_pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &rustls::crypto::ring::default_provider().signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &rustls_pki_types::CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &rustls::crypto::ring::default_provider().signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        rustls::crypto::ring::default_provider()
            .signature_verification_algorithms
            .supported_schemes()
    }
}

fn is_loopback_base_url(base_url: &str) -> bool {
    let rest = base_url
        .strip_prefix("https://")
        .or_else(|| base_url.strip_prefix("http://"))
        .unwrap_or("");
    let authority = rest.split('/').next().unwrap_or("");
    let host = if authority.starts_with('[') {
        authority.split(']').next().map(|h| h.trim_start_matches('['))
    } else {
        authority.split(':').next()
    }
    .unwrap_or("");
    host == "127.0.0.1" || host.eq_ignore_ascii_case("localhost") || host == "::1"
}

fn loopback_rpc_agent() -> &'static ureq::Agent {
    LOOPBACK_RPC_AGENT.get_or_init(|| {
        let cfg = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .expect("default TLS protocol versions")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(LoopbackCertVerifier))
        .with_no_client_auth();
        ureq::AgentBuilder::new()
            .tls_config(Arc::new(cfg))
            .max_idle_connections(2)
            .max_idle_connections_per_host(2)
            .build()
    })
}

fn connect_rpc_call(_paths: &DaemonPaths, base_url: &str, method: &str, payload: &Value, csrf: &str, timeout_sec: u64) -> Result<Value, String> {
    if !is_loopback_base_url(base_url) {
        return Err(format!("ConnectRPC {method} refused non-loopback base_url: {base_url}"));
    }
    let url = format!("{}/{}/{}", base_url.trim_end_matches('/'), LANGUAGE_SERVER_SERVICE, method);
    let body = serde_json::to_string(payload).unwrap_or_else(|_| "{}".to_string());
    let mut req = loopback_rpc_agent()
        .post(&url)
        .timeout(Duration::from_secs(timeout_sec.max(1)))
        .set("Content-Type", "application/json")
        .set("Connect-Protocol-Version", "1");
    if !csrf.is_empty() {
        req = req.set("x-codeium-csrf-token", csrf);
    }
    match req.send_string(&body) {
        Ok(r) => {
            let txt = r.into_string().unwrap_or_default();
            Ok(if txt.is_empty() { json!({}) } else { serde_json::from_str(&txt).unwrap_or_else(|_| json!({})) })
        }
        Err(ureq::Error::Status(c, r)) => Err(format!("ConnectRPC {method} HTTP {c}: {}", r.into_string().unwrap_or_default())),
        Err(ureq::Error::Transport(t)) => Err(format!("ConnectRPC {method} connection error: {t}")),
    }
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
        unsafe {
            cmd.pre_exec(|| {
                crate::cpu_tune::reset_child_priority();
                Ok(())
            });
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
    if dispatched_cascade.is_empty() || !success {
        notify(paths, &format!("Task {status_str}: {name}"), &format!("Finished in {duration}s. {out_summary}"), Some(&format!("task_done_{task_id}")), None, None);
    }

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

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::client::danger::ServerCertVerifier;
    use rustls_pki_types::{CertificateDer, IpAddr, ServerName, UnixTime};

    #[test]
    fn loopback_cert_verifier_allows_loopback_and_rejects_remote() {
        let verifier = LoopbackCertVerifier;
        let cert = CertificateDer::from(decode_pem_cert_der(CORE_CERT_PEM));
        assert!(!cert.as_ref().is_empty());
        let wrong_cert = CertificateDer::from(vec![1u8, 2, 3, 4]);
        let now = UnixTime::now();

        let v4 = ServerName::IpAddress(IpAddr::V4([127, 0, 0, 1].into()));
        assert!(verifier.verify_server_cert(&cert, &[], &v4, &[], now).is_ok());
        assert!(verifier.verify_server_cert(&wrong_cert, &[], &v4, &[], now).is_err());

        let v6 = ServerName::IpAddress(IpAddr::V6([0, 0, 0, 0, 0, 0, 0, 1].into()));
        assert!(verifier.verify_server_cert(&cert, &[], &v6, &[], now).is_ok());

        let lh = ServerName::try_from("localhost").unwrap();
        assert!(verifier.verify_server_cert(&cert, &[], &lh, &[], now).is_ok());

        let remote_ip = ServerName::IpAddress(IpAddr::V4([8, 8, 8, 8].into()));
        assert!(verifier.verify_server_cert(&cert, &[], &remote_ip, &[], now).is_err());

        let remote_dns = ServerName::try_from("example.com").unwrap();
        assert!(verifier.verify_server_cert(&cert, &[], &remote_dns, &[], now).is_err());
    }
}
