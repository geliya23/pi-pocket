use crate::config::{Config, Result, MAX_FRAME};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use std::{
    collections::VecDeque,
    path::{Path, PathBuf},
};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncSeekExt, BufReader};

const MAX_SESSION_NAME: usize = 120;
const MAX_SESSION_NAME_SCAN: usize = 4 * 1024 * 1024;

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

async fn session_name(path: &Path, fallback: &str) -> String {
    let Ok(file) = tokio::fs::File::open(path).await else {
        return fallback.to_owned();
    };
    // Bound total I/O as well as each allocation, including oversized lines.
    let mut reader = BufReader::with_capacity(16 * 1024, file.take(MAX_SESSION_NAME_SCAN as u64));
    let mut metadata_name = None;
    let mut first_user = None;
    loop {
        match frame(&mut reader, MAX_FRAME).await {
            Ok(Frame::Data(raw)) => {
                // Ignore a partial trailing write or prefix truncated by the scan budget.
                if !raw.ends_with(b"\n") {
                    continue;
                }
                let Ok(value) = serde_json::from_slice::<Value>(&raw) else {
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
            Ok(Frame::Oversized) => continue,
            Ok(Frame::Eof) | Err(_) => break,
        }
    }
    metadata_name
        .or(first_user)
        .unwrap_or_else(|| fallback.to_owned())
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
pub fn decode_cursor(cursor: &str) -> Result<String> {
    if cursor.len() > 512 {
        return Err("invalid cursor".into());
    }
    Ok(String::from_utf8(URL_SAFE_NO_PAD.decode(cursor)?)?)
}
pub fn encode_cursor(cursor: &str) -> String {
    URL_SAFE_NO_PAD.encode(cursor)
}
pub async fn paged_sessions(
    config: &Config,
    project: &str,
    before: Option<&str>,
    limit: usize,
    active: Option<&ActiveSession>,
) -> Result<Value> {
    if config.project(project).is_none() {
        return Err("unknown project".into());
    }
    let active = active.filter(|a| a.project == project && uuid::Uuid::parse_str(&a.id).is_ok());
    let boundary = before.map(decode_cursor).transpose()?;
    let limit = limit.clamp(1, 100);
    let mut rows: Vec<(String, SessionFile)> = Vec::new();
    let mut active_on_disk = false;
    let mut entries = match tokio::fs::read_dir(config.sessions_dir(project)).await {
        Ok(d) => Some(d),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => None,
        Err(e) => return Err(e.into()),
    };
    while let Some(dir) = entries.as_mut() {
        let Some(entry) = dir.next_entry().await? else {
            break;
        };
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
        let updated: chrono::DateTime<chrono::Utc> = entry.metadata().await?.modified()?.into();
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
        ));
        rows.sort_by(|a, b| b.0.cmp(&a.0));
        rows.truncate(limit + 1);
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
            ));
            rows.sort_by(|a, b| b.0.cmp(&a.0));
        }
    }
    let more = rows.len() > limit;
    rows.truncate(limit);
    let cursor = if more {
        rows.last().map(|r| encode_cursor(&r.0))
    } else {
        None
    };
    let mut items = Vec::with_capacity(rows.len());
    for (_, mut session) in rows {
        if !session.path.as_os_str().is_empty() {
            session.name = session_name(&session.path, &session.id).await;
        }
        items.push(json!({"id":session.id,"name":session.name,"projectId":session.project,"updatedAt":session.updated,"active":active.is_some_and(|a| a.id == session.id)}));
    }
    Ok(json!({"sessions":items,"nextCursor":cursor}))
}
pub async fn history(path: &Path, before: Option<&str>, limit: usize, seq: u64) -> Result<Value> {
    let file = tokio::fs::File::open(path).await?;
    let size = file.metadata().await?.len();
    let until = match before {
        Some(s) => decode_cursor(s)?.parse::<u64>()?.min(size),
        None => size,
    };
    let mut reader = BufReader::with_capacity(16 * 1024, file);
    reader.seek(std::io::SeekFrom::Start(0)).await?;
    let mut offset = 0u64;
    let mut retained = VecDeque::<(u64, usize, Value)>::new();
    let mut bytes = 0;
    let mut prior = false;
    loop {
        if offset >= until {
            break;
        }
        let start = offset;
        let item = frame(&mut reader, MAX_FRAME).await?;
        offset = reader.stream_position().await?;
        if offset > until {
            break;
        }
        match item {
            Frame::Eof => break,
            Frame::Oversized => {
                prior = true;
                continue;
            }
            Frame::Data(raw) => {
                if let Ok(value) = serde_json::from_slice::<Value>(&raw) {
                    if value.get("type").and_then(Value::as_str) != Some("message") {
                        continue;
                    }
                    bytes += raw.len();
                    retained.push_back((start, raw.len(), value));
                    while retained.len() > limit || bytes > 4 * 1024 * 1024 {
                        if let Some((_, n, _)) = retained.pop_front() {
                            bytes -= n;
                            prior = true;
                        }
                    }
                }
            }
        }
    }
    let cursor = if prior {
        retained.front().map(|v| encode_cursor(&v.0.to_string()))
    } else {
        None
    };
    Ok(
        json!({"items":retained.into_iter().map(|(_,_,v)|v).collect::<Vec<_>>(),"nextCursor":cursor,"seq":seq}),
    )
}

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
        let own = paged_sessions(&config, "a", None, 50, Some(&active))
            .await
            .unwrap();
        assert_eq!(own["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(own["sessions"][0]["id"], active.id);
        assert_eq!(own["sessions"][0]["active"], true);
        assert_eq!(own["sessions"][0]["name"], "New session");
        assert_eq!(own["sessions"][0]["updatedAt"], active.updated);
        let other = paged_sessions(&config, "b", None, 50, Some(&active))
            .await
            .unwrap();
        assert!(other["sessions"].as_array().unwrap().is_empty());
        let exited = paged_sessions(&config, "a", None, 50, None).await.unwrap();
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
        let own = paged_sessions(&config, "a", None, 50, Some(&active))
            .await
            .unwrap();
        assert_eq!(own["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(own["sessions"][0]["active"], true);
        let other = paged_sessions(&config, "b", None, 50, Some(&active))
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
        let first = paged_sessions(&config, "a", None, 1, Some(&active))
            .await
            .unwrap();
        assert_eq!(first["sessions"].as_array().unwrap().len(), 1);
        assert_eq!(first["sessions"][0]["id"], active.id);
        let second = paged_sessions(&config, "a", first["nextCursor"].as_str(), 1, Some(&active))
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
        let beyond_budget = "x".repeat(MAX_SESSION_NAME_SCAN);
        tokio::fs::write(&path, format!("{beyond_budget}\n{metadata}\n"))
            .await
            .unwrap();
        assert_eq!(session_name(&path, "fallback").await, "fallback");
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
    #[tokio::test]
    async fn history_pages_are_bounded_and_non_overlapping() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("test.jsonl");
        let content = (0..100)
            .map(|i| format!("{{\"type\":\"message\",\"id\":\"{i}\"}}\n"))
            .collect::<String>();
        tokio::fs::write(&path, content).await.unwrap();
        let first = history(&path, None, 7, 42).await.unwrap();
        assert_eq!(first["items"].as_array().unwrap().len(), 7);
        assert_eq!(first["items"][0]["id"], "93");
        let second = history(&path, first["nextCursor"].as_str(), 7, 42)
            .await
            .unwrap();
        assert_eq!(second["items"][6]["id"], "92");
    }
}
