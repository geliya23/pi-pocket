//! Bounded raw-message history for one immutable Pi branch, not model context.
use crate::{
    media::{MediaStore, MAX_NATIVE_FRAME},
    rpc::{Active, Manager},
    storage::{frame, Frame},
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::{HashMap, HashSet},
    path::Path,
    sync::{atomic::Ordering, Arc},
    time::{Duration, SystemTime},
};
use tokio::io::{AsyncReadExt, AsyncSeekExt, BufReader};

const MAX_SCAN: u64 = 64 * 1024 * 1024;
const MAX_NODES: usize = 100_000;
const MAX_ID: usize = 256;
const MAX_CURSOR: usize = 8192;
const PAGE_BYTES: usize = 1024 * 1024;
// Leave room for the envelope, branch identity and the bounded cursor.
const ITEM_BYTES: usize = PAGE_BYTES - 16 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HistoryError {
    InvalidCursor,
    Changed,
    Unavailable,
    InvalidHistory,
    Limit,
}
type Result<T> = std::result::Result<T, HistoryError>;

pub struct HistoryRequest<'a> {
    pub path: &'a Path,
    pub project: &'a str,
    pub session: &'a str,
    pub before: Option<&'a str>,
    pub branch_id: Option<&'a str>,
    pub limit: usize,
    pub seq: u64,
    pub manager: &'a Manager,
    pub active: Option<Arc<Active>>,
    pub media: &'a MediaStore,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Stamp {
    len: u64,
    modified: SystemTime,
    #[cfg(unix)]
    identity: (u64, u64, i64, i64),
}
impl Stamp {
    fn from(metadata: &std::fs::Metadata) -> Result<Self> {
        #[cfg(unix)]
        use std::os::unix::fs::MetadataExt;
        Ok(Self {
            len: metadata.len(),
            modified: metadata.modified().map_err(|_| HistoryError::Unavailable)?,
            #[cfg(unix)]
            identity: (
                metadata.dev(),
                metadata.ino(),
                metadata.ctime(),
                metadata.ctime_nsec(),
            ),
        })
    }
}

#[derive(Default, Debug)]
enum Parent {
    #[default]
    Missing,
    Root,
    Id(String),
}
impl<'de> Deserialize<'de> for Parent {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        Ok(match Option::<String>::deserialize(deserializer)? {
            Some(id) => Self::Id(id),
            None => Self::Root,
        })
    }
}
fn present<'de, D, T>(deserializer: D) -> std::result::Result<Option<T>, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de>,
{
    // Missing is legacy-compatible; explicit null/wrong types are not a format marker.
    T::deserialize(deserializer).map(Some)
}
// Unselected payloads are ignored by serde, never retained as full Values.
#[derive(Deserialize)]
struct Envelope {
    #[serde(rename = "type")]
    kind: String,
    #[serde(default, deserialize_with = "present")]
    id: Option<String>,
    #[serde(rename = "parentId", default)]
    parent: Parent,
    #[serde(default, deserialize_with = "present")]
    version: Option<u32>,
}
#[derive(Debug)]
struct Node {
    parent: Option<String>,
    kind: String,
    offset: u64,
    len: usize,
}
struct Snapshot {
    file: Option<tokio::fs::File>,
    stamp: Option<Stamp>,
    upper: u64,
    digest: String,
    format: u32,
    native_id: Option<String>,
    last: Option<String>,
    nodes: HashMap<String, Node>,
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= MAX_ID && !id.chars().any(char::is_control)
}
impl Snapshot {
    async fn read(path: &Path) -> Result<Self> {
        let file = match tokio::fs::File::open(path).await {
            Ok(file) => file,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                return Ok(Self {
                    file: None,
                    stamp: None,
                    upper: 0,
                    digest: hex::encode(Sha256::digest([])),
                    format: 0,
                    native_id: None,
                    last: None,
                    nodes: HashMap::new(),
                });
            }
            Err(_) => return Err(HistoryError::Unavailable),
        };
        let metadata = file
            .metadata()
            .await
            .map_err(|_| HistoryError::Unavailable)?;
        if !metadata.is_file() {
            return Err(HistoryError::InvalidHistory);
        }
        let stamp = Stamp::from(&metadata)?;
        if stamp.len > MAX_SCAN {
            return Err(HistoryError::Limit);
        }
        // Take bounds draining of oversized/unterminated records as well as allocation.
        let mut reader = BufReader::with_capacity(16 * 1024, file.take(stamp.len));
        let mut nodes = HashMap::<String, Node>::new();
        let mut offset = 0u64;
        let mut upper = 0u64;
        let mut hash = Sha256::new();
        let mut native_id = None;
        let mut format = 0;
        let mut last = None;
        loop {
            let raw = match frame(&mut reader, MAX_NATIVE_FRAME).await {
                Ok(Frame::Eof) => break,
                Ok(Frame::Oversized) => return Err(HistoryError::Limit),
                Ok(Frame::Data(raw)) => raw,
                Err(_) => return Err(HistoryError::Unavailable),
            };
            // Even valid JSON without LF may be an unfinished native write.
            if !raw.ends_with(b"\n") {
                break;
            }
            let start = offset;
            offset += raw.len() as u64;
            upper = offset;
            hash.update(&raw);
            let entry: Envelope =
                serde_json::from_slice(&raw).map_err(|_| HistoryError::InvalidHistory)?;
            if entry.kind == "session" {
                if start != 0 || native_id.is_some() || !matches!(entry.parent, Parent::Missing) {
                    return Err(HistoryError::InvalidHistory);
                }
                let id = entry
                    .id
                    .filter(|id| valid_id(id))
                    .ok_or(HistoryError::InvalidHistory)?;
                format = entry.version.unwrap_or(1);
                if !(1..=3).contains(&format) {
                    return Err(HistoryError::InvalidHistory);
                }
                native_id = Some(id);
                continue;
            }
            if native_id.is_none() || nodes.len() >= MAX_NODES {
                return Err(if native_id.is_none() {
                    HistoryError::InvalidHistory
                } else {
                    HistoryError::Limit
                });
            }
            if entry.kind.is_empty() || entry.kind.len() > 128 || entry.version.is_some() {
                return Err(HistoryError::InvalidHistory);
            }
            let (id, parent) = if format == 1 {
                // Legacy linear files must not masquerade as partially formed trees.
                if entry.id.is_some() || !matches!(entry.parent, Parent::Missing) {
                    return Err(HistoryError::InvalidHistory);
                }
                (format!("legacy-{start}"), last.clone())
            } else {
                let id = entry
                    .id
                    .filter(|id| valid_id(id))
                    .ok_or(HistoryError::InvalidHistory)?;
                let parent = match entry.parent {
                    Parent::Root => None,
                    Parent::Id(parent) if valid_id(&parent) => Some(parent),
                    _ => return Err(HistoryError::InvalidHistory),
                };
                (id, parent)
            };
            if nodes.contains_key(&id) {
                return Err(HistoryError::InvalidHistory);
            }
            // Native parents must precede children. This rejects missing parents,
            // self/multi-node cycles and future references without recursive walks.
            if parent
                .as_ref()
                .is_some_and(|parent| !nodes.contains_key(parent))
            {
                return Err(HistoryError::InvalidHistory);
            }
            nodes.insert(
                id.clone(),
                Node {
                    parent,
                    kind: entry.kind,
                    offset: start,
                    len: raw.len(),
                },
            );
            last = Some(id);
        }
        let file = reader.into_inner().into_inner();
        let mut snapshot = Self {
            file: Some(file),
            stamp: Some(stamp),
            upper,
            digest: hex::encode(hash.finalize()),
            format,
            native_id,
            last,
            nodes,
        };
        if snapshot.stamp.as_ref().is_some_and(|stamp| stamp.len > 0)
            && snapshot.native_id.is_none()
        {
            return Err(HistoryError::InvalidHistory);
        }
        snapshot.verify(path).await?;
        Ok(snapshot)
    }

    async fn verify(&mut self, path: &Path) -> Result<()> {
        let current = match tokio::fs::metadata(path).await {
            Ok(metadata) => Some(Stamp::from(&metadata)?),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(_) => return Err(HistoryError::Unavailable),
        };
        if current != self.stamp {
            return Err(HistoryError::Changed);
        }
        let Some(file) = self.file.as_mut() else {
            return Ok(());
        };
        if Some(Stamp::from(
            &file
                .metadata()
                .await
                .map_err(|_| HistoryError::Unavailable)?,
        )?) != self.stamp
        {
            return Err(HistoryError::Changed);
        }
        file.seek(std::io::SeekFrom::Start(0))
            .await
            .map_err(|_| HistoryError::Unavailable)?;
        let mut remaining = self.upper;
        let mut hash = Sha256::new();
        let mut buffer = [0u8; 16 * 1024];
        while remaining > 0 {
            let take = remaining.min(buffer.len() as u64) as usize;
            file.read_exact(&mut buffer[..take])
                .await
                .map_err(|_| HistoryError::Changed)?;
            hash.update(&buffer[..take]);
            remaining -= take as u64;
        }
        if hex::encode(hash.finalize()) != self.digest
            || Some(Stamp::from(
                &file
                    .metadata()
                    .await
                    .map_err(|_| HistoryError::Unavailable)?,
            )?) != self.stamp
            || Some(Stamp::from(
                &tokio::fs::metadata(path)
                    .await
                    .map_err(|_| HistoryError::Changed)?,
            )?) != self.stamp
        {
            return Err(HistoryError::Changed);
        }
        Ok(())
    }

    fn path(&self, leaf: Option<&str>) -> Result<Vec<String>> {
        let mut path = Vec::new();
        let mut seen = HashSet::new();
        let mut next = leaf;
        while let Some(id) = next {
            if path.len() >= MAX_NODES || !seen.insert(id) {
                return Err(HistoryError::InvalidHistory);
            }
            let node = self.nodes.get(id).ok_or(HistoryError::InvalidHistory)?;
            path.push(id.to_owned());
            next = node.parent.as_deref();
        }
        Ok(path)
    }

    async fn message(&mut self, id: &str) -> Result<Value> {
        let node = self.nodes.get(id).ok_or(HistoryError::InvalidHistory)?;
        let file = self.file.as_mut().ok_or(HistoryError::Changed)?;
        file.seek(std::io::SeekFrom::Start(node.offset))
            .await
            .map_err(|_| HistoryError::Unavailable)?;
        let mut raw = vec![0; node.len];
        file.read_exact(&mut raw)
            .await
            .map_err(|_| HistoryError::Changed)?;
        let mut value: Value = serde_json::from_slice(&raw).map_err(|_| HistoryError::Changed)?;
        if value["type"] != "message" || !value["message"].is_object() {
            return Err(HistoryError::InvalidHistory);
        }
        if self.format == 1 {
            value["id"] = json!(id);
            value["parentId"] = json!(node.parent);
        } else if value["id"] != id {
            return Err(HistoryError::Changed);
        }
        if self.format <= 2 && value["message"]["role"] == "hookMessage" {
            value["message"]["role"] = json!("custom");
        }
        Ok(value)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Cursor {
    version: u32,
    session: String,
    project: String,
    format: u32,
    upper: u64,
    digest: String,
    leaf: Option<String>,
    next: String,
    generation: Option<String>,
    branch: String,
}
impl Cursor {
    fn decode(raw: &str) -> Result<Self> {
        if raw.len() > MAX_CURSOR {
            return Err(HistoryError::InvalidCursor);
        }
        let bytes = URL_SAFE_NO_PAD
            .decode(raw)
            .map_err(|_| HistoryError::InvalidCursor)?;
        let cursor: Self =
            serde_json::from_slice(&bytes).map_err(|_| HistoryError::InvalidCursor)?;
        if cursor.version != 1
            || !(1..=3).contains(&cursor.format)
            || !valid_id(&cursor.next)
            || !valid_id(&cursor.session)
            || !valid_id(&cursor.project)
            || cursor.leaf.as_ref().is_some_and(|id| !valid_id(id))
            || cursor.generation.as_ref().is_some_and(|id| !valid_id(id))
            || cursor.upper > MAX_SCAN
            || cursor.digest.len() != 64
            || cursor.branch.len() != 64
            || !cursor.digest.bytes().all(|b| b.is_ascii_hexdigit())
            || !cursor.branch.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err(HistoryError::InvalidCursor);
        }
        Ok(cursor)
    }
    fn encode(&self) -> Result<String> {
        let encoded = URL_SAFE_NO_PAD
            .encode(serde_json::to_vec(self).map_err(|_| HistoryError::InvalidCursor)?);
        if encoded.len() > MAX_CURSOR {
            return Err(HistoryError::InvalidCursor);
        }
        Ok(encoded)
    }
}

fn branch_identity(
    request: &HistoryRequest<'_>,
    snapshot: &Snapshot,
    leaf: Option<&str>,
    empty: bool,
) -> String {
    let binding = json!({"v":1,"session":request.session,"project":request.project,
        "format":snapshot.format,"upper":snapshot.upper,"digest":snapshot.digest,
        "stamp":snapshot.stamp.as_ref().map(|stamp| format!("{stamp:?}")),
        "leaf":leaf,"emptyMessages":empty,
        "generation":request.active.as_ref().map(|active| &active.history_generation)});
    hex::encode(Sha256::digest(binding.to_string().as_bytes()))
}

async fn generation_current(request: &HistoryRequest<'_>) -> Result<()> {
    let current = request.manager.active.lock().await;
    match (
        &request.active,
        current
            .as_ref()
            .filter(|active| active.id == request.session && !active.exited.load(Ordering::SeqCst)),
    ) {
        (Some(expected), Some(actual))
            if Arc::ptr_eq(expected, actual) && actual.startup_ready.load(Ordering::SeqCst) =>
        {
            Ok(())
        }
        (None, None) => Ok(()),
        _ => Err(HistoryError::Changed),
    }
}

async fn live_leaf(request: &HistoryRequest<'_>, snapshot: &Snapshot) -> Result<Option<String>> {
    let Some(active) = &request.active else {
        return Ok(snapshot.last.clone());
    };
    let anchor = snapshot.last.as_deref().ok_or(HistoryError::Unavailable)?;
    // v1's native migration assigns random IDs: disk-local synthetic IDs are not RPC anchors.
    if snapshot.format == 1 {
        return Err(HistoryError::Changed);
    }
    let data = active
        .history_probe("get_entries", Some(anchor))
        .await
        .map_err(|_| HistoryError::Unavailable)?;
    if data
        .get("entries")
        .and_then(Value::as_array)
        .is_none_or(|entries| !entries.is_empty())
    {
        return Err(HistoryError::Changed);
    }
    match data.get("leafId") {
        Some(Value::Null) => Ok(None),
        Some(Value::String(id)) if valid_id(id) && snapshot.nodes.contains_key(id) => {
            Ok(Some(id.clone()))
        }
        _ => Err(HistoryError::Changed),
    }
}

async fn native_statistics(request: &HistoryRequest<'_>, snapshot: &Snapshot) -> Result<Value> {
    let active = request.active.as_ref().ok_or(HistoryError::Unavailable)?;
    let data = active
        .history_probe("get_session_stats", None)
        .await
        .map_err(|_| HistoryError::Unavailable)?;
    let path = data
        .get("sessionFile")
        .and_then(Value::as_str)
        .map(Path::new)
        .filter(|path| path.is_absolute())
        .ok_or(HistoryError::Unavailable)?;
    let id = data
        .get("sessionId")
        .and_then(Value::as_str)
        .filter(|id| valid_id(id))
        .ok_or(HistoryError::Unavailable)?;
    if path.as_os_str() != request.path.as_os_str()
        || snapshot
            .native_id
            .as_deref()
            .is_some_and(|expected| expected != id)
    {
        return Err(HistoryError::Changed);
    }
    Ok(data)
}

async fn verify_empty(request: &HistoryRequest<'_>, snapshot: &Snapshot) -> Result<()> {
    let data = native_statistics(request, snapshot).await?;
    // These statistics count raw message entries across all branches.
    if data.get("totalMessages").and_then(Value::as_u64) != Some(0) {
        return Err(HistoryError::Unavailable);
    }
    Ok(())
}

pub async fn history(request: HistoryRequest<'_>) -> Result<Value> {
    tokio::time::timeout(Duration::from_secs(5), history_inner(request))
        .await
        .map_err(|_| HistoryError::Unavailable)?
}
async fn history_inner(request: HistoryRequest<'_>) -> Result<Value> {
    let cursor = match (request.before, request.branch_id) {
        (None, None) => None,
        (Some(before), Some(branch)) if branch.len() == 64 => {
            let cursor = Cursor::decode(before)?;
            if cursor.branch != branch
                || cursor.session != request.session
                || cursor.project != request.project
            {
                return Err(HistoryError::Changed);
            }
            Some(cursor)
        }
        _ => return Err(HistoryError::InvalidCursor),
    };
    generation_current(&request).await?;
    let mut snapshot = Snapshot::read(request.path).await?;
    if snapshot.file.is_none() && request.active.is_none() {
        return Err(HistoryError::Changed);
    }
    if snapshot.nodes.is_empty() && request.active.is_some() {
        if cursor.is_some() {
            return Err(HistoryError::Changed);
        }
        verify_empty(&request, &snapshot).await?;
        snapshot.verify(request.path).await?;
        verify_empty(&request, &snapshot).await?;
        generation_current(&request).await?;
        snapshot.verify(request.path).await?;
        // A terminal empty-message view deliberately makes NO claim about the metadata leaf.
        return Ok(json!({"items":[],"nextCursor":null,"seq":request.seq,
            "branchId":branch_identity(&request, &snapshot, None, true)}));
    }
    if request.active.is_some() {
        native_statistics(&request, &snapshot).await?;
    }
    let leaf = live_leaf(&request, &snapshot).await?;
    let branch = branch_identity(&request, &snapshot, leaf.as_deref(), false);
    if let Some(cursor) = &cursor {
        if cursor.branch != branch
            || cursor.leaf != leaf
            || cursor.format != snapshot.format
            || cursor.upper != snapshot.upper
            || cursor.digest != snapshot.digest
            || cursor.generation
                != request
                    .active
                    .as_ref()
                    .map(|active| active.history_generation.clone())
        {
            return Err(HistoryError::Changed);
        }
    }
    let path = snapshot.path(leaf.as_deref())?;
    let start = match &cursor {
        Some(cursor) => path
            .iter()
            .position(|id| id == &cursor.next)
            .ok_or(HistoryError::InvalidCursor)?,
        None => 0,
    };
    let messages: Vec<&str> = path[start..]
        .iter()
        .filter(|id| snapshot.nodes[*id].kind == "message")
        .map(String::as_str)
        .collect();
    let mut items = Vec::new();
    let mut bytes = 0usize;
    for id in &messages {
        if items.len() == request.limit.clamp(1, 100) {
            break;
        }
        let mut item = snapshot.message(id).await?;
        request
            .media
            .project(&mut item, request.project, request.session)
            .await;
        let size = serde_json::to_vec(&item)
            .map_err(|_| HistoryError::InvalidHistory)?
            .len();
        if size > ITEM_BYTES {
            return Err(HistoryError::Limit);
        }
        if bytes.saturating_add(size + 1) > ITEM_BYTES {
            break;
        }
        bytes += size + 1;
        items.push(item);
    }
    let next = match messages.get(items.len()) {
        Some(next) => Some(
            Cursor {
                version: 1,
                session: request.session.into(),
                project: request.project.into(),
                format: snapshot.format,
                upper: snapshot.upper,
                digest: snapshot.digest.clone(),
                leaf: leaf.clone(),
                next: (*next).into(),
                generation: request
                    .active
                    .as_ref()
                    .map(|active| active.history_generation.clone()),
                branch: branch.clone(),
            }
            .encode()?,
        ),
        None => None,
    };
    snapshot.verify(request.path).await?;
    if request.active.is_some() {
        if live_leaf(&request, &snapshot).await? != leaf {
            return Err(HistoryError::Changed);
        }
        native_statistics(&request, &snapshot).await?;
    }
    generation_current(&request).await?;
    snapshot.verify(request.path).await?;
    items.reverse();
    let response = json!({"items":items,"nextCursor":next,"seq":request.seq,"branchId":branch});
    if serde_json::to_vec(&response)
        .map_err(|_| HistoryError::InvalidHistory)?
        .len()
        > PAGE_BYTES
    {
        return Err(HistoryError::Limit);
    }
    Ok(response)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;

    const SESSION: &str = "00000000-0000-4000-8000-000000000001";
    struct Fixture {
        _dir: tempfile::TempDir,
        path: std::path::PathBuf,
        manager: Manager,
    }
    impl Fixture {
        async fn new(entries: &[Value]) -> Self {
            let dir = tempfile::tempdir().unwrap();
            let config: Config = serde_json::from_value(json!({
                "stateDir":dir.path(), "tokenFile":dir.path().join("token"),
                "adminTokenFile":dir.path().join("admin"),
                "projects":[{"id":"project","name":"Project","path":dir.path()}]
            }))
            .unwrap();
            let config = Arc::new(config);
            let media = MediaStore::new(config.clone()).await.unwrap();
            let manager = Manager::history_test_manager(config, media);
            let path = dir.path().join("session.jsonl");
            tokio::fs::write(&path, lines(entries)).await.unwrap();
            Self {
                _dir: dir,
                path,
                manager,
            }
        }
        fn request<'a>(
            &'a self,
            before: Option<&'a str>,
            branch: Option<&'a str>,
            limit: usize,
        ) -> HistoryRequest<'a> {
            HistoryRequest {
                path: &self.path,
                project: "project",
                session: SESSION,
                before,
                branch_id: branch,
                limit,
                seq: 42,
                manager: &self.manager,
                active: None,
                media: &self.manager.media,
            }
        }
    }
    fn lines(entries: &[Value]) -> String {
        entries.iter().map(|entry| format!("{entry}\n")).collect()
    }
    fn header(version: u32) -> Value {
        // Native header identity is intentionally different from the bridge UUID.
        json!({"type":"session","version":version,"id":"native-session"})
    }
    fn node(kind: &str, id: &str, parent: Option<&str>) -> Value {
        if kind == "message" {
            json!({"type":kind,"id":id,"parentId":parent,
                "message":{"role":"user","content":format!("message {id}")}})
        } else {
            json!({"type":kind,"id":id,"parentId":parent})
        }
    }
    fn ids(page: &Value) -> Vec<&str> {
        page["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|entry| entry["id"].as_str().unwrap())
            .collect()
    }

    #[tokio::test]
    async fn ancestry_crosses_all_types_but_never_siblings_or_compaction_cutoff() {
        let fixture = Fixture::new(&[
            header(3),
            node("message", "a", None),
            node("message", "abandoned", Some("a")),
            node("model_change", "model", Some("a")),
            node("compaction", "compact", Some("model")),
            node("custom", "custom", Some("compact")),
            node("message", "b", Some("custom")),
            node("label", "label", Some("b")),
            node("future_type", "last", Some("label")),
        ])
        .await;
        let first = history(fixture.request(None, None, 1)).await.unwrap();
        assert_eq!(ids(&first), ["b"]);
        assert_eq!(first["seq"], 42);
        let second =
            history(fixture.request(first["nextCursor"].as_str(), first["branchId"].as_str(), 1))
                .await
                .unwrap();
        assert_eq!(ids(&second), ["a"]);
        assert_eq!(first["branchId"], second["branchId"]);
        assert!(second["nextCursor"].is_null());
        let snapshot = Snapshot::read(&fixture.path).await.unwrap();
        assert_eq!(snapshot.path(Some("a")).unwrap(), ["a"]);
        assert!(snapshot.path(None).unwrap().is_empty());
        assert!(snapshot.path(Some("unknown")).is_err());
    }

    #[tokio::test]
    async fn pages_are_bounded_non_overlapping_and_chronological() {
        let mut entries = vec![header(3)];
        for i in 0u32..100 {
            entries.push(node(
                "message",
                &i.to_string(),
                i.checked_sub(1).map(|p| p.to_string()).as_deref(),
            ));
        }
        let fixture = Fixture::new(&entries).await;
        let mut before = None::<String>;
        let mut branch = None::<String>;
        let mut seen = HashSet::new();
        loop {
            let page = history(fixture.request(before.as_deref(), branch.as_deref(), 7))
                .await
                .unwrap();
            let page_ids = ids(&page);
            assert!(page_ids.len() <= 7);
            for pair in page_ids.windows(2) {
                assert!(pair[0].parse::<u32>().unwrap() < pair[1].parse::<u32>().unwrap());
            }
            for id in page_ids {
                assert!(seen.insert(id.to_owned()));
            }
            before = page["nextCursor"].as_str().map(str::to_owned);
            branch = page["branchId"].as_str().map(str::to_owned);
            if before.is_none() {
                break;
            }
        }
        assert_eq!(seen.len(), 100);
    }

    #[tokio::test]
    async fn multiple_roots_select_only_the_final_branch() {
        let fixture = Fixture::new(&[
            header(3),
            node("message", "old", None),
            node("message", "new", None),
            node("session_info", "metadata", Some("new")),
        ])
        .await;
        let page = history(fixture.request(None, None, 50)).await.unwrap();
        assert_eq!(ids(&page), ["new"]);
        assert!(page["nextCursor"].is_null());
    }

    #[tokio::test]
    async fn complete_lf_prefix_ignores_even_parseable_partial_suffix() {
        let fixture = Fixture::new(&[header(3), node("message", "a", None)]).await;
        let mut content = tokio::fs::read(&fixture.path).await.unwrap();
        content.extend(node("message", "partial", Some("a")).to_string().as_bytes());
        tokio::fs::write(&fixture.path, &content).await.unwrap();
        let page = history(fixture.request(None, None, 50)).await.unwrap();
        assert_eq!(ids(&page), ["a"]);
        content.extend(b"\n");
        tokio::fs::write(&fixture.path, &content).await.unwrap();
        let page = history(fixture.request(None, None, 50)).await.unwrap();
        assert_eq!(ids(&page), ["a", "partial"]);
        let crlf = String::from_utf8(content).unwrap().replace('\n', "\r\n");
        tokio::fs::write(&fixture.path, crlf).await.unwrap();
        assert_eq!(
            ids(&history(fixture.request(None, None, 50)).await.unwrap()),
            ["a", "partial"]
        );
    }

    #[tokio::test]
    async fn legacy_linear_and_v2_roles_have_explicit_migration_modes() {
        let fixture = Fixture::new(&[
            header(1),
            json!({"type":"message","message":{"role":"user","content":"old"}}),
            json!({"type":"custom","data":{"ignored":"payload"}}),
            json!({"type":"message","message":{"role":"hookMessage","content":"custom"}}),
        ])
        .await;
        let first = history(fixture.request(None, None, 1)).await.unwrap();
        assert!(first["items"][0]["id"]
            .as_str()
            .unwrap()
            .starts_with("legacy-"));
        assert_eq!(first["items"][0]["message"]["role"], "custom");
        let second =
            history(fixture.request(first["nextCursor"].as_str(), first["branchId"].as_str(), 1))
                .await
                .unwrap();
        assert_eq!(second["items"][0]["message"]["content"], "old");
        assert_ne!(first["items"][0]["id"], second["items"][0]["id"]);
        let mut v2 = node("message", "a", None);
        v2["message"]["role"] = json!("hookMessage");
        tokio::fs::write(&fixture.path, lines(&[header(2), v2]))
            .await
            .unwrap();
        assert_eq!(
            history(fixture.request(None, None, 1)).await.unwrap()["items"][0]["message"]["role"],
            "custom"
        );
    }

    #[tokio::test]
    async fn malformed_graphs_and_formats_fail_closed() {
        let cases = vec![
            vec![
                header(3),
                node("message", "a", None),
                node("custom", "a", None),
            ],
            vec![header(3), node("message", "a", Some("missing"))],
            vec![header(3), node("message", "a", Some("a"))],
            vec![
                header(3),
                node("custom", "a", Some("b")),
                node("custom", "b", Some("a")),
            ],
            vec![header(3), json!({"type":"message","id":"a","message":{}})],
            vec![header(3), json!({"type":"message","id":7,"parentId":null})],
            vec![
                header(3),
                json!({"type":"custom","id":"a","parentId":false}),
            ],
            vec![header(3), json!({"type":"custom","id":"","parentId":null})],
            vec![header(3), header(3)],
            vec![header(4)],
            vec![header(0)],
            vec![json!({"type":"session","id":"native","version":null})],
            vec![header(1), json!({"type":"custom","id":null})],
            vec![node("message", "a", None)],
            vec![header(1), node("message", "a", None)],
        ];
        for entries in cases {
            let fixture = Fixture::new(&entries).await;
            assert!(matches!(
                Snapshot::read(&fixture.path).await,
                Err(HistoryError::InvalidHistory)
            ));
        }
        let fixture = Fixture::new(&[header(3)]).await;
        tokio::fs::write(&fixture.path, format!("{}\nnot-json\n", header(3)))
            .await
            .unwrap();
        assert!(matches!(
            Snapshot::read(&fixture.path).await,
            Err(HistoryError::InvalidHistory)
        ));
    }

    #[tokio::test]
    async fn cursors_bind_branch_session_format_and_snapshot() {
        let fixture = Fixture::new(&[
            header(3),
            node("message", "a", None),
            node("message", "b", Some("a")),
        ])
        .await;
        let first = history(fixture.request(None, None, 1)).await.unwrap();
        let raw = first["nextCursor"].as_str().unwrap();
        let branch = first["branchId"].as_str().unwrap();
        assert_eq!(
            history(fixture.request(Some(raw), None, 1))
                .await
                .unwrap_err(),
            HistoryError::InvalidCursor
        );
        assert_eq!(
            history(fixture.request(None, Some(branch), 1))
                .await
                .unwrap_err(),
            HistoryError::InvalidCursor
        );
        assert_eq!(
            history(fixture.request(Some("not-a-cursor"), Some(branch), 1))
                .await
                .unwrap_err(),
            HistoryError::InvalidCursor
        );
        for field in [
            "session",
            "project",
            "digest",
            "branch",
            "next",
            "generation",
        ] {
            let mut cursor: Value =
                serde_json::from_slice(&URL_SAFE_NO_PAD.decode(raw).unwrap()).unwrap();
            cursor[field] = json!("wrong");
            let changed = URL_SAFE_NO_PAD.encode(cursor.to_string());
            assert!(history(fixture.request(Some(&changed), Some(branch), 1))
                .await
                .is_err());
        }
        let mut cursor = Cursor::decode(raw).unwrap();
        cursor.version = 2;
        assert!(Cursor::decode(&cursor.encode().unwrap()).is_err());
        assert!(Cursor::decode(&"x".repeat(MAX_CURSOR + 1)).is_err());
        let mut cursor: Value =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(raw).unwrap()).unwrap();
        cursor["unknown"] = json!(true);
        assert!(Cursor::decode(&URL_SAFE_NO_PAD.encode(cursor.to_string())).is_err());
        // Ordinary appends conservatively invalidate continuation too.
        tokio::fs::write(
            &fixture.path,
            lines(&[
                header(3),
                node("message", "a", None),
                node("message", "b", Some("a")),
                node("custom", "c", Some("b")),
            ]),
        )
        .await
        .unwrap();
        assert_eq!(
            history(fixture.request(Some(raw), Some(branch), 1))
                .await
                .unwrap_err(),
            HistoryError::Changed
        );
    }

    #[tokio::test]
    async fn cursor_cannot_jump_to_a_sibling() {
        let fixture = Fixture::new(&[
            header(3),
            node("message", "a", None),
            node("message", "sibling", Some("a")),
            node("message", "b", Some("a")),
        ])
        .await;
        let first = history(fixture.request(None, None, 1)).await.unwrap();
        let mut cursor = Cursor::decode(first["nextCursor"].as_str().unwrap()).unwrap();
        cursor.next = "sibling".into();
        let raw = cursor.encode().unwrap();
        assert_eq!(
            history(fixture.request(Some(&raw), first["branchId"].as_str(), 1))
                .await
                .unwrap_err(),
            HistoryError::InvalidCursor
        );
    }

    #[tokio::test]
    async fn snapshot_rejects_truncate_replace_and_same_length_rewrite() {
        for mutation in 0..3 {
            let fixture = Fixture::new(&[header(3), node("message", "a", None)]).await;
            let mut snapshot = Snapshot::read(&fixture.path).await.unwrap();
            match mutation {
                0 => {
                    tokio::fs::write(&fixture.path, "").await.unwrap();
                }
                1 => {
                    let replacement = fixture.path.with_extension("replacement");
                    tokio::fs::write(
                        &replacement,
                        lines(&[header(3), node("message", "a", None)]),
                    )
                    .await
                    .unwrap();
                    tokio::fs::rename(&replacement, &fixture.path)
                        .await
                        .unwrap();
                }
                _ => {
                    tokio::fs::write(
                        &fixture.path,
                        lines(&[header(3), node("message", "b", None)]),
                    )
                    .await
                    .unwrap();
                }
            }
            assert_eq!(
                snapshot.verify(&fixture.path).await.unwrap_err(),
                HistoryError::Changed
            );
        }
    }

    #[tokio::test]
    async fn io_frame_and_page_caps_fail_instead_of_skipping_messages() {
        let fixture = Fixture::new(&[header(3)]).await;
        let file = tokio::fs::OpenOptions::new()
            .write(true)
            .open(&fixture.path)
            .await
            .unwrap();
        file.set_len(MAX_SCAN + 1).await.unwrap();
        assert!(matches!(
            Snapshot::read(&fixture.path).await,
            Err(HistoryError::Limit)
        ));
        drop(file);
        let mut message = node("message", "a", None);
        message["message"]["content"] = json!("x".repeat(ITEM_BYTES + 1));
        tokio::fs::write(&fixture.path, lines(&[header(3), message]))
            .await
            .unwrap();
        assert_eq!(
            history(fixture.request(None, None, 1)).await.unwrap_err(),
            HistoryError::Limit
        );
        tokio::fs::write(
            &fixture.path,
            format!("{}\n{}\n", header(3), "x".repeat(MAX_NATIVE_FRAME + 1)),
        )
        .await
        .unwrap();
        assert!(matches!(
            Snapshot::read(&fixture.path).await,
            Err(HistoryError::Limit)
        ));
    }

    #[tokio::test]
    async fn projected_byte_budget_has_a_non_overlapping_resume_point() {
        let mut a = node("message", "a", None);
        a["message"]["content"] = json!("a".repeat(700_000));
        let mut b = node("message", "b", Some("a"));
        b["message"]["content"] = json!("b".repeat(700_000));
        let fixture = Fixture::new(&[header(3), a, b]).await;
        let first = history(fixture.request(None, None, 50)).await.unwrap();
        assert_eq!(ids(&first), ["b"]);
        let second =
            history(fixture.request(first["nextCursor"].as_str(), first["branchId"].as_str(), 50))
                .await
                .unwrap();
        assert_eq!(ids(&second), ["a"]);
        assert!(second["nextCursor"].is_null());
    }

    #[tokio::test]
    async fn metadata_node_and_id_limits_are_explicit() {
        let fixture =
            Fixture::new(&[header(3), node("custom", &"x".repeat(MAX_ID + 1), None)]).await;
        assert!(matches!(
            Snapshot::read(&fixture.path).await,
            Err(HistoryError::InvalidHistory)
        ));
        let mut content = lines(&[header(3)]);
        for i in 0..=MAX_NODES {
            content.push_str(&format!(
                "{{\"type\":\"custom\",\"id\":\"{i}\",\"parentId\":null}}\n"
            ));
        }
        tokio::fs::write(&fixture.path, content).await.unwrap();
        assert!(matches!(
            Snapshot::read(&fixture.path).await,
            Err(HistoryError::Limit)
        ));
    }

    #[tokio::test]
    async fn metadata_index_does_not_materialize_unselected_message_payloads() {
        // Structurally invalid old payload is not deserialized as a message until selected.
        let fixture = Fixture::new(&[
            header(3),
            json!({"type":"message","id":"a","parentId":null,"message":false}),
            node("message", "b", Some("a")),
        ])
        .await;
        let first = history(fixture.request(None, None, 1)).await.unwrap();
        assert_eq!(ids(&first), ["b"]);
        assert_eq!(
            history(fixture.request(first["nextCursor"].as_str(), first["branchId"].as_str(), 1))
                .await
                .unwrap_err(),
            HistoryError::InvalidHistory
        );
    }

    #[tokio::test]
    async fn image_projection_precedes_page_budget_and_never_returns_base64() {
        use base64::engine::general_purpose::STANDARD;
        let mut image = node("message", "image", None);
        // Invalid image bytes still require a data-free fixed placeholder, not raw base64.
        image["message"]["content"] = json!([{"type":"image","mimeType":"image/png","data":STANDARD.encode(vec![7u8;2*1024*1024])}]);
        let fixture = Fixture::new(&[header(3), image]).await;
        let page = history(fixture.request(None, None, 1)).await.unwrap();
        let wire = page.to_string();
        assert!(wire.len() < PAGE_BYTES);
        assert!(!wire.contains("\"data\""));
        assert_eq!(page["items"][0]["id"], "image");
    }
}
