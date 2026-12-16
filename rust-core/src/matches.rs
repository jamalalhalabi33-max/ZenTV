use base64::engine::general_purpose::STANDARD as B64_STD;
use base64::Engine as _;
use chrono::{DateTime, Local, NaiveDateTime, NaiveTime, TimeZone};
use md5::{Digest, Md5};
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::fmt::Write as _;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::LazyLock;
use std::time::{SystemTime, UNIX_EPOCH};
use url::Url;

use crate::http_bridge;

pub const DEFAULT_BASE_URL: &str = "https://tvsiir.co/";
pub const DEFAULT_USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";

static RNG_STATE: AtomicU64 = AtomicU64::new(0x9E3779B97F4A7C15);

fn next_rand_u64() -> u64 {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(1);
    let mut x = RNG_STATE.fetch_add(0x9E3779B97F4A7C15, Ordering::Relaxed) ^ now;
    x ^= x >> 12;
    x ^= x << 25;
    x ^= x >> 27;
    x.wrapping_mul(0x2545F4914F6CDD1D)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SportMatchDto {
    pub id: String,
    pub external_match_id: String,
    pub home_name: String,
    pub away_name: String,
    pub home_logo: String,
    pub away_logo: String,
    pub home_score: Option<String>,
    pub away_score: Option<String>,
    pub raw_time_text: String,
    pub start_epoch_ms: i64,
    pub local_time_text: String,
    pub status: String,
    pub watch_url: String,
    pub stop_epoch_ms: i64,
    pub bein_channel_number: i32,
    pub channel_label: String,
    pub league_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MatchServerDto {
    pub name: String,
    pub stream_url: String,
    pub fallback_urls: Vec<String>,
    pub referer: String,
    pub origin: String,
    pub is_hls: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MatchStreamResultDto {
    pub servers: Vec<MatchServerDto>,
    pub watch_url: String,
    pub error_message: Option<String>,
}

static RE_WHITESPACE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").unwrap());
static RE_HTML_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"<[^>]*>").unwrap());
static RE_MATCH_HEADER: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"<div class="AY_Match([^"]*)"([^>]*)>"#).unwrap());
static RE_ATTR_ID: LazyLock<Regex> = LazyLock::new(|| Regex::new(r#"id="([^"]+)""#).unwrap());
static RE_ATTR_DATA_START: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"data-start="([^"]+)""#).unwrap());
static RE_TM1_BLOCK: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<div class=['"]MT_Team TM1['"]>(.*?)<div class=["']MT_Data["']>"#).unwrap()
});
static RE_TM2_BLOCK: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<div class=['"]MT_Team TM2['"]>(.*?)(?:<div class=["']MT_Info["']|<a\s+href=)"#)
        .unwrap()
});
static RE_DATA_BLOCK: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<div class=["']MT_Data["']>(.*?)<div class=['"]MT_Team TM2['"]>"#).unwrap()
});
static RE_MT_STAT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)<div class=['"]MT_Stat['"]>(.*?)</div>"#).unwrap());
static RE_RS_GOALS: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)<span class=["']RS-goals["']>(.*?)</span>"#).unwrap());
static RE_IMG_DATA_SRC: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)<img[^>]+?data-src=["']([^"']+)["']"#).unwrap());
static RE_IMG_SRC: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)<img[^>]+?src=["']([^"']+)["']"#).unwrap());
static RE_IMG_ANY: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)<img[^>]+?(?:data-src|src)=["']([^"']+)["']"#).unwrap());
static RE_TEAM_NAME: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)<div class=['"]TM_Name['"]>(.*?)</div>"#).unwrap());
static RE_TIME_DATA_START: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"<span class=['"]MT_Time['"][^>]*data-start=["']([^"']+)["']"#).unwrap());
static RE_TIME_TEXT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)<span class=['"]MT_Time['"][^>]*>(.*?)</span>"#).unwrap());
static RE_WATCH_HREF: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<a\s+href=["']([^"']+)["']([^>]*)>\s*<div class=['"]MT_Mask['"]>"#).unwrap()
});
static RE_QUERY_MATCH_ID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"[?&](?:m|match)=(\d+)").unwrap());
static RE_PATH_MATCH_ID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"/(\d+)/?(?:\?.*)?$").unwrap());

static RE_PLAYER_HOST: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"var\s+PLAYER_HOST\s*=\s*['"]([^'"]+)['"]"#).unwrap());
static RE_PLAYER_PID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"var\s+pid\s*=\s*['"]([^'"]+)['"]"#).unwrap());
static RE_URL_PID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"[?&]p=([A-Za-z0-9]{1,32})").unwrap());
static RE_PATH_PREFIX: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"location\.replace\(\s*['"]https?://['"]\s*\+\s*PLAYER_HOST\s*\+\s*['"]([^'"]+)['"]"#)
        .unwrap()
});
static RE_PATH_MID: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"\+\s*pid\s*\+\s*['"]([^'"]+)['"]\s*(?:\+\s*encodeURIComponent|\))"#).unwrap()
});
static RE_PLAYER_SRC_EXPR: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"__playerSrc\s*=\s*['"]([^'"]+)['"]\s*\+\s*encodeURIComponent\([^)]+\)\s*\+\s*['"]([^'"]+)['"]"#)
        .unwrap()
});
static RE_PLAYER_SRC_DIRECT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"__playerSrc\s*=\s*['"](https?://[^'"]+)['"]"#).unwrap());
static RE_IFRAME_SRC: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)<iframe[^>]+src=["'](https?://[^"']+)["']"#).unwrap());
static RE_DIRECT_M3U8: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)(https?://[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?)"#).unwrap());
static RE_OBF_0X: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"var\s+_0x\s*=\s*["']([^"']+)["']"#).unwrap());
static RE_OBF_KEY: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"var\s+k\s*=\s*["']([^"']+)["']"#).unwrap());
static RE_OBF_SECRET: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"var\s+_e\s*=\s*["']([^"']+)["']"#).unwrap());
static RE_FLAG_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\[flag:[^\]]+\]").unwrap());
static RE_CFW_PREFIX: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(cfw\d+)/(.+)$").unwrap());

fn java_string_hash_code(s: &str) -> i32 {
    let mut h = 0i32;
    for u in s.encode_utf16() {
        h = h.wrapping_mul(31).wrapping_add(u as i32);
    }
    h
}

fn clean_html_text(raw: &str) -> String {
    if raw.is_empty() {
        return String::new();
    }
    let no_tags = RE_HTML_TAG.replace_all(raw, "");
    no_tags
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&#039;", "'")
        .replace("&quot;", "\"")
        .trim()
        .to_string()
}

pub fn extract_external_match_id(url: &str) -> Option<String> {
    if url.trim().is_empty() {
        return None;
    }
    if let Some(c) = RE_QUERY_MATCH_ID.captures(url) {
        return Some(c[1].to_string());
    }
    if let Some(c) = RE_PATH_MATCH_ID.captures(url) {
        return Some(c[1].to_string());
    }
    None
}

fn normalize_image_url(raw: &str, base_url: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else if trimmed.starts_with('/') {
        format!("{}{}", base_url.trim_end_matches('/'), trimmed)
    } else {
        trimmed.to_string()
    }
}

fn extract_logo_url(team_html: &str, base_url: &str) -> String {
    if team_html.trim().is_empty() {
        return String::new();
    }
    let data_src = RE_IMG_DATA_SRC
        .captures(team_html)
        .map(|c| c[1].trim().to_string())
        .unwrap_or_default();
    let src = RE_IMG_SRC
        .captures(team_html)
        .map(|c| c[1].trim().to_string())
        .unwrap_or_default();
    let raw = if !data_src.is_empty()
        && !data_src
            .as_bytes()
            .get(..14)
            .is_some_and(|b| b.eq_ignore_ascii_case(b"data:image/gif"))
    {
        data_src
    } else if !src.is_empty()
        && !src
            .as_bytes()
            .get(..14)
            .is_some_and(|b| b.eq_ignore_ascii_case(b"data:image/gif"))
    {
        src
    } else {
        RE_IMG_ANY
            .captures(team_html)
            .map(|c| c[1].trim().to_string())
            .unwrap_or_default()
    };
    normalize_image_url(&raw, base_url)
}

fn parse_iso_epoch_ms(raw_iso: &str) -> i64 {
    let clean = raw_iso.trim();
    if clean.is_empty() {
        return 0;
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(clean) {
        return dt.timestamp_millis();
    }
    for fmt in [
        "%Y-%m-%d %H:%M%:z",
        "%Y-%m-%d %H:%M:%S%:z",
        "%Y-%m-%d %H:%M%z",
        "%Y-%m-%d %H:%M:%S%z",
        "%Y-%m-%dT%H:%M:%S%z",
        "%Y-%m-%dT%H:%M:%S%.f%z",
    ] {
        if let Ok(dt) = DateTime::parse_from_str(clean, fmt) {
            return dt.timestamp_millis();
        }
    }
    for fmt in ["%Y-%m-%d %H:%M", "%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S"] {
        if let Ok(ndt) = NaiveDateTime::parse_from_str(clean, fmt) {
            if let Some(dt) = ndt.and_local_timezone(Local).earliest() {
                return dt.timestamp_millis();
            }
        }
    }
    0
}

fn format_local_time(epoch_ms: i64) -> String {
    DateTime::from_timestamp_millis(epoch_ms)
        .map(|utc| utc.with_timezone(&Local).format("%H:%M").to_string())
        .unwrap_or_default()
}

fn format_raw_time_24h(raw: &str) -> String {
    let clean = RE_WHITESPACE.replace_all(raw.trim(), " ").into_owned();
    if clean.is_empty() {
        return String::new();
    }
    for fmt in ["%I:%M %p", "%I:%M%p", "%H:%M"] {
        if let Ok(t) = NaiveTime::parse_from_str(&clean, fmt) {
            return t.format("%H:%M").to_string();
        }
    }
    clean
}

pub fn parse_today_matches(html: &str, base_url: &str) -> Vec<SportMatchDto> {
    if html.trim().is_empty() {
        return Vec::new();
    }
    let parts: Vec<&str> = html.split("<div class=\"AY_Match").collect();
    if parts.len() <= 1 {
        return Vec::new();
    }

    let mut matches = Vec::with_capacity(parts.len() - 1);
    let mut seen_ids = HashSet::with_capacity(parts.len());

    for (i, part) in parts.iter().enumerate().skip(1) {
        let prefix = part.split("<div class=\"AYa").next().unwrap_or(part);
        let block = format!("<div class=\"AY_Match{prefix}");
        if let Some(m) = parse_match_block(&block, i, base_url) {
            if seen_ids.insert(m.id.clone()) {
                matches.push(m);
            }
        }
    }
    matches
}

fn parse_match_block(block: &str, index_fallback: usize, base_url: &str) -> Option<SportMatchDto> {
    let header_caps = RE_MATCH_HEADER.captures(block);
    let class_str = header_caps
        .as_ref()
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().to_lowercase())
        .unwrap_or_default();
    let classes: HashSet<&str> = class_str.split_whitespace().collect();
    let attr_str = header_caps
        .as_ref()
        .and_then(|c| c.get(2))
        .map(|m| m.as_str())
        .unwrap_or("");

    let id_attr = RE_ATTR_ID
        .captures(attr_str)
        .map(|c| c[1].to_string())
        .unwrap_or_default();
    let block_start_attr = RE_ATTR_DATA_START
        .captures(attr_str)
        .map(|c| c[1].to_string())
        .unwrap_or_default();

    let tm1_html = RE_TM1_BLOCK
        .captures(block)
        .map(|c| c[1].to_string())
        .unwrap_or_default();
    let home_logo = extract_logo_url(&tm1_html, base_url);
    let home_name = clean_html_text(
        RE_TEAM_NAME
            .captures(&tm1_html)
            .map(|c| c.get(1).map_or("", |m| m.as_str()))
            .unwrap_or(""),
    );

    let tm2_html = RE_TM2_BLOCK
        .captures(block)
        .map(|c| c[1].to_string())
        .unwrap_or_default();
    let away_logo = extract_logo_url(&tm2_html, base_url);
    let away_name = clean_html_text(
        RE_TEAM_NAME
            .captures(&tm2_html)
            .map(|c| c.get(1).map_or("", |m| m.as_str()))
            .unwrap_or(""),
    );

    let data_html = RE_DATA_BLOCK
        .captures(block)
        .map(|c| c[1].to_string())
        .unwrap_or_default();
    let raw_stat = clean_html_text(
        RE_MT_STAT
            .captures(&data_html)
            .map(|c| c.get(1).map_or("", |m| m.as_str()))
            .unwrap_or(""),
    );
    let goals: Vec<String> = RE_RS_GOALS
        .captures_iter(&data_html)
        .map(|c| clean_html_text(&c[1]))
        .collect();
    let home_score = goals.first().filter(|s| !s.is_empty() && s.as_str() != "-").cloned();
    let away_score = goals.get(1).filter(|s| !s.is_empty() && s.as_str() != "-").cloned();

    let start_iso = RE_TIME_DATA_START
        .captures(&data_html)
        .map(|c| c[1].to_string())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or(block_start_attr);
    let raw_time_text = clean_html_text(
        RE_TIME_TEXT
            .captures(&data_html)
            .map(|c| c.get(1).map_or("", |m| m.as_str()))
            .unwrap_or(""),
    );

    let status = if classes.contains("finished")
        || classes.contains("ended")
        || raw_stat.contains("انتهت")
        || raw_stat.eq_ignore_ascii_case("FT")
        || raw_stat.contains("ملغاة")
    {
        "FINISHED"
    } else if classes.contains("not-started")
        || classes.contains("not_started")
        || raw_stat.contains("لم تبدأ")
    {
        "NOT_STARTED"
    } else if classes.contains("comming-soon")
        || classes.contains("coming-soon")
        || raw_stat.contains("قريباً")
        || raw_stat.contains("قريبا")
    {
        "COMING_SOON"
    } else if classes.contains("live") || classes.contains("started") {
        "LIVE"
    } else {
        "NOT_STARTED"
    };

    let mut watch_url = RE_WATCH_HREF
        .captures(block)
        .map(|c| c[1].trim().to_string())
        .unwrap_or_default();
    if !watch_url.is_empty()
        && !watch_url
            .as_bytes()
            .get(..4)
            .is_some_and(|b| b.eq_ignore_ascii_case(b"http"))
    {
        watch_url = format!(
            "{}/{}",
            base_url.trim_end_matches('/'),
            watch_url.trim_start_matches('/')
        );
    }

    if watch_url.trim().is_empty()
        || (home_logo.trim().is_empty()
            && away_logo.trim().is_empty()
            && home_name.trim().is_empty())
    {
        return None;
    }

    let external_id = extract_external_match_id(&watch_url).unwrap_or_default();
    let stable_id = if !id_attr.trim().is_empty() {
        id_attr
    } else if !external_id.trim().is_empty() {
        external_id.clone()
    } else {
        format!("match_{}_{}", index_fallback, java_string_hash_code(&watch_url))
    };

    let start_epoch_ms = parse_iso_epoch_ms(&start_iso);
    let local_time = if start_epoch_ms > 0 {
        format_local_time(start_epoch_ms)
    } else {
        let f = format_raw_time_24h(&raw_time_text);
        if f.is_empty() {
            "TBD".to_string()
        } else {
            f
        }
    };

    Some(SportMatchDto {
        id: stable_id,
        external_match_id: external_id,
        home_name,
        away_name,
        home_logo,
        away_logo,
        home_score,
        away_score,
        raw_time_text,
        start_epoch_ms,
        local_time_text: local_time,
        status: status.to_string(),
        watch_url,
        stop_epoch_ms: 0,
        bein_channel_number: 0,
        channel_label: String::new(),
        league_name: String::new(),
    })
}

async fn fetch_html(url: &str, referer: &str) -> Result<String, String> {
    let resp = http_bridge::shared_client()
        .get(url)
        .header("Cache-Control", "no-cache, no-store, max-age=0")
        .header("Pragma", "no-cache")
        .header("User-Agent", DEFAULT_USER_AGENT)
        .header("Referer", referer)
        .header("Accept", "text/html,application/xhtml+xml,application/json,*/*;q=0.9")
        .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        .timeout(std::time::Duration::from_secs(12))
        .send()
        .await
        .map_err(|e| e.to_string())?;

    let status = resp.status();
    if !status.is_success() {
        return Err(format!("HTTP {}", status.as_u16()));
    }
    resp.text().await.map_err(|e| e.to_string())
}

pub async fn fetch_today_matches(base_url: Option<&str>) -> Value {
    let base = base_url
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .unwrap_or(DEFAULT_BASE_URL);
    match fetch_html(base, base).await {
        Ok(html) => {
            let matches = parse_today_matches(&html, base);
            json!({
                "ok": true,
                "matches": matches
            })
        }
        Err(err) => json!({
            "ok": false,
            "error": err,
            "matches": []
        }),
    }
}

fn encode_uri_component(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.as_bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*b as char);
            }
            b' ' => out.push('+'),
            _ => {
                let _ = write!(out, "%{b:02X}");
            }
        }
    }
    out
}

fn build_wrapper_redirect_url(
    watch_url: &str,
    watch_html: &str,
    external_match_id: Option<&str>,
) -> Option<String> {
    if watch_html.contains("__playerSrc") {
        return None;
    }
    let player_host = RE_PLAYER_HOST.captures(watch_html)?.get(1)?.as_str();
    let pid_from_html = RE_PLAYER_PID
        .captures(watch_html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or("87351");
    let pid_from_url = RE_URL_PID
        .captures(watch_url)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str());
    let pid = pid_from_url.filter(|s| !s.is_empty()).unwrap_or(pid_from_html);

    let extracted_id;
    let m = if let Some(ext) = external_match_id.filter(|s| !s.trim().is_empty()) {
        ext
    } else {
        extracted_id = extract_external_match_id(watch_url)?;
        extracted_id.as_str()
    };

    let path_prefix = RE_PATH_PREFIX
        .captures(watch_html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or("/hard/2908c7d4425d");
    let path_mid = RE_PATH_MID
        .captures(watch_html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or(".html?match=");

    Some(format!(
        "https://{player_host}{path_prefix}{pid}{path_mid}{}",
        encode_uri_component(m)
    ))
}

fn extract_player_src(html: &str, external_match_id: Option<&str>) -> Option<String> {
    if let (Some(c), Some(ext_id)) = (
        RE_PLAYER_SRC_EXPR.captures(html),
        external_match_id.filter(|s| !s.trim().is_empty()),
    ) {
        return Some(format!(
            "{}{}{}",
            &c[1],
            encode_uri_component(ext_id),
            &c[2]
        ));
    }
    if let Some(c) = RE_PLAYER_SRC_DIRECT.captures(html) {
        return Some(c[1].to_string());
    }

    let mut first_valid_iframe: Option<String> = None;
    for c in RE_IFRAME_SRC.captures_iter(html) {
        let src = c[1].trim().to_string();
        let lower = src.to_lowercase();
        if lower.contains("googlesyndication")
            || lower.contains("doubleclick")
            || lower.contains("facebook.com/plugins")
            || lower.contains("googletagmanager")
        {
            continue;
        }
        if first_valid_iframe.is_none() {
            first_valid_iframe = Some(src.clone());
        }
        if lower.contains("player")
            || lower.contains("siiir")
            || lower.contains("embed")
            || lower.contains("?match=")
            || lower.contains("?m=")
        {
            return Some(src);
        }
    }
    first_valid_iframe
}

fn xor_decode_base64(b64: &str, key: &str) -> Option<String> {
    let cleaned: String = b64.chars().filter(|c| !c.is_whitespace()).collect();
    let raw = B64_STD.decode(cleaned.as_bytes()).ok()?;
    let k_bytes = key.as_bytes();
    if k_bytes.is_empty() {
        return String::from_utf8(raw).ok();
    }
    let decoded: Vec<u8> = raw
        .iter()
        .enumerate()
        .map(|(i, &b)| b ^ k_bytes[i % k_bytes.len()])
        .collect();
    String::from_utf8(decoded).ok()
}

fn md5_hex(input: &str) -> String {
    let mut hasher = Md5::new();
    hasher.update(input.as_bytes());
    let digest = hasher.finalize();
    let mut out = String::with_capacity(digest.len() * 2);
    for b in digest {
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn random_hex(len: usize) -> String {
    const HEX: &[u8] = b"0123456789abcdef";
    let mut out = String::with_capacity(len);
    for _ in 0..len {
        let idx = (next_rand_u64() as usize) % HEX.len();
        out.push(HEX[idx] as char);
    }
    out
}

fn random_nonce(len: usize) -> String {
    const ALNUM: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    let mut out = String::with_capacity(len);
    for _ in 0..len {
        let idx = (next_rand_u64() as usize) % ALNUM.len();
        out.push(ALNUM[idx] as char);
    }
    out
}

fn ensure_trailing_slash(s: &str) -> String {
    if s.ends_with('/') {
        s.to_string()
    } else {
        format!("{s}/")
    }
}

fn sign_direct_kooora_url_if_needed(
    raw_url: &str,
    sid: &str,
    nonce: &str,
    ts: i64,
    secret: &str,
) -> String {
    let lower = raw_url.to_lowercase();
    if lower.contains("cloudfront.net") && lower.contains("/kooora/") {
        let clean_url = raw_url.split('?').next().unwrap_or(raw_url);
        if let Ok(parsed) = Url::parse(clean_url) {
            let segs: Vec<&str> = parsed
                .path_segments()
                .map(|it| it.filter(|s| !s.is_empty()).collect())
                .unwrap_or_default();
            let mut token_path = segs.join("/");
            if token_path.len() >= 5
                && token_path
                    .as_bytes()
                    .get(token_path.len() - 5..)
                    .is_some_and(|b| b.eq_ignore_ascii_case(b".m3u8"))
            {
                token_path.truncate(token_path.len() - 5);
            }
            let token = md5_hex(&format!("{token_path}{sid}{secret}"));
            return format!("{clean_url}?ts={ts}&nonce={nonce}&token={token}&sid={sid}");
        }
    }
    raw_url.to_string()
}

fn build_candidate_stream_urls(
    raw_path: &str,
    secret: &str,
    active_domains: &[String],
    cf_domains: &[String],
    cf_pools: &HashMap<String, Vec<String>>,
) -> Vec<String> {
    let sid = random_hex(32);
    let nonce = random_nonce(10);
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    let path = raw_path.trim_start_matches('/');

    if let Some(c) = RE_CFW_PREFIX.captures(path) {
        let pool_key = &c[1];
        let pool_suffix = c[2].trim_start_matches('/');
        if let Some(pool_bases) = cf_pools.get(pool_key).filter(|v| !v.is_empty()) {
            let mut shuffled = pool_bases.clone();
            // Fisher-Yates shuffle
            for i in (1..shuffled.len()).rev() {
                let j = (next_rand_u64() as usize) % (i + 1);
                shuffled.swap(i, j);
            }
            return shuffled
                .into_iter()
                .map(|base| {
                    let full = format!("{base}/kooora/{pool_suffix}");
                    sign_direct_kooora_url_if_needed(&full, &sid, &nonce, ts, secret)
                })
                .collect();
        }
    }

    if path
        .as_bytes()
        .get(..7)
        .is_some_and(|b| b.eq_ignore_ascii_case(b"http://"))
        || path
            .as_bytes()
            .get(..8)
            .is_some_and(|b| b.eq_ignore_ascii_case(b"https://"))
    {
        return vec![sign_direct_kooora_url_if_needed(path, &sid, &nonce, ts, secret)];
    }

    let mut stripped = path.strip_prefix("kooora/").unwrap_or(path).to_string();
    if let Some(rest) = stripped.strip_prefix("lc/") {
        stripped = format!("loco/{rest}");
    }

    let mut use_cf = false;
    let rewritten_raw = if let Some(r) = stripped.strip_prefix("nmx/") {
        format!("kooora/{r}_nmx")
    } else if let Some(r) = stripped.strip_prefix("adx/") {
        format!("kooora/{r}_adx")
    } else if let Some(r) = stripped.strip_prefix("tvv/") {
        format!("kooora/{r}_tvv")
    } else if let Some(r) = stripped.strip_prefix("ttd/") {
        format!("kooora/{r}_ttd")
    } else if let Some(r) = stripped.strip_prefix("am/") {
        format!("kooora/{r}_hlv")
    } else if let Some(r) = stripped.strip_prefix("tw/") {
        format!("kooora/{r}_hlv")
    } else if let Some(r) = stripped.strip_prefix("mx/") {
        format!("kooora/{r}_mux")
    } else if let Some(r) = stripped.strip_prefix("bg/") {
        format!("kooora/{r}_bg")
    } else if let Some(r) = stripped.strip_prefix("kc/") {
        format!("kooora/{r}_kc")
    } else if let Some(r) = stripped.strip_prefix("loco/") {
        format!("kooora/{r}_loco")
    } else if let Some(r) = stripped.strip_prefix("sc/") {
        format!("kooora/{r}_sc")
    } else if let Some(r) = stripped.strip_prefix("cf/") {
        use_cf = true;
        format!("kooora/{r}")
    } else {
        path.to_string()
    };
    let rewritten = rewritten_raw
        .trim_start_matches('/')
        .strip_suffix(".m3u8")
        .unwrap_or(rewritten_raw.trim_start_matches('/'))
        .to_string();

    if rewritten.starts_with("snrt/") {
        return active_domains
            .iter()
            .map(|dom| format!("{dom}{rewritten}"))
            .collect();
    }

    let token_path = if rewritten.starts_with("kooora/") {
        rewritten.clone()
    } else {
        format!("kooora/{rewritten}")
    };
    let token = md5_hex(&format!("{token_path}{sid}{secret}"));

    let domains: Vec<&String> = if use_cf && !cf_domains.is_empty() {
        cf_domains.iter().chain(active_domains.iter()).collect()
    } else {
        active_domains.iter().collect()
    };

    domains
        .into_iter()
        .map(|dom| format!("{dom}{rewritten}?ts={ts}&nonce={nonce}&token={token}&sid={sid}"))
        .collect()
}

fn extract_servers_from_player_html(
    html: &str,
    player_referer: &str,
    player_origin: &str,
) -> Vec<MatchServerDto> {
    let Some(obf_caps) = RE_OBF_0X.captures(html) else {
        return Vec::new();
    };
    let Some(secret_caps) = RE_OBF_SECRET.captures(html) else {
        return Vec::new();
    };
    let key = RE_OBF_KEY
        .captures(html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str())
        .unwrap_or("k9f2m7x1");

    let Some(config_json_str) = xor_decode_base64(&obf_caps[1], key) else {
        return Vec::new();
    };
    let secret_clean: String = secret_caps[1].chars().filter(|c| !c.is_whitespace()).collect();
    let Ok(secret_bytes) = B64_STD.decode(secret_clean.as_bytes()) else {
        return Vec::new();
    };
    let Ok(secret) = String::from_utf8(secret_bytes) else {
        return Vec::new();
    };
    let Ok(config) = serde_json::from_str::<Value>(&config_json_str) else {
        return Vec::new();
    };

    let mut active_domains: Vec<String> = config["activeDomains"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ensure_trailing_slash)
                .collect()
        })
        .unwrap_or_default();
    if active_domains.is_empty() {
        active_domains = vec![
            "https://jqyjghfms1mu8zcd1.livekooravip.com/".to_string(),
            "https://912ac5c8a38e08cd2.livekooravip.com/".to_string(),
            "https://65ddcb63cafd3.livekooravip.com/".to_string(),
        ];
    }

    let cf_domains: Vec<String> = config["cfDomains"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ensure_trailing_slash)
                .collect()
        })
        .unwrap_or_default();

    let mut cf_pools: HashMap<String, Vec<String>> = HashMap::new();
    if let Some(pools_obj) = config["cfPools"].as_object() {
        for (k, v) in pools_obj {
            if let Some(arr) = v.as_array() {
                let list: Vec<String> = arr
                    .iter()
                    .filter_map(|it| it.as_str())
                    .map(|s| s.trim().trim_end_matches('/').to_string())
                    .filter(|s| !s.is_empty())
                    .collect();
                if !list.is_empty() {
                    cf_pools.insert(k.clone(), list);
                }
            }
        }
    }

    let Some(tabs) = config["tabs"].as_array() else {
        return Vec::new();
    };
    let mut result = Vec::with_capacity(tabs.len());

    for (i, tab) in tabs.iter().enumerate() {
        let raw_name = tab["name"].as_str().unwrap_or("");
        let cleaned_name = RE_FLAG_TAG.replace_all(raw_name, "").trim().to_string();
        let name = if cleaned_name.is_empty() {
            format!("Server {}", i + 1)
        } else {
            cleaned_name
        };

        let mobile_path = tab["mobile_path"].as_str().unwrap_or("").trim();
        let raw_path = if mobile_path.is_empty() {
            tab["path"].as_str().unwrap_or("").trim()
        } else {
            mobile_path
        };
        if raw_path.is_empty() {
            continue;
        }

        let urls = build_candidate_stream_urls(raw_path, &secret, &active_domains, &cf_domains, &cf_pools);
        if let Some((first, rest)) = urls.split_first() {
            let lower = first.to_lowercase();
            let is_hls = lower.contains("/kooora/")
                || lower.contains(".m3u8")
                || !lower.contains(".mp4");
            result.push(MatchServerDto {
                name,
                stream_url: first.clone(),
                fallback_urls: rest.to_vec(),
                referer: player_referer.to_string(),
                origin: player_origin.to_string(),
                is_hls,
            });
        }
    }
    result
}

pub async fn resolve_match_streams(
    watch_url: &str,
    external_match_id: &str,
) -> MatchStreamResultDto {
    if watch_url.trim().is_empty() {
        return MatchStreamResultDto {
            servers: Vec::new(),
            watch_url: watch_url.to_string(),
            error_message: Some("Match stream link is unavailable.".to_string()),
        };
    }

    let normalized_watch = if watch_url
        .as_bytes()
        .get(..4)
        .is_some_and(|b| b.eq_ignore_ascii_case(b"http"))
    {
        watch_url.to_string()
    } else {
        format!(
            "{}/{}",
            DEFAULT_BASE_URL.trim_end_matches('/'),
            watch_url.trim_start_matches('/')
        )
    };

    let match_id = extract_external_match_id(&normalized_watch)
        .or_else(|| {
            let t = external_match_id.trim();
            if t.is_empty() { None } else { Some(t.to_string()) }
        });

    let hop1_html = match fetch_html(&normalized_watch, DEFAULT_BASE_URL).await {
        Ok(h) => h,
        Err(e) => {
            return MatchStreamResultDto {
                servers: Vec::new(),
                watch_url: normalized_watch,
                error_message: Some(e),
            };
        }
    };

    let wrapper_url = build_wrapper_redirect_url(&normalized_watch, &hop1_html, match_id.as_deref())
        .unwrap_or_else(|| normalized_watch.clone());
    let wrapper_html = if wrapper_url != normalized_watch {
        match fetch_html(&wrapper_url, &normalized_watch).await {
            Ok(h) => h,
            Err(e) => {
                return MatchStreamResultDto {
                    servers: Vec::new(),
                    watch_url: normalized_watch,
                    error_message: Some(e),
                };
            }
        }
    } else {
        hop1_html
    };

    if RE_OBF_0X.is_match(&wrapper_html) && RE_OBF_SECRET.is_match(&wrapper_html) {
        let (player_origin, player_referer) = origin_and_referer(&wrapper_url);
        let direct_servers =
            extract_servers_from_player_html(&wrapper_html, &player_referer, &player_origin);
        if !direct_servers.is_empty() {
            return MatchStreamResultDto {
                servers: direct_servers,
                watch_url: normalized_watch,
                error_message: None,
            };
        }
    }

    let Some(player_src) = extract_player_src(&wrapper_html, match_id.as_deref()) else {
        let is_upcoming =
            wrapper_html.contains("لم تبدأ بعد") || wrapper_html.contains("not-started");
        return MatchStreamResultDto {
            servers: Vec::new(),
            watch_url: normalized_watch,
            error_message: Some(if is_upcoming {
                "This match has not started yet. Stream servers appear near kickoff.".to_string()
            } else {
                "No live stream available yet for this match.".to_string()
            }),
        };
    };

    let player_html = match fetch_html(&player_src, &wrapper_url).await {
        Ok(h) => h,
        Err(e) => {
            return MatchStreamResultDto {
                servers: Vec::new(),
                watch_url: normalized_watch,
                error_message: Some(e),
            };
        }
    };

    let (player_origin, player_referer) = origin_and_referer(&player_src);
    let mut servers =
        extract_servers_from_player_html(&player_html, &player_referer, &player_origin);
    if servers.is_empty() {
        if let Some(m3u8) = RE_DIRECT_M3U8.captures(&player_html).map(|c| c[1].to_string()) {
            servers.push(MatchServerDto {
                name: "Server 1".to_string(),
                stream_url: m3u8,
                fallback_urls: Vec::new(),
                referer: player_referer,
                origin: player_origin,
                is_hls: true,
            });
        }
    }

    if servers.is_empty() {
        MatchStreamResultDto {
            servers: Vec::new(),
            watch_url: normalized_watch,
            error_message: Some("No live servers available for this match yet.".to_string()),
        }
    } else {
        MatchStreamResultDto {
            servers,
            watch_url: normalized_watch,
            error_message: None,
        }
    }
}

fn origin_and_referer(raw_url: &str) -> (String, String) {
    if let Ok(u) = Url::parse(raw_url) {
        if let Some(host) = u.host_str() {
            let port_part = u.port().map(|p| format!(":{p}")).unwrap_or_default();
            let origin = format!("{}://{host}{port_part}", u.scheme());
            let referer = format!("{origin}/");
            return (origin, referer);
        }
    }
    (raw_url.to_string(), raw_url.to_string())
}
