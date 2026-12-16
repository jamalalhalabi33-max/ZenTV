use chrono::{DateTime, FixedOffset, NaiveDateTime, TimeZone};
use flate2::read::GzDecoder;
use regex::Regex;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::sync::LazyLock;
use unicode_normalization::UnicodeNormalization;

use crate::http_bridge;
use crate::matches::{SportMatchDto, DEFAULT_USER_AGENT};

const MIN_MATCH_SCORE: i32 = 200;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BeinMatchEntryDto {
    pub home_name: String,
    pub away_name: String,
    pub channel_number: i32,
    pub start_epoch_ms: i64,
    pub stop_epoch_ms: i64,
    pub raw_title: String,
    pub league_name: String,
}

static RE_YK_TOUR_HEADER: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?is)(?:class="[^"]*tour(?:Title|Name)[^"]*"[^>]*>.*?<h[1-4][^>]*>|<h2[^>]*>)(.*?)</h[1-4]>"#)
        .unwrap()
});
static RE_YK_CHANNEL: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"class="channel[^"]*">([^<]+)</div>"#).unwrap());
static RE_YK_TEAMA_IMG: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)class="teams\s+teamA"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>"#)
        .unwrap()
});
static RE_YK_TEAMB_IMG: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)class="teams\s+teamB"[^>]*>.*?<img[^>]*?(?:data-src|src)="([^"]+)"[^>]*>.*?<p>([^<]+)</p>"#)
        .unwrap()
});
static RE_YK_TEAMA_P: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)class="teams\s+teamA"[^>]*>.*?<p>([^<]+)</p>"#).unwrap());
static RE_YK_TEAMB_P: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?s)class="teams\s+teamB"[^>]*>.*?<p>([^<]+)</p>"#).unwrap());
static RE_YK_SCORE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"class="score">([^<]+)</span>"#).unwrap());
static RE_YK_STATUS: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"class="matchStatus"[^>]*>\s*<span>([^<]+)</span>"#).unwrap());
static RE_YK_TIME: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"class="time">([^<]+)</span>"#).unwrap());
static RE_HTML_TAG: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"<[^>]*>").unwrap());
static RE_WHITESPACE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").unwrap());
static RE_4K_WORD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"(?i)\b4k\b").unwrap());
static RE_BEIN_DIGIT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:bein(?:[_\s-]*sports)?(?:[_\s-]*(?:hd|uhd|4k))?[_\s-]*)([1-9])").unwrap()
});
static RE_TEAM_PREFIX_LIVE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(?i)(?:بث مباشر|مباشر|مباراة|match|live)\s*[:\-–—|]*\s*").unwrap()
});
static RE_TEAM_COLON_PREFIX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^[^:|\-–—]{2,48}[:|]\s*(.+)$").unwrap());
static RE_PARENS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\([^)]*\)").unwrap());
static RE_CLUB_PREFIX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(?:نادي|فريق|منتخب|المنتخب)\s+").unwrap());
static RE_LEADING_CLUB_CODE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(?:fc|sc|cf|ac|afc|fk|bk|sk|cd|ud|rc|rcd|as|us|ss|vfb|vfl|rb)\s+").unwrap()
});
static RE_TRAILING_CLUB_CODE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\s+(?:fc|sc|cf|ac|afc|fk|bk|sk)$").unwrap());
static RE_SAFE_NAT_SUFFIX: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"\s+(?:الانجليزي|الاسباني|الالماني|الايطالي|الفرنسي|البرتغالي|الهولندي|التركي|الاسكتلندي|البلجيكي|الروسي|اليوناني|البرازيلي|الارجنتيني|fc|sc|cf|ac)$")
        .unwrap()
});

static MULTILINGUAL_ALIASES: LazyLock<HashMap<String, &'static str>> = LazyLock::new(|| {
    let mut map = HashMap::new();
    let groups: &[(&'static str, &[&'static str])] = &[
        ("bayern", &["بايرن ميونخ", "بايرن ميونيخ", "بايرن", "bayern", "bayern munich", "bayern munchen"]),
        ("dortmund", &["بوروسيا دورتموند", "دورتموند", "dortmund", "borussia dortmund"]),
        ("leverkusen", &["باير ليفركوزن", "ليفركوزن", "leverkusen", "bayer leverkusen"]),
        ("psg", &["باريس سان جيرمان", "باريس", "psg", "paris saint germain"]),
        ("mancity", &["مانشستر سيتي", "مان سيتي", "سيتي", "manchester city", "man city"]),
        ("manutd", &["مانشستر يونايتد", "مان يونايتد", "يونايتد", "manchester united", "man utd"]),
        ("arsenal", &["أرسنال", "ارسنال", "arsenal"]),
        ("liverpool", &["ليفربول", "liverpool"]),
        ("chelsea", &["تشيلسي", "تشلسي", "chelsea"]),
        ("tottenham", &["توتنهام", "توتنهام هوتسبير", "tottenham", "spurs"]),
        ("realmadrid", &["ريال مدريد", "ريال", "real madrid"]),
        ("barcelona", &["برشلونة", "برشلونه", "برسا", "barcelona", "barca"]),
        ("atleticomadrid", &["أتلتيكو مدريد", "اتلتيكو مدريد", "أتلتيكو", "atletico madrid", "atletico"]),
        ("inter", &["إنتر ميلان", "انتر ميلان", "إنتر", "انتر", "inter milan", "inter"]),
        ("acmilan", &["أي سي ميلان", "اي سي ميلان", "ميلان", "ac milan", "milan"]),
        ("juventus", &["يوفنتوس", "يوفي", "juventus", "juve"]),
        ("roma", &["روما", "roma"]),
        ("napoli", &["نابولي", "napoli"]),
        ("alhilal", &["الهلال", "hilal", "al hilal"]),
        ("alnassr", &["النصر", "nassr", "al nassr"]),
        ("alittihad", &["الاتحاد", "ittihad", "al ittihad"]),
        ("alahly", &["الأهلي", "الاهلي", "ahly", "al ahly"]),
        ("zamalek", &["الزمالك", "zamalek"]),
        ("esperance", &["الترجي", "ترجي", "esperance"]),
        ("wydad", &["الوداد", "wydad"]),
        ("raja", &["الرجاء", "raja"]),
    ];
    for (canonical, names) in groups {
        for n in *names {
            let norm = strip_arabic_definite_article(&normalize_team_name(n));
            if !norm.is_empty() {
                map.insert(norm, *canonical);
            }
        }
    }
    map
});

pub fn normalize_arabic_digits(input: &str) -> String {
    if input.is_empty() {
        return String::new();
    }
    input
        .chars()
        .map(|ch| match ch {
            '٠' | '۰' => '0',
            '١' | '۱' => '1',
            '٢' | '۲' => '2',
            '٣' | '۳' => '3',
            '٤' | '۴' => '4',
            '٥' | '۵' => '5',
            '٦' | '۶' => '6',
            '٧' | '۷' => '7',
            '٨' | '۸' => '8',
            '٩' | '۹' => '9',
            _ => ch,
        })
        .collect()
}

pub fn normalize_team_name(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let mut sb = String::with_capacity(raw.len());
    for ch in raw.nfkd() {
        let code = ch as u32;
        if (0x0300..=0x036F).contains(&code)
            || (0x064B..=0x065F).contains(&code)
            || code == 0x0670
            || code == 0x0640
        {
            continue;
        }
        match ch {
            'أ' | 'إ' | 'آ' | 'ٱ' => sb.push('ا'),
            'ى' | 'ی' => sb.push('ي'),
            'ة' => sb.push('ه'),
            'ؤ' => sb.push('و'),
            'ئ' => sb.push('ي'),
            'ک' => sb.push('ك'),
            'ı' | 'İ' => sb.push('i'),
            'ø' | 'Ø' => sb.push('o'),
            'ł' | 'Ł' => sb.push('l'),
            'æ' | 'Æ' => sb.push_str("ae"),
            'œ' | 'Œ' => sb.push_str("oe"),
            'ß' => sb.push_str("ss"),
            'đ' | 'Đ' => sb.push('d'),
            _ => {
                if ch.is_alphanumeric() || ch.is_whitespace() {
                    for lower in ch.to_lowercase() {
                        sb.push(lower);
                    }
                } else {
                    sb.push(' ');
                }
            }
        }
    }
    let collapsed = RE_WHITESPACE.replace_all(sb.trim(), " ").into_owned();
    let no_prefix = RE_CLUB_PREFIX.replace(&collapsed, "").into_owned();
    let no_nat = RE_SAFE_NAT_SUFFIX.replace(&no_prefix, "").into_owned();
    let no_lead = RE_LEADING_CLUB_CODE.replace(&no_nat, "").into_owned();
    let no_trail = RE_TRAILING_CLUB_CODE.replace(&no_lead, "").into_owned();
    no_trail.trim().to_string()
}

pub fn strip_arabic_definite_article(norm: &str) -> String {
    norm.split_whitespace()
        .map(|w| {
            if w.chars().count() >= 4 && w.starts_with("ال") {
                &w["ال".len()..]
            } else {
                w
            }
        })
        .collect::<Vec<_>>()
        .join(" ")
}

fn jaro_winkler(s1: &str, s2: &str) -> f64 {
    if s1 == s2 {
        return 1.0;
    }
    let c1: Vec<char> = s1.chars().collect();
    let c2: Vec<char> = s2.chars().collect();
    if c1.is_empty() || c2.is_empty() {
        return 0.0;
    }

    let max_dist = ((c1.len().max(c2.len()) / 2) as isize) - 1;
    let mut m1 = vec![false; c1.len()];
    let mut m2 = vec![false; c2.len()];
    let mut matches = 0usize;

    for (i, &ch1) in c1.iter().enumerate() {
        let start = (i as isize - max_dist).max(0) as usize;
        let end = ((i as isize + max_dist + 1).max(0) as usize).min(c2.len());
        for j in start..end {
            if !m2[j] && ch1 == c2[j] {
                m1[i] = true;
                m2[j] = true;
                matches += 1;
                break;
            }
        }
    }
    if matches == 0 {
        return 0.0;
    }

    let mut transpositions = 0usize;
    let mut k = 0usize;
    for (i, &matched) in m1.iter().enumerate() {
        if !matched {
            continue;
        }
        while !m2[k] {
            k += 1;
        }
        if c1[i] != c2[k] {
            transpositions += 1;
        }
        k += 1;
    }

    let m = matches as f64;
    let jaro =
        (m / c1.len() as f64 + m / c2.len() as f64 + (m - transpositions as f64 / 2.0) / m) / 3.0;
    let mut prefix = 0usize;
    for i in 0..c1.len().min(c2.len()).min(4) {
        if c1[i] == c2[i] {
            prefix += 1;
        } else {
            break;
        }
    }
    jaro + (prefix as f64) * 0.1 * (1.0 - jaro)
}

fn extract_significant_tokens(normalized: &str) -> Vec<String> {
    const IGNORED: &[&str] = &[
        "fc", "sc", "cf", "afc", "ac", "club", "team", "de", "del", "el", "al", "la", "le",
        "نادي", "فريق", "سبورتينغ", "سبورتنج", "اتحاد", "اهلي", "اهلى", "مدينة", "سيتي", "يونايتد",
    ];
    normalized
        .split(|c: char| c.is_whitespace() || c == '-' || c == '_' || c == '/')
        .map(str::trim)
        .filter(|s| s.chars().count() >= 3 && !IGNORED.contains(s))
        .map(str::to_string)
        .collect()
}

pub fn is_same_team(name_a: &str, name_b: &str) -> bool {
    if name_a.trim().is_empty() || name_b.trim().is_empty() {
        return false;
    }
    let norm_a = normalize_team_name(name_a);
    let norm_b = normalize_team_name(name_b);
    if !norm_a.is_empty() && norm_a == norm_b {
        return true;
    }

    let no_al_a = strip_arabic_definite_article(&norm_a);
    let no_al_b = strip_arabic_definite_article(&norm_b);
    if !no_al_a.is_empty() && no_al_a == no_al_b {
        return true;
    }

    if let (Some(a), Some(b)) = (
        MULTILINGUAL_ALIASES.get(&no_al_a),
        MULTILINGUAL_ALIASES.get(&no_al_b),
    ) {
        if a == b {
            return true;
        }
    }

    let tokens_a = extract_significant_tokens(&no_al_a);
    let tokens_b = extract_significant_tokens(&no_al_b);
    for ta in &tokens_a {
        for tb in &tokens_b {
            if ta == tb {
                return true;
            }
            if ta.chars().count() >= 4 && tb.chars().count() >= 4 {
                if ta.contains(tb.as_str()) || tb.contains(ta.as_str()) {
                    return true;
                }
                if jaro_winkler(ta, tb) >= 0.82 {
                    return true;
                }
            }
        }
    }

    no_al_a.chars().count() >= 4
        && no_al_b.chars().count() >= 4
        && jaro_winkler(&no_al_a, &no_al_b) >= 0.82
}

fn is_team_in_text(team_name: &str, text: &str) -> bool {
    if team_name.trim().is_empty() || text.trim().is_empty() {
        return false;
    }
    let norm_team = strip_arabic_definite_article(&normalize_team_name(team_name));
    if norm_team.chars().count() < 3 {
        return false;
    }
    let norm_text = strip_arabic_definite_article(&normalize_team_name(text));
    norm_text.contains(&norm_team)
}

pub fn compute_match_similarity_score(
    clicked: &SportMatchDto,
    candidate: &BeinMatchEntryDto,
) -> i32 {
    let h_h = is_same_team(&clicked.home_name, &candidate.home_name);
    let a_a = is_same_team(&clicked.away_name, &candidate.away_name);
    let h_a = is_same_team(&clicked.home_name, &candidate.away_name);
    let a_h = is_same_team(&clicked.away_name, &candidate.home_name);

    if (h_h && a_a) || (h_a && a_h) {
        let mut score = 1000i32;
        if clicked.start_epoch_ms > 0 && candidate.start_epoch_ms > 0 {
            let diff_min = (clicked.start_epoch_ms - candidate.start_epoch_ms).abs() / 60_000;
            score -= (diff_min as i32).min(300);
        }
        return score;
    }

    if h_h || a_a || h_a || a_h {
        if clicked.start_epoch_ms > 0 && candidate.start_epoch_ms > 0 {
            let diff_min = (clicked.start_epoch_ms - candidate.start_epoch_ms).abs() / 60_000;
            if diff_min <= 180 {
                return 500 - (diff_min as i32).min(200);
            }
        } else {
            return 400;
        }
    }

    let th = is_team_in_text(&clicked.home_name, &candidate.raw_title);
    let ta = is_team_in_text(&clicked.away_name, &candidate.raw_title);
    if th && ta {
        return 900;
    }
    if th || ta {
        if clicked.start_epoch_ms > 0 && candidate.start_epoch_ms > 0 {
            let diff_min = (clicked.start_epoch_ms - candidate.start_epoch_ms).abs() / 60_000;
            if diff_min <= 180 {
                return 450 - (diff_min as i32).min(200);
            }
        } else {
            return 350;
        }
    }
    0
}

pub fn find_bein_channel_for_match(
    clicked: &SportMatchDto,
    schedule: &[BeinMatchEntryDto],
) -> i32 {
    let mut best_ch = 0;
    let mut best_score = -1;
    for entry in schedule {
        if !(1..=9).contains(&entry.channel_number) {
            continue;
        }
        let sc = compute_match_similarity_score(clicked, entry);
        if sc > best_score && sc >= MIN_MATCH_SCORE {
            best_score = sc;
            best_ch = entry.channel_number;
        }
    }
    best_ch
}

pub fn annotate_matches_for_bein_mode(
    mut matches: Vec<SportMatchDto>,
    schedule: &[BeinMatchEntryDto],
) -> Vec<SportMatchDto> {
    if schedule.is_empty() {
        return matches;
    }
    for m in &mut matches {
        let ch = find_bein_channel_for_match(m, schedule);
        if ch > 0 {
            m.bein_channel_number = ch;
            m.channel_label = format!("beIN SPORTS {ch}");
        }
    }
    matches
}

fn extract_bein_channel_number(raw: &str) -> Option<i32> {
    let norm = normalize_arabic_digits(raw).to_lowercase();
    if !norm.contains("bein") && !norm.contains("بي ان") && !norm.contains("بين") {
        return None;
    }
    if norm.contains("xtra")
        || norm.contains("extra")
        || norm.contains("news")
        || norm.contains("max")
        || norm.contains("afc")
        || norm.contains("en")
        || norm.contains("fr")
    {
        return None;
    }

    let bytes = norm.as_bytes();
    for marker in ["bein", "بي ان", "بين"] {
        if let Some(pos) = norm.find(marker) {
            let tail = &norm[pos + marker.len()..];
            let mut chars = tail.chars().peekable();
            while let Some(c) = chars.next() {
                if c.is_ascii_digit() && c != '0' {
                    let next_is_digit = chars.peek().is_some_and(|n| n.is_ascii_digit());
                    if !next_is_digit {
                        return Some((c as u8 - b'0') as i32);
                    }
                }
            }
        }
    }

    // Fallback isolated single digit 1..9
    let mut i = 0;
    while i < bytes.len() {
        if (b'1'..=b'9').contains(&bytes[i]) {
            let prev_digit = i > 0 && bytes[i - 1].is_ascii_digit();
            let next_digit = i + 1 < bytes.len() && bytes[i + 1].is_ascii_digit();
            if !prev_digit && !next_digit {
                return Some((bytes[i] - b'0') as i32);
            }
        }
        i += 1;
    }
    None
}

fn parse_cairo_today_clock_ms(hhmm: &str, now_ms: i64) -> i64 {
    if hhmm.trim().is_empty() {
        return 0;
    }
    let clean = normalize_arabic_digits(hhmm);
    let mut parts = clean.trim().split([':', '：']);
    let Some(h_s) = parts.next() else { return 0 };
    let Some(m_s) = parts.next() else { return 0 };
    if parts.next().is_some() {
        return 0;
    }
    let Ok(h) = h_s.trim().parse::<u32>() else { return 0 };
    let Ok(m) = m_s.trim().parse::<u32>() else { return 0 };
    if h > 23 || m > 59 {
        return 0;
    }

    let Some(cairo_tz) = FixedOffset::east_opt(2 * 3600) else {
        return 0;
    };
    let Some(now_utc) = DateTime::from_timestamp_millis(now_ms) else {
        return 0;
    };
    let cairo_date = now_utc.with_timezone(&cairo_tz).date_naive();
    let Some(ndt) = cairo_date.and_hms_opt(h, m, 0) else {
        return 0;
    };
    cairo_tz
        .from_local_datetime(&ndt)
        .single()
        .map(|dt| dt.timestamp_millis())
        .unwrap_or(0)
}

pub fn parse_yallakora_html(html: &str, now_ms: i64) -> Vec<SportMatchDto> {
    if html.trim().is_empty() {
        return Vec::new();
    }
    let mut matches = Vec::new();
    let mut seen = HashSet::new();
    let mut current_league = String::new();
    let mut pos = 0usize;

    while pos < html.len() {
        let Some(rel_marker) = html[pos..].find("liItem") else {
            break;
        };
        let marker_idx = pos + rel_marker;
        let div_start = match html[..marker_idx].rfind("<div") {
            Some(d) => d,
            None => {
                pos = marker_idx + 6;
                continue;
            }
        };
        let div_close = html[div_start..].find('>').map(|o| div_start + o);
        if marker_idx - div_start > 160 || div_close.is_some_and(|c| c < marker_idx) {
            pos = marker_idx + 6;
            continue;
        }
        if div_start > pos {
            let preamble = &html[pos..div_start];
            if let Some(last_hdr) = RE_YK_TOUR_HEADER.captures_iter(preamble).last() {
                let raw_hdr = &last_hdr[1];
                let stripped = RE_HTML_TAG.replace_all(raw_hdr, " ");
                let cleaned = RE_WHITESPACE
                    .replace_all(
                        &stripped.replace("&nbsp;", " ").replace("&amp;", "&"),
                        " ",
                    )
                    .trim()
                    .to_string();
                let chars_len = cleaned.chars().count();
                if (2..=80).contains(&chars_len) {
                    current_league = cleaned;
                }
            }
        }

        let next_marker = html[marker_idx + 6..]
            .find("liItem")
            .map(|o| marker_idx + 6 + o);
        let end_anchor = html[marker_idx..].find("</a>").map(|o| marker_idx + o);
        let mut block_end = match (end_anchor, next_marker) {
            (Some(ea), None) if ea > marker_idx => (ea + 16).min(html.len()),
            (Some(ea), Some(nm)) if ea > marker_idx && ea < nm => (ea + 16).min(html.len()),
            (_, Some(nm)) if nm > marker_idx => nm,
            _ => (marker_idx + 2500).min(html.len()),
        };
        while block_end < html.len() && !html.is_char_boundary(block_end) {
            block_end += 1;
        }
        let block = &html[div_start..block_end];
        pos = (marker_idx + 6).max(block_end);

        let Some(ch_caps) = RE_YK_CHANNEL.captures(block) else {
            continue;
        };
        let Some(ch_num) = extract_bein_channel_number(ch_caps[1].trim()) else {
            continue;
        };

        let a_img = RE_YK_TEAMA_IMG.captures(block);
        let b_img = RE_YK_TEAMB_IMG.captures(block);

        let raw_home = a_img
            .as_ref()
            .and_then(|c| c.get(2))
            .map(|m| m.as_str())
            .or_else(|| RE_YK_TEAMA_P.captures(block).and_then(|c| c.get(1)).map(|m| m.as_str()))
            .unwrap_or("");
        let raw_away = b_img
            .as_ref()
            .and_then(|c| c.get(2))
            .map(|m| m.as_str())
            .or_else(|| RE_YK_TEAMB_P.captures(block).and_then(|c| c.get(1)).map(|m| m.as_str()))
            .unwrap_or("");

        let home_name = RE_WHITESPACE
            .replace_all(&raw_home.replace("&nbsp;", " ").replace("&amp;", "&"), " ")
            .trim()
            .to_string();
        let away_name = RE_WHITESPACE
            .replace_all(&raw_away.replace("&nbsp;", " ").replace("&amp;", "&"), " ")
            .trim()
            .to_string();
        if home_name.chars().count() < 2 || away_name.chars().count() < 2 {
            continue;
        }

        let home_logo = a_img
            .as_ref()
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim().replace('\\', "/"))
            .unwrap_or_default();
        let away_logo = b_img
            .as_ref()
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim().replace('\\', "/"))
            .unwrap_or_default();

        let scores: Vec<String> = RE_YK_SCORE
            .captures_iter(block)
            .map(|c| c[1].trim().to_string())
            .collect();
        let home_score = scores
            .first()
            .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
            .cloned();
        let away_score = scores
            .get(1)
            .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
            .cloned();

        let status_raw = RE_YK_STATUS
            .captures(block)
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim())
            .unwrap_or("");
        let is_live = status_raw.contains("مباشر")
            || status_raw.contains("جاري")
            || status_raw.contains("الشوط")
            || block.contains("class=\"item now liItem\"");

        let hhmm = RE_YK_TIME
            .captures(block)
            .and_then(|c| c.get(1))
            .map(|m| m.as_str().trim().to_string())
            .unwrap_or_default();
        let start_ms = parse_cairo_today_clock_ms(&hhmm, now_ms);
        let stop_ms = if start_ms > 0 {
            start_ms + 115 * 60_000
        } else {
            0
        };

        let dedupe_key = format!("{ch_num}:{home_name}:{away_name}");
        if seen.insert(dedupe_key) {
            let time_label = if hhmm.is_empty() {
                "TBD".to_string()
            } else {
                hhmm
            };
            matches.push(SportMatchDto {
                id: format!("bein_ar_{ch_num}_{start_ms}"),
                external_match_id: format!("bein_ch_{ch_num}"),
                home_name,
                away_name,
                home_logo,
                away_logo,
                home_score,
                away_score,
                raw_time_text: time_label.clone(),
                start_epoch_ms: start_ms,
                local_time_text: time_label,
                status: if is_live {
                    "LIVE".to_string()
                } else {
                    "NOT_STARTED".to_string()
                },
                watch_url: format!("bein://channel/{ch_num}"),
                stop_epoch_ms: stop_ms,
                bein_channel_number: ch_num,
                channel_label: format!("beIN SPORTS {ch_num}"),
                league_name: current_league.clone(),
            });
        }
    }
    matches
}

fn unescape_xml(raw: &str) -> String {
    if !raw.contains('&') {
        return raw.to_string();
    }
    raw.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#039;", "'")
}

fn extract_xml_attr(tag_body: &str, attr_name: &str) -> String {
    for quote in ['"', '\''] {
        let needle = format!("{attr_name}={quote}");
        if let Some(pos) = tag_body.find(&needle) {
            let start = pos + needle.len();
            if let Some(end_rel) = tag_body[start..].find(quote) {
                return unescape_xml(&tag_body[start..start + end_rel]);
            }
        }
    }
    String::new()
}

fn extract_first_tag_text(block: &str, tag: &str) -> String {
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    if let Some(start) = block.find(&open) {
        if let Some(gt_rel) = block[start..].find('>') {
            let content_start = start + gt_rel + 1;
            if let Some(end_rel) = block[content_start..].find(&close) {
                return unescape_xml(block[content_start..content_start + end_rel].trim());
            }
        }
    }
    String::new()
}

fn resolve_arabic_bein_channel_1_to_9(
    channel_id: &str,
    display_names: &[String],
) -> Option<i32> {
    const EXCLUDED_MARKERS: &[&str] = &[
        "_en", ".en", "english", "_fr", ".fr", "french", "_tr", ".tr", "turk",
        "_es", "spain", "espanol", "aus", "usa", "hk", "my", "sg", "th", "id", "ph", "nz",
    ];
    let id_lower = channel_id.to_lowercase();
    let joined_display = display_names.join(" ");
    let joined_trimmed = joined_display.trim();
    let combined_lower = format!("{id_lower} {}", joined_trimmed.to_lowercase());

    if !combined_lower.contains("bein") {
        return None;
    }
    if combined_lower.contains("xtra")
        || combined_lower.contains("extra")
        || combined_lower.contains("news")
        || combined_lower.contains("afc")
        || combined_lower.contains("nba")
    {
        return None;
    }
    for m in EXCLUDED_MARKERS {
        if id_lower.contains(m) || combined_lower.contains(m) {
            return None;
        }
    }
    let has_ar = id_lower.contains("_ar")
        || id_lower.contains(".ar")
        || joined_trimmed.chars().any(|c| ('\u{0600}'..='\u{06FF}').contains(&c))
        || combined_lower.contains("arabic")
        || combined_lower.contains("العربية");
    if !has_ar {
        return None;
    }

    extract_channel_num_1_to_9(&normalize_arabic_digits(channel_id))
        .or_else(|| extract_channel_num_1_to_9(&normalize_arabic_digits(joined_trimmed)))
}

fn extract_channel_num_1_to_9(raw: &str) -> Option<i32> {
    if raw.trim().is_empty() {
        return None;
    }
    let no_4k = RE_4K_WORD.replace_all(raw, " ");
    for c in RE_BEIN_DIGIT.captures_iter(&no_4k) {
        if let Some(m) = c.get(1) {
            let end = m.end();
            let next_is_digit = no_4k.as_bytes().get(end).is_some_and(|b| b.is_ascii_digit());
            if !next_is_digit {
                if let Ok(n) = m.as_str().parse::<i32>() {
                    if (1..=9).contains(&n) {
                        return Some(n);
                    }
                }
            }
        }
    }
    let bytes = no_4k.as_bytes();
    let mut digits = Vec::new();
    for (i, &b) in bytes.iter().enumerate() {
        if (b'1'..=b'9').contains(&b) {
            let prev_d = i > 0 && bytes[i - 1].is_ascii_digit();
            let next_d = i + 1 < bytes.len() && bytes[i + 1].is_ascii_digit();
            if !prev_d && !next_d {
                digits.push((b - b'0') as i32);
            }
        }
    }
    if digits.len() == 1 {
        Some(digits[0])
    } else {
        None
    }
}

fn extract_teams(title: &str, sub_title: &str, desc: &str) -> Option<(String, String)> {
    let candidates = [title, sub_title, desc];
    for raw in candidates {
        if raw.trim().is_empty() {
            continue;
        }
        let mut cleaned = RE_TEAM_PREFIX_LIVE.replace(raw.trim(), "").into_owned();
        if let Some(pref) = RE_TEAM_COLON_PREFIX.captures(&cleaned) {
            let candidate = pref[1].trim().to_string();
            if split_team_pair(&candidate).is_some() {
                cleaned = candidate;
            }
        }
        cleaned = RE_PARENS.replace_all(&cleaned, " ").trim().to_string();
        if let Some(pair) = split_team_pair(&cleaned) {
            return Some(pair);
        }
    }
    None
}

fn split_team_pair(cleaned: &str) -> Option<(String, String)> {
    static PATTERNS: LazyLock<[Regex; 3]> = LazyLock::new(|| {
        [
            Regex::new(r"(?i)\s+(?:ضد|أمام|امام|في مواجهة|x|vs\.?|v\.?)\s+").unwrap(),
            Regex::new(r"\s*×\s*").unwrap(),
            Regex::new(r"\s+[-–—]\s+").unwrap(),
        ]
    });
    for re in PATTERNS.iter() {
        let mut parts = re.splitn(cleaned, 2);
        if let (Some(l), Some(r)) = (parts.next(), parts.next()) {
            let left = l.split(['|', '(']).next().unwrap_or("").trim();
            let right = r.split(['|', '(']).next().unwrap_or("").trim();
            if left.chars().count() >= 2 && right.chars().count() >= 2 {
                return Some((left.to_string(), right.to_string()));
            }
        }
    }
    None
}

fn parse_xmltv_timestamp(raw: &str) -> i64 {
    let clean = raw.trim();
    if clean.is_empty() {
        return 0;
    }
    for fmt in ["%Y%m%d%H%M%S %z", "%Y%m%d%H%M%S%z", "%Y%m%d%H%M %z"] {
        if let Ok(dt) = DateTime::parse_from_str(clean, fmt) {
            return dt.timestamp_millis();
        }
    }
    let digits: String = clean.chars().take(14).collect();
    if let (Ok(ndt), Some(tz)) = (
        NaiveDateTime::parse_from_str(&digits, "%Y%m%d%H%M%S"),
        FixedOffset::east_opt(3 * 3600),
    ) {
        if let Some(dt) = tz.from_local_datetime(&ndt).single() {
            return dt.timestamp_millis();
        }
    }
    0
}

fn is_replay_or_non_live(title: &str, sub: &str, desc: &str) -> bool {
    let combined = format!("{title} {sub} {desc}").to_lowercase();
    const KEYWORDS: &[&str] = &[
        "إعادة", "تسجيل", "مسجل", "ملخص", "replay", "rerun", "highlights", "magazine",
    ];
    KEYWORDS.iter().any(|k| combined.contains(k))
}

pub fn parse_xmltv_text(
    xml: &str,
    day_start_ms: i64,
    day_end_ms: i64,
) -> Vec<BeinMatchEntryDto> {
    let mut channel_map: HashMap<String, i32> = HashMap::new();
    let mut matches = Vec::new();
    let mut seen = HashSet::new();

    // Parse <channel ...> ... </channel>
    let mut pos = 0usize;
    while let Some(rel) = xml[pos..].find("<channel") {
        let start = pos + rel;
        let Some(end_rel) = xml[start..].find("</channel>") else {
            break;
        };
        let block = &xml[start..start + end_rel + "</channel>".len()];
        pos = start + end_rel + "</channel>".len();

        let id = extract_xml_attr(block, "id");
        if id.is_empty() {
            continue;
        }
        let mut names = Vec::new();
        let mut np = 0usize;
        while let Some(dn_rel) = block[np..].find("<display-name") {
            let s = np + dn_rel;
            if let Some(gt_rel) = block[s..].find('>') {
                let cs = s + gt_rel + 1;
                if let Some(cl_rel) = block[cs..].find("</display-name>") {
                    names.push(unescape_xml(block[cs..cs + cl_rel].trim()));
                    np = cs + cl_rel + "</display-name>".len();
                    continue;
                }
            }
            break;
        }
        if let Some(ch_num) = resolve_arabic_bein_channel_1_to_9(&id, &names) {
            channel_map.insert(id, ch_num);
        }
    }

    if channel_map.is_empty() {
        return matches;
    }

    // Parse <programme ...> ... </programme>
    let padded_start = day_start_ms - 3 * 3_600_000;
    let padded_end = day_end_ms + 3 * 3_600_000;
    pos = 0;
    while let Some(rel) = xml[pos..].find("<programme") {
        let start = pos + rel;
        let Some(end_rel) = xml[start..].find("</programme>") else {
            break;
        };
        let block = &xml[start..start + end_rel + "</programme>".len()];
        pos = start + end_rel + "</programme>".len();

        let ch_id = extract_xml_attr(block, "channel");
        let Some(&ch_num) = channel_map.get(&ch_id) else {
            continue;
        };
        let start_str = extract_xml_attr(block, "start");
        let stop_str = extract_xml_attr(block, "stop");
        let start_ms = parse_xmltv_timestamp(&start_str);
        let stop_ms = parse_xmltv_timestamp(&stop_str);
        if (start_ms <= 0 && stop_ms <= 0)
            || !(stop_ms > day_start_ms && start_ms < padded_end && stop_ms > padded_start)
        {
            continue;
        }

        let title = extract_first_tag_text(block, "title");
        let sub_title = extract_first_tag_text(block, "sub-title");
        let desc = extract_first_tag_text(block, "desc");
        if is_replay_or_non_live(&title, &sub_title, &desc) {
            continue;
        }
        if let Some((home, away)) = extract_teams(&title, &sub_title, &desc) {
            let dedupe = format!("{ch_num}:{start_ms}:{home}:{away}");
            if seen.insert(dedupe) {
                matches.push(BeinMatchEntryDto {
                    home_name: home,
                    away_name: away,
                    channel_number: ch_num,
                    start_epoch_ms: start_ms,
                    stop_epoch_ms: stop_ms,
                    raw_title: title,
                    league_name: String::new(),
                });
            }
        }
    }
    matches
}

pub async fn race_xmltv_mirrors(
    urls: Vec<String>,
    day_start_ms: i64,
    day_end_ms: i64,
) -> Vec<BeinMatchEntryDto> {
    if urls.is_empty() {
        return Vec::new();
    }
    let (tx, mut rx) = tokio::sync::mpsc::channel::<Vec<BeinMatchEntryDto>>(urls.len());
    let mut handles = Vec::with_capacity(urls.len());

    for url in urls {
        let tx_clone = tx.clone();
        handles.push(tokio::spawn(async move {
            let res = http_bridge::shared_client()
                .get(&url)
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept", "application/xml, application/gzip, */*")
                .timeout(std::time::Duration::from_secs(14))
                .send()
                .await;
            if let Ok(resp) = res {
                if resp.status().is_success() {
                    if let Ok(bytes) = resp.bytes().await {
                        let parsed = tokio::task::spawn_blocking(move || {
                            let mut decoder = GzDecoder::new(&bytes[..]);
                            let mut text = String::new();
                            if decoder.read_to_string(&mut text).is_err() {
                                // Fallback if mirror already decoded gzip transparently
                                text = String::from_utf8_lossy(&bytes).into_owned();
                            }
                            parse_xmltv_text(&text, day_start_ms, day_end_ms)
                        })
                        .await
                        .unwrap_or_default();
                        if !parsed.is_empty() {
                            let _ = tx_clone.send(parsed).await;
                        }
                    }
                }
            }
        }));
    }
    drop(tx);

    let winner = rx.recv().await.unwrap_or_default();
    for h in handles {
        h.abort();
    }
    winner
}
