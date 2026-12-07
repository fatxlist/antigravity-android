use crate::cloud_proxy::anthropic::{build_anthropic_request_with_schemas, translate_unary, AnthropicStreamTranslator, ANTHROPIC_VERSION};
use crate::cloud_proxy::catalog::{inject_catalogue, inject_orchestrator_roles, SlotTable};
use crate::cloud_proxy::config::{normalize_endpoint_url, ConfigLoader, ConnectionConfig, ExternalModelsConfig, Protocol};
use crate::cloud_proxy::http_io::{read_http_request_from_reader, write_json, write_json_conn, write_sse_event, write_sse_headers, HttpRequest};
use crate::cloud_proxy::translate::{build_openai_request_with_schemas, extract_tool_schemas, floor_char_boundary, StreamTranslator, ToolSchemas};
use crate::cloud_proxy::ProxyArgs;
use memchr::memmem;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

// Never fall back to prod cloudcode-pa.googleapis.com: it lacks Antigravity daily models and returns 429.
pub const CLOUDCODE_DAILY: &str = "https://daily-cloudcode-pa.googleapis.com";
const MAX_ACTIVE_CONNS: usize = 64;
const CONNECT_RETRIES: usize = 3;
const CLOUDCODE_TRANSPORT_RETRIES: usize = 3;

pub fn resolve_cloudcode_upstream(override_url: Option<&str>) -> &str {
    override_url.unwrap_or(CLOUDCODE_DAILY)
}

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
    auth_token: Option<String>,
    active_conns: AtomicUsize,
}

pub fn authorize_and_strip_path(raw_path: &str, expected_token: Option<&str>) -> Option<String> {
    let Some(tok) = expected_token else {
        return Some(raw_path.to_string());
    };
    if tok.is_empty() {
        return None;
    }
    let rest = raw_path.strip_prefix("/p/")?;
    let sep = rest.find(|c| c == '/' || c == '?').unwrap_or(rest.len());
    let candidate = &rest[..sep];
    if !crate::gateway::constant_time_eq(candidate.as_bytes(), tok.as_bytes()) {
        return None;
    }
    let tail = &rest[sep..];
    if tail.is_empty() {
        Some("/".to_string())
    } else if tail.starts_with('?') {
        Some(format!("/{tail}"))
    } else {
        Some(tail.to_string())
    }
}

impl ProxyState {
    fn upstream(&self) -> &str {
        resolve_cloudcode_upstream(self.upstream_override.as_deref())
    }
}

struct WorkerPoolState {
    total: usize,
    idle: usize,
}

fn should_spawn_worker(total: usize, idle: usize, max_workers: usize) -> bool {
    idle == 0 && total < max_workers
}

pub fn serve(args: ProxyArgs) -> Result<(), String> {
    let listener = TcpListener::bind(("127.0.0.1", args.port))
        .map_err(|e| format!("bind 127.0.0.1:{} failed: {e}", args.port))?;

    // Pool idle connections per host; stale sockets are retried immediately on Transport Io errors.
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(180))
        .timeout_write(Duration::from_secs(30))
        .max_idle_connections(6)
        .max_idle_connections_per_host(4)
        .redirects(0)
        .build();

    let state = Arc::new(ProxyState {
        config_loader: ConfigLoader::new(args.config_path),
        slots: Mutex::new(SlotTable::load(args.slots_path)),
        agent,
        upstream_override: args.upstream_override,
        auth_token: args.auth_token,
        active_conns: AtomicUsize::new(0),
    });

    const WORKER_THREADS: usize = 24;
    const IDLE_TIMEOUT: Duration = Duration::from_secs(30);
    let queue: Arc<(Mutex<VecDeque<TcpStream>>, Condvar)> =
        Arc::new((Mutex::new(VecDeque::new()), Condvar::new()));
    let workers: Arc<Mutex<WorkerPoolState>> =
        Arc::new(Mutex::new(WorkerPoolState { total: 0, idle: 0 }));

    for incoming in listener.incoming() {
        let Ok(stream) = incoming else { continue };
        let cur = state.active_conns.load(Ordering::Relaxed);
        if cur >= MAX_ACTIVE_CONNS {
            let mut s = stream;
            let _ = write_json(&mut s, 503, b"{\"error\":\"too many concurrent connections\"}");
            continue;
        }
        state.active_conns.fetch_add(1, Ordering::Relaxed);
        let (lock, cv) = &*queue;
        if let Ok(mut guard) = lock.lock() {
            guard.push_back(stream);
            cv.notify_one();
        } else {
            state.active_conns.fetch_sub(1, Ordering::Relaxed);
            continue;
        }
        let should_spawn = if let Ok(mut w) = workers.lock() {
            if should_spawn_worker(w.total, w.idle, WORKER_THREADS) {
                w.total += 1;
                true
            } else {
                false
            }
        } else {
            false
        };
        if should_spawn {
            let q = Arc::clone(&queue);
            let st = Arc::clone(&state);
            let w = Arc::clone(&workers);
            let worker_fn = move || loop {
                let mut stream = {
                    let (lock, cv) = &*q;
                    let mut guard = match lock.lock() {
                        Ok(g) => g,
                        Err(_) => break,
                    };
                    if guard.is_empty() {
                        if let Ok(mut wp) = w.lock() {
                            wp.idle += 1;
                        }
                        while guard.is_empty() {
                            let (ng, res) = match cv.wait_timeout(guard, IDLE_TIMEOUT) {
                                Ok(pair) => pair,
                                Err(_) => {
                                    if let Ok(mut wp) = w.lock() {
                                        wp.idle = wp.idle.saturating_sub(1);
                                        wp.total = wp.total.saturating_sub(1);
                                    }
                                    return;
                                }
                            };
                            guard = ng;
                            if guard.is_empty() && res.timed_out() {
                                if let Ok(mut wp) = w.lock() {
                                    wp.idle = wp.idle.saturating_sub(1);
                                    wp.total = wp.total.saturating_sub(1);
                                }
                                return;
                            }
                        }
                        if let Ok(mut wp) = w.lock() {
                            wp.idle = wp.idle.saturating_sub(1);
                        }
                    }
                    guard.pop_front().unwrap()
                };
                let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
                let _ = stream.set_nodelay(true);
                handle_connection(&st, &mut stream);
                st.active_conns.fetch_sub(1, Ordering::Relaxed);
            };
            if std::thread::Builder::new()
                .name("agy-proxy-w".to_string())
                .stack_size(512 * 1024)
                .spawn(worker_fn.clone())
                .is_err()
            {
                std::thread::spawn(worker_fn);
            }
        }
    }
    Ok(())
}

fn wants_keep_alive(req: &HttpRequest) -> bool {
    !req.header("connection")
        .map(|v| v.to_ascii_lowercase().contains("close"))
        .unwrap_or(false)
}

fn handle_connection(state: &ProxyState, stream: &mut TcpStream) {
    const MAX_KEEPALIVE_REQS: usize = 64;
    let raw_stream = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut reader = BufReader::new(raw_stream);

    for req_idx in 0..MAX_KEEPALIVE_REQS {
        if req_idx > 0 {
            let idle_ms = if state.active_conns.load(Ordering::Relaxed) >= 8 {
                250
            } else {
                1500
            };
            let _ = stream.set_read_timeout(Some(Duration::from_millis(idle_ms)));
        }
        let mut req = match read_http_request_from_reader(&mut reader) {
            Ok(r) => {
                if req_idx > 0 {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
                }
                r
            }
            Err((code, msg)) => {
                if req_idx == 0 {
                    let body = serde_json::to_vec(&json!({ "error": msg })).unwrap_or_default();
                    write_json(stream, code, &body);
                }
                return;
            }
        };

        let keep_alive = wants_keep_alive(&req) && req_idx + 1 < MAX_KEEPALIVE_REQS;
        let raw_path_only = req.path.split('?').next().unwrap_or(&req.path);
        if req.method == "GET" && raw_path_only == "/healthz" {
            write_json_conn(stream, 200, b"{\"ok\":true}", keep_alive);
            if !keep_alive {
                return;
            }
            continue;
        }

        let Some(stripped_path) = authorize_and_strip_path(&req.path, state.auth_token.as_deref()) else {
            let body = br#"{"error":{"code":401,"message":"unauthorized","status":"UNAUTHENTICATED"}}"#;
            write_json_conn(stream, 401, body, false);
            return;
        };
        req.path = stripped_path;
        let path_only = req.path.split('?').next().unwrap_or(&req.path);

        if req.method == "POST" {
            match path_only {
                "/v1internal:fetchAvailableModels" => {
                    handle_metadata_rewrite(state, stream, &req, keep_alive, |doc, cfg, slots| {
                        inject_catalogue(doc, cfg, slots);
                    });
                    if !keep_alive {
                        return;
                    }
                    continue;
                }
                "/v1internal:listExperiments" => {
                    handle_metadata_rewrite(state, stream, &req, keep_alive, |doc, cfg, _| {
                        inject_orchestrator_roles(doc, cfg);
                    });
                    if !keep_alive {
                        return;
                    }
                    continue;
                }
                "/v1internal:streamGenerateContent" | "/v1internal:generateContent" => {
                    if let Some((model_id, envelope)) = parse_external_model_envelope(&req.body) {
                        let is_stream = path_only.ends_with("streamGenerateContent");
                        let ka = if is_stream { false } else { keep_alive };
                        handle_external_generate(state, stream, &model_id, &envelope, is_stream, ka);
                        if !ka {
                            return;
                        }
                        continue;
                    }
                }
                _ => {}
            }
        }

        if handle_passthrough(state, stream, &req, keep_alive) {
            continue;
        }
        return;
    }
}

pub fn parse_external_model_envelope(body: &[u8]) -> Option<(String, Value)> {
    // Fast zero-allocation bypass for standard Gemini passthrough payloads (up to 32 MiB).
    memmem::find(body, b"agy-ext-")?;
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
    keep_alive: bool,
) {
    let cfg = state.config_loader.load();
    let Some(conn) = find_connection(&cfg, model_id) else {
        let err = serde_json::to_vec(&json!({
            "error": { "code": 400, "message": format!("External model '{model_id}' is disabled or missing"), "status": "FAILED_PRECONDITION" }
        }))
        .unwrap_or_default();
        write_json_conn(stream, 400, &err, keep_alive);
        return;
    };

    let (endpoint, _) = match normalize_endpoint_url(&conn.base_url, conn.protocol) {
        Ok(u) => u,
        Err(msg) => {
            let err = serde_json::to_vec(&json!({ "error": { "code": 400, "message": msg } })).unwrap_or_default();
            write_json_conn(stream, 400, &err, keep_alive);
            return;
        }
    };

    let inner_req = envelope.get("request").unwrap_or(envelope);
    let tool_schemas: ToolSchemas = extract_tool_schemas(inner_req);

    let payload = match conn.protocol {
        Protocol::OpenAi => build_openai_request_with_schemas(inner_req, &conn, is_stream, Some(&tool_schemas)),
        Protocol::Anthropic => build_anthropic_request_with_schemas(inner_req, &conn, is_stream, Some(&tool_schemas)),
    };
    let payload = match payload {
        Ok(p) => p,
        Err(msg) => {
            let err = serde_json::to_vec(&json!({ "error": { "code": 400, "message": msg } })).unwrap_or_default();
            write_json_conn(stream, 400, &err, keep_alive);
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
                write_json_conn(stream, code, &err, keep_alive);
                return;
            }
            Err(ureq::Error::Transport(t)) => {
                last_err = t.to_string();
                if attempt + 1 < CONNECT_RETRIES {
                    if !(attempt == 0 && t.kind() == ureq::ErrorKind::Io) {
                        let delay = retry_delay_ms(attempt, None);
                        std::thread::sleep(Duration::from_millis(delay));
                    }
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
        write_json_conn(stream, last_status, &err, keep_alive);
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
            write_json_conn(stream, 200, &body, keep_alive);
        } else {
            let msg = extract_readable_error(&text);
            let err = serde_json::to_vec(&json!({
                "error": { "code": 502, "message": format!("Invalid upstream JSON: {msg}"), "status": "INTERNAL" }
            }))
            .unwrap_or_default();
            write_json_conn(stream, 502, &err, keep_alive);
        }
        return;
    }

    if write_sse_headers(stream).is_err() {
        return;
    }
    const MAX_SSE_LINE_BYTES: usize = 2 * 1024 * 1024;
    const MAX_SSE_FRAME_BYTES: usize = 4 * 1024 * 1024;

    enum ActiveTranslator {
        OpenAi(StreamTranslator),
        Anthropic(AnthropicStreamTranslator),
    }

    impl ActiveTranslator {
        fn feed(&mut self, ev_type: &str, data_str: &str) -> Vec<Value> {
            match self {
                Self::OpenAi(tr) => tr.feed_data(data_str),
                Self::Anthropic(tr) => {
                    tr.feed_event(if ev_type.is_empty() { "message" } else { ev_type }, data_str)
                }
            }
        }

        fn finish(&mut self) -> Vec<Value> {
            match self {
                Self::OpenAi(tr) => tr.finish(),
                Self::Anthropic(tr) => tr.finish(),
            }
        }
    }

    let mut translator = match conn.protocol {
        Protocol::OpenAi => ActiveTranslator::OpenAi(StreamTranslator::with_schemas(tool_schemas)),
        Protocol::Anthropic => {
            ActiveTranslator::Anthropic(AnthropicStreamTranslator::with_schemas(tool_schemas))
        }
    };

    let mut reader = BufReader::new(resp.into_reader());
    let mut byte_buf: Vec<u8> = Vec::with_capacity(4096);
    let mut data_buf = String::new();
    let mut event_type_buf = String::new();

    let flush_frame = |data_str: &str,
                       ev_type: &str,
                       tr: &mut ActiveTranslator,
                       out_stream: &mut TcpStream|
     -> bool {
        let evs = tr.feed(ev_type, data_str);
        for ev in evs {
            if let Ok(s) = serde_json::to_string(&ev) {
                if write_sse_event(out_stream, &s).is_err() {
                    return false;
                }
            }
        }
        true
    };

    loop {
        byte_buf.clear();
        let n = match reader
            .by_ref()
            .take((MAX_SSE_LINE_BYTES + 1) as u64)
            .read_until(b'\n', &mut byte_buf)
        {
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
        if byte_buf.len() > MAX_SSE_LINE_BYTES {
            let ev = json!({
                "error": {
                    "code": 502,
                    "message": "Upstream SSE line exceeded 2 MiB limit",
                    "status": "RESOURCE_EXHAUSTED"
                }
            });
            if let Ok(s) = serde_json::to_string(&ev) {
                let _ = write_sse_event(stream, &s);
            }
            break;
        }
        if n == 0 {
            if !data_buf.is_empty() {
                let _ = flush_frame(&data_buf, &event_type_buf, &mut translator, stream);
            }
            for ev in translator.finish() {
                if let Ok(s) = serde_json::to_string(&ev) {
                    let _ = write_sse_event(stream, &s);
                }
            }
            break;
        }

        let line = String::from_utf8_lossy(&byte_buf);
        let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
        if trimmed.is_empty() {
            if !data_buf.is_empty() {
                if !flush_frame(&data_buf, &event_type_buf, &mut translator, stream) {
                    return;
                }
                data_buf.clear();
                event_type_buf.clear();
            }
        } else if let Some(rest) = trimmed.strip_prefix("event:") {
            event_type_buf = rest.strip_prefix(' ').unwrap_or(rest).trim().to_string();
        } else if let Some(rest) = trimmed.strip_prefix("data:") {
            let payload_part = rest.strip_prefix(' ').unwrap_or(rest);
            if data_buf.len().saturating_add(payload_part.len()).saturating_add(1) > MAX_SSE_FRAME_BYTES {
                let ev = json!({
                    "error": {
                        "code": 502,
                        "message": "Upstream SSE frame exceeded 4 MiB limit",
                        "status": "RESOURCE_EXHAUSTED"
                    }
                });
                if let Ok(s) = serde_json::to_string(&ev) {
                    let _ = write_sse_event(stream, &s);
                }
                break;
            }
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
    let base = state.upstream();
    let url = format!("{base}{}", req.path);
    let mut last_err = String::new();

    for attempt in 0..CLOUDCODE_TRANSPORT_RETRIES {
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
            Ok(r) | Err(ureq::Error::Status(_, r)) => {
                return Ok((r, base.to_string()));
            }
            Err(ureq::Error::Transport(t)) => {
                last_err = t.to_string();
                if attempt + 1 < CLOUDCODE_TRANSPORT_RETRIES {
                    if !(attempt == 0 && t.kind() == ureq::ErrorKind::Io) {
                        std::thread::sleep(Duration::from_millis(250));
                    }
                }
            }
        }
    }

    Err(last_err)
}

fn handle_metadata_rewrite<F>(
    state: &ProxyState,
    stream: &mut TcpStream,
    req: &HttpRequest,
    keep_alive: bool,
    mutate: F,
) where
    F: FnOnce(&mut Value, &ExternalModelsConfig, &mut SlotTable),
{
    let (resp, _) = match forward_to_cloudcode(state, req, true) {
        Ok(r) => r,
        Err(e) => {
            let err = serde_json::to_vec(&json!({ "error": format!("upstream error: {e}") })).unwrap_or_default();
            write_json_conn(stream, 502, &err, keep_alive);
            return;
        }
    };

    let status = resp.status();
    let mut raw = Vec::new();
    let _ = resp.into_reader().take(8 * 1024 * 1024).read_to_end(&mut raw);

    if status != 200 {
        write_json_conn(stream, status, &raw, keep_alive);
        return;
    }

    if let Ok(mut doc) = serde_json::from_slice::<Value>(&raw) {
        let cfg = state.config_loader.load();
        if let Ok(mut slots) = state.slots.lock() {
            mutate(&mut doc, &cfg, &mut slots);
        }
        if let Ok(out) = serde_json::to_vec(&doc) {
            write_json_conn(stream, 200, &out, keep_alive);
            return;
        }
    }
    write_json_conn(stream, 200, &raw, keep_alive);
}

fn handle_passthrough(state: &ProxyState, stream: &mut TcpStream, req: &HttpRequest, keep_alive: bool) -> bool {
    let (resp, _) = match forward_to_cloudcode(state, req, false) {
        Ok(r) => r,
        Err(e) => {
            let err = serde_json::to_vec(&json!({ "error": format!("upstream error: {e}") })).unwrap_or_default();
            write_json_conn(stream, 502, &err, keep_alive);
            return keep_alive;
        }
    };

    let status = resp.status();
    let status_text = resp.status_text().to_string();
    let mut content_len: Option<u64> = None;
    let mut is_chunked = false;
    let mut head = format!("HTTP/1.1 {status} {status_text}\r\n");
    for name in resp.headers_names() {
        let ln = name.to_ascii_lowercase();
        if HOP_BY_HOP.contains(&ln.as_str()) {
            if ln == "transfer-encoding" {
                if let Some(val) = resp.header(&name) {
                    if val.to_ascii_lowercase().contains("chunked") {
                        is_chunked = true;
                    }
                }
            }
            continue;
        }
        if let Some(val) = resp.header(&name) {
            if ln == "content-length" {
                if let Ok(parsed) = val.trim().parse::<u64>() {
                    content_len = Some(parsed);
                }
            }
            head.push_str(&format!("{name}: {val}\r\n"));
        }
    }
    let can_keep_alive = keep_alive && !is_chunked && content_len.is_some();
    head.push_str(if can_keep_alive { "Connection: keep-alive\r\n\r\n" } else { "Connection: close\r\n\r\n" });
    if stream.write_all(head.as_bytes()).is_err() {
        return false;
    }
    let _ = stream.flush();

    let mut reader = resp.into_reader();
    let mut buf = [0u8; 16384];
    if let Some(expected) = content_len.filter(|_| can_keep_alive) {
        let mut remaining = expected;
        while remaining > 0 {
            let to_read = (remaining as usize).min(buf.len());
            match reader.read(&mut buf[..to_read]) {
                Ok(0) => return false,
                Ok(n) => {
                    if stream.write_all(&buf[..n]).is_err() {
                        return false;
                    }
                    remaining -= n as u64;
                }
                Err(_) => return false,
            }
        }
        let _ = stream.flush();
        return true;
    }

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
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn resolve_upstream_pins_daily_unless_overridden() {
        assert_eq!(resolve_cloudcode_upstream(None), CLOUDCODE_DAILY);
        assert_eq!(
            resolve_cloudcode_upstream(Some("http://127.0.0.1:9999")),
            "http://127.0.0.1:9999"
        );
    }

    #[test]
    fn forward_retries_transport_on_same_upstream_and_preserves_http_status() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let addr = listener.local_addr().unwrap();
        let base_url = format!("http://{addr}");

        let server_thread = std::thread::spawn(move || {
            // Conn 1: drop immediately to simulate stale/EOF socket -> Transport error
            if let Ok((s1, _)) = listener.accept() {
                drop(s1);
            }
            // Conn 2: read request, reply 200 OK
            if let Ok((mut s2, _)) = listener.accept() {
                let mut buf = [0u8; 1024];
                let _ = s2.read(&mut buf);
                let _ = s2.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}");
                let _ = s2.flush();
            }
            // Conn 3: read request, reply 429 Too Many Requests
            if let Ok((mut s3, _)) = listener.accept() {
                let mut buf = [0u8; 1024];
                let _ = s3.read(&mut buf);
                let _ = s3.write_all(b"HTTP/1.1 429 Too Many Requests\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}");
                let _ = s3.flush();
            }
        });

        let uniq = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let tmp = std::env::temp_dir();
        let state = ProxyState {
            config_loader: ConfigLoader::new(tmp.join(format!("agy_srv_cfg_{uniq}.json"))),
            slots: Mutex::new(SlotTable::load(tmp.join(format!("agy_srv_slots_{uniq}.json")))),
            agent: ureq::AgentBuilder::new()
                .timeout_connect(Duration::from_secs(5))
                .max_idle_connections(0)
                .max_idle_connections_per_host(0)
                .redirects(0)
                .build(),
            upstream_override: Some(base_url.clone()),
            auth_token: None,
            active_conns: AtomicUsize::new(0),
        };

        let req = HttpRequest {
            method: "POST".to_string(),
            path: "/v1internal:fetchAvailableModels".to_string(),
            headers: vec![("Content-Type".to_string(), "application/json".to_string())],
            body: b"{}".to_vec(),
        };

        let (resp1, used1) = forward_to_cloudcode(&state, &req, true).expect("transport retry should succeed");
        assert_eq!(resp1.status(), 200);
        assert_eq!(used1, base_url);

        let (resp2, used2) = forward_to_cloudcode(&state, &req, true).expect("429 should be returned directly");
        assert_eq!(resp2.status(), 429);
        assert_eq!(used2, base_url);

        let _ = server_thread.join();
    }

    #[test]
    fn parse_external_model_envelope_fast_rejects_non_external_and_accepts_external() {
        assert!(parse_external_model_envelope(b"not json at all").is_none());
        assert!(parse_external_model_envelope(br#"{"model":"gemini-4-neon","request":{}}"#).is_none());
        let (id, val) = parse_external_model_envelope(br#"{"model":"agy-ext-ds","request":{"x":1}}"#).unwrap();
        assert_eq!(id, "agy-ext-ds");
        assert_eq!(val["request"]["x"], 1);
    }

    #[test]
    fn worker_pool_spawns_only_when_no_idle_and_under_cap() {
        assert!(should_spawn_worker(0, 0, 8));
        assert!(should_spawn_worker(3, 0, 8));
        assert!(!should_spawn_worker(3, 1, 8));
        assert!(!should_spawn_worker(8, 0, 8));
    }
}
