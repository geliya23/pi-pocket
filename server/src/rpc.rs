use crate::{
    config::{private_dir, Config, Result, MAX_FRAME, MAX_IMAGE},
    storage::{self, Frame},
};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use std::{
    collections::{HashSet, VecDeque},
    path::PathBuf,
    process::Stdio,
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        Arc,
    },
    time::Instant,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, BufReader},
    process::Command,
    sync::{broadcast, mpsc, oneshot, Mutex},
};

const REPLAY_BYTES: usize = 2 * 1024 * 1024;
const REPLAY_COUNT: usize = 256;
const SEQUENCE_BLOCK: u64 = 65_536;
const MAX_SEQUENCE: u64 = 9_007_199_254_740_991;
#[derive(Default)]
struct Replay {
    entries: VecDeque<(u64, usize, Arc<Value>)>,
    bytes: usize,
}
pub struct Active {
    pub id: String,
    pub project: String,
    pub opened_at: String,
    pub seq: AtomicU64,
    pub settled: AtomicBool,
    observed_settled: AtomicBool,
    sequence_path: PathBuf,
    sequence_reserved: AtomicU64,
    pub exited: AtomicBool,
    pub startup_ready: AtomicBool,
    pub viewers: AtomicUsize,
    pub touched: Mutex<Instant>,
    pub live: broadcast::Sender<Arc<Value>>,
    replay: Mutex<Replay>,
    pending_work: Mutex<HashSet<String>>,
    tx: mpsc::Sender<Outgoing>,
    stop: Mutex<Option<oneshot::Sender<()>>>,
    journal: Mutex<Journal>,
}
struct Journal {
    path: PathBuf,
    bytes: usize,
}
struct Outgoing {
    id: String,
    record: Value,
    attachments: Vec<String>,
}
pub struct Manager {
    pub config: Arc<Config>,
    pub active: Mutex<Option<Arc<Active>>>,
    switch: Mutex<()>,
    pub pi_version: String,
    pub draining: AtomicBool,
}
impl Manager {
    pub async fn new(config: Arc<Config>) -> Result<Arc<Self>> {
        let mut child = Command::new(&config.pi_command)
            .arg("--version")
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()?;
        let stdout = child.stdout.take().ok_or("missing Pi version stdout")?;
        let mut bytes = Vec::new();
        tokio::time::timeout(std::time::Duration::from_secs(15), async {
            stdout.take(4096).read_to_end(&mut bytes).await?;
            if !child.wait().await?.success() {
                return Err(std::io::Error::other("Pi version check failed"));
            }
            Ok::<_, std::io::Error>(())
        })
        .await??;
        let text = String::from_utf8(bytes)?;
        let version = text
            .split_whitespace()
            .find_map(|part| semver::Version::parse(part.trim_start_matches('v')).ok())
            .ok_or("Pi did not report a semantic version")?;
        if version < semver::Version::new(1, 8, 0) {
            return Err("Pi >=1.8.0 is required".into());
        }
        Ok(Arc::new(Self {
            config,
            active: Mutex::new(None),
            switch: Mutex::new(()),
            pi_version: version.to_string(),
            draining: AtomicBool::new(false),
        }))
    }
    pub async fn blocked(&self) -> bool {
        self.draining.load(Ordering::SeqCst)
            || tokio::fs::try_exists(self.config.state_dir.join("updates/block-work"))
                .await
                .unwrap_or(true)
    }
    pub async fn open(
        self: &Arc<Self>,
        project: &str,
        resume: Option<&str>,
    ) -> Result<Arc<Active>> {
        self.open_kind(project, resume, false).await
    }
    pub async fn probe(self: &Arc<Self>) -> bool {
        if let Some(active) = self.active.lock().await.clone() {
            if !active.exited.load(Ordering::SeqCst) {
                return active.startup_ready.load(Ordering::SeqCst);
            }
        }
        let Some(project) = self.config.projects.first() else {
            return false;
        };
        self.open_kind(&project.id, None, true).await.is_ok()
    }
    async fn open_kind(
        self: &Arc<Self>,
        project: &str,
        resume: Option<&str>,
        probe: bool,
    ) -> Result<Arc<Active>> {
        let _switch = self.switch.lock().await;
        if !probe && self.blocked().await {
            return Err("updating: new work is disabled".into());
        }
        let configured = self.config.project(project).ok_or("unknown project")?;
        let old = self.active.lock().await.clone();
        if let Some(ref active) = old {
            if !active.exited.load(Ordering::SeqCst) {
                if active.project == project && resume == Some(active.id.as_str()) {
                    return Ok(active.clone());
                }
                if !active.settled.load(Ordering::SeqCst) {
                    return Err("busy: an active task cannot be switched".into());
                }
                if let Some(stop) = active.stop.lock().await.take() {
                    let _ = stop.send(());
                }
                for _ in 0..100 {
                    if active.exited.load(Ordering::SeqCst) {
                        break;
                    }
                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                }
                if !active.exited.load(Ordering::SeqCst) {
                    return Err("busy: previous Pi process is still stopping".into());
                }
            }
        }
        private_dir(&self.config.sessions_dir(project)).await?;
        let (id, path) = match resume {
            Some(id) => {
                let s = storage::locate(&self.config, id)
                    .await?
                    .ok_or("unknown session")?;
                if s.project != project {
                    return Err("session belongs to another project".into());
                }
                (s.id, s.path)
            }
            None => {
                let id = uuid::Uuid::new_v4().to_string();
                let path = self
                    .config
                    .sessions_dir(project)
                    .join(format!("{id}.jsonl"));
                (id, path)
            }
        };
        let sequence_path = self.config.sessions_dir(project).join(format!("{id}.seq"));
        let initial_sequence = match tokio::fs::read_to_string(&sequence_path).await {
            Ok(raw) if raw.len() <= 32 => raw.trim().parse::<u64>()?,
            Ok(_) => return Err("invalid sequence reservation".into()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => 0,
            Err(error) => return Err(error.into()),
        };
        let reserved = reserve_sequence(&sequence_path, initial_sequence).await?;
        let mut child = Command::new(&self.config.pi_command)
            .args(["--mode", "rpc", "--session-dir"])
            .arg(self.config.sessions_dir(project))
            .arg("--session")
            .arg(path)
            .current_dir(&configured.path)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(false)
            .spawn()?;
        let stdin = child.stdin.take().ok_or("Pi stdin unavailable")?;
        let stdout = child.stdout.take().ok_or("Pi stdout unavailable")?;
        let stderr = child.stderr.take().ok_or("Pi stderr unavailable")?;
        let (tx, rx) = mpsc::channel(8);
        let (live, _) = broadcast::channel(8);
        let (stop, mut stopping) = oneshot::channel();
        let journal_path = self.config.state_dir.join("bridge.events");
        let _ = tokio::fs::remove_file(&journal_path).await;
        let active = Arc::new(Active {
            id,
            project: project.into(),
            opened_at: chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true),
            seq: AtomicU64::new(initial_sequence),
            settled: AtomicBool::new(false),
            observed_settled: AtomicBool::new(false),
            sequence_path,
            sequence_reserved: AtomicU64::new(reserved),
            exited: AtomicBool::new(false),
            startup_ready: AtomicBool::new(false),
            viewers: AtomicUsize::new(0),
            touched: Mutex::new(Instant::now()),
            live,
            replay: Mutex::new(Replay::default()),
            pending_work: Mutex::new(HashSet::new()),
            tx,
            stop: Mutex::new(Some(stop)),
            journal: Mutex::new(Journal {
                path: journal_path,
                bytes: 0,
            }),
        });
        *self.active.lock().await = Some(active.clone());
        let writer_active = active.clone();
        let config = self.config.clone();
        tokio::spawn(async move {
            write_loop(stdin, rx, &config, &writer_active).await;
        });
        let reader_active = active.clone();
        let (ready_tx, ready_rx) = oneshot::channel();
        let startup_id = format!("bridge-startup-{}", uuid::Uuid::new_v4());
        let read_startup = startup_id.clone();
        tokio::spawn(async move {
            read_loop(stdout, &reader_active, &read_startup, ready_tx).await;
        });
        // Never log raw stderr: extensions/providers may print credentials or prompt content.
        tokio::spawn(async move {
            let mut input = BufReader::new(stderr);
            loop {
                match storage::frame(&mut input, 4096).await {
                    Ok(Frame::Eof) | Err(_) => break,
                    _ => {}
                }
            }
        });
        let wait_active = active.clone();
        tokio::spawn(async move {
            let status = tokio::select! {
                status = child.wait() => status,
                _ = &mut stopping => {
                    // The only callers signal after verified agent_settled, never a running task.
                    let _ = child.start_kill(); child.wait().await
                }
            };
            wait_active.exited.store(true, Ordering::SeqCst);
            wait_active.settled.store(true, Ordering::SeqCst);
            wait_active
                .emit(json!({"type":"process_exited","code":status.ok().and_then(|s|s.code())}))
                .await;
        });
        active
            .tx
            .send(Outgoing {
                id: startup_id,
                record: json!({"type":"get_state"}),
                attachments: vec![],
            })
            .await
            .map_err(|_| "Pi writer unavailable")?;
        match tokio::time::timeout(std::time::Duration::from_secs(30), ready_rx).await {
            Ok(Ok(true)) => {
                active.startup_ready.store(true, Ordering::SeqCst);
                Ok(active)
            }
            _ => {
                // A startup handshake failure has never accepted client work, so stopping is safe.
                if let Some(stop) = active.stop.lock().await.take() {
                    let _ = stop.send(());
                }
                Err("Pi get_state startup handshake failed".into())
            }
        }
    }
    pub async fn send_command(
        &self,
        active: &Active,
        id: String,
        record: Value,
        attachments: Vec<String>,
    ) -> Result<()> {
        let _guard = self.switch.lock().await;
        if self.draining.load(Ordering::SeqCst) {
            return Err("busy: service is draining".into());
        }
        if self.active.lock().await.as_ref().is_none_or(|current| {
            current.id != active.id || !current.startup_ready.load(Ordering::SeqCst)
        }) {
            return Err("session is no longer active".into());
        }
        active.command(&self.config, id, record, attachments).await
    }
    pub async fn quiesce(&self) -> bool {
        let _guard = self.switch.lock().await;
        self.blocked().await && self.idle().await
    }
    pub async fn idle(&self) -> bool {
        let active = self.active.lock().await;
        active
            .as_ref()
            .is_none_or(|a| a.exited.load(Ordering::SeqCst) || a.settled.load(Ordering::SeqCst))
    }
    pub async fn shutdown_if_idle(&self) -> bool {
        let _guard = self.switch.lock().await;
        if !self.idle().await {
            return false;
        }
        let active = self.active.lock().await.clone();
        if let Some(active) = active {
            if let Some(stop) = active.stop.lock().await.take() {
                let _ = stop.send(());
            }
            while !active.exited.load(Ordering::SeqCst) {
                tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            }
        }
        true
    }
    pub async fn idle_tick(&self) {
        let _guard = self.switch.lock().await;
        if let Some(active) = self.active.lock().await.as_ref() {
            if !active.exited.load(Ordering::SeqCst)
                && active.settled.load(Ordering::SeqCst)
                && active.viewers.load(Ordering::SeqCst) == 0
                && active.touched.lock().await.elapsed().as_secs()
                    >= self.config.idle_timeout_seconds
            {
                if let Some(stop) = active.stop.lock().await.take() {
                    let _ = stop.send(());
                }
            }
        }
    }
}
impl Active {
    pub async fn emit(&self, mut value: Value) {
        // One lock orders allocation, replay and broadcast across stdout/error/exit producers.
        let mut replay = self.replay.lock().await;
        let current = self.seq.load(Ordering::SeqCst);
        if current >= self.sequence_reserved.load(Ordering::SeqCst) {
            match reserve_sequence(&self.sequence_path, current).await {
                Ok(reserved) => self.sequence_reserved.store(reserved, Ordering::SeqCst),
                Err(_) => {
                    let _ = self.live.send(Arc::new(
                        json!({"type":"resync_required","sessionId":self.id,"seq":current}),
                    ));
                    return;
                }
            }
        }
        let seq = current + 1;
        self.seq.store(seq, Ordering::SeqCst);
        if value["type"] == "rpc" {
            value["settled"] = json!(self.settled.load(Ordering::SeqCst));
        }
        value["seq"] = json!(seq);
        value["sessionId"] = json!(self.id);
        let len = serde_json::to_vec(&value)
            .map(|v| v.len())
            .unwrap_or(MAX_FRAME);
        let value = Arc::new(value);
        replay.bytes += len;
        replay.entries.push_back((seq, len, value.clone()));
        while replay.bytes > REPLAY_BYTES || replay.entries.len() > REPLAY_COUNT {
            if let Some((_, bytes, _)) = replay.entries.pop_front() {
                replay.bytes -= bytes;
            }
        }
        let _ = self.live.send(value.clone());
        let mut journal = self.journal.lock().await;
        if journal.bytes + len > REPLAY_BYTES {
            let _ = tokio::fs::rename(
                &journal.path,
                journal.path.with_extension("events.previous"),
            )
            .await;
            journal.bytes = 0;
        }
        if let Ok(mut file) = tokio::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&journal.path)
            .await
        {
            if let Ok(mut raw) = serde_json::to_vec(value.as_ref()) {
                raw.push(b'\n');
                if file.write_all(&raw).await.is_ok() {
                    journal.bytes += raw.len();
                }
            }
        }
    }
    pub async fn replay(&self, since: u64) -> Option<Vec<Arc<Value>>> {
        let replay = self.replay.lock().await;
        let seq = self.seq.load(Ordering::SeqCst);
        if since > seq
            || replay
                .entries
                .front()
                .is_some_and(|v| since.saturating_add(1) < v.0)
            || (replay.entries.is_empty() && since != seq)
        {
            return None;
        }
        Some(
            replay
                .entries
                .iter()
                .filter(|v| v.0 > since)
                .map(|v| v.2.clone())
                .collect(),
        )
    }
    pub async fn command(
        &self,
        config: &Config,
        id: String,
        mut record: Value,
        attachments: Vec<String>,
    ) -> Result<()> {
        if self.exited.load(Ordering::SeqCst) {
            return Err("Pi process exited; reopen session".into());
        }
        if id.is_empty() || id.len() > 128 || id.starts_with("bridge-") {
            return Err("invalid command id".into());
        }
        let object = record.as_object_mut().ok_or("record must be an object")?;
        let kind = object
            .get("type")
            .and_then(Value::as_str)
            .ok_or("missing RPC type")?
            .to_string();
        let allowed = [
            "prompt",
            "steer",
            "follow_up",
            "abort",
            "get_state",
            "get_available_models",
            "set_model",
            "set_thinking_level",
            "get_session_stats",
            "set_session_name",
            "get_commands",
            "compact",
            "clear_queue",
        ];
        if !allowed.contains(&kind.as_str()) {
            return Err("unsupported RPC type".into());
        }
        if serde_json::to_vec(object)?.len() > 256 * 1024 {
            return Err("RPC too large".into());
        }
        let work = matches!(kind.as_str(), "prompt" | "steer" | "follow_up" | "compact");
        if work
            && tokio::fs::try_exists(config.state_dir.join("updates/block-work"))
                .await
                .unwrap_or(true)
        {
            return Err("updating: new work is disabled".into());
        }
        if matches!(kind.as_str(), "prompt" | "steer" | "follow_up")
            && object.get("message").and_then(Value::as_str).is_none()
        {
            return Err("message must be text".into());
        }
        if !attachments.is_empty() && !matches!(kind.as_str(), "prompt" | "steer" | "follow_up") {
            return Err("attachments require a prompt command".into());
        }
        if attachments.len() > 4
            || attachments
                .iter()
                .any(|id| uuid::Uuid::parse_str(id).is_err())
        {
            return Err("invalid attachment identifiers".into());
        }
        // Validate attachment existence before changing lifecycle state.
        let mut total = 0;
        for id in &attachments {
            total += tokio::fs::metadata(config.state_dir.join("attachments").join(id))
                .await?
                .len();
        }
        if total > MAX_IMAGE as u64 {
            return Err("combined attachments exceed 4 MiB".into());
        }
        object.remove("attachmentIds");
        object.remove("sessionId");
        object.remove("images");
        object.remove("id");
        let permit = self
            .tx
            .try_reserve()
            .map_err(|_| "RPC queue full; acceptance is not implied")?;
        if work {
            let mut pending = self.pending_work.lock().await;
            if pending.len() >= 64 || !pending.insert(id.clone()) {
                return Err("too many pending work commands or duplicate id".into());
            }
            self.observed_settled.store(false, Ordering::SeqCst);
            self.settled.store(false, Ordering::SeqCst);
        }
        *self.touched.lock().await = Instant::now();
        permit.send(Outgoing {
            id,
            record,
            attachments,
        });
        Ok(())
    }
}
async fn write_loop(
    mut stdin: tokio::process::ChildStdin,
    mut rx: mpsc::Receiver<Outgoing>,
    config: &Config,
    active: &Active,
) {
    loop {
        let next = tokio::select! {
            item = rx.recv() => item,
            _ = tokio::time::sleep(std::time::Duration::from_secs(1)) => {
                if active.exited.load(Ordering::SeqCst) { break; }
                continue;
            }
        };
        let Some(mut item) = next else {
            break;
        };
        let result: Result<()> = async {
            let mut images = Vec::new();
            for id in &item.attachments {
                let raw = tokio::fs::read(config.state_dir.join("attachments").join(id)).await?;
                if raw.len() > MAX_IMAGE {
                    return Err("attachment too large".into());
                }
                let mime = image_mime(&raw).ok_or("invalid image")?;
                images.push(json!({"type":"image","data":STANDARD.encode(raw),"mimeType":mime}));
            }
            item.record["id"] = json!(item.id);
            if !images.is_empty() {
                item.record["images"] = json!(images);
            }
            let mut raw = serde_json::to_vec(&item.record)?;
            raw.push(b'\n');
            stdin.write_all(&raw).await?;
            stdin.flush().await?;
            Ok(())
        }
        .await;
        if result.is_err() {
            active.pending_work.lock().await.remove(&item.id);
            active.emit(json!({"type":"rpc","record":{"type":"response","command":item.record["type"],"id":item.id,"success":false,"uncertain":true,"error":"bridge could not write command; acceptance is uncertain"}})).await;
            // A get_state response resolves uncertain lifecycle state, not a retry of client work.
            let probe =
                json!({"type":"get_state","id":format!("bridge-state-{}",uuid::Uuid::new_v4())});
            if let Ok(mut raw) = serde_json::to_vec(&probe) {
                raw.push(b'\n');
                let _ = stdin.write_all(&raw).await;
            }
        }
    }
}
async fn read_loop(
    stdout: tokio::process::ChildStdout,
    active: &Active,
    startup: &str,
    ready: oneshot::Sender<bool>,
) {
    let mut reader = BufReader::with_capacity(16 * 1024, stdout);
    let mut ready = Some(ready);
    loop {
        match storage::frame(&mut reader, MAX_FRAME).await {
            Ok(Frame::Eof) | Err(_) => break,
            Ok(Frame::Oversized) => {
                active.emit(json!({"type":"resync_required"})).await;
            }
            Ok(Frame::Data(raw)) => {
                let Ok(record) = serde_json::from_slice::<Value>(&raw) else {
                    active.emit(json!({"type":"resync_required"})).await;
                    continue;
                };
                let kind = record.get("type").and_then(Value::as_str).unwrap_or("");
                if kind == "agent_settled" {
                    let pending = active.pending_work.lock().await;
                    active.observed_settled.store(true, Ordering::SeqCst);
                    if pending.is_empty() {
                        active.settled.store(true, Ordering::SeqCst);
                        *active.touched.lock().await = Instant::now();
                    }
                }
                if matches!(
                    kind,
                    "agent_start" | "turn_start" | "auto_compaction_start" | "auto_retry_start"
                ) {
                    let _pending = active.pending_work.lock().await;
                    active.observed_settled.store(false, Ordering::SeqCst);
                    active.settled.store(false, Ordering::SeqCst);
                }
                let id = record.get("id").and_then(Value::as_str).unwrap_or("");
                if kind == "response" {
                    let mut pending = active.pending_work.lock().await;
                    let removed = pending.remove(id);
                    // A settlement seen before this acceptance could belong to older work.
                    // Resolve that ambiguity through a correlated state read, never a brief idle gap.
                    if removed
                        && (pending.is_empty() && active.observed_settled.load(Ordering::SeqCst)
                            || record.get("success").and_then(Value::as_bool) == Some(false))
                    {
                        let _ = active.tx.try_send(Outgoing {
                            id: format!("bridge-state-{}", uuid::Uuid::new_v4()),
                            record: json!({"type":"get_state"}),
                            attachments: vec![],
                        });
                    }
                }
                if kind == "response" && (id == startup || id.starts_with("bridge-state-")) {
                    let ok = record.get("success").and_then(Value::as_bool) == Some(true);
                    if ok {
                        let state = &record["data"];
                        let settled = state["isStreaming"].as_bool() == Some(false)
                            && !state["isCompacting"].as_bool().unwrap_or(false)
                            && state["pendingMessageCount"].as_u64().unwrap_or(0) == 0
                            && state["steeringMessages"]
                                .as_array()
                                .is_none_or(|a| a.is_empty())
                            && state["followUpMessages"]
                                .as_array()
                                .is_none_or(|a| a.is_empty());
                        let pending = active.pending_work.lock().await;
                        active.observed_settled.store(settled, Ordering::SeqCst);
                        active
                            .settled
                            .store(settled && pending.is_empty(), Ordering::SeqCst);
                    }
                    if id == startup {
                        if let Some(tx) = ready.take() {
                            let _ = tx.send(ok);
                        }
                        continue;
                    }
                    // Recovery state is observable with the authoritative outer settled flag.
                }
                active.emit(json!({"type":"rpc","record":record})).await;
            }
        }
    }
}
async fn reserve_sequence(path: &std::path::Path, current: u64) -> Result<u64> {
    let reserved = current
        .checked_add(SEQUENCE_BLOCK)
        .filter(|value| *value <= MAX_SEQUENCE)
        .ok_or("sequence space exhausted")?;
    crate::update::atomic_bytes(path, reserved.to_string().as_bytes()).await?;
    Ok(reserved)
}

pub fn image_mime(data: &[u8]) -> Option<&'static str> {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn concurrent_emit_is_monotonic_and_restart_reservations_skip() {
        let dir = tempfile::tempdir().unwrap();
        let sequence_path = dir.path().join("session.seq");
        let reserved = reserve_sequence(&sequence_path, 0).await.unwrap();
        let (live, mut receiver) = broadcast::channel(64);
        let (tx, _rx) = mpsc::channel(8);
        let active = Arc::new(Active {
            id: "session".into(),
            project: "test".into(),
            opened_at: "2026-01-01T00:00:00.000Z".into(),
            seq: AtomicU64::new(0),
            settled: AtomicBool::new(true),
            observed_settled: AtomicBool::new(true),
            sequence_path: sequence_path.clone(),
            sequence_reserved: AtomicU64::new(reserved),
            exited: AtomicBool::new(false),
            startup_ready: AtomicBool::new(true),
            viewers: AtomicUsize::new(0),
            touched: Mutex::new(Instant::now()),
            live,
            replay: Mutex::new(Replay::default()),
            pending_work: Mutex::new(HashSet::new()),
            tx,
            stop: Mutex::new(None),
            journal: Mutex::new(Journal {
                path: dir.path().join("bridge.events"),
                bytes: 0,
            }),
        });
        let mut tasks = Vec::new();
        for i in 0..32 {
            let active = active.clone();
            tasks.push(tokio::spawn(async move {
                active
                    .emit(json!({"type":"rpc","record":{"type":"test","i":i}}))
                    .await;
            }));
        }
        for task in tasks {
            task.await.unwrap();
        }
        for expected in 1..=32 {
            let event = receiver.recv().await.unwrap();
            assert_eq!(event["seq"].as_u64(), Some(expected));
            assert_eq!(event["settled"], true);
        }
        let replay = active.replay(0).await.unwrap();
        assert_eq!(replay.len(), 32);
        for (index, event) in replay.iter().enumerate() {
            assert_eq!(event["seq"].as_u64(), Some(index as u64 + 1));
        }
        let persisted: u64 = tokio::fs::read_to_string(&sequence_path)
            .await
            .unwrap()
            .parse()
            .unwrap();
        assert_eq!(persisted, SEQUENCE_BLOCK);
        assert!(persisted > active.seq.load(Ordering::SeqCst));
        assert_eq!(
            reserve_sequence(&sequence_path, persisted).await.unwrap(),
            2 * SEQUENCE_BLOCK
        );
        assert!(reserve_sequence(&sequence_path, MAX_SEQUENCE)
            .await
            .is_err());
    }
}
