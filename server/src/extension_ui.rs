//! Bounded, allow-list-only projection of Pi's extension UI subprotocol.
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, VecDeque};

pub const MAX_PENDING: usize = 32;
pub const MAX_BYTES: usize = 256 * 1024;
pub const MAX_TTL: u64 = 300_000;

pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis()
        .min(u64::MAX as u128) as u64
}
pub fn bounded(value: &Value, max: usize) -> Option<&str> {
    let text = value.as_str()?;
    // Early byte bound avoids walking unbounded strings; the public limits are characters.
    (text.len() <= max * 4 && text.chars().count() <= max).then_some(text)
}
pub fn request_id(record: &Value) -> Option<&str> {
    bounded(&record["id"], 128).filter(|id| !id.is_empty())
}
pub fn dialog(method: &str) -> bool {
    matches!(method, "select" | "confirm" | "input" | "editor")
}
fn text(
    src: &Value,
    dst: &mut Map<String, Value>,
    key: &str,
    max: usize,
    required: bool,
) -> Option<()> {
    match src.get(key) {
        Some(value) => {
            dst.insert(key.into(), json!(bounded(value, max)?));
        }
        None if required => return None,
        None => {}
    }
    Some(())
}
fn lines(value: &Value, count: usize, width: usize) -> Option<Value> {
    let array = value.as_array()?;
    if array.len() > count {
        return None;
    }
    Some(Value::Array(
        array
            .iter()
            .map(|v| bounded(v, width).map(|s| json!(s)))
            .collect::<Option<Vec<_>>>()?,
    ))
}
/// Unknown properties are never forwarded. Invalid known properties reject the entire request.
pub fn sanitize(src: &Value, now: u64) -> Option<Value> {
    let id = request_id(src)?;
    let method = src["method"].as_str()?;
    let mut dst = Map::new();
    dst.insert("type".into(), json!("extension_ui_request"));
    dst.insert("id".into(), json!(id));
    dst.insert("method".into(), json!(method));
    match method {
        "select" | "confirm" | "input" | "editor" => {
            text(src, &mut dst, "title", 8192, true)?;
            match method {
                "select" => {
                    dst.insert("options".into(), lines(&src["options"], 64, 512)?);
                }
                "confirm" => {
                    text(src, &mut dst, "message", 8192, true)?;
                }
                "input" => {
                    text(src, &mut dst, "placeholder", 8192, false)?;
                }
                "editor" => {
                    text(src, &mut dst, "prefill", 65536, false)?;
                }
                _ => unreachable!(),
            }
            let ttl = match src.get("timeout") {
                Some(v) => v.as_u64()?.min(MAX_TTL),
                None => MAX_TTL,
            };
            if src.get("timeout").is_some() {
                dst.insert("timeout".into(), json!(ttl));
            }
            dst.insert("expiresAt".into(), json!(now.saturating_add(ttl)));
        }
        "notify" => {
            text(src, &mut dst, "message", 4096, true)?;
            if let Some(kind) = src.get("notifyType") {
                let kind = kind.as_str()?;
                if !matches!(kind, "info" | "warning" | "error") {
                    return None;
                }
                dst.insert("notifyType".into(), json!(kind));
            }
        }
        "setStatus" => {
            text(src, &mut dst, "statusKey", 128, true)?;
            if src.get("statusText").is_some_and(|v| !v.is_null()) {
                text(src, &mut dst, "statusText", 8192, true)?;
            }
        }
        "setWidget" => {
            text(src, &mut dst, "widgetKey", 128, true)?;
            if let Some(value) = src.get("widgetLines").filter(|v| !v.is_null()) {
                dst.insert("widgetLines".into(), lines(value, 100, 512)?);
            }
            if let Some(value) = src.get("widgetPlacement") {
                let value = value.as_str()?;
                if !matches!(value, "aboveEditor" | "belowEditor") {
                    return None;
                }
                dst.insert("widgetPlacement".into(), json!(value));
            }
        }
        "setTitle" => {
            text(src, &mut dst, "title", 8192, true)?;
        }
        "set_editor_text" => {
            text(src, &mut dst, "text", 65536, true)?;
        }
        _ => return None,
    }
    Some(Value::Object(dst))
}

pub struct Pending {
    pub record: Value,
    pub bytes: usize,
}
#[derive(Default)]
pub struct Bridge {
    pub pending: BTreeMap<String, Pending>,
    pub bytes: usize,
    pub resolved: VecDeque<(String, &'static str)>,
    presentation: VecDeque<Pending>,
}
impl Bridge {
    /// Keep only bounded display state, never notification history or editor drafts.
    pub fn present(&mut self, record: &Value) {
        let Some(method) = record["method"].as_str() else {
            return;
        };
        let key_field = match method {
            "setStatus" => "statusKey",
            "setWidget" => "widgetKey",
            "setTitle" => "title",
            _ => return,
        };
        self.presentation.retain(|item| {
            item.record["method"] != method
                || (method != "setTitle" && item.record[key_field] != record[key_field])
        });
        if (method == "setStatus" && record.get("statusText").is_none())
            || (method == "setWidget" && record.get("widgetLines").is_none())
        {
            return;
        }
        let bytes = serde_json::to_vec(record)
            .map(|v| v.len())
            .unwrap_or(usize::MAX);
        // A single oversized widget is broadcast live but cannot evict the whole snapshot.
        if bytes > 64 * 1024 - 2 {
            return;
        }
        self.presentation.push_back(Pending {
            record: record.clone(),
            bytes,
        });
        while self
            .presentation
            .iter()
            .filter(|item| item.record["method"] == method)
            .count()
            > 32
        {
            if let Some(index) = self
                .presentation
                .iter()
                .position(|item| item.record["method"] == method)
            {
                self.presentation.remove(index);
            }
        }
        while self
            .presentation
            .iter()
            .map(|item| item.bytes + 1)
            .sum::<usize>()
            + 2
            > 64 * 1024
        {
            self.presentation.pop_front();
        }
    }
    pub fn remember(&mut self, id: &str, status: &'static str) {
        self.resolved.retain(|v| v.0 != id);
        self.resolved.push_back((id.into(), status));
        while self.resolved.len() > 64 {
            self.resolved.pop_front();
        }
    }
    pub fn remove(&mut self, id: &str) -> Option<Pending> {
        let item = self.pending.remove(id)?;
        self.bytes -= item.bytes;
        Some(item)
    }
    pub fn seen(&self, id: &str) -> bool {
        self.pending.contains_key(id) || self.resolved.iter().any(|v| v.0 == id)
    }
    pub fn snapshot(&self, session: &str) -> Value {
        json!({"type":"extension_ui_pending", "sessionId":session,
            "items":self.pending.values().map(|v| v.record.clone()).collect::<Vec<_>>(),
            "resolved":self.resolved.iter().map(|(id,status)|json!({"requestId":id,"status":status})).collect::<Vec<_>>(),
            "presentation":self.presentation.iter().map(|item|item.record.clone()).collect::<Vec<_>>()})
    }
}
/// A response is exactly one discriminated payload, never arbitrary RPC fields.
pub fn response(request: &Value, src: &Value) -> Option<Value> {
    if !dialog(request["method"].as_str()?) {
        return None;
    }
    let object = src.as_object()?;
    if object.len() != 1 {
        return None;
    }
    if src.get("cancelled") == Some(&json!(true)) {
        return Some(json!({"cancelled":true}));
    }
    match request["method"].as_str()? {
        "confirm" => Some(json!({"confirmed":src.get("confirmed")?.as_bool()?})),
        "select" | "input" | "editor" => {
            let value = bounded(src.get("value")?, 65536)?;
            if request["method"] == "select"
                && !request["options"]
                    .as_array()?
                    .iter()
                    .any(|v| v.as_str() == Some(value))
            {
                return None;
            }
            Some(json!({"value":value}))
        }
        _ => None,
    }
}
pub fn envelope(src: &Value) -> Option<(&str, &str, &Value)> {
    let object = src.as_object()?;
    if object.len() != 4 || src["type"] != "extension_ui_response" {
        return None;
    }
    let id = bounded(&src["id"], 128)?;
    uuid::Uuid::parse_str(id).ok()?;
    let request = bounded(&src["requestId"], 128).filter(|s| !s.is_empty())?;
    Some((id, request, src.get("response")?))
}
pub fn cancel(id: &str) -> Value {
    json!({"type":"extension_ui_response","id":id,"cancelled":true})
}

pub fn project_commands(record: &mut Value) {
    if record["type"] != "response" || record["command"] != "get_commands" {
        return;
    }
    let commands = record["data"]["commands"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .filter_map(|item| {
                    let name = bounded(&item["name"], 128).filter(|s| {
                        !s.is_empty()
                            && s.bytes()
                                .all(|c| c.is_ascii_alphanumeric() || b"_-.:".contains(&c))
                    })?;
                    let source = item["source"].as_str()?;
                    if !matches!(source, "extension" | "prompt" | "skill") {
                        return None;
                    }
                    let mut value = json!({"name":name,"source":source});
                    if let Some(description) = item.get("description") {
                        value["description"] = json!(bounded(description, 8192)?);
                    }
                    Some(value)
                })
                .take(200)
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    record["data"] = json!({"commands":commands});
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dialogs_and_responses_are_strict() {
        for method in ["select", "confirm", "input", "editor"] {
            let request = sanitize(&json!({"id":"pi-id","method":method,"title":"T","message":"M","options":["yes"],"prefill":"x","timeout":900000,"path":"secret"}), 100).unwrap();
            assert_eq!(request["expiresAt"], 300100);
            assert!(request.get("path").is_none());
            assert!(response(&request, &json!({"cancelled":true})).is_some());
            let payload = if method == "confirm" {
                json!({"confirmed":false})
            } else {
                json!({"value":"yes"})
            };
            assert!(response(&request, &payload).is_some());
            assert!(response(&request, &json!({"confirmed":true,"value":"yes"})).is_none());
            assert!(response(&request, &json!({"cancelled":false})).is_none());
        }
        let select = sanitize(
            &json!({"id":"s","method":"select","title":"T","options":["yes"]}),
            0,
        )
        .unwrap();
        assert!(response(&select, &json!({"value":"no"})).is_none());
        assert_eq!(
            sanitize(
                &json!({"id":"i","method":"input","title":"T","timeout":0}),
                5
            )
            .unwrap()["expiresAt"],
            5
        );
    }
    #[test]
    fn one_way_and_bounds() {
        for src in [
            json!({"method":"notify","message":"hi"}),
            json!({"method":"setStatus","statusKey":"k"}),
            json!({"method":"setWidget","widgetKey":"k","widgetLines":["hi"]}),
            json!({"method":"setTitle","title":"t"}),
            json!({"method":"set_editor_text","text":"draft"}),
        ] {
            let mut src = src;
            src["id"] = json!("id");
            src["unknown"] = json!("secret");
            let projected = sanitize(&src, 0).unwrap();
            assert!(projected.get("unknown").is_none());
            assert!(projected.get("expiresAt").is_none());
            assert!(response(&projected, &json!({"value":"x"})).is_none());
        }
        assert!(sanitize(
            &json!({"id":"x","method":"notify","message":"x".repeat(4097)}),
            0
        )
        .is_none());
        assert!(sanitize(
            &json!({"id":"x","method":"select","title":"t","options":vec!["x";65]}),
            0
        )
        .is_none());
        assert!(sanitize(
            &json!({"id":"x","method":"editor","title":"t","prefill":"x".repeat(65537)}),
            0
        )
        .is_none());
        assert!(sanitize(
            &json!({"id":"x","method":"setWidget","widgetKey":"k","widgetLines":vec!["x";101]}),
            0
        )
        .is_none());
        assert!(sanitize(
            &json!({"id":"x","method":"input","title":"t","timeout":-1}),
            0
        )
        .is_none());
        assert!(sanitize(
            &json!({"id":"x".repeat(129),"method":"input","title":"t"}),
            0
        )
        .is_none());
    }
    #[test]
    fn exact_character_and_collection_limits() {
        assert!(bounded(&json!("界".repeat(512)), 512).is_some());
        assert!(bounded(&json!("界".repeat(513)), 512).is_none());
        let cases = [
            json!({"id":"x","method":"input","title":"x".repeat(8193)}),
            json!({"id":"x","method":"confirm","title":"t","message":"x".repeat(8193)}),
            json!({"id":"x","method":"select","title":"t","options":["x".repeat(513)]}),
            json!({"id":"x","method":"setStatus","statusKey":"x".repeat(129)}),
            json!({"id":"x","method":"setWidget","widgetKey":"k","widgetLines":["x".repeat(513)]}),
            json!({"id":"x","method":"set_editor_text","text":"x".repeat(65537)}),
        ];
        for invalid in cases {
            assert!(sanitize(&invalid, 0).is_none());
        }
        let request = sanitize(&json!({"id":"x","method":"input","title":"t"}), 0).unwrap();
        assert!(response(&request, &json!({"value":"x".repeat(65536)})).is_some());
        assert!(response(&request, &json!({"value":"x".repeat(65537)})).is_none());
        let valid = json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":"x","response":{"cancelled":true}});
        assert!(envelope(&valid).is_some());
        let mut invalid = valid.clone();
        invalid["extra"] = json!(true);
        assert!(envelope(&invalid).is_none());
        let mut invalid = valid;
        invalid["id"] = json!("not-uuid");
        assert!(envelope(&invalid).is_none());
    }
    #[test]
    fn presentation_is_keyed_clearable_and_bounded() {
        let mut state = Bridge::default();
        for i in 0..80 {
            state.remember(&format!("old{i}"), "answered");
        }
        assert_eq!(state.resolved.len(), 64);
        assert!(!state.seen("old0"));
        assert!(state.seen("old79"));
        for i in 0..40 {
            for (method, key, content) in [
                ("setStatus", "statusKey", "statusText"),
                ("setWidget", "widgetKey", "widgetLines"),
            ] {
                let mut record = json!({"id":format!("{method}-{i}"),"method":method});
                record[key] = json!(format!("k{i}"));
                record[content] = if method == "setWidget" {
                    json!(["Line"])
                } else {
                    json!("Status")
                };
                state.present(&sanitize(&record, 0).unwrap());
            }
        }
        state.present(
            &sanitize(&json!({"id":"title","method":"setTitle","title":"one"}), 0).unwrap(),
        );
        state.present(
            &sanitize(&json!({"id":"title2","method":"setTitle","title":"two"}), 0).unwrap(),
        );
        assert_eq!(state.presentation.len(), 65);
        state.present(
            &sanitize(
                &json!({"id":"clear","method":"setStatus","statusKey":"k39"}),
                0,
            )
            .unwrap(),
        );
        state.present(
            &sanitize(
                &json!({"id":"clear2","method":"setWidget","widgetKey":"k39"}),
                0,
            )
            .unwrap(),
        );
        assert_eq!(state.presentation.len(), 63);
        state.present(
            &sanitize(
                &json!({"id":"notify","method":"notify","message":"not cached"}),
                0,
            )
            .unwrap(),
        );
        state.present(
            &sanitize(
                &json!({"id":"editor","method":"set_editor_text","text":"draft"}),
                0,
            )
            .unwrap(),
        );
        assert_eq!(state.presentation.len(), 63);
        for i in 0..20 {
            state.present(&sanitize(&json!({"id":format!("large{i}"),"method":"setStatus","statusKey":format!("large{i}"),"statusText":"x".repeat(8192)}), 0).unwrap());
        }
        let snapshot = state.snapshot("session");
        assert!(serde_json::to_vec(&snapshot["presentation"]).unwrap().len() <= 64 * 1024);
        assert!(serde_json::to_vec(&snapshot).unwrap().len() <= 384 * 1024);
        assert!(snapshot["presentation"]
            .as_array()
            .unwrap()
            .iter()
            .all(|v| v["method"] != "set_editor_text" && v["method"] != "notify"));
    }
    #[test]
    fn command_projection_removes_paths_and_caps() {
        let mut record = json!({"type":"response","command":"get_commands","data":{"path":"secret","commands":[{"name":"skill:abc","description":"ok","source":"skill","sourceInfo":{"path":"/secret"}},{"name":"/bad/path","source":"skill"},{"name":"x","source":"bad"}]}});
        project_commands(&mut record);
        assert_eq!(
            record["data"],
            json!({"commands":[{"name":"skill:abc","description":"ok","source":"skill"}]})
        );
        record["data"]["commands"] = json!(vec![json!({"name":"x","source":"extension"}); 201]);
        project_commands(&mut record);
        assert_eq!(record["data"]["commands"].as_array().unwrap().len(), 200);
    }
}
