pub mod executor;
pub mod scheduler;
pub mod triggers;

use executor::{ensure_private_dir, load_tasks, now_secs, run_task_sync, save_tasks, DaemonPaths};
use scheduler::{daemon_loop, parse_duration, STOP_REQUESTED};
use serde_json::{json, Value};
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::os::unix::io::AsRawFd;
use std::sync::atomic::Ordering;

extern "C" fn handle_sig(_sig: libc::c_int) {
    STOP_REQUESTED.store(true, Ordering::Relaxed);
}

fn install_signal_handlers() {
    unsafe {
        libc::signal(libc::SIGTERM, handle_sig as *const () as libc::sighandler_t);
        libc::signal(libc::SIGINT, handle_sig as *const () as libc::sighandler_t);
    }
}

fn acquire_daemon_lock(paths: &DaemonPaths) -> Option<fs::File> {
    ensure_private_dir(&paths.config_dir);
    let f = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .mode(0o600)
        .open(&paths.lock_file)
        .ok()?;
    let _ = fs::set_permissions(&paths.lock_file, fs::Permissions::from_mode(0o600));
    let rc = unsafe { libc::flock(f.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    if rc == 0 {
        Some(f)
    } else {
        None
    }
}

fn write_pid_file(paths: &DaemonPaths) {
    ensure_private_dir(&paths.config_dir);
    let tmp = paths.config_dir.join("daemon.pid.tmp");
    if let Ok(mut f) = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&tmp)
    {
        let _ = write!(f, "{}", std::process::id());
        drop(f);
        let _ = fs::rename(&tmp, &paths.pid_file);
        let _ = fs::set_permissions(&paths.pid_file, fs::Permissions::from_mode(0o600));
    }
}

fn get_running_pid(paths: &DaemonPaths) -> Option<i32> {
    let raw = fs::read_to_string(&paths.pid_file).ok()?;
    let pid: i32 = raw.trim().parse().ok()?;
    if pid <= 0 {
        return None;
    }
    if unsafe { libc::kill(pid, 0) } != 0 {
        return None;
    }
    let cmdline = fs::read(format!("/proc/{pid}/cmdline")).ok()?;
    let text = String::from_utf8_lossy(&cmdline);
    if text.contains("agy") || text.contains("agy-daemon") {
        Some(pid)
    } else {
        None
    }
}

fn cmd_start(paths: &DaemonPaths, foreground: bool) -> i32 {
    if let Some(pid) = get_running_pid(paths) {
        println!("[agy-daemon] Daemon is already running (PID: {pid}).");
        return 0;
    }
    let Some(_lock_file) = acquire_daemon_lock(paths) else {
        let msg = get_running_pid(paths).map(|p| format!(" (PID: {p})")).unwrap_or_default();
        println!("[agy-daemon] Daemon lock held; already running{msg}.");
        return 0;
    };

    if foreground {
        println!("[agy-daemon] Running in foreground (PID: {}). Press Ctrl+C to exit.", std::process::id());
        write_pid_file(paths);
        install_signal_handlers();
        crate::cpu_tune::apply_background_priority(10, false);
        daemon_loop(paths);
        let _ = fs::remove_file(&paths.pid_file);
        return 0;
    }

    println!("[agy-daemon] Starting background daemon...");
    unsafe {
        let p1 = libc::fork();
        if p1 < 0 {
            eprintln!("Fork #1 failed");
            return 1;
        }
        if p1 > 0 {
            std::process::exit(0);
        }
        libc::setsid();
        libc::umask(0o077);
        let p2 = libc::fork();
        if p2 < 0 {
            eprintln!("Fork #2 failed");
            return 1;
        }
        if p2 > 0 {
            std::process::exit(0);
        }

        write_pid_file(paths);
        if let Ok(devnull) = OpenOptions::new().read(true).open("/dev/null") {
            libc::dup2(devnull.as_raw_fd(), 0);
        }
        ensure_private_dir(&paths.config_dir);
        if let Ok(logf) = OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o600)
            .open(&paths.log_file)
        {
            libc::dup2(logf.as_raw_fd(), 1);
            libc::dup2(logf.as_raw_fd(), 2);
        }
    }
    executor::DAEMONIZED.store(true, Ordering::Relaxed);
    install_signal_handlers();
    crate::cpu_tune::apply_background_priority(10, true);
    daemon_loop(paths);
    0
}

fn cmd_stop(paths: &DaemonPaths) -> i32 {
    let Some(pid) = get_running_pid(paths) else {
        let _ = fs::remove_file(&paths.pid_file);
        println!("[agy-daemon] Daemon is not running.");
        return 0;
    };
    println!("[agy-daemon] Stopping daemon (PID: {pid})...");
    unsafe {
        libc::kill(pid, libc::SIGTERM);
        for _ in 0..15 {
            std::thread::sleep(std::time::Duration::from_millis(200));
            if libc::kill(pid, 0) != 0 {
                break;
            }
        }
        if libc::kill(pid, 0) == 0 {
            println!("[agy-daemon] Force killing unresponsive daemon...");
            libc::kill(pid, libc::SIGKILL);
        }
    }
    let _ = fs::remove_file(&paths.pid_file);
    println!("[agy-daemon] Daemon stopped.");
    0
}

fn cmd_status(paths: &DaemonPaths) -> i32 {
    let pid = get_running_pid(paths);
    let tasks = load_tasks(paths);
    let active = tasks.iter().filter(|t| t.get("enabled").and_then(Value::as_bool) == Some(true)).count();
    println!("--------------------------------------------------");
    println!(" Antigravity Autonomous Background Daemon (v2)");
    println!("--------------------------------------------------");
    if let Some(p) = pid {
        println!("Status:       RUNNING (PID: {p})");
    } else {
        println!("Status:       STOPPED");
    }
    println!("Tasks:        {active} active / {} total", tasks.len());
    println!("Config Dir:   {}", paths.config_dir.display());
    println!("Tasks File:   {}", paths.tasks_file.display());
    println!("Log File:     {}", paths.log_file.display());
    println!("--------------------------------------------------");
    if let Ok(raw) = fs::read_to_string(&paths.log_file) {
        println!("Recent logs:");
        let lines: Vec<&str> = raw.lines().collect();
        let start = lines.len().saturating_sub(5);
        for l in &lines[start..] {
            println!("  {l}");
        }
    }
    0
}

fn take_opt_val(args: &[String], idx: &mut usize) -> Option<String> {
    if *idx + 1 < args.len() {
        *idx += 1;
        Some(args[*idx].clone())
    } else {
        None
    }
}

fn cmd_task_add(paths: &DaemonPaths, args: &[String]) -> i32 {
    let mut name = String::new();
    let mut command = String::new();
    let mut prompt = String::new();
    let mut project = String::new();
    let mut convo_id = std::env::var("AGY_CONVERSATION_ID").unwrap_or_default();
    let mut delay = String::new();
    let mut interval = String::new();
    let mut cron = String::new();
    let mut gh_pr = String::new();
    let mut gh_issue = String::new();
    let mut watch_file = String::new();
    let mut battery_below = String::new();
    let mut webhook_port = String::new();
    let mut webhook_token = String::new();
    let mut wake_app = false;
    let mut json_out = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--name" => if let Some(v) = take_opt_val(args, &mut i) { name = v; },
            "--command" => if let Some(v) = take_opt_val(args, &mut i) { command = v; },
            "--prompt" => if let Some(v) = take_opt_val(args, &mut i) { prompt = v; },
            "--project" => if let Some(v) = take_opt_val(args, &mut i) { project = v; },
            "--conversation-id" => if let Some(v) = take_opt_val(args, &mut i) { convo_id = v; },
            "--delay" => if let Some(v) = take_opt_val(args, &mut i) { delay = v; },
            "--interval" => if let Some(v) = take_opt_val(args, &mut i) { interval = v; },
            "--cron" => if let Some(v) = take_opt_val(args, &mut i) { cron = v; },
            "--github-pr" => if let Some(v) = take_opt_val(args, &mut i) { gh_pr = v; },
            "--github-issue" => if let Some(v) = take_opt_val(args, &mut i) { gh_issue = v; },
            "--watch-file" => if let Some(v) = take_opt_val(args, &mut i) { watch_file = v; },
            "--battery-below" => if let Some(v) = take_opt_val(args, &mut i) { battery_below = v; },
            "--webhook-port" => if let Some(v) = take_opt_val(args, &mut i) { webhook_port = v; },
            "--webhook-token" => if let Some(v) = take_opt_val(args, &mut i) { webhook_token = v; },
            "--wake-app" => wake_app = true,
            "--json" => json_out = true,
            _ => {}
        }
        i += 1;
    }

    let now = now_secs();
    let trigger = if !delay.is_empty() {
        match parse_duration(&delay) {
            Ok(d) => json!({"type":"delay","run_at":now + d as f64,"delay_sec":d}),
            Err(e) => { eprintln!("{e}"); return 1; }
        }
    } else if !interval.is_empty() {
        match parse_duration(&interval) {
            Ok(d) => json!({"type":"interval","interval_sec":d,"last_run":now}),
            Err(e) => { eprintln!("{e}"); return 1; }
        }
    } else if !cron.is_empty() {
        json!({"type":"cron","cron":cron.trim(),"last_cron_min":0})
    } else if !gh_pr.is_empty() {
        let iv = parse_duration(if interval.is_empty() { "180s" } else { &interval }).unwrap_or(180);
        json!({"type":"github_pr","repo":gh_pr,"interval_sec":iv})
    } else if !gh_issue.is_empty() {
        let iv = parse_duration(if interval.is_empty() { "180s" } else { &interval }).unwrap_or(180);
        json!({"type":"github_issue","repo":gh_issue,"interval_sec":iv})
    } else if !watch_file.is_empty() {
        let iv = parse_duration(if interval.is_empty() { "15s" } else { &interval }).unwrap_or(15);
        let abs = std::fs::canonicalize(&watch_file).unwrap_or_else(|_| std::path::PathBuf::from(&watch_file));
        json!({"type":"watch_file","path":abs.to_string_lossy(),"interval_sec":iv})
    } else if !battery_below.is_empty() {
        let lvl: i64 = battery_below.trim().parse().unwrap_or(15);
        let iv = parse_duration(if interval.is_empty() { "300s" } else { &interval }).unwrap_or(300);
        json!({"type":"battery","below_level":lvl,"interval_sec":iv})
    } else if !webhook_port.is_empty() {
        let port: u16 = webhook_port.trim().parse().unwrap_or(45199);
        let tok = if webhook_token.is_empty() {
            crate::sha256::sha256_hex(format!("{now}:{}", std::process::id()).as_bytes())[..32].to_string()
        } else {
            webhook_token
        };
        json!({"type":"webhook","port":port,"token":tok})
    } else {
        let msg = "Missing trigger. Provide --delay, --interval, --cron, --github-pr, --github-issue, --watch-file, --battery-below, or --webhook-port";
        if json_out {
            println!("{}", json!({"error":msg}));
        } else {
            println!("[agy-daemon] error: {msg}");
        }
        return 1;
    };

    let task_id = format!("task_{}", ((now * 1000.0) as u64) % 1_000_000);
    let task = json!({
        "id": task_id,
        "name": if name.is_empty() { &task_id } else { &name },
        "command": command,
        "prompt": prompt,
        "project": project,
        "conversation_id": convo_id,
        "wake_app": wake_app,
        "trigger": trigger,
        "enabled": true,
        "created_at": now,
    });
    let mut tasks = load_tasks(paths);
    tasks.push(task.clone());
    save_tasks(paths, &tasks);
    if json_out {
        println!("{}", serde_json::to_string_pretty(&json!({"status":"success","task":task})).unwrap_or_default());
    } else {
        println!("[agy-daemon] Task added: {} (ID: {task_id})", task["name"].as_str().unwrap_or(&task_id));
    }
    0
}

fn cmd_task_list(paths: &DaemonPaths, args: &[String]) -> i32 {
    let json_out = args.iter().any(|a| a == "--json");
    let active_only = args.iter().any(|a| a == "--active-only");
    let mut tasks = load_tasks(paths);
    if active_only {
        tasks.retain(|t| t.get("enabled").and_then(Value::as_bool) == Some(true));
    }
    if json_out {
        println!("{}", serde_json::to_string_pretty(&tasks).unwrap_or_else(|_| "[]".to_string()));
        return 0;
    }
    println!("Total scheduled tasks: {}", tasks.len());
    for t in &tasks {
        let id = t.get("id").and_then(Value::as_str).unwrap_or("");
        let name = t.get("name").and_then(Value::as_str).unwrap_or("");
        let status = if t.get("enabled").and_then(Value::as_bool) == Some(true) { "Active" } else { "Disabled" };
        let last = t.get("last_run_status").and_then(Value::as_str).unwrap_or("never");
        println!("- [{id}] {name} | Status: {status} | Last: {last}");
    }
    0
}

fn cmd_task_mutate(paths: &DaemonPaths, op: &str, args: &[String]) -> i32 {
    let json_out = args.iter().any(|a| a == "--json");
    let target = args.iter().find(|a| !a.starts_with('-')).map(String::as_str).unwrap_or("");
    if target.is_empty() {
        return 2;
    }
    let mut tasks = load_tasks(paths);
    let mut found = false;
    match op {
        "remove" => {
            let before = tasks.len();
            tasks.retain(|t| {
                t.get("id").and_then(Value::as_str) != Some(target)
                    && t.get("name").and_then(Value::as_str) != Some(target)
            });
            found = tasks.len() < before;
        }
        "pause" | "resume" => {
            for t in &mut tasks {
                if t.get("id").and_then(Value::as_str) == Some(target)
                    || t.get("name").and_then(Value::as_str) == Some(target)
                {
                    t["enabled"] = json!(op == "resume");
                    if op == "resume" {
                        t["executed"] = json!(false);
                    }
                    found = true;
                    break;
                }
            }
        }
        "run-now" => {
            if let Some(t) = tasks.iter().find(|t| {
                t.get("id").and_then(Value::as_str) == Some(target)
                    || t.get("name").and_then(Value::as_str) == Some(target)
            }) {
                if json_out {
                    println!("{}", json!({"status":"triggered","id":t.get("id")}));
                } else {
                    println!("[agy-daemon] Triggering immediate run for task [{}]...", t["id"].as_str().unwrap_or(target));
                }
                run_task_sync(paths, t);
                return 0;
            }
        }
        _ => {}
    }

    if found {
        save_tasks(paths, &tasks);
        let msg = format!("Task {op}d: {target}");
        if json_out {
            println!("{}", json!({"status":"success","message":msg}));
        } else {
            println!("[agy-daemon] {msg}");
        }
    } else {
        let msg = format!("Task not found: {target}");
        if json_out {
            println!("{}", json!({"status":"error","message":msg}));
        } else {
            println!("[agy-daemon] {msg}");
        }
    }
    0
}

pub fn run(args: &[String]) -> i32 {
    let paths = DaemonPaths::from_env();
    let Some(sub) = args.first().map(String::as_str) else {
        println!("Usage: agy-daemon [start|stop|restart|status|add|list|remove|clear|task ...]");
        return 0;
    };
    let rest = &args[1..];
    match sub {
        "start" => cmd_start(&paths, rest.iter().any(|a| a == "--foreground" || a == "-f")),
        "stop" => cmd_stop(&paths),
        "restart" => {
            let _ = cmd_stop(&paths);
            std::thread::sleep(std::time::Duration::from_millis(250));
            cmd_start(&paths, false)
        }
        "status" => cmd_status(&paths),
        "add" => cmd_task_add(&paths, rest),
        "list" => cmd_task_list(&paths, rest),
        "remove" => cmd_task_mutate(&paths, "remove", rest),
        "clear" => {
            save_tasks(&paths, &[]);
            if rest.iter().any(|a| a == "--json") {
                println!("{}", json!({"status":"cleared"}));
            } else {
                println!("[agy-daemon] All scheduled tasks cleared.");
            }
            0
        }
        "task" => {
            let Some(tcmd) = rest.first().map(String::as_str) else { return 2 };
            let trest = &rest[1..];
            match tcmd {
                "add" => cmd_task_add(&paths, trest),
                "list" => cmd_task_list(&paths, trest),
                "remove" => cmd_task_mutate(&paths, "remove", trest),
                "pause" => cmd_task_mutate(&paths, "pause", trest),
                "resume" => cmd_task_mutate(&paths, "resume", trest),
                "run-now" => cmd_task_mutate(&paths, "run-now", trest),
                "logs" => {
                    let target = trest.first().map(String::as_str).unwrap_or("");
                    for t in load_tasks(&paths) {
                        if t.get("id").and_then(Value::as_str) == Some(target)
                            || t.get("name").and_then(Value::as_str) == Some(target)
                        {
                            println!("Task: {} [{}]", t["name"].as_str().unwrap_or(""), t["id"].as_str().unwrap_or(""));
                            println!("Last Status:   {}", t.get("last_run_status").and_then(Value::as_str).unwrap_or("none"));
                            println!("Last Output:\n{}", t.get("last_output").and_then(Value::as_str).unwrap_or("(no output recorded)"));
                            return 0;
                        }
                    }
                    println!("[agy-daemon] Task not found: {target}");
                    0
                }
                _ => 2,
            }
        }
        _ => 2,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::daemon::scheduler::matches_cron_tm;

    #[test]
    fn cron_and_duration_parsing() {
        assert_eq!(parse_duration("30m").unwrap(), 1800);
        assert_eq!(parse_duration("2h").unwrap(), 7200);
        assert_eq!(parse_duration("45s").unwrap(), 45);
        let mut tm: libc::tm = unsafe { std::mem::zeroed() };
        tm.tm_min = 15;
        tm.tm_hour = 3;
        tm.tm_mday = 2;
        tm.tm_mon = 11;
        tm.tm_year = 126;
        tm.tm_wday = 3;
        assert!(matches_cron_tm("15 3 * * *", &tm));
        assert!(matches_cron_tm("*/5 1-4 2 12 3", &tm));
        assert!(!matches_cron_tm("16 3 * * *", &tm));
    }
}
