use reqwest::RequestBuilder;

pub fn mag_user_agent(model: &str) -> String {
    let clean_model = if model.trim().is_empty() {
        "MAG254"
    } else {
        model.trim()
    };
    if clean_model.eq_ignore_ascii_case("MAG250") || clean_model.eq_ignore_ascii_case("MAG254") {
        "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 4 rev: 2116 Mobile Safari/533.3".to_string()
    } else {
        format!(
            "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) {} stbapp ver: 4 rev: 2721 Mobile Safari/533.3",
            clean_model
        )
    }
}

pub fn apply_mag_headers(
    req: RequestBuilder,
    token: &str,
    serial_number: &str,
    mac: &str,
    timezone: &str,
    model: &str,
) -> RequestBuilder {
    let mut b = req
        .header("User-Agent", mag_user_agent(model))
        .header("X-User-Agent", format!("Model: {}; Link: Ethernet", model))
        .header("Accept", "*/*")
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Cache-Control", "no-cache")
        .header("Pragma", "no-cache");

    if !token.trim().is_empty() {
        b = b.header("Authorization", format!("Bearer {}", token.trim()));
    }

    let tz = if timezone.trim().is_empty() {
        "UTC"
    } else {
        timezone.trim()
    };
    let cookie = if serial_number.trim().is_empty() {
        format!("mac={}; stb_lang=en; timezone={}", mac.trim(), tz)
    } else {
        format!(
            "mac={}; stb_lang=en; timezone={}; sn={}",
            mac.trim(),
            tz,
            serial_number.trim()
        )
    };
    b.header("Cookie", cookie)
}
