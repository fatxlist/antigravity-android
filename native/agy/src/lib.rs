#![recursion_limit = "256"]

pub mod base64;
pub mod bridge;
pub mod cloud_proxy;
pub mod cpu_tune;
pub mod daemon;
pub mod fix_paths;
pub mod gateway;
pub mod mcp;
pub mod notify;
pub mod pkg_core;
pub mod plugin_env;
pub mod sha256;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");

pub fn dispatch<I, S>(args: I) -> i32
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    let collected: Vec<String> = args.into_iter().map(|s| s.as_ref().to_string()).collect();
    let argv0 = collected.first().map(String::as_str).unwrap_or("agy");
    let prog = std::path::Path::new(argv0)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or(argv0);

    match prog {
        "agy-fix-paths" => fix_paths::run(&collected[1..]),
        "agy-notify" => notify::run(&collected[1..]),
        "agy-cloud-proxy" => cloud_proxy::run(&collected[1..]),
        "agy-plugin-env" => plugin_env::run(&collected[1..]),
        "agy-git-credential" => plugin_env::cmd_git_credential(&collected[1..]),
        "agy-bridge" => bridge::run(&collected[1..]),
        "agy-mcp-android" => {
            cpu_tune::apply_background_priority(10, true);
            maybe_py_fallback("agy-mcp-android", &collected[1..], || mcp::android::run(&collected[1..]))
        }
        "agy-mcp-browser" => {
            cpu_tune::apply_background_priority(10, true);
            maybe_py_fallback("agy-mcp-browser", &collected[1..], || mcp::browser::run(&collected[1..]))
        }
        "agy-mcp-github" => {
            cpu_tune::apply_background_priority(10, true);
            maybe_py_fallback("agy-mcp-github", &collected[1..], || mcp::github::run(&collected[1..]))
        }
        "agy-daemon" => maybe_py_fallback("agy-daemon", &collected[1..], || daemon::run(&collected[1..])),
        "agy" => {
            if collected.len() < 2 {
                print_usage();
                return 0;
            }
            match collected[1].as_str() {
                "version" | "--version" | "-V" => {
                    println!("agy {}", VERSION);
                    0
                }
                "fix-paths" => fix_paths::run(&collected[2..]),
                "notify" => notify::run(&collected[2..]),
                "cloud-proxy" => cloud_proxy::run(&collected[2..]),
                "plugin-env" => plugin_env::run(&collected[2..]),
                "git-credential" => plugin_env::cmd_git_credential(&collected[2..]),
                "bridge" => bridge::run(&collected[2..]),
                "mcp-android" => {
                    cpu_tune::apply_background_priority(10, true);
                    mcp::android::run(&collected[2..])
                }
                "mcp-browser" => {
                    cpu_tune::apply_background_priority(10, true);
                    mcp::browser::run(&collected[2..])
                }
                "mcp-github" => {
                    cpu_tune::apply_background_priority(10, true);
                    mcp::github::run(&collected[2..])
                }
                "daemon" => daemon::run(&collected[2..]),
                "pkg-core" => pkg_core::run(&collected[2..]),
                "help" | "-h" | "--help" => {
                    print_usage();
                    0
                }
                other => {
                    eprintln!("agy: unknown subcommand '{other}'");
                    print_usage();
                    1
                }
            }
        }
        tool => bridge::run_tool(tool, &collected[1..]),
    }
}

fn maybe_py_fallback<F: FnOnce() -> i32>(name: &str, args: &[String], native_fn: F) -> i32 {
    if std::env::var("AGY_DISABLE_NATIVE").ok().as_deref() == Some("1") {
        let prefix = gateway::resolve_prefix_and_home().prefix;
        let py = prefix.join("bin").join("python3");
        let script = prefix.join("bin").join(name);
        if py.is_file() && script.is_file() {
            use std::os::unix::process::CommandExt;
            let _ = std::process::Command::new(py).arg("-B").arg(script).args(args).exec();
            return 127;
        }
    }
    native_fn()
}

fn print_usage() {
    println!(
        "agy {} - Antigravity native multicall helper\n\n\
         Usage:\n  \
           agy <subcommand> [args...]\n  \
           agy-fix-paths [PATH...]\n  \
           agy-notify [post|cancel|list] [options]\n  \
           agy-cloud-proxy --port <port> --config <path> --slots <path>\n  \
           agy-plugin-env [sh|exec|git-credential] [args...]\n  \
           agy bridge <tool> [args...]\n  \
           agy [mcp-android|mcp-browser|mcp-github|daemon] [args...]\n\n\
         Subcommands:\n  \
           version        Print agy version\n  \
           fix-paths      Rewrite hardcoded Android app prefixes and /usr/bin/env shebangs\n  \
           notify         Post, cancel, or list Android notifications\n  \
           cloud-proxy    Run local CloudCode proxy for external OpenAI-compatible models\n  \
           plugin-env     Resolve plugin credentials (sh, exec, git-credential)\n  \
           git-credential Git credential helper\n  \
           bridge         Execute a $PREFIX/bin tool in Bionic environment\n  \
           mcp-android    Run native android-device stdio MCP server\n  \
           mcp-browser    Run native chrome-devtools stdio MCP server\n  \
           mcp-github     Run native github stdio MCP server\n  \
           daemon         Manage or run native background micro-daemon\n  \
           help           Show this help message",
        VERSION
    );
}
