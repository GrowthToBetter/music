use crate::json::escape_json_str;

#[derive(Debug, Clone, PartialEq)]
pub struct LyricLine {
    pub time_ms: u64,
    pub text: String,
}

impl LyricLine {
    pub fn to_json_string(&self) -> String {
        format!(
            "{{\"timeMs\":{},\"text\":{}}}",
            self.time_ms,
            escape_json_str(&self.text)
        )
    }
}

pub fn parse_lrc(raw: &str) -> Vec<LyricLine> {
    let mut lines = Vec::new();
    for line in raw.lines() {
        let trimmed = line.trim();
        if !trimmed.starts_with('[') {
            continue;
        }
        let Some(end_bracket) = trimmed.find(']') else {
            continue;
        };
        let ts = &trimmed[1..end_bracket];
        let text = trimmed[end_bracket + 1..].trim();
        if text.is_empty() {
            continue;
        }
        if let Some(time_ms) = parse_timestamp_ms(ts) {
            lines.push(LyricLine {
                time_ms,
                text: text.to_string(),
            });
        }
    }
    lines.sort_by_key(|l| l.time_ms);
    lines
}

fn parse_timestamp_ms(ts: &str) -> Option<u64> {
    let (min_s, rest) = ts.split_once(':')?;
    let min: u64 = min_s.parse().ok()?;
    let (sec, ms) = if let Some((s, frac)) = rest.split_once('.') {
        let sec: u64 = s.parse().ok()?;
        let frac_ms: u64 = match frac.len() {
            1 => frac.parse::<u64>().ok()? * 100,
            2 => frac.parse::<u64>().ok()? * 10,
            3 => frac.parse::<u64>().ok()?,
            _ => frac.get(0..3)?.parse::<u64>().ok()?,
        };
        (sec, frac_ms)
    } else {
        (rest.parse::<u64>().ok()?, 0)
    };
    Some(min * 60_000 + sec * 1_000 + ms)
}

pub fn find_active_line_index(lines: &[LyricLine], position_ms: u64) -> Option<usize> {
    if lines.is_empty() || position_ms < lines[0].time_ms {
        return None;
    }
    let idx = lines.partition_point(|l| l.time_ms <= position_ms);
    idx.checked_sub(1)
}
