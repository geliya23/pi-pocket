use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::{
    process::{Child, Command, Stdio},
    time::Duration,
};
use tokio_tungstenite::{
    connect_async,
    tungstenite::{client::IntoClientRequest, Message},
};

struct Server {
    child: Child,
    _dir: tempfile::TempDir,
    url: String,
    token: String,
    admin: String,
}
impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl Server {
    async fn start() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let socket = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = socket.local_addr().unwrap().port();
        drop(socket);
        let token = "c".repeat(40);
        let admin = "a".repeat(40);
        std::fs::write(dir.path().join("token"), &token).unwrap();
        std::fs::write(dir.path().join("admin"), &admin).unwrap();
        let fixture =
            std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/fake-pi.py");
        let config = json!({"bind":format!("127.0.0.1:{port}"),"piCommand":fixture,"tokenFile":dir.path().join("token"),"adminTokenFile":dir.path().join("admin"),"stateDir":dir.path().join("state"),"projects":[{"id":"fixture","name":"Fixture","path":dir.path()}],"idleTimeoutSeconds":2});
        let path = dir.path().join("config.json");
        std::fs::write(&path, serde_json::to_vec(&config).unwrap()).unwrap();
        let child = Command::new(env!("CARGO_BIN_EXE_pi-pocket-server"))
            .arg("serve")
            .arg("--config")
            .arg(path)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap();
        let server = Self {
            child,
            _dir: dir,
            url: format!("http://127.0.0.1:{port}"),
            token,
            admin,
        };
        let client = reqwest::Client::new();
        for _ in 0..100 {
            if client
                .get(format!("{}/health", server.url))
                .send()
                .await
                .is_ok()
            {
                return server;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        panic!("server did not start")
    }
}
#[tokio::test(flavor = "current_thread")]
async fn auth_before_pi_and_admin_separation() {
    let server = Server::start().await;
    let client = reqwest::Client::new();
    assert_eq!(
        client
            .get(format!("{}/api/v1/info", server.url))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        client
            .post(format!("{}/api/v1/sessions", server.url))
            .json(&json!({"projectId":"fixture"}))
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        client
            .get(format!("{}/api/v1/updates/status", server.url))
            .bearer_auth(&server.token)
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        client
            .get(format!("{}/api/v1/info", server.url))
            .bearer_auth(&server.admin)
            .send()
            .await
            .unwrap()
            .status(),
        401
    );
    assert_eq!(
        client
            .get(format!("{}/api/v1/updates/status", server.url))
            .bearer_auth(&server.admin)
            .send()
            .await
            .unwrap()
            .status(),
        200
    );
    assert!(!server._dir.path().join("state/sessions/fixture").exists());
    let response = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"../../etc"}))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), 400);
}
#[tokio::test(flavor = "current_thread")]
async fn prompt_survives_disconnect_and_settles_before_idle() {
    let server = Server::start().await;
    let client = reqwest::Client::new();
    let created: Value = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"fixture"}))
        .send()
        .await
        .unwrap()
        .error_for_status()
        .unwrap()
        .json()
        .await
        .unwrap();
    let id = created["sessionId"].as_str().unwrap();
    let mut request = format!(
        "{}/api/v1/events?sessionId={id}&since=0",
        server.url.replace("http://", "ws://")
    )
    .into_client_request()
    .unwrap();
    request.headers_mut().insert(
        "Authorization",
        format!("Bearer {}", server.token).parse().unwrap(),
    );
    let (mut ws, _) = connect_async(request).await.unwrap();
    let hello = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(hello.contains("hello"));
    ws.send(Message::Text(
        json!({"type":"rpc","id":"test-prompt-id","record":{"type":"prompt","message":"test"}})
            .to_string()
            .into(),
    ))
    .await
    .unwrap();
    let response = tokio::time::timeout(Duration::from_secs(3), ws.next())
        .await
        .unwrap()
        .unwrap()
        .unwrap()
        .into_text()
        .unwrap();
    assert!(response.contains("test-prompt-id"));
    let conflict = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"fixture"}))
        .send()
        .await
        .unwrap();
    assert_eq!(conflict.status(), 409);
    ws.close(None).await.unwrap();
    drop(ws);
    tokio::time::sleep(Duration::from_millis(1000)).await;
    let history: Value = client
        .get(format!("{}/api/v1/sessions/{id}/history", server.url))
        .bearer_auth(&server.token)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(history["items"][0]["message"]["role"], "assistant");
    assert!(history["seq"].as_u64().unwrap() >= 4);
    // The child reaches agent_settled and remains reusable until its idle TTL.
    let resumed = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"fixture","resumeSessionId":id}))
        .send()
        .await
        .unwrap();
    assert_eq!(resumed.status(), 200);
}
#[tokio::test]
async fn image_magic_limit_and_opaque_filename() {
    let server = Server::start().await;
    let client = reqwest::Client::new();
    let bad = client
        .post(format!("{}/api/v1/attachments", server.url))
        .bearer_auth(&server.token)
        .header("Content-Type", "image/png")
        .body("not an image")
        .send()
        .await
        .unwrap();
    assert_eq!(bad.status(), 400);
    let good: Value = client
        .post(format!("{}/api/v1/attachments", server.url))
        .bearer_auth(&server.token)
        .header("Content-Type", "image/png")
        .header("X-Filename", "../../config.json")
        .body(b"\x89PNG\r\n\x1a\nfixture".to_vec())
        .send()
        .await
        .unwrap()
        .error_for_status()
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(!good["name"].as_str().unwrap().contains('/'));
    let big = client
        .post(format!("{}/api/v1/attachments", server.url))
        .bearer_auth(&server.token)
        .header("Content-Type", "image/png")
        .body(vec![0; 4 * 1024 * 1024 + 1])
        .send()
        .await;
    // Hyper may return the early 413 and close before reqwest finishes the oversized body.
    match big {
        Ok(response) => assert_eq!(response.status(), 413),
        Err(error) => assert!(error.is_body() || error.is_request()),
    }
}
