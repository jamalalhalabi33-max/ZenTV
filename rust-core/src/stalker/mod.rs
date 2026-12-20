use serde::{Deserialize, Serialize};
use std::net::SocketAddr;
use crate::dns;

pub struct WatchdogClient {
    pub base_url: String,
    pub token: String,
    pub serial_number: String,
    pub mac: String,
    pub timezone: String,
    pub model: String,
    client: reqwest::Client,
}

impl WatchdogClient {
    pub async fn watchdog_update(&self) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let url = format!(
            "{}?action=get_events&event_active_id=0&init=0&type=watchdog&cur_play_type=1&JsHttpRequest=1-xml",
            self.base_url
        );
        let req = crate::mag::apply_mag_headers(
            self.client.get(&url),
            &self.token,
            &self.serial_number,
            &self.mac,
            &self.timezone,
            &self.model,
        );
        let resp = req.send().await?;
        let _ = resp.text().await?;
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Channel {
    pub title: String,
    pub cmd: String,
    pub logo: String,
    pub genre_id: String,
    pub genre: String,
    pub cmd_id: String,
    pub cmd_ch_id: String,
}

impl Channel {
    pub fn stream_url(&self) -> &str {
        if let Some(rest) = self.cmd.strip_prefix("ffmpeg ") {
            rest.trim()
        } else if let Some(rest) = self.cmd.strip_prefix("ffrt ") {
            rest.trim()
        } else {
            self.cmd.trim()
        }
    }
}

#[derive(Debug, Clone)]
pub struct PortalClient {
    pub base_url: String,
    pub mac: String,
    pub username: String,
    pub password: String,
    pub serial_number: String,
    pub device_id: String,
    pub device_id2: String,
    #[allow(dead_code)]
    pub signature: String,
    pub model: String,
    pub timezone: String,
    pub token: String,
    pub device_id_auth: bool,
    pub client: reqwest::Client,
}

impl PortalClient {
    pub fn new(
        base_url: String,
        mac: String,
        username: String,
        password: String,
        serial_number: String,
        device_id: String,
        device_id2: String,
        signature: String,
        model: String,
        timezone: String,
        device_id_auth: bool,
    ) -> Self {
        let client = reqwest::Client::builder()
            .connect_timeout(std::time::Duration::from_secs(8))
            .timeout(std::time::Duration::from_secs(30))
            .user_agent(crate::mag::mag_user_agent(&model))
            .danger_accept_invalid_certs(false)
            .build()
            .unwrap_or_default();
        Self {
            base_url,
            mac,
            username,
            password,
            serial_number,
            device_id,
            device_id2,
            signature,
            model,
            timezone,
            device_id_auth,
            token: String::new(),
            client,
        }
    }

    pub async fn resolve_eu_dns(&mut self) {
        let parsed = match url::Url::parse(&self.base_url) {
            Ok(u) => u,
            Err(_) => return,
        };
        let host = parsed.host_str().unwrap_or("").to_string();
        let port = parsed.port_or_known_default().unwrap_or(443);
        let ips = dns::resolve_european(&host).await;
        let mut builder = reqwest::Client::builder()
            .connect_timeout(std::time::Duration::from_secs(8))
            .timeout(std::time::Duration::from_secs(30))
            .user_agent(crate::mag::mag_user_agent(&self.model))
            .danger_accept_invalid_certs(false);
        if !ips.is_empty() {
            builder = builder.resolve(&host, SocketAddr::new(ips[0], port));
        }
        if let Ok(client) = builder.build() {
            self.client = client;
        }
    }

    fn headers(&self) -> reqwest::header::HeaderMap {
        use reqwest::header::*;
        let mut h = HeaderMap::new();
        h.insert(ACCEPT, HeaderValue::from_static("*/*"));
        h.insert("Accept-Language", HeaderValue::from_static("en-US,en;q=0.9"));
        h.insert("Cache-Control", HeaderValue::from_static("no-cache"));
        h.insert("Pragma", HeaderValue::from_static("no-cache"));
        if let Ok(v) = HeaderValue::from_str(&format!("Model: {}; Link: Ethernet", self.model)) {
            h.insert("X-User-Agent", v);
        }
        let referer_base = self
            .base_url
            .split("/server/load.php")
            .next()
            .unwrap_or(&self.base_url)
            .split("/portal.php")
            .next()
            .unwrap_or(&self.base_url)
            .trim_end_matches('/');
        if !referer_base.is_empty() {
            if let Ok(v) = HeaderValue::from_str(&format!("{referer_base}/c/")) {
                h.insert(REFERER, v);
            }
        }
        if !self.token.is_empty() {
            if let Ok(v) = HeaderValue::from_str(&format!("Bearer {}", self.token)) {
                h.insert(AUTHORIZATION, v);
            }
        }
        let tz = if self.timezone.trim().is_empty() { "UTC" } else { self.timezone.trim() };
        let cookie = format!(
            "mac={}; stb_lang=en; timezone={}",
            self.mac.trim(),
            tz,
        );
        if let Ok(v) = HeaderValue::from_str(&cookie) {
            h.insert(COOKIE, v);
        }
        h
    }

    pub async fn handshake(&mut self) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let url = format!(
            "{}?type=stb&action=handshake&token={}&JsHttpRequest=1-xml",
            self.base_url, urlencoding(&self.token)
        );
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        #[derive(Deserialize)]
        struct HandshakeResp {
            js: std::collections::HashMap<String, serde_json::Value>,
        }
        let parsed: HandshakeResp = serde_json::from_str(&text)?;
        if let Some(tok) = parsed.js.get("token").and_then(|v| v.as_str()) {
            if !tok.is_empty() {
                self.token = tok.to_string();
            }
        }
        Ok(())
    }

    pub async fn authenticate(&mut self) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        if self.device_id_auth && !self.device_id.is_empty() {
            if let Ok(name) = self.authenticate_device_id().await {
                return Ok(name);
            }
        }
        self.handshake().await?;
        let url = format!(
            "{}?type=stb&action=get_profile&JsHttpRequest=1-xml&hd=1&sn={}&stb_type={}",
            self.base_url,
            urlencoding(&self.serial_number),
            urlencoding(&self.model)
        );
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        if let Ok(val) = serde_json::from_str::<serde_json::Value>(&text) {
            if let Some(tok) = val["js"]["token"].as_str().filter(|s| !s.is_empty()) {
                self.token = tok.to_string();
            }
            if let Some(fname) = val["js"]["fname"].as_str() {
                return Ok(fname.to_string());
            }
        }
        Ok("User".to_string())
    }

    async fn authenticate_device_id(&mut self) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        self.handshake().await?;
        let mut url = format!(
            "{}?type=stb&action=get_profile&JsHttpRequest=1-xml&hd=1&sn={}&stb_type={}&device_id={}&device_id2={}&auth_second_step=1",
            self.base_url,
            urlencoding(&self.serial_number),
            urlencoding(&self.model),
            urlencoding(&self.device_id),
            urlencoding(&self.device_id2)
        );
        if !self.signature.trim().is_empty() {
            url.push_str(&format!("&signature={}", urlencoding(self.signature.trim())));
        }
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        #[derive(Deserialize)]
        struct ProfileJs {
            id: serde_json::Value,
            #[serde(default)]
            fname: String,
            #[serde(default)]
            token: Option<String>,
        }
        #[derive(Deserialize)]
        struct ProfileResp {
            js: ProfileJs,
        }
        let parsed: ProfileResp = serde_json::from_str(&text)?;
        if let Some(tok) = parsed.js.token.as_deref().filter(|s| !s.is_empty()) {
            self.token = tok.to_string();
        }
        match &parsed.js.id {
            serde_json::Value::String(s) if !s.is_empty() => Ok(parsed.js.fname),
            serde_json::Value::Number(n) if !n.to_string().is_empty() => Ok(parsed.js.fname),
            _ => Err("Device ID auth failed".into()),
        }
    }

    pub async fn get_channels(&self) -> Result<Vec<Channel>, Box<dyn std::error::Error + Send + Sync>> {
        let url = format!("{}?type=itv&action=get_all_channels&JsHttpRequest=1-xml", self.base_url);
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        let genres = self.get_genres().await.unwrap_or_default();

        #[derive(Deserialize)]
        struct ChJs {
            data: Vec<ChData>,
        }
        #[derive(Deserialize)]
        struct ChData {
            name: String,
            cmd: String,
            logo: Option<String>,
            tv_genre_id: Option<String>,
            cmds: Option<Vec<CmdData>>,
        }
        #[derive(Deserialize)]
        struct CmdData {
            id: Option<String>,
            ch_id: Option<String>,
        }
        #[derive(Deserialize)]
        struct Wrapper {
            js: serde_json::Value,
        }
        let parsed: Wrapper = serde_json::from_str(&text)?;
        let js_val = parsed.js;
        if js_val.is_null() || js_val.is_array() {
            return Err("No channel data returned".into());
        }
        let payload: ChJs = serde_json::from_value(js_val)?;
        let channels = payload
            .data
            .into_iter()
            .map(|d| {
                let (cmd_id, cmd_ch_id) = match d.cmds.as_ref().and_then(|c| c.first()) {
                    Some(cmd) => (
                        cmd.id.clone().unwrap_or_default(),
                        cmd.ch_id.clone().unwrap_or_default(),
                    ),
                    None => (String::new(), String::new()),
                };
                let gid = d.tv_genre_id.clone().unwrap_or_default();
                let genre_name = genres.get(&gid).cloned().unwrap_or_else(|| "Other".to_string());
                Channel {
                    title: d.name,
                    cmd: d.cmd,
                    logo: d.logo.unwrap_or_default(),
                    genre_id: gid,
                    genre: genre_name,
                    cmd_id,
                    cmd_ch_id,
                }
            })
            .collect();
        Ok(channels)
    }

    async fn get_genres(&self) -> Result<std::collections::HashMap<String, String>, Box<dyn std::error::Error + Send + Sync>> {
        let url = format!("{}?action=get_genres&type=itv&JsHttpRequest=1-xml", self.base_url);
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        #[derive(Deserialize)]
        struct GenreItem {
            id: String,
            title: String,
        }
        #[derive(Deserialize)]
        struct GenreResp {
            js: Vec<GenreItem>,
        }
        let parsed: GenreResp = serde_json::from_str(&text)?;
        Ok(parsed.js.into_iter().map(|g| (g.id, g.title)).collect())
    }

    pub async fn get_vod_categories(&self) -> Result<Vec<serde_json::Value>, Box<dyn std::error::Error + Send + Sync>> {
        self.get_categories("vod").await
    }

    pub async fn get_series_categories(&self) -> Result<Vec<serde_json::Value>, Box<dyn std::error::Error + Send + Sync>> {
        self.get_categories("series").await
    }

    async fn get_categories(&self, media_type: &str) -> Result<Vec<serde_json::Value>, Box<dyn std::error::Error + Send + Sync>> {
        let url = format!("{}?action=get_categories&type={}&JsHttpRequest=1-xml", self.base_url, media_type);
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        #[derive(Deserialize)]
        struct CatResp {
            js: Vec<serde_json::Value>,
        }
        let parsed: CatResp = serde_json::from_str(&text)?;
        Ok(parsed.js)
    }

    pub async fn create_link(&self, cmd: &str) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        self.create_link_with_options(cmd, "", "undefined").await
    }

    pub async fn create_link_with_options(
        &self,
        cmd: &str,
        ch_id: &str,
        forced_storage: &str,
    ) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        let encoded_cmd = urlencoding(cmd.trim());
        let storage = if forced_storage.trim().is_empty() {
            "undefined"
        } else {
            forced_storage.trim()
        };
        let mut url = format!(
            "{}?type=itv&action=create_link&cmd={}&forced_storage={}&disable_ad=0&download=0",
            self.base_url, encoded_cmd, urlencoding(storage)
        );
        if !ch_id.trim().is_empty() {
            url.push_str(&format!("&ch_id={}", urlencoding(ch_id.trim())));
        }
        url.push_str("&JsHttpRequest=1-xml");

        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        let parsed: serde_json::Value = serde_json::from_str(&text)?;
        let js_val = &parsed["js"];
        let raw_cmd = if let Some(s) = js_val.as_str() {
            s
        } else {
            js_val["cmd"]
                .as_str()
                .or_else(|| js_val["url"].as_str())
                .or_else(|| js_val["stream_url"].as_str())
                .or_else(|| js_val["link"].as_str())
                .or_else(|| parsed["cmd"].as_str())
                .or_else(|| parsed["url"].as_str())
                .unwrap_or("")
        }
        .trim();
        if raw_cmd.is_empty() {
            return Err("Empty create_link cmd".into());
        }
        let cleaned = clean_create_link_cmd(raw_cmd);
        if cleaned.is_empty() {
            return Err("Invalid create_link URL".into());
        }
        let mut link = if cleaned.starts_with('/') {
            if let Ok(base) = url::Url::parse(&self.base_url) {
                let port_suffix = base.port().map(|p| format!(":{p}")).unwrap_or_default();
                let host = base.host_str().unwrap_or("");
                if !host.is_empty() {
                    format!("{}://{host}{port_suffix}{cleaned}", base.scheme())
                } else {
                    cleaned
                }
            } else {
                cleaned
            }
        } else {
            cleaned
        };
        let play_token = js_val["play_token"]
            .as_str()
            .or_else(|| parsed["play_token"].as_str())
            .unwrap_or("")
            .trim();
        if !play_token.is_empty() && !link.to_ascii_lowercase().contains("play_token=") {
            let sep = if link.contains('?') { '&' } else { '?' };
            link.push(sep);
            link.push_str(&format!("play_token={play_token}"));
        }
        Ok(link)
    }

    pub async fn create_link_with_retry(&self, cmd: &str, max_retries: u32) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        let mut last_err = String::new();
        for attempt in 0..max_retries {
            match self.create_link(cmd).await {
                Ok(link) => return Ok(link),
                Err(e) => {
                    last_err = e.to_string();
                    tracing::warn!("create_link attempt {} failed: {}", attempt + 1, last_err);
                    tokio::time::sleep(std::time::Duration::from_millis(400u64 << attempt.min(3))).await;
                }
            }
        }
        Err(format!("create_link failed after {max_retries} retries: {last_err}").into())
    }

    pub async fn watchdog_update(&self) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let url = format!(
            "{}?action=get_events&event_active_id=0&init=0&type=watchdog&cur_play_type=1&JsHttpRequest=1-xml",
            self.base_url
        );
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let _ = resp.text().await?;
        Ok(())
    }

    pub fn clone_for_watchdog(&self) -> WatchdogClient {
        WatchdogClient {
            base_url: self.base_url.clone(),
            token: self.token.clone(),
            serial_number: self.serial_number.clone(),
            mac: self.mac.clone(),
            timezone: self.timezone.clone(),
            model: self.model.clone(),
            client: self.client.clone(),
        }
    }

    #[allow(dead_code)]
    pub fn logo_url(&self, logo_path: &str) -> String {
        if logo_path.is_empty() {
            return String::new();
        }
        let base = self.base_url.trim_end_matches('/');
        match base.rfind('/') {
            Some(pos) => format!("{}misc/logos/320/{logo_path}", &base[..=pos]),
            None => format!("{}/misc/logos/320/{logo_path}", base),
        }
    }
}

fn clean_create_link_cmd(raw: &str) -> String {
    let mut s = raw
        .trim()
        .trim_matches('"')
        .trim_matches('\'')
        .replace("\\/", "/")
        .replace("&amp;", "&");
    for prefix in ["ffmpeg ", "ffrt ", "ffrt2 ", "ffrt3 ", "ffrt4 ", "auto "] {
        if matches!(s.get(..prefix.len()), Some(p) if p.eq_ignore_ascii_case(prefix)) {
            s = s[prefix.len()..].trim_start().to_string();
        }
    }
    if let Some(pos) = s.find("http://").or_else(|| s.find("https://")) {
        let tail = s[pos..].trim();
        return tail.split_whitespace().next().unwrap_or(tail).to_string();
    }
    s.trim().to_string()
}

pub fn repair_play_endpoint_url(
    raw_url: &str,
    mac: &str,
    fallback_stream_id: &str,
    prefer_m3u8: bool,
) -> String {
    let trimmed = raw_url.trim();
    let lower = trimmed.to_ascii_lowercase();
    let is_play_php = lower.contains("/play/live.php")
        || lower.contains("/play/movie.php")
        || lower.contains("/play/series.php")
        || (lower.contains("/play/") && lower.contains(".php"));
    if !is_play_php {
        return trimmed.to_string();
    }

    let (without_frag, frag) = match trimmed.find('#') {
        Some(idx) => (&trimmed[..idx], &trimmed[idx..]),
        None => (trimmed, ""),
    };
    let (base, raw_query) = match without_frag.find('?') {
        Some(idx) => (&without_frag[..idx], &without_frag[idx + 1..]),
        None => (without_frag, ""),
    };
    if raw_query.is_empty() {
        return trimmed.to_string();
    }

    let mut pairs: Vec<(String, String)> = Vec::new();
    for pair in raw_query.split('&') {
        if pair.trim().is_empty() {
            continue;
        }
        if let Some(eq) = pair.find('=') {
            let k = pair[..eq].trim().to_string();
            let v = pair[eq + 1..].trim().to_string();
            if !k.is_empty() {
                pairs.push((k, v));
            }
        } else {
            pairs.push((pair.trim().to_string(), String::new()));
        }
    }

    let base_lower = base.to_ascii_lowercase();
    let is_live_play = base_lower.contains("/play/live.php");
    let clean_mac = mac.trim();
    let clean_stream_id = fallback_stream_id.trim();

    let mut rebuilt: Vec<(String, String)> = Vec::with_capacity(pairs.len());
    for (k, v) in pairs {
        let lower_k = k.to_ascii_lowercase();
        let next_v = match lower_k.as_str() {
            "mac" if !clean_mac.is_empty()
                && (v.trim().is_empty() || v.to_ascii_lowercase().contains("%3a")) =>
            {
                clean_mac.to_string()
            }
            "stream" if v.trim().is_empty() && !clean_stream_id.is_empty() => {
                clean_stream_id.to_string()
            }
            "extension" if is_live_play => {
                let ext_l = v.trim().to_ascii_lowercase();
                if ext_l.is_empty()
                    || ext_l == "null"
                    || ext_l == "undefined"
                    || ext_l == "hls"
                    || (ext_l == "m3u8" && !prefer_m3u8)
                {
                    if prefer_m3u8 { "m3u8".to_string() } else { "ts".to_string() }
                } else if ext_l == "ts" && prefer_m3u8 {
                    "m3u8".to_string()
                } else {
                    v
                }
            }
            _ => v,
        };
        rebuilt.push((k, next_v));
    }

    let query_str = rebuilt
        .into_iter()
        .map(|(k, v)| {
            if k.eq_ignore_ascii_case("mac") {
                format!("{k}={v}")
            } else {
                format!("{k}={}", v.replace(' ', "%20"))
            }
        })
        .collect::<Vec<_>>()
        .join("&");

    if query_str.is_empty() {
        format!("{base}{frag}")
    } else {
        format!("{base}?{query_str}{frag}")
    }
}

pub fn urlencoding(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 3);
    for &b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            b' ' => out.push_str("%20"),
            _ => {
                out.push('%');
                out.push_str(&format!("{:02X}", b));
            }
        }
    }
    out
}
