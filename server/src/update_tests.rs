use super::*;
use p256::{
    ecdsa::{signature::Signer, SigningKey},
    pkcs8::{EncodePublicKey, LineEnding},
};

fn sample() -> Vec<u8> {
    serde_json::to_vec(&json!({"schemaVersion":1,"channel":"stable","repository":REPOSITORY,"version":"0.2.0","protocolVersion":1,"minServerVersion":"0.1.0","minPiVersion":"1.8.0","assets":[]})).unwrap()
}
#[test]
fn ecdsa_verifies_exact_manifest_bytes_and_der_only() {
    let signing = SigningKey::from_slice(&[7u8; 32]).unwrap();
    let pem = signing
        .verifying_key()
        .to_public_key_pem(LineEnding::LF)
        .unwrap();
    let raw = sample();
    let signature: Signature = signing.sign(&raw);
    assert!(verify_manifest(&raw, signature.to_der().as_bytes(), &pem).is_ok());
    let mut altered = raw.clone();
    altered.push(b' ');
    assert!(verify_manifest(&altered, signature.to_der().as_bytes(), &pem).is_err());
    assert!(verify_manifest(&raw, signature.to_bytes().as_ref(), &pem).is_err());
}
#[test]
fn file_hash_and_length_are_both_enforced() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("artifact");
    std::fs::write(&path, b"binary").unwrap();
    let mut asset = Asset {
        kind: "linux-server".into(),
        platform: PLATFORM.into(),
        name: "unused".into(),
        url: "unused".into(),
        size: 6,
        sha256: hex::encode(Sha256::digest(b"binary")),
    };
    assert!(verify_file(&path, &asset).is_ok());
    asset.size = 5;
    assert!(verify_file(&path, &asset).is_err());
    asset.size = 6;
    asset.sha256 = "0".repeat(64);
    assert!(verify_file(&path, &asset).is_err());
}
fn archive(path: &Path, names: &[(&str, tar::EntryType)]) {
    let file = File::create(path).unwrap();
    let gz = flate2::write::GzEncoder::new(file, flate2::Compression::fast());
    let mut tar = tar::Builder::new(gz);
    for (name, kind) in names {
        let mut header = tar::Header::new_gnu();
        header.set_entry_type(*kind);
        header.set_mode(0o755);
        if kind.is_file() {
            header.set_size(6);
        } else {
            header.set_size(0);
            header.set_link_name("/etc/passwd").unwrap();
        }
        header.set_cksum();
        tar.append_data(
            &mut header,
            name,
            if kind.is_file() {
                &b"binary"[..]
            } else {
                &b""[..]
            },
        )
        .unwrap();
    }
    tar.into_inner().unwrap().finish().unwrap();
}
#[test]
fn archive_requires_exact_single_regular_entry() {
    let dir = tempfile::tempdir().unwrap();
    for (i, entries, valid) in [
        (0, vec![("pi-pocket-server", tar::EntryType::Regular)], true),
        (
            1,
            vec![("nested/pi-pocket-server", tar::EntryType::Regular)],
            false,
        ),
        (
            2,
            vec![("pi-pocket-server", tar::EntryType::Symlink)],
            false,
        ),
        (3, vec![("pi-pocket-server", tar::EntryType::Link)], false),
        (
            4,
            vec![
                ("pi-pocket-server", tar::EntryType::Regular),
                ("extra", tar::EntryType::Regular),
            ],
            false,
        ),
        (5, vec![], false),
    ] {
        let path = dir.path().join(format!("{i}.tgz"));
        archive(&path, &entries);
        let output = dir.path().join(format!("{i}.bin"));
        assert_eq!(extract_exact(&path, &output).is_ok(), valid, "archive {i}");
    }
}
#[test]
fn release_urls_semver_and_rollback_paths_are_fixed() {
    assert!(canonical_version("0.2.0").is_ok());
    for bad in [
        "v0.2.0",
        "0.2.0-beta.1",
        "0.2.0+build",
        "../1.2.3",
        "01.2.3",
    ] {
        assert!(canonical_version(bad).is_err());
    }
    assert!(safe_release_path(Path::new(
        "/opt/pi-pocket/releases/0.1.0"
    )));
    for bad in [
        "/tmp/0.1.0",
        "/opt/pi-pocket/releases/../../etc",
        "/opt/pi-pocket/releases/0.1.0/binary",
    ] {
        assert!(!safe_release_path(Path::new(bad)));
    }
    for bad in [
        "http://github.com/geliya23/pi-pocket",
        "https://github.com.evil.test/file",
        "https://user@github.com/file",
        "https://example.com/file",
    ] {
        assert!(!trusted_url(&reqwest::Url::parse(bad).unwrap()));
    }
}
#[test]
fn only_inactive_or_failed_updater_units_accept_new_operations() {
    for state in ["inactive", "failed", "inactive\n", " failed\n"] {
        assert!(updater_inactive(state), "{state:?}");
    }
    for state in [
        "active",
        "activating",
        "deactivating",
        "reloading",
        "maintenance",
        "",
        "unknown",
        "inactive\nactive",
    ] {
        assert!(!updater_inactive(state), "{state:?}");
    }
}

#[tokio::test]
async fn executing_updater_rejects_metadata_operations_without_mutation() {
    let dir = tempfile::tempdir().unwrap();
    let updates = dir.path().join("updates");
    tokio::fs::create_dir(&updates).await.unwrap();
    let config: Config = serde_json::from_value(json!({
        "tokenFile":"unused", "adminTokenFile":"unused", "stateDir":dir.path(), "projects":[]
    }))
    .unwrap();
    let updater = Updater::new(
        Arc::new(config),
        Secrets {
            token: "connection".into(),
            admin: "admin".into(),
        },
        dir.path().join("unused-config"),
        "1.8.0".into(),
    )
    .unwrap();
    updater
        .set("downloaded", Some("0.2.0"), None)
        .await
        .unwrap();
    tokio::fs::write(updates.join("manifest.json"), b"unchanged")
        .await
        .unwrap();
    let before = tokio::fs::read(updates.join("state.json")).await.unwrap();
    let _execution = updater.execution_lock().unwrap();
    for result in [
        updater.check().await,
        updater.download(None).await,
        updater.apply("0.2.0", true).await,
    ] {
        let Err(error) = result else {
            panic!("executing updater must reject operation");
        };
        assert!(error.to_string().contains("updater already executing"));
    }
    assert_eq!(
        tokio::fs::read(updates.join("state.json")).await.unwrap(),
        before
    );
    assert_eq!(
        tokio::fs::read(updates.join("manifest.json"))
            .await
            .unwrap(),
        b"unchanged"
    );
    assert!(!tokio::fs::try_exists(updates.join("block-work"))
        .await
        .unwrap());
}

#[tokio::test]
async fn execute_without_confirmed_pending_work_is_a_noop() {
    let dir = tempfile::tempdir().unwrap();
    tokio::fs::create_dir(dir.path().join("updates"))
        .await
        .unwrap();
    let config: Config = serde_json::from_value(json!({
        "tokenFile":"unused", "adminTokenFile":"unused", "stateDir":dir.path(), "projects":[]
    }))
    .unwrap();
    let updater = Updater::new(
        Arc::new(config),
        Secrets {
            token: "test-token".into(),
            admin: "test-admin".into(),
        },
        dir.path().join("unused-config"),
        "1.8.0".into(),
    )
    .unwrap();
    for state in [
        "idle",
        "available",
        "downloading",
        "downloaded",
        "success",
        "rolledBack",
        "failed",
        "cancelled",
    ] {
        atomic_json(
            &dir.path().join("updates/state.json"),
            &json!({"state":state,"updatedAt":"test"}),
        )
        .await
        .unwrap();
        updater.execute().await.unwrap();
        assert_eq!(updater.state().await.unwrap().state, state);
    }
}

#[tokio::test]
async fn persisted_update_state_is_atomic_and_lock_is_exclusive() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("state.json");
    atomic_json(&path, &json!({"state":"applying"}))
        .await
        .unwrap();
    assert_eq!(
        serde_json::from_slice::<Value>(&tokio::fs::read(path).await.unwrap()).unwrap()["state"],
        "applying"
    );
    let file = OpenOptions::new()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(dir.path().join("lock"))
        .unwrap();
    FileExt::try_lock_exclusive(&file).unwrap();
    let second = OpenOptions::new()
        .read(true)
        .write(true)
        .open(dir.path().join("lock"))
        .unwrap();
    assert!(FileExt::try_lock_exclusive(&second).is_err());
}
