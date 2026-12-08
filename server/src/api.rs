use crate::{
    config::{Config, Secrets, MAX_IMAGE, PROTOCOL, VERSION},
    rpc::{Active, Manager},
    storage,
    update::Updater,
};
use axum::{
    body::Body,
    extract::{
        ws::{Message, WebSocket},
        DefaultBodyLimit, Path, Query, Request, State, WebSocketUpgrade,
    },
    http::{HeaderMap, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use futures_util::StreamExt;
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    sync::{atomic::Ordering, Arc},
    time::Instant,
};
use subtle::ConstantTimeEq;
use tokio::io::AsyncWriteExt;

#[derive(Clone)]
pub struct App {
    pub manager: Arc<Manager>,
    pub config: Arc<Config>,
    pub secrets: Secrets,
    pub updater: Arc<Updater>,
    pub uploads: Arc<tokio::sync::Mutex<()>>,
    pub viewers: Arc<tokio::sync::Semaphore>,
}
pub struct ApiError(StatusCode, &'static str, String);
impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (
            self.0,
            Json(json!({"error":{"code":self.1,"message":self.2}})),
        )
            .into_response()
    }
}
fn bad(message: impl Into<String>) -> ApiError {
    ApiError(StatusCode::BAD_REQUEST, "invalid_request", message.into())
}
fn internal() -> ApiError {
    ApiError(
        StatusCode::INTERNAL_SERVER_ERROR,
        "internal_error",
        "Operation failed; no secrets are included in diagnostics".into(),
    )
}
fn bridge_error(error: impl std::fmt::Display) -> ApiError {
    let message = error.to_string();
    if message.starts_with("busy:") || message.starts_with("updating:") {
        ApiError(StatusCode::CONFLICT, "busy", message)
    } else {
        bad(message)
    }
}
pub fn constant_eq(input: &str, expected: &str) -> bool {
    input.as_bytes().ct_eq(expected.as_bytes()).into()
}
async fn auth(State(app): State<App>, request: Request, next: Next) -> Response {
    let admin = request.uri().path().starts_with("/api/v1/updates/");
    let secret = if admin {
        &app.secrets.admin
    } else {
        &app.secrets.token
    };
    let valid = request
        .headers()
        .get("authorization")
        .and_then(|h| h.to_str().ok())
        .and_then(|h| h.strip_prefix("Bearer "))
        .is_some_and(|token| constant_eq(token, secret));
    if !valid {
        return ApiError(
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "Bearer authentication required".into(),
        )
        .into_response();
    }
    let response = next.run(request).await;
    let status = response.status();
    if (status.is_client_error() || status.is_server_error())
        && !response
            .headers()
            .get("content-type")
            .and_then(|h| h.to_str().ok())
            .is_some_and(|mime| mime.starts_with("application/json"))
    {
        return ApiError(
            status,
            "invalid_request",
            "Request was rejected by the HTTP protocol validator".into(),
        )
        .into_response();
    }
    response
}
pub fn router(app: App) -> Router {
    let api = Router::new()
        .route("/api/v1/info", get(info))
        .route("/api/v1/projects", get(projects))
        .route("/api/v1/sessions", get(sessions).post(create_session))
        .route("/api/v1/sessions/{id}/history", get(history))
        .route(
            "/api/v1/attachments",
            post(attachment).layer(DefaultBodyLimit::disable()),
        )
        .route("/api/v1/media/{id}", get(media))
        .route("/api/v1/events", get(events))
        .route("/api/v1/updates/server", get(update_report))
        .route("/api/v1/updates/status", get(update_status))
        .route("/api/v1/updates/check", post(update_check))
        .route("/api/v1/updates/download", post(update_download))
        .route("/api/v1/updates/apply", post(update_apply))
        .route("/api/v1/updates/cancel", post(update_cancel))
        .layer(DefaultBodyLimit::max(256 * 1024))
        .route_layer(middleware::from_fn_with_state(app.clone(), auth));
    Router::new()
        .route("/health", get(|| async { Json(json!({"status":"ok"})) }))
        .merge(api)
        .with_state(app)
}
async fn info(State(app): State<App>) -> Json<Value> {
    Json(
        json!({"serverVersion":VERSION,"protocolVersion":PROTOCOL,"piVersion":app.manager.pi_version,"capabilities":["rpc","images","history","replay","serverUpdates","extensionUi","mediaRefs"]}),
    )
}
// This endpoint accepts only an opaque UUID; no path, URL proxy or redirect.
// The enclosing API middleware authenticates with the connection token, not admin.
async fn media(State(app): State<App>, Path(id): Path<String>) -> Result<Response, ApiError> {
    let (mime, bytes) = app.manager.media.read(&id).await.ok_or_else(|| {
        ApiError(
            StatusCode::NOT_FOUND,
            "media_unavailable",
            "Image unavailable or expired".into(),
        )
    })?;
    let mut response = bytes.into_response();
    let headers = response.headers_mut();
    headers.insert("content-type", mime.parse().map_err(|_| internal())?);
    headers.insert(
        "cache-control",
        "private, no-store".parse().map_err(|_| internal())?,
    );
    headers.insert(
        "x-content-type-options",
        "nosniff".parse().map_err(|_| internal())?,
    );
    Ok(response)
}
async fn projects(State(app): State<App>) -> Json<Value> {
    Json(
        json!({"projects":app.config.projects.iter().map(|p|json!({"id":p.id,"name":p.name,"path":p.path})).collect::<Vec<_>>()}),
    )
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Page {
    project_id: Option<String>,
    q: Option<String>,
    before: Option<String>,
    limit: Option<usize>,
}
async fn sessions(
    State(app): State<App>,
    Query(page): Query<Page>,
) -> Result<Json<Value>, ApiError> {
    let project = page
        .project_id
        .ok_or_else(|| bad("projectId is required"))?;
    if app.config.project(&project).is_none() {
        return Err(bad("unknown project"));
    }
    let active = app.manager.active.lock().await.clone();
    let active = active
        .as_ref()
        .filter(|a| a.project == project && !a.exited.load(Ordering::SeqCst))
        .map(|a| storage::ActiveSession {
            id: a.id.clone(),
            project: a.project.clone(),
            updated: a.opened_at.clone(),
        });
    storage::paged_sessions(
        &app.config,
        &project,
        page.before.as_deref(),
        page.limit.unwrap_or(50).clamp(1, 100),
        active.as_ref(),
        page.q.as_deref(),
    )
    .await
    .map(Json)
    .map_err(|error| {
        if error.to_string() == "session_index_limit" {
            ApiError(
                StatusCode::UNPROCESSABLE_ENTITY,
                "session_index_limit",
                "Session index limit exceeded".into(),
            )
        } else {
            bridge_error(error)
        }
    })
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Create {
    project_id: String,
    resume_session_id: Option<String>,
}
async fn create_session(
    State(app): State<App>,
    Json(create): Json<Create>,
) -> Result<Json<Value>, ApiError> {
    let active = app
        .manager
        .open(&create.project_id, create.resume_session_id.as_deref())
        .await
        .map_err(bridge_error)?;
    Ok(Json(
        json!({"sessionId":active.id,"projectId":active.project}),
    ))
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct HistoryQuery {
    before: Option<String>,
    branch_id: Option<String>,
    limit: Option<usize>,
}
async fn history(
    State(app): State<App>,
    Path(id): Path<String>,
    Query(page): Query<HistoryQuery>,
) -> Result<Json<Value>, ApiError> {
    let active = app
        .manager
        .active
        .lock()
        .await
        .clone()
        .filter(|active| active.id == id && !active.exited.load(Ordering::SeqCst));
    // Replay from BEFORE disk acquisition. Events racing this read must not be skipped.
    let seq = active
        .as_ref()
        .map(|active| active.seq.load(Ordering::SeqCst))
        .unwrap_or(0);
    let located = storage::locate(&app.config, &id)
        .await
        .map_err(|_| internal())?;
    let (path, project) = match located {
        Some(session) => (session.path, session.project),
        None => match &active {
            Some(active) => (
                app.config
                    .sessions_dir(&active.project)
                    .join(format!("{id}.jsonl")),
                active.project.clone(),
            ),
            None => {
                return Err(ApiError(
                    StatusCode::NOT_FOUND,
                    "not_found",
                    "Unknown session".into(),
                ))
            }
        },
    };
    if active
        .as_ref()
        .is_some_and(|active| active.project != project)
    {
        return Err(ApiError(
            StatusCode::CONFLICT,
            "history_changed",
            "History changed; synchronize again".into(),
        ));
    }
    storage::history(storage::HistoryRequest {
        path: &path,
        project: &project,
        session: &id,
        before: page.before.as_deref(),
        branch_id: page.branch_id.as_deref(),
        limit: page.limit.unwrap_or(50).clamp(1, 100),
        seq,
        manager: &app.manager,
        active,
        media: &app.manager.media,
    })
    .await
    .map(Json)
    .map_err(|error| {
        let (status, code, message) = match error {
            storage::HistoryError::InvalidCursor => (
                StatusCode::BAD_REQUEST,
                "invalid_request",
                "Invalid history cursor",
            ),
            storage::HistoryError::Changed => (
                StatusCode::CONFLICT,
                "history_changed",
                "History changed; synchronize again",
            ),
            storage::HistoryError::Unavailable => (
                StatusCode::SERVICE_UNAVAILABLE,
                "history_unavailable",
                "History temporarily unavailable; try again",
            ),
            storage::HistoryError::InvalidHistory => (
                StatusCode::CONFLICT,
                "invalid_history",
                "History cannot be read safely",
            ),
            storage::HistoryError::Limit => (
                StatusCode::PAYLOAD_TOO_LARGE,
                "history_limit",
                "History exceeds safe limits",
            ),
        };
        ApiError(status, code, message.into())
    })
}
async fn attachment(
    State(app): State<App>,
    headers: HeaderMap,
    body: Body,
) -> Result<Json<Value>, ApiError> {
    let _upload = app.uploads.try_lock().map_err(|_| {
        ApiError(
            StatusCode::TOO_MANY_REQUESTS,
            "upload_busy",
            "An upload is already in progress".into(),
        )
    })?;
    let mime = headers
        .get("content-type")
        .and_then(|h| h.to_str().ok())
        .unwrap_or("")
        .to_string();
    if !matches!(mime.as_str(), "image/jpeg" | "image/png" | "image/webp") {
        return Err(ApiError(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "image_required",
            "Only JPEG, PNG and WebP are allowed".into(),
        ));
    }
    if headers
        .get("content-length")
        .and_then(|h| h.to_str().ok())
        .and_then(|s| s.parse::<u64>().ok())
        .is_some_and(|n| n > MAX_IMAGE as u64)
    {
        return Err(ApiError(
            StatusCode::PAYLOAD_TOO_LARGE,
            "image_too_large",
            "Image limit is 4 MiB".into(),
        ));
    }
    let dir = app.config.state_dir.join("attachments");
    let mut entries = tokio::fs::read_dir(&dir).await.map_err(|_| internal())?;
    let mut count = 0;
    let mut occupied = 0u64;
    while let Some(entry) = entries.next_entry().await.map_err(|_| internal())? {
        let meta = entry.metadata().await.map_err(|_| internal())?;
        if meta
            .modified()
            .ok()
            .and_then(|t| t.elapsed().ok())
            .is_some_and(|age| age.as_secs() > 86400)
        {
            let path = entry.path();
            if path.parent() == Some(dir.as_path())
                && uuid::Uuid::parse_str(&entry.file_name().to_string_lossy()).is_ok()
            {
                let _ = tokio::fs::remove_file(path).await;
            }
            continue;
        }
        count += 1;
        occupied += meta.len();
    }
    if count >= 128 || occupied >= 64 * 1024 * 1024 {
        return Err(ApiError(
            StatusCode::INSUFFICIENT_STORAGE,
            "attachment_quota",
            "Attachment storage is full".into(),
        ));
    }
    let id = uuid::Uuid::new_v4().to_string();
    let path = dir.join(&id);
    let mut options = tokio::fs::OpenOptions::new();
    options.create_new(true).write(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut file = options.open(&path).await.map_err(|_| internal())?;
    let result = async {
        let mut stream = body.into_data_stream();
        let mut size = 0;
        let mut prefix = Vec::new();
        while let Some(chunk) = stream.next().await {
            let chunk = chunk.map_err(|_| bad("upload interrupted"))?;
            size += chunk.len();
            if size > MAX_IMAGE {
                return Err(ApiError(
                    StatusCode::PAYLOAD_TOO_LARGE,
                    "image_too_large",
                    "Image limit is 4 MiB".into(),
                ));
            }
            let needed = 12usize.saturating_sub(prefix.len());
            prefix.extend_from_slice(&chunk[..needed.min(chunk.len())]);
            file.write_all(&chunk).await.map_err(|_| internal())?;
        }
        if crate::rpc::image_mime(&prefix) != Some(mime.as_str()) {
            return Err(bad("Image signature does not match Content-Type"));
        }
        file.sync_all().await.map_err(|_| internal())?;
        Ok(size)
    }
    .await;
    drop(file);
    match result {
        Ok(size) => {
            let extension = match mime.as_str() {
                "image/jpeg" => "jpg",
                "image/png" => "png",
                _ => "webp",
            };
            Ok(Json(
                json!({"id":id,"mime":mime,"size":size,"name":format!("{id}.{extension}")}),
            ))
        }
        Err(error) => {
            let _ = tokio::fs::remove_file(path).await;
            Err(error)
        }
    }
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Events {
    session_id: String,
    since: Option<u64>,
}
async fn events(
    State(app): State<App>,
    Query(query): Query<Events>,
    ws: WebSocketUpgrade,
) -> Result<Response, ApiError> {
    let permit = app.viewers.clone().try_acquire_owned().map_err(|_| {
        ApiError(
            StatusCode::TOO_MANY_REQUESTS,
            "viewers_full",
            "Maximum four event viewers".into(),
        )
    })?;
    let existing = app
        .manager
        .active
        .lock()
        .await
        .clone()
        .filter(|a| a.id == query.session_id && !a.exited.load(Ordering::SeqCst));
    let active = match existing {
        Some(active) => active,
        None => {
            let session = storage::locate(&app.config, &query.session_id)
                .await
                .map_err(|_| internal())?
                .ok_or_else(|| bad("unknown session"))?;
            app.manager
                .open(&session.project, Some(&session.id))
                .await
                .map_err(bridge_error)?
        }
    };
    Ok(ws
        .max_message_size(256 * 1024)
        .max_frame_size(256 * 1024)
        .on_upgrade(move |socket| async move {
            let _permit = permit;
            websocket(socket, app, active, query.since).await;
        }))
}
struct Viewer(Arc<Active>);
impl Drop for Viewer {
    fn drop(&mut self) {
        self.0.viewers.fetch_sub(1, Ordering::SeqCst);
    }
}
async fn send(socket: &mut WebSocket, value: &Value) -> bool {
    let Ok(raw) = serde_json::to_string(value) else {
        return false;
    };
    matches!(
        tokio::time::timeout(
            std::time::Duration::from_secs(15),
            socket.send(Message::Text(raw.into()))
        )
        .await,
        Ok(Ok(()))
    )
}
async fn websocket(mut socket: WebSocket, app: App, active: Arc<Active>, since: Option<u64>) {
    active.viewers.fetch_add(1, Ordering::SeqCst);
    let _viewer = Viewer(active.clone());
    let mut receiver = active.live.subscribe();
    let initial = active.seq.load(Ordering::SeqCst);
    if !send(&mut socket,&json!({"type":"hello","protocolVersion":PROTOCOL,"serverVersion":VERSION,"sessionId":active.id,"seq":initial})).await{return;}
    let mut last = since.unwrap_or(initial);
    if let Some(since) = since {
        match active.replay(since).await {
            Some(events) => {
                for event in events {
                    last = event["seq"].as_u64().unwrap_or(last);
                    if !send(&mut socket, event.as_ref()).await {
                        return;
                    }
                }
            }
            None => {
                let _ = send(
                    &mut socket,
                    &json!({"type":"resync_required","sessionId":active.id,"seq":initial}),
                )
                .await;
                last = initial;
            }
        }
    }
    if !send(&mut socket, &active.ui_snapshot().await).await {
        return;
    }
    loop {
        tokio::select! {
            message=socket.recv()=>match message {
                Some(Ok(Message::Text(text)))=>{
                    let value=serde_json::from_str::<Value>(&text);
                    if let Ok(value)=value {
                        if value["type"] == "extension_ui_response" {
                            let accepted = active.ui_response(&value).await;
                            let id = crate::extension_ui::bounded(&value["id"], 128).unwrap_or("");
                            let request_id = crate::extension_ui::bounded(&value["requestId"], 128).unwrap_or("");
                            let mut reply = json!({"type":if accepted {"extension_ui_ack"} else {"extension_ui_rejected"},"sessionId":active.id,"id":id,"requestId":request_id,"status":if accepted {"accepted"} else {"rejected"}});
                            if !accepted { reply["error"] = json!("UI response unavailable"); }
                            if !send(&mut socket, &reply).await { break; }
                            if !accepted && !send(&mut socket, &active.ui_snapshot().await).await { break; }
                            continue;
                        }
                        let id=value["id"].as_str().unwrap_or("").to_string();
                        let attachments=value.get("attachmentIds").map(|ids|serde_json::from_value::<Vec<String>>(ids.clone())).transpose();
                        let result=if value["type"]!="rpc" {Err("expected rpc envelope".into())} else if let Ok(attachments)=attachments {app.manager.send_command(&active,id.clone(),value["record"].clone(),attachments.unwrap_or_default()).await} else {Err("invalid attachmentIds".into())};
                        if result.is_err() {
                            active.emit(json!({"type":"rpc","record":{"type":"response","id":id,"command":value["record"]["type"],"success":false,"error":"Bridge rejected command (busy, invalid, exited, or queue full); not accepted"}})).await;
                        }
                    } else {let _=send(&mut socket,&json!({"error":{"code":"invalid_json","message":"Expected a JSON RPC envelope"}})).await;}
                },
                Some(Ok(Message::Ping(data)))=>{if socket.send(Message::Pong(data)).await.is_err(){break;}},
                Some(Ok(Message::Pong(_)))=>{},
                _=>break,
            },
            event=receiver.recv()=>match event {
                Ok(value)=>{
                    if value["type"] == "resync_required" {
                        let _ = send(&mut socket, value.as_ref()).await;
                        break;
                    }
                    let seq=value["seq"].as_u64().unwrap_or(0);
                    if seq>last {if !send(&mut socket,value.as_ref()).await{break;}last=seq;}
                },
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_))=>{let _=send(&mut socket,&json!({"type":"resync_required","sessionId":active.id,"seq":active.seq.load(Ordering::SeqCst)})).await;break;},
                Err(_)=>break,
            }
        }
    }
    *active.touched.lock().await = Instant::now();
}
async fn update_report(State(app): State<App>) -> Result<Json<Value>, ApiError> {
    app.updater.report().await.map(Json).map_err(|_| internal())
}
async fn update_status(State(app): State<App>) -> Result<Json<Value>, ApiError> {
    app.updater
        .state()
        .await
        .and_then(|s| Ok(serde_json::to_value(s)?))
        .map(Json)
        .map_err(|_| internal())
}
async fn update_check(State(app): State<App>) -> Result<Json<Value>, ApiError> {
    app.updater
        .check()
        .await
        .and_then(|s| Ok(serde_json::to_value(s)?))
        .map(Json)
        .map_err(|_| {
            ApiError(
                StatusCode::BAD_GATEWAY,
                "update_check_failed",
                "Signed release check failed".into(),
            )
        })
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Download {
    version: Option<String>,
}
async fn update_download(
    State(app): State<App>,
    Json(body): Json<Download>,
) -> Result<Json<Value>, ApiError> {
    app.updater
        .download(body.version.as_deref())
        .await
        .and_then(|s| Ok(serde_json::to_value(s)?))
        .map(Json)
        .map_err(|_| bad("Signed release download failed or is incompatible"))
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Apply {
    version: String,
    confirm: bool,
}
async fn update_apply(
    State(app): State<App>,
    Json(body): Json<Apply>,
) -> Result<Json<Value>, ApiError> {
    app.updater.apply(&body.version,body.confirm).await.and_then(|s|Ok(serde_json::to_value(s)?)).map(Json).map_err(|_|ApiError(StatusCode::CONFLICT,"update_apply_failed","Version must be downloaded, compatible and explicitly confirmed; systemd updater must be available".into()))
}
async fn update_cancel(State(app): State<App>) -> Result<Json<Value>, ApiError> {
    app.updater
        .cancel()
        .await
        .and_then(|s| Ok(serde_json::to_value(s)?))
        .map(Json)
        .map_err(|_| {
            ApiError(
                StatusCode::CONFLICT,
                "update_applying",
                "Application already reached its atomic stage".into(),
            )
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn tokens_are_compared_exactly() {
        assert!(constant_eq("abc", "abc"));
        assert!(!constant_eq("abc", "abd"));
        assert!(!constant_eq("abc", "abcd"));
    }
}
