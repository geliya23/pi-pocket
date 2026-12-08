use crate::config::{Config, Result, MAX_FRAME};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, BufReader};

const MAX_SESSION_NAME: usize = 120;
const MAX_SESSION_NAME_SCAN: usize = 64 * 1024 * 1024;
const MAX_LIST_IO: u64 = 512 * 1024 * 1024;
const MAX_LIST_CANDIDATES: usize = 64;
const MAX_DIRECTORY_ENTRIES: usize = 4096;

pub enum Frame {
    Data(Vec<u8>),
    Oversized,
    Eof,
}
/// Read newline-delimited data with a strict allocation cap, draining oversized lines.
pub async fn frame<R: AsyncBufRead + Unpin>(reader: &mut R, cap: usize) -> std::io::Result<Frame> {
    let mut data = Vec::with_capacity(1024.min(cap));
    let mut oversized = false;
    loop {
        let chunk = reader.fill_buf().await?;
        if chunk.is_empty() {
            return Ok(if oversized {
                Frame::Oversized
            } else if data.is_empty() {
                Frame::Eof
            } else {
                Frame::Data(data)
            });
        }
        let end = chunk.iter().position(|b| *b == b'\n');
        let take = end.map(|n| n + 1).unwrap_or(chunk.len());
        if !oversized && data.len() + take <= cap {
            data.extend_from_slice(&chunk[..take]);
        } else {
            oversized = true;
            data.clear();
        }
        reader.consume(take);
        if end.is_some() {
            return Ok(if oversized {
                Frame::Oversized
            } else {
                Frame::Data(data)
            });
        }
    }
}

#[derive(Clone)]
pub struct SessionFile {
    pub id: String,
    pub project: String,
    pub path: PathBuf,
    pub name: String,
    pub updated: String,
}
#[derive(Clone)]
pub struct ActiveSession {
    pub id: String,
    pub project: String,
    pub updated: String,
}

fn bounded_name(raw: &str) -> Option<String> {
    let mut name = String::new();
    let mut count = 0;
    let mut space = false;
    for ch in raw.chars() {
        if ch.is_whitespace() || ch.is_control() {
            space = !name.is_empty();
            continue;
        }
        if space {
            if count == MAX_SESSION_NAME {
                break;
            }
            name.push(' ');
            count += 1;
            space = false;
        }
        if count == MAX_SESSION_NAME {
            break;
        }
        name.push(ch);
        count += 1;
    }
    let name = name.trim_end().to_owned();
    (!name.is_empty()).then_some(name)
}

fn text_content(message: &Value) -> Option<String> {
    let content = message.get("content")?;
    if let Some(text) = content.as_str() {
        return bounded_name(text);
    }
    content.as_array()?.iter().find_map(|part| {
        if part.get("type").and_then(Value::as_str) == Some("text") {
            part.get("text")
                .and_then(Value::as_str)
                .and_then(bounded_name)
        } else {
            None
        }
    })
}

struct NameRead {
    name: String,
    bytes: u64,
    reasons: std::collections::BTreeSet<&'static str>,
}
async fn session_name_budget(path: &Path, fallback: &str, budget: u64) -> NameRead {
    let mut result = NameRead {
        name: fallback.to_owned(),
        bytes: 0,
        reasons: Default::default(),
    };
    let Ok(file) = tokio::fs::File::open(path).await else {
        result.reasons.insert("ioError");
        return result;
    };
    let before = file.metadata().await.ok();
    if before.is_none() {
        result.reasons.insert("ioError");
    }
    // Read through EOF (including late rename/clear), unless an explicit budget prevents it.
    let cap = budget.min(MAX_SESSION_NAME_SCAN as u64);
    let mut reader = BufReader::with_capacity(16 * 1024, file.take(cap));
    let mut metadata_name = None;
    let mut first_user = None;
    loop {
        match frame(&mut reader, MAX_FRAME).await {
            Ok(Frame::Data(raw)) => {
                if !raw.ends_with(b"\n") {
                    result.reasons.insert("incompleteRecord");
                    continue;
                }
                let Ok(value) = serde_json::from_slice::<Value>(&raw) else {
                    result.reasons.insert("invalidRecord");
                    continue;
                };
                match value.get("type").and_then(Value::as_str) {
                    Some("session_info") => {
                        // Empty Pi metadata names explicitly clear the title.
                        if let Some(name) = value.get("name").and_then(Value::as_str) {
                            metadata_name = bounded_name(name);
                        }
                    }
                    Some("message")
                        if first_user.is_none() && value["message"]["role"] == "user" =>
                    {
                        first_user = text_content(&value["message"]);
                    }
                    _ => {}
                }
            }
            Ok(Frame::Oversized) => {
                result.reasons.insert("oversizedRecord");
            }
            Ok(Frame::Eof) => break,
            Err(_) => {
                result.reasons.insert("ioError");
                break;
            }
        }
    }
    result.bytes = cap - reader.get_ref().limit();
    let after = reader.get_ref().get_ref().metadata().await.ok();
    if before.as_ref().is_some_and(|m| m.len() > cap)
        || after.as_ref().is_some_and(|m| m.len() > result.bytes)
    {
        result.reasons.insert("nameScanLimit");
    }
    match (&before, &after) {
        (Some(a), Some(b)) => {
            if a.len() != b.len() {
                result.reasons.insert("changedDuringRead");
            }
            match (a.modified(), b.modified()) {
                (Ok(a), Ok(b)) if a != b => {
                    result.reasons.insert("changedDuringRead");
                }
                (Ok(_), Ok(_)) => {}
                _ => {
                    result.reasons.insert("ioError");
                }
            }
        }
        _ => {
            result.reasons.insert("ioError");
        }
    }
    result.name = metadata_name
        .or(first_user)
        .unwrap_or_else(|| fallback.to_owned());
    result
}
#[cfg(test)]
async fn session_name(path: &Path, fallback: &str) -> String {
    session_name_budget(path, fallback, MAX_SESSION_NAME_SCAN as u64)
        .await
        .name
}

fn filename_id(path: &Path) -> Option<String> {
    let name = path.file_stem()?.to_str()?;
    // Pi's normal session filename contains an ISO timestamp followed by a UUID.
    let candidate = if name.len() >= 36 {
        name.get(name.len() - 36..)?
    } else {
        return None;
    };
    uuid::Uuid::parse_str(candidate)
        .ok()
        .map(|id| id.to_string())
}
pub async fn locate(config: &Config, id: &str) -> Result<Option<SessionFile>> {
    if uuid::Uuid::parse_str(id).is_err() {
        return Ok(None);
    }
    for project in &config.projects {
        let mut entries = match tokio::fs::read_dir(config.sessions_dir(&project.id)).await {
            Ok(d) => d,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e.into()),
        };
        while let Some(entry) = entries.next_entry().await? {
            if entry.file_type().await?.is_file()
                && entry.path().extension().and_then(|s| s.to_str()) == Some("jsonl")
                && filename_id(&entry.path()).as_deref() == Some(id)
            {
                let updated: chrono::DateTime<chrono::Utc> =
                    entry.metadata().await?.modified()?.into();
                return Ok(Some(SessionFile {
                    id: id.into(),
                    project: project.id.clone(),
                    path: entry.path(),
                    name: entry.file_name().to_string_lossy().into_owned(),
                    updated: updated.to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
                }));
            }
        }
    }
    Ok(None)
}
#[cfg(test)]
pub fn decode_cursor(cursor: &str) -> Result<String> {
    if cursor.len() > 512 {
        return Err("invalid cursor".into());
    }
    Ok(String::from_utf8(URL_SAFE_NO_PAD.decode(cursor)?)?)
}
#[cfg(test)]
pub fn encode_cursor(cursor: &str) -> String {
    URL_SAFE_NO_PAD.encode(cursor)
}
/// Search uses Unicode lowercase, not locale-sensitive matching or full Unicode case folding.
fn normalized_query(query: Option<&str>) -> Result<String> {
    fn valid(text: &str) -> bool {
        text.len() <= 512 && text.chars().count() <= 128
    }
    let raw = query.unwrap_or("");
    if !valid(raw) {
        return Err("invalid session query".into());
    }
    let normalized = raw.trim().to_lowercase();
    if !valid(&normalized) {
        return Err("invalid session query".into());
    }
    Ok(normalized)
}
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct ListingCursor {
    v: u8,
    project: String,
    query: String,
    last: String,
}
fn query_hash(query: &str) -> String {
    use sha2::Digest;
    hex::encode(sha2::Sha256::digest(query.as_bytes()))
}
fn valid_listing_key(key: &str) -> bool {
    let Some((time, id)) = key.split_once('/') else {
        return false;
    };
    chrono::DateTime::parse_from_rfc3339(time).is_ok()
        && uuid::Uuid::parse_str(id).is_ok()
        && key.len() <= 80
}
fn listing_boundary(cursor: &str, project: &str, query: &str) -> Result<String> {
    if cursor.len() > 1024 {
        return Err("invalid session cursor".into());
    }
    let raw = URL_SAFE_NO_PAD
        .decode(cursor)
        .map_err(|_| "invalid session cursor")?;
    if let Ok(decoded) = serde_json::from_slice::<ListingCursor>(&raw) {
        if decoded.v == 1
            && decoded.project == project
            && decoded.query == query_hash(query)
            && valid_listing_key(&decoded.last)
        {
            return Ok(decoded.last);
        }
        return Err("invalid session cursor".into());
    }
    // Old unfiltered P1 listing cursors remain usable, but never with a search query.
    if query.is_empty() {
        let legacy = String::from_utf8(raw).map_err(|_| "invalid session cursor")?;
        if valid_listing_key(&legacy) {
            return Ok(legacy);
        }
    }
    Err("invalid session cursor".into())
}
fn listing_cursor(last: &str, project: &str, query: &str) -> Result<String> {
    let raw = serde_json::to_vec(&ListingCursor {
        v: 1,
        project: project.into(),
        query: query_hash(query),
        last: last.into(),
    })?;
    let encoded = URL_SAFE_NO_PAD.encode(raw);
    if encoded.len() > 1024 {
        return Err("invalid session cursor".into());
    }
    Ok(encoded)
}
pub async fn paged_sessions(
    config: &Config,
    project: &str,
    before: Option<&str>,
    limit: usize,
    active: Option<&ActiveSession>,
    query: Option<&str>,
) -> Result<Value> {
    if config.project(project).is_none() {
        return Err("unknown project".into());
    }
    let active = active.filter(|a| a.project == project && uuid::Uuid::parse_str(&a.id).is_ok());
    let query = normalized_query(query)?;
    let boundary = before
        .map(|cursor| listing_boundary(cursor, project, &query))
        .transpose()?;
    let limit = limit.clamp(1, 100);
    let mut rows: Vec<(String, SessionFile, u64)> = Vec::new();
    let mut active_on_disk = false;
    let mut physical_entries = 0;
    let mut entries = match tokio::fs::read_dir(config.sessions_dir(project)).await {
        Ok(d) => Some(d),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
        Err(e) => return Err(e.into()),
    };
    while let Some(dir) = entries.as_mut() {
        let Some(entry) = dir.next_entry().await? else {
            break;
        };
        physical_entries += 1;
        if physical_entries > MAX_DIRECTORY_ENTRIES {
            return Err("session_index_limit".into());
        }
        if !entry.file_type().await?.is_file()
            || entry.path().extension().and_then(|s| s.to_str()) != Some("jsonl")
        {
            continue;
        }
        let Some(id) = filename_id(&entry.path()) else {
            continue;
        };
        // Track this before pagination/truncation so the synthetic row cannot duplicate it.
        active_on_disk |= active.is_some_and(|a| a.id == id);
        let metadata = entry.metadata().await?;
        let updated: chrono::DateTime<chrono::Utc> = metadata.modified()?.into();
        let updated = updated.to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let key = format!("{updated}/{id}");
        if boundary.as_ref().is_some_and(|b| key >= *b) {
            continue;
        }
        rows.push((
            key,
            SessionFile {
                name: id.clone(),
                id,
                project: project.into(),
                path: entry.path(),
                updated,
            },
            metadata.len(),
        ));
        rows.sort_by(|a, b| b.0.cmp(&a.0));
        rows.truncate(MAX_LIST_CANDIDATES + 1);
    }
    if let Some(active) = active.filter(|_| !active_on_disk) {
        let key = format!("{}/{}", active.updated, active.id);
        if boundary.as_ref().is_none_or(|b| key < *b) {
            rows.push((
                key,
                SessionFile {
                    id: active.id.clone(),
                    project: project.into(),
                    // Never derive a filesystem selector from synthetic metadata.
                    path: PathBuf::new(),
                    name: "New session".into(),
                    updated: active.updated.clone(),
                },
                0,
            ));
            rows.sort_by(|a, b| b.0.cmp(&a.0));
            rows.truncate(MAX_LIST_CANDIDATES + 1);
        }
    }
    let candidate_count = rows.len();
    let mut items = Vec::with_capacity(limit.min(MAX_LIST_CANDIDATES));
    let mut remaining = MAX_LIST_IO;
    let mut scanned = 0;
    let mut last_scanned = None;
    let mut partial_reasons = std::collections::BTreeSet::new();
    for (index, (key, mut session, size)) in rows.into_iter().take(MAX_LIST_CANDIDATES).enumerate()
    {
        // Never advance over a candidate that cannot receive its complete per-file budget.
        if !session.path.as_os_str().is_empty()
            && remaining < size.min(MAX_SESSION_NAME_SCAN as u64)
        {
            break;
        }
        let mut name_partial = false;
        if !session.path.as_os_str().is_empty() {
            let read = session_name_budget(&session.path, &session.id, remaining).await;
            remaining -= read.bytes;
            name_partial = !read.reasons.is_empty();
            partial_reasons.extend(read.reasons);
            session.name = read.name;
        }
        scanned = index + 1;
        last_scanned = Some(key);
        // Resolve and match BEFORE truncating results. Empty pages still advance lastScanned.
        if query.is_empty()
            || session.name.to_lowercase().contains(&query)
            || session.id.to_lowercase().contains(&query)
        {
            items.push(json!({"id":session.id,"name":session.name,"projectId":session.project,"updatedAt":session.updated,"active":active.is_some_and(|a| a.id == session.id),"namePartial":name_partial}));
            if items.len() == limit {
                break;
            }
        }
    }
    let cursor = if scanned < candidate_count {
        last_scanned
            .as_deref()
            .map(|key| listing_cursor(key, project, &query))
            .transpose()?
    } else {
        None
    };
    Ok(
        json!({"sessions":items,"nextCursor":cursor,"partial":!partial_reasons.is_empty(),"partialReasons":partial_reasons}),
    )
}
// History has its own cursor/index contract; listing cursors remain unchanged.
pub use crate::history::{history, HistoryError, HistoryRequest};

#[cfg(test)]
mod tests {
    use super::*;

    fn config(root: &Path) -> Config {
        serde_json::from_value(json!({
            "stateDir": root,
            "tokenFile": root.join("token"),
            "adminTokenFile": root.join("admin"),
            "projects": [
                {"id":"a", "name":"A", "path":root},
                {"id":"b", "name":"B", "path":root}
            ]
        }))
        .unwrap()
    }

    fn active(project: &str) -> ActiveSession {
        ActiveSession {
            id: "00000000-0000-4000-8000-000000000001".into(),
            project: project.into(),
            updated: "2099-01-01T00:00:00.000Z".into(),
        }
    }

    #[tokio::test]
    async fn active_without_file_is_listed_only_in_its_project() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        let active = active("a");
        let own = paged_sessions(&config, "a", None, 50, Some(&active), None)
            .await
            .unwrap();
        assert_eq!(own["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(own["sessions"][0]["id"], active.id);
        assert_eq!(own["sessions"][0]["active"], true);
        assert_eq!(own["sessions"][0]["name"], "New session");
        assert_eq!(own["sessions"][0]["updatedAt"], active.updated);
        let matching = paged_sessions(&config, "a", None, 50, Some(&active), Some("NEW SESSION"))
            .await
            .unwrap();
        assert_eq!(matching["sessions"][0]["id"], active.id);
        let missing = paged_sessions(
            &config,
            "a",
            None,
            50,
            Some(&active),
            Some("does not match"),
        )
        .await
        .unwrap();
        assert!(missing["sessions"].as_array().unwrap().is_empty());
        let other = paged_sessions(&config, "b", None, 50, Some(&active), None)
            .await
            .unwrap();
        assert!(other["sessions"].as_array().unwrap().is_empty());
        let exited = paged_sessions(&config, "a", None, 50, None, None)
            .await
            .unwrap();
        assert!(exited["sessions"].as_array().unwrap().is_empty());
        assert!(!config.sessions_dir("a").exists());
    }

    #[tokio::test]
    async fn persisted_active_is_not_duplicated_or_marked_in_another_project() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        let active = active("a");
        for project in ["a", "b"] {
            tokio::fs::create_dir_all(config.sessions_dir(project))
                .await
                .unwrap();
            tokio::fs::write(
                config
                    .sessions_dir(project)
                    .join(format!("{}.jsonl", active.id)),
                b"",
            )
            .await
            .unwrap();
        }
        let own = paged_sessions(&config, "a", None, 50, Some(&active), None)
            .await
            .unwrap();
        assert_eq!(own["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(own["sessions"][0]["active"], true);
        let other = paged_sessions(&config, "b", None, 50, Some(&active), None)
            .await
            .unwrap();
        assert_eq!(other["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(other["sessions"][0]["active"], false);
    }

    #[tokio::test]
    async fn synthetic_active_obeys_cursor_and_page_limit() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        let active = active("a");
        tokio::fs::create_dir_all(config.sessions_dir("a"))
            .await
            .unwrap();
        let id = "00000000-0000-4000-8000-000000000002";
        tokio::fs::write(config.sessions_dir("a").join(format!("{id}.jsonl")), b"")
            .await
            .unwrap();
        let first = paged_sessions(&config, "a", None, 1, Some(&active), None)
            .await
            .unwrap();
        assert_eq!(first["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(first["sessions"][0]["id"], active.id);
        let second = paged_sessions(
            &config,
            "a",
            first["nextCursor"].as_str(),
            1,
            Some(&active),
            None,
        )
        .await
        .unwrap();
        assert_eq!(second["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(second["sessions"][0]["id"], id);
        assert_eq!(second["nextCursor"], Value::Null);
    }

    #[tokio::test]
    async fn names_prefer_metadata_then_user_text_and_are_bounded() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("session.jsonl");
        let user = json!({"type":"message", "message":{"role":"user", "content":[
            {"type":"image", "data":"do not expose"},
            {"type":"text", "text":"  First\n user\ttext  "}
        ]}})
        .to_string();
        tokio::fs::write(&path, format!("not json\n{user}\n"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, "fallback").await, "First user text");
        let metadata = json!({"type":"session_info", "name":"名".repeat(200)}).to_string();
        tokio::fs::write(&path, format!("{user}\n{metadata}\n"))
            .await
            .unwrap();
        assert_eq!(
            session_name(&path, "fallback").await.chars().count(),
            MAX_SESSION_NAME
        );
        let clear = json!({"type":"session_info", "name":"  "}).to_string();
        tokio::fs::write(&path, format!("{user}\n{metadata}\n{clear}\n"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, "fallback").await, "First user text");
        // An incomplete final line cannot override complete metadata.
        tokio::fs::write(&path, format!("{user}\n{metadata}"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, "fallback").await, "First user text");
        assert_eq!(bounded_name("a\u{1b}\nb"), Some("a b".into()));
        assert!(filename_id(Path::new(&format!("a{}.jsonl", "界".repeat(12)))).is_none());
    }

    #[tokio::test]
    async fn name_scan_drains_oversized_lines_and_stops_at_budget() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("session.jsonl");
        let metadata = json!({"type":"session_info", "name":"Safe title"}).to_string();
        let oversized = "x".repeat(MAX_FRAME + 1);
        tokio::fs::write(&path, format!("{oversized}\n{metadata}\n"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, "fallback").await, "Safe title");
        let beyond_budget = "x".repeat(4096);
        tokio::fs::write(&path, format!("{beyond_budget}\n{metadata}\n"))
            .await
            .unwrap();
        let partial = session_name_budget(&path, "fallback", 4096).await;
        assert_eq!(partial.name, "fallback");
        assert_eq!(partial.bytes, 4096);
        assert!(partial.reasons.contains("nameScanLimit"));
    }

    #[test]
    fn listing_query_and_cursor_limits_are_independent_of_history() {
        assert_eq!(
            normalized_query(Some("  ÉCOLE 東京  ")).unwrap(),
            "école 東京"
        );
        assert!(normalized_query(Some(&"x".repeat(129))).is_err());
        assert!(normalized_query(Some(&"İ".repeat(128))).is_err()); // lowercasing expands scalar count
        assert!(normalized_query(Some(&"界".repeat(128))).is_ok());
        let key = "2026-01-01T00:00:00.000Z/00000000-0000-4000-8000-000000000001";
        let cursor = listing_cursor(key, "a", "école").unwrap();
        assert!(cursor.len() <= 1024);
        assert_eq!(listing_boundary(&cursor, "a", "école").unwrap(), key);
        assert!(listing_boundary(&cursor, "b", "école").is_err());
        assert!(listing_boundary(&cursor, "a", "different").is_err());
        assert!(listing_boundary(&"x".repeat(1025), "a", "").is_err());
        let legacy = encode_cursor(key);
        assert_eq!(decode_cursor(&legacy).unwrap(), key);
        assert!(decode_cursor(&"x".repeat(513)).is_err());
        assert_eq!(listing_boundary(&legacy, "a", "").unwrap(), key);
        assert!(listing_boundary(&legacy, "a", "search").is_err());
    }

    async fn fixture_session(config: &Config, index: usize, name: &str) -> String {
        let id = format!("00000000-0000-4000-8000-{index:012x}");
        let path = config.sessions_dir("a").join(format!("{id}.jsonl"));
        tokio::fs::write(
            path,
            format!("{}\n", json!({"type":"session_info","name":name})),
        )
        .await
        .unwrap();
        id
    }
    #[tokio::test]
    async fn session_search_matches_before_limit_and_empty_pages_advance() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        tokio::fs::create_dir_all(config.sessions_dir("a"))
            .await
            .unwrap();
        for i in 1..=70 {
            fixture_session(&config, i, "Other").await;
        }
        // Use the actual listing order rather than relying on filesystem timestamp resolution.
        let first = paged_sessions(&config, "a", None, 100, None, None)
            .await
            .unwrap();
        assert_eq!(
            first["sessions"].as_array().unwrap().len(),
            MAX_LIST_CANDIDATES
        );
        assert!(first["nextCursor"].is_string());
        let cursor = first["nextCursor"].as_str().unwrap();
        let last = paged_sessions(&config, "a", Some(cursor), 100, None, None)
            .await
            .unwrap();
        assert_eq!(last["sessions"].as_array().unwrap().len(), 6);
        let empty = paged_sessions(&config, "a", None, 1, None, Some("absent"))
            .await
            .unwrap();
        assert!(empty["sessions"].as_array().unwrap().is_empty());
        assert!(empty["nextCursor"].is_string());
        let tail = paged_sessions(
            &config,
            "a",
            empty["nextCursor"].as_str(),
            1,
            None,
            Some("ABSENT"),
        )
        .await
        .unwrap();
        assert!(tail["sessions"].as_array().unwrap().is_empty());
        assert!(tail["nextCursor"].is_null());
        assert!(paged_sessions(
            &config,
            "a",
            empty["nextCursor"].as_str(),
            1,
            None,
            Some("different")
        )
        .await
        .is_err());
        let match_id = last["sessions"][0]["id"].as_str().unwrap();
        let by_id = paged_sessions(&config, "a", None, 1, None, Some(match_id))
            .await
            .unwrap();
        let by_id = if by_id["sessions"].as_array().unwrap().is_empty() {
            paged_sessions(
                &config,
                "a",
                by_id["nextCursor"].as_str(),
                1,
                None,
                Some(match_id),
            )
            .await
            .unwrap()
        } else {
            by_id
        };
        assert_eq!(by_id["sessions"][0]["id"], match_id);
    }
    #[tokio::test]
    async fn session_search_reads_late_rename_clear_and_marks_partial_nonmatches() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        tokio::fs::create_dir_all(config.sessions_dir("a"))
            .await
            .unwrap();
        let id = "00000000-0000-4000-8000-000000000001";
        let path = config.sessions_dir("a").join(format!("{id}.jsonl"));
        let user = json!({"type":"message","message":{"role":"user","content":"First user"}});
        let filler = "{\"type\":\"fixture\"}\n".repeat(250000);
        assert!(filler.len() > 4 * 1024 * 1024);
        let rename = json!({"type":"session_info","name":"ÉCOLE 東京"});
        tokio::fs::write(&path, format!("{user}\n{filler}{rename}\n"))
            .await
            .unwrap();
        let found = paged_sessions(&config, "a", None, 1, None, Some("école 東京"))
            .await
            .unwrap();
        assert_eq!(found["sessions"][0]["name"], "ÉCOLE 東京");
        assert_eq!(found["sessions"][0]["namePartial"], false);
        assert_eq!(found["partial"], false);
        let clear = json!({"type":"session_info","name":""});
        tokio::fs::write(&path, format!("{user}\n{filler}{rename}\n{clear}\n"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, id).await, "First user");
        let renamed = paged_sessions(&config, "a", None, 1, None, Some("école"))
            .await
            .unwrap();
        assert!(renamed["sessions"].as_array().unwrap().is_empty());
        // A bounded prefix may hide a later matching rename: report partial even with zero matches.
        let file = tokio::fs::OpenOptions::new()
            .write(true)
            .open(&path)
            .await
            .unwrap();
        file.set_len(MAX_SESSION_NAME_SCAN as u64 + 1)
            .await
            .unwrap();
        drop(file);
        let partial = paged_sessions(&config, "a", None, 1, None, Some("absent"))
            .await
            .unwrap();
        assert!(partial["sessions"].as_array().unwrap().is_empty());
        assert_eq!(partial["partial"], true);
        assert!(partial["partialReasons"]
            .as_array()
            .unwrap()
            .contains(&json!("nameScanLimit")));
    }
    #[tokio::test]
    async fn listing_directory_budget_counts_non_session_entries() {
        let dir = tempfile::tempdir().unwrap();
        let config = config(dir.path());
        tokio::fs::create_dir_all(config.sessions_dir("a"))
            .await
            .unwrap();
        for i in 0..MAX_DIRECTORY_ENTRIES {
            tokio::fs::write(config.sessions_dir("a").join(format!("junk-{i}")), b"")
                .await
                .unwrap();
        }
        let at_limit = paged_sessions(&config, "a", None, 1, None, None)
            .await
            .unwrap();
        assert!(at_limit["sessions"].as_array().unwrap().is_empty());
        tokio::fs::write(config.sessions_dir("a").join("overflow"), b"")
            .await
            .unwrap();
        let error = paged_sessions(&config, "a", None, 1, None, None)
            .await
            .unwrap_err();
        assert_eq!(error.to_string(), "session_index_limit");
    }
    #[tokio::test]
    async fn oversized_lines_are_drained_without_losing_next_frame() {
        let mut input = BufReader::new(&b"01234567890\n{\"a\":1}\n"[..]);
        assert!(matches!(
            frame(&mut input, 10).await.unwrap(),
            Frame::Oversized
        ));
        assert!(matches!(
            frame(&mut input, 10).await.unwrap(),
            Frame::Data(_)
        ));
        assert!(matches!(frame(&mut input, 10).await.unwrap(), Frame::Eof));
    }
}
