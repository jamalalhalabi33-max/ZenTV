use axum::{
    body::Body,
    extract::{Path, State},
    http::{Request, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use futures_util::TryStreamExt;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::RwLock;

use crate::dns;
use crate::filter::FilterStore;
use crate::stalker;

#[derive(Clone)]
pub struct HlsState {
    pub channels: Arc<RwLock<Vec<ChannelState>>>,
    pub channel_map: Arc<RwLock<HashMap<String, usize>>>,
    pub filter: Arc<RwLock<FilterStore>>,
    pub portal_client: Arc<RwLock<stalker::PortalClient>>,
    pub profile_id: i32,
    pub token: Arc<RwLock<String>>,
    pub serial_number: String,
    pub mac: String,
    pub timezone: String,
    pub model: String,
    pub stream_client: reqwest::Client,
}

#[derive(Clone)]
pub struct ChannelState {
    pub info: stalker::Channel,
}

pub fn build_router(
    channels: Vec<stalker::Channel>,
    filter: Arc<RwLock<FilterStore>>,
    portal_client: Arc<RwLock<stalker::PortalClient>>,
    profile_id: i32,
    token: String,
    serial_number: String,
    mac: String,
    timezone: String,
    model: String,
) -> Router {
    let mut channel_map = HashMap::new();
    let channel_states: Vec<ChannelState> = channels
        .into_iter()
        .enumerate()
        .map(|(i, ch)| {
            channel_map.insert(ch.title.clone(), i);
            ChannelState { info: ch }
        })
        .collect();

    // Matching stalkerhek hls/utils.go: NO whole-request Client.Timeout on streaming client
    // (Client.Timeout covers body reads and kills long-lived MPEG-TS streams).
    // Use HTTP/1.1 + 12s connect timeout + 45s keepalive pool; enforce 35s ResponseHeaderTimeout on send().
    let stream_client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(12))
        .http1_only()
        .pool_idle_timeout(Duration::from_secs(45))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .unwrap_or_default();

    let state = HlsState {
        channels: Arc::new(RwLock::new(channel_states)),
        channel_map: Arc::new(RwLock::new(channel_map)),
        filter,
        portal_client,
        profile_id,
        token: Arc::new(RwLock::new(token)),
        serial_number,
        mac,
        timezone,
        model,
        stream_client,
    };

    Router::new()
        .route("/", get(playlist_handler))
        .route("/epg", get(epg_handler))
        .route("/*path", get(channel_handler))
        .with_state(state)
}

async fn playlist_handler(
    State(st): State<HlsState>,
    req: Request<Body>,
) -> impl IntoResponse {
    let scheme = scheme_from_request(&req);
    let host = host_from_request(&req);
    let filter = st.filter.read().await;
    let epg_url = format!("{}://{}/epg", scheme, host);
    let mut output = format!("#EXTM3U x-tvg-url=\"{}\"\n", epg_url);
    let channels = st.channels.read().await;
    for ch in channels.iter() {
        if !filter.is_channel_allowed(st.profile_id, &ch.info.cmd, &ch.info.genre_id) {
            continue;
        }
        let title = filter.apply_rename(st.profile_id, &ch.info.title);
        let logo = format!("/logo/{}", url_encode(&title));
        let link = format!("{}://{}/{}", scheme, host, url_encode(&title));
        let genre = filter.apply_genre_rename(st.profile_id, &ch.info.genre_id, &ch.info.genre);
        let tvg_id = &ch.info.cmd;
        output.push_str(&format!(
            "#EXTINF:-1 tvg-id=\"{}\" tvg-name=\"{}\" tvg-logo=\"{}\" group-title=\"{}\", {}\n{}\n",
            tvg_id, title, logo, genre, title, link
        ));
    }
    Response::builder()
        .header("Content-Type", "audio/x-mpegurl; charset=utf-8")
        .body(Body::from(output))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

async fn channel_handler(
    State(st): State<HlsState>,
    Path(path): Path<String>,
    req: Request<Body>,
) -> Response {
    let parts: Vec<&str> = path.splitn(2, '/').collect();
    let title = url_decode(parts[0]);
    let suffix = parts.get(1).copied().unwrap_or("");

    let idx = {
        let map = st.channel_map.read().await;
        map.get(&title).copied()
    };
    let idx = match idx {
        Some(i) => i,
        None => {
            let channels = st.channels.read().await;
            let filter = st.filter.read().await;
            match channels
                .iter()
                .position(|c| filter.apply_rename(st.profile_id, &c.info.title) == title)
            {
                Some(pos) => pos,
                None => return StatusCode::BAD_REQUEST.into_response(),
            }
        }
    };

    let (stream_url, cmd, allowed) = {
        let channels = st.channels.read().await;
        let ch = &channels[idx];
        let filter = st.filter.read().await;
        let allowed = filter.is_channel_allowed(st.profile_id, &ch.info.cmd, &ch.info.genre_id);
        (ch.info.stream_url().to_string(), ch.info.cmd.clone(), allowed)
    };
    if !allowed {
        return StatusCode::FORBIDDEN.into_response();
    }

    let scheme = scheme_from_request(&req);
    let host = host_from_request(&req);

    let target_url = if suffix.is_empty() {
        stream_url
    } else if let Some(encoded_target) = suffix.strip_prefix("u/") {
        if let Ok(decoded_bytes) = URL_SAFE_NO_PAD.decode(encoded_target) {
            String::from_utf8(decoded_bytes).unwrap_or_else(|_| format!("{}{}", get_hls_root_for_url(&stream_url), suffix))
        } else {
            format!("{}{}", get_hls_root_for_url(&stream_url), suffix)
        }
    } else {
        format!("{}{}", get_hls_root_for_url(&stream_url), suffix)
    };

    let current_token = st.token.read().await.clone();
    let portal_base_url = st.portal_client.read().await.base_url.clone();
    let result = proxy_request(
        &target_url,
        &scheme,
        &host,
        &title,
        &cmd,
        !suffix.is_empty(),
        &current_token,
        &st.serial_number,
        &st.mac,
        &st.timezone,
        &st.model,
        &st.stream_client,
        &portal_base_url,
    )
    .await;

    if suffix.is_empty() {
        if let Ok(ref r) = result {
            if r.status().as_u16() == 458 || r.status().as_u16() == 401 || r.status().as_u16() == 403 {
                return refresh_and_retry(&st, &title, &suffix, &scheme, &host)
                    .await
                    .unwrap_or_else(|_| StatusCode::SERVICE_UNAVAILABLE.into_response());
            }
        }
    }

    match result {
        Ok(r) => r,
        Err(e) => {
            tracing::error!("HLS proxy failed for {title}: {e}");
            StatusCode::SERVICE_UNAVAILABLE.into_response()
        }
    }
}

async fn epg_handler(State(st): State<HlsState>) -> Response {
    let portal_url = {
        let client = st.portal_client.read().await;
        client.base_url.clone()
    };
    let epg_url = format!("{}?type=itv&action=get_epg_info&period=5&JsHttpRequest=1-xml", portal_url);
    let current_token = st.token.read().await.clone();
    let req = crate::mag::apply_mag_headers(
        st.stream_client.get(&epg_url),
        &current_token,
        &st.serial_number,
        &st.mac,
        &st.timezone,
        &st.model,
    );
    match req.send().await {
        Ok(resp) => {
            let status = resp.status();
            let text = resp.text().await.unwrap_or_default();
            Response::builder()
                .status(status)
                .header("Content-Type", "application/json; charset=utf-8")
                .body(Body::from(text))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
        }
        Err(_) => StatusCode::BAD_GATEWAY.into_response(),
    }
}

async fn refresh_and_retry(
    st: &HlsState,
    title: &str,
    suffix: &str,
    scheme: &str,
    host: &str,
) -> Result<Response, Box<dyn std::error::Error + Send + Sync>> {
    let (fresh_channels, fresh_token) = {
        let mut client = st.portal_client.write().await;
        let _ = client.authenticate().await;
        let ch = client.get_channels().await?;
        (ch, client.token.clone())
    };
    *st.token.write().await = fresh_token.clone();

    let Some(matching) = fresh_channels.iter().find(|c| c.title == title) else {
        return Err("Channel not found after refresh".into());
    };
    let new_cmd = matching.cmd.clone();
    let new_url = {
        let client = st.portal_client.read().await;
        client.create_link(&new_cmd).await.unwrap_or_else(|_| matching.stream_url().to_string())
    };

    let target = if suffix.is_empty() {
        new_url
    } else {
        format!("{}{}", get_hls_root_for_url(&new_url), suffix)
    };

    let portal_base_url = st.portal_client.read().await.base_url.clone();
    proxy_request(
        &target,
        scheme,
        host,
        title,
        &new_cmd,
        !suffix.is_empty(),
        &fresh_token,
        &st.serial_number,
        &st.mac,
        &st.timezone,
        &st.model,
        &st.stream_client,
        &portal_base_url,
    )
    .await
}

fn get_hls_root_for_url(url: &str) -> String {
    if let Ok(parsed) = url::Url::parse(url) {
        if let Ok(joined) = parsed.join("./") {
            return joined.to_string();
        }
    }
    match url.rfind('/') {
        Some(pos) => url[..=pos].to_string(),
        None => format!("{url}/"),
    }
}

async fn proxy_request(
    url: &str,
    scheme: &str,
    host: &str,
    title: &str,
    _cmd: &str,
    _is_suffix: bool,
    token: &str,
    serial_number: &str,
    mac: &str,
    timezone: &str,
    model: &str,
    shared_client: &reqwest::Client,
    portal_base_url: &str,
) -> Result<Response, Box<dyn std::error::Error + Send + Sync>> {
    let parsed_url = url::Url::parse(url)?;
    let stream_host = parsed_url.host_str().unwrap_or("").to_string();
    let stream_port = parsed_url.port_or_known_default().unwrap_or(443);
    let eur_ips = dns::resolve_european(&stream_host).await;

    let portal_host_lower = url::Url::parse(portal_base_url)
        .ok()
        .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase()))
        .unwrap_or_default();

    let pinned;
    let client_ref: &reqwest::Client = if !eur_ips.is_empty() {
        pinned = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(12))
            .http1_only()
            .pool_idle_timeout(Duration::from_secs(45))
            .redirect(reqwest::redirect::Policy::none())
            .resolve(&stream_host, SocketAddr::new(eur_ips[0], stream_port))
            .build()?;
        &pinned
    } else {
        shared_client
    };

    let initial_host_lower = parsed_url.host_str().unwrap_or("").to_ascii_lowercase();
    let mut current_url = url.to_string();
    let max_redirects = 20;
    for hop in 0..=max_redirects {
        let cur_parsed = url::Url::parse(&current_url).ok();
        let cur_host_lower = cur_parsed
            .as_ref()
            .and_then(|u| u.host_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        let is_same_origin = cur_host_lower == initial_host_lower
            || (!portal_host_lower.is_empty() && cur_host_lower == portal_host_lower);

        let mut req = client_ref
            .get(&current_url)
            .header("Accept-Encoding", "identity");

        if is_same_origin {
            req = crate::mag::apply_mag_headers(
                req,
                token,
                serial_number,
                mac,
                timezone,
                model,
            );
            if let Some(ref cp) = cur_parsed {
                let scheme_str = cp.scheme();
                let port_suffix = cp.port().map(|p| format!(":{p}")).unwrap_or_default();
                let origin = format!("{scheme_str}://{cur_host_lower}{port_suffix}");
                req = req
                    .header("Referer", format!("{origin}/"))
                    .header("Origin", origin);
            }
        } else {
            req = req
                .header("User-Agent", crate::mag::mag_user_agent(model))
                .header("Accept", "*/*");
        }

        // Enforce 35s ResponseHeaderTimeout only (never limit total body stream lifetime)
        let resp = tokio::time::timeout(Duration::from_secs(35), req.send())
            .await
            .map_err(|_| "Response header timeout (35s)")??;
        let status = resp.status();

        if status.is_redirection() && hop < max_redirects {
            if let Some(location) = resp.headers().get(reqwest::header::LOCATION) {
                let dest = location.to_str()?.to_string();
                current_url = url::Url::parse(&current_url)?
                    .join(&dest)
                    .map(|u| u.to_string())
                    .unwrap_or(dest);
                continue;
            }
        }

        let upstream_headers = resp.headers().clone();
        let content_type = upstream_headers
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string();
        let ct_lower = content_type.to_lowercase();
        let is_m3u8 = ct_lower.contains("mpegurl")
            || ct_lower.contains("x-mpegurl")
            || current_url.to_lowercase().contains(".m3u8");

        if is_m3u8 {
            let bytes = resp.bytes().await?;
            let body_str = String::from_utf8_lossy(&bytes);
            if body_str.contains("#EXTM3U") {
                let rewritten = rewrite_m3u8(&body_str, &current_url, scheme, host, title);
                let mut response = Response::builder()
                    .status(status)
                    .header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                    .body(Body::from(rewritten))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
                if let Ok(v) = "*".parse() {
                    response.headers_mut().insert("Access-Control-Allow-Origin", v);
                }
                return Ok(response);
            }
            let mut response = Response::builder()
                .status(status)
                .header(
                    "Content-Type",
                    if content_type.is_empty() { "video/mp2t" } else { &content_type },
                )
                .body(Body::from(bytes.to_vec()))
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
            if let Ok(v) = "*".parse() {
                response.headers_mut().insert("Access-Control-Allow-Origin", v);
            }
            return Ok(response);
        }

        // Stream non-m3u8 binary responses chunk-by-chunk (NEVER buffer live MPEG-TS into RAM!)
        let stream = resp
            .bytes_stream()
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e));
        let mut response = Response::builder()
            .status(status)
            .header(
                "Content-Type",
                if content_type.is_empty() { "video/mp2t" } else { &content_type },
            )
            .body(Body::from_stream(stream))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
        for (key, val) in upstream_headers.iter() {
            let ks = key.as_str().to_lowercase();
            match ks.as_str() {
                "host"
                | "connection"
                | "transfer-encoding"
                | "keep-alive"
                | "te"
                | "trailer"
                | "upgrade"
                | "proxy-authorization"
                | "proxy-authenticate"
                | "content-type"
                | "content-encoding"
                | "access-control-allow-origin" => continue,
                _ => {
                    response.headers_mut().insert(key, val.clone());
                }
            }
        }
        if let Ok(v) = "*".parse() {
            response.headers_mut().insert("Access-Control-Allow-Origin", v);
        }
        return Ok(response);
    }

    Err("Too many redirects".into())
}

fn rewrite_m3u8(content: &str, base_url: &str, scheme: &str, host: &str, title: &str) -> String {
    let prefix = format!("{}://{}/{}", scheme, host, url_encode(title));
    let parsed_base = url::Url::parse(base_url).ok();
    let mut out = String::with_capacity(content.len() + 256);

    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            out.push('\n');
            continue;
        }
        if trimmed.starts_with('#') {
            if let Some(start) = trimmed.find("URI=\"") {
                if let Some(end) = trimmed[start + 5..].find('"') {
                    let raw_uri = &trimmed[start + 5..start + 5 + end];
                    let abs = parsed_base
                        .as_ref()
                        .and_then(|b| b.join(raw_uri).ok())
                        .map(|u| u.to_string())
                        .unwrap_or_else(|| raw_uri.to_string());
                    let enc = URL_SAFE_NO_PAD.encode(abs.as_bytes());
                    out.push_str(&format!(
                        "{}URI=\"{}/u/{}\"{}\n",
                        &trimmed[..start],
                        prefix,
                        enc,
                        &trimmed[start + 5 + end + 1..]
                    ));
                    continue;
                }
            }
            out.push_str(trimmed);
            out.push('\n');
        } else {
            let abs = parsed_base
                .as_ref()
                .and_then(|b| b.join(trimmed).ok())
                .map(|u| u.to_string())
                .unwrap_or_else(|| trimmed.to_string());
            let enc = URL_SAFE_NO_PAD.encode(abs.as_bytes());
            out.push_str(&format!("{}/u/{}\n", prefix, enc));
        }
    }
    out
}

fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

fn url_decode(s: &str) -> String {
    let mut bytes: Vec<u8> = Vec::with_capacity(s.len());
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        if c == '%' {
            let hex: String = chars.by_ref().take(2).collect();
            if let Ok(byte) = u8::from_str_radix(&hex, 16) {
                bytes.push(byte);
            } else {
                bytes.push(b'%');
                bytes.extend_from_slice(hex.as_bytes());
            }
        } else if c == '+' {
            bytes.push(b' ');
        } else {
            let mut buf = [0u8; 4];
            bytes.extend_from_slice(c.encode_utf8(&mut buf).as_bytes());
        }
    }
    String::from_utf8_lossy(&bytes).into_owned()
}

fn scheme_from_request(req: &Request<Body>) -> String {
    if let Some(proto) = req.headers().get("X-Forwarded-Proto") {
        if let Ok(v) = proto.to_str() {
            return v.split(',').next().unwrap_or("http").trim().to_string();
        }
    }
    "http".to_string()
}

fn host_from_request(req: &Request<Body>) -> String {
    if let Some(h) = req.headers().get("X-Forwarded-Host") {
        if let Ok(v) = h.to_str() {
            return v.split(',').next().unwrap_or("").trim().to_string();
        }
    }
    if let Some(h) = req.headers().get("Host") {
        if let Ok(v) = h.to_str() {
            return v.to_string();
        }
    }
    "127.0.0.1".to_string()
}
