use crate::cloud_proxy::config::ConnectionConfig;
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet};

pub const PLACEHOLDER_THOUGHT_SIG: &str = "skip_thought_signature_validator";
pub type ToolSchemas = HashMap<String, Value>;

const INTEGER_KEYWORDS: [&str; 6] = [
    "minItems",
    "maxItems",
    "minLength",
    "maxLength",
    "minProperties",
    "maxProperties",
];

const ARG_ALIAS_GROUPS: [&[&str]; 9] = [
    &["command", "cmd", "command_line", "CommandLine", "shell_command"],
    &["path", "file_path", "filepath", "file", "Path", "AbsolutePath", "TargetFile"],
    &["content", "contents", "text", "code", "body", "Content", "CodeContent"],
    &["query", "pattern", "search", "regex", "Query"],
    &["directory", "dir", "cwd", "Cwd", "SearchPath", "DirectoryPath"],
    &["target", "old_str", "old_string", "Target", "TargetContent"],
    &["replacement", "new_str", "new_string", "Replacement", "ReplacementContent"],
    &["start_line", "StartLine", "from_line"],
    &["end_line", "EndLine", "to_line"],
];

pub fn normalize_schema(schema: &Value) -> Value {
    match schema {
        Value::Array(arr) => Value::Array(arr.iter().map(normalize_schema).collect()),
        Value::Object(map) => {
            let mut out = Map::new();
            for (k, v) in map {
                if k == "$schema" {
                    continue;
                }
                if k == "type" {
                    if let Some(s) = v.as_str() {
                        out.insert(k.clone(), Value::String(s.to_ascii_lowercase()));
                        continue;
                    }
                }
                if INTEGER_KEYWORDS.contains(&k.as_str()) {
                    if let Some(s) = v.as_str() {
                        if let Ok(n) = s.parse::<u64>() {
                            out.insert(k.clone(), json!(n));
                            continue;
                        }
                    }
                }
                out.insert(k.clone(), normalize_schema(v));
            }
            Value::Object(out)
        }
        other => other.clone(),
    }
}

pub(crate) fn normalize_tool_parameters(decl: &Value) -> Value {
    let Some(raw) = decl
        .get("parametersJsonSchema")
        .or_else(|| decl.get("parameters"))
    else {
        return json!({"type": "object", "properties": {}});
    };
    let mut norm = normalize_schema(raw);
    if let Some(obj) = norm.as_object_mut() {
        if !obj.contains_key("type") {
            obj.insert("type".to_string(), Value::String("object".to_string()));
        }
    }
    norm
}

pub fn extract_tool_schemas(gemini_req: &Value) -> ToolSchemas {
    let mut out = ToolSchemas::new();
    if let Some(tool_groups) = gemini_req.get("tools").and_then(Value::as_array) {
        for group in tool_groups {
            if let Some(decls) = group.get("functionDeclarations").and_then(Value::as_array) {
                for decl in decls {
                    if let Some(name) = decl.get("name").and_then(Value::as_str) {
                        if !name.is_empty() {
                            out.insert(name.to_string(), normalize_tool_parameters(decl));
                        }
                    }
                }
            }
        }
    }
    out
}

pub(crate) fn is_safe_image_mime(mime: &str) -> bool {
    !mime.is_empty()
        && mime.len() <= 64
        && mime.starts_with("image/")
        && mime
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'/' | b'+' | b'-' | b'.'))
}

pub(crate) fn floor_char_boundary(s: &str, max_bytes: usize) -> usize {
    if max_bytes >= s.len() {
        return s.len();
    }
    let mut idx = max_bytes;
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    idx
}

pub(crate) fn ceil_char_boundary(s: &str, min_bytes: usize) -> usize {
    if min_bytes >= s.len() {
        return s.len();
    }
    let mut idx = min_bytes;
    while idx < s.len() && !s.is_char_boundary(idx) {
        idx += 1;
    }
    idx
}

pub(crate) fn estimate_value_bytes(v: &Value) -> usize {
    match v {
        Value::Null => 4,
        Value::Bool(_) => 5,
        Value::Number(n) => {
            if let Some(u) = n.as_u64() {
                if u == 0 { 1 } else { u.ilog10() as usize + 1 }
            } else if let Some(i) = n.as_i64() {
                1 + i.unsigned_abs().ilog10() as usize + 1
            } else {
                16
            }
        }
        Value::String(s) => s.len(),
        Value::Array(arr) => 2 + arr.iter().map(estimate_value_bytes).sum::<usize>() + arr.len().saturating_sub(1),
        Value::Object(map) => {
            2 + map
                .iter()
                .map(|(k, val)| k.len() + 1 + estimate_value_bytes(val))
                .sum::<usize>()
                + map.len().saturating_sub(1)
        }
    }
}

pub(crate) fn compact_text_if_large(s: &str) -> Option<String> {
    if s.len() <= 2000 {
        return None;
    }
    let orig = s.len();
    let prefix_end = floor_char_boundary(s, 600);
    let suffix_start = ceil_char_boundary(s, orig.saturating_sub(300));
    Some(format!(
        "{}\n...[compacted {orig} bytes]...\n{}",
        &s[..prefix_end],
        &s[suffix_start..]
    ))
}

enum UserPart {
    Text(String),
    Image { mime: String, data: String },
}

fn inline_data_parts(part: &Value, conn: &ConnectionConfig) -> Option<UserPart> {
    let inline = part.get("inlineData")?;
    let mime = inline
        .get("mimeType")
        .and_then(Value::as_str)
        .unwrap_or("application/octet-stream");
    let data = inline.get("data").and_then(Value::as_str).unwrap_or("");
    if conn.supports_images && is_safe_image_mime(mime) && !data.is_empty() {
        Some(UserPart::Image {
            mime: mime.to_string(),
            data: data.to_string(),
        })
    } else {
        Some(UserPart::Text(format!("[Attachment omitted: {mime}]")))
    }
}

fn extract_text_or_placeholder(part: &Value) -> Option<String> {
    if let Some(t) = part.get("text").and_then(Value::as_str) {
        return Some(t.to_string());
    }
    if let Some(inline) = part.get("inlineData") {
        let mime = inline.get("mimeType").and_then(Value::as_str).unwrap_or("application/octet-stream");
        return Some(format!("[Attachment omitted: {mime}]"));
    }
    if let Some(file_data) = part.get("fileData") {
        let mime = file_data.get("mimeType").and_then(Value::as_str).unwrap_or("file");
        return Some(format!("[File omitted: {mime}]"));
    }
    None
}

fn sanitize_openai_messages(raw_messages: Vec<Value>) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::new();
    let mut pending_ids: Vec<String> = Vec::new();
    let mut pending_set: HashSet<String> = HashSet::new();

    for msg in raw_messages {
        let role = msg.get("role").and_then(Value::as_str).unwrap_or("");
        if role == "tool" {
            let tid = msg.get("tool_call_id").and_then(Value::as_str).unwrap_or("");
            if pending_set.remove(tid) {
                pending_ids.retain(|x| x != tid);
                out.push(msg);
            }
            continue;
        }
        if !pending_ids.is_empty() {
            for orphan_id in pending_ids.drain(..) {
                pending_set.remove(&orphan_id);
                out.push(json!({
                    "role": "tool",
                    "tool_call_id": orphan_id,
                    "content": "{\"error\":\"interrupted\"}"
                }));
            }
        }
        if role == "assistant" {
            if let Some(tcs) = msg.get("tool_calls").and_then(Value::as_array) {
                for tc in tcs {
                    if let Some(id) = tc.get("id").and_then(Value::as_str) {
                        if !id.is_empty() {
                            pending_ids.push(id.to_string());
                            pending_set.insert(id.to_string());
                        }
                    }
                }
            }
        }
        out.push(msg);
    }

    for orphan_id in pending_ids.drain(..) {
        out.push(json!({
            "role": "tool",
            "tool_call_id": orphan_id,
            "content": "{\"error\":\"interrupted\"}"
        }));
    }
    out
}

pub fn build_openai_request(gemini_req: &Value, conn: &ConnectionConfig, stream: bool) -> Result<Value, String> {
    build_openai_request_with_schemas(gemini_req, conn, stream, None)
}

pub fn build_openai_request_with_schemas(
    gemini_req: &Value,
    conn: &ConnectionConfig,
    stream: bool,
    precomputed_schemas: Option<&ToolSchemas>,
) -> Result<Value, String> {
    let mut raw_messages: Vec<Value> = Vec::new();
    let mut pending_calls: Vec<(String, String)> = Vec::new();
    let mut pending_user_parts: Vec<UserPart> = Vec::new();
    let mut call_seq: usize = 0;

    if let Some(sys_parts) = gemini_req
        .get("systemInstruction")
        .and_then(|s| s.get("parts"))
        .and_then(Value::as_array)
    {
        let sys_text: String = sys_parts
            .iter()
            .filter_map(extract_text_or_placeholder)
            .collect::<Vec<_>>()
            .join("");
        if !sys_text.is_empty() {
            raw_messages.push(json!({ "role": "system", "content": sys_text }));
        }
    }

    fn build_user_content(parts: Vec<UserPart>) -> Value {
        if parts.iter().all(|p| matches!(p, UserPart::Text(_))) {
            let joined = parts
                .into_iter()
                .map(|p| match p {
                    UserPart::Text(t) => t,
                    _ => unreachable!(),
                })
                .collect::<Vec<_>>()
                .join("");
            return Value::String(joined);
        }
        let mut blocks = Vec::new();
        let mut text_buf = String::new();
        for p in parts {
            match p {
                UserPart::Text(t) => text_buf.push_str(&t),
                UserPart::Image { mime, data } => {
                    if !text_buf.is_empty() {
                        blocks.push(json!({ "type": "text", "text": std::mem::take(&mut text_buf) }));
                    }
                    blocks.push(json!({
                        "type": "image_url",
                        "image_url": { "url": format!("data:{mime};base64,{data}") }
                    }));
                }
            }
        }
        if !text_buf.is_empty() {
            blocks.push(json!({ "type": "text", "text": text_buf }));
        }
        Value::Array(blocks)
    }

    let flush_user = |pending_calls: &Vec<(String, String)>,
                      pending_user_parts: &mut Vec<UserPart>,
                      raw_messages: &mut Vec<Value>| {
        if !pending_calls.is_empty() || pending_user_parts.is_empty() {
            return;
        }
        let content = build_user_content(std::mem::take(pending_user_parts));
        raw_messages.push(json!({ "role": "user", "content": content }));
    };

    if let Some(contents) = gemini_req.get("contents").and_then(Value::as_array) {
        for item in contents {
            let role = item.get("role").and_then(Value::as_str).unwrap_or("user");
            let mut non_resp_parts: Vec<&Value> = Vec::new();

            if let Some(parts) = item.get("parts").and_then(Value::as_array) {
                for part in parts {
                    if let Some(fr) = part.get("functionResponse") {
                        let resp_id = fr.get("id").and_then(Value::as_str).unwrap_or("");
                        let resp_name = fr.get("name").and_then(Value::as_str).unwrap_or("");
                        let pos = pending_calls.iter().position(|(cid, cname)| {
                            if !resp_id.is_empty() {
                                cid == resp_id
                            } else {
                                cname == resp_name
                            }
                        });
                        if let Some(idx) = pos {
                            let (call_id, _) = pending_calls.remove(idx);
                            let resp_val = fr.get("response");
                            let content_str = match resp_val {
                                Some(Value::String(s)) => s.clone(),
                                Some(other) => serde_json::to_string(other).unwrap_or_else(|_| "{}".to_string()),
                                None => "{}".to_string(),
                            };
                            raw_messages.push(json!({
                                "role": "tool",
                                "tool_call_id": call_id,
                                "content": content_str
                            }));
                        }
                    } else {
                        non_resp_parts.push(part);
                    }
                }
            }

            if role == "model" {
                flush_user(&pending_calls, &mut pending_user_parts, &mut raw_messages);
                if non_resp_parts.is_empty() {
                    continue;
                }
                let mut text_buf = String::new();
                let mut thought_buf = String::new();
                let mut tool_calls: Vec<Value> = Vec::new();

                for part in non_resp_parts {
                    if let Some(fc) = part.get("functionCall") {
                        let name = fc.get("name").and_then(Value::as_str).unwrap_or("").trim();
                        if name.is_empty() {
                            continue;
                        }
                        call_seq += 1;
                        let cid = fc
                            .get("id")
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty())
                            .map(ToString::to_string)
                            .unwrap_or_else(|| format!("call_history_{call_seq}"));
                        let args_str = serde_json::to_string(fc.get("args").unwrap_or(&json!({})))
                            .unwrap_or_else(|_| "{}".to_string());
                        tool_calls.push(json!({
                            "id": cid,
                            "type": "function",
                            "function": { "name": name, "arguments": args_str }
                        }));
                        pending_calls.push((cid, name.to_string()));
                    } else if part.get("thought").and_then(Value::as_bool) == Some(true) {
                        if let Some(t) = part.get("text").and_then(Value::as_str) {
                            thought_buf.push_str(t);
                        }
                    } else if let Some(t) = extract_text_or_placeholder(part) {
                        text_buf.push_str(&t);
                    }
                }

                let mut msg = Map::new();
                msg.insert("role".to_string(), Value::String("assistant".to_string()));
                msg.insert(
                    "content".to_string(),
                    if text_buf.is_empty() { Value::Null } else { Value::String(text_buf) },
                );
                if !thought_buf.is_empty() {
                    msg.insert("reasoning_content".to_string(), Value::String(thought_buf));
                }
                if !tool_calls.is_empty() {
                    msg.insert("tool_calls".to_string(), Value::Array(tool_calls));
                }
                raw_messages.push(Value::Object(msg));
            } else {
                for part in non_resp_parts {
                    if let Some(t) = part.get("text").and_then(Value::as_str) {
                        pending_user_parts.push(UserPart::Text(t.to_string()));
                    } else if let Some(ip) = inline_data_parts(part, conn) {
                        pending_user_parts.push(ip);
                    } else if let Some(file_data) = part.get("fileData") {
                        let mime = file_data
                            .get("mimeType")
                            .and_then(Value::as_str)
                            .unwrap_or("file");
                        pending_user_parts.push(UserPart::Text(format!("[File omitted: {mime}]")));
                    }
                }
                flush_user(&pending_calls, &mut pending_user_parts, &mut raw_messages);
            }
        }
    }

    flush_user(&pending_calls, &mut pending_user_parts, &mut raw_messages);
    let mut messages = sanitize_openai_messages(raw_messages);
    compact_openai_messages(
        &mut messages,
        conn.compact_threshold_tokens,
        conn.keep_recent_messages,
    );

    let mut payload = Map::new();
    payload.insert("model".to_string(), Value::String(conn.model.clone()));
    payload.insert("messages".to_string(), Value::Array(messages));
    payload.insert("stream".to_string(), Value::Bool(stream));
    if stream {
        payload.insert("stream_options".to_string(), json!({ "include_usage": true }));
    }

    if let Some(gen_cfg) = gemini_req.get("generationConfig") {
        if let Some(t) = gen_cfg.get("temperature").and_then(Value::as_f64) {
            payload.insert("temperature".to_string(), json!(t));
        }
        if let Some(tp) = gen_cfg.get("topP").and_then(Value::as_f64) {
            payload.insert("top_p".to_string(), json!(tp));
        }
        if let Some(max_out) = gen_cfg.get("maxOutputTokens").and_then(Value::as_u64) {
            payload.insert("max_tokens".to_string(), json!(max_out.min(conn.max_output_tokens)));
        }
        if let Some(stops) = gen_cfg.get("stopSequences").and_then(Value::as_array) {
            if !stops.is_empty() {
                payload.insert("stop".to_string(), Value::Array(stops.clone()));
            }
        }
    }

    let calling_cfg = gemini_req.get("toolConfig").and_then(|tc| tc.get("functionCallingConfig"));
    let allowed_names: Option<HashSet<&str>> = calling_cfg
        .and_then(|c| c.get("allowedFunctionNames"))
        .and_then(Value::as_array)
        .map(|arr| arr.iter().filter_map(Value::as_str).collect());

    let mut tools_out: Vec<Value> = Vec::new();
    if let Some(tool_groups) = gemini_req.get("tools").and_then(Value::as_array) {
        for group in tool_groups {
            if let Some(decls) = group.get("functionDeclarations").and_then(Value::as_array) {
                for decl in decls {
                    let Some(name) = decl.get("name").and_then(Value::as_str) else { continue };
                    if let Some(ref allow) = allowed_names {
                        if !allow.contains(name) {
                            continue;
                        }
                    }
                    let mut fn_obj = Map::new();
                    fn_obj.insert("name".to_string(), Value::String(name.to_string()));
                    if let Some(desc) = decl.get("description").and_then(Value::as_str) {
                        if !desc.is_empty() {
                            fn_obj.insert("description".to_string(), Value::String(desc.to_string()));
                        }
                    }
                    let params = precomputed_schemas
                        .and_then(|s| s.get(name))
                        .cloned()
                        .unwrap_or_else(|| normalize_tool_parameters(decl));
                    fn_obj.insert("parameters".to_string(), params);
                    tools_out.push(json!({ "type": "function", "function": fn_obj }));
                }
            }
        }
    }
    if !tools_out.is_empty() {
        payload.insert("tools".to_string(), Value::Array(tools_out));
        if let Some(mode) = calling_cfg.and_then(|c| c.get("mode")).and_then(Value::as_str) {
            match mode {
                "ANY" => { payload.insert("tool_choice".to_string(), Value::String("required".to_string())); }
                "NONE" => { payload.insert("tool_choice".to_string(), Value::String("none".to_string())); }
                _ => {}
            }
        }
    }

    Ok(Value::Object(payload))
}

fn normalize_key(k: &str) -> String {
    k.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

fn coerce_json_type(val: Value, ty: &str) -> Value {
    match ty {
        "integer" => match val {
            Value::String(s) => {
                let t = s.trim();
                if let Ok(n) = t.parse::<i64>() {
                    Value::Number(n.into())
                } else if let Ok(f) = t.parse::<f64>() {
                    if f.is_finite() && f.fract() == 0.0 {
                        Value::Number((f as i64).into())
                    } else {
                        Value::String(s)
                    }
                } else {
                    Value::String(s)
                }
            }
            Value::Number(ref n) if n.as_f64().map(|f| f.fract() != 0.0).unwrap_or(false) => {
                if let Some(f) = n.as_f64() {
                    if f.is_finite() && f.fract() == 0.0 {
                        return Value::Number((f as i64).into());
                    }
                }
                val
            }
            _ => val,
        },
        "number" => match val {
            Value::String(s) => match s.trim().parse::<f64>() {
                Ok(f) if f.is_finite() => json!(f),
                _ => Value::String(s),
            },
            _ => val,
        },
        "boolean" => match val {
            Value::String(s) => match s.trim().to_ascii_lowercase().as_str() {
                "true" | "1" | "yes" => Value::Bool(true),
                "false" | "0" | "no" => Value::Bool(false),
                _ => Value::String(s),
            },
            Value::Number(ref n) => {
                if n.as_i64() == Some(1) {
                    Value::Bool(true)
                } else if n.as_i64() == Some(0) {
                    Value::Bool(false)
                } else {
                    val
                }
            }
            _ => val,
        },
        "string" => match val {
            Value::Number(n) => Value::String(n.to_string()),
            Value::Bool(b) => Value::String(b.to_string()),
            _ => val,
        },
        "array" => match val {
            Value::String(ref s) => {
                let t = s.trim();
                if t.starts_with('[') {
                    if let Ok(v @ Value::Array(_)) = serde_json::from_str::<Value>(t) {
                        return v;
                    }
                }
                val
            }
            _ => val,
        },
        "object" => match val {
            Value::String(ref s) => {
                let t = s.trim();
                if t.starts_with('{') {
                    if let Ok(v @ Value::Object(_)) = serde_json::from_str::<Value>(t) {
                        return v;
                    }
                }
                val
            }
            _ => val,
        },
        _ => val,
    }
}

pub fn auto_heal_tool_args(tool_name: &str, args: Value, schemas: &ToolSchemas) -> Value {
    let mut obj = match args {
        Value::String(s) => {
            let t = s.trim();
            if t.starts_with('{') {
                match serde_json::from_str::<Value>(t) {
                    Ok(v @ Value::Object(_)) => v,
                    _ => return Value::String(s),
                }
            } else {
                return Value::String(s);
            }
        }
        Value::Object(m) => Value::Object(m),
        other => return other,
    };

    let Some(schema) = schemas.get(tool_name) else {
        return obj;
    };
    let Some(props) = schema.get("properties").and_then(Value::as_object) else {
        return obj;
    };

    let map = obj.as_object_mut().unwrap();

    let mut keys_to_remove = Vec::new();
    let mut remapped = Vec::new();
    for (k, v) in map.iter() {
        if props.contains_key(k) {
            continue;
        }
        if let Some((canonical, _)) = ARG_ALIAS_GROUPS
            .iter()
            .find(|grp| grp.contains(&k.as_str()))
            .and_then(|grp| {
                grp.iter()
                    .find_map(|cand| props.get_key_value(*cand).map(|(pk, _)| (pk.clone(), ())))
            })
            .map(|(pk, _)| (pk, ()))
        {
            if !map.contains_key(&canonical) {
                keys_to_remove.push(k.clone());
                remapped.push((canonical, v.clone()));
            }
        } else {
            let nk = normalize_key(k);
            if nk.len() >= 2 {
                if let Some((pk, _)) = props
                    .iter()
                    .find(|(pk, _)| !map.contains_key(*pk) && normalize_key(pk) == nk)
                    .map(|(pk, _)| (pk.clone(), ()))
                {
                    keys_to_remove.push(k.clone());
                    remapped.push((pk, v.clone()));
                }
            }
        }
    }
    for k in keys_to_remove {
        map.remove(&k);
    }
    for (k, v) in remapped {
        map.insert(k, v);
    }

    for (k, prop_schema) in props {
        if let Some(v) = map.get_mut(k) {
            let ty = prop_schema.get("type").and_then(Value::as_str).unwrap_or("");
            if !ty.is_empty() {
                let old = std::mem::replace(v, Value::Null);
                *v = coerce_json_type(old, ty);
            }
        }
    }

    obj
}

pub fn compact_openai_messages(messages: &mut Vec<Value>, threshold_tokens: u64, keep_recent: usize) {
    if threshold_tokens == 0 || messages.is_empty() {
        return;
    }
    let mut total_bytes: usize = messages.iter().map(estimate_value_bytes).sum();
    if (total_bytes / 4) as u64 <= threshold_tokens {
        return;
    }
    let cutoff = messages.len().saturating_sub(keep_recent);
    for msg in messages.iter_mut().take(cutoff) {
        if (total_bytes / 4) as u64 <= threshold_tokens {
            break;
        }
        if msg.get("role").and_then(Value::as_str) != Some("tool") {
            continue;
        }
        let Some(content) = msg.get("content").and_then(Value::as_str) else {
            continue;
        };
        if let Some(compacted) = compact_text_if_large(content) {
            let old_len = content.len();
            let new_len = compacted.len();
            if new_len < old_len {
                total_bytes = total_bytes.saturating_sub(old_len - new_len);
                if let Some(m) = msg.as_object_mut() {
                    m.insert("content".to_string(), Value::String(compacted));
                }
            }
        }
    }
}

#[derive(Default)]
struct PendingToolCall {
    id: String,
    name: String,
    arguments: String,
}

pub struct StreamTranslator {
    tool_calls: BTreeMap<usize, PendingToolCall>,
    emitted_finish: bool,
    last_usage: Option<Value>,
    tool_schemas: ToolSchemas,
}

impl StreamTranslator {
    pub fn new() -> Self {
        Self {
            tool_calls: BTreeMap::new(),
            emitted_finish: false,
            last_usage: None,
            tool_schemas: ToolSchemas::new(),
        }
    }

    pub fn with_schemas(tool_schemas: ToolSchemas) -> Self {
        Self {
            tool_schemas,
            ..Self::new()
        }
    }

    pub fn feed_data(&mut self, data: &str) -> Vec<Value> {
        if data.trim() == "[DONE]" {
            return self.finish();
        }
        let Ok(ev) = serde_json::from_str::<Value>(data) else {
            return Vec::new();
        };

        if let Some(err_val) = ev.get("error") {
            let msg = if let Some(s) = err_val.as_str() {
                s.to_string()
            } else if let Some(s) = err_val.get("message").and_then(Value::as_str) {
                s.to_string()
            } else {
                err_val.to_string()
            };
            return vec![json!({
                "error": {
                    "code": 502,
                    "message": format!("Upstream stream error: {msg}"),
                    "status": "INTERNAL"
                }
            })];
        }

        if let Some(u) = ev.get("usage").filter(|v| !v.is_null()) {
            self.last_usage = Some(map_usage(u));
        }

        let mut out = Vec::new();
        let choice = ev.get("choices").and_then(Value::as_array).and_then(|a| a.first());
        let Some(choice) = choice else {
            if let Some(ref usage) = self.last_usage {
                if self.emitted_finish {
                    out.push(json!({
                        "response": {
                            "candidates": [],
                            "usageMetadata": usage
                        }
                    }));
                }
            }
            return out;
        };

        let delta = choice.get("delta").or_else(|| choice.get("message"));
        let mut parts: Vec<Value> = Vec::new();

        if let Some(d) = delta {
            let thought = d
                .get("reasoning_content")
                .or_else(|| d.get("reasoning"))
                .and_then(Value::as_str)
                .unwrap_or("");
            if !thought.is_empty() {
                parts.push(json!({ "text": thought, "thought": true }));
            }
            if let Some(text) = d.get("content").and_then(Value::as_str) {
                if !text.is_empty() {
                    parts.push(json!({ "text": text }));
                }
            }
            if let Some(tcs) = d.get("tool_calls").and_then(Value::as_array) {
                for (arr_idx, tc) in tcs.iter().enumerate() {
                    let idx = tc.get("index").and_then(Value::as_u64).map(|n| n as usize).unwrap_or(arr_idx);
                    let entry = self.tool_calls.entry(idx).or_default();
                    if let Some(id) = tc.get("id").and_then(Value::as_str) {
                        if !id.is_empty() {
                            entry.id = id.to_string();
                        }
                    }
                    if let Some(f) = tc.get("function") {
                        if let Some(name) = f.get("name").and_then(Value::as_str) {
                            if !name.is_empty() {
                                entry.name = name.to_string();
                            }
                        }
                        if let Some(args) = f.get("arguments").and_then(Value::as_str) {
                            entry.arguments.push_str(args);
                        }
                    }
                }
            }
        }

        let finish_reason = choice.get("finish_reason").and_then(Value::as_str);
        if finish_reason.is_some() {
            parts.extend(self.drain_tool_parts());
            self.emitted_finish = true;
        }

        if !parts.is_empty() || finish_reason.is_some() {
            let mut cand = Map::new();
            cand.insert("content".to_string(), json!({ "role": "model", "parts": parts }));
            if let Some(fr) = finish_reason {
                cand.insert("finishReason".to_string(), Value::String(map_finish_reason(fr).to_string()));
            }
            let mut resp = Map::new();
            resp.insert("candidates".to_string(), Value::Array(vec![Value::Object(cand)]));
            if let Some(ref usage) = self.last_usage {
                resp.insert("usageMetadata".to_string(), usage.clone());
            }
            out.push(json!({ "response": Value::Object(resp) }));
        }
        out
    }

    pub fn finish(&mut self) -> Vec<Value> {
        let mut out = Vec::new();
        let remaining = self.drain_tool_parts();
        if !remaining.is_empty() || !self.emitted_finish {
            let mut resp = Map::new();
            resp.insert(
                "candidates".to_string(),
                json!([{
                    "content": { "role": "model", "parts": remaining },
                    "finishReason": "STOP"
                }]),
            );
            if let Some(ref usage) = self.last_usage {
                resp.insert("usageMetadata".to_string(), usage.clone());
            }
            self.emitted_finish = true;
            out.push(json!({ "response": Value::Object(resp) }));
        }
        out
    }

    fn drain_tool_parts(&mut self) -> Vec<Value> {
        let mut parts = Vec::new();
        let drained = std::mem::take(&mut self.tool_calls);
        for (idx, tc) in drained {
            if tc.name.is_empty() {
                continue;
            }
            let raw_args: Value = if tc.arguments.trim().is_empty() {
                json!({})
            } else {
                serde_json::from_str(&tc.arguments).unwrap_or_else(|_| json!({}))
            };
            let args = auto_heal_tool_args(&tc.name, raw_args, &self.tool_schemas);
            let call_id = if tc.id.is_empty() {
                format!("call_stream_{idx}")
            } else {
                tc.id
            };
            parts.push(json!({
                "functionCall": {
                    "id": call_id,
                    "name": tc.name,
                    "args": args
                },
                "thoughtSignature": PLACEHOLDER_THOUGHT_SIG
            }));
        }
        parts
    }
}

fn map_finish_reason(reason: &str) -> &'static str {
    match reason {
        "length" => "MAX_TOKENS",
        "content_filter" => "SAFETY",
        _ => "STOP",
    }
}

fn map_usage(u: &Value) -> Value {
    let prompt = u.get("prompt_tokens").and_then(Value::as_u64).unwrap_or(0);
    let completion = u.get("completion_tokens").and_then(Value::as_u64).unwrap_or(0);
    let total = u.get("total_tokens").and_then(Value::as_u64).unwrap_or(prompt + completion);
    let cached = u
        .get("prompt_tokens_details")
        .and_then(|d| d.get("cached_tokens"))
        .and_then(Value::as_u64)
        .or_else(|| u.get("prompt_cache_hit_tokens").and_then(Value::as_u64))
        .unwrap_or(0);
    let mut obj = Map::new();
    obj.insert("promptTokenCount".to_string(), json!(prompt));
    obj.insert("candidatesTokenCount".to_string(), json!(completion));
    obj.insert("totalTokenCount".to_string(), json!(total));
    if cached > 0 {
        obj.insert("cachedContentTokenCount".to_string(), json!(cached));
    }
    Value::Object(obj)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn estimate_value_bytes_numbers_zero_alloc() {
        assert_eq!(estimate_value_bytes(&json!(0)), 1);
        assert_eq!(estimate_value_bytes(&json!(12345)), 5);
        assert_eq!(estimate_value_bytes(&json!(-42)), 3);
        assert_eq!(estimate_value_bytes(&json!(3.14)), 16);
    }
}
