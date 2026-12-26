use senluo_constellation_sync::{build_router, AppState, RegisterMode, ServerConfig};
use futures_util::StreamExt;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::path::PathBuf;
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use uuid::Uuid;

fn temp_data_dir(tag: &str) -> PathBuf {
  std::env::temp_dir().join(format!("senluo-sync-test-{tag}-{}", Uuid::new_v4().simple()))
}

async fn spawn_test_server(mode: RegisterMode, invite: Option<&str>) -> (String, PathBuf) {
  let dir = temp_data_dir("srv");
  let cfg = ServerConfig {
    data_dir: dir.clone(),
    allow_register: mode,
    invite_code: invite.map(ToString::to_string),
    max_snapshot_bytes: 2 * 1024 * 1024,
    max_blob_bytes: 2 * 1024 * 1024,
  };
  let state = AppState::new(cfg).expect("init state");
  let app = build_router(state);
  let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
  let addr = listener.local_addr().expect("addr");
  tokio::spawn(async move {
    let _ = axum::serve(listener, app).await;
  });
  (format!("http://{addr}"), dir)
}

#[tokio::test]
async fn first_only_lock_login_devices_snapshot_events_ws_and_blobs() {
  let (base, dir) = spawn_test_server(RegisterMode::FirstOnly, None).await;
  let http = reqwest::Client::new();

  let h1: Value = http
    .get(format!("{base}/health"))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(h1["ok"], json!(true));
  assert_eq!(h1["hasUsers"], json!(false));
  assert_eq!(h1["registrationOpen"], json!(true));

  let r1 = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "Alice",
      "password": "secret123",
      "deviceName": "MacBook",
      "platform": "macos"
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(r1.status().as_u16(), 200);
  let r1_json: Value = r1.json().await.unwrap();
  let tok1 = r1_json["accessToken"].as_str().unwrap().to_string();
  let dev1 = r1_json["deviceId"].as_str().unwrap().to_string();

  let r2 = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "bob",
      "password": "secret123"
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(r2.status().as_u16(), 403);

  let l2 = http
    .post(format!("{base}/v1/auth/login"))
    .json(&json!({
      "username": "alice",
      "password": "secret123",
      "deviceName": "iPhone",
      "platform": "ios"
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(l2.status().as_u16(), 200);
  let l2_json: Value = l2.json().await.unwrap();
  let tok2 = l2_json["accessToken"].as_str().unwrap().to_string();
  let dev2 = l2_json["deviceId"].as_str().unwrap().to_string();
  assert_ne!(dev1, dev2);

  let devs: Value = http
    .get(format!("{base}/v1/auth/devices"))
    .bearer_auth(&tok1)
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(devs["devices"].as_array().unwrap().len(), 2);

  let snap1 = http
    .put(format!("{base}/v1/snapshot"))
    .bearer_auth(&tok1)
    .json(&json!({ "payload": "enc-snap-1", "expectedRevision": 0 }))
    .send()
    .await
    .unwrap();
  assert_eq!(snap1.status().as_u16(), 200);
  let snap1_json: Value = snap1.json().await.unwrap();
  assert_eq!(snap1_json["revision"], json!(1));

  let snap_conflict = http
    .put(format!("{base}/v1/snapshot"))
    .bearer_auth(&tok2)
    .json(&json!({ "payload": "enc-snap-stale", "expectedRevision": 0 }))
    .send()
    .await
    .unwrap();
  assert_eq!(snap_conflict.status().as_u16(), 409);

  let snap_get: Value = http
    .get(format!("{base}/v1/snapshot"))
    .bearer_auth(&tok2)
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(snap_get["payload"], json!("enc-snap-1"));

  let ws_url = format!("{}/v1/ws", base.replacen("http://", "ws://", 1));
  let mut req = ws_url.into_client_request().unwrap();
  req.headers_mut().insert(
    "Authorization",
    HeaderValue::from_str(&format!("Bearer {tok2}")).unwrap(),
  );
  let (mut ws2, _) = tokio_tungstenite::connect_async(req).await.unwrap();
  let welcome_raw = ws2.next().await.unwrap().unwrap().into_text().unwrap();
  let welcome: Value = serde_json::from_str(&welcome_raw).unwrap();
  assert_eq!(welcome["type"], json!("welcome"));
  assert_eq!(welcome["snapshotRevision"], json!(1));

  let post_ev = http
    .post(format!("{base}/v1/events"))
    .bearer_auth(&tok1)
    .json(&json!({
      "events": [
        { "eventId": "ev-1", "kind": "group_message_upsert", "entityId": "grp-1", "ciphertext": "ct-1" },
        { "eventId": "ev-1", "kind": "group_message_upsert", "entityId": "grp-1", "ciphertext": "ct-1" }
      ]
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(post_ev.status().as_u16(), 200);
  let post_ev_json: Value = post_ev.json().await.unwrap();
  assert_eq!(post_ev_json["accepted"], json!(1));
  assert_eq!(post_ev_json["latestSeq"], json!(1));

  let ev_ws_raw = ws2.next().await.unwrap().unwrap().into_text().unwrap();
  let ev_ws: Value = serde_json::from_str(&ev_ws_raw).unwrap();
  assert_eq!(ev_ws["type"], json!("events"));
  assert_eq!(ev_ws["events"][0]["eventId"], json!("ev-1"));

  let pull_ev: Value = http
    .get(format!("{base}/v1/events?since=0&limit=50"))
    .bearer_auth(&tok2)
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(pull_ev["events"].as_array().unwrap().len(), 1);

  let blob_data = b"encrypted-image-bytes-demo".to_vec();
  let blob_hash = format!("{:x}", Sha256::digest(&blob_data));
  let put_blob = http
    .put(format!("{base}/v1/blobs/{blob_hash}"))
    .bearer_auth(&tok1)
    .body(blob_data.clone())
    .send()
    .await
    .unwrap();
  assert_eq!(put_blob.status().as_u16(), 200);
  let got_blob = http
    .get(format!("{base}/v1/blobs/{blob_hash}"))
    .bearer_auth(&tok2)
    .send()
    .await
    .unwrap()
    .bytes()
    .await
    .unwrap();
  assert_eq!(got_blob.as_ref(), blob_data.as_slice());

  let revoke = http
    .delete(format!("{base}/v1/auth/devices/{dev2}"))
    .bearer_auth(&tok1)
    .send()
    .await
    .unwrap();
  assert_eq!(revoke.status().as_u16(), 200);
  let devs_after = http
    .get(format!("{base}/v1/auth/devices"))
    .bearer_auth(&tok2)
    .send()
    .await
    .unwrap();
  assert_eq!(devs_after.status().as_u16(), 401);

  let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn login_dedups_same_device_id_and_stale_offline_same_platform() {
  let (base, dir) = spawn_test_server(RegisterMode::FirstOnly, None).await;
  let http = reqwest::Client::new();

  let reg: Value = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "alice",
      "password": "secret123",
      "deviceId": "dev-mac-fixed-1",
      "deviceName": "Senluo macOS",
      "platform": "macos"
    }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(reg["deviceId"], json!("dev-mac-fixed-1"));
  let mac_tok = reg["accessToken"].as_str().unwrap().to_string();

  let l_same: Value = http
    .post(format!("{base}/v1/auth/login"))
    .json(&json!({
      "username": "alice",
      "password": "secret123",
      "deviceId": "dev-mac-fixed-1",
      "deviceName": "Senluo macOS",
      "platform": "macos"
    }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(l_same["deviceId"], json!("dev-mac-fixed-1"));
  let mac_tok_2 = l_same["accessToken"].as_str().unwrap().to_string();
  assert_ne!(mac_tok, mac_tok_2);

  let a1: Value = http
    .post(format!("{base}/v1/auth/login"))
    .json(&json!({
      "username": "alice",
      "password": "secret123",
      "deviceName": "Senluo Android",
      "platform": "android"
    }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let a2: Value = http
    .post(format!("{base}/v1/auth/login"))
    .json(&json!({
      "username": "alice",
      "password": "secret123",
      "deviceName": "Senluo Android",
      "platform": "android"
    }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_ne!(a1["deviceId"], a2["deviceId"]);

  let devs: Value = http
    .get(format!("{base}/v1/auth/devices"))
    .bearer_auth(&mac_tok_2)
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(devs["devices"].as_array().unwrap().len(), 3);

  let blocked_remote_resp = http
    .post(format!("{base}/v1/events"))
    .bearer_auth(&mac_tok_2)
    .json(&json!({
      "events": [{
        "eventId": "ev_remote_block_1",
        "kind": "remote_tool_call",
        "entityId": "c1",
        "ciphertext": "cipher"
      }]
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(blocked_remote_resp.status(), reqwest::StatusCode::FORBIDDEN);
  let blocked_body: Value = blocked_remote_resp.json().await.unwrap();
  assert_eq!(blocked_body["error"], json!("remote_control_unsupported"));

  let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn owner_invite_codes_full_lifecycle_and_concurrency() {
  let (base, dir) = spawn_test_server(RegisterMode::True, Some("LEGACY-FIXED-CODE")).await;
  let http = reqwest::Client::new();

  // 1. Register owner (first user) using legacy env invite code
  let owner_reg: Value = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "yusen",
      "password": "password123",
      "inviteCode": "LEGACY-FIXED-CODE"
    }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let owner_id = owner_reg["userId"].as_str().unwrap().to_string();
  let owner_tok = owner_reg["accessToken"].as_str().unwrap().to_string();

  // 2. Owner creates invite code #1 -> plaintext returned once, DB only stores hash
  let inv1: Value = http
    .post(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .json(&json!({ "note": "张三", "expiresInDays": 7 }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let inv1_id = inv1["id"].as_str().unwrap().to_string();
  let inv1_code = inv1["code"].as_str().unwrap().to_string();
  let inv1_tail = inv1["codeTail"].as_str().unwrap().to_string();
  assert!(inv1_code.starts_with("SENLUO-"));
  assert_eq!(inv1_code.len(), "SENLUO-XXXXXX-XXXXXX".len());
  assert!(inv1_code.ends_with(&inv1_tail));

  // Verify DB stores only hash, not plaintext
  {
    let db = rusqlite::Connection::open(dir.join("sync.db")).unwrap();
    let stored_hash: String = db
      .query_row(
        "SELECT code_hash FROM invite_codes WHERE id = ?1",
        rusqlite::params![inv1_id],
        |r| r.get(0),
      )
      .unwrap();
    assert_ne!(stored_hash, inv1_code);
    assert_eq!(stored_hash, format!("{:x}", Sha256::digest(inv1_code.as_bytes())));
  }

  // 3. Friend registers with inv1 (case-insensitive trimmed check)
  let friend_resp = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "zhangsan",
      "password": "password123",
      "inviteCode": format!("  {}  ", inv1_code.to_lowercase())
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(friend_resp.status().as_u16(), 200);
  let friend_json: Value = friend_resp.json().await.unwrap();
  let friend_tok = friend_json["accessToken"].as_str().unwrap().to_string();

  // Verify users.invited_by & invite_code_id
  {
    let db = rusqlite::Connection::open(dir.join("sync.db")).unwrap();
    let (invited_by, invite_code_id): (Option<String>, Option<String>) = db
      .query_row(
        "SELECT invited_by, invite_code_id FROM users WHERE username = 'zhangsan'",
        [],
        |r| Ok((r.get(0)?, r.get(1)?)),
      )
      .unwrap();
    assert_eq!(invited_by.as_deref(), Some(owner_id.as_str()));
    assert_eq!(invite_code_id.as_deref(), Some(inv1_id.as_str()));
  }

  // 4. Reusing inv1 is rejected (403)
  let reuse_resp = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "secondtry",
      "password": "password123",
      "inviteCode": inv1_code
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(reuse_resp.status().as_u16(), 403);

  // 5. Revoking already-used invite returns 409
  let revoke_used = http
    .delete(format!("{base}/v1/invites/{inv1_id}"))
    .bearer_auth(&owner_tok)
    .send()
    .await
    .unwrap();
  assert_eq!(revoke_used.status().as_u16(), 409);

  // 6. Owner lists invites -> inv1 shows used + usedByUsername = zhangsan, no plaintext/hash
  let list_json: Value = http
    .get(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let items = list_json["invites"].as_array().unwrap();
  assert_eq!(items.len(), 1);
  assert_eq!(items[0]["status"], json!("used"));
  assert_eq!(items[0]["usedByUsername"], json!("zhangsan"));
  assert!(items[0].get("code").is_none());
  assert!(items[0].get("codeHash").is_none());

  // 7. Non-owner cannot list, create, or revoke invites (403)
  assert_eq!(
    http.get(format!("{base}/v1/invites")).bearer_auth(&friend_tok).send().await.unwrap().status().as_u16(),
    403
  );
  assert_eq!(
    http.post(format!("{base}/v1/invites")).bearer_auth(&friend_tok).json(&json!({ "note": "x" })).send().await.unwrap().status().as_u16(),
    403
  );
  assert_eq!(
    http.delete(format!("{base}/v1/invites/{inv1_id}")).bearer_auth(&friend_tok).send().await.unwrap().status().as_u16(),
    403
  );

  // 8. Revoke unused invite -> subsequent register rejected (403)
  let inv2: Value = http
    .post(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .json(&json!({ "note": "待撤销", "expiresInDays": 0 }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let inv2_id = inv2["id"].as_str().unwrap().to_string();
  let inv2_code = inv2["code"].as_str().unwrap().to_string();
  assert!(inv2["expiresAtMs"].is_null());
  assert_eq!(
    http.delete(format!("{base}/v1/invites/{inv2_id}")).bearer_auth(&owner_tok).send().await.unwrap().status().as_u16(),
    200
  );
  let revoked_reg = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "revokeduser",
      "password": "password123",
      "inviteCode": inv2_code
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(revoked_reg.status().as_u16(), 403);

  // 9. Expired invite -> register rejected (403)
  let inv3: Value = http
    .post(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .json(&json!({ "note": "过期测试", "expiresInDays": 1 }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let inv3_id = inv3["id"].as_str().unwrap().to_string();
  let inv3_code = inv3["code"].as_str().unwrap().to_string();
  {
    let db = rusqlite::Connection::open(dir.join("sync.db")).unwrap();
    db.execute(
      "UPDATE invite_codes SET expires_at_ms = 1000 WHERE id = ?1",
      rusqlite::params![inv3_id],
    )
    .unwrap();
  }
  let expired_reg = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "expireduser",
      "password": "password123",
      "inviteCode": inv3_code
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(expired_reg.status().as_u16(), 403);

  // 10. Legacy fixed env INVITE_CODE still works during transition
  let legacy_reg = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "legacyfriend",
      "password": "password123",
      "inviteCode": "LEGACY-FIXED-CODE"
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(legacy_reg.status().as_u16(), 200);

  // 11. Concurrent registrations with the same single-use invite -> exactly one succeeds
  let inv4: Value = http
    .post(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .json(&json!({ "note": "并发测试" }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let inv4_code = inv4["code"].as_str().unwrap().to_string();
  let mut tasks = Vec::new();
  for idx in 0..5 {
    let cli = http.clone();
    let url = format!("{base}/v1/auth/register");
    let code = inv4_code.clone();
    tasks.push(tokio::spawn(async move {
      cli
        .post(url)
        .json(&json!({
          "username": format!("racer{idx}"),
          "password": "password123",
          "inviteCode": code
        }))
        .send()
        .await
        .unwrap()
        .status()
        .as_u16()
    }));
  }
  let mut ok_count = 0usize;
  let mut forbidden_count = 0usize;
  for t in tasks {
    match t.await.unwrap() {
      200 => ok_count += 1,
      403 => forbidden_count += 1,
      other => panic!("unexpected status in concurrent invite test: {other}"),
    }
  }
  assert_eq!(ok_count, 1);
  assert_eq!(forbidden_count, 4);

  let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn removing_legacy_env_invite_still_enforces_db_invites() {
  let (base, dir) = spawn_test_server(RegisterMode::True, None).await;
  let http = reqwest::Client::new();

  // First user registers when no invite codes exist
  let owner: Value = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({ "username": "owner1", "password": "password123" }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let owner_tok = owner["accessToken"].as_str().unwrap().to_string();

  // Owner creates a DB invite code -> server now automatically enforces invite requirement
  let inv: Value = http
    .post(format!("{base}/v1/invites"))
    .bearer_auth(&owner_tok)
    .json(&json!({ "note": "朋友A" }))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  let code = inv["code"].as_str().unwrap().to_string();

  let health: Value = http
    .get(format!("{base}/health"))
    .send()
    .await
    .unwrap()
    .json()
    .await
    .unwrap();
  assert_eq!(health["registrationOpen"], json!(true));
  assert_eq!(health["requiresInviteCode"], json!(true));

  // Uninvited registration must be rejected
  let uninvited = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({ "username": "stranger", "password": "password123" }))
    .send()
    .await
    .unwrap();
  assert_eq!(uninvited.status().as_u16(), 403);

  // Registration with DB invite succeeds
  let invited = http
    .post(format!("{base}/v1/auth/register"))
    .json(&json!({
      "username": "frienda",
      "password": "password123",
      "inviteCode": code
    }))
    .send()
    .await
    .unwrap();
  assert_eq!(invited.status().as_u16(), 200);

  let _ = std::fs::remove_dir_all(&dir);
}
