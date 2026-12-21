use crate::json::{escape_json_str, parse_json, Json};
use crate::taste::UserTasteProfile;

#[derive(Debug, Clone, PartialEq)]
pub struct Track {
    pub id: String,
    pub source: String, // "youtube" | "audius"
    pub video_id: Option<String>,
    pub stream_url: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_sec: u32,
    pub thumbnail_url: String,
    pub mood: String,
    pub release_year: u16,
    pub trend_score: u64,
    pub trend_label: String,
    pub is_liked: bool,
    pub play_count: u32,
    pub taste_score: u32,
    pub match_reason: String,
}

pub fn format_compact_count(n: u64) -> String {
    if n == 0 {
        return String::new();
    }
    if n >= 1_000_000_000 {
        format!("{:.1}B", n as f64 / 1e9).replace(".0B", "B")
    } else if n >= 1_000_000 {
        format!("{:.1}M", n as f64 / 1e6).replace(".0M", "M")
    } else if n >= 1_000 {
        format!("{:.1}K", n as f64 / 1e3).replace(".0K", "K")
    } else {
        n.to_string()
    }
}

fn parse_year_str(s: &str) -> u16 {
    if s.len() >= 4 {
        if let Ok(y) = s[..4].parse::<u16>() {
            if (1900..=2100).contains(&y) {
                return y;
            }
        }
    }
    0
}

impl Track {
    pub fn from_json(v: &Json) -> Option<Self> {
        let id = v.get("id")?.as_str()?.to_string();
        let title = v.get("title")?.as_str()?.to_string();
        let trend_score = v.get("trendScore").and_then(|x| x.as_u64()).unwrap_or(0);
        let trend_label = v
            .get("trendLabel")
            .and_then(|x| x.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .unwrap_or_else(|| format_compact_count(trend_score));
        Some(Self {
            id,
            source: v.get("source").and_then(|x| x.as_str()).unwrap_or("youtube").to_string(),
            video_id: v.get("videoId").and_then(|x| x.as_str()).map(|s| s.to_string()),
            stream_url: v.get("streamUrl").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            title,
            artist: v.get("artist").and_then(|x| x.as_str()).unwrap_or("Unknown Artist").to_string(),
            album: v.get("album").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            duration_sec: v.get("durationSec").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
            thumbnail_url: v
                .get("thumbnailUrl")
                .or_else(|| v.get("thumbProxyUrl"))
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string(),
            mood: v.get("mood").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            release_year: v.get("releaseYear").and_then(|x| x.as_u64()).unwrap_or(0) as u16,
            trend_score,
            trend_label,
            is_liked: v.get("isLiked").and_then(|x| x.as_bool()).unwrap_or(false),
            play_count: v.get("playCount").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
            taste_score: v.get("tasteScore").and_then(|x| x.as_u64()).unwrap_or(0) as u32,
            match_reason: v.get("matchReason").and_then(|x| x.as_str()).unwrap_or("").to_string(),
        })
    }

    /// Parses a track directly from Audius public API JSON (100% standalone, zero PC server).
    pub fn from_audius_json(v: &Json, host: &str) -> Option<Self> {
        let raw_id = v.get("id")?.as_str()?;
        let title = v.get("title")?.as_str()?.trim().to_string();
        if title.is_empty() {
            return None;
        }
        let artist = v
            .get("user")
            .and_then(|u| u.get("name"))
            .and_then(|x| x.as_str())
            .unwrap_or("Unknown Artist")
            .trim()
            .to_string();
        let duration_sec = v.get("duration").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
        let trend_score = v.get("play_count").and_then(|x| x.as_u64()).unwrap_or(0);
        let release_year = v
            .get("release_date")
            .and_then(|x| x.as_str())
            .map(parse_year_str)
            .unwrap_or(0);
        let mood = v
            .get("genre")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .to_string();
        let thumb = v
            .get("artwork")
            .and_then(|a| a.get("480x480").or_else(|| a.get("150x150")))
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .to_string();
        let clean_host = host.trim_end_matches('/');
        let stream_url = format!("{clean_host}/v1/tracks/{raw_id}/stream?app_name=LokalFM");

        Some(Self {
            id: format!("aud:{raw_id}"),
            source: "audius".to_string(),
            video_id: Some(raw_id.to_string()),
            stream_url,
            title,
            artist,
            album: mood.clone(),
            duration_sec,
            thumbnail_url: thumb,
            mood,
            release_year,
            trend_score,
            trend_label: format_compact_count(trend_score),
            is_liked: false,
            play_count: 0,
            taste_score: 0,
            match_reason: String::new(),
        })
    }

    pub fn to_json_string(&self) -> String {
        let vid = match &self.video_id {
            Some(v) => escape_json_str(v),
            None => "null".to_string(),
        };
        format!(
            "{{\"id\":{},\"source\":{},\"videoId\":{},\"streamUrl\":{},\"title\":{},\"artist\":{},\"album\":{},\"durationSec\":{},\"thumbnailUrl\":{},\"mood\":{},\"releaseYear\":{},\"trendScore\":{},\"trendLabel\":{},\"isLiked\":{},\"playCount\":{},\"tasteScore\":{},\"matchReason\":{}}}",
            escape_json_str(&self.id),
            escape_json_str(&self.source),
            vid,
            escape_json_str(&self.stream_url),
            escape_json_str(&self.title),
            escape_json_str(&self.artist),
            escape_json_str(&self.album),
            self.duration_sec,
            escape_json_str(&self.thumbnail_url),
            escape_json_str(&self.mood),
            self.release_year,
            self.trend_score,
            escape_json_str(&self.trend_label),
            self.is_liked,
            self.play_count,
            self.taste_score,
            escape_json_str(&self.match_reason)
        )
    }
}

pub fn tracks_from_json_array(v: Option<&Json>) -> Vec<Track> {
    v.and_then(|x| x.as_arr())
        .map(|arr| arr.iter().filter_map(Track::from_json).collect())
        .unwrap_or_default()
}

pub fn parse_audius_response(raw_json: &str, host: &str) -> Result<Vec<Track>, String> {
    let root = parse_json(raw_json)?;
    let arr = root
        .get("data")
        .and_then(|d| d.as_arr())
        .ok_or_else(|| "Field data tidak ditemukan di respons Audius".to_string())?;
    Ok(arr
        .iter()
        .filter_map(|item| Track::from_audius_json(item, host))
        .collect())
}

pub fn tracks_to_json_array(tracks: &[Track]) -> String {
    let mut out = String::with_capacity(tracks.len() * 180 + 2);
    out.push('[');
    for (i, t) in tracks.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&t.to_json_string());
    }
    out.push(']');
    out
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortMode {
    Default,
    Trend,       // Personalized taste + trend hybrid!
    GlobalTrend, // Pure global popularity
    YearDesc,
    YearAsc,
    Plays,
    Title,
    Duration,
}

impl SortMode {
    pub fn from_str(s: &str) -> Self {
        match s {
            "trend" | "for_you" => Self::Trend,
            "global_trend" => Self::GlobalTrend,
            "year_desc" => Self::YearDesc,
            "year_asc" => Self::YearAsc,
            "plays" => Self::Plays,
            "title" => Self::Title,
            "duration" => Self::Duration,
            _ => Self::Default,
        }
    }
}

pub fn sort_and_filter_tracks(tracks: &[Track], sort: SortMode, year_filter: &str) -> Vec<Track> {
    sort_and_filter_with_taste(tracks, sort, year_filter, &UserTasteProfile::default())
}

pub fn sort_and_filter_with_taste(
    tracks: &[Track],
    sort: SortMode,
    year_filter: &str,
    taste: &UserTasteProfile,
) -> Vec<Track> {
    let mut out: Vec<Track> = tracks
        .iter()
        .filter(|t| t.source != "local" && matches_year(t.release_year, year_filter))
        .cloned()
        .collect();

    // Always annotate each track with its personalized taste score & reason
    for t in &mut out {
        let (sc, reason) = taste.score_track(t);
        t.taste_score = (sc * 100.0).round() as u32;
        if t.match_reason.is_empty() {
            t.match_reason = reason.to_string();
        }
    }

    match sort {
        SortMode::Default => {}
        SortMode::Trend => {
            if taste.has_history() {
                out.sort_by(|a, b| {
                    b.taste_score
                        .cmp(&a.taste_score)
                        .then_with(|| b.trend_score.cmp(&a.trend_score))
                        .then_with(|| b.release_year.cmp(&a.release_year))
                });
            } else {
                out.sort_by(|a, b| {
                    b.trend_score
                        .cmp(&a.trend_score)
                        .then_with(|| b.play_count.cmp(&a.play_count))
                        .then_with(|| b.release_year.cmp(&a.release_year))
                });
            }
        }
        SortMode::GlobalTrend => out.sort_by(|a, b| {
            b.trend_score
                .cmp(&a.trend_score)
                .then_with(|| b.play_count.cmp(&a.play_count))
                .then_with(|| b.release_year.cmp(&a.release_year))
        }),
        SortMode::YearDesc => out.sort_by(|a, b| {
            b.release_year
                .cmp(&a.release_year)
                .then_with(|| b.taste_score.cmp(&a.taste_score))
        }),
        SortMode::YearAsc => out.sort_by(|a, b| {
            let ya = if a.release_year == 0 { u16::MAX } else { a.release_year };
            let yb = if b.release_year == 0 { u16::MAX } else { b.release_year };
            ya.cmp(&yb).then_with(|| b.taste_score.cmp(&a.taste_score))
        }),
        SortMode::Plays => out.sort_by(|a, b| b.play_count.cmp(&a.play_count)),
        SortMode::Title => out.sort_by(|a, b| a.title.to_lowercase().cmp(&b.title.to_lowercase())),
        SortMode::Duration => out.sort_by(|a, b| a.duration_sec.cmp(&b.duration_sec)),
    }
    out
}

fn matches_year(year: u16, filter: &str) -> bool {
    match filter {
        "" | "all" => true,
        "2025-2026" => (2025..=2026).contains(&year),
        "2020-2024" => (2020..=2024).contains(&year),
        "2010s" => (2010..=2019).contains(&year),
        "2000s" => (2000..=2009).contains(&year),
        "classic" => year > 0 && year < 2000,
        exact => exact.parse::<u16>().map(|y| y == year).unwrap_or(true),
    }
}
