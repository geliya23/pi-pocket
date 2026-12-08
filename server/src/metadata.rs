//! Public model/usage projection. Native provider configuration stays on the host.
use serde_json::Value;

fn fields(value: &mut Value, allowed: &[&str]) {
    if let Some(object) = value.as_object_mut() {
        object.retain(|key, _| allowed.contains(&key.as_str()));
    }
}
fn model(value: &mut Value) {
    fields(
        value,
        &[
            "id",
            "provider",
            "name",
            "reasoning",
            "input",
            "contextWindow",
            "maxTokens",
            "cost",
        ],
    );
    if let Some(cost) = value.get_mut("cost") {
        fields(cost, &["input", "output", "cacheRead", "cacheWrite"]);
    }
}
pub fn project(record: &mut Value) {
    if record["type"] != "response" || record["success"] != true {
        return;
    }
    let command = record["command"].as_str().unwrap_or("").to_owned();
    let Some(data) = record.get_mut("data") else {
        return;
    };
    match command.as_str() {
        "get_state" => {
            if let Some(object) = data.as_object_mut() {
                object.remove("sessionFile");
            }
            if let Some(value) = data.get_mut("model") {
                model(value);
            }
        }
        "get_available_models" => {
            let models = data.get_mut("models").and_then(Value::as_array_mut);
            if let Some(models) = models {
                models.truncate(500);
                for value in models {
                    model(value);
                }
            }
            fields(data, &["models"]);
        }
        "set_model" => model(data),
        "get_session_stats" => {
            fields(
                data,
                &[
                    "userMessages",
                    "assistantMessages",
                    "toolCalls",
                    "toolResults",
                    "totalMessages",
                    "tokens",
                    "cost",
                    "contextUsage",
                ],
            );
            if let Some(tokens) = data.get_mut("tokens") {
                fields(
                    tokens,
                    &["input", "output", "cacheRead", "cacheWrite", "total"],
                );
            }
            if let Some(context) = data.get_mut("contextUsage") {
                fields(context, &["tokens", "contextWindow", "percent"]);
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn model_secrets_and_host_paths_never_reach_public_metadata() {
        let raw = json!({"id":"model", "provider":"provider", "input":["text","image"],
            "headers":{"Authorization":"sentinel"},"baseUrl":"sentinel", "cost":{"input":1,"headers":"sentinel"}});
        for command in ["get_state", "get_available_models", "set_model"] {
            let data = match command {
                "get_state" => json!({"sessionFile":"sentinel","model":raw}),
                "get_available_models" => json!({"models":[raw]}),
                _ => raw.clone(),
            };
            let mut record =
                json!({"type":"response","success":true,"command":command,"data":data});
            project(&mut record);
            assert!(!record.to_string().contains("sentinel"));
            assert!(record.to_string().contains("image"));
        }
    }
    #[test]
    fn stats_preserve_unknown_values_without_native_identity() {
        let mut record = json!({"type":"response","success":true,"command":"get_session_stats",
            "data":{"sessionFile":"sentinel","sessionId":"sentinel","tokens":{"total":null,"path":"sentinel"},
                "cost":null,"contextUsage":null,"totalMessages":3}});
        project(&mut record);
        assert!(!record.to_string().contains("sentinel"));
        assert!(record["data"]["tokens"]["total"].is_null());
        assert!(record["data"]["contextUsage"].is_null());
        assert_eq!(record["data"]["totalMessages"], 3);
    }
}
