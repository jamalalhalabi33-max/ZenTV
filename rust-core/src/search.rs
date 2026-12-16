use unicode_normalization::UnicodeNormalization;

#[derive(Debug, Clone)]
pub struct QueryToken {
    pub text: Vec<char>,
    pub max_dist: i32,
    pub mask: u64,
    pub min_required_bits: u32,
}

#[derive(Debug, Clone)]
pub struct PreparedQuery {
    pub norm_query: String,
    pub compact_query: String,
    pub tokens: Vec<QueryToken>,
}

#[inline]
fn char_bit(c: char) -> u32 {
    let code = c as u32;
    if ('a'..='z').contains(&c) {
        code - ('a' as u32)
    } else if ('0'..='9').contains(&c) {
        26 + (code - ('0' as u32))
    } else {
        36 + ((code & 0x7FFF) % 28)
    }
}

fn compute_mask_chars(chars: &[char]) -> u64 {
    let mut mask = 0u64;
    for &c in chars {
        if c != ' ' {
            mask |= 1u64 << char_bit(c);
        }
    }
    mask
}

#[inline]
fn is_combining_mark(ch: char) -> bool {
    let code = ch as u32;
    (0x0300..=0x036F).contains(&code)
        || (0x064B..=0x065F).contains(&code)
        || code == 0x0670
        || (0x06D6..=0x06ED).contains(&code)
        || code == 0x0640
        || (0x1AB0..=0x1AFF).contains(&code)
        || (0x1DC0..=0x1DFF).contains(&code)
        || (0x20D0..=0x20FF).contains(&code)
        || (0xFE20..=0xFE2F).contains(&code)
}

pub fn normalize_with_mask(raw: &str, out: &mut String) -> u64 {
    out.clear();
    if raw.is_empty() {
        return 0;
    }

    let mut mask = 0u64;
    let mut last_was_space = true;

    if raw.is_ascii() {
        out.reserve(raw.len());
        for &b in raw.as_bytes() {
            let mut c = b;
            if (b'A'..=b'Z').contains(&c) {
                c += 32;
            }
            if (b'a'..=b'z').contains(&c) || (b'0'..=b'9').contains(&c) {
                let ch = c as char;
                out.push(ch);
                mask |= 1u64 << char_bit(ch);
                last_was_space = false;
            } else if !last_was_space {
                out.push(' ');
                last_was_space = true;
            }
        }
    } else {
        out.reserve(raw.len());
        for ch in raw.nfkd() {
            if is_combining_mark(ch) {
                continue;
            }
            match ch {
                '\u{0131}' | '\u{0130}' => {
                    out.push('i');
                    mask |= 1u64 << char_bit('i');
                    last_was_space = false;
                }
                '\u{00DF}' => {
                    out.push_str("ss");
                    mask |= 1u64 << char_bit('s');
                    last_was_space = false;
                }
                '\u{00E6}' | '\u{00C6}' => {
                    out.push_str("ae");
                    mask |= (1u64 << char_bit('a')) | (1u64 << char_bit('e'));
                    last_was_space = false;
                }
                '\u{0153}' | '\u{0152}' => {
                    out.push_str("oe");
                    mask |= (1u64 << char_bit('o')) | (1u64 << char_bit('e'));
                    last_was_space = false;
                }
                '\u{00F8}' | '\u{00D8}' => {
                    out.push('o');
                    mask |= 1u64 << char_bit('o');
                    last_was_space = false;
                }
                '\u{0142}' | '\u{0141}' => {
                    out.push('l');
                    mask |= 1u64 << char_bit('l');
                    last_was_space = false;
                }
                '\u{0111}' | '\u{0110}' => {
                    out.push('d');
                    mask |= 1u64 << char_bit('d');
                    last_was_space = false;
                }
                '\u{0623}' | '\u{0625}' | '\u{0622}' | '\u{0671}' => {
                    out.push('\u{0627}');
                    mask |= 1u64 << char_bit('\u{0627}');
                    last_was_space = false;
                }
                '\u{0649}' | '\u{06CC}' => {
                    out.push('\u{064A}');
                    mask |= 1u64 << char_bit('\u{064A}');
                    last_was_space = false;
                }
                '\u{0629}' | '\u{06BE}' | '\u{06C0}' => {
                    out.push('\u{0647}');
                    mask |= 1u64 << char_bit('\u{0647}');
                    last_was_space = false;
                }
                '\u{0624}' => {
                    out.push('\u{0648}');
                    mask |= 1u64 << char_bit('\u{0648}');
                    last_was_space = false;
                }
                '\u{0626}' => {
                    out.push('\u{064A}');
                    mask |= 1u64 << char_bit('\u{064A}');
                    last_was_space = false;
                }
                '\u{06A9}' => {
                    out.push('\u{0643}');
                    mask |= 1u64 << char_bit('\u{0643}');
                    last_was_space = false;
                }
                '\u{0660}'..='\u{0669}' => {
                    let d = char::from_u32(('0' as u32) + (ch as u32 - 0x0660)).unwrap_or('0');
                    out.push(d);
                    mask |= 1u64 << char_bit(d);
                    last_was_space = false;
                }
                '\u{06F0}'..='\u{06F9}' => {
                    let d = char::from_u32(('0' as u32) + (ch as u32 - 0x06F0)).unwrap_or('0');
                    out.push(d);
                    mask |= 1u64 << char_bit(d);
                    last_was_space = false;
                }
                _ => {
                    if ch.is_alphanumeric() {
                        for lower in ch.to_lowercase() {
                            out.push(lower);
                            mask |= 1u64 << char_bit(lower);
                        }
                        last_was_space = false;
                    } else if !last_was_space {
                        out.push(' ');
                        last_was_space = true;
                    }
                }
            }
        }
    }

    if out.ends_with(' ') {
        out.pop();
    }
    mask
}

pub fn normalize(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    normalize_with_mask(raw, &mut out);
    out
}

#[inline]
fn max_allowed_edits(token_len: usize) -> i32 {
    if token_len <= 2 {
        0
    } else if token_len <= 5 {
        1
    } else if token_len <= 9 {
        2
    } else {
        3
    }
}

struct DpScratch {
    row0: Vec<i32>,
    row1: Vec<i32>,
    row2: Vec<i32>,
}

impl DpScratch {
    fn new() -> Self {
        Self {
            row0: vec![0; 64],
            row1: vec![0; 64],
            row2: vec![0; 64],
        }
    }

    fn ensure(&mut self, needed: usize) {
        if self.row0.len() < needed {
            let cap = needed.max(64);
            self.row0.resize(cap, 0);
            self.row1.resize(cap, 0);
            self.row2.resize(cap, 0);
        }
    }
}

fn bounded_damerau_levenshtein(
    a: &[char],
    b: &[char],
    max_dist: i32,
    scratch: &mut DpScratch,
) -> i32 {
    let m = a.len();
    let n = b.len();
    if (m as isize - n as isize).abs() > max_dist as isize {
        return max_dist + 1;
    }
    if m == 0 {
        return n as i32;
    }
    if n == 0 {
        return m as i32;
    }

    scratch.ensure(n + 1);
    for j in 0..=n {
        scratch.row1[j] = j as i32;
    }

    for i in 1..=m {
        scratch.row2[0] = i as i32;
        let mut row_min = scratch.row2[0];
        let ai = a[i - 1];
        for j in 1..=n {
            let cost = if ai == b[j - 1] { 0 } else { 1 };
            let mut v = (scratch.row1[j] + 1)
                .min(scratch.row2[j - 1] + 1)
                .min(scratch.row1[j - 1] + cost);
            if i >= 2 && j >= 2 && ai == b[j - 2] && a[i - 2] == b[j - 1] {
                let trans = scratch.row0[j - 2] + 1;
                if trans < v {
                    v = trans;
                }
            }
            scratch.row2[j] = v;
            if v < row_min {
                row_min = v;
            }
        }
        if row_min > max_dist {
            return max_dist + 1;
        }
        std::mem::swap(&mut scratch.row0, &mut scratch.row1);
        std::mem::swap(&mut scratch.row1, &mut scratch.row2);
    }
    scratch.row1[n]
}

fn semi_global_damerau_levenshtein(
    pattern: &[char],
    text: &[char],
    max_dist: i32,
    scratch: &mut DpScratch,
) -> i32 {
    let m = pattern.len();
    let n = text.len();
    if m == 0 {
        return 0;
    }
    if n == 0 {
        return m as i32;
    }

    scratch.ensure(n + 1);
    scratch.row1[..=n].fill(0);

    for i in 1..=m {
        scratch.row2[0] = i as i32;
        let mut row_min = scratch.row2[0];
        let pi = pattern[i - 1];
        for j in 1..=n {
            let cost = if pi == text[j - 1] { 0 } else { 1 };
            let mut v = (scratch.row1[j] + 1)
                .min(scratch.row2[j - 1] + 1)
                .min(scratch.row1[j - 1] + cost);
            if i >= 2 && j >= 2 && pi == text[j - 2] && pattern[i - 2] == text[j - 1] {
                let trans = scratch.row0[j - 2] + 1;
                if trans < v {
                    v = trans;
                }
            }
            scratch.row2[j] = v;
            if v < row_min {
                row_min = v;
            }
        }
        if row_min > max_dist {
            return max_dist + 1;
        }
        std::mem::swap(&mut scratch.row0, &mut scratch.row1);
        std::mem::swap(&mut scratch.row1, &mut scratch.row2);
    }

    scratch.row1[..=n].iter().copied().min().unwrap_or(max_dist + 1)
}

#[inline]
fn contains_char_slice(haystack: &[char], needle: &[char]) -> bool {
    if needle.is_empty() {
        return true;
    }
    if haystack.len() < needle.len() {
        return false;
    }
    haystack.windows(needle.len()).any(|w| w == needle)
}

pub fn prepare(raw_query: &str) -> Option<PreparedQuery> {
    if raw_query.trim().is_empty() {
        return None;
    }
    let norm_query = normalize(raw_query);
    if norm_query.is_empty() {
        return None;
    }
    let compact_query: String = norm_query.chars().filter(|&c| c != ' ').collect();
    if compact_query.is_empty() {
        return None;
    }
    let tokens: Vec<QueryToken> = norm_query
        .split(' ')
        .filter(|s| !s.is_empty())
        .map(|s| {
            let chars: Vec<char> = s.chars().collect();
            let max_dist = max_allowed_edits(chars.len());
            let mask = compute_mask_chars(&chars);
            let bit_count = mask.count_ones() as i32;
            let min_required_bits = (bit_count - max_dist).max(0) as u32;
            QueryToken {
                text: chars,
                max_dist,
                mask,
                min_required_bits,
            }
        })
        .collect();
    if tokens.is_empty() {
        return None;
    }
    Some(PreparedQuery {
        norm_query,
        compact_query,
        tokens,
    })
}

pub struct SearchScorer {
    norm_buf: String,
    compact_buf: String,
    dp: DpScratch,
}

impl Default for SearchScorer {
    fn default() -> Self {
        Self::new()
    }
}

impl SearchScorer {
    pub fn new() -> Self {
        Self {
            norm_buf: String::with_capacity(96),
            compact_buf: String::with_capacity(96),
            dp: DpScratch::new(),
        }
    }

    pub fn score(&mut self, prepared: &PreparedQuery, target: &str) -> i32 {
        if target.is_empty() {
            return 0;
        }
        let mask = normalize_with_mask(target, &mut self.norm_buf);
        if self.norm_buf.is_empty() {
            return 0;
        }

        if self.norm_buf == prepared.norm_query {
            return 1000;
        }
        if self.norm_buf.starts_with(&prepared.norm_query) {
            return 950;
        }
        if let Some(sub_idx) = self.norm_buf.find(&prepared.norm_query) {
            if sub_idx == 0 || self.norm_buf.as_bytes()[sub_idx - 1] == b' ' {
                return 900;
            }
            return 840;
        }

        for qt in &prepared.tokens {
            if (mask & qt.mask).count_ones() < qt.min_required_bits {
                return 0;
            }
        }

        self.compact_buf.clear();
        for ch in self.norm_buf.chars() {
            if ch != ' ' {
                self.compact_buf.push(ch);
            }
        }
        if self.compact_buf.contains(&prepared.compact_query) {
            return 780;
        }

        let norm_chars: Vec<char> = self.norm_buf.chars().collect();
        let compact_chars: Vec<char> = self.compact_buf.chars().collect();

        let target_tokens: Vec<Vec<char>> = self
            .norm_buf
            .split(' ')
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().collect())
            .collect();
        let target_masks: Vec<u64> = target_tokens.iter().map(|t| compute_mask_chars(t)).collect();

        let mut total_edit_dist = 0i32;
        for qt in &prepared.tokens {
            if contains_char_slice(&norm_chars, &qt.text)
                || contains_char_slice(&compact_chars, &qt.text)
            {
                continue;
            }
            if qt.max_dist <= 0 {
                return 0;
            }

            let mut best_token_dist = i32::MAX;
            for (ti, tt) in target_tokens.iter().enumerate() {
                if (target_masks[ti] & qt.mask).count_ones() < qt.min_required_bits {
                    continue;
                }
                if (tt.len() as isize - qt.text.len() as isize).abs() <= qt.max_dist as isize {
                    let d = bounded_damerau_levenshtein(&qt.text, tt, qt.max_dist, &mut self.dp);
                    if d < best_token_dist {
                        best_token_dist = d;
                        if best_token_dist == 0 {
                            break;
                        }
                    }
                }
                if tt.len() > qt.text.len() && best_token_dist > 1 {
                    let sd =
                        semi_global_damerau_levenshtein(&qt.text, tt, qt.max_dist, &mut self.dp);
                    if sd < best_token_dist {
                        best_token_dist = sd;
                        if best_token_dist == 0 {
                            break;
                        }
                    }
                }
            }

            if best_token_dist > qt.max_dist && !compact_chars.is_empty() && target_tokens.len() > 1
            {
                let sd_compact = semi_global_damerau_levenshtein(
                    &qt.text,
                    &compact_chars,
                    qt.max_dist,
                    &mut self.dp,
                );
                if sd_compact < best_token_dist {
                    best_token_dist = sd_compact;
                }
            }

            if best_token_dist > qt.max_dist {
                if prepared.tokens.len() == 1 && !compact_chars.is_empty() {
                    let q_compact_chars: Vec<char> = prepared.compact_query.chars().collect();
                    let compact_max_dist = qt.max_dist;
                    if (compact_chars.len() as isize - q_compact_chars.len() as isize).abs()
                        <= compact_max_dist as isize
                    {
                        let d = bounded_damerau_levenshtein(
                            &q_compact_chars,
                            &compact_chars,
                            compact_max_dist,
                            &mut self.dp,
                        );
                        if d <= compact_max_dist {
                            return (680 - d * 70).max(1);
                        }
                    }
                }
                return 0;
            }
            total_edit_dist += best_token_dist;
        }

        let multi_word_penalty = if prepared.tokens.len() == 1 && target_tokens.len() > 1 {
            10
        } else {
            0
        };
        (720 - total_edit_dist * 70 - multi_word_penalty).max(1)
    }
}

pub fn score_single(query: &str, target: &str) -> i32 {
    let Some(prepared) = prepare(query) else {
        return 1000;
    };
    let mut scorer = SearchScorer::new();
    scorer.score(&prepared, target)
}

/// Filters and ranks a packed UTF-8 buffer: `[u32 count BE][u32 len BE, utf8_bytes]...`
/// Returns original 0-based indices ordered descending by score (stable order on ties).
pub fn filter_and_rank_packed(query: &str, packed: &[u8]) -> Option<Vec<i32>> {
    let prepared = prepare(query)?;
    if packed.len() < 4 {
        return Some(Vec::new());
    }
    let count = u32::from_be_bytes([packed[0], packed[1], packed[2], packed[3]]) as usize;
    let mut pos = 4usize;
    let mut scorer = SearchScorer::new();
    let mut hits: Vec<(i32, usize)> = Vec::with_capacity(count.min(256));

    for idx in 0..count {
        if pos + 4 > packed.len() {
            break;
        }
        let str_len =
            u32::from_be_bytes([packed[pos], packed[pos + 1], packed[pos + 2], packed[pos + 3]])
                as usize;
        pos += 4;
        if pos + str_len > packed.len() {
            break;
        }
        let s = std::str::from_utf8(&packed[pos..pos + str_len]).unwrap_or("");
        pos += str_len;
        let sc = scorer.score(&prepared, s);
        if sc > 0 {
            hits.push((sc, idx));
        }
    }

    hits.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    Some(hits.into_iter().map(|(_, idx)| idx as i32).collect())
}

pub fn clear_search_scratch() {
    // No-op for stateless searcher, ready for scratch pool eviction
}
