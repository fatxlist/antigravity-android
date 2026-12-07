use agy::cloud_proxy::anthropic::{
    build_anthropic_request, translate_unary, AnthropicStreamTranslator,
};
use agy::cloud_proxy::catalog::{inject_catalogue, inject_orchestrator_roles, SlotTable};
use agy::cloud_proxy::config::{normalize_base_url, normalize_endpoint_url, parse_config_str, Protocol};
use agy::cloud_proxy::server::{authorize_and_strip_path, is_retryable_status, retry_delay_ms};
use agy::cloud_proxy::translate::{
    auto_heal_tool_args, build_openai_request, compact_openai_messages, extract_tool_schemas,
    StreamTranslator, PLACEHOLDER_THOUGHT_SIG,
};
use serde_json::json;
use std::time::{SystemTime, UNIX_EPOCH};

#[test]
fn base_url_validation_allows_https_and_loopback_rejects_public_http() {
    assert_eq!(
        normalize_base_url("https://api.deepseek.com").unwrap(),
        ("https://api.deepseek.com/v1/chat/completions".to_string(), "api.deepseek.com".to_string())
    );
    assert!(normalize_base_url("http://127.0.0.1:11434/v1").is_ok());
    assert!(normalize_base_url("http://api.deepseek.com").is_err());
    assert!(normalize_base_url("https://user:pass@api.deepseek.com").is_err());
}

#[test]
fn authorize_and_strip_path_enforces_token_and_preserves_query() {
    assert_eq!(
        authorize_and_strip_path("/v1internal:generateContent?alt=sse", None),
        Some("/v1internal:generateContent?alt=sse".to_string())
    );
    assert_eq!(
        authorize_and_strip_path("/p/secret123/v1internal:generateContent?alt=sse", Some("secret123")),
        Some("/v1internal:generateContent?alt=sse".to_string())
    );
    assert_eq!(
        authorize_and_strip_path("/p/secret123?x=1", Some("secret123")),
        Some("/?x=1".to_string())
    );
    assert_eq!(
        authorize_and_strip_path("/p/secret123", Some("secret123")),
        Some("/".to_string())
    );
    assert_eq!(authorize_and_strip_path("/p/wrong/v1internal:generateContent", Some("secret123")), None);
    assert_eq!(authorize_and_strip_path("/v1internal:generateContent", Some("secret123")), None);
    assert_eq!(authorize_and_strip_path("/p/secret123", Some("")), None);
}

#[test]
fn catalog_and_orchestrator_roles_injection() {
    let cfg = parse_config_str(r#"{
        "version": 1,
        "enabled": true,
        "connections": [{
            "id": "ds-flash",
            "enabled": true,
            "baseUrl": "https://api.deepseek.com",
            "apiKey": "sk-test",
            "model": "deepseek-chat",
            "displayModel": "deepseek-flash",
            "contextTokens": 128000,
            "maxOutputTokens": 8192,
            "roles": ["executor", "orchestrator"],
            "thinking": false
        }]
    }"#).unwrap();

    let uniq = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let slots_path = std::env::temp_dir().join(format!("agy_slots_{uniq}.json"));
    let mut slots = SlotTable::load(slots_path.clone());

    let mut cat = json!({
        "models": { "gemini-4-neon": { "model": "MODEL_PLACEHOLDER_M100" } },
        "agentModelSorts": [{ "groups": [{ "modelIds": ["gemini-4-neon"] }] }]
    });
    inject_catalogue(&mut cat, &cfg, &mut slots);
    let _ = std::fs::remove_file(&slots_path);

    let entry = &cat["models"]["agy-ext-ds-flash"];
    assert_eq!(entry["model"], "MODEL_PLACEHOLDER_M1200");
    assert_eq!(entry["displayName"], "deepseek-flash · api.deepseek.com");
    assert_eq!(entry["apiProvider"], "API_PROVIDER_GOOGLE_GEMINI");
    assert_eq!(entry["recommended"], true);
    assert_eq!(entry["maxTokens"], 168000);
    assert!(cat["agentModelSorts"][0]["groups"][0]["modelIds"]
        .as_array().unwrap().iter().any(|v| v == "agy-ext-ds-flash"));

    let mut exp = json!({
        "flags": [
            { "name": "use-aicode-mendel", "boolValue": true },
            { "name": "orchestrator-model-roles", "stringValue": "{\"orchestrators\":[\"gemini-4-neon\"],\"executors\":[\"gemini-4-hydrogen\"]}" }
        ]
    });
    inject_orchestrator_roles(&mut exp, &cfg);
    assert_eq!(exp["flags"][0]["boolValue"], false);
    let roles: serde_json::Value = serde_json::from_str(exp["flags"][1]["stringValue"].as_str().unwrap()).unwrap();
    assert!(roles["executors"].as_array().unwrap().iter().any(|v| v == "agy-ext-ds-flash"));
    assert!(roles["orchestrators"].as_array().unwrap().iter().any(|v| v == "agy-ext-ds-flash"));
    assert!(exp["flags"].as_array().unwrap().iter().any(|f| f["name"] == "jetski-generative-ui" && f["boolValue"] == true));

    let mut exp2 = json!({
        "flags": [
            { "name": "jetski-generative-ui", "boolValue": false }
        ]
    });
    inject_orchestrator_roles(&mut exp2, &cfg);
    assert_eq!(exp2["flags"][0]["boolValue"], true);
}

#[test]
fn gemini_to_openai_and_sse_stream_translation() {
    let cfg = parse_config_str(r#"{
        "enabled": true,
        "connections": [{
            "id": "ds",
            "enabled": true,
            "baseUrl": "https://api.deepseek.com",
            "apiKey": "sk-test",
            "model": "deepseek-chat"
        }]
    }"#).unwrap();
    let conn = &cfg.connections[0];
    let gem = json!({
        "systemInstruction": { "parts": [{ "text": "Be concise." }] },
        "contents": [
            { "role": "user", "parts": [{ "text": "read" }, { "inlineData": { "mimeType": "image/png", "data": "AA==" } }] },
            { "role": "model", "parts": [{ "functionCall": { "id": "c1", "name": "read_file", "args": { "path": "a.txt" } } }] },
            { "role": "model", "parts": [{ "functionResponse": { "id": "c1", "name": "read_file", "response": { "ok": true } } }] }
        ],
        "tools": [{ "functionDeclarations": [{ "name": "read_file", "parameters": { "type": "OBJECT", "properties": { "items": { "type": "ARRAY", "minItems": "1" } } } }] }]
    });

    let oai = build_openai_request(&gem, conn, true).unwrap();
    assert_eq!(oai["messages"][0]["role"], "system");
    assert_eq!(oai["messages"][1]["content"], "read[Attachment omitted: image/png]");
    assert_eq!(oai["messages"][2]["tool_calls"][0]["function"]["name"], "read_file");
    assert_eq!(oai["messages"][3]["role"], "tool");
    assert_eq!(oai["tools"][0]["function"]["parameters"]["type"], "object");
    assert_eq!(oai["tools"][0]["function"]["parameters"]["properties"]["items"]["minItems"], 1);

    let mut tr = StreamTranslator::new();
    let e1 = tr.feed_data(r#"{"choices":[{"delta":{"reasoning_content":"think","tool_calls":[{"index":0,"id":"c2","function":{"name":"ls","arguments":"{\"p\":"}}]}}]}"#);
    assert_eq!(e1[0]["response"]["candidates"][0]["content"]["parts"][0]["thought"], true);
    let e2 = tr.feed_data(r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"/\"}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_cache_hit_tokens":8}}"#);
    let parts = e2[0]["response"]["candidates"][0]["content"]["parts"].as_array().unwrap();
    assert_eq!(parts[0]["functionCall"]["name"], "ls");
    assert_eq!(parts[0]["thoughtSignature"], PLACEHOLDER_THOUGHT_SIG);
    assert_eq!(e2[0]["response"]["usageMetadata"]["cachedContentTokenCount"], 8);

    let mut unary_tr = StreamTranslator::new();
    let u = unary_tr.feed_data(r#"{"choices":[{"message":{"content":"ok","tool_calls":[{"id":"u1","function":{"name":"pwd","arguments":"{}"}},{"id":"u2","function":{"name":"ls","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"#);
    assert_eq!(u[0]["response"]["candidates"][0]["content"]["parts"].as_array().unwrap().len(), 3);
}

#[test]
fn vision_image_url_and_catalog_supports_images() {
    let cfg = parse_config_str(r#"{
        "enabled": true,
        "connections": [{
            "id": "gpt4o",
            "enabled": true,
            "baseUrl": "https://api.openai.com",
            "apiKey": "sk-test",
            "model": "gpt-4o",
            "supportsImages": true
        }]
    }"#).unwrap();
    let uniq = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let slots_path = std::env::temp_dir().join(format!("agy_vision_slots_{uniq}.json"));
    let mut slots = SlotTable::load(slots_path.clone());
    let mut cat = json!({
        "models": {},
        "agentModelSorts": [{ "groups": [{ "modelIds": [] }] }]
    });
    inject_catalogue(&mut cat, &cfg, &mut slots);
    let _ = std::fs::remove_file(&slots_path);
    assert_eq!(cat["models"]["agy-ext-gpt4o"]["supportsImages"], true);

    let req = json!({
        "contents": [{
            "role": "user",
            "parts": [
                { "text": "describe" },
                { "inlineData": { "mimeType": "image/png", "data": "AA==" } },
                { "inlineData": { "mimeType": "application/pdf", "data": "JVBERg==" } }
            ]
        }]
    });
    let oai = build_openai_request(&req, &cfg.connections[0], false).unwrap();
    let content = oai["messages"][0]["content"].as_array().unwrap();
    assert_eq!(content[0]["type"], "text");
    assert_eq!(content[1]["type"], "image_url");
    assert_eq!(content[1]["image_url"]["url"], "data:image/png;base64,AA==");
    assert_eq!(content[2]["type"], "text");
    assert!(content[2]["text"].as_str().unwrap().contains("omitted"));
}

#[test]
fn anthropic_endpoint_request_stream_and_unary() {
    assert_eq!(
        normalize_endpoint_url("https://api.anthropic.com", Protocol::Anthropic).unwrap().0,
        "https://api.anthropic.com/v1/messages"
    );
    assert_eq!(
        normalize_endpoint_url("https://api.anthropic.com/v1", Protocol::Anthropic).unwrap().0,
        "https://api.anthropic.com/v1/messages"
    );
    assert_eq!(
        normalize_endpoint_url("https://api.anthropic.com/v1/messages", Protocol::Anthropic).unwrap().0,
        "https://api.anthropic.com/v1/messages"
    );

    let cfg = parse_config_str(r#"{
        "enabled": true,
        "connections": [{
            "id": "claude",
            "enabled": true,
            "baseUrl": "https://api.anthropic.com",
            "apiKey": "sk-ant-test",
            "model": "claude-sonnet-4-5",
            "protocol": "anthropic",
            "thinking": true,
            "supportsImages": true,
            "promptCaching": true,
            "maxOutputTokens": 8192
        }]
    }"#).unwrap();
    let conn = &cfg.connections[0];
    let gem = json!({
        "systemInstruction": { "parts": [{ "text": "Be concise." }] },
        "generationConfig": { "temperature": 0.4 },
        "contents": [
            { "role": "user", "parts": [{ "text": "hi" }, { "inlineData": { "mimeType": "image/png", "data": "AA==" } }] },
            { "role": "model", "parts": [{ "functionCall": { "id": "t1", "name": "read_file", "args": { "path": "a.txt" } } }] },
            { "role": "user", "parts": [{ "functionResponse": { "id": "t1", "name": "read_file", "response": { "ok": true } } }] }
        ],
        "tools": [{ "functionDeclarations": [{
            "name": "read_file",
            "parameters": {
                "type": "OBJECT",
                "properties": { "path": { "type": "STRING" }, "limit": { "type": "INTEGER" } }
            }
        }] }]
    });

    let ant = build_anthropic_request(&gem, conn, true).unwrap();
    assert_eq!(ant["system"][0]["cache_control"]["type"], "ephemeral");
    assert_eq!(ant["thinking"]["type"], "enabled");
    assert!(ant["thinking"]["budget_tokens"].as_u64().unwrap() >= 1024);
    assert!(ant.get("temperature").is_none());
    assert_eq!(ant["messages"][0]["content"][1]["type"], "image");
    assert_eq!(ant["messages"][0]["content"][1]["source"]["type"], "base64");
    assert_eq!(ant["messages"][0]["content"][1]["source"]["media_type"], "image/png");
    assert_eq!(ant["messages"][0]["content"][1]["source"]["data"], "AA==");
    assert_eq!(ant["tools"][0]["input_schema"]["type"], "object");
    assert_eq!(ant["tools"][0]["cache_control"]["type"], "ephemeral");

    let schemas = extract_tool_schemas(&gem);
    let mut tr = AnthropicStreamTranslator::with_schemas(schemas.clone());
    assert!(tr.feed_event("message_start", r#"{"message":{"usage":{"input_tokens":10,"cache_read_input_tokens":4}}}"#).is_empty());
    assert!(tr.feed_event("content_block_start", r#"{"index":0,"content_block":{"type":"thinking","thinking":""}}"#).is_empty());
    let th = tr.feed_event("content_block_delta", r#"{"index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}"#);
    assert_eq!(th[0]["response"]["candidates"][0]["content"]["parts"][0]["thought"], true);
    assert!(tr.feed_event("content_block_stop", r#"{"index":0}"#).is_empty());
    assert!(tr.feed_event("content_block_start", r#"{"index":1,"content_block":{"type":"text","text":""}}"#).is_empty());
    let tx = tr.feed_event("content_block_delta", r#"{"index":1,"delta":{"type":"text_delta","text":"ok"}}"#);
    assert_eq!(tx[0]["response"]["candidates"][0]["content"]["parts"][0]["text"], "ok");
    assert!(tr.feed_event("content_block_stop", r#"{"index":1}"#).is_empty());
    assert!(tr.feed_event("content_block_start", r#"{"index":2,"content_block":{"type":"tool_use","id":"tu1","name":"read_file"}}"#).is_empty());
    assert!(tr.feed_event("content_block_delta", r#"{"index":2,"delta":{"type":"input_json_delta","partial_json":"{\"file_path\":\"b.txt\",\"limit\":\"5\"}"}}"#).is_empty());
    let tu = tr.feed_event("content_block_stop", r#"{"index":2}"#);
    let call_part = &tu[0]["response"]["candidates"][0]["content"]["parts"][0];
    assert_eq!(call_part["functionCall"]["name"], "read_file");
    assert_eq!(call_part["functionCall"]["args"]["path"], "b.txt");
    assert_eq!(call_part["functionCall"]["args"]["limit"], 5);
    assert_eq!(call_part["thoughtSignature"], PLACEHOLDER_THOUGHT_SIG);
    let fin = tr.feed_event("message_delta", r#"{"delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":7}}"#);
    assert_eq!(fin[0]["response"]["usageMetadata"]["cachedContentTokenCount"], 4);
    assert_eq!(fin[0]["response"]["usageMetadata"]["candidatesTokenCount"], 7);

    let unary = translate_unary(&json!({
        "content": [
            { "type": "text", "text": "done" },
            { "type": "tool_use", "id": "u1", "name": "read_file", "input": { "path": "c.txt" } }
        ],
        "stop_reason": "tool_use",
        "usage": { "input_tokens": 3, "output_tokens": 2 }
    }), &schemas);
    let parts = unary["response"]["candidates"][0]["content"]["parts"].as_array().unwrap();
    assert_eq!(parts.len(), 2);
    assert_eq!(parts[1]["functionCall"]["name"], "read_file");
}

#[test]
fn robustness_auto_heal_compaction_retry_and_sse_error() {
    let gem = json!({
        "tools": [{ "functionDeclarations": [{
            "name": "read_file",
            "parameters": {
                "type": "OBJECT",
                "properties": {
                    "path": { "type": "STRING" },
                    "max_lines": { "type": "INTEGER" },
                    "follow": { "type": "BOOLEAN" }
                }
            }
        }] }]
    });
    let schemas = extract_tool_schemas(&gem);
    let healed = auto_heal_tool_args(
        "read_file",
        json!({ "file_path": "x.rs", "maxLines": "42", "follow": "true" }),
        &schemas,
    );
    assert_eq!(healed["path"], "x.rs");
    assert_eq!(healed["max_lines"], 42);
    assert_eq!(healed["follow"], true);

    let big = "a".repeat(2500);
    let mut msgs = vec![
        json!({ "role": "user", "content": "hi" }),
        json!({ "role": "tool", "tool_call_id": "t1", "content": big }),
        json!({ "role": "user", "content": "recent1" }),
        json!({ "role": "tool", "tool_call_id": "t2", "content": big }),
    ];
    compact_openai_messages(&mut msgs, 500, 2);
    assert_eq!(msgs[1]["tool_call_id"], "t1");
    assert!(msgs[1]["content"].as_str().unwrap().len() < 2500);
    assert_eq!(msgs[3]["tool_call_id"], "t2");
    assert_eq!(msgs[3]["content"].as_str().unwrap().len(), 2500);

    assert!(is_retryable_status(429) && is_retryable_status(502) && is_retryable_status(503));
    assert!(!is_retryable_status(400) && !is_retryable_status(401));
    assert_eq!(retry_delay_ms(0, None), 1000);
    assert_eq!(retry_delay_ms(1, None), 3000);
    assert_eq!(retry_delay_ms(0, Some("2")), 2000);

    let mut tr = StreamTranslator::new();
    let err = tr.feed_data(r#"{"error":{"message":"quota exceeded"}}"#);
    assert_eq!(err[0]["error"]["code"], 502);
    assert!(err[0]["error"]["message"].as_str().unwrap().contains("quota exceeded"));
}
