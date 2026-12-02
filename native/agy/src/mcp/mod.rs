pub mod android;
pub mod browser;
pub mod github;

use serde_json::{json, Value};
use std::io::{self, BufRead, Write};

pub const SUPPORTED_PROTOCOL_VERSIONS: &[&str] = &["2025-06-18", "2025-03-26", "2024-11-05"];
pub const DEFAULT_PROTOCOL_VERSION: &str = "2024-11-05";

pub trait McpServer {
    fn name(&self) -> &'static str;
    fn version(&self) -> &'static str;
    fn tools(&self) -> Value;
    fn call_tool(&mut self, name: &str, args: &Value) -> Result<Value, String>;
}

pub fn rpc_result(id: Value, result: Value) -> Value {
    json!({ "jsonrpc": "2.0", "id": id, "result": result })
}

pub fn rpc_error(id: Value, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message }
    })
}

pub fn make_text_result(data: &Value, is_error: bool) -> Value {
    let text = match data {
        Value::String(s) => s.clone(),
        other => serde_json::to_string_pretty(other).unwrap_or_else(|_| other.to_string()),
    };
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": is_error,
    })
}

pub fn handle_message<S: McpServer>(server: &mut S, msg: &Value) -> Option<Value> {
    let Some(obj) = msg.as_object() else {
        return Some(rpc_error(Value::Null, -32600, "Invalid Request"));
    };
    let method_val = obj.get("method");
    let id = obj.get("id").cloned().unwrap_or(Value::Null);
    let has_id = obj.contains_key("id");
    let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));

    let Some(method) = method_val.and_then(Value::as_str).filter(|s| !s.is_empty()) else {
        return if !has_id {
            None
        } else {
            Some(rpc_error(id, -32600, "Missing method"))
        };
    };

    let is_notification = !has_id || method.starts_with("notifications/");
    if method == "notifications/initialized" || method.starts_with("notifications/") {
        return None;
    }

    match method {
        "initialize" => {
            let requested = params.get("protocolVersion").and_then(Value::as_str);
            let version = requested
                .filter(|v| SUPPORTED_PROTOCOL_VERSIONS.contains(v))
                .unwrap_or(DEFAULT_PROTOCOL_VERSION);
            Some(rpc_result(
                id,
                json!({
                    "protocolVersion": version,
                    "capabilities": { "tools": { "listChanged": false } },
                    "serverInfo": {
                        "name": server.name(),
                        "version": server.version(),
                    }
                }),
            ))
        }
        "ping" => Some(rpc_result(id, json!({}))),
        "tools/list" => Some(rpc_result(id, json!({ "tools": server.tools() }))),
        "tools/call" => {
            let Some(pobj) = params.as_object() else {
                return Some(rpc_error(id, -32602, "Invalid params: object expected"));
            };
            let tool_name = pobj.get("name").and_then(Value::as_str).unwrap_or("");
            let args = match pobj.get("arguments") {
                None | Some(Value::Null) => json!({}),
                Some(v) if v.is_object() => v.clone(),
                _ => return Some(rpc_error(id, -32602, "Invalid tool arguments: object expected")),
            };
            match server.call_tool(tool_name, &args) {
                Ok(res) => Some(rpc_result(id, res)),
                Err(err) if err.starts_with("Unknown tool:") => Some(rpc_error(id, -32602, &err)),
                Err(err) => Some(rpc_result(
                    id,
                    make_text_result(&json!({ "ok": false, "error": err }), true),
                )),
            }
        }
        _ if is_notification => None,
        _ => Some(rpc_error(id, -32601, &format!("Method not found: {method}"))),
    }
}

pub fn serve_stdio<S: McpServer>(server: &mut S) -> i32 {
    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut out = io::BufWriter::new(stdout.lock());
    let mut line = String::new();
    let mut reader = stdin.lock();

    loop {
        line.clear();
        match reader.read_line(&mut line) {
            Ok(0) => break,
            Ok(_) => {}
            Err(_) => break,
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let msg: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(e) => {
                let resp = rpc_error(Value::Null, -32700, &format!("Parse error: {e}"));
                let _ = writeln!(out, "{}", resp);
                let _ = out.flush();
                continue;
            }
        };
        if let Some(resp) = handle_message(server, &msg) {
            let _ = writeln!(out, "{}", resp);
            let _ = out.flush();
        }
    }
    0
}

pub fn truncate_utf8_bytes(text: &str, max_bytes: usize) -> String {
    let bytes = text.as_bytes();
    if bytes.len() <= max_bytes {
        return text.to_string();
    }
    let mut end = max_bytes;
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    format!(
        "{}\n...[truncated {} bytes]",
        &text[..end],
        bytes.len() - max_bytes
    )
}
