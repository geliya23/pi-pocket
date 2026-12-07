use crate::{
    config::{Config, Result, Secrets, PROTOCOL, VERSION},
    rpc::Manager,
};
use fs2::FileExt;
use futures_util::StreamExt;
use p256::{
    ecdsa::{signature::Verifier, Signature, VerifyingKey},
    pkcs8::DecodePublicKey,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    fs::{File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    process::Command,
};

#[cfg(test)]
#[path = "update_tests.rs"]
mod tests;

const REPOSITORY: &str = "geliya23/pi-pocket";
const PLATFORM: &str = "linux-x86_64-musl";
const EMBEDDED_KEY: &str = include_str!("../../release-public-key.pem");
const MAX_ARTIFACT: u64 = 128 * 1024 * 1024;
const RELEASES: &str = "/opt/pi-pocket/releases";
const CURRENT: &str = "/opt/pi-pocket/current";
const MAIN_UNIT: &str = "pi-pocket.service";
const UPDATE_UNIT: &str = "pi-pocket-update.service";
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct State {
    pub state: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub target_version: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    pub updated_at: String,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub schema_version: u32,
    pub channel: String,
    pub repository: String,
    pub version: String,
    pub protocol_version: u32,
    pub min_server_version: String,
    pub min_pi_version: String,
    pub assets: Vec<Asset>,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Asset {
    pub kind: String,
    pub platform: String,
    pub name: String,
    pub url: String,
    pub size: u64,
    pub sha256: String,
}
#[derive(Deserialize)]
struct Release {
    tag_name: String,
    draft: bool,
    prerelease: bool,
    html_url: String,
    body: Option<String>,
    assets: Vec<ReleaseAsset>,
}
#[derive(Deserialize)]
struct ReleaseAsset {
    name: String,
    browser_download_url: String,
}
pub struct Updater {
    config: Arc<Config>,
    secrets: Secrets,
    config_path: PathBuf,
    client: reqwest::Client,
    pi_version: String,
}
struct Lock(File);
impl Drop for Lock {
    fn drop(&mut self) {
        let _ = FileExt::unlock(&self.0);
    }
}
impl Updater {
    pub fn new(
        config: Arc<Config>,
        secrets: Secrets,
        config_path: PathBuf,
        pi_version: String,
    ) -> Result<Arc<Self>> {
        let client = reqwest::Client::builder()
            .user_agent(concat!("pi-pocket-server/", env!("CARGO_PKG_VERSION")))
            .connect_timeout(Duration::from_secs(15))
            .timeout(Duration::from_secs(300))
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if attempt.previous().len() > 5 || !trusted_url(attempt.url()) {
                    attempt.stop()
                } else {
                    attempt.follow()
                }
            }))
            .build()?;
        Ok(Arc::new(Self {
            config,
            secrets,
            config_path,
            client,
            pi_version,
        }))
    }
    pub async fn reconcile_gate(&self) -> Result<()> {
        let state = self.state().await?;
        if !matches!(state.state.as_str(), "waitingForIdle" | "applying") {
            match tokio::fs::remove_file(self.dir().join("block-work")).await {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
        }
        Ok(())
    }
    fn dir(&self) -> PathBuf {
        self.config.state_dir.join("updates")
    }
    fn lock(&self) -> Result<Lock> {
        let file = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .truncate(false)
            .open(self.dir().join("lock"))?;
        FileExt::try_lock_exclusive(&file).map_err(|_| "update operation already in progress")?;
        Ok(Lock(file))
    }
    fn execution_lock(&self) -> Result<Lock> {
        let file = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .truncate(false)
            .open(self.dir().join("execution.lock"))?;
        FileExt::try_lock_exclusive(&file).map_err(|_| "updater already executing")?;
        Ok(Lock(file))
    }
    async fn require_inactive_unit(&self) -> Result<()> {
        // The process lock can be released just before systemd finishes the oneshot.
        // Reject that terminal-cleanup window instead of silently losing another start.
        let output = tokio::time::timeout(
            Duration::from_secs(5),
            Command::new("systemctl")
                .args(["show", "--property=ActiveState", "--value", UPDATE_UNIT])
                .kill_on_drop(true)
                .output(),
        )
        .await??;
        if !output.status.success() || !updater_inactive(std::str::from_utf8(&output.stdout)?) {
            return Err("updater unit is not inactive; retry after it finishes".into());
        }
        Ok(())
    }
    pub async fn state(&self) -> Result<State> {
        match tokio::fs::read(self.dir().join("state.json")).await {
            Ok(raw) if raw.len() <= 16384 => Ok(serde_json::from_slice(&raw)?),
            Ok(_) => Err("invalid update state".into()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(State {
                state: "idle".into(),
                target_version: None,
                message: None,
                updated_at: now(),
            }),
            Err(e) => Err(e.into()),
        }
    }
    async fn set(
        &self,
        state: &str,
        version: Option<&str>,
        message: Option<&str>,
    ) -> Result<State> {
        let data = State {
            state: state.into(),
            target_version: version.map(str::to_owned),
            message: message.map(str::to_owned),
            updated_at: now(),
        };
        atomic_json(&self.dir().join("state.json"), &data).await?;
        Ok(data)
    }
    pub async fn report(&self) -> Result<Value> {
        let saved = match tokio::fs::read(self.dir().join("report.json")).await {
            Ok(raw) if raw.len() <= 65536 => serde_json::from_slice::<Value>(&raw).ok(),
            _ => None,
        };
        let mut report=saved.unwrap_or_else(||json!({"currentVersion":VERSION,"availableVersion":null,"releaseUrl":"https://github.com/geliya23/pi-pocket/releases","compatible":false,"notes":"No signed release checked"}));
        report["currentVersion"] = json!(VERSION);
        Ok(report)
    }
    pub async fn check(&self) -> Result<State> {
        let _lock = self.lock()?;
        let _execution = self.execution_lock()?;
        self.reject_applying().await?;
        self.require_inactive_unit().await?;
        self.set("checking", None, None).await?;
        match self.fetch_verified(None).await {
            Ok((manifest, _, _, release)) => {
                let compatible = self.validate(&manifest, false).is_ok();
                let newer =
                    semver::Version::parse(&manifest.version)? > semver::Version::parse(VERSION)?;
                let report = json!({"currentVersion":VERSION,"availableVersion":if newer {Some(&manifest.version)}else{None},"releaseUrl":release.html_url,"compatible":compatible,"notes":truncate_text(release.body.as_deref().unwrap_or(""),8192)});
                atomic_json(&self.dir().join("report.json"), &report).await?;
                self.set(
                    if newer { "available" } else { "idle" },
                    Some(&manifest.version),
                    if compatible {
                        None
                    } else {
                        Some("Release is incompatible with this server/Pi/architecture")
                    },
                )
                .await
            }
            Err(_) => {
                self.set("failed",None,Some("Signed release check failed (network, rate limit, release metadata, or signature)" )).await?;
                Err("signed release check failed".into())
            }
        }
    }
    async fn reject_applying(&self) -> Result<()> {
        if matches!(
            self.state().await?.state.as_str(),
            "applying" | "waitingForIdle"
        ) {
            return Err("update application already requested".into());
        }
        Ok(())
    }
    async fn public_key(&self) -> Result<String> {
        // A configured key is an explicit administrator trust override, never remotely supplied.
        if let Some(path) = &self.config.update_public_key_file {
            let raw = tokio::fs::read(path).await?;
            if raw.len() > 8192 {
                return Err("public key too large".into());
            }
            Ok(String::from_utf8(raw)?)
        } else {
            Ok(EMBEDDED_KEY.into())
        }
    }
    async fn fetch_verified(
        &self,
        version: Option<&str>,
    ) -> Result<(Manifest, Vec<u8>, Vec<u8>, Release)> {
        let url = match version {
            Some(version) => {
                canonical_version(version)?;
                format!("https://api.github.com/repos/{REPOSITORY}/releases/tags/v{version}")
            }
            None => format!("https://api.github.com/repos/{REPOSITORY}/releases/latest"),
        };
        let mut request = self
            .client
            .get(url)
            .header("Accept", "application/vnd.github+json");
        if version.is_none() {
            if let Ok(etag) = tokio::fs::read_to_string(self.dir().join("etag")).await {
                if etag.len() < 512 && !etag.contains(['\r', '\n']) {
                    request = request.header("If-None-Match", etag);
                }
            }
        }
        let response = request.send().await?;
        let data = if response.status() == reqwest::StatusCode::NOT_MODIFIED && version.is_none() {
            let raw = tokio::fs::read(self.dir().join("release-cache.json")).await?;
            if raw.len() > 1024 * 1024 {
                return Err("release cache too large".into());
            }
            raw
        } else {
            let response = response.error_for_status()?;
            let etag = response
                .headers()
                .get("etag")
                .and_then(|s| s.to_str().ok())
                .map(str::to_owned);
            let raw = limited(response, 1024 * 1024).await?;
            if version.is_none() {
                atomic_bytes(&self.dir().join("release-cache.json"), &raw).await?;
                if let Some(etag) = etag {
                    atomic_bytes(&self.dir().join("etag"), etag.as_bytes()).await?;
                }
            }
            raw
        };
        let release: Release = serde_json::from_slice(&data)?;
        if release.draft || release.prerelease {
            return Err("draft/prerelease rejected".into());
        }
        let target = release.tag_name.strip_prefix('v').ok_or("invalid tag")?;
        canonical_version(target)?;
        if version.is_some_and(|v| v != target) {
            return Err("release version mismatch".into());
        }
        if release.html_url != format!("https://github.com/{REPOSITORY}/releases/tag/v{target}") {
            return Err("release URL mismatch".into());
        }
        let manifest_url = release_asset(&release, "release-manifest.json", target)?;
        let signature_url = release_asset(&release, "release-manifest.sig", target)?;
        let manifest_raw = self.fetch_bytes(&manifest_url, 256 * 1024).await?;
        let signature_raw = self.fetch_bytes(&signature_url, 1024).await?;
        let manifest = verify_manifest(&manifest_raw, &signature_raw, &self.public_key().await?)?;
        if manifest.version != target {
            return Err("signed manifest/tag mismatch".into());
        }
        Ok((manifest, manifest_raw, signature_raw, release))
    }
    fn validate(&self, manifest: &Manifest, upgrade: bool) -> Result<Asset> {
        let version = canonical_version(&manifest.version)?;
        if manifest.schema_version != 1
            || manifest.channel != "stable"
            || manifest.repository != REPOSITORY
            || manifest.protocol_version != PROTOCOL
        {
            return Err("incompatible manifest".into());
        }
        if upgrade && version <= semver::Version::parse(VERSION)? {
            return Err("downgrades and same-version installations are forbidden".into());
        }
        if semver::Version::parse(VERSION)? < canonical_version(&manifest.min_server_version)?
            || semver::Version::parse(&self.pi_version)?
                < canonical_version(&manifest.min_pi_version)?
        {
            return Err("minimum server/Pi version not met".into());
        }
        if !cfg!(all(target_os = "linux", target_arch = "x86_64")) {
            return Err("unsupported architecture".into());
        }
        let mut matches = manifest.assets.iter().filter(|a| a.kind == "linux-server");
        let asset = matches.next().ok_or("server asset missing")?.clone();
        if matches.next().is_some() || asset.platform != PLATFORM {
            return Err("ambiguous or wrong architecture server artifact".into());
        }
        let name = format!(
            "pi-pocket-server-{}-linux-x86_64-musl.tar.gz",
            manifest.version
        );
        if asset.name != name
            || asset.url
                != format!(
                    "https://github.com/{REPOSITORY}/releases/download/v{}/{name}",
                    manifest.version
                )
        {
            return Err("artifact URL/name mismatch".into());
        }
        if asset.size == 0 || asset.size > MAX_ARTIFACT || !valid_hash(&asset.sha256) {
            return Err("invalid artifact size/hash".into());
        }
        Ok(asset)
    }
    async fn fetch_bytes(&self, url: &str, cap: usize) -> Result<Vec<u8>> {
        if !trusted_url(&reqwest::Url::parse(url)?) {
            return Err("untrusted URL".into());
        }
        limited(self.client.get(url).send().await?.error_for_status()?, cap).await
    }
    pub async fn download(&self, version: Option<&str>) -> Result<State> {
        let _lock = self.lock()?;
        let _execution = self.execution_lock()?;
        self.reject_applying().await?;
        self.require_inactive_unit().await?;
        let outcome: Result<String> = async {
            let (manifest, raw, signature, _) = self.fetch_verified(version).await?;
            let asset = self.validate(&manifest, true)?;
            self.set("downloading", Some(&manifest.version), None)
                .await?;
            let part = self.dir().join("artifact.part");
            let mut file = tokio::fs::File::create(&part).await?;
            let response = self
                .client
                .get(&asset.url)
                .send()
                .await?
                .error_for_status()?;
            if response
                .content_length()
                .is_some_and(|len| len != asset.size)
            {
                return Err("artifact length mismatch".into());
            }
            let mut stream = response.bytes_stream();
            let mut hash = Sha256::new();
            let mut size = 0u64;
            while let Some(chunk) = stream.next().await {
                let chunk = chunk?;
                size = size
                    .checked_add(chunk.len() as u64)
                    .ok_or("size overflow")?;
                if size > asset.size || size > MAX_ARTIFACT {
                    return Err("artifact too large".into());
                }
                hash.update(&chunk);
                file.write_all(&chunk).await?;
            }
            file.sync_all().await?;
            drop(file);
            if size != asset.size || hex::encode(hash.finalize()) != asset.sha256 {
                return Err("artifact hash/length mismatch".into());
            }
            tokio::fs::rename(&part, self.dir().join("artifact.tar.gz")).await?;
            atomic_bytes(&self.dir().join("manifest.json"), &raw).await?;
            atomic_bytes(&self.dir().join("manifest.sig"), &signature).await?;
            Ok(manifest.version)
        }
        .await;
        match outcome {
            Ok(version) => self.set("downloaded", Some(&version), None).await,
            Err(_) => {
                let _ = tokio::fs::remove_file(self.dir().join("artifact.part")).await;
                self.set("failed",version,Some("Download rejected: signed metadata, compatibility, hash, length, or network failure")).await?;
                Err("release download failed".into())
            }
        }
    }
    pub async fn apply(&self, version: &str, confirm: bool) -> Result<State> {
        if !confirm {
            return Err("explicit confirmation is required".into());
        }
        canonical_version(version)?;
        let _lock = self.lock()?;
        let execution = self.execution_lock()?;
        self.reject_applying().await?;
        self.require_inactive_unit().await?;
        let state = self.state().await?;
        if state.state != "downloaded" || state.target_version.as_deref() != Some(version) {
            return Err("version is not downloaded".into());
        }
        let manifest = self.staged().await?;
        self.validate(&manifest, true)?;
        if manifest.version != version {
            return Err("staged version mismatch".into());
        }
        let _ = tokio::fs::remove_file(self.dir().join("cancel")).await;
        atomic_bytes(&self.dir().join("block-work"), b"update requested\n").await?;
        self.set(
            "waitingForIdle",
            Some(version),
            Some("Waiting for the active task to fully settle"),
        )
        .await?;
        // waitingForIdle now excludes other operations. Release both locks before
        // dispatch so the new executor cannot race this request's held locks.
        drop(_lock);
        drop(execution);
        // systemd owns the execution process; this command returns before main-service restart.
        let started = tokio::time::timeout(
            Duration::from_secs(5),
            Command::new("systemctl")
                .args(["start", "--no-block", UPDATE_UNIT])
                .kill_on_drop(true)
                .status(),
        )
        .await;
        if !matches!(started, Ok(Ok(status)) if status.success()) {
            let _lock = self.lock()?;
            let state = self.state().await?;
            if state.state == "waitingForIdle" && state.target_version.as_deref() == Some(version) {
                self.set(
                    "failed",
                    Some(version),
                    Some("Could not start updater unit"),
                )
                .await?;
                let _ = tokio::fs::remove_file(self.dir().join("block-work")).await;
            }
            return Err("systemd updater start failed".into());
        }
        self.state().await
    }
    pub async fn cancel(&self) -> Result<State> {
        let _lock = self.lock()?;
        if self.state().await?.state == "applying" {
            return Err("atomic application cannot be cancelled".into());
        }
        // Execution holds its own lock; cancellation is a separate marker, never kills a process.
        atomic_bytes(&self.dir().join("cancel"), b"cancel\n").await?;
        let _ = tokio::fs::remove_file(self.dir().join("block-work")).await;
        self.set("cancelled", None, None).await
    }
    async fn staged(&self) -> Result<Manifest> {
        let raw = tokio::fs::read(self.dir().join("manifest.json")).await?;
        let signature = tokio::fs::read(self.dir().join("manifest.sig")).await?;
        if raw.len() > 256 * 1024 || signature.len() > 1024 {
            return Err("invalid staged metadata".into());
        }
        verify_manifest(&raw, &signature, &self.public_key().await?)
    }
    pub async fn execute(&self) -> Result<()> {
        // Separate execution lock permits main's status/cancel while the task is running.
        let _execution = self.execution_lock()?;
        let initial = self.state().await?;
        if initial.state == "applying" {
            return self.recover_interrupted().await;
        }
        if initial.state != "waitingForIdle" {
            // Boot-enabled oneshot and systemd retries are harmless without confirmed work.
            return Ok(());
        }
        let version = initial.target_version.ok_or("missing update version")?;
        let result = self.execute_inner(&version).await;
        if result.is_err() {
            if self.state().await?.state != "rolledBack" {
                self.set(
                    "failed",
                    Some(&version),
                    Some("Updater failed safely; inspect systemd unit status"),
                )
                .await?;
            }
            let _ = tokio::fs::remove_file(self.dir().join("block-work")).await;
        }
        result
    }
    async fn execute_inner(&self, version: &str) -> Result<()> {
        let manifest = self.staged().await?;
        let asset = self.validate(&manifest, true)?;
        if manifest.version != version {
            return Err("staged version mismatch".into());
        }
        for _ in 0..86400 {
            if self.cancelled().await {
                return Ok(());
            }
            if let Ok(reply) = self.control("quiesce").await {
                if reply["idle"] == true {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
        if self.cancelled().await {
            return Ok(());
        }
        if self.control("quiesce").await?["idle"] != true {
            return Err("active task did not settle".into());
        }
        // Serialize cancellation and applying transition; once applying, cancellation is rejected.
        {
            let _lock = self.lock()?;
            if self.cancelled().await {
                return Ok(());
            }
            let current = tokio::fs::read_link(CURRENT).await?;
            if !safe_release_path(&current) {
                return Err("current symlink is outside the fixed release layout".into());
            }
            atomic_json(
                &self.dir().join("rollback.json"),
                &json!({"previous":current,"targetVersion":version}),
            )
            .await?;
            let backup = self.dir().join("config.backup.json");
            tokio::fs::copy(&self.config_path, &backup).await?;
            self.set("applying", Some(version), None).await?;
        }
        let archive = self.dir().join("artifact.tar.gz");
        let asset_for_task = asset.clone();
        let archive_for_task = archive.clone();
        let destination = Path::new(RELEASES).join(version);
        let staged = Path::new(RELEASES).join(format!(".staging-{}", uuid::Uuid::new_v4()));
        let staged_task = staged.clone();
        tokio::task::spawn_blocking(move || -> Result<()> {
            verify_file(&archive_for_task, &asset_for_task)?;
            std::fs::create_dir(&staged_task)?;
            extract_exact(&archive_for_task, &staged_task.join("pi-pocket-server"))?;
            Ok(())
        })
        .await??;
        if tokio::fs::try_exists(&destination).await? {
            return Err("target release directory already exists".into());
        }
        tokio::fs::rename(&staged, &destination).await?;
        let expected = version.to_owned();
        let output = tokio::time::timeout(
            Duration::from_secs(10),
            Command::new(destination.join("pi-pocket-server"))
                .arg("--version")
                .output(),
        )
        .await??;
        if !output.status.success()
            || String::from_utf8(output.stdout)?.trim() != format!("pi-pocket-server {expected}")
        {
            return Err("artifact binary version mismatch".into());
        }
        switch_current(&destination)?;
        if restart().await.is_err() || !self.wait_healthy(version).await {
            self.rollback().await?;
            return Err("new release failed health checks; rollback attempted".into());
        }
        self.set("healthy", Some(version), None).await?;
        let _ = tokio::fs::remove_file(self.dir().join("block-work")).await;
        let _ = tokio::fs::remove_file(self.dir().join("cancel")).await;
        self.prune(version).await?;
        Ok(())
    }
    async fn cancelled(&self) -> bool {
        self.state()
            .await
            .map(|s| s.state == "cancelled")
            .unwrap_or(false)
            || tokio::fs::try_exists(self.dir().join("cancel"))
                .await
                .unwrap_or(false)
    }
    async fn control(&self, operation: &str) -> Result<Value> {
        #[cfg(unix)]
        {
            let path = self.config.state_dir.join("control.sock");
            let mut stream = tokio::net::UnixStream::connect(path).await?;
            let mut data = serde_json::to_vec(
                &json!({"operation":operation,"token":self.secrets.token.as_ref()}),
            )?;
            data.push(b'\n');
            stream.write_all(&data).await?;
            let mut raw = Vec::new();
            tokio::time::timeout(
                Duration::from_secs(40),
                stream.take(16384).read_to_end(&mut raw),
            )
            .await??;
            Ok(serde_json::from_slice(&raw)?)
        }
        #[cfg(not(unix))]
        {
            let _ = operation;
            Err("updater requires Linux".into())
        }
    }
    async fn wait_healthy(&self, version: &str) -> bool {
        for _ in 0..30 {
            if let Ok(reply) = self.control("probe").await {
                if reply["status"] == "ok"
                    && reply["serverVersion"] == version
                    && reply["protocolVersion"] == PROTOCOL
                    && reply["rpcReady"] == true
                {
                    return true;
                }
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
        false
    }
    async fn rollback(&self) -> Result<()> {
        let raw = tokio::fs::read(self.dir().join("rollback.json")).await?;
        let data: Value = serde_json::from_slice(&raw)?;
        let previous = PathBuf::from(
            data["previous"]
                .as_str()
                .ok_or("missing previous release")?,
        );
        if !safe_release_path(&previous) {
            return Err("unsafe rollback path".into());
        }
        let backup = self.dir().join("config.backup.json");
        let backup_raw = tokio::fs::read(backup).await?;
        atomic_bytes(&self.config_path, &backup_raw).await?;
        switch_current(&previous)?;
        restart().await?;
        let old_version = previous
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or("invalid previous version")?;
        let healthy = self.wait_healthy(old_version).await;
        self.set(
            if healthy { "rolledBack" } else { "failed" },
            data["targetVersion"].as_str(),
            Some(if healthy {
                "New release failed; previous release restored"
            } else {
                "Previous release restored but health check failed; administrator action required"
            }),
        )
        .await?;
        let _ = tokio::fs::remove_file(self.dir().join("block-work")).await;
        Ok(())
    }
    async fn recover_interrupted(&self) -> Result<()> {
        self.rollback().await
    }
    async fn prune(&self, current: &str) -> Result<()> {
        let raw = tokio::fs::read(self.dir().join("rollback.json")).await?;
        let value: Value = serde_json::from_slice(&raw)?;
        let previous = value["previous"].as_str().map(PathBuf::from);
        let mut entries = tokio::fs::read_dir(RELEASES).await?;
        while let Some(entry) = entries.next_entry().await? {
            if !entry.file_type().await?.is_dir() {
                continue;
            }
            let path = entry.path();
            let name = entry.file_name();
            if name.to_str() == Some(current) || previous.as_ref() == Some(&path) {
                continue;
            }
            // Only delete verified direct semver children of the fixed releases directory.
            if safe_release_path(&path) {
                tokio::fs::remove_dir_all(&path).await?;
            }
        }
        Ok(())
    }
}
fn updater_inactive(state: &str) -> bool {
    matches!(state.trim(), "inactive" | "failed")
}
fn now() -> String {
    chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
}
fn truncate_text(s: &str, max: usize) -> &str {
    let mut end = s.len().min(max);
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}
pub fn canonical_version(input: &str) -> Result<semver::Version> {
    let version = semver::Version::parse(input)?;
    if !version.pre.is_empty() || !version.build.is_empty() || version.to_string() != input {
        return Err("only canonical stable semver is allowed".into());
    }
    Ok(version)
}
fn valid_hash(hash: &str) -> bool {
    hash.len() == 64
        && hash
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn trusted_url(url: &reqwest::Url) -> bool {
    url.scheme() == "https"
        && url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none_or(|p| p == 443)
        && url.fragment().is_none()
        && matches!(
            url.host_str(),
            Some(
                "github.com"
                    | "api.github.com"
                    | "release-assets.githubusercontent.com"
                    | "objects.githubusercontent.com"
                    | "github-releases.githubusercontent.com"
            )
        )
}
fn release_asset(release: &Release, name: &str, version: &str) -> Result<String> {
    let expected = format!("https://github.com/{REPOSITORY}/releases/download/v{version}/{name}");
    let mut matching = release.assets.iter().filter(|a| a.name == name);
    let asset = matching.next().ok_or("release metadata asset missing")?;
    if matching.next().is_some() || asset.browser_download_url != expected {
        return Err("release asset URL mismatch".into());
    }
    Ok(expected)
}
pub fn verify_manifest(raw: &[u8], signature: &[u8], key: &str) -> Result<Manifest> {
    if raw.len() > 256 * 1024 || signature.len() > 1024 {
        return Err("signed metadata too large".into());
    }
    let key = VerifyingKey::from_public_key_pem(key)?;
    let signature = Signature::from_der(signature)?;
    key.verify(raw, &signature)
        .map_err(|_| "invalid manifest signature")?;
    Ok(serde_json::from_slice(raw)?)
}
async fn limited(response: reqwest::Response, cap: usize) -> Result<Vec<u8>> {
    if response
        .content_length()
        .is_some_and(|len| len > cap as u64)
    {
        return Err("response too large".into());
    }
    let mut raw = Vec::new();
    let mut stream = response.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk?;
        if raw.len() + chunk.len() > cap {
            return Err("response too large".into());
        }
        raw.extend_from_slice(&chunk);
    }
    Ok(raw)
}
pub async fn atomic_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    atomic_bytes(path, &serde_json::to_vec(value)?).await
}
pub async fn atomic_bytes(path: &Path, raw: &[u8]) -> Result<()> {
    let temp = path.with_file_name(format!(".atomic-{}", uuid::Uuid::new_v4()));
    let mut options = tokio::fs::OpenOptions::new();
    options.create_new(true).write(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut file = options.open(&temp).await?;
    file.write_all(raw).await?;
    file.sync_all().await?;
    drop(file);
    tokio::fs::rename(&temp, path).await?;
    let parent = path.parent().ok_or("path has no parent")?.to_path_buf();
    tokio::task::spawn_blocking(move || File::open(parent)?.sync_all()).await??;
    Ok(())
}
pub fn verify_file(path: &Path, asset: &Asset) -> Result<()> {
    let mut file = File::open(path)?;
    let mut buffer = [0u8; 16384];
    let mut hash = Sha256::new();
    let mut size = 0;
    loop {
        let n = file.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        size += n as u64;
        if size > asset.size {
            return Err("artifact length mismatch".into());
        }
        hash.update(&buffer[..n]);
    }
    if size != asset.size || hex::encode(hash.finalize()) != asset.sha256 {
        return Err("artifact hash/length mismatch".into());
    }
    Ok(())
}
pub fn extract_exact(archive: &Path, destination: &Path) -> Result<()> {
    let file = File::open(archive)?;
    let decoder = flate2::read::GzDecoder::new(file);
    let mut tar = tar::Archive::new(decoder.take(MAX_ARTIFACT + 4096));
    let mut count = 0;
    for entry in tar.entries()? {
        let mut entry = entry?;
        if entry.path_bytes().as_ref() != b"pi-pocket-server"
            || !entry.header().entry_type().is_file()
            || entry.size() == 0
            || entry.size() > MAX_ARTIFACT
            || count != 0
        {
            return Err("archive must contain exactly one regular pi-pocket-server entry".into());
        }
        let expected = entry.size();
        let mut file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(destination)?;
        let size = std::io::copy(&mut entry.by_ref().take(MAX_ARTIFACT + 1), &mut file)?;
        if size != expected {
            return Err("archive entry size mismatch".into());
        }
        file.flush()?;
        file.sync_all()?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            file.set_permissions(std::fs::Permissions::from_mode(0o755))?;
        }
        count += 1;
    }
    if count != 1 {
        return Err("empty artifact".into());
    }
    Ok(())
}
fn safe_release_path(path: &Path) -> bool {
    path.parent() == Some(Path::new(RELEASES))
        && path
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|s| canonical_version(s).is_ok())
}
fn switch_current(destination: &Path) -> Result<()> {
    if !safe_release_path(destination) {
        return Err("unsafe release destination".into());
    }
    #[cfg(unix)]
    {
        let temporary =
            Path::new("/opt/pi-pocket").join(format!(".current-{}", uuid::Uuid::new_v4()));
        std::os::unix::fs::symlink(destination, &temporary)?;
        std::fs::rename(&temporary, CURRENT)?;
        File::open("/opt/pi-pocket")?.sync_all()?;
        Ok(())
    }
    #[cfg(not(unix))]
    {
        Err("Linux updater required".into())
    }
}
async fn restart() -> Result<()> {
    let status = tokio::time::timeout(
        Duration::from_secs(90),
        Command::new("systemctl")
            .args(["restart", MAIN_UNIT])
            .status(),
    )
    .await??;
    if !status.success() {
        return Err("service restart failed".into());
    }
    Ok(())
}
/// Private local authenticated health/info/RPC probe, independent of TLS hostnames.
pub async fn control_server(manager: Arc<Manager>, secrets: Secrets) -> Result<()> {
    #[cfg(unix)]
    {
        let path = manager.config.state_dir.join("control.sock");
        if tokio::fs::try_exists(&path).await? {
            tokio::fs::remove_file(&path).await?;
        }
        let listener = tokio::net::UnixListener::bind(&path)?;
        use std::os::unix::fs::PermissionsExt;
        tokio::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600)).await?;
        loop {
            let (mut socket, _) = listener.accept().await?;
            let manager = manager.clone();
            let secrets = secrets.clone();
            tokio::spawn(async move {
                let mut reader = tokio::io::BufReader::new(&mut socket);
                let frame = tokio::time::timeout(
                    Duration::from_secs(5),
                    crate::storage::frame(&mut reader, 8192),
                )
                .await;
                let raw = match frame {
                    Ok(Ok(crate::storage::Frame::Data(raw))) => raw,
                    _ => return,
                };
                drop(reader);
                let request = match serde_json::from_slice::<Value>(&raw) {
                    Ok(value) => value,
                    Err(_) => return,
                };
                if !crate::api::constant_eq(request["token"].as_str().unwrap_or(""), &secrets.token)
                {
                    return;
                }
                let response = match request["operation"].as_str() {
                    Some("quiesce") => json!({"idle":manager.quiesce().await}),
                    Some("probe") => {
                        // During an update, only this authenticated, no-work get_state startup may bypass the new-work gate.
                        let ready = manager.probe().await;
                        json!({"status":"ok","serverVersion":VERSION,"protocolVersion":PROTOCOL,"piVersion":manager.pi_version,"rpcReady":ready})
                    }
                    _ => json!({"error":"invalid operation"}),
                };
                if let Ok(raw) = serde_json::to_vec(&response) {
                    let _ = socket.write_all(&raw).await;
                }
                let _ = socket.shutdown().await;
            });
        }
    }
    #[cfg(not(unix))]
    {
        let _ = (manager, secrets);
        Err("Linux required".into())
    }
}
