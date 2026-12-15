use crate::daemon::executor::{gateway_post_command, log_line, load_tasks, redact_secrets, DaemonPaths, TaskPool};
use crate::gateway::constant_time_eq;
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::Path;
use std::process::Command;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, UNIX_EPOCH};

static GITHUB_TRIGGER_AGENT: OnceLock<ureq::Agent> = OnceLock::new();

fn github_trigger_agent() -> &'static ureq::Agent {
    GITHUB_TRIGGER_AGENT.get_or_init(|| {
        ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(15))
            .max_idle_connections(2)
            .max_idle_connections_per_host(2)
            .build()
    })
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GitHubCheckResult {
    Fired,
    Unchanged,
    Error,
}

pub fn check_github_repo(paths: &DaemonPaths, trigger: &mut Value, endpoint_type: &str) -> GitHubCheckResult {
    let Some(repo) = trigger.get("repo").and_then(Value::as_str) else {
        return GitHubCheckResult::Error;
    };
    if repo.is_empty() {
        return GitHubCheckResult::Error;
    }
    let token: std::borrow::Cow<'_, str> = std::env::var("GITHUB_TOKEN")
        .ok()
        .filter(|s| !s.is_empty())
        .map(std::borrow::Cow::Owned)
        .or_else(|| trigger.get("token").and_then(Value::as_str).map(std::borrow::Cow::Borrowed))
        .unwrap_or(std::borrow::Cow::Borrowed(""));
    let url = format!("https://api.github.com/repos/{repo}/{endpoint_type}?state=open");
    let mut req = github_trigger_agent()
        .get(&url)
        .set("User-Agent", "Antigravity-Daemon")
        .set("Accept", "application/vnd.github.v3+json");
    if !token.is_empty() {
        req = req.set("Authorization", &format!("token {token}"));
    }
    match req.call() {
        Ok(resp) => {
            let txt = resp.into_string().unwrap_or_default();
            let Ok(Value::Array(items)) = serde_json::from_str::<Value>(&txt) else {
                return GitHubCheckResult::Error;
            };
            let key: std::borrow::Cow<'_, str> = match endpoint_type {
                "pulls" => std::borrow::Cow::Borrowed("last_pulls_count"),
                "issues" => std::borrow::Cow::Borrowed("last_issues_count"),
                _ => std::borrow::Cow::Owned(format!("last_{endpoint_type}_count")),
            };
            let last_count = trigger.get(key.as_ref()).and_then(Value::as_u64);
            let cur_count = items.len() as u64;
            let fired_msg = last_count.filter(|&prev| cur_count > prev).map(|_| {
                let title = items
                    .first()
                    .and_then(|i| i.get("title"))
                    .and_then(Value::as_str)
                    .unwrap_or("New item");
                format!("GitHub trigger fired for {repo} ({endpoint_type}): '{title}'")
            });
            if last_count != Some(cur_count) {
                trigger[key.as_ref()] = json!(cur_count);
            }
            if let Some(msg) = fired_msg {
                log_line(paths, &msg);
                return GitHubCheckResult::Fired;
            }
            GitHubCheckResult::Unchanged
        }
        Err(e) => {
            log_line(paths, &format!("GitHub check error for {repo}: {}", redact_secrets(&e.to_string(), &[token.as_ref()])));
            GitHubCheckResult::Error
        }
    }
}

pub fn check_file_watcher(paths: &DaemonPaths, trigger: &mut Value) -> bool {
    let Some(target) = trigger.get("path").and_then(Value::as_str) else {
        return false;
    };
    let Ok(meta) = std::fs::metadata(Path::new(target)) else {
        return false;
    };
    let Ok(mtime) = meta.modified() else {
        return false;
    };
    let secs = mtime.duration_since(UNIX_EPOCH).map(|d| d.as_secs_f64()).unwrap_or(0.0);
    let last = trigger.get("last_mtime").and_then(Value::as_f64).unwrap_or(0.0);
    if last == 0.0 {
        trigger["last_mtime"] = json!(secs);
        return false;
    }
    if secs > last {
        let msg = format!("File watch trigger fired for: {target}");
        trigger["last_mtime"] = json!(secs);
        log_line(paths, &msg);
        return true;
    }
    false
}

pub fn check_battery_condition(paths: &DaemonPaths, trigger: &Value) -> bool {
    let Some(target_level) = trigger.get("below_level").and_then(Value::as_i64) else {
        return false;
    };
    // Fast path: query SystemGatewayServer device_info without spawning rish.
    let info = gateway_post_command(&paths.ph.home, "system_info", &json!({}), 3.0);
    if info.get("ok").and_then(Value::as_bool) == Some(true) {
        if let Some(lvl) = info
            .get("battery")
            .and_then(|b| b.get("level"))
            .or_else(|| info.get("battery_level"))
            .and_then(Value::as_i64)
        {
            return lvl <= target_level;
        }
    }
    // Fallback to rish dumpsys battery
    let rish = paths.ph.prefix.join("bin").join("rish");
    if let Ok(out) = Command::new(rish).args(["-c", "dumpsys battery"]).output() {
        let text = String::from_utf8_lossy(&out.stdout);
        for line in text.lines() {
            if line.contains("level:") {
                if let Some(v) = line.split(':').nth(1).and_then(|s| s.trim().parse::<i64>().ok()) {
                    return v <= target_level;
                }
            }
        }
    }
    false
}

pub fn start_webhook_listener(paths: DaemonPaths, port: u16, pool: Arc<TaskPool>) {
    let Ok(listener) = TcpListener::bind(("127.0.0.1", port)) else {
        log_line(&paths, &format!("Webhook listener failed to bind 127.0.0.1:{port}"));
        return;
    };
    log_line(&paths, &format!("Authenticated local webhook receiver listening on 127.0.0.1:{port}"));
    for incoming in listener.incoming() {
        let Ok(mut stream) = incoming else { continue };
        let p = paths.clone();
        let pl = Arc::clone(&pool);
        std::thread::spawn(move || handle_webhook(&p, port, &pl, &mut stream));
    }
}

fn reply_json(stream: &mut TcpStream, status: u16, body: &Value) {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        413 => "Payload Too Large",
        _ => "Error",
    };
    let bytes = serde_json::to_vec(body).unwrap_or_else(|_| b"{}".to_vec());
    let mut buf = Vec::with_capacity(140 + bytes.len());
    let _ = write!(
        buf,
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    buf.extend_from_slice(&bytes);
    let _ = stream.write_all(&buf);
    let _ = stream.flush();
}

fn handle_webhook(paths: &DaemonPaths, port: u16, pool: &TaskPool, stream: &mut TcpStream) {
    const MAX_BODY: usize = 64 * 1024;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let Ok(cloned) = stream.try_clone() else { return };
    let mut reader = BufReader::new(cloned);
    let mut req_line = String::new();
    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
        return;
    }
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let path = parts.next().unwrap_or("");
    if method != "POST" || path != "/" {
        reply_json(stream, 404, &json!({"status":"not_found"}));
        return;
    }
    let mut content_length: usize = 0;
    let mut provided = String::new();
    let mut line = String::new();
    loop {
        line.clear();
        if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            let lk = k.trim().to_ascii_lowercase();
            let lv = v.trim();
            if lk == "content-length" {
                content_length = match lv.parse::<usize>() {
                    Ok(n) if n <= MAX_BODY => n,
                    Ok(_) => {
                        reply_json(stream, 413, &json!({"status":"body_too_large"}));
                        return;
                    }
                    Err(_) => {
                        reply_json(stream, 400, &json!({"status":"invalid_content_length"}));
                        return;
                    }
                };
            } else if lk == "x-agy-token" {
                provided = lv.to_string();
            }
        }
    }

    let tasks = load_tasks(paths);
    let mut authorized = Vec::new();
    for t in tasks {
        let enabled = t.get("enabled").and_then(Value::as_bool).unwrap_or(true);
        let trig = t.get("trigger");
        let ttype = trig.and_then(|v| v.get("type")).and_then(Value::as_str).unwrap_or("");
        let tport = trig.and_then(|v| v.get("port")).and_then(Value::as_u64).unwrap_or(45199) as u16;
        let expected = trig.and_then(|v| v.get("token")).and_then(Value::as_str).unwrap_or("");
        if enabled && ttype == "webhook" && tport == port && !expected.is_empty()
            && constant_time_eq(provided.as_bytes(), expected.as_bytes())
        {
            authorized.push(t);
        }
    }
    if authorized.is_empty() {
        reply_json(stream, 401, &json!({"status":"unauthorized"}));
        return;
    }
    let mut buf = vec![0u8; content_length];
    if content_length > 0 && reader.read_exact(&mut buf).is_err() {
        reply_json(stream, 400, &json!({"status":"invalid_body"}));
        return;
    }
    let preview: String = String::from_utf8_lossy(&buf).chars().take(200).collect();
    log_line(paths, &format!("Authenticated webhook on port {port}: {}", redact_secrets(&preview, &[&provided])));
    let fired = authorized.len();
    for t in authorized {
        pool.submit(t);
    }
    reply_json(stream, 200, &json!({"status":"ok","fired":fired}));
}
