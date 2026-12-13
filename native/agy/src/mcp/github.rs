use crate::base64::decode_lossy;
use crate::mcp::{make_text_result, serve_stdio, truncate_utf8_bytes, McpServer};
use crate::plugin_env::{resolve_github_token, secrets_cache_sig, SecretsCacheSig};
use serde_json::{json, Map, Value};
use std::io::Read;
use std::time::Duration;

const SERVER_NAME: &str = "github";
const SERVER_VERSION: &str = "1.0.0";
const GITHUB_API_BASE: &str = "https://api.github.com";
const MAX_RESPONSE_BYTES: usize = 256 * 1024;

pub struct GitHubMcp {
    agent: ureq::Agent,
    token_cache: Option<(Option<String>, SecretsCacheSig, Option<String>, Option<String>)>,
}

impl GitHubMcp {
    pub fn new() -> Self {
        let agent = ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(25))
            .max_idle_connections(4)
            .max_idle_connections_per_host(2)
            .build();
        Self { agent, token_cache: None }
    }

    fn cached_token(&mut self, account: Option<&str>) -> Option<String> {
        let sig = secrets_cache_sig();
        let env_tok = std::env::var("GH_TOKEN")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| std::env::var("GITHUB_TOKEN").ok().filter(|s| !s.trim().is_empty()));
        if let Some((ref ca, csig, ref cenv, ref ctok)) = self.token_cache {
            if ca.as_deref() == account && csig == sig && *cenv == env_tok {
                return ctok.clone();
            }
        }
        let resolved = resolve_github_token(account);
        self.token_cache = Some((account.map(str::to_string), sig, env_tok, resolved.clone()));
        resolved
    }

    fn request(
        &mut self,
        method: &str,
        path: &str,
        payload: Option<&Value>,
        account: Option<&str>,
        require_auth: bool,
    ) -> Value {
        let token = self.cached_token(account);
        if require_auth && token.as_deref().unwrap_or("").is_empty() {
            return json!({
                "ok": false,
                "error": "GitHub account not connected. Connect GitHub in Customizations -> Plugins -> GitHub (Local) or set GH_TOKEN."
            });
        }
        let url = format!("{}/{}", GITHUB_API_BASE, path.trim_start_matches('/'));
        let mut req = self
            .agent
            .request(method, &url)
            .set("Accept", "application/vnd.github+json")
            .set("User-Agent", &format!("agy-mcp-github/{SERVER_VERSION}"))
            .set("X-GitHub-Api-Version", "2022-11-28");
        if let Some(ref tok) = token {
            req = req.set("Authorization", &format!("Bearer {tok}"));
        }

        let res = if let Some(body_val) = payload {
            let body_bytes = serde_json::to_vec(body_val).unwrap_or_default();
            req.set("Content-Type", "application/json; charset=utf-8")
                .send_bytes(&body_bytes)
        } else {
            req.call()
        };

        let tok_ref = token.as_deref().unwrap_or("");
        match res {
            Ok(resp) => {
                let status = resp.status();
                let mut raw = Vec::new();
                let _ = resp
                    .into_reader()
                    .take((MAX_RESPONSE_BYTES + 1) as u64)
                    .read_to_end(&mut raw);
                let truncated = raw.len() > MAX_RESPONSE_BYTES;
                let text = String::from_utf8_lossy(&raw[..raw.len().min(MAX_RESPONSE_BYTES)])
                    .trim()
                    .to_string();
                let parsed: Value = if text.is_empty() {
                    json!({})
                } else {
                    serde_json::from_str(&text).unwrap_or(json!({}))
                };
                json!({ "ok": true, "status": status, "data": parsed, "truncated": truncated })
            }
            Err(ureq::Error::Status(code, resp)) => {
                let reason = resp.status_text().to_string();
                let mut raw = Vec::new();
                let _ = resp.into_reader().take(4096).read_to_end(&mut raw);
                let detail = redact_secret(String::from_utf8_lossy(&raw).trim(), tok_ref);
                let hint = if (code == 401 || code == 403) && tok_ref.is_empty() {
                    " Connect GitHub in Customizations -> Plugins -> GitHub (Local) or set GH_TOKEN."
                } else {
                    ""
                };
                let msg = format!(
                    "GitHub HTTP {code}: {}.{hint}",
                    if detail.is_empty() { &reason } else { &detail }
                );
                json!({ "ok": false, "status": code, "error": msg.trim() })
            }
            Err(ureq::Error::Transport(t)) => {
                let msg = redact_secret(&format!("GitHub request failed: {t}"), tok_ref);
                json!({ "ok": false, "error": msg })
            }
        }
    }
}

fn redact_secret(text: &str, token: &str) -> String {
    if text.is_empty() || token.is_empty() {
        text.to_string()
    } else {
        text.replace(token, "[REDACTED]")
    }
}

fn is_valid_owner_repo_part(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 100
        && s != "."
        && s != ".."
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

fn validate_owner_repo(args: &Value) -> Result<(String, String), String> {
    let o = args.get("owner").and_then(Value::as_str).unwrap_or("").trim();
    let r = args.get("repo").and_then(Value::as_str).unwrap_or("").trim();
    if !is_valid_owner_repo_part(o) {
        return Err("Invalid repository owner".to_string());
    }
    if !is_valid_owner_repo_part(r) {
        return Err("Invalid repository name".to_string());
    }
    Ok((o.to_string(), r.to_string()))
}

fn validate_pos_int(val: Option<&Value>, default: i64, name: &str, max_val: Option<i64>) -> Result<i64, String> {
    let mut n = match val {
        None | Some(Value::Null) => default,
        Some(Value::Number(num)) => num
            .as_i64()
            .ok_or_else(|| format!("Invalid {name}: integer expected"))?,
        Some(Value::String(s)) => s
            .trim()
            .parse::<i64>()
            .map_err(|_| format!("Invalid {name}: integer expected"))?,
        _ => return Err(format!("Invalid {name}: integer expected")),
    };
    if n < 1 {
        return Err(format!("Invalid {name}: must be >= 1"));
    }
    if let Some(m) = max_val {
        if n > m {
            n = m;
        }
    }
    Ok(n)
}

fn url_encode_component(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for &b in s.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

fn validate_repo_path(raw: Option<&str>) -> Result<String, String> {
    let p = raw.unwrap_or("").trim().trim_start_matches('/');
    if p.is_empty() {
        return Ok(String::new());
    }
    let mut encoded = Vec::new();
    for seg in p.split('/').filter(|s| !s.is_empty()) {
        if seg == "." || seg == ".." {
            return Err("Invalid path traversal segment".to_string());
        }
        encoded.push(url_encode_component(seg));
    }
    Ok(encoded.join("/"))
}

fn account_arg(args: &Value) -> Option<&str> {
    args.get("account")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

impl McpServer for GitHubMcp {
    fn name(&self) -> &'static str {
        SERVER_NAME
    }
    fn version(&self) -> &'static str {
        SERVER_VERSION
    }
    fn tools(&self) -> Value {
        fn schema(mut props: Map<String, Value>, req: &[&str]) -> Value {
            props.insert(
                "account".to_string(),
                json!({ "type": "string", "description": "Optional GitHub plugin account name or label" }),
            );
            let mut obj = json!({ "type": "object", "properties": props });
            if !req.is_empty() {
                obj["required"] = json!(req);
            }
            obj
        }
        let mut or_props = Map::new();
        or_props.insert("owner".to_string(), json!({ "type": "string", "description": "Repository owner or organization" }));
        or_props.insert("repo".to_string(), json!({ "type": "string", "description": "Repository name" }));

        let mut list_issues_p = or_props.clone();
        list_issues_p.insert("state".to_string(), json!({"type":"string"}));
        list_issues_p.insert("labels".to_string(), json!({"type":"string"}));
        list_issues_p.insert("per_page".to_string(), json!({"type":"integer"}));
        list_issues_p.insert("page".to_string(), json!({"type":"integer"}));

        let mut get_issue_p = or_props.clone();
        get_issue_p.insert("issue_number".to_string(), json!({"type":"integer"}));
        get_issue_p.insert("include_comments".to_string(), json!({"type":"boolean"}));

        let mut create_issue_p = or_props.clone();
        create_issue_p.insert("title".to_string(), json!({"type":"string"}));
        create_issue_p.insert("body".to_string(), json!({"type":"string"}));
        create_issue_p.insert("labels".to_string(), json!({"type":"array","items":{"type":"string"}}));

        let mut comment_p = or_props.clone();
        comment_p.insert("issue_number".to_string(), json!({"type":"integer"}));
        comment_p.insert("body".to_string(), json!({"type":"string"}));

        let mut list_pr_p = or_props.clone();
        list_pr_p.insert("state".to_string(), json!({"type":"string"}));
        list_pr_p.insert("per_page".to_string(), json!({"type":"integer"}));
        list_pr_p.insert("page".to_string(), json!({"type":"integer"}));

        let mut get_pr_p = or_props.clone();
        get_pr_p.insert("pull_number".to_string(), json!({"type":"integer"}));
        get_pr_p.insert("include_files".to_string(), json!({"type":"boolean"}));

        let mut create_pr_p = or_props.clone();
        create_pr_p.insert("title".to_string(), json!({"type":"string"}));
        create_pr_p.insert("head".to_string(), json!({"type":"string"}));
        create_pr_p.insert("base".to_string(), json!({"type":"string"}));
        create_pr_p.insert("body".to_string(), json!({"type":"string"}));
        create_pr_p.insert("draft".to_string(), json!({"type":"boolean"}));

        let mut file_p = or_props.clone();
        file_p.insert("path".to_string(), json!({"type":"string"}));
        file_p.insert("ref".to_string(), json!({"type":"string"}));

        let mut search_p = Map::new();
        search_p.insert("query".to_string(), json!({"type":"string"}));
        search_p.insert("per_page".to_string(), json!({"type":"integer"}));
        search_p.insert("page".to_string(), json!({"type":"integer"}));

        let mut wf_p = or_props.clone();
        wf_p.insert("per_page".to_string(), json!({"type":"integer"}));

        json!([
            { "name": "github_get_me", "description": "Get authenticated GitHub user profile.", "inputSchema": schema(Map::new(), &[]) },
            { "name": "github_get_repo", "description": "Get GitHub repository metadata.", "inputSchema": schema(or_props, &["owner", "repo"]) },
            { "name": "github_list_issues", "description": "List repository issues (excluding pull requests).", "inputSchema": schema(list_issues_p, &["owner", "repo"]) },
            { "name": "github_get_issue", "description": "Get issue details and optional comments.", "inputSchema": schema(get_issue_p, &["owner", "repo", "issue_number"]) },
            { "name": "github_create_issue", "description": "Create a new GitHub issue.", "inputSchema": schema(create_issue_p, &["owner", "repo", "title"]) },
            { "name": "github_add_issue_comment", "description": "Add a comment to an issue or pull request.", "inputSchema": schema(comment_p, &["owner", "repo", "issue_number", "body"]) },
            { "name": "github_list_pull_requests", "description": "List pull requests in a repository.", "inputSchema": schema(list_pr_p, &["owner", "repo"]) },
            { "name": "github_get_pull_request", "description": "Get pull request details and optional changed files.", "inputSchema": schema(get_pr_p, &["owner", "repo", "pull_number"]) },
            { "name": "github_create_pull_request", "description": "Create a pull request.", "inputSchema": schema(create_pr_p, &["owner", "repo", "title", "head", "base"]) },
            { "name": "github_get_file_contents", "description": "Read a file or list a directory in a repository.", "inputSchema": schema(file_p, &["owner", "repo", "path"]) },
            { "name": "github_search_repositories", "description": "Search GitHub repositories.", "inputSchema": schema(search_p, &["query"]) },
            { "name": "github_list_workflow_runs", "description": "List recent GitHub Actions workflow runs.", "inputSchema": schema(wf_p, &["owner", "repo"]) },
        ])
    }

    fn call_tool(&mut self, name: &str, args: &Value) -> Result<Value, String> {
        let acct = account_arg(args);
        let result = match name {
            "github_get_me" => {
                let res = self.request("GET", "/user", None, acct, true);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let u = &res["data"];
                    json!({
                        "ok": true,
                        "login": u.get("login"),
                        "name": u.get("name"),
                        "email": u.get("email"),
                        "html_url": u.get("html_url"),
                        "public_repos": u.get("public_repos"),
                    })
                }
            }
            "github_get_repo" => {
                let (o, r) = validate_owner_repo(args)?;
                let res = self.request("GET", &format!("/repos/{o}/{r}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    json!({
                        "ok": true,
                        "full_name": d.get("full_name"),
                        "description": d.get("description"),
                        "private": d.get("private"),
                        "default_branch": d.get("default_branch"),
                        "stargazers_count": d.get("stargazers_count"),
                        "forks_count": d.get("forks_count"),
                        "open_issues_count": d.get("open_issues_count"),
                        "html_url": d.get("html_url"),
                    })
                }
            }
            "github_list_issues" => {
                let (o, r) = validate_owner_repo(args)?;
                let st = args.get("state").and_then(Value::as_str).unwrap_or("open").trim().to_ascii_lowercase();
                if !matches!(st.as_str(), "open" | "closed" | "all") {
                    return Err("state must be open, closed, or all".to_string());
                }
                let per_page = validate_pos_int(args.get("per_page"), 30, "per_page", Some(100))?;
                let page = validate_pos_int(args.get("page"), 1, "page", None)?;
                let mut qs = format!("state={st}&per_page={per_page}&page={page}");
                if let Some(lb) = args.get("labels").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                    qs.push_str("&labels=");
                    qs.push_str(&url_encode_component(lb));
                }
                let res = self.request("GET", &format!("/repos/{o}/{r}/issues?{qs}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let mut items = Vec::new();
                    if let Some(arr) = res["data"].as_array() {
                        for it in arr {
                            if it.get("pull_request").is_some() {
                                continue;
                            }
                            let labels: Vec<Value> = it
                                .get("labels")
                                .and_then(Value::as_array)
                                .map(|ls| ls.iter().filter_map(|l| l.get("name").cloned()).collect())
                                .unwrap_or_default();
                            items.push(json!({
                                "number": it.get("number"),
                                "state": it.get("state"),
                                "title": it.get("title"),
                                "user": it.get("user").and_then(|u| u.get("login")),
                                "labels": labels,
                                "comments": it.get("comments"),
                                "html_url": it.get("html_url"),
                                "updated_at": it.get("updated_at"),
                            }));
                        }
                    }
                    json!({ "ok": true, "issues": items })
                }
            }
            "github_get_issue" => {
                let (o, r) = validate_owner_repo(args)?;
                let num = validate_pos_int(args.get("issue_number"), 0, "issue_number", None)?;
                let res = self.request("GET", &format!("/repos/{o}/{r}/issues/{num}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    let body = truncate_utf8_bytes(d.get("body").and_then(Value::as_str).unwrap_or(""), 64 * 1024);
                    let mut out = json!({
                        "ok": true,
                        "number": d.get("number"),
                        "state": d.get("state"),
                        "title": d.get("title"),
                        "user": d.get("user").and_then(|u| u.get("login")),
                        "body": body,
                        "html_url": d.get("html_url"),
                    });
                    if args.get("include_comments").and_then(Value::as_bool) == Some(true) {
                        let cres = self.request("GET", &format!("/repos/{o}/{r}/issues/{num}/comments?per_page=30"), None, acct, false);
                        if cres.get("ok").and_then(Value::as_bool) == Some(true) {
                            let comments: Vec<Value> = cres["data"]
                                .as_array()
                                .map(|arr| {
                                    arr.iter()
                                        .map(|c| {
                                            json!({
                                                "user": c.get("user").and_then(|u| u.get("login")),
                                                "body": truncate_utf8_bytes(c.get("body").and_then(Value::as_str).unwrap_or(""), 8192),
                                                "created_at": c.get("created_at"),
                                            })
                                        })
                                        .collect()
                                })
                                .unwrap_or_default();
                            out["comments"] = Value::Array(comments);
                        }
                    }
                    out
                }
            }
            "github_create_issue" => {
                let (o, r) = validate_owner_repo(args)?;
                let title = args.get("title").and_then(Value::as_str).unwrap_or("").trim();
                if title.is_empty() {
                    return Err("title is required".to_string());
                }
                let mut payload = json!({ "title": title });
                if let Some(b) = args.get("body").and_then(Value::as_str) {
                    payload["body"] = json!(b);
                }
                if let Some(ls) = args.get("labels").and_then(Value::as_array) {
                    let clean: Vec<String> = ls
                        .iter()
                        .filter_map(|v| v.as_str().map(str::trim).filter(|s| !s.is_empty()).map(str::to_string))
                        .collect();
                    payload["labels"] = json!(clean);
                }
                let res = self.request("POST", &format!("/repos/{o}/{r}/issues"), Some(&payload), acct, true);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    json!({ "ok": true, "number": d.get("number"), "html_url": d.get("html_url"), "state": d.get("state") })
                }
            }
            "github_add_issue_comment" => {
                let (o, r) = validate_owner_repo(args)?;
                let num = validate_pos_int(args.get("issue_number"), 0, "issue_number", None)?;
                let body = args.get("body").and_then(Value::as_str).unwrap_or("").trim();
                if body.is_empty() {
                    return Err("body is required".to_string());
                }
                let payload = json!({ "body": body });
                let res = self.request("POST", &format!("/repos/{o}/{r}/issues/{num}/comments"), Some(&payload), acct, true);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    json!({ "ok": true, "id": d.get("id"), "html_url": d.get("html_url") })
                }
            }
            "github_list_pull_requests" => {
                let (o, r) = validate_owner_repo(args)?;
                let st = args.get("state").and_then(Value::as_str).unwrap_or("open").trim().to_ascii_lowercase();
                if !matches!(st.as_str(), "open" | "closed" | "all") {
                    return Err("state must be open, closed, or all".to_string());
                }
                let per_page = validate_pos_int(args.get("per_page"), 30, "per_page", Some(100))?;
                let page = validate_pos_int(args.get("page"), 1, "page", None)?;
                let res = self.request("GET", &format!("/repos/{o}/{r}/pulls?state={st}&per_page={per_page}&page={page}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let prs: Vec<Value> = res["data"]
                        .as_array()
                        .map(|arr| {
                            arr.iter()
                                .map(|pr| {
                                    json!({
                                        "number": pr.get("number"),
                                        "state": pr.get("state"),
                                        "title": pr.get("title"),
                                        "user": pr.get("user").and_then(|u| u.get("login")),
                                        "head": pr.get("head").and_then(|h| h.get("ref")),
                                        "base": pr.get("base").and_then(|b| b.get("ref")),
                                        "draft": pr.get("draft"),
                                        "html_url": pr.get("html_url"),
                                    })
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    json!({ "ok": true, "pull_requests": prs })
                }
            }
            "github_get_pull_request" => {
                let (o, r) = validate_owner_repo(args)?;
                let num = validate_pos_int(args.get("pull_number"), 0, "pull_number", None)?;
                let res = self.request("GET", &format!("/repos/{o}/{r}/pulls/{num}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    let mut out = json!({
                        "ok": true,
                        "number": d.get("number"),
                        "state": d.get("state"),
                        "title": d.get("title"),
                        "user": d.get("user").and_then(|u| u.get("login")),
                        "head": d.get("head").and_then(|h| h.get("ref")),
                        "base": d.get("base").and_then(|b| b.get("ref")),
                        "mergeable": d.get("mergeable"),
                        "body": truncate_utf8_bytes(d.get("body").and_then(Value::as_str).unwrap_or(""), 64 * 1024),
                        "html_url": d.get("html_url"),
                    });
                    if args.get("include_files").and_then(Value::as_bool) == Some(true) {
                        let fres = self.request("GET", &format!("/repos/{o}/{r}/pulls/{num}/files?per_page=100"), None, acct, false);
                        if fres.get("ok").and_then(Value::as_bool) == Some(true) {
                            let files: Vec<Value> = fres["data"]
                                .as_array()
                                .map(|arr| {
                                    arr.iter()
                                        .map(|f| {
                                            json!({
                                                "filename": f.get("filename"),
                                                "status": f.get("status"),
                                                "additions": f.get("additions"),
                                                "deletions": f.get("deletions"),
                                            })
                                        })
                                        .collect()
                                })
                                .unwrap_or_default();
                            out["files"] = Value::Array(files);
                        }
                    }
                    out
                }
            }
            "github_create_pull_request" => {
                let (o, r) = validate_owner_repo(args)?;
                let title = args.get("title").and_then(Value::as_str).unwrap_or("").trim();
                let head = args.get("head").and_then(Value::as_str).unwrap_or("").trim();
                let base = args.get("base").and_then(Value::as_str).unwrap_or("").trim();
                if title.is_empty() || head.is_empty() || base.is_empty() {
                    return Err("title, head, and base are required".to_string());
                }
                let draft = args.get("draft").and_then(Value::as_bool).unwrap_or(false);
                let mut payload = json!({ "title": title, "head": head, "base": base, "draft": draft });
                if let Some(b) = args.get("body").and_then(Value::as_str) {
                    payload["body"] = json!(b);
                }
                let res = self.request("POST", &format!("/repos/{o}/{r}/pulls"), Some(&payload), acct, true);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    json!({ "ok": true, "number": d.get("number"), "html_url": d.get("html_url"), "state": d.get("state") })
                }
            }
            "github_get_file_contents" => {
                let (o, r) = validate_owner_repo(args)?;
                let rel = validate_repo_path(args.get("path").and_then(Value::as_str))?;
                let mut ep = if rel.is_empty() {
                    format!("/repos/{o}/{r}/contents")
                } else {
                    format!("/repos/{o}/{r}/contents/{rel}")
                };
                if let Some(rf) = args.get("ref").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()) {
                    ep.push_str("?ref=");
                    ep.push_str(&url_encode_component(rf));
                }
                let res = self.request("GET", &ep, None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    if let Some(arr) = d.as_array() {
                        let entries: Vec<Value> = arr
                            .iter()
                            .map(|e| json!({ "name": e.get("name"), "path": e.get("path"), "type": e.get("type"), "size": e.get("size") }))
                            .collect();
                        json!({ "ok": true, "type": "dir", "entries": entries })
                    } else {
                        let content = d.get("content").and_then(Value::as_str).unwrap_or("");
                        let decoded = if d.get("encoding").and_then(Value::as_str) == Some("base64") && !content.is_empty() {
                            let raw = decode_lossy(content);
                            truncate_utf8_bytes(&String::from_utf8_lossy(&raw), 128 * 1024)
                        } else {
                            truncate_utf8_bytes(content, 128 * 1024)
                        };
                        json!({
                            "ok": true,
                            "type": d.get("type").and_then(Value::as_str).unwrap_or("file"),
                            "path": d.get("path"),
                            "sha": d.get("sha"),
                            "content": decoded,
                        })
                    }
                }
            }
            "github_search_repositories" => {
                let q = args.get("query").and_then(Value::as_str).unwrap_or("").trim();
                if q.is_empty() {
                    return Err("query is required".to_string());
                }
                let per_page = validate_pos_int(args.get("per_page"), 20, "per_page", Some(100))?;
                let page = validate_pos_int(args.get("page"), 1, "page", None)?;
                let ep = format!("/search/repositories?q={}&per_page={per_page}&page={page}", url_encode_component(q));
                let res = self.request("GET", &ep, None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let d = &res["data"];
                    let items: Vec<Value> = d
                        .get("items")
                        .and_then(Value::as_array)
                        .map(|arr| {
                            arr.iter()
                                .map(|r| {
                                    json!({
                                        "full_name": r.get("full_name"),
                                        "description": r.get("description"),
                                        "stargazers_count": r.get("stargazers_count"),
                                        "html_url": r.get("html_url"),
                                    })
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    json!({ "ok": true, "total_count": d.get("total_count"), "items": items })
                }
            }
            "github_list_workflow_runs" => {
                let (o, r) = validate_owner_repo(args)?;
                let per_page = validate_pos_int(args.get("per_page"), 15, "per_page", Some(100))?;
                let res = self.request("GET", &format!("/repos/{o}/{r}/actions/runs?per_page={per_page}"), None, acct, false);
                if res.get("ok").and_then(Value::as_bool) != Some(true) {
                    res
                } else {
                    let runs: Vec<Value> = res["data"]
                        .get("workflow_runs")
                        .and_then(Value::as_array)
                        .map(|arr| {
                            arr.iter()
                                .map(|r| {
                                    json!({
                                        "id": r.get("id"),
                                        "name": r.get("name"),
                                        "status": r.get("status"),
                                        "conclusion": r.get("conclusion"),
                                        "head_branch": r.get("head_branch"),
                                        "html_url": r.get("html_url"),
                                        "created_at": r.get("created_at"),
                                    })
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    json!({ "ok": true, "workflow_runs": runs })
                }
            }
            other => return Err(format!("Unknown tool: {other}")),
        };
        let is_err = result.get("ok").and_then(Value::as_bool) == Some(false);
        Ok(make_text_result(&result, is_err))
    }
}

pub fn run(args: &[String]) -> i32 {
    crate::cpu_tune::apply_background_priority(6, true);
    if let Some(first) = args.first().map(String::as_str) {
        if first == "--version" || first == "-v" {
            println!("{SERVER_NAME} {SERVER_VERSION}");
            return 0;
        }
        if first == "--help" || first == "-h" {
            println!("agy-mcp-github: Dockerless MCP stdio server for GitHub REST API.");
            return 0;
        }
    }
    let mut srv = GitHubMcp::new();
    serve_stdio(&mut srv)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mcp::handle_message;

    #[test]
    fn initialize_tools_and_traversal_validation() {
        let mut srv = GitHubMcp::new();
        let init = handle_message(&mut srv, &json!({"jsonrpc":"2.0","id":1,"method":"initialize","params":{}})).unwrap();
        assert_eq!(init["result"]["serverInfo"]["name"], "github");

        let list = handle_message(&mut srv, &json!({"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}})).unwrap();
        assert_eq!(list["result"]["tools"].as_array().unwrap().len(), 12);

        assert!(validate_repo_path(Some("a/../../etc/passwd")).is_err());
        assert!(validate_owner_repo(&json!({"owner":"../bad","repo":"x"})).is_err());
    }
}
