use crate::{
    config::{private_dir, Config, Result, MAX_IMAGE},
    extension_ui::{self as ui, Bridge as UiBridge, Pending as UiPending},
    media::{MediaStore, MAX_NATIVE_FRAME},
    storage::{self, Frame},
};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet, VecDeque},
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
    sync::{broadcast, mpsc, oneshot, Mutex, Semaphore},
};

const MAX_INTERNAL_REPLY: usize = 64 * 1024;
struct InternalProbe {
    command: &'static str,
    reply: oneshot::Sender<std::result::Result<Value, ()>>,
}
struct InternalProbes {
    slots: Semaphore,
    // Synchronous, short-held lock permits cancellation-safe removal from Drop.
    pending: std::sync::Mutex<HashMap<String, InternalProbe>>,
}
impl Default for InternalProbes {
    fn default() -> Self {
        Self {
            slots: Semaphore::new(4),
            pending: std::sync::Mutex::new(HashMap::new()),
        }
    }
}
struct ProbeGuard<'a> {
    probes: &'a InternalProbes,
    id: &'a str,
}
impl Drop for ProbeGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut pending) = self.probes.pending.lock() {
            pending.remove(self.id);
        }
    }
}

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
    media: Option<Arc<MediaStore>>,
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
    pub history_generation: String,
    internal_probes: InternalProbes,
    pending_ui: Mutex<UiBridge>,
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
    pub media: Arc<MediaStore>,
    pub active: Mutex<Option<Arc<Active>>>,
    switch: Mutex<()>,
    pub pi_version: String,
    pub draining: AtomicBool,
}
impl Manager {
    #[cfg(test)]
    pub(crate) fn history_test_manager(config: Arc<Config>, media: Arc<MediaStore>) -> Self {
        Self {
            config,
            media,
            active: Mutex::new(None),
            switch: Mutex::new(()),
            pi_version: "1.8.0".into(),
            draining: AtomicBool::new(false),
        }
    }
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
        let media = MediaStore::new(config.clone()).await?;
        Ok(Arc::new(Self {
            config,
            media,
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
            media: Some(self.media.clone()),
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
            history_generation: uuid::Uuid::new_v4().to_string(),
            internal_probes: InternalProbes::default(),
            pending_ui: Mutex::new(UiBridge::default()),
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
            wait_active.fail_history_probes();
            wait_active.settled.store(true, Ordering::SeqCst);
            wait_active.clear_ui().await;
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
            active.expire_ui(ui::now_ms()).await;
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
    /// Read-only server-owned RPC. Never enters client command correlation or replay.
    pub async fn history_probe(&self, kind: &str, since: Option<&str>) -> Result<Value> {
        let command = match (kind, since) {
            ("get_entries", Some(id)) if !id.is_empty() && id.len() <= 256 => "get_entries",
            ("get_session_stats", None) => "get_session_stats",
            _ => return Err("invalid internal history probe".into()),
        };
        if self.exited.load(Ordering::SeqCst) || !self.startup_ready.load(Ordering::SeqCst) {
            return Err("history probe unavailable".into());
        }
        let _slot = self
            .internal_probes
            .slots
            .try_acquire()
            .map_err(|_| "history probe busy")?;
        let permit = self
            .tx
            .try_reserve()
            .map_err(|_| "history probe queue full")?;
        let id = format!("bridge-history-{}", uuid::Uuid::new_v4());
        let (tx, rx) = oneshot::channel();
        self.internal_probes
            .pending
            .lock()
            .map_err(|_| "history probe unavailable")?
            .insert(id.clone(), InternalProbe { command, reply: tx });
        let _cleanup = ProbeGuard {
            probes: &self.internal_probes,
            id: &id,
        };
        let mut record = json!({"type":command});
        if let Some(since) = since {
            record["since"] = json!(since);
        }
        permit.send(Outgoing {
            id: id.clone(),
            record,
            attachments: vec![],
        });
        match tokio::time::timeout(std::time::Duration::from_secs(5), rx).await {
            Ok(Ok(Ok(data))) => Ok(data),
            _ => Err("history probe unavailable".into()),
        }
    }
    fn history_response(&self, record: &Value, bytes: usize) -> bool {
        let Some(id) = record
            .get("id")
            .and_then(Value::as_str)
            .filter(|id| id.starts_with("bridge-history-"))
        else {
            return false;
        };
        // Swallow late/unknown internal IDs too: Android must never observe these receipts.
        if let Ok(mut pending) = self.internal_probes.pending.lock() {
            if let Some(probe) = pending.remove(id) {
                let valid = bytes <= MAX_INTERNAL_REPLY
                    && record["type"] == "response"
                    && record["command"] == probe.command
                    && record["success"] == true
                    && record["data"].is_object();
                let result = if valid {
                    Ok(record["data"].clone())
                } else {
                    Err(())
                };
                let _ = probe.reply.send(result);
            }
        }
        true
    }
    fn fail_history_probe(&self, id: &str) -> bool {
        if !id.starts_with("bridge-history-") {
            return false;
        }
        if let Ok(mut pending) = self.internal_probes.pending.lock() {
            if let Some(probe) = pending.remove(id) {
                let _ = probe.reply.send(Err(()));
            }
        }
        true
    }
    fn fail_history_probes(&self) {
        if let Ok(mut pending) = self.internal_probes.pending.lock() {
            for (_, probe) in pending.drain() {
                let _ = probe.reply.send(Err(()));
            }
        }
    }

    // UI lifecycle uses its own lock, never pending_work/settled. Keep it through emit so
    // snapshots and request/resolution ordering cannot resurrect a just-resolved dialog.
    async fn ui_resolved(&self, state: &mut UiBridge, id: &str, status: &'static str) {
        state.remember(id, status);
        self.emit(json!({"type":"extension_ui_resolved","requestId":id,"status":status}))
            .await;
    }
    fn queue_ui(&self, record: Value) -> bool {
        let Ok(permit) = self.tx.try_reserve() else {
            return false;
        };
        let id = record["id"].as_str().unwrap_or("").to_string();
        permit.send(Outgoing {
            id,
            record,
            attachments: vec![],
        });
        true
    }
    async fn cancel_ui(&self, id: &str) {
        if !self.queue_ui(ui::cancel(id)) {
            self.emit(json!({"type":"resync_required"})).await;
        }
    }
    async fn ui_request(&self, raw: &Value) {
        let projected = ui::sanitize(raw, ui::now_ms());
        let is_dialog = raw["method"].as_str().is_some_and(ui::dialog);
        if !is_dialog {
            if let Some(record) = projected {
                let mut state = self.pending_ui.lock().await;
                state.present(&record);
                self.emit(json!({"type":"rpc","record":record})).await;
            }
            return;
        }
        let Some(id) = ui::request_id(raw) else {
            return;
        };
        let mut state = self.pending_ui.lock().await;
        // A repeated stdout frame must not cancel or replace the original pending dialog.
        if state.pending.contains_key(id) {
            return;
        }
        let bytes = projected
            .as_ref()
            .and_then(|v| serde_json::to_vec(v).ok())
            .map(|v| v.len());
        let unavailable = projected.is_none()
            || state.seen(id)
            || self.exited.load(Ordering::SeqCst)
            || state.pending.len() >= ui::MAX_PENDING
            || bytes.is_none_or(|n| state.bytes.saturating_add(n) > ui::MAX_BYTES);
        if unavailable {
            state.remove(id);
            self.cancel_ui(id).await;
            self.ui_resolved(&mut state, id, "unavailable").await;
            return;
        }
        let record = projected.unwrap();
        let bytes = bytes.unwrap();
        if record["expiresAt"].as_u64().unwrap_or(0) <= ui::now_ms() {
            self.cancel_ui(id).await;
            self.ui_resolved(&mut state, id, "expired").await;
            return;
        }
        state.bytes += bytes;
        state.pending.insert(
            id.into(),
            UiPending {
                record: record.clone(),
                bytes,
            },
        );
        self.emit(json!({"type":"rpc","record":record})).await;
    }
    pub async fn expire_ui(&self, now: u64) {
        let mut state = self.pending_ui.lock().await;
        let ids = state
            .pending
            .iter()
            .filter(|(_, item)| item.record["expiresAt"].as_u64().unwrap_or(0) <= now)
            .map(|(id, _)| id.clone())
            .collect::<Vec<_>>();
        for id in ids {
            state.remove(&id);
            self.cancel_ui(&id).await;
            self.ui_resolved(&mut state, &id, "expired").await;
        }
    }
    async fn clear_ui(&self) {
        let mut state = self.pending_ui.lock().await;
        let ids = state.pending.keys().cloned().collect::<Vec<_>>();
        for id in ids {
            state.remove(&id);
            self.ui_resolved(&mut state, &id, "unavailable").await;
        }
    }
    pub async fn ui_snapshot(&self) -> Value {
        self.expire_ui(ui::now_ms()).await;
        self.pending_ui.lock().await.snapshot(&self.id)
    }
    pub async fn ui_response(&self, envelope: &Value) -> bool {
        let Some((_, id, payload)) = ui::envelope(envelope) else {
            return false;
        };
        self.expire_ui(ui::now_ms()).await;
        let mut state = self.pending_ui.lock().await;
        if self.exited.load(Ordering::SeqCst) {
            return false;
        }
        let Some(item) = state.pending.get(id) else {
            return false;
        };
        if item.record["expiresAt"].as_u64().unwrap_or(0) <= ui::now_ms() {
            drop(state);
            self.expire_ui(ui::now_ms()).await;
            return false;
        }
        let Some(mut response) = ui::response(&item.record, payload) else {
            return false;
        };
        // Validate + reserve + remove while locked: two sockets can never both win.
        let Ok(permit) = self.tx.try_reserve() else {
            return false;
        };
        response["type"] = json!("extension_ui_response");
        response["id"] = json!(id);
        state.remove(id);
        permit.send(Outgoing {
            id: id.into(),
            record: response,
            attachments: vec![],
        });
        self.ui_resolved(&mut state, id, "answered").await;
        true // Accepted to bridge queue only, not proof that a Pi callback completed.
    }
    async fn ui_write_failed(&self, id: &str) {
        let mut state = self.pending_ui.lock().await;
        state.remove(id);
        self.ui_resolved(&mut state, id, "unavailable").await;
        self.emit(json!({"type":"resync_required"})).await;
    }
    pub async fn emit(&self, mut value: Value) {
        // One lock orders allocation, replay and broadcast across stdout/error/exit producers.
        let mut replay = self.replay.lock().await;
        // Never retain native base64 in replay, broadcast or journal. Project while
        // holding the order lock so a concurrent exit/error cannot overtake it.
        if let Some(media) = &self.media {
            media.project(&mut value, &self.project, &self.id).await;
        }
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
        let mut len = serde_json::to_vec(&value)
            .map(|v| v.len())
            .unwrap_or(usize::MAX);
        if len > 512 * 1024 {
            // A pathological native record must not create an automatic resync
            // loop. Preserve the authoritative lifecycle but admit no raw body.
            value = json!({"type":"rpc","sessionId":self.id,"seq":seq,
                "settled":self.settled.load(Ordering::SeqCst),
                "record":{"type":"bridge_incomplete","reason":"record_too_large"}});
            len = serde_json::to_vec(&value).map(|v| v.len()).unwrap_or(0);
        }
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
            "get_available_thinking_levels",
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
            if active.fail_history_probe(&item.id) {
                continue;
            }
            if item.record["type"] == "extension_ui_response" {
                active.ui_write_failed(&item.id).await;
                continue; // Never fabricate an ordinary command receipt for a UI response.
            }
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
        match storage::frame(&mut reader, MAX_NATIVE_FRAME).await {
            Ok(Frame::Eof) | Err(_) => break,
            Ok(Frame::Oversized) => {
                active.fail_history_probes();
                // frame drains through LF; later lifecycle events stay readable.
                // Do not loop automatic history resync on pathological records.
                active.emit(json!({"type":"rpc","record":{"type":"bridge_incomplete","reason":"record_too_large"}})).await;
            }
            Ok(Frame::Data(raw)) => {
                let Ok(mut record) = serde_json::from_slice::<Value>(&raw) else {
                    active.fail_history_probes();
                    active.emit(json!({"type":"resync_required"})).await;
                    continue;
                };
                if record["type"] == "extension_ui_request" {
                    active.ui_request(&record).await;
                    continue;
                }
                if active.history_response(&record, raw.len()) {
                    continue;
                }
                ui::project_commands(&mut record);
                crate::metadata::project(&mut record);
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
                    // Extension-handled prompts do not emit agent_start/agent_settled; they also
                    // need an authoritative probe rather than leaving pending_work busy forever.
                    if removed
                        && (pending.is_empty()
                            && (active.observed_settled.load(Ordering::SeqCst)
                                || (record["command"] == "prompt"
                                    && record["success"] == true
                                    && record["data"]["disposition"] == "handled"))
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
    active.fail_history_probes();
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

    async fn ui_active() -> (tempfile::TempDir, Arc<Active>, mpsc::Receiver<Outgoing>) {
        let dir = tempfile::tempdir().unwrap();
        let sequence_path = dir.path().join("session.seq");
        let reserved = reserve_sequence(&sequence_path, 0).await.unwrap();
        let (live, _) = broadcast::channel(64);
        let (tx, rx) = mpsc::channel(8);
        let active = Arc::new(Active {
            id: "session".into(),
            project: "test".into(),
            opened_at: "now".into(),
            media: None,
            seq: AtomicU64::new(0),
            settled: AtomicBool::new(true),
            observed_settled: AtomicBool::new(true),
            sequence_path,
            sequence_reserved: AtomicU64::new(reserved),
            exited: AtomicBool::new(false),
            startup_ready: AtomicBool::new(true),
            viewers: AtomicUsize::new(0),
            touched: Mutex::new(Instant::now()),
            live,
            replay: Mutex::new(Replay::default()),
            pending_work: Mutex::new(HashSet::new()),
            history_generation: uuid::Uuid::new_v4().to_string(),
            internal_probes: InternalProbes::default(),
            pending_ui: Mutex::new(UiBridge::default()),
            tx,
            stop: Mutex::new(None),
            journal: Mutex::new(Journal {
                path: dir.path().join("bridge.events"),
                bytes: 0,
            }),
        });
        (dir, active, rx)
    }
    #[tokio::test]
    async fn public_emit_projects_images_before_replay_and_journal() {
        let (dir, mut active, _rx) = ui_active().await;
        let config = Arc::new(
            serde_json::from_value::<Config>(json!({
                "stateDir":dir.path(),"tokenFile":dir.path().join("token"),
                "adminTokenFile":dir.path().join("admin"),
                "projects":[{"id":"test","name":"Test","path":dir.path()}]
            }))
            .unwrap(),
        );
        let media = MediaStore::new(config).await.unwrap();
        let inner = Arc::get_mut(&mut active).unwrap();
        inner.id = "12345678-1234-4234-8234-123456789abc".into();
        inner.media = Some(media.clone());
        let encoded = STANDARD.encode(b"\x89PNG\r\n\x1a\n");
        active
            .emit(
                json!({"type":"rpc","record":{"type":"message_end","message":{
                    "role":"user","content":[{"type":"image","mimeType":"image/png","data":encoded}]
                }}}),
            )
            .await;
        let replay = active.replay(0).await.unwrap();
        let image = &replay[0]["record"]["message"]["content"][0];
        let id = image["mediaId"].as_str().unwrap();
        assert_eq!(media.read(id).await.unwrap().1, b"\x89PNG\r\n\x1a\n");
        assert!(image.get("data").is_none());
        assert!(!replay[0].to_string().contains(&encoded));
        let journal = tokio::fs::read_to_string(dir.path().join("bridge.events"))
            .await
            .unwrap();
        assert!(journal.contains(id));
        assert!(!journal.contains(&encoded));
    }
    #[tokio::test]
    async fn public_event_limit_counts_utf8_bytes_without_resync_loop() {
        let (_dir, active, _rx) = ui_active().await;
        active.emit(json!({"type":"rpc","record":{"type":"message_update","text":"汉".repeat(180_000)}})).await;
        let replay = active.replay(0).await.unwrap();
        assert_eq!(replay[0]["record"]["type"], "bridge_incomplete");
        assert_eq!(replay[0]["settled"], true);
        assert_eq!(replay[0]["seq"], 1);
        assert!(replay[0].to_string().len() < 512 * 1024);
        active
            .emit(json!({"type":"rpc","record":{"type":"agent_settled"}}))
            .await;
        assert_eq!(active.replay(1).await.unwrap()[0]["seq"], 2);
    }
    fn ui_envelope(id: &str, response: Value) -> Value {
        json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":id,"response":response})
    }
    #[tokio::test]
    async fn ui_first_wins_snapshot_and_exact_expiration() {
        let (_dir, active, mut rx) = ui_active().await;
        active.ui_request(&json!({"id":"pi-id","method":"select","title":"T","options":["A"],"timeout":10000})).await;
        active
            .ui_request(&json!({"id":"pi-id","method":"select","title":"Changed","options":["B"]}))
            .await;
        assert_eq!(
            active.pending_ui.lock().await.pending["pi-id"].record["title"],
            "T"
        );
        assert!(rx.try_recv().is_err());
        assert!(
            !active
                .ui_response(&ui_envelope("pi-id", json!({"value":"not-member"})))
                .await
        );
        let snapshot = active.ui_snapshot().await;
        assert_eq!(snapshot["items"][0]["id"], "pi-id");
        let a = ui_envelope("pi-id", json!({"value":"A"}));
        let b = ui_envelope("pi-id", json!({"cancelled":true}));
        let (one, two) = tokio::join!(active.ui_response(&a), active.ui_response(&b));
        assert_ne!(one, two);
        let written = rx.recv().await.unwrap();
        assert_eq!(written.record["id"], "pi-id");
        assert_eq!(written.record["type"], "extension_ui_response");
        assert!(rx.try_recv().is_err());
        assert_eq!(
            active.ui_snapshot().await["resolved"][0]["status"],
            "answered"
        );
        assert!(active.settled.load(Ordering::SeqCst));
        // Reused IDs never become pending again, including replay/reconnect duplicates.
        active
            .ui_request(&json!({"id":"pi-id","method":"input","title":"Again"}))
            .await;
        assert!(active.ui_snapshot().await["items"]
            .as_array()
            .unwrap()
            .is_empty());
        assert_eq!(rx.recv().await.unwrap().record, ui::cancel("pi-id"));
        active.ui_request(&json!({"id":"expires","method":"confirm","title":"T","message":"M","timeout":10000})).await;
        let expires = active.ui_snapshot().await["items"][0]["expiresAt"]
            .as_u64()
            .unwrap();
        active.expire_ui(expires - 1).await;
        assert_eq!(active.pending_ui.lock().await.pending.len(), 1);
        active.expire_ui(expires).await;
        assert_eq!(rx.recv().await.unwrap().record, ui::cancel("expires"));
        assert!(
            !active
                .ui_response(&ui_envelope("expires", json!({"confirmed":true})))
                .await
        );
        assert!(active.pending_ui.lock().await.pending.is_empty());
    }
    #[tokio::test]
    async fn ui_quota_queue_full_and_exit_are_bounded() {
        let (_dir, active, mut rx) = ui_active().await;
        for i in 0..33 {
            active
                .ui_request(&json!({"id":format!("q{i}"),"method":"input","title":"T"}))
                .await;
        }
        assert_eq!(active.pending_ui.lock().await.pending.len(), 32);
        assert_eq!(rx.recv().await.unwrap().record, ui::cancel("q32"));
        for _ in 0..8 {
            assert!(active.queue_ui(ui::cancel("dummy")));
        }
        assert!(
            !active
                .ui_response(&ui_envelope("q0", json!({"value":"x"})))
                .await
        );
        assert_eq!(active.pending_ui.lock().await.pending.len(), 32);
        active.clear_ui().await;
        assert!(active.pending_ui.lock().await.pending.is_empty());
        assert_eq!(active.pending_ui.lock().await.bytes, 0);
        for _ in 0..8 {
            rx.recv().await.unwrap();
        }
        for i in 0..4 {
            active.ui_request(&json!({"id":format!("large{i}"),"method":"editor","title":"T","prefill":"x".repeat(65536)})).await;
        }
        assert_eq!(active.pending_ui.lock().await.pending.len(), 3);
        assert!(active.pending_ui.lock().await.bytes <= ui::MAX_BYTES);
        assert_eq!(rx.recv().await.unwrap().record, ui::cancel("large3"));
        active.ui_write_failed("large0").await;
        let snapshot = active.ui_snapshot().await;
        assert!(snapshot["resolved"]
            .as_array()
            .unwrap()
            .iter()
            .any(|v| v["requestId"] == "large0" && v["status"] == "unavailable"));
        assert!(active.pending_work.lock().await.is_empty());
    }
    async fn next_history(rx: &mut mpsc::Receiver<Outgoing>) -> Outgoing {
        tokio::time::timeout(std::time::Duration::from_secs(1), rx.recv())
            .await
            .unwrap()
            .unwrap()
    }
    fn history_reply(active: &Active, command: &Outgoing, data: Value) {
        let response = json!({"type":"response","command":command.record["type"],
            "id":command.id,"success":true,"data":data});
        assert!(active.history_response(&response, response.to_string().len()));
    }
    fn history_request<'a>(
        path: &'a std::path::Path,
        manager: &'a Manager,
        active: &Arc<Active>,
        before: Option<&'a str>,
        branch_id: Option<&'a str>,
    ) -> crate::history::HistoryRequest<'a> {
        crate::history::HistoryRequest {
            path,
            project: "test",
            session: "session",
            before,
            branch_id,
            limit: 1,
            seq: 0,
            manager,
            active: Some(active.clone()),
            media: &manager.media,
        }
    }
    async fn history_manager(dir: &std::path::Path, active: Arc<Active>) -> Manager {
        let config: Config = serde_json::from_value(json!({
            "stateDir":dir,"tokenFile":dir.join("token"),"adminTokenFile":dir.join("admin"),
            "projects":[{"id":"test","name":"Test","path":dir}]
        }))
        .unwrap();
        let config = Arc::new(config);
        let media = MediaStore::new(config.clone()).await.unwrap();
        let manager = Manager::history_test_manager(config, media);
        *manager.active.lock().await = Some(active);
        manager
    }

    #[tokio::test]
    async fn internal_history_probe_correlates_and_never_emits_client_receipts() {
        let (dir, active, mut rx) = ui_active().await;
        let mut live = active.live.subscribe();
        let request = active.history_probe("get_entries", Some("disk-last"));
        let responder = async {
            let outgoing = next_history(&mut rx).await;
            assert_eq!(outgoing.record["since"], "disk-last");
            assert!(outgoing.id.starts_with("bridge-history-"));
            assert!(!active.history_response(&json!({"type":"response","id":"client-id"}), 12));
            history_reply(&active, &outgoing, json!({"entries":[],"leafId":null}));
            // A delayed duplicate is swallowed too.
            history_reply(&active, &outgoing, json!({"entries":[],"leafId":"other"}));
        };
        let (result, ()) = tokio::join!(request, responder);
        assert!(result.unwrap()["leafId"].is_null());
        assert!(live.try_recv().is_err());
        assert!(active.replay(0).await.unwrap().is_empty());
        assert_eq!(active.seq.load(Ordering::SeqCst), 0);
        assert!(active.settled.load(Ordering::SeqCst));
        assert!(active.pending_work.lock().await.is_empty());
        assert!(active.internal_probes.pending.lock().unwrap().is_empty());
        assert!(!dir.path().join("bridge.events").exists());
        assert!(active.history_probe("get_entries", None).await.is_err());
        assert!(active.history_probe("get_messages", None).await.is_err());
    }

    #[tokio::test]
    async fn internal_history_response_validation_and_write_failure_are_closed() {
        let (_dir, active, mut rx) = ui_active().await;
        for case in 0..5 {
            let request = active.history_probe("get_entries", Some("last"));
            let responder = async {
                let outgoing = next_history(&mut rx).await;
                if case == 4 {
                    assert!(active.fail_history_probe(&outgoing.id));
                    return;
                }
                let mut response = json!({"type":"response","command":"get_entries",
                    "id":outgoing.id,"success":true,"data":{"entries":[],"leafId":"last"}});
                match case {
                    0 => response["command"] = json!("get_state"),
                    1 => response["success"] = json!(false),
                    2 => response["data"] = Value::Null,
                    _ => {}
                }
                let bytes = if case == 3 {
                    MAX_INTERNAL_REPLY + 1
                } else {
                    response.to_string().len()
                };
                assert!(active.history_response(&response, bytes));
            };
            let (result, ()) = tokio::join!(request, responder);
            assert!(result.is_err());
            assert!(active.internal_probes.pending.lock().unwrap().is_empty());
        }
        assert!(!active.fail_history_probe("client-id"));
        for _ in 0..8 {
            assert!(active.queue_ui(ui::cancel("fill")));
        }
        assert!(active
            .history_probe("get_entries", Some("last"))
            .await
            .is_err());
        assert!(active.internal_probes.pending.lock().unwrap().is_empty());
        for _ in 0..8 {
            rx.recv().await.unwrap();
        }
    }

    #[tokio::test]
    async fn internal_probe_cancellation_inflight_and_eof_are_bounded() {
        let (_dir, active, mut rx) = ui_active().await;
        let mut tasks = Vec::new();
        for _ in 0..4 {
            let active = active.clone();
            tasks.push(tokio::spawn(async move {
                active.history_probe("get_session_stats", None).await
            }));
            next_history(&mut rx).await;
        }
        assert_eq!(active.internal_probes.pending.lock().unwrap().len(), 4);
        assert!(active
            .history_probe("get_session_stats", None)
            .await
            .is_err());
        // Process EOF/exit invalidates every waiter without generating client responses.
        active.fail_history_probes();
        for task in tasks {
            assert!(task.await.unwrap().is_err());
        }
        assert_eq!(active.internal_probes.slots.available_permits(), 4);
        let waiting = active.history_probe("get_entries", Some("last"));
        let cancel = tokio::time::timeout(std::time::Duration::from_millis(10), waiting).await;
        assert!(cancel.is_err());
        let late = next_history(&mut rx).await;
        assert!(active.internal_probes.pending.lock().unwrap().is_empty());
        history_reply(&active, &late, json!({"entries":[],"leafId":"last"}));
        assert_eq!(active.internal_probes.slots.available_permits(), 4);
        active.exited.store(true, Ordering::SeqCst);
        assert!(active
            .history_probe("get_session_stats", None)
            .await
            .is_err());
    }

    #[tokio::test]
    async fn active_history_obeys_live_older_leaf_null_and_conservative_cursor_changes() {
        let (dir, active, mut rx) = ui_active().await;
        let manager = history_manager(dir.path(), active.clone()).await;
        let path = dir.path().join("history.jsonl");
        tokio::fs::write(&path,concat!(
            "{\"type\":\"session\",\"version\":3,\"id\":\"native-different-id\"}\n",
            "{\"type\":\"message\",\"id\":\"a\",\"parentId\":null,\"message\":{\"role\":\"user\",\"content\":\"a\"}}\n",
            "{\"type\":\"message\",\"id\":\"b\",\"parentId\":\"a\",\"message\":{\"role\":\"user\",\"content\":\"b\"}}\n",
            "{\"type\":\"custom\",\"id\":\"disk-last\",\"parentId\":\"b\"}\n"
        )).await.unwrap();
        let serve = crate::history::history(history_request(&path, &manager, &active, None, None));
        let responder = async {
            let outgoing = next_history(&mut rx).await;
            assert_eq!(outgoing.record["type"], "get_session_stats");
            history_reply(
                &active,
                &outgoing,
                json!({"totalMessages":2,"sessionId":"native-different-id","sessionFile":path}),
            );
            for leaf in ["b", "b"] {
                let outgoing = next_history(&mut rx).await;
                assert_eq!(outgoing.record["since"], "disk-last");
                history_reply(&active, &outgoing, json!({"entries":[],"leafId":leaf}));
            }
            let outgoing = next_history(&mut rx).await;
            assert_eq!(outgoing.record["type"], "get_session_stats");
            history_reply(
                &active,
                &outgoing,
                json!({"totalMessages":2,"sessionId":"native-different-id","sessionFile":path}),
            );
        };
        let (first, ()) = tokio::join!(serve, responder);
        let first = first.unwrap();
        assert_eq!(first["items"][0]["id"], "b");
        let serve = crate::history::history(history_request(
            &path,
            &manager,
            &active,
            first["nextCursor"].as_str(),
            first["branchId"].as_str(),
        ));
        let responder = async {
            let outgoing = next_history(&mut rx).await;
            history_reply(
                &active,
                &outgoing,
                json!({"totalMessages":2,"sessionId":"native-different-id","sessionFile":path}),
            );
            let outgoing = next_history(&mut rx).await;
            history_reply(&active, &outgoing, json!({"entries":[],"leafId":"a"}));
        };
        let (changed, ()) = tokio::join!(serve, responder);
        assert_eq!(changed.unwrap_err(), crate::history::HistoryError::Changed);
        for leaf in [json!("a"), Value::Null] {
            let serve =
                crate::history::history(history_request(&path, &manager, &active, None, None));
            let responder = async {
                let outgoing = next_history(&mut rx).await;
                history_reply(
                    &active,
                    &outgoing,
                    json!({"totalMessages":2,"sessionId":"native-different-id","sessionFile":path}),
                );
                let outgoing = next_history(&mut rx).await;
                history_reply(&active, &outgoing, json!({"entries":[],"leafId":leaf}));
                let outgoing = next_history(&mut rx).await;
                history_reply(&active, &outgoing, json!({"entries":[],"leafId":leaf}));
                let outgoing = next_history(&mut rx).await;
                history_reply(
                    &active,
                    &outgoing,
                    json!({"totalMessages":2,"sessionId":"native-different-id","sessionFile":path}),
                );
            };
            let (page, ()) = tokio::join!(serve, responder);
            let page = page.unwrap();
            if leaf.is_null() {
                assert!(page["items"].as_array().unwrap().is_empty());
            } else {
                assert_eq!(page["items"][0]["id"], "a");
            }
            assert!(page["nextCursor"].is_null());
        }
    }

    #[tokio::test]
    async fn no_anchor_uses_only_verified_zero_raw_message_statistics() {
        let (dir, active, mut rx) = ui_active().await;
        let manager = history_manager(dir.path(), active.clone()).await;
        let path = dir.path().join("not-yet-persisted.jsonl");
        let request = || crate::history::HistoryRequest {
            path: &path,
            project: "test",
            session: "session",
            before: None,
            branch_id: None,
            limit: 50,
            seq: 0,
            manager: &manager,
            active: Some(active.clone()),
            media: &manager.media,
        };
        let serve = crate::history::history(request());
        let responder = async {
            for _ in 0..2 {
                let outgoing = next_history(&mut rx).await;
                assert_eq!(outgoing.record["type"], "get_session_stats");
                assert!(outgoing.record.get("since").is_none());
                history_reply(
                    &active,
                    &outgoing,
                    json!({"totalMessages":0,"sessionId":"native-id","sessionFile":path}),
                );
            }
        };
        let (empty, ()) = tokio::join!(serve, responder);
        let empty = empty.unwrap();
        assert!(empty["items"].as_array().unwrap().is_empty());
        assert!(empty["nextCursor"].is_null());
        assert!(empty["branchId"].is_string());
        let serve = crate::history::history(request());
        let responder = async {
            let outgoing = next_history(&mut rx).await;
            // A zero projected context count cannot override nonzero raw history.
            history_reply(
                &active,
                &outgoing,
                json!({"totalMessages":1,"messageCount":0,"sessionId":"native-id","sessionFile":path}),
            );
        };
        let (not_empty, ()) = tokio::join!(serve, responder);
        assert_eq!(
            not_empty.unwrap_err(),
            crate::history::HistoryError::Unavailable
        );
    }

    #[tokio::test]
    async fn active_history_rejects_nonempty_suffix_unknown_leaf_and_reopened_generation() {
        let (dir, active, mut rx) = ui_active().await;
        let manager = history_manager(dir.path(), active.clone()).await;
        let path = dir.path().join("history.jsonl");
        tokio::fs::write(&path,"{\"type\":\"session\",\"version\":3,\"id\":\"native\"}\n{\"type\":\"custom\",\"id\":\"last\",\"parentId\":null}\n").await.unwrap();
        for case in 0..3 {
            let serve = crate::history::history(crate::history::HistoryRequest {
                path: &path,
                project: "test",
                session: "session",
                before: None,
                branch_id: None,
                limit: 50,
                seq: 0,
                manager: &manager,
                active: Some(active.clone()),
                media: &manager.media,
            });
            let responder = async {
                let outgoing = next_history(&mut rx).await;
                assert_eq!(outgoing.record["type"], "get_session_stats");
                history_reply(
                    &active,
                    &outgoing,
                    json!({"totalMessages":1,"sessionId":"native","sessionFile":path}),
                );
                match case {
                    0 => {
                        let outgoing = next_history(&mut rx).await;
                        history_reply(
                            &active,
                            &outgoing,
                            json!({"entries":[{"id":"new"}],"leafId":"last"}),
                        );
                    }
                    1 => {
                        let outgoing = next_history(&mut rx).await;
                        history_reply(&active, &outgoing, json!({"entries":[],"leafId":"unknown"}));
                    }
                    _ => {
                        let (_other_dir, reopened, _other_rx) = ui_active().await;
                        assert_ne!(active.history_generation, reopened.history_generation);
                        *manager.active.lock().await = Some(reopened);
                        for _ in 0..2 {
                            let outgoing = next_history(&mut rx).await;
                            assert_eq!(outgoing.record["type"], "get_entries");
                            history_reply(
                                &active,
                                &outgoing,
                                json!({"entries":[],"leafId":"last"}),
                            );
                        }
                        let outgoing = next_history(&mut rx).await;
                        assert_eq!(outgoing.record["type"], "get_session_stats");
                        history_reply(
                            &active,
                            &outgoing,
                            json!({"totalMessages":1,"sessionId":"native","sessionFile":path}),
                        );
                    }
                }
            };
            let (result, ()) = tokio::join!(serve, responder);
            assert_eq!(result.unwrap_err(), crate::history::HistoryError::Changed);
        }
    }

    #[tokio::test]
    async fn active_history_rejects_disk_append_during_leaf_probe() {
        let (dir, active, mut rx) = ui_active().await;
        let manager = history_manager(dir.path(), active.clone()).await;
        let path = dir.path().join("history.jsonl");
        let original = "{\"type\":\"session\",\"version\":3,\"id\":\"native\"}\n{\"type\":\"custom\",\"id\":\"last\",\"parentId\":null}\n";
        tokio::fs::write(&path, original).await.unwrap();
        let serve = crate::history::history(history_request(&path, &manager, &active, None, None));
        let responder = async {
            let outgoing = next_history(&mut rx).await;
            assert_eq!(outgoing.record["type"], "get_session_stats");
            history_reply(
                &active,
                &outgoing,
                json!({"totalMessages":0,"sessionId":"native","sessionFile":path}),
            );
            let outgoing = next_history(&mut rx).await;
            tokio::fs::write(
                &path,
                format!("{original}{{\"type\":\"custom\",\"id\":\"new\",\"parentId\":\"last\"}}\n"),
            )
            .await
            .unwrap();
            history_reply(&active, &outgoing, json!({"entries":[],"leafId":"last"}));
        };
        let (result, ()) = tokio::join!(serve, responder);
        assert_eq!(result.unwrap_err(), crate::history::HistoryError::Changed);
    }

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
            media: None,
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
            history_generation: uuid::Uuid::new_v4().to_string(),
            internal_probes: InternalProbes::default(),
            pending_ui: Mutex::new(UiBridge::default()),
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
