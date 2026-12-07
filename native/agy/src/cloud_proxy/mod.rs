pub mod anthropic;
pub mod catalog;
pub mod config;
pub mod http_io;
pub mod server;
pub mod translate;

use std::path::PathBuf;

pub struct ProxyArgs {
    pub port: u16,
    pub config_path: PathBuf,
    pub slots_path: PathBuf,
    pub upstream_override: Option<String>,
    pub auth_token: Option<String>,
}

pub fn parse_args(args: &[String]) -> Result<ProxyArgs, String> {
    let mut port: Option<u16> = None;
    let mut config_path: Option<PathBuf> = None;
    let mut slots_path: Option<PathBuf> = None;
    let mut upstream_override: Option<String> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => {
                i += 1;
                let v = args.get(i).ok_or("--port requires a value")?;
                port = Some(v.parse::<u16>().map_err(|_| format!("invalid --port: {v}"))?);
            }
            "--config" => {
                i += 1;
                let v = args.get(i).ok_or("--config requires a value")?;
                config_path = Some(PathBuf::from(v));
            }
            "--slots" => {
                i += 1;
                let v = args.get(i).ok_or("--slots requires a value")?;
                slots_path = Some(PathBuf::from(v));
            }
            "--upstream" => {
                i += 1;
                let v = args.get(i).ok_or("--upstream requires a value")?;
                upstream_override = Some(v.trim_end_matches('/').to_string());
            }
            "-h" | "--help" => {
                return Err("Usage: agy cloud-proxy --port <port> --config <path> --slots <path> [--upstream <url>]".to_string());
            }
            other => return Err(format!("unknown argument: {other}")),
        }
        i += 1;
    }

    let port = port.ok_or("--port is required")?;
    let home = std::env::var_os("HOME").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("."));
    let auth_token = std::env::var("AGY_PROXY_TOKEN")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    Ok(ProxyArgs {
        port,
        config_path: config_path.unwrap_or_else(|| home.join(".agy_external_models.json")),
        slots_path: slots_path.unwrap_or_else(|| home.join(".agy_external_slots.json")),
        upstream_override,
        auth_token,
    })
}

pub fn run(args: &[String]) -> i32 {
    let parsed = match parse_args(args) {
        Ok(p) => p,
        Err(msg) => {
            eprintln!("agy cloud-proxy: {msg}");
            return 2;
        }
    };
    if let Err(err) = server::serve(parsed) {
        eprintln!("agy cloud-proxy: fatal: {err}");
        return 1;
    }
    0
}
