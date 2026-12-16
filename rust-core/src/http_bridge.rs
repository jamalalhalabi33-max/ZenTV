use reqwest::header::{HeaderMap, HeaderName, HeaderValue};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::{IpAddr, ToSocketAddrs};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

static POOLED_HTTP: LazyLock<reqwest::Client> = LazyLock::new(|| {
    reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(25))
        .pool_idle_timeout(Duration::from_secs(45))
        .pool_max_idle_per_host(8)
        .redirect(reqwest::redirect::Policy::limited(8))
        .build()
        .unwrap_or_default()
});

struct DnsCacheItem {
    ips: Vec<String>,
    expires_at: Instant,
}

static FAST_DNS_CACHE: LazyLock<Mutex<HashMap<String, DnsCacheItem>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

pub fn shared_client() -> &'static reqwest::Client {
    &POOLED_HTTP
}

/// Resolves a hostname using IPv4-first system lookup + DoH European fallback with a 5-minute TTL cache.
pub async fn resolve_host_ips_csv(hostname: &str) -> String {
    let host = hostname.trim();
    if host.is_empty() {
        return String::new();
    }
    if host.parse::<IpAddr>().is_ok() {
        return host.to_string();
    }

    {
        let cache = FAST_DNS_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(entry) = cache.get(host) {
            if entry.expires_at > Instant::now() && !entry.ips.is_empty() {
                return entry.ips.join(",");
            }
        }
    }

    let host_owned = host.to_string();
    let sys_ips: Vec<String> = tokio::task::spawn_blocking(move || {
        let mut v4 = Vec::new();
        let mut v6 = Vec::new();
        if let Ok(addrs) = (host_owned.as_str(), 80u16).to_socket_addrs() {
            for sa in addrs {
                let ip = sa.ip();
                let s = ip.to_string();
                if ip.is_ipv4() {
                    if !v4.contains(&s) {
                        v4.push(s);
                    }
                } else if !v6.contains(&s) {
                    v6.push(s);
                }
            }
        }
        v4.extend(v6);
        v4
    })
    .await
    .unwrap_or_default();

    let final_ips = if !sys_ips.is_empty() {
        sys_ips
    } else {
        crate::dns::resolve_european(host)
            .await
            .into_iter()
            .map(|ip| ip.to_string())
            .collect()
    };

    if !final_ips.is_empty() {
        let mut cache = FAST_DNS_CACHE.lock().unwrap_or_else(|e| e.into_inner());
        if cache.len() > 512 {
            cache.clear();
        }
        cache.insert(
            host.to_string(),
            DnsCacheItem {
                ips: final_ips.clone(),
                expires_at: Instant::now() + Duration::from_secs(300),
            },
        );
        return final_ips.join(",");
    }

    // Return stale entry if lookup failed transiently
    let cache = FAST_DNS_CACHE.lock().unwrap_or_else(|e| e.into_inner());
    cache
        .get(host)
        .map(|e| e.ips.join(","))
        .unwrap_or_default()
}

pub async fn http_get_json(
    url: &str,
    headers: &HashMap<String, String>,
    timeout_ms: u64,
) -> Value {
    let mut header_map = HeaderMap::new();
    for (k, v) in headers {
        let clean_k = k.trim();
        let clean_v = v.trim();
        if clean_k.is_empty() || clean_v.is_empty() {
            continue;
        }
        if let (Ok(hn), Ok(hv)) = (
            HeaderName::from_bytes(clean_k.as_bytes()),
            HeaderValue::from_str(clean_v),
        ) {
            header_map.insert(hn, hv);
        }
    }

    let timeout = Duration::from_millis(timeout_ms.clamp(2_000, 60_000));
    let req = POOLED_HTTP
        .get(url)
        .headers(header_map)
        .timeout(timeout);

    match req.send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let is_success = resp.status().is_success();
            let final_url = resp.url().to_string();

            let mut cookies = serde_json::Map::new();
            for val in resp.headers().get_all(reqwest::header::SET_COOKIE) {
                if let Ok(raw) = val.to_str() {
                    let pair = raw.split(';').next().unwrap_or("").trim();
                    if let Some((cn, cv)) = pair.split_once('=') {
                        let name = cn.trim();
                        let value = cv.trim();
                        if !name.is_empty()
                            && !value.is_empty()
                            && !value.eq_ignore_ascii_case("deleted")
                        {
                            cookies.insert(name.to_string(), Value::String(value.to_string()));
                        }
                    }
                }
            }

            let bytes = match resp.bytes().await {
                Ok(b) => b,
                Err(e) => {
                    return json!({
                        "ok": false,
                        "status": status,
                        "finalUrl": final_url,
                        "error": e.to_string(),
                        "cookies": cookies
                    });
                }
            };

            let max_bytes = 32 * 1024 * 1024;
            let slice = if bytes.len() > max_bytes {
                &bytes[..max_bytes]
            } else {
                &bytes[..]
            };
            let body = String::from_utf8_lossy(slice).into_owned();

            json!({
                "ok": is_success || !body.trim().is_empty(),
                "isSuccess": is_success,
                "status": status,
                "finalUrl": final_url,
                "body": body,
                "cookies": cookies
            })
        }
        Err(e) => json!({
            "ok": false,
            "status": 0,
            "error": e.to_string()
        }),
    }
}
