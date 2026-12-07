use crate::cloud_proxy::config::ConnectionConfig;
use crate::cloud_proxy::translate::{
    auto_heal_tool_args, compact_text_if_large, estimate_value_bytes, is_safe_image_mime,
    normalize_tool_parameters, ToolSchemas, PLACEHOLDER_THOUGHT_SIG,
};
use serde_json::{json, Map, Value};
use std::collections::HashSet;

pub const ANTHROPIC_VERSION: &str = "2023-06-01";

fn extract_text_or_placeholder(part: &Value) -> Option<String> {
    if let Some(t) = part.get("text").and_then(Value::as_str) {
        return Some(t.to_string());
    }
    if let Some(inline) = part.get("inlineData") {
        let mime = inline
            .get("mimeType")
            .and_then(Value::as_str)
            .unwrap_or("application/octet-stream");
        return Some(format!("[Attachment omitted: {mime}]"));
    }
    if let Some(file_data) = part.get("fileData") {
        let mime = file_data
            .get("mimeType")
            .and_then(Value::as_str)
            .unwrap_or("file");
        return Some(format!("[File omitted: {mime}]"));
    }
    None
}

fn compact_anthropic_messages(messages: &mut Vec<Value>, threshold_tokens: u64, keep_recent: usize) {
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
        let Some(blocks) = msg.get_mut("content").and_then(Value::as_array_mut) else {
            continue;
        };
        for block in blocks.iter_mut() {
            if block.get("type").and_then(Value::as_str) != Some("tool_result") {
                continue;
            }
            let Some(content) = block.get("content").and_then(Value::as_str) else {
                continue;
            };
            if let Some(compacted) = compact_text_if_large(content) {
                let old_len = content.len();
                let new_len = compacted.len();
                if new_len < old_len {
                    total_bytes = total_bytes.saturating_sub(old_len - new_len);
                    if let Some(b) = block.as_object_mut() {
                        b.insert("content".to_string(), Value::String(compacted));
                    }
                }
            }
        }
    }
}

fn sanitize_anthropic_messages(mut raw: Vec<Value>) -> Vec<Value> {
    let mut pending_ids: Vec<String> = Vec::new();
    let mut pending_set: HashSet<String> = HashSet::new();
    let mut out: Vec<Value> = Vec::new();

    for mut msg in raw.drain(..) {
        let role = msg.get("role").and_then(Value::as_str).unwrap_or("").to_string();
        let mut blocks = match msg.as_object_mut().and_then(|o| o.remove("content")) {
            Some(Value::Array(arr)) => arr,
            _ => Vec::new(),
        };

        if role == "user" {
            blocks.retain(|b| {
                if b.get("type").and_then(Value::as_str) == Some("tool_result") {
                    let tid = b.get("tool_use_id").and_then(Value::as_str).unwrap_or("");
                    pending_set.remove(tid)
                } else {
                    true
                }
            });
            if !pending_ids.is_empty() {
                for orphan_id in pending_ids.drain(..) {
                    pending_set.remove(&orphan_id);
                    blocks.insert(
                        0,
                        json!({
                            "type": "tool_result",
                            "tool_use_id": orphan_id,
                            "content": "{\"error\":\"interrupted\"}",
                            "is_error": true
                        }),
                    );
                }
            }
            if blocks.is_empty() {
                continue;
            }
        }

        if role == "assistant" {
            for b in &blocks {
                if b.get("type").and_then(Value::as_str) == Some("tool_use") {
                    if let Some(id) = b.get("id").and_then(Value::as_str) {
                        if !id.is_empty() {
                            pending_ids.push(id.to_string());
                            pending_set.insert(id.to_string());
                        }
                    }
                }
            }
        }

        if blocks.is_empty() {
            continue;
        }

        if let Some(last) = out.last_mut() {
            let last_is_user = last.get("role").and_then(Value::as_str) == Some("user");
            let cur_is_user = role == "user";
            if last_is_user == cur_is_user {
                if let Some(last_blocks) = last.get_mut("content").and_then(Value::as_array_mut) {
                    if cur_is_user {
                        let (tr, other): (Vec<_>, Vec<_>) = blocks
                            .into_iter()
                            .partition(|b| {
                                b.get("type").and_then(Value::as_str) == Some("tool_result")
                            });
                        last_blocks.extend(tr);
                        last_blocks.extend(other);
                    } else {
                        last_blocks.extend(blocks);
                    }
                }
                continue;
            }
        }

        out.push(json!({ "role": role, "content": blocks }));
    }

    for orphan_id in pending_ids.drain(..) {
        pending_set.remove(&orphan_id);
        let tr = json!({
            "type": "tool_result",
            "tool_use_id": orphan_id,
            "content": "{\"error\":\"interrupted\"}",
            "is_error": true
        });
        if let Some(last) = out.last_mut() {
            if last.get("role").and_then(Value::as_str) == Some("user") {
                if let Some(lb) = last.get_mut("content").and_then(Value::as_array_mut) {
                    lb.insert(0, tr);
                    continue;
                }
            }
        }
        out.push(json!({
            "role": "user",
            "content": [tr]
        }));
    }

    if out
        .first()
        .map(|m| m.get("role").and_then(Value::as_str) == Some("assistant"))
        .unwrap_or(false)
    {
        out.insert(
            0,
            json!({
                "role": "user",
                "content": [{ "type": "text", "text": "Continue." }]
            }),
        );
    }

    out
}

pub fn build_anthropic_request(
    gemini_req: &Value,
    conn: &ConnectionConfig,
    stream: bool,
) -> Result<Value, String> {
    build_anthropic_request_with_schemas(gemini_req, conn, stream, None)
}

pub fn build_anthropic_request_with_schemas(
    gemini_req: &Value,
    conn: &ConnectionConfig,
    stream: bool,
    precomputed_schemas: Option<&crate::cloud_proxy::translate::ToolSchemas>,
) -> Result<Value, String> {
    let mut raw_messages: Vec<Value> = Vec::new();
    let mut pending_calls: Vec<(String, String)> = Vec::new();
    let mut pending_user_blocks: Vec<Value> = Vec::new();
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
            if conn.prompt_caching {
                raw_messages.push(json!({
                    "role": "meta_system",
                    "content": [{
                        "type": "text",
                        "text": sys_text,
                        "cache_control": { "type": "ephemeral" }
                    }]
                }));
            } else {
                raw_messages.push(json!({
                    "role": "meta_system",
                    "content": sys_text
                }));
            }
        }
    }

    let flush_user = |pending_calls: &Vec<(String, String)>,
                      pending_user_blocks: &mut Vec<Value>,
                      raw_messages: &mut Vec<Value>| {
        if !pending_calls.is_empty() || pending_user_blocks.is_empty() {
            return;
        }
        let blocks = std::mem::take(pending_user_blocks);
        raw_messages.push(json!({ "role": "user", "content": blocks }));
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
                                Some(other) => serde_json::to_string(other)
                                    .unwrap_or_else(|_| "{}".to_string()),
                                None => "{}".to_string(),
                            };
                            pending_user_blocks.push(json!({
                                "type": "tool_result",
                                "tool_use_id": call_id,
                                "content": content_str
                            }));
                        }
                    } else {
                        non_resp_parts.push(part);
                    }
                }
            }

            if role == "model" {
                flush_user(&pending_calls, &mut pending_user_blocks, &mut raw_messages);
                if non_resp_parts.is_empty() {
                    continue;
                }
                let mut model_blocks: Vec<Value> = Vec::new();

                for part in non_resp_parts {
                    if let Some(fc) = part.get("functionCall") {
                        let name = fc
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .trim();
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
                        let raw_args = fc.get("args").cloned().unwrap_or_else(|| json!({}));
                        let input_val = if raw_args.is_object() {
                            raw_args
                        } else {
                            json!({ "value": raw_args })
                        };
                        model_blocks.push(json!({
                            "type": "tool_use",
                            "id": cid,
                            "name": name,
                            "input": input_val
                        }));
                        pending_calls.push((cid, name.to_string()));
                    } else if part.get("thought").and_then(Value::as_bool) == Some(true) {
                        continue;
                    } else if let Some(t) = extract_text_or_placeholder(part) {
                        if !t.is_empty() {
                            model_blocks.push(json!({ "type": "text", "text": t }));
                        }
                    }
                }

                if !model_blocks.is_empty() {
                    raw_messages.push(json!({ "role": "assistant", "content": model_blocks }));
                }
            } else {
                for part in non_resp_parts {
                    if let Some(t) = part.get("text").and_then(Value::as_str) {
                        if !t.is_empty() {
                            pending_user_blocks.push(json!({ "type": "text", "text": t }));
                        }
                    } else if let Some(inline) = part.get("inlineData") {
                        let mime = inline
                            .get("mimeType")
                            .and_then(Value::as_str)
                            .unwrap_or("application/octet-stream");
                        let data = inline.get("data").and_then(Value::as_str).unwrap_or("");
                        if conn.supports_images && is_safe_image_mime(mime) && !data.is_empty() {
                            pending_user_blocks.push(json!({
                                "type": "image",
                                "source": {
                                    "type": "base64",
                                    "media_type": mime,
                                    "data": data
                                }
                            }));
                        } else {
                            pending_user_blocks.push(json!({
                                "type": "text",
                                "text": format!("[Attachment omitted: {mime}]")
                            }));
                        }
                    } else if let Some(file_data) = part.get("fileData") {
                        let mime = file_data
                            .get("mimeType")
                            .and_then(Value::as_str)
                            .unwrap_or("file");
                        pending_user_blocks.push(json!({
                            "type": "text",
                            "text": format!("[File omitted: {mime}]")
                        }));
                    }
                }
                flush_user(&pending_calls, &mut pending_user_blocks, &mut raw_messages);
            }
        }
    }

    flush_user(&pending_calls, &mut pending_user_blocks, &mut raw_messages);

    let mut system_val: Option<Value> = None;
    let mut conv_messages: Vec<Value> = Vec::new();
    for m in raw_messages {
        let role = m.get("role").and_then(Value::as_str).unwrap_or("");
        if role == "meta_system" {
            system_val = m.get("content").cloned();
        } else {
            conv_messages.push(m);
        }
    }

    let mut messages = sanitize_anthropic_messages(conv_messages);
    compact_anthropic_messages(
        &mut messages,
        conn.compact_threshold_tokens,
        conn.keep_recent_messages,
    );

    if conn.prompt_caching {
        if let Some(last_user) = messages
            .iter_mut()
            .rev()
            .find(|m| m.get("role").and_then(Value::as_str) == Some("user"))
        {
            if let Some(blocks) = last_user.get_mut("content").and_then(Value::as_array_mut) {
                if let Some(last_blk) = blocks.last_mut() {
                    if let Some(obj) = last_blk.as_object_mut() {
                        obj.insert("cache_control".to_string(), json!({ "type": "ephemeral" }));
                    }
                }
            }
        }
    }

    let mut payload = Map::new();
    if let Some(sys) = system_val {
        payload.insert("system".to_string(), sys);
    }
    payload.insert("messages".to_string(), Value::Array(messages));
    payload.insert("model".to_string(), Value::String(conn.model.clone()));
    payload.insert("stream".to_string(), Value::Bool(stream));

    let mut max_tokens = conn.max_output_tokens;
    let mut temperature_val: Option<f64> = None;
    let mut top_p_val: Option<f64> = None;
    let mut stops_val: Option<Value> = None;

    if let Some(gen_cfg) = gemini_req.get("generationConfig") {
        if let Some(m) = gen_cfg.get("maxOutputTokens").and_then(Value::as_u64) {
            max_tokens = m.min(conn.max_output_tokens);
        }
        temperature_val = gen_cfg.get("temperature").and_then(Value::as_f64);
        top_p_val = gen_cfg.get("topP").and_then(Value::as_f64);
        if let Some(stops) = gen_cfg.get("stopSequences").and_then(Value::as_array) {
            if !stops.is_empty() {
                stops_val = Some(Value::Array(stops.clone()));
            }
        }
    }

    payload.insert("max_tokens".to_string(), json!(max_tokens));

    if conn.thinking && max_tokens > 1024 {
        let budget = (max_tokens / 2).clamp(1024, 16_384).min(max_tokens - 1);
        payload.insert(
            "thinking".to_string(),
            json!({ "type": "enabled", "budget_tokens": budget }),
        );
    } else {
        if let Some(t) = temperature_val {
            payload.insert("temperature".to_string(), json!(t));
        }
        if let Some(tp) = top_p_val {
            payload.insert("top_p".to_string(), json!(tp));
        }
    }

    if let Some(stops) = stops_val {
        payload.insert("stop_sequences".to_string(), stops);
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
                    let Some(name) = decl.get("name").and_then(Value::as_str) else {
                        continue;
                    };
                    if let Some(ref allow) = allowed_names {
                        if !allow.contains(name) {
                            continue;
                        }
                    }
                    let mut t_obj = Map::new();
                    t_obj.insert("name".to_string(), Value::String(name.to_string()));
                    if let Some(desc) = decl.get("description").and_then(Value::as_str) {
                        if !desc.is_empty() {
                            t_obj.insert("description".to_string(), Value::String(desc.to_string()));
                        }
                    }
                    let input_schema = precomputed_schemas
                        .and_then(|s| s.get(name))
                        .cloned()
                        .unwrap_or_else(|| normalize_tool_parameters(decl));
                    t_obj.insert("input_schema".to_string(), input_schema);
                    tools_out.push(Value::Object(t_obj));
                }
            }
        }
    }

    if !tools_out.is_empty() {
        if conn.prompt_caching {
            if let Some(last_tool) = tools_out.last_mut() {
                if let Some(obj) = last_tool.as_object_mut() {
                    obj.insert("cache_control".to_string(), json!({ "type": "ephemeral" }));
                }
            }
        }
        payload.insert("tools".to_string(), Value::Array(tools_out));
        if !conn.thinking {
            if let Some(mode) = calling_cfg.and_then(|c| c.get("mode")).and_then(Value::as_str) {
                match mode {
                    "ANY" => {
                        payload.insert("tool_choice".to_string(), json!({ "type": "any" }));
                    }
                    "NONE" => {
                        payload.insert("tool_choice".to_string(), json!({ "type": "none" }));
                    }
                    _ => {}
                }
            }
        }
    }

    Ok(Value::Object(payload))
}

const MAX_CONTENT_BLOCKS: usize = 1024;

#[derive(Default)]
struct PendingAnthropicBlock {
    block_type: String,
    tool_id: String,
    tool_name: String,
    tool_json: String,
}

pub struct AnthropicStreamTranslator {
    blocks: Vec<PendingAnthropicBlock>,
    emitted_finish: bool,
    input_tokens: u64,
    output_tokens: u64,
    cache_read_tokens: u64,
    cache_creation_tokens: u64,
    tool_schemas: ToolSchemas,
}

impl AnthropicStreamTranslator {
    pub fn new() -> Self {
        Self {
            blocks: Vec::new(),
            emitted_finish: false,
            input_tokens: 0,
            output_tokens: 0,
            cache_read_tokens: 0,
            cache_creation_tokens: 0,
            tool_schemas: ToolSchemas::new(),
        }
    }

    pub fn with_schemas(tool_schemas: ToolSchemas) -> Self {
        Self {
            tool_schemas,
            ..Self::new()
        }
    }

    pub fn feed_event(&mut self, event_type: &str, data: &str) -> Vec<Value> {
        if event_type == "error" {
            let msg = if let Ok(v) = serde_json::from_str::<Value>(data) {
                v.get("error")
                    .and_then(|e| e.get("message"))
                    .and_then(Value::as_str)
                    .or_else(|| v.get("message").and_then(Value::as_str))
                    .unwrap_or(data)
                    .to_string()
            } else {
                data.to_string()
            };
            return vec![json!({
                "error": {
                    "code": 502,
                    "message": format!("Anthropic stream error: {msg}"),
                    "status": "INTERNAL"
                }
            })];
        }

        let Ok(ev) = serde_json::from_str::<Value>(data) else {
            return Vec::new();
        };

        let out = match event_type {
            "message_start" => {
                if let Some(msg) = ev.get("message") {
                    if let Some(u) = msg.get("usage") {
                        self.input_tokens =
                            u.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
                        self.cache_read_tokens = u
                            .get("cache_read_input_tokens")
                            .and_then(Value::as_u64)
                            .unwrap_or(0);
                        self.cache_creation_tokens = u
                            .get("cache_creation_input_tokens")
                            .and_then(Value::as_u64)
                            .unwrap_or(0);
                    }
                }
                Vec::new()
            }
            "content_block_start" => {
                let idx = ev
                    .get("index")
                    .and_then(Value::as_u64)
                    .map(|n| n as usize)
                    .unwrap_or(self.blocks.len());
                if idx >= MAX_CONTENT_BLOCKS {
                    return Vec::new();
                }
                let cb = ev.get("content_block").unwrap_or(&Value::Null);
                let btype = cb.get("type").and_then(Value::as_str).unwrap_or("text").to_string();
                let mut entry = PendingAnthropicBlock {
                    block_type: btype.clone(),
                    ..Default::default()
                };
                let mut parts = Vec::new();
                if btype == "text" {
                    if let Some(t) = cb.get("text").and_then(Value::as_str) {
                        if !t.is_empty() {
                            parts.push(json!({ "text": t }));
                        }
                    }
                } else if btype == "thinking" {
                    if let Some(t) = cb.get("thinking").and_then(Value::as_str) {
                        if !t.is_empty() {
                            parts.push(json!({ "text": t, "thought": true }));
                        }
                    }
                } else if btype == "tool_use" {
                    entry.tool_id = cb
                        .get("id")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                    entry.tool_name = cb
                        .get("name")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                }
                if idx < self.blocks.len() {
                    self.blocks[idx] = entry;
                } else {
                    while self.blocks.len() < idx {
                        self.blocks.push(PendingAnthropicBlock::default());
                    }
                    self.blocks.push(entry);
                }
                if parts.is_empty() {
                    Vec::new()
                } else {
                    vec![Self::make_chunk(Value::Array(parts), None)]
                }
            }
            "content_block_delta" => {
                let idx = ev
                    .get("index")
                    .and_then(Value::as_u64)
                    .map(|n| n as usize)
                    .unwrap_or(0);
                let Some(delta) = ev.get("delta") else {
                    return Vec::new();
                };
                let dtype = delta.get("type").and_then(Value::as_str).unwrap_or("");
                let mut parts = Vec::new();
                if let Some(entry) = self.blocks.get_mut(idx) {
                    match dtype {
                        "text_delta" => {
                            if let Some(t) = delta.get("text").and_then(Value::as_str) {
                                if !t.is_empty() {
                                    parts.push(json!({ "text": t }));
                                }
                            }
                        }
                        "thinking_delta" => {
                            if let Some(t) = delta.get("thinking").and_then(Value::as_str) {
                                if !t.is_empty() {
                                    parts.push(json!({ "text": t, "thought": true }));
                                }
                            }
                        }
                        "input_json_delta" => {
                            if let Some(t) = delta.get("partial_json").and_then(Value::as_str) {
                                entry.tool_json.push_str(t);
                            }
                        }
                        _ => {}
                    }
                }
                if parts.is_empty() {
                    Vec::new()
                } else {
                    vec![Self::make_chunk(Value::Array(parts), None)]
                }
            }
            "content_block_stop" => {
                let idx = ev
                    .get("index")
                    .and_then(Value::as_u64)
                    .map(|n| n as usize)
                    .unwrap_or(0);
                let Some(entry) = self.blocks.get(idx) else {
                    return Vec::new();
                };
                if entry.block_type == "tool_use" && !entry.tool_name.is_empty() {
                    let raw_args: Value = if entry.tool_json.trim().is_empty() {
                        json!({})
                    } else {
                        serde_json::from_str(&entry.tool_json).unwrap_or_else(|_| json!({}))
                    };
                    let args = auto_heal_tool_args(&entry.tool_name, raw_args, &self.tool_schemas);
                    let call_id = if entry.tool_id.is_empty() {
                        format!("call_stream_{idx}")
                    } else {
                        entry.tool_id.clone()
                    };
                    vec![Self::make_chunk(
                        Value::Array(vec![json!({
                            "functionCall": {
                                "id": call_id,
                                "name": entry.tool_name,
                                "args": args
                            },
                            "thoughtSignature": PLACEHOLDER_THOUGHT_SIG
                        })]),
                        None,
                    )]
                } else {
                    Vec::new()
                }
            }
            "message_delta" => {
                if let Some(u) = ev.get("usage") {
                    self.output_tokens = u
                        .get("output_tokens")
                        .and_then(Value::as_u64)
                        .unwrap_or(self.output_tokens);
                }
                let stop_reason = ev
                    .get("delta")
                    .and_then(|d| d.get("stop_reason"))
                    .and_then(Value::as_str)
                    .map(map_anthropic_stop_reason)
                    .unwrap_or("STOP");
                self.emitted_finish = true;
                vec![Self::make_chunk(Value::Array(Vec::new()), Some(stop_reason))]
            }
            "message_stop" => self.finish(),
            _ => Vec::new(),
        };
        self.attach_usage(out)
    }

    pub fn finish(&mut self) -> Vec<Value> {
        if self.emitted_finish {
            return Vec::new();
        }
        self.emitted_finish = true;
        let mut parts = Vec::new();
        for (idx, entry) in self.blocks.iter().enumerate() {
            if entry.block_type == "tool_use" && !entry.tool_name.is_empty() {
                let raw_args: Value = if entry.tool_json.trim().is_empty() {
                    json!({})
                } else {
                    serde_json::from_str(&entry.tool_json).unwrap_or_else(|_| json!({}))
                };
                let args = auto_heal_tool_args(&entry.tool_name, raw_args, &self.tool_schemas);
                let call_id = if entry.tool_id.is_empty() {
                    format!("call_stream_{idx}")
                } else {
                    entry.tool_id.clone()
                };
                parts.push(json!({
                    "functionCall": {
                        "id": call_id,
                        "name": entry.tool_name,
                        "args": args
                    },
                    "thoughtSignature": PLACEHOLDER_THOUGHT_SIG
                }));
            }
        }
        let out = vec![Self::make_chunk(Value::Array(parts), Some("STOP"))];
        self.attach_usage(out)
    }

    fn attach_usage(&self, mut events: Vec<Value>) -> Vec<Value> {
        if events.is_empty() || (self.input_tokens == 0 && self.output_tokens == 0 && self.cache_read_tokens == 0) {
            return events;
        }
        let usage = self.usage_metadata();
        for ev in &mut events {
            if let Some(resp) = ev.get_mut("response").and_then(Value::as_object_mut) {
                resp.insert("usageMetadata".to_string(), usage.clone());
            }
        }
        events
    }

    fn make_chunk(parts: Value, finish_reason: Option<&str>) -> Value {
        let mut cand = Map::new();
        cand.insert("content".to_string(), json!({ "role": "model", "parts": parts }));
        if let Some(fr) = finish_reason {
            cand.insert("finishReason".to_string(), Value::String(fr.to_string()));
        }
        let mut resp = Map::new();
        resp.insert("candidates".to_string(), Value::Array(vec![Value::Object(cand)]));
        json!({ "response": Value::Object(resp) })
    }

    fn usage_metadata(&self) -> Value {
        let total = self.input_tokens + self.output_tokens;
        let mut obj = Map::new();
        obj.insert("promptTokenCount".to_string(), json!(self.input_tokens));
        obj.insert("candidatesTokenCount".to_string(), json!(self.output_tokens));
        obj.insert("totalTokenCount".to_string(), json!(total));
        if self.cache_read_tokens > 0 {
            obj.insert(
                "cachedContentTokenCount".to_string(),
                json!(self.cache_read_tokens),
            );
        }
        if self.cache_creation_tokens > 0 {
            obj.insert(
                "cacheCreationTokenCount".to_string(),
                json!(self.cache_creation_tokens),
            );
        }
        Value::Object(obj)
    }
}

fn map_anthropic_stop_reason(reason: &str) -> &'static str {
    match reason {
        "max_tokens" => "MAX_TOKENS",
        "stop_sequence" => "STOP",
        "tool_use" => "STOP",
        "refusal" => "SAFETY",
        _ => "STOP",
    }
}

pub fn translate_unary(resp: &Value, schemas: &ToolSchemas) -> Value {
    let mut tr = AnthropicStreamTranslator::with_schemas(schemas.clone());
    let mut content_idx = 0usize;

    if let Some(u) = resp.get("usage") {
        tr.input_tokens = u.get("input_tokens").and_then(Value::as_u64).unwrap_or(0);
        tr.output_tokens = u.get("output_tokens").and_then(Value::as_u64).unwrap_or(0);
        tr.cache_read_tokens = u
            .get("cache_read_input_tokens")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        tr.cache_creation_tokens = u
            .get("cache_creation_input_tokens")
            .and_then(Value::as_u64)
            .unwrap_or(0);
    }

    let mut parts = Vec::new();
    if let Some(arr) = resp.get("content").and_then(Value::as_array) {
        for block in arr {
            let btype = block.get("type").and_then(Value::as_str).unwrap_or("");
            let mut ev = json!({ "index": content_idx });
            match btype {
                "text" => {
                    if let Some(t) = block.get("text").and_then(Value::as_str) {
                        if !t.is_empty() {
                            ev["content_block"] = json!({ "type": "text", "text": "" });
                            parts.extend(tr.feed_event("content_block_start", &ev.to_string()));
                            let delta = json!({
                                "index": content_idx,
                                "delta": { "type": "text_delta", "text": t }
                            });
                            parts.extend(tr.feed_event("content_block_delta", &delta.to_string()));
                            parts.extend(
                                tr.feed_event("content_block_stop", &json!({"index": content_idx}).to_string()),
                            );
                        }
                    }
                }
                "thinking" => {
                    if let Some(t) = block.get("thinking").and_then(Value::as_str) {
                        if !t.is_empty() {
                            ev["content_block"] = json!({ "type": "thinking", "thinking": "" });
                            parts.extend(tr.feed_event("content_block_start", &ev.to_string()));
                            let delta = json!({
                                "index": content_idx,
                                "delta": { "type": "thinking_delta", "thinking": t }
                            });
                            parts.extend(tr.feed_event("content_block_delta", &delta.to_string()));
                            parts.extend(
                                tr.feed_event("content_block_stop", &json!({"index": content_idx}).to_string()),
                            );
                        }
                    }
                }
                "tool_use" => {
                    ev["content_block"] = json!({
                        "type": "tool_use",
                        "id": block.get("id").and_then(Value::as_str).unwrap_or(""),
                        "name": block.get("name").and_then(Value::as_str).unwrap_or("")
                    });
                    parts.extend(tr.feed_event("content_block_start", &ev.to_string()));
                    if let Some(input_obj) = block.get("input") {
                        let json_str = serde_json::to_string(input_obj).unwrap_or_default();
                        let delta = json!({
                            "index": content_idx,
                            "delta": { "type": "input_json_delta", "partial_json": json_str }
                        });
                        parts.extend(tr.feed_event("content_block_delta", &delta.to_string()));
                    }
                    parts.extend(
                        tr.feed_event("content_block_stop", &json!({"index": content_idx}).to_string()),
                    );
                }
                _ => {}
            }
            content_idx += 1;
        }
    }

    let stop_reason = resp
        .get("stop_reason")
        .and_then(Value::as_str)
        .map(map_anthropic_stop_reason)
        .unwrap_or("STOP");

    let mut merged_parts = Vec::new();
    for ev in parts {
        if let Some(arr) = ev
            .pointer("/response/candidates/0/content/parts")
            .and_then(Value::as_array)
        {
            merged_parts.extend(arr.iter().cloned());
        }
    }
    json!({
        "response": {
            "candidates": [{
                "content": { "role": "model", "parts": merged_parts },
                "finishReason": stop_reason
            }],
            "usageMetadata": tr.usage_metadata()
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn huge_block_index_is_ignored_without_oom() {
        let mut tr = AnthropicStreamTranslator::new();
        let evs = tr.feed_event(
            "content_block_start",
            r#"{"index":999999999,"content_block":{"type":"text","text":"hi"}}"#,
        );
        assert!(evs.is_empty());
        assert!(tr.blocks.is_empty());
    }
}