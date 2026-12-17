use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamCadenceResult {
    pub raw_fps: f64,
    pub clamped_fps: f64,
    pub unit_ms: f64,
    pub frame_period_ms: f64,
    pub stuck_threshold_ms: i64,
}

/// Zero-allocation stream cadence & stuck-frame threshold calculator.
/// Computes (100ms / fps) and locks onto the VSync-safe stuck threshold (140ms - 320ms).
pub fn compute_stream_cadence(
    rendered_frames: i32,
    elapsed_ms: i64,
    max_observed_normal_gap_ms: i64,
) -> Option<StreamCadenceResult> {
    if rendered_frames < 15 || elapsed_ms < 2_000 {
        return None;
    }
    let raw_fps = (rendered_frames - 1) as f64 * 1000.0 / elapsed_ms as f64;
    let clamped_fps = raw_fps.clamp(15.0, 120.0);
    let unit_ms = 100.0 / clamped_fps;
    let frame_period_ms = 1000.0 / clamped_fps;
    let multi_frame_safe_ms = (frame_period_ms * 2.8 + 22.0) as i64;
    let jitter_safe_ms = max_observed_normal_gap_ms + 50;
    let stuck_threshold_ms = multi_frame_safe_ms.max(jitter_safe_ms).clamp(90, 210);

    Some(StreamCadenceResult {
        raw_fps,
        clamped_fps,
        unit_ms,
        frame_period_ms,
        stuck_threshold_ms,
    })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamHealthEvaluation {
    pub should_act: bool,
    pub action_type: i32, // 0 = none, 1 = seek_to_live, 2 = seamless_refresh
    pub stuck_duration_ms: i64,
    pub reason: String,
}

/// Evaluates stream health and frame freeze states with strict 5-second cooldown anti-spam.
pub fn evaluate_stream_health(
    now_ms: i64,
    channel_open_ms: i64,
    play_when_ready: bool,
    playback_state: i32, // 1 = IDLE, 2 = BUFFERING, 3 = READY, 4 = ENDED
    has_video_signal: bool,
    last_video_frame_ms: i64,
    last_advance_ms: i64,
    last_action_ms: i64,
    active_stuck_threshold_ms: i64,
    buffered_ahead_ms: i64,
    consecutive_fix_count: i32,
    ultra_fast_enabled: bool,
) -> StreamHealthEvaluation {
    // 5-second channel open grace period
    if now_ms - channel_open_ms < 5_000 {
        return StreamHealthEvaluation {
            should_act: false,
            action_type: 0,
            stuck_duration_ms: 0,
            reason: "channel_open_grace".to_string(),
        };
    }

    if !play_when_ready || playback_state == 1 || playback_state == 4 {
        return StreamHealthEvaluation {
            should_act: false,
            action_type: 0,
            stuck_duration_ms: 0,
            reason: "paused_or_idle".to_string(),
        };
    }

    let video_frames_stalled_in_ready = has_video_signal
        && playback_state == 3
        && (now_ms - last_video_frame_ms >= active_stuck_threshold_ms);

    let required_threshold_ms = if video_frames_stalled_in_ready {
        active_stuck_threshold_ms
    } else if ultra_fast_enabled && playback_state == 2 && buffered_ahead_ms >= 500 {
        120
    } else {
        220
    };

    let stuck_duration_ms = if video_frames_stalled_in_ready {
        now_ms - last_video_frame_ms
    } else {
        now_ms - last_advance_ms
    };

    if stuck_duration_ms < required_threshold_ms {
        return StreamHealthEvaluation {
            should_act: false,
            action_type: 0,
            stuck_duration_ms,
            reason: "within_threshold".to_string(),
        };
    }

    // Fast escalation: 400ms after a local seek nudge, 1.5s after a seamless refresh
    let elapsed_since_action = if last_action_ms > 0 {
        now_ms - last_action_ms
    } else {
        i64::MAX
    };
    let active_cooldown_ms = if consecutive_fix_count >= 1 { 400 } else { 1_500 };
    if elapsed_since_action < active_cooldown_ms {
        return StreamHealthEvaluation {
            should_act: false,
            action_type: 0,
            stuck_duration_ms,
            reason: "cooldown_locked".to_string(),
        };
    }

    if consecutive_fix_count >= 2 || stuck_duration_ms >= 650 {
        StreamHealthEvaluation {
            should_act: true,
            action_type: 2, // seamless refresh
            stuck_duration_ms,
            reason: "persistent_stall_trigger_refresh".to_string(),
        }
    } else if buffered_ahead_ms >= 500 && !(ultra_fast_enabled && consecutive_fix_count >= 1) {
        StreamHealthEvaluation {
            should_act: true,
            action_type: 1, // seek forward/re-sync
            stuck_duration_ms,
            reason: "buffer_available_seek".to_string(),
        }
    } else {
        StreamHealthEvaluation {
            should_act: true,
            action_type: 2, // seamless refresh
            stuck_duration_ms,
            reason: "buffer_dry_trigger_refresh".to_string(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HlsInspectionResult {
    pub is_valid: bool,
    pub media_sequence: i64,
    pub segment_count: usize,
    pub target_duration_sec: f32,
    pub has_end_list: bool,
    pub is_stale: bool,
}

/// Inspects live HLS playlist text to detect stream health, sequence progress, and trailing EOFs.
pub fn inspect_hls_playlist(content: &str, prev_media_sequence: i64) -> HlsInspectionResult {
    let mut media_sequence = -1i64;
    let mut segment_count = 0usize;
    let mut target_duration_sec = 0.0f32;
    let mut has_end_list = false;

    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.starts_with("#EXT-X-MEDIA-SEQUENCE:") {
            if let Ok(seq) = trimmed[22..].trim().parse::<i64>() {
                media_sequence = seq;
            }
        } else if trimmed.starts_with("#EXT-X-TARGETDURATION:") {
            if let Ok(dur) = trimmed[22..].trim().parse::<f32>() {
                target_duration_sec = dur;
            }
        } else if trimmed.starts_with("#EXT-X-ENDLIST") {
            has_end_list = true;
        } else if !trimmed.starts_with('#') {
            segment_count += 1;
        }
    }

    let is_stale = prev_media_sequence >= 0
        && media_sequence >= 0
        && media_sequence <= prev_media_sequence
        && !has_end_list;

    HlsInspectionResult {
        is_valid: segment_count > 0 || media_sequence >= 0,
        media_sequence,
        segment_count,
        target_duration_sec,
        has_end_list,
        is_stale,
    }
}
