use crate::cloud_proxy::config::{ConnectionConfig, ExternalModelsConfig};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

const SLOT_FIRST: u32 = 1200;
const SLOT_LAST: u32 = 1650;
const HOST_OUTPUT_RESERVE: u64 = 40_000;
const ROLE_FLAG: &str = "orchestrator-model-roles";
const GENERATIVE_UI_FLAG: &str = "jetski-generative-ui";
const AICODE_FLAGS: [&str; 3] = [
    "use-aicode-mendel",
    "shadow-call-aicode-mendel",
    "use-aicode-jetski-endpoint",
];

pub struct SlotTable {
    path: PathBuf,
    slots: HashMap<String, u32>,
}

impl SlotTable {
    pub fn load(path: PathBuf) -> Self {
        let slots = fs::read_to_string(&path)
            .ok()
            .and_then(|raw| serde_json::from_str::<HashMap<String, u32>>(&raw).ok())
            .unwrap_or_default();
        Self { path, slots }
    }

    pub fn assign(&mut self, ids: &[String], reserved: &HashSet<u32>) -> HashMap<String, String> {
        let mut taken: HashSet<u32> = reserved.clone();
        let mut assigned = HashMap::new();
        let mut changed = false;

        for id in ids {
            if let Some(&slot) = self.slots.get(id) {
                if (SLOT_FIRST..=SLOT_LAST).contains(&slot) && !taken.contains(&slot) {
                    taken.insert(slot);
                    assigned.insert(id.clone(), format!("MODEL_PLACEHOLDER_M{slot}"));
                }
            }
        }

        let mut cursor = SLOT_FIRST;
        for id in ids {
            if assigned.contains_key(id) {
                continue;
            }
            while cursor <= SLOT_LAST && taken.contains(&cursor) {
                cursor += 1;
            }
            if cursor > SLOT_LAST {
                break;
            }
            taken.insert(cursor);
            self.slots.insert(id.clone(), cursor);
            assigned.insert(id.clone(), format!("MODEL_PLACEHOLDER_M{cursor}"));
            changed = true;
            cursor += 1;
        }

        if changed {
            let _ = write_atomic_0600(&self.path, &serde_json::to_string_pretty(&self.slots).unwrap_or_default());
        }
        assigned
    }
}

fn write_atomic_0600(path: &Path, content: &str) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = path.with_extension("tmp");
    let mut file = fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(&tmp)?;
    file.write_all(content.as_bytes())?;
    file.sync_all()?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    }
    fs::rename(&tmp, path)?;
    Ok(())
}

fn parse_placeholder_num(value: Option<&Value>) -> Option<u32> {
    let s = value?.as_str()?;
    s.strip_prefix("MODEL_PLACEHOLDER_M")?.parse::<u32>().ok()
}

pub fn active_connections(cfg: &ExternalModelsConfig) -> Vec<&ConnectionConfig> {
    if !cfg.enabled {
        return Vec::new();
    }
    cfg.connections.iter().filter(|c| c.is_usable()).collect()
}

pub fn inject_catalogue(doc: &mut Value, cfg: &ExternalModelsConfig, slots: &mut SlotTable) {
    let active = active_connections(cfg);
    if active.is_empty() {
        return;
    }

    let Some(root) = doc.as_object_mut() else { return };
    let models_val = root.entry("models").or_insert_with(|| Value::Object(Map::new()));
    let Some(models_map) = models_val.as_object_mut() else { return };

    let mut reserved = HashSet::new();
    for v in models_map.values() {
        if let Some(num) = parse_placeholder_num(v.get("model")) {
            reserved.insert(num);
        }
    }

    let mut candidates: Vec<(&ConnectionConfig, String)> = Vec::new();
    for conn in active {
        let mid = conn.model_id();
        if !models_map.contains_key(&mid) {
            candidates.push((conn, mid));
        }
    }
    if candidates.is_empty() {
        return;
    }

    let ids: Vec<String> = candidates.iter().map(|(_, id)| id.clone()).collect();
    let assigned = slots.assign(&ids, &reserved);

    let mut added_ids = Vec::new();
    for (conn, mid) in candidates {
        let Some(slot_name) = assigned.get(&mid) else { continue };
        let max_tokens = conn.context_tokens + conn.max_output_tokens.max(HOST_OUTPUT_RESERVE);
        models_map.insert(
            mid.clone(),
            json!({
                "model": slot_name,
                "displayName": conn.display_name(),
                "apiProvider": "API_PROVIDER_GOOGLE_GEMINI",
                "modelProvider": "MODEL_PROVIDER_GOOGLE",
                "supportsImages": conn.supports_images,
                "supportsThinking": conn.thinking,
                "recommended": true,
                "maxTokens": max_tokens,
                "maxOutputTokens": conn.max_output_tokens,
                "quotaInfo": { "remainingFraction": 1 }
            }),
        );
        added_ids.push(mid);
    }

    if added_ids.is_empty() {
        return;
    }

    if let Some(sorts) = root.get_mut("agentModelSorts").and_then(Value::as_array_mut) {
        for sort in sorts {
            if let Some(groups) = sort.get_mut("groups").and_then(Value::as_array_mut) {
                if let Some(first) = groups.first_mut().and_then(Value::as_object_mut) {
                    let list = first.entry("modelIds").or_insert_with(|| Value::Array(Vec::new()));
                    if let Some(arr) = list.as_array_mut() {
                        for id in &added_ids {
                            if !arr.iter().any(|x| x.as_str() == Some(id.as_str())) {
                                arr.push(Value::String(id.clone()));
                            }
                        }
                    }
                }
            }
        }
    }
}

pub fn inject_orchestrator_roles(doc: &mut Value, cfg: &ExternalModelsConfig) {
    let active = active_connections(cfg);
    if active.is_empty() {
        return;
    }

    let Some(flags) = doc.get_mut("flags").and_then(Value::as_array_mut) else { return };
    let mut has_gen_ui = false;
    for flag in flags.iter_mut() {
        let name = flag.get("name").and_then(Value::as_str).unwrap_or("");
        let is_aicode = AICODE_FLAGS.contains(&name)
            && flag.get("boolValue").and_then(Value::as_bool) == Some(true);
        let is_gen_ui = name == GENERATIVE_UI_FLAG;
        if is_aicode {
            if let Some(obj) = flag.as_object_mut() {
                obj.insert("boolValue".to_string(), Value::Bool(false));
            }
        } else if is_gen_ui {
            has_gen_ui = true;
            if let Some(obj) = flag.as_object_mut() {
                obj.insert("boolValue".to_string(), Value::Bool(true));
            }
        }
    }
    if !has_gen_ui {
        flags.push(json!({ "name": GENERATIVE_UI_FLAG, "boolValue": true }));
    }

    let orch_ids: Vec<String> = active
        .iter()
        .filter(|c| c.allows_role("orchestrator"))
        .map(|c| c.model_id())
        .collect();
    let exec_ids: Vec<String> = active
        .iter()
        .filter(|c| c.allows_role("executor"))
        .map(|c| c.model_id())
        .collect();

    for flag in flags.iter_mut() {
        if flag.get("name").and_then(Value::as_str) != Some(ROLE_FLAG) {
            continue;
        }
        let Some(raw) = flag.get("stringValue").and_then(Value::as_str) else { continue };
        let Ok(mut roles_val) = serde_json::from_str::<Value>(raw) else { continue };
        let Some(roles_obj) = roles_val.as_object_mut() else { continue };

        append_unique_strings(roles_obj.get_mut("orchestrators"), &orch_ids);
        append_unique_strings(roles_obj.get_mut("executors"), &exec_ids);

        if let Ok(updated) = serde_json::to_string(&roles_val) {
            if let Some(obj) = flag.as_object_mut() {
                obj.insert("stringValue".to_string(), Value::String(updated));
            }
        }
    }
}

fn append_unique_strings(target: Option<&mut Value>, additions: &[String]) {
    let Some(arr) = target.and_then(Value::as_array_mut) else { return };
    for id in additions {
        if !arr.iter().any(|x| x.as_str() == Some(id.as_str())) {
            arr.push(Value::String(id.clone()));
        }
    }
}
