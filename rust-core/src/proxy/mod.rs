use axum::{
    body::Body,
    extract::{Query, State},
    http::{HeaderMap, Method, StatusCode, Uri},
    response::{IntoResponse, Response},
    routing::any,
    Router,
};
use futures_util::TryStreamExt;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::RwLock;
use url::Url;

use crate::dns;
use crate::filter::FilterStore;
use crate::stalker;

#[derive(Clone)]
pub struct ProxyState {
    pub portal_base: String,
    pub portal_root: String,
    pub portal_root_path: String,
    pub channels: Arc<RwLock<HashMap<String, stalker::Channel>>>,
    pub filter: Arc<RwLock<FilterStore>>,
    pub profile_id: i32,
    pub proxy_rewrite: bool,
    pub token: Arc<RwLock<String>>,
    pub serial_number: String,
    pub mac: String,
    pub timezone: String,
    pub model: String,
    pub device_id: String,
    pub device_id2: String,
    pub hls_bind: String,
    pub vod_categories: Vec<serde_json::Value>,
    pub series_categories: Vec<serde_json::Value>,
    pub portal_client: Arc<RwLock<stalker::PortalClient>>,
    pub portal_http_client: reqwest::Client,
}

pub fn build_router(
    portal_base: String,
    channels: Vec<stalker::Channel>,
    filter: Arc<RwLock<FilterStore>>,
    profile_id: i32,
    proxy_rewrite: bool,
    token: String,
    serial_number: String,
    mac: String,
    timezone: String,
    model: String,
    device_id: String,
    device_id2: String,
    hls_bind: String,
    vod_categories: Vec<serde_json::Value>,
    series_categories: Vec<serde_json::Value>,
    portal_client: Arc<RwLock<stalker::PortalClient>>,
) -> Router {
    let mut channel_map = HashMap::new();
    for ch in &channels {
        channel_map.insert(ch.cmd.clone(), ch.clone());
    }
    let portal_root = match portal_base.rfind('/') {
        Some(pos) => portal_base[..=pos].to_string(),
        None => portal_base.clone(),
    };
    let portal_root_path = match portal_root.splitn(2, "://").nth(1) {
        Some(rest) => match rest.splitn(2, '/').nth(1) {
            Some(p) => format!("/{}", p),
            None => "/".to_string(),
        },
        None => "/".to_string(),
    };

    let state = ProxyState {
        portal_base,
        portal_root,
        portal_root_path,
        channels: Arc::new(RwLock::new(channel_map)),
        filter,
        profile_id,
        proxy_rewrite,
        token: Arc::new(RwLock::new(token)),
        serial_number,
        mac,
        timezone,
        model,
        device_id,
        device_id2,
        hls_bind,
        vod_categories,
        series_categories,
        portal_client,
        portal_http_client: reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(8))
            .timeout(Duration::from_secs(60))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap_or_default(),
    };

    Router::new()
        .route("/", any(proxy_handler))
        .route("/*path", any(proxy_handler))
        .with_state(state)
}

#[derive(serde::Deserialize)]
struct ProxyQuery {
    action: Option<String>,
    r#type: Option<String>,
    cmd: Option<String>,
    sn: Option<String>,
    device_id: Option<String>,
    device_id2: Option<String>,
    signature: Option<String>,
    #[serde(flatten)]
    extra: HashMap<String, String>,
}

async fn proxy_handler(
    State(st): State<ProxyState>,
    method: Method,
    headers: HeaderMap,
    uri: Uri,
    query: Query<ProxyQuery>,
    body: axum::body::Bytes,
) -> Response {
    if let Some(action) = &query.action {
        match action.as_str() {
            "handshake" => {
                let tok = st.token.read().await.clone();
                return Response::builder()
                    .header("Content-Type", "application/json")
                    .body(Body::from(format!(
                        r#"{{"js":{{"token":"{}","random":"b8c4ef93de04e675350605eb0086bffe51507b88e6a1662e71fe9372"}},"text":"generated in: 0.01s"}}"#,
                        tok
                    )))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            "get_events" => {
                if query.r#type.as_deref() == Some("watchdog") {
                    return Response::builder()
                        .header("Content-Type", "application/json")
                        .body(Body::from(
                            r#"{"js":{"data":{"msgs":0,"additional_services_on":"1"}},"text":"generated in: 0.01s"}"#,
                        ))
                        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                }
                if query.r#type.as_deref() == Some("log") {
                    return Response::builder()
                        .header("Content-Type", "application/json")
                        .body(Body::from(r#"{"js":1,"text":"generated in: 0.001s"}"#))
                        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                }
            }
            "do_auth" => {
                return Response::builder()
                    .header("Content-Type", "application/json")
                    .body(Body::from(r#"{"js":true,"text":"Authenticated"}"#))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            "get_profile" => {
                let tok = st.token.read().await.clone();
                return Response::builder()
                    .header("Content-Type", "application/json")
                    .body(Body::from(format!(
                        r#"{{"js":{{"id":"1","name":"IPTV","status":"1","msg":"","token":"{}","logo":"","fname":"User","set_diff_url":0,"stb_type":"{}","provider_id":"1","tariff_expired_date":"","created":"2020-01-01 00:00:00","blocked":"0","block_msg":null,"updated":"2020-01-01 00:00:00","now":"{}","timeslot":1,"timeslot_tv":0,"video_out":"HDMI","en_additional_services_on":"1","hdmi_event_enabled":"0"}},"text":"loaded profile in: 0.01s"}}"#,
                        tok,
                        st.model,
                        chrono_now_str(),
                    )))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            "logout" => {
                return Response::builder()
                    .header("Content-Type", "application/json")
                    .body(Body::from(r#"{"js":true,"text":"Logged out"}"#))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            }
            _ => {}
        }
    }

    let is_post = method == Method::POST;
    let mut query_params: Vec<(String, String)> = Vec::new();
    if let Some(ref v) = query.r#type {
        query_params.push(("type".to_string(), v.clone()));
    }
    if let Some(ref v) = query.action {
        query_params.push(("action".to_string(), v.clone()));
    }
    if let Some(ref v) = query.cmd {
        query_params.push(("cmd".to_string(), v.clone()));
    }
    if st.proxy_rewrite {
        if query.sn.is_some() {
            query_params.push(("sn".to_string(), st.serial_number.clone()));
        }
        if query.device_id.is_some() {
            query_params.push(("device_id".to_string(), st.device_id.clone()));
        }
        if query.device_id2.is_some() {
            query_params.push(("device_id2".to_string(), st.device_id2.clone()));
        }
        if query.signature.is_some() {
            query_params.push(("signature".to_string(), "f".repeat(64)));
        }
    }
    let handled = ["type", "action", "cmd", "sn", "device_id", "device_id2", "signature"];
    for (k, v) in &query.extra {
        if !handled.contains(&k.as_str()) {
            query_params.push((k.clone(), v.clone()));
        }
    }

    let final_url = if query_params.is_empty() {
        let request_path = uri.path();
        let stripped = if request_path.starts_with(&st.portal_root_path) {
            &request_path[st.portal_root_path.len()..]
        } else {
            request_path
        };
        let stripped = stripped.trim_start_matches('/');
        if stripped.is_empty() {
            st.portal_root.clone()
        } else {
            format!("{}{}", st.portal_root, stripped)
        }
    } else {
        let qs: Vec<String> = query_params
            .iter()
            .map(|(k, v)| format!("{}={}", k, url_encode(v)))
            .collect();
        format!("{}?{}", st.portal_base, qs.join("&"))
    };

    let parsed_url = match Url::parse(&final_url) {
        Ok(u) => u,
        Err(_) => return StatusCode::BAD_GATEWAY.into_response(),
    };
    let stream_host = parsed_url.host_str().unwrap_or("").to_string();
    let stream_port = parsed_url.port_or_known_default().unwrap_or(443);
    let eur_ips = dns::resolve_european(&stream_host).await;

    let pinned_client;
    let client: &reqwest::Client = if !eur_ips.is_empty() {
        match reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(8))
            .timeout(Duration::from_secs(60))
            .redirect(reqwest::redirect::Policy::none())
            .resolve(&stream_host, SocketAddr::new(eur_ips[0], stream_port))
            .build()
        {
            Ok(c) => {
                pinned_client = Some(c);
                pinned_client.as_ref().unwrap()
            }
            Err(_) => &st.portal_http_client,
        }
    } else {
        &st.portal_http_client
    };

    let current_token = st.token.read().await.clone();
    let mut current_url = final_url;
    for hop in 0..=15 {
        let mut proxy_req = if is_post && hop == 0 {
            client.post(&current_url).body(body.clone())
        } else {
            client.get(&current_url)
        };
        for (key, val) in headers.iter() {
            let ks = key.as_str().to_lowercase();
            match ks.as_str() {
                "host" | "cookie" | "authorization" | "referer" | "referrer" | "origin"
                | "connection" | "transfer-encoding" | "keep-alive" | "te" | "trailer"
                | "upgrade" | "proxy-authorization" | "proxy-authenticate"
                | "content-length" | "content-type" | "accept-encoding"
                | "content-encoding" => continue,
                _ => {
                    proxy_req = proxy_req.header(key, val);
                }
            }
        }
        proxy_req = crate::mag::apply_mag_headers(
            proxy_req,
            &current_token,
            &st.serial_number,
            &st.mac,
            &st.timezone,
            &st.model,
        );
        let resp = match proxy_req.send().await {
            Ok(r) => r,
            Err(_) => return StatusCode::BAD_GATEWAY.into_response(),
        };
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

        let resp_headers = resp.headers().clone();
        let stream = resp
            .bytes_stream()
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e));
        let mut out = Response::builder()
            .status(status)
            .body(Body::from_stream(stream))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
        for (key, val) in resp_headers.iter() {
            let ks = key.as_str().to_lowercase();
            match ks.as_str() {
                "host" | "connection" | "transfer-encoding" | "keep-alive" | "te" | "trailer"
                | "upgrade" | "proxy-authorization" | "proxy-authenticate"
                | "content-encoding" => continue,
                _ => {
                    out.headers_mut().insert(key, val.clone());
                }
            }
        }
        return out;
    }

    StatusCode::BAD_GATEWAY.into_response()
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 3);
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

fn chrono_now_str() -> String {
    use std::time::{SystemTime, UNIX_EPOCH};
    let secs = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
    let s = secs % 60;
    let m = (secs / 60) % 60;
    let h = (secs / 3600) % 24;
    let days = secs / 86400;
    let y = 1970 + days / 365;
    let d = (days % 365) + 1;
    let mo = (d / 30).min(11) + 1;
    let dy = (d % 30) + 1;
    format!("{:04}-{:02}-{:02} {:02}:{:02}:{:02}", y, mo, dy, h, m, s)
}
