#![cfg(feature = "android")]

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{
    jboolean, jbyteArray, jint, jintArray, jlong, jsize, jstring, JNI_FALSE, JNI_TRUE,
};
use jni::JNIEnv;
use serde::Deserialize;
use std::collections::HashMap as Map;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use tokio::sync::RwLock;

use crate::api;
use crate::filter::FilterStore;
use crate::live_hls::{LiveHlsState, LiveStreamConfig};
use crate::{AppState, ProfileConfig};

struct GlobalEngine {
    state: AppState,
    data_dir: PathBuf,
    runtime: tokio::runtime::Runtime,
}

static ENGINE: OnceLock<GlobalEngine> = OnceLock::new();

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    match env.new_string(s) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn read_jstring(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s).ok().map(Into::into)
}

fn to_jbyte_array(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn to_jint_array(env: &mut JNIEnv, vals: &[i32]) -> jintArray {
    let Ok(arr) = env.new_int_array(vals.len() as jsize) else {
        return std::ptr::null_mut();
    };
    if !vals.is_empty() && env.set_int_array_region(&arr, 0, vals).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

fn ensure_engine_with_dir(data_path: PathBuf) -> Result<(&'static GlobalEngine, bool), String> {
    if let Some(existing) = ENGINE.get() {
        return Ok((existing, false));
    }

    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("Stalkerhek"),
    );

    // Compact multi-threaded Tokio runtime tuned for 32-bit armeabi-v7a Android TV boxes
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .max_blocking_threads(4)
        .enable_all()
        .build()
        .map_err(|e| format!("Tokio runtime init failed: {e}"))?;

    let state = runtime.block_on(async {
        let live_hls = Arc::new(LiveHlsState::new());
        let state = AppState {
            profiles: Arc::new(RwLock::new(Vec::new())),
            filters: Arc::new(RwLock::new(FilterStore::new())),
            runners: Arc::new(RwLock::new(Vec::new())),
            live_hls,
            data_dir: data_path.clone(),
        };

        let filters_path = data_path.join("filters.json");
        if let Ok(data) = std::fs::read_to_string(&filters_path) {
            if let Ok(snapshot) =
                serde_json::from_str::<Map<i32, crate::api::SyncFilterState>>(&data)
            {
                state.filters.write().await.load_snapshot(snapshot);
            }
        }

        let saved_profiles = api::load_profiles(&data_path);
        if !saved_profiles.is_empty() {
            let mut profiles = state.profiles.write().await;
            profiles.extend(saved_profiles);
        }
        state
    });

    let _ = ENGINE.set(GlobalEngine {
        state,
        data_dir: data_path,
        runtime,
    });

    Ok((ENGINE.get().ok_or("Engine singleton unavailable")?, true))
}

fn get_or_init_engine() -> Result<&'static GlobalEngine, String> {
    if let Some(engine) = ENGINE.get() {
        return Ok(engine);
    }
    let tmp_dir = std::env::temp_dir().join("zentv_stalkerhek");
    let _ = std::fs::create_dir_all(&tmp_dir);
    ensure_engine_with_dir(tmp_dir).map(|(e, _)| e)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_dir: JString<'local>,
) -> jstring {
    let dir = read_jstring(&mut env, &data_dir).unwrap_or_else(|| "/data/local/tmp".to_string());
    let data_path = PathBuf::from(&dir);
    let _ = std::fs::create_dir_all(&data_path);

    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (engine, created) = match ensure_engine_with_dir(data_path) {
            Ok(v) => v,
            Err(e) => {
                return serde_json::json!({"ok": false, "error": e}).to_string();
            }
        };
        let (profiles_loaded, port) = engine.runtime.block_on(async {
            let p = engine.state.profiles.read().await.len();
            let port = engine.state.live_hls.ensure_server().await.unwrap_or(0);
            (p, port)
        });
        serde_json::json!({
            "ok": true,
            "created": created,
            "profiles_loaded": profiles_loaded,
            "liveHlsPort": port
        })
        .to_string()
    }));

    match res {
        Ok(json) => to_jstring(&mut env, &json),
        Err(_) => to_jstring(&mut env, r#"{"ok":false,"error":"nativeInit panic"}"#),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeShutdown<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    if let Some(engine) = ENGINE.get() {
        engine.runtime.block_on(async {
            engine.state.live_hls.stop_all().await;
            let mut runners = engine.state.runners.write().await;
            for runner in runners.drain(..) {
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
        });
    }
    to_jstring(&mut env, r#"{"ok":true}"#)
}

// ─── ZenTV Dedicated Live HLS Proxy JNI APIs ─────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeEnsureLiveProxyServer<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let engine = get_or_init_engine()?;
        let port = engine
            .runtime
            .block_on(async { engine.state.live_hls.ensure_server().await })?;
        Ok::<String, String>(serde_json::json!({"ok": true, "port": port}).to_string())
    }));
    match out {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(err)) => to_jstring(
            &mut env,
            &serde_json::json!({"ok": false, "error": err}).to_string(),
        ),
        Err(_) => to_jstring(&mut env, r#"{"ok":false,"error":"panic"}"#),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeRegisterLiveStream<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    config_json: JString<'local>,
) -> jstring {
    let Some(raw) = read_jstring(&mut env, &config_json) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Missing config_json"}"#);
    };
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let cfg: LiveStreamConfig =
            serde_json::from_str(&raw).map_err(|e| format!("Invalid LiveStreamConfig: {e}"))?;
        let engine = get_or_init_engine()?;
        let (sid, proxy_url) = engine
            .runtime
            .block_on(async { engine.state.live_hls.register_session(cfg).await })?;
        Ok::<String, String>(
            serde_json::json!({"ok": true, "sessionId": sid, "proxyUrl": proxy_url}).to_string(),
        )
    }));
    match out {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(err)) => to_jstring(
            &mut env,
            &serde_json::json!({"ok": false, "error": err}).to_string(),
        ),
        Err(_) => to_jstring(&mut env, r#"{"ok":false,"error":"panic"}"#),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct UpdateLiveTarget {
    resolved_url: String,
    token: Option<String>,
    headers: Option<Map<String, String>>,
    #[allow(dead_code)]
    force_reset: Option<bool>,
}

impl Default for UpdateLiveTarget {
    fn default() -> Self {
        Self {
            resolved_url: String::new(),
            token: None,
            headers: None,
            force_reset: None,
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeUpdateLiveStream<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    session_id: JString<'local>,
    target_json: JString<'local>,
) -> jstring {
    let Some(sid) = read_jstring(&mut env, &session_id) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Missing session_id"}"#);
    };
    let Some(raw) = read_jstring(&mut env, &target_json) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Missing target_json"}"#);
    };
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let target: UpdateLiveTarget =
            serde_json::from_str(&raw).map_err(|e| format!("Invalid target_json: {e}"))?;
        let engine = get_or_init_engine()?;
        let updated = engine.runtime.block_on(async {
            engine
                .state
                .live_hls
                .update_session_target(&sid, &target.resolved_url, target.token, target.headers)
                .await
        });
        Ok::<String, String>(serde_json::json!({"ok": updated}).to_string())
    }));
    match out {
        Ok(Ok(json)) => to_jstring(&mut env, &json),
        Ok(Err(err)) => to_jstring(
            &mut env,
            &serde_json::json!({"ok": false, "error": err}).to_string(),
        ),
        Err(_) => to_jstring(&mut env, r#"{"ok":false,"error":"panic"}"#),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeStopLiveStream<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    session_id: JString<'local>,
) -> jstring {
    let Some(sid) = read_jstring(&mut env, &session_id) else {
        return to_jstring(&mut env, r#"{"ok":false}"#);
    };
    if let Some(engine) = ENGINE.get() {
        let stopped = engine
            .runtime
            .block_on(async { engine.state.live_hls.stop_session(&sid).await });
        return to_jstring(
            &mut env,
            &serde_json::json!({"ok": stopped}).to_string(),
        );
    }
    to_jstring(&mut env, r#"{"ok":false}"#)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetLiveProxyStatus<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    if let Some(engine) = ENGINE.get() {
        let json = engine
            .runtime
            .block_on(async { engine.state.live_hls.status_json().await.to_string() });
        return to_jstring(&mut env, &json);
    }
    to_jstring(&mut env, r#"{"ok":false,"port":0,"activeSessions":0}"#)
}

// ─── Upstream Stalkerhek Profile/Filter Compatibility JNI APIs ────────────

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeStartProfile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_json: JString<'local>,
) -> jstring {
    let Some(json_str) = read_jstring(&mut env, &profile_json) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Null JSON"}"#);
    };
    let profile: ProfileConfig = match serde_json::from_str(&json_str) {
        Ok(p) => p,
        Err(e) => {
            return to_jstring(
                &mut env,
                &serde_json::json!({"ok": false, "error": format!("Invalid profile: {e}")})
                    .to_string(),
            );
        }
    };
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Engine unavailable"}"#);
    };
    engine.runtime.block_on(async {
        let mut profiles = engine.state.profiles.write().await;
        if let Some(pos) = profiles.iter().position(|p| p.id == profile.id) {
            profiles[pos] = profile.clone();
        } else {
            profiles.push(profile.clone());
        }
        api::save_profiles(&profiles, &engine.data_dir);
    });
    let result = engine
        .runtime
        .block_on(async { api::start_profile_by_id(&engine.state, profile.id).await });
    match result {
        Ok(_) => {
            let status = engine.runtime.block_on(async {
                let runners = engine.state.runners.read().await;
                if let Some(r) = runners.iter().find(|r| r.config.id == profile.id) {
                    Some(r.status.read().await.clone())
                } else {
                    None
                }
            });
            to_jstring(
                &mut env,
                &serde_json::to_string(&status.unwrap_or_default()).unwrap_or_default(),
            )
        }
        Err(code) => to_jstring(
            &mut env,
            &serde_json::json!({"ok": false, "phase": "error", "message": format!("Start failed: {code}"), "running": false})
                .to_string(),
        ),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeStopProfile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
) -> jstring {
    if let Some(engine) = ENGINE.get() {
        engine.runtime.block_on(async {
            let mut runners = engine.state.runners.write().await;
            if let Some(pos) = runners.iter().position(|r| r.config.id == profile_id) {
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
            }
        });
    }
    to_jstring(&mut env, r#"{"ok":true}"#)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetProfiles<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "[]");
    };
    let json = engine.runtime.block_on(async {
        let profiles = engine.state.profiles.read().await;
        serde_json::to_string(&*profiles).unwrap_or_else(|_| "[]".to_string())
    });
    to_jstring(&mut env, &json)
}

// ─── Full Rust Backend Rewrite JNI APIs ───────────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeM3uBegin<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
) -> jlong {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    crate::m3u_parser::begin_parser(pid) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeM3uFeed<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    chunk: JByteArray<'local>,
    length: jint,
) -> jbyteArray {
    if chunk.is_null() || length <= 0 {
        return to_jbyte_array(&mut env, &0u32.to_be_bytes());
    }
    let Ok(bytes) = env.convert_byte_array(&chunk) else {
        return std::ptr::null_mut();
    };
    let slice_len = (length as usize).min(bytes.len());
    let out = crate::m3u_parser::feed_parser(handle as i64, &bytes[..slice_len]);
    to_jbyte_array(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeM3uFinish<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jbyteArray {
    let out = crate::m3u_parser::finish_parser(handle as i64);
    to_jbyte_array(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeSearchNormalize<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw: JString<'local>,
) -> jstring {
    let input = read_jstring(&mut env, &raw).unwrap_or_default();
    let norm = crate::search::normalize(&input);
    to_jstring(&mut env, &norm)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeSearchScore<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    target: JString<'local>,
) -> jint {
    let q = read_jstring(&mut env, &query).unwrap_or_default();
    let t = read_jstring(&mut env, &target).unwrap_or_default();
    crate::search::score_single(&q, &t) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeSearchFilterIndices<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    packed_names: JByteArray<'local>,
) -> jintArray {
    let Some(q) = read_jstring(&mut env, &query) else {
        return std::ptr::null_mut();
    };
    if packed_names.is_null() {
        return std::ptr::null_mut();
    }
    let Ok(bytes) = env.convert_byte_array(&packed_names) else {
        return std::ptr::null_mut();
    };
    match crate::search::filter_and_rank_packed(&q, &bytes) {
        Some(indices) => to_jint_array(&mut env, &indices),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeResolveHostIps<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    hostname: JString<'local>,
) -> jstring {
    let Some(host) = read_jstring(&mut env, &hostname) else {
        return to_jstring(&mut env, "");
    };
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "");
    };
    let csv = engine
        .runtime
        .block_on(async { crate::http_bridge::resolve_host_ips_csv(&host).await });
    to_jstring(&mut env, &csv)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeHttpGetJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    headers_json: JString<'local>,
    timeout_ms: jint,
) -> jstring {
    let Some(target_url) = read_jstring(&mut env, &url) else {
        return to_jstring(&mut env, r#"{"ok":false,"status":0,"error":"Null URL"}"#);
    };
    let headers_str = read_jstring(&mut env, &headers_json).unwrap_or_default();
    let headers: Map<String, String> = if headers_str.trim().is_empty() {
        Map::new()
    } else {
        serde_json::from_str(&headers_str).unwrap_or_default()
    };
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, r#"{"ok":false,"status":0,"error":"Engine unavailable"}"#);
    };
    let json = engine
        .runtime
        .block_on(async {
            crate::http_bridge::http_get_json(&target_url, &headers, timeout_ms.max(0) as u64)
                .await
                .to_string()
        });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeFetchTodayMatches<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    base_url: JString<'local>,
) -> jstring {
    let base = read_jstring(&mut env, &base_url).unwrap_or_default();
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Engine unavailable","matches":[]}"#);
    };
    let json = engine.runtime.block_on(async {
        let arg = if base.trim().is_empty() {
            None
        } else {
            Some(base.as_str())
        };
        crate::matches::fetch_today_matches(arg).await.to_string()
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeResolveMatchStreams<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    watch_url: JString<'local>,
    external_match_id: JString<'local>,
) -> jstring {
    let w_url = read_jstring(&mut env, &watch_url).unwrap_or_default();
    let ext_id = read_jstring(&mut env, &external_match_id).unwrap_or_default();
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(
            &mut env,
            r#"{"servers":[],"watchUrl":"","errorMessage":"Engine unavailable"}"#,
        );
    };
    let dto = engine
        .runtime
        .block_on(async { crate::matches::resolve_match_streams(&w_url, &ext_id).await });
    let json = serde_json::to_string(&dto)
        .unwrap_or_else(|_| r#"{"servers":[],"watchUrl":"","errorMessage":"Serialization error"}"#.to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeParseYallakoraMatches<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    html: JString<'local>,
    now_ms: jlong,
) -> jstring {
    let raw_html = read_jstring(&mut env, &html).unwrap_or_default();
    let list = crate::bein_epg::parse_yallakora_html(&raw_html, now_ms as i64);
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeFetchAndParseBeinXmltv<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    urls_json: JString<'local>,
    day_start_ms: jlong,
    day_end_ms: jlong,
) -> jstring {
    let raw_urls = read_jstring(&mut env, &urls_json).unwrap_or_else(|| "[]".to_string());
    let urls: Vec<String> = serde_json::from_str(&raw_urls).unwrap_or_default();
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "[]");
    };
    let list = engine.runtime.block_on(async {
        crate::bein_epg::race_xmltv_mirrors(urls, day_start_ms as i64, day_end_ms as i64).await
    });
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeFindBeinChannelForMatch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    match_json: JString<'local>,
    schedule_json: JString<'local>,
) -> jint {
    let m_raw = read_jstring(&mut env, &match_json).unwrap_or_default();
    let s_raw = read_jstring(&mut env, &schedule_json).unwrap_or_else(|| "[]".to_string());
    let Ok(m) = serde_json::from_str::<crate::matches::SportMatchDto>(&m_raw) else {
        return 0;
    };
    let sched: Vec<crate::bein_epg::BeinMatchEntryDto> =
        serde_json::from_str(&s_raw).unwrap_or_default();
    crate::bein_epg::find_bein_channel_for_match(&m, &sched) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeAnnotateMatchesForBeinMode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    matches_json: JString<'local>,
    schedule_json: JString<'local>,
) -> jstring {
    let ms_raw = read_jstring(&mut env, &matches_json).unwrap_or_else(|| "[]".to_string());
    let s_raw = read_jstring(&mut env, &schedule_json).unwrap_or_else(|| "[]".to_string());
    let Ok(matches) = serde_json::from_str::<Vec<crate::matches::SportMatchDto>>(&ms_raw) else {
        return to_jstring(&mut env, "[]");
    };
    let sched: Vec<crate::bein_epg::BeinMatchEntryDto> =
        serde_json::from_str(&s_raw).unwrap_or_default();
    let out = crate::bein_epg::annotate_matches_for_bein_mode(matches, &sched);
    let json = serde_json::to_string(&out).unwrap_or_else(|_| "[]".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeIsSameTeam<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    name_a: JString<'local>,
    name_b: JString<'local>,
) -> jboolean {
    let a = read_jstring(&mut env, &name_a).unwrap_or_default();
    let b = read_jstring(&mut env, &name_b).unwrap_or_default();
    if crate::bein_epg::is_same_team(&a, &b) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeComputeMatchSimilarity<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    match_json: JString<'local>,
    entry_json: JString<'local>,
) -> jint {
    let m_raw = read_jstring(&mut env, &match_json).unwrap_or_default();
    let e_raw = read_jstring(&mut env, &entry_json).unwrap_or_default();
    let (Ok(m), Ok(e)) = (
        serde_json::from_str::<crate::matches::SportMatchDto>(&m_raw),
        serde_json::from_str::<crate::bein_epg::BeinMatchEntryDto>(&e_raw),
    ) else {
        return 0;
    };
    crate::bein_epg::compute_match_similarity_score(&m, &e) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeNormalizeTeamName<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw: JString<'local>,
) -> jstring {
    let input = read_jstring(&mut env, &raw).unwrap_or_default();
    let norm = crate::bein_epg::normalize_team_name(&input);
    to_jstring(&mut env, &norm)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeComputeStreamCadence<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    rendered_frames: jint,
    elapsed_ms: jlong,
    max_gap_ms: jlong,
) -> jstring {
    let res = crate::playback::compute_stream_cadence(rendered_frames, elapsed_ms, max_gap_ms);
    let json = match res {
        Some(c) => serde_json::to_string(&c).unwrap_or_else(|_| "{}".to_string()),
        None => "{}".to_string(),
    };
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeEvaluateStreamHealth<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    now_ms: jlong,
    channel_open_ms: jlong,
    play_when_ready: jboolean,
    playback_state: jint,
    has_video_signal: jboolean,
    last_video_frame_ms: jlong,
    last_advance_ms: jlong,
    last_action_ms: jlong,
    active_stuck_threshold_ms: jlong,
    buffered_ahead_ms: jlong,
    consecutive_fix_count: jint,
    ultra_fast_enabled: jboolean,
) -> jstring {
    let res = crate::playback::evaluate_stream_health(
        now_ms,
        channel_open_ms,
        play_when_ready != 0,
        playback_state,
        has_video_signal != 0,
        last_video_frame_ms,
        last_advance_ms,
        last_action_ms,
        active_stuck_threshold_ms,
        buffered_ahead_ms,
        consecutive_fix_count,
        ultra_fast_enabled != 0,
    );
    let json = serde_json::to_string(&res).unwrap_or_else(|_| r#"{"shouldAct":false,"actionType":0}"#.to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeInspectHlsPlaylist<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    content: JString<'local>,
    prev_seq: jlong,
) -> jstring {
    let raw = read_jstring(&mut env, &content).unwrap_or_default();
    let res = crate::playback::inspect_hls_playlist(&raw, prev_seq);
    let json = serde_json::to_string(&res).unwrap_or_else(|_| r#"{"isValid":false}"#.to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeTrimMemory<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    level: jint,
) -> jstring {
    let stats = crate::memory::trim_native_memory(level);
    let json = serde_json::to_string(&stats).unwrap_or_else(|_| "{}".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetMemoryStats<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let stats = crate::memory::get_native_memory_stats();
    let json = serde_json::to_string(&stats).unwrap_or_else(|_| "{}".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreInsertPacked<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
    packed: JByteArray<'local>,
) -> jint {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    let Ok(bytes) = env.convert_byte_array(&packed) else {
        return 0;
    };
    crate::data_store::insert_packed_channels(&pid, &bytes) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreGetCategories<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
) -> jstring {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    let cats = crate::data_store::get_categories(&pid);
    let json = serde_json::to_string(&cats).unwrap_or_else(|_| "[]".to_string());
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreQueryChannels<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
    category: JString<'local>,
    query: JString<'local>,
    offset: jint,
    limit: jint,
) -> jstring {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    let cat = read_jstring(&mut env, &category).unwrap_or_default();
    let q = read_jstring(&mut env, &query).unwrap_or_default();
    let off = offset.max(0) as usize;
    let lim = limit.max(1) as usize;

    let (channels, total) = crate::data_store::query_channels(&pid, &cat, &q, off, lim);
    let obj = serde_json::json!({
        "channels": channels,
        "totalMatches": total,
        "offset": off,
        "limit": lim
    });
    to_jstring(&mut env, &obj.to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreSaveBinary<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
    file_path: JString<'local>,
) -> jboolean {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    let path = read_jstring(&mut env, &file_path).unwrap_or_default();
    if crate::data_store::save_binary_cache(&pid, &path) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreLoadBinary<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
    file_path: JString<'local>,
) -> jboolean {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    let path = read_jstring(&mut env, &file_path).unwrap_or_default();
    if crate::data_store::load_binary_cache(&pid, &path) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDataStoreClear<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    playlist_id: JString<'local>,
) {
    let pid = read_jstring(&mut env, &playlist_id).unwrap_or_default();
    crate::data_store::clear_playlist(&pid);
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetProfileStatus<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
) -> jstring {
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, r#"{"phase":"idle","running":false}"#);
    };
    let json = engine.runtime.block_on(async {
        let runners = engine.state.runners.read().await;
        if let Some(r) = runners.iter().find(|r| r.config.id == profile_id) {
            serde_json::to_string(&*r.status.read().await).unwrap_or_default()
        } else {
            r#"{"phase":"idle","message":"Not running","running":false}"#.to_string()
        }
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetChannels<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
    media_type: JString<'local>,
) -> jstring {
    let type_str = read_jstring(&mut env, &media_type).unwrap_or_else(|| "itv".to_string());
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "[]");
    };
    let json = engine.runtime.block_on(async {
        let runners = engine.state.runners.read().await;
        if let Some(runner) = runners.iter().find(|r| r.config.id == profile_id) {
            let channels = match type_str.as_str() {
                "vod" => runner.vod_channels.read().await.clone(),
                "series" => runner.series_channels.read().await.clone(),
                _ => runner.channels.read().await.clone(),
            };
            let filters = engine.state.filters.read().await;
            let items: Vec<serde_json::Value> = channels
                .unwrap_or_default()
                .into_iter()
                .map(|ch| {
                    let allowed = filters.is_channel_allowed(profile_id, &ch.cmd, &ch.genre_id);
                    serde_json::json!({
                        "cmd": ch.cmd,
                        "title": filters.apply_rename(profile_id, &ch.title),
                        "genre": filters.apply_genre_rename(profile_id, &ch.genre_id, &ch.genre),
                        "genreId": ch.genre_id,
                        "logo": ch.logo,
                        "enabled": allowed,
                    })
                })
                .collect();
            serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string())
        } else {
            "[]".to_string()
        }
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetCategories<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
    media_type: JString<'local>,
) -> jstring {
    let type_str = read_jstring(&mut env, &media_type).unwrap_or_else(|| "vod".to_string());
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "[]");
    };
    let json = engine.runtime.block_on(async {
        let runners = engine.state.runners.read().await;
        if let Some(runner) = runners.iter().find(|r| r.config.id == profile_id) {
            let cats = match type_str.as_str() {
                "series" => runner.series_categories.read().await.clone(),
                _ => runner.vod_categories.read().await.clone(),
            };
            let filtered: Vec<serde_json::Value> = cats
                .into_iter()
                .filter(|item| item["id"].as_str().map_or(true, |id| id != "*"))
                .map(|item| {
                    serde_json::json!({
                        "id": item["id"].as_str().unwrap_or(""),
                        "title": item["title"].as_str().unwrap_or(""),
                        "name": item["title"].as_str().unwrap_or(""),
                    })
                })
                .collect();
            serde_json::to_string(&filtered).unwrap_or_else(|_| "[]".to_string())
        } else {
            "[]".to_string()
        }
    });
    to_jstring(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeCreateProfile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_json: JString<'local>,
) -> jstring {
    let Some(json_str) = read_jstring(&mut env, &profile_json) else {
        return to_jstring(&mut env, r#"{"ok":false}"#);
    };
    let profile: ProfileConfig = match serde_json::from_str(&json_str) {
        Ok(p) => p,
        Err(e) => {
            return to_jstring(
                &mut env,
                &serde_json::json!({"ok": false, "error": format!("Invalid profile: {e}")})
                    .to_string(),
            );
        }
    };
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, r#"{"ok":false}"#);
    };
    engine.runtime.block_on(async {
        let mut profiles = engine.state.profiles.write().await;
        if let Some(pos) = profiles.iter().position(|p| p.id == profile.id) {
            profiles[pos] = profile.clone();
        } else {
            profiles.push(profile.clone());
        }
        api::save_profiles(&profiles, &engine.data_dir);
    });
    to_jstring(&mut env, &serde_json::to_string(&profile).unwrap_or_default())
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeDeleteProfile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
) -> jstring {
    if let Some(engine) = ENGINE.get() {
        engine.runtime.block_on(async {
            let mut runners = engine.state.runners.write().await;
            if let Some(pos) = runners.iter().position(|r| r.config.id == profile_id) {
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
            }
            let mut profiles = engine.state.profiles.write().await;
            if let Some(pos) = profiles.iter().position(|p| p.id == profile_id) {
                profiles.remove(pos);
            }
            api::save_profiles(&profiles, &engine.data_dir);
        });
    }
    to_jstring(&mut env, r#"{"ok":true}"#)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeFilterUpdate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    action_json: JString<'local>,
) -> jstring {
    let Some(json_str) = read_jstring(&mut env, &action_json) else {
        return to_jstring(&mut env, r#"{"ok":false}"#);
    };
    let Ok(req) = serde_json::from_str::<Map<String, String>>(&json_str) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Invalid JSON"}"#);
    };
    if let Ok(engine) = get_or_init_engine() {
        engine.runtime.block_on(async {
            let mut filters = engine.state.filters.write().await;
            let pid = req.get("profile_id").and_then(|s| s.parse::<i32>().ok()).unwrap_or(0);
            match req.get("action").map(String::as_str).unwrap_or("") {
                "toggle_genre" => {
                    if let Some(gid) = req.get("genre_id").filter(|s| !s.is_empty()) {
                        let disabled = req.get("disabled").map(|s| s == "1").unwrap_or(true);
                        filters.set_genre_disabled(pid, gid.clone(), disabled);
                    }
                }
                "toggle_channel" => {
                    if let Some(cmd) = req.get("cmd").filter(|s| !s.is_empty()) {
                        let disabled = req.get("disabled").map(|s| s == "1").unwrap_or(true);
                        filters.set_channel_disabled(pid, cmd.clone(), disabled);
                    }
                }
                "reset" => filters.reset_profile(pid),
                "rename" => filters.set_rename(
                    pid,
                    req.get("rename_prefix").cloned().unwrap_or_default(),
                    req.get("rename_suffix").cloned().unwrap_or_default(),
                ),
                "rename_genre" => {
                    if let (Some(gid), Some(gname)) = (
                        req.get("genre_rename_id").filter(|s| !s.is_empty()),
                        req.get("genre_rename_name").filter(|s| !s.is_empty()),
                    ) {
                        filters.set_genre_rename(pid, gid.clone(), gname.clone());
                    }
                }
                _ => {}
            }
            api::save_filters(&filters, &engine.data_dir);
        });
    }
    to_jstring(&mut env, r#"{"ok":true}"#)
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeSyncFilters<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    snapshot_json: JString<'local>,
) -> jstring {
    let Some(json_str) = read_jstring(&mut env, &snapshot_json) else {
        return to_jstring(&mut env, r#"{"ok":false}"#);
    };
    let Ok(snapshot) = serde_json::from_str::<Map<i32, crate::api::SyncFilterState>>(&json_str) else {
        return to_jstring(&mut env, r#"{"ok":false,"error":"Invalid snapshot"}"#);
    };
    let count = snapshot.len();
    if let Ok(engine) = get_or_init_engine() {
        engine.runtime.block_on(async {
            let mut filters = engine.state.filters.write().await;
            filters.load_snapshot(snapshot);
            api::save_filters(&filters, &engine.data_dir);
        });
    }
    to_jstring(&mut env, &serde_json::json!({"ok": true, "synced": count}).to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_stalkerhek_tv_engine_RustEngineBridge_nativeGetFilterState<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    profile_id: jint,
) -> jstring {
    let Ok(engine) = get_or_init_engine() else {
        return to_jstring(&mut env, "{}");
    };
    let json = engine.runtime.block_on(async {
        let filters = engine.state.filters.read().await;
        let dg = filters.disabled_genres.get(&profile_id).cloned().unwrap_or_default();
        let dc = filters.disabled_channels.get(&profile_id).cloned().unwrap_or_default();
        let ec = filters.enabled_channels.get(&profile_id).cloned().unwrap_or_default();
        serde_json::json!({
            "disabled_genres": dg.iter().collect::<Vec<_>>(),
            "disabled_channels": dc.iter().collect::<Vec<_>>(),
            "enabled_channels": ec.iter().collect::<Vec<_>>(),
        })
        .to_string()
    });
    to_jstring(&mut env, &json)
}
