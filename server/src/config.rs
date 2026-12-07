use serde::Deserialize;
use std::{
    collections::HashSet,
    path::{Path, PathBuf},
    sync::Arc,
};

pub type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const PROTOCOL: u32 = 1;
pub const MAX_FRAME: usize = 1024 * 1024;
pub const MAX_IMAGE: usize = 4 * 1024 * 1024;

#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Project {
    pub id: String,
    pub name: String,
    pub path: PathBuf,
}
#[derive(Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Config {
    #[serde(default = "default_bind")]
    pub bind: String,
    #[serde(default = "default_pi")]
    pub pi_command: String,
    pub token_file: PathBuf,
    pub admin_token_file: PathBuf,
    pub state_dir: PathBuf,
    pub projects: Vec<Project>,
    #[serde(default = "default_idle")]
    pub idle_timeout_seconds: u64,
    pub tls_cert_file: Option<PathBuf>,
    pub tls_key_file: Option<PathBuf>,
    pub update_public_key_file: Option<PathBuf>,
    pub update_service_name: Option<String>,
}
fn default_bind() -> String {
    "127.0.0.1:8787".into()
}
fn default_pi() -> String {
    "pi".into()
}
fn default_idle() -> u64 {
    300
}
#[derive(Clone)]
pub struct Secrets {
    pub token: Arc<str>,
    pub admin: Arc<str>,
}
impl Config {
    pub async fn load(path: &Path) -> Result<(Self, Secrets)> {
        let raw = tokio::fs::read(path).await?;
        if raw.len() > 128 * 1024 {
            return Err("configuration too large".into());
        }
        let mut config: Self = serde_json::from_slice(&raw)?;
        if !config.state_dir.is_absolute() {
            return Err("stateDir must be absolute".into());
        }
        if config.tls_cert_file.is_some() != config.tls_key_file.is_some() {
            return Err("TLS certificate and key must be supplied together".into());
        }
        let addr: std::net::SocketAddr = config.bind.parse()?;
        if !addr.ip().is_loopback() && config.tls_cert_file.is_none() {
            return Err("non-loopback bind requires TLS".into());
        }
        let mut ids = HashSet::new();
        for project in &mut config.projects {
            if !safe_id(&project.id) || !ids.insert(project.id.clone()) {
                return Err("invalid or duplicate project id".into());
            }
            project.path = tokio::fs::canonicalize(&project.path).await?;
            if !tokio::fs::metadata(&project.path).await?.is_dir() {
                return Err("project must be a directory".into());
            }
        }
        // The updater may only start this fixed unit; configuration is not a command escape hatch.
        if config
            .update_service_name
            .as_deref()
            .unwrap_or("pi-pocket-update.service")
            != "pi-pocket-update.service"
        {
            return Err("updateServiceName must be pi-pocket-update.service".into());
        }
        let token = read_secret(&config.token_file).await?;
        let admin = read_secret(&config.admin_token_file).await?;
        if token == admin {
            return Err("connection and admin tokens must differ".into());
        }
        private_dir(&config.state_dir).await?;
        private_dir(&config.state_dir.join("sessions")).await?;
        private_dir(&config.state_dir.join("attachments")).await?;
        private_dir(&config.state_dir.join("updates")).await?;
        Ok((
            config,
            Secrets {
                token: token.into(),
                admin: admin.into(),
            },
        ))
    }
    pub fn project(&self, id: &str) -> Option<&Project> {
        self.projects.iter().find(|p| p.id == id)
    }
    pub fn sessions_dir(&self, project: &str) -> PathBuf {
        self.state_dir.join("sessions").join(project)
    }
}
pub fn safe_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 128
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}
async fn read_secret(path: &Path) -> Result<String> {
    let raw = tokio::fs::read(path).await?;
    if raw.len() > 4096 {
        return Err("invalid token length".into());
    }
    let token = String::from_utf8(raw)?.trim().to_owned();
    if token.len() < 32
        || token
            .bytes()
            .any(|b| b.is_ascii_whitespace() || b.is_ascii_control())
    {
        return Err("tokens must contain at least 32 non-whitespace bytes".into());
    }
    Ok(token)
}
pub async fn private_dir(path: &Path) -> Result<()> {
    tokio::fs::create_dir_all(path).await?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        tokio::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700)).await?;
    }
    Ok(())
}
