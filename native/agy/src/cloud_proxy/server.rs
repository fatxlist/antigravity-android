use crate::cloud_proxy::anthropic::{build_anthropic_request, translate_unary, AnthropicStreamTranslator, ANTHROPIC_VERSION};
use crate::cloud_proxy::catalog::{inject_catalogue, inject_orchestrator_roles, SlotTable};
use crate::cloud_proxy::config::{normalize_endpoint_url, ConfigLoader, ConnectionConfig, ExternalModelsConfig, Protocol};
use crate::cloud_proxy::http_io::{read_http_request, write_json, write_sse_event, write_sse_headers, HttpRequest};
use crate::cloud_proxy::translate::{build_openai_request, extract_tool_schemas, floor_char_boundary, StreamTranslator, ToolSchemas};
use crate::cloud_proxy::ProxyArgs;
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

const CLOUDCODE_DAILY: &str = "https://daily-cloudcode-pa.googleapis.com";
const CLOUDCODE_PROD: &str = "https://cloudcode-pa.googleapis.com";
const MAX_ACTIVE_CONNS: usize = 64;
const CONNECT_RETRIES: usize = 3;

pub fn is_retryable_status(code: u16) -> bool {
    matches!(code, 429 | 502 | 503)
}

pub fn retry_delay_ms(attempt: usize, retry_after: Option<&str>) -> u64 {
    if let Some(s) = retry_after.and_then(|v| v.trim().parse::<u64>().ok()) {
        if (1..=5).contains(&s) {
            return s * 1000;
        }
    }
    if attempt == 0 {
        1000
    } else {
        3000
    }
}

fn extract_readable_error(raw: &str) -> String {
    if let Ok(v) = serde_json::from_str::<Value>(raw) {
        if let Some(msg) = v
            .get("error")
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .or_else(|| v.get("message").and_then(Value::as_str))
            .or_else(|| v.get("error").and_then(Value::as_str))
        {
            return msg.to_string();
        }
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return "empty response body".to_string();
    }
    let end = floor_char_boundary(trimmed, 512);
    trimmed[..end].to_string()
}

fn grpc_status_for_http(code: u16) -> &'static str {
    match code {
        400 => "INVALID_ARGUMENT",
        401 => "UNAUTHENTICATED",
        403 => "PERMISSION_DENIED",
        404 => "NOT_FOUND",
        429 => "RESOURCE_EXHAUSTED",
        502 | 503 | 504 => "UNAVAILABLE",
        _ => "INTERNAL",
    }
}

const HOP_BY_HOP: [&str; 9] = [
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
    "host",
];

struct ProxyState {
    config_loader: ConfigLoader,
    slots: Mutex<SlotTable>,
    agent: ureq::Agent,
    upstream_override: Option<String>,
    preferred_upstream: RwLock<String>,
    active_conns: AtomicUsize,
}

impl ProxyState {
    fn upstreams(&self) -> Vec<String> {
        if let Some(ref ov) = self.upstream_override {
            return vec![ov.clone()];
        }
        let pref = self.preferred_upstream.read().map(|g| g.clone()).unwrap_or_else(|_| CLOUDCODE_DAILY.to_string());
        if pref == CLOUDCODE_PROD {
            vec![CLOUDCODE_PROD.to_string(), CLOUDCODE_DAILY.to_string()]
        } else {
            vec![CLOUDCODE_DAILY.to_string(), CLOUDCODE_PROD.to_string()]
        }
    }

    fn set_preferred(&self, url: &str) {
        if self.upstream_override.is_some() {
            return;
        }
        if let Ok(mut w) = self.preferred_upstream.write() {
            *w = url.to_string();
        }
    }
}

pub fn serve(args: ProxyArgs) -> Result<(), String> {
    let listener = TcpListener::bind(("127.0.0.1", args.port))
        .map_err(|e| format!("bind 127.0.0.1:{} failed: {e}", args.port))?;

    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .redirects(0)
        .build();

    let state = Arc::new(ProxyState {
        config_loader: ConfigLoader::new(args.config_path),
        slots: Mutex::new(SlotTable::load(args.slots_path)),
        agent,
        upstream_override: args.upstream_override,
        preferred_upstream: RwLock::new(CLOUDCODE_DAILY.to_string()),
        active_conns: AtomicUsize::new(0),
    });

    for incoming in listener.incoming() {
        let Ok(mut stream) = incoming else { continue };
        let cur = state.active_conns.load(Ordering::Relaxed);
        if cur >= MAX_ACTIVE_CONNS {
            let _ = write_json(&mut stream, 503, b"{\"error\":\"too many concurrent connections\"}");
            continue;
        }
        state.active_conns.fetch_add(1, Ordering::Relaxed);
        let st = Arc::clone(&state);
        std::thread::spawn(move || {
            let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
            let _ = stream.set_nodelay(true);
            handle_connection(&st, &mut stream);
            st.active_conns.fetch_sub(1, Ordering::Relaxed);
        });
    }
    Ok(())
}

fn handle_connection(state: &ProxyState, stream: &mut TcpStream) {
    let req = match read_http_request(stream) {
        Ok(r) => r,
        Err((code, msg)) => {
            let body = serde_json::to_vec(&json!({ "error": msg })).unwrap_or_default();
            write_json(stream, code, &body);
            return;
        }
    };

    let path_only = req.path.split('?').next().unwrap_or(&req.path);
    if req.method == "GET" && path_only == "/healthz" {
        write_json(stream, 200, b"{\"ok\":true}");
        return;
    }

    if req.method == "POST" {
        match path_only {
            "/v1internal:fetchAvailableModels" => {
                handle_metadata_rewrite(state, stream, &req, |doc, cfg, slots| {
                    inject_catalogue(doc, cfg, slots);
                });
                return;
            }
            "/v1internal:listExperiments" => {
                handle_metadata_rewrite(state, stream, &req, |doc, cfg, _| {
                    inject_orchestrator_roles(doc, cfg);
                });
                return;
            }
            "/v1internal:streamGenerateContent" | "/v1internal:generateContent" => {
                if let Some((model_id, envelope)) = parse_external_model_envelope(&req.body) {
                    let is_stream = path_only.ends_with("streamGenerateContent");
                    handle_external_generate(state, stream, &model_id, &envelope, is_stream);
                    return;
                }
            }
            _ => {}
        }
    }

    handle_passthrough(state, stream, &req);
}

fn parse_external_model_envelope(body: &[u8]) -> Option<(String, Value)> {
    let doc: Value = serde_json::from_slice(body).ok()?;
    let model = doc.get("model").and_then(Value::as_str)?;
    if model.starts_with("agy-ext-") {
        Some((model.to_string(), doc))
    } else {
        None
    }
}

fn find_connection(cfg: &ExternalModelsConfig, model_id: &str) -> Option<ConnectionConfig> {
    if !cfg.enabled {
        return None;
    }
    cfg.connections
        .iter()
        .find(|c| c.is_usable() && c.model_id() == model_id)
        .cloned()
}

fn handle_external_generate(
    state: &ProxyState,
    stream: &mut TcpStream,
    model_id: &str,
    envelope: &Value,
    is_stream: bool,
) {
    let cfg = state.config_loader.load();
    let Some(conn) = find_connection(&cfg, model_id) else {
        let err = serde_json::to_vec(&json!({
            "error": { "code": 400, "message": format!("External model '{model_id}' is disabled or missing"), "status": "FAILED_PRECONDITION" }
        }))
        .unwrap_or_default();
        write_json(stream, 400, &err);
        return;
    };

    let (endpoint, _) = match normalize_endpoint_url(&conn.base_url, conn.protocol) {
        Ok(u) => u,
        Err(msg) => {
            let err = serde_json::to_vec(&json!({ "error": { "code": 400, "message": msg } })).unwrap_or_default();
            write_json(stream, 400, &err);
            return;
        }
    };

    let inner_req = envelope.get("request").unwrap_or(envelope);
    let tool_schemas: ToolSchemas = extract_tool_schemas(inner_req);

    let payload = match conn.protocol {
        Protocol::OpenAi => build_openai_request(inner_req, &conn, is_stream),
        Protocol::Anthropic => build_anthropic_request(inner_req, &conn, is_stream),
    };
    let payload = match payload {
        Ok(p) => p,
        Err(msg) => {
            let err = serde_json::to_vec(&json!({ "error": { "code": 400, "message": msg } })).unwrap_or_default();
            write_json(stream, 400, &err);
            return;
        }
    };

    let payload_bytes = serde_json::to_vec(&payload).unwrap_or_default();
    let mut resp_opt = None;
    let mut last_err = String::new();
    let mut last_status: u16 = 502;

    for attempt in 0..CONNECT_RETRIES {
        let mut req = state
            .agent
            .post(&endpoint)
            .set("Content-Type", "application/json")
            .set("Accept", if is_stream { "text/event-stream" } else { "application/json" });
        match conn.protocol {
            Protocol::OpenAi => {
                req = req.set("Authorization", &format!("Bearer {}", conn.api_key));
            }
            Protocol::Anthropic => {
                req = req
                    .set("x-api-key", &conn.api_key)
                    .set("anthropic-version", ANTHROPIC_VERSION);
            }
        }
        match req.send_bytes(&payload_bytes) {
            Ok(r) => {
                resp_opt = Some(r);
                break;
            }
            Err(ureq::Error::Status(code, r)) => {
                let raw_msg = r.into_string().unwrap_or_default();
                if is_retryable_status(code) && attempt + 1 < CONNECT_RETRIES {
                    let delay = retry_delay_ms(attempt, None);
                    last_err = format!("Upstream HTTP {code}: {}", extract_readable_error(&raw_msg));
                    last_status = code;
                    std::thread::sleep(Duration::from_millis(delay));
                    continue;
                }
                let msg = extract_readable_error(&raw_msg);
                let err = serde_json::to_vec(&json!({
                    "error": {
                        "code": code,
                        "message": format!("Upstream HTTP {code}: {msg}"),
                        "status": grpc_status_for_http(code)
                    }
                }))
                .unwrap_or_default();
                write_json(stream, code, &err);
                return;
            }
            Err(ureq::Error::Transport(t)) => {
                last_err = t.to_string();
                if attempt + 1 < CONNECT_RETRIES {
                    let delay = retry_delay_ms(attempt, None);
                    std::thread::sleep(Duration::from_millis(delay));
                }
            }
        }
    }

    let Some(resp) = resp_opt else {
        let err = serde_json::to_vec(&json!({
            "error": {
                "code": last_status,
                "message": format!("Upstream unreachable: {last_err}"),
                "status": grpc_status_for_http(last_status)
            }
        }))
        .unwrap_or_default();
        write_json(stream, last_status, &err);
        return;
    };

    if !is_stream {
        let text = resp.into_string().unwrap_or_default();
        if let Ok(v) = serde_json::from_str::<Value>(&text) {
            let mut evs = match conn.protocol {
                Protocol::OpenAi => {
                    let mut tr = StreamTranslator::with_schemas(tool_schemas);
                    let mut e = tr.feed_data(&serde_json::to_string(&json!({
                        "choices": v.get("choices").cloned().unwrap_or_else(|| json!([])),
                        "usage": v.get("usage").cloned()
                    })).unwrap_or_default());
                    if e.is_empty() {
                        e = tr.finish();
                    }
                    e
                }
                Protocol::Anthropic => vec![translate_unary(&v, &tool_schemas)],
            };
            if evs.is_empty() {
                evs.push(json!({}));
            }
            let body = evs
                .first()
                .and_then(|e| serde_json::to_vec(e).ok())
                .unwrap_or_else(|| b"{}".to_vec());
            write_json(stream, 200, &body);
        } else {
            let msg = extract_readable_error(&text);
            let err = serde_json::to_vec(&json!({
                "error": { "code": 502, "message": format!("Invalid upstream JSON: {msg}"), "status": "INTERNAL" }
            }))
            .unwrap_or_default();
            write_json(stream, 502, &err);
        }
        return;
    }

    if write_sse_headers(stream).is_err() {
        return;
    }
    let mut reader = BufReader::new(resp.into_reader());
    let mut line = String::new();
    let mut data_buf = String::new();
    let mut event_type_buf = String::new();

    let flush_frame = |data_str: &str,
                       ev_type: &str,
                       oai_tr: &mut StreamTranslator,
                       ant_tr: &mut AnthropicStreamTranslator,
                       out_stream: &mut TcpStream|
     -> bool {
        let evs = match conn.protocol {
            Protocol::OpenAi => oai_tr.feed_data(data_str),
            Protocol::Anthropic => ant_tr.feed_event(if ev_type.is_empty() { "message" } else { ev_type }, data_str),
        };
        for ev in evs {
            if let Ok(s) = serde_json::to_string(&ev) {
                if write_sse_event(out_stream, &s).is_err() {
                    return false;
                }
            }
        }
        true
    };

    let mut oai_tr = StreamTranslator::with_schemas(tool_schemas.clone());
    let mut ant_tr = AnthropicStreamTranslator::with_schemas(tool_schemas);

    loop {
        line.clear();
        let n = match reader.read_line(&mut line) {
            Ok(n) => n,
            Err(e) => {
                let ev = json!({
                    "error": {
                        "code": 502,
                        "message": format!("Upstream stream interrupted: {e}"),
                        "status": "UNAVAILABLE"
                    }
                });
                if let Ok(s) = serde_json::to_string(&ev) {
                    let _ = write_sse_event(stream, &s);
                }
                break;
            }
        };
        if n == 0 {
            if !data_buf.is_empty() {
                let _ = flush_frame(&data_buf, &event_type_buf, &mut oai_tr, &mut ant_tr, stream);
            }
            let evs = match conn.protocol {
                Protocol::OpenAi => oai_tr.finish(),
                Protocol::Anthropic => ant_tr.finish(),
            };
            for ev in evs {
                if let Ok(s) = serde_json::to_string(&ev) {
                    let _ = write_sse_event(stream, &s);
                }
            }
            break;
        }

        let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
        if trimmed.is_empty() {
            if !data_buf.is_empty() {
                if !flush_frame(&data_buf, &event_type_buf, &mut oai_tr, &mut ant_tr, stream) {
                    return;
                }
                data_buf.clear();
                event_type_buf.clear();
            }
        } else if let Some(rest) = trimmed.strip_prefix("event:") {
            event_type_buf = rest.strip_prefix(' ').unwrap_or(rest).trim().to_string();
        } else if let Some(rest) = trimmed.strip_prefix("data:") {
            let payload_part = rest.strip_prefix(' ').unwrap_or(rest);
            if !data_buf.is_empty() {
                data_buf.push('\n');
            }
            data_buf.push_str(payload_part);
        }
    }
}

fn forward_to_cloudcode(
    state: &ProxyState,
    req: &HttpRequest,
    strip_accept_encoding: bool,
) -> Result<(ureq::Response, String), String> {
    let upstreams = state.upstreams();
    let mut last_resp: Option<(ureq::Response, String)> = None;
    let mut last_err = String::new();

    for (idx, base) in upstreams.iter().enumerate() {
        let url = format!("{base}{}", req.path);
        let mut out = state.agent.request(&req.method, &url);
        for (k, v) in &req.headers {
            let lk = k.to_ascii_lowercase();
            if HOP_BY_HOP.contains(&lk.as_str()) || lk == "content-length" {
                continue;
            }
            if strip_accept_encoding && lk == "accept-encoding" {
                continue;
            }
            out = out.set(k, v);
        }

        let res = if req.body.is_empty() {
            out.call()
        } else {
            out.send_bytes(&req.body)
        };

        match res {
            Ok(r) => {
                state.set_preferred(base);
                return Ok((r, base.clone()));
            }
            Err(ureq::Error::Status(code, r)) => {
                let should_retry = idx + 1 < upstreams.len() && (code == 401 || code == 403 || code == 404 || code >= 500);
                if should_retry {
                    last_resp = Some((r, base.clone()));
                    continue;
                }
                return Ok((r, base.clone()));
            }
            Err(ureq::Error::Transport(t)) => {
                last_err = t.to_string();
            }
        }
    }

    if let Some(r) = last_resp {
        return Ok(r);
    }
    Err(last_err)
}

fn handle_metadata_rewrite<F>(state: &ProxyState, stream: &mut TcpStream, req: &HttpRequest, mutate: F)
where
    F: FnOnce(&mut Value, &ExternalModelsConfig, &mut SlotTable),
{
    let (resp, _) = match forward_to_cloudcode(state, req, true) {
        Ok(r) => r,
        Err(e) => {
            let err = serde_json::to_vec(&json!({ "error": format!("upstream error: {e}") })).unwrap_or_default();
            write_json(stream, 502, &err);
            return;
        }
    };

    let status = resp.status();
    let mut raw = Vec::new();
    let _ = resp.into_reader().take(8 * 1024 * 1024).read_to_end(&mut raw);

    if status != 200 {
        write_json(stream, status, &raw);
        return;
    }

    if let Ok(mut doc) = serde_json::from_slice::<Value>(&raw) {
        let cfg = state.config_loader.load();
        if let Ok(mut slots) = state.slots.lock() {
            mutate(&mut doc, &cfg, &mut slots);
        }
        if let Ok(out) = serde_json::to_vec(&doc) {
            write_json(stream, 200, &out);
            return;
        }
    }
    write_json(stream, 200, &raw);
}

fn handle_passthrough(state: &ProxyState, stream: &mut TcpStream, req: &HttpRequest) {
    let (resp, _) = match forward_to_cloudcode(state, req, false) {
        Ok(r) => r,
        Err(e) => {
            let err = serde_json::to_vec(&json!({ "error": format!("upstream error: {e}") })).unwrap_or_default();
            write_json(stream, 502, &err);
            return;
        }
    };

    let status = resp.status();
    let status_text = resp.status_text().to_string();
    let mut head = format!("HTTP/1.1 {status} {status_text}\r\n");
    for name in resp.headers_names() {
        let ln = name.to_ascii_lowercase();
        if HOP_BY_HOP.contains(&ln.as_str()) {
            continue;
        }
        if let Some(val) = resp.header(&name) {
            head.push_str(&format!("{name}: {val}\r\n"));
        }
    }
    head.push_str("Connection: close\r\n\r\n");
    if stream.write_all(head.as_bytes()).is_err() {
        return;
    }
    let _ = stream.flush();

    let mut reader = resp.into_reader();
    let mut buf = [0u8; 16384];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if stream.write_all(&buf[..n]).is_err() {
                    break;
                }
                let _ = stream.flush();
            }
            Err(_) => break,
        }
    }
}
