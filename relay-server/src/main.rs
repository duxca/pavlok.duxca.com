//! Pavlok relay server: publish / long-poll command queue.
//!
//! Rust (axum) port of server.py. The wire protocol is unchanged: Muse
//! publishes a command with POST /publish; the bridge on the phone
//! long-polls GET /poll (held up to HOLD_SECONDS) and executes what
//! arrives. Commands carry a publisher-assigned seq and an expiry; expired
//! commands are dropped server-side and the bridge re-checks expiry itself.
//!
//! Endpoints:
//!   POST /publish  (Bearer PUBLISH_TOKEN)   {seq,type,value,count,expires_at}
//!   GET  /poll     (Bearer SUBSCRIBE_TOKEN) -> one command JSON, or 204
//!   POST /ack      (Bearer SUBSCRIBE_TOKEN) {seq,ok,detail}
//!   GET  /state    (Bearer PUBLISH_TOKEN)   queue/delivery diagnostics
//!   GET  /healthz  (no auth)                {"ok":true}
//!
//! Config comes from the environment (same variables as server.py):
//!   PUBLISH_TOKEN, SUBSCRIBE_TOKEN (required), LISTEN_HOST, LISTEN_PORT.
//! Tokens are never logged.
//!
//! Resource limits (F-01 / F-02), all overridable via environment:
//!   MAX_CONCURRENT_REQUESTS  (default 32)      - simultaneous in-flight requests
//!   SOCKET_TIMEOUT_SECONDS   (default 30)      - per-request timeout (except /poll)
//!   MAX_POLL_WAITERS         (default 8)       - simultaneous long-poll waiters
//!   MAX_QUEUE_LENGTH         (default 100)     - max queued commands
//!   MAX_TTL_MS               (default 3600000) - max command TTL
//!   STATE_QUEUED_SEQS_LIMIT  (default 20)      - max queued_seqs returned by /state

use std::collections::VecDeque;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::Router;
use axum::extract::{Request, State};
use axum::http::{HeaderMap, Method, StatusCode, header};
use axum::middleware::{self, Next};
use axum::response::Response;
use axum::routing::any;
use serde::Serialize;
use serde_json::{Number, Value, json};
use subtle::ConstantTimeEq;
use tokio::sync::{Mutex, Notify, Semaphore};

const HOLD_SECONDS: f64 = 50.0;
const MAX_BODY: usize = 8192;
const TYPES: [&str; 4] = ["ping", "zap", "vibrate", "beep"];

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Same semantics as server.py: unset, empty, unparsable, or non-positive
/// values fall back to the default.
fn env_usize(name: &str, default: usize) -> usize {
    match std::env::var(name) {
        Ok(raw) if !raw.is_empty() => raw
            .parse::<usize>()
            .ok()
            .filter(|v| *v > 0)
            .unwrap_or(default),
        _ => default,
    }
}

fn env_f64(name: &str, default: f64) -> f64 {
    match std::env::var(name) {
        Ok(raw) if !raw.is_empty() => raw
            .parse::<f64>()
            .ok()
            .filter(|v| *v > 0.0)
            .unwrap_or(default),
        _ => default,
    }
}

#[derive(Clone, Serialize)]
struct Command {
    seq: u64,
    #[serde(rename = "type")]
    kind: String,
    expires_at: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    value: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    count: Option<i64>,
}

#[derive(Default)]
struct Inner {
    queue: VecDeque<Command>,
    last_publish_at: Option<i64>,
    last_poll_at: Option<i64>,
    last_ack_seq: Option<Number>,
    last_ack_at: Option<i64>,
    last_ack_ok: Option<bool>,
    last_ack_detail: Option<String>,
    published_total: u64,
    delivered_total: u64,
    expired_total: u64,
}

impl Inner {
    /// Drop expired commands from the queue, counting them. Caller holds
    /// the lock; mirrors prune_expired_locked() in server.py.
    fn prune_expired(&mut self) {
        let now = now_ms();
        let before = self.queue.len();
        self.queue.retain(|c| c.expires_at > now);
        self.expired_total += (before - self.queue.len()) as u64;
    }

    fn pop_ready(&mut self) -> Option<Command> {
        self.prune_expired();
        let cmd = self.queue.pop_front()?;
        self.delivered_total += 1;
        Some(cmd)
    }
}

struct AppState {
    inner: Mutex<Inner>,
    /// Signalled (notify_waiters) whenever a command is published.
    /// Pollers arm `notified()` with enable() before checking the queue,
    /// so a publish racing the check cannot be missed.
    notify: Notify,
    publish_token: Vec<u8>,
    subscribe_token: Vec<u8>,
    request_sem: Arc<Semaphore>,
    poll_sem: Arc<Semaphore>,
    socket_timeout: Duration,
    max_poll_waiters: usize,
    max_queue_length: usize,
    max_ttl_ms: i64,
    state_queued_seqs_limit: usize,
}

fn json_response(status: StatusCode, body: String) -> Response {
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "application/json")
        .body(axum::body::Body::from(body))
        .expect("static response parts are valid")
}

/// Serialize a struct preserving field declaration order, so responses
/// keep the same key order server.py produced (its dicts were built in
/// field order; going through serde_json::Value would sort the keys).
fn json_struct<T: Serialize>(status: StatusCode, value: &T) -> Response {
    let body = serde_json::to_string(value).expect("serializing response structs cannot fail");
    json_response(status, body)
}

fn error_json(status: StatusCode, error: &str) -> Response {
    json_response(
        status,
        format!("{{\"ok\":false,\"error\":{}}}", json!(error)),
    )
}

fn unauthorized() -> Response {
    error_json(StatusCode::UNAUTHORIZED, "unauthorized")
}

fn not_found() -> Response {
    error_json(StatusCode::NOT_FOUND, "not found")
}

/// Bearer check with the same parsing as server.py: scheme is
/// case-insensitive, the token is stripped, comparison is constant-time.
fn token_ok(headers: &HeaderMap, expected: &[u8]) -> bool {
    if expected.is_empty() {
        return false;
    }
    let Some(header) = headers.get(header::AUTHORIZATION) else {
        return false;
    };
    let Ok(header) = header.to_str() else {
        return false;
    };
    let Some((scheme, rest)) = header.split_once(' ') else {
        return false;
    };
    if !scheme.eq_ignore_ascii_case("bearer") {
        return false;
    }
    bool::from(rest.trim().as_bytes().ct_eq(expected))
}

/// Read a JSON body with server.py's rules: Content-Length must be within
/// 1..=MAX_BODY and the body must parse as JSON. Anything else is None,
/// which callers report as "invalid json" (or "seq required" for /ack).
async fn read_json_body(req: Request) -> Option<Value> {
    let (parts, body) = req.into_parts();
    if let Some(raw) = parts.headers.get(header::CONTENT_LENGTH) {
        let len: i64 = raw.to_str().ok()?.parse().ok()?;
        if len <= 0 || len > MAX_BODY as i64 {
            return None;
        }
    }
    // One byte of slack so an oversized body is detected, not truncated.
    let bytes = axum::body::to_bytes(body, MAX_BODY + 1).await.ok()?;
    if bytes.is_empty() || bytes.len() > MAX_BODY {
        return None;
    }
    serde_json::from_slice(&bytes).ok()
}

/// Accept only JSON integers (never booleans), like Python's isinstance
/// checks. Returns the value as u64 when it is non-negative.
fn as_non_negative_int(value: &Value) -> Option<u64> {
    let number = value.as_number()?;
    if let Some(u) = number.as_u64() {
        return Some(u);
    }
    match number.as_i64() {
        Some(i) if i >= 0 => Some(i as u64),
        _ => None,
    }
}

/// Global gate, applied to every request before routing logic:
/// - F-01: cap simultaneous in-flight requests (503 + Retry-After, as in
///   server.py's handle_one_request).
/// - Paths with a query string 404, because server.py compared the raw
///   path including the query.
/// - Every route except /poll gets the socket timeout; /poll has its own
///   50 s hold semantics (in server.py the timeout applied to socket I/O,
///   never to the condition wait).
///
/// Also logs method + path only (never headers: they carry tokens).
async fn gate(State(state): State<Arc<AppState>>, req: Request, next: Next) -> Response {
    tracing::info!("{} {}", req.method(), req.uri().path());
    let Ok(_permit) = state.request_sem.clone().try_acquire_owned() else {
        let mut resp = error_json(StatusCode::SERVICE_UNAVAILABLE, "too many requests");
        resp.headers_mut()
            .insert(header::RETRY_AFTER, header::HeaderValue::from_static("1"));
        resp.headers_mut().insert(
            header::CONNECTION,
            header::HeaderValue::from_static("close"),
        );
        return resp;
    };
    if req.uri().query().is_some() {
        return not_found();
    }
    if req.uri().path() == "/poll" {
        next.run(req).await
    } else {
        match tokio::time::timeout(state.socket_timeout, next.run(req)).await {
            Ok(resp) => resp,
            Err(_) => error_json(StatusCode::SERVICE_UNAVAILABLE, "request timeout"),
        }
    }
}

async fn publish(State(state): State<Arc<AppState>>, req: Request) -> Response {
    if req.method() != Method::POST {
        return not_found();
    }
    if !token_ok(req.headers(), &state.publish_token) {
        return unauthorized();
    }
    let Some(body) = read_json_body(req).await else {
        return error_json(StatusCode::BAD_REQUEST, "invalid json");
    };
    let Some(obj) = body.as_object() else {
        return error_json(StatusCode::BAD_REQUEST, "invalid json");
    };
    let Some(seq) = obj.get("seq").and_then(as_non_negative_int) else {
        return error_json(
            StatusCode::BAD_REQUEST,
            "seq must be a non-negative integer",
        );
    };
    let Some(kind) = obj.get("type").and_then(Value::as_str) else {
        return error_json(StatusCode::BAD_REQUEST, "unknown type");
    };
    if !TYPES.contains(&kind) {
        return error_json(StatusCode::BAD_REQUEST, "unknown type");
    }
    // expires_at accepts ints and floats (truncated), as in server.py.
    let Some(expires_at) = obj
        .get("expires_at")
        .and_then(|v| v.as_i64().or_else(|| v.as_f64().map(|f| f as i64)))
    else {
        return error_json(StatusCode::BAD_REQUEST, "expires_at must be epoch ms");
    };
    let mut cmd = Command {
        seq,
        kind: kind.to_string(),
        expires_at,
        value: None,
        count: None,
    };
    if kind != "ping" {
        let Some(value) = obj
            .get("value")
            .and_then(as_non_negative_int)
            .filter(|v| (1..=100).contains(v))
        else {
            return error_json(StatusCode::BAD_REQUEST, "value must be 1..100");
        };
        let count = match obj.get("count") {
            None => 1,
            Some(c) => match as_non_negative_int(c).filter(|v| (1..=7).contains(v)) {
                Some(c) => c,
                None => return error_json(StatusCode::BAD_REQUEST, "count must be 1..7"),
            },
        };
        cmd.value = Some(value as i64);
        cmd.count = Some(count as i64);
    }
    let now = now_ms();
    if expires_at <= now {
        return error_json(StatusCode::BAD_REQUEST, "already expired");
    }
    if expires_at > now + state.max_ttl_ms {
        return json_response(
            StatusCode::BAD_REQUEST,
            format!(
                "{{\"ok\":false,\"error\":\"ttl too large\",\"max_ttl_ms\":{}}}",
                state.max_ttl_ms
            ),
        );
    }
    let queue_full = {
        let mut inner = state.inner.lock().await;
        inner.prune_expired();
        if inner.queue.len() >= state.max_queue_length {
            Some(inner.queue.len())
        } else {
            inner.queue.push_back(cmd);
            inner.last_publish_at = Some(now_ms());
            inner.published_total += 1;
            None
        }
    };
    if let Some(queue_length) = queue_full {
        return json_response(
            StatusCode::SERVICE_UNAVAILABLE,
            format!(
                "{{\"ok\":false,\"error\":\"queue full\",\"queue_length\":{},\"max_queue_length\":{}}}",
                queue_length, state.max_queue_length
            ),
        );
    }
    state.notify.notify_waiters();
    json_response(
        StatusCode::OK,
        format!("{{\"ok\":true,\"queued\":true,\"seq\":{}}}", seq),
    )
}

async fn poll(State(state): State<Arc<AppState>>, req: Request) -> Response {
    if req.method() != Method::GET {
        return not_found();
    }
    if !token_ok(req.headers(), &state.subscribe_token) {
        return unauthorized();
    }
    // F-01: cap simultaneous long-poll waiters. The permit is held for the
    // whole hold; if the client disconnects, hyper drops this future and
    // the permit is released with it, so waiters cannot leak.
    let Ok(_permit) = state.poll_sem.clone().try_acquire_owned() else {
        return json_response(
            StatusCode::SERVICE_UNAVAILABLE,
            format!(
                "{{\"ok\":false,\"error\":\"too many poll waiters\",\"max_poll_waiters\":{}}}",
                state.max_poll_waiters
            ),
        );
    };
    let deadline = Instant::now() + Duration::from_secs_f64(HOLD_SECONDS);
    {
        let mut inner = state.inner.lock().await;
        inner.last_poll_at = Some(now_ms());
        if let Some(cmd) = inner.pop_ready() {
            return json_struct(StatusCode::OK, &cmd);
        }
    }
    loop {
        // Arm the notification before checking the queue: a publish that
        // lands between the check and the wait still wakes this poller.
        let notified = state.notify.notified();
        tokio::pin!(notified);
        let _ = notified.as_mut().enable();
        {
            let mut inner = state.inner.lock().await;
            if let Some(cmd) = inner.pop_ready() {
                return json_struct(StatusCode::OK, &cmd);
            }
        }
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Response::builder()
                .status(StatusCode::NO_CONTENT)
                .body(axum::body::Body::empty())
                .expect("static response parts are valid");
        }
        if tokio::time::timeout(remaining, notified).await.is_err() {
            // Deadline reached: one last check, then 204 (server.py loop
            // does the same prune/pop before giving up).
            let mut inner = state.inner.lock().await;
            if let Some(cmd) = inner.pop_ready() {
                return json_struct(StatusCode::OK, &cmd);
            }
            return Response::builder()
                .status(StatusCode::NO_CONTENT)
                .body(axum::body::Body::empty())
                .expect("static response parts are valid");
        }
    }
}

async fn ack(State(state): State<Arc<AppState>>, req: Request) -> Response {
    if req.method() != Method::POST {
        return not_found();
    }
    if !token_ok(req.headers(), &state.subscribe_token) {
        return unauthorized();
    }
    let body = read_json_body(req).await;
    let seq = body
        .as_ref()
        .and_then(|b| b.as_object())
        .and_then(|o| o.get("seq"))
        .and_then(Value::as_number)
        .cloned();
    let Some(seq) = seq else {
        return error_json(StatusCode::BAD_REQUEST, "seq required");
    };
    let obj = body.as_ref().and_then(Value::as_object);
    // Keep the execution result: an ack alone does not prove a stimulus
    // was delivered (e.g. BLE disconnected -> ok false).
    let ack_ok = obj.and_then(|o| o.get("ok")).and_then(Value::as_bool);
    let ack_detail = obj
        .and_then(|o| o.get("detail"))
        .and_then(Value::as_str)
        .map(|d| d.chars().take(200).collect::<String>());
    {
        let mut inner = state.inner.lock().await;
        inner.last_ack_seq = Some(seq);
        inner.last_ack_at = Some(now_ms());
        inner.last_ack_ok = ack_ok;
        inner.last_ack_detail = ack_detail;
    }
    json_response(StatusCode::OK, "{\"ok\":true}".to_string())
}

#[derive(Serialize)]
struct StateSnapshot {
    last_publish_at: Option<i64>,
    last_poll_at: Option<i64>,
    last_ack_seq: Option<Number>,
    last_ack_at: Option<i64>,
    last_ack_ok: Option<bool>,
    last_ack_detail: Option<String>,
    published_total: u64,
    delivered_total: u64,
    expired_total: u64,
    queue_length: usize,
    queued_seqs: Vec<u64>,
    queued_seqs_truncated: bool,
    ok: bool,
    now: i64,
}

async fn state_handler(State(state): State<Arc<AppState>>, req: Request) -> Response {
    if req.method() != Method::GET {
        return not_found();
    }
    if !token_ok(req.headers(), &state.publish_token) {
        return unauthorized();
    }
    let snapshot = {
        let mut inner = state.inner.lock().await;
        inner.prune_expired();
        StateSnapshot {
            last_publish_at: inner.last_publish_at,
            last_poll_at: inner.last_poll_at,
            last_ack_seq: inner.last_ack_seq.clone(),
            last_ack_at: inner.last_ack_at,
            last_ack_ok: inner.last_ack_ok,
            last_ack_detail: inner.last_ack_detail.clone(),
            published_total: inner.published_total,
            delivered_total: inner.delivered_total,
            expired_total: inner.expired_total,
            queue_length: inner.queue.len(),
            // F-02: cap returned seqs; the total is in queue_length.
            queued_seqs: inner
                .queue
                .iter()
                .take(state.state_queued_seqs_limit)
                .map(|c| c.seq)
                .collect(),
            queued_seqs_truncated: inner.queue.len() > state.state_queued_seqs_limit,
            ok: true,
            now: now_ms(),
        }
    };
    json_struct(StatusCode::OK, &snapshot)
}

async fn healthz(req: Request) -> Response {
    if req.method() != Method::GET {
        return not_found();
    }
    json_response(StatusCode::OK, "{\"ok\":true}".to_string())
}

async fn shutdown_signal() {
    let ctrl_c = async {
        tokio::signal::ctrl_c()
            .await
            .expect("failed to install Ctrl+C handler");
    };
    #[cfg(unix)]
    let terminate = async {
        tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
            .expect("failed to install SIGTERM handler")
            .recv()
            .await;
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
}

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_writer(std::io::stderr)
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let publish_token = std::env::var("PUBLISH_TOKEN").unwrap_or_default();
    let subscribe_token = std::env::var("SUBSCRIBE_TOKEN").unwrap_or_default();
    if publish_token.is_empty() || subscribe_token.is_empty() {
        eprintln!("PUBLISH_TOKEN and SUBSCRIBE_TOKEN must be set");
        std::process::exit(1);
    }
    if publish_token == subscribe_token {
        eprintln!("publish and subscribe tokens must differ");
        std::process::exit(1);
    }
    let host = std::env::var("LISTEN_HOST").unwrap_or_else(|_| "127.0.0.1".to_string());
    let port: u16 = std::env::var("LISTEN_PORT")
        .unwrap_or_else(|_| "17611".to_string())
        .parse()
        .unwrap_or_else(|_| {
            eprintln!("LISTEN_PORT must be a valid port number");
            std::process::exit(1);
        });

    let max_concurrent_requests = env_usize("MAX_CONCURRENT_REQUESTS", 32);
    let state = Arc::new(AppState {
        inner: Mutex::new(Inner::default()),
        notify: Notify::new(),
        publish_token: publish_token.into_bytes(),
        subscribe_token: subscribe_token.into_bytes(),
        request_sem: Arc::new(Semaphore::new(max_concurrent_requests)),
        poll_sem: Arc::new(Semaphore::new(env_usize("MAX_POLL_WAITERS", 8))),
        socket_timeout: Duration::from_secs_f64(env_f64("SOCKET_TIMEOUT_SECONDS", 30.0)),
        max_poll_waiters: env_usize("MAX_POLL_WAITERS", 8),
        max_queue_length: env_usize("MAX_QUEUE_LENGTH", 100),
        max_ttl_ms: env_usize("MAX_TTL_MS", 3_600_000) as i64,
        state_queued_seqs_limit: env_usize("STATE_QUEUED_SEQS_LIMIT", 20),
    });

    let app = Router::new()
        .route("/publish", any(publish))
        .route("/poll", any(poll))
        .route("/ack", any(ack))
        .route("/state", any(state_handler))
        .route("/healthz", any(healthz))
        .fallback(|| async { not_found() })
        .layer(middleware::from_fn_with_state(state.clone(), gate))
        .with_state(state);

    let listener = tokio::net::TcpListener::bind((host.as_str(), port))
        .await
        .unwrap_or_else(|e| {
            eprintln!("failed to bind {host}:{port}: {e}");
            std::process::exit(1);
        });
    eprintln!("pavlok-relay listening on {host}:{port}");
    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await
        .expect("server error");
}
