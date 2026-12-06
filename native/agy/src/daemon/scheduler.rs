use crate::daemon::executor::{
    log_line, load_tasks, notify, now_secs, read_head_lines, read_last_jsonl_record, save_tasks,
    DaemonPaths, TaskPool,
};
use crate::daemon::triggers::{
    check_battery_condition, check_file_watcher, check_github_repo, start_webhook_listener,
};
use crate::gateway::GatewayClient;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

pub static STOP_REQUESTED: AtomicBool = AtomicBool::new(false);
const ACTIVE_TRANSCRIPT_MAX_AGE_SECS: f64 = 86_400.0;

pub fn parse_duration(s: &str) -> Result<u64, String> {
    let t = s.trim();
    if let Some(v) = t.strip_suffix('h') {
        return v.parse::<f64>().map(|x| (x * 3600.0) as u64).map_err(|_| format!("invalid duration: {s}"));
    }
    if let Some(v) = t.strip_suffix('m') {
        return v.parse::<f64>().map(|x| (x * 60.0) as u64).map_err(|_| format!("invalid duration: {s}"));
    }
    if let Some(v) = t.strip_suffix('s') {
        return v.parse::<f64>().map(|x| x as u64).map_err(|_| format!("invalid duration: {s}"));
    }
    t.parse::<u64>().map_err(|_| format!("invalid duration: {s}"))
}

fn match_cron_field(val: u32, pattern: &str, min_val: u32) -> bool {
    let pat = pattern.trim();
    if pat == "*" {
        return true;
    }
    for part in pat.split(',').map(str::trim).filter(|s| !s.is_empty()) {
        if let Some((lhs, rhs)) = part.split_once('/') {
            let Ok(step) = rhs.parse::<u32>() else { continue };
            if step == 0 {
                continue;
            }
            if lhs == "*" {
                if (val - min_val) % step == 0 {
                    return true;
                }
            } else if let Ok(start) = lhs.parse::<u32>() {
                if val >= start && (val - start) % step == 0 {
                    return true;
                }
            }
        } else if let Some((s, e)) = part.split_once('-') {
            if let (Ok(start), Ok(end)) = (s.parse::<u32>(), e.parse::<u32>()) {
                if val >= start && val <= end {
                    return true;
                }
            }
        } else if let Ok(exact) = part.parse::<u32>() {
            if val == exact {
                return true;
            }
        }
    }
    false
}

pub fn matches_cron_tm(expr: &str, tm: &libc::tm) -> bool {
    let fields: Vec<&str> = expr.split_whitespace().collect();
    if fields.len() != 5 {
        return false;
    }
    let min = tm.tm_min as u32;
    let hour = tm.tm_hour as u32;
    let dom = tm.tm_mday as u32;
    let mon = (tm.tm_mon + 1) as u32;
    let dow = tm.tm_wday as u32;
    match_cron_field(min, fields[0], 0)
        && match_cron_field(hour, fields[1], 0)
        && match_cron_field(dom, fields[2], 1)
        && match_cron_field(mon, fields[3], 1)
        && match_cron_field(dow, fields[4], 0)
}

fn local_tm(secs: i64) -> libc::tm {
    unsafe {
        let t = secs as libc::time_t;
        let mut tm: libc::tm = std::mem::zeroed();
        libc::localtime_r(&t, &mut tm);
        tm
    }
}

fn guard_resolv_conf(paths: &DaemonPaths, last_mtime: &mut Option<(i64, i64)>) {
    let meta = fs::metadata(&paths.resolv_conf).ok();
    let cur = meta.as_ref().map(|m| (m.mtime(), m.mtime_nsec()));
    if meta.is_some() && *last_mtime == cur {
        return;
    }
    let content = fs::read_to_string(&paths.resolv_conf).unwrap_or_default();
    let has_ns = content.lines().any(|l| {
        let t = l.trim();
        t.starts_with("nameserver") && t.split_whitespace().nth(1).is_some()
    });
    if !has_ns {
        if let Some(parent) = paths.resolv_conf.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let tmp = paths.resolv_conf.with_extension("conf.agy_tmp");
        if let Ok(mut f) = OpenOptions::new().write(true).create(true).truncate(true).open(&tmp) {
            let _ = f.write_all(b"options timeout:2 attempts:3\nnameserver 1.1.1.1\nnameserver 8.8.8.8\n");
            drop(f);
            let _ = fs::rename(&tmp, &paths.resolv_conf);
            log_line(paths, "Populated fallback DNS (1.1.1.1, 8.8.8.8) in empty/missing etc/resolv.conf");
        }
    }
    *last_mtime = fs::metadata(&paths.resolv_conf).ok().map(|m| (m.mtime(), m.mtime_nsec()));
}

#[derive(Default)]
struct WatcherState {
    resolv_sig: Option<(i64, i64)>,
    brain_sig: Option<(i64, i64, u64)>,
    brain_scan_ts: f64,
    brain_paths: Vec<PathBuf>,
    user_convo_cache: HashMap<PathBuf, bool>,
    transcript_sigs: HashMap<PathBuf, (i64, i64, u64)>,
    working_convos: HashSet<PathBuf>,
    notified_steps: HashMap<PathBuf, i64>,
    initialized: bool,
    last_alarm_ms: Option<i64>,
    watched_dirs: HashSet<PathBuf>,
}

fn discover_transcripts(paths: &DaemonPaths, st: &mut WatcherState, now: f64) -> Vec<PathBuf> {
    let Ok(meta) = fs::metadata(&paths.brain_dir) else {
        st.brain_sig = None;
        st.brain_paths.clear();
        return Vec::new();
    };
    let sig = (meta.mtime(), meta.mtime_nsec(), meta.len());
    if st.brain_sig == Some(sig) && (now - st.brain_scan_ts) < 30.0 && !st.brain_paths.is_empty() {
        return st.brain_paths.clone();
    }
    let mut found = Vec::new();
    if let Ok(entries) = fs::read_dir(&paths.brain_dir) {
        for entry in entries.flatten() {
            let cand = entry.path().join(".system_generated").join("logs").join("transcript.jsonl");
            if let Ok(tmeta) = fs::metadata(&cand) {
                if tmeta.is_file()
                    && ((tmeta.mtime() as f64) >= (now - ACTIVE_TRANSCRIPT_MAX_AGE_SECS)
                        || st.working_convos.contains(&cand))
                {
                    found.push(cand);
                }
            }
        }
    }
    st.brain_sig = Some(sig);
    st.brain_scan_ts = now;
    st.brain_paths = found.clone();
    found
}

fn is_user_convo(path: &Path, cache: &mut HashMap<PathBuf, bool>) -> bool {
    if let Some(&cached) = cache.get(path) {
        return cached;
    }
    let recs = read_head_lines(path, 16);
    let mut saw_system = false;
    let mut parsed = 0usize;
    for rec in recs {
        parsed += 1;
        let rt = rec.get("type").and_then(Value::as_str).unwrap_or("");
        let rs = rec.get("source").and_then(Value::as_str).unwrap_or("");
        if rt == "USER_INPUT" || rs == "USER_EXPLICIT" {
            cache.insert(path.to_path_buf(), true);
            return true;
        }
        if parsed == 1 && (rt == "SYSTEM_MESSAGE" || rs == "SYSTEM") {
            saw_system = true;
        }
        if parsed >= 8 {
            break;
        }
    }
    if saw_system && parsed >= 2 {
        cache.insert(path.to_path_buf(), false);
    }
    false
}

fn extract_conv_id(path: &Path) -> String {
    let mut hit = String::new();
    let mut next_is_id = false;
    for comp in path.components() {
        let s = comp.as_os_str().to_string_lossy();
        if next_is_id {
            hit = s.into_owned();
            break;
        }
        if s == "brain" {
            next_is_id = true;
        }
    }
    let clean: String = hit
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '-'))
        .take(128)
        .collect();
    clean.trim_matches('.').to_string()
}

fn clean_markdown_preview(raw: &str) -> String {
    let mut s = raw.replace('\n', " ");
    s = s.replace("**", "").replace("__", "").replace('`', "");
    let collapsed: Vec<&str> = s.split_whitespace().collect();
    let joined = collapsed.join(" ");
    if joined.chars().count() > 140 {
        let prefix: String = joined.chars().take(140).collect();
        format!("{prefix}...")
    } else if joined.is_empty() {
        "Agent finished working and replied in chat.".to_string()
    } else {
        joined
    }
}

fn check_conversation_turns(paths: &DaemonPaths, st: &mut WatcherState, now: f64, inotify_fd: i32) {
    let candidates = discover_transcripts(paths, st, now);
    for path in candidates {
        if st.user_convo_cache.get(&path) == Some(&false) {
            continue;
        }
        if let Some(parent) = path.parent() {
            add_inotify_watch(inotify_fd, parent, &mut st.watched_dirs);
        }
        let Ok(meta) = fs::metadata(&path) else { continue };
        let sig = (meta.mtime(), meta.mtime_nsec(), meta.len());
        if !is_user_convo(&path, &mut st.user_convo_cache) {
            continue;
        }
        if st.transcript_sigs.get(&path) == Some(&sig) {
            continue;
        }
        st.transcript_sigs.insert(path.clone(), sig);

        let Some(rec) = read_last_jsonl_record(&path) else { continue };
        let step_idx = rec.get("step_index").and_then(Value::as_i64).unwrap_or(-1);
        let step_type = rec.get("type").and_then(Value::as_str).unwrap_or("");
        let status = rec.get("status").and_then(Value::as_str).unwrap_or("");
        let tool_names: Vec<&str> = rec
            .get("tool_calls")
            .and_then(Value::as_array)
            .map(|arr| arr.iter().filter_map(|tc| tc.get("name").and_then(Value::as_str)).collect())
            .unwrap_or_default();
        let conv_id = extract_conv_id(&path);
        let tag_clean: String = conv_id
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() || c == '_' || c == '-' { c } else { '_' })
            .take(12)
            .collect();
        let turn_tag = if tag_clean.is_empty() {
            "agy_turn_done".to_string()
        } else {
            format!("agy_turn_{tag_clean}")
        };

        if !st.initialized {
            st.notified_steps.insert(path.clone(), step_idx);
            if step_type == "USER_INPUT"
                || (step_type == "PLANNER_RESPONSE" && !tool_names.is_empty() && !tool_names.contains(&"ask_question"))
            {
                st.working_convos.insert(path);
            }
            continue;
        }

        if step_idx >= 0 {
            if let Some(&prev) = st.notified_steps.get(&path) {
                if step_idx < prev {
                    st.notified_steps.remove(&path);
                    st.working_convos.remove(&path);
                }
            }
        }

        if step_type == "USER_INPUT"
            || (step_type == "PLANNER_RESPONSE" && !tool_names.is_empty() && !tool_names.contains(&"ask_question"))
        {
            st.working_convos.insert(path);
        } else if step_type == "PLANNER_RESPONSE" && status == "DONE" {
            let cid_opt = if conv_id.is_empty() { None } else { Some(conv_id.as_str()) };
            if tool_names.contains(&"ask_question") && st.notified_steps.get(&path) != Some(&step_idx) {
                st.notified_steps.insert(path.clone(), step_idx);
                st.working_convos.remove(&path);
                notify(paths, "Antigravity: Input Needed", "The agent has a question and is waiting for your response.", Some(&turn_tag), Some("agy_alerts"), cid_opt);
            } else if tool_names.is_empty()
                && (st.working_convos.contains(&path) || st.notified_steps.get(&path).copied().unwrap_or(-1) < step_idx)
            {
                st.notified_steps.insert(path.clone(), step_idx);
                st.working_convos.remove(&path);
                let preview = clean_markdown_preview(rec.get("content").and_then(Value::as_str).unwrap_or(""));
                notify(paths, "Antigravity: Task Complete", &preview, Some(&turn_tag), Some("agy_alerts"), cid_opt);
            }
        }
    }
    st.initialized = true;
}

fn add_inotify_watch(fd: i32, path: &Path, watched: &mut HashSet<PathBuf>) {
    if fd < 0 || watched.contains(path) || !path.exists() {
        return;
    }
    let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) else {
        return;
    };
    let mask = libc::IN_CLOSE_WRITE | libc::IN_MOVED_TO | libc::IN_CREATE | libc::IN_DELETE | libc::IN_MODIFY;
    let wd = unsafe { libc::inotify_add_watch(fd, cpath.as_ptr(), mask) };
    if wd >= 0 {
        watched.insert(path.to_path_buf());
    }
}

fn compute_sleep_ms(tasks: &[Value], now: f64, st: &WatcherState, has_inotify: bool) -> i32 {
    let has_enabled_tasks = tasks
        .iter()
        .any(|t| t.get("enabled").and_then(Value::as_bool) == Some(true));
    let max_wait = if has_inotify && st.working_convos.is_empty() && !has_enabled_tasks {
        120.0
    } else {
        30.0
    };
    let mut wait_sec: f64 = if has_inotify {
        max_wait
    } else if st.working_convos.is_empty() {
        8.0
    } else {
        2.0
    };
    for t in tasks {
        if t.get("enabled").and_then(Value::as_bool) != Some(true) {
            continue;
        }
        let Some(trig) = t.get("trigger") else { continue };
        let ttype = trig.get("type").and_then(Value::as_str).unwrap_or("delay");
        match ttype {
            "once" | "delay" => {
                let run_at = trig.get("run_at").and_then(Value::as_f64).unwrap_or(0.0);
                wait_sec = wait_sec.min((run_at - now).max(1.0));
            }
            "interval" => {
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                let lr = trig.get("last_run").and_then(Value::as_f64).unwrap_or(0.0);
                wait_sec = wait_sec.min(((lr + iv) - now).max(1.0));
            }
            "cron" => {
                let rem = (61.0 - (now % 60.0)).max(2.0);
                wait_sec = wait_sec.min(rem);
            }
            "watch_file" | "github_pr" | "github_issue" | "battery" => {
                let def = if ttype == "watch_file" { 15.0 } else { 180.0 };
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(def);
                let lc = trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0);
                wait_sec = wait_sec.min(((lc + iv) - now).max(1.0));
            }
            _ => {}
        }
    }
    (wait_sec.clamp(1.0, max_wait) * 1000.0) as i32
}

fn sync_doze_alarm(paths: &DaemonPaths, tasks: &[Value], now: f64, st: &mut WatcherState) {
    let mut earliest: Option<f64> = None;
    for t in tasks {
        if t.get("enabled").and_then(Value::as_bool) != Some(true) || t.get("paused").and_then(Value::as_bool) == Some(true) {
            continue;
        }
        let Some(trig) = t.get("trigger") else { continue };
        let ttype = trig.get("type").and_then(Value::as_str).unwrap_or("delay");
        let cand = match ttype {
            "once" | "delay" => {
                let ra = trig.get("run_at").and_then(Value::as_f64).unwrap_or(0.0);
                if ra > 0.0 { Some(ra.max(now + 1.0)) } else { None }
            }
            "interval" => {
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0).max(5.0);
                let lr = trig.get("last_run").and_then(Value::as_f64).unwrap_or(0.0);
                Some(if lr > 0.0 { (lr + iv).max(now + 1.0) } else { now + iv })
            }
            "cron" => {
                let expr = trig.get("cron").and_then(Value::as_str).unwrap_or("");
                let base_min = ((now as i64 / 60) + 1) * 60;
                (0..1440).find_map(|off| {
                    let ts = base_min + off * 60;
                    if matches_cron_tm(expr, &local_tm(ts)) { Some(ts as f64) } else { None }
                })
            }
            _ => None,
        };
        if let Some(c) = cand {
            earliest = Some(earliest.map(|e| e.min(c)).unwrap_or(c));
        }
    }
    let next_ms = earliest.map(|e| (e * 1000.0) as i64).unwrap_or(0);
    let now_ms = (now * 1000.0) as i64;
    if let Some(prev) = st.last_alarm_ms {
        if (next_ms == 0 && prev == 0) || (next_ms > 0 && prev > 0 && now_ms < prev && (next_ms - prev).abs() < 5000) {
            return;
        }
    }
    let mut client = GatewayClient::new(paths.ph.home.clone());
    let resp = client.post_command("daemon_alarm_sync", &json!({"trigger_at_ms": next_ms}), 2.0);
    if resp.get("ok").and_then(Value::as_bool) == Some(true) {
        st.last_alarm_ms = Some(next_ms);
    }
}

pub fn daemon_loop(paths: &DaemonPaths) {
    log_line(paths, "Antigravity background micro-daemon started (native Rust + inotify).");
    let pool = Arc::new(TaskPool::new(paths.clone()));
    let mut st = WatcherState::default();
    let mut webhook_ports: HashSet<u16> = HashSet::new();

    let inotify_fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
    let has_inotify = inotify_fd >= 0;
    add_inotify_watch(inotify_fd, &paths.config_dir, &mut st.watched_dirs);
    if let Some(etc_dir) = paths.resolv_conf.parent() {
        add_inotify_watch(inotify_fd, etc_dir, &mut st.watched_dirs);
    }
    add_inotify_watch(inotify_fd, &paths.brain_dir, &mut st.watched_dirs);

    let mut cached_tasks: Vec<Value> = Vec::new();
    let mut cached_sig: Option<(i64, i64, u64)> = None;
    let mut woke_from_inotify = false;

    while !STOP_REQUESTED.load(Ordering::Relaxed) {
        let now = now_secs();
        guard_resolv_conf(paths, &mut st.resolv_sig);
        check_conversation_turns(paths, &mut st, now, inotify_fd);

        let cur_sig = fs::metadata(&paths.tasks_file)
            .ok()
            .map(|m| (m.mtime(), m.mtime_nsec(), m.len()));
        if cur_sig.is_none() {
            cached_tasks.clear();
            cached_sig = None;
        } else if cur_sig != cached_sig {
            cached_tasks = load_tasks(paths);
            cached_sig = cur_sig;
        }

        let mut tasks = cached_tasks.clone();
        let tm = local_tm(now as i64);
        let mut changed = false;

        for t in &mut tasks {
            if t.get("enabled").and_then(Value::as_bool) != Some(true) {
                continue;
            }
            let Some(trig) = t.get_mut("trigger") else { continue };
            let ttype = trig.get("type").and_then(Value::as_str).unwrap_or("delay").to_string();
            let mut should_run = false;

            match ttype.as_str() {
                "once" | "delay" => {
                    let run_at = trig.get("run_at").and_then(Value::as_f64).unwrap_or(0.0);
                    let executed = t.get("executed").and_then(Value::as_bool).unwrap_or(false);
                    if now >= run_at && !executed {
                        should_run = true;
                        t["executed"] = json!(true);
                        t["enabled"] = json!(false);
                        changed = true;
                    }
                }
                "interval" => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                    let lr = trig.get("last_run").and_then(Value::as_f64).unwrap_or(0.0);
                    if (now - lr) >= iv {
                        should_run = true;
                        t["trigger"]["last_run"] = json!(now);
                        changed = true;
                    }
                }
                "cron" => {
                    let expr = trig.get("cron").and_then(Value::as_str).unwrap_or("").to_string();
                    let last_min = trig.get("last_cron_min").and_then(Value::as_i64).unwrap_or(0);
                    let cur_min = (now as i64) / 60;
                    if cur_min > last_min && matches_cron_tm(&expr, &tm) {
                        should_run = true;
                        t["trigger"]["last_cron_min"] = json!(cur_min);
                        changed = true;
                    }
                }
                "github_pr" => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(180.0);
                    let lc = trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0);
                    if (now - lc) >= iv {
                        if check_github_repo(paths, t.get_mut("trigger").unwrap(), "pulls") {
                            should_run = true;
                        }
                        changed = true;
                    }
                }
                "github_issue" => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(180.0);
                    let lc = trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0);
                    if (now - lc) >= iv {
                        if check_github_repo(paths, t.get_mut("trigger").unwrap(), "issues") {
                            should_run = true;
                        }
                        changed = true;
                    }
                }
                "watch_file" => {
                    if let Some(wp) = trig.get("path").and_then(Value::as_str) {
                        let p = Path::new(wp);
                        add_inotify_watch(inotify_fd, p.parent().unwrap_or(p), &mut st.watched_dirs);
                    }
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(15.0);
                    let lc = trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0);
                    if woke_from_inotify || (now - lc) >= iv {
                        t["trigger"]["last_check_ts"] = json!(now);
                        if check_file_watcher(paths, t.get_mut("trigger").unwrap()) {
                            should_run = true;
                        }
                        changed = true;
                    }
                }
                "battery" => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                    let lc = trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0);
                    if (now - lc) >= iv {
                        t["trigger"]["last_check_ts"] = json!(now);
                        if check_battery_condition(paths, t.get("trigger").unwrap()) {
                            should_run = true;
                            t["enabled"] = json!(false);
                        }
                        changed = true;
                    }
                }
                "webhook" => {
                    let port = trig.get("port").and_then(Value::as_u64).unwrap_or(45199) as u16;
                    if webhook_ports.insert(port) {
                        let p = paths.clone();
                        let pl = Arc::clone(&pool);
                        std::thread::spawn(move || start_webhook_listener(p, port, pl));
                    }
                }
                _ => {}
            }

            if should_run {
                pool.submit(t.clone());
            }
        }

        if changed {
            save_tasks(paths, &tasks);
            cached_tasks = tasks.clone();
            cached_sig = fs::metadata(&paths.tasks_file)
                .ok()
                .map(|m| (m.mtime(), m.mtime_nsec(), m.len()));
        }

        let sleep_ms = compute_sleep_ms(&tasks, now, &st, has_inotify);
        sync_doze_alarm(paths, &tasks, now, &mut st);

        woke_from_inotify = false;
        if has_inotify {
            let mut pfd = libc::pollfd {
                fd: inotify_fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe { libc::poll(&mut pfd, 1, sleep_ms) };
            if rc > 0 {
                woke_from_inotify = true;
                let mut drain = [0u8; 4096];
                while unsafe { libc::read(inotify_fd, drain.as_mut_ptr() as *mut libc::c_void, drain.len()) } > 0 {}
            }
        } else {
            std::thread::sleep(std::time::Duration::from_millis(sleep_ms as u64));
        }
    }

    if inotify_fd >= 0 {
        unsafe { libc::close(inotify_fd) };
    }
    let _ = fs::remove_file(&paths.pid_file);
    log_line(paths, "Antigravity background micro-daemon stopped.");
}
