use axum::{
    body::Body,
    extract::{Path, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use futures_util::{StreamExt, TryStreamExt};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};
use std::sync::{
    atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    Arc, Mutex as StdMutex,
};
use std::time::{Duration, Instant};
use tokio::sync::{Mutex, Notify, RwLock};
use url::Url;

use crate::stalker;

// Matching github.com/kidpoleon/stalkerhek constants & live-TV continuity parameters
const MAX_SEGMENTS_IN_RING: usize = 6;
const MAX_SEGMENT_BYTES: usize = 3_500_000;
const HARD_OOM_SEGMENT_BYTES: usize = 6_000_000;
const MIN_KEYFRAME_PTS_MS: i64 = 1_600;
const EMERGENCY_CUT_MS: u128 = 4_500;
const STARTUP_KEYFRAME_TIMEOUT_MS: u128 = 2_500;
const MAX_STAGED_VIDEO_PACKETS: usize = 16;
const MAX_TOTAL_STAGED_PACKETS: usize = 64;
const SESSION_IDLE_TIMEOUT_SECS: u64 = 120;
const UPSTREAM_READ_STALL_SECS: u64 = 45;
const RESPONSE_HEADER_TIMEOUT_SECS: u64 = 35;
const HLS_LINK_TTL_SECS: u64 = 180;
const MEDIA_LINK_TTL_SECS: u64 = 45;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct LiveStreamConfig {
    pub session_id: String,
    pub resolved_url: String,
    pub cmd: String,
    pub stream_id: String,
    pub portal_url: String,
    pub endpoint_url: String,
    pub mac: String,
    pub serial_number: String,
    pub device_id: String,
    pub device_id2: String,
    pub signature: String,
    pub token: String,
    pub stb_model: String,
    pub timezone: String,
    pub user_agent: String,
    pub x_user_agent: String,
    pub headers: HashMap<String, String>,
    pub prefer_eu_dns: bool,
    pub prefer_hls: bool,
    pub watchdog_timeout_sec: i64,
}

#[derive(Debug, Clone)]
pub struct TsSegment {
    pub seq: usize,
    pub duration_secs: f32,
    pub discontinuity: bool,
    pub data: Vec<u8>,
}

#[derive(Debug, Default)]
pub struct TsRingState {
    pub segments: VecDeque<TsSegment>,
    pub next_seq: usize,
    pub pump_started: bool,
    pub inject_discontinuity_once: bool,
    pub last_push_was_flush: bool,
    pub last_error: Option<String>,
}

#[derive(Debug, Default)]
pub struct HlsPlaylistContinuity {
    pub seq_offset: usize,
    pub last_emitted_seq: usize,
    pub last_seg_count: usize,
    pub inject_discontinuity_once: bool,
    pub last_valid_playlist: Option<String>,
    pub stale_replay_count: usize,
}

struct PreOpenedTs {
    generation: u64,
    resp: reqwest::Response,
    final_url: String,
    initial_chunk: Vec<u8>,
}

pub struct LiveSession {
    pub id: String,
    pub config: RwLock<LiveStreamConfig>,
    pub current_url: RwLock<String>,
    pub mode: RwLock<SessionMode>,
    pub ts_ring: Mutex<TsRingState>,
    pub continuity: Mutex<HlsPlaylistContinuity>,
    pub initial_probed_playlist: Mutex<Option<(String, String)>>,
    pub stopped: AtomicBool,
    pub pump_generation: AtomicU64,
    pub pump_wakeup: Notify,
    pub last_access: StdMutex<Instant>,
    pub last_link_resolved: StdMutex<Instant>,
    pub probe_lock: Mutex<()>,
    pub refresh_lock: Mutex<()>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionMode {
    Unknown,
    UpstreamHls,
    RawTsSegmenter,
}

impl LiveSession {
    pub fn touch(&self) {
        if let Ok(mut guard) = self.last_access.lock() {
            *guard = Instant::now();
        }
    }

    pub fn mark_link_resolved(&self) {
        if let Ok(mut guard) = self.last_link_resolved.lock() {
            *guard = Instant::now();
        }
    }

    pub fn is_link_expired(&self, mode: SessionMode) -> bool {
        let ttl = match mode {
            SessionMode::UpstreamHls => HLS_LINK_TTL_SECS,
            SessionMode::RawTsSegmenter | SessionMode::Unknown => MEDIA_LINK_TTL_SECS,
        };
        self.last_link_resolved
            .lock()
            .map(|t| t.elapsed().as_secs() >= ttl)
            .unwrap_or(false)
    }

    pub fn idle_secs(&self) -> u64 {
        self.last_access
            .lock()
            .map(|t| t.elapsed().as_secs())
            .unwrap_or(0)
    }

    pub fn is_stopped(&self) -> bool {
        self.stopped.load(Ordering::Relaxed)
    }
}

pub struct LiveHlsState {
    pub sessions: RwLock<HashMap<String, Arc<LiveSession>>>,
    pub server_port: AtomicUsize,
    pub server_start_lock: Mutex<()>,
    pub stream_client: reqwest::Client,
    pub session_counter: AtomicUsize,
}

impl Default for LiveHlsState {
    fn default() -> Self {
        Self::new()
    }
}

impl LiveHlsState {
    pub fn new() -> Self {
        // Matching stalkerhek hls/utils.go & proxy/utils.go:
        // NO whole-request Client.Timeout on streaming client; HTTP/1.1 + 45s keepalive pool.
        let stream_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(12))
            .http1_only()
            .redirect(reqwest::redirect::Policy::none())
            .pool_idle_timeout(Duration::from_secs(45))
            .pool_max_idle_per_host(8)
            .build()
            .unwrap_or_default();

        Self {
            sessions: RwLock::new(HashMap::new()),
            server_port: AtomicUsize::new(0),
            server_start_lock: Mutex::new(()),
            stream_client,
            session_counter: AtomicUsize::new(1),
        }
    }

    pub async fn ensure_server(self: &Arc<Self>) -> Result<u16, String> {
        let existing = self.server_port.load(Ordering::Acquire);
        if existing > 0 {
            return Ok(existing as u16);
        }
        let _guard = self.server_start_lock.lock().await;
        let existing2 = self.server_port.load(Ordering::Acquire);
        if existing2 > 0 {
            return Ok(existing2 as u16);
        }

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|e| format!("Failed to bind localhost HLS proxy: {e}"))?;
        let port = listener
            .local_addr()
            .map_err(|e| format!("Failed to read bound port: {e}"))?
            .port();

        let router = build_router(Arc::clone(self));
        self.server_port.store(port as usize, Ordering::Release);

        tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        tracing::info!("[LiveHLS] Rust Stalkerhek HLS proxy listening on http://127.0.0.1:{port}");
        Ok(port)
    }

    pub async fn register_session(
        self: &Arc<Self>,
        mut cfg: LiveStreamConfig,
    ) -> Result<(String, String), String> {
        let port = self.ensure_server().await?;
        let sid = if cfg.session_id.trim().is_empty() {
            let n = self.session_counter.fetch_add(1, Ordering::Relaxed);
            format!("s{n}")
        } else {
            cfg.session_id.trim().to_string()
        };
        cfg.session_id = sid.clone();

        let initial_url = cfg.resolved_url.trim().to_string();
        let now = Instant::now();
        let session = Arc::new(LiveSession {
            id: sid.clone(),
            config: RwLock::new(cfg),
            current_url: RwLock::new(initial_url),
            mode: RwLock::new(SessionMode::Unknown),
            ts_ring: Mutex::new(TsRingState::default()),
            continuity: Mutex::new(HlsPlaylistContinuity::default()),
            initial_probed_playlist: Mutex::new(None),
            stopped: AtomicBool::new(false),
            pump_generation: AtomicU64::new(0),
            pump_wakeup: Notify::new(),
            last_access: StdMutex::new(now),
            last_link_resolved: StdMutex::new(now),
            probe_lock: Mutex::new(()),
            refresh_lock: Mutex::new(()),
        });

        {
            let mut map = self.sessions.write().await;
            if map.len() >= 4 {
                let stale_keys: Vec<String> = map
                    .iter()
                    .filter(|(k, v)| {
                        *k != &sid && (v.is_stopped() || v.idle_secs() > SESSION_IDLE_TIMEOUT_SECS)
                    })
                    .map(|(k, _)| k.clone())
                    .collect();
                for k in stale_keys {
                    if let Some(old) = map.remove(&k) {
                        old.stopped.store(true, Ordering::Relaxed);
                        old.pump_wakeup.notify_waiters();
                    }
                }
            }
            if let Some(prev) = map.insert(sid.clone(), Arc::clone(&session)) {
                prev.stopped.store(true, Ordering::Relaxed);
                prev.pump_wakeup.notify_waiters();
            }
        }

        // Start portal watchdog heartbeat task (keeps portal session/token alive for hours)
        spawn_session_watchdog(Arc::clone(&session));

        // Warm probe in background with single-socket TS handoff so first playlist returns fast
        let warm_state = Arc::clone(self);
        let warm_session = Arc::clone(&session);
        tokio::spawn(async move {
            let _ = ensure_probed(&warm_state, &warm_session).await;
        });

        let proxy_url = format!("http://127.0.0.1:{port}/live/{sid}/index.m3u8");
        Ok((sid, proxy_url))
    }

    pub async fn update_session_target(
        self: &Arc<Self>,
        session_id: &str,
        new_url: &str,
        new_token: Option<String>,
        new_headers: Option<HashMap<String, String>>,
    ) -> bool {
        let session = {
            let map = self.sessions.read().await;
            map.get(session_id).cloned()
        };
        let Some(sess) = session else {
            return false;
        };
        sess.touch();
        let clean_new_url = new_url.trim();
        if !clean_new_url.is_empty() {
            let mut cfg = sess.config.write().await;
            cfg.resolved_url = clean_new_url.to_string();
            if let Some(hdrs) = new_headers {
                if !hdrs.is_empty() {
                    cfg.headers = hdrs;
                }
            }
            if let Some(tok) = new_token {
                if !tok.is_empty() {
                    if !cfg.headers.is_empty() {
                        cfg.headers
                            .retain(|k, _| !k.eq_ignore_ascii_case("authorization"));
                        cfg.headers
                            .insert("Authorization".to_string(), format!("Bearer {tok}"));
                    }
                    cfg.token = tok;
                }
            }
            *sess.current_url.write().await = clean_new_url.to_string();
            sess.mark_link_resolved();
        }
        sess.pump_generation.fetch_add(1, Ordering::Release);
        sess.pump_wakeup.notify_waiters();
        *sess.mode.write().await = SessionMode::Unknown;
        *sess.initial_probed_playlist.lock().await = None;
        {
            // NEVER wipe ring.segments on target reset: keep existing buffered segments valid
            // while marking discontinuity for the next upstream connection!
            let mut ring = sess.ts_ring.lock().await;
            ring.inject_discontinuity_once = true;
            ring.last_push_was_flush = false;
        }
        {
            let mut cont = sess.continuity.lock().await;
            cont.inject_discontinuity_once = true;
            cont.last_valid_playlist = None;
            cont.stale_replay_count = 0;
        }

        let warm_state = Arc::clone(self);
        let warm_session = Arc::clone(&sess);
        tokio::spawn(async move {
            let _ = ensure_probed(&warm_state, &warm_session).await;
        });
        true
    }

    pub async fn stop_session(&self, session_id: &str) -> bool {
        let mut map = self.sessions.write().await;
        if let Some(sess) = map.remove(session_id) {
            sess.stopped.store(true, Ordering::Relaxed);
            sess.pump_wakeup.notify_waiters();
            true
        } else {
            false
        }
    }

    pub async fn stop_all(&self) {
        let mut map = self.sessions.write().await;
        for (_, sess) in map.drain() {
            sess.stopped.store(true, Ordering::Relaxed);
            sess.pump_wakeup.notify_waiters();
        }
    }

    pub async fn status_json(&self) -> serde_json::Value {
        let map = self.sessions.read().await;
        let ids: Vec<String> = map.keys().cloned().collect();
        serde_json::json!({
            "ok": true,
            "port": self.server_port.load(Ordering::Acquire),
            "activeSessions": ids.len(),
            "sessionIds": ids,
        })
    }
}

pub fn build_router(state: Arc<LiveHlsState>) -> Router {
    Router::new()
        .route("/health", get(health_handler))
        .route("/live/:session_id/index.m3u8", get(index_m3u8_handler))
        .route("/live/:session_id/sub.m3u8", get(sub_m3u8_handler))
        .route("/live/:session_id/seg/:seg_file", get(segment_handler))
        .route("/live/:session_id/res", get(resource_handler))
        .with_state(state)
}

async fn health_handler(State(st): State<Arc<LiveHlsState>>) -> impl IntoResponse {
    axum::Json(st.status_json().await)
}

#[derive(Deserialize)]
struct UrlQuery {
    u: String,
}

fn spawn_session_watchdog(sess: Arc<LiveSession>) {
    tokio::spawn(async move {
        loop {
            let cfg = sess.config.read().await.clone();
            let interval_secs = cfg.watchdog_timeout_sec.clamp(15, 30) as u64;
            tokio::time::sleep(Duration::from_secs(interval_secs)).await;
            if sess.is_stopped() || sess.idle_secs() > SESSION_IDLE_TIMEOUT_SECS {
                break;
            }
            let endpoint = if !cfg.endpoint_url.trim().is_empty() {
                cfg.endpoint_url.trim().to_string()
            } else if !cfg.portal_url.trim().is_empty() {
                format!("{}/portal.php", cfg.portal_url.trim_end_matches('/'))
            } else {
                continue;
            };
            if !endpoint.starts_with("http://") && !endpoint.starts_with("https://") {
                continue;
            }
            let model = if cfg.stb_model.trim().is_empty() {
                "MAG254".to_string()
            } else {
                cfg.stb_model.trim().to_string()
            };
            let tz = if cfg.timezone.trim().is_empty() {
                "UTC".to_string()
            } else {
                cfg.timezone.trim().to_string()
            };
            let mut client = stalker::PortalClient::new(
                endpoint,
                cfg.mac,
                String::new(),
                String::new(),
                cfg.serial_number,
                cfg.device_id,
                cfg.device_id2,
                cfg.signature,
                model,
                tz,
                true,
            );
            client.token = cfg.token;
            let _ = client.watchdog_update().await;
        }
    });
}

async fn ensure_probed(st: &Arc<LiveHlsState>, sess: &Arc<LiveSession>) -> Result<(), String> {
    if *sess.mode.read().await != SessionMode::Unknown || sess.is_stopped() {
        return Ok(());
    }
    let _guard = sess.probe_lock.lock().await;
    if *sess.mode.read().await != SessionMode::Unknown || sess.is_stopped() {
        return Ok(());
    }
    probe_session_locked(st, sess).await
}

async fn index_m3u8_handler(
    State(st): State<Arc<LiveHlsState>>,
    Path(session_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    let session = {
        let map = st.sessions.read().await;
        map.get(&session_id).cloned()
    };
    let Some(sess) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if sess.is_stopped() {
        return StatusCode::GONE.into_response();
    }
    sess.touch();

    let host = host_from_headers(&headers, st.server_port.load(Ordering::Acquire) as u16);

    if *sess.mode.read().await == SessionMode::Unknown {
        if let Err(e) = ensure_probed(&st, &sess).await {
            tracing::warn!("[LiveHLS] probe failed for {}: {}", session_id, e);
        }
    }

    let resolved_mode = *sess.mode.read().await;
    match resolved_mode {
        SessionMode::RawTsSegmenter => serve_raw_ts_playlist(&st, &sess, &host).await,
        SessionMode::UpstreamHls => serve_upstream_hls_playlist(&st, &sess, None, &host).await,
        SessionMode::Unknown => {
            let _ = refresh_stalker_link(&sess, true).await;
            if ensure_probed(&st, &sess).await.is_ok() {
                match *sess.mode.read().await {
                    SessionMode::RawTsSegmenter => {
                        return serve_raw_ts_playlist(&st, &sess, &host).await
                    }
                    SessionMode::UpstreamHls => {
                        return serve_upstream_hls_playlist(&st, &sess, None, &host).await
                    }
                    SessionMode::Unknown => {}
                }
            }
            service_unavailable_retry()
        }
    }
}

async fn sub_m3u8_handler(
    State(st): State<Arc<LiveHlsState>>,
    Path(session_id): Path<String>,
    Query(q): Query<UrlQuery>,
    headers: HeaderMap,
) -> Response {
    let session = {
        let map = st.sessions.read().await;
        map.get(&session_id).cloned()
    };
    let Some(sess) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if sess.is_stopped() {
        return StatusCode::GONE.into_response();
    }
    sess.touch();

    let Ok(bytes) = URL_SAFE_NO_PAD.decode(q.u.as_bytes()) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Ok(target_url) = String::from_utf8(bytes) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let host = host_from_headers(&headers, st.server_port.load(Ordering::Acquire) as u16);
    serve_upstream_hls_playlist(&st, &sess, Some(&target_url), &host).await
}

async fn segment_handler(
    State(st): State<Arc<LiveHlsState>>,
    Path((session_id, seg_file)): Path<(String, String)>,
) -> Response {
    let session = {
        let map = st.sessions.read().await;
        map.get(&session_id).cloned()
    };
    let Some(sess) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    sess.touch();

    let seq_str = seg_file.trim_end_matches(".ts");
    let Ok(seq) = seq_str.parse::<usize>() else {
        return StatusCode::BAD_REQUEST.into_response();
    };

    let seg_data = {
        let ring = sess.ts_ring.lock().await;
        ring.segments.iter().find(|s| s.seq == seq).map(|s| s.data.clone())
    };
    let Some(data) = seg_data else {
        return service_unavailable_retry();
    };

    let len = data.len().to_string();
    Response::builder()
        .status(StatusCode::OK)
        .header("Content-Type", "video/mp2t")
        .header("Content-Length", len)
        .header("Cache-Control", "no-store")
        .header("Access-Control-Allow-Origin", "*")
        .body(Body::from(data))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

async fn resource_handler(
    State(st): State<Arc<LiveHlsState>>,
    Path(session_id): Path<String>,
    Query(q): Query<UrlQuery>,
) -> Response {
    let session = {
        let map = st.sessions.read().await;
        map.get(&session_id).cloned()
    };
    let Some(sess) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if sess.is_stopped() {
        return StatusCode::GONE.into_response();
    }
    sess.touch();

    let Ok(bytes) = URL_SAFE_NO_PAD.decode(q.u.as_bytes()) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Ok(target_url) = String::from_utf8(bytes) else {
        return StatusCode::BAD_REQUEST.into_response();
    };

    let cfg = sess.config.read().await.clone();
    for attempt in 0..2 {
        match open_upstream_with_redirects(
            &st.stream_client,
            &target_url,
            &cfg,
            Duration::from_secs(RESPONSE_HEADER_TIMEOUT_SECS),
        )
        .await
        {
            Ok((resp, _final_url)) => {
                let status = resp.status();
                if status.is_success() {
                    let ct = resp
                        .headers()
                        .get(reqwest::header::CONTENT_TYPE)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("video/mp2t")
                        .to_string();
                    let cl = resp
                        .headers()
                        .get(reqwest::header::CONTENT_LENGTH)
                        .and_then(|v| v.to_str().ok())
                        .map(|s| s.to_string());
                    let stream = resp
                        .bytes_stream()
                        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e));
                    let mut builder = Response::builder()
                        .status(StatusCode::OK)
                        .header("Content-Type", ct)
                        .header("Cache-Control", "no-store")
                        .header("Access-Control-Allow-Origin", "*");
                    if let Some(len) = cl {
                        builder = builder.header("Content-Length", len);
                    }
                    return builder
                        .body(Body::from_stream(stream))
                        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                }
                let code = status.as_u16();
                if code == 401 || code == 403 || code == 410 || code == 458 {
                    let sess_clone = Arc::clone(&sess);
                    tokio::spawn(async move {
                        let _ = refresh_stalker_link(&sess_clone, true).await;
                    });
                    return service_unavailable_retry();
                }
                if attempt == 0 && code >= 500 {
                    tokio::time::sleep(Duration::from_millis(120)).await;
                    continue;
                }
                return StatusCode::from_u16(code)
                    .unwrap_or(StatusCode::BAD_GATEWAY)
                    .into_response();
            }
            Err(_) if attempt == 0 => {
                tokio::time::sleep(Duration::from_millis(120)).await;
            }
            Err(_) => return service_unavailable_retry(),
        }
    }
    service_unavailable_retry()
}

fn service_unavailable_retry() -> Response {
    Response::builder()
        .status(StatusCode::SERVICE_UNAVAILABLE)
        .header("Retry-After", "1")
        .header("Cache-Control", "no-store")
        .body(Body::empty())
        .unwrap_or_else(|_| StatusCode::SERVICE_UNAVAILABLE.into_response())
}

async fn probe_session_locked(st: &Arc<LiveHlsState>, sess: &Arc<LiveSession>) -> Result<(), String> {
    if sess.is_stopped() {
        return Err("Session stopped".to_string());
    }
    let current = sess.current_url.read().await.clone();
    if current.is_empty() {
        return Err("Empty upstream URL".to_string());
    }
    let my_gen = sess.pump_generation.load(Ordering::Acquire);
    let cfg = sess.config.read().await.clone();

    let (mut resp, final_url) = open_upstream_with_redirects(
        &st.stream_client,
        &current,
        &cfg,
        Duration::from_secs(RESPONSE_HEADER_TIMEOUT_SECS),
    )
    .await?;

    let status = resp.status();
    if !status.is_success() {
        return Err(format!("Probe HTTP {}", status.as_u16()));
    }
    if sess.is_stopped() || my_gen != sess.pump_generation.load(Ordering::Acquire) {
        return Err("Stale probe generation".to_string());
    }

    let ct = resp
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();

    let looks_m3u8_header = ct.contains("mpegurl") || ct.contains("x-mpegurl");

    let first_chunk = match tokio::time::timeout(Duration::from_secs(12), resp.chunk()).await {
        Ok(Ok(Some(c))) => c,
        Ok(Ok(None)) => return Err("Empty probe body".to_string()),
        Ok(Err(e)) => return Err(format!("Probe read error: {e}")),
        Err(_) => return Err("Probe body timeout".to_string()),
    };

    if sess.is_stopped() || my_gen != sess.pump_generation.load(Ordering::Acquire) {
        return Err("Stale probe generation".to_string());
    }

    let bytes_slice = first_chunk.as_ref();
    let trimmed_text = String::from_utf8_lossy(&bytes_slice[..bytes_slice.len().min(64)]);
    let is_extm3u = trimmed_text
        .trim_start_matches('\u{feff}')
        .trim_start()
        .starts_with("#EXTM3U")
        || (looks_m3u8_header && !bytes_slice.starts_with(&[0x47]));

    if is_extm3u {
        let mut full_bytes = first_chunk.to_vec();
        while full_bytes.len() < 2 * 1024 * 1024 {
            match tokio::time::timeout(Duration::from_secs(8), resp.chunk()).await {
                Ok(Ok(Some(next_chunk))) => full_bytes.extend_from_slice(&next_chunk),
                _ => break,
            }
        }
        let body_str = String::from_utf8_lossy(&full_bytes).into_owned();
        if body_str.contains("#EXTM3U") {
            *sess.initial_probed_playlist.lock().await = Some((body_str, final_url.clone()));
        }
        *sess.current_url.write().await = final_url;
        *sess.mode.write().await = SessionMode::UpstreamHls;
        return Ok(());
    }

    // Raw MPEG-TS -> single-socket handoff straight into continuous TS->HLS pump!
    *sess.current_url.write().await = final_url.clone();
    *sess.mode.write().await = SessionMode::RawTsSegmenter;
    let handoff = PreOpenedTs {
        generation: my_gen,
        resp,
        final_url,
        initial_chunk: first_chunk.to_vec(),
    };
    ensure_ts_pump_started_with_initial(st, sess, Some(handoff)).await;
    Ok(())
}

async fn ensure_ts_pump_started(st: &Arc<LiveHlsState>, sess: &Arc<LiveSession>) {
    ensure_ts_pump_started_with_initial(st, sess, None).await;
}

async fn ensure_ts_pump_started_with_initial(
    st: &Arc<LiveHlsState>,
    sess: &Arc<LiveSession>,
    initial: Option<PreOpenedTs>,
) {
    {
        let mut ring = sess.ts_ring.lock().await;
        if ring.pump_started {
            return;
        }
        ring.pump_started = true;
    }

    let state_clone = Arc::clone(st);
    let sess_clone = Arc::clone(sess);
    tokio::spawn(async move {
        run_ts_segmenter_pump(state_clone, sess_clone, initial).await;
    });
}

async fn push_ts_segments(
    sess: &Arc<LiveSession>,
    ready: Vec<TsSegment>,
    from_flush: bool,
) {
    if ready.is_empty() {
        return;
    }
    let mut ring = sess.ts_ring.lock().await;
    ring.last_push_was_flush = from_flush;
    let disc_once = ring.inject_discontinuity_once;
    if disc_once {
        ring.inject_discontinuity_once = false;
    }
    for (idx, mut seg) in ready.into_iter().enumerate() {
        let seq = ring.next_seq;
        ring.next_seq += 1;
        seg.seq = seq;
        if idx == 0 && disc_once {
            seg.discontinuity = true;
        }
        ring.segments.push_back(seg);
        while ring.segments.len() > MAX_SEGMENTS_IN_RING {
            ring.segments.pop_front();
        }
    }
}

async fn run_ts_segmenter_pump(
    st: Arc<LiveHlsState>,
    sess: Arc<LiveSession>,
    mut pending_initial: Option<PreOpenedTs>,
) {
    let mut ts_assembler = TsSegmentAssembler::new();
    let mut consecutive_failures: usize = 0;

    while !sess.is_stopped() && *sess.mode.read().await == SessionMode::RawTsSegmenter {
        if sess.idle_secs() > SESSION_IDLE_TIMEOUT_SECS {
            tracing::info!("[LiveHLS] Stopping idle TS pump for session {}", sess.id);
            break;
        }

        let handed = pending_initial.take();
        let my_gen: u64;
        let resp: reqwest::Response;
        let final_url: String;
        let initial_chunk: Option<Vec<u8>>;

        if let Some(pre) = handed {
            let cur_gen = sess.pump_generation.load(Ordering::Acquire);
            if sess.is_stopped() || pre.generation != cur_gen {
                ts_assembler.mark_discontinuity();
                consecutive_failures = 0;
                continue;
            }
            my_gen = pre.generation;
            resp = pre.resp;
            final_url = pre.final_url;
            initial_chunk = Some(pre.initial_chunk);
        } else {
            my_gen = sess.pump_generation.load(Ordering::Acquire);
            if sess.is_link_expired(SessionMode::RawTsSegmenter) {
                let _ = refresh_stalker_link(&sess, false).await;
            }
            let target_url = sess.current_url.read().await.clone();
            let cfg = sess.config.read().await.clone();
            if target_url.is_empty() {
                let _ = refresh_stalker_link(&sess, true).await;
                tokio::time::sleep(Duration::from_millis(300)).await;
                continue;
            }

            let open_res = tokio::select! {
                _ = sess.pump_wakeup.notified() => {
                    ts_assembler.mark_discontinuity();
                    consecutive_failures = 0;
                    continue;
                }
                res = open_upstream_with_redirects(
                    &st.stream_client,
                    &target_url,
                    &cfg,
                    Duration::from_secs(RESPONSE_HEADER_TIMEOUT_SECS),
                ) => res,
            };

            if sess.is_stopped() || my_gen != sess.pump_generation.load(Ordering::Acquire) {
                ts_assembler.mark_discontinuity();
                consecutive_failures = 0;
                continue;
            }

            match open_res {
                Ok((r, fu)) => {
                    let code = r.status().as_u16();
                    if !r.status().is_success() {
                        let force_reauth = code == 401
                            || code == 403
                            || code == 410
                            || code == 458
                            || consecutive_failures >= 1;
                        consecutive_failures += 1;
                        tracing::warn!(
                            "[LiveHLS] TS pump HTTP {} for {} (failures={})",
                            code,
                            sess.id,
                            consecutive_failures
                        );
                        let _ = refresh_stalker_link(&sess, force_reauth).await;
                        let backoff = (200 * consecutive_failures.min(5)) as u64;
                        tokio::time::sleep(Duration::from_millis(backoff)).await;
                        continue;
                    }
                    let ct = r
                        .headers()
                        .get(reqwest::header::CONTENT_TYPE)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    if ct.contains("mpegurl") || ct.contains("x-mpegurl") {
                        *sess.current_url.write().await = fu;
                        *sess.mode.write().await = SessionMode::UpstreamHls;
                        break;
                    }
                    resp = r;
                    final_url = fu;
                    initial_chunk = None;
                }
                Err(e) => {
                    consecutive_failures += 1;
                    tracing::warn!("[LiveHLS] TS pump connect failed ({}): {}", sess.id, e);
                    {
                        let mut ring = sess.ts_ring.lock().await;
                        ring.last_error = Some(e);
                    }
                    let _ = refresh_stalker_link(&sess, consecutive_failures >= 2).await;
                    let backoff = (200 * consecutive_failures.min(5)) as u64;
                    tokio::time::sleep(Duration::from_millis(backoff)).await;
                    continue;
                }
            }
        }

        consecutive_failures = 0;
        let mut switched_to_hls = false;
        let mut total_bytes_this_conn: usize = 0;

        if let Some(init_bytes) = initial_chunk {
            if !init_bytes.is_empty() {
                total_bytes_this_conn = total_bytes_this_conn.saturating_add(init_bytes.len());
                let ready = ts_assembler.push_bytes(&init_bytes);
                if !ready.is_empty() {
                    sess.touch();
                    push_ts_segments(&sess, ready, false).await;
                }
            }
        }

        let mut stream = resp.bytes_stream();
        loop {
            if sess.is_stopped()
                || sess.idle_secs() > SESSION_IDLE_TIMEOUT_SECS
                || my_gen != sess.pump_generation.load(Ordering::Acquire)
                || *sess.mode.read().await != SessionMode::RawTsSegmenter
            {
                break;
            }
            let next = tokio::select! {
                _ = sess.pump_wakeup.notified() => {
                    break;
                }
                res = tokio::time::timeout(
                    Duration::from_secs(UPSTREAM_READ_STALL_SECS),
                    stream.next(),
                ) => res,
            };

            match next {
                Ok(Some(Ok(chunk))) => {
                    if my_gen != sess.pump_generation.load(Ordering::Acquire) {
                        break;
                    }
                    let bytes = chunk.as_ref();
                    if bytes.is_empty() {
                        continue;
                    }
                    if total_bytes_this_conn == 0 && bytes.len() >= 7 {
                        let head = String::from_utf8_lossy(&bytes[..bytes.len().min(32)]);
                        if head.trim_start().starts_with("#EXTM3U") {
                            *sess.current_url.write().await = final_url;
                            *sess.mode.write().await = SessionMode::UpstreamHls;
                            switched_to_hls = true;
                            break;
                        }
                    }
                    total_bytes_this_conn = total_bytes_this_conn.saturating_add(bytes.len());
                    let ready = ts_assembler.push_bytes(bytes);
                    if !ready.is_empty() {
                        sess.touch();
                        push_ts_segments(&sess, ready, false).await;
                    }
                }
                Ok(Some(Err(e))) => {
                    tracing::warn!("[LiveHLS] Upstream TS stream read error ({}): {}", sess.id, e);
                    break;
                }
                Ok(None) => {
                    tracing::warn!("[LiveHLS] Upstream TS EOF ({}) — reconnecting seamlessly", sess.id);
                    break;
                }
                Err(_) => {
                    tracing::warn!(
                        "[LiveHLS] Upstream TS stalled >{}s ({}) — reconnecting seamlessly",
                        UPSTREAM_READ_STALL_SECS,
                        sess.id
                    );
                    break;
                }
            }
        }

        if my_gen == sess.pump_generation.load(Ordering::Acquire) {
            if let Some(flushed) = ts_assembler.flush_if_ready() {
                push_ts_segments(&sess, vec![flushed], true).await;
            }
        }
        ts_assembler.mark_discontinuity();

        if switched_to_hls || sess.is_stopped() || *sess.mode.read().await != SessionMode::RawTsSegmenter {
            break;
        }
        if my_gen != sess.pump_generation.load(Ordering::Acquire) {
            consecutive_failures = 0;
            continue;
        }

        if total_bytes_this_conn < 32 * 1024 {
            consecutive_failures += 1;
            let _ = refresh_stalker_link(&sess, consecutive_failures >= 2).await;
        } else {
            let _ = refresh_stalker_link(&sess, false).await;
        }
        tokio::time::sleep(Duration::from_millis(120)).await;
    }

    let mut ring = sess.ts_ring.lock().await;
    ring.pump_started = false;
}

async fn serve_raw_ts_playlist(
    st: &Arc<LiveHlsState>,
    sess: &Arc<LiveSession>,
    host: &str,
) -> Response {
    ensure_ts_pump_started(st, sess).await;

    let deadline = Instant::now() + Duration::from_secs(6);
    let mut initial_single_seg_deadline: Option<Instant> = None;

    loop {
        if sess.is_stopped() {
            return StatusCode::GONE.into_response();
        }
        if *sess.mode.read().await == SessionMode::UpstreamHls {
            return serve_upstream_hls_playlist(st, sess, None, host).await;
        }

        let (snapshot, was_flush, pump_active, next_seq_val) = {
            let ring = sess.ts_ring.lock().await;
            (
                ring.segments.iter().cloned().collect::<Vec<TsSegment>>(),
                ring.last_push_was_flush,
                ring.pump_started,
                ring.next_seq,
            )
        };
        if !snapshot.is_empty() {
            if snapshot.len() == 1
                && next_seq_val == 1
                && !was_flush
                && pump_active
                && snapshot[0].duration_secs < 2.2
            {
                let single_deadline =
                    *initial_single_seg_deadline.get_or_insert_with(|| Instant::now() + Duration::from_millis(300));
                if Instant::now() < single_deadline {
                    tokio::time::sleep(Duration::from_millis(40)).await;
                    continue;
                }
            }
            let first_seq = snapshot[0].seq;
            let mut max_dur = 3u32;
            for seg in &snapshot {
                let ceil = seg.duration_secs.ceil().max(2.0) as u32;
                if ceil > max_dur {
                    max_dur = ceil;
                }
            }
            let mut m3u8 = String::with_capacity(512);
            m3u8.push_str("#EXTM3U\n");
            m3u8.push_str("#EXT-X-VERSION:3\n");
            m3u8.push_str("#EXT-X-ALLOW-CACHE:NO\n");
            m3u8.push_str(&format!("#EXT-X-TARGETDURATION:{max_dur}\n"));
            m3u8.push_str(&format!("#EXT-X-MEDIA-SEQUENCE:{first_seq}\n"));
            for seg in &snapshot {
                if seg.discontinuity {
                    m3u8.push_str("#EXT-X-DISCONTINUITY\n");
                }
                m3u8.push_str(&format!("#EXTINF:{:.3},\n", seg.duration_secs.max(0.5)));
                m3u8.push_str(&format!("http://{host}/live/{}/seg/{}.ts\n", sess.id, seg.seq));
            }
            let len = m3u8.len().to_string();
            return Response::builder()
                .status(StatusCode::OK)
                .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                .header("Content-Length", len)
                .header("Cache-Control", "no-store")
                .header("Access-Control-Allow-Origin", "*")
                .body(Body::from(m3u8))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
        }
        if Instant::now() >= deadline {
            return service_unavailable_retry();
        }
        tokio::time::sleep(Duration::from_millis(60)).await;
    }
}

async fn serve_upstream_hls_playlist(
    st: &Arc<LiveHlsState>,
    sess: &Arc<LiveSession>,
    explicit_url: Option<&str>,
    host: &str,
) -> Response {
    if explicit_url.is_none() {
        let cached_probe = sess.initial_probed_playlist.lock().await.take();
        if let Some((raw_text, final_url)) = cached_probe {
            let rewritten = rewrite_hls_playlist_continuous(sess, &raw_text, &final_url, host).await;
            let len = rewritten.len().to_string();
            return Response::builder()
                .status(StatusCode::OK)
                .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                .header("Content-Length", len)
                .header("Cache-Control", "no-store")
                .header("Access-Control-Allow-Origin", "*")
                .body(Body::from(rewritten))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
        }
        if sess.is_link_expired(SessionMode::UpstreamHls) {
            let _ = refresh_stalker_link(sess, false).await;
        }
    }

    let mut attempt_url = match explicit_url {
        Some(u) => u.to_string(),
        None => sess.current_url.read().await.clone(),
    };
    let mut cfg = sess.config.read().await.clone();

    for attempt in 0..3 {
        if sess.is_stopped() {
            return StatusCode::GONE.into_response();
        }
        match open_upstream_with_redirects(
            &st.stream_client,
            &attempt_url,
            &cfg,
            Duration::from_secs(RESPONSE_HEADER_TIMEOUT_SECS),
        )
        .await
        {
            Ok((resp, final_url)) => {
                let status = resp.status();
                let code = status.as_u16();
                if status.is_success() {
                    let ct = resp
                        .headers()
                        .get(reqwest::header::CONTENT_TYPE)
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    let body_bytes = match tokio::time::timeout(Duration::from_secs(15), resp.bytes()).await {
                        Ok(Ok(b)) => b,
                        _ => {
                            if attempt < 2 {
                                let _ = refresh_stalker_link(sess, attempt >= 1).await;
                                cfg = sess.config.read().await.clone();
                                if explicit_url.is_none() {
                                    attempt_url = sess.current_url.read().await.clone();
                                }
                                continue;
                            }
                            return fallback_cached_playlist_or_503(sess).await;
                        }
                    };
                    let body_str = String::from_utf8_lossy(body_bytes.as_ref());
                    if body_str.contains("#EXTM3U") {
                        if explicit_url.is_none() {
                            *sess.current_url.write().await = final_url.clone();
                        }
                        let rewritten = if explicit_url.is_none() {
                            rewrite_hls_playlist_continuous(sess, &body_str, &final_url, host).await
                        } else {
                            rewrite_hls_playlist_raw(&body_str, &final_url, &sess.id, host, false, None)
                        };
                        let len = rewritten.len().to_string();
                        return Response::builder()
                            .status(StatusCode::OK)
                            .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                            .header("Content-Length", len)
                            .header("Cache-Control", "no-store")
                            .header("Access-Control-Allow-Origin", "*")
                            .body(Body::from(rewritten))
                            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                    }
                    if !ct.contains("mpegurl") && body_bytes.as_ref().starts_with(&[0x47]) {
                        *sess.current_url.write().await = final_url;
                        *sess.mode.write().await = SessionMode::RawTsSegmenter;
                        return Box::pin(serve_raw_ts_playlist(st, sess, host)).await;
                    }
                }

                if code == 401 || code == 403 || code == 404 || code == 410 || code == 458 || code >= 500 {
                    let force_reauth = code == 401 || code == 403 || code == 458 || attempt >= 1;
                    let refreshed = refresh_stalker_link(sess, force_reauth).await;
                    if refreshed {
                        cfg = sess.config.read().await.clone();
                        if explicit_url.is_none() {
                            attempt_url = sess.current_url.read().await.clone();
                        }
                    }
                    tokio::time::sleep(Duration::from_millis(120)).await;
                    continue;
                }
            }
            Err(_) => {
                let refreshed = refresh_stalker_link(sess, attempt >= 1).await;
                if refreshed {
                    cfg = sess.config.read().await.clone();
                    if explicit_url.is_none() {
                        attempt_url = sess.current_url.read().await.clone();
                    }
                }
                tokio::time::sleep(Duration::from_millis(120)).await;
            }
        }
    }

    fallback_cached_playlist_or_503(sess).await
}

async fn fallback_cached_playlist_or_503(sess: &Arc<LiveSession>) -> Response {
    let cached = {
        let mut cont = sess.continuity.lock().await;
        if cont.stale_replay_count == 0 && cont.last_valid_playlist.is_some() {
            cont.stale_replay_count = 1;
            cont.last_valid_playlist.clone()
        } else {
            cont.last_valid_playlist = None;
            cont.stale_replay_count = 0;
            None
        }
    };
    if let Some(m3u8) = cached {
        let len = m3u8.len().to_string();
        return Response::builder()
            .status(StatusCode::OK)
            .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
            .header("Content-Length", len)
            .header("Cache-Control", "no-store")
            .header("Access-Control-Allow-Origin", "*")
            .body(Body::from(m3u8))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
    }
    let _ = refresh_stalker_link(sess, true).await;
    service_unavailable_retry()
}

async fn rewrite_hls_playlist_continuous(
    sess: &Arc<LiveSession>,
    content: &str,
    base_url: &str,
    host: &str,
) -> String {
    let is_master = content.contains("#EXT-X-STREAM-INF");
    if is_master {
        return rewrite_hls_playlist_raw(content, base_url, &sess.id, host, false, None);
    }

    let upstream_seq = parse_media_sequence(content);
    let seg_count = count_media_segments(content);

    let (adjusted_seq, inject_disc) = {
        let mut cont = sess.continuity.lock().await;
        let mut effective_seq = upstream_seq.saturating_add(cont.seq_offset);
        if cont.last_emitted_seq > 0 && effective_seq < cont.last_emitted_seq {
            let min_next = cont.last_emitted_seq.saturating_add(1);
            cont.seq_offset = min_next.saturating_sub(upstream_seq);
            effective_seq = upstream_seq.saturating_add(cont.seq_offset);
            cont.inject_discontinuity_once = true;
        }
        let disc = cont.inject_discontinuity_once;
        cont.inject_discontinuity_once = false;
        cont.last_emitted_seq = effective_seq;
        cont.last_seg_count = seg_count.max(1);
        cont.stale_replay_count = 0;
        (effective_seq, disc)
    };

    let rewritten = rewrite_hls_playlist_raw(
        content,
        base_url,
        &sess.id,
        host,
        inject_disc,
        Some(adjusted_seq),
    );

    let mut cont = sess.continuity.lock().await;
    cont.last_valid_playlist = Some(rewritten.clone());
    rewritten
}

fn parse_media_sequence(content: &str) -> usize {
    for line in content.lines() {
        let t = line.trim();
        if let Some(rest) = t.strip_prefix("#EXT-X-MEDIA-SEQUENCE:") {
            if let Ok(v) = rest.trim().parse::<usize>() {
                return v;
            }
        }
    }
    0
}

fn count_media_segments(content: &str) -> usize {
    content
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .count()
}

pub fn rewrite_hls_playlist_raw(
    content: &str,
    base_url: &str,
    session_id: &str,
    host: &str,
    inject_discontinuity: bool,
    override_media_seq: Option<usize>,
) -> String {
    let parsed_base = Url::parse(base_url).ok();
    let prefix = format!("http://{host}/live/{session_id}");
    let mut out = String::with_capacity(content.len() + 256);
    let mut expect_variant_uri = false;
    let mut inserted_discontinuity = !inject_discontinuity;
    let mut saw_media_seq = false;

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }

        if line.starts_with("#EXT-X-ENDLIST") || line.starts_with("#EXT-X-PLAYLIST-TYPE:") {
            continue;
        }

        if line.starts_with("#EXT-X-MEDIA-SEQUENCE:") {
            saw_media_seq = true;
            if let Some(seq) = override_media_seq {
                out.push_str(&format!("#EXT-X-MEDIA-SEQUENCE:{seq}\n"));
            } else {
                out.push_str(line);
                out.push('\n');
            }
            continue;
        }

        if line.starts_with("#EXT-X-STREAM-INF") || line.starts_with("#EXT-X-I-FRAME-STREAM-INF") {
            expect_variant_uri = true;
            if let Some(rewritten_attr) = rewrite_tag_uri_attr(line, &parsed_base, &prefix, true) {
                out.push_str(&rewritten_attr);
                out.push('\n');
                expect_variant_uri = false;
                continue;
            }
            out.push_str(line);
            out.push('\n');
            continue;
        }

        if line.starts_with("#EXT-X-MEDIA:") {
            if let Some(rewritten_attr) = rewrite_tag_uri_attr(line, &parsed_base, &prefix, true) {
                out.push_str(&rewritten_attr);
                out.push('\n');
                continue;
            }
        }

        if line.starts_with("#EXT-X-KEY:") || line.starts_with("#EXT-X-MAP:") {
            if let Some(rewritten_attr) = rewrite_tag_uri_attr(line, &parsed_base, &prefix, false) {
                out.push_str(&rewritten_attr);
                out.push('\n');
                continue;
            }
        }

        if line.starts_with('#') {
            if !inserted_discontinuity && line.starts_with("#EXTINF:") {
                out.push_str("#EXT-X-DISCONTINUITY\n");
                inserted_discontinuity = true;
            }
            out.push_str(line);
            out.push('\n');
            continue;
        }

        if !inserted_discontinuity && !expect_variant_uri {
            out.push_str("#EXT-X-DISCONTINUITY\n");
            inserted_discontinuity = true;
        }

        let abs = resolve_abs_url(&parsed_base, line);
        let enc = URL_SAFE_NO_PAD.encode(abs.as_bytes());
        let is_playlist_uri = expect_variant_uri || abs.to_ascii_lowercase().contains(".m3u8");
        expect_variant_uri = false;

        if is_playlist_uri {
            out.push_str(&format!("{prefix}/sub.m3u8?u={enc}\n"));
        } else {
            out.push_str(&format!("{prefix}/res?u={enc}\n"));
        }
    }

    if !saw_media_seq {
        if let Some(seq) = override_media_seq {
            if let Some(pos) = out.find('\n') {
                let insert_at = pos + 1;
                out.insert_str(insert_at, &format!("#EXT-X-MEDIA-SEQUENCE:{seq}\n"));
            }
        }
    }
    out
}

fn rewrite_tag_uri_attr(
    line: &str,
    parsed_base: &Option<Url>,
    prefix: &str,
    as_playlist: bool,
) -> Option<String> {
    let start = line.find("URI=\"")?;
    let rest = &line[start + 5..];
    let end = rest.find('"')?;
    let raw_uri = &rest[..end];
    if raw_uri.trim().is_empty() {
        return None;
    }
    let abs = resolve_abs_url(parsed_base, raw_uri);
    let enc = URL_SAFE_NO_PAD.encode(abs.as_bytes());
    let endpoint = if as_playlist {
        format!("{prefix}/sub.m3u8?u={enc}")
    } else {
        format!("{prefix}/res?u={enc}")
    };
    Some(format!(
        "{}URI=\"{}\"{}",
        &line[..start],
        endpoint,
        &rest[end + 1..]
    ))
}

fn resolve_abs_url(parsed_base: &Option<Url>, raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        return trimmed.to_string();
    }
    if let Some(ref base) = parsed_base {
        if let Ok(joined) = base.join(trimmed) {
            return joined.to_string();
        }
    }
    trimmed.to_string()
}

async fn open_upstream_with_redirects(
    shared_client: &reqwest::Client,
    url: &str,
    cfg: &LiveStreamConfig,
    header_timeout: Duration,
) -> Result<(reqwest::Response, String), String> {
    let portal_host = Url::parse(if !cfg.endpoint_url.is_empty() {
        &cfg.endpoint_url
    } else {
        &cfg.portal_url
    })
    .ok()
    .and_then(|u| u.host_str().map(|s| s.to_ascii_lowercase()));

    let initial_host = Url::parse(url)
        .ok()
        .and_then(|u| u.host_str().map(|s| s.to_ascii_lowercase()));

    let mut current_url = url.to_string();
    for _hop in 0..=15 {
        let parsed_cur = Url::parse(&current_url).ok();
        let cur_host = parsed_cur
            .as_ref()
            .and_then(|u| u.host_str().map(|s| s.to_ascii_lowercase()));
        let is_portal_or_origin = match (&cur_host, &initial_host, &portal_host) {
            (Some(ch), Some(ih), _) if same_host_or_root(ch, ih) => true,
            (Some(ch), _, Some(ph)) if same_host_or_root(ch, ph) => true,
            _ => false,
        };

        let mut req = shared_client
            .get(&current_url)
            .header("Accept-Encoding", "identity");
        if is_portal_or_origin {
            let mut has_referer = false;
            let mut has_origin = false;
            let mut has_user_agent = false;
            let mut has_x_user_agent = false;
            if !cfg.headers.is_empty() {
                for (k, v) in &cfg.headers {
                    let kl = k.to_ascii_lowercase();
                    if kl == "host"
                        || kl == "connection"
                        || kl == "content-length"
                        || kl == "accept-encoding"
                    {
                        continue;
                    }
                    if kl == "referer" {
                        has_referer = true;
                    } else if kl == "origin" {
                        has_origin = true;
                    } else if kl == "user-agent" {
                        has_user_agent = true;
                    } else if kl == "x-user-agent" {
                        has_x_user_agent = true;
                    }
                    req = req.header(k.as_str(), v.as_str());
                }
            } else {
                has_user_agent = true;
                has_x_user_agent = true;
                req = crate::mag::apply_mag_headers(
                    req,
                    &cfg.token,
                    &cfg.serial_number,
                    &cfg.mac,
                    &cfg.timezone,
                    &cfg.stb_model,
                );
            }
            if !has_user_agent && !cfg.user_agent.trim().is_empty() {
                req = req.header("User-Agent", cfg.user_agent.trim());
            }
            if !has_x_user_agent && !cfg.x_user_agent.trim().is_empty() {
                req = req.header("X-User-Agent", cfg.x_user_agent.trim());
            }
            if let (Some(ref cp), Some(ref ch)) = (&parsed_cur, &cur_host) {
                let port_suffix = cp.port().map(|p| format!(":{p}")).unwrap_or_default();
                let origin = format!("{}://{ch}{port_suffix}", cp.scheme());
                if !has_referer {
                    req = req.header("Referer", format!("{origin}/"));
                }
                if !has_origin {
                    req = req.header("Origin", origin);
                }
            }
        } else {
            let ua = if !cfg.user_agent.trim().is_empty() {
                cfg.user_agent.trim()
            } else {
                "Lavf/58.76.100"
            };
            req = req
                .header("User-Agent", ua)
                .header("Accept", "*/*");
        }

        // Timeout applies ONLY to response headers (ResponseHeaderTimeout), NEVER body streaming lifetime
        let resp = tokio::time::timeout(header_timeout, req.send())
            .await
            .map_err(|_| "Response header timeout".to_string())?
            .map_err(|e| format!("Request error: {e}"))?;

        let status = resp.status();
        if status.is_redirection() {
            if let Some(loc) = resp.headers().get(reqwest::header::LOCATION) {
                if let Ok(dest) = loc.to_str() {
                    if let Ok(base) = Url::parse(&current_url) {
                        if let Ok(next) = base.join(dest) {
                            current_url = next.to_string();
                            continue;
                        }
                    }
                }
            }
        }
        return Ok((resp, current_url));
    }

    Err("Too many redirects".to_string())
}

fn same_host_or_root(a: &str, b: &str) -> bool {
    if a.eq_ignore_ascii_case(b) {
        return true;
    }
    let pa: Vec<&str> = a.split('.').collect();
    let pb: Vec<&str> = b.split('.').collect();
    if pa.len() >= 2 && pb.len() >= 2 {
        pa[pa.len() - 2..].join(".") == pb[pb.len() - 2..].join(".")
    } else {
        false
    }
}

fn is_probably_hls_url(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    let no_frag = lower.split('#').next().unwrap_or(&lower);
    let path = no_frag.split('?').next().unwrap_or(no_frag);
    if path.ends_with(".m3u8") || path.ends_with(".m3u") {
        return true;
    }
    if let Some(query) = no_frag.split_once('?').map(|(_, q)| q) {
        for pair in query.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                if matches!(k, "extension" | "output" | "format" | "type" | "container" | "ext" | "fmt")
                    && matches!(v, "m3u8" | "m3u" | "hls" | "mpegurl")
                {
                    return true;
                }
            }
        }
    }
    false
}

async fn refresh_stalker_link(sess: &Arc<LiveSession>, force_reauth: bool) -> bool {
    let _guard = sess.refresh_lock.lock().await;
    let cfg = sess.config.read().await.clone();
    let endpoint = if !cfg.endpoint_url.trim().is_empty() {
        cfg.endpoint_url.trim().to_string()
    } else if !cfg.portal_url.trim().is_empty() {
        format!("{}/portal.php", cfg.portal_url.trim_end_matches('/'))
    } else {
        return false;
    };
    if cfg.cmd.trim().is_empty() && cfg.resolved_url.trim().is_empty() && cfg.stream_id.trim().is_empty() {
        return false;
    }

    let model = if cfg.stb_model.trim().is_empty() {
        "MAG254".to_string()
    } else {
        cfg.stb_model.trim().to_string()
    };
    let tz = if cfg.timezone.trim().is_empty() {
        "UTC".to_string()
    } else {
        cfg.timezone.trim().to_string()
    };

    let mut client = stalker::PortalClient::new(
        endpoint,
        cfg.mac.clone(),
        String::new(),
        String::new(),
        cfg.serial_number.clone(),
        cfg.device_id.clone(),
        cfg.device_id2.clone(),
        cfg.signature.clone(),
        model,
        tz,
        true,
    );
    client.token = cfg.token.clone();

    if force_reauth || client.token.is_empty() {
        let _ = client.authenticate().await;
    }

    let current_url = sess.current_url.read().await.clone();
    let current_mode = *sess.mode.read().await;
    let prefer_m3u8 = cfg.prefer_hls
        || current_mode == SessionMode::UpstreamHls
        || is_probably_hls_url(&current_url);

    let mut candidates: Vec<String> = Vec::with_capacity(3);
    if !cfg.stream_id.trim().is_empty() {
        let cmd_l = cfg.cmd.to_ascii_lowercase();
        if cmd_l.contains("/play/live.php") && !cmd_l.contains("play_token=") {
            candidates.push(format!("ffrt http://localhost/ch/{}", cfg.stream_id.trim()));
        }
    }
    if !cfg.cmd.trim().is_empty() {
        candidates.push(cfg.cmd.trim().to_string());
    }
    if !cfg.stream_id.trim().is_empty() {
        let ch_cmd = format!("ffrt http://localhost/ch/{}", cfg.stream_id.trim());
        if !candidates.contains(&ch_cmd) {
            candidates.push(ch_cmd);
        }
    }
    if candidates.is_empty() && !cfg.resolved_url.trim().is_empty() {
        candidates.push(format!("ffrt {}", cfg.resolved_url.trim()));
    }

    let mut fresh_link: Option<String> = None;
    for cand in &candidates {
        if let Ok(link) = client
            .create_link_with_options(cand, &cfg.stream_id, "undefined")
            .await
        {
            fresh_link = Some(link);
            break;
        }
    }
    if fresh_link.is_none() {
        if !force_reauth {
            let _ = client.authenticate().await;
            for cand in &candidates {
                if let Ok(link) = client
                    .create_link_with_options(cand, &cfg.stream_id, "undefined")
                    .await
                {
                    fresh_link = Some(link);
                    break;
                }
            }
        }
        if fresh_link.is_none() {
            if let Some(primary) = candidates.first() {
                fresh_link = client
                    .create_link_with_options(primary, "", "0")
                    .await
                    .ok();
            }
        }
    }

    if let Some(raw_link) = fresh_link {
        let repaired = stalker::repair_play_endpoint_url(
            &raw_link,
            &cfg.mac,
            &cfg.stream_id,
            prefer_m3u8,
        );
        if repaired.starts_with("http://") || repaired.starts_with("https://") {
            {
                let mut wcfg = sess.config.write().await;
                wcfg.resolved_url = repaired.clone();
                if !client.token.is_empty() {
                    if !wcfg.headers.is_empty() {
                        wcfg.headers
                            .retain(|k, _| !k.eq_ignore_ascii_case("authorization"));
                        wcfg.headers
                            .insert("Authorization".to_string(), format!("Bearer {}", client.token));
                    }
                    wcfg.token = client.token;
                }
            }
            *sess.current_url.write().await = repaired;
            sess.mark_link_resolved();
            tracing::info!("[LiveHLS] Refreshed Stalker link for session {}", sess.id);
            return true;
        }
    }
    false
}

fn host_from_headers(headers: &HeaderMap, fallback_port: u16) -> String {
    if let Some(h) = headers.get("Host").and_then(|v| v.to_str().ok()) {
        let trimmed = h.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    format!("127.0.0.1:{fallback_port}")
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum PesNalStatus {
    None,
    PendingAudSei,
    Keyframe,
    NonKeyframe,
}

/// 188-byte MPEG-TS packet sync + video-PID-scoped PES/NAL PAT/PMT/IDR-aligned HLS segmenter
struct TsSegmentAssembler {
    carry: Vec<u8>,
    current_buf: Vec<u8>,
    seg_started_at: Instant,
    wait_key_started_at: Instant,
    seg_start_pts_90k: Option<u64>,
    last_video_pts_90k: Option<u64>,
    next_discontinuity: bool,
    has_started_keyframe: bool,
    last_pat: Option<[u8; 188]>,
    last_pmt: Option<[u8; 188]>,
    pmt_pid: Option<u16>,
    video_pid: Option<u16>,
    video_stream_type: u8,
    has_pat_in_current: bool,
    has_pmt_in_current: bool,
    // Video-PES cross-packet staging (audio PUSI/RAI never interrupts)
    staging_mode: u8,
    staged_packets: Vec<[u8; 188]>,
    staged_video_packets: usize,
    staged_first_pts_90k: Option<u64>,
    active_pes_pid: Option<u16>,
    in_video_pes: bool,
    nal_zero_count: u8,
    saw_start_code_prefix: bool,
}

impl TsSegmentAssembler {
    fn new() -> Self {
        let now = Instant::now();
        Self {
            carry: Vec::with_capacity(8192),
            current_buf: Vec::with_capacity(512 * 1024),
            seg_started_at: now,
            wait_key_started_at: now,
            seg_start_pts_90k: None,
            last_video_pts_90k: None,
            next_discontinuity: false,
            has_started_keyframe: false,
            last_pat: None,
            last_pmt: None,
            pmt_pid: None,
            video_pid: None,
            video_stream_type: 0,
            has_pat_in_current: false,
            has_pmt_in_current: false,
            staging_mode: 0,
            staged_packets: Vec::with_capacity(32),
            staged_video_packets: 0,
            staged_first_pts_90k: None,
            active_pes_pid: None,
            in_video_pes: false,
            nal_zero_count: 0,
            saw_start_code_prefix: false,
        }
    }

    fn clear_staging(&mut self) {
        self.staging_mode = 0;
        self.staged_packets.clear();
        self.staged_video_packets = 0;
        self.staged_first_pts_90k = None;
    }

    fn mark_discontinuity(&mut self) {
        self.next_discontinuity = true;
        self.has_started_keyframe = false;
        self.wait_key_started_at = Instant::now();
        self.seg_start_pts_90k = None;
        self.last_video_pts_90k = None;
        self.carry.clear();
        self.current_buf.clear();
        self.has_pat_in_current = false;
        self.has_pmt_in_current = false;
        self.clear_staging();
        self.active_pes_pid = None;
        self.in_video_pes = false;
        self.nal_zero_count = 0;
        self.saw_start_code_prefix = false;
    }

    fn push_bytes(&mut self, data: &[u8]) -> Vec<TsSegment> {
        let mut out = Vec::new();
        self.carry.extend_from_slice(data);

        while self.carry.len() >= 188 {
            if self.carry[0] != 0x47 {
                if let Some(sync_pos) = find_ts_sync(&self.carry) {
                    self.carry.drain(..sync_pos);
                } else {
                    self.carry.clear();
                    break;
                }
                if self.carry.len() < 188 {
                    break;
                }
            }
            if self.carry.len() >= 189 && self.carry[188] != 0x47 {
                self.carry.drain(..1);
                continue;
            }

            let mut pkt = [0u8; 188];
            pkt.copy_from_slice(&self.carry[..188]);
            self.carry.drain(..188);

            self.process_packet(&pkt, &mut out);
        }

        out
    }

    fn process_packet(&mut self, pkt: &[u8; 188], out: &mut Vec<TsSegment>) {
        let pusi = (pkt[1] & 0x40) != 0;
        let pid = (((pkt[1] & 0x1F) as u16) << 8) | (pkt[2] as u16);
        let afc = (pkt[3] >> 4) & 0x03;
        let has_payload = afc == 1 || afc == 3;

        let mut is_rai = false;
        let mut payload_offset = 4usize;
        if afc == 2 || afc == 3 {
            let af_len = pkt[4] as usize;
            if af_len > 0 && (pkt[5] & 0x40) != 0 {
                is_rai = true;
            }
            payload_offset = 5usize.saturating_add(af_len).min(188);
        }

        if pid == 0x0000 {
            self.last_pat = Some(*pkt);
            if let Some(discovered_pmt) = parse_pat_pmt_pid(pkt, pusi, payload_offset) {
                self.pmt_pid = Some(discovered_pmt);
            }
        } else if Some(pid) == self.pmt_pid {
            self.last_pmt = Some(*pkt);
            if let Some((v_pid, v_type)) = parse_pmt_video_stream(pkt, pusi, payload_offset) {
                self.video_pid = Some(v_pid);
                self.video_stream_type = v_type;
            }
        }

        let is_known_video_pid = self.video_pid == Some(pid);
        let is_video_pid_eligible = self.video_pid.is_none() || is_known_video_pid;
        let is_video_pes_start =
            has_payload && pusi && is_video_pes_header(pkt, payload_offset, self.video_pid, is_known_video_pid);
        let packet_pts_90k = if is_video_pes_start {
            extract_pes_pts_90k(pkt, payload_offset)
        } else {
            None
        };
        if let Some(pts) = packet_pts_90k {
            self.last_video_pts_90k = Some(pts);
        }

        let mut nal_status = PesNalStatus::None;
        if is_video_pes_start {
            self.in_video_pes = true;
            self.active_pes_pid = Some(pid);
            self.nal_zero_count = 0;
            self.saw_start_code_prefix = false;
            let pes_hdr_len = if payload_offset + 8 < 188 {
                pkt[payload_offset + 8] as usize
            } else {
                0
            };
            let es_start = payload_offset + 9 + pes_hdr_len;
            nal_status = if es_start < 188 {
                self.scan_es_bytes_for_nal(pkt, es_start)
            } else {
                PesNalStatus::PendingAudSei
            };
            if is_rai {
                nal_status = PesNalStatus::Keyframe;
            }
        } else if has_payload && is_known_video_pid && pusi {
            self.in_video_pes = false;
            self.active_pes_pid = None;
            self.nal_zero_count = 0;
            self.saw_start_code_prefix = false;
        } else if has_payload && self.in_video_pes && !pusi && self.active_pes_pid == Some(pid) && self.staging_mode != 0 {
            nal_status = self.scan_es_bytes_for_nal(pkt, payload_offset);
            if is_rai {
                nal_status = PesNalStatus::Keyframe;
            }
        }

        if !self.has_started_keyframe {
            if pid == 0x0000 || Some(pid) == self.pmt_pid {
                return;
            }
            if is_rai && is_video_pid_eligible {
                let mut combined = Vec::new();
                if self.staging_mode == 1 && !self.staged_packets.is_empty() {
                    combined.append(&mut self.staged_packets);
                }
                combined.push(*pkt);
                let start_pts = self.staged_first_pts_90k.or(packet_pts_90k);
                self.clear_staging();
                self.unlock_on_keyframe(&combined, start_pts);
                return;
            }
            if is_video_pes_start {
                self.clear_staging();
                match nal_status {
                    PesNalStatus::Keyframe => {
                        self.unlock_on_keyframe(&[*pkt], packet_pts_90k);
                        return;
                    }
                    PesNalStatus::PendingAudSei => {
                        self.staging_mode = 1;
                        self.staged_first_pts_90k = packet_pts_90k;
                        self.staged_packets.push(*pkt);
                        self.staged_video_packets = 1;
                        return;
                    }
                    _ => {
                        if self.wait_key_started_at.elapsed().as_millis() >= STARTUP_KEYFRAME_TIMEOUT_MS
                            && is_video_pid_eligible
                        {
                            self.unlock_on_keyframe(&[*pkt], packet_pts_90k);
                        }
                        return;
                    }
                }
            }
            if self.staging_mode == 1 {
                self.staged_packets.push(*pkt);
                if self.active_pes_pid == Some(pid) {
                    self.staged_video_packets += 1;
                }
                if nal_status == PesNalStatus::Keyframe {
                    let start_pts = self.staged_first_pts_90k;
                    let pkts = std::mem::take(&mut self.staged_packets);
                    self.clear_staging();
                    self.unlock_on_keyframe(&pkts, start_pts);
                    return;
                } else if nal_status == PesNalStatus::NonKeyframe
                    || self.staged_video_packets >= MAX_STAGED_VIDEO_PACKETS
                    || self.staged_packets.len() >= MAX_TOTAL_STAGED_PACKETS
                {
                    self.clear_staging();
                }
            }
            return;
        }

        let media_elapsed_ms = self.compute_current_media_elapsed_ms(packet_pts_90k);
        let pat_pmt_ready =
            (self.last_pat.is_some() && self.last_pmt.is_some()) || media_elapsed_ms >= 2_000;

        if self.staging_mode == 2 {
            if is_video_pes_start || (is_video_pid_eligible && pusi && is_rai && pid != 0 && Some(pid) != self.pmt_pid) {
                let first_pts = self.staged_first_pts_90k;
                self.flush_staged_into_current(first_pts);
            } else {
                self.staged_packets.push(*pkt);
                if self.active_pes_pid == Some(pid) {
                    self.staged_video_packets += 1;
                }
                if nal_status == PesNalStatus::Keyframe {
                    let cut_pts = self.staged_first_pts_90k.or(packet_pts_90k);
                    let pkts = std::mem::take(&mut self.staged_packets);
                    self.clear_staging();
                    if let Some(seg) = self.finalize_segment(cut_pts) {
                        out.push(seg);
                    }
                    self.begin_segment_with_packets(&pkts, cut_pts);
                    return;
                } else if nal_status == PesNalStatus::NonKeyframe
                    || self.staged_video_packets >= MAX_STAGED_VIDEO_PACKETS
                    || self.staged_packets.len() >= MAX_TOTAL_STAGED_PACKETS
                {
                    let first_pts = self.staged_first_pts_90k;
                    self.flush_staged_into_current(first_pts);
                    return;
                } else {
                    return;
                }
            }
        }

        let cur_len = self.current_buf.len();
        let can_try_cut = pat_pmt_ready && cur_len >= 188 * 20;
        let is_clean_key_boundary =
            (is_rai && is_video_pid_eligible) || (is_video_pes_start && nal_status == PesNalStatus::Keyframe);
        let is_cut_candidate = is_video_pes_start && nal_status == PesNalStatus::PendingAudSei;

        if can_try_cut && is_cut_candidate && media_elapsed_ms >= MIN_KEYFRAME_PTS_MS {
            self.staging_mode = 2;
            self.staged_first_pts_90k = packet_pts_90k;
            self.staged_packets.clear();
            self.staged_packets.push(*pkt);
            self.staged_video_packets = 1;
            return;
        }

        let should_cut = if cur_len >= HARD_OOM_SEGMENT_BYTES {
            true
        } else if can_try_cut && cur_len >= MAX_SEGMENT_BYTES && is_video_pid_eligible && pusi {
            true
        } else if can_try_cut && media_elapsed_ms >= MIN_KEYFRAME_PTS_MS && is_clean_key_boundary {
            true
        } else {
            can_try_cut && self.seg_started_at.elapsed().as_millis() >= EMERGENCY_CUT_MS && is_video_pid_eligible && pusi
        };

        if should_cut {
            if let Some(seg) = self.finalize_segment(packet_pts_90k) {
                out.push(seg);
            }
        }

        self.append_packet_to_current(pkt, pid, packet_pts_90k);
    }

    fn unlock_on_keyframe(&mut self, pkts: &[[u8; 188]], start_pts: Option<u64>) {
        self.has_started_keyframe = true;
        self.seg_started_at = Instant::now();
        self.seg_start_pts_90k = start_pts;
        if let Some(pts) = start_pts {
            self.last_video_pts_90k = Some(pts);
        }
        for p in pkts {
            let p_pid = (((p[1] & 0x1F) as u16) << 8) | (p[2] as u16);
            self.append_packet_to_current(p, p_pid, start_pts);
        }
    }

    fn begin_segment_with_packets(&mut self, pkts: &[[u8; 188]], start_pts: Option<u64>) {
        self.seg_started_at = Instant::now();
        self.seg_start_pts_90k = start_pts;
        if let Some(pts) = start_pts {
            self.last_video_pts_90k = Some(pts);
        }
        for p in pkts {
            let p_pid = (((p[1] & 0x1F) as u16) << 8) | (p[2] as u16);
            self.append_packet_to_current(p, p_pid, start_pts);
        }
    }

    fn flush_staged_into_current(&mut self, first_pts: Option<u64>) {
        let pkts = std::mem::take(&mut self.staged_packets);
        self.clear_staging();
        for p in &pkts {
            let p_pid = (((p[1] & 0x1F) as u16) << 8) | (p[2] as u16);
            self.append_packet_to_current(p, p_pid, first_pts);
        }
    }

    fn append_packet_to_current(&mut self, pkt: &[u8; 188], pid: u16, packet_pts: Option<u64>) {
        if self.current_buf.is_empty() {
            self.seg_started_at = Instant::now();
            self.seg_start_pts_90k = packet_pts;
            self.has_pat_in_current = false;
            self.has_pmt_in_current = false;
            if pid != 0x0000 {
                if let Some(ref pat) = self.last_pat {
                    self.current_buf.extend_from_slice(pat);
                    self.has_pat_in_current = true;
                }
                if let Some(ref pmt) = self.last_pmt {
                    self.current_buf.extend_from_slice(pmt);
                    self.has_pmt_in_current = true;
                }
            }
        } else if self.seg_start_pts_90k.is_none() && packet_pts.is_some() {
            self.seg_start_pts_90k = packet_pts;
        }
        if pid == 0x0000 {
            self.has_pat_in_current = true;
        } else if Some(pid) == self.pmt_pid {
            self.has_pmt_in_current = true;
        }
        self.current_buf.extend_from_slice(pkt);
    }

    fn compute_current_media_elapsed_ms(&self, current_pts: Option<u64>) -> i64 {
        let ref_pts = current_pts.or(self.last_video_pts_90k);
        if let Some(ms) = pts_delta_ms(self.seg_start_pts_90k, ref_pts) {
            return ms;
        }
        self.seg_started_at.elapsed().as_millis() as i64
    }

    fn flush_if_ready(&mut self) -> Option<TsSegment> {
        if self.staging_mode == 2 && !self.staged_packets.is_empty() {
            let first_pts = self.staged_first_pts_90k;
            self.flush_staged_into_current(first_pts);
        } else {
            self.clear_staging();
        }
        if self.current_buf.len() >= 188 * 10 {
            self.finalize_segment(self.last_video_pts_90k)
        } else {
            self.current_buf.clear();
            None
        }
    }

    fn finalize_segment(&mut self, end_pts: Option<u64>) -> Option<TsSegment> {
        if self.current_buf.is_empty() {
            return None;
        }
        let pts_dur_ms = pts_delta_ms(self.seg_start_pts_90k, end_pts.or(self.last_video_pts_90k));
        let dur_ms = match pts_dur_ms {
            Some(ms) if (500..=10_000).contains(&ms) => ms as f32,
            _ => self.seg_started_at.elapsed().as_millis().max(500) as f32,
        };
        let dur = (dur_ms / 1000.0).clamp(0.5, 10.0);
        let disc = self.next_discontinuity;
        self.next_discontinuity = false;

        let mut data = Vec::with_capacity(self.current_buf.len() + 376);
        if !self.has_pat_in_current {
            if let Some(ref pat) = self.last_pat {
                data.extend_from_slice(pat);
            }
        }
        if !self.has_pmt_in_current {
            if let Some(ref pmt) = self.last_pmt {
                data.extend_from_slice(pmt);
            }
        }
        data.extend_from_slice(&self.current_buf);
        self.current_buf.clear();
        self.has_pat_in_current = false;
        self.has_pmt_in_current = false;
        self.seg_started_at = Instant::now();
        self.seg_start_pts_90k = None;

        Some(TsSegment {
            seq: 0,
            duration_secs: dur,
            discontinuity: disc,
            data,
        })
    }

    fn scan_es_bytes_for_nal(&mut self, pkt: &[u8; 188], start: usize) -> PesNalStatus {
        let mut result = PesNalStatus::PendingAudSei;
        let mut i = start;
        while i < 188 {
            let b = pkt[i];
            if self.saw_start_code_prefix {
                self.saw_start_code_prefix = false;
                self.nal_zero_count = 0;
                let classified = classify_nal_unit(b, self.video_stream_type);
                if classified == PesNalStatus::Keyframe {
                    return PesNalStatus::Keyframe;
                }
                if classified == PesNalStatus::NonKeyframe {
                    return PesNalStatus::NonKeyframe;
                }
                result = PesNalStatus::PendingAudSei;
                i += 1;
                continue;
            }
            match b {
                0 => self.nal_zero_count = (self.nal_zero_count + 1).min(3),
                1 => {
                    if self.nal_zero_count >= 2 {
                        self.saw_start_code_prefix = true;
                    }
                    self.nal_zero_count = 0;
                }
                _ => self.nal_zero_count = 0,
            }
            i += 1;
        }
        result
    }
}

fn classify_nal_unit(nal_hdr: u8, stream_type: u8) -> PesNalStatus {
    match stream_type {
        0x1B => {
            let avc = nal_hdr & 0x1F;
            if avc == 5 || avc == 7 || avc == 8 {
                PesNalStatus::Keyframe
            } else if (1..=4).contains(&avc) {
                PesNalStatus::NonKeyframe
            } else {
                PesNalStatus::PendingAudSei
            }
        }
        0x24 => {
            let hevc = (nal_hdr >> 1) & 0x3F;
            if (16..=21).contains(&hevc) || matches!(hevc, 32..=34) {
                PesNalStatus::Keyframe
            } else if hevc <= 15 {
                PesNalStatus::NonKeyframe
            } else {
                PesNalStatus::PendingAudSei
            }
        }
        0x01 | 0x02 => {
            if nal_hdr == 0xB3 || nal_hdr == 0xB8 {
                PesNalStatus::Keyframe
            } else {
                PesNalStatus::PendingAudSei
            }
        }
        _ => {
            let avc = nal_hdr & 0x1F;
            let hevc = (nal_hdr >> 1) & 0x3F;
            if avc == 5 || avc == 7 || (16..=21).contains(&hevc) || hevc == 32 || hevc == 33 {
                PesNalStatus::Keyframe
            } else {
                PesNalStatus::PendingAudSei
            }
        }
    }
}

fn pts_delta_ms(start_pts: Option<u64>, end_pts: Option<u64>) -> Option<i64> {
    let s = start_pts?;
    let e = end_pts?;
    let mod_val = 1u64 << 33;
    let diff = (e + mod_val - s) % mod_val;
    if diff > 90_000 * 30 {
        None
    } else {
        Some((diff / 90) as i64)
    }
}

fn find_ts_sync(buf: &[u8]) -> Option<usize> {
    for i in 0..buf.len() {
        if buf[i] == 0x47 && (i + 188 >= buf.len() || buf[i + 188] == 0x47) {
            return Some(i);
        }
    }
    None
}

fn parse_pat_pmt_pid(pkt: &[u8; 188], pusi: bool, payload_offset: usize) -> Option<u16> {
    if !pusi || payload_offset >= 188 {
        return None;
    }
    let pointer = pkt[payload_offset] as usize;
    let table_start = payload_offset + 1 + pointer;
    if table_start + 12 >= 188 || pkt[table_start] != 0x00 {
        return None;
    }
    let sec_len = (((pkt[table_start + 1] & 0x0F) as usize) << 8) | (pkt[table_start + 2] as usize);
    let sec_end = (table_start + 3 + sec_len).saturating_sub(4).min(188);
    let mut pos = table_start + 8;
    while pos + 4 <= sec_end {
        let prog_num = ((pkt[pos] as u16) << 8) | (pkt[pos + 1] as u16);
        let pid = (((pkt[pos + 2] & 0x1F) as u16) << 8) | (pkt[pos + 3] as u16);
        if prog_num != 0 && pid >= 0x0010 {
            return Some(pid);
        }
        pos += 4;
    }
    None
}

fn parse_pmt_video_stream(pkt: &[u8; 188], pusi: bool, payload_offset: usize) -> Option<(u16, u8)> {
    if !pusi || payload_offset >= 188 {
        return None;
    }
    let pointer = pkt[payload_offset] as usize;
    let table_start = payload_offset + 1 + pointer;
    if table_start + 12 >= 188 || pkt[table_start] != 0x02 {
        return None;
    }
    let sec_len = (((pkt[table_start + 1] & 0x0F) as usize) << 8) | (pkt[table_start + 2] as usize);
    let sec_end = (table_start + 3 + sec_len).saturating_sub(4).min(188);
    let prog_info_len = (((pkt[table_start + 10] & 0x0F) as usize) << 8) | (pkt[table_start + 11] as usize);
    let mut pos = table_start + 12 + prog_info_len;
    while pos + 5 <= sec_end {
        let stream_type = pkt[pos];
        let elem_pid = (((pkt[pos + 1] & 0x1F) as u16) << 8) | (pkt[pos + 2] as u16);
        let es_info_len = (((pkt[pos + 3] & 0x0F) as usize) << 8) | (pkt[pos + 4] as usize);
        if matches!(stream_type, 0x1B | 0x24 | 0x02 | 0x01) {
            return Some((elem_pid, stream_type));
        }
        pos += 5 + es_info_len;
    }
    None
}

fn is_video_pes_header(
    pkt: &[u8; 188],
    payload_offset: usize,
    known_video_pid: Option<u16>,
    is_known_video_pid: bool,
) -> bool {
    if payload_offset + 9 >= 188 {
        return false;
    }
    if pkt[payload_offset] != 0x00 || pkt[payload_offset + 1] != 0x00 || pkt[payload_offset + 2] != 0x01 {
        return false;
    }
    let stream_id = pkt[payload_offset + 3];
    if !(0xE0..=0xEF).contains(&stream_id) {
        return false;
    }
    if known_video_pid.is_some() && !is_known_video_pid {
        return false;
    }
    true
}

fn extract_pes_pts_90k(pkt: &[u8; 188], payload_offset: usize) -> Option<u64> {
    if payload_offset + 14 > 188 {
        return None;
    }
    let flags = pkt[payload_offset + 7] & 0xC0;
    if (flags & 0x80) == 0 {
        return None;
    }
    let b9 = (pkt[payload_offset + 9] as u64) & 0x0E;
    let b10 = (pkt[payload_offset + 10] as u64) & 0xFF;
    let b11 = (pkt[payload_offset + 11] as u64) & 0xFE;
    let b12 = (pkt[payload_offset + 12] as u64) & 0xFF;
    let b13 = ((pkt[payload_offset + 13] as u64) & 0xFE) >> 1;
    Some((b9 << 29) | (b10 << 22) | (b11 << 14) | (b12 << 7) | b13)
}
