use axum::{
    extract::{Path, Query, State},
    http::StatusCode,
    routing::{get, post},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use tokio::sync::RwLock;

use crate::hls;
use crate::proxy;
use crate::stalker;
use crate::{AppState, ProfileConfig, ProfileRunner, ProfileStatus};

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct SyncFilterState {
    pub disabled_genres: HashMap<String, bool>,
    pub disabled_channels: HashMap<String, bool>,
    pub enabled_channels: HashMap<String, bool>,
    pub rename_prefix: String,
    pub rename_suffix: String,
    pub genre_renames: HashMap<String, String>,
    pub version: u64,
}

pub(crate) fn save_profiles(profiles: &[ProfileConfig], data_dir: &std::path::Path) {
    if let Ok(data) = serde_json::to_string_pretty(profiles) {
        let _ = std::fs::create_dir_all(data_dir);
        let path = data_dir.join("profiles.json");
        let tmp = data_dir.join("profiles.json.tmp");
        if std::fs::write(&tmp, &data).is_ok() {
            let _ = std::fs::rename(&tmp, &path);
        }
    }
}

pub(crate) fn save_filters(filters: &crate::filter::FilterStore, data_dir: &std::path::Path) {
    let all_ids: HashSet<i32> = filters
        .disabled_genres
        .keys()
        .chain(filters.disabled_channels.keys())
        .chain(filters.enabled_channels.keys())
        .chain(filters.rename_prefixes.keys())
        .chain(filters.rename_suffixes.keys())
        .chain(filters.genre_renames.keys())
        .copied()
        .collect();

    let snapshot: HashMap<i32, SyncFilterState> = all_ids
        .iter()
        .map(|pid| {
            (
                *pid,
                SyncFilterState {
                    disabled_genres: filters
                        .disabled_genres
                        .get(pid)
                        .map(|s| s.iter().map(|k| (k.clone(), true)).collect())
                        .unwrap_or_default(),
                    disabled_channels: filters
                        .disabled_channels
                        .get(pid)
                        .map(|s| s.iter().map(|k| (k.clone(), true)).collect())
                        .unwrap_or_default(),
                    enabled_channels: filters
                        .enabled_channels
                        .get(pid)
                        .map(|s| s.iter().map(|k| (k.clone(), true)).collect())
                        .unwrap_or_default(),
                    rename_prefix: filters.rename_prefixes.get(pid).cloned().unwrap_or_default(),
                    rename_suffix: filters.rename_suffixes.get(pid).cloned().unwrap_or_default(),
                    genre_renames: filters.genre_renames.get(pid).cloned().unwrap_or_default(),
                    version: 0,
                },
            )
        })
        .collect();

    if let Ok(data) = serde_json::to_string_pretty(&snapshot) {
        let _ = std::fs::create_dir_all(data_dir);
        let path = data_dir.join("filters.json");
        let tmp = data_dir.join("filters.json.tmp");
        if std::fs::write(&tmp, &data).is_ok() {
            let _ = std::fs::rename(&tmp, &path);
        }
    }
}

pub fn load_profiles(data_dir: &std::path::Path) -> Vec<ProfileConfig> {
    std::fs::read_to_string(data_dir.join("profiles.json"))
        .ok()
        .and_then(|data| serde_json::from_str(&data).ok())
        .unwrap_or_default()
}

pub fn build_router(state: AppState) -> Router {
    Router::new()
        .route("/health", get(health))
        .route("/api/v1/profile", post(create_profile))
        .route("/api/v1/profile/:id", get(get_profile).delete(delete_profile))
        .route("/api/v1/profile/:id/start", post(start_profile))
        .route("/api/v1/profile/:id/stop", post(stop_profile))
        .route("/api/v1/profile/:id/status", get(profile_status))
        .route("/api/v1/profile/:id/channels", get(profile_channels))
        .route("/api/v1/profile/:id/categories", get(profile_categories))
        .route("/api/v1/profiles", get(list_profiles))
        .with_state(state)
}

async fn health() -> Json<serde_json::Value> {
    Json(serde_json::json!({
        "status": "ok",
        "service": "stalkerhek-engine"
    }))
}

async fn list_profiles(State(st): State<AppState>) -> Json<Vec<ProfileConfig>> {
    let profiles = st.profiles.read().await;
    Json(profiles.clone())
}

#[derive(Deserialize)]
struct CreateProfileRequest {
    id: Option<i32>,
    name: String,
    portal_url: String,
    mac: String,
    username: Option<String>,
    password: Option<String>,
    hls_port: Option<u16>,
    proxy_port: Option<u16>,
    timezone: Option<String>,
    model: Option<String>,
    device_id_auth: Option<bool>,
    hls_enabled: Option<bool>,
    proxy_enabled: Option<bool>,
    proxy_rewrite: Option<bool>,
    serial_number: Option<String>,
    device_id: Option<String>,
    device_id2: Option<String>,
    signature: Option<String>,
    watchdog_interval: Option<u32>,
}

async fn create_profile(
    State(st): State<AppState>,
    Json(req): Json<CreateProfileRequest>,
) -> Result<Json<ProfileConfig>, StatusCode> {
    let mut profiles = st.profiles.write().await;
    let new_id = req
        .id
        .unwrap_or_else(|| profiles.iter().map(|p| p.id).max().unwrap_or(0) + 1);
    if let Some(pos) = profiles.iter().position(|p| p.id == new_id) {
        profiles.remove(pos);
    }
    let cfg = ProfileConfig {
        id: new_id,
        name: req.name,
        portal_url: req.portal_url,
        mac: req.mac.to_uppercase(),
        username: req.username.unwrap_or_default(),
        password: req.password.unwrap_or_default(),
        hls_port: req.hls_port.unwrap_or(4600 + (new_id as u16).saturating_sub(1) * 2),
        proxy_port: req.proxy_port.unwrap_or(4601 + (new_id as u16).saturating_sub(1) * 2),
        timezone: req.timezone.unwrap_or_else(|| "UTC".to_string()),
        serial_number: req.serial_number.unwrap_or_else(|| "0000000000000".to_string()),
        device_id: req.device_id.unwrap_or_else(|| "f".repeat(64)),
        device_id2: req.device_id2.unwrap_or_else(|| "f".repeat(64)),
        signature: req.signature.unwrap_or_else(|| "f".repeat(64)),
        model: req.model.unwrap_or_else(|| "MAG254".to_string()),
        device_id_auth: req.device_id_auth.unwrap_or(true),
        watchdog_interval: req.watchdog_interval.unwrap_or(5),
        hls_enabled: req.hls_enabled.unwrap_or(true),
        proxy_enabled: req.proxy_enabled.unwrap_or(true),
        proxy_rewrite: req.proxy_rewrite.unwrap_or(true),
    };
    profiles.push(cfg.clone());
    save_profiles(&profiles, &st.data_dir);
    Ok(Json(cfg))
}

async fn get_profile(
    State(st): State<AppState>,
    Path(id): Path<i32>,
) -> Result<Json<ProfileConfig>, StatusCode> {
    let profiles = st.profiles.read().await;
    profiles
        .iter()
        .find(|p| p.id == id)
        .ok_or(StatusCode::NOT_FOUND)
        .map(|p| Json(p.clone()))
}

async fn delete_profile(State(st): State<AppState>, Path(id): Path<i32>) -> StatusCode {
    let mut profiles = st.profiles.write().await;
    if let Some(pos) = profiles.iter().position(|p| p.id == id) {
        let mut runners = st.runners.write().await;
        if let Some(rpos) = runners.iter().position(|r| r.config.id == id) {
            let runner = runners.swap_remove(rpos);
            if let Some(c) = runner.cancel_hls {
                let _ = c.send(());
            }
            if let Some(c) = runner.cancel_proxy {
                let _ = c.send(());
            }
            if let Some(c) = runner.cancel_watchdog {
                let _ = c.send(());
            }
        }
        profiles.remove(pos);
        save_profiles(&profiles, &st.data_dir);
        StatusCode::OK
    } else {
        StatusCode::NOT_FOUND
    }
}

async fn start_profile(
    State(st): State<AppState>,
    Path(id): Path<i32>,
) -> Result<Json<serde_json::Value>, StatusCode> {
    let res = start_profile_by_id(&st, id).await?;
    Ok(Json(res))
}

pub async fn start_profile_by_id(
    st: &AppState,
    id: i32,
) -> Result<serde_json::Value, StatusCode> {
    let profile = {
        let profiles = st.profiles.read().await;
        profiles.iter().find(|p| p.id == id).cloned()
    }
    .ok_or(StatusCode::NOT_FOUND)?;

    {
        let mut runners = st.runners.write().await;
        if let Some(pos) = runners.iter().position(|r| r.config.id == id) {
            let old = runners.swap_remove(pos);
            if let Some(c) = old.cancel_hls {
                let _ = c.send(());
            }
            if let Some(c) = old.cancel_proxy {
                let _ = c.send(());
            }
            if let Some(c) = old.cancel_watchdog {
                let _ = c.send(());
            }
        }
    }

    let portal_client = Arc::new(RwLock::new(stalker::PortalClient::new(
        profile.portal_url.clone(),
        profile.mac.clone(),
        profile.username.clone(),
        profile.password.clone(),
        profile.serial_number.clone(),
        profile.device_id.clone(),
        profile.device_id2.clone(),
        profile.signature.clone(),
        profile.model.clone(),
        profile.timezone.clone(),
        profile.device_id_auth,
    )));

    {
        let mut client = portal_client.write().await;
        client.authenticate().await.map_err(|_| StatusCode::BAD_GATEWAY)?;
    }
    let channels = {
        let client = portal_client.read().await;
        client.get_channels().await.map_err(|_| StatusCode::BAD_GATEWAY)?
    };
    let channel_count = channels.len();
    let vod_categories = portal_client.read().await.get_vod_categories().await.unwrap_or_default();
    let series_categories = portal_client.read().await.get_series_categories().await.unwrap_or_default();

    let (watchdog_tx, watchdog_rx) = tokio::sync::oneshot::channel::<()>();
    if profile.watchdog_interval > 0 {
        let watchdog_portal = portal_client.clone();
        let interval = profile.watchdog_interval;
        tokio::spawn(async move {
            let mut cancel = watchdog_rx;
            loop {
                tokio::select! {
                    _ = &mut cancel => break,
                    _ = tokio::time::sleep(Duration::from_secs(interval as u64 * 60)) => {
                        let wc = watchdog_portal.read().await.clone_for_watchdog();
                        let _ = wc.watchdog_update().await;
                    }
                }
            }
        });
    }

    let (hls_tx, hls_rx) = tokio::sync::oneshot::channel::<()>();
    let (proxy_tx, proxy_rx) = tokio::sync::oneshot::channel::<()>();

    if profile.hls_enabled {
        let hls_bind = format!("127.0.0.1:{}", profile.hls_port);
        let hls_channels = channels.clone();
        let hls_filter = st.filters.clone();
        let hls_token = portal_client.read().await.token.clone();
        let hls_portal = portal_client.clone();
        let serial = profile.serial_number.clone();
        let mac = profile.mac.clone();
        let tz = profile.timezone.clone();
        let model = profile.model.clone();
        tokio::spawn(async move {
            let app = hls::build_router(hls_channels, hls_filter, hls_portal, id, hls_token, serial, mac, tz, model);
            if let Ok(listener) = tokio::net::TcpListener::bind(&hls_bind).await {
                let _ = axum::serve(listener, app)
                    .with_graceful_shutdown(async {
                        let _ = hls_rx.await;
                    })
                    .await;
            }
        });
    }

    if profile.proxy_enabled {
        let proxy_bind = format!("127.0.0.1:{}", profile.proxy_port);
        let app = proxy::build_router(
            profile.portal_url.clone(),
            channels.clone(),
            st.filters.clone(),
            id,
            profile.proxy_rewrite,
            portal_client.read().await.token.clone(),
            profile.serial_number.clone(),
            profile.mac.clone(),
            profile.timezone.clone(),
            profile.model.clone(),
            profile.device_id.clone(),
            profile.device_id2.clone(),
            format!("127.0.0.1:{}", profile.hls_port),
            vod_categories.clone(),
            series_categories.clone(),
            portal_client.clone(),
        );
        tokio::spawn(async move {
            if let Ok(listener) = tokio::net::TcpListener::bind(&proxy_bind).await {
                let _ = axum::serve(listener, app)
                    .with_graceful_shutdown(async {
                        let _ = proxy_rx.await;
                    })
                    .await;
            }
        });
    }

    let status = Arc::new(RwLock::new(ProfileStatus {
        id: profile.id,
        phase: "success".to_string(),
        message: "Running".to_string(),
        channels_count: channel_count,
        hls_addr: format!("127.0.0.1:{}", profile.hls_port),
        proxy_addr: format!("127.0.0.1:{}", profile.proxy_port),
        running: true,
    }));

    let runner = ProfileRunner {
        config: profile.clone(),
        cancel_hls: Some(hls_tx),
        cancel_proxy: Some(proxy_tx),
        cancel_watchdog: Some(watchdog_tx),
        channels: Arc::new(RwLock::new(Some(channels))),
        vod_channels: Arc::new(RwLock::new(None)),
        series_channels: Arc::new(RwLock::new(None)),
        portal_token: Arc::new(RwLock::new(portal_client.read().await.token.clone())),
        status,
        vod_categories: Arc::new(RwLock::new(vod_categories)),
        series_categories: Arc::new(RwLock::new(series_categories)),
    };
    st.runners.write().await.push(runner);

    Ok(serde_json::json!({
        "ok": true,
        "id": id,
        "channels": channel_count,
        "hls_addr": format!("127.0.0.1:{}", profile.hls_port),
        "proxy_addr": format!("127.0.0.1:{}", profile.proxy_port),
    }))
}

async fn stop_profile(State(st): State<AppState>, Path(id): Path<i32>) -> StatusCode {
    let mut runners = st.runners.write().await;
    if let Some(pos) = runners.iter().position(|r| r.config.id == id) {
        let runner = runners.swap_remove(pos);
        if let Some(c) = runner.cancel_hls {
            let _ = c.send(());
        }
        if let Some(c) = runner.cancel_proxy {
            let _ = c.send(());
        }
        if let Some(c) = runner.cancel_watchdog {
            let _ = c.send(());
        }
        StatusCode::OK
    } else {
        StatusCode::NOT_FOUND
    }
}

async fn profile_status(State(st): State<AppState>, Path(id): Path<i32>) -> Json<ProfileStatus> {
    let runners = st.runners.read().await;
    if let Some(r) = runners.iter().find(|r| r.config.id == id) {
        Json(r.status.read().await.clone())
    } else {
        Json(ProfileStatus::default())
    }
}

#[derive(Deserialize)]
struct TypeQuery {
    r#type: Option<String>,
}

async fn profile_channels(
    State(st): State<AppState>,
    Path(id): Path<i32>,
    Query(q): Query<TypeQuery>,
) -> Json<Vec<stalker::Channel>> {
    let runners = st.runners.read().await;
    if let Some(r) = runners.iter().find(|r| r.config.id == id) {
        let list = match q.r#type.as_deref() {
            Some("vod") => r.vod_channels.read().await.clone(),
            Some("series") => r.series_channels.read().await.clone(),
            _ => r.channels.read().await.clone(),
        };
        Json(list.unwrap_or_default())
    } else {
        Json(Vec::new())
    }
}

async fn profile_categories(
    State(st): State<AppState>,
    Path(id): Path<i32>,
    Query(q): Query<TypeQuery>,
) -> Json<Vec<serde_json::Value>> {
    let runners = st.runners.read().await;
    if let Some(r) = runners.iter().find(|r| r.config.id == id) {
        let cats = match q.r#type.as_deref() {
            Some("series") => r.series_categories.read().await.clone(),
            _ => r.vod_categories.read().await.clone(),
        };
        Json(cats)
    } else {
        Json(Vec::new())
    }
}

use std::time::Duration;
