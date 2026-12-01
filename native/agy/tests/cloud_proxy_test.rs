use agy::cloud_proxy::catalog::{inject_catalogue, inject_orchestrator_roles, SlotTable};
use agy::cloud_proxy::config::{normalize_base_url, parse_config_str};
use agy::cloud_proxy::translate::{build_openai_request, StreamTranslator, PLACEHOLDER_THOUGHT_SIG};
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
