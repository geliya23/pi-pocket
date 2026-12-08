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
type Ws =
    tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;
async fn ws_for(server: &Server, id: &str) -> Ws {
    let mut request = format!(
        "{}/api/v1/events?sessionId={id}",
        server.url.replace("http://", "ws://")
    )
    .into_client_request()
    .unwrap();
    request.headers_mut().insert(
        "Authorization",
        format!("Bearer {}", server.token).parse().unwrap(),
    );
    connect_async(request).await.unwrap().0
}
async fn next_json(ws: &mut Ws) -> Value {
    let text = tokio::time::timeout(Duration::from_secs(5), ws.next())
        .await
        .unwrap()
        .unwrap()
        .unwrap()
        .into_text()
        .unwrap();
    serde_json::from_str(&text).unwrap()
}
async fn until_type(ws: &mut Ws, kind: &str) -> Value {
    for _ in 0..100 {
        let value = next_json(ws).await;
        assert_ne!(value["type"], "resync_required");
        if value["type"] == kind {
            return value;
        }
    }
    panic!("event type not received: {kind}")
}
async fn send_json(ws: &mut Ws, value: Value) {
    ws.send(Message::Text(value.to_string().into()))
        .await
        .unwrap();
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
    let snapshot = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(snapshot.contains("extension_ui_pending"));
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
        .error_for_status()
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
#[tokio::test(flavor = "current_thread")]
async fn extension_handled_prompt_recovers_settled_without_agent_events() {
    let server = Server::start().await;
    let client = reqwest::Client::new();
    let created: Value = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"fixture"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let id = created["sessionId"].as_str().unwrap();
    let mut ws = ws_for(&server, id).await;
    until_type(&mut ws, "extension_ui_pending").await;
    send_json(
        &mut ws,
        json!({"type":"rpc","id":"handled","record":{"type":"prompt","message":"fixture-handled"}}),
    )
    .await;
    let mut settled = false;
    for _ in 0..4 {
        let event = next_json(&mut ws).await;
        assert_ne!(event["record"]["type"], "agent_settled");
        if event["record"]["command"] == "get_state" && event["settled"] == true {
            settled = true;
            break;
        }
    }
    assert!(settled);
    // A different session can now be opened; no lifecycle event was fabricated.
    let switched = client
        .post(format!("{}/api/v1/sessions", server.url))
        .bearer_auth(&server.token)
        .json(&json!({"projectId":"fixture"}))
        .send()
        .await
        .unwrap();
    assert_eq!(switched.status(), 200);
}
/// fakePi verifies wire protocol only; it makes no claim about model reasoning.
#[tokio::test(flavor = "current_thread")]
async fn extension_ui_wire_snapshot_first_wins_and_commands_projection() {
    let server = Server::start().await;
    let client = reqwest::Client::new();
    let info: Value = client
        .get(format!("{}/api/v1/info", server.url))
        .bearer_auth(&server.token)
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert!(info["capabilities"]
        .as_array()
        .unwrap()
        .contains(&json!("extensionUi")));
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
    let mut ws = ws_for(&server, id).await;
    assert_eq!(next_json(&mut ws).await["type"], "hello");
    let empty = next_json(&mut ws).await;
    assert_eq!(empty["type"], "extension_ui_pending");
    assert!(empty.get("seq").is_none());
    send_json(
        &mut ws,
        json!({"type":"rpc","id":"ui-work","record":{"type":"prompt","message":"fixture-ui"}}),
    )
    .await;
    let mut methods = std::collections::HashSet::new();
    let mut expired = false;
    let mut cancelled = false;
    for _ in 0..30 {
        let event = next_json(&mut ws).await;
        assert_ne!(event["type"], "resync_required");
        if event["record"]["type"] == "extension_ui_request" {
            let record = &event["record"];
            assert!(record.get("secretPath").is_none());
            let method = record["method"].as_str().unwrap().to_string();
            if ["select", "confirm", "input", "editor"].contains(&method.as_str()) {
                assert!(
                    record["expiresAt"].as_u64().unwrap()
                        <= chrono::Utc::now().timestamp_millis() as u64 + 300000
                );
            }
            methods.insert(method);
        }
        if event["type"] == "extension_ui_resolved" && event["requestId"] == "ui-expired" {
            assert_eq!(event["status"], "expired");
            expired = true;
        }
        if event["record"]["type"] == "fixture_ui_received" {
            assert_eq!(
                event["record"]["record"],
                json!({"type":"extension_ui_response","id":"ui-expired","cancelled":true})
            );
            cancelled = true;
        }
        if methods.len() == 9 && expired && cancelled {
            break;
        }
    }
    assert_eq!(methods.len(), 9);
    assert!(expired && cancelled);
    ws.close(None).await.unwrap();
    drop(ws);
    let mut one = ws_for(&server, id).await;
    until_type(&mut one, "hello").await;
    let snapshot = until_type(&mut one, "extension_ui_pending").await;
    assert_eq!(snapshot["items"].as_array().unwrap().len(), 4);
    assert_eq!(snapshot["presentation"].as_array().unwrap().len(), 3);
    assert!(snapshot["presentation"]
        .as_array()
        .unwrap()
        .iter()
        .all(|v| v["method"] != "notify" && v["method"] != "set_editor_text"));
    assert!(snapshot["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|v| v["method"] != "set_editor_text"));
    let mut two = ws_for(&server, id).await;
    until_type(&mut two, "hello").await;
    until_type(&mut two, "extension_ui_pending").await;
    let invalid = json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":"ui-select","response":{"value":"not-member"}});
    send_json(&mut one, invalid).await;
    let rejected = until_type(&mut one, "extension_ui_rejected").await;
    assert_eq!(rejected["error"], "UI response unavailable");
    assert!(rejected.get("seq").is_none());
    let answer = json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":"ui-select","response":{"value":"A"}});
    let duplicate = json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":"ui-select","response":{"cancelled":true}});
    tokio::join!(send_json(&mut one, answer), send_json(&mut two, duplicate));
    let result_one = loop {
        let v = next_json(&mut one).await;
        if v["type"] == "extension_ui_ack" || v["type"] == "extension_ui_rejected" {
            break v;
        }
    };
    let result_two = loop {
        let v = next_json(&mut two).await;
        if v["type"] == "extension_ui_ack" || v["type"] == "extension_ui_rejected" {
            break v;
        }
    };
    assert_ne!(result_one["status"], result_two["status"]);
    assert!(result_one.get("seq").is_none());
    assert!(result_two.get("seq").is_none());
    for (request, response) in [
        ("ui-confirm", json!({"confirmed":false})),
        ("ui-input", json!({"value":"typed"})),
        ("ui-editor", json!({"cancelled":true})),
    ] {
        send_json(&mut one, json!({"type":"extension_ui_response","id":uuid::Uuid::new_v4().to_string(),"requestId":request,"response":response})).await;
        assert_eq!(
            until_type(&mut one, "extension_ui_ack").await["status"],
            "accepted"
        );
        let echoed = loop {
            let v = next_json(&mut one).await;
            if v["record"]["type"] == "fixture_ui_received"
                && v["record"]["record"]["id"] == request
            {
                break v;
            }
        };
        assert_eq!(echoed["record"]["record"]["type"], "extension_ui_response");
        assert!(echoed["record"]["record"].get("requestId").is_none());
    }
    send_json(
        &mut one,
        json!({"type":"rpc","id":"commands","record":{"type":"get_commands"}}),
    )
    .await;
    let commands = loop {
        let v = next_json(&mut one).await;
        if v["record"]["id"] == "commands" {
            break v;
        }
    };
    assert_eq!(
        commands["record"]["data"],
        json!({"commands":[{"name":"skill:demo","description":"Demo","source":"skill"}]})
    );
    one.close(None).await.unwrap();
    two.close(None).await.unwrap();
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
