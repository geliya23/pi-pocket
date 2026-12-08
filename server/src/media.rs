//! Bounded, private native-Pi image projection. The HTTP caller must authenticate
//! the connection before calling `read`; media IDs are opaque references, not auth.
//!
//! There is deliberately no await between acquiring `inner` and completing a disk
//! transaction. Dropping a future can therefore neither strand a quota reservation
//! nor publish a partially written object. A restart/next operation reconstructs the
//! index from bounded metadata and removes only recognized, uncommitted files.
use crate::config::{safe_id, Config, Result};
use base64::{engine::general_purpose::STANDARD, Engine as _};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
    sync::Arc,
    time::{SystemTime, UNIX_EPOCH},
};
use tokio::sync::Mutex;
use uuid::Uuid;

pub const MAX_NATIVE_FRAME: usize = 16 * 1024 * 1024;
const MAX_IMAGE: usize = 4 * 1024 * 1024;
const MAX_RECORD_BYTES: usize = 8 * 1024 * 1024;
const MAX_RECORD_IMAGES: usize = 4;
// The file quota counts image blobs; each has one small JSON sidecar.
const MAX_FILES: usize = 128;
const MAX_BYTES: usize = 64 * 1024 * 1024;
const MAX_METADATA: usize = 16 * 1024;
const MAX_OWNERS: usize = 64;
const MAX_SCAN_ENTRIES: usize = MAX_FILES * 3 + 16;
const TTL: u64 = 24 * 60 * 60;
const MAX_DEPTH: usize = 64;
const MAX_NODES: usize = 20_000;

pub struct MediaStore {
    config: Arc<Config>,
    root: PathBuf,
    inner: Mutex<Index>,
}
#[derive(Default)]
struct Index {
    entries: HashMap<String, Metadata>,
    digests: HashMap<String, String>,
    bytes: usize,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Metadata {
    id: String,
    mime_type: String,
    size: usize,
    digest: String,
    created_at: u64,
    owners: Vec<Owner>,
}
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Owner {
    project: String,
    session: String,
}
#[derive(Clone, Copy)]
enum Unavailable {
    InvalidImage,
    UnsupportedMime,
    ImageTooLarge,
    RecordImageLimit,
    MediaQuota,
    Expired,
}
impl Unavailable {
    fn name(self) -> &'static str {
        match self {
            Self::InvalidImage => "invalid_image",
            Self::UnsupportedMime => "unsupported_mime",
            Self::ImageTooLarge => "image_too_large",
            Self::RecordImageLimit => "record_image_limit",
            Self::MediaQuota => "media_quota",
            Self::Expired => "expired",
        }
    }
    fn value(self) -> Value {
        json!({"type":"image", "mediaUnavailable":self.name()})
    }
    fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "invalid_image" => Self::InvalidImage,
            "unsupported_mime" => Self::UnsupportedMime,
            "image_too_large" => Self::ImageTooLarge,
            "record_image_limit" => Self::RecordImageLimit,
            "media_quota" => Self::MediaQuota,
            "expired" => Self::Expired,
            _ => return None,
        })
    }
}
#[derive(Default)]
struct Record {
    // Only small references/placeholders are cloned, never native base64 strings.
    seen: HashMap<String, Value>,
    images: usize,
    bytes: usize,
    nodes: usize,
}
impl MediaStore {
    pub async fn new(config: Arc<Config>) -> Result<Arc<Self>> {
        let path = config.state_dir.join("media");
        match fs::symlink_metadata(&path) {
            Ok(m) if m.file_type().is_symlink() || !m.is_dir() => {
                return Err("invalid media directory".into());
            }
            Ok(_) => {}
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                fs::create_dir(&path)?;
            }
            Err(e) => return Err(e.into()),
        }
        private_directory(&path)?;
        let root = fs::canonicalize(&path)?;
        let store = Arc::new(Self {
            config,
            root,
            inner: Mutex::new(Index::default()),
        });
        {
            let mut index = store.inner.lock().await;
            store.refresh(&mut index, now())?;
        }
        Ok(store)
    }

    /// Project an entire native record, including structuredContent, toolResults,
    /// messages and unknown containers. Failures are data-free fixed placeholders.
    /// Over-depth/over-budget subtrees become null so hidden native image payloads
    /// cannot survive a bounded traversal. Non-image `data` properties are untouched.
    pub async fn project(&self, value: &mut Value, project: &str, session: &str) {
        let mut index = self.inner.lock().await;
        let available = self.refresh(&mut index, now()).is_ok();
        let authorized =
            safe_id(project) && canonical_uuid(session) && self.config.project(project).is_some();
        let owner = if authorized {
            Owner {
                project: project.to_owned(),
                session: session.to_owned(),
            }
        } else {
            // Do not copy an unbounded caller-supplied owner string on failure.
            Owner {
                project: String::new(),
                session: String::new(),
            }
        };
        self.walk(
            value,
            0,
            &mut Record::default(),
            &mut index,
            &owner,
            available && authorized,
        );
    }

    /// Call only after connection authentication. Never returns a filesystem path.
    /// A bounded read revalidates the TTL, configured owner, file type, size, MIME
    /// and digest. Malformed IDs and missing/expired/corrupt media all return None.
    pub async fn read(&self, id: &str) -> Option<(String, Vec<u8>)> {
        if !canonical_uuid(id) {
            return None;
        }
        let mut index = self.inner.lock().await;
        self.refresh(&mut index, now()).ok()?;
        let meta = index.entries.get(id)?;
        if !meta.owners.iter().any(|o| self.owner_allowed(o)) {
            return None;
        }
        let bytes = read_regular(&self.path(id, "bin"), MAX_IMAGE).ok()?;
        if now().saturating_sub(meta.created_at) >= TTL
            || bytes.len() != meta.size
            || image_mime(&bytes) != Some(meta.mime_type.as_str())
            || digest(&bytes) != meta.digest
        {
            return None;
        }
        Some((meta.mime_type.clone(), bytes))
    }

    fn owner_allowed(&self, owner: &Owner) -> bool {
        safe_id(&owner.project)
            && self.config.project(&owner.project).is_some()
            && canonical_uuid(&owner.session)
    }

    fn walk(
        &self,
        value: &mut Value,
        depth: usize,
        record: &mut Record,
        index: &mut Index,
        owner: &Owner,
        available: bool,
    ) {
        if depth > MAX_DEPTH || record.nodes >= MAX_NODES {
            *value = Value::Null;
            return;
        }
        record.nodes += 1;
        if value.get("type").and_then(Value::as_str) == Some("image") {
            // Move the entire image node out before validation. No failure can retain
            // native data or an arbitrary field smuggled alongside an image.
            let native = std::mem::take(value);
            *value = self.image(native, record, index, owner, available);
            return;
        }
        match value {
            Value::Array(items) => {
                // Once exhausted, truncate rather than visit an unbounded tail.
                let mut visited = 0;
                for (offset, item) in items.iter_mut().enumerate() {
                    if record.nodes >= MAX_NODES {
                        break;
                    }
                    self.walk(item, depth + 1, record, index, owner, available);
                    visited = offset + 1;
                }
                items.truncate(visited);
            }
            Value::Object(fields) => {
                // Dropping remaining values avoids leaving unvisited base64 behind.
                fields.retain(|_, item| {
                    if record.nodes >= MAX_NODES {
                        return false;
                    }
                    self.walk(item, depth + 1, record, index, owner, available);
                    true
                });
            }
            _ => {}
        }
    }

    fn image(
        &self,
        native: Value,
        record: &mut Record,
        index: &mut Index,
        owner: &Owner,
        available: bool,
    ) -> Value {
        let Value::Object(mut fields) = native else {
            return Unavailable::InvalidImage.value();
        };
        let data = fields.remove("data");
        if data.is_none() {
            if let Some(id) = fields.get("mediaId").and_then(Value::as_str) {
                if available && canonical_uuid(id) {
                    if let Some(meta) = index.entries.get(id) {
                        // A replayed reference must already belong to this project/session.
                        if meta.owners.contains(owner) {
                            if let Some(previous) = record.seen.get(&meta.digest) {
                                return previous.clone();
                            }
                            if record.images >= MAX_RECORD_IMAGES
                                || record.bytes.saturating_add(meta.size) > MAX_RECORD_BYTES
                            {
                                return Unavailable::RecordImageLimit.value();
                            }
                            record.images += 1;
                            record.bytes += meta.size;
                            let projected = reference(meta);
                            record.seen.insert(meta.digest.clone(), projected.clone());
                            return projected;
                        }
                    }
                }
                return Unavailable::Expired.value();
            }
            return fields
                .get("mediaUnavailable")
                .and_then(Value::as_str)
                .and_then(Unavailable::parse)
                .unwrap_or(Unavailable::InvalidImage)
                .value();
        }
        let Some(Value::String(encoded)) = data else {
            return Unavailable::InvalidImage.value();
        };
        let Some(Value::String(mime)) = fields.remove("mimeType") else {
            return Unavailable::InvalidImage.value();
        };
        // Drop unrelated fields before decoding the owned (never cloned) payload.
        drop(fields);
        if !supported_mime(&mime) {
            return Unavailable::UnsupportedMime.value();
        }
        if encoded.len() > MAX_IMAGE.div_ceil(3) * 4 {
            return Unavailable::ImageTooLarge.value();
        }
        let Ok(bytes) = STANDARD.decode(encoded.as_bytes()) else {
            return Unavailable::InvalidImage.value();
        };
        drop(encoded);
        if bytes.len() > MAX_IMAGE {
            return Unavailable::ImageTooLarge.value();
        }
        if image_mime(&bytes) != Some(mime.as_str()) {
            return Unavailable::InvalidImage.value();
        }
        let hash = digest(&bytes);
        if let Some(previous) = record.seen.get(&hash) {
            return previous.clone();
        }
        let projected = if record.images >= MAX_RECORD_IMAGES
            || record.bytes.saturating_add(bytes.len()) > MAX_RECORD_BYTES
        {
            Unavailable::RecordImageLimit.value()
        } else {
            record.images += 1;
            record.bytes += bytes.len();
            if available {
                self.store(index, &mime, &bytes, &hash, owner)
                    .map(|m| reference(&m))
                    .unwrap_or_else(|_| Unavailable::MediaQuota.value())
            } else {
                Unavailable::MediaQuota.value()
            }
        };
        // Do not grow a digest cache for an arbitrarily large record. Once the
        // record quota is full, extra images need no cache entry or disk work.
        if record.seen.len() < MAX_RECORD_IMAGES {
            record.seen.insert(hash, projected.clone());
        }
        projected
    }

    fn store(
        &self,
        index: &mut Index,
        mime: &str,
        bytes: &[u8],
        hash: &str,
        owner: &Owner,
    ) -> Result<Metadata> {
        if let Some(id) = index.digests.get(hash) {
            let mut meta = index.entries.get(id).ok_or("invalid media index")?.clone();
            if !meta.owners.contains(owner) {
                if meta.owners.len() >= MAX_OWNERS {
                    return Err("media owner quota".into());
                }
                meta.owners.push(owner.clone());
                self.write_metadata(&meta)?;
                index.entries.insert(meta.id.clone(), meta.clone());
            }
            return Ok(meta);
        }
        if index.entries.len() >= MAX_FILES || index.bytes.saturating_add(bytes.len()) > MAX_BYTES {
            return Err("media quota".into());
        }
        let meta = Metadata {
            id: Uuid::new_v4().to_string(),
            mime_type: mime.to_owned(),
            size: bytes.len(),
            digest: hash.to_owned(),
            created_at: now(),
            owners: vec![owner.clone()],
        };
        let binary = self.path(&meta.id, "bin");
        let mut file = create_private(&binary)?;
        let result = (|| -> Result<()> {
            file.write_all(bytes)?;
            file.sync_all()?;
            // Persist the blob's directory entry before publishing its sidecar.
            File::open(&self.root)?.sync_all()?;
            self.write_metadata(&meta)?;
            Ok(())
        })();
        if result.is_err() {
            // Paths are built only from a newly generated canonical UUID.
            let _ = fs::remove_file(&binary);
            return Err("media write failed".into());
        }
        index.bytes += meta.size;
        index.digests.insert(meta.digest.clone(), meta.id.clone());
        index.entries.insert(meta.id.clone(), meta.clone());
        Ok(meta)
    }

    fn write_metadata(&self, meta: &Metadata) -> Result<()> {
        let bytes = serde_json::to_vec(meta)?;
        if bytes.len() > MAX_METADATA || !canonical_uuid(&meta.id) {
            return Err("invalid media metadata".into());
        }
        let temporary = self.path(&meta.id, "tmp");
        let destination = self.path(&meta.id, "json");
        let mut file = create_private(&temporary)?;
        let result = (|| -> Result<()> {
            file.write_all(&bytes)?;
            file.sync_all()?;
            fs::rename(&temporary, &destination)?;
            // A completed rename is the commit point. A directory-sync failure
            // must not roll back the blob after publishing valid metadata.
            if let Ok(directory) = File::open(&self.root) {
                let _ = directory.sync_all();
            }
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temporary);
        }
        result
    }

    fn path(&self, id: &str, extension: &str) -> PathBuf {
        debug_assert!(canonical_uuid(id));
        debug_assert!(matches!(extension, "bin" | "json" | "tmp"));
        self.root.join(format!("{id}.{extension}"))
    }

    fn refresh(&self, index: &mut Index, timestamp: u64) -> Result<()> {
        let root_meta = fs::symlink_metadata(&self.root)?;
        if root_meta.file_type().is_symlink() || !root_meta.is_dir() {
            return Err("invalid media directory".into());
        }
        let mut files: HashMap<String, HashSet<String>> = HashMap::new();
        for (count, entry) in fs::read_dir(&self.root)?.enumerate() {
            if count >= MAX_SCAN_ENTRIES {
                return Err("media scan limit".into());
            }
            let entry = entry?;
            let kind = entry.file_type()?;
            if !kind.is_file() || kind.is_symlink() {
                return Err("invalid media entry".into());
            }
            let name = entry.file_name();
            let name = name.to_str().ok_or("invalid media name")?;
            let (id, extension) = name.rsplit_once('.').ok_or("invalid media name")?;
            if !canonical_uuid(id) || !matches!(extension, "bin" | "json" | "tmp") {
                return Err("invalid media name".into());
            }
            files
                .entry(id.to_owned())
                .or_default()
                .insert(extension.to_owned());
        }
        let mut next = Index::default();
        for (id, extensions) in files {
            if extensions.contains("tmp") {
                fs::remove_file(self.path(&id, "tmp"))?;
            }
            if !extensions.contains("json") {
                if extensions.contains("bin") {
                    fs::remove_file(self.path(&id, "bin"))?;
                }
                continue;
            }
            let raw = read_regular(&self.path(&id, "json"), MAX_METADATA)?;
            let meta: Metadata = serde_json::from_slice(&raw)?;
            if !valid_metadata(&meta, &id, timestamp) {
                return Err("invalid media metadata".into());
            }
            if timestamp.saturating_sub(meta.created_at) >= TTL {
                fs::remove_file(self.path(&id, "json"))?;
                if extensions.contains("bin") {
                    fs::remove_file(self.path(&id, "bin"))?;
                }
                continue;
            }
            if !extensions.contains("bin") {
                return Err("missing media blob".into());
            }
            let blob = fs::symlink_metadata(self.path(&id, "bin"))?;
            if !private_regular(&blob)
                || blob.file_type().is_symlink()
                || blob.len() != meta.size as u64
            {
                return Err("invalid media blob".into());
            }
            if next.entries.len() >= MAX_FILES || next.bytes.saturating_add(meta.size) > MAX_BYTES {
                return Err("media quota".into());
            }
            next.bytes += meta.size;
            next.digests
                .entry(meta.digest.clone())
                .or_insert_with(|| id.clone());
            next.entries.insert(id, meta);
        }
        *index = next;
        Ok(())
    }
}

fn valid_metadata(meta: &Metadata, id: &str, timestamp: u64) -> bool {
    meta.id == id
        && canonical_uuid(&meta.id)
        && supported_mime(&meta.mime_type)
        && meta.size > 0
        && meta.size <= MAX_IMAGE
        && meta.digest.len() == 64
        && meta
            .digest
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        && meta.created_at <= timestamp
        && !meta.owners.is_empty()
        && meta.owners.len() <= MAX_OWNERS
        && meta
            .owners
            .iter()
            .all(|o| safe_id(&o.project) && canonical_uuid(&o.session))
}
fn canonical_uuid(id: &str) -> bool {
    id.len() == 36 && Uuid::parse_str(id).is_ok_and(|u| u.to_string() == id)
}
fn supported_mime(mime: &str) -> bool {
    matches!(mime, "image/png" | "image/jpeg" | "image/webp")
}
// Kept local so this module and its tests do not require an RPC integration edit.
// Same fixed MIME/magic policy as rpc::image_mime.
fn image_mime(data: &[u8]) -> Option<&'static str> {
    if data.starts_with(&[0xff, 0xd8, 0xff]) {
        Some("image/jpeg")
    } else if data.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some("image/png")
    } else if data.len() >= 12 && &data[..4] == b"RIFF" && &data[8..12] == b"WEBP" {
        Some("image/webp")
    } else {
        None
    }
}
fn reference(meta: &Metadata) -> Value {
    json!({"type":"image", "mediaId":meta.id, "mimeType":meta.mime_type, "size":meta.size})
}
fn digest(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}
fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}
fn private_directory(path: &Path) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}
fn create_private(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}
fn private_regular(metadata: &fs::Metadata) -> bool {
    if !metadata.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if metadata.permissions().mode() & 0o7777 != 0o600 {
            return false;
        }
    }
    true
}
fn read_regular(path: &Path, limit: usize) -> io::Result<Vec<u8>> {
    let before = fs::symlink_metadata(path)?;
    if !private_regular(&before) || before.file_type().is_symlink() || before.len() > limit as u64 {
        return Err(io::Error::other("invalid media file"));
    }
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // Linux O_NOFOLLOW | O_NONBLOCK: reject symlinks and never block opening
        // a raced-in FIFO. No extra platform/native dependency is needed.
        options.custom_flags(0x20000 | 0x800);
    }
    let file = options.open(path)?;
    let opened = file.metadata()?;
    let after = fs::symlink_metadata(path)?;
    if !private_regular(&opened)
        || !private_regular(&after)
        || after.file_type().is_symlink()
        || opened.len() != before.len()
        || after.len() != before.len()
    {
        return Err(io::Error::other("media file changed"));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if before.dev() != opened.dev()
            || before.ino() != opened.ino()
            || after.dev() != opened.dev()
            || after.ino() != opened.ino()
        {
            return Err(io::Error::other("media file changed"));
        }
    }
    let mut bytes = Vec::with_capacity(opened.len() as usize);
    file.take(limit as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() > limit || bytes.len() as u64 != opened.len() {
        return Err(io::Error::other("invalid media length"));
    }
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SESSION: &str = "12345678-1234-4234-8234-123456789abc";
    const SESSION2: &str = "abcdef12-1234-4234-8234-123456789abc";
    fn config(root: &Path) -> Arc<Config> {
        Arc::new(Config {
            bind: "127.0.0.1:8787".into(),
            pi_command: "pi".into(),
            token_file: root.join("token"),
            admin_token_file: root.join("admin"),
            state_dir: root.to_owned(),
            projects: vec![crate::config::Project {
                id: "p".into(),
                name: "P".into(),
                path: root.to_owned(),
            }],
            idle_timeout_seconds: 300,
            tls_cert_file: None,
            tls_key_file: None,
            update_public_key_file: None,
            update_service_name: None,
        })
    }
    fn png(tag: u8, size: usize) -> Vec<u8> {
        let mut bytes = vec![tag; size.max(9)];
        bytes[..8].copy_from_slice(b"\x89PNG\r\n\x1a\n");
        bytes
    }
    fn native(bytes: &[u8]) -> Value {
        json!({"type":"image","data":STANDARD.encode(bytes),"mimeType":"image/png"})
    }
    async fn setup() -> (tempfile::TempDir, Arc<MediaStore>) {
        let root = tempfile::tempdir().unwrap();
        let store = MediaStore::new(config(root.path())).await.unwrap();
        (root, store)
    }
    fn id(value: &Value) -> &str {
        value["mediaId"].as_str().unwrap()
    }

    #[tokio::test]
    async fn recursive_projection_and_cross_record_dedup() {
        let (_dir, store) = setup().await;
        let bytes = png(1, 100);
        let mut value = json!({
            "data":"ordinary data is not an image",
            "messages":[{"content":[native(&bytes)]}],
            "toolResults":[{"structuredContent":{"unknown":[native(&bytes)]}}]
        });
        store.project(&mut value, "p", SESSION).await;
        assert_eq!(value["data"], "ordinary data is not an image");
        let first = &value["messages"][0]["content"][0];
        let second = &value["toolResults"][0]["structuredContent"]["unknown"][0];
        assert_eq!(first, second);
        assert_eq!(first.as_object().unwrap().len(), 4);
        assert!(canonical_uuid(id(first)));
        assert_eq!(
            store.read(id(first)).await,
            Some(("image/png".into(), bytes.clone()))
        );
        let mut next = native(&bytes);
        store.project(&mut next, "p", SESSION2).await;
        assert_eq!(id(first), id(&next));
        assert_eq!(store.inner.lock().await.entries.len(), 1);
        assert_eq!(store.inner.lock().await.entries[id(&next)].owners.len(), 2);
        let replay = next.clone();
        store.project(&mut next, "p", SESSION2).await;
        assert_eq!(next, replay);
    }

    #[tokio::test]
    async fn failures_are_fixed_data_free_placeholders() {
        let (_dir, store) = setup().await;
        let mut value = json!([
            {"type":"image","data":"!!!","mimeType":"image/png","secret":"discard"},
            {"type":"image","data":"","mimeType":"text/html"},
            {"type":"image","data":STANDARD.encode(b"not PNG"),"mimeType":"image/png"},
            {"type":"image","data":true,"mimeType":"image/png"},
            {"type":"image","data":"x".repeat(MAX_IMAGE.div_ceil(3)*4+1),"mimeType":"image/png"},
            {"type":"image","mediaId":"../../escape"}
        ]);
        store.project(&mut value, "p", SESSION).await;
        let reasons = [
            "invalid_image",
            "unsupported_mime",
            "invalid_image",
            "invalid_image",
            "image_too_large",
            "expired",
        ];
        for (node, reason) in value.as_array().unwrap().iter().zip(reasons) {
            assert_eq!(node, &json!({"type":"image","mediaUnavailable":reason}));
        }
        assert!(store.inner.lock().await.entries.is_empty());
    }

    #[tokio::test]
    async fn record_unique_and_decoded_byte_limits() {
        let (_dir, store) = setup().await;
        let mut value = json!([
            native(&png(1, 100)),
            native(&png(1, 100)),
            native(&png(2, 100)),
            native(&png(3, 100)),
            native(&png(4, 100)),
            native(&png(5, 100))
        ]);
        store.project(&mut value, "p", SESSION).await;
        assert_eq!(value[0], value[1]);
        assert_eq!(value[5]["mediaUnavailable"], "record_image_limit");
        let mut big = json!([
            native(&png(6, MAX_IMAGE)),
            native(&png(7, MAX_IMAGE)),
            native(&png(8, 9))
        ]);
        store.project(&mut big, "p", SESSION).await;
        assert!(big[0].get("mediaId").is_some());
        assert!(big[1].get("mediaId").is_some());
        assert_eq!(big[2]["mediaUnavailable"], "record_image_limit");
    }

    #[tokio::test]
    async fn projected_reference_replays_also_obey_record_limits() {
        let (_dir, store) = setup().await;
        let mut refs = Vec::new();
        for tag in 0..5 {
            let mut value = native(&png(tag, 9));
            store.project(&mut value, "p", SESSION).await;
            refs.push(value);
        }
        refs.insert(1, refs[0].clone());
        let mut value = Value::Array(refs);
        store.project(&mut value, "p", SESSION).await;
        assert_eq!(value[0], value[1]);
        assert!(value[4].get("mediaId").is_some());
        assert_eq!(value[5]["mediaUnavailable"], "record_image_limit");
    }

    #[tokio::test]
    async fn traversal_limits_strip_unvisited_images() {
        let (_dir, store) = setup().await;
        let mut deep = native(&png(1, 9));
        for _ in 0..MAX_DEPTH + 2 {
            deep = json!({"nested":deep});
        }
        store.project(&mut deep, "p", SESSION).await;
        assert!(!deep.to_string().contains("data"));
        let mut wide = Value::Array(
            (0..MAX_NODES + 10)
                .map(|_| json!(0))
                .chain(std::iter::once(native(&png(2, 9))))
                .collect(),
        );
        store.project(&mut wide, "p", SESSION).await;
        assert_eq!(wide.as_array().unwrap().len(), MAX_NODES - 1);
        assert!(!wide.to_string().contains("data"));
    }

    #[tokio::test]
    async fn restart_expiry_and_orphan_cleanup() {
        let (dir, store) = setup().await;
        let mut value = native(&png(1, 100));
        store.project(&mut value, "p", SESSION).await;
        let media_id = id(&value).to_owned();
        let orphan = Uuid::new_v4().to_string();
        fs::write(store.path(&orphan, "bin"), b"unfinished").unwrap();
        fs::write(store.path(&orphan, "tmp"), b"unfinished").unwrap();
        let restarted = MediaStore::new(config(dir.path())).await.unwrap();
        assert!(restarted.read(&media_id).await.is_some());
        assert!(!store.path(&orphan, "bin").exists());
        assert!(!store.path(&orphan, "tmp").exists());
        let mut meta = restarted.inner.lock().await.entries[&media_id].clone();
        meta.created_at = now() - TTL;
        restarted.write_metadata(&meta).unwrap();
        assert!(restarted.read(&media_id).await.is_none());
        assert!(!restarted.path(&media_id, "bin").exists());
        store.project(&mut value, "p", SESSION).await;
        assert_eq!(value["mediaUnavailable"], "expired");
    }

    #[tokio::test]
    async fn removed_project_and_invalid_session_cannot_read_or_create() {
        let (dir, store) = setup().await;
        let mut value = native(&png(1, 100));
        store.project(&mut value, "p", SESSION).await;
        let mut cfg = (*config(dir.path())).clone();
        cfg.projects.clear();
        let removed = MediaStore::new(Arc::new(cfg)).await.unwrap();
        assert!(removed.read(id(&value)).await.is_none());
        for (project, session) in [("missing", SESSION), ("p", "../../escape")] {
            let mut invalid = native(&png(2, 100));
            store.project(&mut invalid, project, session).await;
            assert_eq!(invalid["mediaUnavailable"], "media_quota");
        }
        for invalid in [
            "../x",
            "12345678123442348234123456789abc",
            "ABCDEF12-1234-4234-8234-123456789ABC",
        ] {
            assert!(store.read(invalid).await.is_none());
        }
    }

    #[tokio::test]
    async fn byte_quota_concurrent_writers_do_not_evict() {
        let (_dir, store) = setup().await;
        let mut tasks = Vec::new();
        for tag in 0..20 {
            let store = store.clone();
            tasks.push(tokio::spawn(async move {
                let mut value = native(&png(tag, MAX_IMAGE));
                store.project(&mut value, "p", SESSION).await;
                value
            }));
        }
        let mut ids = Vec::new();
        let mut denied = 0;
        for task in tasks {
            let value = task.await.unwrap();
            if let Some(media_id) = value["mediaId"].as_str() {
                ids.push(media_id.to_owned());
            } else {
                assert_eq!(value["mediaUnavailable"], "media_quota");
                denied += 1;
            }
        }
        assert_eq!(ids.len(), MAX_BYTES / MAX_IMAGE);
        assert_eq!(denied, 4);
        assert_eq!(store.inner.lock().await.bytes, MAX_BYTES);
        assert!(store.read(&ids[0]).await.is_some());
        assert!(store.read(&ids[ids.len() - 1]).await.is_some());
    }

    #[tokio::test]
    async fn file_quota_owner_bound_and_payload_validation() {
        let (_dir, store) = setup().await;
        let mut first = Value::Null;
        for tag in 0..=MAX_FILES {
            let mut value = native(&png(tag as u8, 9));
            store.project(&mut value, "p", SESSION).await;
            if tag == 0 {
                first = value.clone();
            }
            if tag == MAX_FILES {
                assert_eq!(value["mediaUnavailable"], "media_quota");
            }
        }
        assert_eq!(store.inner.lock().await.entries.len(), MAX_FILES);
        // Existing payload remains deduplicable even when the file quota is full.
        let mut duplicate = native(&png(0, 9));
        store.project(&mut duplicate, "p", SESSION).await;
        assert_eq!(duplicate, first);
        let media_id = id(&first).to_owned();
        for _ in 1..MAX_OWNERS {
            let mut value = native(&png(0, 9));
            store
                .project(&mut value, "p", &Uuid::new_v4().to_string())
                .await;
            assert!(value.get("mediaId").is_some());
        }
        let mut extra = native(&png(0, 9));
        store.project(&mut extra, "p", SESSION2).await;
        assert_eq!(extra["mediaUnavailable"], "media_quota");
        fs::write(store.path(&media_id, "bin"), png(99, 9)).unwrap();
        assert!(store.read(&media_id).await.is_none());
    }

    #[tokio::test]
    async fn restart_metadata_and_directory_scans_are_bounded() {
        let (dir, store) = setup().await;
        let media_id = Uuid::new_v4().to_string();
        let metadata_path = store.path(&media_id, "json");
        let mut file = create_private(&metadata_path).unwrap();
        file.write_all(&vec![b' '; MAX_METADATA + 1]).unwrap();
        drop(file);
        assert!(store.read(&media_id).await.is_none());
        assert!(MediaStore::new(config(dir.path())).await.is_err());
        fs::remove_file(metadata_path).unwrap();
        for _ in 0..=MAX_SCAN_ENTRIES {
            let orphan = Uuid::new_v4().to_string();
            create_private(&store.path(&orphan, "tmp")).unwrap();
        }
        assert!(MediaStore::new(config(dir.path())).await.is_err());
    }

    #[tokio::test]
    async fn supported_magic_and_mime_must_agree() {
        let (_dir, store) = setup().await;
        let jpeg = vec![0xff, 0xd8, 0xff, 1];
        let webp = b"RIFF1234WEBPdata".to_vec();
        for (mime, bytes) in [("image/jpeg", jpeg), ("image/webp", webp)] {
            let mut value = json!({"type":"image","data":STANDARD.encode(&bytes),"mimeType":mime});
            store.project(&mut value, "p", SESSION).await;
            assert_eq!(store.read(id(&value)).await, Some((mime.into(), bytes)));
        }
        let mut mismatch =
            json!({"type":"image","data":STANDARD.encode(png(1, 9)),"mimeType":"image/jpeg"});
        store.project(&mut mismatch, "p", SESSION).await;
        assert_eq!(mismatch["mediaUnavailable"], "invalid_image");
    }

    #[tokio::test]
    async fn cancelled_waiter_has_no_reservation_or_partial_files() {
        let (_dir, store) = setup().await;
        let guard = store.inner.lock().await;
        let other = store.clone();
        let pending = tokio::spawn(async move {
            let mut value = native(&png(1, 100));
            other.project(&mut value, "p", SESSION).await;
        });
        tokio::task::yield_now().await;
        pending.abort();
        assert!(pending.await.unwrap_err().is_cancelled());
        assert!(guard.entries.is_empty());
        assert_eq!(fs::read_dir(&store.root).unwrap().count(), 0);
        drop(guard);
        let mut value = native(&png(1, 100));
        store.project(&mut value, "p", SESSION).await;
        assert!(store.read(id(&value)).await.is_some());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn private_modes_and_symlinks_are_rejected() {
        use std::os::unix::fs::{symlink, PermissionsExt};
        let (dir, store) = setup().await;
        let mut value = native(&png(1, 100));
        store.project(&mut value, "p", SESSION).await;
        assert_eq!(
            fs::metadata(&store.root).unwrap().permissions().mode() & 0o777,
            0o700
        );
        for extension in ["bin", "json"] {
            assert_eq!(
                fs::metadata(store.path(id(&value), extension))
                    .unwrap()
                    .permissions()
                    .mode()
                    & 0o777,
                0o600
            );
        }
        let binary = store.path(id(&value), "bin");
        fs::remove_file(&binary).unwrap();
        let outside = dir.path().join("outside");
        fs::write(&outside, png(1, 100)).unwrap();
        symlink(&outside, &binary).unwrap();
        assert!(store.read(id(&value)).await.is_none());
        assert!(MediaStore::new(config(dir.path())).await.is_err());
        let other = tempfile::tempdir().unwrap();
        symlink(dir.path(), other.path().join("media")).unwrap();
        assert!(MediaStore::new(config(other.path())).await.is_err());
    }
}
