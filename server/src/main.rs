mod api;
mod config;
mod extension_ui;
mod history;
mod media;
mod metadata;
mod rpc;
mod storage;
mod update;

use clap::{Parser, Subcommand};
use config::{Config, Result};
use std::{
    path::PathBuf,
    sync::{atomic::Ordering, Arc},
    time::Duration,
};

#[derive(Parser)]
#[command(
    name = "pi-pocket-server",
    version,
    about = "Authenticated, bounded Pi RPC bridge"
)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}
#[derive(Subcommand)]
enum Commands {
    Serve {
        #[arg(long)]
        config: PathBuf,
    },
    Update {
        #[command(subcommand)]
        action: UpdateCommand,
    },
}
#[derive(Subcommand)]
enum UpdateCommand {
    Check {
        #[arg(long)]
        config: PathBuf,
    },
    Download {
        #[arg(long)]
        config: PathBuf,
        #[arg(long)]
        target_version: Option<String>,
    },
    Apply {
        #[arg(long)]
        config: PathBuf,
        #[arg(long)]
        target_version: Option<String>,
        #[arg(long)]
        confirm: bool,
    },
    Status {
        #[arg(long)]
        config: PathBuf,
    },
    Cancel {
        #[arg(long)]
        config: PathBuf,
    },
    Execute {
        #[arg(long)]
        config: PathBuf,
    },
}
#[tokio::main(flavor = "current_thread")]
async fn main() {
    // Explicit portable ring provider: no OpenSSL and no aws-lc native build dependency.
    #[allow(deprecated)]
    let _ = rustls::crypto::ring::default_provider().install_default();
    let cli = Cli::parse();
    if run(cli).await.is_err() {
        // Do not log request/config/child contents or bearer tokens, even on errors.
        eprintln!("pi-pocket-server: operation failed (configuration, Pi, network, or update validation); no request data logged");
        std::process::exit(1);
    }
}
async fn run(cli: Cli) -> Result<()> {
    match cli.command {
        Commands::Serve { config } => serve(config).await,
        Commands::Update { action } => {
            let path = match &action {
                UpdateCommand::Check { config }
                | UpdateCommand::Download { config, .. }
                | UpdateCommand::Apply { config, .. }
                | UpdateCommand::Status { config }
                | UpdateCommand::Cancel { config }
                | UpdateCommand::Execute { config } => config.clone(),
            };
            let (config, secrets) = Config::load(&path).await?;
            let config = Arc::new(config);
            let manager = rpc::Manager::new(config.clone()).await?;
            let updater = update::Updater::new(config, secrets, path, manager.pi_version.clone())?;
            let state = match action {
                UpdateCommand::Check { .. } => updater.check().await?,
                UpdateCommand::Download { target_version, .. } => {
                    updater.download(target_version.as_deref()).await?
                }
                UpdateCommand::Apply {
                    target_version,
                    confirm,
                    ..
                } => {
                    let version = target_version
                        .or(updater.state().await?.target_version)
                        .ok_or("no downloaded version")?;
                    updater.apply(&version, confirm).await?
                }
                UpdateCommand::Status { .. } => updater.state().await?,
                UpdateCommand::Cancel { .. } => updater.cancel().await?,
                UpdateCommand::Execute { .. } => {
                    updater.execute().await?;
                    updater.state().await?
                }
            };
            println!("{}", serde_json::to_string(&state)?);
            Ok(())
        }
    }
}
async fn serve(path: PathBuf) -> Result<()> {
    let (config, secrets) = Config::load(&path).await?;
    let config = Arc::new(config);
    // A service lock prevents two main services from owning independent Pi processes.
    let service_lock = std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(config.state_dir.join("serve.lock"))?;
    fs2::FileExt::try_lock_exclusive(&service_lock)
        .map_err(|_| "another main service is running")?;
    let manager = rpc::Manager::new(config.clone()).await?;
    let updater = update::Updater::new(
        config.clone(),
        secrets.clone(),
        path,
        manager.pi_version.clone(),
    )?;
    updater.reconcile_gate().await?;
    let app = api::router(api::App {
        manager: manager.clone(),
        config: config.clone(),
        secrets: secrets.clone(),
        updater,
        uploads: Arc::new(tokio::sync::Mutex::new(())),
        viewers: Arc::new(tokio::sync::Semaphore::new(4)),
    });
    let idle = manager.clone();
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(Duration::from_secs(1));
        loop {
            interval.tick().await;
            idle.idle_tick().await;
        }
    });
    let control = manager.clone();
    tokio::spawn(async move {
        let _ = update::control_server(control, secrets).await;
    });
    let address: std::net::SocketAddr = config.bind.parse()?;
    if let (Some(cert), Some(key)) = (&config.tls_cert_file, &config.tls_key_file) {
        let tls = axum_server::tls_rustls::RustlsConfig::from_pem_file(cert, key).await?;
        let handle = axum_server::Handle::new();
        let stop = handle.clone();
        tokio::spawn(async move {
            shutdown(manager).await;
            stop.graceful_shutdown(Some(Duration::from_secs(15)));
        });
        axum_server::bind_rustls(address, tls)
            .handle(handle)
            .serve(app.into_make_service())
            .await?;
    } else {
        let listener = tokio::net::TcpListener::bind(address).await?;
        axum::serve(listener, app)
            .with_graceful_shutdown(shutdown(manager))
            .await?;
    }
    drop(service_lock);
    Ok(())
}
async fn shutdown(manager: Arc<rpc::Manager>) {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        if let Ok(mut terminate) = signal(SignalKind::terminate()) {
            tokio::select! {_=tokio::signal::ctrl_c()=>{},_=terminate.recv()=>{}}
        } else {
            let _ = tokio::signal::ctrl_c().await;
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
    manager.draining.store(true, Ordering::SeqCst);
    // SIGTERM drains, never forces a task kill. Deployment must allow an unlimited stop timeout.
    while !manager.shutdown_if_idle().await {
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}
