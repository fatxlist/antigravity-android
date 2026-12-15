use crate::daemon::executor::{
    gateway_post_command, log_line, load_tasks, notify, now_secs, read_head_lines,
    read_last_jsonl_record, save_tasks, DaemonPaths, TaskPool,
};
use crate::daemon::triggers::{
    check_battery_condition, check_file_watcher, check_github_repo, start_webhook_listener,
    GitHubCheckResult,
};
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
    matches_cron_fields(&fields, tm)
}

fn matches_cron_fields(fields: &[&str], tm: &libc::tm) -> bool {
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
    last_transcript_check: f64,
    last_alarm_ms: Option<i64>,
    watched_dirs: HashSet<PathBuf>,
    watched_wds: HashMap<PathBuf, i32>,
    config_dir_wd: i32,
    file_watch_last_check: HashMap<String, f64>,
    file_watch_last_mtime: HashMap<String, f64>,
    github_last_check: HashMap<String, f64>,
    github_fail_streak: HashMap<String, u32>,
    battery_last_check: HashMap<String, f64>,
}

impl Default for WatcherState {
    fn default() -> Self {
        Self {
            resolv_sig: None,
            brain_sig: None,
            brain_scan_ts: 0.0,
            brain_paths: Vec::new(),
            user_convo_cache: HashMap::new(),
            transcript_sigs: HashMap::new(),
            working_convos: HashSet::new(),
            notified_steps: HashMap::new(),
            initialized: false,
            last_transcript_check: 0.0,
            last_alarm_ms: None,
            watched_dirs: HashSet::new(),
            watched_wds: HashMap::new(),
            config_dir_wd: -1,
            file_watch_last_check: HashMap::new(),
            file_watch_last_mtime: HashMap::new(),
            github_last_check: HashMap::new(),
            github_fail_streak: HashMap::new(),
            battery_last_check: HashMap::new(),
        }
    }
}

fn discover_transcripts(paths: &DaemonPaths, st: &mut WatcherState, now: f64) -> Vec<PathBuf> {
    let Ok(meta) = fs::metadata(&paths.brain_dir) else {
        st.brain_sig = None;
        st.brain_paths.clear();
        return Vec::new();
    };
    let sig = (meta.mtime(), meta.mtime_nsec(), meta.len());
    if st.brain_sig == Some(sig) && (now - st.brain_scan_ts) < 30.0 && st.brain_scan_ts > 0.0 {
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

fn match_trigger_type(t: Option<&str>) -> u8 {
    match t.unwrap_or("delay") {
        "once" | "delay" => 1,
        "interval" => 2,
        "cron" => 3,
        "github_pr" => 4,
        "github_issue" => 5,
        "watch_file" => 6,
        "battery" => 7,
        "webhook" => 8,
        _ => 0,
    }
}

fn check_conversation_turns(paths: &DaemonPaths, st: &mut WatcherState, now: f64, inotify_fd: i32) {
    if st.initialized && (now - st.last_transcript_check) < 0.35 {
        return;
    }
    st.last_transcript_check = now;
    let candidates = discover_transcripts(paths, st, now);
    if inotify_fd >= 0 && !st.watched_wds.is_empty() {
        let active_parents: HashSet<&Path> = candidates
            .iter()
            .filter_map(|p| p.parent())
            .collect();
        let brain_prefix = &paths.brain_dir;
        let stale: Vec<(PathBuf, i32)> = st
            .watched_wds
            .iter()
            .filter(|(dir, _)| dir.starts_with(brain_prefix) && *dir != brain_prefix && !active_parents.contains(dir.as_path()))
            .map(|(dir, &wd)| (dir.clone(), wd))
            .collect();
        for (dir, wd) in stale {
            if wd >= 0 {
                unsafe { libc::inotify_rm_watch(inotify_fd, wd as u32) };
            }
            st.watched_wds.remove(&dir);
            st.watched_dirs.remove(&dir);
        }
    }
    if st.transcript_sigs.len() > 256 || st.user_convo_cache.len() > 256 {
        let live: HashSet<&PathBuf> = candidates.iter().chain(st.working_convos.iter()).collect();
        st.user_convo_cache.retain(|k, _| live.contains(&k));
        st.transcript_sigs.retain(|k, _| live.contains(&k));
        st.notified_steps.retain(|k, _| live.contains(&k));
    }
    for path in candidates {
        if st.user_convo_cache.get(&path) == Some(&false) {
            continue;
        }
        if let Some(parent) = path.parent() {
            if let Some(wd) = add_inotify_watch(inotify_fd, parent, &mut st.watched_dirs) {
                st.watched_wds.insert(parent.to_path_buf(), wd);
            }
        }
        let Ok(meta) = fs::metadata(&path) else { continue };
        let sig = (meta.mtime(), meta.mtime_nsec(), meta.len());
        if st.transcript_sigs.get(&path) == Some(&sig) {
            continue;
        }
        st.transcript_sigs.insert(path.clone(), sig);
        if !is_user_convo(&path, &mut st.user_convo_cache) {
            continue;
        }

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

fn add_inotify_watch(fd: i32, path: &Path, watched: &mut HashSet<PathBuf>) -> Option<i32> {
    if fd < 0 || watched.contains(path) || !path.exists() {
        return None;
    }
    let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) else {
        return None;
    };
    let mask = libc::IN_CLOSE_WRITE | libc::IN_MOVED_TO | libc::IN_CREATE | libc::IN_DELETE | libc::IN_MODIFY;
    let wd = unsafe { libc::inotify_add_watch(fd, cpath.as_ptr(), mask) };
    if wd >= 0 {
        watched.insert(path.to_path_buf());
        Some(wd)
    } else {
        None
    }
}

pub(crate) fn parse_inotify_events_relevant(buf: &[u8], config_dir_wd: i32, tasks_changed_externally: bool) -> bool {
    let mut off = 0usize;
    while off + 16 <= buf.len() {
        let wd = i32::from_ne_bytes(buf[off..off + 4].try_into().unwrap());
        let len = u32::from_ne_bytes(buf[off + 12..off + 16].try_into().unwrap()) as usize;
        let next = match off.checked_add(16).and_then(|s| s.checked_add(len)) {
            Some(n) if n <= buf.len() => n,
            _ => break,
        };
        if wd != config_dir_wd {
            return true;
        }
        let name_raw = &buf[off + 16..next];
        let end = name_raw.iter().position(|&b| b == 0).unwrap_or(name_raw.len());
        let name = &name_raw[..end];
        let ignored = name.is_empty()
            || name == b"daemon.log"
            || name == b"daemon.log.old"
            || name.ends_with(b".tmp")
            || name.ends_with(b".agy_tmp");
        if !ignored {
            if name == b"tasks.json" {
                if tasks_changed_externally {
                    return true;
                }
            } else {
                return true;
            }
        }
        off = next;
    }
    false
}

fn task_state_key(t: &Value, idx: usize) -> String {
    t.get("id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| format!("idx_{idx}"))
}

fn compute_sleep_ms(tasks: &[Value], now: f64, st: &WatcherState, has_inotify: bool) -> i32 {
    let has_enabled_tasks = tasks
        .iter()
        .any(|t| t.get("enabled").and_then(Value::as_bool) == Some(true));
    let max_wait = if has_inotify && st.working_convos.is_empty() && !has_enabled_tasks {
        600.0
    } else {
        30.0
    };
    let mut wait_sec: f64 = if has_inotify {
        max_wait
    } else if st.working_convos.is_empty() {
        15.0
    } else {
        4.0
    };
    for (idx, t) in tasks.iter().enumerate() {
        if t.get("enabled").and_then(Value::as_bool) != Some(true) {
            continue;
        }
        let Some(trig) = t.get("trigger") else { continue };
        let ttype = trig.get("type").and_then(Value::as_str).unwrap_or("delay");
        let tkey = task_state_key(t, idx);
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
            "watch_file" => {
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(15.0);
                let lc = st.file_watch_last_check.get(&tkey).copied()
                    .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
                wait_sec = wait_sec.min(((lc + iv) - now).max(1.0));
            }
            "github_pr" | "github_issue" => {
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(180.0);
                let streak = st.github_fail_streak.get(&tkey).copied().unwrap_or(0);
                let eff_iv = (iv * (1u64 << streak.min(4)) as f64).min(900.0);
                let lc = st.github_last_check.get(&tkey).copied()
                    .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
                wait_sec = wait_sec.min(((lc + eff_iv) - now).max(1.0));
            }
            "battery" => {
                let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                let lc = st.battery_last_check.get(&tkey).copied()
                    .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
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
                let fields: Vec<&str> = expr.split_whitespace().collect();
                if fields.len() == 5 {
                    let base_min = ((now as i64 / 60) + 1) * 60;
                    (0..1440).find_map(|off| {
                        let ts = base_min + off * 60;
                        if matches_cron_fields(&fields, &local_tm(ts)) { Some(ts as f64) } else { None }
                    })
                } else {
                    None
                }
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
    let resp = gateway_post_command(&paths.ph.home, "daemon_alarm_sync", &json!({"trigger_at_ms": next_ms}), 2.0);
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
    if let Some(wd) = add_inotify_watch(inotify_fd, &paths.config_dir, &mut st.watched_dirs) {
        st.config_dir_wd = wd;
    }
    if let Some(etc_dir) = paths.resolv_conf.parent() {
        add_inotify_watch(inotify_fd, etc_dir, &mut st.watched_dirs);
    }
    add_inotify_watch(inotify_fd, &paths.brain_dir, &mut st.watched_dirs);

    let mut cached_tasks: Vec<Value> = Vec::new();
    let mut cached_sig: Option<(i64, i64, u64)> = None;
    let mut woke_from_inotify = false;
    let mut alarm_dirty = true;

    while !STOP_REQUESTED.load(Ordering::Relaxed) {
        let now = now_secs();
        guard_resolv_conf(paths, &mut st.resolv_sig);
        check_conversation_turns(paths, &mut st, now, inotify_fd);

        let cur_sig = fs::metadata(&paths.tasks_file)
            .ok()
            .map(|m| (m.mtime(), m.mtime_nsec(), m.len()));
        if cur_sig.is_none() {
            if !cached_tasks.is_empty() {
                alarm_dirty = true;
            }
            cached_tasks.clear();
            cached_sig = None;
        } else if cur_sig != cached_sig {
            cached_tasks = load_tasks(paths);
            cached_sig = cur_sig;
            alarm_dirty = true;
        }

        let mut tasks = cached_tasks.clone();
        let tm = local_tm(now as i64);
        let mut changed = false;

        for (idx, t) in tasks.iter_mut().enumerate() {
            if t.get("enabled").and_then(Value::as_bool) != Some(true) {
                continue;
            }
            let tkey = task_state_key(t, idx);
            let Some(trig) = t.get_mut("trigger") else { continue };
            let tkind = match_trigger_type(trig.get("type").and_then(Value::as_str));
            let mut should_run = false;

            match tkind {
                1 => {
                    let run_at = trig.get("run_at").and_then(Value::as_f64).unwrap_or(0.0);
                    let executed = t.get("executed").and_then(Value::as_bool).unwrap_or(false);
                    if now >= run_at && !executed {
                        should_run = true;
                        t["executed"] = json!(true);
                        t["enabled"] = json!(false);
                        changed = true;
                    }
                }
                2 => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                    let lr = trig.get("last_run").and_then(Value::as_f64).unwrap_or(0.0);
                    if (now - lr) >= iv {
                        should_run = true;
                        t["trigger"]["last_run"] = json!(now);
                        changed = true;
                    }
                }
                3 => {
                    let last_min = trig.get("last_cron_min").and_then(Value::as_i64).unwrap_or(0);
                    let cur_min = (now as i64) / 60;
                    let matched = cur_min > last_min
                        && matches_cron_tm(trig.get("cron").and_then(Value::as_str).unwrap_or(""), &tm);
                    if matched {
                        should_run = true;
                        t["trigger"]["last_cron_min"] = json!(cur_min);
                        changed = true;
                    }
                }
                4 | 5 => {
                    let (endpoint, count_key) = if tkind == 4 {
                        ("pulls", "last_pulls_count")
                    } else {
                        ("issues", "last_issues_count")
                    };
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(180.0);
                    let streak = st.github_fail_streak.get(&tkey).copied().unwrap_or(0);
                    let eff_iv = (iv * (1u64 << streak.min(4)) as f64).min(900.0);
                    let lc = st.github_last_check.get(&tkey).copied()
                        .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
                    if (now - lc) >= eff_iv {
                        st.github_last_check.insert(tkey.clone(), now);
                        let prev_count = trig.get(count_key).and_then(Value::as_u64);
                        match check_github_repo(paths, trig, endpoint) {
                            GitHubCheckResult::Fired => {
                                st.github_fail_streak.insert(tkey, 0);
                                should_run = true;
                                changed = true;
                            }
                            GitHubCheckResult::Unchanged => {
                                st.github_fail_streak.insert(tkey, 0);
                                if trig.get(count_key).and_then(Value::as_u64) != prev_count {
                                    changed = true;
                                }
                            }
                            GitHubCheckResult::Error => {
                                st.github_fail_streak.insert(tkey, streak.saturating_add(1));
                            }
                        }
                    }
                }
                6 => {
                    if let Some(wp) = trig.get("path").and_then(Value::as_str) {
                        let p = Path::new(wp);
                        add_inotify_watch(inotify_fd, p.parent().unwrap_or(p), &mut st.watched_dirs);
                    }
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(15.0);
                    let lc = st.file_watch_last_check.get(&tkey).copied()
                        .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
                    if woke_from_inotify || (now - lc) >= iv {
                        st.file_watch_last_check.insert(tkey.clone(), now);
                        if !st.file_watch_last_mtime.contains_key(&tkey) {
                            if let Some(disk_mt) = trig.get("last_mtime").and_then(Value::as_f64) {
                                st.file_watch_last_mtime.insert(tkey.clone(), disk_mt);
                            }
                        } else if let Some(&mem_mt) = st.file_watch_last_mtime.get(&tkey) {
                            trig["last_mtime"] = json!(mem_mt);
                        }
                        if check_file_watcher(paths, trig) {
                            should_run = true;
                            changed = true;
                        }
                        if let Some(new_mt) = trig.get("last_mtime").and_then(Value::as_f64) {
                            st.file_watch_last_mtime.insert(tkey, new_mt);
                        }
                    }
                }
                7 => {
                    let iv = trig.get("interval_sec").and_then(Value::as_f64).unwrap_or(300.0);
                    let lc = st.battery_last_check.get(&tkey).copied()
                        .unwrap_or_else(|| trig.get("last_check_ts").and_then(Value::as_f64).unwrap_or(0.0));
                    if (now - lc) >= iv {
                        st.battery_last_check.insert(tkey, now);
                        if check_battery_condition(paths, trig) {
                            should_run = true;
                            t["enabled"] = json!(false);
                            changed = true;
                        }
                    }
                }
                8 => {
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
            alarm_dirty = true;
        }

        let sleep_ms = compute_sleep_ms(&tasks, now, &st, has_inotify);
        let now_ms = (now * 1000.0) as i64;
        if alarm_dirty || st.last_alarm_ms.map(|p| p > 0 && now_ms >= p).unwrap_or(true) {
            sync_doze_alarm(paths, &tasks, now, &mut st);
            alarm_dirty = false;
        }

        woke_from_inotify = false;
        if has_inotify {
            let mut pfd = libc::pollfd {
                fd: inotify_fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let rc = unsafe { libc::poll(&mut pfd, 1, sleep_ms) };
            if rc > 0 {
                let tasks_sig_now = fs::metadata(&paths.tasks_file)
                    .ok()
                    .map(|m| (m.mtime(), m.mtime_nsec(), m.len()));
                let tasks_changed_externally = tasks_sig_now != cached_sig;
                let mut drain = [0u8; 4096];
                loop {
                    let n = unsafe { libc::read(inotify_fd, drain.as_mut_ptr() as *mut libc::c_void, drain.len()) };
                    if n <= 0 {
                        break;
                    }
                    if parse_inotify_events_relevant(&drain[..n as usize], st.config_dir_wd, tasks_changed_externally) {
                        woke_from_inotify = true;
                    }
                }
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

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_event(wd: i32, name: &[u8]) -> Vec<u8> {
        let len = ((name.len() + 1 + 15) / 16) * 16;
        let mut out = Vec::with_capacity(16 + len);
        out.extend_from_slice(&wd.to_ne_bytes());
        out.extend_from_slice(&0u32.to_ne_bytes());
        out.extend_from_slice(&0u32.to_ne_bytes());
        out.extend_from_slice(&(len as u32).to_ne_bytes());
        out.extend_from_slice(name);
        out.resize(16 + len, 0);
        out
    }

    #[test]
    fn inotify_ignores_self_writes_and_logs() {
        let mut buf = mk_event(1, b"daemon.log");
        buf.extend_from_slice(&mk_event(1, b"tasks.json.tmp"));
        buf.extend_from_slice(&mk_event(1, b"tasks.json"));
        assert!(!parse_inotify_events_relevant(&buf, 1, false));
        assert!(parse_inotify_events_relevant(&mk_event(1, b"tasks.json"), 1, true));
        assert!(parse_inotify_events_relevant(&mk_event(1, b"wakeup.trigger"), 1, false));
        assert!(parse_inotify_events_relevant(&mk_event(2, b"anything"), 1, false));
    }
}
