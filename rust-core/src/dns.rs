use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::Mutex;
use std::time::{Duration, Instant};

struct DnsEntry {
    ips: Vec<IpAddr>,
    expires: Instant,
}

struct TzEntry {
    tz: String,
    expires: Instant,
}

static DNS_CACHE: std::sync::LazyLock<Mutex<HashMap<String, DnsEntry>>> =
    std::sync::LazyLock::new(|| Mutex::new(HashMap::new()));

static TZ_CACHE: std::sync::LazyLock<Mutex<HashMap<String, TzEntry>>> =
    std::sync::LazyLock::new(|| Mutex::new(HashMap::new()));

static HTTP_CLIENT: std::sync::LazyLock<reqwest::Client> = std::sync::LazyLock::new(|| {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .build()
        .unwrap_or_default()
});

pub async fn resolve_european(hostname: &str) -> Vec<IpAddr> {
    if hostname.is_empty() {
        return Vec::new();
    }
    if let Ok(ip) = hostname.parse::<IpAddr>() {
        return vec![ip];
    }
    {
        let cache = DNS_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(entry) = cache.get(hostname) {
            if entry.expires > Instant::now() {
                return entry.ips.clone();
            }
        }
    }

    let url = format!(
        "https://dns.google/resolve?name={}&type=A&edns_client_subnet=85.214.0.0/16",
        hostname
    );
    let ips = match resolve_doh(&url).await {
        Ok(ips) => ips,
        Err(e) => {
            tracing::warn!("[DNS] European resolution failed for {hostname}: {e}");
            let fallback = format!("https://cloudflare-dns.com/dns-query?name={}&type=A", hostname);
            resolve_doh(&fallback).await.unwrap_or_default()
        }
    };

    if !ips.is_empty() {
        let mut cache = DNS_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if cache.len() > 256 {
            cache.clear();
        }
        cache.insert(
            hostname.to_string(),
            DnsEntry {
                ips: ips.clone(),
                expires: Instant::now() + Duration::from_secs(300),
            },
        );
    }
    ips
}

async fn resolve_doh(url: &str) -> Result<Vec<IpAddr>, Box<dyn std::error::Error + Send + Sync>> {
    let resp = HTTP_CLIENT
        .get(url)
        .header("Accept", "application/dns-json")
        .send()
        .await?;
    let data: serde_json::Value = resp.json().await?;
    let ips = data["Answer"]
        .as_array()
        .map(|answers| {
            answers
                .iter()
                .filter_map(|a| a["data"].as_str())
                .filter_map(|s| s.parse::<IpAddr>().ok())
                .collect()
        })
        .unwrap_or_default();
    Ok(ips)
}

pub async fn get_european_timezone(hostname: &str) -> String {
    {
        let cache = TZ_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(entry) = cache.get(hostname) {
            if entry.expires > Instant::now() {
                return entry.tz.clone();
            }
        }
    }

    let url = "http://ip-api.com/json/85.214.0.1?fields=timezone";
    let tz = match HTTP_CLIENT.get(url).send().await {
        Ok(resp) => {
            if let Ok(data) = resp.json::<serde_json::Value>().await {
                data["timezone"].as_str().unwrap_or("Europe/London").to_string()
            } else {
                "Europe/London".to_string()
            }
        }
        Err(_) => "Europe/London".to_string(),
    };

    {
        let mut cache = TZ_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if cache.len() > 128 {
            cache.clear();
        }
        cache.insert(
            hostname.to_string(),
            TzEntry {
                tz: tz.clone(),
                expires: Instant::now() + Duration::from_secs(3600),
            },
        );
    }
    tz
}
