use crate::config::{Config, Result, MAX_FRAME};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use std::{
    collections::VecDeque,
    path::{Path, PathBuf},
};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncSeekExt, BufReader};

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
fn filename_id(path: &Path) -> Option<String> {
    let name = path.file_stem()?.to_str()?;
    // Pi's normal session filename contains an ISO timestamp followed by a UUID.
    let candidate = if name.len() >= 36 {
        &name[name.len() - 36..]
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
    active: Option<&str>,
) -> Result<Value> {
    let boundary = before.map(decode_cursor).transpose()?;
    let mut rows: Vec<(String, SessionFile)> = Vec::new();
    let mut entries = match tokio::fs::read_dir(config.sessions_dir(project)).await {
        Ok(d) => d,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Ok(json!({"sessions":[],"nextCursor":null}))
        }
        Err(e) => return Err(e.into()),
    };
    while let Some(entry) = entries.next_entry().await? {
        if !entry.file_type().await?.is_file()
            || entry.path().extension().and_then(|s| s.to_str()) != Some("jsonl")
        {
            continue;
        }
        let Some(id) = filename_id(&entry.path()) else {
            continue;
        };
        let updated: chrono::DateTime<chrono::Utc> = entry.metadata().await?.modified()?.into();
        let updated = updated.to_rfc3339_opts(chrono::SecondsFormat::Millis, true);
        let key = format!("{updated}/{id}");
        if boundary.as_ref().is_some_and(|b| key >= *b) {
            continue;
        }
        rows.push((
            key,
            SessionFile {
                id,
                project: project.into(),
                path: entry.path(),
                name: entry.file_name().to_string_lossy().into_owned(),
                updated,
            },
        ));
        rows.sort_by(|a, b| b.0.cmp(&a.0));
        rows.truncate(limit + 1);
    }
    let more = rows.len() > limit;
    rows.truncate(limit);
    let cursor = if more {
        rows.last().map(|r| encode_cursor(&r.0))
    } else {
        None
    };
    let items: Vec<Value> = rows.into_iter().map(|(_, s)| json!({"id":s.id,"name":s.name,"projectId":s.project,"updatedAt":s.updated,"active":active == Some(s.id.as_str())})).collect();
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
