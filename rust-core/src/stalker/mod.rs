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
        if !self.token.is_empty() {
            if let Ok(v) = HeaderValue::from_str(&format!("Bearer {}", self.token)) {
                h.insert(AUTHORIZATION, v);
            }
        }
        let tz = if self.timezone.trim().is_empty() { "UTC" } else { self.timezone.trim() };
        let cookie = format!(
            "PHPSESSID=null; sn={}; mac={}; stb_lang=en; timezone={};",
            urlencoding(&self.serial_number),
            urlencoding(&self.mac),
            urlencoding(tz),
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
        let url = format!(
            "{}?type=stb&action=get_profile&JsHttpRequest=1-xml&hd=1&sn={}&stb_type={}&device_id={}&device_id2={}&auth_second_step=1",
            self.base_url,
            urlencoding(&self.serial_number),
            urlencoding(&self.model),
            urlencoding(&self.device_id),
            urlencoding(&self.device_id2)
        );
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
        let encoded_cmd: String = cmd
            .split_whitespace()
            .map(urlencoding)
            .collect::<Vec<_>>()
            .join("%20");
        let url = format!(
            "{}?action=create_link&type=itv&cmd={}&JsHttpRequest=1-xml",
            self.base_url, encoded_cmd
        );
        let resp = self.client.get(&url).headers(self.headers()).send().await?;
        let text = resp.text().await?;
        let parsed: serde_json::Value = serde_json::from_str(&text)?;
        let raw_cmd = parsed["js"]["cmd"]
            .as_str()
            .or_else(|| parsed["js"]["url"].as_str())
            .unwrap_or("")
            .trim();
        if raw_cmd.is_empty() {
            return Err("Empty create_link cmd".into());
        }
        let link = raw_cmd.split_whitespace().last().unwrap_or("").trim().to_string();
        if link.is_empty() {
            return Err("Invalid create_link URL".into());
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

pub fn repair_play_endpoint_url(
    raw_url: &str,
    mac: &str,
    fallback_stream_id: &str,
    prefer_m3u8: bool,
) -> String {
    let Ok(mut parsed) = url::Url::parse(raw_url.trim()) else {
        return raw_url.trim().to_string();
    };
    let path_lower = parsed.path().to_ascii_lowercase();
    let is_play_php = path_lower.contains("/play/live.php") || path_lower.contains("/play/movie.php");
    if !is_play_php {
        return parsed.to_string();
    }

    let existing: Vec<(String, String)> = parsed
        .query_pairs()
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    if existing.is_empty() {
        return parsed.to_string();
    }

    let mut rebuilt: Vec<(String, String)> = Vec::with_capacity(existing.len());
    for (k, v) in existing {
        let lower_k = k.to_ascii_lowercase();
        let next_v = match lower_k.as_str() {
            "mac" if v.trim().is_empty() && !mac.trim().is_empty() => mac.trim().to_string(),
            "stream" if v.trim().is_empty() && !fallback_stream_id.trim().is_empty() => {
                fallback_stream_id.trim().to_string()
            }
            "extension" if prefer_m3u8 && (v.trim().is_empty() || v.eq_ignore_ascii_case("ts")) => {
                "m3u8".to_string()
            }
            _ => v,
        };
        rebuilt.push((k, next_v));
    }

    {
        let mut qp = parsed.query_pairs_mut();
        qp.clear();
        for (k, v) in &rebuilt {
            qp.append_pair(k, v);
        }
    }
    parsed.to_string()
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
