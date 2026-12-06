use crate::gateway::resolve_prefix_and_home;
use crate::sha256::sha256_hex;
use serde_json::{Map, Value};
use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs;
use std::io::{self, BufRead};
use std::os::unix::fs::MetadataExt;
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::Command;

const DEFAULT_GITHUB_HASH: &str = "579d39f8525a22cf";
const DEFAULT_GITHUB_DOMAINS: &[&str] = &["api.github.com", "github.com", "uploads.github.com"];

#[derive(Clone, Debug)]
struct Account {
    id: String,
    token: String,
    identity: String,
    label: String,
}

struct ProviderSpec {
    cred_hash: String,
    env_map: Vec<(String, String)>,
    domains: Vec<String>,
}

fn fingerprint(val: &str) -> String {
    sha256_hex(val.as_bytes())[..8].to_string()
}

fn config_dir() -> PathBuf {
    if let Ok(xdg) = std::env::var("XDG_CONFIG_HOME") {
        let trimmed = xdg.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed).join("antigravity");
        }
    }
    resolve_prefix_and_home().home.join(".config").join("antigravity")
}

fn secrets_path() -> PathBuf {
    if let Ok(ov) = std::env::var("AGY_PLUGIN_SECRETS_FILE") {
        let trimmed = ov.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    config_dir().join("plugin-secrets.json")
}

fn user_scope_path() -> PathBuf {
    if let Ok(ov) = std::env::var("AGY_CREDENTIAL_USER_SCOPE_FILE") {
        let trimmed = ov.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    config_dir().join("credential-user-scope")
}

fn plugins_dir() -> PathBuf {
    if let Ok(ov) = std::env::var("AGY_PLUGINS_DIR") {
        let trimmed = ov.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    resolve_prefix_and_home()
        .home
        .join(".gemini")
        .join("config")
        .join("plugins")
}

fn compute_apikey_hash(header: &str, value_prefix: &str, domains: &[String]) -> String {
    let mut uniq = BTreeSet::new();
    for d in domains {
        let t = d.trim().to_ascii_lowercase();
        if !t.is_empty() {
            uniq.insert(t);
        }
    }
    let joined: Vec<String> = uniq.into_iter().collect();
    let payload = format!(
        "apikey\n{}\n{}\n{}",
        header.trim().to_ascii_lowercase(),
        value_prefix,
        joined.join(",")
    );
    sha256_hex(payload.as_bytes())[..16].to_string()
}

fn load_github_provider_spec() -> ProviderSpec {
    let auth_path = plugins_dir().join("github").join("auth.json");
    if let Ok(raw) = fs::read_to_string(&auth_path) {
        if let Ok(Value::Object(root)) = serde_json::from_str::<Value>(&raw) {
            if let Some(gh) = root
                .get("providers")
                .and_then(|p| p.get("github"))
                .and_then(Value::as_object)
            {
                let typ = gh.get("type").and_then(Value::as_str).unwrap_or("");
                let deliv = gh.get("delivery").and_then(Value::as_str).unwrap_or("");
                if typ == "api_key" && deliv == "env" {
                    let api_key = gh.get("apiKey").and_then(Value::as_object);
                    let header = api_key
                        .and_then(|a| a.get("header"))
                        .and_then(Value::as_str)
                        .unwrap_or("Authorization");
                    let value_prefix = api_key
                        .and_then(|a| a.get("valuePrefix"))
                        .and_then(Value::as_str)
                        .unwrap_or("Bearer ");
                    let domains: Vec<String> = gh
                        .get("domains")
                        .and_then(Value::as_array)
                        .map(|arr| {
                            arr.iter()
                                .filter_map(Value::as_str)
                                .map(|s| s.trim().to_ascii_lowercase())
                                .filter(|s| !s.is_empty())
                                .collect()
                        })
                        .unwrap_or_default();
                    let env_map: Vec<(String, String)> = gh
                        .get("env")
                        .and_then(Value::as_object)
                        .map(|obj| {
                            obj.iter()
                                .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                                .collect()
                        })
                        .unwrap_or_default();
                    if !domains.is_empty() && !env_map.is_empty() {
                        return ProviderSpec {
                            cred_hash: compute_apikey_hash(header, value_prefix, &domains),
                            env_map,
                            domains,
                        };
                    }
                }
            }
        }
    }
    ProviderSpec {
        cred_hash: DEFAULT_GITHUB_HASH.to_string(),
        env_map: vec![
            ("GH_TOKEN".to_string(), "{key}".to_string()),
            ("GITHUB_TOKEN".to_string(), "{key}".to_string()),
        ],
        domains: DEFAULT_GITHUB_DOMAINS.iter().map(|s| (*s).to_string()).collect(),
    }
}

fn read_user_scope() -> String {
    fs::read_to_string(user_scope_path())
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

fn load_secrets() -> Option<Map<String, Value>> {
    let raw = fs::read_to_string(secrets_path()).ok()?;
    match serde_json::from_str::<Value>(&raw).ok()? {
        Value::Object(m) => Some(m),
        _ => None,
    }
}

fn extract_accounts(secrets: &Map<String, Value>, base: &str) -> (Vec<Account>, Option<String>) {
    let mut order: Vec<String> = Vec::new();
    match secrets.get(&format!("{base}_ACCOUNTS")) {
        Some(Value::String(s)) => {
            if let Ok(Value::Array(arr)) = serde_json::from_str::<Value>(s) {
                for x in arr {
                    let st = match &x {
                        Value::String(v) => v.clone(),
                        Value::Number(n) => n.to_string(),
                        _ => continue,
                    };
                    if !st.trim().is_empty() {
                        order.push(st);
                    }
                }
            }
        }
        Some(Value::Array(arr)) => {
            for x in arr {
                let st = match &x {
                    Value::String(v) => v.clone(),
                    Value::Number(n) => n.to_string(),
                    _ => continue,
                };
                if !st.trim().is_empty() {
                    order.push(st);
                }
            }
        }
        _ => {}
    }

    let prefix_at = format!("{base}@");
    for (k, v) in secrets {
        if !k.starts_with(&prefix_at) {
            continue;
        }
        let rest = &k[prefix_at.len()..];
        if rest.ends_with("_IDENTITY") || rest.ends_with("_LABEL") || rest.ends_with("_DEFAULT") {
            continue;
        }
        if !rest.is_empty() {
            if let Some(s) = v.as_str() {
                if !s.trim().is_empty() && !order.iter().any(|x| x == rest) {
                    order.push(rest.to_string());
                }
            }
        }
    }

    let mut accounts = Vec::new();
    for acc_id in order {
        let Some(tok) = secrets.get(&format!("{base}@{acc_id}")).and_then(Value::as_str) else {
            continue;
        };
        if tok.trim().is_empty() {
            continue;
        }
        let ident = secrets
            .get(&format!("{base}@{acc_id}_IDENTITY"))
            .and_then(Value::as_str)
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let label = secrets
            .get(&format!("{base}@{acc_id}_LABEL"))
            .and_then(Value::as_str)
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        accounts.push(Account {
            id: acc_id,
            token: tok.trim().to_string(),
            identity: ident,
            label,
        });
    }

    if accounts.is_empty() {
        if let Some(legacy) = secrets.get(base).and_then(Value::as_str) {
            if !legacy.trim().is_empty() {
                accounts.push(Account {
                    id: "1".to_string(),
                    token: legacy.trim().to_string(),
                    identity: String::new(),
                    label: String::new(),
                });
            }
        }
    }

    let default_id = secrets
        .get(&format!("{base}_DEFAULT"))
        .and_then(Value::as_str)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    (accounts, default_id)
}

fn find_base_key(secrets: &Map<String, Value>, cred_hash: &str) -> Option<String> {
    let needle = format!("apikey:{cred_hash}");
    let scope = read_user_scope();
    if !scope.is_empty() {
        let scoped_base = format!("{scope}/{needle}");
        let scoped_at = format!("{scoped_base}@");
        let scoped_us = format!("{scoped_base}_");
        if secrets
            .keys()
            .any(|k| k == &scoped_base || k.starts_with(&scoped_at) || k.starts_with(&scoped_us))
        {
            return Some(scoped_base);
        }
    }

    let needle_at = format!("{needle}@");
    let needle_us = format!("{needle}_");
    let slash_needle = format!("/{needle}");
    let mut candidates = Vec::new();
    let mut seen = HashSet::new();

    for k in secrets.keys() {
        let base = if k == &needle || k.starts_with(&needle_at) || k.starts_with(&needle_us) {
            needle.clone()
        } else if let Some(idx) = k.find(&slash_needle) {
            k[..idx + 1 + needle.len()].to_string()
        } else {
            continue;
        };
        if seen.insert(base.clone()) {
            candidates.push(base);
        }
    }

    for base in &candidates {
        if !extract_accounts(secrets, base).0.is_empty() {
            return Some(base.clone());
        }
    }
    candidates.into_iter().next()
}

fn select_account<'a>(
    accounts: &'a [Account],
    default_id: Option<&str>,
    requested: &str,
) -> Option<&'a Account> {
    if accounts.is_empty() {
        return None;
    }
    let req = requested.trim();
    if req.is_empty() {
        if let Some(def) = default_id {
            if let Some(acc) = accounts.iter().find(|a| a.id == def) {
                return Some(acc);
            }
        }
        return accounts.first();
    }

    if let Some(a) = accounts.iter().find(|a| a.id == req) {
        return Some(a);
    }
    if let Some(a) = accounts.iter().find(|a| format!("account-{}", a.id) == req) {
        return Some(a);
    }
    if let Some(a) = accounts.iter().find(|a| !a.identity.is_empty() && a.identity == req) {
        return Some(a);
    }
    if let Some(a) = accounts.iter().find(|a| !a.label.is_empty() && a.label == req) {
        return Some(a);
    }

    let req_l = req.to_ascii_lowercase();
    accounts.iter().find(|a| {
        a.id.to_ascii_lowercase() == req_l
            || format!("account-{}", a.id).to_ascii_lowercase() == req_l
            || (!a.identity.is_empty() && a.identity.to_ascii_lowercase() == req_l)
            || (!a.label.is_empty() && a.label.to_ascii_lowercase() == req_l)
    })
}

fn is_user_overridden(env_keys: &[String]) -> bool {
    let present: Vec<String> = env_keys
        .iter()
        .filter_map(|k| std::env::var(k).ok().filter(|v| !v.is_empty()))
        .collect();
    if present.is_empty() {
        return false;
    }
    if std::env::var("_AGY_GH_TOKEN_SOURCE").ok().as_deref() != Some("plugin") {
        return true;
    }
    let expected_fp = std::env::var("_AGY_GH_TOKEN_FP").unwrap_or_default();
    if expected_fp.is_empty() {
        return true;
    }
    present.iter().any(|val| fingerprint(val) != expected_fp)
}

fn resolve_github_env_with_account(
    requested_override: Option<&str>,
) -> (Vec<(String, String)>, Vec<String>, Vec<String>) {
    let spec = load_github_provider_spec();
    let env_keys: Vec<String> = spec.env_map.iter().map(|(k, _)| k.clone()).collect();

    if requested_override.is_none() && is_user_overridden(&env_keys) {
        return (Vec::new(), Vec::new(), spec.domains);
    }

    let requested = requested_override
        .map(|s| s.trim().to_string())
        .unwrap_or_else(|| std::env::var("AGY_ACCOUNT").unwrap_or_default().trim().to_string());

    if requested_override.is_none()
        && std::env::var("_AGY_GH_TOKEN_SOURCE").ok().as_deref() == Some("plugin")
        && std::env::var("_AGY_GH_TOKEN_ACCOUNT").unwrap_or_default() == requested
        && env_keys
            .iter()
            .all(|k| std::env::var(k).ok().map(|v| !v.is_empty()).unwrap_or(false))
    {
        return (Vec::new(), Vec::new(), spec.domains);
    }

    let Some(secrets) = load_secrets() else {
        return (Vec::new(), Vec::new(), spec.domains);
    };
    let Some(base) = find_base_key(&secrets, &spec.cred_hash) else {
        return (Vec::new(), Vec::new(), spec.domains);
    };
    let (accounts, default_id) = extract_accounts(&secrets, &base);
    let Some(acc) = select_account(&accounts, default_id.as_deref(), &requested) else {
        if !requested.is_empty()
            && std::env::var("_AGY_GH_TOKEN_SOURCE").ok().as_deref() == Some("plugin")
        {
            let mut unsets = env_keys;
            unsets.push("_AGY_GH_TOKEN_SOURCE".to_string());
            unsets.push("_AGY_GH_TOKEN_ACCOUNT".to_string());
            unsets.push("_AGY_GH_TOKEN_FP".to_string());
            return (Vec::new(), unsets, spec.domains);
        }
        return (Vec::new(), Vec::new(), spec.domains);
    };

    let token = &acc.token;
    let mut exports = Vec::with_capacity(spec.env_map.len() + 3);
    for (k, tmpl) in &spec.env_map {
        let val = tmpl.replace("{key}", token).replace("{secret}", token);
        exports.push((k.clone(), val));
    }
    exports.push(("_AGY_GH_TOKEN_SOURCE".to_string(), "plugin".to_string()));
    exports.push(("_AGY_GH_TOKEN_ACCOUNT".to_string(), requested));
    exports.push(("_AGY_GH_TOKEN_FP".to_string(), fingerprint(token)));
    (exports, Vec::new(), spec.domains)
}

pub type SecretsCacheSig = (Option<(i64, i64, u64)>, Option<(i64, i64, u64)>, Option<(i64, i64, u64)>);

fn path_sig(p: &std::path::Path) -> Option<(i64, i64, u64)> {
    fs::metadata(p).ok().map(|m| (m.mtime(), m.mtime_nsec(), m.len()))
}

pub fn secrets_cache_sig() -> SecretsCacheSig {
    (
        path_sig(&secrets_path()),
        path_sig(&user_scope_path()),
        path_sig(&plugins_dir().join("github").join("auth.json")),
    )
}

/// Apply resolved plugin credentials directly into the current process environment.
pub fn apply_to_current_env() {
    let source_is_plugin = std::env::var("_AGY_GH_TOKEN_SOURCE").ok().as_deref() == Some("plugin");
    if source_is_plugin {
        let requested = std::env::var("AGY_ACCOUNT").unwrap_or_default().trim().to_string();
        if std::env::var("_AGY_GH_TOKEN_ACCOUNT").unwrap_or_default() == requested
            && std::env::var("GH_TOKEN").ok().map(|v| !v.is_empty()).unwrap_or(false)
            && std::env::var("GITHUB_TOKEN").ok().map(|v| !v.is_empty()).unwrap_or(false)
        {
            return;
        }
    } else if !secrets_path().is_file() {
        return;
    }

    let (exports, unsets, _) = resolve_github_env_with_account(None);
    for k in unsets {
        std::env::remove_var(k);
    }
    for (k, v) in exports {
        std::env::set_var(k, v);
    }
}

/// Resolve a GitHub token in-process (respecting explicit GH_TOKEN/GITHUB_TOKEN unless `account` is given).
pub fn resolve_github_token(account: Option<&str>) -> Option<String> {
    let env_tok = std::env::var("GH_TOKEN")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| std::env::var("GITHUB_TOKEN").ok().filter(|s| !s.trim().is_empty()))
        .map(|s| s.trim().to_string());
    if account.is_none() {
        if let Some(t) = env_tok {
            return Some(t);
        }
    }
    let (exports, _, _) = resolve_github_env_with_account(account);
    exports
        .iter()
        .find(|(k, _)| k == "GH_TOKEN" || k == "GITHUB_TOKEN")
        .map(|(_, v)| v.clone())
        .or(env_tok)
}

fn sh_quote(s: &str) -> String {
    if !s.is_empty()
        && s.bytes()
            .all(|b| matches!(b, b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'_' | b'-' | b'.' | b'/' | b':'))
    {
        return s.to_string();
    }
    let mut out = String::with_capacity(s.len() + 2);
    out.push('\'');
    for ch in s.chars() {
        if ch == '\'' {
            out.push_str("'\"'\"'");
        } else {
            out.push(ch);
        }
    }
    out.push('\'');
    out
}

fn cmd_sh() -> i32 {
    let (exports, unsets, _) = resolve_github_env_with_account(None);
    for k in unsets {
        println!("unset {k}");
    }
    for (k, v) in exports {
        println!("export {k}={}", sh_quote(&v));
    }
    0
}

fn cmd_exec(args: &[String]) -> i32 {
    let rest = if args.first().map(String::as_str) == Some("--") {
        &args[1..]
    } else {
        args
    };
    if rest.is_empty() {
        return 2;
    }
    apply_to_current_env();
    let err = Command::new(&rest[0]).args(&rest[1..]).exec();
    eprintln!("agy-plugin-env: exec {} failed: {err}", rest[0]);
    127
}

pub fn cmd_git_credential(args: &[String]) -> i32 {
    let op = args.first().map(String::as_str).unwrap_or("get");
    if op != "get" {
        return 0;
    }
    let mut attrs: HashMap<String, String> = HashMap::new();
    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        let Ok(raw) = line else { break };
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once('=') {
            attrs.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    if attrs.get("protocol").map(|s| s.to_ascii_lowercase()).as_deref() != Some("https") {
        return 0;
    }
    let host = attrs
        .get("host")
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default();
    let host = host.split(':').next().unwrap_or("");
    if host.is_empty() {
        return 0;
    }

    let (exports, unsets, domains) = resolve_github_env_with_account(None);
    let allowed = domains.iter().any(|d| d == host)
        || host == "github.com"
        || host == "gist.github.com"
        || host.ends_with(".github.com");
    if !allowed {
        return 0;
    }

    let token = exports
        .iter()
        .find(|(k, _)| k == "GH_TOKEN" || k == "GITHUB_TOKEN")
        .map(|(_, v)| v.clone())
        .or_else(|| {
            if unsets.is_empty() {
                std::env::var("GH_TOKEN")
                    .ok()
                    .filter(|s| !s.is_empty())
                    .or_else(|| std::env::var("GITHUB_TOKEN").ok().filter(|s| !s.is_empty()))
            } else {
                None
            }
        });

    if let Some(tok) = token {
        if !tok.is_empty() {
            println!("username=x-access-token");
            println!("password={tok}");
        }
    }
    0
}

fn fallback_python(sub: &str, args: &[String]) -> Option<i32> {
    if std::env::var("AGY_DISABLE_NATIVE").ok().as_deref() != Some("1") {
        return None;
    }
    let prefix = resolve_prefix_and_home().prefix;
    let py = prefix.join("bin").join("python3");
    let script = prefix.join("bin").join("agy-plugin-env");
    if py.is_file() && script.is_file() {
        let status = Command::new(py)
            .arg("-B")
            .arg(script)
            .arg(sub)
            .args(args)
            .status()
            .ok()?;
        return Some(status.code().unwrap_or(1));
    }
    None
}

pub fn run(args: &[String]) -> i32 {
    if args.is_empty() {
        if let Some(c) = fallback_python("sh", &[]) {
            return c;
        }
        return cmd_sh();
    }
    if let Some(c) = fallback_python(&args[0], &args[1..]) {
        return c;
    }
    match args[0].as_str() {
        "sh" => cmd_sh(),
        "exec" => cmd_exec(&args[1..]),
        "git-credential" => cmd_git_credential(&args[1..]),
        _ => 2,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    use std::sync::Mutex;

    static ENV_LOCK: Mutex<()> = Mutex::new(());

    fn clear_test_vars() {
        for k in [
            "GH_TOKEN",
            "GITHUB_TOKEN",
            "AGY_ACCOUNT",
            "_AGY_GH_TOKEN_SOURCE",
            "_AGY_GH_TOKEN_ACCOUNT",
            "_AGY_GH_TOKEN_FP",
            "AGY_PLUGIN_SECRETS_FILE",
            "AGY_CREDENTIAL_USER_SCOPE_FILE",
            "AGY_PLUGINS_DIR",
        ] {
            std::env::remove_var(k);
        }
    }

    #[test]
    fn resolves_default_and_labeled_accounts_and_respects_override() {
        let _g = ENV_LOCK.lock().unwrap();
        clear_test_vars();
        let tmp = std::env::temp_dir().join(format!("agy_pe_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&tmp);
        fs::create_dir_all(&tmp).unwrap();

        let scope = tmp.join("credential-user-scope");
        fs::write(&scope, "user-abc\n").unwrap();
        let secrets = tmp.join("plugin-secrets.json");
        let base = "user-abc/apikey:579d39f8525a22cf";
        let payload = serde_json::json!({
            format!("{base}_ACCOUNTS"): ["1", "2"],
            format!("{base}_DEFAULT"): "1",
            format!("{base}@1"): "ghp_personal_1",
            format!("{base}@1_IDENTITY"): "alice",
            format!("{base}@1_LABEL"): "personal",
            format!("{base}@2"): "ghp_work_2",
            format!("{base}@2_IDENTITY"): "alice-corp",
            format!("{base}@2_LABEL"): "work"
        });
        fs::write(&secrets, serde_json::to_string(&payload).unwrap()).unwrap();

        std::env::set_var("AGY_PLUGIN_SECRETS_FILE", &secrets);
        std::env::set_var("AGY_CREDENTIAL_USER_SCOPE_FILE", &scope);
        std::env::set_var("AGY_PLUGINS_DIR", Path::new(env!("CARGO_MANIFEST_DIR")).join("../../plugins"));

        assert_eq!(resolve_github_token(None).as_deref(), Some("ghp_personal_1"));
        assert_eq!(resolve_github_token(Some("work")).as_deref(), Some("ghp_work_2"));
        assert_eq!(resolve_github_token(Some("alice-corp")).as_deref(), Some("ghp_work_2"));
        assert_eq!(resolve_github_token(Some("account-2")).as_deref(), Some("ghp_work_2"));

        std::env::set_var("GH_TOKEN", "ghp_manual_override");
        assert_eq!(resolve_github_token(None).as_deref(), Some("ghp_manual_override"));
        assert_eq!(resolve_github_token(Some("work")).as_deref(), Some("ghp_work_2"));

        clear_test_vars();
        let _ = fs::remove_dir_all(&tmp);
    }
}
