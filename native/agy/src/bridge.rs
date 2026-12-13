use crate::plugin_env;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;

fn is_executable_file(p: &Path) -> bool {
    fs::metadata(p)
        .map(|m| m.is_file() && (m.permissions().mode() & 0o111) != 0)
        .unwrap_or(false)
}

fn resolve_home_and_prefix() -> (PathBuf, PathBuf) {
    let exe_home = std::env::current_exe().ok().and_then(|p| {
        let bin = p.parent()?;
        let runtime = bin.parent()?;
        if bin.file_name().and_then(|s| s.to_str()) == Some("bin")
            && runtime.file_name().and_then(|s| s.to_str()) == Some("runtime")
        {
            return runtime.parent().map(Path::to_path_buf);
        }
        None
    });

    let prefix_env = std::env::var("PREFIX")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .map(PathBuf::from);
    let home_env = std::env::var("HOME")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .map(PathBuf::from);

    let home = home_env
        .or(exe_home)
        .or_else(|| prefix_env.as_ref().and_then(|p| p.parent().map(Path::to_path_buf)))
        .unwrap_or_else(|| PathBuf::from("/data/user/0/com.agy/files"));
    let prefix = prefix_env.unwrap_or_else(|| home.join("usr"));
    (home, prefix)
}

pub fn strip_godebug_netdns_go(raw: &str) -> Option<String> {
    let kept: Vec<&str> = raw
        .split(',')
        .map(str::trim)
        .filter(|part| !part.is_empty() && *part != "netdns=go")
        .collect();
    if kept.is_empty() {
        None
    } else {
        Some(kept.join(","))
    }
}

fn tool_needs_plugin_env(tool: &str) -> bool {
    matches!(
        tool,
        "bash" | "sh" | "git" | "gh" | "curl" | "node" | "python" | "python3" | "npm" | "npx" | "env" | "printenv"
    ) || tool.starts_with("agy")
}

pub fn configure_bionic_env(home: &Path, prefix: &Path) {
    configure_bionic_env_for_tool(home, prefix, true);
}

pub fn configure_bionic_env_for_tool(home: &Path, prefix: &Path, apply_plugin_env: bool) {
    let tmp_dir = prefix.join("tmp");
    if !tmp_dir.is_dir() {
        let _ = fs::create_dir_all(&tmp_dir);
    }

    std::env::set_var("PREFIX", prefix);
    std::env::set_var("HOME", home);
    std::env::set_var("TMPDIR", &tmp_dir);

    if std::env::var("AGY_APPLICATION_ID")
        .ok()
        .map(|s| s.trim().is_empty())
        .unwrap_or(true)
    {
        if let Some(pkg) = home.parent().and_then(|p| p.file_name()).and_then(|s| s.to_str()) {
            if !pkg.is_empty() {
                std::env::set_var("AGY_APPLICATION_ID", pkg);
            }
        }
    }

    let preload = prefix.join("lib").join("libtermux-exec.so");
    if preload.is_file() {
        std::env::set_var("LD_PRELOAD", &preload);
    } else {
        std::env::remove_var("LD_PRELOAD");
    }

    let lib_dir = prefix.join("lib");
    std::env::set_var("LD_LIBRARY_PATH", &lib_dir);

    let bin_dir = prefix.join("bin");
    let runtime_bin = home.join("runtime").join("bin");
    std::env::set_var(
        "PATH",
        format!(
            "{}:{}:/system/bin",
            bin_dir.display(),
            runtime_bin.display()
        ),
    );

    let etc_tls = prefix.join("etc").join("tls");
    let cert_pem = etc_tls.join("cert.pem");
    std::env::set_var("OPENSSL_CONF", etc_tls.join("openssl.cnf"));
    std::env::set_var("SSL_CERT_FILE", &cert_pem);
    std::env::set_var("CURL_CA_BUNDLE", &cert_pem);
    std::env::set_var("GIT_CONFIG_NOSYSTEM", "1");
    std::env::set_var("GIT_ATTR_NOSYSTEM", "1");
    std::env::set_var("GIT_TEMPLATE_DIR", prefix.join("share").join("git-core").join("templates"));
    std::env::set_var("GIT_EXEC_PATH", prefix.join("libexec").join("git-core"));
    std::env::set_var("PAGER", "cat");
    if std::env::var("LANG").ok().map(|s| s.is_empty()).unwrap_or(true) {
        std::env::set_var("LANG", "C.UTF-8");
    }

    if let Ok(godebug) = std::env::var("GODEBUG") {
        match strip_godebug_netdns_go(&godebug) {
            Some(cleaned) => std::env::set_var("GODEBUG", cleaned),
            None => std::env::remove_var("GODEBUG"),
        }
    }
    for var in ["GOMAXPROCS", "GOGC", "GOMEMLIMIT", "MALLOC_ARENA_MAX", "GLIBC_TUNABLES"] {
        std::env::remove_var(var);
    }

    let profile_plugin_env = prefix.join("etc").join("profile.d").join("05-plugin-env.sh");
    if profile_plugin_env.is_file() {
        std::env::set_var("BASH_ENV", &profile_plugin_env);
        if apply_plugin_env {
            plugin_env::apply_to_current_env();
        }
    } else if std::env::var("GIT_CONFIG_COUNT").is_err() {
        let git_cred = prefix.join("bin").join("agy-git-credential");
        if is_executable_file(&git_cred) {
            std::env::set_var("GIT_CONFIG_COUNT", "1");
            std::env::set_var("GIT_CONFIG_KEY_0", "credential.https://github.com.helper");
            std::env::set_var("GIT_CONFIG_VALUE_0", git_cred);
        }
    }
}

pub fn run_tool(tool: &str, args: &[String]) -> i32 {
    let (home, prefix) = resolve_home_and_prefix();
    configure_bionic_env_for_tool(&home, &prefix, tool_needs_plugin_env(tool));

    let bin_dir = prefix.join("bin");
    if tool == "bash" || tool == "sh" {
        let bash = bin_dir.join("bash");
        if is_executable_file(&bash) {
            let err = Command::new(&bash).args(args).exec();
            eprintln!("agy bridge: exec {} failed ({err}); falling back to /system/bin/sh", bash.display());
        }
        std::env::remove_var("LD_PRELOAD");
        std::env::remove_var("LD_LIBRARY_PATH");
        let err = Command::new("/system/bin/sh").args(args).exec();
        eprintln!("agy bridge: exec /system/bin/sh failed: {err}");
        return 127;
    }

    let candidate = bin_dir.join(tool);
    if is_executable_file(&candidate) {
        let err = Command::new(&candidate).args(args).exec();
        eprintln!("agy bridge: exec {} failed: {err}", candidate.display());
        return 127;
    }

    if tool == "python" {
        let py3 = bin_dir.join("python3");
        if is_executable_file(&py3) {
            let err = Command::new(&py3).args(args).exec();
            eprintln!("agy bridge: exec {} failed: {err}", py3.display());
            return 127;
        }
    }

    eprintln!("agy bridge: {} not found", candidate.display());
    127
}

pub fn run(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: agy bridge <tool> [args...]");
        return 2;
    }
    run_tool(&args[0], &args[1..])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_netdns_go_from_godebug() {
        assert_eq!(strip_godebug_netdns_go("netdns=go"), None);
        assert_eq!(
            strip_godebug_netdns_go("madvdontneed=1,netdns=go,x509sha1=1"),
            Some("madvdontneed=1,x509sha1=1".to_string())
        );
        assert_eq!(
            strip_godebug_netdns_go("gctrace=1"),
            Some("gctrace=1".to_string())
        );
    }
}
