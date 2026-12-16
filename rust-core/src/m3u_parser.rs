use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{LazyLock, Mutex};

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static PARSER_HANDLES: LazyLock<Mutex<HashMap<i64, M3uStreamParser>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

pub struct M3uStreamParser {
    playlist_id: String,
    line_buf: Vec<u8>,
    current_extinf: Option<String>,
    current_group_override: Option<String>,
    sequential_index: i32,
    group_intern: HashSet<String>,
}

impl M3uStreamParser {
    pub fn new(playlist_id: String) -> Self {
        Self {
            playlist_id,
            line_buf: Vec::with_capacity(4096),
            current_extinf: None,
            current_group_override: None,
            sequential_index: 1,
            group_intern: HashSet::with_capacity(128),
        }
    }

    pub fn feed_chunk(&mut self, chunk: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(32 * 1024);
        out.extend_from_slice(&0u32.to_be_bytes()); // count placeholder
        let mut count = 0u32;

        let mut buf = std::mem::take(&mut self.line_buf);
        buf.extend_from_slice(chunk);
        let mut line_start = 0usize;
        let len = buf.len();

        for i in 0..len {
            if buf[i] == b'\n' {
                let raw_line = &buf[line_start..i];
                if self.process_raw_line(raw_line, &mut out) {
                    count += 1;
                }
                line_start = i + 1;
            }
        }

        if line_start > 0 {
            buf.drain(0..line_start);
        }
        self.line_buf = buf;

        out[0..4].copy_from_slice(&count.to_be_bytes());
        out
    }

    pub fn finish(&mut self) -> Vec<u8> {
        let mut out = Vec::with_capacity(512);
        out.extend_from_slice(&0u32.to_be_bytes());
        let mut count = 0u32;
        if !self.line_buf.is_empty() {
            let remaining = std::mem::take(&mut self.line_buf);
            if self.process_raw_line(&remaining, &mut out) {
                count += 1;
            }
        }
        out[0..4].copy_from_slice(&count.to_be_bytes());
        out
    }

    fn process_raw_line(&mut self, raw_bytes: &[u8], out: &mut Vec<u8>) -> bool {
        let s = String::from_utf8_lossy(raw_bytes);
        let trimmed = trim_fast(&s);
        if trimmed.is_empty() {
            return false;
        }
        // Strip UTF-8 BOM if present at start of stream
        let line = trimmed.strip_prefix('\u{FEFF}').unwrap_or(trimmed).trim();
        if line.is_empty() {
            return false;
        }

        if line.starts_with('#') {
            if line.as_bytes().get(..8).is_some_and(|b| b.eq_ignore_ascii_case(b"#EXTINF:")) {
                self.current_extinf = Some(line.to_string());
            } else if line.as_bytes().get(..8).is_some_and(|b| b.eq_ignore_ascii_case(b"#EXTGRP:")) {
                let grp = trim_fast(&line[8..]);
                if !grp.is_empty() {
                    self.current_group_override = Some(grp.to_string());
                }
            }
            return false;
        }

        let stream_url = line;
        let mut channel_name = String::new();
        let mut logo_url: Option<String> = None;
        let mut raw_group = self.current_group_override.take().unwrap_or_default();

        if let Some(ext_inf) = self.current_extinf.take() {
            let parsed = parse_extinf(&ext_inf);
            channel_name = parsed.title;
            if channel_name.is_empty() {
                if let Some(tvg) = parsed.tvg_name {
                    channel_name = tvg;
                }
            }
            logo_url = parsed.logo_url;
            if let Some(g) = parsed.group_title {
                if !g.is_empty() {
                    raw_group = g;
                }
            }
        }

        if channel_name.is_empty() {
            channel_name = format!("Channel {}", self.sequential_index);
        }

        if !raw_group.is_empty() && self.group_intern.len() < 8192 {
            self.group_intern.insert(raw_group.clone());
        }

        // Match Java String.hashCode() semantics cleanly for deterministic IDs
        let url_hash = java_string_hash_code(stream_url);
        let id = format!("{}_{}_{}", self.playlist_id, self.sequential_index, url_hash);

        write_str(out, &id);
        write_str(out, &channel_name);
        write_str(out, logo_url.as_deref().unwrap_or(""));
        write_str(out, &raw_group);
        write_str(out, stream_url);

        self.sequential_index = self.sequential_index.wrapping_add(1);
        true
    }
}

#[inline]
fn write_str(out: &mut Vec<u8>, s: &str) {
    let bytes = s.as_bytes();
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(bytes);
}

#[inline]
fn java_string_hash_code(s: &str) -> i32 {
    let mut h = 0i32;
    for unit in s.encode_utf16() {
        h = h.wrapping_mul(31).wrapping_add(unit as i32);
    }
    h
}

pub fn begin_parser(playlist_id: String) -> i64 {
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let mut map = PARSER_HANDLES.lock().unwrap_or_else(|e| e.into_inner());
    map.insert(handle, M3uStreamParser::new(playlist_id));
    handle
}

pub fn feed_parser(handle: i64, chunk: &[u8]) -> Vec<u8> {
    let mut map = PARSER_HANDLES.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(parser) = map.get_mut(&handle) {
        parser.feed_chunk(chunk)
    } else {
        0u32.to_be_bytes().to_vec()
    }
}

pub fn finish_parser(handle: i64) -> Vec<u8> {
    let mut map = PARSER_HANDLES.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(mut parser) = map.remove(&handle) {
        parser.finish()
    } else {
        0u32.to_be_bytes().to_vec()
    }
}

struct ExtInfData {
    title: String,
    tvg_name: Option<String>,
    logo_url: Option<String>,
    group_title: Option<String>,
}

#[inline]
fn trim_fast(s: &str) -> &str {
    s.trim_matches(|c: char| c <= ' ')
}

fn parse_extinf(ext_inf: &str) -> ExtInfData {
    let bytes = ext_inf.as_bytes();
    let len = bytes.len();
    let mut in_double_quotes = false;
    let mut in_single_quotes = false;
    let mut last_comma: Option<usize> = None;

    let mut logo_primary: Option<String> = None;
    let mut logo_secondary: Option<String> = None;
    let mut tvg_name: Option<String> = None;
    let mut group_title: Option<String> = None;

    let mut i = if len >= 8 && ext_inf.is_char_boundary(8) && ext_inf[..8].eq_ignore_ascii_case("#EXTINF:") {
        8
    } else {
        0
    };

    while i < len {
        let b = bytes[i];
        match b {
            b'"' if !in_single_quotes => in_double_quotes = !in_double_quotes,
            b'\'' if !in_double_quotes => in_single_quotes = !in_single_quotes,
            b',' if !in_double_quotes && !in_single_quotes => last_comma = Some(i),
            _ => {}
        }

        if !in_double_quotes && !in_single_quotes {
            let prev_valid = if i == 0 {
                true
            } else {
                let prev = bytes[i - 1];
                prev <= b' ' || prev == b',' || prev == b':' || prev == b'"' || prev == b'\''
            };

            if prev_valid {
                let attr_kind = if match_attr_ci(bytes, i, b"tvg-logo") {
                    Some((8, 1))
                } else if match_attr_ci(bytes, i, b"tvg_logo") {
                    Some((8, 1))
                } else if match_attr_ci(bytes, i, b"logo") {
                    Some((4, 2))
                } else if match_attr_ci(bytes, i, b"group-title") {
                    Some((11, 3))
                } else if match_attr_ci(bytes, i, b"tvg-name") {
                    Some((8, 4))
                } else {
                    None
                };

                if let Some((attr_len, kind)) = attr_kind {
                    let mut eq_pos = i + attr_len;
                    while eq_pos < len && bytes[eq_pos] <= b' ' {
                        eq_pos += 1;
                    }
                    if eq_pos < len && bytes[eq_pos] == b'=' {
                        let mut val_start = eq_pos + 1;
                        while val_start < len && bytes[val_start] <= b' ' {
                            val_start += 1;
                        }
                        if val_start < len {
                            let quote_byte = bytes[val_start];
                            let (raw_val, next_index) = if quote_byte == b'"' || quote_byte == b'\'' {
                                if let Some(rel_close) = bytes[val_start + 1..].iter().position(|&c| c == quote_byte) {
                                    let close_idx = val_start + 1 + rel_close;
                                    let val_slice = &ext_inf[val_start + 1..close_idx];
                                    (Some(val_slice), close_idx + 1)
                                } else {
                                    (None, val_start + 1)
                                }
                            } else {
                                let mut val_end = val_start;
                                while val_end < len && bytes[val_end] > b' ' && bytes[val_end] != b',' {
                                    val_end += 1;
                                }
                                let val_slice = if val_end > val_start {
                                    Some(&ext_inf[val_start..val_end])
                                } else {
                                    None
                                };
                                (val_slice, val_end)
                            };

                            if let Some(rv) = raw_val {
                                match kind {
                                    1 => {
                                        if logo_primary.is_none() {
                                            logo_primary = normalize_logo_url(rv);
                                        }
                                    }
                                    2 => {
                                        if logo_secondary.is_none() {
                                            logo_secondary = normalize_logo_url(rv);
                                        }
                                    }
                                    3 => {
                                        if group_title.is_none() {
                                            group_title = Some(trim_fast(rv).to_string());
                                        }
                                    }
                                    4 => {
                                        if tvg_name.is_none() {
                                            tvg_name = Some(trim_fast(rv).to_string());
                                        }
                                    }
                                    _ => {}
                                }
                            }
                            i = next_index;
                            continue;
                        }
                    }
                }
            }
        }

        // Advance cleanly over UTF-8 char boundaries
        i += 1;
        while i < len && !ext_inf.is_char_boundary(i) {
            i += 1;
        }
    }

    let title = match last_comma {
        Some(c) if c + 1 < len => trim_fast(&ext_inf[c + 1..]).to_string(),
        _ => String::new(),
    };

    ExtInfData {
        title,
        tvg_name,
        logo_url: logo_primary.or(logo_secondary),
        group_title,
    }
}

#[inline]
fn match_attr_ci(bytes: &[u8], offset: usize, attr: &[u8]) -> bool {
    offset + attr.len() < bytes.len() && bytes[offset..offset + attr.len()].eq_ignore_ascii_case(attr)
}

fn normalize_logo_url(raw: &str) -> Option<String> {
    let trimmed = trim_fast(raw);
    if trimmed.is_empty() {
        return None;
    }
    let bytes = trimmed.as_bytes();
    if bytes.get(..7).is_some_and(|b| b.eq_ignore_ascii_case(b"http://"))
        || bytes.get(..8).is_some_and(|b| b.eq_ignore_ascii_case(b"https://"))
    {
        if trimmed.contains(' ') {
            Some(trimmed.replace(' ', "%20"))
        } else {
            Some(trimmed.to_string())
        }
    } else if trimmed.starts_with("//") {
        let safe = if trimmed.contains(' ') {
            trimmed.replace(' ', "%20")
        } else {
            trimmed.to_string()
        };
        Some(format!("https:{safe}"))
    } else if bytes.get(..11).is_some_and(|b| b.eq_ignore_ascii_case(b"data:image/")) {
        Some(trimmed.to_string())
    } else {
        None
    }
}
