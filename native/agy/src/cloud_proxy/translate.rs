use crate::cloud_proxy::config::ConnectionConfig;
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, HashSet};

pub const PLACEHOLDER_THOUGHT_SIG: &str = "skip_thought_signature_validator";

const INTEGER_KEYWORDS: [&str; 6] = [
    "minItems",
    "maxItems",
    "minLength",
    "maxLength",
    "minProperties",
    "maxProperties",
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

fn normalize_tool_parameters(decl: &Value) -> Value {
    let raw = decl
        .get("parametersJsonSchema")
        .or_else(|| decl.get("parameters"))
        .cloned()
        .unwrap_or_else(|| json!({"type": "object", "properties": {}}));
    let mut norm = normalize_schema(&raw);
    if let Some(obj) = norm.as_object_mut() {
        if !obj.contains_key("type") {
            obj.insert("type".to_string(), Value::String("object".to_string()));
        }
    }
    norm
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
    let mut raw_messages: Vec<Value> = Vec::new();
    let mut pending_calls: Vec<(String, String)> = Vec::new();
    let mut pending_user_text: Vec<String> = Vec::new();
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

    let flush_user = |pending_calls: &Vec<(String, String)>,
                      pending_user_text: &mut Vec<String>,
                      raw_messages: &mut Vec<Value>| {
        if !pending_calls.is_empty() || pending_user_text.is_empty() {
            return;
        }
        let joined = pending_user_text.drain(..).collect::<Vec<_>>().join("");
        if !joined.is_empty() {
            raw_messages.push(json!({ "role": "user", "content": joined }));
        }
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
                flush_user(&pending_calls, &mut pending_user_text, &mut raw_messages);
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
                    if let Some(t) = extract_text_or_placeholder(part) {
                        pending_user_text.push(t);
                    }
                }
                flush_user(&pending_calls, &mut pending_user_text, &mut raw_messages);
            }
        }
    }

    flush_user(&pending_calls, &mut pending_user_text, &mut raw_messages);
    let messages = sanitize_openai_messages(raw_messages);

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
                    fn_obj.insert("parameters".to_string(), normalize_tool_parameters(decl));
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
}

impl StreamTranslator {
    pub fn new() -> Self {
        Self {
            tool_calls: BTreeMap::new(),
            emitted_finish: false,
            last_usage: None,
        }
    }

    pub fn feed_data(&mut self, data: &str) -> Vec<Value> {
        if data.trim() == "[DONE]" {
            return self.finish();
        }
        let Ok(ev) = serde_json::from_str::<Value>(data) else {
            return Vec::new();
        };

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
            let args: Value = if tc.arguments.trim().is_empty() {
                json!({})
            } else {
                serde_json::from_str(&tc.arguments).unwrap_or_else(|_| json!({}))
            };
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
