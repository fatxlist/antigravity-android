use serde_json::Value;
use std::fs;
use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::SystemTime;

pub const DEFAULT_CONTEXT_TOKENS: u64 = 128_000;
pub const MIN_CONTEXT_TOKENS: u64 = 8_000;
pub const MAX_CONTEXT_TOKENS: u64 = 10_000_000;
pub const DEFAULT_MAX_OUTPUT_TOKENS: u64 = 8_192;
pub const DEFAULT_COMPACT_THRESHOLD_TOKENS: u64 = 0;
pub const MIN_COMPACT_THRESHOLD_TOKENS: u64 = 4_000;
pub const DEFAULT_KEEP_RECENT_MESSAGES: usize = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Protocol {
    OpenAi,
    Anthropic,
}

impl Protocol {
    pub fn parse(raw: Option<&str>) -> Self {
        match raw.map(str::trim) {
            Some(s) if s.eq_ignore_ascii_case("anthropic") => Protocol::Anthropic,
            _ => Protocol::OpenAi,
        }
    }

    pub fn as_str(&self) -> &'static str {
        match self {
            Protocol::OpenAi => "openai",
            Protocol::Anthropic => "anthropic",
        }
    }
}

#[derive(Clone, Debug, Default)]
pub struct ExternalModelsConfig {
    pub version: u64,
    pub enabled: bool,
    pub connections: Vec<ConnectionConfig>,
}

#[derive(Clone, Debug)]
pub struct ConnectionConfig {
    pub id: String,
    pub enabled: bool,
    pub label: String,
    pub base_url: String,
    pub api_key: String,
    pub model: String,
    pub display_model: String,
    pub context_tokens: u64,
    pub max_output_tokens: u64,
    pub roles: Vec<String>,
    pub thinking: bool,
    pub protocol: Protocol,
    pub supports_images: bool,
    pub prompt_caching: bool,
    pub compact_threshold_tokens: u64,
    pub keep_recent_messages: usize,
}

impl ConnectionConfig {
    pub fn model_id(&self) -> String {
        model_id_for(&self.id)
    }

    pub fn is_usable(&self) -> bool {
        self.enabled
            && !self.id.trim().is_empty()
            && !self.model.trim().is_empty()
            && !self.api_key.trim().is_empty()
            && normalize_endpoint_url(&self.base_url, self.protocol).is_ok()
    }

    pub fn allows_role(&self, role: &str) -> bool {
        self.roles.iter().any(|r| r.eq_ignore_ascii_case(role))
    }

    pub fn display_name(&self) -> String {
        let lbl = self.label.trim();
        if !lbl.is_empty() {
            return lbl.to_string();
        }
        let shown_model = if !self.display_model.trim().is_empty() {
            self.display_model.trim()
        } else {
            self.model.trim()
        };
        match normalize_base_url(&self.base_url) {
            Ok((_, host)) if !host.is_empty() => format!("{shown_model} · {host}"),
            _ => shown_model.to_string(),
        }
    }
}

pub fn model_id_for(id: &str) -> String {
    let mut out = String::from("agy-ext-");
    for ch in id.chars() {
        if out.len() >= 40 {
            break;
        }
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
        } else if ch == '-' || ch == '_' {
            out.push('-');
        }
    }
    if out.len() == "agy-ext-".len() {
        out.push_str("default");
    }
    out
}

pub fn is_private_host(host: &str) -> bool {
    let bare = host.trim_start_matches('[').trim_end_matches(']').to_ascii_lowercase();
    if bare == "localhost" || bare == "::1" || bare.starts_with("fe80:") || bare.starts_with("fc") || bare.starts_with("fd") {
        return true;
    }
    if let Ok(ip) = bare.parse::<Ipv4Addr>() {
        let o = ip.octets();
        return o[0] == 127
            || o[0] == 10
            || (o[0] == 172 && (16..=31).contains(&o[1]))
            || (o[0] == 192 && o[1] == 168)
            || (o[0] == 169 && o[1] == 254);
    }
    !bare.contains('.') || bare.ends_with(".local") || bare.ends_with(".internal") || bare.ends_with(".home.arpa")
}

/// Validates baseUrl and returns `(endpoint_url, host_display)`.
pub fn normalize_endpoint_url(raw: &str, protocol: Protocol) -> Result<(String, String), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("baseUrl is required".to_string());
    }
    let (scheme, rest) = if let Some(r) = trimmed.strip_prefix("https://") {
        ("https", r)
    } else if let Some(r) = trimmed.strip_prefix("http://") {
        ("http", r)
    } else {
        return Err("baseUrl must start with https:// or http://".to_string());
    };

    if rest.contains('?') || rest.contains('#') {
        return Err("baseUrl must not contain query or fragment".to_string());
    }
    let (authority, path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, ""),
    };
    if authority.is_empty() || authority.contains('@') {
        return Err("baseUrl must not contain credentials or empty host".to_string());
    }
    let host_only = if authority.starts_with('[') {
        authority.split(']').next().unwrap_or("").trim_start_matches('[')
    } else {
        authority.split(':').next().unwrap_or("")
    };
    if host_only.is_empty() {
        return Err("invalid host in baseUrl".to_string());
    }
    if scheme == "http" && !is_private_host(host_only) {
        return Err("plain HTTP is allowed only for loopback/private hosts".to_string());
    }

    let clean_path = path.trim_end_matches('/');
    let endpoint = match protocol {
        Protocol::OpenAi => {
            if clean_path.ends_with("/chat/completions") {
                format!("{scheme}://{authority}{clean_path}")
            } else if clean_path.is_empty() {
                format!("{scheme}://{authority}/v1/chat/completions")
            } else {
                format!("{scheme}://{authority}{clean_path}/chat/completions")
            }
        }
        Protocol::Anthropic => {
            if clean_path.ends_with("/messages") {
                format!("{scheme}://{authority}{clean_path}")
            } else if clean_path.is_empty() {
                format!("{scheme}://{authority}/v1/messages")
            } else if clean_path.ends_with("/v1") {
                format!("{scheme}://{authority}{clean_path}/messages")
            } else {
                format!("{scheme}://{authority}{clean_path}/v1/messages")
            }
        }
    };
    Ok((endpoint, host_only.to_string()))
}

pub fn normalize_base_url(raw: &str) -> Result<(String, String), String> {
    normalize_endpoint_url(raw, Protocol::OpenAi)
}

pub fn parse_config_str(raw: &str) -> Result<ExternalModelsConfig, String> {
    let v: Value = serde_json::from_str(raw).map_err(|e| format!("invalid JSON: {e}"))?;
    let enabled = v.get("enabled").and_then(Value::as_bool).unwrap_or(false);
    let version = v.get("version").and_then(Value::as_u64).unwrap_or(1);
    let mut connections = Vec::new();

    if let Some(arr) = v.get("connections").and_then(Value::as_array) {
        for item in arr {
            let id = item.get("id").and_then(Value::as_str).unwrap_or("").trim().to_string();
            let c_enabled = item.get("enabled").and_then(Value::as_bool).unwrap_or(true);
            let label = item.get("label").and_then(Value::as_str).unwrap_or("").to_string();
            let base_url = item.get("baseUrl").and_then(Value::as_str).unwrap_or("").to_string();
            let api_key = item.get("apiKey").and_then(Value::as_str).unwrap_or("").to_string();
            let model = item.get("model").and_then(Value::as_str).unwrap_or("").trim().to_string();
            let display_model = item.get("displayModel").and_then(Value::as_str).unwrap_or("").trim().to_string();
            let ctx = item
                .get("contextTokens")
                .and_then(Value::as_u64)
                .unwrap_or(DEFAULT_CONTEXT_TOKENS)
                .clamp(MIN_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS);
            let max_out = item
                .get("maxOutputTokens")
                .and_then(Value::as_u64)
                .unwrap_or(DEFAULT_MAX_OUTPUT_TOKENS)
                .clamp(256, ctx / 2);
            let thinking = item.get("thinking").and_then(Value::as_bool).unwrap_or(false);
            let protocol = Protocol::parse(item.get("protocol").and_then(Value::as_str));
            let supports_images = item.get("supportsImages").and_then(Value::as_bool).unwrap_or(false);
            let prompt_caching = item.get("promptCaching").and_then(Value::as_bool).unwrap_or(false);
            let compact_threshold_tokens = item
                .get("compactThresholdTokens")
                .and_then(Value::as_u64)
                .unwrap_or(DEFAULT_COMPACT_THRESHOLD_TOKENS);
            let compact_threshold_tokens = if compact_threshold_tokens > 0 {
                compact_threshold_tokens.clamp(MIN_COMPACT_THRESHOLD_TOKENS, MAX_CONTEXT_TOKENS)
            } else {
                0
            };
            let keep_recent_messages = item
                .get("keepRecentMessages")
                .and_then(Value::as_u64)
                .map(|n| n as usize)
                .unwrap_or(DEFAULT_KEEP_RECENT_MESSAGES)
                .clamp(2, 64);
            let roles = match item.get("roles").and_then(Value::as_array) {
                Some(r) => r.iter().filter_map(Value::as_str).map(ToString::to_string).collect(),
                None => vec!["executor".to_string(), "orchestrator".to_string()],
            };
            connections.push(ConnectionConfig {
                id,
                enabled: c_enabled,
                label,
                base_url,
                api_key,
                model,
                display_model,
                context_tokens: ctx,
                max_output_tokens: max_out,
                roles,
                thinking,
                protocol,
                supports_images,
                prompt_caching,
                compact_threshold_tokens,
                keep_recent_messages,
            });
        }
    }

    Ok(ExternalModelsConfig { version, enabled, connections })
}

pub struct ConfigLoader {
    path: PathBuf,
    state: Mutex<(Option<SystemTime>, Arc<ExternalModelsConfig>)>,
}

impl ConfigLoader {
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            state: Mutex::new((None, Arc::new(ExternalModelsConfig::default()))),
        }
    }

    pub fn load(&self) -> Arc<ExternalModelsConfig> {
        let mtime = fs::metadata(&self.path).and_then(|m| m.modified()).ok();
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if guard.0.is_some() && guard.0 == mtime {
            return Arc::clone(&guard.1);
        }
        let cfg = Arc::new(match fs::read_to_string(&self.path) {
            Ok(raw) => parse_config_str(&raw).unwrap_or_default(),
            Err(_) => ExternalModelsConfig::default(),
        });
        *guard = (mtime, Arc::clone(&cfg));
        cfg
    }

    pub fn path(&self) -> &Path {
        &self.path
    }
}
