use axum::body::Bytes;
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{DefaultBodyLimit, Path, Query, Request, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use futures_util::{SinkExt, StreamExt};
use hmac::Hmac;
use pbkdf2::pbkdf2;
use rand::rngs::OsRng;
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::path::{Path as StdPath, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::sync::{mpsc, Semaphore};
use uuid::Uuid;

const PASSWORD_PBKDF2_ITERS: u32 = 200_000;
const MAX_EVENTS_BATCH: usize = 200;
const AUTH_RATE_WINDOW_MS: u64 = 10 * 60 * 1000;
const AUTH_RATE_MAX_FAILURES: usize = 10;
const MAX_WS_CONNS_PER_USER: usize = 32;
const WS_OUTBOUND_QUEUE_CAP: usize = 64;
const PASSWORD_HASH_CONCURRENCY: usize = 4;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum RegisterMode {
  FirstOnly,
  True,
  InviteOnly,
  False,
}

impl RegisterMode {
  pub fn parse(raw: &str) -> Self {
    match raw.trim().to_ascii_lowercase().as_str() {
      "true" | "1" | "yes" | "open" => Self::True,
      "invite" | "invite_only" | "inviteonly" => Self::InviteOnly,
      "false" | "0" | "no" | "closed" => Self::False,
      _ => Self::FirstOnly,
    }
  }
}

#[derive(Debug, Clone)]
pub struct ServerConfig {
  pub data_dir: PathBuf,
  pub allow_register: RegisterMode,
  pub invite_code: Option<String>,
  pub max_snapshot_bytes: usize,
  pub max_blob_bytes: usize,
}

impl ServerConfig {
  pub fn from_env() -> Self {
    let data_dir = std::env::var("DATA_DIR")
      .ok()
      .map(|s| s.trim().to_string())
      .filter(|s| !s.is_empty())
      .map(PathBuf::from)
      .unwrap_or_else(|| PathBuf::from("./data"));
    let allow_register = std::env::var("ALLOW_REGISTER")
      .ok()
      .as_deref()
      .map(RegisterMode::parse)
      .unwrap_or(RegisterMode::FirstOnly);
    let invite_code = std::env::var("INVITE_CODE")
      .ok()
      .map(|s| s.trim().to_string())
      .filter(|s| !s.is_empty());
    let max_snapshot_bytes = std::env::var("MAX_SNAPSHOT_BYTES")
      .ok()
      .and_then(|s| s.trim().parse::<usize>().ok())
      .filter(|&n| n >= 64 * 1024)
      .unwrap_or(16 * 1024 * 1024);
    let max_blob_bytes = std::env::var("MAX_BLOB_BYTES")
      .ok()
      .and_then(|s| s.trim().parse::<usize>().ok())
      .filter(|&n| n >= 64 * 1024)
      .unwrap_or(20 * 1024 * 1024);
    Self {
      data_dir,
      allow_register,
      invite_code,
      max_snapshot_bytes,
      max_blob_bytes,
    }
  }
}

#[derive(Clone)]
enum WsOutbound {
  Text(String),
  Close,
}

#[derive(Clone)]
struct WsClientHandle {
  conn_id: u64,
  device_id: String,
  tx: mpsc::Sender<WsOutbound>,
}

pub struct AppState {
  db: Mutex<Connection>,
  blobs_dir: PathBuf,
  config: ServerConfig,
  ws_clients: Mutex<HashMap<String, Vec<WsClientHandle>>>,
  next_conn_id: AtomicU64,
  hash_sem: Arc<Semaphore>,
  auth_rate_limits: Mutex<HashMap<String, Vec<u64>>>,
}

impl AppState {
  pub fn new(config: ServerConfig) -> Result<Arc<Self>, String> {
    std::fs::create_dir_all(&config.data_dir)
      .map_err(|e| format!("failed to create data dir: {e}"))?;
    let blobs_dir = config.data_dir.join("blobs");
    std::fs::create_dir_all(&blobs_dir)
      .map_err(|e| format!("failed to create blobs dir: {e}"))?;
    let db_path = config.data_dir.join("sync.db");
    let conn =
      Connection::open(&db_path).map_err(|e| format!("failed to open sqlite db: {e}"))?;
    conn
      .busy_timeout(Duration::from_millis(5000))
      .map_err(|e| format!("failed to set busy_timeout: {e}"))?;
    conn
      .execute_batch(
        r#"
        PRAGMA journal_mode = WAL;
        PRAGMA synchronous = NORMAL;
        PRAGMA foreign_keys = ON;

        CREATE TABLE IF NOT EXISTS users (
          id TEXT PRIMARY KEY,
          username TEXT UNIQUE NOT NULL,
          password_hash TEXT NOT NULL,
          created_at_ms INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS devices (
          id TEXT PRIMARY KEY,
          user_id TEXT NOT NULL,
          name TEXT NOT NULL,
          platform TEXT NOT NULL,
          token_hash TEXT UNIQUE NOT NULL,
          created_at_ms INTEGER NOT NULL,
          last_seen_ms INTEGER NOT NULL,
          FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
        );

        CREATE INDEX IF NOT EXISTS idx_devices_user ON devices(user_id);

        CREATE TABLE IF NOT EXISTS snapshots (
          user_id TEXT PRIMARY KEY,
          revision INTEGER NOT NULL,
          payload TEXT NOT NULL,
          updated_at_ms INTEGER NOT NULL,
          FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
        );

        CREATE TABLE IF NOT EXISTS events (
          seq INTEGER PRIMARY KEY AUTOINCREMENT,
          user_id TEXT NOT NULL,
          event_id TEXT NOT NULL,
          device_id TEXT NOT NULL,
          kind TEXT NOT NULL,
          entity_id TEXT NOT NULL,
          ciphertext TEXT NOT NULL,
          created_at_ms INTEGER NOT NULL,
          UNIQUE(user_id, event_id),
          FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
        );

        CREATE INDEX IF NOT EXISTS idx_events_user_seq ON events(user_id, seq);

        CREATE TABLE IF NOT EXISTS blobs (
          user_id TEXT NOT NULL,
          sha256 TEXT NOT NULL,
          size_bytes INTEGER NOT NULL,
          created_at_ms INTEGER NOT NULL,
          PRIMARY KEY(user_id, sha256),
          FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
        );

        CREATE TABLE IF NOT EXISTS invite_codes (
          id TEXT PRIMARY KEY,
          code_hash TEXT UNIQUE NOT NULL,
          code_tail TEXT NOT NULL,
          note TEXT NOT NULL DEFAULT '',
          created_by TEXT NOT NULL,
          created_at_ms INTEGER NOT NULL,
          expires_at_ms INTEGER,
          max_uses INTEGER NOT NULL DEFAULT 1,
          used_count INTEGER NOT NULL DEFAULT 0,
          used_by_user_id TEXT,
          used_at_ms INTEGER,
          revoked_at_ms INTEGER,
          FOREIGN KEY(created_by) REFERENCES users(id)
        );

        CREATE INDEX IF NOT EXISTS idx_invite_created_by ON invite_codes(created_by);
        "#,
      )
      .map_err(|e| format!("failed to initialize sqlite schema: {e}"))?;

    // 幂等为既有 users 表补齐邀请溯源列
    {
      let mut existing_cols = HashSet::new();
      if let Ok(mut stmt) = conn.prepare("PRAGMA table_info(users)") {
        if let Ok(rows) = stmt.query_map([], |r| r.get::<_, String>(1)) {
          for col in rows.flatten() {
            existing_cols.insert(col);
          }
        }
      }
      if !existing_cols.contains("invited_by") {
        conn
          .execute("ALTER TABLE users ADD COLUMN invited_by TEXT", [])
          .map_err(|e| format!("failed to migrate users.invited_by: {e}"))?;
      }
      if !existing_cols.contains("invite_code_id") {
        conn
          .execute("ALTER TABLE users ADD COLUMN invite_code_id TEXT", [])
          .map_err(|e| format!("failed to migrate users.invite_code_id: {e}"))?;
      }
    }

    Ok(Arc::new(Self {
      db: Mutex::new(conn),
      blobs_dir,
      config,
      ws_clients: Mutex::new(HashMap::new()),
      next_conn_id: AtomicU64::new(1),
      hash_sem: Arc::new(Semaphore::new(PASSWORD_HASH_CONCURRENCY)),
      auth_rate_limits: Mutex::new(HashMap::new()),
    }))
  }

  fn is_rate_limited(&self, bucket: &str) -> bool {
    let now = now_ms();
    let cutoff = now.saturating_sub(AUTH_RATE_WINDOW_MS);
    let Ok(mut map) = self.auth_rate_limits.lock() else {
      return false;
    };
    if let Some(entries) = map.get_mut(bucket) {
      entries.retain(|&ts| ts >= cutoff);
      entries.len() >= AUTH_RATE_MAX_FAILURES
    } else {
      false
    }
  }

  fn record_rate_hit(&self, bucket: &str) {
    let now = now_ms();
    let cutoff = now.saturating_sub(AUTH_RATE_WINDOW_MS);
    let Ok(mut map) = self.auth_rate_limits.lock() else {
      return;
    };
    if map.len() > 4096 {
      map.retain(|_, v| {
        v.retain(|&ts| ts >= cutoff);
        !v.is_empty()
      });
    }
    let entries = map.entry(bucket.to_string()).or_default();
    entries.retain(|&ts| ts >= cutoff);
    entries.push(now);
  }

  fn clear_rate_bucket(&self, bucket: &str) {
    if let Ok(mut map) = self.auth_rate_limits.lock() {
      map.remove(bucket);
    }
  }

  fn broadcast_user(&self, user_id: &str, exclude_device_id: Option<&str>, text: &str) {
    let targets: Vec<mpsc::Sender<WsOutbound>> = {
      let guard = match self.ws_clients.lock() {
        Ok(g) => g,
        Err(_) => return,
      };
      guard
        .get(user_id)
        .map(|list| {
          list
            .iter()
            .filter(|c| exclude_device_id != Some(c.device_id.as_str()))
            .map(|c| c.tx.clone())
            .collect()
        })
        .unwrap_or_default()
    };
    for tx in targets {
      let _ = tx.try_send(WsOutbound::Text(text.to_string()));
    }
  }

  fn disconnect_device(&self, user_id: &str, device_id: &str) {
    let targets: Vec<mpsc::Sender<WsOutbound>> = {
      let guard = match self.ws_clients.lock() {
        Ok(g) => g,
        Err(_) => return,
      };
      guard
        .get(user_id)
        .map(|list| {
          list
            .iter()
            .filter(|c| c.device_id == device_id)
            .map(|c| c.tx.clone())
            .collect()
        })
        .unwrap_or_default()
    };
    for tx in targets {
      let _ = tx.try_send(WsOutbound::Close);
    }
  }
}

async fn security_headers_middleware(req: Request, next: Next) -> Response {
  let mut resp = next.run(req).await;
  let headers = resp.headers_mut();
  headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
  headers.insert(
    header::X_CONTENT_TYPE_OPTIONS,
    HeaderValue::from_static("nosniff"),
  );
  headers.insert(
    header::REFERRER_POLICY,
    HeaderValue::from_static("no-referrer"),
  );
  resp
}

pub fn build_router(state: Arc<AppState>) -> Router {
  let max_body = state.config.max_blob_bytes.max(state.config.max_snapshot_bytes) + 1024 * 1024;
  let auth_routes = Router::new()
    .route("/health", get(health_handler))
    .route("/v1/auth/register", post(register_handler))
    .route("/v1/auth/login", post(login_handler))
    .route("/v1/auth/devices", get(list_devices_handler))
    .route("/v1/auth/devices/:device_id", delete(revoke_device_handler))
    .route("/v1/auth/logout", post(logout_handler))
    .route("/v1/auth/change-password", post(change_password_handler))
    .route("/v1/sync/reset-e2ee", post(reset_e2ee_handler))
    .route("/v1/invites", get(list_invites_handler).post(create_invite_handler))
    .route("/v1/invites/:invite_id", delete(revoke_invite_handler))
    .layer(DefaultBodyLimit::max(64 * 1024));

  let data_routes = Router::new()
    .route("/v1/snapshot", get(get_snapshot_handler).put(put_snapshot_handler))
    .route("/v1/events", get(get_events_handler).post(post_events_handler))
    .route("/v1/ws", get(ws_handler))
    .route(
      "/v1/blobs/:sha256",
      get(get_blob_handler).put(put_blob_handler).head(head_blob_handler),
    )
    .layer(DefaultBodyLimit::max(max_body));

  Router::new()
    .merge(auth_routes)
    .merge(data_routes)
    .layer(middleware::from_fn(security_headers_middleware))
    .with_state(state)
}

fn now_ms() -> u64 {
  SystemTime::now()
    .duration_since(UNIX_EPOCH)
    .map(|d| d.as_millis() as u64)
    .unwrap_or(0)
}

fn json_error(status: StatusCode, code: &str, message: impl Into<String>) -> Response {
  (
    status,
    Json(json!({
      "error": code,
      "message": message.into(),
    })),
  )
    .into_response()
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
  if a.len() != b.len() {
    return false;
  }
  let mut diff = 0u8;
  for (x, y) in a.iter().zip(b.iter()) {
    diff |= x ^ y;
  }
  diff == 0
}

fn sha256_hex(bytes: &[u8]) -> String {
  let digest = Sha256::digest(bytes);
  let mut hex = String::with_capacity(64);
  for b in digest {
    use std::fmt::Write as _;
    let _ = write!(&mut hex, "{b:02x}");
  }
  hex
}

fn hash_password(password: &str) -> String {
  let mut salt = [0u8; 16];
  OsRng.fill_bytes(&mut salt);
  let mut out = [0u8; 32];
  let _ = pbkdf2::<Hmac<Sha256>>(password.as_bytes(), &salt, PASSWORD_PBKDF2_ITERS, &mut out);
  format!("v1${}${}", URL_SAFE_NO_PAD.encode(salt), URL_SAFE_NO_PAD.encode(out))
}

fn verify_password(password: &str, encoded: &str) -> bool {
  let parts: Vec<&str> = encoded.split('$').collect();
  if parts.len() != 3 || parts[0] != "v1" {
    return false;
  }
  let Ok(salt) = URL_SAFE_NO_PAD.decode(parts[1]) else {
    return false;
  };
  let Ok(expected) = URL_SAFE_NO_PAD.decode(parts[2]) else {
    return false;
  };
  if expected.len() != 32 {
    return false;
  }
  let mut actual = [0u8; 32];
  let _ = pbkdf2::<Hmac<Sha256>>(password.as_bytes(), &salt, PASSWORD_PBKDF2_ITERS, &mut actual);
  constant_time_eq(&actual, &expected)
}

async fn hash_password_async(sem: &Arc<Semaphore>, password: String) -> Result<String, Response> {
  let _permit = sem.acquire().await.map_err(|_| {
    json_error(
      StatusCode::SERVICE_UNAVAILABLE,
      "server_busy",
      "服务繁忙，请稍后重试",
    )
  })?;
  tokio::task::spawn_blocking(move || hash_password(&password))
    .await
    .map_err(|_| json_error(StatusCode::INTERNAL_SERVER_ERROR, "hash_failed", "密码处理失败"))
}

async fn verify_password_async(
  sem: &Arc<Semaphore>,
  password: String,
  encoded: String,
) -> Result<bool, Response> {
  let _permit = sem.acquire().await.map_err(|_| {
    json_error(
      StatusCode::SERVICE_UNAVAILABLE,
      "server_busy",
      "服务繁忙，请稍后重试",
    )
  })?;
  tokio::task::spawn_blocking(move || verify_password(&password, &encoded))
    .await
    .map_err(|_| json_error(StatusCode::INTERNAL_SERVER_ERROR, "verify_failed", "密码校验失败"))
}

fn generate_access_token() -> String {
  let mut raw = [0u8; 32];
  OsRng.fill_bytes(&mut raw);
  URL_SAFE_NO_PAD.encode(raw)
}

fn normalize_username(raw: &str) -> Result<String, Response> {
  let clean = raw.trim().to_ascii_lowercase();
  if clean.len() < 3 || clean.len() > 64 {
    return Err(json_error(
      StatusCode::BAD_REQUEST,
      "invalid_username",
      "用户名需为 3~64 个字符",
    ));
  }
  if !clean
    .bytes()
    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'@'))
  {
    return Err(json_error(
      StatusCode::BAD_REQUEST,
      "invalid_username",
      "用户名仅支持字母、数字及 . _ - @",
    ));
  }
  Ok(clean)
}

fn validate_password(raw: &str) -> Result<&str, Response> {
  if raw.chars().count() < 6 || raw.len() > 256 {
    return Err(json_error(
      StatusCode::BAD_REQUEST,
      "invalid_password",
      "密码长度需在 6~256 个字符之间",
    ));
  }
  Ok(raw)
}

fn extract_bearer_token(headers: &HeaderMap, query_token: Option<&str>) -> Option<String> {
  if let Some(auth) = headers.get(header::AUTHORIZATION).and_then(|v| v.to_str().ok()) {
    let trimmed = auth.trim();
    if let Some(rest) = trimmed.strip_prefix("Bearer ").or_else(|| trimmed.strip_prefix("bearer ")) {
      let tok = rest.trim();
      if !tok.is_empty() {
        return Some(tok.to_string());
      }
    }
  }
  query_token
    .map(str::trim)
    .filter(|s| !s.is_empty())
    .map(ToString::to_string)
}

struct AuthedDevice {
  user_id: String,
  username: String,
  device_id: String,
}

fn authenticate_request(state: &AppState, headers: &HeaderMap, query_token: Option<&str>) -> Result<AuthedDevice, Response> {
  let Some(token) = extract_bearer_token(headers, query_token) else {
    return Err(json_error(
      StatusCode::UNAUTHORIZED,
      "missing_token",
      "缺少访问令牌",
    ));
  };
  let token_hash = sha256_hex(token.as_bytes());
  let conn = state.db.lock().map_err(|_| {
    json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务内部繁忙")
  })?;
  let row: Option<(String, String, String)> = conn
    .query_row(
      r#"
      SELECT d.id, d.user_id, u.username
      FROM devices d
      JOIN users u ON u.id = d.user_id
      WHERE d.token_hash = ?1
      "#,
      params![token_hash],
      |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()
    .map_err(|_| json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_error", "数据库读取失败"))?;
  let Some((device_id, user_id, username)) = row else {
    return Err(json_error(
      StatusCode::UNAUTHORIZED,
      "invalid_token",
      "登录令牌已失效或设备已被下线",
    ));
  };
  let _ = conn.execute(
    "UPDATE devices SET last_seen_ms = ?1 WHERE id = ?2",
    params![now_ms() as i64, device_id],
  );
  Ok(AuthedDevice {
    user_id,
    username,
    device_id,
  })
}

fn normalize_requested_device_id(raw: Option<&str>) -> Option<String> {
  let clean = raw.map(str::trim).unwrap_or("");
  if (8..=64).contains(&clean.len())
    && clean
      .bytes()
      .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
  {
    Some(clean.to_string())
  } else {
    None
  }
}

fn active_device_ids_for_user(state: &AppState, user_id: &str) -> HashSet<String> {
  state
    .ws_clients
    .lock()
    .ok()
    .and_then(|clients| {
      clients
        .get(user_id)
        .map(|list| list.iter().map(|c| c.device_id.clone()).collect())
    })
    .unwrap_or_default()
}

fn upsert_device_session(
  conn: &Connection,
  active_device_ids: &HashSet<String>,
  user_id: &str,
  device_name: Option<&str>,
  platform: Option<&str>,
  requested_device_id: Option<&str>,
) -> Result<(String, String), rusqlite::Error> {
  let token = generate_access_token();
  let token_hash = sha256_hex(token.as_bytes());
  let clean_name = device_name
    .map(str::trim)
    .filter(|s| !s.is_empty())
    .unwrap_or("Senluo Client")
    .chars()
    .take(80)
    .collect::<String>();
  let clean_platform = platform
    .map(str::trim)
    .filter(|s| !s.is_empty())
    .unwrap_or("unknown")
    .chars()
    .take(32)
    .collect::<String>();
  let ts = now_ms() as i64;
  let req_id = normalize_requested_device_id(requested_device_id);

  if let Some(ref existing_id) = req_id {
    let updated = conn.execute(
      "UPDATE devices SET name = ?1, platform = ?2, token_hash = ?3, last_seen_ms = ?4 WHERE id = ?5 AND user_id = ?6",
      params![clean_name, clean_platform, token_hash, ts, existing_id, user_id],
    )?;
    if updated > 0 {
      return Ok((existing_id.clone(), token));
    }
  }

  let stale_cutoff = ts - 7 * 86_400_000;
  let same_kind_ids: Vec<String> = {
    let mut stmt = conn.prepare(
      "SELECT id FROM devices WHERE user_id = ?1 AND name = ?2 AND platform = ?3 AND last_seen_ms < ?4",
    )?;
    let rows = stmt.query_map(
      params![user_id, clean_name, clean_platform, stale_cutoff],
      |r| r.get(0),
    )?;
    rows.flatten().collect()
  };
  for stale_id in same_kind_ids {
    if !active_device_ids.contains(&stale_id) {
      let _ = conn.execute(
        "DELETE FROM devices WHERE id = ?1 AND user_id = ?2",
        params![stale_id, user_id],
      );
    }
  }

  let device_id = match req_id {
    Some(id) => {
      let occupied: Option<String> = conn
        .query_row("SELECT id FROM devices WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?;
      if occupied.is_none() {
        id
      } else {
        Uuid::new_v4().to_string()
      }
    }
    None => Uuid::new_v4().to_string(),
  };

  conn.execute(
    "INSERT INTO devices (id, user_id, name, platform, token_hash, created_at_ms, last_seen_ms) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
    params![device_id, user_id, clean_name, clean_platform, token_hash, ts, ts],
  )?;
  Ok((device_id, token))
}

fn is_owner_user(conn: &Connection, user_id: &str) -> bool {
  conn
    .query_row(
      "SELECT id FROM users ORDER BY created_at_ms ASC, id ASC LIMIT 1",
      [],
      |r| r.get::<_, String>(0),
    )
    .optional()
    .ok()
    .flatten()
    .is_some_and(|first_id| first_id == user_id)
}

fn has_any_invite_codes(conn: &Connection) -> bool {
  conn
    .query_row("SELECT EXISTS(SELECT 1 FROM invite_codes LIMIT 1)", [], |r| {
      r.get::<_, i64>(0)
    })
    .map(|v| v != 0)
    .unwrap_or(false)
}

fn requires_invite_code(config: &ServerConfig, conn: &Connection, has_users: bool) -> bool {
  if config.invite_code.is_some() {
    return true;
  }
  match config.allow_register {
    RegisterMode::InviteOnly => has_users,
    RegisterMode::True => has_users && has_any_invite_codes(conn),
    RegisterMode::FirstOnly | RegisterMode::False => false,
  }
}

fn normalize_db_invite_code(raw: &str) -> String {
  raw.trim().to_ascii_uppercase()
}

fn matches_env_invite_code(config: &ServerConfig, raw: &str) -> bool {
  let Some(expected_invite) = config.invite_code.as_deref() else {
    return false;
  };
  let provided = raw.trim();
  if provided.is_empty() {
    return false;
  }
  let provided_digest = Sha256::digest(provided.as_bytes());
  let expected_digest = Sha256::digest(expected_invite.as_bytes());
  constant_time_eq(&provided_digest, &expected_digest)
}

fn generate_invite_code() -> (String, String, String) {
  let mut raw = [0u8; 6];
  OsRng.fill_bytes(&mut raw);
  let mut hex = String::with_capacity(12);
  for b in raw {
    use std::fmt::Write as _;
    let _ = write!(&mut hex, "{b:02X}");
  }
  let plaintext = format!("SENLUO-{}-{}", &hex[0..6], &hex[6..12]);
  let code_hash = sha256_hex(plaintext.as_bytes());
  let code_tail = hex[8..12].to_string();
  (plaintext, code_hash, code_tail)
}

fn compute_invite_status(
  used_count: i64,
  max_uses: i64,
  expires_at_ms: Option<i64>,
  revoked_at_ms: Option<i64>,
  now: i64,
) -> &'static str {
  if revoked_at_ms.is_some() {
    "revoked"
  } else if used_count >= max_uses {
    "used"
  } else if expires_at_ms.is_some_and(|exp| exp <= now) {
    "expired"
  } else {
    "unused"
  }
}

fn clean_invite_note(raw: Option<&str>) -> String {
  raw
    .unwrap_or("")
    .trim()
    .chars()
    .filter(|c| !c.is_control())
    .take(80)
    .collect()
}

async fn health_handler(State(state): State<Arc<AppState>>) -> Response {
  let (has_users, req_invite) = state
    .db
    .lock()
    .ok()
    .map(|c| {
      let hu = c
        .query_row("SELECT EXISTS(SELECT 1 FROM users LIMIT 1)", [], |r| {
          r.get::<_, i64>(0)
        })
        .map(|v| v != 0)
        .unwrap_or(false);
      let ri = requires_invite_code(&state.config, &c, hu);
      (hu, ri)
    })
    .unwrap_or((false, state.config.invite_code.is_some()));
  let registration_open = match state.config.allow_register {
    RegisterMode::True | RegisterMode::InviteOnly => true,
    RegisterMode::False => false,
    RegisterMode::FirstOnly => !has_users,
  };
  Json(json!({
    "ok": true,
    "version": env!("CARGO_PKG_VERSION"),
    "allowRegister": state.config.allow_register,
    "registrationOpen": registration_open,
    "hasUsers": has_users,
    "requiresInviteCode": req_invite,
  }))
  .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CreateInviteReq {
  #[serde(default)]
  note: Option<String>,
  #[serde(default)]
  expires_in_days: Option<u64>,
}

async fn create_invite_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Json(req): Json<CreateInviteReq>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let note = clean_invite_note(req.note.as_deref());
  let now = now_ms() as i64;
  let expires_at_ms: Option<i64> = match req.expires_in_days {
    Some(0) => None,
    Some(days) => {
      let clamped = days.clamp(1, 365) as i64;
      Some(now.saturating_add(clamped.saturating_mul(86_400_000)))
    }
    None => Some(now.saturating_add(7 * 86_400_000)),
  };

  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  if !is_owner_user(&conn, &authed.user_id) {
    return json_error(StatusCode::FORBIDDEN, "not_owner", "仅主账号可生成邀请码");
  }
  let active_unused: i64 = conn
    .query_row(
      "SELECT COUNT(*) FROM invite_codes WHERE created_by = ?1 AND used_count < max_uses AND revoked_at_ms IS NULL AND (expires_at_ms IS NULL OR expires_at_ms > ?2)",
      params![authed.user_id, now],
      |r| r.get(0),
    )
    .unwrap_or(0);
  if active_unused >= 200 {
    return json_error(
      StatusCode::TOO_MANY_REQUESTS,
      "invite_quota_exceeded",
      "当前有效未使用邀请码数量已达上限（200），请先撤销不再需要的邀请码",
    );
  }

  let invite_id = Uuid::new_v4().to_string();
  let (plaintext, code_hash, code_tail) = generate_invite_code();
  if conn
    .execute(
      "INSERT INTO invite_codes (id, code_hash, code_tail, note, created_by, created_at_ms, expires_at_ms, max_uses, used_count) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 1, 0)",
      params![invite_id, code_hash, code_tail, note, authed.user_id, now, expires_at_ms],
    )
    .is_err()
  {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_insert", "创建邀请码失败");
  }
  eprintln!(
    "[audit] invite created id={invite_id} owner={} tail={code_tail} note_len={}",
    authed.username,
    note.chars().count()
  );

  Json(json!({
    "id": invite_id,
    "code": plaintext,
    "codeTail": code_tail,
    "note": note,
    "status": "unused",
    "createdAtMs": now,
    "expiresAtMs": expires_at_ms,
  }))
  .into_response()
}

async fn list_invites_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  if !is_owner_user(&conn, &authed.user_id) {
    return json_error(StatusCode::FORBIDDEN, "not_owner", "仅主账号可查看邀请码");
  }
  let now = now_ms() as i64;
  let Ok(mut stmt) = conn.prepare(
    r#"
    SELECT ic.id, ic.code_tail, ic.note, ic.created_at_ms, ic.expires_at_ms,
           ic.max_uses, ic.used_count, ic.used_at_ms, ic.revoked_at_ms, u.username
    FROM invite_codes ic
    LEFT JOIN users u ON u.id = ic.used_by_user_id
    WHERE ic.created_by = ?1
    ORDER BY ic.created_at_ms DESC
    LIMIT 200
    "#,
  ) else {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "读取邀请码列表失败");
  };
  let rows = stmt.query_map(params![authed.user_id], |r| {
    let id: String = r.get(0)?;
    let code_tail: String = r.get(1)?;
    let note: String = r.get(2)?;
    let created_at_ms: i64 = r.get(3)?;
    let expires_at_ms: Option<i64> = r.get(4)?;
    let max_uses: i64 = r.get(5)?;
    let used_count: i64 = r.get(6)?;
    let used_at_ms: Option<i64> = r.get(7)?;
    let revoked_at_ms: Option<i64> = r.get(8)?;
    let used_by_username: Option<String> = r.get(9)?;
    let status = compute_invite_status(used_count, max_uses, expires_at_ms, revoked_at_ms, now);
    Ok(json!({
      "id": id,
      "codeTail": code_tail,
      "note": note,
      "status": status,
      "createdAtMs": created_at_ms,
      "expiresAtMs": expires_at_ms,
      "usedByUsername": used_by_username,
      "usedAtMs": used_at_ms,
      "revokedAtMs": revoked_at_ms,
    }))
  });
  let Ok(mapped) = rows else {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "读取邀请码列表失败");
  };
  let invites: Vec<Value> = mapped.flatten().collect();
  Json(json!({ "invites": invites })).into_response()
}

async fn revoke_invite_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Path(invite_id): Path<String>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let clean_id = invite_id.trim();
  if clean_id.is_empty()
    || clean_id.len() > 64
    || !clean_id
      .bytes()
      .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
  {
    return json_error(StatusCode::BAD_REQUEST, "invalid_invite_id", "邀请码标识无效");
  }
  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  if !is_owner_user(&conn, &authed.user_id) {
    return json_error(StatusCode::FORBIDDEN, "not_owner", "仅主账号可撤销邀请码");
  }
  let row: Option<(i64, Option<i64>)> = conn
    .query_row(
      "SELECT used_count, revoked_at_ms FROM invite_codes WHERE id = ?1 AND created_by = ?2",
      params![clean_id, authed.user_id],
      |r| Ok((r.get(0)?, r.get(1)?)),
    )
    .optional()
    .unwrap_or(None);
  let Some((used_count, revoked_at_ms)) = row else {
    return json_error(StatusCode::NOT_FOUND, "invite_not_found", "未找到该邀请码");
  };
  if used_count > 0 {
    return json_error(StatusCode::CONFLICT, "already_used", "该邀请码已被使用，无法撤销");
  }
  if revoked_at_ms.is_some() {
    return Json(json!({ "ok": true, "id": clean_id, "status": "revoked" })).into_response();
  }
  let now = now_ms() as i64;
  let updated = conn
    .execute(
      "UPDATE invite_codes SET revoked_at_ms = ?1 WHERE id = ?2 AND created_by = ?3 AND used_count = 0 AND revoked_at_ms IS NULL",
      params![now, clean_id, authed.user_id],
    )
    .unwrap_or(0);
  if updated == 0 {
    return json_error(StatusCode::CONFLICT, "already_used", "该邀请码已被使用，无法撤销");
  }
  eprintln!("[audit] invite revoked id={clean_id} owner={}", authed.username);
  Json(json!({ "ok": true, "id": clean_id, "status": "revoked" })).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RegisterReq {
  username: String,
  password: String,
  device_id: Option<String>,
  device_name: Option<String>,
  platform: Option<String>,
  invite_code: Option<String>,
}

async fn register_handler(
  State(state): State<Arc<AppState>>,
  Json(req): Json<RegisterReq>,
) -> Response {
  // 先快速校验注册开关，避免注册已关闭时被滥用触发 PBKDF2 或爆破邀请码。
  let precheck_has_users: bool = {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    conn
      .query_row("SELECT EXISTS(SELECT 1 FROM users LIMIT 1)", [], |r| {
        r.get::<_, i64>(0)
      })
      .map(|v| v != 0)
      .unwrap_or(false)
  };
  match state.config.allow_register {
    RegisterMode::False => {
      return json_error(StatusCode::FORBIDDEN, "register_disabled", "服务端已关闭注册");
    }
    RegisterMode::FirstOnly if precheck_has_users => {
      return json_error(
        StatusCode::FORBIDDEN,
        "register_locked",
        "已存在管理员账号，服务端已自动关闭公开注册",
      );
    }
    RegisterMode::FirstOnly | RegisterMode::True | RegisterMode::InviteOnly => {}
  }

  if state.is_rate_limited("register:global") {
    return json_error(
      StatusCode::TOO_MANY_REQUESTS,
      "rate_limited",
      "注册尝试过于频繁，请稍后再试",
    );
  }

  let username = match normalize_username(&req.username) {
    Ok(u) => u,
    Err(resp) => return resp,
  };
  let password = match validate_password(&req.password) {
    Ok(p) => p.to_string(),
    Err(resp) => return resp,
  };

  let raw_invite = req.invite_code.as_deref().unwrap_or("").trim().to_string();
  let normalized_db_hash = if !raw_invite.is_empty() {
    Some(sha256_hex(normalize_db_invite_code(&raw_invite).as_bytes()))
  } else {
    None
  };

  // PBKDF2 之前先快速核验邀请码，避免无效码消耗 CPU
  {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    let now_pre = now_ms() as i64;
    let needs_invite_pre = requires_invite_code(&state.config, &conn, precheck_has_users);
    let invite_valid_pre = if let Some(ref h) = normalized_db_hash {
      let db_row: Option<(i64, i64, Option<i64>, Option<i64>)> = conn
        .query_row(
          "SELECT used_count, max_uses, expires_at_ms, revoked_at_ms FROM invite_codes WHERE code_hash = ?1",
          params![h],
          |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
        .unwrap_or(None);
      if let Some((used_count, max_uses, expires_at_ms, revoked_at_ms)) = db_row {
        revoked_at_ms.is_none()
          && used_count < max_uses
          && expires_at_ms.is_none_or(|exp| exp > now_pre)
      } else {
        matches_env_invite_code(&state.config, &raw_invite)
      }
    } else {
      !needs_invite_pre
    };
    if !invite_valid_pre {
      state.record_rate_hit("register:global");
      eprintln!("[audit] register rejected (invalid invite code) for user={username}");
      return json_error(StatusCode::FORBIDDEN, "invalid_invite_code", "注册邀请码无效");
    }
  }

  let pwd_hash = match hash_password_async(&state.hash_sem, password).await {
    Ok(h) => h,
    Err(resp) => return resp,
  };
  let mut conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  let tx = match conn.transaction_with_behavior(TransactionBehavior::Immediate) {
    Ok(t) => t,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_tx", "事务开启失败"),
  };
  let user_count: i64 = tx
    .query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))
    .unwrap_or(0);
  match state.config.allow_register {
    RegisterMode::False => {
      return json_error(StatusCode::FORBIDDEN, "register_disabled", "服务端已关闭注册");
    }
    RegisterMode::FirstOnly if user_count > 0 => {
      return json_error(
        StatusCode::FORBIDDEN,
        "register_locked",
        "已存在管理员账号，服务端已自动关闭公开注册",
      );
    }
    _ => {}
  }

  let exists: i64 = tx
    .query_row(
      "SELECT COUNT(*) FROM users WHERE username = ?1",
      params![username],
      |r| r.get(0),
    )
    .unwrap_or(0);
  if exists > 0 {
    return json_error(StatusCode::CONFLICT, "username_taken", "用户名已存在");
  }

  let ts = now_ms() as i64;
  let needs_invite_tx = requires_invite_code(&state.config, &tx, user_count > 0);
  let mut matched_db_invite: Option<(String, String)> = None;
  if let Some(ref h) = normalized_db_hash {
    let db_row: Option<(String, String, i64, i64, Option<i64>, Option<i64>)> = tx
      .query_row(
        "SELECT id, created_by, used_count, max_uses, expires_at_ms, revoked_at_ms FROM invite_codes WHERE code_hash = ?1",
        params![h],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
      )
      .optional()
      .unwrap_or(None);
    if let Some((inv_id, created_by, used_count, max_uses, expires_at_ms, revoked_at_ms)) = db_row {
      if revoked_at_ms.is_some()
        || used_count >= max_uses
        || expires_at_ms.is_some_and(|exp| exp <= ts)
      {
        state.record_rate_hit("register:global");
        eprintln!("[audit] register rejected (invite unavailable in tx) for user={username}");
        return json_error(StatusCode::FORBIDDEN, "invalid_invite_code", "注册邀请码无效");
      }
      matched_db_invite = Some((inv_id, created_by));
    } else if !matches_env_invite_code(&state.config, &raw_invite) {
      state.record_rate_hit("register:global");
      eprintln!("[audit] register rejected (invalid invite code) for user={username}");
      return json_error(StatusCode::FORBIDDEN, "invalid_invite_code", "注册邀请码无效");
    }
  } else if needs_invite_tx {
    state.record_rate_hit("register:global");
    eprintln!("[audit] register rejected (missing invite code) for user={username}");
    return json_error(StatusCode::FORBIDDEN, "invalid_invite_code", "注册邀请码无效");
  }

  let user_id = Uuid::new_v4().to_string();
  let invited_by = matched_db_invite.as_ref().map(|(_, owner_id)| owner_id.as_str());
  let invite_code_id = matched_db_invite.as_ref().map(|(inv_id, _)| inv_id.as_str());
  if tx
    .execute(
      "INSERT INTO users (id, username, password_hash, created_at_ms, invited_by, invite_code_id) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
      params![user_id, username, pwd_hash, ts, invited_by, invite_code_id],
    )
    .is_err()
  {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_insert", "创建用户失败");
  }
  if let Some((ref inv_id, _)) = matched_db_invite {
    let consumed = tx
      .execute(
        "UPDATE invite_codes SET used_count = used_count + 1, used_by_user_id = ?1, used_at_ms = ?2 WHERE id = ?3 AND used_count < max_uses AND revoked_at_ms IS NULL AND (expires_at_ms IS NULL OR expires_at_ms > ?2)",
        params![user_id, ts, inv_id],
      )
      .unwrap_or(0);
    if consumed != 1 {
      state.record_rate_hit("register:global");
      eprintln!("[audit] register rejected (concurrent invite consume) for user={username}");
      return json_error(StatusCode::FORBIDDEN, "invalid_invite_code", "注册邀请码无效");
    }
  }
  let empty_active = HashSet::new();
  let Ok((device_id, token)) = upsert_device_session(
    &tx,
    &empty_active,
    &user_id,
    req.device_name.as_deref(),
    req.platform.as_deref(),
    req.device_id.as_deref(),
  ) else {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_device", "签发设备令牌失败");
  };
  if tx.commit().is_err() {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_commit", "提交失败");
  }
  state.clear_rate_bucket("register:global");
  eprintln!("[audit] user registered user={username} device={device_id}");

  Json(json!({
    "userId": user_id,
    "username": username,
    "deviceId": device_id,
    "accessToken": token,
  }))
  .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LoginReq {
  username: String,
  password: String,
  device_id: Option<String>,
  device_name: Option<String>,
  platform: Option<String>,
}

async fn login_handler(
  State(state): State<Arc<AppState>>,
  Json(req): Json<LoginReq>,
) -> Response {
  let username = match normalize_username(&req.username) {
    Ok(u) => u,
    Err(resp) => return resp,
  };
  let rate_key = format!("login:{username}");
  if state.is_rate_limited(&rate_key) {
    eprintln!("[audit] login rate-limited user={username}");
    return json_error(
      StatusCode::TOO_MANY_REQUESTS,
      "rate_limited",
      "登录失败次数过多，请 10 分钟后再试",
    );
  }
  let row: Option<(String, String)> = {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    conn
      .query_row(
        "SELECT id, password_hash FROM users WHERE username = ?1",
        params![username],
        |r| Ok((r.get(0)?, r.get(1)?)),
      )
      .optional()
      .ok()
      .flatten()
  };
  let Some((user_id, pwd_hash)) = row else {
    state.record_rate_hit(&rate_key);
    eprintln!("[audit] login failed (unknown user) user={username}");
    return json_error(StatusCode::UNAUTHORIZED, "invalid_credentials", "用户名或密码错误");
  };
  let verified = match verify_password_async(&state.hash_sem, req.password.clone(), pwd_hash).await {
    Ok(ok) => ok,
    Err(resp) => return resp,
  };
  if !verified {
    state.record_rate_hit(&rate_key);
    eprintln!("[audit] login failed (bad password) user={username}");
    return json_error(StatusCode::UNAUTHORIZED, "invalid_credentials", "用户名或密码错误");
  }
  state.clear_rate_bucket(&rate_key);
  let active_ids = active_device_ids_for_user(&state, &user_id);
  let rotated_existing = normalize_requested_device_id(req.device_id.as_deref());
  let (device_id, token) = {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    match upsert_device_session(
      &conn,
      &active_ids,
      &user_id,
      req.device_name.as_deref(),
      req.platform.as_deref(),
      req.device_id.as_deref(),
    ) {
      Ok(pair) => pair,
      Err(_) => {
        return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_device", "签发设备令牌失败");
      }
    }
  };
  if rotated_existing.as_deref() == Some(device_id.as_str()) {
    state.disconnect_device(&user_id, &device_id);
  }
  Json(json!({
    "userId": user_id,
    "username": username,
    "deviceId": device_id,
    "accessToken": token,
  }))
  .into_response()
}

async fn list_devices_handler(State(state): State<Arc<AppState>>, headers: HeaderMap) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  let mut stmt = match conn.prepare(
    "SELECT id, name, platform, created_at_ms, last_seen_ms FROM devices WHERE user_id = ?1 ORDER BY last_seen_ms DESC",
  ) {
    Ok(s) => s,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "查询失败"),
  };
  let rows = stmt.query_map(params![authed.user_id], |r| {
    let id: String = r.get(0)?;
    let name: String = r.get(1)?;
    let platform: String = r.get(2)?;
    let created_at_ms: i64 = r.get(3)?;
    let last_seen_ms: i64 = r.get(4)?;
    Ok(json!({
      "deviceId": id,
      "deviceName": name,
      "platform": platform,
      "createdAtMs": created_at_ms,
      "lastSeenMs": last_seen_ms,
      "current": id == authed.device_id,
    }))
  });
  let Ok(mapped) = rows else {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "查询设备失败");
  };
  let devices: Vec<Value> = mapped.flatten().collect();
  Json(json!({
    "username": authed.username,
    "devices": devices,
  }))
  .into_response()
}

async fn revoke_device_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Path(device_id): Path<String>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let clean_target = device_id.trim().to_string();
  let changed = {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    conn
      .execute(
        "DELETE FROM devices WHERE id = ?1 AND user_id = ?2",
        params![clean_target, authed.user_id],
      )
      .unwrap_or(0)
  };
  if changed == 0 {
    return json_error(StatusCode::NOT_FOUND, "device_not_found", "未找到目标设备");
  }
  state.disconnect_device(&authed.user_id, &clean_target);
  Json(json!({ "ok": true, "revokedDeviceId": clean_target })).into_response()
}

async fn logout_handler(State(state): State<Arc<AppState>>, headers: HeaderMap) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  if let Ok(conn) = state.db.lock() {
    let _ = conn.execute(
      "DELETE FROM devices WHERE id = ?1 AND user_id = ?2",
      params![authed.device_id, authed.user_id],
    );
  }
  state.disconnect_device(&authed.user_id, &authed.device_id);
  Json(json!({ "ok": true })).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ChangePasswordReq {
  old_password: String,
  new_password: String,
}

async fn change_password_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Json(req): Json<ChangePasswordReq>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let rate_key = format!("chgpw:{}", authed.user_id);
  if state.is_rate_limited(&rate_key) {
    return json_error(
      StatusCode::TOO_MANY_REQUESTS,
      "rate_limited",
      "修改密码失败次数过多，请稍后再试",
    );
  }
  let new_password = match validate_password(&req.new_password) {
    Ok(p) => p.to_string(),
    Err(resp) => return resp,
  };
  let row: Option<String> = {
    let conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    conn
      .query_row(
        "SELECT password_hash FROM users WHERE id = ?1",
        params![authed.user_id],
        |r| r.get(0),
      )
      .optional()
      .ok()
      .flatten()
  };
  let Some(pwd_hash) = row else {
    return json_error(StatusCode::UNAUTHORIZED, "invalid_token", "账号不存在或已失效");
  };
  let verified = match verify_password_async(&state.hash_sem, req.old_password.clone(), pwd_hash).await {
    Ok(ok) => ok,
    Err(resp) => return resp,
  };
  if !verified {
    state.record_rate_hit(&rate_key);
    eprintln!("[audit] change-password failed (bad old password) user={}", authed.username);
    return json_error(StatusCode::BAD_REQUEST, "invalid_old_password", "原密码不正确");
  }
  state.clear_rate_bucket(&rate_key);
  let new_hash = match hash_password_async(&state.hash_sem, new_password).await {
    Ok(h) => h,
    Err(resp) => return resp,
  };
  let revoked: Vec<String> = {
    let mut conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    let tx = match conn.transaction_with_behavior(TransactionBehavior::Immediate) {
      Ok(t) => t,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_tx", "事务开启失败"),
    };
    if tx
      .execute(
        "UPDATE users SET password_hash = ?1 WHERE id = ?2",
        params![new_hash, authed.user_id],
      )
      .is_err()
    {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_write", "修改密码失败");
    }
    let revoked_list: Vec<String> = {
      let mut stmt = match tx.prepare(
        "SELECT id FROM devices WHERE user_id = ?1 AND id != ?2",
      ) {
        Ok(s) => s,
        Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "查询设备失败"),
      };
      let rows = stmt.query_map(params![authed.user_id, authed.device_id], |r| {
        r.get::<_, String>(0)
      });
      match rows {
        Ok(m) => m.flatten().collect(),
        Err(_) => Vec::new(),
      }
    };
    if tx
      .execute(
        "DELETE FROM devices WHERE user_id = ?1 AND id != ?2",
        params![authed.user_id, authed.device_id],
      )
      .is_err()
    {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_write", "清理旧设备会话失败");
    }
    if tx.commit().is_err() {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_commit", "提交失败");
    }
    revoked_list
  };
  for dev in &revoked {
    state.disconnect_device(&authed.user_id, dev);
  }
  eprintln!(
    "[audit] password changed user={} revoked_devices={}",
    authed.username,
    revoked.len()
  );
  Json(json!({ "ok": true, "revokedDeviceCount": revoked.len() })).into_response()
}

async fn reset_e2ee_handler(State(state): State<Arc<AppState>>, headers: HeaderMap) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  {
    let mut conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    let tx = match conn.transaction_with_behavior(TransactionBehavior::Immediate) {
      Ok(t) => t,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_tx", "事务开启失败"),
    };
    if tx
      .execute("DELETE FROM snapshots WHERE user_id = ?1", params![authed.user_id])
      .is_err()
      || tx
        .execute("DELETE FROM events WHERE user_id = ?1", params![authed.user_id])
        .is_err()
      || tx
        .execute("DELETE FROM blobs WHERE user_id = ?1", params![authed.user_id])
        .is_err()
    {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_write", "重置云端密文失败");
    }
    if tx.commit().is_err() {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_commit", "提交失败");
    }
  }
  let _ = tokio::fs::remove_dir_all(state.blobs_dir.join(&authed.user_id)).await;
  eprintln!("[audit] e2ee reset user={} device={}", authed.username, authed.device_id);
  let notify = json!({
    "type": "e2ee_reset",
    "sourceDeviceId": authed.device_id,
  })
  .to_string();
  state.broadcast_user(&authed.user_id, Some(&authed.device_id), &notify);
  Json(json!({ "ok": true })).into_response()
}

async fn get_snapshot_handler(State(state): State<Arc<AppState>>, headers: HeaderMap) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  let row: Option<(i64, String, i64)> = conn
    .query_row(
      "SELECT revision, payload, updated_at_ms FROM snapshots WHERE user_id = ?1",
      params![authed.user_id],
      |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()
    .ok()
    .flatten();
  match row {
    Some((revision, payload, updated_at_ms)) => Json(json!({
      "exists": true,
      "revision": revision,
      "updatedAtMs": updated_at_ms,
      "sizeBytes": payload.len(),
      "payload": payload,
    }))
    .into_response(),
    None => Json(json!({
      "exists": false,
      "revision": 0,
      "updatedAtMs": 0,
      "sizeBytes": 0,
      "payload": "",
    }))
    .into_response(),
  }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PutSnapshotReq {
  payload: String,
  expected_revision: Option<i64>,
}

async fn put_snapshot_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Json(req): Json<PutSnapshotReq>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let clean_payload = req.payload.trim().to_string();
  if clean_payload.is_empty() {
    return json_error(StatusCode::BAD_REQUEST, "empty_payload", "快照密文不能为空");
  }
  if clean_payload.len() > state.config.max_snapshot_bytes {
    return json_error(
      StatusCode::PAYLOAD_TOO_LARGE,
      "payload_too_large",
      "快照体积超出服务端限制",
    );
  }

  let (new_revision, updated_at_ms) = {
    let mut conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    let tx = match conn.transaction() {
      Ok(t) => t,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_tx", "事务开启失败"),
    };
    let current_rev: i64 = tx
      .query_row(
        "SELECT revision FROM snapshots WHERE user_id = ?1",
        params![authed.user_id],
        |r| r.get(0),
      )
      .optional()
      .ok()
      .flatten()
      .unwrap_or(0);
    if let Some(exp) = req.expected_revision {
      if exp != current_rev {
        return (
          StatusCode::CONFLICT,
          Json(json!({
            "error": "revision_conflict",
            "message": "云端快照已被其他设备更新，请先拉取合并后重试",
            "currentRevision": current_rev,
          })),
        )
          .into_response();
      }
    }
    let next_rev = current_rev + 1;
    let ts = now_ms() as i64;
    if tx
      .execute(
        r#"
        INSERT INTO snapshots (user_id, revision, payload, updated_at_ms)
        VALUES (?1, ?2, ?3, ?4)
        ON CONFLICT(user_id) DO UPDATE SET
          revision = excluded.revision,
          payload = excluded.payload,
          updated_at_ms = excluded.updated_at_ms
        "#,
        params![authed.user_id, next_rev, clean_payload, ts],
      )
      .is_err()
    {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_write", "写入快照失败");
    }
    if tx.commit().is_err() {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_commit", "提交失败");
    }
    (next_rev, ts)
  };

  let notify = json!({
    "type": "snapshot_updated",
    "revision": new_revision,
    "updatedAtMs": updated_at_ms,
    "sourceDeviceId": authed.device_id,
  })
  .to_string();
  state.broadcast_user(&authed.user_id, Some(&authed.device_id), &notify);

  Json(json!({
    "ok": true,
    "revision": new_revision,
    "updatedAtMs": updated_at_ms,
    "sizeBytes": clean_payload.len(),
  }))
  .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PostEventsReq {
  events: Vec<IncomingEventItem>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct IncomingEventItem {
  event_id: String,
  kind: String,
  entity_id: String,
  ciphertext: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct StoredEventDto {
  seq: i64,
  event_id: String,
  device_id: String,
  kind: String,
  entity_id: String,
  ciphertext: String,
  created_at_ms: i64,
}

async fn post_events_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Json(req): Json<PostEventsReq>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  if req.events.is_empty() {
    return json_error(StatusCode::BAD_REQUEST, "empty_events", "事件列表不能为空");
  }
  if req.events.len() > MAX_EVENTS_BATCH {
    return json_error(
      StatusCode::BAD_REQUEST,
      "too_many_events",
      "单次最多提交 200 条增量事件",
    );
  }
  for ev in &req.events {
    if ev.kind.trim().to_ascii_lowercase().starts_with("remote_") {
      return json_error(
        StatusCode::FORBIDDEN,
        "remote_control_unsupported",
        "自建同步服务仅支持同步账号、Cookie、代理池与聊天记录，不支持远程指令控制电脑",
      );
    }
    if ev.event_id.trim().is_empty()
      || ev.event_id.len() > 128
      || ev.kind.trim().is_empty()
      || ev.kind.len() > 64
      || ev.entity_id.trim().is_empty()
      || ev.entity_id.len() > 192
      || ev.ciphertext.trim().is_empty()
      || ev.ciphertext.len() > 2 * 1024 * 1024
    {
      return json_error(StatusCode::BAD_REQUEST, "invalid_event", "事件字段无效或超出大小限制");
    }
  }

  let (inserted_events, latest_seq) = {
    let mut conn = match state.db.lock() {
      Ok(c) => c,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
    };
    let tx = match conn.transaction() {
      Ok(t) => t,
      Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_tx", "事务开启失败"),
    };
    let ts = now_ms() as i64;
    let mut inserted = Vec::new();
    for ev in &req.events {
      let clean_id = ev.event_id.trim();
      let clean_kind = ev.kind.trim();
      let clean_entity = ev.entity_id.trim();
      let clean_ct = ev.ciphertext.trim();
      let changes = tx
        .execute(
          "INSERT OR IGNORE INTO events (user_id, event_id, device_id, kind, entity_id, ciphertext, created_at_ms) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
          params![authed.user_id, clean_id, authed.device_id, clean_kind, clean_entity, clean_ct, ts],
        )
        .unwrap_or(0);
      if changes > 0 {
        let seq = tx.last_insert_rowid();
        inserted.push(StoredEventDto {
          seq,
          event_id: clean_id.to_string(),
          device_id: authed.device_id.clone(),
          kind: clean_kind.to_string(),
          entity_id: clean_entity.to_string(),
          ciphertext: clean_ct.to_string(),
          created_at_ms: ts,
        });
      }
    }
    let latest_seq: i64 = tx
      .query_row(
        "SELECT COALESCE(MAX(seq), 0) FROM events WHERE user_id = ?1",
        params![authed.user_id],
        |r| r.get(0),
      )
      .unwrap_or(0);
    if tx.commit().is_err() {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_commit", "提交事件失败");
    }
    (inserted, latest_seq)
  };

  let accepted = inserted_events.len();
  if !inserted_events.is_empty() {
    let push_msg = json!({
      "type": "events",
      "latestSeq": latest_seq,
      "sourceDeviceId": authed.device_id,
      "events": inserted_events,
    })
    .to_string();
    state.broadcast_user(&authed.user_id, Some(&authed.device_id), &push_msg);
  }

  Json(json!({
    "accepted": accepted,
    "latestSeq": latest_seq,
  }))
  .into_response()
}

#[derive(Deserialize)]
struct EventsQuery {
  since: Option<i64>,
  limit: Option<usize>,
}

async fn get_events_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Query(query): Query<EventsQuery>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let since = query.since.unwrap_or(0).max(0);
  let limit = query.limit.unwrap_or(100).clamp(1, 200);
  let conn = match state.db.lock() {
    Ok(c) => c,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_lock", "服务繁忙"),
  };
  let latest_seq: i64 = conn
    .query_row(
      "SELECT COALESCE(MAX(seq), 0) FROM events WHERE user_id = ?1",
      params![authed.user_id],
      |r| r.get(0),
    )
    .unwrap_or(0);
  let mut stmt = match conn.prepare(
    "SELECT seq, event_id, device_id, kind, entity_id, ciphertext, created_at_ms FROM events WHERE user_id = ?1 AND seq > ?2 AND LOWER(TRIM(kind)) NOT LIKE 'remote_%' ORDER BY seq ASC LIMIT ?3",
  ) {
    Ok(s) => s,
    Err(_) => return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "查询失败"),
  };
  let rows = stmt.query_map(
    params![authed.user_id, since, (limit + 1) as i64],
    |r| {
      Ok(StoredEventDto {
        seq: r.get(0)?,
        event_id: r.get(1)?,
        device_id: r.get(2)?,
        kind: r.get(3)?,
        entity_id: r.get(4)?,
        ciphertext: r.get(5)?,
        created_at_ms: r.get(6)?,
      })
    },
  );
  let Ok(mapped) = rows else {
    return json_error(StatusCode::INTERNAL_SERVER_ERROR, "db_query", "读取事件失败");
  };
  let mut events: Vec<StoredEventDto> = mapped.flatten().collect();
  let has_more = events.len() > limit;
  if has_more {
    events.truncate(limit);
  }
  Json(json!({
    "latestSeq": latest_seq,
    "hasMore": has_more,
    "events": events,
  }))
  .into_response()
}

async fn ws_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  ws: WebSocketUpgrade,
) -> Response {
  // 安全策略：仅接受 Authorization: Bearer 鉴权，禁用 URL ?token= 查询参数（避免令牌落入反代日志）。
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  ws.on_upgrade(move |socket| handle_ws_socket(state, authed, socket))
}

async fn handle_ws_socket(state: Arc<AppState>, authed: AuthedDevice, socket: WebSocket) {
  let conn_id = state.next_conn_id.fetch_add(1, Ordering::SeqCst);
  let (tx, mut rx) = mpsc::channel::<WsOutbound>(WS_OUTBOUND_QUEUE_CAP);

  if let Ok(mut clients) = state.ws_clients.lock() {
    let list = clients.entry(authed.user_id.clone()).or_default();
    if list.len() >= MAX_WS_CONNS_PER_USER {
      let oldest = list.remove(0);
      let _ = oldest.tx.try_send(WsOutbound::Close);
    }
    list.push(WsClientHandle {
      conn_id,
      device_id: authed.device_id.clone(),
      tx: tx.clone(),
    });
  }

  let (latest_seq, snapshot_revision) = state
    .db
    .lock()
    .ok()
    .map(|conn| {
      let seq: i64 = conn
        .query_row(
          "SELECT COALESCE(MAX(seq), 0) FROM events WHERE user_id = ?1",
          params![authed.user_id],
          |r| r.get(0),
        )
        .unwrap_or(0);
      let rev: i64 = conn
        .query_row(
          "SELECT revision FROM snapshots WHERE user_id = ?1",
          params![authed.user_id],
          |r| r.get(0),
        )
        .optional()
        .ok()
        .flatten()
        .unwrap_or(0);
      (seq, rev)
    })
    .unwrap_or((0, 0));

  let welcome = json!({
    "type": "welcome",
    "deviceId": authed.device_id,
    "latestSeq": latest_seq,
    "snapshotRevision": snapshot_revision,
  })
  .to_string();
  let _ = tx.try_send(WsOutbound::Text(welcome));

  let (mut ws_tx, mut ws_rx) = socket.split();
  let write_task = tokio::spawn(async move {
    while let Some(item) = rx.recv().await {
      match item {
        WsOutbound::Text(txt) => {
          if ws_tx.send(Message::Text(txt)).await.is_err() {
            break;
          }
        }
        WsOutbound::Close => {
          let _ = ws_tx.send(Message::Close(None)).await;
          break;
        }
      }
    }
  });

  while let Some(Ok(msg)) = ws_rx.next().await {
    match msg {
      Message::Text(txt) => {
        if let Ok(val) = serde_json::from_str::<Value>(&txt) {
          if val.get("type").and_then(|v| v.as_str()) == Some("ping") {
            let pong = json!({ "type": "pong", "ts": now_ms() }).to_string();
            let _ = tx.try_send(WsOutbound::Text(pong));
          }
        }
      }
      Message::Ping(data) => {
        let _ = data;
      }
      Message::Close(_) => break,
      _ => {}
    }
  }

  write_task.abort();
  if let Ok(mut clients) = state.ws_clients.lock() {
    if let Some(list) = clients.get_mut(&authed.user_id) {
      list.retain(|c| c.conn_id != conn_id);
      if list.is_empty() {
        clients.remove(&authed.user_id);
      }
    }
  }
}

fn validate_blob_sha256(raw: &str) -> Result<String, Response> {
  let clean = raw.trim().to_ascii_lowercase();
  if clean.len() != 64 || !clean.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
    return Err(json_error(
      StatusCode::BAD_REQUEST,
      "invalid_sha256",
      "Blob 标识必须为 64 位小写十六进制 SHA-256",
    ));
  }
  Ok(clean)
}

fn blob_path_for(blobs_dir: &StdPath, user_id: &str, sha256: &str) -> PathBuf {
  let safe_user = user_id
    .chars()
    .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
    .collect::<String>();
  blobs_dir.join(safe_user).join(sha256)
}

async fn head_blob_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Path(sha256): Path<String>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let hash = match validate_blob_sha256(&sha256) {
    Ok(h) => h,
    Err(resp) => return resp,
  };
  let path = blob_path_for(&state.blobs_dir, &authed.user_id, &hash);
  if path.exists() {
    StatusCode::OK.into_response()
  } else {
    StatusCode::NOT_FOUND.into_response()
  }
}

async fn put_blob_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Path(sha256): Path<String>,
  body: Bytes,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let hash = match validate_blob_sha256(&sha256) {
    Ok(h) => h,
    Err(resp) => return resp,
  };
  if body.is_empty() {
    return json_error(StatusCode::BAD_REQUEST, "empty_blob", "Blob 内容不能为空");
  }
  if body.len() > state.config.max_blob_bytes {
    return json_error(StatusCode::PAYLOAD_TOO_LARGE, "blob_too_large", "Blob 超出体积限制");
  }
  let actual = sha256_hex(&body);
  if actual != hash {
    return json_error(StatusCode::BAD_REQUEST, "sha256_mismatch", "内容 SHA-256 与路径不一致");
  }
  let path = blob_path_for(&state.blobs_dir, &authed.user_id, &hash);
  if let Some(parent) = path.parent() {
    if tokio::fs::create_dir_all(parent).await.is_err() {
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "fs_mkdir", "创建 Blob 目录失败");
    }
  }
  if !path.exists() {
    let tmp = path.with_extension(format!("tmp.{}", Uuid::new_v4().simple()));
    if tokio::fs::write(&tmp, &body).await.is_err() {
      let _ = tokio::fs::remove_file(&tmp).await;
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "fs_write", "写入 Blob 失败");
    }
    if tokio::fs::rename(&tmp, &path).await.is_err() {
      let _ = tokio::fs::remove_file(&tmp).await;
      return json_error(StatusCode::INTERNAL_SERVER_ERROR, "fs_rename", "保存 Blob 失败");
    }
  }
  if let Ok(conn) = state.db.lock() {
    let _ = conn.execute(
      "INSERT OR IGNORE INTO blobs (user_id, sha256, size_bytes, created_at_ms) VALUES (?1, ?2, ?3, ?4)",
      params![authed.user_id, hash, body.len() as i64, now_ms() as i64],
    );
  }
  Json(json!({ "ok": true, "sha256": hash, "sizeBytes": body.len() })).into_response()
}

async fn get_blob_handler(
  State(state): State<Arc<AppState>>,
  headers: HeaderMap,
  Path(sha256): Path<String>,
) -> Response {
  let authed = match authenticate_request(&state, &headers, None) {
    Ok(a) => a,
    Err(resp) => return resp,
  };
  let hash = match validate_blob_sha256(&sha256) {
    Ok(h) => h,
    Err(resp) => return resp,
  };
  let path = blob_path_for(&state.blobs_dir, &authed.user_id, &hash);
  let Ok(bytes) = tokio::fs::read(&path).await else {
    return json_error(StatusCode::NOT_FOUND, "blob_not_found", "未找到目标 Blob");
  };
  ([(header::CONTENT_TYPE, "application/octet-stream")], bytes).into_response()
}
